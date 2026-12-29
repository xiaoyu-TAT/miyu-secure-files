# 开发与验收

[中文介绍](../README.md) · [English](../README.en.md) · [项目约定](../AGENTS.md)

## 从业务规则走到工作台

1. 在[业务规格](business-analysis.md)明确操作者、对象、可见范围、期限、状态和拒绝结果。区分有效规则与备选方案，记录影响授权或文件保存方式的决定。
2. 同步[接口契约](api-contract.md)与 [OpenAPI](openapi.yaml)。考虑旧版本响应、同一动作重复提交、跨用户访问和写入结果不明时的恢复路径。
3. 在[迁移目录](../backend/src/main/resources/db/migration/)追加版本。只让迁移账号改表，业务账号按需访问。保存旧环境恢复点，在一次性 MySQL 验证全新安装和升级。
4. 沿控制器、领域服务、数据查询、Vue 页面实现完整动作。关键分支写中文注释，特别说明服务端复核、锁顺序、审计关联和失败时如何清除页面的旧内容。
5. 先测允许与拒绝，再测状态变化。用另一个身份独立验收，保存[脱敏记录](security-acceptance.md)。浏览器合成响应、真实 HTTPS、数据库和恢复演练分别记录。

## 阅读代码

| 入口 | 建议跟踪的行为 |
|---|---|
| [同源路由与会话](../backend/src/main/java/com/miyu/backend/config/LocalWebConfiguration.java) | 一次浏览器请求怎样进入 HTTPS 工作台，如何绑定当前用户和请求编号 |
| [文件读写](../backend/src/main/java/com/miyu/backend/service/impl/FileServiceImpl.java) | 上传校验、配额、加密存储和查看权核对 |
| [多选上传](../frontend/src/components/UploadQueue.vue) | 按文件独立核对回执、暂停发送、处理重名和待核对状态 |
| [普通与分享预览](../frontend/src/components/DocumentPreview.vue) | 区分本地缩放和按页重新鉴权，退出时清理临时地址并归还焦点 |
| [审批](../backend/src/main/java/com/miyu/backend/service/impl/ApprovalServiceImpl.java) | 按文件锁复读待审单，授予缺失的动作，写入批复与审计 |
| [版本与回收](../backend/src/main/java/com/miyu/backend/service/impl/LifecycleServiceImpl.java) | 改版时旧邀请为什么失效，恢复如何保留版本而避免旧授权复活 |
| [分享](../backend/src/main/java/com/miyu/backend/service/impl/ShareServiceImpl.java) | 检查收件人、领取额度及单独撤销 |
| [前端工作台](../frontend/src/components/LiveWorkspace.vue) | 权限变化、路由、异常反馈以及何时清除过期数据 |
| [请求封装](../frontend/src/api/workflow.ts) | 契约、会话轮换、文件交付与错误映射 |

## 验收要求

按[统一验证与任务交接](verification.md)选择检查范围。交付时标出独立工作副本、基线、允许改动的文件、实际变更、测试结论和未测项。先核实失败能被检查器发现，再委派独立任务。

- 首次上传、换版及恢复成新版都经过[本机检测](../backend/local/antivirus/README.md)。分别验证可用、策略拒绝和检测故障，核对失败请求没有写入新版本或密文。
- 重要链路至少覆盖上传、无权拒绝、申请、批准、取件、到期、撤销与事件回查。新正文入口纳入 [ContentSecurityTests](../backend/src/test/java/com/miyu/backend/security/ContentSecurityTests.java) 与 [SecurityTransportDrill](../backend/src/test/java/com/miyu/backend/security/SecurityTransportDrill.java)。
- 使用隔离的合成资料。报告只保留计数、版本、时间和必要的业务编号。禁止收集口令、分享地址、凭证、原文及原始浏览器记录。
- 准备步骤、构建和复验命令见[本地运行指南](local-development.md)。历史测评的对象与当前构建分开，不能从一次回归推导整站合规结论。
