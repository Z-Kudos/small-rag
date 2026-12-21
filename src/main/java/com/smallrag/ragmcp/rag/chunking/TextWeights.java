package com.smallrag.ragmcp.rag.chunking;

/**
 * 语言归一的长度度量：CJK 等全宽字符计 1，拉丁等半宽字符计 0.25。
 *
 * <p>所有切分配置（chunk-size、parent-size、max-chunk-chars 等）的单位因此是
 * “全宽字符当量”：同一配置值对中文与英文的语义体量一致
 * （中文约 1 字 1 token，英文约 4 字符 1 token）。
 *
 * <p>宽度判定按码点区间近似估算（East Asian Width 的近似），不追求逐字符精确：
 * 全角形式与 CJK 区计宽，半角形式按“全宽等价的一半”计 0.5（如半角假名/谚文），
 * 其余窄字符与拉丁同属 0.25。区间按 Unicode 15.x 的 EAW=W 数据手工维护
 * （F-6-3 补 Tangut Supplement U+18D00–U+18D08 与 U+16FE0–U+16FE4），后续同步须整表复核。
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

    /** 半角形式（全宽字符的一半宽度）权重。 */
    private static final double HALFWIDTH_FORM = 0.5d;

    /** 非宽增补码点（UTF-16 代理对）权重。 */
    private static final double SURROGATE_PAIR = 0.5d;

    private TextWeights() {
    }

    static boolean isWide(int codePoint) {
        return (codePoint >= 0x1100 && codePoint <= 0x11FF)      // 谚文 Jamo
                || (codePoint >= 0x2E80 && codePoint <= 0x9FFF)  // CJK 部首/符号、日文假名、CJK 统一表意
                || (codePoint >= 0xA000 && codePoint <= 0xA4CF)  // Yi 音节
                || (codePoint >= 0xA960 && codePoint <= 0xA97F)  // 谚文 Jamo 扩展-A
                || (codePoint >= 0xAC00 && codePoint <= 0xD7AF)  // 谚文音节
                || (codePoint >= 0xD7B0 && codePoint <= 0xD7FF)  // 谚文 Jamo 扩展-B
                || (codePoint >= 0xF900 && codePoint <= 0xFAFF)  // CJK 兼容表意
                || (codePoint >= 0xFE10 && codePoint <= 0xFE19)  // 竖排形式
                || (codePoint >= 0xFE30 && codePoint <= 0xFE4F)  // CJK 兼容形式
                || (codePoint >= 0xFF01 && codePoint <= 0xFF60)  // 全角 ASCII/标点
                || (codePoint >= 0xFFE0 && codePoint <= 0xFFE6)  // 全角符号
                || (codePoint >= 0x16FE0 && codePoint <= 0x16FE4) // Tangut/Nushu 迭代标记等（EAW=W）
                || (codePoint >= 0x17000 && codePoint <= 0x18D08) // Tangut、Tangut 部件/增补、契丹小字
                || (codePoint >= 0x1AFF0 && codePoint <= 0x1AFFE) // 假名扩展-B
                || (codePoint >= 0x1B000 && codePoint <= 0x1B16F) // 假名补充/扩展-A、小假名扩展
                || (codePoint >= 0x1B170 && codePoint <= 0x1B2FF) // 女书
                || (codePoint >= 0x1F200 && codePoint <= 0x1F2FF) // 囲み ideographic supplement
                || (codePoint >= 0x20000 && codePoint <= 0x2FFFD) // CJK 统一表意扩展 B–F
                || (codePoint >= 0x30000 && codePoint <= 0x3FFFD); // CJK 统一表意扩展 G–H
    }

    /**
     * 半角形式：半角片假名（0xFF61–0xFF9F）、半角谚文（0xFFA0–0xFFDC）与
     * 半角符号（0xFFE8–0xFFEE，East Asian Width = H），宽度为对应全宽字符的一半。
     */
    static boolean isHalfwidthForm(int codePoint) {
        return (codePoint >= 0xFF61 && codePoint <= 0xFF9F)
                || (codePoint >= 0xFFA0 && codePoint <= 0xFFDC)
                || (codePoint >= 0xFFE8 && codePoint <= 0xFFEE);
    }

    static double weightOf(int codePoint) {
        if (isWide(codePoint)) {
            return WIDE;
        }
        if (isHalfwidthForm(codePoint)) {
            return HALFWIDTH_FORM;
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
     * 计数按 code point 推进，返回值是相对 from 的 UTF-16 索引差；调用方的
     * {@code from + 返回值} 不会切断代理对。
     *
     * <p>from 不要求落在 code point 边界：落在代理对中间时，孤立代理项按普通窄字符
     * 计权（与 substring 语义一致），不会回退到代理对起点。负值或越界时返回 0。
     *
     * @param text      原文
     * @param from      起始下标（含），不要求对齐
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
     * <p>按 code point 回退；入口先把 endIndex 钳制到 {@code [0, text.length()]}，
     * 落在代理对中间时再回退到代理对起点，因此任何预算下都不会返回代理对中间的位置。
     * 调用方无需自行对齐或裁剪；text 为 null 时与 {@link #fitChars(String, double)}
     * 一致返回 0。
     *
     * <p>预算不足以容纳一个码点（或 maxWeight 非正）时返回对齐后的 endIndex：
     * 此时后缀为空、权重为 0。需要硬上限的调用方应把这种“无进展”结果当作
     * 没有可保留的字符（丢弃整个后缀），不要为了保留重叠而额外回退一个码点。
     */
    public static int fitCharsBefore(String text, int endIndex, double maxWeight) {
        if (text == null) {
            return 0;
        }
        int i = Math.max(0, Math.min(endIndex, text.length()));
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

    /**
     * ASCII 词字符（字母或数字）：英文词边界回退与句子拼接共用。
     */
    public static boolean isAsciiWordChar(char value) {
        return (value >= 'a' && value <= 'z')
                || (value >= 'A' && value <= 'Z')
                || (value >= '0' && value <= '9');
    }
}
