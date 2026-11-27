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
})
