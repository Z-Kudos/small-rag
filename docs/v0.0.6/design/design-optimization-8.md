---
title: v0.0.6 设计优化第八轮：崩溃安全、切分契约与结构收口
status: done
version: 0.0.6
updated: 2026-12-16
owners: [zjk]
template: docs/templates/design.md
related: [docs/v0.0.6/design/design-optimization-7.md, docs/v0.0.6/plan.md, DEV-MEMORY.md, docs/v0.0.6/design/limitations.md]
---

# v0.0.6 设计优化第八轮

## 1. 背景与范围

- 背景：用户要求继续检查并执行修复。178 个 Java 文件（92 主 + 86 测试）分 11 组由独立审计员逐文件完整重读，共 **109 条发现：0 Critical / 8 Important / 101 Minor**。
- 范围：沿用 C 口径：8 项 Important 全部修复；101 项 Minor 逐项处置；切分相关修正升签名。行为变更列于 §3.8。
- 起点：`3a09c15`（develop，921 单测全绿）。

## 2. 约束

- JDK 25、Spring Boot 4.2.0-RC1、Spring AI 2.0.2、Jackson 3；不新增依赖。
- MCP 工具名与参数不增不改（23/24）；单机单容器；不 push、不打 tag（除非用户要求）。
- 历史轮次文档与 `docs/v0.0.3`–`v0.0.5` 不改。

## 3. 设计要点

### 3.1 工作包与顺序

WP1 崩溃/并发安全（Important）→ WP2 切分契约（Important）→ WP3 结构拆分（ChunkGraph）→ WP4 测试质量 → WP5 Minor 批量 → WP6 签名 r9、全量验证与文档回写。

审计编号见 workspace `.superpowers/sdd/design-optimization-8/audit/group-N.md`。

### 3.2 WP1 崩溃与并发安全

| # | 发现 | 裁决 |
| --- | --- | --- |
| 1 | G3 F-3-1 `rag_delete` 先删向量后处理归档；归档异常/崩溃时签名不复位，启动自愈跳过，文档永久消失 | 修复：删除前先把归档签名预复位为 null（保存原文 + 元数据 + null 签名；归档启用且文档存在时），再删向量、最后删归档。任何失败/崩溃后启动自愈都会重切恢复；成功后归档已删。补崩溃窗口测试（向量删除后抛异常 → 签名为 null）。代价：每次删除多一次归档写 |
| 2 | G3 F-3-2 `RagRebuildRunner` 撤销分支重抛、跳过签名复位 | 修复：`ReindexRevokedException` 分支在重抛前同样复位失败文档签名（与通用失败分支一致），并保留 revoked 语义 |
| 3 | G9 F-9-1 `submit()` 与 `shutdown()` 检查-使用竞态 | 修复：`submit` 在 `lifecycleMonitor` 内检查 `shuttingDown` 并完成 worker 创建/登记（`shutdown` 持同一监视器置位），关停后不再启动无看门狗 worker；补并发测试 |
| 4 | G2 F-2-2 `rag_graph_export` 先按插入序截节点再筛边；文档数≥limit 时只剩文档节点、零条边 | 修复：改为边驱动的截断——按边顺序收集两端节点直到 limit（保证子图有边可用），剩余空间再补孤立节点；`truncated` 语义不变；补 >limit 文档的测试 |

### 3.3 WP2 切分契约

| # | 发现 | 裁决 |
| --- | --- | --- |
| 5 | G6 F-6-1 `fitCharsBefore` 预算放不下最后一个码点时返回 endIndex，Markdown overlap 尾部可超 maxChars | 裁决：`fitCharsBefore` 返回空后缀（endIndex）符合其“后缀不超过预算”契约，**不改**；修复调用方 `MarkdownChunker`（overlap 起点回退不足时按 code point 至少前进一格，保证块不超上限），补超限测试 |
| 6 | G7 F-7-1 frontmatter 启发式吞正文（`---\nNote: 正文\n---`） | 改判（推翻第四轮“保留并文档化”的裁决）：只有块内**至少一个已知键**（title/tags/aliases/description）才按 frontmatter 处理；未知键块留作正文（水平线 + 段落），不静默丢内容。文档化该启发式。补测试 |
| 7 | G2 F-2-1 `rag_chat` 检索熔断时未捕获 `QueryUnavailableException`，透出英文根因 |
|  |  | 修复：`RagChatMcpTools` 同时捕获 `QueryUnavailableException`（检索熔断）与 `ChatUnavailableException`（对话熔断），返回中文 message；补测试 |

（编号 7 的发现属于 WP1 范畴，按顺序在 WP1 实现。）

### 3.4 WP3 结构拆分：ChunkGraph

- 现状 850 行五类职责（G5 F-5-1）：图模型与常量、全量 `build`、无向 `expand`、按需 `expandFromCatalog`（含懒 links 索引）、查询/导出辅助。
- 拆分（行为不变，测试全绿）：
  - `ChunkGraph`：图模型记录（GraphNode/GraphEdge/BuildResult）、共享常量与格式、公开门面。
  - `ChunkGraphBuilder`：`build(List<ChunkSummary>)` 与 links/section/parent 索引构造。
  - `FullGraphExpander`：无向 `expand(BuildResult, seed, depth, maxNodes)`。
  - `OnDemandGraphExpander`：`expandFromCatalog(...)`（BFS、懒索引、frontier 边）。
- 测试迁移不改断言；两个 expander 的语义差异保持（Javadoc 已记录）。

### 3.5 WP4 测试质量

- 各组审计报告的测试类 Minor 逐项处置（G2/G3/G4/G5/G6/G7/G8/G9/G10/G11），每个修正用例写明“哪一行生产改动会让它失败”。
- 重点：G4 的 minScore 透传/候选放大/非 MMR 分支、parent 展开 id 断言、ContextAssembler 真空断言、QueryCircuitBreaker 半开窗口竞态；G6 的钳制/快速路径/空列表；G11 的重复上下文测试与 8 维/1536 维不一致；G9 的看门狗泄漏线程与序号分支；G10 的 Chat 半轮持久化。

### 3.6 WP5 Minor 批量

- 101 项 Minor 逐项处置：修复 / 已由前轮修复 / 不改 + 允许理由（设计已接受、纯风格、重复、无行为收益且高 churn）。
- 必须包含：G10 F-10-5（同一目录配两个 label：`resolveRoots` 归一化路径后拒绝重复路径，避免 delete-missing 误删第二个 label 文档）；G10 F-10-1（Chat 并发持久化半轮：快照在 history 锁内或在成对写入后）；G8 F-8-1（SQLite verifyDimension 只信 backend_meta）；G1 F-1-1（开关比较大小写不敏感）；G9 F-9-2（看门狗落盘阻塞）。
- 其余按报告逐项。

### 3.7 WP6 签名 r9、验证与文档回写

- `ChunkingSignature.VERSION = "v0.0.6-r9"`：本轮切分相关修正（frontmatter 已知键判定、Markdown overlap 上限保证、其余改变切分输出的 Minor）。
- 验证：`mvn test`、`mvn clean package`、container-it、JVM 双轮冒烟（脚本重建于 workspace；扩展：frontmatter 正文保留、图导出截断可用、删除崩溃恢复签名）。
- 文档回写：AGENTS、README 双语、DEV-MEMORY、ROADMAP、limitations、architecture、plan.md、本设计与计划 status。

### 3.8 对外行为变更清单

1. `---\nNote: 正文\n---` 不再被当作 frontmatter：正文保留（未知键块仍可能是噪声，但不再丢内容）。
2. `rag_chat` 在检索或对话熔断时返回中文友好提示。
3. `rag_graph_export` 在节点超限时返回含边可用的子图（截断策略变化）。
4. `rag_delete`：归档签名在删除前预复位；失败/崩溃后下轮启动会重新入库（文档保留）而不是永久消失。
5. 重建被撤销的文档同样复位签名，重启后自动恢复。
6. 同一目录配置两个 label 被拒绝（之前第二个 label 的文档会被 delete-missing 删除）。
7. 关停后不再接受新重建任务（并发窗口关闭）。
8. 切分修正 → 签名 r9，一次全量重切。
9. chunk 元数据 `wikilinks` 从逗号拼接字符串改为字符串数组（与 `links` 一致，数组才是正确形状）：`rag_search` 的 `hit.metadata` 原样返回该字段，客户端必须接受数组；它不参与切分签名，存量片段在下次重切前仍可能是旧字符串形态。

**Task 8 收口阶段补充**（复核补记）：

10. `rag_search` 父块展开命中的元数据：`chunk_type` 改写为 `parent`，并去掉 `chunk_index` / `chunk_count`（此前返回子块元数据配父块文本，客户端可能拿父块 id 当子块去编辑）。
11. `rag_graph` 的节点/边改为树序输出（与 `rag_chunks` 一致：父块序号 → 同父下父块先于子块 → 子块序号），因此 `rag_graph` 的返回顺序变化，`rag_graph_export` 截断时保留的节点也随之变化。
12. 目录导入根路径除完全相同的目录外，**嵌套根**与**符号链接别名**同样被拒绝（第 6 条的扩展；两者都会让后一个 label 的文档被 delete-missing 误删）。
13. SQLite 后端启动时除校验 `backend_meta` 外还校验库内存量向量的实际长度：与配置或 meta 不一致直接启动失败（此前只信 `backend_meta`，异维数据会让检索静默返回空结果）。
14. 细节语义：`RagSourceTools` 的 `tombstoneCleaned` 在内部墓碑清理失败时返回 `false`（不影响删除结果）；`ReindexTaskService.reloadStateIfUnreadable` 在状态恢复可读后自动续接启动时未能续接的任务；`ReindexTask.beginResume` 拒绝已撤销或已请求取消的任务。

## 4. 影响面

| 维度 | 影响 |
| --- | --- |
| 接口 | MCP 工具名/参数不变；rag_graph_export 截断内容变化；rag_chat 错误文案 |
| 数据 | 签名 r9 → 首启一次全量重切；删除语义更安全 |
| 并发 | submit/shutdown、看门狗、Chat 持久化 |
| 运维 | 重复路径配置被拒绝 |

## 5. 不做 / 延后

- CI/CD 平台侧实测（缺凭据）；镜像体积优化；多副本 / Spring Cloud。
- 纯风格重命名与已接受行为的改写（逐项记录理由）。
- `DocumentPointsPort` 接口拆分（记录取舍）。

## 6. 验证

- 每任务 TDD + 全量 `mvn test`；独立任务复核；主代理逐行复核。
- 最终（2026-12-16）：`mvn test` / `mvn clean package` **993** 单测全绿；container-it **3/3**；JVM 双轮冒烟（SQLite + Ollama，端口 18084）禁用轮 **14/14**、启用轮 **6/6**，tools/list 23/24 实测。
- 逐文件精读复核所有改动文件。

## 7. Builder-check 裁决（2026-12-15）

- **F-3-1 预复位失败**：不继续删除向量；返回 `archiveStatus=failed`、`deleted=false`，文档与向量原样保留（可重试）。只有预复位成功后才删向量、删归档。崩溃窗口测试：向量删除后抛异常 → 归档签名为 null。
- **F-10-5 重复根**：以扫描同一口径（`toRealPath()`，失败回退绝对规范化路径）判定；**相等或嵌套**的根都拒绝（嵌套根同样使第二个 label 的 seenKeys 为空而被 delete-missing 误删）。行为同既有重复 label：`resolveRoots` 抛错 → 同步失败写入 `lastError`，应用仍可启动；第二个 label 已索引文档与状态保持不动，由运维重新配置。测试断言：拒绝且不删除任何文档。
- **F-8-1 / F-9-2**：F-8-1 修复（`backend_meta` 维度一致时仍校验库内实际向量维度，启动 fail-fast）；F-9-2 记录接受（看门狗落盘阻塞有界于请求超时，释放仍会执行，只推迟）。
- **F-7-1 已知键判定**：列 0 的键行，trim + 小写后属于 {title, tags, aliases, description}（与 `parseFrontMatterMetadata` 一致）；缩进行是续行，不算键。文档化该启发式。

## 8. 回滚

- 回退到本轮起点 `3a09c15`。签名回退再触发一次全量重切（交替），归档兜底。
- 按工作包独立提交，可单包回退。
