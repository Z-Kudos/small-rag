package com.smallrag.ragmcp.rag.chunking;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ChunkWindow} 的窗口参数归一化边界。
 *
 * @author zjk
 */
class ChunkWindowTest {

    @Test
    void normalizesSizeAndOverlap() {
        assertThat(ChunkWindow.normalizeSize(-3)).isEqualTo(1);
        assertThat(ChunkWindow.normalizeSize(0)).isEqualTo(1);
        assertThat(ChunkWindow.normalizeSize(80)).isEqualTo(80);

        assertThat(ChunkWindow.normalizeOverlap(100, -5)).isZero();
        assertThat(ChunkWindow.normalizeOverlap(100, 50)).isEqualTo(50);
        // overlap >= size 回落到 size/10
        assertThat(ChunkWindow.normalizeOverlap(100, 100)).isEqualTo(10);
        assertThat(ChunkWindow.normalizeOverlap(100, 250)).isEqualTo(10);

        // 显式上限（Markdown 用块大小的一半）在 10% 回落判断之前生效
        assertThat(ChunkWindow.normalizeOverlap(100, 80, 50)).isEqualTo(50);
        assertThat(ChunkWindow.normalizeOverlap(100, -5, 50)).isZero();
    }

    @Test
    void sizeOneFallsBackToZeroOverlap() {
        // size=1 时 10% 回落是 0：overlap 必须为 0，否则步进为 0 会死循环
        assertThat(ChunkWindow.normalizeOverlap(1, 1)).isZero();
        assertThat(ChunkWindow.normalizeOverlap(0, 5)).isZero();
    }

    @Test
    void maxOverlapAtOrAboveSizeStillFallsBackToTenPercent() {
        // F-6-9 组合边界：maxOverlap >= size 时上限不改变结果，overlap>=size 仍回落 10%
        assertThat(ChunkWindow.normalizeOverlap(100, 250, 150)).isEqualTo(10);
        // 对照顺序：上限先截断到 < size 时不触发回落——若先回落再套上限，
        // 这里会得到 10 而非 50（判别 normalizeOverlap 内“上限先行”的两行次序）
        assertThat(ChunkWindow.normalizeOverlap(100, 250, 50)).isEqualTo(50);
    }

    @Test
    void negativeMaxOverlapMeansNoOverlap() {
        assertThat(ChunkWindow.normalizeOverlap(100, 50, -1)).isZero();
    }
}
