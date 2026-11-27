import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import CodeBlock from './CodeBlock.vue'
import { components } from '../ui'
import { CdcMessage } from '../ui/feedback'

vi.mock('../ui/feedback', () => ({ CdcMessage: { success: vi.fn(), warning: vi.fn(), error: vi.fn() } }))

function mountBlock(props = {}) {
  return mount(CodeBlock, {
    props: { lang: 'js', code: 'const a = 1;', closed: true, ...props },
    global: { components, stubs: { teleport: true } }
  })
}

beforeEach(() => {
  CdcMessage.success.mockReset()
  Object.defineProperty(navigator, 'clipboard', {
    value: { writeText: vi.fn().mockResolvedValue() }, configurable: true
  })
})

describe('CodeBlock', () => {
  it('一键复制代码', async () => {
    const wrapper = mountBlock()
    await wrapper.find('[aria-label="复制代码"]').trigger('click')
    expect(navigator.clipboard.writeText).toHaveBeenCalledWith('const a = 1;')
    expect(CdcMessage.success).toHaveBeenCalled()
  })

  it('下载用对应语言的扩展名', async () => {
    let link = null
    Object.defineProperty(URL, 'createObjectURL', { value: vi.fn(() => 'blob:mock'), configurable: true })
    Object.defineProperty(URL, 'revokeObjectURL', { value: vi.fn(), configurable: true })
    vi.spyOn(document.body, 'appendChild').mockImplementation(node => { link = node; return node })
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
    const wrapper = mountBlock({ lang: 'python' })
    await wrapper.find('[aria-label="下载代码"]').trigger('click')
    expect(link?.download).toBe('snippet-1.py')
    vi.restoreAllMocks()
  })

  it('前端语言才有预览按钮，SQL 没有', () => {
    expect(mountBlock().find('[aria-label="运行预览"]').exists()).toBe(true)
    expect(mountBlock({ lang: 'sql' }).find('[aria-label="运行预览"]').exists()).toBe(false)
  })

  it('流式中的代码块显示生成中', () => {
    expect(mountBlock({ closed: false }).text()).toContain('生成中')
  })
})
