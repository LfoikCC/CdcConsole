<script setup>
import { nextTick, onBeforeUnmount, onMounted, ref } from 'vue'

/**
 * 功能说明的问号图标。
 *
 * <p>以前这些说明是一整行灰字排在控件下面，表单一长就全是小字，重点被淹掉；
 * 现在收进标签后面的「?」，鼠标移上去/键盘聚焦才展开。
 */
defineProps({ text: { type: String, required: true } })

const open = ref(false)
const dot = ref(null)
/** 气泡位置：left/top 是视口坐标，align/placement 决定往哪个方向展开。 */
const pos = ref({ left: 0, top: 0, align: 'center', placement: 'top' })

function place() {
  const rect = dot.value?.getBoundingClientRect()
  if (!rect) return
  // 贴着视口边缘时改成左/右对齐，避免气泡被切掉
  const align = rect.left < 180 ? 'start' : (window.innerWidth - rect.right < 180 ? 'end' : 'center')
  // 上方空间不够就翻到下面
  const placement = rect.top < 90 ? 'bottom' : 'top'
  pos.value = {
    left: align === 'start' ? rect.left : align === 'end' ? rect.right : rect.left + rect.width / 2,
    top: rect.top - 8,
    bottom: rect.bottom + 8,
    align,
    placement
  }
}

function show() {
  open.value = true
  nextTick(place)
}

function hide() {
  open.value = false
}

/** 页面一滚，fixed 气泡就错位了，直接收起来 */
function onScroll() {
  if (open.value) hide()
}

onMounted(() => window.addEventListener('scroll', onScroll, true))
onBeforeUnmount(() => window.removeEventListener('scroll', onScroll, true))
</script>

<template>
  <span ref="dot" class="help-dot" role="img" tabindex="0" :aria-label="text"
        @pointerenter="show" @pointerleave="hide" @focus="show" @blur="hide">?</span>
  <Teleport to="body">
    <div v-if="open" class="help-bubble" role="tooltip"
         :class="[`is-${pos.align}`, `is-${pos.placement}`]"
         :style="{ left: `${pos.left}px`, top: `${pos.placement === 'top' ? pos.top : pos.bottom}px` }">{{ text }}</div>
  </Teleport>
</template>

<style scoped>
.help-dot {
  display: inline-flex; align-items: center; justify-content: center; flex: 0 0 auto;
  width: 13px; height: 13px; margin-left: 4px;
  border: 1px solid var(--muted-fg); border-radius: 50%;
  font-size: 9px; font-weight: 600; line-height: 1; color: var(--muted-fg);
  cursor: help; user-select: none; vertical-align: 1px;
}
.help-dot:hover, .help-dot:focus-visible {
  color: var(--primary); border-color: var(--primary); outline: none;
}
.help-bubble {
  position: fixed; z-index: 1200; max-width: min(320px, calc(100vw - 24px));
  padding: 7px 10px; border-radius: 5px;
  background: #303338; color: #fff; border: 1px solid rgba(255, 255, 255, .14);
  font-size: 12px; line-height: 1.55; text-align: left;
  box-shadow: 0 4px 14px rgba(0, 0, 0, .22); pointer-events: none;
}
.help-bubble.is-center { transform: translate(-50%, -100%); }
.help-bubble.is-start { transform: translate(0, -100%); }
.help-bubble.is-end { transform: translate(-100%, -100%); }
.help-bubble.is-center.is-bottom { transform: translate(-50%, 0); }
.help-bubble.is-start.is-bottom { transform: translate(0, 0); }
.help-bubble.is-end.is-bottom { transform: translate(-100%, 0); }
</style>
