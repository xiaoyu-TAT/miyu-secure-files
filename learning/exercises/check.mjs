/**
 * 离线断言入口，仅导入同目录的作答文件或答案，不读取设备信息或连接业务服务。
 * 默认检查所有题，可加 1 至 6 的题号。--answers 只检查参考实现。
 * 未作答和断言失败均返回非零退出状态。待完成单独计数，避免将空白答案误认为通过。
 */
import assert from 'node:assert/strict'

const flags = process.argv.slice(2)
const args = flags.filter(flag => flag !== '--answers')
if (args.length > 1 || args.some(flag => !/^[1-6]$/.test(flag))) {
  console.error('用法  node learning/exercises/check.mjs [--answers] [1-6]')
  process.exit(2)
}
const reference = flags.includes('--answers')
const solution = await import(reference ? './answers.mjs' : './practice.mjs')
const { searchIds, mayView, visiblePage, setFavorite, cleanTags, markRead } = solution

/** 将每一层合成输入冻结，原地修改会立即暴露。 */
function frozen(value) {
  if (value && typeof value === 'object') {
    for (const child of Object.values(value)) frozen(child)
    Object.freeze(value)
  }
  return value
}
const rows = frozen([
  { id: 'a', name: '合成 A_50%.pdf', ownerName: '甲', level: 'PUBLIC' },
  { id: 'b', name: '合成 A1500.pdf', ownerName: '乙', level: 'INTERNAL' },
  { id: 'c', name: '合成通知.txt', ownerName: '合成教研组', level: 'INTERNAL' },
])
const doc = frozen({ id: 'f1', state: 'ACTIVE', ownerId: '甲', applicantId: '乙', name: '合成练习.txt', body: '合成正文' })
const grant = frozen({ fileId: 'f1', subjectId: '乙', revokedAt: null, expiresAt: 100, permissions: ['VIEW'] })
const files = frozen([
  { ...doc, id: 'f0' }, doc, { ...doc, id: 'f2', ownerId: '乙' }, { ...doc, id: 'f3', state: 'TRASHED' },
])
const grants = frozen([grant])
const pairs = frozen([['甲', 'f1'], ['乙', 'f2']])
const tests = []
const test = (number, name, run) => tests.push({ number, name, run })

test(1, '空关键词与原顺序', () => assert.deepEqual(searchIds(rows, '  ', ''), ['a', 'b', 'c']))
test(1, '标点按字面匹配', () => assert.deepEqual(searchIds(rows, ' a_50% ', ''), ['a']))
test(1, '所有者与密级同时匹配', () => assert.deepEqual(searchIds(rows, '教研', 'INTERNAL'), ['c']))
test(1, '密级排除其他命中项', () => assert.deepEqual(searchIds(rows, 'pdf', 'PUBLIC'), ['a']))
test(2, '本人可看有效文件', () => assert.equal(mayView(doc, '甲', [], 100), true))
test(2, '所有者也不能读取无效文件', () => assert.equal(mayView(files[3], '甲', [], 99), false))
test(2, '只有申请资格仍不可看', () => assert.equal(mayView(doc, '乙', [], 99), false))
test(2, '有效直接查看授权', () => assert.equal(mayView(doc, '乙', grants, 99), true))
test(2, '过期与到期边界', () => {
  for (const now of [100, 101]) assert.equal(mayView(doc, '乙', grants, now), false)
})
test(2, '其他人或其他文件的授权', () => {
  assert.equal(mayView(doc, '丙', grants, 99), false)
  assert.equal(mayView(files[0], '乙', grants, 99), false)
})
test(2, '已撤销与缺少查看动作', () => {
  assert.equal(mayView(doc, '乙', [{ ...grant, revokedAt: 0 }], 99), false)
  assert.equal(mayView(doc, '乙', [{ ...grant, permissions: ['DOWNLOAD'] }], 99), false)
})
test(2, '一条失效仍有另一条有效', () => assert.equal(mayView(doc, '乙', [{ ...grant, revokedAt: 10 }, grant], 99), true))
test(3, '先过滤再切页', () => assert.deepEqual(visiblePage(files, '乙', grants, 99, 1, 1), { ids: ['f1'], total: 2 }))
test(3, '第二页保留全量可见数', () => assert.deepEqual(visiblePage(files, '乙', grants, 99, 2, 1), { ids: ['f2'], total: 2 }))
test(3, '到期后原末页消失', () => assert.deepEqual(visiblePage(files, '乙', grants, 100, 2, 1), { ids: [], total: 1 }))
test(3, '非法分页', () => {
  for (const [page, size] of [[0, 1], [1, 101], [1, 0], [1.5, 10], [1, NaN], [1, 1.5], [Infinity, 1]]) {
    assert.throws(() => visiblePage(files, '乙', grants, 99, page, size), RangeError)
  }
})
test(4, '同文件不同人可以分别收藏', () => assert.deepEqual(setFavorite(pairs, '乙', 'f1', true), [...pairs, ['乙', 'f1']]))
test(4, '已收藏时再次设置仍只有一条', () => {
  const next = setFavorite(pairs, '甲', 'f1', true)
  assert.notStrictEqual(next, pairs)
  assert.deepEqual(next, pairs)
})
test(4, '取消只影响本人和目标文件', () => {
  const all = frozen([...pairs, ['乙', 'f1']])
  assert.deepEqual(setFavorite(all, '乙', 'f1', false), pairs)
  assert.deepEqual(setFavorite(pairs, '乙', 'f1', false), pairs)
})
test(5, '保留首次拼写，过滤空白', () => assert.deepEqual(cleanTags(frozen([' 文档 ', '', 'Pdf', 'PDF', '文档', '  '])), ['文档', 'Pdf']))
test(5, '去重后恰好五个', () => assert.deepEqual(cleanTags(['甲', '乙', '甲', '丙', '丁', '戊']), ['甲', '乙', '丙', '丁', '戊']))
test(5, '过多标签', () => assert.throws(() => cleanTags(['甲', '乙', '丙', '丁', '戊', '己']), RangeError))
test(6, '成功事件只带允许字段', () => assert.deepEqual(markRead(doc, '乙', grants, 99), {
  marked: true, event: { action: 'FILE_READ_MARKED', actorId: '乙', fileId: 'f1', outcome: 'SUCCESS' },
}))
test(6, '到期后拒绝并记录', () => assert.deepEqual(markRead(doc, '乙', grants, 100), {
  marked: false, event: { action: 'FILE_READ_MARKED', actorId: '乙', fileId: 'f1', outcome: 'DENIED' },
}))

let passed = 0
let todo = 0
let failed = 0
console.log(reference ? '正在核对参考实现' : '正在核对 practice.mjs')
for (const { number, name, run } of tests) {
  if (args.length && number !== Number(args[0])) continue
  try {
    run()
    passed++
    console.log('通过', number, name)
  } catch (error) {
    if (error.message === '待完成' || error.actual?.message === '待完成') {
      todo++
      console.log('待完成', number, name)
    } else {
      failed++
      console.error('未通过', number, name, error.message)
    }
  }
}
console.log('通过', passed, '待完成', todo, '未通过', failed)
if (failed || todo) process.exitCode = 1
