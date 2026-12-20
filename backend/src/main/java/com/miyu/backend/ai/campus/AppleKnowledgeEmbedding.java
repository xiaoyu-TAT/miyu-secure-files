package com.miyu.backend.ai.campus;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** 通过禁网的本地子进程使用 Apple 简体中文句向量。调用只携带复核后的文本，不保留向量或正文。 */
@Component
public class AppleKnowledgeEmbedding {
    private static final int DIMENSION = 640;
    private static final int MAX_OUTPUT_BYTES = 96 * 1024;
    private static final Path SANDBOX = Path.of("/usr/bin/sandbox-exec");
    private final JsonMapper json;
    private final Path executable;
    private final boolean enabled;

    AppleKnowledgeEmbedding(JsonMapper json,
            @Value("${miyu.knowledge.semantic:false}") boolean enabled,
            @Value("${miyu.knowledge.embedding-directory:backend/.local/knowledge}") Path directory) {
        this.json = json;
        this.enabled = enabled;
        this.executable = directory.toAbsolutePath().resolve("miyu-embedding");
    }

    /**
     * 校园检索按输入顺序取回向量。每项须为 640 维有效向量，任一项出错就舍弃整批，
     * 以免问题和候选错位。模型未启用、超时或结果格式异常时返回空，由调用方继续词法匹配。
     */
    public Optional<double[][]> vectors(List<String> texts) {
        if (!enabled || !Files.isExecutable(SANDBOX) || !Files.isExecutable(executable)) return Optional.empty();
        Process model = null;
        try {
            var builder = new ProcessBuilder(SANDBOX.toString(), "-p", "(version 1)(allow default)(deny network*)",
                    executable.toString()).redirectError(ProcessBuilder.Redirect.DISCARD);
            builder.environment().clear();
            model = builder.start();
            writeInput(model, json.writeValueAsBytes(texts));
            final Process running = model;
            // 与子进程并行读取有上限的输出，避免大于管道容量时双方互相等待。
            var output = new FutureTask<>(() -> running.getInputStream().readNBytes(MAX_OUTPUT_BYTES + 1));
            Thread.startVirtualThread(output);
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            byte[] bytes = output.get(2, TimeUnit.SECONDS);
            if (bytes.length > MAX_OUTPUT_BYTES || !model.waitFor(end - System.nanoTime(), TimeUnit.NANOSECONDS)
                    || model.exitValue() != 0) return Optional.empty();
            double[][] values = json.readValue(bytes, double[][].class);
            if (values == null || values.length != texts.size()) return Optional.empty();
            for (double[] vector : values) {
                if (vector == null || vector.length != DIMENSION || !normalize(vector)) return Optional.empty();
            }
            return Optional.of(values);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (IOException | ExecutionException | TimeoutException | tools.jackson.core.JacksonException unavailable) {
            return Optional.empty();
        } finally {
            if (model != null && model.isAlive()) model.destroyForcibly();
        }
    }

    private static void writeInput(Process model, byte[] input) throws IOException {
        // 每批以问题开头，后接校园候选的示例问法。关闭管道表示本轮输入结束。
        try (var stdin = model.getOutputStream()) {
            stdin.write(input);
        }
    }

    /** 将向量原地缩放到单位长度，供检索时直接计算点积。零向量和非有限值都无法参与比较。 */
    private static boolean normalize(double[] vector) {
        double squared = 0;
        for (double value : vector) squared += value * value;
        if (!Double.isFinite(squared) || squared <= 0) return false;
        double magnitude = Math.sqrt(squared);
        for (int i = 0; i < vector.length; i++) vector[i] /= magnitude;
        return true;
    }

    /** 调用方传入维度相同且已归一化的句向量，返回相似度供候选资料重排使用。 */
    static double cosine(double[] left, double[] right) {
        // 进程返回后已经归一化，单位向量点积就是余弦相似度。
        double score = 0;
        for (int i = 0; i < left.length; i++) score += left[i] * right[i];
        return score;
    }
}
