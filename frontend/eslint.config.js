import js from '@eslint/js'
import globals from 'globals'
import pluginVue from 'eslint-plugin-vue'
import prettier from 'eslint-config-prettier'

// 前端（Vue 3 + Vite）的 ESLint 扁平配置：推荐规则 + 浏览器全局 + 关闭与 Prettier 冲突的格式规则。
export default [
  {
    ignores: ['node_modules/**', 'dist/**', '../src/main/resources/static/**'],
  },
  js.configs.recommended,
  ...pluginVue.configs['flat/recommended'],
  {
    files: ['**/*.{js,vue}'],
    languageOptions: {
      ecmaVersion: 'latest',
      sourceType: 'module',
      globals: { ...globals.browser },
    },
    rules: {
      // 单文件页面组件（LoginView 等）不需要多词名
      'vue/multi-word-component-names': 'off',
      // v-html 只允许 MarkdownView 一处（消费 renderMarkdown 的清洗结果），新增入口必须显式豁免并说明理由
      'vue/no-v-html': 'error',
      // 允许以 _ 开头的有意忽略参数
      'no-unused-vars': ['error', { argsIgnorePattern: '^_' }],
    },
  },
  prettier,
]
