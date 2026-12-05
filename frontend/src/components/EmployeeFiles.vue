<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { RouterLink, useRouter } from 'vue-router'
import { api, ApiError, errorMessage, fetchClassificationFixture, requestClassification, securityLevelNames } from '../api/workflow'
import type { AccessRequest, Capabilities, ClassificationFixture, ClassificationSample, ClassificationSuggestion,
  FileView, Page, SecurityLevel, User } from '../api/workflow'

const emit = defineEmits<{ sessionExpired: [] }>()
const router = useRouter()
const files = ref<FileView[]>([])
const requests = ref<AccessRequest[]>([])
const people = ref<User[]>([])
const limits = ref<Capabilities>()
const search = ref('')
const lookup = ref('')
const personSearch = ref('')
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
let pendingSuggestion: AbortController | undefined
let expiryTimer: number | undefined
let adoptedSuggestionId: string | undefined
const applicant = ref('')
const message = ref('')
const busy = ref(false)
const accept = computed(() => limits.value?.allowedExtensions.map((ext) => `.${ext}`).join(','))
const mockSuggestionsEnabled = computed(() => limits.value?.classificationDemoAvailable && !limits.value.localClassificationEnabled)

async function run(action: () => Promise<void>) {
  busy.value = true
  message.value = ''
  try { await action() }
  catch (error) {
    if (error instanceof ApiError && error.status === 401) emit('sessionExpired')
    else message.value = errorMessage(error)
  } finally { busy.value = false }
}

function findFiles() {
  return run(async () => { files.value = (await api<Page<FileView>>(`/files?q=${encodeURIComponent(search.value)}`)).items })
}

function findPeople() {
  return run(async () => {
    people.value = await api<User[]>(`/directory/users?q=${encodeURIComponent(personSearch.value)}`)
    if (!people.value.some((user) => user.id === applicant.value)) applicant.value = ''
  })
}

onMounted(() => run(async () => {
  const [filePage, requestPage, policy, members] = await Promise.all([
    api<Page<FileView>>('/files'), api<Page<AccessRequest>>('/access-requests'),
    api<Capabilities>('/file-capabilities'), api<User[]>('/directory/users'),
  ])
  files.value = filePage.items
  requests.value = requestPage.items
  limits.value = policy
  people.value = members
}))

function onFileChange(event: Event) {
  loadedFixture.value = undefined
  resetFileSelection((event.target as HTMLInputElement).files?.[0])
}

function resetFileSelection(file: File | undefined) {
  clearSuggestion()
  sample.value = ''
  securityLevel.value = ''
  confirmed.value = false
  selected.value = file
}

function loadFixture() {
  const fixture = fixtureChoice.value
  if (!fixture || busy.value) return
  return run(async () => {
    const result = await fetchClassificationFixture(fixture)
    // File 对象严格由项目返回的合成 TXT 创建。普通文件选择不读取文本，也不能触发真实推理。
    const file = new File([result.text], result.name.replace(/\.txt$/, `-${crypto.randomUUID().slice(0, 8)}.txt`),
      { type: 'text/plain' })
    if (fileInput.value) fileInput.value.value = ''
    resetFileSelection(file)
    loadedFixture.value = fixture
  })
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
onBeforeUnmount(clearSuggestion)

function expireSuggestion() {
  clearSuggestion()
  suggestionError.value = '本机模型建议已过期，请重新分析或手动选择文件密级。'
}

function handleLevelChange() {
  // 一旦人工重新选择，过期操作只清理建议，不抹掉这次手动选择。
  adoptedSuggestionId = undefined
  confirmed.value = false
}

async function suggest() {
  const fixture = loadedFixture.value
  if (!selected.value || busy.value ||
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
        (result.status === 'AVAILABLE' && (!result.suggestedSecurityLevel ||
          !Object.hasOwn(securityLevelNames, result.suggestedSecurityLevel))) ||
        (result.status !== 'AVAILABLE' && result.status !== 'UNAVAILABLE') ||
        (fixture && (!result.modelVersion || !Number.isFinite(deadline) || deadline <= Date.now()))) {
      throw new Error('分级建议响应无效')
    }
    // 改选文件、场景或开始上传都会使旧请求作废。结果只更新建议卡片。
    if (pendingSuggestion === controller) {
      suggestion.value = result
      if (deadline) expiryTimer = window.setTimeout(expireSuggestion, Math.max(0, deadline - Date.now()))
    }
  } catch (error) {
    if (pendingSuggestion !== controller) return
    if (error instanceof ApiError && error.status === 401) emit('sessionExpired')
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
  if (suggested && !busy.value) {
    // 采用仅填充选择框，和手动修改一样需要再确认。
    securityLevel.value = suggested
    confirmed.value = false
    adoptedSuggestionId = suggestion.value?.requestId
  }
}

function upload() {
  const fileToUpload = selected.value
  if (suggestion.value?.expiresAt && Date.parse(suggestion.value.expiresAt) <= Date.now()) expireSuggestion()
  if (!fileToUpload || !securityLevel.value || !confirmed.value) return
  cancelSuggestion()
  const data = new FormData()
  data.set('file', fileToUpload)
  data.set('securityLevel', securityLevel.value)
  if (applicant.value) data.set('requestApplicantId', applicant.value)
  if (suggestion.value) data.set('classificationRequestId', suggestion.value.requestId)
  return run(async () => {
    // 真正的上传仍走原有接口，服务端重新核对当前身份、实际文件和最终密级。
    try {
      const file = await api<FileView>('/files', { method: 'POST', body: data })
      selected.value = undefined
      clearSuggestion()
      await router.push({ name: 'file', params: { fileId: file.id } })
    } catch (error) {
      if (error instanceof ApiError && error.code === 'CLASSIFICATION_REFERENCE_INVALID') {
        clearSuggestion()
        confirmed.value = false
      }
      throw error
    }
  })
}

function openFile() {
  const id = lookup.value.trim().match(/(?:^|\/files\/)([0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})\/?$/i)?.[1]
  if (id) void router.push({ name: 'file', params: { fileId: id } })
  else message.value = '请填写文件编号或密屿文件入口。'
}
</script>

<template>
  <header class="page-intro"><h1>文件工作台</h1></header>
  <p v-if="message" class="notice" role="alert">{{ message }}</p>
  <div class="workflow-columns">
    <section class="panel workflow-panel" aria-labelledby="files-title">
      <h2 id="files-title">我的文件与授权</h2>
      <form class="inline-form" @submit.prevent="findFiles">
        <label>搜索文件<input v-model="search" type="search" maxlength="180" /></label>
        <button class="secondary-button" :disabled="busy">搜索</button>
      </form>
      <ul v-if="files.length" class="workflow-list">
        <li v-for="file in files" :key="file.id">
          <RouterLink :to="{ name: 'file', params: { fileId: file.id } }">{{ file.name }}</RouterLink>
          <small>{{ file.owner.name }}</small>
          <RouterLink v-if="file.permissions.includes('SHARE') && file.securityLevel !== 'RESTRICTED'"
            :to="{ name: 'file', params: { fileId: file.id }, hash: '#share-create' }">分享此文件</RouterLink>
        </li>
      </ul>
      <p v-else>{{ busy ? '正在读取文件…' : '没有可查看的文件。' }}</p>
      <form class="inline-form" @submit.prevent="openFile">
        <label>文件入口<input v-model="lookup" placeholder="文件编号或链接" required /></label>
        <button class="secondary-button">打开文件</button>
      </form>
    </section>

    <section class="panel workflow-panel" aria-labelledby="upload-title">
      <h2 id="upload-title">上传文件</h2>
      <p v-if="limits" class="muted">{{ limits.allowedExtensions.map((type) => type.toUpperCase()).join('、') }} · 每件 {{ limits.maxUploadBytes.toLocaleString() }} 字节 · 账号配额 {{ limits.quotaBytes.toLocaleString() }} 字节</p>
      <p v-if="limits?.attachmentOnlyExtensions.length" class="muted">{{ limits.attachmentOnlyExtensions.map((type) => type.toUpperCase()).join('、') }}仅在获准后作为附件下载。</p>
      <form class="inline-form" @submit.prevent="findPeople">
        <label>搜索申请人<input v-model="personSearch" placeholder="姓名或邮箱" /></label>
        <button class="secondary-button" :disabled="busy">查找成员</button>
      </form>
      <form @submit.prevent="upload">
        <label>选择文件<input ref="fileInput" type="file" :accept="accept" :disabled="busy"
          :required="!loadedFixture" @change="onFileChange" /></label>
        <fieldset v-if="limits?.localClassificationEnabled">
          <legend>本机模型（仅合成 TXT）</legend>
          <label>合成 TXT 样例
            <select v-model="fixtureChoice" :disabled="busy">
              <option value="">选择内置样例</option>
              <option value="PUBLIC_NOTICE">合成展馆公告</option>
              <option value="INTERNAL_GUIDE">合成员工工作指引</option>
              <option value="CONFIDENTIAL_RECORD">合成客户业务记录</option>
              <option value="RESTRICTED_POLICY">合成安全保管说明</option>
            </select>
          </label>
          <button type="button" class="secondary-button" :disabled="busy || !fixtureChoice" @click="loadFixture">载入合成 TXT</button>
          <template v-if="loadedFixture && selected">
            <p>已载入 {{ selected.name }}</p>
            <button type="button" class="secondary-button" :disabled="busy || suggesting" @click="suggest">用本机模型分析</button>
          </template>
        </fieldset>
        <fieldset v-if="selected && mockSuggestionsEnabled">
          <legend>文件分级建议（本地模拟）</legend>
          <p class="muted">模拟结果仅由所选合成场景决定。请选择与演示合成文件相符的场景。</p>
          <label>演示场景
            <select v-model="sample" :disabled="busy" @change="clearSuggestion">
              <option value="">选择合成场景</option>
              <option value="PUBLIC_NOTICE">公开公告</option>
              <option value="INTERNAL_GUIDE">内部指南</option>
              <option value="CONFIDENTIAL_RECORD">机密业务记录</option>
              <option value="RESTRICTED_POLICY">高度机密材料</option>
              <option value="UNAVAILABLE">建议暂不可用</option>
            </select>
          </label>
          <button type="button" class="secondary-button" :disabled="busy || suggesting || !sample"
            @click="suggest">获取分级建议</button>
        </fieldset>
        <p v-if="suggesting" role="status">{{ loadedFixture ? '正在用本机模型分析合成 TXT' : '正在获取本地模拟建议' }}，可继续手动分级。</p>
        <p v-else-if="suggestionError || suggestion?.status === 'UNAVAILABLE'" role="status">
          {{ suggestionError || suggestion?.reason }}
        </p>
        <div v-else-if="suggestion?.suggestedSecurityLevel" class="workflow-actions">
          <p role="status">建议密级 {{ securityLevelNames[suggestion.suggestedSecurityLevel] }}。{{ suggestion.reason }}
            <small v-if="suggestion.source === 'LOCAL_MODEL'">模型 {{ suggestion.modelVersion }}</small>
          </p>
          <button type="button" class="secondary-button" :disabled="busy" @click="adoptSuggestion">采用建议</button>
        </div>
        <label>文件密级
          <select v-model="securityLevel" :disabled="busy" required @change="handleLevelChange">
            <option value="" disabled>请选择文件密级</option>
            <option v-for="(name, level) in securityLevelNames" :key="level" :value="level">{{ name }}</option>
          </select>
        </label>
        <label class="share-check">
          <input v-model="confirmed" type="checkbox" :disabled="busy || !securityLevel" required />我已确认最终密级
        </label>
        <label>指定申请人<select v-model="applicant"><option value="">暂不指定</option><option v-for="user in people" :key="user.id" :value="user.id">{{ user.name }}</option></select></label>
        <button class="primary-button" :disabled="busy || !limits || !selected || !securityLevel || !confirmed">上传</button>
      </form>
    </section>
  </div>
  <section class="panel workflow-panel" aria-labelledby="mine-title">
    <h2 id="mine-title">我的申请</h2>
    <ul v-if="requests.length" class="workflow-list">
      <li v-for="request in requests" :key="request.id">
        <RouterLink :to="{ name: 'file', params: { fileId: request.fileId } }">{{ request.fileName ?? '文件申请' }}</RouterLink>
        <small>{{ request.permissions.join(' / ') }} · {{ request.status }} <span v-if="request.grantStatus">· {{ request.grantStatus }}</span></small>
      </li>
    </ul>
    <p v-else>暂无申请。</p>
  </section>
</template>
