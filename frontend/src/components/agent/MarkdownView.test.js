import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import MarkdownView from './MarkdownView.vue'
import { components } from '../ui'

function render(content) {
  return mount(MarkdownView, { props: { content }, global: { components, stubs: { teleport: true } } })
}

describe('MarkdownView', () => {
  it('渲染普通 Markdown 与代码块', () => {
    const wrapper = render('**重点**\n\n```js\nconst a = 1;\n```')
    expect(wrapper.find('.agent-md-text').html()).toContain('<strong>重点</strong>')
    expect(wrapper.find('.agent-code-lang').text()).toBe('javascript')
    expect(wrapper.find('.agent-code-body').text()).toContain('const a = 1;')
  })

  it('模型输出里的脚本、事件属性与 javascript 链接都不会执行', () => {
    const wrapper = render('<script>window.__xss=1</script>\n\n<img src=x onerror="window.__xss=2">\n\n[点我](javascript:window.__xss=3)')
    const html = wrapper.html()
    // markdown-it 的 html:false 会把原始 HTML 当纯文本转义，DOMPurify 再兜一层
    expect(html).not.toContain('<script>window.__xss')
    expect(wrapper.find('script').exists()).toBe(false)
    expect(wrapper.find('img[onerror]').exists()).toBe(false)
    expect(html).not.toContain('href="javascript:')
  })
})
