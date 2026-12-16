package com.smallrag.ragmcp.rag.chunking;

import java.util.ArrayList;
import java.util.List;

/**
 * 滑窗分块。长度按 {@link TextWeights} 全宽字符当量计量；
 * 拉丁文本的硬切点自动回退到最近的空白/连字符/斜杠边界，避免把英文单词或路径切断。
 *
 * @author zjk
 */
public final class TextChunker {

    /** 单词边界回退的最大搜索字符数，避免 URL 等超长 token 导致块过小。 */
    private static final int MAX_WORD_BACKOFF = 32;

    /** 词边界字符：硬切点落在 ASCII 单词中间时回退到这些字符之后。 */
    private static final String WORD_BOUNDARIES = " \t\n-/";

    private TextChunker() {
    }

    /**
     * @param text    原文
     * @param size    分块大小（全宽字符当量）
     * @param overlap 相邻分块重叠（全宽字符当量）：负值视为 0，不小于 size 时回落到 size/10
     * @return 按原文顺序排列的分块；空文本返回空列表
     */
    public static List<String> chunk(String text, int size, int overlap) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        int effectiveSize = ChunkWindow.normalizeSize(size);
        int effectiveOverlap = ChunkWindow.normalizeOverlap(effectiveSize, overlap);

        String normalized = text.strip();
        if (TextWeights.weight(normalized) <= effectiveSize) {
            return List.of(normalized);
        }

        List<String> chunks = new ArrayList<>();
        int from = 0;
        while (from < normalized.length()) {
            // F-6-7：fitChars 至少容纳首个码点（effectiveSize>=1 且单码点权重<=1），
            // 不可能为 0；删除不可达的 Math.max(1,...)（一旦触发会按 UTF-16 单元切断代理对），
            // 改为显式无进展守卫，防止未来权重规则变化时死循环
            int take = TextWeights.fitChars(normalized, from, effectiveSize);
            if (take <= 0) {
                break;
            }
            int to = Math.min(normalized.length(), from + take);
            to = snapToWordBoundary(normalized, from, to);
            chunks.add(normalized.substring(from, to));
            if (to >= normalized.length()) {
                break;
            }
            // 下一块从本块末尾回退 overlap 开始：与词边界回退解耦，配置的重叠不会被吞掉；
            // 守卫按 code point 前进（不是 from + 1），保证起点不会落进代理对中间且循环必然终止
            from = Math.max(from + Character.charCount(normalized.codePointAt(from)),
                    TextWeights.fitCharsBefore(normalized, to, effectiveOverlap));
        }
        return chunks;
    }

    /**
     * 切点落在 ASCII 单词中间时，回退到最近的空白/连字符/斜杠边界；
     * 中文等无空格文本不受影响。
     */
    private static int snapToWordBoundary(String text, int from, int to) {
        if (to >= text.length() || to - from < 2) {
            return to;
        }
        if (!TextWeights.isAsciiWordChar(text.charAt(to - 1)) || !TextWeights.isAsciiWordChar(text.charAt(to))) {
            return to;
        }
        int limit = Math.max(from + 1, to - MAX_WORD_BACKOFF);
        for (int i = to - 1; i >= limit; i--) {
            char value = text.charAt(i);
            if (WORD_BOUNDARIES.indexOf(value) >= 0) {
                return i + 1;
            }
            if (!TextWeights.isAsciiWordChar(value)) {
                break;
            }
        }
        return to;
    }
}
