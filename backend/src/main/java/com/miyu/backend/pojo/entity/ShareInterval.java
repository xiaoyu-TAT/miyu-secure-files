package com.miyu.backend.pojo.entity;

import java.time.LocalDateTime;

/** 一段直接授权历史。结束时刻取到期与撤权的较早者，分享服务按每个动作分别判断连续性。 */
public record ShareInterval(
        LocalDateTime from,  // 授权生效时间（UTC）
        LocalDateTime until, // 有效区间的终点（UTC），不包含这一时刻
        boolean view,        // 这段时间是否允许查看
        boolean share,       // 这段时间是否允许创建分享
        boolean download     // 这段时间是否允许下载
) {
    /** 按动作取出这一段是否有权，供分享服务拼接连续区间。无法识别的动作一律不授予。 */
    public boolean grants(String permission) {
        return switch (permission) {
            case "VIEW" -> view;
            case "SHARE" -> share;
            case "DOWNLOAD" -> download;
            default -> false;
        };
    }
}
