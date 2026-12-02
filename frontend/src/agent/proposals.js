import { api } from '../api'

/** 提案类型 → 中文标签。 */
export const KIND_LABELS = {
  DASHBOARD_ADD_CARD: '新增卡片',
  DASHBOARD_UPDATE_CARD: '修改卡片',
  DASHBOARD_CREATE: '新建看板',
  FLOW_CREATE: '新建数据流',
  FLOW_UPDATE: '修改数据流'
}

/** 提案状态 → 中文标签。 */
export const STATUS_LABELS = {
  PENDING: '待确认',
  EXECUTING: '执行中',
  CONFIRMED: '已执行',
  REJECTED: '已放弃',
  EXPIRED: '已过期',
  FAILED: '执行失败'
}

export function kindLabel(kind) {
  return KIND_LABELS[kind] || '方案'
}

export function statusLabel(status) {
  return STATUS_LABELS[status] || status
}

export function listProposals(conversationId) {
  return api(`/agent/proposals?conversationId=${encodeURIComponent(conversationId)}`)
}

export function confirmProposal(id) {
  return api(`/agent/proposals/${id}/confirm`, { method: 'POST', body: '{}' })
}

export function rejectProposal(id) {
  return api(`/agent/proposals/${id}/reject`, { method: 'POST', body: '{}' })
}
