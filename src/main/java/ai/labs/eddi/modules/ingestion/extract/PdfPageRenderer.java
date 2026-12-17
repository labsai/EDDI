/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.document.ImageBlock;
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
import java.util.ArrayList;
import java.util.List;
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
 * <li>runs on a {@link RenderExecutor} thread, never the caller's, and is
 * abandoned at its timeout ({@link RenderExecutor.TimedOut});</li>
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

    /** On the shared executor. */
    public PdfPageRenderer() {
        this(RenderExecutor.shared(), new ImageNormalizer());
    }

    PdfPageRenderer(RenderExecutor executor, ImageNormalizer normalizer) {
        this.executor = Objects.requireNonNull(executor, "executor");
        this.normalizer = Objects.requireNonNull(normalizer, "normalizer");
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
     *            images the pages draw that were left out of the renders because
     *            they failed a check
     */
    public record Result(List<Rendered> images, int skippedImages) {
        public Result {
            images = List.copyOf(images);
        }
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
     * Renders {@code requests} from {@code pdf} on the executor: at most
     * {@code timeout} once a render thread has taken the work, and as long again
     * waiting for one ({@link RenderExecutor}).
     *
     * @param limits
     *            the parser's scratch space and the decode budget of the render's
     *            own copy of the document
     */
    public RenderExecutor.Outcome<Result> render(byte[] pdf, List<Request> requests, Duration timeout, ExtractionLimits limits,
                                                 long maxPixels) {
        Objects.requireNonNull(pdf, "pdf");
        List<Request> work = List.copyOf(requests);
        ExtractionLimits bounds = limits == null ? ExtractionLimits.defaults() : limits;
        ImageLimits imageLimits = ImageLimits.defaults().withMaxPixels(maxPixels);
        // The deadline counts from when a render thread takes the work, as the
        // executor's does: time in the queue is not the document's fault.
        return executor.run(abandoned -> renderHere(pdf, work, Instant.now().plus(timeout), abandoned, bounds, imageLimits), timeout);
    }

    /** The whole render, on the executor thread. */
    private Result renderHere(byte[] pdf, List<Request> requests, Instant deadline, BooleanSupplier abandoned, ExtractionLimits limits,
                              ImageLimits imageLimits) {
        try (var budget = PdfDecodeBudget.open(limits.maxDecodedBytes())) {
            Result result;
            try (PDDocument document = BoundedPdfLoader.load(pdf,
                    MemoryUsageSetting.setupMainMemoryOnly(limits.maxUncompressedBytes()).streamCache)) {
                if (document.isEncrypted()) {
                    throw new UnreadableDocumentException("This PDF is encrypted. Upload a copy without a password.");
                }
                PdfStructureExtractor.requireReadablePageTree(document, deadline);
                var renderer = new DeadlinePdfRenderer(document, deadline, abandoned, MAX_OPERATORS, imageLimits, normalizer);
                List<Rendered> rendered = new ArrayList<>(requests.size());
                long held = 0;
                for (Request request : requests) {
                    if (held >= MAX_ENCODED_BYTES_PER_CALL) {
                        rendered.add(Rendered.failed(request, OVER_CALL_BYTES));
                        continue;
                    }
                    Rendered one = renderOne(document, renderer, request, abandoned, imageLimits);
                    if (one.bytes() != null) {
                        held += one.bytes().length;
                    }
                    rendered.add(one);
                }
                BoundedPdfLoader.requireWithinCap(document);
                result = new Result(rendered, renderer.skippedImages());
            } catch (IOException e) {
                throw new UnreadableDocumentException("This file could not be read as a PDF.", e);
            }
            if (budget.exceeded()) {
                throw new UnreadableDocumentException("Rendering this PDF would decode more than one read may.");
            }
            return result;
        } catch (StackOverflowError e) {
            throw new UnreadableDocumentException("This PDF's structure is nested too deeply to be rendered.");
        }
    }

    private Rendered renderOne(PDDocument document, DeadlinePdfRenderer renderer, Request request, BooleanSupplier abandoned,
                               ImageLimits imageLimits) {
        if (request.page() < 1 || request.page() > document.getNumberOfPages()) {
            return Rendered.failed(request, COULD_NOT_RENDER);
        }
        Size size = request.size();
        if ((long) size.width() * size.height() > imageLimits.maxPixels()) {
            return Rendered.failed(request, "it would have more pixels than one image may have");
        }
        BufferedImage image = new BufferedImage(size.width(), size.height(), BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setBackground(Color.WHITE);
            graphics.clearRect(0, 0, size.width(), size.height());
            if (request.region() != null) {
                graphics.translate(-request.region().x() * size.scale(), -request.region().y() * size.scale());
            }
            renderer.forPage(request.page());
            renderer.renderPageToGraphics(request.page() - 1, graphics, size.scale());
        } catch (DeadlinePageDrawer.RenderStopped stopped) {
            if (abandoned.getAsBoolean()) {
                throw stopped; // the whole render is over
            }
            return Rendered.failed(request, "drawing it takes more steps than one image may");
        } catch (IOException | RuntimeException e) {
            PdfDecodeBudget.requireNotExceeded();
            if (abandoned.getAsBoolean()) {
                throw new DeadlinePageDrawer.RenderStopped("render stopped");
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
