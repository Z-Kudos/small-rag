// 统一的 API 客户端：JWT Bearer 认证 + 访问令牌自动续期，401 时清除令牌并回到登录页。
const ACCESS_KEY = 'small-rag.access-token'
const REFRESH_KEY = 'small-rag.refresh-token'
const EXPIRES_KEY = 'small-rag.access-expires'
// 提前 30 秒续期，避免请求在途中过期
const REFRESH_MARGIN_MS = 30_000

export class ApiError extends Error {
  constructor(status, message) {
    super(message)
    this.name = 'ApiError'
    this.status = status
  }
}

export function tokenState() {
  return {
    accessToken: localStorage.getItem(ACCESS_KEY) || '',
    refreshToken: localStorage.getItem(REFRESH_KEY) || '',
    expiresAt: localStorage.getItem(EXPIRES_KEY) || '',
  }
}

export function saveTokenPair(data) {
  localStorage.setItem(ACCESS_KEY, data.accessToken)
  localStorage.setItem(REFRESH_KEY, data.refreshToken || '')
  localStorage.setItem(EXPIRES_KEY, data.accessExpiresAt || '')
}

export function clearTokens() {
  for (const key of [ACCESS_KEY, REFRESH_KEY, EXPIRES_KEY]) {
    localStorage.removeItem(key)
  }
}

// 单飞：并发请求同时过期时只发一次刷新请求
let refreshing = null

export async function refreshAccessToken() {
  if (refreshing) {
    return refreshing
  }
  const { refreshToken } = tokenState()
  if (!refreshToken) {
    throw new Error('没有刷新令牌')
  }
  refreshing = (async () => {
    const response = await fetch('/api/auth/refresh', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ refreshToken }),
    })
    if (!response.ok) {
      clearTokens()
      throw new Error('登录已过期')
    }
    const data = await response.json()
    saveTokenPair(data)
    return data.accessToken
  })().finally(() => {
    refreshing = null
  })
  return refreshing
}

export async function ensureFreshToken() {
  const { accessToken, expiresAt } = tokenState()
  if (!accessToken) {
    return ''
  }
  if (!expiresAt || Date.parse(expiresAt) - Date.now() > REFRESH_MARGIN_MS) {
    return accessToken
  }
  try {
    return await refreshAccessToken()
  } catch {
    return ''
  }
}

function isAuthPath(path) {
  return path.startsWith('/api/auth/')
}

function send(path, method, body, token) {
  const headers = {}
  if (token) {
    headers.Authorization = `Bearer ${token}`
  }
  if (body !== undefined) {
    headers['Content-Type'] = 'application/json'
  }
  return fetch(path, {
    method,
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
  })
}

async function errorMessage(response) {
  let message = response.statusText || `HTTP ${response.status}`
  try {
    const data = await response.json()
    message = data.error || data.message || message
  } catch {
    // 非 JSON 错误体：保留状态文本
  }
  return message
}

export async function api(path, { method = 'GET', body } = {}) {
  let token = await ensureFreshToken()
  let response = await send(path, method, body, token)
  if (response.status === 401 && !isAuthPath(path)) {
    // 服务端判定过期（时钟偏差等）：强制刷新后重试一次
    try {
      token = await refreshAccessToken()
      response = await send(path, method, body, token)
    } catch {
      // 刷新失败：走下面的统一 401 处理
    }
  }
  if (response.status === 401) {
    clearTokens()
    if (!isAuthPath(path)) {
      window.dispatchEvent(new Event('auth-required'))
    }
    throw new ApiError(401, '未登录或登录已过期')
  }
  if (!response.ok) {
    throw new ApiError(response.status, await errorMessage(response))
  }
  if (response.status === 204) {
    return null
  }
  const type = response.headers.get('content-type') || ''
  return type.includes('application/json') ? response.json() : response.text()
}
