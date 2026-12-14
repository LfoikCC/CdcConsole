import { beforeEach, describe, expect, it, vi } from 'vitest'

/**
 * 默认落地页是数据分析（/bi/dashboards）。
 *
 * <p>路由里 `/` 的重定向和登录后的跳转必须指向同一个地方，否则「打开系统」和
 * 「登录完」会落到两个页面。这里把三个入口钉住：根路径、登录页、无权限兜底。
 */
vi.mock('./auth', () => ({
  // 守卫会读 identity.offline 判断「后端不可达」与「未登录」，mock 里要一起给出来
  identity: { user: null, checked: false, offline: false },
  checkIdentity: vi.fn(async () => ({ id: 1, username: 'admin', role: 'admin' })),
  can: vi.fn(() => true)
}))
vi.mock('./views/LoginView.vue', () => ({ default: { template: '<div />' } }))
vi.mock('./views/AuditView.vue', () => ({ default: { template: '<div />' } }))
vi.mock('./views/TasksView.vue', () => ({ default: { template: '<div />' } }))
vi.mock('./views/MonitorView.vue', () => ({ default: { template: '<div />' } }))
vi.mock('./views/TaskDetailView.vue', () => ({ default: { template: '<div />' } }))
vi.mock('./views/AlertsView.vue', () => ({ default: { template: '<div />' } }))
vi.mock('./views/SettingsView.vue', () => ({ default: { template: '<div />' } }))
vi.mock('./views/TaskWizardPage.vue', () => ({ default: { template: '<div />' } }))

import router from './router'

describe('路由：默认页', () => {
  beforeEach(async () => {
    await router.replace('/')
    await router.isReady()
  })

  it('根路径落到数据分析', async () => {
    await router.push('/')
    expect(router.currentRoute.value.path).toBe('/bi/dashboards')
  })

  it('已登录访问登录页也回到数据分析', async () => {
    await router.push('/login')
    expect(router.currentRoute.value.path).toBe('/bi/dashboards')
  })

  it('/bi 落到看板列表', async () => {
    await router.push('/bi')
    expect(router.currentRoute.value.path).toBe('/bi/dashboards')
  })
})
