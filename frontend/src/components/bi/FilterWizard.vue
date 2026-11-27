<script setup>
/**
 * 新建 / 编辑看板筛选器：类型 → 属性配置 → 联动，三步。
 *
 * <p>结构参考观远 BI 的「新建筛选器」：先挑类型，再配属性（左边设置、右边看这个字段
 * 有哪些值），最后决定作用到哪些卡片。类型只保留我们查询层能落地的几种。
 */
import { computed, ref, watch } from 'vue'
import {
  CalendarDays, CheckSquare, ChevronLeft, CornerDownRight, Crosshair, GitBranch, Type
} from 'lucide-vue-next'
import { api } from '../../api'
import FilterValues from './FilterValues.vue'
import {
  CONDITION_OPS, FILTER_SCOPES, FILTER_TYPES, QUICK_RANGES, RANGE_OPS,
  blankDefaults, blankFilter, filterName, quickRange
} from './biFilters'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  /** 传进来就是编辑，null 就是新建。 */
  filter: { type: Object, default: null },
  datasets: { type: Array, default: () => [] },
  cards: { type: Array, default: () => [] }
})
const emit = defineEmits(['update:modelValue', 'submit'])

/** 0=类型 1=属性配置 2=联动 */
const step = ref(0)
const draft = ref(blankFilter())
const columns = ref([])
const loading = ref(false)
/** 右侧「字段内容」：只是给人看这个字段有哪些值，不参与筛选 */
const previewValues = ref([])
const previewLoading = ref(false)

const ICONS = {
  select: CheckSquare,
  condition: Type,
  range: Crosshair,
  date: CalendarDays,
  combo: GitBranch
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

/** 同数据集的卡片：联动那一步要在这里挑。 */
const siblingCards = computed(() =>
  props.cards.filter(card => Number(card.datasetId) === Number(draft.value.datasetId)))

const NUMERIC = /INT|DECIMAL|NUMERIC|DOUBLE|FLOAT|REAL|NUMBER/i
const TEMPORAL = /DATE|TIME/i

function columnKind(dataType) {
  if (TEMPORAL.test(String(dataType || ''))) return 'date'
  if (NUMERIC.test(String(dataType || ''))) return 'number'
  return 'text'
}

/** 范围 / 日期筛选器优先列出同类型字段，省得在下拉里翻。 */
const fieldOptions = computed(() => {
  const list = columns.value.map(column => ({ ...column, kind: columnKind(column.dataType) }))
  const wanted = draft.value.type === 'range' ? 'number' : (draft.value.type === 'date' ? 'date' : null)
  if (!wanted) return list
  return [...list.filter(item => item.kind === wanted), ...list.filter(item => item.kind !== wanted)]
})

function reset() {
  draft.value = props.filter ? { ...blankFilter(props.filter.type), ...props.filter } : blankFilter()
  // 老配置里没有 defaults：补一份完整骨架，模板里就不用到处判空
  draft.value.defaults = { ...blankDefaults(), ...(draft.value.defaults || {}) }
  previewValues.value = []
  if (props.filter) {
    // 编辑已有筛选器：跳过类型选择，直接到属性配置
    step.value = 1
    loadColumns(props.filter.datasetId)
  } else {
    step.value = 0
    columns.value = []
  }
  loadPreview()
}

watch(() => props.modelValue, value => {
  if (value) reset()
}, { immediate: true })

async function loadColumns(datasetId) {
  columns.value = []
  if (datasetId == null) return
  loading.value = true
  try {
    const detail = await api(`/datasets/${datasetId}`)
    columns.value = detail.columns || []
  } catch {
    columns.value = []
  } finally {
    loading.value = false
  }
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

/** 快捷日期：点一下就把起止算出来，仍然可以再手改。 */
function applyQuick(value) {
  draft.value.quick = value
  const [from, to] = quickRange(value)
  draft.value.from = from
  draft.value.to = to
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

// ---------------------------------------------------------------- 默认值
/** 默认值的三种状态：未设置 / 固定值 / 动态日期（只有日期筛选器有动态） */
const defaultMode = computed(() => {
  const defaults = draft.value.defaults
  if (!defaults?.enabled) return ''
  return defaults.quick ? 'quick' : 'fixed'
})

function setDefaultMode(mode) {
  const defaults = draft.value.defaults
  if (!mode) {
    draft.value.defaults = { ...blankDefaults() }
    return
  }
  defaults.enabled = true
  if (mode === 'quick') {
    defaults.quick = defaults.quick || 'last30'
    defaults.from = ''
    defaults.to = ''
  } else {
    defaults.quick = ''
  }
}

const canNext = computed(() => {
  if (step.value === 0) return !!draft.value.type
  const draftValue = draft.value
  if (draftValue.datasetId == null) return false
  // 组合条件没有单一字段，条件行在下面自己配
  if (draftValue.type === 'combo') return true
  return !!draftValue.column
})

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
  if (result.defaults.enabled) {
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
          <span>联动字段</span>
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

          <!-- 日期：快捷 + 自定义区间 -->
          <template v-else-if="draft.type === 'date'">
            <div class="bi-fw2-field">
              <span>快捷</span>
              <div class="bi-quick-ranges">
                <button v-for="item in QUICK_RANGES" :key="item.value" type="button"
                        class="bi-quick-chip" :class="{ active: draft.quick === item.value }"
                        @click="applyQuick(item.value)">{{ item.label }}</button>
              </div>
            </div>
            <div class="bi-fw2-field">
              <span>区间</span>
              <div class="bi-fw2-inline">
                <input v-model="draft.from" class="input-control" type="date" aria-label="开始日期">
                <span class="bi-filter-tilde">~</span>
                <input v-model="draft.to" class="input-control" type="date" aria-label="结束日期">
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

          <!-- 默认值：一个下拉决定「未设置 / 固定值 / 动态日期」，值另起一行 -->
          <label v-if="draft.type !== 'combo'" class="bi-fw2-field">
            <span>默认值</span>
            <cdc-select :model-value="defaultMode" @update:model-value="setDefaultMode">
              <cdc-option value="" label="未设置"/>
              <cdc-option value="fixed" label="固定值"/>
              <cdc-option v-if="draft.type === 'date'" value="quick" label="动态日期"/>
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
            <span>动态日期</span>
            <cdc-select v-model="draft.defaults.quick">
              <cdc-option v-for="item in QUICK_RANGES" :key="item.value" :label="item.label" :value="item.value"/>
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

    <!-- 第三步：联动 -->
    <div v-else class="bi-filter-form">
      <div class="bi-filter-row">
        <span class="bi-filter-label">作用范围</span>
        <cdc-radio-group v-model="draft.scope">
          <cdc-radio-button v-for="item in FILTER_SCOPES" :key="item.value" :value="item.value">
            {{ item.label }}
          </cdc-radio-button>
        </cdc-radio-group>
      </div>

      <div v-if="draft.scope === 'cards'" class="bi-filter-row">
        <span class="bi-filter-label">卡片</span>
        <div class="bi-filter-cards">
          <label v-for="card in siblingCards" :key="card._k || card.id" class="bi-filter-card">
            <input type="checkbox" :checked="(draft.cardIds || []).some(id => Number(id) === Number(card.id))"
                   @change="toggleCard(card.id)">
            <span>{{ card.title || card.type }}</span>
          </label>
          <p v-if="!siblingCards.length" class="form-help">这个数据集还没有别的卡片。</p>
        </div>
      </div>

      <p class="form-help">
        筛选器只作用于<strong>同数据集</strong>的卡片：换数据集不会影响别人的看板。
      </p>
    </div>

    <template #footer>
      <button v-if="step > 0" class="btn btn-ghost" @click="back">
        <ChevronLeft :size="13"/>上一步
      </button>
      <span style="flex:1"/>
      <button class="btn btn-ghost" @click="open = false">取消</button>
      <button v-if="step < 2" class="btn btn-primary" :disabled="!canNext" @click="next">下一步</button>
      <button v-else class="btn btn-primary" :disabled="!draft.datasetId" @click="submit">保存</button>
    </template>
  </cdc-modal>
</template>
