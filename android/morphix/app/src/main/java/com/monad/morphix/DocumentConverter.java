package com.monad.morphix;

import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException;
import com.tom_roush.pdfbox.io.MemoryUsageSetting;

import android.graphics.Paint;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.pdf.PdfDocument;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.util.Base64;
import android.util.Xml;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

final class DocumentConverter {
    private static final int MAX_INPUT_BYTES = 150 * 1024 * 1024;
    private static final int MAX_DECOMPRESSED_BYTES = 256 * 1024 * 1024;
    private static final int AI_SPLIT_MAX_CHARS = 40_000;
    private static final int AI_TOC_MAX_CHARS = 100_000;
    private static final String AI_SYSTEM_PROMPT =
            "You analyze document structure and follow the requested output schema exactly.";
    private static final String TOC_SYSTEM_PROMPT =
            "You are an expert technical editor who writes exceptionally detailed, well-organized tables of contents in Markdown.";

    private DocumentConverter() {}

    static void convert(InputStream input, String inputName, String target, OutputStream output) throws IOException {
        String extension = extension(inputName);
        byte[] source = readLimited(input, MAX_INPUT_BYTES);
        String title = baseName(inputName);
        String text;
        List<Block> blocks = null;
        if (extension.equals("mobi") || extension.equals("prc")) {
            MobiReader.Result book = MobiReader.read(source);
            text = book.text;
            if (!book.title.isEmpty()) title = book.title;
        } else if (extension.equals("docx")) {
            blocks = readDocx(source);
            text = null;
        } else if (extension.equals("epub")) {
            blocks = readEpub(source);
            text = null;
        } else if (extension.equals("pdf")) {
            text = readPdf(source);
        } else if (extension.equals("txt") || extension.equals("md") || extension.equals("markdown")) {
            text = new String(source, StandardCharsets.UTF_8);
        } else if (extension.equals("html") || extension.equals("htm")) {
            blocks = readHtmlBlocks(new String(source, StandardCharsets.UTF_8));
            text = null;
        } else {
            throw new IOException("Unsupported input format: ." + extension);
        }

        if (blocks == null) blocks = parseBlocks(text);
        switch (target) {
            case "pdf":
                writePdf(blocks, output);
                break;
            case "epub":
                writeEpub(blocks, title, output);
                break;
            case "html":
                output.write(renderHtml(blocks, title).getBytes(StandardCharsets.UTF_8));
                break;
            case "md":
                output.write(renderMarkdown(blocks).getBytes(StandardCharsets.UTF_8));
                break;
            case "txt":
                output.write(renderText(blocks).getBytes(StandardCharsets.UTF_8));
                break;
            case "docx":
                writeDocx(blocks, output);
                break;
            default:
                throw new IOException("Unsupported output format: ." + target);
        }
    }

    static boolean generateAiToc(
            InputStream input, String inputName, String provider, String apiKey, String model,
            String depth, OutputStream output) throws IOException {
        byte[] source = readLimited(input, MAX_INPUT_BYTES);
        AiContent content = readAiContent(source, extension(inputName));
        String fullText = content.fullText();
        if (fullText.trim().isEmpty()) throw new IOException("No readable text was found for TOC generation.");
        TruncatedText bounded = truncate(fullText, AI_TOC_MAX_CHARS);
        String prompt = "Create an extremely " + depth
                + " table of contents for the document below. Use nested Markdown headings or bullets "
                + "that reflect its actual structure, including sub-points and key ideas where evident. "
                + "Respond with the table of contents only, in Markdown.\n\nDOCUMENT:\n"
                + bounded.text;
        String toc = AiProviderClient.complete(
                provider, model, apiKey, TOC_SYSTEM_PROMPT, prompt, 4000, 0.3f, false);
        output.write(toc.getBytes(StandardCharsets.UTF_8));
        return bounded.truncated;
    }

    static boolean splitSmart(
            InputStream input, String inputName, String provider, String apiKey, String model,
            String target, OutputStream output) throws IOException {
        byte[] source = readLimited(input, MAX_INPUT_BYTES);
        String extension = extension(inputName);
        if (!isAiInputSupported(extension)) {
            throw new IOException("AI operations support PDF, DOCX, MOBI/PRC, EPUB, TXT, Markdown and HTML.");
        }
        if (!isOutputSupported(target)) throw new IOException("Unsupported chapter output format: ." + target);
        AiContent content = readAiContent(source, extension);
        if (content.units.size() < 2) throw new IOException("Document is too short to split into chapters.");

        TruncatedText outline = truncate(content.outline(), AI_SPLIT_MAX_CHARS);
        String prompt = "The following " + content.unitKind + " units are numbered from 0. "
                + "Identify natural chapter and major-section boundaries. Return only valid JSON in this form: "
                + "{\"sections\":[{\"title\":\"string\",\"start_unit\":0},...]}. "
                + "The first section must start at unit 0. Start indices must be strictly increasing "
                + "integers from 0 to " + (content.units.size() - 1)
                + ". Each section extends until the unit before the next section, and the final section "
                + "extends to the end. Prefer chapter boundaries; do not make a section for every paragraph.\n\n"
                + "OUTLINE:\n" + outline.text;
        String response = AiProviderClient.complete(
                provider, model, apiKey, AI_SYSTEM_PROMPT, prompt, 4000, 0.1f, true);
        List<AiSection> sections = parseAiSections(response, content.units.size());
        List<Range> ranges = sectionRanges(sections, content.units.size());
        String stem = baseName(inputName);
        String rangeSpec = rangeSpec(ranges);
        ZipOutputStream archive = new ZipOutputStream(output, StandardCharsets.UTF_8);
        if (extension.equals("pdf") && target.equals("pdf")) {
            splitPdf(source, rangeSpec, stem, archive);
        } else if (extension.equals("epub") && target.equals("epub")) {
            EpubSplitter.split(source, rangeSpec, stem, archive);
        } else {
            for (int i = 0; i < ranges.size(); i++) {
                Range range = ranges.get(i);
                List<Block> blocks = content.blocksFor(range.first, range.last);
                String filename = aiPartName(stem, i + 1, sections.get(i).title, target);
                archive.putNextEntry(new ZipEntry(filename));
                writeOutputDocument(blocks, target, sections.get(i).title, archive);
                archive.closeEntry();
            }
        }
        archive.finish();
        archive.flush();
        return outline.truncated;
    }

    static String outputName(String source, String target) {
        return baseName(source) + "." + target;
    }

    static String tocOutputName(String source) {
        return baseName(source) + "_TOC.md";
    }

    static boolean supportsSplitting(String inputName) {
        String extension = extension(inputName);
        return extension.equals("pdf") || extension.equals("docx") || extension.equals("txt")
                || extension.equals("md") || extension.equals("markdown")
                || extension.equals("html") || extension.equals("htm") || extension.equals("epub");
    }

    static String mimeType(String format) {
        switch (format) {
            case "pdf": return "application/pdf";
            case "epub": return "application/epub+zip";
            case "html": return "text/html";
            case "md": return "text/markdown";
            case "docx": return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "zip": return "application/zip";
            default: return "text/plain";
        }
    }

    static void split(InputStream input, String inputName, String rangeSpec, OutputStream output) throws IOException {
        String extension = extension(inputName);
        byte[] source = readLimited(input, MAX_INPUT_BYTES);
        ZipOutputStream archive = new ZipOutputStream(output, StandardCharsets.UTF_8);
        String stem = baseName(inputName);

        if (extension.equals("pdf")) {
            splitPdf(source, rangeSpec, stem, archive);
        } else if (extension.equals("epub")) {
            EpubSplitter.split(source, rangeSpec, stem, archive);
        } else if (extension.equals("docx") || extension.equals("txt") || extension.equals("md")
                || extension.equals("markdown") || extension.equals("html") || extension.equals("htm")) {
            List<Block> blocks;
            if (extension.equals("docx")) {
                blocks = readDocx(source);
            } else {
                String text = extension.equals("html") || extension.equals("htm")
                        ? htmlToText(new String(source, StandardCharsets.UTF_8))
                        : new String(source, StandardCharsets.UTF_8);
                blocks = parseBlocks(text);
            }
            List<List<Block>> sections = groupBlocks(blocks);
            if (sections.size() < 2) {
                throw new IOException("At least two top-level headings are needed to split this document.");
            }
            List<Range> ranges = parseRanges(rangeSpec, sections.size());
            String outputExtension = extension.equals("htm") ? "html"
                    : extension.equals("markdown") ? "md" : extension;
            for (int i = 0; i < ranges.size(); i++) {
                Range range = ranges.get(i);
                List<Block> part = new ArrayList<>();
                for (int section = range.first; section <= range.last; section++) {
                    part.addAll(sections.get(section));
                }
                String filename = partName(stem, i + 1, outputExtension);
                archive.putNextEntry(new ZipEntry(filename));
                writeDocumentPart(part, outputExtension, stem, archive);
                archive.closeEntry();
            }
        } else {
            throw new IOException("Splitting is supported for PDF, EPUB, DOCX, TXT, Markdown and HTML files.");
        }

        archive.finish();
        archive.flush();
    }

    private static void splitPdf(byte[] bytes, String rangeSpec, String stem, ZipOutputStream archive)
            throws IOException {
        File temporaryPdf = File.createTempFile("morphix-split-", ".pdf");
        try {
            try (FileOutputStream fileOutput = new FileOutputStream(temporaryPdf)) {
                fileOutput.write(bytes);
            }
            try (PDDocument source = PDDocument.load(
                    temporaryPdf, MemoryUsageSetting.setupTempFileOnly())) {
                List<Range> ranges = parseRanges(rangeSpec, source.getNumberOfPages());
                for (int i = 0; i < ranges.size(); i++) {
                    Range range = ranges.get(i);
                    archive.putNextEntry(new ZipEntry(partName(stem, i + 1, "pdf")));
                    try (PDDocument part = new PDDocument()) {
                        for (int page = range.first; page <= range.last; page++) {
                            part.importPage(source.getPage(page));
                        }
                        part.save(new FilterOutputStream(archive) {
                            @Override
                            public void close() throws IOException {
                                flush();
                            }
                        });
                    }
                    archive.closeEntry();
                }
            }
        } catch (InvalidPasswordException error) {
            throw new IOException("Password-protected PDFs cannot be split.", error);
        } finally {
            if (!temporaryPdf.delete()) temporaryPdf.deleteOnExit();
        }
    }

    private static void writeDocumentPart(List<Block> blocks, String extension, String title, OutputStream output)
            throws IOException {
        switch (extension) {
            case "docx":
                ByteArrayOutputStream docx = new ByteArrayOutputStream();
                writeDocx(blocks, docx);
                docx.writeTo(output);
                break;
            case "html":
                output.write(renderHtml(blocks, title).getBytes(StandardCharsets.UTF_8));
                break;
            case "md":
            case "markdown":
                output.write(renderMarkdown(blocks).getBytes(StandardCharsets.UTF_8));
                break;
            default:
                output.write(renderText(blocks).getBytes(StandardCharsets.UTF_8));
                break;
        }
    }

    static List<Range> parseRanges(String specification, int total) throws IOException {
        if (specification == null || specification.trim().isEmpty()) {
            throw new IOException("Enter ranges such as 1-3,5.");
        }
        List<Range> ranges = new ArrayList<>();
        for (String tokenValue : specification.split(",")) {
            String token = tokenValue.trim();
            String[] bounds = token.split("-", -1);
            if (bounds.length > 2 || bounds[0].trim().isEmpty()
                    || (bounds.length == 2 && bounds[1].trim().isEmpty())) {
                throw new IOException("Invalid range '" + token + "'. Use ranges such as 1-3,5.");
            }
            try {
                int first = Integer.parseInt(bounds[0].trim());
                int last = bounds.length == 1 ? first : Integer.parseInt(bounds[1].trim());
                if (first < 1 || last < first || last > total) {
                    throw new IOException("Range '" + token + "' is outside the document (1-" + total + ").");
                }
                ranges.add(new Range(first - 1, last - 1));
            } catch (NumberFormatException error) {
                throw new IOException("Invalid range '" + token + "'. Use ranges such as 1-3,5.", error);
            }
        }
        if (ranges.isEmpty()) throw new IOException("Enter at least one range.");
        return ranges;
    }

    private static List<List<Block>> groupBlocks(List<Block> blocks) {
        List<List<Block>> sections = new ArrayList<>();
        List<Block> current = new ArrayList<>();
        for (Block block : blocks) {
            if (block.level == 1 && !current.isEmpty()) {
                sections.add(current);
                current = new ArrayList<>();
            }
            current.add(block);
        }
        if (!current.isEmpty()) sections.add(current);
        return sections;
    }

    static String partName(String stem, int number, String extension) {
        return stem + "-part-" + String.format(Locale.ROOT, "%02d", number) + "." + extension;
    }

    private static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String baseName(String name) {
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        return stem.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
    }

    private static byte[] readLimited(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[16 * 1024];
        int total = 0;
        int count;
        while ((count = input.read(buffer)) != -1) {
            total += count;
            if (total > limit) {
                String message = limit == MAX_INPUT_BYTES
                        ? "Input is larger than the 150 MB limit."
                        : "Expanded document exceeds the 256 MB limit.";
                throw new IOException(message);
            }
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }

    private static String readPdf(byte[] bytes) throws IOException {
        return PdfOcrReader.read(bytes);
    }

    private static AiContent readAiContent(byte[] source, String extension) throws IOException {
        List<AiUnit> units = new ArrayList<>();
        if (extension.equals("pdf")) {
            for (String page : PdfOcrReader.readPages(source)) {
                units.add(new AiUnit(page, null));
            }
            return new AiContent(units, "page");
        }
        if (extension.equals("epub")) {
            for (String chapter : EpubSplitter.chapterTexts(source)) {
                units.add(new AiUnit(chapter, null));
            }
            return new AiContent(units, "chapter");
        }

        List<Block> blocks;
        if (extension.equals("docx")) {
            blocks = readDocx(source);
        } else if (extension.equals("mobi") || extension.equals("prc")) {
            blocks = parseBlocks(MobiReader.read(source).text);
        } else if (extension.equals("txt") || extension.equals("md") || extension.equals("markdown")) {
            blocks = parseBlocks(new String(source, StandardCharsets.UTF_8));
        } else if (extension.equals("html") || extension.equals("htm")) {
            blocks = parseBlocks(htmlToText(new String(source, StandardCharsets.UTF_8)));
        } else {
            throw new IOException("AI operations do not support this input format.");
        }
        for (Block block : blocks) units.add(new AiUnit(blockOutlineText(block), block));
        return new AiContent(units, "block");
    }

    private static boolean isAiInputSupported(String extension) {
        return extension.equals("pdf") || extension.equals("docx") || extension.equals("mobi")
                || extension.equals("prc") || extension.equals("epub") || extension.equals("txt")
                || extension.equals("md") || extension.equals("markdown")
                || extension.equals("html") || extension.equals("htm");
    }

    private static boolean isOutputSupported(String target) {
        return target.equals("pdf") || target.equals("docx") || target.equals("epub")
                || target.equals("html") || target.equals("md") || target.equals("txt");
    }

    private static String blockOutlineText(Block block) {
        if (block.isImage()) return "[Image: " + block.imageAlt + "]";
        if (block.isTable()) {
            StringBuilder table = new StringBuilder("[Table] ");
            for (List<TableCell> row : block.tableRows) {
                if (table.length() > 8) table.append(" | ");
                for (int i = 0; i < row.size(); i++) {
                    if (i > 0) table.append(" / ");
                    table.append(row.get(i).plainText());
                }
            }
            return table.toString();
        }
        if (block.level > 0) {
            StringBuilder heading = new StringBuilder();
            for (int i = 0; i < block.level; i++) heading.append('#');
            return heading.append(' ').append(block.text).toString();
        }
        return block.text;
    }

    private static List<AiSection> parseAiSections(String response, int totalUnits) throws IOException {
        String text = response.trim().replaceFirst("^```(?:json)?\\s*", "").replaceFirst("\\s*```$", "");
        JSONObject data;
        try {
            data = new JSONObject(text);
        } catch (JSONException error) {
            int start = text.indexOf('{');
            int end = text.lastIndexOf('}');
            if (start < 0 || end <= start) throw new IOException("The AI response was not valid JSON.", error);
            try {
                data = new JSONObject(text.substring(start, end + 1));
            } catch (JSONException nested) {
                throw new IOException("The AI response contained malformed JSON.", nested);
            }
        }
        JSONArray values = data.optJSONArray("sections");
        if (values == null) values = data.optJSONArray("chapters");
        if (values == null || values.length() < 2) {
            throw new IOException("The AI response did not contain at least two sections.");
        }
        List<AiSection> sections = new ArrayList<>();
        int previous = -1;
        for (int i = 0; i < values.length(); i++) {
            JSONObject item = values.optJSONObject(i);
            if (item == null) throw new IOException("The AI response contained an invalid section.");
            Object rawStart = item.opt("start_unit");
            if (!(rawStart instanceof Number)) {
                throw new IOException("The AI response omitted a numeric start_unit.");
            }
            double number = ((Number) rawStart).doubleValue();
            int start = (int) number;
            if (number != start || start <= previous || start < 0 || start >= totalUnits) {
                throw new IOException("The AI response contained invalid or unordered section boundaries.");
            }
            String title = item.optString("title", "").trim();
            if (title.isEmpty()) title = "Part " + (i + 1);
            sections.add(new AiSection(start, title.substring(0, Math.min(title.length(), 120))));
            previous = start;
        }
        if (sections.get(0).startUnit != 0) {
            throw new IOException("The first AI section must start at the beginning of the document.");
        }
        return sections;
    }

    private static List<Range> sectionRanges(List<AiSection> sections, int totalUnits) {
        List<Range> ranges = new ArrayList<>();
        for (int i = 0; i < sections.size(); i++) {
            int first = sections.get(i).startUnit;
            int last = i + 1 < sections.size() ? sections.get(i + 1).startUnit - 1 : totalUnits - 1;
            ranges.add(new Range(first, last));
        }
        return ranges;
    }

    private static String rangeSpec(List<Range> ranges) {
        StringBuilder specification = new StringBuilder();
        for (Range range : ranges) {
            if (specification.length() > 0) specification.append(',');
            specification.append(range.first + 1);
            if (range.last > range.first) specification.append('-').append(range.last + 1);
        }
        return specification.toString();
    }

    private static String aiPartName(String stem, int index, String title, String target) {
        String suffix = title.replaceAll("[^A-Za-z0-9_-]+", "_")
                .replaceAll("^_+|_+$", "");
        if (suffix.length() > 64) suffix = suffix.substring(0, 64);
        if (suffix.isEmpty()) suffix = "part";
        return stem + "-part-" + String.format(Locale.ROOT, "%02d", index) + "-" + suffix + "." + target;
    }

    private static TruncatedText truncate(String text, int limit) {
        if (text.length() <= limit) return new TruncatedText(text, false);
        String marker = "\n...[truncated for length]";
        return new TruncatedText(text.substring(0, Math.max(0, limit - marker.length())) + marker, true);
    }

    private static void writeOutputDocument(
            List<Block> blocks, String target, String title, OutputStream output) throws IOException {
        switch (target) {
            case "pdf": writePdf(blocks, output); break;
            case "docx": writeDocx(blocks, output); break;
            case "epub": writeEpub(blocks, title, output); break;
            case "html": output.write(renderHtml(blocks, title).getBytes(StandardCharsets.UTF_8)); break;
            case "md": output.write(renderMarkdown(blocks).getBytes(StandardCharsets.UTF_8)); break;
            case "txt": output.write(renderText(blocks).getBytes(StandardCharsets.UTF_8)); break;
            default: throw new IOException("Unsupported output format: ." + target);
        }
    }

    private static List<Block> readDocx(byte[] bytes) throws IOException {
        byte[] documentXml = null;
        byte[] relationshipsXml = null;
        Map<String, byte[]> media = new HashMap<>();
        int total = 0;
        try (ZipInputStream zip = new ZipInputStream(new java.io.ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName();
                if (!entry.isDirectory() && (name.equals("word/document.xml")
                        || name.equals("word/_rels/document.xml.rels")
                        || name.startsWith("word/media/"))) {
                    byte[] content = readLimited(zip, MAX_DECOMPRESSED_BYTES - total);
                    total += content.length;
                    if (name.equals("word/document.xml")) {
                        documentXml = content;
                    } else if (name.equals("word/_rels/document.xml.rels")) {
                        relationshipsXml = content;
                    } else if (media.put(name, content) != null) {
                        throw new IOException("Invalid DOCX: duplicate embedded media entry.");
                    }
                }
                zip.closeEntry();
            }
        } catch (IllegalArgumentException error) {
            throw new IOException("Invalid DOCX archive.", error);
        }
        if (documentXml == null) throw new IOException("Invalid DOCX: document content was not found.");

        DocxContentHandler handler = new DocxContentHandler(
                readDocxImageRelationships(relationshipsXml, media));
        try {
            XmlPullParser parser = Xml.newPullParser();
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false);
            parser.setInput(new java.io.ByteArrayInputStream(documentXml), null);
            int event;
            while ((event = parser.next()) != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.TEXT) {
                    handler.characters(parser.getText());
                    continue;
                }
                String name = parser.getName();
                if (name == null) continue;
                if (event == XmlPullParser.START_TAG) {
                    String value = parser.getAttributeValue(
                            "http://schemas.openxmlformats.org/wordprocessingml/2006/main", "val");
                    handler.startElement(name, value,
                            parser.getAttributeValue("http://schemas.openxmlformats.org/officeDocument/2006/relationships",
                                    "embed"),
                            parser.getAttributeValue(null, "descr"),
                            parser.getAttributeValue(null, "name"),
                            parser.getAttributeValue(null, "cx"),
                            parser.getAttributeValue(null, "cy"));
                } else if (event == XmlPullParser.END_TAG) {
                    handler.endElement(name);
                }
            }
        } catch (XmlPullParserException error) {
            throw new IOException("Could not read the DOCX document content: " + error.getMessage(), error);
        }
        if (handler.blocks.isEmpty()) throw new IOException("No readable text was found in the DOCX.");
        return handler.blocks;
    }

    private static Map<String, ImageAsset> readDocxImageRelationships(
            byte[] relationshipsXml, Map<String, byte[]> media) throws IOException {
        Map<String, ImageAsset> relationships = new HashMap<>();
        if (relationshipsXml == null) return relationships;
        Map<String, ImageAsset> assetsByPath = new LinkedHashMap<>();
        try {
            XmlPullParser parser = Xml.newPullParser();
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false);
            parser.setInput(new java.io.ByteArrayInputStream(relationshipsXml), null);
            int event;
            while ((event = parser.next()) != XmlPullParser.END_DOCUMENT) {
                if (event != XmlPullParser.START_TAG || !"Relationship".equals(parser.getName())) continue;
                String id = parser.getAttributeValue(null, "Id");
                String type = parser.getAttributeValue(null, "Type");
                String target = parser.getAttributeValue(null, "Target");
                String targetMode = parser.getAttributeValue(null, "TargetMode");
                if (id == null || type == null || !type.endsWith("/image")
                        || "External".equalsIgnoreCase(targetMode)) continue;
                String path = resolveDocxImagePath(target);
                byte[] content = media.get(path);
                if (content == null) {
                    throw new IOException("DOCX image data is missing for relationship " + id + ".");
                }
                ImageAsset asset = assetsByPath.get(path);
                if (asset == null) {
                    String extension = path.substring(path.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
                    if (!extension.matches("[a-z0-9]{1,8}")) extension = "bin";
                    asset = new ImageAsset("image" + (assetsByPath.size() + 1), extension,
                            imageMimeType(extension), content);
                    assetsByPath.put(path, asset);
                }
                if (relationships.put(id, asset) != null) {
                    throw new IOException("Invalid DOCX: duplicate image relationship ID.");
                }
            }
        } catch (XmlPullParserException error) {
            throw new IOException("Could not read DOCX image relationships: " + error.getMessage(), error);
        }
        return relationships;
    }

    private static String resolveDocxImagePath(String target) throws IOException {
        if (target == null || target.indexOf('\\') >= 0) {
            throw new IOException("Invalid DOCX image relationship target.");
        }
        try {
            URI uri = new URI(target);
            if (uri.isAbsolute() || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || uri.getPath() == null) {
                throw new IOException("Invalid DOCX image relationship target.");
            }
            String imagePath = uri.getPath();
            List<String> segments = new ArrayList<>();
            if (!imagePath.startsWith("/")) segments.add("word");
            for (String segment : imagePath.split("/")) {
                if (segment.isEmpty() || segment.equals(".")) continue;
                if (segment.equals("..")) {
                    if (segments.isEmpty()) throw new IOException("DOCX image path escapes the archive.");
                    segments.remove(segments.size() - 1);
                } else {
                    segments.add(segment);
                }
            }
            String path = String.join("/", segments);
            if (!path.startsWith("word/media/")) {
                throw new IOException("DOCX image is outside the word/media folder.");
            }
            return path;
        } catch (URISyntaxException error) {
            throw new IOException("Invalid DOCX image relationship target.", error);
        }
    }

    private static String imageMimeType(String extension) {
        switch (extension) {
            case "jpg":
            case "jpeg": return "image/jpeg";
            case "png": return "image/png";
            case "gif": return "image/gif";
            case "bmp": return "image/bmp";
            case "tif":
            case "tiff": return "image/tiff";
            case "webp": return "image/webp";
            case "svg": return "image/svg+xml";
            default: return "application/octet-stream";
        }
    }

    private static List<Block> readEpub(byte[] bytes) throws IOException {
        Map<String, byte[]> files = EpubSplitter.readArchive(bytes);
        Map<String, ImageAsset> imageCache = new HashMap<>();
        int[] imageSequence = {0};
        List<Block> blocks = new ArrayList<>();
        for (Map.Entry<String, byte[]> entry : files.entrySet()) {
            String name = entry.getKey().toLowerCase(Locale.ROOT);
            if (name.endsWith(".xhtml") || name.endsWith(".html") || name.endsWith(".htm")) {
                blocks.addAll(readHtmlBlocks(new String(entry.getValue(), StandardCharsets.UTF_8),
                        files, entry.getKey(), imageCache, imageSequence));
            }
        }
        if (blocks.isEmpty()) throw new IOException("No readable XHTML content was found in the EPUB.");
        return blocks;
    }

    private static List<Block> readHtmlBlocks(String html) throws IOException {
        return readHtmlBlocks(html, null, null, new HashMap<>(), new int[]{0});
    }

    private static List<Block> readHtmlBlocks(
            String html, Map<String, byte[]> resources, String documentPath,
            Map<String, ImageAsset> imageCache, int[] imageSequence) throws IOException {
        String source = html.replaceAll("(?is)<script\\b[^>]*>.*?</script>", "")
                .replaceAll("(?is)<style\\b[^>]*>.*?</style>", "")
                .replaceAll("(?s)<!--.*?-->", "");
        Pattern imageTag = Pattern.compile("(?is)<img\\b([^>]*)>");
        Pattern attribute = Pattern.compile(
                "(?is)([a-zA-Z_:][a-zA-Z0-9_:.-]*)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))");
        Matcher matcher = imageTag.matcher(source);
        List<Block> blocks = new ArrayList<>();
        int cursor = 0;
        while (matcher.find()) {
            addHtmlTextBlocks(blocks, source.substring(cursor, matcher.start()));
            Map<String, String> attributes = new HashMap<>();
            Matcher attributeMatcher = attribute.matcher(matcher.group(1));
            while (attributeMatcher.find()) {
                String value = attributeMatcher.group(2) != null ? attributeMatcher.group(2)
                        : attributeMatcher.group(3) != null ? attributeMatcher.group(3)
                        : attributeMatcher.group(4);
                attributes.put(attributeMatcher.group(1).toLowerCase(Locale.ROOT), decodeEntities(value));
            }
            String alt = attributes.getOrDefault("alt", "");
            ImageAsset image = resolveHtmlImage(
                    attributes.getOrDefault("src", ""), resources, documentPath,
                    imageCache, imageSequence);
            blocks.add(image == null
                    ? new Block(0, "[Image: " + (alt.isEmpty() ? "linked image" : alt) + "]")
                    : Block.image(image, alt, 0, 0));
            cursor = matcher.end();
        }
        addHtmlTextBlocks(blocks, source.substring(cursor));
        return blocks;
    }

    private static void addHtmlTextBlocks(List<Block> blocks, String html) {
        String text = htmlToText(html);
        if (!text.isEmpty()) blocks.addAll(parseBlocks(text));
    }

    private static ImageAsset resolveHtmlImage(
            String source, Map<String, byte[]> resources, String documentPath,
            Map<String, ImageAsset> imageCache, int[] imageSequence) throws IOException {
        if (source.regionMatches(true, 0, "data:image/", 0, "data:image/".length())) {
            return readDataImage(source, imageSequence);
        }
        if (resources == null || documentPath == null) return null;
        String path = resolveEpubImagePath(documentPath, source);
        if (path == null) return null;
        ImageAsset cached = imageCache.get(path);
        if (cached != null) return cached;
        byte[] imageBytes = resources.get(path);
        if (imageBytes == null) return null;
        String extension = path.substring(path.lastIndexOf('/') + 1);
        int dot = extension.lastIndexOf('.');
        extension = dot >= 0 ? extension.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
        if (!extension.matches("[a-z0-9]{1,8}")) extension = "img";
        String mimeType = imageMimeType(extension);
        if (!mimeType.startsWith("image/")) {
            mimeType = sniffImageMimeType(imageBytes);
            if (mimeType == null) return null;
            extension = extensionForImageMimeType(mimeType);
        }
        ImageAsset image = new ImageAsset("epubImage" + (++imageSequence[0]),
                extension, mimeType, imageBytes);
        imageCache.put(path, image);
        return image;
    }

    private static ImageAsset readDataImage(String source, int[] imageSequence) throws IOException {
        int comma = source.indexOf(',');
        if (comma < 0) throw new IOException("Invalid embedded image data URI.");
        String[] metadata = source.substring(5, comma).split(";");
        String mimeType = metadata[0].toLowerCase(Locale.ROOT);
        if (!mimeType.startsWith("image/")) throw new IOException("Unsupported embedded image data URI.");
        boolean base64 = false;
        for (int i = 1; i < metadata.length; i++) {
            if (metadata[i].equalsIgnoreCase("base64")) base64 = true;
        }
        if (!base64) throw new IOException("Embedded HTML images must use base64 data URIs.");
        byte[] imageBytes;
        try {
            imageBytes = Base64.decode(source.substring(comma + 1), Base64.DEFAULT);
        } catch (IllegalArgumentException error) {
            throw new IOException("Invalid embedded image data URI.", error);
        }
        if (imageBytes.length == 0 || imageBytes.length > MAX_DECOMPRESSED_BYTES) {
            throw new IOException("Embedded image data is empty or exceeds the supported size limit.");
        }
        String extension = extensionForImageMimeType(mimeType);
        return new ImageAsset("htmlImage" + (++imageSequence[0]), extension, mimeType, imageBytes);
    }

    private static String resolveEpubImagePath(String documentPath, String source) {
        try {
            URI uri = new URI(source);
            if (uri.isAbsolute() || uri.getRawAuthority() != null || uri.getPath() == null) return null;
            String path = uri.getPath();
            if (path.isEmpty()) return null;
            List<String> segments = new ArrayList<>();
            if (!path.startsWith("/")) {
                int parent = documentPath.lastIndexOf('/');
                if (parent >= 0) {
                    for (String segment : documentPath.substring(0, parent).split("/")) {
                        if (!segment.isEmpty()) segments.add(segment);
                    }
                }
            }
            for (String segment : path.split("/")) {
                if (segment.isEmpty() || segment.equals(".")) continue;
                if (segment.equals("..")) {
                    if (segments.isEmpty()) return null;
                    segments.remove(segments.size() - 1);
                } else {
                    segments.add(segment);
                }
            }
            return String.join("/", segments);
        } catch (URISyntaxException error) {
            return null;
        }
    }

    private static String sniffImageMimeType(byte[] bytes) {
        if (bytes.length >= 8 && bytes[0] == (byte) 0x89 && bytes[1] == 'P'
                && bytes[2] == 'N' && bytes[3] == 'G') return "image/png";
        if (bytes.length >= 3 && bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xd8
                && bytes[2] == (byte) 0xff) return "image/jpeg";
        if (bytes.length >= 6 && (new String(bytes, 0, 6, StandardCharsets.US_ASCII).equals("GIF87a")
                || new String(bytes, 0, 6, StandardCharsets.US_ASCII).equals("GIF89a"))) return "image/gif";
        if (bytes.length >= 12 && new String(bytes, 0, 4, StandardCharsets.US_ASCII).equals("RIFF")
                && new String(bytes, 8, 4, StandardCharsets.US_ASCII).equals("WEBP")) return "image/webp";
        if (bytes.length >= 2 && bytes[0] == 'B' && bytes[1] == 'M') return "image/bmp";
        return null;
    }

    private static String extensionForImageMimeType(String mimeType) {
        switch (mimeType) {
            case "image/jpeg": return "jpg";
            case "image/png": return "png";
            case "image/gif": return "gif";
            case "image/bmp": return "bmp";
            case "image/tiff": return "tif";
            case "image/webp": return "webp";
            case "image/svg+xml": return "svg";
            default:
                String subtype = mimeType.substring("image/".length()).replace("+xml", "");
                return subtype.matches("[a-z0-9]{1,8}") ? subtype : "img";
        }
    }

    static String htmlToText(String html) {
        String withHeadings = html;
        for (int level = 1; level <= 6; level++) {
            String hashes = new String(new char[level]).replace("\0", "#");
            withHeadings = withHeadings.replaceAll(
                    "(?is)<h" + level + "\\b[^>]*>(.*?)</h" + level + "\\s*>",
                    "\n" + hashes + " $1\n");
        }
        String withBreaks = withHeadings.replaceAll("(?is)<(br|/p|/div|/h[1-6]|/li|/tr|/section|/article)\\b[^>]*>", "\n");
        withBreaks = withBreaks.replaceAll("(?is)<(p|div|h[1-6]|li|tr|section|article)\\b[^>]*>", "\n");
        String plain = withBreaks.replaceAll("(?is)<script\\b[^>]*>.*?</script>", "")
                .replaceAll("(?is)<style\\b[^>]*>.*?</style>", "")
                .replaceAll("(?s)<[^>]*>", "");
        return decodeEntities(plain).replaceAll("[ \\t\\x0B\\f]+", " ")
                .replaceAll(" *\\n *", "\n").replaceAll("\\n{3,}", "\n\n").trim();
    }

    private static String decodeEntities(String text) {
        return text.replace("&nbsp;", " ").replace("&#160;", " ")
                .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&apos;", "'").replace("&#39;", "'");
    }

    private static List<Block> parseBlocks(String text) {
        List<Block> blocks = new ArrayList<>();
        StringBuilder paragraph = new StringBuilder();
        for (String line : text.replace("\r\n", "\n").replace('\r', '\n').split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                flushParagraph(blocks, paragraph);
                continue;
            }
            int headingLevel = markdownHeadingLevel(trimmed);
            if (headingLevel > 0) {
                flushParagraph(blocks, paragraph);
                blocks.add(new Block(headingLevel, trimmed.substring(headingLevel).trim()));
            } else {
                if (paragraph.length() > 0) paragraph.append(' ');
                paragraph.append(trimmed);
            }
        }
        flushParagraph(blocks, paragraph);
        return blocks;
    }

    private static int markdownHeadingLevel(String line) {
        int count = 0;
        while (count < line.length() && count < 6 && line.charAt(count) == '#') count++;
        return count > 0 && count < line.length() && Character.isWhitespace(line.charAt(count)) ? count : 0;
    }

    private static void flushParagraph(List<Block> blocks, StringBuilder paragraph) {
        if (paragraph.length() > 0) {
            blocks.add(new Block(0, paragraph.toString()));
            paragraph.setLength(0);
        }
    }

    private static final class AiUnit {
        final String text;
        final Block block;

        AiUnit(String text, Block block) {
            this.text = text;
            this.block = block;
        }
    }

    private static final class AiContent {
        final List<AiUnit> units;
        final String unitKind;

        AiContent(List<AiUnit> units, String unitKind) {
            this.units = units;
            this.unitKind = unitKind;
        }

        String outline() {
            StringBuilder result = new StringBuilder();
            for (int i = 0; i < units.size(); i++) {
                if (result.length() > 0) result.append('\n');
                String text = units.get(i).block == null
                        ? unitKind + " " + (i + 1) + ": " + units.get(i).text
                        : units.get(i).text;
                text = text.replaceAll("\\s+", " ").trim();
                if (text.length() > 220) text = text.substring(0, 220) + "...";
                result.append('[').append(i).append("] ").append(text);
            }
            return result.toString();
        }

        String fullText() {
            StringBuilder result = new StringBuilder();
            for (int i = 0; i < units.size(); i++) {
                AiUnit unit = units.get(i);
                if (result.length() > 0) result.append("\n\n");
                if (unit.block != null) {
                    result.append(blockOutlineText(unit.block));
                } else {
                    result.append(unitKind.equals("page") ? "[Page " : "[Chapter ")
                            .append(i + 1).append("]\n").append(unit.text);
                }
            }
            return result.toString();
        }

        List<Block> blocksFor(int first, int last) {
            List<Block> result = new ArrayList<>();
            for (int i = first; i <= last; i++) {
                AiUnit unit = units.get(i);
                if (unit.block != null) result.add(unit.block);
                else result.addAll(parseBlocks(unit.text));
            }
            return result;
        }
    }

    private static final class AiSection {
        final int startUnit;
        final String title;

        AiSection(int startUnit, String title) {
            this.startUnit = startUnit;
            this.title = title;
        }
    }

    private static final class TruncatedText {
        final String text;
        final boolean truncated;

        TruncatedText(String text, boolean truncated) {
            this.text = text;
            this.truncated = truncated;
        }
    }

    static final class Range {
        final int first;
        final int last;

        Range(int first, int last) {
            this.first = first;
            this.last = last;
        }
    }

    private static final class DocxContentHandler {
        final List<Block> blocks = new ArrayList<>();
        private final Map<String, ImageAsset> imageRelationships;
        private StringBuilder paragraph;
        private List<List<TableCell>> tableRows;
        private List<TableCell> tableRow;
        private TableCell tableCell;
        private boolean inDrawing;
        private ImageAsset drawingAsset;
        private String drawingAlt;
        private long drawingWidth;
        private long drawingHeight;
        private boolean inText;
        private int headingLevel;

        DocxContentHandler(Map<String, ImageAsset> imageRelationships) {
            this.imageRelationships = imageRelationships;
        }

        void startElement(String name, String value, String imageRelationshipId,
                          String description, String drawingName, String width, String height)
                throws IOException {
            if (name.equals("tbl") && tableRows == null) {
                tableRows = new ArrayList<>();
            } else if (tableRows != null && name.equals("tr")) {
                tableRow = new ArrayList<>();
            } else if (tableRow != null && name.equals("tc")) {
                tableCell = new TableCell();
            } else if (name.equals("drawing")) {
                if (paragraph != null) flushParagraph();
                inDrawing = true;
                drawingAsset = null;
                drawingAlt = "";
                drawingWidth = 0;
                drawingHeight = 0;
            } else if (inDrawing && name.equals("extent")) {
                drawingWidth = parseDrawingDimension(width);
                drawingHeight = parseDrawingDimension(height);
            } else if (inDrawing && name.equals("docPr")) {
                drawingAlt = description == null || description.trim().isEmpty()
                        ? (drawingName == null ? "" : drawingName.trim())
                        : description.trim();
            } else if (inDrawing && name.equals("blip") && imageRelationshipId != null) {
                drawingAsset = imageRelationships.get(imageRelationshipId);
                if (drawingAsset == null) {
                    throw new IOException("DOCX image data was not found for relationship "
                            + imageRelationshipId + ".");
                }
            } else if (name.equals("p")) {
                paragraph = new StringBuilder();
                headingLevel = 0;
            } else if (paragraph != null && name.equals("pStyle")) {
                headingLevel = Math.max(headingLevel, headingLevel(value));
            } else if (paragraph != null && name.equals("outlineLvl") && value != null) {
                try {
                    int outlineLevel = Integer.parseInt(value) + 1;
                    if (outlineLevel >= 1 && outlineLevel <= 6) {
                        headingLevel = Math.max(headingLevel, outlineLevel);
                    }
                } catch (NumberFormatException ignored) {
                }
            } else if (paragraph != null && name.equals("t")) {
                inText = true;
            } else if (paragraph != null && (name.equals("tab"))) {
                paragraph.append('\t');
            } else if (paragraph != null && (name.equals("br") || name.equals("cr"))) {
                paragraph.append('\n');
            }
        }

        void characters(String text) {
            if (inText && paragraph != null) paragraph.append(text);
        }

        void endElement(String name) {
            if (name.equals("t")) {
                inText = false;
            } else if (name.equals("p") && paragraph != null) {
                flushParagraph();
                paragraph = null;
                inText = false;
            } else if (name.equals("drawing") && inDrawing) {
                if (drawingAsset != null) {
                    if (tableCell != null) {
                        tableCell.blocks.add(Block.image(
                                drawingAsset, drawingAlt, drawingWidth, drawingHeight));
                    } else {
                        blocks.add(Block.image(drawingAsset, drawingAlt, drawingWidth, drawingHeight));
                    }
                }
                inDrawing = false;
                drawingAsset = null;
            } else if (name.equals("tc") && tableCell != null && tableRow != null) {
                tableRow.add(tableCell);
                tableCell = null;
            } else if (name.equals("tr") && tableRow != null && tableRows != null) {
                tableRows.add(tableRow);
                tableRow = null;
            } else if (name.equals("tbl") && tableRows != null) {
                if (!tableRows.isEmpty()) blocks.add(Block.table(tableRows));
                tableRows = null;
            }
        }

        private void flushParagraph() {
            String value = paragraph.toString().trim();
            if (value.isEmpty()) return;
            if (tableCell != null) {
                tableCell.appendText(value);
            } else {
                blocks.add(new Block(headingLevel, value));
            }
            paragraph.setLength(0);
        }

        private static long parseDrawingDimension(String value) {
            if (value == null) return 0;
            try {
                long dimension = Long.parseLong(value);
                return dimension > 0 ? dimension : 0;
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }

        private static int headingLevel(String style) {
            if (style == null || !style.toLowerCase(Locale.ROOT).startsWith("heading")) return 0;
            String suffix = style.substring("heading".length()).trim();
            try {
                int level = Integer.parseInt(suffix);
                return level >= 1 && level <= 6 ? level : 0;
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
    }

    private static String renderText(List<Block> blocks) {
        StringBuilder result = new StringBuilder();
        for (Block block : blocks) {
            if (block.isImage()) {
                result.append("[Image: ").append(block.imageAlt.isEmpty() ? "embedded image" : block.imageAlt)
                        .append("]\n\n");
            } else if (block.isTable()) {
                for (List<TableCell> row : block.tableRows) {
                    for (int i = 0; i < row.size(); i++) {
                        if (i > 0) result.append('\t');
                        result.append(row.get(i).plainText());
                    }
                    result.append('\n');
                }
                result.append('\n');
            } else if (block.level > 0) result.append(block.text).append('\n');
            else result.append(block.text).append("\n\n");
        }
        return result.length() == 0 ? "(empty document)\n" : result.toString().trim() + "\n";
    }

    private static void writePdf(List<Block> blocks, OutputStream output) throws IOException {
        PdfDocument document = new PdfDocument();
        PdfPageWriter writer = new PdfPageWriter(document);
        try {
            writer.write(blocks);
            document.writeTo(output);
        } finally {
            document.close();
        }
    }

    private static final class PdfPageWriter {
        private static final int PAGE_WIDTH = 612;
        private static final int PAGE_HEIGHT = 792;
        private static final int MARGIN = 58;
        private static final int CONTENT_WIDTH = PAGE_WIDTH - MARGIN * 2;
        private static final int CONTENT_BOTTOM = PAGE_HEIGHT - MARGIN;

        private final PdfDocument document;
        private PdfDocument.Page page;
        private android.graphics.Canvas canvas;
        private int y;
        private int pageNumber;

        PdfPageWriter(PdfDocument document) {
            this.document = document;
        }

        void write(List<Block> blocks) throws IOException {
            startPage();
            List<Block> content = blocks.isEmpty()
                    ? java.util.Collections.singletonList(new Block(0, "(empty document)"))
                    : blocks;
            for (Block block : content) {
                if (block.isTable()) {
                    writeTable(block.tableRows);
                    y += 8;
                    continue;
                }
                if (block.isImage()) {
                    writeImage(block);
                    y += 8;
                    continue;
                }
                boolean heading = block.level > 0;
                TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
                paint.setColor(android.graphics.Color.BLACK);
                paint.setTypeface(heading
                        ? Typeface.create("sans-serif", Typeface.BOLD)
                        : Typeface.create("sans-serif", Typeface.NORMAL));
                paint.setTextSize(textSize(block.level));
                StaticLayout layout = StaticLayout.Builder
                        .obtain(block.text, 0, block.text.length(), paint, CONTENT_WIDTH)
                        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                        .setIncludePad(false)
                        .build();

                int before = heading ? headingSpace(block.level) : 0;
                int firstLineHeight = layout.getLineBottom(0) - layout.getLineTop(0);
                if (y + before + firstLineHeight > CONTENT_BOTTOM && y > MARGIN) {
                    finishPage();
                    startPage();
                }
                y += before;
                for (int line = 0; line < layout.getLineCount(); line++) {
                    int top = layout.getLineTop(line);
                    int bottom = layout.getLineBottom(line);
                    int lineHeight = Math.max(1, bottom - top);
                    if (y + lineHeight > CONTENT_BOTTOM) {
                        finishPage();
                        startPage();
                    }
                    canvas.save();
                    canvas.translate(MARGIN, y - top);
                    canvas.clipRect(0, top, CONTENT_WIDTH, bottom);
                    layout.draw(canvas);
                    canvas.restore();
                    y += lineHeight;
                }
                y += heading ? 6 : 8;
            }
            finishPage();
        }

        private void writeImage(Block block) throws IOException {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(block.image.bytes, 0, block.image.bytes.length, bounds);
            if (bounds.outWidth < 1 || bounds.outHeight < 1) {
                throw new IOException("An embedded image could not be decoded for PDF output.");
            }
            int sampleSize = 1;
            while (Math.max(bounds.outWidth / sampleSize, bounds.outHeight / sampleSize) > 1800) {
                sampleSize *= 2;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sampleSize;
            Bitmap bitmap = BitmapFactory.decodeByteArray(
                    block.image.bytes, 0, block.image.bytes.length, options);
            if (bitmap == null) {
                throw new IOException("An embedded image format is not supported for PDF output.");
            }
            try {
                float imageWidth = block.imageWidth > 0
                        ? block.imageWidth / 12700f : bitmap.getWidth() * 0.75f;
                float imageHeight = block.imageHeight > 0
                        ? block.imageHeight / 12700f : bitmap.getHeight() * 0.75f;
                float scale = Math.min(1f, Math.min(
                        (float) CONTENT_WIDTH / imageWidth,
                        (float) (CONTENT_BOTTOM - MARGIN) / imageHeight));
                imageWidth *= scale;
                imageHeight *= scale;
                if (y + imageHeight > CONTENT_BOTTOM && y > MARGIN) {
                    finishPage();
                    startPage();
                }
                Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
                canvas.drawBitmap(bitmap, null,
                        new RectF(MARGIN, y, MARGIN + imageWidth, y + imageHeight), paint);
                y += (int) Math.ceil(imageHeight);
            } finally {
                bitmap.recycle();
            }
        }

        private void writeTable(List<List<TableCell>> rows) throws IOException {
            int columnCount = 0;
            for (List<TableCell> row : rows) columnCount = Math.max(columnCount, row.size());
            if (columnCount == 0) return;
            float columnWidth = (float) CONTENT_WIDTH / columnCount;
            TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            paint.setColor(android.graphics.Color.BLACK);
            paint.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
            paint.setTextSize(11);

            for (List<TableCell> row : rows) {
                List<TableCellLayout> cells = new ArrayList<>();
                int rowHeight = 28;
                try {
                    for (int column = 0; column < columnCount; column++) {
                        TableCell cell = column < row.size() ? row.get(column) : new TableCell();
                        TableCellLayout layout = layoutTableCell(
                                cell, paint, Math.max(1, (int) columnWidth - 12));
                        cells.add(layout);
                        rowHeight = Math.max(rowHeight, layout.height + 12);
                    }

                    if (y + Math.min(rowHeight, CONTENT_BOTTOM - MARGIN) > CONTENT_BOTTOM && y > MARGIN) {
                        finishPage();
                        startPage();
                    }
                    int rowOffset = 0;
                    while (rowOffset < rowHeight) {
                        if (y >= CONTENT_BOTTOM) {
                            finishPage();
                            startPage();
                        }
                        int fragmentHeight = Math.min(rowHeight - rowOffset, CONTENT_BOTTOM - y);
                        float right = MARGIN + CONTENT_WIDTH;
                        float bottom = y + fragmentHeight;
                        Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
                        border.setColor(android.graphics.Color.DKGRAY);
                        border.setStyle(Paint.Style.STROKE);
                        border.setStrokeWidth(0.6f);
                        canvas.drawRect(MARGIN, y, right, bottom, border);
                        for (int column = 1; column < columnCount; column++) {
                            float x = MARGIN + columnWidth * column;
                            canvas.drawLine(x, y, x, bottom, border);
                        }
                        for (int column = 0; column < columnCount; column++) {
                            float cellLeft = MARGIN + columnWidth * column;
                            canvas.save();
                            canvas.clipRect(cellLeft, y, cellLeft + columnWidth, bottom);
                            for (TableCellPart part : cells.get(column).parts) {
                                float partTop = y - rowOffset + 6 + part.top;
                                if (part.layout != null) {
                                    canvas.save();
                                    canvas.translate(cellLeft + 6, partTop);
                                    part.layout.draw(canvas);
                                    canvas.restore();
                                } else {
                                    canvas.drawBitmap(part.bitmap, null,
                                            new RectF(cellLeft + 6, partTop,
                                                    cellLeft + 6 + part.width,
                                                    partTop + part.height),
                                            new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG));
                                }
                            }
                            canvas.restore();
                        }
                        y += fragmentHeight;
                        rowOffset += fragmentHeight;
                        if (rowOffset < rowHeight) {
                            finishPage();
                            startPage();
                        }
                    }
                } finally {
                    for (TableCellLayout cell : cells) cell.recycleImages();
                }
            }
        }

        private TableCellLayout layoutTableCell(TableCell cell, TextPaint paint, int width)
                throws IOException {
            TableCellLayout result = new TableCellLayout();
            float top = 0;
            try {
                for (Block block : cell.blocks) {
                    if (block.isImage()) {
                        TableCellPart image = layoutTableImage(block, width, top);
                        result.parts.add(image);
                        top += image.height + 4;
                    } else if (!block.text.isEmpty()) {
                        StaticLayout text = StaticLayout.Builder
                                .obtain(block.text, 0, block.text.length(), paint, width)
                                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                                .setIncludePad(false)
                                .build();
                        result.parts.add(new TableCellPart(text, top));
                        top += text.getHeight() + 4;
                    }
                }
                if (result.parts.isEmpty()) {
                    StaticLayout blank = StaticLayout.Builder
                            .obtain(" ", 0, 1, paint, width)
                            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                            .setIncludePad(false)
                            .build();
                    result.parts.add(new TableCellPart(blank, 0));
                    top = blank.getHeight();
                }
                result.height = (int) Math.ceil(top);
                return result;
            } catch (IOException error) {
                result.recycleImages();
                throw error;
            }
        }

        private TableCellPart layoutTableImage(Block block, int maxWidth, float top) throws IOException {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(block.image.bytes, 0, block.image.bytes.length, bounds);
            if (bounds.outWidth < 1 || bounds.outHeight < 1) {
                throw new IOException("An embedded DOCX table image could not be decoded for PDF output.");
            }
            float scale = Math.min(1f, Math.min((float) maxWidth / bounds.outWidth,
                    140f / bounds.outHeight));
            int sampleSize = 1;
            while (Math.max(bounds.outWidth / sampleSize, bounds.outHeight / sampleSize) > 900) {
                sampleSize *= 2;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sampleSize;
            Bitmap bitmap = BitmapFactory.decodeByteArray(
                    block.image.bytes, 0, block.image.bytes.length, options);
            if (bitmap == null) {
                throw new IOException("An embedded DOCX table image format is not supported for PDF output.");
            }
            return new TableCellPart(bitmap, top,
                    Math.max(1, bounds.outWidth * scale),
                    Math.max(1, bounds.outHeight * scale));
        }

        private void startPage() {
            PdfDocument.PageInfo info = new PdfDocument.PageInfo.Builder(
                    PAGE_WIDTH, PAGE_HEIGHT, ++pageNumber).create();
            page = document.startPage(info);
            canvas = page.getCanvas();
            y = MARGIN;
        }

        private void finishPage() {
            if (page != null) {
                document.finishPage(page);
                page = null;
                canvas = null;
            }
        }

        private static float textSize(int level) {
            switch (level) {
                case 1: return 22;
                case 2: return 18;
                case 3: return 16;
                case 4: return 14;
                case 5:
                case 6: return 13;
                default: return 12;
            }
        }

        private static int headingSpace(int level) {
            return level == 1 ? 16 : level == 2 ? 12 : 8;
        }
    }

    private static String renderMarkdown(List<Block> blocks) {
        StringBuilder result = new StringBuilder();
        for (Block block : blocks) {
            if (block.isImage()) {
                result.append("![").append(block.imageAlt.replace("]", "\\]")).append("](data:")
                        .append(block.image.mimeType).append(";base64,")
                        .append(Base64.encodeToString(block.image.bytes, Base64.NO_WRAP))
                        .append(")\n\n");
                continue;
            }
            if (block.isTable()) {
                int columns = 0;
                for (List<TableCell> row : block.tableRows) columns = Math.max(columns, row.size());
                if (columns == 0) continue;
                for (int rowIndex = 0; rowIndex < block.tableRows.size(); rowIndex++) {
                    List<TableCell> row = block.tableRows.get(rowIndex);
                    appendMarkdownRow(result, row, columns);
                    if (rowIndex == 0) {
                        result.append('|');
                        for (int column = 0; column < columns; column++) result.append(" --- |");
                        result.append('\n');
                    }
                }
                result.append('\n');
                continue;
            }
            if (block.level > 0) {
                for (int i = 0; i < block.level; i++) result.append('#');
                result.append(' ');
            }
            result.append(block.text).append("\n\n");
        }
        return result.length() == 0 ? "*(empty document)*\n" : result.toString().trim() + "\n";
    }

    private static void appendMarkdownRow(StringBuilder result, List<TableCell> row, int columns) {
        result.append('|');
        for (int column = 0; column < columns; column++) {
            String cell = column < row.size() ? row.get(column).markdownText() : "";
            result.append(' ').append(cell.replace("|", "\\|").replace("\n", "<br>")).append(" |");
        }
        result.append('\n');
    }

    private static String renderHtml(List<Block> blocks, String title) {
        StringBuilder result = new StringBuilder("<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\"><title>")
                .append(escapeHtml(title)).append("</title></head><body>");
        for (Block block : blocks) {
            if (block.isImage()) appendHtmlImage(result, block, imageDataUri(block.image));
            else if (block.isTable()) appendHtmlTable(result, block.tableRows, false);
            else if (block.level > 0) result.append("<h").append(block.level).append('>')
                    .append(escapeHtml(block.text)).append("</h").append(block.level).append('>');
            else result.append("<p>").append(escapeHtml(block.text)).append("</p>");
        }
        return result.append("</body></html>").toString();
    }

    private static void writeDocx(List<Block> blocks, OutputStream output) throws IOException {
        ZipOutputStream zip = new ZipOutputStream(output, StandardCharsets.UTF_8);
        List<ImageAsset> images = collectImages(blocks);
        Map<ImageAsset, String> relationshipIds = new HashMap<>();
        for (int i = 0; i < images.size(); i++) {
            relationshipIds.put(images.get(i), "rId" + (i + 2));
        }
        put(zip, "[Content_Types].xml",
                renderDocxContentTypes(images));
        put(zip, "_rels/.rels",
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                        + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                        + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/>"
                        + "</Relationships>");
        put(zip, "word/_rels/document.xml.rels",
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                        + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                        + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>"
                        + renderDocxImageRelationships(images, relationshipIds)
                        + "</Relationships>");
        put(zip, "word/styles.xml", renderDocxStyles());
        put(zip, "word/document.xml", renderDocxDocument(blocks, relationshipIds));
        for (ImageAsset image : images) {
            zip.putNextEntry(new ZipEntry("word/media/" + image.fileName()));
            zip.write(image.bytes);
            zip.closeEntry();
        }
        zip.finish();
        zip.flush();
    }

    private static String renderDocxContentTypes(List<ImageAsset> images) {
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .append("<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">")
                .append("<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>")
                .append("<Default Extension=\"xml\" ContentType=\"application/xml\"/>");
        Map<String, String> extensions = new LinkedHashMap<>();
        for (ImageAsset image : images) extensions.put(image.extension, image.mimeType);
        for (Map.Entry<String, String> extension : extensions.entrySet()) {
            xml.append("<Default Extension=\"").append(escapeXml(extension.getKey()))
                    .append("\" ContentType=\"").append(escapeXml(extension.getValue())).append("\"/>");
        }
        return xml.append("<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/>")
                .append("<Override PartName=\"/word/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml\"/>")
                .append("</Types>").toString();
    }

    private static String renderDocxImageRelationships(
            List<ImageAsset> images, Map<ImageAsset, String> relationshipIds) {
        StringBuilder xml = new StringBuilder();
        for (ImageAsset image : images) {
            xml.append("<Relationship Id=\"").append(relationshipIds.get(image))
                    .append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"media/")
                    .append(escapeXml(image.fileName())).append("\"/>");
        }
        return xml.toString();
    }

    private static String renderDocxDocument(List<Block> blocks, Map<ImageAsset, String> relationshipIds) {
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>")
                .append("<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\" ")
                .append("xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\" ")
                .append("xmlns:wp=\"http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing\" ")
                .append("xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" ")
                .append("xmlns:pic=\"http://schemas.openxmlformats.org/drawingml/2006/picture\"><w:body>");
        int imageIndex = 0;
        for (Block block : blocks) {
            if (block.isImage()) {
                appendDocxImage(xml, block, relationshipIds.get(block.image), ++imageIndex);
            } else if (block.isTable()) {
                imageIndex = appendDocxTable(xml, block.tableRows, relationshipIds, imageIndex);
                continue;
            } else {
                xml.append("<w:p>");
                if (block.level > 0) {
                    xml.append("<w:pPr><w:pStyle w:val=\"Heading").append(block.level)
                            .append("\"/></w:pPr>");
                }
                xml.append("<w:r><w:t xml:space=\"preserve\">")
                        .append(escapeXml(block.text)).append("</w:t></w:r></w:p>");
            }
        }
        return xml.append("<w:sectPr><w:pgSz w:w=\"12240\" w:h=\"15840\"/>")
                .append("<w:pgMar w:top=\"1440\" w:right=\"1440\" w:bottom=\"1440\" w:left=\"1440\" ")
                .append("w:header=\"720\" w:footer=\"720\" w:gutter=\"0\"/></w:sectPr>")
                .append("</w:body></w:document>").toString();
    }

    private static void appendDocxImage(
            StringBuilder xml, Block block, String relationshipId, int imageIndex) {
        long width = block.imageWidth > 0 ? block.imageWidth : 3L * 914400;
        long height = block.imageHeight > 0 ? block.imageHeight : 2L * 914400;
        String alt = block.imageAlt.isEmpty() ? "Embedded image" : block.imageAlt;
        xml.append("<w:p><w:r><w:drawing><wp:inline distT=\"0\" distB=\"0\" distL=\"0\" distR=\"0\">")
                .append("<wp:extent cx=\"").append(width).append("\" cy=\"").append(height).append("\"/>")
                .append("<wp:docPr id=\"").append(imageIndex).append("\" name=\"")
                .append(escapeXml(alt)).append("\" descr=\"").append(escapeXml(alt)).append("\"/>")
                .append("<wp:cNvGraphicFramePr><a:graphicFrameLocks noChangeAspect=\"1\"/></wp:cNvGraphicFramePr>")
                .append("<a:graphic><a:graphicData uri=\"http://schemas.openxmlformats.org/drawingml/2006/picture\">")
                .append("<pic:pic><pic:nvPicPr><pic:cNvPr id=\"").append(imageIndex).append("\" name=\"")
                .append(escapeXml(alt)).append("\"/><pic:cNvPicPr/></pic:nvPicPr>")
                .append("<pic:blipFill><a:blip r:embed=\"").append(relationshipId)
                .append("\"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill>")
                .append("<pic:spPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"")
                .append(width).append("\" cy=\"").append(height)
                .append("\"/></a:xfrm><a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></pic:spPr>")
                .append("</pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing></w:r></w:p>");
    }

    private static int appendDocxTable(
            StringBuilder xml, List<List<TableCell>> rows,
            Map<ImageAsset, String> relationshipIds, int imageIndex) {
        int columns = 0;
        for (List<TableCell> row : rows) columns = Math.max(columns, row.size());
        if (columns == 0) return imageIndex;
        int columnWidth = 9360 / columns;
        xml.append("<w:tbl><w:tblPr><w:tblW w:w=\"0\" w:type=\"auto\"/><w:tblBorders>");
        for (String edge : new String[]{"top", "left", "bottom", "right", "insideH", "insideV"}) {
            xml.append("<w:").append(edge)
                    .append(" w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"auto\"/>");
        }
        xml.append("</w:tblBorders></w:tblPr><w:tblGrid>");
        for (int column = 0; column < columns; column++) {
            xml.append("<w:gridCol w:w=\"").append(columnWidth).append("\"/>");
        }
        xml.append("</w:tblGrid>");
        for (List<TableCell> row : rows) {
            xml.append("<w:tr>");
            for (int column = 0; column < columns; column++) {
                xml.append("<w:tc><w:tcPr><w:tcW w:w=\"").append(columnWidth)
                        .append("\" w:type=\"dxa\"/></w:tcPr>");
                TableCell cell = column < row.size() ? row.get(column) : new TableCell();
                if (cell.blocks.isEmpty()) xml.append("<w:p/>");
                for (Block block : cell.blocks) {
                    if (block.isImage()) {
                        appendDocxImage(xml, block, relationshipIds.get(block.image), ++imageIndex);
                    } else {
                        for (String line : block.text.split("\n", -1)) {
                            xml.append("<w:p><w:r><w:t xml:space=\"preserve\">")
                                    .append(escapeXml(line)).append("</w:t></w:r></w:p>");
                        }
                    }
                }
                xml.append("</w:tc>");
            }
            xml.append("</w:tr>");
        }
        xml.append("</w:tbl>");
        return imageIndex;
    }

    private static String renderDocxStyles() {
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>")
                .append("<w:styles xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">")
                .append("<w:style w:type=\"paragraph\" w:default=\"1\" w:styleId=\"Normal\">")
                .append("<w:name w:val=\"Normal\"/></w:style>");
        for (int level = 1; level <= 6; level++) {
            int size = Math.max(22, 32 - (level - 1) * 2);
            xml.append("<w:style w:type=\"paragraph\" w:styleId=\"Heading").append(level).append("\">")
                    .append("<w:name w:val=\"heading ").append(level).append("\"/>")
                    .append("<w:basedOn w:val=\"Normal\"/><w:next w:val=\"Normal\"/><w:qFormat/>")
                    .append("<w:pPr><w:keepNext/><w:spacing w:before=\"240\" w:after=\"120\"/></w:pPr>")
                    .append("<w:rPr><w:b/><w:sz w:val=\"").append(size).append("\"/></w:rPr>")
                    .append("</w:style>");
        }
        return xml.append("</w:styles>").toString();
    }

    private static void writeEpub(List<Block> blocks, String title, OutputStream output) throws IOException {
        ZipOutputStream zip = new ZipOutputStream(output, StandardCharsets.UTF_8);
        byte[] mimetype = "application/epub+zip".getBytes(StandardCharsets.US_ASCII);
        ZipEntry typeEntry = new ZipEntry("mimetype");
        typeEntry.setMethod(ZipEntry.STORED);
        typeEntry.setSize(mimetype.length);
        typeEntry.setCompressedSize(mimetype.length);
        CRC32 crc = new CRC32();
        crc.update(mimetype);
        typeEntry.setCrc(crc.getValue());
        zip.putNextEntry(typeEntry);
        zip.write(mimetype);
        zip.closeEntry();

        put(zip, "META-INF/container.xml",
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                        + "<container version=\"1.0\" xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">"
                        + "<rootfiles><rootfile full-path=\"OEBPS/book.opf\" media-type=\"application/oebps-package+xml\"/>"
                        + "</rootfiles></container>");
        List<ImageAsset> images = collectImages(blocks);
        put(zip, "OEBPS/content.xhtml", renderXhtml(blocks, title));
        for (ImageAsset image : images) {
            zip.putNextEntry(new ZipEntry("OEBPS/images/" + image.fileName()));
            zip.write(image.bytes);
            zip.closeEntry();
        }
        put(zip, "OEBPS/nav.xhtml",
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                        + "<html xmlns=\"http://www.w3.org/1999/xhtml\" xmlns:epub=\"http://www.idpf.org/2007/ops\"><head><title>Contents</title></head>"
                        + "<body><nav epub:type=\"toc\" id=\"toc\"><h1>Contents</h1><ol><li><a href=\"content.xhtml\">"
                        + escapeHtml(title) + "</a></li></ol></nav></body></html>");
        put(zip, "OEBPS/book.opf",
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                        + "<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"3.0\" unique-identifier=\"bookid\">"
                        + "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:dcterms=\"http://purl.org/dc/terms/\">"
                        + "<dc:identifier id=\"bookid\">urn:uuid:"
                        + java.util.UUID.randomUUID() + "</dc:identifier><dc:title>" + escapeXml(title)
                        + "</dc:title><dc:language>en</dc:language><meta property=\"dcterms:modified\">"
                        + java.time.format.DateTimeFormatter.ISO_INSTANT.format(java.time.Instant.now())
                        + "</meta></metadata><manifest>"
                        + "<item id=\"content\" href=\"content.xhtml\" media-type=\"application/xhtml+xml\"/>"
                        + "<item id=\"nav\" href=\"nav.xhtml\" media-type=\"application/xhtml+xml\" properties=\"nav\"/>"
                        + renderEpubImageManifest(images)
                        + "</manifest><spine><itemref idref=\"content\"/></spine></package>");
        zip.finish();
        zip.flush();
    }

    private static void put(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    private static String renderXhtml(List<Block> blocks, String title) {
        StringBuilder result = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .append("<html xmlns=\"http://www.w3.org/1999/xhtml\" lang=\"en\"><head><meta charset=\"utf-8\"/><title>")
                .append(escapeHtml(title)).append("</title></head><body>");
        for (Block block : blocks) {
            if (block.isImage()) {
                result.append("<p><img src=\"images/").append(escapeHtml(block.image.fileName()))
                        .append("\" alt=\"").append(escapeHtml(block.imageAlt)).append("\" /></p>");
            } else if (block.isTable()) appendHtmlTable(result, block.tableRows, true);
            else if (block.level > 0) result.append("<h").append(block.level).append('>')
                    .append(escapeHtml(block.text)).append("</h").append(block.level).append('>');
            else result.append("<p>").append(escapeHtml(block.text)).append("</p>");
        }
        return result.append("</body></html>").toString();
    }

    private static String renderEpubImageManifest(List<ImageAsset> images) {
        StringBuilder manifest = new StringBuilder();
        for (ImageAsset image : images) {
            manifest.append("<item id=\"").append(image.id).append("\" href=\"images/")
                    .append(escapeXml(image.fileName())).append("\" media-type=\"")
                    .append(escapeXml(image.mimeType)).append("\"/>");
        }
        return manifest.toString();
    }

    private static List<ImageAsset> collectImages(List<Block> blocks) {
        Map<String, ImageAsset> images = new LinkedHashMap<>();
        for (Block block : blocks) {
            if (block.isImage()) images.put(block.image.id, block.image);
            if (block.isTable()) {
                for (List<TableCell> row : block.tableRows) {
                    for (TableCell cell : row) {
                        for (Block content : cell.blocks) {
                            if (content.isImage()) images.put(content.image.id, content.image);
                        }
                    }
                }
            }
        }
        return new ArrayList<>(images.values());
    }

    private static void appendHtmlTable(
            StringBuilder result, List<List<TableCell>> rows, boolean epub) {
        result.append("<table><tbody>");
        for (List<TableCell> row : rows) {
            result.append("<tr>");
            for (TableCell cell : row) {
                result.append("<td>");
                for (Block block : cell.blocks) {
                    if (block.isImage()) {
                        String source = epub ? "images/" + block.image.fileName()
                                : imageDataUri(block.image);
                        result.append("<img src=\"").append(escapeHtml(source)).append("\" alt=\"")
                                .append(escapeHtml(block.imageAlt)).append("\" />");
                    } else {
                        result.append(escapeHtml(block.text).replace("\n", "<br/>"));
                    }
                }
                result.append("</td>");
            }
            result.append("</tr>");
        }
        result.append("</tbody></table>");
    }

    private static void appendHtmlImage(StringBuilder result, Block block, String source) {
        result.append("<p><img src=\"").append(escapeHtml(source)).append("\" alt=\"")
                .append(escapeHtml(block.imageAlt)).append("\" /></p>");
    }

    private static String imageDataUri(ImageAsset image) {
        return "data:" + image.mimeType + ";base64,"
                + Base64.encodeToString(image.bytes, Base64.NO_WRAP);
    }

    private static String escapeHtml(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private static String escapeXml(String text) {
        return escapeHtml(text);
    }

    private static final class Block {
        final int level;
        final String text;
        final List<List<TableCell>> tableRows;
        final ImageAsset image;
        final String imageAlt;
        final long imageWidth;
        final long imageHeight;

        Block(int level, String text) {
            this.level = level;
            this.text = text;
            this.tableRows = null;
            this.image = null;
            this.imageAlt = "";
            this.imageWidth = 0;
            this.imageHeight = 0;
        }

        private Block(List<List<TableCell>> tableRows) {
            this.level = 0;
            this.text = "";
            this.tableRows = tableRows;
            this.image = null;
            this.imageAlt = "";
            this.imageWidth = 0;
            this.imageHeight = 0;
        }

        private Block(ImageAsset image, String imageAlt, long width, long height) {
            this.level = 0;
            this.text = "";
            this.tableRows = null;
            this.image = image;
            this.imageAlt = imageAlt == null ? "" : imageAlt;
            this.imageWidth = width;
            this.imageHeight = height;
        }

        static Block table(List<List<TableCell>> rows) {
            return new Block(rows);
        }

        static Block image(ImageAsset image, String alt, long width, long height) {
            return new Block(image, alt, width, height);
        }

        boolean isTable() {
            return tableRows != null;
        }

        boolean isImage() {
            return image != null;
        }
    }

    private static final class TableCell {
        final List<Block> blocks = new ArrayList<>();

        void appendText(String text) {
            if (!blocks.isEmpty() && !blocks.get(blocks.size() - 1).isImage()) {
                int last = blocks.size() - 1;
                blocks.set(last, new Block(0, blocks.get(last).text + "\n" + text));
            } else {
                blocks.add(new Block(0, text));
            }
        }

        String plainText() {
            StringBuilder text = new StringBuilder();
            for (Block block : blocks) {
                if (text.length() > 0) text.append('\n');
                text.append(block.isImage()
                        ? "[Image: " + (block.imageAlt.isEmpty() ? "embedded image" : block.imageAlt) + "]"
                        : block.text);
            }
            return text.toString();
        }

        String markdownText() {
            StringBuilder text = new StringBuilder();
            for (Block block : blocks) {
                if (text.length() > 0) text.append('\n');
                if (block.isImage()) {
                    text.append("![").append(block.imageAlt.replace("]", "\\]")).append("](")
                            .append(imageDataUri(block.image)).append(')');
                } else {
                    text.append(block.text);
                }
            }
            return text.toString();
        }
    }

    private static final class TableCellLayout {
        final List<TableCellPart> parts = new ArrayList<>();
        int height;

        void recycleImages() {
            for (TableCellPart part : parts) {
                if (part.bitmap != null && !part.bitmap.isRecycled()) part.bitmap.recycle();
            }
        }
    }

    private static final class TableCellPart {
        final StaticLayout layout;
        final Bitmap bitmap;
        final float top;
        final float width;
        final float height;

        TableCellPart(StaticLayout layout, float top) {
            this.layout = layout;
            this.bitmap = null;
            this.top = top;
            this.width = 0;
            this.height = layout.getHeight();
        }

        TableCellPart(Bitmap bitmap, float top, float width, float height) {
            this.layout = null;
            this.bitmap = bitmap;
            this.top = top;
            this.width = width;
            this.height = height;
        }
    }

    private static final class ImageAsset {
        final String id;
        final String extension;
        final String mimeType;
        final byte[] bytes;

        ImageAsset(String id, String extension, String mimeType, byte[] bytes) {
            this.id = id;
            this.extension = extension;
            this.mimeType = mimeType;
            this.bytes = bytes;
        }

        String fileName() {
            return id + "." + extension;
        }
    }
}
