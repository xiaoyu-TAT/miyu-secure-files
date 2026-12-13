# 从一条查询开始读懂关联

SQL（Structured Query Language，结构化查询语言）用来说明想从表里取什么。先用完全合成的查询观察一个批准决定和一条撤权记录怎样同时成立。练习可手算，无需读取日常库。

## 把两行临时数据接起来
```sql
WITH requests AS (
    SELECT 'R1' AS id, 'APPROVED' AS status
    UNION ALL SELECT 'R2', 'PENDING'
), grants_demo AS (
    SELECT 'R1' AS source_id, '2026-01-01 11:00:00' AS revoked_at
)
SELECT r.id, r.status, g.revoked_at
FROM requests r
LEFT JOIN grants_demo g ON g.source_id = r.id
ORDER BY r.id;
```

`WITH` 为两组临时结果起名字。`UNION ALL` 追加第二行。`r` 和 `g` 是简写。左连接保留左侧每一个申请，即使还没有对应授权。结果第一行为 R1、APPROVED、撤销时间，第二行为 R2、PENDING、NULL。把 LEFT JOIN 换成 INNER JOIN 后，R2 就消失了。

## 为什么不能只查空值
若加上 `WHERE g.revoked_at IS NULL`，R2 也会保留，因为它连匹配行都没有。判断有效授权先要有记录，再检查撤销和有效期，以及动作和主体。下例只演示按文件和人员读取候选的核心条件，参数由调用方绑定。

```sql
SELECT id, permissions, expires_at
FROM file_acl
WHERE file_id = ? AND subject_id = ?
  AND revoked_at IS NULL AND expires_at > ?
ORDER BY expires_at;
```

从 [ApprovalRepository.grants](../../backend/src/main/java/com/miyu/backend/repository/ApprovalRepository.java) 查找真实查询。它会保留一些历史信息用于解释拒绝原因。再对照 [KnowledgeRepository.teamEntries](../../backend/src/main/java/com/miyu/backend/repository/KnowledgeRepository.java#L86)，后者需要先限制候选，不该把过期行交给排序器。

> 自测：当 expires_at 与本轮判断时刻完全相等，会被第二条查询选中吗？

> 答案：不会。严格大于才会命中，到达截止时刻即失效。
