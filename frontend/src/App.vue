<script setup>
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useAuth } from './auth'

const route = useRoute()
const router = useRouter()
const { user, logout } = useAuth()

const isLogin = computed(() => route.name === 'login')

async function signOut() {
  await logout()
  router.push('/login')
}
</script>

<template>
  <RouterView v-if="isLogin" />
  <div v-else class="shell">
    <header class="topbar">
      <RouterLink class="brand" to="/chat">small-rag</RouterLink>
      <nav class="nav">
        <RouterLink to="/chat">对话</RouterLink>
        <RouterLink to="/wiki">Wiki</RouterLink>
        <RouterLink to="/chunks">切片</RouterLink>
        <RouterLink to="/config">配置</RouterLink>
      </nav>
      <div class="who">
        <span class="muted">{{ user?.username }}</span>
        <button class="ghost" type="button" @click="signOut">退出</button>
      </div>
    </header>
    <main class="content">
      <RouterView />
    </main>
  </div>
</template>
