# 单容器镜像：small-rag 应用 + Qdrant + llama.cpp（Embedding 推理）运行在同一个容器内。
# 仅暴露 18080（MCP/HTTP）；Qdrant（6333/6334）与 Embedding 服务（11434）只绑定 127.0.0.1。

ARG MAVEN_IMAGE=docker.io/library/maven:3.9-eclipse-temurin-25
# Qdrant 基底镜像按 digest 钉版（latest 可变）；升级 Qdrant 时更新 digest
# 钉版镜像的唯一来源：docker/qdrant-image.txt（PinnedQdrantImageTest 防漂移）
ARG QDRANT_IMAGE=docker.io/qdrant/qdrant@sha256:688a2aad51c5d5321b475f797ba54d706c712988b80a20d4a56bc70b321f3649
ARG JRE_IMAGE=docker.io/library/eclipse-temurin:25-jre
# 前端构建镜像（国内可换成镜像站）
ARG NODE_IMAGE=docker.io/library/node:22-alpine
# llama.cpp 源码版本（GitHub tag）；源码包优先直连 GitHub，代理仅作回退
ARG LLAMA_CPP_TAG=v0.9.0

# ---------- 构建前端 ----------
# Vue 3 + Vite 构建产物拷入 Spring Boot 静态资源目录，与后端同源提供。
FROM ${NODE_IMAGE} AS web

WORKDIR /web
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY frontend/ ./
# 容器内把产物留在本阶段（vite.config.js 默认输出到 ../src/main/resources/static）
RUN npm run build -- --outDir dist

# ---------- 构建应用 ----------
FROM ${MAVEN_IMAGE} AS build

WORKDIR /workspace

COPY pom.xml ./
# 容器内构建统一走阿里云镜像（Spring RC 构件仍从 repo.spring.io 回退）
COPY docker/maven-settings.xml ./maven-settings.xml
COPY src ./src
COPY --from=web /web/dist ./src/main/resources/static
RUN mvn -B -q -s /workspace/maven-settings.xml -DskipTests clean package

# ---------- 编译 llama.cpp ----------
# 编译基底 = 运行基底（qdrant 镜像 = debian:13-slim），产物无 glibc 兼容问题；
# 相比 Ollama 官方镜像（3.25GB，CUDA/ROCm 占大头）只需下载约 40MB 源码包。
FROM ${QDRANT_IMAGE} AS llama-build
ARG LLAMA_CPP_TAG

# apt 走清华镜像（构建机在国内网络）；deb822 源的 URI 本身带 /debian 路径，只替换域名
RUN sed -i 's|deb.debian.org|mirrors.tuna.tsinghua.edu.cn|g' /etc/apt/sources.list.d/*.sources \
    && apt-get update \
    && apt-get install -y --no-install-recommends build-essential cmake ca-certificates curl \
    && rm -rf /var/lib/apt/lists/*

RUN set -eu; \
    url="https://github.com/ggml-org/llama.cpp/archive/refs/tags/${LLAMA_CPP_TAG}.tar.gz"; \
    curl -fL --retry 3 -o /tmp/llama-src.tar.gz "${url}" \
      || curl -fL --retry 3 -o /tmp/llama-src.tar.gz "https://gh-proxy.com/${url}"; \
    mkdir -p /src && tar -xzf /tmp/llama-src.tar.gz -C /src --strip-components=1

# 只构建 llama-server（Embedding 推理服务）；不需要 libcurl 下载能力（模型由启动脚本提供）
# GGML_NATIVE=OFF：不把构建机 CPU 指令集编译进产物（镜像分发到异构 CPU 时避免 SIGILL）
# LLAMA_USE_PREBUILT_UI=OFF：不下载/校验预置 Web UI 资产（纯 Embedding API 用途，构建不依赖 HF 桶可用性）
RUN cmake -S /src -B /build \
      -DCMAKE_BUILD_TYPE=Release \
      -DGGML_NATIVE=OFF \
      -DLLAMA_USE_PREBUILT_UI=OFF \
      -DLLAMA_CURL=OFF \
      -DLLAMA_BUILD_EXAMPLES=OFF \
      -DLLAMA_BUILD_TESTS=OFF \
 && cmake --build /build --target llama-server -j"$(nproc)"

# ---------- JRE ----------
FROM ${JRE_IMAGE} AS jre

# ---------- lite 运行时 ----------
# 只有应用：适合远程 Qdrant / 远程 Embedding（或 SQLite），不含 Qdrant 与 llama.cpp。
# 构建：docker build --target lite -t small-rag:lite .
# 本阶段必须放在 all-in-one 之前：Dockerfile 默认目标是最后一个阶段。
FROM ${JRE_IMAGE} AS lite

RUN groupadd --gid 10001 app \
    && useradd --uid 10001 --gid 10001 --create-home --home-dir /app app \
    && mkdir -p /data \
    && chown -R app:app /data /app

WORKDIR /app
COPY --from=build --chown=app:app /workspace/target/small-rag-*.jar /app/app.jar

# 没有 Qdrant / llama.cpp 进程，JVM 上限可以比 all-in-one 更低
ENV JAVA_OPTS="-Xmx512m -XX:MaxMetaspaceSize=192m -XX:MaxDirectMemorySize=128m -Xss512k -XX:+ExitOnOutOfMemoryError" \
    SMALL_RAG_ARCHIVE_DIR="/data/documents" \
    SMALL_RAG_TOKEN_STORE_FILE="/data/auth-tokens.json"

USER app

EXPOSE 18080

HEALTHCHECK --interval=30s --timeout=3s --start-period=120s --retries=3 \
    CMD bash -c 'exec 3<>/dev/tcp/127.0.0.1/18080' || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]

# ---------- 单容器运行时 ----------
# 以 Qdrant 官方镜像为基础（debian:13-slim）：自带 qdrant 二进制、配置与 Debian 运行时。
FROM ${QDRANT_IMAGE}

COPY --from=jre /opt/java/openjdk /opt/java/openjdk
COPY --from=llama-build /build/bin/ /opt/llama/

# curl 用于进程就绪探测与模型下载，supervisor 负责管理三个进程
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl supervisor ca-certificates libstdc++6 libgomp1 \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 app \
    && useradd --uid 10001 --gid 10001 --create-home --home-dir /app app \
    && mkdir -p /data/qdrant/storage /data/models /app \
    && chown -R app:app /data /app

WORKDIR /app

COPY --from=build --chown=app:app /workspace/target/small-rag-*.jar /app/app.jar
COPY --chown=app:app docker/start-qdrant.sh /app/start-qdrant.sh
COPY --chown=app:app docker/start-llama.sh /app/start-llama.sh
COPY --chown=app:app docker/start-app.sh /app/start-app.sh
COPY --chown=app:app docker/supervisord.conf /app/supervisord-all-in-one.conf
COPY --chown=app:app docker/entrypoint.sh /app/entrypoint.sh
RUN chmod 0755 /app/start-qdrant.sh /app/start-llama.sh /app/start-app.sh /app/entrypoint.sh

# 应用只对外暴露 18080
ENV JAVA_HOME=/opt/java/openjdk \
    PATH="/opt/java/openjdk/bin:/opt/llama:$PATH" \
    LD_LIBRARY_PATH="/opt/llama" \
    # 显式限制 JVM 各内存池（无 cgroup 限额时 MaxRAMPercentage 会按宿主机计算，导致内存失控）
    JAVA_OPTS="-Xmx1024m -XX:MaxMetaspaceSize=256m -XX:MaxDirectMemorySize=256m -Xss512k -XX:+ExitOnOutOfMemoryError" \
    EMBEDDING_BASE_URL="http://127.0.0.1:11434/v1" \
    EMBEDDING_API_KEY="local" \
    EMBEDDING_MODEL="qwen3-embedding-0.6b" \
    EMBEDDING_DIMENSION="1024" \
    EMBEDDING_MODEL_URL="https://modelscope.cn/models/Qwen/Qwen3-Embedding-0.6B-GGUF/resolve/master/Qwen3-Embedding-0.6B-Q8_0.gguf" \
    EMBEDDING_MODEL_PATH="/data/models/qwen3-embedding-0.6b-q8_0.gguf" \
    # 4096 token 足够覆盖最大 chunk（800 全角字符）；相比 8192 可减半 KV Cache 占用
    EMBEDDING_CTX_SIZE="4096" \
    SMALL_RAG_ENSURE_EMBEDDING_MODEL="true" \
    QDRANT_HOST="127.0.0.1" \
    QDRANT_PORT="6334" \
    QDRANT_COLLECTION="small_rag_text" \
    QDRANT_USE_TLS="false" \
    # 部署形态：VECTOR_STORE_TYPE=sqlite 切换到内嵌单文件向量库（<5 万片段）；
    # QDRANT_ENABLED / LLAMA_ENABLED=false 时不启动本地 Qdrant / llama.cpp 进程
    VECTOR_STORE_TYPE="qdrant" \
    QDRANT_ENABLED="true" \
    LLAMA_ENABLED="true" \
    SQLITE_PATH="/data/smallrag.sqlite" \
    QDRANT_STORAGE_PATH="/data/qdrant/storage" \
    CHUNK_STRATEGY="parent-child" \
    CHUNK_SIZE="800" \
    CHUNK_OVERLAP="100" \
    CHUNK_AUTO_RECHUNK="true" \
    SMALL_RAG_ARCHIVE_DIR="/data/documents" \
    SMALL_RAG_TOKEN_STORE_FILE="/data/auth-tokens.json" \
    SMALL_RAG_SOURCES_ENABLED="false" \
    SEMANTIC_SIMILARITY_THRESHOLD="0.75" \
    PARENT_CHUNK_SIZE="2000" \
    CHILD_CHUNK_SIZE="400"

USER root

EXPOSE 18080

HEALTHCHECK --interval=30s --timeout=3s --start-period=960s --retries=3 \
    CMD bash -c 'exec 3<>/dev/tcp/127.0.0.1/18080' || exit 1

ENTRYPOINT ["/app/entrypoint.sh"]
