/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.media;

import ai.labs.eddi.configs.rag.model.MediaModality;
import ai.labs.eddi.modules.ingestion.extract.ExtractionBudget;
import ai.labs.eddi.modules.ingestion.extract.JpegCoefficients;
import ai.labs.eddi.modules.ingestion.extract.UnreadableDocumentException;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.ImageTypeSpecifier;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.event.IIOReadProgressListener;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.awt.image.SampleModel;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Turns an image file into the one segment it is embedded as.
 *
 * <h2>Bounded before anything is decoded</h2>
 * <ul>
 * <li>{@link #probe} reads the header only — format, dimensions and sample
 * depth — from an in-memory stream ({@link MemoryCacheImageInputStream}), so no
 * image byte is written to a temp file.</li>
 * <li>An image above {@link #MAX_PIXELS} is refused. So is one whose decode
 * would take more than {@link #MAX_DECODED_BYTES}: the cap is on bytes, from
 * the decoder's own sample size, because a 16-bit RGBA PNG takes eight bytes a
 * pixel where an RGB JPEG takes three.</li>
 * <li>What a decoder would allocate by besides the size it reports is checked
 * first, and a TIFF is read by a directory EDDI wrote
 * ({@link ImageHeaderGuard}).</li>
 * <li>A decode past its deadline is stopped, and the image refused.</li>
 * <li>A large image is decoded subsampled
 * ({@link ImageReadParam#setSourceSubsampling}), never at full size and then
 * scaled.</li>
 * <li>At most {@link #MAX_CONCURRENT_DECODES} decodes run at once; a caller
 * that cannot get a slot within {@link #DECODE_WAIT} is refused with
 * {@link DecodeBusyException}, which is not a verdict about the file.</li>
 * <li>The declared format must be the one the decoder recognises: a file named
 * and sniffed as PNG that the JPEG reader would read is refused.</li>
 * </ul>
 *
 * <h2>Always re-encoded</h2> Every image is decoded and written again — PNG
 * stays PNG, JPEG stays JPEG, GIF (first frame), BMP and TIFF become PNG, and
 * an image over {@link #MAX_EDGE} pixels on its long edge is downscaled and
 * sent as JPEG. Re-encoding drops every metadata block (EXIF, GPS, XMP, text
 * chunks) before the image leaves the deployment; the EXIF orientation of a
 * JPEG is applied to the pixels first, so a portrait photo stays upright. WebP
 * has no decoder in the JDK and is refused.
 */
public final class ImageSegmenter {

    /** The largest image accepted, by its header: 100 megapixels. */
    static final long MAX_PIXELS = 100_000_000L;

    /** The most memory one decode, with its re-encode canvas, may take. */
    static final long MAX_DECODED_BYTES = 128L * 1024 * 1024;

    /** The longest edge sent to a provider, in pixels. */
    static final int MAX_EDGE = 3072;

    /** Decodes running at once, across every run and upload of this node. */
    static final int MAX_CONCURRENT_DECODES = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);

    /** How long a decode waits for a slot. */
    static final long DECODE_WAIT_SECONDS = 30;

    private static final Semaphore DECODES = new Semaphore(MAX_CONCURRENT_DECODES, true);

    /** The canvas the re-encode draws on: four bytes a pixel. */
    private static final int CANVAS_BYTES_PER_PIXEL = 4;

    /**
     * Rows a reader holds at full width while it subsamples: PNG's current and
     * previous one, and the same row once more as samples.
     */
    private static final int FULL_WIDTH_ROWS = 4;

    /** Two lists of run ends, four bytes each, for every column of a CCITT row. */
    private static final int FAX_BYTES_PER_COLUMN = 8;

    /** The longest one image may take to decode. */
    static final Duration MAX_DURATION = Duration.ofSeconds(60);

    private static final float JPEG_QUALITY = 0.9f;

    /** Decoder format names each image type may be read by, lower-case. */
    private static final Map<String, Set<String>> FORMAT_NAMES = Map.of(
            "image/png", Set.of("png"),
            "image/jpeg", Set.of("jpeg", "jpg"),
            "image/gif", Set.of("gif"),
            "image/bmp", Set.of("bmp"),
            "image/tiff", Set.of("tif", "tiff"));

    private ImageSegmenter() {
    }

    /** All a header says: enough to refuse a file before decoding it. */
    public record ImageInfo(String mimeType, String formatName, int width, int height, int bitsPerPixel) {

        public long pixels() {
            return (long) width * height;
        }
    }

    /**
     * No decode slot was free in time: try again later; the file is not at fault.
     */
    public static final class DecodeBusyException extends RuntimeException {
        public DecodeBusyException(String message) {
            super(message);
        }
    }

    /**
     * Reads the header only and refuses what will not be decoded: an unknown or
     * mislabelled format, no pixels, more than {@link #MAX_PIXELS}. Cheap enough
     * for a request thread.
     *
     * @throws UnreadableDocumentException
     *             naming why
     */
    public static ImageInfo probe(byte[] content, String mimeType) {
        if (MediaTypes.modalityOf(mimeType) != MediaModality.IMAGE) {
            throw new UnreadableDocumentException("Files of type " + mimeType + " are not images EDDI reads");
        }
        ImageHeaderGuard.Readable readable = ImageHeaderGuard.forReader(content, mimeType);
        try (ImageInputStream input = new MemoryCacheImageInputStream(new ByteArrayInputStream(readable.file()))) {
            ImageReader reader = readerFor(input, mimeType);
            try {
                reader.setInput(input, true, true);
                return info(reader, mimeType, readable);
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException e) {
            throw unreadable(e);
        }
    }

    /**
     * @param content
     *            the file
     * @param mimeType
     *            its type as {@link MediaTypes#detect} read it from the bytes
     * @return the image's single segment
     * @throws UnreadableDocumentException
     *             when the image cannot be read, or is too large to decode
     * @throws DecodeBusyException
     *             when no decode slot came free in time
     */
    public static List<MediaSegment> segment(byte[] content, String mimeType) {
        return segment(content, mimeType, MAX_DURATION);
    }

    /** As above, decoding for at most {@code duration}. */
    static List<MediaSegment> segment(byte[] content, String mimeType, Duration duration) {
        ExtractionBudget deadline = ExtractionBudget.after(duration, "image");
        if (MediaTypes.modalityOf(mimeType) != MediaModality.IMAGE) {
            throw new UnreadableDocumentException("Files of type " + mimeType + " are not images EDDI reads");
        }
        ImageHeaderGuard.Readable readable = ImageHeaderGuard.forReader(content, mimeType);
        try (ImageInputStream input = new MemoryCacheImageInputStream(new ByteArrayInputStream(readable.file()))) {
            ImageReader reader = readerFor(input, mimeType);
            try {
                // Without the metadata, whose compressed text only costs time and memory here.
                reader.setInput(input, true, true);
                ImageInfo info = info(reader, mimeType, readable);
                int longEdge = Math.max(info.width(), info.height());
                // Subsampled by a whole factor that keeps the long edge at or above
                // MAX_EDGE, so the final resize only ever shrinks.
                int subsampling = subsampling(info.width(), info.height());
                int orientation = "image/jpeg".equals(mimeType) ? exifOrientation(content) : 1;
                boolean downscale = longEdge > MAX_EDGE;
                String outMime = downscale || "image/jpeg".equals(mimeType) ? "image/jpeg" : "image/png";
                byte[] encoded;
                // The slot is held until the canvas is built and encoded: the decoded image
                // and the canvas are the live buffers it bounds.
                acquireDecodeSlot();
                try {
                    BufferedImage decoded = decode(reader, subsampling, deadline);
                    BufferedImage canvas = canvas(decoded, orientation, "image/jpeg".equals(outMime));
                    encoded = "image/jpeg".equals(outMime) ? jpeg(canvas) : png(canvas);
                } finally {
                    DECODES.release();
                }
                return List.of(new MediaSegment(MediaModality.IMAGE, outMime, encoded,
                        new MediaSegment.Locator.Whole()));
            } finally {
                reader.dispose();
            }
        } catch (DecodeBusyException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw unreadable(e);
        }
    }

    private static ImageReader readerFor(ImageInputStream input, String mimeType) {
        Iterator<ImageReader> readers = input == null ? null : ImageIO.getImageReaders(input);
        if (readers == null || !readers.hasNext()) {
            throw new UnreadableDocumentException("This " + mimeType + " image cannot be read by EDDI. "
                    + "Convert it to PNG or JPEG.");
        }
        ImageReader reader = readers.next();
        String format;
        try {
            format = reader.getFormatName().toLowerCase(Locale.ROOT);
        } catch (IOException e) {
            reader.dispose();
            throw new UnreadableDocumentException("This image's format could not be read", e);
        }
        if (!FORMAT_NAMES.getOrDefault(mimeType, Set.of()).contains(format)) {
            reader.dispose();
            throw new UnreadableDocumentException("This file says it is " + mimeType + " but decodes as " + format
                    + "; it may be damaged or renamed.");
        }
        return reader;
    }

    private static ImageInfo info(ImageReader reader, String mimeType, ImageHeaderGuard.Readable readable) throws IOException {
        int width = reader.getWidth(0);
        int height = reader.getHeight(0);
        if (width <= 0 || height <= 0) {
            throw new UnreadableDocumentException("This image has no pixels.");
        }
        long pixels = (long) width * height;
        if (pixels > MAX_PIXELS) {
            throw new UnreadableDocumentException("This image is " + width + " × " + height
                    + " pixels, more than the " + (MAX_PIXELS / 1_000_000) + " megapixels EDDI decodes.");
        }
        int bitsPerPixel = bitsPerPixel(reader);
        requireDecodable(reader, mimeType, width, height, bitsPerPixel, readable);
        return new ImageInfo(mimeType, reader.getFormatName().toLowerCase(Locale.ROOT), width, height, bitsPerPixel);
    }

    private static int subsampling(int width, int height) {
        return Math.max(1, Math.max(width, height) / MAX_EDGE);
    }

    /**
     * Refuses an image whose decode would take more than {@link #MAX_DECODED_BYTES}
     * — from the header, so an upload is refused by the same sum a run would refuse
     * it by. Counted: the subsampled raster, the canvas, the rows a reader unpacks
     * at full width — an image one pixel high may be a hundred million wide —, for
     * a TIFF one whole strip or tile, which its reader decodes at full size before
     * subsampling, and for a JPEG what its decoder keeps of the full image
     * ({@link JpegCoefficients}).
     */
    private static void requireDecodable(ImageReader reader, String mimeType, int width, int height,
                                         int bitsPerPixel, ImageHeaderGuard.Readable readable)
            throws IOException {
        int subsampling = subsampling(width, height);
        long decodedPixels = (long) ceilDiv(width, subsampling) * ceilDiv(height, subsampling);
        long decodedBytes = decodedPixels * (bytesPerPixel(bitsPerPixel) + CANVAS_BYTES_PER_PIXEL)
                + (long) width * bytesPerPixel(bitsPerPixel) * FULL_WIDTH_ROWS;
        if ("image/tiff".equals(mimeType)) {
            // A strip may declare more rows than the image has; its reader clips it. A tile
            // is decoded whole.
            int rows = reader.isImageTiled(0) ? reader.getTileHeight(0) : Math.min(reader.getTileHeight(0), height);
            long blockWidth = Math.max(1, reader.getTileWidth(0));
            long block = blockWidth * Math.max(1, rows);
            ImageHeaderGuard.TiffLayout layout = readable.tiff();
            long blockBytesPerPixel = (long) Math.max(bytesPerPixel(bitsPerPixel), layout.bytesPerPixel()) * layout.copies();
            // Divided, not multiplied: a header can declare a tile whose size overflows.
            decodedBytes = block > MAX_DECODED_BYTES / blockBytesPerPixel
                    ? Long.MAX_VALUE
                    : decodedBytes + block * blockBytesPerPixel + (layout.fax() ? blockWidth * FAX_BYTES_PER_COLUMN : 0);
        }
        if ("image/jpeg".equals(mimeType)) {
            // Freed once the raster is read, so it never stands beside the canvas.
            long coefficients = JpegCoefficients.bytes(readable.file(), width, height);
            if (coefficients > 0 && decodedBytes <= MAX_DECODED_BYTES
                    && decodedPixels * bytesPerPixel(bitsPerPixel) + coefficients > MAX_DECODED_BYTES) {
                throw new UnreadableDocumentException("This " + width + " × " + height
                        + " JPEG is stored in several passes (progressive), and decoding it would take more than the "
                        + (MAX_DECODED_BYTES / (1024 * 1024)) + " MB EDDI decodes. Save it as a standard (baseline) JPEG"
                        + " or make it smaller, and upload it again.");
            }
        }
        if (decodedBytes > MAX_DECODED_BYTES) {
            throw new UnreadableDocumentException("Decoding this " + width + " × " + height + " image (" + bitsPerPixel
                    + " bits a pixel) would take more than the " + (MAX_DECODED_BYTES / (1024 * 1024))
                    + " MB EDDI decodes.");
        }
    }

    /** The decoder's own sample depth for this image, from its raw type. */
    private static int bitsPerPixel(ImageReader reader) throws IOException {
        ImageTypeSpecifier type = reader.getRawImageType(0);
        if (type == null) {
            Iterator<ImageTypeSpecifier> types = reader.getImageTypes(0);
            type = types.hasNext() ? types.next() : null;
        }
        if (type == null) {
            // Nothing to go by: assume the deepest common layout, 16-bit RGBA.
            return 64;
        }
        SampleModel model = type.getSampleModel(1, 1);
        int bits = 0;
        for (int size : model.getSampleSize()) {
            bits += size;
        }
        return Math.max(1, bits);
    }

    private static int bytesPerPixel(int bitsPerPixel) {
        return Math.max(1, (bitsPerPixel + 7) / 8);
    }

    private static int ceilDiv(int value, int divisor) {
        return (value + divisor - 1) / divisor;
    }

    private static void acquireDecodeSlot() {
        boolean acquired;
        try {
            acquired = DECODES.tryAcquire(DECODE_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DecodeBusyException("Interrupted while waiting to decode an image");
        }
        if (!acquired) {
            throw new DecodeBusyException("Every image decode slot (" + MAX_CONCURRENT_DECODES
                    + ") stayed busy for " + DECODE_WAIT_SECONDS + " s");
        }
    }

    /** Reads the image; the caller holds a decode slot. */
    private static BufferedImage decode(ImageReader reader, int subsampling, ExtractionBudget deadline) throws IOException {
        reader.addIIOReadProgressListener(new StopAtDeadline(deadline));
        ImageReadParam param = reader.getDefaultReadParam();
        if (subsampling > 1) {
            param.setSourceSubsampling(subsampling, subsampling, 0, 0);
        }
        BufferedImage decoded = reader.read(0, param);
        // An aborted read returns what it had.
        deadline.check();
        return decoded;
    }

    /** Aborts a read past its deadline; the readers report after a row or tile. */
    private record StopAtDeadline(ExtractionBudget deadline) implements IIOReadProgressListener {

        @Override
        public void imageProgress(ImageReader source, float percentageDone) {
            if (deadline.passed()) {
                source.abort();
            }
        }

        @Override
        public void sequenceStarted(ImageReader source, int minIndex) {
            // Only the progress within the image matters.
        }

        @Override
        public void sequenceComplete(ImageReader source) {
            // As above.
        }

        @Override
        public void imageStarted(ImageReader source, int imageIndex) {
            // As above.
        }

        @Override
        public void imageComplete(ImageReader source) {
            // As above.
        }

        @Override
        public void thumbnailStarted(ImageReader source, int imageIndex, int thumbnailIndex) {
            // No thumbnail is read.
        }

        @Override
        public void thumbnailProgress(ImageReader source, float percentageDone) {
            // As above.
        }

        @Override
        public void thumbnailComplete(ImageReader source) {
            // As above.
        }

        @Override
        public void readAborted(ImageReader source) {
            // The caller asks the deadline itself.
        }
    }

    /**
     * The pixels upright and within {@link #MAX_EDGE}, on a canvas of their own —
     * opaque white for JPEG, which has no alpha.
     */
    private static BufferedImage canvas(BufferedImage image, int orientation, boolean opaque) {
        boolean swap = orientation >= 5 && orientation <= 8;
        int width = swap ? image.getHeight() : image.getWidth();
        int height = swap ? image.getWidth() : image.getHeight();
        double factor = Math.min(1.0, (double) MAX_EDGE / Math.max(width, height));
        int targetWidth = Math.max(1, (int) Math.round(width * factor));
        int targetHeight = Math.max(1, (int) Math.round(height * factor));
        BufferedImage target = new BufferedImage(targetWidth, targetHeight,
                opaque ? BufferedImage.TYPE_INT_RGB : BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = target.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            if (opaque) {
                graphics.setColor(Color.WHITE);
                graphics.fillRect(0, 0, targetWidth, targetHeight);
            }
            graphics.scale(factor, factor);
            graphics.transform(orientationTransform(orientation, image.getWidth(), image.getHeight()));
            graphics.drawImage(image, 0, 0, null);
        } finally {
            graphics.dispose();
        }
        return target;
    }

    /** EXIF orientations 1–8 as the transform that makes the image upright. */
    static AffineTransform orientationTransform(int orientation, int width, int height) {
        AffineTransform transform = new AffineTransform();
        switch (orientation) {
            case 2 -> {
                transform.translate(width, 0);
                transform.scale(-1, 1);
            }
            case 3 -> {
                transform.translate(width, height);
                transform.rotate(Math.PI);
            }
            case 4 -> {
                transform.translate(0, height);
                transform.scale(1, -1);
            }
            case 5 -> {
                transform.rotate(Math.PI / 2);
                transform.scale(1, -1);
            }
            case 6 -> {
                transform.translate(height, 0);
                transform.rotate(Math.PI / 2);
            }
            case 7 -> {
                transform.scale(-1, 1);
                transform.translate(-height, 0);
                transform.translate(0, width);
                transform.rotate(3 * Math.PI / 2);
            }
            case 8 -> {
                transform.translate(0, width);
                transform.rotate(3 * Math.PI / 2);
            }
            default -> {
                // 1, or anything unknown: as stored.
            }
        }
        return transform;
    }

    /**
     * A JPEG's EXIF orientation (tag 0x0112), from the first APP1 {@code Exif}
     * segment among the markers before the image data — read from the bytes, as the
     * JDK's metadata parser refuses a camera file whose APP1 precedes a JFIF APP0.
     * 1 when absent or unreadable.
     */
    static int exifOrientation(byte[] jpeg) {
        int at = 2;
        while (at + 4 <= jpeg.length && (jpeg[at] & 0xFF) == 0xFF) {
            int marker = jpeg[at + 1] & 0xFF;
            if (marker == 0xDA || marker == 0xD9) {
                // Start of scan, or end of image: no metadata after this.
                break;
            }
            int length = ((jpeg[at + 2] & 0xFF) << 8) | (jpeg[at + 3] & 0xFF);
            if (length < 2 || at + 2 + length > jpeg.length) {
                break;
            }
            if (marker == 0xE1) {
                int orientation = orientationFromExif(Arrays.copyOfRange(jpeg, at + 4, at + 2 + length));
                if (orientation != 0) {
                    return orientation;
                }
            }
            at += 2 + length;
        }
        return 1;
    }

    /** The orientation in an APP1 payload ({@code Exif\0\0} + TIFF), or 0. */
    static int orientationFromExif(byte[] data) {
        if (data.length < 14 || data[0] != 'E' || data[1] != 'x' || data[2] != 'i' || data[3] != 'f') {
            return 0;
        }
        int tiff = 6;
        boolean little = data[tiff] == 'I' && data[tiff + 1] == 'I';
        if (!little && !(data[tiff] == 'M' && data[tiff + 1] == 'M')) {
            return 0;
        }
        long ifd = tiff + readInt(data, tiff + 4, little);
        if (ifd < 0 || ifd + 2 > data.length) {
            return 0;
        }
        int entries = readShort(data, (int) ifd, little);
        for (int i = 0; i < entries; i++) {
            int entry = (int) ifd + 2 + i * 12;
            if (entry + 12 > data.length) {
                return 0;
            }
            if (readShort(data, entry, little) == 0x0112) {
                int value = readShort(data, entry + 8, little);
                return value >= 1 && value <= 8 ? value : 0;
            }
        }
        return 0;
    }

    private static int readShort(byte[] data, int at, boolean little) {
        int a = data[at] & 0xFF;
        int b = data[at + 1] & 0xFF;
        return little ? (b << 8) | a : (a << 8) | b;
    }

    private static long readInt(byte[] data, int at, boolean little) {
        long value = 0;
        for (int i = 0; i < 4; i++) {
            int b = data[at + (little ? 3 - i : i)] & 0xFF;
            value = (value << 8) | b;
        }
        return value;
    }

    private static byte[] png(BufferedImage image) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        // An explicit in-memory stream: ImageIO.write on a plain OutputStream may open
        // a temporary
        // cache file, and a cache directory that is not writable would fail a valid
        // PNG.
        boolean written;
        try (MemoryCacheImageOutputStream stream = new MemoryCacheImageOutputStream(out)) {
            written = ImageIO.write(image, "png", stream);
        }
        if (!written) {
            throw new UnreadableDocumentException("This image could not be converted to PNG.");
        }
        return out.toByteArray();
    }

    private static byte[] jpeg(BufferedImage image) throws IOException {
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        if (!writers.hasNext()) {
            throw new UnreadableDocumentException("No JPEG encoder is available.");
        }
        ImageWriter writer = writers.next();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (MemoryCacheImageOutputStream stream = new MemoryCacheImageOutputStream(out)) {
            writer.setOutput(stream);
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(JPEG_QUALITY);
            // No metadata: nothing of the original's EXIF, GPS or comments is written.
            writer.write(null, new IIOImage(image, null, null), param);
        } finally {
            writer.dispose();
        }
        return out.toByteArray();
    }

    private static UnreadableDocumentException unreadable(Exception e) {
        if (e instanceof UnreadableDocumentException unreadable) {
            return unreadable;
        }
        return new UnreadableDocumentException("This image is damaged or not an image: " + e.getMessage(), e);
    }
}
