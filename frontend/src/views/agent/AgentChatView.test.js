import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createRouter, createMemoryHistory } from 'vue-router'
import AgentChatView from './AgentChatView.vue'
import { components } from '../../components/ui'
import { api } from '../../api'

vi.mock('../../api', () => ({ api: vi.fn() }))
vi.mock('../../components/ui/feedback', () => ({
  CdcMessage: { success: vi.fn(), warning: vi.fn(), error: vi.fn() },
  CdcMessageBox: { confirm: vi.fn().mockResolvedValue() }
}))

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

beforeEach(() => {
  storedMessages = []
  api.mockReset()
  api.mockImplementation(async (path, options) => {
    if (path === '/agent/status') return { configured: true, model: 'test-model' }
    if (path.startsWith('/agent/conversations?')) return { items: [{ id: 7, title: '测试对话' }], total: 1 }
    if (path === '/agent/conversations/7/messages' && options?.method === 'POST') {
      const content = JSON.parse(options.body).content
      storedMessages.push({ id: 10, role: 'user', content, status: 'DONE' })
      storedMessages.push({ id: 11, role: 'assistant', content: '你好，世界', status: 'DONE', reasoning: '先想想怎么回答' })
      return { userMessageId: 10, assistantId: 11 }
    }
    if (path === '/agent/conversations/7/messages') return { messages: storedMessages }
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
  it('空会话给出引导文案', async () => {
    const wrapper = await mountView()
    expect(wrapper.text()).toContain('开始一段对话')
    expect(wrapper.text()).toContain('test-model')
  })

  it('发送消息后流式追加内容', async () => {
    const wrapper = await mountView()
    await wrapper.find('.agent-composer-input').setValue('写个 HTML')
    await wrapper.find('.agent-composer button.cdc-button, .agent-composer button').trigger('click')
    await flushPromises()
    await new Promise(resolve => setTimeout(resolve, 80))
    await flushPromises()

    expect(api.mock.calls.some(([path, options]) => path === '/agent/conversations/7/messages' && options?.method === 'POST')).toBe(true)
    expect(global.fetch).toHaveBeenCalledWith('/api/agent/messages/11/stream', expect.objectContaining({ credentials: 'include' }))
    expect(wrapper.text()).toContain('写个 HTML')
    expect(wrapper.text()).toContain('你好')
    expect(wrapper.text()).toContain('已思考')
  })
})
