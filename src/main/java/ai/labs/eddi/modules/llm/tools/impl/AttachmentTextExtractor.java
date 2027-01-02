/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.modules.ingestion.extract.BoundedPdfLoader;
import ai.labs.eddi.modules.ingestion.extract.BoundedTextStripper;
import ai.labs.eddi.modules.ingestion.extract.ExtractionBusyException;
import ai.labs.eddi.modules.ingestion.extract.ExtractionPool;
import ai.labs.eddi.modules.ingestion.extract.PdfDecodeBudget;
import ai.labs.eddi.modules.ingestion.extract.PdfStreamBudget;
import ai.labs.eddi.modules.ingestion.extract.PdfStrings;
import ai.labs.eddi.modules.ingestion.extract.UnreadableDocumentException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.io.RandomAccessStreamCache.StreamCacheCreateFunction;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Calendar;
import java.util.Locale;

/**
 * Shared text-extraction service for binary attachments. Owns the PDFBox
 * machinery (previously embedded in {@link PdfReaderTool}) and the plain-text
 * decode path, so the {@code PdfReaderTool}, the multimodal attachment
 * forwarder, and the {@code readAttachment} recall tool all extract text
 * through a single, uniformly-capped implementation.
 * <p>
 * All operations work on {@code byte[]} so the caller controls sourcing (URL
 * download, blob-store load, inline base64) and SSRF validation.
 *
 * @since 6.1.0
 */
@ApplicationScoped
public class AttachmentTextExtractor {

    private static final Logger LOGGER = Logger.getLogger(AttachmentTextExtractor.class);

    /**
     * Fallback cap when configuration yields a non-positive value (~12k tokens).
     * <p>
     * Kept in step with {@code LlmConfiguration.ToolResponseLimits#defaultMaxChars}
     * and {@code eddi.attachments.extraction.max-chars}: an extracted document goes
     * straight into a tool response, so a stricter cap here just clamps the file
     * before the layer that actually guards the context window gets a say.
     */
    public static final int DEFAULT_MAX_CHARS = 50_000;

    /**
     * Put before the text of a PDF that opens without a password but is encrypted
     * by an owner password: the paths that read tables, figures and audio refuse
     * such a file, and text alone would look like all there is.
     */
    static final String PROTECTED_NOTE = "[This PDF is protected by an owner password: only its text is shown here. Its tables, figures "
            + "and embedded audio cannot be read; a copy without the protection is needed for them.]\n\n";

    private static final String TRUNCATION_MARK = "\n\n[Content truncated - showing first ";
    private static final String TRUNCATION_SUFFIX_FMT = TRUNCATION_MARK + "%d characters]";

    /** Fallback page cap when configuration yields a non-positive value. */
    public static final int DEFAULT_MAX_PAGES = 500;

    /**
     * Fallback per-stream decode cap — the ingestion path's default
     * ({@code ExtractionLimits}). The whole document may decode twice this.
     */
    public static final long DEFAULT_MAX_STREAM_BYTES = 64L * 1024 * 1024;

    /** Wall-clock bound for the raw-byte pre-scan of one PDF. */
    private static final Duration PRE_SCAN_DURATION = Duration.ofSeconds(30);

    /**
     * Most content-stream operators one text extraction may interpret. The decode
     * budget counts filtered bytes only: a page that references the same unfiltered
     * stream or form XObject over and over multiplied parser work without spending
     * it, and the page and character caps apply only after the whole extraction
     * finished.
     */
    static final long MAX_CONTENT_OPERATORS = 10_000_000L;

    /** Wall-clock ceiling on one text extraction, checked between operators. */
    static final Duration EXTRACTION_DEADLINE = Duration.ofSeconds(60);

    /**
     * How long a PDF waits for a thread to read it, unless the turn ends before.
     */
    static final Duration MAX_WAIT = Duration.ofSeconds(30);

    /**
     * Glyphs one extraction may lay out beyond its character cap — the ingestion
     * extractor's slack: spacing makes the text a little longer than the glyphs, so
     * the cap is still reached; what it bounds is a page claiming millions.
     */
    static final int GLYPH_SLACK = 20_000;

    private final int defaultMaxChars;
    private final int maxPages;
    private final long maxStreamBytes;

    @Inject
    public AttachmentTextExtractor(
            @ConfigProperty(name = "eddi.attachments.extraction.max-chars",
                            defaultValue = "50000") int defaultMaxChars,
            @ConfigProperty(name = "eddi.attachments.extraction.max-pages",
                            defaultValue = "500") int maxPages) {
        this(defaultMaxChars, maxPages, DEFAULT_MAX_STREAM_BYTES);
    }

    /**
     * @param maxStreamBytes
     *            what one compressed stream may expand to; the whole document may
     *            decode twice this. Non-positive falls back to the default
     */
    public AttachmentTextExtractor(int defaultMaxChars, int maxPages, long maxStreamBytes) {
        this.defaultMaxChars = defaultMaxChars > 0 ? defaultMaxChars : DEFAULT_MAX_CHARS;
        this.maxPages = maxPages > 0 ? maxPages : DEFAULT_MAX_PAGES;
        this.maxStreamBytes = maxStreamBytes > 0 ? maxStreamBytes : DEFAULT_MAX_STREAM_BYTES;
    }

    /**
     * Convenience constructor for tests and callers with no configured page cap.
     */
    public AttachmentTextExtractor(int defaultMaxChars) {
        this(defaultMaxChars, DEFAULT_MAX_PAGES);
    }

    /**
     * Loads a PDF from bytes with a temp-file scratch cache rather than PDFBox's
     * default unlimited in-memory buffering. The scratch cache alone does not bound
     * a "PDF bomb": PDFBox decodes every stream into a buffer it sizes itself, so
     * {@link #withDecodeBudget} wraps every use of a loaded document. And
     * {@link BoundedPdfLoader} caps the cross-reference entries PDFBox stores,
     * which a 150-byte file could otherwise push into the billions. Every reader
     * calls {@link BoundedPdfLoader#requireWithinCap} once it is done, because
     * PDFBox can swallow that refusal.
     */
    private static PDDocument loadPdf(byte[] pdfBytes) throws IOException {
        StreamCacheCreateFunction tempFileCache = IOUtils.createTempFileOnlyStreamCache();
        return BoundedPdfLoader.load(pdfBytes, tempFileCache);
    }

    /** One PDF operation, run inside the decode budget. */
    @FunctionalInterface
    private interface PdfOperation<T> {
        T run() throws Exception;
    }

    /**
     * Runs {@code operation} under the ingestion path's PDF bounds (security review
     * 2026-10-17, M11): {@link PdfStreamBudget} refuses a stream that expands past
     * the per-stream cap before PDFBox sees the file, and {@link PdfDecodeBudget}
     * counts everything PDFBox decodes while the operation runs and refuses the
     * document once the total passes twice that. A FlateDecode bomb in an upload, a
     * {@code PdfReaderTool} URL or a {@code readAttachment} call used to inflate to
     * gigabytes of temp file and heap.
     */
    private <T> T withDecodeBudget(byte[] pdfBytes, String failure, PdfOperation<T> operation) throws AttachmentExtractionException {
        return withDecodeBudget(pdfBytes, failure, null, operation);
    }

    private <T> T withDecodeBudget(byte[] pdfBytes, String failure, Instant until, PdfOperation<T> operation)
            throws AttachmentExtractionException {
        return withDecodeBudget(pdfBytes, failure, until, ExtractionPool.currentUser(), operation);
    }

    /**
     * On a thread of {@link ExtractionPool#interactive()}, whoever calls: chat
     * turns and uploads run on virtual threads, which share their carriers with
     * everything else, and there is no other limit to how many PDFs they would open
     * at once.
     */
    private <T> T withDecodeBudget(byte[] pdfBytes, String failure, Instant until, String user, PdfOperation<T> operation)
            throws AttachmentExtractionException {
        record Outcome<R>(R result, AttachmentExtractionException failed) {
        }
        Outcome<T> outcome;
        try {
            outcome = ExtractionPool.interactive().runFor(user, () -> {
                try {
                    return new Outcome<>(read(pdfBytes, failure, until, operation), null);
                } catch (AttachmentExtractionException e) {
                    return new Outcome<>(null, e);
                }
            }, PRE_SCAN_DURATION.plus(EXTRACTION_DEADLINE), atMost(MAX_WAIT, until));
        } catch (ExtractionBusyException e) {
            throw new AttachmentExtractionException(failure + ": too many files are being read right now; try again in a moment", e);
        } catch (UnreadableDocumentException e) {
            throw new AttachmentExtractionException(failure + ": " + e.getMessage(), e);
        }
        if (outcome.failed() != null) {
            throw outcome.failed();
        }
        return outcome.result();
    }

    private <T> T read(byte[] pdfBytes, String failure, Instant until, PdfOperation<T> operation) throws AttachmentExtractionException {
        // The limits below are looked at as the read goes, which a small file can
        // finish between two looks: one whose time is up does not start.
        if (until != null && !Instant.now().isBefore(until)) {
            throw new AttachmentExtractionException(failure + ": there is no time left to read it");
        }
        try {
            PdfStreamBudget.requireWithin(pdfBytes, maxStreamBytes, Instant.now().plus(atMost(PRE_SCAN_DURATION, until)));
        } catch (UnreadableDocumentException e) {
            throw new AttachmentExtractionException(failure + ": " + e.getMessage(), e);
        }
        try (var budget = PdfDecodeBudget.open(2 * maxStreamBytes, Instant.now().plus(atMost(EXTRACTION_DEADLINE, until)))) {
            T result;
            try {
                result = operation.run();
            } catch (AttachmentExtractionException e) {
                throw budget.exceeded() ? tooMuchToDecode(failure, budget, e) : e;
            } catch (Exception e) {
                throw budget.exceeded()
                        ? tooMuchToDecode(failure, budget, e)
                        : new AttachmentExtractionException(failure + ": " + e.getMessage(), e);
            }
            // Checked on success too: PDFBox logs and swallows some failures, and a
            // document that passed its budget is refused however it ended.
            if (budget.exceeded()) {
                throw tooMuchToDecode(failure, budget, null);
            }
            return result;
        } catch (UnreadableDocumentException e) {
            throw new AttachmentExtractionException(failure + ": " + e.getMessage(), e);
        }
    }

    /** {@code limit}, cut to what is left until {@code until} when there is one. */
    private static Duration atMost(Duration limit, Instant until) {
        if (until == null) {
            return limit;
        }
        Duration left = Duration.between(Instant.now(), until);
        if (left.compareTo(limit) >= 0) {
            return limit;
        }
        return left.isNegative() ? Duration.ZERO : left;
    }

    private static AttachmentExtractionException tooMuchToDecode(String failure, PdfDecodeBudget.Budget budget, Throwable cause) {
        return new AttachmentExtractionException(failure + ": the PDF expands to more than " + budget.max() / (1024 * 1024)
                + " MB while it is read, which is more than one document may take", cause);
    }

    /**
     * @return the most pages one extraction reads from its start page
     */
    /**
     * Whether {@code text}, as an extraction of this class returned it, was cut at
     * the character cap. The pages it was read from are then not all in it: the cut
     * can fall anywhere in the range, on its first page included.
     */
    public static boolean wasCut(String text) {
        return text != null && text.contains(TRUNCATION_MARK);
    }

    public int getMaxPages() {
        return maxPages;
    }

    /**
     * @return the configured default character cap for extraction
     */
    public int getDefaultMaxChars() {
        return defaultMaxChars;
    }

    /**
     * Whether this service can extract inline text for the given MIME type (PDF or
     * any text-like type — {@code text/*}, JSON, XML, CSV, YAML).
     */
    public boolean canExtractText(String mimeType) {
        return isPdf(mimeType) || isTextLike(mimeType);
    }

    /**
     * Extract text from an attachment using the configured default cap.
     *
     * @see #extractText(byte[], String, int)
     */
    public String extractText(byte[] bytes, String mimeType) throws AttachmentExtractionException {
        return extractText(bytes, mimeType, defaultMaxChars);
    }

    /**
     * Extract text from an attachment, dispatching on MIME type.
     * <ul>
     * <li>{@code application/pdf} → PDFBox full-text extraction</li>
     * <li>text-like ({@code text/*}, JSON, XML, CSV, YAML) → UTF-8 decode</li>
     * </ul>
     * The result is capped to {@code maxChars} characters with a truncation note.
     *
     * @param bytes
     *            the raw attachment bytes
     * @param mimeType
     *            the attachment MIME type
     * @param maxChars
     *            the character cap (non-positive falls back to the default)
     * @return extracted text, capped (never null)
     * @throws AttachmentExtractionException
     *             if the type is unsupported or extraction fails
     */
    public String extractText(byte[] bytes, String mimeType, int maxChars) throws AttachmentExtractionException {
        if (bytes == null || bytes.length == 0) {
            return "";
        }
        int cap = maxChars > 0 ? maxChars : defaultMaxChars;
        if (isPdf(mimeType)) {
            return extractPdfText(bytes, cap);
        }
        if (isTextLike(mimeType)) {
            return cap(new String(bytes, StandardCharsets.UTF_8), cap);
        }
        throw new AttachmentExtractionException(
                "Unsupported MIME type for text extraction: " + mimeType);
    }

    /**
     * Extract all text from a PDF, capped to the configured default.
     */
    public String extractPdfText(byte[] pdfBytes) throws AttachmentExtractionException {
        return extractPdfText(pdfBytes, defaultMaxChars);
    }

    /**
     * Extract all text from a PDF, capped to {@code maxChars}.
     */
    public String extractPdfText(byte[] pdfBytes, int maxChars) throws AttachmentExtractionException {
        return extractPdfText(pdfBytes, maxChars, null);
    }

    /**
     * {@link #extractPdfText(byte[], int)} for a read that must end by
     * {@code until}.
     */
    public String extractPdfText(byte[] pdfBytes, int maxChars, Instant until) throws AttachmentExtractionException {
        int cap = maxChars > 0 ? maxChars : defaultMaxChars;
        return withDecodeBudget(pdfBytes, "Failed to extract text from PDF", until,
                () -> extractAllPages(pdfBytes, cap, atMost(EXTRACTION_DEADLINE, until)));
    }

    private String extractAllPages(byte[] pdfBytes, int cap, Duration deadline) throws IOException {
        try (PDDocument document = loadPdf(pdfBytes)) {
            PDFTextStripper stripper = new BoundedTextStripper(MAX_CONTENT_OPERATORS, deadline, (long) cap + GLYPH_SLACK);
            BoundedPdfLoader.requireReadablePageTree(document, Instant.now().plus(deadline));
            // Stop at the page cap: a document with tens of thousands of pages would
            // otherwise have every page extracted into memory before the character
            // cap trims the result. Extracting only up to the cap bounds both.
            int totalPages = document.getNumberOfPages();
            int lastPage = Math.min(totalPages, maxPages);
            stripper.setStartPage(1);
            stripper.setEndPage(lastPage);
            String text = stripper.getText(document);
            BoundedPdfLoader.requireWithinCap(document);
            LOGGER.debugf("Extracted %d characters from PDF (%d of %d pages)",
                    text.length(), lastPage, totalPages);
            return noted(document, cap(text, cap));
        }
    }

    /**
     * Extract text from a page range of a PDF, capped to {@code maxChars}.
     * {@code endPage} beyond the last page is clamped; {@code startPage} out of
     * range throws. At most {@code eddi.attachments.extraction.max-pages} pages are
     * read from {@code startPage} on, as for the whole-document variant.
     */
    public String extractPdfText(byte[] pdfBytes, int startPage, int endPage, int maxChars)
            throws AttachmentExtractionException {
        return extractPdfText(pdfBytes, startPage, endPage, maxChars, null);
    }

    /**
     * {@link #extractPdfText(byte[], int, int, int)} for a read that must end by
     * {@code until}: its own time limits, cut to what is left until then.
     */
    public String extractPdfText(byte[] pdfBytes, int startPage, int endPage, int maxChars, Instant until)
            throws AttachmentExtractionException {
        int cap = maxChars > 0 ? maxChars : defaultMaxChars;
        return withDecodeBudget(pdfBytes, "Failed to extract PDF pages", until,
                () -> extractPageRange(pdfBytes, startPage, endPage, cap, false, atMost(EXTRACTION_DEADLINE, until)));
    }

    /**
     * {@link #extractPdfText(byte[], int, int, int)} with each page's lines in
     * reading order (top to bottom, left to right within a row) — the order the
     * blocks of a document's parts use — instead of the order the content stream
     * draws them. The same caps and refusals apply. {@code readDocumentUnit} reads
     * with it, so a page reaches the model in one order whichever path it takes.
     *
     * @param until
     *            when the read must end; null for its own limits only
     */
    public String extractPdfTextInReadingOrder(byte[] pdfBytes, int startPage, int endPage, int maxChars, Instant until)
            throws AttachmentExtractionException {
        int cap = maxChars > 0 ? maxChars : defaultMaxChars;
        return withDecodeBudget(pdfBytes, "Failed to extract PDF pages", until,
                () -> extractPageRange(pdfBytes, startPage, endPage, cap, true, atMost(EXTRACTION_DEADLINE, until)));
    }

    private String extractPageRange(byte[] pdfBytes, int startPage, int endPage, int cap, boolean readingOrder, Duration deadline)
            throws IOException, AttachmentExtractionException {
        try (PDDocument document = loadPdf(pdfBytes)) {
            BoundedPdfLoader.requireReadablePageTree(document, Instant.now().plus(deadline));
            int totalPages = document.getNumberOfPages();
            if (startPage < 1 || startPage > totalPages) {
                throw new AttachmentExtractionException(
                        "Start page " + startPage + " is out of range (1-" + totalPages + ")");
            }
            int effectiveEnd = (endPage < startPage || endPage > totalPages) ? totalPages : endPage;
            // The page cap applies here too: this variant used to read to the last
            // page of a document with any number of them.
            effectiveEnd = (int) Math.min(effectiveEnd, (long) startPage + maxPages - 1);

            BoundedTextStripper stripper = new BoundedTextStripper(MAX_CONTENT_OPERATORS, deadline, (long) cap + GLYPH_SLACK);
            stripper.setStartPage(startPage);
            stripper.setEndPage(effectiveEnd);
            String text = readingOrder ? stripper.getTextInReadingOrder(document) : stripper.getText(document);
            BoundedPdfLoader.requireWithinCap(document);
            LOGGER.debugf("Extracted text from PDF pages %d-%d (%d characters)",
                    startPage, effectiveEnd, text.length());
            return noted(document, cap(text, cap));
        }
    }

    /**
     * Extract structural metadata from a PDF (page count + document information).
     */
    public PdfInfo extractPdfInfo(byte[] pdfBytes) throws AttachmentExtractionException {
        return extractPdfInfo(pdfBytes, null);
    }

    /**
     * {@link #extractPdfInfo(byte[])} for a read that must end by {@code until}.
     */
    public PdfInfo extractPdfInfo(byte[] pdfBytes, Instant until) throws AttachmentExtractionException {
        return withDecodeBudget(pdfBytes, "Failed to read PDF information", until,
                () -> readPdfInfo(pdfBytes, atMost(EXTRACTION_DEADLINE, until)));
    }

    /**
     * The pages of a PDF by its page list, and nothing else of it: every upload in
     * a chat asks for it, whatever its agent does with the file.
     *
     * @param until
     *            when the read must end; null for its own limits only
     * @param user
     *            whose file it is, see {@link ExtractionPool#runFor}
     */
    public int countPages(byte[] pdfBytes, Instant until, String user) throws AttachmentExtractionException {
        return withDecodeBudget(pdfBytes, "Failed to count the pages of the PDF", until, user, () -> {
            try (PDDocument document = loadPdf(pdfBytes)) {
                return countPages(document, atMost(EXTRACTION_DEADLINE, until));
            }
        });
    }

    /** {@link #countPages(byte[], Instant, String)} for the user of this turn. */
    public int countPages(byte[] pdfBytes, Instant until) throws AttachmentExtractionException {
        return countPages(pdfBytes, until, ExtractionPool.currentUser());
    }

    private static int countPages(PDDocument document, Duration deadline) {
        BoundedPdfLoader.requireReadablePageTree(document, Instant.now().plus(deadline));
        int pages = document.getNumberOfPages();
        BoundedPdfLoader.requireWithinCap(document);
        return pages;
    }

    private static PdfInfo readPdfInfo(byte[] pdfBytes, Duration deadline) throws IOException {
        try (PDDocument document = loadPdf(pdfBytes)) {
            int pages = countPages(document, deadline);
            var information = document.getDocumentInformation();
            COSDictionary fields = information == null ? null : information.getCOSObject();
            String created = PdfStrings.text(fields, COSName.CREATION_DATE);
            return new PdfInfo(pages, PdfStrings.text(fields, COSName.TITLE), PdfStrings.text(fields, COSName.AUTHOR),
                    PdfStrings.text(fields, COSName.SUBJECT), PdfStrings.text(fields, COSName.CREATOR),
                    created == null || created.length() > MAX_DATE_CHARS ? null : information.getCreationDate());
        }
    }

    /** A date in a PDF has 23 characters; some writers add a few. */
    private static final int MAX_DATE_CHARS = 64;

    /** {@code text} with {@link #PROTECTED_NOTE} where it applies. */
    private static String noted(PDDocument document, String text) {
        return document.isEncrypted() && !text.isBlank() ? PROTECTED_NOTE + text : text;
    }

    private String cap(String text, int maxChars) {
        if (text == null) {
            return "";
        }
        if (text.length() > maxChars) {
            return (text.substring(0, maxChars) + String.format(TRUNCATION_SUFFIX_FMT, maxChars)).trim();
        }
        return text.trim();
    }

    private static boolean isPdf(String mimeType) {
        return mimeType != null && mimeType.toLowerCase(Locale.ROOT).startsWith("application/pdf");
    }

    private static boolean isTextLike(String mimeType) {
        if (mimeType == null) {
            return false;
        }
        String mime = mimeType.toLowerCase(Locale.ROOT);
        // Strip any parameters (e.g. "text/plain; charset=utf-8").
        int semi = mime.indexOf(';');
        if (semi >= 0) {
            mime = mime.substring(0, semi).trim();
        }
        if (mime.startsWith("text/")) {
            return true;
        }
        return switch (mime) {
            case "application/json", "application/xml", "application/csv",
                    "application/yaml", "application/x-yaml", "application/x-ndjson" ->
                true;
            default -> mime.endsWith("+json") || mime.endsWith("+xml");
        };
    }

    /**
     * Structural metadata extracted from a PDF document.
     */
    public record PdfInfo(int numberOfPages, String title, String author,
            String subject, String creator, Calendar creationDate) {
    }

    /**
     * Thrown when text extraction fails or the MIME type is unsupported.
     */
    public static class AttachmentExtractionException extends Exception {
        public AttachmentExtractionException(String message) {
            super(message);
        }

        public AttachmentExtractionException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
