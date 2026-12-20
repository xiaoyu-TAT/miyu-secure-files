package com.miyu.backend.config;

import com.miyu.backend.repository.DemoAccountRepository;

import java.util.List;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.annotation.Order;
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
public class LocalDemoAccounts implements ApplicationRunner {

    private static final String DEPARTMENT = "00000000-0000-4000-8000-000000000010";
    public static final String UPLOAD_EMPLOYEE = "00000000-0000-4000-8000-000000000011";
    private final Environment environment;

    LocalDemoAccounts(Environment environment) { this.environment = environment; }

    /** 用独立迁移连接在同一事务中补齐账号，缺少必需配置或创建失败时终止启动。 */
    @Override
    public void run(ApplicationArguments args) {
        var dataSource = new DriverManagerDataSource(environment.getRequiredProperty("spring.flyway.url"),
                environment.getRequiredProperty("spring.flyway.user"), environment.getRequiredProperty("spring.flyway.password"));
        var accounts = new DemoAccountRepository(dataSource);
        var passwords = new BCryptPasswordEncoder(12);
        var fixtures = List.of(new Demo("OWNER", "11", "jw", "教务资料员", "资料专员", "EMPLOYEE"),
                new Demo("APPLICANT", "12", "js", "商科任课教师", "协作成员", "COLLABORATOR"),
                new Demo("ADMIN", "13", "sp", "学院审批员", "授权主管", "ADMIN"),
                new Demo("AUDITOR", "14", "sj", "校务审计员", "审计分析员", "AUDITOR"),
                new Demo("SUPERADMIN", "15", "gl", "校园平台管理员", "平台管理员", "SUPER_ADMIN"));
        new TransactionTemplate(new DataSourceTransactionManager(dataSource)).executeWithoutResult(tx -> {
            accounts.ensureDepartment(DEPARTMENT, "湖南工商大学");
            fixtures.forEach(fixture -> {
                // 角色配置页与个人工作台共用角色名；仅替换迁移内的默认称谓，保留自定义名称。
                accounts.renameDefaultRole(fixture.role(), fixture.defaultRole(), fixture.displayName());
                String id = "00000000-0000-4000-8000-0000000000" + fixture.suffix();
                // 固定编号已存在说明该账号已经初始化，重启时保留既有名称、密码、状态和角色。
                if (accounts.exists(id)) return;
                String hash = passwords.encode(environment.getRequiredProperty("MIYU_DEMO_" + fixture.key()));
                accounts.create(id, DEPARTMENT, fixture.shortName(), fixture.displayName(),
                        fixture.shortName() + "@hutb.example", hash, fixture.role());
            });
        });
    }

    /** 初始化演示账号时使用的命名和角色配置，不保存口令内容。 */
    private record Demo(
            String key,        // 查找本机演示凭据所用的变量后缀
            String suffix,     // 拼接固定演示账号 ID 的末两位
            String shortName,  // 校园演示账号短名，也是邮箱前缀
            String displayName, // 湖南工商大学演示账号及对应角色的展示名称
            String defaultRole, // 迁移中给定的初始角色名称，用于识别管理员是否自定义过
            String role        // 创建账号时分配的角色代码
    ) {}
}
