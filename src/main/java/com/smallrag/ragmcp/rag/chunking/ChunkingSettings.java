package com.smallrag.ragmcp.rag.chunking;

import com.smallrag.ragmcp.config.RagProperties;

import java.util.List;

/**
 * 切分有效配置解析（纯函数层，F-7-16）：从 {@link RagProperties} 解析出策略、分隔符、
 * 语义窗口、标题分隔符与父子窗口的实际生效值（空/未配置回落规则集中在此）。
 *
 * <p>从 {@link ChunkingService} 抽出，以解除循环依赖：底层 {@link MarkdownChunker} 与
 * {@link ChunkingSignature} 只依赖本类，不再反向依赖编排服务；{@code ChunkingService}
 * 的同名静态方法仅作委托保留。
 *
 * @author zjk
 */
final class ChunkingSettings {

    /** 默认标题路径分隔符：未配置或空白时使用。 */
    static final String DEFAULT_HEADING_SEPARATOR = " > ";

    private ChunkingSettings() {
    }

    /**
     * 有效分隔符：null 或空列表回落到 {@link RagProperties.Recursive#DEFAULT_SEPARATORS}
     * 单一默认来源（F-7-1），保证“显式配置默认列表”与“未配置”产生相同签名。
     *
     * @param configured 配置的分隔符列表，可为 null
     * @return 实际参与切分的分隔符列表
     */
    static List<String> effectiveSeparators(List<String> configured) {
        return (configured == null || configured.isEmpty())
                ? RagProperties.Recursive.DEFAULT_SEPARATORS
                : configured;
    }

    /**
     * 有效切分策略：null 回落到 {@link ChunkingStrategy#PARENT_CHILD}。
     *
     * @param properties 当前 RAG 配置
     * @return 实际参与切分的策略
     */
    static ChunkingStrategy effectiveStrategy(RagProperties properties) {
        ChunkingStrategy strategy = properties.getChunking().getStrategy();
        return strategy == null ? ChunkingStrategy.PARENT_CHILD : strategy;
    }

    /**
     * 有效语义切分上限：{@code semantic.max-chunk-chars <= 0} 时回落到
     * {@code rag.chunk-size}，并按实际切分的口径归一化到至少 1。
     *
     * @param properties 当前 RAG 配置
     * @return 实际参与语义切分的单块上限
     */
    static int effectiveSemanticMaxChars(RagProperties properties) {
        int configured = properties.getChunking().getSemantic().getMaxChunkChars();
        return ChunkWindow.normalizeSize(configured > 0 ? configured : properties.getChunkSize());
    }

    /**
     * 有效语义切分下限：夹在 {@code [0, max]} 之间。
     *
     * @param properties 当前 RAG 配置
     * @return 实际参与语义切分的单块目标最小长度
     */
    static int effectiveSemanticMinChars(RagProperties properties) {
        int min = properties.getChunking().getSemantic().getMinChunkChars();
        return Math.max(0, Math.min(min, effectiveSemanticMaxChars(properties)));
    }

    /**
     * 有效标题路径分隔符：null 或空白回落到 {@link #DEFAULT_HEADING_SEPARATOR}。
     *
     * @param properties 当前 RAG 配置
     * @return 实际参与 heading_path 拼接的分隔符
     */
    static String effectiveHeadingSeparator(RagProperties properties) {
        return effectiveHeadingSeparator(properties.getChunking().getMarkdown().getHeadingSeparator());
    }

    /**
     * 有效标题路径分隔符：null 或空白回落到 {@link #DEFAULT_HEADING_SEPARATOR}。
     *
     * @param configured 配置的分隔符，可为 null
     * @return 实际参与 heading_path 拼接的分隔符
     */
    static String effectiveHeadingSeparator(String configured) {
        return (configured == null || configured.isBlank()) ? DEFAULT_HEADING_SEPARATOR : configured;
    }

    /**
     * 有效切分窗口（大小与重叠）：按 {@link ChunkWindow} 规则归一化，
     * Markdown 切分的重叠上限为窗口大小的一半。
     *
     * @param size    配置的窗口大小
     * @param overlap 配置的重叠
     * @return 实际参与切分的窗口
     */
    static Window effectiveWindow(int size, int overlap) {
        int effectiveSize = ChunkWindow.normalizeSize(size);
        return new Window(effectiveSize,
                ChunkWindow.normalizeOverlap(effectiveSize, overlap, effectiveSize / 2));
    }

    /**
     * 有效父块窗口。
     *
     * @param properties 当前 RAG 配置
     * @return 实际参与父块切分的窗口
     */
    static Window effectiveParentWindow(RagProperties properties) {
        RagProperties.ParentChild config = properties.getChunking().getParentChild();
        return effectiveWindow(config.getParentSize(), config.getParentOverlap());
    }

    /**
     * 有效子块窗口。
     *
     * @param properties 当前 RAG 配置
     * @return 实际参与子块切分的窗口
     */
    static Window effectiveChildWindow(RagProperties properties) {
        RagProperties.ParentChild config = properties.getChunking().getParentChild();
        return effectiveWindow(config.getChildSize(), config.getChildOverlap());
    }

    /**
     * 归一化后的切分窗口。
     *
     * @param size    有效窗口大小（至少 1）
     * @param overlap 有效重叠（0 ≤ overlap ≤ size/2）
     */
    record Window(int size, int overlap) {
    }
}
