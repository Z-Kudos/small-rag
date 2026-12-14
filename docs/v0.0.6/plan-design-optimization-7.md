---
title: v0.0.6 设计优化第七轮执行计划（并发、数据安全与契约收口）
status: draft
version: 0.0.6
updated: 2026-12-14
owners: [zjk]
template: docs/templates/plan.md
related: [docs/v0.0.6/design/design-optimization-7.md, DEV-MEMORY.md]
---

# v0.0.6 设计优化第七轮执行计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to execute this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 落地 design-optimization-7.md：7 项 Important、108 项 Minor 逐项处置、签名 r8、全量验证。

**Architecture:** 正确性（T1–T5）→ 切分与后端 Minor（T6–T7）→ 测试质量（T8）→ 其余 Minor（T9）→ 签名 r8 + 验证 + 文档（T10）。每任务 TDD + 独立任务复核；基线 799 单测。

**Tech Stack:** JDK 25、Spring Boot 4.2.0-RC1、Spring AI 2.0.2、Jackson 3、JUnit 5 + AssertJ + Mockito、SQLite、Qdrant、Resilience4j。

**Spec:** `docs/v0.0.6/design/design-optimization-7.md`（权威；审计编号见 workspace `audit/group-N.md`）

## Global Constraints

- JDK 25：`JAVA_HOME=/opt/jdk/jdk25 mvn ...`；基线 **799** 单测全绿。
- 不加依赖；MCP 工具名与参数不变（23/24）；`spring.ai.model.chat=none` 不变。
- `ChunkingSignature.VERSION` 本轮升 `v0.0.6-r8`（Task 10）。
- 不改 `docs/v0.0.3`–`v0.0.5` 与历史轮次文档；不处理未跟踪 `.agents/`、`skills-lock.json`。
- `develop` 提交，Conventional Commits，不 push、不打 tag。
- 每个行为变更对应 design §3.8；新增变更先回写设计。
- 密钥不入文件/日志；错误信息只列 env 名。

## Review Focus

- 数据安全：符号链接源根（Task 5）、归档枚举失败（Task 3）、rebuild 清空后恢复（Task 4）。
- 配置一致性：双 VectorStore 开关（Task 1）。
- 熔断文案：rag_chat 中文提示保留（Task 2）。
- 编辑定位：重复文本不得改错位置（Task 3）。
- 测试不得连真实 Qdrant、不得真空通过（Task 1/8）。
- 签名 r8 一次重切（Task 10）。

---

### Task 1: 配置与后端一致性

**Files:** Modify `config/CommonRagConfig.java`（或合适配置类）、`SqliteVectorStoreConfig`；Test `VectorStoreTypeValidationTest`、`SmallRagApplicationTest`
**Interfaces:** 启动校验 `spring.ai.vectorstore.type` 与 `rag.vector-store.type` 一致（空白视为 `qdrant`），错误点名两个键与 env 名。

- [ ] **Step 1: 写失败测试**：两开关分叉 → 启动失败；一致 → 成功（sqlite/qdrant 各一）。`SmallRagApplicationTest` 显式设置两者并断言上下文后端（不访问真实 Qdrant）。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 最小实现**（配置类 fail-fast 校验；`SmallRagApplicationTest` 属性）。
- [ ] **Step 4: 全量通过**。
- [ ] **Step 5: 提交**：`fix(config): reject divergent vector store switches`。

### Task 2: MCP 提示与回执

**Files:** Modify `mcp/RagChatMcpTools.java`、`mcp/McpToolSupport.java`（按需）；Test `RagChatMcpToolsTest`、`McpToolSupportTest`
- [ ] **Step 1: 写失败测试**：Chat 熔断（`ChatUnavailableException`）→ 返回中文友好提示且不含底层英文根因；snippet Javadoc 长度契约与实现一致（修正文档或实现）。
- [ ] **Step 2–4**: RED → 实现 → 全量通过。
- [ ] **Step 5: 提交**：`fix(mcp): preserve chat breaker message`。

### Task 3: 归档与编辑安全

**Files:** Modify `rag/edit/ChunkEditService.java`、`rag/archive/DocumentArchive.java`、`rag/archive/ArchiveSummaryIndex.java`；Test `ChunkEditServiceTest`、`DocumentArchiveTest`、`ArchiveSummaryIndexTest`
- [ ] **Step 1: 写失败测试**：重复文本场景（上一片段内部含同文）→ 拒绝而不是改错区间；归档目录不可读（权限）→ 抛错且不把空索引落盘、下次可重试。
- [ ] **Step 2–4**: RED → 实现 → 全量通过。
- [ ] **Step 5: 提交**：`fix(archive): fail safely on unreadable archive and ambiguous edit spans`。

### Task 4: rebuild 清空后恢复

**Files:** Modify `rag/RagRebuildRunner.java`、`rag/archive/DocumentArchive.java`（批量签名失效助手）；Test `RagRebuildRunnerTest`
- [ ] **Step 1: 写失败测试**：清空成功后中途失败 → 所有归档签名为 null（下次启动重切）；成功路径签名恢复为当前值。
- [ ] **Step 2–4**: RED → 实现 → 全量通过。
- [ ] **Step 5: 提交**：`fix(rebuild): invalidate signatures after clearing so recovery re-indexes`。

### Task 5: 源目录符号链接根

**Files:** Modify `rag/sources/SourceScanner.java`、`rag/sources/SourceSyncService.java`、`rag/sources/SourceWatcher.java`；Test `SourceScannerTest`、`SourceSyncServiceTest`
- [ ] **Step 1: 写失败测试**：源根是符号链接 → 文件被导入；`delete-missing=true` 时不删除该根文档；坏链接 → 跳过并告警、不删除。
- [ ] **Step 2–4**: RED → 实现（根 `toRealPath()`，watcher 同源）→ 全量通过。
- [ ] **Step 5: 提交**：`fix(sources): resolve symlinked roots instead of silently scanning nothing`。

### Task 6: 切分 Minor 批量（G6/G7）

**Files:** `rag/chunking/*`；Test 对应测试类
- [ ] **Step 1**: 逐项处置表（先核对已被此前任务覆盖项）。
- [ ] **Step 2–3**: TDD 修可测项；文档项直接改。
- [ ] **Step 4**: 全量通过。
- [ ] **Step 5: 提交**：`fix(chunking): close seventh-round chunking minors`。

### Task 7: 向量库后端 Minor 批量（G8）

**Files:** `rag/vectorstore/*`；Test 对应测试类
- [ ] **Step 1**: 逐项处置表（含 numeric point id、分页截断可见性、SQLite heading_path 索引、schema 版本、verifyDimension 等）。
- [ ] **Step 2–3**: TDD 修可测项。
- [ ] **Step 4**: 全量通过。
- [ ] **Step 5: 提交**：`fix(vectorstore): close seventh-round backend minors`。

### Task 8: 测试质量批量

**Files:** 审计报告标注的测试类（G2/G3/G4/G5/G6/G7/G8/G9/G10/G11）
- [ ] **Step 1**: 逐项处置表；每个修正用例写明“哪一行生产改动会让它失败”。
- [ ] **Step 2**: 全量通过。
- [ ] **Step 3: 提交**：`test: make seventh-round audit tests discriminating`。

### Task 9: 其余 Minor 批量（G1/G2/G3/G5/G9/G10/G11）

**Files:** 对应类；Test 对应测试类
- [ ] **Step 1**: 逐项处置表。
- [ ] **Step 2–3**: TDD 修可测项。
- [ ] **Step 4**: 全量通过。
- [ ] **Step 5: 提交**：`fix: close remaining seventh-round audit minors`。

### Task 10: 签名 r8、全量验证与文档回写

**Files:** `rag/chunking/ChunkingSignature.java`、`AGENTS.md`、`README.md`、`README.en.md`、`DEV-MEMORY.md`、`ROADMAP.md`、`docs/v0.0.6/design/limitations.md`、`architecture.md`、`plan.md`、本设计与计划
- [ ] **Step 1**: `versionIsR8` 失败测试 → 升 `v0.0.6-r8` + 演进注释 + AGENTS 同步 → 全量通过。
- [ ] **Step 2**: `mvn -B test`、`mvn -B clean package`。
- [ ] **Step 3**: container-it（Podman socket 确认）。
- [ ] **Step 4**: JVM 双轮冒烟（脚本重建于 workspace；扩展：rag_chat 熔断文案、符号链接根、归档不可读、delete 回执字段）。
- [ ] **Step 5**: 文档回写，提交 `docs: record seventh design optimization results`。
- [ ] **Step 6**: 最终整支复核（独立子代理）+ 必要修复波。
