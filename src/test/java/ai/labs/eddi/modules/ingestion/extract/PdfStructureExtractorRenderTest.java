/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor.PagesTooLargeException;
import ai.labs.eddi.modules.ingestion.extract.document.Block;
import ai.labs.eddi.modules.ingestion.extract.document.BlockOptions;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import ai.labs.eddi.modules.ingestion.extract.document.ExtractedImage;
import ai.labs.eddi.modules.ingestion.extract.document.ImageBlock;
import ai.labs.eddi.modules.ingestion.extract.document.ImageSink;
import ai.labs.eddi.modules.ingestion.extract.document.NoteBlock;
import ai.labs.eddi.modules.ingestion.extract.document.RenderTime;
import ai.labs.eddi.modules.ingestion.extract.document.TextBlock;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

@DisplayName("PdfStructureExtractor.blocks with renders: what is rendered, where it stands, and the caps")
class PdfStructureExtractorRenderTest {

    private final PdfStructureExtractor extractor = new PdfStructureExtractor();

    /**
     * Keeps everything it is handed; answers {@code has} for the ids it is told.
     */
    private static final class Sink implements ImageSink {
        final List<ExtractedImage> accepted = new ArrayList<>();
        final Set<String> known;
        int timeouts;
        int cuts;
        Duration had = Duration.ZERO;

        @Override
        public Duration renderTimeHad(int page) {
            return had;
        }

        Sink(Set<String> known) {
            this.known = known;
        }

        @Override
        public Kept accept(ExtractedImage image) {
            accepted.add(image);
            return Kept.KEPT;
        }

        @Override
        public boolean has(String imageId, int renderDpi) {
            return known.contains(imageId);
        }

        @Override
        public void renderCut(int page, Duration had, boolean alone, Duration given) {
            cuts++;
            timeouts += alone ? 1 : 0;
        }
    }

    private static BlockOptions.Renders renders(BlockOptions.Pages pages, boolean tables, int maxRenders, Duration timeout, String unavailable,
                                                ImageSink sink) {
        return new BlockOptions.Renders(pages, tables, 72, 1568, 40_000_000, maxRenders, timeout, unavailable, sink);
    }

    @Test
    @DisplayName("reading used up the turn's share: nothing is rendered, and nothing is recorded against a page")
    void turnOverByTheTimeRenderingStarts() {
        var sink = new Sink(Set.of());
        // Counted when the read was planned: the whole limit. The end has passed since.
        var time = new RenderTime(Duration.ofSeconds(30), Duration.ofSeconds(30), Instant.now().minusSeconds(1));
        var renders = new BlockOptions.Renders(BlockOptions.Pages.SCANNED, false, 72, 1568, 40_000_000, 30, time, null, null, sink);
        var blocks = read(RenderFixtures.textThenScan(), 2, BlockOptions.of(null, renders));
        assertTrue(sink.accepted.isEmpty(), "rendered past the turn's share");
        assertEquals(0, sink.cuts);
        assertEquals(1, placeholders(blocks).size(), blocks.toString());
        assertTrue(placeholders(blocks).getFirst().contains(PdfStructureExtractor.RENDER_NO_TIME), placeholders(blocks).toString());
    }

    private List<Block> read(byte[] pdf, int pages, BlockOptions options) {
        return extractor.blocks(pdf, new DocumentUnit(null, null, 1, null, 1, pages, 0, 0, 0, 0), options, ExtractionLimits.defaults());
    }

    private static List<ImageBlock> images(List<Block> blocks) {
        return blocks.stream().filter(ImageBlock.class::isInstance).map(ImageBlock.class::cast).toList();
    }

    private static List<String> placeholders(List<Block> blocks) {
        return blocks.stream().filter(TextBlock.class::isInstance).map(b -> ((TextBlock) b).text())
                .filter(t -> t.startsWith("[Image on page ")).toList();
    }

    @Test
    @DisplayName("NONE without table regions renders nothing, though the sink would take it")
    void noneRendersNothing() {
        var sink = new Sink(Set.of());
        var blocks = read(RenderFixtures.ruledTable(), 1,
                BlockOptions.of(null, renders(BlockOptions.Pages.NONE, false, 30, Duration.ofSeconds(30), null, sink)));
        assertTrue(images(blocks).isEmpty());
        assertTrue(sink.accepted.isEmpty());
        assertTrue(placeholders(blocks).isEmpty());
    }

    @Test
    @DisplayName("SCANNED renders the page without text whole, and only it; its embedded image is not taken as well")
    void scannedPage() {
        var sink = new Sink(Set.of());
        var embedded = new BlockOptions.Images(20, 1568, 48, 40_000_000, Set.of(), sink);
        var blocks = read(RenderFixtures.textThenScan(), 2,
                BlockOptions.of(embedded, renders(BlockOptions.Pages.SCANNED, false, 30, Duration.ofSeconds(60), null, sink)));
        var images = images(blocks);
        assertEquals(1, images.size(), blocks.toString());
        ImageBlock page = images.getFirst();
        assertEquals("p-2", page.imageId());
        assertEquals(2, page.page());
        assertEquals(ImageBlock.Origin.PAGE_RENDER, page.origin());
        assertEquals(1, sink.accepted.size());
        ExtractedImage stored = sink.accepted.getFirst();
        assertEquals(ImageBlock.Origin.PAGE_RENDER, stored.origin());
        assertEquals(72, stored.renderDpi());
        assertEquals(612, stored.width());
        assertEquals(page.w(), stored.width());
    }

    @Test
    @DisplayName("VECTOR renders the chart's region in reading order, with its caption")
    void vectorFigure() {
        var sink = new Sink(Set.of());
        var blocks = read(RenderFixtures.vectorChart(), 1,
                BlockOptions.of(null, renders(BlockOptions.Pages.VECTOR, false, 30, Duration.ofSeconds(60), null, sink)));
        var images = images(blocks);
        assertEquals(1, images.size(), blocks.toString());
        ImageBlock figure = images.getFirst();
        assertEquals("f-1-1", figure.imageId());
        assertEquals(ImageBlock.Origin.REGION_RENDER, figure.origin());
        assertEquals("Figure 1: Revenue by quarter", figure.caption());
        int at = blocks.indexOf(figure);
        assertTrue(((TextBlock) blocks.get(at - 1)).text().contains("Quarterly results"), blocks.toString());
        assertTrue(blocks.stream().skip(at + 1).anyMatch(b -> b instanceof TextBlock t && t.text().contains("after the chart")));
    }

    @Test
    @DisplayName("table regions render the ruled table beside its text, with its caption; VECTOR alone does not")
    void tableRegion() {
        var sink = new Sink(Set.of());
        var blocks = read(RenderFixtures.ruledTable(), 1,
                BlockOptions.of(null, renders(BlockOptions.Pages.NONE, true, 30, Duration.ofSeconds(60), null, sink)));
        var images = images(blocks);
        assertEquals(1, images.size(), blocks.toString());
        assertEquals("t-1-1", images.getFirst().imageId());
        assertEquals("Table 2: Results", images.getFirst().caption());
        assertTrue(blocks.stream().anyMatch(b -> b instanceof TextBlock t && t.text().contains("R1C1")), "the table's text still flows");

        var vectorOnly = read(RenderFixtures.ruledTable(), 1,
                BlockOptions.of(null, renders(BlockOptions.Pages.VECTOR, false, 30, Duration.ofSeconds(60), null, new Sink(Set.of()))));
        assertTrue(images(vectorOnly).isEmpty());
    }

    @Test
    @DisplayName("past the read's cap the rest are placeholders; a rendering kept already is reused without rendering")
    void capsAndReuse() {
        var sink = new Sink(Set.of("t-1-1"));
        var blocks = read(RenderFixtures.tablesOnEveryPage(4), 4,
                BlockOptions.of(null, renders(BlockOptions.Pages.NONE, true, 2, Duration.ofSeconds(60), null, sink)));
        assertEquals(3, images(blocks).size(), blocks.toString());
        assertEquals(List.of("t-2-1", "t-3-1"), sink.accepted.stream().map(ExtractedImage::imageId).toList());
        var held = placeholders(blocks);
        assertEquals(1, held.size(), held.toString());
        assertTrue(held.getFirst().contains("limit of 2 renderings"), held.getFirst());
    }

    @Test
    @DisplayName("ALWAYS renders every page whole")
    void always() {
        var sink = new Sink(Set.of());
        var blocks = read(RenderFixtures.textThenScan(), 2,
                BlockOptions.of(null, renders(BlockOptions.Pages.ALWAYS, false, 30, Duration.ofSeconds(60), null, sink)));
        assertEquals(List.of("p-1", "p-2"), images(blocks).stream().map(ImageBlock::imageId).toList());
        // the page render stands before the page's text
        assertTrue(blocks.getFirst() instanceof ImageBlock, blocks.toString());
    }

    /** One page per program; compressed when {@code flate}, else as written. */
    private static byte[] pages(boolean flate, String... programs) throws IOException {
        try (var document = new PDDocument(); var out = new ByteArrayOutputStream()) {
            for (String program : programs) {
                var page = new PDPage(PDRectangle.LETTER);
                document.addPage(page);
                if (program == null) {
                    continue;
                }
                COSStream stream = document.getDocument().createCOSStream();
                try (OutputStream content = flate ? stream.createOutputStream(COSName.FLATE_DECODE) : stream.createRawOutputStream()) {
                    content.write(program.getBytes(StandardCharsets.ISO_8859_1));
                }
                if (!flate) {
                    stream.setItem(COSName.FILTER, COSName.FLATE_DECODE);
                }
                page.setContents(new PDStream(stream));
            }
            document.save(out);
            return out.toByteArray();
        }
    }

    @Test
    @DisplayName("a page whose content is damaged is said to be unreadable, not shown as a blank picture")
    void damagedPages() throws Exception {
        byte[] swallowed = pages(true, "q 1 0 0 1 BT /F9 12 Tf ((( unbalanced cm Do /Nope Do ] >> 5 5 l S BI ID xx");
        byte[] notFlate = pages(false, "this is not flate data at all");
        for (byte[] pdf : List.of(swallowed, notFlate)) {
            for (var pages : List.of(BlockOptions.Pages.ALWAYS, BlockOptions.Pages.VECTOR)) {
                var sink = new Sink(Set.of());
                var blocks = read(pdf, 1, BlockOptions.of(null, renders(pages, false, 30, Duration.ofSeconds(60), null, sink)));
                assertEquals(List.of("[Page 1 " + PdfStructureExtractor.PAGE_UNREADABLE + "]"),
                        blocks.stream().map(b -> b instanceof NoteBlock n ? n.text() : b.toString()).toList(), "a note: never searched or indexed");
                assertTrue(sink.accepted.isEmpty());
            }
            assertTrue(read(pdf, 1, BlockOptions.of(null, (BlockOptions.Renders) null)).stream()
                    .anyMatch(b -> b instanceof NoteBlock n && n.text().contains("could not be read")), "also without renderings");
        }
    }

    @Test
    @DisplayName("a page that is blank, or only draws, is not called unreadable")
    void blankIsNotDamaged() throws Exception {
        byte[] pdf = pages(true, null, "", "q 1 0 0 1 0 0 cm Q", "10 10 m 200 200 l S", "BT ET");
        var sink = new Sink(Set.of());
        var blocks = read(pdf, 5, BlockOptions.of(null, renders(BlockOptions.Pages.ALWAYS, false, 30, Duration.ofSeconds(60), null, sink)));
        assertEquals(4, images(blocks).size(), "a page without any program has nothing to render: " + blocks);
        assertTrue(blocks.stream().noneMatch(b -> b instanceof NoteBlock n && n.text().contains("could not be read")), blocks.toString());
    }

    /**
     * Twelve pages of one figure each; what page 5 draws inflates to 29 MB. Its
     * program is an array of streams, as many writers leave it: a read inflates
     * such a program most often.
     */
    private static byte[] oneHeavyPage() throws Exception {
        String stroke = "0.1 w 0 0 m 100 700 600 100 612 792 c 612 0 l 0 792 l h B\n";
        String[] programs = new String[12];
        Arrays.fill(programs, stroke);
        programs[4] = stroke.repeat(29_000_000 / stroke.length());
        return inArrays(pages(true, programs), 5);
    }

    /** The program of each of the {@code pages} as an array of streams. */
    private static byte[] inArrays(byte[] pdf, int... pages) throws IOException {
        try (var document = Loader.loadPDF(pdf); var out = new ByteArrayOutputStream()) {
            for (int page : pages) {
                var contents = new COSArray();
                contents.add(document.getPage(page - 1).getCOSObject().getItem(COSName.CONTENTS));
                document.getPage(page - 1).getCOSObject().setItem(COSName.CONTENTS, contents);
            }
            document.save(out);
            return out.toByteArray();
        }
    }

    @Test
    @DisplayName("a page whose program takes the whole decode budget is named, and the others are read and drawn")
    void oneHeavyPageIsLeftOut() throws Exception {
        byte[] pdf = oneHeavyPage();
        assertTrue(pdf.length < 1_000_000, "it is small in the file");
        var sink = new Sink(Set.of());
        var blocks = read(pdf, 12, BlockOptions.of(null, renders(BlockOptions.Pages.ALWAYS, true, 30, Duration.ofSeconds(20), null, sink)));
        assertEquals(11, images(blocks).size(), blocks.toString());
        assertEquals(List.of(5), blocks.stream().filter(NoteBlock.class::isInstance).map(Block::page).toList());
        String note = ((NoteBlock) blocks.get(4)).text();
        assertTrue(note.contains(PdfStructureExtractor.PAGE_TOO_LARGE), note);
        assertFalse(note.contains(PdfStructureExtractor.PAGE_ALONE), "it is refused alone too: " + note);
    }

    @Test
    @DisplayName("two pages that only together take too much: one is left out, and may be read alone")
    void heavyTogether() throws Exception {
        String stroke = "0.1 w 0 0 m 100 700 600 100 612 792 c 612 0 l 0 792 l h B\n";
        byte[] pdf = inArrays(pages(true, stroke.repeat(17_000_000 / stroke.length()), stroke.repeat(18_000_000 / stroke.length())), 1, 2);
        var options = BlockOptions.of(null, renders(BlockOptions.Pages.VECTOR, true, 0, Duration.ofSeconds(20), null, new Sink(Set.of())),
                BlockOptions.Tables.defaults(0.7f, false));
        var blocks = read(pdf, 2, options);
        var note = blocks.stream().filter(NoteBlock.class::isInstance).map(NoteBlock.class::cast).toList();
        assertEquals(List.of(2), note.stream().map(NoteBlock::page).toList(), blocks.toString());
        assertTrue(note.getFirst().text().contains(PdfStructureExtractor.PAGE_ALONE), note.toString());
        var alone = extractor.blocks(pdf, new DocumentUnit(null, null, 1, null, 2, 2, 0, 0, 0, 0), options, ExtractionLimits.defaults());
        // No note that it was left out. The page has no text, and more strokes than
        // figures are looked for in.
        assertTrue(alone.stream().noneMatch(NoteBlock.class::isInstance), alone.toString());
    }

    @Test
    @DisplayName("three very large programs do not cost the ordinary pages behind them: only the three are left out")
    void ordinaryPagesBehindHeavyOnes() throws Exception {
        String stroke = "0.1 w 0 0 m 100 700 600 100 612 792 c 612 0 l 0 792 l h B\n";
        String[] programs = new String[12];
        Arrays.fill(programs, stroke.repeat(2_000_000 / stroke.length()));
        Arrays.fill(programs, 0, 3, stroke.repeat(45_000_000 / stroke.length()));
        var blocks = read(pages(true, programs), 12,
                BlockOptions.of(null,
                        renders(BlockOptions.Pages.ALWAYS, false, 0, Duration.ofSeconds(20), "it was switched off", new Sink(Set.of()))));
        assertEquals(List.of(1, 2, 3), blocks.stream().filter(NoteBlock.class::isInstance).map(Block::page).toList(), blocks.toString());
        assertEquals(9, placeholders(blocks).size());
    }

    @Test
    @DisplayName("with every option on a program is read most often: the pages that are left fit into the budget all the same")
    void heavyPagesWithEveryOption() throws Exception {
        var images = new BlockOptions.Images(20, 1568, 48, 40_000_000L, Set.of(), new Sink(Set.of()));
        var options = BlockOptions.of(images, renders(BlockOptions.Pages.VECTOR, true, 0, Duration.ofSeconds(20), null, new Sink(Set.of())),
                BlockOptions.Tables.defaults(0.7f, false));
        String stroke = "0.1 w 0 0 m 100 700 600 100 612 792 c 612 0 l 0 792 l h B\n";
        byte[] pdf = inArrays(pages(true, stroke.repeat(24_000_000 / stroke.length()), stroke.repeat(22_000_000 / stroke.length()), stroke),
                1, 2);
        assertEquals(List.of(1, 2), read(pdf, 3, options).stream().filter(NoteBlock.class::isInstance).map(Block::page).toList());
    }

    @Test
    @DisplayName("alone, it is refused with the true reason: the decode budget is the same as ever")
    void heavyPageAlone() throws Exception {
        byte[] pdf = oneHeavyPage();
        var options = BlockOptions.of(null, renders(BlockOptions.Pages.ALWAYS, true, 30, Duration.ofSeconds(20), null, new Sink(Set.of())));
        var unit = new DocumentUnit(null, null, 1, null, 5, 5, 0, 0, 0, 0);
        var refused = assertThrows(PagesTooLargeException.class, () -> extractor.blocks(pdf, unit, options, ExtractionLimits.defaults()));
        assertEquals("this page needs more memory to read than is allowed (128 MB)", refused.getMessage());

        String stroke = "0.1 w 0 0 m 100 700 600 100 612 792 c 612 0 l 0 792 l h B\n";
        byte[] all = inArrays(pages(true, stroke.repeat(29_000_000 / stroke.length()), stroke.repeat(29_000_000 / stroke.length())), 1, 2);
        var both = new DocumentUnit(null, null, 1, null, 1, 2, 0, 0, 0, 0);
        refused = assertThrows(PagesTooLargeException.class, () -> extractor.blocks(all, both, options, ExtractionLimits.defaults()));
        assertEquals("these pages need more memory to read than is allowed (128 MB)", refused.getMessage());
    }

    @Test
    @DisplayName("while rendering is unavailable, placeholders say why and nothing is rendered")
    void unavailable() {
        var sink = new Sink(Set.of());
        var blocks = read(RenderFixtures.textThenScan(), 2,
                BlockOptions.of(null, renders(BlockOptions.Pages.SCANNED, false, 30, Duration.ofSeconds(60), "it was switched off", sink)));
        assertTrue(images(blocks).isEmpty());
        assertTrue(sink.accepted.isEmpty());
        assertEquals(List.of("[Image on page 2 (the page, rendered) not included: it was switched off.]"), placeholders(blocks));

        // One that is stored already is shown whatever the reason.
        blocks = read(RenderFixtures.textThenScan(), 2, BlockOptions.of(null,
                renders(BlockOptions.Pages.SCANNED, false, 30, Duration.ofSeconds(60), "it was switched off", new Sink(Set.of("p-2")))));
        assertEquals(1, images(blocks).size());
    }

    @Test
    @DisplayName("a page that loops times out: the sink is told, placeholders stand in, the read returns within twice the timeout")
    void timeout() {
        var sink = new Sink(Set.of());
        Duration timeout = Duration.ofSeconds(2);
        long started = System.nanoTime();
        var blocks = read(RenderFixtures.loopingForms(1000, true), 1,
                BlockOptions.of(null, renders(BlockOptions.Pages.ALWAYS, false, 30, timeout, null, sink)));
        long took = System.nanoTime() - started;
        assertEquals(1, sink.timeouts, blocks.toString());
        assertTrue(sink.accepted.isEmpty());
        assertTrue(images(blocks).isEmpty());
        assertEquals(1, placeholders(blocks).size());
        assertTrue(placeholders(blocks).getFirst().contains(PdfPageRenderer.TOO_SLOW), placeholders(blocks).toString());
        // the text read itself ran too; the render's part stayed within its timeout
        assertTrue(took < 2 * timeout.toNanos() + 5_000_000_000L, "took " + took / 1_000_000 + " ms");
        assertFalse(blocks.isEmpty());
    }

    @Test
    @DisplayName("with every render thread busy the read gets placeholders, and the document is not disabled")
    void busyIsNoTimeout() throws Exception {
        var executor = new RenderExecutor(1, 1);
        var busyExtractor = new PdfStructureExtractor(new ImageNormalizer(), new PdfPageRenderer(executor, new ImageNormalizer()));
        var release = new CountDownLatch(1);
        Thread holder = Thread.ofPlatform().start(() -> executor.run(stop -> {
            try {
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        }, Duration.ofSeconds(20)));
        Thread queued = Thread.ofPlatform().start(() -> executor.run(stop -> null, Duration.ofSeconds(20)));
        try {
            Thread.sleep(300);
            var sink = new Sink(Set.of());
            var blocks = busyExtractor.blocks(RenderFixtures.textThenScan(), new DocumentUnit(null, null, 1, null, 1, 2, 0, 0, 0, 0),
                    BlockOptions.of(null, renders(BlockOptions.Pages.SCANNED, false, 30, Duration.ofSeconds(5), null, sink)),
                    ExtractionLimits.defaults());
            assertEquals(0, sink.timeouts);
            assertTrue(placeholders(blocks).getFirst().contains(PdfStructureExtractor.RENDER_BUSY), placeholders(blocks).toString());
        } finally {
            release.countDown();
            holder.join(10_000);
            queued.join(10_000);
        }
    }

    @Test
    @DisplayName("a read that may render nothing does not open the file in the renderer, and says which limit it was")
    void noRendersNoDispatch() {
        var renderer = spy(new PdfPageRenderer(RenderExecutor.shared(), new ImageNormalizer()));
        var none = new PdfStructureExtractor(new ImageNormalizer(), renderer);
        var sink = new Sink(Set.of());
        sink.had = Duration.ofSeconds(1); // a page tried before is asked for even then
        var blocks = none.blocks(RenderFixtures.textThenScan(), new DocumentUnit(null, null, 1, null, 1, 2, 0, 0, 0, 0),
                BlockOptions.of(null, renders(BlockOptions.Pages.SCANNED, false, 0, Duration.ofSeconds(30), null, sink)),
                ExtractionLimits.defaults());

        verify(renderer, never()).render(any(), any(), any(RenderTime.class), any(), anyLong());
        assertTrue(placeholders(blocks).getFirst().contains("limit of 0 renderings"), placeholders(blocks).toString());
    }
}
