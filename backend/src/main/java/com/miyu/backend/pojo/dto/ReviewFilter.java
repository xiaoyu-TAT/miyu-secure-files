package com.miyu.backend.pojo.dto;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.utils.SearchTerm;
import java.util.Set;

/**
 * 审批队列筛选。将范围校验放在取得审批权限之后，避免用条件错误泄露受限队列信息。
 * 等待时长描述未处理申请，到期天数只指向该笔批复产生的授权，二者不混用。
 */
public record ReviewFilter(String query, String action, Integer waitingHours, Integer expiresWithinDays, String sort) {
    public static final ReviewFilter ALL = new ReviewFilter("", null, null, null, "NEWEST");

    /** 过滤项有固定的可选值，关键词保留字面标点。非审批视角只能使用默认条件。 */
    public ReviewFilter checked(boolean review, String status) {
        var normalized = new ReviewFilter(SearchTerm.normalize(query), action, waitingHours, expiresWithinDays, sort);
        if ((!review && !normalized.equals(ALL))
                || !Set.of("NEWEST", "OLDEST").contains(sort)
                || (action != null && !Set.of("VIEW", "DOWNLOAD", "VIEW_DOWNLOAD").contains(action))
                || (waitingHours != null && (!"PENDING".equals(status) || !Set.of(24, 72, 168).contains(waitingHours)))
                || (expiresWithinDays != null && (!"APPROVED".equals(status) || !Set.of(1, 3, 7).contains(expiresWithinDays)))) {
            throw new FileWorkflowException(400, "INVALID_INPUT");
        }
        return normalized;
    }
}
