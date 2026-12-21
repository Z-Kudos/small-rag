// 流式对话传输：优先 WebSocket，可退化为 SSE；用户可在配置页固定传输方式。
import { ensureFreshToken } from './api'

const STORAGE_KEY = 'small-rag.chat-transport'

export const TRANSPORTS = [
  { value: 'auto', label: '自动（WebSocket，失败退化 SSE）' },
  { value: 'websocket', label: '仅 WebSocket' },
  { value: 'sse', label: '仅 SSE' },
]

export function chatTransport() {
  return localStorage.getItem(STORAGE_KEY) || 'auto'
}

export function setChatTransport(value) {
  localStorage.setItem(STORAGE_KEY, value)
}

/**
 * 发起流式对话（访问令牌临近过期时先续期）。
 * handlers: { onSources(sources), onDelta(text), onDone(sessionId), onError(message) }
 * 返回 { close() }，用于停止生成。
 */
export async function streamChat(payload, handlers) {
  let token
  try {
    token = await ensureFreshToken()
  } catch {
    token = ''
  }
  if (!token) {
    window.dispatchEvent(new Event('auth-required'))
    handlers.onError?.('登录已过期，请重新登录')
    return { close() {} }
  }
  const transport = chatTransport()
  return transport === 'sse'
    ? streamSse(payload, handlers, token)
    : streamWebSocket(payload, handlers, transport === 'auto', token)
}

function streamWebSocket(payload, handlers, fallbackToSse, token) {
  const protocol = window.location.protocol === 'https:' ? 'wss' : 'ws'
  // 浏览器 WebSocket 不能自定义请求头：令牌走查询参数，仅 /ws/** 接受
  const socket = new WebSocket(
    `${protocol}://${window.location.host}/ws/chat?access_token=${encodeURIComponent(token)}`,
  )
  let finished = false
  let started = false

  const fail = (message) => {
    if (finished) {
      return
    }
    finished = true
    socket.close()
    if (fallbackToSse && !started) {
      streamSse(payload, handlers, token)
    } else {
      handlers.onError?.(message)
    }
  }

  socket.onopen = () => socket.send(JSON.stringify(payload))
  socket.onmessage = (event) => {
    let frame
    try {
      frame = JSON.parse(event.data)
    } catch {
      return
    }
    if (frame.type === 'sources') {
      started = true
      handlers.onSources?.(frame.sources || [])
    } else if (frame.type === 'delta') {
      started = true
      handlers.onDelta?.(frame.text || '')
    } else if (frame.type === 'done') {
      finished = true
      handlers.onDone?.(frame.sessionId)
      socket.close()
    } else if (frame.type === 'error') {
      finished = true
      handlers.onError?.(frame.message || '对话失败')
      socket.close()
    }
  }
  socket.onerror = () => fail('WebSocket 连接失败')
  socket.onclose = () => fail('WebSocket 连接中断')
  return {
    close: () => {
      finished = true
      socket.close()
    },
  }
}

function streamSse(payload, handlers, token) {
  const controller = new AbortController()
  ;(async () => {
    try {
      const response = await fetch('/api/chat/stream', {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Accept: 'text/event-stream',
          Authorization: `Bearer ${token}`,
        },
        body: JSON.stringify(payload),
        signal: controller.signal,
      })
      if (response.status === 401) {
        window.dispatchEvent(new Event('auth-required'))
        handlers.onError?.('登录已过期，请重新登录')
        return
      }
      if (!response.ok) {
        const data = await response.json().catch(() => ({}))
        handlers.onError?.(data.error || `请求失败（HTTP ${response.status}）`)
        return
      }
      const reader = response.body.getReader()
      const decoder = new TextDecoder()
      let buffer = ''
      for (;;) {
        const { value, done } = await reader.read()
        if (done) {
          break
        }
        buffer = (buffer + decoder.decode(value, { stream: true })).replace(/\r\n/g, '\n')
        let boundary
        while ((boundary = buffer.indexOf('\n\n')) >= 0) {
          dispatchEvent(buffer.slice(0, boundary), handlers)
          buffer = buffer.slice(boundary + 2)
        }
      }
    } catch (error) {
      if (!controller.signal.aborted) {
        handlers.onError?.(error.message || 'SSE 连接中断')
      }
    }
  })()
  return { close: () => controller.abort() }
}

function dispatchEvent(raw, handlers) {
  let event = 'message'
  const data = []
  for (const line of raw.split('\n')) {
    if (line.startsWith('event:')) {
      event = line.slice(6).trim()
    } else if (line.startsWith('data:')) {
      data.push(line.slice(5).replace(/^ /, ''))
    }
  }
  if (!data.length) {
    return
  }
  let payload
  try {
    payload = JSON.parse(data.join('\n'))
  } catch {
    payload = { text: data.join('\n') }
  }
  if (event === 'sources') {
    handlers.onSources?.(payload.sources || [])
  } else if (event === 'delta') {
    handlers.onDelta?.(payload.text || '')
  } else if (event === 'done') {
    handlers.onDone?.(payload.sessionId)
  } else if (event === 'error') {
    handlers.onError?.(payload.message || '对话失败')
  }
}
