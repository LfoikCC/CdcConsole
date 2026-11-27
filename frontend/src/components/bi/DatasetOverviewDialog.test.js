import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { components } from '../ui'
import DatasetOverviewDialog from './DatasetOverviewDialog.vue'

vi.mock('../../api', () => ({ api: vi.fn() }))

import { api } from '../../api'

function mountDialog(props = {}) {
  return mount(DatasetOverviewDialog, {
    props: { modelValue: true, datasetId: 7, ...props },
    global: { components, stubs: { teleport: true } }
  })
}

describe('DatasetOverviewDialog', () => {
  beforeEach(() => {
    api.mockReset()
    api.mockImplementation(async path => {
      if (path.startsWith('/accounts')) {
        return { items: [{ id: 3, accountType: 'STARROCKS' }] }
      }
      if (path === '/datasets/7') {
        return {
          id: 7, name: '销售明细', datasetType: 'TABLE', accountId: 3,
          rowCount: 12345, columnCount: 2, description: '客户销售组合分析',
          createdAt: '2026-10-29T13:33:22', updatedAt: '2026-11-24T09:32:55'
        }
      }
      if (path === '/datasets/7/rows?offset=0&limit=30') {
        return {
          columns: [{ name: '统计日期', dataType: 'DATE' }, { name: '金额', dataType: 'DECIMAL' }],
          rows: [['2024-01-01', 100]], total: 12345
        }
      }
      return {}
    })
  })

  it('shows metadata and a 30-row preview', async () => {
    const wrapper = mountDialog()
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('数据集概览')
    expect(text).toContain('销售明细')
    expect(text).toContain('客户销售组合分析')
    expect(text).toContain('最多可预览 30 行数据')
    expect(wrapper.findAll('.dv-table tbody tr')).toHaveLength(1)
    expect(text).toContain('2024-01-01')
  })

  it('does not request anything while closed', async () => {
    mountDialog({ modelValue: false })
    await flushPromises()
    expect(api).not.toHaveBeenCalled()
  })
})
