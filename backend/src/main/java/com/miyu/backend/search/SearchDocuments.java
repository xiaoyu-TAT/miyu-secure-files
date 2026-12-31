package com.miyu.backend.search;

import com.miyu.backend.search.engine.Hit;
import com.miyu.backend.search.engine.LocalIndex;
import com.miyu.backend.search.engine.Part;
import com.miyu.backend.search.engine.Redaction;
import jakarta.annotation.PreDestroy;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * 单实例本机检索目录。Lucene 在本地内存按批次建索引，未脱敏正文不落到明文临时文件。
 * 展示、向量化与问答只取整份处理过的安全副本，防止截断后再脱敏遗漏跨段信息。
 * 只有通过文件锁检查的任务能发布；所有读者还必须以数据库可见范围限定候选。
 */
@Component
@Profile("mysql")
public class SearchDocuments {
    private final LocalIndex index = new LocalIndex();
    private final Map<UUID, List<Part>> safe = new ConcurrentHashMap<>();
    private final Set<UUID> vectorized = ConcurrentHashMap.newKeySet();

    /** 同一批次的文字和向量顺序保持一致。版本变化只能换批，禁止原地替换正文。 */
    void put(UUID generation, List<Part> raw, List<float[]> vectors) {
        List<Part> masked = List.copyOf(Redaction.maskParts(raw));
        if (masked.size() != raw.size()) throw new IllegalStateException("处理后的段落数量已变化");
        for (int i = 0; i < masked.size(); i++) {
            if (masked.get(i).number() != i + 1) throw new IllegalStateException("片段编号不连续");
        }
        index.put(generation, raw, vectors);
        safe.put(generation, masked);
        if (vectors.isEmpty()) vectorized.remove(generation);
        else vectorized.add(generation);
    }

    void drop(UUID generation) {
        if (generation == null) return;
        safe.remove(generation);
        vectorized.remove(generation);
        index.drop(generation);
    }

    boolean contains(UUID generation) {
        return generation != null && safe.containsKey(generation) && index.contains(generation);
    }

    boolean hasVectors(UUID generation) {
        return contains(generation) && vectorized.contains(generation);
    }

    Set<UUID> loaded() { return Set.copyOf(safe.keySet()); }

    /** 结果没有脱敏副本时拒绝交付，不允许回退到 Hit 中的原文。 */
    Part snippet(UUID generation, int number) {
        var list = safe.get(generation);
        return list == null || number <= 0 || number > list.size() ? null : list.get(number - 1);
    }

    List<Hit> find(Set<UUID> generations, String question, float[] vector) {
        if (generations.isEmpty()) return List.of();
        return index.search(generations, question, vector, 12);
    }

    @PreDestroy
    void close() {
        safe.clear();
        vectorized.clear();
        index.close();
    }
}
