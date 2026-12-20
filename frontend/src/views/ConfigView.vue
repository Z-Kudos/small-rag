<script setup>
import { onMounted, ref } from 'vue'
import { api } from '../api'
import { chatTransport, setChatTransport, TRANSPORTS } from '../chat'

const config = ref(null)
const checks = ref([])
const testing = ref(false)
const error = ref('')
const transport = ref(chatTransport())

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

onMounted(load)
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
          <dt>Embedding 端点</dt><dd>{{ config.embedding.baseUrl }}</dd>
          <dt>Embedding 模型</dt><dd>{{ config.embedding.model }}</dd>
          <dt>向量维度</dt><dd>{{ config.embedding.dimension }}</dd>
          <dt>Embedding 密钥</dt>
          <dd>{{ config.embedding.apiKeyConfigured ? '已配置' : '未配置' }}</dd>
          <dt>Chat</dt><dd>{{ config.chat.enabled ? '已启用' : '未启用' }}</dd>
          <template v-if="config.chat.enabled">
            <dt>Chat 端点</dt><dd>{{ config.chat.baseUrl }}</dd>
            <dt>Chat 模型</dt><dd>{{ config.chat.model }}</dd>
            <dt>温度</dt><dd>{{ config.chat.temperature }}</dd>
            <dt>Chat 密钥</dt><dd>{{ config.chat.apiKeyConfigured ? '已配置' : '未配置' }}</dd>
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
        <h3>检索与切分</h3>
        <dl class="kv">
          <dt>向量库</dt><dd>{{ config.vectorStoreType }}</dd>
          <dt>切分策略</dt><dd>{{ config.chunking.strategy }}</dd>
          <dt>块大小 / 重叠</dt><dd>{{ config.chunking.chunkSize }} / {{ config.chunking.chunkOverlap }}</dd>
          <dt>默认 / 最大 topK</dt><dd>{{ config.retrieval.defaultTopK }} / {{ config.retrieval.maxTopK }}</dd>
          <dt>相似度阈值</dt><dd>{{ config.retrieval.minScore }}</dd>
          <dt>MMR λ</dt><dd>{{ config.retrieval.mmrLambda }}</dd>
        </dl>
      </section>

      <section class="card">
        <h3>访问与版本</h3>
        <dl class="kv">
          <dt>登录用户</dt><dd>{{ config.security.username }}</dd>
          <dt>登录方式</dt>
          <dd>JWT Bearer（有效期 {{ config.security.jwtTtlSeconds }} 秒）</dd>
          <dt>MCP 端点</dt>
          <dd>需要同一枚 JWT</dd>
          <dt>版本</dt><dd>{{ config.version }}</dd>
        </dl>
      </section>
    </template>
  </div>
</template>
