---
title: v0.0.6 设计优化执行计划（A 切分口径 / B 并发与检查点 / C 整洁化）
status: done
version: 0.0.6
updated: 2026-12-11
owners: [zjk]
template: docs/templates/plan.md
related: [docs/v0.0.6/design/design-optimization.md, docs/v0.0.6/plan.md, DEV-MEMORY.md]
---

# v0.0.6 设计优化执行计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to execute this plan task-by-task. Steps use checkbox (`- [x]`) syntax for tracking.

**Goal:** 落地已批准的设计文档（A1/A2 切分口径、B1 单篇写门控、B2 检查点节流、C1–C4 整洁化），全量精读精修并以真实环境验证。

**Architecture:** 每任务 TDD：先写失败测试 → 最小实现 → 全量单测 → 提交；子代理实现、主代理逐文件复核与最终验收。签名升 `v0.0.6-r2` 触发一次全量重切。

**Tech Stack:** JDK 25、Spring Boot 4.2.0-RC1、Spring AI 2.0.2、Jackson 3、JUnit 5 + AssertJ + Mockito、SQLite、Qdrant（gRPC）。

**Spec:** `docs/v0.0.6/design/design-optimization.md`（含 §7 Builder-check 裁决）

## Global Constraints

- 版本基线锁定：`pom.xml` `0.0.6`、`application.yml` MCP `name=small-rag`/`version=0.0.6`、端点 `/mcp`、协议 `STREAMABLE`；`ChunkingSignature.VERSION` 本轮改为 `v0.0.6-r2`。
- 不加依赖、不改 MCP 工具名与参数、不调用 Chat 模型、不改 `docs/v0.0.3/`–`v0.0.5/` 冻结目录、不处理未跟踪 `.agents/`、`skills-lock.json`。
- 在 `develop` 分支提交，Conventional Commits，不 push、不打 tag。
- 每任务必须：新测试先失败后通过、`JAVA_HOME=/opt/jdk/jdk25 mvn test` 全量绿、提交前无未跟踪改动被误加。
- B1 只门控 7 个工具，`rag_reindex` 仅单篇分支；内部持锁线程经 `heldByCurrentThread()` 放行。 **修订（最终态）**：不做同线程放行，任何活动持锁时快速失败；内部服务直接调服务 API，不嵌套 MCP 工具。
- 全量精读：每个变更文件与相关调用链由主代理逐文件复核，不以脚本结论替代。

## Review Focus

- 锁被其他线程持有时写工具必须拒绝且不得触碰归档/向量（B1）；同线程嵌套不得死锁。
- 签名变更必须真正改变 SEMANTIC 签名（A2），且非语义策略不因模型名变化触发重切。
- A1 修复后拉丁文本实际重叠按权重计量（约 4× 字符），中文不变。
- B2 节流不得丢失最终检查点：任务终态后 `completedDocumentIds` 必须完整（可从状态后端恢复）。
- C3 内存指纹必须与磁盘一致：外部同 id 替换在重启时仍重建摘要。

---

### Task 1: A 组切分口径（A1 overlap 权重化、A2 模型身份入签名、A0 版本）

**Files:**
- Modify: `src/main/java/com/smallrag/ragmcp/rag/chunking/RecursiveTextChunker.java`（merge 尾截取）
- Modify: `src/main/java/com/smallrag/ragmcp/rag/chunking/MarkdownChunker.java`（`overlapTail`）
- Modify: `src/main/java/com/smallrag/ragmcp/rag/chunking/ChunkingSignature.java`（VERSION、SEMANTIC 分支）
- Modify: `src/main/java/com/smallrag/ragmcp/config/RagProperties.java`（`Embedding.model`）
- Modify: `src/main/resources/application.yml`（`rag.embedding.model`）
- Test: `RecursiveTextChunkerTest.java`、`MarkdownChunkerTest.java`、`ChunkingSignatureTest.java`

**Interfaces:**
- Produces: `ChunkingSignature.VERSION = "v0.0.6-r2"`；`RagProperties.Embedding.getModel()/setModel(String)`。
- Consumes: `TextWeights.fitCharsBefore(String text, int endIndex, double maxWeight)`（既有）。

- [x] **Step 1: 写失败测试**
  - `RecursiveTextChunkerTest#overlapIsMeasuredInFullWidthEquivalents`：全拉丁文本（如 60 字符）、`size=10`、`overlap=2`、分隔符 `List.of(" ")`；断言 `chunks.get(1)` 以 `chunks.get(0)` 权重为 2 的后缀开头，且该后缀权重恰为 `2.0`（`TextWeights.fitCharsBefore(prev, prev.length(), 2)` 取起点）。
  - `MarkdownChunkerTest#overlapUsesFullWidthEquivalents`：两个各 24 字符的拉丁段落块（空行分隔）、`maxChars=10`、`overlap=2`；断言第二块以第一块权重 2 的后缀开头。
  - `ChunkingSignatureTest#semanticSignatureIncludesEmbeddingModelIdentity`：同配置 `SEMANTIC`，`embedding.model` 分别为 `model-a`/`model-b` → 签名不等；`#nonSemanticSignatureIgnoresEmbeddingModelIdentity`：默认 `PARENT_CHILD` 下两模型名 → 签名相等。
- [x] **Step 2: 运行确认失败**：`mvn test -Dtest=RecursiveTextChunkerTest,MarkdownChunkerTest,ChunkingSignatureTest`，预期新用例 FAIL（overlap 按字符/签名不随模型变化）。
- [x] **Step 3: 最小实现**
  - `RecursiveTextChunker.merge`：`String tail = overlap > 0 ? current.substring(TextWeights.fitCharsBefore(current, current.length(), overlap)) : "";`
  - `MarkdownChunker.overlapTail`：同样以 `TextWeights.fitCharsBefore` 计权重。
  - `ChunkingSignature`：`VERSION = "v0.0.6-r2"`；`SEMANTIC` 分支追加 `.append("|model=").append(safeModel(properties))`（null/空白记空串）。
  - `RagProperties.Embedding`：`private String model = "text-embedding-3-small";`（`@Data` 生成访问器）。
  - `application.yml` `rag.embedding` 下加 `model: ${EMBEDDING_MODEL:${OPENAI_EMBEDDING_MODEL:text-embedding-3-small}}`，注释“切模型请走 EMBEDDING_MODEL 单一来源，签名据此判定重切”。
- [x] **Step 4: 运行确认通过**：目标测试绿 + `mvn test` 全量绿（既有签名断言如含旧版本字面值，同步更新为 `v0.0.6-r2` 并在报告说明）。
- [x] **Step 5: 提交**：`feat(chunking): unify overlap units and include embedding model in semantic signature`

### Task 2: C 组整洁化（C1 助手收敛、C2 别名收敛、C3 指纹内存化、C4 不可变）

**Files:**
- Create: `src/main/java/com/smallrag/ragmcp/mcp/McpToolSupport.java`
- Modify: `src/main/java/com/smallrag/ragmcp/mcp/RagMcpTools.java`、`TagMcpTools.java`、`RetentionMcpTools.java`
- Modify: `src/main/java/com/smallrag/ragmcp/rag/IndexActivityGuard.java`（删 `activeOwner`）
- Modify 调用点: `ReindexTaskService.java`、`ChunkingReindexRunner.java`、`SourceSyncService.java`、对应测试
- Modify: `src/main/java/com/smallrag/ragmcp/rag/archive/DocumentArchive.java`（内存指纹字段）
- Modify: `src/main/java/com/smallrag/ragmcp/rag/chunking/TextChunk.java`
- Test: 新建 `TextChunkTest.java`；`DocumentArchiveTest.java` 追加

**Interfaces:**
- Produces: `McpToolSupport.error(ObjectMapper,String)`、`rootMessage(Throwable)`、`snippet(String,int)`（包私有静态）；`DocumentArchive` 内部字段 `fingerprints`；`TextChunk.metadata()` 返回不可变保序 Map。
- Consumes: 无新外部依赖。

- [x] **Step 1: 写失败测试**
  - `TextChunkTest#metadataIsImmutableButOrdered`：源 `LinkedHashMap` b→1、a→2；断言 `metadata()` 顺序 b,a 且 `metadata().put(...)` 抛 `UnsupportedOperationException`；`#nullMetadataBecomesEmpty`。
  - `DocumentArchiveTest#persistedIndexCarriesFingerprints`：save 两篇后读 `.archive/index.json`，断言 `fingerprints` 键集等于两 id。
- [x] **Step 2: 运行确认失败**（`TextChunkTest` 编译失败即可视为 RED，记录原因）。
- [x] **Step 3: 最小实现**
  - 新建 `McpToolSupport`（`final`、私有构造），把三个工具类的 `error`/`rootMessage`/`snippet` 实现原样迁入并改为静态调用；删除三处私有重复。
  - `IndexActivityGuard` 删除 `activeOwner()`；6 处主代码与 2 处测试调用改 `owner()`。
  - `DocumentArchive`：字段 `private final Map<String, String> fingerprints = new LinkedHashMap<>();`；`ensureIndex` 全量计算后存入；`save`/`markIndexed` 写入后单文件 stat 更新、`delete` 移除；`persistIndex` 只写字段。
  - `TextChunk` 紧凑构造器：`metadata = metadata == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));`
- [x] **Step 4: 运行确认通过**：`mvn test` 全量绿。
- [x] **Step 5: 提交**：`refactor: consolidate MCP helpers, guard alias, archive fingerprints and immutable chunk metadata`

### Task 3: B2 检查点节流

**Files:**
- Modify: `src/main/java/com/smallrag/ragmcp/rag/reindex/ReindexTaskService.java`
- Test: `ReindexTaskServiceTest.java`（文件内新增计数后端）

**Interfaces:**
- Produces: 常量 `CHECKPOINT_EVERY_DOCS = 20`、`CHECKPOINT_EVERY_MILLIS = 5_000`；`Task.onDocumentFinished` 按阈值落盘，`onCleared`/终态恒落盘。

- [x] **Step 1: 写失败测试**：`ReindexTaskServiceTest#checkpointPersistenceIsThrottled`——计数版 `InMemoryReindexStateBackend`（`AtomicInteger saves`），stub `reindexArchived` 依次回调 50 次 `onDocumentFinished("doc-i", true)` 后发 `COMPLETED`；提交并等待终态；断言 `saves <= 5`（初始+2 检查点+终态）且任务 `completed`。
- [x] **Step 2: 运行确认失败**（当前每篇一次落盘，saves≈50）。
- [x] **Step 3: 最小实现**：`Task` 增加 `pendingCheckpointDocs`、`lastCheckpointAtMillis`；`onDocumentFinished` 仅当 `pendingCheckpointDocs >= CHECKPOINT_EVERY_DOCS || now - lastCheckpointAtMillis >= CHECKPOINT_EVERY_MILLIS` 时 `persist(this)` 并清零；加 `shortcut: 崩溃最多重做 20 篇/5 秒，重做幂等（确定性 point id）` 注释。
- [x] **Step 4: 运行确认通过**：目标测试 + 既有续接测试（`restoresInterruptedTask…`）仍绿 + `mvn test` 全量绿。
- [x] **Step 5: 提交**：`perf(reindex): throttle checkpoint persistence`

### Task 4: B1 单篇写门控（MCP 边界）

**Files:**
- Modify: `src/main/java/com/smallrag/ragmcp/rag/IndexActivityGuard.java`（`holder` + `heldByCurrentThread()`）。 **修订（最终态）**：`IndexActivityGuard` 不新增 `holder` / `heldByCurrentThread()`；门控助手落在 `McpToolSupport.guardedWrite`。
- Modify: `src/main/java/com/smallrag/ragmcp/mcp/RagMcpTools.java`（6 工具）、`TagMcpTools.java`（1 工具）
- Modify: `src/main/java/com/smallrag/ragmcp/config/McpServerConfig.java`（注入 `IndexActivityGuard`）
- Test: `IndexActivityGuardTest.java`、`RagMcpToolsTest.java`、`TagMcpToolsTest.java`

**Interfaces:**
- Produces: `IndexActivityGuard#heldByCurrentThread(): boolean`；`RagMcpTools`/`TagMcpTools` 构造器末参 `IndexActivityGuard activity`。 **修订（最终态）**：不新增 `holder` / `heldByCurrentThread()`；写入助手为 `McpToolSupport.guardedWrite(activity, objectMapper, kind, body)`（快速失败，无同线程放行）。
- Consumes: `IndexActivityGuard.SOURCES`/`RETENTION`/`reindex(taskId)`（既有）、`owner()`（C2 后唯一别名）。

- [x] **Step 1: 写失败测试**
  - `IndexActivityGuardTest#heldByCurrentThreadOnlyForOwningThread`：另一线程获取后本线程为 false；本线程获取后 true、释放后 false。 **修订（最终态）**：该用例随 `heldByCurrentThread()` 一并删除（提交 `d66719e`）。
  - `RagMcpToolsTest#ingestRejectedWhileAnotherIndexActivityRuns`：后台线程持有 `reindex("task-9")` → `ragIngest` 返回含“索引活动进行中”的 error 且 `verifyNoInteractions(ragService)`；`#ingestProceedsWhenGuardHeldBySameThread`：本线程持有 `SOURCES` → `ragIngest` 正常委托。 **修订（最终态）**：用例更名为 `#ingestRejectedWhileSameThreadHoldsGuard`，断言改为拒绝（返回含“索引活动进行中”的 error、`verifyNoInteractions(ragService)`、`SOURCES` 仍持有）。
  - `TagMcpToolsTest#setTagsRejectedWhileAnotherIndexActivityRuns`：同上模式。
  - 既有构造点全部补第 7/3 个参数（`RagMcpToolsTest`、`RagMcpToolsGraphTest`、`TagMcpToolsTest`）。
- [x] **Step 2: 运行确认失败**。
- [x] **Step 3: 最小实现**
  - `IndexActivityGuard`：`private volatile Thread holder;`；`tryAcquire` CAS 成功后 `holder = Thread.currentThread()`；`release` 在 CAS 清空成功后 `holder = null`；新增 `heldByCurrentThread()` = `owner.get() != null && holder == Thread.currentThread()`。 **修订（最终态）**：不新增 `holder` 字段与 `heldByCurrentThread()`，保持原语义（仅 `owner` CAS）。
  - `RagMcpTools`/`TagMcpTools`：私有 `<T> T guardedWrite(String kind, Supplier<T> body)`——`heldByCurrentThread()` 直接执行；否则 `tryAcquire("mcp-write:" + kind)`，失败返回 `error("索引活动进行中（" + owner 或 unknown + "），请稍后重试")`，成功 `finally release`。 **修订（最终态）**：共享助手 `McpToolSupport.guardedWrite(IndexActivityGuard, ObjectMapper, String kind, Supplier<String>)`——直接 `tryAcquire("mcp-write:" + kind)`，失败返回同样的 error，成功 `finally release`；无同线程放行分支。
  - 包裹点：`rag_ingest`/`rag_update`/`rag_delete`/`rag_edit_chunk`/`rag_delete_chunk`/单篇 `rag_reindex`（仅 `reindexDocument` 分支）/`rag_set_tags`；只包裹服务调用，外层 try-catch 结构不变。
  - `McpServerConfig`：`ragMcpTools(...)` 与 `tagMcpTools(...)` 增加 `IndexActivityGuard activity` 参数并传入。
- [x] **Step 4: 运行确认通过**：目标测试 + `mvn test` 全量绿。
- [x] **Step 5: 提交**：`feat(mcp): serialize single-document writes with index activity lock`

### Task 5: 真实环境验证、全量复核与文档回写

**Files:**
- Modify: `AGENTS.md`（签名口径、embedding model 单一来源、W1 描述）
- Modify: `DEV-MEMORY.md`、`docs/v0.0.6/design/limitations.md`（W1/W2 状态、A2 endpoint 残余、B2 节流上限）、`docs/v0.0.6/plan.md`（验证矩阵）
- Modify: `docs/v0.0.6/design/design-optimization.md`（status → done）

- [x] **Step 1: 全量精读复核**：逐文件重读本计划全部变更文件与调用链（逻辑/边界/异常/并发/配置/兼容性），清单写入报告。
- [x] **Step 2: 单测与打包**：`mvn test`（预期 ≥268 + 新增）、`mvn clean package` 产出 jar。
- [x] **Step 3: 容器 E2E**：`mvn verify -Pcontainer-it`（Podman socket 可用时；不可用则记录阻塞）。
- [x] **Step 4: JVM 冒烟**：按 V4 断言清单（复用本轮 `smoke.py`）跑 SQLite + Ollama 一轮，确认门控后单线程调用链（ingest→search→tags→set_tags→TTL dryRun/confirm）不受影响。
- [x] **Step 5: 文档回写与提交**：`docs: record design optimization results`。
