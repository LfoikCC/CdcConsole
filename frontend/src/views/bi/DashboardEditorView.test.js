import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createMemoryHistory, createRouter } from 'vue-router'
import { components } from '../../components/ui'
import { identity } from '../../auth'

vi.mock('../../api', () => ({
  api: vi.fn(),
  allDatasets: vi.fn(async () => [{ id: 7, name: 'Orders', datasetType: 'TABLE', columnCount: 2 }])
}))
vi.mock('../../components/ui/feedback', () => ({
  CdcMessage: { success: vi.fn(), warning: vi.fn(), error: vi.fn() },
  CdcMessageBox: { confirm: vi.fn() }
}))
// echarts 在 jsdom 里没有布局，画不出来；这里只要组件不报错即可
vi.mock('../../chartStyle', () => ({
  createChart: () => ({ setOption: vi.fn(), resize: vi.fn(), dispose: vi.fn(), getDom: () => null }),
  chartStyle: () => ({ color: [], tooltip: {}, legend: {}, grid: { left: 16, right: 16, top: 16, bottom: 16 } }),
  GRID_BOTTOM_WITH_LEGEND: 32,
  GRID_TOP_WITH_LEGEND: 32,
  GRID_SIDE_WITH_LEGEND: 84,
  LEGEND_BOTTOM: 4,
  LEGEND_TOP: 4,
  chartAxis: () => ({})
}))

import { api } from '../../api'
import { CdcMessageBox } from '../../components/ui/feedback'
import CardEditor from '../../components/bi/CardEditor.vue'
import DashboardEditorView from './DashboardEditorView.vue'

let wrapper
/** 单条用例要模拟「已发布」时改这里。 */
let detailOverride = null

const detail = {
  id: 1, name: '销售看板', description: '', status: 'DRAFT', version: 3,
  cards: [
    { id: 101, type: 'bar', title: '按状态汇总', datasetId: 7, x: 0, y: 0, w: 6, h: 8,
      config: { dimensions: [{ column: 'status' }], metrics: [{ column: 'amount', agg: 'SUM', alias: '' }], filters: [], limit: 100 } }
  ]
}

beforeEach(() => {
  detailOverride = null
  identity.user = { role: 'ADMIN' }
  api.mockReset()
  api.mockImplementation(async (path, options) => {
    if (path === '/bi/dashboards/1' && !options?.method) {
      return JSON.parse(JSON.stringify(detailOverride || detail))
    }
    if (path === '/bi/dashboards/1/publish') {
      return { ...(detailOverride || detail), status: 'PUBLISHED', publishedStale: false }
    }
    if (path === '/bi/dashboards/1/unpublish') {
      return { ...(detailOverride || detail), status: 'DRAFT', publishedStale: false }
    }
    if (path === '/bi/dashboards/1/data') {
      return { elapsedMs: 5, cards: [{ cardId: 101, ok: true, columns: ['status', '求和(amount)'], rows: [['已完成', 100]], truncated: false }] }
    }
    if (path === '/datasets/7') return { columns: [{ name: 'status', dataType: 'VARCHAR' }, { name: 'amount', dataType: 'DECIMAL' }] }
    if (path === '/bi/query') return { columns: ['status', '求和(amount)'], rows: [['已完成', 100]], truncated: false, elapsedMs: 3 }
    if (path === '/bi/dashboards/1/cards') {
      const body = JSON.parse(options.body)
      return { version: body.version + 1, cards: body.cards.map((card, index) => ({ ...card, id: 200 + index })) }
    }
    return {}
  })
})

afterEach(() => {
  wrapper?.unmount()
  wrapper = null
})

async function mountEditor() {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/bi/dashboards/:id/edit', component: DashboardEditorView }]
  })
  await router.push('/bi/dashboards/1/edit')
  await router.isReady()
  wrapper = mount(DashboardEditorView, {
    global: { plugins: [router], components, directives: { loading: () => {} } }
  })
  await flushPromises()
  return wrapper
}

describe('DashboardEditorView', () => {
  it('renders the board with its cards and no palette', async () => {
    await mountEditor()
    expect(wrapper.findAll('.bi-card')).toHaveLength(1)
    // 左侧添加卡片栏已移除
    expect(wrapper.find('.bi-palette').exists()).toBe(false)
    expect(wrapper.text()).toContain('新建卡片')
  })

  it('opens the four-column card editor on double click', async () => {
    await mountEditor()
    await wrapper.find('.bi-card-head').trigger('dblclick')
    await flushPromises()

    expect(wrapper.find('.bi-card-editor').exists()).toBe(true)
    expect(wrapper.findAll('.bi-ce-col')).toHaveLength(4)
    // 左栏显示数据集与字段，中间是预览
    expect(wrapper.text()).toContain('Orders')
    expect(wrapper.findAll('.bi-field').map(item => item.text())).toEqual(['status', 'amount'])
  })

  it('edits a card and saves the whole board on 完成', async () => {
    await mountEditor()
    await wrapper.find('.bi-card-head').trigger('dblclick')
    await flushPromises()

    await wrapper.findAll('.bi-field').find(item => item.text() === 'amount').trigger('click')
    await flushPromises()

    const done = wrapper.findAll('.bi-editor-actions button').find(button => button.text().includes('完成'))
    await done.trigger('click')
    await flushPromises()

    const call = api.mock.calls.find(([path, options]) => path === '/bi/dashboards/1/cards' && options?.method === 'PUT')
    expect(call).toBeTruthy()
    const body = JSON.parse(call[1].body)
    expect(body.version).toBe(3)
    expect(body.cards[0].config.metrics).toHaveLength(2)
    // 保存后回到看板视图
    expect(wrapper.find('.bi-card-editor').exists()).toBe(false)
  })

  it('discards card edits when going back without saving', async () => {
    await mountEditor()
    await wrapper.find('.bi-card-head').trigger('dblclick')
    await flushPromises()

    // 加一个指标
    await wrapper.findAll('.bi-field').find(item => item.text() === 'amount').trigger('click')
    await flushPromises()
    expect(wrapper.findComponent(CardEditor).props('card').config.metrics).toHaveLength(2)

    // 返回要二次确认，确认后丢弃改动
    await wrapper.find('button[aria-label="返回看板"]').trigger('click')
    await flushPromises()
    expect(CdcMessageBox.confirm).toHaveBeenCalled()
    expect(wrapper.find('.bi-card-editor').exists()).toBe(false)
    // 没保存就不该把改动带回看板：状态标签也回到「草稿」
    expect(wrapper.text()).not.toContain('有改动')

    await wrapper.find('.bi-card-head').trigger('dblclick')
    await flushPromises()
    expect(wrapper.findComponent(CardEditor).props('card').config.metrics).toHaveLength(1)
  })

  it('undoes and redoes card edits', async () => {
    await mountEditor()
    await wrapper.find('.bi-card-head').trigger('dblclick')
    await flushPromises()

    await wrapper.findAll('.bi-field').find(item => item.text() === 'amount').trigger('click')
    await flushPromises()
    // 撤销栈是防抖压入的，等一拍
    await new Promise(resolve => setTimeout(resolve, 450))
    await flushPromises()

    const metrics = () => wrapper.findComponent(CardEditor).props('card').config.metrics.length
    expect(metrics()).toBe(2)

    await wrapper.find('button[aria-label="撤销"]').trigger('click')
    await flushPromises()
    expect(metrics()).toBe(1)

    await wrapper.find('button[aria-label="恢复"]').trigger('click')
    await flushPromises()
    expect(metrics()).toBe(2)
  })

  it('offers 发布更新 instead of forcing an unpublish', async () => {
    detailOverride = { ...detail, status: 'PUBLISHED', publishedStale: true }
    await mountEditor()

    // 一个标签说清状态，不再并列「已发布 / 待发布」
    expect(wrapper.text()).toContain('已发布 · 有改动')
    expect(wrapper.text()).not.toContain('待发布')

    const publish = wrapper.findAll('.bi-editor-actions button').find(item => item.text().includes('发布更新'))
    expect(publish).toBeTruthy()
    await publish.trigger('click')
    await flushPromises()

    expect(api.mock.calls.some(([path]) => path === '/bi/dashboards/1/publish')).toBe(true)
    expect(wrapper.text()).toContain('已发布')
    expect(wrapper.text()).not.toContain('有改动')
  })

  it('auto-saves the board name after a pause', async () => {
    await mountEditor()

    // 保存按钮已经去掉：改完停手一会儿就自动落库
    expect(wrapper.findAll('.bi-editor-actions button').map(item => item.text()).join('|')).not.toContain('保存')

    const name = wrapper.find('input[aria-label="看板名称"]')
    await name.setValue('销售看板（改名）')
    await name.trigger('blur')
    await flushPromises()

    await new Promise(resolve => setTimeout(resolve, 900))
    await flushPromises()

    const call = api.mock.calls.find(([path, options]) => path === '/bi/dashboards/1' && options?.method === 'PUT')
    expect(call).toBeTruthy()
    expect(JSON.parse(call[1].body).name).toBe('销售看板（改名）')
    expect(wrapper.text()).not.toContain('有改动')
  })

  it('resets the draft back to the published snapshot', async () => {
    detailOverride = { ...detail, status: 'PUBLISHED', publishedStale: true }
    await mountEditor()

    const reset = wrapper.findAll('.bi-editor-actions button').find(item => item.text().includes('重置'))
    expect(reset.attributes('disabled')).toBeUndefined()

    await reset.trigger('click')
    await flushPromises()

    expect(CdcMessageBox.confirm).toHaveBeenCalled()
    expect(api.mock.calls.some(([path, options]) => path === '/bi/dashboards/1/reset' && options?.method === 'POST'))
      .toBe(true)
  })
})
