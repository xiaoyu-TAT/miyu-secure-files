<script setup lang="ts">
/** 申请与审批看到相同的接收方、处理目的和撤回限制，不能只写“开启智能功能”。 */
</script>

<template>
  <div class="processing-scope">
    <p><strong>批准后，外部服务能看到什么？</strong></p>
    <ul>
      <li>批准后，系统会把这个版本的文字分段发给硅基流动，用来查找意思相近的内容。短文件可能只有一段。</li>
      <li>有权查看的人主动选择云端辅助时，硅基流动还会收到问题。DeepSeek 会根据问题和最多 8 段相关摘录选出原句。</li>
    </ul>
    <p>原件留在本机。系统会在发送前检查并遮盖可识别的敏感信息，仍可能漏掉。停止处理后不再发送，已经发出的内容无法收回。</p>
    <p>本次仅限这个版本，不会让其他人获得文件权限。</p>
  </div>
</template>

<style scoped>
.processing-scope { display: grid; gap: .55rem; line-height: 1.65; overflow-wrap: anywhere; }
.processing-scope :is(p, ul) { margin: 0; }
.processing-scope ul { padding-inline-start: 1.35em; }
.processing-scope li + li { margin-block-start: .3rem; }
</style>
