<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import { api, ApiError, errorMessage, submitJson } from '../api/workflow'
import type { AccessRequest, Capabilities, Page } from '../api/workflow'
import PaginationControls from './PaginationControls.vue'
import { displayTime, permissionText, requestStateText } from './workflowLabels'

// 审批队列使用独立页码。末页被处理完时，根据服务器总数回到仍有记录的一页。
const emit = defineEmits<{ sessionExpired: [] }>()
const props = defineProps<{ accountId: string }>()
const size = 20
const page = ref(1)
const total = ref(0)
const items = ref<AccessRequest[]>([])
const rejecting = ref('')
const reason = ref('')
const message = ref('')
const loadError = ref('')
const busy = ref(false)
const loading = ref(true)
const days = ref<number>()
const receipt = ref<AccessRequest>()
const previouslyDecided = ref(false)
let active = true
onUnmounted(() => { active = false })

function handle(error: unknown, fallback: (text: string) => void) {
  if (!active) return
  if (error instanceof ApiError && error.status === 401) emit('sessionExpired')
  else fallback(errorMessage(error))
}

async function load(at = page.value) {
  loading.value = true
  loadError.value = ''
  try {
    const result = await api<Page<AccessRequest>>(`/access-requests?scope=REVIEW&status=PENDING&page=${at}&size=${size}`)
    if (!active) return
    const last = Math.max(1, Math.ceil(result.total / size))
    if (at > last) { await load(last); return }
    items.value = result.items
    total.value = result.total
    page.value = result.page
    if (!items.value.some(item => item.id === rejecting.value)) startReject('')
  } catch (error) { handle(error, text => { loadError.value = text }) }
  finally { if (active) loading.value = false }
}

onMounted(() => {
  void load()
  // 旧实例可缺少此能力，只展示服务器默认期限。分享期限属于另一项业务。
  void api<Capabilities>('/file-capabilities').then(result => {
    if (active) days.value = result.approvalDefaultDays
  }).catch(error => handle(error, () => {}))
})

function startReject(id: string) {
  rejecting.value = id
  reason.value = ''
}

/** 仅在返回 REQUEST_DECIDED 时回读同一笔决定。保留已提交的回执，即使刷新队列失败也可核对。 */
async function decide(item: AccessRequest, decision: 'APPROVE' | 'REJECT') {
  if (busy.value || loading.value || item.applicant.id === props.accountId) return
  busy.value = true
  message.value = ''
  try {
    let final: AccessRequest
    let already = false
    try {
      final = await submitJson<AccessRequest>(`/access-requests/${item.id}/decisions`,
        decision === 'APPROVE' ? { decision } : { decision, reason: reason.value.trim() })
    } catch (error) {
      if (!(error instanceof ApiError && error.code === 'REQUEST_DECIDED')) throw error
      already = true
      final = await api<AccessRequest>(`/access-requests/${item.id}`)
    }
    if (!active) return
    receipt.value = final
    previouslyDecided.value = already
    startReject('')
    await load()
  } catch (error) { handle(error, text => { message.value = text }) }
  finally { if (active) busy.value = false }
}
</script>

<template>
  <header class="page-intro"><h1>审批工作台</h1></header>
  <section class="panel workflow-panel" aria-labelledby="review-title">
    <div class="workflow-actions"><h2 id="review-title">待审申请</h2>
      <button class="secondary-button" :disabled="busy || loading" @click="load()">刷新队列</button>
    </div>
    <div v-if="receipt" class="success-notice" role="status">
      {{ previouslyDecided ? '这笔申请此前已处理。' : '已处理申请。' }}{{ receipt.applicant.name }} · {{ receipt.fileName ?? '文件' }} · {{ permissionText(receipt.permissions) }} · {{ requestStateText(receipt.status) }}
      <details><summary>核对处理结果</summary>
        <p>申请编号 {{ receipt.id }}</p>
        <p v-if="receipt.decidedBy">审批人 {{ receipt.decidedBy.name }}</p>
        <p v-if="receipt.decidedAt">决定时间 {{ displayTime(receipt.decidedAt) }}</p>
        <p v-if="receipt.expiresAt">授权截止 {{ displayTime(receipt.expiresAt) }}</p>
        <p v-if="receipt.decisionReason">驳回理由 {{ receipt.decisionReason }}</p>
      </details>
    </div>
    <p v-if="message" class="notice" role="alert">{{ message }}</p>
    <p v-if="loadError" class="notice" role="alert">队列读取失败。{{ loadError }}
      <button class="secondary-button" @click="load()">重试</button>
    </p>
    <template v-else>
      <p v-if="loading" role="status">正在读取待审申请…</p>
      <ul v-if="items.length" class="review-list">
        <li v-for="item in items" :key="item.id">
          <h3>{{ item.fileName ?? '文件' }}</h3>
          <p>{{ item.applicant.name }}申请{{ permissionText(item.permissions) }} <time v-if="item.createdAt" :datetime="item.createdAt">· {{ displayTime(item.createdAt) }}</time></p>
          <p>申请理由 · {{ item.reason }}</p>
          <details><summary>核对申请编号与文件编号</summary>
            <p>申请编号 {{ item.id }}</p><p>文件编号 {{ item.fileId }}</p>
          </details>
          <p v-if="item.applicant.id === props.accountId">本人申请由其他管理员处理。</p>
          <div v-else class="workflow-actions">
            <template v-if="rejecting === item.id">
              <label>驳回理由<input v-model="reason" maxlength="500" /></label>
              <button class="secondary-button" :disabled="busy || loading || !reason.trim()" @click="decide(item, 'REJECT')">确认驳回</button>
              <button class="secondary-button" :disabled="busy" @click="startReject('')">取消</button>
            </template>
            <template v-else>
              <span v-if="!days">按服务端默认期限授权</span>
              <button class="primary-button" :disabled="busy || loading" @click="decide(item, 'APPROVE')">{{ days ? `批准 ${days} 天` : '批准' }}</button>
              <button class="secondary-button" :disabled="busy || loading" @click="startReject(item.id)">驳回</button>
            </template>
          </div>
        </li>
      </ul>
      <p v-else-if="!loading">暂无待审申请。</p>
      <PaginationControls v-if="!loading || total" :page="page" :size="size" :total="total" :busy="busy || loading" @change="load" />
    </template>
  </section>
</template>
