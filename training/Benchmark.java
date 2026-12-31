package com.miyu.backend.ai.classification;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * 离线比较原有两条分类路径。由 evaluate.py 在临时目录与正式 Java 源码一起编译，
 * 不启动后端，也不读业务存储。标准输入每行是一份 UTF-8 正文的 Base64，
 * 仅用作管道分帧，不具有脱敏效果。输出严格限于耗时和固定档位。
 */
public final class Benchmark {
    private Benchmark() {}

    public static void main(String[] args) throws Exception {
        long start = System.nanoTime();
        var model = TextLevelModel.load();
        if (model == null) throw new IllegalStateException("无法加载 content-v1 语料");
        System.out.println(System.nanoTime() - start);
        var reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.US_ASCII));
        for (String line; (line = reader.readLine()) != null;) {
            // 数据集入口已检查长度与格式。两条路径共享规范化输入，计时各自包含规范化开销。
            var bytes = Base64.getDecoder().decode(line);
            if (bytes.length == 0 || bytes.length > ContentClassifier.MAX_BYTES) {
                throw new IllegalArgumentException("文档超出正文分级范围");
            }
            long begin = System.nanoTime();
            String text = ContentClassifier.normalize(new String(bytes, StandardCharsets.UTF_8));
            long ready = System.nanoTime();
            String rule = ContentClassifier.rules(text).isEmpty() ? "REVIEW" : "CONFIDENTIAL";
            long afterRule = System.nanoTime();
            var prediction = model.predict(text);
            String nearest = prediction == null ? "REVIEW" : prediction.topic().level.name();
            long afterModel = System.nanoTime();
            // 运行真实组合逻辑独立复核，避免分析脚本悄悄改变 Java 对无依据或号码的处理。
            var level = ContentClassifier.combine(text, model).suggestedSecurityLevel();
            System.out.printf("%s %s %s %d %d%n", rule, nearest, level == null ? "REVIEW" : level,
                    afterRule - begin, afterModel - afterRule + ready - begin);
        }
    }
}
