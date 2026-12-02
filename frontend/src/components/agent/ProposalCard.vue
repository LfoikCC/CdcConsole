<script setup>
/** AI 生成方案的确认卡片：展示预览，用户确认后才真正写库。 */
import { computed } from 'vue'
import { AlertCircle, Loader2 } from 'lucide-vue-next'
import { kindLabel, statusLabel } from '../../agent/proposals'

const props = defineProps({
  proposal: { type: Object, required: true },
  busy: { type: Boolean, default: false }
})
const emit = defineEmits(['confirm', 'reject'])

function parse(raw) {
  if (!raw) return null
  try { return JSON.parse(raw) } catch { return null }
}

const preview = computed(() => parse(props.proposal.previewJson))
const cards = computed(() => preview.value?.cards || [])
const status = computed(() => props.proposal.status || 'PENDING')
const pending = computed(() => status.value === 'PENDING')
const summary = computed(() => preview.value?.summary || preview.value?.dashboardTitle || '')
</script>

<template>
  <div class="agent-proposal" :class="'is-' + status.toLowerCase()">
    <div class="agent-proposal-head">
      <span class="agent-proposal-kind">{{ kindLabel(proposal.kind) }}</span>
      <span class="agent-proposal-status">{{ statusLabel(status) }}</span>
    </div>
    <div v-if="summary" class="agent-proposal-summary">{{ summary }}</div>
    <div v-if="cards.length" class="agent-proposal-cards">
      <div v-for="(card, index) in cards" :key="index" class="agent-proposal-card">
        <div class="agent-proposal-card-head">
          <span class="agent-proposal-type">{{ card.type }}</span>
          <strong>{{ card.title || '未命名卡片' }}</strong>
          <span class="agent-proposal-layout">数据集 {{ card.datasetId }} · {{ card.layout?.w }}×{{ card.layout?.h }}</span>
        </div>
        <div v-if="card.config?.dimensions?.length || card.config?.metrics?.length" class="agent-proposal-fields">
          <span v-for="d in card.config?.dimensions || []" :key="'d-' + d.column" class="agent-proposal-chip">
            维度 {{ d.column }}
          </span>
          <span v-for="m in card.config?.metrics || []" :key="'m-' + m.column" class="agent-proposal-chip">
            度量 {{ m.column }} {{ m.agg }}
          </span>
        </div>
        <table v-if="card.columns?.length && card.rows?.length" class="agent-proposal-sample">
          <thead>
            <tr><th v-for="column in card.columns" :key="column">{{ column }}</th></tr>
          </thead>
          <tbody>
            <tr v-for="(row, rowIndex) in card.rows.slice(0, 5)" :key="rowIndex">
              <td v-for="(cell, cellIndex) in row" :key="cellIndex">{{ cell }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
    <div v-if="preview?.dashboardFilters?.length" class="agent-proposal-filters">
      <span class="agent-proposal-filters-title">看板筛选器</span>
      <span v-for="f in preview.dashboardFilters" :key="f.id || f.column" class="agent-proposal-chip">
        {{ f.name || f.column }}
      </span>
    </div>
    <div v-if="preview?.nodes?.length" class="agent-proposal-graph">
      <div class="agent-proposal-graph-meta">
        {{ preview.nodeCount }} 个节点 · {{ preview.edgeCount }} 条连线
      </div>
      <div v-for="node in preview.nodes" :key="node.id" class="agent-proposal-node">
        <span class="agent-proposal-type">{{ node.type }}</span>
        <span>{{ node.name || node.id }}</span>
      </div>
    </div>
    <div v-if="proposal.errorMessage" class="agent-proposal-error">
      <AlertCircle :size="12"/><span>{{ proposal.errorMessage }}</span>
    </div>
    <div v-if="pending" class="agent-proposal-actions">
      <button type="button" class="btn btn-ghost btn-sm" :disabled="busy" @click="emit('reject', proposal.id)">放弃</button>
      <button type="button" class="btn btn-primary btn-sm" :disabled="busy" @click="emit('confirm', proposal.id)">
        <Loader2 v-if="busy" :size="12" class="spin"/>确认执行
      </button>
    </div>
  </div>
</template>
