<script setup>
import { computed } from 'vue'
import { formatNumber, kpiValue } from './biChartOption'
import { formatMetricValue, hasMetricFormat, kpiStyle } from './biCards'

const props = defineProps({ card: { type: Object, required: true }, data: { type: Object, default: null } })

const value = computed(() => kpiValue(props.data))
const metric = computed(() => props.card?.config?.metrics?.[0] || null)
// 设过数据格式就按格式走，否则保持原来的千分位显示
const text = computed(() => (hasMetricFormat(metric.value)
  ? formatMetricValue(value.value, metric.value)
  : formatNumber(value.value)))
const label = computed(() => {
  const alias = props.card?.config?.metrics?.[0]?.alias
  if (alias) return alias
  const columns = props.data?.columns || []
  return columns[0] || '指标'
})

// 视觉样式归一：老卡片没有新键时全部走 CSS 里的现状默认值。
// auto 颜色不写进内联样式，继续继承主题色。
const style = computed(() => kpiStyle(props.card?.config))
const valueStyle = computed(() => {
  const s = style.value
  return {
    fontSize: s.valueSize + 'px',
    fontWeight: s.valueWeight,
    ...(s.valueColor ? { color: s.valueColor } : {})
  }
})
const labelStyle = computed(() => {
  const s = style.value
  return {
    fontSize: s.labelSize + 'px',
    ...(s.labelPosition === 'top' ? { marginTop: 0, marginBottom: s.labelGap + 'px' } : { marginTop: s.labelGap + 'px' }),
    ...(s.labelColor ? { color: s.labelColor } : {})
  }
})
const labelOnTop = computed(() => style.value.labelPosition === 'top')
</script>

<template>
  <div class="bi-kpi" :style="{ alignItems: style.align === 'left' ? 'flex-start' : (style.align === 'right' ? 'flex-end' : 'center'), textAlign: style.align }">
    <div v-if="labelOnTop" class="bi-kpi-label" :style="labelStyle">{{ label }}</div>
    <div class="bi-kpi-value mono" :style="valueStyle">{{ text }}</div>
    <div v-if="!labelOnTop" class="bi-kpi-label" :style="labelStyle">{{ label }}</div>
  </div>
</template>
