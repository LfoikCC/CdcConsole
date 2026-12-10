import { describe, expect, it } from 'vitest'
import {
  allQuickOptions, applyFilterDefaults, blankFilter, dashboardConditions, filterAppliesTo, filterConditions,
  filterName, filterSummary, linkColumn, normalizeFilter, quickAllowed, quickLabel, quickRange, withFilterDefaults
} from './biFilters'

describe('看板筛选器：结构', () => {
  it('新筛选器带默认值', () => {
    const filter = blankFilter('select')
    expect(filter.type).toBe('select')
    expect(filter.scope).toBe('dataset')
    expect(filter.values).toEqual([])
    expect(filter.id).toBeTruthy()
  })

  it('从多选改成单选的旧数据只留第一个值', () => {
    const normalized = normalizeFilter({
      type: 'select', datasetId: 7, column: 'status', multiple: false, values: ['A', 'B']
    })
    expect(normalized.values).toEqual(['A'])
  })

  it('把上一版的 {column, op, value} 补成新结构', () => {
    const select = normalizeFilter({ datasetId: 7, column: 'status', op: 'IN', value: ['已完成', '处理中'] })
    expect(select.type).toBe('select')
    expect(select.values).toEqual(['已完成', '处理中'])
    expect(select.multiple).toBe(true)

    const exclude = normalizeFilter({ datasetId: 7, column: 'status', op: 'NOT IN', value: ['作废'] })
    expect(exclude.exclude).toBe(true)

    const condition = normalizeFilter({ datasetId: 7, column: 'name', op: 'LIKE', value: '张' })
    expect(condition.type).toBe('condition')
    expect(condition.op).toBe('CONTAINS')
    expect(condition.keyword).toBe('张')

    expect(normalizeFilter(null)).toBeNull()
  })
})

describe('看板筛选器：翻译成查询条件', () => {
  it('选择：多选走 IN，排除走 NOT IN', () => {
    const base = { ...blankFilter('select'), column: 'status', values: ['已完成', '处理中'] }
    expect(filterConditions(base)).toEqual([{ column: 'status', op: 'IN', value: ['已完成', '处理中'] }])
    expect(filterConditions({ ...base, exclude: true }))
      .toEqual([{ column: 'status', op: 'NOT IN', value: ['已完成', '处理中'] }])
    // 没勾任何值：不过滤，不能把卡片筛成空表
    expect(filterConditions({ ...base, values: [] })).toEqual([])
  })

  it('单选只取第一个值', () => {
    const single = {
      ...blankFilter('select'), column: 'status', multiple: false,
      values: ['已完成', '处理中', '作废']
    }
    expect(filterConditions(single)).toEqual([{ column: 'status', op: 'IN', value: ['已完成'] }])
    // 多选还是全部带上
    expect(filterConditions({ ...single, multiple: true }))
      .toEqual([{ column: 'status', op: 'IN', value: ['已完成', '处理中', '作废'] }])
  })

  it('条件：关键词按匹配方式加通配符', () => {
    const base = { ...blankFilter('condition'), column: 'customer_name' }
    expect(filterConditions({ ...base, op: 'CONTAINS', keyword: '张' }))
      .toEqual([{ column: 'customer_name', op: 'LIKE', value: '%张%' }])
    expect(filterConditions({ ...base, op: 'NOT_CONTAINS', keyword: '张' }))
      .toEqual([{ column: 'customer_name', op: 'NOT LIKE', value: '%张%' }])
    expect(filterConditions({ ...base, op: 'STARTS', keyword: '张' }))
      .toEqual([{ column: 'customer_name', op: 'LIKE', value: '张%' }])
    expect(filterConditions({ ...base, op: 'ENDS', keyword: '张' }))
      .toEqual([{ column: 'customer_name', op: 'LIKE', value: '%张' }])
    expect(filterConditions({ ...base, op: '=', keyword: '张伟' }))
      .toEqual([{ column: 'customer_name', op: '=', value: '张伟' }])
    // 空关键词不参与过滤
    expect(filterConditions({ ...base, op: 'CONTAINS', keyword: '  ' })).toEqual([])
  })

  it('范围：区间、单边、为空', () => {
    const base = { ...blankFilter('range'), column: 'amount' }
    expect(filterConditions({ ...base, valueOp: 'BETWEEN', from: '100', to: '500' }))
      .toEqual([{ column: 'amount', op: 'BETWEEN', value: ['100', '500'] }])
    expect(filterConditions({ ...base, valueOp: 'BETWEEN', from: '100', to: '' }))
      .toEqual([{ column: 'amount', op: 'BETWEEN', value: ['100', null] }])
    expect(filterConditions({ ...base, valueOp: '>', from: '100' }))
      .toEqual([{ column: 'amount', op: '>', value: '100' }])
    expect(filterConditions({ ...base, valueOp: 'IS NULL' }))
      .toEqual([{ column: 'amount', op: 'IS NULL', value: null }])
    expect(filterConditions({ ...base, valueOp: 'BETWEEN', from: '', to: '' })).toEqual([])
  })

  it('组合条件：逐条翻译，空值丢掉', () => {
    const filter = {
      ...blankFilter('combo'),
      conditions: [
        { column: 'status', op: '=', value: '已完成' },
        { column: 'customer_name', op: 'CONTAINS', value: '' },
        { column: 'customer_name', op: 'STARTS', value: '张' }
      ]
    }
    expect(filterConditions(filter)).toEqual([
      { column: 'status', op: '=', value: '已完成' },
      { column: 'customer_name', op: 'LIKE', value: '张%' }
    ])
  })

  it('没选字段时不产生条件', () => {
    expect(filterConditions({ ...blankFilter('select'), values: ['A'] })).toEqual([])
  })
})

describe('看板筛选器：作用范围', () => {
  const filter = { ...blankFilter('select'), datasetId: 7, column: 'status', values: ['已完成'] }

  it('默认作用于同数据集的全部卡片', () => {
    expect(filterAppliesTo(filter, 7, 101)).toBe(true)
    expect(filterAppliesTo(filter, 8, 101)).toBe(false)
  })

  it('限定卡片时只对选中的那几张生效', () => {
    const scoped = { ...filter, scope: 'cards', cardIds: [101, 102] }
    expect(filterAppliesTo(scoped, 7, 101)).toBe(true)
    expect(filterAppliesTo(scoped, 7, 103)).toBe(false)
    // 还没保存的新卡没有 id，不能命中「指定卡片」
    expect(filterAppliesTo(scoped, 7, null)).toBe(false)
  })

  it('cardIds 为空时退回整数据集，避免筛选静默失效', () => {
    // 卡片删了重建后旧 id 全失效，界面上筛了、数字却没变，是最难查的一类问题
    const scoped = { ...filter, scope: 'cards', cardIds: [] }
    expect(filterAppliesTo(scoped, 7, 101)).toBe(true)
    expect(filterAppliesTo(scoped, 7, 999)).toBe(true)
    expect(filterAppliesTo(scoped, 8, 101)).toBe(false)
    // 老数据可能整条 cardIds 都没有
    const legacy = { ...filter, scope: 'cards' }
    delete legacy.cardIds
    expect(filterAppliesTo(legacy, 7, 101)).toBe(true)
  })

  it('汇总某张卡要带的条件', () => {
    const other = { ...blankFilter('condition'), datasetId: 8, column: 'name', keyword: '张' }
    expect(dashboardConditions([filter, other], 7, 101))
      .toEqual([{ column: 'status', op: 'IN', value: ['已完成'] }])
  })
})

describe('看板筛选器：联动映射', () => {
  const base = {
    ...blankFilter('select'), datasetId: 7, column: 'status', values: ['已完成'],
    links: [
      { datasetId: 7, column: 'status' },
      { datasetId: 8, column: 'order_status' }
    ]
  }

  it('配了 links 就按目标数据集的字段翻译条件', () => {
    expect(filterConditions(base, 7)).toEqual([{ column: 'status', op: 'IN', value: ['已完成'] }])
    // 另一个数据集用同名之外的字段，条件里的列名要跟着换
    expect(filterConditions(base, 8)).toEqual([{ column: 'order_status', op: 'IN', value: ['已完成'] }])
    // 没链上的数据集不产生条件
    expect(filterConditions(base, 9)).toEqual([])
  })

  it('links 决定作用范围：没链上的数据集不作用', () => {
    expect(filterAppliesTo(base, 7, 101)).toBe(true)
    expect(filterAppliesTo(base, 8, 103)).toBe(true)
    expect(filterAppliesTo(base, 9, 105)).toBe(false)
  })

  it('没有 links 的老配置仍然只作用于自己的数据集', () => {
    const legacy = { ...blankFilter('select'), datasetId: 7, column: 'status', values: ['A'], links: [] }
    expect(linkColumn(legacy, 7)).toBe('status')
    expect(linkColumn(legacy, 8)).toBe('')
    expect(filterAppliesTo(legacy, 7, 101)).toBe(true)
    expect(filterAppliesTo(legacy, 8, 103)).toBe(false)
  })

  it('links 里字段为空等于没链上', () => {
    const blank = { ...base, links: [{ datasetId: 8, column: '' }] }
    expect(filterAppliesTo(blank, 8, 103)).toBe(false)
    expect(filterConditions(blank, 8)).toEqual([])
  })
})

describe('看板筛选器：快捷日期与文案', () => {
  const today = new Date(2026, 10, 6) // 2026-11-06

  it('算出快捷区间的起止', () => {
    expect(quickRange('today', today)).toEqual(['2026-11-06', '2026-11-06'])
    expect(quickRange('yesterday', today)).toEqual(['2026-11-05', '2026-11-05'])
    expect(quickRange('last7', today)).toEqual(['2026-10-31', '2026-11-06'])
    expect(quickRange('thisMonth', today)).toEqual(['2026-11-01', '2026-11-30'])
    expect(quickRange('lastMonth', today)).toEqual(['2026-10-01', '2026-10-31'])
    expect(quickRange('thisQuarter', today)).toEqual(['2026-10-01', '2026-12-31'])
    expect(quickRange('thisYear', today)).toEqual(['2026-01-01', '2026-12-31'])
    expect(quickRange('', today)).toEqual(['', ''])
  })

  it('默认值：只有打开开关才套用', () => {
    const off = { ...blankFilter('condition'), column: 'status', keyword: '', defaults: { ...blankFilter().defaults, keyword: '已完成' } }
    expect(withFilterDefaults(off).keyword).toBe('')

    const on = { ...off, defaults: { ...off.defaults, enabled: true } }
    expect(withFilterDefaults(on).keyword).toBe('已完成')
    // 不改原对象：运行时值单独一份
    expect(on.keyword).toBe('')
  })

  it('默认值：按类型套进对应的运行时字段', () => {
    const select = { ...blankFilter('select'), column: 'status', values: [] }
    select.defaults = { ...select.defaults, enabled: true, values: ['已完成', '处理中'] }
    expect(withFilterDefaults(select).values).toEqual(['已完成', '处理中'])

    const range = { ...blankFilter('range'), column: 'amount', from: '', to: '' }
    range.defaults = { ...range.defaults, enabled: true, from: '100', to: '200' }
    expect(withFilterDefaults(range)).toMatchObject({ from: '100', to: '200' })

    // 日期固定值
    const fixed = { ...blankFilter('date'), column: 'day', from: '', to: '', quick: '' }
    fixed.defaults = { ...fixed.defaults, enabled: true, from: '2026-01-01', to: '2026-01-31' }
    expect(withFilterDefaults(fixed)).toMatchObject({ from: '2026-01-01', to: '2026-01-31', quick: '' })
  })

  it('默认值：动态日期按打开当天重算', () => {
    const filter = { ...blankFilter('date'), column: 'day', from: '', to: '', quick: '' }
    filter.defaults = { ...filter.defaults, enabled: true, quick: 'last30' }
    const today = new Date(2026, 10, 6)
    expect(withFilterDefaults(filter, today)).toMatchObject({
      quick: 'last30', from: '2026-10-08', to: '2026-11-06'
    })
    // 换一天再打开，区间跟着走
    const later = new Date(2026, 10, 16)
    expect(withFilterDefaults(filter, later)).toMatchObject({ from: '2026-10-18', to: '2026-11-16' })
  })

  it('默认值：整组套用并跳过空项', () => {
    const filter = { ...blankFilter('select'), column: 'status', values: [] }
    filter.defaults = { ...filter.defaults, enabled: true, values: ['A'] }
    const result = applyFilterDefaults([filter, null])
    expect(result).toHaveLength(1)
    expect(result[0].values).toEqual(['A'])
    // 老配置里没有 defaults：保持原样，不报错
    expect(withFilterDefaults({ ...blankFilter('select'), column: 'x' }).values).toEqual([])
  })

  it('名字和摘要', () => {
    expect(filterName({ column: 'status' })).toBe('status')
    expect(filterSummary({ ...blankFilter('select'), column: 'status', values: ['已完成'] }))
      .toBe('status：已完成')
    expect(filterSummary({ ...blankFilter('select'), column: 'status', values: ['A'], exclude: true }))
      .toBe('status 排除 A')
    expect(filterSummary({ ...blankFilter('date'), column: 'updated_at', from: '2026-01-01', to: '2026-06-30' }))
      .toBe('updated_at：2026-01-01 ~ 2026-06-30')
  })
})

describe('看板筛选器：快捷日期区间', () => {
  const today = new Date(2026, 10, 6) // 2026-11-06

  it('新筛选器默认允许清除，可选项给全', () => {
    const filter = blankFilter('quick')
    expect(filter.clearable).toBe(true)
    expect(allQuickOptions()).toContain('last30')
    // 老配置没有 options：按全部可选处理
    expect(quickAllowed({ ...filter, options: [] }, 'thisYear')).toBe(true)
    expect(quickAllowed({ ...filter, options: ['today'] }, 'thisYear')).toBe(false)
    expect(quickAllowed({ ...filter, options: ['today'] }, 'today')).toBe(true)
  })

  it('翻译成查询条件：和日期同构，都走 BETWEEN', () => {
    const filter = {
      ...blankFilter('quick'), column: 'updated_at', quick: 'thisMonth',
      from: '2026-11-01', to: '2026-11-30'
    }
    expect(filterConditions(filter))
      .toEqual([{ column: 'updated_at', op: 'BETWEEN', value: ['2026-11-01', '2026-11-30'] }])
    // 没选周期就不过滤
    expect(filterConditions({ ...filter, quick: '', from: '', to: '' })).toEqual([])
  })

  it('每次打开都按当天重算，不受存下来的死区间影响', () => {
    // 上个月存的「最近 30 天」，今天打开要重新落到今天往前 30 天
    const filter = {
      ...blankFilter('quick'), column: 'updated_at', quick: 'last30',
      from: '2026-10-01', to: '2026-10-30'
    }
    expect(withFilterDefaults(filter, today)).toMatchObject({
      quick: 'last30', from: '2026-10-08', to: '2026-11-06'
    })
  })

  it('默认值优先于配置里存的周期', () => {
    const filter = { ...blankFilter('quick'), column: 'updated_at', quick: 'today' }
    filter.defaults = { ...filter.defaults, enabled: true, quick: 'thisYear' }
    expect(withFilterDefaults(filter, today)).toMatchObject({
      quick: 'thisYear', from: '2026-01-01', to: '2026-12-31'
    })
  })

  it('默认周期被移出可选项时退回「全部」，不会存一个选不到的值', () => {
    const filter = { ...blankFilter('quick'), column: 'updated_at', quick: 'thisYear', options: ['today'] }
    filter.defaults = { ...filter.defaults, enabled: true, quick: 'thisYear' }
    expect(withFilterDefaults(filter, today)).toMatchObject({ quick: '', from: '', to: '' })
  })

  it('摘要和文案', () => {
    expect(quickLabel({ quick: '' })).toBe('全部')
    expect(quickLabel({ quick: 'last7' })).toBe('最近 7 天')
    expect(filterSummary({
      ...blankFilter('quick'), column: 'updated_at', quick: 'last7',
      from: '2026-10-31', to: '2026-11-06'
    })).toBe('updated_at：最近 7 天（2026-10-31 ~ 2026-11-06）')
    expect(filterSummary({ ...blankFilter('quick'), column: 'updated_at', quick: '' }))
      .toBe('updated_at：全部')
  })
})
