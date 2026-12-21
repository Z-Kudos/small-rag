import { fileURLToPath, URL } from 'node:url'
import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// 构建产物直接进入 Spring Boot 静态资源目录，由后端同源提供（无 CORS）。
export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: { '@': fileURLToPath(new URL('./src', import.meta.url)) },
  },
  build: {
    outDir: '../src/main/resources/static',
    emptyOutDir: true,
  },
  server: {
    port: 5173,
    proxy: {
      '/api': 'http://localhost:18080',
      '/mcp': 'http://localhost:18080',
      '/ws': { target: 'ws://localhost:18080', ws: true },
    },
  },
})
