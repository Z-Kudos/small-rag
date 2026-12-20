// 单用户登录状态：模块级单例，所有页面共享同一个 user 与 JWT。
import { ref } from 'vue'
import { api, authToken, setAuthToken } from './api'

const user = ref(null)
const checked = ref(false)

export async function refreshUser() {
  if (checked.value) {
    return user.value
  }
  if (!authToken()) {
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
  setAuthToken(data.token)
  user.value = { username: data.username }
  checked.value = true
  return user.value
}

export async function logout() {
  // 无状态 JWT：服务端不保存令牌，客户端丢弃即可
  setAuthToken('')
  user.value = null
  checked.value = true
}

export function resetAuth() {
  setAuthToken('')
  user.value = null
  checked.value = false
}

export function useAuth() {
  return { user, checked, login, logout, refreshUser }
}
