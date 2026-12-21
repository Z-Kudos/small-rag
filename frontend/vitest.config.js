import { defineConfig } from 'vitest/config'

// 前端单测：jsdom 提供 DOM，供 DOMPurify 在 Node 下运行。
export default defineConfig({
  test: {
    environment: 'jsdom',
    include: ['src/**/*.test.js'],
  },
})
