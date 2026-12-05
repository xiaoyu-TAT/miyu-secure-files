# 密屿答辩彩排记录与截图清单

2026-12-05，Mac 本机答辩实例和隔离 Firefox。启动命令为 `MIYU_TEST_MYSQL=true ./start.sh defense`，测试文件和角色都是答辩实例内的合成数据。本次操作用浏览器页面的实际按钮、表单和链接完成，下载通过浏览器的下载事件取得并比对原件。

## 本次实走

启动命令至 Spring Boot 首次记录启动成功约 20.4 秒。答辩 CA 与主机名校验通过，实测 TLS 1.3、`TLS_AES_256_GCM_SHA384` 和健康端点 HTTP 200。隔离 Firefox 从启动到退出的完整复跑为 12.42 秒，以下是分段实测时间。它们包含自动点击、页面等待与截图，不含现场读稿、人工输入、口令交接或首次准备依赖。

| 环节 | 操作时间 | 实际观察 |
| --- | ---: | --- |
| HTTPS 入口 | 0.11 秒 | 由独立 CA 验证的 Firefox 打开登录页 |
| 上传、申请、审批和首次下载 | 2.27 秒 | 同一合成 TXT 先被拒绝，批准「查看及下载」后下载，文件名及字节与原件一致 |
| 分享与直接授权双向独立 | 4.03 秒 | 第一条分享整条撤销后，普通入口仍能下载。第二条分享保留时撤掉直接授权，普通入口拒绝，分享仍可下载。撤第二条分享后，两条入口均已分别验证拒绝 |
| 可选的本机 TXT 分级 | 0.87 秒 | 合成展馆公告建议公开，合成客户业务记录建议机密。采用第一项后需勾选确认。没有提交这两个分级样例的文件上传 |
| 权限感知知识库 | 3.68 秒 | 同题有权时返回三项资料。申请员工初始无引用，经原文件审批后得到引用，撤权后引用消失，旧入口也拒绝 |
| 审计员按编号追溯 | 0.62 秒 | 按文件和分享业务编号查询，核对上传、批准、成功下载、撤销和拒绝 |

[HTTPS 就绪记录](../backend/.local/defense/evidence/rehearsal.0xm1ul/https-ready.log) · [成功复跑日志](../backend/.local/defense/evidence/rehearsal.0xm1ul/run.log) · [机器计时与截图时间](../backend/.local/defense/evidence/rehearsal.0xm1ul/observations.json)

## 卡点与复现

- 首轮在分享页交接处等待撤销提示超时。当时先打开空的分享页，再由彩排脚本补片段并刷新。完整复跑直接在当前角色下打开创建时复制的完整链接，两个撤权方向都通过。现场直接粘贴完整链接，保留井号后的部分，不要只打开空的分享页。[首轮记录](../backend/.local/defense/evidence/rehearsal.0xm1ul/attempt-1/run.log)
- 第一次留下的合成文件直接授权已通过普通撤权按钮收回，合成文件及历史操作记录保留。整条分享撤销和文件直接撤权有两个独立入口，口述时先说清正在撤哪一条。[补拍记录](../backend/.local/defense/evidence/rehearsal.0xm1ul/followup.log)
- 模型面板在上传表单右侧，当前窗口需要向下看才能同时看到建议和确认框。现场提前滚到这一段。审计按文件编号检索时最新事件在上方，审批行需要下滚。可直接用补拍图定位。
- 从 [答辩演示](defense-demo.md#启动与账号) 启动并打开隔离浏览器，按其 [现场顺序](defense-demo.md#现场演示顺序) 重走。在分享段演示完两个方向应确保两条分享都已撤销。知识库复演最后撤掉本轮授予申请员工的原文件查看权，便于下次从无引用状态开始。现场提前准备 Firefox 和 CA，首次准备依赖的时间未纳入本轮计时。

## 截图索引

| 用途 | 本轮截图 | 取证时看哪里 |
| --- | --- | --- |
| 入口与传输 | [HTTPS 登录](../backend/.local/defense/evidence/rehearsal.0xm1ul/01-https-login.png) | 页面为空登录表单。TLS 协议和校验以 HTTPS 日志为证 |
| 未经审批不可读 | [初始拒绝](../backend/.local/defense/evidence/rehearsal.0xm1ul/02-before-approval.png) | 当前没有查看权限，可申请 |
| 获批才可下载 | [真实下载反馈](../backend/.local/defense/evidence/rehearsal.0xm1ul/03-approved-download.png) | 申请员工、相同文件名及「下载已开始」 |
| 直接撤权 | [普通入口拒绝](../backend/.local/defense/evidence/rehearsal.0xm1ul/05-direct-revoked.png) | 「授权已撤销」和缺少下载入口 |
| 两条路径独立 | [撤分享后仍可直接下载](../backend/.local/defense/evidence/rehearsal.0xm1ul/04-direct-after-share-revoked.png) · [撤直接授权后仍可分享下载](../backend/.local/defense/evidence/rehearsal.0xm1ul/06-share-after-direct-revoked.png) | 同一文件名和两种下载入口。截图不含地址栏里的分享链接 |
| 可选模型 | [公开建议与人工确认框](../backend/.local/defense/evidence/rehearsal.0xm1ul/07-local-classifier.png) | 模型版本、建议密级和未勾选确认框 |
| 知识库权限对照 | [所有者有引用](../backend/.local/defense/evidence/rehearsal.0xm1ul/08-knowledge-owner.png) · [申请员工获批后有引用](../backend/.local/defense/evidence/rehearsal.0xm1ul/09-knowledge-member-allowed.png) · [同账号撤权后无引用](../backend/.local/defense/evidence/rehearsal.0xm1ul/10-knowledge-member-revoked.png) · [旧入口拒绝](../backend/.local/defense/evidence/rehearsal.0xm1ul/11-old-reference-denied.png) | 优先展示 09 与 10，比对同账号、同问题和来源区 |
| 操作追溯 | [文件审计](../backend/.local/defense/evidence/rehearsal.0xm1ul/12-file-audit.png) · [分享审计](../backend/.local/defense/evidence/rehearsal.0xm1ul/13-share-audit.png) · [审批审计补拍](../backend/.local/defense/evidence/rehearsal.0xm1ul/14-audit-approval-detail.png) | 看动作、操作者、结果和关联编号。审批行在较早的记录中 |

## 前轮证据与未验证范围

- 本轮启动再次通过 Maven 15 项测试和前端类型检查及构建。完整 API 矩阵与重启保持权限状态使用 [前轮答辩总验收](security-acceptance.md#答辩版总验收) 的证据，本轮未重跑该矩阵。
- 角色切换和业务步骤在有独立 CA 的 Firefox 中按页面控件实走。本轮未计量人工讲解、首次下载浏览器依赖和空数据卷初始化时间。生成阶段中的并发撤权沿用 [前轮服务层证据](security-acceptance.md#合成知识库本机验收)，本次验证的是页面授予和撤销前后的状态。
- 未使用真实企业数据，未验部署、账号停用或调岗、文件回收及专项安全测评。知识库使用本机词法检索及摘取式答复。本轮没有验证大语言模型生成或向量检索。

需要备用路线时使用 [口述稿的最短备用路线](defense-speech.md#最短备用路线)。
