package com.smallrag.ragmcp.rag.vectorstore;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link FakeDocumentPointsPort} 的契约测试：记录入参、按文档配置结果，
 * 且 null/空集合语义与真实 {@link DocumentPointsPort} 实现一致。
 *
 * @author zjk
 */
class FakeDocumentPointsPortTest {

    @Test
    void recordsFindPointIdsArgumentsAndSupportsPerDocumentResults() {
        FakeDocumentPointsPort port = new FakeDocumentPointsPort();
        port.findPointIdsResult = Optional.of(Set.of("fallback"));
        port.findPointIdsResults.put("doc-2", Optional.of(Set.of("p-2")));

        // 区分度：不记录调用或忽略 per-doc 配置时，下面的断言失败
        assertThat(port.findPointIds("doc-1")).contains(Set.of("fallback"));
        assertThat(port.findPointIds("doc-2")).contains(Set.of("p-2"));
        assertThat(port.findPointIdsCalls).containsExactly("doc-1", "doc-2");
    }

    @Test
    void findPointIdsReturnsEmptySetForNullOrBlankWithoutFallingBackToConfiguredResult() {
        FakeDocumentPointsPort port = new FakeDocumentPointsPort();
        port.findPointIdsResult = Optional.of(Set.of("stale"));

        // 区分度：删掉 fake 的空值分支后，这里会拿到配置的 "stale" 或 Optional.empty
        assertThat(port.findPointIds(null)).contains(Set.of());
        assertThat(port.findPointIds("  ")).contains(Set.of());
        assertThat(port.findPointIdsCalls).containsExactly(null, "  ");
    }

    @Test
    void deletePointsIgnoresNullAndEmptyLikeRealPorts() {
        FakeDocumentPointsPort port = new FakeDocumentPointsPort();
        port.deleteFailure = new IllegalStateException("backend down");

        // 真实实现先判空再访问后端：即使后端不可用，null/空集合也是空操作
        assertThatCode(() -> port.deletePoints(null)).doesNotThrowAnyException();
        assertThatCode(() -> port.deletePoints(Set.of())).doesNotThrowAnyException();
        assertThat(port.deletedBatches).isEmpty();

        assertThatThrownBy(() -> port.deletePoints(Set.of(java.util.UUID.randomUUID().toString())))
                .isInstanceOf(IllegalStateException.class);
        assertThat(port.deletedBatches).isEmpty();
    }

    @Test
    void deletePointsRejectsNonUuidElementsLikeRealPorts() {
        FakeDocumentPointsPort port = new FakeDocumentPointsPort();

        assertThatThrownBy(() -> port.deletePoints(Set.of("p-1")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("UUID");
        assertThat(port.deletedBatches).isEmpty();
    }

    @Test
    void deletePointsRecordsACopyOfEachBatch() {
        FakeDocumentPointsPort port = new FakeDocumentPointsPort();
        String first = java.util.UUID.randomUUID().toString();
        String second = java.util.UUID.randomUUID().toString();
        Set<String> batch = new java.util.LinkedHashSet<>(java.util.List.of(first, second));

        port.deletePoints(batch);
        batch.add(java.util.UUID.randomUUID().toString());

        // 区分度：不拷贝入参时，后续修改会污染已记录的批次
        assertThat(port.deletedBatches).containsExactly(
                new java.util.LinkedHashSet<>(java.util.List.of(first, second)));
    }

    @Test
    void fetchParentsRecordsCallsAndReturnsDefensiveCopy() {
        FakeDocumentPointsPort port = new FakeDocumentPointsPort();
        ParentPoint parent = new ParentPoint("doc-1#p0", "uuid-1", "父块正文", null);
        // 可变 map：若 fake 直接返回字段，下面的“调用后修改字段”会污染返回值
        port.parents = new java.util.LinkedHashMap<>(Map.of("doc-1#p0", parent));

        Map<String, ParentPoint> result = port.fetchParents(Set.of("doc-1#p0"));
        port.parents.put("doc-2#p0", new ParentPoint("doc-2#p0", "uuid-2", "另一个父块", null));

        assertThat(port.fetchParentsCalls).containsExactly(Set.of("doc-1#p0"));
        assertThat(result).containsOnlyKeys("doc-1#p0");
        // 区分度：直接返回字段时，result 会看到上面新增的 doc-2#p0
        assertThat(result.get("doc-2#p0")).isNull();
    }

    @Test
    void fetchParentsFiltersByRequestedIdsAndTreatsNullOrEmptyAsEmptyMap() {
        FakeDocumentPointsPort port = new FakeDocumentPointsPort();
        ParentPoint first = new ParentPoint("doc-1#p0", "uuid-1", "父块一", null);
        ParentPoint second = new ParentPoint("doc-1#p1", "uuid-2", "父块二", null);
        port.parents = Map.of("doc-1#p0", first, "doc-1#p1", second);

        // 区分度：不按入参过滤时，下面两个断言都会拿到全部父块
        assertThat(port.fetchParents(Set.of("doc-1#p0"))).containsOnlyKeys("doc-1#p0");
        assertThat(port.fetchParents(Set.of("doc-1#p1"))).containsOnlyKeys("doc-1#p1");
        assertThat(port.fetchParents(Set.of("missing"))).isEmpty();
        assertThat(port.fetchParents(null)).isEmpty();
        assertThat(port.fetchParents(Set.of())).isEmpty();
        assertThat(port.fetchParentsCalls).containsExactly(
                Set.of("doc-1#p0"), Set.of("doc-1#p1"), Set.of("missing"), null, Set.of());
    }
}
