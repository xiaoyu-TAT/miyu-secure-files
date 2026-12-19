package com.miyu.backend.config;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

import com.miyu.backend.ai.knowledge.KnowledgeWorkflow;
import com.miyu.backend.pojo.dto.RequestContext;
import com.miyu.backend.repository.KnowledgeRepository;
import com.miyu.backend.service.FileService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** 使用原有入库流程登记两份内置文本的加密首版。重启不替换版本或恢复已撤销 ACL。 */
@Component
@Order(10)
@Profile("mysql & https")
@ConditionalOnProperty(name = {"miyu.https.demo", "miyu.https.knowledge-demo"}, havingValue = "true")
class LocalKnowledgeBootstrap implements ApplicationRunner {
    private final KnowledgeRepository repository;
    private final FileService files;

    private final boolean enterprise;

    LocalKnowledgeBootstrap(KnowledgeRepository repository, FileService files,
            @Value("${miyu.https.enterprise-demo:false}") boolean enterprise) {
        this.enterprise = enterprise;
        this.repository = repository;
        this.files = files;
    }

    /** 演示账号就绪后建立旧版报销资料范围。建范围、加成员和登记版本共用事务，读取失败也回滚数据库。 */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void run(ApplicationArguments ignored) throws IOException {
        // 企业清单与旧报销演练互斥。所有写操作仍在外层初始化事务中，失败时整体回滚。
        if (enterprise) {
            new EnterpriseExamples(repository, files).initialize();
            return;
        }
        String owner = LocalDemoAccounts.UPLOAD_EMPLOYEE;
        String applicant = LocalDemoAccounts.APPLICANT_EMPLOYEE;
        // 校园工作台的资料由显式清单登记。旧报销演示沿用原来的两个合成账号与独立范围。
        if (repository.isCampusWorkspace(owner)) return;
        for (String member : List.of(owner, applicant)) {
            // 先锁固定合成成员，避免两个本机进程同时创建同一份演示文件。
            repository.lockDemoAccount(member);
        }
        // 若管理员已关闭任一演示账号的文件功能，跳过需要这两个账号上传的首次播种。
        // 保留未初始化状态，方便恢复权限后重启继续；演示资料准备不应阻止整个工作台启动。
        if (!repository.permissions(UUID.fromString(owner)).containsAll(List.of("MANAGE_FILES", "UPLOAD_FILES"))
                || !repository.permissions(UUID.fromString(applicant))
                        .containsAll(List.of("MANAGE_FILES", "UPLOAD_FILES", "REQUEST_ACCESS"))) return;
        // 初始化标记与资料同一事务。已初始化的范围重启时不补回移除的成员或资料。
        if (!repository.createScope(KnowledgeWorkflow.DEMO_SCOPE)) return;
        for (String member : List.of(owner, applicant)) {
            repository.addMember(KnowledgeWorkflow.DEMO_SCOPE, member);
        }
        seed("MATERIALS", "reimbursement-materials.txt", "合成报销材料清单.txt", "CONFIDENTIAL", owner, applicant);
        seed("TIMING", "reimbursement-timing.txt", "合成报销受理时间.txt", "INTERNAL", applicant, null);
    }

    /** 按资源名读取内置原件，以指定所有者身份上传，再按资料代码登记精确版本。资源缺失时中断初始化。 */
    private void seed(String code, String resource, String name, String level, String owner, String applicant) throws IOException {
        try (var body = getClass().getResourceAsStream("/knowledge/" + resource)) {
            if (body == null) throw new IllegalStateException("缺少合成知识库资料");
            var file = files.upload(new RequestContext(UUID.fromString(owner), UUID.randomUUID(), "127.0.0.1"),
                    name, body.readAllBytes(), level, applicant == null ? null : UUID.fromString(applicant));
            repository.registerSource(KnowledgeWorkflow.DEMO_SCOPE, code, file.id(), file.versionId(), level);
        }
    }
}
