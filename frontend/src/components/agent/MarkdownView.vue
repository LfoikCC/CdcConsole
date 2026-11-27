<script setup>
/** 助手回复渲染：Markdown 段走 DOMPurify 白名单，代码块交给真组件。 */
import { computed } from 'vue'
import DOMPurify from 'dompurify'
import CodeBlock from './CodeBlock.vue'
import { parseBlocks } from '../../agent/blocks'

const props = defineProps({ content: { type: String, default: '' } })

const blocks = computed(() => parseBlocks(props.content).map(block => {
  if (block.type !== 'markdown') return block
  return {
    ...block,
    // markdown-it 的 html:false 已经转义了原始 HTML，这里再做一遍白名单兜底
    safe: DOMPurify.sanitize(block.html, { ADD_ATTR: ['target', 'rel'] })
  }
}))
</script>

<template>
  <div class="agent-markdown">
    <template v-for="(block, index) in blocks" :key="index">
      <div v-if="block.type === 'markdown'" class="agent-md-text" v-html="block.safe"/>
      <CodeBlock v-else :lang="block.lang" :code="block.code" :index="index" :closed="block.closed"/>
    </template>
  </div>
</template>
