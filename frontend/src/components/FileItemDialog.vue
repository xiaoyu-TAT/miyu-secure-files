<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { ApiError, errorMessage, patchJson, securityLevelNames, submitJson } from '../api/workflow'
import type { FileView, SecurityLevel } from '../api/workflow'
import FolderPicker from './FolderPicker.vue'

/**
 * 新建或更新条目时显示实际位置，保留原文件类型，并携带列表快照的更新时间。
 * 原生对话框限制键盘焦点，Escape 可取消尚未提交的编辑。失败保留草稿，用户可改选其他位置。
 */
const props = defineProps<{ item?: FileView; parent: string | null }>()
const emit = defineEmits<{ close: []; saved: [message: string]; sessionExpired: [] }>()
const dialog = ref<HTMLDialogElement>()
const name = ref(props.item?.name ?? '')
const level = ref<SecurityLevel>('INTERNAL')
const parent = ref(props.item ? props.item.parentId ?? null : props.parent)
const ready = ref(false)
const busy = ref(false)
const message = ref('')
const changed = computed(() => !props.item || name.value !== props.item.name || parent.value !== props.item.parentId)
let active = true
onMounted(() => { dialog.value?.showModal() })
onBeforeUnmount(() => { active = false; dialog.value?.close() })
async function submit() {
  if (busy.value || !name.value.trim() || !ready.value || !changed.value) return
  busy.value = true
  message.value = ''
  try {
    const item = props.item
    const change = { name: name.value.trim(), parentId: parent.value }
    const saved = item
      ? await patchJson<FileView>('/files/' + item.id, { ...change, expectedUpdatedAt: item.updatedAt })
      : await submitJson<FileView>('/folders', { ...change, securityLevel: level.value })
    if (active) emit('saved', (item ? '已更新' : '已新建文件夹') + '“' + saved.name + '”。')
  } catch (cause) {
    if (!active) return
    if (cause instanceof ApiError && cause.status === 401) emit('sessionExpired')
    else if (cause instanceof ApiError && cause.code === 'STATE_CONFLICT') message.value = '此条目已变动。请返回列表刷新后再编辑。'
    else if (cause instanceof ApiError && cause.status < 500) message.value = errorMessage(cause)
    else message.value = '未能确认结果，请返回列表刷新核对。'
  } finally { busy.value = false }
}
</script>

<template>
  <dialog ref="dialog" aria-labelledby="item-title" class="item-dialog" @cancel.prevent="!busy && emit('close')">
    <form class="workflow-panel" @submit.prevent="submit">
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
        <button type="button" class="secondary-button" :disabled="busy" @click="emit('close')">取消</button>
        <button class="primary-button" :disabled="busy || !ready || !name.trim() || !changed">{{ item ? '保存更改' : '创建文件夹' }}</button>
      </div>
    </form>
  </dialog>
</template>
