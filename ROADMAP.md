---
title: ROADMAP
status: done
version: 0.0.6
updated: 2026-12-21
owners: [zjk]
related: [docs/v0.0.7/plan.md, docs/v0.0.6/plan.md, DEV-MEMORY.md]
---

# ROADMAP

> 当前开发版本 `0.0.7`（规划中，2026-12-21 从 v0.0.6 切换）；上一版 `v0.0.6` 已发布（`main` tag `v0.0.6`）。签名 `v0.0.7`、1135 单测全绿。
> v0.0.7 的主题待定，候选范围见 [`docs/v0.0.7/plan.md`](docs/v0.0.7/plan.md)。
> 工作包与验收细节见 [`docs/v0.0.6/plan.md`](docs/v0.0.6/plan.md)。

## 1. 版本目标

- v0.0.4 主题：**单机轻量化**——保留完整 RAG，移除分布式基础设施（已发布）。
- v0.0.5 主题：**切片图谱与编辑管理**——让 AGENT 通过 MCP 操作和编辑 chunk，支持 AGENT 编辑管理知识库。

- 单模块、单容器、单端口。
- 无 Spring Cloud / Gateway / Config Server / Consul / Redis / Redisson。
- 保留 MCP、Qdrant、4 种切分、Parent-Child、目录导入、异步重建/看门狗、归档。

## 1.0 v0.0.6 版本目标与验收（已发布）

- 主题：**CI/CD 与分类打标签、向量数据有效期、内存优化**（另含 Web 控制台与 JWT 认证）。
- 目标（全部可验证）：
  1. GitHub Actions 四个工作流（CI / 镜像发布 / Release / 自动打标签）与 Gitee Go 两个流水线可用；镜像按分支/标签分类打 tag；PR/Issue 自动分类打标签。
  2. RAG 文档支持 `tags` / `category` 元数据，`rag_search` / `rag_query` 可按标签过滤；新增 `rag_set_tags` / `rag_list_tags`，MCP 工具 19 → 23。
  3. `rag.retention.*` TTL（默认关闭）+ 定时清理，MCP `rag_cleanup_expired` / `rag_retention_status`；清理与重建 / 目录导入互斥。
  4. 内存治理：容器 `MEM_LIMIT`、JVM 显式内存池、llama.cpp KV Cache/线程、Qdrant 配额、SQLite 页缓存、chunk 定向查询。
  5. Web 控制台：单用户 JWT 登录（Spring Security，Web API / WebSocket / MCP 共用；访问令牌自动续期 + 可撤销永久令牌）、Vue 3 前端（对话 / Wiki / 配置）、WebSocket 流式对话并支持退化 SSE、Wiki 浏览归档文档。
  6. `mvn clean package` 通过、`mvn test` 全绿（2026-12-20 Web 控制台后实测 1135）；README 双语、DEV-MEMORY、AGENTS、ROADMAP 同步。
- 签名升 `v0.0.6-r10`（在 r9 的基础上：Markdown 结构解析边界修正、recursive 默认分隔符单一来源、宽度表与句首引号回挂）：升级触发一次全量重切，归档自动兜底。
- 设计优化第四至九轮已完成（2026-12-16）：每轮全量精读 + Important 全修 + Minor 逐项处置（第九轮 188 个 Java 文件，0 Critical / 5 Important / 114 Minor）；签名 r5–r10 各触发一次全量重切。
- 红线保持：默认不调用 Chat/生成模型（`rag_chat` 与 Web 对话为可选）；不引入 Spring Cloud；单机单容器单端口。

## 1.1 v0.0.5 版本目标与验收（已发布）

- 主题：**切片图谱与编辑管理**——AGENT 可浏览 chunk 树、查看/编辑/删除 chunk、导出图 JSON；编辑回写归档并整篇重切（C1 语义）。
- 目标（全部可验证）：
  1. `rag_chunks` / `rag_graph` / `rag_search` 的 `expandGraph` 参数：图查询 MCP 工具可用。
  2. `rag_get_chunk` / `rag_edit_chunk` / `rag_delete_chunk`：Agent 面编辑 API 可用（`expectedText` 校验 + `confirm=true`）。
  3. `rag_graph_export`：全库 JSON 可直接喂给可视化工具，不做前端。
  4. MCP 工具 13 → 19，`mvn test` 全绿（目标 ≥180）。
- 签名升 `v0.0.5`（版本同步）：升级触发一次全量重切，归档自动兜底。
- 红线保持：不调用 Chat/生成模型；不做 GraphRAG；不做 UI。
- 发布流程与 v0.0.4 一致：feature → develop → release/0.0.5 → main + tag → 回灌 develop。

详见 [`docs/v0.0.5/plan.md`](docs/v0.0.5/plan.md)。

## 2. 运行形态（v0.0.4–v0.0.6 无变化）

| 维度 | v0.0.4 |
| --- | --- |
| 部署 | 单容器 `all-in-one` |
| 进程 | app + Qdrant + llama-server（supervisord） |
| MCP 传输 | `STREAMABLE` |
| 索引互斥 | 进程内 `IndexActivityGuard` |
| 任务状态 | Qdrant `<collection>_reindex_state` 快照 + 检查点 |
| 配置 | 环境变量 / `.env` |
| 对外端口 | `18080` |

## 3. 工作包（v0.0.4 已发布）

- ✅ **WP1 移除分布式**：删除 Gateway、Config Server、Consul、Redis/Redisson、分布式锁与任务视图。
- ✅ **WP2 单实例锁**：`IndexActivityGuard` 改为进程内 owner 标记；`ReindexTaskService` 只保留单机任务恢复。
- ✅ **WP3 测试与文档**：142 单测 + 3 个 Qdrant 容器 E2E；`docs/v0.0.4` 建立。

## 4. 验收标准（v0.0.4，已通过）

1. `mvn clean package` 通过，单模块产出 `small-rag-0.0.4.jar`。
2. `mvn test` 全绿（142）。
3. `mvn verify -Pcontainer-it` 通过（Qdrant E2E 3 个）。
4. `docker compose up -d --build` 单容器可用，`/mcp` 13 个工具可见。
5. POM 不含 Spring Cloud / Redisson / Lettuce。
6. 单实例下重建与目录导入互斥；重启后任务可续接。

## 5. 非目标

- 多副本 / HA / 滚动升级。
- Gateway / Config Server / Consul / Redis / Redisson。
- 跨副本任务查询、续接、取消。
- 配置中心与服务发现。

## 6. 后续

- v0.0.7（2026-12-21 起，开发中）：主题**代码修复与优化精简**；同时收口 v0.0.6 遗留验证（CI 平台实测、all-in-one 镜像与四形态容器、前端传输层测试）。见 [`docs/v0.0.7/plan.md`](docs/v0.0.7/plan.md)。

- v0.0.6（2026-11-17）：补齐 Gitee Go / GitHub Actions CI/CD 与分类打标签、文档分类标签与过滤检索、向量数据 TTL（定时 + MCP 手动）、容器/JVM/llama.cpp/Qdrant 内存优化；MCP 工具 19 → 23。
- 需要多副本时使用封存项目 `~/Projects/cloud-rag`。
- 本仓库后续版本只围绕单机 RAG 质量、切分、目录导入与多形态部署（SQLite 可选、同一镜像）演进。
