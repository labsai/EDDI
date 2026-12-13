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
        OpenXmlPackage archive = OpenXmlPackage.read(content, DOCUMENT_PART::equals, limits);
        if (!archive.has(DOCUMENT_PART)) {
            throw new UnreadableDocumentException("This file is not a Word document (no word/document.xml).");
        }

        StringBuilder markdown = new StringBuilder();
        StringBuilder paragraph = new StringBuilder();
        String pendingStyle = null;
        boolean inNumbering = false;
        boolean visibleOnly = limits.visibleTextOnly();
        // Text of a run marked hidden (w:vanish) or set at one point or less is what a
        // reader never sees, and what a prompt-injection carrier is made of. One entry
        // per open w:r or m:r (a math run carries its own w:rPr): a run nested in it
        // (in
        // a text box, or a math run in a Word run) inherits its state, and an element
        // of
        // another vocabulary that is also named "r" (a DrawingML run) neither resets
        // nor
        // ends it.
        Deque<Boolean> runHidden = new ArrayDeque<>();
        boolean inParagraphProperties = false;
        // Inside w:rPrChange the run properties are the ones from BEFORE a tracked
        // revision, not the formatting the reader sees now.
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
                            if (!hidden(runHidden)) {
                                paragraph.append(text);
                            }
                        }
                        case "r" -> {
                            if (isTextRun(xml)) {
                                runHidden.push(hidden(runHidden));
                            }
                        }
                        case "pPr" -> inParagraphProperties = true;
                        case "rPrChange" -> inRevisionHistory = true;
                        // vanish: hidden text; webHidden: hidden in the web layout, which is
                        // what a text extractor is closest to. Not specVanish: Word ignores it
                        // on a run without vanish, whose text is therefore shown.
                        case "vanish", "webHidden" -> {
                            // In a paragraph's own properties it hides the paragraph mark, not
                            // text.
                            if (visibleOnly && !inParagraphProperties && !inRevisionHistory && !isOff(OpenXmlPackage.attribute(xml, "val"))) {
                                hide(runHidden);
                            }
                        }
                        case "sz" -> {
                            if (visibleOnly && !inParagraphProperties && !inRevisionHistory && isTiny(OpenXmlPackage.attribute(xml, "val"))) {
                                hide(runHidden);
                            }
                        }
                        case "tab" -> paragraph.append(' ');
                        case "br" -> paragraph.append('\n');
                        case "pStyle" -> pendingStyle = OpenXmlPackage.attribute(xml, "val");
                        case "numPr" -> inNumbering = true;
                        default -> {
                            // Everything else is layout.
                        }
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT && "pPr".equals(xml.getLocalName())) {
                    inParagraphProperties = false;
                } else if (event == XMLStreamConstants.END_ELEMENT && "rPrChange".equals(xml.getLocalName())) {
                    inRevisionHistory = false;
                } else if (event == XMLStreamConstants.END_ELEMENT && "r".equals(xml.getLocalName()) && isTextRun(xml)) {
                    runHidden.poll();
                } else if (event == XMLStreamConstants.END_ELEMENT && "p".equals(xml.getLocalName())) {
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

    /** Whether the innermost open run is hidden; text outside any run is not. */
    private static boolean hidden(Deque<Boolean> runs) {
        Boolean innermost = runs.peek();
        return innermost != null && innermost;
    }

    /** Marks the innermost open run hidden. */
    private static void hide(Deque<Boolean> runs) {
        if (!runs.isEmpty()) {
            runs.pop();
            runs.push(true);
        }
    }

    /**
     * A toggle property such as {@code w:vanish}: present means on, unless it says
     * it is off.
     */
    private static boolean isOff(String value) {
        if (value == null) {
            return false;
        }
        String trimmed = value.trim();
        return trimmed.equals("0") || trimmed.equalsIgnoreCase("false") || trimmed.equalsIgnoreCase("off");
    }

    /**
     * {@code w:sz} is in half-points; two is one point, which no reader can read.
     */
    private static boolean isTiny(String halfPoints) {
        if (halfPoints == null) {
            return false;
        }
        try {
            int size = Integer.parseInt(halfPoints.trim());
            return size > 0 && size <= 2;
        } catch (NumberFormatException e) {
            return false;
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
