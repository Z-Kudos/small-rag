// 统一的 API 客户端：JWT Bearer 认证，401 时清除令牌并通知应用回到登录页。
const TOKEN_KEY = 'small-rag.token'

export class ApiError extends Error {
  constructor(status, message) {
    super(message)
    this.name = 'ApiError'
    this.status = status
  }
}

export function authToken() {
  return localStorage.getItem(TOKEN_KEY) || ''
}

export function setAuthToken(token) {
  if (token) {
    localStorage.setItem(TOKEN_KEY, token)
  } else {
    localStorage.removeItem(TOKEN_KEY)
  }
}

export async function api(path, { method = 'GET', body } = {}) {
  const headers = {}
  const token = authToken()
  if (token) {
    headers.Authorization = `Bearer ${token}`
  }
  if (body !== undefined) {
    headers['Content-Type'] = 'application/json'
  }
  const response = await fetch(path, {
    method,
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
  })
  if (response.status === 401) {
    setAuthToken('')
    // 路由守卫自己会处理 /api/auth/me 的 401，避免重复跳转
    if (path !== '/api/auth/me') {
      window.dispatchEvent(new Event('auth-required'))
    }
    throw new ApiError(401, '未登录或登录已过期')
  }
  if (!response.ok) {
    let message = response.statusText || `HTTP ${response.status}`
    try {
      const data = await response.json()
      message = data.error || data.message || message
    } catch {
      // 非 JSON 错误体：保留状态文本
    }
    throw new ApiError(response.status, message)
  }
  if (response.status === 204) {
    return null
  }
  const type = response.headers.get('content-type') || ''
  return type.includes('application/json') ? response.json() : response.text()
}
