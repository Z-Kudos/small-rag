---
title: v0.0.6 设计优化第四轮：全量精读审计后的设计模式、健壮性与测试收口
status: done
version: 0.0.6
updated: 2026-12-13
owners: [zjk]
template: docs/templates/design.md
related: [docs/v0.0.6/design/design-optimization-3.md, docs/v0.0.6/plan.md, DEV-MEMORY.md, docs/v0.0.6/design/limitations.md]
---

# v0.0.6 设计优化第四轮

## 1. 背景与范围

- 背景：用户要求对全部代码文件做**全量精读**（不抽样），检查测试与设计质量，并“进一步优化代码，确保符合优良设计模式”。118 个 Java 文件（67 主代码 + 51 测试）分 10 组由独立审计员逐文件完整阅读，共 **155 条发现：0 Critical / 18 Important / 137 Minor**；主代理已逐条对照源码核实全部 18 项 Important 属实。
- 范围（用户选择 C：全量）：18 项 Important 全部修复；高价值 Minor 修复；对 5 个上帝类做**行为不变**的渐进式拆分；重复逻辑统一抽象；测试质量补齐；性能/IO 收口；最终升签名并全量验证。
- 用户裁决：修复过程中**允许改变对外行为**，但必须在设计中逐项列出并升 `ChunkingSignature`。

## 2. 约束

- JDK 25、Spring Boot 4.2.0-RC1、Spring AI 2.0.2、Jackson 3（`tools.jackson.*`）；不新增依赖；不引入 Spring Cloud。
- MCP 工具名与参数不增不改（工具数仍 23，`CHAT_ENABLED=true` 时 24）。
- 单机单容器；不 push、不打 tag（除非用户要求）。
- 文档治理：本设计与执行计划均放 `docs/v0.0.6/`；历史轮次文档与 `docs/v0.0.3`–`v0.0.5` 不改。
- 每个任务 TDD + 独立任务复核 + 主代理逐行复核；每批结束全量 `mvn test`。

## 3. 设计要点

### 3.1 工作包与顺序

顺序：WP1（正确性/数据安全）→ WP2（结构拆分）→ WP3（抽象统一）→ WP4（测试质量）→ WP5（性能/IO）→ WP6（契约/文档 Minor 批量）→ WP7（签名 r5、验证、文档回写）。WP1 先行的理由：拆分前先修真实缺陷，拆分类只做行为不变的搬运，降低混淆。

审计编号 F-[组]-[序号] 对应审计报告：执行期间位于 SDD workspace `/.superpowers/sdd/design-optimization-4/audit/group-N.md`（10 组完整报告，保留到本轮结束）。设计正文显式命名的条目以正文为准；仅以“等”引用的条目以审计报告原文为准。

### 3.2 WP1 正确性与数据安全（Important + 选定 Minor）

| # | 发现 | 决策 |
| --- | --- | --- |
| 1 | F-10-1 delete-missing 空根整根删除 | **修复**：本轮某根“成功扫描但 0 个候选”且状态中该根条目 > 0 时，跳过该根删除并 `log.warn`；补空根目录测试。默认 `delete-missing=false` 不变 |
| 2 | F-9-1 editChunk 不回写归档签名 | **修复**：编辑成功后 `archive.save(docId, rebuilt, metadata, 当前 ChunkingSignature)`，避免下次启动全篇重切 |
| 3 | F-9-2 会话 LRU 淘汰在用 history | **修复**：引用的会话标记“使用中”，淘汰循环跳过使用中条目（全部使用中则不淘汰）；补并发测试 |
| 4 | F-1-1 Qdrant 集合初始化 fail-soft 无重试 | **修复**：保留启动不阻断，但失败时由 daemon 调度每 30s 重试直到成功（成功即停止）；注释改称 `SmartInitializingSingleton`。**裁决**：启动时首次尝试仍对维度不一致 fail-fast（主线程抛出阻断启动，与现状一致）；后台重试只针对连接类失败，若重试遭遇维度不一致则记录错误并停止重试（daemon 线程不能决定进程退出）。payload 索引创建参与同一 ensure 流程（幂等） |
| 5 | F-1-2 维度不与 Embedding 实际维度比对 | **裁决（我的裁决）**：启动阶段禁止网络 IO，Spring AI 2.0.2 的 `EmbeddingModel.dimensions()` 默认会真实调用 embed，故不在启动时调用。保留“集合维度 vs 配置维度”检查；在 Qdrant 运行期维度错误的异常路径上补充可操作提示（点名字段 `EMBEDDING_DIMENSION` / `rag.qdrant.dimension` 与 `EMBEDDING_MODEL`，不含密钥）。理由：错误维度下任何写入/检索都会失败并带明确提示，不需要启动期联网 |
| 6 | F-8-1 终态任务常驻 completed 集合与 worker/scope | **修复**：任务转终态后清空 `completedDocumentIds` 与 worker/scope 引用（快照保留 view）；补内存断言测试 |
| 7 | F-8-2 检查点全量重写平方级落盘 | **修复**：检查点间隔自适应 `max(20, completed/10)`（保留 5s 时间节流），把总落盘量从 O(N²) 降到接近 O(N)；崩溃续接最多重做约 10%，Javadoc 写明 |
| 8 | F-3-5 truncateAroundAnchor 越界 | **修复**：`anchorEnd` clamp 到 `text.length()`，fallback 时 anchorLen 取实际命中头长；补单测 |
| 9 | F-3-3 `_retention_` 业务键可绕过 TTL | **修复**：RagService 入库入口统一剥除 `RETENTION_MARKER_PREFIX` 业务 metadata（归档与向量一致），并补测试；前缀保留为内部键 |
| 10 | F-3-14 续接跳过不重置连续失败 | **修复**：skip 分支重置 `consecutiveFailures` |
| 11 | F-3-15 rebuild 清空前未验证全部归档可读 | **修复**：清空前先逐篇读取全部归档（只读校验），损坏时列出 id 并拒绝清空 |
| 12 | F-2-5 rag_delete 乐观回执 | **修复**：`RagService.delete` 返回 `DeleteResult`；MCP 回执契约定为 `{"documentId": ..., "deleted": true, "archiveStatus": "deleted"\|"not-found"\|"disabled"\|"failed"}`（`deleted`=删除调用已完成无异常；`archiveStatus` 区分四种归档结果）。README 与测试同步 |
| 13 | F-2-6 ragQuery 无本地错误收敛 | **修复**：MCP 层 try/catch，保持纯文本契约，失败返回友好文本 |
| 14 | F-10-3 已索引文件清空后旧内容残留 | **修复**：`known != null` 且文本空白 → `ragService.delete` 并移除状态条目（计 deleted）；补测试 |
| 15 | F-10-4 绝对链接被按当前目录重解析 | **修复**：仅相对目标执行当前目录解析；补用例 |
| 16 | F-10-6 watcher 失败路径泄漏 WatchService | **修复**：catch 中关闭 service |
| 17 | F-10-5 watcher 新目录排除基准错误 | **修复**：注册时传源根目录做 relativize |
| 18 | F-10-10 finally 无条件清中断标志 | **修复**：只在本方法自己检测到中断时清理，或在返回前恢复中断状态 |
| 19 | F-7-1 / F-1-3 / F-10-14 吞 InterruptedException | **修复**：单捕中断，恢复标志后包装抛出（QdrantCatalog/Config、校准脚本） |
| 20 | F-7-2 SQLite 阈值 ≤0 不过滤 | **修复**：与 Qdrant 对齐（分数阈值 ≤0 视为不过滤，且不产生 -Infinity 分数）；补双后端一致性用例 |
| 21 | F-4-10 cosine 维度静默 0 / embedAll 不校验维度 | **修复**：`embedAll` 校验同批向量维度一致（不一致抛 IllegalStateException 带期望/实际）；cosine 保留数学兜底并注释 |
| 22 | F-6-1 命名空间不含 host/port | **修复**：Qdrant 命名空间改为 `host:port/collection`（SQLite 已含路径）；属签名变化，随 r5 一次重切 |

### 3.3 WP2 结构拆分（行为不变，5 个上帝类）

原则：只搬移与收敛，不改行为；每拆一个接缝跑全量测试；公开 API 尽量保持（必要时降为包私有并在报告中说明）。每个类一个任务，任务内可含多个接缝，需独立复核。

| # | 目标 | 拆分方案（接缝） | 非目标 |
| --- | --- | --- | --- |
| 1 | `RagService`（1148 行，10 依赖） | ① `ContextAssembler`：`buildContext`/`truncateAroundAnchor`/`locateAnchor`（含 F-3-5 修复）；② `WriteGate`：`gateWrite`/`releaseWrite`；③ `RagSearchService`：`searchInternal`/`expandToParents`/两套 MMR；④ `RagRebuildRunner`：`reindexAll`/`rebuild`/`reindexArchived` 循环。`RagService` 保留公开门面与单篇写入口 | 不改 MCP 面；不动归档/向量库接口 |
| 2 | `MarkdownChunker`（1065 行） | ① `MarkdownDocumentParser`：frontmatter + 块解析 + 分节；② `OversizedBlockSplitter`：围栏/表格/数学/行组拆分；③ 语义合并留 `MarkdownChunker`（内部类 SemanticMerge 保留），wikilink 提取复用 `LinkExtractor` | 不改切分结果（由现有 418 行测试+新增签名测试守护） |
| 3 | `SourceSyncService`（1054 行） | ① `SourceScanner`：walk/排除/扩展名/候选收集；② `SourceWatcher`：watch service 生命周期与注册；状态合并/墓碑/调度留在 `SourceSyncService` | 不改扫描语义与状态文件格式 |
| 4 | `ReindexTaskService`（1263 行） | ① 内部 `Task` 提为包私有顶层类 `ReindexTask`（快照/状态机/持久化捕获）；② `TaskRegistry`：内存表、LRU trim、提交/查询；服务保留调度、看门狗、续接 | 不改任务状态机语义 |
| 5 | `RagMcpTools`（619 行） | ① `searchGraph` 移入 `ChunkGraph`（重载，复用节点/边构造）；② 工具类按域拆分：`RagRetrievalTools`（query/search/chunks/get/edit/delete chunk）、`RagTaskTools`（reindex/rebuild/task_*）、`RagSourceTools`（sync/list/ingest/update/delete）、`RagGraphTools`（graph/export），`McpServerConfig` 分别注册。**裁决**：删除墓碑编排**不**移入 `RagService.delete`——`SourceSyncService` 依赖 `RagService`，反向注入会成环；编排保留在 MCP 层（`RagSourceTools`） | 不改工具名/参数/描述语义 |

### 3.4 WP3 抽象统一（重复逻辑收敛）

| # | 重复 | 决策 |
| --- | --- | --- |
| 1 | F-2-9 / F-2-2 MCP try/catch 样板与错误策略漂移 | `McpToolSupport.call(objectMapper, action, supplier)` 统一日志与收敛：`IllegalArgumentException`/`IllegalStateException` 返回原始 message（不加前缀），其余 `"<动作>失败: " + rootMessage`；特殊工具（`rag_query` 纯文本）单独处理 |
| 2 | F-9-4 ChatCallBreaker 与 QueryCircuitBreaker 逐行重复 | 抽 `ResilientCallBreaker`（enabled 直通、打开抛可配置异常、`isOpen/state`），两者变为薄配置工厂；实例可注入以便测试。`rag.query-breaker.*` / `rag.chat.breaker.*` 绑定与默认值不变，Chat 慢调用阈值 60s（`application.yml`）保留 |
| 3 | F-4-6 size/overlap 归一化三处三种写法 + isAsciiWordChar 两份 | 新增 `ChunkWindow.normalizeSize/normalizeOverlap` 与 `TextWeights.isAsciiWordChar`，三处切分器统一调用；Markdown 的上限一半作为显式参数 |
| 4 | F-10-11 ChunkGraph links_to 解析重复 | 抽 `resolveLinks(...)` 返回边列表，两处复用 |
| 5 | F-5-10 WIKILINK 正则两份 | `LinkExtractor` 提供共享提取方法，chunker 复用 |
| 6 | F-2-10 rootMessage 只防自环 | 用 IdentityHashMap 集合去重 cause 链 |
| 7 | F-4-5 fitChars / fitCharsBefore 契约不对称 | 两者入口都钳制到 code point 边界与合法范围，Javadoc 写明 |

### 3.5 WP4 测试质量

- F-4-1：`SemanticTextChunker` 合并逻辑 5 个用例（低相似断开、段落边界与 minChars、maxChars 上限、尾块回收、多批 embed、向量数/维度不一致）。
- F-2-3：删除三个恒真门控测试；不变量由服务层测试守护（已有），不再在 MCP 层重复。
- F-6-2：`PointIdsTest` 黄金值（父块与子块 UUID 字面值），格式变更即失败。
- F-3-11：`RagServiceTest` 测试工厂（一个构造助手替换数十处 10 参样板）。
- F-3-10：container-it 用唯一随机 token 断言；默认镜像用固定 tag/digest（属性仍可覆盖）。
- F-10-15：Spring 上下文测试改 `@TempDir` + `@DynamicPropertySource`。
- F-10-16/F-10-17/F-2-13/F-5-12/F-5-13：按审计报告逐项补关键边界（空根删除保护、空白文件、排除规则、图截断精确断言、删除墓碑副作用、ragQuery 委托、Retention 过滤条件与额度、markdown 边界与签名各策略变化）。
- F-3-13：熔断 half-open 恢复与慢调用用例（共享 breaker 后两处受益）。

### 3.6 WP5 性能与资源

- F-3-2：`DocumentArchive` 索引 dirty + 延迟 flush（批量边界/关停 flush；崩溃可由原文重建）→ 消除 O(N²) 索引写。
- F-7-4 / F-7-5：SQLite `ensureSchema` 每连接只执行一次；`busy_timeout` 先于 WAL 设置，补 `synchronous=NORMAL`。
- F-7-3：`SqliteDocumentPointsPort` 写路径复用同一写锁（或明确 Javadoc 说明只靠 busy_timeout）。
- Qdrant payload 索引：`doc_id`、`parent_id`、`heading_path` 建 keyword 索引（集合初始化时幂等创建），使图/目录定向查询真正走索引。
- F-2-8：`rag_graph_export` Javadoc 明说全量构建；limit 仍只截断输出（不改语义）。
- F-2-14：`putNode` 改 `LinkedHashSet` 去重。
- F-8 其余性能项按审计报告处理（若与 WP2 拆分类冲突，以拆分后结构为准）。

### 3.7 WP6 契约与文档 Minor 批量

- 覆盖审计报告中其余可修的 Minor：Javadoc 与实现不一致（F-2-11/F-2-12/F-4-7/F-4-8/F-5-9/F-10-9 等）、小边界（F-5-3/F-5-5/F-5-7/F-5-8/F-5-9/F-10-13/F-10-18 等）、可见性与死代码（F-3-4/F-8-6 等）、配置注释（F-1-*）、测试辅助（F-6-5/F-10-15）。
- 每个 Minor 的处置（修 / 不改及理由）在执行计划的批次表中逐项列出，由任务复核核对。

### 3.8 WP7 签名 r5、验证与文档回写

- `ChunkingSignature.VERSION = "v0.0.6-r5"`：本轮切分算法修正（§3.9 第 10–11 项）与命名空间变化都会改变签名，升级后首启一次全量重切。
- 验证：`mvn test` 全绿、`mvn clean package`、container-it（真实 Qdrant）、JVM 双轮冒烟（SQLite + Ollama；禁/启 Chat）、源目录导入冒烟（含空根保护场景）。
- 文档回写：AGENTS、README 双语、DEV-MEMORY、ROADMAP、limitations、architecture、plan.md、plan-design-optimization-4.md。

### 3.9 对外行为变更清单（逐项）

1. MCP 错误输出统一：同类异常在不同工具上的前缀/裸透出策略一致（F-2-2）。
2. `rag_delete` 回执更精确：固定为 `{documentId, deleted, archiveStatus: deleted|not-found|disabled|failed}`（F-2-5）。
3. `rag_query` 在上下文拼装异常时返回友好文本而非协议错误（F-2-6）。
4. 源目录 `delete-missing`：空根目录不再整根删除（F-10-1）。
5. 已索引源文件变空时删除旧向量与归档（F-10-3）。
6. 业务 metadata 中 `_retention_*` 键在入库时被剥除（F-3-3）。
7. Qdrant 集合维度与配置维度（`EMBEDDING_DIMENSION` / `rag.qdrant.dimension`）不一致时**启动失败**（不调用 Embedding 模型，见 §3.2 #5；F-1-2）；集合初始化失败后台重试（F-1-1）。
8. `rag_set_tags` 两参全为 null 时返回参数错误，不再触发无意义整篇重切（F-2-15）。
9. `rag_edit_chunk` 描述明确“空串清空、null 拒绝”（F-2-12）。
10. 切分算法修正（setext 标题、行尾 `#`、frontmatter 续行/flow 序列/误判、纯标题文档、尾块分隔符、词边界 overlap、isWide 区间、代理对钳制、needsSpace）改变切分结果 → 签名 r5，升级后一次全量重切。
11. 签名 canonical 串转义与 Qdrant 命名空间含 host/port（F-5-11/F-6-1）→ 同上一次重切。
12. `rebuild` 清空前校验全部归档可读，损坏时拒绝清空（F-3-15）。
13. 重建检查点自适应间隔：崩溃续接最多重做约 10%（F-8-2）。
14. 归档摘要索引延迟落盘：进程崩溃时索引可能落后，但可从原文重建（F-3-2）。
15. 熔断器统一后 Chat 与检索共享同一实现（配置与默认值不变，慢调用阈值 60s 保留并注明）。
16. Chat 会话淘汰不再淘汰使用中的会话；同会话并发调用仍串行（F-9-2）。

#### Task 22 收口阶段新增的可观察变化

- MMR 排序：与已选集合的最大余弦取真实最大值（可为负）；无向量候选仍为 0（已知退化）；已选为空时为 0。
- `rag_query` 上下文预算计入编号/来源/标题/分数 header 与换行（全宽当量）：同预算下可能装入更少片段，`maxContextChars` 更接近硬上限。
- SQLite 过滤语义对齐 Qdrant：`IsNull` 只匹配缺失/null（空白串是普通值）；范围比较对缺失字段不命中、期望 null 不命中、数组字段任一元满足即命中。
- `/v1` 判定改为路径段（`/v1beta`、`/v10` 不再通过），Embedding 与 Chat 共用。
- Qdrant 数值配置启动校验（dimension>0、port 1..65535、超时>0）。
- `rag_set_tags`：两参均缺省报参数错误；两参均无变化时不重切（回执计数取自 chunk 目录，重建窗口内可能瞬时 0/0）；清空 tags 删除键。
- `rag_edit_chunk`：跨度定位优先从上一片段结束后查找；摘要按码点截断。
- `cleanupOrphans` / `reindexAll()` / `rebuild()` 也走服务层写门控（可能返回“索引活动进行中”）。
- Reindex：提交/续接后调用线程不再保留租约登记；活动锁被占用时恢复任务仍对启动流程可见；关停清理运行标记。
- `embedAll` 维度不一致抛 `IllegalStateException`（不再静默逐句退化）。
- Embedding 端点/模型与签名来源不一致时启动告警。
- `IndexNamespaces`：SQLite 空路径在签名计算时失败；路径解析符号链接归一。
- 归档摘要索引批量落盘（崩溃后从原文重建）；恢复宽限期按秒向上取整。
- `rag_graph` 在空知识库返回 `{"note":"知识库为空"}` 而不是空图。
- `rag_retention_status.lastRun` 在清理异常后展示失败报告（而非仅成功统计）。
- `QdrantChunkCatalog.scroll` 对重复分页去重，目录列举不重复返回同一片段。
- 图构建中 frontier 片段也贡献 `links_to` 边（不再只从已访问节点解析链接）。

## 4. 影响面

| 维度 | 影响 |
| --- | --- |
| 接口 | MCP 工具名/参数不变；错误 JSON 文案与删除回执字段变化（§3.9） |
| 数据 | 签名 r5 → 升级首启一次全量重切；业务 metadata 的 `_retention_*` 键不再保存；归档索引延迟落盘 |
| 并发 | 拆分后锁语义保持：租约线程绑定、任务监视器与保存序号、源状态监视器、Chat 会话使用中保护 |
| 运维 | Qdrant 维度不一致将启动失败；集合初始化失败自动重试；SQLite PRAGMA 顺序修正 |

## 5. 不做 / 延后

- CI/CD 平台侧实测（缺 GitHub/Gitee 凭据与 Registry）。
- 镜像体积优化（jlink、删静态资源等）。
- 多副本 / Spring Cloud 相关能力。
- Qdrant 数组字段（`tags`/`category`）payload 索引：与本轮 `doc_id`/`parent_id`/`heading_path` 索引分开评估，规模增大后再做（T1 已记录）。
- 纯风格性重命名 / 参数改名（无行为收益，churn 大）。
- 审计中与设计已接受的既有行为相同的条目（如 `rag_graph` 导出全量语义）只补文档，不改行为。

## 6. 验证

- 每任务：TDD 目标测试 + 全量 `mvn test`；任务复核（Spec + Quality）。
- 最终：`mvn clean package`、container-it 3/3、JVM 双轮冒烟（19+9 断言并扩展：空根保护、chat 会话、图种子）、目录导入冒烟。
- 逐文件精读复核：所有改动文件由主代理逐行复读；拆分后的新类与原类对照测试结果不变。

## 7. 回滚

- 回退到本轮起点 `7e149a0`（执行开始时以 `git rev-parse HEAD` 为准）。签名回退会再次触发全量重切（交替），归档兜底。
- 每个工作包独立提交，可按包回退；拆分类任务行为不变，可单独回退。
