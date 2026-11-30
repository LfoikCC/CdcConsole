import { reactive } from 'vue'

/** 当前页面的智能体上下文：看板视图加载后写入，浮窗订阅并随消息发给后端。 */
export const pageContext = reactive({
  dashboardId: null,
  mode: null,      // view = 发布页，edit = 草稿页
  title: '',
  cards: []
})

export function setDashboardContext(ctx) {
  Object.assign(pageContext, {
    dashboardId: ctx.dashboardId ?? null,
    mode: ctx.mode ?? null,
    title: ctx.title || '',
    cards: Array.isArray(ctx.cards) ? ctx.cards : []
  })
}

export function clearDashboardContext() {
  Object.assign(pageContext, { dashboardId: null, mode: null, title: '', cards: [] })
}

/** 发给后端的紧凑 context；没有看板时返回 null。 */
export function currentContext() {
  if (pageContext.dashboardId == null) return null
  return { dashboardId: pageContext.dashboardId, mode: pageContext.mode }
}
