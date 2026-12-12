---
title: v0.0.6 可选 Chat 执行计划（独立模型 + RAG 支撑）
status: implementing
version: 0.0.6
updated: 2026-12-12
owners: [zjk]
template: docs/templates/plan.md
related: [docs/v0.0.6/design/chat.md, docs/v0.0.6/plan.md, DEV-MEMORY.md, AGENTS.md]
---

# v0.0.6 可选 Chat 执行计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to execute this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 新增可选 `rag_chat`：独立 Chat 模型（`CHAT_*` 三项齐备才启用，无回退）以 RAG 检索为支撑生成回答，24 工具默认 23。

**Architecture:** `ChatConfig` 条件构造 `ChatModel`（官方 SDK OpenAIClient + 既有超时定制器）；`ChatService` 复用 `RagService.search` + `buildContext` 拼装、内存有界会话（原始问答、服务端生成 ID）；`McpServerConfig` 条件注册 `RagChatMcpTools`。

**Tech Stack:** JDK 25、Spring Boot 4.2.0-RC1、Spring AI 2.0.2（`spring-ai-openai` 已在依赖中：`OpenAiChatModel`/`OpenAiChatOptions`）、Jackson 3、JUnit 5 + Mockito。

**Spec:** `docs/v0.0.6/design/chat.md`（含 §7 裁决）

## Global Constraints

- `pom.xml` `0.0.6`、MCP `name=small-rag`/`version=0.0.6`、`/mcp`、`STREAMABLE`；`spring.ai.model.chat=none` 不变（Chat 走显式 Bean）。
- 不加依赖、不改既有 23 工具签名、不改签名版本 `v0.0.6-r3`、不改 `docs/v0.0.3`–`v0.0.5`、不处理未跟踪 `.agents/`、`skills-lock.json`。
- `develop` 提交，Conventional Commits，不 push、不打 tag。基线 296 单测全绿。
- Chat 密钥只经 env（`CHAT_API_KEY`），任何文件/日志不得写明文；错误信息不回显密钥。
- TDD：新测试先失败后通过；`JAVA_HOME=/opt/jdk/jdk25 mvn test` 全量绿后才算完成。

## Review Focus

- 禁用时行为必须与现状逐字一致（23 工具、无 ChatModel Bean）。
- 启用但缺 `CHAT_BASE_URL`/`CHAT_API_KEY`/`CHAT_MODEL` 任一项必须启动 fail-fast 并列明缺失 env。
- 无命中必须短路、不调用 Chat（省成本且与 `rag_query` 语义一致）；历史只存原始问答，不存拼装消息。
- 同会话多轮：历史以 user/assistant 交替出现，拼装顺序正确，不得串话。
- Chat 调用异常收敛为 `{"error": …}`，不得泄漏密钥/堆栈。

---

### Task 1: 配置、条件装配与对话服务

**Files:**
- Modify: `config/RagProperties.java`（新增嵌套 `Chat`：enabled/baseUrl/apiKey/model/temperature，默认值 enabled=false、temperature=0.3；accessor 由 `@Data` 生成）
- Create: `config/ChatConfig.java`
- Create: `rag/chat/ChatService.java`
- Modify: `rag/RagService.java`（`buildContext` 改 public；无其他逻辑变化）
- Modify: `config/McpServerConfig.java`（条件注册 `RagChatMcpTools`）
- Create: `mcp/RagChatMcpTools.java`
- Test: 新建 `config/ChatConfigTest.java`、`rag/chat/ChatServiceTest.java`、`mcp/RagChatMcpToolsTest.java`

**Interfaces:**
- Produces: `ChatService.ChatResult(String answer, String sessionId, List<String> sources)`；`ChatService.chat(String sessionId, String question, Integer topK, List<String> tags, String category)`；`RagProperties.Chat` getter/setter；条件 Bean `ChatModel`（类 `org.springframework.ai.chat.model.ChatModel`）。
- Consumes: `RagService.search(String, Integer, boolean, List<String>, String)`（既有）、`RagService.buildContext(List<Document>)`（本任务公开化）。

- [ ] **Step 1: 写失败测试**
  - `ChatConfigTest`：`missingChatConfigFailsFast`——构造完整 ChatProperties（enabled=true，依次清空 baseUrl/apiKey/model）调用配置方法断言抛 `IllegalStateException` 且信息含缺失 env 名（`CHAT_BASE_URL` 等）；`completeConfigBuildsChatModel`——齐备时返回非空 `ChatModel`（用假 base-url `http://localhost:9/v1`，不实际调用）。
  - `ChatServiceTest`（mock `ChatModel` 与 `RagService`，`ChatModel.call(Prompt)` 用 ArgumentCaptor 抓 Prompt）：
    - `groundedAnswerIncludesContextAndSources`：search 返回 2 文档（同 doc_id），断言 prompt 文本含上下文片段与问题、结果 sources 去重为单元素；
    - `emptyHitsShortCircuitsWithoutCallingChat`：search 返回空 → answer 等于空库提示且 `verifyNoInteractions(chatModel)`；
    - `generatesSessionIdWhenOmitted`：sessionId=null → 返回非空 id，两次同会话调用第二轮 Prompt 含第一轮问答原文（原始问题与回答文本出现）、且不含上一轮的上下文片段标记（如 `[1]`）；
    - `historyIsBounded`：同会话 12 轮后 Prompt 中最早一问不再出现。
  - `RagChatMcpToolsTest`：委托返回含 answer/sessionId/sources 的 JSON；`chatModel` 抛异常时返回 `{"error": …}` 且不含异常中的假密钥字符串。
- [ ] **Step 2: 运行确认失败**（新类不存在，编译失败为 RED，记录）。
- [ ] **Step 3: 最小实现**
  - `RagProperties.Chat` 字段与默认值按 Interfaces；`validate()` 方法：enabled 且任一项空白 → 抛 `IllegalStateException` 列缺失 env。
  - `ChatConfig`：`@ConditionalOnProperty(name="rag.chat.enabled", havingValue="true")`；Bean 方法先 `validate()`，再以官方 SDK 构建 `OpenAIClient`（`baseUrl`/`apiKey` + 注入既有 `OpenAiHttpClientBuilderCustomizer`）与 `OpenAiChatModel`（options: model、temperature）。
  - `ChatService`：按设计 §3.2 流程；会话存储 `LinkedHashMap` access-order 同步包装，上限 100 淘汰最久未用；每会话 `Deque` 同步 append 原始 UserMessage/AssistantMessage（文本），保留最近 20 条。无命中走 `properties.getEmptyContextAnswer()`。
  - `RagService.buildContext` 改 public（签名与逻辑不变）。
  - `RagChatMcpTools.ragChat`：参数 sessionId（可选）、question（必填）、topK/tags/category（可选），全部经 `McpToolSupport.error/rootMessage` 收敛。
  - `McpServerConfig`：`ragChatMcpTools(ChatService, ObjectMapper)` 方法加 `@ConditionalOnProperty(name="rag.chat.enabled", havingValue="true")`。
- [ ] **Step 4: 运行确认通过**：目标测试 + `mvn test` 全量绿（默认禁用下既有用例不变，296+ 新增）。
- [ ] **Step 5: 提交**：`feat(chat): add optional rag_chat grounded in RAG with independent chat model`。

### Task 2: 配置文档与红线修订、真实环境验证

**Files:**
- Modify: `src/main/resources/application.yml`（`rag.chat.*` 占位 + chat=none 注释）
- Modify: `AGENTS.md`（红线修订与 Chat 配置说明）
- Modify: `README.md`、`README.en.md`（Chat 配置小节，双语对等）、`DEV-MEMORY.md`、`docs/v0.0.6/design/limitations.md`
- Modify: `docs/v0.0.6/design/chat.md`（status → done）

- [ ] **Step 1: 配置与文档**：yml 新增 `rag.chat`（enabled `${CHAT_ENABLED:false}`、base-url `${CHAT_BASE_URL:}`、api-key `${CHAT_API_KEY:}`、model `${CHAT_MODEL:}`、temperature `${CHAT_TEMPERATURE:0.3}`），密钥不写明文默认值。
- [ ] **Step 2: 单测与打包**：`mvn test`、`mvn clean package`。
- [ ] **Step 3: 容器 E2E**：`mvn verify -Pcontainer-it`（Podman 可用时；不可用记录阻塞）。
- [ ] **Step 4: 两轮真实冒烟**（复用 SDD workspace 的 `smoke.py` 并扩展 chat 断言）：
  - 禁用轮：tools/list = 23 且无 `rag_chat`，其余 16 断言仍全过；
  - 启用轮：`ollama pull qwen2.5:0.5b`（或同级小模型，记录实际模型名）→ `CHAT_ENABLED=true CHAT_BASE_URL=http://127.0.0.1:11434/v1 CHAT_MODEL=<模型> CHAT_API_KEY=ollama` 启动 → ingest 一篇 → `rag_chat` 回答含上下文关键词、同 sessionId 追问历史连续、tools/list = 24。拉取失败则如实记录阻塞、不得编造。
- [ ] **Step 5: 全量复核与收尾**：变更文件逐文件复核清单；文档计数与 `plan.md` DoD 备注同步；`chat.md` status → done；提交 `docs: record optional chat configuration and verification results`。
