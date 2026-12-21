<script setup>
import { onMounted, ref, watch } from 'vue'
import { api } from '../api'
import MarkdownView from '../components/MarkdownView.vue'

const entries = ref([])
const total = ref(0)
const query = ref('')
const selectedId = ref('')
const page = ref(null)
const loading = ref(false)
const error = ref('')

let timer

async function load() {
  loading.value = true
  error.value = ''
  try {
    const data = await api(`/api/wiki/pages?q=${encodeURIComponent(query.value)}&limit=100`)
    entries.value = data.entries
    total.value = data.total
    if (!entries.value.some((entry) => entry.documentId === selectedId.value)) {
      page.value = null
      selectedId.value = ''
      if (entries.value[0]) {
        await select(entries.value[0].documentId)
      }
    }
  } catch (e) {
    error.value = e.message
  } finally {
    loading.value = false
  }
}

async function select(documentId) {
  selectedId.value = documentId
  error.value = ''
  try {
    const data = await api(`/api/wiki/pages/${encodeURIComponent(documentId)}`)
    // 快速切换页面时丢弃过期响应
    if (selectedId.value === documentId) {
      page.value = data
    }
  } catch (e) {
    error.value = e.message
  }
}

watch(query, () => {
  clearTimeout(timer)
  timer = setTimeout(load, 250)
})

onMounted(load)
</script>

<template>
  <div class="wiki-page">
    <aside class="wiki-sidebar">
      <h2>Wiki</h2>
      <input v-model="query" type="search" placeholder="按标题 / 标签 / 分类过滤" />
      <p class="muted small">{{ total }} 个页面</p>
      <p v-if="loading" class="muted small">加载中…</p>
      <ul class="wiki-list">
        <li v-for="entry in entries" :key="entry.documentId">
          <button
            type="button"
            :class="['wiki-item', { active: entry.documentId === selectedId }]"
            @click="select(entry.documentId)"
          >
            <span class="wiki-title">{{ entry.title || entry.documentId }}</span>
            <span class="muted small">
              {{ entry.category || '未分类' }}
              <template v-if="entry.tags.length"> · {{ entry.tags.join(', ') }}</template>
            </span>
          </button>
        </li>
      </ul>
      <p v-if="!loading && !entries.length" class="muted small">
        没有页面。先通过 MCP 入库文档或配置目录导入。
      </p>
    </aside>

    <section class="wiki-content">
      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <template v-if="page">
        <header class="wiki-head">
          <h2>{{ page.title || page.documentId }}</h2>
          <p class="muted small">
            {{ page.documentId }} · 更新于 {{ page.updatedAt }}
            <template v-if="page.category"> · {{ page.category }}</template>
          </p>
          <div v-if="page.tags.length" class="sources">
            <span v-for="tag in page.tags" :key="tag" class="chip">{{ tag }}</span>
          </div>
        </header>
        <MarkdownView :source="page.content" />
      </template>
      <div v-else-if="!error" class="empty">
        <p class="muted">从左侧选择一个页面。</p>
      </div>
    </section>
  </div>
</template>
