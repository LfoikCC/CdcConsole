<script setup>
/** 智能体应用：左侧历史对话，右侧流式对话。 */
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ArrowDown, Bot, Loader2 } from 'lucide-vue-next'
import { api } from '../../api'
import { CdcMessage } from '../../components/ui/feedback'
import MessageItem from '../../components/agent/MessageItem.vue'
import Composer from '../../components/agent/Composer.vue'
import SearchResultDrawer from '../../components/agent/SearchResultDrawer.vue'
import { streamMessage } from '../../agent/stream'
import { listProposals, confirmProposal, rejectProposal } from '../../agent/proposals'

const route = useRoute()
const router = useRouter()

const messages = ref([])
const messageLoading = ref(false)
const ready = ref(false)
const busy = ref(false)
const error = ref('')

const currentId = computed(() => route.query.c ? Number(route.query.c) : null)
const configured = ref(false)
const searchConfigured = ref(false)
const modelName = ref('')
const searchPayload = ref(null)
const searchDrawerOpen = ref(false)
const proposals = ref([])
const busyProposalId = ref(null)
const scrollEl = ref(null)
const stick = ref(true)
const showJump = ref(false)

let controller = null
let activeConversationId = null
let pendingText = ''
let pendingReason = ''
let flushTimer = null
let streamingMessage = null

// 从点发送就开始走秒：搜索与等首 token 都可能很久，不能让用户对着空白猜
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

/** 流结束的统一清理：刷出残余文本、停计时、退出忙碌态。 */
function finishStream() {
  if (flushTimer) { clearTimeout(flushTimer); flushDelta() }
  streamingMessage = null
  busy.value = false
  stopPending()
}

async function loadStatus() {
  try {
    const body = await api('/agent/status')
    configured.value = !!body.configured
    searchConfigured.value = !!body.searchConfigured
    modelName.value = body.model || ''
    // 顶栏的模型名跟着这里刷新，避免改完模型顶栏还是旧的
    window.dispatchEvent(new Event('cdc-agent-status-change'))
  } catch (e) { error.value = e.message }
}

async function loadProposals(id) {
  try {
    const list = await listProposals(id)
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
    const current = currentId.value
    if (current != null) await loadProposals(current)
    // 通知对应的编辑器刷新：看板重画画布，数据流重载图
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
    const current = currentId.value
    if (current != null) await loadProposals(current)
  } finally {
    busyProposalId.value = null
  }
}

async function rejectProposalById(id) {
  try {
    await rejectProposal(id)
    const current = currentId.value
    if (current != null) await loadProposals(current)
  } catch (e) {
    CdcMessage.error(e.message)
  }
}

async function loadMessages(id) {
  if (id == null) {
    messages.value = []
    return
  }
  messageLoading.value = true
  error.value = ''
  try {
    const body = await api(`/agent/conversations/${id}/messages`)
    messages.value = body.messages || []
    await loadProposals(id)
  } catch (e) {
    if (e.status === 404) {
      // 地址栏里的会话已不存在：退回「新对话」，不要弹一句看不懂的错误
      messages.value = []
      router.replace({ path: '/agent/chat' })
    } else {
      error.value = e.message
    }
  } finally {
    messageLoading.value = false
    await nextTick()
    scrollEl.value && (scrollEl.value.scrollTop = scrollEl.value.scrollHeight)
  }
}

function openSearch(payload) {
  searchPayload.value = payload
  searchDrawerOpen.value = true
}

function flushDelta() {
  flushTimer = null
  if (!streamingMessage) return
  if (pendingReason) {
    streamingMessage.reasoning = (streamingMessage.reasoning || '') + pendingReason
    pendingReason = ''
  }
  if (pendingText) {
    streamingMessage.content += pendingText
    pendingText = ''
  }
  nextTick(scrollToBottom)
}

function scrollToBottom() {
  const el = scrollEl.value
  if (el && stick.value) el.scrollTop = el.scrollHeight
}

function onScroll() {
  const el = scrollEl.value
  if (!el) return
  stick.value = el.scrollHeight - el.scrollTop - el.clientHeight < 48
  showJump.value = !stick.value
}

async function runStream(assistantId, target) {
  busy.value = true
  error.value = ''
  controller = new AbortController()
  streamingMessage = target
  pendingText = ''
  pendingReason = ''
  target.reasoning = target.reasoning || ''
  target.startedAt = Date.now()
  try {
    await streamMessage(assistantId, {
      signal: controller.signal,
      onDelta(text) {
        markFirstToken()
        pendingText += text
        if (!flushTimer) flushTimer = setTimeout(flushDelta, 40)
      },
      onReason(text) {
        markFirstToken()
        pendingReason += text
        if (!flushTimer) flushTimer = setTimeout(flushDelta, 40)
      },
      async onDone(payload) {
        finishStream()
        target.status = payload?.stopped ? 'STOPPED' : 'DONE'
        if (target.startedAt) target.elapsedMs = Date.now() - target.startedAt
        const id = activeConversationId ?? currentId.value
        // 首条消息会给会话起名，通知侧栏刷新
        window.dispatchEvent(new Event('cdc-agent-chat-change'))
        // 用落库结果校准最终内容（token 统计、搜索结果等）
        if (id != null) await loadMessages(id)
      },
      // 生成失败（CLI 超时、模型报错等）后端会推 error 事件。
      // 漏接它的话 SSE 会「正常结束」，计时器一直跑、消息卡在 STREAMING。
      async onError(message) {
        finishStream()
        target.status = 'FAILED'
        // 错误就地显示在消息气泡下方，不再用顶部全局红条重复提示
        target.errorMessage = message
        // 失败消息也要重新加载：带回落库的 searchJson（搜索 chip）、token 统计等字段。
        // 否则「开了智能搜索却看不到搜索了几个网页」，会误以为搜索没生效。
        const id = activeConversationId ?? currentId.value
        if (id != null) await loadMessages(id)
      }
    })
    // 兜底：万一 error 事件又没到（代理吞帧等），流结束时也别让计时器空转
    if (target.status === 'STREAMING') {
      finishStream()
      target.status = 'FAILED'
      target.errorMessage = '生成已结束但未收到结果，请重试'
    }
  } catch (e) {
    if (e.name === 'AbortError') { finishStream(); return }
    finishStream()
    target.status = 'FAILED'
    target.errorMessage = e.message
  } finally {
    controller = null
  }
}

/** 新建会话并把地址栏切过去，返回新 ID。 */
async function createConversation() {
  const created = await api('/agent/conversations', {
    method: 'POST', body: JSON.stringify({ title: '新对话' })
  })
  activeConversationId = created.id
  window.dispatchEvent(new Event('cdc-agent-chat-change'))
  router.replace({ path: '/agent/chat', query: { c: String(created.id) } })
  return created.id
}

async function send(content, search = false, attachments = []) {
  if (busy.value) return
  // POST 阶段包含联网搜索，可能几秒才返回。先把问题气泡和助手占位插进去，
  // 不要让用户输入后干等几秒才看到自己的问题——这是最直观的反馈。
  startPending()
  busy.value = true
  const tempUserId = `pending-user-${Date.now()}`
  const optimisticUser = {
    id: tempUserId, role: 'user', content, status: 'DONE',
    attachmentsJson: attachments.length ? JSON.stringify(attachments) : null,
    createdAt: new Date().toISOString()
  }
  const optimisticAssistant = {
    id: `pending-assistant-${Date.now()}`, role: 'assistant', content: '', status: 'STREAMING',
    createdAt: new Date().toISOString()
  }
  messages.value.push(optimisticUser, optimisticAssistant)
  stick.value = true
  await nextTick()
  scrollToBottom()
  try {
    let conversationId = currentId.value
    // 没有选中会话时直接发：先建一条，再把消息发进去，不用先点「新建对话」
    if (conversationId == null) {
      conversationId = await createConversation()
    }
    activeConversationId = conversationId
    let sent
    try {
      sent = await api(`/agent/conversations/${conversationId}/messages`, {
        method: 'POST', body: JSON.stringify({ content, search, attachments })
      })
    } catch (e) {
      // URL 里记的会话在服务端已不存在（数据被清理、换了账号）：新建一条再发一次
      if (e.status !== 404) throw e
      conversationId = await createConversation()
      activeConversationId = conversationId
      sent = await api(`/agent/conversations/${conversationId}/messages`, {
        method: 'POST', body: JSON.stringify({ content, search, attachments })
      })
    }
    if (sent.searchUnavailable) {
      CdcMessage.info('本次未搜到网页，已按模型知识回答')
    }
    pendingPhase.value = 'connect'
    // 回填乐观消息的真实 ID：SSE 要用真实 assistantId 订阅，落库校准时也要能对上
    // 必须从数组里取回 reactive 代理对象：改原始对象的 status/content 不会触发 Vue 更新
    const liveUser = messages.value.find(m => m.id === tempUserId)
    const liveAssistant = messages.value.find(m => m.id === optimisticAssistant.id)
    if (liveUser) liveUser.id = sent.userMessageId
    if (liveAssistant) liveAssistant.id = sent.assistantId
    await runStream(sent.assistantId, liveAssistant || optimisticAssistant)
  } catch (e) {
    // POST 失败：撤掉乐观消息，别留一个永远转圈的空助手
    const idx = messages.value.findIndex(m => m.id === tempUserId)
    if (idx >= 0) messages.value.splice(idx, 2)
    stopPending()
    CdcMessage.error(e.message)
    error.value = e.message
  }
}

async function stop() {
  if (!streamingMessage) return
  try { await api(`/agent/messages/${streamingMessage.id}/stop`, { method: 'POST', body: '{}' }) }
  catch { /* 停止失败也把本地流断掉 */ }
  controller?.abort()
}

async function retry(messageId) {
  if (busy.value) {
    CdcMessage.info('上一条回复还在生成中，请稍候再重试')
    return
  }
  try {
    const body = await api(`/agent/messages/${messageId}/regenerate`, { method: 'POST', body: '{}' })
    const assistant = {
      id: body.assistantId, role: 'assistant', content: '', status: 'STREAMING',
      createdAt: new Date().toISOString()
    }
    messages.value.push(assistant)
    stick.value = true
    await runStream(body.assistantId, messages.value[messages.value.length - 1])
  } catch (e) { CdcMessage.error(e.message) }
}

function jumpToBottom() {
  stick.value = true
  showJump.value = false
  const el = scrollEl.value
  if (el) el.scrollTop = el.scrollHeight
}

/** 后端把 delta/reason/tool 都缓存在内存里，重新订阅会完整重放；这里只负责接上。 */
async function resumeIfStreaming() {
  if (busy.value || !messages.value.length) return
  const streaming = messages.value.find(item => item.role === 'assistant' && item.status === 'STREAMING')
  if (!streaming) return
  // 重放会再发一遍已生成的片段，先清空本地内容，避免重复追加
  streaming.reasoning = ''
  streaming.content = ''
  stick.value = true
  startPending()
  busy.value = true
  await runStream(streaming.id, streaming)
}

watch(() => route.query.c, async value => {
  if (busy.value) stop()
  activeConversationId = value ? Number(value) : null
  await loadMessages(activeConversationId)
  if (ready.value) await resumeIfStreaming()
})

onMounted(async () => {
  await loadStatus()
  await loadMessages(currentId.value)
  ready.value = true
  // 从别的应用切回来时，如果这条消息还在生成，接上流而不是停在半截
  await resumeIfStreaming()
})

onBeforeUnmount(() => {
  if (flushTimer) clearTimeout(flushTimer)
  controller?.abort()
  // 只断本地连接，后端生成继续；回来时 resumeIfStreaming 会重放
  streamingMessage = null
})
</script>

<template>
  <div class="agent-page">
    <!-- 标题与模型名统一由全局顶栏展示，这里不再重复一条 -->
    <div v-if="!configured" class="agent-notice">
      智能体模型尚未配置，管理员可在「系统设置 → 智能体」中填写 OpenAI 兼容的服务地址、密钥与模型。
    </div>
    <div v-if="error" class="agent-error-bar">{{ error }}</div>

    <div class="agent-body">
      <section class="agent-main">
        <div ref="scrollEl" class="agent-messages" @scroll="onScroll">
         <div class="agent-messages-inner">
          <div v-if="messageLoading" class="agent-empty">加载对话…</div>
          <div v-else-if="!messages.length && !busy" class="agent-empty">
            <Bot :size="30"/>
            <h2>开始一段对话</h2>
            <p>提问、粘贴报错、让它写代码——代码块可以直接复制、下载或运行预览。</p>
          </div>
          <MessageItem v-for="item in messages" :key="item.id" :message="item"
                       :proposals="proposalsOf(item.id)" :busy-proposal-id="busyProposalId"
                       @retry="retry" @search="openSearch"
                       @confirm-proposal="confirmProposalById" @reject-proposal="rejectProposalById"/>
          <div v-if="busy && !hasFirstToken" class="agent-pending">
            <Loader2 :size="12" class="agent-spin"/>
            <span>{{ pendingLabel }}</span>
          </div>
         </div>
        </div>
        <button v-if="showJump" type="button" class="agent-jump" @click="jumpToBottom">
          <ArrowDown :size="14"/>新内容
        </button>
        <Composer :busy="busy" :disabled="!configured" :model="modelName"
                  :search-configured="searchConfigured" @send="send" @stop="stop"/>
      </section>
    </div>

    <SearchResultDrawer v-model="searchDrawerOpen" :payload="searchPayload"/>
  </div>
</template>
