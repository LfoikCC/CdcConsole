<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { onBeforeRouteLeave, useRoute, useRouter } from 'vue-router'
import { ArrowLeft, CirclePlus, Redo2, RotateCcw, Send, Trash2, Undo2 } from 'lucide-vue-next'
import { allDatasets, api } from '../../api'
import { CdcMessage, CdcMessageBox } from '../../components/ui/feedback'
import { can } from '../../auth'
import BiGrid from '../../components/bi/BiGrid.vue'
import CardEditor from '../../components/bi/CardEditor.vue'
import NewCardDialog from '../../components/bi/NewCardDialog.vue'
import DashboardFilterBar from '../../components/bi/DashboardFilterBar.vue'
import FilterWizard from '../../components/bi/FilterWizard.vue'
import { blankConfig, cardMeta, toCardPayload } from '../../components/bi/biCards'
import { normalizeFilter } from '../../components/bi/biFilters'
import { setDashboardContext, clearDashboardContext } from '../../agent/pageContext'
import { compact, freeSlot, settle } from '../../components/bi/biLayout'

const route = useRoute()
const router = useRouter()

const dashboard = ref(null)
const cards = ref([])
const datasets = ref([])
const dataMap = ref({})
const loadingMap = ref({})
const selectedKey = ref('')
/** 正在编辑的卡片：非空时整页切成卡片编辑器（数据集 / 绘制 / 预览 / 可视化 四栏）。 */
const editingKey = ref('')
const dialogOpen = ref(false)
const name = ref('')
const version = ref(0)
const dirty = ref(false)
const saving = ref(false)
const publishing = ref(false)
const loading = ref(true)

// ---------------------------------------------------------------- 看板筛选器
/** 看板级筛选器：同数据集的卡片取数时会自动带上（后端合并）。 */
const filters = ref([])
/** 上一次保存时的筛选器，用来判断「改没改」，也用来做重置的对比基准。 */
const savedFilters = ref([])
const filterWizardOpen = ref(false)
/** 正在编辑的筛选器；null 表示新建。 */
const editingFilter = ref(null)
let filterTimer = null

function openFilterWizard(filter = null) {
  editingFilter.value = filter
  filterWizardOpen.value = true
}

/**
 * 向导提交：只改本地。
 *
 * <p>以前这里是「改完立刻 PUT /filters」，于是没点保存，发布页上的筛选器就已经变了——
 * 编辑器里的东西一律先留在草稿里，等保存再落库。
 */
async function submitFilter(filter) {
  filters.value = editingFilter.value
    ? filters.value.map(item => (item.id === filter.id ? filter : item))
    : [...filters.value, filter]
  markDirty()
  CdcMessage.success(editingFilter.value ? '筛选器已更新' : '筛选器已添加')
  filterWizardOpen.value = false
  await loadData()
}

/**
 * 筛选栏上直接改值：先本地生效（控件不回弹），再防抖重取数据。
 *
 * <p>只重取数据，不写回看板定义：改筛选器同样是「未保存的改动」。
 */
function onFiltersChanged(next) {
  filters.value = next
  markDirty()
  clearTimeout(filterTimer)
  filterTimer = setTimeout(loadData, 450)
}

function sameFilters(a, b) {
  return JSON.stringify(a || []) === JSON.stringify(b || [])
}

let seed = 0
const nextKey = () => `k${++seed}`

const isAdmin = computed(() => can('admin'))
const editingCard = computed(() => cards.value.find(card => card._k === editingKey.value) || null)
const published = computed(() => dashboard.value?.status === 'PUBLISHED')
/**
 * 有还没进发布页的改动。
 *
 * <p>「没保存」和「保存了但没发布」对发布页来说是一回事——发布页都还是旧内容，
 * 所以合成一个状态展示，不再并列「已发布 / 未保存 / 待发布」三个标签。
 */
const hasPending = computed(() => published.value && (dirty.value || dashboard.value?.publishedStale === true))
const statusText = computed(() => {
  const base = published.value ? '已发布' : '草稿'
  // 草稿看「没保存」，已发布看「没进发布页」——对用户来说都是「有改动」
  const changed = published.value ? hasPending.value : dirty.value
  return changed ? `${base} · 有改动` : base
})
const statusClass = computed(() => (!published.value ? '' : hasPending.value ? 'badge-warning' : 'badge-success'))
const statusHint = computed(() => {
  if (!published.value) {
    return dirty.value ? '改动还没保存' : '还没发布，只有管理员能看到'
  }
  return hasPending.value
    ? '发布页还是上一次发布的内容；点「发布更新」才会同步'
    : '发布页与这里一致'
})
/** 只有「已发布且和发布页不一致」时重置才有意义。 */
const canReset = computed(() => published.value && hasPending.value)
/** 本页卡片已经在用的数据集：新建卡片时默认只列这些。 */
const usedDatasetIds = computed(() => [...new Set(cards.value
  .map(card => Number(card.datasetId))
  .filter(id => Number.isFinite(id) && id > 0))])

/** 智能体确认提案后广播：当前看板被后台改过就重载；有未保存改动时只提示不覆盖。 */
function onAgentDashboardChange(event) {
  const changedId = event?.detail?.dashboardId
  if (changedId == null || Number(changedId) !== Number(route.params.id)) return
  if (dirty.value || saving.value) {
    CdcMessage.info('看板已在后台更新，保存前请刷新')
    return
  }
  load()
}

/**
 * 浏览器级离开（F5 / 关标签）不触发路由守卫。
 *
 * <p>编辑页整体是自动保存的，所以不必因为 dirty 就拦；真正会丢的是「卡片改了一半还没点完成」，
 * 这种才提示一下。
 */
function guardUnload(event) {
  if (!(editingKey.value && cardChanged())) return
  event.preventDefault()
  event.returnValue = ''
}

onMounted(() => {
  load()
  window.addEventListener('cdc-bi-dashboard-change', onAgentDashboardChange)
  window.addEventListener('beforeunload', guardUnload)
})
onBeforeUnmount(() => {
  clearTimeout(titleTimer)
  clearTimeout(autoSaveTimer)
  clearDashboardContext()
  window.removeEventListener('cdc-bi-dashboard-change', onAgentDashboardChange)
  window.removeEventListener('beforeunload', guardUnload)
})

/**
 * 离开页面时先把没写库的改动落库（编辑页是自动保存的，不该再弹「有未保存的改动」）。
 *
 * <p>卡片编辑中是个例外：卡片要等「完成」才保存，直接走会丢掉改了一半的配置，
 * 这种情况仍然问一句。
 */
onBeforeRouteLeave(async () => {
  clearTimeout(autoSaveTimer)
  if (editingKey.value && cardChanged()) {
    try {
      await CdcMessageBox.confirm('卡片改动还没保存，离开会丢弃这些改动。确定离开？', '离开看板', { type: 'warning' })
    } catch {
      return false
    }
    return true
  }
  if (dirty.value) await save()
  return true
})

let titleTimer = null

async function load() {
  loading.value = true
  let ready = false
  try {
    const [detail, list] = await Promise.all([
      api(`/bi/dashboards/${route.params.id}`),
      allDatasets()
    ])
    dashboard.value = detail
    filters.value = (detail.filters || []).map(normalizeFilter).filter(Boolean)
    savedFilters.value = JSON.parse(JSON.stringify(filters.value))
    name.value = detail.name
    version.value = detail.version
    datasets.value = list
    // 卡片 id 在保存后会全部重排，本地用一个稳定的 _k 做选中/取数的键
    cards.value = (detail.cards || []).map(card => ({ ...card, _k: nextKey() }))
    // 老布局里可能有卡片上方空着一大截（比如删掉上面那张卡之后）：打开就补上去
    compact(cards.value)
    // 重新拉到的就是「已保存（发布页看到）的状态」，草稿标记一并清掉
    dirty.value = false
    editingKey.value = ''
    selectedKey.value = ''
    // 编辑页是草稿，mode=edit 让 AI 取数走未发布版本
    setDashboardContext({
      dashboardId: detail.id ?? route.params.id,
      mode: 'edit', title: detail.name,
      cards: detail.cards || []
    })
    ready = true
  } catch (e) {
    CdcMessage.error(e.message)
  } finally {
    loading.value = false
  }
  // 取数不 await：一张卡查得慢（甚至数据源连不上）时，
  // 整页会一直停在「加载中」，连筛选器和布局都动不了
  if (ready) loadData()
}

/**
 * 重置：把草稿恢复成发布页看到的那一份。
 *
 * <p>编辑页是自动保存的，「未保存」这个概念已经没有了，所以重置只能是「退回上次发布」：
 * 后端用发布快照反向覆盖草稿（卡片 + 筛选器），再把页面重新拉一遍。
 */
async function reset() {
  try {
    await CdcMessageBox.confirm('重置会把看板恢复成发布页上的内容，本次的所有改动都会丢弃。确定重置？', '重置看板', { type: 'warning' })
  } catch {
    return
  }
  try {
    await api(`/bi/dashboards/${route.params.id}/reset`, { method: 'POST' })
    await load()
    CdcMessage.success('已恢复成发布页的内容')
  } catch (e) {
    CdcMessage.error(e.message)
  }
}

async function loadData() {
  try {
    const body = await api(`/bi/dashboards/${route.params.id}/data`)
    const byId = new Map((body.cards || []).map(item => [item.cardId, item]))
    const next = {}
    for (const card of cards.value) {
      if (card.id != null && byId.has(card.id)) next[card._k] = byId.get(card.id)
    }
    dataMap.value = next
  } catch (e) {
    CdcMessage.error(e.message)
  }
}

/**
 * 数据表卡片翻页：只重取这一张卡的一页，其它卡片不动。
 *
 * <p>不整页重取是刻意的——翻页时让其它图表重新查一遍既慢又会让整块闪一下。
 */
async function onCardPage(key, { offset, limit }) {
  const card = cards.value.find(item => item._k === key)
  // 刚新建还没保存的卡片没有 id，拿不到服务端的卡片；等自动保存完成后才能翻
  if (!card?.id) return
  loadingMap.value = { ...loadingMap.value, [key]: true }
  try {
    const body = await api(`/bi/dashboards/${route.params.id}/cards/${card.id}/rows`
      + `?offset=${offset}&limit=${limit}`)
    dataMap.value = { ...dataMap.value, [key]: body }
  } catch (e) {
    CdcMessage.error(e.message)
  } finally {
    const next = { ...loadingMap.value }
    delete next[key]
    loadingMap.value = next
  }
}

/** 分页条上改每页行数：写回卡片配置（随后自动保存），并回到第一页重新取数。 */
function onCardPageSize(key, size) {
  const card = cards.value.find(item => item._k === key)
  if (!card) return
  card.config = { ...(card.config || {}), pageSize: size }
  markDirty()
  onCardPage(key, { offset: 0, limit: size })
}

/** 拖动表头调列宽：写回卡片配置并自动保存（随看板发布）。 */
function onCardColumnWidths(key, widths) {
  const card = cards.value.find(item => item._k === key)
  if (!card) return
  const config = { ...(card.config || {}) }
  if (Object.keys(widths || {}).length) config.columnWidths = widths
  else delete config.columnWidths
  card.config = config
  markDirty()
}

/** 新建卡片：弹窗里填标题选数据集，建完直接进卡片编辑器。 */
function createCard(payload) {
  const meta = cardMeta(payload.type)
  // 新卡片放进第一个空位；之后可以左右上下自由拖
  const slot = freeSlot(cards.value, meta.w, meta.h)
  const card = {
    id: null, _k: nextKey(), type: payload.type, title: payload.title, datasetId: payload.datasetId,
    x: slot.x, y: slot.y, w: meta.w, h: meta.h, config: blankConfig(payload.type)
  }
  cards.value = [...cards.value, card]
  dialogOpen.value = false
  enterCard(card._k, true)
  dirty.value = true
}

function openCard(key) {
  if (!isAdmin.value) return
  enterCard(key, false)
}

// -------------------------------------------------- 卡片编辑：快照 / 撤销 / 恢复

/** 只取卡片内容，不带 id/_k（保存后 id 会重排，位置也不该进撤销栈）。 */
function snapshotOf(card) {
  if (!card) return null
  return JSON.parse(JSON.stringify({
    type: card.type, title: card.title, datasetId: card.datasetId, config: card.config || {}
  }))
}

/** 进入卡片编辑时的快照，用来判断「有没有改过」以及返回时还原。 */
let cardEntry = null
/** 这张卡是不是本次新建的：返回时直接移除，而不是还原成一张空卡。 */
let cardIsNew = false
/** 进卡片编辑器之前的看板脏标记，丢弃卡片改动后要还原回去。 */
let dirtyBeforeCard = false
/** 撤销栈：索引 0 是刚进入编辑器时的状态。 */
const cardHistory = ref([])
const historyIndex = ref(-1)
const canUndo = computed(() => historyIndex.value > 0)
const canRedo = computed(() => historyIndex.value >= 0 && historyIndex.value < cardHistory.value.length - 1)
let historyTimer = null
/** 应用撤销/恢复时不要再把结果当成一次新改动压栈。 */
let applyingHistory = false

function enterCard(key, isNew) {
  selectedKey.value = key
  dirtyBeforeCard = dirty.value
  cardIsNew = isNew
  const card = cards.value.find(item => item._k === key) || null
  cardEntry = snapshotOf(card)
  cardHistory.value = cardEntry ? [cardEntry] : []
  historyIndex.value = cardEntry ? 0 : -1
  editingKey.value = key
}

/**
 * 编辑中的卡片有变化就压一份快照。
 *
 * <p>打字时每个按键都会变，所以防抖 350ms：一次连续输入只留一步，
 * 撤销才是「退回上一次改完的样子」，而不是一个字一个字往回退。
 */
watch(editingCard, card => {
  if (!card || applyingHistory) return
  clearTimeout(historyTimer)
  historyTimer = setTimeout(() => {
    const snap = snapshotOf(editingCard.value)
    if (!snap) return
    const current = cardHistory.value[historyIndex.value]
    if (JSON.stringify(current) === JSON.stringify(snap)) return
    cardHistory.value = cardHistory.value.slice(0, historyIndex.value + 1)
    cardHistory.value.push(snap)
    historyIndex.value = cardHistory.value.length - 1
  }, 350)
}, { deep: true })

function applySnapshot(snap) {
  const card = editingCard.value
  if (!card || !snap) return
  applyingHistory = true
  card.type = snap.type
  card.title = snap.title
  card.datasetId = snap.datasetId
  card.config = JSON.parse(JSON.stringify(snap.config || {}))
  nextTick(() => { applyingHistory = false })
  // 撤销回到进入编辑器时的样子，就不该再挂着「未保存」
  dirty.value = dirtyBeforeCard || cardChanged()
}

function undo() {
  if (!canUndo.value) return
  historyIndex.value--
  applySnapshot(cardHistory.value[historyIndex.value])
}

function redo() {
  if (!canRedo.value) return
  historyIndex.value++
  applySnapshot(cardHistory.value[historyIndex.value])
}

/** 卡片相对「进入编辑器时」有没有改动。 */
function cardChanged() {
  const card = editingCard.value
  if (!card || !cardEntry) return false
  return JSON.stringify(snapshotOf(card)) !== JSON.stringify(cardEntry)
}

/**
 * 丢弃这次卡片编辑的改动。
 *
 * <p>新建的卡直接移除（它从来没保存过，留着就是一张空卡）；
 * 已有的卡还原成进入编辑器时的快照。
 */
function discardCardChanges() {
  const card = editingCard.value
  if (!card) return
  clearTimeout(historyTimer)
  if (cardIsNew) {
    cards.value = cards.value.filter(item => item._k !== card._k)
    compact(cards.value)
    selectedKey.value = ''
  } else if (cardEntry) {
    applyingHistory = true
    card.type = cardEntry.type
    card.title = cardEntry.title
    card.datasetId = cardEntry.datasetId
    card.config = JSON.parse(JSON.stringify(cardEntry.config || {}))
    nextTick(() => { applyingHistory = false })
  }
  dirty.value = dirtyBeforeCard
}

async function finishCard() {
  // 完成 = 保存 + 回到看板：不让「改完卡片忘了保存整张看板」这种事发生
  if (dirty.value) {
    const ok = await save()
    if (!ok) return
  }
  clearTimeout(historyTimer)
  editingKey.value = ''
}

/**
 * 返回看板：不保存。
 *
 * <p>以前这里直接退出，改了一半的卡片配置就跟着回到看板，再点进去还是改过的样子；
 * 现在有改动先确认，确认后还原成进入前的状态。
 */
async function backToBoard() {
  if (cardChanged()) {
    try {
      await CdcMessageBox.confirm('卡片改动还没保存，返回看板会丢弃这些改动。确定返回？', '返回看板', { type: 'warning' })
    } catch {
      return
    }
    discardCardChanges()
  }
  clearTimeout(historyTimer)
  editingKey.value = ''
  // 进卡片编辑之前看板上可能还有没落库的改动（自动保存被卡片编辑挡住了）
  if (dirty.value) markDirty()
}

async function deleteEditingCard() {
  const card = editingCard.value
  if (!card) return
  try {
    await CdcMessageBox.confirm(`确定删除卡片「${card.title || cardMeta(card.type).label}」？`, '删除卡片', { type: 'warning' })
  } catch {
    return
  }
  cards.value = cards.value.filter(item => item._k !== card._k)
  // 删掉上面那张后，下面的卡立刻补上去，不用等保存
  compact(cards.value)
  if (selectedKey.value === card._k) selectedKey.value = ''
  editingKey.value = ''
  markDirty()
}

/**
 * 保存整张看板：名称、看板筛选器、卡片一次落库。
 *
 * <p>这三样以前是分开的（名称失焦就存、筛选器改完就存），结果没点保存，
 * 发布页上已经是改过的样子。现在统一由这里写，编辑器里的一切都是草稿。
 */
async function save() {
  if (saving.value) return false
  saving.value = true
  // 保存期间又改了的话，存完还得再存一次：不能把新改动一起标成「已保存」
  const seq = changeSeq
  const index = cards.value.findIndex(card => card._k === editingKey.value)
  try {
    await saveName()
    await saveFilters()
    // 存之前把重叠的卡推开、再把上方的空洞补掉，
    // 后端校验和只读页拿到的都是干净且紧凑的位置
    settle(cards.value)
    compact(cards.value)
    const body = await api(`/bi/dashboards/${route.params.id}/cards`, {
      method: 'PUT',
      body: JSON.stringify({ version: version.value, cards: cards.value.map(toCardPayload) })
    })
    version.value = body.version
    cards.value = (body.cards || []).map(card => ({ ...card, _k: nextKey() }))
    // 后端是「删光重插」，id 全变了；按**下标**恢复选中，按 id 会让编辑器凭空关掉
    editingKey.value = index >= 0 ? (cards.value[index]?._k || '') : ''
    selectedKey.value = editingKey.value
    // 存完之后编辑中的卡片以新状态为基准，撤销栈也从头开始
    if (editingKey.value) enterCard(editingKey.value, false)
    // 已发布的看板：保存只动草稿，发布页要等下一次「发布」才更新
    if (published.value) dashboard.value = { ...dashboard.value, publishedStale: true }
    await loadData()
    dirty.value = changeSeq !== seq
    if (dirty.value) markDirty()
    return true
  } catch (e) {
    CdcMessage.error(e.message)
    return false
  } finally {
    saving.value = false
  }
}

/** 名称只在保存时写库；没改名就不发请求。 */
async function saveName() {
  const value = name.value.trim()
  if (!value || value === dashboard.value?.name) {
    name.value = dashboard.value?.name || ''
    return
  }
  await api(`/bi/dashboards/${route.params.id}`, {
    method: 'PUT',
    body: JSON.stringify({ name: value, description: dashboard.value?.description || '' })
  })
  dashboard.value = { ...dashboard.value, name: value }
}

/** 筛选器同样只在保存时写库；没变就不发请求。 */
async function saveFilters() {
  if (sameFilters(filters.value, savedFilters.value)) return
  await api(`/bi/dashboards/${route.params.id}/filters`, {
    method: 'PUT',
    body: JSON.stringify({ filters: filters.value })
  })
  savedFilters.value = JSON.parse(JSON.stringify(filters.value))
}

/**
 * 发布：把当前草稿（没保存的话先保存）冻结成发布页看到的那一份。
 *
 * <p>和「取消发布」分开：已发布的看板改完东西，主操作应该是「发布更新」，
 * 而不是只能取消发布再重新发布。
 */
async function publishNow() {
  if (!isAdmin.value || publishing.value) return
  publishing.value = true
  clearTimeout(autoSaveTimer)
  try {
    if (dirty.value) {
      const ok = await save()
      if (!ok) return
    }
    const body = await api(`/bi/dashboards/${route.params.id}/publish`, { method: 'POST' })
    dashboard.value = { ...dashboard.value, ...body }
    CdcMessage.success('已发布，发布页现在显示的是最新内容')
  } catch (e) {
    CdcMessage.error(e.message)
  } finally {
    publishing.value = false
  }
}

async function unpublish() {
  if (!isAdmin.value || publishing.value) return
  publishing.value = true
  try {
    const body = await api(`/bi/dashboards/${route.params.id}/unpublish`, { method: 'POST' })
    dashboard.value = { ...dashboard.value, ...body }
    CdcMessage.success('已取消发布，仅管理员可见')
  } catch (e) {
    CdcMessage.error(e.message)
  } finally {
    publishing.value = false
  }
}

/** 改名只是草稿：离开输入框不写库，等「保存」一起提交。 */
function rename() {
  const value = name.value.trim()
  if (!value) {
    name.value = dashboard.value?.name || ''
    return
  }
  name.value = value
  if (value !== dashboard.value?.name) markDirty()
}

function back() {
  router.push('/bi/dashboards')
}

// ------------------------------------------------------------ 自动保存

/** 自动保存的防抖窗口：拖完卡片停手一会儿才发请求，拖动过程中不会每帧都存。 */
const AUTO_SAVE_DELAY = 700
let autoSaveTimer = null
/** 改动序号：保存期间又改了的话，存完要再排一次。 */
let changeSeq = 0

/**
 * 有改动 → 打标记 + 排队自动保存。
 *
 * <p>编辑页不再有「保存」按钮：布局、名称、筛选器改完就落库，用户只需要关心「发布」。
 * 卡片编辑中例外——卡片要等「完成」才提交，否则撤销栈会被中途的保存不断清空。
 */
function markDirty() {
  dirty.value = true
  changeSeq += 1
  if (editingKey.value) return
  clearTimeout(autoSaveTimer)
  autoSaveTimer = setTimeout(() => {
    autoSaveTimer = null
    if (dirty.value && !editingKey.value) save()
  }, AUTO_SAVE_DELAY)
}
</script>

<template>
  <div v-if="loading" class="loading-line">加载中…</div>
  <div v-else-if="!dashboard" class="empty-state">看板不存在或无权访问</div>

  <!-- 卡片编辑：数据集 / 绘制 / 预览 / 可视化 -->
  <div v-else-if="editingCard" class="bi-editor">
    <div class="bi-editor-head">
      <button class="btn btn-ghost btn-sm" aria-label="返回看板" @click="backToBoard">
        <ArrowLeft :size="14"/>返回看板
      </button>
      <!-- 卡片名称不在这里改：标题就在预览图上方，直接点那里编辑 -->
      <span class="badge muted">{{ cardMeta(editingCard.type).label }}</span>
      <span v-if="dirty" class="bi-dirty">未保存</span>
      <!-- 撤销 / 恢复：只作用于这张卡的编辑过程，不会动看板布局 -->
      <div class="bi-history">
        <button class="bi-history-btn" :disabled="!canUndo" title="撤销上一步" aria-label="撤销" @click="undo">
          <Undo2 :size="14"/>撤销
        </button>
        <button class="bi-history-btn" :disabled="!canRedo" title="恢复下一步" aria-label="恢复" @click="redo">
          <Redo2 :size="14"/>恢复
        </button>
      </div>
      <div class="bi-editor-actions">
        <button class="console-btn" :disabled="saving" @click="deleteEditingCard">
          <Trash2 :size="14"/>删除卡片
        </button>
        <button class="console-btn primary" :disabled="saving" @click="finishCard">
          {{ saving ? '保存中…' : '完成' }}
        </button>
      </div>
    </div>

    <div class="bi-editor-body">
      <CardEditor :card="editingCard" :datasets="datasets" :dashboard-filters="filters" @change="markDirty"/>
    </div>
  </div>

  <!-- 看板编辑 -->
  <div v-else class="bi-editor">
    <div class="bi-editor-head">
      <button class="btn btn-ghost btn-sm" aria-label="返回" @click="back"><ArrowLeft :size="14"/>返回</button>
      <input v-model="name" class="bi-name" aria-label="看板名称" @blur="rename" @keyup.enter="$event.target.blur()"/>
      <!-- 一个标签说清状态：草稿 / 已发布 / 已发布 · 有改动（改动还没进发布页） -->
      <span class="badge" :class="statusClass" :title="statusHint">{{ statusText }}</span>
      <div class="bi-editor-actions">
        <button class="console-btn" :disabled="publishing" @click="dialogOpen = true">
          <CirclePlus :size="14"/>新建卡片
        </button>
        <!-- 已发布又有改动时，主操作是「发布更新」；取消发布单独一个按钮 -->
        <button v-if="hasPending" class="console-btn" :disabled="publishing" @click="publishNow">
          <Send :size="14"/>发布更新
        </button>
        <button class="console-btn" :disabled="publishing" @click="published ? unpublish() : publishNow()">
          <Send :size="14"/>{{ published ? '取消发布' : '发布' }}
        </button>
        <!-- 重置：把草稿退回发布页的内容（编辑页自动保存，这是唯一的「撤销到已发布」） -->
        <button class="console-btn" :disabled="!canReset || saving" title="把看板恢复成发布页上的内容"
                @click="reset">
          <RotateCcw :size="14"/>重置
        </button>
      </div>
    </div>

    <div class="bi-editor-body is-board">
      <DashboardFilterBar :filters="filters" :datasets="datasets"
                          @update:filters="onFiltersChanged"
                          @add="openFilterWizard()"
                          @edit="openFilterWizard($event)"/>
      <div class="bi-stage">
        <BiGrid :cards="cards" :selected-key="selectedKey" editable
                :data-map="dataMap" :loading-map="loadingMap"
                @select="selectedKey = $event" @change="markDirty" @open="openCard"
                @page="onCardPage" @page-size="onCardPageSize" @column-widths="onCardColumnWidths"/>
        <div v-if="!cards.length" class="empty-state">
          <p>还没有卡片，点右上角「新建卡片」开始</p>
        </div>
      </div>
    </div>
  </div>

  <NewCardDialog v-model="dialogOpen" :datasets="datasets" :used-dataset-ids="usedDatasetIds"
                 default-type="bar" @create="createCard"/>

  <FilterWizard v-model="filterWizardOpen" :filter="editingFilter"
                :datasets="datasets" :cards="cards" :filters="filters" @submit="submitFilter"/>
</template>
