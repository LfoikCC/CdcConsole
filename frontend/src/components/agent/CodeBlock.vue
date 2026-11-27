<script setup>
/** 回复里的代码块：语言标签 + 复制 + 下载 + 运行预览（仅前端语言）。 */
import { computed, ref } from 'vue'
import { Check, Copy, Download, Play } from 'lucide-vue-next'
import { CdcMessage } from '../ui/feedback'
import CodePreview from './CodePreview.vue'
import { canPreview, extensionOf, normalizeLang } from '../../agent/codeMeta'

const props = defineProps({
  lang: { type: String, default: '' },
  code: { type: String, default: '' },
  index: { type: Number, default: 0 },
  closed: { type: Boolean, default: true }
})

const language = computed(() => normalizeLang(props.lang))
const previewable = computed(() => canPreview(props.lang))
const copied = ref(false)
const previewOpen = ref(false)

async function copy() {
  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(props.code)
    } else {
      const textarea = document.createElement('textarea')
      textarea.value = props.code
      textarea.style.position = 'fixed'
      textarea.style.opacity = '0'
      document.body.appendChild(textarea)
      textarea.select()
      if (!document.execCommand('copy')) throw new Error('复制失败')
      textarea.remove()
    }
    copied.value = true
    CdcMessage.success('代码已复制')
    setTimeout(() => { copied.value = false }, 1500)
  } catch {
    CdcMessage.warning('复制失败，请手动选中代码复制')
  }
}

function download() {
  const blob = new Blob([props.code], { type: 'text/plain;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = `snippet-${props.index + 1}.${extensionOf(props.lang)}`
  document.body.appendChild(link)
  link.click()
  link.remove()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}
</script>

<template>
  <div class="agent-code">
    <header class="agent-code-head">
      <span class="agent-code-lang">{{ language }}</span>
      <span v-if="!closed" class="agent-code-streaming">生成中…</span>
      <span class="agent-code-spacer"/>
      <button type="button" class="agent-code-action" title="复制代码" aria-label="复制代码" @click="copy">
        <Check v-if="copied" :size="13"/><Copy v-else :size="13"/>
      </button>
      <button type="button" class="agent-code-action" title="下载代码" aria-label="下载代码" @click="download">
        <Download :size="13"/>
      </button>
      <button v-if="previewable" type="button" class="agent-code-action is-preview" title="运行预览"
              aria-label="运行预览" @click="previewOpen = true">
        <Play :size="13"/>
      </button>
    </header>
    <pre class="agent-code-body"><code>{{ code }}</code></pre>
    <CodePreview v-model="previewOpen" :lang="lang" :code="code"/>
  </div>
</template>
