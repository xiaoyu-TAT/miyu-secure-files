package com.miyu.backend.search.engine;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import org.apache.lucene.analysis.cjk.CJKAnalyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.MultiReader;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.util.VectorUtil;

/**
 * 一轮版本处理对应一份只读内存索引和一组可选的本地向量。没有数据库或网络访问。
 * 读者只组合服务层已核准的批次，未授权文件既不能挤占候选，也不参与词频统计。
 * 原始词项、片段与向量均不写磁盘。调用方负责在换版/撤回时失效并在展示前复核和脱敏。
 *
 * 阅读顺序为 put 完整构建、search 限定范围、两路召回和排序，最后看 drop 的回收边界。
 */
public final class LocalIndex implements AutoCloseable {
    private static final int MAX_DIMENSIONS = 4096;
    // 将接近正交的噪声向量排除在候选之外。经验下限只用于排序，不能据此推断用户有权阅读。
    private static final double MIN_COSINE = 0.45;
    private final Map<UUID, Snapshot> snapshots = new HashMap<>();
    private final ReentrantReadWriteLock access = new ReentrantReadWriteLock(true);
    private boolean closed;

    /**
     * parts 按连续的片段编号传入，向量要么为空，要么逐一对应，不能只索引前半份。
     * 较慢的构建不阻塞其他读取。仅在整份索引可读后才替换，构建失败时原快照不变。
     * 业务批次是否仍有效由上层在发布前后核对，这里不把旧批次重定向到新文件。
     */
    public void put(UUID generation, List<Part> parts, List<float[]> vectors) {
        Objects.requireNonNull(generation);
        Snapshot ready = Snapshot.build(generation, List.copyOf(parts), vectors);
        access.writeLock().lock();
        try {
            if (closed) {
                ready.close();
                throw new IllegalStateException("本地检索已关闭");
            }
            Snapshot previous = snapshots.put(generation, ready);
            if (previous != null) previous.close();
        } finally {
            access.writeLock().unlock();
        }
    }

    /** 重复清理不报错。返还写锁前先从候选集合移除，再释放这一代独占的 Lucene 资源。 */
    public void drop(UUID generation) {
        access.writeLock().lock();
        try {
            Snapshot removed = snapshots.remove(generation);
            if (removed != null) removed.close();
        } finally {
            access.writeLock().unlock();
        }
    }

    /** 只表示本进程存在快照，不能作为可见性或外发资格的依据。 */
    public boolean contains(UUID generation) {
        access.readLock().lock();
        try {
            return snapshots.containsKey(generation);
        } finally {
            access.readLock().unlock();
        }
    }

    /**
     * allowed 由服务端按当前可读版本生成，空范围绝不回退成全库检索。
     * queryVector 为空时完全不访问向量。结果仍是候选，part() 与传入的文本相同，不可直接外发。
     */
    public List<Hit> search(Set<UUID> allowed, String question, float[] queryVector, int limit) {
        if (allowed == null || allowed.isEmpty() || question == null || question.isBlank() || limit < 1) return List.of();
        access.readLock().lock();
        try {
            if (closed) throw new IllegalStateException("本地检索已关闭");
            List<Snapshot> scope = allowed.stream().filter(Objects::nonNull).sorted()
                    .map(snapshots::get).filter(Objects::nonNull).toList();
            if (scope.isEmpty()) return List.of();

            int window = Math.min(512, Math.max(32, Math.min(limit, 128) * 4));
            Map<Source, Double> totals = new HashMap<>();
            SearchTerms terms = SearchTerms.parse(question);
            lexical(scope, terms, window, totals);
            if (queryVector != null) semantic(scope, unit(queryVector), window, totals);
            return rank(totals, terms, limit);
        } catch (IOException failure) {
            // 不能把带词项或内部路径的异常传给日志和浏览器，也不能把索引故障误报成没有命中。
            throw new IllegalStateException("本地检索暂不可用");
        } finally {
            access.readLock().unlock();
        }
    }

    /** 以真实可读的片段集做 BM25 相关性排序。组合 Reader 不拥有各个快照的资源。 */
    private static void lexical(List<Snapshot> scope, SearchTerms terms, int window,
                                Map<Source, Double> scores) throws IOException {
        if (terms.empty()) return;
        IndexReader[] readers = scope.stream().map(snapshot -> snapshot.reader).toArray(IndexReader[]::new);
        try (MultiReader reader = new MultiReader(readers, false)) {
            var searcher = new IndexSearcher(reader);
            var stored = searcher.storedFields();
            int rank = 0;
            for (var hit : searcher.search(terms.query(), window).scoreDocs) {
                Document fields = stored.document(hit.doc);
                UUID id = UUID.fromString(fields.get("generation"));
                int offset = fields.getField("offset").numericValue().intValue();
                scores.put(new Source(id, offset), 1.0 / (20 + ++rank));
            }
        }
    }

    /**
     * 演示规模直接比较已授权的单位向量。精确点积即余弦相似度，查询时只暂存窗口内最好的候选。
     * 向量维度不同不能比较，仅保留全文结果。模型身份和处理许可由上层在检索前核对。
     */
    private static void semantic(List<Snapshot> scope, float[] query, int window, Map<Source, Double> scores) {
        Comparator<Neighbor> bestFirst = Comparator.comparingDouble(Neighbor::similarity).reversed()
                .thenComparing(value -> value.source().generation()).thenComparingInt(value -> value.source().offset());
        var best = new PriorityQueue<>(window, bestFirst.reversed());
        for (Snapshot snapshot : scope) {
            if (snapshot.vectors.isEmpty() || snapshot.vectors.getFirst().length != query.length) continue;
            for (int i = 0; i < snapshot.vectors.size(); i++) {
                double cosine = VectorUtil.dotProduct(query, snapshot.vectors.get(i));
                if (cosine < MIN_COSINE) continue;
                var candidate = new Neighbor(new Source(snapshot.id, i), cosine);
                if (best.size() < window || bestFirst.compare(candidate, best.element()) < 0) {
                    if (best.size() == window) best.remove();
                    best.add(candidate);
                }
            }
        }
        // BM25 和余弦的原始分数不可直接相加。按各自名次融合，弱近邻的贡献再按余弦衰减。
        int rank = 0;
        for (Neighbor neighbor : best.stream().sorted(bestFirst).toList()) {
            scores.merge(neighbor.source(), neighbor.similarity() / (20 + ++rank), Double::sum);
        }
    }

    /** 优先呈现不同文件的首个依据，剩余位置再补同文件的其他段落，避免一份长文占满首屏。 */
    private List<Hit> rank(Map<Source, Double> scores, SearchTerms terms, int limit) {
        var ordered = new ArrayList<Hit>(scores.size());
        scores.forEach((source, score) -> {
            Part part = snapshots.get(source.generation()).parts.get(source.offset());
            ordered.add(new Hit(source.generation(), part, score * terms.evidence(part.text())));
        });
        ordered.sort(Comparator.comparingDouble(Hit::score).reversed().thenComparing(Hit::generation)
                .thenComparingInt(hit -> hit.part().number()));
        Set<UUID> shown = new HashSet<>();
        List<Hit> first = new ArrayList<>(), remaining = new ArrayList<>();
        for (Hit hit : ordered) {
            if (shown.add(hit.generation())) first.add(hit);
            else remaining.add(hit);
        }
        first.addAll(remaining);
        return List.copyOf(first.subList(0, Math.min(limit, first.size())));
    }

    /** 复制、验证并单位化，防止调用方复用原数组改变已发布的结果。使用 double 累加避免平方溢出。 */
    private static float[] unit(float[] input) {
        if (input == null || input.length == 0 || input.length > MAX_DIMENSIONS) throw invalidVector();
        float[] copy = input.clone();
        double sum = 0;
        for (float value : copy) sum += (double) value * value;
        if (!Double.isFinite(sum) || sum == 0) throw invalidVector();
        double length = Math.sqrt(sum);
        for (int i = 0; i < copy.length; i++) copy[i] = (float) (copy[i] / length);
        return copy;
    }

    private static IllegalArgumentException invalidVector() {
        return new IllegalArgumentException("向量无效或与片段不匹配");
    }

    @Override public void close() {
        access.writeLock().lock();
        try {
            closed = true;
            boolean failed = false;
            for (var snapshot : snapshots.values()) {
                try {
                    snapshot.close();
                } catch (IllegalStateException failure) {
                    failed = true;
                }
            }
            snapshots.clear();
            if (failed) throw new IllegalStateException("本地索引未完全关闭");
        } finally {
            access.writeLock().unlock();
        }
    }

    private record Source(UUID generation, int offset) {}
    private record Neighbor(Source source, double similarity) {}

    /** 每个批次单独建索引，删除后不留在共享段的已删除文档中，也不落盘。 */
    private static final class Snapshot implements AutoCloseable {
        private final UUID id;
        private final ByteBuffersDirectory directory;
        private final DirectoryReader reader;
        private final List<Part> parts;
        private final List<float[]> vectors;

        private Snapshot(UUID id, ByteBuffersDirectory directory, DirectoryReader reader,
                         List<Part> parts, List<float[]> vectors) {
            this.id = id;
            this.directory = directory;
            this.reader = reader;
            this.parts = parts;
            this.vectors = vectors;
        }

        static Snapshot build(UUID id, List<Part> parts, List<float[]> input) {
            if (parts.isEmpty()) throw new IllegalArgumentException("缺少正文片段");
            if (input == null || (!input.isEmpty() && input.size() != parts.size())) throw invalidVector();
            var vectors = input.stream().map(LocalIndex::unit).toList();
            if (vectors.stream().anyMatch(v -> v.length != vectors.getFirst().length)) throw invalidVector();
            var directory = new ByteBuffersDirectory();
            boolean complete = false;
            try {
                try (var analyzer = new CJKAnalyzer();
                     var writer = new IndexWriter(directory, new IndexWriterConfig(analyzer))) {
                    for (int i = 0; i < parts.size(); i++) {
                        Part part = parts.get(i);
                        if (part.number() != i + 1) throw new IllegalArgumentException("片段编号必须从一开始连续递增");
                        var doc = new Document();
                        doc.add(new StoredField("generation", id.toString()));
                        doc.add(new StoredField("offset", i));
                        doc.add(new TextField("body", SearchTerms.normalize(part.text()), Field.Store.NO));
                        writer.addDocument(doc);
                    }
                }
                var result = new Snapshot(id, directory, DirectoryReader.open(directory), parts, vectors);
                complete = true;
                return result;
            } catch (IOException failure) {
                throw new IllegalStateException("无法建立本地索引");
            } finally {
                if (!complete) release(directory, null);
            }
        }

        private static void release(ByteBuffersDirectory directory, DirectoryReader reader) {
            // 先关闭读者，即使关闭失败也继续释放目录。未完成构建的批次还没有 reader。
            try (directory; reader) {
                // 资源都由 try-with-resources 回收。
            } catch (IOException failure) {
                throw new IllegalStateException("无法关闭本地索引");
            }
        }

        @Override public void close() {
            release(directory, reader);
        }
    }
}
