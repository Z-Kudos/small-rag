// 单用户登录状态：模块级单例，所有页面共享同一个 user 与访问令牌。
import { ref } from 'vue'
import { api, clearTokens, refreshAccessToken, saveTokenPair, tokenState } from './api'

const user = ref(null)
const checked = ref(false)

// 页面刷新后内存中没有 access 令牌：用 HttpOnly 刷新 Cookie 换一枚
let bootstrapPromise = null

function bootstrap() {
  if (!bootstrapPromise) {
    bootstrapPromise = (async () => {
      if (tokenState().accessToken) {
        return true
      }
      try {
        await refreshAccessToken()
        return true
      } catch {
        return false
      }
    })()
  }
  return bootstrapPromise
}

function deviceLabel() {
  const ua = navigator.userAgent
  const browser = /Edg\//.test(ua)
    ? 'Edge'
    : /Firefox\//.test(ua)
      ? 'Firefox'
      : /Chrome\//.test(ua)
        ? 'Chrome'
        : /Safari\//.test(ua)
          ? 'Safari'
          : 'Browser'
  const os = /Windows/.test(ua)
    ? 'Windows'
    : /Mac OS X/.test(ua)
      ? 'macOS'
      : /Android/.test(ua)
        ? 'Android'
        : /iPhone|iPad/.test(ua)
          ? 'iOS'
          : /Linux/.test(ua)
            ? 'Linux'
            : 'Unknown'
  return `${browser} · ${os}`
}

export async function refreshUser() {
  if (checked.value) {
    return user.value
  }
  if (!(await bootstrap())) {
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
    body: { username, password, device: deviceLabel() },
  })
  saveTokenPair(data)
  bootstrapPromise = Promise.resolve(true)
  user.value = { username: data.username }
  checked.value = true
  return user.value
}

export async function logout() {
  // 撤销刷新令牌并清除 Cookie；失败也不阻止本地登出
  await api('/api/auth/logout', { method: 'POST' }).catch(() => {})
  clearTokens()
  bootstrapPromise = null
  user.value = null
  checked.value = true
}

export function resetAuth() {
  clearTokens()
  bootstrapPromise = null
  user.value = null
  checked.value = false
}

export function useAuth() {
  return { user, checked, login, logout, refreshUser }
}
