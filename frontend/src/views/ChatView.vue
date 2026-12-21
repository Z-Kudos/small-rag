<script setup>
import { nextTick, ref } from 'vue'
import { streamChat } from '../chat'
import MarkdownView from '../components/MarkdownView.vue'

const messages = ref([])
const input = ref('')
const busy = ref(false)
const error = ref('')
const sessionId = ref(localStorage.getItem('small-rag.chat-session') || '')
const list = ref(null)

let active = null
let cancelled = false

function scrollToBottom() {
  nextTick(() => {
    if (list.value) {
      list.value.scrollTop = list.value.scrollHeight
    }
  })
}

async function send() {
  const text = input.value.trim()
  if (!text || busy.value) {
    return
  }
  input.value = ''
  error.value = ''
  busy.value = true
  cancelled = false
  messages.value.push({ role: 'user', content: text })
  const assistant = { role: 'assistant', content: '', sources: [] }
  messages.value.push(assistant)
  scrollToBottom()

  const controller = await streamChat(
    { message: text, sessionId: sessionId.value || undefined },
    {
      onSources: (sources) => {
        assistant.sources = sources
      },
      onDelta: (delta) => {
        assistant.content += delta
        scrollToBottom()
      },
      onDone: (id) => {
        if (id) {
          sessionId.value = id
          localStorage.setItem('small-rag.chat-session', id)
        }
        finish()
      },
      onError: (message) => {
        error.value = message
        finish()
      },
    },
  )
  // 等待期间用户可能已点“停止”或流已结束：只在仍进行中时保留控制器
  if (cancelled) {
    controller.close()
  } else if (busy.value) {
    active = controller
  }
}

function finish() {
  busy.value = false
  active = null
}

function stop() {
  cancelled = true
  active?.close()
  finish()
}

function newSession() {
  stop()
  sessionId.value = ''
  localStorage.removeItem('small-rag.chat-session')
  messages.value = []
  error.value = ''
}
</script>

<template>
  <div class="chat-page">
    <div class="chat-head">
      <div>
        <h2>对话</h2>
        <p class="muted">基于知识库检索回答；来源片段可溯源。</p>
      </div>
      <button class="ghost" type="button" @click="newSession">新会话</button>
    </div>

    <div ref="list" class="chat-list" aria-live="polite">
      <div v-if="!messages.length" class="empty">
        <p>向知识库提问，例如“安装步骤是什么？”</p>
        <p class="muted">需要 CHAT_ENABLED=true 才会调用生成模型。</p>
      </div>
      <div v-for="(message, index) in messages" :key="index" :class="['bubble', message.role]">
        <div class="bubble-role">{{ message.role === 'user' ? '你' : '助手' }}</div>
        <MarkdownView
          v-if="message.role === 'assistant'"
          :source="message.content || (busy ? '…' : '')"
        />
        <p v-else class="plain">{{ message.content }}</p>
        <div v-if="message.sources?.length" class="sources">
          <span class="muted">来源</span>
          <span v-for="source in message.sources" :key="source" class="chip">{{ source }}</span>
        </div>
      </div>
    </div>

    <p v-if="error" class="error" role="alert">{{ error }}</p>

    <form class="composer" @submit.prevent="send">
      <textarea
        v-model="input"
        rows="2"
        placeholder="输入问题，Enter 发送，Shift+Enter 换行"
        @keydown.enter.exact.prevent="send"
      />
      <button v-if="busy" class="ghost" type="button" @click="stop">停止</button>
      <button v-else class="primary" type="submit" :disabled="!input.trim()">发送</button>
    </form>
  </div>
</template>
