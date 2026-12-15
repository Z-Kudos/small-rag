---
title: v0.0.6 设计优化第八轮执行计划（崩溃安全、切分契约与结构收口）
status: draft
version: 0.0.6
updated: 2026-12-15
owners: [zjk]
template: docs/templates/plan.md
related: [docs/v0.0.6/design/design-optimization-8.md, DEV-MEMORY.md]
---

# v0.0.6 设计优化第八轮执行计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to execute this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 落地 design-optimization-8.md：8 项 Important、101 项 Minor 逐项处置、ChunkGraph 拆分、签名 r9、全量验证。

**Architecture:** 正确性（T1–T3）→ 结构（T4）→ 并发/状态（T5）→ 测试质量（T6）→ Minor 批量（T7）→ 签名 r9 + 验证 + 文档（T8）。每任务 TDD + 独立任务复核；基线 921 单测。

**Tech Stack:** JDK 25、Spring Boot 4.2.0-RC1、Spring AI 2.0.2、Jackson 3、JUnit 5 + AssertJ + Mockito、SQLite、Qdrant、Resilience4j。

**Spec:** `docs/v0.0.6/design/design-optimization-8.md`

## Global Constraints

- JDK 25：`JAVA_HOME=/opt/jdk/jdk25 mvn ...`；基线 **921** 单测全绿。
- 不加依赖；MCP 工具名与参数不变（23/24）；`spring.ai.model.chat=none` 不变。
- `ChunkingSignature.VERSION` 本轮升 `v0.0.6-r9`（Task 8）。
- 不改 `docs/v0.0.3`–`v0.0.5` 与历史轮次文档；不处理未跟踪 `.agents/`、`skills-lock.json`。
- `develop` 提交，Conventional Commits，不 push、不打 tag（除非用户要求）。
- 每个行为变更对应 design §3.8；新增变更先回写设计。
- 密钥不入文件/日志；错误信息只列 env 名。

## Review Focus

- 崩溃窗口：删除预复位失败不删向量、删除后异常签名仍为 null（Task 2）。
- 撤销分支同样复位签名（Task 2）。
- submit/shutdown 竞态（Task 5）。
- 重复/嵌套源根拒绝且不删除文档（Task 5）。
- 图导出截断后子图有边可用（Task 1）。
- 切分契约：fitCharsBefore 不改、调用方保证上限；frontmatter 已知键（Task 3）。
- ChunkGraph 拆分行为不变（Task 4）。
- 签名 r9 一次重切（Task 8）。

---

### Task 1: MCP 异常与图导出

**Files:** Modify `mcp/RagChatMcpTools.java`、`mcp/RagGraphTools.java`、`rag/graph/ChunkGraph.java`（导出辅助）；Test `RagChatMcpToolsTest`、`RagGraphToolsTest`
- [ ] **Step 1: 写失败测试**：rag_chat 检索熔断（`QueryUnavailableException`）→ 中文提示且不含英文根因；节点数 > limit 的图导出 → 含边且节点数 ≤ limit。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 实现**：捕获 `QueryUnavailableException`；导出改为边驱动截断（见设计 §3.2 #4）。
- [ ] **Step 4: 全量通过**。
- [ ] **Step 5: 提交**：`fix(mcp): preserve breaker messages and usable graph exports`。

### Task 2: 删除与重建的崩溃安全

**Files:** Modify `rag/RagService.java`、`rag/RagRebuildRunner.java`；Test `RagServiceTest`、`RagRebuildRunnerTest`
- [ ] **Step 1: 写失败测试**：删除时向量删除后抛异常 → 归档签名为 null（启动会重切）；预复位失败 → 向量未删除、deleted=false、archiveStatus=failed；重建被撤销 → 该文档签名为 null。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 实现**（设计 §3.2 #1-#2 与 §7）。
- [ ] **Step 4: 全量通过**。
- [ ] **Step 5: 提交**：`fix(rag): make delete and revoke crash-safe`。

### Task 3: 切分契约

**Files:** Modify `rag/chunking/MarkdownChunker.java`、`rag/chunking/MarkdownDocumentParser.java`、`rag/chunking/TextWeights.java`（Javadoc）；Test `MarkdownChunkerTest`、`MarkdownDocumentParserTest`
- [ ] **Step 1: 写失败测试**：overlap 回退不足时块不超过 maxChars；`---\nNote: 正文\n---` 正文保留；`---\ntitle: X\n---` 仍为 frontmatter。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 实现**（设计 §3.3 #5-#6 与 §7）。
- [ ] **Step 4: 全量通过**。
- [ ] **Step 5: 提交**：`fix(chunking): bound overlap tails and refine frontmatter heuristic`。

### Task 4: ChunkGraph 拆分

**Files:** Create `rag/graph/ChunkGraphBuilder.java`、`FullGraphExpander.java`、`OnDemandGraphExpander.java`；Modify `rag/graph/ChunkGraph.java`；Test 迁移 `ChunkGraphTest`
- [ ] **Step 1**: 基线确认。
- [ ] **Step 2**: 按设计 §3.4 搬移；公开 API 与语义不变；测试迁移不改断言。
- [ ] **Step 3**: 全量确认不变。
- [ ] **Step 4: 提交**：`refactor(graph): split graph building and expansion`。

### Task 5: 并发与状态

**Files:** Modify `rag/reindex/ReindexTaskService.java`、`rag/sources/SourceScanner.java`（resolved roots）、`rag/vectorstore/SqliteVectorStore.java`、`rag/vectorstore/SqliteSupport.java`；Test 对应测试类
- [ ] **Step 1: 写失败测试**：submit 与 shutdown 并发 → 关停后无新 worker；同目录/嵌套双 label → 同步失败且文档不删；SQLite 库内维度与 backend_meta 不一致 → 启动失败。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 实现**（设计 §3.2 #3、§3.6 的 F-10-5/F-8-1；F-9-2 只记录）。
- [ ] **Step 4: 全量通过**。
- [ ] **Step 5: 提交**：`fix: close submit, duplicate-root and dimension races`。

### Task 6: 测试质量批量

**Files:** 审计标注的测试类（G2/G3/G4/G5/G6/G7/G8/G9/G10/G11）
- [ ] **Step 1**: 逐项处置表；每个修正用例写明“哪一行生产改动会让它失败”。
- [ ] **Step 2**: 全量通过。
- [ ] **Step 3: 提交**：`test: make eighth-round audit tests discriminating`。

### Task 7: Minor 批量

**Files:** 对应类；Test 对应测试类
- [ ] **Step 1**: 逐项处置 101 项 Minor（修复 / 已修 / 不改 + 允许理由）。
- [ ] **Step 2**: TDD 修可测项。
- [ ] **Step 3**: 全量通过。
- [ ] **Step 4: 提交**：`fix: close eighth-round audit minors`。

### Task 8: 签名 r9、全量验证与文档回写

**Files:** `rag/chunking/ChunkingSignature.java`、`AGENTS.md`、`README.md`、`README.en.md`、`DEV-MEMORY.md`、`ROADMAP.md`、`docs/v0.0.6/design/limitations.md`、`architecture.md`、`plan.md`、本设计与计划
- [ ] **Step 1**: `versionIsR9` → 升 `v0.0.6-r9` + 演进注释 + AGENTS 同步 → 全量通过。
- [ ] **Step 2**: `mvn -B test`、`mvn -B clean package`。
- [ ] **Step 3**: container-it。
- [ ] **Step 4**: JVM 双轮冒烟（重建脚本；扩展：frontmatter 正文保留、图导出、删除恢复）。
- [ ] **Step 5**: 文档回写，提交 `docs: record eighth design optimization results`。
- [ ] **Step 6**: 最终整支复核 + 必要修复波。
