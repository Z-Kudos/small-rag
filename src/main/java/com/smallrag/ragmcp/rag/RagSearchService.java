package com.smallrag.ragmcp.rag;

import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.chunking.ChunkingService;
import com.smallrag.ragmcp.rag.chunking.ChunkingStrategy;
import com.smallrag.ragmcp.rag.chunking.MarkdownChunker;
import com.smallrag.ragmcp.rag.chunking.SemanticTextChunker;
import com.smallrag.ragmcp.rag.metadata.DocumentTags;
import com.smallrag.ragmcp.rag.vectorstore.DocumentPointsPort;
import com.smallrag.ragmcp.rag.vectorstore.ParentPoint;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 检索接缝：向量检索、Parent-Child 父块展开与 MMR 多样性选择。
 *
 * <p>从 {@link RagService} 抽出，行为不变。熔断与空库探针在这里统一包裹检索，
 * 父块展开复用父块存储向量做 MMR，其余策略对候选文本批量 Embedding 后做 MMR。
 *
 * @author zjk
 */
@Slf4j
class RagSearchService {

    /**
     * 候选放大倍数：父块去重 / MMR 都需要比 topK 更多的候选，
     * 先取 topK × N 个命中再收敛到 topK。
     */
    private static final int CANDIDATE_MULTIPLIER = 4;

    /**
     * 内部检索候选量的硬上限：即使 {@code maxTopK} 配置得更大，单次检索也不会取回更多候选，
     * 因此 {@link #resolveTopK(Integer)} 把请求量一并钳制到这里，避免“请求 500、静默只返回 100”。
     */
    private static final int MAX_FETCH_TOPK = 100;

    private final VectorStore vectorStore;
    private final RagProperties properties;
    private final QueryCircuitBreaker queryBreaker;
    private final KnowledgeBaseProbe knowledgeBaseProbe;
    private final ChunkingService chunkingService;
    private final DocumentPointsPort pointsPort;
    private final EmbeddingModel embeddingModel;

    RagSearchService(VectorStore vectorStore,
            RagProperties properties,
            QueryCircuitBreaker queryBreaker,
            KnowledgeBaseProbe knowledgeBaseProbe,
            ChunkingService chunkingService,
            DocumentPointsPort pointsPort,
            EmbeddingModel embeddingModel) {
        this.vectorStore = vectorStore;
        this.properties = properties;
        this.queryBreaker = queryBreaker;
        this.knowledgeBaseProbe = knowledgeBaseProbe;
        this.chunkingService = chunkingService;
        this.pointsPort = pointsPort;
        this.embeddingModel = embeddingModel;
    }

    /**
     * 带分类 / 标签过滤的向量检索。
     *
     * @param query         自然语言查询
     * @param topK          返回片段数，null 或非正数时使用默认值
     * @param expandParents Parent-Child 策略下是否展开为父块
     * @param tags          标签列表（命中任一）；null 或空表示不过滤
     * @param category      分类（单值）；null 或空表示不过滤
     * @return 按相似度降序排列的分块
     */
    List<Document> search(String query, Integer topK, boolean expandParents,
            List<String> tags, String category) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        // 探针纳入熔断：探针 RPC 慢/失败也不拖住每次请求（异常时探针自身 fail-open）
        return queryBreaker.execute(() -> knowledgeBaseProbe.isEmpty()
                ? List.of()
                : searchInternal(query, topK, expandParents, tags, category));
    }

    /**
     * 仅做向量检索。
     *
     * <p>启用 MMR（{@code 0 < rag.mmr-lambda < 1}）或 Parent-Child 展开时，
     * 先放大候选再收敛到 topK：Parent-Child 按父块去重后复用父块存储向量做
     * MMR；其余策略对候选文本做一次批量 Embedding 后做 MMR。
     *
     * @param query         自然语言查询
     * @param topK          返回片段数，null 或非正数时使用默认值
     * @param expandParents Parent-Child 策略下是否展开为去重后的父块结果；
     *                      false 时返回原始子块命中
     * @param tags          标签列表（命中任一）；null 或空表示不过滤
     * @param category      分类（单值，大小写不敏感）；null 或空表示不过滤
     * @return 按相似度降序排列的分块
     */
    private List<Document> searchInternal(String query, Integer topK, boolean expandParents,
            List<String> tags, String category) {
        boolean parentChild = chunkingService.strategy() == ChunkingStrategy.PARENT_CHILD;
        int requestedTopK = resolveTopK(topK);
        boolean expand = parentChild && expandParents;
        boolean mmr = mmrEnabled();
        List<String> effectiveTags = DocumentTags.copyOf(tags);
        // 过滤条件会缩小候选集，按与 MMR / 父块展开相同的倍数放大召回；
        // 先转 long 再乘，避免 maxTopK 接近 Integer.MAX_VALUE 时溢出为负数
        int fetchTopK = expand || mmr || !effectiveTags.isEmpty() || (category != null && !category.isBlank())
                ? (int) Math.min((long) requestedTopK * CANDIDATE_MULTIPLIER, MAX_FETCH_TOPK)
                : requestedTopK;

        SearchRequest.Builder request = SearchRequest.builder()
                .query(query)
                .topK(fetchTopK)
                .similarityThreshold(properties.getMinScore());

        // Parent-Child 只把子块写入向量库；过滤条件防止混入父块与其它类型的记录。
        // 非 Parent-Child 策略排除父块点（PC 切换残留），使过滤与数据形态绑定而非当前配置。
        FilterExpressionBuilder builder = new FilterExpressionBuilder();
        FilterExpressionBuilder.Op filter;
        if (parentChild) {
            filter = builder.eq(ChunkingService.FIELD_CHUNK_TYPE, ChunkingService.CHUNK_TYPE_CHILD);
        } else {
            filter = builder.in(ChunkingService.FIELD_CHUNK_TYPE,
                    ChunkingService.CHUNK_TYPE_CHUNK, ChunkingService.CHUNK_TYPE_CHILD);
        }
        if (category != null && !category.isBlank()) {
            FilterExpressionBuilder.Op categoryFilter = builder.eq(DocumentTags.FIELD_CATEGORY,
                    DocumentTags.canonicalCategory(category));
            filter = builder.and(filter, categoryFilter);
        }
        if (!effectiveTags.isEmpty()) {
            FilterExpressionBuilder.Op tagFilter = builder.in(DocumentTags.FIELD_TAGS, effectiveTags.toArray());
            filter = builder.and(filter, tagFilter);
        }
        request.filterExpression(filter.build());

        List<Document> documents = vectorStore.similaritySearch(request.build());
        if (documents == null || documents.isEmpty()) {
            return List.of();
        }
        if (expand) {
            return expandToParents(documents, requestedTopK);
        }
        if (mmr && documents.size() > requestedTopK) {
            return selectByMmrWithEmbedding(documents, requestedTopK);
        }
        // 统一返回不可变副本：subList 视图会持有整个检索结果并允许调用方改动底层列表
        return documents.stream().limit(requestedTopK).toList();
    }

    /**
     * Parent-Child 检索结果展开：按 parent_id 去重，从向量库（Qdrant / SQLite 后端
     * 共用 {@link DocumentPointsPort}）取回父块独立 point，用父块正文替换命中的子块正文。
     *
     * <p>同一父块的多个子块命中只保留最高分的一条，避免父块正文重复占用
     * 上下文预算；子块原文（去除 heading 前缀）保留在 {@code matched_text}
     * 元数据中，便于排查召回精度，也作为上下文窗口截断的定位锚点。
     * 父块 point 缺失（旧数据 / 取回失败）时回退为子块原文。
     */
    private List<Document> expandToParents(List<Document> children, int limit) {
        if (children == null || children.isEmpty()) {
            return children == null ? List.of() : children;
        }

        // 输入已按相似度降序；putIfAbsent 保留每个父块的最高分命中
        Map<String, Document> bestByParent = new LinkedHashMap<>();
        for (Document child : children) {
            Object parentId = child.getMetadata().get(ChunkingService.FIELD_PARENT_ID);
            String key = parentId != null && !String.valueOf(parentId).isBlank()
                    ? String.valueOf(parentId)
                    : "point:" + child.getId();
            bestByParent.putIfAbsent(key, child);
        }

        Set<String> realParentIds = bestByParent.keySet().stream()
                .filter(key -> !key.startsWith("point:"))
                .collect(Collectors.toSet());
        Map<String, ParentPoint> parents;
        try {
            parents = pointsPort.fetchParents(realParentIds);
        } catch (RuntimeException e) {
            // F-3-2：取回本身失败（瞬时故障）与父块缺失同路回退子块原文，
            // 向量检索已成功，不得因父块补取失败让整次查询报错
            log.warn("父块取回失败，回退为子块原文: {} ({})", realParentIds.size(), e.toString());
            parents = Map.of();
        }
        if (parents == null) {
            parents = Map.of();
        }

        List<Candidate> candidates = new ArrayList<>(bestByParent.size());
        for (Map.Entry<String, Document> entry : bestByParent.entrySet()) {
            Document child = entry.getValue();
            ParentPoint parent = parents.get(entry.getKey());
            if (parent == null) {
                // 回退：父块 point 缺失时保留子块原文，保证检索不中断
                candidates.add(new Candidate(child, null, scoreOrZero(child)));
                continue;
            }
            Map<String, Object> metadata = new LinkedHashMap<>(child.getMetadata());
            // 返回的是父块：类型与子块专属计数必须改写，否则客户端会拿父块 id 当子块去编辑
            metadata.put(ChunkingService.FIELD_CHUNK_TYPE, ChunkingService.CHUNK_TYPE_PARENT);
            metadata.remove("chunk_index");
            metadata.remove("chunk_count");
            metadata.put(ContextAssembler.MATCHED_TEXT, stripHeadingPrefix(child.getText(),
                    metadata.get(MarkdownChunker.FIELD_HEADING_PATH)));
            Document parentDoc = Document.builder()
                    .id(parent.pointId())
                    .text(parent.text())
                    .metadata(metadata)
                    .score(child.getScore())
                    .build();
            candidates.add(new Candidate(parentDoc, parent.vector(), scoreOrZero(child)));
        }
        return selectTop(candidates, limit);
    }

    /**
     * MMR 是否启用：{@code 0 < rag.mmr-lambda < 1} 时启用，λ=1 为纯相关排序。
     */
    private boolean mmrEnabled() {
        double lambda = properties.getMmrLambda();
        return lambda > 0d && lambda < 1d;
    }

    /**
     * 从候选中选出最终 topK：候选不多或 MMR 关闭时按分数截取。
     */
    private List<Document> selectTop(List<Candidate> candidates, int limit) {
        if (candidates.size() <= limit) {
            return candidates.stream().map(Candidate::document).toList();
        }
        if (!mmrEnabled()) {
            return candidates.stream()
                    .sorted(Comparator.comparingDouble(Candidate::score).reversed())
                    .limit(limit)
                    .map(Candidate::document)
                    .toList();
        }
        return selectByMmr(candidates, limit);
    }

    /**
     * MMR（最大边际相关）选择：每轮选出
     * {@code λ·score − (1−λ)·与已选集合的最大余弦相似度} 最大的候选，
     * 在相关性与多样性之间折中。无向量的候选没有多样性惩罚（见
     * {@link #maxSimilarity(float[], List)}），属于向量缺失时的已知退化。
     */
    private List<Document> selectByMmr(List<Candidate> candidates, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        double lambda = Math.min(1d, Math.max(0d, properties.getMmrLambda()));
        // F-3-10：非有限分数（NaN/Infinity）恒不大于 bestValue，会选出 null 并 NPE——剔除
        List<Candidate> pool = candidates.stream()
                .filter(candidate -> Double.isFinite(candidate.score()))
                .collect(Collectors.toCollection(ArrayList::new));
        List<Candidate> selected = new ArrayList<>(limit);

        Candidate first = pool.stream().max(Comparator.comparingDouble(Candidate::score)).orElse(null);
        if (first == null) {
            return List.of();
        }
        selected.add(first);
        pool.remove(first);

        while (selected.size() < limit && !pool.isEmpty()) {
            Candidate best = null;
            double bestValue = Double.NEGATIVE_INFINITY;
            for (Candidate candidate : pool) {
                double value = lambda * candidate.score()
                        - (1 - lambda) * maxSimilarity(candidate.vector(), selected);
                if (value > bestValue) {
                    bestValue = value;
                    best = candidate;
                }
            }
            if (best == null) {
                // 池中候选的 MMR 值全为 NaN（如向量含 NaN）：停止选择，绝不加入 null
                break;
            }
            selected.add(best);
            pool.remove(best);
        }
        return selected.stream().map(Candidate::document).toList();
    }

    /**
     * 非 Parent-Child 策略的 MMR：对候选文本做一次批量 Embedding 后选择。
     * 向量化失败时回退为纯相关排序（输入本身已按分数降序）。
     *
     * <p>这里的降级是刻意的：检索主调用已经成功，只损失多样性，不应让整次查询失败。
     * 也因为异常被吞掉，外层 {@link QueryCircuitBreaker} 不会把这次 Embedding 失败计入
     * 熔断统计（熔断只覆盖检索主调用）。
     *
     * <p>成本：最多对 {@code fetchTopK} 条候选重新 Embedding 一次（向量库中的已存向量
     * 对非父块候选不可取回），批量大小复用语义切分配置。
     */
    private List<Document> selectByMmrWithEmbedding(List<Document> documents, int limit) {
        try {
            List<String> texts = documents.stream().map(Document::getText).toList();
            int batchSize = Math.max(1, properties.getChunking().getSemantic().getBatchSize());
            List<float[]> vectors = SemanticTextChunker.embedAll(embeddingModel, texts, batchSize);
            List<Candidate> candidates = new ArrayList<>(documents.size());
            for (int i = 0; i < documents.size(); i++) {
                candidates.add(new Candidate(documents.get(i), vectors.get(i), scoreOrZero(documents.get(i))));
            }
            return selectByMmr(candidates, limit);
        } catch (RuntimeException e) {
            log.warn("MMR 候选向量化失败，回退为纯相关排序: {}", e.toString());
            // 与其它分支一致返回不可变副本，而不是持有整个 backing list 的 subList 视图
            return List.copyOf(documents.subList(0, limit));
        }
    }

    /**
     * 与已选集合的最大余弦相似度。
     *
     * <p>标准 MMR 取真实最大值（可为负）；已选集合为空或无向量可比的候选时返回 0。
     * 无向量候选因此不获得多样性惩罚（可能被优先选中），这是向量缺失时的已知退化，
     * 而不是“纯相关排序”。
     */
    private static double maxSimilarity(float[] vector, List<Candidate> selected) {
        if (selected.isEmpty() || vector == null || vector.length == 0) {
            return 0d;
        }
        double max = Double.NEGATIVE_INFINITY;
        for (Candidate candidate : selected) {
            if (candidate.vector() == null || candidate.vector().length != vector.length) {
                continue;
            }
            max = Math.max(max, SemanticTextChunker.cosine(vector, candidate.vector()));
        }
        return max == Double.NEGATIVE_INFINITY ? 0d : max;
    }

    private static double scoreOrZero(Document document) {
        return document.getScore() == null ? 0d : document.getScore();
    }

    /**
     * 去掉子块正文前置的 heading_path，得到可在父块中定位的原始子块文本。
     */
    private static String stripHeadingPrefix(String text, Object headingPath) {
        if (text == null || headingPath == null) {
            return text;
        }
        String prefix = headingPath + "\n";
        return text.startsWith(prefix) ? text.substring(prefix.length()) : text;
    }

    private int resolveTopK(Integer topK) {
        int requested = (topK == null || topK <= 0) ? properties.getDefaultTopK() : topK;
        int max = Math.max(1, properties.getMaxTopK());
        // 候选硬上限同时约束最终返回量：超过 MAX_FETCH_TOPK 的请求本来也只能拿到这么多；
        // F-3-10：defaultTopK 配成 0/负数时至少钳到 1，避免 MMR 与非 MMR 两条路径返回量不一致
        return Math.max(1, Math.min(Math.min(requested, max), MAX_FETCH_TOPK));
    }

    /**
     * MMR 候选：文档 + 参与多样性计算的向量（可为 null）+ 相关性分数。
     */
    private record Candidate(Document document, float[] vector, double score) {
    }
}
