<script setup>
/** 智能体模型配置：与邮件设置一样，密钥只回掩码，留空表示保留原值。 */
import { onMounted, reactive, ref } from 'vue'
import { api } from '../../api'
import { CdcMessage } from '../ui/feedback'

const form = reactive({
  enabled: false, baseUrl: '', apiKey: '', model: '', maxTokens: 2048, timeoutSeconds: 120
})
const apiKeyConfigured = ref(false)
const apiKeyMasked = ref('')
const busy = ref(false)
const testing = ref(false)

async function load() {
  try {
    const body = await api('/agent/config')
    Object.assign(form, body)
    apiKeyConfigured.value = !!body.apiKeyConfigured
    apiKeyMasked.value = body.apiKeyMasked || ''
    form.apiKey = ''
  } catch (e) {
    CdcMessage.error(e.message)
  }
}

async function save() {
  busy.value = true
  try {
    const body = await api('/agent/config', {
      method: 'PUT',
      body: JSON.stringify(form)
    })
    apiKeyConfigured.value = !!body.apiKeyConfigured
    apiKeyMasked.value = body.apiKeyMasked || ''
    form.apiKey = ''
    CdcMessage.success('智能体配置已保存')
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
    <div class="page-header">
      <h1>智能体服务</h1>
      <p>对接任意 OpenAI 兼容接口，例如 DeepSeek、通义、Kimi、vLLM 或 Ollama。配置后所有用户都可以在「智能体」应用中对话。</p>
    </div>

    <div class="agent-settings-grid">
      <label class="agent-setting-field">
        <span>启用</span>
        <cdc-switch v-model="form.enabled"/>
      </label>
      <label class="agent-setting-field">
        <span>服务地址</span>
        <cdc-input v-model="form.baseUrl" placeholder="https://api.example.com/v1"/>
      </label>
      <label class="agent-setting-field">
        <span>模型名称</span>
        <cdc-input v-model="form.model" placeholder="deepseek-chat"/>
      </label>
      <label class="agent-setting-field">
        <span>API 密钥</span>
        <cdc-input v-model="form.apiKey" type="password"
                   :placeholder="apiKeyConfigured ? `已配置（${apiKeyMasked}），留空保留原密钥` : '请输入 API 密钥'"/>
      </label>
      <label class="agent-setting-field">
        <span>最大输出 token</span>
        <cdc-input-number v-model="form.maxTokens" :min="128" :max="32768"/>
      </label>
      <label class="agent-setting-field">
        <span>超时（秒）</span>
        <cdc-input-number v-model="form.timeoutSeconds" :min="30" :max="900"/>
      </label>
    </div>

    <div class="agent-settings-actions">
      <cdc-button :loading="testing" @click="test">测试连接</cdc-button>
      <cdc-button type="primary" :loading="busy" @click="save">保存配置</cdc-button>
    </div>
  </div>
</template>
