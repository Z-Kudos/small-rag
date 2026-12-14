package com.smallrag.ragmcp.rag.eval;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 检索评测指标：hit@k（相关文档恰为 1 个时等价于 recall@k）、MRR、nDCG@k（binary relevance）。
 *
 * <p>只用文档 id 判断相关性；同一文档的多个片段只按首次出现计算一次。
 *
 * @author zjk
 */
final class EvalMetrics {

    private EvalMetrics() {
    }

    /**
     * hit@k：前 k 个结果中是否至少命中一个相关文档。
     *
     * <p>注意：当相关文档多于一个时这不是标准 recall@k（命中数/相关数），而是
     * 0/1 的命中率；需要真正的 recall 请另行实现。
     *
     * @param ranked   按相关性排序的文档 id
     * @param relevant 相关文档 id
     * @param k        截断位置
     * @return 0 或 1
     */
    static double hitAtK(List<String> ranked, Set<String> relevant, int k) {
        return firstRelevantRank(ranked, relevant, k) > 0 ? 1d : 0d;
    }

    /**
     * reciprocal rank：第一个相关文档排名的倒数。
     *
     * @param ranked   按相关性排序的文档 id
     * @param relevant 相关文档 id
     * @param k        截断位置
     * @return 0 ~ 1
     */
    static double reciprocalRank(List<String> ranked, Set<String> relevant, int k) {
        int rank = firstRelevantRank(ranked, relevant, k);
        return rank == 0 ? 0d : 1d / rank;
    }

    /**
     * nDCG@k（binary relevance，每个文档只计一次）。
     *
     * @param ranked   按相关性排序的文档 id
     * @param relevant 相关文档 id
     * @param k        截断位置
     * @return 0 ~ 1
     */
    static double ndcgAtK(List<String> ranked, Set<String> relevant, int k) {
        double dcg = 0d;
        for (Map.Entry<Integer, String> entry : deduplicatedPositions(ranked, k)) {
            if (relevant.contains(entry.getValue())) {
                dcg += 1d / (Math.log(entry.getKey() + 1) / Math.log(2));
            }
        }
        double idcg = 0d;
        for (int i = 1; i <= Math.min(k, relevant.size()); i++) {
            idcg += 1d / (Math.log(i + 1) / Math.log(2));
        }
        return idcg == 0d ? 0d : dcg / idcg;
    }

    /**
     * @param values 指标值
     * @return 平均值；空集合显式约定为 0（与“所有指标都是 0”不可区分，需要区分请返回 Optional）
     */
    static double mean(Collection<Double> values) {
        return values.stream().mapToDouble(Double::doubleValue).average().orElse(0d);
    }

    private static int firstRelevantRank(List<String> ranked, Set<String> relevant, int k) {
        for (Map.Entry<Integer, String> entry : deduplicatedPositions(ranked, k)) {
            if (relevant.contains(entry.getValue())) {
                return entry.getKey();
            }
        }
        return 0;
    }

    /**
     * 去重后的（1 基位置，文档 id）序列：null 与重复 id 不占位置。
     *
     * <p>nDCG 与 firstRelevantRank 共用同一套排名口径，避免两处去重规则漂移。
     */
    private static List<Map.Entry<Integer, String>> deduplicatedPositions(List<String> ranked, int k) {
        List<Map.Entry<Integer, String>> positions = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int position = 0;
        for (int i = 0; i < Math.min(k, ranked.size()); i++) {
            String docId = ranked.get(i);
            if (docId == null || !seen.add(docId)) {
                continue;
            }
            position++;
            positions.add(Map.entry(position, docId));
        }
        return positions;
    }
}
