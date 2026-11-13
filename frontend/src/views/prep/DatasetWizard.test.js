import { describe, expect, it, vi, beforeEach } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createMemoryHistory, createRouter } from 'vue-router'
import { components, CdcSelect } from '../../components/ui'

vi.mock('../../api', () => ({ api: vi.fn(), upload: vi.fn() }))

import { api, upload } from '../../api'
import DatasetWizard from './DatasetWizard.vue'
import SqlEditorDialog from '../../components/dev/SqlEditorDialog.vue'

const parsed = {
  token: '11111111-1111-1111-1111-111111111111',
  fileName: '发货计划.xlsx',
  sizeBytes: 2048,
  sheets: [{ index: 0, name: 'Sheet1', rowCount: 3, headerRow: 1,
    columns: [{ name: '客户编码', type: 'VARCHAR' }], sampleRows: [] }]
}

const inspected = {
  sheetIndex: 0, headerRow: 1, startColumn: 0, endColumn: 3, rowCount: 3,
  columns: [
    { name: '客户编码', type: 'VARCHAR', originalName: '客户编码' },
    { name: '客户名称', type: 'VARCHAR', originalName: '客户名称' },
    { name: '金额', type: 'DECIMAL(38,10)', originalName: '金额' }
  ],
  sampleRows: [['1000', '甲公司', '120'], ['1001', '乙公司', '80']]
}

let wrapper

async function mountWizard() {
  const router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/prep/datasets/new', component: DatasetWizard },
    { path: '/prep/datasets', component: { template: '<div/>' } }
  ] })
  router.push('/prep/datasets/new')
  await router.isReady()
  wrapper = mount(DatasetWizard, { global: { components, plugins: [router] } })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  api.mockReset()
  upload.mockReset()
  api.mockImplementation(async path => {
    if (path === '/accounts?size=500') return { items: [] }
    if (path === '/datasets/excel/inspect') return inspected
    if (path === '/datasets/excel') return { id: 42 }
    return {}
  })
  upload.mockResolvedValue(parsed)
})

describe('DatasetWizard 本地文件', () => {
  it('names the file source 本地文件', async () => {
    await mountWizard()
    const sources = wrapper.findAll('.source-card').map(item => item.text())
    expect(sources.some(text => text.includes('本地文件'))).toBe(true)
    expect(sources.some(text => text.includes('Excel 文件'))).toBe(false)
  })

  it('configures fields in a grid with editable names, types and preview rows', async () => {
    await mountWizard()
    await wrapper.findAll('.source-card').find(item => item.text().includes('本地文件')).trigger('click')
    await wrapper.findAll('.modal-foot button, .wizard-footer button').find(item => item.text().includes('下一步')).trigger('click')
    await flushPromises()

    const input = wrapper.find('input[type=file]')
    const file = new File(['x'], '发货计划.xlsx', { type: 'application/vnd.ms-excel' })
    Object.defineProperty(input.element, 'files', { value: [file], configurable: true })
    await input.trigger('change')
    await flushPromises()

    // 表头行、列范围、去重主键都在同一屏
    expect(wrapper.text()).toContain('设置表头')
    expect(wrapper.text()).toContain('选取列数据')
    expect(wrapper.text()).toContain('去重主键')
    expect(api.mock.calls.some(([path]) => path === '/datasets/excel/inspect')).toBe(true)

    // 列名直接输入，类型跟着列走，下面就是数据预览
    const names = wrapper.findAll('.field-name').map(item => item.element.value)
    expect(names).toEqual(['客户编码', '客户名称', '金额'])
    expect(wrapper.findAll('.field-type')).toHaveLength(3)
    // 类型列只显示数据库类型本身，不带「文本 / 小数」这类中文前缀
    expect(wrapper.findAll('.field-type .select-trigger').map(item => item.text()))
      .toEqual(['VARCHAR', 'VARCHAR', 'DECIMAL(38,10)'])
    expect(wrapper.findAll('.field-grid tbody tr')).toHaveLength(2)
    expect(wrapper.text()).toContain('甲公司')
    // 列宽固定 150，表格按列数撑开：不然列一多就会被压成一条条细缝
    expect(wrapper.find('.field-grid').attributes('style')).toContain('width: 492px')

    // 改别名后进下一步，提交的是别名 + 原始字段名
    await wrapper.findAll('.field-name')[2].setValue('开票金额')
    await wrapper.findAll('.wizard-footer button').find(item => item.text().includes('下一步')).trigger('click')
    await flushPromises()
    await wrapper.find('.wizard-section input').setValue('发货计划')
    await wrapper.findAll('.wizard-footer button').find(item => item.text().includes('创建数据集')).trigger('click')
    await flushPromises()

    const create = api.mock.calls.find(([path]) => path === '/datasets/excel')
    const body = JSON.parse(create[1].body)
    expect(body.headerRow).toBe(1)
    expect(body.columns[2]).toEqual({ name: '开票金额', type: 'DECIMAL(38,10)', originalName: '金额' })
  })

  it('shows null for sample values the chosen type cannot hold', async () => {
    await mountWizard()
    await wrapper.findAll('.source-card').find(item => item.text().includes('本地文件')).trigger('click')
    await wrapper.findAll('.wizard-footer button').find(item => item.text().includes('下一步')).trigger('click')
    await flushPromises()

    const input = wrapper.find('input[type=file]')
    const file = new File(['x'], '发货计划.xlsx', { type: 'application/vnd.ms-excel' })
    Object.defineProperty(input.element, 'files', { value: [file], configurable: true })
    await input.trigger('change')
    await flushPromises()

    // 样例行本来是「1000 / 甲公司 / 120」
    const types = wrapper.findAllComponents(CdcSelect).filter(node => node.classes().includes('field-type'))
    expect(types).toHaveLength(3)
    // 把「客户编码」改成 BIGINT：数字能转，还是原值
    await types[0].vm.$emit('update:modelValue', 'BIGINT')
    let cells = wrapper.findAll('.field-grid tbody tr').map(row => row.findAll('td').map(td => td.text()))
    expect(cells[0][1]).toBe('1000')

    // 「客户名称」改成 BIGINT：文本转不了，预览要显示 NULL，而不是继续显示甲公司
    await types[1].vm.$emit('update:modelValue', 'BIGINT')
    cells = wrapper.findAll('.field-grid tbody tr').map(row => row.findAll('td').map(td => td.text()))
    expect(cells[0][2]).toBe('NULL')
    expect(cells[1][2]).toBe('NULL')
    expect(wrapper.text()).not.toContain('甲公司')
    // 转不了的值导入时会报错，这里先提示出来
    expect(wrapper.find('.config-warn').text()).toContain('2 个样例值无法转换')

    // 换回 VARCHAR 又恢复原文
    await types[1].vm.$emit('update:modelValue', 'VARCHAR')
    cells = wrapper.findAll('.field-grid tbody tr').map(row => row.findAll('td').map(td => td.text()))
    expect(cells[0][2]).toBe('甲公司')
    expect(wrapper.find('.config-warn').exists()).toBe(false)
  })
})

describe('DatasetWizard 数据库', () => {
  const dbInspected = {
    columns: [
      { name: 'ORDER_ID', originalName: 'ORDER_ID', dataType: 'BIGINT', comment: '订单号' },
      { name: 'AMOUNT', originalName: 'AMOUNT', dataType: 'DECIMAL(38,10)', comment: '订单金额' }
    ],
    sampleRows: [['A001', 120.5], ['A002', 80]]
  }

  function mockDb(preview = dbInspected) {
    api.mockImplementation(async path => {
      if (path === '/accounts?size=500') {
        return { items: [{ id: 1, name: '只读 StarRocks', accountType: 'STARROCKS', databaseName: 'DWS',
          capabilities: ['QUERY'], enabled: true }] }
      }
      if (path === '/accounts/1/tables') return [{ table: 'ORDERS' }]
      if (path === '/datasets/db/inspect') return preview
      if (path === '/datasets') return { id: 9 }
      return {}
    })
  }

  /** 数据库来源现在只有一个 SQL 编辑器：选账户 → 编辑器里写查询 → 预览字段。 */
  async function openDbStep(sql = 'SELECT *\nFROM ORDERS') {
    await mountWizard()
    await wrapper.findAll('.source-card').find(item => item.text().includes('数据库')).trigger('click')
    await wrapper.findAll('.wizard-footer button').find(item => item.text().includes('下一步')).trigger('click')
    await flushPromises()

    const selects = wrapper.findAllComponents(CdcSelect)
    await selects[0].vm.$emit('update:modelValue', 1)
    await selects[0].vm.$emit('change', 1)
    await flushPromises()

    await wrapper.findComponent(SqlEditorDialog).vm.$emit('confirm', sql)
    await new Promise(resolve => setTimeout(resolve, 20))
    await flushPromises()
  }

  it('writes the query through the shared SQL editor', async () => {
    mockDb()
    await mountWizard()
    await wrapper.findAll('.source-card').find(item => item.text().includes('数据库')).trigger('click')
    await wrapper.findAll('.wizard-footer button').find(item => item.text().includes('下一步')).trigger('click')
    await flushPromises()

    // 不再有「选择数据表 / 自定义 SQL」两个页签，只有一个可点击的查询框
    expect(wrapper.text()).not.toContain('选择数据表')
    expect(wrapper.text()).not.toContain('自定义 SQL')
    expect(wrapper.find('.sql-pick').text()).toContain('点击编写 SQL 查询')

    await wrapper.find('.sql-pick').trigger('click')
    expect(wrapper.findComponent(SqlEditorDialog).props('modelValue')).toBe(true)
  })

  it('previews fields and sample rows, with types read-only', async () => {
    mockDb()
    await openDbStep()
    expect(api.mock.calls.some(([path]) => path === '/datasets/db/inspect')).toBe(true)
    expect(wrapper.text()).toContain('字段预览')
    expect(wrapper.text()).toContain('共 2 个字段')
    expect(wrapper.findAll('.field-name').map(item => item.element.value)).toEqual(['ORDER_ID', 'AMOUNT'])
    // 类型只读：没有下拉，只有一段等宽文本
    expect(wrapper.findAll('.field-type')).toHaveLength(0)
    expect(wrapper.findAll('.field-type-text').map(item => item.text()))
      .toEqual(['BIGINT', 'DECIMAL(38,10)'])
    // 真实数据跟着一起预览
    expect(wrapper.findAll('.field-grid tbody tr')).toHaveLength(2)
    expect(wrapper.text()).toContain('A001')
  })

  it('fills field names from database comments when the option is on', async () => {
    mockDb()
    await openDbStep()

    const box = wrapper.find('.db-option input[type=checkbox]')
    expect(box.element.checked).toBe(false)

    await box.setValue(true)
    expect(wrapper.findAll('.field-name').map(item => item.element.value)).toEqual(['订单号', '订单金额'])

    // 取消勾选要还原成勾选前的名字
    await box.setValue(false)
    expect(wrapper.findAll('.field-name').map(item => item.element.value)).toEqual(['ORDER_ID', 'AMOUNT'])
  })

  it('keeps original names when two fields share the same comment', async () => {
    mockDb({
      columns: [
        { name: 'A', originalName: 'A', dataType: 'VARCHAR', comment: '备用字段' },
        { name: 'B', originalName: 'B', dataType: 'VARCHAR', comment: '备用字段' },
        { name: 'C', originalName: 'C', dataType: 'VARCHAR', comment: '客户名称' }
      ],
      sampleRows: [['1', '2', '3']]
    })
    await openDbStep()

    await wrapper.find('.db-option input[type=checkbox]').setValue(true)
    // 注释重复的两列保持原名，否则建集会被判重名；唯一的注释照常使用
    expect(wrapper.findAll('.field-name').map(item => item.element.value)).toEqual(['A', 'B', '客户名称'])
  })

  it('creates the dataset with the renamed fields', async () => {
    mockDb()
    await openDbStep()

    await wrapper.findAll('.field-name')[1].setValue('订单金额')
    await wrapper.findAll('.wizard-footer button').find(item => item.text().includes('下一步')).trigger('click')
    await flushPromises()
    await wrapper.find('.wizard-section input').setValue('订单数据集')
    await wrapper.findAll('.wizard-footer button').find(item => item.text().includes('创建数据集')).trigger('click')
    await flushPromises()

    const create = api.mock.calls.find(([path]) => path === '/datasets')
    const body = JSON.parse(create[1].body)
    expect(body.type).toBe('TABLE')
    expect(body.tableName).toBe('ORDERS')
    // 展示名与原始字段名一起提交，类型由后端按数据源取
    expect(body.columns).toEqual([
      { originalName: 'ORDER_ID', name: 'ORDER_ID' },
      { originalName: 'AMOUNT', name: '订单金额' }
    ])
  })

  it('saves a real query as a SQL dataset instead of a table reference', async () => {
    mockDb()
    await openDbStep('SELECT ORDER_ID, AMOUNT FROM ORDERS WHERE AMOUNT > 0')

    await wrapper.findAll('.wizard-footer button').find(item => item.text().includes('下一步')).trigger('click')
    await flushPromises()
    await wrapper.find('.wizard-section input').setValue('大额订单')
    await wrapper.findAll('.wizard-footer button').find(item => item.text().includes('创建数据集')).trigger('click')
    await flushPromises()

    const body = JSON.parse(api.mock.calls.find(([path]) => path === '/datasets')[1].body)
    expect(body.type).toBe('SQL')
    expect(body.sqlText).toContain('WHERE AMOUNT > 0')
    expect(body.tableName).toBeNull()
  })
})
