import { describe, expect, it, vi, beforeEach } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createMemoryHistory, createRouter } from 'vue-router'
import { components } from '../../components/ui'
import { identity } from '../../auth'

vi.mock('../../api', () => ({
  api: vi.fn(),
  allDatasets: vi.fn(async () => [])
}))
vi.mock('../../components/ui/feedback', () => ({
  CdcMessage: { success: vi.fn(), warning: vi.fn(), error: vi.fn() },
  CdcMessageBox: { confirm: vi.fn() }
}))

import { api } from '../../api'
import DatasetsView from './DatasetsView.vue'

const folders = [
  { id: 9, name: '业务域', parentId: null },
  { id: 10, name: '销售', parentId: 9 },
  { id: 11, name: '生产', parentId: null }
]

const archived = {
  id: 1, name: '订单', description: '订单明细', datasetType: 'TABLE', accountId: 2,
  databaseName: 'DWH', tableName: 'orders', rowCount: 0, columnCount: 3,
  status: 'READY', updatedAt: '2026-11-06T10:00:00+08:00', folderId: 10
}
const rootItem = { ...archived, id: 2, name: '根目录数据', datasetType: 'EXCEL', folderId: null }

let wrapper
let router

const query = path => new URL(`http://x${path}`).searchParams

async function mountView(path = '/prep/datasets?folder=9') {
  router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/prep/datasets', component: DatasetsView },
    { path: '/prep/datasets/new', component: { template: '<div/>' } },
    { path: '/prep/datasets/:id', component: { template: '<div/>' } }
  ] })
  router.push(path)
  await router.isReady()
  wrapper = mount(DatasetsView, {
    global: { components, plugins: [router], stubs: { teleport: true } }
  })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  identity.user = { role: 'ADMIN' }
  api.mockReset()
  // 模拟后端：根目录只回未归档的，目录回子树，搜索按名字过滤
  api.mockImplementation(async path => {
    if (path === '/datasets/folders') return folders
    if (path.startsWith('/datasets/summary')) {
      return { all: 1, DB: 1, EXCEL: 0, EXTRACT: 0 }
    }
    if (path.startsWith('/datasets?')) {
      const params = query(path)
      const folder = params.get('folder')
      const keyword = (params.get('q') || '').toLowerCase()
      let items = folder === '9' ? [archived] : folder === 'all' ? [archived, rootItem] : [rootItem]
      if (keyword) items = items.filter(item => item.name.toLowerCase().includes(keyword))
      return { items, total: items.length, page: 0, size: 50 }
    }
    return {}
  })
})

describe('DatasetsView 文件夹', () => {
  it('loads one page of the selected folder and shows the path', async () => {
    await mountView()

    expect(wrapper.find('.page-header').exists()).toBe(false)
    const crumbs = wrapper.findAll('.ds-crumb').map(node => node.text())
    expect(crumbs).toEqual(['根目录', '业务域'])
    expect(wrapper.find('.ds-crumb.is-current').text()).toBe('业务域')
    expect(wrapper.findAll('.ds-subfolder').map(node => node.text())).toEqual(['销售'])

    const requests = api.mock.calls.map(([path]) => String(path))
    expect(requests).toContain('/datasets?page=0&size=50&folder=9')
    expect(requests).toContain('/datasets/summary?folder=9')
    // 行内标出数据集实际所在目录
    expect(wrapper.find('.folder-tag').text()).toContain('销售')
  })

  it('shows only root datasets at the root and no breadcrumb', async () => {
    await mountView('/prep/datasets')

    expect(wrapper.find('.page-header').exists()).toBe(false)
    expect(wrapper.find('.ds-crumbs').exists()).toBe(false)
    expect(api.mock.calls.some(([path]) => path === '/datasets?page=0&size=50')).toBe(true)
    expect(wrapper.findAll('.task-table tbody tr')).toHaveLength(1)
    expect(wrapper.text()).toContain('根目录数据')
  })

  it('searches archived datasets from the root', async () => {
    await mountView('/prep/datasets')
    expect(wrapper.findAll('.task-table tbody tr')).toHaveLength(1)

    await wrapper.find('.search-box input').setValue('订单')
    await new Promise(resolve => setTimeout(resolve, 320))
    await flushPromises()

    const requests = api.mock.calls.map(([path]) => String(path))
    expect(requests.some(path => path.includes('folder=all') && path.includes('q='))).toBe(true)

    // 归档在「销售」里的那条被搜出来了，并标出所在目录
    const rows = wrapper.findAll('.task-table tbody tr')
    expect(rows).toHaveLength(1)
    expect(rows[0].text()).toContain('订单')
    expect(rows[0].text()).toContain('销售')
  })

  it('creates a dataset inside the current folder', async () => {
    await mountView()
    await wrapper.findAll('.console-btn').find(node => node.text().includes('新建数据集')).trigger('click')
    await flushPromises()
    expect(router.currentRoute.value.fullPath).toBe('/prep/datasets/new?folder=9')
  })

  it('moves a dataset to another folder', async () => {
    await mountView()

    await wrapper.find('.row-actions .menu-trigger').trigger('click')
    await flushPromises()
    await wrapper.findAll('[role="menu"] button').find(node => node.text() === '移动到文件夹').trigger('click')
    await flushPromises()
    expect(wrapper.find('.modal-title').text()).toContain('移动到文件夹')

    // 默认选中数据集当前所在目录，改成根目录再提交
    await wrapper.find('.modal-body .select-trigger').trigger('click')
    await flushPromises()
    await wrapper.findAll('[role="option"]').find(node => node.text().includes('根目录')).trigger('click')
    await flushPromises()
    await wrapper.findAll('.modal-foot button').find(node => node.text() === '移动').trigger('click')
    await flushPromises()

    const call = api.mock.calls.find(([path]) => path === '/datasets/1/folder')
    expect(call).toBeTruthy()
    expect(call[1]).toMatchObject({ method: 'PATCH' })
    expect(JSON.parse(call[1].body)).toEqual({ folderId: null })
  })
})
