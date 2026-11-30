import { describe, expect, it } from 'vitest'
import { pageContext, setDashboardContext, clearDashboardContext, currentContext } from './pageContext'

describe('页面上下文', () => {
  it('写入看板上下文并可被读取', () => {
    setDashboardContext({ dashboardId: 7, mode: 'view', title: '销售看板', cards: [{ id: 1 }] })
    expect(pageContext.dashboardId).toBe(7)
    expect(pageContext.title).toBe('销售看板')
    expect(currentContext()).toEqual({ dashboardId: 7, mode: 'view' })
  })

  it('清理后不再带 context', () => {
    setDashboardContext({ dashboardId: 7, mode: 'edit' })
    clearDashboardContext()
    expect(currentContext()).toBe(null)
    expect(pageContext.cards).toEqual([])
  })
})
