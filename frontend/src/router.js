import { createRouter, createWebHistory } from 'vue-router'
import { refreshUser } from './auth'

const routes = [
  { path: '/', redirect: '/chat' },
  {
    path: '/login',
    name: 'login',
    component: () => import('./views/LoginView.vue'),
    meta: { public: true },
  },
  { path: '/chat', name: 'chat', component: () => import('./views/ChatView.vue') },
  { path: '/wiki', name: 'wiki', component: () => import('./views/WikiView.vue') },
  { path: '/chunks', name: 'chunks', component: () => import('./views/ChunksView.vue') },
  { path: '/config', name: 'config', component: () => import('./views/ConfigView.vue') },
  { path: '/:pathMatch(.*)*', redirect: '/chat' },
]

export const router = createRouter({
  history: createWebHistory(),
  routes,
})

router.beforeEach(async (to) => {
  if (to.meta.public) {
    return true
  }
  const user = await refreshUser()
  return user ? true : { path: '/login', query: { redirect: to.fullPath } }
})
