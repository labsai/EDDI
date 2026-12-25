/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentDamagedException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentNotFoundException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.attachments.blob.BlobDamagedException;
import ai.labs.eddi.engine.documents.DocumentBounds;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.PageRender;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.TableFormat;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.TableImage;
import ai.labs.eddi.engine.documents.ReadTime;
import ai.labs.eddi.engine.documents.RenderTriesFixture;
import ai.labs.eddi.modules.ingestion.extract.RenderFixtures.Played;
import ai.labs.eddi.modules.ingestion.extract.document.Block;
import ai.labs.eddi.modules.ingestion.extract.document.ImageBlock;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.ingestion.extract.document.TextBlock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import com.mongodb.MongoGridFSException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

/**
 * Which pages of a document are drawn when some of them are too slow or fail.
 * The drawing is played ({@link Played}): a page costs what the test says, and
 * no test waits for it.
 */
@DisplayName("renderings of a document with pages that cannot be drawn")
class RenderOrderTest {

    private static final String OWNER = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String PDF = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final Duration LIMIT = Duration.ofSeconds(30);
    /** What a turn gives with the default settings: never quite the limit. */
    private static final Duration TURN = Duration.ofSeconds(29);
    private static final Duration NEVER_ENDS = Duration.ofHours(1);

    private final Played played = new Played();
    private final Map<Integer, Duration> costs = played.costs;
    private final Set<Integer> broken = played.broken;
    private final List<List<Integer>> reads = played.reads;
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private Instant now = Instant.parse("2026-12-24T10:00:00Z");
    private InMemoryAttachmentStore store;
    private DocumentSettings settings;
    private DocumentStructureService service;

    private void open(int pages) {
        store = spy(new InMemoryAttachmentStore().put(PDF, "scan.pdf", "application/pdf", RenderFixtures.scans(pages), OWNER));
        settings = spy(DocumentSettings.of(Map.of(), DocumentBounds.none()));
        doReturn(LIMIT).when(settings).renderDeadline();
        service = newNode();
    }

    /** A service that remembers nothing but what is stored. */
    private DocumentStructureService newNode() {
        return RenderTriesFixture.withClock(new DocumentStructureService(store, played.extractor(), settings, meters), () -> now);
    }

    /** What one read showed, and what it said of the pages it did not. */
    private record Shown(List<Integer> pages, Map<Integer, String> notes) {
    }

    /** One read; {@code share}: what its turn gives, null for none. */
    private Shown read(String pages, Duration share) {
        return read(service, pages, share);
    }

    private static Shown read(DocumentStructureService service, String pages, Duration share) {
        var blocks = service.blocks(new AttachmentSelector(PDF, pages, null, null), OWNER, SplitConfig.defaults(),
                new EffectiveDocumentsConfig.Images(null, PageRender.ALWAYS, 20, 1568, 48, 72), null,
                new EffectiveDocumentsConfig.Tables(TableImage.NEVER, TableFormat.MARKDOWN, 60), ExtractionLimits.defaults(),
                share == null ? ReadTime.NO_TURN : new ReadTime(Instant.now().plus(share), Instant.now().plus(share.multipliedBy(2))));
        List<Integer> shown = new ArrayList<>();
        Map<Integer, String> notes = new HashMap<>();
        for (Block block : blocks.blocks()) {
            if (block instanceof ImageBlock image) {
                shown.add(image.page());
            } else if (block instanceof TextBlock text) {
                notes.put(text.page(), text.text());
            }
        }
        return new Shown(shown, notes);
    }

    private static List<Integer> pages(int from, int to) {
        return IntStream.rangeClosed(from, to).boxed().toList();
    }

    private static List<Integer> without(List<Integer> pages, int page) {
        return pages.stream().filter(p -> p != page).toList();
    }

    private static void assertSays(String expected, String note) {
        assertTrue(note != null && note.contains(expected), note);
    }

    private double refused(String reason) {
        var counter = meters.find(DocumentStructureService.METER_REFUSED).tag("reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    private String warnings() {
        return service.manifest(PDF, OWNER, SplitConfig.defaults()).warnings().stream().filter(warning -> warning.contains("rendered")).toList()
                .toString();
    }

    @Test
    @DisplayName("the renderer is told when the turn wants the renderings done, not only how long that was before the file was read")
    void rendererGetsTheEndOfTheShare() {
        open(2);
        Instant end = Instant.now().plus(TURN);
        service.blocks(new AttachmentSelector(PDF, "1-2", null, null), OWNER, SplitConfig.defaults(),
                new EffectiveDocumentsConfig.Images(null, PageRender.ALWAYS, 20, 1568, 48, 72), null,
                new EffectiveDocumentsConfig.Tables(TableImage.NEVER, TableFormat.MARKDOWN, 60), ExtractionLimits.defaults(),
                new ReadTime(end, end.plus(TURN)));
        assertEquals(end, played.times.getLast().until());
    }

    @Test
    @DisplayName("one page that is too slow for a turn costs three reads their rest of time; the pages behind it come with the second")
    void oneSlowPage() {
        open(12);
        costs.put(5, NEVER_ENDS);

        Shown first = read("1-12", TURN);
        assertEquals(pages(1, 4), first.pages());
        assertSays("ask again for the rest", first.notes().get(6));
        assertEquals(without(pages(1, 12), 5), read("1-12", TURN).pages());
        assertEquals(List.of(6, 7, 8, 9, 10, 11, 12, 5), reads.get(1), "never tried first");
        read("1-12", TURN);
        assertEquals(List.of(5), reads.get(2), "a read of its own");

        Shown later = read("1-12", TURN);
        assertEquals(without(pages(1, 12), 5), later.pages());
        assertSays(RenderTriesFixture.PAGE_PAUSED, later.notes().get(5));
        assertSays(RenderTriesFixture.PAGE_PAUSED, read("5-5", TURN).notes().get(5));
        assertEquals(3, reads.size(), "left alone");
        assertEquals("[]", warnings(), "a turn decides nothing");

        now = now.plus(Duration.ofMinutes(31));
        costs.remove(5);
        assertEquals(pages(1, 12), read("1-12", TURN).pages());
    }

    @Test
    @DisplayName("the pages behind slow ones at the start come too, also when asked for alone")
    void slowPagesFirst() {
        open(12);
        for (int page = 1; page <= 3; page++) {
            costs.put(page, NEVER_ENDS);
        }
        assertEquals(List.of(), read("1-12", TURN).pages());
        assertEquals(pages(6, 12), read("6-12", TURN).pages());
        read("1-12", TURN);
        assertEquals(List.of(1), reads.get(0));
        assertEquals(List.of(2), reads.get(2));
        read("1-12", TURN);
        assertEquals(List.of(3), reads.get(3));
        assertEquals(pages(4, 12), read("1-12", TURN).pages());
        assertEquals(List.of(4, 5, 1), reads.get(4).subList(0, 3));
    }

    @Test
    @DisplayName("with the operator's whole limit a slow page is decided once, for every node; the others are drawn")
    void slowPageIsDecided() {
        open(12);
        costs.put(5, NEVER_ENDS);

        assertEquals(pages(1, 4), read("1-12", null).pages());
        assertEquals(without(pages(1, 12), 5), read("1-12", null).pages());
        assertEquals("[]", warnings(), "it has shared its reads so far");
        assertSays(PdfPageRenderer.TOO_SLOW, read("1-12", null).notes().get(5));
        assertTrue(warnings().contains("no longer rendered as images: 5."), warnings());

        service = newNode();
        now = now.plus(Duration.ofDays(1));
        Shown after = read("1-12", null);
        assertEquals(without(pages(1, 12), 5), after.pages());
        assertSays(RenderTriesFixture.PAGE_TOO_SLOW, after.notes().get(5));
        assertEquals(3, reads.size());
    }

    @Test
    @DisplayName("a document of slow pages only is left alone after four reads; a single page is still tried, and one that is drawn opens it")
    void everyPageSlow() {
        open(12);
        for (int page = 1; page <= 12; page++) {
            costs.put(page, NEVER_ENDS);
        }
        Shown last = null;
        for (int i = 0; i < 6; i++) {
            last = read("1-12", TURN);
        }
        assertEquals(List.of(List.of(1), List.of(2), List.of(3), List.of(4)), reads);
        assertSays(RenderTriesFixture.DOCUMENT_PAUSED, last.notes().get(12));

        costs.keySet().removeAll(pages(9, 12));
        assertEquals(List.of(9), read("9-9", TURN).pages());
        assertEquals(pages(9, 12), read("9-12", TURN).pages());
    }

    @Test
    @DisplayName("a document of three pages, all too slow: each is tried once, then reads of several draw nothing")
    void shortDocumentOfSlowPages() {
        open(3);
        for (int page = 1; page <= 3; page++) {
            costs.put(page, NEVER_ENDS);
        }
        Shown last = null;
        for (int i = 0; i < 6; i++) {
            last = read("1-3", TURN);
        }
        assertEquals(List.of(List.of(1), List.of(2), List.of(3)), reads);
        assertSays(RenderTriesFixture.DOCUMENT_PAUSED, last.notes().get(1));
    }

    @Test
    @DisplayName("the fourth read in a row without a drawing does not say that asking again helps")
    void lastReadBeforeThePauseSaysSo() {
        open(6);
        for (int page = 1; page <= 6; page++) {
            costs.put(page, NEVER_ENDS);
        }
        for (int i = 0; i < 3; i++) {
            assertSays("ask again for the rest", read("1-6", TURN).notes().get(6));
        }
        assertSays(RenderTriesFixture.DOCUMENT_PAUSED, read("1-6", TURN).notes().get(6));
    }

    @Test
    @DisplayName("another node knows from the manifest that no page of the document could be drawn; past twenty such pages it ends")
    void decidedPagesEndTheDocument() {
        open(22);
        for (int page = 1; page <= 22; page++) {
            costs.put(page, NEVER_ENDS);
        }
        for (int i = 0; i < 4; i++) {
            read("1-22", null);
        }
        service = newNode();
        assertSays(RenderTriesFixture.ONLY_SLOW_PAGES, read("1-22", null).notes().get(9));
        assertEquals(4, reads.size());

        for (int page = 5; page <= 20; page++) {
            read(page + "-" + page, null);
        }
        assertFalse(warnings().contains("Rendering a page of this PDF took longer than 30 seconds"), warnings());
        read("21-21", null);
        assertTrue(warnings().contains("Rendering a page of this PDF took longer than 30 seconds"), warnings());
        assertFalse(warnings().contains("no longer rendered as images: "), warnings());
        assertSays(RenderTriesFixture.RENDER_DISABLED, read("22-22", null).notes().get(22));
        assertEquals(21, reads.size());
    }

    @Test
    @DisplayName("what was drawn before is still shown when the document is not rendered any more")
    void storedPagesStayVisible() {
        open(22);
        read("22-22", null);
        for (int page = 1; page <= 21; page++) {
            costs.put(page, NEVER_ENDS);
            read(page + "-" + page, null);
        }
        Shown all = read("1-22", null);
        assertEquals(List.of(22), all.pages());
        assertSays(RenderTriesFixture.RENDER_DISABLED, all.notes().get(1));
    }

    @Test
    @DisplayName("a long scan is drawn over several reads: every page once, but for those a deadline cut")
    void longScan() {
        open(120);
        Duration share = Duration.ofSeconds(14);
        for (int page = 1; page <= 120; page++) {
            costs.put(page, Duration.ofMillis(1_300));
        }
        TreeSet<Integer> drawn = new TreeSet<>();
        for (int from = 1; from <= 120; from += 40) {
            String part = from + "-" + (from + 39);
            for (int i = 0; i < 12 && !drawn.containsAll(pages(from, from + 39)); i++) {
                drawn.addAll(read(part, share).pages());
            }
        }
        assertEquals(new TreeSet<>(pages(1, 120)), drawn);
        long begun = reads.stream().mapToLong(List::size).sum();
        assertTrue(begun <= 120 + reads.size(), "one page cut per read at most: " + begun + " in " + reads.size() + " reads");
        assertTrue(reads.size() <= 18, reads.size() + " reads");
        assertEquals("[]", warnings());
    }

    @Test
    @DisplayName("a page that fails slowly gives way too: one cut behind it gets a read of its own and is drawn")
    void slowFailure() {
        open(6);
        costs.put(1, Duration.ofSeconds(20));
        broken.add(1);
        costs.put(2, Duration.ofSeconds(25));

        read("1-6", null);
        assertEquals(List.of(1, 2), reads.get(0));
        read("1-6", null);
        assertEquals(List.of(3, 4, 5, 6, 2, 1), reads.get(1));
        assertEquals(pages(2, 6), read("1-6", null).pages());
        assertEquals("[]", warnings());
    }

    @Test
    @DisplayName("a page that needs nearly the whole of a turn is drawn once it has one to itself, however often it was cut")
    void nearlyTooSlow() {
        open(12);
        costs.put(1, Duration.ofSeconds(27));
        costs.put(2, Duration.ofSeconds(27));
        costs.put(3, Duration.ofSeconds(27));
        List<Integer> shown = List.of();
        for (int i = 0; i < 4; i++) {
            shown = read("1-12", TURN).pages();
        }
        assertEquals(pages(1, 12), shown, reads.toString());
    }

    @Test
    @DisplayName("a turn decides nothing for good, the whole limit does; each try is counted once, by what it was")
    void whatIsCounted() {
        open(1);
        costs.put(1, NEVER_ENDS);
        assertSays(PdfStructureExtractor.RENDER_NO_TIME, read("1-1", Duration.ofSeconds(28)).notes().get(1));
        assertSays(RenderTriesFixture.PAGE_PAUSED, read("1-1", Duration.ofSeconds(28)).notes().get(1));
        read("1-1", Duration.ofSeconds(28));
        assertEquals(2, reads.size(), "not tried a third time");
        assertEquals(2, refused("RENDER_CUT_BY_TURN"));
        assertEquals(0, refused("RENDER_TIMEOUT"));
        assertEquals("[]", warnings());

        read("1-1", null);
        assertEquals(1, refused("RENDER_TIMEOUT"));
        assertTrue(warnings().contains("no longer rendered as images: 1."), warnings());
    }

    @Test
    @DisplayName("a read whose finished pages cannot be stored gets nowhere: the page it is cut in is left alone, nothing is decided")
    void nothingStoredIsATry() throws Exception {
        open(2);
        costs.put(2, NEVER_ENDS);
        doThrow(new AttachmentStoreException("disk")).when(store).storeDerived(any(), any(), any(), argThat(d -> d.kind() == Derivation.Kind.IMAGE),
                any());
        int tries = 0;
        while (!read("1-2", null).notes().get(2).contains(RenderTriesFixture.PAGE_PAUSED)) {
            assertTrue(++tries <= 5, "still tried");
            assertEquals(tries, refused("RENDER_CUT_BY_TURN"));
        }
        assertEquals("[]", warnings());
    }

    @Test
    @DisplayName("a page is not given up for good because opening the document used most of the limit; such reads end after three limits")
    void slowOpening() {
        open(3);
        played.opening = Duration.ofSeconds(25);
        for (int page = 1; page <= 3; page++) {
            costs.put(page, Duration.ofSeconds(10));
        }
        assertSays("ask again for the rest", read("1-3", null).notes().get(1));
        assertEquals("[]", warnings(), "it had five seconds");
        assertEquals(0, refused("RENDER_TIMEOUT"));
        for (int i = 0; i < 6; i++) {
            read("1-1", null);
        }
        assertEquals(List.of(List.of(1), List.of(1), List.of(1)), reads, "three whole limits spent on it");

        now = now.plus(Duration.ofMinutes(31));
        played.opening = Duration.ofSeconds(2);
        assertEquals(List.of(1), read("1-1", null).pages());
    }

    @Test
    @DisplayName("a document that opening alone takes too long is left alone by turns after two, and for good after one whole limit")
    void openingTakesTheWholeTime() {
        open(3);
        played.opening = Duration.ofSeconds(40);
        for (int i = 0; i < 4; i++) {
            read("1-3", TURN);
        }
        assertEquals(List.of(List.of(), List.of()), reads);
        assertEquals("[]", warnings());
        assertSays("rendering this document took too long", read("1-3", null).notes().get(2));
        assertTrue(warnings().contains("Rendering a page of this PDF took longer than 30 seconds"), warnings());
    }

    @Test
    @DisplayName("once a page is drawn, earlier reads that could not open the document do not count")
    void openedAfterAll() {
        open(3);
        played.opening = Duration.ofSeconds(40);
        read("1-1", TURN);
        read("1-1", TURN);
        played.opening = Duration.ZERO;
        assertEquals(List.of(1), read("1-1", null).pages());
        played.opening = Duration.ofSeconds(40);
        read("2-2", TURN);
        assertEquals(4, reads.size(), "tried again");
    }

    @Test
    @DisplayName("pages that fail at once do not take the slots of a read from the pages behind them")
    void failuresGiveWay() {
        open(40);
        broken.addAll(pages(1, 20));
        pages(1, 20).forEach(page -> costs.put(page, Duration.ZERO));
        assertEquals(List.of(), read("1-40", null).pages());
        assertEquals(pages(1, 20), reads.get(0));

        Shown second = read("1-40", null);
        assertEquals(pages(21, 40), second.pages());
        assertEquals(pages(21, 40), reads.get(1));
        assertSays("this read's limit of 20 renderings was reached", second.notes().get(1));

        broken.clear();
        assertEquals(pages(1, 40), read("1-40", null).pages(), "they get the slots nobody else needs");
    }

    @Test
    @DisplayName("pages that fail each time do not keep the slots of a read from a page that was cut off")
    void cutBeforeFailed() {
        open(21);
        broken.addAll(pages(1, 20));
        pages(1, 20).forEach(page -> costs.put(page, Duration.ZERO));
        costs.put(21, NEVER_ENDS);
        read("1-21", TURN);
        assertEquals(pages(1, 20), reads.get(0), "as many as one read may draw");
        read("1-21", TURN);
        assertEquals(List.of(21), reads.get(1), "nobody tried it");
        costs.remove(21);
        assertEquals(List.of(21), read("1-21", TURN).pages());
        assertEquals(21, reads.get(2).get(0));
    }

    @Test
    @DisplayName("a page, or a document, given up under a shorter limit is tried again once the operator raises it, and stays given up below")
    void raisedLimit() {
        open(12);
        costs.put(5, Duration.ofSeconds(50));
        read("5-5", null);
        assertTrue(warnings().contains("longer than 30 seconds, so they are no longer rendered as images: 5."), warnings());

        doReturn(Duration.ofSeconds(60)).when(settings).renderDeadline();
        service = newNode();
        assertEquals("[]", warnings());
        costs.put(6, NEVER_ENDS);
        assertEquals(List.of(5), read("5-5", null).pages());
        read("6-6", null);
        assertEquals("[Drawing these pages of this PDF took longer than 60 seconds, so they are no longer rendered as images: 6.]", warnings());

        doReturn(LIMIT).when(settings).renderDeadline();
        String below = storedWarnings();
        assertTrue(below.contains("30 seconds, so they are no longer rendered as images: 5.") && below.contains("images: 6."), below);

        open(3);
        played.opening = Duration.ofSeconds(40);
        read("1-1", null);
        assertSays(RenderTriesFixture.RENDER_DISABLED, read("2-2", null).notes().get(2));
        doReturn(Duration.ofSeconds(60)).when(settings).renderDeadline();
        assertEquals(List.of(1, 2, 3), read(newNode(), "1-3", null).pages());
    }

    // --- several nodes, several writers ---

    @Test
    @DisplayName("a stored manifest whose bytes are lost is replaced; one that only cannot be reached is not")
    void lostOrNotReached() throws Exception {
        int page = 0;
        for (AttachmentStoreException failure : List.of(new AttachmentDamagedException("no bytes"), new AttachmentNotFoundException("gone"),
                new AttachmentStoreException("Failed to read", new MongoGridFSException("a chunk is missing")),
                new AttachmentStoreException("Failed to read", new BlobDamagedException("cut off")),
                new AttachmentStoreException("Failed to read", new NoSuchFileException("blob")),
                new AttachmentStoreException("Failed to read", new IOException("connection reset")))) {
            open(12);
            costs.put(++page, NEVER_ENDS);
            service.manifest(PDF, OWNER, SplitConfig.defaults());
            String ref = store.listDerived(PDF, Derivation.Kind.MANIFEST, OWNER).getFirst().storageRef();
            doThrow(failure).when(store).load(eq(ref), any());
            read(page + "-" + page, null);
            doCallRealMethod().when(store).load(eq(ref), any());
            assertEquals(page < 6, storedWarnings().contains("images: " + page + "."), failure + ": " + storedWarnings());
        }
    }

    @Test
    @DisplayName("a manifest that another writer replaces while it is read is looked at again, not taken as lost")
    void replacedWhileRead() throws Exception {
        for (AttachmentStoreException failure : List.of(new AttachmentDamagedException("no bytes"), new AttachmentNotFoundException("gone"))) {
            open(12);
            costs.put(5, NEVER_ENDS);
            costs.put(7, NEVER_ENDS);
            read("5-5", null);
            // Another node that has not seen page 5 until it writes.
            DocumentStructureService stale = newNode();
            doThrow(new AttachmentStoreException("Failed to read", new IOException("connection reset"))).when(store)
                    .load(argThat(ref -> !PDF.equals(ref)), any());
            stale.manifest(PDF, OWNER, SplitConfig.defaults());
            played.meanwhile = () -> {
                try {
                    doThrow(failure).doCallRealMethod().when(store).load(argThat(ref -> !PDF.equals(ref)), any());
                } catch (AttachmentStoreException e) {
                    throw new IllegalStateException(e);
                }
            };
            read(stale, "7-7", null);
            assertTrue(storedWarnings().contains("images: 5, 7."), failure + ": " + storedWarnings());
        }
    }

    @Test
    @DisplayName("a writer that hangs in the store does not hold up the others of its node for good")
    void hangingWriter() throws Exception {
        open(12);
        costs.put(5, NEVER_ENDS);
        costs.put(7, NEVER_ENDS);
        // The in-memory store does one call at a time; a real one does not.
        IAttachmentStore hanging = mock(IAttachmentStore.class, delegatesTo(store));
        service = new DocumentStructureService(hanging, played.extractor(), settings, meters);
        service.manifest(PDF, OWNER, SplitConfig.defaults());
        RenderTriesFixture.lockWait(service, Duration.ofMillis(50));
        var hangs = new CountDownLatch(1);
        var over = new CountDownLatch(1);
        doAnswer(call -> {
            hangs.countDown();
            assertTrue(over.await(30, TimeUnit.SECONDS));
            return call.getMethod().invoke(store, call.getArguments());
        }).doAnswer(call -> call.getMethod().invoke(store, call.getArguments())).when(hanging).storeDerived(any(), any(), any(),
                argThat(d -> d.kind() == Derivation.Kind.MANIFEST), any());
        try (var threads = Executors.newFixedThreadPool(2)) {
            var first = threads.submit(() -> read(service, "5-5", null));
            assertTrue(hangs.await(20, TimeUnit.SECONDS));
            try {
                threads.submit(() -> read(service, "7-7", null)).get(20, TimeUnit.SECONDS);
                assertTrue(warnings().contains("images: 7."), warnings());
            } finally {
                over.countDown();
            }
            first.get(20, TimeUnit.SECONDS);
        }
        assertTrue(warnings().contains("images: 5, 7."), "this node knows both: " + warnings());
    }

    private static void countImages(DocumentStructureService node) {
        node.blocks(new AttachmentSelector(PDF, "1-1", null, null), OWNER, SplitConfig.defaults(),
                new EffectiveDocumentsConfig.Images(EffectiveDocumentsConfig.ImageMode.EMBEDDED, PageRender.NEVER, 20, 1568, 48, 72),
                (EffectiveDocumentsConfig.Tables) null, ExtractionLimits.defaults());
    }

    private String storedWarnings() {
        service = newNode();
        return warnings();
    }

    @Test
    @DisplayName("a node that has the manifest in its cache does not draw what another gave up since, and keeps it when it adds its own")
    void warmCacheOfAnotherNode() {
        open(12);
        costs.put(5, NEVER_ENDS);
        costs.put(7, NEVER_ENDS);
        costs.put(9, NEVER_ENDS);
        DocumentStructureService a = service;
        DocumentStructureService b = newNode();
        a.manifest(PDF, OWNER, SplitConfig.defaults());
        b.manifest(PDF, OWNER, SplitConfig.defaults());

        read(a, "5-5", null);
        assertSays(RenderTriesFixture.PAGE_TOO_SLOW, read(b, "5-5", null).notes().get(5));
        assertEquals(1, reads.size());

        played.meanwhile = () -> read(a, "9-9", null);
        read(b, "7-7", null);
        assertTrue(storedWarnings().contains("no longer rendered as images: 5, 7, 9."), warnings());
    }

    @Test
    @DisplayName("a document that is not rendered any more stays so, whoever adds a page later")
    void disabledWins() {
        open(12);
        costs.put(7, NEVER_ENDS);
        DocumentStructureService a = service;
        DocumentStructureService b = newNode();
        b.manifest(PDF, OWNER, SplitConfig.defaults());
        played.meanwhile = () -> {
            played.opening = Duration.ofSeconds(40);
            read(a, "1-1", null);
            played.opening = Duration.ZERO;
        };
        read(b, "7-7", null);
        assertTrue(storedWarnings().contains("Rendering a page of this PDF took longer than 30 seconds"), warnings());
        assertFalse(warnings().contains("no longer rendered as images: "), warnings());
        assertSays(RenderTriesFixture.RENDER_DISABLED, read(b, "8-8", null).notes().get(8));
    }

    @Test
    @DisplayName("counting the images, or listing the files, from an older manifest keeps the pages given up since")
    void countingKeepsWarnings() {
        for (boolean files : new boolean[]{false, true}) {
            open(12);
            costs.put(5, NEVER_ENDS);
            DocumentStructureService b = newNode();
            b.manifest(PDF, OWNER, SplitConfig.defaults());
            read(service, "5-5", null);
            if (files) {
                b.manifest(PDF, OWNER, SplitConfig.defaults(), true);
            } else {
                countImages(b);
            }
            assertTrue(storedWarnings().contains("no longer rendered as images: 5."), warnings());
            var stored = service.manifest(PDF, OWNER, SplitConfig.defaults());
            assertEquals(files, stored.embeddedFilesListed());
            assertEquals(!files, stored.imagesCounted());
        }
    }

    @Test
    @DisplayName("a count another node stored is kept by a node that gives a page up from an older manifest")
    void warningKeepsTheCount() {
        open(12);
        costs.put(5, NEVER_ENDS);
        DocumentStructureService a = service;
        DocumentStructureService b = newNode();
        a.manifest(PDF, OWNER, SplitConfig.defaults());
        b.manifest(PDF, OWNER, SplitConfig.defaults());
        played.meanwhile = () -> {
            a.manifest(PDF, OWNER, SplitConfig.defaults(), true);
            countImages(a);
        };
        read(b, "5-5", null);
        assertTrue(storedWarnings().contains("no longer rendered as images: 5."), warnings());
        assertTrue(service.manifest(PDF, OWNER, SplitConfig.defaults()).embeddedFilesListed());
        assertTrue(service.manifest(PDF, OWNER, SplitConfig.defaults()).imagesCounted());
    }

    @Test
    @DisplayName("reads of one node that each give a page up at the same time lose none")
    void writersOfOneNode() throws Exception {
        open(16);
        pages(1, 16).forEach(page -> costs.put(page, NEVER_ENDS));
        service.manifest(PDF, OWNER, SplitConfig.defaults());
        doAnswer(call -> {
            Thread.sleep(5); // the moment between reading the manifest and writing it
            return call.callRealMethod();
        }).when(store).storeDerived(any(), any(), any(), argThat(d -> d.kind() == Derivation.Kind.MANIFEST), any());
        try (var threads = Executors.newFixedThreadPool(16)) {
            for (int page = 1; page <= 16; page++) {
                String one = page + "-" + page;
                threads.submit(() -> read(service, one, null));
            }
        }
        assertEquals(16, reads.size());
        assertTrue(storedWarnings().contains("1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16."), warnings());
    }
}
