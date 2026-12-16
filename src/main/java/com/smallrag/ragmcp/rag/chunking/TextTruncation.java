package com.smallrag.ragmcp.rag.chunking;

import java.util.regex.Pattern;

/**
 * 文本截断工具：只在码点边界截断，避免留下未配对的代理字符。
 *
 * <p>未配对代理会让 MCP JSON 序列化失败或被替换成乱码，图节点 label、
 * 编辑回执与对话历史截断都依赖这里的同一套边界判断。
 *
 * @author zjk
 */
public final class TextTruncation {

    /**
     * 连续空白折叠模式（F-6-2）：以 {@code \p{javaWhitespace}}
     * （{@link Character#isWhitespace(char)} 口径）为基础，显式补充其排除的
     * 非断行空格 U+00A0；全角空格 U+3000 与行/段分隔符 U+2028/U+2029 本就在该口径内，
     * 列出仅为可读性。预编译避免每次调用重编译。
     */
    private static final Pattern WHITESPACE_RUN =
            Pattern.compile("[\\p{javaWhitespace}\\u3000\\u00A0\\u2028\\u2029]+");

    private TextTruncation() {
    }

    /**
     * 截取前 {@code max} 个 UTF-16 单元；若边界落在代理对中间则回退一位。
     *
     * @param text 原文本；为 null 时返回 null（与 {@link #snippet(String, int)} 返回空串不同）
     * @param max  最大 UTF-16 单元数；非正数返回空串
     * @return 截断后的文本；原文本不超长时原样返回
     */
    public static String atCodePoint(String text, int max) {
        if (text == null || text.length() <= max) {
            return text;
        }
        int end = Math.max(0, max);
        if (end > 0 && end < text.length()
                && Character.isLowSurrogate(text.charAt(end))
                && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end);
    }

    /**
     * 归一化空白后截取摘要：先把连续空白折叠为单个空格并去首尾，再在码点边界截断，
     * 超长时追加省略号。
     *
     * <p>不能先截断再归一化：前段大量空白归一化后会变得很短，导致后文被静默丢弃
     * 且没有省略号；先截断还可能切断代理对。截断点落在代理对中间时回退一位，
     * 因此极端情况（{@code maxChars} 很小且首个码点是增补字符）结果可能只有省略号。
     *
     * @param text     原文，可为 null
     * @param maxChars 摘要最大长度（UTF-16 单元）；{@code <= 0} 返回空串
     * @return 摘要；发生截断时长度不超过 {@code maxChars + 1}（含省略号）；
     *         截断点落在代理对中间时回退一位，因此可能更短
     */
    public static String snippet(String text, int maxChars) {
        if (text == null || maxChars <= 0) {
            return "";
        }
        String cleaned = WHITESPACE_RUN.matcher(text).replaceAll(" ").strip();
        if (cleaned.length() <= maxChars) {
            return cleaned;
        }
        return atCodePoint(cleaned, maxChars) + "…";
    }
}
