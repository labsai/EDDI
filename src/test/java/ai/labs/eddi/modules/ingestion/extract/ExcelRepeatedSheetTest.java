/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * files-import-attachments-1: a workbook index may name many sheets that all
 * point at one worksheet part, and a part of empty rows never reaches the row
 * or character caps. The upload probe's time budget must bound it.
 */
@DisplayName("ExcelTextExtractor — repeated sheet parts and the time budget")
class ExcelRepeatedSheetTest {

    private final ExcelTextExtractor extractor = new ExcelTextExtractor();

    private static byte[] workbook(int sheetNames, String sheetXml) {
        var sheets = new StringBuilder();
        for (int i = 1; i <= sheetNames; i++) {
            sheets.append("<sheet name=\"S").append(i).append("\" sheetId=\"").append(i).append("\" r:id=\"rId1\"/>");
        }
        Map<String, String> parts = new LinkedHashMap<>();
        parts.put("xl/workbook.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" "
                + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\"><sheets>" + sheets + "</sheets></workbook>");
        parts.put("xl/_rels/workbook.xml.rels", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" "
                + "Target=\"worksheets/sheet1.xml\"/></Relationships>");
        parts.put("xl/worksheets/sheet1.xml", sheetXml);
        return OfficeFixtures.zip(parts);
    }

    private static String sheet(String sheetData) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">"
                + "<sheetData>" + sheetData + "</sheetData></worksheet>";
    }

    @Test
    @DisplayName("500 sheet names pointing at one part: the part is read once, under its first name")
    void eachPartIsReadOnce() {
        byte[] file = workbook(500, sheet("<row r=\"1\"><c r=\"A1\" t=\"inlineStr\"><is><t>only once</t></is></c></row>"));

        String markdown = extractor.extract(file, ExtractionLimits.defaults());

        assertEquals(1, markdown.split("only once", -1).length - 1, markdown.length() > 300 ? markdown.substring(0, 300) : markdown);
        assertTrue(markdown.contains("## S1"), markdown);
    }

    @Test
    @DisplayName("a sheet of empty rows is stopped by the time budget, not parsed to its end")
    void emptyRowsHitTheDeadline() {
        byte[] file = workbook(1, sheet("<row/>".repeat(200_000)));
        var limits = ExtractionLimits.defaults().withMaxDuration(Duration.ofNanos(1));

        var refused = assertThrows(UnreadableDocumentException.class, () -> extractor.extract(file, limits));

        assertTrue(refused.getMessage().contains("too long"), refused.getMessage());
    }

    @Test
    @DisplayName("a sheet past its row cap is still read to its end, and the time budget stops that too")
    void rowsPastTheCapHitTheDeadline() {
        // Two kept rows fill the sheet; the 200,000 after them are skipped unkept, as
        // the autoFilter that follows the data is still looked for.
        String kept = "<row><c t=\"inlineStr\"><is><t>kept</t></is></c></row>";
        byte[] file = workbook(1, sheet(kept.repeat(2) + "<row/>".repeat(200_000)));
        var limits = new ExtractionLimits(200_000, 500, 2, 64, 64L * 1024 * 1024, Duration.ofNanos(1));

        var refused = assertThrows(UnreadableDocumentException.class, () -> extractor.extract(file, limits));

        assertTrue(refused.getMessage().contains("too long"), refused.getMessage());
    }

    @Test
    @DisplayName("the time budget is checked between worksheets, not only inside one")
    void deadlineIsCheckedBetweenSheets() {
        // Far below the per-sheet event check: no sheet alone would ever reach it. The
        // check also stops an interrupted thread, which a small file always meets: the
        // clock may not move at all while such a file is read.
        byte[] file = workbook(3, sheet("<row r=\"1\"><c r=\"A1\" t=\"inlineStr\"><is><t>x</t></is></c></row>"));
        Thread.currentThread().interrupt();
        try {
            var refused = assertThrows(UnreadableDocumentException.class, () -> extractor.extract(file, ExtractionLimits.defaults()));

            assertTrue(refused.getMessage().contains("too long"), refused.getMessage());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    @DisplayName("a hidden sheet name does not use up its part: the first visible name lists it")
    void hiddenNameDoesNotClaimThePart() {
        String rels = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" "
                + "Target=\"worksheets/sheet1.xml\"/></Relationships>";
        Map<String, String> parts = new LinkedHashMap<>();
        parts.put("xl/workbook.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" "
                + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\"><sheets>"
                + "<sheet name=\"Tucked\" sheetId=\"1\" state=\"hidden\" r:id=\"rId1\"/>"
                + "<sheet name=\"Shown\" sheetId=\"2\" r:id=\"rId1\"/>"
                + "<sheet name=\"Again\" sheetId=\"3\" r:id=\"rId1\"/></sheets></workbook>");
        parts.put("xl/_rels/workbook.xml.rels", rels);
        parts.put("xl/worksheets/sheet1.xml", sheet("<row r=\"1\"><c r=\"A1\" t=\"inlineStr\"><is><t>only once</t></is></c></row>"));

        String markdown = extractor.extract(OfficeFixtures.zip(parts), ExtractionLimits.defaults());

        assertTrue(markdown.contains("## Shown"), markdown);
        assertEquals(1, markdown.split("only once", -1).length - 1, markdown);
    }
}
