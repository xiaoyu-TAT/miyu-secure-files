<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { api, ApiError, errorMessage, updateJson } from '../api/workflow'

/** 校园资料维护页。通过服务端同步资料、发布指定版本或调整阅读成员，会话失效由上层统一处理。 */
const emit = defineEmits<{ sessionExpired: [] }>()
type Status = 'DRAFT' | 'PUBLISHED' | 'REMOVED'
type DocumentRow = {
  id: string;         // 资料的稳定编号，换版后仍指向同一条目
  versionId: string;  // 当前版本编号，发布与移出操作须精确匹配
  revision: number;   // 展示给维护人员的版次
  status: Status;     // 草稿、已发布或已移出检索
  title: string;      // 资料标题
  topic: string       // 所属专题，供当前目录筛选
}

type Catalog = {
  documents: DocumentRow[];             // 允许管理的资料及其当前版本
  // 账号的阅读资格与资料发布状态分开控制。
  members: Array<{
    id: string;      // 账号编号
    name: string;    // 成员显示名
    memberCode: string; // 显示给管理员核对的稳定成员号
    active: boolean; // 是否加入当前范围
    useEnabled: boolean; // 角色并集给予知识库使用权
    menuVisible: boolean; // 角色勾选的入口，缺少阅读范围时仍显示权限说明
    canRead: boolean // 本次查询时的有效阅读能力
  }>
}

/** 同步结果分项计数，重复导入同一份资料不必新增版本。 */
type Imported = {
  added: number;     // 本次新建的资料数
  changed: number;   // 已有资料中产生新版的数量
  unchanged: number  // 内容未变化的资料数
}

const base = '/knowledge-bases/hutb-public/management'
const catalog = ref<Catalog>()
const view = ref<'documents' | 'members'>('documents')
const topic = ref('')
const state = ref<Status | ''>('')
const confirmingMember = ref<string>()
const request = new AbortController()
const busy = ref(false)
const message = ref('')
const failure = ref('')
const topics = computed(() => [...new Set(catalog.value?.documents.map((entry) => entry.topic))].sort())
// 仅筛选服务端已授权返回的清单；切换视图和筛选条件均不提交发布或成员变更。
const visible = computed(() => catalog.value?.documents.filter(entry =>
  (!topic.value || entry.topic === topic.value) && (!state.value || entry.status === state.value)) ?? [])
const states: Record<Status, string> = { DRAFT: '待发布', PUBLISHED: '已发布', REMOVED: '已移出' }

/** 可选执行一次修改，再重新读取完整目录。失败时撤下旧清单，避免继续操作无法核对的版本。 */
async function perform(change?: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  message.value = ''
  failure.value = ''
  try {
    if (change) await change()
    catalog.value = await api<Catalog>(base, { signal: request.signal })
    if (topic.value && !topics.value.includes(topic.value)) topic.value = ''
  } catch (error) {
    if (request.signal.aborted) return
    catalog.value = undefined
    if (error instanceof ApiError && error.status === 401) emit('sessionExpired')
    else failure.value = errorMessage(error)
  } finally {
    busy.value = false
  }
}

/** 让服务端按既有清单同步资料，展示新增、换版和未变化的数量。 */
async function synchronize() {
  await perform(async () => {
    // 服务端使用预配置目录。管理界面不提交文件路径，避免把普通文件入口当作语料源。
    const result = await api<Imported>(base + '/import', { method: 'POST' })
    message.value = '同步完成。新增 ' + result.added + '，换版 ' + result.changed + '，未变 ' + result.unchanged + '。'
  })
}

/** 按当前资料状态尝试发布或移出检索，提交目标版本编号，由服务端确认该版本仍有效。 */
async function setStatus(entry: DocumentRow) {
  const published = entry.status !== 'PUBLISHED'
  await perform(async () => {
    // 提交当前看到的版本，避免旧管理页面把未审阅的更新直接发布。
    await updateJson(base + '/sources/' + entry.id + '/versions/' + entry.versionId, { published })
    message.value = '《' + entry.title + '》第 ' + entry.revision + ' 版' + (published ? '已发布。' : '已从检索移出。')
  })
}

/** 翻转指定账号的阅读资格，成功后收起确认提示并刷新成员列表。 */
async function setMember(account: Catalog['members'][number]) {
  await perform(async () => {
    await updateJson(base + '/members/' + account.id, { enabled: !account.active })
    confirmingMember.value = undefined
    message.value = account.name + ' · ' + account.memberCode + (account.active ? ' 已移出阅读范围。' : ' 已加入阅读范围。')
  })
}

onMounted(() => perform())
onBeforeUnmount(() => request.abort())
</script>

<template>
  <section class="panel workflow-panel" aria-label="资料与成员管理">
    <h2>资料与成员管理</h2>
    <div role="group" aria-label="管理内容" class="workflow-actions management-nav">
      <button type="button" class="secondary-button" :aria-pressed="view === 'documents'"
        @click="view = 'documents'; confirmingMember = undefined">资料</button>
      <button type="button" class="secondary-button" :aria-pressed="view === 'members'"
        @click="view = 'members'">阅读成员</button>
    </div>
    <p v-if="message" role="status">{{ message }}</p>
    <p v-if="failure" class="notice" role="alert">{{ failure }}
      <button type="button" class="secondary-button" :disabled="busy" @click="perform()">重新读取清单</button>
    </p>
    <p v-else-if="busy && !catalog" role="status">正在读取管理清单…</p>
    <template v-if="catalog && view === 'documents'">
      <div class="workflow-actions">
        <label>资料分类
          <select v-model="topic">
            <option value="">全部分类</option>
            <option v-for="item in topics" :key="item">{{ item }}</option>
          </select>
        </label>
        <label>发布状态
          <select v-model="state">
            <option value="">全部状态</option>
            <option v-for="(label, value) in states" :key="value" :value="value">{{ label }}</option>
          </select>
        </label>
        <button type="button" class="secondary-button" :disabled="busy" @click="synchronize">同步桌面语料</button>
      </div>
      <ul class="workflow-list" aria-label="校园资料">
        <li v-for="entry in visible" :key="entry.id">
          <div><strong>{{ entry.title }}</strong><br><small>{{ entry.topic }} · 第 {{ entry.revision }} 版 · {{ states[entry.status] }}</small></div>
          <button class="secondary-button" type="button" :disabled="busy" @click="setStatus(entry)">
            {{ entry.status === 'PUBLISHED' ? '移出检索' : '发布此版' }}
          </button>
        </li>
      </ul>
      <p v-if="!visible.length" class="muted">{{ catalog.documents.length ? '没有符合筛选条件的资料。' : '暂无资料。' }}</p>
    </template>
    <template v-if="catalog && view === 'members'">
      <p class="muted">账号还需具备知识库使用权限才能阅读。这里仅调整校园资料范围，侧栏入口由角色设置控制。</p>
      <ul class="workflow-list" aria-label="阅读成员">
        <li v-for="account in catalog.members" :key="account.id">
          <div class="member-state">
            <strong>{{ account.name }} · {{ account.memberCode }}</strong>
            <span>{{ account.active ? '已加入阅读范围' : '未加入阅读范围' }} · {{ account.canRead ? '当前可阅读' : '当前不可阅读' }}</span>
            <small>{{ account.useEnabled ? '使用权限已启用' : '缺少使用权限' }} · {{ account.menuVisible ? '角色已配置侧栏入口' : '角色未配置侧栏入口' }}</small>
          </div>
          <button class="secondary-button" type="button" :disabled="busy" @click="confirmingMember = account.id">
            {{ account.active ? '移出阅读范围' : '加入阅读范围' }}
          </button>
          <div v-if="confirmingMember === account.id" class="member-confirm">
            <p>将 {{ account.name }} · {{ account.memberCode }} {{ account.active ? '移出' : '加入' }}校园资料阅读范围？</p>
            <small v-if="!account.active && !account.useEnabled">加入后仍需启用知识库使用权限。</small>
            <div class="workflow-actions">
              <button class="secondary-button" type="button" :disabled="busy" @click="confirmingMember = undefined">取消</button>
              <button class="secondary-button" type="button" :disabled="busy" @click="setMember(account)">确认{{ account.active ? '移出' : '加入' }}</button>
            </div>
          </div>
        </li>
      </ul>
      <p v-if="!catalog.members.length" class="muted">暂无阅读成员。</p>
    </template>
  </section>
</template>

<style scoped>
.management-nav button[aria-pressed='true'] { border-color: var(--link); color: var(--link); }
.member-state { display: grid; gap: 4px; overflow-wrap: anywhere; }
.member-confirm { display: grid; gap: 6px; width: 100%; overflow-wrap: anywhere; }
</style>
