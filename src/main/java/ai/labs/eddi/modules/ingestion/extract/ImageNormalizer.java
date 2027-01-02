/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.ImageDecodeGuard.Refusal;
import ai.labs.eddi.modules.ingestion.extract.PdfImageCollector.Placement;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.apache.pdfbox.pdmodel.graphics.image.PDImage;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.pdmodel.graphics.image.PDInlineImage;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * Turns one collected image into bytes a model can take: the embedded JPEG as
 * it is, or a decoded, downscaled and re-encoded PNG or JPEG — <b>within hard
 * bounds</b>, and only while the document is open and its
 * {@link PdfDecodeBudget} armed on this thread.
 *
 * <ol>
 * <li><b>JPEG 2000</b> is refused before PDFBox is asked anything; no codec for
 * it ships. <b>JBIG2</b> is decoded only as an XObject whose only filter it is,
 * when a JBIG2 reader is registered, and when {@link Jbig2Guard} has bounded
 * every bitmap its segment headers ask for; otherwise it is refused as
 * unsupported.</li>
 * <li><b>{@link ImageDecodeGuard}</b> checks the declared size of the image,
 * its masks and its decode buffers, read as PDFBox reads them, against the
 * pixel cap and what the budget has left, before PDFBox builds a raster or
 * buffer.</li>
 * <li><b>A JPEG's frame header</b>, which is what its decoder sizes the raster
 * from, must agree with the dictionary and pass the same checks — at full size
 * for an inline image, which PDFBox decodes without subsampling.</li>
 * <li><b>Everything a JPEG decoder keeps besides the pixels</b>
 * ({@link JpegCoefficients}) is bounded as well, for an image that is
 * decoded.</li>
 * <li><b>Pass-through:</b> a stream whose only filter is {@code DCTDecode}, an
 * 8-bit baseline or progressive JPEG of one or three components in plain gray
 * or RGB, with no masks, {@code /Decode} array, decode parameters or stencil
 * flag, which fits {@link ImageLimits#maxEdgePx()} and
 * {@link ImageLimits#maxEncodedBytes()}, is returned byte for byte from the raw
 * stream: nothing is decoded.</li>
 * <li><b>Everything else</b> is decoded by PDFBox — subsampled when it is
 * larger than {@link ImageLimits#maxEdgePx()}, so the raster is built at
 * roughly the target size — scaled down to fit, and encoded: JPEG for an image
 * that was a JPEG (a CMYK or YCCK one, say), PNG otherwise, JPEG again if the
 * PNG is over {@link ImageLimits#maxEncodedBytes()}, then smaller until it
 * fits.</li>
 * </ol>
 *
 * <p>
 * An image that cannot be decoded or does not fit is a {@link Refused} result,
 * so one bad figure costs that figure, not the document. Two things do refuse
 * the document, because they are the bounds every PDF read shares: the decode
 * budget running out (a Flate bomb inside an image stream, say, which the raw
 * pre-scan does not open) and the deadline.
 *
 * <p>
 * No store, memory or CDI: callers own persistence. Never call it from another
 * thread than the one the budget is armed on.
 */
public final class ImageNormalizer {

    /** Re-encoding quality of a JPEG. */
    private static final float JPEG_QUALITY = 0.85f;

    /** How often an over-large result is halved before it is refused. */
    private static final int MAX_SHRINKS = 3;

    /** How long {@link #shrinkToFit} may take. */
    private static final Duration SHRINK_DEADLINE = Duration.ofSeconds(10);

    /** How far into a JPEG its header is looked for. */
    private static final int MAX_JPEG_HEADER_BYTES = 4 * 1024 * 1024;

    private static final Map<String, String> FILTER_ABBREVIATIONS = Map.of("AHx", "ASCIIHexDecode", "A85",
            "ASCII85Decode", "LZW", "LZWDecode", "Fl", "FlateDecode", "RL", "RunLengthDecode", "CCF",
            "CCITTFaxDecode", "DCT", "DCTDecode");

    /**
     * Builds a PDFBox image for a placement and decodes it — the seam the bounds
     * are tested through: whatever the guard refuses never reaches it.
     */
    @FunctionalInterface
    interface Decoder {
        BufferedImage decode(Placement placement, int subsampling) throws IOException;
    }

    /** Why an image produced no bytes. */
    public enum Reason {
        /**
         * JPEG 2000, for which no codec ships; or JBIG2 that is inline, behind another
         * filter, uses symbol coding, halftones or anything else {@link Jbig2Guard}
         * cannot bound, or has no reader registered.
         */
        UNSUPPORTED_FORMAT,
        /**
         * A dimension missing or not usable, or a JPEG whose frame header disagrees
         * with its dictionary.
         */
        BAD_DIMENSIONS,
        /** A colour space with more than 32 components. */
        TOO_MANY_COMPONENTS,
        /** A colour space name that resolves to nothing, or is chained too deep. */
        BAD_COLOUR_SPACE,
        /** More pixels than {@link ImageLimits#maxPixels()}. */
        TOO_MANY_PIXELS,
        /** More than the decode budget has left. */
        OVER_BUDGET,
        /** An inline image over the inline caps, kept without its bytes. */
        INLINE_TOO_LARGE,
        /** PDFBox could not decode it. */
        UNDECODABLE,
        /** Even shrunk, more than {@link ImageLimits#maxEncodedBytes()}. */
        TOO_LARGE
    }

    /** What normalizing one image gave. */
    public sealed interface Result permits Encoded, Refused {
    }

    /**
     * An image ready to send.
     *
     * @param bytes
     *            the encoded image
     * @param mimeType
     *            {@code image/jpeg} or {@code image/png}
     * @param width
     *            pixels
     * @param height
     *            pixels
     * @param passThrough
     *            whether {@code bytes} are the embedded stream, unchanged
     */
    public record Encoded(byte[] bytes, String mimeType, int width, int height, boolean passThrough) implements Result {
    }

    /** An image that produced no bytes, and why. */
    public record Refused(Reason reason) implements Result {
    }

    private final Decoder decoder;
    private final BooleanSupplier jbig2Available;

    /** Decodes with PDFBox. */
    public ImageNormalizer() {
        this(ImageNormalizer::decodeWithPdfBox);
    }

    ImageNormalizer(Decoder decoder) {
        this(decoder, Jbig2Guard::readerAvailable);
    }

    /**
     * @param jbig2Available
     *            whether a JBIG2 reader is registered; without one a JBIG2 image is
     *            refused as unsupported
     */
    ImageNormalizer(Decoder decoder, BooleanSupplier jbig2Available) {
        this.decoder = Objects.requireNonNull(decoder, "decoder");
        this.jbig2Available = Objects.requireNonNull(jbig2Available, "jbig2Available");
    }

    /**
     * @throws IllegalStateException
     *             when no decode budget is armed on this thread
     * @throws UnreadableDocumentException
     *             when the deadline passes
     */
    public Result normalize(Placement placement, ImageLimits limits, Instant deadline) {
        Objects.requireNonNull(placement, "placement");
        Objects.requireNonNull(deadline, "deadline");
        ImageLimits bounds = limits == null ? ImageLimits.defaults() : limits;
        long remaining = PdfDecodeBudget.remaining();
        if (remaining < 0) {
            throw new IllegalStateException("Images are decoded only under an armed PdfDecodeBudget");
        }
        PdfDecodeBudget.requireNotExceeded();
        requireBefore(deadline);
        try {
            Checked checked = check(placement, bounds, remaining, 0);
            if (checked.refused() != null) {
                return checked.refused();
            }
            List<String> filters = checked.filters();
            JpegHeader header = checked.header();
            int subsampling = checked.subsampling();
            Encoded passed = header == null ? null : passThrough(placement, filters, checked.declared(), header, bounds);
            if (passed != null) {
                return passed;
            }
            if (checked.coefficientBytes() > JpegCoefficients.MAX_BYTES) {
                return new Refused(Reason.OVER_BUDGET);
            }
            BufferedImage decoded = decoder.decode(placement, subsampling);
            PdfDecodeBudget.requireNotExceeded();
            requireBefore(deadline);
            if (decoded == null) {
                return new Refused(Reason.UNDECODABLE);
            }
            return encode(decoded, filters.contains("DCTDecode"), bounds, deadline);
        } catch (PdfDecodeBudget.BudgetExceeded | UnreadableDocumentException e) {
            throw e;
        } catch (IOException | RuntimeException | StackOverflowError e) {
            // A budget passed inside PDFBox may surface as anything; it still refuses the
            // document. A structure PDFBox recurses into without end (a colour space the
            // guard did not see loop, say) costs this figure, not the document
            PdfDecodeBudget.requireNotExceeded();
            return new Refused(Reason.UNDECODABLE);
        }
    }

    /**
     * What {@link #normalize} checks before anything is decoded, and what it learnt
     * doing so: refused, or the image's filters, declared size, JPEG frame header
     * (null when it is no JPEG) and subsampling.
     */
    record Checked(Refused refused, List<String> filters, ImageDecodeGuard.Declared declared, JpegHeader header, int subsampling,
            long coefficientBytes) {
        static Checked refusedFor(Reason reason) {
            return new Checked(new Refused(reason), List.of(), null, null, 1, 0);
        }
    }

    /**
     * Every check an image must pass before PDFBox may decode it: its format, its
     * declared size against the pixel cap and the decode budget, a JBIG2 stream's
     * segment headers, a JPEG's frame header and its masks' frames. Nothing is
     * decoded. Also asked by the page renderer, whose PDFBox decodes the images a
     * page draws at full size ({@code fixedSubsampling} 1).
     *
     * @param remaining
     *            what the thread's decode budget has left
     * @param fixedSubsampling
     *            the subsampling the image will be decoded at, or 0 to choose it
     *            from {@code bounds.maxEdgePx()}
     */
    Checked check(Placement placement, ImageLimits bounds, long remaining, int fixedSubsampling) throws IOException {
        COSDictionary dictionary = placement.dictionary();
        boolean inline = placement.inline();
        List<String> filters = filters(dictionary, inline);
        if (filters.contains("JPXDecode")) {
            return Checked.refusedFor(Reason.UNSUPPORTED_FORMAT);
        }
        boolean jbig2 = filters.contains("JBIG2Decode");
        if (jbig2 && (inline || !filters.equals(List.of("JBIG2Decode")) || !jbig2Available.getAsBoolean())) {
            return Checked.refusedFor(Reason.UNSUPPORTED_FORMAT);
        }
        if (inline && placement.inlineData() == null) {
            return Checked.refusedFor(Reason.INLINE_TOO_LARGE);
        }
        var declared = ImageDecodeGuard.declared(dictionary, inline, placement.resources());
        if (declared.isEmpty()) {
            return Checked.refusedFor(Reason.BAD_DIMENSIONS);
        }
        int subsampling = fixedSubsampling > 0 ? fixedSubsampling : subsampling(declared.get(), bounds.maxEdgePx());
        var refusal = ImageDecodeGuard.check(dictionary, inline, filters, placement.resources(), bounds.maxPixels(),
                remaining, subsampling);
        if (refusal.isPresent()) {
            return Checked.refusedFor(reason(refusal.get()));
        }
        if (jbig2) {
            // The JBIG2 decoder sizes its bitmaps from the stream's own segment headers,
            // not the dictionary: they must agree with it and fit what is left
            var jbig2Refusal = Jbig2Guard.check(placement.stream(), declared.get().width(), declared.get().height(),
                    bounds.maxPixels(), PdfDecodeBudget.remaining());
            if (jbig2Refusal.isPresent()) {
                return Checked.refusedFor(jbig2Refusal.get());
            }
        }
        JpegHeader header = null;
        long coefficientBytes = 0;
        Reason maskRefusal = checkJpegMasks(placement, bounds);
        if (maskRefusal != null) {
            return Checked.refusedFor(maskRefusal);
        }
        if (filters.contains("DCTDecode")) {
            // The JPEG decoder sizes its raster from the frame header, not the
            // dictionary: the two must agree, and the header must pass the guard too —
            // at full size for an inline image, which PDFBox decodes without subsampling
            if (filters.indexOf("DCTDecode") != filters.size() - 1 || (inline && filters.size() > 1)) {
                return Checked.refusedFor(Reason.UNSUPPORTED_FORMAT);
            }
            byte[] head = jpegHead(placement, filters);
            header = JpegHeader.read(head);
            if (header == null || header.components() < 1 || header.components() > 4) {
                return Checked.refusedFor(Reason.UNDECODABLE);
            }
            if (header.width() != declared.get().width() || header.height() != declared.get().height()) {
                return Checked.refusedFor(Reason.BAD_DIMENSIONS);
            }
            var frame = new ImageDecodeGuard.Declared(header.width(), header.height(), header.components(), 8);
            var frameRefusal = ImageDecodeGuard.check(frame, bounds.maxPixels(), PdfDecodeBudget.remaining(),
                    inline ? 1 : subsampling);
            if (frameRefusal.isPresent()) {
                return Checked.refusedFor(reason(frameRefusal.get()));
            }
            coefficientBytes = JpegCoefficients.bytes(head, header.width(), header.height());
        }
        return new Checked(null, filters, declared.get(), header, subsampling, coefficientBytes);
    }

    private static Reason reason(Refusal refusal) {
        return switch (refusal) {
            case BAD_DIMENSIONS -> Reason.BAD_DIMENSIONS;
            case TOO_MANY_COMPONENTS -> Reason.TOO_MANY_COMPONENTS;
            case BAD_COLOUR_SPACE -> Reason.BAD_COLOUR_SPACE;
            case TOO_MANY_PIXELS -> Reason.TOO_MANY_PIXELS;
            case OVER_BUDGET -> Reason.OVER_BUDGET;
        };
    }

    /**
     * The largest whole subsampling that keeps the longer edge at or above the
     * target, so decoding builds a raster near the target size and scaling only
     * ever shrinks.
     */
    static int subsampling(ImageDecodeGuard.Declared declared, int maxEdgePx) {
        long longer = Math.max(declared.width(), declared.height());
        return (int) Math.max(1, Math.min(Integer.MAX_VALUE, longer / Math.max(1, maxEdgePx)));
    }

    /**
     * The filter chain, read as PDFBox reads it ({@code /F} first for an inline
     * image; only {@code /Filter} for an XObject, where {@code /F} is a file
     * specification), abbreviations expanded; empty when there is none.
     */
    static List<String> filters(COSDictionary dictionary, boolean inline) {
        COSBase filter = ImageDecodeGuard.entry(dictionary, inline, COSName.FILTER, COSName.F);
        List<String> names = new ArrayList<>();
        if (filter instanceof COSName name) {
            names.add(name.getName());
        } else if (filter instanceof COSArray array) {
            for (int i = 0; i < array.size(); i++) {
                if (array.getObject(i) instanceof COSName name) {
                    names.add(name.getName());
                }
            }
        }
        names.replaceAll(name -> FILTER_ABBREVIATIONS.getOrDefault(name, name));
        return names;
    }

    /**
     * The embedded JPEG unchanged, when it can be sent as it is and look the same:
     * the stream is nothing but a baseline or progressive 8-bit JPEG of one or
     * three components; its colour space is a plain device gray or RGB (with no
     * default colour space in the resources replacing it); it has no masks, no
     * {@code /Decode} array, no decode parameters and is no stencil; its frame
     * header agrees with the dictionary; and it fits the size limits. Else null,
     * and the image is decoded.
     */
    private static Encoded passThrough(Placement placement, List<String> filters, ImageDecodeGuard.Declared declared,
                                       JpegHeader header, ImageLimits limits)
            throws IOException {
        COSDictionary dictionary = placement.dictionary();
        boolean inline = placement.inline();
        if (!filters.equals(List.of("DCTDecode")) || !plainGrayOrRgb(dictionary, inline, placement.resources())
                || header.components() != declared.components() || !header.baselineOrProgressive8Bit() || header.offset() != 0
                || ImageDecodeGuard.isStencil(dictionary, inline)
                || ImageDecodeGuard.entry(dictionary, inline, COSName.DECODE, COSName.D) != null
                || dictionary.getDictionaryObject(COSName.DP, COSName.DECODE_PARMS) != null
                || (!inline && (dictionary.getDictionaryObject(COSName.SMASK) != null
                        || dictionary.getDictionaryObject(COSName.MASK) != null))
                || declared.width() > limits.maxEdgePx() || declared.height() > limits.maxEdgePx()) {
            return null;
        }
        byte[] raw = rawBytes(placement, limits.maxEncodedBytes());
        if (raw == null || JpegCoefficients.tooManyScans(raw)) {
            return null;
        }
        return new Encoded(raw, "image/jpeg", header.width(), header.height(), true);
    }

    /**
     * Whether the colour space is one whose JPEG samples a viewer shows as they
     * are.
     */
    private static boolean plainGrayOrRgb(COSDictionary dictionary, boolean inline, PDResources resources) {
        COSBase colorSpace = ImageDecodeGuard.eitherSpelling(dictionary, inline, COSName.COLORSPACE, COSName.CS);
        COSDictionary named = resources == null ? null : resources.getCOSObject().getCOSDictionary(COSName.COLORSPACE);
        // Only the device spaces: a calibrated or ICC space changes the colours PDFBox
        // shows, and the profile or calibration lives in the PDF, not in the JPEG
        // that would be passed on, so those images are decoded instead
        if (colorSpace instanceof COSName name) {
            // /G and /RGB are device names only in an inline image; on an XObject PDFBox
            // looks them up in the resources like any other name
            String device = !inline ? name.getName() : switch (name.getName()) {
                case "G" -> "DeviceGray";
                case "RGB" -> "DeviceRGB";
                default -> name.getName();
            };
            return switch (device) {
                case "DeviceGray" -> named == null || named.getDictionaryObject(COSName.DEFAULT_GRAY) == null;
                case "DeviceRGB" -> named == null || named.getDictionaryObject(COSName.DEFAULT_RGB) == null;
                default -> false;
            };
        }
        return false;
    }

    /**
     * A {@code /SMask} or {@code /Mask} stream that is a JPEG is decoded by the
     * same JPEG decoder, which sizes its raster from the frame header, not the
     * mask's dictionary: the header must agree with the dictionary and pass the
     * guard too. A mask in JBIG2 or JPEG 2000 is refused as the image itself would
     * be: PDFBox decodes a stream mask through the same filters. Null when every
     * mask passes (or there is none).
     */
    private static Reason checkJpegMasks(Placement placement, ImageLimits limits) throws IOException {
        if (placement.inline()) {
            return null;
        }
        for (COSName key : new COSName[]{COSName.SMASK, COSName.MASK}) {
            if (!(placement.dictionary().getDictionaryObject(key) instanceof COSStream mask)) {
                continue;
            }
            List<String> maskFilters = filters(mask, false);
            if (maskFilters.contains("JBIG2Decode") || maskFilters.contains("JPXDecode")) {
                return Reason.UNSUPPORTED_FORMAT;
            }
            if (!maskFilters.contains("DCTDecode")) {
                continue;
            }
            if (maskFilters.size() != 1) {
                return Reason.UNSUPPORTED_FORMAT;
            }
            var maskDeclared = ImageDecodeGuard.declared(mask, false, null);
            if (maskDeclared.isEmpty()) {
                return Reason.BAD_DIMENSIONS;
            }
            byte[] head;
            try (InputStream in = mask.createRawInputStream()) {
                head = in.readNBytes(MAX_JPEG_HEADER_BYTES);
            }
            JpegHeader header = JpegHeader.read(head);
            if (header == null || header.components() < 1 || header.components() > 4) {
                return Reason.UNDECODABLE;
            }
            if (header.width() != maskDeclared.get().width() || header.height() != maskDeclared.get().height()) {
                return Reason.BAD_DIMENSIONS;
            }
            var frame = new ImageDecodeGuard.Declared(header.width(), header.height(), header.components(), 8);
            var refusal = ImageDecodeGuard.check(frame, limits.maxPixels(), PdfDecodeBudget.remaining(), 1);
            if (refusal.isPresent()) {
                return reason(refusal.get());
            }
            if (JpegCoefficients.bytes(head, header.width(), header.height()) > JpegCoefficients.MAX_BYTES) {
                return Reason.OVER_BUDGET;
            }
        }
        return null;
    }

    /**
     * The first bytes of the JPEG inside the stream: the raw bytes when DCT is the
     * only filter, else what the filters before it decode to (counted by the
     * budget).
     */
    private static byte[] jpegHead(Placement placement, List<String> filters) throws IOException {
        if (placement.inline()) {
            byte[] data = placement.inlineData();
            return data.length <= MAX_JPEG_HEADER_BYTES ? data : Arrays.copyOf(data, MAX_JPEG_HEADER_BYTES);
        }
        try (InputStream in = filters.size() == 1
                ? placement.stream().createRawInputStream()
                : new PDStream(placement.stream()).createInputStream(List.of("DCTDecode", "DCT"))) {
            return in.readNBytes(MAX_JPEG_HEADER_BYTES);
        }
    }

    /**
     * The stream's stored bytes, or null when there are more than {@code max}. An
     * inline image's bytes lose the whitespace PDFBox keeps before {@code EI}.
     */
    private static byte[] rawBytes(Placement placement, long max) throws IOException {
        if (placement.inline()) {
            byte[] data = placement.inlineData();
            int end = data.length;
            while (end > 0 && isWhitespace(data[end - 1])) {
                end--;
            }
            return end <= max ? Arrays.copyOf(data, end) : null;
        }
        int cap = (int) Math.min(Integer.MAX_VALUE - 8, max + 1);
        try (InputStream raw = placement.stream().createRawInputStream()) {
            byte[] bytes = raw.readNBytes(cap);
            return bytes.length > max ? null : bytes;
        }
    }

    private static BufferedImage decodeWithPdfBox(Placement placement, int subsampling) throws IOException {
        PDImage image = placement.inline()
                ? new PDInlineImage(placement.dictionary(), placement.inlineData(), placement.resources())
                : new PDImageXObject(new PDStream(placement.stream()), placement.resources());
        return image.getImage(null, subsampling);
    }

    private static Result encode(BufferedImage decoded, boolean wasJpeg, ImageLimits limits, Instant deadline)
            throws IOException {
        BufferedImage image = fit(decoded, limits.maxEdgePx());
        boolean alpha = image.getColorModel().hasAlpha();
        for (int shrink = 0; shrink <= MAX_SHRINKS; shrink++) {
            requireBefore(deadline);
            if (!wasJpeg || alpha) {
                byte[] png = png(image);
                if (png.length <= limits.maxEncodedBytes()) {
                    return new Encoded(png, "image/png", image.getWidth(), image.getHeight(), false);
                }
            }
            byte[] jpeg = jpeg(image);
            if (jpeg.length <= limits.maxEncodedBytes()) {
                return new Encoded(jpeg, "image/jpeg", image.getWidth(), image.getHeight(), false);
            }
            if (image.getWidth() < 2 || image.getHeight() < 2) {
                break;
            }
            image = scale(image, image.getWidth() / 2, image.getHeight() / 2);
        }
        return new Refused(Reason.TOO_LARGE);
    }

    /**
     * A stored image made to fit {@code maxBytes}: decoded, then halved and
     * re-encoded (PNG, else JPEG) up to {@value #MAX_SHRINKS} times, as an image
     * too large for its stored size is. For images this normalizer already wrote —
     * a stored PNG or JPEG — whose dimensions are read from the header and refused
     * past {@code maxPixels} before any pixel is decoded.
     *
     * @return the smaller image, or empty when it is no PNG or JPEG, declares too
     *         many pixels, cannot be decoded, or does not fit even after halving
     */
    public static Optional<Encoded> shrinkToFit(byte[] image, long maxBytes, long maxPixels) {
        if (image == null || image.length == 0 || maxBytes <= 0) {
            return Optional.empty();
        }
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(image))) {
            Iterator<ImageReader> readers = input == null ? null : ImageIO.getImageReaders(input);
            if (readers == null || !readers.hasNext()) {
                return Optional.empty();
            }
            ImageReader reader = readers.next();
            try {
                String format = reader.getFormatName().toLowerCase(Locale.ROOT);
                if (!format.equals("png") && !format.equals("jpeg")) {
                    return Optional.empty();
                }
                reader.setInput(input, true, true);
                long pixels = (long) reader.getWidth(0) * reader.getHeight(0);
                if (pixels <= 0 || pixels > maxPixels) {
                    return Optional.empty();
                }
                if (format.equals("jpeg") && JpegCoefficients.tooManyScans(image)) {
                    return Optional.empty();
                }
                if (format.equals("jpeg")
                        && JpegCoefficients.bytes(image, reader.getWidth(0), reader.getHeight(0)) > JpegCoefficients.MAX_BYTES) {
                    return Optional.empty();
                }
                BufferedImage decoded = reader.read(0);
                ImageLimits limits = new ImageLimits(maxPixels, Math.max(decoded.getWidth(), decoded.getHeight()), maxBytes, 0, 0);
                Result result = encode(decoded, format.equals("jpeg"), limits, Instant.now().plus(SHRINK_DEADLINE));
                return result instanceof Encoded encoded && encoded.bytes().length <= maxBytes ? Optional.of(encoded) : Optional.empty();
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /** Scaled down so the longer edge is at most {@code maxEdge}; never up. */
    static BufferedImage fit(BufferedImage image, int maxEdge) {
        int longer = Math.max(image.getWidth(), image.getHeight());
        if (longer <= maxEdge) {
            return image;
        }
        double factor = (double) maxEdge / longer;
        return scale(image, Math.max(1, (int) Math.round(image.getWidth() * factor)),
                Math.max(1, (int) Math.round(image.getHeight() * factor)));
    }

    private static BufferedImage scale(BufferedImage image, int width, int height) {
        boolean alpha = image.getColorModel().hasAlpha();
        var scaled = new BufferedImage(width, height, alpha ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = scaled.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            graphics.drawImage(image, 0, 0, width, height, null);
        } finally {
            graphics.dispose();
        }
        return scaled;
    }

    static byte[] png(BufferedImage image) throws IOException {
        var out = new ByteArrayOutputStream();
        try (var stream = new MemoryCacheImageOutputStream(out)) {
            if (!ImageIO.write(image, "png", stream)) {
                throw new IOException("No PNG writer");
            }
        }
        return out.toByteArray();
    }

    static byte[] jpeg(BufferedImage image) throws IOException {
        BufferedImage opaque = image;
        if (image.getType() != BufferedImage.TYPE_INT_RGB && image.getType() != BufferedImage.TYPE_BYTE_GRAY) {
            opaque = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
            Graphics2D graphics = opaque.createGraphics();
            try {
                graphics.setColor(Color.WHITE);
                graphics.fillRect(0, 0, image.getWidth(), image.getHeight());
                graphics.drawImage(image, 0, 0, null);
            } finally {
                graphics.dispose();
            }
        }
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        var out = new ByteArrayOutputStream();
        try (var stream = new MemoryCacheImageOutputStream(out)) {
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(JPEG_QUALITY);
            writer.setOutput(stream);
            writer.write(null, new IIOImage(opaque, null, null), param);
        } finally {
            writer.dispose();
        }
        return out.toByteArray();
    }

    private static boolean isWhitespace(byte b) {
        return b == 0x20 || b == 0x0A || b == 0x0D || b == 0x09 || b == 0x0C || b == 0x00;
    }

    private static void requireBefore(Instant deadline) {
        if (Instant.now().isAfter(deadline) || Thread.currentThread().isInterrupted()) {
            throw new UnreadableDocumentException(BoundedTextStripper.TOO_LONG);
        }
    }

    /**
     * What a JPEG's frame header says: the size and the component count, read from
     * the first start-of-frame marker within {@value #MAX_JPEG_HEADER_BYTES} bytes,
     * segments skipped by their declared lengths. One line feed before the
     * start-of-image marker is tolerated, as PDFBox's DCT filter tolerates it;
     * {@code offset} is then 1.
     */
    record JpegHeader(int width, int height, int components, int frameMarker, int precision, int offset) {

        /**
         * A frame of the kinds every JPEG reader takes: baseline, extended or
         * progressive, 8 bits.
         */
        boolean baselineOrProgressive8Bit() {
            return frameMarker >= 0xC0 && frameMarker <= 0xC2 && precision == 8;
        }

        /** The header, or null when the bytes are not a JPEG with a readable frame. */
        static JpegHeader read(byte[] jpeg) {
            int offset = jpeg.length > 0 && jpeg[0] == 0x0A ? 1 : 0;
            if (jpeg.length < offset + 4 || (jpeg[offset] & 0xFF) != 0xFF || (jpeg[offset + 1] & 0xFF) != 0xD8) {
                return null;
            }
            int limit = Math.min(jpeg.length, MAX_JPEG_HEADER_BYTES);
            int at = offset + 2;
            while (at + 4 <= limit) {
                if ((jpeg[at] & 0xFF) != 0xFF) {
                    return null;
                }
                int marker = jpeg[at + 1] & 0xFF;
                if (marker == 0xFF) {
                    at++; // fill byte
                    continue;
                }
                if (marker == 0xD8 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                    at += 2; // no length
                    continue;
                }
                if (marker == 0xD9 || marker == 0xDA) {
                    return null; // end of image or start of scan before any frame
                }
                if (!lengthBearing(marker)) {
                    // FF 00 is a stuffed zero, not a segment, and a decoder rescans past it and
                    // past any unknown marker for the next one: skipping either by a "length"
                    // could read a decoy frame while the decoder sizes its raster from another
                    return null;
                }
                int length = ((jpeg[at + 2] & 0xFF) << 8) | (jpeg[at + 3] & 0xFF);
                if (length < 2) {
                    return null;
                }
                boolean frame = marker >= 0xC0 && marker <= 0xCF && marker != 0xC4 && marker != 0xC8
                        && marker != 0xCC;
                if (frame) {
                    if (at + 10 > limit || length < 8) {
                        return null;
                    }
                    int height = ((jpeg[at + 5] & 0xFF) << 8) | (jpeg[at + 6] & 0xFF);
                    int width = ((jpeg[at + 7] & 0xFF) << 8) | (jpeg[at + 8] & 0xFF);
                    int components = jpeg[at + 9] & 0xFF;
                    return width > 0 && height > 0
                            ? new JpegHeader(width, height, components, marker, jpeg[at + 4] & 0xFF, offset)
                            : null;
                }
                at += 2 + length;
            }
            return null;
        }

        /**
         * The segments a JPEG may hold before its frame, each with a two-byte length:
         * SOFn (C0–CF, DHT C4 and DAC CC among them), DQT, DNL, DRI, APPn and COM.
         */
        private static boolean lengthBearing(int marker) {
            return (marker >= 0xC0 && marker <= 0xCF) || marker == 0xDB || marker == 0xDC || marker == 0xDD
                    || (marker >= 0xE0 && marker <= 0xEF) || marker == 0xFE;
        }
    }
}
