<script setup lang="ts">
import { computed } from 'vue'
import { below, minimumLevel, unsupported } from '../api/levelAdvice'
import type { LevelResult } from '../api/levelAdvice'
import { securityLevelNames } from '../api/workflow'
import type { SecurityLevel } from '../api/workflow'

/**
 * 首传、清单和换版共用的建议区。父级负责请求与选择的绑定，本组件只展示已校验的依据。
 * 主动采用只填入密级，不会同时确认或上传。恢复旧版时只使用服务器核对出的最低密级。
 */
const props = defineProps<{
  file?: File
  selected?: SecurityLevel | ''
  result?: LevelResult
  busy?: boolean
  disabled?: boolean
  compact?: boolean
  current?: SecurityLevel
}>()
defineEmits<{ analyze: []; cancel: []; adopt: [level: SecurityLevel] }>()
const hint = computed(() => props.file && unsupported(props.file))
const actionName = (name: string) => props.compact ? props.file?.name + '，' + name : name
const canAdopt = computed(() => below(props.selected, props.result?.level) && !below(props.result?.level, props.current))
// 只比较同一份回执中的两个结果，不读取下拉框或前一份文件，避免把员工选择误作模型输出。
const preview = computed(() => props.result?.researchPreview)
const comparison = computed(() => {
  const level = props.result?.level
  const suggestion = preview.value?.level
  if (!suggestion) return ''
  if (!level) return '千问建议仅供参考，请手动确认密级。'
  if (level === suggestion) return '两项建议一致。模型结果仅供参考，请核对后确认密级。'
  return below(suggestion, level)
    ? '千问建议较低，仅供参考。仍须满足系统的最低密级要求。'
    : '千问建议较高，仅供参考。请核对内容后确认密级。'
})
</script>

<template>
  <div v-if="file || result" class="level-advice" :class="{ compact }">
    <template v-if="busy">
      <span role="status">正在本机检查，文件尚未保存。</span>
      <button type="button" class="secondary-button" @click="$emit('cancel')">取消检查</button>
    </template>
    <template v-else-if="result && (result.level || preview)">
      <div class="advice-body" :class="{ comparing: preview }" :role="result.required ? 'alert' : 'status'">
        <div class="outcome">
          <small v-if="preview">系统建议</small>
          <template v-if="result.level">
            <strong><template v-if="!preview">{{ result.required ? '最低密级' : '建议密级' }} · </template>{{ securityLevelNames[result.level] }}</strong>
            <small v-if="result.basis">{{ result.basis }}
              <template v-if="result.qwen"> · 本机千问建议，请核对</template>
              <template v-else-if="result.score != null"> · 模型相似度 {{ result.score }}/100</template>
              <template v-else> · 规则匹配</template>
            </small>
            <details v-if="result.score != null">
              <summary>分数说明</summary>
              <small>本机模型 content-v1 比较正文与合成样本的相似程度。分数不能代表判断正确的概率。</small>
            </details>
            <small v-if="below(result.level, current)">换版沿用当前密级或更高密级。</small>
            <small v-if="result.qwen && selected && canAdopt && !below(selected, minimumLevel(result))">可保留所选密级，保存时服务器会独立复核。</small>
            <small v-else-if="result.required || (selected && canAdopt)" class="level-warning">如需调低，请先保存，再到文件详情申请降级。</small>
          </template>
          <template v-else>
            <strong>未判断</strong>
            <small>{{ result.message }}</small>
          </template>
        </div>
        <div v-if="preview" class="outcome preview">
          <small class="source">本机千问 · 第二轮微调</small>
          <strong>{{ preview.level ? securityLevelNames[preview.level] : '未判断' }}</strong>
          <small>{{ preview.basis }}</small>
        </div>
        <small v-if="comparison" class="comparison">{{ comparison }}</small>
      </div>
      <button v-if="result.level && canAdopt" type="button" class="secondary-button" :disabled="disabled"
        :aria-label="actionName('选用' + securityLevelNames[result.level])" @click="$emit('adopt', result.level)">
        选用{{ securityLevelNames[result.level] }}
      </button>
      <button v-if="preview && (!preview.level || !result.level)" type="button" class="secondary-button"
        :aria-label="actionName('重新检查')" :disabled="disabled" @click="$emit('analyze')">重新检查</button>
    </template>
    <small v-else-if="hint" class="muted">{{ hint }}</small>
    <template v-else>
      <button type="button" :class="compact || result ? 'secondary-button' : 'primary-button'" :disabled="disabled"
        :aria-label="actionName(result ? '重新检查' : '检查并建议密级')" @click="$emit('analyze')">
        {{ result ? '重新检查' : '检查并建议密级' }}
      </button>
      <small v-if="result?.message" :role="result.blocked ? 'alert' : 'status'" :class="{ 'level-warning': result.blocked }">{{ result.message }}</small>
      <small v-else-if="!compact" class="muted">检查会把文件发往本机服务器，确认{{ current ? '新版' : '上传' }}后才保存。也可手动选级。</small>
    </template>
  </div>
</template>

<style scoped>
.level-advice { display: flex; gap: 10px 14px; flex-wrap: wrap; align-items: center; min-width: 0; overflow-wrap: anywhere; }
.level-advice:not(.compact) { padding: 12px; border: 1px solid var(--border); border-radius: 10px; }
.advice-body { flex: 1 1 180px; min-width: 0; display: grid; }
.outcome { display: grid; align-content: start; min-width: 0; gap: 5px; }
/* 上传清单、换版窗口与窄屏宽度不一，按建议区实际可用宽度决定并排或上下阅读。 */
.advice-body.comparing { flex-basis: 100%; display: flex; flex-wrap: wrap; gap: 8px; }
.comparing .outcome { flex: 1 1 170px; padding: 10px 12px; background: var(--field); border-radius: 8px; }
.comparing .outcome strong { font-size: 1.08rem; }
.comparing .preview { background: var(--accent-bg, var(--raised)); }
.level-advice .preview .source { color: var(--accent, var(--link)); font-weight: 600; }
.comparing .comparison { flex-basis: 100%; }
.level-advice small { color: var(--muted); font-size: .83rem; line-height: 1.55; }
.level-advice > small { flex: 1 1 190px; }
.level-advice .level-warning { color: var(--amber); }
.level-advice summary { font-size: .82rem; color: var(--link); cursor: pointer; }
.level-advice.compact button { min-height: 32px; font-size: .84rem; }
@media (max-width: 760px) {
  .level-advice button, .level-advice.compact button { min-height: 44px; }
}
</style>
