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

    record Passage(String topic, Set<String> terms, List<String> items) {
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

    int score(Set<String> query, Passage passage) {
        int matches = (int) query.stream().filter(passage.terms()::contains).count();
        return matches >= MIN_MATCHES ? matches : 0;
    }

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
