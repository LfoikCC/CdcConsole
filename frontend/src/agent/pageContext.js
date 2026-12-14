import { reactive } from 'vue'

/**
 * 当前页面的智能体上下文：看板视图 / 数据流编辑页加载后写入，浮窗订阅并随消息发给后端。
 *
 * <p>两类上下文互斥：看板用 dashboardId，ETL 编辑页用 flowId。
 */
export const pageContext = reactive({
  dashboardId: null,
  flowId: null,
  mode: null,      // view = 发布页，edit = 草稿页 / 编辑页
  title: '',
  cards: []
})

export function setDashboardContext(ctx) {
  Object.assign(pageContext, {
    dashboardId: ctx.dashboardId ?? null,
    flowId: null,
    mode: ctx.mode ?? null,
    title: ctx.title || '',
    cards: Array.isArray(ctx.cards) ? ctx.cards : []
  })
}

/** 数据流编辑页：让智能体知道当前正在改哪条 ETL。 */
export function setFlowContext(ctx) {
  Object.assign(pageContext, {
    dashboardId: null,
    flowId: ctx.flowId ?? null,
    mode: 'edit',
    title: ctx.title || '',
    cards: []
  })
}

export function clearDashboardContext() {
  Object.assign(pageContext, { dashboardId: null, flowId: null, mode: null, title: '', cards: [] })
}

/** 发给后端的紧凑 context；没有任何上下文时返回 null。 */
export function currentContext() {
  if (pageContext.dashboardId != null) {
    return { dashboardId: pageContext.dashboardId, mode: pageContext.mode }
  }
  if (pageContext.flowId != null) {
    return { flowId: pageContext.flowId, mode: pageContext.mode }
  }
  return null
}
