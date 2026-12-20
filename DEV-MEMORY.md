---
title: DEV-MEMORY
status: done
version: 0.0.6
updated: 2026-12-20
owners: [zjk]
related: [AGENTS.md, ROADMAP.md, docs/v0.0.6/plan.md]
---

# DEV-MEMORY — 当前开发状态

> 只记录**当前有效**的状态；过时内容直接覆盖 / 删除，历史看 `git log`。
> 编写规范见 [`AGENTS.md`](AGENTS.md)。

## 1. 当前阶段

- 版本：`0.0.6`（**开发中**；`ChunkingSignature = v0.0.6-r10`：在 r9 之上修正 Markdown 结构解析边界（Setext 下划线缩进、多行段落+下划线、引用/列表惰性续行、单列表格、CRLF 围栏、缩进引用/列表优先级）、recursive 默认分隔符单一来源、宽度表与句首引号回挂；切分口径有变，升级触发一次全量重切）。
- 上一版：`v0.0.5`（已发布 2026-11-12，`main` tag `v0.0.5`，切片图谱与编辑管理，MCP 19 工具）；`v0.0.4`（多形态部署）；`v0.0.3`（已封存，`cloud-rag`）。
- 主题：**CI/CD 与分类打标签、向量数据有效期、内存优化**——补齐双平台流水线与镜像分类标签、文档标签过滤检索、TTL 定时/手动清理、容器与运行时内存治理；MCP 19 → 23（可选 `rag_chat` 开启后 24）。
- 规划：[`docs/v0.0.6/plan.md`](docs/v0.0.6/plan.md)；ADR：[`docs/v0.0.6/adr/0001-ci-tagging-and-retention.md`](docs/v0.0.6/adr/0001-ci-tagging-and-retention.md)。
- 状态：**v0.0.6 开发中**；2026-12-20 新增 Web 控制台（Vue 3 前端 + 单用户登录 + WS/SSE 流式对话 + Wiki + 只读配置页），`mvn test` **1132** 单测全绿；2026-12-16 完成九轮全量审计与设计优化（`develop`）；端到端验证（container-it 3/3、JVM SQLite + mock embedding/chat 双轮冒烟 26/26：禁用轮 23 工具、启用轮 24 工具，r10 首启全量重切与任务快照恢复实测）；可选 Chat（`rag_chat`）已落地（开启后 tools/list 24，mock 端点冒烟通过）；v0.0.5 已发布并冻结（`main` + tag `v0.0.5`）。
- 2026-12-16 第九轮设计优化（已完成）：188 个 Java 文件（92 主 + 96 测试）分 11 组全量精读（0 Critical / 5 Important / 114 Minor）；5 项 Important 全修、114 项 Minor 逐项处置，并完成精简/卫生批量与测试质量收口；签名升 `v0.0.6-r10` 并完成终验（T9：1101 单测、`clean package`、container-it 3/3、双轮冒烟 26/26；终验 Minor 修复波再 +4 用例，当前 1107 单测全绿），升级触发一次全量重切。详见 `docs/v0.0.6/design/design-optimization-9.md` 与 `.superpowers/sdd/plan-design-optimization-9/task-*-report.md`。
- 历轮索引：第四至八轮同样在 `docs/v0.0.6/design/design-optimization-4..8.md` 收口（签名 r5–r9 各触发一次全量重切），不再在此复述。
- 提交与推送：近期设计优化的提交仅在本地 `develop`（第九轮至本轮文档收口提交），**未 push**；基线 `c012524` 已推送 Gitee `origin/develop` 与 GitHub `github/develop`；**未打 tag / Release**（本次是 0.0.6 开发，不是发布）。
- 会话归档：本次开发会话在文档收尾后归档；后续接续从本文件、`docs/v0.0.6/plan.md` 与 ADR-0001 入手。
- 文档：`README.md`（简体中文）/ `README.en.md`（English）；设计/ADR 在 `docs/v0.0.6/`（当前开发）；`docs/v0.0.5/`、`docs/v0.0.4/`、`docs/v0.0.3/` 冻结。
- **tag v0.0.4 改写说明**：旧 tag `v0.0.4` 指向 `e5c165c`（2026-11-10 发布），2026-11-11 删除并重打至包含 WP4 的 release main；旧发布内容仍保留在主线历史中（`git log` 可查），但已 clone 仓库的 tag 指针不会自动更新。

## 2. 构建与验证

- JDK 25；`mvn clean package` 单模块产出 `target/small-rag-0.0.6.jar`。
- 单测：`mvn test`，**1132** 个测试全绿，不依赖外部服务（新增 Web 登录链路端到端、流式对话与 Wiki 服务用例）。MCP 启动时默认注册 **23** 个工具（原 19 + 标签 2 + 有效期 2），`CHAT_ENABLED=true` 时增至 **24**（+`rag_chat`），已以 tools/list 实测核对。
- 容器 E2E：`mvn verify -Pcontainer-it`，Qdrant Testcontainers **3** 个测试全绿（2026-12-16 本机 Podman 实测：`podman system service` socket + `DOCKER_HOST` + `TESTCONTAINERS_RYUK_DISABLED=true`）。
- JVM 冒烟：SQLite + 确定性本地 mock embedding/chat（无外部网络），双轮 **26/26** 通过（2026-12-16；脚本在 workspace `.superpowers/sdd/plan-design-optimization-9/smoke.py`）。
- 前端：`cd frontend && npm ci && npm run build`（Vue 3 + Vite，产物写入 `src/main/resources/static`，已 gitignore；Dockerfile 用 Node 阶段构建）。浏览器实测（Chromium CDP）：登录 → 对话（WebSocket）→ 对话（SSE）→ Wiki → 配置页全部通过，无运行期异常。
- 本机 Docker Hub 受限时可用 `-Dsmallrag.qdrant.image=docker.1ms.run/qdrant/qdrant:latest` 覆盖镜像。

## 3. 运行形态

- **唯一镜像 + 四部署形态**：应用 + Qdrant + llama-server 同镜像、supervisord 管理、只暴露 18080；默认 qdrant+llama（全量），关闭本地进程即切形态（见 [`README.md#部署形态`](README.md#部署形态)）。
- 不再支持 `SMALL_RAG_RUNTIME=app-only`、Gateway、Config Server、Consul、Redis。
- 镜像构建：Maven 构建 → Qdrant 基底编译 llama-server（`LLAMA_CPP_TAG=v0.9.0`）→ 拷入 Temurin JRE。

## 4. 架构要点

### 4.1 切分

- 策略 4 种：`fixed` / `recursive` / `semantic` / `parent-child`（默认）。`MarkdownChunker` 是 semantic 与 parent-child 共用的内部引擎。
- 长度度量 = 全宽字符当量（`TextWeights`：CJK=1、拉丁=0.25）；英文硬切回退单词边界。
- 拼接与尾块：`SemanticTextChunker` 判断补空格前先跳过左端闭引号/括号与右端开引号/括号（CJK 标点后接英文补空格，两个 CJK 之间不补），句首闭引号回挂上一句；尾块回收复用两块之间真实连接符（空格/空串/空行）并按真实权重判断 maxChars。`MarkdownChunker` 语义尾块同样用 `joinBlocks` 的真实分隔符。`RecursiveTextChunker` 的纯空白片段并入前一片段（可还原原文）。`TextChunker` 的下一窗口从本块末尾回退 overlap 计算，词边界回退不再吞掉配置的重叠。
- 子块 point id = `chunk:<docId>:<signature>:<index>` 确定性生成；同配置重复 upsert 覆盖同一批 point。
- Parent-Child：父块独立存储（`chunk_type=parent`），子块只带 `parent_id`；检索按 id 取回父块，缺失时回退子块原文。
- MMR：`rag.mmr-lambda` 默认 0.7；与已选集合的相似度取真实最大余弦（可为负），无向量候选惩罚为 0。
- 结构引擎拆分：`MarkdownChunker` 只做编排，frontmatter/块解析/分节在 `MarkdownDocumentParser`，超长围栏/表格/数学/行组拆分在 `OversizedBlockSplitter`；窗口归一化统一 `ChunkWindow.normalizeSize/normalizeOverlap`，ASCII 词字符判定统一 `TextWeights.isAsciiWordChar`，wikilink 提取复用 `LinkExtractor`。
- 解析与权重边界（历轮累计，当前算法）：缩进 `---` 不提前结束 frontmatter、ATX/Setext 标题前导空格上限、表格需表头与分隔行都含 `|`、引用/列表支持惰性续行、块 `strip()` 保留缩进代码首行与代码/数学首尾空行、代码内链接不进 `links`；semantic 合并消歧（宽字符后的开引号空格判定、真实开引号不误挂、纯空白片段保真）；overlap 进度守卫与下一块起点按 code point 前进；`TextWeights.fitChars` 契约为 substring 等价（不要求 from 对齐，孤立代理按窄字符计权），增补平面全宽区补齐（Tangut/假名扩展/女书/囲み）；摘要/片段截断统一走 `TextTruncation`（码点边界、先归一化后截断、Unicode 空白折叠）。逐轮明细见 `docs/v0.0.6/design/design-optimization-4..9.md`。

### 4.2 检索与存储

- `rag_search` 可选 `expand`；`rag_query` 返回增强上下文。
- payload 正文键 `RagService.CONTENT_FIELD="content"`。
- `Document` id 必须是 UUID，业务 id 放 metadata 的 `doc_id`；空库用 `KnowledgeBaseProbe` 短路。
- 归档：`DocumentArchive` 按 `doc_id` 存原文；`.archive/index.json` 摘要索引由 `ArchiveSummaryIndex` 负责（加载 / 重建 / 条目语义校验 / 显式 reload / 脏标记 / 批量落盘 / 指纹映射）；目录不可写时降级关闭自动重切；目录枚举失败抛错且不清空已落盘索引（`loaded` 不置位，可重试）；`verifyAllReadable` 在校验前 reload，归档禁用时直接抛错；`readDocument` 区分瞬时 IO（抛错、`loaded` 不置位，可重试）与损坏 JSON（告警后跳过）。
- SQLite 写路径：`SqliteVectorStore` 与 `SqliteDocumentPointsPort` 共享同一把进程内写锁（`SqliteVectorStoreConfig` 注入 `ReentrantLock`）；`SqliteSupport.open` 负责配置 PRAGMA（顺序 `busy_timeout` → `journal_mode=WAL`，并设 `synchronous=NORMAL`）并按数据库路径每进程只建一次 schema（内存库除外）；schema 由 `PRAGMA user_version` 版本化（当前 1），含 `heading_path` 部分表达式索引，版本号在 DDL 成功后写入；启动维度校验同时看 `backend_meta` 与库内实存向量（`DISTINCT length(embedding) LIMIT 2`，只读 BLOB 长度）：meta 与配置不一致、或实存向量与配置/彼此不一致都 fail-fast，meta 缺失时按实存向量补写。
- Qdrant 集合初始化由 `QdrantCollectionManager.ensure()` 幂等完成：创建集合、维度校验、`doc_id` / `parent_id` / `heading_path` / `chunk_type` / `tags` / `category` keyword payload 索引（已存在视为成功）；连接类失败由 daemon 每 30s 重试，维度不一致启动即 fail-fast；数值配置（dimension>0、port 1..65535、超时>0）启动校验；`close()` 只关闭自建重试调度器。分页 offset 成环抛错（不再静默截断）。
- `rag/` 核心拆分：`RagService` 保留公开门面与单篇写入口，`RagSearchService` 负责检索/父块展开/MMR，`ContextAssembler` 负责上下文拼装（预算计入编号/来源/标题/分数 header 与换行），`DocumentReindexer` 负责单篇切分/写入与写栅栏，`RagRebuildRunner` 负责重建与归档重切循环（只依赖 `DocumentReindexer`，不回指 `RagService`），两者在最低层写入口（`DocumentReindexer.reindex` / `RagRebuildRunner.reindexArchived`）自门控 `acquireServiceWrite`（嵌套时复用外层租约），`Exceptions` 统一领域异常根因消息。写门控协议统一为 `IndexActivityGuard.acquireServiceWrite/releaseServiceWrite`（`WriteGate` 已删除）。
- 删除的崩溃安全：归档启用且文档存在时，删除顺序为“预复位签名（写回 null）→ 删向量 → 删归档”；预复位失败即中止（向量与归档不变，返回 `archiveStatus=failed`、`deleted=false` 可重试），向量删除后失败/崩溃则签名已为 null，启动自愈重切；入库失败回滚时归档删除异常以 suppressed 附在原异常后，不覆盖真正原因。重建被撤销的分支同样在重抛前复位签名。
- 图查询拆分：`ChunkGraph` 保留图模型 / 常量 / 公开门面（约 392 行），`ChunkGraphBuilder` 负责全量建图与 `fromSearchHits`，`OnDemandGraphExpander` 负责按需 BFS（懒 links 索引、frontier 边），`FullGraphExpander` 仅在测试源集作全量图 oracle；`rag_graph_export` 截断为边驱动（先按边收集两端节点，再补孤立节点），节点超限时仍返回含边可用的子图。
- 归档与元数据：`ArchivedDocument` / `ArchivedDocumentSummary` 共用 `ArchiveMetadata.filter`（丢 null 键值、保留插入顺序、不可变）；删除无调用方的 `DocumentArchive.isWritable()` / `directory()`，目录不存在时 `documentFiles` 抛错而非返回空；`wikilinks` 元数据改为字符串数组（与 `links` 一致，`rag_search` 的 `hit.metadata` 原样返回，客户端必须接受数组；不参与切分签名，存量片段在下次重切前可能仍是旧字符串形态）。
- 端口契约与回执：`findPointIds(null/空白 docId)` 在 Qdrant 与 SQLite 生产端口都返回空集；旧 point id 为 numeric/非 UUID 时整体回退为按 `doc_id` 过滤删除再写；SQLite legacy 清理对齐 Qdrant `IsEmpty`（`chunk_type=''` 保留、`doc_id=''` 删除）；`rag_delete` 回执含 `documentExisted`（`deleted` 语义仍是“删除调用已完成”）。
- 值对象与批量：`ChunkSummary.metadata` 不可变防御拷贝；`ParentPoint` 向量入/出拷贝并按内容实现 equals/hashCode（`vector()` 返回防御性拷贝）；Qdrant `scroll` 统一走 `QdrantScrolls` 分页防环（重复 offset 即中止）；`MetadataValues` 统一 SQLite/Qdrant 检索数值为 Long/Double（NaN 归一）；`fetchParents` / `deletePoints` 按 500 分批，SQLite 多批删除同一事务。
- SQLite 过滤对齐 Qdrant：`IsNull` 只匹配缺失/null（空白串是普通值）；范围比较对缺失字段不命中、期望 null 不命中、数组字段任一元满足即命中；检索 SQL 显式 `ORDER BY rowid`。
- 包结构：`mcp/`、`config/`、`rag/`、`rag/archive/`、`rag/chat/`、`rag/chunking/`、`rag/reindex/`、`rag/sources/`、`rag/metadata/`、`rag/retention/`、`rag/vectorstore/`、`rag/edit/`、`rag/graph/`。

### 4.6 文档分类 / 标签（v0.0.6 增量）

- 元数据字段：`tags`（数组）、`category`（单值）；来源为业务 `tags`、`category` 与 Markdown frontmatter 的 `frontmatter_tags`（逗号字符串），在 `DocumentReindexer.baseMetadata` 经 `DocumentTags.normalize` 统一为数组。
- 检索过滤：`rag_search` / `rag_query` 新增 `tags`（命中任一）与 `category` 参数，在 `RagService.searchInternal` 与 `chunk_type=child` 用 `AND` 组合为服务端过滤；SQLite 后端扩展 `SqliteFilters` 支持数组字段的 `IN` 语义。
- MCP：`rag_set_tags(documentId,tags,category)`、`rag_list_tags()`（新增 `TagMcpTools` + `TagService`），由 `McpServerConfig` 显式注册。

### 4.7 向量数据有效期 TTL（v0.0.6 增量）

- 配置 `rag.retention.*`（env `RAG_RETENTION_*`）：`enabled`（默认 false）、`ttl-seconds`（默认 90 天）、`scan-interval-seconds`、`startup-delay-seconds`、`max-documents-per-run`、`delete-archive`。
- 判定依据：归档摘要 `updatedAt`（与向量 `ingested_at` 同步刷新）。清理按 `doc_id` 删除向量 + 可选归档 + 目录导入墓碑，通过 `IndexActivityGuard.RETENTION` 与重建 / 目录导入互斥。
- `RetentionCleanupService` 自带 daemon 定时线程（参照 `SourceSyncService` 模式），MCP `rag_cleanup_expired`（默认 dryRun，真删需 `confirm=true`）+ `rag_retention_status`。
- 防饿死标记：`delete-archive=false` 时向量删除成功后在归档写 `_retention_vectors_deleted_at`（保留 `updatedAt`）；仅当归档 `updatedAt <= 标记` 才跳过，重新入库刷新 `updatedAt` 自动失效；`deleteArchive=true` 忽略标记；标记键经 `baseMetadata` 过滤不入向量 payload。归档文件缺失时 `markMetadata` 移除陈旧摘要并落盘（TTL 不再每轮重复计数），归档整体禁用时仍是 no-op。

### 4.8 CI/CD 与内存优化（v0.0.6 增量）

- GitHub Actions：`.github/workflows/ci.yml`（版本/环境/镜像标签分类 + 单测 + Testcontainers E2E）、`publish-image.yml`（GHCR 分类打标签）、`release.yml`（tag 校验 + GitHub Release）、`auto-label.yml`（PR 路径 + Conventional Commit / Issue 关键词打标签，配置 `.github/labeler.yml`）。
- Gitee Go：`.workflow/CIPipeline.yml`、`.workflow/LabelPipeline.yml`（Gitee 路径是 `.workflow/` 而非 `.gitee/workflows/`；JDK 25 通过 `maven:3.9-eclipse-temurin-25` 容器构建，因 Gitee build@maven 最高 JDK 17）。PR/Issue 打标签另见 `scripts/gitee-webhook-labeler.py`。
- 镜像分类：develop→`*-SNAPSHOT` / `dev-<sha>`，release/*→`*-rc.<build>`，main→`<version>`，tag `vX.Y.Z`→`<version>`+`v<version>`+`latest`（GitHub/Gitee 一致；提取项目版本必须锚定 `small-rag` artifactId，`grep -m1 '<version>'` 会命中父 POM）。
- 内存优化：容器 `MEM_LIMIT=4g`；JVM 显式 `-Xmx1024m` + metaspace/direct/stack 上限（替代 `MaxRAMPercentage=75`）；llama.cpp ctx 8192→4096 + q8 KV Cache + 2 线程；Qdrant 常驻内存 60% 与各线程数上限；SQLite `cache_size=-4000` / `mmap_size=0`；`ChunkCatalog.findByPointId` 定向查询替代全库扫描；snippet 先截断再归一化。

### 4.9 可选 Chat 对话（v0.0.6 增量）

- 配置 `rag.chat.*`（env `CHAT_*`）：`enabled`（默认 false）、`base-url`、`api-key`、`model`、`temperature`（默认 0.3）；启用但缺项在 `RagProperties.Chat.validate()` fail-fast，错误只列 env 名。
- `ChatConfig` 仅在 `rag.chat.enabled=true` 时用官方 OpenAI SDK + 既有 `OpenAiHttpClientBuilderCustomizer` 构建独立 `ChatModel`；`spring.ai.model.chat` 保持 `none`。**无回退**：绝不复用 Embedding 端点或密钥。
- `ChatService`：`RagService.search` 检索 → `buildContext` 拼上下文 → SystemMessage + 会话历史 + UserMessage → `chatModel.call`；返回 `answer`/`sessionId`/`sources`；无命中直接返回空库提示，不调用模型。
- 会话：内存 `LinkedHashMap(access-order)`，每会话 10 轮（20 条消息），最多 100 会话 LRU（淘汰跳过使用中会话）；只存原始问答；`sessionId` 缺省时服务端生成并返回；同会话并发以 history 锁串行；空命中不写历史、null 响应回退提示；归档目录可用时每轮问答后把全部会话原子写入 `<archive-dir>/.chat/sessions.json`（临时文件 + 原子替换，启动时加载并套用同样上限），归档禁用 / 不可写时仅内存、**进程重启即失**。持久化快照在 history 锁内随成对写入整体替换（`latestSnapshots`，加载时同步填充、淘汰时移除），落盘只读不可变快照 + `sessions` 键序，不等候在途模型调用、也绝不落盘半轮；加载 / 裁剪统一规范化为 user 开头、user/assistant 交替、末尾不留半轮，同角色相邻只保留后者。
- `ChatCallBreaker`（继承 `ResilientCallBreaker`，配置 `rag.chat.breaker.*`）包住模型调用，打开时抛 `ChatUnavailableException`；会话累计字符上限 `rag.chat.max-history-chars`（默认 20000），单条消息先截断到 4000 字符。
- MCP `rag_chat`（`RagChatMcpTools`）仅开启时注册：默认 23 工具，开启后 24。

### 4.10 Web 控制台（2026-12-20 增量）

- 后端：`web/` 包（`AuthController`、`ChatController`（一次性 + SSE）、`ChatWebSocketHandler` + `ChatWebSocketConfig`、`WikiController`、`ConfigController`、`ChatRequest`、`ChatStreamCodec`、`ApiExceptionHandler`、`WebMvcConfig`），`config/SecurityConfig` + `WebProperties`，`rag/wiki/WikiService`（由 `config/WebConfig` 装配）。
- 认证：单用户 JWT（`SMALL_RAG_USERNAME` / `SMALL_RAG_PASSWORD`，`SMALL_RAG_JWT_SECRET`，`SMALL_RAG_ACCESS_TTL_SECONDS` / `SMALL_RAG_REFRESH_TTL_SECONDS` / `SMALL_RAG_TOKEN_STORE_FILE`），BCrypt 校验密码，HMAC-SHA256 令牌（issuer `small-rag`，`typ` 区分 access / refresh / permanent，JWS 头带 `kid`）。`POST /api/auth/login` 签发 access（前端内存）+ refresh（HttpOnly、SameSite=Strict、Path=/api/auth Cookie）；`POST /api/auth/refresh` 一次性轮换（旧刷新令牌立即撤销）；`/api/auth/tokens` 创建 / 列出 / 撤销永久令牌（刷新记录带设备名）。`/api/**`、`/ws/**`（握手用 `access_token` 查询参数，浏览器 WS 不能设请求头）与 `/mcp` 都校验 access / permanent 令牌，permanent 每次请求查 `TokenRegistry`（jti 登记表，可即时撤销）。`SMALL_RAG_JWT_PREVIOUS_SECRETS` 支持多密钥校验（当前密钥签发，旧密钥只验签）；`LoginAttemptLimiter` 按来源限速登录失败（429 + Retry-After）；CSP 限制脚本为同源。无会话状态，故关闭 CSRF/表单登录；密码或 JWT 密钥留空时启动生成随机值并打印日志。
- 流式对话：`ChatService.stream` 返回 `ChatStream(sessionId, sources, Flux<String>)`；只在正常完成时写历史，`doFinally` 统一释放会话占用。WebSocket `/ws/chat`（帧 `sources`/`delta`/`done`/`error`）为主，SSE `POST /api/chat/stream` 为退化路径；前端配置页可选 `auto`/`websocket`/`sse`（localStorage）。
- Wiki：归档即页面源（目录、详情、元数据过滤；标题回退 title → 首个 Markdown 标题 → 文档 id），不复制第二份存储。
- 配置页：只读展示模型端点/模型/维度/切分/检索/登录/MCP 保护状态；`POST /api/config/test` 主动测试 Embedding（及启用时的 Chat）连通性；密钥永不返回。
- 前端：`frontend/`（Vue 3 + Vite + vue-router，无 UI 库 / Pinia）；`marked` + `DOMPurify` 渲染 Markdown；`ChatView` 支持 WebSocket 与 SSE、停止生成、新会话；`WikiView` 目录 + 正文；`ConfigView` 含传输方式选择。

### 4.3 重建任务与单机互斥

- `rag_rebuild` 与 `rag_reindex`（不传 id）为异步任务；单篇 `rag_reindex(documentId)` 同步。
- `IndexActivityGuard`：进程内 `AtomicReference<Holder(label, Lease)>` owner 标记，`tryAcquire` CAS、`release` 按租约引用比较（ABA 安全）；串行化重建与目录导入。
- `ReindexTaskService`：每任务独立 daemon 线程 + 单任务互斥 + 保留最近 20 个快照。`releaseRunning` 用原子 CAS；`abandon()` 只在真正转终态时释放锁；trim 跳过非终态条目继续收集（始终保护 running 与最近一个未完成任务）；关停快照保留已完成集合、已终态任务不被 interrupted 覆盖；关停挂起后 worker 的 failed/aborted 不覆盖 interrupted 快照（completed 始终优先），resume 与 shutdown 在任务监视器内互斥；`stateUnreadable`（状态不可读时拒绝任务操作，看门狗每 30s 重试 `loadAll` 成功后恢复）。
- 状态持久化：`ReindexStateStore` + 后端（Qdrant：`QdrantReindexStateBackend` 写 `<collection>_reindex_state`，1 维哑向量 + JSON payload；sqlite：`SqliteReindexStateBackend` 写同一 db 的 `reindex_state` 表）只保存快照与 `cleared` / `completedDocumentIds` 检查点。
- 重启：未完成任务标 `interrupted`，能拿到活动锁时自动持有（拿不到也对启动流程可见）；`REINDEX_RESUME_ON_STARTUP=true` 自动续接，否则等 `rag_task_resume` / `rag_task_cancel`。
- 看门狗：停滞只标 `stalled`；硬超时撤销写权限 + 取消在途 Embedding + 中断线程；撤销前先捕获 worker 线程引用（终态落盘后 `releaseTerminalMemory` 会清空引用，不能据此判断线程已退出）；线程退出则释放活动锁，否则宽限期后强制释放。
- 状态落盘：任务监视器内取快照、锁外 `stateStore.save`（递增序号防乱序覆盖）；`trim()` 在监视器内收集待删 id，锁外逐个删成功后才摘内存，失败回滚标记；检查点间隔自适应 `max(20, completed/10)`（保留 5s 节流），终态释放已完成集合与 worker/scope。
- 任务拆分：`ReindexTask` 承载状态机与业务字段，`TaskSnapshotWriter` 承载快照捕获 / 序号 / 落盘，`TaskWorkerHandle` 承载 worker 线程 / 取消作用域 / 租约交接，`ReindexTaskRegistry` 承载内存表、LRU trim 与查询；`ReindexTaskService` 保留调度、看门狗、续接。状态/模式字符串以 `ReindexTask.STATUS_*` / `MODE_*` 为唯一来源。
- 测试拆分：`ReindexTaskServiceTest` 按主题拆为 `ReindexTaskServiceLifecycleTest` / `RecoveryTest` / `WatchdogTest` / `RegistryTest`，共享字段、轮询 helper 与内存后端在 `ReindexTaskServiceTestSupport`。
- 租约纪律：`submit`/`resume` 交接 worker 后解绑调用线程登记（防同线程嵌套写放行）；活动锁被占用时恢复任务仍对启动流程可见；关停清理运行标记；`CancellationScope` 嵌套关闭恢复外层绑定；恢复宽限期按秒向上取整。
- 时序不变量（第七、八轮累计）：空闲时间与检查点节流用单调时钟（墙钟只保留对外时间戳）；终态落盘失败最多立即重试 3 次；看门狗 `forceTimeout` 不在唯一看门狗线程内 join；关停期间 `submit`/`cancel` 被拒绝；硬超时撤销后的 ABORTED 终态记为 `failed`；`submit` 的关停检查、活动锁、认领、登记与 worker 启动都在 `lifecycleMonitor` 内（初始快照落盘在监视器外，由单调序号防旧覆盖）；看门狗线程同步落盘最多推迟一个后端请求超时（F-9-2 已接受）；`beginResume` 在 `revoked`/`cancelRequested` 时返回 null；trim 只在任务仍为同一实例时解除摘除标记。明细见 `design-optimization-7.md` / `design-optimization-8.md`。

### 4.4 目录导入

- `rag.sources.*`：`enabled`、`directories`、`extensions`、`exclude`、`scan-on-startup`、`scan-interval-seconds`、`watch-enabled`、`watch-debounce-seconds`、`max-file-bytes`、`max-files-per-scan`、`delete-missing`、`delete-orphan-roots`、`state-file`、`metadata`。
- 文档 id = `UUID.nameUUIDFromBytes("small-rag-source:" + label + "::" + 相对路径)`；label 重复拒绝扫描。
- 变更检测：mtime + size → SHA-256；状态文件 `<archive-dir>/.sources/state.json` 以“临时文件 fsync + 原子替换 + 父目录 fsync”写入。
- 单实例直接扫描，无 leader 选举；与重建任务通过 `IndexActivityGuard` 互斥。
- 状态文件缺失时按已配置源目录反查文档 id 并写墓碑（重算文件指纹），避免删除后再次同步复活；目录导入未启用（无源目录）时 `removeFromState` 直接返回（debug 日志），不读写状态文件，普通 `rag_delete` 不再产生误导性墓碑告警。
- 拆分：`SourceScanner`（walk/排除/扩展名/候选收集）与 `SourceWatcher`（watch service 生命周期与注册），状态合并/墓碑/调度留在 `SourceSyncService`；扫描按 `toRealPath` 去重（失败回退 normalize）；根目录统一 `SourceScanner.resolveRealRoot`（符号链接根按真实目录遍历与注册，状态键仍为配置路径；缺失/坏链接根告警并跳过），watcher 对缺失根也告警（此前静默）。
- 安全边界：空根“无任何目录项”才跳过 delete-missing（有目录项但 0 候选是合法清空），空根同时保留墓碑；已索引文件变空时删除旧向量与归档；watcher 注册以源根 relativize，OVERFLOW 后重新递归注册，start/close 共用生命周期锁，失败路径关闭 WatchService；`removeFromState` 的扫描/哈希在锁外、load/merge/save 在 `stateStore` 监视器内。取锁失败时 `doSync` 写 `lastError` 并在无扫描运行/排队时延迟 30s 重排一次（`accepted=true` 表示“已受理、最终会执行”），成功取锁的一轮取消已排队的重试；`running`/`pendingScan` 在同一把 `runLock` 内读写；`rag_sync_status` 同时展示 `lastError`。
- 根目录与符号链接：`resolveRoots` 以真实路径（`toRealPath()`，失败回退绝对规范化路径）比较所有源根，**相等或嵌套**（含符号链接别名）直接拒绝（消息含两个 label、配置路径与真实路径）；同步失败写入 `lastError`，应用仍启动，已索引文档与状态不动。`follow-symlinks=true` 时 watcher 对根内符号链接目录传 `FOLLOW_LINKS`（环经 `visitFileFailed` 跳过）；旧格式 `IgnoredFile` 与 `FileState` 共用同一根迁移。
- watcher 限制（已文档化）：`key.reset()` 失败或关闭竞态时安静退出；源根重建后 watcher 不自动恢复，依赖定时扫描兜底。

### 4.5 健康与熔断

- `ResilientCallBreaker`（`rag/`）统一 Resilience4j 装配：enabled 直通、`execute`/`isOpen`/`state`/`failureRate`，熔断打开时用注入的异常工厂翻译；`QueryCircuitBreaker`（`rag.query-breaker.*`，只保护 `rag_search` / `rag_query`，抛 `QueryUnavailableException`）与 `ChatCallBreaker`（`rag.chat.breaker.*`，抛 `ChatUnavailableException`，慢调用阈值默认 10s，与 query-breaker 同值）都是它的薄配置子类。百分比配置 NaN 回退字段默认值；Qdrant 探活被中断时抛错而不是降级为“继续检索”。
- `/actuator/health` 只暴露 health；无自定义锁/任务健康组件。
- Spring Boot 4 包名：`org.springframework.boot.health.contributor.Health/HealthIndicator`。

## 5. 关键约束与坑

- **Web 控制台**：`/api/**`、`/ws/**` 与 `/mcp` 都要求同一枚 JWT；令牌放 `Authorization: Bearer`，仅 WebSocket 握手接受 `access_token` 查询参数。access 短效（默认 15 分钟）且无状态；refresh 一次一换、存 `TokenRegistry`；permanent 不过期但每次请求查登记表，撤销立即生效。`SMALL_RAG_JWT_SECRET` 留空时重启后旧令牌全部失效。`WebSocketSession` 非线程安全，发送需按会话同步。SPA 路由由 `WebMvcConfig` 转发到 `index.html`；静态构建产物不入库。

- **Spring 多构造器 bean** 必须给 Spring 用的构造器加 `@Autowired`（`QueryCircuitBreaker`、`ReindexStateStore`），否则 Spring 报 “No default constructor found”。
- **Jackson 3**：import 一律 `tools.jackson.*`；`com.fasterxml.jackson.*` 编译失败。
- **Lombok**：JDK 23+ 需 `<maven.compiler.proc>full</maven.compiler.proc>`。
- **依赖源**：`pom.xml` 首位 `aliyun-public`，`spring-milestones` 回退（仅 `<repositories>`；`<pluginRepositories>` 仅阿里云）；工作流提取项目版本必须锚定 `small-rag` artifactId 后一行（`grep -m1 '<version>'` 命中父 POM `4.2.0-RC1`）；容器构建用 `docker/maven-settings.xml`（`mirrorOf=*,!spring-milestones`）。
- **Qdrant**：gRPC 6334；`Document` id 必须是规范 canonical UUID（`UUID.fromString` 的宽松输入被拒绝）；集合初始化由 `QdrantCollectionManager` 幂等 ensure（连接失败每 30s 重试），维度不一致 fail-fast；数值配置（dimension>0、port 1..65535、超时>0）启动校验；deadline 用 `rag.qdrant.request-timeout-ms`。
- **状态集合隔离**：`<collection>_reindex_state` 不并入主集合，否则污染空库探活、检索与 `rag_rebuild` 清理。
- **MCP**：`McpSyncServerCustomizer` 已被 WebMVC 自动配置占用，不要自定义；instructions 走 `spring.ai.mcp.server.*`。
- **Dockerfile** 无 `# syntax=`；`docker/*.sh` 必须 LF；`.env` 只放模板值。
- **切分签名**：`ChunkingSignature` 版本 = 项目版本 + 同版本算法修订后缀（当前 `v0.0.6-r10`）；overlap 统一为全宽当量，SEMANTIC 分支含 Embedding 模型名与 endpoint（经 `EMBEDDING_MODEL` / `EMBEDDING_BASE_URL` 单一来源），`TextWeights` 按 code point 计量（非宽增补码点保留 0.5；`fitChars` 契约为 substring 等价，不要求 `from` 对齐，孤立代理按窄字符计权）；canonical 字段长度前缀编码（分隔符不碰撞），Qdrant 命名空间含 `host:port/collection`；只改算法不升版本，旧索引不会自动重切。
- **`/v1` 判定**：Embedding 与 Chat 共用 `OpenAiEndpoint.problem`（返回具体原因，合法时为 null），按 URI 路径段匹配且必须以 `/v1` 结尾（`/v1beta`、`/v10` 不通过；忽略查询/片段，规范化尾部斜杠）；主机名含下划线（如 `embedding_service`）时 `URI.getHost()` 为 null，只要求 scheme + authority，不因此误判。
- **Embedding 批量维度**：`embedAll` 校验同批向量维度一致，不一致抛 `IllegalStateException`（带期望/实际），不再静默逐句退化；端点/模型与签名来源不一致时启动告警。
- **SQLite 检索**：查询向量维度与库不一致时报明确错误（不再静默空结果）；启动时同时校验 `backend_meta` 与库内实存向量长度（`DISTINCT length(embedding) LIMIT 2`，只读 BLOB 长度），meta 与配置不一致、或实存向量与配置/彼此不一致都 fail-fast，meta 缺失时按实存向量补写；大写 UUID 统一规范化；metadata 数值与 Qdrant 一致（Long/Double）。schema 由 `PRAGMA user_version` 版本化（当前 1），首次打开旧库原地迁移并新增 `heading_path` 表达式索引；同一进程内替换数据库文件需重启（`SCHEMA_READY` 每路径缓存）。
- **Embedding 超时**：`EMBEDDING_CONNECT_TIMEOUT_MS=10000`、`EMBEDDING_READ_TIMEOUT_MS=120000`；`spring.http.client.*` 不生效。
- **归档摘要索引**：启动时按文件指纹（size+mtime）比对重建，同 id 外部替换可检出；运行期外部改文件在重启前不可见；索引是缓存，批量落盘（dirty + 延迟 flush，关停/批量边界 flush），崩溃后从原文重建。索引重建会静默跳过损坏文件，因此 `rag_rebuild` 清空前用 `DocumentArchive.verifyAllReadable()` 直接扫描文件并核对摘要集合，不可读即拒绝清空。
- **`rag_edit_chunk` 签名回写**：编辑服务只定位并改写原文，归档写入 + 重切 + 标记签名统一走 `RagService.update`；签名从 `RagService.currentSignature()` 单一入口读取。重切失败时归档签名保持 null，启动自愈会整篇重切。只有显式删空（replacement 为空且全文空白）才整篇删除；替换成空白字符走普通重切。
- **目录导入**：watcher 受 inotify 限制；label 变化生成新 id；`lastRun` 不持久化。

## 6. 待办

- v0.0.6 全量审计（2026-12-11）已完成：268 单测全绿、container-it 3/3、JVM 双形态冒烟 16 项、tools/list 23 实测；证据见 [`docs/v0.0.6/design/audit-verification.md`](docs/v0.0.6/design/audit-verification.md) §10 与 [`docs/v0.0.6/plan.md`](docs/v0.0.6/plan.md) §7。
- 未完成：CI/CD 平台侧实测（GitHub/Gitee 凭据与 Registry 未提供，工作流仅本地 YAML/脚本校验）。all-in-one 镜像已构建成功（`-DLLAMA_USE_PREBUILT_UI=OFF` 修复首轮 UI 资产失败）且默认形态容器冒烟全过；其余三形态在容器内未逐项执行（应用侧已由 JVM 双形态冒烟覆盖）。
- 延期项（已记录，不阻塞当前版本）：Gitee token 传递方式、时序敏感测试容忍。
- 残余风险（当前）：归档禁用或不可写时 Chat 会话历史仅内存（重启即失）；看门狗宽限期强制释放任务锁后、旧 worker 真正退出前仍有在途写窗口（写权限已撤销，栅栏在每次库变更前校验）；watcher 在源根重建后不自动恢复（依赖定时扫描）；其余（persist TOCTOU、脱敏模式边界、F-9-7 常量界、不可见卷不可区分等）见 [`docs/v0.0.6/design/limitations.md`](docs/v0.0.6/design/limitations.md) §3。
- 历轮已收口项（第一至八轮）：见 `docs/v0.0.6/design/design-optimization-4..8.md` 与 git log；本文件不再保留流水账。
- 可选 Chat 遗留（已记录）：归档不可用时会话历史仅内存，重启即失；Chat 端点/模型不参与 `ChunkingSignature`（与切分无关）；端点独立无回退，切换 Chat 模型只需改 `CHAT_MODEL` 并重启。
- Web 控制台已完成：后端 `/api/auth`、`/api/chat`（含 SSE）、`/ws/chat`、`/api/wiki`、`/api/config` 与 Vue 前端四页面；`mvn test` 1132 全绿；浏览器实测（登录/WS 对话/SSE 对话/Wiki/配置）通过。
- 需要多副本时使用 `~/Projects/cloud-rag`。
- **不做镜像体积优化**：`jlink` 定制运行时、删 `/qdrant/static`、排除 QUIC native 等一律不实施。
- 技术栈轻量化方向（依赖面收敛 / 嵌入式向量库 / 去 Spring Boot / 合并抽象层）已讨论：嵌入式向量库已以 **SQLite 可选后端**形式落地；其余（去 Spring AI / 去 Spring Boot）仍暂不实施。
- **spring.ai.vectorstore.type 必须与 rag.vector-store.type 同步**（已在 application.yml 用同一 env 绑定），否则 Spring AI Qdrant 自动装配会另建 QdrantVectorStore 与 SQLite 后端竞争。
