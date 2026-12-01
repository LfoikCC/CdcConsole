import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createRouter, createMemoryHistory } from 'vue-router'
import AgentChatView from './AgentChatView.vue'
import { components } from '../../components/ui'
import { api } from '../../api'

vi.mock('../../api', () => ({ api: vi.fn(), upload: vi.fn() }))
vi.mock('../../components/ui/feedback', () => ({
  CdcMessage: { success: vi.fn(), warning: vi.fn(), error: vi.fn(), info: vi.fn() },
  CdcMessageBox: { confirm: vi.fn().mockResolvedValue() }
}))
import { CdcMessage } from '../../components/ui/feedback'

function encoderStream(frames) {
  const encoder = new TextEncoder()
  return new ReadableStream({
    start(controller) {
      for (const frame of frames) controller.enqueue(encoder.encode(frame))
      controller.close()
    }
  })
}

async function mountView() {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/agent/chat', component: AgentChatView }, { path: '/settings', component: { template: '<div/>' } }]
  })
  await router.push('/agent/chat?c=7')
  await router.isReady()
  const wrapper = mount(AgentChatView, {
    global: { plugins: [router], components, stubs: { teleport: true } }
  })
  await flushPromises()
  return wrapper
}

let storedMessages = []
let searchMode = 'ok'

beforeEach(() => {
  storedMessages = []
  searchMode = 'ok'
  api.mockReset()
  api.mockImplementation(async (path, options) => {
    if (path === '/agent/status') return { configured: true, model: 'test-model', searchConfigured: true }
    if (path.startsWith('/agent/conversations?')) return { items: [{ id: 7, title: '测试对话' }], total: 1 }
    const match = path.match(/^\/agent\/conversations\/(\d+)\/messages$/)
    if (match && options?.method === 'POST') {
      const body = JSON.parse(options.body)
      storedMessages.push({ id: 10, role: 'user', content: body.content, status: 'DONE' })
      const results = searchMode === 'empty' ? []
        : [{ title: '示例网页', url: 'https://example.com', snippet: '摘要', source: 'example.com' }]
      storedMessages.push({
        id: 11, role: 'assistant', content: '你好，世界', status: 'DONE', reasoning: '先想想怎么回答',
        searchJson: body.search && searchMode !== 'unavailable'
          ? JSON.stringify({ query: body.content, results }) : null
      })
      return { userMessageId: 10, assistantId: 11,
        searchUnavailable: body.search && searchMode === 'unavailable' }
    }
    if (match) return { messages: storedMessages }
    if (path === '/agent/conversations' && options?.method === 'POST') return { id: 8, title: '新对话' }
    if (path.endsWith('/messages/11/regenerate')) return { assistantId: 12 }
    if (options?.method === 'DELETE') return null
    return {}
  })
  global.fetch = vi.fn().mockResolvedValue({
    ok: true,
    body: encoderStream([
      'event: reason\ndata: {"text":"先想想"}\n\n',
      'event: reason\ndata: {"text":"怎么回答"}\n\n',
      'event: delta\ndata: {"text":"你好"}\n\n',
      'event: delta\ndata: {"text":"，世界"}\n\n',
      'event: done\ndata: {"messageId":11}\n\n'
    ])
  })
})

describe('AgentChatView', () => {
  it('POST 还没返回时就显示处理中，不让用户对着空白等', async () => {
    let release
    const original = api.getMockImplementation()
    api.mockImplementation(async (path, options) => {
      const match = path.match(/^\/agent\/conversations\/(\d+)\/messages$/)
      if (match && options?.method === 'POST') {
        await new Promise(resolve => { release = resolve })
        return { userMessageId: 10, assistantId: 11 }
      }
      return original(path, options)
    })
    const wrapper = await mountView()
    await wrapper.find('.agent-composer-input').setValue('数据中台')
    await flushPromises()
    await wrapper.find('.agent-send-btn').trigger('click')
    await new Promise(resolve => setTimeout(resolve, 60))
    expect(wrapper.find('.agent-pending').exists()).toBe(true)
    expect(wrapper.find('.agent-pending').text()).toContain('正在搜索资料并连接模型')
    release?.()
    api.mockImplementation(original)
  })

  it('空会话给出引导文案，模型名交给全局顶栏展示', async () => {
    const spy = vi.fn()
    window.addEventListener('cdc-agent-status-change', spy)
    const wrapper = await mountView()
    expect(wrapper.text()).toContain('开始一段对话')
    // 页面内不再重复模型名，改为通知顶栏刷新
    expect(wrapper.text()).not.toContain('test-model')
    expect(spy).toHaveBeenCalled()
    window.removeEventListener('cdc-agent-status-change', spy)
  })

  it('发送消息后流式追加内容', async () => {
    const wrapper = await mountView()
    await wrapper.find('.agent-composer-input').setValue('写个 HTML')
    await wrapper.find('.agent-send-btn').trigger('click')
    await flushPromises()
    await new Promise(resolve => setTimeout(resolve, 80))
    await flushPromises()

    expect(api.mock.calls.some(([path, options]) => path === '/agent/conversations/7/messages' && options?.method === 'POST')).toBe(true)
    expect(global.fetch).toHaveBeenCalledWith('/api/agent/messages/11/stream', expect.objectContaining({ credentials: 'include' }))
    expect(wrapper.text()).toContain('写个 HTML')
    expect(wrapper.text()).toContain('你好')
    expect(wrapper.text()).toContain('已思考')
  })

  it('没有选中会话时直接发送会自动新建会话', async () => {
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [{ path: '/agent/chat', component: AgentChatView }, { path: '/settings', component: { template: '<div/>' } }]
    })
    await router.push('/agent/chat')
    await router.isReady()
    const wrapper = mount(AgentChatView, {
      global: { plugins: [router], components, stubs: { teleport: true } }
    })
    await flushPromises()

    await wrapper.find('.agent-composer-input').setValue('直接发')
    await flushPromises().then(() => flushPromises())
    await wrapper.find('.agent-send-btn').trigger('click')
    await flushPromises()
    await new Promise(resolve => setTimeout(resolve, 80))
    await flushPromises()

    expect(api.mock.calls.some(([path, options]) => path === '/agent/conversations' && options?.method === 'POST')).toBe(true)
    expect(api.mock.calls.some(([path, options]) => path === '/agent/conversations/8/messages' && options?.method === 'POST')).toBe(true)
  })

  it('开启智能搜索后显示网页数并可打开来源浮窗', async () => {
    const wrapper = await mountView()
    await wrapper.find('.agent-search-toggle').trigger('click')
    await wrapper.find('.agent-composer-input').setValue('查一下')
    await flushPromises().then(() => flushPromises())
    await wrapper.find('.agent-send-btn').trigger('click')
    await flushPromises()
    await new Promise(resolve => setTimeout(resolve, 80))
    await flushPromises()

    const post = api.mock.calls.find(([path, options]) => path === '/agent/conversations/7/messages' && options?.method === 'POST')
    expect(JSON.parse(post[1].body).search).toBe(true)

    const chip = wrapper.find('.agent-search-chip')
    expect(chip.exists()).toBe(true)
    expect(chip.text()).toContain('搜索了 1 个网页')
    await chip.trigger('click')
    await flushPromises()
    expect(wrapper.find('.agent-search-drawer').exists()).toBe(true)
    expect(wrapper.text()).toContain('示例网页')
  })

  it('搜索失败时给出轻提示但不显示网页入口', async () => {
    searchMode = 'unavailable'
    const wrapper = await mountView()
    await wrapper.find('.agent-search-toggle').trigger('click')
    await wrapper.find('.agent-composer-input').setValue('查一下')
    await flushPromises().then(() => flushPromises())
    await wrapper.find('.agent-send-btn').trigger('click')
    await flushPromises()
    await new Promise(resolve => setTimeout(resolve, 80))
    await flushPromises()

    expect(CdcMessage.info).toHaveBeenCalledWith('本次未搜到网页，已按模型知识回答')
    expect(wrapper.find('.agent-search-chip').exists()).toBe(false)
    expect(wrapper.text()).toContain('你好，世界')
  })

  it('搜索结果为空时不显示网页入口', async () => {
    searchMode = 'empty'
    const wrapper = await mountView()
    await wrapper.find('.agent-search-toggle').trigger('click')
    await wrapper.find('.agent-composer-input').setValue('查一下')
    await flushPromises().then(() => flushPromises())
    await wrapper.find('.agent-send-btn').trigger('click')
    await flushPromises()
    await new Promise(resolve => setTimeout(resolve, 80))
    await flushPromises()

    expect(wrapper.find('.agent-search-chip').exists()).toBe(false)
  })
})
