---
title: v0.0.6 设计优化第五轮：第二轮全量精读审计的结构、契约与数据安全收口
status: done
version: 0.0.6
updated: 2026-12-13
owners: [zjk]
template: docs/templates/design.md
related: [docs/v0.0.6/design/design-optimization-4.md, docs/v0.0.6/plan.md, DEV-MEMORY.md, docs/v0.0.6/design/limitations.md]
---

# v0.0.6 设计优化第五轮

## 1. 背景与范围

- 背景：用户在第四轮之后重申同一要求（文档先行、全量精读不抽样、精修、优良设计模式）。当前 150 个 Java 文件（84 主 + 66 测试）分 13 组由独立审计员逐文件完整阅读，共 **169 条发现：0 Critical / 16 Important / 154 Minor**；主代理已逐条对照源码核实 Important（两处 PARTIAL 已记为防御性修复）。
- 范围：沿用上轮用户裁决的 C（全量）口径：16 项 Important 全部修复；可修 Minor 收口；剩余结构性问题（职责过载、双向耦合、纯转发层、测试替身失真）做设计模式层面的收口。用户已允许改变对外行为，但必须在本设计逐项列出并升签名。
- 第五轮起点：`cd21923`（develop，555 单测全绿）。

## 2. 约束

- JDK 25、Spring Boot 4.2.0-RC1、Spring AI 2.0.2、Jackson 3；不新增依赖。
- MCP 工具名与参数不增不改（23/24）；不引入 Spring Cloud。
- 单机单容器；不 push、不打 tag。
- 历史轮次文档与 `docs/v0.0.3`–`v0.0.5` 不改；文档治理规则同 AGENTS.md。

## 3. 设计要点

### 3.1 工作包与顺序

WP1 正确性/数据安全 → WP2 结构与设计模式 → WP3 契约/文档 Minor → WP4 测试质量 → WP5 性能 → WP6 签名 r6、全量验证与文档回写。审计编号 F-[组]-[序号] 对应 `.superpowers/sdd/design-optimization-5/audit/group-N.md`（执行期间保留）。

### 3.2 WP1 正确性与数据安全（16 项 Important）

| # | 发现 | 裁决 |
| --- | --- | --- |
| 1 | F-3-1 `reindexDocument` 失败不重置归档签名 | 修复：先删后写路径失败时把归档签名置回 null（保存原文 + null 签名），启动自愈会重切；补失败路径测试 |
| 2 | F-9-1 `findPointIds` 未按端口契约短路 | 修复：Qdrant 与 SQLite 生产端口对 null/空白 docId 返回空集（Qdrant 不再靠 NPE 被吞成 empty Optional，SQLite 不再直查库）；`FakeDocumentPointsPort` 同步（WP1 #16）；补双后端契约用例。editChunk 失败路径测试归 WP4（源自第四轮修复，不属 F-9-1） |
| 3 | F-10-3 关停快照覆盖 | 修复：`releaseTerminalMemory` 在 `suspendedForRestart` 时不清理 completed 集合（关停续接需要）；补测试：关停后持久化快照仍含已完成 id |
| 4 | F-10-1 `releaseRunning` 非原子 | 修复：`runningTaskId.compareAndSet(taskId, null)`；返回是否成功 |
| 5 | F-10-2 `cancel` 与 `resume` 竞争 | 修复：interrupted 分支在 `synchronized (task)` 内复查状态；`abandon()` 返回是否真正转终态，只有 true 才 `releaseLock` |
| 6 | F-10-4 trim 被未终态任务永久阻塞 | 修复：跳过非终态条目继续收集（始终保护 `runningTaskId` 与最近一个未完成任务），保留窗口回到上限 |
| 7 | F-12-1 空根保护使合法清空永不清理 | 修复：区分“根目录为空（无任何目录项，疑似挂载失败）→ 跳过并告警”与“根目录有目录项但无候选文件（合法清空）→ 正常删除”；补两例测试 |
| 8 | F-12-2 `syncAsync` 锁忙仍 accepted / 失败无 lastError | 修复：`doSync` 取锁失败时写 `lastError` 并延迟重排一次扫描（accepted=true 因此诚实）；不再静默丢弃 |
| 9 | F-11-1 `loadAll` 读失败静默为空 | 修复：启动恢复阶段带超时重试；仍失败时置 `stateUnreadable=true`，`hasRecoveredTask()` 保守返回 true（跳过自动重切），`rag_task_status` 返回明确错误而非 IDLE |
| 10 | F-6-1 重叠回退落进代理对中间 | 修复：进度守卫与下一块起点都按 code point 前进（`Character.charCount`）；沿用审计复现输入做回归测试 |
| 11 | F-1-1 Qdrant 缺少检索热路径 payload 索引 | 修复：payload 索引字段扩为 `doc_id, parent_id, heading_path, chunk_type, tags, category`（全部 keyword；tags 数组字段 Qdrant 支持 keyword 索引） |
| 12 | F-2-1 `rag_delete` 回执丢弃 `documentExisted` | 修复：回执增加 `"documentExisted": result.documentExisted()`（`deleted` 语义保持“删除调用已完成”）；补四状态断言 |
| 13 | F-4-1 `clearFirst` 与 `skipDocumentIds` 可同时生效 | 修复（防御性，已核实当前生产路径难以同时触发）：`clearFirst` 时忽略并告警 skip 集合；补测试锁定 |
| 14 | F-4-2 `RagRebuildRunner` 双向耦合 | 修复（并入 WP2）：runner 不再持有 `RagService`，改注入 `DocumentReindexer` 功能接口 + 归档/向量库/签名供应商 |
| 15 | F-5-1 `expand` 与 `expandFromCatalog` 的 links_to 方向语义分叉 | 裁决：保留差异（按需路径无法廉价做反向链接查询），在两者 Javadoc 明示“expand 无向、expandFromCatalog 只顺 links_to”，并把等价性测试改为“除反向 links_to 外等价”的显式断言 |
| 16 | F-8-1 / F-13-2 测试替身失真 / 真空通过 | 修复：`FakeDocumentPointsPort.fetchParents` 按入参过滤并记录调用、`findPointIds` 遵守 null/空白契约；container IT 幂等用例补 `first > 0` |

### 3.3 WP2 结构与设计模式

| # | 目标 | 方案 |
| --- | --- | --- |
| 1 | `DocumentArchive` 职责过载（F-5-6：归档文件读写 + 摘要索引 + 指纹 + 批量落盘） | 抽出 `ArchiveSummaryIndex`（index.json 的加载/重建/脏标记/批量落盘/指纹映射）；`DocumentArchive` 保留文档读写与公开 API 委托 |
| 2 | `WriteGate` 为纯转发层（F-3-3） | 删除 `WriteGate`；`IndexActivityGuard.acquireServiceWrite/releaseServiceWrite` 成为唯一协议，`RagService` 与 `ChunkEditService` 直接使用 |
| 3 | `RagRebuildRunner` 双向耦合（F-4-2、F-3-5 this-escape） | 见 WP1 #14：构造只接收协作者，不接收 `RagService`；`RagService` 实现包内 `DocumentReindexer` 接口并注册到 runner |
| 4 | `ReindexTaskService` 仍 690 行（F-10-5） | 抽出 `ReindexLeaseCoordinator`（ensureActivity/releaseLease/releaseLock/busyMessage/grace 释放），服务保留提交、看门狗调度与续接 |
| 5 | 死代码与不可达分支（F-3-4、G7/G9 报告中的死字段等） | 删除未使用的 `Candidate` record、只写字段、未用 import/`@Slf4j`，并跑全量测试确认 |
| 6 | `DocumentPointsPort` ISP（F-8-5） | 裁决：不改接口（两种职责都小且被双后端整体实现，拆分只会增加模板）；在 Javadoc 记录该取舍 |
| 7 | `ChunkSummary` 浅不可变（F-8-2） | 文档化“顶层不可变、嵌套值防御性浅拷贝”；不做深拷贝（成本 > 收益） |

### 3.4 WP3 契约与文档 Minor 批量

对审计报告的每一条 Minor 逐项处置（修复 / 不改 + 允许的理由），按组分批提交。必须包含的典型项：
- G7 Markdown 解析：缩进 `---` 不当 frontmatter 结束、ATX 标题允许 1–3 前导空格、表格块不吞后续块起始行、块 `strip()` 不丢缩进代码首行、代码内链接不进 `links` 元数据。
- G2/G9/G10/G12 的契约与边界：snippet 先归一化后截断并保代理对、`rag_chunks` 树序、必填 id 校验一致、未知 taskId 与 IDLE 区分、`syncAsync` 语义、watcher 关闭异常、seenKeys 陈旧等。
- G5/G8/G11/G13：文档与边界、测试缺口、校准 p90、固定临时路径、`findPointIds` null 契约等。
- 纯风格重命名、已接受行为、无行为收益的高 churn 项：不改并记录理由（同第四轮口径）。

### 3.5 WP4 测试质量

- 补 Important 关联测试（每个 WP1 修复都有回归用例）。
- 审计中标注为“脆弱/真空/无区分度”的用例逐项修正（G2/G4/G5/G6/G7/G8/G9/G10/G12/G13 报告均有清单）。
- 新增测试若暴露设计未列的行为缺陷：停止并回写设计后再修（不静默改）。

### 3.6 WP5 性能

- Qdrant payload 索引扩容（WP1 #11）后确认检索过滤真正走索引。
- `SqliteSupport`/`SqliteDocumentPointsPort`/`QdrantDocumentPointsPort` 的 Minor 性能项（重复 DDL、未分批删除、scroll 计数多一遍等）按审计报告处置。
- `ReindexStateStore` 单 point 承载全部已完成 id 的超限风险（G11 F-11-4）：裁决为记录限制（4 MiB 上限远超本项目规模；超出时任务不可恢复但不丢数据），不改为分片存储。

### 3.7 WP6 签名 r6、验证与文档回写

- `ChunkingSignature.VERSION = "v0.0.6-r6"`：本轮切分相关修正（重叠进度按码点、半角范围补全、Markdown 解析边界）改变切分结果，升级首启一次全量重切。
- 验证：全量 `mvn test`、`mvn clean package`、container-it（真实 Qdrant）、JVM 双轮冒烟（禁/启 Chat），冒烟脚本保留在 workspace。
- 文档回写：AGENTS、README 双语、DEV-MEMORY、ROADMAP、limitations、architecture、plan.md、本设计与执行计划 status。

### 3.8 对外行为变更清单（逐项）

1. `rag_delete` 回执新增 `documentExisted` 字段（F-2-1）。
2. 源目录 `delete-missing`：根目录空（无任何目录项）才跳过；有目录项但无候选文件时正常清理（F-12-1）。
3. 目录导入取锁失败不再静默：写 `lastError` 并延迟重排（F-12-2）。
4. 重建状态读取失败：`hasRecoveredTask` 保守为 true、`rag_task_status` 返回明确错误（F-11-1）。
5. 关停续接快照保留已完成集合，重启不全量重做（F-10-3）。
6. 保留窗口在存在长期未终态任务时仍受限（F-10-4）。
7. `cancel` 与 `resume` 并发不再互相破坏（F-10-2）。
8. 检索过滤字段建立 payload 索引（行为不变，仅性能）(F-1-1)。
9. 切分修正（码点重叠、半角权重范围、Markdown 解析）→ 签名 r6，一次全量重切。
10. 测试替身按契约过滤/记录（测试可见行为，不影响生产）。
11. 重建状态不可读期间，`rag_reindex`/`rag_rebuild`/`rag_task_resume`/`rag_task_cancel` 以明确错误拒绝（后台重载成功后恢复）（F-11-1）。

收口阶段（Task 22 复核）补充的可观察变化，一行一条：

- `MAX_FETCH_TOPK` 现在同样限制调用方请求的 `topK`（`maxTopK > 100` 时普通检索路径结果变化）。
- MCP 可见输出变化：`rag_task_status` 对未知/被清理 taskId 返回明确错误而非 IDLE；`rag_chunks` 输出按树序（父块不再排在所有子块之后）；参数级错误统一无前缀；`snippet` 摘要先归一化后截断并保代理对。
- `rag_search(expandGraph=true)` 的图边去重（重复命中不再产生重复 contains/section 边）。
- SQLite 检索阈值语义与 Qdrant 对齐（`minScore <= 0` 不过滤、非有限分数剔除）。
- `rag_retention_status.lastRun` 在清理异常时显示失败报告（不再停留在上一轮成功报告）。
- `rag_graph` 空库返回 `{"note":"知识库为空"}`。
- `ChunkGraph.expand`（无向）与 `expandFromCatalog`（只顺 links_to 正向）的差异已在 Javadoc 明示。
- `TextWeights.fitChars` 契约恢复为 substring 等价（不要求 from 对齐；孤立代理按窄字符计权）。

Task 14 收口阶段补充（最终整支复核逐项核对代码后补登记）：

- `rag_query`/`rag_chat` 上下文预算不足（有命中但全部装不进 `max-context-chars`）时返回固定提示「检索到相关内容，但全部超出上下文预算；请调大 max-context-chars 或减小 max-chunk-chars。」，不再回退到 `empty-context-answer`（MCP 可见）。
- `rag_set_tags` 写入归档的 `category` 统一小写；仅大小写变化的设置不再触发整篇重切（MCP 回执可见）。
- `rag_edit_chunk` 把最后一个 chunk 替换为纯空白字符时不再整篇删除（仅替换为空串且全文为空才删除，与 `rag_delete` 一致），而是走普通重切，全空白时由切分校验报错。
- `rag_edit_chunk` 的归档签名标记失败改为只告警（与 `rag_update` 同一路径），编辑仍返回成功回执并带当前 `chunkingSignature`。
- `rag_cleanup_expired(dryRun=true)` 不再申请索引活动锁：重建或目录导入进行中也能返回真实统计，而不是 `skipped`（MCP 可见）。
- `rag_task_cancel` 与终态转换竞争时不再把 `cancelRequested` 写进终态快照（`rag_task_status` 不再出现 completed + cancelRequested）。
- 关停时已撤销写权限的任务直接落 `failed` 终态（error「重建任务已撤销写权限」）并清理 running 标记，不再依赖重启恢复兜底。
- SQLite 后端的恢复宽限期不再被 Qdrant 的 gRPC deadline 抬高：`inFlightWriteTimeoutMs` 只在 Qdrant 后端计入 `request-timeout-ms`（内部行为，仅影响宽限期下限）。
- 启动自动重切取锁后重新列归档，并对预检后已被删除（`find` 为空）的文档跳过而不是计为失败（内部行为，日志可见）。
- `DocumentPointsPort.deletePoints` 对非规范 UUID 元素在两个后端都先抛 `IllegalArgumentException`，不会发生部分删除。
- `rag_graph` 的标签摘要按码点截断（`TextTruncation.atCodePoint`）并保留代理对（MCP 可见）。
- `maxTopK` 实际被硬上限 100 约束：`resolveTopK` 对请求值、`maxTopK` 与内部 `MAX_FETCH_TOPK` 取最小值，配置超过 100 不生效。

## 4. 影响面

| 维度 | 影响 |
| --- | --- |
| 接口 | MCP 工具名/参数不变；`rag_delete` 回执多一个字段 |
| 数据 | 签名 r6 → 首启一次全量重切；归档结构不变（索引抽类不改文件格式） |
| 并发 | 重建任务、源同步、取消/续接的边界修复；结构拆分保持锁语义 |
| 运维 | Qdrant payload 索引在启动 ensure 时幂等创建；状态读取失败有明确提示 |

## 5. 不做 / 延后

- CI/CD 平台侧实测（缺凭据）。
- 镜像体积优化、多副本 / Spring Cloud。
- `DocumentPointsPort` 接口拆分（ISP）：记录取舍，不改。
- `ReindexStateStore` 单 point 分片存储：记录 4 MiB 限制。
- 纯风格重命名与已接受行为的改写。
- `rag_graph` 反向链接的按需实现（需全库扫描）：文档化差异。

## 6. 验证

- 每任务 TDD + 全量 `mvn test`；独立任务复核。
- 最终：`mvn clean package`、container-it 3/3、JVM 双轮冒烟（扩展：删除回执字段、空根保护、关停续接快照、payload 索引生效的图查询）。
- 逐文件精读复核：改动文件全部由主代理复读。

## 7. Builder-check 裁决（2026-12-13）

- **stateUnreadable 生命周期**：读取状态失败置位后，`submit`/`resume`/`cancel` 一律以明确错误拒绝（避免覆盖不可见状态），`hasRecoveredTask` 保守为 true，`rag_task_status` 返回错误；看门狗每 30s 重试 `loadAll`，成功则恢复任务并清除标志（不要求重启）。若错：长期不可读时任务操作被拒绝，但不会丢数据。
- **F-10-5 目标**：拆 `ReindexTask`（690 行：快照/持久化写入、worker/scope 句柄分离），不再拆 `ReindexTaskService`（681 行，已从 1263 减半，接受）。若错：服务仍偏大但职责清晰。
- **DocumentReindexer 注册**：不传 `this`。把单篇重切+写入路径（含 `buildDocuments`、`documentPointIds`、`addWithRetry`、写栅栏检查）整体抽成真实协作者 `DocumentReindexer`；`RagService` 与 `RagRebuildRunner` 都依赖它，runner 不再引用 `RagService`，从根上消除双向依赖与 this-escape。若错：重构面稍大，但测试可独立装配。
- **关停快照范围**：两半都修。等待 2s 期间任务已转终态 → 不得用 interrupted 覆盖（不续接）；仍未终态 → 写 interrupted 且保留已完成集合。测试分别断言两种快照。
- **延迟重扫契约**：取锁失败时 `doSync` 写 `lastError`，并在无扫描运行/排队时延迟 30s 重排一次；`accepted=true` 表示“已受理、最终会执行”，`rag_sync_status` 同时展示 `lastError`。若调度被拒绝（关停），`lastError` 保留可见。若错：多一次扫描延迟，无数据风险。

## 8. 回滚

- 回退到本轮起点 `cd21923`。签名回退会再触发一次全量重切（交替），归档兜底。
- 按工作包独立提交，可单包回退。
