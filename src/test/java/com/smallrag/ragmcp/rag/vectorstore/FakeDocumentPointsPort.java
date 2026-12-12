package com.smallrag.ragmcp.rag.vectorstore;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 测试用内存实现 {@link DocumentPointsPort}：记录调用历史，可配置返回值。
 *
 * <p>null / 空集合语义与真实实现一致：{@code deletePoints(null)} 与
 * {@code deletePoints(Set.of())} 都是空操作（不触发配置的失败）。
 *
 * @author zjk
 */
public final class FakeDocumentPointsPort implements DocumentPointsPort {

    /** findPointIds 的默认结果；默认 Optional.empty()（读取失败，走先删后写）。 */
    public Optional<Set<String>> findPointIdsResult = Optional.empty();

    /** 按 docId 覆盖 findPointIds 的结果；未配置的 docId 回退 {@link #findPointIdsResult}。 */
    public final Map<String, Optional<Set<String>>> findPointIdsResults = new LinkedHashMap<>();

    /** findPointIds 收到的 docId 调用顺序（验证调用方传入了正确的文档 id）。 */
    public final List<String> findPointIdsCalls = new ArrayList<>();

    /** fetchParents 的结果；默认空 map（触发父块缺失时的子块回退）。 */
    public Map<String, ParentPoint> parents = Map.of();

    /** cleanupOrphans 的结果。 */
    public CleanupResult cleanupResult = new CleanupResult(0, 0, 0);

    /** 非 null 时 deletePoints 抛出该异常。 */
    public IllegalStateException deleteFailure;

    /** 非 null 时 cleanupOrphans 抛出该异常。 */
    public IllegalStateException cleanupFailure;

    public final List<Set<String>> deletedBatches = new ArrayList<>();
    public int cleanupCalls;
    public int fetchParentsCalls;

    @Override
    public Optional<Set<String>> findPointIds(String docId) {
        findPointIdsCalls.add(docId);
        if (docId != null && findPointIdsResults.containsKey(docId)) {
            return findPointIdsResults.get(docId);
        }
        return findPointIdsResult;
    }

    @Override
    public void deletePoints(Set<String> pointIds) throws IllegalStateException {
        // 与 Qdrant/SQLite 实现一致：先判 null/空，再访问后端
        if (pointIds == null || pointIds.isEmpty()) {
            return;
        }
        if (deleteFailure != null) {
            throw deleteFailure;
        }
        deletedBatches.add(new LinkedHashSet<>(pointIds));
    }

    @Override
    public CleanupResult cleanupOrphans() throws IllegalStateException {
        cleanupCalls++;
        if (cleanupFailure != null) {
            throw cleanupFailure;
        }
        return cleanupResult;
    }

    @Override
    public Map<String, ParentPoint> fetchParents(Set<String> parentIds) {
        fetchParentsCalls++;
        return parents == null ? Map.of() : Map.copyOf(parents);
    }
}
