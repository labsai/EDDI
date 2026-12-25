/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.PdfPageRenderer.Region;
import ai.labs.eddi.modules.ingestion.extract.PdfPageRenderer.Request;
import ai.labs.eddi.modules.ingestion.extract.PdfPageRenderer.Result;
import ai.labs.eddi.modules.ingestion.extract.document.ImageBlock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

@DisplayName("PdfPageRenderer: bounded page and region renders on the render executor")
class PdfPageRendererTest {

    private static final Duration LONG = Duration.ofSeconds(60);

    private static Result done(RenderExecutor.Outcome<Result> outcome) {
        if (outcome instanceof RenderExecutor.Failed<Result> failed) {
            throw new AssertionError("render failed", failed.cause());
        }
        return assertInstanceOf(RenderExecutor.Done.class, outcome).value() instanceof Result r ? r : null;
    }

    @Test
    @DisplayName("size: the DPI, lowered to fit the longest edge, then the pixel cap")
    void size() {
        var letter = PdfPageRenderer.size(612, 792, 144, 10_000, 100_000_000);
        assertEquals(1224, letter.width());
        assertEquals(1584, letter.height());
        var edge = PdfPageRenderer.size(612, 792, 144, 792, 100_000_000);
        assertEquals(792, edge.height());
        assertEquals(612, edge.width());
        var pixels = PdfPageRenderer.size(612, 792, 144, 10_000, 120_000);
        assertTrue((long) pixels.width() * pixels.height() <= 120_000, pixels.toString());
        var huge = PdfPageRenderer.size(14_400, 14_400, 200, 4096, 40_000_000);
        assertTrue(huge.width() <= PdfPageRenderer.MAX_RENDER_EDGE_PX && huge.height() <= PdfPageRenderer.MAX_RENDER_EDGE_PX, huge.toString());
        var degenerate = PdfPageRenderer.size(Float.NaN, 0, 0, 0, 0);
        assertEquals(1, degenerate.width());
    }

    @Test
    @DisplayName("a page renders as a non-blank PNG at the planned size")
    void wholePage() throws Exception {
        var size = PdfPageRenderer.size(612, 792, 72, 1568, 40_000_000);
        var result = done(new PdfPageRenderer().render(RenderFixtures.vectorChart(),
                List.of(new Request(1, null, "p-1", ImageBlock.Origin.PAGE_RENDER, size)), LONG, ExtractionLimits.defaults(),
                40_000_000));
        var rendered = result.images().getFirst();
        assertNull(rendered.failure());
        assertEquals("image/png", rendered.mimeType());
        assertEquals(612, rendered.width());
        assertEquals(792, rendered.height());
        assertFalse(PdfPageRenderer.blank(rendered.bytes()));
    }

    @Test
    @DisplayName("a region is cropped: the chart's rectangle holds the blue bars")
    void region() throws Exception {
        var region = new Region(100, 142, 320, 200);
        var size = PdfPageRenderer.size(region.width(), region.height(), 72, 1568, 40_000_000);
        var result = done(new PdfPageRenderer().render(RenderFixtures.vectorChart(),
                List.of(new Request(1, region, "f-1-1", ImageBlock.Origin.REGION_RENDER, size)), LONG, ExtractionLimits.defaults(),
                40_000_000));
        var rendered = result.images().getFirst();
        assertNull(rendered.failure());
        assertEquals(320, rendered.width());
        assertEquals(200, rendered.height());
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(rendered.bytes()));
        // the second bar: x 200..240, PDF y 460..570 → in the crop x 100..140, y
        // 222..332 from
        // the page top → 80..190 in the region
        int rgb = image.getRGB(120, 150);
        assertTrue((rgb & 0xFF) > 150 && ((rgb >> 16) & 0xFF) < 100, Integer.toHexString(rgb));
    }

    @Test
    @DisplayName("an image declaring more pixels than allowed is left out of the render, never decoded")
    void oversizedImageSkipped() throws Exception {
        var size = PdfPageRenderer.size(612, 792, 36, 1568, 1_000_000);
        var result = done(new PdfPageRenderer().render(PdfFixtures.imageBombDeclared(3000, 3000),
                List.of(new Request(1, null, "p-1", ImageBlock.Origin.PAGE_RENDER, size)), LONG, ExtractionLimits.defaults(),
                1_000_000));
        assertEquals(1, result.skippedImages());
        // a page drawn without its image is not returned as if it were whole
        assertEquals(PdfPageRenderer.IMAGE_LEFT_OUT, result.images().getFirst().failure());
    }

    @Test
    @DisplayName("a page whose forms loop is abandoned at the timeout, and its thread stops on its own")
    void loopingPageTimesOut() throws Exception {
        var executor = new RenderExecutor(1, 1);
        var renderer = new PdfPageRenderer(executor, new ImageNormalizer());
        var size = PdfPageRenderer.size(612, 792, 36, 1568, 40_000_000);
        Duration timeout = Duration.ofSeconds(2);
        byte[] pdf = RenderFixtures.loopingForms(1000, true); // built first: PDFBox's first use loads fonts
        long started = System.nanoTime();
        var outcome = renderer.render(pdf, List.of(new Request(1, null, "p-1", ImageBlock.Origin.PAGE_RENDER, size)), timeout,
                ExtractionLimits.defaults(), 40_000_000);
        long took = System.nanoTime() - started;
        Result result = done(outcome);
        assertTrue(result.cut().alone());
        assertEquals(PdfPageRenderer.TOO_SLOW, result.images().getFirst().failure());
        assertTrue(took < 2 * timeout.toNanos(), "returned after " + took / 1_000_000 + " ms");
        assertThreadFreed(executor);
    }

    private static List<Request> pages(int count) {
        var size = PdfPageRenderer.size(612, 792, 36, 1568, 40_000_000);
        return IntStream.rangeClosed(1, count).mapToObj(p -> new Request(p, null, "p-" + p, ImageBlock.Origin.PAGE_RENDER, size)).toList();
    }

    private static List<String> failures(Result result) {
        return result.images().stream().map(PdfPageRenderer.Rendered::failure).toList();
    }

    private static final Duration HOUR = Duration.ofHours(1);

    /** What the played clock is ahead of the real one. */
    private Duration ahead = Duration.ZERO;

    /**
     * Four scanned pages with an hour to draw them, on a clock that is ahead: what
     * a page takes does not depend on the machine.
     *
     * @param opening
     *            what opening the document takes
     * @param minutes
     *            what drawing the image of each page takes
     */
    private Result drawFor(Duration opening, int... minutes) throws Exception {
        var images = new AtomicInteger();
        var normalizer = spy(new ImageNormalizer());
        doAnswer(call -> {
            ahead = ahead.plusMinutes(minutes[images.getAndIncrement()]);
            return call.callRealMethod();
        }).when(normalizer).check(any(), any(), anyLong(), anyInt());
        var asked = new AtomicInteger();
        InstantSource clock = () -> {
            if (asked.getAndIncrement() == 1) {
                ahead = ahead.plus(opening); // the first time asked is the start
            }
            return Instant.now().plus(ahead);
        };
        return done(new PdfPageRenderer(new RenderExecutor(1, 1), normalizer, clock).render(RenderFixtures.scans(4), pages(4), HOUR,
                ExtractionLimits.defaults(), 40_000_000));
    }

    private static void assertMinutes(int expected, Duration duration) {
        assertEquals(expected, duration.toMillis() / 60_000.0, 2, duration.toString());
    }

    @Test
    @DisplayName("a page the deadline cuts after others were drawn is not too slow: it and the rest come in the next read")
    void cutAfterOthersIsNotTooSlow() throws Exception {
        Result result = drawFor(Duration.ZERO, 1, 1, 100);
        assertFalse(result.cut().alone());
        assertEquals(3, result.cut().page(), "not page 4, which was never begun");
        assertMinutes(58, result.cut().had());
        assertEquals(Arrays.asList(null, null, PdfPageRenderer.OUT_OF_TIME, PdfPageRenderer.OUT_OF_TIME), failures(result));
    }

    @Test
    @DisplayName("what opening the document took is not the page's: it says how long the page itself was drawn")
    void slowOpening() throws Exception {
        Result result = drawFor(Duration.ofMinutes(50), 20);
        assertEquals(1, result.cut().page());
        assertTrue(result.cut().alone());
        assertMinutes(10, result.cut().had());
        assertEquals(HOUR, result.given());
        assertEquals(Arrays.asList(PdfPageRenderer.TOO_SLOW, PdfPageRenderer.OUT_OF_TIME, PdfPageRenderer.OUT_OF_TIME,
                PdfPageRenderer.OUT_OF_TIME), failures(result));
    }

    @Test
    @DisplayName("a document that opens only after the deadline is reported as one: the time was the opening's, not page 1's")
    void openedTooLate() throws Exception {
        Result result = drawFor(Duration.ofMinutes(61));
        assertEquals(new PdfPageRenderer.Cut(0, HOUR, true), result.cut());
        assertEquals(Collections.nCopies(4, PdfPageRenderer.OUT_OF_TIME), failures(result));
        assertTrue(result.failedPages().isEmpty());
    }

    @Test
    @DisplayName("the same when the deadline ends the check of the page tree, not when the file itself is refused")
    void pageTreeTooLate() {
        byte[] wide = PdfFixtures.sharedKidsOfNumbers(4, 5_000);
        var late = new AtomicInteger();
        // The deadline lies in the past once the document is loaded.
        var renderer = new PdfPageRenderer(new RenderExecutor(1, 1), new ImageNormalizer(),
                () -> late.getAndIncrement() == 0 ? Instant.now().minus(HOUR).minus(HOUR) : Instant.now());
        assertEquals(new PdfPageRenderer.Cut(0, HOUR, true),
                done(renderer.render(wide, pages(2), HOUR, ExtractionLimits.defaults(), 40_000_000)).cut());

        assertInstanceOf(RenderExecutor.Failed.class, new PdfPageRenderer(new RenderExecutor(1, 1), new ImageNormalizer())
                .render(PdfFixtures.deepPageTree(500), pages(2), HOUR, ExtractionLimits.defaults(), 40_000_000));
    }

    @Test
    @DisplayName("a page that fails at once is told too, with the time it took")
    void failedAtOnce() throws Exception {
        var normalizer = spy(new ImageNormalizer());
        doThrow(new IOException("a broken image")).when(normalizer).check(any(), any(), anyLong(), anyInt());
        Result result = done(new PdfPageRenderer(new RenderExecutor(1, 1), normalizer).render(RenderFixtures.scans(2), pages(2), HOUR,
                ExtractionLimits.defaults(), 40_000_000));
        assertEquals(Set.of(1, 2), result.failedPages().keySet());
        assertNull(result.cut());
    }

    @Test
    @DisplayName("a page stuck inside one operator costs the pages drawn before it nothing; alone, it is too slow, and only it")
    void stuckAfterOthers() throws Exception {
        for (int stuckAt : new int[]{3, 1}) {
            var images = new AtomicInteger();
            var normalizer = spy(new ImageNormalizer());
            doAnswer(call -> {
                if (images.incrementAndGet() == stuckAt) {
                    long until = System.nanoTime() + Duration.ofSeconds(6).toNanos();
                    while (System.nanoTime() < until) {
                        LockSupport.parkNanos(1_000_000);
                    }
                }
                return call.callRealMethod();
            }).when(normalizer).check(any(), any(), anyLong(), anyInt());
            var outcome = new PdfPageRenderer(new RenderExecutor(1, 1), normalizer).render(RenderFixtures.scans(4), pages(4),
                    Duration.ofSeconds(2), ExtractionLimits.defaults(), 40_000_000);
            if (stuckAt == 1) {
                assertTrue(done(outcome).cut().alone());
                assertEquals(1, done(outcome).cut().page());
                assertEquals(Arrays.asList(PdfPageRenderer.TOO_SLOW, PdfPageRenderer.OUT_OF_TIME, PdfPageRenderer.OUT_OF_TIME,
                        PdfPageRenderer.OUT_OF_TIME), failures(done(outcome)));
            } else {
                assertFalse(done(outcome).cut().alone());
                assertEquals(3, done(outcome).cut().page());
                assertEquals(Arrays.asList(null, null, PdfPageRenderer.OUT_OF_TIME, PdfPageRenderer.OUT_OF_TIME), failures(done(outcome)));
            }
        }
    }

    @Test
    @DisplayName("a page that comes after one that used much of the time and could not be drawn is not judged either")
    void stuckAfterASlowFailure() throws Exception {
        var images = new AtomicInteger();
        var normalizer = spy(new ImageNormalizer());
        doAnswer(call -> {
            long until = System.nanoTime() + Duration.ofSeconds(images.incrementAndGet() == 1 ? 1 : 6).toNanos();
            while (System.nanoTime() < until) {
                LockSupport.parkNanos(1_000_000);
            }
            throw new IOException("a broken image: the page is not drawn whole");
        }).when(normalizer).check(any(), any(), anyLong(), anyInt());

        Result result = done(new PdfPageRenderer(new RenderExecutor(1, 1), normalizer).render(RenderFixtures.scans(2), pages(2),
                Duration.ofSeconds(2), ExtractionLimits.defaults(), 40_000_000));

        assertFalse(result.cut().alone());
        assertEquals(2, result.cut().page());
        assertEquals(Set.of(1), result.failedPages().keySet());
        assertNull(result.images().getFirst().bytes());
        assertEquals(PdfPageRenderer.OUT_OF_TIME, failures(result).getLast());
    }

    private static void assertThreadFreed(RenderExecutor executor) throws InterruptedException {
        // The render checks its deadline every few operators: its thread is free again
        // soon, not after the billion strokes the page asks for.
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (executor.active() > 0 && System.nanoTime() < until) {
            Thread.sleep(20);
        }
        assertEquals(0, executor.active(), "the render still holds its thread");
    }

    @Test
    @DisplayName("a page whose own content never finishes drawing is stopped by the per-operator check: its thread is freed")
    void operatorLoopIsAbandoned() throws Exception {
        var executor = new RenderExecutor(1, 1);
        var renderer = new PdfPageRenderer(executor, new ImageNormalizer());
        var size = PdfPageRenderer.size(612, 792, 36, 1568, 40_000_000);
        byte[] pdf = RenderFixtures.heavyStrokes(200_000);
        var outcome = renderer.render(pdf, List.of(new Request(1, null, "p-1", ImageBlock.Origin.PAGE_RENDER, size)), Duration.ofSeconds(2),
                ExtractionLimits.defaults(), 40_000_000);
        assertTrue(done(outcome).cut().alone(), "stopped by its own check, not abandoned by the executor");
        assertThreadFreed(executor);
    }

    @Test
    @DisplayName("six scanned pages in one call each get their own decode budget: none renders blank")
    void scansEachGetTheirOwnBudget() throws Exception {
        // 2 MB of decode budget per rendering; each scan costs about 1.2 MB to decode,
        // so
        // a budget shared by the call would leave the later pages white
        var limits = new ExtractionLimits(200_000, 500, 5_000, 64, 1024 * 1024);
        var size = PdfPageRenderer.size(612, 792, 36, 1568, 40_000_000);
        List<Request> requests = new ArrayList<>();
        for (int page = 1; page <= 6; page++) {
            requests.add(new Request(page, null, "p-" + page, ImageBlock.Origin.PAGE_RENDER, size));
        }
        var result = done(new PdfPageRenderer().render(RenderFixtures.scans(6), requests, LONG, limits, 40_000_000));
        for (var rendered : result.images()) {
            assertNull(rendered.failure(), rendered.toString());
            assertFalse(PdfPageRenderer.blank(rendered.bytes()), rendered.toString());
        }
        assertEquals(0, result.skippedImages());
    }

    @Test
    @DisplayName("a file that is no PDF fails, it does not throw")
    void notPdf() {
        var size = PdfPageRenderer.size(612, 792, 36, 1568, 40_000_000);
        var outcome = new PdfPageRenderer().render("not a pdf".getBytes(),
                List.of(new Request(1, null, "p-1", ImageBlock.Origin.PAGE_RENDER, size)), LONG, ExtractionLimits.defaults(), 40_000_000);
        assertInstanceOf(RenderExecutor.Failed.class, outcome);
    }

    @Test
    @DisplayName("identical renderings under two ids have different bytes, and both still decode")
    void taggedBytes() throws Exception {
        var region = new Region(100, 172, 400, 120);
        var size = PdfPageRenderer.size(region.width(), region.height(), 72, 1568, 40_000_000);
        var result = done(new PdfPageRenderer().render(RenderFixtures.ruledTable(),
                List.of(new Request(1, region, "t-1-1", ImageBlock.Origin.REGION_RENDER, size),
                        new Request(1, region, "t-1-2", ImageBlock.Origin.REGION_RENDER, size)),
                LONG, ExtractionLimits.defaults(), 40_000_000));
        byte[] first = result.images().get(0).bytes();
        byte[] second = result.images().get(1).bytes();
        assertFalse(Arrays.equals(first, second));
        assertNotNull(ImageIO.read(new ByteArrayInputStream(first)));
        BufferedImage plain = new BufferedImage(20, 10, BufferedImage.TYPE_INT_RGB);
        byte[] jpeg = PdfPageRenderer.tagJpeg(ImageNormalizer.jpeg(plain), "p-3");
        BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(jpeg));
        assertEquals(20, decoded.getWidth());
        assertTrue(new String(jpeg, StandardCharsets.ISO_8859_1).contains(PdfPageRenderer.tag("p-3")));
    }

    @Test
    @DisplayName("rendering is available here, and the probe renders text")
    void available() {
        var availability = PdfPageRenderer.availability();
        assertTrue(availability.available(), availability.reason());
    }

    @Test
    @DisplayName("a render abandoned between two pages blames neither: what was drawn is kept and the next page stays untried")
    void abandonedBetweenPages() throws Exception {
        var release = new CountDownLatch(1);
        var asked = new AtomicInteger();
        InstantSource clock = () -> {
            String caller = StackWalker.getInstance().walk(frames -> frames.skip(1).findFirst().orElseThrow().getMethodName());
            // The third time the render loop itself asks: after page 1, before page 2
            // begins
            if (caller.equals("renderHere") && asked.incrementAndGet() == 3) {
                boolean interrupted = false;
                while (true) {
                    try {
                        release.await(30, TimeUnit.SECONDS);
                        break;
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            return Instant.now();
        };
        try {
            Result result = done(new PdfPageRenderer(new RenderExecutor(1, 1), new ImageNormalizer(), clock).render(
                    RenderFixtures.scans(2), pages(2), Duration.ofSeconds(8), ExtractionLimits.defaults(), 40_000_000));

            assertEquals(Arrays.asList(null, PdfPageRenderer.OUT_OF_TIME), failures(result));
            assertNull(result.cut());
        } finally {
            release.countDown();
        }
    }
}
