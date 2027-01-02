/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.filter.DecodeOptions;
import org.apache.pdfbox.filter.DecodeResult;
import org.apache.pdfbox.filter.Filter;
import org.apache.pdfbox.filter.FilterFactory;
import org.jboss.logging.Logger;

import java.io.ByteArrayInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.SequenceInputStream;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;

/**
 * A hard cap on what PDFBox may decode while one document is read, whatever the
 * filter, however often a stream is referenced, encrypted or not.
 *
 * <p>
 * PDFBox decodes every stream through the {@link Filter} its
 * {@link FilterFactory} hands out, into an in-memory buffer it sizes itself —
 * {@code Filter.decode} does not consult the document's stream cache, so a
 * {@code MemoryUsageSetting} bounds only the scratch space, not this. Nothing
 * outside the library can reach that buffer. So each filter in the factory is
 * replaced, once, by one that routes its output through a counter; the counter
 * is only armed on a thread that has opened a budget, so every other use of
 * PDFBox in the process is untouched.
 *
 * <p>
 * The count is cumulative for the whole document: a stream decoded twenty times
 * — referenced twenty times from one page's {@code /Contents}, which PDFBox
 * decodes all at once — counts twenty times, and every stage of a filter chain
 * counts. Decryption happens before decoding and does not expand. Once the cap
 * is passed every further write fails, and the document is refused afterwards
 * whether or not PDFBox let the failure through, because
 * {@link Budget#exceeded()} stays true.
 *
 * <p>
 * The image filters build their raster before they write anything, so what a
 * JPEG or JBIG2 stream declares is checked first, whatever kind of stream it
 * is. Image data that is never decoded is never counted.
 */
public final class PdfDecodeBudget {

    private static final Logger LOGGER = Logger.getLogger(PdfDecodeBudget.class);

    private static final ThreadLocal<Budget> CURRENT = new ThreadLocal<>();

    /**
     * Longest predictor row a stream may declare. A real image row is tens or
     * hundreds of kilobytes — 30,000 pixels of 16-bit CMYK is 240 KB — and the row
     * of a cross-reference stream a few bytes.
     */
    static final long MAX_PREDICTOR_ROW_BYTES = 4L * 1024 * 1024;

    /** PDFBox's CCITT filter, which is package-private. */
    private static final String CCITT_FILTER_CLASS = "org.apache.pdfbox.filter.CCITTFaxFilter";

    /** PDFBox's image filters, which are package-private too. */
    private static final String JPEG_FILTER_CLASS = "org.apache.pdfbox.filter.DCTFilter";
    private static final String JBIG2_FILTER_CLASS = "org.apache.pdfbox.filter.JBIG2Filter";

    /** {@code CCITTFaxFilter}'s default {@code /Columns}. */
    private static final int CCITT_DEFAULT_COLUMNS = 1728;

    private static volatile boolean installed;

    private PdfDecodeBudget() {
    }

    /**
     * Arms a budget on this thread until the returned handle is closed.
     *
     * @throws UnreadableDocumentException
     *             when the filters could not be wrapped, in which case no PDF is
     *             read at all rather than read without a bound
     */
    public static Budget open(long maxDecodedBytes) {
        return open(maxDecodedBytes, Instant.MAX);
    }

    /**
     * {@link #open(long)} with the time the read must end by, which is kept to
     * while PDFBox decodes and parses, not only between two operators of a page.
     */
    public static Budget open(long maxDecodedBytes, Instant deadline) {
        install();
        var budget = new Budget(maxDecodedBytes, deadline);
        CURRENT.set(budget);
        PdfLogLimit.begin();
        return budget;
    }

    /**
     * Throws once the time of this thread's budget is up, or its thread was
     * interrupted. Once it has thrown it does so every time, should PDFBox have
     * caught the first.
     *
     * @throws UnreadableDocumentException
     *             when the time is up
     */
    static void requireInTime() {
        Budget budget = CURRENT.get();
        if (budget != null && budget.late()) {
            throw new UnreadableDocumentException(BoundedTextStripper.TOO_LONG);
        }
    }

    /**
     * Charges bytes PDFBox reads without one of the counted filters producing them
     * — unfiltered page content — to this thread's budget, if one is open.
     *
     * @throws BudgetExceeded
     *             once the budget is spent
     */
    static void charge(long bytes) {
        Budget budget = CURRENT.get();
        if (budget != null && bytes > 0) {
            budget.spend(bytes);
        }
    }

    /**
     * What this thread's budget still allows, or {@code -1} when no budget is open.
     * An image decoder asks before it allocates a raster the counter never sees
     * ({@link ImageDecodeGuard}).
     */
    static long remaining() {
        Budget budget = CURRENT.get();
        return budget == null ? -1 : Math.max(0, budget.max - budget.used);
    }

    /**
     * Throws once this thread's budget has been passed, whether or not the code
     * that passed it let the failure through.
     *
     * @throws BudgetExceeded
     *             when the budget open on this thread is spent
     */
    static void requireNotExceeded() {
        Budget budget = CURRENT.get();
        if (budget != null && budget.exceeded) {
            throw new BudgetExceeded();
        }
    }

    private static synchronized void install() {
        if (installed) {
            return;
        }
        try {
            Field field = FilterFactory.class.getDeclaredField("filters");
            field.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<COSName, Filter> filters = (Map<COSName, Filter>) field.get(FilterFactory.INSTANCE);
            // Values replaced in place, never the map's structure: a reader on another
            // thread sees the old filter or the counted one, and both decode.
            filters.replaceAll((name, filter) -> filter instanceof Counted ? filter : new Counted(filter));
            installed = true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOGGER.error("Could not install the PDF decode budget; PDFs are refused rather than read unbounded", e);
            throw new UnreadableDocumentException("PDF files cannot be read on this server right now.", e);
        }
    }

    /** One document's allowance. */
    public static final class Budget implements AutoCloseable {
        private static final long BYTES_PER_CHECK = 1024L * 1024;

        private final long max;
        private final Instant deadline;
        private long used;
        private long checkedAt;
        private boolean exceeded;
        private boolean late;

        private Budget(long max, Instant deadline) {
            this.max = max;
            this.deadline = deadline;
        }

        private boolean late() {
            late |= Thread.currentThread().isInterrupted() || Instant.now().isAfter(deadline);
            return late;
        }

        public boolean exceeded() {
            return exceeded;
        }

        public long max() {
            return max;
        }

        private void spend(long bytes) {
            used += bytes;
            if (used > max) {
                exceeded = true;
            }
            if (exceeded) {
                throw new BudgetExceeded();
            }
            if (used - checkedAt >= BYTES_PER_CHECK) {
                checkedAt = used;
                requireInTime();
            }
        }

        @Override
        public void close() {
            CURRENT.remove();
            PdfLogLimit.end();
        }
    }

    /**
     * Thrown into PDFBox when the cap is passed. Unchecked, so the parser's habit
     * of logging an {@code IOException} and carrying on with the next operator does
     * not swallow it; the flag on {@link Budget} is what decides the outcome even
     * where something does.
     */
    static final class BudgetExceeded extends RuntimeException {
        BudgetExceeded() {
            super("PDF decode budget exceeded", null, false, false);
        }
    }

    /** A filter whose decoded output is counted against the thread's budget. */
    private static final class Counted extends Filter {
        private final Filter delegate;

        Counted(Filter delegate) {
            this.delegate = delegate;
        }

        @Override
        public DecodeResult decode(InputStream encoded, OutputStream decoded, COSDictionary parameters, int index)
                throws IOException {
            requireSensiblePredictor(parameters, index);
            requireCcittBufferWithinBudget(parameters, index);
            return delegate.decode(imageWithinBudget(encoded, parameters, index, 1, 1), counting(decoded), parameters, index);
        }

        @Override
        public DecodeResult decode(InputStream encoded, OutputStream decoded, COSDictionary parameters, int index,
                                   DecodeOptions options)
                throws IOException {
            requireSensiblePredictor(parameters, index);
            requireCcittBufferWithinBudget(parameters, index);
            InputStream image = options == null
                    ? imageWithinBudget(encoded, parameters, index, 1, 1)
                    : imageWithinBudget(encoded, parameters, index, options.getSubsamplingX(), options.getSubsamplingY());
            return delegate.decode(image, counting(decoded), parameters, index, options);
        }

        /**
         * Refuses a JPEG or JBIG2 stage whose raster is more than the budget has left,
         * before its decoder allocates it from the image's own header. Any stream may
         * name these filters, page content too, not only an image that was checked
         * before.
         */
        private InputStream imageWithinBudget(InputStream encoded, COSDictionary parameters, int index, int subsamplingX, int subsamplingY)
                throws IOException {
            boolean jpeg = JPEG_FILTER_CLASS.equals(delegate.getClass().getName());
            long remaining = remaining();
            if (remaining < 0 || !jpeg && !JBIG2_FILTER_CLASS.equals(delegate.getClass().getName())) {
                return encoded;
            }
            byte[] data = encoded.readAllBytes();
            if (jpeg) {
                requireJpegWithin(data, remaining, Math.max(1, subsamplingX), Math.max(1, subsamplingY));
            } else {
                requireJbig2Within(data, parameters, index, remaining);
            }
            return new ByteArrayInputStream(data);
        }

        private static void requireJpegWithin(byte[] jpeg, long remaining, int subsamplingX, int subsamplingY) throws IOException {
            var header = ImageNormalizer.JpegHeader.read(jpeg);
            if (header == null) {
                throw new IOException("A JPEG stream without a readable frame header");
            }
            long columns = Math.ceilDiv(header.width(), subsamplingX);
            long rows = Math.ceilDiv(header.height(), subsamplingY);
            if (columns * rows * header.components() > remaining) {
                charge(remaining + 1);
            }
            if (JpegCoefficients.bytes(jpeg, header.width(), header.height()) > JpegCoefficients.MAX_BYTES) {
                throw new IOException("A JPEG stream needs too much memory to decode");
            }
            if (JpegCoefficients.tooManyScans(jpeg)) {
                throw new IOException("A JPEG stream of too many scans");
            }
        }

        private void requireJbig2Within(byte[] data, COSDictionary parameters, int index, long remaining) throws IOException {
            COSDictionary decodeParams = parameters == null ? null : getDecodeParams(parameters, index);
            COSStream globals = decodeParams == null ? null : decodeParams.getCOSStream(COSName.JBIG2_GLOBALS);
            long width = parameters == null ? -1 : parameters.getInt(COSName.WIDTH, COSName.W, -1);
            long height = parameters == null ? -1 : parameters.getInt(COSName.HEIGHT, COSName.H, -1);
            Optional<ImageNormalizer.Reason> refusal;
            // As the filter feeds its decoder: the globals decoded, then the data
            try (InputStream all = globals == null
                    ? new ByteArrayInputStream(data)
                    : new SequenceInputStream(globals.createInputStream(), new ByteArrayInputStream(data))) {
                refusal = Jbig2Guard.check(all, width, height, Long.MAX_VALUE, remaining);
            }
            if (refusal.isPresent()) {
                if (refusal.get() == ImageNormalizer.Reason.OVER_BUDGET) {
                    charge(remaining + 1);
                }
                throw new IOException("A JBIG2 stream that is not read: " + refusal.get());
            }
        }

        /**
         * Refuses a CCITT stage whose decode buffer is more than the budget has left,
         * before PDFBox allocates it.
         *
         * <p>
         * {@code CCITTFaxFilter} allocates {@code (Columns + 7) / 8 × rows} bytes from
         * the decode parameters before it reads a byte, and writes all of them out, so
         * the counter would see them only after the allocation. Checked here, the bound
         * holds for every CCITT stage of every stream — an image, its masks, a second
         * CCITT filter in a chain — at exactly the index PDFBox passes, and the rows
         * are read as the filter reads them.
         */
        private void requireCcittBufferWithinBudget(COSDictionary parameters, int index) throws IOException {
            if (parameters == null || !CCITT_FILTER_CLASS.equals(delegate.getClass().getName())) {
                return;
            }
            long remaining = remaining();
            if (remaining < 0) {
                return;
            }
            COSDictionary decodeParams = getDecodeParams(parameters, index);
            long columns = decodeParams == null
                    ? CCITT_DEFAULT_COLUMNS
                    : decodeParams.getInt(COSName.COLUMNS, CCITT_DEFAULT_COLUMNS);
            long rows = decodeParams == null ? 0 : decodeParams.getInt(COSName.ROWS, 0);
            long height = parameters.getInt(COSName.HEIGHT, COSName.H, 0);
            rows = rows > 0 && height > 0 ? height : Math.max(rows, height);
            if (columns <= 0 || rows <= 0) {
                return; // the filter refuses these itself, before allocating
            }
            long bytes;
            try {
                bytes = Math.multiplyExact((columns + 7) / 8, rows);
            } catch (ArithmeticException overflow) {
                bytes = Long.MAX_VALUE;
            }
            if (bytes > remaining) {
                // One byte past what is left marks the budget spent and throws, without
                // adding a sum that could wrap the counter
                charge(remaining + 1);
            }
        }

        /**
         * Refuses a predictor whose row would not fit in
         * {@link #MAX_PREDICTOR_ROW_BYTES}.
         *
         * <p>
         * The counter sees only what a filter writes. A PNG or TIFF predictor first
         * allocates two row buffers sized from the stream's own {@code /Columns},
         * {@code /Colors} and {@code /BitsPerComponent} — before a byte is decoded — so
         * a few bytes of {@code DecodeParms} asked for hundreds of megabytes that no
         * budget ever saw. The row length is computed here the way PDFBox computes it,
         * in {@code long} so it cannot wrap.
         */
        private void requireSensiblePredictor(COSDictionary parameters, int index) throws IOException {
            if (parameters == null) {
                return;
            }
            COSDictionary decodeParams = getDecodeParams(parameters, index);
            if (decodeParams == null || decodeParams.getInt(COSName.PREDICTOR) <= 1) {
                return;
            }
            long colors = Math.min(decodeParams.getInt(COSName.COLORS, 1), 32);
            long bitsPerComponent = decodeParams.getInt(COSName.BITS_PER_COMPONENT, 8);
            long columns = decodeParams.getInt(COSName.COLUMNS, 1);
            if (columns <= 0 || colors <= 0 || bitsPerComponent <= 0) {
                throw new IOException("Predictor dimensions must be positive");
            }
            long rowBytes;
            try {
                // Three int-sized factors can wrap a long: a negative product would pass the
                // bound below
                rowBytes = (Math.multiplyExact(Math.multiplyExact(columns, colors), bitsPerComponent) + 7) / 8;
            } catch (ArithmeticException overflow) {
                throw new IOException("Predictor row size overflows", overflow);
            }
            if (rowBytes > MAX_PREDICTOR_ROW_BYTES) {
                throw new IOException("Predictor rows of " + rowBytes + " bytes exceed the limit of "
                        + MAX_PREDICTOR_ROW_BYTES);
            }
        }

        @Override
        protected void encode(InputStream input, OutputStream encoded, COSDictionary parameters) throws IOException {
            delegate.encode(input, encoded, parameters, 0);
        }

        private static OutputStream counting(OutputStream decoded) {
            Budget budget = CURRENT.get();
            return budget == null ? decoded : new CountingOutputStream(decoded, budget);
        }
    }

    private static final class CountingOutputStream extends FilterOutputStream {
        private final Budget budget;

        CountingOutputStream(OutputStream out, Budget budget) {
            super(out);
            this.budget = budget;
        }

        @Override
        public void write(int b) throws IOException {
            budget.spend(1);
            out.write(b);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            budget.spend(length);
            out.write(bytes, offset, length);
        }
    }
}
