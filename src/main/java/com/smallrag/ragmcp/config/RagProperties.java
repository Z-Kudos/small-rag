package com.smallrag.ragmcp.config;

import com.smallrag.ragmcp.rag.chunking.ChunkingStrategy;
import jakarta.annotation.PostConstruct;
import lombok.Data;
import lombok.ToString;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * RAG 检索与切分配置，对应 {@code rag.*}。
 *
 * <p>这些值直接影响召回质量与 prompt 体积：相似度阈值过低会把噪声拼进上下文，
 * 上下文预算过高会稀释关键片段并浪费 token。
 *
 * @author zjk
 */
@Data
@ConfigurationProperties(prefix = "rag")
public class RagProperties {

    /**
     * 绑定后校验向量库后端类型：非法值会让两个后端配置类同时不生效，
     * 依赖 Bean 以缺失 Bean 的无关错误失败；在此快速失败并指出 env 与合法值。
     * 必须在绑定后立即运行（@PostConstruct），依赖构造之前才能生效。
     */
    @PostConstruct
    void validateVectorStoreType() {
        String type = getVectorStore().getType();
        if (!VectorStore.isKnownType(type)) {
            throw new IllegalStateException(
                    "rag.vector-store.type 非法: '" + type + "'（env VECTOR_STORE_TYPE），合法值: qdrant | sqlite");
        }
    }

    /**
     * 未指定 topK 时使用的默认值。
     */
    private int defaultTopK = 4;

    /**
     * 单次检索允许的最大 topK，防止客户端传入过大值。
     */
    private int maxTopK = 20;

    /**
     * 相似度阈值（0~1，Qdrant Cosine）。低于该值的片段直接丢弃。
     */
    private double minScore = 0.35d;

    /**
     * MMR（最大边际相关）多样性权重 λ（0 < λ < 1 时启用）：候选按
     * {@code λ·score − (1−λ)·与已选结果的最大相似度} 迭代选取，在相关性与
     * 多样性之间折中。1 = 纯相关排序（关闭 MMR）。默认 0.7。
     * 超出 [0, 1] 的值会被钳制到区间内。
     */
    private double mmrLambda = 0.7d;

    /**
     * 固定长度/递归切分的目标块大小，同时作为语义切分的默认上限。
     */
    private int chunkSize = 800;

    /**
     * 相邻分块的重叠长度（全宽字符当量）。负值视为 0；不小于 chunkSize 时
     * 回落到 chunkSize / 10（切分器统一钳制，不报错）。
     */
    private int chunkOverlap = 100;

    /**
     * 拼入 prompt 的上下文总预算，单位为全宽字符当量（CJK=1、拉丁≈0.25，
     * 见 {@code TextWeights}），超出后按相似度从高到低截断。
     */
    private int maxContextChars = 12000;

    /**
     * 单条上下文片段的硬截断长度，单位同为全宽字符当量（CJK=1、拉丁≈0.25）。
     */
    private int maxChunkChars = 1200;

    /**
     * 知识库为空或没有命中时的固定答复（短路，不再调用模型）。
     */
    private String emptyContextAnswer =
            "未检索到相关内容。请先通过 rag_ingest 向知识库写入文本，或换一个查询词重试。";

    /**
     * 原始文档归档目录。自动重切依赖该目录中的原文；
     * 目录不可写时降级为“只入库、不自动重切”。
     */
    private String archiveDir = "./data/documents";

    /**
     * 向量库后端配置（rag.vector-store.*）：默认 Qdrant；
     * 切换为 sqlite 时使用内嵌单文件引擎。
     */
    private VectorStore vectorStore = new VectorStore();

    /**
     * 切分策略及其参数。
     */
    private Chunking chunking = new Chunking();

    /**
     * Embedding HTTP 调用超时。
     */
    private Embedding embedding = new Embedding();

    /**
     * 异步重建任务的看门狗参数。
     */
    private Reindex reindex = new Reindex();

    /**
     * 检索路径的熔断器参数（Embedding 与 Qdrant 查询共用）。
     */
    private QueryBreaker queryBreaker = new QueryBreaker();

    /**
     * 多目录 Markdown 源文件的自动导入。
     */
    private Sources sources = new Sources();

    /**
     * 向量数据有效期（TTL）与到期清理。默认关闭，需显式开启。
     */
    private Retention retention = new Retention();

    /**
     * 可选 Chat 对话模型（rag.chat.*）。默认关闭；开启后独立于 Embedding 端点，无回退。
     */
    private Chat chat = new Chat();

    /**
     * 切分配置。
     */
    @Data
    public static class Chunking {

        /**
         * 切分策略：FIXED、RECURSIVE、SEMANTIC、PARENT_CHILD。默认 Parent-Child。
         */
        private ChunkingStrategy strategy = ChunkingStrategy.PARENT_CHILD;

        /**
         * 启动时检测切分配置签名，发现变化后自动重切已归档文档。
         */
        private boolean autoRechunk = true;

        private Recursive recursive = new Recursive();

        private Semantic semantic = new Semantic();

        private ParentChild parentChild = new ParentChild();

        private Markdown markdown = new Markdown();
    }

    /**
     * 递归字符切分参数。
     */
    @Data
    public static class Recursive {

        /**
         * 默认分隔符的单一来源（F-7-1）：字段初值引用本常量，切分层
         * （{@code ChunkingSettings.effectiveSeparators} / 超长块回落）空配置回落也引用它，
         * 不再存在第二份“默认值”列表。
         */
        public static final List<String> DEFAULT_SEPARATORS = List.of(
                "\n\n", "\n", "。", "！", "？", "；", "…",
                ". ", "! ", "? ", "; ", "，", ", ", " ");

        /**
         * 分隔符优先级，从粗到细。按字面量匹配，不是正则表达式。
         */
        private List<String> separators = DEFAULT_SEPARATORS;
    }

    /**
     * 语义切分参数。
     */
    @Data
    public static class Semantic {

        /**
         * 文本块向量与当前块质心的合并阈值：余弦相似度低于该值时断开。
         */
        private double similarityThreshold = 0.75d;

        /**
         * 断点分位数（0~1）。大于 0 时忽略绝对阈值：取节内相邻文本块相似度的
         * 该分位数作为断点阈值（如 0.2 表示在相似度最低的 20% 边界处断开），
         * 对语言与模型的分布差异更鲁棒。默认 0，使用绝对阈值。
         */
        private double breakpointPercentile = 0d;

        /**
         * 目标最小块大小：未达到该长度时，即使相似度偏低也继续合并，避免碎块。
         */
        private int minChunkChars = 200;

        /**
         * 单块最大字符数，<= 0 时回落到 {@code rag.chunk-size}。
         */
        private int maxChunkChars = 0;

        /**
         * 单次 Embedding 请求的句子数。
         */
        private int batchSize = 64;
    }

    /**
     * Parent-Child 切分参数。
     */
    @Data
    public static class ParentChild {

        /**
         * 父块大小，提供较完整的上下文。
         */
        private int parentSize = 2000;

        /**
         * 父块之间的重叠长度（全宽字符当量）。
         *
         * <p>默认 0：子块不会跨父块边界切分，父块重叠只会让相邻父块内容
         * 重复、边界附近子块被重复嵌入，检索时产生重复命中。
         */
        private int parentOverlap = 0;

        /**
         * 子块大小，实际写入向量库并参与检索。
         */
        private int childSize = 400;

        /**
         * 子块之间的重叠长度（全宽字符当量）。
         */
        private int childOverlap = 50;
    }

    /**
     * Markdown / Obsidian 感知切分参数。
     */
    @Data
    public static class Markdown {

        /**
         * 标题路径分隔符，例如 " > " 会生成 "指南 > 安装 > Linux"。
         */
        private String headingSeparator = " > ";
    }

    /**
     * Embedding 服务调用超时、模型名与端点（模型名和端点用于切分签名）。
     * 服务假死时避免重建线程被永久占用。
     */
    @Data
    public static class Embedding {

        /**
         * Embedding 模型名。仅用于切分签名：semantic 切分的结果随模型变化，签名据此触发重切。
         */
        private String model = "text-embedding-3-small";

        /**
         * Embedding 端点（OpenAI 兼容，通常以 {@code /v1} 结尾），与
         * {@code spring.ai.openai.base-url} 同源。仅用于切分签名：semantic 切分的结果
         * 随模型服务变化，换端点同样触发重切。
         */
        private String baseUrl = "https://api.openai.com/v1";

        /**
         * 建立连接超时（毫秒）。
         */
        private long connectTimeoutMs = 10_000;

        /**
         * 读取/写入超时（毫秒，最小生效 1000ms）；单次请求总超时 = read + connect。
         * 本地 llama-server 处理大批量时可能较慢。
         */
        private long readTimeoutMs = 120_000;
    }

    /**
     * 异步重建任务的看门狗参数：停滞检测只告警，硬超时才中断工作线程。
     */
    @Data
    public static class Reindex {

        /**
         * 超过该秒数没有进度事件视为停滞；{@code <= 0} 关闭停滞检测。
         */
        private long stallTimeoutSeconds = 1_800;

        /**
         * 停滞超过该秒数后中断工作线程；{@code <= 0} 关闭硬超时。
         */
        private long hardTimeoutSeconds = 3_600;

        /**
         * 看门狗检查间隔（秒），实际值至少 1 秒。
         */
        private long checkIntervalSeconds = 30;

        /**
         * 硬超时中断后等待工作线程退出的秒数。
         */
        private long joinTimeoutSeconds = 10;

        /**
         * 硬超时撤销写权限后，等待在途写入结束的宽限期（秒）；到期仍未退出则强制释放任务锁。
         *
         * <p>实际值不小于 Qdrant 常规 RPC deadline 的 2 倍：撤销后旧任务无法再发起新写入，
         * 只需覆盖撤销瞬间已经在途的请求。
         */
        private long recoveryGraceSeconds = 120;

        /**
         * 启动时是否自动续接重启前未完成的重建任务。
         *
         * <p>关闭后任务会停在 {@code interrupted} 并继续持有任务锁，
         * 可通过 {@code rag_task_resume} 手动续接或 {@code rag_task_cancel} 放弃。
         */
        private boolean resumeOnStartup = true;

        /**
         * 实际检查间隔，至少 1 秒。
         *
         * @return 检查间隔秒数
         */
        public long effectiveCheckIntervalSeconds() {
            return Math.max(1, checkIntervalSeconds);
        }

        /**
         * 实际宽限期：不小于 Qdrant deadline 的 2 倍。
         *
         * @param qdrantTimeoutMs Qdrant 常规 RPC deadline（毫秒）
         * @return 宽限期秒数
         */
        public long effectiveRecoveryGraceSeconds(long qdrantTimeoutMs) {
            // 2 倍 deadline 向上取整到秒；先防溢出，避免极大配置退化为 1s
            long doubled = qdrantTimeoutMs <= 0 ? 0
                    : qdrantTimeoutMs > Long.MAX_VALUE / 2 ? Long.MAX_VALUE : qdrantTimeoutMs * 2;
            long floor = Math.max(1, Math.ceilDiv(doubled, 1000));
            return Math.max(recoveryGraceSeconds, floor);
        }
    }

    /**
     * 熔断配置（检索 {@code rag.query-breaker.*} 与对话 {@code rag.chat.breaker.*} 共用同一参数模型）。
     *
     * <p>检索熔断只保护 {@code rag_search} / {@code rag_query}：Embedding 或 Qdrant 连续失败时
     * 快速失败，避免请求线程被慢调用占满；入库与重建不受影响，仍按原重试/续接策略处理。
     */
    @Data
    public static class QueryBreaker {

        /**
         * 是否启用熔断；关闭后检索直接调用底层并在异常时由调用方处理。
         */
        private boolean enabled = true;

        /**
         * 滑动窗口大小（按调用次数）。
         */
        private int slidingWindowSize = 20;

        /**
         * 计算失败率前至少需要完成的调用次数。
         */
        private int minimumNumberOfCalls = 10;

        /**
         * 失败率阈值（百分比），达到即打开熔断。
         */
        private float failureRateThreshold = 50f;

        /**
         * 熔断打开后等待多久进入半开状态。
         */
        private Duration waitDurationInOpenState = Duration.ofSeconds(30);

        /**
         * 半开状态下允许的探测调用数。
         */
        private int permittedNumberOfCallsInHalfOpenState = 3;

        /**
         * 慢调用判定阈值；超过即按慢调用计入失败率。
         */
        private Duration slowCallDurationThreshold = Duration.ofSeconds(10);

        /**
         * 慢调用率阈值（百分比）；默认 100 表示窗口内全部为慢调用才打开。
         */
        private float slowCallRateThreshold = 100f;

        /**
         * 实际滑动窗口下限，至少 2 次调用。
         *
         * @return 滑动窗口大小
         */
        public int effectiveSlidingWindowSize() {
            return Math.max(2, slidingWindowSize);
        }

        /**
         * 实际最小调用数，不能超过滑动窗口。
         *
         * @return 最小调用数
         */
        public int effectiveMinimumNumberOfCalls() {
            return Math.max(1, Math.min(minimumNumberOfCalls, effectiveSlidingWindowSize()));
        }

        /**
         * 实际半开探测调用数，至少 1。
         *
         * @return 半开允许调用数
         */
        public int effectivePermittedCalls() {
            return Math.max(1, permittedNumberOfCallsInHalfOpenState);
        }

        /**
         * 实际失败率阈值：Resilience4j 只接受 1..100。
         *
         * @return 钳制后的失败率阈值（百分比）
         */
        public float effectiveFailureRateThreshold() {
            return clampPercent(failureRateThreshold, 50f);
        }

        /**
         * 实际慢调用率阈值：Resilience4j 只接受 1..100。
         *
         * @return 钳制后的慢调用率阈值（百分比）
         */
        public float effectiveSlowCallRateThreshold() {
            return clampPercent(slowCallRateThreshold, 100f);
        }

        /**
         * 实际熔断打开等待时长：null / 非正数回退默认 30 秒。
         *
         * @return 合法的等待时长
         */
        public Duration effectiveWaitDurationInOpenState() {
            return waitDurationInOpenState == null || waitDurationInOpenState.isNegative()
                    || waitDurationInOpenState.isZero()
                            ? Duration.ofSeconds(30) : waitDurationInOpenState;
        }

        /**
         * 实际慢调用判定阈值：null / 非正数回退默认 10 秒。
         *
         * @return 合法的慢调用阈值
         */
        public Duration effectiveSlowCallDurationThreshold() {
            return slowCallDurationThreshold == null || slowCallDurationThreshold.isNegative()
                    || slowCallDurationThreshold.isZero()
                            ? Duration.ofSeconds(10) : slowCallDurationThreshold;
        }

        private static float clampPercent(float value, float fallback) {
            // NaN 与任何数比较都为 false，Math.min/max 会原样返回 NaN；
            // 属性绑定可以把 "NaN" 解析成 float，必须显式回退到字段默认值
            if (Float.isNaN(value)) {
                return fallback;
            }
            return Math.max(1f, Math.min(100f, value));
        }
    }

    /**
     * 多目录 Markdown 源文件导入配置。
     *
     * <p>以文件内容（SHA-256）+ 大小 + mtime 做增量判断；启动、定时或 MCP 手动触发扫描。
     * 导入后的文档与 {@code rag_ingest} 写入的文档等价，只是 id 由“根目录 + 相对路径”
     * 确定性生成，因此同一文件重复扫描不会产生重复文档。
     */
    @Data
    public static class Sources {

        /**
         * 是否启用目录导入；关闭时定时任务与手动同步都拒绝执行。
         */
        private boolean enabled = false;

        /**
         * 逗号分隔的目录列表，支持 {@code label=/absolute/path} 形式；相对路径按进程工作目录解析。
         *
         * <p>label 是文档 id 的稳定命名空间：目录移动时保持 label 不变即可续用原文档 id。
         * 不写 label 时默认取目录名；label 重复会拒绝扫描。
         *
         * <p>第一个 {@code =} 之前不含路径分隔符时按 {@code label=path} 解析，因此相对路径
         * 本身含 {@code =} 时必须写成 {@code ./a=b} 或绝对路径，否则会被误判为 label。
         */
        private String directories = "";

        /**
         * 逗号分隔的扩展名，缺省 {@code .md,.markdown}；大小写不敏感。
         */
        private String extensions = ".md,.markdown";

        /**
         * 逗号分隔的 glob 排除规则（相对源目录），例如 {@code node_modules/**}。
         */
        private String exclude = "**/node_modules/**,**/target/**,**/build/**";

        /**
         * 是否跳过以 {@code .} 开头的目录/文件（如 {@code .git}、{@code .obsidian}）。
         */
        private boolean skipHidden = true;

        /**
         * 是否跟随符号链接；默认关闭，避免把源目录外的内容导入或形成环。
         */
        private boolean followSymlinks = false;

        /**
         * 应用就绪后是否立即扫描一次。
         */
        private boolean scanOnStartup = true;

        /**
         * 定时扫描间隔（秒）；{@code <= 0} 关闭定时扫描。
         */
        private long scanIntervalSeconds = 300;

        /**
         * 是否启用文件系统 watcher；关闭后只依赖启动/定时/手动扫描。
         */
        private boolean watchEnabled = true;

        /**
         * watcher 防抖时间（秒）：同一批写入/重命名事件合并为一次扫描。
         */
        private long watchDebounceSeconds = 5;

        /**
         * 单文件大小上限（字节）；超过则跳过并告警，{@code <= 0} 不限制。
         */
        private long maxFileBytes = 2L * 1024 * 1024;

        /**
         * 每轮最多处理多少篇“有变化”的文档；{@code <= 0} 不限制。
         *
         * <p>用于大批量首次导入时限流，剩余文件留到下一轮。未变化的文件不占额度。
         */
        private int maxFilesPerScan = 0;

        /**
         * 源文件被删除后是否同时删除对应文档的向量与归档。
         *
         * <p>默认关闭：删除源文件不会自动清理知识库，避免误删。只对当前仍配置且
         * 成功扫描的根目录生效。
         */
        private boolean deleteMissing = false;

        /**
         * 根目录从配置中移除后，是否删除该根目录下已导入的文档。
         *
         * <p>默认关闭，避免临时调整配置误删知识库；开启后按根 label 判断。
         */
        private boolean deleteOrphanRoots = false;

        /**
         * 导入状态文件路径；留空表示 {@code <archive-dir>/.sources/state.json}。
         */
        private String stateFile = "";

        /**
         * 附加到所有导入文档的业务元数据；会与 source_* 内部字段合并。
         */
        private Map<String, String> metadata = new LinkedHashMap<>();

        /**
         * @return 解析后的目录列表
         */
        public List<String> directoryList() {
            return splitCsv(directories);
        }

        /**
         * @return 规范化后的扩展名列表（小写、带前导点）
         */
        public List<String> extensionList() {
            List<String> parsed = splitCsv(extensions).stream()
                    .map(value -> value.toLowerCase(Locale.ROOT))
                    .map(value -> value.startsWith(".") ? value : "." + value)
                    .distinct()
                    .toList();
            return parsed.isEmpty() ? List.of(".md", ".markdown") : parsed;
        }

        /**
         * @return 解析后的排除 glob 列表
         */
        public List<String> excludeList() {
            return splitCsv(exclude);
        }

        private static List<String> splitCsv(String value) {
            if (value == null || value.isBlank()) {
                return List.of();
            }
            return Arrays.stream(value.split(","))
                    .map(String::trim)
                    .filter(item -> !item.isEmpty())
                    .distinct()
                    .toList();
        }
    }

    /**
     * 向量数据有效期配置（rag.retention.*）。
     *
     * <p>到期判定以归档 {@code updatedAt} 为准（与向量 {@code ingested_at} 同步刷新）；
     * 清理会删除向量片段与（可选）原文归档，并保持单实例互斥，避免与重建 / 目录导入并发。
     */
    @Data
    public static class Retention {

        /**
         * 是否启用定时清理；关闭后只保留 MCP 手动清理入口。
         */
        private boolean enabled = false;

        /**
         * 数据有效期（秒）；过期阈值 = now - ttlSeconds。默认 90 天；{@code <= 0} 表示永不过期。
         */
        private long ttlSeconds = 90L * 24 * 60 * 60;

        /**
         * 定时清理间隔（秒）；{@code <= 0} 时只做启动后的一次清理。
         */
        private long scanIntervalSeconds = 24L * 60 * 60;

        /**
         * 应用就绪后延迟多少秒执行首次清理，避免与启动重切 / 目录导入争抢资源。
         */
        private long startupDelaySeconds = 120;

        /**
         * 单次最多清理多少篇归档文档；{@code <= 0} 不限制。
         */
        private int maxDocumentsPerRun = 200;

        /**
         * 清理向量时是否同时删除原文归档；关闭时只删向量，保留归档便于恢复。
         */
        private boolean deleteArchive = true;
    }

    /**
     * 可选 Chat 对话模型配置（rag.chat.*）。
     *
     * <p>与 Embedding 完全独立、无回退：启用时 base-url / api-key / model 三项必须显式提供，
     * 缺失则在启动时快速失败；密钥只应通过环境变量注入，不写入配置文件。
     */
    @Data
    public static class Chat {

        /**
         * 是否启用 rag_chat 工具与 ChatModel；默认关闭。
         */
        private boolean enabled = false;

        /**
         * OpenAI 兼容 Chat 端点（通常以 /v1 结尾）。
         */
        private String baseUrl = "";

        /**
         * Chat 端点密钥；仅经环境变量注入，不写明文。toString 不输出。
         */
        @ToString.Exclude
        private String apiKey = "";

        /**
         * 对话模型名。
         */
        private String model = "";

        /**
         * 采样温度。
         */
        private double temperature = 0.3d;

        /**
         * 建立连接超时（毫秒，最小生效 1000ms）。独立于 Embedding：生成式响应与向量计算的
         * 延迟特征不同，不应互相牵制。
         */
        private long connectTimeoutMs = 10_000;

        /**
         * 读取/写入超时（毫秒，最小生效 1000ms）；单次请求总超时 = read + connect。
         */
        private long readTimeoutMs = 120_000;

        /**
         * 每会话历史消息的累计字符上限（原始问答文本）：超出后成对丢弃最早的问答，
         * 避免长会话无限膨胀；单条消息在追加时先截断到 4000 字符。
         */
        private int maxHistoryChars = 20_000;

        /**
         * 对话模型调用熔断（{@code rag.chat.breaker.*}），与检索熔断共用参数模型。
         */
        private QueryBreaker breaker = new QueryBreaker();

        /**
         * 校验启用时的必填项：任一项空白即失败，并列出缺失的 env 名。
         *
         * <p>不做任何回退（不复用 Embedding 的端点或密钥），避免把向量模型误当对话模型。
         * base-url 还必须以 {@code /v1} 路径段结尾（OpenAI 兼容端点），否则运行期以难定位的 404 失败。
         */
        public void validate() {
            if (!enabled) {
                return;
            }
            List<String> missing = new ArrayList<>();
            if (baseUrl == null || baseUrl.isBlank()) {
                missing.add("CHAT_BASE_URL");
            }
            if (apiKey == null || apiKey.isBlank()) {
                missing.add("CHAT_API_KEY");
            }
            if (model == null || model.isBlank()) {
                missing.add("CHAT_MODEL");
            }
            if (!missing.isEmpty()) {
                throw new IllegalStateException("rag.chat.enabled=true 但缺少必填配置（无回退）: "
                        + String.join(", ", missing) + "；请显式设置对应环境变量");
            }
            String problem = OpenAiEndpoint.problem(baseUrl);
            if (problem != null) {
                throw new IllegalStateException(
                        "Chat base-url（CHAT_BASE_URL）无效: " + problem + "，当前值: "
                                + OpenAiEndpoint.redacted(baseUrl));
            }
        }
    }

    /**
     * 向量库后端（rag.vector-store.*）。
     */
    @Data
    public static class VectorStore {

        /**
         * 后端类型：{@code qdrant}（默认）或 {@code sqlite}。
         */
        private String type = "qdrant";

        /** SQLite 后端。 */
        private Sqlite sqlite = new Sqlite();

        /**
         * 向量库后端类型白名单（唯一来源）：BFPP 一致性校验与绑定校验共用，
         * 新增后端时只改这里。
         *
         * @param type 后端类型，可为 null
         * @return 是否为已知后端（大小写不敏感）
         */
        static boolean isKnownType(String type) {
            return "qdrant".equalsIgnoreCase(type) || "sqlite".equalsIgnoreCase(type);
        }

        /**
         * @return 是否为 SQLite 后端
         */
        public boolean isSqlite() {
            return "sqlite".equalsIgnoreCase(type);
        }
    }

    /**
     * SQLite 后端（rag.vector-store.sqlite.*）。
     */
    @Data
    public static class Sqlite {

        /**
         * SQLite 数据库文件路径；容器内建议 {@code /data/smallrag.sqlite}。
         */
        private String path = "/data/smallrag.sqlite";

        /**
         * Embedding 维度；必须与写入时的向量一致（fail-fast 校验）。
         */
        private int dimension = 1536;
    }
}