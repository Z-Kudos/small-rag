---
title: v0.0.6 设计优化第九轮：精简、安全与逻辑收口
status: done
version: 0.0.6
updated: 2026-12-16
owners: [zjk]
template: docs/templates/design.md
related: [docs/v0.0.6/design/design-optimization-8.md, docs/v0.0.6/plan.md, DEV-MEMORY.md, docs/v0.0.6/design/limitations.md]
---

# v0.0.6 设计优化第九轮

## 1. 背景与范围

- 背景：用户要求“全量检查更新所有代码，逐文件精读精修，精简代码/模块/文档，检查安全与逻辑漏洞，分批修复直到不再发现新漏洞”。188 个 Java 文件（92 主 + 96 测试）分 11 组逐文件完整重读，共 **119 条发现：0 Critical / 5 Important / 114 Minor**。
- 范围：沿用 C 口径（5 项 Important 全修、114 项 Minor 逐项处置、行为变更登记并升签名）；本轮额外执行**精简与卫生**收口：删除死代码/纯转发/重复实现，合并重复文档，检查安全与逻辑边界；结构上不再做无收益的继续拆分（多次拆分后的大类由 SRP 评估，接受并记录理由）。
- 起点：`dfff9b5`（develop，994 单测全绿）。

## 2. 约束

- JDK 25、Spring Boot 4.2.0-RC1、Spring AI 2.0.2、Jackson 3；不新增依赖。
- MCP 工具名与参数不增不改（23/24）；单机单容器；不 push、不打 tag（除非用户要求）。
- 历史轮次文档与 `docs/v0.0.3`–`v0.0.5` 不改；文档精简只在当前值文档内做。
- 密钥不入文件/日志；错误信息只列 env 名。

## 3. 设计要点

### 3.1 工作包与顺序

WP1 正确性与安全（5 Important）→ WP2 精简与卫生（死代码/重复/纯转发/文档精简）→ WP3 测试质量 → WP4 Minor 批量 → WP5 签名 r10、全量验证与文档回写。

审计编号见 workspace `.superpowers/sdd/design-optimization-9/audit/group-N.md`。

### 3.2 WP1 正确性与安全（5 项 Important）

| # | 发现 | 裁决 |
| --- | --- | --- |
| 1 | G3 `RagRebuildRunner` 先清空向量、后失效签名 | 修复：**先失效签名（要求全部成功，失败即中止，不清空）再清空向量**；`invalidateAllSignatures` 改为 fail-closed（任一篇失败抛异常，不吞）。崩溃点任意：签名已失效 → 启动重切恢复，绝无永久丢向量。补测试：失效失败 → 向量未清空 |
| 2 | G5 摘要落盘会重建已消失的归档目录，`verifyAllReadable` 误判 | 修复：索引落盘不得创建归档目录（目录不存在时只告警不写）；`verifyAllReadable` 在目录不存在/为空但摘要非空时返回全部 id 为不可读（预检必须拦住不可逆清空）。补测试 |
| 3 | G5 归档卷不可见（空挂载点）时 reload 重建空索引仍通过预检 | 修复：`ensureLoaded` 重建时若“目录 0 文件而内存摘要非空” → 不重建、告警并保留（卷暂时不可见比真实全删更可能）；与 #2 的预检共同兜底。补测试 |
| 4 | G9 `shutdown()` 终态分支提前释放活动锁，worker 可能仍在 `cleanupOrphans` 写索引 | 修复：释放租约前统一等待 worker 退出（join 有界）；未退出走宽限期，不在存活 worker 上 `takeLease`。补测试 |
| 5 | G10 TTL 清理（`deleteArchive=true`）先删向量后删归档且不复位签名 | 修复：`deleteArchive=true` 时改为调用 `ragService.delete(documentId)`（已崩溃安全：预复位→删向量→删归档），再做墓碑清理；`deleteArchive=false` 分支保持“标记”设计并文档化其语义。补测试：归档删除抛异常后签名为 null |

**结果**：5 项全部落地（T1–T3，2026-12-16）；验证与残余见 `.superpowers/sdd/plan-design-optimization-9/task-*-report.md`。

### 3.3 WP2 精简与卫生

- **死代码/未用成员**：按各组报告删除（如 `SqliteFilters.toNumber` 不可达分支、未用 import/字段、死 API：`RagService.search` 重载/`reindexAll`/`rebuild`/`parentPointUuid` 若无生产调用方则降可见性或删除，测试保留必要时改包内）。
- **重复实现合并**：尾斜杠规范化（三处）、向量库类型白名单（两处）、`withServiceWrite` 模板（RagService 十处）、图 JSON 组装两份、默认分隔符三份定义、`rag_chunks`/`rag_graph` 错误语义助手。
- **纯转发/多余抽象**：`McpToolSupport.snippet` 纯转发一层 → 直接调用 `TextTruncation`；`TaskWorkerHandle` 纯数据持有 → 合并回 `ReindexTask` 或赋予真实职责（复核者裁定）。
- **安全 Minor**：F-1-9（userinfo 端点不入日志：日志脱敏 userinfo）、F-1-6（SQLite 模式下不注册/校验 Qdrant 严格属性，或改为条件校验）、F-8-7（列名白名单复验）、F-10 信任边界（follow-symlinks 文档）。
- **结构判断（GoF/SRP）**：`SourceSyncService`（972 行）、`ChatService`（512 行）、`ReindexTaskService`（874 行）不再继续拆分——多次拆分后剩余职责是同一状态机的协作部分，继续拆只会增加转发层（记录理由，若复核者不同意可再议）。
- **文档精简**：README 双语、DEV-MEMORY、AGENTS、docs/v0.0.6 当前值文档：删除重复段落/过时数字/已完成的旧计划引用，保留可操作信息；历史文档不动。目标：DEV-MEMORY 与 README 各减少重复内容，且所有当前值一致（脚本 grep 自检）。

### 3.4 WP3 测试质量

- 各组测试类 Minor 逐项处置；每个修正用例写明“哪一行生产改动会让它失败”。
- 重点：G4 跨层重复用例、ContextAssembler 极小预算只有上界、名称与断言矛盾；G6/G7 测试缺口；G9 时序测试；G11 评测断言独立性。

### 3.5 WP4 Minor 批量

- 114 项 Minor 逐项处置（修复 / 已修 / 不改 + 允许理由）。
- 必须包含：F-8-1（写入路径也规范化 point id）、F-8-2（不可达分支）、F-8-4（countAsync 替代全量 scroll）、F-6-2（空白折叠含全角空白并复用 Pattern）、F-6-3（宽区补 Tangut 等）、F-6-5（batchSize 契约一致）、F-7-1（默认分隔符单一来源）等。
- 其余按报告逐项。

### 3.6 WP5 签名 r10、验证与文档回写

- `ChunkingSignature.VERSION = "v0.0.6-r10"`（本轮切分相关修正：Setext 下划线缩进、多行段落+下划线、CRLF 围栏、缩进引用/列表优先级、默认分隔符一致性等）。
- 验证：`mvn test`、`mvn clean package`、container-it、JVM 双轮冒烟（脚本重建于 workspace）。
- 文档回写：AGENTS、README 双语、DEV-MEMORY、ROADMAP、limitations、architecture、plan.md、本设计与计划 status。

### 3.9 对外行为变更清单

1. 重建清空前先失效签名（失败中止），崩溃后可恢复。
2. 归档目录不可见时预检拒绝清空、索引不重建空集。
3. TTL（删除归档模式）经 `RagService.delete`，失败/崩溃后可恢复。
4. 关停时活动锁不会在 worker 存活时被提前释放。
5. 切分修正（Setext/CRLF/缩进块/默认分隔符等）→ 签名 r10，一次全量重切。
6. 删除死 API（若无可达调用方）。
7. 日志脱敏（userinfo 端点）与 SQLite 模式下不再因无关 QDRANT_* 配置阻断启动。
8. 文档精简：README/DEV-MEMORY 去重后内容等价或更准确。
9. `rag_chunks` 空结果回执新增 `note` 字段（区分拼错 / 不存在与成功非空；与真实空文档在本层仍同形）。
10. `rag_delete` 重复删除同一文档时 `tombstoneCleaned` 回执由 `false` 变为 `true`（与字段语义一致）。
11. SQLite 写路径拒绝非 UUID point id 并将大写 UUID 规范为小写入库（F-8-1；生产路径恒由 `PointIds` 生成规范 id）。
12. base-url 为编码形态（`/v1%2F`、`/v%31` 等）由运行期 404 改为启动期拒绝（F-1-5）。
13. SQLite 内存库路径（`file::memory:` 系）由静默空库改为构造期拒绝（F-8-8）。
14. 所有 MCP 错误回执统一脱敏（F-2-4：userinfo / Bearer / secret 赋值 / `sk-` / JWT / 长 token → `***`）；服务层失败字符串与持久化任务状态字段同源脱敏。
15. `rag_sync_sources(force=true)` 不再复活已删除（墓碑）文档（F-10-2 裁决：改行为，与 README 的删除承诺一致）。
16. `SEMANTIC_BATCH_SIZE<=0`（及 `batchSize<1`）由静默钳制改为 `IllegalArgumentException`（F-6-5）。
17. snippet 截断把全角空格等 Unicode 空白折叠为单个空格（F-6-2；不影响切分签名）。

## 4. 影响面

| 维度 | 影响 |
| --- | --- |
| 接口 | MCP 工具名/参数不变；错误语义局部一致化 |
| 数据 | 签名 r10 → 首启一次全量重切 |
| 并发 | 重建/关停/保留清理的锁顺序 |
| 运维 | SQLite 模式不再受 Qdrant 配置阻断；日志脱敏 |

## 5. 不做 / 延后

- CI/CD 平台侧实测（缺凭据）；镜像体积优化；多副本 / Spring Cloud。
- 继续拆分 SourceSyncService/ChatService/ReindexTaskService（记录 SRP 理由）。
- 纯风格重命名与已接受行为的改写。

## 6. 验证

- 每任务 TDD + 全量 `mvn test`；独立任务复核；主代理逐行复核。
- T9 终验（2026-12-16）：`mvn test` **1101** 全绿、`mvn clean package` 通过；container-it **3/3**；JVM 双轮冒烟 **26/26**（SQLite + 确定性 mock embedding/chat：第一轮 23 工具跑 ingest→search→query→chunks→graph→edit chunk→delete chunk→异步 reindex→task status；第二轮 24 工具验证 r10 首启全量重切、检索仍命中、任务快照恢复与 `rag_chat`）。签名 `v0.0.6-r10` 已落代码（`versionIsR10` 先 RED 后 GREEN）。
- 文档自检：当前值一致性 grep。

## 7. 回滚

- 回退到本轮起点 `dfff9b5`。签名回退再触发一次全量重切（交替），归档兜底。
- 按工作包独立提交，可单包回退。
