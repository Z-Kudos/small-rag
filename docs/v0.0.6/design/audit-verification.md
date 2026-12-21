---
title: v0.0.6 全量审计与真实环境验证设计
status: done
version: 0.0.6
updated: 2026-12-11
owners: [zjk]
template: docs/templates/design.md
related: [docs/v0.0.6/plan.md, DEV-MEMORY.md, ROADMAP.md]
---

# v0.0.6 全量审计与真实环境验证设计

## 1. 背景与范围

- 背景：v0.0.6 功能已落地（文档宣称 206 单测全绿、MCP 23 工具、`mvn clean package` 通过），但 `plan.md` DoD 仍有 2 项未核销（容器/远程/SQLite 三形态 E2E 回归、CI/CD 平台侧验证），`DEV-MEMORY.md` 记录容器构建曾因本机内存推迟。
- 目标：逐文件精读全部主代码与测试，核对文档与代码一致性；用真实环境复跑测试与打包；只修复可复现的缺陷与文档-代码不一致；把证据回写 `plan.md` 与 `DEV-MEMORY.md`。
- 非目标：不新增功能、不引入依赖、不做风格重构、不做镜像体积优化、不打 tag/Release、不改 `docs/v0.0.3/`~`docs/v0.0.5/` 冻结目录。

## 2. 约束

- 硬约束见 `AGENTS.md`：JDK 25、Spring Boot 4.2.0-RC1、Spring AI 2.0.2、无 Spring Cloud、不调用 Chat 模型、Jackson 3（`tools.jackson.*`）、只暴露 18080、MCP 23 工具。
- 全量精读：主代码 61 文件 + 测试 39 文件逐个读取，不抽样、不以脚本结果代替精读；脚本仅用于盘点与验证。
- Ponytail：最小修复，只改被证据证明的问题；每处修复补对应测试或复跑既有用例佐证。
- 工作区现有未跟踪文件（`.agents/`、`skills-lock.json`）不处理、不提交。

## 3. 方案选择

| 方案 | 内容 | 结论 |
| --- | --- | --- |
| A 全量审计 + 真实验证 | 精读 + 修复 + 单测/打包 + 容器 E2E + Ollama 冒烟 + 文档回写 | **已选**：唯一能核销 DoD 未核销项的路径 |
| B 全量审计 + 单测打包 | 不跑容器与真实冒烟 | 放弃：容器三形态回归仍悬空 |
| C 仅审计报告 | 不改代码不跑环境 | 放弃：达不到真实验证要求 |

## 4. 执行分工

子代理（`muse-ember-1.1-free`）按包分工逐文件精读，每份报告必须含 `文件:行号` 证据与可复现判断：

| 组 | 范围 |
| --- | --- |
| G1 配置与入口 | `config/*`、`SmallRagApplication`、`application.yml`、`pom.xml` |
| G2 MCP 层 | `mcp/*`（23 工具注册、Javadoc、参数校验） |
| G3 核心检索 | `RagService`、`KnowledgeBaseProbe`、`QueryCircuitBreaker`、`IndexActivityGuard` |
| G4 切分 | `rag/chunking/*`、`ChunkingSignature` 版本同步 |
| G5 重建任务 | `rag/reindex/*`（状态后端、看门狗、续接语义） |
| G6 存储后端 | `rag/vectorstore/*`（Qdrant/SQLite 过滤、定向查询、状态集合隔离） |
| G7 归档/编辑/图谱/标签/TTL/目录导入 | `rag/archive/*`、`rag/edit/*`、`rag/graph/*`、`rag/metadata/*`、`rag/retention/*`、`rag/sources/*` |
| G8 测试与容器/CI | `src/test/*` 39 文件覆盖核对、`Dockerfile`、`docker/*`、`compose.yaml`、`.github/workflows/*`、`.workflow/*` |

主代理复核 G2/G3/G6/G7 关键链路与全部不一致项，汇总后统一修复（避免子代理并行改同一文件）。

## 5. 验证矩阵（真实环境）

| # | 验证 | 命令/方式 | 通过标准 |
| --- | --- | --- | --- |
| V1 | 单测 | `JAVA_HOME=/opt/jdk/jdk25 mvn test` | 全绿，数量与文档宣称核对 |
| V2 | 打包 | `mvn clean package` | 产出 `target/small-rag-0.0.6.jar` |
| V3 | 容器 E2E | `mvn verify -Pcontainer-it`（Podman 兼容性先探活） | Qdrant Testcontainers 3 个测试全绿 |
| V4 | JVM 真实冒烟 | 本地 Ollama Qwen3-Embedding-0.6B + SQLite 形态启动应用，HTTP 调 MCP | ingest → search → query → 按 tags 过滤 → `rag_set_tags`/`rag_list_tags` → `rag_cleanup_expired` dryRun → `/actuator/health` 全通 |
| V5 | all-in-one 镜像构建 | `podman/docker compose build`（视内存与耗时尝试） | 构建成功则记录镜像与启动结果；失败如实记录阻塞原因，不强行攻坚 |

## 6. 修复政策

- 只修三类：可复现 bug、文档与代码不一致、测试与代码不一致。
- 修复后复跑 V1 全量单测；安全相关（真删需 confirm、TTL 默认关闭）不放宽。
- 无问题即不改代码，只在文档回写证据。

## 7. 交付物

- 代码修复（如有）+ 必要测试调整。
- `docs/v0.0.6/plan.md`：DoD 与验证矩阵回写实测结果；`DEV-MEMORY.md`：更新当前状态与真实数字；README 仅在发现不一致时同步双语。
- 最终报告：实测数字、已核销项、未核销项及原因、剩余风险。

## 8. 风险

- all-in-one 构建需编译 llama.cpp 并首次下载 GGUF，耗时与内存不可控 → V5 设为尝试项，不阻塞 V1–V4 结论。
- Testcontainers 在 Podman 下需 socket 兼容 → 先探活，不通则记录并以 V4 冒烟替代证据。
- 精读发现与文档矛盾时以代码为准修文档，或以需求为准修代码，由主代理逐项裁决并留痕。

## 9. Builder-check 裁决（2026-12-11）

来源：builder-check 子代理 6 问，主代理裁决如下（纠正以人工为准）：

- **R1 DoD 出口**：以实测证据逐项核销；能复跑的勾选，CI/CD 平台侧验证无凭据则保留未勾选并记阻塞，不以本地冒烟充数。四形态证据 = V3 Testcontainers + V4 JVM 冒烟（含 Qdrant 形态）+ V5 构建尝试组合。
- **R2 裁决层级与修复门槛**：`AGENTS.md` 硬约束 > ADR/`plan.md` 决策 > 测试与代码现状 > README/`DEV-MEMORY.md` 描述（描述不符修文档）。代码无硬约束违例时不改 `ChunkingSignature` 与 MCP 工具签名；无法复现的可疑代码只记风险，不猜改。
- **R3 文档审计归属**：文档既是判据也是对象，但只核事实项（测试数、版本号、工具数、env 名、端口、默认值）。G1 核版本/数字，G8 核基础设施与 CI 描述，主代理核 `DEV-MEMORY.md`/`plan.md` 真实性。
- **R4 复验顺序**：基线（V1/V2）→ 审计 → 修复（每修复跑 `mvn test`）→ 终验 V1–V4 全量复跑 → Task 6 修复波后只复跑受影响验证项，不用修复前证据充数。
- **R5 V4 断言**：必须非空洞——tags 过滤断言不命中标签被排除；`rag_set_tags` 后断言按新标签可检出；TTL 用 `ttlSeconds=1` + 等待 2 秒触发过期（不篡改归档内部状态），并断言 dryRun 不删、`confirm=true` 才删；数据用临时目录隔离。
- **R6 预算**：V3 先探 Podman socket，Testcontainers 不通则以本地 Qdrant 容器 + JVM 冒烟替代并记录；V5 准入条件为空闲内存 ≥8Gi、磁盘可用 ≥20G，构建墙钟上限 30 分钟，超限中止并如实记录。

## 10. 审计结论（2026-12-11，分支 `feature/v0.0.6-audit-verification`）

- **范围**：61 个主代码文件 + 39 个测试文件逐文件精读（8 组只读审计子代理按包分工 + 主代理全量复核关键链路），文档与代码逐项核对。
- **发现**：124 条（G1 10 / G2 12 / G3 10 / G4 17 / G5 17 / G6 14 / G7 25 / G8 19），含 1 条终验新发现的并发 `resume()` 竞态（Important）。全部经 Batch A–H 与四轮修复复核闭环；G4-F4（递归切分合并截尾丢字）经主代理复算**证伪**，未改代码。
- **修复规模**：生产代码最小修复（无签名/工具签名变更，唯一例外 `rag_set_tags` 参数必填放宽为可选），新增/强化测试使默认单测 206 → **268** 全绿；每批均经规格+质量双查，终验 whole-branch 复核通过。
- **真实验证**：`mvn test` 268 全绿、`mvn clean package` 产出 164M jar；`mvn verify -Pcontainer-it` 3/3（本机 Podman socket 实测）；JVM 双形态冒烟（SQLite 与 Qdrant 各一轮，均对本地 Ollama Qwen3-Embedding-0.6B）16 项断言全过（含混合大小写 category 检索、`ttlSeconds=1` dryRun/confirm 删除链）；`/mcp` tools/list 实测 23 个；语义校准在真实 Ollama 上运行通过（176s，8 档分位断言全过）。
- **V5 all-in-one 镜像**：构建成功（`podman build`，两轮：首轮在 llama.cpp 预置 UI 资产校验失败，加 `-DLLAMA_USE_PREBUILT_UI=OFF` 后通过），镜像 `small-rag:audit-check` 默认形态（Qdrant + llama.cpp）容器启动冒烟全过（health 200、tools/list 23、16 项 MCP 断言含容器内向量生成）。镜像构建于工作树快照（含 `864dfd4` 全部修复与 Docker UI 跳过修复；其后的并发 resume 竞态修复 `30fc6e2` 已由单测覆盖、未回灌镜像）。其余三形态在容器内的逐项冒烟未逐一执行（应用侧形态已由 JVM 双形态冒烟覆盖）。
- **延期（已记录）**：单篇写不走活动锁（limitations W1）、签名模型身份与 overlap 单位口径（W2，需版本决议）、`persistIndex` 全量 stat、状态后端检查点写放大、CI/CD 平台侧实测（无凭据）、`QDRANT_IMAGE` 钉版、时序敏感测试容忍。详见 `limitations.md` 与 `DEV-MEMORY.md` §6。
