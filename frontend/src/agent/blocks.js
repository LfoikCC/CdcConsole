/**
 * 把助手回复切成「Markdown 段 + 代码块」。
 *
 * <p>代码块必须是真组件（有复制/下载/预览按钮），所以不能把整段 Markdown 一把 v-html。
 * 这里手工按三反引号切 fence：流式生成时最后一个块常常还没闭合，closed=false 让 UI 显示生成中。
 */
import MarkdownIt from 'markdown-it'

const md = new MarkdownIt({ html: false, linkify: true, breaks: true })

export function parseBlocks(text) {
  const lines = String(text || '').split('\n')
  const blocks = []
  let markdown = []

  const flush = () => {
    const source = markdown.join('\n').trim()
    if (source) blocks.push({ type: 'markdown', html: md.render(source) })
    markdown = []
  }

  for (let i = 0; i < lines.length; i += 1) {
    const fence = lines[i].match(/^\s*```\s*([\w+#.-]*)\s*$/)
    if (!fence) {
      markdown.push(lines[i])
      continue
    }
    flush()
    const lang = fence[1] || ''
    const code = []
    let closed = false
    while (i + 1 < lines.length) {
      i += 1
      if (/^\s*```\s*$/.test(lines[i])) { closed = true; break }
      code.push(lines[i])
    }
    blocks.push({ type: 'code', lang, code: code.join('\n'), closed })
  }
  flush()
  return blocks
}
