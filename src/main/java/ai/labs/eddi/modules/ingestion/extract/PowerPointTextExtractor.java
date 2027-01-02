/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import jakarta.enterprise.context.ApplicationScoped;

import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PowerPoint (.pptx): one Markdown section per slide, in slide order.
 *
 * <p>
 * The slide number is written into the text because a deck is usually cited by
 * it ("slide 14 says…"), and a retrieved chunk that has lost it cannot be
 * checked against the original.
 */
@ApplicationScoped
public class PowerPointTextExtractor implements DocumentTextExtractor {

    private static final String MIME = OpenXmlPackage.POWERPOINT_MIME;
    /** Bounded digits so the number always parses and the match stays linear. */
    private static final Pattern SLIDE_PART = Pattern.compile("ppt/slides/slide(\\d{1,9})\\.xml");
    private static final String PRESENTATION = "ppt/presentation.xml";
    private static final String PRESENTATION_RELS = OpenXmlPackage.relationshipsOf(PRESENTATION);

    /** DrawingML, transitional and strict: where a run's formatting is. */
    private static final Set<String> DRAWING_NS = Set.of("http://schemas.openxmlformats.org/drawingml/2006/main",
            "http://purl.oclc.org/ooxml/drawingml/main");

    @Override
    public boolean supports(String mimeType) {
        return MIME.equalsIgnoreCase(mimeType);
    }

    @Override
    public String extract(byte[] content, ExtractionLimits limits) {
        ExtractionBudget budget = ExtractionBudget.after(limits.maxDuration(), "presentation");
        OpenXmlPackage archive = OpenXmlPackage.read(content, PowerPointTextExtractor::isWanted, OpenXmlPackage.NO_METADATA,
                read -> wantedParts(read, limits), limits, budget);
        List<String> slides = slidesInDeckOrder(archive, true).stream().limit(limits.maxParts()).toList();
        if (slides.isEmpty()) {
            throw new UnreadableDocumentException("This file is not a PowerPoint presentation (it has no slides).");
        }

        StringBuilder markdown = new StringBuilder();
        int position = 0;
        for (String slide : slides) {
            position++;
            if (markdown.length() >= limits.maxCharacters()) {
                break;
            }
            String text = readSlide(archive.part(slide), limits, budget);
            if (text.isEmpty()) {
                continue;
            }
            // The position in the deck, which is what somebody citing "slide 14"
            // means — not the number in the part name, which survives a reorder.
            markdown.append("## Slide ").append(position).append("\n\n").append(text).append("\n\n");
        }
        return Extraction.capped(markdown.toString(), limits.maxCharacters());
    }

    private static boolean isWanted(String name) {
        return OpenXmlPackage.PACKAGE_RELATIONSHIPS.equalsIgnoreCase(name) || PRESENTATION.equalsIgnoreCase(name)
                || PRESENTATION_RELS.equalsIgnoreCase(name) || SLIDE_PART.matcher(name).matches();
    }

    private static Set<String> wantedParts(OpenXmlPackage archive, ExtractionLimits limits) {
        Set<String> wanted = OpenXmlPackage.names(List.of(OpenXmlPackage.PACKAGE_RELATIONSHIPS));
        String presentation = archive.mainPart(PRESENTATION);
        if (presentation != null) {
            wanted.add(presentation);
            wanted.add(OpenXmlPackage.relationshipsOf(presentation));
        }
        slidesInDeckOrder(archive, false).stream().limit(limits.maxParts()).forEach(wanted::add);
        return wanted;
    }

    /**
     * The slides in the order the presentation lists them.
     *
     * <p>
     * Which is not the order of the part names: reordering a deck in PowerPoint
     * rewrites {@code sldIdLst} and leaves {@code slide7.xml} where it was. Reading
     * the numbers would hand back a deck whose slides are in the order they were
     * first created — subtly wrong, and wrong in a way nobody notices until a
     * retrieved passage cites the wrong slide.
     * <p>
     * A slide the presentation does not list is not part of the deck: PowerPoint
     * never shows it. Only a file without a readable index is read by part number,
     * as some generators write none.
     *
     * @param readOnly
     *            leave out the listed slides the archive does not hold (yet)
     */
    private static List<String> slidesInDeckOrder(OpenXmlPackage archive, boolean readOnly) {
        String presentation = archive.mainPart(PRESENTATION);
        if (archive.has(presentation) && archive.has(OpenXmlPackage.relationshipsOf(presentation))) {
            try {
                Map<String, String> byId = new HashMap<>();
                for (OpenXmlPackage.Relationship relationship : archive.relationships(OpenXmlPackage.relationshipsOf(presentation))) {
                    if (relationship.mayBe("slide") && relationship.id() != null) {
                        byId.put(relationship.id(), relationship.target());
                    }
                }
                List<String> ordered = new ArrayList<>();
                // One part, however its name is spelled: it is read once.
                Set<String> listed = OpenXmlPackage.names(List.of());
                for (String relationshipId : readSlideOrder(archive.part(presentation), archive.budget())) {
                    String part = byId.get(relationshipId);
                    if (part != null && (!readOnly || archive.has(part)) && listed.add(part)) {
                        ordered.add(part);
                    }
                }
                return ordered;
            } catch (XMLStreamException e) {
                throw new UnreadableDocumentException("This presentation's slide index could not be read.", e);
            }
        }
        return archive.parts().keySet().stream()
                .filter(name -> SLIDE_PART.matcher(name).matches())
                .sorted(Comparator.comparingInt(PowerPointTextExtractor::slideNumber))
                .toList();
    }

    /** The {@code r:id} of each slide, in deck order. */
    private static List<String> readSlideOrder(byte[] presentationXml, ExtractionBudget budget) throws XMLStreamException {
        List<String> relationshipIds = new ArrayList<>();
        try (OpenXmlPackage.Part reader = OpenXmlPackage.readerFor(presentationXml, budget)) {
            XMLStreamReader xml = reader.reader();
            // Only the presentation's own list: p:presentation, p:sldIdLst, p:sldId.
            int depth = 0;
            boolean inList = false;
            while (xml.hasNext()) {
                int event = xml.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    depth++;
                    if (depth == 2) {
                        inList = "sldIdLst".equals(xml.getLocalName());
                    }
                    String relationshipId = depth == 3 && inList && "sldId".equals(xml.getLocalName()) ? OpenXmlPackage.relationshipId(xml) : null;
                    if (relationshipId != null) {
                        relationshipIds.add(budget.keep(relationshipId, OpenXmlPackage.MAX_NAME));
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    depth--;
                }
            }
        }
        return relationshipIds;
    }

    private static String readSlide(byte[] slideXml, ExtractionLimits limits, ExtractionBudget budget) {
        StringBuilder text = new StringBuilder();
        StringBuilder paragraph = new StringBuilder();
        boolean visibleOnly = limits.visibleTextOnly();
        // Shapes nest (a group holds shapes), and there are shape kinds this reader
        // does
        // not name (cxnSp, contentPart, ...). So elements are counted by depth, and a
        // hidden marker (the cNvPr inside the shape's nv...Pr) hides the shape two
        // levels above it until exactly that element ends.
        int depth = 0;
        int hiddenAtDepth = 0;
        // Where the open run (a:r, a:fld) stands; its own a:rPr is one level below.
        int runDepth = 0;
        boolean tinyRun = false;
        try (OpenXmlPackage.Part reader = OpenXmlPackage.readerFor(slideXml, budget)) {
            XMLStreamReader xml = reader.reader();
            while (xml.hasNext() && text.length() < limits.maxCharacters()) {
                int event = xml.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    depth++;
                    switch (xml.getLocalName()) {
                        case "sld" -> {
                            // A slide marked "hide slide" is not shown in the presentation.
                            if (visibleOnly && depth == 1 && isFalse(OpenXmlPackage.attribute(xml, "show"))) {
                                return "";
                            }
                        }
                        case "cNvPr" -> {
                            if (visibleOnly && hiddenAtDepth == 0 && isHidden(OpenXmlPackage.attribute(xml, "hidden"))) {
                                hiddenAtDepth = Math.max(depth - 2, 1);
                            }
                        }
                        case "r", "fld" -> {
                            if (isDrawing(xml)) {
                                runDepth = depth;
                                tinyRun = false;
                            }
                        }
                        case "rPr" -> {
                            if (visibleOnly && runDepth > 0 && depth == runDepth + 1 && isDrawing(xml)) {
                                tinyRun = isTiny(OpenXmlPackage.attribute(xml, "sz"));
                            }
                        }
                        case "t" -> {
                            String run = xml.getElementText();
                            // getElementText consumed the end of the element too.
                            depth--;
                            if (hiddenAtDepth == 0 && !tinyRun) {
                                MarkupCompatibilityReader.append(paragraph, run);
                            }
                        }
                        case "br" -> paragraph.append(' ');
                        default -> {
                            // Shapes, transitions, animation timings.
                        }
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    if ("p".equals(xml.getLocalName())) {
                        appendLine(text, paragraph.toString());
                        paragraph.setLength(0);
                    }
                    if (hiddenAtDepth > 0 && depth == hiddenAtDepth) {
                        hiddenAtDepth = 0;
                    }
                    if (runDepth > 0 && depth == runDepth) {
                        runDepth = 0;
                        tinyRun = false;
                    }
                    depth--;
                }
            }
        } catch (XMLStreamException e) {
            throw new UnreadableDocumentException("A slide in this presentation could not be read.", e);
        }
        appendLine(text, paragraph.toString());
        return text.toString().strip();
    }

    private static boolean isDrawing(XMLStreamReader xml) {
        return xml.getNamespaceURI() != null && DRAWING_NS.contains(xml.getNamespaceURI());
    }

    /**
     * An XML Schema boolean that is true: {@code 1} or {@code true}, whitespace
     * collapsed.
     */
    private static boolean isHidden(String value) {
        return value != null && (value.trim().equals("1") || value.trim().equalsIgnoreCase("true"));
    }

    /**
     * An XML Schema boolean that is false: {@code 0} or {@code false}, whitespace
     * collapsed. {@code show="false"} hides a slide as much as {@code show="0"}.
     */
    private static boolean isFalse(String value) {
        return value != null && (value.trim().equals("0") || value.trim().equalsIgnoreCase("false"));
    }

    /**
     * A run's {@code sz} is in hundredths of a point; one point is what no reader
     * can read.
     */
    private static boolean isTiny(String hundredths) {
        if (hundredths == null) {
            return false;
        }
        try {
            int size = Integer.parseInt(hundredths.trim());
            return size > 0 && size <= 100;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static void appendLine(StringBuilder text, String line) {
        String content = Extraction.normalize(line);
        if (!content.isEmpty()) {
            text.append(content).append('\n');
        }
    }

    private static int slideNumber(String partName) {
        Matcher matcher = SLIDE_PART.matcher(partName);
        return matcher.matches() ? Integer.parseInt(matcher.group(1)) : Integer.MAX_VALUE;
    }
}
