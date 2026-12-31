package com.miyu.backend.repository;

import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.utils.BusinessTime;
import java.time.LocalDateTime;
import java.util.Set;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import static com.miyu.backend.repository.QuerySupport.text;

/**
 * 下载成功审计的最后一步。读取原件和校验均已完成时才进入，客户端是否保存文件不在服务端可观察范围。
 * 依赖审计调用方的 READ_COMMITTED 事务。账号维度的观察锁从这里才开始持有，不覆盖慢速原件读取。
 */
@Repository
@Profile("mysql")
public class DownloadMonitor {
    private static final Set<String> READS = Set.of("FILE_DOWNLOAD", "FILE_VERSION_DOWNLOAD", "SHARE_DOWNLOAD",
            "FILE_ARCHIVE_DOWNLOAD");
    private static final Set<String> SENSITIVE = Set.of("CONFIDENTIAL", "RESTRICTED");
    private final JdbcClient db;
    private final BusinessTime time;

    public DownloadMonitor(JdbcClient db, BusinessTime time) {
        this.db = db;
        this.time = time;
    }

    /** 观察时间和级别一并写入原下载审计。其他业务、失败和拒绝均不产生计数。 */
    public record Sample(String level, LocalDateTime at) {}

    public static boolean tracks(String action, String outcome) {
        return "SUCCESS".equals(outcome) && READS.contains(action);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Sample observe(RequestContext call, UUID file, UUID version) {
        // 本次事务已经持有目标文件锁。降级后的历史原件仍按原保存密级与当前密级较严值统计。
        String level = db.sql("""
                SELECT IF(COALESCE(v.saved_level+0,0)>f.security_level+0,v.saved_level,f.security_level)
                FROM file_entries f JOIN file_versions v ON v.file_id=f.id WHERE f.id=? AND v.id=?
                """).params(text(file),text(version)).query(String.class).single();
        String actor = text(call.actorId());
        db.sql("""
                INSERT INTO download_monitors(actor_id,observed_at) VALUES (?,?)
                ON DUPLICATE KEY UPDATE observed_at=GREATEST(observed_at,?)
                """).params(actor,time.now(),time.now()).update();
        var now = time.now();
        // 区间左开右闭。同一微秒内已提交的多笔下载都算，当前一笔尚未写审计，单独加一。
        var counts = db.sql("""
                SELECT COUNT(*) AS all_downloads,
                    COUNT(CASE WHEN occurred_at>? AND download_level IN ('CONFIDENTIAL','RESTRICTED') THEN 1 END) AS sensitive_downloads
                FROM audit_events WHERE actor_id=? AND occurred_at>? AND occurred_at<=? AND download_level IS NOT NULL
                """).params(now.minusMinutes(1),actor,now.minusMinutes(5),now)
                .query((r,n) -> new int[]{r.getInt("all_downloads")+1, r.getInt("sensitive_downloads")+(SENSITIVE.contains(level)?1:0)})
                .single();
        if (counts[1] >= 3 && SENSITIVE.contains(level)) {
            alert(call,file,version,now,60,counts[1],"SENSITIVE_DOWNLOAD_VOLUME");
        } else if (counts[0] >= 10) {
            alert(call,file,version,now,300,counts[0],"DOWNLOAD_VOLUME");
        }
        return new Sample(level,now);
    }

    /** 复发时更新同一未结告警的最新命中证据及修订号。已处置的记录保持原状。 */
    private void alert(RequestContext call, UUID file, UUID version, LocalDateTime now, int seconds, int count, String reason) {
        var actor = text(call.actorId());
        var open = db.sql("SELECT id FROM security_alerts WHERE live_downloader=? FOR UPDATE")
                .param(actor).query(String.class).optional();
        var alert = open.orElseGet(() -> UUID.randomUUID().toString());
        if (open.isPresent()) {
            db.sql("""
                    UPDATE security_alerts SET latest_at=?,file_id=?,version_id=?,reason_code=?,window_seconds=?,download_count=?,
                        occurrences=occurrences+1,revision=revision+1 WHERE id=?
                    """).params(now,text(file),text(version),reason,seconds,count,alert).update();
        } else {
            db.sql("""
                    INSERT INTO security_alerts(id,file_id,version_id,reason_code,risk,occurred_at,latest_at,
                        download_actor_id,window_seconds,download_count)
                    VALUES (?,?,?,?,'HIGH',?,?,?,?,?)
                    """).params(alert,text(file),text(version),reason,now,now,actor,seconds,count).update();
        }
        db.sql("""
                INSERT INTO audit_events(id,request_id,category,action,outcome,risk,actor_id,target_id,version_id,
                    alert_id,reason_code,source_ip,permissions,occurred_at)
                VALUES (?,?,'FILE','DOWNLOAD_ALERT','SUCCESS','HIGH',?,?,?,?,?,?,JSON_ARRAY(),?)
                """).params(text(UUID.randomUUID()),text(call.requestId()),actor,text(file),text(version),
                        alert,reason,call.sourceIp(),now).update();
    }
}
