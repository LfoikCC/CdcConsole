<script setup>
/**
 * 智能体模型配置：可以存多条，启用哪条就用哪条。
 *
 * <p>两种通道：OpenAI 兼容接口（云端 API 或本机 MTPLX / Ollama / vLLM 推理服务），
 * 或本机 CodeBuddy CLI（复用登录额度，不用填密钥）。
 * 密钥只回掩码，编辑时留空表示保留原值。
 */
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { api } from '../../api'
import { CdcMessage, CdcMessageBox } from '../ui/feedback'

/** 本机推理服务的常见地址：选中预设后自动填好地址，省得手敲。 */
const PRESETS = {
  api: { baseUrl: '' },
  mtplx: { baseUrl: 'http://127.0.0.1:8000/v1' },
  ollama: { baseUrl: 'http://127.0.0.1:11434/v1' },
  cli: { baseUrl: '' }
}

// maxTokens 为 null 表示不限制，提交时转成 0 交给后端省略 max_tokens
const global = reactive({ enabled: false, maxTokens: null, timeoutSeconds: 120 })
const models = ref([])
const busy = ref(false)
const testing = ref(false)
const editingId = ref(null)   // null 表示新增
// 列表页 / 表单页：模型的新增与编辑放在二级页面，列表页只做浏览与启用
const view = ref('list')

const form = reactive({
  name: '', type: 'api', preset: 'api', baseUrl: '', apiKey: '', model: '', command: 'codebuddy', contextWindow: ''
})
const modelOptions = ref([])
const discovering = ref(false)

// 下拉框绑的是 preset，所以通道判断一律看 preset：type 只在提交时从 preset 推导
const isCli = computed(() => form.preset === 'cli')
// 本机推理服务不需要密钥，界面不显示密钥输入框
const isLocal = computed(() => form.preset === 'mtplx' || form.preset === 'ollama')
const editing = computed(() => models.value.find(item => item.id === editingId.value) || null)

// 模型名是组合框：既能手填，也能从拉到的列表里选。输入时按关键字过滤。
const listOpen = ref(false)
const filteredModels = computed(() => {
  const keyword = (form.model || '').trim().toLowerCase()
  if (!keyword) return modelOptions.value
  return modelOptions.value.filter(item => item.toLowerCase().includes(keyword))
})

function openList() {
  if (modelOptions.value.length) listOpen.value = true
}

function toggleList() {
  if (!modelOptions.value.length) { discover(); return }
  listOpen.value = !listOpen.value
}

function pickModel(item) {
  form.model = item
  listOpen.value = false
}

// 点到组合框外面就收起候选列表
function onDocumentClick(event) {
  if (!event.target.closest?.('.agent-model-pick')) listOpen.value = false
}

/** 切换预设时把地址带过去，但已经手填过的地址不覆盖。 */
watch(() => form.preset, (next, prev) => {
  const preset = PRESETS[next]
  if (!preset) return
  const prevUrl = prev ? PRESETS[prev]?.baseUrl : ''
  if (preset.baseUrl && (!form.baseUrl || form.baseUrl === prevUrl)) form.baseUrl = preset.baseUrl
  modelOptions.value = []
  listOpen.value = false
})

async function load() {
  try {
    const [config, list] = await Promise.all([api('/agent/config'), api('/agent/models')])
    global.enabled = !!config.enabled
    global.maxTokens = config.maxTokens > 0 ? config.maxTokens : null
    global.timeoutSeconds = config.timeoutSeconds || 120
    models.value = Array.isArray(list) ? list : []
  } catch (e) {
    CdcMessage.error(e.message)
  }
}

function resetForm() {
  editingId.value = null
  modelOptions.value = []
  listOpen.value = false
  Object.assign(form, { name: '', type: 'api', preset: 'api', baseUrl: '', apiKey: '', model: '', command: 'codebuddy', contextWindow: '' })
}

/** 按已保存的地址反推预设，编辑老配置时下拉框能显示正确项。 */
function presetOf(item) {
  if (item.type === 'cli') return 'cli'
  const url = (item.baseUrl || '').replace(/\/+$/, '')
  if (url === PRESETS.mtplx.baseUrl) return 'mtplx'
  if (url === PRESETS.ollama.baseUrl) return 'ollama'
  return 'api'
}

/** 列表里的通道标签。 */
function typeLabel(item) {
  if (item.type === 'cli') return 'CodeBuddy CLI'
  const preset = presetOf(item)
  if (preset === 'mtplx') return 'MTPLX 本地'
  if (preset === 'ollama') return 'Ollama 本地'
  return 'API'
}

/** 进入二级页面：新增模型。 */
function startAdd() {
  resetForm()
  view.value = 'form'
}

/** 进入二级页面：编辑已有模型。 */
function edit(item) {
  editingId.value = item.id
  Object.assign(form, {
    name: item.name || '',
    type: item.type || 'api',
    preset: presetOf(item),
    baseUrl: item.baseUrl || '',
    apiKey: '',
    model: item.model || '',
    command: item.command || 'codebuddy',
    contextWindow: item.contextWindow || ''
  })
  view.value = 'form'
}

/** 返回列表页。 */
function backToList() {
  resetForm()
  view.value = 'list'
}

async function discover() {
  discovering.value = true
  try {
    const body = await api('/agent/models/discover', {
      method: 'POST',
      body: JSON.stringify({
        // 与提交一致：通道从 preset 推导，type 字段只是后端的通道名
        type: isCli.value ? 'cli' : 'api',
        baseUrl: form.baseUrl, apiKey: form.apiKey,
        command: form.command, modelId: editingId.value
      })
    })
    const list = (body.models || []).map(item => item.id)
    modelOptions.value = list
    if (!list.length) {
      CdcMessage.warning('没有取到模型')
    } else if (list.length === 1 && !form.model) {
      form.model = list[0]
      CdcMessage.success(`取到 1 个模型`)
    } else {
      listOpen.value = true   // 取到列表就直接展开，省得再点一次
      CdcMessage.success(`取到 ${list.length} 个模型`)
    }
  } catch (e) {
    CdcMessage.error(e.message)
  } finally {
    discovering.value = false
  }
}

async function submit() {
  if (!form.name.trim()) { CdcMessage.warning('请填写模型名称'); return }
  busy.value = true
  try {
    // preset 只服务于界面提示，落库仍然是 api / cli 两种通道
    const { preset, ...rest } = form
    const payload = { ...rest, type: preset === 'cli' ? 'cli' : 'api' }
    if (!payload.apiKey) delete payload.apiKey   // 留空表示保留原密钥
    if (editingId.value == null) {
      await api('/agent/models', { method: 'POST', body: JSON.stringify(payload) })
      CdcMessage.success('模型已添加')
    } else {
      await api(`/agent/models/${editingId.value}`, { method: 'PATCH', body: JSON.stringify(payload) })
      CdcMessage.success('模型已更新')
    }
    resetForm()
    view.value = 'list'
    await load()
  } catch (e) {
    CdcMessage.error(e.message)
  } finally {
    busy.value = false
  }
}

async function enable(item) {
  try {
    await api(`/agent/models/${item.id}/enable`, { method: 'POST', body: '{}' })
    await load()
  } catch (e) {
    CdcMessage.error(e.message)
  }
}

async function remove(item) {
  try {
    await CdcMessageBox.confirm({
      title: '删除模型', message: `确定删除「${item.name}」？`, danger: true
    })
  } catch { return }
  try {
    await api(`/agent/models/${item.id}`, { method: 'DELETE' })
    if (editingId.value === item.id) resetForm()
    await load()
  } catch (e) {
    CdcMessage.error(e.message)
  }
}

async function saveGlobal() {
  busy.value = true
  try {
    // 留空 = 不限制，后端用 0 表示；下发时省略 max_tokens 交给服务端决定
    const payload = { ...global, maxTokens: global.maxTokens || 0 }
    await api('/agent/config', { method: 'PUT', body: JSON.stringify(payload) })
    CdcMessage.success('已保存')
  } catch (e) {
    CdcMessage.error(e.message)
  } finally {
    busy.value = false
  }
}

async function test() {
  testing.value = true
  try {
    const body = await api('/agent/config/test', { method: 'POST', body: '{}' })
    if (body.ok) CdcMessage.success('连接成功')
    else CdcMessage.error(body.message || '连接失败')
  } catch (e) {
    CdcMessage.error(e.message)
  } finally {
    testing.value = false
  }
}

onMounted(() => { load(); document.addEventListener('click', onDocumentClick) })
onBeforeUnmount(() => document.removeEventListener('click', onDocumentClick))
</script>

<template>
  <div class="agent-settings">
    <!-- 列表页：浏览模型、启用切换、进入二级页新增/编辑 -->
    <template v-if="view === 'list'">
      <div class="page-header">
        <div>
          <h1>智能体服务</h1>
          <p>可以保存多个模型，启用哪一个就用哪一个。支持云端 OpenAI 兼容接口（DeepSeek、通义、Kimi）、本机推理服务（MTPLX、Ollama、vLLM）和 CodeBuddy CLI。</p>
        </div>
      </div>

      <div class="agent-model-list">
        <div v-for="item in models" :key="item.id" class="agent-model-row" :class="{ active: item.enabled }">
          <div class="agent-model-main">
            <span class="agent-model-dot"/>
            <strong>{{ item.name }}</strong>
            <span class="agent-model-tag">{{ typeLabel(item) }}</span>
            <span class="agent-model-detail">{{ item.type === 'cli' ? (item.model || '默认模型') : item.model }}</span>
            <span v-if="item.enabled" class="agent-model-badge">使用中</span>
          </div>
          <div class="agent-model-actions">
            <cdc-button v-if="!item.enabled" size="sm" @click="enable(item)">启用</cdc-button>
            <cdc-button size="sm" @click="edit(item)">编辑</cdc-button>
            <cdc-button size="sm" @click="remove(item)">删除</cdc-button>
          </div>
        </div>
        <div v-if="!models.length" class="agent-model-empty">还没有模型，先添加一个。</div>
      </div>
      <div class="agent-model-add">
        <cdc-button type="primary" @click="startAdd">添加模型</cdc-button>
      </div>

      <div class="agent-model-global">
        <div class="agent-model-form-title">全局参数</div>
        <div class="agent-settings-grid">
          <label class="agent-setting-field">
            <span>启用智能体</span>
            <cdc-switch v-model="global.enabled"/>
          </label>
          <label class="agent-setting-field">
            <span>最大输出 token</span>
            <cdc-input-number v-model="global.maxTokens" :min="1" :max="1000000" placeholder="不限制"/>
          </label>
          <label class="agent-setting-field">
            <span>超时（秒）</span>
            <cdc-input-number v-model="global.timeoutSeconds" :min="30" :max="900"/>
          </label>
        </div>
        <div class="agent-settings-actions">
          <cdc-button :loading="testing" @click="test">测试当前模型</cdc-button>
          <cdc-button type="primary" :loading="busy" @click="saveGlobal">保存全局参数</cdc-button>
        </div>
      </div>
    </template>

    <!-- 二级页：新增或编辑单个模型 -->
    <template v-else>
      <div class="page-header agent-form-header">
        <div>
          <button type="button" class="agent-back" @click="backToList">← 返回模型列表</button>
          <h1>{{ editingId == null ? '添加模型' : `编辑「${editing?.name || ''}」` }}</h1>
        </div>
      </div>

      <div class="agent-model-form">
        <div class="agent-settings-grid">
          <label class="agent-setting-field">
            <span>名称</span>
            <cdc-input v-model="form.name"/>
          </label>
          <label class="agent-setting-field">
            <span>类型</span>
            <select v-model="form.preset" class="agent-model-select">
              <option value="api">OpenAI 兼容接口（云端）</option>
              <option value="mtplx">MTPLX 本地模型</option>
              <option value="ollama">Ollama 本地模型</option>
              <option value="cli">CodeBuddy CLI</option>
            </select>
          </label>
          <label class="agent-setting-field">
            <span>上下文长度</span>
            <cdc-input v-model="form.contextWindow"/>
          </label>

          <template v-if="!isCli">
            <label class="agent-setting-field">
              <span>服务地址</span>
              <cdc-input v-model="form.baseUrl"/>
            </label>
            <label class="agent-setting-field">
              <span>模型名</span>
              <div class="agent-model-pick">
                <button type="button" class="agent-pick-btn" :disabled="discovering" @click="discover">
                  <span v-if="discovering" class="agent-pick-spinner"/>
                  <span v-else>获取列表</span>
                </button>
                <cdc-input v-model="form.model" @focus="openList" @input="openList"/>
                <button type="button" class="agent-combo-toggle" aria-label="展开模型列表"
                        @click="toggleList">
                  <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor"
                       stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"><path d="m6 9 6 6 6-6"/></svg>
                </button>
                <ul v-if="listOpen && filteredModels.length" class="agent-combo-menu">
                  <li v-for="item in filteredModels" :key="item">
                    <button type="button" @click="pickModel(item)">{{ item }}</button>
                  </li>
                </ul>
              </div>
            </label>
            <label v-if="!isLocal" class="agent-setting-field">
              <span>API 密钥</span>
              <cdc-input v-model="form.apiKey" type="password"/>
            </label>
          </template>
          <template v-else>
            <label class="agent-setting-field">
              <span>命令</span>
              <cdc-input v-model="form.command"/>
            </label>
            <label class="agent-setting-field">
              <span>模型</span>
              <div class="agent-model-pick">
                <button type="button" class="agent-pick-btn" :disabled="discovering" @click="discover">
                  <span v-if="discovering" class="agent-pick-spinner"/>
                  <span v-else>获取列表</span>
                </button>
                <cdc-input v-model="form.model" @focus="openList" @input="openList"/>
                <button type="button" class="agent-combo-toggle" aria-label="展开模型列表"
                        @click="toggleList">
                  <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor"
                       stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"><path d="m6 9 6 6 6-6"/></svg>
                </button>
                <ul v-if="listOpen && filteredModels.length" class="agent-combo-menu">
                  <li v-for="item in filteredModels" :key="item">
                    <button type="button" @click="pickModel(item)">{{ item }}</button>
                  </li>
                </ul>
              </div>
            </label>
          </template>
        </div>
        <div class="agent-settings-actions">
          <cdc-button @click="backToList">取消</cdc-button>
          <cdc-button type="primary" :loading="busy" @click="submit">
            {{ editingId == null ? '添加' : '保存' }}
          </cdc-button>
        </div>
      </div>
    </template>
  </div>
</template>
