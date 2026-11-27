/** 代码块的语言元信息：下载扩展名 + 能否在浏览器沙箱里运行。 */

const ALIASES = {
  js: 'javascript', jsx: 'javascript', ts: 'typescript', tsx: 'typescript',
  html: 'html', htm: 'html', xml: 'html', svg: 'html', vue: 'html',
  css: 'css', scss: 'css', less: 'css',
  py: 'python', sh: 'bash', shell: 'bash', zsh: 'bash',
  yml: 'yaml', md: 'markdown', sql: 'sql', java: 'java', json: 'json'
}

const EXTENSIONS = {
  javascript: 'js', typescript: 'ts', html: 'html', css: 'css', python: 'py',
  bash: 'sh', yaml: 'yml', markdown: 'md', sql: 'sql', java: 'java',
  json: 'json', xml: 'xml', text: 'txt'
}

/** 只有这三种能在 sandbox iframe 里直接跑；其它语言给复制/下载就够了。 */
const PREVIEWABLE = new Set(['html', 'css', 'javascript'])

export function normalizeLang(lang) {
  const key = String(lang || '').trim().toLowerCase().split(/\s+/)[0]
  return ALIASES[key] || key || 'text'
}

export function canPreview(lang) {
  return PREVIEWABLE.has(normalizeLang(lang))
}

export function extensionOf(lang) {
  const key = normalizeLang(lang)
  return EXTENSIONS[key] || (key.length <= 6 ? key : 'txt')
}

/** 拼出 srcdoc。CSP 放在最前面，iframe 本身没有 allow-same-origin。 */
export function buildSrcdoc(lang, code) {
  const key = normalizeLang(lang)
  const csp = `<meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src data: https:; style-src 'unsafe-inline' https:; script-src 'unsafe-inline' https:; font-src data: https:; connect-src 'none'">`
  const head = `<meta charset="utf-8">${csp}`
  const errorBar = `<script>window.addEventListener('error',function(e){var d=document.createElement('div');d.style.cssText='position:fixed;left:0;right:0;top:0;padding:8px 12px;background:#e5484d;color:#fff;font:12px sans-serif;z-index:9999';d.textContent='运行错误：'+(e.message||'unknown');document.body.appendChild(d)});<\/script>`
  if (key === 'html') {
    const source = String(code || '')
    if (/<html[\s>]/i.test(source)) return source.replace(/<head([^>]*)>/i, `<head$1>${head}`)
    return `<!doctype html><html><head>${head}</head><body>${errorBar}${source}</body></html>`
  }
  if (key === 'css') {
    return `<!doctype html><html><head>${head}<style>${String(code || '')}</style></head><body>${errorBar}<div class="preview-demo"><h1>预览示例</h1><p>这是一段用于查看样式效果的文字。</p><button>按钮</button><input placeholder="输入框"/></div></body></html>`
  }
  return `<!doctype html><html><head>${head}</head><body>${errorBar}<script>${String(code || '')}<\/script></body></html>`
}
