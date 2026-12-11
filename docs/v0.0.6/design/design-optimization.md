---
title: v0.0.6 设计优化：切分口径、并发与检查点、整洁化
status: done
version: 0.0.6
updated: 2026-12-11
owners: [zjk]
template: docs/templates/design.md
related: [docs/v0.0.6/plan.md, docs/v0.0.6/design/audit-verification.md, docs/v0.0.6/design/limitations.md, DEV-MEMORY.md]
---

# v0.0.6 设计优化：切分口径、并发与检查点、整洁化

## 1. 背景与范围

- 背景：全量审计（`audit-verification.md`）已修复明确缺陷；本轮处理审计记录的设计层延期项与整洁化点，用户已选定 A/B/C 全做。
- 目标：
  - **A** 切分口径：A1 overlap 单位统一为全宽当量；A2 语义切分签名纳入 Embedding 模型身份。
  - **B** 并发与检查点：B1 单篇写在 MCP 边界纳入进程内活动锁；B2 重建检查点写入节流，消除 O(n²) 写放大。
  - **C** 整洁化（零行为变化除 D 类细节）：C1 MCP 三类工具助手收敛；C2 `IndexActivityGuard` 双别名收敛；C3 归档摘要索引指纹内存化；C4 `TextChunk.metadata` 不可变。
- 非目标：不改检索/排序算法、不加依赖、不改 MCP 工具名与参数、不做镜像体积优化、不动已冻结的 `docs/v0.0.3/`–`v0.0.5/`。
- 已接受的代价：**升级后首次启动触发一次全量重切**（签名变更；语料大时耗时久，需低峰期），用户已批准。

## 2. 约束

- `AGENTS.md` 硬约束：JDK 25、Spring Boot 4.2.0-RC1、Spring AI 2.0.2、Jackson 3（`tools.jackson.*`）、单实例单容器、只暴露 18080、MCP 23 工具、不调用 Chat 模型。
- 单实例进程内互斥（`IndexActivityGuard`），不引入分布式锁。
- 工作分支：`develop`（用户明确要求后续任务在 develop 进行；不 push）。

## 3. 设计

### A1 overlap 单位统一（全宽当量）

- 现状：`TextChunker` 按权重推进步长（overlap 为全宽当量），而 `RecursiveTextChunker.merge` 与 `MarkdownChunker.overlapTail` 以原始字符数截尾（拉丁文本实际重叠约 4×）。
- 决策：统一为**全宽当量**（与所有 size 配置一致）。实现：两处尾截取改用 `TextWeights.fitCharsBefore(text, text.length(), overlap)` 取起点后 substring。
- 影响：`recursive` 与 `parent-child`/`semantic`（经 MarkdownChunker）的切分结果变化 → 必须升签名（见 §3.3）。

### A2 语义切分签名纳入 Embedding 模型身份

- 现状：`SEMANTIC` 断点由 Embedding 向量决定，签名却不含模型身份；换同维度模型不触发重切。
- 决策：`RagProperties.Embedding` 新增 `model`（env `EMBEDDING_MODEL`，与 `spring.ai.openai.embedding.model` 同源绑定），`ChunkingSignature` 仅在 `SEMANTIC` 分支追加 `|model=<值>`。
- 理由：三个签名调用点都读同一 `RagProperties`，天然一致；仅语义策略依赖模型，父子/固定/递归不因换模型而改变切分，不纳入以免无谓重切。
- 已知残余：若只覆盖 `spring.ai.openai.embedding.model` 而不设 `EMBEDDING_MODEL`，签名看不到变化——在文档写明“切模型请走 `EMBEDDING_MODEL` 单一来源”。

### A0 签名版本

- 既有约定“签名版本与项目版本同步（v0.0.6）”。本轮在同一项目版本内改变切分口径，若维持 `v0.0.6` 字面值，已跑过 v0.0.6 的实例不会重切。
- 决策：`VERSION = "v0.0.6-r2"`，并修订 `AGENTS.md`/`DEV-MEMORY.md` 表述为“与项目版本同步，同版本内算法变更追加修订后缀（当前 `v0.0.6-r2`）”。

### B1 单篇写纳入活动锁（MCP 边界）

- 现状：`ingest/update/delete/set_tags/chunk 编辑/单篇 reindex` 不参与 `IndexActivityGuard`，与重建/TTL 并发可致归档与向量分叉（审计 F3，limitations W1）。
- 备选：
  1. **MCP 边界门控（选）**：`RagMcpTools`/`TagMcpTools` 注入 `IndexActivityGuard`，对 7 个写工具整体包一层 `mcp-write:<kind>`（共享助手 `McpToolSupport.guardedWrite`）；锁被重建/导入/清理占用时快速失败并提示当前持有者。
  2. `RagService` 内部门控：需给 9 参构造器加第 10 参，改动 30+ 测试构造点；且无法覆盖“归档保存→重切”这类跨方法的复合操作原子性。
  3. 分布式锁：违反单实例约束。
- 选 1 的理由：复合操作（edit = 归档写 + 重切；set_tags = 元数据 + 更新）整体受保护；改动面最小；内部调用（`SourceSyncService`/`ReindexTaskService`/`Retention` 已持锁）直接调用服务而非 MCP 工具，不存在嵌套获取。
- 语义：重建运行期间单篇写**快速失败**（不排队等待），提示“重建/导入/清理进行中，稍后重试”；这是有意的行为变更，更新 limitations W1。
- 修订（复核后裁决）：**不做同线程放行**。曾以 `holder` 线程记录实现放行，但 `ReindexTaskService.submit()` 在 MCP 线程取锁、worker 线程执行，线程复用后会把提交线程误判为持锁者而绕过门控；门控只存在于 MCP 入口，生产无嵌套调用，任何活动持锁时快速失败即为安全语义。`IndexActivityGuard` 保持原语义（仅 `owner` CAS）。

### B2 检查点写入节流

- 现状：每完成一篇就把含全部已完成 id 的整包 JSON 重写（O(n²)，大归档时 payload 达 MB 级）。
- 备选：① 增量行存储（每个已完成文档一行，重启重组）— 修改两个后端 + 读取重组 + 终态清理；② **节流全量快照（选）**：`onDocumentFinished` 每 20 篇或 5 秒才落盘，`onCleared` 与终态始终落盘。
- 选 ② 的理由：一行条件即可，崩溃最多重做 20 篇/5 秒的文档，且重做幂等（确定性 point id，`clearFirst` 已落盘检查点保护）。以 `shortcut:` 注释标注上限。测试以计数后端断言完成 50 篇时落盘次数远小于 50。

### C1 MCP 工具助手收敛

- `RagMcpTools`/`TagMcpTools`/`RetentionMcpTools` 的 `error(ObjectMapper, …)`、`rootMessage(…)`、`snippet(…)` 三份重复实现收敛到同包 `McpToolSupport`（静态、私有构造）。`ChunkEditService`/`ChunkGraph` 的 snippet 属其他包，保留本地。

### C2 IndexActivityGuard 别名收敛

- 删除 `activeOwner()`（与 `owner()` 完全相同），全部调用点改用 `owner()`。

### C3 归档摘要索引指纹内存化

- 现状：每次 `save`/`markIndexed`/`delete` 都 `stat` 全目录文件计算指纹。改为字段 `Map<String,String> fingerprints`：`ensureIndex` 全量计算一次，之后随单篇写/删增量维护，`persistIndex` 直接写入该字段。

### C4 TextChunk 元数据不可变

- 紧凑构造器改为 `Collections.unmodifiableMap(new LinkedHashMap<>(metadata))`（保序、空值转 `Map.of()`），访问器不再暴露可变引用。

## 4. 影响面

| 维度 | 影响 |
| --- | --- |
| 数据 | A 组签名变更 → 升级首启全量重切（归档兜底）；其余无数据格式变化 |
| 接口 | MCP 工具名/参数不变；写工具在索引活动进行中返回 `{"error": …}` 而非并发写入 |
| 并发 | 单篇写与重建/导入/清理互斥（快速失败，任何活动持锁即拒绝，无同线程放行）；内部服务直接调服务 API，不嵌套 MCP 工具 |
| 文档 | AGENTS/DEV-MEMORY/limitations/architecture 同步签名口径、W1、B2 节流上限 |
| 运维 | 大语料升级需低峰期；重建进度检查点最多回退 20 篇/5 秒 |

## 5. 验证

- 单测：A1 中英文 overlap 对照、A2 换模型名签名变化/换策略不变化、B1 锁占用拒绝（含同线程持锁）与释放、B2 落盘计数、C1–C4 行为等价用例；全量 `mvn test`。
- 打包：`mvn clean package`。
- 真实环境：`mvn verify -Pcontainer-it`（Qdrant）；JVM 冒烟（SQLite + Ollama）复跑审计脚本，确认 ingest/search/tags/set_tags/TTL 链在门控后仍通过（单线程调用不触发冲突）。
- 全量精读：变更文件 + 调用链逐文件复核（不由脚本替代）。

## 6. 回滚

- 代码回滚到 `d73f371`（合并提交）。
- 签名回滚会再次触发一次全量重切（旧签名与新签名交替），属可接受成本；向量数据仍由归档重建，不丢原文。
- B1 回滚即恢复并发写行为（风险回到 W1）。

## 7. Builder-check 裁决（2026-12-11）

- **B1 范围**：仅单篇分支门控——`rag_reindex` 不传 documentId 的全量异步分支由 `ReindexTaskService` 自身活动锁串行化，外层不再包裹（避免 `mcp-write:*` 与 worker `reindex:<taskId>` 的同线程所有权冲突）。门控工具确认 7 个：`rag_ingest`、`rag_update`、`rag_delete`、`rag_set_tags`、`rag_edit_chunk`、`rag_delete_chunk`、单篇 `rag_reindex`。
- **冒烟脚本**：复用本轮实测的 `smoke.py`（16 断言，位于会话临时目录），不新增仓库脚本；执行计划引用其断言清单可重建。
- **A2 范围**：签名只含 Embedding 模型名，不含 base-url/endpoint（endpoint 切换多为基础设施迁移，纳入会触发昂贵重切）；作为残余记入 `limitations.md`。
