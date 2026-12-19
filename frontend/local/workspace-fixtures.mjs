/** 为隔离浏览器提供完整分布。传入的是当前身份可见的全部模拟记录，不以第一页推算总数。 */
export function workspaceTotals(scope, rows) {
  const files = scope === 'FILES'
  const keys = files ? ['PUBLIC','INTERNAL','CONFIDENTIAL','RESTRICTED'] : ['PENDING','APPROVED','REJECTED','WITHDRAWN','CLOSED']
  const counts = Object.fromEntries(keys.map(key => [key, rows.filter(item => (files ? item.securityLevel : item.status) === key).length]))
  return { scope, total: rows.length, counts }
}
