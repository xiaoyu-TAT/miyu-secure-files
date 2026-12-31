package com.miyu.backend.service;

import com.miyu.backend.enums.AccessScope;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.dto.ReviewFilter;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.pojo.vo.RequestView;
import java.util.UUID;

/** 处理申请资格、并发去重及本人和审批队列的可见范围。 */
public interface AccessRequestService {
    /** 只允许申请人撤回尚未批复的本人申请。 */
    RequestView withdraw(RequestContext call, UUID request);

    /**
     * 在文件锁内校验权限与重复申请，返回新申请编号。
     * view、download 分别表示申请查看和下载，至少选择一项。reason 为申请理由，同一动作待审时返回 409。
     */
    UUID request(RequestContext call, UUID fileId, boolean view, boolean download, String reason);

    /** 交接页绑定所见版本。普通文件入口保留原来的实时资格校验和重新申请能力。 */
    UUID request(RequestContext call, UUID fileId, boolean view, boolean download, String reason, UUID noticeVersionId);

    /** 按当前账号权限选择本人或审批队列。 */
    Page<RequestView> requests(RequestContext call, AccessScope scope, String status, UUID file,
            ReviewFilter filter, int page, int size);

    /** 申请详情只允许申请人或具备审批权限的账号查看。 */
    RequestView detail(RequestContext call, UUID id);

    /** 提交后按申请人视角回读，避免审批人身份扩大响应范围。 */
    RequestView submitted(RequestContext call, UUID id);
}
