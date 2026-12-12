<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { api, ApiError, errorMessage, fetchClassificationFixture, requestClassification, securityLevelNames } from '../api/workflow'
import type { Capabilities, ClassificationFixture, ClassificationSample, ClassificationSuggestion, FileView, SecurityLevel, User } from '../api/workflow'
import { useWorkspaceRead } from './workspaceRead'

/** 上传面板保留本次选择。目录、策略和建议分别读取；只有上传按钮会把文件发送给正式上传接口。 */
const props = defineProps<{ checkedName: string }>()
const emit = defineEmits<{ sessionExpired: []; checkUpload: [name: string]; resetCheck: [] }>()
const router = useRouter()
const sessionExpired = () => emit('sessionExpired')
const { data: limits, busy: loadingPolicy, error: policyError, read: readPolicy } = useWorkspaceRead<Capabilities>(sessionExpired)
const { data: people, busy: loadingPeople, error: peopleError, read: readPeople } = useWorkspaceRead<User[]>(sessionExpired)
const personSearch = ref('')
const applicant = ref('')
const personNotice = ref('')
const selected = ref<File>()
const securityLevel = ref<SecurityLevel | ''>('')
const confirmed = ref(false)
const sample = ref<ClassificationSample | ''>('')
const fixtureChoice = ref<ClassificationFixture | ''>('')
const loadedFixture = ref<ClassificationFixture>()
const fileInput = ref<HTMLInputElement>()
const suggestion = ref<ClassificationSuggestion>()
const suggestionError = ref('')
const suggesting = ref(false)
const loadingFixture = ref(false)
const uploading = ref(false)
const uploadError = ref('')
const uncertain = ref(false)
let pendingSuggestion: AbortController | undefined
let expiryTimer: number | undefined
let adoptedSuggestionId: string | undefined
let active = true
const accept = computed(() => limits.value?.allowedExtensions.map(ext => '.' + ext).join(','))
const mockSuggestionsEnabled = computed(() => limits.value?.classificationDemoAvailable && !limits.value.localClassificationEnabled)
const canUpload = computed(() => !uploading.value && !loadingFixture.value && !!limits.value && !!selected.value &&
  !!securityLevel.value && confirmed.value && (!applicant.value || people.value?.some(person => person.id === applicant.value)))
const decimalMB = (bytes: number) => (bytes / 1_000_000).toLocaleString('zh-CN', { maximumFractionDigits: 6 }) + ' MB'

function loadPolicy() {
  return readPolicy(signal => api<Capabilities>('/file-capabilities', { signal }))
}

async function findPeople() {
  const term = personSearch.value.trim()
  // 申请人目录按当前角色的申请能力过滤，分享时使用的收件人目录有独立规则。
  const members = await readPeople(signal => api<User[]>('/directory/users?purpose=REQUEST_APPLICANT&q=' + encodeURIComponent(term), { signal }))
  if (members && applicant.value && !members.some(user => user.id === applicant.value)) {
    // 目录变化后不能沿用失效人选。保持当前选择受阻，交由上传者改选或明确取消。
    personNotice.value = '当前结果中没有已选成员，请改选或选择暂不指定。'
  }
}

onMounted(() => { void loadPolicy(); void findPeople() })

function resetFileSelection(file: File | undefined) {
  clearSuggestion()
  sample.value = ''
  securityLevel.value = ''
  confirmed.value = false
  uploadError.value = ''
  uncertain.value = false
  selected.value = file
}

function onFileChange(event: Event) {
  loadedFixture.value = undefined
  resetFileSelection((event.target as HTMLInputElement).files?.[0])
}

async function loadFixture() {
  const fixture = fixtureChoice.value
  if (!fixture || uploading.value || loadingFixture.value) return
  loadingFixture.value = true
  try {
    const result = await fetchClassificationFixture(fixture)
    if (!active) return
    // 只为服务端内置的合成 TXT 生成 File；普通上传不会读取文本用于模型建议。
    const file = new File([result.text], result.name.replace(/\.txt$/, '-' + crypto.randomUUID().slice(0, 8) + '.txt'), { type: 'text/plain' })
    if (fileInput.value) fileInput.value.value = ''
    resetFileSelection(file)
    loadedFixture.value = fixture
  } catch (error) {
    if (!active) return
    if (error instanceof ApiError && error.status === 401) sessionExpired()
    else suggestionError.value = '无法载入合成样例，请重试或选择本地文件。'
  } finally {
    if (active) loadingFixture.value = false
  }
}

function cancelSuggestion() {
  const request = pendingSuggestion
  pendingSuggestion = undefined
  request?.abort()
  suggesting.value = false
}

function clearSuggestion() {
  cancelSuggestion()
  window.clearTimeout(expiryTimer)
  expiryTimer = undefined
  suggestion.value = undefined
  suggestionError.value = ''
  if (adoptedSuggestionId) {
    securityLevel.value = ''
    confirmed.value = false
    adoptedSuggestionId = undefined
  }
}

onBeforeUnmount(() => { active = false; clearSuggestion() })

function expireSuggestion() {
  clearSuggestion()
  suggestionError.value = '本机模型建议已过期，请重新分析或手动选择文件密级。'
}

function handleLevelChange() {
  // 手动调整密级后重新确认，过期的建议不能清除用户另选的密级。
  adoptedSuggestionId = undefined
  confirmed.value = false
}

async function suggest() {
  const fixture = loadedFixture.value
  if (!selected.value || uploading.value || loadingFixture.value ||
      (fixture ? !limits.value?.localClassificationEnabled : !sample.value || !mockSuggestionsEnabled.value)) return
  const selection = fixture ? { fixtureId: fixture } : { sample: sample.value as ClassificationSample }
  clearSuggestion()
  const controller = new AbortController()
  pendingSuggestion = controller
  suggesting.value = true
  const timeout = window.setTimeout(() => controller.abort(), fixture ? 10000 : 5000)
  try {
    const result = await requestClassification(selection, controller.signal)
    const deadline = result.expiresAt ? Date.parse(result.expiresAt) : 0
    if (result.source !== (fixture ? 'LOCAL_MODEL' : 'LOCAL_MOCK') || !result.requestId ||
        (result.status === 'AVAILABLE' && (!result.suggestedSecurityLevel || !Object.hasOwn(securityLevelNames, result.suggestedSecurityLevel))) ||
        (result.status !== 'AVAILABLE' && result.status !== 'UNAVAILABLE') ||
        (fixture && (!result.modelVersion || !Number.isFinite(deadline) || deadline <= Date.now()))) {
      throw new Error('分级建议响应无效')
    }
    if (pendingSuggestion !== controller) return
    suggestion.value = result
    if (deadline) expiryTimer = window.setTimeout(expireSuggestion, Math.max(0, deadline - Date.now()))
  } catch (error) {
    if (pendingSuggestion !== controller) return
    if (error instanceof ApiError && error.status === 401) sessionExpired()
    else suggestionError.value = '暂时无法给出建议，请手动选择文件密级。'
  } finally {
    window.clearTimeout(timeout)
    if (pendingSuggestion === controller) {
      pendingSuggestion = undefined
      suggesting.value = false
    }
  }
}

function adoptSuggestion() {
  if (suggestion.value?.expiresAt && Date.parse(suggestion.value.expiresAt) <= Date.now()) {
    expireSuggestion()
    return
  }
  const suggested = suggestion.value?.suggestedSecurityLevel
  if (suggested) {
    securityLevel.value = suggested
    confirmed.value = false
    adoptedSuggestionId = suggestion.value?.requestId
  }
}

async function upload() {
  if (suggestion.value?.expiresAt && Date.parse(suggestion.value.expiresAt) <= Date.now()) expireSuggestion()
  const file = selected.value
  if (!file || !canUpload.value || (uncertain.value && props.checkedName !== file.name)) return
  cancelSuggestion()
  const data = new FormData()
  data.set('file', file)
  data.set('securityLevel', securityLevel.value)
  if (applicant.value) data.set('requestApplicantId', applicant.value)
  if (suggestion.value) data.set('classificationRequestId', suggestion.value.requestId)
  uploading.value = true
  uploadError.value = ''
  uncertain.value = false
  emit('resetCheck')
  try {
    const result = await api<FileView>('/files', { method: 'POST', body: data })
    if (!active) return
    await router.push({ name: 'file', params: { fileId: result.id } })
  } catch (error) {
    if (!active) return
    if (error instanceof ApiError && error.status === 401) return sessionExpired()
    if (error instanceof ApiError && error.code === 'CLASSIFICATION_REFERENCE_INVALID') {
      clearSuggestion()
      confirmed.value = false
    }
    // 5xx、连接中断或无效回执可能出现在提交之后。保留 File 等输入，让用户按文件名读回后决定。
    uncertain.value = !(error instanceof ApiError) || error.status >= 500 || error.status === 408
    uploadError.value = uncertain.value ? '尚未确认上传结果。请先在文件列表核对是否已保存。' : errorMessage(error)
  } finally {
    if (active) uploading.value = false
  }
}
</script>

<template>
  <p v-if="loadingPolicy" role="status">正在读取上传要求…</p>
  <div v-else-if="policyError">
    <p class="notice" role="alert">无法读取上传要求，请重试后再上传。</p>
    <button class="secondary-button" @click="loadPolicy">重试上传要求</button>
  </div>
  <form @submit.prevent="upload">
    <label>选择文件<input ref="fileInput" type="file" :accept="accept" :disabled="uploading || loadingFixture"
      :required="!loadedFixture" @change="onFileChange" /></label>
    <template v-if="limits">
      <p class="muted">{{ limits.allowedExtensions.map(type => type.toUpperCase()).join('、') }} · 单个文件上限 {{ decimalMB(limits.maxUploadBytes) }} · 账号配额 {{ decimalMB(limits.quotaBytes) }}</p>
      <p v-if="limits.attachmentOnlyExtensions.length" class="muted">{{ limits.attachmentOnlyExtensions.map(type => type.toUpperCase()).join('、') }}仅在获准后作为附件下载。</p>
    </template>
    <details v-if="limits?.localClassificationEnabled || mockSuggestionsEnabled" class="suggestion-tools">
      <summary>合成样例与分级建议</summary>
      <fieldset v-if="limits?.localClassificationEnabled">
        <legend>本机模型（仅合成 TXT）</legend>
        <label>合成 TXT 样例
          <select v-model="fixtureChoice" :disabled="uploading || loadingFixture">
            <option value="">选择内置样例</option>
            <option value="PUBLIC_NOTICE">合成展馆公告</option><option value="INTERNAL_GUIDE">合成员工工作指引</option>
            <option value="CONFIDENTIAL_RECORD">合成客户业务记录</option><option value="RESTRICTED_POLICY">合成安全保管说明</option>
          </select>
        </label>
        <button type="button" class="secondary-button" :disabled="uploading || loadingFixture || !fixtureChoice" @click="loadFixture">载入合成 TXT</button>
        <template v-if="loadedFixture && selected">
          <p>已载入 {{ selected.name }}</p>
          <button type="button" class="secondary-button" :disabled="uploading || loadingFixture || suggesting" @click="suggest">用本机模型分析</button>
        </template>
      </fieldset>
      <fieldset v-else-if="selected">
        <legend>文件分级建议（本地模拟）</legend>
        <label>演示场景
          <select v-model="sample" :disabled="uploading" @change="clearSuggestion">
            <option value="">选择合成场景</option>
            <option value="PUBLIC_NOTICE">公开公告</option><option value="INTERNAL_GUIDE">内部指南</option>
            <option value="CONFIDENTIAL_RECORD">机密业务记录</option><option value="RESTRICTED_POLICY">高度机密材料</option>
            <option value="UNAVAILABLE">建议暂不可用</option>
          </select>
        </label>
        <button type="button" class="secondary-button" :disabled="uploading || suggesting || !sample" @click="suggest">获取分级建议</button>
      </fieldset>
      <p v-else>选择文件后可按合成场景获取模拟建议。</p>
      <p v-if="suggesting" role="status">{{ loadedFixture ? '正在用本机模型分析合成 TXT' : '正在获取本地模拟建议' }}，可继续手动分级。</p>
      <p v-else-if="suggestionError || suggestion?.status === 'UNAVAILABLE'" role="status">{{ suggestionError || suggestion?.reason }}</p>
      <div v-else-if="suggestion?.suggestedSecurityLevel" class="workflow-actions">
        <p role="status">建议密级 {{ securityLevelNames[suggestion.suggestedSecurityLevel] }}。{{ suggestion.reason }}
          <small v-if="suggestion.source === 'LOCAL_MODEL'">模型 {{ suggestion.modelVersion }}</small>
        </p>
        <button type="button" class="secondary-button" :disabled="uploading" @click="adoptSuggestion">采用建议</button>
      </div>
    </details>
    <label>文件密级
      <select v-model="securityLevel" :disabled="uploading" required @change="handleLevelChange">
        <option value="" disabled>请选择文件密级</option>
        <option v-for="(name, level) in securityLevelNames" :key="level" :value="level">{{ name }}</option>
      </select>
    </label>
    <label class="share-check"><input v-model="confirmed" type="checkbox" :disabled="uploading || !securityLevel" required />我已确认最终密级</label>
    <fieldset class="applicant-controls">
      <legend>允许一名成员申请访问（可选）</legend>
      <div class="inline-form">
        <label>搜索申请人<input v-model="personSearch" placeholder="姓名或邮箱" :disabled="uploading" @keydown.enter.prevent="findPeople" /></label>
        <button type="button" class="secondary-button" :disabled="uploading" @click="findPeople">查找成员</button>
      </div>
      <p v-if="loadingPeople" role="status">正在查找成员…</p>
      <div v-else-if="peopleError">
        <p class="notice" role="alert">无法读取成员目录。可暂不指定，或重新查找。</p>
        <button type="button" class="secondary-button" :disabled="uploading" @click="findPeople">重试成员目录</button>
      </div>
      <p v-else-if="people && !people.length" role="status">没有匹配的成员。</p>
      <p v-if="personNotice" role="status">{{ personNotice }}</p>
      <label for="designated-applicant">指定申请人</label>
      <select id="designated-applicant" v-model="applicant" :disabled="uploading" @change="personNotice = ''">
        <option value="">暂不指定</option>
        <option v-if="applicant && !people?.some(person => person.id === applicant)" :value="applicant" disabled>原选择待核实</option>
        <option v-for="user in people" :key="user.id" :value="user.id">{{ user.name }}</option>
      </select>
    </fieldset>
    <p v-if="uploadError" class="notice" role="alert">{{ uploadError }}</p>
    <button v-if="uncertain && selected" type="button" class="secondary-button" @click="emit('checkUpload', selected.name)">查看我的文件</button>
    <button class="primary-button" :disabled="!canUpload || (uncertain && checkedName !== selected?.name)">
      {{ uploading ? '正在上传…' : uncertain ? '核对后重新上传' : '上传' }}
    </button>
  </form>
</template>

<style scoped>
.suggestion-tools summary { color: var(--link); cursor: pointer; }
.suggestion-tools > :not(summary) { margin-block-start: 10px; }
.suggestion-tools fieldset, .applicant-controls { display: grid; gap: 10px; min-width: 0; }
</style>
