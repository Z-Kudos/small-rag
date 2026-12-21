---
title: v0.0.6 设计优化第三轮：服务层门控、图按需遍历、安全收口与签名 r4
status: done
version: 0.0.6
updated: 2026-12-12
owners: [zjk]
template: docs/templates/design.md
related: [docs/v0.0.6/design/chat.md, docs/v0.0.6/design/design-optimization-2.md, docs/v0.0.6/design/limitations.md, DEV-MEMORY.md]
---

# v0.0.6 设计优化第三轮

## 1. 背景与范围

- 背景：前两轮审计/优化已完成（309 单测全绿，chat 已落地）。本轮处理延期项：W1 门控边界、W2 签名 endpoint、G5-F08 锁内 IO，以及一批安全/正确性收口与图查询性能（用户选定 A+B+C 全做）。
- 目标：
  - **B1（服务层门控）**：单篇写门控从 MCP 边界下沉到服务层入口，内部持锁线程经租约线程绑定放行。
  - **B2（endpoint 入签名）**：`SEMANTIC` 签名追加 Embedding endpoint，签名升 `v0.0.6-r4`。
  - **B3（锁内 IO 移出）**：重建任务状态持久化在任务锁内取快照、锁外写盘。
  - **C（图按需遍历）**：`rag_graph` 改为自种子 BFS 扩展，不再每次全库建图；`rag_graph_export` 保持全量语义。
  - **A（安全收口）**：Chat 会话总字节上限、Chat 调用独立熔断、`CHAT_BASE_URL` 的 `/v1` 启动校验、TTL 防饿死标记、目录导入状态缺失时墓碑、`fitCharsBefore` 代理对钳制、`embedAll` 批大小守卫、`ChunkCatalog` 默认全量扫描方法删除、Qdrant 镜像 digest 钉版、compose 透传 `CHAT_*`。
- 非目标：不改检索排序/MMR/TTL 判定、不改 MCP 工具名与参数、不加依赖、不做流式聊天、图导出保持全量。

## 2. 约束

- JDK 25、Spring Boot 4.2.0-RC1、Spring AI 2.0.2、Jackson 3、单实例、只暴露 18080。
- `develop` 提交，不 push、不打 tag；`docs/v0.0.3`–`v0.0.5` 冻结。
- 签名：本轮升 `v0.0.6-r4`（B2 导致），升级首启全量重切（用户已批准）。

## 3. 设计

### 3.1 B1 服务层门控（租约线程绑定）

- `IndexActivityGuard.Lease` 增加可变 `ownerThread`（volatile）与 `transferToCurrentThread()`：
  - `tryAcquire` 成功时置 `ownerThread = 当前线程`，并登记 `ThreadLocal<Lease> CURRENT`；
  - `release(Lease)` 成功时若 `CURRENT == lease` 则清除 ThreadLocal；
  - `isHeldByCurrentThread()` = `CURRENT.get() != null && CURRENT.get() == holder.lease`（租约仍现役）。
- 门控点（`RagService` 公开写入口 + `ChunkEditService` 写点）：
  - `ingest/update/upsert/delete/reindexDocument/reindex(公开三参)`：入口先 `RagService` 内部 `gateWrite()`——当前线程已持有现役租约则放行；否则 `tryAcquire("service-write:<kind>")`，失败抛 `IllegalStateException("索引活动进行中（<owner>），请稍后重试")`，成功在方法出口释放（try-finally 覆盖整个方法体；复合方法 update/upsert 以入口 1 次获取覆盖 save+reindex）。
  - `ChunkEditService.editChunk/deleteChunk`：实现细节为整体重构——以 `doEdit` 前的门控包住“定位→存档→重切”全程（当前线程已持租约则放行）。
- **移除 MCP 边界门控**：删除 `McpToolSupport.guardedWrite` 与 `RagMcpTools`/`TagMcpTools` 的包裹；7 个工具的拒绝语义由服务层异常经既有 `error(...)` 收敛，消息包含“索引活动进行中”。
- 内部调用保证：
  - `SourceSyncService` 在 `sources` 租约的同一线程调 `upsert/delete` → 放行；
  - `ChunkingReindexRunner` 在 `startup-rechunk` 租约同线程调 `reindex` → 放行；
  - `ReindexTaskService` worker 线程：`execute()` 开头 `lease.transferToCurrentThread()`，`finally` 解绑；submit/restore 线程的租约字段不变；
  - `RetentionCleanupService` 直接用 `VectorStore.delete`（不经门控入口），其并发由自身活动租约串行，行为不变。
- 并发语义：非持锁线程的单篇写快速失败（不变）；持锁线程的嵌套写放行（新增）。

### 3.2 B2 endpoint 入签名（`v0.0.6-r4`）

- `RagProperties.Embedding` 新增 `baseUrl`（env `EMBEDDING_BASE_URL`，回退 `OPENAI_BASE_URL`，缺省 `https://api.openai.com/v1`，与 `spring.ai.openai.base-url` 同源）。
- `ChunkingSignature` 的 `SEMANTIC` 分支追加 `|endpoint=<baseUrl>`；`VERSION = "v0.0.6-r4"`。

### 3.3 B3 锁内 IO 移出

- `Task` 新增 `PersistedTask snapshotForPersist()`（在同步块内构建）；服务层 `persist(task)`：在任务监视器内取快照，释放监视器后 `stateStore.save(...)`。
- `trim()`：在服务监视器内收集待删 id 并摘除内存条目，`stateStore.delete` 移到锁外逐个执行（失败保留待下轮重试的语义改为：内存先行摘除但记入待删清单，失败仅告警——与此前“保留内存条目重试”相比是放宽，需在注释中说明；若要保留重试语义则实现待删清单重试）。

> 修订：保留重试语义——待删 id 收集后先删后端、成功才摘内存（删失败停止本轮 trim，与当前相同），IO 在监视器外执行。

### 3.4 C 图按需遍历

- `ChunkCatalog` 新增：`findByParentId(String parentId)`、`findByHeadingPath(String docId, String headingPath)`（Qdrant：payload 过滤；SQLite：`json_extract(metadata,'$.heading_path')`）。
- `ChunkGraph.expandFromCatalog(catalog, seed, depth, limit)`：
  - 种子解析：`chunk:<pointId>` / 裸 pointId → `findByPointId`；`doc:<id>`/裸 docId → `listChunks(docId)` 取文档节点；`section|<docId>|<heading>`/裸 heading → `findByHeadingPath`（裸 heading 跨文档多命中时取首个文档并记 warning）。
  - BFS 邻接：chunk 节点 → doc（元数据）、section（元数据）、parent（`findByPointId(parentPointUuid)`）；parent 节点 → 子块（`findByParentId`）；doc 节点 → 其全部 chunk（`listChunks(docId)` 上限内）；section 节点 → `findByHeadingPath`；links_to → 目标文档：用 `node.attrs.source_path` 与 chunk `links` 解析（见下）。
  - `links_to` 解析：同一请求内**懒构建** `source_path→docId` 索引（仅当 BFS 遇到含 links 的 chunk 时调用一次 `listChunks(null)` 只取元数据建索引）——文档如实标注该路径仍全量扫描元数据（不含正文节点构建）；其余扩展路径不再全库建图。
  - 警告（ambiguous/零命中）只统计已访问 chunk。
- `rag_graph` 切换到新方法；`rag_graph_export` 保持全量 `build`（语义即全库导出，文档标注）。
- 旧 `expand(build, ...)` 与 `resolveSeed` 保留供导出/既有测试使用（全量路径）。

### 3.5 A 安全收口

- **Chat 会话字节上限**：每会话累计字符上限（默认 20,000 字符，`rag.chat.max-history-chars`），超出成对丢弃最早问答；单条超限在追加时截断。
- **Chat 调用熔断**：新增 `ChatCallBreaker`（Resilience4j，配置 `rag.chat.breaker.*`；默认与 query-breaker 同值，唯慢调用阈值放宽到 60s——对话生成天然比检索慢，query 为 10s），包住 `chatModel.call`；打开抛 `ChatUnavailableException("对话模型暂时不可用")`；配置关闭时直通。
- **`CHAT_BASE_URL` 校验**：`Chat.validate()` 增查必须包含 `/v1`（与 Embedding 同口径）。
- **TTL 防饿死（R3）**：`delete-archive=false` 时，向量删除成功后以 `markMetadata(docId, "_retention_vectors_deleted_at", now)` 在归档中打标记（保留原 `updatedAt`）；判定过期时“标记存在且归档 `updatedAt` ≤ 标记时间”才跳过计数（扫描数仍计入 scanned），重新入库刷新 `updatedAt` 后自动失效；标记键在 `RagService.baseMetadata` 过滤不入向量 payload。`DocumentArchive` 新增 `markMetadata`（读-改-写单篇，不改 updatedAt/签名）。
- **目录导入墓碑（状态缺失）**：`removeFromState` 在状态缺失时扫描已配置源根（文件指纹照 `documentIdFor(label, file)` 反查匹配文档 id），命中即以该文件指纹写墓碑；无命中只告警。
- **`fitCharsBefore` 钳制**：入口 `endIndex` 落点修正到 code point 边界（若指向低代理字符且前一字符为高代理，`endIndex--`）。
- **`embedAll` 守卫**：`batchSize < 1` 抛 `IllegalArgumentException`。
- **`ChunkCatalog` 默认方法删除**：`findByPointId` 改为抽象方法；测试 lambda 改匿名类实现两方法。
- **Qdrant digest 钉版**：Dockerfile/compose/CI 默认 `QDRANT_IMAGE` 的 `:latest` 改为已拉取 digest（`sha256:8429213d813aadfb69405529ed613147837a092610f25f73624403b5bc929182`，形式 `docker.io/qdrant/qdrant@sha256:<digest>`），并加注释“升级时更新 digest”；`.env` 镜像站覆盖保持原样不钉。（已被 §7 裁决取代：最终钉版 digest 为 `sha256:688a…3649`，此处保留历史记录。）
- **compose 透传**：`compose.yaml` environment 增加 `CHAT_*` 五项（默认与 yml 一致）。

## 4. 影响面

| 维度 | 影响 |
| --- | --- |
| 数据 | B2 签名变更 → 升级首启全量重切；TTL 标记新增归档元数据键（无害）；其余无格式变化 |
| 接口 | MCP 工具名/参数不变；写拒绝错误文案由同源服务层异常产生（格式不变） |
| 并发 | 服务层嵌套写在持锁线程放行；其余快速失败不变 |
| 运维 | 镜像基底 digest 钉版；compose 新增可选透传项 |

## 5. 验证

- 单测：租约线程绑定/传递、服务层门控（拒绝/同线程放行/嵌套）、图 BFS 等价（新旧路径同种子结果一致或合理子集断言）、Chat 字节上限/熔断/校验、TTL 防饿死、墓碑、钳制、守卫、catalog 双后端新查询；
- `mvn test`、`mvn clean package`、`mvn verify -Pcontainer-it`；
- JVM 冒烟：禁用轮 23 工具 + 启用轮 `rag_chat`（Ollama qwen2.5:0.5b 已就绪）+ 图查询冒烟（种子扩展不全库）；
- 变更文件逐文件精读复核。

## 6. 回滚

- 回退到 `d4b9414`。签名回退再次触发全量重切（交替），归档兜底。

## 7. Builder-check 裁决（2026-12-12）

- **租约移交判定**：`isHeldByCurrentThread()` = `CURRENT.get() == holder.lease && lease.ownerThread == 当前线程`（ownerThread 随 `transferToCurrentThread()` 更新）。submit 线程在 worker 转交后即使 ThreadLocal 仍指向同一租约，也因 ownerThread≠自身而判定未持有，无需 detach API；worker 退出时解绑自身 ThreadLocal 并按令牌释放。
- **Qdrant 钉版**：完整 digest `sha256:688a2aad51c5d5321b475f797ba54d706c712988b80a20d4a56bc70b321f3649`（2026-12-12 本机 `podman images` 复核的 `docker.io/qdrant/qdrant:latest` 映像 digest；latest 可变，构建时若拉取失败以该 digest 为准并报告），形式 `docker.io/qdrant/qdrant@sha256:<digest>`；范围 = Dockerfile ARG、compose build arg、publish-image 与 CIPipeline 默认值；`.env` 镜像站覆盖不钉。
- **TTL 标记失效**：跳过已删判定 = 标记存在 **且** 归档 `updatedAt` ≤ 标记时间（标记值即写入时刻）；重新入库（save/markIndexed 刷新 updatedAt）自动失效；标记键同步在 `RagService.baseMetadata` 中过滤，不进入向量 payload。
