---
title: v0.0.6 设计优化第六轮：全量美化审计的一致性、测试与边界收口
status: done
version: 0.0.6
updated: 2026-12-14
owners: [zjk]
template: docs/templates/design.md
related: [docs/v0.0.6/design/design-optimization-5.md, docs/v0.0.6/plan.md, DEV-MEMORY.md, docs/v0.0.6/design/limitations.md]
---

# v0.0.6 设计优化第六轮

## 1. 背景与范围

- 背景：用户要求“继续深入检查和美化”。160 个 Java 文件（88 主 + 72 测试）分 11 组由独立审计员逐文件完整重读，共 **183 条发现：0 Critical / 9 Important / 174 Minor**；主代理已逐条对照源码核实全部 9 项 Important。
- 主题：经过前两轮结构与正确性收口后，本轮发现集中在**一致性、契约与测试质量**（重复实现、失真的测试替身/真空断言、Javadoc 与实现不符、后端间语义不对称）以及少量真实缺陷。
- 范围：沿用既定口径（C 全量）：9 项 Important 全部修复；174 项 Minor 逐项处置（可修则修，不改须给允许理由）；切分相关修正升签名。
- 起点：`b312346`（develop，711 单测全绿）。

## 2. 约束

- JDK 25、Spring Boot 4.2.0-RC1、Spring AI 2.0.2、Jackson 3；不新增依赖。
- MCP 工具名与参数不增不改（23/24）；单机单容器；不 push、不打 tag。
- 历史轮次文档与 `docs/v0.0.3`–`v0.0.5` 不改。
- 每个行为变更列入 §3.9 并升签名；纯内部/美化项不升。

## 3. 设计要点

### 3.1 工作包与顺序

WP1 正确性与一致性（9 Important）→ WP2 重复实现单一来源（切分配置、超时构造、分页防环、数值归一、truncation）→ WP3 测试质量批量 → WP4 美化与契约 Minor 批量 → WP5 签名 r7、全量验证与文档回写。

审计编号见 workspace `.superpowers/sdd/design-optimization-6/audit/group-N.md`（执行期间保留）。

### 3.2 WP1 正确性与一致性（9 项 Important）

| # | 发现 | 裁决 |
| --- | --- | --- |
| 1 | G2 F-2-1 `rag_query` 收敛绕过 `McpToolSupport`，熔断时丢友好提示 | 修复：直接用 `QueryUnavailableException.getMessage()`（熔断/不可用）并保留纯文本契约；其余异常用 `rootMessage` 前先取领域异常 message；补熔断消息测试 |
| 2 | G3 F-3-1 归档删除失败只告警，已删文档被重建/启动重切写回 | 修复（一致性优先）：`rag_delete` 的 `deleted` 仅在 `archiveStatus != FAILED` 时为 true；归档删除失败时**重置归档签名为 null** 并记录 error，使下次启动把该文档重新入库（恢复向量），不再停留在“归档在、向量无”的半删除态。补测试：失败后 `ChunkingReindexRunner` 会选中该文档重切（恢复），且回执 `deleted=false`、`archiveStatus=failed` |
| 3 | G4 F-4-2 过滤器测试只断言 `toString` 含字段名 | 修复：断言 `Filter.Expression` 的结构（op=AND、左右子树分别为 tags IN 与 category EQ、chunk_type 条件），用类型化断言而非字符串包含 |
| 4 | G5 F-5-1 `TagService.setTags` 读-改-写不在租约内 | 修复：整个读-改-写在同一 `IndexActivityGuard.acquireServiceWrite("set-tags")` 租约内（内层 `ragService.update` 嵌套放行）；补并发测试（两线程同时设置不同标签，最终都可见或后者基于最新元数据） |
| 5 | G5 F-5-2 `ArchiveSummaryIndex.ensureLoaded` 先置 `loaded=true` 再重建 | 修复：重建成功后才置位（异常时保持未加载可重试）；用“重建中途抛异常 → 下次调用重试成功”的测试锁定 |
| 6 | G7 F-7-1 `ChunkingService` 与 `ChunkingSignature` 重复实现有效切分配置 | 修复：把“有效 strategy / semantic maxChars / heading separator / parent-child 尺寸”收敛为单一来源（`ChunkingService` 静态方法或配置值对象），签名与切分器共用；补“显式默认值 == null 默认”的签名等价测试 |
| 7 | G7 F-7-2 连续标题丢祖先 section，父级标题文字不进向量 | 修复：标题-only section 也保留标题块（或把祖先标题文本前置进后续 chunk 文本）；保证 `# 项目 A\n## 子项\n正文` 的向量文本含“项目 A”；补测试 |
| 8 | G9 F-9-1 关停挂起后 worker 的 failed/aborted 终态覆盖 interrupted | 修复：终态覆盖规则改为——成功 completed 优先；由关停中断导致的 failed/aborted 不得覆盖 interrupted 快照（以 `suspendedForRestart` 且非 completed 判定）；补两种快照测试 |
| 9 | G11 F-11-1 `SmallRagApplicationSqliteTest` 未同步 `spring.ai.vectorstore.type=sqlite` | 修复：测试属性同时设置两者；断言上下文确实使用 SQLite 后端（`@Autowired VectorStore` 或 `SqliteVectorStore` 类型），不再触碰 Qdrant |

### 3.3 WP2 单一来源与对称性（重复实现收敛）

- **有效切分配置**（§3.2 #6）：单一来源。
- **HTTP 超时构造**：ChatConfig 与 EmbeddingConfig 的 Timeout/1s 下限逻辑抽 `OpenAiHttpTimeouts.of(connectMs, readMs)`（config 包），两处复用。
- **Qdrant 分页防环**：4 处重复的 offset 循环抽 `QdrantScrolls.paginate(...)` 或等价 helper，统一“重复 offset 即中止”策略（含 A→B→A 两节点环）。
- **数值归一**：SQLite/Qdrant 检索 metadata 数值统一为 Long/Double（与 `ChunkSummary` 一致），`toNumber` 处理 NaN。
- **文本截断**：`McpToolSupport.snippet`、`ChunkGraph.snippet`、`ChunkEditService.truncateAtCodePoint` 统一到 `TextTruncation`（码点边界、先归一化后截断、maxChars<=0 返回空）。
- **OpenAiEndpoint 死代码**：`hasV1Path` 若确无调用者则删除或恢复调用（Javadoc/DEV-MEMORY 一致）。
- **EvalMetrics**：hit@k 命名修正 + ndcgAtK/firstRelevantRank 公共 helper。

### 3.4 WP3 测试质量批量

- 每组审计报告的测试类 Minor 逐项处置：真空断言、mock 自证、脆弱/时序、缺失边界、重复 fixture（RagRebuildRunnerTest、RagSearchServiceTest、RagServiceTest、SqliteReindexStateBackendTest、ReleaseRunning 反射测试等）。
- 每个修正后的用例说明“哪一行生产改动会让它失败”。
- `RagRebuildRunnerTest`/`RagSearchServiceTest` 引入共享 fixture 助手，减少重复搭建。

### 3.5 WP4 美化与契约 Minor 批量

- 逐项处置 174 项 Minor：命名、Javadoc 准确性、死代码/未用 import、格式、注释、日志一致性、契约文档。
- 允许不改的理由仅限：设计已接受的行为、纯风格重命名、与已修条目重复、无行为收益且 churn 大。
- 双后端/双实现的不对称语义（Qdrant vs SQLite：UUID 规范化、数值类型、阈值、分页防环）优先对齐或在接口 Javadoc 中明确差异。

### 3.6 WP5 签名 r7、验证与文档回写

- `ChunkingSignature.VERSION = "v0.0.6-r7"`（本轮切分相关修正：连续标题文本、needsSpan 代理对、空白片段、解析边界）。
- 验证：`mvn test`、`mvn clean package`、container-it、JVM 双轮冒烟（脚本重建于 workspace）。
- 文档回写：AGENTS、README 双语、DEV-MEMORY、ROADMAP、limitations、architecture、plan.md、本设计与计划 status。

### 3.9 对外行为变更清单

1. `rag_query` 熔断/不可用时返回领域友好文本（F-2-1）。
2. 归档删除失败时文档被保留并在下次启动重新入库（不再半删除），`rag_delete` 回执 `deleted=false`（F-3-1）。
3. `rag_set_tags` 整个读-改-写在写租约内（并发安全，行为仅在竞态下不同）（F-5-1）。
4. 连续标题文档的父级标题文本进入向量文本（F-7-2）。
5. 关停期间因中断而失败的任务保留可续接的 interrupted 快照（F-9-1）。
6. 切分修正（needsSpace 代理对、空白片段、解析边界等 Minor 中改变输出的项）→ 签名 r7，一次全量重切。
7. SQLite 检索 metadata 数值类型与 Qdrant 一致（Long/Double）（F-8-4）。
8. `rag_delete` 在归档删除失败（FAILED）时回执 `deleted=false` 并保留文档（其余状态 true）。

### 3.9.1 Task 10 收口阶段补充

- `rag_delete`：归档删除失败时 `deleted=false`、文档保留并在下次启动重新入库（已列 #2/#8，保留）。
- 签名对 PARENT_CHILD/SEMANTIC 记录归一化后的有效窗口/上限（非法配置下与旧值不同，合法默认不变）。
- 关停挂起后内存状态可能仍显示 failed/aborted，而持久化快照为 interrupted（重启后可续接）。
- `ChunkGraph`/`ChunkEditService` 的摘要文本在极端空白边界下与旧实现不同（统一 TextTruncation 后）。
- MCP 参数错误输出：空白 id 统一报参数错误；`rag_list_tags` 分类按规范排序；非法 id 的错误文案统一。
- SQLite 检索：查询向量维度错误时报明确错误（不再静默空结果）；大写 UUID 统一规范化。
- `rag_search` 返回的 `ParentPoint.vector()` 返回防御性拷贝（调用方无法修改内部数组）。
- 严格 canonical UUID 校验（非标准格式的 `UUID.fromString` 宽松输入被拒绝）。
- 目录 watcher：`key.reset()` 失败/关闭竞态安静退出；源根重建后 watcher 不自动恢复（已文档化，依赖定时扫描）。
- 切分边界修正（表格拆分预算、Markdown 解析 F-7-*、语义合并、递归空白）→ 签名 r7，一次全量重切。
- Qdrant 镜像 digest 单一来源 `docker/qdrant-image.txt`（构建/部署文件由漂移守卫测试锁定）。

## 4. 影响面

| 维度 | 影响 |
| --- | --- |
| 接口 | MCP 工具名/参数不变；`rag_query` 错误文案与 `rag_delete` 失败语义变化 |
| 数据 | 签名 r7 → 首启一次全量重切 |
| 并发 | TagService 租约、关停快照优先级、ArchiveSummaryIndex 加载状态 |
| 运维 | SQLite 测试上下文不再误连 Qdrant；日志一致性 |

## 5. 不做 / 延后

- CI/CD 平台侧实测（缺凭据）；镜像体积优化；多副本 / Spring Cloud。
- 纯风格重命名与已接受行为的改写（逐项记录理由）。
- `ReindexStateStore` 单 point 4 MiB 分片存储（记录限制）。
- `rag_graph_export` 全量构建语义（记录文档）。

## 6. 验证

- 每任务 TDD + 全量 `mvn test`；独立任务复核；主代理逐行复核。
- 最终：`mvn clean package`、container-it 3/3、JVM 双轮冒烟（扩展：关停续接快照、rag_query 熔断文案、连续标题向量文本、TagService 并发）。
- 逐文件精读复核所有改动文件。

## 7. 回滚

- 回退到本轮起点 `b312346`。签名回退再触发一次全量重切（交替），归档兜底。
- 按工作包独立提交，可单包回退。
