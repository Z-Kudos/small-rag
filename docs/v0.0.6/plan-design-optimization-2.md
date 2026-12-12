---
title: v0.0.6 设计优化第二轮执行计划（租约令牌 / 去二次方 / 健壮性 / 权重计量）
status: implementing
version: 0.0.6
updated: 2026-12-12
owners: [zjk]
template: docs/templates/plan.md
related: [docs/v0.0.6/design/design-optimization-2.md, docs/v0.0.6/plan.md, DEV-MEMORY.md]
---

# v0.0.6 设计优化第二轮执行计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to execute this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 落地 design-optimization-2.md 的 7 项：租约令牌、切分/检索去二次方、归档运行期降级、空行组修正、TextChunk 校验、code point 权重（签名 `v0.0.6-r3`）。

**Architecture:** 逐任务 TDD（先失败测试 → 最小实现 → 全量单测 → 提交），子代理实现、主代理逐文件复核、真实环境终验。

**Tech Stack:** JDK 25、Spring Boot 4.2.0-RC1、Spring AI 2.0.2、Jackson 3、JUnit 5 + AssertJ + Mockito、SQLite、Qdrant。

**Spec:** `docs/v0.0.6/design/design-optimization-2.md`（含 §7 裁决）

## Global Constraints

- `pom.xml` `0.0.6`、MCP `name=small-rag`/`version=0.0.6`、`/mcp`、`STREAMABLE`；本轮 `ChunkingSignature.VERSION = "v0.0.6-r3"`。
- 不加依赖、不改 MCP 工具名与参数、不调用 Chat 模型、不改 `docs/v0.0.3`–`v0.0.5`、不处理未跟踪 `.agents/`、`skills-lock.json`。
- `develop` 分支提交，Conventional Commits，不 push、不打 tag。
- 每任务：新测试先失败后通过、`JAVA_HOME=/opt/jdk/jdk25 mvn test` 全量绿（基线 282）。
- 第 2 项（性能）必须输出等价：既有切分/检索测试逐字不变即通过；不得顺手改口径。

## Review Focus

- 租约：过期租约重复释放不得释放新持有者；重建任务锁在 worker/看门狗/宽限/关停间交接时只用字段中的 Lease。
- 性能改造后切分输出必须与改造前逐字一致（既有测试锁定）。
- SQLite top-K 并列分数保持旧稳定排序顺序。
- 归档降级只影响后续操作，当前失败操作必须抛出；不得静默丢数据。
- 权重修正只改变增补平面 CJK 与 Jamo；emoji 等非宽增补码点保持 0.5；旧 BMP 行为不变。

---

### Task 1: 租约令牌（`IndexActivityGuard.Lease`）

**Files:**
- Modify: `src/main/java/com/smallrag/ragmcp/rag/IndexActivityGuard.java`
- Modify: `src/main/java/com/smallrag/ragmcp/mcp/McpToolSupport.java`
- Modify: `src/main/java/com/smallrag/ragmcp/rag/sources/SourceSyncService.java`、`rag/retention/RetentionCleanupService.java`、`rag/reindex/ChunkingReindexRunner.java`、`rag/reindex/ReindexTaskService.java`
- Test: `IndexActivityGuardTest`、`ReindexTaskServiceTest`、`SourceSyncServiceTest`、`RetentionCleanupServiceTest`、`RagMcpToolsTest`、`TagMcpToolsTest`、`ChunkingReindexRunnerTest`（凡用 boolean tryAcquire / release(label) 者）

**Interfaces:**
- Produces: `Optional<Lease> tryAcquire(String label)`（空白返回 empty）；`boolean release(Lease lease)`（token 引用相等才释放，返回是否释放）；`Optional<String> owner()`、`boolean isHeldBy(String label)` 语义不变。`Lease` 为公开静态类（含 `label()`）。
- Consumes: 无。

- [ ] **Step 1: 写失败测试**：`IndexActivityGuardTest#staleLeaseCannotReleaseNewHolder`（获取→释放→同名再获取→旧租约释放返回 false 且新持有者仍在，最后释放新租约）；`#releaseReturnsFalseForForeignLease`；既有用例迁移为 Optional API。
- [ ] **Step 2: 运行确认失败**（新 API 不存在，编译失败即为 RED，记录）。
- [ ] **Step 3: 最小实现**：内部 `AtomicReference<Holder>`（`record Holder(String label, Lease lease)`）；`tryAcquire` 新建 `Lease`（私有 token 对象）CAS 成功后返回；`release(Lease)` 循环 CAS：当前 holder 的 lease 引用相等才清空。调用点改造：`McpToolSupport.guardedWrite` 与三处服务用局部租约 finally 释放；`ReindexTaskService.Task` 持 `Lease lease` 字段，`bindLease/takeLease` 交接，`releaseLock`/`releaseAfterGrace`/`shutdown`/`cancel` 从字段释放；`ensureActivity` 改为“已有租约且 isHeldBy(label) 返回 false，否则获取并绑定返回 true”。
- [ ] **Step 4: 运行确认通过**：目标测试 + `mvn test` 全量绿。
- [ ] **Step 5: 提交**：`refactor(guard): release activity lock by lease token to prevent ABA`。

### Task 2: 去二次方 + SQLite top-K + 归档降级 + 空行组 + TextChunk 校验

**Files:**
- Modify: `rag/chunking/TextWeights.java`（新增免拷贝重载）、`TextChunker.java`、`MarkdownChunker.java`、`SemanticTextChunker.java`
- Modify: `rag/vectorstore/SqliteVectorStore.java`
- Modify: `rag/archive/DocumentArchive.java`
- Modify: `rag/chunking/TextChunk.java`
- Test: `TextChunkerTest`、`MarkdownChunkerTest`、`SemanticTextChunkerTest`、`SqliteVectorStoreTest`、`DocumentArchiveTest`、`TextChunkTest`

**Interfaces:**
- Produces: `TextWeights.fitChars(String text, int from, double maxWeight)`。
- Consumes: Task 1 的 guard API（不直接使用）。

- [ ] **Step 1: 写失败测试**
  - `TextChunkerTest#fitCharsFromOffsetMatchesSubstring`：`fitChars(full, 3, w) == fitChars(full.substring(3), w) + 0` 对若干 w 成立。
  - `MarkdownChunkerTest#oversizedMathBlockWithBlankInnerLinesIsKept`：`"$$\n\n\n$$"`、`maxChars=3` → 结果非空。
  - `SqliteVectorStoreTest#equalScoresKeepInsertionOrder`：写入相似度相等的多行，检索 topK 子集顺序等于旧稳定排序。
  - `DocumentArchiveTest#runtimeUnwritableArchiveDegradesAfterFailure`：构造后把目录设只读，`save` 抛异常且 `isEnabled()` 变 false，再次 `save` 静默降级不再抛；恢复权限后清理。
  - `TextChunkTest#nullTextIsRejected`：`new TextChunk(null, Map.of())` 抛 NPE；空白串允许。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 最小实现**
  - `TextWeights.fitChars(String, int from, double)`；原方法委托。
  - `TextChunker` 以起点索引计量，`advance = Math.max(1, Math.min(to - from, TextWeights.fitChars(normalized, from, step)))`。
  - `MarkdownChunker.SemanticMerge`/`chunkSection` 维护运行权重（add 累加分隔符+块权重，flush 清零），`shouldBreak` 用字段。
  - `SemanticTextChunker.merge` 维护 `currentWeight`；缩写判断改 `endsWith(StringBuilder, String)` 尾比对。
  - `SqliteVectorStore.similaritySearch` 改容量 topK 最小堆（键：score 升序、序号降序），出堆后降序。
  - `DocumentArchive`：`save`/`markIndexed` 的 `write` 失败 → `enabled=false` + 告警 + 重抛；`persistIndex` 保持只告警。类注释与 `limitations.md` 补充“标志保留到重启”。
  - `TextChunk`：`Objects.requireNonNull(text, "text 不能为 null")`。
- [ ] **Step 4: 运行确认通过**：目标测试 + `mvn test` 全量绿（既有切分测试逐字不变）。
- [ ] **Step 5: 提交**：`perf: de-quadratic chunking and sqlite search; degrade archive at runtime; fix blank-line groups`。

### Task 3: code point 权重与签名 `v0.0.6-r3`

**Files:**
- Modify: `rag/chunking/TextWeights.java`、`rag/chunking/ChunkingSignature.java`
- Test: 新建 `TextWeightsTest.java`；`ChunkingSignatureTest`

**Interfaces:**
- Produces: `weight/fitChars/fitCharsBefore` 按 code point 计量（返回 UTF-16 索引）；`VERSION = "v0.0.6-r3"`。

- [ ] **Step 1: 写失败测试**：`TextWeightsTest#supplementaryCjkCountsAsWide`（`weight("\uD840\uDC00")`（U+20000）= 1.0）；`#emojiKeepsSurrogatePairWeight`（`weight("😀")`=0.5）；`#hangulJamoCountsAsWide`（U+1100=1.0）；`#bmpUnchanged`（汉字 1.0、拉丁 0.25）；`#fitCharsRespectsCodePoints`（不切断代理对）。`ChunkingSignatureTest#versionIsR3`（若签名方法可观察版本，可用两个不同 collection 断言无旧字面值——无字面值断言时以 `grep` 证据替代，报告说明）。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 最小实现**：三方法统一 `codePointAt/charCount` 迭代；`isWide(int cp)` 增 `0x20000–0x2FFFD`、`0x30000–0x3FFFD`、`0x1100–0x11FF`；非宽增补码点权重 0.5；`VERSION="v0.0.6-r3"` 并补演进注释。
- [ ] **Step 4: 运行确认通过**：目标 + `mvn test` 全量绿；同步 `AGENTS.md`/`README` 双语/`DEV-MEMORY.md`/`limitations.md` 的 `v0.0.6-r3` 口径。
- [ ] **Step 5: 提交**：`feat(chunking): measure text weights by code point and bump signature to v0.0.6-r3`。

### Task 4: 真实环境验证与最终验收

**Files:** 文档回写：`docs/v0.0.6/design/design-optimization-2.md`（status → done）本计划（勾选）、`DEV-MEMORY.md`、`docs/v0.0.6/plan.md`（如数字变化）。

- [ ] **Step 1: 全量精读复核**：逐文件重读全部变更文件与调用链，清单写报告。
- [ ] **Step 2: 单测与打包**：`mvn test`、`mvn clean package`。
- [ ] **Step 3: 容器 E2E**：`mvn verify -Pcontainer-it`（Podman socket 可用时；否则记录阻塞）。
- [ ] **Step 4: JVM 冒烟**：把 16 断言脚本写入 SDD workspace（按 `audit-verification.md` V4 清单），以 SQLite + Ollama 启动应用复跑。
- [ ] **Step 5: 文档回写与提交**：`docs: record second design optimization results`。
