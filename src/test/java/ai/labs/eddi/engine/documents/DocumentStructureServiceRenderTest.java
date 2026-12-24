/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.ImageMode;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.PageRender;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.TableFormat;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.TableImage;
import ai.labs.eddi.modules.ingestion.extract.ExtractionLimits;
import ai.labs.eddi.modules.ingestion.extract.PdfPageRenderer;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.RenderFixtures;
import ai.labs.eddi.modules.ingestion.extract.document.ImageBlock;
import ai.labs.eddi.modules.ingestion.extract.document.NoteBlock;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.ingestion.extract.document.TextBlock;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

/**
 * {@link DocumentStructureService#blocks} with {@code images.pageRender} and
 * {@code tables.image}: renderings stored once as {@code IMAGE} blobs keyed by
 * DPI, the caps, a timeout disabling rendering, unavailability. Over the
 * in-memory store and the real extractor and renderer; 24-hex ids.
 */
@DisplayName("DocumentStructureService — page and region renders")
class DocumentStructureServiceRenderTest {

    private static final String OWNER = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String PDF = "6560a1b2c3d4e5f6a7b8c9d0";

    private static EffectiveDocumentsConfig.Images images(PageRender render, int dpi) {
        return new EffectiveDocumentsConfig.Images(null, render, 20, 1568, 48, dpi);
    }

    private static final EffectiveDocumentsConfig.Tables TABLES = new EffectiveDocumentsConfig.Tables(TableImage.ALWAYS,
            TableFormat.MARKDOWN, 60);
    private static final EffectiveDocumentsConfig.Tables NO_TABLES = new EffectiveDocumentsConfig.Tables(TableImage.NEVER,
            TableFormat.MARKDOWN, 60);

    private InMemoryAttachmentStore store;
    private DocumentSettings settings;
    private SimpleMeterRegistry meters;
    private DocumentStructureService service;

    private void open(byte[] pdf) throws Exception {
        store = spy(new InMemoryAttachmentStore().put(PDF, "report.pdf", "application/pdf", pdf, OWNER));
        settings = spy(DocumentSettings.of(Map.of(), DocumentBounds.none()));
        meters = new SimpleMeterRegistry();
        service = new DocumentStructureService(store, new PdfStructureExtractor(), settings, meters);
    }

    private UnitBlocks read(String pages, EffectiveDocumentsConfig.Images images, EffectiveDocumentsConfig.Tables tables) {
        return service.blocks(new AttachmentSelector(PDF, pages, null, null), OWNER, SplitConfig.defaults(), images, tables,
                ExtractionLimits.defaults());
    }

    private static List<ImageBlock> imageBlocks(UnitBlocks blocks) {
        return blocks.blocks().stream().filter(ImageBlock.class::isInstance).map(ImageBlock.class::cast).toList();
    }

    private double count(String meter, String tag, String value) {
        Counter found = meters.find(meter).tag(tag, value).counter();
        return found == null ? 0 : found.count();
    }

    @Test
    @DisplayName("NEVER and no table image render nothing and store nothing")
    void neverRendersNothing() throws Exception {
        open(RenderFixtures.textThenScan());
        UnitBlocks blocks = read("1-2", images(PageRender.NEVER, 110), NO_TABLES);
        assertTrue(imageBlocks(blocks).isEmpty());
        assertTrue(store.derivedRefs(PDF, Derivation.Kind.IMAGE).isEmpty());
    }

    @Test
    @DisplayName("a scanned page is rendered once, stored keyed by DPI, and found again; another DPI is another rendering")
    void scannedStoredOnceByDpi() throws Exception {
        open(RenderFixtures.textThenScan());
        UnitBlocks first = read("1-2", images(PageRender.SCANNED, 72), NO_TABLES);
        assertEquals(List.of("p-2"), imageBlocks(first).stream().map(ImageBlock::imageId).toList());
        String ref = first.imageRefs().get("p-2");
        Derivation derivation = store.getDerivation(ref, OWNER).orElseThrow();
        assertEquals("image:p-2@72:1568", derivation.unitId());
        assertTrue(store.getMetadata(ref, OWNER).filename().startsWith("render-p-2"));
        assertEquals(1, count(DocumentStructureService.METER_IMAGES_EXTRACTED, "origin", "PAGE_RENDER"));

        UnitBlocks again = read("2-2", images(PageRender.SCANNED, 72), NO_TABLES);
        assertEquals(ref, again.imageRefs().get("p-2"));
        assertEquals(1, count(DocumentStructureService.METER_IMAGES_EXTRACTED, "origin", "PAGE_RENDER"), "found again, not rendered");

        read("2-2", images(PageRender.SCANNED, 100), NO_TABLES);
        assertEquals(2, store.derivedRefs(PDF, Derivation.Kind.IMAGE).size());
    }

    @Test
    @DisplayName("renderDpi above eddi.documents.render.max-dpi renders at the cap")
    void dpiCapped() throws Exception {
        open(RenderFixtures.textThenScan());
        doReturn(50).when(settings).renderMaxDpi();
        UnitBlocks blocks = read("2-2", images(PageRender.SCANNED, 200), NO_TABLES);
        String ref = blocks.imageRefs().get("p-2");
        assertEquals("image:p-2@50:1568", store.getDerivation(ref, OWNER).orElseThrow().unitId());
        assertEquals(425, imageBlocks(blocks).getFirst().w(), "612 pt at 50 dpi");
    }

    @Test
    @DisplayName("a table region renders with tables.image alone, without images.mode")
    void tableRegionAlone() throws Exception {
        open(RenderFixtures.ruledTable());
        UnitBlocks blocks = read("1-1", null, TABLES);
        assertEquals(List.of("t-1-1"), imageBlocks(blocks).stream().map(ImageBlock::imageId).toList());
        assertEquals(1, count(DocumentStructureService.METER_IMAGES_EXTRACTED, "origin", "REGION_RENDER"));
    }

    @Test
    @DisplayName("past the per-document cap, placeholders and nothing stored")
    void perDocumentCap() throws Exception {
        open(RenderFixtures.tablesOnEveryPage(3));
        doReturn(2).when(settings).renderMaxPagesPerDocument();
        UnitBlocks first = read("1-3", null, TABLES);
        assertEquals(2, imageBlocks(first).size());
        UnitBlocks second = read("3-3", null, TABLES);
        assertTrue(imageBlocks(second).isEmpty());
        assertTrue(second.blocks().stream().anyMatch(b -> b instanceof TextBlock t && t.text().contains("limit of 2 rendered")),
                second.blocks().toString());
        assertEquals(2, store.derivedRefs(PDF, Derivation.Kind.IMAGE).size());
        // The ones stored before are still found, whole or among others.
        assertEquals(2, imageBlocks(read("1-2", null, TABLES)).size());
        assertEquals(2, imageBlocks(read("1-3", null, TABLES)).size());
    }

    private UnitBlocks readIn(Duration share) {
        return readIn("1-1", share);
    }

    private UnitBlocks readIn(String pages, Duration share) {
        return service.blocks(new AttachmentSelector(PDF, pages, null, null), OWNER, SplitConfig.defaults(),
                images(PageRender.ALWAYS, 72), null, NO_TABLES, ExtractionLimits.defaults(),
                share == null ? ReadTime.NO_TURN : new ReadTime(Instant.now().plus(share), Instant.now().plus(share.multipliedBy(2))));
    }

    private static boolean says(UnitBlocks blocks, String text) {
        return blocks.blocks().stream().anyMatch(b -> b instanceof TextBlock t && t.text().contains(text));
    }

    private double cutByTurns() {
        return count(DocumentStructureService.METER_REFUSED, "reason", "RENDER_CUT_BY_TURN");
    }

    private List<String> warnings() {
        return service.manifest(PDF, OWNER, SplitConfig.defaults()).warnings().stream().filter(warning -> warning.contains("rendered")).toList();
    }

    /** Whether anything was decided for good. */
    private boolean disabled() {
        return warnings().stream().anyMatch(RenderVerdicts::isOne);
    }

    /**
     * Opens eight pages that take equally long to draw, at least 400 ms.
     *
     * @return time for about three and a half of them, on the machine running this
     */
    private Duration openEightSteadyPages() throws Exception {
        int strokes = 50;
        long page = 0;
        while (page < Duration.ofMillis(400).toNanos()) {
            strokes *= 2;
            page = Long.MAX_VALUE;
            for (int i = 0; i < 2; i++) {
                open(RenderFixtures.slowPages(strokes));
                assertFalse(disabled());
                long started = System.nanoTime();
                assertEquals(1, imageBlocks(readIn(null)).size());
                page = Math.min(page, System.nanoTime() - started);
            }
        }
        int[] all = new int[8];
        Arrays.fill(all, strokes);
        open(RenderFixtures.slowPages(all));
        assertFalse(disabled());
        return Duration.ofNanos(page * 7 / 2);
    }

    /** Reads all eight pages until they are drawn; each read must bring some. */
    private int readsUntilDrawn(Duration share) {
        int drawn = 0;
        int reads = 0;
        while (drawn < 8) {
            UnitBlocks blocks = readIn("1-8", share);
            reads++;
            int now = imageBlocks(blocks).size();
            assertTrue(now > drawn, "read " + reads + ": " + blocks.blocks());
            assertFalse(disabled(), "read " + reads);
            drawn = now;
        }
        return reads;
    }

    @Test
    @DisplayName("a long scan whose pages are quick is drawn over several reads: the page cut last never disables rendering")
    void healthyPagesOverSeveralReads() throws Exception {
        Duration limit = openEightSteadyPages();
        doReturn(limit).when(settings).renderDeadline();
        assertTrue(readsUntilDrawn(null) > 1, "nothing was cut");
        assertEquals(0, count(DocumentStructureService.METER_REFUSED, "reason", "RENDER_TIMEOUT"));
    }

    @Test
    @DisplayName("turns that each bring pages go on to the last one: none of them counts as a try without result")
    void healthyPagesOverSeveralTurns() throws Exception {
        Duration share = openEightSteadyPages();
        doReturn(share.multipliedBy(4)).when(settings).renderDeadline();
        assertTrue(readsUntilDrawn(share) > 1, "nothing was cut");
        assertEquals(0, cutByTurns());
    }

    @Test
    @DisplayName("the read that reaches the document's limit names that one, not its own")
    void theLimitThatWasReached() throws Exception {
        open(RenderFixtures.scans(5));
        doReturn(4).when(settings).renderMaxPagesPerDocument();
        assertEquals(3, imageBlocks(read("1-3", images(PageRender.ALWAYS, 72), NO_TABLES)).size());
        UnitBlocks last = read("4-5", images(PageRender.ALWAYS, 72), NO_TABLES);
        assertEquals(1, imageBlocks(last).size());
        assertTrue(says(last, DocumentStructureService.RENDER_DOCUMENT_CAP.formatted(4)), last.blocks().toString());

        open(RenderFixtures.scans(5));
        doReturn(2).when(settings).renderMaxPagesPerWindow();
        assertTrue(says(read("1-5", images(PageRender.ALWAYS, 72), NO_TABLES), "this read's limit of 2 renderings was reached"));
    }

    @Test
    @DisplayName("a turn with no time left draws nothing, and says so")
    void noTimeAtAll() throws Exception {
        open(RenderFixtures.textThenScan());
        UnitBlocks blocks = service.blocks(new AttachmentSelector(PDF, "1-2", null, null), OWNER, SplitConfig.defaults(),
                images(PageRender.SCANNED, 72), null, NO_TABLES, ExtractionLimits.defaults(), new ReadTime(Instant.now(), Instant.now()));
        assertTrue(says(blocks, PdfStructureExtractor.RENDER_NO_TIME), blocks.blocks().toString());
        assertEquals(0, cutByTurns(), "not an attempt");
        assertEquals(1, imageBlocks(read("1-2", images(PageRender.SCANNED, 72), NO_TABLES)).size());
    }

    @Test
    @DisplayName("a page that is too slow is noted in the manifest: a warning, then placeholders, on every node")
    void timeoutDisables() throws Exception {
        open(RenderFixtures.loopingForms(1000, true));
        doReturn(Duration.ofSeconds(2)).when(settings).renderDeadline();
        UnitBlocks first = read("1-1", images(PageRender.ALWAYS, 72), NO_TABLES);
        assertTrue(imageBlocks(first).isEmpty());
        assertEquals(1, count(DocumentStructureService.METER_REFUSED, "reason", "RENDER_TIMEOUT"));
        assertEquals(List.of(RenderVerdicts.slowPage(1, Duration.ofSeconds(2))), warnings());

        // a fresh service reads the stored manifest; nothing is rendered again
        var fresh = new DocumentStructureService(store, new PdfStructureExtractor(), settings, meters);
        UnitBlocks again = fresh.blocks(new AttachmentSelector(PDF, "1-1", null, null), OWNER, SplitConfig.defaults(),
                images(PageRender.ALWAYS, 72), NO_TABLES, ExtractionLimits.defaults());
        assertTrue(again.blocks().stream().anyMatch(b -> b instanceof TextBlock t && t.text().contains(DocumentStructureService.PAGE_TOO_SLOW)),
                again.blocks().toString());
        assertEquals(1, count(DocumentStructureService.METER_REFUSED, "reason", "RENDER_TIMEOUT"));
    }

    @Test
    @DisplayName("on a server that cannot render, the settings count as NEVER")
    void unavailableIsNever() throws Exception {
        open(RenderFixtures.textThenScan());
        service.renderAvailability(() -> new PdfPageRenderer.Availability(false, "no fonts"));
        UnitBlocks blocks = read("1-2", images(PageRender.ALWAYS, 72), TABLES);
        assertTrue(imageBlocks(blocks).isEmpty());
        assertFalse(blocks.blocks().stream().anyMatch(b -> b instanceof TextBlock t && t.text().startsWith("[Image on page ")));
        assertTrue(store.derivedRefs(PDF, Derivation.Kind.IMAGE).isEmpty());
    }

    @Test
    @DisplayName("the embedded image of a page rendered whole is not taken as well")
    void wholePageTakesNoEmbedded() throws Exception {
        open(RenderFixtures.textThenScan());
        var both = new EffectiveDocumentsConfig.Images(ImageMode.EMBEDDED, PageRender.SCANNED, 20, 1568, 48, 72);
        UnitBlocks blocks = read("2-2", both, NO_TABLES);
        assertEquals(List.of(ImageBlock.Origin.PAGE_RENDER), imageBlocks(blocks).stream().map(ImageBlock::origin).toList());
        assertEquals(0, count(DocumentStructureService.METER_IMAGES_EXTRACTED, "origin", "EMBEDDED"));
    }

    @Test
    @DisplayName("an image that cannot be stored is told once, also when the part is read again without a page that takes too much")
    void toldOnce() throws Exception {
        open(RenderFixtures.withHeavyPage(RenderFixtures.scans(3), 3, 29_000_000));
        doThrow(new AttachmentStoreException("disk")).when(store).storeDerived(any(), any(), any(), argThat(d -> d.kind() == Derivation.Kind.IMAGE),
                any());
        UnitBlocks blocks = read("1-3", new EffectiveDocumentsConfig.Images(ImageMode.EMBEDDED, PageRender.NEVER, 20, 1568, 1, 72), TABLES);
        assertTrue(blocks.blocks().stream().anyMatch(b -> b instanceof NoteBlock n && n.page() == 3), blocks.blocks().toString());
        assertEquals(2, blocks.errors().size(), blocks.errors().toString());
        assertEquals(2, count(DocumentStructureService.METER_REFUSED, "reason", "IMAGE_NOT_STORED"));
    }
}
