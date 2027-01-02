/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import javax.xml.stream.util.StreamReaderDelegate;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.StringTokenizer;
import java.util.stream.Stream;

/**
 * An Office part as the application reads it (markup compatibility, ISO/IEC
 * 29500-3). Of an {@code mc:AlternateContent} only one branch is reported: the
 * first {@code Choice} whose {@code Requires} are all understood, otherwise the
 * {@code Fallback}. An element of a namespace declared {@code mc:Ignorable} and
 * not understood is left out with its content, or without it when
 * {@code mc:ProcessContent} names the element.
 * <p>
 * An extension list ({@code extLst}) is left out too: what stands in it is data
 * for an application, not content of the document.
 * <p>
 * Which namespaces are understood depends on the application, so it follows
 * from the part's root element.
 * <p>
 * Every part is read through here, so this is also where the time and the
 * statements an author may make are bounded: the {@link ExtractionBudget} is
 * asked between events, and a part with more prefixes in one
 * {@code mc:Ignorable} or {@code mc:ProcessContent} than {@value #MAX_WORDS},
 * or with more than {@value #MAX_DECLARATIONS} namespace declarations in scope,
 * is refused. The parser answers what a prefix means by going through all
 * declarations in scope, so without those caps one element of a small file
 * costs hours.
 */
final class MarkupCompatibilityReader extends StreamReaderDelegate {

    /**
     * Prefixes one attribute may list. Word writes about ten, once per part.
     */
    static final int MAX_WORDS = 256;

    /**
     * Namespace declarations in scope at any point. Office declares some forty on
     * the root element; a generator that repeats them on every level stays far
     * below this too.
     */
    static final int MAX_DECLARATIONS = 1_000;

    /**
     * Characters of one element's text that are kept: far more than any document's
     * limit, and far less than an archive may unpack to.
     */
    static final int MAX_TEXT = 4_000_000;

    /**
     * The longest namespace URI, prefix or name that is looked at. Office's own are
     * below 100.
     */
    static final int MAX_NAME = 1_000;

    /** Events between two looks at the clock. */
    private static final int EVENTS_PER_DEADLINE_CHECK = 256;

    private static final String MC_NS = "http://schemas.openxmlformats.org/markup-compatibility/2006";

    private static final Set<String> SHARED = namespaces("http://schemas.openxmlformats.org/",
            "wordprocessingml/2006/main", "spreadsheetml/2006/main", "presentationml/2006/main", "drawingml/2006/main", "drawingml/2006/chart",
            "drawingml/2006/chartDrawing", "drawingml/2006/diagram", "drawingml/2006/picture", "drawingml/2006/wordprocessingDrawing",
            "drawingml/2006/spreadsheetDrawing", "drawingml/2006/lockedCanvas", "drawingml/2006/compatibility", "officeDocument/2006/math",
            "officeDocument/2006/relationships", "http://purl.oclc.org/ooxml/wordprocessingml/main",
            "http://purl.oclc.org/ooxml/spreadsheetml/main", "http://purl.oclc.org/ooxml/presentationml/main",
            "http://purl.oclc.org/ooxml/drawingml/main", "http://purl.oclc.org/ooxml/drawingml/chart",
            "http://purl.oclc.org/ooxml/drawingml/chartDrawing", "http://purl.oclc.org/ooxml/drawingml/diagram",
            "http://purl.oclc.org/ooxml/drawingml/picture", "http://purl.oclc.org/ooxml/drawingml/wordprocessingDrawing",
            "http://purl.oclc.org/ooxml/drawingml/spreadsheetDrawing", "http://purl.oclc.org/ooxml/officeDocument/math",
            "http://purl.oclc.org/ooxml/officeDocument/relationships", "urn:schemas-microsoft-com:vml",
            "urn:schemas-microsoft-com:office:office", "http://schemas.microsoft.com/office/drawing/2007/8/2/chart",
            "http://schemas.microsoft.com/office/drawing/2008/diagram", "http://schemas.microsoft.com/office/drawing/2010/main",
            "http://schemas.microsoft.com/office/drawing/2010/diagram", "http://schemas.microsoft.com/office/drawing/2010/slicer",
            "http://schemas.microsoft.com/office/drawing/2012/chart", "http://schemas.microsoft.com/office/drawing/2012/chartStyle",
            "http://schemas.microsoft.com/office/drawing/2012/timeslicer", "http://schemas.microsoft.com/office/drawing/2014/main",
            "http://schemas.microsoft.com/office/drawing/2014/chartex", "http://schemas.microsoft.com/office/drawing/2015/9/8/chartex",
            "http://schemas.microsoft.com/office/drawing/2015/10/21/chartex", "http://schemas.microsoft.com/office/drawing/2016/5/9/chartex",
            "http://schemas.microsoft.com/office/drawing/2016/5/10/chartex", "http://schemas.microsoft.com/office/drawing/2016/5/11/chartex",
            "http://schemas.microsoft.com/office/drawing/2016/5/12/chartex", "http://schemas.microsoft.com/office/drawing/2016/5/13/chartex",
            "http://schemas.microsoft.com/office/drawing/2016/5/14/chartex", "http://schemas.microsoft.com/office/drawing/2016/SVG/main",
            "http://schemas.microsoft.com/office/drawing/2016/ink", "http://schemas.microsoft.com/office/drawing/2017/model3d",
            "http://schemas.microsoft.com/office/drawing/2017/decorative", "http://schemas.microsoft.com/ink/2010/main",
            "http://www.w3.org/2003/InkML");

    private static final Set<String> WORD = namespaces("http://schemas.microsoft.com/office/word/", "2006/wordml", "2010/wordml", "2012/wordml",
            "2015/wordml/symex", "2016/wordml/cid", "2018/wordml", "2018/wordml/cex", "2020/wordml/sdtdatahash", "2020/wordml/sdtformatlock",
            "2023/wordml/word16du", "2024/wordml/sdtformatlock", "2010/wordprocessingDrawing", "2010/wordprocessingShape",
            "2010/wordprocessingGroup", "2010/wordprocessingCanvas", "2010/wordprocessingInk", "2012/wordprocessingDrawing",
            "urn:schemas-microsoft-com:office:word");

    private static final Set<String> POWERPOINT = namespaces("http://schemas.microsoft.com/office/powerpoint/", "2010/main", "2012/main",
            "2013/main/command", "2015/main", "2015/10/main", "2016/slidezoom", "2016/sectionzoom", "2016/summaryzoom", "2018/4/main",
            "2018/8/main", "2019/9/main/command", "urn:schemas-microsoft-com:office:powerpoint");

    private static final Set<String> EXCEL = namespaces("http://schemas.microsoft.com/office/spreadsheetml/", "2009/9/main", "2009/9/ac",
            "2010/11/main", "2010/11/ac", "2014/revision", "2014/11/main", "2015/revision2", "2016/revision3", "2016/revision5", "2016/revision6",
            "2016/revision9", "2016/revision10", "2017/richdata", "2017/richdata2", "2017/dynamicarray", "2018/threadedcomments",
            "2018/calcfeatures", "2019/extlinksprops", "2020/richdatawebimage", "2020/threadedcomments2",
            "urn:schemas-microsoft-com:office:excel");

    /** An open element that states nothing about compatibility. */
    private static final Element PLAIN = new Element(false, false, Set.of(), Set.of());

    /**
     * An element's name. Two references, not one joined string: a file can bind a
     * prefix to a long URI and then list hundreds of names of it on every level.
     */
    private record Name(String namespace, String localName) {
    }

    /** What an open element states for its content. */
    private static final class Element {
        /** Not reported itself, only its content. */
        private final boolean unwrapped;
        private final boolean alternatives;
        private final Set<String> ignorable;
        private final Set<Name> processed;
        private boolean chosen;

        private Element(boolean unwrapped, boolean alternatives, Set<String> ignorable, Set<Name> processed) {
            this.unwrapped = unwrapped;
            this.alternatives = alternatives;
            this.ignorable = ignorable;
            this.processed = processed;
        }

        /** What holding these statements costs while the element is open. */
        private long kept() {
            long names = (long) ExtractionBudget.ENTRY * (ignorable.size() + 2L * processed.size());
            for (Name name : processed) {
                names += name.localName.length();
            }
            return names;
        }
    }

    private final Deque<Element> open = new ArrayDeque<>();
    /** How many open elements declare each namespace ignorable. */
    private final Map<String, Integer> ignorable = new HashMap<>();
    /** The same for the element names whose content is processed. */
    private final Map<Name, Integer> processed = new HashMap<>();
    private Set<String> application;
    private final ExtractionBudget budget;
    private final OpenXmlPackage.PartInput input;
    private int events;
    /** How many namespaces each open element declares, left out or not. */
    private final Deque<Integer> declarations = new ArrayDeque<>();
    private int declared;

    MarkupCompatibilityReader(XMLStreamReader reader, OpenXmlPackage.PartInput input, ExtractionBudget budget) {
        super(reader);
        this.input = input;
        this.budget = budget;
    }

    /** {@code names} below {@code base}; a full URI stands for itself. */
    private static Set<String> namespaces(String base, String... names) {
        Set<String> result = new HashSet<>();
        for (String name : names) {
            result.add(name.contains(":") ? name : base + name);
        }
        return Set.copyOf(result);
    }

    @Override
    public int next() throws XMLStreamException {
        while (true) {
            int event = advance();
            if (event == XMLStreamConstants.START_ELEMENT) {
                Element element = opened();
                if (element == null) {
                    skipElement();
                    continue;
                }
                open.push(element);
                count(element, 1);
                if (element.unwrapped) {
                    continue;
                }
            } else if (event == XMLStreamConstants.END_ELEMENT) {
                Element element = open.pop();
                count(element, -1);
                if (element.unwrapped) {
                    continue;
                }
            }
            return event;
        }
    }

    /** The parser's next event, counted against the time and the declarations. */
    private int advance() throws XMLStreamException {
        if (++events % EVENTS_PER_DEADLINE_CHECK == 0) {
            budget.checkAllocated();
        }
        int event = super.next();
        input.eventRead();
        if (event == XMLStreamConstants.START_ELEMENT) {
            int here = getNamespaceCount();
            declarations.push(here);
            declared += here;
            if (declared > MAX_DECLARATIONS) {
                throw new UnreadableDocumentException("This file is damaged: a part of it declares more than " + MAX_DECLARATIONS
                        + " namespaces at once.");
            }
            for (int i = 0; i < here; i++) {
                ExtractionBudget.requireShort(getNamespaceURI(i), MAX_NAME);
                ExtractionBudget.requireShort(getNamespacePrefix(i), MAX_NAME);
            }
        } else if (event == XMLStreamConstants.END_ELEMENT) {
            declared -= declarations.pop();
        }
        return event;
    }

    /** As specified, but through {@link #next()}, so that it sees the same part. */
    @Override
    public String getElementText() throws XMLStreamException {
        if (getEventType() != XMLStreamConstants.START_ELEMENT) {
            throw new XMLStreamException("Not at the start of an element", getLocation());
        }
        StringBuilder text = new StringBuilder();
        int event;
        while ((event = next()) != XMLStreamConstants.END_ELEMENT) {
            switch (event) {
                case XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA, XMLStreamConstants.SPACE, XMLStreamConstants.ENTITY_REFERENCE ->
                    append(text, getText());
                case XMLStreamConstants.PROCESSING_INSTRUCTION, XMLStreamConstants.COMMENT -> {
                    // Not text.
                }
                default -> throw new XMLStreamException("Unexpected content in a text element", getLocation());
            }
        }
        return text.toString();
    }

    /**
     * Adds to text that is being collected, up to {@link #MAX_TEXT} and without
     * cutting a character in two.
     */
    static void append(StringBuilder text, String more) {
        int room = MAX_TEXT - text.length();
        if (more != null && room > 0) {
            int end = Math.min(room, more.length());
            if (end < more.length() && Character.isHighSurrogate(more.charAt(end - 1))) {
                end--;
            }
            text.append(more, 0, end);
        }
    }

    /** The element that starts here, or null to leave it out with its content. */
    private Element opened() {
        String namespace = getNamespaceURI();
        if (application == null) {
            application = applicationOf(namespace);
        }
        Element parent = open.peek();
        if (MC_NS.equals(namespace)) {
            if ("AlternateContent".equals(getLocalName())) {
                return stated(true, true);
            }
            boolean branch = parent != null && parent.alternatives && !parent.chosen
                    && ("Fallback".equals(getLocalName()) || "Choice".equals(getLocalName()) && understandsAll(getAttributeValue(null, "Requires")));
            if (!branch) {
                return null;
            }
            parent.chosen = true;
            return stated(true, false);
        }
        if (parent != null && parent.alternatives) {
            return null;
        }
        if ("extLst".equals(getLocalName()) && SHARED.contains(String.valueOf(namespace))) {
            return null;
        }
        Element element = stated(false, false);
        if (namespace == null || understands(namespace) || !ignorable.containsKey(namespace) && !element.ignorable.contains(namespace)) {
            return element;
        }
        boolean keepContent = Stream.of(new Name(namespace, getLocalName()), new Name(namespace, "*"))
                .anyMatch(name -> processed.containsKey(name) || element.processed.contains(name));
        return keepContent ? new Element(true, false, element.ignorable, element.processed) : null;
    }

    private Element stated(boolean unwrapped, boolean alternatives) {
        String ignorableHere = getAttributeValue(MC_NS, "Ignorable");
        String processedHere = getAttributeValue(MC_NS, "ProcessContent");
        if (!unwrapped && ignorableHere == null && processedHere == null) {
            return PLAIN;
        }
        Set<String> namespaces = new HashSet<>();
        for (String prefix : words(ignorableHere)) {
            String namespace = getNamespaceURI(prefix);
            if (namespace != null) {
                namespaces.add(namespace);
            }
        }
        Set<Name> names = new HashSet<>();
        // Many names of few prefixes: each prefix is looked up once.
        Map<String, Optional<String>> byPrefix = new HashMap<>();
        for (String qualified : words(processedHere)) {
            int colon = qualified.indexOf(':');
            String namespace = colon <= 0
                    ? null
                    : byPrefix.computeIfAbsent(qualified.substring(0, colon), prefix -> Optional.ofNullable(getNamespaceURI(prefix)))
                            .orElse(null);
            if (namespace != null) {
                names.add(new Name(namespace, qualified.substring(colon + 1)));
            }
        }
        return new Element(unwrapped, alternatives, namespaces, names);
    }

    private void count(Element element, int change) {
        budget.charge(change * element.kept());
        element.ignorable.forEach(namespace -> ignorable.merge(namespace, change, MarkupCompatibilityReader::sum));
        element.processed.forEach(name -> processed.merge(name, change, MarkupCompatibilityReader::sum));
    }

    /** Null at zero, which takes the entry out of the map. */
    private static Integer sum(Integer count, Integer change) {
        int sum = count + change;
        return sum == 0 ? null : Integer.valueOf(sum);
    }

    private void skipElement() throws XMLStreamException {
        int depth = 1;
        while (depth > 0) {
            int event = advance();
            if (event == XMLStreamConstants.START_ELEMENT) {
                depth++;
            } else if (event == XMLStreamConstants.END_ELEMENT) {
                depth--;
            }
        }
    }

    private boolean understandsAll(String prefixes) {
        Set<String> required = words(prefixes);
        return !required.isEmpty() && required.stream().allMatch(prefix -> understands(getNamespaceURI(prefix)));
    }

    private boolean understands(String namespace) {
        return namespace != null && (SHARED.contains(namespace) || application.contains(namespace));
    }

    private static Set<String> applicationOf(String rootNamespace) {
        if (rootNamespace == null) {
            return Set.of();
        }
        if (rootNamespace.contains("/wordprocessingml/")) {
            return WORD;
        }
        if (rootNamespace.contains("/presentationml/")) {
            return POWERPOINT;
        }
        return rootNamespace.contains("/spreadsheetml/") ? EXCEL : Set.of();
    }

    /**
     * The distinct words of an attribute, so that a repeated prefix is looked up
     * once.
     */
    private static Set<String> words(String value) {
        if (value == null) {
            return Set.of();
        }
        Set<String> words = new LinkedHashSet<>();
        // One at a time: a list of half a million words is never built.
        StringTokenizer tokens = new StringTokenizer(value);
        for (int count = 1; tokens.hasMoreTokens(); count++) {
            if (count > MAX_WORDS) {
                throw new UnreadableDocumentException("This file is damaged: one of its elements lists more than " + MAX_WORDS
                        + " names to ignore or process.");
            }
            String word = tokens.nextToken();
            ExtractionBudget.requireShort(word, MAX_NAME);
            words.add(word);
        }
        return words;
    }
}
