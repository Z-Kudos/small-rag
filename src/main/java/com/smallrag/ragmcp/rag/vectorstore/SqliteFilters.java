package com.smallrag.ragmcp.rag.vectorstore;

import org.springframework.ai.vectorstore.filter.Filter;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.IntPredicate;

/**
 * SQLite 向量库的过滤器工具：
 * <ul>
 *   <li>pushdown：只把 {@code doc_id} / {@code chunk_type} / {@code parent_id}
 *       的顶层 {@code AND(EQ(...))} 条件下推为 SQL WHERE，其余条件在 Java 层评估；</li>
 *   <li>兜底：任意表达式在 Java 层按 Spring AI {@link Filter.Expression} 语义评估，
 *       支持 EQ/NE/GT/GTE/LT/LTE/IN/NIN/NOT/AND/OR/ISNULL/ISNOTNULL。</li>
 * </ul>
 *
 * @author zjk
 */
final class SqliteFilters {

    private static final List<String> PUSHDOWN_COLUMNS = List.of("doc_id", "chunk_type", "parent_id");

    private SqliteFilters() {
    }

    record Eq(String column, String value) {
    }

    /**
     * 提取可下推的顶层 AND/EQ 约束；表达式形态不支持时返回 null。
     */
    static List<Eq> extractPushdown(Filter.Expression expression) {
        List<Eq> result = new ArrayList<>();
        if (expression == null) {
            return List.of();
        }
        if (!collect(expression, result)) {
            return null;
        }
        return result;
    }

    /**
     * @return WHERE 片段（列名来自白名单，值由调用方按顺序绑定，每条 Eq 一个 "?"）
     */
    static String pushdownWhere(List<Eq> pushdown) {
        StringBuilder where = new StringBuilder();
        for (Eq eq : pushdown) {
            // 列名白名单复验：Eq 可被同包代码直接构造，拼接 SQL 前必须再查一次，
            // 不能只依赖 extractPushdown 的前置检查（纵深防御）
            if (!PUSHDOWN_COLUMNS.contains(eq.column())) {
                throw new IllegalArgumentException("SQLite 下推列名不在白名单内: " + eq.column());
            }
            if (where.length() > 0) {
                where.append(" AND ");
            }
            where.append(eq.column()).append(" = ?");
        }
        return where.toString();
    }

    private static boolean collect(Filter.Expression expression, List<Eq> out) {
        Filter.ExpressionType type = expression.type();
        if (type == Filter.ExpressionType.EQ) {
            Eq eq = toEq(expression);
            if (eq == null) {
                return false;
            }
            out.add(eq);
            return true;
        }
        if (type == Filter.ExpressionType.AND) {
            // right() 的静态类型已是 Operand：与 left 一样直接转换
            Filter.Expression left = toExpression(expression.left());
            Filter.Expression right = toExpression(expression.right());
            return left != null && right != null && collect(left, out) && collect(right, out);
        }
        return false;
    }

    private static Filter.Expression toExpression(Filter.Operand operand) {
        if (operand instanceof Filter.Expression expression) {
            return expression;
        }
        if (operand instanceof Filter.Group group) {
            return group.content();
        }
        return null;
    }

    private static Eq toEq(Filter.Expression expression) {
        if (expression.left() instanceof Filter.Key key
                && PUSHDOWN_COLUMNS.contains(key.key())
                && expression.right() instanceof Filter.Value value
                && value.value() != null) {
            return new Eq(key.key(), String.valueOf(value.value()));
        }
        return null;
    }

    /**
     * Java 层评估任意过滤表达式。
     *
     * @param expression 过滤表达式（不得为 null）
     * @param metadata   行 metadata
     * @return 是否匹配
     * @throws IllegalArgumentException 表达式结构不支持时
     */
    static boolean matches(Filter.Expression expression, Map<String, Object> metadata) {
        Filter.ExpressionType type = expression.type();
        return switch (type) {
            case EQ -> equalsValue(metadata, keyOf(expression.left()), rightValue(expression.right()));
            case NE -> !equalsValue(metadata, keyOf(expression.left()), rightValue(expression.right()));
            case GT -> rangeMatches(metadata, keyOf(expression.left()), rightValue(expression.right()),
                    comparison -> comparison > 0);
            case GTE -> rangeMatches(metadata, keyOf(expression.left()), rightValue(expression.right()),
                    comparison -> comparison >= 0);
            case LT -> rangeMatches(metadata, keyOf(expression.left()), rightValue(expression.right()),
                    comparison -> comparison < 0);
            case LTE -> rangeMatches(metadata, keyOf(expression.left()), rightValue(expression.right()),
                    comparison -> comparison <= 0);
            case IN, NIN -> {
                Object raw = rightValue(expression.right());
                String key = keyOf(expression.left());
                List<Object> candidates = raw instanceof Collection<?> collection
                        ? new ArrayList<>(collection)
                        : raw instanceof Object[] array ? Arrays.asList(array)
                        : raw == null ? List.of() : List.of(raw);
                boolean found = candidates.stream().anyMatch(item -> equalsValue(metadata, key, item));
                // 显式分支，避免 type == IN == found 的左结合写法
                yield type == Filter.ExpressionType.IN ? found : !found;
            }
            case AND -> operandValue(expression.left(), metadata) && operandValue(expression.right(), metadata);
            case OR -> operandValue(expression.left(), metadata) || operandValue(expression.right(), metadata);
            case NOT -> !operandValue(expression.left(), metadata);
            case ISNULL -> isNull(metadata, keyOf(expression.left()));
            case ISNOTNULL -> !isNull(metadata, keyOf(expression.left()));
            default -> throw new IllegalArgumentException("SQLite 后端不支持的过滤类型: " + type);
        };
    }

    private static boolean operandValue(Filter.Operand operand, Map<String, Object> metadata) {
        Filter.Expression expression = toExpression(operand);
        if (expression == null) {
            throw new IllegalArgumentException("SQLite 后端不支持的过滤操作数: " + operand);
        }
        return matches(expression, metadata);
    }

    private static String keyOf(Filter.Operand operand) {
        if (operand instanceof Filter.Key key) {
            return key.key();
        }
        throw new IllegalArgumentException("SQLite 后端过滤条件左侧必须是字段名: " + operand);
    }

    private static Object rightValue(Filter.Operand operand) {
        if (operand instanceof Filter.Value value) {
            return value.value();
        }
        throw new IllegalArgumentException("SQLite 后端过滤条件右侧必须是字面量: " + operand);
    }

    /**
     * 等值判断：既兼容标量字段，也兼容数组字段（如 {@code tags}）——
     * 数组字段只要包含目标值即视为相等，与 Qdrant 的 Match.Any 语义一致。
     *
     * <p>数组元素与标量走同一比较逻辑（数值按数字比较）：否则 {@code List.of(1)} 与
     * 期望 {@code 1.0} 不相等，而标量 {@code 1} 与 {@code 1.0} 相等。
     */
    private static boolean equalsValue(Map<String, Object> metadata, String key, Object expected) {
        Object actual = metadata.get(key);
        if (expected == null) {
            return actual == null;
        }
        if (actual instanceof Collection<?> collection) {
            return collection.stream().anyMatch(item -> compareValues(item, expected) == 0);
        }
        if (actual instanceof Object[] array) {
            for (Object item : array) {
                if (compareValues(item, expected) == 0) {
                    return true;
                }
            }
            return false;
        }
        return compare(metadata, key, expected) == 0;
    }

    private static boolean isNull(Map<String, Object> metadata, String key) {
        // 与 Qdrant 的 IsNull 对齐：只认缺失 / null，空白字符串是普通值
        return metadata.get(key) == null;
    }

    /**
     * 范围比较：缺失字段不参与（返回 false，与 Qdrant range 语义一致）；
     * 数组字段任一元素满足即匹配。
     */
    private static boolean rangeMatches(Map<String, Object> metadata, String key, Object expected,
            IntPredicate test) {
        if (expected == null) {
            // 范围比较没有有意义的 null 语义：不命中，避免 GT(null) 命中任意非空值
            return false;
        }
        Object actual = metadata.get(key);
        if (actual == null) {
            return false;
        }
        if (actual instanceof Collection<?> collection) {
            return collection.stream().filter(Objects::nonNull)
                    .anyMatch(item -> test.test(compareValues(item, expected)));
        }
        if (actual instanceof Object[] array) {
            return Arrays.stream(array).filter(Objects::nonNull)
                    .anyMatch(item -> test.test(compareValues(item, expected)));
        }
        return test.test(compareValues(actual, expected));
    }

    /**
     * @return -1/0/1；null 值视为最小；仅当两侧都是 {@link Number} 时按数字比较，
     *         其余（含数字样字符串）按字符串精确比较，与 Qdrant keyword 语义一致
     */
    private static int compare(Map<String, Object> metadata, String key, Object expected) {
        return compareValues(metadata.get(key), expected);
    }

    private static int compareValues(Object actual, Object expected) {
        if (actual == null || expected == null) {
            if (actual == null && expected == null) {
                return 0;
            }
            return actual == null ? -1 : 1;
        }
        if (actual instanceof Number actualNumber && expected instanceof Number expectedNumber) {
            BigDecimal left = toNumber(actualNumber);
            BigDecimal right = toNumber(expectedNumber);
            if (left != null && right != null) {
                return left.compareTo(right);
            }
        }
        // 字符串保持精确比较：把 "0123" / "1e3" 当数字会让双后端结果分叉
        return String.valueOf(actual).compareTo(String.valueOf(expected));
    }

    private static BigDecimal toNumber(Number number) {
        // NaN/Infinity 也是 Number，但不是合法的 BigDecimal 文本：返回 null 退化为字符串比较。
        // 非 Number 不进入数值比较（唯一调用点 compareValues 已保证两侧都是 Number），
        // 字符串永不按数字解析——"0123" 与 123 不相等。
        try {
            return new BigDecimal(number.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
