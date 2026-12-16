package com.smallrag.ragmcp.rag.vectorstore;

import org.junit.jupiter.api.Test;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.ai.vectorstore.filter.Filter;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link SqliteFilters} 对 Filter 表达式的求值语义（数组字段、标量、组合子）。
 *
 * @author zjk
 */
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

    @Test
    void pushdownExtractsWhitelistedTopLevelAndEq() {
        Filter.Expression expression = new Filter.Expression(Filter.ExpressionType.AND,
                new Filter.Expression(Filter.ExpressionType.EQ,
                        new Filter.Key("doc_id"), new Filter.Value("doc-1")),
                new Filter.Group(new Filter.Expression(Filter.ExpressionType.AND,
                        new Filter.Expression(Filter.ExpressionType.EQ,
                                new Filter.Key("chunk_type"), new Filter.Value("child")),
                        new Filter.Expression(Filter.ExpressionType.EQ,
                                new Filter.Key("parent_id"), new Filter.Value("doc-1#p0")))));

        List<SqliteFilters.Eq> pushdown = SqliteFilters.extractPushdown(expression);

        assertThat(pushdown).containsExactly(
                new SqliteFilters.Eq("doc_id", "doc-1"),
                new SqliteFilters.Eq("chunk_type", "child"),
                new SqliteFilters.Eq("parent_id", "doc-1#p0"));
        assertThat(SqliteFilters.pushdownWhere(pushdown))
                .isEqualTo("doc_id = ? AND chunk_type = ? AND parent_id = ?");
    }

    @Test
    void pushdownRejectsNonWhitelistedColumnsAndOrShapes() {
        Filter.Expression nonWhitelisted = new Filter.Expression(Filter.ExpressionType.EQ,
                new Filter.Key("tags"), new Filter.Value("rag"));
        Filter.Expression or = new Filter.Expression(Filter.ExpressionType.OR,
                new Filter.Expression(Filter.ExpressionType.EQ,
                        new Filter.Key("doc_id"), new Filter.Value("a")),
                new Filter.Expression(Filter.ExpressionType.EQ,
                        new Filter.Key("doc_id"), new Filter.Value("b")));

        assertThat(SqliteFilters.extractPushdown(nonWhitelisted)).isNull();
        assertThat(SqliteFilters.extractPushdown(or)).isNull();
    }

    @Test
    void pushdownWhereRevalidatesColumnWhitelist() {
        // Eq 可由同包代码直接构造：列名白名单必须在拼接 SQL 前复验，不能只依赖 extractPushdown
        assertThatThrownBy(() -> SqliteFilters.pushdownWhere(
                List.of(new SqliteFilters.Eq("doc_id = 1 OR 1=1 --", "x"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SqliteFilters.pushdownWhere(
                List.of(new SqliteFilters.Eq("tags", "rag"))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rangeOnMissingFieldDoesNotMatch() {
        Filter.Expression lessThan = new Filter.Expression(Filter.ExpressionType.LT,
                new Filter.Key("score"), new Filter.Value(5));

        // 区分度：旧实现把缺失字段当最小值，LT 会错误命中
        assertThat(SqliteFilters.matches(lessThan, Map.of())).isFalse();
        assertThat(SqliteFilters.matches(lessThan, Map.of("score", 3))).isTrue();
        assertThat(SqliteFilters.matches(lessThan, Map.of("score", 7))).isFalse();
    }

    @Test
    void rangeOnArrayFieldMatchesAnyElement() {
        Filter.Expression greaterThan = new Filter.Expression(Filter.ExpressionType.GT,
                new Filter.Key("score"), new Filter.Value(1));

        assertThat(SqliteFilters.matches(greaterThan, Map.of("score", List.of(-1, 2)))).isTrue();
        assertThat(SqliteFilters.matches(greaterThan, Map.of("score", List.of(-1, 0)))).isFalse();
    }

    @Test
    void isNullOnlyMatchesMissingOrNullLikeQdrant() {
        Filter.Expression isNull = new Filter.Expression(Filter.ExpressionType.ISNULL,
                new Filter.Key("tags"), null);

        assertThat(SqliteFilters.matches(isNull, Map.of())).isTrue();
        // 空白字符串是普通值：Qdrant IsNull 不会命中
        assertThat(SqliteFilters.matches(isNull, Map.of("tags", " "))).isFalse();
        assertThat(SqliteFilters.matches(isNull, Map.of("tags", "rag"))).isFalse();
    }

    @Test
    void arrayElementsUseNumericComparisonLikeScalars() {
        Filter.Expression expression = new Filter.Expression(Filter.ExpressionType.EQ,
                new Filter.Key("score"), new Filter.Value(1.0));

        // 标量 1 == 1.0；数组元素同样按数字比较，而不是字符串 "1" vs "1.0"
        assertThat(SqliteFilters.matches(expression, Map.of("score", 1))).isTrue();
        assertThat(SqliteFilters.matches(expression, Map.of("score", List.of(1)))).isTrue();
        assertThat(SqliteFilters.matches(expression, Map.of("score", List.of(2)))).isFalse();
    }

    @Test
    void numericLookingStringsStayExactStringsLikeQdrantKeywordMatch() {
        Filter.Expression eq = new FilterExpressionBuilder().eq("doc_id", "0123").build();

        // Qdrant 的 keyword 匹配是精确字符串：不得把 "0123" 当数字命中 123
        assertThat(SqliteFilters.matches(eq, Map.of("doc_id", 123))).isFalse();
        assertThat(SqliteFilters.matches(eq, Map.of("doc_id", "0123"))).isTrue();
        assertThat(SqliteFilters.matches(eq, Map.of("doc_id", "123"))).isFalse();
        // 指数形式同理
        assertThat(SqliteFilters.matches(new FilterExpressionBuilder().eq("doc_id", "1e3").build(),
                Map.of("doc_id", 1000))).isFalse();
    }

    @Test
    void ninOnArrayFieldIsTrueOnlyWhenNoElementMatches() {
        Filter.Expression expression = new FilterExpressionBuilder().nin("tags", "rag").build();

        assertThat(SqliteFilters.matches(expression, Map.of("tags", List.of("rag", "检索")))).isFalse();
        assertThat(SqliteFilters.matches(expression, Map.of("tags", List.of("其他")))).isTrue();
        assertThat(SqliteFilters.matches(expression, Map.of("tags", "rag"))).isFalse();
        assertThat(SqliteFilters.matches(expression, Map.of())).isTrue();
    }

    @Test
    void notAndOrComposeNestedExpressions() {
        FilterExpressionBuilder builder = new FilterExpressionBuilder();
        Filter.Expression expression = builder.and(
                builder.not(builder.eq("chunk_type", "parent")),
                builder.or(builder.eq("doc_id", "d1"), builder.eq("doc_id", "d2"))).build();

        assertThat(SqliteFilters.matches(expression,
                Map.of("chunk_type", "child", "doc_id", "d1"))).isTrue();
        assertThat(SqliteFilters.matches(expression,
                Map.of("chunk_type", "child", "doc_id", "d2"))).isTrue();
        assertThat(SqliteFilters.matches(expression,
                Map.of("chunk_type", "parent", "doc_id", "d1"))).isFalse();
        assertThat(SqliteFilters.matches(expression,
                Map.of("chunk_type", "child", "doc_id", "d3"))).isFalse();
    }

    @Test
    void nonFiniteNumbersFallBackToStringComparisonInsteadOfThrowing() {
        Filter.Expression eqNan = new Filter.Expression(Filter.ExpressionType.EQ,
                new Filter.Key("score"), new Filter.Value(Double.NaN));
        // NaN/Infinity 是 Number 但不是 BigDecimal 可解析的数字：必须退化为字符串比较
        assertThat(SqliteFilters.matches(eqNan, Map.of("score", Double.NaN))).isTrue();
        assertThat(SqliteFilters.matches(eqNan, Map.of("score", 1.0))).isFalse();

        Filter.Expression gtInfinity = new Filter.Expression(Filter.ExpressionType.GT,
                new Filter.Key("score"), new Filter.Value(Double.POSITIVE_INFINITY));
        assertThat(SqliteFilters.matches(gtInfinity, Map.of("score", 1.0))).isFalse();
    }

    @Test
    void unsupportedOperandShapesThrowIllegalArgument() {
        // F-8-9：matches 的不支持形态必须显式抛 IllegalArgumentException（静默降级会把
        // 过滤错误伪装成“不匹配”）。注：ExpressionType 枚举当前 13 个值全部被 switch
        // 覆盖，default 分支不可触发；这里锁定可达的不支持操作数/键/值形态分支。
        Filter.Expression andWithKeyOperand = new Filter.Expression(Filter.ExpressionType.AND,
                new Filter.Key("x"),
                new Filter.Expression(Filter.ExpressionType.EQ,
                        new Filter.Key("k"), new Filter.Value("v")));
        assertThatThrownBy(() -> SqliteFilters.matches(andWithKeyOperand, Map.of("k", "v")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不支持的过滤操作数");

        Filter.Expression eqWithValueKey = new Filter.Expression(Filter.ExpressionType.EQ,
                new Filter.Value("x"), new Filter.Value("v"));
        assertThatThrownBy(() -> SqliteFilters.matches(eqWithValueKey, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("必须是字段名");

        Filter.Expression eqWithKeyValue = new Filter.Expression(Filter.ExpressionType.EQ,
                new Filter.Key("k"), new Filter.Key("v"));
        assertThatThrownBy(() -> SqliteFilters.matches(eqWithKeyValue, Map.of("k", "v")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("必须是字面量");
    }

    @Test
    void gteMatchesScalarAndAnyArrayElement() {
        Filter.Expression expression = new Filter.Expression(Filter.ExpressionType.GTE,
                new Filter.Key("score"), new Filter.Value(5));

        assertThat(SqliteFilters.matches(expression, Map.of("score", 5))).isTrue();
        assertThat(SqliteFilters.matches(expression, Map.of("score", 4))).isFalse();
        assertThat(SqliteFilters.matches(expression, Map.of("score", List.of(1, 6)))).isTrue();
        assertThat(SqliteFilters.matches(expression, Map.of("score", List.of(1, 2)))).isFalse();
        assertThat(SqliteFilters.matches(expression, Map.of())).isFalse();
    }
}
