---
title: v0.0.6 设计优化第七轮：全量精读审计的并发、数据安全与契约收口
status: done
version: 0.0.6
updated: 2026-12-14
owners: [zjk]
template: docs/templates/design.md
related: [docs/v0.0.6/design/design-optimization-6.md, docs/v0.0.6/plan.md, DEV-MEMORY.md, docs/v0.0.6/design/limitations.md]
---

# v0.0.6 设计优化第七轮

## 1. 背景与范围

- 背景：用户要求继续深入检查与修正。175 个 Java 文件（92 主 + 83 测试）分 11 组由独立审计员逐文件完整阅读，共 **115 条发现：0 Critical / 7 Important / 108 Minor**；主代理将逐条对照源码核实 Important。
- 范围：沿用既定 C 口径：7 项 Important 全部修复；108 项 Minor 逐项处置（可修则修，不改须允许理由）；切分相关修正升签名。行为变更逐项列于 §3.9。
- 起点：`47360be`（develop，799 单测全绿）。

## 2. 约束

- JDK 25、Spring Boot 4.2.0-RC1、Spring AI 2.0.2、Jackson 3；不新增依赖。
- MCP 工具名与参数不增不改（23/24）；单机单容器；不 push、不打 tag。
- 历史轮次文档与 `docs/v0.0.3`–`v0.0.5` 不改。

## 3. 设计要点

### 3.1 工作包与顺序

WP1 正确性与数据安全（7 Important + 高危 Minor）→ WP2 测试质量 → WP3 契约/文档/结构 Minor 批量 → WP4 签名 r8、全量验证与文档回写。

审计编号见 workspace `.superpowers/sdd/design-optimization-7/audit/group-N.md`（执行期间保留）。

### 3.2 WP1 正确性与数据安全（7 项 Important）

| # | 发现 | 裁决 |
| --- | --- | --- |
| 1 | G1 F-1-1 `rag.vector-store.type` 与 `spring.ai.vectorstore.type` 无一致性校验 | 修复：启动时校验两者一致（不一致 fail-fast，错误点名两个配置键与 env 名），避免两个 VectorStore 同时存在；补测试。 |
| 2 | G2 F-2-1 `rag_chat` 熔断丢失中文提示 | 修复：`RagChatMcpTools` 对 `ChatUnavailableException` 单独捕获并返回其中文 message（与 rag_search/rag_query 一致）；补测试断言不含底层英文根因。 |
| 3 | G5 F-5-1 编辑跨度可能命中上一片段内部重复文本 | 修复：定位目标片段时以完整 tuple 匹配并校验命中区间不早于上一片段结束（当前已有 overlap 回退，但需在回退命中时验证区间不落入上一片段内部），否则报错而非静默改错；补重复文本用例。 |
| 4 | G5 F-5-2 归档目录枚举 IO 失败被当成空目录 | 修复：枚举失败时抛异常/保留旧索引，不把空集合落盘；`loaded` 不置位以便重试；补测试（不可读目录）。 |
| 5 | G9 F-9-1 rebuild 清空后失败，重启不续接且启动重切按签名跳过 | 修复：清空成功（`cleared=true`）后任务失败/放弃时，把涉及文档的归档签名失效（或启动时若存在 cleared 且未完成的任务则先阻止自动重切并告警）；最小方案：`RagRebuildRunner` 在清空成功后、逐篇处理前，先把所有归档签名置 null（一次批量），这样无论后续失败/重启，启动自愈都会重切；成功后 markIndexed 恢复。补测试：清空后失败 → 归档签名全部为 null。 |
| 6 | G10 F-10-1 符号链接源根 → 静默 0 文件，delete-missing 删光 | 修复：`SourceScanner` 对根目录用与 `walkFileTree` 一致的跟随语义判定（followSymlinks 关闭时不跟随链接根 → 跳过该根并告警，不进入 delete-missing 删除；或显式允许根链接）；补测试：源根为符号链接、delete-missing=true 时不删除任何文档。 |
| 7 | G11 F-11-1 `SmallRagApplicationTest` 默认连真实 Qdrant | 修复：测试属性显式设置 `spring.ai.vectorstore.type` 与 `rag.vector-store.type`（与 F-1-1 校验配合），或禁用 Qdrant 自动装配；断言上下文使用预期后端；不得访问真实 localhost:6334。 |

### 3.3 WP2 测试质量

- 修正审计标注的真空/脆弱/无区分度用例（G2/G3/G4/G5/G6/G7/G8/G9/G10/G11 报告清单），每个修正用例写明“哪一行生产改动会让它失败”。
- 重点：`PinnedQdrantImageTest` 子串匹配改逐字；`RagSearchServiceTest` 不可达溢出用例；`RagRebuildRunnerTest` 未断言 `onCleared`/`onDocumentFinished(false)`；`QueryCircuitBreakerTest` 命名与半开失败路径；`RagServiceTest` 恒真 `verifyNoInteractions(embeddingModel)`；`RecursiveTextChunkerTest` 两个相同输入；`RagPipelineEvaluationTest` 恒为 1 的 λ；`SmallRagApplicationTest/SqliteTest` 上下文。
- 新增测试若暴露设计未列的行为缺陷：停止并回写设计后再修。

### 3.4 WP3 契约/文档/结构 Minor 批量

- 逐项处置 108 项 Minor：Javadoc 准确性、死代码/未用成员、魔法值、重复逻辑、双后端/双实现一致性、边界测试缺口。
- 允许不改的理由仅限：设计已接受的行为、纯风格重命名、与已修条目重复、无行为收益且 churn 大。
- 结构项（如 ChunkGraph 831 行、SemanticTextChunker 职责、DocumentPointsPort ISP）逐个裁决：能低风险拆则拆，否则记录理由。
- 完成 README/AGENTS 等当前值文档的同步。

### 3.5 WP4 签名 r8、验证与文档回写

- `ChunkingSignature.VERSION = "v0.0.6-r8"`（本轮切分相关修正：句子边界、宽字符区间、Frontmatter/链接解析等）。
- 验证：`mvn test`、`mvn clean package`、container-it、JVM 双轮冒烟（脚本重建于 workspace）。
- 文档回写：AGENTS、README 双语、DEV-MEMORY、ROADMAP、limitations、architecture、plan.md、本设计与计划 status。

### 3.8 对外行为变更清单

1. 向量库后端配置不一致时启动失败（F-1-1）。
2. `rag_chat` 熔断时返回中文友好提示（F-2-1）。
3. 归档目录不可读时 `rag_list`/TTL 等报错而不是看到空知识库（F-5-2）。
4. rebuild 清空后失败：重启自动重切恢复，不再静默缺失（F-9-1）。
5. 符号链接源根不再触发 delete-missing 批量删除（F-10-1）。
6. 切分修正（句子边界、缩写、增补平面宽区、frontmatter/链接）→ 签名 r8，一次全量重切。
7. 编辑 span 定位更严格（重复文本时拒绝而非改错）（F-5-1）。
8. 测试上下文不再连接真实 Qdrant（仅测试）（F-11-1）。

### 3.8.1 Task 10 收口阶段补充

以下为 §3.8 原 8 条之外、由第七轮 Task 1–10 报告与复核记录补充登记的对外可观察变化（每条注明是否 MCP 可见；已在 §3.8 的条目不再重复）。

- 源目录：符号链接根按真实目录扫描并注册 watcher（状态键仍为配置路径）；watcher 对缺失/坏链接根由静默改为告警（MCP 可见：`rag_sync_sources` / `rag_sync_status` 的导入结果；告警为日志）。
- 空白输入：`rag_chat` / `rag_search` 对空白 question/query 返回统一错误 JSON，`rag_query` 返回纯文本「查询失败: query 不能为空」（MCP 可见）。
- 标签与分类：`category` 统一 trim + 小写写回归档；标签仅格式差异（`"A, B"` vs `"A,B"`）不再触发整篇重切；无变化且目录统计失败时返回 0 计数而不是重切（MCP 可见：`rag_set_tags` 回执）。
- `rag_delete` 回执含 `documentExisted`（第五轮引入的既有字段，本轮冒烟复核；MCP 可见）。
- Qdrant 数值配置（dimension > 0、port 1..65535、超时 > 0）启动校验；集合 ensure 与六字段 payload 索引幂等（既有契约，本轮复核未回归；MCP 不可见，启动/运维可见）。
- `rag_search` / `rag_list` 等返回的 metadata 数值类型统一为 Long/Double（双后端一致，NaN 归一）（既有契约，本轮复核未回归；MCP 可见）。
- Qdrant 分页 offset 成环改为抛错，`rag_chunks` / 图 / 标签统计不再拿到静默截断的结果（MCP 可见）。
- SQLite 启动：`backend_meta` 缺失时按已存向量校验维度，唯一但不同或混合维度直接 fail-fast（此前静默通过后得到空结果）（MCP 不可见，启动可见）。
- SQLite 文件格式：首次打开写 `PRAGMA user_version=1` 并新增 `heading_path` 部分表达式索引（原地一次性迁移，旧库数据保留）（MCP 不可见，部署可见）。
- SQLite legacy 清理对齐 Qdrant `IsEmpty`：`chunk_type=''` 保留、`doc_id=''` 删除（数据清理语义，MCP 不可见）。
- 旧 point id 为 numeric/非 UUID 时，Qdrant `findPointIds` 回退为按 `doc_id` 过滤删除再写，避免旧点残留（数据正确性，MCP 不可见）。
- 重建任务：关停期间 `submit` / `cancel` 被拒绝；硬超时撤销后的终态由 `aborted` 改为 `failed`；终态被撤销的 owner 占用时 busy 文案为「已结束（status=…）」（MCP 可见：`rag_task_*`）。
- `rag_edit_chunk` 在归档签名缺失或与当前签名不一致时直接拒绝，要求先 `rag_update` / `rag_reindex`（MCP 可见）。
- 文档级入口拒绝大写/非规范 UUID（此前 `equalsIgnoreCase` 放行）（MCP 可见）。
- `rag_graph`：裸标题 seed 在多文档同名时返回空图（不再取第一个 section）；同一规范化 `source_path` 出现多个 doc_id 时输出告警（MCP 可见）。
- 链接解析：反斜杠 `source_path` 先按 POSIX 规范化；相对路径越界 `..` 不再被钳制（部分链接由错误命中变为零命中/歧义）（MCP 可见：图 links）。
- `rag_retention_status.lastRun` 不再被 dryRun 覆盖（MCP 可见）。
- 源根为空（疑似挂载失败）时保留墓碑，手动删除的文档在挂载恢复后不再复活（MCP 可见：`rag_list`）。
- 归档写入口收紧：空原文 / 非法 id / null 元数据键抛 `IllegalArgumentException`；归档禁用时 `verifyAllReadable` 抛 `IllegalStateException`（MCP 可见：错误文案）。
- 启动期拒绝非法 / 空 / 越界端口（`OpenAiEndpoint`）；Qdrant 探活被中断时抛错而不是降级为「继续检索」（MCP 不可见，启动可见）。
- `rag_ingest` 回滚清理失败时保留归档（签名为 null，交启动自愈）；单篇 `rag_reindex` 重切前先刷新归档签名（失败不留下旧签名）（MCP 可见：`rag_list` / 回执）。

## 4. 影响面

| 维度 | 影响 |
| --- | --- |
| 接口 | MCP 工具名/参数不变；错误文案局部变化 |
| 数据 | 签名 r8 → 首启一次全量重切；归档索引不再被错误清空 |
| 并发 | 源目录链接根、rebuild 清空后状态、编辑定位 |
| 运维 | 配置不一致 fail-fast；测试不再触碰真实 Qdrant |

## 5. 不做 / 延后

- CI/CD 平台侧实测（缺凭据）；镜像体积优化；多副本 / Spring Cloud。
- 纯风格重命名与已接受行为的改写（逐项记录理由）。
- `DocumentPointsPort` 接口拆分若判定成本高（记录取舍）。

## 6. 验证

- 每任务 TDD + 全量 `mvn test`；独立任务复核；主代理逐行复核。
- 最终：`mvn clean package`、container-it 3/3、JVM 双轮冒烟（扩展：rag_chat 熔断文案、符号链接根保护、归档不可读错误、rebuild 失败续接）。
- 逐文件精读复核所有改动文件。

## 7. Builder-check 裁决（2026-12-14）

- **F-10-1 符号链接源根**：根目录先 `toRealPath()` 解析（链接根按真实目录扫描，watcher 同源）；`follow-symlinks` 只控制根内条目遍历；解析失败（坏链接）跳过该根并告警，不进入 delete-missing。若错：链接根被当作普通目录，最坏多一次重扫。
- **F-9-1 恢复语义**：完整恢复。rebuild 清空成功后、逐篇处理前，批量把归档签名置 null（成功处理的文档随 markIndexed 恢复）；失败/放弃/重启后启动自愈会重切未处理文档。测试断言“清空后失败 → 全部签名 null”。代价：一次 O(N) 归档写；换取不再静默缺向量。
- **F-1-1 / F-11-1 交互**：`spring.ai.vectorstore.type` 与 `rag.vector-store.type` 严格一致（空白/缺失视为默认 `qdrant`）；测试上下文显式设置两者（不关闭自动装配）。若错：配置遗漏时启动失败会被测试立即发现。

## 8. 回滚

- 回退到本轮起点 `47360be`。签名回退再触发一次全量重切（交替），归档兜底。
- 按工作包独立提交，可单包回退。
