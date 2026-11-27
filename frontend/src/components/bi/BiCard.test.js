import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import BiCard from './BiCard.vue'
import { components } from '../ui'

const card = { type: 'table', title: '明细', datasetId: 7, config: { pagination: true, pageSize: 50 } }

function mountCard(extra = {}) {
  return mount(BiCard, {
    props: { card, editable: true, data: { columns: ['名称'], rows: [['行0']] }, ...extra },
    global: { components }
  })
}

describe('BiCard', () => {
  it('opens the editor only when the draggable header is double-clicked', async () => {
    const wrapper = mountCard()

    // 正文里有分页、滚动，连点两下不该把编辑器弹出来
    await wrapper.find('.bi-card-body').trigger('dblclick')
    expect(wrapper.emitted('open')).toBeUndefined()

    await wrapper.find('.bi-card-head').trigger('dblclick')
    expect(wrapper.emitted('open')).toHaveLength(1)
  })

  it('starts dragging from the header only', async () => {
    const wrapper = mountCard()

    await wrapper.find('.bi-card-body').trigger('pointerdown', { button: 0 })
    expect(wrapper.emitted('drag-start')).toBeUndefined()

    await wrapper.find('.bi-card-head').trigger('pointerdown', { button: 0 })
    expect(wrapper.emitted('drag-start')).toHaveLength(1)
  })

  it('只读页不提示拖动、也不响应双击', async () => {
    const wrapper = mountCard({ editable: false })

    // 发布页的标题栏只显示卡片名，不出现「拖动调整位置，双击编辑」
    expect(wrapper.find('.bi-card-head').attributes('title')).toBe('明细')
    await wrapper.find('.bi-card-head').trigger('dblclick')
    expect(wrapper.emitted('open')).toBeUndefined()
  })
})
