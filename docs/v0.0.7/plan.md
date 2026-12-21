---
title: v0.0.7 规划：代码修复与优化精简
status: draft
version: 0.0.7
updated: 2026-12-21
owners: [zjk]
template: docs/templates/plan.md
related: [ROADMAP.md, DEV-MEMORY.md, docs/v0.0.6/plan.md]
---

# v0.0.7 规划：代码修复与优化精简

> v0.0.6 已于 2026-12-21 发布；本版本主题是**代码修复与优化精简**。

## 1. 背景与目标

- 背景：v0.0.6 已发布（CI/CD 与分类打标签、向量数据有效期、内存优化、Web 控制台与 JWT 认证）。
- 目标：修正已知缺陷、删除冗余/死代码、收敛重复逻辑与配置，在不改变对外行为的前提下保持并补充测试。
- 非目标：多副本 / HA（使用封存的 `cloud-rag`）、Spring Cloud、运行期修改模型配置。

## 2. 现状与差距

- 单机单容器部署可用：MCP（23 工具，开启 Chat 后 24）与 Web 控制台（对话 / Wiki / 配置）均已落地。
- 后端 1139 单测全绿；前端 6 项单测 + ESLint / Prettier / 构建通过（2026-12-21）。
- 已本地实测（2026-12-21，tag `v0.0.6`）：前端 lint/format/test/build、`mvn clean verify`（1139）、`mvn verify -Pcontainer-it`（3/3）、打包 jar 的 WS/SSE 冒烟。
- 未验证：CI 平台侧实测（GitHub Actions / Gitee Go）、all-in-one 镜像重建、四种部署形态的容器验证、前端传输层的自动化测试。

## 3. 工作包（候选，待确认）

### WP1 遗留验证

- GitHub Actions / Gitee Go 的平台侧实测（需要仓库凭据与 Registry）。
- all-in-one 镜像重建与四种部署形态（Qdrant / SQLite × 本地 / 远程 Embedding）容器验证。

### WP2 质量收尾

- 时序敏感测试的容忍策略。
- 前端传输层（WebSocket / SSE）与组件的自动化测试。
- Gitee token 传递方式。

### WP3 代码修复与优化精简

- 后端：死代码与重复实现清理、异常与边界修正、配置项收敛（`NODE_IMAGE` 已改为构建参数）；新增 lite 镜像目标（只有应用）。
- 前端：新增切片管理页（浏览 / 编辑 / 删除 chunk，复用 `ChunkEditService` 语义）。
- 前端：组件与组合式函数去重、状态边界收敛、传输层测试补齐。
- 文档：与实际实现不一致的描述同步修正，冻结版本不再改动。

## 4. 里程碑与排期

> 本版本不排期；主题确认后按工作包推进。

| 里程碑 | 覆盖 | 出口标准 |
| --- | --- | --- |
| M1 | WP1 | 镜像与 CI 实测通过 |
| M2 | WP2 | 测试稳定、前端测试补齐 |
| M3 | WP3 | 主题功能完成并验收 |

## 5. 验证矩阵

| 场景 | 方式 |
| --- | --- |
| 后端单测 | `mvn test`（不依赖外部服务） |
| 容器 E2E | `mvn verify -Pcontainer-it`（Docker/Podman） |
| 前端 | `npm run lint && npm run format:check && npm test && npm run build` |
| 浏览器冒烟 | 登录 → WS 对话 → SSE 对话 → Wiki → 配置页（CDP / agent-browser） |

## 6. 决策记录

| # | 决策 | 结论 | 日期 |
| --- | --- | --- | --- |
| D1 | v0.0.7 主题 | 代码修复与优化精简 | 2026-12-21 |
| D2 | 版本同步切分签名 | `ChunkingSignature = v0.0.7`，升级触发一次全量重切 | 2026-12-21 |

## 7. 完成定义（DoD）

- 主题确定并实现；`mvn clean package` 与全部测试通过；前端检查全绿；
- README 双语、DEV-MEMORY、AGENTS、ROADMAP 同步；
- `docs/v0.0.7/` 的文档状态与实际实现一致。
