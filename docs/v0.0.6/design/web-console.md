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

> 在既有 MCP 服务之上补一个同源 Vue 3 控制台：单用户 JWT 登录、WebSocket/SSE 流式对话、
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

### 3.1 安全（单用户 JWT）

- `spring-boot-starter-security` + `spring-security-oauth2-jose`（Nimbus JOSE），无状态过滤器链：
  `SessionCreationPolicy.STATELESS`，关闭 CSRF / 表单登录 / HTTP Basic / 登出过滤器。
- 凭据：`SMALL_RAG_USERNAME`（默认 `admin`）/ `SMALL_RAG_PASSWORD`。密码留空时启动生成一次性随机密码并打印日志，
  重启失效；生产必须显式设置。
- 令牌：`POST /api/auth/login`（JSON）校验 BCrypt 密码后签发一对 HMAC-SHA256 JWT（issuer `small-rag`）：
  - `access`（`typ=access`）：默认 15 分钟，无状态校验，用于日常 API / WebSocket / MCP。
  - `refresh`（`typ=refresh` + `jti`）：默认 30 天，登记在 `TokenRegistry`；`POST /api/auth/refresh`
    校验后立即撤销旧记录并签发新的一对（一次性轮换），旧令牌不可重放。
  - `permanent`（`typ=permanent` + `jti`）：不过期，由配置页创建 / 列出 / 撤销，供 MCP 等长期客户端；
    令牌原文只在创建时返回一次。
  `TokenRegistry` 持久化到 `SMALL_RAG_TOKEN_STORE_FILE`（默认 `./data/auth-tokens.json`），
  只存 jti 与元数据，不存令牌原文；permanent 每次请求都查登记表，撤销即时生效。
  `SMALL_RAG_JWT_SECRET` 至少 32 字节，留空时启动随机生成（重启后旧令牌失效）。
- **密钥轮换**：JWS 头带 `kid`；`SMALL_RAG_JWT_PREVIOUS_SECRETS` 中的旧密钥只用于校验，
  轮换期间旧令牌在过期前仍有效，最长令牌有效期过后移除。
- **Cookie 边界**：refresh 令牌放在 `HttpOnly`、`SameSite=Strict`、`Path=/api/auth` 的 Cookie，
  JavaScript 读不到；access 令牌只存前端内存，页面刷新用 Cookie 换新。
- **登录限速**：按来源地址滑动窗口（`SMALL_RAG_LOGIN_MAX_FAILURES` / `SMALL_RAG_LOGIN_WINDOW_SECONDS`），
  超限返回 429 + `Retry-After`，成功登录清零。
- **XSS 纵深防御**：Markdown 一律 `DOMPurify` 清洗，并下发 CSP
  （`script-src 'self'`、`object-src 'none'`、`frame-ancestors 'none'`）。
- 校验：`JwtAuthenticationFilter` 读取 `Authorization: Bearer`，校验签名、issuer 与过期时间后写入 SecurityContext。
  无会话状态；唯一的 Cookie 是 refresh 令牌（HttpOnly、SameSite=Strict、Path=/api/auth），
  跨站请求不会携带，因此关闭 CSRF。
- 覆盖面：`/api/**`、`/ws/**` 与 `/mcp` 都需要同一枚令牌（access 或 permanent；refresh 只能刷新）；
  MCP 客户端在请求头带 Bearer。
  浏览器 WebSocket 握手不能设请求头，仅 `/ws/**` 接受 `access_token` 查询参数。
- SPA 壳与静态资源公开；未认证请求统一 401 JSON + `WWW-Authenticate: Bearer`。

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

- 采用“同源 SPA + 单用户 JWT + 双传输流式对话 + 归档 Wiki + 只读配置”的最小方案。
- 不做：权限/角色、运行期改模型配置、独立前端服务器、WebFlux。

## 5. 影响面

- 接口：新增 `/api/auth/*`、`/api/chat`、`/api/chat/stream`、`/ws/chat`、`/api/wiki/*`、`/api/config`；
  MCP 工具与默认行为不变。
- 构建：新增 `spring-boot-starter-security`、`spring-boot-starter-websocket`、
  `spring-security-oauth2-jose`；Dockerfile 增加 Node 阶段构建前端；本地需先 `npm run build` 才有 UI。
- 运维：新增 `SMALL_RAG_USERNAME` / `SMALL_RAG_PASSWORD` / `SMALL_RAG_JWT_SECRET` /
  `SMALL_RAG_ACCESS_TTL_SECONDS` / `SMALL_RAG_REFRESH_TTL_SECONDS` / `SMALL_RAG_TOKEN_STORE_FILE`；
  未设密码或密钥时每次启动都会生成随机值，登记表需要放在持久卷上。

## 6. 限制与风险

- 单用户、无权限模型：登录后即可访问全部 API。密码强度与保管由部署者负责。
- `/mcp` 与 Web API 共用 JWT：令牌一旦泄露即可调用删除等高危工具；令牌应短有效期并通过 TLS 传输。
- 流式对话的熔断只覆盖流的创建，订阅阶段的错误不计入熔断统计。
- 流进行中不持会话历史锁：同一会话的并发流可能交错写历史；浏览器 UI 每会话只发起一个流。
- 配置页只读：改模型/端点必须改环境变量并重启，避免“页面改了但 Bean 没变”的假配置。
- Wiki 列表搜索不扫全文，只匹配元数据；需要全文/语义检索时走 RAG。

## 7. 回滚与演进

- 回滚：删除 Web 依赖与 `web/` 包、恢复 Dockerfile 构建阶段即可回到纯 MCP 服务；数据格式无变化。
- 演进：需要多用户/权限时引入完整用户存储与授权模型；需要运行期配置时改为可重建的模型 Bean 或配置中心。
