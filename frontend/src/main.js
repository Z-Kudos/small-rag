import { createApp } from 'vue'
import App from './App.vue'
import { router } from './router'
import { resetAuth } from './auth'
import './style.css'

window.addEventListener('auth-required', () => {
  resetAuth()
  if (router.currentRoute.value.name !== 'login') {
    router.push({ path: '/login', query: { redirect: router.currentRoute.value.fullPath } })
  }
})

createApp(App).use(router).mount('#app')
