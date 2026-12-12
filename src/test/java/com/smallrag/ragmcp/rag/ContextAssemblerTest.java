package com.smallrag.ragmcp.rag;

import com.smallrag.ragmcp.config.RagProperties;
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
    void fallbackClampsAnchorEndToTextLength() {
        RagProperties properties = new RagProperties();
        properties.setMaxChunkChars(70);

        // 锚点只有头部 64 字符能匹配，且命中位置在文本尾部：
        // anchorEnd 必须钳制到 text.length()，否则 substring 越界
        String anchor = "H".repeat(64) + "Z".repeat(100);
        String text = "a".repeat(300) + "H".repeat(64);

        String context = new ContextAssembler(properties)
                .buildContext(List.of(document(text, anchor)));

        assertThat(context).isEqualTo("[1] …" + "a".repeat(208) + "H".repeat(64) + "\n");
        assertThat(context).doesNotContain("Z");
    }

    @Test
    void budgetSkipsOversizedChunkButKeepsLaterShortOne() {
        RagProperties properties = new RagProperties();
        properties.setMaxContextChars(5);

        String context = new ContextAssembler(properties).buildContext(List.of(
                document("一二三", null),
                document("四五六", null),
                document("七", null)));

        // 第一段计入 3 + 0.25 后装不下第二段，但第三段仍能装入；编号只对入选片段递增
        assertThat(context).isEqualTo("[1] 一二三\n[2] 七\n");
    }
}
