---
title: v0.0.6 可选 Chat 对话（独立模型 + RAG 支撑）
status: done
version: 0.0.6
updated: 2026-12-15
owners: [zjk]
template: docs/templates/design.md
related: [AGENTS.md, docs/v0.0.6/design/design-optimization-2.md, DEV-MEMORY.md]
---

# v0.0.6 可选 Chat 对话（独立模型 + RAG 支撑）

## 1. 背景与范围

- 背景：项目此前是纯文本 RAG（只用 Embedding 模型、不调用生成模型）。用户要求补充 chat 对话接口与功能，并明确：**对话用独立模型（不是 Embedding 模型），且须连接 RAG 知识库作支撑**。
- 目标：在不改变默认部署的前提下，新增可选 MCP 工具 `rag_chat`——以现有检索链路（过滤/MMR/父块展开/熔断）拼装上下文，再由独立配置的 Chat 模型生成回答，带可选会话历史。默认关闭时系统与现在逐字一致（MCP 仍 23 工具）。
- 非目标：不做独立 HTTP/SSE 接口、不做流式输出、不做工具调用（function calling）、不做多副本会话共享（会话只持久化到本地归档目录）、不引入新依赖。
- 红线修订（需同步）：`AGENTS.md`“不调用 Chat 模型”改为“默认只用向量模型；Chat 仅在显式开启（`rag.chat.enabled=true` 且 `CHAT_*` 三项齐备、无回退）时可用，独立于 Embedding 端点”。

## 2. 约束

- JDK 25、Spring Boot 4.2.0-RC1、Spring AI 2.0.2、Jackson 3；单实例单容器、只暴露 18080、MCP Streamable HTTP。
- `spring.ai.model.chat` 保持 `none`（不走自动装配）；Chat 模型由显式配置构造，避免对已有 Embedding 装配产生任何影响。
- `develop` 分支，不 push、不打 tag；签名/切分口径不变。

## 3. 设计

### 3.1 配置与启用条件（独立 `CHAT_*`，无回退）

- `RagProperties.Chat`（`rag.chat.*`）：`enabled`（默认 false，env `CHAT_ENABLED`）、`baseUrl`（`CHAT_BASE_URL`）、`apiKey`（`CHAT_API_KEY`）、`model`（`CHAT_MODEL`）、`temperature`（默认 0.3，env `CHAT_TEMPERATURE`）。
- 启用条件：`enabled=true` 且三项非空白；开启但缺项 → 启动 fail-fast，错误列出缺失的 env 名。
- `ChatConfig`（`@ConditionalOnProperty(rag.chat.enabled=true)`）：
  - 校验三项齐备（缺失抛 `IllegalStateException`）；
  - 用官方 SDK `OpenAIClient`（`baseUrl`/`apiKey`）+ 既有 `OpenAiHttpClientBuilderCustomizer`（Embedding 超时/取消插值器同源）构建；
  - `OpenAiChatModel.builder().openAiClient(...).options(OpenAiChatOptions.builder().model(...).temperature(...).build())` 产出 `ChatModel` Bean。
- `McpServerConfig.tagMcpTools` 同法增条件 Bean：仅 `rag.chat.enabled=true` 时注册 `RagChatMcpTools`。

### 3.2 对话服务（`rag/chat/ChatService`）

- 入口：`chat(sessionId, question, topK, tags, category)`。
- 流程：
  1. 检索：`RagService.search(question, topK, true, tags, category)`（含空库探活、熔断、标签/分类过滤、父块展开）；命中空 → 直接返回友好提示（不调用 Chat）。
  2. 上下文：把命中格式化为带 `[n] source= score=` 的上下文（复用 `RagService.buildContext`，改为 public）。
  3. 消息拼装：`SystemMessage`（仅依据上下文回答的指令）→ 历史轮次（user/assistant 交替）→ `UserMessage`（上下文 + 问题）。
  4. 生成：`chatModel.call(new Prompt(messages))`；取文本回复，写入历史（带会话时）。
- 返回结构：`ChatResult{answer, sessionId, sources:[docId…]}`（sources 为命中文档去重列表，便于溯源）。
- 会话历史（内存有界 + 归档持久化）：`Map<String, Deque<Message>>`（`Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true))`），`sessionId` 为空时服务端生成新 ID 并返回（见 §7）；每会话保留最近 10 轮（20 条消息），只保留原始问答文本（用户问题原文 + 助手回复），不保留带上下文的拼装消息；会话数上限 100（超限淘汰最久未用，access-order）。归档目录可用时，每轮问答后把全部会话原子写入 `<archive-dir>/.chat/sessions.json`，启动时加载并套用同样的上限；归档禁用或不可写时仅保存在内存、进程重启即失。单会话同步 append（`synchronized(deque)`），不取索引活动锁（只读路径，与 search 同级）。

### 3.3 MCP 工具（`mcp/RagChatMcpTools`）

- `rag_chat(sessionId?, question, topK?, tags?, category?)` → JSON `{answer, sessionId, sources}`；异常收敛为 `{"error": …}`（`McpToolSupport`）。
- 仅在 chat 启用时注册；默认工具数仍 23，启用后 24。

### 3.4 文档修订

- `AGENTS.md`：Embedding 配置段旁新增 Chat 配置与“不调用 Chat 模型”红线修订（默认关闭、独立无回退、与向量端点隔离）。
- `application.yml`：新增 `rag.chat.*`（env 占位，默认关闭；密钥仅 env 引用，不写明文）。
- `README.md`/`README.en.md`：新增 Chat 配置小节（双语对等）；`DEV-MEMORY.md`、`limitations.md` 同步（归档可用时会话持久化、归档不可用时重启丢历史、端点独立、无回退）。
- `spring.ai.model.chat=none` 不变（注释说明 Chat 走显式 Bean）。

## 4. 影响面

| 维度 | 影响 |
| --- | --- |
| 数据 | 新增 `<archive-dir>/.chat/sessions.json`（原始问答文本，每轮原子写；不在 TTL/保留策略范围内）；归档不可用时会话仅内存 |
| 接口 | 新增可选工具 `rag_chat`（默认不注册）；其余 23 工具不变 |
| 配置 | 新增 `CHAT_*` 五项；未设置时行为逐字不变 |
| 安全 | 开启但缺项时启动失败（不静默降级）；错误信息不含密钥；建议 Chat 密钥仅经 env 注入 |

## 5. 验证

- 单测：`ChatServiceTest`（mock ChatModel+RagService：上下文入参、历史累积、无命中短路不调用、sources 去重）；`ChatConfigTest`（缺项 fail-fast、齐备时 Bean 构建）；`RagChatMcpToolsTest`（委托与错误形状）。
- `mvn test` 全量绿；`mvn clean package`。
- `mvn verify -Pcontainer-it`（不受影响回归）。
- 真实环境冒烟两轮：
  1. 默认（禁用）：tools/list 仍 23、无 `rag_chat`（回归）；
  2. 启用：本地 Ollama 拉取小对话模型（如 `qwen2.5:0.5b`），`CHAT_BASE_URL=http://127.0.0.1:11434/v1` + `CHAT_MODEL` + `CHAT_API_KEY` 启动，经 MCP 调 `rag_chat` 验证 grounded 回答与会话连续性；拉取失败则明确记录阻塞，不编造。

## 6. 回滚

- `CHAT_ENABLED=false`（或不设）立即恢复纯 RAG；代码回退到 `d4b9414`。

## 7. Builder-check 裁决（2026-12-12）

- **sessionId 缺省生成**：`rag_chat` 入参 `sessionId` 可空，缺省时服务端生成新会话 ID 并在结果中返回，历史存入该会话；100 会话 LRU 淘汰涵盖生成 ID。
- **历史内容**：只存原始问答（用户问题原文 + 助手回复），不存带上下文拼装的 `UserMessage`（避免历史轮次的检索上下文反复携带、提示词膨胀）；追问的溯源由当轮检索提供。
