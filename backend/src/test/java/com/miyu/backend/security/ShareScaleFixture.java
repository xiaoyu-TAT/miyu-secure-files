package com.miyu.backend.security;

import com.miyu.backend.config.LocalDemoAccounts;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.service.ShareService;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 仅供 WorkspaceBrowserDrill 的可选测量模式。空的临时企业库中构造多次分享同一文件的样本，
 * 其中五分之二生效，另三类分别撤销、过期及领完。随机占位字节不能用于领取，不产生链接。
 */
final class ShareScaleFixture {
    private final JdbcClient db;
    private final TransactionTemplate transactions;
    private final ShareService shares;

    ShareScaleFixture(JdbcClient db, TransactionTemplate transactions, ShareService shares) {
        this.db = db;
        this.transactions = transactions;
        this.shares = shares;
    }

    /** 每轮扩充到目标行数。事务结束后浏览器通过同一应用读取，不能在日常库运行。 */
    long populateAndCount(int target) {
        String owner = LocalDemoAccounts.UPLOAD_EMPLOYEE;
        int before = db.sql("SELECT COUNT(*) FROM file_shares").query(Integer.class).single();
        assertThat(before).isEqualTo(target == 100 ? 0 : target / 10);
        String file = db.sql("""
                SELECT id FROM file_entries WHERE owner_id=? AND security_level='INTERNAL' ORDER BY name LIMIT 1
                """).param(owner).query(String.class).single();
        int added = db.sql("""
                INSERT INTO file_shares (id,file_id,creator_id,link_hash,permission,watermark,created_at,expires_at,
                    max_access_count,used_access_count,revoked_at,revocation_reason)
                WITH RECURSIVE seq(n) AS (SELECT 0 UNION ALL SELECT n+1 FROM seq WHERE n < 99),
                rows_to_add AS (SELECT a.n * 100 + b.n AS n FROM seq a CROSS JOIN seq b)
                SELECT UUID(), ?, ?, RANDOM_BYTES(32), 'PREVIEW', TRUE, UTC_TIMESTAMP(6) - INTERVAL 1 DAY,
                    IF(MOD(n,5)=1, UTC_TIMESTAMP(6) - INTERVAL 1 HOUR, UTC_TIMESTAMP(6) + INTERVAL 1 DAY),
                    1, MOD(n,5)=2, IF(MOD(n,5)=0,UTC_TIMESTAMP(6),NULL), IF(MOD(n,5)=0,'MANUAL',NULL)
                FROM rows_to_add WHERE n < ?
                """).params(file, owner, target - before).update();
        assertThat(added).isEqualTo(target - before);
        assertThat(db.sql("""
                INSERT INTO file_share_invitations(share_id, invitee_id)
                SELECT s.id, (SELECT id FROM accounts WHERE username='applicant') FROM file_shares s LEFT JOIN file_share_invitations i ON i.share_id=s.id
                WHERE i.share_id IS NULL
                """).update()).isEqualTo(added);
        var call = new RequestContext(UUID.fromString(owner), UUID.randomUUID(), "127.0.0.1");
        // 状态必须先筛选再分页。最后一页和超出范围的页也应给出正确总数。
        var active = shares.list(call, "ACTIVE", target / 50, 20);
        assertThat(active.total()).isEqualTo(target * 2 / 5);
        assertThat(active.items()).hasSize(20).allMatch(v -> v.status().equals("ACTIVE") && v.invitations().size() == 1);
        var empty = shares.list(call, "EXHAUSTED", target / 100 + 1, 20);
        assertThat(empty.items()).isEmpty();
        assertThat(empty.total()).isEqualTo(target / 5);
        // 同一事务绑定物理连接，扣掉第二条 SHOW 自己。不计 TLS、会话拦截器和浏览器的其他请求。
        return transactions.execute(status -> {
            long from = queries();
            var page = shares.list(call, null, 1, 20);
            long count = queries() - from - 1;
            assertThat(page.total()).isEqualTo(target);
            assertThat(page.items()).hasSize(20);
            // 所有者无需查历史。查询量只与当前页有关，不允许重新出现逐条文件、角色或邀请查询。
            assertThat(count).isBetween(1L, 4L);
            return count;
        });
    }

    private long queries() {
        return db.sql("SHOW SESSION STATUS LIKE 'Questions'").query((row, i) -> row.getLong(2)).single();
    }
}
