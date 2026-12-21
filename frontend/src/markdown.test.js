import { describe, expect, it } from 'vitest'
import { renderMarkdown } from './markdown'

// 安全回归：知识库文档是不可信输入，任何 HTML 都必须经过 DOMPurify 白名单。
describe('renderMarkdown', () => {
  it('renders ordinary markdown', () => {
    expect(renderMarkdown('# 标题')).toContain('<h1>标题</h1>')
    expect(renderMarkdown('- a\n- b')).toContain('<li>a</li>')
  })

  it('removes script tags', () => {
    const html = renderMarkdown('hello <script>alert(1)</script>')

    expect(html).not.toContain('<script')
    expect(html).not.toContain('alert(1)')
  })

  it('removes event handler attributes', () => {
    const html = renderMarkdown('<img src="x" onerror="alert(1)">')

    expect(html).not.toContain('onerror')
    expect(html).not.toContain('alert(1)')
  })

  it('removes javascript urls', () => {
    const html = renderMarkdown('[click](javascript:alert(1))')

    expect(html).not.toContain('javascript:')
  })

  it('keeps ordinary links', () => {
    expect(renderMarkdown('[docs](https://example.com)')).toContain('href="https://example.com"')
  })

  it('handles empty input', () => {
    expect(renderMarkdown(null)).toBe('')
    expect(renderMarkdown('')).toBe('')
  })
})
