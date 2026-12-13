/**
 * 离线参考实现，仅用于合成数据。浏览器或本文件的判断不能替代真实服务端的权限检查。
 * 先阅读筛选与资格判断，再看如何组合成可见列表与已读决定。执行 node learning/exercises/check.mjs --answers。
 */

/** 字面匹配保留百分号、下划线等输入的原意。空字符串能匹配任意文件名。 */
export function searchIds(rows, keyword, level) {
  const term = keyword.trim().toLowerCase()
  return rows.filter(row => (!level || row.level === level) &&
    [row.name, row.ownerName].some(value => value.toLowerCase().includes(term)))
    .map(row => row.id)
}

/** 先排除不可用文件。只检查本人的有效直接授权，不从指定申请人或分享邀请推导权限。 */
export function mayView(file, actor, grants, now) {
  if (file.state !== 'ACTIVE') return false
  return file.ownerId === actor || grants.some(grant =>
    grant.fileId === file.id && grant.subjectId === actor && grant.revokedAt === null &&
    grant.expiresAt > now && grant.permissions.includes('VIEW'))
}

/** 筛选完成后才能知道真正的总数。切片返回当前页，total 仍然对应完整的可见集合。 */
export function visiblePage(files, actor, grants, now, page, size) {
  if (!Number.isSafeInteger(page) || page < 1 || !Number.isSafeInteger(size) || size < 1 || size > 100) {
    throw new RangeError('分页参数无效')
  }
  const visible = files.filter(file => mayView(file, actor, grants, now))
  const start = (page - 1) * size
  return { ids: visible.slice(start, start + size).map(file => file.id), total: visible.length }
}

/** 按账号与文件组合定位。设置目标值可承受重复调用，直接反转则会将相同请求相互抵消。 */
export function setFavorite(pairs, actor, fileId, enabled) {
  const matches = ([owner, id]) => owner === actor && id === fileId
  if (!enabled) return pairs.filter(pair => !matches(pair))
  return pairs.some(matches) ? [...pairs] : [...pairs, [actor, fileId]]
}

/** 用比较键去重，保留首次原始拼写。数量检查放在去重后。 */
export function cleanTags(values) {
  const distinct = new Map()
  for (const raw of values) {
    const value = raw.trim()
    const key = value.toLowerCase()
    if (key && !distinct.has(key)) distinct.set(key, value)
  }
  if (distinct.size > 5) throw new RangeError('标签过多')
  return [...distinct.values()]
}

/** 显式构造教学事件，避免将文件对象的其他字段带入输出。 */
export function markRead(file, actor, grants, now) {
  const marked = mayView(file, actor, grants, now)
  const event = {
    action: 'FILE_READ_MARKED',
    actorId: actor,
    fileId: file.id,
    outcome: marked ? 'SUCCESS' : 'DENIED',
  }
  return { marked, event }
}
