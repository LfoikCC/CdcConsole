import { describe, expect, it, vi, beforeEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'

/**
 * 回归：类型下拉框绑的是 preset，通道判断必须也看 preset。
 * 之前 isCli 判断 form.type，导致选 CodeBuddy CLI 时服务地址框仍然显示。
 */
vi.mock('../../api', () => ({
  api: vi.fn(async (path) => {
    if (path === '/agent/config') return { enabled: true, maxTokens: 2048, timeoutSeconds: 120 }
    if (path === '/agent/models') return []
    return {}
  })
}))

const stubs = {
  CdcInput: { props: ['modelValue'], template: '<input :value="modelValue" class="stub-input"/>' },
  CdcButton: { template: '<button><slot/></button>' },
  CdcSwitch: { template: '<input type="checkbox"/>' },
  CdcInputNumber: { props: ['modelValue'], template: '<input type="number" class="stub-number"/>' }
}

describe('AgentServiceSettings 通道切换', () => {
  let wrapper

  beforeEach(async () => {
    const { default: AgentServiceSettings } = await import('./AgentServiceSettings.vue')
    wrapper = mount(AgentServiceSettings, { global: { stubs } })
    await flushPromises()
    // 进入「添加模型」二级页
    const addBtn = wrapper.findAll('button').find(b => b.text().includes('添加模型'))
    await addBtn.trigger('click')
  })

  function fieldLabels() {
    return wrapper.findAll('.agent-setting-field > span').map(node => node.text())
  }

  it('OpenAI 云端接口显示服务地址与密钥', async () => {
    const labels = fieldLabels()
    expect(labels).toContain('服务地址')
    expect(labels).toContain('API 密钥')
    expect(labels).not.toContain('命令')
  })

  it('选 CodeBuddy CLI 后不再显示服务地址与密钥', async () => {
    await wrapper.find('select.agent-model-select').setValue('cli')
    await flushPromises()
    const labels = fieldLabels()
    expect(labels).not.toContain('服务地址')
    expect(labels).not.toContain('API 密钥')
    expect(labels).toContain('命令')
  })

  it('选本地模型后隐藏密钥但仍保留服务地址', async () => {
    await wrapper.find('select.agent-model-select').setValue('mtplx')
    await flushPromises()
    const labels = fieldLabels()
    expect(labels).toContain('服务地址')
    expect(labels).not.toContain('API 密钥')
  })

  it('输入框不再带示例文案', async () => {
    await wrapper.find('select.agent-model-select').setValue('cli')
    await flushPromises()
    const placeholders = wrapper.findAll('input').map(node => node.attributes('placeholder'))
    expect(placeholders.every(value => value === undefined)).toBe(true)
  })

  it('CLI 下获取模型请求带 type=cli，不会因缺服务地址被后端拒绝', async () => {
    const { api } = await import('../../api')
    await wrapper.find('select.agent-model-select').setValue('cli')
    await flushPromises()
    api.mockClear()

    const discoverBtn = wrapper.find('button.agent-pick-btn')
    await discoverBtn.trigger('click')
    await flushPromises()

    const call = api.mock.calls.find(([path]) => path === '/agent/models/discover')
    expect(call).toBeTruthy()
    const payload = JSON.parse(call[1].body)
    expect(payload.type).toBe('cli')
    expect(payload.baseUrl).toBe('')
  })

  it('云端接口下获取模型仍然带 type=api', async () => {
    const { api } = await import('../../api')
    api.mockClear()
    const discoverBtn = wrapper.find('button.agent-pick-btn')
    await discoverBtn.trigger('click')
    await flushPromises()

    const call = api.mock.calls.find(([path]) => path === '/agent/models/discover')
    expect(JSON.parse(call[1].body).type).toBe('api')
  })
})

describe('模型组合框', () => {
  let wrapper

  beforeEach(async () => {
    const { api } = await import('../../api')
    api.mockClear()
    api.mockImplementation(async (path) => {
      if (path === '/agent/config') return { enabled: true, maxTokens: 0, timeoutSeconds: 120 }
      if (path === '/agent/models') return []
      if (path === '/agent/models/discover') {
        return { models: [{ id: 'qwen2.5:7b' }, { id: 'llama3:8b' }] }
      }
      return {}
    })
    const { default: AgentServiceSettings } = await import('./AgentServiceSettings.vue')
    wrapper = mount(AgentServiceSettings, { global: { stubs } })
    await flushPromises()
    await wrapper.findAll('button').find(b => b.text().includes('添加模型')).trigger('click')
    await wrapper.find('select.agent-model-select').setValue('cli')
    await flushPromises()
  })

  it('不再渲染独立的下拉 select', () => {
    expect(wrapper.findAll('select.agent-model-select').length).toBe(1) // 只剩「类型」
  })

  it('获取列表后展开候选，点选后回填输入框', async () => {
    await wrapper.find('button.agent-pick-btn').trigger('click')
    await flushPromises()
    const menu = wrapper.find('.agent-combo-menu')
    expect(menu.exists()).toBe(true)
    expect(menu.findAll('button').length).toBe(2)

    await menu.findAll('button')[1].trigger('click')
    await flushPromises()
    expect(wrapper.vm.$.setupState.form.model).toBe('llama3:8b')
    expect(wrapper.find('.agent-combo-menu').exists()).toBe(false)
  })

  it('输入关键字过滤候选', async () => {
    await wrapper.find('button.agent-pick-btn').trigger('click')
    await flushPromises()
    wrapper.vm.$.setupState.form.model = 'qwen'
    await flushPromises()
    const items = wrapper.find('.agent-combo-menu').findAll('button')
    expect(items.length).toBe(1)
    expect(items[0].text()).toBe('qwen2.5:7b')
  })
})
