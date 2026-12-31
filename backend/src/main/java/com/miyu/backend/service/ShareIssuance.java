package com.miyu.backend.service;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.entity.ReviewRow;
import com.miyu.backend.pojo.entity.Share;
import com.miyu.backend.pojo.entity.ShareTarget;
import com.miyu.backend.pojo.vo.User;
import com.miyu.backend.repository.FileReviewRepository;
import com.miyu.backend.repository.ShareRepository;
import com.miyu.backend.repository.UserRepository;
import com.miyu.backend.security.ShareAuthority;
import com.miyu.backend.security.ShareCredentials;
import com.miyu.backend.service.ShareService.Input;
import com.miyu.backend.storage.UploadPolicy;
import com.miyu.backend.utils.BusinessTime;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * 普通分享与机密申请共用参数检查、版本锁、去重和正式邀请登记。由事务服务调用。
 * 审批人只能决定不可变的申请，不能在批准时替换原发起人、修改收件人、重设期限或读取链接。
 */
@Component
@Profile("mysql")
public class ShareIssuance {
    private final ShareRepository shares;
    private final FileReviewRepository reviews;
    private final ShareAuthority authority;
    private final UserRepository users;
    private final BusinessTime time;
    private final ShareCredentials credentials;

    public ShareIssuance(ShareRepository shares, FileReviewRepository reviews, ShareAuthority authority,
                         UserRepository users, BusinessTime time, ShareCredentials credentials) {
        this.shares=shares;
        this.reviews=reviews;
        this.authority=authority;
        this.users=users;
        this.time=time;
        this.credentials=credentials;
    }

    private record Plan(ShareTarget file, LocalDateTime now, LocalDateTime expiry, String hash) {
        @Override public String toString() { return "Plan[" + file.info().id() + "]"; }
    }
    public record Issued(Share share, ShareTarget file, String token) {
        @Override public String toString() { return "Issued[" + share.id() + "]"; }
    }

    /** 普通分享只在首次成功的响应中提供链接。 */
    public Issued direct(RequestContext call, Input input) {
        var plan=validate(call,input,false);
        var share=new Share(UUID.randomUUID(),input.fileId(),call.actorId(),input.permission(),plan.hash(),
                !Boolean.FALSE.equals(input.watermark()),plan.now(),plan.expiry(),input.maxAccessCount(),0,null);
        var token=register(call,share,input.inviteeIds(),input.operationId(),input.expectedCurrentVersionId());
        return new Issued(share,plan.file(),token);
    }

    /** 机密分享在申请阶段只写审批单，不生成链接、邀请或访问权限。 */
    public UUID propose(RequestContext call, Input input, String reason) {
        var plan=validate(call,input,true);
        var id=reviews.proposeShare(call,input,plan.hash(),reason,plan.now(),plan.expiry());
        reviews.audit(call,"SHARE_REVIEW_SUBMITTED","SUCCESS",input.fileId(),input.expectedCurrentVersionId(),
                id,call.actorId(),null,null,plan.now());
        return id;
    }

    private Plan validate(RequestContext call, Input input, boolean review) {
        if (input==null || input.fileId()==null || input.expectedCurrentVersionId()==null || input.operationId()==null
                || input.audience()==null || input.expiresAt()==null || input.inviteeIds()==null || input.inviteeIds().isEmpty()
                || input.inviteeIds().stream().anyMatch(Objects::isNull)
                || input.inviteeIds().size()!=new HashSet<>(input.inviteeIds()).size()
                || (!"PREVIEW".equals(input.permission()) && !"DOWNLOAD".equals(input.permission()))
                || (input.maxAccessCount()!=null && (input.maxAccessCount()<1 || input.maxAccessCount()>10000))
                || (input.password()!=null && !credentials.validPassword(input.password()))) throw error(400,"INVALID_INPUT");
        if (!"INVITED".equals(input.audience())) throw error(422,"POLICY_BLOCKED");
        boolean download="DOWNLOAD".equals(input.permission());
        var people=new HashSet<>(input.inviteeIds());
        people.add(call.actorId());
        shares.lockPeople(people,call.actorId());
        var target=shares.findFile(input.fileId(),true).orElseThrow(() -> error(404,"NOT_FOUND"));
        var now=time.now();
        if (!authority.continuous(input.fileId(),target.info().owner(),call.actorId(),download,now,now)) {
            throw refusal(call,input,review,403,"FORBIDDEN","NO_GRANT",now);
        }
        // 发起人账号锁串行化跨文件、跨入口的同一操作号。重复请求不再发放链接或创建第二张待办。
        requireUnused(call.actorId(),input.operationId());
        if (!input.expectedCurrentVersionId().equals(target.info().versionId())) {
            throw refusal(call,input,review,409,"VERSION_CHANGED","VERSION_CHANGED",now);
        }
        if (!target.allowed(now)
                || input.inviteeIds().stream().anyMatch(id -> id.equals(call.actorId()) || !eligible(id) || (review && !hasInbox(id)))) {
            throw refusal(call,input,review,422,"POLICY_BLOCKED","POLICY_BLOCKED",now);
        }
        boolean confidential="CONFIDENTIAL".equals(target.info().securityLevel());
        if (review!=confidential) {
            String code=confidential ? "SHARE_REVIEW_REQUIRED" : "STATE_CONFLICT";
            throw refusal(call,input,review,confidential?422:409,code,code,now);
        }
        if (!download && !UploadPolicy.canPreview(target.mediaType())) throw error(415,"PREVIEW_UNSUPPORTED");
        var expiry=LocalDateTime.ofInstant(input.expiresAt().truncatedTo(ChronoUnit.MICROS),ZoneOffset.UTC);
        if (!expiry.isAfter(now) || expiry.isAfter(now.plusDays(ShareService.MAX_DAYS))) throw error(422,"SHARE_EXPIRY_INVALID");
        var encoded = credentials.encode(input.password());
        // 口令计算可能跨过邀请、文件或授权期限。使用最终确认时间登记，不能用早先快照签发过期邀请。
        var checked = time.now();
        if (!checked.isBefore(expiry)) throw error(422,"SHARE_EXPIRY_INVALID");
        if (!target.allowed(checked)) throw refusal(call,input,review,422,"POLICY_BLOCKED","POLICY_BLOCKED",checked);
        if (!authority.continuous(input.fileId(),target.info().owner(),call.actorId(),download,now,checked)) {
            throw refusal(call,input,review,403,"FORBIDDEN","NO_GRANT",checked);
        }
        return new Plan(target,checked,expiry,encoded);
    }

    /** 机密邀请不会交付可转发的原始链接，须确保成员能通过本人工作台找到它。 */
    private boolean hasInbox(UUID person) {
        var menus = users.menus(person);
        return menus.contains("FILES") || menus.contains("SHARES");
    }

    private boolean eligible(UUID person) {
        return users.active(person) && authority.canWorkWithFiles(person);
    }

    /** 所有检查都限定在本人身份内，绝不按孤立的操作号返回其他用户的结果。 */
    public void requireUnused(UUID actor, UUID operation) {
        reviews.findOperation(actor,operation).ifPresent(id -> {
            throw new FileWorkflowException(409,"FILE_REVIEW_EXISTS",Map.of("reviewId",id));
        });
        shares.findOperation(actor,operation).ifPresent(id -> {
            throw new FileWorkflowException(409,"SHARE_ALREADY_CREATED",Map.of("shareId",id));
        });
    }

    /**
     * 仅由已锁定审批单的决定流程调用。批准从当前时刻生效，不能补足等待期间发起人已经中断的授权。
     * 链接摘要满足原表约束，但随机原值随注册结束丢弃。发起人和审核人都不能代收件人领取。
     */
    public UUID approve(RequestContext call, ReviewRow row, ShareTarget file, LocalDateTime now) {
        var review=row.view();
        UUID creator=review.applicant().id();
        boolean download="DOWNLOAD".equals(review.permission());
        var recipients=review.invitees().stream().map(User::id).toList();
        if (!"SHARE".equals(review.kind()) || !"PENDING".equals(review.status()) || !"CONFIDENTIAL".equals(file.info().securityLevel())
                || recipients.isEmpty() || recipients.contains(call.actorId()) || creator.equals(call.actorId())
                || recipients.stream().anyMatch(id -> !eligible(id) || !hasInbox(id)) || !eligible(creator)
                || !authority.continuous(review.fileId(),file.info().owner(),creator,download,
                        LocalDateTime.ofInstant(review.createdAt(),ZoneOffset.UTC),now)
                || !review.expiresAt().isAfter(now.toInstant(ZoneOffset.UTC))
                || (!download && !UploadPolicy.canPreview(file.mediaType()))) throw error(409,"STATE_CONFLICT");
        var share=new Share(UUID.randomUUID(),review.fileId(),creator,review.permission(),row.passwordHash(),review.watermark(),
                now,LocalDateTime.ofInstant(review.expiresAt(),ZoneOffset.UTC),review.maxAccessCount(),0,null);
        register(call,share,recipients,row.operation(),review.versionId());
        return share.id();
    }

    private String register(RequestContext call, Share share, List<UUID> recipients, UUID operation, UUID version) {
        var token=credentials.mint();
        shares.insert(share,credentials.digest(token),operation,version);
        for (var recipient : recipients) {
            shares.invite(share.id(),recipient);
            authority.audit(call,"SHARE_CREATED","SUCCESS",share.file(),share.id(),recipient,null,null,share.download(),
                    share.expiry(),share.created());
        }
        return token;
    }

    private FileWorkflowException refusal(RequestContext call, Input in, boolean review, int status, String code,
                                          String reason, LocalDateTime now) {
        authority.audit(call,review?"SHARE_REVIEW_SUBMITTED":"SHARE_CREATED","DENIED",in.fileId(),null,call.actorId(),
                null,reason,"DOWNLOAD".equals(in.permission()),null,now);
        return error(status,code);
    }

    private static FileWorkflowException error(int status, String code) { return new FileWorkflowException(status,code); }
}
