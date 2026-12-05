<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { api, ApiError, errorMessage, submitJson } from '../api/workflow'
import type { AccessRequest, Page } from '../api/workflow'

const emit = defineEmits<{ sessionExpired: [] }>()
const props = defineProps<{ accountId: string }>()
const items = ref<AccessRequest[]>([])
const reasons = ref<Record<string, string>>({})
const message = ref('')
const busy = ref(false)

async function run(action: () => Promise<void>) {
  busy.value = true
  message.value = ''
  try { await action() }
  catch (error) {
    if (error instanceof ApiError && error.status === 401) emit('sessionExpired')
    else message.value = errorMessage(error)
  } finally { busy.value = false }
}

async function load() {
  items.value = (await api<Page<AccessRequest>>('/access-requests?scope=REVIEW&status=PENDING')).items
}
onMounted(() => run(load))

function decide(id: string, decision: 'APPROVE' | 'REJECT') {
  return run(async () => {
    // 默认期限取服务端规则。驳回理由仅发往审批接口，不进入页面的审计反馈。
    await submitJson(`/access-requests/${id}/decisions`, decision === 'APPROVE' ? { decision } : { decision, reason: reasons.value[id] })
    await load()
    message.value = decision === 'APPROVE' ? '申请已批准。' : '申请已驳回。'
  })
}
</script>

<template>
  <header class="page-intro"><h1>审批工作台</h1></header>
  <section class="panel workflow-panel" aria-labelledby="review-title">
    <div class="workflow-actions"><h2 id="review-title">待审申请</h2><button class="secondary-button" :disabled="busy" @click="run(load)">刷新队列</button></div>
    <p v-if="message" class="notice" role="status">{{ message }}</p>
    <ul v-if="items.length" class="review-list">
      <li v-for="item in items" :key="item.id">
        <h3>{{ item.fileName ?? '不可用文件' }}</h3>
        <p>{{ item.applicant.name }} · {{ item.permissions.join(' / ') }} · {{ item.reason }}</p>
        <p v-if="item.applicant.id === props.accountId">本人申请由其他管理员处理。</p>
        <div v-else class="workflow-actions">
          <button class="primary-button" :disabled="busy" @click="decide(item.id, 'APPROVE')">批准</button>
          <label>驳回理由<input v-model="reasons[item.id]" maxlength="500" /></label>
          <button class="secondary-button" :disabled="busy || !reasons[item.id]?.trim()" @click="decide(item.id, 'REJECT')">驳回</button>
        </div>
      </li>
    </ul>
    <p v-else>{{ busy ? '正在查询…' : '暂无待审申请。' }}</p>
  </section>
</template>
