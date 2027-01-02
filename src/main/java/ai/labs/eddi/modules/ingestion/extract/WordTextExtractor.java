/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import jakarta.enterprise.context.ApplicationScoped;

import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Set;

/**
 * Word (.docx): paragraphs, headings and list items.
 *
 * <p>
 * Headings are kept as Markdown headings rather than flattened, because the
 * chunker splits on them and a retrieved passage is far more useful when it
 * still says which section it came from.
 */
@ApplicationScoped
public class WordTextExtractor implements DocumentTextExtractor {

    private static final String MIME = OpenXmlPackage.WORD_MIME;
    private static final String DOCUMENT_PART = "word/document.xml";

    @Override
    public boolean supports(String mimeType) {
        return MIME.equalsIgnoreCase(mimeType);
    }

    @Override
    public String extract(byte[] content, ExtractionLimits limits) {
        boolean visibleOnly = limits.visibleTextOnly();
        ExtractionBudget budget = ExtractionBudget.after(limits.maxDuration(), "Word document");
        OpenXmlPackage archive = OpenXmlPackage.read(content, name -> isWanted(name, visibleOnly), OpenXmlPackage.NO_METADATA,
                read -> wantedParts(read, visibleOnly), limits, budget);
        String document = archive.mainPart(DOCUMENT_PART);
        if (!archive.has(document)) {
            throw new UnreadableDocumentException("This file is not a Word document (no word/document.xml).");
        }

        StringBuilder markdown = new StringBuilder();
        StringBuilder paragraph = new StringBuilder();
        String pendingStyle = null;
        boolean inNumbering = false;
        String stylesPart = visibleOnly ? stylesPart(archive, document) : null;
        if (stylesPart != null && !archive.has(stylesPart) && archive.has(OpenXmlPackage.relationshipsOf(document))) {
            throw unknownStyles(null);
        }
        WordStyles styles = archive.has(stylesPart) ? WordStyles.read(archive.part(stylesPart), budget) : WordStyles.NONE;
        // Text of a run marked hidden (w:vanish) or set at one point or less is what a
        // reader never sees, and what a prompt-injection carrier is made of. One entry
        // per open w:r or m:r (a math run carries its own w:rPr): a run nested in it
        // (in a text box, or a math run in a Word run) inherits its state, and an
        // element of another vocabulary that is also named "r" (a DrawingML run)
        // neither resets nor ends it.
        Deque<Run> runs = new ArrayDeque<>();
        // The open paragraphs; one in a text box stands inside another.
        Deque<Paragraph> paragraphs = new ArrayDeque<>();
        // The open tables, and the text boxes, whose text is not the table's.
        Deque<Table> tables = new ArrayDeque<>();
        // Properties count only in the w:rPr or w:pPr of the run or paragraph itself:
        // not those of the paragraph mark, nor the ones from before a tracked revision
        // (w:rPrChange, w:pPrChange).
        int depth = 0;

        try (OpenXmlPackage.Part reader = OpenXmlPackage.readerFor(archive.part(document), budget)) {
            XMLStreamReader xml = reader.reader();
            while (xml.hasNext() && markdown.length() < limits.maxCharacters()) {
                int event = xml.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    depth++;
                    switch (xml.getLocalName()) {
                        case "t" -> {
                            // Consumed either way, so the reader stays in step.
                            String text = xml.getElementText();
                            depth--;
                            if (!hidden(runs)) {
                                MarkupCompatibilityReader.append(paragraph, text);
                            }
                        }
                        case "r" -> {
                            if (isTextRun(xml)) {
                                String paragraphStyle = paragraphs.isEmpty() ? null : paragraphs.peek().style;
                                String tableStyle = tables.isEmpty() ? null : tables.peek().style;
                                runs.push(new Run(depth, runs.peek(), textBox(tables), paragraphStyle, tableStyle, styles));
                            }
                        }
                        case "p" -> paragraphs.push(new Paragraph(depth));
                        case "tab" -> paragraph.append(' ');
                        case "br" -> paragraph.append('\n');
                        default -> {
                            // Everything else is layout, or a property.
                        }
                    }
                    if (!isWordprocessing(xml)) {
                        continue;
                    }
                    Run run = runs.peek();
                    Paragraph open = paragraphs.peek();
                    switch (xml.getLocalName()) {
                        case "rPr" -> {
                            if (run != null && depth == run.depth + 1) {
                                run.inProperties = true;
                            }
                        }
                        case "pPr" -> {
                            if (open != null && depth == open.depth + 1) {
                                open.inProperties = true;
                            }
                        }
                        // vanish: hidden text; webHidden: hidden in the web layout, which is
                        // what a text extractor is closest to. Not specVanish: Word ignores it
                        // on a run without vanish, whose text is therefore shown.
                        case "vanish", "webHidden", "sz", "rStyle" -> {
                            if (visibleOnly && run != null && run.inProperties && depth == run.depth + 2) {
                                run.set(xml.getLocalName(), name(xml));
                            }
                        }
                        case "pStyle", "numPr" -> {
                            if (open != null && open.inProperties && depth == open.depth + 2) {
                                if ("numPr".equals(xml.getLocalName())) {
                                    inNumbering = true;
                                } else {
                                    pendingStyle = name(xml);
                                    open.style = pendingStyle;
                                }
                            }
                        }
                        case "tbl" -> tables.push(new Table(depth, "", textBox(tables)));
                        case "txbxContent" -> tables.push(new Table(depth, null, depth));
                        case "tblStyle" -> {
                            // In the table's own w:tblPr, not in a w:tblPrChange.
                            String style = name(xml);
                            if (style != null && !tables.isEmpty() && depth == tables.peek().depth + 2) {
                                tables.peek().style = style;
                            }
                        }
                        default -> {
                            // Layout.
                        }
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    switch (xml.getLocalName()) {
                        case "rPr" -> {
                            if (!runs.isEmpty() && depth == runs.peek().depth + 1) {
                                runs.peek().inProperties = false;
                            }
                        }
                        case "pPr" -> {
                            if (!paragraphs.isEmpty() && depth == paragraphs.peek().depth + 1) {
                                paragraphs.peek().inProperties = false;
                            }
                        }
                        case "r" -> {
                            if (isTextRun(xml)) {
                                runs.poll();
                            }
                        }
                        case "tbl", "txbxContent" -> {
                            if (isWordprocessing(xml)) {
                                tables.poll();
                            }
                        }
                        case "p" -> {
                            paragraphs.poll();
                            appendParagraph(markdown, paragraph.toString(), pendingStyle, inNumbering);
                            paragraph.setLength(0);
                            pendingStyle = null;
                            inNumbering = false;
                        }
                        default -> {
                            // Nothing was opened for it.
                        }
                    }
                    depth--;
                }
            }
        } catch (XMLStreamException e) {
            throw new UnreadableDocumentException("This Word document's contents could not be read.", e);
        }
        appendParagraph(markdown, paragraph.toString(), pendingStyle, inNumbering);
        return Extraction.capped(markdown.toString(), limits.maxCharacters());
    }

    /**
     * The value of a property, held while what it is of is open: a style's name or
     * a size.
     */
    private static String name(XMLStreamReader xml) {
        String value = OpenXmlPackage.attribute(xml, "val");
        ExtractionBudget.requireShort(value, OpenXmlPackage.MAX_NAME);
        return value;
    }

    private static boolean isWanted(String name, boolean visibleOnly) {
        return OpenXmlPackage.PACKAGE_RELATIONSHIPS.equalsIgnoreCase(name) || DOCUMENT_PART.equalsIgnoreCase(name)
                || visibleOnly && (WordStyles.PART.equalsIgnoreCase(name) || OpenXmlPackage.relationshipsOf(DOCUMENT_PART).equalsIgnoreCase(name));
    }

    private static Set<String> wantedParts(OpenXmlPackage archive, boolean visibleOnly) {
        Set<String> wanted = OpenXmlPackage.names(List.of(OpenXmlPackage.PACKAGE_RELATIONSHIPS));
        String document = archive.mainPart(DOCUMENT_PART);
        if (document != null) {
            wanted.add(document);
            if (visibleOnly) {
                wanted.add(OpenXmlPackage.relationshipsOf(document));
                String styles = stylesPart(archive, document);
                if (styles != null) {
                    wanted.add(styles);
                }
            }
        }
        return wanted;
    }

    /**
     * The document's styles: the part its relationships name, or the usual one when
     * it has none. Null when they name none.
     *
     * @throws UnreadableDocumentException
     *             when it cannot be told: they are damaged, or name a part that is
     *             not in the file
     */
    private static String stylesPart(OpenXmlPackage archive, String document) {
        String relationshipsPart = OpenXmlPackage.relationshipsOf(document);
        if (!archive.has(relationshipsPart)) {
            return WordStyles.PART;
        }
        try {
            return archive.relationships(relationshipsPart).stream()
                    .filter(relationship -> relationship.is("styles"))
                    .map(OpenXmlPackage.Relationship::target).findFirst().orElse(null);
        } catch (XMLStreamException e) {
            throw unknownStyles(e);
        }
    }

    private static UnreadableDocumentException unknownStyles(Throwable cause) {
        return new UnreadableDocumentException("This Word document does not say where its styles are, so it cannot be told which of its "
                + "text is hidden. Open it in Word, save it again and upload that.", cause);
    }

    /** WordprocessingML, transitional and strict. */
    private static final String WORDPROCESSING_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    private static final String WORDPROCESSING_STRICT_NS = "http://purl.oclc.org/ooxml/wordprocessingml/main";

    /** Office Math (OMML), whose {@code m:r} run holds Word's {@code w:rPr}. */
    private static final String MATH_NS = "http://schemas.openxmlformats.org/officeDocument/2006/math";
    private static final String MATH_STRICT_NS = "http://purl.oclc.org/ooxml/officeDocument/math";

    /**
     * Whether the current {@code r} element is a run that owns a formatting frame:
     * a Word run or a math run.
     */
    private static boolean isTextRun(XMLStreamReader xml) {
        String namespace = xml.getNamespaceURI();
        return isWordprocessing(xml) || MATH_NS.equals(namespace) || MATH_STRICT_NS.equals(namespace);
    }

    /**
     * Whether the current element is WordprocessingML's: a DrawingML ({@code a:r})
     * or math ({@code m:r}) run is not a text run.
     */
    static boolean isWordprocessing(XMLStreamReader xml) {
        String namespace = xml.getNamespaceURI();
        return WORDPROCESSING_NS.equals(namespace) || WORDPROCESSING_STRICT_NS.equals(namespace);
    }

    /**
     * What is known of an open paragraph; its style is null while none is named.
     */
    private static final class Paragraph {
        private final int depth;
        private boolean inProperties;
        private String style;

        private Paragraph(int depth) {
            this.depth = depth;
        }
    }

    /**
     * An open table and its style, empty while it names none; null for a text box.
     */
    private static final class Table {
        private final int depth;
        /** The depth of the text box it is or is in, 0 for none. */
        private final int textBox;
        private String style;

        private Table(int depth, String style, int textBox) {
            this.depth = depth;
            this.style = style;
            this.textBox = textBox;
        }
    }

    /** The depth of the innermost open text box, 0 for none. */
    private static int textBox(Deque<Table> tables) {
        return tables.isEmpty() ? 0 : tables.peek().textBox;
    }

    /** What is known of an open run. */
    private static final class Run {
        private final int depth;
        /** Whether the run around it is hidden, and whether it is without its table. */
        private final boolean inherited;
        private final boolean inheritedOutsideTable;
        private final String paragraphStyle;
        private final String tableStyle;
        private final WordStyles styles;
        private boolean inProperties;
        private boolean hidden;
        private boolean shown;
        private Integer size;
        private String style;

        private Run(int depth, Run around, int textBox, String paragraphStyle, String tableStyle, WordStyles styles) {
            this.depth = depth;
            this.inheritedOutsideTable = around != null && around.isHidden(false);
            // What a table's style alone hides ends at a text box in it.
            this.inherited = around != null && around.isHidden(true) && (textBox <= around.depth || inheritedOutsideTable);
            this.paragraphStyle = paragraphStyle;
            this.tableStyle = tableStyle;
            this.styles = styles;
        }

        private void set(String property, String value) {
            switch (property) {
                case "sz" -> size = halfPoints(value);
                case "rStyle" -> style = value;
                default -> {
                    if (!isOff(value)) {
                        hidden = true;
                    } else if ("vanish".equals(property)) {
                        shown = true;
                    }
                }
            }
        }

        /** The run's own formatting first, then what its styles say. */
        private boolean isHidden(boolean withTable) {
            String table = withTable ? tableStyle : null;
            if ((withTable ? inherited : inheritedOutsideTable) || hidden || !shown && styles.hides(paragraphStyle, style, table)) {
                return true;
            }
            return isTiny(size != null ? size : styles.size(paragraphStyle, style, table));
        }
    }

    /** Whether the innermost open run is hidden; text outside any run is not. */
    private static boolean hidden(Deque<Run> runs) {
        Run innermost = runs.peek();
        return innermost != null && innermost.isHidden(true);
    }

    /**
     * A toggle property such as {@code w:vanish}: present means on, unless it says
     * it is off.
     */
    static boolean isOff(String value) {
        if (value == null) {
            return false;
        }
        String trimmed = value.trim();
        return trimmed.equals("0") || trimmed.equalsIgnoreCase("false") || trimmed.equalsIgnoreCase("off");
    }

    /**
     * {@code w:sz} is in half-points; two is one point, which no reader can read.
     */
    private static boolean isTiny(Integer halfPoints) {
        return halfPoints != null && halfPoints > 0 && halfPoints <= 2;
    }

    /** A {@code w:sz} value, or null when it is no number. */
    static Integer halfPoints(String value) {
        if (value == null) {
            return null;
        }
        try {
            return Integer.valueOf(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static void appendParagraph(StringBuilder markdown, String text, String style, boolean numbered) {
        String content = Extraction.normalize(text);
        if (content.isEmpty()) {
            return;
        }
        int headingLevel = headingLevel(style);
        if (headingLevel > 0) {
            markdown.append("#".repeat(headingLevel)).append(' ').append(content).append("\n\n");
        } else if (numbered) {
            markdown.append("- ").append(content).append('\n');
        } else {
            markdown.append(content).append("\n\n");
        }
    }

    /**
     * {@code Heading1}, {@code heading 2}, {@code Title} — Word writes all of
     * these.
     */
    private static int headingLevel(String style) {
        if (style == null) {
            return 0;
        }
        String normalized = style.toLowerCase().replace(" ", "");
        if (normalized.equals("title")) {
            return 1;
        }
        if (!normalized.startsWith("heading")) {
            return 0;
        }
        try {
            return Math.min(6, Math.max(1, Integer.parseInt(normalized.substring("heading".length()))));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

}
