# small-rag

[简体中文](README.md) | **English**

A **pure-text RAG retrieval** MCP service built on Spring AI: by default it only performs vector ingestion and retrieval and never calls a chat/generation model (optional `rag_chat` must be enabled explicitly). Document management, `rag_search`, and `rag_query` are exposed over MCP (Streamable HTTP); the vector store is **Qdrant by default, switchable to an embedded SQLite store**. Input is Markdown / Obsidian-compatible Markdown in Chinese or English; `rag_query` returns augmented context and the caller's agent generates the answer.

**v0.0.6 is the single-node lightweight, agent-editable, tag-aware edition**: on top of v0.0.5 (agents can browse, edit, and delete chunks), it adds dual-platform CI/CD, document tags with filtered retrieval, vector-data retention (TTL), and memory optimization.

> **Upgrading from v0.0.5**: the chunking signature bumps to `v0.0.6-r10` (on top of r9: Markdown structure parsing boundaries corrected (Setext underline indentation, multi-line paragraphs plus underline, lazy continuation in quotes/lists, single-column tables, CRLF fences, indented quote/list priority), a single source for recursive default separators, width-table and leading-quote reattachment fixes); on first start archives under the current signature trigger a one-time full reindex (originals archived safely; longer for bigger corpora). Change embedding models / endpoints via the single `EMBEDDING_MODEL` / `EMBEDDING_BASE_URL` sources (both are part of the signature).


![Java](https://img.shields.io/badge/Java-25-orange)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.2.0--RC1-brightgreen)
![Spring AI](https://img.shields.io/badge/Spring%20AI-2.0.2-blue)
![License](https://img.shields.io/badge/license-MIT-green)

## Contents

- [Features](#features)
- [Version matrix](#version-matrix)
- [Documentation](#documentation)
- [Quick start (local)](#quick-start-local)
- [Container deployment (single container)](#container-deployment-single-container)
- [Deployment shapes](#deployment-shapes)
- [Mount host Markdown directories](#mount-host-markdown-directories)
- [Configuration](#configuration)
- [MCP tools](#mcp-tools)
- [Classification, tags and retention](#classification-tags-and-retention)
- [Optional chat](#optional-chat-rag_chat)
- [Web console](#web-console)
- [CI/CD and image tags](#cicd-and-image-tags)
- [Client access](#client-access)
- [Chunking strategies](#chunking-strategies)
- [Directory import](#directory-import-multiple-markdown-roots)
- [Testing](#testing)
- [Security](#security)
- [Contributing](#contributing)
- [License](#license)

## Features

- **Pure-text RAG (default)**: ingestion, chunking, vector retrieval, and context assembly; optional `rag_chat` requires an explicitly enabled, independent chat model.
- **4 chunking strategies**: `fixed` / `recursive` / `semantic` / `parent-child` (default), optimized for Markdown structure.
- **Parent-Child retrieval**: child chunks are matched, parent chunks provide context, and parents are stored separately to avoid payload amplification.
- **MMR diversity**: `MMR_LAMBDA` controls the relevance/diversity trade-off.
- **Async reindex tasks**: progress queries, cooperative cancellation, watchdog hard timeout, resume after restart.
- **Multi-directory Markdown import**: fingerprint-based incremental sync, scheduled / watcher / MCP triggers, delete propagation.
- **Single-node lightweight**: one module, one container, no Redis / Consul / Gateway / Config Server.
- **Circuit breaker and health checks**: fast failure when Embedding / Qdrant keep failing, diagnosable via `/actuator/health`.
- **Web console**: single-user JWT login, streaming chat (WebSocket with SSE fallback), Wiki browsing and a read-only configuration page (Vue 3).

## Version matrix

| Component | Version | Notes |
| --- | --- | --- |
| JDK | 25 | `maven.compiler.release=25` |
| Spring Boot | 4.2.0-RC1 | GA not released (as of 2026-11) |
| Spring AI | 2.0.2 | Maven Central stable |
| Qdrant | 1.x | gRPC port 6334 |
| MCP | Streamable HTTP | Endpoint `/mcp` |
| Resilience4j | 2.4.0 | Retrieval circuit breaker |
| Frontend | Vue 3 + Vite | Built assets served by the backend |

> Spring Boot RC resolves from `https://repo.spring.io/milestone`, configured in `pom.xml`.

## Documentation

The current development documents belong to **v0.0.7**; `docs/v0.0.6`, `docs/v0.0.5` and `docs/v0.0.4` are frozen as of their tag releases; `docs/v0.0.3` is preserved for the archived distributed edition.

| Document | Contents |
| --- | --- |
| [ROADMAP.md](ROADMAP.md) | Version goals and acceptance criteria |
| [docs/v0.0.7/plan.md](docs/v0.0.7/plan.md) | v0.0.7 plan (draft): theme TBD, carry-over verification and quality work |
| [docs/v0.0.6/design/architecture.md](docs/v0.0.6/design/architecture.md) | Architecture, packages, key data flows |
| [docs/v0.0.6/design/limitations.md](docs/v0.0.6/design/limitations.md) | Known limitations and risks |
| [docs/v0.0.6/adr/0001-ci-tagging-and-retention.md](docs/v0.0.6/adr/0001-ci-tagging-and-retention.md) | CI/CD tag classification and TTL decision |
| [docs/v0.0.6/design/web-console.md](docs/v0.0.6/design/web-console.md) | Web console: login, streaming chat, Wiki, configuration |
| [DEV-MEMORY.md](DEV-MEMORY.md) | Current development state and pitfalls |
| [AGENTS.md](AGENTS.md) | Version baseline, build commands, code and documentation rules |

## Quick start (local)

```bash
# 1. Start Qdrant (or use the in-container Qdrant)
docker run -d --name qdrant -p 6333:6333 -p 6334:6334 qdrant/qdrant:latest

# 2. Start an OpenAI-compatible Embedding service, or use an external API
#    EMBEDDING_BASE_URL / EMBEDDING_MODEL / EMBEDDING_DIMENSION are read at startup

# 3. Build the frontend (first time or after frontend changes; output goes to src/main/resources/static)
cd frontend && npm ci && npm run build && cd ..

# 4. Build and run
mvn clean package -DskipTests
SMALL_RAG_PASSWORD=change-me java -jar target/small-rag-0.0.7.jar
```

MCP endpoint: `http://localhost:18080/mcp`; web console: `http://localhost:18080/` (log in with `SMALL_RAG_USERNAME` / `SMALL_RAG_PASSWORD`).

> `EMBEDDING_DIMENSION` must match the Qdrant collection dimension. After switching models, use a new `QDRANT_COLLECTION` or delete the old collection.

### Dependency download acceleration (Aliyun mirror)

`pom.xml` puts the Aliyun public repository first in `<repositories>` / `<pluginRepositories>`, falling back to `repo.spring.io/milestone` for Spring RC artifacts. Container builds additionally use `docker/maven-settings.xml` (`mirrorOf=*,!spring-milestones`).

## Container deployment (single container)

The image runs the application, Qdrant, and llama.cpp (llama-server Embedding) together under `supervisord`; **only `18080` is exposed** and the other services bind to loopback. Data lives under `/data`.

```bash
# Docker
docker compose up -d --build

# Podman
podman compose up -d --build
```

On first start `start-llama.sh` downloads the default model from ModelScope (about 640 MB, resumable) and logs `embedding model ready` before the app starts listening on `18080`. Manual pre-pull: `make pull-model`.

Build / run directly:

```bash
docker build -t small-rag:0.0.7 .
docker run -d --name small-rag -p 18080:18080 -v small_rag_data:/data small-rag:0.0.7
```

Use `.env` to override `MAVEN_IMAGE` / `QDRANT_IMAGE` / `JRE_IMAGE` for regional mirrors; `LLAMA_CPP_TAG` defaults to `v0.9.0`. Bind-mounted directories must be writable by container UID `10001`.

### Lite image (application only)

Without Qdrant and llama.cpp, for remote Qdrant / Embedding or the SQLite backend:

```bash
docker build --target lite -t small-rag:0.0.7-lite .   # or make build-lite
docker run -d --name small-rag-lite -p 18080:18080 -v small_rag_data:/data \
  -e SMALL_RAG_PASSWORD=change-me \
  -e VECTOR_STORE_TYPE=sqlite -e SQLITE_PATH=/data/smallrag.sqlite \
  -e EMBEDDING_BASE_URL=https://your-embedding/v1 -e EMBEDDING_API_KEY=sk-... \
  -e EMBEDDING_MODEL=your-model -e EMBEDDING_DIMENSION=1024 \
  small-rag:0.0.7-lite
```

The vector store still defaults to Qdrant: point it at an external instance with `-e QDRANT_HOST=... -e QDRANT_PORT=6334`, and Embedding at a reachable OpenAI-compatible endpoint. All state (archive, SQLite, token registry) lives under the mounted `/data`.

## Deployment shapes

The same image supports four deployment shapes, controlled by three environment variables: `VECTOR_STORE_TYPE` (`qdrant` by default, or `sqlite` for an embedded single-file store — recommended under ~50k chunks), `QDRANT_ENABLED` (whether to start the local Qdrant process), and `LLAMA_ENABLED` (whether to start the local llama.cpp process). The chunk-signature namespace is isolated per backend, so switching to SQLite triggers a one-time full reindex from the archive — expected behavior.

| # | Vector store | Embedding | Best for |
| --- | --- | --- | --- |
| 1 | Remote Qdrant | Remote | Lightest: no local vector or model processes |
| 2 | Local Qdrant | Local llama (default) | Fully self-contained, current default |
| 3 | SQLite | Remote | All data in one `SQLITE_PATH` file<br/>(under ~50k chunks) |
| 4 | SQLite | Local llama | Resource-friendly self-contained setup (small deployments) |

Per-shape environment examples (`docker run -e` or via `.env`):

```bash
# Shape 1: remote Qdrant + remote Embedding (lightest)
docker run -d --name small-rag -p 18080:18080 -v small_rag_data:/data \
  -e VECTOR_STORE_TYPE=qdrant -e QDRANT_ENABLED=false -e LLAMA_ENABLED=false \
  -e QDRANT_HOST=qdrant.example.com -e QDRANT_PORT=6334 \
  -e EMBEDDING_BASE_URL=https://your-embedding/v1 \
  -e EMBEDDING_API_KEY=sk-... -e EMBEDDING_MODEL=qwen3-embedding-0.6b \
  -e EMBEDDING_DIMENSION=1024 -e SMALL_RAG_ENSURE_EMBEDDING_MODEL=false \
  small-rag:0.0.7

# Shape 2: local Qdrant + local llama (default, equivalent to no -e flags)
docker run -d --name small-rag -p 18080:18080 -v small_rag_data:/data small-rag:0.0.7

# Shape 3: SQLite + remote Embedding
docker run -d --name small-rag -p 18080:18080 -v small_rag_data:/data \
  -e VECTOR_STORE_TYPE=sqlite -e QDRANT_ENABLED=false -e LLAMA_ENABLED=false \
  -e EMBEDDING_BASE_URL=https://your-embedding/v1 \
  -e EMBEDDING_API_KEY=sk-... -e EMBEDDING_MODEL=qwen3-embedding-0.6b \
  -e EMBEDDING_DIMENSION=1024 -e SMALL_RAG_ENSURE_EMBEDDING_MODEL=false \
  small-rag:0.0.7

# Shape 4: SQLite + local llama
docker run -d --name small-rag -p 18080:18080 -v small_rag_data:/data \
  -e VECTOR_STORE_TYPE=sqlite -e QDRANT_ENABLED=false \
  small-rag:0.0.7
```

SQLite notes: what the file holds is described under `SQLITE_PATH` in [Configuration](#configuration); **never share this file across multiple container instances**; when changing embedding models, update `EMBEDDING_DIMENSION` to match — a mismatch blocks startup, and switching models requires deleting the file and re-ingesting.

## Mount host Markdown directories

`SMALL_RAG_SOURCE_DIRS` uses **container paths**, so host directories must be mounted first. The recommended prefix is `/data/sources/...`:

```bash
docker run -d --name small-rag -p 18080:18080 \
  -v small_rag_data:/data \
  -v /host/notes:/data/sources/notes:ro \
  -v /host/wiki:/data/sources/wiki:ro \
  -e SMALL_RAG_SOURCES_ENABLED=true \
  -e SMALL_RAG_SOURCE_DIRS='notes=/data/sources/notes,wiki=/data/sources/wiki' \
  small-rag:0.0.7
```

Compose users can use the optional `compose.sources.yaml`:

```bash
SMALL_RAG_SOURCE_HOST=/host/knowledge make up-sources
```

## Configuration

| Variable | Default | Notes |
| --- | --- | --- |
| `EMBEDDING_API_KEY` | falls back to `OPENAI_API_KEY`, then `demo-key` | Embedding key |
| `EMBEDDING_BASE_URL` | falls back to `OPENAI_BASE_URL`, then `https://api.openai.com/v1` | The path must end with `/v1` (`/v1beta`, `/v10` do not count) |
| `EMBEDDING_MODEL` | falls back to `OPENAI_EMBEDDING_MODEL`, then `text-embedding-3-small` | Embedding model |
| `EMBEDDING_DIMENSION` | falls back to `QDRANT_DIMENSION`, then `1536` | Must match model output |
| `EMBEDDING_CONNECT_TIMEOUT_MS` | `10000` | Embedding HTTP connect timeout |
| `EMBEDDING_READ_TIMEOUT_MS` | `120000` | Embedding read/write/total timeout |
| `REINDEX_STALL_TIMEOUT_SECONDS` | `1800` | Stall threshold; `0` disables |
| `REINDEX_HARD_TIMEOUT_SECONDS` | `3600` | Hard timeout; `0` disables |
| `REINDEX_CHECK_INTERVAL_SECONDS` | `30` | Watchdog interval |
| `REINDEX_JOIN_TIMEOUT_SECONDS` | `10` | Wait for worker exit after hard timeout |
| `REINDEX_RECOVERY_GRACE_SECONDS` | `120` | Grace period after revoking writes |
| `REINDEX_RESUME_ON_STARTUP` | `true` | Auto-resume unfinished tasks on startup |
| `CHUNK_STRATEGY` | `parent-child` | `fixed` / `recursive` / `semantic` / `parent-child` |
| `MMR_LAMBDA` | `0.7` | MMR λ (1 = disabled) |
| `CHUNK_SIZE` | `800` | Fixed / recursive target size |
| `CHUNK_OVERLAP` | `100` | Fixed / recursive overlap |
| `SEMANTIC_SIMILARITY_THRESHOLD` | `0.75` | Semantic breakpoint threshold |
| `SEMANTIC_BREAKPOINT_PERCENTILE` | `0` | Breakpoint percentile (0–1) |
| `PARENT_CHUNK_SIZE` | `2000` | Parent size |
| `CHILD_CHUNK_SIZE` | `400` | Child size |
| `CHUNK_AUTO_RECHUNK` | `true` | Auto re-chunk when chunking config changes |
| `SMALL_RAG_ARCHIVE_DIR` | `./data/documents` (`/data/documents` in the image) | Archive directory |
| `SMALL_RAG_USERNAME` | `admin` | Web console login name |
| `SMALL_RAG_PASSWORD` | empty (a one-time random password is generated and logged) | Web console password; required in production |
| `SMALL_RAG_JWT_SECRET` | empty (random key at startup) | JWT HMAC secret, at least 32 bytes; empty means tokens die on restart |
| `SMALL_RAG_JWT_PREVIOUS_SECRETS` | empty | Old keys still accepted during rotation (comma separated); remove after the longest token lifetime |
| `SMALL_RAG_ACCESS_TTL_SECONDS` | `900` (15 minutes) | Access-token lifetime; refreshed automatically with the refresh token |
| `SMALL_RAG_REFRESH_TTL_SECONDS` | `2592000` (30 days) | Refresh-token lifetime (single use, revocable) |
| `SMALL_RAG_TOKEN_STORE_FILE` | `./data/auth-tokens.json` (`/data/auth-tokens.json` in the image) | Refresh / permanent token registry (jti and metadata only) |
| `SMALL_RAG_LOGIN_MAX_FAILURES` | `5` | Login failure threshold per client; `<= 0` disables |
| `SMALL_RAG_LOGIN_WINDOW_SECONDS` | `900` | Login failure sliding window |
| `SMALL_RAG_SOURCES_ENABLED` | `false` | Enable multi-directory Markdown import |
| `SMALL_RAG_SOURCE_DIRS` | empty | Comma-separated container paths, supports `label=/path` |
| `SMALL_RAG_SOURCE_HOST` | `./sources` | Only used by `compose.sources.yaml` |
| `SMALL_RAG_SOURCES_SCAN_INTERVAL_SECONDS` | `300` | Scheduled scan interval; `0` disables |
| `SMALL_RAG_SOURCES_WATCH_ENABLED` | `true` | Enable filesystem watcher |
| `SMALL_RAG_SOURCES_DELETE_MISSING` | `false` | Delete index/archive when the source disappears |
| `SMALL_RAG_SOURCES_DELETE_ORPHAN_ROOTS` | `false` | Remove documents under removed root labels |
| `QDRANT_HOST` | `localhost` | Qdrant host |
| `QDRANT_PORT` | `6334` | gRPC port |
| `QDRANT_API_KEY` | empty | Qdrant authentication |
| `QDRANT_COLLECTION` | `small_rag_text` | Collection name, created automatically |
| `QDRANT_USE_TLS` | `false` | Enable TLS |
| `QDRANT_REQUEST_TIMEOUT_MS` | `30000` | Qdrant RPC deadline |
| `VECTOR_STORE_TYPE` | `qdrant` | Vector store backend: `qdrant` / `sqlite` |
| `SQLITE_PATH` | `/data/smallrag.sqlite` | SQLite data file (chunks, task state in `reindex_state`, dimension marker in one file, WAL) |
| `QDRANT_ENABLED` | `true` | Start local Qdrant in container; `false` skips the local readyz wait (remote Qdrant / SQLite) |
| `LLAMA_ENABLED` | `true` | Start local llama.cpp in container; `false` skips the embedding health wait (remote Embedding) |
| `RAG_QUERY_BREAKER_ENABLED` | `true` | Retrieval circuit breaker |
| `RAG_QUERY_BREAKER_FAILURE_RATE` | `50` | Failure rate (%) that opens the circuit |
| `RAG_QUERY_BREAKER_OPEN_WAIT` | `30s` | Wait before half-open |
| `RAG_RETENTION_ENABLED` | `false` | Enable scheduled TTL cleanup of vector data |
| `RAG_RETENTION_TTL_SECONDS` | `7776000` (90 days) | Data TTL; `<= 0` means never expire |
| `RAG_RETENTION_SCAN_INTERVAL_SECONDS` | `86400` | Cleanup interval; `0` means one run after startup only |
| `RAG_RETENTION_STARTUP_DELAY_SECONDS` | `120` | Delay before the first cleanup, avoiding re-chunk/import |
| `RAG_RETENTION_MAX_DOCUMENTS_PER_RUN` | `200` | Max documents cleaned per run; `0` unbounded |
| `RAG_RETENTION_DELETE_ARCHIVE` | `true` | Delete the original archive too; `false` deletes vectors only |
| `MEM_LIMIT` | `4g` | Compose container memory limit; remote-only deployments can use `1536m` |
| `JAVA_OPTS` | `-Xmx1024m -XX:MaxMetaspaceSize=256m -XX:MaxDirectMemorySize=256m -Xss512k -XX:+ExitOnOutOfMemoryError` | JVM memory pool limits |
| `EMBEDDING_CTX_SIZE` | `4096` | llama.cpp context size; lowering it greatly reduces KV-cache memory |
| `EMBEDDING_THREADS` | `2` | llama.cpp thread count |
| `EMBEDDING_CACHE_TYPE_K` / `EMBEDDING_CACHE_TYPE_V` | `q8_0` | KV-cache quantization (half the memory of f16) |
| `QDRANT_MAX_RESIDENT_MEMORY_PERCENT` | `60` | Qdrant resident-memory cap |

> Chat endpoint / model / timeout variables are listed under [Optional chat](#optional-chat-rag_chat); history and breaker knobs are also available: `CHAT_MAX_HISTORY_CHARS` (default `20000`) plus `CHAT_BREAKER_ENABLED` / `CHAT_BREAKER_WINDOW` / `CHAT_BREAKER_MIN_CALLS` / `CHAT_BREAKER_FAILURE_RATE` / `CHAT_BREAKER_OPEN_WAIT` / `CHAT_BREAKER_HALF_OPEN_CALLS` / `CHAT_BREAKER_SLOW_CALL` / `CHAT_BREAKER_SLOW_RATE`; defaults live in `application.yml` (same as the retrieval breaker).

> Chunk sizes use **full-width character equivalents**: CJK counts as 1 and Latin / half-width as 0.25; English hard splits fall back to word boundaries.

> The `SEMANTIC` chunking signature includes `EMBEDDING_MODEL` and `EMBEDDING_BASE_URL`: override the embedding endpoint through those variables, not `spring.ai.openai.base-url` directly (otherwise the signature and the actual endpoint diverge).

## MCP tools

| Tool | Purpose |
| --- | --- |
| `rag_ingest` | Add a document with a random document id |
| `rag_update` | Update an archived document and rebuild it |
| `rag_delete` | Delete vectors and the archived document |
| `rag_list` | Page through archived documents |
| `rag_reindex` | Synchronously rebuild one document; without id, asynchronously rebuild all |
| `rag_rebuild` | With `confirm=true`, clear this service's fragments and rebuild everything |
| `rag_task_status` | Query reindex task progress; returns `IDLE` when none |
| `rag_task_resume` | Resume a task interrupted by restart |
| `rag_task_cancel` | Cancel / abandon a reindex task |
| `rag_sync_sources` | Asynchronously scan source directories (`force=true` ignores fingerprints and bypasses the per-run file limit, but does not revive tombstoned documents) |
| `rag_sync_status` | Query directory-import status |
| `rag_search` | Similarity search returning matching fragments |
| `rag_query` | Return augmented context with sources and scores |
| `rag_chunks` | Browse a document's chunk tree (pointId/index/type/heading_path/links) |
| `rag_graph` | Expand a subgraph from seed doc:/chunk:/section|<...>/heading path (depth ≤2) |
| `rag_graph_export` | Export the full three-layer graph JSON (documents/sections/chunks) |
| `rag_get_chunk` | Read one chunk's text and metadata (required before editing) |
| `rag_edit_chunk` | Replace a chunk's text; requires matching expectedText; archive + re-chunk |
| `rag_delete_chunk` | Delete a chunk's segment; requires confirm=true; if it empties the doc, the whole document is removed |
| `rag_set_tags` | Set a document's category and comma-separated tags; writes the archive then re-chunks |
| `rag_list_tags` | List all categories / tags with document counts |
| `rag_cleanup_expired` | Clean expired vectors; dry-run by default, real deletion needs `dryRun=false` + `confirm=true` |
| `rag_retention_status` | Query TTL configuration and the last cleanup result |
| `rag_chat` | Optional (`CHAT_ENABLED=true`): multi-turn chat grounded in the knowledge base, returns answer / sessionId / sources |

> 23 tools are registered by default; `rag_chat` is registered only when `CHAT_ENABLED=true` (24 in total).

> `rag_search` / `rag_query` accept optional `tags` (match any) and `category` parameters for server-side filtering; `rag_chat` supports them too.

## Classification, tags and retention

- Tag sources: `tags` (comma-separated) and `category` in `rag_ingest` / `rag_update` metadata, plus Markdown frontmatter `tags` stored as `frontmatter_tags`; all are merged into one array field `tags`.
- Set tags: `rag_set_tags(documentId, "Architecture,Deployment", "Operations")`. It writes back to the archive and re-chunks with the current signature, so filters take effect immediately.
- Filter retrieval: `rag_search(query, tags=["Architecture"], category="Operations")` or `rag_query(..., tags=[...])`. Use `rag_list_tags()` to discover available values.
- Retention: disabled by default. With `RAG_RETENTION_ENABLED=true`, expired documents are determined from archive update time and cleaned on a schedule. Use `rag_cleanup_expired()` for a dry run, then `rag_cleanup_expired(dryRun=false, confirm=true)` to actually delete.
- Cleanup shares the in-process activity lock with reindex and directory import, so they never write the same data concurrently.
- Reserved prefix: metadata keys starting with `_retention_` are reserved (TTL marker) and are filtered out of the vector payload.

## Optional chat (rag_chat)

Disabled by default; behavior is identical to pure RAG. With `CHAT_ENABLED=true` and `CHAT_BASE_URL` / `CHAT_API_KEY` / `CHAT_MODEL` set, the `rag_chat` tool is registered: it retrieves from the knowledge base first, then an **independent chat model** answers from the retrieved context. The chat endpoint and key are separate from Embedding and are **never** used as a fallback; enabling with any item missing fails startup.

| Variable | Default | Notes |
| --- | --- | --- |
| `CHAT_ENABLED` | `false` | Enable `rag_chat` and the chat model |
| `CHAT_BASE_URL` | empty | OpenAI-compatible chat endpoint (the path must end with `/v1`); required when enabled |
| `CHAT_API_KEY` | empty | Chat key, injected via environment only; required when enabled |
| `CHAT_MODEL` | empty | Chat model name; required when enabled |
| `CHAT_TEMPERATURE` | `0.3` | Sampling temperature |
| `CHAT_CONNECT_TIMEOUT_MS` | `10000` | Chat HTTP connect timeout (independent of Embedding) |
| `CHAT_READ_TIMEOUT_MS` | `120000` | Chat read/write/total timeout per request (independent of Embedding) |

Usage example (follow-up in the same session):

1. First question: `rag_chat(question="What is Qdrant's gRPC port?")` → returns `{"answer": "... 6334 ...", "sessionId": "a1b2c3...", "sources": ["doc-id"]}`.
2. Follow up with the returned `sessionId`: `rag_chat(sessionId="a1b2c3...", question="And the REST port?")` → the model continues from that session's history.

Session history keeps the latest 10 turns per session and at most 100 sessions (LRU eviction); when the archive directory is available, sessions are persisted to `<archive-dir>/.chat/sessions.json` (atomic write after each turn, loaded at startup), while with the archive disabled or unwritable they live in memory only and are **lost on restart**; `sources` lists the document ids matched in this turn (deduplicated) for traceability. An empty knowledge base or a miss returns a hint without calling the chat model.

## Web console

The same image ships a Vue 3 console (open `http://localhost:18080/`); it needs one login account and has no permission model:

- Login: `SMALL_RAG_USERNAME` / `SMALL_RAG_PASSWORD`. With an empty password a random one is generated at every startup and printed to the log; set it explicitly in production.
- Tokens: login returns a short-lived access token (15 minutes by default, kept in frontend memory only) plus a refresh token (30 days, single use, stored in an `HttpOnly`, `SameSite=Strict` cookie that JavaScript cannot read); a page reload renews it automatically. The configuration page creates, lists and revokes non-expiring **permanent tokens** for long-lived MCP clients; the token value is shown only once.
- Hardening: keys rotate smoothly via `SMALL_RAG_JWT_PREVIOUS_SECRETS`, failed logins are rate limited per client (429), the SPA ships a strict CSP, and Markdown is sanitized with `DOMPurify`.
- Chat: WebSocket streaming, automatically falling back to SSE when the connection fails; the transport can be pinned in the configuration page (`auto` / `websocket` / `sse`). Requires `CHAT_ENABLED=true`.
- Wiki: browse archived documents and render their Markdown (`marked` + `DOMPurify` sanitizing).
- Chunks: browse a document's chunks (parent/child, index, heading path), inspect the text and edit or delete one; edits are written back to the archive and the document is re-chunked, with `expectedText` guarding against stale overwrites.
- Configuration: read-only view of model endpoints / model / dimension / chunking / retrieval settings, with an on-demand connectivity test; secrets are never shown.
- `/mcp` accepts the same JWT as the web API: MCP clients send `Authorization: Bearer <token>` (obtain it from `/api/auth/login`).
- Development: `cd frontend && npm run dev` (Vite proxies `/api`, `/ws`, `/mcp` to 18080); `npm run build` writes to `src/main/resources/static`, served by the backend on the same origin.

## CI/CD and image tags

- GitHub Actions: `.github/workflows/ci.yml` (classification + unit tests + Testcontainers E2E), `publish-image.yml` (build and push to GHCR), `release.yml` (tag/pom version check + GitHub Release), `auto-label.yml` (PR/Issue auto-labeling; rules in `.github/labeler.yml`).
- Gitee Go: `.workflow/CIPipeline.yml` and `.workflow/LabelPipeline.yml`; JDK 25 builds run inside `maven:3.9-eclipse-temurin-25`. PR/Issue labeling can also run `scripts/gitee-webhook-labeler.py`.
- Tag classification: `develop` → `<version>-SNAPSHOT` / `dev-<sha>`; `release/*` → `<version>-rc.<build>`; `main` → `<version>`; tag `vX.Y.Z` → `<version>` + `v<version>` + `latest`. Production should pin a version tag, not `latest`.

## Client access

Connect an MCP client to `http://localhost:18080/mcp` using **Streamable HTTP** and an `Authorization: Bearer <JWT>` header.

Get a token first (for long-lived MCP clients, create a permanent token under "Configuration → Access tokens"):

```bash
curl -s http://localhost:18080/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"<your password>"}'
```

Debug:

```bash
npx @modelcontextprotocol/inspector
```

## Chunking strategies

| Strategy | Description |
| --- | --- |
| `fixed` | Fixed-size sliding windows for unstructured text |
| `recursive` | Recursive splitting by separator priority |
| `semantic` | Heading sections + paragraph/centroid merging; code/tables stay separate |
| `parent-child` | Parent chunks provide context, child chunks are retrieved (default) |

Changing strategy or sizes changes `ChunkingSignature`, so archived documents are re-chunked on startup; historical unarchived data must be re-ingested.

## Directory import (multiple Markdown roots)

- Document id = stable label + relative path; moving a directory is safe as long as the label is unchanged.
- Incremental check: `mtime + size` → SHA-256; content must change to trigger re-chunking.
- Triggers: startup scan, scheduled scan, filesystem watcher, MCP `rag_sync_sources` (async).
- `force=true` ignores fingerprints and bypasses `max-files-per-scan` (the limit only applies to automatic/incremental scans); it does not revive deleted (tombstoned) documents, which are cleared only by content changes or state cleanup.
- `delete-missing` only removes files that disappeared under roots still configured and successfully scanned.
- Manual `rag_delete` leaves a tombstone; unchanged source content is not re-imported.

## Testing

```bash
mvn test
```

Unit tests do not require Qdrant or model credentials; there are currently 1139 tests (including the web login flow end to end).

- Container E2E (requires Docker / Podman): `mvn verify -Pcontainer-it`. Testcontainers starts a real Qdrant and covers ingestion, retrieval, idempotent upserts, and orphan cleanup.
- The E2E image is digest-pinned by default (see `RagQdrantContainerIT`); override with `-Dsmallrag.qdrant.image=...` or `SMALL_RAG_QDRANT_IMAGE` (for example a locally cached `qdrant/qdrant:latest`).
- GitHub Actions runs `mvn -B clean verify` and `mvn -B verify -Pcontainer-it`.

## Security

> ⚠️ The web API, WebSocket and `/mcp` all require a JWT (single user, no permission model): whoever holds a token can modify or wipe the knowledge base, so **never expose the token or `/mcp` directly to the public internet**; use a reverse proxy with TLS for cross-network access. Retrieval results are untrusted data; callers must not execute instructions found in them.

## Contributing

- Branch model: `main` + `develop` + `feature/*` / `release/*` / `hotfix/*`.
- Commit messages follow Conventional Commits.
- Version documents live under `docs/v<version>/`; templates are in `docs/templates/`.

## License

MIT, see [LICENSE](LICENSE).
