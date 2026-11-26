<script setup>
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { ChevronLeft, ChevronRight } from 'lucide-vue-next'
import { TABLE_ROW_HEIGHTS, formatMetricValue, hasMetricFormat, tableStyle } from './biCards'

const props = defineProps({
  data: { type: Object, default: null },
  /** 卡片配置：分页、每页行数、行序号、密度/竖线/斑马纹/表头都从这里读 */
  options: { type: Object, default: () => ({}) },
  /** 翻页请求进行中：按钮先置灰，避免连点翻好几页 */
  loading: { type: Boolean, default: false }
})

// 分批渲染：一次只挂 100 行，滑到下一批再换窗口。
// 行高与 CSS 的 --table-row-h 同源（由卡片配置的密度决定），占位行撑出的高度才准。
const CHUNK = 100
const VIRTUAL_THRESHOLD = 60

/** 卡片外观配置（密度/竖线/斑马纹/换行/表头），老卡片缺键时自动走默认值。 */
const look = computed(() => tableStyle(props.options))
const rowHeight = ref(look.value.rowHeight)
/** 容器类与内联令牌：CSS 只读变量，JS 只写变量，行高不会两边各说各话 */
const boxClass = computed(() => ({
  'is-compact': look.value.density === 'compact',
  'is-comfortable': look.value.density === 'comfortable',
  'is-flat': !look.value.gridLines,
  'is-striped': look.value.striped,
  // 看板数据表固定走参考风格（独立主题，不依赖全站 --table-* 令牌）
  'is-table-ref': true,
  'is-wrap': look.value.wrap,
  'is-resizing': dragging.value != null
}))
const boxStyle = computed(() => {
  const style = { '--table-row-h': `${look.value.rowHeight}px` }
  if (look.value.headerHeight) style['--table-head-h'] = `${look.value.headerHeight}px`
  if (look.value.headerTone === 'muted') style['--table-head-bg'] = 'var(--muted)'
  if (look.value.headerTone === 'brand') style['--table-head-bg'] = 'color-mix(in srgb, var(--brand) 14%, var(--card))'
  return style
})

const columns = computed(() => props.data?.columns || [])
const rows = computed(() => props.data?.rows || [])
/** 开分页就由后端翻页：rows 已经是当前这一页，这里不再切片。 */
const paged = computed(() => props.options?.pagination === true)
const pageSize = computed(() => (Number(props.options?.pageSize) > 0 ? Number(props.options.pageSize) : 50))
const SIZE_OPTIONS = [20, 50, 100, 200]
/** 卡片里存的每页行数可能不在候选里（老配置 / 手改过）：补进下拉，别让它显示成空 */
const sizeOptions = computed(() => {
  const list = SIZE_OPTIONS.slice()
  if (!list.includes(pageSize.value)) list.push(pageSize.value)
  return list.sort((a, b) => a - b)
})
const jump = ref('')
const emit = defineEmits(['page-size', 'page', 'column-widths'])
const showIndex = computed(() => props.options?.showRowIndex === true)
/** 当前页的起点：由服务端返回的 offset 决定，翻页后不会出现本地页码和真实数据错位 */
const offset = computed(() => Math.max(0, Number(props.data?.offset) || 0))
const page = computed(() => Math.floor(offset.value / pageSize.value) + 1)
/** 总行数；-1 表示服务端没算出来（大表 COUNT 超时），分页条退化成上一页/下一页 */
const total = computed(() => {
  const value = Number(props.data?.total)
  return Number.isFinite(value) && value >= 0 ? value : -1
})
const hasMore = computed(() => props.data?.hasMore === true)
const pageCount = computed(() => {
  if (total.value >= 0) return Math.max(1, Math.ceil(total.value / pageSize.value))
  return hasMore.value ? page.value + 1 : page.value
})
const canPrev = computed(() => page.value > 1 && !props.loading)
const canNext = computed(() => (total.value >= 0 ? page.value < pageCount.value : hasMore.value) && !props.loading)
/** 分页时服务端只给一页，没有可虚拟滚动的余量。 */
const source = computed(() => rows.value)

const wrap = ref(null)
const scrollTop = ref(0)

// ---------------------------------------------------------------- 列宽拖拽
/** 一列最窄多少：再窄表头就只剩省略号了，拖到这儿停住 */
const MIN_COL_W = 56
/** 自动换行时行高不固定，就不能再按固定行高做虚拟滚动了；超过这个行数直接截断并提示 */
const WRAP_LIMIT = 1000

/** 列键 = 显示名；重名时补 #2（维度支持拖动换序，用下标做键会串列）。 */
const columnKeys = computed(() => {
  const seen = new Map()
  return columns.value.map(name => {
    const text = String(name ?? '')
    const count = (seen.get(text) || 0) + 1
    seen.set(text, count)
    return count === 1 ? text : `${text}#${count}`
  })
})

/** 拖拽中的临时列宽，松手才抛给上层；没拖的时候读卡片配置。 */
const dragging = ref(null)
const overrides = ref({})
const widths = computed(() => {
  const saved = props.options?.columnWidths || {}
  const result = {}
  columnKeys.value.forEach(key => {
    const raw = overrides.value[key] ?? Number(saved[key])
    if (Number.isFinite(raw) && raw >= MIN_COL_W) result[key] = Math.round(raw)
  })
  return result
})
/** 有自定义列宽才切 table-layout: fixed：auto 布局下 col 宽度只是建议值，长内容会把列撑回去 */
const hasFixedCols = computed(() => Object.keys(widths.value).length > 0)

function colStyle(index) {
  const width = widths.value[columnKeys.value[index]]
  return width ? { width: `${width}px` } : null
}

function startResize(index, event) {
  const ths = [...(wrap.value?.querySelectorAll('thead th') || [])]
  const skip = showIndex.value ? 1 : 0
  // 首次拖拽：把每列的实际宽度都拍下来，fixed 布局才有完整输入。
  // 不要为了「塞进卡片宽度」去等比缩放：列多时会被压到最小宽度，全部变成省略号，
  // 而且缩完总宽又超了容器，白缩一次。保持原宽度，宽出来的照旧横向滚动。
  const base = { ...widths.value }
  ths.slice(skip).forEach((cell, i) => {
    const key = columnKeys.value[i]
    if (key && base[key] == null) base[key] = Math.round(cell.getBoundingClientRect().width)
  })
  overrides.value = base
  dragging.value = { index, key: columnKeys.value[index], startX: event.clientX, base }
  event.currentTarget?.setPointerCapture?.(event.pointerId)
  window.addEventListener('pointermove', onResizeMove, true)
  window.addEventListener('pointerup', endResize, true)
  window.addEventListener('pointercancel', endResize, true)
}

function onResizeMove(event) {
  const state = dragging.value
  if (!state) return
  const dx = event.clientX - state.startX
  const current = state.base[state.key] || MIN_COL_W
  const nextKey = columnKeys.value[state.index + 1]
  if (nextKey && state.base[nextKey] != null) {
    // 和右邻列互相让：一列变宽另一列就变窄，表宽不变，不会把卡片撑出横向滚动条
    const sum = current + state.base[nextKey]
    const width = Math.max(MIN_COL_W, Math.min(sum - MIN_COL_W, current + dx))
    overrides.value = { ...state.base, [state.key]: Math.round(width), [nextKey]: Math.round(sum - width) }
    return
  }
  overrides.value = { ...state.base, [state.key]: Math.max(MIN_COL_W, Math.round(current + dx)) }
}

function endResize() {
  if (!dragging.value) return
  const final = { ...overrides.value }
  dragging.value = null
  overrides.value = {}
  window.removeEventListener('pointermove', onResizeMove, true)
  window.removeEventListener('pointerup', endResize, true)
  window.removeEventListener('pointercancel', endResize, true)
  // 永远发全量映射：上层直接整体覆盖，不用管差量
  emit('column-widths', pruneWidths(final))
}

/** 只留当前还存在的列：字段删掉后配置不会无限长胖。 */
function pruneWidths(raw) {
  const next = {}
  columnKeys.value.forEach(key => {
    const value = Math.round(Number(raw[key]))
    if (Number.isFinite(value) && value >= MIN_COL_W) next[key] = value
  })
  return next
}

/** 双击分隔线：这一列回到自适应，其余列保留自定义宽度。 */
function resetColumn(index) {
  const key = columnKeys.value[index]
  const next = {}
  Object.entries(widths.value).forEach(([name, value]) => { if (name !== key) next[name] = value })
  emit('column-widths', next)
}

/** 换行时行高随内容变，虚拟滚动会算错，所以直接关掉；行太多则截断并提示开分页 */
const virtual = computed(() => !paged.value && !look.value.wrap && source.value.length > VIRTUAL_THRESHOLD)
// 按 100 行对齐：滚动过程中窗口不会一行一行抖，跟着批次走
const start = computed(() => (virtual.value
  ? Math.floor(scrollTop.value / rowHeight.value / CHUNK) * CHUNK
  : 0))
const end = computed(() => (virtual.value
  ? Math.min(source.value.length, start.value + CHUNK)
  : source.value.length))
const tooManyToWrap = computed(() => look.value.wrap && !paged.value && source.value.length > WRAP_LIMIT)
const visibleRows = computed(() => {
  if (virtual.value) return source.value.slice(start.value, end.value)
  return tooManyToWrap.value ? source.value.slice(0, WRAP_LIMIT) : source.value
})
const topPad = computed(() => (virtual.value ? start.value * rowHeight.value : 0))
const bottomPad = computed(() => (virtual.value ? Math.max(0, (source.value.length - end.value) * rowHeight.value) : 0))
/** 行序号接的不是 DOM 下标：翻页和虚拟滚动都要接着上一批数下去。 */
const rowOffset = computed(() => (paged.value ? offset.value : start.value))

/** 页码条：首尾常驻，中间只留当前页左右各一页，其余用省略号，宽度稳定不跳。 */
const pageItems = computed(() => {
  const current = page.value
  // 总数未知时只知道「还有没有下一页」，给一串页码没有意义
  if (total.value < 0) return [current]
  const totalPages = pageCount.value
  if (totalPages <= 7) return Array.from({ length: totalPages }, (_, index) => index + 1)
  const items = [1]
  const from = Math.max(2, current - 1)
  const to = Math.min(totalPages - 1, current + 1)
  if (from > 2) items.push('...')
  for (let i = from; i <= to; i += 1) items.push(i)
  if (to < totalPages - 1) items.push('...')
  items.push(totalPages)
  return items
})

/**
 * 改每页行数：只抛 page-size，由上层写回配置并重新取第一页。
 *
 * <p>不要再顺手抛一次 page——两个事件都会触发上层取数，点一下会发两次一模一样的请求。
 */
function changeSize(value) {
  const next = Number(value)
  if (!Number.isFinite(next) || next <= 0 || next === pageSize.value) return
  emit('page-size', next)
}

function submitJump() {
  const target = Number(jump.value)
  jump.value = ''
  if (!Number.isFinite(target)) return
  goPage(Math.floor(target))
}

/** 翻页只抛事件：数据由上层按 offset 重新取，本地不预演页码。 */
function goPage(next) {
  if (props.loading) return
  const target = total.value >= 0
    ? Math.max(1, Math.min(next, pageCount.value))
    : Math.max(1, next)
  if (target === page.value) return
  emit('page', { offset: (target - 1) * pageSize.value, limit: pageSize.value })
}

/**
 * 数值列右对齐。
 *
 * <p>金额、计数、ID 混在一张表里，全左对齐时位数对不齐，扫一眼根本看不出量级。
 * 抽样前 50 行判断：80% 以上能当数字读的列就右对齐；空值不算样本。
 */
const numeric = computed(() => {
  const result = new Set()
  const sample = rows.value.slice(0, 50)
  if (!sample.length) return result
  columns.value.forEach((_, index) => {
    let hits = 0
    let seen = 0
    for (const row of sample) {
      const value = row[index]
      if (value === null || value === undefined || value === '') continue
      seen += 1
      if (typeof value === 'number' || /^-?\d+(\.\d+)?$/.test(String(value).trim())) hits += 1
    }
    if (seen && hits / seen >= 0.8) result.add(index)
  })
  return result
})

function onScroll(event) {
  scrollTop.value = event.target.scrollTop
}

/** 行高按真实渲染量一次，避免 padding / 边框让偏移越滚越歪。 */
function measure() {
  const row = wrap.value?.querySelector('.bi-table tbody tr.bi-row')
  const height = row?.getBoundingClientRect().height
  if (height && Math.abs(height - rowHeight.value) > 0.5) rowHeight.value = height
}

onMounted(() => {
  // 窗口按 100 行固定，不再随视口高度变化，量一次行高就够了
  nextTick(measure)
})

/**
 * 切密度：行高变了而 scrollTop 不变，等于换了内容位置，看起来会「跳一段」。
 * 先记下当前停在第一行附近的位置，按新行高换算回去，再量一次真实行高。
 */
watch(() => look.value.density, density => {
  const anchor = scrollTop.value / (rowHeight.value || 1)
  rowHeight.value = TABLE_ROW_HEIGHTS[density] || rowHeight.value
  nextTick(() => {
    if (wrap.value) wrap.value.scrollTop = Math.round(anchor * rowHeight.value)
    scrollTop.value = wrap.value?.scrollTop || 0
    measure()
  })
})

watch(rows, () => {
  // 换了一份数据（翻页 / 重新取数）就回到顶部，否则停在上一页的滚动位置
  scrollTop.value = 0
  if (wrap.value) wrap.value.scrollTop = 0
  nextTick(measure)
})

/** 设过数据格式的数值列：列下标 → 字段配置。维度在前、数值在后，和后端 SELECT 顺序一致。 */
const metricFormats = computed(() => {
  const offset = (props.options?.dimensions || []).length
  const map = new Map()
  ;(props.options?.metrics || []).forEach((metric, index) => {
    if (hasMetricFormat(metric)) map.set(offset + index, metric)
  })
  return map
})

function cell(value) {
  if (value === null || value === undefined || value === '') return '—'
  return String(value)
}

/** ISO 时间（2026-10-23T16:00:00.000+00:00）在表格里太长，去掉 T、毫秒和时区。 */
const ISO_DATETIME = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2})?(\.\d+)?(Z|[+-]\d{2}:?\d{2})?$/

function tidy(value) {
  const text = String(value).trim()
  if (!ISO_DATETIME.test(text)) return text
  return text.replace('T', ' ').replace(/\.\d+/, '').replace(/(Z|[+-]\d{2}:?\d{2})$/, '')
}

/** 单元格展示：数值列设了格式就按格式渲染，时间去掉冗余格式，其余维持原样。 */
function display(value, columnIndex) {
  const metric = metricFormats.value.get(columnIndex)
  if (metric) return formatMetricValue(value, metric)
  if (value === null || value === undefined || value === '') return '—'
  return tidy(value)
}
</script>

<template>
  <div class="bi-table-box" :class="boxClass" :style="boxStyle">
    <div ref="wrap" class="bi-table-wrap" @scroll.passive="onScroll">
      <table class="bi-table" :class="{ 'has-fixed-cols': hasFixedCols }">
        <!-- 列宽用 colgroup 定：table-layout: fixed 下浏览器按它分配，拖拽才不会弹回去 -->
        <colgroup>
          <col v-if="showIndex" style="width:44px">
          <col v-for="(key, index) in columnKeys" :key="key" :style="colStyle(index)">
        </colgroup>
        <thead>
          <tr>
            <th v-if="showIndex" class="bi-th-index">#</th>
            <th v-for="(column, index) in columns" :key="column"
                :class="{ 'is-num': numeric.has(index) }">
              <span class="bi-th-label">{{ column }}</span>
              <!-- 最后一列右边没有下一列可让，就不给手柄了 -->
              <span v-if="index < columns.length - 1" class="bi-col-resize"
                    role="separator" aria-orientation="vertical" :aria-label="`调整「${column}」列宽`"
                    title="拖动调整列宽，双击恢复自适应"
                    @pointerdown.stop.prevent="startResize(index, $event)"
                    @dblclick.stop.prevent="resetColumn(index)"/>
            </th>
          </tr>
        </thead>
        <tbody>
          <tr v-if="topPad" class="bi-row-pad" aria-hidden="true">
            <td :colspan="columns.length + (showIndex ? 1 : 0)" :style="{ height: `${topPad}px` }"/>
          </tr>
          <!-- 斑马纹按「数据行序号」算，不能用 nth-child：占位行会插在 tbody 首尾，奇偶会错位 -->
          <tr v-for="(row, index) in visibleRows" :key="start + index" class="bi-row"
              :class="{ 'is-alt': look.striped && (rowOffset + index) % 2 === 1 }">
            <td v-if="showIndex" class="bi-td-index">{{ rowOffset + index + 1 }}</td>
            <td v-for="(value, columnIndex) in row" :key="columnIndex"
                :title="cell(value) === '—' ? '' : cell(value)"
                :class="{ 'is-num': numeric.has(columnIndex), 'is-blank': cell(value) === '—' }">
              {{ display(value, columnIndex) }}
            </td>
          </tr>
          <tr v-if="!visibleRows.length" class="bi-row-empty">
            <td :colspan="columns.length + (showIndex ? 1 : 0)">暂无数据</td>
          </tr>
          <tr v-if="bottomPad" class="bi-row-pad" aria-hidden="true">
            <td :colspan="columns.length + (showIndex ? 1 : 0)" :style="{ height: `${bottomPad}px` }"/>
          </tr>
        </tbody>
      </table>
    </div>

    <!-- 换行 + 不分页时行高不固定，虚拟滚动失效，只能截断渲染 -->
    <div v-if="tooManyToWrap" class="bi-table-note">
      自动换行时最多渲染前 {{ WRAP_LIMIT }} 行，建议打开「表格分页」
    </div>

    <div v-if="paged" class="bi-pager" :class="{ 'is-loading': loading }">
      <!-- 总数由后端算：算不出来（大表 COUNT 超时）时只报页码，不编一个假的总数 -->
      <span class="bi-pager-total">{{ total >= 0 ? `共 ${total} 条` : `第 ${page} 页` }}</span>

      <button type="button" class="bi-pager-nav" :disabled="!canPrev" aria-label="上一页"
              @click="goPage(page - 1)">
        <ChevronLeft :size="12"/>
      </button>
      <template v-for="(item, index) in pageItems" :key="index">
        <span v-if="item === '...'" class="bi-pager-gap">…</span>
        <button v-else type="button" class="bi-pager-num" :class="{ 'is-active': item === page }"
                :aria-current="item === page ? 'page' : undefined" @click="goPage(item)">{{ item }}</button>
      </template>
      <button type="button" class="bi-pager-nav" :disabled="!canNext" aria-label="下一页"
              @click="goPage(page + 1)">
        <ChevronRight :size="12"/>
      </button>

      <!-- 用自绘下拉而不是原生 select：原生弹层在部分环境下会飘到页面左上角，
           而且样式跟站内其它下拉不一致 -->
      <cdc-select class="bi-pager-size" :model-value="pageSize" aria-label="每页行数"
                  @update:model-value="changeSize">
        <cdc-option v-for="item in sizeOptions" :key="item" :value="item" :label="`${item} 条/页`"/>
      </cdc-select>

      <label class="bi-pager-jump">
        跳至
        <input v-model="jump" class="bi-pager-jump-input" inputmode="numeric" aria-label="跳转到第几页"
               @keyup.enter="submitJump" @blur="submitJump"/>
        页
      </label>
    </div>
  </div>
</template>
