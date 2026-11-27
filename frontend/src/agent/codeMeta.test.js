import { describe, expect, it } from 'vitest'
import { buildSrcdoc, canPreview, extensionOf, normalizeLang } from './codeMeta'

describe('代码块语言元信息', () => {
  it('别名归一与下载扩展名', () => {
    expect(normalizeLang('JS')).toBe('javascript')
    expect(normalizeLang('py')).toBe('python')
    expect(normalizeLang('')).toBe('text')
    expect(extensionOf('javascript')).toBe('js')
    expect(extensionOf('python')).toBe('py')
    expect(extensionOf('unknown-lang-with-long-name')).toBe('txt')
  })

  it('只有 HTML/CSS/JS 能预览', () => {
    expect(canPreview('html')).toBe(true)
    expect(canPreview('js')).toBe(true)
    expect(canPreview('css')).toBe(true)
    expect(canPreview('python')).toBe(false)
    expect(canPreview('sql')).toBe(false)
  })

  it('srcdoc 带 CSP，CSS 与 JS 包成可运行文档', () => {
    const html = buildSrcdoc('css', 'body{background:red}')
    expect(html).toContain('Content-Security-Policy')
    expect(html).toContain("connect-src 'none'")
    expect(html).toContain('<style>body{background:red}</style>')

    const js = buildSrcdoc('js', 'console.log(1)')
    expect(js).toContain('<script>console.log(1)</script>')
    expect(js).toContain("window.addEventListener('error'")
  })
})
