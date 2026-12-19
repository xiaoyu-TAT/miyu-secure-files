<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'
import UploadQueue from './UploadQueue.vue'
import { useRouter } from 'vue-router'
import { api, ApiError, errorMessage, fetchClassificationFixture, requestClassification, securityLevelNames, uploadFile, uploadUnconfirmed } from '../api/workflow'
import type { Capabilities, ClassificationFixture, ClassificationSample, ClassificationSuggestion, SecurityLevel, User } from '../api/workflow'
import { byteCount, memberLabel } from './workflowLabels'
import { useWorkspaceRead } from './workspaceRead'

/** 上传面板保留本次选择。目录、策略和建议分别读取；只有上传按钮会把文件发送给正式上传接口。 */
const props = defineProps<{
  visible: boolean      // 收起面板时让队列在当前请求结束后停下
  parentId?: string | null
  folderName?: string
  checkedName: string  // 父页面已完成核对查询的文件名，用于避免在回执丢失后直接重传
}>()
const emit = defineEmits<{
  sessionExpired: [];           // 通知工作台清理失效会话
  checkUpload: [name: string];  // 把待核对的文件名交给本人上传列表
  batchSettled: []              // 请列表回读当前页和汇总，保留队列中的每条回执
  resetCheck: []                // 发起新上传后废弃上一轮核对结果
}>()
const router = useRouter()
const sessionExpired = () => emit('sessionExpired')
const { data: limits, busy: loadingPolicy, error: policyError, read: readPolicy } = useWorkspaceRead<Capabilities>(sessionExpired)
const { data: people, busy: loadingPeople, error: peopleError, read: readPeople } = useWorkspaceRead<User[]>(sessionExpired)
const personSearch = ref('')
const applicant = ref('')
const personNotice = ref('')
// 目录和所选文件只在当前会话内存保留。切换列表后不得把未发送的文件放入另一个目录。
const batch = shallowRef<{ files: File[], parent: string | null, folder: string }>()
const sameApplicant = ref(false)
const candidate = computed(() => people.value?.find(person => person.id === applicant.value))
const destination = computed(() => props.parentId ? props.folderName || '当前文件夹' : '我的空间')
const selected = ref<File>()
const securityLevel = ref<SecurityLevel | ''>('')
const confirmed = ref(false)
const sample = ref<ClassificationSample | ''>('')
const fixtureChoice = ref<ClassificationFixture | ''>('')
// 选择框中的样例与已经领取的文件可能不同，建议只能绑定实际载入的那一个。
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
// 上传前需有文件、可用策略和明确的密级确认。指定申请人时还要确认该成员仍在最新目录里。
const canUpload = computed(() => !uploading.value && !loadingFixture.value && !!limits.value && !!selected.value &&
  !!securityLevel.value && confirmed.value && (!applicant.value || people.value?.some(person => person.id === applicant.value)))
const decimalMB = (bytes: number) => (bytes / 1_000_000).toLocaleString('zh-CN', { maximumFractionDigits: 6 }) + ' MB'

/** 读取当前服务端的上传限制和分级模式，读失败时保留重试入口。 */
function loadPolicy() {
  return readPolicy(signal => api<Capabilities>('/file-capabilities', { signal }))
}

/** 按输入词查找可申请访问的账号。目录发生变化时保留明确提示，让上传人重新确认人选。 */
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

/** 切换文件时清空与原文件关联的建议、密级确认和未确认回执，避免沿用上一份资料的决定。 */
function resetFileSelection(file: File | undefined) {
  clearSuggestion()
  sample.value = ''
  securityLevel.value = ''
  confirmed.value = false
  uploadError.value = ''
  uncertain.value = false
  selected.value = file
}

/** 选择本地文件时解除合成样例绑定，普通文件不参加样例模型的自动分析。 */
function onFileChange(event: Event) {
  loadedFixture.value = undefined
  const files = Array.from((event.target as HTMLInputElement).files ?? [])
  resetFileSelection(files.length === 1 ? files[0] : undefined)
  if (files.length > 1) {
    // 不让单文件的申请人或建议扩散到一整批文件。多选仅提供人工定级。
    applicant.value = personNotice.value = personSearch.value = ''
    sameApplicant.value = false
    fixtureChoice.value = ''
    emit('resetCheck')
    batch.value = { files, parent: props.parentId ?? null, folder: destination.value }
    void findPeople()
  }
}

/** 已入库项继续在原目录保留。清空仅释放本地选择和临时回执。 */
function clearBatch() {
  if (uploading.value) return
  batch.value = undefined
  applicant.value = personNotice.value = personSearch.value = ''
  sameApplicant.value = false
  resetFileSelection(undefined)
  if (fileInput.value) fileInput.value.value = ''
  void findPeople()
  void nextTick(() => fileInput.value?.focus())
}

/** 每轮上传结束重查配额，不依据浏览器已确认的文件大小推测剩余容量。 */
function batchSettled() {
  emit('batchSettled')
  void loadPolicy()
}

/** 按预设编号领取合成文本并生成待上传文件。加载失败时允许改选本地文件。 */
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

/** 先解除请求与当前表单的关联，再发出取消信号，迟到的结果或错误就无法写回。 */
function cancelSuggestion() {
  const request = pendingSuggestion
  pendingSuggestion = undefined
  request?.abort()
  suggesting.value = false
}

/** 取消在途建议和到期计时器。只有采用过建议才同时清除密级，保留手动选择。 */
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

/** 到期后撤下建议，提示用户重新分析或自行确认密级。 */
function expireSuggestion() {
  clearSuggestion()
  suggestionError.value = '本机模型建议已过期，请重新分析或手动选择文件密级。'
}

/** 手动调整密级后重新确认，过期的建议不能清除用户另选的密级。 */
function handleLevelChange() {
  adoptedSuggestionId = undefined
  confirmed.value = false
}

/** 仅按当前可用模式发送样例或场景编号，核验回执后启动有效期计时，失败时保留手选途径。 */
async function suggest() {
  const fixture = loadedFixture.value
  if (!selected.value || uploading.value || loadingFixture.value ||
      (fixture ? !limits.value?.localClassificationEnabled : !sample.value || !mockSuggestionsEnabled.value)) return
  const selection = fixture ? { fixtureId: fixture } : { sample: sample.value as ClassificationSample }
  clearSuggestion()
  const controller = new AbortController()
  pendingSuggestion = controller
  suggesting.value = true
  // 本机模型处理合成文本需要更长时间。超时取消后仍允许手动选择密级。
  const timeout = window.setTimeout(() => controller.abort(), fixture ? 10000 : 5000)
  try {
    const result = await requestClassification(selection, controller.signal)
    const deadline = result.expiresAt ? Date.parse(result.expiresAt) : 0
    // 只接收与所选模式一致的结果。模型模式还要有有效版本和未来的截止时间，避免上传一条无效关联。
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

/** 填入尚未过期的建议值，但仍要求用户独立确认。记录来源以便换样例时清理。 */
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

/** 组合文件、最终密级和可选的业务关联。成功后跳转文件详情，无法确认写入时保留选择供核对。 */
async function upload() {
  if (suggestion.value?.expiresAt && Date.parse(suggestion.value.expiresAt) <= Date.now()) expireSuggestion()
  const file = selected.value
  if (!file || batch.value || !securityLevel.value || !canUpload.value || (uncertain.value && props.checkedName !== file.name)) return
  cancelSuggestion()
  uploading.value = true
  uploadError.value = ''
  uncertain.value = false
  emit('resetCheck')
  try {
    // 最终密级与建议编号分开提交，上传者可作出与建议不同的选择。
    const result = await uploadFile({ file, name: file.name, securityLevel: securityLevel.value,
      parentId: props.parentId, applicantId: applicant.value, suggestionId: suggestion.value?.requestId })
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
    uncertain.value = uploadUnconfirmed(error)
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
    <label v-show="!batch">选择文件<input ref="fileInput" type="file" multiple :accept="accept" :disabled="uploading || loadingFixture"
      :required="!loadedFixture && !batch" @change="onFileChange" /></label>
    <small v-if="!batch" class="muted">可多选。多份文件按顺序上传，密级可分别设置。</small>
    <template v-if="limits">
      <p>保存到 <strong>{{ batch?.folder ?? destination }}</strong></p>
      <p class="muted">{{ limits.allowedExtensions.map(type => type.toUpperCase()).join('、') }} · 单个文件上限 {{ decimalMB(limits.maxUploadBytes) }} · 账号配额 {{ decimalMB(limits.quotaBytes) }}</p>
      <div v-if="limits.usedBytes != null && limits.remainingBytes != null" class="usage">
        <meter min="0" :value="limits.usedBytes" :max="limits.quotaBytes" aria-label="存储用量" />
        <span>已用 {{ byteCount(limits.usedBytes) }}，还可用 {{ byteCount(limits.remainingBytes) }}。包括保留的历史版本和回收站文件。</span>
      </div>
      <p v-if="limits.attachmentOnlyExtensions.length" class="muted">{{ limits.attachmentOnlyExtensions.map(type => type.toUpperCase()).join('、') }}仅在获准后作为附件下载。</p>
    </template>
    <template v-if="!batch">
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
    </template>
    <label v-if="batch" class="share-check">
      <input v-model="sameApplicant" type="checkbox" :disabled="uploading" @change="applicant = personNotice = ''" />为本次待上传文件指定同一位申请人
    </label>
    <fieldset v-if="!batch || sameApplicant" class="applicant-controls">
      <legend>{{ batch ? '本次待上传文件的申请人' : '允许一名成员申请访问（可选）' }}</legend>
      <div class="inline-form">
        <label>搜索申请人<input v-model="personSearch" placeholder="姓名、成员号或邮箱" :disabled="uploading" @keydown.enter.prevent="findPeople" /></label>
        <button type="button" class="secondary-button" :disabled="uploading" @click="findPeople">查找成员</button>
      </div>
      <p v-if="loadingPeople" role="status">正在查找成员…</p>
      <div v-else-if="peopleError">
        <p class="notice" role="alert">无法读取成员目录。可暂不指定，或重新查找。</p>
        <button type="button" class="secondary-button" :disabled="uploading" @click="findPeople">重试成员目录</button>
      </div>
      <p v-else-if="people && !people.length" role="status">没有匹配的成员。</p>
      <p v-if="personNotice" role="status">{{ personNotice }}</p>
      <small class="muted">指定后，对方可申请访问。上传完成后请把申请入口交给对方。未指定时无法事后补选。</small>
      <label for="designated-applicant">指定申请人</label>
      <select id="designated-applicant" v-model="applicant" :disabled="uploading" @change="personNotice = ''">
        <option value="">{{ batch ? '请核对并选择成员' : '暂不指定' }}</option>
        <option v-if="applicant && !people?.some(person => person.id === applicant)" :value="applicant" disabled>原选择待核实</option>
        <option v-for="user in people" :key="user.id" :value="user.id">{{ memberLabel(user) }}</option>
      </select>
    </fieldset>
    <UploadQueue v-if="batch" :files="batch.files" :parent-id="batch.parent" :visible="visible"
      :same-place="batch.parent === (parentId ?? null)" :limits="limits" :designate="sameApplicant" :applicant="candidate"
      @sending="uploading = $event" @settled="batchSettled" @clear="clearBatch" @session-expired="sessionExpired" />
    <template v-else>
      <p v-if="uploadError" class="notice" role="alert">{{ uploadError }}</p>
      <button v-if="uncertain && selected" type="button" class="secondary-button" @click="emit('checkUpload', selected.name)">查看我的文件</button>
      <button class="primary-button" :disabled="!canUpload || (uncertain && checkedName !== selected?.name)">
        {{ uploading ? '正在上传…' : uncertain ? '核对后重新上传' : '上传' }}
      </button>
    </template>
  </form>
</template>

<style scoped>
.suggestion-tools summary { color: var(--link); cursor: pointer; }
.suggestion-tools > :not(summary) { margin-block-start: 10px; }
.suggestion-tools fieldset, .applicant-controls { display: grid; gap: 10px; min-width: 0; }
</style>

<style scoped>
.usage { display: flex; flex-wrap: wrap; gap: 10px; color: var(--muted); font-size: .85rem; align-items: center; }
.usage meter { width: 130px; max-width: 100%; height: 12px; }
</style>
