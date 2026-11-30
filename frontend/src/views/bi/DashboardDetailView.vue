<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ArrowLeft, Pencil, RefreshCw } from 'lucide-vue-next'
import { allDatasets, api } from '../../api'
import { CdcMessage } from '../../components/ui/feedback'
import { can } from '../../auth'
import BiGrid from '../../components/bi/BiGrid.vue'
import DashboardFilterBar from '../../components/bi/DashboardFilterBar.vue'
import { compact } from '../../components/bi/biLayout'
import { applyFilterDefaults, normalizeFilter } from '../../components/bi/biFilters'
import { setDashboardContext, clearDashboardContext } from '../../agent/pageContext'

const route = useRoute()
const router = useRouter()

const dashboard = ref(null)
const cards = ref([])
const datasets = ref([])
const dataMap = ref({})
/** 某张卡正在翻页：只影响那一张，不整页刷新 */
const loadingMap = ref({})
const loading = ref(true)
const refreshing = ref(false)
const elapsed = ref(0)
/**
 * 使用者当前选的筛选条件。
 *
 * <p>从看板定义深拷贝一份：查看页上改值只影响自己的查询，
 * 不能把作者配的默认值改掉。
 */
const runtimeFilters = ref([])
let filterTimer = null

const isAdmin = computed(() => can('admin'))
const published = computed(() => dashboard.value?.status === 'PUBLISHED')
const empty = computed(() => !loading.value && !cards.value.length)

let seed = 0

onMounted(load)
onBeforeUnmount(() => {
  clearTimeout(filterTimer)
  clearDashboardContext()
})

async function load() {
  loading.value = true
  let ready = false
  try {
    const [detail, list] = await Promise.all([
      // published=true：只读页看的是「上次发布时」的内容，编辑器里保存了没发布不会影响这里
      api(`/bi/dashboards/${route.params.id}?track=1&published=true`),
      allDatasets()
    ])
    dashboard.value = detail
    datasets.value = list
    // 套上筛选器默认值：每个人打开都从同一套条件开始，之后的改动只留在本页运行时
    runtimeFilters.value = applyFilterDefaults((detail.filters || []).map(normalizeFilter).filter(Boolean))
    cards.value = (detail.cards || []).map(card => ({ ...card, _k: `k${++seed}` }))
    // 和编辑页同一套规则：上方空着就往上补，两侧不动
    compact(cards.value)
    // 让全局智能体浮窗知道当前看板，AI 可按需取数
    setDashboardContext({
      dashboardId: detail.id ?? route.params.id,
      mode: 'view', title: detail.name,
      cards: detail.cards || []
    })
    ready = true
  } catch (e) {
    dashboard.value = null
    CdcMessage.error(e.message)
  } finally {
    loading.value = false
  }
  // 取数不阻塞渲染：一张卡查得慢时整页不该停在「加载中」
  if (ready) loadData()
}

/** 改筛选器：先本地生效，再防抖重取（值不写回看板定义）。 */
function onFiltersChanged(next) {
  runtimeFilters.value = next
  clearTimeout(filterTimer)
  filterTimer = setTimeout(loadData, 400)
}

async function loadData() {
  refreshing.value = true
  try {
    // 筛选值走查询参数：GET 才能让只读角色用（非 GET 一律要求管理员）
    const query = runtimeFilters.value.length
      ? `&filters=${encodeURIComponent(JSON.stringify(runtimeFilters.value))}`
      : ''
    const body = await api(`/bi/dashboards/${route.params.id}/data?published=true${query}`)
    const byId = new Map((body.cards || []).map(item => [item.cardId, item]))
    const next = {}
    for (const card of cards.value) {
      if (card.id != null) next[card._k] = byId.get(card.id) || null
    }
    dataMap.value = next
    elapsed.value = body.elapsedMs || 0
  } catch (e) {
    CdcMessage.error(e.message)
  } finally {
    refreshing.value = false
  }
}

/** 数据表卡片翻页：只重取这一张卡的一页，带上看板当前的筛选值。 */
async function onCardPage(key, { offset, limit }) {
  const card = cards.value.find(item => item._k === key)
  if (!card?.id) return
  loadingMap.value = { ...loadingMap.value, [key]: true }
  try {
    const filters = runtimeFilters.value.length
      ? `&filters=${encodeURIComponent(JSON.stringify(runtimeFilters.value))}`
      : ''
    const body = await api(`/bi/dashboards/${route.params.id}/cards/${card.id}/rows`
      + `?offset=${offset}&limit=${limit}&published=true${filters}`)
    dataMap.value = { ...dataMap.value, [key]: body }
  } catch (e) {
    CdcMessage.error(e.message)
  } finally {
    const next = { ...loadingMap.value }
    delete next[key]
    loadingMap.value = next
  }
}

/** 只读页不允许改卡片配置：改每页行数只在本次会话里生效（不发请求写库）。 */
function onCardPageSize(key, size) {
  const card = cards.value.find(item => item._k === key)
  if (!card) return
  card.config = { ...(card.config || {}), pageSize: size }
  onCardPage(key, { offset: 0, limit: size })
}

/** 列宽同理：只改内存，刷新页面就回到发布时的样子（只有作者在编辑器里改才会存库）。 */
function onCardColumnWidths(key, widths) {
  const card = cards.value.find(item => item._k === key)
  if (!card) return
  const config = { ...(card.config || {}) }
  if (Object.keys(widths || {}).length) config.columnWidths = widths
  else delete config.columnWidths
  card.config = config
}

function stamp(value) {
  return value ? String(value).replace('T', ' ').slice(0, 16) : '—'
}
</script>

<template>
  <div v-if="loading" class="loading-line">加载中…</div>

  <div v-else-if="!dashboard" class="empty-state">
    <p>看板不存在，或者尚未发布（未发布的看板仅管理员可见）</p>
    <button class="console-btn" @click="router.push('/bi/dashboards')">返回看板列表</button>
  </div>

  <div v-else class="bi-view">
    <header class="page-header">
      <div>
        <h1>{{ dashboard.name }}</h1>
        <p>{{ dashboard.description || '暂无描述' }}</p>
      </div>
      <div class="header-actions">
        <span class="badge" :class="published ? 'badge-success' : ''">{{ published ? '已发布' : '草稿' }}</span>
        <button class="console-btn" :disabled="refreshing" @click="loadData">
          <RefreshCw :size="14" :class="{ spin: refreshing }"/>刷新数据
        </button>
        <button v-if="isAdmin" class="console-btn primary" @click="router.push(`/bi/dashboards/${dashboard.id}/edit`)">
          <Pencil :size="14"/>编辑
        </button>
      </div>
    </header>

    <div v-if="!published && isAdmin" class="alert-bar warning-callout">
      此看板尚未发布，只有管理员能看到；发布后其他人才可见。
    </div>

    <DashboardFilterBar v-if="runtimeFilters.length" :filters="runtimeFilters" :datasets="datasets"
                        readonly @update:filters="onFiltersChanged"/>

    <div v-if="empty" class="empty-state">
      <p>看板还没有卡片，去编辑页添加</p>
      <button v-if="isAdmin" class="console-btn primary" @click="router.push(`/bi/dashboards/${dashboard.id}/edit`)">去编辑</button>
    </div>

    <div v-else class="bi-view-stage">
      <BiGrid :cards="cards" :data-map="dataMap" :loading-map="loadingMap" :editable="false"
              @page="onCardPage" @page-size="onCardPageSize" @column-widths="onCardColumnWidths"/>
    </div>

    <div class="bi-list-meta" style="padding:0 2px">
      <span>共 {{ cards.length }} 张卡片</span>
      <span>更新于 {{ stamp(dashboard.updatedAt) }}</span>
      <span v-if="elapsed">取数耗时 {{ elapsed }} ms</span>
      <span style="margin-left:auto">
        <button class="btn btn-ghost btn-sm" @click="router.push('/bi/dashboards')">
          <ArrowLeft :size="13"/>返回列表
        </button>
      </span>
    </div>
  </div>
</template>
