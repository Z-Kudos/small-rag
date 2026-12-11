package com.smallrag.ragmcp.rag.vectorstore;

import org.junit.jupiter.api.Test;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.ai.vectorstore.filter.Filter;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class SqliteFiltersTest {

    @Test
    void inMatchesArrayValuedMetadata() {
        FilterExpressionBuilder builder = new FilterExpressionBuilder();
        Filter.Expression expression = builder.in("tags", "rag", "运维").build();

        assertThat(SqliteFilters.matches(expression, Map.of("tags", List.of("rag", "检索")))).isTrue();
        assertThat(SqliteFilters.matches(expression, Map.of("tags", List.of("其他")))).isFalse();
        assertThat(SqliteFilters.matches(expression, Map.of())).isFalse();
    }

    @Test
    void eqStillWorksForScalarMetadata() {
        Filter.Expression expression = new FilterExpressionBuilder().eq("chunk_type", "child").build();
        assertThat(SqliteFilters.matches(expression, Map.of("chunk_type", "child"))).isTrue();
        assertThat(SqliteFilters.matches(expression, Map.of("chunk_type", "parent"))).isFalse();
    }

    @Test
    void neOnArrayFieldNegatesAnyMatch() {
        Filter.Expression expression = new FilterExpressionBuilder().ne("tags", "rag").build();

        // 数组字段含目标值时 NE 应为 false（与 Qdrant must-not 语义一致），不得把列表字符串化比较
        assertThat(SqliteFilters.matches(expression, Map.of("tags", List.of("rag", "检索")))).isFalse();
        assertThat(SqliteFilters.matches(expression, Map.of("tags", List.of("其他")))).isTrue();
    }

    @Test
    void scalarInRhsIsTreatedAsSingleton() {
        Filter.Expression expression = new Filter.Expression(
                Filter.ExpressionType.IN, new Filter.Key("tags"), new Filter.Value("rag"));

        assertThat(SqliteFilters.matches(expression, Map.of("tags", List.of("rag")))).isTrue();
    }

    @Test
    void nullExpectedDoesNotMatchLiteralNullString() {
        Filter.Expression expression = new Filter.Expression(
                Filter.ExpressionType.EQ, new Filter.Key("tags"), new Filter.Value(null));

        assertThat(SqliteFilters.matches(expression, Map.of("tags", List.of("null")))).isFalse();
    }
}
