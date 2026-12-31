<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import UploadQueue from './UploadQueue.vue'
import LevelAdvice from './LevelAdvice.vue'
import { below, minimumLevel, requiredAdvice, useLevelCheck } from '../api/levelAdvice'
import type { LevelResult } from '../api/levelAdvice'
import { useRouter } from 'vue-router'
import { api, ApiError, errorMessage, fetchClassificationFixture, requestClassification, securityLevelNames, uploadFile, uploadUnconfirmed } from '../api/workflow'
import type { Capabilities, ClassificationFixture, ClassificationSample, ClassificationSuggestion, SecurityLevel, User } from '../api/workflow'
import { byteCount, memberLabel } from './workflowLabels'
import { useWorkspaceRead } from './workspaceRead'

/**
 * EmployeeFiles 收起面板时保留同目录草稿，切换账号或撤去上传资格时卸载整个面板。
 * 先看 resetFileSelection 如何隔离单件，再看 loadFixture → suggest → adoptSuggestion → upload。
 * 旧样例接口只传内置编号。普通 TXT 由用户主动发起本机检查，和最终上传分开。
 * 批量逐件建议、上传和结果核对交给 UploadQueue。
 */
const props = defineProps<{
  visible: boolean      // 收起面板时让队列在当前请求结束后停下
  personal: boolean     // 从个人目录发起的单件，核对时保持该范围
  parentId?: string | null
  folderName?: string
  checkedName: string  // 父页面已完成核对查询的文件名，用于避免在回执丢失后直接重传
}>()
const emit = defineEmits<{
  sessionExpired: [];           // 通知工作台清理失效会话
  checkUpload: [name: string, personal: boolean];  // 按发起时的范围核对原始文件名
  batchSettled: []              // 请列表回读当前页和汇总，保留队列中的每条回执
  resetCheck: []                // 发起新上传后废弃上一轮核对结果
}>()
const router = useRouter()
const sessionExpired = () => emit('sessionExpired')
const { checkingFile, checkLevel, cancelCheck } = useLevelCheck(sessionExpired)
const advice = shallowRef<LevelResult>()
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
// 下拉框只表达领取意向。模型只能分析已经领取的样例，不能根据文件名推断样例身份。
const loadedFixture = ref<ClassificationFixture>()
const fileInput = ref<HTMLInputElement>()
const suggestion = ref<ClassificationSuggestion>()
const suggestionError = ref('')
const suggesting = ref(false)
const loadingFixture = ref(false)
const uploading = ref(false)
const uploadError = ref('')
// 待核对目标只保存名称和原目录，连续丢失回执也不应覆盖前一项。原件仍只在当前选择中保留。
type UploadTarget = { name: string, parent: string | null, folder: string, personal: boolean }
const unconfirmed = shallowRef<UploadTarget[]>([])
const checkRequested = shallowRef<UploadTarget>()
const atOriginalLocation = (target: UploadTarget) => target.parent === (props.parentId ?? null)
const uncertain = computed(() => unconfirmed.value.find(target => atOriginalLocation(target) && target.name === selected.value?.name))
// 同名也可能在其他目录。必须是本次主动核对的同一条记录，且父页面确实完成了查询。
const checked = computed(() => checkRequested.value === uncertain.value && props.checkedName === uncertain.value?.name)
let pendingFixture: AbortController | undefined
let pendingSuggestion: AbortController | undefined
let pendingUpload: AbortController | undefined
let expiryTimer: number | undefined
let adoptedSuggestionId: string | undefined
let confirmedReference: string | undefined
let active = true
const accept = computed(() => limits.value?.allowedExtensions.map(ext => '.' + ext).join(','))
const mockSuggestionsEnabled = computed(() => limits.value?.classificationDemoAvailable && !limits.value.localClassificationEnabled)
// 只说明内置类别的用途，不能用模型输出猜测内部推理，也不原样回显接口传回的自由文本。
const categoryDescriptions: Record<ClassificationFixture, string> = {
  PUBLIC_NOTICE: '展馆公告面向公众发布。',
  INTERNAL_GUIDE: '工作指引供企业内部员工使用。',
  CONFIDENTIAL_RECORD: '客户业务记录仅供获准成员查阅。',
  RESTRICTED_POLICY: '安全保管说明的查阅范围严格受限。',
}
const category = computed(() => {
  const id = loadedFixture.value || sample.value
  return id && id !== 'UNAVAILABLE' ? categoryDescriptions[id] : ''
})
const fallbackMessage = '暂时无法给出建议，请手动选择文件密级。'
// 上传前需有文件、可用策略和明确的密级确认。指定申请人时还要确认该成员仍在最新目录里。
const canUpload = computed(() => props.visible && !uploading.value && !loadingFixture.value && !!limits.value && !!selected.value &&
  (!uncertain.value || checked.value) && Object.hasOwn(securityLevelNames, securityLevel.value) &&
  !checkingFile.value && !advice.value?.blocked && !below(securityLevel.value, minimumLevel(advice.value)) &&
  confirmed.value && (!applicant.value || people.value?.some(person => person.id === applicant.value)))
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

/** 每次选文件都撤去旧请求和确认，即使同名。已经发出的写入可能成功，待核对的目标单独保留。 */
function resetFileSelection(file?: File) {
  cancelCheck()
  advice.value = undefined
  const previous = pendingFixture
  pendingFixture = undefined
  previous?.abort()
  loadingFixture.value = false
  loadedFixture.value = undefined
  clearSuggestion()
  sample.value = ''
  securityLevel.value = ''
  confirmed.value = false
  uploadError.value = ''
  checkRequested.value = undefined
  selected.value = file
  if (!file && fileInput.value) fileInput.value.value = ''
}

/** 目录名异步加载或改名不改变目标。只有编号变化才作废单件，批次由队列按原目录暂停及恢复。 */
watch(() => props.parentId ?? null, () => {
  if (batch.value) return
  resetFileSelection()
  fixtureChoice.value = ''
  applicant.value = personNotice.value = personSearch.value = ''
  emit('resetCheck')
  void findPeople()
})

// 收起面板保留同目录草稿，检查中的正文不应在用户离开后继续等待。
watch(() => props.visible, visible => { if (!visible) cancelCheck() })

/** 更换待领取的样例后，旧样例不得继续分析或提交。尚未领取时，不影响普通文件的手动选择。 */
function changeFixture() {
  if (loadedFixture.value || pendingFixture) resetFileSelection()
  else suggestionError.value = ''
}

/** 选择本地文件时解除合成样例绑定，普通文件不参加样例模型的自动分析。 */
function onFileChange(event: Event) {
  fixtureChoice.value = ''
  const files = Array.from((event.target as HTMLInputElement).files ?? [])
  resetFileSelection(files.length === 1 ? files[0] : undefined)
  if (files.length > 1) {
    if (unconfirmed.value.some(target => atOriginalLocation(target) && files.some(file => file.name === target.name))) {
      uploadError.value = '本批包含上次结果待核对的文件，请先核对并单独处理该文件。'
      return
    }
    // 单件申请人和建议均不扩散到整批，清单按每个实际文件独立检查。
    applicant.value = personNotice.value = personSearch.value = ''
    sameApplicant.value = false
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
  resetFileSelection()
  void findPeople()
  void nextTick(() => fileInput.value?.focus())
}

/** 每轮上传结束重查配额，不依据浏览器已确认的文件大小推测剩余容量。 */
function batchSettled() {
  emit('batchSettled')
  void loadPolicy()
}

/**
 * 领取与分析是两次独立操作。每次领取都换一个请求对象，用对象身份区分同一样例的多次领取。
 * 取消网络等待不保证旧响应尚未开始解析，因此成功、失败和结束分支都要核对当前请求。
 */
async function loadFixture() {
  const fixture = fixtureChoice.value
  if (!fixture || uploading.value || loadingFixture.value || !limits.value?.localClassificationEnabled) return
  resetFileSelection()
  const controller = pendingFixture = new AbortController()
  loadingFixture.value = true
  const timeout = window.setTimeout(() => controller.abort(), 5000)
  try {
    const result = await fetchClassificationFixture(fixture, controller.signal)
    if (pendingFixture !== controller) return
    // 内置样例限定 UTF-8、非空且不超过 2,048 字节。最终字节绑定仍由上传服务独立复查。
    if (controller.signal.aborted || typeof result?.name !== 'string' || !/^[^\\/\u0000-\u001f\u007f]{1,240}\.txt$/.test(result.name) ||
        typeof result.text !== 'string' || !result.text.trim()) throw new Error('合成样例无效')
    const file = new File([result.text], result.name.replace(/\.txt$/, '-' + crypto.randomUUID().slice(0, 8) + '.txt'), { type: 'text/plain' })
    if (file.size > 2048) throw new Error('合成样例超限')
    selected.value = file
    loadedFixture.value = fixture
  } catch (error) {
    if (pendingFixture !== controller) return
    if (error instanceof ApiError && error.status === 401) sessionExpired()
    else suggestionError.value = '无法载入合成样例，请重试或选择本地文件。'
  } finally {
    window.clearTimeout(timeout)
    if (pendingFixture === controller) {
      pendingFixture = undefined
      loadingFixture.value = false
    }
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
  confirmedReference = undefined
  if (adoptedSuggestionId) {
    securityLevel.value = ''
    confirmed.value = false
    adoptedSuggestionId = undefined
  }
}

onBeforeUnmount(() => {
  active = false
  resetFileSelection()
  pendingUpload?.abort()
})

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

/** 明确选择本机正文检查时去掉模拟编号，结果只能填入本次同一份原件。 */
async function analyzeContent() {
  const file = selected.value
  if (!file || !props.visible || loadedFixture.value || checkingFile.value || uploading.value || !limits.value) return
  clearSuggestion()
  sample.value = ''
  confirmed.value = false
  uploadError.value = ''
  const result = await checkLevel(file)
  if (active && result && props.visible && selected.value === file) advice.value = result
}

function adoptContentLevel(level: SecurityLevel) {
  if (uploading.value || checkingFile.value || advice.value?.level !== level) return
  securityLevel.value = level
  handleLevelChange()
}

/** 员工先确认时使在途建议失效。只保留勾选当时已看到的回执，手动改选也能关联该次参考。 */
function confirmLevel() {
  cancelSuggestion()
  confirmedReference = confirmed.value ? suggestion.value?.requestId : undefined
}

/**
 * API 的泛型只能帮助编译器，不能证明网络返回符合契约。状态与密级必须成对，来源与模式一致。
 * 合法的 UNAVAILABLE 仍有可供审计关联的编号。异常响应整条丢弃，手动上传不会携带残缺编号。
 */
function validSuggestion(result: ClassificationSuggestion, model: boolean) {
  if (!result || result.source !== (model ? 'LOCAL_MODEL' : 'LOCAL_MOCK') ||
      typeof result.requestId !== 'string' || !/^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(result.requestId) ||
      typeof result.reason !== 'string' || !result.reason.trim()) return false
  const level = result.suggestedSecurityLevel
  if (result.status === 'AVAILABLE') {
    if (typeof level !== 'string' || !Object.hasOwn(securityLevelNames, level)) return false
  } else if (result.status !== 'UNAVAILABLE' || level !== null) return false
  if (!model) return result.modelVersion === null && result.expiresAt === null
  if (typeof result.modelVersion !== 'string' || !/^[A-Za-z0-9][\w.-]{0,47}$/.test(result.modelVersion) ||
      typeof result.expiresAt !== 'string') return false
  const remaining = Date.parse(result.expiresAt) - Date.now()
  return remaining > 0 && remaining <= 120_000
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
    if (pendingSuggestion !== controller) return
    if (controller.signal.aborted || !validSuggestion(result, !!fixture)) throw new Error('分级建议响应无效')
    suggestion.value = result
    if (result.expiresAt) expiryTimer = window.setTimeout(expireSuggestion, Math.max(0, Date.parse(result.expiresAt) - Date.now()))
  } catch (error) {
    if (pendingSuggestion !== controller) return
    if (error instanceof ApiError && error.status === 401) sessionExpired()
    else suggestionError.value = fallbackMessage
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
  if (suggestion.value?.status !== 'AVAILABLE' || uploading.value) return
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

/** 只能在原目标触发核对。查询成功且文件名匹配后才能显式重试，查询本身不写文件。 */
function inspectUpload(target: UploadTarget) {
  if (!atOriginalLocation(target) || uploading.value) return
  checkRequested.value = target
  emit('checkUpload', target.name, target.personal)
}

/** 组合文件、最终密级和可选的业务关联。成功后跳转文件详情，无法确认写入时保留原目标供核对。 */
async function upload() {
  if (suggestion.value?.expiresAt && Date.parse(suggestion.value.expiresAt) <= Date.now()) expireSuggestion()
  const file = selected.value
  if (!file || batch.value || !securityLevel.value || !canUpload.value) return
  cancelSuggestion()
  uploading.value = true
  uploadError.value = ''
  if (uncertain.value) unconfirmed.value = unconfirmed.value.filter(item => item !== uncertain.value)
  checkRequested.value = undefined
  emit('resetCheck')
  const target = { name: file.name, parent: props.parentId ?? null, folder: destination.value, personal: props.personal }
  // 与批次使用同一等待上限。超时只能说明浏览器没有可靠回执，不能认定服务端已回滚。
  const controller = pendingUpload = new AbortController()
  const timeout = window.setTimeout(() => controller.abort(), 120_000)
  try {
    // 最终密级与建议编号分开提交，上传者可作出与建议不同的选择。
    const result = await uploadFile({ file, name: file.name, securityLevel: securityLevel.value,
      parentId: target.parent, applicantId: applicant.value, suggestionId: confirmedReference, signal: controller.signal })
    if (!active) return
    if (selected.value !== file || !props.visible) {
      // 用户已离开目标目录或收起面板，回读列表即可，旧回执不得在新目录发起跳转。
      if (selected.value === file) resetFileSelection()
      batchSettled()
      return
    }
    await router.push({ name: 'file', params: { fileId: result.id } })
  } catch (error) {
    if (!active) return
    if (error instanceof ApiError && error.status === 401) return sessionExpired()
    if (uploadUnconfirmed(error)) {
      unconfirmed.value = [...unconfirmed.value, target]
      return
    }
    if (selected.value !== file) return
    if (error instanceof ApiError && error.status === 422 && error.code === 'CLASSIFICATION_REVIEW_REQUIRED') {
      // 写入前核对的较严级别优先。旧确认和演示回执均不能替代对新级别的确认。
      clearSuggestion()
      confirmed.value = false
      advice.value = requiredAdvice(error)
      if (!advice.value) uploadError.value = '所选密级过低，文件未保存。请重新检查后选择更高密级。'
    } else if (error instanceof ApiError && error.code === 'CLASSIFICATION_REFERENCE_INVALID') {
      clearSuggestion()
      confirmed.value = false
      uploadError.value = '这次分级建议已失效，请重新分析或手动确认密级后上传。'
    } else uploadError.value = errorMessage(error)
  } finally {
    window.clearTimeout(timeout)
    pendingUpload = undefined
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
    <label v-show="!batch">选择文件<input ref="fileInput" type="file" multiple :accept="accept" :disabled="uploading"
      :required="!loadedFixture && !batch" @change="onFileChange" /></label>
    <small v-if="!batch && !selected" class="muted">可多选文件，逐件核对密级。</small>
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
      <LevelAdvice v-if="selected && (!loadedFixture || advice?.required) && limits" :file="selected" :result="advice" :selected="securityLevel"
        :disabled="uploading" :busy="!!checkingFile" @analyze="analyzeContent" @cancel="cancelCheck" @adopt="adoptContentLevel" />
      <details v-if="limits?.localClassificationEnabled || mockSuggestionsEnabled" class="suggestion-tools">
        <summary>合成样例与分级建议</summary>
        <fieldset v-if="limits?.localClassificationEnabled">
          <legend>本机模型（仅合成 TXT）</legend>
          <div class="workflow-actions">
            <label>合成 TXT 样例
              <select v-model="fixtureChoice" :disabled="uploading" @change="changeFixture">
                <option value="">选择内置样例</option>
                <option value="PUBLIC_NOTICE">合成展馆公告</option><option value="INTERNAL_GUIDE">合成员工工作指引</option>
                <option value="CONFIDENTIAL_RECORD">合成客户业务记录</option><option value="RESTRICTED_POLICY">合成安全保管说明</option>
              </select>
            </label>
            <button type="button" class="secondary-button" :disabled="uploading || loadingFixture || !fixtureChoice" @click="loadFixture">载入合成 TXT</button>
          </div>
          <p v-if="loadingFixture" role="status">正在载入合成样例，可改选本地文件。</p>
          <div v-else-if="loadedFixture && selected" class="workflow-actions">
            <p>已载入 {{ selected.name }}</p>
            <button type="button" class="secondary-button" :disabled="uploading || loadingFixture || suggesting" @click="suggest">用本机模型分析</button>
          </div>
          <small v-else class="muted">载入样例会替换当前选择。样例模型只接收内置 TXT。</small>
        </fieldset>
        <fieldset v-else-if="selected" :disabled="!!checkingFile || !!advice">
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
          <small class="muted">固定模拟只使用合成场景编号，不读取所选文件。</small>
        </fieldset>
        <p v-else>选择文件后可按合成场景获取模拟建议。</p>
        <p v-if="suggesting" role="status">{{ loadedFixture ? '正在用本机模型分析合成 TXT' : '正在获取本地模拟建议' }}，可继续手动分级。</p>
        <p v-else-if="suggestionError || suggestion?.status === 'UNAVAILABLE'" role="status">{{ suggestionError || fallbackMessage }}</p>
        <div v-else-if="suggestion?.suggestedSecurityLevel" class="workflow-actions suggestion-result">
          <p role="status">
            <strong>建议密级 {{ securityLevelNames[suggestion.suggestedSecurityLevel] }}</strong>
            <small>{{ suggestion.source === 'LOCAL_MODEL' ? '模型 ' + suggestion.modelVersion : '固定模拟' }}</small>
            <span>{{ category }}采用后仍需确认最终密级。</span>
          </p>
          <button type="button" class="secondary-button" :disabled="uploading" @click="adoptSuggestion">采用建议</button>
        </div>
      </details>
      <label>文件密级
        <select v-model="securityLevel" :disabled="uploading || !selected" required @change="handleLevelChange">
          <option value="" disabled>请选择文件密级</option>
          <option v-for="(name, level) in securityLevelNames" :key="level" :value="level" :disabled="below(level, minimumLevel(advice))">{{ name }}</option>
        </select>
      </label>
      <label class="share-check"><input v-model="confirmed" type="checkbox"
        :disabled="uploading || !securityLevel || !!checkingFile || advice?.blocked || below(securityLevel, minimumLevel(advice))"
        required @change="confirmLevel" />我已确认最终密级</label>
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
      <small class="muted">对方可在“我的申请”里提交申请，获准后才能查看内容。上传后不能改申请人。</small>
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
      <template v-for="item in unconfirmed" :key="item.parent + '/' + item.name">
        <p class="notice" role="alert">
          尚未确认「{{ item.folder }}」中「{{ item.name }}」的上传结果。
          {{ atOriginalLocation(item) ? '请先核对是否已保存。' : '请回原目录核对。' }}
        </p>
        <button v-if="atOriginalLocation(item)" type="button" class="secondary-button" :disabled="uploading"
          :aria-label="unconfirmed.length > 1 ? '查看我的文件，' + item.name : undefined" @click="inspectUpload(item)">查看我的文件</button>
      </template>
      <button class="primary-button" :disabled="!canUpload">
        {{ uploading ? '正在上传…' : uncertain ? '核对后重新上传' : '上传' }}
      </button>
    </template>
  </form>
</template>

<style scoped>
.suggestion-tools summary { color: var(--link); cursor: pointer; }
.suggestion-tools > :not(summary) { margin-block-start: 10px; }
.suggestion-tools fieldset, .applicant-controls { display: grid; gap: 10px; min-width: 0; }
.suggestion-tools label, .suggestion-tools p { flex: 1 1 240px; min-width: 0; }
.suggestion-tools p, .notice { overflow-wrap: anywhere; }
.suggestion-result { padding: 10px 12px; background: var(--raised); border-radius: 8px; }
.suggestion-result strong { color: var(--text); margin-inline-end: 10px; }
.suggestion-result span { display: block; }
@media (max-width: 760px) {
  .suggestion-tools button, .suggestion-tools select { min-height: 44px; }
}
</style>

<style scoped>
.usage { display: flex; flex-wrap: wrap; gap: 10px; color: var(--muted); font-size: .85rem; align-items: center; }
.usage meter { width: 130px; max-width: 100%; height: 12px; }
</style>
