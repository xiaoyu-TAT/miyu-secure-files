package com.miyu.backend.web;

import java.util.List;
import java.util.Locale;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** 只在显式本机验收模式初始化五个合成账号，密码保存在本机文件并仅以 BCrypt 摘要入库。 */
@Component
@Order(0)
@Profile("mysql & https")
@ConditionalOnProperty(name = "miyu.https.demo", havingValue = "true")
class LocalDemoAccounts implements ApplicationRunner {

    private static final String DEPARTMENT = "00000000-0000-4000-8000-000000000010";
    static final String UPLOAD_EMPLOYEE = "00000000-0000-4000-8000-000000000011";
    static final String APPLICANT_EMPLOYEE = "00000000-0000-4000-8000-000000000012";
    private final Environment environment;

    LocalDemoAccounts(Environment environment) { this.environment = environment; }

    @Override
    public void run(ApplicationArguments args) {
        var dataSource = new DriverManagerDataSource(environment.getRequiredProperty("spring.flyway.url"),
                environment.getRequiredProperty("spring.flyway.user"), environment.getRequiredProperty("spring.flyway.password"));
        JdbcClient db = JdbcClient.create(dataSource);
        var passwords = new BCryptPasswordEncoder(12);
        var fixtures = List.of(new Demo("OWNER", "11", "jw", "教务资料员", "资料专员", "EMPLOYEE"),
                new Demo("APPLICANT", "12", "js", "商科任课教师", "协作成员", "COLLABORATOR"),
                new Demo("ADMIN", "13", "sp", "学院审批员", "授权主管", "ADMIN"),
                new Demo("AUDITOR", "14", "sj", "校务审计员", "审计分析员", "AUDITOR"),
                new Demo("SUPERADMIN", "15", "gl", "校园平台管理员", "平台管理员", "SUPER_ADMIN"));
        new TransactionTemplate(new DataSourceTransactionManager(dataSource)).executeWithoutResult(tx -> {
            // 新演示库使用校园账号。旧实例沿用原来的邮箱命名，补建单个账号时也保持同一套命名。
            boolean legacy = db.sql("""
                    SELECT EXISTS(SELECT 1 FROM accounts WHERE department_id = ?
                      AND email IN ('owner@miyu.example','applicant@miyu.example','admin@miyu.example',
                                    'auditor@miyu.example','superadmin@miyu.example'))
                    """).param(DEPARTMENT).query(Boolean.class).single();
            boolean campus = environment.getProperty("MIYU_CAMPUS_ACCOUNTS", Boolean.class, !legacy);
            db.sql("INSERT IGNORE INTO departments (id, name) VALUES (?, ?)").params(DEPARTMENT,
                    campus ? "湖南工商大学（校园演示）" : "合成验收部").update();
            fixtures.forEach(fixture -> {
                // 角色配置页与个人工作台共用角色名；仅替换迁移内的默认称谓，保留自定义名称。
                if (campus) db.sql("UPDATE roles SET name = ? WHERE id = ? AND name = ?")
                        .params(fixture.campusName(), fixture.role(), fixture.legacyName()).update();
                String id = "00000000-0000-4000-8000-0000000000" + fixture.suffix();
                // 固定编号已存在说明该账号已经初始化，重启时保留既有名称、密码、状态和角色。
                if (db.sql("SELECT id FROM accounts WHERE id = ?").param(id).query(String.class).optional().isPresent()) return;
                String user = campus ? fixture.shortName() : fixture.key().toLowerCase(Locale.ROOT);
                String email = user + (campus ? "@hutb.example" : "@miyu.example");
                String displayName = campus ? fixture.campusName() : fixture.legacyName();
                String hash = passwords.encode(environment.getRequiredProperty("MIYU_DEMO_" + fixture.key()));
                db.sql("""
                        INSERT INTO accounts (id, department_id, username, display_name, email, password_hash, status)
                        VALUES (?, ?, ?, ?, ?, ?, 'ACTIVE')
                        """).params(id, DEPARTMENT, user, displayName, email, hash).update();
                db.sql("INSERT INTO account_roles (account_id, role_id) VALUES (?, ?)").params(id, fixture.role()).update();
            });
        });
    }

    private record Demo(String key, String suffix, String shortName, String campusName, String legacyName, String role) {}
}
