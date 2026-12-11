import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createRouter, createMemoryHistory } from 'vue-router'
import AgentConversationTree from './AgentConversationTree.vue'
import { components } from '../ui'
import { api } from '../../api'

vi.mock('../../api', () => ({ api: vi.fn() }))
vi.mock('../ui/feedback', () => ({
  CdcMessage: { success: vi.fn(), warning: vi.fn(), error: vi.fn() },
  CdcMessageBox: { confirm: vi.fn().mockResolvedValue() }
}))

beforeEach(() => {
  api.mockReset()
  api.mockImplementation(async path => {
    if (path === '/agent/folders') return [{ id: 5, name: '项目A', parentId: null }]
    if (path.startsWith('/agent/conversations?')) {
      return {
        items: [
          { id: 1, title: '项目里的对话', folderId: 5 },
          { id: 2, title: '未分类对话', folderId: null }
        ]
      }
    }
    return {}
  })
})

async function mountTree() {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/agent/chat', component: { template: '<div/>' } }]
  })
  await router.push('/agent/chat')
  await router.isReady()
  const wrapper = mount(AgentConversationTree, {
    global: { plugins: [router], components, stubs: { teleport: true } }
  })
  await flushPromises()
  return wrapper
}

describe('AgentConversationTree', () => {
  it('未分类是虚拟分组，不显示三点菜单', async () => {
    const wrapper = await mountTree()

    // 项目默认折叠，先展开才能看到里面的会话
    await wrapper.find('[aria-label="展开"]').trigger('click')
    await flushPromises()

    const rows = wrapper.findAll('.agent-tree-row')
    expect(rows).toHaveLength(4) // 项目A / 项目里的对话 / 未分类 / 未分类对话
    // 只有真实文件夹和会话有菜单，未分类没有
    expect(wrapper.findAll('.sb-folder-actions')).toHaveLength(3)

    const loose = rows.find(row => row.text().trim() === '未分类')
    expect(loose.find('.sb-folder-actions').exists()).toBe(false)
  })

  /** 浮窗会话要能在树里看到，并按看板 / 通用分组，否则详情页没法统一管理。 */
  it('浮窗会话按 contextKey 分组展示', async () => {
    api.mockImplementation(async path => {
      if (path === '/agent/folders') return []
      if (path.startsWith('/agent/conversations?')) {
        return {
          items: [
            { id: 11, title: '[FLOAT]采购流程分析', contextKey: 'd-12772' },
            { id: 12, title: '[FLOAT]PR转PO字段', contextKey: 'd-12772' },
            { id: 13, title: '[FLOAT]通用对话', contextKey: 'general' },
            { id: 14, title: '普通会话', folderId: null }
          ]
        }
      }
      return {}
    })
    const wrapper = await mountTree()

    const text = wrapper.text()
    expect(text).toContain('浮窗会话 (3)')
    expect(text).toContain('看板 12772')
    expect(text).toContain('通用对话')
    // 浮窗会话标题里的 [FLOAT] 标记不该显示给用户
    expect(text).not.toContain('[FLOAT]')
  })

  /** 浮窗会话归属看板，不该提供「移动到项目」，否则移完还是回到看板分组，纯误导。 */
  it('浮窗会话没有「移动到项目」', async () => {
    api.mockImplementation(async path => {
      if (path === '/agent/folders') return []
      if (path.startsWith('/agent/conversations?')) {
        return { items: [{ id: 21, title: '[FLOAT]看板对话', contextKey: 'd-1' }] }
      }
      return {}
    })
    const wrapper = await mountTree()

    // 展开浮窗分组与看板分组
    const toggles = wrapper.findAll('.sb-folder-toggle')
    for (const toggle of toggles) {
      if (toggle.exists()) await toggle.trigger('click')
    }
    await flushPromises()

    const menu = wrapper.find('.sb-folder-actions')
    if (menu.exists()) {
      expect(menu.text()).not.toContain('移动到项目')
    }
  })
})
