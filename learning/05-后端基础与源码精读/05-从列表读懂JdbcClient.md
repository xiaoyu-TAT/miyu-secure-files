# 从文件列表读懂 JdbcClient 和结果映射

同一个部门有十份文件，为什么员工只能看到两份？跟读列表查询时，把“允许读取哪些行”和“允许展示哪些字段”分开，就能解释页面上的数量和按钮。

## 一条查询分几段

先看 [FileController.files](../../backend/src/main/java/com/miyu/backend/controller/FileController.java#L85)。控制器把请求参数交给 [FileServiceImpl.files](../../backend/src/main/java/com/miyu/backend/service/impl/FileServiceImpl.java#L231)。服务先确认 `MANAGE_FILES`，然后把当前账号与搜索条件传给 [FileRepository.files](../../backend/src/main/java/com/miyu/backend/repository/FileRepository.java#L120)。这里使用 Spring JDBC 的 `JdbcClient` 直接执行 SQL，搜索表名通常比查找实体类更快。

在文件顶部找到 `FILE_COLUMNS`、`FILE_FROM`，再跳回方法里的 `where`。它们依次回答取哪些字段、从哪些表取数据、哪些行可以进入结果。核心条件是下面这段。

```sql
WHERE f.state = 'ACTIVE' AND (f.owner_id = :actor OR access.may_view = 1)
```

`f` 代表文件表，`:actor` 是具名参数。`access` 来自一个先筛出当前账号未撤销且未到期授权、再按文件分组的子查询。`MAX` 把同一文件多条记录的动作合并，例如一条给查看，另一条给下载。所有者可以在没有授权记录时进入结果，所以这里还需要考虑左连接产生的空值。

`DEPARTMENT` 会继续加上部门条件。原来不可见的文件不会因此出现。`SHARED` 在这条查询里限定非本人所有，分享邀请另有查询入口。读到 `FAVORITES` 和 `RECENT` 要注意，当前实现追加 `AND 1 = 0`，因此结果固定为空。

## 一页数据如何生成

查看 [paged](../../backend/src/main/java/com/miyu/backend/repository/QuerySupport.java#L21) 的两次查询。

```java
long total = db.sql("SELECT COUNT(*) " + from).params(args).query(Long.class).single();
List<T> items = db.sql(columns + from + " ORDER BY " + order + " LIMIT :limit OFFSET :offset")
        .params(args).param("limit", size).param("offset", (long) (page - 1) * size).query(mapper).list();
```

第一句取单值总数。第二句复用同一筛选条件，绑定每页数量与跳过的行数，随后对每行调用 `mapper`。第 3 页、每页 20 条，跳过前 40 行。页码从 1 开始，单页最多 100 条。排序字段取自 `switch` 列出的固定片段，附加 `f.id` 用于同值时确定先后。[Spring JDBC 参考](https://docs.spring.io/spring-framework/reference/data-access/jdbc/core.html)

再看 `sortSql` 的两个分支。当前 `ACCESSED_DESC` 与 `UPDATED_DESC` 都使用更新时间倒序。若需求要求按真实访问先后排列，必须继续核对访问事件与排序依据，不能从前端的排序名称推断数据库已有独立的最近访问字段。

## 一行记录怎么变成按钮

`FileRepository::fileRow` 是传递给分页方法的映射函数。它从当前行读取 `owned` 等布尔值，构造 `permissions` 和 `FileView`。普通用户需要同时具备查看与下载动作，列表里才出现下载能力。媒体类型又独立决定能否在线预览。

动手在纸上写一行“非所有者、可查看、不可下载、媒体类型为 ZIP”。预期它进入列表，有查看权，但不能在线预览，也没有下载权限。试着在源码中给这三个结论各圈出一个判断。

> 自测：列表已经返回 DOWNLOAD，为什么真正下载时还要查授权？

> 答案：列表只反映查询时的权限。到点击下载时，授权可能刚好到期或已被撤销，正文服务还须按本次访问重新判断。
