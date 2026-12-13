---
title: v0.0.6 设计优化第五轮执行计划（结构、契约与数据安全收口）
status: draft
version: 0.0.6
updated: 2026-12-13
owners: [zjk]
template: docs/templates/plan.md
related: [docs/v0.0.6/design/design-optimization-5.md, DEV-MEMORY.md]
---

# v0.0.6 设计优化第五轮执行计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to execute this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 落地 design-optimization-5.md：16 项 Important、结构收口 7 项、154 项 Minor 逐项处置、签名 r6、全量验证。

**Architecture:** 顺序：正确性（T1–T4）→ 结构（T5–T8）→ 切分解析（T9–T10）→ Minor 批量（T11–T13）→ 签名 r6 + 验证 + 文档（T14）。每任务 TDD + 独立任务复核；基线 555 单测。

**Tech Stack:** JDK 25、Spring Boot 4.2.0-RC1、Spring AI 2.0.2、Jackson 3、JUnit 5 + AssertJ + Mockito、SQLite、Qdrant、Resilience4j。

**Spec:** `docs/v0.0.6/design/design-optimization-5.md`（权威；审计编号见 workspace `audit/group-N.md`）

## Global Constraints

- JDK 25：`JAVA_HOME=/opt/jdk/jdk25 mvn ...`；基线 **555** 单测全绿。
- 不加依赖；MCP 工具名与参数不变（23/24）；`spring.ai.model.chat=none` 不变。
- `ChunkingSignature.VERSION` 本轮升 `v0.0.6-r6`（Task 14）。
- 不改 `docs/v0.0.3`–`v0.0.5` 与历史轮次文档；不处理未跟踪 `.agents/`、`skills-lock.json`。
- `develop` 提交，Conventional Commits，不 push、不打 tag。
- 每个行为变更对应 design §3.8 条目；新增行为变更先回写设计。
- 密钥不入文件/日志；错误信息只列 env 名。

## Review Focus

- 并发语义：`cancel`/`resume`、`releaseRunning`、trim、关停快照、stateUnreadable（Task 2）。
- 数据不可逆路径：delete-missing 空根区分、rebuild 预校验、reindexDocument 失败签名复位（Task 1/3）。
- 测试替身必须按契约行为，否则 Important 修复无测试保护（Task 4）。
- 结构拆分行为不变：DocumentArchive/WriteGate/DocumentReindexer/ReindexTask（Task 5–8）。
- 切分修正改变输出 → 签名 r6 一次重切（Task 9–10、14）。

---

### Task 1: 源目录与同步状态收口

**Files:**
- Modify: `rag/sources/SourceSyncService.java`、`rag/sources/SourceWatcher.java`、`rag/sources/SourceScanner.java`
- Test: `SourceSyncServiceTest`、`SourceWatcherTest`、`SourceScannerTest`

**Interfaces:**
- Produces: `delete-missing` 空根判定区分“根目录无任何目录项（挂载失败→跳过+告警）”与“有目录项但无候选（合法清空→正常删除）”；`doSync` 取锁失败写 `lastError` 并延迟重排。

- [ ] **Step 1: 写失败测试**
  - `emptyRootWithNoEntriesSkipsDeleteMissing`（空目录 + 状态条目 → 不删）
  - `rootEmptiedByUserStillCleansUp`（根目录存在但无文件、有子目录或状态对应文件已删 → 正常删；用“目录项非空”场景）
  - `syncLeaseBusyRecordsLastErrorAndReschedules`
  - `watcherCloseDuringDebounceDoesNotThrow`（F-12-4）
  - `seenKeysAreNotStaleAcrossRoots`（F-12-7，若确认）
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 最小实现**（按 design WP1 #7、#8 与 §7 裁决；延迟重排 30s 用可注入调度器）。
- [ ] **Step 4: 全量通过**。
- [ ] **Step 5: 提交**：`fix(sources): distinguish empty roots and surface sync lease failures`。

### Task 2: 重建任务并发、生命周期与状态可读性

**Files:**
- Modify: `rag/reindex/ReindexTaskService.java`、`rag/reindex/ReindexTask.java`、`rag/reindex/ReindexTaskRegistry.java`、`rag/reindex/ReindexStateStore.java`
- Test: `ReindexTaskServiceTest`、`ReindexStateStoreTest`

**Interfaces:**
- Produces: `releaseRunning` 原子 CAS；`abandon(): boolean` 且仅真正转终态时释放租约；关停快照保留已完成集合且不覆盖已终态；trim 跳过未终态继续收集；`stateUnreadable` 标志（阻断任务操作、看门狗 30s 重载成功后清除）。

- [ ] **Step 1: 写失败测试**（F-10-1/2/3/4、F-11-1 各一例；F-10-2 用闩锁让 cancel 与 resume 交错；F-10-3 用“关停期间 worker 完成”场景断言两种快照）。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 最小实现**（按 design §3.2 #3–#6、#9 与 §7 裁决）。
- [ ] **Step 4: 全量通过**。
- [ ] **Step 5: 提交**：`fix(reindex): serialize lifecycle edges and keep state readable`。

### Task 3: 写路径、端口契约与切分边界

**Files:**
- Modify: `rag/RagService.java`、`rag/vectorstore/QdrantDocumentPointsPort.java`、`rag/vectorstore/SqliteDocumentPointsPort.java`、`mcp/RagSourceTools.java`、`rag/chunking/TextChunker.java`、`rag/chunking/TextWeights.java`
- Test: `RagServiceTest`、`QdrantDocumentPointsPortTest`、`SqliteVectorStoreTest`、`RagSourceToolsTest`、`TextChunkerTest`、`TextWeightsTest`

**Interfaces:**
- Produces: `reindexDocument` 失败时归档签名复位 null；`findPointIds(null/blank)` 双后端短路；`rag_delete` 回执含 `documentExisted`；`TextChunker` 按码点推进；`isHalfwidthForm` 补 `0xFFE8–0xFFEE`。

- [ ] **Step 1: 写失败测试**（F-3-1 失败路径、F-9-1 契约两后端、F-2-1 四状态回执含 documentExisted、F-6-1 审计复现输入、F-6-4 半角缺口）。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 最小实现**（按 design §3.2 #1、#2、#10、#12 与 §7）。
- [ ] **Step 4: 全量通过**。
- [ ] **Step 5: 提交**：`fix(rag): reset edit signature on failure and align port contracts`。

### Task 4: 测试替身与真空测试修正

**Files:**
- Modify: `vectorstore/FakeDocumentPointsPort.java`、`vectorstore/FakeDocumentPointsPortTest.java`、`RagQdrantContainerIT.java`、`RagMcpTools*`/`Rag*ToolsTest`、`ChunkCatalogTest`、`TextChunkerTest`、`MarkdownChunkerTest`、`RetentionCleanupServiceTest`、`SourceSyncServiceTest`、`ReindexTaskServiceTest`、`BreakpointPercentileCalibration.java`、`SmallRagApplicationTest/SqliteTest`
- Test: 同上

- [ ] **Step 1**: 逐项修正审计标注的真空/脆弱用例（F-8-1：fake 按入参过滤并记录；F-13-2：`first > 0`；G2/G4/G5/G6/G7/G9/G10/G12/G13 的测试清单）。
- [ ] **Step 2**: 每个修正后的用例说明“哪一行生产改动会让它失败”。
- [ ] **Step 3**: 全量通过。
- [ ] **Step 4: 提交**：`test: make audit-flagged tests discriminating`。

### Task 5: 结构 A：归档摘要索引抽取

**Files:**
- Create: `rag/archive/ArchiveSummaryIndex.java`
- Modify: `rag/archive/DocumentArchive.java`
- Test: `DocumentArchiveTest` 全绿 + 新类单测

- [ ] **Step 1**: 基线确认。
- [ ] **Step 2**: 把 index.json 的加载/重建/脏标记/批量落盘/指纹表搬入 `ArchiveSummaryIndex`；`DocumentArchive` 委托（公开 API 不变）。
- [ ] **Step 3**: 新类单测（落盘节流、重建、一致性校验）。
- [ ] **Step 4**: 全量确认不变。
- [ ] **Step 5: 提交**：`refactor(archive): extract summary index from DocumentArchive`。

### Task 6: 结构 B：删除纯转发 WriteGate

**Files:**
- Delete: `rag/WriteGate.java`、`WriteGateTest.java`
- Modify: `rag/RagService.java`、`rag/edit/ChunkEditService.java`
- Test: 既有测试全绿

- [ ] **Step 1–2**: 基线确认；把 `WriteGate.acquire/release` 替换为 `IndexActivityGuard.acquireServiceWrite/releaseServiceWrite`。
- [ ] **Step 3**: 删除类与测试（门控协议测试保留在 `IndexActivityGuardTest`）。
- [ ] **Step 4**: 全量通过。
- [ ] **Step 5: 提交**：`refactor(rag): remove pass-through WriteGate`。

### Task 7: 结构 C：DocumentReindexer 抽取（消除双向耦合）

**Files:**
- Create: `rag/DocumentReindexer.java`
- Modify: `rag/RagService.java`、`rag/RagRebuildRunner.java`
- Test: `RagRebuildRunnerTest`（独立装配）、`RagServiceTest` 全绿

**Interfaces:**
- Produces: `DocumentReindexer.reindex(String documentId, String text, Map<String,String> metadata, ReindexListener progress): RagService.IngestResult`（含 buildDocuments/pointIds/addWithRetry/写栅栏）。

- [ ] **Step 1**: 基线确认。
- [ ] **Step 2**: 搬移单篇重切+写入路径及所需助手到 `DocumentReindexer`；`RagService.reindex` 委托；`RagRebuildRunner` 构造只接收 `DocumentReindexer`、`DocumentArchive`、`VectorStore`、签名 Supplier；删除 `owner` 字段与 `this` 传递。同时落地 F-4-1 防御性修复：`clearFirst` 时忽略并告警 `skipDocumentIds`，补锁定测试。
- [ ] **Step 3**: `RagRebuildRunnerTest` 用独立装配（无需完整 RagService）。
- [ ] **Step 4**: 全量通过。
- [ ] **Step 5: 提交**：`refactor(rag): extract DocumentReindexer and decouple rebuild runner`。

### Task 8: 结构 D：ReindexTask 拆分

**Files:**
- Create: `rag/reindex/TaskSnapshotWriter.java`、`rag/reindex/TaskWorkerHandle.java`
- Modify: `rag/reindex/ReindexTask.java`
- Test: `ReindexTaskServiceTest` 全绿

- [ ] **Step 1**: 基线确认。
- [ ] **Step 2**: 快照捕获/序号保存/落盘/清除 → `TaskSnapshotWriter`；worker 线程/取消作用域/租约交接 → `TaskWorkerHandle`。`ReindexTask` 保留状态机与业务字段。
- [ ] **Step 3**: 全量确认不变（不改断言）。
- [ ] **Step 4: 提交**：`refactor(reindex): split snapshot writer and worker handle from ReindexTask`。

### Task 9: Markdown 解析 Minor 批量

**Files:** `rag/chunking/MarkdownDocumentParser.java`、`MarkdownChunker.java`
- Test: `MarkdownChunkerTest`、`MarkdownDocumentParserTest`

- [ ] **Step 1**: 失败测试：缩进 `---` 不提前结束 frontmatter；ATX 允许 1–3 前导空格；表格不吞标题/引用起始行；块 strip 不丢缩进代码首行与代码/数学首尾空行；代码内链接不进 `links` 元数据。
- [ ] **Step 2–4**: RED → 实现 → 全量通过。
- [ ] **Step 5: 提交**：`fix(chunking): tighten markdown parsing edges`。

### Task 10: 切分/语义 Minor 批量

**Files:** `SemanticTextChunker.java`、`TextChunker.java`、`RecursiveTextChunker.java`、`TextWeights.java`
- Test: 对应测试类

- [ ] **Step 1**: 失败测试：宽字符后接开引号的空格判定；`reattachLeadingClosers` 对真实开引号不误挂；`merge` 保留独立空白；`addPart` 递归首部空白；`fitChars` Javadoc/返回值一致性。
- [ ] **Step 2–4**: RED → 实现 → 全量通过。
- [ ] **Step 5: 提交**：`fix(chunking): resolve semantic merge ambiguities`。

### Task 11: Minor 批量 A（config / mcp / vectorstore）

**Files:** 审计组 1、2、8、9 涉及的类
- Test: 对应测试类

- [ ] **Step 1**: 逐项处置表（修复 / 不改 + 允许理由），先核对已被 T1–T10 覆盖的条目。**必须包含 F-1-1（Important）**：`PAYLOAD_INDEX_FIELDS` 扩为 `doc_id, parent_id, heading_path, chunk_type, tags, category`（keyword），补幂等创建测试。
- [ ] **Step 2–3**: 可测项 TDD；文档项直接改。
- [ ] **Step 4**: 全量通过。
- [ ] **Step 5: 提交**：`fix: close audit minors for config, mcp and vectorstore`。

### Task 12: Minor 批量 B（archive / graph / metadata / chat / retention）

**Files:** 审计组 5、12 涉及的类
- Test: 对应测试类

- [ ] **Step 1**: 逐项处置表。**必须包含 F-5-1（Important）**：`expand` 无向与 `expandFromCatalog` 顺 links_to 的差异写入两处 Javadoc，等价性测试改为“除反向 links_to 外等价”的显式断言。
- [ ] **Step 2–4**: TDD → 全量通过。
- [ ] **Step 5: 提交**：`fix: close audit minors for archive, graph, chat and retention`。

### Task 13: Minor 批量 C（app / eval / calibration / 剩余测试）

**Files:** 审计组 13 及其余
- Test: 对应测试类

- [ ] **Step 1**: 逐项处置表。
- [ ] **Step 2–4**: TDD → 全量通过。
- [ ] **Step 5: 提交**：`fix: close audit minors for evaluation and calibration`。

### Task 14: 签名 r6、全量验证与文档回写

**Files:** `rag/chunking/ChunkingSignature.java`、`AGENTS.md`、`README.md`、`README.en.md`、`DEV-MEMORY.md`、`ROADMAP.md`、`docs/v0.0.6/design/limitations.md`、`architecture.md`、`plan.md`、本设计与计划
- Test: `ChunkingSignatureTest`

- [ ] **Step 1**: `versionIsR6` 失败测试 → 升 `VERSION = "v0.0.6-r6"` + 演进注释 → 全量通过。
- [ ] **Step 2**: `mvn -B test`、`mvn -B clean package`。
- [ ] **Step 3**: container-it（Podman socket 确认）。
- [ ] **Step 4**: JVM 双轮冒烟（禁用/启用 Chat；扩展：delete 回执 documentExisted、空根保护、关停续接快照、图查询）。
- [ ] **Step 5**: 文档回写（r6、最终测试数、行为变更、限制、结构说明），提交 `docs: record fifth design optimization results`。
- [ ] **Step 6**: 最终整支复核（独立子代理）+ 必要修复波。
