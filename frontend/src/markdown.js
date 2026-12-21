import { marked } from 'marked'
import DOMPurify from 'dompurify'

marked.setOptions({ gfm: true, breaks: true })

/**
 * 唯一允许生成 HTML 的入口：先渲染 Markdown，再按 DOMPurify 白名单清洗。
 *
 * 任何需要展示 Markdown 的组件都调用本函数，再以 v-html 消费其结果
 * （ESLint 的 vue/no-v-html 已设为 error，只允许 MarkdownView 一处豁免）。
 * 异步模式下 marked 返回 Promise：此时返回空串，绝不让非字符串进入 v-html。
 *
 * @param {string | null | undefined} source Markdown 原文
 * @returns {string} 清洗后的 HTML
 */
export function renderMarkdown(source) {
  const rendered = marked.parse(source ?? '')
  return typeof rendered === 'string' ? DOMPurify.sanitize(rendered) : ''
}
