<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { api } from '../../api'
import { CdcMessage, CdcMessageBox } from '../../components/ui/feedback'
import { formatTime, intervalUnits } from '../../triggerMeta'

/** 没有预设可选时的兜底表达式（每 5 分钟），保证弹窗永远有值可提交。 */
const FALLBACK_CRON = '0 */5 * * * *'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  flow: { type: Object, default: null }
})
const emit = defineEmits(['update:modelValue', 'saved'])

const form = reactive({
  enabled: true,
  type: 'CRON',
  cron: FALLBACK_CRON,
  intervalValue: 5,
  intervalUnit: 'minute'
})

// 常用预设存在后端（全团队共享），这里只做展示与增删
const presets = ref([])
const presetEdit = ref(false)
const newPreset = reactive({ label: '', cron: '' })
const presetBusy = ref(false)
const preview = reactive({ loading: false, valid: null, times: [], error: '', timeZone: '' })
const saving = ref(false)
const clearing = ref(false)

const visible = computed({
  get: () => props.modelValue,
  set: value => emit('update:modelValue', value)
})

/** 间隔换算成秒；单位缺失时按分钟算，避免提交 null 被后端拒掉。 */
const intervalSeconds = computed(() => {
  const unit = intervalUnits.find(item => item.value === form.intervalUnit) || intervalUnits[0]
  const value = Number(form.intervalValue)
  return Number.isFinite(value) && value > 0 ? value * unit.seconds : null
})

/** 已保存过调度才显示「清空」，否则弹窗里多一个危险按钮没意义。 */
const hasSchedule = computed(() => !!props.flow?.scheduleType)

function reset() {
  const flow = props.flow || {}
  form.enabled = flow.scheduleEnabled ?? true
  form.type = flow.scheduleType || 'CRON'
  form.cron = flow.scheduleCron || FALLBACK_CRON
  const seconds = Number(flow.scheduleIntervalSeconds || 0)
  if (seconds > 0) {
    // 优先用能整除的最大单位，回显才不会变成「每 1440 分钟」
    const unit = [...intervalUnits].reverse().find(item => seconds % item.seconds === 0) || intervalUnits[0]
    form.intervalValue = seconds / unit.seconds
    form.intervalUnit = unit.value
  } else {
    form.intervalValue = 5
    form.intervalUnit = 'minute'
  }
  preview.valid = null
  preview.times = []
  preview.error = ''
}

watch(() => props.modelValue, open => {
  if (open) {
    reset()
    presetEdit.value = false
    loadPresets()
  }
})

// 弹窗里的 cron 预设：选中即填入表达式，用户仍可继续手改
const presetValue = computed({
  get: () => presets.value.find(item => item.cron === form.cron.trim())?.cron ?? '',
  set: value => { if (value) form.cron = value }
})

async function loadPresets() {
  try {
    const list = await api('/flows/schedule/presets')
    presets.value = Array.isArray(list) ? list : []
  } catch {
    // 预设拉不到不该挡住调度配置本身，静默退回「只有输入框」
    presets.value = []
  }
}

async function savePresets(next) {
  presetBusy.value = true
  try {
    const saved = await api('/flows/schedule/presets', {
      method: 'PUT',
      body: JSON.stringify({ presets: next })
    })
    presets.value = Array.isArray(saved) ? saved : next
    CdcMessage.success('预设已更新')
    return true
  } catch (e) {
    CdcMessage.error(e.message)
    return false
  } finally {
    presetBusy.value = false
  }
}

async function addPreset() {
  const label = newPreset.label.trim()
  const cron = newPreset.cron.trim()
  if (!label || !cron) {
    CdcMessage.warning('请填写预设名称和 cron 表达式')
    return
  }
  const done = await savePresets([...presets.value, { label, cron }])
  if (done) {
    newPreset.label = ''
    newPreset.cron = ''
  }
}

async function removePreset(index) {
  await savePresets(presets.value.filter((_, i) => i !== index))
}

let timer = null
/** 边输入边预览：非法表达式直接把原因显示在弹窗里，不用等到保存才报错。 */
async function requestPreview() {
  if (!form.enabled) return
  preview.loading = true
  try {
    const body = await api('/flows/schedule/preview', {
      method: 'POST',
      body: JSON.stringify({
        type: form.type,
        cron: form.type === 'CRON' ? form.cron : null,
        intervalSeconds: form.type === 'INTERVAL' ? intervalSeconds.value : null
      })
    })
    preview.valid = !!body.valid
    preview.times = body.nextRunTimes || []
    preview.error = body.error || ''
    preview.timeZone = body.timeZone || ''
  } catch (e) {
    preview.valid = false
    preview.times = []
    preview.error = e.message
  } finally {
    preview.loading = false
  }
}

function schedulePreview() {
  clearTimeout(timer)
  timer = setTimeout(requestPreview, 300)
}

watch(() => [form.enabled, form.type, form.cron, form.intervalValue, form.intervalUnit], () => {
  if (!props.modelValue) return
  resetPreviewState()
  schedulePreview()
})

function resetPreviewState() {
  preview.valid = null
  preview.times = []
  preview.error = ''
}

async function save() {
  if (!props.flow) return
  if (!form.enabled && !form.type) {
    CdcMessage.warning('请选择调度方式')
    return
  }
  // 预览已经明确报错就别提交了，省得用户看到一次 400 才知道表达式写错
  if (form.enabled && preview.valid === false) {
    CdcMessage.warning(preview.error || '调度表达式无效')
    return
  }
  saving.value = true
  try {
    await api(`/flows/${props.flow.id}/schedule`, {
      method: 'PUT',
      body: JSON.stringify({
        enabled: form.enabled,
        type: form.type,
        cron: form.type === 'CRON' ? form.cron.trim() : null,
        intervalSeconds: form.type === 'INTERVAL' ? intervalSeconds.value : null
      })
    })
    CdcMessage.success(form.enabled ? '调度已保存' : '调度已停用')
    visible.value = false
    emit('saved')
  } catch (e) {
    CdcMessage.error(e.message)
  } finally {
    saving.value = false
  }
}

async function clear() {
  if (!props.flow) return
  try {
    await CdcMessageBox.confirm(
      '清空后这条数据流不会再自动运行，已保存的表达式也会一起删除。确定清空？',
      '清空调度', { type: 'warning' })
  } catch {
    return
  }
  clearing.value = true
  try {
    await api(`/flows/${props.flow.id}/schedule`, { method: 'DELETE' })
    CdcMessage.success('调度已清空')
    visible.value = false
    emit('saved')
  } catch (e) {
    CdcMessage.error(e.message)
  } finally {
    clearing.value = false
  }
}
</script>

<template>
  <cdc-modal v-model="visible" title="调度配置" width="min(560px,94vw)">
    <cdc-form>
      <cdc-form-item label="启用调度">
        <cdc-switch v-model="form.enabled" active-text="已启用" inactive-text="已停用"/>
      </cdc-form-item>

      <cdc-form-item label="调度方式" required>
        <cdc-radio-group v-model="form.type">
          <cdc-radio-button value="CRON">定时</cdc-radio-button>
          <cdc-radio-button value="INTERVAL">固定间隔</cdc-radio-button>
        </cdc-radio-group>
      </cdc-form-item>

      <template v-if="form.type === 'CRON'">
        <cdc-form-item label="常用预设">
          <div class="preset-row">
            <cdc-select v-model="presetValue" clearable placeholder="选择预设或直接写表达式" style="flex:1">
              <cdc-option v-for="preset in presets" :key="preset.cron"
                          :label="preset.label" :value="preset.cron"/>
            </cdc-select>
            <button type="button" class="btn btn-ghost btn-sm" @click="presetEdit = !presetEdit">
              {{ presetEdit ? '收起' : '管理' }}
            </button>
          </div>

          <!-- 增删预设直接落库：全团队共享，不需要再点一次「保存」 -->
          <div v-if="presetEdit" class="preset-editor">
            <div v-if="!presets.length" class="muted preset-empty">还没有预设，添加一条试试</div>
            <div v-for="(preset, index) in presets" :key="preset.cron" class="preset-line">
              <span class="preset-name">{{ preset.label }}</span>
              <code class="preset-cron">{{ preset.cron }}</code>
              <button type="button" class="icon-btn" :disabled="presetBusy"
                      :aria-label="`删除预设 ${preset.label}`" @click="removePreset(index)">✕</button>
            </div>
            <div class="preset-line preset-add">
              <cdc-input v-model="newPreset.label" placeholder="名称，如 每天 06:30" aria-label="新预设名称"/>
              <cdc-input v-model="newPreset.cron" placeholder="0 30 6 * * *" aria-label="新预设 cron"/>
              <button type="button" class="btn btn-sm" :disabled="presetBusy" @click="addPreset">添加</button>
            </div>
            <p class="muted preset-tip">预设全团队共享；删除后不可恢复。</p>
          </div>
        </cdc-form-item>
        <cdc-form-item label="cron 表达式" required
                       help="6 段：秒 分 时 日 月 周（例：0 0 2 * * * 表示每天 02:00）。时区取系统配置。">
          <cdc-input v-model="form.cron" placeholder="0 0 2 * * *" aria-label="cron 表达式"/>
        </cdc-form-item>
      </template>

      <cdc-form-item v-else label="运行间隔" required>
        <div class="schedule-interval">
          <cdc-input-number v-model="form.intervalValue" :min="1" aria-label="间隔数值"/>
          <cdc-select v-model="form.intervalUnit" style="width:110px" aria-label="间隔单位">
            <cdc-option v-for="unit in intervalUnits" :key="unit.value"
                        :label="unit.label" :value="unit.value"/>
          </cdc-select>
        </div>
      </cdc-form-item>

      <cdc-form-item label="接下来 3 次">
        <div class="schedule-preview">
          <p v-if="!form.enabled" class="muted">调度已停用，保存后不会自动运行。</p>
          <p v-else-if="preview.valid === false" class="alert-bar error">{{ preview.error }}</p>
          <p v-else-if="preview.loading && !preview.times.length" class="muted">正在计算…</p>
          <ul v-else-if="preview.times.length">
            <li v-for="time in preview.times" :key="time" class="mono">{{ formatTime(time) }}</li>
          </ul>
          <p v-else class="muted">—</p>
          <p v-if="preview.timeZone" class="muted schedule-zone">时区：{{ preview.timeZone }}</p>
        </div>
      </cdc-form-item>

      <p v-if="flow?.scheduleError" class="alert-bar error">
        上次调度失败：{{ flow.scheduleError }}
      </p>
    </cdc-form>

    <template #footer>
      <button v-if="hasSchedule" class="btn btn-ghost danger" :disabled="clearing || saving" @click="clear">清空</button>
      <span class="toolbar-spacer"/>
      <cdc-button @click="visible = false">取消</cdc-button>
      <cdc-button type="primary" :loading="saving" @click="save">保存</cdc-button>
    </template>
  </cdc-modal>
</template>

<style scoped>
.schedule-interval { display: flex; align-items: center; gap: 8px; }
.schedule-interval :deep(input) { width: 140px; }
.schedule-preview ul { margin: 0; padding-left: 18px; display: flex; flex-direction: column; gap: 2px; }
.schedule-preview li { font-size: 12px; color: var(--fg); }
.schedule-preview p { margin: 0; font-size: 12px; }
.schedule-zone { margin-top: 4px !important; font-size: 11px !important; }

.preset-row { display: flex; align-items: center; gap: 8px; }
.preset-editor {
  margin-top: 8px; padding: 10px; border: 1px solid var(--border); border-radius: 6px;
  background: var(--muted); display: flex; flex-direction: column; gap: 6px;
}
.preset-line { display: flex; align-items: center; gap: 8px; }
.preset-name { flex: 0 0 auto; min-width: 96px; font-size: 12px; color: var(--fg); }
.preset-cron { flex: 1; font: 11.5px var(--mono); color: var(--muted-fg); }
.preset-line .icon-btn { color: var(--muted-fg); }
.preset-line .icon-btn:hover { color: var(--danger); }
.preset-add :deep(.input-control) { flex: 1; }
.preset-add :deep(input) { width: 100%; }
.preset-empty { font-size: 12px; }
.preset-tip { margin: 0; font-size: 11px; }
</style>
