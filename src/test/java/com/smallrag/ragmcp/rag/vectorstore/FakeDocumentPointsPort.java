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
 * {@code deletePoints(Set.of())} 都是空操作（不触发配置的失败）；非空集合的元素必须是
 * 规范 UUID，否则抛 {@link IllegalArgumentException}；
 * {@code findPointIds(null/空白)} 返回空集；{@code fetchParents(null/空集合)} 返回空 map，
 * 其余情况只返回被请求的父块。所有入参都会记录，供测试断言调用方传值。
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

    /** 非 null 时 fetchParents 抛出该异常（F-3-2：取回异常路径）。 */
    public RuntimeException fetchParentsFailure;

    public final List<Set<String>> deletedBatches = new ArrayList<>();

    /** fetchParents 收到的 parentIds 调用顺序（null 原样记录，空集合记录为空集合）。 */
    public final List<Set<String>> fetchParentsCalls = new ArrayList<>();

    public int cleanupCalls;

    @Override
    public Optional<Set<String>> findPointIds(String docId) {
        findPointIdsCalls.add(docId);
        // 契约：null / 空白 docId 返回空集（不查库），不得回退到配置的默认结果
        if (docId == null || docId.isBlank()) {
            return Optional.of(Set.of());
        }
        if (findPointIdsResults.containsKey(docId)) {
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
        // 与真实实现一致：元素必须是规范 UUID，非法元素先失败
        for (String pointId : pointIds) {
            PointIds.parsePointId(pointId);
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
        fetchParentsCalls.add(parentIds == null ? null : new LinkedHashSet<>(parentIds));
        if (fetchParentsFailure != null) {
            throw fetchParentsFailure;
        }
        // 契约：null / 空集合返回空 map；否则只返回被请求的父块
        if (parentIds == null || parentIds.isEmpty() || parents == null) {
            return Map.of();
        }
        Map<String, ParentPoint> requested = new LinkedHashMap<>();
        for (String parentId : parentIds) {
            ParentPoint parent = parents.get(parentId);
            if (parent != null) {
                requested.put(parentId, parent);
            }
        }
        return Map.copyOf(requested);
    }
}
