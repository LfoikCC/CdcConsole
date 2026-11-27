<script setup>
/** 我发的消息靠右成气泡；AI 回复靠左平铺。思考过程单独折叠展示。 */
import { computed, ref, watch } from 'vue'
import { AlertCircle, Brain, ChevronDown, RotateCw } from 'lucide-vue-next'
import MarkdownView from './MarkdownView.vue'

const props = defineProps({ message: { type: Object, required: true } })
const emit = defineEmits(['retry'])

// 生成中默认展开让人看到思考过程，结束后保持原状，用户可自行折叠
const reasonOpen = ref(props.message.status === 'STREAMING')
watch(() => props.message.status, status => { if (status === 'STREAMING') reasonOpen.value = true })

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
      <div v-if="message.role === 'user'" class="agent-user-text">{{ message.content }}</div>
      <template v-else>
        <div v-if="message.reasoning" class="agent-reason">
          <button type="button" class="agent-reason-head" :aria-expanded="reasonOpen" @click="reasonOpen = !reasonOpen">
            <Brain :size="13"/>
            <span>已思考<template v-if="elapsed != null">（用时 {{ elapsed }} 秒）</template></span>
            <ChevronDown :size="12" :class="{ 'is-open': reasonOpen }"/>
          </button>
          <div v-if="reasonOpen" class="agent-reason-body">{{ message.reasoning }}</div>
        </div>
        <MarkdownView :content="message.content || ''"/>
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
