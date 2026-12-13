package com.miyu.backend.pojo.entity;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * 分享记录的内部视图。口令摘要只用于服务端核对，不可将本对象直接返回浏览器或写入日志。
 * 领取次数限制针对新凭证，已领取的凭证由访问时的授权检查决定是否可用。
 */
public record Share(UUID id, UUID file, UUID creator, String permission, String passwordHash, boolean watermark,
                    LocalDateTime created, LocalDateTime expiry, Integer max, long used, String revokedReason) {
    public boolean download() { return "DOWNLOAD".equals(permission); }

    public boolean exhausted() { return max != null && used >= max; }
}
