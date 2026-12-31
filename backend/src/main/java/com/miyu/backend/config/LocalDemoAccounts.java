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
        // 已有企业实例复用原账号、角色及展示名。只关闭初始化，仍允许演示文件分级。
        // 必须在改名和补建账号之前退出，防止重启时把企业岗位映射成校园岗位。
        if (!environment.getProperty("MIYU_SEED_DEMO_ACCOUNTS", Boolean.class, true)) return;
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
            // 只为空库选择一次五个演示身份。独立网关、双击和企业入口稍后可以共用同一套账号。
            // 以固定编号的已建账号为准，避免给已有样例补入另一种登录名或把企业岗位改回校园称呼。
            boolean enterprise = accounts.initializedLogin(UPLOAD_EMPLOYEE).map("owner"::equals)
                    .orElseGet(() -> environment.getProperty("MIYU_ENTERPRISE_ACCOUNTS", Boolean.class, false));
            accounts.ensureDepartment(DEPARTMENT, enterprise ? "密屿示例企业" : "湖南工商大学");
            fixtures.forEach(fixture -> {
                String id = "00000000-0000-4000-8000-0000000000" + fixture.suffix();
                // 固定编号已存在说明该账号已经初始化，重启时保留既有名称、密码、状态和角色。
                if (accounts.exists(id)) return;
                // 企业使用迁移内的岗位名。只在初始化校园演示身份时调整对应默认岗位，自定义名不动。
                if (!enterprise) accounts.renameDefaultRole(fixture.role(), fixture.defaultRole(), fixture.displayName());
                String login = enterprise ? fixture.key().toLowerCase(java.util.Locale.ROOT) : fixture.shortName();
                String name = enterprise ? fixture.defaultRole() : fixture.displayName();
                String hash = passwords.encode(environment.getRequiredProperty("MIYU_DEMO_" + fixture.key()));
                accounts.create(id, DEPARTMENT, login, name, login + (enterprise ? "@miyu.example" : "@hutb.example"),
                        hash, fixture.role());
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
