import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import BiKpi from './BiKpi.vue'

const data = { columns: ['金额'], rows: [[1234.5]] }
const baseCard = { type: 'kpi', config: { metrics: [{ column: 'amount', agg: 'SUM' }] } }

function render(config = {}) {
  return mount(BiKpi, { props: { card: { ...baseCard, config: { ...baseCard.config, ...config } }, data } })
}

describe('BiKpi styles', () => {
  it('keeps the original look when no style keys are set', () => {
    const w = render()
    expect(w.find('.bi-kpi-value').text()).toBe('1,234.5')
    // auto 颜色不写进内联样式，继续继承主题
    expect(w.find('.bi-kpi-value').attributes('style')).not.toContain('color')
    expect(w.find('.bi-kpi-value').attributes('style')).toContain('font-size: 30px')
    expect(w.find('.bi-kpi-label').attributes('style')).toContain('margin-top: 6px')
    // 标签默认在数值下方
    expect(w.find('.bi-kpi').element.children[0].className).toContain('bi-kpi-value')
  })

  it('applies value size, weight and color', () => {
    const w = render({ kpiValueSize: 42, kpiValueWeight: '700', kpiValueColor: '#ff7d00' })
    const style = w.find('.bi-kpi-value').attributes('style')
    expect(style).toContain('font-size: 42px')
    expect(style).toContain('font-weight: 700')
    expect(style).toContain('color: rgb(255, 125, 0)')
  })

  it('applies alignment through the container', () => {
    const w = render({ kpiAlign: 'center' })
    expect(w.find('.bi-kpi').attributes('style')).toContain('align-items: center')
    expect(w.find('.bi-kpi').attributes('style')).toContain('text-align: center')
  })

  it('moves the label above the value and applies its styles', () => {
    const w = render({ kpiLabelPosition: 'top', kpiLabelSize: 14, kpiLabelColor: '#00b42a', kpiLabelGap: 10 })
    const children = w.find('.bi-kpi').element.children
    expect(children[0].className).toContain('bi-kpi-label')
    expect(children[1].className).toContain('bi-kpi-value')
    const labelStyle = w.find('.bi-kpi-label').attributes('style')
    expect(labelStyle).toContain('font-size: 14px')
    expect(labelStyle).toContain('margin-bottom: 10px')
    expect(labelStyle).toContain('color: rgb(0, 180, 42)')
  })

  it('clamps out-of-range style values', () => {
    const w = render({ kpiValueSize: 999, kpiLabelGap: -5 })
    expect(w.find('.bi-kpi-value').attributes('style')).toContain('font-size: 72px')
    expect(w.find('.bi-kpi-label').attributes('style')).toContain('margin-top: 0px')
  })
})
