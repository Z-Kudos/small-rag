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
    void deletePointsIgnoresNullAndEmptyLikeRealPorts() {
        FakeDocumentPointsPort port = new FakeDocumentPointsPort();
        port.deleteFailure = new IllegalStateException("backend down");

        // 真实实现先判空再访问后端：即使后端不可用，null/空集合也是空操作
        assertThatCode(() -> port.deletePoints(null)).doesNotThrowAnyException();
        assertThatCode(() -> port.deletePoints(Set.of())).doesNotThrowAnyException();
        assertThat(port.deletedBatches).isEmpty();

        assertThatThrownBy(() -> port.deletePoints(Set.of("p-1")))
                .isInstanceOf(IllegalStateException.class);
        assertThat(port.deletedBatches).isEmpty();
    }

    @Test
    void deletePointsRecordsACopyOfEachBatch() {
        FakeDocumentPointsPort port = new FakeDocumentPointsPort();
        Set<String> batch = new java.util.LinkedHashSet<>(java.util.List.of("p-1", "p-2"));

        port.deletePoints(batch);
        batch.add("p-3");

        // 区分度：不拷贝入参时，后续修改会污染已记录的批次
        assertThat(port.deletedBatches).containsExactly(
                new java.util.LinkedHashSet<>(java.util.List.of("p-1", "p-2")));
    }

    @Test
    void fetchParentsRecordsCallsAndReturnsDefensiveCopy() {
        FakeDocumentPointsPort port = new FakeDocumentPointsPort();
        ParentPoint parent = new ParentPoint("doc-1#p0", "uuid-1", "父块正文", null);
        port.parents = Map.of("doc-1#p0", parent);

        Map<String, ParentPoint> result = port.fetchParents(Set.of("doc-1#p0"));

        assertThat(port.fetchParentsCalls).isEqualTo(1);
        assertThat(result).containsEntry("doc-1#p0", parent);
        // 区分度：直接返回字段时调用方可修改 fake 状态
        assertThatThrownBy(() -> result.put("x", parent))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(port.parents).containsOnlyKeys("doc-1#p0");
    }
}
