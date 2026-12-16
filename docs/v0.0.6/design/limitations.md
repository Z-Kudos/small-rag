---
title: v0.0.6 已知限制与风险
status: draft
version: 0.0.6
updated: 2026-12-16
owners: [zjk]
template: docs/templates/design.md
related: [README.md, docs/v0.0.6/plan.md, docs/v0.0.6/adr/0001-ci-tagging-and-retention.md]
---

# v0.0.6 已知限制与风险

> 列出 v0.0.6 新增能力的限制与风险，供部署与容量评估参考。

## 1. 背景与范围

- 目标：记录 CI/CD、标签过滤、TTL、内存优化与可选 Chat 的限制与风险。
- 范围：仅本版本新增部分；既有 v0.0.5 限制见冻结目录 `docs/v0.0.5/design/limitations.md`。

## 2. 约束

- 单机单容器单端口；TTL 依赖进程内互斥锁，不支持多副本。
- Gitee Go 凭据 / registry 依赖平台配置；GitHub 镜像发布依赖 GHCR 权限。

## 3. 限制清单

### CI/CD

| # | 限制 | 触发条件 | 影响 | 缓解 |
| --- | --- | --- | --- | --- |
| C1 | Gitee Go 的内置变量 / `GITEE_PARAMS` 跨阶段传递未在本机实测 | 使用 Gitee Go 流水线 | 镜像 tag 分类可能需按实例微调 | 用单个 shell step 内完成构建 + 打标签 + 推送，避免跨阶段 |
| C2 | Gitee `build@maven` 不支持 JDK 25 | 选内置 Maven 插件 | 构建失败 | 在 `maven:3.9-eclipse-temurin-25` 容器内构建 |
| C3 | PR/Issue 自动打标签需要预建 label | label 不存在 | Gitee / GitHub API 报错 | 按工作流注释预建 label |
| C4 | Issue 打标签需常驻 Webhook 服务 | Gitee Go 无 issue 触发器 | 不部署脚本则 Issue 不会自动打标签 | 部署 `scripts/gitee-webhook-labeler.py` |

### 文档标签与过滤

| # | 限制 | 触发条件 | 影响 | 缓解 |
| --- | --- | --- | --- | --- |
| T1 | ~~Qdrant `tags` / `category` 无 payload 索引~~ **已解决**（六字段 keyword 索引） | — | 标签 / 分类过滤走索引，扫描成本不再随数据量线性上升 | SQLite 后端仍按 SQL 过滤，规模大时受页缓存限制 |
| T2 | `tags` 过滤是“命中任一”，无 AND 语义 | 需同时命中多标签 | 结果偏宽 | 用 `category` 做单值精确约束 |
| T3 | `rag_set_tags` 会整篇重切 | 修改标签 | 大文档有 EMBEDDING 耗时 | 低峰期操作；该路径为同步重切，不受重建任务看门狗保护 |
| T4 | 旧归档元数据未含 `tags` 数组 | 从 v0.0.5 升级 | 需重切后才可过滤 | 签名升 v0.0.6-r10 触发一次全量重切 |
| T5 | chunk 元数据 `wikilinks` 为字符串数组（与 `links` 一致） | 读取存量片段 / 旧客户端 | `rag_search` 的 `hit.metadata` 原样返回该字段，按字符串处理的客户端会解析失败 | 客户端接受数组；该字段不参与切分签名，存量片段在下次重切前可能仍是旧字符串形态 |

### 向量数据有效期

| # | 限制 | 触发条件 | 影响 | 缓解 |
| --- | --- | --- | --- | --- |
| R1 | 归档 `updatedAt` 在 `markIndexed` 时刷新 | 重新索引旧文 | 语义是“最后入库时间”而非“创建时间” | 需要创建时间语义时另加字段并升索引版本 |
| R2 | 清理期间重建 / 目录导入被跳过 | 活动锁被占用 | 当轮不清理 | 下轮自动重试 |
| R3 | `delete-archive=false` 时过期文档可能重复进入统计 | 只删向量留归档 | 标记缺失时同一文档每轮重复触发删除调用并占用 `max-documents-per-run` 配额 | 已由 `_retention_vectors_deleted_at` 标记缓解：归档 `updatedAt` ≤ 标记时间时跳过（`deleteArchive=true` 时忽略标记）；归档文件缺失时 `markMetadata` 移除陈旧摘要并告警，TTL 不再每轮重复计数；写不进标记时只告警，仍建议调大 TTL 或开启删除归档 |
| R4 | 无归档文档（归档目录不可写）无法 TTL | 归档降级关闭 | 向量不会被清理 | 保证归档目录可写 |
| R5 | 归档运行期写入失败后标志降为禁用并保留到进程重启 | 运行中目录权限变化 / 磁盘故障 | 自动重切与 TTL 清理不可用，后续归档写入静默跳过 | 恢复目录可写后重启进程 |

### 内存

| # | 限制 | 触发条件 | 影响 | 缓解 |
| --- | --- | --- | --- | --- |
| M1 | ctx 4096 + q8 KV Cache 可能截断超长 chunk | chunk 超过 token 上限 | Embedding 被截断 | 通过 `EMBEDDING_CTX_SIZE` 调回 8192 |
| M2 | Qdrant 常驻内存 60% 可能影响大集合性能 | 大规模向量 | 查询延迟上升 | 通过同名 env 调整或关闭配额 |
| M3 | `mem_limit` 过小导致进程 OOM | 宿主规格低 | 容器被 kill | 按实际规格调整 `MEM_LIMIT` / `JAVA_OPTS` |
| M4 | SQLite 页缓存 4MB 在大批量扫描时偏小 | 大批量重建 | 磁盘 IO 增多 | 调大 `cache_size`（需改代码） |
| M5 | 启动时校验 SQLite 实存向量维度需一次有界全表扫描 | 大库首次启动 | 启动略慢 | 只读 BLOB 长度、`DISTINCT ... LIMIT 2` 提前结束；为它加表达式索引会升 schema 版本并增加写维护成本，故接受扫描 |

### 并发写入

| # | 限制 | 触发条件 | 影响 | 缓解 |
| --- | --- | --- | --- | --- |
| W1 | 单篇写门控已下沉服务层（租约 + `ownerThread` 线程绑定），最低层写入口（`DocumentReindexer.reindex`、`RagRebuildRunner.reindexArchived`）自门控；残余仅限直接调用私有实现 | 重建/清理进行中经非 MCP 途径写入 | 归档与向量分叉 | 生产入口与内部写入口均已门控（`service-write:*` 快速失败，嵌套复用外层租约）；私有实现调用须自觉遵循活动锁纪律 |
| W2 | ~~语义切分签名含 Embedding 模型名但不含 endpoint~~ **已解决**（endpoint 已入签名） | — | 换端点同样触发全量重切 | 模型名 / 端点分别经 `EMBEDDING_MODEL` / `EMBEDDING_BASE_URL` 单一来源配置 |
| W3 | 看门狗硬超时后按宽限期强制释放任务锁 | 工作线程未在 join 超时内退出 | 旧线程可能尚未退出（写权限已撤销，栅栏在每次库变更前校验，已进入的写在途调用仍可能完成） | 宽限期按在途写超时取整；释放后旧任务不再获得新写权限，新任务可接管 |
| W4 | 看门狗线程同步落盘任务快照 | 状态后端响应慢 | 撤销后的锁释放与状态重载被推迟 | 有界于一个后端请求超时（Qdrant `request-timeout-ms` / SQLite `busy_timeout`），不丢数据；已接受 |

### 可选 Chat 对话

| # | 限制 | 触发条件 | 影响 | 缓解 |
| --- | --- | --- | --- | --- |
| CH1 | 归档目录可用时会话历史持久化到 `<archive-dir>/.chat/sessions.json`（每轮问答后原子写、启动时加载、同样上限；无 fsync、每轮全量重写、启动加载不设上限，F-10-3）；归档禁用 / 不可写时仅保存在内存（每会话 10 轮、累计 ≤ `rag.chat.max-history-chars` 字符、最多 100 会话；单条先截断 4000 字符） | 归档不可用时的进程重启；崩溃；多实例 | 归档不可用时历史丢失；崩溃可能丢最后一轮，无法续接旧会话 | 保证归档目录可写；重要上下文由调用方在问题中重述；不支持多副本 |
| CH2 | Chat 端点与模型名不参与切分签名 | 切换 Chat 服务 | 只影响回答风格，不影响向量与检索 | 改 `CHAT_MODEL` / `CHAT_BASE_URL` 后重启即可，无需重切 |
| CH3 | `rag_chat` 依赖外部生成模型；模型调用经 `ChatCallBreaker` 熔断（`rag.chat.breaker.*`，慢调用阈值默认 10s，与检索熔断同值） | Chat 服务不可用 / 超时 | 熔断打开时工具快速失败（`对话模型暂时不可用`），否则返回错误 JSON | 修复 Chat 端点；`rag_search` / `rag_query` 不受影响 |
| CH4 | Chat 配置无回退；`CHAT_BASE_URL` 必须含 `/v1`（启动校验） | 开启但缺少 `CHAT_*` 三项或 base-url 不含 `/v1` | 启动失败 | 显式提供 `CHAT_BASE_URL` / `CHAT_API_KEY` / `CHAT_MODEL`，或保持关闭 |

### 第九轮残余（设计优化 9，2026-12-16）

| # | 限制 | 触发条件 | 影响 | 缓解 |
| --- | --- | --- | --- | --- |
| O1 | `ArchiveSummaryIndex.persist` 的检查-创建 TOCTOU：`isDirectory` 通过后、`createDirectories` 前目录被外部并发删除，仍会被复活（T2 残余） | 外部进程与索引落盘同时删 / 建归档目录 | 索引可能写回一个本应不可见的目录；落盘失败可重建 | 内部调用由 `DocumentArchive` 监视器串行化；确定性“删后落盘”路径已修复，此窗口需外部并发删除者，已接受 |
| O2 | 脱敏 URL-userinfo 的 scheme 限长 32（ReDoS 取舍，N-2） | scheme 超过 32 字符的 `scheme://user:pass@host` | 该形态不被脱敏 | 真实 scheme 远短于 32；超长输入仍保持有界耗时（对抗输入实测 ≤40ms） |
| O3 | 脱敏模式残余（N-3）：空格分隔令牌（`token abc…`）与被空格切断的 Bearer 后段 | 错误文本含此类形态 | 后段可能原样透出 | 已知边界；覆盖需结构化解析。服务端日志中的原始异常同样不脱敏（既定边界） |
| O4 | 关停闩锁边界仍绑定常量 `SHUTDOWN_WAIT_MS`（F-9-7） | 关停与 worker 退出竞态 | 边界用例依赖有界墙钟轮询，非确定性 | 正确路径立即返回；修复为守卫式，无确定性用例 |
| O5 | 全新进程面对不可见卷与空安装不可区分 | 归档卷暂时不可见且内存 / 磁盘都没有摘要 | 无法判断“真空库”还是“卷丢失” | 无任何路径在空摘要时清空向量（`rag_rebuild` 预检拒绝、启动重切 no-op） |
| O6 | `SourceStateStore` 保存前重读 latest 是一次完整解析（F-10-9） | 大状态文件 | 保存多一次解析成本；状态键序变化会重写一次 | 用首读快照会丢并发墓碑，故保留重读 |
| O7 | `removeFromState` 无法区分“条目丢失”与“从未纳入”（F-10-8） | 状态文件缺条目 | 返回值只能保守处理 | 无需墓碑的两种情况都返回 true（不误告警） |
| O8 | `SemanticTextChunker` 的 SRP 与 `ReindexTask` 状态机形态（F-6-8、F-9-5） | 维护 / 扩展 | 类内职责偏多 | 已评估：拆分会增加转发层且无行为收益，接受并记录 |
| O9 | 退化表格输入：表头行仅一个 `|` 时按 0 列处理（r9 判为 TABLE） | 表头为孤立的 `\|` | 分类与 r9 不同 | GFM 对此行为本身未定义、无现实输入；r10 签名已覆盖该分类变化 |

## 4. 影响与缓解

- 升级到 v0.0.6 会因签名版本变化触发一次全量重切；语料越大耗时越久，需在低峰期升级。
- TTL 默认关闭，不会主动删除存量数据；开启前建议先用 `rag_cleanup_expired()` 预演核对命中量。
- 内存相关 env 均可在部署时覆盖，回退路径清晰。

## 5. 演进

- Qdrant 六字段（`doc_id` / `parent_id` / `heading_path` / `chunk_type` / `tags` / `category`）payload 索引已完成；SQLite 后端 `heading_path` 已建部分表达式索引（`PRAGMA user_version=1` 迁移），其余过滤列仍待规模增大后评估，以降低扫描成本。
- TTL 改用后端条件删除 + 分页枚举，降低逐文档调用开销。
