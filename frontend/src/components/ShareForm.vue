<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { RouterLink } from 'vue-router'
import { api, ApiError, createShare, errorMessage } from '../api/workflow'
import type { Capabilities, FileView, SharePermission, User } from '../api/workflow'

const props = defineProps<{ file: FileView }>()
const emit = defineEmits<{ sessionExpired: [] }>()
const limits = ref<Capabilities>()
const members = ref<User[]>([])
const selected = ref<User[]>([])
const query = ref('')
const permission = ref<SharePermission>(props.file.previewAvailable ? 'PREVIEW' : 'DOWNLOAD')
const canDownload = computed(() => props.file.permissions.includes('VIEW') && props.file.permissions.includes('DOWNLOAD'))
const expiry = ref(dateInput(new Date(Date.now() + 86400000)))
const maximumExpiry = computed(() => limits.value && dateInput(new Date(Date.now() + limits.value.shareMaxDays * 86400000)))
const accessCount = ref<number | ''>('')
const password = ref('')
const watermark = ref(true)
const url = ref('')
const error = ref('')
const status = ref('')
const busy = ref(false)

function dateInput(date: Date) {
  return new Date(date.getTime() - date.getTimezoneOffset() * 60000).toISOString().slice(0, 16)
}

async function run(task: () => Promise<void>) {
  busy.value = true
  error.value = ''
  try { await task() }
  catch (failure) {
    if (failure instanceof ApiError && failure.status === 401) emit('sessionExpired')
    else error.value = errorMessage(failure)
  } finally { busy.value = false }
}

async function searchMembers() {
  members.value = await api<User[]>(`/directory/users?q=${encodeURIComponent(query.value)}`)
}

onMounted(() => run(async () => {
  const [policy] = await Promise.all([api<Capabilities>('/file-capabilities'), searchMembers()])
  limits.value = policy
}))

function toggle(member: User) {
  selected.value = selected.value.some((item) => item.id === member.id)
    ? selected.value.filter((item) => item.id !== member.id) : [...selected.value, member]
}

function create() {
  return run(async () => {
    const deadline = new Date(expiry.value)
    if (!selected.value.length || Number.isNaN(deadline.getTime())) {
      error.value = '请选择收件人并填写有效期。'
      return
    }
    // 只在当前视图保存一次性显示的链接。后续管理从服务端读取业务编号和邀请状态。
    const result = await createShare({ fileId: props.file.id, audience: 'INVITED',
      inviteeIds: selected.value.map((member) => member.id), permission: permission.value,
      expiresAt: deadline.toISOString(), watermark: watermark.value,
      ...(accessCount.value !== '' ? { maxAccessCount: accessCount.value } : {}),
      ...(password.value ? { password: password.value } : {}) })
    url.value = result.url
    password.value = ''
    status.value = '指定收件人分享已创建。'
  })
}

async function copyLink() {
  try { await navigator.clipboard.writeText(url.value); status.value = '分享链接已复制。' }
  catch { status.value = '请在链接栏中选中并复制。' }
}
</script>

<template>
  <section id="share-create" class="panel workflow-panel" aria-labelledby="share-create-title" tabindex="-1">
    <h2 id="share-create-title">创建指定收件人分享</h2>
    <RouterLink :to="{ name: 'shares' }">管理我的分享</RouterLink>
    <p v-if="!file.previewAvailable && !canDownload">此文件需要下载权限才能发起分享。</p>
    <template v-else>
      <form class="inline-form" @submit.prevent="run(searchMembers)">
        <label>搜索收件人<input v-model="query" maxlength="180" placeholder="姓名或企业邮箱" /></label>
        <button class="secondary-button" :disabled="busy">搜索成员</button>
      </form>
      <form @submit.prevent="create">
        <fieldset>
          <legend>选择收件人</legend>
          <label v-for="member in members" :key="member.id" class="share-check">
            <input type="checkbox" :checked="selected.some((item) => item.id === member.id)" @change="toggle(member)" />
            {{ member.name }}
          </label>
          <p v-if="!members.length">{{ busy ? '正在查询成员…' : '没有匹配的企业成员。' }}</p>
          <p v-if="selected.length">已选 {{ selected.map((member) => member.name).join('、') }}</p>
        </fieldset>
        <label>分享动作
          <select v-model="permission">
            <option v-if="file.previewAvailable" value="PREVIEW">仅预览</option>
            <option v-if="canDownload" value="DOWNLOAD">允许下载</option>
          </select>
        </label>
        <label>分享截止时间<input v-model="expiry" type="datetime-local" :max="maximumExpiry" required /></label>
        <label>最多兑换次数<input v-model.number="accessCount" type="number" min="1" max="10000" placeholder="不限次数" /></label>
        <label>分享口令（可选）<input v-model="password" type="password" autocomplete="new-password" minlength="6" maxlength="64" /></label>
        <label v-if="file.previewAvailable" class="share-check"><input v-model="watermark" type="checkbox" />在预览中添加访问者水印</label>
        <button class="primary-button" :disabled="busy || !limits || !selected.length">创建分享</button>
      </form>
    </template>
    <p v-if="error" class="notice" role="alert">{{ error }}</p>
    <p v-if="status" class="success-notice" role="status">{{ status }}</p>
    <div v-if="url">
      <label>一次性显示的分享链接<input :value="url" readonly /></label>
      <button type="button" class="secondary-button" @click="copyLink">复制分享链接</button>
    </div>
  </section>
</template>
