// 单用户登录状态：模块级单例，所有页面共享同一个 user 与 JWT。
import { ref } from 'vue'
import { api, clearTokens, saveTokenPair, tokenState } from './api'

const user = ref(null)
const checked = ref(false)

export async function refreshUser() {
  if (checked.value) {
    return user.value
  }
  if (!tokenState().accessToken) {
    checked.value = true
    return null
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
  const data = await api('/api/auth/login', {
    method: 'POST',
    body: { username, password },
  })
  saveTokenPair(data)
  user.value = { username: data.username }
  checked.value = true
  return user.value
}

export async function logout() {
  const { refreshToken } = tokenState()
  if (refreshToken) {
    // 撤销刷新令牌；失败也不阻止本地登出
    await api('/api/auth/logout', { method: 'POST', body: { refreshToken } }).catch(() => {})
  }
  clearTokens()
  user.value = null
  checked.value = true
}

export function resetAuth() {
  clearTokens()
  user.value = null
  checked.value = false
}

export function useAuth() {
  return { user, checked, login, logout, refreshUser }
}
