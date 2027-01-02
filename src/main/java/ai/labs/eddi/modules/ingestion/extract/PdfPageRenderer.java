/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.document.ImageBlock;
import ai.labs.eddi.modules.ingestion.extract.document.RenderTime;
import org.apache.pdfbox.io.MemoryUsageSetting;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.jboss.logging.Logger;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.zip.CRC32;

/**
 * Renders pages, or rectangles of pages, of a PDF as images: for what a vision
 * model cannot get from the embedded images — vector figures, scanned pages,
 * ruled tables.
 *
 * <p>
 * Rendering <b>executes the page's program</b>, so every render
 * <ul>
 * <li>runs on a {@link RenderExecutor} thread, never the caller's, stops at its
 * deadline and returns what it has, and is abandoned when it cannot
 * ({@link RenderExecutor.TimedOut});</li>
 * <li>gives each rendering a decode budget of its own, and returns none that
 * had to leave an image out;</li>
 * <li>opens <b>its own</b> copy of the document on that thread, through
 * {@link BoundedPdfLoader}, with a {@link PdfDecodeBudget} armed there — the
 * budget is per thread, so the caller's would not see it — and closes it before
 * it returns. The caller's document is never touched from two threads;</li>
 * <li>is drawn by {@link DeadlinePageDrawer}: deadline and abandon flag checked
 * every few operators, an operator cap, form depth and {@code q} depth capped,
 * every image checked before PDFBox decodes it;</li>
 * <li>is sized before anything is allocated ({@link #size}): the resolution is
 * lowered until the longest edge and the pixel count fit, so one raster is at
 * most {@code maxPixels} × 4 bytes;</li>
 * <li>is encoded at once and its raster dropped: a request holds at most one
 * raster, and all of a call's encoded images together at most
 * {@link #MAX_ENCODED_BYTES_PER_CALL}.</li>
 * </ul>
 * Stateless apart from its executor.
 */
public final class PdfPageRenderer {

    private static final Logger LOGGER = Logger.getLogger(PdfPageRenderer.class);

    /** Most operators and glyphs one call's renders may run, over all pages. */
    static final long MAX_OPERATORS = 20_000_000L;

    /**
     * Most bytes of encoded images one call holds; past it the rest are not
     * rendered.
     */
    static final long MAX_ENCODED_BYTES_PER_CALL = 32L * 1024 * 1024;

    /** A page render larger than this as PNG is sent as JPEG instead. */
    static final int PNG_PAGE_BYTES = 2 * 1024 * 1024;

    /**
     * How long the availability probe may take: the first render scans the fonts.
     */
    static final Duration PROBE_TIMEOUT = Duration.ofSeconds(60);

    /**
     * Longest edge of any rendering, whatever {@code images.maxEdgePx} allows: a
     * render holds its raster and up to {@link DeadlinePageDrawer#MAX_GROUP_DEPTH}
     * group rasters of the same size at once, 4 bytes a pixel — at this edge about
     * 84 MB in the worst case.
     */
    static final int MAX_RENDER_EDGE_PX = 2048;

    /**
     * Why a request was not rendered, as a clause that completes "not included: …".
     */
    static final String OVER_CALL_BYTES = "the images rendered for this read already take as much space as one read may hold";
    static final String COULD_NOT_RENDER = "it could not be rendered";

    private static volatile Availability availability;

    private final RenderExecutor executor;
    private final ImageNormalizer normalizer;
    private final InstantSource clock;

    /** On the shared executor. */
    public PdfPageRenderer() {
        this(RenderExecutor.shared(), new ImageNormalizer());
    }

    PdfPageRenderer(RenderExecutor executor, ImageNormalizer normalizer) {
        this(executor, normalizer, InstantSource.system());
    }

    /**
     * @param clock
     *            what a render's time is measured with; tests let it run ahead
     */
    PdfPageRenderer(RenderExecutor executor, ImageNormalizer normalizer, InstantSource clock) {
        this.executor = Objects.requireNonNull(executor, "executor");
        this.normalizer = Objects.requireNonNull(normalizer, "normalizer");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * A rectangle of a page, in PDF user units from the crop box's left and
     * <b>top</b> edge, as text and image positions are given; the page's own
     * {@code /Rotate} is not applied.
     */
    public record Region(float x, float y, float width, float height) {
    }

    /**
     * One image to render.
     *
     * @param page
     *            1-based
     * @param region
     *            the rectangle to crop to, or null for the whole page
     * @param imageId
     *            its id among the document's derived images
     * @param origin
     *            {@link ImageBlock.Origin#PAGE_RENDER} or
     *            {@link ImageBlock.Origin#REGION_RENDER}
     * @param size
     *            the scale and pixel size, from {@link #size}
     */
    public record Request(int page, Region region, String imageId, ImageBlock.Origin origin, Size size) {
        public Request {
            Objects.requireNonNull(imageId, "imageId");
            Objects.requireNonNull(origin, "origin");
            Objects.requireNonNull(size, "size");
        }
    }

    /**
     * A rendering's scale (pixels per user unit) and its size in pixels.
     */
    public record Size(float scale, int width, int height) {
    }

    /**
     * What one request produced: an encoded image, or why there is none.
     *
     * @param failure
     *            null when rendered, else a clause that completes "not included: …"
     */
    public record Rendered(Request request, byte[] bytes, String mimeType, int width, int height, String failure) {

        static Rendered failed(Request request, String why) {
            return new Rendered(request, null, null, 0, 0, why);
        }

        @Override
        public String toString() {
            return "Rendered[" + request.imageId() + ", " + (failure == null ? mimeType + ", " + width + "x" + height : failure) + "]";
        }
    }

    /**
     * What one call rendered.
     *
     * @param images
     *            one per request, in request order
     * @param skippedImages
     *            images the pages draw that were left out because they failed a
     *            check; a rendering that left one out is not returned
     * @param given
     *            how long the renderings could take, once a thread had them
     * @param cut
     *            the page the deadline stopped, or null when none was: not those
     *            that were never begun
     * @param failedPages
     *            by page: how long drawing it took, of those that could not be
     *            drawn for a reason of their own
     */
    public record Result(List<Rendered> images, int skippedImages, Duration given, Cut cut, Map<Integer, Duration> failedPages) {
        public Result {
            images = List.copyOf(images);
            failedPages = Map.copyOf(failedPages);
        }
    }

    /**
     * A page the deadline stopped.
     *
     * @param page
     *            1-based; 0 when opening the document took the whole time
     * @param had
     *            how long it was drawn
     * @param alone
     *            whether no other page took the time and it still ran past the
     *            deadline: a page that is too slow for {@code had}. One that others
     *            were drawn before is only left, with the rest, for the next read
     *            ({@link #OUT_OF_TIME})
     */
    public record Cut(int page, Duration had, boolean alone) {
    }

    /**
     * The scale and pixel size of rendering {@code widthPt × heightPt} user units:
     * {@code dpi}, lowered until the longest edge is at most {@code maxEdgePx}
     * (never above {@link #MAX_RENDER_EDGE_PX}) and the pixel count at most
     * {@code maxPixels}. Computed before anything is drawn, and the same for the
     * same inputs, so a rendering kept earlier is found again at the size it was
     * kept.
     */
    public static Size size(float widthPt, float heightPt, int dpi, int maxEdgePx, long maxPixels) {
        double width = Math.max(1, finite(widthPt));
        double height = Math.max(1, finite(heightPt));
        double scale = Math.max(1, dpi) / 72.0;
        double longest = Math.max(width, height);
        int edge = Math.clamp(maxEdgePx, 1, MAX_RENDER_EDGE_PX);
        if (longest * scale > edge) {
            scale = edge / longest;
        }
        double pixels = width * height * scale * scale;
        if (pixels > Math.max(1, maxPixels)) {
            scale = Math.sqrt(Math.max(1, maxPixels) / (width * height));
        }
        int w = (int) Math.max(1, Math.min(Integer.MAX_VALUE, Math.floor(width * scale)));
        int h = (int) Math.max(1, Math.min(Integer.MAX_VALUE, Math.floor(height * scale)));
        return new Size((float) scale, w, h);
    }

    private static double finite(float value) {
        return Float.isFinite(value) ? value : 1;
    }

    /**
     * Renders {@code requests} from {@code pdf} on the executor. Once a render
     * thread has taken the work it has {@code timeout}: past it, the rendering in
     * progress stops at its next check ({@link Result#cut()}), and the requests not
     * reached are returned as not rendered; what was rendered before is kept. The
     * executor abandons the work only if it has not returned {@link #GRACE} after
     * that — a rendering stuck inside one operator; the renderings finished before
     * that one are returned all the same. Waiting for a thread takes at most
     * {@code timeout} more ({@link RenderExecutor}).
     *
     * @param limits
     *            the parser's scratch space and the decode budget of the render's
     *            own copy of the document
     */
    public RenderExecutor.Outcome<Result> render(byte[] pdf, List<Request> requests, Duration timeout, ExtractionLimits limits,
                                                 long maxPixels) {
        return render(pdf, requests, new RenderTime(timeout, null), limits, maxPixels);
    }

    /**
     * {@link #render(byte[], List, Duration, ExtractionLimits, long)} for a read
     * whose waiting and drawing may have to share one time.
     */
    RenderExecutor.Outcome<Result> render(byte[] pdf, List<Request> requests, RenderTime time, ExtractionLimits limits, long maxPixels) {
        Objects.requireNonNull(pdf, "pdf");
        List<Request> work = List.copyOf(requests);
        ExtractionLimits bounds = limits == null ? ExtractionLimits.defaults() : limits;
        ImageLimits imageLimits = ImageLimits.defaults().withMaxPixels(maxPixels);
        // The deadline counts from when a render thread takes the work, as the
        // executor's does: time in the queue is not the document's fault.
        Progress progress = new Progress(clock);
        var outcome = executor.<Result>run(
                (abandoned, waited) -> renderHere(pdf, work, time.drawingAfter(waited), abandoned, bounds, imageLimits, progress),
                waited -> time.timeoutAfter(waited, GRACE), time.maxWait());
        if (outcome instanceof RenderExecutor.TimedOut<Result>) {
            Result finished = progress.whenAbandoned(work);
            return finished != null ? new RenderExecutor.Done<>(finished) : outcome;
        }
        return outcome;
    }

    /**
     * How far one call's renderings are, written by the render thread and read by
     * the caller when the executor gave up on that thread.
     */
    private static final class Progress {
        private final InstantSource clock;
        private final List<Rendered> done = new ArrayList<>();
        private Duration given;
        private Instant deadline;
        private Instant drawingSince;
        private Instant pageSince;
        /** Whether a page is being drawn now; {@link #pageSince} stays after it. */
        private boolean drawing;
        private boolean drew;
        private int skippedImages;
        private Cut cut;
        private final Map<Integer, Duration> failedPages = new HashMap<>();

        Progress(InstantSource clock) {
            this.clock = clock;
        }

        /** The document is open: from now on the time goes to its pages. */
        synchronized void opened(Duration given, Instant deadline) {
            this.given = given;
            this.deadline = deadline;
            this.drawingSince = clock.instant();
        }

        synchronized void begin() {
            pageSince = clock.instant();
            drawing = true;
        }

        synchronized void end(Rendered one, int skippedSoFar) {
            done.add(one);
            drew |= one.bytes() != null;
            if (one.failure() != null && cut == null && pageSince != null) {
                failedPages.merge(one.request().page(), Duration.between(pageSince, clock.instant()), Duration::plus);
            }
            skippedImages = skippedSoFar;
            drawing = false;
        }

        synchronized void notBegun(Rendered one, int skippedSoFar) {
            done.add(one);
            skippedImages = skippedSoFar;
        }

        /**
         * The deadline is over; when no page was begun, opening the document took it.
         */
        synchronized void outOfTime(Request request, int skippedSoFar) {
            if (pageSince == null && cut == null) {
                cut = new Cut(0, given, true);
            }
            notBegun(Rendered.failed(request, OUT_OF_TIME), skippedSoFar);
        }

        /** @return whether it had the time to itself */
        synchronized boolean cut(Request request) {
            cut = new Cut(request.page(), Duration.between(pageSince, deadline), alone());
            return cut.alone();
        }

        /**
         * Whether the page being drawn had the time to itself: nothing was drawn before
         * it, and what was tried before it took next to nothing.
         */
        private boolean alone() {
            return !drew && Duration.between(drawingSince, pageSince).multipliedBy(10)
                    .compareTo(Duration.between(drawingSince, deadline)) <= 0;
        }

        synchronized Result result() {
            return new Result(done, skippedImages, given, cut, failedPages);
        }

        /**
         * What a call that never returned had finished; the page it is stuck in is the
         * one that was cut, and none when it stopped between two pages. Null when it
         * had not begun any.
         */
        synchronized Result whenAbandoned(List<Request> requests) {
            if (pageSince == null) {
                return null;
            }
            List<Rendered> all = new ArrayList<>(done);
            if (drawing && all.size() < requests.size() && cut == null) {
                Request stuck = requests.get(all.size());
                all.add(Rendered.failed(stuck, cut(stuck) ? TOO_SLOW : OUT_OF_TIME));
            }
            for (Request missed : requests.subList(all.size(), requests.size())) {
                all.add(Rendered.failed(missed, OUT_OF_TIME));
            }
            return new Result(all, skippedImages, given, cut, failedPages);
        }
    }

    /**
     * How long past its deadline a render may take to stop and return what it has,
     * before the executor abandons it.
     */
    static final Duration GRACE = Duration.ofSeconds(2);

    /** Why a request was not reached: the read's time for renderings ran out. */
    static final String OUT_OF_TIME = "the time this read may spend on renderings ran out; ask again for the rest";

    /**
     * Why a rendering stopped: the page took longer than a read's renderings may,
     * and had that time to itself.
     */
    static final String TOO_SLOW = "drawing it took longer than a read's renderings may take";

    /**
     * Why a rendering is not returned: an image on it could not be drawn within the
     * limits.
     */
    static final String IMAGE_LEFT_OUT = "an image on it could not be drawn within the limits";

    /**
     * The whole render, on the executor thread. The document is opened under one
     * decode budget; each rendering then gets a budget of its own, so the images of
     * one page never eat into the next page's allowance.
     */
    private Result renderHere(byte[] pdf, List<Request> requests, Duration given, BooleanSupplier abandoned, ExtractionLimits limits,
                              ImageLimits imageLimits, Progress progress) {
        Instant deadline = clock.instant().plus(given);
        try {
            PDDocument document;
            try (var loading = PdfDecodeBudget.open(limits.maxDecodedBytes(), wallClock(deadline))) {
                PDDocument opened = null;
                try {
                    opened = BoundedPdfLoader.load(pdf, MemoryUsageSetting.setupMainMemoryOnly(limits.maxUncompressedBytes()).streamCache);
                    document = opened;
                    if (document.isEncrypted()) {
                        throw new UnreadableDocumentException(PdfWindowReader.PROTECTED);
                    }
                    PdfStructureExtractor.requireReadablePageTree(document, deadline);
                } catch (RuntimeException e) {
                    if (opened != null) {
                        opened.close();
                    }
                    if (!abandoned.getAsBoolean() && clock.instant().isAfter(deadline)) {
                        // Not a fault of the file's: said, so that the next reads do not all pay for it
                        progress.opened(given, deadline);
                        requests.forEach(request -> progress.outOfTime(request, 0));
                        return progress.result();
                    }
                    throw e;
                }
                if (loading.exceeded()) {
                    document.close();
                    throw new UnreadableDocumentException("Rendering this PDF would decode more than one read may.");
                }
            }
            try (document) {
                var renderer = new DeadlinePdfRenderer(document, deadline, abandoned, MAX_OPERATORS, imageLimits, normalizer);
                long held = 0;
                boolean cut = false;
                progress.opened(given, deadline);
                for (Request request : requests) {
                    if (cut || clock.instant().isAfter(deadline)) {
                        progress.outOfTime(request, renderer.skippedImages());
                        continue;
                    }
                    if (held >= MAX_ENCODED_BYTES_PER_CALL) {
                        progress.notBegun(Rendered.failed(request, OVER_CALL_BYTES), renderer.skippedImages());
                        continue;
                    }
                    progress.begin();
                    Rendered one;
                    try (var budget = PdfDecodeBudget.open(limits.maxDecodedBytes(), wallClock(deadline))) {
                        int skippedBefore = renderer.skippedImages();
                        one = renderOne(document, renderer, request, abandoned, deadline, imageLimits);
                        if (one.failure() == null && budget.exceeded()) {
                            one = Rendered.failed(request, "drawing it would decode more than one rendering may");
                        } else if (one.failure() == null && renderer.skippedImages() > skippedBefore) {
                            // a page drawn without its images would be stored as if it were whole
                            one = Rendered.failed(request, IMAGE_LEFT_OUT);
                        }
                    }
                    if (TOO_SLOW.equals(one.failure())) {
                        cut = true;
                        if (!progress.cut(request)) {
                            one = Rendered.failed(request, OUT_OF_TIME);
                        }
                    }
                    if (one.bytes() != null) {
                        held += one.bytes().length;
                    }
                    BoundedPdfLoader.requireWithinCap(document);
                    progress.end(one, renderer.skippedImages());
                }
                return progress.result();
            }
        } catch (IOException e) {
            throw new UnreadableDocumentException("This file could not be read as a PDF.", e);
        } catch (StackOverflowError e) {
            throw new UnreadableDocumentException("This PDF's structure is nested too deeply to be rendered.");
        }
    }

    /** The deadline on the clock the decode budget reads. */
    private Instant wallClock(Instant deadline) {
        return Instant.now().plus(Duration.between(clock.instant(), deadline));
    }

    /**
     * How many times the pixel cap the whole page may be when only a region of it
     * is drawn.
     */
    private static final int WHOLE_PAGE_PIXELS_PER_CAP = 4;

    private Rendered renderOne(PDDocument document, DeadlinePdfRenderer renderer, Request request, BooleanSupplier abandoned,
                               Instant deadline, ImageLimits imageLimits) {
        if (request.page() < 1 || request.page() > document.getNumberOfPages()) {
            return Rendered.failed(request, COULD_NOT_RENDER);
        }
        Size size = request.size();
        if ((long) size.width() * size.height() > imageLimits.maxPixels()) {
            return Rendered.failed(request, "it would have more pixels than one image may have");
        }
        if (request.region() != null) {
            // PDFBox sizes a transparency group's raster from the whole page at this scale,
            // not from the bitmap a region is drawn into, and allocates it before any hook
            // of ours runs. So a region of a page whose whole is too big is not rendered.
            PDRectangle crop = document.getPage(request.page() - 1).getCropBox();
            double pagePixels = (double) crop.getWidth() * crop.getHeight() * size.scale() * size.scale();
            if (pagePixels > WHOLE_PAGE_PIXELS_PER_CAP * imageLimits.maxPixels()) {
                return Rendered.failed(request, "the page it is cut from would be too large to draw at that scale");
            }
        }
        BufferedImage image = new BufferedImage(size.width(), size.height(), BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setBackground(Color.WHITE);
            graphics.clearRect(0, 0, size.width(), size.height());
            if (request.region() != null) {
                graphics.translate(-request.region().x() * size.scale(), -request.region().y() * size.scale());
            }
            PdfStructure.drawn();
            PdfResourceUse.pageStarts(document.getPage(request.page() - 1), true);
            renderer.forPage(request.page());
            renderer.renderPageToGraphics(request.page() - 1, graphics, size.scale());
            if (clock.instant().isAfter(deadline)) {
                // PDFBox swallowed the drawer's stop somewhere: the page is not whole
                return Rendered.failed(request, TOO_SLOW);
            }
        } catch (DeadlinePageDrawer.RenderStopped stopped) {
            if (abandoned.getAsBoolean()) {
                throw stopped; // the executor has given up on this render
            }
            return Rendered.failed(request, clock.instant().isAfter(deadline) ? TOO_SLOW : "drawing it takes more steps than one image may");
        } catch (IOException | RuntimeException e) {
            // a decode budget passed here is this rendering's own: the caller turns it
            // into this request's refusal
            if (abandoned.getAsBoolean()) {
                throw new DeadlinePageDrawer.RenderStopped("render stopped");
            }
            if (clock.instant().isAfter(deadline)) {
                return Rendered.failed(request, TOO_SLOW);
            }
            LOGGER.debugf("A PDF page could not be rendered: %s", e.getClass().getSimpleName());
            return Rendered.failed(request, COULD_NOT_RENDER);
        } finally {
            graphics.dispose();
        }
        try {
            return encode(request, image);
        } catch (IOException e) {
            return Rendered.failed(request, COULD_NOT_RENDER);
        }
    }

    /**
     * PNG, which keeps lines and text sharp; a whole page too large as PNG — a
     * scan, usually — as JPEG; either way at most
     * {@link ImageLimits#DEFAULT_MAX_ENCODED_BYTES}.
     */
    private static Rendered encode(Request request, BufferedImage image) throws IOException {
        byte[] png = ImageNormalizer.png(image);
        boolean page = request.origin() == ImageBlock.Origin.PAGE_RENDER;
        if ((!page || png.length <= PNG_PAGE_BYTES) && png.length <= ImageLimits.DEFAULT_MAX_ENCODED_BYTES) {
            return new Rendered(request, tagPng(png, request.imageId()), "image/png", image.getWidth(), image.getHeight(), null);
        }
        byte[] jpeg = ImageNormalizer.jpeg(image);
        if (jpeg.length <= ImageLimits.DEFAULT_MAX_ENCODED_BYTES) {
            return new Rendered(request, tagJpeg(jpeg, request.imageId()), "image/jpeg", image.getWidth(), image.getHeight(), null);
        }
        return Rendered.failed(request, "even as JPEG it is larger than one image may be");
    }

    /**
     * The text every rendering carries: its id. The attachment store keeps one copy
     * of identical bytes, so two renderings that look alike — a repeated table, two
     * blank pages — would otherwise share one stored file under the first one's id:
     * the second would be rendered again on every read and missing from the
     * document's count of renderings.
     */
    static String tag(String imageId) {
        return "eddi-render " + imageId;
    }

    /**
     * {@code png} with a {@code tEXt} chunk carrying {@link #tag} before its last
     * chunk ({@code IEND}).
     */
    static byte[] tagPng(byte[] png, String imageId) {
        byte[] keyword = "Comment".getBytes(StandardCharsets.ISO_8859_1);
        byte[] text = tag(imageId).getBytes(StandardCharsets.ISO_8859_1);
        byte[] data = new byte[keyword.length + 1 + text.length];
        System.arraycopy(keyword, 0, data, 0, keyword.length);
        System.arraycopy(text, 0, data, keyword.length + 1, text.length);
        byte[] type = "tEXt".getBytes(StandardCharsets.ISO_8859_1);
        var crc = new CRC32();
        crc.update(type);
        crc.update(data);
        ByteBuffer chunk = ByteBuffer.allocate(12 + data.length);
        chunk.putInt(data.length).put(type).put(data).putInt((int) crc.getValue());
        int iend = png.length - 12; // IEND: length 0, type, CRC
        byte[] out = new byte[png.length + chunk.capacity()];
        System.arraycopy(png, 0, out, 0, iend);
        System.arraycopy(chunk.array(), 0, out, iend, chunk.capacity());
        System.arraycopy(png, iend, out, iend + chunk.capacity(), 12);
        return out;
    }

    /**
     * {@code jpeg} with a {@code COM} segment carrying {@link #tag} right after its
     * start marker.
     */
    static byte[] tagJpeg(byte[] jpeg, String imageId) {
        byte[] text = tag(imageId).getBytes(StandardCharsets.ISO_8859_1);
        byte[] out = new byte[jpeg.length + 4 + text.length];
        out[0] = jpeg[0];
        out[1] = jpeg[1];
        out[2] = (byte) 0xFF;
        out[3] = (byte) 0xFE;
        int length = text.length + 2;
        out[4] = (byte) (length >> 8);
        out[5] = (byte) length;
        System.arraycopy(text, 0, out, 6, text.length);
        System.arraycopy(jpeg, 2, out, 6 + text.length, jpeg.length - 2);
        return out;
    }

    // --- availability ---

    /**
     * Whether pages can be rendered here: the JVM's font system starts, and a
     * one-page PDF with text renders to something other than white on the render
     * executor. The first answer is kept. A container without fontconfig and fonts
     * fails here — the JDK throws an {@code Error}, not an empty list — so the
     * probe catches everything.
     */
    public static Availability availability() {
        Availability known = availability;
        if (known != null) {
            return known;
        }
        synchronized (PdfPageRenderer.class) {
            if (availability == null) {
                availability = probe(new PdfPageRenderer());
            }
            return availability;
        }
    }

    /**
     * Whether rendering works.
     *
     * @param reason
     *            null when available, else why not — no document text
     */
    public record Availability(boolean available, String reason) {
    }

    static Availability probe(PdfPageRenderer renderer) {
        try {
            String[] families = GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames();
            if (families == null || families.length == 0) {
                return new Availability(false, "no fonts are installed");
            }
            byte[] pdf = probeDocument();
            Size size = size(200, 60, 72, 200, 12_000);
            var outcome = renderer.render(pdf, List.of(new Request(1, null, "probe", ImageBlock.Origin.PAGE_RENDER, size)), PROBE_TIMEOUT,
                    ExtractionLimits.defaults(), 1_000_000);
            if (!(outcome instanceof RenderExecutor.Done<Result> done) || done.value() == null || done.value().images().isEmpty()
                    || done.value().images().getFirst().bytes() == null) {
                return new Availability(false, "a test page could not be rendered (" + outcome.getClass().getSimpleName() + ")");
            }
            if (blank(done.value().images().getFirst().bytes())) {
                return new Availability(false, "a test page rendered blank");
            }
            return new Availability(true, null);
        } catch (Throwable t) { // NOSONAR: the JDK's font system throws Errors when it cannot start
            return new Availability(false, "the font system cannot start (" + t.getClass().getSimpleName() + ")");
        }
    }

    private static byte[] probeDocument() throws IOException {
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage(new PDRectangle(200, 60));
            document.addPage(page);
            try (PDPageContentStream content = new PDPageContentStream(document, page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD), 36);
                content.newLineAtOffset(10, 15);
                content.showText("EDDI");
                content.endText();
            }
            var out = new ByteArrayOutputStream();
            document.save(out);
            return out.toByteArray();
        }
    }

    /** Whether an encoded image has no dark pixel. */
    static boolean blank(byte[] encoded) throws IOException {
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(encoded));
        if (image == null) {
            return true;
        }
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                int rgb = image.getRGB(x, y);
                int luma = ((rgb >> 16) & 0xFF) + ((rgb >> 8) & 0xFF) + (rgb & 0xFF);
                if (luma < 3 * 128) {
                    return false;
                }
            }
        }
        return true;
    }
}
