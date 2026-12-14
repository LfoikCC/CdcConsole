<script setup>
import { useRouter } from 'vue-router'
import { FileQuestion } from 'lucide-vue-next'

const router = useRouter()
</script>

<template>
  <div class="not-found">
    <FileQuestion :size="44"/>
    <h1>页面不存在</h1>
    <p>链接可能已经失效，或者地址输错了。</p>
    <div class="not-found-actions">
      <button class="console-btn primary" @click="router.push('/bi/dashboards')">回到数据分析</button>
      <button class="console-btn" @click="router.back()">返回上一页</button>
    </div>
  </div>
</template>

<style scoped>
.not-found {
  display: flex; flex-direction: column; align-items: center; justify-content: center;
  gap: 10px; min-height: 60vh; color: var(--muted-fg); text-align: center; padding: 24px;
}
.not-found h1 { margin: 4px 0 0; font-size: 18px; font-weight: 600; color: var(--foreground); }
.not-found p { margin: 0; font-size: 13px; }
.not-found-actions { display: flex; gap: 8px; margin-top: 6px; }
</style>
