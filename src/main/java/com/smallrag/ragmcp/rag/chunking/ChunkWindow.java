package com.smallrag.ragmcp.rag.chunking;

/**
 * 切分窗口参数归一化：把调用方传入的 size / overlap 收敛到切分器可用的范围。
 *
 * <p>规则：
 * <ul>
 * <li>size 至少为 1；</li>
 * <li>overlap 负值视为 0；</li>
 * <li>overlap 不小于 size 时回落到 size/10，避免步进为 0；</li>
 * <li>可选的 maxOverlap 上限在回落判断之前截断（Markdown 的上限是块大小的一半）。</li>
 * </ul>
 *
 * @author zjk
 */
public final class ChunkWindow {

    /**
     * overlap 不小于 size 时的回退除数：回落到 size/10，避免步进为 0。
     */
    private static final int FALLBACK_OVERLAP_DIVISOR = 10;

    private ChunkWindow() {
    }

    /**
     * @param size 请求的窗口大小
     * @return 至少为 1 的有效窗口大小
     */
    public static int normalizeSize(int size) {
        return Math.max(1, size);
    }

    /**
     * @param size    请求的窗口大小
     * @param overlap 请求的重叠
     * @return 规范化后的重叠：负值视为 0，不小于 size 时回落到 size/10
     */
    public static int normalizeOverlap(int size, int overlap) {
        return normalizeOverlap(size, overlap, Integer.MAX_VALUE);
    }

    /**
     * 归一化重叠并应用调用方上限。
     *
     * <p>上限在“不小于 size 回落”判断之前生效，因此上限小于 size 时
     * （如 Markdown 的 size/2）不会触发 10% 回落（见类文档与
     * {@link #FALLBACK_OVERLAP_DIVISOR}）。
     *
     * @param size       请求的窗口大小
     * @param overlap    请求的重叠
     * @param maxOverlap 允许的最大重叠，负值视为 0
     * @return 规范化后的重叠
     */
    public static int normalizeOverlap(int size, int overlap, int maxOverlap) {
        int effectiveSize = normalizeSize(size);
        int effectiveOverlap = Math.min(Math.max(0, overlap), Math.max(0, maxOverlap));
        if (effectiveOverlap >= effectiveSize) {
            effectiveOverlap = effectiveSize / FALLBACK_OVERLAP_DIVISOR;
        }
        return effectiveOverlap;
    }
}
