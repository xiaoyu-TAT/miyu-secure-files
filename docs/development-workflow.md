# 密屿开发阶段与验收

项目级约定见 [AGENTS.md](../AGENTS.md)。

| 阶段 | 通过条件 | 当前状态 |
| --- | --- | --- |
| 1. 需求与业务规则 | 在业务规格中明确范围、职责、数据归属、权限、状态、异常和审计，记录项目负责人确认的取舍 | 首条链路所需规则已确认。其余待议项按涉及范围确认 |
| 2. 系统设计、契约与原型 | 数据模型、API、OpenAPI、页面和异常反馈与已确认规则一致，按契约验证正常与拒绝分支 | 已更新[安全设计与合规对照](security-design.md)，当前使用 OpenAPI 0.2.11 和 MySQL V1–V11 迁移 |
| 3. 首条真实端到端 | 合成文件经真实服务完成上传、无权拒绝、申请与审批、获准下载、到期后拒绝、撤权后拒绝，并能通过审计事件追溯 | 本机 HTTPS 接口和浏览器已完成合成数据闭环，接口补验到期、并发待审和额度调整 |
| 4. 增量开发与联调 | 每个模块共用同一份契约，正常与失败分支联调有证据 | 已接入 Office、ZIP 附件、受邀分享、本机分级建议及权限感知的合成知识库小样 |
| 5. 本地或授权环境验证 | 留存可信 HTTPS、服务端权限判断、审计和正常及拒绝用例证据。专项测评和修复结果按实际情况记录 | 已完成[本地专项验收](security-assessment.md)和[加密恢复演练](recovery-drill.md)。新增[隐私与留存演练](privacy-operations.md)、[修复率台账](remediation-register.md)和[人工复核表](security-signoff.html)。整站漏洞分级、修复率与独立人工测评仍待验证 |

第 3 阶段的合成数据闭环已有本机验收证据。业务规格记录了首版上传类型、存储配额、下载升级和重新申请规则。Vue 3 工作台通过本机 HTTPS 使用 Spring Boot 和 MySQL 8.4 LTS / InnoDB。后续模块按当前契约增量开发。

- 已确认规则与待议项见 [业务规格第 7 节](business-analysis.md#7-已确认的授权与分享规则)。
- 原型、契约与真实服务证据见 [本地验收](security-acceptance.md)。
- 已交付的 0.1.0 可从 [第一版快照](../versions/v0.1.0/README.md) 查阅。

## 后端分层约定（2026-12-13）

普通业务接口按 `controller → service → service.impl → repository` 阅读。控制器负责 HTTP 参数和响应，业务实现负责权限、事务及操作顺序，仓库负责 Spring JDBC 查询、写入和行映射。文件、申请、审批与审计各有独立入口。会话与授权判断在 `security`，正文和预览在 `storage`，分级及问答逻辑按用途放在 `ai` 子包。共享请求、数据库记录和响应对象分别放入 `pojo.dto`、`pojo.entity` 和 `pojo.vo`，只在一个组件内部使用的辅助类型可保留在原类中。

以[审批服务](../backend/src/main/java/com/miyu/backend/service/impl/ApprovalServiceImpl.java)为例，先查申请以定位文件，锁定文件后再次读取申请。批复、直接授权和审计沿用同一事务。改动后同步[后端类与方法速查](../learning/05-后端基础与源码精读/类与方法速查.md)及受影响的函数讲义，按照[学习站维护说明](../learning/tools/README.md)重建离线站点。此次回归见[本地验收](security-acceptance.md#后端分层回归2026-12-13)。
