/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor.OutlinePart;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor.WindowPart;
import ai.labs.eddi.modules.ingestion.extract.document.Block;
import ai.labs.eddi.modules.ingestion.extract.document.BlockOptions;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentManifest;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.ingestion.extract.document.SplitStrategy;
import ai.labs.eddi.modules.ingestion.extract.document.TextBlock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A document read in parts by a background job — an outline pass and windows
 * read on their own — against a single read of the same bytes: the manifest
 * assembled from the parts is the manifest a single read gives, under every
 * split and at every window size, and a unit's text from the stored blocks is
 * the text a read of its pages gives.
 */
@DisplayName("PdfStructureExtractor — a document read in parts")
class PdfStructureExtractorPartsTest {

    private final PdfStructureExtractor extractor = new PdfStructureExtractor();

    @TempDir
    Path dir;

    private PdfWindowReader.Options reading;

    @BeforeEach
    void setUp() throws IOException {
        reading = PdfWindowReader.Options.of(Files.createDirectories(dir.resolve("scratch")), null, null);
    }

    static Stream<Arguments> documents() {
        return Stream.of(
                Arguments.of("outlined chapters", PdfFixtures.outlined(4, 6), SplitConfig.defaults()),
                Arguments.of("chapters of uneven length", PdfFixtures.chapters(1, 9, 2, 13), SplitConfig.defaults()),
                Arguments.of("no outline", PdfFixtures.plain(23), SplitConfig.defaults()),
                Arguments.of("no text", PdfFixtures.blank(12), SplitConfig.defaults()),
                Arguments.of("hostile titles", PdfFixtures.hostileTitles(), SplitConfig.defaults()),
                Arguments.of("headings only", PdfFixtures.headingsOnly(), SplitConfig.defaults()),
                Arguments.of("two columns", PdfFixtures.twoColumn(), SplitConfig.defaults()),
                Arguments.of("many headings", PdfFixtures.manyHeadings(9, 3), SplitConfig.defaults()),
                Arguments.of("named destinations", PdfFixtures.namedDestinations(), SplitConfig.defaults()),
                Arguments.of("outline loop", PdfFixtures.outlineCycle(), SplitConfig.defaults()),
                Arguments.of("outline cut into small units",
                        PdfFixtures.outlined(3, 8), new SplitConfig(SplitStrategy.OUTLINE, 3, 400, 50, 200)),
                Arguments.of("page windows", PdfFixtures.plain(17), new SplitConfig(SplitStrategy.PAGES, 4, 0, 0, 0)),
                Arguments.of("headings asked for", PdfFixtures.headingsOnly(),
                        new SplitConfig(SplitStrategy.HEADINGS, 0, 0, 0, 0)));
    }

    /** The parts a job stores, read in windows of {@code windowPages}. */
    private Parts read(Path file, int windowPages) {
        OutlinePart outline = extractor.outline(file, null, reading);
        List<WindowPart> windows = new ArrayList<>();
        for (int first = 1; first <= outline.pageCount(); first += windowPages) {
            windows.add(extractor.window(file, outline.pageCount(), first, Math.min(outline.pageCount(), first + windowPages - 1), null,
                    reading));
        }
        return new Parts(outline, windows);
    }

    private record Parts(OutlinePart outline, List<WindowPart> windows) {
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("documents")
    @DisplayName("the assembled manifest equals a single read's, at every window size and in any order")
    void sameManifest(String name, byte[] pdf, SplitConfig split) {
        Path file = PdfFixtures.writeTo(dir.resolve("doc.pdf"), pdf);
        DocumentManifest expected = extractor.manifest(pdf, "ref", split, null);

        for (int windowPages : new int[]{1, 3, 7, 50}) {
            Parts parts = read(file, windowPages);
            assertEquals(expected, extractor.assemble("ref", parts.outline(), parts.windows(), split), name + " in windows of " + windowPages);
            List<WindowPart> shuffled = new ArrayList<>(parts.windows());
            Collections.reverse(shuffled);
            assertEquals(expected, extractor.assemble("ref", parts.outline(), shuffled, split), name + " reversed, windows of " + windowPages);
        }
    }

    @Test
    @DisplayName("one set of parts serves every split: the cut is decided at assembly")
    void oneReadEverySplit() {
        byte[] pdf = PdfFixtures.outlined(5, 4);
        Parts parts = read(PdfFixtures.writeTo(dir.resolve("doc.pdf"), pdf), 6);
        for (SplitConfig split : List.of(SplitConfig.defaults(), new SplitConfig(SplitStrategy.PAGES, 3, 0, 0, 0),
                new SplitConfig(SplitStrategy.HEADINGS, 0, 0, 0, 0), new SplitConfig(SplitStrategy.OUTLINE, 0, 0, 0, 0))) {
            assertEquals(extractor.manifest(pdf, "ref", split, null), extractor.assemble("ref", parts.outline(), parts.windows(), split),
                    split.toString());
        }
    }

    @Test
    @DisplayName("overlapping windows (the window size changed between runs): each page is taken once")
    void overlappingWindows() {
        byte[] pdf = PdfFixtures.outlined(4, 6);
        Path file = PdfFixtures.writeTo(dir.resolve("doc.pdf"), pdf);
        List<WindowPart> windows = new ArrayList<>(read(file, 5).windows());
        windows.addAll(read(file, 7).windows());

        assertEquals(extractor.manifest(pdf, "ref", null, null),
                extractor.assemble("ref", extractor.outline(file, null, reading), windows, null));
    }

    @Test
    @DisplayName("all pages are measured, not only the first maxParts: no averaging warning")
    void everyPageMeasured() {
        byte[] pdf = PdfFixtures.plain(30);
        Parts parts = read(PdfFixtures.writeTo(dir.resolve("doc.pdf"), pdf), 10);
        DocumentManifest manifest = extractor.assemble("ref", parts.outline(), parts.windows(), null);

        assertEquals(30, manifest.pageCount());
        assertTrue(manifest.warnings().stream().noneMatch(w -> w.startsWith("Only the first")), manifest.warnings().toString());
    }

    @Test
    @DisplayName("an unread window counts zero, and the manifest names its pages")
    void unreadWindow() {
        byte[] pdf = PdfFixtures.plain(12);
        Parts parts = read(PdfFixtures.writeTo(dir.resolve("doc.pdf"), pdf), 5);
        List<WindowPart> windows = new ArrayList<>(parts.windows());
        windows.set(1, WindowPart.unreadable(6, 10));

        DocumentManifest manifest = extractor.assemble("ref", parts.outline(), windows, null);

        assertTrue(manifest.warnings().contains("Pages 6–10 of this PDF could not be read, so their estimates are zero and their text is missing."),
                manifest.warnings().toString());
        int tokens = manifest.units().stream().filter(u -> u.firstPage() >= 6 && u.lastPage() <= 10).mapToInt(DocumentUnit::estimatedTokens)
                .sum();
        assertEquals(0, tokens);
    }

    @Test
    @DisplayName("a page in no window refuses the assembly, so a half-processed document never answers")
    void uncoveredPage() {
        byte[] pdf = PdfFixtures.plain(12);
        Parts parts = read(PdfFixtures.writeTo(dir.resolve("doc.pdf"), pdf), 5);
        List<WindowPart> missingMiddle = List.of(parts.windows().get(0), parts.windows().get(2));

        assertThrows(IllegalArgumentException.class, () -> extractor.assemble("ref", parts.outline(), missingMiddle, null));
    }

    @Test
    @DisplayName("the outline pass reads the page count, the hash and the outline, and no page")
    void outlinePart() {
        byte[] pdf = PdfFixtures.outlined(3, 4);
        OutlinePart outline = extractor.outline(PdfFixtures.writeTo(dir.resolve("doc.pdf"), pdf), null, reading);

        DocumentManifest single = extractor.manifest(pdf, "ref", null, null);
        assertEquals(12, outline.pageCount());
        assertEquals(single.sha256(), outline.sha256());
        assertEquals(3, outline.sections().size());
        assertTrue(extractor.outline(PdfFixtures.writeTo(dir.resolve("plain.pdf"), PdfFixtures.plain(4)), null, reading).sections() == null);
    }

    @Test
    @DisplayName("an encrypted or broken file is refused by the outline pass with the reader's message")
    void unreadableFile() throws IOException {
        Path broken = Files.write(dir.resolve("broken.pdf"), "%PDF-1.7 not really".getBytes());
        assertThrows(UnreadableDocumentException.class, () -> extractor.outline(broken, null, reading));
    }

    @Test
    @DisplayName("a window outside the document is a programming error")
    void windowOutside() {
        Path file = PdfFixtures.writeTo(dir.resolve("doc.pdf"), PdfFixtures.plain(4));
        assertThrows(IllegalArgumentException.class, () -> extractor.window(file, 4, 3, 5, null, reading));
        assertThrows(IllegalArgumentException.class, () -> extractor.window(file, 4, 0, 2, null, reading));
    }

    static Stream<Arguments> units() {
        return Stream.of(
                Arguments.of("a middle unit", PdfFixtures.outlined(4, 6), 7, 12),
                Arguments.of("the whole document", PdfFixtures.chapters(1, 9, 2, 13), 1, 25),
                Arguments.of("headings and paragraphs", PdfFixtures.headingsOnly(), 1, 2),
                Arguments.of("columns", PdfFixtures.twoColumn(), 1, 1),
                Arguments.of("no text", PdfFixtures.blank(6), 2, 5));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("units")
    @DisplayName("a unit's text from the stored blocks equals a read of its pages")
    void sameText(String name, byte[] pdf, int first, int last) {
        Path file = PdfFixtures.writeTo(dir.resolve("doc.pdf"), pdf);
        DocumentUnit unit = new DocumentUnit(null, null, 1, null, first, last, 0, 0, 0, 0);
        List<Block> expected = extractor.blocks(pdf, unit, BlockOptions.textOnly(), null);

        for (int windowPages : new int[]{1, 4, 50}) {
            Parts parts = read(file, windowPages);
            List<TextBlock> stored = parts.windows().stream().flatMap(w -> w.blocks().stream()).toList();
            assertEquals(expected, PdfStructureExtractor.blocksFromText(unit, stored, parts.outline().pageCount(), null),
                    name + " in windows of " + windowPages);
        }
    }

    @Test
    @DisplayName("from stored text, the character cap stops the read with the same note as a read of the file")
    void characterCapFromText() {
        byte[] pdf = PdfFixtures.plain(8);
        Path file = PdfFixtures.writeTo(dir.resolve("doc.pdf"), pdf);
        var limits = new ExtractionLimits(120, 500, 5_000, 64, 64L * 1024 * 1024);
        DocumentUnit unit = new DocumentUnit(null, null, 1, null, 1, 8, 0, 0, 0, 0);
        Parts parts = read(file, 3);
        List<TextBlock> stored = parts.windows().stream().flatMap(w -> w.blocks().stream()).toList();

        List<Block> fromText = PdfStructureExtractor.blocksFromText(unit, stored, 8, limits);
        Block note = fromText.getLast();
        assertTrue(((TextBlock) note).text().startsWith("[The text of this part stops here"), note.toString());
        assertTrue(fromText.size() < stored.size() + 1);
    }

    @Test
    @DisplayName("from stored text, the page cap leaves the same note as a read of the file")
    void pageCapFromText() {
        byte[] pdf = PdfFixtures.plain(9);
        Path file = PdfFixtures.writeTo(dir.resolve("doc.pdf"), pdf);
        var limits = new ExtractionLimits(200_000, 4, 5_000, 64, 64L * 1024 * 1024);
        DocumentUnit unit = new DocumentUnit(null, null, 1, null, 2, 9, 0, 0, 0, 0);
        List<TextBlock> stored = read(file, 50).windows().getFirst().blocks();

        assertEquals(extractor.blocks(pdf, unit, BlockOptions.textOnly(), limits), PdfStructureExtractor.blocksFromText(unit, stored, 9, limits));
    }

    @Test
    @DisplayName("a window's text joins its blocks, pages apart")
    void windowText() {
        Parts parts = read(PdfFixtures.writeTo(dir.resolve("doc.pdf"), PdfFixtures.plain(3)), 3);
        String text = parts.windows().getFirst().text();
        assertFalse(text.isBlank());
        assertTrue(text.contains("\n\n"), text);
        assertEquals("", WindowPart.unreadable(1, 2).text());
    }
}
