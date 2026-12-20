// 单用户登录状态：模块级单例，所有页面共享同一个 user。
import { ref } from 'vue'
import { api, ensureCsrf, csrfToken } from './api'

const user = ref(null)
const checked = ref(false)

export async function refreshUser() {
  if (checked.value) {
    return user.value
  }
  try {
    user.value = await api('/api/auth/me')
  } catch {
    user.value = null
  } finally {
    checked.value = true
  }
  return user.value
}

export async function login(username, password) {
  const token = await ensureCsrf()
  const response = await fetch('/api/auth/login', {
    method: 'POST',
    credentials: 'same-origin',
    headers: {
      'Content-Type': 'application/x-www-form-urlencoded',
      'X-XSRF-TOKEN': token,
    },
    body: new URLSearchParams({ username, password }),
  })
  const data = await response.json().catch(() => ({}))
  if (!response.ok) {
    throw new Error(data.error || '登录失败')
  }
  user.value = data
  checked.value = true
  // 登录成功后 CSRF 令牌会轮换：重新获取，后续写请求才有效
  await fetch('/api/auth/csrf', { credentials: 'same-origin' })
  return user.value
}

export async function logout() {
  if (csrfToken()) {
    await api('/api/auth/logout', { method: 'POST' }).catch(() => {})
  }
  user.value = null
  checked.value = true
}

export function resetAuth() {
  user.value = null
  checked.value = false
}

export function useAuth() {
  return { user, checked, login, logout, refreshUser }
}
