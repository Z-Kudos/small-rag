package com.smallrag.ragmcp.rag;

import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.chunking.MarkdownChunker;
import com.smallrag.ragmcp.rag.chunking.TextWeights;
import org.springframework.ai.document.Document;

import java.util.List;
import java.util.Locale;

/**
 * 检索命中的上下文拼装：编号、来源、标题路径、相似度与字符预算截断。
 *
 * <p>从 {@link RagService} 抽出，行为不变；只依赖 {@link RagProperties} 中的
 * 上下文预算（{@code max-context-chars}）与单片段上限（{@code max-chunk-chars}）。
 *
 * @author zjk
 */
class ContextAssembler {

    private final RagProperties properties;

    ContextAssembler(RagProperties properties) {
        this.properties = properties;
    }

    /**
     * 把检索命中的分块拼装成带编号、来源与相似度的上下文文本。
     *
     * <p>供 {@code rag_query} 与对话服务共用：按全宽字符当量预算截断（正文与
     * 编号/来源/标题/分数 header 都计权），全部片段都装不进预算时回退固定提示。
     *
     * @param documents 检索命中的分块，按相似度降序
     * @return 上下文文本
     */
    String buildContext(List<Document> documents) {
        int maxContextChars = Math.max(1, properties.getMaxContextChars());
        int maxChunkChars = Math.max(1, properties.getMaxChunkChars());

        StringBuilder context = new StringBuilder();
        double contextWeight = 0d;
        int index = 1;
        for (Document document : documents) {
            String text = document.getText();
            if (text == null || text.isBlank()) {
                continue;
            }
            text = truncateAroundAnchor(text,
                    document.getMetadata().get("matched_text"), maxChunkChars);
            double textWeight = TextWeights.weight(text);

            // 先渲染 header 并整体计权：编号/来源/标题/分数/换行同样占用下游上下文预算
            StringBuilder header = new StringBuilder();
            header.append('[').append(index).append(']');
            Object source = document.getMetadata().get("source");
            if (source != null && !String.valueOf(source).isBlank()) {
                header.append(" source=").append(source);
            }
            Object headingPath = document.getMetadata().get(MarkdownChunker.FIELD_HEADING_PATH);
            if (headingPath != null && !String.valueOf(headingPath).isBlank()) {
                header.append(" heading=").append(headingPath);
            }
            if (document.getScore() != null) {
                header.append(String.format(Locale.ROOT, " score=%.3f", document.getScore()));
            }
            header.append(' ');

            double entryWeight = TextWeights.weight(header.toString()) + textWeight + TextWeights.weight("\n");
            if (contextWeight + entryWeight > maxContextChars) {
                // 预算不足时跳过当前片段，继续尝试装载后续更短的片段
                continue;
            }
            contextWeight += entryWeight;
            context.append(header).append(text).append('\n');
            index++;
        }
        // 全部命中都装不进预算（如 maxContextChars < maxChunkChars）时回退友好提示，而非空串
        return context.isEmpty() ? properties.getEmptyContextAnswer() : context.toString();
    }

    /**
     * 单片段硬截断：优先以命中子块（matched_text）为中心保留前后文窗口。
     *
     * <p>Parent-Child 展开后的父块可能超过 maxChunkChars；从头部截断会把
     * 位于父块尾部的命中内容切掉。找不到锚点时回退为从头部截断。
     */
    private static String truncateAroundAnchor(String text, Object anchorObj, int maxChars) {
        if (TextWeights.weight(text) <= maxChars) {
            return text;
        }
        String anchor = anchorObj == null ? null : String.valueOf(anchorObj);
        int[] located = locateAnchor(text, anchor);
        if (located == null) {
            // 头部截断：保留权重预算内的前缀
            return text.substring(0, TextWeights.fitChars(text, Math.max(1, maxChars - 1))) + "…";
        }
        int anchorIndex = located[0];

        // 内容预算扣掉可能出现的省略号，保证结果不超过 maxChars（全宽字符当量）
        double budget = Math.max(1, maxChars - 2);
        // fallback 只匹配到锚点头部时，实际可用锚点长度不得超过命中长度
        int anchorLen = Math.min(located[1], TextWeights.fitChars(anchor, budget));
        double anchorWeight = TextWeights.weight(anchor.substring(0, anchorLen));
        int anchorEnd = Math.min(text.length(), anchorIndex + anchorLen);

        double side = Math.max(0d, (budget - anchorWeight) / 2);
        int from = TextWeights.fitCharsBefore(text, anchorIndex, side);
        double usedBefore = TextWeights.weight(text.substring(from, anchorEnd));
        int to = Math.min(text.length(),
                anchorEnd + TextWeights.fitChars(text.substring(anchorEnd), Math.max(0d, budget - usedBefore)));

        // 前向空间被尾部截断时，把剩余预算还给前文
        double used = TextWeights.weight(text.substring(from, to));
        if (from > 0 && used < budget) {
            from = TextWeights.fitCharsBefore(text, from, budget - used);
        }

        StringBuilder result = new StringBuilder();
        if (from > 0) {
            result.append('…');
        }
        result.append(text, from, to);
        if (to < text.length()) {
            result.append('…');
        }
        return result.toString();
    }

    /**
     * 在父块中定位命中子块；完整匹配失败时用锚点前 64 字符退化定位
     * （锚点自身可能在入库后被轻微改写）。
     *
     * @return {起始下标, 实际匹配长度}；找不到时为 null
     */
    private static int[] locateAnchor(String text, String anchor) {
        if (anchor == null || anchor.isBlank()) {
            return null;
        }
        int index = text.indexOf(anchor);
        if (index >= 0) {
            return new int[] {index, anchor.length()};
        }
        String head = anchor.substring(0, Math.min(64, anchor.length()));
        int headIndex = text.indexOf(head);
        return headIndex < 0 ? null : new int[] {headIndex, head.length()};
    }
}
