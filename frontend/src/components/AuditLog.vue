<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { api, ApiError, errorMessage, securityLevelNames } from '../api/workflow'
import type { Audit, Page } from '../api/workflow'
import { actionLabels, auditObjectName, auditSearchIds, outcomeLabels, reasonLabels } from './auditLabels'

// 审计页只负责呈现和检索已有事件。编号保留给追踪使用，列表优先展示操作和涉及的业务对象。
const emit = defineEmits<{ sessionExpired: [] }>()
const query = ref('')
const entries = ref<Audit[]>([])
const message = ref('')
const loading = ref(false)
const classificationLabels = { AVAILABLE: '建议可用', UNAVAILABLE: '建议不可用', NOT_REQUESTED: '未关联建议' }
const auditTime = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'medium',
})

/** 问答请求处理成功时可能没有答复。直接写出问答结果，方便区分正常查无依据与拒绝或失败。 */
function isCompletedQuestion(entry: Audit) {
  return entry.action === 'KNOWLEDGE_QUESTION' && entry.outcome === 'SUCCESS' &&
    entry.reasonCode != null && Object.hasOwn(reasonLabels, entry.reasonCode)
}

async function find() {
  loading.value = true
  message.value = ''
  entries.value = []
  try {
    // 使用追踪号、文件、申请、分享或 ACL 的业务编号检索，链接和凭证不会出现在记录中。
    entries.value = (await api<Page<Audit>>(`/audit-events?size=50&q=${encodeURIComponent(query.value.trim())}`)).items
  } catch (error) {
    if (error instanceof ApiError && error.status === 401) emit('sessionExpired')
    else message.value = errorMessage(error)
  } finally { loading.value = false }
}
onMounted(find)
</script>

<template>
  <header class="page-intro"><h1>审计工作台</h1></header>
  <section class="panel workflow-panel" aria-labelledby="audit-title">
    <h2 id="audit-title">审计记录</h2>
    <form class="inline-form" @submit.prevent="find">
      <label>检索审计记录<input v-model="query" type="search" maxlength="180" placeholder="文件名、操作者或追踪编号" /></label>
      <button class="secondary-button" :disabled="loading">检索</button>
    </form>
    <p v-if="message" class="notice" role="alert">{{ message }}</p>
    <div v-if="entries.length" class="table-scroll">
      <table class="audit-table">
        <thead><tr><th scope="col">操作</th><th scope="col">操作者</th><th scope="col">处理结果</th><th scope="col">涉及对象</th></tr></thead>
        <tbody>
          <tr v-for="entry in entries" :key="entry.id">
            <td>
              {{ actionLabels[entry.action] ?? '其他操作' }}
              <small><time :datetime="entry.occurredAt">{{ auditTime.format(new Date(entry.occurredAt)) }}</time></small>
            </td>
            <td>{{ entry.actorName ?? '—' }}</td>
            <td>
              <template v-if="entry.reasonCode && isCompletedQuestion(entry)">{{ reasonLabels[entry.reasonCode] }}</template>
              <template v-else>
                {{ outcomeLabels[entry.outcome] ?? '其他结果' }}
                <small v-if="entry.reasonCode">{{ reasonLabels[entry.reasonCode] ?? '原因见追踪详情' }}</small>
              </template>
              <small v-if="entry.classificationStatus">{{ classificationLabels[entry.classificationStatus] }}</small>
              <small v-if="entry.confirmedSecurityLevel">确认密级 · {{ securityLevelNames[entry.confirmedSecurityLevel] }}</small>
            </td>
            <td class="audit-object">
              <span v-if="auditObjectName(entry)">{{ auditObjectName(entry) }}</span>
              <small v-if="entry.action === 'KNOWLEDGE_QUESTION' && entry.knowledgeSources.length">
                引用了 {{ entry.knowledgeSources.length }} 份资料
              </small>
              <details>
                <summary>查看追踪详情</summary>
                <dl class="audit-details">
                  <template v-for="[label, id] in auditSearchIds(entry)" :key="label">
                    <div v-if="id"><dt>{{ label }}</dt><dd><code>{{ id }}</code></dd></div>
                  </template>
                  <div v-if="entry.knowledgeScope"><dt>知识库编号</dt><dd><code>{{ entry.knowledgeScope }}</code></dd></div>
                  <template v-for="(source, index) in entry.knowledgeSources" :key="source.versionId">
                    <div><dt>资料 {{ index + 1 }} 编号</dt><dd><code>{{ source.fileId }}</code></dd></div>
                    <div><dt>资料 {{ index + 1 }} 版本编号</dt><dd><code>{{ source.versionId }}</code></dd></div>
                  </template>
                  <div><dt>操作代码</dt><dd><code>{{ entry.action }}</code></dd></div>
                  <div><dt>结果代码</dt><dd><code>{{ entry.outcome }}</code></dd></div>
                  <div v-if="entry.reasonCode"><dt>原因代码</dt><dd><code>{{ entry.reasonCode }}</code></dd></div>
                </dl>
              </details>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <p v-else-if="!message" role="status">{{ loading ? '正在检索…' : '未找到审计记录。' }}</p>
  </section>
</template>

<style scoped>
.audit-table {
  min-width: 34rem;
  table-layout: fixed;
}

.audit-table th:nth-child(1),
.audit-table th:nth-child(3) { width: 26%; }
.audit-table th:nth-child(2) { width: 16%; }
.audit-object { overflow-wrap: anywhere; }
.audit-object details { margin-block: 3px; }

.audit-object summary {
  width: fit-content;
  color: var(--muted);
  cursor: pointer;
  font-size: 0.875rem;
}

.audit-object summary:hover,
.audit-object summary:focus-visible { color: inherit; }

.audit-details {
  margin: 8px 0 0;
  padding: 8px 10px;
  border: 1px solid var(--border);
  border-radius: 8px;
  font-size: 0.8rem;
}

.audit-details > div + div { margin-top: 6px; }
.audit-details dt { color: var(--muted); }
.audit-details dd { margin: 2px 0 0; }
</style>
