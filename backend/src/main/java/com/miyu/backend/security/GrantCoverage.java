package com.miyu.backend.security;

import com.miyu.backend.pojo.entity.Grant;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;

/**
 * 归并指定时刻有效的直接授权。查看和下载可来自不同申请，各取连续覆盖当前时刻最久的一笔。
 * 有效区间的交集决定能否下载。此类不处理所有权、角色或邀请，调用者应另行核对。
 */
public record GrantCoverage(Grant view, Grant download) {
    public static GrantCoverage at(List<Grant> grants, LocalDateTime now) {
        var current = grants.stream().filter(g -> g.activeAt(now)).toList();
        return new GrantCoverage(
                current.stream().filter(Grant::view).max(Comparator.comparing(Grant::expiry)).orElse(null),
                current.stream().filter(Grant::download).max(Comparator.comparing(Grant::expiry)).orElse(null));
    }

    /** 单独的下载授权未失效时，补查看可能让下载再次可用。 */
    public Instant restoredDownload() {
        return view == null && download != null ? download.expiry().toInstant(ZoneOffset.UTC) : null;
    }

    /** 当前账号已通过可发现性和申请功能校验。仅排除重叠的待审动作，不阻断另一项的补申请。 */
    public List<List<String>> options(boolean pendingView, boolean pendingDownload) {
        if (view != null) return download == null && !pendingDownload ? List.of(List.of("DOWNLOAD")) : List.of();
        if (pendingView) return List.of();
        if (download != null || pendingDownload) return List.of(List.of("VIEW"));
        return List.of(List.of("VIEW"), List.of("VIEW", "DOWNLOAD"));
    }
}
