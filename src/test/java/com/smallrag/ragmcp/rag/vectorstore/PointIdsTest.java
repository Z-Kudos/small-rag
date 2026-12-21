package com.smallrag.ragmcp.rag.vectorstore;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link PointIds} 的黄金值测试：point id 是跨重启、跨版本的数据寻址契约，
 * 一旦格式变化，旧 point 会被静默孤立（父块展开失效、图边指向不存在的节点）。
 *
 * <p>黄金 UUID 由当前实现（{@code UUID.nameUUIDFromBytes} + 前缀/分隔符）生成后固化；
 * 修改前缀、分隔符、字段顺序或改用 UUID v5 都会让这些断言失败。
 *
 * @author zjk
 */
class PointIdsTest {

    @Test
    void parentPointUuidPinsGoldenValue() {
        assertThat(PointIds.parentPointUuid("p-1"))
                .hasToString("4cb2feba-00a1-33d6-a1a3-c5c3b7ebae5d");
    }

    @Test
    void chunkPointUuidPinsGoldenValue() {
        assertThat(PointIds.chunkPointUuid("d-1", "sig", 3))
                .hasToString("2e51cb00-c91a-32e1-b86e-adfe075ea1af");
    }

    @Test
    void sameInputsProduceTheSameUuid() {
        assertThat(PointIds.parentPointUuid("doc-1#p0"))
                .isEqualTo(PointIds.parentPointUuid("doc-1#p0"))
                .hasToString("b3348585-1138-3ff2-b70a-a57ac3ffccaf");
        assertThat(PointIds.chunkPointUuid("doc-1", "sig", 0))
                .isEqualTo(PointIds.chunkPointUuid("doc-1", "sig", 0));
    }

    @Test
    void differentChunkCoordinatesProduceDifferentUuids() {
        UUID base = PointIds.chunkPointUuid("doc-1", "sig", 0);

        assertThat(base)
                .isNotEqualTo(PointIds.chunkPointUuid("doc-2", "sig", 0))
                .isNotEqualTo(PointIds.chunkPointUuid("doc-1", "other-sig", 0))
                .isNotEqualTo(PointIds.chunkPointUuid("doc-1", "sig", 1));
    }

    @Test
    void strictParsingRejectsLenientJdkForms() {
        UUID canonical = UUID.randomUUID();
        assertThat(PointIds.parsePointId(canonical.toString())).isEqualTo(canonical);
        // JDK UUID.fromString 接受这些非规范形式：直接发给 Qdrant 会命中无关 point
        assertThat(PointIds.tryParsePointId("1-1-1-1-1")).isEmpty();
        assertThat(PointIds.tryParsePointId("not-a-uuid")).isEmpty();
        assertThat(PointIds.tryParsePointId(null)).isEmpty();
        // 大写是同一 UUID 的另一种拼写：允许解析，调用方负责规范化
        assertThat(PointIds.parsePointId(canonical.toString().toUpperCase())).isEqualTo(canonical);
        assertThatThrownBy(() -> PointIds.parsePointId("1-1-1-1-1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("规范 UUID");
    }

    @Test
    void parentAndChunkNamespacesDoNotCollide() {
        // 区分度：去掉前缀时两条 UUID 与无前缀输入完全相同
        assertThat(PointIds.parentPointUuid("x")).isNotEqualTo(
                UUID.nameUUIDFromBytes("x".getBytes(StandardCharsets.UTF_8)));
        assertThat(PointIds.chunkPointUuid("x", "", 0)).isNotEqualTo(
                UUID.nameUUIDFromBytes("x::0".getBytes(StandardCharsets.UTF_8)));
    }
}
