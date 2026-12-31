package com.miyu.backend.search;

import com.miyu.backend.exception.FileWorkflowException;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.repository.FileRepository;
import com.miyu.backend.repository.UserRepository;
import com.miyu.backend.search.EnterpriseModels.*;
import com.miyu.backend.search.SearchCatalog.Row;
import com.miyu.backend.utils.BusinessTime;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import static com.miyu.backend.search.EnterpriseModels.POLICY;
import static com.miyu.backend.search.SearchCatalog.*;
import static com.miyu.backend.search.SearchLifecycle.text;

/**
 * 仅处理“这个版本可否交给指定模型”这一项授权。独立于员工阅读、分享和审批文件的资格。
 * 先锁相关账号，再锁文件，最后才读写本次处理单。审批不等待云服务，所有外发由任务再次核对。
 */
@Service
@Profile("mysql")
@Transactional(isolation=Isolation.READ_COMMITTED)
public class AiProcessing {
    private final JdbcClient db;
    private final SearchCatalog catalog;
    private final FileRepository files;
    private final UserRepository users;
    private final SearchLifecycle life;
    private final SearchDocuments documents;
    private final BusinessTime time;
    private final ModelTransport cloud;

    public AiProcessing(JdbcClient db, SearchCatalog catalog, FileRepository files, UserRepository users,
                        SearchLifecycle life, SearchDocuments documents, BusinessTime time, ModelTransport cloud) {
        this.db=db;
        this.catalog=catalog;
        this.files=files;
        this.users=users;
        this.life=life;
        this.documents=documents;
        this.time=time;
        this.cloud=cloud;
    }

    private void check(UUID actor, String permission) {
        if (!users.lockForAuthorization(actor).permissions().contains(permission))
            throw new FileWorkflowException(403,"FORBIDDEN");
    }

    private Row lock(RequestContext call, UUID file, boolean ownerRequired) {
        check(call.actorId(),"MANAGE_FILES");
        var entry=files.findLockedFile(file).orElseThrow(SearchCatalog::missing);
        if (ownerRequired && !entry.info().owner().equals(call.actorId())) throw missing();
        return catalog.one(call.actorId(),file);
    }

    /** 阅读者可了解本机处理状态。申请编号、截止及办理入口只属于申请人。 */
    public State state(RequestContext call, UUID file) {
        return view(lock(call,file,false),call.actorId());
    }

    private State view(Row row, UUID actor) {
        boolean owner=actor.equals(row.owner());
        boolean loaded=documents.contains(row.generation());
        String state=row.state()==null || "READY".equals(row.state())&&!loaded ? "QUEUED" : row.state();
        boolean eligible=row.eligible() && loaded;
        String reason="QUEUED".equals(state)?"NOT_READY":row.eligibility();
        // 目录按业务时刻排除过期许可，唯一约束则要等后台正式结束该批次才释放。
        // 在两者之间不展示“可以申请”，也不泄漏旧申请编号。提交时会在同一把文件锁下再次调用本判断。
        boolean ending=owner && eligible && row.review()==null && db.sql(
                "SELECT EXISTS(SELECT 1 FROM file_ai_reviews WHERE active_file=?)")
                .param(text(row.id())).query(Boolean.class).single();
        String status="LOCAL_ONLY";
        // 重启重载只影响本次可检索范围。待审的申请仍然可以撤回，不应被显示成已开始处理。
        if (ending) reason="REVIEW_ENDING";
        else if ("PENDING".equals(row.approval())) status="PENDING";
        else if (row.approved() && "QUEUED".equals(state)) status="WAITING";
        else if (eligible) {
            if (row.approved()) {
                status=!cloud.enabled()?"DISABLED":switch (row.embedding()) {
                    case "READY" -> documents.hasVectors(row.generation())?"READY":"WAITING";
                    case "RUNNING" -> "RUNNING";
                    case "FAILED" -> "FAILED";
                    default -> "WAITING";
                };
            } else status=cloud.enabled()?"AVAILABLE":"DISABLED";
        }
        return new State(row.id(),row.version(),row.level(),row.generation(),POLICY,state,row.count(),status,reason,
                owner && eligible && row.review()==null && !ending,owner && row.generation()!=null && !"QUEUED".equals(state),
                owner ? row.review() : null,owner ? instant(row.expires()) : null);
    }

    public State rebuild(RequestContext call, UUID file, Rebuild request) {
        if (request==null || request.expectedGeneration()==null || request.expectedCurrentVersionId()==null) throw invalid();
        Row row=lock(call,file,true);
        if (!request.expectedGeneration().equals(row.generation()) || !request.expectedCurrentVersionId().equals(row.version())
                || !view(row,call.actorId()).canRebuild()) throw conflict("SOURCE_CHANGED");
        life.invalidate(call,file,"INDEX_REBUILT");
        life.queue(file,row.version(),row.level());
        life.record(call,"FILE_INDEX_REBUILD","SUCCESS",file,row.version(),row.review(),row.owner(),null);
        return view(catalog.one(call.actorId(),file),call.actorId());
    }

    private static void basis(UUID version, UUID generation, String level, String policy) {
        if (version==null || generation==null || level==null || policy==null || !ordinary(level)) throw invalid();
    }

    private static String reason(String value) {
        if (value==null || value.isBlank() || value.strip().length()>300 ||
                value.codePoints().anyMatch(Character::isISOControl)) throw invalid();
        return value.strip();
    }

    /** 操作号只在当前所有者之内去重。不得拿同一操作号替换文件、批次、用途或期限。 */
    public Review propose(RequestContext call, UUID file, Proposal input) {
        if (input==null || input.operationId()==null || input.expiresAt()==null) throw invalid();
        basis(input.expectedCurrentVersionId(),input.expectedGeneration(),input.expectedSecurityLevel(),input.expectedPolicy());
        String purpose=reason(input.reason());
        Instant expiry=input.expiresAt().truncatedTo(ChronoUnit.MICROS);
        if (expiry.isBefore(Instant.EPOCH) || expiry.isAfter(Instant.parse("9999-12-31T23:59:59Z"))) throw invalid();
        var until=LocalDateTime.ofInstant(expiry,ZoneOffset.UTC);
        users.lockOwner(call.actorId());
        Row row=lock(call,file,true);
        var previous=db.sql("SELECT id FROM file_ai_reviews WHERE applicant_id=? AND operation_id=?")
                .params(text(call.actorId()),text(input.operationId())).query(String.class).optional();
        if (previous.isPresent()) {
            var old=get(UUID.fromString(previous.get()));
            if (!old.fileId().equals(file) || !old.versionId().equals(input.expectedCurrentVersionId()) ||
                    !old.generation().equals(input.expectedGeneration()) || !old.policy().equals(input.expectedPolicy()) ||
                    !old.securityLevel().equals(input.expectedSecurityLevel()) || !purpose.equals(old.reason())
                    || !expiry.equals(old.expiresAt())) throw conflict("OPERATION_CONFLICT");
            return old;
        }
        if (!matches(row,input.expectedCurrentVersionId(),input.expectedGeneration(),input.expectedSecurityLevel(),input.expectedPolicy())
                || !view(row,call.actorId()).canRequest()) throw conflict("AI_POLICY_CHANGED");
        var now=time.now();
        if (!until.isAfter(now) || until.isAfter(now.plusDays(30))
                || (row.retention()!=null && until.isAfter(row.retention()))) throw invalid();
        var id=UUID.randomUUID();
        int changed=db.sql("""
                INSERT INTO file_ai_reviews(id,file_id,version_id,generation,sha256,security_level,policy,
                   applicant_id,operation_id,reason,requested_at,expires_at)
                SELECT ?,file_id,id,?,sha256,?,?,?,?,?,?,? FROM file_versions WHERE file_id=? AND id=?
                """).params(text(id),text(row.generation()),row.level(),POLICY,text(call.actorId()),text(input.operationId()),
                        purpose,now,until,text(file),text(row.version())).update();
        if (changed!=1) throw new IllegalStateException("找不到确定的文件版本");
        life.record(call,"FILE_AI_REQUEST","SUCCESS",file,row.version(),id,row.owner(),null);
        return get(id);
    }

    private static boolean matches(Row row, UUID version, UUID generation, String level, String policy) {
        return version.equals(row.version()) && generation.equals(row.generation()) && level.equals(row.level())
                && POLICY.equals(policy) && row.eligible() && row.ownerActive();
    }

    /** 仅把预读结果当作锁定目标。实际决定用拿到锁之后的记录，不能依据之前的列表状态自动批准。 */
    public Review decide(RequestContext call, UUID review, Decision input) {
        if (input==null || !("APPROVE".equals(input.decision()) || "REJECT".equals(input.decision()))) throw invalid();
        basis(input.expectedCurrentVersionId(),input.expectedGeneration(),input.expectedSecurityLevel(),input.expectedPolicy());
        boolean approve="APPROVE".equals(input.decision());
        String note=approve?null:reason(input.reason());
        if (!users.actor(call.actorId()).permissions().contains("APPROVE_ACCESS"))
            throw new FileWorkflowException(403,"FORBIDDEN");
        Review old=get(review);
        if (call.actorId().equals(old.applicantId())) throw new FileWorkflowException(403,"SELF_APPROVAL_FORBIDDEN");
        // 与角色调整、文件分享采用相同的账号字符序，不能先锁审批人、再反向等待管理员锁住的申请人。
        for (UUID actor:List.of(call.actorId(),old.applicantId()).stream()
                .sorted(Comparator.comparing(UUID::toString)).toList()) users.lockForAuthorization(actor);
        check(call.actorId(),"APPROVE_ACCESS");
        files.findLockedFile(old.fileId()).orElseThrow(() -> conflict("AI_POLICY_CHANGED"));
        Row row=catalog.current(old.fileId()).orElseThrow(() -> conflict("AI_POLICY_CHANGED"));
        if (!review.equals(row.review()) || !"PENDING".equals(row.approval())
                || !matches(row,input.expectedCurrentVersionId(),input.expectedGeneration(),
                        input.expectedSecurityLevel(),input.expectedPolicy())) throw conflict("AI_POLICY_CHANGED");
        var now=time.now();
        // 正常设置保留期已同步关闭越界申请。对旧库或竞争产生的不一致记录，再按当前期限兜底核对。
        // 重启后的 READY 只代表上次入库成功。原件尚未在本进程重验时，不得用旧审批页启动云端处理。
        // 驳回不触发模型请求，无需等待原件恢复。
        if (approve && !documents.contains(row.generation())) throw conflict("AI_POLICY_CHANGED");
        if (approve && row.retention()!=null && row.expires().isAfter(row.retention())) throw conflict("AI_POLICY_CHANGED");
        String result=approve?"APPROVED":"REJECTED";
        int changed=db.sql("""
                UPDATE file_ai_reviews SET status=?,decided_by=?,decided_at=?,rejection_reason=?
                WHERE id=? AND status='PENDING' AND expires_at>?
                """).params(result,text(call.actorId()),now,note,text(review),now).update();
        if (changed!=1) throw conflict("AI_POLICY_CHANGED");
        if (approve) {
            int queued=db.sql("UPDATE file_search_state SET embedding='WAITING',updated_at=? WHERE generation=? AND state='READY'")
                    .params(now,text(row.generation())).update();
            if (queued!=1) throw new IllegalStateException("批准对应的索引批次已改变");
        }
        life.record(call,"FILE_AI_"+result,"SUCCESS",row.id(),row.version(),review,row.owner(),null);
        return get(review);
    }

    public void withdraw(RequestContext call, UUID review) {
        check(call.actorId(),"MANAGE_FILES");
        var old=get(review);
        if (!call.actorId().equals(old.applicantId())) throw missing();
        var row=lock(call,old.fileId(),true);
        if (!review.equals(row.review())) throw conflict("AI_POLICY_CHANGED");
        life.invalidate(call,row.id(),"WITHDRAWN");
        life.queue(row.id(),row.version(),row.level());
    }

    private static final String FIELDS="""
            SELECT r.*,f.name,v.version_number,a.display_name,
                 CASE WHEN r.status IN ('PENDING','APPROVED') AND r.expires_at<=:now THEN 'EXPIRED'
                      ELSE r.status END AS effective_status
            """;
    private static final String FROM="""
            FROM file_ai_reviews r JOIN file_entries f ON f.id=r.file_id JOIN file_versions v ON v.id=r.version_id
            JOIN accounts a ON a.id=r.applicant_id
            """;

    private Review get(UUID review) {
        return db.sql(FIELDS+FROM+" WHERE r.id=:id").param("id",text(review)).param("now",time.now())
                .query(AiProcessing::read).optional().orElseThrow(SearchCatalog::missing);
    }

    private static final String PENDING="""
                JOIN file_search_state s ON s.generation=r.generation AND s.file_id=f.id AND s.state='READY'
                WHERE r.applicant_id<>:actor AND r.status='PENDING' AND r.policy=:policy AND s.policy=:policy
                AND r.expires_at>:now AND (f.retention_until IS NULL OR f.retention_until>:now)
                AND f.state='ACTIVE' AND f.current_version_id=r.version_id AND f.security_level=r.security_level
                AND v.integrity_status<>'FAILED' AND v.sha256=r.sha256 AND a.status='ACTIVE' AND NOT a.must_change_password
                AND EXISTS(SELECT 1 FROM account_roles ar JOIN role_permissions rp ON rp.role_id=ar.role_id
                           WHERE ar.account_id=a.id AND rp.permission_code='MANAGE_FILES')
                """;

    /** 工作台在同一快照内核验菜单和身份后取数量，审批页与提醒共用同一可见范围。 */
    public long pending(UUID actor, LocalDateTime now) {
        return db.sql("SELECT COUNT(*) "+FROM+PENDING).param("actor",text(actor)).param("now",now)
                .param("policy",POLICY).query(Long.class).single();
    }

    /**
     * 申请人只能按自己的操作编号或申请单核对。负责人核对已办决定必须同时满足单号和本人办理记录。
     * 在同一快照计算总数与分页，同时保留账号共享锁，避免其他负责人处理时显示矛盾的总数。
     */
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public Page<Review> list(RequestContext call, String scope, UUID reviewId, UUID operationId, int page, int size) {
        boolean mine="MINE".equals(scope);
        boolean submitted="SUBMITTED".equals(scope);
        boolean decided="DECIDED".equals(scope);
        if ((!mine && !submitted && !decided && !"PENDING".equals(scope))
                || submitted!=(operationId!=null) || !mine && decided!=(reviewId!=null)
                || page<1 || size<1 || size>100) throw invalid();
        check(call.actorId(),mine || submitted ? "MANAGE_FILES" : "APPROVE_ACCESS");
        var args=new HashMap<String,Object>();
        args.put("actor",text(call.actorId()));
        String source=FROM;
        if (mine || submitted) {
            source+=" WHERE r.applicant_id=:actor ";
            if (submitted) {
                source+=" AND r.operation_id=:operation ";
                args.put("operation",text(operationId));
            }
        } else if (decided) {
            source+=" WHERE r.decided_by=:actor AND r.decided_at IS NOT NULL ";
        } else {
            source+=PENDING;
            args.put("now",time.now());
            args.put("policy",POLICY);
        }
        if (reviewId!=null) {
            source+=" AND r.id=:review ";
            args.put("review",text(reviewId));
        }
        long total=db.sql("SELECT COUNT(*) "+source).params(args).query(Long.class).single();
        args.putIfAbsent("now",time.now());
        var rows=db.sql(FIELDS+source+" ORDER BY r.requested_at DESC,r.id LIMIT :limit OFFSET :offset")
                .params(args).param("limit",size).param("offset",(long)(page-1)*size).query(AiProcessing::read).list();
        return new Page<>(rows,page,size,total);
    }

    private static Instant instant(LocalDateTime value) { return value==null?null:value.toInstant(ZoneOffset.UTC); }
    private static Review read(ResultSet r,int ignored) throws SQLException {
        return new Review(id(r,"id"),id(r,"file_id"),id(r,"version_id"),id(r,"generation"),r.getString("policy"),
                r.getString("security_level"),r.getString("name"),r.getInt("version_number"),id(r,"applicant_id"),
                r.getString("display_name"),r.getString("reason"),r.getString("effective_status"),
                instant(r.getObject("requested_at",LocalDateTime.class)),instant(r.getObject("expires_at",LocalDateTime.class)),
                instant(r.getObject("decided_at",LocalDateTime.class)),r.getString("rejection_reason"));
    }
}
