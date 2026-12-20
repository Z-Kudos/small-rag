// 统一的 API 客户端：同源 Cookie 会话 + CSRF 头，401 时通知应用回到登录页。
const CSRF_COOKIE = 'XSRF-TOKEN'
const CSRF_HEADER = 'X-XSRF-TOKEN'

export class ApiError extends Error {
  constructor(status, message) {
    super(message)
    this.name = 'ApiError'
    this.status = status
  }
}

function readCookie(name) {
  const prefix = `${name}=`
  const entry = document.cookie.split('; ').find((cookie) => cookie.startsWith(prefix))
  return entry ? decodeURIComponent(entry.slice(prefix.length)) : ''
}

export function csrfToken() {
  return readCookie(CSRF_COOKIE)
}

export async function ensureCsrf() {
  if (!csrfToken()) {
    await fetch('/api/auth/csrf', { credentials: 'same-origin' })
  }
  return csrfToken()
}

export async function api(path, { method = 'GET', body } = {}) {
  const headers = {}
  if (body !== undefined) {
    headers['Content-Type'] = 'application/json'
  }
  if (method !== 'GET' && method !== 'HEAD') {
    const token = await ensureCsrf()
    if (token) {
      headers[CSRF_HEADER] = token
    }
  }
  const response = await fetch(path, {
    method,
    credentials: 'same-origin',
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
  })
  if (response.status === 401) {
    // 路由守卫自己会处理 /api/auth/me 的 401，避免重复跳转
    if (path !== '/api/auth/me') {
      window.dispatchEvent(new Event('auth-required'))
    }
    throw new ApiError(401, '未登录或会话已过期')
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
