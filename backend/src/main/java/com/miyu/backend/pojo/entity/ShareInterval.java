package com.miyu.backend.pojo.entity;

import java.time.LocalDateTime;

/** 一段直接授权历史。结束时刻取到期与撤权的较早者，分享服务按每个动作分别判断连续性。 */
public record ShareInterval(LocalDateTime from, LocalDateTime until, boolean view, boolean share, boolean download) {
    public boolean grants(String permission) {
        return switch (permission) {
            case "VIEW" -> view;
            case "SHARE" -> share;
            case "DOWNLOAD" -> download;
            default -> false;
        };
    }
}
