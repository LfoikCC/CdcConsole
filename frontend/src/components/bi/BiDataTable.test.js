import { describe, expect, it, vi } from 'vitest'
import { config, flushPromises, mount } from '@vue/test-utils'
import { nextTick } from 'vue'
import { components } from '../ui'
import BiDataTable from './BiDataTable.vue'

// 分页条里的「每页行数」用的是站内自绘下拉，组件是全局注册的；
// teleport 打桩，弹层才会渲染在组件内部，测试才能点到选项
config.global.components = components
config.global.stubs = { teleport: true }

const rowsOf = count => Array.from({ length: count }, (_, index) => [`行${index}`, index])

describe('BiDataTable', () => {
  it('renders every row when the data is small', () => {
    const wrapper = mount(BiDataTable, { props: { data: { columns: ['名称', '值'], rows: rowsOf(20) } } })

    expect(wrapper.findAll('tr.bi-row')).toHaveLength(20)
    // 数据不多时不插占位行，DOM 干净
    expect(wrapper.find('.bi-row-pad').exists()).toBe(false)
  })

  it('tidies ISO timestamps in cells', () => {
    const wrapper = mount(BiDataTable, {
      props: { data: { columns: ['时间'], rows: [['2026-10-23T16:00:00.000+00:00'], ['2026-10-23 08:30']] } }
    })

    const cells = wrapper.findAll('tr.bi-row td').map(td => td.text())
    expect(cells[0]).toBe('2026-10-23 16:00:00')
    // 已经是人读格式的保持原样
    expect(cells[1]).toBe('2026-10-23 08:30')
  })

  it('shows an empty hint instead of a bare header row', () => {
    const wrapper = mount(BiDataTable, { props: { data: { columns: ['名称', '值'], rows: [] } } })

    expect(wrapper.findAll('tr.bi-row')).toHaveLength(0)
    const empty = wrapper.find('.bi-row-empty')
    expect(empty.exists()).toBe(true)
    expect(empty.text()).toContain('暂无数据')
    // 跨全部列，横跨整张表
    expect(empty.find('td').attributes('colspan')).toBe('2')
  })

  it('only renders one chunk of a huge result', () => {
    const wrapper = mount(BiDataTable, { props: { data: { columns: ['名称', '值'], rows: rowsOf(5000) } } })

    // 五千行先挂前 100 行，剩下的靠占位行撑滚动条
    const rendered = wrapper.findAll('tr.bi-row').length
    expect(rendered).toBe(100)
    expect(wrapper.find('.bi-row-pad').exists()).toBe(true)
    expect(wrapper.text()).toContain('行0')
    expect(wrapper.text()).not.toContain('行150')
  })

  it('moves to the next chunk when scrolled down', async () => {
    const wrapper = mount(BiDataTable, { props: { data: { columns: ['名称', '值'], rows: rowsOf(5000) } } })
    const wrap = wrapper.find('.bi-table-wrap')
    // 行高 42px（与 --table-row-h 同源）：滚到第 150 行附近就该换第二批
    wrap.element.scrollTop = 42 * 150
    await wrap.trigger('scroll')
    await flushPromises()

    expect(wrapper.text()).toContain('行100')
    expect(wrapper.text()).not.toContain('行0 ')
    expect(wrapper.findAll('tr.bi-row').length).toBeLessThanOrEqual(100)
  })

  it('keeps the header and shows a dash for empty cells', () => {
    const wrapper = mount(BiDataTable, { props: { data: { columns: ['名称'], rows: [[null], ['']] } } })

    expect(wrapper.findAll('th').map(item => item.text())).toEqual(['名称'])
    expect(wrapper.findAll('td').map(item => item.text())).toEqual(['—', '—'])
  })

  it('renders the page the server returned and asks for the next one', async () => {
    // 后端分页：rows 已经是当前这一页，组件只负责渲染 + 抛 offset
    const wrapper = mount(BiDataTable, {
      props: {
        data: { columns: ['名称', '值'], rows: rowsOf(50), total: 320, offset: 0, hasMore: true },
        options: { pagination: true, pageSize: 50 }
      }
    })

    expect(wrapper.findAll('tr.bi-row')).toHaveLength(50)
    expect(wrapper.find('.bi-pager').text()).toContain('共 320 条')
    expect(wrapper.text()).toContain('行0')

    await wrapper.find('.bi-pager [aria-label="下一页"]').trigger('click')
    // 不在本地翻页：把下一页的 offset 抛给上层重新取数
    expect(wrapper.emitted('page')[0]).toEqual([{ offset: 50, limit: 50 }])
    expect(wrapper.find('.bi-pager .bi-pager-num.is-active').text()).toBe('1')
  })

  it('changes the page size and jumps to a page from the pager', async () => {
    const wrapper = mount(BiDataTable, {
      props: {
        data: { columns: ['名称', '值'], rows: rowsOf(50), total: 320, offset: 0, hasMore: true },
        options: { pagination: true, pageSize: 50 }
      }
    })

    // 打开下拉，选「100 条/页」
    await wrapper.find('.bi-pager-size .select-trigger').trigger('click')
    await flushPromises()
    const option = wrapper.findAll('.select-popover [role="option"]')
      .find(item => item.text().includes('100'))
    await option.trigger('click')
    await flushPromises()
    expect(wrapper.emitted('page-size')[0]).toEqual([100])
    // 只抛 page-size：上层据此写回配置并重取第一页，再抛一次 page 会发两次重复请求
    expect(wrapper.emitted('page')).toBeUndefined()

    await wrapper.find('.bi-pager-jump-input').setValue('3')
    await wrapper.find('.bi-pager-jump-input').trigger('keyup.enter')
    expect(wrapper.emitted('page')[0]).toEqual([{ offset: 100, limit: 50 }])
  })

  it('collapses long page lists with an ellipsis', async () => {
    const wrapper = mount(BiDataTable, {
      props: {
        data: { columns: ['名称'], rows: rowsOf(50), total: 2000, offset: 0 },
        options: { pagination: true, pageSize: 50 }
      }
    })

    // 40 页只显示首尾和当前页附近，中间用省略号
    expect(wrapper.find('.bi-pager').text()).toContain('…')
    expect(wrapper.findAll('.bi-pager-num').length).toBeLessThan(8)
  })

  it('numbers rows from the first row of the page', async () => {
    const wrapper = mount(BiDataTable, {
      props: {
        data: { columns: ['名称'], rows: rowsOf(50), total: 120, offset: 50 },
        options: { pagination: true, pageSize: 50, showRowIndex: true }
      }
    })

    expect(wrapper.findAll('th')[0].text()).toBe('#')
    // 第二页从 51 开始数
    expect(wrapper.findAll('tr.bi-row')[0].findAll('td')[0].text()).toBe('51')
  })

  it('falls back to prev/next when the total is unknown', async () => {
    const wrapper = mount(BiDataTable, {
      props: {
        // total = -1：大表上 COUNT(*) 算不出来，服务端只告诉「还有没有下一页」
        data: { columns: ['名称'], rows: rowsOf(50), total: -1, offset: 0, hasMore: true },
        options: { pagination: true, pageSize: 50 }
      }
    })

    expect(wrapper.find('.bi-pager').text()).toContain('第 1 页')
    expect(wrapper.find('.bi-pager').text()).not.toContain('共')
    // 页码只给当前页，不给一串假的
    expect(wrapper.findAll('.bi-pager-num')).toHaveLength(1)
    expect(wrapper.find('.bi-pager [aria-label="下一页"]').attributes('disabled')).toBeUndefined()

    await wrapper.find('.bi-pager [aria-label="下一页"]').trigger('click')
    expect(wrapper.emitted('page')[0]).toEqual([{ offset: 50, limit: 50 }])
  })

  it('formats metric columns that have a data format', () => {
    const wrapper = mount(BiDataTable, {
      props: {
        data: { columns: ['状态', '金额'], rows: [['已完成', 1234.5]] },
        options: {
          dimensions: [{ column: 'status' }],
          metrics: [{ column: 'amount', agg: 'SUM', format: { type: 'number', prefix: '¥', precision: 1 } }]
        }
      }
    })

    const cells = wrapper.findAll('tr.bi-row td').map(td => td.text())
    expect(cells[0]).toBe('已完成')
    expect(cells[1]).toBe('¥1,234.5')
  })

  it('right-aligns numeric columns', () => {
    const wrapper = mount(BiDataTable, { props: { data: { columns: ['名称', '值'], rows: rowsOf(4) } } })

    const headers = wrapper.findAll('th')
    expect(headers[0].classes()).not.toContain('is-num')
    expect(headers[1].classes()).toContain('is-num')

    const rows = wrapper.findAll('tr.bi-row')
    expect(rows[0].findAll('td')[1].classes()).toContain('is-num')
    expect(rows[0].findAll('td')[0].classes()).not.toContain('is-num')
    // 不用斑马纹：跟系统列表一致，靠行间细线和悬停高亮区分
    expect(rows[1].classes()).not.toContain('is-alt')
  })
})

describe('BiDataTable 外观配置', () => {
  const data = { columns: ['名称', '值'], rows: rowsOf(6) }

  it('按卡片配置切密度与竖线', () => {
    const wrapper = mount(BiDataTable, {
      props: { data, options: { density: 'comfortable', gridLines: false } }
    })

    const box = wrapper.find('.bi-table-box')
    expect(box.classes()).toContain('is-comfortable')
    // 竖线关闭只换令牌，边框还在，不会引起列宽抖动
    expect(box.classes()).toContain('is-flat')
    expect(wrapper.find('.bi-table').exists()).toBe(true)
    expect(box.attributes('style')).toContain('--table-row-h: 54px')
  })

  it('斑马纹按数据行序号算，跨页也连续', () => {
    const wrapper = mount(BiDataTable, {
      props: {
        // offset 50：第二页第一行和第一页第一行一样不带斑马纹，翻页不会「跳色」
        data: { ...data, offset: 50, total: 100 },
        options: { striped: true, pagination: true, pageSize: 50 }
      }
    })

    const rows = wrapper.findAll('tr.bi-row')
    expect(wrapper.find('.bi-table-box').classes()).toContain('is-striped')
    expect(rows[0].classes()).not.toContain('is-alt')
    expect(rows[1].classes()).toContain('is-alt')
  })

  it('表头高度与底色写进内联令牌', () => {
    const wrapper = mount(BiDataTable, {
      props: { data, options: { headerHeight: 40, headerTone: 'brand' } }
    })

    const style = wrapper.find('.bi-table-box').attributes('style')
    expect(style).toContain('--table-head-h: 40px')
    expect(style).toContain('--table-head-bg')
  })

  it('看板数据表固定走参考风格', () => {
    const wrap = (options) => mount(BiDataTable, { props: { data, options } })

    // 有没有配置、配置里写了什么旧键，都固定带主题类
    expect(wrap(undefined).find('.bi-table-box').classes()).toContain('is-table-ref')
    expect(wrap({ tableTheme: 'standard' }).find('.bi-table-box').classes()).toContain('is-table-ref')
    // 斑马纹仍然可用（参考图默认没有，用户开就生效）：偶数行才上色
    const striped = wrap({ striped: true })
    expect(striped.find('.bi-table-box').classes()).toContain('is-striped')
    const rows = striped.findAll('tr.bi-row')
    expect(rows[0].classes()).not.toContain('is-alt')
    expect(rows[1].classes()).toContain('is-alt')
  })

  it('维度单元格用普通字体，数值仍右对齐', () => {
    const wrapper = mount(BiDataTable, { props: { data, options: {} } })
    const cells = wrapper.findAll('tr.bi-row')[0].findAll('td')

    // 去掉等宽字体后，维度列不再挂 mono
    expect(cells[0].classes()).not.toContain('mono')
    expect(cells[1].classes()).toContain('is-num')
    expect(cells[1].classes()).not.toContain('mono')
  })
})

describe('BiDataTable 列宽与换行', () => {
  const data = { columns: ['名称', '值', '备注'], rows: rowsOf(4) }

  it('有自定义列宽时才切 fixed 布局，并按 colgroup 渲染', () => {
    const wrapper = mount(BiDataTable, {
      props: { data, options: { columnWidths: { 名称: 220, 值: 90 } } }
    })

    const table = wrapper.find('table.bi-table')
    expect(table.classes()).toContain('has-fixed-cols')
    const cols = wrapper.findAll('colgroup col')
    expect(cols).toHaveLength(3)
    expect(cols[0].attributes('style')).toContain('width: 220px')
    expect(cols[1].attributes('style')).toContain('width: 90px')
    // 没配宽度的列补默认宽度：fixed 布局下它本来会被算成 0 px，新字段就像没加进来
    expect(cols[2].attributes('style')).toContain('width: 140px')
  })

  it('手动调过列宽后新增的字段仍然有宽度', () => {
    const wider = { columns: ['名称', '值', '备注', '新增字段'], rows: [['甲', 1, '备注', '新值']] }
    const wrapper = mount(BiDataTable, {
      props: { data: wider, options: { columnWidths: { 名称: 200, 值: 100, 备注: 120 } } }
    })

    const cols = wrapper.findAll('colgroup col')
    expect(cols).toHaveLength(4)
    expect(cols[3].attributes('style')).toContain('width: 140px')
  })

  it('没有自定义列宽时保持 auto 布局', () => {
    const wrapper = mount(BiDataTable, { props: { data, options: {} } })
    expect(wrapper.find('table.bi-table').classes()).not.toContain('has-fixed-cols')
    expect(wrapper.findAll('colgroup col')).toHaveLength(3)
  })

  it('双击分隔线只清掉那一列，其余保留', async () => {
    const wrapper = mount(BiDataTable, {
      props: { data, options: { columnWidths: { 名称: 220, 值: 90 } } }
    })

    // 每一列都有手柄：末列拖宽只是让表格整体变宽，不需要「右邻列」让位
    const handles = wrapper.findAll('.bi-col-resize')
    expect(handles).toHaveLength(3)

    await handles[0].trigger('dblclick')
    expect(wrapper.emitted('column-widths')[0]).toEqual([{ 值: 90 }])
  })

  it('拖动列宽只改这一列，后面的列宽度不动，表宽跟着变', async () => {
    const wrapper = mount(BiDataTable, {
      props: { data, options: { columnWidths: { 名称: 200, 值: 100, 备注: 120 } } }
    })

    const handle = wrapper.findAll('.bi-col-resize')[0]
    handle.element.dispatchEvent(new MouseEvent('pointerdown', { clientX: 500, bubbles: true }))
    window.dispatchEvent(new MouseEvent('pointermove', { clientX: 560 }))
    await nextTick()

    const cols = wrapper.findAll('colgroup col')
    // 被拖的那列 200 → 260，其余两列一个像素都不动
    expect(cols[0].attributes('style')).toContain('width: 260px')
    expect(cols[1].attributes('style')).toContain('width: 100px')
    expect(cols[2].attributes('style')).toContain('width: 120px')

    window.dispatchEvent(new MouseEvent('pointerup'))
    expect(wrapper.emitted('column-widths')[0]).toEqual([{ 名称: 260, 值: 100, 备注: 120 }])
  })

  it('拖窄后装不满容器时，缺口摊给右边的列，右侧不留白', async () => {
    const measured = [200, 100, 200]
    const rect = vi.spyOn(Element.prototype, 'getBoundingClientRect').mockImplementation(function () {
      const empty = { width: 0, height: 0, top: 0, left: 0, right: 0, bottom: 0, x: 0, y: 0, toJSON() {} }
      if (this.tagName !== 'TH') return empty
      const width = measured[[...this.parentElement.children].indexOf(this)] || 0
      return { ...empty, width, right: width }
    })

    const wrapper = mount(BiDataTable, {
      props: { data, options: { columnWidths: { 名称: 200, 值: 100, 备注: 200 } } }
    })
    // jsdom 没有布局：给容器指定宽度，才谈得上「总宽小于容器」
    Object.defineProperty(wrapper.find('.bi-table-wrap').element, 'clientWidth', { value: 500, configurable: true })

    const handle = wrapper.findAll('.bi-col-resize')[0]
    handle.element.dispatchEvent(new MouseEvent('pointerdown', { clientX: 500, bubbles: true }))
    window.dispatchEvent(new MouseEvent('pointermove', { clientX: 420 }))
    await nextTick()

    const cols = wrapper.findAll('colgroup col')
    expect(cols[0].attributes('style')).toContain('width: 120px')
    const values = cols.map(col => Number((col.attributes('style') || '').replace(/[^\d]/g, '')))
    // 拖窄 80 全部由右边的两列按比例接走，总宽仍然是容器的 500
    expect(values.reduce((sum, value) => sum + value, 0)).toBe(500)
    expect(values[1]).toBeGreaterThan(100)
    expect(values[2]).toBeGreaterThan(200)

    window.dispatchEvent(new MouseEvent('pointerup'))
    rect.mockRestore()
  })

  it('打开自动换行时冻住当前列宽，只折行不改列宽', async () => {
    // jsdom 没有排版：按顺序给表头编一组宽度，代表「还没折行时的实际列宽」
    const measured = [180, 120, 90]
    const rect = vi.spyOn(Element.prototype, 'getBoundingClientRect').mockImplementation(function () {
      const width = this.tagName === 'TH'
        ? measured[[...this.parentElement.children].indexOf(this)] || 0
        : 0
      return { width, height: 0, top: 0, left: 0, right: width, bottom: 0, x: 0, y: 0, toJSON() {} }
    })

    const wrapper = mount(BiDataTable, { props: { data, options: {} } })
    await flushPromises()
    expect(wrapper.find('table.bi-table').classes()).not.toContain('has-fixed-cols')

    await wrapper.setProps({ options: { wrap: true } })
    await flushPromises()

    // 换行后列宽 = 折行前量到的宽度，不会有任何一列被重新分配
    expect(wrapper.find('table.bi-table').classes()).toContain('has-fixed-cols')
    const cols = wrapper.findAll('colgroup col')
    expect(cols[0].attributes('style')).toContain('width: 180px')
    expect(cols[1].attributes('style')).toContain('width: 120px')
    expect(cols[2].attributes('style')).toContain('width: 90px')

    // 关掉换行：撤销冻结，回到 auto 布局
    await wrapper.setProps({ options: {} })
    await flushPromises()
    expect(wrapper.find('table.bi-table').classes()).not.toContain('has-fixed-cols')
    rect.mockRestore()
  })

  it('自动换行时关掉虚拟滚动，行全部渲染', () => {
    const wrapper = mount(BiDataTable, {
      props: { data: { columns: ['名称'], rows: rowsOf(200) }, options: { wrap: true } }
    })

    expect(wrapper.find('.bi-table-box').classes()).toContain('is-wrap')
    // 不换行时 200 行只挂 100 行；换行后行高不定，不能虚拟滚动
    expect(wrapper.findAll('tr.bi-row')).toHaveLength(200)
    expect(wrapper.find('.bi-row-pad').exists()).toBe(false)
  })

  it('换行 + 不 pagination + 超量时截断并提示', () => {
    const wrapper = mount(BiDataTable, {
      props: { data: { columns: ['名称'], rows: rowsOf(1200) }, options: { wrap: true } }
    })

    expect(wrapper.findAll('tr.bi-row')).toHaveLength(1000)
    expect(wrapper.find('.bi-table-note').text()).toContain('表格分页')
  })
})
