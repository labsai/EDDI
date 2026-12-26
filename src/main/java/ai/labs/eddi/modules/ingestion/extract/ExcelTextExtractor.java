/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import jakarta.enterprise.context.ApplicationScoped;

import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Excel (.xlsx): each sheet as a Markdown table, headed by the sheet's name.
 *
 * <p>
 * A table is worth the trouble over a flat dump of values because retrieval
 * returns a passage without its surroundings: "Berlin | 412" carries its
 * meaning only while the header row is still attached to it.
 *
 * <p>
 * Dates and currency are stored as plain numbers with a display format applied
 * elsewhere in the file; this reads the stored number. A date therefore appears
 * as its serial (45000), which is honest about what the cell holds.
 */
@ApplicationScoped
public class ExcelTextExtractor implements DocumentTextExtractor {

    private static final String MIME = OpenXmlPackage.EXCEL_MIME;
    private static final String WORKBOOK = "xl/workbook.xml";
    private static final String WORKBOOK_RELS = OpenXmlPackage.relationshipsOf(WORKBOOK);
    private static final String SHARED_STRINGS = "xl/sharedStrings.xml";
    private static final Pattern SHEET_PART = Pattern.compile("xl/worksheets/sheet\\d{1,9}\\.xml");
    private static final Pattern SHEET_RELS_PART = Pattern.compile("xl/worksheets/_rels/sheet\\d{1,9}\\.xml\\.rels");
    private static final Pattern TABLE_PART = Pattern.compile("xl/tables/[^/]{1,200}\\.xml");
    private static final Pattern CELL_REFERENCE = Pattern.compile("([A-Z]{1,3})\\d{1,9}");

    @Override
    public boolean supports(String mimeType) {
        return MIME.equalsIgnoreCase(mimeType);
    }

    @Override
    public String extract(byte[] content, ExtractionLimits limits) {
        Instant deadline = Instant.now().plus(limits.maxDuration());
        // The table parts are only read for the filters they carry, which only
        // visibleTextOnly asks about; they are counted apart from the sheets.
        OpenXmlPackage archive = OpenXmlPackage.read(content, ExcelTextExtractor::isWanted,
                limits.visibleTextOnly() ? ExcelTextExtractor::isTableMetadata : OpenXmlPackage.NO_METADATA,
                new LinkedParts(limits, deadline), limits);
        String workbook = archive.mainPart(WORKBOOK);
        if (!archive.has(workbook)) {
            throw new UnreadableDocumentException("This file is not an Excel workbook (no xl/workbook.xml).");
        }

        String stringsPart = sharedStringsPart(archive, workbook);
        List<String> sharedStrings = archive.has(stringsPart) ? readSharedStrings(archive.part(stringsPart), deadline) : List.of();
        Map<String, String> sheets = sheetsInWorkbookOrder(archive, workbook, limits.visibleTextOnly(), true);

        StringBuilder markdown = new StringBuilder();
        int rendered = 0;
        // Each table part is read once per workbook, however many relationships name
        // it: a sheet's rels part can list one table thousands of times, and reading
        // it again for each would stream the same XML over and over.
        Map<String, int[]> rangeByTablePart = new HashMap<>();
        for (Map.Entry<String, String> sheet : sheets.entrySet()) {
            // Between worksheets too: readSheet counts its events per sheet, so a workbook
            // of many small ones would otherwise never meet the deadline.
            requireBefore(deadline);
            if (rendered >= limits.maxParts() || markdown.length() >= limits.maxCharacters()) {
                break;
            }
            List<int[]> tableFilters = limits.visibleTextOnly() ? tableFilterRanges(archive, sheet.getValue(), rangeByTablePart) : List.of();
            List<List<String>> rows = readSheet(archive.part(sheet.getValue()), sharedStrings, limits, tableFilters,
                    archive.metadataSkipped(), OpenXmlPackage.metadataCeiling(limits), deadline);
            rendered++;
            if (rows.isEmpty()) {
                continue;
            }
            markdown.append("## ").append(Extraction.normalize(sheet.getKey())).append("\n\n");
            MarkdownTable.append(markdown, rows, limits);
            markdown.append('\n');
        }
        return Extraction.capped(markdown.toString(), limits.maxCharacters());
    }

    private static boolean isWanted(String name) {
        return OpenXmlPackage.PACKAGE_RELATIONSHIPS.equalsIgnoreCase(name) || WORKBOOK.equalsIgnoreCase(name)
                || WORKBOOK_RELS.equalsIgnoreCase(name) || SHARED_STRINGS.equalsIgnoreCase(name) || SHEET_PART.matcher(name).matches();
    }

    /** The parts the workbook leads to, whatever they are called. */
    private record LinkedParts(ExtractionLimits limits, Instant deadline) implements OpenXmlPackage.Index {

        @Override
        public Set<String> pages(OpenXmlPackage archive) {
            requireBefore(deadline);
            Set<String> wanted = OpenXmlPackage.names(List.of(OpenXmlPackage.PACKAGE_RELATIONSHIPS));
            String workbook = archive.mainPart(WORKBOOK);
            if (workbook != null) {
                wanted.add(workbook);
                wanted.add(OpenXmlPackage.relationshipsOf(workbook));
                wanted.add(sharedStringsPart(archive, workbook));
                wanted.addAll(sheets(archive));
            }
            return wanted;
        }

        @Override
        public Set<String> metadata(OpenXmlPackage archive) {
            Set<String> wanted = OpenXmlPackage.names(List.of());
            if (limits.visibleTextOnly()) {
                for (String sheet : sheets(archive)) {
                    wanted.add(OpenXmlPackage.relationshipsOf(sheet));
                    wanted.addAll(tableParts(archive, sheet));
                }
            }
            return wanted;
        }

        private List<String> sheets(OpenXmlPackage archive) {
            String workbook = archive.mainPart(WORKBOOK);
            return archive.has(workbook)
                    ? sheetsInWorkbookOrder(archive, workbook, limits.visibleTextOnly(), false).values().stream().limit(limits.maxParts()).toList()
                    : List.of();
        }
    }

    /** The shared strings, at their usual name when no relationship names them. */
    private static String sharedStringsPart(OpenXmlPackage archive, String workbook) {
        String relationshipsPart = OpenXmlPackage.relationshipsOf(workbook);
        if (!archive.has(relationshipsPart)) {
            return SHARED_STRINGS;
        }
        try {
            return archive.relationships(relationshipsPart).stream()
                    .filter(relationship -> relationship.is("sharedStrings") && relationship.target() != null)
                    .map(OpenXmlPackage.Relationship::target).findFirst().orElse(SHARED_STRINGS);
        } catch (XMLStreamException e) {
            throw unreadableIndex(e);
        }
    }

    private static UnreadableDocumentException unreadableIndex(XMLStreamException e) {
        return new UnreadableDocumentException("This workbook's sheet index could not be read.", e);
    }

    private static boolean isTableMetadata(String name) {
        return SHEET_RELS_PART.matcher(name).matches() || TABLE_PART.matcher(name).matches();
    }

    /**
     * The row ranges of the filters of the sheet's tables. An Excel table keeps its
     * {@code autoFilter} in a table part of its own ({@code xl/tables/tableN.xml},
     * related to the sheet), not in the sheet: a row such a filter hides is marked
     * hidden in the sheet like any other, and only these ranges tell it apart from
     * one hidden by hand. A table without a filter contributes nothing.
     */
    static List<int[]> tableFilterRanges(OpenXmlPackage archive, String sheetPart, Map<String, int[]> rangeByTablePart) {
        List<int[]> ranges = new ArrayList<>();
        for (String tablePart : tableParts(archive, sheetPart)) {
            if (archive.has(tablePart)) {
                int[] range = rangeByTablePart.computeIfAbsent(tablePart, part -> tableFilterRange(archive.part(part)));
                if (range[0] > 0) {
                    ranges.add(range);
                }
            }
        }
        return ranges;
    }

    /** The parts of a sheet's tables, each once however often it is named. */
    private static Set<String> tableParts(OpenXmlPackage archive, String sheetPart) {
        String relationshipsPart = OpenXmlPackage.relationshipsOf(sheetPart);
        Set<String> tables = OpenXmlPackage.names(List.of());
        if (!archive.has(relationshipsPart)) {
            return tables;
        }
        try {
            for (OpenXmlPackage.Relationship relationship : archive.relationships(relationshipsPart)) {
                if (relationship.is("table") && relationship.target() != null) {
                    tables.add(relationship.target());
                }
            }
        } catch (XMLStreamException e) {
            throw new UnreadableDocumentException("A sheet's relationships in this workbook could not be read.", e);
        }
        return tables;
    }

    /**
     * The rows of a table part's {@code autoFilter}; {@code [-1, -1]} without one.
     */
    private static int[] tableFilterRange(byte[] tableXml) {
        try (OpenXmlPackage.Part reader = OpenXmlPackage.readerFor(tableXml)) {
            XMLStreamReader xml = reader.reader();
            while (xml.hasNext()) {
                if (xml.next() == XMLStreamConstants.START_ELEMENT && "autoFilter".equals(xml.getLocalName())) {
                    return rowRange(OpenXmlPackage.attribute(xml, "ref"));
                }
            }
        } catch (XMLStreamException e) {
            throw new UnreadableDocumentException("A table in this workbook could not be read.", e);
        }
        return new int[]{-1, -1};
    }

    /**
     * Sheet name to part name, in the order the workbook lists them — which is the
     * order the tabs appear in, and is unrelated to ZIP entry order or to the
     * numbers in the part names.
     * <p>
     * Each worksheet part is listed once, under the first name that points at it.
     * The index is the file's own claim: a crafted workbook named 500 sheets that
     * all pointed at one part of empty rows, which was then parsed 500 times
     * (files-import-attachments-1).
     *
     * @param readOnly
     *            leave out the listed sheets the archive does not hold (yet)
     */
    private static Map<String, String> sheetsInWorkbookOrder(OpenXmlPackage archive, String workbook, boolean visibleOnly,
                                                             boolean readOnly) {
        boolean indexed = archive.has(OpenXmlPackage.relationshipsOf(workbook));
        Map<String, String> byRelationshipId = indexed ? sheetsById(archive, OpenXmlPackage.relationshipsOf(workbook)) : Map.of();

        Map<String, String> sheets = new LinkedHashMap<>();
        Set<String> listedParts = OpenXmlPackage.names(List.of());
        boolean skippedHidden = false;
        try (OpenXmlPackage.Part reader = OpenXmlPackage.readerFor(archive.part(workbook))) {
            XMLStreamReader xml = reader.reader();
            while (xml.hasNext()) {
                if (xml.next() == XMLStreamConstants.START_ELEMENT && "sheet".equals(xml.getLocalName())) {
                    String name = OpenXmlPackage.attribute(xml, "name");
                    String part = byRelationshipId.get(OpenXmlPackage.relationshipId(xml));
                    // "hidden" is a sheet the author tucked away; "veryHidden" cannot even be
                    // unhidden from the Excel menu. Neither is something a reader sees.
                    String state = OpenXmlPackage.attribute(xml, "state");
                    boolean hiddenSheet = "hidden".equalsIgnoreCase(state) || "veryHidden".equalsIgnoreCase(state);
                    if (visibleOnly && hiddenSheet) {
                        skippedHidden = true;
                        continue;
                    }
                    if (name != null && part != null && (!readOnly || archive.has(part)) && !sheets.containsKey(name) && listedParts.add(part)) {
                        sheets.put(name, part);
                    }
                }
            }
        } catch (XMLStreamException e) {
            throw unreadableIndex(e);
        }

        if (sheets.isEmpty() && skippedHidden) {
            throw new UnreadableDocumentException("This workbook has only hidden sheets, so there is no visible content to ingest. "
                    + "Unhide a sheet, or set visibleTextOnly to false on the ingestion source to read hidden ones too.");
        }
        if (sheets.isEmpty() && !indexed) {
            // Some generators write no relationships. Part order is then the only
            // ordering available, and the numbers in the names are better than nothing.
            archive.parts().keySet().stream()
                    .filter(name -> SHEET_PART.matcher(name).matches())
                    .sorted(Comparator.naturalOrder())
                    .forEach(name -> sheets.put(name.substring("xl/worksheets/".length()), name));
        }
        return sheets;
    }

    /** The worksheets by relationship; a chart sheet has no cells. */
    private static Map<String, String> sheetsById(OpenXmlPackage archive, String relationshipsPart) {
        Map<String, String> byId = new HashMap<>();
        try {
            for (OpenXmlPackage.Relationship relationship : archive.relationships(relationshipsPart)) {
                if (relationship.mayBe("worksheet") && relationship.id() != null && relationship.target() != null) {
                    byId.put(relationship.id(), relationship.target());
                }
            }
        } catch (XMLStreamException e) {
            throw unreadableIndex(e);
        }
        return byId;
    }

    private static List<String> readSharedStrings(byte[] sharedStringsXml, Instant deadline) {
        List<String> strings = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        try (OpenXmlPackage.Part reader = OpenXmlPackage.readerFor(sharedStringsXml)) {
            XMLStreamReader xml = reader.reader();
            int events = 0;
            while (xml.hasNext()) {
                int event = xml.next();
                if (++events % EVENTS_PER_DEADLINE_CHECK == 0) {
                    requireBefore(deadline);
                }
                if (event == XMLStreamConstants.START_ELEMENT && "t".equals(xml.getLocalName())) {
                    current.append(xml.getElementText());
                } else if (event == XMLStreamConstants.END_ELEMENT && "si".equals(xml.getLocalName())) {
                    strings.add(current.toString());
                    current.setLength(0);
                }
            }
        } catch (XMLStreamException e) {
            throw new UnreadableDocumentException("This workbook's text could not be read.", e);
        }
        return strings;
    }

    /** XML events between two looks at the clock. */
    private static final int EVENTS_PER_DEADLINE_CHECK = 4096;

    /**
     * The extraction's time budget ({@link ExtractionLimits#maxDuration()}), which
     * the upload probe sets to a few seconds. A sheet of empty rows never reaches
     * the row or character caps, and a sheet past its row cap is still read to its
     * end for the autoFilter that follows the data, so only time stops either.
     */
    private static void requireBefore(Instant deadline) {
        if (Instant.now().isAfter(deadline) || Thread.currentThread().isInterrupted()) {
            throw new UnreadableDocumentException(
                    "This workbook took too long to read. Split it into smaller files and upload those.");
        }
    }

    private static List<List<String>> readSheet(byte[] sheetXml, List<String> sharedStrings, ExtractionLimits limits,
                                                List<int[]> tableFilters, boolean filtersIncomplete, int metadataCeiling, Instant deadline) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        String cellType = null;
        int column = -1;
        StringBuilder cell = new StringBuilder();
        boolean visibleOnly = limits.visibleTextOnly();
        Set<Integer> hiddenColumns = new HashSet<>();
        // A row hidden by hand is dropped; one hidden by an autofilter or collapsed by
        // grouping is not (the file marks all of them hidden="1"; a filter's rows are
        // recognised by the sheet's autoFilter element, which follows the data, and a
        // group's by outlineLevel). So hidden rows are kept until the sheet is read.
        boolean rowHidden = false;
        // A row may omit its number (r); it is then the one after the previous row.
        int rowNumber = 0;
        // The rows an autoFilter covers (1-based, inclusive), once its element is read.
        int filterFrom = -1;
        int filterTo = -1;
        // Per kept row: its row number when it is hidden by hand (a candidate to drop),
        // else -1.
        List<Integer> handHiddenRows = new ArrayList<>();
        // Once the row limit is reached the rest of the sheet is still read, without
        // keeping its rows: the autoFilter that decides which hidden rows stay follows
        // the data.
        boolean full = false;

        try (OpenXmlPackage.Part reader = OpenXmlPackage.readerFor(sheetXml)) {
            XMLStreamReader xml = reader.reader();
            int events = 0;
            while (xml.hasNext()) {
                int event = xml.next();
                // Before the skips below: the events of a sheet past its row cap count too.
                if (++events % EVENTS_PER_DEADLINE_CHECK == 0) {
                    requireBefore(deadline);
                }
                if (full && event == XMLStreamConstants.START_ELEMENT && !"autoFilter".equals(xml.getLocalName())) {
                    continue;
                }
                if (full && event == XMLStreamConstants.END_ELEMENT) {
                    continue;
                }
                if (event == XMLStreamConstants.START_ELEMENT) {
                    switch (xml.getLocalName()) {
                        case "col" -> {
                            if (visibleOnly && isOn(OpenXmlPackage.attribute(xml, "hidden")) && !isGrouped(xml)) {
                                addColumnRange(hiddenColumns, OpenXmlPackage.attribute(xml, "min"), OpenXmlPackage.attribute(xml, "max"),
                                        limits.maxColumnsPerSheet());
                            }
                        }
                        case "row" -> {
                            rowHidden = visibleOnly && isOn(OpenXmlPackage.attribute(xml, "hidden")) && !isGrouped(xml);
                            rowNumber = intOr(OpenXmlPackage.attribute(xml, "r"), rowNumber + 1);
                        }
                        case "autoFilter" -> {
                            int[] range = rowRange(OpenXmlPackage.attribute(xml, "ref"));
                            filterFrom = range[0];
                            filterTo = range[1];
                        }
                        case "c" -> {
                            cellType = OpenXmlPackage.attribute(xml, "t");
                            column = columnOf(OpenXmlPackage.attribute(xml, "r"));
                            cell.setLength(0);
                        }
                        case "v", "t" -> cell.append(xml.getElementText());
                        default -> {
                            // Styles, merges, conditional formatting.
                        }
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    if ("c".equals(xml.getLocalName())) {
                        // A cell without a reference is the one after the previous cell.
                        int index = column >= 0 ? column : row.size();
                        // A hidden column keeps its place, empty, so the others stay aligned.
                        placeCell(row, index, hiddenColumns.contains(index) ? "" : resolve(cell.toString(), cellType, sharedStrings),
                                limits);
                    } else if ("row".equals(xml.getLocalName())) {
                        if (row.stream().anyMatch(value -> !value.isEmpty())) {
                            rows.add(List.copyOf(row));
                            handHiddenRows.add(rowHidden ? rowNumber : -1);
                            full = rows.size() >= limits.maxRowsPerSheet();
                        }
                        row = new ArrayList<>();
                    }
                }
            }
        } catch (XMLStreamException e) {
            throw new UnreadableDocumentException("A sheet in this workbook could not be read.", e);
        }
        // A hidden row is kept when a filter can be the reason: it lies inside the
        // sheet's autoFilter range or the filter range of one of its tables. A row
        // hidden by hand outside every filter is dropped. (A row that is both grouped
        // and explicitly hidden counts as grouped, and is kept.)
        for (int i = rows.size() - 1; i >= 0; i--) {
            int hiddenRow = handHiddenRows.get(i);
            if (hiddenRow >= 0 && !insideAny(hiddenRow, filterFrom, filterTo, tableFilters)) {
                if (filtersIncomplete) {
                    // A table part that was not read may hold the filter that hides this
                    // row: it can be neither kept nor dropped on good grounds.
                    throw new UnreadableDocumentException("This workbook has more sheet relationship and table parts than are read ("
                            + metadataCeiling + "), so a row it hides cannot be told apart from a row a table filter hides; it was not "
                            + "read. Set visibleTextOnly to false on the source to read it whole.");
                }
                rows.remove(i);
            }
        }
        return rows;
    }

    private static boolean insideAny(int row, int sheetFrom, int sheetTo, List<int[]> tableFilters) {
        if (sheetFrom > 0 && row >= sheetFrom && row <= sheetTo) {
            return true;
        }
        for (int[] range : tableFilters) {
            if (row >= range[0] && row <= range[1]) {
                return true;
            }
        }
        return false;
    }

    private static int intOr(String value, int fallback) {
        try {
            return value == null ? fallback : Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /**
     * {@code A1:C10} as {@code [1, 10]}; {@code [-1, -1]} when it cannot be read —
     * then no row counts as filtered.
     */
    private static int[] rowRange(String ref) {
        if (ref == null) {
            return new int[]{-1, -1};
        }
        Matcher matcher = Pattern.compile("[A-Za-z]{1,3}(\\d{1,9})(?::[A-Za-z]{1,3}(\\d{1,9}))?").matcher(ref.trim());
        if (!matcher.matches()) {
            return new int[]{-1, -1};
        }
        int from = Integer.parseInt(matcher.group(1));
        int to = matcher.group(2) == null ? from : Integer.parseInt(matcher.group(2));
        return new int[]{Math.min(from, to), Math.max(from, to)};
    }

    /** A row or column in an outline group: collapsed, not hidden by its author. */
    private static boolean isGrouped(XMLStreamReader xml) {
        String level = OpenXmlPackage.attribute(xml, "outlineLevel");
        try {
            return level != null && Integer.parseInt(level.trim()) > 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /**
     * An XML Schema boolean: {@code 1} or {@code true}, with the surrounding
     * whitespace the schema collapses ({@code hidden=" true "} is hidden).
     */
    private static boolean isOn(String value) {
        if (value == null) {
            return false;
        }
        String trimmed = value.trim();
        return trimmed.equals("1") || trimmed.equalsIgnoreCase("true");
    }

    /**
     * {@code min} and {@code max} are 1-based and inclusive; kept to the columns
     * that are read.
     */
    private static void addColumnRange(Set<Integer> columns, String min, String max, int maxColumns) {
        try {
            int from = Integer.parseInt(min.trim()) - 1;
            int to = Math.min(Integer.parseInt(max.trim()) - 1, maxColumns - 1);
            for (int column = Math.max(0, from); column <= to; column++) {
                columns.add(column);
            }
        } catch (NumberFormatException | NullPointerException e) {
            // A range that cannot be read hides nothing: the cells are kept.
        }
    }

    /**
     * Writes the value at its own column, padding over the cells the sheet simply
     * omits when they are empty — without this, a gap shifts every later value one
     * column left and silently rewrites the data.
     */
    private static void placeCell(List<String> row, int column, String value, ExtractionLimits limits) {
        int index = column >= 0 ? column : row.size();
        if (index >= limits.maxColumnsPerSheet()) {
            return;
        }
        while (row.size() <= index) {
            row.add("");
        }
        row.set(index, value);
    }

    private static String resolve(String raw, String cellType, List<String> sharedStrings) {
        if (!"s".equals(cellType)) {
            // Inline strings, formula results and numbers all arrive as their own text.
            return raw;
        }
        try {
            int index = Integer.parseInt(raw.strip());
            return index >= 0 && index < sharedStrings.size() ? sharedStrings.get(index) : "";
        } catch (NumberFormatException e) {
            // A shared-string cell whose index is not a number: nothing to point at.
            return "";
        }
    }

    /** {@code "BC7"} is column 55, zero-based. */
    private static int columnOf(String reference) {
        if (reference == null || !CELL_REFERENCE.matcher(reference).matches()) {
            return -1;
        }
        int column = 0;
        for (char letter : reference.toCharArray()) {
            if (letter < 'A' || letter > 'Z') {
                break;
            }
            column = column * 26 + (letter - 'A' + 1);
        }
        return column - 1;
    }

}
