package com.miyu.backend.web;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

import com.miyu.backend.files.FileWorkflow;
import com.miyu.backend.files.KnowledgeWorkflow;
import com.miyu.backend.files.RolePermissions;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** 使用原有入库流程登记两份内置文本的加密首版。重启不替换版本或恢复已撤销 ACL。 */
@Component
@Order(10)
@Profile("mysql & https")
@ConditionalOnProperty(name = {"miyu.https.demo", "miyu.https.knowledge-demo"}, havingValue = "true")
class LocalKnowledgeBootstrap implements ApplicationRunner {
    private final JdbcClient db;
    private final FileWorkflow files;

    LocalKnowledgeBootstrap(JdbcClient db, FileWorkflow files) {
        this.db = db;
        this.files = files;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void run(ApplicationArguments ignored) throws IOException {
        String owner = LocalDemoAccounts.UPLOAD_EMPLOYEE;
        String applicant = LocalDemoAccounts.APPLICANT_EMPLOYEE;
        // 校园工作台的资料由显式清单登记。旧报销演示沿用原来的两个合成账号与独立范围。
        if (db.sql("SELECT COUNT(*) FROM accounts WHERE id = ? AND username = 'jw' AND email = 'jw@hutb.example'")
                .param(owner).query(Integer.class).single() > 0) return;
        for (String member : List.of(owner, applicant)) {
            // 先锁固定合成成员，避免两个本机进程同时创建同一份演示文件。
            db.sql("SELECT id FROM accounts WHERE id = ? FOR UPDATE").param(member).query(String.class).single();
        }
        // 若管理员已关闭任一演示账号的文件功能，跳过需要这两个账号上传的首次播种。
        // 保留未初始化状态，方便恢复权限后重启继续；演示资料准备不应阻止整个工作台启动。
        if (!RolePermissions.permissions(db, UUID.fromString(owner)).containsAll(List.of("MANAGE_FILES", "UPLOAD_FILES"))
                || !RolePermissions.permissions(db, UUID.fromString(applicant))
                        .containsAll(List.of("MANAGE_FILES", "UPLOAD_FILES", "REQUEST_ACCESS"))) return;
        // 初始化标记与资料同一事务。已初始化的范围重启时不补回移除的成员或资料。
        int created = db.sql("INSERT IGNORE INTO knowledge_demo_scopes (id) VALUES (?)")
                .param(KnowledgeWorkflow.DEMO_SCOPE).update();
        if (created == 0) return;
        for (String member : List.of(owner, applicant)) {
            db.sql("INSERT IGNORE INTO knowledge_demo_members (scope_id, account_id) VALUES (?, ?)")
                    .params(KnowledgeWorkflow.DEMO_SCOPE, member).update();
        }
        seed("MATERIALS", "reimbursement-materials.txt", "合成报销材料清单.txt", "CONFIDENTIAL", owner, applicant);
        seed("TIMING", "reimbursement-timing.txt", "合成报销受理时间.txt", "INTERNAL", applicant, null);
    }

    private void seed(String code, String resource, String name, String level, String owner, String applicant) throws IOException {
        try (var body = getClass().getResourceAsStream("/knowledge/" + resource)) {
            if (body == null) throw new IllegalStateException("缺少合成知识库资料");
            var file = files.upload(new FileWorkflow.Call(UUID.fromString(owner), UUID.randomUUID(), "127.0.0.1"),
                    name, body.readAllBytes(), level, applicant == null ? null : UUID.fromString(applicant));
            db.sql("""
                    INSERT INTO knowledge_demo_sources (scope_id, source_code, file_id, version_id, approved_level)
                    VALUES (?, ?, ?, ?, ?)
                    """).params(KnowledgeWorkflow.DEMO_SCOPE, code, file.id().toString(), file.versionId().toString(), level).update();
        }
    }
}
