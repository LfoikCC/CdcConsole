<script setup>
/**
 * 智能体模型配置：可以存多条，启用哪条就用哪条。
 *
 * <p>两种类型：OpenAI 兼容接口（要地址与密钥），或本机 CodeBuddy CLI（复用登录额度，不用填密钥）。
 * 密钥只回掩码，编辑时留空表示保留原值。
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { api } from '../../api'
import { CdcMessage, CdcMessageBox } from '../ui/feedback'

const global = reactive({ enabled: false, maxTokens: 2048, timeoutSeconds: 120 })
const models = ref([])
const busy = ref(false)
const testing = ref(false)
const editingId = ref(null)   // null 表示新增
// 列表页 / 表单页：模型的新增与编辑放在二级页面，列表页只做浏览与启用
const view = ref('list')

const form = reactive({
  name: '', type: 'api', baseUrl: '', apiKey: '', model: '', command: 'codebuddy', contextWindow: ''
})
const keyConfigured = ref(false)
const keyMasked = ref('')
const modelOptions = ref([])
const discovering = ref(false)

const isCli = computed(() => form.type === 'cli')
const editing = computed(() => models.value.find(item => item.id === editingId.value) || null)

async function load() {
  try {
    const [config, list] = await Promise.all([api('/agent/config'), api('/agent/models')])
    global.enabled = !!config.enabled
    global.maxTokens = config.maxTokens || 2048
    global.timeoutSeconds = config.timeoutSeconds || 120
    models.value = Array.isArray(list) ? list : []
  } catch (e) {
    CdcMessage.error(e.message)
  }
}

function resetForm() {
  editingId.value = null
  modelOptions.value = []
  Object.assign(form, { name: '', type: 'api', baseUrl: '', apiKey: '', model: '', command: 'codebuddy', contextWindow: '' })
  keyConfigured.value = false
  keyMasked.value = ''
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
    baseUrl: item.baseUrl || '',
    apiKey: '',
    model: item.model || '',
    command: item.command || 'codebuddy',
    contextWindow: item.contextWindow || ''
  })
  keyConfigured.value = !!item.hasKey
  keyMasked.value = ''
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
        type: form.type, baseUrl: form.baseUrl, apiKey: form.apiKey,
        command: form.command, modelId: editingId.value
      })
    })
    const list = (body.models || []).map(item => item.id)
    modelOptions.value = list
    if (!list.length) CdcMessage.warning('没有取到模型，可以手动填写')
    else if (!form.model && list.length === 1) form.model = list[0]
    else CdcMessage.success(`取到 ${list.length} 个模型`)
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
    const payload = { ...form }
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
    await api('/agent/config', { method: 'PUT', body: JSON.stringify(global) })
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

onMounted(load)
</script>

<template>
  <div class="agent-settings">
    <!-- 列表页：浏览模型、启用切换、进入二级页新增/编辑 -->
    <template v-if="view === 'list'">
      <div class="page-header">
        <div>
          <h1>智能体服务</h1>
          <p>可以保存多个模型，启用哪一个就用哪一个。支持 OpenAI 兼容接口（DeepSeek、通义、Kimi、vLLM、Ollama）和本机 CodeBuddy CLI。</p>
        </div>
      </div>

      <div class="agent-model-list">
        <div v-for="item in models" :key="item.id" class="agent-model-row" :class="{ active: item.enabled }">
          <div class="agent-model-main">
            <span class="agent-model-dot"/>
            <strong>{{ item.name }}</strong>
            <span class="agent-model-tag">{{ item.type === 'cli' ? 'CodeBuddy CLI' : 'API' }}</span>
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
            <cdc-input-number v-model="global.maxTokens" :min="128" :max="32768"/>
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
          <p>填写连接信息后保存。启用哪一个模型，对话就用哪一个。</p>
        </div>
      </div>

      <div class="agent-model-form">
        <div class="agent-settings-grid">
          <label class="agent-setting-field">
            <span>名称</span>
            <cdc-input v-model="form.name" placeholder="给这个模型起个名字"/>
          </label>
          <label class="agent-setting-field">
            <span>类型</span>
            <select v-model="form.type" class="agent-model-select">
              <option value="api">OpenAI 兼容接口</option>
              <option value="cli">CodeBuddy CLI</option>
            </select>
          </label>
          <label class="agent-setting-field">
            <span>上下文长度</span>
            <cdc-input v-model="form.contextWindow"
                       :placeholder="isCli ? 'auto 或 400k，留空自动' : 'token 数，如 128000'"/>
            <small class="agent-field-hint">{{ isCli
              ? '填 auto 跟随模型窗口，或填 token 数（100k~1M）。对应 CLI 的 --autocompact。'
              : '用于估算历史对话预算，超长时自动压缩早期消息。留空用系统默认。' }}</small>
          </label>

          <template v-if="!isCli">
            <label class="agent-setting-field">
              <span>服务地址</span>
              <cdc-input v-model="form.baseUrl" placeholder="https://api.example.com/v1"/>
            </label>
            <label class="agent-setting-field">
              <span>模型名</span>
              <div class="agent-model-pick">
                <cdc-input v-model="form.model" placeholder="deepseek-chat"/>
                <cdc-button size="sm" :loading="discovering" @click="discover">获取列表</cdc-button>
              </div>
              <select v-if="modelOptions.length" v-model="form.model" class="agent-model-select">
                <option value="">从列表选择（共 {{ modelOptions.length }} 个）</option>
                <option v-for="item in modelOptions" :key="item" :value="item">{{ item }}</option>
              </select>
            </label>
            <label class="agent-setting-field">
              <span>API 密钥</span>
              <cdc-input v-model="form.apiKey" type="password"
                         :placeholder="keyConfigured ? `已配置（${keyMasked || '****'}），留空保留原密钥` : '请输入 API 密钥'"/>
            </label>
          </template>
          <template v-else>
            <label class="agent-setting-field">
              <span>命令</span>
              <cdc-input v-model="form.command" placeholder="codebuddy"/>
            </label>
            <label class="agent-setting-field">
              <span>模型（可留空）</span>
              <div class="agent-model-pick">
                <cdc-input v-model="form.model" placeholder="留空使用 CLI 当前默认"/>
                <cdc-button size="sm" :loading="discovering" @click="discover">获取列表</cdc-button>
              </div>
              <select v-if="modelOptions.length" v-model="form.model" class="agent-model-select">
                <option value="">从列表选择（共 {{ modelOptions.length }} 个）</option>
                <option v-for="item in modelOptions" :key="item" :value="item">{{ item }}</option>
              </select>
              <small class="agent-field-hint">本机 CLI 需先在终端执行一次 codebuddy 完成登录，否则对话会提示未登录。</small>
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
