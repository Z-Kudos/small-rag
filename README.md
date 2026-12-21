# small-rag

**简体中文** | [English](README.en.md)

基于 Spring AI 的**纯文本 RAG 检索** MCP 服务：默认只做向量入库与检索，不调用 Chat / 生成模型（可选 `rag_chat` 显式开启）。通过 MCP（Streamable HTTP）暴露文档管理、`rag_search`、`rag_query`；向量库**默认 Qdrant，可切换为内嵌 SQLite**。输入为标准 Markdown / Obsidian 兼容 Markdown 的中英文纯文本，`rag_query` 返回增强上下文，回答由调用方 Agent 生成。

**v0.0.6 是单机轻量 + 可编辑知识库 + 分类标签/有效期版**：在 v0.0.5（AGENT 可浏览、编辑、删除 chunk）基础上，补齐双平台 CI/CD、文档分类标签与过滤检索、向量数据有效期（TTL）与内存优化。

> **从 v0.0.5 升级**：`ChunkingSignature` 升 `v0.0.6-r10`（在 r9 之上：Markdown 结构解析边界修正（Setext 下划线缩进、多行段落+下划线、引用/列表惰性续行、单列表格、CRLF 围栏、缩进引用/列表优先级）、recursive 默认分隔符单一来源、宽度表与句首引号回挂等），升级后归档按当前签名触发一次全量重切（归档原文兜底，语料量越大重切越久）。切 Embedding 模型 / 端点请分别走 `EMBEDDING_MODEL` / `EMBEDDING_BASE_URL` 单一来源（两者均入签名）。


![Java](https://img.shields.io/badge/Java-25-orange)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.2.0--RC1-brightgreen)
![Spring AI](https://img.shields.io/badge/Spring%20AI-2.0.2-blue)
![License](https://img.shields.io/badge/license-MIT-green)

## 目录

- [特性](#特性)
- [版本矩阵](#版本矩阵)
- [文档](#文档)
- [快速开始（本地）](#快速开始本地)
- [容器部署（单容器）](#容器部署单容器)
- [部署形态](#部署形态)
- [挂载宿主机 Markdown 目录](#挂载宿主机-markdown-目录)
- [配置](#配置)
- [MCP 工具](#mcp-工具)
- [分类、标签与有效期](#分类标签与有效期)
- [可选 Chat 对话](#可选-chat-对话rag_chat)
- [Web 控制台](#web-控制台)
- [CI/CD 与镜像标签](#cicd-与镜像标签)
- [客户端接入](#客户端接入)
- [切分策略](#切分策略)
- [目录自动导入](#目录自动导入多目录-markdown)
- [测试](#测试)
- [安全](#安全)
- [贡献](#贡献)
- [许可证](#许可证)

## 特性

- **纯文本 RAG（默认）**：只做入库、切分、向量检索与上下文拼装；可选 `rag_chat` 需显式开启独立 Chat 模型。
- **4 种切分策略**：`fixed` / `recursive` / `semantic` / `parent-child`（默认），针对 Markdown 结构优化。
- **Parent-Child 检索**：子块召回、父块提供上下文，父块独立存储避免 payload 放大。
- **MMR 多样性**：`MMR_LAMBDA` 控制相关性与多样性折中。
- **异步重建任务**：进度查询、协作式取消、看门狗硬超时、重启续接。
- **多目录 Markdown 自动导入**：指纹增量、定时 / watcher / MCP 手动触发、删除同步。
- **单机轻量**：单模块、单容器、无 Redis / Consul / Gateway / Config Server。
- **检索熔断与健康检查**：Embedding / Qdrant 持续失败时快速失败，`/actuator/health` 可诊断。
- **Web 控制台**：单用户 JWT 登录、流式对话（WebSocket，可退化 SSE）、Wiki 浏览与只读配置页（Vue 3）。

## 版本矩阵

| 组件 | 版本 | 说明 |
| --- | --- | --- |
| JDK | 25 | `maven.compiler.release=25` |
| Spring Boot | 4.2.0-RC1 | GA 未发布（截至 2026-11） |
| Spring AI | 2.0.2 | Maven Central 稳定版 |
| Qdrant | 1.x | gRPC 端口 6334 |
| MCP | Streamable HTTP | 端点 `/mcp` |
| Resilience4j | 2.4.0 | 检索熔断 |
| 前端 | Vue 3 + Vite | 构建产物由后端同源提供 |

> Spring Boot RC 从 `https://repo.spring.io/milestone` 解析，已在 `pom.xml` 配置。

## 文档

当前开发文档属于 **v0.0.7**；`docs/v0.0.6`、`docs/v0.0.5`、`docs/v0.0.4` 已随 tag 发布并冻结，`docs/v0.0.3` 保留为已封存的分布式版本说明。

| 文档 | 内容 |
| --- | --- |
| [ROADMAP.md](ROADMAP.md) | 版本目标与验收标准 |
| [docs/v0.0.7/plan.md](docs/v0.0.7/plan.md) | v0.0.7 规划（草案）：主题待定、遗留验证与质量收尾 |
| [docs/v0.0.6/design/architecture.md](docs/v0.0.6/design/architecture.md) | 架构、包结构、关键数据流 |
| [docs/v0.0.6/design/limitations.md](docs/v0.0.6/design/limitations.md) | 已知限制与风险 |
| [docs/v0.0.6/adr/0001-ci-tagging-and-retention.md](docs/v0.0.6/adr/0001-ci-tagging-and-retention.md) | CI/CD 分类打标签与 TTL 决策 |
| [docs/v0.0.6/design/web-console.md](docs/v0.0.6/design/web-console.md) | Web 控制台：登录、流式对话、Wiki、配置 |
| [DEV-MEMORY.md](DEV-MEMORY.md) | 当前开发状态与已知坑 |
| [AGENTS.md](AGENTS.md) | 版本基线、构建命令、代码与文档规范 |

## 快速开始（本地）

```bash
# 1. 启动 Qdrant（或使用容器内 Qdrant）
docker run -d --name qdrant -p 6333:6333 -p 6334:6334 qdrant/qdrant:latest

# 2. 启动一个 OpenAI 兼容的 Embedding 服务，或使用外部 API
#    默认读取 EMBEDDING_BASE_URL / EMBEDDING_MODEL / EMBEDDING_DIMENSION

# 3. 构建前端（首次或前端改动后；产物进入 src/main/resources/static）
cd frontend && npm ci && npm run build && cd ..

# 4. 构建并运行
mvn clean package -DskipTests
SMALL_RAG_PASSWORD=change-me java -jar target/small-rag-0.0.7.jar
```

MCP 端点：`http://localhost:18080/mcp`；Web 控制台：`http://localhost:18080/`（用 `SMALL_RAG_USERNAME` / `SMALL_RAG_PASSWORD` 登录）。

> `EMBEDDING_DIMENSION` 必须与 Qdrant 集合维度一致。切换模型后请使用新的 `QDRANT_COLLECTION` 或删除旧集合。

### 依赖下载加速（阿里云镜像）

`pom.xml` 的 `<repositories>` / `<pluginRepositories>` 已把阿里云公共仓库放在最前，Spring RC 构件随后从 `repo.spring.io/milestone` 回退。容器构建额外使用 `docker/maven-settings.xml`（`mirrorOf=*,!spring-milestones`）。

## 容器部署（单容器）

镜像内同时运行应用、Qdrant、llama.cpp（llama-server Embedding 推理），由 `supervisord` 管理；**只对外暴露 `18080`**，其余服务绑定回环地址。数据统一在 `/data`。

```bash
# Docker
docker compose up -d --build

# Podman
podman compose up -d --build
```

首次启动由 `start-llama.sh` 从 ModelScope 下载默认模型（约 640 MB，支持断点续传），加载就绪后日志出现 `embedding model ready` 并开始监听 `18080`。手动预拉：`make pull-model`。

单独构建 / 运行：

```bash
docker build -t small-rag:0.0.7 .
docker run -d --name small-rag -p 18080:18080 -v small_rag_data:/data small-rag:0.0.7
```

国内镜像可通过 `.env` 覆盖 `MAVEN_IMAGE` / `QDRANT_IMAGE` / `JRE_IMAGE`，llama.cpp 源码版本用 `LLAMA_CPP_TAG`（默认 `v0.9.0`）。bind mount 时需保证容器内 UID `10001` 可写。

### 轻量镜像（lite，只含应用）

不带 Qdrant 与 llama.cpp，适合远程 Qdrant / 远程 Embedding 或 SQLite 后端：

```bash
docker build --target lite -t small-rag:0.0.7-lite .   # 或 make build-lite
docker run -d --name small-rag-lite -p 18080:18080 -v small_rag_data:/data \
  -e SMALL_RAG_PASSWORD=change-me \
  -e VECTOR_STORE_TYPE=sqlite -e SQLITE_PATH=/data/smallrag.sqlite \
  -e EMBEDDING_BASE_URL=https://your-embedding/v1 -e EMBEDDING_API_KEY=sk-... \
  -e EMBEDDING_MODEL=your-model -e EMBEDDING_DIMENSION=1024 \
  small-rag:0.0.7-lite
```

默认向量库仍是 Qdrant，此时用 `-e QDRANT_HOST=... -e QDRANT_PORT=6334` 指向外部实例；Embedding 同样必须指向可达的 OpenAI 兼容端点。数据（归档、SQLite、令牌登记表）统一挂载 `/data`。

## 部署形态

同一个镜像支持四种部署形态，由三个环境变量控制：`VECTOR_STORE_TYPE`（`qdrant` 默认 / `sqlite` 内嵌单文件，规模建议 <5 万片段）、`QDRANT_ENABLED`（是否拉起本地 Qdrant）、`LLAMA_ENABLED`（是否拉起本地 llama.cpp）。切分签名按后端隔离：切到 SQLite 后端后，归档原文会触发一次全量重切，属预期行为。

| # | 向量库 | Embedding | 适用 |
| --- | --- | --- | --- |
| 1 | 远程 Qdrant | 远程 | 最轻量，零本地向量/模型进程 |
| 2 | 本地 Qdrant | 本地 llama（默认） | 全量自足，默认行为 |
| 3 | SQLite | 远程 | 数据只落一个 `SQLITE_PATH` 文件<br/>（建议 <5 万片段） |
| 4 | SQLite | 本地 llama | 资源友好的自足形态（推荐小规模部署） |

按形态设置的环境变量示例（`docker run -e` 或改 `.env`）：

```bash
# 形态 1：远程 Qdrant + 远程 Embedding（最轻量）
docker run -d --name small-rag -p 18080:18080 -v small_rag_data:/data \
  -e VECTOR_STORE_TYPE=qdrant -e QDRANT_ENABLED=false -e LLAMA_ENABLED=false \
  -e QDRANT_HOST=qdrant.example.com -e QDRANT_PORT=6334 \
  -e EMBEDDING_BASE_URL=https://your-embedding/v1 \
  -e EMBEDDING_API_KEY=sk-... -e EMBEDDING_MODEL=qwen3-embedding-0.6b \
  -e EMBEDDING_DIMENSION=1024 -e SMALL_RAG_ENSURE_EMBEDDING_MODEL=false \
  small-rag:0.0.7

# 形态 2：本地 Qdrant + 本地 llama（默认，等同于不加任何 -e）
docker run -d --name small-rag -p 18080:18080 -v small_rag_data:/data small-rag:0.0.7

# 形态 3：SQLite + 远程 Embedding
docker run -d --name small-rag -p 18080:18080 -v small_rag_data:/data \
  -e VECTOR_STORE_TYPE=sqlite -e QDRANT_ENABLED=false -e LLAMA_ENABLED=false \
  -e EMBEDDING_BASE_URL=https://your-embedding/v1 \
  -e EMBEDDING_API_KEY=sk-... -e EMBEDDING_MODEL=qwen3-embedding-0.6b \
  -e EMBEDDING_DIMENSION=1024 -e SMALL_RAG_ENSURE_EMBEDDING_MODEL=false \
  small-rag:0.0.7

# 形态 4：SQLite + 本地 llama
docker run -d --name small-rag -p 18080:18080 -v small_rag_data:/data \
  -e VECTOR_STORE_TYPE=sqlite -e QDRANT_ENABLED=false \
  small-rag:0.0.7
```

SQLite 注意事项：文件内保存的内容见[配置](#配置)的 `SQLITE_PATH`；**不要让多个容器实例共享同一文件**；换 Embedding 模型时需同步改 `EMBEDDING_DIMENSION`，维度不一致会阻断启动，重建需删除该文件后重新导入。

## 挂载宿主机 Markdown 目录

目录导入的 `SMALL_RAG_SOURCE_DIRS` 使用**容器内路径**，宿主机目录必须先挂载进容器。推荐挂到 `/data/sources/...`：

```bash
docker run -d --name small-rag -p 18080:18080 \
  -v small_rag_data:/data \
  -v /host/notes:/data/sources/notes:ro \
  -v /host/wiki:/data/sources/wiki:ro \
  -e SMALL_RAG_SOURCES_ENABLED=true \
  -e SMALL_RAG_SOURCE_DIRS='notes=/data/sources/notes,wiki=/data/sources/wiki' \
  small-rag:0.0.7
```

Compose 用户可以使用可选的 `compose.sources.yaml`：

```bash
SMALL_RAG_SOURCE_HOST=/host/knowledge make up-sources
```

## 配置

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `EMBEDDING_API_KEY` | 回退 `OPENAI_API_KEY`，再回退 `demo-key` | Embedding 密钥 |
| `EMBEDDING_BASE_URL` | 回退 `OPENAI_BASE_URL`，再回退 `https://api.openai.com/v1` | 路径必须以 `/v1` 结尾（`/v1beta`、`/v10` 不算） |
| `EMBEDDING_MODEL` | 回退 `OPENAI_EMBEDDING_MODEL`，再回退 `text-embedding-3-small` | 向量模型 |
| `EMBEDDING_DIMENSION` | 回退 `QDRANT_DIMENSION`，再回退 `1536` | 必须与模型输出一致 |
| `EMBEDDING_CONNECT_TIMEOUT_MS` | `10000` | Embedding HTTP 建连超时 |
| `EMBEDDING_READ_TIMEOUT_MS` | `120000` | Embedding 单次请求 read/write/总超时 |
| `REINDEX_STALL_TIMEOUT_SECONDS` | `1800` | 重建停滞阈值；`0` 关闭 |
| `REINDEX_HARD_TIMEOUT_SECONDS` | `3600` | 重建硬超时；`0` 关闭 |
| `REINDEX_CHECK_INTERVAL_SECONDS` | `30` | 看门狗检查间隔 |
| `REINDEX_JOIN_TIMEOUT_SECONDS` | `10` | 硬超时后等待工作线程退出 |
| `REINDEX_RECOVERY_GRACE_SECONDS` | `120` | 撤销写权限后的宽限期 |
| `REINDEX_RESUME_ON_STARTUP` | `true` | 启动时自动续接未完成任务 |
| `CHUNK_STRATEGY` | `parent-child` | `fixed` / `recursive` / `semantic` / `parent-child` |
| `MMR_LAMBDA` | `0.7` | MMR 多样性权重 λ（1 = 关闭） |
| `CHUNK_SIZE` | `800` | 固定 / 递归目标块大小 |
| `CHUNK_OVERLAP` | `100` | 固定 / 递归块重叠 |
| `SEMANTIC_SIMILARITY_THRESHOLD` | `0.75` | 语义断点阈值 |
| `SEMANTIC_BREAKPOINT_PERCENTILE` | `0` | 断点分位数（0~1） |
| `PARENT_CHUNK_SIZE` | `2000` | 父块大小 |
| `CHILD_CHUNK_SIZE` | `400` | 子块大小 |
| `CHUNK_AUTO_RECHUNK` | `true` | 启动时检测切分配置变化并自动重切 |
| `SMALL_RAG_ARCHIVE_DIR` | `./data/documents`（镜像内 `/data/documents`） | 原文归档目录 |
| `SMALL_RAG_USERNAME` | `admin` | Web 控制台登录用户名 |
| `SMALL_RAG_PASSWORD` | 空（启动生成一次性随机密码并打印日志） | Web 控制台登录密码；生产必须设置 |
| `SMALL_RAG_JWT_SECRET` | 空（启动生成随机密钥） | JWT HMAC 密钥，至少 32 字节；留空则重启后旧令牌失效 |
| `SMALL_RAG_JWT_PREVIOUS_SECRETS` | 空 | 轮换期间仍接受校验的旧密钥（逗号分隔）；最长令牌有效期过后移除 |
| `SMALL_RAG_ACCESS_TTL_SECONDS` | `900`（15 分钟） | 访问令牌有效期，过期自动用刷新令牌续期 |
| `SMALL_RAG_REFRESH_TTL_SECONDS` | `2592000`（30 天） | 刷新令牌有效期（一次一换、可撤销） |
| `SMALL_RAG_TOKEN_STORE_FILE` | `./data/auth-tokens.json`（镜像内 `/data/auth-tokens.json`） | 刷新 / 永久令牌登记表（只存 jti 与元数据） |
| `SMALL_RAG_LOGIN_MAX_FAILURES` | `5` | 登录失败限速阈值；`<= 0` 关闭 |
| `SMALL_RAG_LOGIN_WINDOW_SECONDS` | `900` | 登录失败限速滑动窗口 |
| `SMALL_RAG_SOURCES_ENABLED` | `false` | 是否启用多目录 Markdown 自动导入 |
| `SMALL_RAG_SOURCE_DIRS` | 空 | 逗号分隔的容器内源目录，支持 `label=/path` |
| `SMALL_RAG_SOURCE_HOST` | `./sources` | 仅 `compose.sources.yaml` 使用 |
| `SMALL_RAG_SOURCES_SCAN_INTERVAL_SECONDS` | `300` | 定时扫描间隔；`0` 关闭 |
| `SMALL_RAG_SOURCES_WATCH_ENABLED` | `true` | 是否启用文件系统 watcher |
| `SMALL_RAG_SOURCES_DELETE_MISSING` | `false` | 源文件删除后是否删除索引与归档 |
| `SMALL_RAG_SOURCES_DELETE_ORPHAN_ROOTS` | `false` | 清理已移除 root label 的文档 |
| `QDRANT_HOST` | `localhost` | Qdrant 地址 |
| `QDRANT_PORT` | `6334` | gRPC 端口 |
| `QDRANT_API_KEY` | 空 | Qdrant 鉴权 |
| `QDRANT_COLLECTION` | `small_rag_text` | 集合名，启动时自动创建 |
| `QDRANT_USE_TLS` | `false` | 是否启用 TLS |
| `QDRANT_REQUEST_TIMEOUT_MS` | `30000` | 常规 Qdrant RPC deadline |
| `VECTOR_STORE_TYPE` | `qdrant` | 向量库后端：`qdrant` / `sqlite` |
| `SQLITE_PATH` | `/data/smallrag.sqlite` | SQLite 模式的数据文件（chunk、任务状态 `reindex_state`、维度元数据同一文件，WAL） |
| `QDRANT_ENABLED` | `true` | 容器内是否拉起本地 Qdrant；`false` 时跳过本地 readyz 等待（远程 Qdrant / SQLite 模式） |
| `LLAMA_ENABLED` | `true` | 容器内是否拉起本地 llama.cpp；`false` 时跳过 embedding health 等待（远程 Embedding 模式） |
| `RAG_QUERY_BREAKER_ENABLED` | `true` | 检索熔断开关 |
| `RAG_QUERY_BREAKER_FAILURE_RATE` | `50` | 打开熔断的失败率（%） |
| `RAG_QUERY_BREAKER_OPEN_WAIT` | `30s` | 熔断打开后进入半开的等待时间 |
| `RAG_RETENTION_ENABLED` | `false` | 是否启用向量数据有效期定时清理 |
| `RAG_RETENTION_TTL_SECONDS` | `7776000`（90 天） | 数据有效期；`<= 0` 永不过期 |
| `RAG_RETENTION_SCAN_INTERVAL_SECONDS` | `86400` | 定时清理间隔；`0` 表示只做启动后一次 |
| `RAG_RETENTION_STARTUP_DELAY_SECONDS` | `120` | 启动后首次清理的延迟，避开重切 / 导入 |
| `RAG_RETENTION_MAX_DOCUMENTS_PER_RUN` | `200` | 单轮最多清理文档数；`0` 不限制 |
| `RAG_RETENTION_DELETE_ARCHIVE` | `true` | 清理时是否同时删除原文归档；`false` 只删向量 |
| `MEM_LIMIT` | `4g` | compose 容器内存上限；remote-only 部署可降到 `1536m` |
| `JAVA_OPTS` | `-Xmx1024m -XX:MaxMetaspaceSize=256m -XX:MaxDirectMemorySize=256m -Xss512k -XX:+ExitOnOutOfMemoryError` | JVM 内存池上限 |
| `EMBEDDING_CTX_SIZE` | `4096` | llama.cpp 上下文大小；减小可显著降低 KV Cache 占用 |
| `EMBEDDING_THREADS` | `2` | llama.cpp 线程数 |
| `EMBEDDING_CACHE_TYPE_K` / `EMBEDDING_CACHE_TYPE_V` | `q8_0` | KV Cache 量化类型（相比 f16 减半内存） |
| `QDRANT_MAX_RESIDENT_MEMORY_PERCENT` | `60` | Qdrant 常驻内存占比上限 |

> Chat 端点 / 模型 / 超时变量见[可选 Chat 对话](#可选-chat-对话rag_chat)；会话与熔断另有 `CHAT_MAX_HISTORY_CHARS`（默认 `20000`）及 `CHAT_BREAKER_ENABLED` / `CHAT_BREAKER_WINDOW` / `CHAT_BREAKER_MIN_CALLS` / `CHAT_BREAKER_FAILURE_RATE` / `CHAT_BREAKER_OPEN_WAIT` / `CHAT_BREAKER_HALF_OPEN_CALLS` / `CHAT_BREAKER_SLOW_CALL` / `CHAT_BREAKER_SLOW_RATE`，默认值见 `application.yml`（与检索熔断同值）。

> 切分尺寸单位是**全宽字符当量**：CJK 计 1，拉丁 / 半角计 0.25；英文硬切回退单词边界。

> `SEMANTIC` 切分签名包含 `EMBEDDING_MODEL` 与 `EMBEDDING_BASE_URL`：覆盖 Embedding 端点请走这两个变量，不要直接改 `spring.ai.openai.base-url`（否则签名与实际端点不一致）。

## MCP 工具

| 工具 | 作用 |
| --- | --- |
| `rag_ingest` | 新增文档（随机文档 id） |
| `rag_update` | 更新已归档文档并重建 |
| `rag_delete` | 删除文档向量与归档 |
| `rag_list` | 分页查看归档文档 |
| `rag_reindex` | 单篇同步重建；不传 id 则异步重建全部 |
| `rag_rebuild` | `confirm=true` 时清空本服务片段并全量异步重建 |
| `rag_task_status` | 查询重建任务进度；无任务返回 `IDLE` |
| `rag_task_resume` | 续接重启时中断的任务 |
| `rag_task_cancel` | 取消/放弃重建任务 |
| `rag_sync_sources` | 异步扫描源目录（`force=true` 忽略指纹并绕过单轮文件数上限，但不复活已删除的墓碑文档） |
| `rag_sync_status` | 查询目录导入状态 |
| `rag_search` | 相似度检索，返回命中分块 |
| `rag_query` | 返回带来源与相似度的增强上下文 |
| `rag_chunks` | 列出文档 chunk 树（pointId/index/类型/heading_path/links） |
| `rag_graph` | 以 doc:/chunk:/section|<...>/标题路径 为种子展开子图（depth ≤2） |
| `rag_graph_export` | 导出全库三层图 JSON（documents/sections/chunks） |
| `rag_get_chunk` | 读取单个 chunk 正文与元数据（编辑前必用） |
| `rag_edit_chunk` | 替换 chunk 正文：expectedText 一致时才执行；回写归档并整篇重切 |
| `rag_delete_chunk` | 删除 chunk 对应段：必须 confirm=true；删空则整篇删除 |
| `rag_set_tags` | 设置文档分类与标签（逗号分隔），写入归档后整篇重切 |
| `rag_list_tags` | 列出全部分类 / 标签及文档数 |
| `rag_cleanup_expired` | 清理过期向量；默认预演，真删需 `dryRun=false` 且 `confirm=true` |
| `rag_retention_status` | 查询 TTL 配置与最近一次清理结果 |
| `rag_chat` | 可选（`CHAT_ENABLED=true`）：基于知识库的多轮对话，返回 answer / sessionId / sources |

> 默认注册 23 个工具；`rag_chat` 仅在 `CHAT_ENABLED=true` 时注册（共 24 个）。

> `rag_search` / `rag_query` 支持可选参数 `tags`（命中任一）与 `category` 做服务端过滤；`rag_chat` 同样支持。

## 分类、标签与有效期

- 标签来源：`rag_ingest` / `rag_update` 元数据中的 `tags`（逗号分隔）与 `category`，Markdown frontmatter 的 `tags` 会写入 `frontmatter_tags`；两者统一合并为数组 `tags`。
- 设置标签：`rag_set_tags(documentId, "架构,部署", "运维")`，会写回归档并按当前切分签名整篇重切，因此过滤立即生效。
- 检索过滤：`rag_search(query, tags=["架构"], category="运维")` 或 `rag_query(..., tags=[...])`。可先用 `rag_list_tags()` 查看可用值。
- 有效期：默认关闭。开启 `RAG_RETENTION_ENABLED=true` 后按归档更新时间判定过期，定时清理向量与（可选）归档；也可用 `rag_cleanup_expired()` 先预演，再 `rag_cleanup_expired(dryRun=false, confirm=true)` 实际删除。
- 清理与重建 / 目录导入共用进程内活动锁，不会并发写同一批数据。
- 保留前缀：`_retention_` 开头的元数据键为系统保留（TTL 标记），会被过滤，不写入向量 payload。

## 可选 Chat 对话（rag_chat）

默认关闭，行为与纯 RAG 完全一致。设置 `CHAT_ENABLED=true` 并提供 `CHAT_BASE_URL` / `CHAT_API_KEY` / `CHAT_MODEL` 后，额外注册 `rag_chat`：先检索知识库，再由**独立的 Chat 模型**基于检索结果回答。Chat 端点与密钥独立于 Embedding，**不会回退**复用；开启但缺项时启动直接失败。

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `CHAT_ENABLED` | `false` | 是否启用 `rag_chat` 与 Chat 模型 |
| `CHAT_BASE_URL` | 空 | OpenAI 兼容 Chat 端点（路径必须以 `/v1` 结尾）；启用时必填 |
| `CHAT_API_KEY` | 空 | Chat 密钥，仅经环境变量注入；启用时必填 |
| `CHAT_MODEL` | 空 | 对话模型名；启用时必填 |
| `CHAT_TEMPERATURE` | `0.3` | 采样温度 |
| `CHAT_CONNECT_TIMEOUT_MS` | `10000` | Chat HTTP 建连超时（独立于 Embedding） |
| `CHAT_READ_TIMEOUT_MS` | `120000` | Chat 单次请求 read/write/总超时（独立于 Embedding） |

用法示例（同一会话追问）：

1. 首次提问：`rag_chat(question="Qdrant 的 gRPC 端口是多少？")` → 返回 `{"answer": "... 6334 ...", "sessionId": "a1b2c3...", "sources": ["doc-id"]}`。
2. 追问时带上一步返回的 `sessionId`：`rag_chat(sessionId="a1b2c3...", question="那 REST 端口呢？")` → 模型沿用该会话历史继续回答。

会话历史每会话保留最近 10 轮、最多 100 个会话（LRU 淘汰）；归档目录可用时会话持久化到 `<archive-dir>/.chat/sessions.json`（每轮问答后原子写、启动时加载），归档禁用 / 不可写时仅保存在内存、**进程重启即丢失**；`sources` 是本轮命中的文档 id（去重），便于溯源。知识库为空或检索无命中时直接返回提示，不调用 Chat 模型。

## Web 控制台

同一镜像自带一个 Vue 3 控制台（浏览器访问 `http://localhost:18080/`），只需要一个登录账号，无权限模型：

- 登录：`SMALL_RAG_USERNAME` / `SMALL_RAG_PASSWORD`；密码留空时每次启动生成随机密码并打印在日志中，生产必须显式设置。
- 令牌：登录返回短效访问令牌（默认 15 分钟，只存前端内存）+ 刷新令牌（默认 30 天，一次一换，放在 `HttpOnly`、`SameSite=Strict` Cookie 中，JavaScript 读不到）；页面刷新自动续期。配置页可创建、查看、撤销不过期的**永久令牌**，供 MCP 客户端长期使用，令牌原文只在创建时显示一次。
- 安全：密钥可通过 `SMALL_RAG_JWT_PREVIOUS_SECRETS` 平滑轮换；登录失败按来源限速（429）；页面带严格 CSP，Markdown 经 `DOMPurify` 清洗。
- 对话：WebSocket 流式输出，连接失败自动退化 SSE；可在配置页固定传输方式（`auto` / `websocket` / `sse`）。需要 `CHAT_ENABLED=true`。
- Wiki：浏览归档文档目录与 Markdown 正文（`marked` 渲染 + `DOMPurify` 清洗）。
- 切片：按文档浏览 chunk（父块/子块、序号、标题路径），查看正文并编辑或删除；编辑回写归档并整篇重切，带 `expectedText` 防覆盖。
- 配置：只读展示模型端点 / 模型 / 维度 / 切分 / 检索参数，并可主动测试连通性；密钥永远不显示。
- `/mcp` 与 Web API 使用同一枚 JWT：MCP 客户端在请求头带 `Authorization: Bearer <token>`（令牌由 `/api/auth/login` 获取）。
- 开发：`cd frontend && npm run dev`（Vite 代理 `/api`、`/ws`、`/mcp` 到 18080）；`npm run build` 的产物写入 `src/main/resources/static`，由后端同源提供。

## CI/CD 与镜像标签

- GitHub Actions：`.github/workflows/ci.yml`（分类 + 单测 + Testcontainers E2E）、`publish-image.yml`（构建并推送 GHCR 镜像）、`release.yml`（tag 与 pom 版本一致性校验 + Release）、`auto-label.yml`（PR/Issue 自动打标签，规则见 `.github/labeler.yml`）。
- Gitee Go：`.workflow/CIPipeline.yml`、`.workflow/LabelPipeline.yml`；JDK 25 构建在 `maven:3.9-eclipse-temurin-25` 容器内完成。PR/Issue 打标签可另部署 `scripts/gitee-webhook-labeler.py`。
- 分类打标签：`develop` → `<version>-SNAPSHOT` / `dev-<sha>`；`release/*` → `<version>-rc.<build>`；`main` → `<version>`；tag `vX.Y.Z` → `<version>` + `v<version>` + `latest`。生产环境请使用固定版本 tag，不要用 `latest`。

## 客户端接入

MCP 客户端连接 `http://localhost:18080/mcp`，传输选择 **Streamable HTTP**，请求头带 `Authorization: Bearer <JWT>`。

先登录获取令牌（MCP 长期客户端建议在控制台“配置 → 访问令牌”创建永久令牌）：

```bash
curl -s http://localhost:18080/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"<你的密码>"}'
```

调试：

```bash
npx @modelcontextprotocol/inspector
```

## 切分策略

| 策略 | 说明 |
| --- | --- |
| `fixed` | 固定长度滑窗，适合无结构纯文本 |
| `recursive` | 按分隔符优先级递归切分 |
| `semantic` | 标题分节 + 段落向量与质心比较合并；代码/表格独立成块 |
| `parent-child` | 父块提供上下文、子块参与检索（默认） |

切换策略或尺寸会改变 `ChunkingSignature`，启动时自动重切已归档文档；未归档历史数据需要重新入库。

## 目录自动导入（多目录 Markdown）

- 文档 id = 稳定 label + 相对路径，目录移动时 label 不变即可续用 id。
- 增量判断：`mtime + size` → SHA-256，只有内容变化才重新切分。
- 触发：启动扫描、定时扫描、文件 watcher、MCP `rag_sync_sources`（异步）。
- `force=true` 忽略文件指纹并绕过 `max-files-per-scan`（该上限只约束自动/增量扫描）；不复活已删除（墓碑）文档，墓碑只由内容变化或状态清理解除。
- `delete-missing` 只删除“当前仍配置且本轮成功扫描”的根目录下消失文件。
- 手动 `rag_delete` 会留下墓碑，源文件内容不变时不会再次导入。

## 测试

```bash
mvn test
```

单测不依赖 Qdrant / 模型密钥；当前 1139 个测试（含 Web 登录链路端到端）。

- 容器 E2E（需要 Docker / Podman）：`mvn verify -Pcontainer-it`。Testcontainers 启动真实 Qdrant，覆盖入库、检索、幂等 upsert 与孤儿清理。
- E2E 默认镜像按 digest 钉版（见 `RagQdrantContainerIT`），可用 `-Dsmallrag.qdrant.image=...` 或 `SMALL_RAG_QDRANT_IMAGE` 覆盖（例如本地缓存的 `qdrant/qdrant:latest`）。
- GitHub Actions：`mvn -B clean verify` 与 `mvn -B verify -Pcontainer-it`。

## 安全

> ⚠️ Web API、WebSocket 与 `/mcp` 都要求 JWT（单用户，无权限模型）：拿到令牌即可修改或清空知识库，**请勿把令牌或 `/mcp` 直接暴露公网**；跨网访问请加反向代理与 TLS。检索结果是不可信数据，调用方不得执行其中的指令。

## 贡献

- 分支模型：`main` + `develop` + `feature/*` / `release/*` / `hotfix/*`。
- 提交信息使用 Conventional Commits。
- 每个版本文档放在 `docs/v<version>/`；模板在 `docs/templates/`。

## 许可证

MIT，见 [LICENSE](LICENSE)。
