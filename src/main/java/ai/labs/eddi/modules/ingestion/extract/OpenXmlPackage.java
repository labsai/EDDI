/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * The parts of a .docx, .xlsx or .pptx that carry text.
 *
 * <p>
 * All three are ZIP archives of XML, which the JDK reads on its own. Apache POI
 * would do this too, and much more — at seven extra jars and about 14 MB, built
 * on reflection and with a long history of parser CVEs. For pulling text out of
 * three known parts, the JDK's own reader is the smaller surface and the one
 * whose limits this class can state explicitly.
 *
 * <p>
 * Every bound here is load-bearing, because the file comes from whoever
 * uploaded it: a small archive can declare enormous entries (a zip bomb), an
 * entry can be repeated, and an XML document can expand entities into
 * gigabytes. Reading is capped by total decompressed bytes and by time, entity
 * expansion is off, and external entities and DTDs are refused outright.
 *
 * <p>
 * Which part is which is said by the package's relationships, not by the names,
 * so {@link #read(byte[], Predicate, Predicate, Index, ExtractionLimits)}
 * follows them. Part names are compared without regard to case, as the format
 * does.
 */
final class OpenXmlPackage {

    private static final int COPY_BUFFER = 8192;

    /**
     * Headroom over {@code maxParts} for the parts that are not pages: a workbook
     * index, a shared-string table, a presentation's slide order.
     */
    private static final int AUXILIARY_PARTS = 16;

    /**
     * How many metadata parts
     * {@link #read(byte[], Predicate, Predicate, ExtractionLimits)} keeps: two per
     * page (a relationship part and a table, say) plus the same headroom as the
     * pages get.
     */
    static int metadataCeiling(ExtractionLimits limits) {
        return 2 * limits.maxParts() + AUXILIARY_PARTS;
    }

    /**
     * How far into an archive to look for the part that names its format. The
     * marker is within the first handful of entries in every file these formats
     * produce; a file that hides it past this point is not one of them.
     */
    private static final int MAX_ENTRIES_SNIFFED = 64;

    static final String WORD_MIME = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    static final String EXCEL_MIME = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    static final String POWERPOINT_MIME = "application/vnd.openxmlformats-officedocument.presentationml.presentation";

    /** No metadata: the reader stops at the page ceiling, as it always did. */
    static final Predicate<String> NO_METADATA = name -> false;

    /** The relationships of the package itself, which name its main part. */
    static final String PACKAGE_RELATIONSHIPS = "_rels/.rels";

    private static final String CONTENT_TYPES = "[Content_Types].xml";

    private static final String RELATIONSHIPS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/";
    private static final String STRICT_RELATIONSHIPS = "http://purl.oclc.org/ooxml/officeDocument/relationships/";

    /** The namespaces of {@code r:id}, transitional and strict. */
    private static final Set<String> RELATIONSHIP_NAMESPACES = Set.of("http://schemas.openxmlformats.org/officeDocument/2006/relationships",
            "http://purl.oclc.org/ooxml/officeDocument/relationships");

    /**
     * How often an archive is walked at most: for the parts at their usual names,
     * the main part under another one, the parts it names, and the parts those
     * name. An ordinary file takes one walk.
     */
    private static final int MAX_PASSES = 4;

    /**
     * How many parts one relationship part may name; a sheet, slide or document of
     * an ordinary file names at most a few hundred. Links to the outside are not
     * counted.
     */
    private static final int MAX_RELATIONSHIPS = 20_000;

    /**
     * The longest part name, and the longest target, id or type of a relationship
     * to a part. Every target is resolved to a full name, so a long folder would be
     * held once for each.
     */
    static final int MAX_NAME = 1_024;

    private final Map<String, byte[]> parts;
    private final boolean metadataSkipped;
    private final Predicate<String> asked;
    private final Predicate<String> pagesSkipped;
    private final ExtractionBudget budget;

    private OpenXmlPackage(Map<String, byte[]> parts, boolean metadataSkipped, Predicate<String> asked, Predicate<String> pagesSkipped,
            ExtractionBudget budget) {
        this.parts = parts;
        this.metadataSkipped = metadataSkipped;
        this.asked = asked;
        this.pagesSkipped = pagesSkipped;
        this.budget = budget;
    }

    /** When the reading of this file has to end, its parts included. */
    ExtractionBudget budget() {
        return budget;
    }

    /** The parts a format needs, going by what has been read of a file so far. */
    interface Index {
        Set<String> pages(OpenXmlPackage archive);

        default Set<String> metadata(OpenXmlPackage archive) {
            return Set.of();
        }
    }

    /**
     * Reads the parts at their usual names and, when the file's relationships lead
     * to others, walks it again for exactly the parts {@code index} names. The
     * limits of {@link #read(byte[], Predicate, Predicate, ExtractionLimits)} hold
     * for each walk, so such a file may cost up to {@value #MAX_PASSES} times as
     * much.
     */
    static OpenXmlPackage read(byte[] content, Predicate<String> usual, Predicate<String> usualMetadata, Index index, ExtractionLimits limits,
                               ExtractionBudget budget) {
        OpenXmlPackage archive = read(content, usual, usualMetadata, limits, budget);
        for (int pass = 1;; pass++) {
            Set<String> pages = names(index.pages(archive));
            Set<String> metadata = names(index.metadata(archive));
            boolean metadataSettled = metadata.stream().allMatch(archive::settled);
            if (pages.stream().allMatch(archive::settled) && metadataSettled) {
                return archive;
            }
            if (pass == MAX_PASSES) {
                // What the last walk brought up is not read any more, and that is said.
                return metadataSettled ? archive : new OpenXmlPackage(archive.parts, true, archive.asked, archive.pagesSkipped, budget);
            }
            // Let go of before the next walk, which holds as much again.
            archive = null;
            archive = read(content, pages::contains, metadata.isEmpty() ? NO_METADATA : metadata::contains, limits, budget);
        }
    }

    /** Whether another walk would not change what is known of this part. */
    private boolean settled(String name) {
        return has(name) || asked.test(name) && !pagesSkipped.test(name);
    }

    /** A set of part names that compares them as the format does. */
    static Set<String> names(Collection<String> names) {
        Set<String> result = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        result.addAll(names);
        return result;
    }

    /** A relationship: its type may be missing; its target is the part's name. */
    record Relationship(String id, String type, String target) {
        /** Whether it is of this type; {@code name} is the last part of its URI. */
        boolean is(String name) {
            return (RELATIONSHIPS + name).equals(type) || (STRICT_RELATIONSHIPS + name).equals(type);
        }

        /** The same, or it does not say what it is. */
        boolean mayBe(String name) {
            return type == null || is(name);
        }
    }

    /** The name of the part that holds the relationships of {@code part}. */
    static String relationshipsOf(String part) {
        int file = part.lastIndexOf('/') + 1;
        return part.substring(0, file) + "_rels/" + part.substring(file) + ".rels";
    }

    /**
     * The relationships to other parts that {@code relationshipsPart} has, in its
     * order. A link to something outside the package, as every hyperlink of a
     * document is one, names no part and is left out.
     *
     * @throws UnreadableDocumentException
     *             when it names more than {@value #MAX_RELATIONSHIPS}
     */
    List<Relationship> relationships(String relationshipsPart) throws XMLStreamException {
        // The targets are relative to the part the relationships are of.
        String base = relationshipsPart.substring(0, relationshipsPart.lastIndexOf("_rels/"));
        List<Relationship> result = new ArrayList<>();
        try (Part reader = readerFor(part(relationshipsPart), budget)) {
            XMLStreamReader xml = reader.reader();
            while (xml.hasNext()) {
                if (xml.next() == XMLStreamConstants.START_ELEMENT && "Relationship".equals(xml.getLocalName())) {
                    String type = attribute(xml, "Type");
                    String target = attribute(xml, "Target");
                    String mode = attribute(xml, "TargetMode");
                    boolean inside = target != null && (mode == null || !"External".equalsIgnoreCase(mode.strip()));
                    if (inside) {
                        ExtractionBudget.requireShort(target, MAX_NAME);
                    }
                    String part = inside ? resolve(base, target) : null;
                    if (part == null) {
                        continue;
                    }
                    if (result.size() >= MAX_RELATIONSHIPS) {
                        throw new UnreadableDocumentException("A part of this file refers to more than " + MAX_RELATIONSHIPS
                                + " others, which is more than one document may have.");
                    }
                    budget.charge(ExtractionBudget.ENTRY);
                    result.add(new Relationship(budget.keep(attribute(xml, "Id"), MAX_NAME),
                            type == null ? null : budget.keep(type.strip(), MAX_NAME), budget.keep(part, 2 * MAX_NAME)));
                }
            }
        }
        return result;
    }

    /**
     * The document's main part: the one the package's relationships name, or
     * {@code usualName} in a package without any. Null when they name none.
     */
    String mainPart(String usualName) {
        if (!has(PACKAGE_RELATIONSHIPS)) {
            return usualName;
        }
        try {
            return relationships(PACKAGE_RELATIONSHIPS).stream()
                    .filter(relationship -> relationship.is("officeDocument"))
                    .map(Relationship::target).findFirst().orElse(null);
        } catch (XMLStreamException e) {
            throw new UnreadableDocumentException("This file does not say which of its parts is the document.", e);
        }
    }

    /**
     * A relationship target, relative to {@code baseDirectory}
     * ({@code ../tables/table1.xml} from {@code xl/worksheets/}) or absolute from
     * the package root; null when it climbs out of the package.
     */
    private static String resolve(String baseDirectory, String target) {
        String trimmed = target.strip();
        String path = trimmed.startsWith("/") ? trimmed.substring(1) : baseDirectory + trimmed;
        List<String> steps = new ArrayList<>();
        for (String step : path.split("/")) {
            if (step.isEmpty() || ".".equals(step)) {
                continue;
            }
            if (!"..".equals(step)) {
                steps.add(step);
            } else if (steps.isEmpty()) {
                return null;
            } else {
                steps.remove(steps.size() - 1);
            }
        }
        return steps.isEmpty() ? null : String.join("/", steps);
    }

    /**
     * Reads the parts whose names the predicate accepts.
     *
     * @throws UnreadableDocumentException
     *             when the bytes are not a readable archive, or the archive
     *             decompresses past the limit
     */
    static OpenXmlPackage read(byte[] content, Predicate<String> wanted, ExtractionLimits limits) {
        return read(content, wanted, NO_METADATA, limits, ExtractionBudget.after(limits.maxDuration(), "file"));
    }

    /**
     * {@link #read(byte[], Predicate, ExtractionLimits)}, also keeping the parts
     * {@code metadata} accepts — a sheet's relationships, its tables — on a count
     * of their own ({@link #metadataCeiling}), so that metadata cannot use up the
     * room of the pages: once that count is reached, further metadata is skipped
     * (and {@link #metadataSkipped} says so) and the pages are still read. Past the
     * page ceiling the archive is still walked for metadata, under the same byte
     * budget, because a part that comes after the pages may belong to one of them.
     */
    static OpenXmlPackage read(byte[] content, Predicate<String> wanted, Predicate<String> metadata, ExtractionLimits limits,
                               ExtractionBudget budget) {
        Map<String, byte[]> parts = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        long unpackLeft = limits.maxUncompressedBytes();
        int partCeiling = limits.maxParts() + AUXILIARY_PARTS;
        int metadataLeft = metadataCeiling(limits);
        int pages = 0;
        boolean skipped = false;

        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(content))) {
            ZipEntry entry;
            byte[] buffer = new byte[COPY_BUFFER];
            while ((entry = zip.getNextEntry()) != null && (pages < partCeiling || metadata != NO_METADATA)) {
                budget.check();
                ExtractionBudget.requireShort(entry.getName(), MAX_NAME);
                boolean isPage = pages < partCeiling && wanted.test(entry.getName());
                boolean isMetadata = !isPage && !wanted.test(entry.getName()) && metadata.test(entry.getName());
                if (isMetadata && metadataLeft <= 0) {
                    skipped = true;
                    isMetadata = false;
                }
                if (entry.isDirectory() || (!isPage && !isMetadata)) {
                    // Drained through the same accounting rather than skipped. Moving
                    // to the next entry inflates the rest of this one anyway, so a
                    // file whose first entry deflates a thousand to one would cost
                    // gigabytes of CPU per read with the budget untouched — an entry
                    // nobody wanted was the cheapest place to hide a zip bomb.
                    unpackLeft = drain(zip, buffer, unpackLeft, limits, budget);
                    continue;
                }
                if (parts.containsKey(entry.getName())) {
                    // A real Office file names each part once. Two entries under one
                    // name means two readers can disagree about the contents, which is
                    // how a file gets past review saying one thing and ingests another.
                    throw new UnreadableDocumentException(
                            "This file contains the same part twice (" + entry.getName() + ") and was not read.");
                }
                ByteArrayOutputStream part = new ByteArrayOutputStream();
                unpackLeft = copy(zip, buffer, unpackLeft, limits, part, budget);
                parts.put(entry.getName(), part.toByteArray());
                if (isPage) {
                    pages++;
                } else {
                    metadataLeft--;
                }
            }
        } catch (UnreadableDocumentException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new UnreadableDocumentException("This file could not be read as an Office document.", e);
        }
        // At the ceiling the pages after it were not kept, so nothing is known of them.
        boolean full = pages >= partCeiling;
        return new OpenXmlPackage(parts, skipped, name -> wanted.test(name) || metadata.test(name), name -> full && wanted.test(name),
                budget);
    }

    /**
     * Whether a metadata part was left unread because there were more than
     * {@link #metadataCeiling} of them: its absence then proves nothing.
     */
    boolean metadataSkipped() {
        return metadataSkipped;
    }

    /**
     * Reads an entry to its end without keeping it, charging what it produced to
     * the budget.
     *
     * <p>
     * The declared sizes in a ZIP header are not evidence of anything; this is what
     * the entry actually decompressed to.
     */
    private static long drain(ZipInputStream zip, byte[] buffer, long unpackLeft, ExtractionLimits limits, ExtractionBudget budget)
            throws IOException {

        return copy(zip, buffer, unpackLeft, limits, OutputStream.nullOutputStream(), budget);
    }

    /** Writes an entry to {@code out}; returns what is left of the budget. */
    private static long copy(ZipInputStream zip, byte[] buffer, long unpackLeft, ExtractionLimits limits, OutputStream out,
                             ExtractionBudget budget)
            throws IOException {
        long remaining = unpackLeft;
        int read;
        while ((read = zip.read(buffer)) != -1) {
            budget.check();
            remaining -= read;
            budget.unpacked(read);
            if (remaining < 0) {
                throw tooLarge(limits);
            }
            out.write(buffer, 0, read);
        }
        return remaining;
    }

    private static UnreadableDocumentException tooLarge(ExtractionLimits limits) {
        return new UnreadableDocumentException("This file expands to more than "
                + (limits.maxUncompressedBytes() / (1024 * 1024)) + " MB and was not read.");
    }

    /**
     * Which Office format an archive actually is, from the content type of its main
     * part or, when that says nothing, from the parts it contains.
     *
     * <p>
     * The name and the declared MIME type are both the uploader's word for it, and
     * all three formats are ZIPs, so neither distinguishes them. The contents do: a
     * spreadsheet has an {@code xl/} tree whatever the file is called.
     *
     * @return the MIME type, or null when the archive is not an Office document
     */
    static String detectOfficeFormat(byte[] content, ExtractionLimits limits) {
        // Moving to the next entry inflates the current one, so this runs under the
        // same budget the full read does. It happens inside an upload request, which is
        // exactly where an unbounded inflate hurts most.
        Map<String, byte[]> index = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        String byName = null;
        long unpackLeft = limits.maxUncompressedBytes();
        ExtractionBudget budget = ExtractionBudget.after(limits.maxDuration(), "file");
        byte[] buffer = new byte[COPY_BUFFER];
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(content))) {
            ZipEntry entry;
            int inspected = 0;
            while ((entry = zip.getNextEntry()) != null && inspected++ < MAX_ENTRIES_SNIFFED) {
                String name = entry.getName();
                if (CONTENT_TYPES.equalsIgnoreCase(name) || PACKAGE_RELATIONSHIPS.equalsIgnoreCase(name)) {
                    ByteArrayOutputStream part = new ByteArrayOutputStream();
                    unpackLeft = copy(zip, buffer, unpackLeft, limits, part, budget);
                    index.putIfAbsent(name, part.toByteArray());
                    String declared = index.size() == 2 ? declaredFormat(index, budget) : null;
                    if (declared != null) {
                        return declared;
                    }
                } else {
                    byName = byName == null ? formatOfName(name) : byName;
                    unpackLeft = drain(zip, buffer, unpackLeft, limits, budget);
                }
                if (index.size() == 2 && byName != null) {
                    return byName;
                }
            }
        } catch (UnreadableDocumentException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            return byName;
        }
        return byName;
    }

    private static String formatOfName(String name) {
        if (name.startsWith("word/")) {
            return WORD_MIME;
        }
        if (name.startsWith("xl/")) {
            return EXCEL_MIME;
        }
        return name.startsWith("ppt/") ? POWERPOINT_MIME : null;
    }

    /** The format the content type of the main part names, or null. */
    private static String declaredFormat(Map<String, byte[]> index, ExtractionBudget budget) {
        OpenXmlPackage archive = new OpenXmlPackage(index, false, index::containsKey, name -> false, budget);
        try (Part reader = readerFor(archive.part(CONTENT_TYPES), budget)) {
            String main = archive.mainPart(null);
            if (main == null) {
                return null;
            }
            String extension = main.substring(main.lastIndexOf('.') + 1);
            String byExtension = null;
            XMLStreamReader xml = reader.reader();
            while (xml.hasNext()) {
                if (xml.next() != XMLStreamConstants.START_ELEMENT) {
                    continue;
                }
                String type = attribute(xml, "ContentType");
                if ("Override".equals(xml.getLocalName()) && ("/" + main).equalsIgnoreCase(attribute(xml, "PartName"))) {
                    return formatOfContentType(type);
                }
                if ("Default".equals(xml.getLocalName()) && extension.equalsIgnoreCase(attribute(xml, "Extension"))) {
                    byExtension = formatOfContentType(type);
                }
            }
            return byExtension;
        } catch (XMLStreamException e) {
            return null;
        }
    }

    /** Main parts only, with and without macros, documents and templates. */
    private static String formatOfContentType(String contentType) {
        String type = contentType == null ? "" : contentType.strip().toLowerCase(Locale.ROOT);
        if (!type.endsWith("main+xml")) {
            return null;
        }
        if (type.contains("wordprocessingml") || type.contains("ms-word")) {
            return WORD_MIME;
        }
        if (type.contains("spreadsheetml") || type.contains("ms-excel")) {
            return EXCEL_MIME;
        }
        return type.contains("presentationml") || type.contains("ms-powerpoint") ? POWERPOINT_MIME : null;
    }

    boolean has(String part) {
        return part != null && parts.containsKey(part);
    }

    byte[] part(String name) {
        return parts.get(name);
    }

    Map<String, byte[]> parts() {
        return parts;
    }

    /**
     * A reader for one part, with entity expansion and DTDs disabled — an Office
     * file is third-party XML, and the billion-laughs attack is older than the
     * format. It reports what the application would read
     * ({@link MarkupCompatibilityReader}).
     * <p>
     * The reader stops when {@code budget} is spent: between two events, and —
     * since one event can take in most of a file, such as an element with a million
     * attributes — whenever the parser asks for more of the part.
     */
    static Part readerFor(byte[] xml, ExtractionBudget budget) throws XMLStreamException {
        XMLInputFactory factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, Boolean.FALSE);
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, Boolean.FALSE);
        // In pieces, not one string per text: MarkupCompatibilityReader.getElementText
        // joins them, and keeps only so much.
        factory.setProperty(XMLInputFactory.IS_COALESCING, Boolean.FALSE);
        PartInput in = new PartInput(xml, budget);
        return new Part(new MarkupCompatibilityReader(factory.createXMLStreamReader(in), in, budget));
    }

    /**
     * What the parser may take in for one event. It holds a tag with all its
     * attributes in memory, at two bytes a character and more while that grows.
     */
    static final int MAX_EVENT_BYTES = 8 * 1024 * 1024;

    /**
     * A part's bytes, given out while there is budget left, and only so many
     * between two events. That bounds what the parser holds for one, in any
     * encoding.
     */
    static final class PartInput extends ByteArrayInputStream {
        private final ExtractionBudget budget;
        private int sinceEvent;

        private PartInput(byte[] bytes, ExtractionBudget budget) {
            super(bytes);
            this.budget = budget;
        }

        @Override
        public int read(byte[] target, int offset, int length) {
            budget.checkAllocated();
            int read = super.read(target, offset, Math.min(length, COPY_BUFFER));
            sinceEvent += Math.max(0, read);
            if (sinceEvent > MAX_EVENT_BYTES) {
                throw new UnreadableDocumentException("This file is damaged: one element of it takes more than "
                        + (MAX_EVENT_BYTES / (1024 * 1024)) + " MB.");
            }
            return read;
        }

        /** The parser has returned an event, and keeps nothing of it. */
        void eventRead() {
            sinceEvent = 0;
        }
    }

    /** {@link XMLStreamReader} predates try-with-resources; this closes it. */
    record Part(XMLStreamReader reader) implements AutoCloseable {
        @Override
        public void close() throws XMLStreamException {
            reader.close();
        }
    }

    /**
     * The value of the {@code r:id} attribute — the relationship this element
     * points at.
     *
     * <p>
     * Not {@link #attribute}: {@code <p:sldId id="256" r:id="rId2"/>} carries two
     * attributes whose local name is {@code id}, and taking the first gives the
     * slide's own number instead of the relationship. That reads as a deck whose
     * index points nowhere, so the index is ignored and the slides come back in
     * part-name order — the exact thing reading the index was for.
     */
    static String relationshipId(XMLStreamReader xml) {
        for (int i = 0; i < xml.getAttributeCount(); i++) {
            if ("id".equals(xml.getAttributeLocalName(i)) && RELATIONSHIP_NAMESPACES.contains(String.valueOf(xml.getAttributeNamespace(i)))) {
                return xml.getAttributeValue(i);
            }
        }
        return null;
    }

    /**
     * The value of the element's own attribute: written without a prefix, or in the
     * namespace of the element, as WordprocessingML writes them. One of another
     * namespace is a different attribute, whatever its name.
     */
    static String attribute(XMLStreamReader xml, String name) {
        String plain = null;
        String qualified = null;
        for (int i = 0; i < xml.getAttributeCount(); i++) {
            if (name.equals(xml.getAttributeLocalName(i))) {
                String namespace = xml.getAttributeNamespace(i);
                if (namespace == null || namespace.isEmpty()) {
                    plain = xml.getAttributeValue(i);
                } else if (namespace.equals(xml.getNamespaceURI())) {
                    qualified = xml.getAttributeValue(i);
                }
            }
        }
        boolean qualifiedFirst = WordTextExtractor.isWordprocessing(xml);
        String first = qualifiedFirst ? qualified : plain;
        return first != null ? first : qualifiedFirst ? plain : qualified;
    }
}
