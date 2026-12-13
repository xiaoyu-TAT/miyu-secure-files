package com.miyu.backend.ai.knowledge;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipInputStream;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;

import com.miyu.backend.repository.KnowledgeRepository.Entry;
import com.miyu.backend.repository.KnowledgeRepository.Source;
import com.miyu.backend.storage.PrivateFileStorage;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

/**
 * 针对已登记教学材料和企业办事资料的本机原文摘取。文件版本和密级由调用方筛选，
 * 缓存仅保存已解密过的不可变版本片段；每次查询仍先按当前成员的文件权限选取候选。
 */
@Component
@Profile("mysql")
class TeamKnowledgeDocuments {

    /** 本地摘取的最终候选。发布前仍由 KnowledgeAccess 核对来源。 */
    record Match(
            Source source, // 命中的文件版本及核准密级
            List<String> answer // 选中章节里的原文，按答复条目组织
    ) {}

    /** 按原件模板切分的最小问答单元。 */
    record Section(
            String prompt, // 用于匹配的原问题或章节标题与提示词
            String text // 作为答复依据的原文或台账数值
    ) {}

    /** 保存当前最高分的候选，跨资料出现同分时还需判断歧义。 */
    private record Ranked(
            Entry entry, // 用户本轮有权读取的资料
            Section section, // 该资料与问题最匹配的章节
            double score // 匹配度，完整问法优先于近似匹配
    ) {}
    private final PrivateFileStorage storage;
    private final Map<java.util.UUID, List<Section>> recent = new LinkedHashMap<>(256, 0.75f, true);

    TeamKnowledgeDocuments(PrivateFileStorage storage) { this.storage = storage; }

    /** 精确问句优先；改写问法需足够的场景或问题词重合，弱命中时保留“依据不足”。 */
    Match find(String question, List<Entry> allowed) {
        String query = normalize(question);
        Set<String> terms = pairs(query);
        // 词频按当前用户可读的企业问答计算。其他人的文件不会改变排名或是否命中。
        var business = new ArrayList<BusinessPassage>();
        var frequencies = new HashMap<String,Integer>();
        for (Entry entry : allowed) {
            if (!kind(entry.title()).isEmpty()) continue;
            var title = businessTerms(scenario(entry.title()));
            for (Section section : sections(entry)) {
                var passage = new BusinessPassage(entry,section,title,businessTerms(section.prompt()),businessTerms(section.text()));
                var all = new HashSet<>(title);
                all.addAll(passage.prompt());
                all.addAll(passage.answer());
                for (String term : all) frequencies.merge(term,1,Integer::sum);
                business.add(passage);
            }
        }
        Ranked best = null;
        boolean ambiguous = false;
        for (Entry entry : allowed) {
            String kind = kind(entry.title());
            if (kind.isEmpty() || contradictsKind(query, kind)) continue;
            String name = normalize(scenario(entry.title()));
            Set<String> nameTerms = pairs(name);
            int topicHits = overlap(terms, nameTerms);
            boolean named = query.contains(name);
            if (!named && (topicHits < 2 || topicHits < nameTerms.size() * .46)) continue;
            List<Section> parts = sections(entry);
            for (Section part : parts) {
                String questionText = normalize(part.prompt());
                Set<String> partTerms = pairs(questionText);
                int hits = overlap(terms, partTerms);
                boolean exact = query.equals(questionText);
                boolean example = query.equals(normalize(entry.example())) && part == parts.getFirst();
                double score;
                if (example || exact) score = 1000;
                else {
                    // 场景词只确定候选文件。具体回答必须匹配步骤、数字、原因、交接等原文章节。
                    if (hits == 0 && !query.equals(name)) continue;
                    score = (named ? 45 : 22.0 * topicHits / nameTerms.size()) + Math.min(hits, 10) * 3.0;
                    if (!kind.isEmpty() && query.contains(kind)) score += 12;
                    if (query.equals(name) && part == parts.getFirst()) score += 1;
                }
                if (best == null || score > best.score()) {
                    best = new Ranked(entry, part, score);
                    ambiguous = false;
                } else if (score == best.score() && !scenario(entry.title()).equals(scenario(best.entry().title()))) {
                    ambiguous = true;
                }
            }
        }
        // 将企业问答与前面的教学资料比较。不同来源并列第一时无法确定引用，返回空结果。
        var businessQuery = businessTerms(query);
        for (var candidate : business) {
            if (contradictsKind(query, "")) continue;
            boolean exact = query.equals(normalize(candidate.section().prompt()));
            double score = exact ? 1000 : candidate.score(businessQuery,frequencies,business.size());
            if (score <= 0) continue;
            if (best == null || score > best.score()) {
                best = new Ranked(candidate.entry(), candidate.section(), score);
                ambiguous = false;
            } else if (score == best.score() && !candidate.entry().source().equals(best.entry().source())) {
                ambiguous = true;
            }
        }
        return best == null || ambiguous ? null : new Match(best.entry().source(), List.of(best.section().text()));
    }

    /** 企业问答的问题、回答和主题分别计分，低频业务词比通用问词权重大。 */
    private record BusinessPassage(
            Entry entry, // 候选企业资料及当前版本
            Section section, // 原件中配对的一问一答
            Set<String> title, // 业务场景标题的词组集合
            Set<String> prompt, // 原始问题归一化后的词组集合
            Set<String> answer // 原答复归一化后的词组集合
    ) {
        double score(Set<String> query, Map<String,Integer> frequencies, int count) {
            double weighted = 0;
            int hits = 0, evidenceHits = 0;
            for (String term : query) {
                boolean inPrompt = prompt.contains(term), inAnswer = answer.contains(term), inTitle = title.contains(term);
                if (!inPrompt && !inAnswer && !inTitle) continue;
                hits++;
                if (inPrompt || inAnswer) evidenceHits++;
                double rarity = 1 + Math.log((count + 1.0) / (frequencies.get(term) + 1.0));
                weighted += rarity * ((inPrompt ? 1.2 : 0) + (inAnswer ? .8 : 0) + (inTitle ? .65 : 0));
            }
            if (hits < 3 || evidenceHits < 2) return 0;
            double score = weighted / (1 + Math.log1p(prompt.size()/15.0));
            return score >= 7 ? score : 0;
        }
    }

    /** 把企业问法中的同义词换成统一用语，再去掉普通疑问词，降低与业务无关的文字重合。 */
    private static Set<String> businessTerms(String raw) {
        String text = normalize(raw).replace("直接文件授权","文件直接授权").replace("转给","转派")
                .replace("交代","交接").replace("新同事","接手").replace("资料","材料")
                .replace("到期","期满").replace("复查","复核").replace("签署","签订");
        return pairs(text.replaceAll("哪些|怎么|如何|怎样|什么|需要",""));
    }

    /** 仅按获准版本编号复用解析结果。锁内只操作缓存，解密与格式解析放在锁外，容量满时淘汰最久未用的版本。 */
    private List<Section> sections(Entry entry) {
        var key = entry.source().versionId();
        synchronized (recent) {
            var previous = recent.get(key);
            if (previous != null) return previous;
        }
        List<Section> loaded = read(entry.title(), storage.read(entry.object()));
        synchronized (recent) {
            recent.put(key, loaded);
            if (recent.size() > 256) recent.remove(recent.keySet().iterator().next());
        }
        return loaded;
    }

    /** 根据两类导入模板从文件名提取场景，教学资料的场景在分隔符前，企业资料则在分隔符后。 */
    static String scenario(String filename) {
        int separator = filename.indexOf(" · ");
        if (separator >= 0 && !kind(filename).isEmpty()) return filename.substring(0, separator);
        int start = separator < 0 ? 0 : separator + 3;
        return filename.substring(start, filename.lastIndexOf('.'));
    }

    private static String kind(String title) {
        for (String known : List.of("操作指引", "研判案例", "交接底稿", "核对台账")) {
            if (title.contains(" · " + known + ".")) return known;
        }
        return "";
    }

    /** 问题明确指定材料类型时，排除同场景的其他格式，避免把台账数值答成操作步骤。 */
    private static boolean contradictsKind(String query, String kind) {
        for (String specific : List.of("操作指引", "研判案例", "交接底稿", "核对台账")) {
            if (query.contains(specific) && !specific.equals(kind)) return true;
        }
        return false;
    }

    static String normalize(String text) {
        return Normalizer.normalize(text == null ? "" : text, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
    }

    /** 把文本中相邻的两个字符作为一个检索词，去重后再比较，避免重复文字反复加分。 */
    private static Set<String> pairs(String text) {
        Set<String> terms = new HashSet<>();
        for (int i = 1; i < text.length(); i++) terms.add(text.substring(i-1, i+1));
        return terms;
    }

    /** 统计两组检索词共有多少项，供问题和候选资料计算匹配程度。 */
    private static int overlap(Set<String> left, Set<String> right) {
        int count = 0;
        for (String term : right) if (left.contains(term)) count++;
        return count;
    }

    /**
     * 导入和首次检索共用同一份解析逻辑。根据登记文件名选择 PDF、Office 或 UTF-8 文本模板，返回可引用章节。
     * 读取失败抛出 UncheckedIOException，其他解析异常包装为 IllegalStateException，问答入口会停止发布。
     */
    static List<Section> read(String name, byte[] bytes) {
        try {
            String kind = kind(name);
            if (kind.equals("研判案例")) {
                try (var doc = Loader.loadPDF(bytes)) {
                    var reader = new PDFTextStripper();
                    reader.setSortByPosition(true);
                    String text = reader.getText(doc);
                    return selectSections(text, List.of("情境", "观察记录", "先讨论", "核对线索", "处理与复盘"),
                            List.of("核对线索", "处理与复盘", "观察记录", "情境"));
                }
            }
            if (kind.equals("交接底稿")) {
                var xml = xmlParts(bytes, Set.of("word/document.xml")).get("word/document.xml");
                var lines = elements(xml.getDocumentElement(), "p").stream().map(p ->
                        elements(p, "t").stream().map(Element::getTextContent).collect(java.util.stream.Collectors.joining())).toList();
                var sections = new ArrayList<>(selectSections(String.join("\n", lines),
                        List.of("本次交付", "一并移交的凭据", "未结事项与下一步", "接收意见（由练习组填写）"),
                        List.of("一并移交的凭据", "未结事项与下一步", "接收意见（由练习组填写）")));
                lines.stream().filter(t -> t.startsWith("交出岗位")).findFirst()
                        .ifPresent(line -> sections.add(new Section("交接给谁 交出岗位 接收岗位 责任人", line)));
                return List.copyOf(sections);
            }
            if (kind.equals("核对台账")) return ledger(bytes);
            String text = new String(bytes, StandardCharsets.UTF_8);
            if (kind.equals("操作指引")) {
                return selectSections(text, List.of("使用场景", "开始前准备", "办理顺序", "核对口径", "出现差异时", "交接前检查"),
                        List.of("办理顺序", "开始前准备", "核对口径", "出现差异时", "交接前检查", "使用场景"));
            }
            var sections = new ArrayList<Section>();
            String question = null;
            for (String line : text.lines().map(String::strip).toList()) {
                if (line.startsWith("问：")) question = line.substring(2).strip();
                if (question != null && line.startsWith("答：")) {
                    sections.add(new Section(question, line.substring(2).strip()));
                    question = null;
                }
            }
            return List.copyOf(sections);
        } catch (IOException e) {
            throw new UncheckedIOException("团队知识原件解析失败", e);
        } catch (Exception e) {
            throw new IllegalStateException("团队知识原件结构异常", e);
        }
    }

    /** 按标题切分原文，再按模板指定的答题优先级输出非空章节。页尾练习说明不进入答案。 */
    private static List<Section> selectSections(String text, List<String> headings, List<String> order) {
        Map<String,StringBuilder> sections = new LinkedHashMap<>();
        String current = null;
        for (String line : text.lines().map(String::strip).filter(s -> !s.isEmpty()).toList()) {
            if (headings.contains(line)) {
                current = line;
                sections.put(current, new StringBuilder());
                continue;
            }
            if (line.contains("不作为校方办事依据") || line.contains("证据编号　_")) break;
            if (current != null) sections.get(current).append(line).append(' ');
        }
        var result = new ArrayList<Section>();
        for (String heading : order) {
            StringBuilder body = sections.get(heading);
            if (body == null || body.isEmpty()) continue;
            String passage = body.toString().strip();
            result.add(new Section(heading + " " + keywords(heading), passage));
        }
        return List.copyOf(result);
    }

    private static String keywords(String heading) {
        return switch (heading) {
            case "办理顺序" -> "操作步骤 怎么办理 流程 怎么做";
            case "开始前准备", "一并移交的凭据" -> "准备哪些资料 移交哪些凭据 交接材料 需要哪些证据";
            case "核对口径" -> "核对规则 如何计算 差额 计量单位";
            case "核对线索" -> "异常原因 为什么出现差异 需要复查 哪些组 缺少 多少";
            case "处理与复盘", "出现差异时", "未结事项与下一步" -> "后续怎么处理 如何补救 下一步措施";
            case "交接前检查", "接收意见（由练习组填写）" -> "结项标准 完成条件 接收意见 怎么验收";
            case "观察记录" -> "对照 各组 数量 数据 差额";
            default -> "背景 用途 场景";
        };
    }

    /** 只按约定的练习台账结构取数。首张表提供单位、各组数值和核对规则，次表补充处理建议等说明。 */
    private static List<Section> ledger(byte[] bytes) throws Exception {
        String strings = "xl/sharedStrings.xml", rows = "xl/worksheets/sheet1.xml", notes = "xl/worksheets/sheet2.xml";
        var parts = xmlParts(bytes, Set.of(strings, rows, notes));
        List<String> shared = elements(parts.get(strings).getDocumentElement(), "si").stream()
                .map(Element::getTextContent).toList();
        List<List<String>> data = rows(parts.get(rows), shared);
        var answer = new ArrayList<Section>();
        List<String> headers = data.get(3);
        List<String> values = new ArrayList<>();
        for (var row : data.subList(4, 8)) {
            values.add(row.getFirst() + "，" + headers.get(1) + " " + row.get(1) + "，" + headers.get(2)
                    + " " + row.get(2) + "，差额 " + row.get(3));
        }
        String unit = data.get(1).getFirst();
        int separator = unit.lastIndexOf("单位：");
        String unitLabel = separator < 0 ? "" : unit.substring(separator).strip() + "。";
        answer.add(new Section("台账 各组的差额是多少 数量多少 核对结果 合计 总数", unitLabel + String.join("；",values) + "。"));
        answer.add(new Section("台账 差额如何计算 核对公式 计算口径", data.get(2).getFirst()));
        for (var note : rows(parts.get(notes), shared)) {
            if (note.size() >= 2 && !note.getFirst().equals("资料说明"))
                answer.add(new Section(note.getFirst() + " " + keywords(switch(note.getFirst()) {
                    case "练习异常" -> "核对线索";
                    case "处理建议" -> "处理与复盘";
                    case "完成条件" -> "交接前检查";
                    case "核对凭据" -> "开始前准备";
                    default -> "情境";
                }), note.get(1)));
        }
        return List.copyOf(answer);
    }

    /** 读取表格中已有的单元格值，共享字符串需先通过索引还原。解析过程不执行公式。 */
    private static List<List<String>> rows(Document document, List<String> shared) {
        var result = new ArrayList<List<String>>();
        for (Element row : elements(document.getDocumentElement(), "row")) {
            var cells = new ArrayList<String>();
            for (Element cell : elements(row,"c")) {
                var values = elements(cell,"v");
                if (values.isEmpty()) continue;
                String value = values.getFirst().getTextContent();
                cells.add("s".equals(cell.getAttribute("t")) ? shared.get(Integer.parseInt(value)) : value);
            }
            if (!cells.isEmpty()) result.add(List.copyOf(cells));
        }
        return List.copyOf(result);
    }

    private static List<Element> elements(Element root, String local) {
        var nodes = root.getElementsByTagNameNS("*", local);
        var result = new ArrayList<Element>(nodes.getLength());
        for (int i = 0; i < nodes.getLength(); i++) result.add((Element)nodes.item(i));
        return result;
    }

    /** 只处理本模板的指定 XML 部件，设置解压字节上限并禁用外部实体和文档类型。 */
    private static Map<String, Document> xmlParts(byte[] bytes, Set<String> wanted) throws Exception {
        var factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD,"");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA,"");
        var result = new LinkedHashMap<String,Document>();
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                if (!wanted.contains(entry.getName())) continue;
                byte[] raw = zip.readNBytes(262145);
                if (raw.length > 262144) throw new IOException("超出 XML 部件大小限制");
                result.put(entry.getName(), factory.newDocumentBuilder().parse(new ByteArrayInputStream(raw)));
                if (result.size() == wanted.size()) break;
            }
        }
        if (!result.keySet().containsAll(wanted)) throw new IOException("缺少所需的 Office 部件");
        return result;
    }
}
