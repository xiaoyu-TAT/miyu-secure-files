# 密屿答辩口述稿

建议准备约 7 分钟。下面的时间是现场讲述和切换角色的建议分配，正式时长以学校安排为准。完整的两条分享路径可以现场切换演示，也可以用已验证截图讲清结果。

## 上台前

在项目根目录启动答辩实例，等终端显示启动成功。

```sh
MIYU_TEST_MYSQL=true ./start.sh defense
```

另开终端确认健康状态并提前打开隔离 Firefox。

```sh
curl --fail --cacert backend/.local/defense/https/ca.pem https://localhost:18443/actuator/health
bash backend/local/defense/check.sh manual
```

准备一份唯一文件名的合成 TXT。口令和完整分享链接只在私下交接，投屏前关闭口令文件。文件、分享和审计使用业务编号追溯。

## 口述与画面提示

### 0:00–0:35 项目与范围

> 各位老师好，我的课题是《基于 Spring Boot 的企业安全文件管理系统的设计与实现》。系统叫密屿。我用一份合成文件展示文件如何加密传输、谁在什么条件下能读取，以及审计员如何还原一次授权过程。

画面停在工作台登录页。

### 0:35–1:00 加密传输

> 这是本机 HTTPS 工作台。答辩 CA 只导入了隔离浏览器配置，本轮核对了主机名并实际协商了 TLS 1.3。接下来的登录、上传和下载都在这个 HTTPS 实例里完成。

出示 [HTTPS 校验记录](../backend/.local/defense/evidence/rehearsal.0xm1ul/https-ready.log)。登录页截图没有地址栏，讲到 TLS 时用校验记录作证。

### 1:00–3:30 从上传到撤权

> 我先以文件所有者身份上传一份合成 TXT，把申请入口指定给另一名员工。换到申请员工后，打开同一个入口，系统提示当前没有查看权限，只允许提交申请。管理员批准「查看及下载」后，员工才能下载。我核对过，下载的文件字节与上传一致。
>
> 现在回到所有者，撤销这条文件授权。员工重新打开原入口，系统明确提示授权已撤销，也不再显示下载入口。实际能否读取，以每一次请求的服务端权限判定为准。

按上传员工、申请员工、审批管理员、申请员工、上传员工、申请员工的顺序操作。若要现场原样演示两个分享方向，先保留获批的直接授权，等第二条分享创建后再撤。若走主线，就在下载后立即撤权。

### 3:30–4:20 操作追溯

> 现在进入审计工作台，用同一个文件编号检索。审批结果、成功下载和撤销后的拒绝都关联到这份文件。这里可以把某次操作和它的结果对在一起，也能看到负责操作的是哪个角色。

用 [文件审计](../backend/.local/defense/evidence/rehearsal.0xm1ul/12-file-audit.png) 看下载及拒绝，滚动到 [审批审计行](../backend/.local/defense/evidence/rehearsal.0xm1ul/14-audit-approval-detail.png) 对照批准。只需要跟住同一个文件编号。

### 4:20–5:05 补充一，分享与直接授权

> 受邀分享是独立的访问路径。以彩排中的同一份 TXT 为例，第一次把整条分享撤掉，员工仍可通过原来的直接授权下载。另建第二条分享后，我撤掉直接授权，普通入口拒绝，但仍有效的受邀分享可以下载。再撤掉第二条分享，这个入口也会拒绝。

用 [撤分享后普通入口仍可下载](../backend/.local/defense/evidence/rehearsal.0xm1ul/04-direct-after-share-revoked.png) 和 [撤直接授权后分享仍可下载](../backend/.local/defense/evidence/rehearsal.0xm1ul/06-share-after-direct-revoked.png) 对照。现场如果时间够，按 [答辩演示步骤 2](defense-demo.md#现场演示顺序) 实走两次分享。不要投屏完整分享链接。

### 5:05–6:20 补充二，知识库权限

> 知识库只收录两份登记过的合成制度 TXT。它在本机做词法检索和短条目摘取。同一句「报销需要哪些材料」，有查看权的员工会得到三项材料和链接，无查看权的员工只会看到依据不足。
>
> 彩排中，我给申请员工批准了源文件的查看权。同题有引用后再撤权，新的答复没有引用，打开原引用也会被文件入口拒绝。知识库沿用文件的查看权，引用不会建立新的权限。

用同一申请员工的 [获批后有引用](../backend/.local/defense/evidence/rehearsal.0xm1ul/09-knowledge-member-allowed.png) 与 [撤权后依据不足](../backend/.local/defense/evidence/rehearsal.0xm1ul/10-knowledge-member-revoked.png) 对照。若时间紧，现场只问一次，然后展示前后两张图。

### 6:20–7:05 可选，本机 TXT 分级

> 我载入一份内置的合成公告，主动点击本机模型分析。模型建议公开。点击「采用建议」后只填入密级选项，还要由上传者确认。另一份合成业务记录建议机密，普通选择的文件仍走手动定级。

展示 [本机模型建议](../backend/.local/defense/evidence/rehearsal.0xm1ul/07-local-classifier.png)，指一下未勾选的确认框。这个彩排段到人工确认为止，没有提交该模型样例的上传。

### 结束

> 总结一下，HTTPS 保护本机业务传输，文件与分享分别执行访问规则，审计把授权、读取和拒绝串起来。今天展示的是合成资料的小样，真实企业资料和部署不在这次验收范围内。

## 最短备用路线

建议约 3 分钟。主线能运行时就只走「申请 → 批准 → 下载 → 撤权 → 审计」，其他模块不在此路线临时创建。

如果启动、证书或角色切换卡住，只使用本次已经实走的五项证据，依次说明结果。

1. [HTTPS 校验记录](../backend/.local/defense/evidence/rehearsal.0xm1ul/https-ready.log)。
2. [审批前拒绝](../backend/.local/defense/evidence/rehearsal.0xm1ul/02-before-approval.png)。
3. [审批后下载](../backend/.local/defense/evidence/rehearsal.0xm1ul/03-approved-download.png)。
4. [撤权后的普通入口](../backend/.local/defense/evidence/rehearsal.0xm1ul/05-direct-revoked.png)。
5. [审计对照](../backend/.local/defense/evidence/rehearsal.0xm1ul/12-file-audit.png)及[审批记录](../backend/.local/defense/evidence/rehearsal.0xm1ul/14-audit-approval-detail.png)。

使用截图时说「这是本机彩排的实测结果」。需要补充亮点时，从分享对照或知识库撤权对照中选一组。现场技巧及证据边界见 [彩排记录与截图清单](defense-rehearsal-evidence.md)。
