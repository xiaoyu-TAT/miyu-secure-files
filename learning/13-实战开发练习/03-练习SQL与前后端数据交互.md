# 练习 SQL 与前后端数据交互

沿用上一组拟定的密级汇总功能。这两题分别训练如何保证数据库只统计允许的记录，以及如何把一份机器可读的结果稳定地显示给人。SQL 仅作阅读与推演，不连接本机数据库。

## 第 5 题　写出不会重复计数的 SQL

**需求**　按当前账号可见的有效文件计数。同一文件若有两条有效查看授权，仍然只算一次。仅有申请资格、已撤销授权和恰好到期的授权都不能增加数量。

**提示**　先读 [V1 中的文件与授权表](../../backend/src/main/resources/db/migration/V1__create_file_access_foundation.sql#L51)，再看 [FileRepository.FILE_FROM](../../backend/src/main/java/com/miyu/backend/repository/FileRepository.java#L40)。现有实现按文件汇总不同动作。练习只关心是否存在有效查看权，可以从文件表出发写 `EXISTS`。

**参考实现**　下列查询使用命名占位符表示由服务端绑定的参数。`actor` 取自已验证身份，`now` 为服务端统一取得的 UTC 观察时刻。功能权限检查在进入查询前完成。

```sql
SELECT f.security_level, COUNT(*) AS file_count
FROM file_entries f
WHERE f.state = 'ACTIVE' AND f.kind = 'FILE'
  AND (
    f.owner_id = :actor OR EXISTS (
      SELECT 1 FROM file_acl a
      WHERE a.file_id = f.id AND a.subject_id = :actor
        AND a.revoked_at IS NULL AND a.expires_at > :now
        AND JSON_CONTAINS(a.permissions, JSON_QUOTE('VIEW'))
    )
  )
GROUP BY f.security_level
```

外层每个文件只出现一次。内层只回答存在与否。某个密级没有命中时分组不会产生该行，需要在服务层补零。练习特意限制 `kind = 'FILE'`，若后续项目支持目录，先确认目录是否也应计入统计，再决定如何与列表总数对照。

**验收**　假定现在为 100 秒，以下各行是相互独立的合成文件。

| 文件 | 关系 | 预期计数 |
| --- | --- | --- |
| 甲 | 本人所有、有效 | 1 |
| 乙 | 他人所有，两份查看权分别到 110 和 120 秒 | 1 |
| 丙 | 他人所有，唯一授权到 100 秒 | 0 |
| 丁 | 他人所有，仅被指定为申请人 | 0 |
| 戊 | 已移出有效状态，本人为所有者 | 0 |

**常见错误**　普通连接后直接计数会把乙算两次。把 `>` 写成 `>=` 则让丙多活一个边界时刻。先完成[离线题 2 和 3](../exercises/practice.mjs)，可以用同一套数据验证可见性和分页。

## 第 6 题　让分布图接收新响应

**需求**　把练习接口返回的对象转换为图表需要的数字数组。无论 JSON 属性顺序如何，结果始终按公开、内部、机密、高度机密排列。错误数据应提示重试。

**提示**　先对照 [securityLevelNames](../../frontend/src/api/workflow.ts#L16) 与[图表分组计算](../../frontend/src/components/WorkspaceDistribution.vue#L17)。图表依靠下标把数值、标签和颜色配对。顺序错位时总数可能正确，标签却错了。

**参考实现**　下面的转换函数可放在响应和组件状态之间。服务端需补全四个键，前端遇到缺项应按契约错误处理。

```ts
function toCounts(result: Record<string, unknown>) {
  const keys = ['PUBLIC', 'INTERNAL', 'CONFIDENTIAL', 'RESTRICTED']
  return keys.map(key => {
    const n = result[key]
    if (typeof n !== 'number' || !Number.isSafeInteger(n) || n < 0) {
      throw new Error('统计数据暂不可用。')
    }
    return n
  })
}
```

在原来的 `read` 回调中传递取消信号，等待接口结果并执行转换。只替换文件模式的数据来源，申请状态模式继续沿用原来的查询。考虑把上面的键数组与图例共用，避免以后两处单独更新。

**验收**　颠倒属性顺序后结果不变。缺少类别、负值、字符串数字都触发错误。四项全零走空状态。读取期间切到申请页，迟到的文件统计不得覆盖申请图。

**常见错误**　靠 `Object.values` 的返回顺序配对标签，或者将缺失值自动转成零，都会让错误数据看起来合理。

> 自测：如果授权表有 5 行，为什么分布图总数既可能小于 5，也可能大于 5？

> 答案：多条授权可能指向同一文件，也可能过期或撤销。所有者无需依赖授权行即可看到自己的有效文件。统计的单位是可见文件。
