package com.miyu.backend.storage;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import javax.xml.namespace.QName;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel;

/**
 * 在内存中识别常规 ZIP 和 Office Open XML 主文档类型。普通条目的正文不会被读取，
 * Office 目录和主部件根元素仅用于格式核对，私有存储收到的始终是完整原件。
 */
enum ArchiveUploadFormat {
    ZIP("application/zip", null, null, null),
    DOCX("application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml", "wordprocessingml", "document"),
    XLSX("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml", "spreadsheetml", "workbook"),
    PPTX("application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml", "presentationml", "presentation");

    private static final int MAX_ENTRIES = 4_096;
    private static final int MAX_DIRECTORY_BYTES = 4 * 1024 * 1024;
    private static final int MAX_MANIFEST_BYTES = 256 * 1024;
    private static final int MAX_ROOT_PREFIX = 16 * 1024;
    private static final int END_RECORD = 0x06054b50;
    private static final int CENTRAL_ENTRY = 0x02014b50;
    private static final int LOCAL_ENTRY = 0x04034b50;
    private static final int END_RECORD_BYTES = 22;
    private static final int CENTRAL_HEADER_BYTES = 46;
    private static final String TYPES = "[Content_Types].xml";
    private static final String ROOT_RELS = "_rels/.rels";
    private static final String PACKAGE_NS = "http://schemas.openxmlformats.org/package/2006/";
    private static final String TRANSITIONAL_REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument";
    private static final String STRICT_REL = "http://purl.oclc.org/ooxml/officeDocument/relationships/officeDocument";

    private final String mediaType;
    private final String mainType;
    private final String vocabulary;
    private final String root;

    ArchiveUploadFormat(String mediaType, String mainType, String vocabulary, String root) {
        this.mediaType = mediaType;
        this.mainType = mainType;
        this.vocabulary = vocabulary;
        this.root = root;
    }

    static String requireMatch(String extension, byte[] body) throws IOException {
        try {
            ArchiveUploadFormat detected = identify(body);
            if (!detected.name().equals(extension.toUpperCase(Locale.ROOT))) throw invalid();
            return detected.mediaType;
        } catch (XMLStreamException exception) {
            throw new IOException("Office 包元数据无法解析", exception);
        }
    }

    private static ArchiveUploadFormat identify(byte[] body) throws IOException, XMLStreamException {
        Directory directory = inspectDirectory(body);
        try (ZipFile zip = ZipFile.builder().setSeekableByteChannel(new SeekableInMemoryByteChannel(body)).get()) {
            Map<String, ZipArchiveEntry> entries = new HashMap<>();
            var enumeration = zip.getEntries();
            while (enumeration.hasMoreElements()) {
                ZipArchiveEntry entry = enumeration.nextElement();
                long start = entry.getDataOffset();
                if (entry.getGeneralPurposeBit().usesEncryption() || start < 0 || start > directory.offset()
                        || entry.getCompressedSize() < 0 || entry.getCompressedSize() > directory.offset() - start
                        || entries.putIfAbsent(entry.getName(), entry) != null) throw invalid();
            }
            if (entries.size() != directory.entries()) throw invalid();
            if (!entries.containsKey(TYPES) || !entries.containsKey(ROOT_RELS)) return ZIP;

            // Office 的类型声明、包级关系与主部件必须指向同一种文档。主部件只读取根标签。
            String target = officeTarget(metadata(zip, entries.get(ROOT_RELS)));
            ContentTypes types = contentTypes(metadata(zip, entries.get(TYPES)));
            if (target == null) {
                if (types.hasOfficeType()) throw invalid();
                return ZIP;
            }
            if (entries.keySet().stream().anyMatch(ArchiveUploadFormat::macroPart)) throw invalid();
            ArchiveUploadFormat format = fromMainType(types.typeOf(target));
            ZipArchiveEntry main = entries.get(target);
            if (format == null || main == null || main.isDirectory() || main.getSize() <= 0 || !readableMetadata(zip, main)) {
                throw invalid();
            }
            try (var input = zip.getInputStream(main)) {
                QName tag = rootElement(input.readNBytes(MAX_ROOT_PREFIX));
                if (!format.matchesRoot(tag)) throw invalid();
            }
            return format;
        }
    }

    /** 在库解析前限制目录记录和大小，目录读取不会随压缩后正文展开。 */
    private static Directory inspectDirectory(byte[] body) throws IOException {
        ByteBuffer data = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
        int end = body.length - END_RECORD_BYTES;
        int firstPossible = Math.max(0, end - 65_535);
        while (end >= firstPossible && (data.getInt(end) != END_RECORD
                || unsignedShort(data, end + 20) != body.length - end - END_RECORD_BYTES)) {
            end--;
        }
        if (end < firstPossible) throw invalid();
        int count = unsignedShort(data, end + 10);
        int offset = data.getInt(end + 16);
        int size = data.getInt(end + 12);
        if (count > MAX_ENTRIES || unsignedShort(data, end + 8) != count || unsignedShort(data, end + 4) != 0
                || unsignedShort(data, end + 6) != 0 || size < 0 || size > MAX_DIRECTORY_BYTES || offset < 0
                || offset != end - size || (count == 0 ? offset != 0 : offset < 30 || data.getInt(0) != LOCAL_ENTRY)) {
            throw invalid();
        }
        int position = offset;
        for (int index = 0; index < count; index++) {
            if (position > end - CENTRAL_HEADER_BYTES || data.getInt(position) != CENTRAL_ENTRY) throw invalid();
            int length = CENTRAL_HEADER_BYTES + unsignedShort(data, position + 28)
                    + unsignedShort(data, position + 30) + unsignedShort(data, position + 32);
            if (length > end - position) throw invalid();
            position += length;
        }
        if (position != end) throw invalid();
        return new Directory(offset, count);
    }

    private static int unsignedShort(ByteBuffer data, int index) {
        return Short.toUnsignedInt(data.getShort(index));
    }

    private static byte[] metadata(ZipFile zip, ZipArchiveEntry entry) throws IOException {
        if (entry.isDirectory() || entry.getSize() < 1 || entry.getSize() > MAX_MANIFEST_BYTES || !readableMetadata(zip, entry)) {
            throw invalid();
        }
        // 声明大小与实际读取都设上限，再用 CRC 核对正在识别的这份元数据。
        try (var input = zip.getInputStream(entry)) {
            byte[] result = input.readNBytes(MAX_MANIFEST_BYTES + 1);
            var crc = new CRC32();
            crc.update(result);
            if (result.length != entry.getSize() || crc.getValue() != entry.getCrc()) throw invalid();
            return result;
        }
    }

    private static boolean readableMetadata(ZipFile zip, ZipArchiveEntry entry) {
        // Office 的结构检查只使用无压缩和 DEFLATE 读取器，避免调用其他归档解码器。
        return (entry.getMethod() == ZipEntry.STORED || entry.getMethod() == ZipEntry.DEFLATED) && zip.canReadEntryData(entry);
    }

    private static ContentTypes contentTypes(byte[] xml) throws IOException, XMLStreamException {
        var overrides = new HashMap<String, String>();
        var defaults = new HashMap<String, String>();
        manifest(xml, new QName(PACKAGE_NS + "content-types", "Types"), reader -> {
            String type = reader.getAttributeValue(null, "ContentType");
            if (type == null || type.isBlank() || macroPart(type)) throw invalid();
            if ("Override".equals(reader.getLocalName())) {
                String name = reader.getAttributeValue(null, "PartName");
                if (name == null || !name.startsWith("/") || overrides.putIfAbsent(partName(name), type) != null) throw invalid();
            } else if ("Default".equals(reader.getLocalName())) {
                String extension = reader.getAttributeValue(null, "Extension");
                if (extension == null || extension.isBlank() || defaults.putIfAbsent(extension.toLowerCase(Locale.ROOT), type) != null) {
                    throw invalid();
                }
            } else throw invalid();
        });
        return new ContentTypes(overrides, defaults);
    }

    private static String officeTarget(byte[] xml) throws IOException, XMLStreamException {
        var target = new String[1];
        manifest(xml, new QName(PACKAGE_NS + "relationships", "Relationships"), reader -> {
            if (!"Relationship".equals(reader.getLocalName())) throw invalid();
            String type = reader.getAttributeValue(null, "Type");
            if (TRANSITIONAL_REL.equals(type) || STRICT_REL.equals(type)) {
                String mode = reader.getAttributeValue(null, "TargetMode");
                if (target[0] != null || (mode != null && !"Internal".equals(mode))) throw invalid();
                target[0] = partName(reader.getAttributeValue(null, "Target"));
            }
        });
        return target[0];
    }

    private static String partName(String reference) throws IOException {
        if (reference == null || reference.isBlank()) throw invalid();
        URI uri = URI.create(reference).normalize();
        String path = uri.getPath();
        if (uri.isAbsolute() || uri.getRawAuthority() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || path == null || path.isBlank() || path.contains("\\")) throw invalid();
        String part = path.startsWith("/") ? path.substring(1) : path;
        for (String segment : part.split("/", -1)) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) throw invalid();
        }
        return part;
    }

    private static boolean macroPart(String name) {
        String value = name.toLowerCase(Locale.ROOT);
        return value.contains("macroenabled") || value.contains("vbaproject") || value.contains("vbadata") || value.contains("macrosheet");
    }

    private static ArchiveUploadFormat fromMainType(String type) {
        for (ArchiveUploadFormat format : values()) {
            if (format.mainType != null && format.mainType.equals(type)) return format;
        }
        return null;
    }

    private boolean matchesRoot(QName name) {
        return root.equals(name.getLocalPart()) && (name.getNamespaceURI().equals("http://schemas.openxmlformats.org/" + vocabulary + "/2006/main")
                || name.getNamespaceURI().equals("http://purl.oclc.org/ooxml/" + vocabulary + "/main"));
    }

    /** XML 只允许内置解析器处理纯包结构，禁用 DTD 和外部实体。 */
    private static XMLStreamReader xmlReader(byte[] xml) throws XMLStreamException {
        XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        return factory.createXMLStreamReader(new ByteArrayInputStream(xml));
    }

    private static QName rootElement(byte[] xml) throws IOException, XMLStreamException {
        var reader = xmlReader(xml);
        try {
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.DTD) throw invalid();
                if (event == XMLStreamConstants.START_ELEMENT) return reader.getName();
            }
            throw invalid();
        } finally {
            reader.close();
        }
    }

    private static void manifest(byte[] xml, QName rootName, ElementReader child) throws IOException, XMLStreamException {
        var reader = xmlReader(xml);
        try {
            int depth = 0;
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.DTD) throw invalid();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    depth++;
                    if (depth == 1 && rootName.equals(reader.getName())) continue;
                    if (depth != 2 || !rootName.getNamespaceURI().equals(reader.getNamespaceURI())) throw invalid();
                    child.read(reader);
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    depth--;
                }
            }
        } finally {
            reader.close();
        }
    }

    private static IOException invalid() { return new IOException("ZIP 或 Office 包结构不符合上传格式"); }

    private record Directory(int offset, int entries) {}

    private record ContentTypes(Map<String, String> overrides, Map<String, String> defaults) {
        String typeOf(String part) {
            int dot = part.lastIndexOf('.');
            return overrides.getOrDefault(part, dot < 0 ? null : defaults.get(part.substring(dot + 1).toLowerCase(Locale.ROOT)));
        }

        boolean hasOfficeType() {
            return overrides.values().stream().anyMatch(type -> fromMainType(type) != null)
                    || defaults.values().stream().anyMatch(type -> fromMainType(type) != null);
        }
    }

    @FunctionalInterface
    private interface ElementReader {
        void read(XMLStreamReader reader) throws IOException;
    }
}
