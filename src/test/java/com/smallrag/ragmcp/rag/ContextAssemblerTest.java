package com.smallrag.ragmcp.rag;

import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.chunking.TextWeights;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ContextAssembler} 的窗口截断与预算行为（从 RagService 拆分后单独锁定）。
 *
 * @author zjk
 */
class ContextAssemblerTest {

    private static Document document(String text, Object matchedText) {
        return Document.builder()
                .id(UUID.randomUUID().toString())
                .text(text)
                .metadata(matchedText == null ? Map.of() : Map.of("matched_text", matchedText))
                .build();
    }

    @Test
    void anchorHitKeepsMatchedTextCentered() {
        RagProperties properties = new RagProperties();
        properties.setMaxChunkChars(21);
        String text = "前".repeat(30) + "目标锚点" + "后".repeat(30);

        String context = new ContextAssembler(properties)
                .buildContext(List.of(document(text, "目标锚点")));

        // 预算 21 扣掉两个省略号后以锚点为中心：前 7 字 + 锚点 + 后 8 字
        assertThat(context).isEqualTo("[1] …" + "前".repeat(7) + "目标锚点" + "后".repeat(8) + "…\n");
    }

    @Test
    void fallbackAnchorUsesOnlyMatchedHeadPrefix() {
        RagProperties properties = new RagProperties();
        properties.setMaxChunkChars(70);

        // 完整锚点匹配失败（anchor 的 Z 尾部不在原文中），退化用锚点头部 64 字符定位：
        // 命中的 64 个 H 位于文本尾部，窗口必须围绕命中处而不是围绕整个 anchor。
        // located 的匹配长度必然落在原文内，窗口终点不会越过 text.length()
        // （生产侧已删除不可达的 Math.min(text.length(), ...) 防御，F-4-9）。
        String anchor = "H".repeat(64) + "Z".repeat(100);
        String text = "a".repeat(300) + "H".repeat(64);

        String context = new ContextAssembler(properties)
                .buildContext(List.of(document(text, anchor)));

        assertThat(context).isEqualTo("[1] …" + "a".repeat(208) + "H".repeat(64) + "\n");
    }

    @Test
    void budgetSkipsOversizedChunkButKeepsLaterShortOne() {
        RagProperties properties = new RagProperties();
        // 预算计入 header（[n] 与换行）：第一段 4.25 + 第三段 2.25 = 6.5 <= 7，
        // 但第二段还要再 +4.25，装不下；本用例没有 source/heading/score
        properties.setMaxContextChars(7);

        String context = new ContextAssembler(properties).buildContext(List.of(
                document("一二三", null),
                document("四五六", null),
                document("七", null)));

        // 第一段计入 3 + header/换行后装不下第二段，但第三段仍能装入；编号只对入选片段递增
        assertThat(context).isEqualTo("[1] 一二三\n[2] 七\n");
    }

    @Test
    void metadataCountsTowardContextBudget() {
        RagProperties properties = new RagProperties();
        properties.setMaxContextChars(6);
        Document document = Document.builder()
                .id(UUID.randomUUID().toString())
                .text("七")
                .metadata(Map.of("source", "很长的来源名称"))
                .build();

        // header（来源等）同样占用预算：只按正文计权时这里会错误地装入；
        // 有命中但装不进预算时不能伪装成“没有相关内容”
        assertThat(new ContextAssembler(properties).buildContext(List.of(document)))
                .isEqualTo(ContextAssembler.BUDGET_EXCEEDED_ANSWER);
    }

    @Test
    void noDocumentsStillReturnsEmptyContextAnswer() {
        RagProperties properties = new RagProperties();

        assertThat(new ContextAssembler(properties).buildContext(List.of()))
                .isEqualTo(properties.getEmptyContextAnswer());
        // 只有空白片段等同于没有可装入的内容，而不是预算不足
        assertThat(new ContextAssembler(properties).buildContext(List.of(document("   ", null))))
                .isEqualTo(properties.getEmptyContextAnswer());
    }

    @Test
    void headTruncationWithoutAnchorKeepsPrefixWithinChunkBudget() {
        RagProperties properties = new RagProperties();
        properties.setMaxChunkChars(10);

        String context = new ContextAssembler(properties)
                .buildContext(List.of(document("字".repeat(100), null)));

        // 无锚点：保留预算内的头部前缀（maxChunkChars-1 个全宽字符 + 省略号）
        assertThat(context).isEqualTo("[1] " + "字".repeat(9) + "…\n");
    }

    @Test
    void blankChunksAreSkippedWithoutConsumingBudgetOrNumbering() {
        RagProperties properties = new RagProperties();

        String context = new ContextAssembler(properties)
                .buildContext(List.of(document("   ", null), document("正文", null)));

        assertThat(context).isEqualTo("[1] 正文\n");
    }

    @Test
    void entryWeightExactlyEqualToBudgetIsIncluded() {
        RagProperties properties = new RagProperties();
        // "[1] " (1.0) + "abc" (0.75) + 换行 (0.25) = 2.0：恰好等于预算时必须装入
        properties.setMaxContextChars(2);

        assertThat(new ContextAssembler(properties).buildContext(List.of(document("abc", null))))
                .isEqualTo("[1] abc\n");
    }

    @Test
    void entryOverBudgetReturnsBudgetExceededAnswer() {
        RagProperties properties = new RagProperties();
        // 少 1 个当量则装不下：返回预算不足提示，而不是“没有检索到内容”
        properties.setMaxContextChars(1);

        assertThat(new ContextAssembler(properties).buildContext(List.of(document("abc", null))))
                .isEqualTo(ContextAssembler.BUDGET_EXCEEDED_ANSWER);
    }

    @Test
    void headerRendersSourceHeadingAndScore() {
        RagProperties properties = new RagProperties();
        Document document = Document.builder()
                .id(UUID.randomUUID().toString())
                .text("正文")
                .metadata(Map.of("source", "handbook", "heading_path", "指南 > 安装"))
                .score(0.9)
                .build();

        assertThat(new ContextAssembler(properties).buildContext(List.of(document)))
                .isEqualTo("[1] source=handbook heading=指南 > 安装 score=0.900 正文\n");
    }

    @Test
    void truncationNeverExceedsTinyMaxChunkChars() {
        for (int maxChunkChars : new int[] {1, 2, 3}) {
            RagProperties properties = new RagProperties();
            properties.setMaxChunkChars(maxChunkChars);

            String context = new ContextAssembler(properties).buildContext(List.of(
                    document("前".repeat(10) + "目标锚点" + "后".repeat(10), "目标锚点"),
                    document("字".repeat(40), null)));

            assertThat(context.lines()).as("maxChunkChars=%s", maxChunkChars).isNotEmpty()
                    .allSatisfy(line -> {
                        int headerEnd = line.indexOf("] ");
                        assertThat(headerEnd)
                                .as("maxChunkChars=%s, line=%s", maxChunkChars, line)
                                .isGreaterThanOrEqualTo(0);
                        String body = line.substring(headerEnd + 2);
                        // 下界：极小上限下正文也不能被截成空串（只有上界时空正文实现同样通过）
                        assertThat(body)
                                .as("maxChunkChars=%s, line=%s", maxChunkChars, line)
                                .isNotBlank();
                        // 省略号同样计权：极小上限下也不能同时塞入两个省略号与超量正文
                        assertThat(TextWeights.weight(body))
                                .as("maxChunkChars=%s, body=%s", maxChunkChars, body)
                                .isLessThanOrEqualTo(maxChunkChars);
                    });
        }
    }
}
