/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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
            try (var reader = OpenXmlPackage.readerFor(part, ExtractionDeadline.after(Duration.ZERO, "file"))) {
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
