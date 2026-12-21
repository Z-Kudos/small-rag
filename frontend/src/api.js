// 统一的 API 客户端：JWT Bearer + 访问令牌自动续期。
// access 令牌只保存在内存（刷新页面后用 HttpOnly Cookie 换新），XSS 拿不到长期凭据。
const REFRESH_MARGIN_MS = 30_000

let accessToken = ''
let accessExpiresAt = ''
let refreshing = null

export class ApiError extends Error {
  constructor(status, message) {
    super(message)
    this.name = 'ApiError'
    this.status = status
  }
}

export function tokenState() {
  return { accessToken, expiresAt: accessExpiresAt }
}

export function saveTokenPair(data) {
  accessToken = data.accessToken || ''
  accessExpiresAt = data.accessExpiresAt || ''
}

export function clearTokens() {
  accessToken = ''
  accessExpiresAt = ''
}

async function refreshOnce() {
  const response = await fetch('/api/auth/refresh', {
    method: 'POST',
    credentials: 'same-origin',
  })
  if (!response.ok) {
    throw new ApiError(response.status, '登录已过期')
  }
  const data = await response.json()
  saveTokenPair(data)
  return data.accessToken
}

// 单飞：并发请求同时过期时只发一次刷新请求
export async function refreshAccessToken() {
  if (refreshing) {
    return refreshing
  }
  refreshing = (async () => {
    try {
      return await refreshOnce()
    } catch {
      // 多个标签页共享同一枚一次性刷新 Cookie：另一个标签页可能刚完成轮换，稍后重试一次
      await new Promise((resolve) => setTimeout(resolve, 300))
      try {
        return await refreshOnce()
      } catch (retryError) {
        clearTokens()
        throw retryError
      }
    }
  })().finally(() => {
    refreshing = null
  })
  return refreshing
}

export async function ensureFreshToken() {
  if (!accessToken) {
    return ''
  }
  if (!accessExpiresAt || Date.parse(accessExpiresAt) - Date.now() > REFRESH_MARGIN_MS) {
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
    credentials: 'same-origin',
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
