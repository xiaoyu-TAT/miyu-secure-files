# 用一条授权记录读懂 Java

给员工一份文件的查看权，有效期到明天上午十点。代码需要回答两个问题，如何表示这条授权，以及如何从多条历史记录中找出当前可用的一条。沿着这两个问题，可以读懂后端反复出现的 Java 写法。

## 一个 record 装了哪些数据

在 [Grant.java](../../backend/src/main/java/com/miyu/backend/pojo/entity/Grant.java#L7) 找到下面的授权记录。

```java
public record Grant(UUID id, UUID request, boolean view, boolean download, boolean manage,
                     LocalDateTime expiry, LocalDateTime revokedAt) {
    public boolean activeAt(LocalDateTime now) {
        return revokedAt == null && expiry.isAfter(now);
    }
}
```

这是节选，原类还有 `deniedReason`。`public` 允许仓库和业务服务跨包共用同一个类型。`record` 把字段清单写到类型名字后面。创建一条记录时，实参按顺序对应这些字段，读值则使用 `grant.id()`、`grant.view()` 等访问方法。

两个 `UUID` 都是编号。前者指向授权，后者指向申请，类型相同也不能互换。三个 `boolean` 是独立开关，分别表示查看、下载和管理授权。`expiry` 是截止时间，`revokedAt` 为空表示尚未撤销。`&&` 要求两边都成立，左边失败时不再计算右边。

请拿十点这个边界推算一下。九点五十九分时，截止时间晚于当前时刻。十点整两者相等，`isAfter` 返回假。只要撤销时间已有值，是否到期也不再影响有效性。

## 从集合中筛选

下面是 [activeView](../../backend/src/main/java/com/miyu/backend/security/FileAccessPolicy.java#L110) 的核心语句。

```java
return grants.stream().filter(grant -> grant.view() && grant.activeAt(observedAt)).findFirst();
```

`List<Grant>` 表示一组授权记录，尖括号约束元素类型。`stream()` 让后面的步骤依次处理这些元素。`grant ->` 是一个简短函数，箭头左侧代表正在判断的元素，右侧给出保留条件。`filter` 同时要求记录含查看权且当前有效。`findFirst` 找到第一条符合条件的记录就能返回。

这里的“第一条”由 [grants 查询](../../backend/src/main/java/com/miyu/backend/repository/ApprovalRepository.java#L55) 决定，按创建时间倒序、编号升序排列。返回值 `Optional<Grant>` 可以表示找到一条或一条也没有。沿 [FileAccessPolicy.checkRead](../../backend/src/main/java/com/miyu/backend/security/FileAccessPolicy.java#L64) 往下读，`isPresent()` 检查有值，`isEmpty()` 检查缺失，已确认存在才取出授权。

## 同一批记录可回答不同问题

假设列表按顺序有三条记录。甲刚获下载权，乙有查看权但已撤销，丙有查看权且未到期。运行上面的查看筛选时，甲缺少查看动作，乙不满足有效性，保留下来的是丙。下载筛选独立执行，可能得到甲。现在把丙的截止时间改成当前时刻，再走一遍。

这一页学到的写法还可以用在 [SessionRepository.profile](../../backend/src/main/java/com/miyu/backend/repository/SessionRepository.java#L115) 中。找到 `memberships.stream().map(Membership::code).toList()`。`map` 把每条成员记录转换成角色代码，`toList` 收集转换结果。试着说清楚它与前面的筛选有什么差别。

> 自测：为什么有一条仍有效的 DOWNLOAD 记录，普通非所有者却可能无法下载？

> 答案：下载分支分别寻找有效的查看和下载授权，两者都要存在。查看授权已经到期时，单独的下载记录无法满足这个条件。
