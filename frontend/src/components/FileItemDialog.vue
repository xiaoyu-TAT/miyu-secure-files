<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { ApiError, errorMessage, moveToTrash, patchJson, securityLevelNames, submitJson } from '../api/workflow'
import type { FileView, SecurityLevel } from '../api/workflow'
import FolderPicker from './FolderPicker.vue'

/**
 * 新建或更新条目时显示实际位置，保留原文件类型，并携带列表快照的更新时间。
 * 原生对话框限制键盘焦点，Escape 可取消尚未提交的编辑。失败保留草稿，用户可改选其他位置。
 */
const props = defineProps<{ item?: FileView; parent: string | null }>()
const emit = defineEmits<{ close: []; saved: [message: string, trashed?: boolean, folder?: string]; sessionExpired: [] }>()
const dialog = ref<HTMLDialogElement>()
const name = ref(props.item?.name ?? '')
const level = ref<SecurityLevel>('INTERNAL')
const parent = ref(props.item ? props.item.parentId ?? null : props.parent)
const ready = ref(false)
const busy = ref(false)
const message = ref('')
const confirming = ref(false)
const cancelButton = ref<HTMLButtonElement>()
const deleteButton = ref<HTMLButtonElement>()
const uncertain = ref(false)
const changed = computed(() => !props.item || name.value !== props.item.name || parent.value !== props.item.parentId)
let active = true
onMounted(() => { dialog.value?.showModal() })
onBeforeUnmount(() => { active = false; dialog.value?.close() })
/** 在同一对话框分两步确认，默认焦点停在取消。网络结果不明时禁止直接重复写入。 */
async function confirmTrash(show: boolean) {
  confirming.value = show
  message.value = ''
  await nextTick()
  if (show) cancelButton.value?.focus()
  else deleteButton.value?.focus()
}

async function trash() {
  const item = props.item
  if (!item?.permissions.includes('DELETE') || busy.value || uncertain.value || !confirming.value) return
  busy.value = true
  message.value = ''
  try {
    await moveToTrash(item)
    if (active) emit('saved', '已将“' + item.name + '”移入回收站。', true)
  } catch (cause) { failed(cause) }
  finally { busy.value = false }
}

function failed(cause: unknown) {
  if (!active) return
  if (cause instanceof ApiError && cause.status === 401) emit('sessionExpired')
  else if (cause instanceof ApiError && cause.code === 'STATE_CONFLICT') {
    message.value = '此条目已变动。请关闭窗口并刷新后再操作。'
    uncertain.value = true
  } else if (cause instanceof ApiError && cause.status < 500 && cause.status !== 408 && cause.code !== 'HTTP_ERROR') message.value = errorMessage(cause)
  else {
    message.value = '未能确认结果，请关闭窗口并刷新核对。'
    uncertain.value = true
  }
}

async function submit() {
  if (busy.value || uncertain.value || confirming.value || !name.value.trim() || !ready.value || !changed.value) return
  busy.value = true
  message.value = ''
  try {
    const item = props.item
    const change = { name: name.value.trim(), parentId: parent.value }
    const saved = item
      ? await patchJson<FileView>('/files/' + item.id, { ...change, expectedUpdatedAt: item.updatedAt })
      : await submitJson<FileView>('/folders', { ...change, securityLevel: level.value })
    if (active) emit('saved', (item ? '已更新' : '已新建文件夹') + '“' + saved.name + '”。', false, item ? undefined : saved.id)
  } catch (cause) { failed(cause) }
  finally { busy.value = false }
}
</script>

<template>
  <dialog ref="dialog" aria-labelledby="item-title" class="item-dialog" @cancel.prevent="!busy && emit('close')">
    <div v-if="confirming && item" class="workflow-panel">
      <h2 id="item-title">移入回收站</h2>
      <p>确定将“{{ item.name }}”移入回收站吗？</p>
      <p v-if="item.kind === 'FOLDER'">只能回收空文件夹。恢复时可重新选择位置。</p>
      <template v-else>
        <p>直接授权和指定申请资格将取消，待审申请会关闭。原分享不能再领取，已领取的收件人也不能再用它打开文件。</p>
        <p>恢复文件后需要重新授权或分享。所有版本仍保留，占用的存储空间不变。</p>
      </template>
      <p v-if="message" class="notice" role="alert">{{ message }}</p>
      <div class="workflow-actions">
        <button ref="cancelButton" class="secondary-button" :disabled="busy" @click="uncertain ? emit('close') : confirmTrash(false)">{{ uncertain ? '关闭' : '取消回收' }}</button>
        <button class="secondary-button danger-action" :disabled="busy || uncertain" @click="trash">确认移入回收站</button>
      </div>
    </div>
    <form v-else class="workflow-panel" @submit.prevent="submit">
      <h2 id="item-title">{{ item ? '重命名或移动' : '新建文件夹' }}</h2>
      <label>{{ item?.kind === 'FILE' ? '文件名称' : '文件夹名称' }}
        <input v-model="name" type="text" maxlength="255" autofocus required :disabled="busy" />
      </label>
      <p v-if="item?.kind === 'FILE'">请保留原扩展名。移动不会改变已有的授权和分享。</p>
      <label v-if="!item">目录密级
        <select v-model="level" :disabled="busy">
          <option v-for="(text, code) in securityLevelNames" :key="code" :value="code">{{ text }}</option>
        </select>
        目录仅本人可见。目录密级不会覆盖其中的文件密级。
      </label>
      <FolderPicker v-model="parent" :exclude="item?.id" :disabled="busy" @ready="ready = $event" @session-expired="emit('sessionExpired')" />
      <p v-if="message" class="notice" role="alert">{{ message }}</p>
      <div class="workflow-actions">
        <button v-if="item?.permissions.includes('DELETE')" ref="deleteButton" type="button" class="secondary-button danger-action"
          :disabled="busy || uncertain" @click="confirmTrash(true)">移入回收站</button>
        <button type="button" class="secondary-button" :disabled="busy" @click="emit('close')">取消</button>
        <button class="primary-button" :disabled="busy || uncertain || !ready || !name.trim() || !changed">{{ item ? '保存更改' : '创建文件夹' }}</button>
      </div>
    </form>
  </dialog>
</template>
