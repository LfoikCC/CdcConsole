import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import FloatingAgent from './FloatingAgent.vue'
import { components } from '../ui'
import { api } from '../../api'
import { setDashboardContext, clearDashboardContext } from '../../agent/pageContext'

vi.mock('../../api', () => ({ api: vi.fn(), upload: vi.fn() }))
vi.mock('../ui/feedback', () => ({
  CdcMessage: { success: vi.fn(), warning: vi.fn(), error: vi.fn(), info: vi.fn() },
  CdcMessageBox: { confirm: vi.fn().mockResolvedValue() }
}))

async function mountPanel() {
  const wrapper = mount(FloatingAgent, {
    props: { open: true },
    global: { components, stubs: { teleport: true } }
  })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  clearDashboardContext()
  api.mockReset()
  localStorage.clear()
  api.mockImplementation(async (path, options) => {
    if (path === '/agent/status') return { configured: true, model: 'test-model' }
    if (path === '/agent/conversations' && options?.method === 'POST') return { id: 88 }
    if (path === '/agent/conversations/88/messages' && options?.method === 'POST') return {
      userMessageId: 1, assistantId: 2
    }
    if (path === '/agent/conversations/88/messages') return { messages: [] }
    if (path.endsWith('/stream')) return { ok: true }
    return {}
  })
  global.fetch = vi.fn().mockResolvedValue({ ok: true, body: null })
})

describe('全局智能体浮窗', () => {
  it('无看板时显示通用欢迎语', async () => {
    const wrapper = await mountPanel()
    expect(wrapper.find('.agent-float-empty').text()).toContain('有什么可以帮你')
    expect(wrapper.find('.agent-float-context').text()).toContain('随时提问')
  })

  it('有看板时显示已感知提示与对应推荐问题', async () => {
    setDashboardContext({ dashboardId: 7, mode: 'view', title: '销售看板' })
    const wrapper = await mountPanel()
    expect(wrapper.find('.agent-float-context').text()).toContain('销售看板')
    const text = wrapper.find('.agent-float-empty').text()
    expect(text).toContain('这张看板有哪些卡片')
  })

  it('发送时把看板 context 一起提交', async () => {
    setDashboardContext({ dashboardId: 7, mode: 'edit', title: '草稿看板' })
    const wrapper = await mountPanel()
    await wrapper.find('.agent-composer-input').setValue('这张卡有什么问题')
    await flushPromises()
    await wrapper.find('.agent-send-btn').trigger('click')
    await flushPromises()
    const call = api.mock.calls.find(([path, options]) =>
      path === '/agent/conversations/88/messages' && options?.method === 'POST')
    expect(call).toBeDefined()
    expect(JSON.parse(call[1].body).context).toEqual({ dashboardId: 7, mode: 'edit' })
  })

  it('关闭时发出事件', async () => {
    const wrapper = await mountPanel()
    await wrapper.find('[aria-label="关闭智能体"]').trigger('click')
    expect(wrapper.emitted('close')).toHaveLength(1)
  })

  it('本地记的会话已失效时自动重建再发一次', async () => {
    localStorage.setItem('cdc-float-conv-general', '999')
    let created = 0
    api.mockImplementation(async (path, options) => {
      if (path === '/agent/status') return { configured: true, model: 'test-model' }
      if (path === '/agent/conversations/999/messages') {
        const error = new Error('会话不存在或不属于当前用户')
        error.status = 404
        throw error
      }
      if (path === '/agent/conversations' && options?.method === 'POST') {
        created += 1
        return { id: 777 }
      }
      if (path === '/agent/conversations/777/messages' && options?.method === 'POST') {
        return { userMessageId: 11, assistantId: 12 }
      }
      if (path === '/agent/conversations/777/messages') return { messages: [] }
      return {}
    })
    const wrapper = await mountPanel()
    await wrapper.find('.agent-composer-input').setValue('汇总一下')
    await flushPromises()
    await wrapper.find('.agent-send-btn').trigger('click')
    await flushPromises()
    expect(created).toBe(1)
    expect(localStorage.getItem('cdc-float-conv-general')).toBe('777')
    expect(api.mock.calls.some(([path, options]) =>
      path === '/agent/conversations/777/messages' && options?.method === 'POST')).toBe(true)
  })

  it('有看板时用看板独立的会话 key', async () => {
    setDashboardContext({ dashboardId: 7503, mode: 'view', title: '销售监控' })
    localStorage.setItem('cdc-float-conv-d-7503', '555')
    const wrapper = await mountPanel()
    await wrapper.find('.agent-composer-input').setValue('有几个卡片')
    await flushPromises()
    await wrapper.find('.agent-send-btn').trigger('click')
    await flushPromises()
    expect(api.mock.calls.some(([path, options]) =>
      path === '/agent/conversations/555/messages' && options?.method === 'POST')).toBe(true)
    expect(localStorage.getItem('cdc-float-conv-general')).toBe(null)
  })

  it('新建会话会清掉当前页面的旧会话', async () => {
    setDashboardContext({ dashboardId: 7503, mode: 'view', title: '销售监控' })
    localStorage.setItem('cdc-float-conv-d-7503', '555')
    api.mockImplementation(async (path, options) => {
      if (path === '/agent/status') return { configured: true, model: 'test-model' }
      if (path === '/agent/conversations/555/messages') return { messages: [{ id: 1, role: 'user', content: '旧问题' }] }
      if (path === '/agent/conversations' && options?.method === 'POST') return { id: 888 }
      return {}
    })
    const wrapper = await mountPanel()
    await wrapper.vm.$nextTick()
    await wrapper.find('[aria-label="新建会话"]').trigger('click')
    await flushPromises()
    expect(localStorage.getItem('cdc-float-conv-d-7503')).toBe('888')
    expect(wrapper.text()).not.toContain('旧问题')
  })
})
