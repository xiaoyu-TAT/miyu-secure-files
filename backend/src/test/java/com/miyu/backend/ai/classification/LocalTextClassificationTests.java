package com.miyu.backend.ai.classification;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 分级子进程协议的受控异常测试。临时程序只读项目内置样例，不连接网络，不代替真实推理验收。
 * 与生产相同的 macOS 沙箱仍然开启，分别验证缺失、无效、超时和后续请求恢复。
 */
class LocalTextClassificationTests {

    @TempDir Path root;
    private static final LocalTextClassification.Fixture SAMPLE = LocalTextClassification.Fixture.PUBLIC_NOTICE;

    /** 没有本机模型时返回不可用。页面仍可手动确认，应用不能悄悄调用远程模型补位。 */
    @Test
    void missingOrDisabledModelDoesNotProduceASuggestion() {
        assertThat(new LocalTextClassification(false, root).infer(SAMPLE)).isEmpty();
        assertThat(new LocalTextClassification(true, root).infer(SAMPLE)).isEmpty();
    }

    /** 仅允许一条完整的白名单标签，防止把超长响应的有效前缀误当作模型的唯一结论。 */
    @Test
    @EnabledOnOs(OS.MAC)
    void acceptsOnlyOneCompleteBoundedLabel() throws IOException {
        var local = new LocalTextClassification(true, root);
        program("printf 'INTERNAL\\n'");
        assertThat(local.infer(SAMPLE)).contains("INTERNAL");
        program("printf 'OTHER\\n'");
        assertThat(local.infer(SAMPLE)).isEmpty();
        program("printf 'PUBLIC\\nRESTRICTED\\n'");
        assertThat(local.infer(SAMPLE)).isEmpty();
        program("printf 'PUBLIC%58sRESTRICTED\\n' ''");
        assertThat(local.infer(SAMPLE)).isEmpty();
    }

    /** 卡住的替身只能占用一次推理时限。结束后再次请求，验证互斥名额已释放。 */
    @Test
    @EnabledOnOs(OS.MAC)
    void timeoutReleasesTheLocalSlot() throws IOException {
        var local = new LocalTextClassification(true, root);
        program("exec /bin/sleep 30");
        long start = System.nanoTime();
        assertThat(local.infer(SAMPLE)).isEmpty();
        Duration duration = Duration.ofNanos(System.nanoTime() - start);
        assertThat(duration).isBetween(Duration.ofSeconds(LocalTextClassification.TIMEOUT_SECONDS),
                Duration.ofSeconds(LocalTextClassification.TIMEOUT_SECONDS + 8));
        program("printf 'PUBLIC\\n'");
        assertThat(local.infer(SAMPLE)).contains("PUBLIC");
    }

    /** 测试指令全部为类内常量。临时目录由 JUnit 回收，绝不写入本机真实模型所在目录。 */
    private void program(String body) throws IOException {
        var folder = root.resolve(LocalTextClassification.MODEL_VERSION);
        Files.createDirectories(folder.resolve("model.mlmodelc"));
        var tool = folder.resolve("miyu-classifier");
        Files.writeString(tool, "#!/bin/sh\n/bin/cat >/dev/null\n" + body + "\n");
        Files.setPosixFilePermissions(tool, PosixFilePermissions.fromString("rwx------"));
    }
}
