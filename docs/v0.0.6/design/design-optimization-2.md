---
title: v0.0.6 设计优化第二轮：租约令牌、性能去二次方、健壮性与权重计量
status: review
version: 0.0.6
updated: 2026-12-12
owners: [zjk]
template: docs/templates/design.md
related: [docs/v0.0.6/plan.md, docs/v0.0.6/design/design-optimization.md, docs/v0.0.6/design/limitations.md, DEV-MEMORY.md]
---

# v0.0.6 设计优化第二轮

## 1. 背景与范围

- 背景：第一轮设计优化已完成（282 单测全绿）。本轮处理其延期项与审计残余（用户选定 1–7 全做）。
- 目标：
  1. `IndexActivityGuard` 令牌式释放（ABA 防护）。
  2. 切分与上下文拼装的二次方热点去化（免拷贝计量、运行长度）。
  3. SQLite 检索有界 top-K 堆。
  4. 归档目录运行期不可写时降级。
  5. `MarkdownChunker.groupLines` 空行组边界修正。
  6. `TextChunk` 正文非空显式校验。
  7. `TextWeights` 按 code point 计量并补增补平面 CJK（改变切分结果）。
- 非目标：不改检索排序语义、不改 MMR、不改 TTL、不加依赖、不改 MCP 工具名与参数。
- 已接受代价：第 7 项改变切分口径，签名升 `v0.0.6-r3`，升级首启一次全量重切（用户已批准）。

## 2. 约束

- JDK 25、Spring Boot 4.2.0-RC1、Spring AI 2.0.2、Jackson 3、单实例进程内互斥、只暴露 18080。
- `develop` 分支提交，不 push、不打 tag；`docs/v0.0.3`–`v0.0.5` 冻结。

## 3. 设计

### 3.1 租约令牌（`IndexActivityGuard`）

- 现状：`tryAcquire(label)` 返回 boolean，`release(label)` 按**标签内容**比较清空；过期持有者的二次释放可释放新持有者的同名锁（ABA）。`SOURCES`/`RETENTION` 为可复用常量标签。
- 决策：引入 `Lease` 句柄。`tryAcquire(String label)` 返回 `Optional<Lease>`；内部 `AtomicReference<Holder>` 存 `(label, token)`，`token` 为每次获取新建的对象；`release(Lease)` 仅当当前 Holder 的 token **引用相等**时清空。`owner()`/`isHeldBy(label)` 语义不变（诊断与自检用）。
- 备选：① 仅加 generation 计数器并仍按标签释放——调用方拿不到 generation，无法区分；② 全面改为 `try-with-resources` 独占作用域——重建任务的锁在 worker/看门狗/关停线程间交接，作用域无法贯穿，需保留显式交接。选 Lease 句柄。
- 调用点改造：`McpToolSupport.guardedWrite`、`SourceSyncService.sync`、`RetentionCleanupService.cleanup`、`ChunkingReindexRunner.run` 用局部 lease（finally 释放）；`ReindexTaskService` 的 `Task` 持有 `Lease` 字段，由提交/恢复/续接线程获取，worker/看门狗/宽限/关停按字段释放。
- 影响：内部 API 变更（`tryAcquire` 返回类型、`release` 参数），无 MCP 接口变化；测试覆盖“过期租约重复释放不得释放新持有者”。

### 3.2 去二次方性能

- `TextWeights` 新增 `fitChars(String text, int from, double maxWeight)`；原 `fitChars(text,max)` 委托 `from=0`。
- `TextChunker`：以起点索引直接计量，不再每轮 `substring(from)` 拷贝（步长仍按权重，词边界回退逻辑不变，`advance` 以 `Math.min(to - from, …)` 夹取）。
- `MarkdownChunker`：`SemanticMerge` 与 `chunkSection` 维护运行权重（加入块时累加分隔符+块权重，flush 清零），不再每次 `textLength(buffer)` 全量重扫。
- `SemanticTextChunker`：`merge` 维护 `currentWeight` 增量；缩写判断改为在 `StringBuilder` 尾部逐字符比对，不再 `pending.toString()` 拷贝。
- 语义等价由既有切分测试锁定（输出必须逐字不变）。

### 3.2.1 SQLite 有界 top-K

- `SqliteVectorStore.similaritySearch` 改为容量 `topK` 的最小堆（键：分数升序、插入序号降序，保证并列时与旧稳定排序一致），扫描时只保留命中阈值的候选，最后出堆降序。
- 结果等价性由既有排序/阈值测试锁定；新增大候选集并列分数顺序断言。

### 3.3 归档运行期降级

- `DocumentArchive`：`save`/`markIndexed` 写入失败时置 `enabled=false` 并告警后重抛（当前操作仍失败，但后续操作降级为只告警：自动重切关闭、目录导入拒绝），不再带病反复失败。
- 备选：静默吞掉——不可取，会丢数据。

### 3.4 空行组修正

- `groupLines` 以显式 `hasLine` 标记判断组内是否有行，替代 `StringBuilder.isEmpty()`；纯空行组不再被丢弃，超长代码/数学块不会整体消失。
- 单行超预算转 `TextChunker` 时预算取 `Math.max(1, (int) budget)`。

### 3.5 `TextChunk` 正文校验

- 紧凑构造器：`text = Objects.requireNonNull(text, "text 不能为 null")`（空白串允许，见 §7），与 metadata 防御拷贝并存。

### 3.6 权重计量（code point）

- `weight`/`fitChars`/`fitCharsBefore` 统一按 code point 迭代（UTF-16 索引作为返回值），`isWide(int codePoint)` 覆盖既有区间与增补平面：`0x20000–0x2FFFD`、`0x30000–0x3FFFD`、谚文 Jamo `0x1100–0x11FF`。
- 代理对字符由 0.5 变 1.0，切分结果变化 → 签名 `v0.0.6-r3`。
- 备选：不补增补平面（现状）——与 AGENTS“CJK=1”不符，已批准修正。

## 4. 影响面

| 维度 | 影响 |
| --- | --- |
| 数据 | 第 7 项签名变更 → 升级首启全量重切；其余无数据格式变化 |
| 接口 | MCP 工具名/参数不变；`IndexActivityGuard` 内部 API 变更（Lease） |
| 并发 | 租约释放不再可能误放他人锁；其余并发语义不变 |
| 文档 | AGENTS/README/DEV-MEMORY/limitations 同步 `v0.0.6-r3` 与租约说明 |
| 运维 | 大语料升级需低峰期（同 r2） |

## 5. 验证

- 单测：租约 ABA 用例、切分等价回归、SQLite 并列顺序、归档降级、空行组、TextChunk 校验、权重增补平面；
- `mvn test` 全量；`mvn clean package`；
- `mvn verify -Pcontainer-it`（Qdrant）；JVM 冒烟（SQLite + Ollama）复跑 16 断言；
- 变更文件与调用链逐文件精读复核。

## 6. 回滚

- 回退到 `caabefd`。签名回退会再次触发全量重切（交替），可接受；原文由归档兜底。

## 7. Builder-check 裁决（2026-12-12）

- **增补平面权重**：`isWide(int codePoint)` 仅对增补平面 CJK（`0x20000–0x2FFFD`、`0x30000–0x3FFFD`）与谚文 Jamo（`0x1100–0x11FF`）判宽；**非宽字符的增补码点保留代理对语义 0.5**（如 emoji），其余 0.25。理由：最小化行为变化，只修正 CJK 少计。
- **归档降级触发面**：仅文档文件写入失败（`save`/`markIndexed`）置 `enabled=false` 并重抛；`persistIndex` 失败维持只告警（索引可由文件重建）。标志保留到进程重启；在途任务按“启动即无归档”的既有降级模式继续（归档本就可选），记入 `limitations.md`。
- **TextChunk 校验**：只拒绝 null（`requireNonNull`，文案“text 不能为 null”），空白串允许——否则与 §3.4 的空行组保留冲突。
- **冒烟清单**：以 `audit-verification.md` V4 断言清单为准；执行计划把 16 断言脚本写入 SDD workspace 复用（不入仓库）。
