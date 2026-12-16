---
title: v0.0.6 设计优化第九轮执行计划（精简、安全与逻辑收口）
status: draft
version: 0.0.6
updated: 2026-12-16
owners: [zjk]
template: docs/templates/plan.md
related: [docs/v0.0.6/design/design-optimization-9.md, DEV-MEMORY.md]
---

# v0.0.6 设计优化第九轮执行计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to execute this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 落地 design-optimization-9.md：5 项 Important、114 项 Minor 逐项处置、精简与文档收口、签名 r10、全量验证。

**Architecture:** 正确性（T1–T3）→ 精简与测试（T4–T5）→ Minor 批量（T6–T7）→ 文档精简（T8）→ 签名 r10 + 验证 + 最终复核（T9）。每任务 TDD + 独立任务复核；基线 994 单测。

**Tech Stack:** JDK 25、Spring Boot 4.2.0-RC1、Spring AI 2.0.2、Jackson 3、JUnit 5 + AssertJ + Mockito、SQLite、Qdrant。

**Spec:** `docs/v0.0.6/design/design-optimization-9.md`

## Global Constraints

- JDK 25：`JAVA_HOME=/opt/jdk/jdk25 mvn ...`；基线 **994** 单测全绿。
- 不加依赖；MCP 工具名与参数不变（23/24）。
- `ChunkingSignature.VERSION` 本轮升 `v0.0.6-r10`（Task 9）。
- 不改 `docs/v0.0.3`–`v0.0.5` 与历史轮次文档；文档精简只在当前值文档内。
- `develop` 提交，Conventional Commits，不 push、不打 tag（除非用户要求）。
- 每个行为变更对应 design §3.9。
- 子代理一律使用 subq 模型（用户要求）。

## Review Focus

- 不可逆路径：重建“先失效后清空”、归档不可见时预检拒绝、TTL 走崩溃安全删除（Task 1–3）。
- 锁语义：关停不得在 worker 存活时提前释放（Task 3）。
- 精简不得改变行为：每个删除/合并项附理由与测试证据（Task 4）。
- 测试必须能区分（Task 5）。
- 签名 r10 一次重切（Task 9）。

---

### Task 1: 重建清空顺序与失效 fail-closed

**Files:** Modify `rag/RagRebuildRunner.java`、`rag/archive/DocumentArchive.java`、`rag/archive/ArchiveSummaryIndex.java`；Test `RagRebuildRunnerTest`、`DocumentArchiveTest`
- [ ] **Step 1: 写失败测试**：失效签名失败（归档某篇不可写）→ 向量库未被清空、异常上抛；清空成功后崩溃窗口内签名均为 null。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 实现**：`invalidateAllSignatures` 改为 fail-closed（任一失败抛异常）；`RagRebuildRunner` 在预检通过后**先失效签名再清空**。
- [ ] **Step 4: 全量通过**。
- [ ] **Step 5: 提交**：`fix(rebuild): invalidate signatures before clearing and fail closed`。

### Task 2: 归档可见性预检与索引落盘

**Files:** Modify `rag/archive/ArchiveSummaryIndex.java`、`rag/archive/DocumentArchive.java`；Test `ArchiveSummaryIndexTest`、`DocumentArchiveTest`
- [ ] **Step 1: 写失败测试**：归档目录不存在时索引落盘不重建目录；目录为空而摘要非空 → `verifyAllReadable` 返回全部 id（预检拒绝）；`ensureLoaded` 不把“目录 0 文件而内存摘要非空”重建成空索引。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 实现**（设计 §3.2 #2-#3）。
- [ ] **Step 4: 全量通过**。
- [ ] **Step 5: 提交**：`fix(archive): refuse to rebuild an invisible archive into empty`。

### Task 3: 关停锁释放与 TTL 崩溃安全

**Files:** Modify `rag/reindex/ReindexTaskService.java`、`rag/retention/RetentionCleanupService.java`；Test `ReindexTaskServiceLifecycleTest`、`RetentionCleanupServiceTest`
- [ ] **Step 1: 写失败测试**：worker 在 cleanupOrphans 阻塞时关停 → 租约不被提前释放（join 有界/宽限期）；TTL `deleteArchive=true` 归档删除抛异常 → 归档签名为 null（可恢复）。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 实现**（设计 §3.2 #4-#5）。
- [ ] **Step 4: 全量通过**。
- [ ] **Step 5: 提交**：`fix: keep lease until worker exits and make TTL delete crash-safe`。

### Task 4: 精简与卫生批量（代码侧）

**Files:** 各组报告涉及的主代码；Test 对应测试类
- [ ] **Step 1**: 逐项处置表（删除死代码/纯转发、合并重复实现、日志脱敏、SQLite 模式下 Qdrant 属性条件校验、列名白名单复验）。每项附理由与测试证据。
- [ ] **Step 2–3**: TDD 修可测项；纯删除项跑全量确认。
- [ ] **Step 4**: 全量通过。
- [ ] **Step 5: 提交**：`refactor: simplify helpers and close hygiene minors`。

### Task 5: 测试质量批量

**Files:** 审计标注的测试类
- [ ] **Step 1**: 逐项处置表；每个修正用例写明“哪一行生产改动会让它失败”。
- [ ] **Step 2**: 全量通过。
- [ ] **Step 3: 提交**：`test: make ninth-round audit tests discriminating`。

### Task 6: Minor 批量 A（G1/G2/G8）

**Files:** 对应类；Test 对应测试类
- [ ] **Step 1**: 逐项处置表（含 F-8-1 写入路径 id 规范化、F-8-2 不可达分支、F-8-4 countAsync）。
- [ ] **Step 2–3**: TDD 修可测项。
- [ ] **Step 4**: 全量通过。
- [ ] **Step 5: 提交**：`fix: close ninth-round minors for config, mcp and vectorstore`。

### Task 7: Minor 批量 B（G3/G5/G6/G7/G9/G10/G11）

**Files:** 对应类；Test 对应测试类
- [ ] **Step 1**: 逐项处置表（含 F-6-2/3/5、F-7-1 默认分隔符单一来源等）。
- [ ] **Step 2–3**: TDD 修可测项。
- [ ] **Step 4**: 全量通过。
- [ ] **Step 5: 提交**：`fix: close ninth-round minors for rag, chunking and sources`。

### Task 8: 文档精简与回写

**Files:** `README.md`、`README.en.md`、`DEV-MEMORY.md`、`AGENTS.md`、`docs/v0.0.6/` 当前值文档
- [ ] **Step 1**: 找出重复/过时段落（README 与 DEV-MEMORY 之间、DEV-MEMORY 内部、AGENTS 与设计文档之间）。
- [ ] **Step 2**: 精简（删除重复、合并、保留可操作信息），并同步 r10/最终测试数。
- [ ] **Step 3**: 自检：当前值一致、无重复段落、历史文档未动。
- [ ] **Step 4: 提交**：`docs: simplify and record ninth round results`。

### Task 9: 签名 r10、全量验证与最终整支复核

**Files:** `rag/chunking/ChunkingSignature.java` 等
- [ ] **Step 1**: `versionIsR10` → 升 `v0.0.6-r10` + 演进注释 + AGENTS 同步 → 全量通过。
- [ ] **Step 2**: `mvn -B test`、`mvn -B clean package`。
- [ ] **Step 3**: container-it（Podman socket 确认）。
- [ ] **Step 4**: JVM 双轮冒烟（脚本重建于 workspace）。
- [ ] **Step 5**: 文档回写，提交 `docs: record ninth design optimization results`。
- [ ] **Step 6**: 最终整支复核 + 必要修复波。
