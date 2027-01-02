/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import com.sun.management.ThreadMXBean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Office files written to keep the parser busy: a small archive whose parts
 * state far more about markup compatibility than any application does, or one
 * that is merely long. Each used to run for as long as its author liked, since
 * only the unpacked size was bounded.
 */
@DisplayName("Office files written to be slow")
@Timeout(60)
class OfficeHostileFileTest {

    private static final String W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    private static final String P = "http://schemas.openxmlformats.org/presentationml/2006/main";
    private static final String S = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
    private static final String MC = "http://schemas.openxmlformats.org/markup-compatibility/2006";

    private static final DocumentExtractors EXTRACTORS = new DocumentExtractors(
            List.of(new WordTextExtractor(), new ExcelTextExtractor(), new PowerPointTextExtractor()));

    /** A document around {@code body}, in the format {@code mime} names. */
    private static byte[] file(String mime, String body) {
        Map<String, String> parts = new LinkedHashMap<>();
        switch (mime) {
            case OpenXmlPackage.WORD_MIME -> parts.put("word/document.xml", root("w:document", "w", W, body));
            case OpenXmlPackage.POWERPOINT_MIME -> parts.put("ppt/slides/slide1.xml", root("p:sld", "p", P, body));
            default -> {
                parts.put("xl/workbook.xml", root("x:workbook", "x", S, ""));
                parts.put("xl/worksheets/sheet1.xml", root("x:worksheet", "x", S, body));
            }
        }
        return OfficeFixtures.zip(parts);
    }

    private static String root(String name, String prefix, String namespace, String body) {
        return "<" + name + " xmlns:" + prefix + "=\"" + namespace + "\" xmlns:mc=\"" + MC + "\">" + body + "</" + name + ">";
    }

    private static ExtractionLimits within(Duration duration) {
        return ExtractionLimits.defaults().withMaxDuration(duration);
    }

    private static String refusal(byte[] file, String mime, ExtractionLimits limits) {
        return assertThrows(UnreadableDocumentException.class, () -> EXTRACTORS.extract(file, mime, limits)).getMessage();
    }

    @Test
    @DisplayName("the 246 KB .docx that held a thread for 35 seconds is refused as damaged at once")
    void slowDocx() throws IOException {
        byte[] slow;
        try (InputStream in = getClass().getResourceAsStream("/fixtures/ingestion/slow.docx")) {
            slow = in.readAllBytes();
        }
        long start = System.nanoTime();

        String refusal = refusal(slow, OpenXmlPackage.WORD_MIME, ExtractionLimits.defaults());

        assertTrue(refusal.contains("damaged"), refusal);
        assertTrue(Duration.ofNanos(System.nanoTime() - start).toSeconds() < 10, "in less than the upload's limit");
    }

    @ParameterizedTest
    @ValueSource(strings = {OpenXmlPackage.WORD_MIME, OpenXmlPackage.POWERPOINT_MIME, OpenXmlPackage.EXCEL_MIME})
    @DisplayName("an element that lists more names, or a part that declares more namespaces, than the cap is refused in every format")
    void overTheCaps(String mime) {
        String words = "q ".repeat(MarkupCompatibilityReader.MAX_WORDS + 1);
        assertTrue(refusal(file(mime, "<b mc:Ignorable=\"" + words + "\"/>"), mime, ExtractionLimits.defaults()).contains("damaged"));
        assertTrue(refusal(file(mime, "<b mc:ProcessContent=\"" + words + "\"/>"), mime, ExtractionLimits.defaults()).contains("damaged"));
        assertTrue(refusal(file(mime, "<mc:AlternateContent><mc:Choice Requires=\"" + words + "\"/></mc:AlternateContent>"), mime,
                ExtractionLimits.defaults()).contains("damaged"));

        StringBuilder nested = new StringBuilder();
        int levels = MarkupCompatibilityReader.MAX_DECLARATIONS / 100 + 1;
        for (int level = 0; level < levels; level++) {
            nested.append("<a");
            for (int i = 0; i < 100; i++) {
                nested.append(" xmlns:p").append(level).append('_').append(i).append("=\"x\"");
            }
            nested.append('>');
        }
        nested.append("</a>".repeat(levels));
        assertTrue(refusal(file(mime, nested.toString()), mime, ExtractionLimits.defaults()).contains("damaged"));
        // Inside something that is left out, the parser counts them all the same.
        assertTrue(refusal(file(mime, "<mc:Fallback>" + nested + "</mc:Fallback>"), mime, ExtractionLimits.defaults()).contains("damaged"));
    }

    @Test
    @DisplayName("as many declarations one after the other, as some generators write, are read")
    void declarationsOutOfScopeDoNotCount() {
        String paragraph = "<w:p xmlns:a=\"a\" xmlns:b=\"b\" mc:Ignorable=\"a b\"><w:r><w:t>word</w:t></w:r></w:p>";
        String text = EXTRACTORS.extract(file(OpenXmlPackage.WORD_MIME, paragraph.repeat(MarkupCompatibilityReader.MAX_DECLARATIONS)),
                OpenXmlPackage.WORD_MIME, ExtractionLimits.defaults());
        assertEquals(MarkupCompatibilityReader.MAX_DECLARATIONS, text.split("word", -1).length - 1);
    }

    @ParameterizedTest
    @ValueSource(strings = {OpenXmlPackage.WORD_MIME, OpenXmlPackage.POWERPOINT_MIME, OpenXmlPackage.EXCEL_MIME})
    @DisplayName("a file that is merely long stops at its time limit in every format")
    void longFilesStopInTime(String mime) {
        byte[] file = file(mime, "<b/>".repeat(5_000_000));

        String refusal = refusal(file, mime, within(Duration.ofMillis(60)));

        assertTrue(refusal.contains("took too long"), refusal);
    }

    @Test
    @DisplayName("the parser is stopped inside one event too, when it asks for more of the part")
    void oneLongEventStopsInTime() {
        byte[] part = ("<a><!--" + "x".repeat(100_000) + "--></a>").getBytes(StandardCharsets.UTF_8);

        var error = assertThrows(UnreadableDocumentException.class, () -> {
            try (var reader = OpenXmlPackage.readerFor(part, ExtractionBudget.after(Duration.ZERO, "file"))) {
                reader.reader().next();
            }
        });

        assertTrue(error.getMessage().contains("took too long"), error.getMessage());
    }

    @Test
    @DisplayName("one element with a million declarations is refused at once")
    void oneElementOfAMillionDeclarations() {
        StringBuilder element = new StringBuilder("<b");
        for (int i = 0; i < 1_000_000; i++) {
            element.append(" xmlns:n").append(i).append("=\"x\"");
        }
        byte[] file = file(OpenXmlPackage.WORD_MIME, element.append("/>").toString());

        long start = System.nanoTime();
        refusal(file, OpenXmlPackage.WORD_MIME, within(Duration.ofSeconds(5)));

        assertTrue(Duration.ofNanos(System.nanoTime() - start).toSeconds() < 10);
    }

    /** What reading the file allocated, whether it was read or refused. */
    private static long allocatedBy(Runnable read) {
        ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        long before = threads.getCurrentThreadAllocatedBytes();
        read.run();
        return threads.getCurrentThreadAllocatedBytes() - before;
    }

    private static byte[] fixture(String name) {
        try (InputStream in = OfficeHostileFileTest.class.getResourceAsStream("/fixtures/ingestion/" + name)) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static final long MB = 1024L * 1024;

    @Test
    @DisplayName("the 2 KB .docx that took 5 GB: names of a prefix bound to a 500,000-character address, on 40 levels")
    void longNamespaceTimesManyNames() {
        byte[] file = fixture("pc40.docx");
        long allocated = allocatedBy(
                () -> assertThrows(UnreadableDocumentException.class, () -> new WordTextExtractor().extract(file, ExtractionLimits.defaults())));
        assertTrue(allocated < 64 * MB, allocated + " bytes allocated");
    }

    @ParameterizedTest
    @ValueSource(strings = {"_rels/.rels", "word/document.xml", "word/styles.xml", "word/_rels/document.xml.rels"})
    @DisplayName("a long address, prefix or name is refused in whichever part it stands")
    void longNames(String where) {
        String uri = " xmlns:a=\"" + "u".repeat(MarkupCompatibilityReader.MAX_NAME + 1) + "\"";
        String prefix = " xmlns:" + "p".repeat(MarkupCompatibilityReader.MAX_NAME + 1) + "=\"u\"";
        String name = " xmlns:mc=\"" + MC + "\" xmlns:a=\"u\" mc:ProcessContent=\"a:" + "n".repeat(MarkupCompatibilityReader.MAX_NAME) + "\"";
        for (String attributes : List.of(uri, prefix, name)) {
            Map<String, String> parts = new LinkedHashMap<>();
            parts.put("_rels/.rels", "<Relationships/>");
            parts.put("word/document.xml", root("w:document", "w", W, ""));
            parts.put(where, "<x" + attributes + "/>");
            assertThrows(UnreadableDocumentException.class,
                    () -> new WordTextExtractor().extract(OfficeFixtures.zip(parts), ExtractionLimits.defaults()), where);
        }
    }

    private static String relationships(String type, String target, int count) {
        StringBuilder xml = new StringBuilder("<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">");
        for (int i = 0; i < count; i++) {
            xml.append("<Relationship Id=\"r").append(i)
                    .append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/").append(type).append("\" Target=\"")
                    .append(target).append(count == 1 ? "" : String.valueOf(i)).append("\"/>");
        }
        return xml.append("</Relationships>").toString();
    }

    @Test
    @DisplayName("a long folder times 20,000 relationships is refused: each target would be held with its whole path")
    void longFolderTimesManyRelationships() {
        String folder = "p".repeat(65_000);
        byte[] file = OfficeFixtures.zip(Map.of("_rels/.rels", relationships("officeDocument", folder + "/d.xml", 1),
                folder + "/d.xml", root("w:document", "w", W, ""), folder + "/_rels/d.xml.rels", relationships("hyperlink", "t", 20_000)));
        long allocated = allocatedBy(
                () -> assertThrows(UnreadableDocumentException.class, () -> new WordTextExtractor().extract(file, ExtractionLimits.defaults())));
        assertTrue(allocated < 64 * MB, allocated + " bytes allocated");
    }

    @Test
    @DisplayName("relationships in all the sheets of a workbook are bounded together, not only in each")
    void manyRelationshipsInManySheets() {
        int sheets = 10;
        String folder = "p".repeat(900);
        Map<String, String> parts = new LinkedHashMap<>();
        StringBuilder index = new StringBuilder("<workbook xmlns=\"" + S
                + "\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\"><sheets>");
        String tables = relationships("table", "t", 20_000);
        for (int i = 0; i < sheets; i++) {
            index.append("<sheet name=\"s").append(i).append("\" r:id=\"r").append(i).append("\"/>");
            parts.put(folder + "/s" + i, "<worksheet xmlns=\"" + S + "\"/>");
            parts.put(folder + "/_rels/s" + i + ".rels", tables);
        }
        parts.put("_rels/.rels", relationships("officeDocument", folder + "/w.xml", 1));
        parts.put(folder + "/w.xml", index.append("</sheets></workbook>").toString());
        parts.put(folder + "/_rels/w.xml.rels", relationships("worksheet", "s", sheets));
        byte[] file = OfficeFixtures.zip(parts);

        long start = System.nanoTime();
        String[] refusal = new String[1];
        long allocated = allocatedBy(() -> refusal[0] = assertThrows(UnreadableDocumentException.class,
                () -> new ExcelTextExtractor().extract(file, ExtractionLimits.defaults())).getMessage());

        assertTrue(refusal[0].contains("too much memory"), refusal[0]);
        assertTrue(allocated < 1024 * MB, allocated + " bytes allocated");
        assertTrue(Duration.ofNanos(System.nanoTime() - start).toSeconds() < 30);
    }

    @Test
    @DisplayName("one tag of many megabytes is refused, in any encoding, before the parser holds it")
    void oneHugeTag() {
        String value = "x".repeat(500_000);
        StringBuilder tag = new StringBuilder("<w:p");
        for (int i = 0; i < 60; i++) {
            tag.append(" a").append(i).append("=\"").append(value).append('"');
        }
        byte[] file = file(OpenXmlPackage.WORD_MIME, tag.append("/>").toString());
        String[] refusal = new String[1];
        long allocated = allocatedBy(() -> refusal[0] = assertThrows(UnreadableDocumentException.class,
                () -> new WordTextExtractor().extract(file, ExtractionLimits.defaults())).getMessage());
        assertTrue(refusal[0].contains("one element"), refusal[0]);
        assertTrue(allocated < 300 * MB, allocated + " bytes allocated");
    }

    @Test
    @DisplayName("a file over a limit in its styles is refused: read without them, it would show the text they hide")
    void stylesOverTheCapDoNotShowHiddenText() {
        var limits = ExtractionLimits.defaults().withVisibleTextOnly(true);
        assertEquals("visible", new WordTextExtractor().extract(fixture("hid1.docx"), limits).strip());
        assertThrows(UnreadableDocumentException.class, () -> new WordTextExtractor().extract(fixture("hid300.docx"), limits));
    }

    @Test
    @DisplayName("the limit of a paragraph never cuts a character in two")
    void paragraphLimitKeepsWholeCharacters() {
        String run = "<w:r><w:t xml:space=\"preserve\">%s</w:t></w:r>";
        byte[] file = file(OpenXmlPackage.WORD_MIME, "<w:body><w:p>" + run.formatted("a" + " ".repeat(MarkupCompatibilityReader.MAX_TEXT - 2))
                + run.formatted("\uD83D\uDE00") + "</w:p></w:body>");

        assertEquals("a", new WordTextExtractor().extract(file, ExtractionLimits.defaults()).strip());
    }

    @Test
    @DisplayName("styles that cannot be read hide nothing, so the whole file is refused when hidden text must stay out")
    void unreadableStyles() {
        String word = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
        String document = "<w:document xmlns:w=\"" + word + "\"><w:body><w:p><w:r><w:t>visible</w:t></w:r><w:r><w:rPr><w:rStyle w:val=\"H\"/></w:rPr>"
                + "<w:t> HIDDEN</w:t></w:r></w:p></w:body></w:document>";
        String styles = "<w:styles xmlns:w=\"" + word + "\"><w:style w:type=\"character\" w:styleId=\"H\"><w:rPr><w:vanish/></w:rPr></w:style>";
        String relationships = "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"a\" "
                + "Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"%s\"/>";
        String named = relationships.formatted("styles.xml");
        ExtractionLimits all = ExtractionLimits.defaults().withVisibleTextOnly(false);
        ExtractionLimits visible = all.withVisibleTextOnly(true);
        var extractor = new WordTextExtractor();

        Map<String, String> good = Map.of("word/document.xml", document, "word/styles.xml", styles + "</w:styles>", "word/_rels/document.xml.rels",
                named + "</Relationships>");
        assertEquals("visible", extractor.extract(OfficeFixtures.zip(good), visible).strip());

        Map<String, String> changes = Map.of("word/styles.xml", styles + "</w:style>", "word/_rels/document.xml.rels", named + "</Relationship>");
        for (Map.Entry<String, String> damaged : changes.entrySet()) {
            Map<String, String> parts = new HashMap<>(good);
            parts.put(damaged.getKey(), damaged.getValue());
            refusedOnlyWhenHiding(extractor, parts, visible, all);
        }
        Map<String, String> elsewhere = new HashMap<>(good);
        elsewhere.put("word/_rels/document.xml.rels", relationships.formatted("nope.xml") + "</Relationships>");
        refusedOnlyWhenHiding(extractor, elsewhere, visible, all);
    }

    private static void refusedOnlyWhenHiding(WordTextExtractor extractor, Map<String, String> parts, ExtractionLimits visible,
                                              ExtractionLimits all) {
        byte[] file = OfficeFixtures.zip(parts);
        var refusal = assertThrows(UnreadableDocumentException.class, () -> extractor.extract(file, visible));
        assertTrue(refusal.getMessage().contains("hidden"), refusal.getMessage());
        assertEquals("visible HIDDEN", extractor.extract(file, all).strip());
    }

    @Test
    @DisplayName("the largest ordinary files the unpacked limit admits are read within the allocation limit")
    void largeOrdinaryFilesAreRead() {
        StringBuilder strings = new StringBuilder("<sst xmlns=\"" + S + "\">");
        StringBuilder rows = new StringBuilder("<worksheet xmlns=\"" + S + "\"><sheetData>");
        for (int i = 0; i < 700_000; i++) {
            strings.append("<si><t>Value number ").append(i).append("</t></si>");
        }
        for (int i = 0; i < 400_000; i++) {
            rows.append("<row r=\"").append(i + 1).append("\"><c r=\"A").append(i + 1).append("\" t=\"s\"><v>").append(i).append("</v></c></row>");
        }
        byte[] file = OfficeFixtures.zip(Map.of("xl/workbook.xml", "<workbook xmlns=\"" + S + "\"/>",
                "xl/sharedStrings.xml", strings.append("</sst>").toString(),
                "xl/worksheets/sheet1.xml", rows.append("</sheetData></worksheet>").toString()));
        long limit = ExtractionBudget.BASE_ALLOCATION + ExtractionBudget.ALLOCATION_PER_BYTE * 50 * MB;
        long allocated = allocatedBy(
                () -> assertTrue(new ExcelTextExtractor().extract(file, ExtractionLimits.defaults()).contains("Value number 4999")));
        assertTrue(allocated < limit / 2, allocated + " bytes allocated");

        byte[] word = file(OpenXmlPackage.WORD_MIME,
                "<w:p><w:pPr><w:pStyle w:val=\"Normal\"/></w:pPr><w:r><w:rPr><w:vanish/></w:rPr><w:t>word</w:t></w:r></w:p>".repeat(600_000));
        allocated = allocatedBy(() -> assertEquals("", new WordTextExtractor().extract(word, ExtractionLimits.defaults())));
        assertTrue(allocated < limit / 2, allocated + " bytes allocated");
    }

    @Test
    @DisplayName("finding out which format an archive is keeps to the time as well")
    void sniffingStopsInTime() {
        byte[] file = OfficeFixtures.zip(Map.of("word/document.xml", "<b/>".repeat(5_000_000)));
        assertThrows(UnreadableDocumentException.class, () -> EXTRACTORS.resolveMimeType("a.docx", file, within(Duration.ofNanos(1))));
    }

    @Test
    @DisplayName("one text of tens of megabytes is not kept whole")
    void hugeTextIsCut() {
        byte[] file = file(OpenXmlPackage.WORD_MIME, "<w:p><w:r><w:t>" + "x".repeat(20_000_000) + "</w:t></w:r></w:p>");
        assertEquals(100_000, EXTRACTORS.extract(file, OpenXmlPackage.WORD_MIME, ExtractionLimits.defaults().withMaxCharacters(100_000)).length());
    }
}
