package com.miyu.backend.repository;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.entity.ReviewRow;
import com.miyu.backend.pojo.vo.FileReview;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.pojo.vo.User;
import com.miyu.backend.service.ShareService;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import static com.miyu.backend.repository.QuerySupport.*;

/**
 * 文件审批和正式邀请使用不同的表。申请人、用途、版本和收件人在创建后不再编辑，
 * 由服务在同一事务中核对资格、创建正式分享并登记处理结果。
 */
@Repository
@Profile("mysql")
public class FileReviewRepository {
    private final JdbcClient db;

    public FileReviewRepository(JdbcClient db) { this.db = db; }

    private static final String FIELDS = """
            SELECT r.id,r.kind,r.status,r.file_id,r.version_id,r.applicant_id,r.reason,r.security_level,r.target_level,
                r.permission,r.expires_at,r.max_access_count,r.watermark,r.password_required,r.created_at,r.decided_at,
                r.decision_comment,r.share_id,f.name,v.version_number,a.display_name,a.member_number
            """;
    private static final String JOIN = """
            FROM file_reviews r JOIN accounts a ON a.id=r.applicant_id JOIN file_entries f ON f.id=r.file_id
            JOIN file_versions v ON v.id=r.version_id AND v.file_id=r.file_id
            """;
    // 待审队列、提醒与单笔审批的可见性保持一致。申请人和受益收件人均不能审批。
    private static final String PENDING = """
            WHERE r.status='PENDING' AND r.applicant_id<>:actor AND (r.expires_at IS NULL OR r.expires_at>:now)
                AND f.state='ACTIVE' AND f.current_version_id=r.version_id AND f.security_level=r.security_level
                AND (f.retention_until IS NULL OR f.retention_until>:now)
                AND NOT EXISTS (SELECT 1 FROM file_review_invitees m WHERE m.review_id=r.id AND m.invitee_id=:actor)
            """;

    public long pending(UUID actor, LocalDateTime now) {
        return db.sql("SELECT COUNT(*) " + JOIN + PENDING).param("actor",text(actor)).param("now",now)
                .query(Long.class).single();
    }

    // 同一段条件供铃铛计数和点击后的列表使用。尚未被定时任务更新的过期单，也在截止瞬间计入。
    private static final String RECENT = """
            WHERE r.applicant_id=:actor AND (
                r.status IN ('APPROVED','REJECTED','CLOSED','EXPIRED') AND r.decided_at>:since AND r.decided_at<=:now
                OR r.status='PENDING' AND r.expires_at>:since AND r.expires_at<=:now)
            """;

    public long updates(UUID actor, LocalDateTime now) {
        return db.sql("SELECT COUNT(*) FROM file_reviews r " + RECENT)
                .param("actor",text(actor)).param("since",now.minusDays(7)).param("now",now).query(Long.class).single();
    }

    /** 先过滤自己能看的记录再计数和分页。近期结果按处理时间排序，未持久化的过期单取原截止时间。 */
    public Page<FileReview> list(UUID actor, String scope, UUID operation, UUID review, LocalDateTime now, int page, int size) {
        var args = new HashMap<String,Object>();
        args.put("actor",text(actor));
        String order = "r.created_at DESC,r.id";
        String where;
        switch (scope) {
            case "PENDING" -> {
                args.put("now",now);
                where = PENDING;
            }
            case "MINE" -> {
                where = " WHERE r.applicant_id=:actor ";
                if (operation != null) {
                    where += " AND r.operation_id=:op ";
                    args.put("op",text(operation));
                }
            }
            case "RECENT" -> {
                args.put("now",now);
                args.put("since",now.minusDays(7));
                where = RECENT;
                order = "COALESCE(r.decided_at,r.expires_at) DESC,r.id";
            }
            case "DECIDED" -> {
                // 调用者须同时是这笔单的决定人。没有命中时始终返回相同的空页。
                where = " WHERE r.id=:id AND r.decided_by=:actor AND r.status IN ('APPROVED','REJECTED') ";
                args.put("id",text(review));
            }
            default -> throw new IllegalArgumentException("未知的文件审批查询范围");
        }
        var slice = paged(db,FIELDS,JOIN + where,order,args,page,size,(r,n) -> view(r,now));
        var members = members(slice.items().stream().filter(x -> "SHARE".equals(x.kind())).map(FileReview::id).toList());
        // 只有当前有效待审单需要给主管看文件名。历史回执不能披露审批后才更改的文件名。
        boolean pending = "PENDING".equals(scope);
        var visible = pending ? Set.<UUID>of() : visibleFiles(db,actor,slice.items().stream().map(FileReview::fileId).toList(),now);
        var items = slice.items().stream().map(x -> x.withMembers(members.getOrDefault(x.id(),List.of()),
                pending || visible.contains(x.fileId()))).toList();
        return new Page<>(items,page,size,slice.total());
    }

    /** 先只读定位成员与文件，再按账号、文件、审批单顺序加锁。只有持锁复核时需要读取口令校验值。 */
    public Optional<ReviewRow> read(UUID review, boolean lock, LocalDateTime now) {
        var sql = FIELDS + ", r.operation_id, " + (lock ? "r.password_hash" : "NULL AS password_hash") + " " + JOIN +
                " WHERE r.id=?" + (lock ? " FOR UPDATE OF r" : "");
        var row = db.sql(sql).param(text(review)).query((rs,n) ->
                new ReviewRow(view(rs,now),id(rs,"operation_id"),rs.getString("password_hash"))).optional();
        if (row.isEmpty()) return row;
        var item = row.get();
        List<User> people = members(List.of(review)).getOrDefault(review,List.of());
        return Optional.of(new ReviewRow(item.view().withMembers(people),item.operation(),item.passwordHash()));
    }

    private FileReview view(ResultSet row, LocalDateTime now) throws SQLException {
        String status = row.getString("status");
        var expiry = instant(row,"expires_at");
        if ("PENDING".equals(status) && expiry != null && !expiry.isAfter(now.toInstant(ZoneOffset.UTC))) status="EXPIRED";
        var person = new User(id(row,"applicant_id"),row.getString("display_name"),User.code(row.getLong("member_number")));
        return new FileReview(id(row,"id"),row.getString("kind"),status,id(row,"file_id"),row.getString("name"),
                id(row,"version_id"),row.getInt("version_number"),person,row.getString("reason"),
                row.getString("security_level"),row.getString("target_level"),row.getString("permission"),List.of(),
                expiry,row.getObject("max_access_count",Integer.class),row.getBoolean("watermark"),
                row.getBoolean("password_required"),instant(row,"created_at"),
                "EXPIRED".equals(status) ? expiry : instant(row,"decided_at"),
                "EXPIRED".equals(status) ? "SHARE_EXPIRED" : row.getString("decision_comment"),id(row,"share_id"));
    }

    private Map<UUID,List<User>> members(List<UUID> ids) {
        if (ids.isEmpty()) return Map.of();
        return db.sql("""
                SELECT i.review_id,a.id,a.display_name,a.member_number FROM file_review_invitees i
                JOIN accounts a ON a.id=i.invitee_id WHERE i.review_id IN (:ids) ORDER BY i.review_id,a.member_number
                """).param("ids",ids.stream().map(UUID::toString).toList()).query((r,n) ->
                Map.entry(id(r,"review_id"),new User(id(r,"id"),r.getString("display_name"),User.code(r.getLong("member_number")))))
                .list().stream().collect(Collectors.groupingBy(Map.Entry::getKey,Collectors.mapping(Map.Entry::getValue,Collectors.toList())));
    }

    public Optional<UUID> findOperation(UUID actor, UUID operation) {
        return db.sql("SELECT id FROM file_reviews WHERE applicant_id=? AND operation_id=?")
                .params(text(actor),text(operation)).query(String.class).optional().map(UUID::fromString);
    }

    public boolean lowering(UUID file) {
        return db.sql("SELECT EXISTS(SELECT 1 FROM file_reviews WHERE live_downgrade=?)")
                .param(text(file)).query(Boolean.class).single();
    }

    /** 分享口令只使用业务服务已编码的结果。受邀人清单仅指向审批单，领取接口不会读取这张表。 */
    public UUID proposeShare(RequestContext call, ShareService.Input input, String hash, String reason, LocalDateTime now,
                             LocalDateTime expiry) {
        var review = UUID.randomUUID();
        db.sql("""
                INSERT INTO file_reviews(id,kind,file_id,version_id,applicant_id,operation_id,security_level,reason,
                        permission,expires_at,max_access_count,watermark,password_required,password_hash,created_at)
                VALUES (?,'SHARE',?,?,?,?,'CONFIDENTIAL',?,?,?,?,?,?,?,?)
                """).params(text(review),text(input.fileId()),text(input.expectedCurrentVersionId()),text(call.actorId()),
                        text(input.operationId()),reason,input.permission(),expiry,input.maxAccessCount(),
                        !Boolean.FALSE.equals(input.watermark()),hash!=null,hash,now).update();
        for (var id : input.inviteeIds()) {
            db.sql("INSERT INTO file_review_invitees(review_id,invitee_id) VALUES (?,?)").params(text(review),text(id)).update();
        }
        return review;
    }

    public UUID proposeLevel(RequestContext call, UUID file, UUID version, UUID operation, String level, String target,
                             String reason, LocalDateTime now) {
        var review = UUID.randomUUID();
        db.sql("""
                INSERT INTO file_reviews(id,kind,file_id,version_id,applicant_id,operation_id,security_level,target_level,reason,created_at)
                VALUES (?,'DOWNGRADE',?,?,?,?,?,?,?,?)
                """).params(text(review),text(file),text(version),text(call.actorId()),text(operation),level,target,reason,now).update();
        return review;
    }

    public void finish(UUID review, String status, UUID actor, String comment, UUID share, LocalDateTime now) {
        int rows=db.sql("""
                UPDATE file_reviews SET status=?,decided_at=?,decided_by=?,decision_comment=?,share_id=?,password_hash=NULL
                WHERE id=? AND status='PENDING'
                """).params(status,now,text(actor),comment,text(share),text(review)).update();
        if (rows!=1) throw new IllegalStateException("待审单已发生变化");
    }

    /** 到期扫描只提供锁定位置信息。时间和状态必须在锁内重新判断。 */
    public record Expiring(UUID file, UUID review) {}

    public List<Expiring> due(LocalDateTime now) {
        return db.sql("""
                SELECT file_id,id FROM file_reviews WHERE status='PENDING' AND expires_at<=?
                ORDER BY expires_at,id LIMIT 100
                """).param(now).query((row,n) -> new Expiring(id(row,"file_id"),id(row,"id"))).list();
    }

    /**
     * 文件锁已持有。到期是不可变终态，以原截止时刻为准，即使调度晚到也不能把它改写成换版关闭。
     * 条件更新只命中一次。清理口令校验值与独立系统审计同事务完成，不把触发清理的员工记成决定人。
     */
    public void expire(UUID file, UUID review, UUID version, UUID applicant, LocalDateTime now) {
        int changed = db.sql("""
                UPDATE file_reviews SET status='EXPIRED',decided_at=expires_at,decision_comment='SHARE_EXPIRED',password_hash=NULL
                WHERE id=? AND file_id=? AND status='PENDING' AND kind='SHARE' AND expires_at<=?
                """).params(text(review),text(file),now).update();
        if (changed == 1) {
            var system = new RequestContext(null,UUID.randomUUID(),null);
            audit(system,"SHARE_REVIEW_EXPIRED","SUCCESS",file,version,review,applicant,null,"SHARE_EXPIRED",now);
        }
    }

    /** 锁定文件后关闭失效单据，保留逐单证据。调用者用固定原因码，不写入申请或驳回原文。 */
    public Set<UUID> closePending(RequestContext call, UUID file, UUID creator, String reason, LocalDateTime now) {
        var closed = new HashSet<UUID>();
        String filter = creator==null ? "" : " AND applicant_id=:actor AND kind='SHARE'";
        var sql = db.sql("SELECT id,version_id,applicant_id,expires_at FROM file_reviews WHERE status='PENDING' AND file_id=:file"
                + filter + " ORDER BY id FOR UPDATE").param("file",text(file));
        if (creator!=null) sql.param("actor",text(creator));
        record Pending(UUID id, UUID version, UUID applicant, LocalDateTime expiry) {}
        var rows=sql.query((r,n) -> new Pending(id(r,"id"),id(r,"version_id"),id(r,"applicant_id"),
                r.getObject("expires_at",LocalDateTime.class))).list();
        for (var row:rows) {
            if (row.expiry()!=null && !row.expiry().isAfter(now)) {
                expire(file,row.id(),row.version(),row.applicant(),now);
                continue;
            }
            finish(row.id(),"CLOSED",null,reason,null,now);
            audit(call,"FILE_REVIEW_CLOSED","SUCCESS",file,row.version(),row.id(),row.applicant(),null,reason,now);
            closed.add(row.id());
        }
        // 岗位确认只核对实际关闭的编号。自然过期单另记审计，未因管理员撤岗而提前结束。
        return Set.copyOf(closed);
    }

    public List<UUID> pendingShares(UUID creator) {
        return db.sql("SELECT DISTINCT file_id FROM file_reviews WHERE kind='SHARE' AND status='PENDING' AND applicant_id=? ORDER BY file_id")
                .param(text(creator)).query(String.class).list().stream().map(UUID::fromString).toList();
    }

    public void audit(RequestContext call, String action, String outcome, UUID file, UUID version, UUID review,
                      UUID applicant, UUID share, String reason, LocalDateTime now) {
        db.sql("""
                INSERT INTO audit_events(id,request_id,category,action,outcome,actor_id,target_id,subject_id,
                     version_id,file_review_id,share_id,reason_code,source_ip,permissions,occurred_at)
                VALUES (?,?,'PERMISSION',?,?,?,?,?,?,?,?,?,?,JSON_ARRAY(),?)
                """).params(text(UUID.randomUUID()),text(call.requestId()),action,outcome,text(call.actorId()),text(file),
                        text(applicant),text(version),text(review),text(share),reason,call.sourceIp(),now).update();
    }

    /** 对已确认归属的历史版读取保存时的等级。早期版本没有记录，保留未知。 */
    public String savedLevel(UUID file, UUID version) {
        return db.sql("SELECT saved_level FROM file_versions WHERE file_id=? AND id=?")
                .params(text(file),text(version)).query(String.class).optional().orElse(null);
    }

    /** 文件锁内只改文件现行等级。版本自己的入库级别保留，便于还原历史和重新分类。 */
    public void setLevel(UUID file, UUID version, String level, LocalDateTime now) {
        if (db.sql("UPDATE file_entries SET security_level=?,updated_at=? WHERE id=? AND current_version_id=? AND state='ACTIVE'")
                .params(level,now,text(file),text(version)).update()!=1) throw new IllegalStateException("无法更新当前版本的密级");
    }

    /** 仅保存固定类别，不保存命中的文字。历史版本不得因审批通过而改写原来的确认结论。 */
    public void recordLevel(UUID file, UUID version, String confirmed, String suggested, List<String> reasons,
                            Integer confidence, String model) {
        String categories = tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(reasons);
        int saved=db.sql("""
                UPDATE file_versions SET saved_level=?,suggested_level=?,level_reasons=CAST(? AS JSON),
                    level_confidence=?,level_model=? WHERE file_id=? AND id=? AND saved_level IS NULL
                """).params(confirmed,suggested,categories,confidence,model,text(file),text(version)).update();
        if (saved!=1) throw new IllegalStateException("版本分级记录不一致");
    }
}
