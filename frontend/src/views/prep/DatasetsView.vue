<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  Archive, ChevronLeft, ChevronRight, ChevronsLeft, ChevronsRight, CirclePlus, Code2, Database,
  FileSpreadsheet, Folder, RefreshCw, Search, Table2, TriangleAlert
} from 'lucide-vue-next'
import { api } from '../../api'
import { CdcMessage, CdcMessageBox } from '../../components/ui/feedback'
import { can } from '../../auth'

const route = useRoute()
const router = useRouter()
const datasets = ref([])
const folders = ref([])
const loading = ref(false)
// 请求失败和「真的没有数据」必须分开：以前失败也走空态，用户会以为数据集被删了
const error = ref('')
const q = ref('')
const type = ref('')
const edit = reactive({
  open: false, loading: false, saving: false, id: null, name: '', description: '',
  type: '', tableName: '', sqlText: '', originalTable: '', originalSql: ''
})
const move = reactive({ open: false, saving: false, item: null, folderId: 0 })
const isAdmin = computed(() => can('admin'))

/** 当前目录；null 表示全部 */
const folderId = computed(() => {
  const raw = route.query.folder
  const id = Number(raw)
  return raw != null && raw !== '' && !Number.isNaN(id) ? id : null
})
const currentFolder = computed(() => folders.value.find(item => item.id === folderId.value) || null)

/** 面包屑：从根一路走到当前目录，点哪一级跳哪一级 */
const breadcrumb = computed(() => {
  const path = []
  let node = currentFolder.value
  let guard = 0
  while (node && guard++ < 20) {
    path.unshift(node)
    const parentId = node.parentId
    node = folders.value.find(item => item.id === parentId) || null
  }
  return path
})

const subfolders = computed(() => folders.value.filter(item => (item.parentId ?? null) === folderId.value))

/** 选择目录时的层级选项：缩进表示深度，0 = 根目录 */
const flatFolders = computed(() => {
  const children = new Map()
  for (const item of folders.value) {
    const key = item.parentId ?? 'root'
    if (!children.has(key)) children.set(key, [])
    children.get(key).push(item)
  }
  const out = []
  const walk = (parent, depth) => {
    for (const item of (children.get(parent) || [])) {
      out.push({ ...item, depth })
      walk(item.id, depth + 1)
    }
  }
  walk('root', 0)
  return out
})

const folderName = id => folders.value.find(item => item.id === Number(id))?.name || ''

const TYPE_LABELS = { TABLE: '数据库', SQL: '数据库', EXCEL: '本地文件', EXTRACT: '离线' }
const TYPE_ICONS = { TABLE: Table2, SQL: Code2, EXCEL: FileSpreadsheet, EXTRACT: Archive }
const TYPE_TONES = { TABLE: 'running', SQL: 'warning', EXCEL: '', EXTRACT: 'running' }

/** 每页 50 条：列表、搜索、统计都走服务端，不再把数据一次性拉进浏览器。 */
const PAGE_SIZE = 50
const page = ref(0)
const total = ref(0)
const counts = ref({ all: 0, DB: 0, EXCEL: 0, EXTRACT: 0 })
const pageCount = computed(() => Math.max(1, Math.ceil(total.value / PAGE_SIZE)))

/**
 * 目录范围与数据流一致：根目录不传（只看未归档的），目录内传 id（含子孙）；
 * 根目录搜索时传 all——归档进子文件夹的也要能搜到。
 */
function scopeParam() {
  if (folderId.value) return String(folderId.value)
  return q.value.trim() ? 'all' : ''
}

/**
 * 列表、目录树、统计卡片一起取。
 *
 * <p>统计卡片与列表同口径（同样的目录范围与关键字），但不带类型筛选——
 * 否则点「数据库」之后其它卡片的数字会跟着塌成 0。
 */
async function load() {
  loading.value = true
  error.value = ''
  try {
    const scope = scopeParam()
    const params = new URLSearchParams({ page: String(page.value), size: String(PAGE_SIZE) })
    if (scope) params.set('folder', scope)
    if (q.value.trim()) params.set('q', q.value.trim())
    if (type.value) params.set('type', type.value)
    const statsParams = new URLSearchParams()
    if (scope) statsParams.set('folder', scope)
    if (q.value.trim()) statsParams.set('q', q.value.trim())

    const [body, tree, stats] = await Promise.all([
      api(`/datasets?${params}`),
      api('/datasets/folders'),
      api(`/datasets/summary${statsParams.size ? `?${statsParams}` : ''}`)
    ])
    datasets.value = body.items || []
    total.value = body.total || 0
    folders.value = Array.isArray(tree) ? tree : []
    counts.value = { all: 0, DB: 0, EXCEL: 0, EXTRACT: 0, ...(stats || {}) }

    // 删到当前页空了就退回最后一页，别停在一页空白上
    const last = Math.max(0, Math.ceil(total.value / PAGE_SIZE) - 1)
    if (page.value > last) {
      page.value = last
      loading.value = false
      await load()
    }
  } catch (e) {
    error.value = e.message || '加载失败'
  } finally {
    loading.value = false
  }
}

function goPage(target) {
  if (target < 0 || target >= pageCount.value || loading.value) return
  page.value = target
  load()
}

let searchTimer = null
watch(q, () => {
  clearTimeout(searchTimer)
  searchTimer = setTimeout(() => { page.value = 0; load() }, 250)
})
watch(type, () => { page.value = 0; load() })
watch(() => route.query.folder, () => { page.value = 0; load() })

/** 侧栏里改文件夹（改名 / 删除）后列表里的面包屑也要跟着变。 */
function reloadFolders() {
  load()
}

onMounted(() => {
  load()
  window.addEventListener('cdc-dataset-folders-change', reloadFolders)
})
onBeforeUnmount(() => window.removeEventListener('cdc-dataset-folders-change', reloadFolders))

function go(id) {
  router.push(id == null ? '/prep/datasets' : `/prep/datasets?folder=${id}`)
}

function createDataset() {
  router.push(folderId.value ? `/prep/datasets/new?folder=${folderId.value}` : '/prep/datasets/new')
}

function openMove(item) {
  Object.assign(move, { open: true, saving: false, item, folderId: item.folderId || 0 })
}

async function saveMove() {
  move.saving = true
  try {
    await api(`/datasets/${move.item.id}/folder`, {
      method: 'PATCH',
      body: JSON.stringify({ folderId: move.folderId || null })
    })
    move.open = false
    await load()
    CdcMessage.success(move.folderId ? `已移动到「${folderName(move.folderId)}」` : '已移动到根目录')
  } catch (e) {
    CdcMessage.error(e.message)
  } finally {
    move.saving = false
  }
}

function selectType(value) {
  type.value = value
}

function source(item) {
  if (item.datasetType === 'TABLE') return `${item.databaseName || ''}.${item.tableName || ''}`.replace(/^\./, '')
  if (item.datasetType === 'SQL') return '自定义查询'
  if (item.datasetType === 'EXTRACT') return '平台存储'
  return '本地文件'
}

async function openEdit(item) {
  Object.assign(edit, {
    open: true, loading: true, saving: false, id: item.id, name: item.name, description: item.description || '',
    type: item.datasetType, tableName: item.tableName || '', sqlText: '', originalTable: item.tableName || '', originalSql: ''
  })
  try {
    const detail = await api(`/datasets/${item.id}`)
    edit.name = detail.name
    edit.description = detail.description || ''
    edit.tableName = detail.tableName || ''
    edit.sqlText = detail.sqlText || ''
    edit.originalTable = detail.tableName || ''
    edit.originalSql = detail.sqlText || ''
  } catch (e) {
    CdcMessage.error(e.message)
  } finally {
    edit.loading = false
  }
}

async function saveEdit() {
  if (!edit.name.trim()) {
    CdcMessage.warning('请填写数据集名称')
    return
  }
  const sourceChanged = edit.type === 'TABLE'
    ? edit.tableName.trim() !== edit.originalTable
    : edit.type === 'SQL' && edit.sqlText.trim() !== edit.originalSql
  if (sourceChanged) {
    try {
      await CdcMessageBox.confirm('修改数据源会重新读取字段，引用该数据集的数据流可能需要重新绑定。是否继续？', '修改数据源', { type: 'warning' })
    } catch {
      return
    }
  }
  edit.saving = true
  try {
    await api(`/datasets/${edit.id}`, {
      method: 'PUT',
      body: JSON.stringify({
        name: edit.name,
        description: edit.description,
        tableName: edit.type === 'TABLE' ? edit.tableName : null,
        sqlText: edit.type === 'SQL' ? edit.sqlText : null,
        rebind: sourceChanged
      })
    })
    edit.open = false
    await load()
    CdcMessage.success('数据集已更新')
  } catch (e) {
    CdcMessage.error(e.message)
  } finally {
    edit.saving = false
  }
}

async function refresh(item) {  try {
    await api(`/datasets/${item.id}/refresh`, { method: 'POST' })
    await load()
    CdcMessage.success('字段已刷新')
  } catch (e) {
    CdcMessage.error(e.message)
  }
}

async function remove(item) {
  try {
    await CdcMessageBox.confirm(`确定删除数据集「${item.name}」？被数据流引用时无法删除。`, '删除数据集', { type: 'warning' })
    await api(`/datasets/${item.id}`, { method: 'DELETE' })
    await load()
    CdcMessage.success('数据集已删除')
  } catch (e) {
    if (e !== 'cancel') CdcMessage.error(e.message)
  }
}

</script>

<template>
  <!-- 目录层级 + 子目录快捷入口；根目录就是导航里的「数据集」，不额外画面包屑 -->
  <div v-if="folderId" class="ds-crumbs">
    <button class="ds-crumb" @click="go(null)">根目录</button>
    <template v-for="node in breadcrumb" :key="node.id">
      <ChevronRight :size="12"/>
      <button class="ds-crumb" :class="{ 'is-current': node.id === folderId }" @click="go(node.id)">{{ node.name }}</button>
    </template>
  </div>
  <div v-if="subfolders.length" class="ds-subfolders">
    <button v-for="item in subfolders" :key="item.id" class="ds-subfolder" @click="go(item.id)">
      <Folder :size="12"/>{{ item.name }}
    </button>
  </div>

  <div class="page-controls">
    <section class="summary-grid">
      <button class="summary-item task-filter" :class="{ active: !type }" :aria-pressed="!type" @click="selectType('')">
        <span>全部数据集</span><strong>{{ counts.all }}</strong>
      </button>
      <button class="summary-item task-filter" :class="{ active: type === 'DB' }" :aria-pressed="type === 'DB'" @click="selectType('DB')">
        <span>数据库</span><strong>{{ counts.DB }}</strong>
      </button>
      <button class="summary-item task-filter" :class="{ active: type === 'EXCEL' }" :aria-pressed="type === 'EXCEL'" @click="selectType('EXCEL')">
        <span>本地文件</span><strong>{{ counts.EXCEL }}</strong>
      </button>
      <button class="summary-item task-filter" :class="{ active: type === 'EXTRACT' }" :aria-pressed="type === 'EXTRACT'" @click="selectType('EXTRACT')">
        <span>离线数据集</span><strong>{{ counts.EXTRACT }}</strong>
      </button>
    </section>
  </div>

  <section class="panel">
    <div class="toolbar task-filters">
      <div class="search-box">
        <Search :size="14" class="search-icon"/>
        <input v-model="q" placeholder="搜索数据集名称" aria-label="搜索数据集名称"/>
      </div>
      <span class="toolbar-spacer"/>
      <button class="console-btn" :disabled="loading" @click="load"><RefreshCw :size="14" :class="{ spin: loading }"/>刷新</button>
      <button v-if="isAdmin" class="console-btn primary" @click="createDataset"><CirclePlus :size="14"/>新建数据集</button>
    </div>

    <div class="table-wrap task-table">
      <table>
        <thead>
          <tr><th>数据集</th><th>类型</th><th>来源</th><th>字段数</th><th>行数</th><th>更新时间</th><th>操作</th></tr>
        </thead>
        <tbody>
          <tr v-for="item in datasets" :key="item.id">
            <td>
              <a class="task-link" @click="router.push(`/prep/datasets/${item.id}`)">{{ item.name }}</a>
              <span v-if="item.folderId" class="folder-tag"><Folder :size="10"/>{{ folderName(item.folderId) }}</span>
              <div class="task-desc muted">{{ item.description || '暂无描述' }}</div>
            </td>
            <td>
              <span class="status-badge" :class="'status-' + (TYPE_TONES[item.datasetType] || 'paused')">
                <component :is="TYPE_ICONS[item.datasetType]" :size="12"/>{{ TYPE_LABELS[item.datasetType] || item.datasetType }}
              </span>
            </td>
            <td class="mono dim">{{ source(item) }}</td>
            <td class="mono">{{ item.columnCount }}</td>
            <td class="mono">{{ ['EXCEL', 'EXTRACT'].includes(item.datasetType) ? item.rowCount : '实时' }}</td>
            <td class="mono dim">{{ String(item.updatedAt || '').replace('T', ' ').slice(0, 19) }}</td>
            <td>
              <div class="row-actions">
                <button class="btn btn-ghost btn-sm" @click="router.push(`/prep/datasets/${item.id}`)">详情</button>
                <cdc-menu>
                  <button v-if="isAdmin" @click="openMove(item)">移动到文件夹</button>
                  <button v-if="isAdmin" @click="openEdit(item)">编辑</button>
                  <button v-if="isAdmin && !['EXCEL', 'EXTRACT'].includes(item.datasetType)" @click="refresh(item)">刷新字段</button>
                  <button v-if="isAdmin" class="danger" @click="remove(item)">删除</button>
                </cdc-menu>
              </div>
            </td>
          </tr>
        </tbody>
      </table>
      <div v-if="error" class="empty-state">
        <TriangleAlert :size="34"/>
        <p>加载失败：{{ error }}</p>
        <button class="console-btn" @click="load">重试</button>
      </div>
      <div v-else-if="!loading && !datasets.length" class="empty-state">
        <Database :size="34"/>
        <p>{{ q || type ? '当前筛选下没有数据集' : (currentFolder ? '这个目录还是空的' : '根目录下还没有数据集') }}</p>
        <button v-if="isAdmin && !q && !type" class="console-btn primary" @click="createDataset">
          {{ currentFolder ? '在这个目录新建数据集' : '创建第一个数据集' }}
        </button>
      </div>
    </div>
    <div class="table-footer">
      <span class="muted">共 {{ total.toLocaleString('zh-CN') }} 个数据集 · 每页 {{ PAGE_SIZE }} 条</span>
      <div class="pager">
        <button class="btn btn-sm" :disabled="page === 0 || loading" aria-label="第一页" @click="goPage(0)">
          <ChevronsLeft :size="14"/>
        </button>
        <button class="btn btn-sm" :disabled="page === 0 || loading" aria-label="上一页" @click="goPage(page - 1)">
          <ChevronLeft :size="14"/>
        </button>
        <span class="mono">{{ page + 1 }} / {{ pageCount }}</span>
        <button class="btn btn-sm" :disabled="page + 1 >= pageCount || loading" aria-label="下一页" @click="goPage(page + 1)">
          <ChevronRight :size="14"/>
        </button>
        <button class="btn btn-sm" :disabled="page + 1 >= pageCount || loading" aria-label="最后一页" @click="goPage(pageCount - 1)">
          <ChevronsRight :size="14"/>
        </button>
      </div>
    </div>
  </section>

  <cdc-modal v-model="edit.open" title="编辑数据集" width="min(560px,94vw)">
    <div v-if="edit.loading" class="loading-line">正在读取数据集…</div>
    <cdc-form v-else label-position="top">
      <cdc-form-item label="数据集名称" required>
        <cdc-input v-model="edit.name" maxlength="160"/>
      </cdc-form-item>
      <cdc-form-item label="描述">
        <cdc-input v-model="edit.description" type="textarea" :rows="3" maxlength="1000"/>
      </cdc-form-item>
      <cdc-form-item v-if="edit.type === 'TABLE'" label="数据表"
                     help="改表会重新读取字段；被数据流引用时需二次确认。">
        <cdc-input v-model="edit.tableName" placeholder="orders"/>
      </cdc-form-item>
      <cdc-form-item v-if="edit.type === 'SQL'" label="查询 SQL"
                     help="改 SQL 会重新推导字段；被数据流引用时需二次确认。">
        <textarea v-model="edit.sqlText" class="dataset-sql" rows="8" placeholder="SELECT ..."/>
      </cdc-form-item>
      <div v-if="edit.type === 'EXCEL'" class="form-help">Excel 数据集只能修改名称和描述，数据源需重新上传文件。</div>
      <div v-if="edit.type === 'EXTRACT'" class="form-help">离线数据集只能修改名称和描述，数据由写入它的数据流重新生成。</div>
    </cdc-form>
    <template #footer>
      <cdc-button @click="edit.open = false">取消</cdc-button>
      <cdc-button type="primary" :loading="edit.saving" :disabled="edit.loading" @click="saveEdit">保存</cdc-button>
    </template>
  </cdc-modal>

  <cdc-modal v-model="move.open" title="移动到文件夹" width="420px">
    <cdc-form>
      <cdc-form-item label="目标文件夹">
        <cdc-select v-model="move.folderId">
          <cdc-option :value="0" label="根目录（不归档）"/>
          <cdc-option v-for="item in flatFolders" :key="item.id" :value="item.id"
                      :label="`${'　'.repeat(item.depth)}${item.name}`"/>
        </cdc-select>
      </cdc-form-item>
    </cdc-form>
    <template #footer>
      <cdc-button @click="move.open = false">取消</cdc-button>
      <cdc-button type="primary" :loading="move.saving" @click="saveMove">移动</cdc-button>
    </template>
  </cdc-modal>
</template>

<style scoped>
.dataset-sql {
  width: 100%; font: 12px var(--mono); padding: 10px; border: 1px solid var(--border);
  border-radius: 6px; background: var(--card); color: var(--fg); resize: vertical;
}
.ds-crumbs { display: flex; align-items: center; gap: 4px; margin-bottom: 8px; color: var(--muted-fg); }
.ds-crumb { padding: 2px 6px; border-radius: 4px; color: var(--muted-fg); font-size: 12px; }
.ds-crumb:hover { background: var(--muted); color: var(--fg); }
.ds-crumb.is-current { color: var(--fg); font-weight: 600; }
.ds-subfolders { display: flex; flex-wrap: wrap; gap: 6px; margin-bottom: 12px; }
.ds-subfolder {
  display: inline-flex; align-items: center; gap: 4px; padding: 3px 9px; border: 1px solid var(--border);
  border-radius: 999px; font-size: 11.5px; color: var(--muted-fg); background: var(--card);
}
.ds-subfolder:hover { border-color: var(--primary); color: var(--primary); }
.folder-tag {
  display: inline-flex; align-items: center; gap: 3px; margin-left: 6px;
  font-size: 10.5px; color: var(--muted-fg); vertical-align: 1px;
}
</style>
