package com.smallrag.ragmcp.rag.chunking;

/**
 * 语言归一的长度度量：CJK 等全宽字符计 1，拉丁等半宽字符计 0.25。
 *
 * <p>所有切分配置（chunk-size、parent-size、max-chunk-chars 等）的单位因此是
 * “全宽字符当量”：同一配置值对中文与英文的语义体量一致
 * （中文约 1 字 1 token，英文约 4 字符 1 token）。
 *
 * <p>按 code point 计量：代理对（增补平面字符）作为一个整体计权，不会被拆开；
 * 非宽的增补码点（如 emoji）保留代理对语义 0.5。
 *
 * @author zjk
 */
public final class TextWeights {

    /** CJK 等全宽字符权重。 */
    public static final double WIDE = 1.0d;

    /** 拉丁等半宽字符权重。 */
    public static final double NARROW = 0.25d;

    /** 非宽增补码点（UTF-16 代理对）权重。 */
    private static final double SURROGATE_PAIR = 0.5d;

    private TextWeights() {
    }

    static boolean isWide(int codePoint) {
        return (codePoint >= 0x1100 && codePoint <= 0x11FF)      // 谚文 Jamo
                || (codePoint >= 0x2E80 && codePoint <= 0x9FFF)  // CJK 部首/符号、日文假名、CJK 统一表意
                || (codePoint >= 0xAC00 && codePoint <= 0xD7AF)  // 谚文音节
                || (codePoint >= 0xF900 && codePoint <= 0xFAFF)  // CJK 兼容表意
                || (codePoint >= 0xFF00 && codePoint <= 0xFFEF)  // 全角形式
                || (codePoint >= 0x20000 && codePoint <= 0x2FFFD) // CJK 统一表意扩展 B–F
                || (codePoint >= 0x30000 && codePoint <= 0x3FFFD); // CJK 统一表意扩展 G–H
    }

    static double weightOf(int codePoint) {
        if (isWide(codePoint)) {
            return WIDE;
        }
        return Character.charCount(codePoint) == 2 ? SURROGATE_PAIR : NARROW;
    }

    /**
     * 文本的有效长度（全宽字符当量）。
     */
    public static double weight(String text) {
        if (text == null || text.isEmpty()) {
            return 0d;
        }
        double total = 0d;
        for (int i = 0; i < text.length(); ) {
            int codePoint = text.codePointAt(i);
            total += weightOf(codePoint);
            i += Character.charCount(codePoint);
        }
        return total;
    }

    /**
     * 从头累计，返回权重不超过 maxWeight 的最大字符数。
     */
    public static int fitChars(String text, double maxWeight) {
        return fitChars(text, 0, maxWeight);
    }

    /**
     * 从 from 起累计，返回从 from 开始权重不超过 maxWeight 的最大字符数（相对计数）。
     *
     * <p>等价于 {@code fitChars(text.substring(from), maxWeight)}，但不做子串拷贝。
     * 计数按 code point 推进，返回值是 UTF-16 索引差，不会落在代理对中间。
     *
     * @param text      原文
     * @param from      起始下标（含）
     * @param maxWeight 最大权重
     * @return 从 from 起可容纳的字符数；越界或 maxWeight 非正时为 0
     */
    public static int fitChars(String text, int from, double maxWeight) {
        if (text == null || maxWeight <= 0d || from < 0 || from >= text.length()) {
            return 0;
        }
        double acc = 0d;
        int i = from;
        while (i < text.length()) {
            int codePoint = text.codePointAt(i);
            double w = weightOf(codePoint);
            if (acc + w > maxWeight) {
                break;
            }
            acc += w;
            i += Character.charCount(codePoint);
        }
        return i - from;
    }

    /**
     * 从 endIndex 向前累计，返回包含的最早字符下标（后缀权重不超过 maxWeight）。
     *
     * <p>按 code point 回退；入口先把落在代理对中间的 endIndex 钳制到代理对起点，
     * 因此任何预算下都不会返回代理对中间的位置。
     */
    public static int fitCharsBefore(String text, int endIndex, double maxWeight) {
        if (text == null) {
            return endIndex;
        }
        int i = Math.min(endIndex, text.length());
        // 先钳制再判预算：maxWeight <= 0 时同样不得返回代理对中间的位置
        if (i > 0 && i < text.length()
                && Character.isLowSurrogate(text.charAt(i))
                && Character.isHighSurrogate(text.charAt(i - 1))) {
            i--;
        }
        if (maxWeight <= 0d) {
            return i;
        }
        double acc = 0d;
        while (i > 0) {
            int start = i - 1;
            if (Character.isLowSurrogate(text.charAt(start))
                    && start > 0
                    && Character.isHighSurrogate(text.charAt(start - 1))) {
                start--;
            }
            double w = weightOf(text.codePointAt(start));
            if (acc + w > maxWeight) {
                break;
            }
            acc += w;
            i = start;
        }
        return i;
    }
}
