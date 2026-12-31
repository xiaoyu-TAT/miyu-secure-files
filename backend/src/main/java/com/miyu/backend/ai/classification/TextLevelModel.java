package com.miyu.backend.ai.classification;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 仅在本机运行的中文短文本分类器。用合成训练集中字符二元组、三元组的文档频率
 * 生成二值 TF-IDF 向量，选择余弦相似度最高的训练邻居。员工上传的资料不参加训练。
 * 每类业务语境分别保留最高得分，再用最低相似度和领先幅度决定是否给出建议。
 */
final class TextLevelModel {
    private static final String TRAINING = "/classification/" + ContentClassifier.MODEL_VERSION + ".tsv";
    private static final Pattern NUMBER = Pattern.compile("[0-9][0-9,.]*");
    private static final Pattern SENTENCE = Pattern.compile("[。！？!?；;\\r\\n\\u2028\\u2029]+");
    private static final Pattern OTHER = Pattern.compile("[^\\p{IsHan}#]+");
    // 去掉只说明“出现了金额”的公共片段。单有数值并不能区分工资、中标价和普通示例。
    private static final Set<String> AMOUNTS = Set.of("金额", "金额#", "额#", "额#元", "额#万",
            "为#", "为#元", "为#万", "#元", "#万", "万元", "#万元");
    // 单句超长时滑窗覆盖完整文本，窗口交叠能保留跨界词。阈值仅在开发集上选择。
    private static final int WINDOW = 72;
    private static final double UNKNOWN_WEIGHT_SQUARED = 4.0;
    private static final double MIN_SCORE = 0.20;
    private static final double MIN_LEAD = 0.035;

    /** 固定由低到高。模型只输出建议，并不决定授权、分享或降级审批。 */
    enum Level { PUBLIC, INTERNAL, CONFIDENTIAL, RESTRICTED }

    /** 档位来自已确认的类别映射。具体语境须由分类器比较，不能看到“工资”两个字就提级。 */
    enum Topic {
        PUBLIC_NOTICE(Level.PUBLIC), INTERNAL_GUIDE(Level.INTERNAL), BUSINESS_RECORD(Level.CONFIDENTIAL),
        PAYROLL_DETAIL(Level.RESTRICTED), BID_FLOOR(Level.RESTRICTED), SECRET_CUSTODY(Level.RESTRICTED);

        final Level level;

        Topic(Level level) { this.level = level; }

        boolean sensitive() { return level.compareTo(Level.CONFIDENTIAL) >= 0; }
    }

    /** score 是与最近训练邻居的余弦相似度，只在对外返回时四舍五入为整数分。 */
    record Prediction(Topic topic, double score) {
        int confidence() { return (int) Math.round(score * 100); }
    }

    private record Example(Topic topic, Set<String> terms) {}
    private record Vector(Topic topic, double norm) {}

    private final Map<String, Double> squaredWeights;
    private final List<Vector> vectors;
    private final Map<String, List<Integer>> neighbors;

    /**
     * 仅加载应用资源。每行四列为场景组、写作模板组、类别与合成文本，前两列用于检查切分，
     * 分类器不可用它们作特征。若资源缺失、重复或缺类则禁用语境模型，保留结构规则。
     */
    static TextLevelModel load() {
        try (var input = TextLevelModel.class.getResourceAsStream(TRAINING)) {
            if (input == null) return null;
            var reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8.newDecoder()));
            var rows = new ArrayList<Example>();
            var seen = new HashSet<String>();
            var topics = new HashSet<Topic>();
            for (String line; (line = reader.readLine()) != null; ) {
                String[] columns = line.split("\t", -1);
                if (columns.length != 4) return null;
                Topic topic = Topic.valueOf(columns[2]);
                String text = compact(ContentClassifier.normalize(columns[3]));
                if (text.length() < 3 || !seen.add(text)) return null;
                topics.add(topic);
                var linePoints = text.codePoints().toArray();
                var features = terms(linePoints, 0, linePoints.length);
                if (features.size() < 2) return null;
                rows.add(new Example(topic, features));
            }
            return topics.size() == Topic.values().length ? new TextLevelModel(rows) : null;
        } catch (IOException | IllegalArgumentException invalidTrainingSet) {
            return null;
        }
    }

    /** 一条样本中重复出现的词只算一次。预存平方权重以便快速复用点积和向量长度。 */
    private TextLevelModel(List<Example> rows) {
        Map<String, Integer> frequency = new HashMap<>();
        for (Example row : rows) {
            for (String term : row.terms()) frequency.merge(term, 1, Integer::sum);
        }
        var weights = new HashMap<String, Double>();
        frequency.forEach((term, count) -> {
            double idf = 1.0 + Math.log((1.0 + rows.size()) / (1.0 + count));
            weights.put(term, idf * idf);
        });
        squaredWeights = Map.copyOf(weights);
        vectors = rows.stream().map(row -> new Vector(row.topic(), norm(row.terms()))).toList();

        // 每个词只累加命中它的训练样本。对于多行文件，避免逐句扫描整份训练语料。
        var index = new HashMap<String, List<Integer>>();
        for (int i = 0; i < rows.size(); i++) {
            for (String term : rows.get(i).terms()) index.computeIfAbsent(term, unused -> new ArrayList<>()).add(i);
        }
        index.replaceAll((term, indexes) -> List.copyOf(indexes));
        neighbors = Map.copyOf(index);
    }

    /**
     * 对各句及其重叠窗口分别预测。保留达到阈值的最高档，其次比较相似度。
     * 这样前面的公开说明不会仅凭篇幅淹没文末的一段敏感业务记录。
     */
    Prediction predict(String text) {
        Prediction best = null;
        for (String sentence : SENTENCE.split(text)) {
            int[] line = compact(sentence).codePoints().toArray();
            for (int start = 0; start < line.length; start += WINDOW / 2) {
                int end = Math.min(line.length, start + WINDOW);
                Prediction current = nearest(terms(line, start, end));
                if (current != null && (best == null || stricter(current, best))) best = current;
                if (end == line.length) break;
            }
        }
        return best;
    }

    private static boolean stricter(Prediction current, Prediction best) {
        int rank = current.topic().level.compareTo(best.topic().level);
        return rank > 0 || (rank == 0 && current.score() > best.score());
    }

    /** 数值统一成占位符，保留“实发金额”与“工资制度”的上下文差异，不学习具体数字。 */
    private static String compact(String sentence) {
        return OTHER.matcher(NUMBER.matcher(sentence).replaceAll("#")).replaceAll("");
    }

    /** 以 Unicode 码点为单位，避免切开扩展汉字。迭代顺序固定，便于复算相似度。 */
    private static Set<String> terms(int[] line, int start, int end) {
        var result = new LinkedHashSet<String>();
        for (int n = 2; n <= 3; n++) {
            for (int i = start; i + n <= end; i++) result.add(new String(line, i, n));
        }
        result.removeAll(AMOUNTS);
        return result;
    }

    /** 未见过的特征不贡献点积，但计入分母，避免只匹配一小段常见文字即给出很高的分数。 */
    private double norm(Set<String> terms) {
        double sum = 0;
        for (String term : terms) sum += squaredWeights.getOrDefault(term, UNKNOWN_WEIGHT_SQUARED);
        return Math.sqrt(sum);
    }

    /** 一个孤立二元组不足以判断语境。领先幅度只比较不同档位，多个高敏语境不能相互抵消。 */
    private Prediction nearest(Set<String> input) {
        if (input.size() < 2) return null;
        double length = norm(input);
        double[] scores = new double[Topic.values().length];
        double[] dots = new double[vectors.size()];
        int[] matches = new int[vectors.size()];
        for (String term : input) {
            var hits = neighbors.get(term);
            if (hits == null) continue;
            double weight = squaredWeights.get(term);
            for (int index : hits) {
                dots[index] += weight;
                matches[index]++;
            }
        }
        for (int index = 0; index < vectors.size(); index++) {
            if (matches[index] < 2) continue;
            Vector vector = vectors.get(index);
            int i = vector.topic().ordinal();
            scores[i] = Math.max(scores[i], dots[index] / length / vector.norm());
        }
        Topic best = Topic.PUBLIC_NOTICE;
        for (Topic topic : Topic.values()) {
            if (scores[topic.ordinal()] > scores[best.ordinal()]) best = topic;
        }
        double top = scores[best.ordinal()];
        double second = 0;
        for (Topic topic : Topic.values()) {
            if (topic.level != best.level) second = Math.max(second, scores[topic.ordinal()]);
        }
        return top >= MIN_SCORE && top - second >= MIN_LEAD ? new Prediction(best, top) : null;
    }
}
