package com.smallrag.ragmcp.rag;

import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.chunking.ChunkingService;
import com.smallrag.ragmcp.rag.chunking.ChunkingStrategy;
import com.smallrag.ragmcp.rag.vectorstore.DocumentPointsPort;
import com.smallrag.ragmcp.rag.vectorstore.FakeDocumentPointsPort;
import com.smallrag.ragmcp.rag.vectorstore.ParentPoint;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 检索接缝：向量检索、Parent-Child 父块展开与 MMR 多样性选择。
 *
 * <p>检索 / MMR 行为在本类接缝层精确锁定；门面层只保留
 * {@link RagServiceTest#parentChildSearchFiltersChildrenAndExpandsParentText()}
 * 一条端到端冒烟（f-4-1：跨层重复用例已删除，保留侧须覆盖等价，
 * 见任务 5 处置表）。
 *
 * @author zjk
 */
class RagSearchServiceTest {

    private static ChunkingService chunkingService(RagProperties properties) {
        return new ChunkingService(properties, mock(EmbeddingModel.class));
    }

    private static RagSearchService searchService(VectorStore vectorStore, RagProperties properties,
            DocumentPointsPort pointsPort, EmbeddingModel embeddingModel) {
        return new RagSearchService(vectorStore, properties, new QueryCircuitBreaker(properties),
                () -> false, chunkingService(properties), pointsPort, embeddingModel);
    }

    private static RagProperties fixedProperties() {
        RagProperties properties = new RagProperties();
        properties.getChunking().setStrategy(ChunkingStrategy.FIXED);
        return properties;
    }

    private static RagProperties parentChildProperties() {
        RagProperties properties = new RagProperties();
        properties.getChunking().setStrategy(ChunkingStrategy.PARENT_CHILD);
        return properties;
    }

    private static RagSearchService fixedService(VectorStore vectorStore, EmbeddingModel embeddingModel) {
        return searchService(vectorStore, fixedProperties(), new FakeDocumentPointsPort(), embeddingModel);
    }

    private static Filter.Expression captorFilter(VectorStore vectorStore) {
        return captorRequest(vectorStore).getFilterExpression();
    }

    private static SearchRequest captorRequest(VectorStore vectorStore) {
        ArgumentCaptor<SearchRequest> request = ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectorStore).similaritySearch(request.capture());
        return request.getValue();
    }

    private static Filter.Expression asExpression(Filter.Operand operand) {
        return operand instanceof Filter.Group group
                ? group.content()
                : (Filter.Expression) operand;
    }

    /** 展开表达式树：返回所有叶子（比较/包含）表达式。 */
    private static List<Filter.Expression> leaves(Filter.Expression expression) {
        if (expression.type() == Filter.ExpressionType.AND
                || expression.type() == Filter.ExpressionType.OR) {
            List<Filter.Expression> result = new ArrayList<>(leaves(asExpression(expression.left())));
            result.addAll(leaves(asExpression(expression.right())));
            return result;
        }
        return List.of(expression);
    }

    /** 展开表达式树：返回所有组合子（AND/OR），用于区分组合方式。 */
    private static List<Filter.ExpressionType> combinators(Filter.Expression expression) {
        if (expression.type() != Filter.ExpressionType.AND
                && expression.type() != Filter.ExpressionType.OR) {
            return List.of();
        }
        List<Filter.ExpressionType> result = new ArrayList<>();
        result.add(expression.type());
        result.addAll(combinators(asExpression(expression.left())));
        result.addAll(combinators(asExpression(expression.right())));
        return result;
    }

    private static void assertLeaf(Filter.Expression expression,
            Filter.ExpressionType type, String key, Object value) {
        assertThat(expression.type()).isEqualTo(type);
        assertThat(expression.left()).isEqualTo(new Filter.Key(key));
        assertThat(expression.right()).isEqualTo(new Filter.Value(value));
    }

    @Test
    void mmrSelectsDiverseParentsOverNearDuplicates() {
        VectorStore vectorStore = mock(VectorStore.class);
        FakeDocumentPointsPort pointsPort = new FakeDocumentPointsPort();
        RagProperties properties = parentChildProperties();
        properties.setMmrLambda(0.5);

        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(
                childHit("doc-1#p0", "子块甲", 0.95),
                childHit("doc-1#p1", "子块乙", 0.94),
                childHit("doc-1#p2", "子块丙", 0.90)));
        pointsPort.parents = Map.ofEntries(
                parent("doc-1#p0", "父块甲的正文", List.of(1f, 0f)),
                parent("doc-1#p1", "父块乙的正文", List.of(0.8f, 0.6f)),
                parent("doc-1#p2", "父块丙的正文", List.of(0f, 1f)));

        RagSearchService service = searchService(vectorStore, properties, pointsPort, mock(EmbeddingModel.class));

        List<Document> results = service.search("问题", 2, true, null, null);

        // λ=0.5：甲先选；乙与甲 cos=0.8 → 0.47-0.4=0.07；丙与甲 cos=0 → 0.45 → 选丙
        assertThat(results).extracting(Document::getText)
                .containsExactly("父块甲的正文", "父块丙的正文");
    }

    @Test
    void mmrAppliesToPlainStrategiesViaEmbedding() {
        VectorStore vectorStore = mock(VectorStore.class);
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        RagProperties properties = fixedProperties();
        properties.setMmrLambda(0.5);

        Document a = plainHit("内容甲", 0.95);
        Document b = plainHit("内容乙", 0.94);
        Document c = plainHit("内容丙", 0.90);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(a, b, c));
        when(embeddingModel.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            List<float[]> vectors = new ArrayList<>(texts.size());
            for (String text : texts) {
                if (text.contains("甲")) {
                    vectors.add(new float[] { 1f, 0f });
                } else if (text.contains("乙")) {
                    vectors.add(new float[] { 0.8f, 0.6f });
                } else {
                    vectors.add(new float[] { 0f, 1f });
                }
            }
            return vectors;
        });

        RagSearchService service = fixedService(vectorStore, embeddingModel);

        List<Document> results = service.search("问题", 2, true, null, null);

        assertThat(results).extracting(Document::getText).containsExactly("内容甲", "内容丙");
    }

    @Test
    void mmrUsesTrueNegativeMaxSimilarityInsteadOfClampingToZero() {
        VectorStore vectorStore = mock(VectorStore.class);
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        RagProperties properties = fixedProperties();
        properties.setMmrLambda(0.5);

        Document a = plainHit("内容甲", 0.95);
        Document b = plainHit("内容乙", 0.80);
        Document c = plainHit("内容丙", 0.90);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(a, b, c));
        when(embeddingModel.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            List<float[]> vectors = new ArrayList<>(texts.size());
            for (String text : texts) {
                if (text.contains("甲")) {
                    vectors.add(new float[] { 1f, 0f });
                } else if (text.contains("乙")) {
                    // 与甲方向相反：余弦为 -1
                    vectors.add(new float[] { -1f, 0f });
                } else {
                    vectors.add(new float[] { 0f, 1f });
                }
            }
            return vectors;
        });

        RagSearchService service = fixedService(vectorStore, embeddingModel);

        List<Document> results = service.search("问题", 2, true, null, null);

        // 甲先选（分数最高）。乙与甲 cos=-1：
        // 真实最大值 → 0.5*0.8 + 0.5*1 = 0.9，大于丙 0.45 → 选乙；
        // 旧实现把负余弦钳到 0 → 乙 0.4，小于丙 0.45 → 选丙。
        assertThat(results).extracting(Document::getText).containsExactly("内容甲", "内容乙");
    }

    @Test
    void searchWithTagsAndCategoryBuildsCombinedFilter() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = fixedProperties();
        properties.setMinScore(0.42);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        RagSearchService service = searchService(vectorStore, properties,
                new FakeDocumentPointsPort(), mock(EmbeddingModel.class));

        service.search("任意问题", 4, true, List.of("rag"), "技术");

        SearchRequest request = captorRequest(vectorStore);
        // 过滤会缩小候选集：按 4 倍召回；阈值必须来自配置而不是被丢掉
        assertThat(request.getTopK()).isEqualTo(16);
        assertThat(request.getSimilarityThreshold()).isEqualTo(0.42);
        Filter.Expression filter = request.getFilterExpression();
        assertThat(filter).isNotNull();
        // 组合方式必须是 AND（tags/category 同时满足），而不是命中任一
        assertThat(combinators(filter)).isNotEmpty().containsOnly(Filter.ExpressionType.AND);
        assertThat(leaves(filter))
                .anySatisfy(leaf -> assertLeaf(leaf, Filter.ExpressionType.IN, "tags", List.of("rag")))
                .anySatisfy(leaf -> assertLeaf(leaf, Filter.ExpressionType.EQ, "category", "技术"))
                .anySatisfy(leaf -> assertLeaf(leaf, Filter.ExpressionType.IN,
                        "chunk_type", List.of("chunk", "child")));
    }

    @Test
    void searchCategoryFilterValueIsLowerCased() {
        VectorStore vectorStore = mock(VectorStore.class);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        RagSearchService service = fixedService(vectorStore, mock(EmbeddingModel.class));

        service.search("任意问题", 4, true, null, "Arch");

        Filter.Expression filter = captorFilter(vectorStore);
        // 存储侧 category 经 DocumentTags 小写化，查询侧必须同步小写才不落空
        assertThat(combinators(filter)).containsOnly(Filter.ExpressionType.AND);
        assertThat(leaves(filter))
                .anySatisfy(leaf -> assertLeaf(leaf, Filter.ExpressionType.EQ, "category", "arch"))
                // 非 Parent-Child 策略也排除父块点（过滤与数据形态绑定）
                .anySatisfy(leaf -> assertLeaf(leaf, Filter.ExpressionType.IN,
                        "chunk_type", List.of("chunk", "child")));
    }

    @Test
    void searchTopKIsClampedToConfiguredMax() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = fixedProperties();
        properties.setMaxTopK(2);
        properties.setDefaultTopK(1);
        // 关闭 MMR，让 fetchTopK 只由 requestedTopK 决定（MMR 会放大候选）
        properties.setMmrLambda(1d);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(
                plainHit("甲", 0.9), plainHit("乙", 0.8), plainHit("丙", 0.7)));
        RagSearchService service = searchService(vectorStore, properties,
                new FakeDocumentPointsPort(), mock(EmbeddingModel.class));

        assertThat(service.search("问题", 99, true, null, null)).hasSize(2);

        ArgumentCaptor<SearchRequest> request = ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectorStore).similaritySearch(request.capture());
        assertThat(request.getValue().getTopK()).isEqualTo(2);
    }

    @Test
    void searchTopKFallsBackToDefaultForNullOrNonPositive() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = fixedProperties();
        properties.setMaxTopK(2);
        properties.setDefaultTopK(1);
        properties.setMmrLambda(1d);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(
                plainHit("甲", 0.9), plainHit("乙", 0.8), plainHit("丙", 0.7)));
        RagSearchService service = searchService(vectorStore, properties,
                new FakeDocumentPointsPort(), mock(EmbeddingModel.class));

        assertThat(service.search("问题", null, true, null, null)).hasSize(1);
        assertThat(service.search("问题", -5, true, null, null)).hasSize(1);

        ArgumentCaptor<SearchRequest> request = ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectorStore, times(2)).similaritySearch(request.capture());
        assertThat(request.getAllValues()).extracting(SearchRequest::getTopK).containsExactly(1, 1);
    }

    @Test
    void parentChildSearchFiltersChildrenAndExpandsWithMatchedTextAnchor() {
        VectorStore vectorStore = mock(VectorStore.class);
        FakeDocumentPointsPort pointsPort = new FakeDocumentPointsPort();
        RagProperties properties = parentChildProperties();
        Document child = Document.builder()
                .id(UUID.randomUUID().toString())
                .text("指南 > 安装\n命中的子块")
                .metadata(Map.of("chunk_type", "child", "parent_id", "doc-1#p0",
                        "chunk_index", 0, "chunk_count", 1,
                        "heading_path", "指南 > 安装", "source", "handbook"))
                .score(0.9)
                .build();
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(child));
        pointsPort.parents = Map.of("doc-1#p0",
                new ParentPoint("doc-1#p0", "uuid-1", "父块完整正文", null));
        RagSearchService service = searchService(vectorStore, properties, pointsPort, mock(EmbeddingModel.class));

        List<Document> results = service.search("问题", 2, true, null, null);

        // 区分度：不按 parent_id 取回父块时，结果会是子块原文
        assertThat(results).extracting(Document::getText).containsExactly("父块完整正文");
        // 展开结果的文档 id 是父块 pointId，而不是 parentId（真实数据里 parentId 不是 UUID）
        assertThat(results.getFirst().getId()).isEqualTo("uuid-1");
        assertThat(results.getFirst().getMetadata())
                .containsEntry("matched_text", "命中的子块")
                // 展开结果是父块：类型必须改写，子块专属计数字段不得残留
                .containsEntry("chunk_type", "parent")
                // 业务 metadata（source 等）须在展开后保留，供 header 渲染使用
                .containsEntry("source", "handbook")
                .doesNotContainKeys("chunk_index", "chunk_count");
        assertThat(pointsPort.fetchParentsCalls).containsExactly(Set.of("doc-1#p0"));

        Filter.Expression filter = captorFilter(vectorStore);
        // Parent-Child 只召回子块：断言表达式本身，而不是“有没有过滤”
        assertLeaf(filter, Filter.ExpressionType.EQ, "chunk_type", "child");
    }

    @Test
    void parentChildSearchFallsBackToChildTextWhenParentPointIsMissing() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = parentChildProperties();
        Document child = Document.builder()
                .id(UUID.randomUUID().toString())
                .text("指南 > 安装\n命中的子块")
                .metadata(Map.of("chunk_type", "child", "parent_id", "doc-1#p0"))
                .score(0.9)
                .build();
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(child));
        RagSearchService service = searchService(vectorStore, properties,
                new FakeDocumentPointsPort(), mock(EmbeddingModel.class));

        List<Document> results = service.search("问题", 2, true, null, null);

        // 父块 point 缺失（旧数据/取回失败）时回退子块原文，检索不中断
        assertThat(results).extracting(Document::getText).containsExactly("指南 > 安装\n命中的子块");
    }

    @Test
    void parentChildSearchKeepsBestScoringHitPerParent() {
        VectorStore vectorStore = mock(VectorStore.class);
        FakeDocumentPointsPort pointsPort = new FakeDocumentPointsPort();
        RagProperties properties = parentChildProperties();
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(
                childHit("doc-1#p0", "较高分子块", 0.9),
                childHit("doc-1#p0", "较低分子块", 0.7),
                childHit("doc-1#p1", "另一父块子块", 0.8)));
        pointsPort.parents = Map.ofEntries(
                parent("doc-1#p0", "父块一", null),
                parent("doc-1#p1", "父块二", null));
        RagSearchService service = searchService(vectorStore, properties, pointsPort, mock(EmbeddingModel.class));

        List<Document> results = service.search("问题", 2, true, null, null);

        // 同一父块只展开一次，且保留最高分子块的 matched_text
        // （输入按相似度降序时，第一条即最高分；乱序语义见下邻用例）
        assertThat(results).extracting(Document::getText).containsExactly("父块一", "父块二");
        assertThat(results.getFirst().getMetadata()).containsEntry("matched_text", "较高分子块");
    }

    @Test
    void parentChildSearchKeepsFirstHitPerParentWhenInputArrivesUnordered() {
        VectorStore vectorStore = mock(VectorStore.class);
        FakeDocumentPointsPort pointsPort = new FakeDocumentPointsPort();
        RagProperties properties = parentChildProperties();
        // 故意乱序：低分在前、高分在后。生产实现用 putIfAbsent 保留每个父块的
        // 第一条命中（依赖向量检索按相似度降序返回的输入契约），并不做分数比较：
        // 本用例锁定该真实语义，防止“按分数取最大”的误读在重构时被静默改变。
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(
                childHit("doc-1#p0", "先到的低分子块", 0.7),
                childHit("doc-1#p0", "后到的较高分子块", 0.9),
                childHit("doc-1#p1", "另一父块子块", 0.8)));
        pointsPort.parents = Map.ofEntries(
                parent("doc-1#p0", "父块一", null),
                parent("doc-1#p1", "父块二", null));
        RagSearchService service = searchService(vectorStore, properties, pointsPort, mock(EmbeddingModel.class));

        List<Document> results = service.search("问题", 2, true, null, null);

        assertThat(results).extracting(Document::getText).containsExactly("父块一", "父块二");
        // 判别行：RagSearchService.expandToParents 的 bestByParent.putIfAbsent；
        // 若改为按 score 比较替换，本断言会红（matched_text 变为较高分子块）
        assertThat(results.getFirst().getMetadata()).containsEntry("matched_text", "先到的低分子块");
    }

    @Test
    void parentExpansionWithoutMmrKeepsHighestScoresAndTruncates() {
        VectorStore vectorStore = mock(VectorStore.class);
        FakeDocumentPointsPort pointsPort = new FakeDocumentPointsPort();
        RagProperties properties = parentChildProperties();
        properties.setMmrLambda(1d);
        // 输入故意乱序：不排序时按输入顺序截取会得到“父块零、父块一”
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(
                childHit("doc-1#p0", "低分子块", 0.5),
                childHit("doc-1#p1", "最高分子块", 0.9),
                childHit("doc-1#p2", "中间分子块", 0.7)));
        pointsPort.parents = Map.ofEntries(
                parent("doc-1#p0", "父块零", null),
                parent("doc-1#p1", "父块一", null),
                parent("doc-1#p2", "父块二", null));
        RagSearchService service = searchService(vectorStore, properties, pointsPort, mock(EmbeddingModel.class));

        List<Document> results = service.search("问题", 2, true, null, null);

        // 区分度：去掉 selectTop 的分数排序时得到输入顺序（父块零、父块一）
        assertThat(results).extracting(Document::getText).containsExactly("父块一", "父块二");
    }

    @Test
    void parentChildSearchWithoutParentIdPassesOnlyRealParentIdsToFetchParents() {
        VectorStore vectorStore = mock(VectorStore.class);
        FakeDocumentPointsPort pointsPort = new FakeDocumentPointsPort();
        RagProperties properties = parentChildProperties();
        Document child = Document.builder()
                .id(UUID.randomUUID().toString())
                .text("缺少 parent_id 的子块")
                .metadata(Map.of("chunk_type", "child"))
                .score(0.9)
                .build();
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(child));
        RagSearchService service = searchService(vectorStore, properties, pointsPort, mock(EmbeddingModel.class));

        List<Document> results = service.search("问题", 2, true, null, null);

        // 兜底键 point:<id> 只用于去重，不得作为伪 parent id 传给 fetchParents：
        // 不变式是“每次调用传的都是真实父块 id 集合（此处为空）”；是否发生调用
        // 本身（空集合优化）不锁定——旧断言 containsExactly(Set.of()) 把无害的
        // 跳过空调用优化也判红，属于过度指定交互（F-4-3）。
        assertThat(results).extracting(Document::getText).containsExactly("缺少 parent_id 的子块");
        assertThat(pointsPort.fetchParentsCalls)
                .allSatisfy(ids -> assertThat(ids).isEmpty());
    }

    @Test
    void parentChildSearchWithoutExpansionReturnsRawChildren() {
        VectorStore vectorStore = mock(VectorStore.class);
        FakeDocumentPointsPort pointsPort = new FakeDocumentPointsPort();
        RagProperties properties = parentChildProperties();
        when(vectorStore.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(childHit("doc-1#p0", "子块原文", 0.9)));
        pointsPort.parents = Map.ofEntries(parent("doc-1#p0", "父块正文", null));
        RagSearchService service = searchService(vectorStore, properties, pointsPort, mock(EmbeddingModel.class));

        List<Document> results = service.search("问题", 2, false, null, null);

        assertThat(results).extracting(Document::getText).containsExactly("子块原文");
        assertThat(pointsPort.fetchParentsCalls).isEmpty();
    }

    @Test
    void plainTopKTruncationReturnsImmutableCopy() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = fixedProperties();
        properties.setMmrLambda(1d);
        List<Document> hits = new ArrayList<>(List.of(plainHit("甲", 0.9), plainHit("乙", 0.8)));
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(hits);
        RagSearchService service = searchService(vectorStore, properties,
                new FakeDocumentPointsPort(), mock(EmbeddingModel.class));

        List<Document> results = service.search("问题", 1, true, null, null);

        assertThat(results).extracting(Document::getText).containsExactly("甲");
        // subList 视图与检索结果共享底层列表：清空后视图随之变空，add 还会写穿回去。
        // 与 MMR 回退分支一样返回不可变副本后，这两个断言都成立。
        hits.clear();
        assertThat(results).extracting(Document::getText).containsExactly("甲");
        assertThatThrownBy(() -> results.add(plainHit("丙", 0.1)))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void mmrEmbeddingFailureFallsBackToRelevanceOrderAsImmutableCopy() {
        VectorStore vectorStore = mock(VectorStore.class);
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        RagProperties properties = fixedProperties();
        properties.setMmrLambda(0.5);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(
                new ArrayList<>(List.of(plainHit("甲", 0.95), plainHit("乙", 0.94), plainHit("丙", 0.90))));
        when(embeddingModel.embed(anyList())).thenThrow(new IllegalStateException("embedding down"));
        RagSearchService service = fixedService(vectorStore, embeddingModel);

        // 向量化失败：回退为输入的相关性顺序，而不是抛错或空结果
        List<Document> results = service.search("问题", 2, true, null, null);

        assertThat(results).extracting(Document::getText).containsExactly("甲", "乙");
        // 回退返回值必须与其它分支一致是不可变副本：subList 视图可被调用方修改且持有整个 backing list
        assertThatThrownBy(() -> results.add(plainHit("丁", 0.1)))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void parentFetchFailureFallsBackToChildText() {
        // F-3-2：fetchParents 本身抛异常（瞬时故障）须与父块缺失同路回退子块原文，
        // 而不是让已成功的向量检索整体失败（Javadoc 承诺的“取回失败”回退）
        VectorStore vectorStore = mock(VectorStore.class);
        FakeDocumentPointsPort pointsPort = new FakeDocumentPointsPort();
        pointsPort.fetchParentsFailure = new IllegalStateException("qdrant down");
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(
                childHit("doc-1#p0", "命中的子块", 0.9)));
        RagSearchService service = searchService(vectorStore, parentChildProperties(), pointsPort,
                mock(EmbeddingModel.class));

        List<Document> results = service.search("问题", 2, true, null, null);

        assertThat(results).extracting(Document::getText).containsExactly("命中的子块");
    }

    @Test
    void mmrSkipsNaNScoredCandidatesInsteadOfSelectingNull() {
        // F-3-10：NaN 分数候选恒不大于 bestValue，旧实现会选出 null 并 NPE；
        // 修正后非有限分数候选被跳过，只返回有限分数的候选
        VectorStore vectorStore = mock(VectorStore.class);
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        RagProperties properties = fixedProperties();
        properties.setMmrLambda(0.5);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(
                plainHit("坏分数甲", Double.NaN),
                plainHit("坏分数乙", Double.NaN),
                plainHit("正常分数", 0.9)));
        when(embeddingModel.embed(anyList())).thenReturn(List.of(
                new float[] {1f, 0f}, new float[] {0f, 1f}, new float[] {1f, 1f}));
        RagSearchService service = searchService(vectorStore, properties,
                new FakeDocumentPointsPort(), embeddingModel);

        List<Document> results = service.search("问题", 2, true, null, null);

        assertThat(results).extracting(Document::getText).containsExactly("正常分数");
    }

    @Test
    void defaultTopKOfZeroIsClampedToOne() {
        // F-3-10：defaultTopK 配成 0 时 resolveTopK 旧实现返回 0（MMR 路径却仍选一条）；
        // 修正后请求量至少钳到 1，非 MMR 路径的 fetchTopK 可见
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = fixedProperties();
        properties.setMmrLambda(1d);
        properties.setDefaultTopK(0);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        RagSearchService service = searchService(vectorStore, properties,
                new FakeDocumentPointsPort(), mock(EmbeddingModel.class));

        service.search("问题", null, false, null, null);

        assertThat(captorRequest(vectorStore).getTopK()).isEqualTo(1);
    }

    @Test
    void blankQueryShortCircuitsBeforeVectorSearch() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagSearchService service = searchService(vectorStore, new RagProperties(),
                new FakeDocumentPointsPort(), mock(EmbeddingModel.class));

        assertThat(service.search("  ", 3, true, null, null)).isEmpty();
        verifyNoInteractions(vectorStore);
    }

    @Test
    void fetchTopKStaysWithinInternalCapForHugeMaxTopK() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = fixedProperties();
        properties.setMaxTopK(Integer.MAX_VALUE);
        properties.setMmrLambda(0.5);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(
                plainHit("甲", 0.9), plainHit("乙", 0.8)));
        RagSearchService service = searchService(vectorStore, properties,
                new FakeDocumentPointsPort(), mock(EmbeddingModel.class));

        service.search("问题", Integer.MAX_VALUE, true, null, null);

        ArgumentCaptor<SearchRequest> request = ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectorStore).similaritySearch(request.capture());
        // resolveTopK 已先把请求量钳到硬上限，乘法在当前调用链上不可能溢出：
        // 本用例锁定的是“巨大 topK 最终只会是 100”，而不是任意 1..100
        assertThat(request.getValue().getTopK()).isEqualTo(100);
    }

    @Test
    void fetchTopKWithoutExpansionKeepsRequestedValueBelowCap() {
        VectorStore vectorStore = mock(VectorStore.class);
        RagProperties properties = fixedProperties();
        properties.setMaxTopK(50);
        properties.setMmrLambda(1.0);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        RagSearchService service = searchService(vectorStore, properties,
                new FakeDocumentPointsPort(), mock(EmbeddingModel.class));

        service.search("问题", 10, false, null, null);

        ArgumentCaptor<SearchRequest> request = ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectorStore).similaritySearch(request.capture());
        // 未触发候选放大的分支必须原样使用请求量，而不是总被放大到硬上限
        assertThat(request.getValue().getTopK()).isEqualTo(10);
    }

    private static Document childHit(String parentId, String text, double score) {
        return Document.builder()
                .id(UUID.randomUUID().toString())
                .text(text)
                .metadata(Map.of("chunk_type", "child", "parent_id", parentId))
                .score(score)
                .build();
    }

    private static Document plainHit(String text, double score) {
        return Document.builder()
                .id(UUID.randomUUID().toString())
                .text(text)
                .metadata(Map.of("chunk_type", "chunk"))
                .score(score)
                .build();
    }

    private static Map.Entry<String, ParentPoint> parent(String parentId, String text, List<Float> vector) {
        float[] v = vector == null ? null : toFloatArray(vector);
        // pointId 必须与 parentId 可区分：误把 parentId 当文档 id 时断言才能发现
        return Map.entry(parentId, new ParentPoint(parentId, "point-" + parentId, text, v));
    }

    private static float[] toFloatArray(List<Float> vector) {
        float[] result = new float[vector.size()];
        for (int i = 0; i < vector.size(); i++) {
            result[i] = vector.get(i);
        }
        return result;
    }
}
