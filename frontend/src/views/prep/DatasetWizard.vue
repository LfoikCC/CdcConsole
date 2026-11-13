<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { AlertTriangle, ArrowLeft, ArrowRight, Database, FileSpreadsheet, RefreshCw } from 'lucide-vue-next'
import { api, upload } from '../../api'
import { CdcMessage } from '../../components/ui/feedback'
import DatabaseBrand from '../../components/DatabaseBrand.vue'
import ExcelUploader from '../../components/prep/ExcelUploader.vue'
import SqlEditorDialog from '../../components/dev/SqlEditorDialog.vue'

const router = useRouter()
const route = useRoute()
const step = ref(1)
const source = ref('DB')      // DB | EXCEL
/**
 * 数据库来源只有一个入口：SQL 编辑器。
 *
 * <p>在编辑器里点表目录会写入 `SELECT * FROM 表名`，所以「选表」不再是单独的取数方式。
 * 只查一张表的写法仍然按 TABLE 落库——物理表才能读到字段注释，「字段名称显示为字段注释」才有意义。
 */
const TABLE_SQL = /^\s*select\s+\*\s+from\s+([^\s;]+)\s*;?\s*$/i
const saving = ref(false)
const accounts = ref([])
const sqlDialogOpen = ref(false)
/** 从某个文件夹点「新建数据集」进来时，创建完还回到那个目录。 */
const folderId = computed(() => {
  const raw = route.query.folder
  const id = Number(raw)
  return raw != null && raw !== '' && !Number.isNaN(id) ? id : null
})
const folderName = ref('')

const form = reactive({
  accountId: null, databaseName: '', sqlText: '', name: '', description: ''
})
const excel = reactive({
  file: null, fileName: '', token: '', progress: 0, parsing: false, inspecting: false,
  sheets: [], sheetIndex: 0, headerRow: 1, columns: [], sample: [], rowCount: 0,
  rangeMode: 'auto', startColumn: 0, endColumn: null, maxColumns: 0, dedupeKey: ''
})
/** 数据库来源的字段预览：只读类型、可改展示名。 */
const db = reactive({ columns: [], sample: [], inspecting: false, error: '', commentNames: false })

const TYPES = [
  { value: 'BIGINT', label: 'BIGINT' },
  { value: 'DECIMAL(38,10)', label: 'DECIMAL(38,10)' },
  { value: 'DOUBLE', label: 'DOUBLE' },
  { value: 'VARCHAR', label: 'VARCHAR' },
  { value: 'TIMESTAMP', label: 'TIMESTAMP' },
  { value: 'BOOLEAN', label: 'BOOLEAN' }
]
const SOURCES = [
  { value: 'DB', title: '数据库', desc: '在 SQL 编辑器里选表或写查询，边写边预览字段', icon: Database },
  { value: 'EXCEL', title: '本地文件', desc: '上传 Excel 后物化到平台，可设置表头、列范围与字段类型', icon: FileSpreadsheet }
]

/** SQL 编辑器里如果只是 `SELECT * FROM 一张表`，就按 TABLE 落库（能读到字段注释）。 */
const pickedTable = computed(() => {
  const matched = TABLE_SQL.exec(form.sqlText || '')
  if (!matched) return null
  const name = matched[1].replace(/[`"[\]]/g, '')
  // 带库名前缀的交给 SQL 分支：TABLE 分支只认账户里的裸表名
  return name.includes('.') ? null : name
})
const dbType = computed(() => (pickedTable.value ? 'TABLE' : 'SQL'))
// 落库类型：数据库来源按上面的判据，本地文件固定 EXCEL
const type = computed(() => (source.value === 'EXCEL' ? 'EXCEL' : dbType.value))
const accountDbType = computed(() => {
  const account = accounts.value.find(item => item.id === form.accountId)
  return String(account?.accountType || account?.dbType || 'MYSQL').toUpperCase()
})
const sqlLines = computed(() => (form.sqlText || ' ').split('\n'))

/** 列号用 A、B、C 表示，和表格软件里的叫法一致。 */
const columnLabel = index => {
  let value = index + 1
  let label = ''
  while (value > 0) {
    const rest = (value - 1) % 26
    label = String.fromCharCode(65 + rest) + label
    value = Math.floor((value - 1) / 26)
  }
  return label
}
const columnChoices = computed(() => {
  const count = Math.max(excel.maxColumns, excel.columns.length, 1)
  return Array.from({ length: count }, (_, index) => ({ value: index, label: columnLabel(index) }))
})

/**
 * 字段表格的宽度。
 *
 * <p>133 列挤在 100% 宽度里会被压成一条条细缝，表头和样例数据全糊在一起；
 * 所以表格按「列数 × 固定列宽」撑开，横向滚动交给外层的 field-grid-wrap。
 */
const FIELD_WIDTH = 150
const gridWidth = computed(() => `${42 + Math.max(excel.columns.length, 1) * FIELD_WIDTH}px`)
const dbGridWidth = computed(() => `${42 + Math.max(db.columns.length, 1) * FIELD_WIDTH}px`)
/** 「字段名称显示为字段注释」的说明：SQL 模式没有注释来源，文案不一样 */
const commentHint = computed(() => (dbType.value === 'SQL'
  ? '当前查询读不到字段注释（只有直接查一张表时才有注释）'
  : '勾选后字段名称自动同步成数据库中已设置的字段注释；没有注释或注释重复的字段保持原名，取消勾选会还原'))

async function loadAccounts() {
  try {
    const body = await api('/accounts?size=500')
    accounts.value = (body.items || []).filter(item => (item.capabilities || []).includes('QUERY') && item.enabled)
  } catch (e) {
    CdcMessage.error(e.message)
  }
}

async function accountChanged() {
  const account = accounts.value.find(item => item.id === form.accountId)
  // 数据库跟着账户走，这里只是把账户上的库名记下来，向导里不再单独选库
  form.databaseName = account?.databaseName || ''
  dropDbPreview()
  if (!form.accountId) return
  scheduleDbInspect(0)
}

/**
 * SQL 编辑器左侧的表目录。
 *
 * <p>只回裸表名：账户本身已经绑定了库，写 `SELECT * FROM 表名` 就能跑，
 * 也才能被识别成「只查一张表」而按 TABLE 落库（物理表才有字段注释）。
 */
async function loadAccountTables() {
  if (!form.accountId) return []
  const body = await api(`/accounts/${form.accountId}/tables`)
  return (body || []).map(item => ({ table: item.table || item.name })).filter(item => item.table)
}

// ------------------------------------------------- 数据库来源的字段预览

/** 配置没填齐就先不查：空账户/空 SQL 发过去只会换来一条报错。 */
function dbReady() {
  return source.value === 'DB' && !!form.accountId && !!form.sqlText.trim()
}

function dropDbPreview() {
  db.columns = []
  db.sample = []
  db.inspecting = false
  db.error = ''
  dbNameBackup = null
}

/**
 * 用数据库注释当字段名称。
 *
 * <p>注释为空、或两个字段注释一样（都写「备用字段」）时退回原始字段名，
 * 否则建集时会被判重名；再撞名就补 _2、_3，保证提交的名字唯一。
 */
function applyCommentNames() {
  const comments = db.columns.map(column => (column.comment || '').trim())
  const counts = new Map()
  comments.forEach(comment => { if (comment) counts.set(comment, (counts.get(comment) || 0) + 1) })
  const used = new Set()
  db.columns.forEach((column, index) => {
    const comment = comments[index]
    const base = comment && counts.get(comment) === 1 ? comment : column.originalName
    let name = base
    let suffix = 2
    while (used.has(name)) name = `${base}_${suffix++}`
    used.add(name)
    column.name = name
  })
}

/** 勾选/取消勾选：取消时还原成勾选前的名字，别把用户手改的那份弄丢。 */
function syncCommentNames() {
  if (db.commentNames) {
    dbNameBackup = new Map(db.columns.map(column => [column.originalName, column.name]))
    applyCommentNames()
  } else {
    db.columns.forEach(column => {
      column.name = dbNameBackup?.get(column.originalName) || column.originalName
    })
    dbNameBackup = null
  }
}

let dbTimer = null
let dbSeq = 0
/** 勾选「字段名称显示为字段注释」之前的名字，取消勾选时还原 */
let dbNameBackup = null

/** SQL 是边写边预览的，用防抖攒一下，别每敲一个字就往数据库发一次查询。 */
function scheduleDbInspect(delay = 500) {
  clearTimeout(dbTimer)
  dbTimer = setTimeout(loadDbInspect, delay)
}

/**
 * 读字段 + 前几行样例。
 *
 * <p>已经改过的展示名按「原始字段名」带过来：微调 SQL 时不会把刚起好的名字冲掉。
 */
async function loadDbInspect() {
  if (!dbReady()) {
    dropDbPreview()
    return
  }
  const seq = ++dbSeq
  db.inspecting = true
  try {
    const body = await api('/datasets/db/inspect', {
      method: 'POST',
      body: JSON.stringify({
        accountId: form.accountId,
        databaseName: form.databaseName,
        // 只查一张表时按 TABLE 查：这样后端能把物理表的字段注释带回来
        type: dbType.value,
        tableName: dbType.value === 'TABLE' ? pickedTable.value : null,
        sqlText: dbType.value === 'SQL' ? form.sqlText : null
      })
    })
    if (seq !== dbSeq) return
    const typed = new Map(db.columns.map(column => [column.originalName, column.name]))
    db.columns = (body.columns || []).map(column => ({
      ...column,
      name: typed.get(column.originalName) || column.name
    }))
    db.sample = body.sampleRows || []
    db.error = ''
    if (db.commentNames) applyCommentNames()
  } catch (e) {
    if (seq !== dbSeq) return
    db.columns = []
    db.sample = []
    // 边写 SQL 边预览时错误会连着来，不弹 toast，改成表格位置的一行提示
    db.error = e.message
  } finally {
    if (seq === dbSeq) db.inspecting = false
  }
}

/** SQL 编辑器点「确定」后立刻查一次字段：手写时走防抖，确认时不必再等。 */
function applySql(value) {
  form.sqlText = value
  // 等 sqlText 的 watch 先把 600ms 的防抖排上，再把它换成立即执行
  nextTick(() => scheduleDbInspect(0))
}

watch(() => form.sqlText, () => scheduleDbInspect(600))
// 从「只查一张表」改成复杂 SQL 后就没有注释来源了：取消勾选并还原名字，避免把用户改好的名字冲掉
watch(dbType, value => {
  if (value === 'SQL' && db.commentNames) {
    db.commentNames = false
    syncCommentNames()
  }
})
// 从上一步退回来时，配置没变就直接用已有预览，不再查一次
watch(step, value => { if (value === 2 && source.value === 'DB' && !db.columns.length) scheduleDbInspect(0) })
onBeforeUnmount(() => clearTimeout(dbTimer))

// ------------------------------------------------- 本地文件的类型预览

/**
 * 按所选类型解释样例值，转不过去就显示 null。
 *
 * <p>规则跟后端导入时一致：BIGINT 走 Long、DECIMAL/DOUBLE 走 BigDecimal、
 * TIMESTAMP 认日期/日期时间，其余按文本。以前样例直接显示原字符串，
 * 改了类型预览一动不动，看着像类型没生效。
 */
function previewValue(raw, type) {
  const text = raw == null ? '' : String(raw).trim()
  if (!text) return null
  if (type === 'BIGINT') return /^[+-]?\d+$/.test(text) ? text : null
  if (type === 'DECIMAL(38,10)' || type === 'DOUBLE') {
    return /^[+-]?(\d+(\.\d*)?|\.\d+)([eE][+-]?\d+)?$/.test(text) ? text : null
  }
  // 日期单元格显示成 2024/1/2 这类格式也要认，所以月日不强制两位
  if (type === 'TIMESTAMP') {
    const normalized = text.replace(/\//g, '-').replace('T', ' ')
    return /^\d{4}-\d{1,2}-\d{1,2}( \d{1,2}:\d{1,2}(:\d{1,2}(\.\d{1,9})?)?)?$/.test(normalized)
      ? text
      : null
  }
  return text
}

const excelSample = computed(() => excel.sample.map(row => row.map(
  (cell, index) => previewValue(cell, excel.columns[index]?.type)
)))

/** 非空但转不过去的值：这些格子导入时会报错，得先提示出来。 */
const excelInvalid = computed(() => {
  let count = 0
  excel.sample.forEach((row, rowIndex) => {
    row.forEach((cell, index) => {
      if (String(cell ?? '').trim() !== '' && excelSample.value[rowIndex]?.[index] == null) count++
    })
  })
  return count
})

async function onFile(file) {
  excel.file = file
  excel.fileName = file.name
  excel.parsing = true
  excel.progress = 0
  try {
    const data = new FormData()
    data.append('file', file)
    const result = await upload('/datasets/excel/parse', data, value => { excel.progress = value })
    excel.token = result.token
    excel.sheets = result.sheets || []
    excel.sheetIndex = 0
    await selectSheet(0)
    CdcMessage.success(`解析完成，共 ${excel.sheets.length} 个 sheet`)
  } catch (e) {
    CdcMessage.error(e.message)
    excel.token = ''
    excel.sheets = []
    excel.columns = []
    excel.sample = []
  } finally {
    excel.parsing = false
  }
}

async function selectSheet(index) {
  excel.sheetIndex = index
  const sheet = excel.sheets[index]
  excel.headerRow = sheet?.headerRow || 1
  excel.maxColumns = sheet?.columns?.length || 0
  excel.rangeMode = 'auto'
  excel.startColumn = 0
  excel.endColumn = Math.max(0, excel.maxColumns - 1)
  excel.dedupeKey = ''
  await loadInspect()
}

let inspectSeq = 0
/**
 * 表头行、列范围改了都要重新推导字段。
 *
 * <p>先用序号占位，慢的那次回来时直接丢掉，避免连续改表头时列表跳回旧结果。
 */
async function loadInspect() {
  if (!excel.token || !excel.sheets.length) return
  const seq = ++inspectSeq
  excel.inspecting = true
  try {
    const body = await api('/datasets/excel/inspect', {
      method: 'POST',
      body: JSON.stringify({
        token: excel.token, sheetIndex: excel.sheetIndex, headerRow: excel.headerRow,
        startColumn: excel.rangeMode === 'custom' ? excel.startColumn : null,
        endColumn: excel.rangeMode === 'custom' ? excel.endColumn : null
      })
    })
    if (seq !== inspectSeq) return
    excel.headerRow = body.headerRow
    excel.startColumn = body.startColumn
    excel.endColumn = body.endColumn
    excel.rowCount = body.rowCount
    excel.columns = (body.columns || []).map(column => ({ ...column }))
    excel.sample = body.sampleRows || []
    if (!excel.columns.some(column => column.name === excel.dedupeKey)) excel.dedupeKey = ''
  } catch (e) {
    if (seq === inspectSeq) CdcMessage.error(e.message)
  } finally {
    if (seq === inspectSeq) excel.inspecting = false
  }
}

function setRangeMode(mode) {
  excel.rangeMode = mode
  if (mode === 'auto') {
    excel.startColumn = 0
    excel.endColumn = Math.max(0, excel.columns.length - 1)
  }
  loadInspect()
}

function onRangeChange() {
  if (excel.endColumn < excel.startColumn) excel.endColumn = excel.startColumn
  loadInspect()
}

function canNext() {
  if (step.value === 1) return true
  if (source.value === 'DB') return !!(form.accountId && form.sqlText.trim())
  return !!(excel.token && excel.columns.length && excel.columns.every(column => column.name.trim()))
}

function next() {
  if (!canNext()) {
    CdcMessage.warning(source.value === 'DB' ? '请选择账户并写好 SQL 查询' : '请先上传文件并填写字段名称')
    return
  }
  // 两类来源的字段都可以改展示名，重名/空名都要拦下来：卡片和筛选器是按名字引用列的
  const columns = type.value === 'EXCEL' ? excel.columns : db.columns
  if (columns.length) {
    const names = columns.map(column => (column.name || '').trim())
    if (names.some(name => !name)) {
      CdcMessage.warning('字段名称不能为空')
      return
    }
    if (new Set(names).size !== names.length) {
      CdcMessage.warning('字段名称不能重复')
      return
    }
  }
  if (step.value < 3) step.value++
}

async function save() {
  if (!form.name.trim()) {
    CdcMessage.warning('请填写数据集名称')
    return
  }
  saving.value = true
  try {
    if (type.value === 'EXCEL') {
      await api('/datasets/excel', {
        method: 'POST',
        body: JSON.stringify({
          name: form.name, description: form.description, token: excel.token, fileName: excel.fileName,
          sheetIndex: excel.sheetIndex, headerRow: excel.headerRow,
          startColumn: excel.rangeMode === 'custom' ? excel.startColumn : null,
          endColumn: excel.rangeMode === 'custom' ? excel.endColumn : null,
          dedupeKey: excel.dedupeKey || null,
          folderId: folderId.value,
          columns: excel.columns.map(column => ({
            name: column.name.trim(), type: column.type, originalName: column.originalName || column.name.trim()
          }))
        })
      })
    } else {
      await api('/datasets', {
        method: 'POST',
        body: JSON.stringify({
          name: form.name, description: form.description, type: type.value,
          accountId: form.accountId, databaseName: form.databaseName,
          tableName: type.value === 'TABLE' ? pickedTable.value : null,
          sqlText: type.value === 'SQL' ? form.sqlText : null,
          folderId: folderId.value,
          // 展示名按原始字段名带过去；没预览过就留空，后端按数据源字段名建
          columns: db.columns.map(column => ({
            originalName: column.originalName, name: (column.name || '').trim()
          }))
        })
      })
    }
    CdcMessage.success('数据集已创建')
    router.push(folderId.value ? `/prep/datasets?folder=${folderId.value}` : '/prep/datasets')
  } catch (e) {
    CdcMessage.error(e.message)
  } finally {
    saving.value = false
  }
}

async function loadFolderName() {
  if (!folderId.value) return
  try {
    const list = await api('/datasets/folders')
    folderName.value = (Array.isArray(list) ? list : []).find(item => item.id === folderId.value)?.name || ''
  } catch {
    folderName.value = ''
  }
}

onMounted(async () => {
  await loadAccounts()
  await loadFolderName()
})
</script>

<template>
  <div class="wizard-shell dataset-wizard" :class="{ 'is-wide': step === 2 && source === 'EXCEL' && excel.sheets.length }">
    <div class="wizard-heading">
      <button class="btn btn-ghost btn-sm" @click="router.push('/prep/datasets')"><ArrowLeft :size="14"/>返回数据集</button>
      <h1>新建数据集</h1>
    </div>

    <cdc-steps :active="step - 1" align-center>
      <cdc-step title="选择来源"/>
      <cdc-step title="配置数据"/>
      <cdc-step title="命名保存"/>
    </cdc-steps>

    <div class="wizard-body">
      <section v-if="step === 1" class="wizard-section">
        <h3>数据集从哪里来</h3>
        <div class="source-cards">
          <button v-for="item in SOURCES" :key="item.value" class="source-card"
                  :class="{ active: source === item.value }" @click="source = item.value">
            <component :is="item.icon" :size="22"/>
            <strong>{{ item.title }}</strong>
            <span>{{ item.desc }}</span>
          </button>
        </div>
      </section>

      <section v-else-if="step === 2" class="wizard-section">
        <h3>配置数据</h3>
        <template v-if="source === 'DB'">
          <cdc-form-item label="数据账户" required help="表目录与查询都在账户上配置的数据库里执行">
            <cdc-select v-model="form.accountId" filterable placeholder="选择可查询的账户" style="width:100%" @change="accountChanged">
              <cdc-option v-for="item in accounts" :key="item.id" :label="item.name" :value="item.id" :brand="item.accountType"><DatabaseBrand :type="item.accountType" :label="item.name"/></cdc-option>
            </cdc-select>
          </cdc-form-item>
          <cdc-form-item label="SQL 查询" required
                         help="点开编辑器：左侧可以选函数和表，点表会自动写入查询；只支持单条 SELECT / WITH">
            <div class="sql-pick" :class="{ 'is-empty': !form.sqlText.trim() }" @click="sqlDialogOpen = true">
              <div class="sql-pick-gutter">
                <span v-for="(line, index) in sqlLines" :key="index">{{ index + 1 }}</span>
              </div>
              <pre>{{ form.sqlText || '点击编写 SQL 查询' }}</pre>
              <button type="button" class="sql-pick-edit" @click.stop="sqlDialogOpen = true">编辑</button>
            </div>
          </cdc-form-item>

          <!-- 字段预览：可以改展示名，类型只读（来自数据库） -->
          <div class="db-config">
            <div class="config-line">
              <span class="config-label">字段预览<cdc-help
                text="字段名称只在平台内展示，不改数据库列名；字段类型以数据源为准，不能修改。"/></span>
              <button type="button" class="btn btn-ghost btn-sm" :disabled="db.inspecting"
                      @click="scheduleDbInspect(0)">
                <RefreshCw :size="13" :class="{ spin: db.inspecting }"/>刷新
              </button>
              <span v-if="db.columns.length" class="config-summary">共 {{ db.columns.length }} 个字段</span>
            </div>
            <div v-if="db.columns.length" class="db-option">
              <cdc-checkbox v-model="db.commentNames" :disabled="dbType === 'SQL'" @change="syncCommentNames">
                字段名称显示为字段注释
              </cdc-checkbox>
              <cdc-help :text="commentHint"/>
            </div>
            <div v-if="db.inspecting && !db.columns.length" class="loading-line">正在读取字段…</div>
            <p v-else-if="db.error" class="config-warn"><AlertTriangle :size="13"/>{{ db.error }}</p>
            <div v-else-if="db.columns.length" class="field-grid-wrap">
              <table class="field-grid" :style="{ width: dbGridWidth }">
                <thead>
                  <tr class="name-row">
                    <th class="idx-cell"/>
                    <th v-for="(column, index) in db.columns" :key="'dn' + index">
                      <input v-model="column.name" class="field-name"
                             :title="column.comment ? `原始字段：${column.originalName} · 注释：${column.comment}` : `原始字段：${column.originalName}`"
                             :aria-label="`字段名称 ${column.originalName}`">
                    </th>
                  </tr>
                  <tr class="type-row">
                    <th class="idx-cell"/>
                    <th v-for="(column, index) in db.columns" :key="'dt' + index">
                      <span class="field-type-text" :title="column.dataType">{{ column.dataType }}</span>
                    </th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="(row, index) in db.sample" :key="'dr' + index">
                    <td class="idx-cell">{{ index + 1 }}</td>
                    <td v-for="(cell, cellIndex) in row" :key="cellIndex"
                        class="mono preview-cell" :class="{ 'is-null': cell == null }" :title="cell == null ? '' : String(cell)">{{ cell == null ? 'NULL' : cell }}</td>
                  </tr>
                </tbody>
              </table>
              <div v-if="!db.sample.length" class="empty-state"><p>该表暂时没有数据</p></div>
            </div>
          </div>
        </template>

        <template v-else>
          <ExcelUploader :file-name="excel.fileName" @file="onFile"/>
          <div v-if="excel.parsing" class="loading-line">正在解析文件… {{ excel.progress }}%</div>
          <template v-if="excel.sheets.length">
            <div class="file-config">
              <div class="config-line">
                <span class="config-label">设置表头</span>
                <div class="header-row-pick">
                  <span>第</span>
                  <cdc-input-number v-model="excel.headerRow" :min="1" class="tiny-number" @change="loadInspect"/>
                  <span>行</span>
                </div>
                <cdc-select :model-value="excel.sheetIndex" class="sheet-pick" aria-label="Sheet"
                            @update:model-value="value => selectSheet(value)">
                  <cdc-option v-for="sheet in excel.sheets" :key="sheet.index"
                              :label="`${sheet.name}（${sheet.rowCount} 行）`" :value="sheet.index"/>
                </cdc-select>
                <div class="config-summary">
                  共 {{ excel.rowCount }} 行数据 · {{ excel.columns.length }} 列
                </div>
              </div>

              <div class="config-line">
                <span class="config-label">选取列数据</span>
                <cdc-radio-group :model-value="excel.rangeMode" @update:model-value="setRangeMode">
                  <cdc-radio-button value="auto">默认（第 A 列 ~ 表头最后非空列）</cdc-radio-button>
                  <cdc-radio-button value="custom">自定义</cdc-radio-button>
                </cdc-radio-group>
                <div v-if="excel.rangeMode === 'custom'" class="range-pick">
                  <span>第</span>
                  <cdc-select v-model="excel.startColumn" class="range-select" aria-label="起始列" @change="onRangeChange">
                    <cdc-option v-for="item in columnChoices" :key="item.value" :label="item.label" :value="item.value"/>
                  </cdc-select>
                  <span>列 至 第</span>
                  <cdc-select v-model="excel.endColumn" class="range-select" aria-label="结束列" @change="onRangeChange">
                    <cdc-option v-for="item in columnChoices" :key="item.value" :label="item.label" :value="item.value"/>
                  </cdc-select>
                  <span>列</span>
                </div>
              </div>

              <div v-if="excel.inspecting" class="loading-line">正在读取字段…</div>
              <div v-else class="field-grid-wrap">
                <table class="field-grid" :style="{ width: gridWidth }">
                  <thead>
                    <tr class="name-row">
                      <th class="idx-cell"/>
                      <th v-for="(column, index) in excel.columns" :key="'n' + index">
                        <input v-model="column.name" class="field-name" :title="`原始字段：${column.originalName}`"
                               :aria-label="`第 ${columnLabel(index)} 列字段名称`">
                      </th>
                    </tr>
                    <tr class="type-row">
                      <th class="idx-cell"/>
                      <th v-for="(column, index) in excel.columns" :key="'t' + index">
                        <cdc-select v-model="column.type" class="field-type" :aria-label="`第 ${columnLabel(index)} 列字段类型`">
                          <cdc-option v-for="item in TYPES" :key="item.value" :label="item.label" :value="item.value"/>
                        </cdc-select>
                      </th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="(row, index) in excelSample" :key="'r' + index">
                      <td class="idx-cell">{{ index + 1 }}</td>
                      <td v-for="(cell, cellIndex) in row" :key="cellIndex"
                          class="mono preview-cell" :class="{ 'is-null': cell == null }" :title="cell == null ? '' : String(cell)">{{ cell == null ? 'NULL' : cell }}</td>
                    </tr>
                  </tbody>
                </table>
              </div>

              <div v-if="excelInvalid" class="config-warn">
                <AlertTriangle :size="13"/>
                有 {{ excelInvalid }} 个样例值无法转换为所选类型，创建数据集时会报错
              </div>

              <div class="config-line dedupe-line">
                <span class="config-label">去重主键<cdc-help text="追加数据时按该字段跳过已存在的行"/></span>
                <cdc-select v-model="excel.dedupeKey" class="dedupe-pick" placeholder="请选择" aria-label="去重主键">
                  <cdc-option value="" label="不设置"/>
                  <cdc-option v-for="column in excel.columns" :key="column.name" :label="column.name" :value="column.name"/>
                </cdc-select>
              </div>
            </div>
          </template>
        </template>
      </section>

      <section v-else class="wizard-section">
        <h3>命名保存</h3>
        <cdc-form-item label="数据集名称" required><cdc-input v-model="form.name" maxlength="160"/></cdc-form-item>
        <cdc-form-item label="描述"><cdc-input v-model="form.description" type="textarea" :rows="3" maxlength="1000"/></cdc-form-item>
        <dl class="detail-grid">
          <div><dt>来源类型</dt><dd>{{ SOURCES.find(item => item.value === type)?.title }}</dd></div>
          <div v-if="type === 'TABLE'"><dt>数据表</dt><dd class="mono">{{ form.databaseName }}.{{ pickedTable }}</dd></div>
          <div v-if="type === 'SQL'"><dt>查询</dt><dd class="mono">{{ form.sqlText.slice(0, 80) }}</dd></div>
          <div v-if="type === 'EXCEL'"><dt>文件</dt><dd>{{ excel.fileName }} · {{ excel.columns.length }} 个字段</dd></div>
          <div v-if="folderId"><dt>存放位置</dt><dd>{{ folderName || '当前文件夹' }}</dd></div>
        </dl>
      </section>
    </div>

    <div class="wizard-footer">
      <span/>
      <cdc-button v-if="step > 1" @click="step--">上一步</cdc-button>
      <cdc-button v-if="step < 3" type="primary" @click="next">下一步<ArrowRight :size="14"/></cdc-button>
      <cdc-button v-else type="primary" :loading="saving" @click="save">创建数据集</cdc-button>
    </div>

    <!-- 与数据流节点共用同一个 SQL 编辑器：左侧函数、中间表目录、右边写查询 -->
    <SqlEditorDialog v-model="sqlDialogOpen" :sql="form.sqlText" :db-type="accountDbType"
                     :tables-loader="form.accountId ? loadAccountTables : null"
                     @confirm="applySql"/>
  </div>
</template>

<style scoped>
.wizard-shell.is-wide { max-width: 1080px; }
/* 内容不满一屏时页脚也压在最底下，滚动时靠 sticky 吸住，不会跟着内容上下漂 */
.dataset-wizard { display: flex; flex-direction: column; min-height: 100%; }
.dataset-wizard .wizard-body { flex: 1; }
.dataset-wizard .wizard-footer { margin-top: auto; }
.source-cards { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 12px; }
.source-card {
  display: flex; flex-direction: column; align-items: flex-start; gap: 6px;
  padding: 16px; border: 1px solid var(--border); border-radius: 10px;
  background: var(--card); text-align: left; color: var(--fg); cursor: pointer;
}
.source-card span { color: var(--muted-fg); font-size: 11.5px; line-height: 1.5; }
.source-card.active { border-color: var(--primary); background: var(--brand-subtle); }
/* SQL 预览框：点一下打开编辑器，样式与数据流节点里的 SQL 预览一致 */
.sql-pick {
  position: relative; display: flex; min-height: 132px; max-height: 260px; overflow: auto;
  border: 1px solid var(--border); border-radius: 8px; background: var(--card); cursor: text;
}
.sql-pick:hover { border-color: var(--primary); }
.sql-pick-gutter {
  display: flex; flex-direction: column; flex: 0 0 34px; padding: 10px 6px;
  text-align: right; color: var(--muted-fg); background: var(--muted);
  font: 12px/1.7 var(--mono); user-select: none;
}
.sql-pick pre {
  flex: 1; min-width: 0; margin: 0; padding: 10px 52px 10px 12px;
  font: 12px/1.7 var(--mono); white-space: pre-wrap; word-break: break-word; color: var(--fg);
}
.sql-pick.is-empty pre { color: var(--muted-fg); }
.sql-pick-edit {
  position: absolute; top: 8px; right: 8px; padding: 3px 8px; border: 1px solid var(--border);
  border-radius: 5px; background: var(--card); color: var(--muted-fg); font-size: 11px; cursor: pointer;
}
.sql-pick-edit:hover { color: var(--fg); background: var(--muted); }
.file-config { margin-top: 14px; display: flex; flex-direction: column; gap: 10px; }
.config-line { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; min-height: 30px; }
.config-label {
  flex: 0 0 auto; width: 72px; display: inline-flex; align-items: center;
  font-size: 12px; color: var(--muted-fg);
}
.config-summary { margin-left: auto; font-size: 11.5px; color: var(--muted-fg); }
.header-row-pick, .range-pick { display: flex; align-items: center; gap: 6px; font-size: 12px; }
.tiny-number { width: 64px; }
.sheet-pick { width: 200px; }
.range-select { width: 72px; }
.dedupe-pick { width: 220px; }
.db-config { margin-top: 14px; display: flex; flex-direction: column; gap: 10px; }
.config-warn {
  display: flex; align-items: center; gap: 6px; margin: 0;
  font-size: 11.5px; line-height: 1.5; color: var(--warning-text);
}
.db-option { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
/* 数据库字段类型只读：长得像下拉框里的值，但没有边框和箭头 */
.field-type-text {
  display: block; height: 32px; padding: 0 6px; font: 12px/31px var(--mono);
  color: var(--muted-fg); white-space: nowrap; overflow: hidden; text-overflow: ellipsis;
}
.field-grid-wrap {
  border: 1px solid var(--border); border-radius: 8px; overflow: auto;
  max-height: 380px; background: var(--card);
  /* 列少时让边框贴着表格，否则右边会空出一截看着像多了一列；列多时仍然横向滚动 */
  width: fit-content; max-width: 100%;
}
.field-grid { border-collapse: separate; border-spacing: 0; table-layout: fixed; }
.field-grid th, .field-grid td {
  padding: 0; border-right: 1px solid var(--border-subtle); border-bottom: 1px solid var(--border-subtle);
  background: var(--card);
}
/* 表头两行一起吸顶：只给 th 加 sticky 时，两行表头在 Chrome 里会整块跟着滚走 */
.field-grid thead { position: sticky; top: 0; z-index: 3; background: var(--card); }
.field-grid thead th { background: var(--card); }
.field-grid th.idx-cell, .field-grid td.idx-cell {
  position: sticky; left: 0; z-index: 1; width: 42px; min-width: 42px; max-width: 42px;
  padding: 0 8px; text-align: right; font: 11px var(--mono); color: var(--muted-fg); background: var(--muted);
}
/* 左上角那格要同时压住表头其它列和数据行的序号列 */
.field-grid thead .idx-cell { z-index: 4; }
/* 表头两行也按 32px 走，和数据行一样高，否则上面两行厚、下面的数据又薄又挤 */
.field-grid .name-row th:not(.idx-cell) {
  width: 150px; min-width: 150px; max-width: 150px; height: 32px; padding: 0 4px;
}
.field-name {
  width: 100%; height: 28px; padding: 0 6px; font-size: 12px; line-height: 26px;
  color: var(--fg); background: transparent; border: 1px solid transparent; border-radius: 5px;
}
.field-name:hover { border-color: var(--border); }
.field-name:focus { outline: none; border-color: var(--primary); background: var(--card); }
/* 第二行只放数据库类型，高度和名称行对齐；子组件内部的 trigger 要用 :deep 才够得着 */
.field-grid .type-row th:not(.idx-cell) { height: 32px; padding: 0 4px; }
.field-type { width: 100%; }
.field-type :deep(.select-trigger) {
  height: 28px; min-height: 0; padding: 0 6px; border-radius: 5px; font-size: 12px;
}
.field-grid tbody td { height: 32px; }
.field-grid td.preview-cell {
  padding: 0 8px; line-height: 31px; font-size: 12px; color: var(--muted-fg);
  white-space: nowrap; overflow: hidden; text-overflow: ellipsis;
}
/* 转不成所选类型的值：显示 NULL，颜色淡一档，别和真实文本混在一起 */
.field-grid td.preview-cell.is-null { color: var(--muted-fg); opacity: .55; font-style: italic; }
.field-grid tbody tr:hover td { background: var(--muted); }
@media (max-width: 800px) { .source-cards { grid-template-columns: 1fr; } }
</style>
