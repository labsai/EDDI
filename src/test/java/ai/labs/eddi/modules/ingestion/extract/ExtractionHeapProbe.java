/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.HtmlToMarkdownConverter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Run in a child JVM with a small heap by {@link ExtractionHeapTest}: reads
 * files that each fill one of the limits of an extraction, one after the other,
 * and prints {@code OK} once all were read or refused.
 */
public final class ExtractionHeapProbe {

    private static final String W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    private static final String S = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";

    /** Just below what an archive may unpack to. */
    private static final int XML = 60_000_000;

    private ExtractionHeapProbe() {
    }

    /**
     * Writes the files; in the parent, as making them takes more than the child
     * has.
     */
    static void writeTo(Path dir) throws IOException {
        // One letter outside Latin-1 makes the JVM keep a whole string at two bytes a
        // character.
        String words = "\u0416" + "x".repeat(95);
        Files.write(dir.resolve("strings.xlsx"), workbook("<si><t>" + words + "</t></si>", ""));
        Files.write(dir.resolve("short-strings.xlsx"), workbook("<si><t>x</t></si>", ""));
        Files.write(dir.resolve("cells.xlsx"), workbook("", "<row>" + ("<c t=\"str\"><v>" + words + "</v></c>").repeat(64) + "</row>"));
        Files.write(dir.resolve("styles.docx"), OfficeFixtures.zip(Map.of("word/document.xml", "<w:document xmlns:w=\"" + W + "\"/>",
                "word/styles.xml", "<w:styles xmlns:w=\"" + W + "\">" + styles() + "</w:styles>")));
        Files.write(dir.resolve("one-text.docx"), document("<w:p><w:r><w:t>\u0416" + "x".repeat(XML) + "</w:t></w:r></w:p>"));
        StringBuilder tag = new StringBuilder("<w:p");
        for (int i = 0; i < 15; i++) {
            tag.append(" a").append(i).append("=\"").append("x".repeat(500_000)).append('"');
        }
        Files.write(dir.resolve("large-tags.docx"), document(tag.append("/>").toString().repeat(7)));
        Files.writeString(dir.resolve("tiny-elements.html"), "<p>x".repeat(6_000_000));
        Files.writeString(dir.resolve("just-within.html"), "<p>some text here".repeat(200_000));
        Files.write(dir.resolve("many-sheets.xlsx"), manySheets());
        Files.writeString(dir.resolve("plain.txt"), "\u0416" + "x".repeat(25_000_000));
    }

    public static void main(String[] args) throws IOException {
        var extractors = new DocumentExtractors(List.of(new WordTextExtractor(), new ExcelTextExtractor(), new PlainTextExtractor(),
                new HtmlDocumentExtractor(new HtmlToMarkdownConverter())));
        List<Path> files;
        try (Stream<Path> listed = Files.list(Path.of(args[0]))) {
            files = listed.sorted().toList();
        }
        for (Path file : files) {
            String name = file.getFileName().toString();
            byte[] content = Files.readAllBytes(file);
            // The type by its name: this is about the extractors, on this thread.
            String mimeType = name.endsWith(".xlsx")
                    ? OpenXmlPackage.EXCEL_MIME
                    : name.endsWith(".docx") ? OpenXmlPackage.WORD_MIME : name.endsWith(".html") ? "text/html" : "text/plain";
            try {
                extractors.extractorFor(mimeType).orElseThrow().extract(content, ExtractionLimits.defaults());
                System.out.println(name + ": read");
            } catch (UnreadableDocumentException e) {
                System.out.println(name + ": " + e.getMessage());
            }
        }
        System.out.println("OK files=" + files.size());
    }

    private static byte[] document(String body) {
        return OfficeFixtures.zip(Map.of("word/document.xml", "<w:document xmlns:w=\"" + W + "\">" + body + "</w:document>"));
    }

    /** An ordinary if large workbook: 500 sheets with two tables each. */
    private static byte[] manySheets() {
        String relationships = "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">";
        String type = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
        Map<String, String> parts = new LinkedHashMap<>();
        StringBuilder sheets = new StringBuilder();
        StringBuilder targets = new StringBuilder(relationships);
        for (int i = 1; i <= 500; i++) {
            sheets.append("<sheet name=\"Sheet ").append(i).append("\" r:id=\"rId").append(i).append("\"/>");
            targets.append("<Relationship Id=\"rId").append(i).append("\" Type=\"").append(type).append("/worksheet\" Target=\"worksheets/sheet")
                    .append(i).append(".xml\"/>");
            parts.put("xl/worksheets/sheet" + i + ".xml", "<worksheet xmlns=\"" + S + "\"><sheetData><row r=\"1\"><c r=\"A1\"><v>" + i
                    + "</v></c></row></sheetData></worksheet>");
            StringBuilder tables = new StringBuilder(relationships);
            for (int table = 1; table <= 2; table++) {
                String name = "table" + i + "_" + table + ".xml";
                tables.append("<Relationship Id=\"t").append(table).append("\" Type=\"").append(type).append("/table\" Target=\"../tables/")
                        .append(name).append("\"/>");
                parts.put("xl/tables/" + name, "<table xmlns=\"" + S + "\"/>");
            }
            parts.put("xl/worksheets/_rels/sheet" + i + ".xml.rels", tables + "</Relationships>");
        }
        parts.put("xl/workbook.xml", "<workbook xmlns=\"" + S + "\" xmlns:r=\"" + type + "\"><sheets>" + sheets + "</sheets></workbook>");
        parts.put("xl/_rels/workbook.xml.rels", targets + "</Relationships>");
        return OfficeFixtures.zip(parts);
    }

    private static byte[] workbook(String string, String row) {
        return OfficeFixtures.zip(Map.of("xl/workbook.xml", "<workbook xmlns=\"" + S + "\"/>",
                "xl/sharedStrings.xml", "<sst xmlns=\"" + S + "\">" + filled(string) + "</sst>",
                "xl/worksheets/sheet1.xml", "<worksheet xmlns=\"" + S + "\"><sheetData>" + filled(row) + "</sheetData></worksheet>"));
    }

    private static String filled(String element) {
        return element.isEmpty() ? "" : element.repeat(XML / element.length());
    }

    private static String styles() {
        StringBuilder styles = new StringBuilder();
        for (int i = 0; styles.length() < XML; i++) {
            styles.append("<w:style w:styleId=\"").append(i).append("\"/>");
        }
        return styles.toString();
    }
}
