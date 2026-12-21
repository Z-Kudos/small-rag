<script setup>
import { computed, onMounted, ref, watch } from 'vue'
import { api } from '../api'

const documents = ref([])
const docQuery = ref('')
const selectedDoc = ref('')
const chunks = ref([])
const selectedId = ref('')
const detail = ref(null)
const draft = ref('')
const loading = ref(false)
const busy = ref(false)
const error = ref('')
const notice = ref('')

const isParent = computed(() => detail.value?.chunkType === 'parent')
const dirty = computed(() => detail.value !== null && draft.value !== detail.value.text)
const filteredDocuments = computed(() => {
  const needle = docQuery.value.trim().toLowerCase()
  if (!needle) {
    return documents.value
  }
  return documents.value.filter(
    (doc) =>
      (doc.title || '').toLowerCase().includes(needle) ||
      doc.documentId.toLowerCase().includes(needle) ||
      (doc.tags || []).some((tag) => tag.toLowerCase().includes(needle)),
  )
})

async function loadDocuments() {
  try {
    const data = await api('/api/wiki/pages?limit=100')
    documents.value = data.entries
    if (!selectedDoc.value && data.entries[0]) {
      await selectDocument(data.entries[0].documentId)
    }
  } catch (e) {
    error.value = e.message
  }
}

async function selectDocument(documentId) {
  selectedDoc.value = documentId
  selectedId.value = ''
  detail.value = null
  draft.value = ''
  await loadChunks()
}

async function loadChunks() {
  if (!selectedDoc.value) {
    chunks.value = []
    return
  }
  loading.value = true
  error.value = ''
  try {
    chunks.value = await api(`/api/chunks?documentId=${encodeURIComponent(selectedDoc.value)}`)
    if (!chunks.value.some((chunk) => chunk.pointId === selectedId.value)) {
      selectedId.value = ''
      detail.value = null
    }
  } catch (e) {
    error.value = e.message
  } finally {
    loading.value = false
  }
}

async function selectChunk(pointId) {
  selectedId.value = pointId
  notice.value = ''
  error.value = ''
  try {
    detail.value = await api(`/api/chunks/point/${encodeURIComponent(pointId)}`)
    draft.value = detail.value.text || ''
  } catch (e) {
    error.value = e.message
  }
}

async function save() {
  if (!detail.value || busy.value) {
    return
  }
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    const pointId = detail.value.pointId
    const receipt = await api(`/api/chunks/point/${encodeURIComponent(pointId)}`, {
      method: 'PUT',
      body: { newText: draft.value, expectedText: detail.value.text },
    })
    await loadChunks()
    await selectChunk(pointId)
    // selectChunk 会清空旧提示，成功提示在刷新之后设置
    notice.value = `已保存并重切：${receipt.chunkCount} 个片段，${receipt.parentCount} 个父块`
  } catch (e) {
    error.value = e.message
  } finally {
    busy.value = false
  }
}

async function remove() {
  if (!detail.value || busy.value) {
    return
  }
  if (!window.confirm('删除该切片对应的文本段并整篇重切，确定？')) {
    return
  }
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    const query = new URLSearchParams({ confirm: 'true', expectedText: detail.value.text })
    const receipt = await api(
      `/api/chunks/point/${encodeURIComponent(detail.value.pointId)}?${query}`,
      { method: 'DELETE' },
    )
    notice.value = receipt.note
    await loadChunks()
    detail.value = null
    draft.value = ''
  } catch (e) {
    error.value = e.message
  } finally {
    busy.value = false
  }
}

watch(selectedDoc, () => {
  notice.value = ''
})

onMounted(loadDocuments)
</script>

<template>
  <div class="chunks-page">
    <aside class="chunks-docs">
      <h2>切片</h2>
      <input v-model="docQuery" type="search" placeholder="过滤文档" />
      <ul class="wiki-list">
        <li v-for="doc in filteredDocuments" :key="doc.documentId">
          <button
            type="button"
            :class="['wiki-item', { active: doc.documentId === selectedDoc }]"
            @click="selectDocument(doc.documentId)"
          >
            <span class="wiki-title">{{ doc.title || doc.documentId }}</span>
            <span class="muted small">{{ doc.textLength }} 字</span>
          </button>
        </li>
      </ul>
    </aside>

    <section class="chunks-list">
      <p v-if="loading" class="muted">加载切片…</p>
      <p v-else-if="!chunks.length" class="muted">该文档没有可列出的切片。</p>
      <ul v-else>
        <li v-for="chunk in chunks" :key="chunk.pointId">
          <button
            type="button"
            :class="['chunk-item', { active: chunk.pointId === selectedId }]"
            @click="selectChunk(chunk.pointId)"
          >
            <span class="chunk-head">
              <span class="chip">{{ chunk.chunkType || 'chunk' }}</span>
              <span class="muted small">
                #{{ chunk.chunkIndex ?? chunk.parentIndex ?? '?' }} · {{ chunk.textLength }} 字
              </span>
            </span>
            <span v-if="chunk.headingPath" class="muted small">{{ chunk.headingPath }}</span>
            <span class="chunk-preview">{{ chunk.preview }}</span>
          </button>
        </li>
      </ul>
    </section>

    <section class="chunks-detail card">
      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <p v-if="notice" class="notice">{{ notice }}</p>
      <template v-if="detail">
        <header class="wiki-head">
          <h3>{{ detail.headingPath || detail.pointId }}</h3>
          <p class="muted small">
            {{ detail.chunkType }} · {{ detail.pointId }}
            <template v-if="detail.parentId"> · parent {{ detail.parentId }}</template>
          </p>
        </header>
        <p v-if="isParent" class="muted">
          父块用于提供上下文，不可直接编辑；请编辑其子块，或用文档更新接口整篇替换。
        </p>
        <textarea v-model="draft" rows="14" :disabled="isParent || busy" />
        <div class="row-actions">
          <button
            class="primary"
            type="button"
            :disabled="isParent || busy || !dirty"
            @click="save"
          >
            {{ busy ? '处理中…' : '保存并重切' }}
          </button>
          <button class="ghost" type="button" :disabled="busy" @click="remove">删除切片</button>
          <span v-if="dirty" class="muted small">有未保存修改</span>
        </div>
      </template>
      <p v-else class="muted">从中间列表选择一个切片查看与编辑。</p>
    </section>
  </div>
</template>
