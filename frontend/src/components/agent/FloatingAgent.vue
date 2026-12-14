<script setup>
/**
 * 全局智能体浮窗：不依赖路由，不改地址栏；打开时自动带上当前页面上下文。
 * 会话存在 localStorage，标题带 [FLOAT] 前缀，不出现在左侧会话树。
 */
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { Bot, ExternalLink, Globe, History, Loader2, MoreHorizontal, Pencil, Pin, PinOff, Share2, Sparkles, SquarePen, Trash2, X } from 'lucide-vue-next'
import { api } from '../../api'
import { CdcMessage, CdcMessageBox } from '../ui/feedback'
import MessageItem from './MessageItem.vue'
import SearchResultDrawer from './SearchResultDrawer.vue'
import { listProposals, confirmProposal, rejectProposal } from '../../agent/proposals'
import Composer from './Composer.vue'
import { streamMessage } from '../../agent/stream'
import { pageContext, currentContext } from '../../agent/pageContext'
import { useNativeDrag } from '../../agent/useNativeDrag'

const STORAGE_KEY = 'cdc-floating-conversation-id'
const LEGACY_KEY = STORAGE_KEY
const props = defineProps({
  open: { type: Boolean, default: false },
  /** 打开时按钮的位置（视口坐标），浮窗贴着它展开。 */
  anchor: { type: Object, default: null }
})
const emit = defineEmits(['close'])
const router = useRouter()

const messages = ref([])
const proposals = ref([])
const busyProposalId = ref(null)
const conversationId = ref(null)
const busy = ref(false)
const error = ref('')
const toolStatus = ref(null)
const configured = ref(false)
const modelName = ref('')
// 搜索服务是否真的配好了：写死 true 会出现「能点搜索但什么都没发生」
const searchConfigured = ref(false)
// 搜索结果抽屉
const searchPayload = ref(null)
const searchDrawerOpen = ref(false)
const listEl = ref(null)
const panelDrag = useNativeDrag('cdc-float-panel-pos')
const panelEl = panelDrag.elRef
let controller = null
let flushTimer = null
let pendingText = ''
let streamingMessage = null
let alive = false

// 处理中计时：从点发送开始逐秒刷新，让用户确认请求确实发出去了
const pendingSeconds = ref(0)
const pendingPhase = ref('search')
const hasFirstToken = ref(false)
let pendingTimer = null
function startPending() {
  pendingSeconds.value = 0
  pendingPhase.value = 'search'
  hasFirstToken.value = false
  clearInterval(pendingTimer)
  pendingTimer = setInterval(() => { pendingSeconds.value += 1 }, 1000)
}
// 分阶段说明在等什么，避免「卡住几分钟」时用户只能看到一个转圈
const pendingLabel = computed(() => {
  if (hasFirstToken.value) return `生成中 ${pendingSeconds.value}s`
  if (pendingPhase.value === 'search') return `正在搜索资料并连接模型… ${pendingSeconds.value}s`
  return `已连接模型，等待响应… ${pendingSeconds.value}s`
})
function markFirstToken() {
  if (!hasFirstToken.value) { hasFirstToken.value = true; pendingPhase.value = 'stream' }
}
function stopPending() {
  clearInterval(pendingTimer)
  pendingTimer = null
}
/** 浮窗重新打开时把计时接上：不重置秒数，从上次停下的地方继续走。 */
function resumePending() {
  if (pendingTimer) return
  pendingTimer = setInterval(() => { pendingSeconds.value += 1 }, 1000)
}

const hasContext = computed(() => !!pageContext.dashboardId || !!pageContext.flowId)
/** ETL 编辑页：提示词和「已感知」文案都要换成数据流语境。 */
const inFlowEditor = computed(() => !!pageContext.flowId)
const suggestions = computed(() => {
  if (inFlowEditor.value) {
    return ['这条流的逻辑有什么问题？', '帮我优化其中的 SQL 算子', '加一步按日期过滤']
  }
  if (!hasContext.value) return ['帮我写一段 SQL', '解释一下这个字段的含义']
  return pageContext.mode === 'edit'
    ? ['这张看板的指标配置有什么问题？', '帮我检查卡片的数据集']
    : ['这张看板有哪些卡片？', '第 1 张卡片的数据口径是什么？']
})

/** 会话按页面隔离：每个看板 / 每条数据流一条，没有上下文时共用一个通用会话。 */
function storageKey() {
  if (pageContext.flowId) return `cdc-float-conv-f-${pageContext.flowId}`
  return pageContext.dashboardId
    ? `cdc-float-conv-d-${pageContext.dashboardId}`
    : 'cdc-float-conv-general'
}

/** 发给后端的归属标识，和 storageKey 的语义一致但更短。 */
function contextKey() {
  if (pageContext.flowId) return `f-${pageContext.flowId}`
  return pageContext.dashboardId ? `d-${pageContext.dashboardId}` : 'general'
}

// 历史会话弹层
const historyOpen = ref(false)
const historyList = ref([])
const historyLoading = ref(false)
const menuForId = ref(null)
const menuPos = ref({ left: 0, top: 0 })
const menuItem = computed(() => sortedHistory.value.find(x => x.id === menuForId.value) || null)
const renamingId = ref(null)
const renameText = ref('')
const PIN_KEY = 'cdc-float-pins'
const pinnedIds = ref(readPins())

function readPins() {
  try {
    const raw = JSON.parse(localStorage.getItem(PIN_KEY) || '[]')
    return Array.isArray(raw) ? raw : []
  } catch { return [] }
}

function savePins() {
  try { localStorage.setItem(PIN_KEY, JSON.stringify(pinnedIds.value)) } catch { /* 存不了不影响本次 */ }
}

/** 置顶的排前面，其余按更新时间倒序。 */
const sortedHistory = computed(() => {
  const pins = new Set(pinnedIds.value)
  return [...historyList.value].sort((a, b) => {
    const pa = pins.has(a.id) ? 1 : 0
    const pb = pins.has(b.id) ? 1 : 0
    if (pa !== pb) return pb - pa
    return new Date(b.updatedAt || 0) - new Date(a.updatedAt || 0)
  })
})

function isPinned(id) { return pinnedIds.value.includes(id) }

function toggleMenu(id, event) {
  if (menuForId.value === id) { menuForId.value = null; return }
  const rect = event?.currentTarget?.getBoundingClientRect()
  if (rect) {
    // 菜单用 fixed 定位挂在列表外，否则会被列表的 overflow 裁掉
    const width = 136
    const left = Math.min(window.innerWidth - width - 8, Math.max(8, rect.right - width))
    const top = Math.min(window.innerHeight - 180, rect.bottom + 4)
    menuPos.value = { left, top }
  }
  menuForId.value = id
  renamingId.value = null
}

/** 点菜单和「…」以外的地方收起菜单。 */
function onDocClick(event) {
  if (event.target.closest?.('.agent-float-history-menu')) return
  if (event.target.closest?.('.agent-float-history-more')) return
  menuForId.value = null
}

watch(menuForId, value => {
  if (value) document.addEventListener('click', onDocClick)
  else document.removeEventListener('click', onDocClick)
})

function startRename(item) {
  menuForId.value = null
  renamingId.value = item.id
  renameText.value = cleanTitle(item.title)
}

async function commitRename(item) {
  const title = renameText.value.trim()
  renamingId.value = null
  if (!title || title === cleanTitle(item.title)) return
  try {
    await api(`/agent/conversations/${item.id}`, {
      method: 'PATCH', body: JSON.stringify({ title: `[FLOAT]${title}` })
    })
    item.title = `[FLOAT]${title}`
  } catch (e) {
    error.value = e.message
  }
}

function togglePin(id) {
  menuForId.value = null
  pinnedIds.value = isPinned(id)
    ? pinnedIds.value.filter(x => x !== id)
    : [...pinnedIds.value, id]
  savePins()
}

async function shareConversation(item) {
  menuForId.value = null
  const link = `${location.origin}/agent/chat?c=${item.id}`
  try {
    await navigator.clipboard.writeText(link)
    CdcMessage.success('会话链接已复制')
  } catch {
    CdcMessage.info(link)
  }
}

/**
 * 在详情页打开当前会话（item 为 null 时进会话管理）。
 *
 * 用同标签页跳转而不是 window.open：路由切走后浮窗会卸载（只 detach），
 * 详情页挂载时 resumeIfStreaming 立刻接上同一条流；新标签页会让两个页面同时订阅。
 */
function openInPage(item) {
  menuForId.value = null
  historyOpen.value = false
  router.push({ path: '/agent/chat', query: item ? { c: String(item.id) } : {} })
}

async function removeConversation(item) {
  menuForId.value = null
  try {
    await CdcMessageBox.confirm({
      title: '删除会话', message: `确定删除「${cleanTitle(item.title)}」？删除后无法恢复。`, danger: true
    })
  } catch { return }
  try {
    await api(`/agent/conversations/${item.id}`, { method: 'DELETE' })
    historyList.value = historyList.value.filter(x => x.id !== item.id)
    if (item.id === conversationId.value) {
      conversationId.value = null
      messages.value = []
      localStorage.removeItem(storageKey())
    }
  } catch (e) {
    error.value = e.message
  }
}

function cleanTitle(title) {
  const text = (title || '').replace(/^\[FLOAT\]/, '').trim()
  return text || '新对话'
}

function formatTime(value) {
  if (!value) return ''
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return ''
  const pad = n => String(n).padStart(2, '0')
  return `${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}`
}

async function loadHistory() {
  historyLoading.value = true
  try {
    const list = await api(`/agent/conversations/by-context?key=${encodeURIComponent(contextKey())}`)
    historyList.value = Array.isArray(list) ? list : []
  } catch {
    historyList.value = []
  } finally {
    historyLoading.value = false
  }
}

function toggleHistory() {
  historyOpen.value = !historyOpen.value
  menuForId.value = null
  if (historyOpen.value) loadHistory()
}

async function switchConversation(id) {
  historyOpen.value = false
  if (busy.value || id === conversationId.value) return
  // 切会话只脱离当前流，旧会话的生成继续跑完并进历史
  detach()
  conversationId.value = id
  localStorage.setItem(storageKey(), String(id))
  messages.value = []
  error.value = ''
  toolStatus.value = null
  await loadMessages()
  // 这条会话可能还在生成：接上流，别停在半截
  await resumeIfStreaming()
  await nextTick()
  scrollToBottom()
}

function conversationTitle() {
  const name = (pageContext.title || '').trim()
  if (pageContext.flowId) {
    return name ? `[FLOAT]${name}` : `[FLOAT]数据流 ${pageContext.flowId}`
  }
  if (!pageContext.dashboardId) return '[FLOAT]通用对话'
  return name ? `[FLOAT]${name}` : `[FLOAT]看板 ${pageContext.dashboardId}`
}

async function ensureConversation() {
  if (conversationId.value) return conversationId.value
  const created = await api('/agent/conversations', {
    method: 'POST',
    body: JSON.stringify({ title: conversationTitle(), contextKey: contextKey() })
  })
  conversationId.value = created.id
  localStorage.setItem(storageKey(), String(created.id))
  return created.id
}

/** 本地记的会话在服务端已不存在（清理数据、换账号等）：丢掉 ID，下次发送自动新建。 */
function resetConversation() {
  conversationId.value = null
  messages.value = []
  localStorage.removeItem(storageKey())
}

/** 新建会话：清掉当前页面的旧会话，立刻建一条空的。 */
async function newConversation() {
  if (busy.value) return
  detach()
  conversationId.value = null
  messages.value = []
  error.value = ''
  toolStatus.value = null
  localStorage.removeItem(storageKey())
  try {
    await ensureConversation()
  } catch (e) {
    error.value = e.message
  }
}

async function loadStatus() {
  try {
    const body = await api('/agent/status')
    configured.value = !!body.configured
    modelName.value = body.model || ''
    searchConfigured.value = !!body.searchConfigured
  } catch (e) { error.value = e.message }
}

async function loadProposals() {
  if (!conversationId.value) { proposals.value = []; return }
  try {
    const list = await listProposals(conversationId.value)
    proposals.value = Array.isArray(list) ? list : []
  } catch {
    proposals.value = []
  }
}

function proposalsOf(messageId) {
  return proposals.value.filter(item => item.messageId === messageId)
}

async function confirmProposalById(id) {
  busyProposalId.value = id
  try {
    const updated = await confirmProposal(id)
    CdcMessage.success('已执行')
    await loadProposals()
    let result = {}
    try { result = JSON.parse(updated?.resultJson || '{}') } catch { /* 忽略 */ }
    if (result.dashboardId) {
      window.dispatchEvent(new CustomEvent('cdc-bi-dashboard-change', { detail: { dashboardId: result.dashboardId } }))
    }
    if (result.flowId) {
      window.dispatchEvent(new CustomEvent('cdc-flow-change', { detail: { flowId: result.flowId } }))
    }
  } catch (e) {
    CdcMessage.error(e.message)
    await loadProposals()
  } finally {
    busyProposalId.value = null
  }
}

async function rejectProposalById(id) {
  try {
    await rejectProposal(id)
    await loadProposals()
  } catch (e) {
    CdcMessage.error(e.message)
  }
}

/**
 * 失败消息重试：让后端基于上一条提问重新生成，然后接上新流。
 *
 * 之前浮窗的 MessageItem 没绑 @retry，按钮发出去的事件没人接，点了完全没反应。
 */
async function retry(messageId) {
  if (busy.value) {
    CdcMessage.info('上一条回复还在生成中，请稍候再重试')
    return
  }
  try {
    const body = await api(`/agent/messages/${messageId}/regenerate`, { method: 'POST', body: '{}' })
    messages.value.push({
      id: body.assistantId, role: 'assistant', content: '', status: 'STREAMING',
      createdAt: new Date().toISOString()
    })
    // 必须先置 busy 并启动计时：否则重试后没有任何「等待中」反馈，看起来像又卡住了
    busy.value = true
    startPending()
    await nextTick()
    scrollToBottom()
    await runStream(body.assistantId, messages.value[messages.value.length - 1])
  } catch (e) {
    CdcMessage.error(e.message)
  }
}

/** 打开搜索结果抽屉（消息里的「搜索了 N 个网页」） */
function openSearch(payload) {
  searchPayload.value = payload
  searchDrawerOpen.value = true
}

async function loadMessages() {
  if (!conversationId.value) return
  try {
    const body = await api(`/agent/conversations/${conversationId.value}/messages`)
    messages.value = body.messages || []
    await loadProposals()
  } catch (e) {
    // 历史读不到多半是会话已被删：清掉本地 ID，避免之后每次发送都 404
    if (e.status === 404) resetConversation()
  }
}

function flushDelta() {
  flushTimer = null
  if (streamingMessage && pendingText) {
    streamingMessage.content += pendingText
    pendingText = ''
    nextTick(scrollToBottom)
  }
}

function scrollToBottom() {
  const el = listEl.value
  if (el) el.scrollTop = el.scrollHeight
}

/**
 * 接上还在生成的流。
 *
 * 进沉浸式编辑器时浮窗会被卸载（只 detach 不通知后端），回来重挂后消息仍是 STREAMING，
 * 但没有流在推，界面会永久停在「生成中」，刷新才恢复。这里主动重新订阅。
 */
async function resumeIfStreaming() {
  if (busy.value || !messages.value.length) return
  const streaming = messages.value.find(item => item.role === 'assistant' && item.status === 'STREAMING')
  if (!streaming) return
  // 服务端会完整重放，先清空避免和库里已存的部分重复叠加
  streaming.content = ''
  streaming.reasoning = ''
  busy.value = true
  startPending()
  await runStream(streaming.id, streaming)
}

async function runStream(id, target) {
  streamingMessage = target
  pendingText = ''
  controller = new AbortController()
  try {
    await streamMessage(id, {
      signal: controller.signal,
      onDelta(text) {
        markFirstToken()
        pendingText += text
        if (!flushTimer) flushTimer = setTimeout(flushDelta, 40)
      },
      onReason(text) {
        if (!streamingMessage) return
        streamingMessage.reasoning = (streamingMessage.reasoning || '') + text
      },
      onTool(payload) {
        if (!alive) return
        toolStatus.value = payload
      },
      async onDone() {
        // 先把「进行中」状态收掉，再判断浮窗是否打开。
        // 浮窗关着时流照样会跑完，这里若不收 busy，重开就会一直停在「等待响应」。
        if (flushTimer) { clearTimeout(flushTimer); flushDelta() }
        streamingMessage = null
        toolStatus.value = null
        busy.value = false
        stopPending()
        if (!alive) return
        await loadMessages()
        // 提案落库与 SSE done 之间可能有极短窗口：补拉一次，保证正文和提案卡片同时到位
        await new Promise(resolve => setTimeout(resolve, 200))
        if (alive) await loadMessages()
        scrollToBottom()
      },
      onError(message) {
        error.value = message
        busy.value = false
        stopPending()
        if (!alive) return
        CdcMessage.error(message)
      }
    })
  } catch (e) {
    if (e.name !== 'AbortError' && alive) {
      error.value = e.message
      CdcMessage.error(e.message)
    }
  } finally {
    // 无论浮窗开着还是关着，流结束都要把状态收干净，否则重开会卡在「等待响应」
    if (flushTimer) clearTimeout(flushTimer)
    streamingMessage = null
    busy.value = false
    stopPending()
    controller = null
  }
}

function postMessage(conversationIdValue, content, search, attachments) {
  return api(`/agent/conversations/${conversationIdValue}/messages`, {
    method: 'POST',
    body: JSON.stringify({
      content, search, attachments,
      context: currentContext()
    })
  })
}

async function send(content, search = false, attachments = []) {
  if (busy.value || !configured.value) return
  busy.value = true
  error.value = ''
  toolStatus.value = null
  // 立刻开始计时：用户能看到请求确实发出去了，而不是只有一个闪烁的光标
  startPending()
  try {
    let id = await ensureConversation()
    let sent
    try {
      sent = await postMessage(id, content, search, attachments)
    } catch (e) {
      // 本地记的会话在服务端没了（数据被清理、换了账号）：重建一个再发一次
      if (e.status !== 404) throw e
      resetConversation()
      id = await ensureConversation()
      sent = await postMessage(id, content, search, attachments)
    }
    pendingPhase.value = 'connect'
    messages.value.push({ id: sent.userMessageId, role: 'user', content, status: 'DONE', createdAt: new Date().toISOString() })
    const assistant = { id: sent.assistantId, role: 'assistant', content: '', status: 'STREAMING', createdAt: new Date().toISOString() }
    messages.value.push(assistant)
    await nextTick()
    scrollToBottom()
    await runStream(sent.assistantId, messages.value[messages.value.length - 1])
  } catch (e) {
    error.value = e.message
    CdcMessage.error(e.message)
    busy.value = false
    stopPending()
  }
}

/**
 * 用户主动点「停止」：先通知后端别再生成，再断开本地流。
 *
 * 只 abort 本地 SSE 是不够的——服务端的 cancelled 集合没人写，模型会继续生成并落库，
 * 用户重开浮窗就看到一条完整答案，等于「停止」没生效。
 */
async function stop() {
  const assistantId = streamingMessage?.id
  // 乐观置位，别让界面停在「生成中」
  if (streamingMessage) streamingMessage.status = 'STOPPED'
  detach()
  if (assistantId != null) {
    try {
      await api(`/agent/messages/${assistantId}/stop`, { method: 'POST', body: '{}' })
    } catch {
      // 后端停不下来也不能卡住界面：本地已经断了
    }
  }
}

/**
 * 只是脱离这条流：关浮窗、切看板、切会话、组件卸载。
 * 不碰后端，生成继续在后台跑完，回来还能看到结果。
 */
function detach() {
  if (controller) controller.abort()
  controller = null
  // 状态必须收干净：否则重开时 busy 还是 true、计时停在某一秒，界面永远停在「等待响应」
  busy.value = false
  streamingMessage = null
  toolStatus.value = null
  hasFirstToken.value = false
  pendingPhase.value = 'search'
  pendingSeconds.value = 0
  stopPending()
}

function close() {
  // 只是收起浮窗，不中断正在生成的回答：用户点 X 通常是想先看别处，
  // 回来还要接着看结果。真正的「停止」是输入框旁的停止按钮。
  emit('close')
}

/** 浮窗贴着按钮展开：优先向左上生长，上方或左侧放不下就改为向右下生长。 */
function placeByAnchor(target) {
  const el = target || panelEl.value
  if (!el) return
  const a = props.anchor
  if (!a || !Number.isFinite(a.x) || !Number.isFinite(a.y)) {
    el.style.left = ''
    el.style.top = ''
    el.style.right = '24px'
    el.style.bottom = '24px'
    return
  }
  const width = el.offsetWidth || 420
  const height = el.offsetHeight || 640
  // 右下角对齐按钮右下角；左边/上边空间不够时改成左上角对齐按钮左上角
  let left = a.x + a.width - width
  if (left < 8) left = a.x
  let top = a.y + a.height - height
  if (top < 8) top = a.y
  left = Math.min(window.innerWidth - width - 8, Math.max(8, left))
  top = Math.min(window.innerHeight - height - 8, Math.max(8, top))
  el.style.left = `${left}px`
  el.style.top = `${top}px`
  el.style.right = 'auto'
  el.style.bottom = 'auto'
}

/** 动画开始前摆好位置，并让缩放从按钮那一侧展开，看起来像从按钮长出来。 */
function onBeforeEnter(el) {
  placeByAnchor(el)
  const a = props.anchor
  if (!a) return
  const left = parseFloat(el.style.left)
  const top = parseFloat(el.style.top)
  if (!Number.isFinite(left) || !Number.isFinite(top)) return
  const width = el.offsetWidth || 420
  const height = el.offsetHeight || 640
  const originX = Math.max(0, Math.min(100, ((a.x + a.width / 2 - left) / width) * 100))
  const originY = Math.max(0, Math.min(100, ((a.y + a.height / 2 - top) / height) * 100))
  el.style.transformOrigin = `${originX}% ${originY}%`
}

/** 当前页面对应的会话；页面切了就换一条，互不串味。 */
function syncConversation() {
  const saved = localStorage.getItem(storageKey())
  const next = saved ? Number(saved) : null
  if (next !== conversationId.value) {
    conversationId.value = next
    messages.value = []
  }
}

watch(() => [pageContext.dashboardId, pageContext.flowId], async () => {
  // 换看板 / 换数据流只脱离当前流：上一个回答继续跑完，回来还能看到
  if (busy.value) detach()
  error.value = ''
  toolStatus.value = null
  syncConversation()
  if (props.open) await loadMessages()
})

watch(() => props.open, async open => {
  alive = open
  // 关闭时只停计时器（省得后台空转），不中断流、不清 busy：
  // 流继续跑，跑完会把 busy 收掉；重开时再按真实状态恢复。
  if (!open) { stopPending(); return }
  syncConversation()
  await loadStatus()
  if (busy.value) {
    // 流还在后台生成：保留内存里正在追加的那条消息，别用 loadMessages 覆盖掉，
    // 否则重开后增量写进旧对象、界面看不到，要等整段结束才一次性出现。
    resumePending()
  } else {
    await loadMessages()
    // 组件被卸载过（进沉浸式编辑器）时流还挂在后端，重挂后要接回来
    await resumeIfStreaming()
  }
  await nextTick()
  placeByAnchor()
  nextTick(scrollToBottom)
})

onMounted(() => {
  // 旧版本只有一条全局会话，迁移到通用 key，升级后历史不丢
  const legacy = localStorage.getItem(LEGACY_KEY)
  if (legacy && !localStorage.getItem('cdc-float-conv-general')) {
    localStorage.setItem('cdc-float-conv-general', legacy)
  }
  localStorage.removeItem(LEGACY_KEY)
  loadStatus()
  syncConversation()
})

onBeforeUnmount(() => {
  alive = false
  // 卸载只脱离流，不通知后端：进沉浸式编辑器会卸载浮窗，不能因此杀掉生成
  detach()
  if (flushTimer) clearTimeout(flushTimer)
  document.removeEventListener('click', onDocClick)
})
</script>

<template>
  <Transition name="agent-float-pop" @before-enter="onBeforeEnter">
  <div v-if="open" ref="panelEl" class="agent-float-panel">
    <div class="agent-float-head" @pointerdown="panelDrag.onPointerDown">
      <div class="agent-float-title"><Bot :size="16"/><span>智能体助手</span></div>
      <button type="button" class="icon-btn" title="历史会话" aria-label="历史会话"
              @pointerdown.stop @click="toggleHistory"><History :size="14"/></button>
      <button type="button" class="icon-btn" title="新建会话" aria-label="新建会话"
              @pointerdown.stop @click="newConversation"><SquarePen :size="14"/></button>
      <button type="button" class="icon-btn" aria-label="关闭智能体" @pointerdown.stop @click="close"><X :size="15"/></button>
    </div>
    <div v-if="historyOpen" class="agent-float-history-mask" @click="historyOpen=false"/>
    <div v-if="historyOpen" class="agent-float-history">
      <div class="agent-float-history-head">历史会话</div>
      <div class="agent-float-history-list">
      <div v-if="historyLoading" class="agent-float-history-empty">加载中…</div>
      <div v-else-if="!sortedHistory.length" class="agent-float-history-empty">还没有历史会话</div>
      <div v-for="item in sortedHistory" :key="item.id" class="agent-float-history-row">
        <input v-if="renamingId === item.id" v-model="renameText" class="agent-float-history-rename"
               @keydown.enter="commitRename(item)" @keydown.esc="renamingId=null" @blur="commitRename(item)"/>
        <template v-else>
          <button type="button" class="agent-float-history-item" :class="{ active: item.id === conversationId }"
                  @click="switchConversation(item.id)">
            <Pin v-if="isPinned(item.id)" :size="11" class="agent-float-history-pin"/>
            <span class="agent-float-history-title">{{ cleanTitle(item.title) }}</span>
            <span class="agent-float-history-time">{{ formatTime(item.updatedAt) }}</span>
          </button>
          <button type="button" class="agent-float-history-more" aria-label="会话操作"
                  @click.stop="toggleMenu(item.id, $event)"><MoreHorizontal :size="14"/></button>
        </template>
      </div>
      </div>
      <div v-if="menuItem" class="agent-float-history-menu"
           :style="{ left: menuPos.left + 'px', top: menuPos.top + 'px' }">
        <button type="button" @click.stop="startRename(menuItem)"><Pencil :size="13"/>重命名</button>
        <button type="button" @click.stop="togglePin(menuItem.id)">
          <component :is="isPinned(menuItem.id) ? PinOff : Pin" :size="13"/>
          {{ isPinned(menuItem.id) ? '取消置顶' : '置顶' }}
        </button>
        <button type="button" @click.stop="openInPage(menuItem)"><ExternalLink :size="13"/>在详情页打开</button>
        <button type="button" @click.stop="shareConversation(menuItem)"><Share2 :size="13"/>分享</button>
        <button type="button" class="danger" @click.stop="removeConversation(menuItem)"><Trash2 :size="13"/>删除</button>
      </div>
      <!-- 会话管理（项目文件夹、多层归类）只在详情页有，这里给个出口 -->
      <div class="agent-float-history-foot">
        <button type="button" class="agent-float-history-all" @click="openInPage(null)">
          全部会话 / 会话管理
        </button>
      </div>
    </div>
    <div class="agent-float-context">
      <template v-if="hasContext">
        <Globe :size="13"/>
        <span>已感知：{{ inFlowEditor ? '数据流' : (pageContext.mode === 'edit' ? '编辑中' : '看板') }}「{{ pageContext.title }}」</span>
      </template>
      <template v-else><Sparkles :size="13"/><span>随时提问，回答由 AI 生成</span></template>
    </div>
    <div ref="listEl" class="agent-float-messages">
      <!-- 欢迎语只在「空闲且无历史」时出现：一旦发送，立刻让位给进度提示 -->
      <div v-if="!messages.length && !busy && !error" class="agent-float-empty">
        <Sparkles :size="22"/>
        <p>有什么可以帮你？</p>
        <div class="agent-float-suggestions">
          <button v-for="text in suggestions" :key="text" type="button" @click="send(text)">{{ text }}</button>
        </div>
      </div>
      <MessageItem v-for="item in messages" :key="item.id" :message="item"
                   :proposals="proposalsOf(item.id)" :busy-proposal-id="busyProposalId"
                   @retry="retry" @search="openSearch"
                   @confirm-proposal="confirmProposalById" @reject-proposal="rejectProposalById"/>
      <!-- 进度与错误独立于 messages：搜索/等 POST 返回时还没有消息，也必须看得见 -->
      <div v-if="busy && !hasFirstToken" class="agent-float-pending">
        <Loader2 :size="12" class="agent-spin"/>
        <span>{{ pendingLabel }}</span>
      </div>
      <div v-if="toolStatus" class="agent-float-tool">
        <Globe :size="12"/>
        <span v-if="toolStatus.status === 'start'">正在{{ toolStatus.name === 'query_card_data' ? '查询卡片数据' : '获取看板信息' }}…</span>
        <span v-else>已取回 {{ toolStatus.rowCount || 0 }} 行数据</span>
      </div>
      <div v-if="error" class="agent-float-error">{{ error }}</div>
    </div>
    <Composer :busy="busy" :disabled="!configured" :model="modelName" :search-configured="searchConfigured"
              @send="send" @stop="stop"/>
    <!-- 搜索结果抽屉：Teleport 到 body，不受浮窗 overflow 裁剪；z-index 需高于浮窗 -->
    <SearchResultDrawer v-model="searchDrawerOpen" :payload="searchPayload"/>
  </div>
  </Transition>
</template>
