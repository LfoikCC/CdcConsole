<script setup>
/**
 * 输入区：Enter 发送、Shift+Enter 换行；生成中切成停止按钮；可开启联网搜索。
 * 附件先上传到服务器，发送时只传 id；粘贴图片走同一条上传链路。
 */
import { computed, nextTick, ref } from 'vue'
import { ArrowUp, Globe, ImagePlus, Paperclip, Square, X } from 'lucide-vue-next'
import { upload } from '../../api'
import { CdcMessage } from '../ui/feedback'

const props = defineProps({
  busy: { type: Boolean, default: false },
  disabled: { type: Boolean, default: false },
  model: { type: String, default: '' },
  searchConfigured: { type: Boolean, default: false }
})
const emit = defineEmits(['send', 'stop'])

const text = ref('')
const searchOn = ref(false)
const attachments = ref([])
const uploading = ref(false)
const editor = ref(null)
const fileInput = ref(null)
const canSend = computed(() => !props.disabled && !props.busy && !uploading.value
  && (!!text.value.trim() || attachments.value.length > 0))

/** 按内容增高，最多 180px；去掉浏览器自带的拖动把手。 */
async function resize() {
  await nextTick()
  const el = editor.value
  if (!el) return
  el.style.height = 'auto'
  el.style.height = Math.min(180, Math.max(62, el.scrollHeight)) + 'px'
}

function send() {
  if (!canSend.value) return
  emit('send', text.value.trim(), searchOn.value && props.searchConfigured, attachments.value.map(item => item.id))
  text.value = ''
  attachments.value = []
  resize()
}

function keydown(event) {
  if (event.key !== 'Enter' || event.shiftKey || event.isComposing) return
  event.preventDefault()
  if (props.busy) return
  send()
}

async function addFiles(files) {
  const list = [...(files || [])]
  if (!list.length) return
  uploading.value = true
  try {
    for (const file of list) {
      const form = new FormData()
      form.append('file', file)
      const saved = await upload('/agent/attachments', form)
      attachments.value.push({ id: saved.id, name: saved.name, contentType: saved.contentType, url: saved.url })
    }
  } catch (e) {
    CdcMessage.error(e.message)
  } finally {
    uploading.value = false
    if (fileInput.value) fileInput.value.value = ''
  }
}

function onPaste(event) {
  const files = [...(event.clipboardData?.files || [])].filter(file => file.type.startsWith('image/'))
  if (!files.length) return
  event.preventDefault()
  addFiles(files)
}

function remove(index) { attachments.value.splice(index, 1) }
function isImage(item) { return !!item.contentType && item.contentType.startsWith('image/') }
</script>

<template>
  <div class="agent-composer" :class="{ 'is-disabled': disabled }">
    <div v-if="attachments.length" class="agent-attachments">
      <div v-for="(item, index) in attachments" :key="item.id" class="agent-attachment" :title="item.name">
        <img v-if="isImage(item)" :src="item.url" :alt="item.name"/>
        <span v-else class="agent-attachment-file">{{ item.name }}</span>
        <button type="button" class="agent-attachment-remove" :aria-label="`移除 ${item.name}`" @click="remove(index)">
          <X :size="11"/>
        </button>
      </div>
    </div>
    <textarea ref="editor" v-model="text" class="agent-composer-input" rows="1"
              :placeholder="disabled ? '请先配置智能体模型' : `给 ${model || '智能体'} 发送消息，Enter 发送，Shift+Enter 换行`"
              :disabled="disabled" aria-label="输入消息" @input="resize" @paste="onPaste" @keydown="keydown"/>
    <div class="agent-composer-foot">
      <button v-if="searchConfigured" type="button" class="agent-search-toggle"
              :class="{ 'is-active': searchOn }" :aria-pressed="searchOn"
              :title="searchOn ? '已开启：模型需要时会自行联网搜索' : '已关闭：模型不会联网搜索'"
              @click="searchOn = !searchOn">
        <Globe :size="13"/>智能搜索
      </button>
      <span class="agent-composer-hint">{{ uploading ? '上传中…' : '内容由 AI 生成，请自行核对' }}</span>
      <input ref="fileInput" type="file" multiple class="agent-file-input"
             accept="image/*,.txt,.md,.csv,.json,.html,.xml,.yaml,.yml,.log,.sql,.js,.ts,.java,.py,.pdf"
             @change="addFiles($event.target.files)"/>
      <button type="button" class="agent-attach-btn" aria-label="上传附件" title="上传附件"
              :disabled="disabled || busy || uploading" @click="fileInput?.click()">
        <Paperclip :size="16"/>
      </button>
      <button v-if="busy" type="button" class="agent-send-btn is-stop" aria-label="停止生成" @click="emit('stop')">
        <Square :size="15"/>
      </button>
      <button v-else type="button" class="agent-send-btn" aria-label="发送"
              :disabled="!canSend" @click="send">
        <ArrowUp :size="18"/>
      </button>
    </div>
  </div>
</template>
