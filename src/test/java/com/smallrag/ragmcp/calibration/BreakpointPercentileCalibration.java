package com.smallrag.ragmcp.calibration;

import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.chunking.ChunkingService;
import com.smallrag.ragmcp.rag.chunking.MarkdownChunker;
import com.smallrag.ragmcp.rag.chunking.TextChunk;
import com.smallrag.ragmcp.rag.chunking.TextWeights;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 分位数断点真实语料校准（仅手动运行，不进入常规测试生命周期）：
 *
 * <pre>
 * JAVA_HOME=/opt/jdk/jdk25 mvn test -Dtest=BreakpointPercentileCalibration -Dcalibrate=true
 * </pre>
 *
 * <p>前置：本机已运行 OpenAI 兼容 Embedding 服务（如容器内 llama-server 或 Ollama），
 * 可用 {@code EMBEDDING_BASE_URL} / {@code EMBEDDING_MODEL} / {@code EMBEDDING_API_KEY} 覆盖默认值。
 * 语料取仓库内的 Markdown 文档与 LICENSE 文本；对每个 breakpoint-percentile 输出块数与
 * 块大小分布，用于选定推荐默认值。
 *
 * @author zjk
 */
class BreakpointPercentileCalibration {

    /** OpenAI 兼容 Embedding 服务地址、模型名与密钥，均可用环境变量覆盖。 */
    private static final String BASE_URL =
            System.getenv().getOrDefault("EMBEDDING_BASE_URL", "http://127.0.0.1:11434/v1");
    private static final String MODEL = System.getenv().getOrDefault("EMBEDDING_MODEL", "qwen3-embedding-0.6b");
    private static final String API_KEY = System.getenv().getOrDefault("EMBEDDING_API_KEY", "local");

    /** 语料相对仓库根解析：从子目录或 IDE 运行时也能给出可操作的绝对路径错误。 */
    private static final Path REPOSITORY_ROOT = Path.of("").toAbsolutePath();

    private static final List<String> CORPUS_FILES = List.of(
            "README.md",
            "AGENTS.md",
            "DEV-MEMORY.md",
            "LICENSE");

    private static final double[] PERCENTILES = {0d, 0.1d, 0.15d, 0.2d, 0.25d, 0.3d, 0.4d, 0.5d};

    private static String readCorpus(String name) {
        Path path = REPOSITORY_ROOT.resolve(name);
        if (!Files.isRegularFile(path)) {
            throw new IllegalStateException(
                    "语料文件不存在: " + path + "（校准需要在仓库根目录运行）");
        }
        try {
            return name + "\n" + Files.readString(path, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("读取语料失败: " + path, e);
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "calibrate", matches = "true")
    void calibrateBreakpointPercentileOnRealCorpus() throws Exception {
        EmbeddingModel model = localOpenAiEmbeddingModel();
        List<String> documents = CORPUS_FILES.stream()
                .map(BreakpointPercentileCalibration::readCorpus)
                .toList();
        long totalWeight = (long) documents.stream().mapToDouble(TextWeights::weight).sum();
        System.out.printf(Locale.ROOT, "语料: %d 篇, 总量 %d 全宽字符当量%n", documents.size(), totalWeight);
        System.out.printf(Locale.ROOT, "%-14s %8s %10s %10s %10s %10s %12s%n",
                "percentile", "chunks", "mean", "median", "p90", "max", "oversized");

        // 只读取 RagProperties 的 Java 字段默认值（F-11-5）：生产运行时由
        // application.yml 绑定（SEMANTIC_* 环境变量可覆盖 similarity-threshold /
        // min-chunk-chars / batch-size），只改 yml 不改 Java 默认值时本校准会与
        // 生产配置漂移——校准前须人工核对两者一致，不能声称“默认变化不会过期”。
        RagProperties defaults = new RagProperties();
        double absoluteThreshold = defaults.getChunking().getSemantic().getSimilarityThreshold();
        for (double percentile : PERCENTILES) {
            List<Double> weights = new ArrayList<>();
            int oversized = 0;
            for (String document : documents) {
                List<TextChunk> chunks = MarkdownChunker.chunkSemantic(
                        document,
                        Map.of(),
                        model,
                        // 与生产同一口径：max<=0 回落 chunk-size，min 夹在 [0,max]
                        new MarkdownChunker.SemanticOptions(
                                ChunkingService.effectiveSemanticMaxChars(defaults),
                                ChunkingService.effectiveSemanticMinChars(defaults),
                                ChunkingService.effectiveHeadingSeparator(defaults),
                                defaults.getChunking().getSemantic().getSimilarityThreshold(),
                                percentile,
                                defaults.getChunking().getSemantic().getBatchSize()));
                for (TextChunk chunk : chunks) {
                    // 保留小数权重：先 round 再统计会引入最多 0.5 的系统性误差
                    weights.add(TextWeights.weight(chunk.text()));
                    if (chunk.metadata().containsKey("oversized_block")) {
                        oversized++;
                    }
                }
            }
            weights.sort(Comparator.naturalOrder());
            // 守卫断言：每档阈值都应切出非空块集（防止空语料/全跳过静默通过）
            assertThat(weights).as("percentile=%s 的块集不应为空", percentile).isNotEmpty();
            assertThat(weights).as("percentile=%s 应至少切出 10 块", percentile).hasSizeGreaterThanOrEqualTo(10);
            double mean = weights.stream().mapToDouble(Double::doubleValue).average().orElseThrow();
            // 偶数样本取中间两数的平均，避免“上中位数”被误读
            double median = median(weights);
            double p90 = percentile90(weights);
            double max = weights.getLast();
            String label = percentile == 0d
                    ? String.format(Locale.ROOT, "0(绝对%.2f)", absoluteThreshold)
                    : String.format(Locale.ROOT, "%.2f", percentile);
            System.out.printf(Locale.ROOT, "%-14s %8d %10.0f %10.1f %10.1f %10.1f %12d%n",
                    label, weights.size(), mean, median, p90, max, oversized);
        }
    }

    /**
     * 中位数：偶数样本取中间两数的平均（避免“上中位数”被误读）。
     *
     * @param sorted 升序样本，必须非空
     * @return 中位数
     */
    private static double median(List<Double> sorted) {
        return sorted.size() % 2 == 0
                ? (sorted.get(sorted.size() / 2 - 1) + sorted.get(sorted.size() / 2)) / 2.0
                : sorted.get(sorted.size() / 2);
    }

    /**
     * 最近秩法第 90 百分位：第 {@code ceil(0.9n)} 个（1 基），即索引 {@code ceil(0.9n)-1}。
     *
     * <p>例：n=10 → 第 9 个；n=20 → 第 18 个。与常见“线性插值”口径不同，
     * 这里报告的是实际存在的块大小，便于直接对照 max/oversized。
     *
     * @param sorted 升序样本，必须非空
     * @return 第 90 百分位块大小
     */
    private static double percentile90(List<Double> sorted) {
        int rank = (int) Math.ceil(0.9 * sorted.size());
        return sorted.get(Math.max(0, Math.min(sorted.size() - 1, rank - 1)));
    }

    /**
     * 最小 EmbeddingModel 适配器：直接调用 OpenAI 兼容的 /v1/embeddings
     * （llama.cpp llama-server / Ollama / 云端服务均可）。
     *
     * <p>这是只手动运行一次的校准工具，刻意不装配生产侧 Spring 上下文（不需要
     * RagProperties / 向量库），因此手写最小 HTTP 客户端；响应会校验数量与 index 连续性，
     * 避免向量错位后得出错误的分位数结论。
     */
    private static EmbeddingModel localOpenAiEmbeddingModel() {
        ObjectMapper mapper = new ObjectMapper();
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        return new EmbeddingModel() {

            @Override
            public EmbeddingResponse call(EmbeddingRequest request) {
                return embedBatch(request.getInstructions());
            }

            @Override
            public List<float[]> embed(List<String> texts) {
                return embedBatch(texts).getResults().stream()
                        .map(Embedding::getOutput)
                        .toList();
            }

            @Override
            public float[] embed(org.springframework.ai.document.Document document) {
                return embedBatch(List.of(document.getText())).getResults().get(0).getOutput();
            }

            private EmbeddingResponse embedBatch(List<String> texts) {
                try {
                    Map<String, Object> payload = new HashMap<>();
                    payload.put("model", MODEL);
                    payload.put("input", texts);
                    String body = mapper.writeValueAsString(payload);
                    HttpRequest request = HttpRequest.newBuilder()
                            // 容忍 BASE_URL 末尾斜杠，避免拼出 //embeddings
                            .uri(URI.create(BASE_URL.replaceAll("/+$", "") + "/embeddings"))
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer " + API_KEY)
                            .timeout(Duration.ofMinutes(5))
                            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                            .build();
                    HttpResponse<String> response =
                            http.send(request, HttpResponse.BodyHandlers.ofString());
                    if (response.statusCode() != 200) {
                        throw new IllegalStateException("Embedding HTTP " + response.statusCode()
                                + ": " + response.body());
                    }
                    JsonNode root = mapper.readTree(response.body());
                    JsonNode data = root.get("data");
                    if (data == null || !data.isArray()) {
                        throw new IllegalStateException("Embedding 响应缺少 data 数组: "
                                + response.body());
                    }
                    Map<Integer, float[]> byIndex = new HashMap<>();
                    for (JsonNode item : data) {
                        JsonNode index = item.get("index");
                        JsonNode vector = item.get("embedding");
                        if (index == null || vector == null || !vector.isArray()) {
                            throw new IllegalStateException("Embedding 响应条目缺少 index/embedding: "
                                    + item);
                        }
                        float[] values = new float[vector.size()];
                        for (int i = 0; i < vector.size(); i++) {
                            values[i] = vector.get(i).floatValue();
                        }
                        byIndex.put(index.asInt(), values);
                    }
                    if (byIndex.size() != texts.size()) {
                        throw new IllegalStateException("Embedding 返回数量与输入不一致: expected="
                                + texts.size() + ", actual=" + byIndex.size());
                    }
                    for (int i = 0; i < texts.size(); i++) {
                        if (!byIndex.containsKey(i)) {
                            throw new IllegalStateException("Embedding 返回 index 不连续，缺少 " + i);
                        }
                    }
                    List<Embedding> embeddings = byIndex.entrySet().stream()
                            .sorted(Map.Entry.comparingByKey())
                            .map(entry -> new Embedding(entry.getValue(), entry.getKey()))
                            .collect(Collectors.toList());
                    return new EmbeddingResponse(embeddings);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("调用 Embedding 服务被中断", e);
                } catch (java.io.IOException e) {
                    throw new IllegalStateException("调用 Embedding 服务失败", e);
                }
            }
        };
    }
}
