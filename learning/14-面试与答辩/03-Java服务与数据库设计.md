# Java 服务与数据库设计，结合一笔业务解释事务

题号 41 至 60。以“乙提交申请，丙批准”为主线，从入口参数一路追到约束和索引。尽量在纸上写出要保护的业务事实，再解释为什么使用某个技术。

## Java 对象与请求处理

阅读 [后端入口](../../backend/src/main/java/com/miyu/backend/MiyuApplication.java)、[FileController.java](../../backend/src/main/java/com/miyu/backend/controller/FileController.java)、[WorkspaceEntry.java](../../backend/src/main/java/com/miyu/backend/controller/WorkspaceEntry.java) 与 [LocalResponses.java](../../backend/src/main/java/com/miyu/backend/exception/LocalResponses.java)。

### 41. 为什么只读启动类很难知道有哪些业务功能？

`MiyuApplication` 把启动交给 Spring Boot，具体功能分散在下层组件和配置中。找一个接口时先确认激活的运行模式，再从控制器映射定位入口，跟着构造参数找到它使用的服务和查询类，最后确认业务读写哪些数据。

### 42. 同一份后端源码在不同模式下，为什么可能出现不同接口？

以 `SessionController` 为例，类上的 `@Profile("mysql & https")` 表示需要同时启用两个条件。文件工作流本身只要求 MySQL 模式。即使域服务可以在集成测试里运行，浏览器登录控制器也可能尚未装入当前应用。

### 43. 浏览器直接刷新一个文件详情地址时，后端怎样知道要返回网页？

`WorkspaceEntry` 把已知工作台路径映射到前端入口文件。浏览器加载入口后，前端路由再解析文件编号并读取详情。静态资源和业务接口有各自处理方式，这可以避免把原本需要返回结构化错误的接口误处理成网页。

### 44. 为什么控制器里既有请求参数，又有请求体对象和路径变量？

路径中的文件或申请编号确定操作对象，查询参数适合表达页码、范围和排序，申请表单中的动作与用途则构成一份有结构的请求体。这种分工在 `files`、`submit` 与 `decide` 中都能看到，上传文件还采用分段表单接收二进制部分。

### 45. Java 的 record 在业务层有什么用途？

`RequestContext` 把当前操作者、请求编号和来源地址组织成一组有名字的字段，`FilePayload` 则表示待交付的文件内容和页码信息。读取方法签名即可辨认上下文与返回对象。含字节数组时仍需留意数组内容可以被修改。

## 事务和并发

结合 [FileServiceImpl.java](../../backend/src/main/java/com/miyu/backend/service/impl/FileServiceImpl.java)、[FileWorkflowException.java](../../backend/src/main/java/com/miyu/backend/exception/FileWorkflowException.java)、[ShareServiceImpl.java](../../backend/src/main/java/com/miyu/backend/service/impl/ShareServiceImpl.java) 和 [RolePolicyServiceImpl.java](../../backend/src/main/java/com/miyu/backend/service/impl/RolePolicyServiceImpl.java) 回答。每一道都要说明如果没有这一步会破坏什么。

### 46. 为什么把存储、上传规则和时钟交给构造方法提供？

这些依赖分别负责正文读写、文件检查和当前时间。显式列在构造方法中，读者能看到一个服务真正需要哪些协作者。尤其是时钟，业务默认使用系统时间，测试可提供可控时间，直接验证到期前后而无需真实等待。

### 47. 拒绝访问时已经抛出异常，为什么还能留下审计？

`FileServiceImpl` 对已知的 `FileWorkflowException` 设置了 `noRollbackFor`。拒绝分支可先写审计再抛出业务异常，由响应层转换成状态码和错误体。设计新分支时要检查抛出前完成了哪些写入，避免把尚未完成的业务变更一起保留。

### 48. 如何理解读取已提交隔离级别下的重复读取？

审批方法先查申请找到所属文件，取得文件锁后再次查询申请。两次读取之间其他事务可能已经提交一个决定，第二次检查可以识别这种变化。这个例子同时使用隔离级别、锁和显式状态判断，不能把并发正确性归功于其中一个选项。

### 49. 配额检查为什么锁账号，而不只锁某个文件？

同一员工可能同时上传两个不同文件，它们共享一个账号的额度。锁各自的文件不能保护跨文件总量。先锁所有者账号，再统计未永久清理版本的大小并登记新版本，后一个上传才能看到前一个请求已占用的字节数。

### 50. 保存角色配置时同时使用行锁和版本号，是否重复？

两者处理不同时间段。行锁使数据库中的保存过程按顺序执行，版本号检查管理员开始编辑以来是否已有新版本提交。即使数据库一次只处理一个写入，过时的草稿仍可能覆盖先前决定，所以两个检查都有用途。

## 关系模型与约束

逐项查 [V1 基础迁移](../../backend/src/main/resources/db/migration/V1__create_file_access_foundation.sql)、[V2 待审约束](../../backend/src/main/resources/db/migration/V2__limit_pending_requests_per_permission.sql) 和 [迁移后授权](../../backend/src/main/resources/db/migration/afterMigrate.sql)。

### 51. 同一账号能拥有多个角色，怎样在表结构中表达？

`account_roles` 以账号和角色的组合为主键。一个账号可以对应多个不同角色，一个角色也可分配给多名用户。业务查询联到 `role_permissions` 后去重，某个角色去掉的一项能力可能仍被另一个角色提供。

### 52. 如何防止文件的当前版本指向另一份文件？

`file_entries` 中的文件编号和当前版本编号组成联合外键，关联 `file_versions` 的文件编号及版本编号。单看版本编号只能确定某个版本存在，联合检查还确保它确实属于当前文件。首次上传先写条目再回填当前指针。

### 53. 为什么已有程序检查，还要在数据库限制重复待审申请？

业务检查可以给用户清晰提示并附上已有申请编号。数据库的唯一约束则对所有写入生效。V2 按查看与下载分别生成待审申请人列，再与文件编号组合约束，既阻止重复动作，也允许保留多次已经结束的历史申请。

### 54. 一条审批授权如何与正确的申请对应？

`file_acl.source_access_request_id` 唯一，避免同一笔申请重复生成授权。还有由文件、主体和来源申请组成的联合外键，指向申请表对应组合。这样即使某个申请编号确实存在，也不能随意把它挂到另一位员工的文件授权上。

### 55. 为什么业务数据库账号没有修改审计历史的权限？

检查 `afterMigrate.sql`，应用账号对 `audit_events` 仅能查询和追加。这个限制缩小了日常业务路径能执行的操作范围。它不能证明高权限数据库管理员也无法改变历史，更不能单凭授权脚本声称已完成防篡改或合规认证。

## 如何把 SQL 讲清楚

重点阅读 [FileRepository.java](../../backend/src/main/java/com/miyu/backend/repository/FileRepository.java) 与 [WorkflowQueriesTests.java](../../backend/src/test/java/com/miyu/backend/repository/WorkflowQueriesTests.java)。尝试自己给参数赋一个合成值，然后按查询顺序推演。

### 56. 为什么文件列表不能直接联查当前账号所有授权后返回每一行？

一个文件可能有两条授权分别授予查看和下载。直接联查可能重复显示文件，还会影响分页计数。列表查询按文件分组，分别汇总有效动作，最后映射为一份 `FileView`。这样前端拿到的是文件级能力集合。

### 57. 搜索词可以作为参数传入，排序字段为什么采用固定分支？

搜索词表示数据，可以绑定给 `LOCATE` 等表达式。排序涉及查询结构，程序将已知排序值映射到预设字段与方向，无法识别的值返回输入错误。这种处理也让读者容易核对哪些选择真正被实现。

### 58. 为什么分页查询通常会在这里看到两次 SQL？

`paged()` 先用同一组过滤条件统计总条数，再执行带排序、限制行数和偏移量的数据查询。总数用于分页器和分布统计，当前页用于呈现。若期间数据发生变化，页面还要处理末页消失等情况。

### 59. 怎么解释审计表中多个带时间字段的索引？

按文件追溯、按申请追溯、按授权追溯和全局时间检索需要不同的查找入口。基础迁移中分别准备了目标编号或申请编号与时间的组合。判断某条查询实际采用哪个索引，还应结合代表性数据查看执行计划，不能只凭定义推算速度。

### 60. SQL 结果如何变成页面中“当前已到期”的提示？

查询联出授权的 `revoked_at` 与 `expires_at`。映射代码先识别主动撤销，再以当前时间判断有效或过期，并把结果放入授权状态字段。前端用对应中文标签呈现，原来的申请状态仍保留当时的审批决定。

> 自测：给“一个文件有两笔动作不同的授权”画一张表，你会怎样检查模型和查询是否一致？

> 答案：分别列出主体、动作、来源申请和期限，先排除无效项，再合并能力。对照文件列表的单行展示、详情操作与实际读取结果逐一核实。
