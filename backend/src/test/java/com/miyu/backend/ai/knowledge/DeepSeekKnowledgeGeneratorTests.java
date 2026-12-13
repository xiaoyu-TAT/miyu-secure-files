package com.miyu.backend.ai.knowledge;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.miyu.backend.ai.DeepSeekKeyFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** 在本机检查生成预算、批准范围和配置文件边界，不需要真实服务密钥。 */
class DeepSeekKnowledgeGeneratorTests {
    @TempDir
    Path temporaryDirectory;

    /** 没有可用预算时停止生成，以防意外发出付费调用。 */
    @ParameterizedTest
    @ValueSource(strings = {"", "0", "-1", "1.5", "101", "4294967296", "unconfigured"})
    void unavailableBudgetPermitsNoCall(String configuration) {
        var budget = new DeepSeekKnowledgeGenerator.CallBudget(configuration);
        assertThat(budget.hasRemaining()).isFalse();
        assertThat(budget.tryReserve()).isFalse();
    }

    /** 并发尝试共用预算，已占用的额度不因一次失败重新释放。 */
    @Test
    void concurrentAttemptsShareOneReservationWithoutRefund() throws Exception {
        var budget = new DeepSeekKnowledgeGenerator.CallBudget("1");
        var start = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var attempts = new ArrayList<Future<Boolean>>();
            for (int index = 0; index < 16; index++) {
                attempts.add(workers.submit(() -> {
                    if (!start.await(3, TimeUnit.SECONDS)) throw new AssertionError("测试请求没有同时启动");
                    return budget.tryReserve();
                }));
            }
            start.countDown();
            int reserved = 0;
            for (var attempt : attempts) {
                if (attempt.get(3, TimeUnit.SECONDS)) reserved++;
            }
            assertThat(reserved).isOne();
            assertThat(budget.hasRemaining()).isFalse();
            assertThat(budget.tryReserve()).isFalse();
        }
    }

    /** 逐一替换问题、来源和材料，只有完整匹配的用例才能继续。 */
    @Test
    void approvedCaseRequiresExactQuestionSourceAndItems() {
        var approval = "REIMBURSEMENT_MATERIALS";
        var question = "垫付费用后要准备什么凭证？";
        var items = List.of("合成申请单", "合成收据", "项目编号 ZX-42");
        assertThat(KnowledgeFixtures.MATERIALS.matchesApprovedCase(approval, question, items)).isTrue();
        assertThat(KnowledgeFixtures.MATERIALS.matchesApprovedCase("", question, items)).isFalse();
        assertThat(KnowledgeFixtures.MATERIALS.matchesApprovedCase(approval, "报销需要哪些材料？", items)).isFalse();
        assertThat(KnowledgeFixtures.TIMING.matchesApprovedCase(approval, question, items)).isFalse();
        assertThat(KnowledgeFixtures.MATERIALS.matchesApprovedCase(approval, question, List.of("另一条合成资料"))).isFalse();
    }

    /** 按实际文件位置检查访问权限和项目边界，目录别名不改变判断。 */
    @Test
    void keyMustBePrivateAndOutsideProjectEvenThroughDirectoryAlias() throws Exception {
        var project = Files.createDirectory(temporaryDirectory.resolve("project"));
        Files.createFile(project.resolve("start.sh"));
        var outside = Files.createDirectory(temporaryDirectory.resolve("user-config"));
        var inside = Files.createDirectories(project.resolve("backend/.local"));
        var privatePermissions = PosixFilePermissions.fromString("rw-------");
        var placeholder = "miyu-test-only-placeholder";
        var valid = Files.createFile(outside.resolve("key"), PosixFilePermissions.asFileAttribute(privatePermissions));
        Files.writeString(valid, placeholder);
        var invalid = Files.createFile(inside.resolve("key"), PosixFilePermissions.asFileAttribute(privatePermissions));
        Files.writeString(invalid, placeholder);
        var projectAlias = Files.createSymbolicLink(outside.resolve("project-alias"), inside);
        var keyAlias = Files.createSymbolicLink(outside.resolve("key-alias"), valid);

        assertThat(DeepSeekKeyFile.readPrivateKey(project, valid)).isEqualTo(placeholder);
        assertThat(DeepSeekKeyFile.readPrivateKey(project, invalid)).isEmpty();
        assertThat(DeepSeekKeyFile.readPrivateKey(project, projectAlias.resolve("key"))).isEmpty();
        assertThat(DeepSeekKeyFile.readPrivateKey(project, keyAlias)).isEmpty();
        assertThat(DeepSeekKeyFile.readPrivateKey(project, Path.of("user-config/key"))).isEmpty();
        Files.setPosixFilePermissions(valid, PosixFilePermissions.fromString("rw-r--r--"));
        assertThat(DeepSeekKeyFile.readPrivateKey(project, valid)).isEmpty();
    }
}
