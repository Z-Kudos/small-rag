package com.smallrag.ragmcp.rag.eval;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class EvalMetricsTest {

    @Test
    void computesHitMrrAndNdcg() {
        List<String> ranked = List.of("a", "b", "c");
        Set<String> relevant = Set.of("c");

        assertThat(EvalMetrics.hitAtK(ranked, relevant, 2)).isZero();
        assertThat(EvalMetrics.hitAtK(ranked, relevant, 3)).isEqualTo(1d);
        assertThat(EvalMetrics.reciprocalRank(ranked, relevant, 3)).isEqualTo(1d / 3);
        assertThat(EvalMetrics.ndcgAtK(ranked, relevant, 3))
                .isCloseTo(1d / (Math.log(4) / Math.log(2)), within(1e-9));
    }

    @Test
    void duplicatesDoNotInflateRank() {
        List<String> ranked = List.of("a", "a", "b");
        Set<String> relevant = Set.of("b");

        assertThat(EvalMetrics.reciprocalRank(ranked, relevant, 3)).isEqualTo(1d / 2);
        assertThat(EvalMetrics.ndcgAtK(ranked, relevant, 3))
                .isCloseTo(1d / (Math.log(3) / Math.log(2)), within(1e-9));
    }

    @Test
    void multipleRelevantDocumentsUseIdealDcgOverAllOfThem() {
        List<String> ranked = List.of("a", "b", "c");
        Set<String> relevant = Set.of("a", "c");

        // k=2 只看到 a：DCG=1，IDCG=1+1/log2(3)
        assertThat(EvalMetrics.ndcgAtK(ranked, relevant, 2))
                .isCloseTo(1d / (1d + 1d / (Math.log(3) / Math.log(2))), within(1e-9));
        // k=3：c 实际排第 3（折扣 log2(4)），而理想排名把它放在第 2（折扣 log2(3)）
        assertThat(EvalMetrics.ndcgAtK(ranked, relevant, 3))
                .isCloseTo((1d + 1d / 2d) / (1d + 1d / (Math.log(3) / Math.log(2))), within(1e-9));
        assertThat(EvalMetrics.hitAtK(ranked, relevant, 2)).isEqualTo(1d);
    }

    @Test
    void missingRelevantDocumentScoresZero() {
        List<String> ranked = List.of("a", "b");
        Set<String> relevant = Set.of("c");

        assertThat(EvalMetrics.hitAtK(ranked, relevant, 5)).isZero();
        assertThat(EvalMetrics.reciprocalRank(ranked, relevant, 5)).isZero();
        assertThat(EvalMetrics.ndcgAtK(ranked, relevant, 5)).isZero();
    }

    @Test
    void kLargerThanRankedSizeStillScoresPresentRelevantDocument() {
        // F-11-6：k 越界只测过负向（无相关时为 0）；相关文档存在时上界 Math.min(k, size)
        // 必须让满分可达，且不得越界取数
        assertThat(EvalMetrics.hitAtK(List.of("a"), Set.of("a"), 5)).isEqualTo(1d);
        assertThat(EvalMetrics.reciprocalRank(List.of("a"), Set.of("a"), 5)).isEqualTo(1d);
        assertThat(EvalMetrics.ndcgAtK(List.of("a"), Set.of("a"), 5)).isCloseTo(1d, within(1e-9));

        // 非首位命中 + 超大 k：hit 与 rr/ndcg 仍须区分（F-11-4 的语义区分点之一）
        assertThat(EvalMetrics.hitAtK(List.of("b", "a"), Set.of("a"), 5)).isEqualTo(1d);
        assertThat(EvalMetrics.reciprocalRank(List.of("b", "a"), Set.of("a"), 5)).isEqualTo(1d / 2);
        assertThat(EvalMetrics.ndcgAtK(List.of("b", "a"), Set.of("a"), 5))
                .isCloseTo(1d / (Math.log(3) / Math.log(2)), within(1e-9));
    }

    @Test
    void negativeKScoresZeroByConvention() {
        // 负 k 约定：与 k=0 同为 0，不取绝对值、不越界（F-11-6）
        List<String> ranked = List.of("a", "b");

        assertThat(EvalMetrics.hitAtK(ranked, Set.of("a"), -1)).isZero();
        assertThat(EvalMetrics.reciprocalRank(ranked, Set.of("a"), -1)).isZero();
        assertThat(EvalMetrics.ndcgAtK(ranked, Set.of("a"), -3)).isZero();
    }

    @Test
    void meanHandlesEmptyAndValues() {
        assertThat(EvalMetrics.mean(List.of())).isZero();
        assertThat(EvalMetrics.mean(List.of(1d, 0d, 0.5d))).isCloseTo(0.5d, within(1e-9));
    }

    @Test
    void boundaryInputsScoreZero() {
        List<String> ranked = List.of("a", "b");
        Set<String> relevant = Set.of("a");

        assertThat(EvalMetrics.hitAtK(ranked, relevant, 0)).isZero();
        assertThat(EvalMetrics.reciprocalRank(ranked, relevant, 0)).isZero();
        assertThat(EvalMetrics.ndcgAtK(ranked, relevant, 0)).isZero();

        assertThat(EvalMetrics.hitAtK(List.of(), relevant, 3)).isZero();
        assertThat(EvalMetrics.reciprocalRank(List.of(), relevant, 3)).isZero();
        assertThat(EvalMetrics.ndcgAtK(List.of(), relevant, 3)).isZero();

        assertThat(EvalMetrics.hitAtK(ranked, Set.of(), 3)).isZero();
        assertThat(EvalMetrics.reciprocalRank(ranked, Set.of(), 3)).isZero();
        assertThat(EvalMetrics.ndcgAtK(ranked, Set.of(), 3)).isZero();
    }

    @Test
    void nullElementsAreSkippedWithoutInflatingRank() {
        List<String> ranked = java.util.Arrays.asList(null, "a", null, "b");

        assertThat(EvalMetrics.hitAtK(ranked, Set.of("a"), 4)).isEqualTo(1d);
        assertThat(EvalMetrics.reciprocalRank(ranked, Set.of("b"), 4)).isEqualTo(1d / 2);
        assertThat(EvalMetrics.ndcgAtK(ranked, Set.of("b"), 4))
                .isCloseTo(1d / (Math.log(3) / Math.log(2)), within(1e-9));
    }
}
