/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.document.Block;
import ai.labs.eddi.modules.ingestion.extract.document.BlockOptions;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import ai.labs.eddi.modules.ingestion.extract.document.ExtractedImage;
import ai.labs.eddi.modules.ingestion.extract.document.ImageBlock;
import ai.labs.eddi.modules.ingestion.extract.document.ImageSink;
import ai.labs.eddi.modules.ingestion.extract.document.TextBlock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
        public void renderTimedOut() {
            timeouts++;
        }
    }

    private static BlockOptions.Renders renders(BlockOptions.Pages pages, boolean tables, int maxRenders, Duration timeout, String unavailable,
                                                ImageSink sink) {
        return new BlockOptions.Renders(pages, tables, 72, 1568, 40_000_000, maxRenders, timeout, unavailable, sink);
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

    @Test
    @DisplayName("while rendering is unavailable, placeholders say why and nothing is rendered")
    void unavailable() {
        var sink = new Sink(Set.of());
        var blocks = read(RenderFixtures.textThenScan(), 2,
                BlockOptions.of(null, renders(BlockOptions.Pages.SCANNED, false, 30, Duration.ofSeconds(60), "it was switched off", sink)));
        assertTrue(images(blocks).isEmpty());
        assertTrue(sink.accepted.isEmpty());
        assertEquals(List.of("[Image on page 2 (the page, rendered) not included: it was switched off.]"), placeholders(blocks));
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
}
