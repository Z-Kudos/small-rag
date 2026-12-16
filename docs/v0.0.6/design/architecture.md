---
title: v0.0.6 架构与设计要点（CI/CD、标签、有效期、内存）
status: draft
version: 0.0.6
updated: 2026-12-16
owners: [zjk]
template: docs/templates/design.md
related: [README.md, docs/v0.0.6/plan.md, docs/v0.0.6/adr/0001-ci-tagging-and-retention.md]
---

# v0.0.6 架构与设计要点

> 说明 v0.0.6 新增的 CI/CD、标签、TTL 与内存优化如何嵌入既有单机 RAG 架构。

## 1. 背景与范围

- 背景：v0.0.5 已发布并冻结；本版本补齐工程化与数据治理能力，并在第四至九轮设计优化中调整切分口径（overlap 全宽当量、SEMANTIC 签名纳入 Embedding 模型身份与 endpoint、TextWeights 按 code point 计量、Markdown 解析与切分边界修正、canonical 转义、连续标题祖先文本进向量、空白片段与超长单行处理、句界/缩写/撇号/增补平面宽区、frontmatter 已知键、overlap 尾部上限、semantic 合并空白规范化、第九轮结构解析修正），签名升 `v0.0.6-r10`。
- 范围：双平台 CI/CD、文档分类 / 标签与过滤、向量数据有效期、运行时内存治理、结构拆分与审计收口、版本切换与文档治理。
- 不做：改切分策略与配置项、调用 Chat 模型、引入 Spring Cloud、镜像体积优化；切分算法修正与签名修订见各轮 `design-optimization-N.md` 的对外行为变更清单（第四至九轮，`§3.9` / `§3.7` / `§3.8`）。

## 2. 约束

- 版本 / 依赖约束：JDK 25、Spring Boot 4.2.0-RC1、Spring AI 2.0.2；`maven.compiler.proc=full`；Jackson 3（`tools.jackson.*`）。
- 运行环境约束：单容器三进程（app + Qdrant + llama.cpp）共享内存；Gitee Go `build@maven` 最高 JDK 17，需在容器内构建。
- 兼容性约束：MCP 工具从 19 增至 23，旧工具签名保持向后兼容（新增参数为可选）；TTL 默认关闭。

## 3. 设计要点

### 3.1 CI/CD 分类打标签

- GitHub Actions：`ci.yml` 先输出 version / environment / image_tags；`publish-image.yml` 推 GHCR；`release.yml` 校验 tag 与 pom 一致后建 Release；`auto-label.yml` 给 PR/Issue 打标签。
- Gitee Go：流水线位于 `.workflow/`（非 `.gitee/workflows/`）；JDK 25 通过 `maven:3.9-eclipse-temurin-25` 容器构建；PR 打标签调 Gitee Open API，Issue 由 `scripts/gitee-webhook-labeler.py` 处理。
- 镜像分类：`develop` → `<version>-SNAPSHOT` / `dev-<sha>`；`release/*` → `<version>-rc.<build>`；`main` → `<version>`；tag `vX.Y.Z` → `<version>` + `v<version>` + `latest`（GitHub/Gitee 双平台一致；工作流提取项目版本时必须锚定 `small-rag` artifactId，`grep -m1` 会命中父 POM 版本）。

### 3.2 文档标签与过滤

- 元数据：`DocumentTags.normalize` 在 `RagService.baseMetadata` 把业务 `tags`、`category` 与 `frontmatter_tags` 统一为 `tags`（`List<String>`）与 `category`（单值字符串）。
- 过滤：`RagService.searchInternal` 把 `tags IN [...]` 与 `category EQ`、`chunk_type=child` 以 `AND` 组合；放大候选倍数保证过滤后召回量。
- 后端：Qdrant 的 `IN` 映射为 `Match.Any`；SQLite 的 `SqliteFilters` 扩展为支持数组字段的 IN/EQ。

### 3.3 向量数据有效期

- 配置：`rag.retention.*`（env `RAG_RETENTION_*`），默认关闭，TTL 90 天。
- 判定：归档摘要 `updatedAt`（与写入向量的 `ingested_at` 同步刷新）与 `now - ttl` 比较。
- 清理：`RetentionCleanupService` 的 daemon 定时线程与 MCP 手动入口共用逻辑；按 `doc_id` 删向量、可选删归档、清导入墓碑；`IndexActivityGuard.RETENTION` 保证与重建 / 目录导入互斥。

### 3.4 内存治理

- 容器：`mem_limit=4g`（remote-only 可降到 1536m）。
- JVM：显式 `-Xmx1024m` + `MaxMetaspaceSize` / `MaxDirectMemorySize` / `-Xss512k` + `ExitOnOutOfMemoryError`，替代 `MaxRAMPercentage=75`。
- llama.cpp：ctx 8192 → 4096，KV Cache q8_0，线程默认 2。
- Qdrant：常驻内存 60% 上限、搜索 / 优化 / indexing / service workers 线程上限。
- SQLite：`cache_size=-4000`、`mmap_size=0`。
- 代码：`ChunkCatalog.findByPointId` 定点查询替代全库扫描；snippet 先截断再归一化，避免长文本整段复制。

## 4. 包结构

- `rag/metadata/`：`DocumentTags`（规范化）、`TagService`（设置 / 统计）。
- `rag/retention/`：`RetentionCleanupService`（定时 + 手动清理）。
- `mcp/`：`RagRetrievalTools` / `RagTaskTools` / `RagSourceTools` / `RagGraphTools`（共 19）+ `TagMcpTools`（2）+ `RetentionMcpTools`（2），可选 `RagChatMcpTools`（`rag_chat`，开启后共 24），统一由 `McpServerConfig` 显式注册，错误收敛走 `McpToolSupport`。
- `rag/chat/`：`ChatService`（检索 → 上下文 → 独立 Chat 模型；会话 LRU 与归档持久化）、`ChatCallBreaker`（模型调用熔断）。
- `rag/` 核心：`RagService`（公开门面 + 单篇写；死重载已删除，重建入口只经 `RagRebuildRunner`）、`RagSearchService`（检索 / 父块展开 / MMR）、`ContextAssembler`（上下文预算与锚点截断）、`DocumentReindexer`（单篇切分 / 写入 / 写栅栏）、`RagRebuildRunner`（重建 / 归档重切）、`ResilientCallBreaker`（统一熔断装配）、`Exceptions`（领域异常根因消息统一；`redactSecrets` 是脱敏唯一实现，MCP 出口与服务层写点共用）。
- `rag/archive/`：`DocumentArchive`（原文读写 / 公开 API / 批量签名失效）+ `ArchiveSummaryIndex`（`index.json` 加载 / 重建 / 条目语义校验 / 显式 reload / 脏标记 / 批量落盘 / 指纹映射）+ `ArchiveMetadata`（`ArchivedDocument` / `ArchivedDocumentSummary` 共用的 metadata 不变量）。
- `rag/reindex/`：`ReindexTaskService`（调度 / 看门狗 / 续接）+ `ReindexTask`（状态机 / 业务字段）+ `TaskSnapshotWriter`（快照捕获 / 序号 / 落盘）+ `TaskWorkerHandle`（worker 线程 / 取消作用域 / 租约交接）+ `ReindexTaskRegistry`（内存表 / LRU）+ `ReindexStateStore`（快照与检查点；Qdrant / SQLite 后端）。
- 已删除：`WriteGate`（纯转发层）——`IndexActivityGuard.acquireServiceWrite/releaseServiceWrite` 是唯一写门控协议。
- `rag/sources/`：`SourceSyncService`（状态 / 墓碑 / 调度）+ `SourceScanner`（扫描；符号链接根 `toRealPath` 解析、重复/嵌套根拒绝）+ `SourceWatcher`（watcher 生命周期；缺失根告警，源根重建后不自动恢复，依赖定时扫描）。
- `rag/chunking/`：`ChunkingService`（策略分发）+ `ChunkingSettings`（有效配置 / 默认分隔符 / 窗口的解析层，服务与签名共用）+ `ChunkingSignature`（签名）+ `MarkdownChunker`（编排）+ `MarkdownDocumentParser`（frontmatter / 块 / 分节）+ `OversizedBlockSplitter`（超长块拆分）+ `ChunkWindow`（窗口归一化）+ `TextWeights`（全宽当量）+ `TextTruncation`（码点边界截断统一）。
- `rag/graph/`：`ChunkGraph`（图模型 / 常量 / 公开门面）+ `ChunkGraphBuilder`（全量建图 / `fromSearchHits`）+ `OnDemandGraphExpander`（按需 BFS / 懒 links 索引）+ `LinkResolver`（链接解析）；`FullGraphExpander`（无向扩展）已移入测试源集，仅作全量图 oracle，无生产调用方。
- `rag/vectorstore/`：`QdrantScrolls`（分页防环）、`QdrantFutures`（等待并超时取消）、`MetadataValues`（双后端数值归一为 Long/Double）、`ParentPoint`（向量防御性拷贝）、`SqliteSupport`（schema 版本 / 迁移 / 表达式索引）、`PointIds`（UUID 解析与规范化）、`CleanupResult`（双后端清理回执）。
- `config/`：`QdrantCollectionManager`（集合 ensure、维度校验、payload 索引、失败后台重试、调度器所有权；仅在 qdrant 模式装配）、`QdrantProperties`（配置校验只在 qdrant 模式注册，SQLite 模式不因未使用的 `QDRANT_*` 阻断启动）、`OpenAiEndpoint`（`/v1` 判定与端口校验，编码形态路径启动期拒绝）、`OpenAiHttpTimeouts`（OpenAI HTTP 超时构造）。
- `.github/workflows/`、`.workflow/`、`scripts/gitee-webhook-labeler.py`：CI/CD 与自动打标签配置 / 脚本。

## 5. 关键数据流

1. 入库：`rag_ingest(text, {tags, category})` → `baseMetadata` 归一化 → 向量 payload 写入 `tags` 数组 / `category` 单值 → 归档保存业务元数据。
2. 过滤检索：`rag_search(query, tags, category)` → `searchInternal` 构造 `AND(chunk_type=child, tags IN, category EQ)` → 向量库过滤 → 命中结果。
3. TTL：定时触发 / MCP `rag_cleanup_expired` → 取归档摘要 → 过滤 `updatedAt < cutoff` → 获取活动锁 → 按 `doc_id` 删向量 + 可选归档 → 释放锁 → 返回统计。

## 6. 影响面与限制

| 维度 | 影响 |
| --- | --- |
| 接口 | MCP 工具 19 → 23；`rag_search` / `rag_query` 新增可选 `tags` / `category` 参数 |
| 数据 | chunk payload 新增 `tags` 数组 / `category`；归档元数据新增 / 更新对应字段 |
| 兼容性 | 新参数为可选，既有调用不受影响；TTL 默认关闭；签名升 `v0.0.6-r10`（第四至九轮累计：overlap 全宽当量、SEMANTIC 模型身份与 endpoint、code point 计量、Markdown 解析与切分边界修正、canonical 转义、长度前缀编码、连续标题祖先文本、空白片段与超长单行处理、句界/缩写/撇号、增补平面宽区、frontmatter 已知键、overlap 尾部上限、semantic 合并空白规范化、第九轮结构解析修正）触发一次全量重切 |
| 运维 | 需配置 Registry / PAT / Webhook；内存参数可用同名 env 覆盖；容器限额需按宿主规格调整 |

## 7. 回滚与演进

- 回滚方式：TTL 设 `RAG_RETENTION_ENABLED=false` 即回到无清理行为；内存 env 回退到旧值（`MaxRAMPercentage=75`、ctx 8192）；CI/CD 配置回滚到上一版本文件。
- 后续演进：SQLite 后端的过滤索引（Qdrant 六字段 payload 索引已完成）；TTL 物理清理改用后端条件删除以减少逐文档调用；图查询改为按需遍历而非全库构建。
