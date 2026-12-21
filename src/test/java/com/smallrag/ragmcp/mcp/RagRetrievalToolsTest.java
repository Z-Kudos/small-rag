package com.smallrag.ragmcp.mcp;

import com.smallrag.ragmcp.rag.QueryUnavailableException;
import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.edit.ChunkEditService;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import com.smallrag.ragmcp.config.QdrantProperties;
import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.IndexActivityGuard;
import com.smallrag.ragmcp.rag.QueryCircuitBreaker;
import com.smallrag.ragmcp.rag.chunking.ChunkingService;
import com.smallrag.ragmcp.rag.archive.DocumentArchive;
import com.smallrag.ragmcp.rag.vectorstore.ChunkCatalog;
import com.smallrag.ragmcp.rag.vectorstore.ChunkSummary;
import com.smallrag.ragmcp.rag.vectorstore.FakeDocumentPointsPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static com.smallrag.ragmcp.mcp.ChunkCatalogFixture.CHILD_1_POINT;
import static com.smallrag.ragmcp.mcp.ChunkCatalogFixture.CHILD_2_POINT;
import static com.smallrag.ragmcp.mcp.ChunkCatalogFixture.PARENT_POINT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 检索与 chunk 读写 MCP 工具的单元测试（mock 目录与编辑服务）。
 *
 * @author zjk
 */
class RagRetrievalToolsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private RagService ragService;
    private ChunkEditService chunkEditService;
    private ChunkCatalog chunkCatalog;
    private RagRetrievalTools tools;

    @BeforeEach
    void setUp() {
        ragService = mock(RagService.class);
        chunkEditService = mock(ChunkEditService.class);
        chunkCatalog = ChunkCatalogFixture.stub(mock(ChunkCatalog.class));
        tools = new RagRetrievalTools(ragService, chunkEditService, chunkCatalog, MAPPER);
    }

    @Test
    void blankQueryIsRejectedWithoutTouchingServices() {
        // rag_search 返回错误 JSON；rag_query 保持纯文本契约
        assertThat(tools.ragSearch("   ", null, null, null, null, null))
                .contains("\"error\"")
                .contains("query 不能为空");
        assertThat(tools.ragQuery("", null, null, null)).isEqualTo("查询失败: query 不能为空");
        assertThat(tools.ragQuery(null, null, null, null)).isEqualTo("查询失败: query 不能为空");
        verifyNoInteractions(ragService);
    }

    @Test
    void ragChunksListsDocumentChunks() throws Exception {
        String json = tools.ragChunks("doc-1", null);

        assertThat(json).contains("\"documentId\":\"doc-1\"")
                .contains(PARENT_POINT);
        // 数值断言走 JSON 字段：contains("\"count\":3") 对 "count":30 也成立
        assertThat(MAPPER.readTree(json).path("count").intValue()).isEqualTo(3);
        // 顶层字段顺序稳定（LinkedHashMap），便于客户端/快照依赖
        assertThat(json).startsWith("{\"documentId\":\"doc-1\",\"count\":");
    }

    @Test
    void ragChunksReportsTruncationAndClampsLimit() throws Exception {
        String one = tools.ragChunks("doc-1", 1);
        assertThat(MAPPER.readTree(one).path("count").intValue()).isEqualTo(1);
        assertThat(MAPPER.readTree(one).path("truncated").booleanValue()).isTrue();

        // 非正数钳到 1，而不是返回空列表
        String clamped = tools.ragChunks("doc-1", 0);
        assertThat(MAPPER.readTree(clamped).path("count").intValue()).isEqualTo(1);
        assertThat(MAPPER.readTree(clamped).path("truncated").booleanValue()).isTrue();

        // 上限大于总数时不截断
        assertThat(MAPPER.readTree(tools.ragChunks("doc-1", 99)).path("truncated").booleanValue())
                .isFalse();
    }

    @Test
    void ragChunksClampsToMaxChunkLimit() throws Exception {
        ChunkCatalog bigCatalog = mock(ChunkCatalog.class);
        List<ChunkSummary> many = java.util.stream.IntStream
                .range(0, RagRetrievalTools.MAX_CHUNK_LIMIT + 1)
                .mapToObj(i -> new ChunkSummary("point-" + i, "片段" + i,
                        Map.of("doc_id", "doc-1", "chunk_type", "chunk", "chunk_index", i)))
                .toList();
        when(bigCatalog.listChunks("doc-1")).thenReturn(many);
        RagRetrievalTools bigTools =
                new RagRetrievalTools(ragService, chunkEditService, bigCatalog, MAPPER);

        String json = bigTools.ragChunks("doc-1", Integer.MAX_VALUE);

        // 区分度：删掉 Math.min(MAX_CHUNK_LIMIT, limit) 时 count 是 501
        assertThat(MAPPER.readTree(json).path("count").intValue())
                .isEqualTo(RagRetrievalTools.MAX_CHUNK_LIMIT);
        assertThat(MAPPER.readTree(json).path("truncated").booleanValue()).isTrue();
    }

    @Test
    void ragChunksUnknownDocumentReturnsNoteInsteadOfBareEmptySuccess() throws Exception {
        when(chunkCatalog.listChunks("missing-doc")).thenReturn(List.of());

        String json = tools.ragChunks("missing-doc", null);

        // F-2-2：未知 documentId 不能与“文档真实无片段”同形；保留成功形状但附加 note
        var node = MAPPER.readTree(json);
        assertThat(node.path("count").intValue()).isZero();
        assertThat(node.path("chunks").size()).isZero();
        assertThat(node.has("error")).isFalse();
        assertThat(node.path("note").stringValue()).contains("未找到该文档").contains("missing-doc");
        // 非空结果不得带 note（避免客户端把 note 当成恒定字段）
        assertThat(MAPPER.readTree(tools.ragChunks("doc-1", null)).has("note")).isFalse();
    }

    @Test
    void queryAndSearchDebugLogsRecordOnlyQueryLength() {
        String secretQuery = "敏感查询内容xyz";
        when(ragService.query(secretQuery, 2, null, null)).thenReturn("上下文");
        when(ragService.search(secretQuery, 2, true, null, null)).thenReturn(List.of());

        // F-2-3：查询全文不得进 debug 日志（与入库只记长度的策略一致）
        String logged = McpToolSupportTest.captureDebugLog(RagRetrievalTools.class, () -> {
            tools.ragQuery(secretQuery, 2, null, null);
            tools.ragSearch(secretQuery, 2, null, null, null, null);
        });

        assertThat(logged).contains("queryLength=9").doesNotContain(secretQuery);
    }

    @Test
    void ragGetChunkDelegatesToEditService() {
        when(chunkEditService.getChunk(PARENT_POINT))
                .thenReturn("{\"pointId\":\"" + PARENT_POINT + "\",\"text\":\"来自编辑服务\"}");

        String json = tools.ragGetChunk(PARENT_POINT);

        // 区分度：即使不调用编辑服务、直接回显 pointId，旧断言也通过
        assertThat(json).contains("来自编辑服务");
        verify(chunkEditService).getChunk(PARENT_POINT);
    }

    @Test
    void ragEditChunkSurfacesExpectedTextMismatch() {
        doThrow(new IllegalArgumentException(
                        "expectedText 与当前 chunk 内容不一致，请先 rag_get_chunk 确认当前内容"))
                .when(chunkEditService).editChunk(PARENT_POINT, "new", "old");

        String json = tools.ragEditChunk(PARENT_POINT, "new", "old");

        assertThat(json).contains("expectedText 与当前 chunk 内容不一致");
    }

    @Test
    void ragDeleteChunkRequiresConfirm() {
        doThrow(new IllegalArgumentException("删除 chunk 需要显式 confirm=true"))
                .when(chunkEditService).deleteChunk(PARENT_POINT, false, null);

        String json = tools.ragDeleteChunk(PARENT_POINT, false, null);

        assertThat(json).contains("confirm=true");
    }

    @Test
    void ragSearchExpandGraphToleratesMissingHeadingMetadata() {
        var hit = Document.builder()
                .id("point-1").text("正文片段")
                .metadata(Map.of("doc_id", "doc-1")).build();
        when(ragService.search("q", 4, true, null, null)).thenReturn(List.of(hit));

        String json = tools.ragSearch("q", 4, true, true, null, null);

        assertThat(json).contains("\"graph\"").contains("\"hitCount\":1")
                .doesNotContain("\"error\"");
    }

    @Test
    void ragSearchForwardsExpandFalseInsteadOfDefaultingToTrue() {
        when(ragService.search("q", 2, false, null, null)).thenReturn(List.of());

        String json = tools.ragSearch("q", 2, false, null, null, null);

        assertThat(json).contains("\"hitCount\":0");
        verify(ragService).search("q", 2, false, null, null);
    }

    @Test
    void ragSearchConvergesUnexpectedFailureToErrorJson() {
        when(ragService.search("q", null, true, null, null)).thenThrow(
                new RuntimeException("检索后端不可用", new IllegalStateException("collection missing")));

        String json = tools.ragSearch("q", null, null, null, null, null);

        assertThat(json).contains("\"error\"")
                .contains("检索失败")
                .contains("collection missing");
    }

    @Test
    void ragChunksBlankDocumentIdRejected() {
        String json = tools.ragChunks(" ", null);

        assertThat(json).contains("documentId 不能为空");
    }

    @Test
    void ragChunksOrdersParentBeforeItsChildren() throws Exception {
        String json = tools.ragChunks("doc-1", null);

        var chunks = MAPPER.readTree(json).path("chunks");
        // 树序：父块没有 chunk_index，旧排序把它排到所有子块之后
        assertThat(chunks.get(0).path("pointId").stringValue()).isEqualTo(PARENT_POINT);
        assertThat(chunks.get(0).path("type").stringValue()).isEqualTo("parent");
        assertThat(chunks.get(1).path("pointId").stringValue()).isEqualTo(CHILD_1_POINT);
        assertThat(chunks.get(2).path("pointId").stringValue()).isEqualTo(CHILD_2_POINT);
    }

    @Test
    void ragGetChunkBlankPointIdRejectedBeforeService() {
        assertThat(tools.ragGetChunk(" ")).contains("pointId 不能为空");
        verifyNoInteractions(chunkEditService);
    }

    @Test
    void ragEditAndDeleteChunkBlankPointIdRejectedBeforeService() {
        assertThat(tools.ragEditChunk("", "new", null)).contains("pointId 不能为空");
        assertThat(tools.ragDeleteChunk(null, true, null)).contains("pointId 不能为空");
        verifyNoInteractions(chunkEditService);
    }

    @Test
    void ragQueryReturnsServiceContextVerbatim() {
        when(ragService.query("q", 2, List.of("rag"), "运维")).thenReturn("[1] 来源: handbook\n正文");

        // 委托：工具不得改写、截断或重新编号服务层拼装的上下文
        assertThat(tools.ragQuery("q", 2, List.of("rag"), "运维"))
                .isEqualTo("[1] 来源: handbook\n正文");
    }

    @Test
    void queryConvergesContextFailureToPlainText() {
        when(ragService.query("q", null, null, null)).thenThrow(
                new RuntimeException("上下文拼装失败", new IllegalStateException("metadata 为空")));

        String result = tools.ragQuery("q", null, null, null);

        assertThat(result)
                .contains("查询失败")
                .contains("metadata 为空")
                .doesNotContain("\"error\"");
    }

    @Test
    void ragEditChunkPassesNullNewTextToServiceAndSurfacesItsRejection() {
        // null 拒绝发生在服务层：工具只负责委托并把 IllegalArgumentException 收敛为 error JSON
        doThrow(new IllegalArgumentException("newText 不能为空"))
                .when(chunkEditService).editChunk(PARENT_POINT, null, null);

        String json = tools.ragEditChunk(PARENT_POINT, null, null);

        assertThat(json).contains("newText 不能为空");
        verify(chunkEditService).editChunk(PARENT_POINT, null, null);
    }

    @Test
    void searchBreakerOpenReturnsFriendlyMessageWithoutRootCause() {
        when(ragService.search("q", 4, true, null, null)).thenThrow(
                new QueryUnavailableException(
                        "知识库检索暂时不可用（熔断已打开，请稍后重试）",
                        new RuntimeException("call not permitted in breaker")));

        assertThat(tools.ragSearch("q", 4, true, null, null, null))
                .contains("熔断已打开")
                .doesNotContain("call not permitted");
    }

    @Test
    void ragQueryRedactsSecretsFromRealServiceFailureReturn() {
        // I-1 真实路径：真实 RagService.query 把检索失败吞为返回值字符串（工具层不进 catch），
        // 经 RagRetrievalTools.ragQuery 透出时回执仍不得含根因中的密钥（而非 mock 服务层抛异常）
        VectorStore vectorStore = mock(VectorStore.class);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenThrow(
                new RuntimeException("检索后端不可用", new IllegalStateException(
                        "connect http://user:s3cr3t99@host:11434/v1 failed auth sk-secretvalue1")));
        RagProperties properties = new RagProperties();
        RagService realService = new RagService(vectorStore, properties,
                new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                new ChunkingService(properties, mock(EmbeddingModel.class)),
                mock(DocumentArchive.class), new FakeDocumentPointsPort(),
                mock(EmbeddingModel.class), new IndexActivityGuard());
        RagRetrievalTools realTools =
                new RagRetrievalTools(realService, chunkEditService, chunkCatalog, MAPPER);

        String result = realTools.ragQuery("任意问题", 3, null, null);

        assertThat(result)
                .contains("知识库检索失败")
                .doesNotContain("s3cr3t99")
                .doesNotContain("sk-secretvalue1")
                .contains("***@host:11434");
    }

    @Test
    void queryBreakerDefenseKeepsFriendlyMessageIfServiceRethrows() {
        // 防御性分支：真实 RagService.query 已把熔断异常转为纯文本（RagServiceTest 覆盖），
        // 这里锁定 MCP 层保留的兜底翻译，防止未来服务层重新抛出时退化为英文根因。
        when(ragService.query("q", null, null, null)).thenThrow(
                new QueryUnavailableException(
                        "知识库检索暂时不可用（熔断已打开，请稍后重试）",
                        new RuntimeException("underlying")));

        String result = tools.ragQuery("q", null, null, null);

        assertThat(result)
                .contains("查询失败")
                .contains("熔断已打开")
                .doesNotContain("underlying");
    }
}
