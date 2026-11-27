<script setup>
/** 沙箱预览：iframe 没有 allow-same-origin，脚本跑在不透明 origin 里。 */
import { computed, ref, watch } from 'vue'
import { RotateCw } from 'lucide-vue-next'
import { buildSrcdoc, normalizeLang } from '../../agent/codeMeta'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  lang: { type: String, default: '' },
  code: { type: String, default: '' }
})
const emit = defineEmits(['update:modelValue'])

const key = ref(0)
const srcDoc = computed(() => buildSrcdoc(props.lang, props.code))

watch(() => props.modelValue, open => { if (open) key.value += 1 })
</script>

<template>
  <cdc-modal :model-value="modelValue" :title="`运行预览 · ${normalizeLang(lang)}`" width="min(960px,96vw)"
             @update:model-value="emit('update:modelValue', $event)">
    <template #subtitle>AI 生成内容，仅在沙箱中运行；不允许访问页面数据或发起网络请求</template>
    <div class="agent-preview-bar">
      <span class="agent-preview-dot"/>
      <span>{{ normalizeLang(lang) }} 沙箱</span>
      <span style="flex:1"/>
      <button type="button" class="btn btn-ghost btn-sm" @click="key += 1"><RotateCw :size="12"/>重新运行</button>
    </div>
    <iframe :key="key" class="agent-preview-frame" :srcdoc="srcDoc"
            sandbox="allow-scripts allow-modals" referrerpolicy="no-referrer" title="代码运行预览"/>
  </cdc-modal>
</template>
