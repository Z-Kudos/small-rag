package com.smallrag.ragmcp.rag.eval;

import com.smallrag.ragmcp.config.QdrantProperties;
import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.IndexActivityGuard;
import com.smallrag.ragmcp.rag.QueryCircuitBreaker;
import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.archive.DocumentArchive;
import com.smallrag.ragmcp.rag.chunking.ChunkingService;
import com.smallrag.ragmcp.rag.chunking.ChunkingStrategy;
import com.smallrag.ragmcp.rag.vectorstore.FakeDocumentPointsPort;
import com.smallrag.ragmcp.rag.vectorstore.TestEmbeddingModels;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 离线 RAG 管线评测：真实切分 + 真实检索流程 + 确定性哈希向量模型。
 *
 * <p>不依赖 Qdrant / Embedding 服务：用 {@link SimpleVectorStore} 与
 * 基于 token 哈希的 {@link EmbeddingModel} 跑通“入库 → 切分 → 向量化 →
 * 检索 → 文档级指标”。指标用于回归切分/检索行为（纯相关排序；MMR 多样性由
 * RagSearchServiceTest 覆盖），不代表真实语义模型的效果；真实语料评测需另行接入
 * Embedding 服务。
 *
 * @author zjk
 */
class RagPipelineEvaluationTest {

    // 让每篇语料都切成多块（最短的 mmr 语料约 66 当量，故窗口须小于该值），
    // 同时给上下文留出完整展开空间；指标满分依赖这组取值（F-11-2 前提守卫逐篇验证）。
    private static final int CHUNK_SIZE = 40;
    private static final int CHUNK_OVERLAP = 10;
    private static final int MAX_CHUNK_CHARS = 2_000;
    private static final int MAX_CONTEXT_CHARS = 20_000;
    private static final int EMBEDDING_DIMENSIONS = 64;

    private final ObjectMapper objectMapper = JsonMapper.builder().build();

    @TempDir
    Path tempDir;

    @Test
    void retrievesEveryTopicWithPerfectMetrics() {
        EvalContext context = context();

        List<Double> hits = new ArrayList<>();
        List<Double> rrs = new ArrayList<>();
        List<Double> ndcgs = new ArrayList<>();
        for (Map.Entry<String, String> query : context.queryToTopic().entrySet()) {
            String expectedDocId = context.docIds().get(query.getValue());
            List<String> ranked = rank(context.service().search(query.getKey(), 3, false, null, null));

            double hit = EvalMetrics.hitAtK(ranked, Set.of(expectedDocId), 3);
            double rr = EvalMetrics.reciprocalRank(ranked, Set.of(expectedDocId), 3);
            double ndcg = EvalMetrics.ndcgAtK(ranked, Set.of(expectedDocId), 3);
            // 单相关文档时 hit/rr/ndcg 等价于“期望文档排第 1”，三条断言不是三种独立信号
            // （F-11-4）；指标语义的区分（排名折扣、多相关理想 DCG、k 越界）由
            // EvalMetricsTest 覆盖，本评测只锁定管线产出的排名本身。
            // 逐条断言并带上 query：均值只报 0.75 时无法知道是哪条退化
            assertThat(hit).as("hit query=%s expected=%s ranked=%s", query.getKey(), expectedDocId, ranked)
                    .isEqualTo(1d);
            assertThat(rr).as("rr query=%s expected=%s ranked=%s", query.getKey(), expectedDocId, ranked)
                    .isCloseTo(1d, within(1e-9));
            assertThat(ndcg).as("ndcg query=%s expected=%s ranked=%s", query.getKey(), expectedDocId, ranked)
                    .isCloseTo(1d, within(1e-9));
            hits.add(hit);
            rrs.add(rr);
            ndcgs.add(ndcg);
        }

        assertThat(EvalMetrics.mean(hits)).isEqualTo(1d);
        assertThat(EvalMetrics.mean(rrs)).isCloseTo(1d, within(1e-9));
        assertThat(EvalMetrics.mean(ndcgs)).isCloseTo(1d, within(1e-9));
    }

    @Test
    void queryReturnsContextFromTheRelevantDocument() {
        EvalContext context = context();

        String answer = context.service().query(
                "How does IndexActivityGuard serialize indexing in a single instance?", 3, null, null);

        // “released by the owning thread” 也含子串 lease：必须断言租约获取的原句
        assertThat(answer).contains("IndexActivityGuard").contains("A lease is acquired");
    }

    @Test
    void searchReturnsDocumentsWithMetadataAndScoreContract() {
        // 与 retrievesEveryTopicWithPerfectMetrics 分工（F-11-1）：评测循环只抽取
        // doc_id 排名算指标、不看原始 Document；本用例锁定循环未覆盖的返回契约——
        // 每条命中都带 doc_id 元数据与非空相似度分数，且首项为相关文档。
        // MMR 的多样性选择仍由 RagSearchServiceTest 覆盖。
        EvalContext context = context();
        String expectedDocId = context.docIds().get("chunking");

        List<Document> hits = context.service().search(
                "How does parent child chunking expand child chunks?", 3, false, null, null);

        // 不绑定命中数：语料/阈值调整时只验证契约与首项
        assertThat(hits).isNotEmpty();
        assertThat(hits.getFirst().getMetadata().get("doc_id")).isEqualTo(expectedDocId);
        assertThat(hits).allSatisfy(hit -> {
            assertThat(hit.getMetadata()).containsKey("doc_id");
            assertThat(hit.getScore())
                    .as("命中必须带相似度分数: text=%s", hit.getText())
                    .isNotNull();
        });
    }

    private EvalContext context() {
        RagProperties properties = new RagProperties();
        properties.setArchiveDir(tempDir.resolve("archive").toString());
        properties.setMinScore(0d);
        properties.setMaxContextChars(MAX_CONTEXT_CHARS);
        properties.setMaxChunkChars(MAX_CHUNK_CHARS);
        // 评测只覆盖纯相关排序；MMR 开启后的多样性行为不在本评测的声明范围内
        properties.setMmrLambda(1.0d);
        properties.setChunkSize(CHUNK_SIZE);
        properties.setChunkOverlap(CHUNK_OVERLAP);
        properties.getChunking().setStrategy(ChunkingStrategy.RECURSIVE);

        EmbeddingModel embeddingModel = TestEmbeddingModels.hashing(EMBEDDING_DIMENSIONS);
        SimpleVectorStore vectorStore = SimpleVectorStore.builder(embeddingModel).build();
        ChunkingService chunkingService = new ChunkingService(properties, embeddingModel);
        DocumentArchive archive = new DocumentArchive(objectMapper, properties);
        RagService service = new RagService(vectorStore, properties,
                new QueryCircuitBreaker(properties), new QdrantProperties(), () -> false,
                chunkingService, archive, new FakeDocumentPointsPort(), embeddingModel, new IndexActivityGuard());

        Map<String, String> docIds = new LinkedHashMap<>();
        for (Map.Entry<String, String> doc : corpus().entrySet()) {
            RagService.IngestResult result = service.ingest(doc.getValue(), Map.of("topic", doc.getKey()));
            docIds.put(doc.getKey(), result.documentId());
            // 前提守卫（F-11-2）：每篇语料必须切成多块，否则该篇的多块检索路径
            // 不再被执行而指标仍可能满分；只看总块数会被“1 篇多块、其余单块”蒙混过关
            assertThat(result.chunkCount())
                    .as("doc=%s 必须切成多块（chunkSize=%s）", doc.getKey(), CHUNK_SIZE)
                    .isGreaterThanOrEqualTo(2);
        }
        return new EvalContext(service, docIds, queries());
    }

    private static List<String> rank(List<Document> documents) {
        return documents.stream()
                .map(document -> String.valueOf(document.getMetadata().get("doc_id")))
                .toList();
    }

    private static Map<String, String> corpus() {
        Map<String, String> docs = new LinkedHashMap<>();
        docs.put("vector-db", """
                Qdrant is the vector database used by this service. It stores embeddings and performs
                cosine similarity search over HNSW indexes. Collections are created automatically and
                points carry payload metadata for filtering.

                The gRPC endpoint is used for ingestion and retrieval, while the REST endpoint is used
                only for administration and health checks.
                """);
        docs.put("chunking", """
                Parent-child chunking stores a large parent block together with smaller child chunks.
                Retrieval matches child chunks first, then expands to the parent text. Child chunks keep
                a parent_id so the parent body can be fetched in one lookup.

                Recursive chunking and semantic chunking are also available, but parent-child is the
                default strategy.
                """);
        docs.put("mmr", """
                MMR improves retrieval diversity. It balances relevance and diversity with the lambda
                parameter, re-ranking candidate chunks and penalizing chunks that are too similar to
                already selected ones.

                A lambda of one disables MMR and keeps pure relevance ordering.
                """);
        docs.put("locks", """
                IndexActivityGuard serializes indexing inside one JVM. A lease is acquired with tryAcquire
                and released by the owning thread; nested writes on the lease-owning thread are re-entrant.

                Directory scans and rebuild tasks compete for the same guard, so only one write activity
                runs at a time in a single instance.
                """);
        return docs;
    }

    private static Map<String, String> queries() {
        Map<String, String> queries = new LinkedHashMap<>();
        queries.put("Which vector database stores embeddings and supports cosine similarity?", "vector-db");
        queries.put("How does parent child chunking expand child chunks?", "chunking");
        queries.put("How does MMR balance relevance and diversity with lambda?", "mmr");
        queries.put("How does IndexActivityGuard serialize indexing in a single instance?", "locks");
        return queries;
    }

    private record EvalContext(RagService service, Map<String, String> docIds,
            Map<String, String> queryToTopic) {
    }
}
