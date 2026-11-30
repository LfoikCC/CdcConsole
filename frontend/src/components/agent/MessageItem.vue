<script setup>
/** 我发的消息靠右成气泡；AI 回复靠左平铺。思考过程单独折叠展示。 */
import { computed, ref, watch } from 'vue'
import { AlertCircle, Brain, ChevronDown, Globe, RotateCw } from 'lucide-vue-next'
import MarkdownView from './MarkdownView.vue'

const props = defineProps({ message: { type: Object, required: true } })
const emit = defineEmits(['retry', 'search'])

const attachments = computed(() => {
  if (!props.message.attachmentsJson) return []
  try {
    const parsed = JSON.parse(props.message.attachmentsJson)
    return Array.isArray(parsed) ? parsed : []
  } catch { return [] }
})
function isImage(item) { return !!item.contentType && item.contentType.startsWith('image/') }

const searchPayload = computed(() => {
  if (!props.message.searchJson) return null
  try {
    const parsed = JSON.parse(props.message.searchJson)
    return parsed?.results?.length ? parsed : null
  } catch { return null }
})

// 生成中自动展开看思考过程，回答完成后自动折叠；用户中途手动收起则保持收起
const reasonOpen = ref(props.message.status === 'STREAMING')
let manualClosed = false
watch(() => props.message.status, status => {
  if (status === 'STREAMING') { reasonOpen.value = true; manualClosed = false }
  else if (!manualClosed) reasonOpen.value = false
})
function toggleReason() {
  manualClosed = reasonOpen.value
  reasonOpen.value = !reasonOpen.value
}

const elapsed = computed(() => {
  const item = props.message
  if (item.elapsedMs != null) return Math.max(1, Math.round(item.elapsedMs / 1000))
  if (item.createdAt && item.completedAt) {
    const ms = new Date(item.completedAt) - new Date(item.createdAt)
    if (Number.isFinite(ms)) return Math.max(1, Math.round(ms / 1000))
  }
  return null
})
</script>

<template>
  <div class="agent-message" :class="message.role === 'user' ? 'is-user' : 'is-assistant'">
    <div class="agent-message-main">
      <div v-if="message.role === 'user'">
        <div class="agent-user-attachments">
          <template v-for="(item, index) in attachments" :key="index">
            <a v-if="item.url && isImage(item)" :href="item.url" target="_blank" rel="noopener" :title="item.name">
              <img :src="item.url" :alt="item.name"/>
            </a>
            <a v-else-if="item.url" :href="item.url" target="_blank" rel="noopener" class="agent-user-file" :title="item.name">
              {{ item.name }}
            </a>
          </template>
        </div>
        <div v-if="message.content" class="agent-user-text">{{ message.content }}</div>
      </div>
      <template v-else>
        <div v-if="message.reasoning" class="agent-reason">
          <button type="button" class="agent-reason-head" :aria-expanded="reasonOpen" @click="toggleReason">
            <Brain :size="13"/>
            <span>已思考<template v-if="elapsed != null">（用时 {{ elapsed }} 秒）</template></span>
            <ChevronDown :size="12" :class="{ 'is-open': reasonOpen }"/>
          </button>
          <div v-if="reasonOpen" class="agent-reason-body">{{ message.reasoning }}</div>
        </div>
        <MarkdownView :content="message.content || ''"/>
        <button v-if="searchPayload" type="button" class="agent-search-chip"
                @click="emit('search', searchPayload)">
          <Globe :size="12"/>搜索了 {{ searchPayload.results.length }} 个网页
        </button>
        <div v-if="message.status === 'STREAMING'" class="agent-cursor" aria-label="生成中"/>
        <div v-if="message.status === 'FAILED'" class="agent-message-error">
          <AlertCircle :size="12"/>
          <span>{{ message.errorMessage || '生成失败' }}</span>
          <button type="button" class="btn btn-ghost btn-sm" @click="emit('retry', message.id)">
            <RotateCw :size="11"/>重试
          </button>
        </div>
        <div v-else-if="message.status === 'STOPPED'" class="agent-message-stopped">已停止生成</div>
      </template>
    </div>
  </div>
</template>
