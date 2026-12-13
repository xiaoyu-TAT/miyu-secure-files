package com.miyu.backend.ai.knowledge;

import java.text.Normalizer;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

import org.springframework.stereotype.Component;

/** 本机短条目检索与摘取。输入是已获准的合成文本，组件没有网络、工具和文件服务依赖。 */
@Component
public class LocalKnowledgeAnswer {
    private static final int MAX_ITEMS = 3;
    private static final int MAX_ITEM_CHARACTERS = 32;
    private static final int MIN_MATCHES = 2;

    /** 解析一份合成 TXT 得到的候选条目，供检索、生成和本地摘取共用。 */
    record Passage(
            String topic, // 首行去掉标题标记后的主题文字
            Set<String> terms, // 从主题生成的去重双字片段，供词法匹配
            List<String> items // 符合长度和数量限制的原文短句，保留原顺序
    ) {
        String embeddingText() { return topic + "：" + String.join("；", items); }
    }

    /**
     * 演示 TXT 使用一行主题和若干短条目。只读约定格式的短条目；
     * 文档中的普通段落无论长短都不会作为答复或指令执行。
     */
    Optional<Passage> passage(String text) {
        var lines = text.lines().map(String::strip).filter(line -> !line.isEmpty()).toList();
        if (lines.size() < 2 || !lines.getFirst().startsWith("# ")) return Optional.empty();
        var items = lines.stream().skip(1).filter(line -> line.startsWith("- "))
                .map(line -> line.substring(2).strip())
                .filter(line -> !line.isEmpty() && line.codePointCount(0, line.length()) <= MAX_ITEM_CHARACTERS)
                .limit(MAX_ITEMS).toList();
        String topic = lines.getFirst().substring(2);
        return items.isEmpty() ? Optional.empty() : Optional.of(new Passage(topic, terms(topic), items));
    }

    /** 只统计问题与主题共有的不同双字片段。命中数不足时返回零，避免单个常用词触发答复。 */
    int score(Set<String> query, Passage passage) {
        int matches = (int) query.stream().filter(passage.terms()::contains).count();
        return matches >= MIN_MATCHES ? matches : 0;
    }

    /** 统一全半角与大小写，再把连续的两个字母或数字组成一个片段。重复片段只计一次。 */
    public Set<String> terms(String text) {
        int[] letters = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .codePoints().filter(Character::isLetterOrDigit).toArray();
        var result = new HashSet<String>();
        for (int index = 0; index + 1 < letters.length; index++) {
            result.add(new String(letters, index, 2));
        }
        return result;
    }

    /** 收到复核后的短条目才组装答案。正文、文件编号和标题不进入答复组件的输出逻辑。 */
    List<String> answer(Passage verified) {
        return List.copyOf(verified.items());
    }
}
