package com.smallrag.ragmcp.rag.chunking;

import com.smallrag.ragmcp.config.RagProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 按配置选择切分策略，把纯文本转成待入库的片段。
 *
 * <p>所有策略最终都输出“可写入向量库的片段列表”。Parent-Child 额外输出
 * 父块片段：父块作为独立 point（{@code chunk_type=parent}，id 由 parent_id
 * 确定性生成）与子块同集合写入，子块只携带 {@code parent_id}，检索命中后
 * 按 id 取回父块正文。
 *
 * @author zjk
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ChunkingService {

    // ---- metadata 键与取值：字段名与 chunk_type 取值分组，跨类引用只走常量 ----

    /** 片段类型字段。 */
    public static final String FIELD_CHUNK_TYPE = "chunk_type";
    /** 父块 id 字段（子块与父块 point 共用）。 */
    public static final String FIELD_PARENT_ID = "parent_id";
    /** 父块序号字段。 */
    public static final String FIELD_PARENT_INDEX = "parent_index";
    /** 片段内 Markdown 链接目标（JSON array）。 */
    public static final String FIELD_LINKS = "links";

    /** 普通片段。 */
    public static final String CHUNK_TYPE_CHUNK = "chunk";
    /** Parent-Child 子块。 */
    public static final String CHUNK_TYPE_CHILD = "child";
    /** Parent-Child 父块（独立 point）。 */
    public static final String CHUNK_TYPE_PARENT = "parent";

    /** Markdown 标题行：前置 heading_path 时用来判断首行是否已是标题。 */
    private static final Pattern HEADING_LINE = Pattern.compile("^#{1,6}\\s.*");

    private final RagProperties properties;
    private final EmbeddingModel embeddingModel;

    /**
     * 默认标题路径分隔符：未配置或空白时使用。
     * 实现在 {@link ChunkingSettings}（F-7-16：纯解析层），此处仅保留公开常量入口。
     */
    public static final String DEFAULT_HEADING_SEPARATOR = ChunkingSettings.DEFAULT_HEADING_SEPARATOR;

    /**
     * 有效分隔符：null 或空列表回落到内置默认值。
     *
     * <p>委托 {@link ChunkingSettings}（F-7-16），切分器与 {@link ChunkingSignature}
     * 共用同一函数，保证“显式配置默认列表”与“未配置”产生相同签名（不触发多余重切），
     * 而真实变化仍会改变签名。
     *
     * @param configured 配置的分隔符列表，可为 null
     * @return 实际参与切分的分隔符列表
     */
    public static List<String> effectiveSeparators(List<String> configured) {
        return ChunkingSettings.effectiveSeparators(configured);
    }

    /**
     * 有效切分策略：null 回落到 {@link ChunkingStrategy#PARENT_CHILD}。
     *
     * <p>委托 {@link ChunkingSettings}，是切分器与签名唯一来源，避免两处默认值漂移。
     *
     * @param properties 当前 RAG 配置
     * @return 实际参与切分的策略
     */
    public static ChunkingStrategy effectiveStrategy(RagProperties properties) {
        return ChunkingSettings.effectiveStrategy(properties);
    }

    /**
     * 有效语义切分上限：委托 {@link ChunkingSettings}。
     *
     * @param properties 当前 RAG 配置
     * @return 实际参与语义切分的单块上限
     */
    public static int effectiveSemanticMaxChars(RagProperties properties) {
        return ChunkingSettings.effectiveSemanticMaxChars(properties);
    }

    /**
     * 有效语义切分下限：委托 {@link ChunkingSettings}，
     * 避免“下限大于上限”这种实际等价配置产生不同签名。
     *
     * @param properties 当前 RAG 配置
     * @return 实际参与语义切分的单块目标最小长度
     */
    public static int effectiveSemanticMinChars(RagProperties properties) {
        return ChunkingSettings.effectiveSemanticMinChars(properties);
    }

    /**
     * 有效标题路径分隔符：委托 {@link ChunkingSettings}。
     *
     * @param properties 当前 RAG 配置
     * @return 实际参与 heading_path 拼接的分隔符
     */
    public static String effectiveHeadingSeparator(RagProperties properties) {
        return ChunkingSettings.effectiveHeadingSeparator(properties);
    }

    /**
     * 有效标题路径分隔符：委托 {@link ChunkingSettings}。
     *
     * @param configured 配置的分隔符，可为 null
     * @return 实际参与 heading_path 拼接的分隔符
     */
    public static String effectiveHeadingSeparator(String configured) {
        return ChunkingSettings.effectiveHeadingSeparator(configured);
    }

    /**
     * @param text       原文
     * @param documentId 本次入库的文档 id，用于生成稳定的 parent_id
     * @return 片段列表与父块数量（非 Parent-Child 策略为 0）
     */
    public ChunkingResult chunk(String text, String documentId) {
        ChunkingStrategy strategy = strategy();
        log.debug("使用切分策略 {}: textLength={}, documentId={}",
                strategy, text == null ? 0 : text.length(), documentId);

        return switch (strategy) {
            case FIXED -> new ChunkingResult(withLinks(fixed(text)), List.of());
            case RECURSIVE -> new ChunkingResult(withLinks(recursive(text)), List.of());
            case SEMANTIC -> new ChunkingResult(withLinks(semantic(text)), List.of());
            case PARENT_CHILD -> parentChild(text, documentId);
        };
    }

    /**
     * 当前配置的切分策略，空值回落到 PARENT_CHILD。
     *
     * @return 实际参与切分的策略
     */
    public ChunkingStrategy strategy() {
        return effectiveStrategy(properties);
    }

    private List<TextChunk> fixed(String text) {
        List<String> parts = TextChunker.chunk(text, properties.getChunkSize(), properties.getChunkOverlap());
        return toPlainChunks(parts);
    }

    private List<TextChunk> recursive(String text) {
        List<String> parts = RecursiveTextChunker.chunk(
                text,
                properties.getChunkSize(),
                properties.getChunkOverlap(),
                separators());
        return toPlainChunks(parts);
    }

    /**
     * 语义切分：Markdown 结构分节 + 节内文本块与累积质心的相似度合并。
     */
    private List<TextChunk> semantic(String text) {
        RagProperties.Semantic config = properties.getChunking().getSemantic();
        return withChunkType(prependHeadingPath(MarkdownChunker.chunkSemantic(
                text,
                Map.of(),
                embeddingModel,
                new MarkdownChunker.SemanticOptions(
                        effectiveSemanticMaxChars(properties),
                        effectiveSemanticMinChars(properties),
                        effectiveHeadingSeparator(properties),
                        config.getSimilarityThreshold(),
                        config.getBreakpointPercentile(),
                        config.getBatchSize()))));
    }

    private ChunkingResult parentChild(String text, String documentId) {
        if (documentId == null || documentId.isBlank()) {
            // 否则 parent_id 会变成字面量 "null#p0" / " #p0"，父块与子块无法按文档归属
            throw new IllegalArgumentException(
                    "Parent-Child 切分需要非空的 documentId（用于生成 parent_id）");
        }
        String separator = effectiveHeadingSeparator(properties);
        ChunkingSettings.Window parentWindow = ChunkingSettings.effectiveParentWindow(properties);
        ChunkingSettings.Window childWindow = ChunkingSettings.effectiveChildWindow(properties);
        List<TextChunk> parents = MarkdownChunker.chunk(
                text,
                parentWindow.size(),
                parentWindow.overlap(),
                separator,
                Map.of());

        List<TextChunk> chunks = new ArrayList<>();
        List<TextChunk> parentChunks = new ArrayList<>(parents.size());
        for (int parentIndex = 0; parentIndex < parents.size(); parentIndex++) {
            TextChunk parent = parents.get(parentIndex);
            String parentText = parent.text();
            String parentId = documentId + "#p" + parentIndex;

            // 父块作为独立片段输出：chunk_type=parent，metadata 带 parent_id
            Map<String, Object> parentMetadata = new LinkedHashMap<>(parent.metadata());
            parentMetadata.put(FIELD_CHUNK_TYPE, CHUNK_TYPE_PARENT);
            parentMetadata.put(FIELD_PARENT_ID, parentId);
            parentMetadata.put(FIELD_PARENT_INDEX, parentIndex);
            parentChunks.add(new TextChunk(parentText, parentMetadata));

            // 父块已经带有完整 heading_path；子块重新解析时只继承非标题元数据，
            // 解析完后再把完整标题路径补回，避免只得到当前标题。
            Map<String, Object> childBase = new LinkedHashMap<>(parent.metadata());
            childBase.remove(MarkdownChunker.FIELD_HEADING);
            childBase.remove(MarkdownChunker.FIELD_HEADING_LEVEL);
            childBase.remove(MarkdownChunker.FIELD_HEADING_PATH);
            childBase.remove(MarkdownChunker.FIELD_WIKILINKS);
            childBase.remove(MarkdownChunker.FIELD_OVERSIZED_BLOCK);
            List<TextChunk> children = MarkdownChunker.chunk(
                    parentText,
                    childWindow.size(),
                    childWindow.overlap(),
                    separator,
                    childBase);

            Object parentHeadingPath = parent.metadata().get(MarkdownChunker.FIELD_HEADING_PATH);
            for (TextChunk child : children) {
                Map<String, Object> metadata = new LinkedHashMap<>(child.metadata());
                if (parentHeadingPath != null) {
                    metadata.put(MarkdownChunker.FIELD_HEADING_PATH, parentHeadingPath);
                    metadata.put(MarkdownChunker.FIELD_HEADING,
                            parent.metadata().get(MarkdownChunker.FIELD_HEADING));
                    metadata.put(MarkdownChunker.FIELD_HEADING_LEVEL,
                            parent.metadata().get(MarkdownChunker.FIELD_HEADING_LEVEL));
                }
                metadata.put(FIELD_CHUNK_TYPE, CHUNK_TYPE_CHILD);
                metadata.put(FIELD_PARENT_ID, parentId);
                metadata.put(FIELD_PARENT_INDEX, parentIndex);
                chunks.add(prependHeadingPath(new TextChunk(child.text(), metadata)));
            }
        }
        log.debug("Parent-Child 切分完成: parents={}, children={}", parents.size(), chunks.size());
        return new ChunkingResult(withLinks(chunks), withLinks(parentChunks));
    }

    /**
     * 提取 chunk 正文中的 Markdown 链接（inline 与 wikilink），写入
     * metadata {@value #FIELD_LINKS}（JSON array）；无链接时不加入该键。
     * 提取只用于图查询，不影响切分签名。
     */
    private static List<TextChunk> withLinks(List<TextChunk> chunks) {
        List<TextChunk> result = new ArrayList<>(chunks.size());
        for (TextChunk chunk : chunks) {
            List<String> links = LinkExtractor.extract(chunk.text());
            if (links.isEmpty()) {
                result.add(chunk);
                continue;
            }
            Map<String, Object> metadata = new LinkedHashMap<>(chunk.metadata());
            metadata.put(FIELD_LINKS, links);
            result.add(new TextChunk(chunk.text(), metadata));
        }
        return result;
    }

    private List<TextChunk> toPlainChunks(List<String> parts) {
        List<TextChunk> chunks = new ArrayList<>(parts.size());
        for (String part : parts) {
            chunks.add(new TextChunk(part, Map.of(FIELD_CHUNK_TYPE, CHUNK_TYPE_CHUNK)));
        }
        return chunks;
    }

    /**
     * 给不以 Markdown 标题行开头的片段正文前置 heading_path。
     *
     * <p>标题行通常只出现在章节首个片段的正文里，中后部片段嵌入时看不到
     * 章节主题（metadata 中的 heading_path 不参与向量化）。前置标题路径
     * 让向量模型感知完整章节层级，对“标题即主题”的 Markdown/Obsidian
     * 语料召回质量提升明显。代价是片段长度可能超出 maxChars 一个标题
     * 路径的长度。
     */
    private static List<TextChunk> prependHeadingPath(List<TextChunk> chunks) {
        List<TextChunk> result = new ArrayList<>(chunks.size());
        for (TextChunk chunk : chunks) {
            result.add(prependHeadingPath(chunk));
        }
        return result;
    }

    private static TextChunk prependHeadingPath(TextChunk chunk) {
        Object headingPath = chunk.metadata().get(MarkdownChunker.FIELD_HEADING_PATH);
        if (headingPath == null || String.valueOf(headingPath).isBlank()) {
            return chunk;
        }
        String text = chunk.text();
        int lineEnd = text.indexOf('\n');
        String firstLine = lineEnd < 0 ? text : text.substring(0, lineEnd);
        if (HEADING_LINE.matcher(firstLine).matches()) {
            // 片段以标题行开头，标题已在正文中，不重复前置；#include / #tag 不是标题
            return chunk;
        }
        return new TextChunk(headingPath + "\n" + text, chunk.metadata());
    }

    private List<TextChunk> withChunkType(List<TextChunk> chunks) {
        List<TextChunk> result = new ArrayList<>(chunks.size());
        for (TextChunk chunk : chunks) {
            Map<String, Object> metadata = new LinkedHashMap<>(chunk.metadata());
            metadata.put(FIELD_CHUNK_TYPE, CHUNK_TYPE_CHUNK);
            result.add(new TextChunk(chunk.text(), metadata));
        }
        return result;
    }

    private List<String> separators() {
        return effectiveSeparators(properties.getChunking().getRecursive().getSeparators());
    }

    public static String strategyName(ChunkingStrategy strategy) {
        return strategy.name().toLowerCase(Locale.ROOT);
    }

    /**
     * 切分结果。
     *
     * @param chunks  待写入向量库的片段；Parent-Child 下为子块
     * @param parents 父块片段（独立 point 写入）；非 Parent-Child 策略为空
     */
    public record ChunkingResult(List<TextChunk> chunks, List<TextChunk> parents) {

        /**
         * @return 父块数量；非 Parent-Child 策略为 0
         */
        public int parentCount() {
            return parents.size();
        }
    }
}
