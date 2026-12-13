# 我第一次读函数

[先看一页入门示例](../第一次读函数.md) · [在浏览器里逐步跟读](../website/index.html#walk-01-01) · [回到原教材](../README.md)

先试读 [downloadFile](01-下载与预览.md)。把 F1 写在纸上，跟着找它进入了网址的哪一段。然后看 [apply](02-申请与审批.md)，找出文件编号、申请动作、理由分别去了哪里。

## 先弄清五个词

1. **函数**是一段能反复执行的代码。写下 `downloadFile("F1")`，就是请它为 F1 做一次下载请求。F1 是教学代号，引号表示这是一段文本。
2. **参数**是交给它的输入。定义里写 id，调用时把 F1 填进这个位置。
3. **字段**是带名字的一项数据。一个对象里可以同时有 id、name、permissions。看到 props.id，就读成“从 props 这组数据里取出 id”。
4. **返回值**是调用者收到的正常结果。函数也可能只改页面、写数据库或发通知，没有需要交回的数据。
5. **异常**表示这次走了另一条路。遇到 throw 时先停下来找谁处理这个错误，不能假设下面的 return 还会执行。

## 同一份合成文件

甲 U1 上传 F1《季度核对表.pdf》，当前版本 V1。乙 U2 提申请 R1，丙 U3 批准后生成授权 G1。某次网络请求的追踪号记作 T1。教学短名代表不同类型的编号，不可直接作为接口值。各讲里的分支和时刻可以独立推演。

## 按业务查函数

### [下载与预览 · 14 个函数](01-下载与预览.md)

- [`workflow.ts · downloadFile`](../website/index.html#walk-01-01)　给它文件编号，它会交回什么？
- [`FileDetails.vue · download`](../website/index.html#walk-01-02)　拿到内容以后，哪一行才触发保存？
- [`FileDetails.vue · run`](../website/index.html#walk-01-03)　为什么请求失败后页面会自己刷新？
- [`workflow.ts · request`](../website/index.html#walk-01-04)　文件编号怎样变成真正的网络请求？
- [`FileController.java · download`](../website/index.html#walk-01-05)　同一行两个 true，分别在控制什么？
- [`LocalWebConfiguration.java · call`](../website/index.html#walk-01-06)　后端从哪里知道正在下载的人是谁？
- [`FileServiceImpl.java · readContent`](../website/index.html#walk-01-07)　后端读完整份原件后，什么时候只返回一页？
- [`FileAccessPolicy.java · checkRead`](../website/index.html#walk-01-08)　为什么返回 null 有时反而表示允许？
- [`ApprovalRepository.java · grants`](../website/index.html#walk-01-09)　数据库中一行授权怎样变成 Java 对象？
- [`Grant.java · activeAt`](../website/index.html#walk-01-10)　为什么到 10 点整就不能用了？
- [`PrivateFileStorage.java · read`](../website/index.html#walk-01-11)　已经有权限，为什么仍可能读不到文件？
- [`FileAccessPolicy.java · auditRead`](../website/index.html#walk-01-12)　返回 void 的函数做了什么？
- [`FileController.java · content`](../website/index.html#walk-01-13)　哪些字段成为响应头，哪些是文件本身？
- [`workflow.ts · previewPage`](../website/index.html#walk-01-14)　如何同时拿到图片和总页数？

### [申请与审批 · 14 个函数](02-申请与审批.md)

- [`FileDetails.vue · apply`](../website/index.html#walk-02-01)　乙点了「提交申请」，浏览器要把什么发出去？
- [`workflow.ts · submitJson`](../website/index.html#walk-02-02)　两个参数怎样变成浏览器发出的请求？
- [`AccessRequestController.java · submit`](../website/index.html#walk-02-03)　后端怎样把数组变成两个真假值？
- [`AccessRequestServiceImpl.java · request`](../website/index.html#walk-02-04)　哪些申请可以真正写进数据库？
- [`AccessRequestRepository.java · request`](../website/index.html#walk-02-05)　拿到申请号以后，哪些人能查这张回执？
- [`AccessRequestRepository.java · requestRow`](../website/index.html#walk-02-06)　回执里的 14 个字段各在说什么？
- [`FileDetails.vue · rememberRequest`](../website/index.html#walk-02-07)　拿到回执后，如何让页面不重复显示同一笔申请？
- [`ReviewRequests.vue · requestPage`](../website/index.html#walk-02-08)　丙怎样查待审队列，为什么统计图每次只拿一条？
- [`ReviewRequests.vue · decide`](../website/index.html#walk-02-09)　丙点击批准时，为什么只发送一个决定？
- [`ApprovalController.java · decide`](../website/index.html#walk-02-10)　批准、驳回和截止时间，后端怎样分辨？
- [`ApprovalServiceImpl.java · decide`](../website/index.html#walk-02-11)　为什么一次批准要写入申请、授权和审计三处？
- [`FileDetails.vue · revokeEntry`](../website/index.html#walk-02-12)　甲点「确认撤销授权」，应该把哪两个编号发给服务器？
- [`ApprovalController.java · revoke`](../website/index.html#walk-02-13)　撤销成功为什么没有 JSON 返回值？
- [`ApprovalServiceImpl.java · revoke`](../website/index.html#walk-02-14)　G1 已撤销，为什么申请 R1 仍显示已批准？

### [登录与会话 · 12 个函数](03-登录与会话.md)

- [`LoginPanel.vue · validate`](../website/index.html#walk-03-01)　乙按下登录按钮，哪个函数先拿到表单？
- [`CaptchaField.vue · validate`](../website/index.html#walk-03-02)　验证码为什么要传两项，图片本身去哪了？
- [`LiveWorkspace.vue · signIn`](../website/index.html#walk-03-03)　一行里两个 await，到底先等哪个结果？
- [`workflow.ts · login`](../website/index.html#walk-03-04)　四个参数怎样变成网络请求，回来后又存到哪里？
- [`SessionController.java · login`](../website/index.html#walk-03-05)　Java 登录方法只收两个参数，网页的四个字段去哪了？
- [`LocalSessions.java · login`](../website/index.html#walk-03-06)　查到乙的账号，为什么还要再查一遍才创建会话？
- [`LiveWorkspace.vue · openSession`](../website/index.html#walk-03-07)　已经登录成功，为什么有时只能看见改密表单？
- [`LiveWorkspace.vue · loadAccess`](../website/index.html#walk-03-08)　页面怎么知道乙是谁、能看哪些菜单？
- [`SessionRepository.java · profile`](../website/index.html#walk-03-09)　个人资料返回十个字段，哪些决定菜单，哪些决定权限？
- [`workflow.ts · refreshSession`](../website/index.html#walk-03-10)　两个请求一起需要续期，为什么只发出一次刷新？
- [`LocalSessions.java · refresh`](../website/index.html#walk-03-11)　上午九点登录，下午四点刷新，最晚能用到几点？
- [`LocalSessions.java · logout`](../website/index.html#walk-03-12)　退出函数的返回值是 void，怎么知道它做了事？

### [上传与列表 · 14 个函数](04-上传与列表.md)

- [`FileController.java · capabilities`](../website/index.html#walk-04-01)　还没选文件，页面从哪里知道允许的格式和大小？
- [`UploadFilePanel.vue · resetFileSelection`](../website/index.html#walk-04-02)　选完文件为什么要重新确认密级？
- [`UploadFilePanel.vue · upload`](../website/index.html#walk-04-03)　甲按下上传，哪些值真正发给了后端？
- [`FileController.java · upload`](../website/index.html#walk-04-04)　浏览器传来的 file 到了 Java，怎样变成文件服务参数？
- [`FileServiceImpl.java · upload`](../website/index.html#walk-04-05)　文件写进去之前，配额怎么算，成功后会多出哪些记录？
- [`UploadPolicy.java · mediaType`](../website/index.html#walk-04-06)　文件名里已经有 .pdf，为什么还要把正文交给这个函数？
- [`PrivateFileStorage.java · write`](../website/index.html#walk-04-07)　写进磁盘的是哪份内容，返回给数据库的又是什么？
- [`FileRepository.java · file`](../website/index.html#walk-04-08)　为什么已经保存了 F1，还要按甲的身份再查一遍？
- [`FileRepository.java · fileRow`](../website/index.html#walk-04-09)　FileView 里二十个字段分别从哪里来，前端要用哪个？
- [`EmployeeFiles.vue · findFiles`](../website/index.html#walk-04-10)　在搜索框输入「季度」后，浏览器怎样拼出查询？
- [`EmployeeFiles.vue · loadPage`](../website/index.html#walk-04-11)　明明有 35 条数据，为什么第 3 页返回空数组？
- [`FileController.java · files`](../website/index.html#walk-04-12)　同是 /files，服务端怎么知道这次要查列表而非上传？
- [`FileRepository.java · files`](../website/index.html#walk-04-13)　搜索命中文件名，为什么乙仍然可能看不到 F1？
- [`QuerySupport.java · paged`](../website/index.html#walk-04-14)　一页数据里的 items、page、size、total 是怎样算出来的？

### [指定分享 · 11 个函数](05-指定分享.md)

- [`ShareForm.vue · create`](../website/index.html#walk-05-01)　甲勾选了乙和丙，提交时到底把哪些内容发给后端？
- [`ShareServiceImpl.java · create`](../website/index.html#walk-05-02)　后端怎样决定甲能不能分享，又怎样把两名收件人记到同一条分享里？
- [`ShareServiceImpl.java · inspect`](../website/index.html#walk-05-03)　乙打开收件页，为什么只能看到“领取访问权限”？
- [`ShareInbox.vue · open`](../website/index.html#walk-05-04)　乙点“领取访问权限”后，哪一行让表单变成预览按钮？
- [`ShareServiceImpl.java · redeem`](../website/index.html#walk-05-05)　为什么核对口令前后各查一次资格，哪一行真正扣掉一次额度？
- [`ShareServiceImpl.java · checkRecipient`](../website/index.html#walk-05-06)　丙领走最后一次后，为什么乙还可以翻页？
- [`ShareInbox.vue · read`](../website/index.html#walk-05-07)　乙按“下一页”，浏览器怎样把第二页显示出来？
- [`ShareServiceImpl.java · content`](../website/index.html#walk-05-08)　后端收到第二页请求后，还会查什么，最终传回图片还是原件？
- [`ShareManager.vue · confirmRevocation`](../website/index.html#walk-05-09)　同一个确认函数，怎样分清撤销乙的邀请和撤销整条分享？
- [`ShareServiceImpl.java · revokeInvitation`](../website/index.html#walk-05-10)　只撤销乙时，后端怎样保留丙的访问资格？
- [`ShareServiceImpl.java · revoke`](../website/index.html#walk-05-11)　整条分享撤销后，丙的邀请时间仍为空，为什么也打不开文件？

### [角色与审计 · 10 个函数](06-角色与审计.md)

- [`RoleSettings.vue · load`](../website/index.html#walk-06-01)　打开「角色与权限」时，哪些是已经生效的配置？
- [`RoleSettings.vue · togglePermission`](../website/index.html#walk-06-02)　取消一项功能，为什么旁边几个勾也消失了？
- [`RoleSettings.vue · save`](../website/index.html#walk-06-03)　点击保存，前端实际传了哪三个字段？
- [`RolePolicyServiceImpl.java · save`](../website/index.html#walk-06-04)　两位管理员同时保存，哪一份会生效？
- [`RolePolicyServiceImpl.java · validate`](../website/index.html#walk-06-05)　文件菜单可以隐藏，为什么不能只开上传？
- [`AuditEventRepository.java · append`](../website/index.html#walk-06-06)　甲收回乙的授权，系统怎么记下谁做了什么？
- [`AuditRepository.java · auditSummary`](../website/index.html#walk-06-07)　今天发生 8 起事件，为什么只有 3 位操作人、2 起拒绝？
- [`AuditLog.vue · find`](../website/index.html#walk-06-08)　审计员选了同一天的起止日期，为什么网络请求里会看到前一天？
- [`AuditRepository.java · audit`](../website/index.html#walk-06-09)　一个检索框既能查文件名，又能查授权编号，后台怎样判断？
- [`AuditRepository.java · auditRow`](../website/index.html#walk-06-10)　一条审计结果有 28 个字段，哪些能说明甲撤销了乙的哪份授权？

### [知识库与分级 · 11 个函数](07-知识库与分级.md)

- [`KnowledgeWorkspace.vue · submit`](../website/index.html#walk-07-01)　乙按下提问后，页面会发出几次请求？
- [`workflow.ts · askKnowledge`](../website/index.html#walk-07-02)　页面交给服务器的具体字段有哪些？
- [`KnowledgeWorkflow.java · ask`](../website/index.html#walk-07-03)　后端收到团队问题后，会调用生成模型吗？
- [`KnowledgeRepository.java · teamEntries`](../website/index.html#walk-07-04)　同一个团队里，为什么甲能查到的文件乙可能查不到？
- [`TeamKnowledgeDocuments.java · find`](../website/index.html#walk-07-05)　已经拿到可读资料，程序怎样挑出一句回答？
- [`KnowledgeAccess.java · publish`](../website/index.html#walk-07-06)　已经选出答案，为什么还要再查权限？返回的每个字段表示什么？
- [`HutbKnowledgeService.java · ask`](../website/index.html#walk-07-07)　校园页发送 localOnly 有什么用，模型会改写答案吗？
- [`KnowledgeWorkspace.vue · loadWeb`](../website/index.html#walk-07-08)　校园页为什么先出现网页标题，过一会儿才有摘要？
- [`UploadFilePanel.vue · suggest`](../website/index.html#walk-07-09)　甲点获取分级建议时，浏览器把文件传给模型了吗？
- [`ClassificationController.java · classify`](../website/index.html#walk-07-10)　同样是 INTERNAL_GUIDE，写在 fixtureId 和 sample 里有什么区别？
- [`FileServiceImpl.java · classificationAudit`](../website/index.html#walk-07-11)　甲最终改选了密级，上传时怎样记录之前那条建议？
