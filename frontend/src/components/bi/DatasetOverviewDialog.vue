<script setup>
/**
 * 数据集概览：从卡片编辑器里就地看一个数据集的元信息和前若干行。
 *
 * <p>数据准备页是整页概览、新建卡片弹窗只有右侧字段栏，都没有「点表名看数据」的入口。
 * 这里单独做一个只读弹窗，预览固定取前 30 行，避免大表把浏览器拖死。
 */
import { computed, ref, watch } from 'vue'
import { api } from '../../api'
import DatabaseBrand from '../DatabaseBrand.vue'
import { DATASET_LABELS } from './biCards'

const PREVIEW_LIMIT = 30
const TYPE_BADGE = { TABLE: '直连库表', SQL: '自定义查询', EXCEL: 'Excel 导入', EXTRACT: '离线数据集' }
const ENGINE_LABELS = {
  MYSQL: 'MySQL', STARROCKS: 'StarRocks', STARROCKS_STREAM_LOAD: 'StarRocks',
  SQLSERVER: 'SQL Server', KAFKA: 'Kafka', EXCEL: 'Excel'
}

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  datasetId: { type: [Number, String], default: null },
  /** 外层已有的数据集列表：请求回来之前先拿它把标题显示出来 */
  datasets: { type: Array, default: () => [] }
})
const emit = defineEmits(['update:modelValue'])

const detail = ref(null)
const preview = ref(null)
const accounts = ref([])
const loading = ref(false)
const error = ref('')

const accountTypes = computed(() => new Map(accounts.value.map(item => [Number(item.id), item.accountType])))
/** 库表看数据账户类型，Excel 直接给 Excel 图标（与新建卡片弹窗保持同一套映射）。 */
function brandOf(item) {
  if (!item) return ''
  // 离线数据集没有数据账户，类型本身就能决定图标
  if (item.datasetType === 'EXCEL' || item.datasetType === 'EXTRACT') return item.datasetType
  return accountTypes.value.get(Number(item.accountId)) || ''
}
const info = computed(() => detail.value || props.datasets.find(item => item.id === props.datasetId) || null)
const engineName = computed(() => {
  const brand = brandOf(info.value)
  return ENGINE_LABELS[brand] || DATASET_LABELS[info.value?.datasetType] || ''
})
const columns = computed(() => preview.value?.columns || detail.value?.columns || [])
const previewRows = computed(() => preview.value?.rows || [])
const rowCount = computed(() => preview.value?.total ?? info.value?.rowCount ?? 0)
const columnCount = computed(() => columns.value.length || info.value?.columnCount || 0)
/** 数据大小后端没有可信字段，不编造，只在有值时展示。 */
const sizeText = computed(() => (detail.value?.size || detail.value?.dataSize) || '')

function stamp(value) {
  return value ? String(value).replace('T', ' ').slice(0, 16) : '—'
}

function formatCount(value) {
  const count = Number(value) || 0
  return count >= 10000 ? `${(count / 10000).toFixed(1)} 万` : String(count)
}

function cellText(value) {
  if (value === null || value === undefined || value === '') return '—'
  return String(value)
}

async function load() {
  detail.value = null
  preview.value = null
  error.value = ''
  if (props.datasetId == null) return
  loading.value = true
  try {
    if (!accounts.value.length) {
      try {
        const body = await api('/accounts?size=200')
        accounts.value = body.items || []
      } catch {
        accounts.value = []
      }
    }
    const [meta, rows] = await Promise.all([
      api(`/datasets/${props.datasetId}`),
      api(`/datasets/${props.datasetId}/rows?offset=0&limit=${PREVIEW_LIMIT}`)
    ])
    detail.value = meta
    preview.value = rows
  } catch (caught) {
    error.value = caught?.message || '数据集概览加载失败'
  } finally {
    loading.value = false
  }
}

watch([() => props.modelValue, () => props.datasetId], ([open]) => {
  if (open) load()
}, { immediate: true })
</script>

<template>
  <cdc-modal :model-value="modelValue" title="数据集概览" width="min(960px,96vw)"
             @update:model-value="emit('update:modelValue', $event)">
    <div v-if="loading" class="dv-state">加载数据集概览…</div>
    <div v-else-if="error" class="dv-state is-error">{{ error }}</div>
    <template v-else-if="info">
      <header class="dv-head">
        <DatabaseBrand :type="brandOf(info)" class="dv-brand"/>
        <div class="dv-title">
          <h3>{{ info.name }}</h3>
          <div class="dv-engine">
            <span>{{ engineName }}</span>
            <span class="bi-pick-badge" :class="'is-' + String(info.datasetType || '').toLowerCase()">
              {{ TYPE_BADGE[info.datasetType] || DATASET_LABELS[info.datasetType] || info.datasetType }}
            </span>
          </div>
        </div>
      </header>

      <div class="dv-meta">
        <span>{{ formatCount(rowCount) }} 行</span>
        <span>{{ columnCount }} 列</span>
        <span v-if="sizeText">数据大小 {{ sizeText }}</span>
        <span>创建时间 {{ stamp(info.createdAt) }}</span>
        <span>最近数据更新时间 {{ stamp(info.updatedAt) }}</span>
      </div>

      <div class="dv-desc">
        <span>描述</span>
        <p>{{ info.description || '暂无描述' }}</p>
      </div>

      <div class="dv-note">最多可预览 {{ PREVIEW_LIMIT }} 行数据</div>
      <div class="dv-table-wrap">
        <table class="dv-table">
          <thead>
            <tr>
              <th class="dv-index">#</th>
              <th v-for="(column, index) in columns" :key="column.name || index">
                {{ column.name || column.originalName }}
                <small v-if="column.dataType">{{ column.dataType }}</small>
              </th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(row, rowIndex) in previewRows" :key="rowIndex">
              <td class="dv-index">{{ rowIndex + 1 }}</td>
              <td v-for="(value, columnIndex) in row" :key="columnIndex" :title="cellText(value)">
                {{ cellText(value) }}
              </td>
            </tr>
            <tr v-if="!previewRows.length" class="dv-empty">
              <td :colspan="columns.length + 1">这个数据集还没有数据</td>
            </tr>
          </tbody>
        </table>
      </div>
    </template>
  </cdc-modal>
</template>
