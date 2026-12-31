package com.miyu.backend.service;

import com.miyu.backend.search.SearchLifecycle;
import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.entity.ReviewRow;
import com.miyu.backend.pojo.entity.ShareTarget;
import com.miyu.backend.pojo.vo.FileReview;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.repository.FileReviewRepository;
import com.miyu.backend.repository.ShareRepository;
import com.miyu.backend.repository.UserRepository;
import com.miyu.backend.security.FileAccessPolicy;
import com.miyu.backend.utils.BusinessTime;
import java.time.LocalDateTime;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 机密分享与密级调整共用的审批流程。访问权申请仍只由 ApprovalService 处理。
 * 批准唯一不可变的版本与范围，从不接受客户端补写的收件人、期限或授予动作。
 */
@Service
@Profile("mysql")
@Transactional(isolation=Isolation.READ_COMMITTED, noRollbackFor=FileWorkflowException.class)
public class FileReviewService {
    private static final List<String> LEVELS=List.of("PUBLIC","INTERNAL","CONFIDENTIAL","RESTRICTED");
    private final SearchLifecycle search;
    private final FileReviewRepository reviews;
    private final ShareRepository shares;
    private final ShareIssuance issuance;
    private final UserRepository users;
    private final FileAccessPolicy access;
    private final BusinessTime time;

    public FileReviewService(FileReviewRepository reviews, ShareRepository shares, ShareIssuance issuance,
                             UserRepository users, FileAccessPolicy access, BusinessTime time, SearchLifecycle search) {
        this.search=search;
        this.reviews=reviews;
        this.shares=shares;
        this.issuance=issuance;
        this.users=users;
        this.access=access;
        this.time=time;
    }

    /** 说明用于人工判断，不进入通用日志或审计。 */
    public record ShareProposal(ShareService.Input share, String reason) {}
    public record LevelProposal(UUID expectedCurrentVersionId, String expectedSecurityLevel, UUID operationId, String targetLevel, String reason) {}
    public record Decision(String decision, UUID expectedCurrentVersionId, String comment) {}

    public FileReview propose(RequestContext call, ShareProposal input) {
        UUID id=issuance.propose(call,input.share(),explanation(input.reason(),true));
        return receipt(id);
    }

    public FileReview lower(RequestContext call, UUID fileId, LevelProposal input) {
        if (input.expectedCurrentVersionId()==null || input.expectedSecurityLevel()==null
                || !LEVELS.contains(input.expectedSecurityLevel()) || input.operationId()==null || input.targetLevel()==null
                || !LEVELS.contains(input.targetLevel())) throw invalid();
        String reason=explanation(input.reason(),true);
        users.lockOwner(call.actorId());
        access.requirePermission(call,"MANAGE_FILES");
        var file=access.lockedFile(call,fileId,"LEVEL_REVIEW_SUBMITTED");
        var now=time.now();
        if (!call.actorId().equals(file.info().owner()) || shares.pastRetention(fileId,now)) throw missing();
        issuance.requireUnused(call.actorId(),input.operationId());
        if (!input.expectedCurrentVersionId().equals(file.info().versionId())
                || !input.expectedSecurityLevel().equals(file.info().securityLevel())) throw conflict("VERSION_CHANGED");
        if (LEVELS.indexOf(input.targetLevel())>=LEVELS.indexOf(file.info().securityLevel())) throw invalid();
        if (reviews.lowering(fileId)) throw conflict("FILE_REVIEW_EXISTS");
        var id=reviews.proposeLevel(call,fileId,file.info().versionId(),input.operationId(),file.info().securityLevel(),
                input.targetLevel(),reason,now);
        reviews.audit(call,"LEVEL_REVIEW_SUBMITTED","SUCCESS",fileId,file.info().versionId(),id,call.actorId(),null,null,now);
        return receipt(id);
    }

    /** 服务内的本人查询与队列查询不传审批回执编号，仍沿用同一套权限和范围判断。 */
    @Transactional(isolation=Isolation.REPEATABLE_READ,readOnly=true)
    public Page<FileReview> list(RequestContext call, String scope, UUID operation, int page, int size) {
        return list(call,scope,operation,null,page,size);
    }

    /**
     * 本人申请使用发起时的操作号。审批回执只能按确切的原单编号核对，并按当前人的决定者身份过滤。
     * 两种编号不能混用，不允许通过审批人的查询反推其他人的决定或未决状态。
     */
    @Transactional(isolation=Isolation.REPEATABLE_READ,readOnly=true)
    public Page<FileReview> list(RequestContext call, String scope, UUID operation, UUID review, int page, int size) {
        boolean personal = "MINE".equals(scope) || "RECENT".equals(scope);
        boolean receipt = "DECIDED".equals(scope);
        if ((!personal && !receipt && !"PENDING".equals(scope)) || (operation!=null && !"MINE".equals(scope))
                || receipt != (review!=null)) throw invalid();
        access.requirePermission(call,personal ? "MANAGE_FILES" : "APPROVE_ACCESS");
        return reviews.list(call.actorId(),scope,operation,review,time.now(),page,size);
    }

    private record Locked(ReviewRow row, ShareTarget file, LocalDateTime at) {}

    /** 预读只用于定位。等锁期间岗位、版本和审批状态都可能变化，做决定前须在锁内重新读取。 */
    private Locked lock(RequestContext call, UUID id, boolean withdraw) {
        var draft=reviews.read(id,false,time.now()).orElseThrow(FileReviewService::missing).view();
        UUID applicant=draft.applicant().id();
        if (withdraw && !applicant.equals(call.actorId())) throw missing();
        var people=new HashSet<UUID>();
        people.add(applicant);
        people.add(call.actorId());
        draft.invitees().forEach(member -> people.add(member.id()));
        shares.lockPeople(people,applicant);
        access.requirePermission(call,withdraw?"MANAGE_FILES":"APPROVE_ACCESS");
        var file=shares.findFile(draft.fileId(),true).orElseThrow(FileReviewService::missing);
        var now=time.now();
        var row=reviews.read(id,true,now).orElseThrow(FileReviewService::missing);
        var current=row.view();
        if (!withdraw && (applicant.equals(call.actorId()) ||
                current.invitees().stream().anyMatch(person -> person.id().equals(call.actorId())))) {
            reviews.audit(call,"FILE_REVIEW_DECIDED","DENIED",draft.fileId(),draft.versionId(),id,applicant,
                    null,"SELF_APPROVAL_FORBIDDEN",now);
            throw new FileWorkflowException(403,"SELF_APPROVAL_FORBIDDEN");
        }
        if ("EXPIRED".equals(current.status())) {
            reviews.expire(current.fileId(),id,current.versionId(),applicant,now);
        }
        if (!"PENDING".equals(current.status())) throw conflict("REQUEST_DECIDED");
        return new Locked(row,file,now);
    }

    /** 每份申请独立提交。与换版、审批一致地先锁文件再锁申请，延迟调度不延长可批准期限。 */
    public void expire(FileReviewRepository.Expiring candidate) {
        if (shares.findFile(candidate.file(),true).isEmpty()) return;
        var now = time.now();
        var row = reviews.read(candidate.review(),true,now).orElse(null);
        if (row == null || !candidate.file().equals(row.view().fileId()) || !"EXPIRED".equals(row.view().status())) return;
        reviews.expire(candidate.file(),candidate.review(),row.view().versionId(),row.view().applicant().id(),now);
    }

    /** 撤回仅关闭本人的申请。已批准的分享应从分享管理单独撤销。 */
    public void withdraw(RequestContext call, UUID id) {
        var locked=lock(call,id,true);
        complete(call,locked,"WITHDRAWN",null,null);
    }

    public FileReview decide(RequestContext call, UUID id, Decision input) {
        boolean approve="APPROVE".equals(input.decision());
        if ((!approve && !"REJECT".equals(input.decision())) || input.expectedCurrentVersionId()==null) throw invalid();
        String comment=explanation(input.comment(),!approve);
        var locked=lock(call,id,false);
        var request=locked.row().view();
        var file=locked.file();
        var now=locked.at();
        if (!request.versionId().equals(input.expectedCurrentVersionId())) throw conflict("VERSION_CHANGED");
        if (!approve) {
            complete(call,locked,"REJECTED",comment,null);
            return receipt(id);
        }

        // 有效性变化时结束旧申请并明确拒绝本次批准。业务冲突保留关闭记录，基础设施错误整笔回滚。
        if (!"ACTIVE".equals(file.state()) || !request.versionId().equals(file.info().versionId())
                || !request.securityLevel().equals(file.info().securityLevel())
                || shares.pastRetention(request.fileId(),now) || !users.active(request.applicant().id())
                || !users.canReceiveGrant(request.applicant().id())) {
            complete(call,locked,"CLOSED","STATE_CONFLICT",null);
            throw conflict("STATE_CONFLICT");
        }
        if ("SHARE".equals(request.kind())) {
            UUID share;
            try {
                share=issuance.approve(call,locked.row(),file,now);
            } catch (FileWorkflowException invalid) {
                complete(call,locked,"CLOSED","STATE_CONFLICT",null);
                throw invalid;
            }
            complete(call,locked,"APPROVED",comment,share);
        } else {
            if (!file.info().owner().equals(request.applicant().id())) throw conflict("STATE_CONFLICT");
            search.invalidate(call,request.fileId(),"LEVEL_CHANGED");
            reviews.setLevel(request.fileId(),request.versionId(),request.targetLevel(),now);
            complete(call,locked,"APPROVED",comment,null);
            // 其他机密申请的审批依据已经变化，禁止据此直接发送。已撤销的邀请和 ACL 永不恢复。
            reviews.closePending(call,request.fileId(),null,"LEVEL_CHANGED",now);
        }
        return receipt(id);
    }

    private void complete(RequestContext call, Locked locked, String status, String note, UUID share) {
        FileReview r=locked.row().view();
        reviews.finish(r.id(),status,call.actorId(),note,share,locked.at());
        String action=("SHARE".equals(r.kind())?"SHARE_REVIEW_":"LEVEL_REVIEW_")+status;
        reviews.audit(call,action,"SUCCESS",r.fileId(),r.versionId(),r.id(),r.applicant().id(),share,
                "CLOSED".equals(status)?note:null,locked.at());
    }

    private FileReview receipt(UUID id) {
        // 成功回执必须读取本事务的真实记录。此处缺少记录属于意外错误，需要回滚全部变更。
        return reviews.read(id,false,time.now()).orElseThrow().view();
    }

    private static String explanation(String text, boolean required) {
        if (text==null || text.isBlank()) {
            if (required) throw invalid();
            return null;
        }
        if (text.length()>500 || text.indexOf('\0')>=0) throw invalid();
        return text.strip();
    }

    private static FileWorkflowException invalid() { return new FileWorkflowException(400,"INVALID_INPUT"); }
    private static FileWorkflowException missing() { return new FileWorkflowException(404,"NOT_FOUND"); }
    private static FileWorkflowException conflict(String reason) { return new FileWorkflowException(409,reason); }
}
