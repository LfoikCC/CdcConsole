import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import FloatingAgent from './FloatingAgent.vue'
import { components } from '../ui'
import { api } from '../../api'
import { streamMessage } from '../../agent/stream'
import { setDashboardContext, clearDashboardContext } from '../../agent/pageContext'

vi.mock('../../api', () => ({ api: vi.fn(), upload: vi.fn() }))
vi.mock('../../agent/stream', () => ({ streamMessage: vi.fn() }))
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
  // 默认让流立即结束；需要控制时序的用例再自己覆盖
  streamMessage.mockReset()
  streamMessage.mockImplementation(async (id, handlers) => { handlers?.onDone?.() })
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

  it('POST 还没返回、没有消息时也显示进度，而不是空白欢迎语', async () => {
    let resolvePost
    api.mockImplementation(async (path, options) => {
      if (path === '/agent/status') return { configured: true, model: 'test-model' }
      if (path === '/agent/conversations' && options?.method === 'POST') return { id: 88 }
      if (path === '/agent/conversations/88/messages' && options?.method === 'POST') {
        return new Promise(resolve => { resolvePost = resolve })
      }
      return {}
    })
    const wrapper = await mountPanel()
    await wrapper.find('.agent-composer-input').setValue('palantir 本体论')
    await flushPromises()
    await wrapper.find('.agent-send-btn').trigger('click')
    await flushPromises()
    expect(wrapper.find('.agent-float-empty').exists()).toBe(false)
    expect(wrapper.find('.agent-float-pending').text()).toContain('正在搜索资料并连接模型')
    resolvePost?.({ userMessageId: 1, assistantId: 2 })
  })

  it('错误消息在没有会话内容时也能看见', async () => {
    api.mockImplementation(async (path, options) => {
      if (path === '/agent/status') return { configured: true, model: 'test-model' }
      if (path === '/agent/conversations' && options?.method === 'POST') return { id: 88 }
      if (path === '/agent/conversations/88/messages' && options?.method === 'POST') {
        const error = new Error('模型服务返回 503：The service is busy right now.')
        throw error
      }
      return {}
    })
    const wrapper = await mountPanel()
    await wrapper.find('.agent-composer-input').setValue('palantir 本体论')
    await flushPromises()
    await wrapper.find('.agent-send-btn').trigger('click')
    await flushPromises()
    expect(wrapper.find('.agent-float-error').exists()).toBe(true)
    expect(wrapper.find('.agent-float-error').text()).toContain('503')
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

  it('历史按钮列出同页面的会话并可切换', async () => {
    setDashboardContext({ dashboardId: 7503, mode: 'view', title: '销售监控' })
    api.mockImplementation(async path => {
      if (path === '/agent/status') return { configured: true, model: 'test-model' }
      if (path.startsWith('/agent/conversations/by-context')) {
        return [
          { id: 101, title: '[FLOAT]销售监控', updatedAt: '2026-12-01T02:00:00Z' },
          { id: 102, title: '[FLOAT]销售监控', updatedAt: '2026-11-30T02:00:00Z' }
        ]
      }
      if (path === '/agent/conversations/102/messages') {
        return { messages: [{ id: 9, role: 'user', content: '旧对话内容', status: 'DONE' }] }
      }
      return {}
    })
    const wrapper = await mountPanel()
    await wrapper.find('[aria-label="历史会话"]').trigger('click')
    await flushPromises()
    const items = wrapper.findAll('.agent-float-history-item')
    expect(items).toHaveLength(2)
    expect(items[0].text()).toContain('销售监控')
    expect(items[0].text()).not.toContain('[FLOAT]')
    await items[1].trigger('click')
    await flushPromises()
    expect(localStorage.getItem('cdc-float-conv-d-7503')).toBe('102')
    expect(wrapper.text()).toContain('旧对话内容')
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

  /**
   * 回归：发送后关闭浮窗、回答在后台跑完，再打开浮窗不能永远停在「等待响应」。
   * 之前关闭会中断流，而中断后 finally 因 alive=false 提前返回，busy 一直没被收掉。
   */
  it('关闭浮窗后回答跑完，重开不会卡在等待响应', async () => {
    let finishStream
    streamMessage.mockImplementation((id, handlers) => new Promise(resolve => {
      finishStream = () => { handlers.onDone(); resolve() }
    }))
    const wrapper = await mountPanel()
    await wrapper.find('.agent-composer-input').setValue('介绍一下采购流程')
    await flushPromises()
    await wrapper.find('.agent-send-btn').trigger('click')
    await flushPromises()

    // 发送中：显示进度提示
    expect(wrapper.find('.agent-float-pending').exists()).toBe(true)

    // 用户关闭浮窗，回答继续在后台跑
    await wrapper.setProps({ open: false })
    await flushPromises()

    // 后台跑完
    finishStream()
    await flushPromises()

    // 重新打开：不该再显示「等待响应」
    await wrapper.setProps({ open: true })
    await flushPromises()
    expect(wrapper.find('.agent-float-pending').exists()).toBe(false)
  })

  /** 关闭后马上重开、回答还在生成：要接着显示进度，不能变成空白也不能停在某一秒。 */
  it('流还在生成时重开浮窗，进度提示继续显示', async () => {
    let finishStream
    streamMessage.mockImplementation((id, handlers) => new Promise(resolve => {
      finishStream = () => { handlers.onDone(); resolve() }
    }))
    const wrapper = await mountPanel()
    await wrapper.find('.agent-composer-input').setValue('讲一下这张看板')
    await flushPromises()
    await wrapper.find('.agent-send-btn').trigger('click')
    await flushPromises()

    await wrapper.setProps({ open: false })
    await flushPromises()
    await wrapper.setProps({ open: true })
    await flushPromises()

    // 流还没结束：进度提示仍在，说明 busy 没被误清
    expect(wrapper.find('.agent-float-pending').exists()).toBe(true)
    finishStream()
    await flushPromises()
    expect(wrapper.find('.agent-float-pending').exists()).toBe(false)
  })
})
