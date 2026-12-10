<script setup>
/**
 * 新建 / 编辑看板筛选器：类型 → 属性配置 → 联动，三步。
 *
 * <p>结构参考观远 BI 的「新建筛选器」：先挑类型，再配属性（左边设置、右边看这个字段
 * 有哪些值），最后决定作用到哪些卡片。类型只保留我们查询层能落地的几种。
 */
import { computed, ref, watch } from 'vue'
import {
  BarChart3, CalendarDays, CalendarRange, CheckSquare, ChevronLeft, CornerDownRight, Crosshair, GitBranch,
  Search, Type
} from 'lucide-vue-next'
import { api } from '../../api'
import FilterValues from './FilterValues.vue'
import {
  CONDITION_OPS, FILTER_TYPES, QUICK_RANGES, RANGE_OPS,
  allQuickOptions, blankDefaults, blankFilter, filterAppliesTo, filterName, linkColumn, quickRange
} from './biFilters'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  /** 传进来就是编辑，null 就是新建。 */
  filter: { type: Object, default: null },
  datasets: { type: Array, default: () => [] },
  cards: { type: Array, default: () => [] },
  /** 看板上已有的筛选器：用来标出「这张卡已经被别的筛选器管着了」。 */
  filters: { type: Array, default: () => [] }
})
const emit = defineEmits(['update:modelValue', 'submit'])

/** 0=类型 1=属性配置 2=联动 */
const step = ref(0)
const draft = ref(blankFilter())
/** 各数据集的字段表，按需懒加载并缓存：第三步要同时看几个数据集的字段。 */
const columnsByDataset = ref({})
const loading = ref(false)
/** 右侧「字段内容」：只是给人看这个字段有哪些值，不参与筛选 */
const previewValues = ref([])
/** 第三步的卡片 / 字段搜索词。声明在 reset 之前：immediate watcher 会在 setup 中途就调到它。 */
const cardQuery = ref('')
const fieldQuery = ref('')
const previewLoading = ref(false)

const ICONS = {
  select: CheckSquare,
  condition: Type,
  range: Crosshair,
  date: CalendarDays,
  quick: CalendarRange,
  combo: GitBranch
}

/** 关联字段列表里的类型图标：一眼看出这个字段能不能配当前类型的筛选器。 */
const KIND_ICONS = {
  text: Type,
  number: BarChart3,
  date: CalendarDays
}

const open = computed({
  get: () => props.modelValue,
  set: value => emit('update:modelValue', value)
})

/** 只能筛看板里真正用到的数据集，选别的没有意义。 */
const usableDatasets = computed(() => {
  const used = new Set(props.cards.map(card => card.datasetId).filter(id => id != null))
  return props.datasets.filter(item => used.has(item.id))
})

/** 筛选器自己绑的那个数据集的字段：第二步选关联字段、右侧字段内容都用它。 */
const columns = computed(() => columnsByDataset.value[draft.value.datasetId] || [])

const NUMERIC = /INT|DECIMAL|NUMERIC|DOUBLE|FLOAT|REAL|NUMBER/i
const TEMPORAL = /DATE|TIME/i

function columnKind(dataType) {
  if (TEMPORAL.test(String(dataType || ''))) return 'date'
  if (NUMERIC.test(String(dataType || ''))) return 'number'
  return 'text'
}

function withKind(list) {
  return (list || []).map(column => ({ ...column, kind: columnKind(column.dataType) }))
}

/** 按筛选器类型把兼容的字段排前面，其余照样能选。 */
function sortByType(list) {
  const wanted = draft.value.type === 'range' ? 'number'
    : (draft.value.type === 'date' || draft.value.type === 'quick' ? 'date' : null)
  if (!wanted) return list
  return [...list.filter(item => item.kind === wanted), ...list.filter(item => item.kind !== wanted)]
}

/** 范围 / 日期 / 快捷日期区间优先列出同类型字段，省得在下拉里翻。 */
const fieldOptions = computed(() => sortByType(withKind(columns.value)))

function reset() {
  draft.value = props.filter ? { ...blankFilter(props.filter.type), ...props.filter } : blankFilter()
  // 老配置里没有 defaults：补一份完整骨架，模板里就不用到处判空
  draft.value.defaults = { ...blankDefaults(), ...(draft.value.defaults || {}) }
  // 老配置没有 options（那时还没有快捷日期区间类型）：空数组按「全部可选」处理，这里补成显式列表
  if (draft.value.type === 'quick' && !draft.value.options?.length) {
    draft.value.options = allQuickOptions()
  }
  draft.value.links = Array.isArray(draft.value.links) ? draft.value.links : []
  previewValues.value = []
  cardQuery.value = ''
  fieldQuery.value = ''
  if (props.filter) {
    // 编辑已有筛选器：跳过类型选择，直接到属性配置
    step.value = 1
    loadColumns(props.filter.datasetId)
  } else {
    step.value = 0
  }
  loadPreview()
}

watch(() => props.modelValue, value => {
  if (value) reset()
}, { immediate: true })

/** 拉某个数据集的字段表；已拉过就不再请求。 */
async function loadColumns(datasetId) {
  if (datasetId == null) return
  if (columnsByDataset.value[datasetId]) return
  loading.value = true
  try {
    const detail = await api(`/datasets/${datasetId}`)
    columnsByDataset.value = { ...columnsByDataset.value, [datasetId]: detail.columns || [] }
  } catch {
    columnsByDataset.value = { ...columnsByDataset.value, [datasetId]: [] }
  } finally {
    loading.value = false
  }
}

/** 第三步要把几个数据集的字段都摆出来。 */
function ensureColumns(datasetIds) {
  datasetIds.filter(id => id != null).forEach(id => loadColumns(id))
}

/** 右侧「字段内容」：只取前 50 个值，够看清这个字段长什么样 */
async function loadPreview() {
  previewValues.value = []
  const { datasetId, column } = draft.value
  if (datasetId == null || !column) return
  previewLoading.value = true
  try {
    const result = await api(`/bi/datasets/${datasetId}/values?column=${encodeURIComponent(column)}&limit=50`)
    if (draft.value.column === column) previewValues.value = result.values || []
  } catch {
    previewValues.value = []
  } finally {
    previewLoading.value = false
  }
}

/**
 * 第一步选类型：换类型要把该类型专属的取值清掉，否则范围筛选器会带着上一个类型的 values。
 * 数据集/字段/名称留着——用户可能只是想换个呈现方式。
 */
function chooseType(type) {
  if (type !== draft.value.type) {
    const keep = {
      datasetId: draft.value.datasetId,
      column: draft.value.column,
      name: draft.value.name,
      defaults: draft.value.defaults
    }
    const next = { ...blankFilter(type), ...keep }
    next.defaults = { ...blankDefaults(), ...(keep.defaults || {}) }
    // 快捷日期区间：可选周期要有一份显式列表，否则「可选项」那一栏是空的
    if (type === 'quick') next.options = allQuickOptions()
    draft.value = next
  }
  step.value = 1
}

function setDataset(datasetId) {
  draft.value.datasetId = datasetId
  draft.value.column = ''
  draft.value.name = ''
  draft.value.values = []
  draft.value.conditions = []
  draft.value.defaults = { ...blankDefaults(), ...draft.value.defaults, values: [], from: '', to: '', quick: '' }
  previewValues.value = []
  loadColumns(datasetId)
}

function setColumn(column) {
  draft.value.column = column
  // 没手动改过名字就跟着字段走
  if (!draft.value.name || draft.value.name === draft.value.column) draft.value.name = column
  draft.value.defaults = { ...blankDefaults(), ...draft.value.defaults, values: [], from: '', to: '', quick: '' }
  loadPreview()
}

/** 快捷日期区间：勾选使用者能点选的周期。至少留一个，全空等于这个筛选器没法用。 */
function toggleOption(value) {
  const options = draft.value.options || []
  const next = options.includes(value)
    ? options.filter(item => item !== value)
    : [...options, value]
  if (!next.length) return
  draft.value.options = next
  // 默认周期被取消勾选了就一起清掉，否则会存下一个选不到的默认值
  if (draft.value.defaults.quick && !next.includes(draft.value.defaults.quick)) {
    draft.value.defaults.quick = ''
  }
}

function addCondition() {
  draft.value.conditions = [...(draft.value.conditions || []), { column: '', op: 'CONTAINS', value: '' }]
}

function removeCondition(index) {
  draft.value.conditions = draft.value.conditions.filter((_, i) => i !== index)
}

function toggleCard(cardId) {
  const ids = draft.value.cardIds || []
  draft.value.cardIds = ids.some(id => Number(id) === Number(cardId))
    ? ids.filter(id => Number(id) !== Number(cardId))
    : [...ids, cardId]
}

// ---------------------------------------------------------------- 第三步：联动
/** 自动关联卡片：开着就是「联动数据集的全部卡片」，关掉才手动挑。 */
const autoLink = computed({
  get: () => draft.value.scope !== 'cards',
  set: value => {
    draft.value.scope = value ? 'dataset' : 'cards'
    if (!value && !draft.value.cardIds?.length) {
      // 关掉自动关联时默认全选，省得使用者从零开始勾
      draft.value.cardIds = props.cards.map(card => card.id).filter(id => id != null)
    }
  }
})

/** 卡片按数据集分组：跨数据集联动时要一眼看出哪张卡属于哪个数据集。 */
const cardGroups = computed(() => {
  const word = cardQuery.value.trim().toLowerCase()
  const groups = new Map()
  for (const card of props.cards) {
    const title = String(card.title || card.type || '')
    if (word && !title.toLowerCase().includes(word)) continue
    const key = card.datasetId == null ? 'none' : String(card.datasetId)
    if (!groups.has(key)) groups.set(key, { datasetId: card.datasetId, cards: [] })
    groups.get(key).cards.push(card)
  }
  return [...groups.values()]
})

const visibleCards = computed(() => cardGroups.value.flatMap(group => group.cards))

const allCardsChecked = computed(() => {
  if (!visibleCards.value.length) return false
  // 自动关联时联动数据集的卡片全都算在内，全选框要如实打勾
  if (autoLink.value) return true
  return visibleCards.value.every(card =>
    (draft.value.cardIds || []).some(id => Number(id) === Number(card.id)))
})

/** 全选只作用于当前搜索结果，和取值面板同一套规则。 */
function toggleAllCards() {
  const ids = draft.value.cardIds || []
  const visible = visibleCards.value.map(card => card.id).filter(id => id != null)
  if (allCardsChecked.value) {
    draft.value.cardIds = ids.filter(id => !visible.some(v => Number(v) === Number(id)))
    return
  }
  draft.value.cardIds = [...new Set([...ids, ...visible])]
}

/** 这张卡在不在作用范围内（自动关联 = 全部；否则看勾选）。 */
function cardInScope(card) {
  if (autoLink.value) return true
  return (draft.value.cardIds || []).some(id => Number(id) === Number(card.id))
}

/** 这张卡是不是已经被别的筛选器管着了（同一数据集、同一字段）。 */
function filteredElsewhere(card) {
  const mine = linkColumn(draft.value, card.datasetId)
  if (!mine) return false   // 自己还没链上这个数据集，谈不上「已经被管着」
  return (props.filters || []).some(item =>
    item && item.id !== draft.value.id
    && filterAppliesTo(item, card.datasetId, card.id)
    && linkColumn(item, card.datasetId) === mine)
}

/** 作用范围内的数据集：第三步要给每个都挑一个关联字段。 */
const targetDatasets = computed(() => {
  const ids = new Set(props.cards.filter(cardInScope).map(card => card.datasetId).filter(id => id != null))
  if (draft.value.datasetId != null) ids.add(draft.value.datasetId)
  return [...ids].map(id => ({
    datasetId: id,
    name: datasetNameOf(id) || `#${id}`,
    columns: sortByType(withKind(columnsByDataset.value[id]))
  }))
})

/** 某个数据集当前链的字段。 */
function linkColumnOf(datasetId) {
  return (draft.value.links || []).find(item => Number(item.datasetId) === Number(datasetId))?.column || ''
}

/** 同名字段：默认按筛选器自己的字段名去目标数据集里找，找不到才让使用者挑。 */
function sameNameColumn(datasetId) {
  const name = draft.value.column
  if (!name) return ''
  const list = columnsByDataset.value[datasetId] || []
  const hit = list.find(item => String(item.name).toLowerCase() === String(name).toLowerCase())
  return hit ? hit.name : ''
}

function setLink(datasetId, column) {
  const links = (draft.value.links || []).filter(item => Number(item.datasetId) !== Number(datasetId))
  if (column) links.push({ datasetId, column })
  draft.value.links = links
}

/**
 * 联动默认走「同名字段」：目标数据集的字段表到位后，没被手动改过的数据集自动对齐。
 *
 * <p>手动改过的数据集记在 `manualDatasets` 里，之后换字段名也不会被覆盖——
 * 否则用户挑好的映射会在下一次刷新时被同名字段顶掉。
 */
const manualDatasets = ref(new Set())
watch([targetDatasets, () => draft.value.column], () => {
  const groups = targetDatasets.value
  ensureColumns(groups.map(group => group.datasetId))
  for (const group of groups) {
    if (!(columnsByDataset.value[group.datasetId] || []).length) continue
    if (manualDatasets.value.has(Number(group.datasetId))) continue
    const same = sameNameColumn(group.datasetId)
    if (linkColumnOf(group.datasetId) !== same) setLink(group.datasetId, same)
  }
}, { immediate: true })

/** 使用者手动挑了字段：这个数据集以后不再被同名字段自动覆盖。 */
function chooseLink(datasetId, column) {
  manualDatasets.value = new Set([...manualDatasets.value, Number(datasetId)])
  setLink(datasetId, column)
}

/** 这个数据集没有同名字段、也没手动选过：提示一下。 */
function noSameName(datasetId) {
  return !!draft.value.column && !sameNameColumn(datasetId) && !linkColumnOf(datasetId)
}

/** 选中的字段类型和筛选器类型对不上时给个提醒，不拦着选。 */
const fieldMismatch = computed(() => {
  const column = columns.value.find(item => item.name === draft.value.column)
  if (!column) return ''
  const kind = columnKind(column.dataType)
  if (draft.value.type === 'range' && kind !== 'number') return '范围筛选器通常绑定数值字段。'
  if ((draft.value.type === 'date' || draft.value.type === 'quick') && kind !== 'date') {
    return '日期筛选器通常绑定日期字段。'
  }
  return ''
})

/** 右栏按数据集分块；字段搜索对每一块都生效。 */
const linkFieldGroups = computed(() => {
  const word = fieldQuery.value.trim().toLowerCase()
  return targetDatasets.value.map(group => ({
    ...group,
    fields: word
      ? group.columns.filter(item => String(item.name).toLowerCase().includes(word))
      : group.columns
  }))
})

const linkedCount = computed(() => (autoLink.value
  ? props.cards.filter(card => card.datasetId != null).length
  : (draft.value.cardIds || []).length))

const linkedFieldCount = computed(() =>
  targetDatasets.value.filter(group => linkColumnOf(group.datasetId)).length)

function clearLink() {
  draft.value.links = []
  draft.value.cardIds = []
  draft.value.scope = 'dataset'
  manualDatasets.value = new Set()
}

// ---------------------------------------------------------------- 默认值
/**
 * 默认值的三种状态：未设置 / 固定值 / 动态日期。
 *
 * <p>快捷日期区间只有「未设置 / 指定周期」两种：它的值本来就是周期，
 * 再套一层「固定值」只会让同一个周期列表在页面上出现第二次。
 */
const defaultMode = computed(() => {
  const defaults = draft.value.defaults
  if (!defaults?.enabled) return ''
  return defaults.quick ? 'quick' : 'fixed'
})

/** 默认值下拉的可选项：快捷日期区间不提供「固定值」。 */
const defaultModeOptions = computed(() => {
  if (draft.value.type === 'quick') {
    return [{ value: '', label: '未设置' }, { value: 'quick', label: '指定周期' }]
  }
  const options = [{ value: '', label: '未设置' }, { value: 'fixed', label: '固定值' }]
  if (draft.value.type === 'date') options.push({ value: 'quick', label: '动态日期' })
  return options
})

/** 快捷日期区间：默认值只能从已勾选的可选项里挑。 */
const defaultQuickOptions = computed(() =>
  QUICK_RANGES.filter(item => (draft.value.options || []).includes(item.value)))

function setDefaultMode(mode) {
  const defaults = draft.value.defaults
  if (!mode) {
    draft.value.defaults = { ...blankDefaults() }
    return
  }
  defaults.enabled = true
  if (mode === 'quick') {
    // 快捷日期区间只能落在可选周期里；日期的动态值没有这个限制
    const first = draft.value.type === 'quick'
      ? (draft.value.options || [])[0]
      : (defaults.quick || 'last30')
    defaults.quick = defaults.quick && (draft.value.type !== 'quick' || (draft.value.options || []).includes(defaults.quick))
      ? defaults.quick
      : (first || 'last30')
    defaults.from = ''
    defaults.to = ''
  } else {
    defaults.quick = ''
  }
}

const canNext = computed(() => {
  if (step.value === 0) return !!draft.value.type
  // 第二步要能定下「筛哪个字段」：数据集 + 关联字段；组合条件没有单一字段
  if (draft.value.datasetId == null) return false
  if (draft.value.type === 'combo') return true
  return !!draft.value.column
})

/** 最后一步要能落库：有数据集、有字段，关掉自动关联时至少勾一张卡。 */
const canSave = computed(() => {
  if (draft.value.datasetId == null) return false
  if (draft.value.type === 'combo') return true
  if (!draft.value.column) return false
  return autoLink.value || (draft.value.cardIds || []).length > 0
})

function datasetNameOf(id) {
  return props.datasets.find(item => Number(item.id) === Number(id))?.name || ''
}

function next() {
  if (!canNext.value) return
  step.value = Math.min(2, step.value + 1)
}

function back() {
  step.value = Math.max(0, step.value - 1)
}

function submit() {
  const result = { ...draft.value, defaults: { ...draft.value.defaults } }
  if (!result.name) result.name = filterName(result)
  // 默认值同时写进筛选器当前值：编辑器预览和筛选栏首屏才看得到效果。
  // 动态日期存一份当天算出来的区间，运行期还会按当天重算。
  if (result.type === 'quick') {
    // 快捷日期区间：当前值就是默认周期，没配默认值就是「全部」
    const key = result.defaults.enabled ? result.defaults.quick : ''
    result.quick = key || ''
    const [from, to] = key ? quickRange(key) : ['', '']
    result.from = from
    result.to = to
    result.valueOp = 'BETWEEN'
  } else if (result.defaults.enabled) {
    if (result.type === 'select') result.values = [...(result.defaults.values || [])]
    if (result.type === 'condition') result.keyword = result.defaults.keyword
    if (result.type === 'range') {
      result.from = result.defaults.from
      result.to = result.defaults.to
    }
    if (result.type === 'date') {
      if (result.defaults.quick) {
        const [from, to] = quickRange(result.defaults.quick)
        result.quick = result.defaults.quick
        result.from = from
        result.to = to
      } else {
        result.quick = ''
        result.from = result.defaults.from
        result.to = result.defaults.to
      }
    }
  }
  // 单选只留一个值，否则界面上看着选了一个、查询却按好几个过滤
  if (result.type === 'select' && !result.multiple) {
    result.values = (result.values || []).slice(0, 1)
    result.defaults.values = (result.defaults.values || []).slice(0, 1)
  }
  // 联动只留作用范围内的数据集：卡片被取消勾选后，那个数据集的映射就不该再落库
  const inScope = new Set(targetDatasets.value.map(group => Number(group.datasetId)))
  result.links = (result.links || [])
    .filter(item => item && item.column && inScope.has(Number(item.datasetId)))
    .map(item => ({ datasetId: item.datasetId, column: item.column }))
  emit('submit', result)
  open.value = false
}
</script>

<template>
  <cdc-modal v-model="open" :title="filter ? '编辑筛选器' : '新建筛选器'" width="min(820px,96vw)">
    <cdc-steps :active="step">
      <cdc-step title="类型"/>
      <cdc-step title="属性配置"/>
      <cdc-step title="联动"/>
    </cdc-steps>

    <!-- 第一步：类型 -->
    <div v-if="step === 0" class="bi-filter-types">
      <button v-for="item in FILTER_TYPES" :key="item.value" type="button"
              class="bi-filter-type" :class="{ active: draft.type === item.value }"
              @click="chooseType(item.value)">
        <component :is="ICONS[item.value]" :size="22"/>
        <span>{{ item.label }}</span>
      </button>
    </div>

    <!-- 第二步：属性配置 -->
    <div v-else-if="step === 1" class="bi-fw2">
      <div class="bi-fw2-top">
        <label class="bi-fw2-field">
          <span>数据集</span>
          <cdc-select :model-value="draft.datasetId" placeholder="选择数据集" @update:model-value="setDataset">
            <cdc-option v-for="item in usableDatasets" :key="item.id" :label="item.name" :value="item.id"/>
          </cdc-select>
        </label>
        <label class="bi-fw2-field">
          <span>关联字段</span>
          <cdc-select :model-value="draft.column" filterable
                      :placeholder="loading ? '加载字段…' : '选择字段'" @update:model-value="setColumn">
            <cdc-option v-for="column in fieldOptions" :key="column.name"
                        :label="`${column.name}  ·  ${column.dataType}`" :value="column.name"/>
          </cdc-select>
        </label>
      </div>

      <div class="bi-fw2-body">
        <div class="bi-fw2-main">
          <label class="bi-fw2-field">
            <span>名称</span>
            <cdc-input v-model="draft.name" :placeholder="draft.column || '筛选器名称'"/>
          </label>

          <!-- 选择：单选/多选 + 排除 -->
          <template v-if="draft.type === 'select'">
            <div class="bi-fw2-field">
              <span>选择类型</span>
              <div class="bi-fw2-inline">
                <cdc-radio-group :model-value="draft.multiple ? 'multi' : 'single'"
                                 @update:model-value="value => (draft.multiple = value === 'multi')">
                  <cdc-radio-button value="single">单选</cdc-radio-button>
                  <cdc-radio-button value="multi">多选</cdc-radio-button>
                </cdc-radio-group>
                <cdc-checkbox v-model="draft.exclude">排除所选</cdc-checkbox>
              </div>
            </div>
          </template>

          <!-- 条件：匹配方式 + 关键词 -->
          <template v-else-if="draft.type === 'condition'">
            <label class="bi-fw2-field">
              <span>匹配方式</span>
              <cdc-select v-model="draft.op">
                <cdc-option v-for="item in CONDITION_OPS" :key="item.value" :label="item.label" :value="item.value"/>
              </cdc-select>
            </label>
            <label class="bi-fw2-field">
              <span>关键词</span>
              <cdc-input v-model="draft.keyword" placeholder="留空则不过滤"/>
            </label>
          </template>

          <!-- 范围：比较方式 + 起止 -->
          <template v-else-if="draft.type === 'range'">
            <label class="bi-fw2-field">
              <span>比较方式</span>
              <cdc-select v-model="draft.valueOp">
                <cdc-option v-for="item in RANGE_OPS" :key="item.value" :label="item.label" :value="item.value"/>
              </cdc-select>
            </label>
            <div v-if="draft.valueOp === 'BETWEEN'" class="bi-fw2-field">
              <span>区间</span>
              <div class="bi-fw2-inline">
                <input v-model="draft.from" class="input-control" type="number" aria-label="起始值" placeholder="起始值">
                <span class="bi-filter-tilde">~</span>
                <input v-model="draft.to" class="input-control" type="number" aria-label="结束值" placeholder="结束值">
              </div>
            </div>
            <div v-else-if="draft.valueOp !== 'IS NULL' && draft.valueOp !== 'IS NOT NULL'" class="bi-fw2-field">
              <span>数值</span>
              <input v-model="draft.from" class="input-control" type="number" aria-label="数值" placeholder="输入数值">
            </div>
          </template>

          <!-- 日期：只给日历区间。快捷周期只在「默认值 → 动态日期」里出现一次 -->
          <template v-else-if="draft.type === 'date'">
            <div class="bi-fw2-field">
              <span>区间</span>
              <div class="bi-fw2-inline">
                <input v-model="draft.from" class="input-control" type="date" aria-label="开始日期">
                <span class="bi-filter-tilde">~</span>
                <input v-model="draft.to" class="input-control" type="date" aria-label="结束日期">
              </div>
            </div>
          </template>

          <!-- 快捷日期区间：勾选使用者能点选的周期，栏上直接平铺成 chips -->
          <template v-else-if="draft.type === 'quick'">
            <div class="bi-fw2-field">
              <span>可选项<cdc-help text="使用者在筛选栏上只能在这几个周期里点选。"/></span>
              <div class="bi-quick-ranges">
                <label v-for="item in QUICK_RANGES" :key="item.value" class="bi-quick-check">
                  <input type="checkbox" :checked="(draft.options || []).includes(item.value)"
                         @change="toggleOption(item.value)">
                  <span>{{ item.label }}</span>
                </label>
              </div>
            </div>
          </template>

          <!-- 组合条件：多行，全部且 -->
          <div v-else-if="draft.type === 'combo'" class="bi-fw2-field">
            <span>条件<cdc-help text="多个条件之间是「且」的关系。"/></span>
            <div class="bi-combo-list">
              <div v-for="(item, index) in draft.conditions" :key="index" class="bi-combo-row">
                <cdc-select :model-value="item.column" filterable placeholder="字段"
                            @update:model-value="value => (item.column = value)">
                  <cdc-option v-for="column in fieldOptions" :key="column.name"
                              :label="column.name" :value="column.name"/>
                </cdc-select>
                <cdc-select :model-value="item.op" placeholder="条件"
                            @update:model-value="value => (item.op = value)">
                  <cdc-option v-for="op in CONDITION_OPS" :key="op.value" :label="op.label" :value="op.value"/>
                </cdc-select>
                <cdc-input v-model="item.value" placeholder="值"/>
                <button type="button" class="bi-filter-x" aria-label="移除条件" @click="removeCondition(index)">
                  <CornerDownRight :size="12"/>
                </button>
              </div>
              <button type="button" class="btn btn-ghost btn-sm" @click="addCondition">+ 添加条件</button>
            </div>
          </div>

          <!-- 允许清除：关掉后使用者不能把筛选器清回「全部」 -->
          <label v-if="draft.type === 'select' || draft.type === 'date' || draft.type === 'quick'"
                 class="bi-fw2-check">
            <cdc-checkbox v-model="draft.clearable">允许清除</cdc-checkbox>
          </label>

          <!-- 默认值：一个下拉决定「未设置 / 固定值 / 动态日期」，值另起一行 -->
          <label v-if="draft.type !== 'combo'" class="bi-fw2-field">
            <span>默认值</span>
            <cdc-select :model-value="defaultMode" @update:model-value="setDefaultMode">
              <cdc-option v-for="item in defaultModeOptions" :key="item.value"
                          :value="item.value" :label="item.label"/>
            </cdc-select>
          </label>

          <div v-if="defaultMode === 'fixed'" class="bi-fw2-field">
            <span>默认值内容</span>
            <FilterValues v-if="draft.type === 'select'"
                          :dataset-id="draft.datasetId" :column="draft.column" :multiple="draft.multiple"
                          :model-value="draft.defaults.values"
                          @update:model-value="value => (draft.defaults.values = value)"/>
            <cdc-input v-else-if="draft.type === 'condition'" v-model="draft.defaults.keyword"
                       placeholder="留空表示默认不过滤"/>
            <div v-else-if="draft.type === 'range'" class="bi-fw2-inline">
              <input v-model="draft.defaults.from" class="input-control" type="number"
                     aria-label="默认起始值" placeholder="起始值">
              <span class="bi-filter-tilde">~</span>
              <input v-model="draft.defaults.to" class="input-control" type="number"
                     aria-label="默认结束值" placeholder="结束值">
            </div>
            <div v-else-if="draft.type === 'date'" class="bi-fw2-inline">
              <input v-model="draft.defaults.from" class="input-control" type="date" aria-label="默认开始日期">
              <span class="bi-filter-tilde">~</span>
              <input v-model="draft.defaults.to" class="input-control" type="date" aria-label="默认结束日期">
            </div>
          </div>

          <label v-if="defaultMode === 'quick'" class="bi-fw2-field">
            <span>{{ draft.type === 'quick' ? '默认周期' : '动态日期' }}</span>
            <cdc-select v-model="draft.defaults.quick">
              <cdc-option v-for="item in (draft.type === 'quick' ? defaultQuickOptions : QUICK_RANGES)"
                          :key="item.value" :label="item.label" :value="item.value"/>
            </cdc-select>
          </label>
        </div>

        <aside class="bi-fw2-side">
          <header class="bi-fw-side-head">
            <span>字段内容</span>
            <small v-if="previewValues.length">前 {{ previewValues.length }} 个值</small>
          </header>
          <div class="bi-fw-side-body">
            <p v-if="!draft.column" class="bi-fw-hint">选择联动字段后这里会列出它的取值。</p>
            <p v-else-if="previewLoading" class="bi-fw-hint">加载中…</p>
            <p v-else-if="!previewValues.length" class="bi-fw-hint">这个字段没有可预览的值。</p>
            <ul v-else class="bi-fw-values">
              <li v-for="(value, index) in previewValues" :key="index" :title="value">{{ value }}</li>
            </ul>
          </div>
        </aside>
      </div>
    </div>

    <!-- 第三步：联动 —— 左边挑目标卡片，右边挑这些卡片对应的关联字段（默认同名字段） -->
    <div v-else class="bi-fw3">
      <section class="bi-fw3-col">
        <header class="bi-fw3-head">
          <span>选择目标卡片</span>
        </header>
        <div class="bi-fw3-search">
          <Search :size="12"/>
          <input v-model="cardQuery" placeholder="搜索" aria-label="搜索卡片">
        </div>
        <div class="bi-fw3-tools">
          <label class="bi-fw3-check">
            <input type="checkbox" :checked="allCardsChecked" :disabled="!visibleCards.length || autoLink"
                   @change="toggleAllCards">
            <span>全选</span>
          </label>
          <span class="bi-fw3-meta">共 {{ visibleCards.length }} 张</span>
        </div>
        <div class="bi-fw3-list">
          <template v-for="group in cardGroups" :key="group.datasetId ?? 'none'">
            <p class="bi-fw3-group">{{ datasetNameOf(group.datasetId) || '未归属数据集' }}</p>
            <label v-for="card in group.cards" :key="card._k || card.id" class="bi-fw3-item"
                   :class="{ 'is-checked': autoLink || (draft.cardIds || []).some(id => Number(id) === Number(card.id)) }">
              <input type="checkbox" :disabled="autoLink"
                     :checked="autoLink || (draft.cardIds || []).some(id => Number(id) === Number(card.id))"
                     @change="toggleCard(card.id)">
              <span class="bi-fw3-item-name">{{ card.title || card.type }}</span>
              <span v-if="filteredElsewhere(card)" class="bi-fw3-badge">筛选器</span>
            </label>
          </template>
          <p v-if="!visibleCards.length" class="bi-fw-hint">
            {{ cards.length ? '没有匹配的卡片。' : '这个看板还没有卡片。' }}
          </p>
        </div>
        <footer class="bi-fw3-foot">
          <label class="bi-fw3-check">
            <input type="checkbox" :checked="autoLink" @change="autoLink = $event.target.checked">
            <span>自动关联卡片</span>
          </label>
          <cdc-help text="开启后作用于联动数据集的全部卡片，新加的卡片也会自动带上；关闭后只作用于上面勾选的卡片。"/>
        </footer>
      </section>

      <section class="bi-fw3-col">
        <header class="bi-fw3-head">
          <span class="is-active">关联字段</span>
          <small class="bi-fw3-sub">默认关联同名字段</small>
        </header>
        <div class="bi-fw3-search">
          <Search :size="12"/>
          <input v-model="fieldQuery" placeholder="搜索字段" aria-label="搜索字段">
        </div>
        <div class="bi-fw3-list">
          <div v-for="group in linkFieldGroups" :key="group.datasetId" class="bi-fw3-fieldgroup">
            <p class="bi-fw3-group">
              {{ group.name }}
              <span v-if="noSameName(group.datasetId)" class="bi-fw3-warn-inline">没有同名字段</span>
            </p>
            <label v-for="column in group.fields" :key="column.name" class="bi-fw3-item"
                   :class="{ 'is-checked': linkColumnOf(group.datasetId) === column.name }">
              <input type="radio" :name="'bi-fw3-field-' + group.datasetId"
                     :checked="linkColumnOf(group.datasetId) === column.name"
                     @change="chooseLink(group.datasetId, column.name)">
              <component :is="KIND_ICONS[column.kind]" :size="13" class="bi-fw3-kind" :class="'is-' + column.kind"/>
              <span class="bi-fw3-item-name">{{ column.name }}</span>
              <span v-if="column.name === draft.column" class="bi-fw3-same">同名</span>
            </label>
            <p v-if="!group.fields.length" class="bi-fw-hint">
              {{ loading ? '加载字段…' : '没有匹配的字段。' }}
            </p>
          </div>
          <p v-if="!linkFieldGroups.length" class="bi-fw-hint">还没有目标卡片。</p>
        </div>
        <p v-if="fieldMismatch" class="bi-fw3-warn">{{ fieldMismatch }}</p>
        <footer class="bi-fw3-foot">
          <button type="button" class="bi-fw3-apply" @click="autoLink = true">应用至同数据集卡片</button>
        </footer>
      </section>
    </div>

    <template #footer>
      <template v-if="step === 2">
        <span class="bi-fw3-summary">
          已选中 {{ linkedCount }} 张卡片，关联 {{ linkedFieldCount }} 个数据集
          <button type="button" class="bi-fw3-clear" @click="clearLink">清除</button>
        </span>
      </template>
      <button v-if="step > 0" class="btn btn-ghost" @click="back">
        <ChevronLeft :size="13"/>上一步
      </button>
      <span style="flex:1"/>
      <button class="btn btn-ghost" @click="open = false">取消</button>
      <button v-if="step < 2" class="btn btn-primary" :disabled="!canNext" @click="next">下一步</button>
      <button v-else class="btn btn-primary" :disabled="!canSave" @click="submit">完成</button>
    </template>
  </cdc-modal>
</template>
