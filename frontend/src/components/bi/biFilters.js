/**
 * 看板筛选器：类型定义、条件翻译、文案。
 *
 * <p>结构参考观远 BI 的页面筛选器，但只保留我们查询层能落地的几种：
 * 选择、条件、范围、日期、快捷日期区间、组合条件。树状需要多级层级配置、
 * 参数需要参数体系，这两项目前没有对应能力，先不做半成品。
 *
 * <p>「日期」和「快捷日期区间」是两种类型，不是一种类型的两个控件：
 * 日期给用户一个日历去框一段任意区间；快捷日期区间只在预先勾好的几个周期里点选。
 * 早先把两者塞在同一个日期类型里（快捷 chips + 区间 + 默认值里的动态日期），
 * 同一个「今天/最近 30 天」列表在属性配置里出现两次，用户分不清哪个才是生效的。
 *
 * <p>筛选器存成对象而不是 `{column, op, value}` 三元组：只有三元组的话
 * 前端没法把它渲染成一个控件（不知道是下拉、输入框还是日期区间）。
 */

export const FILTER_TYPES = [
  { value: 'select', label: '选择', hint: '从字段的取值列表里勾选' },
  { value: 'condition', label: '条件', hint: '输入关键词做模糊匹配' },
  { value: 'range', label: '范围', hint: '按数值区间过滤' },
  { value: 'date', label: '日期', hint: '用日历框一段任意区间' },
  { value: 'quick', label: '快捷日期区间', hint: '只在几个预设周期里点选' },
  { value: 'combo', label: '组合条件', hint: '多个条件同时满足' }
]

/** 条件筛选器的匹配方式：全部翻译成 LIKE / = / <>。 */
export const CONDITION_OPS = [
  { value: 'CONTAINS', label: '包含' },
  { value: 'NOT_CONTAINS', label: '不包含' },
  { value: 'STARTS', label: '以…开始' },
  { value: 'ENDS', label: '以…结尾' },
  { value: '=', label: '等于' },
  { value: '<>', label: '不等于' }
]

/** 范围筛选器的比较方式，与后端 BiQueryBuilder.OPS 对齐。 */
export const RANGE_OPS = [
  { value: 'BETWEEN', label: '区间' },
  { value: '>', label: '大于' },
  { value: '>=', label: '大于等于' },
  { value: '<', label: '小于' },
  { value: '<=', label: '小于等于' },
  { value: '=', label: '等于' },
  { value: '<>', label: '不等于' },
  { value: 'IS NULL', label: '为空' },
  { value: 'IS NOT NULL', label: '不为空' }
]

/** 快捷日期：算出来就是一对起止日期，不用用户自己点日历。 */
export const QUICK_RANGES = [
  { value: 'today', label: '今天' },
  { value: 'yesterday', label: '昨天' },
  { value: 'last7', label: '最近 7 天' },
  { value: 'last30', label: '最近 30 天' },
  { value: 'thisMonth', label: '本月' },
  { value: 'lastMonth', label: '上月' },
  { value: 'thisQuarter', label: '本季度' },
  { value: 'thisYear', label: '今年' }
]

export const DATE_OPS = RANGE_OPS.filter(item => ['BETWEEN', '>=', '<=', '>', '<', '=', 'IS NULL', 'IS NOT NULL'].includes(item.value))

/** 作用范围：同数据集全部卡片，或者手动挑几张。 */
export const FILTER_SCOPES = [
  { value: 'dataset', label: '同数据集的全部卡片' },
  { value: 'cards', label: '指定的卡片' }
]

let seq = 0

/** 新建筛选器的骨架：默认值按类型给，切换类型时不会带上上一个类型的残留。 */
export function blankFilter(type = 'select') {
  seq += 1
  return {
    id: `f${Date.now().toString(36)}${seq}`,
    type,
    name: '',
    datasetId: null,
    column: '',
    // 选择
    multiple: true,
    values: [],
    exclude: false,
    // 条件
    op: 'CONTAINS',
    keyword: '',
    // 范围 / 日期 / 快捷日期区间
    valueOp: 'BETWEEN',
    from: '',
    to: '',
    quick: '',
    /** 快捷日期区间：使用者能点选的周期。空数组表示不限制（全部可选）。 */
    options: [],
    /** 允许清除：关掉后使用者不能把筛选器清回「全部」，界面上也不给清空入口。 */
    clearable: true,
    // 组合条件
    logic: 'AND',
    conditions: [],
    // 默认值：打开看板时套进运行时值，不改看板配置
    defaults: blankDefaults(),
    // 联动
    scope: 'dataset',
    cardIds: [],
    /**
     * 联动映射：`{datasetId, column}`，这个筛选器在那个数据集上用哪个字段。
     * 空数组 / 不存在 = 老行为，只作用于自己的数据集、用自己的字段。
     * 第三步默认按「同名字段」自动填，之后全局参数也走这一层解析。
     */
    links: []
  }
}

/** 联动映射里某个数据集用的字段；没链上返回空串。 */
export function linkOf(filter, datasetId) {
  return (filter?.links || []).find(item => item && Number(item.datasetId) === Number(datasetId)) || null
}

/** 默认值骨架：六种类型共用一套字段，按类型取用其中几项。 */
export function blankDefaults() {
  return {
    enabled: false,
    // 选择
    values: [],
    // 条件
    keyword: '',
    // 范围 / 日期固定值
    from: '',
    to: '',
    // 日期动态值 / 快捷日期区间的默认周期（最近 30 天这类，打开时按当天算）
    quick: ''
  }
}

/** 快捷日期区间默认可选全部周期：新建时不勾选等于没限制，用起来最省事。 */
export function allQuickOptions() {
  return QUICK_RANGES.map(item => item.value)
}

/** 某个周期在不在可选范围内；老配置没有 options 时按全部可选处理。 */
export function quickAllowed(filter, value) {
  const options = filter?.options
  if (!Array.isArray(options) || !options.length) return true
  return options.some(item => String(item) === String(value))
}

/** 快捷日期区间的当前周期文案：没选就是「全部」。 */
export function quickLabel(filter) {
  if (!filter?.quick) return '全部'
  return QUICK_RANGES.find(item => item.value === filter.quick)?.label || filter.quick
}

/** 把历史数据（上一版的 {datasetId, column, op, value}）补成新结构，老看板打开不报错。 */
export function normalizeFilter(filter) {
  if (!filter || typeof filter !== 'object') return null
  if (filter.type) {
    const merged = { ...blankFilter(filter.type), ...filter }
    // 从多选改成单选后，旧值可能还留着好几个：单选只保留第一个
    if (merged.type === 'select' && merged.multiple === false) {
      merged.values = (merged.values || []).slice(0, 1)
    }
    return merged
  }
  const op = String(filter.op || '=').toUpperCase()
  const value = filter.value
  const base = blankFilter(['IN', 'NOT IN'].includes(op) ? 'select' : 'condition')
  base.datasetId = filter.datasetId ?? null
  base.column = filter.column || ''
  base.name = filter.column || ''
  if (base.type === 'select') {
    base.values = Array.isArray(value) ? value.map(String) : (value == null || value === '' ? [] : [String(value)])
    base.multiple = true
    base.exclude = op === 'NOT IN'
  } else {
    base.keyword = value == null ? '' : String(value)
    base.op = op === '<>' ? '<>' : (op === 'LIKE' ? 'CONTAINS' : '=')
  }
  return base
}

/** 快捷日期 → [起, 止]（含当天，YYYY-MM-DD）。 */
export function quickRange(value, today = new Date()) {
  const pad = number => String(number).padStart(2, '0')
  const text = date => `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}`
  const shift = days => {
    const next = new Date(today.getFullYear(), today.getMonth(), today.getDate())
    next.setDate(next.getDate() + days)
    return next
  }
  const firstOfMonth = offset => new Date(today.getFullYear(), today.getMonth() + offset, 1)
  const lastOfMonth = offset => new Date(today.getFullYear(), today.getMonth() + offset + 1, 0)
  switch (value) {
    case 'today': return [text(shift(0)), text(shift(0))]
    case 'yesterday': return [text(shift(-1)), text(shift(-1))]
    case 'last7': return [text(shift(-6)), text(shift(0))]
    case 'last30': return [text(shift(-29)), text(shift(0))]
    case 'thisMonth': return [text(firstOfMonth(0)), text(lastOfMonth(0))]
    case 'lastMonth': return [text(firstOfMonth(-1)), text(lastOfMonth(-1))]
    case 'thisQuarter': {
      const quarter = Math.floor(today.getMonth() / 3) * 3
      return [text(new Date(today.getFullYear(), quarter, 1)), text(new Date(today.getFullYear(), quarter + 3, 0))]
    }
    case 'thisYear': return [`${today.getFullYear()}-01-01`, `${today.getFullYear()}-12-31`]
    default: return ['', '']
  }
}

/** 条件筛选器 → 一个后端能吃的条件。关键词为空时返回 null（不参与过滤）。 */
function conditionOf(column, op, keyword) {
  const word = keyword == null ? '' : String(keyword)
  if (!word.trim()) return null
  switch (op) {
    case 'CONTAINS': return { column, op: 'LIKE', value: `%${word}%` }
    case 'NOT_CONTAINS': return { column, op: 'NOT LIKE', value: `%${word}%` }
    case 'STARTS': return { column, op: 'LIKE', value: `${word}%` }
    case 'ENDS': return { column, op: 'LIKE', value: `%${word}` }
    case '<>': return { column, op: '<>', value: word }
    default: return { column, op: '=', value: word }
  }
}

/** 区间类（范围 / 日期）→ 一个后端能吃的条件。 */
function rangeOf(column, op, from, to) {
  const start = from === '' || from == null ? null : from
  const end = to === '' || to == null ? null : to
  if (op === 'IS NULL' || op === 'IS NOT NULL') return { column, op, value: null }
  if (op === 'BETWEEN') {
    if (start == null && end == null) return null
    return { column, op: 'BETWEEN', value: [start, end] }
  }
  const single = start ?? end
  if (single == null) return null
  return { column, op, value: single }
}

/**
 * 这个筛选器在某个数据集上用哪个字段。
 *
 * <p>筛选器自己绑一个数据集 + 字段（第二步），但第三步可以把它联动到别的数据集的卡片上：
 * `links` 里每一项就是「这个数据集用它的哪个字段」。没配 links 的老配置退回原行为——
 * 只作用于自己的数据集，用自己的字段。
 *
 * <p>返回空串表示「不作用于这个数据集」。这一层刻意做成一维的 datasetId → column 映射，
 * 以后接全局参数（参数名 → 字段）时只需要再加一个解析来源，不用改调用方。
 */
export function linkColumn(filter, datasetId) {
  if (!filter) return ''
  const links = filter.links
  if (Array.isArray(links) && links.length) {
    const hit = links.find(item => item && Number(item.datasetId) === Number(datasetId))
    return hit?.column || ''
  }
  return Number(filter.datasetId) === Number(datasetId) ? (filter.column || '') : ''
}

/**
 * 一个筛选器 → 后端条件数组。
 *
 * <p>没填完的条件一律返回空数组：筛选器刚添加、值还空着的时候不能把卡片筛成空表。
 *
 * @param datasetId 这条条件是给哪个数据集的卡用的；不传就按筛选器自己的数据集解析字段
 */
export function filterConditions(filter, datasetId = filter?.datasetId) {
  if (!filter) return []
  const column = linkColumn(filter, datasetId)
  switch (filter.type) {
    case 'select': {
      if (!column) return []
      const all = (filter.values || []).map(String).filter(item => item !== '')
      // 单选只取第一个：界面只显示一个值时，查询不能按好几个过滤
      const values = filter.multiple === false ? all.slice(0, 1) : all
      if (!values.length) return []
      const op = filter.exclude ? 'NOT IN' : 'IN'
      return [{ column, op, value: values }]
    }
    case 'condition': {
      if (!column) return []
      const single = conditionOf(column, filter.op, filter.keyword)
      return single ? [single] : []
    }
    case 'range':
    case 'date':
    case 'quick': {
      if (!column) return []
      const single = rangeOf(column, filter.valueOp, filter.from, filter.to)
      return single ? [single] : []
    }
    case 'combo': {
      const items = (filter.conditions || [])
        .map(item => conditionOf(item.column, item.op, item.value))
        .filter(Boolean)
      // 后端 where 只支持 AND 拼接；OR 目前只在单条件时等价
      return items
    }
    default: return []
  }
}

/**
 * 这个筛选器会不会作用到某张卡：能解析出字段，且落在作用范围内。
 *
 * <p>`scope === 'cards'` 但 cardIds 全是失效 ID（卡片删了重建、AI 重新生成了看板，
 * 旧 ID 就永远匹配不上）时，整条筛选会静默失效——界面上看着筛了，数字却和没筛一样。
 * 这种情况按「全部卡片」处理，宁可筛宽一点也不筛空。
 */
export function filterAppliesTo(filter, datasetId, cardId) {
  if (!filter) return false
  // 配了 links 就以 links 为准：没链上的数据集一律不作用
  if (!linkColumn(filter, datasetId)) return false
  if (filter.scope === 'cards') {
    const ids = filter.cardIds || []
    if (!ids.length) return true
    if (cardId == null) return false
    return ids.some(id => Number(id) === Number(cardId))
  }
  return true
}

/** 某张卡该带上的全部筛选条件（卡片自己的筛选在外层拼）。 */
export function dashboardConditions(filters, datasetId, cardId) {
  return (filters || [])
    .filter(item => filterAppliesTo(item, datasetId, cardId))
    .flatMap(item => filterConditions(item, datasetId))
}

/**
 * 把筛选器的默认值套进运行时值。
 *
 * <p>只在打开看板时套一次：之后用户怎么改都以运行时为准，不回写看板配置。
 * 日期支持动态默认（最近 30 天这类），每次打开按当天重算，不会停在配置那天的日期。
 *
 * <p>快捷日期区间是例外：它的语义就是「相对今天」，所以不管有没有配默认值，
 * 每次打开都要按当天把起止重算一遍——否则上个月存的「最近 30 天」到今天就变成
 * 一段固定的死区间了。
 */
export function withFilterDefaults(filter, today = new Date()) {
  if (!filter) return null
  const next = { ...filter }
  const defaults = filter.defaults

  if (next.type === 'quick') {
    // 默认值优先；没配默认值就沿用配置里存的那个周期
    const key = defaults?.enabled && defaults.quick ? defaults.quick : next.quick
    next.quick = key && quickAllowed(next, key) ? key : ''
    const [from, to] = next.quick ? quickRange(next.quick, today) : ['', '']
    next.from = from
    next.to = to
    return next
  }

  if (!defaults?.enabled) return next
  switch (next.type) {
    case 'select':
      next.values = (defaults.values || []).map(String)
      break
    case 'condition':
      next.keyword = defaults.keyword == null ? '' : String(defaults.keyword)
      break
    case 'range':
      next.from = defaults.from ?? ''
      next.to = defaults.to ?? ''
      break
    case 'date': {
      if (defaults.quick) {
        const [from, to] = quickRange(defaults.quick, today)
        next.quick = defaults.quick
        next.from = from
        next.to = to
      } else {
        next.quick = ''
        next.from = defaults.from ?? ''
        next.to = defaults.to ?? ''
      }
      break
    }
    // 组合条件没有运行期控件，配置里的条件本身就是默认生效的
    default:
      break
  }
  return next
}

/** 整组筛选器套默认值：浏览页初始化 runtimeFilters 时调用。 */
export function applyFilterDefaults(filters, today = new Date()) {
  return (filters || []).filter(Boolean).map(item => withFilterDefaults(item, today))
}

/** 筛选器名字：没起名就用字段名。 */
export function filterName(filter) {
  return filter?.name || filter?.column || '筛选器'
}

/** 筛选栏上的一句话摘要，用于「已生效」的提示和只读页。 */
export function filterSummary(filter) {
  const name = filterName(filter)
  switch (filter?.type) {
    case 'select': {
      const values = filter.values || []
      if (!values.length) return `${name}：全部`
      const text = values.length > 3 ? `${values.slice(0, 3).join('、')} 等 ${values.length} 项` : values.join('、')
      return `${name}${filter.exclude ? ' 排除 ' : '：'}${text}`
    }
    case 'condition': {
      const op = CONDITION_OPS.find(item => item.value === filter.op)?.label || '包含'
      return `${name} ${op} ${filter.keyword || ''}`.trim()
    }
    case 'range':
    case 'date': {
      const op = RANGE_OPS.find(item => item.value === filter.valueOp)?.label || '区间'
      if (filter.valueOp === 'BETWEEN') {
        if (!filter.from && !filter.to) return `${name}：全部`
        return `${name}：${filter.from || '不限'} ~ ${filter.to || '不限'}`
      }
      if (filter.valueOp === 'IS NULL' || filter.valueOp === 'IS NOT NULL') return `${name} ${op}`
      return `${name} ${op} ${filter.from || filter.to || ''}`.trim()
    }
    case 'quick': {
      const label = quickLabel(filter)
      if (label === '全部') return `${name}：全部`
      const [from, to] = filter.from && filter.to ? [filter.from, filter.to] : ['', '']
      return from ? `${name}：${label}（${from} ~ ${to}）` : `${name}：${label}`
    }
    case 'combo': {
      const count = (filter.conditions || []).filter(item => item.column && item.value).length
      return count ? `${name}：${count} 个条件` : `${name}：未配置`
    }
    default: return name
  }
}
