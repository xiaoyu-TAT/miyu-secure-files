package com.miyu.backend.repository;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.pojo.vo.IntegrityCheck;
import com.miyu.backend.pojo.vo.Page;
import com.miyu.backend.pojo.vo.SecurityAlert;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import static com.miyu.backend.repository.QuerySupport.*;

/**
 * 校验与告警的持久化边界。任务总是引用固定版本，仅在持有文件锁时推进任务或登记故障。
 * 处置流程只锁告警，不再获取文件锁，以避免同校验过程反向等待。
 */
@Repository
@Profile("mysql")
public class IntegrityRepository {
    private final JdbcClient db;
    public IntegrityRepository(JdbcClient db) { this.db = db; }

    /** 待处理项在文件锁之后加锁。版本和业务意图均在提交时确定，不根据调度时的指针倒推。 */
    public record Pending(UUID id, UUID version, UUID requestedBy, boolean historical, LocalDateTime archiveSnapshot) {}

    /** 归档依据只在业务层使用，不新增可由客户端指定的字段。 */
    public record Assignment(IntegrityCheck check, LocalDateTime archiveSnapshot) {}

    private static final String PENDING_COLUMNS =
            "SELECT id,version_id,requested_by,historical,archive_snapshot FROM integrity_checks ";

    private static Pending pending(ResultSet row, int n) throws SQLException {
        return new Pending(id(row, "id"), id(row, "version_id"), id(row, "requested_by"),
                row.getBoolean("historical"), row.getObject("archive_snapshot",LocalDateTime.class));
    }

    public Optional<Pending> waiting(UUID version) {
        return db.sql(PENDING_COLUMNS + "WHERE waiting_version = ? FOR UPDATE")
                .param(text(version)).query(IntegrityRepository::pending).optional();
    }

    /** 回收、归档和批准销毁都不能只处理到期的八项任务，须连同历史任务和等待重试的任务一起结束。 */
    public List<Pending> pendingForFile(UUID file) {
        return db.sql(PENDING_COLUMNS + "WHERE file_id=? AND status='PENDING' ORDER BY id FOR UPDATE")
                .param(text(file)).query(IntegrityRepository::pending).list();
    }

    /** 归档时间取自持锁的文件行，用与 archived_at 相同的 UTC 微秒精度，不能用任务发起时间代替。 */
    public void enqueue(UUID id, UUID file, UUID version, boolean historical, UUID actor, LocalDateTime now,
                        LocalDateTime archiveSnapshot) {
        db.sql("""
                INSERT INTO integrity_checks (id, file_id, version_id, historical, requested_by, created_at, run_after,
                                              archive_snapshot)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """).params(text(id),text(file),text(version),historical,text(actor),now,now,archiveSnapshot).update();
    }

    /** 只取编号，不在轮询时占用行锁。多个实例看见同一项时在执行事务中复核。 */
    public List<UUID> due(LocalDateTime now) {
        return db.sql("""
                SELECT id FROM integrity_checks WHERE status='PENDING' AND run_after <= ?
                ORDER BY run_after, id LIMIT 8
                """).param(now).query(String.class).list().stream().map(UUID::fromString).toList();
    }

    public Optional<IntegrityCheck> get(UUID id) {
        return assignment(id).map(Assignment::check);
    }

    /** 先读取任务及其固定依据，无写锁。执行前必须按账号、文件、任务的顺序重新核对。 */
    public Optional<Assignment> assignment(UUID id) {
        return db.sql("""
                SELECT c.*, LOWER(HEX(COALESCE(c.expected_sha256, v.sha256))) AS expected,
                    LOWER(HEX(c.actual_sha256)) AS measured FROM integrity_checks c
                JOIN file_versions v ON v.id=c.version_id AND v.file_id=c.file_id WHERE c.id=?
                """).param(text(id)).query((r, n) -> new Assignment(new IntegrityCheck(id, id(r, "file_id"), id(r, "version_id"),
                        id(r, "requested_by"), r.getString("status"), r.getInt("attempts"),
                        r.getString("reason_code"), id(r, "alert_id"), r.getString("expected"),
                        r.getString("measured"),
                        instant(r, "created_at"), instant(r, "finished_at")), r.getObject("archive_snapshot",LocalDateTime.class))).optional();
    }

    /** 行锁覆盖整个有界读取事务。中断时回滚到 PENDING，无需依赖启动时清除运行标记。 */
    public Optional<Pending> lockIfDue(UUID id, LocalDateTime now) {
        return db.sql(PENDING_COLUMNS + "WHERE id=? AND status='PENDING' AND run_after <= ? FOR UPDATE")
                .params(text(id), now).query(IntegrityRepository::pending).optional();
    }

    public void retry(UUID id, LocalDateTime next, String reason) {
        db.sql("UPDATE integrity_checks SET attempts=attempts+1, reason_code=?, run_after=? WHERE id=?")
                .params(reason, next, text(id)).update();
    }

    /** 结论、登记摘要和实测值同事务落库。持锁后若没有唯一待处理行则回滚，避免重复写完成审计。 */
    public void finish(UUID id, String status, String reason, UUID alert, LocalDateTime now, boolean attempted,
                       byte[] expected, byte[] measured) {
        int changed = db.sql("""
                UPDATE integrity_checks SET status=?, attempts=attempts+?, reason_code=?, alert_id=?, finished_at=?,
                    expected_sha256=?, actual_sha256=?
                WHERE id=? AND status='PENDING'
                """).params(status, attempted ? 1 : 0, reason, text(alert), now, expected, measured, text(id)).update();
        if (changed != 1) throw new IllegalStateException("校验任务状态与文件锁内的复核结果不一致");
    }

    /** 只有确定无误或确定损坏才可覆盖版本结论。临时故障保留原状态。 */
    public void mark(UUID file, UUID version, boolean verified, LocalDateTime now) {
        db.sql("UPDATE file_versions SET integrity_status=?, last_checked_at=? WHERE file_id=? AND id=?")
                .params(verified ? "VERIFIED" : "FAILED", now, text(file), text(version)).update();
    }

    /** 同一版本和同一原因只允许一个活动告警。关闭后再次发生则另起记录，保留前次处置。 */
    public UUID report(UUID file, UUID version, UUID check, String reason, LocalDateTime now) {
        var active = db.sql("SELECT id FROM security_alerts WHERE live_version=? AND reason_code=? FOR UPDATE")
                .params(text(version), reason).query(String.class).optional();
        if (active.isPresent()) {
            db.sql("""
                    UPDATE security_alerts SET occurrences=occurrences+1, revision=revision+1, latest_at=?,
                        check_id=COALESCE(?,check_id) WHERE id=?
                    """).params(now, text(check), active.get()).update();
            return UUID.fromString(active.get());
        }
        UUID alert = UUID.randomUUID();
        db.sql("""
                INSERT INTO security_alerts(id,file_id,version_id,check_id,reason_code,risk,occurred_at,latest_at)
                VALUES (?,?,?,?,?,?,?,?)
                """).params(text(alert), text(file), text(version), text(check), reason,
                        "FILE_INTEGRITY_FAILED".equals(reason) ? "HIGH" : "MEDIUM", now, now).update();
        return alert;
    }

    public Page<SecurityAlert> alerts(String state, String risk, UUID file, int page, int size) {
        var args = new HashMap<String,Object>();
        args.put("state", state);
        args.put("risk", risk);
        args.put("file", text(file));
        return paged(db, "SELECT * ", """
                FROM security_alerts WHERE (:state IS NULL OR status=:state) AND (:risk IS NULL OR risk=:risk)
                    AND (:file IS NULL OR file_id=:file)
                """, "latest_at DESC, id", args, page, size, IntegrityRepository::alert);
    }

    public Optional<SecurityAlert> alert(UUID id, boolean lock) {
        return db.sql("SELECT * FROM security_alerts WHERE id=?" + (lock ? " FOR UPDATE" : ""))
                .param(text(id)).query(IntegrityRepository::alert).optional();
    }

    private static SecurityAlert alert(ResultSet row, int n) throws SQLException {
        String reason = row.getString("reason_code");
        boolean damaged = "FILE_INTEGRITY_FAILED".equals(reason);
        boolean volume = row.getString("download_actor_id") != null;
        String title = switch (reason) {
            case "SENSITIVE_DOWNLOAD_VOLUME" -> "短时间内多次下载机密文件";
            case "DOWNLOAD_VOLUME" -> "短时间内多次下载文件";
            case "FILE_INTEGRITY_FAILED" -> "文件完整性校验未通过";
            case "FILE_CONTENT_MISSING" -> "原件缺失";
            case "CHECK_TIMED_OUT" -> "校验等待超时";
            default -> "存储暂时无法读取";
        };
        return new SecurityAlert(id(row, "id"), id(row, "file_id"), id(row, "version_id"), id(row, "check_id"),
                reason, volume ? "DOWNLOAD_VOLUME" : damaged ? "INTEGRITY_FAILED" : "STORAGE_UNAVAILABLE", title,
                volume ? "请核对该成员的下载记录和工作安排。系统没有自动停用账号或隔离文件。" :
                damaged ? "已暂停此版本的内容交付，请恢复原件后重新校验。" : "请核对私有存储及任务执行状态，再发起复检。",
                row.getString("risk"), row.getString("status"), row.getInt("occurrences"), row.getInt("revision"),
                instant(row, "occurred_at"), instant(row, "latest_at"), instant(row, "handled_at"),
                id(row, "handled_by"), row.getString("resolution"),
                id(row,"download_actor_id"), row.getObject("window_seconds",Integer.class),
                row.getObject("download_count",Integer.class));
    }

    public void handle(UUID id, String state, String resolution, UUID actor, LocalDateTime now) {
        db.sql("""
                UPDATE security_alerts SET status=?, resolution=?, handled_by=?, handled_at=?, revision=revision+1
                WHERE id=?
                """).params(state, resolution, text(actor), now, text(id)).update();
    }

    /** 状态和业务关联进入审计。人工说明留在有权限控制的告警记录中，不复制到审计或运行日志。 */
    public void audit(RequestContext call, String action, String outcome, UUID file, UUID version, UUID check,
                      UUID alert, String reason, LocalDateTime now) {
        db.sql("""
                INSERT INTO audit_events(id,request_id,category,action,outcome,risk,actor_id,target_id,version_id,
                    check_id,alert_id,reason_code,source_ip,permissions,occurred_at)
                VALUES (?,?,'FILE',?,?,?,?,?,?,?,?,?,?,JSON_ARRAY(),?)
                """).params(text(UUID.randomUUID()), text(call.requestId()), action, outcome,
                        "FILE_INTEGRITY_FAILED".equals(reason) ? "HIGH" : "LOW", text(call.actorId()), text(file),
                        text(version), text(check), text(alert), reason, call.sourceIp(), now).update();
    }
}
