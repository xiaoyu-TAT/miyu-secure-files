package com.miyu.backend.ai.classification;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** 通过本机子进程推理。HTTP 输入只能选随应用携带的合成 TXT，模型没有监听端口。 */
@Component
@Profile("mysql")
public class LocalTextClassification {
    public static final String MODEL_VERSION = "miyu-zh-v1";
    static final int MAX_INPUT_BYTES = 2_048;
    static final int TIMEOUT_SECONDS = 8;
    public static final int REFERENCE_SECONDS = 120;
    private static final Path SANDBOX_RUNNER = Path.of("/usr/bin/sandbox-exec");
    private static final String SANDBOX = "(version 1)(allow default)(deny network*)(deny file-write*)";
    private static final Set<String> LEVELS = Set.of("PUBLIC", "INTERNAL", "CONFIDENTIAL", "RESTRICTED");

    private final boolean enabled;
    private final Path modelDirectory;
    private final Semaphore inferenceSlot = new Semaphore(1);

    LocalTextClassification(@Value("${miyu.classification.local-enabled:false}") boolean enabled,
                            @Value("${miyu.classification.directory:backend/.local/classification}") Path directory) {
        this.enabled = enabled;
        this.modelDirectory = directory.resolve(MODEL_VERSION).toAbsolutePath();
    }

    public boolean enabled() { return enabled; }

    public enum Fixture {
        PUBLIC_NOTICE("public-notice.txt", "合成展馆公告"),
        INTERNAL_GUIDE("internal-guide.txt", "合成员工工作指引"),
        CONFIDENTIAL_RECORD("confidential-record.txt", "合成客户业务记录"),
        RESTRICTED_POLICY("restricted-policy.txt", "合成安全保管说明");

        private final String resource;
        private final String displayName;

        Fixture(String resource, String displayName) {
            this.resource = resource;
            this.displayName = displayName;
        }

        public byte[] read() {
            try (var input = LocalTextClassification.class.getResourceAsStream("/classification/" + resource)) {
                if (input == null) throw new IllegalStateException("缺少合成分类样例");
                byte[] bytes = input.readNBytes(MAX_INPUT_BYTES + 1);
                if (bytes.length == 0 || bytes.length > MAX_INPUT_BYTES) throw new IllegalStateException("样例超出模型输入范围");
                return bytes;
            } catch (IOException error) {
                throw new UncheckedIOException("无法读取合成分类样例", error);
            }
        }

        public SampleFile description() {
            return new SampleFile(displayName + ".txt", new String(read(), StandardCharsets.UTF_8));
        }
    }

    public record SampleFile(String name, String text) {}

    /**
     * 子进程只读预编译模型与标准输入，禁止网络和写文件。只有本模块认可的短标签才从 stdout 返回。
     * 同时只允许一次推理。拥塞、子进程失败、超时及低置信结果都走手动流程。
     */
    public Optional<String> infer(Fixture fixture) {
        Path executable = modelDirectory.resolve("miyu-classifier");
        Path model = modelDirectory.resolve("model.mlmodelc");
        if (!enabled || !Files.isExecutable(SANDBOX_RUNNER) || !Files.isExecutable(executable)
                || !Files.isDirectory(model) || !inferenceSlot.tryAcquire()) {
            return Optional.empty();
        }
        Process process = null;
        try {
            var builder = new ProcessBuilder(SANDBOX_RUNNER.toString(), "-p", SANDBOX,
                    executable.toString(), "predict", model.toString()).redirectError(ProcessBuilder.Redirect.DISCARD);
            // Spring 进程持有本机数据库及会话配置；推理子进程不继承这些环境变量。
            builder.environment().clear();
            process = builder.start();
            try (var stdin = process.getOutputStream()) {
                stdin.write(fixture.read());
            }
            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS) || process.exitValue() != 0) return Optional.empty();
            try (var stdout = process.getInputStream()) {
                String label = new String(stdout.readNBytes(64), StandardCharsets.US_ASCII).strip();
                return LEVELS.contains(label) ? Optional.of(label) : Optional.empty();
            }
        } catch (IOException error) {
            return Optional.empty();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            inferenceSlot.release();
        }
    }
}
