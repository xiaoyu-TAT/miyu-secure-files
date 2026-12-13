/**
 * 离线练习入口。只在这个文件中写答案。阅读顺序是本文件、check.mjs 的断言、answers.mjs。
 * 在项目根目录运行 node learning/exercises/check.mjs，也可在结尾加题号单独检查。
 * 未作答时保留待完成标记。实现函数时删除该行，返回题目规定的值，所有输入均保持不变。
 */

/** 1. 只在已经可见的 rows 中筛选。关键词去两端空格、忽略大小写，
 * 按文件名或 ownerName 的字面子串匹配。密级非空时必须相等，按原顺序返回编号数组。 */
export function searchIds(rows, keyword, level) {
  throw new Error('待完成')
}

/** 2. 练习已假设会话和功能资格有效。只有 ACTIVE 文件且当前人为所有者，
 * 或该文件有授予此人、未撤销、到期秒数大于 now 且含 VIEW 的授权时，才返回 true。
 * 其他情况返回 false。只有 DOWNLOAD 不够，指定申请人也不代表已有查看权。 */
export function mayView(file, actor, grants, now) {
  throw new Error('待完成')
}

/** 3. 先按第 2 题过滤，再分页，顺序不变。返回 { ids, total }。
 * page 从 1 开始，size 在 1 到 100 之间，均须为安全整数，非法输入抛出 RangeError。
 * 页码超出末页时返回空 ids 并保留真实 total。 */
export function visiblePage(files, actor, grants, now, page, size) {
  throw new Error('待完成')
}

/** 4. 收藏扩展。已知当前人可看该文件，设置其收藏目标状态。
 * pairs 是无重复的 [账号, 文件] 对数组。保留原顺序，新项放末尾，返回新数组。
 * 重复设置同一状态结果相同，不能修改其他人的收藏。 */
export function setFavorite(pairs, actor, fileId, enabled) {
  throw new Error('待完成')
}

/** 5. 标签扩展。去两端空格、丢弃空串、按不区分大小写去重，
 * 每组保留首次出现的拼写和顺序。若最终超过 5 个标签，抛出 RangeError。 */
export function cleanTags(values) {
  throw new Error('待完成')
}

/** 6. 已读标记扩展。返回 { marked, event }。本题只记录本次决定，不写任何存储。
 * 若已满足第 2 题，marked 为 true 且 outcome 为 SUCCESS，否则为 false 和 DENIED。
 * event 严格只含 action、actorId、fileId、outcome，操作代码为 FILE_READ_MARKED。
 * 不复制文件名或正文。这里的事件名仅为练习拟定。 */
export function markRead(file, actor, grants, now) {
  throw new Error('待完成')
}
