---
title: v0.0.6 设计优化第六轮执行计划（美化审计收口）
status: draft
version: 0.0.6
updated: 2026-12-14
owners: [zjk]
template: docs/templates/plan.md
related: [docs/v0.0.6/design/design-optimization-6.md, DEV-MEMORY.md]
---

# v0.0.6 设计优化第六轮执行计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to execute this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 落地 design-optimization-6.md：9 项 Important、174 项 Minor 逐项处置、单一来源/对称性、测试质量、签名 r7、全量验证。

**Architecture:** 顺序：重要缺陷（T1–T4）→ 测试质量（T5）→ 单一来源（T6）→ Minor 批量（T7–T9）→ 签名 r7 + 验证 + 文档（T10）。每任务 TDD + 独立任务复核；基线 711 单测。

**Tech Stack:** JDK 25、Spring Boot 4.2.0-RC1、Spring AI 2.0.2、Jackson 3、JUnit 5 + AssertJ + Mockito、SQLite、Qdrant、Resilience4j。

**Spec:** `docs/v0.0.6/design/design-optimization-6.md`（权威；审计编号见 workspace `audit/group-N.md`）

## Global Constraints

- JDK 25：`JAVA_HOME=/opt/jdk/jdk25 mvn ...`；基线 **711** 单测全绿。
- 不加依赖；MCP 工具名与参数不变（23/24）；`spring.ai.model.chat=none` 不变。
- `ChunkingSignature.VERSION` 本轮升 `v0.0.6-r7`（Task 10）。
- 不改 `docs/v0.0.3`–`v0.0.5` 与历史轮次文档；不处理未跟踪 `.agents/`、`skills-lock.json`。
- `develop` 提交，Conventional Commits，不 push、不打 tag。
- 每个行为变更对应 design §3.9；新增变更先回写设计。
- 密钥不入文件/日志；错误信息只列 env 名。

## Review Focus

- 删除语义一致性：归档失败 → 文档保留并重入库、回执 deleted=false（Task 1）。
- 并发：TagService 租约、ArchiveSummaryIndex loaded 置位时机、关停快照优先级（Task 2/4）。
- 切分一致性：有效配置单一来源、连续标题文本进向量（Task 3）。
- 测试必须能区分：每个新增/修正用例写明“哪一行生产改动会让它失败”（Task 5）。
- 签名 r7 一次重切（Task 10）。

---

### Task 1: 删除语义与查询文案

**Files:** Modify `rag/RagService.java`、`rag/archive/DocumentArchive.java`、`mcp/RagSourceTools.java`、`mcp/RagRetrievalTools.java`；Test `RagServiceTest`、`RagSourceToolsTest`、`RagRetrievalToolsTest`、`DocumentArchiveTest`

**Interfaces:** `rag_delete` 回执 `deleted = (archiveStatus != FAILED)`；归档删除失败时签名复位 null。

- [ ] **Step 1: 写失败测试**：归档失败 → 回执 deleted=false + archiveStatus=failed；随后 `ChunkingReindexRunner` 选中该文档（签名已复位）；归档 DELETED/NOT_FOUND/DISABLED → deleted=true；rag_query 熔断 → 纯文本含“熔断/暂时不可用”而非底层 cause 文案；墓碑清理失败不回 error（F-2-4）。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 最小实现**（FAILED 时 `archive.save(id, text, metadata, null)` + error 日志；rag_query 先取 `QueryUnavailableException` message；删除回执/墓碑语义按设计）。
- [ ] **Step 4: 全量通过**。
- [ ] **Step 5: 提交**：`fix(rag): make delete failure consistent and preserve breaker messages`。

### Task 2: 标签租约与摘要索引加载

**Files:** Modify `rag/metadata/TagService.java`、`rag/archive/ArchiveSummaryIndex.java`；Test `TagServiceTest`、`ArchiveSummaryIndexTest`

- [ ] **Step 1: 写失败测试**：两线程并发 setTags 不同标签 → 不丢更新（在租约内串行）；ensureLoaded 重建中途异常 → 下次调用重试成功（loaded 仍 false）。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 最小实现**（setTags 全程持 `acquireServiceWrite("set-tags")`；`loaded = true` 移到重建成功后）。
- [ ] **Step 4: 全量通过**。
- [ ] **Step 5: 提交**：`fix: serialize tag writes and retry partial index loads`。

### Task 3: 切分配置单一来源与连续标题

**Files:** Modify `rag/chunking/ChunkingService.java`、`rag/chunking/ChunkingSignature.java`、`rag/chunking/MarkdownDocumentParser.java`、`rag/chunking/MarkdownChunker.java`；Test `ChunkingSignatureTest`、`MarkdownChunkerTest`、`ChunkingServiceTest`

- [ ] **Step 1: 写失败测试**：显式默认值与 null 默认值签名相同（strategy/semantic max/heading separator）；`# 项目 A\n## 子项\n正文` 的片段文本含“项目 A”。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 最小实现**（有效配置统一到一个静态来源；标题-only section 的标题文本并入后续块文本或前置）。
- [ ] **Step 4: 全量通过**。
- [ ] **Step 5: 提交**：`fix(chunking): single-source effective config and keep ancestor headings`。

### Task 4: 关停快照优先级与重建生命周期

**Files:** Modify `rag/reindex/ReindexTask.java`、`rag/reindex/ReindexTaskService.java`；Test `ReindexTaskServiceTest`

- [ ] **Step 1: 写失败测试**：关停挂起后 worker 因中断 failed/aborted → 持久化快照仍为 interrupted（含已完成 id）；worker 真正 completed → 保留 completed 快照；resume 与 shutdown 互斥（不再启动孤儿 worker）。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 最小实现**（终态覆盖规则：completed 总是优先；suspendedForRestart 时 failed/aborted 不覆盖 interrupted；shutdown 与 resume 共享任务监视器判定的状态）。
- [ ] **Step 4: 全量通过**。
- [ ] **Step 5: 提交**：`fix(reindex): keep resumable snapshot across shutdown races`。

### Task 5: 测试质量批量

**Files:** 各组测试类（G1–G11 报告中的测试类 Minor）：`RagSearchServiceTest`（过滤器结构断言：op=AND、子树类型）、`SmallRagApplicationSqliteTest`（`spring.ai.vectorstore.type=sqlite` + 断言后端类型）、`RagRebuildRunnerTest`/`RagServiceTest` fixture 助手、`SqliteReindexStateBackendTest` 真空排序测试、`releaseRunning` 反射测试替换为真实 CAS 行为、`EvalMetrics` 命名等
- Test: 同上

- [ ] **Step 1**: 逐项处置表（修正 / 不改 + 理由）；每个修正用例写明会让它失败的生产改动。
- [ ] **Step 2**: 全量通过。
- [ ] **Step 3: 提交**：`test: make sixth-round audit tests discriminating`。

### Task 6: 单一来源与对称性

**Files:** Modify `config/ChatConfig.java`、`config/EmbeddingConfig.java`（新建 `config/OpenAiHttpTimeouts.java`）、`rag/vectorstore/Qdrant*.java`（分页 helper）、`rag/vectorstore/Sqlite*.java`（数值归一）、`mcp/McpToolSupport.java`、`rag/graph/ChunkGraph.java`、`rag/edit/ChunkEditService.java`（TextTruncation 统一）、`config/OpenAiEndpoint.java`、`rag/eval/EvalMetrics.java`；Test 对应测试类

- [ ] **Step 1: 写失败测试**（数值类型 Long/Double 双后端一致；分页 A→B→A 环中止；snippet 三处一致；EvalMetrics hit@k 命名与 helper）。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 最小实现**。
- [ ] **Step 4: 全量通过**。
- [ ] **Step 5: 提交**：`refactor: single-source timeouts, pagination and truncation helpers`。

### Task 7: Minor 批量 A（组 1/2/8/9）

**Files:** 审计组 1/2/8/9 涉及的类；Test 对应测试类

- [ ] **Step 1**: 逐项处置表（先核对已被 T1–T6 覆盖的条目）。
- [ ] **Step 2–3**: TDD 修可测项；文档项直接改。
- [ ] **Step 4**: 全量通过。
- [ ] **Step 5: 提交**：`fix: close sixth-round audit minors for config, mcp and vectorstore`。

### Task 8: Minor 批量 B（组 5/10/11）

**Files:** 审计组 5/10/11 涉及的类；Test 对应测试类

- [ ] **Step 1**: 逐项处置表。
- [ ] **Step 2–4**: TDD → 全量通过。
- [ ] **Step 5: 提交**：`fix: close sixth-round audit minors for archive, sources and evaluation`。

### Task 9: Minor 批量 C（组 3/4/6/7）

**Files:** 审计组 3/4/6/7 涉及的类；Test 对应测试类

- [ ] **Step 1**: 逐项处置表。
- [ ] **Step 2–4**: TDD → 全量通过（切分输出变化由 Task 10 升签名覆盖）。
- [ ] **Step 5: 提交**：`fix: close sixth-round audit minors for rag core and chunking`。

### Task 10: 签名 r7、全量验证与文档回写

**Files:** `rag/chunking/ChunkingSignature.java`、`AGENTS.md`、`README.md`、`README.en.md`、`DEV-MEMORY.md`、`ROADMAP.md`、`docs/v0.0.6/design/limitations.md`、`architecture.md`、`plan.md`、本设计与计划

- [ ] **Step 1**: `versionIsR7` 失败测试 → 升 `v0.0.6-r7` + 演进注释 → 全量通过。
- [ ] **Step 2**: `mvn -B test`、`mvn -B clean package`。
- [ ] **Step 3**: container-it（Podman socket 先确认）。
- [ ] **Step 4**: JVM 双轮冒烟（禁/启 Chat；脚本重建于 workspace；扩展：rag_query 熔断文案、连续标题向量文本、rag_delete 回执字段）。
- [ ] **Step 5**: 文档回写（r7、最终测试数、行为变更、限制、结构说明），提交 `docs: record sixth design optimization results`。
- [ ] **Step 6**: 最终整支复核（独立子代理）+ 必要修复波。
