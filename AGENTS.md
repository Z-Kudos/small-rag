# AGENTS.md — small-rag

单模块 Spring Boot 服务 `small-rag`：通过 MCP（Streamable HTTP）暴露**纯文本 RAG** 能力；向量库可配置——默认 **Qdrant**，可切换为内置 **SQLite** 引擎（`VECTOR_STORE_TYPE`）。v0.0.4 起只支持单机单容器部署。当前开发版本：**v0.0.7**（代码修复与优化精简；v0.0.6 已于 2026-12-21 发布）。

## 版本基线（严格锁定）

| 组件 | 版本 |
|---|---|
| JDK | 25（`maven.compiler.release=25`） |
| Spring Boot | 4.2.0（实际解析 `4.2.0-RC1`） |
| Spring AI | 2.0.2（Maven Central 稳定版） |
| Resilience4j | 2.4.0 |

- **解析现状（2026-11 验证）**：Boot GA 未发布，实际使用 `4.2.0-RC1`，依赖 `https://repo.spring.io/milestone`（pom 已配置）。**禁止降级到 Boot 3.x 来"修复"解析失败**。
- 项目版本 `0.0.7`；`ChunkingSignature` 签名版本与项目版本同步，同版本内算法变更追加修订后缀（当前 `v0.0.7`）。
- **不引入 Spring Cloud**（Gateway / Config Server / Consul / CircuitBreaker 包装 / LoadBalancer 均无）。

## 依赖与构建

- `pom.xml` 是单模块 `spring-boot-starter-parent` 项目；`spring-ai-bom` 以 `import` 引入。
- Starter 清单：`spring-ai-starter-mcp-server-webmvc`、`spring-ai-starter-model-openai`（**不存在 `spring-ai-starter-model-embedding`**）、`spring-ai-starter-vector-store-qdrant`、`spring-boot-starter-web`、`spring-boot-starter-security`（Web 控制台单用户登录）、`spring-boot-starter-websocket`（流式对话）、`spring-boot-starter-actuator`（仅 `/actuator/health`）、`resilience4j-circuitbreaker`、`lombok`（optional）、`org.xerial:sqlite-jdbc` 3.50.3.0（SQLite 后端运行必需）。
- **不要**同时引入 STDIO 的 `spring-ai-starter-mcp-server` 与 webmvc starter——自动配置冲突。只用 webmvc，`protocol=STREAMABLE`。
- **不要**引入 Redis / Redisson / Consul / Gateway / Config Server；单实例互斥使用进程内锁。
- **JDK 23+ 默认不自动发现注解处理器**：必须 `<maven.compiler.proc>full</maven.compiler.proc>`，否则 Lombok "找不到符号"。
- 本机构建：`JAVA_HOME=/opt/jdk/jdk25 mvn clean package`；单测 `mvn test`；容器 E2E `mvn verify -Pcontainer-it`。前端：`cd frontend && npm ci && npm run lint && npm run format:check && npm test && npm run build`（ESLint + Prettier；产物写入 `src/main/resources/static`，已 gitignore；Dockerfile 用 Node 阶段构建）。
- **依赖源**：`pom.xml` 的 `<repositories>` 首位是 `aliyun-public`、其后是 `spring-milestones`；`<pluginRepositories>` 仅 `aliyun-public`（插件构件均在中央仓）；容器构建额外用 `docker/maven-settings.xml`（`mirrorOf=*,!spring-milestones`）。

## 容器化

- **两个镜像目标**：默认 all-in-one（应用 + Qdrant + llama.cpp，`supervisord` 为 PID 1）与 `--target lite`（只有应用，用于远程 Qdrant / Embedding 或 SQLite）；`docker/entrypoint.sh` 按 `QDRANT_ENABLED`/`LLAMA_ENABLED` 生成运行时配置副本后启动 supervisord（源文件 `docker/supervisord.conf`）。
- **四种部署形态**（同一镜像，靠进程级开关切换）：① `qdrant` + `QDRANT_ENABLED=false` + `LLAMA_ENABLED=false`（远程 Qdrant + 远程 Embedding，最轻）；② `qdrant` + `QDRANT_ENABLED=true` + `LLAMA_ENABLED=true`（本地全量，默认）；③ `sqlite` + `QDRANT_ENABLED=false` + `LLAMA_ENABLED=false`；④ `sqlite` + `QDRANT_ENABLED=false` + `LLAMA_ENABLED=true`。`VECTOR_STORE_TYPE=sqlite|qdrant`（默认 `qdrant`）；`QDRANT_ENABLED=true|false`；`LLAMA_ENABLED=true|false`。
- 只对外暴露 **18080**；Qdrant（6333/6334）与 Embedding 服务（11434）绑定 `127.0.0.1`。
- 多阶段构建：`maven:3.9-eclipse-temurin-25` 构建 → 以 `qdrant/qdrant` 为基底从源码编译 llama-server（`LLAMA_CPP_TAG`，默认 `v0.9.0`）→ 拷入 Temurin JRE；基础镜像可用 `MAVEN_IMAGE` / `QDRANT_IMAGE` / `JRE_IMAGE` 替换。Qdrant 基底默认按 digest 钉版（`docker.io/qdrant/qdrant@sha256:688a…3649`，升级时更新 digest）；`.env` 的镜像站覆盖不钉。
- 默认向量模型 Qwen3-Embedding-0.6B Q8_0（1024 维），`start-llama.sh` 首次启动从 ModelScope 下载 GGUF（断点续传），以 `--embeddings --pooling last` 启动（**必须 last pooling**）。
- 启动脚本：`docker/start-qdrant.sh`、`start-llama.sh`、`start-app.sh`；数据统一 `/data`。
- 目录导入的源目录用只读 bind mount 挂到 `/data/sources/...`；`SMALL_RAG_SOURCE_DIRS` 必须是容器内路径；源目录必须对 UID `10001` 可读。
- **不再提供** `SMALL_RAG_RUNTIME=app-only`、`compose.distributed.yaml`、Gateway / Config Server 镜像。
- `.env` 已入库（仅模板值），**真实密钥不要写入 `.env`**。

## 架构分层

- `mcp`：按域拆分的四类工具共 19 个——`RagRetrievalTools`（`rag_search`/`rag_query`/`rag_chunks`/`rag_get_chunk`/`rag_edit_chunk`/`rag_delete_chunk`）、`RagTaskTools`（`rag_reindex`/`rag_rebuild`/`rag_task_status`/`rag_task_resume`/`rag_task_cancel`）、`RagSourceTools`（`rag_ingest`/`rag_update`/`rag_delete`/`rag_list`/`rag_sync_sources`/`rag_sync_status`）、`RagGraphTools`（`rag_graph`/`rag_graph_export`）；`TagMcpTools` 暴露 `rag_set_tags`/`rag_list_tags`（2 个）；`RetentionMcpTools` 暴露 `rag_cleanup_expired`/`rag_retention_status`（2 个）。合计 **23 个**；可选 `RagChatMcpTools` 仅在 `rag.chat.enabled=true` 时注册 `rag_chat`（**24 个**）。**不是** `@Component`，由 `McpServerConfig` 显式注册；错误日志与收敛统一走 `McpToolSupport.call`。工具方法必须写 Javadoc。
- `rag/metadata`：`DocumentTags` 把业务 `tags` / `category` 与 Markdown frontmatter 的 `frontmatter_tags` 统一为数组 / 单值；`TagService` 设置标签（写归档 + 整篇重切）与统计标签。`rag_search` / `rag_query` 的 `tags`（命中任一）/ `category` 过滤在 `RagService.searchInternal` 与 `chunk_type=child` 以 `AND` 组合；SQLite 后端 `SqliteFilters` 支持数组字段的 `IN`。
- `rag/retention`：`RetentionCleanupService` 按 `rag.retention.*`（env `RAG_RETENTION_*`，默认关闭）定时按归档 `updatedAt` 判定过期，经 `IndexActivityGuard.RETENTION` 串行化，删除向量 + 可选归档 + 导入墓碑；MCP 手动入口默认 dryRun，真删需 `confirm=true`。TTL 防饿死标记：`delete-archive=false` 时删除向量后在归档写 `_retention_vectors_deleted_at`，仅当归档 `updatedAt <= 标记` 才跳过、`deleteArchive=true` 忽略标记；标记键在 `baseMetadata` 过滤不入向量 payload。
- `rag`：`RagService` 保留公开门面与单篇写入口（分块入库、更新/删除），**不调用 Chat/生成模型**（可选对话只在 `rag/chat`）；已按接缝拆出 `ContextAssembler`（上下文拼装与预算/锚点截断）、`RagSearchService`（检索、父块展开、MMR）、`DocumentReindexer`（单篇切分/写入与写栅栏）、`RagRebuildRunner`（`reindexAll`/`rebuild`/归档重切循环）与 `ResilientCallBreaker`（统一 Resilience4j 装配）；子块 point id 为 `chunk:<docId>:<切分签名>:<index>` 确定性生成（重复 upsert 覆盖同一批 point）；单篇 `reindex` 能枚举旧 id 时先写新片段再删旧片段；`rag_rebuild` 完成后清理无子块父块与缺 `chunk_type` 的旧片段；`IndexActivityGuard` 用租约 + `ownerThread` 线程绑定串行化重建与目录导入，单篇写与服务层复合写入口（含 `cleanupOrphans`/`reindexAll`/`rebuild`）均在服务层门控（MCP 不再包裹，持锁线程嵌套写放行）；`QueryCircuitBreaker` 是 `ResilientCallBreaker` 的薄配置，只包 `rag_search`/`rag_query`；`KnowledgeBaseProbe` 空库短路。
- `rag/chat`：`ChatService` 仅在 `rag.chat.enabled=true` 时装配：先经 `RagService.search` 检索并拼装上下文，再调用独立 Chat 模型生成回答，返回 `answer`/`sessionId`/`sources`；会话历史在归档目录可用时持久化到 `<archive-dir>/.chat/sessions.json`，否则仅内存（重启即失）；`ChatCallBreaker` 熔断模型调用；不取索引活动锁（只读路径）。
- `rag/reindex`：`ReindexTaskService` 提供异步重建、进度快照与看门狗（每任务独立线程 + 单任务互斥 + 保留最近 20 个；停滞只标 `stalled`，硬超时撤销写权限、取消在途调用并中断线程，确认退出或宽限期到期后释放活动锁；`rag_task_cancel` 为文档边界协作式取消）；任务状态机/快照在 `ReindexTask`，内存表与 LRU 在 `ReindexTaskRegistry`。任务快照 + 检查点（`cleared` / 已完成文档 id）写入独立状态集合（Qdrant `<collection>_reindex_state` 或 SQLite `reindex_state` 表），不保存锁镜像；重启后未完成任务恢复为 `interrupted`，由 `resume-on-startup` 或 `rag_task_resume` 续接（跳过已完成文档、不重复清空）；`CancellationScope` 负责任务级 OkHttp 调用取消；`ChunkingReindexRunner` 启动自动重切（存在待续接任务时跳过）。
- `rag/sources`：`SourceSyncService` 扫描 `rag.sources.directories`（逗号分隔，支持 `label=/path`），扫描与 watcher 分别拆到 `SourceScanner` / `SourceWatcher`；文档 id 由稳定 label + 相对路径确定性生成；先比 `mtime + size`，再比 SHA-256；触发：启动、定时、watcher、MCP `rag_sync_sources(force)`；`max-file-bytes` / `max-files-per-scan` 限流；`delete-missing` 只删除当前仍配置且本轮成功扫描的根目录下消失文件，`delete-orphan-roots` 清理已移除 label（默认关闭）；手动 `rag_delete` 留下墓碑，`force` 不复活墓碑。**单实例直接扫描，无 leader 选举**。
- `rag/chunking`：`ChunkingService` 分发 `fixed`/`recursive`/`semantic`/`parent-child`（默认）；`ChunkingSettings` 是有效配置/默认分隔符/窗口的解析层（`ChunkingService` 与 `ChunkingSignature` 共用）；`MarkdownChunker` 是 semantic 与 parent-child 共用的内部结构引擎；`SemanticTextChunker` 做超长文本句子级回落；长度单位是全宽字符当量（`TextWeights`：CJK=1、拉丁=0.25）；`ChunkingSignature` 只含影响切分结果的配置。
- `rag/archive`：`DocumentArchive` 按 `doc_id` 归档原文，是启动重切与全文重建的唯一来源；`.archive/index.json` 摘要索引供 `rag_list`、启动重切、全文重建使用；归档不可写时降级关闭自动重切。
- `web`：Spring MVC REST + WebSocket 控制台：`/api/auth/*`（JWT 登录/刷新/当前用户/登出/永久令牌管理）、`/api/chat` 与 `/api/chat/stream`（SSE）、`/ws/chat`（WebSocket）、`/api/wiki/*`、`/api/chunks/*`（切片浏览 / 编辑 / 删除，复用 `ChunkEditService`）、`/api/config`（只读 + 连通性测试）。`SecurityConfig` 是单用户 JWT 认证（**无权限模型**）：`JwtService` 用 HMAC-SHA256 签发/校验 access / refresh / permanent 三类令牌（`typ` 声明区分），`TokenRegistry` 只登记 jti 与元数据（不存令牌原文），`JwtAuthenticationFilter` 解析 Bearer 令牌（仅 WS 握手接受 `access_token` 查询参数），无会话状态，未认证请求返回 401 JSON + `WWW-Authenticate: Bearer`；`ChatStreamCodec` 统一 JSON 与脱敏错误；`WebMvcConfig` 把 SPA 路由转发到 `index.html`。
- `rag/wiki`：`WikiService` 以归档为唯一数据源（分页目录、页面详情、元数据过滤）。
- `frontend/`：Vue 3 + Vite + vue-router（无 UI 组件库、无 Pinia）；Markdown 用 `marked` 渲染 + `DOMPurify` 清洗，不自行实现渲染引擎；构建产物由后端同源提供。
- `config`：`QdrantConfig`（qdrant 后端）、`QdrantCollectionManager`（集合 ensure、维度校验、payload 索引、失败后台每 30s 重试）、`SqliteVectorStoreConfig`（sqlite 后端）、`CommonRagConfig`、`McpServerConfig`、`EmbeddingConfig`（OpenAI SDK/OkHttp 超时）、`ChatConfig`（可选 Chat 模型，仅 `rag.chat.enabled=true`）、`RagProperties`、`QdrantProperties`、`OpenAiEndpoint`（`/v1` 路径段判定）。
- **默认只用向量模型**：`spring.ai.model.chat=none`，不加自动装配的 Chat 模型；可选 `rag_chat` 仅在 `CHAT_ENABLED=true` 且 `CHAT_BASE_URL` / `CHAT_API_KEY` / `CHAT_MODEL` 三项齐备时由 `ChatConfig` 显式构建独立 `ChatModel`，**绝不回退**到 Embedding 端点或密钥；开启但缺项启动 fail-fast（错误列出缺失的 env 名，不含密钥）。
- **Chat 配置**：`CHAT_ENABLED`（默认 false）、`CHAT_BASE_URL`、`CHAT_API_KEY`（仅 env 注入）、`CHAT_MODEL`、`CHAT_TEMPERATURE`（默认 0.3）；会话历史持久化到 `<archive-dir>/.chat/sessions.json`（归档不可用时仅内存、重启即失），端点独立于 Embedding。
- **Embedding 配置**：`EMBEDDING_API_KEY` / `EMBEDDING_BASE_URL` / `EMBEDDING_MODEL` 回退对应 `OPENAI_*`；`EMBEDDING_DIMENSION` 回退 `QDRANT_DIMENSION`，缺省 1536；base-url 必须含 `/v1` 路径段（启动时校验，`/v1beta`、`/v10` 不算，直接 fail-fast）；不支持 JVM 内 ONNX；HTTP 超时用 `EMBEDDING_CONNECT_TIMEOUT_MS` / `EMBEDDING_READ_TIMEOUT_MS`；切模型请走 `EMBEDDING_MODEL` 单一来源（SEMANTIC 切分签名据此判定重切）。
- **Qdrant 约束**（仅 `VECTOR_STORE_TYPE=qdrant`）：gRPC 端口 `6334`；`Document` id 必须是 UUID；`doSimilaritySearch` 先 Embedding 再查库，空库用 `KnowledgeBaseProbe` 短路；集合初始化 fail-soft，维度不一致 fail-fast；gRPC deadline 用 `rag.qdrant.request-timeout-ms`；状态集合独立，不并入主集合。切换为 `sqlite` 时：数据与任务状态落到 `SQLITE_PATH`（默认 `/data/smallrag.sqlite`，WAL 模式）；纯 Java 余弦检索，规模建议 <5 万片段，更大请用 Qdrant；**同一 sqlite 文件禁止被多个容器实例共享**。
- **MCP**：`McpSyncServerCustomizer` 是单例且已被 WebMVC 自动配置占用，不要自定义；instructions 走 `spring.ai.mcp.server.*`。
- `application.yml` 必须：`protocol=STREAMABLE`、`name=small-rag`、`version=0.0.7`，MCP 端点 `/mcp`，payload 正文字段名共用 `RagService.CONTENT_FIELD`（"content"）。

## 代码约束

- 测试：默认 `mvn test`（当前基线 1139 个测试）不依赖外部服务；容器化 E2E 用 `mvn verify -Pcontainer-it`（Testcontainers + 真实 Qdrant，需 Docker/Podman）；CI 见 `.github/workflows/ci.yml`。
- Lombok：DTO 用 `@Data`/`@Builder`/`@NoArgsConstructor`/`@AllArgsConstructor`，Service 用 `@RequiredArgsConstructor` 构造注入（禁 `@Autowired` 字段注入），日志 `@Slf4j`。
- **Spring Boot 4 已迁移 Jackson 3**：import 一律 `tools.jackson.*`，`com.fasterxml.jackson.*` 编译失败。
- 暂不开启 AOT/Native Image。

- **Web 安全**：单用户 JWT 认证（`SMALL_RAG_USERNAME` / `SMALL_RAG_PASSWORD`，密码留空时启动生成随机密码并打印日志；`SMALL_RAG_JWT_SECRET` 至少 32 字节，留空则启动随机生成；`SMALL_RAG_ACCESS_TTL_SECONDS` / `SMALL_RAG_REFRESH_TTL_SECONDS` / `SMALL_RAG_TOKEN_STORE_FILE` 控制令牌生命周期与登记表；`SMALL_RAG_JWT_PREVIOUS_SECRETS` 支持平滑轮换；`SMALL_RAG_LOGIN_MAX_FAILURES` / `SMALL_RAG_LOGIN_WINDOW_SECONDS` 控制登录限速）。`/api/**`、`/ws/**` 与 `/mcp` 都校验同一枚 Bearer 令牌；refresh 令牌只能用于 `/api/auth/refresh`；永久令牌每次请求都查登记表以支持即时撤销；无会话状态，故关闭 CSRF（唯一的 Cookie 是 refresh 令牌，SameSite=Strict 且 Path 限于 /api/auth）。API 响应绝不返回密钥或令牌原文（新建永久令牌除外，仅一次）。
- **流式对话**：`ChatService.stream` 返回冷 `Flux`，只在正常完成时写会话历史；`WebSocketSession` 非线程安全，发送必须同步；SSE 与 WebSocket 共用 `ChatStreamCodec` 的错误收敛与脱敏。
- **令牌存储边界**：access 令牌只在前端内存；refresh 令牌只在 HttpOnly + SameSite=Strict Cookie（Path=/api/auth）；永久令牌由客户端持有。不要为了“方便”把 refresh 令牌返回给 JavaScript。前端 Markdown 必须经 `renderMarkdown`（marked + DOMPurify），`v-html` 只允许在 `MarkdownView` 一处（ESLint `vue/no-v-html` 为 error），且保持 CSP `script-src 'self'`。

## Git 与文档

- **分支模型（Git Flow）**：`main`（生产）与 `develop`（集成）；`feature/*` 从 `develop` 切出并 squash 合回；`release/x.y.z` 从 `develop` 收敛，`--no-ff` 合入 `main` 打 tag，再回灌 `develop`；`hotfix/*` 从 `main` 切出。禁止直接 push `main`/`develop`。
- 提交信息用 Conventional Commits。
- **开发记忆（强制）**：每次开发同步更新 `DEV-MEMORY.md`，只保留当前有效状态。

## 文档规范（强制）

### 1. 文档分工

| 文档 | 读者 | 写什么 |
| --- | --- | --- |
| `README.md` / `README.en.md` | 使用者 | 安装、运行、配置、MCP 工具、客户端、迁移 |
| `ROADMAP.md` | 维护者 | 版本目标、里程碑、验收、非目标 |
| `docs/v<version>/` | 开发者 / 运维 | 当前开发版本的规划、设计、ADR、运维手册 |
| `DEV-MEMORY.md` | 开发者 / AI | 当前有效状态、坑、待办 |
| `AGENTS.md` | AI / 贡献者 | 硬约束、构建命令、代码规范、文档治理 |

**版本绑定**：除 `docs/templates/` 外，`docs/` 下每份文档必须位于 `docs/v<version>/`，front matter 的 `version` 与目录一致。`docs/v0.0.3/` 已冻结（分布式版本说明），`docs/v0.0.4/`、`docs/v0.0.5/`、`docs/v0.0.6/` 已冻结（已发布），当前开发文档在 `docs/v0.0.7/`。

### 2. README 双语

- `README.md` = 简体中文；`README.en.md` = English；第一行互相切换。
- 两份章节、表格、命令、版本号、默认值、端口、链接必须对等。
- 必须含：介绍、徽章、目录、版本矩阵、文档索引、快速开始、容器部署、配置、MCP 工具、客户端、切分、目录导入、测试、安全、贡献、许可证。
- 设计细节放 `docs/v0.0.7/design/`，README 只写使用说明。

### 3. 目录与模板

```text
docs/
├── templates/          # 唯一跨版本共享：模板与写作规范
└── v0.0.7/
    ├── plan.md
    ├── design/
    │   ├── architecture.md
    │   └── limitations.md
    └── adr/
        └── 0001-ci-tagging-and-retention.md
```

- 版本目录 `docs/v<MAJOR>.<MINOR>.<PATCH>/`；文件名小写 kebab-case；ADR 四位编号只增不改。
- 文档类型与模板：规划 [`docs/templates/plan.md`](docs/templates/plan.md)、设计 [`design.md`](docs/templates/design.md)、ADR [`adr.md`](docs/templates/adr.md)、运维 [`runbook.md`](docs/templates/runbook.md)。
- 写作规范只放在模板文件内；AGENTS 不重复。

### 4. 文档头

```yaml
---
title: 一句话标题
status: draft | review | approved | implementing | done | superseded
version: 0.0.7
updated: 2026-11-17
owners: [zjk]
template: docs/templates/<type>.md
related: [ROADMAP.md, DEV-MEMORY.md]
---
```

`docs/` 下文档必须含 `template`；`ROADMAP.md` / `DEV-MEMORY.md` 不需要。`updated` 必须是最后修改日期。

### 5. 生命周期

`draft → review → approved → implementing → done`；被替代标 `superseded` 并写替代链接。版本发布后该版本目录冻结，下一版本新建 `docs/vX.Y.Z+1/`。

### 6. 提交前检查

- [ ] front matter 完整，`version` 与目录一致，`updated` 是今天
- [ ] `docs/` 下文档含 `template`，内容符合模板规范
- [ ] 没有在 `docs/` 根下新建 `plans/` / `design/` / `adr/` / `runbooks/`
- [ ] 数字、端口、命令与代码一致
- [ ] 没有复制其他文档已有细节
- [ ] 相对链接可打开
- [ ] 中英文 README 对等

## 验收标准

1. `mvn clean package` 成功；`mvn test` 无外部依赖可跑。
2. 启动后 `/mcp` 可用，MCP Inspector 能列出全部 23 个工具（`CHAT_ENABLED=true` 时 24 个，含 `rag_chat`）。
3. 空知识库下 `rag_query` 返回友好提示。
4. 端到端（入库→检索）需要 Qdrant + OpenAI 兼容 Embedding；默认不需要 Chat 模型（可选 `rag_chat` 另需独立 Chat 端点）。
5. README 步骤可复现，`git log` 至少一条 Conventional Commits。
