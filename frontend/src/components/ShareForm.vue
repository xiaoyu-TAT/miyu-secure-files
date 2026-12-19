<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { dateInput, memberLabel, shanghaiInstant } from './workflowLabels'
import { useWorkspaceRead } from './workspaceRead'
import { RouterLink } from 'vue-router'
import { api, ApiError, createShare, errorMessage } from '../api/workflow'
import type { Capabilities, FileView, SharePermission, User } from '../api/workflow'

// 本组件只负责当前文件的具名邀请及一次交付。管理页只读内部业务记录。
const props = defineProps<{
  file: FileView;      // 待分享文件及本账号当前可用的操作
  showShares: boolean  // 当前账号是否有分享管理入口
}>()
const emit = defineEmits<{ sessionExpired: [] }>()
const expire = () => emit('sessionExpired')
const { data: limits, error: policyError, read: readPolicy } = useWorkspaceRead<Capabilities>(expire)
const { data: members, busy: searching, error: lookupError, read: readMembers } = useWorkspaceRead<User[]>(expire)
const selected = ref<User[]>([])
const query = ref('')
const permission = ref<SharePermission>(props.file.previewAvailable ? 'PREVIEW' : 'DOWNLOAD')
// 创建下载邀请时，创建者需同时拥有查看和下载能力。提交后服务端还会核对最新授权。
const canDownload = computed(() => props.file.permissions.includes('VIEW') && props.file.permissions.includes('DOWNLOAD'))
const expiry = ref(dateInput(new Date(Date.now() + 86400000)))
const maximumExpiry = computed(() => limits.value && dateInput(new Date(Date.now() + limits.value.shareMaxDays * 86400000)))
const accessCount = ref<number | ''>('')
const password = ref('')
const watermark = ref(true)
const url = ref('')
const linkField = ref<HTMLInputElement>()
const recipients = ref('')
const error = ref('')
const status = ref('')
const busy = ref(false)

/** 防止创建和目录操作重复提交。会话失效通知工作台，其他错误保留在表单旁。 */
async function run(task: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try { await task() }
  catch (failure) {
    if (failure instanceof ApiError && failure.status === 401) emit('sessionExpired')
    else error.value = errorMessage(failure)
  } finally { busy.value = false }
}

/** 两个资源可独立恢复。目录失败不会丢失已取到的策略，缺少策略时禁止创建。 */
function searchMembers() {
  return readMembers(signal => api<User[]>('/directory/users?q=' + encodeURIComponent(query.value.trim()), { signal }))
}
function loadPolicy() {
  return readPolicy(signal => api<Capabilities>('/file-capabilities', { signal }))
}
onMounted(() => { void loadPolicy(); void searchMembers() })

/** 按账号编号选择或移除一个收件人，避免姓名相同的账号相互覆盖。 */
function toggle(member: User) {
  selected.value = selected.value.some((item) => item.id === member.id)
    ? selected.value.filter((item) => item.id !== member.id) : [...selected.value, member]
}

/** 核对收件人和截止时间，再按需要附上领取上限与口令。返回后展示本次邀请的交付信息。 */
function create() {
  return run(async () => {
    if (!limits.value || lookupError.value || searching.value) return
    const deadline = shanghaiInstant(expiry.value)
    if (!selected.value.length || Number.isNaN(deadline.getTime())) {
      error.value = '请选择收件人并填写有效期。'
      return
    }
    // 只在当前视图保存一次性显示的链接。后续管理从服务端读取业务编号和邀请状态。
    const recipientNames = selected.value.map(memberLabel).join('、')
    const result = await createShare({ fileId: props.file.id, audience: 'INVITED',
      inviteeIds: selected.value.map((member) => member.id), permission: permission.value,
      expiresAt: deadline.toISOString(), watermark: watermark.value,
      ...(accessCount.value !== '' ? { maxAccessCount: accessCount.value } : {}),
      ...(password.value ? { password: password.value } : {}) })
    url.value = result.url
    recipients.value = recipientNames
    password.value = ''
    status.value = '指定收件人分享已创建。'
  })
}

/** 尝试复制当前链接。浏览器拒绝访问剪贴板时保留文本选区，让用户自行复制。 */
async function copyLink() {
  try { await navigator.clipboard.writeText(url.value); status.value = '分享链接已复制。' }
  catch {
    // 系统拒绝剪贴板访问时，选中完整链接，保留系统复制菜单和键盘操作。
    linkField.value?.focus()
    linkField.value?.select()
    status.value = '请手动复制已选中的链接。'
  }
}
</script>

<template>
  <section id="share-create" class="panel workflow-panel" aria-labelledby="share-create-title" tabindex="-1">
    <h2 id="share-create-title">创建指定收件人分享</h2>
    <RouterLink v-if="showShares" :to="{ name: 'shares' }">管理我的分享</RouterLink>
    <p v-if="!file.previewAvailable && !canDownload">此文件需要下载权限才能发起分享。</p>
    <template v-else-if="!url">
      <form class="inline-form" @submit.prevent="searchMembers">
        <label>搜索收件人<input v-model="query" maxlength="180" placeholder="姓名、成员号或邮箱" /></label>
        <button class="secondary-button" :disabled="busy">搜索成员</button>
      </form>
      <div v-if="policyError" role="alert" class="notice">分享规则暂时无法读取。
        <button type="button" class="secondary-button" @click="loadPolicy">重试分享规则</button>
      </div>
      <div v-if="lookupError" role="alert" class="notice">收件人目录暂时无法读取。
        <button type="button" class="secondary-button" @click="searchMembers">重试收件人目录</button>
      </div>
      <form @submit.prevent="create">
        <fieldset>
          <legend>选择收件人</legend>
          <label v-for="member in members" :key="member.id" class="share-check">
            <input type="checkbox" :checked="selected.some((item) => item.id === member.id)" @change="toggle(member)" />
            {{ memberLabel(member) }}
          </label>
          <p v-if="!lookupError && !members?.length">{{ searching ? '正在查询成员…' : '没有匹配的企业成员。' }}</p>
          <p v-if="selected.length">已选 {{ selected.map(memberLabel).join('、') }}</p>
        </fieldset>
        <label>分享动作
          <select v-model="permission">
            <option v-if="file.previewAvailable" value="PREVIEW">仅预览</option>
            <option v-if="canDownload" value="DOWNLOAD">允许下载</option>
          </select>
        </label>
        <label>分享截止时间（上海时间）<input v-model="expiry" type="datetime-local" :max="maximumExpiry" required /></label>
        <label>最多领取次数<input v-model.number="accessCount" type="number" min="1" max="10000" placeholder="不限次数" /></label>
        <small v-if="accessCount !== ''" class="muted">所有收件人共用次数，成功领取一次计一次。预览和下载不另计。</small>
        <label>分享口令（可选）<input v-model="password" type="password" autocomplete="new-password" minlength="6" maxlength="64" /></label>
        <label v-if="file.previewAvailable" class="share-check"><input v-model="watermark" type="checkbox" />在预览中添加访问者水印</label>
        <p v-if="selected.length" class="muted">将向 {{ selected.length }} 位成员开放{{ permission === 'DOWNLOAD' ? '原件下载' : '在线预览' }}。请核对成员号，邀请与文件授权分别管理。</p>
        <button class="primary-button" :disabled="busy || !limits || searching || !!lookupError || !selected.length">创建分享</button>
      </form>
    </template>
    <p v-if="error" class="notice" role="alert">{{ error }}</p>
    <p v-if="status" class="success-notice" role="status">{{ status }}</p>
    <div v-if="url" class="share-delivery">
      <p>请自行将链接发给{{ recipients }}。离开此页后无法再查看链接。</p>
      <label>一次性显示的分享链接<input ref="linkField" :value="url" readonly /></label>
      <button type="button" class="secondary-button" @click="copyLink">复制分享链接</button>
      <button type="button" class="secondary-button" @click="url = ''; status = ''">创建另一条分享</button>
    </div>
  </section>
</template>

<style scoped>
.share-delivery { display: grid; gap: 10px; overflow-wrap: anywhere; }
.share-delivery button { justify-self: start; }
</style>
