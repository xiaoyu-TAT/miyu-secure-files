package com.miyu.backend.pojo.vo;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 审计列表中的一条事件。AuditRepository.auditRow 按以下顺序组装，AuditController 分页返回。
 * 例如管理员批准一份申请时，操作人是管理员，目标是文件，受影响的账号是申请人。
 * 只有相应业务发生时才填写关联编号。无关的可选字段留空，集合返回空列表。
 */
public record AuditView(
        // 一条审计记录描述谁在什么时候执行了什么操作
        UUID id,                                     // 审计事件 ID，每条记录都有独立编号
        String category,                             // 事件类别，例如 FILE 文件操作、PERMISSION 权限操作
        String action,                               // 具体动作，例如 ACCESS_REQUEST_APPROVED 表示批准申请
        String actorName,                            // 操作人的显示名，由查询时的账号资料取得
        String targetName,                           // 操作对象的名称，根据事件取角色名或文件名
        String sourceIp,                             // 发起操作的客户端 IP 地址
        Instant occurredAt,                          // 操作发生的时间点
        String outcome,                              // 执行结果，SUCCESS 成功、DENIED 拒绝、FAILURE 失败
        String risk,                                 // 事件的风险等级，供审计列表筛选
        UUID requestId,                              // 本次接口调用的追踪号，可与响应头 X-Request-Id 对照
        String detail,                               // 详情字段，当前查询固定返回空字符串，不回传自由文本

        // 关联业务对象。一次申请可以经历多次调用，产生多条审计记录
        UUID actorId,                                // 实际执行操作的账号 ID，例如审批人，身份未知时可为空
        UUID targetId,                               // 文件相关事件指向的文件 ID，角色策略另用 policyRoleId
        UUID accessRequestId,                        // 访问申请单 ID，提交和审批同一份申请时共用此编号
        UUID aclId,                                  // 直接授权 ID，批准申请时生成，后续撤权可据此追溯
        UUID versionId,                             // 交付版本，历史未知时为空
        Integer previewPage,                        // PDF 预览实际页数
        UUID sourceVersionId,                       // 恢复历史版本所引用的原始版本号
        UUID checkId,                               // 版本校验任务号
        UUID alertId,                               // 处置记录编号
        UUID viewAclId,                             // 与主动作同时命中的查看授权
        UUID viewAccessRequestId,                   // 查看授权对应的申请
        UUID aiReviewId,                             // 独立云端处理单，不能当作分享权限
        UUID destructionReviewId,                    // 归档销毁单，串联审批、进度与最终清理
        UUID fileReviewId,                           // 机密分享或降低密级审批单号，不是访问申请号或分享凭证
        UUID shareId,                                // 分享记录的内部编号，不包含可访问文件的凭证
        UUID subjectId,                              // 受操作影响的账号 ID，例如审批中的申请人或被撤销邀请的收件人
        String reasonCode,                           // 判定原因代码，例如 ACL_EXPIRED 表示直接授权已过期
        List<String> permissions,                    // 事件发生时涉及的文件动作或角色功能权限，无相关权限时为空列表
        Instant expiresAt,                           // 关联业务的截止时间，例如授权期限或本机分级建议的失效时间

        // 上传与分级。建议和最终确认分别记录
        String classificationStatus,                 // 分级建议状态，区分可用、不可用和未请求
        String confirmedSecurityLevel,               // 上传者最终确认的文件密级，可能与建议不同
        UUID classificationRequestId,                // 上传时引用的那次分级建议请求号

        // 知识库问答与资料管理。保留来源编号，避免复制原文
        String knowledgeScope,                       // 本次问答或管理操作所属的知识库范围
        List<AuditKnowledgeSource> knowledgeSources, // 关联的来源文件或校园文档及其版本，未关联时为空列表

        // 角色策略。按事件发生时的版本解释权限变化
        String policyRoleId,                         // 本次策略调整涉及的角色代码
        Long policyVersion,                          // 记录事件时的策略版本号，用于区分同一角色的多次调整
        List<String> policyMenus,                    // 策略保存时的菜单
        Integer exportRows,                          // 成功生成 CSV 的数据条数，不含表头
        List<String> exportFilters                   // 导出时匹配条件的维度，不含实际输入
) {}
