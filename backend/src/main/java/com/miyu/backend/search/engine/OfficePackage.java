package com.miyu.backend.search.engine;

import static com.miyu.backend.search.engine.DocumentParser.require;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel;

/**
 * Office 上传只核对包格式，检索还需验证实际解压与内部关系。所有读取都在内存中进行，
 * 只接受常规的文本型包。即便未使用某个链接，也不接受指向外部、丢失或重复的部件。
 */
final class OfficePackage {
    private static final int MAX_ENTRIES = 512;
    private static final int MAX_MEMBER = 2 * 1024 * 1024;
    private static final int MAX_TOTAL = 8 * 1024 * 1024;
    private static final String PACKAGE = "http://schemas.openxmlformats.org/package/2006/";
    private static final String RELATIONS = PACKAGE + "relationships";
    private final Map<String, byte[]> content = new HashMap<>();
    private final Map<String, Map<String, String>> relations = new HashMap<>();
    private final XMLInputFactory xml = XMLInputFactory.newDefaultFactory();
    private int remainingEvents = 300_000;

    OfficePackage(byte[] bytes, String main) throws IOException, XMLStreamException {
        xml.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        xml.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        xml.setXMLResolver((publicId, systemId, base, namespace) -> {
            throw new XMLStreamException("不允许引用外部内容");
        });
        readArchive(bytes);
        read("[Content_Types].xml", "Types", PACKAGE + "content-types", reader -> {
            if (reader.isStartElement()) {
                String value = reader.getAttributeValue(null, "ContentType");
                if (value != null) require(!value.toLowerCase(Locale.ROOT).contains("macroenabled"));
            }
        });
        for (String path : content.keySet()) {
            if (path.toLowerCase(Locale.ROOT).endsWith(".rels")) relationships(path);
        }
        require(relations.containsKey("") && relations.get("").containsValue(main));
    }

    private void readArchive(byte[] bytes) throws IOException {
        int available = MAX_TOTAL;
        Set<String> seen = new HashSet<>();
        try (var zip = ZipFile.builder().setSeekableByteChannel(new SeekableInMemoryByteChannel(bytes)).get()) {
            var entries = zip.getEntries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                String name = entry.getName();
                String key = name.toLowerCase(Locale.ROOT);
                require(seen.add(key) && seen.size() <= MAX_ENTRIES && !unsafeName(name));
                if (entry.isDirectory()) continue;
                // 缩略图不属于文档正文。其余二进制、内嵌包、绘图、宏、批注或演讲者备注不做部分解析。
                require((key.endsWith(".xml") || key.endsWith(".rels") || key.startsWith("docprops/thumbnail."))
                        && !key.contains("vbaproject") && !key.contains("externallinks/")
                        && !key.contains("/drawings/") && !key.contains("/comments") && !key.contains("/notesslides/"));
                require(entry.getSize() >= 0 && entry.getSize() <= Math.min(available, MAX_MEMBER)
                        && (entry.getMethod() == ZipEntry.STORED || entry.getMethod() == ZipEntry.DEFLATED)
                        && !entry.getGeneralPurposeBit().usesEncryption() && zip.canReadEntryData(entry));
                try (var stream = zip.getInputStream(entry)) {
                    byte[] raw = stream.readNBytes((int) entry.getSize() + 1);
                    var crc = new CRC32();
                    crc.update(raw);
                    require(raw.length == entry.getSize() && crc.getValue() == entry.getCrc());
                    available -= raw.length;
                    content.put(name, raw);
                }
            }
        }
    }

    /** 内部相对路径允许上一级引用，先按包内位置解析，再确认仍然落在包内的真实部件。 */
    private void relationships(String path) throws XMLStreamException {
        int marker = path.lastIndexOf("/_rels/");
        require(path.equals("_rels/.rels") || marker >= 0);
        String owner = marker < 0 ? "" : path.substring(0, marker + 1) + path.substring(marker + 7, path.length() - 5);
        require(owner.isEmpty() || content.containsKey(owner));
        var links = new HashMap<String, String>();
        require(relations.putIfAbsent(owner, links) == null);
        read(path, "Relationships", RELATIONS, reader -> {
            if (!reader.isStartElement() || !"Relationship".equals(reader.getLocalName())) return;
            String mode = reader.getAttributeValue(null, "TargetMode");
            String id = reader.getAttributeValue(null, "Id");
            String target = reader.getAttributeValue(null, "Target");
            String type = reader.getAttributeValue(null, "Type");
            require(mode == null || "Internal".equalsIgnoreCase(mode));
            require(id != null && !id.isBlank() && target != null && !target.isBlank() && type != null);
            URI relative = URI.create(target);
            require(!relative.isAbsolute() && relative.getRawAuthority() == null && relative.getRawQuery() == null
                    && relative.getRawFragment() == null && !target.startsWith("//"));
            String absolute = URI.create("/" + owner).resolve(relative).normalize().getPath();
            require(absolute != null && absolute.startsWith("/"));
            String part = absolute.substring(1);
            require(!unsafeName(part) && content.containsKey(part));
            if (!owner.isEmpty() || type.endsWith("/officeDocument")) {
                require(links.putIfAbsent(id, part) == null);
            }
        });
    }

    private static boolean unsafeName(String name) {
        return name.isEmpty() || name.startsWith("/") || name.contains("\\") || name.contains(":")
                || name.startsWith("../") || name.contains("/../") || name.contains("//");
    }

    /** 工作表和幻灯片按文档内实际显示顺序读取，不能用压缩包顺序猜测“第几张”。 */
    String linked(String owner, XMLStreamReader reader) {
        for (int i = 0; i < reader.getAttributeCount(); i++) {
            String ns = reader.getAttributeNamespace(i);
            if ("id".equals(reader.getAttributeLocalName(i)) && ns != null && ns.endsWith("/relationships")) {
                String result = relations.getOrDefault(owner, Map.of()).get(reader.getAttributeValue(i));
                require(result != null);
                return result;
            }
        }
        throw new IllegalArgumentException("未找到内部文件关系");
    }

    Set<String> names() { return content.keySet(); }

    /**
     * 整个包共享 XML 事件预算，不建立无界的对象树。回调只能查看当前元素或字符，
     * 不能越过深度和事件上限另行获取一整段 XML。
     */
    void read(String path, String root, String family, Consumer<XMLStreamReader> visit) throws XMLStreamException {
        byte[] bytes = content.get(path);
        require(bytes != null && bytes.length > 0);
        var reader = xml.createXMLStreamReader(new ByteArrayInputStream(bytes));
        try {
            int depth = 0;
            while (reader.hasNext()) {
                int event = reader.next();
                require(--remainingEvents >= 0 && event != XMLStreamConstants.DTD
                        && event != XMLStreamConstants.ENTITY_REFERENCE && event != XMLStreamConstants.PROCESSING_INSTRUCTION);
                if (reader.isStartElement()) {
                    require(++depth <= 64 && reader.getAttributeCount() <= 128);
                    for (int i = 0; i < reader.getAttributeCount(); i++) {
                        String attribute = reader.getAttributeLocalName(i);
                        // 标准的内部链接仅由 r:id 指向经核对的关系表，拒绝直接带地址的变体。
                        require(!"href".equalsIgnoreCase(attribute) && !"src".equalsIgnoreCase(attribute));
                    }
                    if (depth == 1) {
                        require(root.equals(reader.getLocalName()) && matches(reader, family));
                    }
                }
                if (reader.isStartElement() || reader.isEndElement() || reader.isCharacters()) visit.accept(reader);
                if (reader.isEndElement()) depth--;
            }
            require(depth == 0);
        } finally {
            reader.close();
        }
    }

    static boolean matches(XMLStreamReader reader, String family) {
        String namespace = reader.getNamespaceURI();
        if (family.startsWith(PACKAGE)) return family.equals(namespace);
        return ("http://schemas.openxmlformats.org/" + family + "/2006/main").equals(namespace)
                || ("http://purl.oclc.org/ooxml/" + family + "/main").equals(namespace);
    }
}
