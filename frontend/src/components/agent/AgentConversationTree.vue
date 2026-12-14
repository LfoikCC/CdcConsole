<script setup>
/**
 * 挂在全局侧栏「智能体」下面的会话树：项目文件夹可展开、会话按项目归类。
 * 和数据流 / 看板文件夹树共用 .sb-folders 那套样式与交互。
 */
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ChevronDown, ChevronRight, Folder, FolderPlus, MessageSquare, MoreHorizontal, Pencil, Plus, Trash2 } from 'lucide-vue-next'
import { api } from '../../api'
import { CdcMessage, CdcMessageBox } from '../ui/feedback'

const route = useRoute()
const router = useRouter()

const folders = ref([])
const conversations = ref([])
// 0 = 未分类；'float-root' = 浮窗会话分组。两者默认展开，二级看板分组默认折叠
const expanded = ref(new Set([0, 'float-root']))
const loading = ref(false)
const folderDialog = ref(false)
const folderForm = reactive({ id: null, name: '', parentId: null })
const moveDialog = ref(false)
const moveTarget = ref(null)
const moveFolderId = ref('')
const renameDialog = ref(false)
const renameTarget = ref(null)
const renameText = ref('')
const openMenu = ref(null)

const currentId = computed(() => route.query.c ? Number(route.query.c) : null)

async function load() {
  loading.value = true
  try {
    const [folderBody, chatBody] = await Promise.all([
      api('/agent/folders'),
      api('/agent/conversations?size=200')
    ])
    folders.value = Array.isArray(folderBody) ? folderBody : []
    conversations.value = chatBody.items || []
  } catch (e) {
    CdcMessage.error(e.message)
  } finally {
    loading.value = false
  }
}

function changed() { window.dispatchEvent(new Event('cdc-agent-chat-change')) }

function toggle(id) {
  const next = new Set(expanded.value)
  if (next.has(id)) next.delete(id)
  else next.add(id)
  expanded.value = next
}

/** 浮窗会话标题带 [FLOAT] 标记，树里展示时去掉。 */
function cleanFloatTitle(title) {
  return String(title || '').replace(/^\[FLOAT\]\s*/, '') || '未命名对话'
}

/** 浮窗会话的分组名：d-<看板ID> / f-<数据流ID> 显示成看板 / 数据流，general 显示成通用。 */
function floatGroupLabel(key) {
  if (key === 'general') return '通用对话'
  const dashboard = /^d-(\d+)$/.exec(key)
  if (dashboard) return `看板 ${dashboard[1]}`
  const flow = /^f-(\d+)$/.exec(key)
  if (flow) return `数据流 ${flow[1]}`
  return key
}

/** 扁平化：项目文件夹按层级排，每个文件夹下面挂自己的会话。 */
const rows = computed(() => {
  const children = new Map()
  for (const folder of folders.value) {
    const key = folder.parentId ?? 'root'
    if (!children.has(key)) children.set(key, [])
    children.get(key).push(folder)
  }
  const byFolder = new Map()
  // 浮窗会话（有 contextKey）单独归组，不参与文件夹 / 未分类
  const floatGroups = new Map()
  for (const chat of conversations.value) {
    if (chat.contextKey) {
      if (!floatGroups.has(chat.contextKey)) floatGroups.set(chat.contextKey, [])
      floatGroups.get(chat.contextKey).push(chat)
      continue
    }
    const key = chat.folderId ?? 0
    if (!byFolder.has(key)) byFolder.set(key, [])
    byFolder.get(key).push(chat)
  }
  const out = []
  const walk = (parent, depth) => {
    for (const folder of children.get(parent) || []) {
      const hasChildren = children.has(folder.id) || (byFolder.get(folder.id) || []).length > 0
      out.push({ kind: 'folder', id: folder.id, name: folder.name, depth, hasChildren, item: folder })
      if (hasChildren && expanded.value.has(folder.id)) {
        walk(folder.id, depth + 1)
        for (const chat of byFolder.get(folder.id) || []) {
          out.push({ kind: 'chat', id: chat.id, name: chat.title, depth: depth + 1, item: chat })
        }
      }
    }
  }
  walk('root', 0)
  // 浮窗会话：一级「浮窗会话」，二级按看板 / 通用分组，便于统一管理
  const floatTotal = [...floatGroups.values()].reduce((sum, list) => sum + list.length, 0)
  if (floatTotal > 0) {
    out.push({ kind: 'folder', id: 'float-root', name: `浮窗会话 (${floatTotal})`, depth: 0, hasChildren: true, item: null })
    if (expanded.value.has('float-root')) {
      for (const [key, chats] of floatGroups) {
        const groupId = `float-${key}`
        out.push({ kind: 'folder', id: groupId, name: floatGroupLabel(key), depth: 1, hasChildren: true, item: null })
        if (expanded.value.has(groupId)) {
          for (const chat of chats) {
            out.push({ kind: 'chat', id: chat.id, name: cleanFloatTitle(chat.title), depth: 2, item: chat })
          }
        }
      }
    }
  }
  // 未分类放在最后，和文件夹树一样可以折叠
  const loose = byFolder.get(0) || []
  out.push({ kind: 'folder', id: 0, name: '未分类', depth: 0, hasChildren: loose.length > 0, item: null })
  if (expanded.value.has(0)) {
    for (const chat of loose) out.push({ kind: 'chat', id: chat.id, name: chat.title, depth: 1, item: chat })
  }
  return out
})

function selectChat(id) {
  openMenu.value = null
  router.replace({ path: '/agent/chat', query: { c: String(id) } })
}

async function newChat() {
  try {
    const created = await api('/agent/conversations', { method: 'POST', body: JSON.stringify({ title: '新对话' }) })
    await load()
    changed()
    selectChat(created.id)
  } catch (e) { CdcMessage.error(e.message) }
}

function openFolderCreate(parentId = null) {
  folderForm.id = null
  folderForm.name = ''
  folderForm.parentId = parentId
  folderDialog.value = true
}

function openFolderRename(row) {
  folderForm.id = row.id
  folderForm.name = row.name
  folderForm.parentId = row.item.parentId
  folderDialog.value = true
}

async function saveFolder() {
  const name = folderForm.name.trim()
  if (!name) { CdcMessage.warning('请填写项目名称'); return }
  try {
    if (folderForm.id) {
      await api(`/agent/folders/${folderForm.id}`, { method: 'PUT', body: JSON.stringify({ name }) })
    } else {
      await api('/agent/folders', { method: 'POST', body: JSON.stringify({ name, parentId: folderForm.parentId }) })
      expanded.value = new Set([...expanded.value, folderForm.parentId ?? 'root'])
    }
    folderDialog.value = false
    await load()
    CdcMessage.success(folderForm.id ? '项目已重命名' : '项目已创建')
  } catch (e) { CdcMessage.error(e.message) }
}

async function removeFolder(row) {
  openMenu.value = null
  try {
    await CdcMessageBox.confirm(`删除项目「${row.name}」？里面的对话会移到上一级，不会被删除。`, '删除项目')
  } catch { return }
  try {
    await api(`/agent/folders/${row.id}`, { method: 'DELETE' })
    await load()
    CdcMessage.success('项目已删除')
  } catch (e) { CdcMessage.error(e.message) }
}

function openRename(row) {
  openMenu.value = null
  renameTarget.value = row.item
  renameText.value = row.name
  renameDialog.value = true
}

async function saveRename() {
  if (!renameTarget.value || !renameText.value.trim()) return
  try {
    await api(`/agent/conversations/${renameTarget.value.id}`, {
      method: 'PATCH', body: JSON.stringify({ title: renameText.value.trim() })
    })
    renameDialog.value = false
    await load()
    changed()
  } catch (e) { CdcMessage.error(e.message) }
}

function openMove(row) {
  openMenu.value = null
  moveTarget.value = row.item
  moveFolderId.value = row.item.folderId == null ? '' : String(row.item.folderId)
  moveDialog.value = true
}

async function saveMove() {
  if (!moveTarget.value) return
  try {
    await api(`/agent/conversations/${moveTarget.value.id}`, {
      method: 'PATCH', body: JSON.stringify({ folderId: moveFolderId.value === '' ? null : Number(moveFolderId.value) })
    })
    expanded.value = new Set([...expanded.value, moveFolderId.value === '' ? 0 : Number(moveFolderId.value)])
    moveDialog.value = false
    await load()
    changed()
  } catch (e) { CdcMessage.error(e.message) }
}

async function removeChat(row) {
  openMenu.value = null
  try {
    await CdcMessageBox.confirm(`删除对话「${row.name}」？内容无法恢复。`, '删除对话')
  } catch { return }
  try {
    await api(`/agent/conversations/${row.id}`, { method: 'DELETE' })
    if (currentId.value === row.id) router.replace({ path: '/agent/chat' })
    await load()
    changed()
  } catch (e) { CdcMessage.error(e.message) }
}

function onChanged() { load() }
function onRoute() { openMenu.value = null }

onMounted(() => {
  load()
  window.addEventListener('cdc-agent-chat-change', onChanged)
})
onBeforeUnmount(() => window.removeEventListener('cdc-agent-chat-change', onChanged))
</script>

<template>
  <div class="sb-folders agent-tree">
    <div class="agent-tree-head">
      <button type="button" class="btn btn-ghost btn-sm" @click="newChat"><Plus :size="12"/>新建对话</button>
      <button type="button" class="icon-btn" title="新建项目" aria-label="新建项目" @click="openFolderCreate(null)">
        <FolderPlus :size="14"/>
      </button>
    </div>
    <div v-if="loading" class="agent-tree-hint">加载中…</div>
    <div v-for="row in rows" :key="`${row.kind}-${row.id}`"
         class="sb-folder-row agent-tree-row" :class="{ active: row.kind === 'chat' && currentId === row.id }"
         :style="{ paddingLeft: `${6 + row.depth * 12}px` }">
      <button v-if="row.hasChildren" class="sb-folder-toggle" :aria-label="expanded.has(row.id) ? '折叠' : '展开'"
              @click.stop="toggle(row.id)">
        <ChevronDown v-if="expanded.has(row.id)" :size="12"/><ChevronRight v-else :size="12"/>
      </button>
      <span v-else class="sb-folder-toggle"/>

      <button v-if="row.kind === 'folder'" class="sb-folder-pick" @click="toggle(row.id)">
        <Folder :size="13"/><span class="sb-folder-name">{{ row.name }}</span>
      </button>
      <button v-else class="sb-folder-pick" @click="selectChat(row.id)">
        <MessageSquare :size="13"/><span class="sb-folder-name">{{ row.name }}</span>
      </button>

      <!-- 未分类和浮窗分组都是虚拟节点（id 是 0 或字符串），没有可执行的操作 -->
      <cdc-menu v-if="row.kind === 'chat' || (row.kind === 'folder' && typeof row.id === 'number' && row.id !== 0)"
                class="sb-folder-actions" label="更多操作">
        <template v-if="row.kind === 'folder' && typeof row.id === 'number' && row.id !== 0">
          <button role="menuitem" @click="openFolderCreate(row.id)">新建子项目</button>
          <button role="menuitem" @click="openFolderRename(row)">重命名</button>
          <button role="menuitem" class="danger" @click="removeFolder(row)">删除项目</button>
        </template>
        <template v-else-if="row.kind === 'chat'">
          <button role="menuitem" @click="openRename(row)">重命名</button>
          <!-- 浮窗会话归属看板，移动进项目文件夹后仍按 contextKey 归组，给这个选项只会让人困惑 -->
          <button v-if="!row.item?.contextKey" role="menuitem" @click="openMove(row)">移动到项目…</button>
          <button role="menuitem" class="danger" @click="removeChat(row)">删除对话</button>
        </template>
      </cdc-menu>
    </div>
  </div>

  <cdc-modal v-model="folderDialog" :title="folderForm.id ? '重命名项目' : '新建项目'">
    <cdc-form>
      <cdc-form-item label="项目名称" required>
        <cdc-input v-model="folderForm.name" @keyup.enter="saveFolder"/>
      </cdc-form-item>
    </cdc-form>
    <template #footer>
      <cdc-button @click="folderDialog = false">取消</cdc-button>
      <cdc-button type="primary" @click="saveFolder">保存</cdc-button>
    </template>
  </cdc-modal>

  <cdc-modal v-model="renameDialog" title="重命名对话">
    <cdc-input v-model="renameText" placeholder="对话名称" @keyup.enter="saveRename"/>
    <template #footer>
      <cdc-button @click="renameDialog = false">取消</cdc-button>
      <cdc-button type="primary" @click="saveRename">保存</cdc-button>
    </template>
  </cdc-modal>

  <cdc-modal v-model="moveDialog" title="移动到项目">
    <cdc-select v-model="moveFolderId" placeholder="选择项目" style="width:100%">
      <cdc-option value="" label="未分类"/>
      <cdc-option v-for="folder in folders" :key="folder.id" :label="folder.name" :value="String(folder.id)"/>
    </cdc-select>
    <template #footer>
      <cdc-button @click="moveDialog = false">取消</cdc-button>
      <cdc-button type="primary" @click="saveMove">移动</cdc-button>
    </template>
  </cdc-modal>
</template>
