<script setup>
import { computed, nextTick, ref, watch } from 'vue'
import { Calendar, FunctionSquare, Hash, Search, Type } from 'lucide-vue-next'
import { CdcMessage } from '../ui/feedback'
import { COMPUTED_FIELD_TYPES, COMPUTED_FUNCTION_GROUPS, COMPUTED_FUNCTIONS } from './computedFunctions'
import { validateComputedExpression } from './computedValidation'

/**
 * 计算字段编辑器。
 *
 * <p>表达式里用 <code>{字段名}</code> 引用数据集字段：保存的是展示名，后端在拼 SQL 时
 * 再换成物理列名（Excel / 离线数据集的物理列是 C1..Cn，写死物理名换数据集就废了）。
 * 允许在里面直接写聚合函数，例如 {@code SUM({金额}) + SUM({税额})}。
 *
 * <p>同一套弹窗被数据流的「添加计算列」算子复用：那里能用的函数与类型取决于执行引擎，
 * 所以函数目录和类型选项都做成 props，默认值仍是卡片编辑器的那一套。
 */
const GROUPS = COMPUTED_FUNCTION_GROUPS

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  /** 数据集字段：[{ name, dataType, numeric }] */
  fields: { type: Array, default: () => [] },
  /** 已经存在的计算字段，用来查重名 */
  computed: { type: Array, default: () => [] },
  /** 编辑已有计算字段时传 { index, name, type, expr } */
  editing: { type: Object, default: null },
  /** 可选函数目录：[{ name, group, signature, hint }] */
  functions: { type: Array, default: () => COMPUTED_FUNCTIONS },
  /** 字段类型下拉：[{ value, label }] */
  typeOptions: { type: Array, default: () => COMPUTED_FIELD_TYPES }
})

const emit = defineEmits(['update:modelValue', 'submit', 'remove'])

const name = ref('')
const type = ref('')
const expr = ref('')
/** 公式语法错误留在弹窗里，别让用户带着坏公式去卡片上才发现 */
const formError = ref('')
/** 错误属于哪一版表达式：粘贴后立刻点确定时，watch 会在提交后才跑，不能把刚设的错误清掉 */
const errorExpr = ref('')
const group = ref('全部')
const functionKeyword = ref('')
const fieldKeyword = ref('')
const tab = ref('fields')
const fnSearchOpen = ref(false)
const fnSearchInput = ref(null)
const editor = ref(null)
const gutter = ref(null)

const title = computed(() => (props.editing ? '编辑计算字段' : '计算字段编辑器'))

const visibleFunctions = computed(() => props.functions.filter(item => {
  const matchGroup = group.value === '全部' || item.group === group.value
  const key = functionKeyword.value.trim().toLowerCase()
  return matchGroup && (!key || item.name.toLowerCase().includes(key))
}))

const visibleFields = computed(() => props.fields.filter(item => {
  const key = fieldKeyword.value.trim().toLowerCase()
  return !key || item.name.toLowerCase().includes(key)
}))

const lineCount = computed(() => (expr.value || '').split('\n').length)

// 边改边清错误：只有表达式真的变了才清，避免同一帧里「输入 + 点确定」把新错误冲掉
watch(expr, value => {
  if (formError.value && errorExpr.value !== value) formError.value = ''
})

watch(() => props.modelValue, open => {
  if (!open) return
  name.value = props.editing?.name || ''
  type.value = props.editing?.type || ''
  expr.value = props.editing?.expr || ''
  formError.value = ''
  errorExpr.value = ''
  group.value = '全部'
  functionKeyword.value = ''
  fieldKeyword.value = ''
  tab.value = 'fields'
  fnSearchOpen.value = false
  nextTick(() => editor.value?.focus())
}, { immediate: true })

/** 搜索框默认收起：点标题栏的放大镜才展开，展开后直接把焦点放进去。 */
function toggleFunctionSearch() {
  fnSearchOpen.value = !fnSearchOpen.value
  if (!fnSearchOpen.value) {
    functionKeyword.value = ''
    return
  }
  nextTick(() => fnSearchInput.value?.focus())
}

function fieldIcon(field) {
  if (field.numeric) return Hash
  if (/DATE|TIME/i.test(String(field.dataType || ''))) return Calendar
  return Type
}

/** 光标处插入：先记下选区，插完再还原到插入内容之后。 */
function insertText(text) {
  const el = editor.value
  if (!el) {
    expr.value += text
    return
  }
  const start = el.selectionStart ?? expr.value.length
  const end = el.selectionEnd ?? start
  expr.value = expr.value.slice(0, start) + text + expr.value.slice(end)
  nextTick(() => {
    el.focus()
    el.selectionStart = el.selectionEnd = start + text.length
  })
}

function useFunction(item) {
  insertText(`${item.name}(`)
}

function useField(field) {
  insertText(`{${field.name}}`)
}

function formatSql() {
  let text = expr.value.trim()
  if (!text) return
  const keywords = ['CASE', 'WHEN', 'THEN', 'ELSE', 'END', 'AND', 'OR', 'NOT', 'NULL',
    'SUM', 'COUNT', 'AVG', 'MIN', 'MAX', 'ABS', 'CEIL', 'FLOOR', 'ROUND', 'COALESCE', 'IFNULL',
    'CONCAT', 'REPLACE', 'SUBSTR', 'TRIM', 'UPPER', 'LOWER', 'DATE', 'YEAR', 'MONTH', 'DAY']
  for (const keyword of keywords) {
    text = text.replace(new RegExp(`\\b${keyword}\\b`, 'gi'), keyword)
  }
  text = text.replace(/\s+/g, ' ')
  text = text.replace(/\s*([+\-*/])\s*/g, ' $1 ')
  text = text.replace(/\s*,\s*/g, ', ')
  expr.value = text.trim()
}

function syncScroll() {
  if (gutter.value && editor.value) gutter.value.scrollTop = editor.value.scrollTop
}

/** 整个编辑框都是输入区：点到行号、下方空白都落到 textarea 末尾。 */
function focusEditor(event) {
  const el = editor.value
  if (!el || event?.target === el) return
  el.focus()
  const end = el.value.length
  el.selectionStart = el.selectionEnd = end
}

function close() {
  emit('update:modelValue', false)
}

function submit() {
  const fieldName = name.value.trim()
  if (!fieldName) {
    CdcMessage.warning('请填写字段名称')
    return
  }
  const clash = props.fields.some(item => item.name === fieldName)
    || props.computed.some((item, index) => item.name === fieldName && index !== props.editing?.index)
  if (clash) {
    CdcMessage.warning(`已经有同名字段：${fieldName}`)
    return
  }
  if (!type.value) {
    CdcMessage.warning('请选择字段类型')
    return
  }
  const expression = expr.value.trim()
  if (!expression) {
    CdcMessage.warning('请填写计算表达式')
    return
  }
  // 占位符必须能在数据集里找到，否则要等到预览才报错。
  // 数据流算子那边「上游还没预览」时字段清单是空的，这时不拦（结构校验与运行期还会再查）。
  const missing = props.fields.length === 0 ? [] : [...expression.matchAll(/\{([^{}]+)}/g)]
    .map(match => match[1].trim())
    .filter(reference => !props.fields.some(item => item.name === reference))
  if (missing.length) {
    CdcMessage.warning(`表达式里引用了不存在的字段：${[...new Set(missing)].join('、')}`)
    return
  }
  // 语法错误在弹窗里就拦住：过去要等字段拖进卡片、预览取数才报错
  const syntaxError = validateComputedExpression(expression, props.functions)
  if (syntaxError) {
    errorExpr.value = expression
    formError.value = syntaxError
    CdcMessage.warning(syntaxError)
    return
  }
  formError.value = ''
  errorExpr.value = ''
  emit('submit', {
    index: props.editing?.index ?? null,
    name: fieldName,
    type: type.value,
    expr: expression
  })
  close()
}

function remove() {
  emit('remove', props.editing?.index)
  close()
}
</script>

<template>
  <cdc-modal :model-value="modelValue" :title="title" width="min(960px,96vw)"
             @update:model-value="emit('update:modelValue', $event)">
    <template #subtitle>请使用对应数据库的SQL语法</template>

    <div class="cf-dialog">
      <div class="cf-form">
        <label class="cf-form-item">
          <span class="cf-label">字段名称<span class="req">*</span></span>
          <input v-model="name" class="cf-input" placeholder="请输入名称" maxlength="60"/>
        </label>
        <label class="cf-form-item">
          <span class="cf-label">字段类型<span class="req">*</span></span>
          <cdc-select v-model="type" placeholder="请选择">
            <cdc-option v-for="item in typeOptions" :key="item.value" :label="item.label" :value="item.value"/>
          </cdc-select>
        </label>
      </div>

      <div class="cf-panes">
        <section class="cf-pane">
          <header class="cf-pane-head">
            <span>函数</span>
            <button type="button" class="cf-pane-icon" :class="{ 'is-active': fnSearchOpen }"
                    title="搜索函数" aria-label="搜索函数" @click="toggleFunctionSearch">
              <Search :size="12"/>
            </button>
          </header>
          <div class="cf-pane-tools">
            <cdc-select v-model="group" size="small" class="cf-group">
              <cdc-option v-for="item in GROUPS" :key="item" :label="item" :value="item"/>
            </cdc-select>
          </div>
          <div v-if="fnSearchOpen" class="cf-pane-tools">
            <div class="cf-mini-search">
              <Search :size="11"/>
              <input ref="fnSearchInput" v-model="functionKeyword" placeholder="搜索函数" aria-label="搜索函数"/>
            </div>
          </div>
          <div class="cf-list">
            <button v-for="item in visibleFunctions" :key="item.name" type="button" class="cf-fn"
                    :title="`${item.signature} · ${item.hint}`" @click="useFunction(item)">
              {{ item.name }}
            </button>
            <div v-if="!visibleFunctions.length" class="cf-empty">没有匹配的函数</div>
          </div>
        </section>

        <section class="cf-pane">
          <header class="cf-pane-head cf-tabs">
            <button type="button" :class="{ active: tab === 'fields' }" @click="tab = 'fields'">字段</button>
            <button type="button" :class="{ active: tab === 'params' }" @click="tab = 'params'">参数</button>
          </header>

          <template v-if="tab === 'fields'">
            <div class="cf-pane-tools">
              <div class="cf-mini-search cf-wide-search">
                <Search :size="11"/>
                <input v-model="fieldKeyword" placeholder="搜索" aria-label="搜索字段"/>
              </div>
            </div>
            <div class="cf-list">
              <button v-for="field in visibleFields" :key="field.name" type="button" class="cf-field"
                      :title="field.dataType || ''" @click="useField(field)">
                <span class="cf-field-icon" :class="{ 'is-num': field.numeric }">
                  <component :is="fieldIcon(field)" :size="11"/>
                </span>
                <span>{{ field.name }}</span>
              </button>
              <div v-if="!visibleFields.length" class="cf-empty">没有匹配的字段</div>
            </div>
          </template>

          <template v-else>
            <!-- 参数留给以后系统级的全局参数（如 ${日期}、${用户}），现在没有内容 -->
            <div class="cf-list">
              <div class="cf-empty">暂无全局参数</div>
            </div>
          </template>
        </section>

        <section class="cf-pane cf-editor-pane">
          <header class="cf-pane-head">
            <span>参数</span>
            <button type="button" class="cf-format" @click="formatSql">
              <FunctionSquare :size="11"/>格式化
            </button>
          </header>
          <div class="cf-editor" @click="focusEditor">
            <pre ref="gutter" class="cf-gutter"><span v-for="n in lineCount" :key="n">{{ n }}</span></pre>
            <textarea ref="editor" v-model="expr" class="cf-code" spellcheck="false"
                      placeholder="字段用 {字段名} 引用，请使用英文标点符号" @scroll="syncScroll"/>
          </div>
          <div v-if="formError" class="cf-error" role="alert">{{ formError }}</div>
        </section>
      </div>
    </div>

    <template #footer>
      <button v-if="editing" type="button" class="btn btn-ghost danger-text cf-remove" @click="remove">删除</button>
      <cdc-button @click="close">取消</cdc-button>
      <cdc-button type="primary" @click="submit">确定</cdc-button>
    </template>
  </cdc-modal>
</template>
