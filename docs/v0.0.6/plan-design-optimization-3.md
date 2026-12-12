---
title: v0.0.6 设计优化第三轮执行计划（服务层门控 / 图按需遍历 / 安全收口 / 签名 r4）
status: implementing
version: 0.0.6
updated: 2026-12-12
owners: [zjk]
template: docs/templates/plan.md
related: [docs/v0.0.6/design/design-optimization-3.md, docs/v0.0.6/plan.md, DEV-MEMORY.md]
---

# v0.0.6 设计优化第三轮执行计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to execute this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 落地 design-optimization-3.md：服务层写门控（租约线程绑定）、endpoint 入签名升 r4、锁内 IO 移出、图按需 BFS、安全收口九项。

**Architecture:** 每任务 TDD；顺序 T1(门控)→T2(图)→T3(endpoint 签名)→T4(安全收口)→T5(验证+回写)，T4 与 T3 无接口依赖可并行准备但串行提交。

**Tech Stack:** JDK 25、Spring Boot 4.2.0-RC1、Spring AI 2.0.2、Jackson 3、JUnit 5 + AssertJ + Mockito、SQLite、Qdrant。

**Spec:** `docs/v0.0.6/design/design-optimization-3.md`（含 §7 裁决）

## Global Constraints

- `pom.xml` `0.0.6`、MCP 工具名与参数不变、`spring.ai.model.chat=none` 不变；本轮 `ChunkingSignature.VERSION = "v0.0.6-r4"`。
- 不加依赖、不改 `docs/v0.0.3`–`v0.0.5`、不处理未跟踪 `.agents/`、`skills-lock.json`。
- `develop` 提交，Conventional Commits，不 push、不打 tag；基线 309 单测全绿（`JAVA_HOME=/opt/jdk/jdk25 mvn test`）。
- 金额/摘要类边界用字面值断言；密钥不入任何文件/日志；错误信息只列 env 名。

## Review Focus

- 线程复用场景：submit 线程在 worker 转交后不得被判为持锁者（T1 须有此测试）。
- 图 BFS：limit 截断时不得 panic；种子不存在返回既有错误形态；links 路径懒建索引只建一次。
- TTL 标记：重新入库后不得被永久跳过（updatedAt 比较）。
- Chat 熔断打开时 `rag_chat` 快速失败且不调用模型；会话总字节超限成对淘汰。
- 签名 r4：默认配置下旧归档确因新签名而重切（SEMANTIC 分支 endpoint 变化改变签名）。

---

### Task 1: 服务层门控 + 租约线程绑定

**Files:**
- Modify: `rag/IndexActivityGuard.java`（`Lease.ownerThread` volatile、`transferToCurrentThread()`、`clearCurrentThreadLease()`、`isHeldByCurrentThread()`）
- Modify: `rag/RagService.java`（入口 `ingest/update/upsert/delete/reindexDocument/reindex(3参)` 先 `gateWrite(kind)`，异常 `IllegalStateException("索引活动进行中（<owner>），请稍后重试")`；`baseMetadata` 过滤 TTL 标记键）
- Modify: `rag/edit/ChunkEditService.java`（`editChunk/deleteChunk/doEdit` 入口门控）
- Modify: `rag/reindex/ReindexTaskService.java`（worker `execute` 开头 `lease.transferToCurrentThread()`，finally `clearCurrentThreadLease()`）
- Modify: `mcp/McpToolSupport.java`（删除 `guardedWrite`）、`mcp/RagMcpTools.java`、`mcp/TagMcpTools.java`（去掉门控包裹，恢复直调）
- Test: `IndexActivityGuardTest`（transferred lease：A 获取→B transfer→A 不再 heldByCurrentThread、B 是；release 后 ThreadLocal 清空）、`RagServiceTest`（锁被他线程持有时 ingest/update 拒绝且不触达 vectorStore；持锁线程嵌套 update 放行）、`RagMcpToolsTest`（拒绝文案经 MCP 层仍为“索引活动进行中”）

**Interfaces:**
- Produces: `Lease#transferToCurrentThread()`、`IndexActivityGuard#clearCurrentThreadLease()`、`isHeldByCurrentThread(): boolean`。
- Consumes: Task 1 自身（`tryAcquire` 自动登记 ThreadLocal 并设置 ownerThread=当前线程）。

- [ ] **Step 1: 写失败测试**（transferred lease 不误判原线程；RagService 门控拒绝/放行两例；MCP 层拒绝文案）。
- [ ] **Step 2: 运行确认失败**：`mvn test -Dtest=IndexActivityGuardTest,RagServiceTest,RagMcpToolsTest`。
- [ ] **Step 3: 最小实现**（按 Files 清单；`gateWrite` 为 RagService 私有助手：已持现役租约放行，否则 `tryAcquire("service-write:" + kind)` 失败抛异常，成功由调用方 finally 释放；`ChunkEditService` 同法但 kind=`edit-chunk`/`delete-chunk`；worker transfer 在 `execute()` try-with-resources 之前、finally 解绑）。
- [ ] **Step 4: 运行确认通过**（目标 + 全量）。
- [ ] **Step 5: 提交**：`feat(rag): gate single-document writes at service layer with lease thread binding`。

### Task 2: 图按需 BFS（`ChunkGraph.expandFromCatalog`）

**Files:**
- Modify: `rag/vectorstore/ChunkCatalog.java`（新增 `findByParentId`、`findByHeadingPath` 抽象方法，删除 `findByPointId` 默认实现改为抽象）
- Modify: `rag/vectorstore/QdrantChunkCatalog.java`、`rag/vectorstore/SqliteChunkCatalog.java`
- Modify: `rag/graph/ChunkGraph.java`（新增 `expandFromCatalog`；旧 build/expand 保留）
- Modify: `mcp/RagMcpTools.java`（`rag_graph` 改走新方法）
- Test: `ChunkGraphTest`、`ChunkEditServiceTest`（lambda→匿名类补 findByPointId/findByParentId/findByHeadingPath）、`SqliteVectorStoreTest`/`QdrantDocumentPointsPortTest` 同包新增 catalog 用例（目录 `rag/vectorstore/` 下新建 `ChunkCatalogTest.java` 覆盖双后端）

**Interfaces:**
- Produces: `ChunkGraph.expandFromCatalog(ChunkCatalog, String seed, int depth, int limit): Optional<BuildResult>`；`ChunkCatalog#findByParentId(String): List<ChunkSummary>`、`#findByHeadingPath(String docId, String headingPath): List<ChunkSummary>`、抽象 `#findByPointId(String): Optional<ChunkSummary>`。
- Consumes: 既有 `listChunks(docId)`、`PointIds.parentPointUuid`。

- [ ] **Step 1: 写失败测试**
  - `ChunkGraphTest#expandFromCatalogMatchesFullBuildForDocumentSeed`：sample 数据上 doc 种子 depth=2 结果节点集等于旧 `expand(build(...))` 的节点集（links 边允许缺失时断言 contains/section/parent_of 等价，links_to 单独断言存在）。
  - `ChunkGraphTest#expandFromCatalogRejectsUnknownSeed`：不存在的 pointId → Optional.empty。
  - `ChunkCatalogTest`：双后端 `findByParentId`/`findByHeadingPath`/`findByPointId` 基本行为。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 最小实现**：按设计 §3.4；BFS 队列（节点 id，depth），visited 保序；links 索引懒建（`Supplier<Map<String,String>>` 首次需要时建）；`rag_graph_export` 不动；`rag_graph` 改调新方法（错误形态不变）。
- [ ] **Step 4: 运行确认通过**。
- [ ] **Step 5: 提交**：`perf(graph): expand seeds on demand instead of building the whole graph`。

### Task 3: endpoint 入签名（r4）+ 锁内 IO 移出

**Files:**
- Modify: `config/RagProperties.java`（`Embedding.baseUrl`）、`application.yml`（`rag.embedding.base-url` 同源 env、注释）
- Modify: `rag/chunking/ChunkingSignature.java`（`VERSION = "v0.0.6-r4"`、SEMANTIC 追加 `|endpoint=`、演进注释）
- Modify: `rag/reindex/ReindexTaskService.java`（`snapshotForPersist()` 快照内取、锁外 save；`trim()` 收集待删 id 后锁外逐个删、成功才摘内存）
- Test: `ChunkingSignatureTest`（endpoint 变化改签名、r4 字面值）、`ReindexTaskServiceTest`（既有续接用例保持绿；新增“锁外落盘不改变终态快照”由既有断言锁定即可，不另加用例）

- [ ] **Step 1: 写失败测试**：`semanticSignatureIncludesEndpoint`（同模型异 endpoint 签名不等）；`versionIsR4`。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 最小实现**（按 Files；`trim` 重试语义：删后端失败则保留内存条目并停止本轮）。
- [ ] **Step 4: 运行确认通过**。
- [ ] **Step 5: 提交**：`feat(chunking): include embedding endpoint in semantic signature (v0.0.6-r4)` + `refactor(reindex): persist state outside the task monitor`（可一笔或两笔，报告说明）。

### Task 4: 安全收口九项

**Files:**
- Modify: `rag/chat/ChatService.java`（会话字节上限 `rag.chat.max-history-chars` 默认 20000、单条截断 4000；`ChatCallBreaker` 调用）、新建 `rag/chat/ChatCallBreaker.java`、`config/RagProperties.java`（`Chat.maxHistoryChars`、`Chat.breaker.*` 嵌套）、`application.yml`
- Modify: `rag/retention/RetentionCleanupService.java` + `rag/archive/DocumentArchive.java`（`markMetadata` 保留 updatedAt）
- Modify: `rag/sources/SourceSyncService.java`（状态缺失墓碑：扫描源根按 `documentIdFor` 反查写墓碑）
- Modify: `rag/chunking/TextWeights.java`（`fitCharsBefore` 入口钳制代理对中间 endIndex）
- Modify: `rag/chunking/SemanticTextChunker.java`（`embedAll` batchSize<1 抛 IllegalArgumentException）
- Modify: `Dockerfile`、`compose.yaml`、`.github/workflows/publish-image.yml`、`.workflow/CIPipeline.yml`（QDRANT_IMAGE digest 钉版）、`compose.yaml`（CHAT_* 透传五项）
- Test: `ChatServiceTest`（字节淘汰、熔断打开快速失败、base-url 无 /v1 校验在 `ChatConfigTest`）、`RetentionCleanupServiceTest`（标记后重复扫描不计数、reindex 刷新后重新计数）、`SourceSyncServiceTest`（状态文件删除后手动删除再同步不复活）、`TextWeightsTest`（钳制）、`SemanticTextChunkerTest`（ batchSize=0 守卫）

- [ ] **Step 1: 写失败测试**（上述逐项）。
- [ ] **Step 2: 运行确认失败**。
- [ ] **Step 3: 最小实现**（按 Files 与设计 §3.5、§7 TTL 规则；`validate()` 增查 `/v1`）。
- [ ] **Step 4: 运行确认通过**。
- [ ] **Step 5: 提交**：`feat: harden chat, retention and source sync; pin qdrant image by digest`（可拆两笔，报告说明）。

### Task 5: 真实环境验证与文档回写

**Files:** 文档：`AGENTS.md`、`README.md`、`README.en.md`、`DEV-MEMORY.md`、`ROADMAP.md`、`docs/v0.0.6/design/design-optimization-3.md`（status done）、`docs/v0.0.6/design/limitations.md`（W1/W2 状态更新、CH 增补）、`docs/v0.0.6/plan.md`（计数与签名 r4）。

- [ ] **Step 1: 全量精读复核**（变更文件 + 调用链清单）。
- [ ] **Step 2: 单测与打包**：`mvn test`、`mvn clean package`。
- [ ] **Step 3: 容器 E2E**：`mvn verify -Pcontainer-it`（socket 可用时）。
- [ ] **Step 4: 双轮冒烟**：禁用轮（23 工具 + 16/17 断言）与启用轮（24 工具 + rag_chat grounded + 图种子冒烟），复用 workspace 的 `smoke.py` 并扩展图断言（脚本只留 workspace 不入仓）。
- [ ] **Step 5: 文档回写与提交**：`docs: record third design optimization results`。
