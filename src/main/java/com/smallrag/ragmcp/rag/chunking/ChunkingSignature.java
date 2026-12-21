package com.smallrag.ragmcp.rag.chunking;

import com.smallrag.ragmcp.config.RagProperties;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/**
 * 切分配置签名：只包含会影响切分结果的参数。
 *
 * <p>原始文档归档时记录该签名；应用启动时对比当前签名与归档签名，
 * 不一致就说明切分策略/参数变了，需要自动重切。刻意不包含
 * {@code semantic.batch-size} 这类只影响性能、不影响结果的参数。
 *
 * <p>canonical 串由若干 {@code |name=<长度>:<值>} 字段组成，列表字段为
 * {@code |name=<元素数>:<长度>:<元素>...}。长度是值的 UTF-16 字符数，
 * 长度前缀保证字段值中出现 {@code |} 或 {@code \u001f} 时仍可唯一解码，
 * 不会与另一种配置碰撞；同一组输入总是产生相同的串。
 *
 * @author zjk
 */
public final class ChunkingSignature {

    /**
     * 签名版本与项目版本同步。演进历史：v2→v3（子块前置 heading_path、
     * 语义切分改为段落感知 + 质心比较）→v4（移除 markdown 独立策略、semantic
     * 混合化）→v5→0.0.1（长度度量改为全宽字符当量、semantic 新增
     * breakpoint-percentile；父块改为独立 point 存储，子块不再携带 parent_text）
     * →0.0.2（已发布）→0.0.3（子块 point id 改为
     * {@code chunk:<docId>:<signature>:<index>} 确定性生成）→0.0.4（多形态部署，切分口径不变）
     * →0.0.5（版本同步，切分口径不变，升级触发一次全量重切）
     * →0.0.6（新增分类 / 标签元数据、TTL 与内存优化，切分口径仍不变，版本同步触发一次全量重切）
     * →v0.0.6-r2（overlap 改为全宽字符当量；semantic 签名纳入 embedding 模型身份）
     * →v0.0.6-r3（TextWeights 按 code point 计量并补增补平面 CJK / 谚文 Jamo 宽度）
     * →v0.0.6-r4（semantic 签名纳入 embedding 端点）
     * →v0.0.6-r5（canonical 字段改为长度前缀编码，消除分隔符碰撞；显式默认分隔符与
     * null/空列表等价；Qdrant 命名空间纳入 host:port）
     * →v0.0.6-r6（Markdown 解析边界收紧；semantic 合并消歧；overlap 进度守卫与
     * 下一块起点按 code point 前进；半角符号 0xFFE8–0xFFEE 计入半角宽度）。
     * →v0.0.6-r7（连续标题的祖先标题文本进入向量；needsSpace 左边界按码点回退；
     * 空白片段参与大小检查；超长单行硬切保留前导缩进；Markdown 解析边界收紧
     * （首行缩进、缩进围栏/水平线、未闭合数学块、frontmatter flow 序列）；
     * 表格/围栏/数学拆分预算按真实围栏权重统一）。
     * →v0.0.6-r8（句界识别接受句点后的闭引号/闭括号序列；缩写仅在词边界命中；
     * 所有格/缩写撇号不计入引号配对；增补平面全宽区间补齐；frontmatter 正文保留
     * 首行缩进、{@code $$$$} 视为单行数学、链接 title 支持单引号/括号、任意 scheme
     * 与协议相对地址不再视为本地链接；表格/围栏/数学拆分预算按真实权重预留，
     * 围栏/数学片段保留定界符缩进；recursive 硬切保留前导空白）。
     * →v0.0.6-r9（frontmatter 已知键启发式；末尾标题-only 分节保留；overlap 尾部按上限收敛；
     * Markdown 解析边界收紧（围栏行尾空白、未闭合数学块、缩进代码）；semantic 合并空白规范化；
     * 半角宽度区间与合并歧义复核）。
     * →v0.0.6-r10（第九轮切分行为变更清单：task-7-report.md §2 共 14 项，含 Setext 下划线缩进、
     * 多行段落+下划线、惰性续行、单列表格、CRLF 围栏、块标量相对缩进、默认分隔符单一来源、
     * 宽字符区间与句首引号回挂）。
     * →v0.0.7（版本同步，切分口径不变，升级触发一次全量重切）。
     * 版本号变化时旧归档会自动重切。
     *
     * <p>包级可见以便测试直接引用版本字面值，无需反射私有字段。
     */
    static final String VERSION = "v0.0.7";

    private ChunkingSignature() {
    }

    /**
     * @param properties 当前 RAG 配置
     * @return SHA-256 十六进制签名（不包含目标集合）
     */
    public static String of(RagProperties properties) {
        return of(properties, "");
    }

    /**
     * @param properties     当前 RAG 配置
     * @param collectionName 目标 Qdrant 集合；切换集合也应触发重切
     * @return SHA-256 十六进制签名
     */
    public static String of(RagProperties properties, String collectionName) {
        String canonical = canonical(properties, collectionName);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 不支持 SHA-256", e);
        }
    }

    private static String canonical(RagProperties properties, String collectionName) {
        RagProperties.Chunking chunking = properties.getChunking();
        // F-7-16：有效配置统一走纯解析层 ChunkingSettings，不再反向依赖 ChunkingService
        ChunkingStrategy strategy = ChunkingSettings.effectiveStrategy(properties);

        StringBuilder value = new StringBuilder();
        appendField(value, "version", VERSION);
        appendField(value, "collection", collectionName);
        appendField(value, "strategy", strategy);
        // F-7-13：switch 表达式且不落 default——新增策略枚举时编译失败，
        // 不再像语句 switch 那样静默漏算新策略参数、签名悄悄不随配置变化
        return switch (strategy) {
            case FIXED -> {
                int size = ChunkWindow.normalizeSize(properties.getChunkSize());
                appendField(value, "size", size);
                appendField(value, "overlap", ChunkWindow.normalizeOverlap(size, properties.getChunkOverlap()));
                yield value.toString();
            }
            case RECURSIVE -> {
                int size = ChunkWindow.normalizeSize(properties.getChunkSize());
                appendField(value, "size", size);
                appendField(value, "overlap", ChunkWindow.normalizeOverlap(size, properties.getChunkOverlap()));
                appendListField(value, "separators", ChunkingSettings.effectiveSeparators(
                        chunking.getRecursive().getSeparators()));
                yield value.toString();
            }
            case SEMANTIC -> {
                appendField(value, "max", ChunkingSettings.effectiveSemanticMaxChars(properties));
                appendField(value, "min", ChunkingSettings.effectiveSemanticMinChars(properties));
                appendField(value, "threshold", chunking.getSemantic().getSimilarityThreshold());
                appendField(value, "breakpoint-percentile", chunking.getSemantic().getBreakpointPercentile());
                appendField(value, "heading-separator", ChunkingSettings.effectiveHeadingSeparator(properties));
                appendField(value, "model", safeModel(properties));
                appendField(value, "endpoint", safeEndpoint(properties));
                yield value.toString();
            }
            case PARENT_CHILD -> {
                ChunkingSettings.Window parentWindow = ChunkingSettings.effectiveParentWindow(properties);
                ChunkingSettings.Window childWindow = ChunkingSettings.effectiveChildWindow(properties);
                appendField(value, "parent-size", parentWindow.size());
                appendField(value, "parent-overlap", parentWindow.overlap());
                appendField(value, "child-size", childWindow.size());
                appendField(value, "child-overlap", childWindow.overlap());
                appendField(value, "heading-separator", ChunkingSettings.effectiveHeadingSeparator(properties));
                yield value.toString();
            }
        };
    }

    /**
     * 追加字段 {@code |name=<长度>:<值>}；null 值编码为空串。
     */
    private static void appendField(StringBuilder target, String name, Object value) {
        String text = value == null ? "" : String.valueOf(value);
        target.append('|').append(name).append('=').append(text.length()).append(':').append(text);
    }

    /**
     * 追加列表字段 {@code |name=<元素数>:<长度>:<元素>...}：逐元素长度前缀，
     * 元素内部含 {@code \u001f} 时不会与多元素列表碰撞。
     */
    private static void appendListField(StringBuilder target, String name, List<String> values) {
        target.append('|').append(name).append('=').append(values.size()).append(':');
        for (String value : values) {
            String text = value == null ? "" : value;
            target.append(text.length()).append(':').append(text);
        }
    }

    private static String safeModel(RagProperties properties) {
        String model = properties.getEmbedding().getModel();
        return (model == null || model.isBlank()) ? "" : model.strip();
    }

    private static String safeEndpoint(RagProperties properties) {
        String endpoint = properties.getEmbedding().getBaseUrl();
        if (endpoint == null || endpoint.isBlank()) {
            return "";
        }
        String normalized = endpoint.strip();
        // 尾部斜杠不影响实际端点；但不能把 "https://" 剥成 "https:"
        while (normalized.length() > 1 && normalized.endsWith("/")
                && !normalized.endsWith("://")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        try {
            java.net.URI uri = java.net.URI.create(normalized);
            if (uri.getScheme() != null && uri.getRawAuthority() != null) {
                // scheme/host 大小写不敏感：统一小写，避免等价端点产生不同签名触发多余重切；
                // path 区分大小写，原样保留
                String path = uri.getRawPath() == null ? "" : uri.getRawPath();
                return uri.getScheme().toLowerCase(java.util.Locale.ROOT) + "://"
                        + uri.getRawAuthority().toLowerCase(java.util.Locale.ROOT) + path;
            }
        } catch (IllegalArgumentException e) {
            // 非法 URL 保留原样：只影响签名稳定性；启动校验会拒绝非法端点
        }
        return normalized;
    }
}
