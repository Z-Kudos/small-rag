---
title: Web 控制台（Vue 前端、单用户登录、流式对话、Wiki）
status: done
version: 0.0.6
updated: 2026-12-20
owners: [zjk]
template: docs/templates/design.md
related: [README.md, DEV-MEMORY.md, docs/v0.0.6/plan.md]
---

# Web 控制台

> 在既有 MCP 服务之上补一个同源 Vue 3 控制台：单用户密码登录、WebSocket/SSE 流式对话、
> 归档 Wiki 浏览与只读配置页。

## 1. 背景与问题

- 此前只有 MCP 接口，人无法直接浏览知识库或对话，只能通过 Agent 客户端。
- 需要一个最小可用的 Web 层：登录、对话、Wiki、配置四类页面，不引入权限模型（单用户）。
- 约束：不引入 Spring Cloud、不改变默认 MCP 工具行为、不新增第二份存储、前端不自行实现 Markdown 渲染引擎。

## 2. 约束

- 后端仍是单模块 Spring Boot 4.2（Servlet / WebMVC），JDK 25。
- 对话是可选能力（`CHAT_ENABLED`）；关闭时页面必须给出可读提示而不是 404。
- 归档目录是 Wiki 的唯一数据源；归档禁用时 Wiki 明确不可用。
- 模型 Bean 在启动时装配，运行期不可重建，因此配置页只读。

## 3. 方案与取舍

### 3.1 安全（单用户登录）

- `spring-boot-starter-security`，`InMemoryUserDetailsManager` 单用户，密码 BCrypt。
- 凭据：`SMALL_RAG_USERNAME`（默认 `admin`）/ `SMALL_RAG_PASSWORD`。密码留空时启动生成一次性随机密码并打印日志，
  重启失效；生产必须显式设置。
- 浏览器：表单登录 `POST /api/auth/login`（`application/x-www-form-urlencoded`），会话 Cookie
  （`SameSite=Lax`、`HttpOnly`）；`GET /api/auth/me`、`POST /api/auth/logout`。
- CSRF：`CookieCsrfTokenRepository`（`XSRF-TOKEN` Cookie → `X-XSRF-TOKEN` 头），MCP 端点豁免；
  登录成功后令牌轮换，前端必须重新获取。
- `/mcp` 默认保持开放以兼容既有客户端；`SMALL_RAG_PROTECT_MCP=true` 时要求 HTTP Basic。
- `/api/**` 需要认证；SPA 壳与静态资源公开；WebSocket 握手由拦截器校验已登录。

### 3.2 流式对话

- 后端新增 `ChatService.stream(...)`：与 `chat()` 相同的检索、上下文和历史，
  返回 `ChatStream(sessionId, sources, Flux<String> deltas)`。
- 传输：
  - WebSocket `/ws/chat`（主）：客户端发 `ChatRequest` JSON，服务端回
    `sources` / `delta` / `done` / `error` 帧。
  - SSE `POST /api/chat/stream`（退化）：`text/event-stream`，同名事件。
  - 前端在配置页选择 `auto`（默认，WS 失败自动退化 SSE）、`websocket` 或 `sse`，保存在本机 localStorage。
- 历史只在流正常完成时写入；出错/取消释放会话占用但不留半轮。

### 3.3 Wiki

- `WikiService` 直接读 `DocumentArchive`：分页目录、单个页面详情、按标题/标签/分类/来源过滤。
- 标题回退：元数据 `title` → 正文第一个 Markdown 标题 → 文档 id。
- 不复制全文到前端列表；搜索只匹配元数据，全文检索继续走 RAG 检索。

### 3.4 配置页

- `GET /api/config`：Embedding/Chat 端点、模型、维度、切分与检索参数、登录用户、MCP 保护状态、版本。
- 密钥永不返回，只返回“已配置/未配置”。
- `POST /api/config/test`：用户主动触发一次真实 Embedding（以及启用时的 Chat）调用，返回耗时与错误。

### 3.5 前端

- `frontend/`：Vue 3 + Vite + vue-router（history 模式），无 UI 组件库、无 Pinia。
- Markdown：`marked` 渲染 + `DOMPurify` 清洗后 `v-html`；不自行实现解析器。
- 页面：`LoginView`、`ChatView`、`WikiView`、`ConfigView`；`App.vue` 负责导航与登录态。
- 构建产物输出到 `src/main/resources/static`（已 gitignore），由后端同源提供；
  SPA 路由由 `WebMvcConfig` 转发到 `index.html`。
- 开发：`npm run dev`（Vite 代理 `/api`、`/ws`、`/mcp` 到 `localhost:18080`）。

## 4. 结论

- 采用“同源 SPA + 会话认证 + 双传输流式对话 + 归档 Wiki + 只读配置”的最小方案。
- 不做：权限/角色、运行期改模型配置、独立前端服务器、WebFlux。

## 5. 影响面

- 接口：新增 `/api/auth/*`、`/api/chat`、`/api/chat/stream`、`/ws/chat`、`/api/wiki/*`、`/api/config`；
  MCP 工具与默认行为不变。
- 构建：新增 `spring-boot-starter-security`、`spring-boot-starter-websocket`；
  Dockerfile 增加 Node 阶段构建前端；本地需先 `npm run build` 才有 UI。
- 运维：新增 `SMALL_RAG_USERNAME` / `SMALL_RAG_PASSWORD` / `SMALL_RAG_PROTECT_MCP`；
  未设密码时每次启动密码都不同。

## 6. 限制与风险

- 单用户、无权限模型：登录后即可访问全部 API。密码强度与保管由部署者负责。
- `/mcp` 默认不要求登录（与改造前一致）：它包含删除等高危工具；对不可信网络部署时应设 `SMALL_RAG_PROTECT_MCP=true`。
- 流式对话的熔断只覆盖流的创建，订阅阶段的错误不计入熔断统计。
- 流进行中不持会话历史锁：同一会话的并发流可能交错写历史；浏览器 UI 每会话只发起一个流。
- 配置页只读：改模型/端点必须改环境变量并重启，避免“页面改了但 Bean 没变”的假配置。
- Wiki 列表搜索不扫全文，只匹配元数据；需要全文/语义检索时走 RAG。

## 7. 回滚与演进

- 回滚：删除 Web 依赖与 `web/` 包、恢复 Dockerfile 构建阶段即可回到纯 MCP 服务；数据格式无变化。
- 演进：需要多用户/权限时引入完整用户存储与授权模型；需要运行期配置时改为可重建的模型 Bean 或配置中心。
