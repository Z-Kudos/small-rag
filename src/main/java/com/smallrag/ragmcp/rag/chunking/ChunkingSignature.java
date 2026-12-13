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
     * 版本号变化时旧归档会自动重切。
     */
    private static final String VERSION = "v0.0.6-r6";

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
        ChunkingStrategy strategy = chunking.getStrategy() == null
                ? ChunkingStrategy.PARENT_CHILD
                : chunking.getStrategy();

        StringBuilder value = new StringBuilder();
        appendField(value, "version", VERSION);
        appendField(value, "collection", collectionName);
        appendField(value, "strategy", strategy);
        switch (strategy) {
            case FIXED -> {
                appendField(value, "size", properties.getChunkSize());
                appendField(value, "overlap", properties.getChunkOverlap());
            }
            case RECURSIVE -> {
                appendField(value, "size", properties.getChunkSize());
                appendField(value, "overlap", properties.getChunkOverlap());
                appendListField(value, "separators", ChunkingService.effectiveSeparators(
                        chunking.getRecursive().getSeparators()));
            }
            case SEMANTIC -> {
                appendField(value, "max", semanticMaxChars(properties));
                appendField(value, "min", chunking.getSemantic().getMinChunkChars());
                appendField(value, "threshold", chunking.getSemantic().getSimilarityThreshold());
                appendField(value, "breakpoint-percentile", chunking.getSemantic().getBreakpointPercentile());
                appendField(value, "heading-separator", safeHeadingSeparator(chunking));
                appendField(value, "model", safeModel(properties));
                appendField(value, "endpoint", safeEndpoint(properties));
            }
            case PARENT_CHILD -> {
                appendField(value, "parent-size", chunking.getParentChild().getParentSize());
                appendField(value, "parent-overlap", chunking.getParentChild().getParentOverlap());
                appendField(value, "child-size", chunking.getParentChild().getChildSize());
                appendField(value, "child-overlap", chunking.getParentChild().getChildOverlap());
                appendField(value, "heading-separator", safeHeadingSeparator(chunking));
            }
        }
        return value.toString();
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

    private static int semanticMaxChars(RagProperties properties) {
        int configured = properties.getChunking().getSemantic().getMaxChunkChars();
        return configured > 0 ? configured : properties.getChunkSize();
    }

    private static String safeHeadingSeparator(RagProperties.Chunking chunking) {
        String separator = chunking.getMarkdown().getHeadingSeparator();
        return (separator == null || separator.isBlank()) ? " > " : separator;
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
        // 尾部斜杠不影响实际端点，归一化避免 "https://x/v1" 与 "https://x/v1/" 触发多余重切
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }
}
