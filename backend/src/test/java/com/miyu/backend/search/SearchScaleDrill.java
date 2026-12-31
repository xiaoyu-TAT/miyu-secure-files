package com.miyu.backend.search;

import com.miyu.backend.search.engine.Hit;
import com.miyu.backend.search.engine.Part;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 手动执行的本机容量观察。只在测试进程创建合成段落，不连接数据库、存储和模型。
 * 从 backend 运行 mvn -B -ntp -Dtest=SearchScaleDrill test。
 * 数字反映单线程、同一查询、已选定可见集合的内存检索，不代表请求耗时或并发能力。
 */
class SearchScaleDrill {
    private static final int WARMUP = 12;
    private static final int SAMPLES = 100;
    private static final String QUERY = "哪些供应商合同涉及违约赔偿";

    @Test
    void onlySearchChosenGenerationsAndDropTheirSnapshots() {
        for (int size : new int[]{24, 240, 1000}) {
            SearchDocuments documents = new SearchDocuments();
            try {
                Set<UUID> all = new HashSet<>();
                Set<UUID> subset = new HashSet<>();
                long started = System.nanoTime();
                for (int i = 0; i < size; i++) {
                    UUID id = new UUID(size, i + 1);
                    all.add(id);
                    // 将小集合放到批次顺序的末尾，便于发现先全库截断再过滤造成的空结果。
                    if (i >= size - 24) subset.add(id);
                    documents.put(id, List.of(new Part(1, "第 1 段", "第" + i +
                            "份合成供应商合同。双方确认货物到期后交付，未履行约定应承担违约赔偿。")), List.of());
                }
                long built = System.nanoTime() - started;
                assertEquals(all, documents.loaded());
                observe(documents, all, size, built);
                if (size > subset.size()) observe(documents, subset, size, built);

                // 使用过期的候选集合重新查一遍，避免把“外层提前减去已移除批次”误作回收成功。
                for (UUID id : subset) documents.drop(id);
                assertTrue(documents.find(subset, QUERY, null).isEmpty());
                assertEquals(size - 24, documents.loaded().size());
                assertTrue(documents.find(all, QUERY, null).stream().noneMatch(hit -> subset.contains(hit.generation())));
            } finally {
                documents.close();
            }
        }
    }

    private static void observe(SearchDocuments documents, Set<UUID> selected, int total, long builtNanos) {
        long[] nanos = new long[SAMPLES];
        for (int i = -WARMUP; i < SAMPLES; i++) {
            long started = System.nanoTime();
            List<Hit> hits = documents.find(selected, QUERY, null);
            if (i >= 0) nanos[i] = System.nanoTime() - started;
            assertEquals(12, hits.size());
            assertEquals(12L, hits.stream().map(Hit::generation).distinct().count());
            assertTrue(hits.stream().allMatch(hit -> selected.contains(hit.generation())));
        }
        Arrays.sort(nanos);
        // 最近秩，100 次有效样本中取有序第 50 与第 95 项。批次建立时间与查询分开统计。
        System.out.printf(Locale.ROOT, "SEARCH_SCALE total=%d selected=%d buildMs=%.3f n=%d p50Ms=%.3f p95Ms=%.3f%n",
                total, selected.size(), builtNanos / 1e6, SAMPLES, nanos[49] / 1e6, nanos[94] / 1e6);
    }
}
