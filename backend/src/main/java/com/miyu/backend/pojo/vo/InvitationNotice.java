package com.miyu.backend.pojo.vo;

import java.time.Instant;
import java.util.UUID;

/** 领取前仅允许本人看到分享发起人和领取条件。编号只做定位，不能代替口令、身份和临时凭证。 */
public record InvitationNotice(UUID shareId, String senderName, String senderCode, Instant createdAt,
        Instant expiresAt, String permission, boolean passwordRequired) {}
