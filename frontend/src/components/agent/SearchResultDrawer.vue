<script setup>
/** 右侧浮窗：显示这条回复联网搜索时看了哪些网页。 */
import { computed } from 'vue'
import { ExternalLink, X } from 'lucide-vue-next'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  payload: { type: Object, default: null }
})
const emit = defineEmits(['update:modelValue'])

const results = computed(() => props.payload?.results || [])
const query = computed(() => props.payload?.query || '')

function open(url) {
  if (!url) return
  window.open(url, '_blank', 'noopener,noreferrer')
}
</script>

<template>
  <Teleport to="body">
    <div v-if="modelValue" class="agent-search-overlay" @click.self="emit('update:modelValue', false)">
      <aside class="agent-search-drawer" role="dialog" aria-label="搜索结果">
        <header class="agent-search-head">
          <div>
            <strong>搜索结果</strong>
            <p v-if="query" :title="query">{{ query }}</p>
          </div>
          <button type="button" class="icon-btn" aria-label="关闭" @click="emit('update:modelValue', false)">
            <X :size="16"/>
          </button>
        </header>
        <div class="agent-search-list">
          <button v-for="(item, index) in results" :key="index" type="button" class="agent-search-item"
                  @click="open(item.url)">
            <div class="agent-search-item-head">
              <span class="agent-search-index">{{ index + 1 }}</span>
              <span class="agent-search-title">{{ item.title || item.url }}</span>
              <ExternalLink :size="11"/>
            </div>
            <div class="agent-search-meta">
              <span v-if="item.source">{{ item.source }}</span>
              <span v-if="item.date">{{ item.date }}</span>
            </div>
            <p class="agent-search-snippet">{{ item.snippet }}</p>
            <div class="agent-search-url">{{ item.url }}</div>
          </button>
          <p v-if="!results.length" class="agent-search-empty">这条回复没有搜索记录。</p>
        </div>
      </aside>
    </div>
  </Teleport>
</template>
