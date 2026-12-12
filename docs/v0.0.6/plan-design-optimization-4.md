---
title: v0.0.6 设计优化第四轮执行计划（全量审计收口）
status: draft
version: 0.0.6
updated: 2026-12-12
owners: [zjk]
template: docs/templates/plan.md
related: [docs/v0.0.6/design/design-optimization-4.md, DEV-MEMORY.md]
---

# v0.0.6 设计优化第四轮执行计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to execute this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 落地 design-optimization-4.md：修复全部 18 项 Important 与可修 Minor，拆分 5 个上帝类，统一重复抽象，补齐测试，升签名 r5 并全量验证。

**Architecture:** 顺序 WP1（正确性）→ WP2（拆分）→ WP3（抽象）→ WP4（测试）→ WP5（性能）→ WP6（切分解析与契约 Minor）→ WP7（签名 r5 + 验证 + 文档）。每任务 TDD + 独立任务复核；拆分任务行为不变，以全量测试为安全网。

**Tech Stack:** JDK 25、Spring Boot 4.2.0-RC1、Spring AI 2.0.2、Jackson 3、JUnit 5 + AssertJ + Mockito、SQLite、Qdrant、Resilience4j。

**Spec:** `docs/v0.0.6/design/design-optimization-4.md`（权威；审计编号见 workspace `audit/group-N.md`）

## Global Constraints

- JDK 25：`JAVA_HOME=/opt/jdk/jdk25 mvn ...`；基线 **367** 单测全绿。
- 不加依赖；MCP 工具名与参数不变（23/24）；`spring.ai.model.chat=none` 不变。
- `ChunkingSignature.VERSION` 本轮升 `v0.0.6-r5`（Task 21）。
- 不改 `docs/v0.0.3`–`v0.0.5` 与历史轮次文档；不处理未跟踪 `.agents/`、`skills-lock.json`。
- `develop` 提交，Conventional Commits，不 push、不打 tag。
- 每个行为变更必须对应 design §3.9 的条目；新增行为变更需先回写设计。
- 密钥不入任何文件/日志；错误信息只列 env 名。

## Review Focus

- 租约/监视器拆分后并发语义不变：worker 转交、嵌套写放行、保存序号、trim 重试（Task 6/7/10）。
- 数据不可逆路径：delete-missing 空根保护、rebuild 清空前校验、空白文件清理（Task 1/2）。
- 切分算法修正改变输出：签名 r5、归档重切、测试断言用字面值（Task 19/20/21）。
- 签名 canonical 与命名空间变化导致一次全量重切（Task 21）。
- 测试必须能区分：每个新增用例写明“哪一行改动会让它失败”（Task 15/16）。

---

### Task 1: 源目录安全与 watcher 修正

**Files:**
- Modify: `rag/sources/SourceSyncService.java`（空根保护 :534-557、空白文件 :501-506、watcher :860-952、中断 :178-186）
- Modify: `rag/graph/LinkResolver.java`（绝对目标 :65-72）
- Test: `SourceSyncServiceTest`、`LinkResolverTest`

**Interfaces:**
- Consumes: 既有 `SourceStateStore`、`resolveRoots`、`walk`。
- Produces: 无公开 API 变化。

- [ ] **Step 1: 写失败测试**
  - `SourceSyncServiceTest#emptyRootDoesNotTriggerDeleteMissing`：根目录存在但为空且状态中有该根条目 → 条目保留、`ragService.delete` 不被调用（用 spy 计数）、日志路径不抛异常。
  - `SourceSyncServiceTest#blankedIndexedFileRemovesOldDocument`：文件已索引后清空 → `ragService.delete(documentId)` 被调用一次，状态条目移除，下一轮不复活。
  - `SourceSyncServiceTest#watcherRegistersNewDirectoryWithRootRelativeExcludes`（可用包内可见方法直接测 `registerRecursively` 基准，若难以构造则改为断言排除判定函数以源根为基准）。
  - `SourceSyncServiceTest#watcherFailureClosesWatchService`：`resolveRoots` 抛重复 label 时，创建的 WatchService 被关闭（spy WatchService 或断言无泄漏计数）。
  - `SourceSyncServiceTest#syncDoesNotClearForeignInterruptFlag`：调用前 `Thread.currentThread().interrupt()`，sync 正常结束后中断标志仍为 true（finally 恢复）。
  - `LinkResolverTest#absoluteTargetMissDoesNotResolveAgainstCurrentDir`：绝对目标 `/x.md` 未命中且当前目录存在 `x.md` → 返回空而不是命中。
- [ ] **Step 2: 运行确认失败**：`mvn test -Dtest=SourceSyncServiceTest,LinkResolverTest`。
- [ ] **Step 3: 最小实现**
  - delete-missing：每条根记录本轮扫描到的候选数；若某根本轮“成功扫描但 0 候选”且状态中该根条目 > 0 → 跳过该根并 `log.warn("源根目录为空，跳过 delete-missing（可能是挂载失败）: {}", rootPath)`。
  - 空白文件：`known != null` 时先 `ragService.delete(documentId)` 并 `files.remove(key)`（计 deleted），再 continue；墓碑逻辑保持。
  - watcher：`registerRecursively(dir, service, sources, rootForRelative)` 增加源根参数；catch 中 `service.close()`。
  - 中断：`finally` 改为仅在 `Thread.interrupted()` 为真且本轮因中断提前结束时清理；否则保存并在返回前 `Thread.currentThread().interrupt()` 恢复。
  - LinkResolver：仅当 `!target.startsWith("/")` 时执行当前目录解析。
- [ ] **Step 4: 运行确认通过**：目标 + 全量 `mvn test`。
- [ ] **Step 5: 提交**：`fix(sources): guard delete-missing and harden watcher/blank-file handling`。

### Task 2: 归档/编辑/会话/重建循环正确性

**Files:**
- Modify: `rag/edit/ChunkEditService.java`（:211 签名回写）、`rag/chat/ChatService.java`（会话淘汰）、`rag/RagService.java`（:263 metadata 清洗、:586-630 连续失败、:548-569 清空前校验、:849-887 anchor clamp）
- Test: `ChunkEditServiceTest`、`ChatServiceTest`、`RagServiceTest`

**Interfaces:**
- Consumes: `ChunkingSignature.of(...)`、`IndexNamespaces.of(...)`。
- Produces: `RagService.rebuild()` 在归档不可读时抛 `IllegalStateException`（列出 id）。

- [ ] **Step 1: 写失败测试**
  - `ChunkEditServiceTest#editWritesCurrentChunkSignatureToArchive`：编辑后捕获 `archive.save(...)` 的 signature 参数等于当前签名（非 null）。
  - `ChatServiceTest#inUseSessionIsNotEvictedByLru`：100 个会话 + 第 101 个创建时，正在模型调用（阻塞 mock）的会话不被淘汰；调用结束后历史仍完整。
  - `RagServiceTest#retentionMarkerKeysAreStrippedFromBusinessMetadata`：ingest metadata 含 `_retention_x` → 归档 save 与向量 payload 均不含该键。
  - `RagServiceTest#resumeSkipResetsConsecutiveFailures`：失败、跳过、失败、失败序列不触发 ABORT（用 listener 记录）。
  - `RagServiceTest#rebuildRefusesToClearWhenArchiveIsCorrupt`：归档目录含损坏文件 → 清空前抛异常并列出 id，向量库未被清空。
  - `RagServiceTest#truncateAroundAnchorClampsFallbackEnd`：锚点仅头部匹配且位于尾部 → 不抛 StringIndexOutOfBoundsException（返回截断上下文）。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 最小实现**
  - ChunkEditService：`archive.save(docId, rebuilt, archived.metadata(), ChunkingSignature.of(properties, IndexNamespaces.of(properties, qdrantProperties)))`。
  - ChatService：会话条目包一层“使用中”标记集合；淘汰循环在 `synchronized(sessions)` 内跳过使用中条目（全在使用中则不淘汰）；模型调用结束后解除并补偿淘汰。同会话并发仍以 history 为锁串行。
  - RagService：入库入口统一剥除 `RETENTION_MARKER_PREFIX` metadata；skip 分支 `consecutiveFailures = 0`；rebuild 清空前先逐篇 `documentArchive.find(id)` 校验可读（损坏则收集 id 抛异常）；`anchorEnd = Math.min(text.length(), anchorIndex + anchorLen)`，fallback 时 anchorLen 用实际命中头长。
- [ ] **Step 4: 运行确认通过**。
- [ ] **Step 5: 提交**：`fix: close archive, chat-session and rebuild-loop correctness gaps`。

### Task 3: 后端健壮性（Qdrant 初始化、中断、SQLite 阈值）

**Files:**
- Modify: `config/QdrantConfig.java`、`rag/vectorstore/QdrantChunkCatalog.java`、`rag/vectorstore/QdrantDocumentPointsPort.java`、`rag/vectorstore/SqliteVectorStore.java`、`rag/vectorstore/SqliteChunkCatalog.java`
- Test: `QdrantConfigTest`、`SqliteVectorStoreTest`、`QdrantDocumentPointsPortTest`

**Interfaces:**
- Produces: `QdrantCollectionManager`（包内/Bean）带 `ensure()`；失败后 daemon 每 30s 重试。

- [ ] **Step 1: 写失败测试**
  - `QdrantConfigTest#initializerRetriesAfterConnectionFailure`：首次 ensure 抛连接异常 → 不向主线程抛出；用可注入调度器/直接调用 ensure 两次，第二次成功后不再重试（记录次数）。
  - `QdrantConfigTest#dimensionMismatchOnRetryStopsRetrying`：重试遇到维度不一致 → 记录 error 并停止（不抛到 daemon 外）。
  - `QdrantConfigTest#initializerIsNotAnApplicationRunner`（文档核对：注释与类型一致，可用源码字符串断言或省略——若无法测则报告说明）。
  - `QdrantDocumentPointsPortTest#interruptIsRestored`：模拟 `InterruptedException` → 线程中断标志恢复且抛出包装异常。
  - `SqliteVectorStoreTest#nonPositiveThresholdMatchesQdrant`：threshold ≤ 0 时不产生 -Infinity 分数、结果与不过滤一致。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 最小实现**
  - QdrantConfig：把集合初始化提为 `QdrantCollectionManager`（持有 client/properties/ObjectMapper），`ensure()` 幂等：创建集合（不存在时）、校验维度、创建 payload 索引（Task 18 接入）；启动时调用一次，失败调度每 30s 重试；维度不一致在主线程首次调用时仍抛出（保持 fail-fast），在 daemon 重试中记录 error 并停止。注释改称 `SmartInitializingSingleton`。
  - 维度提示：在 Qdrant 维度异常包装处补充 `EMBEDDING_DIMENSION` / `EMBEDDING_MODEL` 提示（不含密钥）。
  - 中断：所有 `catch (Exception)` 中若含 `InterruptedException`，恢复标志后抛出（或单捕）。
  - SQLite：threshold ≤ 0 时不做分数过滤（与 Qdrant `setScoreThreshold` 语义对齐，仅在 >0 时设置）。
- [ ] **Step 4: 运行确认通过**。
- [ ] **Step 5: 提交**：`fix(qdrant): retry collection init and restore interrupt handling`。

### Task 4: 重建任务内存与检查点

**Files:**
- Modify: `rag/reindex/ReindexTaskService.java`（Task 终态清理 :768/788-789、检查点间隔 :1050 附近）
- Test: `ReindexTaskServiceTest`

**Interfaces:**
- Consumes: 既有 `PersistedTask`、`completedDocumentIds()`。
- Produces: 终态后 `completedDocumentIds()` 为空、`workerThread()/scope` 为 null；检查点间隔 `max(20, completed/10)`。

- [ ] **Step 1: 写失败测试**
  - `terminalTaskReleasesCompletedIdsAndWorkerRefs`：任务完成后 `status(...).completedDocuments()` 为 0，内部 worker/scope 为 null（包内断言）。
  - `checkpointIntervalGrowsWithCompletedCount`：计数后端在 200 篇完成时保存次数 ≤ 200/20 + 少量，且远小于固定 20 间隔理论上限；用阈值断言（如 ≤ 15 次）。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 最小实现**：`markTerminal` 时清空 `completedDocumentIds` 与 worker/scope 引用（持久化快照已由终态保存）；检查点间隔计算 `Math.max(20, completed.size() / 10)`，仍保留 5s 节流，Javadoc 写明崩溃续接最多重做约 10%。
- [ ] **Step 4: 运行确认通过**。
- [ ] **Step 5: 提交**：`perf(reindex): release terminal task memory and scale checkpoint interval`。

### Task 5: MCP 错误策略统一与回执契约

**Files:**
- Modify: `mcp/McpToolSupport.java`、`mcp/RagMcpTools.java`、`mcp/TagMcpTools.java`、`mcp/RetentionMcpTools.java`、`mcp/RagChatMcpTools.java`、`rag/RagService.java`（delete 返回 `DeleteResult`）
- Test: `RagMcpToolsTest`、`TagMcpToolsTest`、`RetentionMcpToolsTest`、`RagChatMcpToolsTest`、`RagServiceTest`

**Interfaces:**
- Produces:
  - `McpToolSupport.call(ObjectMapper mapper, String action, Supplier<String> body): String`（统一日志与收敛；`IllegalArgumentException`/`IllegalStateException` 返回原始 message，其余 `"<action>失败: " + rootMessage`）。
  - `RagService.DeleteResult(boolean documentExisted, ArchiveStatus archiveStatus)`，`ArchiveStatus = DELETED | NOT_FOUND | DISABLED | FAILED`。
  - `rag_delete` 回执：`{"documentId": "...", "deleted": true, "archiveStatus": "deleted|not-found|disabled|failed"}`。

- [ ] **Step 1: 写失败测试**
  - `McpToolSupportTest`（新建或并入现有）：非法参数 → 原始 message 无前缀、无日志要求；运行期异常 → 前缀 + 根因；成环 cause 链不挂死（F-2-10）。
  - `RagMcpToolsTest#deleteReceiptReportsArchiveStatus`：四种状态各一例（deleted/not-found/disabled/failed）。
  - `RagMcpToolsTest#queryConvergesContextFailureToPlainText`：`ragService.query` 抛异常 → 返回纯文本提示而不是抛出。
  - `RagMcpToolsTest#updateValidationErrorHasNoPrefix`：`IllegalArgumentException` → 原样 message。
  - `TagMcpToolsTest#setTagsRequiresAtLeastOneField`：tags/category 均 null → 参数错误且不调用 TagService。
  - `RagMcpToolsTest#editChunkDescriptionRejectsNull`：描述文本含“空串清空、null 拒绝”（注解值断言）。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 最小实现**
  - `McpToolSupport.call` 落地，24 个工具方法改用（`rag_query` 保持纯文本专用包装）；统一日志 `log.debug`（参数类）/`log.warn`（运行期）。
  - `RagService.delete` 返回 `DeleteResult`（`documentExisted` = 归档启用时 `find` 存在；归档禁用时 false + DISABLED）；MCP 回执按契约输出。
  - `ragQuery` 包 try/catch 返回纯文本。
  - `TagMcpTools.ragSetTags` 校验；`ragEditChunk` 描述改为“空串清空、null 拒绝”。
  - `McpToolSupport` 类 Javadoc 补 `RagChatMcpTools`。
- [ ] **Step 4: 运行确认通过**。
- [ ] **Step 5: 提交**：`refactor(mcp): unify error policy and precise delete receipt`。

### Task 6: RagService 拆分 A（WriteGate + ContextAssembler）

**Files:**
- Create: `rag/WriteGate.java`、`rag/ContextAssembler.java`
- Modify: `rag/RagService.java`、`config/CommonRagConfig.java`（如需 Bean）
- Test: 既有 `RagServiceTest` 全绿（行为不变）+ 新类最小单测 `ContextAssemblerTest`

**Interfaces:**
- Produces: `WriteGate.acquire(String kind): Lease` / `release(Lease)`；`ContextAssembler.buildContext(List<Document>): String`（public 供 ChatService 调用，保持现有 `RagService.buildContext` 委托或改调用点）。

- [ ] **Step 1: 基线确认**：全量测试绿。
- [ ] **Step 2: 纯搬移**：`gateWrite/releaseWrite` → `WriteGate`（构造注入 `IndexActivityGuard`）；`buildContext/truncateAroundAnchor/locateAnchor` → `ContextAssembler`（构造注入 `RagProperties`）。`RagService` 保留同名委托或更新调用点（ChatService 改调 `ContextAssembler`）。
- [ ] **Step 3: 补 `ContextAssemblerTest`**：锚点命中/fallback/预算截断三例（搬运既有断言，字面值）。
- [ ] **Step 4: 运行全量确认不变**。
- [ ] **Step 5: 提交**：`refactor(rag): extract write gate and context assembler`。

### Task 7: RagService 拆分 B（RagSearchService + RagRebuildRunner）

**Files:**
- Create: `rag/RagSearchService.java`、`rag/RagRebuildRunner.java`
- Modify: `rag/RagService.java`、`config/CommonRagConfig.java`
- Test: 既有测试全绿；`RagSearchServiceTest`（从 RagServiceTest 迁移检索/MMR 用例）

**Interfaces:**
- Produces: `RagSearchService.search(...)`、`expandToParents(...)`、`selectByMmr(...)`；`RagRebuildRunner.reindexAll()/rebuild()/reindexArchived(...)`。

- [ ] **Step 1: 基线确认**。
- [ ] **Step 2: 搬移**：检索/父块展开/两套 MMR → `RagSearchService`；`reindexAll/rebuild/reindexArchived` → `RagRebuildRunner`（保留 `ReindexListener`/跳过集语义）。`RagService` 保留门面委托（MCP 与任务服务调用点不变）。
- [ ] **Step 3: 迁移测试**：把对应用例移到新测试类，断言不变。
- [ ] **Step 4: 全量确认不变**。
- [ ] **Step 5: 提交**：`refactor(rag): extract search and rebuild runner from RagService`。

### Task 8: MarkdownChunker 拆分

**Files:**
- Create: `rag/chunking/MarkdownDocumentParser.java`、`rag/chunking/OversizedBlockSplitter.java`
- Modify: `rag/chunking/MarkdownChunker.java`
- Test: `MarkdownChunkerTest` 全绿 + `MarkdownDocumentParserTest`、`OversizedBlockSplitterTest`（迁移对应用例）

**Interfaces:**
- Produces: `MarkdownDocumentParser.parse(String markdown): ParsedDocument(blocks, sections, metadata)`；`OversizedBlockSplitter.split(Block, int maxChars): List<Block>`。

- [ ] **Step 1: 基线确认**。
- [ ] **Step 2: 搬移**：frontmatter + 块解析 + 分节 → parser；围栏/表格/数学/行组超长拆分 → splitter。`MarkdownChunker` 两个入口只做编排；wikilink 提取改调 `LinkExtractor`（Task 14 完成后统一，若顺序在前则复用其静态方法）。
- [ ] **Step 3: 迁移测试**。
- [ ] **Step 4: 全量确认不变**。
- [ ] **Step 5: 提交**：`refactor(chunking): split markdown parsing and oversized-block handling`。

### Task 9: SourceSyncService 拆分

**Files:**
- Create: `rag/sources/SourceScanner.java`、`rag/sources/SourceWatcher.java`
- Modify: `rag/sources/SourceSyncService.java`
- Test: `SourceSyncServiceTest` 全绿 + 新类最小单测

**Interfaces:**
- Produces: `SourceScanner.scan(roots, sources): ScanResult(candidates, partialRoots, scannedRoots)`；`SourceWatcher.start(...)/close()`。

- [ ] **Step 1: 基线确认**。
- [ ] **Step 2: 搬移**：`walk`/排除编译/扩展名过滤 → scanner；`startWatcher/watchLoop/registerRecursively` → watcher（生命周期 `close()` 由 `@PreDestroy` 调用）。
- [ ] **Step 3: 新类单测**（排除规则、partial root、register 基准）。
- [ ] **Step 4: 全量确认不变**。
- [ ] **Step 5: 提交**：`refactor(sources): extract scanner and watcher`。

### Task 10: ReindexTaskService 拆分

**Files:**
- Create: `rag/reindex/ReindexTask.java`、`rag/reindex/ReindexTaskRegistry.java`
- Modify: `rag/reindex/ReindexTaskService.java`
- Test: `ReindexTaskServiceTest` 全绿

**Interfaces:**
- Produces: `ReindexTask`（状态机/快照/持久化捕获，包内可见）；`ReindexTaskRegistry`（tasks/taskOrder/runningTask、LRU trim、查询）。

- [ ] **Step 1: 基线确认**。
- [ ] **Step 2: 搬移**：内部 `Task` → 顶层 `ReindexTask`（字段与同步方法原样）；内存表/顺序/trim → `ReindexTaskRegistry`。服务保留调度、看门狗、续接、提交/取消入口。
- [ ] **Step 3: 全量确认不变**（不改任何断言；如需改可见性，最小化并在报告说明）。
- [ ] **Step 4: 提交**：`refactor(reindex): extract task state and registry from ReindexTaskService`。

### Task 11: RagMcpTools 拆分

**Files:**
- Create: `mcp/RagRetrievalTools.java`、`mcp/RagTaskTools.java`、`mcp/RagSourceTools.java`、`mcp/RagGraphTools.java`
- Modify: `mcp/RagMcpTools.java`（删除或保留空壳需报告）、`mcp/McpToolSupport.java`、`config/McpServerConfig.java`、`rag/graph/ChunkGraph.java`（searchGraph 重载）
- Test: 迁移既有 `RagMcpToolsTest`/`RagMcpToolsGraphTest` 到对应新类测试；工具总数断言仍 19（`McpServerConfig` 注册清单）

**Interfaces:**
- Produces: `ChunkGraph.fromSearchHits(List<Map<String,Object>> hits): Map<String,Object>`（节点/边构造，复用 PutNode）；四个工具类各自构造注入所需依赖。

- [ ] **Step 1: 基线确认**。
- [ ] **Step 2: 搬移**：`searchGraph`/`putNode` → `ChunkGraph.fromSearchHits`（`putNode` 用 `LinkedHashSet`）；工具按域拆分；`McpServerConfig` 注册 19 + 2 + 2 工具。
- [ ] **Step 3: 测试迁移与工具数断言**。
- [ ] **Step 4: 全量确认不变**。
- [ ] **Step 5: 提交**：`refactor(mcp): split tool classes by domain and move search graph into ChunkGraph`。

### Task 12: 熔断器统一

**Files:**
- Create: `rag/ResilientCallBreaker.java`
- Modify: `rag/QueryCircuitBreaker.java`、`rag/chat/ChatCallBreaker.java`（变薄工厂/删除）
- Test: `QueryCircuitBreakerTest`（含 half-open 恢复、慢调用）、`ChatServiceTest`（熔断用例保持）

**Interfaces:**
- Produces: `ResilientCallBreaker(RagProperties.QueryBreaker cfg, String name, Function<CallNotPermittedException, RuntimeException> onRejected, boolean enabled)`，`execute(Supplier<T>)`、`isOpen()`、`state()`。

- [ ] **Step 1: 写失败测试**：half-open 打开→等待→成功→关闭；慢调用达阈值打开；enabled=false 直通。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 实现并替换两处**（配置绑定与默认值不变；Chat 慢调用 60s 保留并在设计记录）。
- [ ] **Step 4: 全量通过**。
- [ ] **Step 5: 提交**：`refactor: share one resilience4j breaker between query and chat`。

### Task 13: 切分工具统一与权重修正

**Files:**
- Create: `rag/chunking/ChunkWindow.java`（或放 TextWeights）
- Modify: `rag/chunking/TextWeights.java`（isWide 区间修正 F-4-4、fitChars/fitCharsBefore 契约 F-4-5）、`TextChunker.java`、`RecursiveTextChunker.java`、`MarkdownChunker.java`（归一化复用）、`SemanticTextChunker.java`（isAsciiWordChar 共享）
- Test: `TextWeightsTest`、`TextChunkerTest`

**Interfaces:**
- Produces: `ChunkWindow.normalizeSize(int)`、`ChunkWindow.normalizeOverlap(int size, int overlap)`、`TextWeights.isAsciiWordChar(char)`。

- [ ] **Step 1: 写失败测试**：半角片假名 `ｱ` 权重 0.5；`fitCharsBefore(text,-5,...)` 返回 0；`fitChars` 入口钳制代理对；三处归一化同一函数（用非法参数断言一致回落）。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 实现**（isWide 拆 `0xFF01–0xFF60`/`0xFFE0–0xFFE6` 并补 `0xFE10–0xFE19`、`0xFE30–0xFE4F`、`0xA000–0xA4CF`、`0xA960–0xA97F`、`0xD7B0–0xD7FF`；Markdown 上限一半作为显式参数）。
- [ ] **Step 4: 全量通过**（注意：切分输出变化由 Task 21 升签名）。
- [ ] **Step 5: 提交**：`fix(chunking): share window normalization and correct wide-char ranges`。

### Task 14: 图/链接/根因辅助统一

**Files:**
- Modify: `rag/graph/ChunkGraph.java`、`rag/chunking/LinkExtractor.java`、`rag/chunking/MarkdownChunker.java`、`mcp/McpToolSupport.java`
- Test: `ChunkGraphTest`、`LinkExtractorTest`、`McpToolSupportTest`

- [ ] **Step 1: 写失败测试**：links 解析 warning 格式单点生成（两入口一致）；wikilink 提取单点（chunker 与 LinkExtractor 结果一致）；两节点 cause 环不挂死。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 实现**：抽 `resolveLinks(...)`；LinkExtractor 静态共享方法；rootMessage 用 IdentityHashMap 去重。
- [ ] **Step 4: 全量通过**。
- [ ] **Step 5: 提交**：`refactor: deduplicate link resolution and harden root-cause walking`。

### Task 15: 测试补齐 A（切分与向量契约）

**Files:**
- Modify: `SemanticTextChunkerTest`、`TextChunkerTest`、新建 `PointIdsTest`、`ChunkCatalogTest`、`QdrantDocumentPointsPortTest`、`FakeDocumentPointsPort`

- [ ] **Step 1: 写用例（这些是测试任务，先写后跑，确认对旧实现的区分度）**
  - Semantic merge 5 例（低相似断开、段落边界+minChars、maxChars、尾块回收、多批 embed、向量数/维度不一致）。
  - TextChunker overlap 断言相邻块公共后缀；代理对切点无孤立代理。
  - `PointIdsTest` 黄金值：`parentPointUuid("p-1")`、`chunkPointUuid("d-1","sig",3)` 字面 UUID。
  - `ChunkCatalogTest` 补 `listChunks` 与读取失败路径；双后端等价断言。
  - `FakeDocumentPointsPort` 记录入参并实现 `deletePoints(null)` 语义与真实一致。
- [ ] **Step 2: 运行（对旧实现应失败或明确记录为何不可区分）**。
- [ ] **Step 3: 如暴露实现缺陷 → 停止并报告（不在本任务内改生产代码，除非设计已列）。**
- [ ] **Step 4: 全量通过**。
- [ ] **Step 5: 提交**：`test: cover semantic merge, point ids and catalog contracts`。

### Task 16: 测试补齐 B（MCP/服务/上下文/保留期/来源）

**Files:**
- Modify: `RagMcpToolsTest`（删除恒真门控测试、补 ragQuery 委托/图截断/删除墓碑/status）、`RagServiceTest`（测试工厂）、`RagQdrantContainerIT`（唯一 token、镜像固定）、`SmallRagApplicationTest`/`SmallRagApplicationSqliteTest`（@TempDir）、`RetentionCleanupServiceTest`（过滤条件、额度、不可解析 updatedAt）、`SourceSyncServiceTest`（排除、空白、损坏状态、partial root、max-file-bytes 等值、重复 label）

- [ ] **Step 1–4** 同上（TDD 精神：每个新增用例写明会让它失败的实现改动）。
- [ ] **Step 5: 提交**：`test: strengthen MCP, container and property-level coverage`。

### Task 17: 性能 A：DocumentArchive 延迟索引落盘

**Files:**
- Modify: `rag/archive/DocumentArchive.java`
- Test: `DocumentArchiveTest`

- [ ] **Step 1: 写失败测试**：计数 fsync/写 index 次数——批量保存 50 篇后 `flush()` 一次，index.json 写入次数 ≤ 2（而非 50+）。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 实现**：`dirty` 标记；`persistIndex()` 改为 `markDirty()`；`flushIndex()` 在 `@PreDestroy`、`flush()` 显式调用、以及每 N 次（如 20）写后触发；索引可从原文重建（Javadoc 说明）。
- [ ] **Step 4: 全量通过**。
- [ ] **Step 5: 提交**：`perf(archive): batch summary-index persistence`。

### Task 18: 性能 B：SQLite PRAGMA/DDL/写锁 + Qdrant payload 索引

**Files:**
- Modify: `rag/vectorstore/SqliteSupport.java`、`SqliteVectorStore.java`、`SqliteDocumentPointsPort.java`、`config/QdrantConfig.java`（payload 索引）
- Test: `SqliteVectorStoreTest`、`QdrantConfigTest`、`QdrantDocumentPointsPortTest`

- [ ] **Step 1: 写失败测试**：ensureSchema 每连接仅一次（计数）；busy_timeout 在 WAL 前设置（顺序断言）；`synchronous` 已设置；payload 索引创建调用幂等（两次 ensure 只建一次）。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 实现**：连接级 schema 缓存、PRAGMA 顺序、`synchronous=NORMAL`；`SqliteDocumentPointsPort` 写路径共享写锁；Qdrant `createPayloadIndexAsync`（keyword：doc_id、parent_id、heading_path）接入 ensure。
- [ ] **Step 4: 全量通过**。
- [ ] **Step 5: 提交**：`perf: reuse sqlite schema and add qdrant payload indexes`。

### Task 19: Markdown 解析修正

**Files:**
- Modify: `rag/chunking/MarkdownDocumentParser.java`（Task 8 后）或 `MarkdownChunker.java`
- Test: `MarkdownChunkerTest`

- [ ] **Step 1: 写失败测试（每例先证旧实现失败）**：`> quote\n---` 不是 setext 标题；`# C#` 标题文本为 `C#`；frontmatter 块标量续行归入原 key；`tags: ["a", "b"]` 得到 `a, b`；`---\nNote: 正文\n---` 不被当 frontmatter（或按裁决文档化）；纯标题文档产出至少 1 个片段。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 实现**（setext 只对普通段落行；HEADING 正则 `^(#{1,6})\\s+(.*?)(?:\\s+#+)?\\s*$`；frontmatter 保留缩进判 key、flow 序列逐元素 unquote；纯标题兜底整篇一块）。
- [ ] **Step 4: 全量通过（签名在 Task 21 升）**。
- [ ] **Step 5: 提交**：`fix(chunking): correct markdown parsing edge cases`。

### Task 20: 切分算法修正

**Files:**
- Modify: `rag/chunking/SemanticTextChunker.java`（needsSpace、mergeTail）、`RecursiveTextChunker.java`（空白片段）、`TextChunker.java`（词边界 overlap）、`MarkdownChunker.java`（语义尾块）
- Test: 对应测试类

- [ ] **Step 1: 写失败测试**：`He said "Hi." She left.` 保留空格；尾块合并用真实 join 分隔符；`a\n\n\n\nb` 切分后可还原空白；size=100/overlap=1 的 ASCII 文本相邻块重叠 ≥1；`maxChars/minChars` Javadoc 单位断言（文档测试可省略，改为人工核对）。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 实现**。
- [ ] **Step 4: 全量通过**。
- [ ] **Step 5: 提交**：`fix(chunking): preserve spacing, overlap and separators`。

### Task 21: 签名 canonical 转义 + 命名空间 + r5

**Files:**
- Modify: `rag/chunking/ChunkingSignature.java`、`rag/vectorstore/IndexNamespaces.java`、`AGENTS.md`（签名行）
- Test: `ChunkingSignatureTest`、`IndexNamespacesTest`

- [ ] **Step 1: 写失败测试**：含 `|`/`\u001f` 的集合名或分隔符不产生碰撞（长度前缀或转义后不等）；`IndexNamespaces.of(qdrant)` 含 host:port；`versionIsR5`。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 实现**：字段转义/长度前缀；`qdrant.getHost() + ":" + qdrant.getPort() + "/" + collection`；`VERSION = "v0.0.6-r5"` + 演进注释；AGENTS 同步。
- [ ] **Step 4: 全量通过**。
- [ ] **Step 5: 提交**：`feat(chunking): escape signature fields and bump to v0.0.6-r5`。

### Task 22: 契约/文档 Minor 批量收口

**Files:** 按审计报告覆盖的类（含 `config/RagProperties`、`mcp/*`、`rag/*` 各包）
- Test: 受影响测试类

- [ ] **Step 1**: 逐项清单：从 `audit/group-1..10.md` 取所有 Minor，排除设计 §5 不做项与已被 Task 1–21 覆盖的项，形成逐项处置表（修 / 不改 + 理由）写入任务报告。
- [ ] **Step 2**: 每组先补测试（可测的行为项）再修；纯 Javadoc/注释项直接改。
- [ ] **Step 3**: `mvn test` 全量通过。
- [ ] **Step 4: 提交**：`docs: close remaining audit minors`（如含行为小修则 `fix: close remaining audit minors`）。

### Task 23: 全量验证与文档回写

**Files:** `AGENTS.md`、`README.md`、`README.en.md`、`DEV-MEMORY.md`、`ROADMAP.md`、`docs/v0.0.6/design/limitations.md`、`docs/v0.0.6/design/architecture.md`、`docs/v0.0.6/plan.md`、`docs/v0.0.6/design/design-optimization-4.md`（status done）、本计划（勾选、status done）

- [ ] **Step 1**: `JAVA_HOME=/opt/jdk/jdk25 mvn -B test`（记录最终计数）。
- [ ] **Step 2**: `mvn -B clean package`。
- [ ] **Step 3**: container-it：`DOCKER_HOST=unix:///run/user/1000/podman/podman.sock TESTCONTAINERS_RYUK_DISABLED=true mvn -B verify -Pcontainer-it`（先确认 podman service 运行）。
- [ ] **Step 4**: JVM 双轮冒烟（SQLite + Ollama 禁/启 Chat，重建 smoke 脚本于 workspace，扩展：空根保护 dry-run、chat 会话、图种子、删除回执 archiveStatus）。
- [ ] **Step 5**: 文档回写（测试数、签名 r5、行为变更、限制表、架构拆分说明、审计统计），提交 `docs: record fourth design optimization results`。
- [ ] **Step 6**: 最终整支复核（独立子代理），修复波 ≤1 轮，收尾。
