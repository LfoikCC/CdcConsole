import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { components } from '../ui'

vi.mock('../../api', () => ({ api: vi.fn() }))

import { api } from '../../api'
import DashboardFilterBar from './DashboardFilterBar.vue'
import FilterWizard from './FilterWizard.vue'
import { blankFilter } from './biFilters'

const datasets = [
  { id: 7, name: 'Orders' },
  { id: 8, name: 'Customers' }
]
const cards = [
  { _k: 'k1', id: 101, type: 'bar', title: '金额趋势', datasetId: 7 },
  { _k: 'k2', id: 102, type: 'table', title: '明细', datasetId: 7 },
  { _k: 'k3', id: 103, type: 'bar', title: '客户', datasetId: 8 }
]

const mounted = []
afterEach(() => {
  mounted.splice(0).forEach(wrapper => wrapper.unmount())
})
beforeEach(() => {
  api.mockReset()
  api.mockImplementation(path => {
    if (path.startsWith('/datasets/8')) {
      // 另一个数据集的字段名不一样：用来验证「没有同名字段」的提示
      return Promise.resolve({
        columns: [
          { name: 'name', dataType: 'VARCHAR' },
          { name: 'amount', dataType: 'DECIMAL(38,10)' }
        ]
      })
    }
    if (path.startsWith('/datasets/')) {
      return Promise.resolve({
        columns: [
          { name: 'customer_name', dataType: 'VARCHAR' },
          { name: 'amount', dataType: 'DECIMAL(38,10)' },
          { name: 'updated_at', dataType: 'TIMESTAMP' }
        ]
      })
    }
    return Promise.resolve({ values: ['张伟', '李娜'], truncated: false })
  })
})

function mountBar(filters) {
  const wrapper = mount(DashboardFilterBar, {
    props: { filters, datasets },
    global: { components, stubs: { teleport: true } }
  })
  mounted.push(wrapper)
  return wrapper
}

function mountWizard(props = {}) {
  const wrapper = mount(FilterWizard, {
    props: { modelValue: true, datasets, cards, ...props },
    global: { components, stubs: { teleport: true } }
  })
  mounted.push(wrapper)
  return wrapper
}

describe('筛选栏', () => {
  it('收起按钮只显示图标和数量，不占「筛选器」三个字', () => {
    const filter = { ...blankFilter('condition'), datasetId: 7, column: 'customer_name', name: '客户' }
    const wrapper = mountBar([filter])
    const toggle = wrapper.find('.bi-filter-toggle')
    expect(toggle.text()).toBe('1')
    expect(toggle.text()).not.toContain('筛选器')
    expect(toggle.attributes('aria-label')).toBe('筛选器')
    // 图标和箭头都还在
    expect(toggle.findAll('svg')).toHaveLength(2)
  })

  it('没有筛选器时给出提示', () => {
    const wrapper = mountBar([])
    expect(wrapper.text()).toContain('还没有筛选器')
    expect(wrapper.text()).toContain('添加筛选')
  })

  it('选择类筛选器：栏上只有下拉，排除和全选在面板里', async () => {
    const filter = { ...blankFilter('select'), datasetId: 7, column: 'customer_name', name: '客户', values: ['张伟'] }
    const wrapper = mountBar([filter])
    await flushPromises()

    expect(wrapper.find('.bi-filter-name').text()).toContain('客户')
    // 候选值来自 /bi/datasets/{id}/values
    expect(api.mock.calls.some(([path]) => path.startsWith('/bi/datasets/7/values'))).toBe(true)
    // 栏上不再有独立的「排除」勾选框，宽度都给了下拉
    expect(wrapper.find('.bi-filter-exclude').exists()).toBe(false)
    expect(wrapper.find('.bi-fv-trigger').text()).toBe('张伟')

    await wrapper.find('.bi-fv-trigger').trigger('click')
    const panel = wrapper.find('.bi-fv-panel')
    expect(panel.exists()).toBe(true)
    expect(panel.text()).toContain('全选')
    expect(panel.text()).toContain('已选 1')

    // 勾选「排除」：面板里改，筛选器上跟着变
    const excludeBox = panel.findAll('.bi-fv-check input')[1]
    await excludeBox.setValue(true)
    const emitted = wrapper.emitted('update:filters').at(-1)[0]
    expect(emitted[0].exclude).toBe(true)
  })

  it('面板里可以全选和清空', async () => {
    const filter = { ...blankFilter('select'), datasetId: 7, column: 'customer_name', name: '客户', values: [] }
    const wrapper = mountBar([filter])
    await flushPromises()
    await wrapper.find('.bi-fv-trigger').trigger('click')

    const panel = wrapper.find('.bi-fv-panel')
    // 候选值两条：张伟、李娜
    expect(panel.findAll('.bi-fv-item')).toHaveLength(2)

    await panel.findAll('.bi-fv-check input')[0].setValue(true)
    expect(wrapper.emitted('update:filters').at(-1)[0][0].values).toEqual(['张伟', '李娜'])

    await panel.findAll('.bi-fv-foot button').find(button => button.text() === '清空').trigger('click')
    expect(wrapper.emitted('update:filters').at(-1)[0][0].values).toEqual([])
  })

  it('条件类筛选器直接输入关键词', async () => {
    const filter = { ...blankFilter('condition'), datasetId: 7, column: 'customer_name', name: '客户' }
    const wrapper = mountBar([filter])

    await wrapper.find('.bi-filter-control input').setValue('张')
    expect(wrapper.emitted('update:filters').at(-1)[0][0].keyword).toBe('张')
  })

  it('日期筛选器在栏上只占一个按钮，点开才能选区间', async () => {
    const filter = { ...blankFilter('date'), datasetId: 7, column: 'updated_at', name: '日期' }
    const wrapper = mountBar([filter])

    // 栏上只有按钮，没有平铺的日期输入（以前快捷文案会被压成「最近 7.」）
    const button = wrapper.find('.bi-filter-date')
    expect(button.exists()).toBe(true)
    expect(button.text()).toContain('全部时间')
    expect(wrapper.find('.bi-date-panel').exists()).toBe(false)

    await button.trigger('click')
    const panel = wrapper.find('.bi-date-panel')
    expect(panel.exists()).toBe(true)

    await panel.findAll('.bi-quick-chip').find(item => item.text() === '今年').trigger('click')
    const updated = wrapper.emitted('update:filters').at(-1)[0][0]
    expect(updated.quick).toBe('thisYear')
    expect(updated.from).toMatch(/^\d{4}-01-01$/)
    expect(updated.to).toMatch(/^\d{4}-12-31$/)
  })

  it('快捷日期区间：栏上直接平铺周期 chips，点一下就换', async () => {
    const filter = {
      ...blankFilter('quick'), datasetId: 7, column: 'updated_at', name: '日期',
      quick: 'last30', options: ['today', 'last7', 'last30']
    }
    const wrapper = mountBar([filter])

    const chips = wrapper.findAll('.bi-filter-quick .bi-quick-chip')
    // 只列勾选过的三个 + 允许清除时的「全部」
    expect(chips.map(item => item.text())).toEqual(['全部', '今天', '最近 7 天', '最近 30 天'])
    expect(chips.find(item => item.text() === '最近 30 天').classes()).toContain('active')

    await chips.find(item => item.text() === '今天').trigger('click')
    const updated = wrapper.emitted('update:filters').at(-1)[0][0]
    expect(updated.quick).toBe('today')
    expect(updated.from).toMatch(/^\d{4}-\d{2}-\d{2}$/)
    expect(updated.from).toBe(updated.to)
  })

  it('不允许清除时没有「全部」，再点一次已选周期也不会清空', async () => {
    const filter = {
      ...blankFilter('quick'), datasetId: 7, column: 'updated_at', name: '日期',
      quick: 'today', options: ['today', 'last7'], clearable: false
    }
    const wrapper = mountBar([filter])

    const chips = wrapper.findAll('.bi-filter-quick .bi-quick-chip')
    expect(chips.map(item => item.text())).toEqual(['今天', '最近 7 天'])

    // 再点一次当前选中的周期：没有清除，所以不产生任何变更
    await chips.find(item => item.text() === '今天').trigger('click')
    expect(wrapper.emitted('update:filters')).toBeUndefined()
  })

  it('不允许清除时，日期弹层不给「清空」', async () => {
    const filter = {
      ...blankFilter('date'), datasetId: 7, column: 'updated_at', name: '日期',
      from: '2026-01-01', to: '2026-01-31', clearable: false
    }
    const wrapper = mountBar([filter])
    await wrapper.find('.bi-filter-date').trigger('click')
    const panel = wrapper.find('.bi-date-panel')
    expect(panel.findAll('button').map(item => item.text())).not.toContain('清空')
  })

  it('删除筛选器会整组回传', async () => {
    const first = { ...blankFilter('select'), datasetId: 7, column: 'a', name: 'A' }
    const second = { ...blankFilter('select'), datasetId: 7, column: 'b', name: 'B' }
    const wrapper = mountBar([first, second])

    await wrapper.findAll('.bi-filter-item')[0].findAll('.bi-filter-x')[1].trigger('click')
    expect(wrapper.emitted('update:filters').at(-1)[0].map(item => item.name)).toEqual(['B'])
  })

  it('可以收起筛选栏', async () => {
    const wrapper = mountBar([{ ...blankFilter('select'), datasetId: 7, column: 'a', name: 'A' }])
    expect(wrapper.find('.bi-filter-item').exists()).toBe(true)

    await wrapper.find('.bi-filter-toggle').trigger('click')
    expect(wrapper.find('.bi-filter-item').exists()).toBe(false)
    // 收起后角标还在，能看出筛了几个
    expect(wrapper.find('.bi-filter-count').text()).toBe('1')
  })
})

describe('查看页的筛选栏（只读可操作）', () => {
  it('不显示添加、编辑、删除，但控件照样能改值', async () => {
    const filter = { ...blankFilter('condition'), datasetId: 7, column: 'customer_name', name: '客户' }
    const wrapper = mount(DashboardFilterBar, {
      props: { filters: [filter], datasets, readonly: true },
      global: { components, stubs: { teleport: true } }
    })
    mounted.push(wrapper)

    expect(wrapper.classes()).toContain('is-readonly')
    expect(wrapper.find('.bi-filter-add').exists()).toBe(false)
    expect(wrapper.find('.bi-filter-x').exists()).toBe(false)
    // 名称不是按钮，点不了「编辑」
    expect(wrapper.find('button.bi-filter-name').exists()).toBe(false)
    expect(wrapper.find('.bi-filter-name.is-static').text()).toBe('客户')

    // 控件还在，改值会通知父级重取
    await wrapper.find('.bi-filter-control input').setValue('张')
    expect(wrapper.emitted('update:filters').at(-1)[0][0].keyword).toBe('张')
  })

  it('筛选器多到换行时全部渲染，不会被丢掉', () => {
    const many = Array.from({ length: 8 }, (_, index) => ({
      ...blankFilter('condition'), datasetId: 7, column: `col_${index}`, name: `条件${index}`
    }))
    const wrapper = mount(DashboardFilterBar, {
      props: { filters: many, datasets, readonly: true },
      global: { components, stubs: { teleport: true } }
    })
    mounted.push(wrapper)
    expect(wrapper.findAll('.bi-filter-item')).toHaveLength(8)
  })
})

describe('新建筛选器向导', () => {
  it('第一步是类型宫格，选完进属性配置', async () => {
    const wrapper = mountWizard()
    const types = wrapper.findAll('.bi-filter-type')
    expect(types.map(item => item.text()))
      .toEqual(['选择', '条件', '范围', '日期', '快捷日期区间', '组合条件'])

    await types.find(item => item.text() === '范围').trigger('click')
    expect(wrapper.find('.bi-fw2').text()).toContain('比较方式')
  })

  it('日期类型的属性配置里不再有快捷 chips，周期只在默认值里出现一次', async () => {
    const wrapper = mountWizard()
    await wrapper.findAll('.bi-filter-type').find(item => item.text() === '日期').trigger('click')
    await flushPromises()

    const main = wrapper.find('.bi-fw2-main')
    // 以前这里有一排「今天/昨天/最近 7 天…」的 chips，和默认值里的动态日期列表重复
    expect(main.findAll('.bi-quick-chip')).toHaveLength(0)
    expect(main.text()).toContain('区间')
    // 默认值下拉提供「动态日期」
    const selects = wrapper.findAll('.bi-fw2 .select-trigger')
    await selects[selects.length - 1].trigger('click')
    const labels = wrapper.findAll('.select-popover [role="option"]').map(item => item.text())
    expect(labels).toEqual(['未设置', '固定值', '动态日期'])
  })

  it('快捷日期区间：可选项是勾选式，默认值只能从勾选项里挑', async () => {
    const wrapper = mountWizard()
    await wrapper.findAll('.bi-filter-type').find(item => item.text() === '快捷日期区间').trigger('click')
    await flushPromises()

    const main = wrapper.find('.bi-fw2-main')
    expect(main.text()).toContain('可选项')
    expect(main.text()).toContain('允许清除')
    // 新建时全部周期都勾上
    const checks = main.findAll('.bi-quick-check')
    expect(checks).toHaveLength(8)

    // 取消「今年」：可选周期少一个，默认值也不能再选它
    await checks.find(item => item.text() === '今年').find('input').setValue(false)
    const draft = wrapper.vm.draft
    expect(draft.options).not.toContain('thisYear')
    expect(draft.options).toHaveLength(7)

    // 默认值下拉只有「未设置 / 指定周期」，没有「固定值」
    const selects = wrapper.findAll('.bi-fw2 .select-trigger')
    await selects[selects.length - 1].trigger('click')
    const labels = wrapper.findAll('.select-popover [role="option"]').map(item => item.text())
    expect(labels).toEqual(['未设置', '指定周期'])
  })

  it('第二步就能选关联字段，第三步默认关联同名字段', async () => {
    const wrapper = mountWizard()
    await wrapper.findAll('.bi-filter-type').find(item => item.text() === '条件').trigger('click')

    // 第二步：数据集 + 关联字段两个下拉
    const selects = wrapper.findAll('.bi-fw2-top .select-trigger')
    expect(selects).toHaveLength(2)
    await selects[0].trigger('click')
    await wrapper.findAll('.select-popover [role="option"]').find(item => item.text() === 'Orders').trigger('click')
    await flushPromises()
    await wrapper.findAll('.bi-fw2-top .select-trigger')[1].trigger('click')
    await wrapper.findAll('.select-popover [role="option"]')
      .find(item => item.text().includes('customer_name')).trigger('click')
    await flushPromises()

    await wrapper.find('input[placeholder="留空则不过滤"]').setValue('张')
    await wrapper.findAll('button').find(item => item.text() === '下一步').trigger('click')
    await flushPromises()

    // 第三步：左边卡片（自动关联默认开着），右边按数据集列出字段
    expect(wrapper.find('.bi-fw3').exists()).toBe(true)
    expect(wrapper.text()).toContain('选择目标卡片')
    expect(wrapper.text()).toContain('默认关联同名字段')

    await wrapper.findAll('button').find(item => item.text() === '完成').trigger('click')

    const submitted = wrapper.emitted('submit').at(-1)[0]
    expect(submitted.type).toBe('condition')
    expect(submitted.datasetId).toBe(7)
    expect(submitted.column).toBe('customer_name')
    expect(submitted.keyword).toBe('张')
    // 自动关联默认开着：作用于联动数据集的全部卡片
    expect(submitted.scope).toBe('dataset')
    // 自己的数据集按同名字段链上
    expect(submitted.links).toEqual([{ datasetId: 7, column: 'customer_name' }])
  })

  it('关掉自动关联后只作用于勾选的卡片', async () => {
    const wrapper = mountWizard()
    await wrapper.findAll('.bi-filter-type').find(item => item.text() === '选择').trigger('click')
    await wrapper.findAll('.bi-fw2-top .select-trigger')[0].trigger('click')
    await wrapper.findAll('.select-popover [role="option"]').find(item => item.text() === 'Orders').trigger('click')
    await flushPromises()
    await wrapper.findAll('.bi-fw2-top .select-trigger')[1].trigger('click')
    await wrapper.findAll('.select-popover [role="option"]')
      .find(item => item.text().includes('customer_name')).trigger('click')
    await flushPromises()

    await wrapper.findAll('button').find(item => item.text() === '下一步').trigger('click')

    // 关掉自动关联：默认全选，再取消一张
    await wrapper.find('.bi-fw3-foot input[type="checkbox"]').setValue(false)
    await wrapper.findAll('.bi-fw3-item').find(item => item.text().includes('明细'))
      .find('input').setValue(false)
    await wrapper.findAll('button').find(item => item.text() === '完成').trigger('click')

    const submitted = wrapper.emitted('submit').at(-1)[0]
    expect(submitted.scope).toBe('cards')
    expect(submitted.cardIds).toEqual([101, 103])
  })

  it('第三步列出所有数据集的卡片，并各自默认同名字段', async () => {
    const wrapper = mountWizard()
    await wrapper.findAll('.bi-filter-type').find(item => item.text() === '选择').trigger('click')
    await wrapper.findAll('.bi-fw2-top .select-trigger')[0].trigger('click')
    await wrapper.findAll('.select-popover [role="option"]').find(item => item.text() === 'Orders').trigger('click')
    await flushPromises()
    await wrapper.findAll('.bi-fw2-top .select-trigger')[1].trigger('click')
    await wrapper.findAll('.select-popover [role="option"]')
      .find(item => item.text().includes('customer_name')).trigger('click')
    await flushPromises()
    await wrapper.findAll('button').find(item => item.text() === '下一步').trigger('click')
    await flushPromises()

    // 两个数据集的卡片都在，按数据集分组
    const groups = wrapper.findAll('.bi-fw3-group').map(item => item.text())
    expect(groups.join('|')).toContain('Orders')
    expect(groups.join('|')).toContain('Customers')

    // 目标数据集都出现了，Customers 没有 customer_name 字段 → 提示没有同名字段
    const body = wrapper.find('.bi-fw3').text()
    expect(body).toContain('没有同名字段')
  })

  it('编辑已有筛选器直接停在属性配置', async () => {
    const filter = { ...blankFilter('range'), datasetId: 7, column: 'amount', name: '金额', valueOp: '>', from: '100' }
    const wrapper = mountWizard({ filter })
    await flushPromises()

    expect(wrapper.find('.bi-filter-types').exists()).toBe(false)
    expect(wrapper.find('.bi-fw2').text()).toContain('比较方式')
  })

  it('默认值选固定值后随筛选器一起提交', async () => {
    const filter = {
      ...blankFilter('condition'), datasetId: 7, column: 'customer_name', name: '客户'
    }
    const wrapper = mountWizard({ filter })
    await flushPromises()

    // 默认值默认是「未设置」
    expect(wrapper.find('.bi-fw2').text()).toContain('默认值')
    const selects = wrapper.findAll('.bi-fw2 .select-trigger')
    await selects[selects.length - 1].trigger('click')
    await wrapper.findAll('.select-popover [role="option"]').find(item => item.text() === '固定值').trigger('click')
    await flushPromises()

    await wrapper.find('input[placeholder="留空表示默认不过滤"]').setValue('张')

    await wrapper.findAll('button').find(item => item.text() === '下一步').trigger('click')
    await wrapper.findAll('button').find(item => item.text() === '完成').trigger('click')

    const submitted = wrapper.emitted('submit').at(-1)[0]
    expect(submitted.defaults.enabled).toBe(true)
    expect(submitted.defaults.keyword).toBe('张')
    // 默认值同时写进当前值，筛选栏首屏和编辑器预览才看得到
    expect(submitted.keyword).toBe('张')
  })

  it('没选关联字段就过不了第二步', async () => {
    const wrapper = mountWizard()
    await wrapper.findAll('.bi-filter-type').find(item => item.text() === '条件').trigger('click')
    await wrapper.findAll('.bi-fw2-top .select-trigger')[0].trigger('click')
    await wrapper.findAll('.select-popover [role="option"]').find(item => item.text() === 'Orders').trigger('click')
    await flushPromises()

    // 只选了数据集、没选字段：下一步禁用
    const next = wrapper.findAll('button').find(item => item.text() === '下一步')
    expect(next.attributes('disabled')).toBeDefined()
  })

  it('右侧字段内容面板高度封顶，列表自己滚', async () => {
    const filter = { ...blankFilter('date'), datasetId: 7, column: 'updated_at', name: '日期' }
    const wrapper = mountWizard({ filter })
    await flushPromises()

    const side = wrapper.find('.bi-fw2-side')
    expect(side.exists()).toBe(true)
    // 面板本身不撑高：内容再多也只是内部列表滚动
    expect(side.element.style.maxHeight).toBe('')
    const body = side.find('.bi-fw-side-body')
    expect(body.exists()).toBe(true)
  })
})
