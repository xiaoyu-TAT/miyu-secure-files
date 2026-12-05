package com.miyu.backend.web;

import java.util.Map;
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

/** 只在显式本机验收模式初始化四个合成账号，密码保存在本机文件并仅以 BCrypt 摘要入库。 */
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
        var fixtures = Map.of("OWNER", new Demo("11", "上传员工", "EMPLOYEE"), "APPLICANT", new Demo("12", "申请员工", "EMPLOYEE"),
                "ADMIN", new Demo("13", "审批管理员", "ADMIN"), "AUDITOR", new Demo("14", "安全审计员", "AUDITOR"));
        new TransactionTemplate(new DataSourceTransactionManager(dataSource)).executeWithoutResult(tx -> {
            db.sql("INSERT IGNORE INTO departments (id, name) VALUES (?, '合成验收部')").param(DEPARTMENT).update();
            fixtures.forEach((key, fixture) -> {
                String id = "00000000-0000-4000-8000-0000000000" + fixture.suffix();
                String user = key.toLowerCase(java.util.Locale.ROOT);
                String email = user + "@miyu.example";
                if (db.sql("SELECT id FROM accounts WHERE id = ? AND email = ?").params(id, email).query(String.class).optional().isPresent()) return;
                String hash = passwords.encode(environment.getRequiredProperty("MIYU_DEMO_" + key));
                db.sql("""
                        INSERT INTO accounts (id, department_id, username, display_name, email, password_hash, status)
                        VALUES (?, ?, ?, ?, ?, ?, 'ACTIVE')
                        """).params(id, DEPARTMENT, user, fixture.name(), email, hash).update();
                db.sql("INSERT INTO account_roles (account_id, role_id) VALUES (?, ?)").params(id, fixture.role()).update();
            });
        });
    }

    private record Demo(String suffix, String name, String role) {}
}
