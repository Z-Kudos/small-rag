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

    /** 命中子块原文的元数据键：由 {@link RagSearchService} 写入，本类用于锚点截断。 */
    static final String MATCHED_TEXT = "matched_text";

    /** 省略号：截断标记，同样计入字符预算。 */
    private static final String ELLIPSIS = "…";

    /** 锚点窗口最多保留两个省略号（前后各一个）。 */
    private static final int MAX_ELLIPSES = 2;

    /**
     * 锚点截断预留的省略号预算：前后各一个，保守按全宽当量预留
     * （省略号实际是窄字符，这里的余量保证任何度量下都不超限）。
     */
    private static final double ELLIPSIS_RESERVE = MAX_ELLIPSES * TextWeights.WIDE;

    /** 完整锚点匹配失败时，用锚点头部多少字符退化定位。 */
    private static final int ANCHOR_FALLBACK_PREFIX = 64;

    /**
     * 有命中但全部装不进上下文预算时的提示：与“没有检索到内容”区分开，
     * 避免把预算不足误导成需要重新入库。
     */
    static final String BUDGET_EXCEEDED_ANSWER =
            "检索到相关内容，但全部超出上下文预算；请调大 max-context-chars 或减小 max-chunk-chars。";

    private final RagProperties properties;

    ContextAssembler(RagProperties properties) {
        this.properties = properties;
    }

    /**
     * 把检索命中的分块拼装成带编号、来源与相似度的上下文文本。
     *
     * <p>供 {@code rag_query} 与对话服务共用：按全宽字符当量预算截断（正文与
     * 编号/来源/标题/分数 header 都计权）。没有可装入的命中时区分两种回退：
     * 有内容但全部超预算返回 {@link #BUDGET_EXCEEDED_ANSWER}，确实没有内容才返回
     * {@code empty-context-answer}。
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
        boolean skippedForBudget = false;
        for (Document document : documents) {
            String text = document.getText();
            if (text == null || text.isBlank()) {
                continue;
            }
            text = truncateAroundAnchor(text,
                    document.getMetadata().get(MATCHED_TEXT), maxChunkChars);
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
                skippedForBudget = true;
                continue;
            }
            contextWeight += entryWeight;
            context.append(header).append(text).append('\n');
            index++;
        }
        if (!context.isEmpty()) {
            return context.toString();
        }
        // 有命中但全部装不进预算（如 maxContextChars < maxChunkChars）与“没有检索到内容”
        // 是两种不同状态：前者提示调整预算，不能误导用户重新入库
        return skippedForBudget ? BUDGET_EXCEEDED_ANSWER : properties.getEmptyContextAnswer();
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
            // 头部截断：省略号同样计权，极小预算下宁可不放正文也不能超限
            double ellipsis = TextWeights.weight(ELLIPSIS);
            int keep = TextWeights.fitChars(text, Math.max(0d, maxChars - ellipsis));
            if (keep == 0) {
                return text.substring(0, TextWeights.fitChars(text, maxChars));
            }
            return text.substring(0, keep) + ELLIPSIS;
        }
        int anchorIndex = located[0];

        // 内容预算扣掉可能出现的省略号，保证结果不超过 maxChars（全宽字符当量）
        double budget = Math.max(0d, maxChars - ELLIPSIS_RESERVE);
        if (budget <= 0d) {
            // 预算连省略号都放不下时，优先保留锚点内容本身
            return anchor.substring(0, TextWeights.fitChars(anchor, maxChars));
        }
        // fallback 只匹配到锚点头部时，实际可用锚点长度不得超过命中长度
        int anchorLen = Math.min(located[1], TextWeights.fitChars(anchor, budget));
        double anchorWeight = TextWeights.weight(anchor.substring(0, anchorLen));
        // 无需再对 text.length() 取 min：located[1] 是 text 中该位置的匹配长度，anchorLen ≤ 它
        int anchorEnd = anchorIndex + anchorLen;

        double side = Math.max(0d, (budget - anchorWeight) / 2);
        int from = TextWeights.fitCharsBefore(text, anchorIndex, side);
        double usedBefore = TextWeights.weight(text.substring(from, anchorEnd));
        // fitChars 不超过子串长度，to 必然 ≤ text.length()，无需再取 min（审计 F-4-9）
        int to = anchorEnd
                + TextWeights.fitChars(text.substring(anchorEnd), Math.max(0d, budget - usedBefore));

        // 前向空间被尾部截断时，把剩余预算还给前文
        double used = TextWeights.weight(text.substring(from, to));
        if (from > 0 && used < budget) {
            from = TextWeights.fitCharsBefore(text, from, budget - used);
        }

        StringBuilder result = new StringBuilder();
        if (from > 0) {
            result.append(ELLIPSIS);
        }
        result.append(text, from, to);
        if (to < text.length()) {
            result.append(ELLIPSIS);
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
        String head = anchor.substring(0, Math.min(ANCHOR_FALLBACK_PREFIX, anchor.length()));
        int headIndex = text.indexOf(head);
        return headIndex < 0 ? null : new int[] {headIndex, head.length()};
    }
}
