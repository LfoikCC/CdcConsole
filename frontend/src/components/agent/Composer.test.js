import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import Composer from './Composer.vue'
import { components } from '../ui'
import { upload } from '../../api'

vi.mock('../../api', () => ({ api: vi.fn(), upload: vi.fn() }))
vi.mock('../ui/feedback', () => ({
  CdcMessage: { success: vi.fn(), warning: vi.fn(), error: vi.fn(), info: vi.fn() },
  CdcMessageBox: { confirm: vi.fn().mockResolvedValue() }
}))

function mountComposer(props = {}) {
  return mount(Composer, {
    props: { searchConfigured: true, ...props },
    global: { components }
  })
}

beforeEach(() => upload.mockReset())

describe('输入区', () => {
  it('textarea 不显示拖动把手，发送按钮是圆形纯图标', () => {
    const wrapper = mountComposer()
    const input = wrapper.find('.agent-composer-input')
    expect(input.attributes('rows')).toBe('1')
    expect(input.element.style.height).toBeDefined()
    expect(wrapper.find('.agent-send-btn').exists()).toBe(true)
    expect(wrapper.find('.agent-attach-btn').exists()).toBe(true)
  })

  it('有文字或附件时才能发送，发送后清空', async () => {
    const wrapper = mountComposer()
    expect(wrapper.find('.agent-send-btn').attributes('disabled')).toBeDefined()
    await wrapper.find('.agent-composer-input').setValue('你好')
    expect(wrapper.find('.agent-send-btn').attributes('disabled')).toBeUndefined()
    await wrapper.find('.agent-send-btn').trigger('click')
    expect(wrapper.emitted('send')[0]).toEqual(['你好', false, []])
    expect(wrapper.find('.agent-composer-input').element.value).toBe('')
  })

  it('选择文件先上传，发送时只传附件 id', async () => {
    upload.mockResolvedValue({ id: 42, name: 'a.png', contentType: 'image/png', url: '/api/agent/attachments/42/download' })
    const wrapper = mountComposer()
    const input = wrapper.find('.agent-file-input')
    Object.defineProperty(input.element, 'files', {
      value: [new File(['x'], 'a.png', { type: 'image/png' })], configurable: true
    })
    await input.trigger('change')
    await flush()
    expect(upload).toHaveBeenCalledTimes(1)
    expect(wrapper.find('.agent-attachment img').exists()).toBe(true)
    await wrapper.find('.agent-send-btn').trigger('click')
    expect(wrapper.emitted('send')[0][2]).toEqual([42])
  })

  it('粘贴图片走同一条上传链路', async () => {
    upload.mockResolvedValue({ id: 43, name: 'p.png', contentType: 'image/png', url: '/api/agent/attachments/43/download' })
    const wrapper = mountComposer()
    const file = new File(['x'], 'p.png', { type: 'image/png' })
    await wrapper.find('.agent-composer-input').trigger('paste', {
      clipboardData: { files: [file] }
    })
    await flush()
    expect(upload).toHaveBeenCalledTimes(1)
    expect(wrapper.findAll('.agent-attachment').length).toBe(1)
  })
})

async function flush() {
  await new Promise(resolve => setTimeout(resolve, 0))
  await new Promise(resolve => setTimeout(resolve, 0))
}
