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
        OpenXmlPackage archive = OpenXmlPackage.read(content,
                name -> DOCUMENT_PART.equals(name) || visibleOnly && WordStyles.PART.equals(name), limits);
        if (!archive.has(DOCUMENT_PART)) {
            throw new UnreadableDocumentException("This file is not a Word document (no word/document.xml).");
        }

        StringBuilder markdown = new StringBuilder();
        StringBuilder paragraph = new StringBuilder();
        String pendingStyle = null;
        boolean inNumbering = false;
        WordStyles styles = visibleOnly && archive.has(WordStyles.PART) ? WordStyles.read(archive.part(WordStyles.PART)) : WordStyles.NONE;
        // Text of a run marked hidden (w:vanish) or set at one point or less is what a
        // reader never sees, and what a prompt-injection carrier is made of. One entry
        // per open w:r or m:r (a math run carries its own w:rPr): a run nested in it
        // (in
        // a text box, or a math run in a Word run) inherits its state, and an element
        // of
        // another vocabulary that is also named "r" (a DrawingML run) neither resets
        // nor
        // ends it.
        Deque<Run> runs = new ArrayDeque<>();
        // The style of each open paragraph; one in a text box stands inside another.
        Deque<String> paragraphStyles = new ArrayDeque<>();
        boolean inParagraphProperties = false;
        // Inside w:rPrChange and w:pPrChange the properties are the ones from BEFORE a
        // tracked revision, not the formatting the reader sees now.
        boolean inRevisionHistory = false;

        try (OpenXmlPackage.Part reader = OpenXmlPackage.readerFor(archive.part(DOCUMENT_PART))) {
            XMLStreamReader xml = reader.reader();
            while (xml.hasNext() && markdown.length() < limits.maxCharacters()) {
                int event = xml.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    switch (xml.getLocalName()) {
                        case "t" -> {
                            // Consumed either way, so the reader stays in step.
                            String text = xml.getElementText();
                            if (!hidden(runs)) {
                                paragraph.append(text);
                            }
                        }
                        case "r" -> {
                            if (isTextRun(xml)) {
                                runs.push(new Run(hidden(runs), paragraphStyles.peek(), styles));
                            }
                        }
                        case "p" -> paragraphStyles.push("");
                        case "pPr" -> inParagraphProperties = true;
                        case "rPrChange", "pPrChange" -> inRevisionHistory = true;
                        // vanish: hidden text; webHidden: hidden in the web layout, which is
                        // what a text extractor is closest to. Not specVanish: Word ignores it
                        // on a run without vanish, whose text is therefore shown.
                        case "vanish", "webHidden" -> {
                            // In a paragraph's own properties it hides the paragraph mark, not
                            // text.
                            if (visibleOnly && !inParagraphProperties && !inRevisionHistory && !runs.isEmpty()) {
                                boolean on = !isOff(OpenXmlPackage.attribute(xml, "val"));
                                if (on) {
                                    runs.peek().hidden = true;
                                } else if ("vanish".equals(xml.getLocalName())) {
                                    runs.peek().shown = true;
                                }
                            }
                        }
                        case "sz" -> {
                            if (visibleOnly && !inParagraphProperties && !inRevisionHistory && !runs.isEmpty()) {
                                runs.peek().size = halfPoints(OpenXmlPackage.attribute(xml, "val"));
                            }
                        }
                        case "rStyle" -> {
                            if (visibleOnly && !inParagraphProperties && !inRevisionHistory && !runs.isEmpty()) {
                                runs.peek().style = OpenXmlPackage.attribute(xml, "val");
                            }
                        }
                        case "tab" -> paragraph.append(' ');
                        case "br" -> paragraph.append('\n');
                        case "pStyle" -> {
                            pendingStyle = OpenXmlPackage.attribute(xml, "val");
                            if (!inRevisionHistory && !paragraphStyles.isEmpty() && pendingStyle != null) {
                                paragraphStyles.pop();
                                paragraphStyles.push(pendingStyle);
                            }
                        }
                        case "numPr" -> inNumbering = true;
                        default -> {
                            // Everything else is layout.
                        }
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT && "pPr".equals(xml.getLocalName())) {
                    inParagraphProperties = false;
                } else if (event == XMLStreamConstants.END_ELEMENT && ("rPrChange".equals(xml.getLocalName())
                        || "pPrChange".equals(xml.getLocalName()))) {
                    inRevisionHistory = false;
                } else if (event == XMLStreamConstants.END_ELEMENT && "r".equals(xml.getLocalName()) && isTextRun(xml)) {
                    runs.poll();
                } else if (event == XMLStreamConstants.END_ELEMENT && "p".equals(xml.getLocalName())) {
                    paragraphStyles.poll();
                    appendParagraph(markdown, paragraph.toString(), pendingStyle, inNumbering);
                    paragraph.setLength(0);
                    pendingStyle = null;
                    inNumbering = false;
                }
            }
        } catch (XMLStreamException e) {
            throw new UnreadableDocumentException("This Word document's contents could not be read.", e);
        }
        appendParagraph(markdown, paragraph.toString(), pendingStyle, inNumbering);
        return Extraction.capped(markdown.toString(), limits.maxCharacters());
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
    private static boolean isWordprocessing(XMLStreamReader xml) {
        String namespace = xml.getNamespaceURI();
        return WORDPROCESSING_NS.equals(namespace) || WORDPROCESSING_STRICT_NS.equals(namespace);
    }

    /** What is known of an open run. */
    private static final class Run {
        private final boolean inherited;
        private final String paragraphStyle;
        private final WordStyles styles;
        private boolean hidden;
        private boolean shown;
        private Integer size;
        private String style;

        private Run(boolean inherited, String paragraphStyle, WordStyles styles) {
            this.inherited = inherited;
            this.paragraphStyle = paragraphStyle;
            this.styles = styles;
        }

        /** The run's own formatting first, then what its styles say. */
        private boolean isHidden() {
            if (inherited || hidden || !shown && styles.hides(paragraphStyle, style)) {
                return true;
            }
            return isTiny(size != null ? size : styles.size(paragraphStyle, style));
        }
    }

    /** Whether the innermost open run is hidden; text outside any run is not. */
    private static boolean hidden(Deque<Run> runs) {
        Run innermost = runs.peek();
        return innermost != null && innermost.isHidden();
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
