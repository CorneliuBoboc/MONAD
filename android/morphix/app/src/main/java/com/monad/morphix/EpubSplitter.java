package com.monad.morphix;

import android.net.Uri;
import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

import java.io.ByteArrayInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

final class EpubSplitter {
    private static final int MAX_EXPANDED_BYTES = 256 * 1024 * 1024;
    private static final String DC_NAMESPACE = "http://purl.org/dc/elements/1.1/";
    private static final String OPF_NAMESPACE = "http://www.idpf.org/2007/opf";
    private static final String XHTML_MEDIA_TYPE = "application/xhtml+xml";
    private static final String NAV_PROPERTY = "nav";
    private static final String NCX_MEDIA_TYPE = "application/x-dtbncx+xml";

    private EpubSplitter() {}

    static List<String> chapterTexts(byte[] source) throws IOException {
        Map<String, byte[]> files = readArchive(source);
        byte[] container = files.get("META-INF/container.xml");
        if (container == null) throw new IOException("Invalid EPUB: META-INF/container.xml was not found.");
        String packagePath = readPackagePath(container);
        byte[] packageXml = files.get(packagePath);
        if (packageXml == null) throw new IOException("Invalid EPUB: the package document was not found.");
        Book book = readBook(packageXml, packagePath);
        List<Document> chapters = orderedChapters(book);
        if (chapters.isEmpty()) throw new IOException("No chapters were found in the EPUB reading order.");
        List<String> texts = new ArrayList<>();
        for (Document chapter : chapters) {
            byte[] content = files.get(chapter.item.path);
            if (content == null) throw new IOException("EPUB chapter was not found: " + chapter.item.href);
            texts.add(DocumentConverter.htmlToText(new String(content, StandardCharsets.UTF_8)));
        }
        return texts;
    }

    static void split(byte[] source, String rangeSpec, String stem, ZipOutputStream output) throws IOException {
        Map<String, byte[]> files = readArchive(source);
        byte[] mimeType = files.get("mimetype");
        if (mimeType == null || !new String(mimeType, StandardCharsets.US_ASCII).trim().equals("application/epub+zip")) {
            throw new IOException("Invalid EPUB: the mimetype entry is missing or invalid.");
        }
        byte[] container = files.get("META-INF/container.xml");
        if (container == null) throw new IOException("Invalid EPUB: META-INF/container.xml was not found.");
        String packagePath = readPackagePath(container);
        byte[] packageXml = files.get(packagePath);
        if (packageXml == null) throw new IOException("Invalid EPUB: the package document was not found.");

        Book book = readBook(packageXml, packagePath);
        List<Document> chapters = orderedChapters(book);
        if (chapters.isEmpty()) throw new IOException("No chapters were found in the EPUB reading order.");
        List<DocumentConverter.Range> ranges = DocumentConverter.parseRanges(rangeSpec, chapters.size());

        for (int i = 0; i < ranges.size(); i++) {
            DocumentConverter.Range range = ranges.get(i);
            List<Document> selected = new ArrayList<>();
            for (int chapter = range.first; chapter <= range.last; chapter++) {
                selected.add(chapters.get(chapter));
            }
            output.putNextEntry(new ZipEntry(DocumentConverter.partName(stem, i + 1, "epub")));
            writePart(files, book, packagePath, selected, i + 1, output);
            output.closeEntry();
        }
    }

    static Map<String, byte[]> readArchive(byte[] source) throws IOException {
        Map<String, byte[]> files = new LinkedHashMap<>();
        long expanded = 0;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(source))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName();
                validateEntryName(name);
                if (!entry.isDirectory()) {
                    if (files.containsKey(name)) throw new IOException("Invalid EPUB: duplicate archive entry.");
                    byte[] content = readLimited(zip, (int) (MAX_EXPANDED_BYTES - expanded));
                    expanded += content.length;
                    files.put(name, content);
                }
                zip.closeEntry();
            }
        }
        return files;
    }

    private static byte[] readLimited(ZipInputStream input, int limit) throws IOException {
        byte[] buffer = new byte[16 * 1024];
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        int total = 0;
        int count;
        while ((count = input.read(buffer)) != -1) {
            total += count;
            if (total > limit) throw new IOException("Expanded EPUB exceeds the 256 MB limit.");
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }

    private static void validateEntryName(String name) throws IOException {
        if (name.isEmpty() || name.startsWith("/") || name.indexOf('\\') >= 0) {
            throw new IOException("Invalid EPUB archive path.");
        }
        for (String segment : name.split("/")) {
            if (segment.equals(".") || segment.equals("..")) throw new IOException("Invalid EPUB archive path.");
        }
    }

    private static String readPackagePath(byte[] container) throws IOException {
        try {
            XmlPullParser parser = newParser(container);
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.getEventType() == XmlPullParser.START_TAG && parser.getName().equals("rootfile")) {
                    String path = parser.getAttributeValue(null, "full-path");
                    if (path == null || path.isEmpty()) throw new IOException("Invalid EPUB rootfile path.");
                    validateEntryName(path);
                    return path;
                }
            }
        } catch (XmlPullParserException error) {
            throw new IOException("Invalid EPUB container.xml: " + error.getMessage(), error);
        }
        throw new IOException("Invalid EPUB: no package document is declared.");
    }

    private static Book readBook(byte[] packageXml, String packagePath) throws IOException {
        Book book = new Book();
        boolean inManifest = false;
        boolean inSpine = false;
        boolean inMetadata = false;
        String metadataName = null;
        String metadataElement = null;
        StringBuilder metadataText = new StringBuilder();
        try {
            XmlPullParser parser = newParser(packageXml);
            int event;
            while ((event = parser.next()) != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    String name = parser.getName();
                    if (name.equals("manifest")) inManifest = true;
                    else if (name.equals("spine")) inSpine = true;
                    else if (name.equals("metadata")) inMetadata = true;
                    else if (inManifest && name.equals("item")) {
                        Item item = new Item(
                                attribute(parser, "id"),
                                attribute(parser, "href"),
                                attribute(parser, "media-type"),
                                attribute(parser, "properties"),
                                packagePath);
                        if (item.id.isEmpty() || item.href.isEmpty() || item.mediaType.isEmpty()) {
                            throw new IOException("Invalid EPUB manifest item.");
                        }
                        book.items.add(item);
                    } else if (inSpine && name.equals("itemref")) {
                        String idref = attribute(parser, "idref");
                        if (idref.isEmpty()) throw new IOException("Invalid EPUB spine item.");
                        book.spineIds.add(idref);
                    } else if (inMetadata && name.equals("meta")) {
                        String property = attribute(parser, "property");
                        String legacyName = attribute(parser, "name");
                        if (!attribute(parser, "refines").isEmpty()) continue;
                        if (!property.isEmpty() && !property.equals("dcterms:modified")) {
                            String content = attribute(parser, "content");
                            if (!content.isEmpty()) {
                                book.metadata.add(new Metadata("meta-property:" + property, content));
                            } else {
                                metadataName = "meta-property:" + property;
                                metadataElement = name;
                                metadataText.setLength(0);
                            }
                        } else if (property.isEmpty() && !legacyName.isEmpty()) {
                            String content = attribute(parser, "content");
                            if (!content.isEmpty()) {
                                book.metadata.add(new Metadata("meta-name:" + legacyName, content));
                            }
                        }
                    } else if (inMetadata && parser.getNamespace().equals(DC_NAMESPACE)) {
                        metadataName = name;
                        metadataElement = name;
                        metadataText.setLength(0);
                    }
                } else if (event == XmlPullParser.TEXT && metadataName != null) {
                    metadataText.append(parser.getText());
                } else if (event == XmlPullParser.END_TAG) {
                    String name = parser.getName();
                    if (metadataName != null && name.equals(metadataElement)) {
                        String value = metadataText.toString().trim();
                        if (!value.isEmpty()) {
                            book.metadata.add(new Metadata(metadataName, value));
                            if (metadataName.equals("title") && book.title.isEmpty()) book.title = value;
                            else if (metadataName.equals("language") && book.language.isEmpty()) book.language = value;
                            else if (metadataName.equals("identifier") && book.identifier.isEmpty()) book.identifier = value;
                        }
                        metadataName = null;
                        metadataElement = null;
                    }
                    if (name.equals("manifest")) inManifest = false;
                    else if (name.equals("spine")) inSpine = false;
                    else if (name.equals("metadata")) inMetadata = false;
                }
            }
        } catch (XmlPullParserException error) {
            throw new IOException("Invalid EPUB package document: " + error.getMessage(), error);
        }
        if (book.title.isEmpty()) book.title = "Untitled";
        if (book.language.isEmpty()) book.language = "en";
        if (book.identifier.isEmpty()) book.identifier = "urn:uuid:" + java.util.UUID.randomUUID();
        return book;
    }

    private static List<Document> orderedChapters(Book book) throws IOException {
        Map<String, Item> byId = new LinkedHashMap<>();
        for (Item item : book.items) {
            if (byId.put(item.id, item) != null) throw new IOException("Invalid EPUB: duplicate manifest ID.");
        }
        List<Document> chapters = new ArrayList<>();
        int chapterIndex = 0;
        for (String id : book.spineIds) {
            Item item = byId.get(id);
            if (item == null) throw new IOException("Invalid EPUB: a spine entry is missing from the manifest.");
            if (hasProperty(item.properties, NAV_PROPERTY)) continue;
            if (!item.mediaType.equals(XHTML_MEDIA_TYPE) && !item.mediaType.equals("text/html")) {
                throw new IOException("EPUB spine entries must be XHTML documents.");
            }
            if (item.path == null) throw new IOException("EPUB chapters must be stored inside the book.");
            chapters.add(new Document(item, chapterIndex++));
        }
        return chapters;
    }

    private static void writePart(
            Map<String, byte[]> files,
            Book book,
            String packagePath,
            List<Document> chapters,
            int partNumber,
            ZipOutputStream archive) throws IOException {
        Set<String> selectedPaths = new LinkedHashSet<>();
        Set<String> selectedIds = new LinkedHashSet<>();
        for (Document chapter : chapters) {
            selectedPaths.add(chapter.item.path);
            selectedIds.add(chapter.item.id);
        }

        List<Item> resources = new ArrayList<>();
        for (Item item : book.items) {
            if (hasProperty(item.properties, NAV_PROPERTY) || item.mediaType.equals(NCX_MEDIA_TYPE)) continue;
            boolean document = item.mediaType.equals(XHTML_MEDIA_TYPE) || item.mediaType.equals("text/html");
            if (document && !selectedIds.contains(item.id)) continue;
            if (item.path != null && !files.containsKey(item.path)) {
                throw new IOException("EPUB resource was not found: " + item.href);
            }
            resources.add(item);
        }

        String packageDirectory = parentPath(packagePath);
        String navHref = "morphix-nav-" + partNumber + ".xhtml";
        String navPath = joinPath(packageDirectory, navHref);
        while (files.containsKey(navPath)) {
            navHref = "morphix-nav-" + partNumber + "-" + java.util.UUID.randomUUID() + ".xhtml";
            navPath = joinPath(packageDirectory, navHref);
        }
        String navId = "morphix-nav";
        Set<String> ids = new LinkedHashSet<>();
        for (Item item : resources) ids.add(item.id);
        while (ids.contains(navId)) navId = "morphix-nav-" + java.util.UUID.randomUUID();

        ZipOutputStream epub = new ZipOutputStream(new FilterOutputStream(archive) {
            @Override
            public void close() throws IOException {
                flush();
            }
        }, StandardCharsets.UTF_8);
        putMimetype(epub);
        put(epub, "META-INF/container.xml", containerXml(packagePath));

        for (Map.Entry<String, byte[]> entry : files.entrySet()) {
            String path = entry.getKey();
            if (path.startsWith("META-INF/") && !path.equals("META-INF/container.xml")
                    && !path.equals(packagePath)
                    && !path.equals("META-INF/signatures.xml")) {
                put(epub, path, entry.getValue());
            }
        }

        for (Item item : resources) {
            if (item.path != null) put(epub, item.path, files.get(item.path));
        }
        put(epub, navPath, navDocument(chapters, files));
        put(epub, packagePath, packageDocument(book, resources, selectedIds, navId, navHref));
        epub.close();
    }

    private static String packageDocument(
            Book book, List<Item> resources, Set<String> selectedIds, String navId, String navHref) {
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .append("<package xmlns=\"").append(OPF_NAMESPACE)
                .append("\" version=\"3.0\" unique-identifier=\"morphix-book-id\">")
                .append("<metadata xmlns:dc=\"").append(DC_NAMESPACE)
                .append("\" xmlns:dcterms=\"http://purl.org/dc/terms/\">")
                .append("<dc:identifier id=\"morphix-book-id\">").append(escapeXml(book.identifier))
                .append("</dc:identifier>");
        boolean hasTitle = false;
        boolean hasLanguage = false;
        for (Metadata metadata : book.metadata) {
            if (metadata.name.equals("identifier")) continue;
            if (metadata.name.equals("title")) hasTitle = true;
            if (metadata.name.equals("language")) hasLanguage = true;
            if (metadata.name.startsWith("meta-property:")) {
                String property = metadata.name.substring("meta-property:".length());
                xml.append("<meta property=\"").append(escapeXml(property)).append("\">")
                        .append(escapeXml(metadata.value)).append("</meta>");
            } else if (metadata.name.startsWith("meta-name:")) {
                String name = metadata.name.substring("meta-name:".length());
                xml.append("<meta name=\"").append(escapeXml(name)).append("\" content=\"")
                        .append(escapeXml(metadata.value)).append("\"/>");
            } else {
                xml.append("<dc:").append(metadata.name).append(">")
                        .append(escapeXml(metadata.value)).append("</dc:").append(metadata.name).append(">");
            }
        }
        if (!hasTitle) xml.append("<dc:title>").append(escapeXml(book.title)).append("</dc:title>");
        if (!hasLanguage) xml.append("<dc:language>").append(escapeXml(book.language)).append("</dc:language>");
        xml.append("<meta property=\"dcterms:modified\">")
                .append(java.time.format.DateTimeFormatter.ISO_INSTANT.format(java.time.Instant.now()))
                .append("</meta></metadata><manifest>");
        for (Item item : resources) {
            if (hasProperty(item.properties, NAV_PROPERTY) || item.mediaType.equals(NCX_MEDIA_TYPE)) continue;
            boolean document = item.mediaType.equals(XHTML_MEDIA_TYPE) || item.mediaType.equals("text/html");
            if (document && !selectedIds.contains(item.id)) continue;
            xml.append("<item id=\"").append(escapeXml(item.id)).append("\" href=\"")
                    .append(escapeXml(item.href)).append("\" media-type=\"")
                    .append(escapeXml(item.mediaType)).append("\"");
            if (!item.properties.isEmpty()) {
                xml.append(" properties=\"").append(escapeXml(item.properties)).append("\"");
            }
            xml.append("/>");
        }
        xml.append("<item id=\"").append(escapeXml(navId)).append("\" href=\"")
                .append(escapeXml(navHref)).append("\" media-type=\"application/xhtml+xml\" properties=\"nav\"/>")
                .append("</manifest><spine>");
        for (Document chapter : chaptersInSpine(book, selectedIds)) {
            xml.append("<itemref idref=\"").append(escapeXml(chapter.item.id)).append("\"/>");
        }
        return xml.append("</spine></package>").toString();
    }

    private static List<Document> chaptersInSpine(Book book, Set<String> selectedIds) {
        List<Document> selected = new ArrayList<>();
        Map<String, Item> items = new LinkedHashMap<>();
        for (Item item : book.items) items.put(item.id, item);
        int index = 0;
        for (String id : book.spineIds) {
            Item item = items.get(id);
            if (item != null && selectedIds.contains(id)) selected.add(new Document(item, index));
            if (item != null && (item.mediaType.equals(XHTML_MEDIA_TYPE) || item.mediaType.equals("text/html"))) index++;
        }
        return selected;
    }

    private static String navDocument(List<Document> chapters, Map<String, byte[]> files) {
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .append("<html xmlns=\"http://www.w3.org/1999/xhtml\" ")
                .append("xmlns:epub=\"http://www.idpf.org/2007/ops\"><head><title>Contents</title></head>")
                .append("<body><nav epub:type=\"toc\" id=\"toc\"><h1>Contents</h1><ol>");
        for (Document chapter : chapters) {
            String title = chapterTitle(files.get(chapter.item.path), chapter.index + 1);
            xml.append("<li><a href=\"").append(escapeXml(chapter.item.href)).append("\">")
                    .append(escapeXml(title)).append("</a></li>");
        }
        return xml.append("</ol></nav></body></html>").toString();
    }

    private static String chapterTitle(byte[] content, int index) {
        if (content != null) {
            String text = DocumentConverter.htmlToText(new String(content, StandardCharsets.UTF_8));
            for (String line : text.split("\\n")) {
                String candidate = line.trim();
                if (!candidate.isEmpty()) {
                    while (candidate.startsWith("#")) candidate = candidate.substring(1).trim();
                    if (!candidate.isEmpty()) return candidate;
                }
            }
        }
        return "Chapter " + index;
    }

    private static void putMimetype(ZipOutputStream zip) throws IOException {
        byte[] data = "application/epub+zip".getBytes(StandardCharsets.US_ASCII);
        ZipEntry entry = new ZipEntry("mimetype");
        entry.setMethod(ZipEntry.STORED);
        entry.setSize(data.length);
        entry.setCompressedSize(data.length);
        CRC32 crc = new CRC32();
        crc.update(data);
        entry.setCrc(crc.getValue());
        zip.putNextEntry(entry);
        zip.write(data);
        zip.closeEntry();
    }

    private static void put(ZipOutputStream zip, String name, byte[] content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content);
        zip.closeEntry();
    }

    private static void put(ZipOutputStream zip, String name, String content) throws IOException {
        put(zip, name, content.getBytes(StandardCharsets.UTF_8));
    }

    private static String containerXml(String packagePath) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<container version=\"1.0\" xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">"
                + "<rootfiles><rootfile full-path=\"" + escapeXml(packagePath)
                + "\" media-type=\"application/oebps-package+xml\"/></rootfiles></container>";
    }

    private static String parentPath(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? "" : path.substring(0, slash);
    }

    private static String joinPath(String parent, String child) {
        return parent.isEmpty() ? child : parent + "/" + child;
    }

    private static String resolveHref(String packagePath, String href) throws IOException {
        int fragment = href.indexOf('#');
        if (fragment >= 0) href = href.substring(0, fragment);
        int query = href.indexOf('?');
        if (query >= 0) href = href.substring(0, query);
        String decoded = Uri.decode(href);
        if (decoded.matches("^[A-Za-z][A-Za-z0-9+.-]*:.*")) return null;
        if (decoded.startsWith("/") || decoded.indexOf('\\') >= 0) throw new IOException("Invalid EPUB resource path.");

        List<String> segments = new ArrayList<>();
        String base = parentPath(packagePath);
        if (!base.isEmpty()) {
            for (String segment : base.split("/")) segments.add(segment);
        }
        for (String segment : decoded.split("/")) {
            if (segment.isEmpty() || segment.equals(".")) continue;
            if (segment.equals("..")) {
                if (segments.isEmpty()) throw new IOException("EPUB resource path escapes the archive.");
                segments.remove(segments.size() - 1);
            } else {
                segments.add(segment);
            }
        }
        if (segments.isEmpty()) throw new IOException("Invalid EPUB resource path.");
        return String.join("/", segments);
    }

    private static String attribute(XmlPullParser parser, String name) {
        String value = parser.getAttributeValue(null, name);
        return value == null ? "" : value;
    }

    private static boolean hasProperty(String properties, String property) {
        for (String value : properties.split("\\s+")) {
            if (value.equals(property)) return true;
        }
        return false;
    }

    private static XmlPullParser newParser(byte[] xml) throws IOException, XmlPullParserException {
        XmlPullParser parser = Xml.newPullParser();
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false);
        parser.setInput(new ByteArrayInputStream(xml), null);
        return parser;
    }

    private static String escapeXml(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    private static final class Book {
        final List<Item> items = new ArrayList<>();
        final List<String> spineIds = new ArrayList<>();
        final List<Metadata> metadata = new ArrayList<>();
        String title = "";
        String language = "";
        String identifier = "";

    }

    private static final class Item {
        final String id;
        final String href;
        final String mediaType;
        final String properties;
        final String path;

        Item(String id, String href, String mediaType, String properties, String packagePath) throws IOException {
            this.id = id;
            this.href = href;
            this.mediaType = mediaType;
            this.properties = properties;
            this.path = resolveHref(packagePath, href);
        }
    }

    private static final class Document {
        final Item item;
        final int index;

        Document(Item item, int index) {
            this.item = item;
            this.index = index;
        }
    }

    private static final class Metadata {
        final String name;
        final String value;

        Metadata(String name, String value) {
            this.name = name;
            this.value = value;
        }
    }
}
