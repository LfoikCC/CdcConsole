<script setup>
/** 输入区：Enter 发送、Shift+Enter 换行；生成中切成停止按钮。 */
import { computed, ref } from 'vue'
import { Send, Square } from 'lucide-vue-next'

const props = defineProps({
  busy: { type: Boolean, default: false },
  disabled: { type: Boolean, default: false },
  model: { type: String, default: '' }
})
const emit = defineEmits(['send', 'stop'])

const text = ref('')
const canSend = computed(() => !props.disabled && !props.busy && !!text.value.trim())

function send() {
  if (!canSend.value) return
  emit('send', text.value.trim())
  text.value = ''
}

function keydown(event) {
  if (event.key !== 'Enter' || event.shiftKey || event.isComposing) return
  event.preventDefault()
  if (props.busy) return
  send()
}
</script>

<template>
  <div class="agent-composer" :class="{ 'is-disabled': disabled }">
    <textarea v-model="text" class="agent-composer-input" rows="3"
              :placeholder="disabled ? '请先配置智能体模型' : `给 ${model || '智能体'} 发送消息，Enter 发送，Shift+Enter 换行`"
              :disabled="disabled" aria-label="输入消息" @keydown="keydown"/>
    <div class="agent-composer-foot">
      <span class="agent-composer-hint">内容由 AI 生成，请自行核对</span>
      <button v-if="busy" type="button" class="btn btn-ghost btn-sm" @click="emit('stop')">
        <Square :size="12"/>停止生成
      </button>
      <cdc-button v-else type="primary" :disabled="!canSend" @click="send">
        <Send :size="13"/>发送
      </cdc-button>
    </div>
  </div>
</template>
