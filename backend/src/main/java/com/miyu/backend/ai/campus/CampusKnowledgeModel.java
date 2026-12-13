package com.miyu.backend.ai.campus;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** 禁网的本机语言模型只对一份已复核资料做条目选择。输出是序号，正文和引用由服务端组装。 */
@Component
class CampusKnowledgeModel {
    private static final Path SANDBOX = Path.of("/usr/bin/sandbox-exec");
    private static final int TIMEOUT_SECONDS = 12;
    private static final int MAX_OUTPUT_BYTES = 1024;
    private static final String COMPLETION_MARKER = " [end of text]";
    private static final Selection FALLBACK = new Selection("FALLBACK", List.of());
    private static final Pattern CAMPUSES = Pattern.compile("(?:南|北|月亮岛|百果园)校区");
    private static final Pattern LOCATION_QUESTION = Pattern.compile("在哪|去哪|哪里|哪办|地点|地址|什么地方");
    private static final List<Pattern> QUALIFIERS = List.of(
            Pattern.compile("(?<![0-9])[0-9]{1,5}号"), CAMPUSES, Pattern.compile("在校生|毕业生"));
    private static final String SYSTEM = """
            你是中文知识库助手。资料已经按问题找到。选择最直接回答问题的事实编号。
            示例：标题为学生证明办理，问北区在哪里打印，编号 2 写北区示例楼，输出 [2]。
            只输出数组。若未指定单个校区，可选多个相关编号。如果资料和问题明显无关，输出 []。
            """;

    /** 本机模型选出的事实序号。模型不可用时可沿用规则筛选出的候选。 */
    record Selection(
            String state, // LOCAL_MODEL 表示采用模型选择，FALLBACK 表示回退到规则结果
            List<Integer> indices // 原资料中从 1 起算的事实编号，发布时再从对应版本取原句
    ) {}

    /** 传入子进程的一条候选事实，筛选后仍保留原始编号。 */
    private record Fact(
            int id, // 此句在完整事实列表中的序号
            String fact // 本轮复核过的事实原文
    ) {}

    /** 本机推理的结构化输入，引用地址和用户身份留在服务端。 */
    private record PromptData(
            String question, // 用户本轮提交的问题
            String topic, // 命中资料的标题
            List<Fact> facts // 按校区、办理对象等条件筛选出的候选事实
    ) {}

    private final boolean enabled;
    private final Path executable;
    private final Path model;
    private final JsonMapper json;
    // 本机实例只开一个推理进程。其他并发问答仍可使用原有摘取链路。
    private final Semaphore capacity = new Semaphore(1);

    CampusKnowledgeModel(JsonMapper json, @Value("${miyu.knowledge.hutb-ai:false}") boolean enabled,
                         @Value("${miyu.knowledge.hutb-ai-directory:backend/.local/campus-ai}") Path directory) {
        this.json = json;
        this.enabled = enabled;
        Path root = directory.toAbsolutePath();
        this.executable = root.resolve("runtime/llama-completion");
        this.model = root.resolve("model.gguf");
    }

    /** 此开关仅决定是否尝试模型选取，不能代替成员权限和来源版本检查。 */
    boolean enabled() { return enabled; }

    /** 只接收问题、获准资料标题和事实条目。模型无法选出依据时仍提供经复核的摘取。 */
    Selection select(String question, String title, List<String> facts) {
        List<Integer> eligible = eligibleFacts(question, facts);
        var fallback = new Selection("FALLBACK", eligible);
        if (!enabled || facts.isEmpty() || facts.size() > 5 || !Files.isExecutable(SANDBOX)
                || !Files.isExecutable(executable) || !Files.isReadable(model) || !capacity.tryAcquire()) return fallback;
        Process process = null;
        try {
            var builder = new ProcessBuilder(SANDBOX.toString(), "-p", "(version 1)(allow default)(deny network*)",
                    executable.toString(), "--model", model.toString(), "--file", "/dev/stdin", "--no-conversation",
                    "--no-display-prompt", "--simple-io", "--offline", "--no-escape", "--no-warmup", "--log-verbosity", "0",
                    "--ctx-size", "2048", "--n-predict", "24",
                    "--temp", "0", "--grammar", grammar(eligible))
                    .redirectError(ProcessBuilder.Redirect.DISCARD);
            builder.environment().clear();
            process = builder.start();
            Process started = process;
            // 并发读取带上限的子进程输出。问题和事实通过管道输入，避免进入文件、进程参数和日志。
            var output = new FutureTask<>(() -> started.getInputStream().readNBytes(MAX_OUTPUT_BYTES + 1));
            Thread.startVirtualThread(output);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
            try (var stdin = process.getOutputStream()) { stdin.write(prompt(question, title, facts, eligible)); }
            byte[] bytes = output.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            if (bytes.length > MAX_OUTPUT_BYTES || !process.waitFor(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
                    || process.exitValue() != 0) return fallback;
            // 固定版本命令行在生成结束后附带结束标记。去掉确定的末尾标记，再严格解析整个 JSON。
            String completion = new String(bytes, StandardCharsets.UTF_8).strip();
            if (completion.endsWith(COMPLETION_MARKER)) {
                completion = completion.substring(0, completion.length() - COMPLETION_MARKER.length());
            }
            var selection = parseSelection(json, completion.getBytes(StandardCharsets.UTF_8), facts.size());
            // 解析阶段只能确认编号处在全文范围，还要确认每一项属于本次允许选择的子集。空选或越界时使用规则结果。
            if (selection.indices().isEmpty() || !eligible.containsAll(selection.indices())) return fallback;
            return new Selection(selection.state(), retainCampusOptions(question, facts, eligible, selection.indices()));
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return fallback;
        } catch (IOException | ExecutionException | TimeoutException | JacksonException unavailable) {
            return fallback;
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            capacity.release();
        }
    }

    /** 能从原句核对明确的地址、校区或办理对象时缩小候选，普通问法仍可比较整份资料。 */
    static List<Integer> eligibleFacts(String question, List<String> facts) {
        String query = compact(question);
        var candidates = IntStream.rangeClosed(1, facts.size()).boxed().toList();
        for (var pattern : QUALIFIERS) {
            var requested = pattern.matcher(query).results().map(MatchResult::group).distinct().toList();
            if (requested.isEmpty()) continue;
            var narrowed = candidates.stream().filter(index -> {
                var actual = pattern.matcher(compact(facts.get(index - 1))).results().map(MatchResult::group).toList();
                return requested.stream().anyMatch(actual::contains);
            }).toList();
            if (!narrowed.isEmpty()) candidates = narrowed;
        }
        return candidates;
    }

    /** 查询办理地点时保留同份资料中适用的其他校区。明确指定的地点已经由候选筛选限制。 */
    static List<Integer> retainCampusOptions(String question, List<String> facts, List<Integer> eligible, List<Integer> selected) {
        if (!LOCATION_QUESTION.matcher(question).find()
                || selected.stream().noneMatch(index -> CAMPUSES.matcher(facts.get(index - 1)).find())) return selected;
        var ordered = new LinkedHashSet<>(selected);
        eligible.stream().filter(index -> CAMPUSES.matcher(facts.get(index - 1)).find()).forEach(ordered::add);
        return ordered.stream().limit(3).toList();
    }

    private static String compact(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).replaceAll("\\s+", "");
    }

    /** 只序列化允许选择的事实，保留原编号，便于发布时回到同一个已复核版本取句。 */
    private byte[] prompt(String question, String title, List<String> facts, List<Integer> eligible) {
        var numbered = eligible.stream().map(i -> new Fact(i, facts.get(i - 1))).toList();
        // 转义左尖括号，避免问题或资料中的字面文本成为 Qwen 聊天模板控制符。
        String payload = json.writeValueAsString(new PromptData(question, title, numbered)).replace("<", "\\u003c");
        return ("<|im_start|>system\n" + SYSTEM + "<|im_end|>\n<|im_start|>user\n" + payload
                + "<|im_end|>\n<|im_start|>assistant\n").getBytes(StandardCharsets.UTF_8);
    }

    /** 根据本轮可选编号构造输出语法，要求模型只返回空数组或至多三个编号。解析时仍须独立校验。 */
    private static String grammar(List<Integer> eligible) {
        String ids = String.join(" | ", eligible.stream().map(id -> "\"" + id + "\"").toList());
        int extra = Math.min(2, eligible.size() - 1);
        String items = extra == 0 ? "id" : "id ( ws \",\" ws id ){0," + extra + "}";
        return "root ::= \"[\" ws ( " + items + " )? ws \"]\"\n"
                + "id ::= " + ids + "\nws ::= [ \\t\\n\\r]*\n";
    }

    /** 二次验证输出类型、编号范围和重复项。空数组是模型明确判断资料不足。 */
    static Selection parseSelection(JsonMapper json, byte[] output, int factCount) {
        try {
            var array = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(output);
            if (array == null || !array.isArray() || array.size() > 3) return FALLBACK;
            var indices = new ArrayList<Integer>();
            for (var node : array) {
                if (!node.isIntegralNumber() || !node.canConvertToInt()) return FALLBACK;
                int id = node.asInt();
                if (id < 1 || id > factCount || indices.contains(id)) return FALLBACK;
                indices.add(id);
            }
            return new Selection("LOCAL_MODEL", List.copyOf(indices));
        } catch (JacksonException invalid) {
            return FALLBACK;
        }
    }
}
