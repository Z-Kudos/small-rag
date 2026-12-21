---
title: v0.0.6 全量审计与真实验证执行计划
status: done
version: 0.0.6
updated: 2026-12-11
owners: [zjk]
template: docs/templates/plan.md
related: [docs/v0.0.6/design/audit-verification.md, docs/v0.0.6/plan.md, DEV-MEMORY.md]
---

# v0.0.6 全量审计与真实验证执行计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to execute this plan task-by-task. Steps use checkbox (`- [x]`) syntax for tracking.

**Goal:** 逐文件精读 61 个主代码 + 39 个测试文件，修复实证缺陷与文档不一致，用真实环境复跑测试/打包/冒烟，并把证据回写文档核销 DoD。

**Architecture:** 只读审计子代理按包并行精读（G1–G8）→ 主代理复核关键链路并裁决 → 串行最小修复（先失败测试后修复）→ 真实环境验证（V1–V5）→ 文档回写与全量复验。

**Tech Stack:** JDK 25、Maven 3.9、Spring Boot 4.2.0-RC1、Spring AI 2.0.2、Jackson 3（`tools.jackson.*`）、Qdrant（gRPC 6334）、SQLite（WAL）、Podman、Ollama（Qwen3-Embedding-0.6B，1024 维）。

**Spec:** `docs/v0.0.6/design/audit-verification.md`

## Global Constraints

- 版本基线锁定：`pom.xml` 项目版本 `0.0.6`、`ChunkingSignature = v0.0.6`、`application.yml` MCP `name=small-rag`、`version=0.0.6`、端点 `/mcp`、协议 `STREAMABLE`；禁止降级 Spring Boot、禁止引入 Spring Cloud / Chat 模型 / 新依赖。
- 只读子代理禁止改代码；所有修改由主代理串行执行，子代理结论必须`文件:行号`可追溯。
- 每处修复先写失败测试，复跑 `mvn test` 全绿后才算完成；TTL 真删必须 `confirm=true`、默认 dryRun 的安全语义不得放宽。
- 在 `feature/v0.0.6-audit-verification` 分支提交（从 `develop` 切出，Conventional Commits），不 push、不打 tag；不改 `docs/v0.0.3/`–`v0.0.5/` 冻结目录；不处理未跟踪文件 `.agents/`、`skills-lock.json`。
- 构建命令：`JAVA_HOME=/opt/jdk/jdk25 mvn test`、`mvn clean package`、`mvn verify -Pcontainer-it`。
- 冲突裁决层级：`AGENTS.md` 硬约束 > ADR/`plan.md` 决策 > 测试与代码现状 > README/`DEV-MEMORY.md` 描述；无硬约束违例时不改 `ChunkingSignature` 与 MCP 工具签名，无法复现的问题只记风险。
- 文档审计只核事实项（测试数、版本号、工具数、env、端口、默认值）：G1 核版本/数字，G8 核基础设施与 CI 描述，主代理核 `DEV-MEMORY.md`/`plan.md` 真实性。

## Review Focus

- TTL 手动清理无 `confirm=true` 时不得删除任何向量/归属（T2-G7 审计、T4-V4 实测）。
- 空知识库下 `rag_query`/`rag_search` 必须友好短路，不报错、不产生空结果幻觉（T2-G3 审计、T4-V4 实测）。
- `tags` 过滤为“命中任一”语义，Qdrant（Match.Any）与 SQLite（数组 IN）行为必须一致（T2-G6 审计、T4-V4 实测）。
- 状态集合 `<collection>_reindex_state` 不得并入主集合污染空库探活与检索（T2-G5/G6 审计）。
- `ChunkingSignature`、pom、application.yml 三处版本必须同为 `0.0.6`（T2-G1 审计）。

---

### Task 1: 分支与基线复跑（V1/V2）

**Files:**
- Create: 分支 `feature/v0.0.6-audit-verification`
- Test: `src/test/**`（既有用例，不新增）

**Interfaces:**
- Consumes: 无
- Produces: 基线测试数/通过数、jar 产物、分支上首个 docs 提交（设计+本计划）

- [x] **Step 1:** 从 `develop` 切出 `feature/v0.0.6-audit-verification`，提交 `docs/v0.0.6/design/audit-verification.md` 与本计划（`docs: add v0.0.6 audit and verification design and plan`）。
- [x] **Step 2:** 运行 `JAVA_HOME=/opt/jdk/jdk25 mvn test`，记录实际测试数与结果，与文档宣称 206 核对。
- [x] **Step 3:** 运行 `mvn clean package`，记录 `target/small-rag-0.0.6.jar` 是否产出。
- [x] **Step 4:** 写入 ledger 基线行；基线失败则先记录归因（不带病进入审计）。

### Task 2: 全量精读审计 G1–G8（只读）

**Files:**
- Modify: 无（子代理只读，报告写入 SDD workspace）
- Test: 核对每个测试类与被测代码的覆盖对应关系

**Interfaces:**
- Consumes: Task 1 基线
- Produces: 合并结论清单——每条含`文件:行号`、问题类别（bug/文档不一致/测试缺口/通过）、严重度、建议最小修复

- [x] **Step 1:** 按设计 §4 分工派 8 个只读子代理（模型 `opencode/muse-ember-1.1-free`）：G1 配置入口（`config/*`、`SmallRagApplication`、`application.yml`、`pom.xml`）；G2 MCP（`mcp/*`，核对 23 工具与 Javadoc）；G3 核心（`RagService`、`KnowledgeBaseProbe`、`QueryCircuitBreaker`、`IndexActivityGuard`）；G4 切分（`rag/chunking/*`）；G5 重建（`rag/reindex/*`）；G6 存储（`rag/vectorstore/*`）；G7 归档/编辑/图谱/标签/TTL/导入（`rag/archive|edit|graph|metadata|retention|sources/*`）；G8 测试与容器/CI（39 测试文件、`Dockerfile`、`docker/*`、`compose.yaml`、`.github/workflows/*`、`.workflow/*`）。每份报告逐文件列结论，禁止抽样。
- [x] **Step 2:** 主代理复核 G2/G3/G6/G7 关键链路（过滤注入、TTL 判定、状态集合隔离、父子块回退）与全部不一致项，裁决子代理互相矛盾处。
- [x] **Step 3:** 汇总为修复清单写入 ledger；无实证问题则记录“不改代码”。

### Task 3: 串行修复（按 Task 2 清单循环）

**Files:** 以每条发现的`文件:行号`为准（计划不预写未知缺陷的代码）

**Interfaces:**
- Consumes: Task 2 清单
- Produces: 修复提交 + 对应测试，`mvn test` 全绿

- [x] **Step 1:** 对每条确认缺陷先写失败测试（复现缺陷），运行确认 FAIL。
- [x] **Step 2:** 最小修复（不加依赖、不改接口签名、保持风格），运行确认 PASS 且全量单测无回归。
- [x] **Step 3:** 每条一提交（Conventional Commits：`fix:`/`test:`），派复核子代理做规格+质量双查，有 Critical/Important 则入修复循环。
- [x] **Step 4:** 纯文档类不一致直接在 Task 5 修，不在此动代码。

### Task 4: 真实环境验证 V3/V4/V5

**Files:**
- Test: `src/test/java/com/smallrag/ragmcp/rag/RagQdrantContainerIT.java`

**Interfaces:**
- Consumes: Task 3 修复后代码
- Produces: V3/V4 实际结果（命令+关键输出）、V5 尝试结果或阻塞记录

- [x] **Step 1:** V3：`mvn verify -Pcontainer-it`（先探活 Podman/Testcontainers socket，不通则记录并以 V4 的本地 Qdrant 容器冒烟替代）。
- [x] **Step 2:** V4：以 SQLite + 本地 Ollama 启动应用，HTTP 调 MCP 完成 ingest → search → query → tags 过滤（断言不命中标签被排除）→ `rag_set_tags`（断言整篇重切后按新标签可检出）/`rag_list_tags` → TTL 用 `ttlSeconds=1` 等待 2 秒断言 dryRun 不删、`confirm=true` 才删 → `/actuator/health`；再以本地 Qdrant 容器形态确认集合初始化、状态集合隔离与 tags 过滤。数据用临时目录隔离。
- [x] **Step 3:** V5：空闲内存 ≥8Gi 且磁盘可用 ≥20G 时尝试 `podman compose build`（或等价构建），墙钟上限 30 分钟，失败如实记录，不强行攻坚。

### Task 5: 文档回写

**Files:**
- Modify: `docs/v0.0.6/plan.md`（§4 里程碑、§5 验证矩阵、§7 DoD 核销）
- Modify: `DEV-MEMORY.md`（§1 状态、§2 实测数字、§6 待办）
- Modify: `docs/v0.0.6/design/audit-verification.md`（状态 review → done，附结论摘要）
- Modify: `README.md`、`README.en.md`（仅当发现不一致时双语同步）

**Interfaces:**
- Consumes: Task 1–4 证据
- Produces: 文档与代码/实测一致；提交 `docs: record v0.0.6 audit verification results`

- [x] **Step 1:** 回写 `plan.md`：未核销 DoD 按实测勾选或注明阻塞；验证矩阵填实测结果。
- [x] **Step 2:** 回写 `DEV-MEMORY.md`：替换宣称数字为实测数字，更新待办。
- [x] **Step 3:** 更新设计文档状态，检查 front matter `updated` 为当天、相对链接可用。

### Task 6: 全量复验与最终验收

**Files:** Task 3/5 全部变更文件及相关调用链

**Interfaces:**
- Consumes: Task 1–5 全部产物
- Produces: 最终验收报告（全量精读清单+逐项结论、复验结果、子代理记录、剩余风险）

- [x] **Step 1:** 逐个重读全部变更文件 + 调用链文件（逻辑/边界/异常/并发/配置/兼容性），清单写入 ledger。
- [x] **Step 2:** 复跑 `mvn test` 与 `mvn clean package` 确认修复后状态。
- [x] **Step 3:** 派最终 whole-branch 复核子代理（规格符合 + 代码质量），Critical/Important 入单轮修复波后复核干净。
- [x] **Step 4:** 输出验收报告：完成项、未完成项、阻塞、风险、后续建议；分支保留待人工决定合并（不自动 push/merge）。
