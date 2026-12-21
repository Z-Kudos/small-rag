package com.smallrag.ragmcp.rag.vectorstore;

import io.qdrant.client.grpc.Common.PointId;
import io.qdrant.client.grpc.Points.ScrollPoints;
import io.qdrant.client.grpc.Points.ScrollResponse;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * {@link QdrantScrolls}：offset 去重防环（A→A 与 A→B→A）与分页终止。
 *
 * @author zjk
 */
class QdrantScrollsTest {

    private static ScrollPoints baseRequest() {
        return ScrollPoints.newBuilder().setCollectionName("c").setLimit(1).build();
    }

    private static ScrollResponse page(PointId next) {
        return ScrollResponse.newBuilder().setNextPageOffset(next).build();
    }

    private static PointId offset() {
        return PointId.newBuilder().setUuid(UUID.randomUUID().toString()).build();
    }

    @Test
    void consumesEveryPageUntilNoNextOffset() throws Exception {
        PointId a = offset();
        List<PointId> requested = new ArrayList<>();
        List<ScrollResponse> consumed = new ArrayList<>();

        boolean completed = QdrantScrolls.paginate(baseRequest(), request -> {
            PointId offset = request.hasOffset() ? request.getOffset() : null;
            requested.add(offset);
            return offset == null ? page(a) : ScrollResponse.getDefaultInstance();
        }, consumed::add);

        assertThat(completed).isTrue();
        assertThat(requested).containsExactly(null, a);
        assertThat(consumed).hasSize(2);
    }

    @Test
    void stopsOnSelfCycle() throws Exception {
        PointId a = offset();
        int[] calls = {0};

        boolean completed = assertTimeoutPreemptively(Duration.ofSeconds(5),
                () -> QdrantScrolls.paginate(baseRequest(), request -> {
                    calls[0]++;
                    return page(a);
                }, response -> {
                }));

        assertThat(completed).isFalse();
        assertThat(calls[0]).isEqualTo(2);
    }

    @Test
    void stopsOnTwoNodeCycle() throws Exception {
        PointId a = offset();
        PointId b = offset();
        int[] calls = {0};

        boolean completed = assertTimeoutPreemptively(Duration.ofSeconds(5),
                () -> QdrantScrolls.paginate(baseRequest(), request -> {
                    calls[0]++;
                    PointId offset = request.hasOffset() ? request.getOffset() : null;
                    if (offset == null) {
                        return page(a);
                    }
                    // A → B → A：只比较“下一页 == 本页”时永远不会终止
                    return offset.equals(a) ? page(b) : page(a);
                }, response -> {
                }));

        assertThat(completed).isFalse();
        assertThat(calls[0]).isEqualTo(3);
    }
}
