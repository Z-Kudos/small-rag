package com.smallrag.ragmcp.rag.chunking;

import com.smallrag.ragmcp.rag.chunking.MarkdownDocumentParser.Block;
import com.smallrag.ragmcp.rag.chunking.MarkdownDocumentParser.BlockType;
import com.smallrag.ragmcp.rag.chunking.MarkdownDocumentParser.Section;
import org.springframework.ai.embedding.EmbeddingModel;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Markdown / Obsidian 感知切分器。
 *
 * <p>目标输入是标准 Markdown 或 Obsidian 兼容 Markdown，支持中英文。实现重点：
 * <ul>
 * <li>按 ATX / Setext 标题分节，并把标题路径写入 metadata；</li>
 * <li>fenced code、缩进代码、表格、数学块作为受保护块，不按字符切断；
 *     引用/标注块在语义切分中仍参与质心合并（只在超长时才回落拆分）；</li>
 * <li>支持 YAML frontmatter，并提取 title / tags / aliases / description 元数据；</li>
 * <li>识别 Obsidian callout、wikilink，并保留原文；</li>
 * <li>超长块才回落到递归字符切分或按行切分。</li>
 * </ul>
 *
 * <p>结构解析（frontmatter、块、分节）委托给 {@link MarkdownDocumentParser}，
 * 超长块拆分委托给 {@link OversizedBlockSplitter}；本类只负责编排与语义合并。
 *
 * @author zjk
 */
public final class MarkdownChunker {

    // 常量由结构层 MarkdownDocumentParser 拥有，这里保留公开别名供调用方使用
    public static final String FIELD_HEADING = MarkdownDocumentParser.FIELD_HEADING;
    public static final String FIELD_HEADING_LEVEL = MarkdownDocumentParser.FIELD_HEADING_LEVEL;
    public static final String FIELD_HEADING_PATH = MarkdownDocumentParser.FIELD_HEADING_PATH;

    /** 片段正文格式标记。 */
    public static final String FIELD_CONTENT_FORMAT = "content_format";
    /** 片段包含的 Markdown 块类型（逗号分隔）。 */
    public static final String FIELD_BLOCK_TYPES = "markdown_block_types";
    /** 片段中的 wikilink 目标（字符串数组，与 links 一致）；无链接时不写入。 */
    public static final String FIELD_WIKILINKS = "wikilinks";
    /** 片段来自超长块的拆分。 */
    public static final String FIELD_OVERSIZED_BLOCK = "oversized_block";

    private MarkdownChunker() {
    }

    /**
     * @param markdown           Markdown 原文
     * @param maxChars           单块最大字符数
     * @param overlap            相邻块重叠（全宽当量，仅文本类块生效）
     * @param headingSeparator   标题路径分隔符，例如 " > "
     * @param inheritedMetadata  从父块继承的元数据，可为空
     * @return 按原文顺序排列的片段
     */
    public static List<TextChunk> chunk(String markdown,
            int maxChars,
            int overlap,
            String headingSeparator,
            Map<String, Object> inheritedMetadata) {
        if (markdown == null || markdown.isBlank()) {
            return List.of();
        }

        // 本方法是窗口归一化的唯一入口：入参可以未归一化，重复归一化是幂等的。
        // 服务层用同样的 ChunkWindow 规则只是为了签名与切分口径一致。
        int effectiveMax = ChunkWindow.normalizeSize(maxChars);
        int effectiveOverlap = ChunkWindow.normalizeOverlap(effectiveMax, overlap, effectiveMax / 2);
        String separator = ChunkingSettings.effectiveHeadingSeparator(headingSeparator);
        Map<String, Object> inherited = inheritedMetadata == null ? Map.of() : inheritedMetadata;

        // F-7-11：生产路径只取 sections（parseSections），不经携带块列表的 ParsedDocument
        List<Section> sections = MarkdownDocumentParser.parseSections(markdown, separator, inherited);

        List<TextChunk> chunks = new ArrayList<>();
        for (Section section : sections) {
            chunks.addAll(chunkSection(section, effectiveMax, effectiveOverlap));
        }
        return chunks;
    }

    /**
     * 语义切分参数对象（F-7-14）：收拢原九个位置参数中属于切分配置的六项，
     * 相邻 double/int 不再靠位置区分，新增参数只改本记录与一处构造点。
     *
     * @param maxChars             单块最大字符数
     * @param minChars             单块目标最小字符数，未达到时优先继续合并
     * @param headingSeparator     标题路径分隔符，例如 " > "
     * @param threshold            合并阈值：文本块向量与当前块质心的余弦相似度低于该值时断开
     * @param breakpointPercentile 断点分位数（0~1）：&gt; 0 时忽略 threshold，改用节内相邻
     *                             文本块相似度的该分位数作为断点阈值，对语言与模型分布差异更鲁棒
     * @param batchSize            单次 Embedding 请求的文本块数，必须为正数
     */
    public record SemanticOptions(int maxChars,
            int minChars,
            String headingSeparator,
            double threshold,
            double breakpointPercentile,
            int batchSize) {
    }

    /**
     * 语义感知的 Markdown 切分：标题分节 + 文本块级质心比较。
     *
     * <p>在结构化解析之上把切分决策从“按大小贪心装填”升级为“按语义合并”：
     * 同一节内的段落/列表/引用等文本块先批量 Embedding，与当前块的累积质心
     * 比较，相似度低于阈值（语义转折）或合并超长时断开。代码、表格、数学块
     * 作为受保护块独立成块，不参与语义合并，也不消耗 Embedding；超长文本块
     * 回落到句子级语义切分（{@link SemanticTextChunker}）。
     *
     * @param markdown          Markdown 原文
     * @param inheritedMetadata 从上层继承的元数据，可为空
     * @param embeddingModel    用于计算文本块向量的模型
     * @param options           切分配置（见 {@link SemanticOptions}）
     * @return 按原文顺序排列的片段
     * @throws IllegalArgumentException options 为 null，或 batchSize 小于 1（F-6-5）
     */
    public static List<TextChunk> chunkSemantic(String markdown,
            Map<String, Object> inheritedMetadata,
            EmbeddingModel embeddingModel,
            SemanticOptions options) {
        if (markdown == null || markdown.isBlank()) {
            return List.of();
        }
        Objects.requireNonNull(options, "SemanticOptions 不能为 null");
        if (options.batchSize() < 1) {
            throw new IllegalArgumentException("batchSize 必须 >= 1，当前值: " + options.batchSize());
        }

        int effectiveMax = ChunkWindow.normalizeSize(options.maxChars());
        int effectiveMin = Math.max(0, Math.min(options.minChars(), effectiveMax));
        String separator = ChunkingSettings.effectiveHeadingSeparator(options.headingSeparator());
        Map<String, Object> inherited = inheritedMetadata == null ? Map.of() : inheritedMetadata;

        List<Section> sections = MarkdownDocumentParser.parseSections(markdown, separator, inherited);
        Map<String, float[]> vectorByText = embedTextBlocks(sections, embeddingModel,
                options.batchSize(), effectiveMax);
        double effectiveThreshold = options.breakpointPercentile() > 0d
                ? breakpointThreshold(sections, vectorByText, options.threshold(),
                        options.breakpointPercentile())
                : options.threshold();

        List<TextChunk> chunks = new ArrayList<>();
        for (Section section : sections) {
            chunkSectionSemantic(section, effectiveMax, effectiveMin, effectiveThreshold,
                    vectorByText, embeddingModel, options.batchSize(), chunks);
        }
        return chunks;
    }

    /**
     * 批量计算普通文本块（非超长、非受保护）的向量，按文本内容去重。
     */
    private static Map<String, float[]> embedTextBlocks(List<Section> sections,
            EmbeddingModel embeddingModel,
            int batchSize,
            int maxChars) {
        Set<String> texts = new LinkedHashSet<>();
        for (Section section : sections) {
            for (Block block : section.blocks()) {
                if (block.text().isBlank() || !isTextLike(block) || TextWeights.weight(block.text()) > maxChars) {
                    continue;
                }
                texts.add(block.text());
            }
        }
        if (texts.isEmpty()) {
            return Map.of();
        }
        List<String> ordered = new ArrayList<>(texts);
        // F-6-5：不再本地钳制——batchSize 契约与 embedAll 一致（入口已校验，这里透传）
        List<float[]> vectors = SemanticTextChunker.embedAll(embeddingModel, ordered, batchSize);
        Map<String, float[]> vectorByText = new HashMap<>();
        for (int i = 0; i < ordered.size(); i++) {
            vectorByText.put(ordered.get(i), vectors.get(i));
        }
        return vectorByText;
    }

    /**
     * 分位数断点阈值：取节内相邻文本块相似度的指定分位数。
     * 相似样本不足（无法形成相邻对）时回落到绝对阈值。
     *
     * <p>包级可见以便直接锁定“受保护块不参与相邻对”的行为。
     */
    static double breakpointThreshold(List<Section> sections,
            Map<String, float[]> vectorByText,
            double fallbackThreshold,
            double percentile) {
        List<Double> similarities = new ArrayList<>();
        for (Section section : sections) {
            float[] previous = null;
            for (Block block : section.blocks()) {
                if (!isTextLike(block)) {
                    // 受保护/超长/标题块不参与分位样本：重置相邻基线，避免跨界对污染阈值
                    previous = null;
                    continue;
                }
                float[] vector = vectorByText.get(block.text());
                if (vector == null) {
                    previous = null;
                    continue;
                }
                if (previous != null) {
                    similarities.add(SemanticTextChunker.cosine(previous, vector));
                }
                previous = vector;
            }
        }
        if (similarities.isEmpty()) {
            return fallbackThreshold;
        }
        double threshold = SemanticTextChunker.percentile(similarities, percentile);
        return Double.isNaN(threshold) ? fallbackThreshold : threshold;
    }

    /**
     * 受保护块：不参与语义合并，独立成块（超长时按行切分）。
     */
    private static boolean isProtected(Block block) {
        return switch (block.type()) {
            case CODE, MATH, TABLE -> true;
            default -> false;
        };
    }

    /**
     * 在一个 section 内按语义合并文本块；受保护块独立成块，超长块回落到句子级。
     */
    private static void chunkSectionSemantic(Section section,
            int maxChars,
            int minChars,
            double threshold,
            Map<String, float[]> vectorByText,
            EmbeddingModel embeddingModel,
            int batchSize,
            List<TextChunk> chunks) {

        SemanticMerge merge = new SemanticMerge(section, maxChars, chunks);
        for (Block block : section.blocks()) {
            if (block.text().isBlank()) {
                continue;
            }

            if (TextWeights.weight(block.text()) > maxChars) {
                List<String> pieces = emitOversized(block, section, chunks, merge::flush,
                        oversized -> isTextLike(oversized)
                                ? SemanticTextChunker.chunk(oversized.text(), embeddingModel,
                                        maxChars, minChars, threshold, batchSize)
                                : OversizedBlockSplitter.split(oversized, maxChars, 0));
                if (!pieces.isEmpty()) {
                    merge.invalidateTail();
                }
                continue;
            }

            if (isProtected(block)) {
                merge.flush();
                chunks.add(toChunk(block.text(), section, List.of(block), false));
                merge.invalidateTail();
                continue;
            }

            if (block.type() == BlockType.HEADING || block.type() == BlockType.HR) {
                // 标题与分隔线直接并入当前块，不参与语义比较
                merge.add(block, null);
                continue;
            }

            float[] vector = vectorByText.get(block.text());
            if (merge.shouldBreak(vector, minChars, threshold)) {
                merge.flush();
            }
            merge.add(block, vector);
        }
        merge.finish(minChars);
    }

    /**
     * 语义合并累积器：维护当前块缓冲、运行权重与累积质心，并支持尾块回收。
     */
    private static final class SemanticMerge {

        private final Section section;
        private final int maxChars;
        private final List<TextChunk> chunks;
        private final List<Block> buffer = new ArrayList<>();
        private double weight;
        private float[] centroidSum;
        private String lastText;
        private List<Block> lastBlocks;

        SemanticMerge(Section section, int maxChars, List<TextChunk> chunks) {
            this.section = section;
            this.maxChars = maxChars;
            this.chunks = chunks;
        }

        void flush() {
            if (buffer.isEmpty()) {
                return;
            }
            String text = joinBlocks(buffer);
            chunks.add(toChunk(text, section, buffer, false));
            lastText = text;
            lastBlocks = new ArrayList<>(buffer);
            buffer.clear();
            centroidSum = null;
            weight = 0d;
        }

        void invalidateTail() {
            lastText = null;
            lastBlocks = null;
        }

        boolean shouldBreak(float[] vector, int minChars, double threshold) {
            return vector != null
                    && centroidSum != null
                    && weight >= minChars
                    && SemanticTextChunker.cosine(centroidSum, vector) < threshold;
        }

        void add(Block block, float[] vector) {
            double blockWeight = TextWeights.weight(block.text());
            double separatorWeight = buffer.isEmpty()
                    ? 0d
                    : TextWeights.weight(separator(buffer.get(buffer.size() - 1), block));
            if (!buffer.isEmpty() && weight + separatorWeight + blockWeight > maxChars) {
                flush();
                separatorWeight = 0d;
            }
            buffer.add(block);
            weight += separatorWeight + blockWeight;
            if (vector != null) {
                if (centroidSum == null) {
                    centroidSum = vector.clone();
                } else {
                    for (int i = 0; i < centroidSum.length; i++) {
                        centroidSum[i] += vector[i];
                    }
                }
            }
        }

        /**
         * 收尾：最后一块低于 minChars 时回收到上一条普通文本块中，避免碎块。
         * 合并文本用 {@link #joinBlocks} 生成，分隔符与权重检查都与正常合并一致。
         */
        void finish(int minChars) {
            if (buffer.isEmpty()) {
                return;
            }
            String text = joinBlocks(buffer);
            if (TextWeights.weight(text) < minChars && lastText != null) {
                List<Block> combined = new ArrayList<>(lastBlocks);
                combined.addAll(buffer);
                String joined = joinBlocks(combined);
                if (TextWeights.weight(joined) <= maxChars) {
                    chunks.set(chunks.size() - 1, toChunk(joined, section, combined, false));
                    buffer.clear();
                    weight = 0d;
                    return;
                }
            }
            chunks.add(toChunk(text, section, buffer, false));
            buffer.clear();
            weight = 0d;
        }
    }

    /**
     * 超长块公共处理（F-7-15）：冲刷当前合并缓冲 → 按策略拆分 → 每片作为 oversized
     * 片段输出。普通与语义两条循环只差拆分策略与冲刷动作，骨架在此共用。
     *
     * @param block   超长块
     * @param section 所属 section
     * @param chunks  输出列表
     * @param flush   冲刷当前合并缓冲
     * @param split   拆分策略（语义走句子级、普通走递归/按行）
     * @return 拆出的片段（调用方据此更新 overlap/尾部状态）
     */
    private static List<String> emitOversized(Block block,
            Section section,
            List<TextChunk> chunks,
            Runnable flush,
            Function<Block, List<String>> split) {
        flush.run();
        List<String> pieces = split.apply(block);
        for (String piece : pieces) {
            chunks.add(toChunk(piece, section, List.of(block), true));
        }
        return pieces;
    }

    /**
     * 在一个 section 内按块合并；受保护块不拆，超长时才回落。
     */
    private static List<TextChunk> chunkSection(Section section, int maxChars, int overlap) {
        List<TextChunk> chunks = new ArrayList<>();
        BlockBuffer buffer = new BlockBuffer(section, chunks);

        for (Block block : section.blocks()) {
            if (block.text().isBlank()) {
                continue;
            }

            double blockLength = TextWeights.weight(block.text());
            if (blockLength > maxChars) {
                List<String> pieces = emitOversized(block, section, chunks, buffer::flush,
                        oversized -> OversizedBlockSplitter.split(oversized, maxChars, overlap));
                if (!pieces.isEmpty()) {
                    buffer.markFlushed(pieces.get(pieces.size() - 1), block);
                }
                continue;
            }

            if (!buffer.isEmpty() && buffer.wouldOverflow(block, blockLength, maxChars)) {
                buffer.flush();
            }

            if (buffer.isEmpty()
                    && buffer.lastFlushedText() != null
                    && overlap > 0
                    && isTextLike(buffer.lastFlushedBlock())
                    && isTextLike(block)) {
                String tail = overlapTail(buffer.lastFlushedText(), overlap);
                Block syntheticTail = new Block(BlockType.PARAGRAPH, tail, 0, null);
                double allowed = maxChars - blockLength - TextWeights.weight(separator(syntheticTail, block));
                tail = boundedTail(tail, allowed);
                if (!tail.isBlank()) {
                    buffer.addTail(new Block(BlockType.PARAGRAPH, tail, 0, null));
                }
            }

            buffer.add(block);
        }

        buffer.flush();
        return chunks;
    }

    /**
     * 非语义合并的块缓冲：当前块、运行权重与最近一次冲刷的文本/末块。
     *
     * <p>“超长块前冲刷”和“容量不足时冲刷”是同一动作，统一由此处维护，
     * 调整 overlap 记录方式时只需改一处。
     */
    private static final class BlockBuffer {

        private final Section section;
        private final List<TextChunk> chunks;
        private final List<Block> current = new ArrayList<>();
        /** current 开头的合成尾块数（F-7-10）：只计入正文，不计入来源块类型。 */
        private int syntheticTailCount;
        private double currentWeight;
        private String lastFlushedText;
        private Block lastFlushedBlock;

        BlockBuffer(Section section, List<TextChunk> chunks) {
            this.section = section;
            this.chunks = chunks;
        }

        boolean isEmpty() {
            return current.isEmpty();
        }

        boolean wouldOverflow(Block block, double blockLength, int maxChars) {
            return currentWeight
                    + TextWeights.weight(separator(current.get(current.size() - 1), block))
                    + blockLength > maxChars;
        }

        void add(Block block) {
            if (!current.isEmpty()) {
                currentWeight += TextWeights.weight(separator(current.get(current.size() - 1), block));
            }
            current.add(block);
            currentWeight += TextWeights.weight(block.text());
        }

        /** 在空缓冲上加入 overlap 尾部合成块。 */
        void addTail(Block block) {
            current.add(block);
            syntheticTailCount++;
            currentWeight = TextWeights.weight(block.text());
        }

        /** 冲刷当前块；为空时不做任何事。 */
        void flush() {
            if (current.isEmpty()) {
                return;
            }
            String text = joinBlocks(current);
            // F-7-10：来源块类型只统计真实块——合成尾块是上一块的重叠副本，
            // 计入会多出一个不存在的 paragraph（wikilinks 仍从片段全文提取：尾部文本
            // 确实在本块正文中，属实描述）
            List<Block> sourceBlocks = syntheticTailCount > 0
                    ? current.subList(syntheticTailCount, current.size())
                    : current;
            chunks.add(toChunk(text, section, sourceBlocks, false));
            lastFlushedText = text;
            lastFlushedBlock = current.get(current.size() - 1);
            current.clear();
            syntheticTailCount = 0;
            currentWeight = 0d;
        }

        /** 记录超长块拆分出的最后一片，后续块仍可与它做 overlap。 */
        void markFlushed(String text, Block block) {
            lastFlushedText = text;
            lastFlushedBlock = block;
        }

        String lastFlushedText() {
            return lastFlushedText;
        }

        Block lastFlushedBlock() {
            return lastFlushedBlock;
        }
    }

    private static TextChunk toChunk(String text,
            Section section,
            List<Block> blocks,
            boolean oversized) {
        Map<String, Object> metadata = new LinkedHashMap<>(section.metadata());
        metadata.put(FIELD_CONTENT_FORMAT, "markdown");
        metadata.put(FIELD_BLOCK_TYPES, blocks.stream()
                .map(block -> block.type().name().toLowerCase(Locale.ROOT))
                .distinct()
                .collect(Collectors.joining(",")));
        List<String> wikilinks = LinkExtractor.extractWikilinks(text);
        if (!wikilinks.isEmpty()) {
            // 数组而不是逗号串：[[a,b]] 与 [[a]] [[b]] 必须可区分
            metadata.put(FIELD_WIKILINKS, wikilinks);
        }
        if (oversized) {
            metadata.put(FIELD_OVERSIZED_BLOCK, true);
        }
        // F-7-20：只去尾部空白；但末块为代码时整段保留——代码的空白（行尾空格等）
        // 属于内容，解析层已承诺保留，输出层不得再静默改写
        boolean lastIsCode = !blocks.isEmpty() && blocks.getLast().type() == BlockType.CODE;
        return new TextChunk(lastIsCode ? text : text.stripTrailing(), metadata);
    }

    private static String joinBlocks(List<Block> blocks) {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < blocks.size(); i++) {
            if (i > 0) {
                result.append(separator(blocks.get(i - 1), blocks.get(i)));
            }
            result.append(blocks.get(i).text());
        }
        return result.toString();
    }

    private static String separator(Block previous, Block next) {
        if (previous.type() == BlockType.HEADING || next.type() == BlockType.HEADING) {
            return "\n";
        }
        if (previous.type() == BlockType.LIST_ITEM && next.type() == BlockType.LIST_ITEM) {
            return "\n";
        }
        if (isQuoteLike(previous) && isQuoteLike(next)) {
            return "\n";
        }
        return "\n\n";
    }

    private static boolean isQuoteLike(Block block) {
        return block.type() == BlockType.QUOTE || block.type() == BlockType.CALLOUT;
    }

    private static boolean isTextLike(Block block) {
        return block != null && switch (block.type()) {
            case PARAGRAPH, LIST_ITEM, QUOTE, CALLOUT -> true;
            default -> false;
        };
    }

    private static String overlapTail(String text, int overlap) {
        if (text == null || text.isEmpty() || overlap <= 0) {
            return "";
        }
        return text.substring(TextWeights.fitCharsBefore(text, text.length(), overlap));
    }

    /**
     * 把候选 overlap 尾部裁剪到剩余预算内，保证合成块（尾部 + 分隔符 + 本块）不超过 maxChars。
     *
     * <p>{@link TextWeights#fitCharsBefore} 保证返回位置之后的后缀权重不超过预算；
     * 但当预算连一个码点都放不下时它返回 endIndex（空后缀）。此时必须丢弃整个尾部：
     * 不能为了“保留至少一个码点”的重叠而回退一个码点，否则块会超出上限、
     * 在 Embedding 侧被截断。
     *
     * @param tail    候选尾部（来自上一块的 overlap 后缀）
     * @param allowed 本块与分隔符之外剩余的权重预算，可为负
     * @return 权重不超过 allowed 的后缀；放不下一个码点时为空串
     */
    private static String boundedTail(String tail, double allowed) {
        if (tail.isEmpty() || allowed <= 0d) {
            return "";
        }
        int start = TextWeights.fitCharsBefore(tail, tail.length(), allowed);
        return start < tail.length() ? tail.substring(start) : "";
    }
}
