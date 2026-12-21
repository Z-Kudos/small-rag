package com.smallrag.ragmcp.rag.vectorstore;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link MetadataValues}：跨后端数值类型归一。
 *
 * @author zjk
 */
class MetadataValuesTest {

    @Test
    void normalizesIntegerFamiliesToLongAndFloatsToDouble() {
        // SQLite/Jackson 的小整数是 Integer，Qdrant 的 INTEGER_VALUE 是 long
        assertThat(MetadataValues.normalizeScalar(3)).isEqualTo(3L);
        assertThat(MetadataValues.normalizeScalar((short) 3)).isEqualTo(3L);
        assertThat(MetadataValues.normalizeScalar((byte) 3)).isEqualTo(3L);
        assertThat(MetadataValues.normalizeScalar(3L)).isEqualTo(3L);
        // 浮点统一为 Double：Qdrant 的 DOUBLE_VALUE 只有 double
        assertThat(MetadataValues.normalizeScalar(1.5f)).isEqualTo(1.5d);
        assertThat(MetadataValues.normalizeScalar(1.5d)).isEqualTo(1.5d);
        assertThat(MetadataValues.normalizeScalar("3")).isEqualTo("3");
        assertThat(MetadataValues.normalizeScalar(null)).isNull();
    }

    @Test
    void normalizedCopyIsImmutableAndToleratesNullValues() {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("n", 1);
        source.put("missing", null);

        Map<String, Object> copy = MetadataValues.normalizedCopy(source);

        assertThat(copy).containsEntry("n", 1L).containsEntry("missing", null);
        assertThatThrownBy(() -> copy.put("x", 1))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
