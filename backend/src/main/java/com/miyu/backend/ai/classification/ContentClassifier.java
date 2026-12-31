package com.miyu.backend.ai.classification;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 首版、换版、历史恢复为新版共用的本机正文分级入口。调用方先鉴权并通过上传检查，
 * 再把服务端识别的媒体类型和同一份字节交给 assess。这里不读磁盘上的用户原件，
 * 不向外部服务传输内容，不缓存输入、打印命中值或代替员工确认。
 *
 * 阅读顺序为 assess 的输入边界、rules 的结构特征、TextLevelModel 的语境判断和 combine 的合并。
 * 旧的合成样例及其子进程单独保留，普通正文始终不会传给旧模型。
 */
public final class ContentClassifier {
    public static final String MODEL_VERSION = "content-v1";
    public static final int MAX_BYTES = 65_536;

    // 只识别形状，不能据此认定号码真实有效。允许常见的 3-4-4 分组及国家码，
    // 左右数字边界阻止把长流水号的一部分误认成手机号。全角数字先经兼容规范化。
    private static final Pattern MOBILE = Pattern.compile(
            "(?<![0-9])(?:\\+?86[ \\t-]?)?1[3-9][0-9][ \\t-]?[0-9]{4}[ \\t-]?[0-9]{4}(?![0-9])");
    private static final Pattern ID_CARD = Pattern.compile(
            "(?<![0-9])[1-9][0-9]{5}(?:19|20)[0-9]{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12][0-9]|3[01])[0-9]{3}[0-9Xx](?![0-9])");
    private static final Pattern FORMAT = Pattern.compile("\\p{Cf}");

    private ContentClassifier() {}

    /** 只带固定类别与分数。置信度为支持该建议的模型相似度，纯规则结论没有模型分数。 */
    public record Assessment(String status, String suggestedSecurityLevel, List<String> reasonCodes,
                             Integer confidence, String modelVersion) {
        public Assessment {
            reasonCodes = List.copyOf(reasonCodes);
        }
    }

    /**
     * 只分析整份有界的 UTF-8 TXT。截取前缀可能漏掉尾部的工资或证件信息，
     * 因此超限、非文本、非法编码和有效证据不足均明确返回未分析，不能按公开处理。
     */
    public static Assessment assess(String mediaType, byte[] body) {
        if (!"text/plain".equals(mediaType)) return unavailable("UNSUPPORTED_MEDIA");
        if (body == null || body.length == 0) return unavailable("INVALID_TEXT");
        if (body.length > MAX_BYTES) return unavailable("TEXT_TOO_LARGE");
        try {
            String decoded = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
            if (decoded.chars().anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t')) {
                return unavailable("INVALID_TEXT");
            }
            String text = normalize(decoded);
            if (text.isBlank()) return unavailable("INVALID_TEXT");
            return combine(text, ModelHolder.INSTANCE);
        } catch (CharacterCodingException invalid) {
            return unavailable("INVALID_TEXT");
        }
    }

    /** 规则与模型以及它们的独立评测共用同一规范化过程。 */
    static String normalize(String text) {
        return FORMAT.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC)).replaceAll("");
    }

    /** 每类特征至多登记一次。命中多个号码也不传递具体数量、偏移量或原文。 */
    static List<String> rules(String text) {
        List<String> reasons = new ArrayList<>(2);
        if (MOBILE.matcher(text).find()) reasons.add("MOBILE_PATTERN");
        if (ID_CARD.matcher(text).find()) reasons.add("ID_CARD_PATTERN");
        return reasons;
    }

    /**
     * 证件或手机号至少建议机密。较低的模型结论不能抵消规则，也不展示无关分数。
     * 模型部署不完整时仍可给出规则结论。没有可靠依据时交回人工确认。
     */
    static Assessment combine(String text, TextLevelModel model) {
        List<String> reasons = rules(text);
        var prediction = model == null ? null : model.predict(text);
        if (!reasons.isEmpty() && (prediction == null || !prediction.topic().sensitive())) {
            return new Assessment("AVAILABLE", "CONFIDENTIAL", reasons, null, MODEL_VERSION);
        }
        if (prediction == null) return unavailable(model == null ? "MODEL_UNAVAILABLE" : "LOW_CONFIDENCE");
        reasons.add(prediction.topic().name());
        return new Assessment("AVAILABLE", prediction.topic().level.name(), reasons, prediction.confidence(), MODEL_VERSION);
    }

    private static Assessment unavailable(String reason) {
        return new Assessment("UNAVAILABLE", null, List.of(reason), null, MODEL_VERSION);
    }

    /** 首次有效 TXT 请求才加载随应用打包的合成训练语料，只构建一次只读模型。 */
    private static final class ModelHolder {
        private static final TextLevelModel INSTANCE = TextLevelModel.load();
    }
}
