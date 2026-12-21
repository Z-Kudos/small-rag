<script setup>
import { onMounted, ref } from 'vue'
import { api } from '../api'
import { chatTransport, setChatTransport, TRANSPORTS } from '../chat'

const config = ref(null)
const checks = ref([])
const testing = ref(false)
const error = ref('')
const transport = ref(chatTransport())

const tokens = ref([])
const tokenName = ref('')
const createdToken = ref(null)
const tokenError = ref('')
const copied = ref(false)

function changeTransport(value) {
  transport.value = value
  setChatTransport(value)
}

async function load() {
  error.value = ''
  try {
    config.value = await api('/api/config')
  } catch (e) {
    error.value = e.message
  }
}

async function testConnections() {
  testing.value = true
  checks.value = []
  error.value = ''
  try {
    const report = await api('/api/config/test', { method: 'POST' })
    checks.value = report.checks
  } catch (e) {
    error.value = e.message
  } finally {
    testing.value = false
  }
}

async function loadTokens() {
  tokenError.value = ''
  try {
    tokens.value = await api('/api/auth/tokens')
  } catch (e) {
    tokenError.value = e.message
  }
}

async function createToken() {
  tokenError.value = ''
  createdToken.value = null
  copied.value = false
  try {
    createdToken.value = await api('/api/auth/tokens', {
      method: 'POST',
      body: { name: tokenName.value || undefined },
    })
    tokenName.value = ''
    await loadTokens()
  } catch (e) {
    tokenError.value = e.message
  }
}

async function revokeToken(token) {
  const label = token.kind === 'PERMANENT' ? `永久令牌“${token.name}”` : '这个登录会话'
  if (!window.confirm(`撤销${label}后立即失效，确定？`)) {
    return
  }
  tokenError.value = ''
  try {
    await api(`/api/auth/tokens/${token.id}`, { method: 'DELETE' })
    await loadTokens()
  } catch (e) {
    tokenError.value = e.message
  }
}

async function copyToken() {
  try {
    await navigator.clipboard.writeText(createdToken.value.token)
    copied.value = true
  } catch {
    copied.value = false
  }
}

function kindLabel(kind) {
  return kind === 'PERMANENT' ? '永久' : '登录会话'
}

function formatDate(value) {
  return value ? new Date(value).toLocaleString() : '—'
}

onMounted(() => {
  load()
  loadTokens()
})
</script>

<template>
  <div class="config-page">
    <h2>配置</h2>
    <p class="muted">
      模型端点等配置在启动时装配，运行期只读；修改环境变量后重启生效。
      密钥永远不会显示，只标注是否已配置。
    </p>

    <p v-if="error" class="error" role="alert">{{ error }}</p>

    <template v-if="config">
      <section class="card">
        <h3>模型连接</h3>
        <dl class="kv">
          <dt>Embedding 端点</dt>
          <dd>{{ config.embedding.baseUrl }}</dd>
          <dt>Embedding 模型</dt>
          <dd>{{ config.embedding.model }}</dd>
          <dt>向量维度</dt>
          <dd>{{ config.embedding.dimension }}</dd>
          <dt>Embedding 密钥</dt>
          <dd>{{ config.embedding.apiKeyConfigured ? '已配置' : '未配置' }}</dd>
          <dt>Chat</dt>
          <dd>{{ config.chat.enabled ? '已启用' : '未启用' }}</dd>
          <template v-if="config.chat.enabled">
            <dt>Chat 端点</dt>
            <dd>{{ config.chat.baseUrl }}</dd>
            <dt>Chat 模型</dt>
            <dd>{{ config.chat.model }}</dd>
            <dt>温度</dt>
            <dd>{{ config.chat.temperature }}</dd>
            <dt>Chat 密钥</dt>
            <dd>{{ config.chat.apiKeyConfigured ? '已配置' : '未配置' }}</dd>
          </template>
        </dl>
        <button class="primary" type="button" :disabled="testing" @click="testConnections">
          {{ testing ? '测试中…' : '测试连接' }}
        </button>
        <ul v-if="checks.length" class="checks">
          <li v-for="check in checks" :key="check.name">
            <span :class="['dot', check.ok ? 'ok' : 'bad']" />
            <strong>{{ check.name }}</strong>
            <span class="muted">{{ check.latencyMs }} ms</span>
            <span v-if="check.error" class="error">{{ check.error }}</span>
            <span v-else class="muted">连接正常</span>
          </li>
        </ul>
      </section>

      <section class="card">
        <h3>对话传输</h3>
        <p class="muted">浏览器端偏好（保存在本机）：WebSocket 优先，失败时可退化 SSE。</p>
        <label class="field">
          传输方式
          <select :value="transport" @change="changeTransport($event.target.value)">
            <option v-for="option in TRANSPORTS" :key="option.value" :value="option.value">
              {{ option.label }}
            </option>
          </select>
        </label>
      </section>

      <section class="card">
        <h3>访问令牌</h3>
        <p class="muted">
          访问令牌短效自动续期；永久令牌用于 MCP 等长期客户端，不过期，可随时撤销。
          令牌原文只在创建时显示一次，服务端只保存 id。
        </p>
        <div class="token-create">
          <input
            v-model="tokenName"
            placeholder="名称，例如 MCP 客户端"
            @keydown.enter.prevent="createToken"
          />
          <button class="primary" type="button" @click="createToken">创建永久令牌</button>
        </div>
        <p v-if="tokenError" class="error" role="alert">{{ tokenError }}</p>
        <div v-if="createdToken" class="token-created">
          <p><strong>新令牌（只显示一次）</strong>：{{ createdToken.name }}</p>
          <code class="token-value">{{ createdToken.token }}</code>
          <button class="ghost" type="button" @click="copyToken">
            {{ copied ? '已复制' : '复制' }}
          </button>
        </div>
        <ul class="token-list">
          <li v-for="token in tokens" :key="token.id">
            <span class="chip">{{ kindLabel(token.kind) }}</span>
            <span class="token-name">{{ token.name }}</span>
            <span class="muted small">
              创建 {{ formatDate(token.createdAt) }} · 最近使用 {{ formatDate(token.lastUsedAt) }} ·
              {{ token.expiresAt ? `过期 ${formatDate(token.expiresAt)}` : '不过期' }}
            </span>
            <button class="ghost" type="button" @click="revokeToken(token)">撤销</button>
          </li>
        </ul>
        <p v-if="!tokens.length" class="muted small">暂无令牌记录。</p>
      </section>

      <section class="card">
        <h3>检索与切分</h3>
        <dl class="kv">
          <dt>向量库</dt>
          <dd>{{ config.vectorStoreType }}</dd>
          <dt>切分策略</dt>
          <dd>{{ config.chunking.strategy }}</dd>
          <dt>块大小 / 重叠</dt>
          <dd>{{ config.chunking.chunkSize }} / {{ config.chunking.chunkOverlap }}</dd>
          <dt>默认 / 最大 topK</dt>
          <dd>{{ config.retrieval.defaultTopK }} / {{ config.retrieval.maxTopK }}</dd>
          <dt>相似度阈值</dt>
          <dd>{{ config.retrieval.minScore }}</dd>
          <dt>MMR λ</dt>
          <dd>{{ config.retrieval.mmrLambda }}</dd>
        </dl>
      </section>

      <section class="card">
        <h3>访问与版本</h3>
        <dl class="kv">
          <dt>登录用户</dt>
          <dd>{{ config.security.username }}</dd>
          <dt>访问令牌有效期</dt>
          <dd>{{ config.security.accessTtlSeconds }} 秒</dd>
          <dt>刷新令牌有效期</dt>
          <dd>{{ config.security.refreshTtlSeconds }} 秒</dd>
          <dt>MCP 端点</dt>
          <dd>需要同一枚 JWT</dd>
          <dt>版本</dt>
          <dd>{{ config.version }}</dd>
        </dl>
      </section>
    </template>
  </div>
</template>
