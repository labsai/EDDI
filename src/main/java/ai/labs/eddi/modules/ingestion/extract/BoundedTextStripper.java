/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.cos.COSString;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.form.PDTransparencyGroup;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringWriter;
import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The one {@link PDFTextStripper} EDDI reads PDF text with: the ingestion
 * extractor, the attachment extractor and the structure extractor all use it,
 * so a bound added here holds for every path a PDF's text takes.
 *
 * <p>
 * Four bounds, each on a different way a page can take the process down:
 * <ul>
 * <li><b>Decode budget.</b> Before a page is parsed, its content is charged to
 * the {@link PdfDecodeBudget} armed on this thread
 * ({@link #chargePageContents}). A page outside the requested range is skipped
 * before it is charged.</li>
 * <li><b>Glyphs.</b> A page's glyphs are held until the page is written, so a
 * page claiming millions of them would fill the heap before any character cap
 * applied. Past the allowance the page in progress is written with what it laid
 * out, {@link #pageWasCut()} says so, and no later page of the same extraction
 * is read. The allowance is set at construction or per page with
 * {@link #allowGlyphs}.</li>
 * <li><b>Operators.</b> Every content-stream operator interpreted is counted,
 * form XObjects included however often they are referenced, against an optional
 * cap.</li>
 * <li><b>Time.</b> The deadline is checked every
 * {@value #OPERATORS_PER_DEADLINE_CHECK} operators, the thread's interrupt flag
 * on every one.</li>
 * </ul>
 *
 * <p>
 * Tripped, it stays tripped: PDFBox logs and swallows an {@link IOException}
 * thrown while it draws a form ({@code Do}), so every later operator refuses
 * again, and {@link #getText} refuses at the end if nothing else did. How it
 * refuses depends on the constructor: the {@link Instant} one throws an
 * {@link UnreadableDocumentException} saying the file took too long, which
 * PDFBox does not swallow; the others throw an {@link IOException} naming the
 * bound, for the attachment extractor to word.
 *
 * <p>
 * A page cut at its allowance has its open marked-content sequences closed, so
 * an {@code /ActualText} it was inside does not swallow the next page's text.
 * {@link #readPages} reads a range of pages in one pass over the page tree,
 * which reading them one {@code getText} at a time does not.
 *
 * <p>
 * <b>Positions.</b> With a {@link LineListener} set, every laid-out line is
 * also reported with its position and font size. The listener only observes:
 * the text {@link #getText} returns is the same with or without one.
 */
public final class BoundedTextStripper extends PDFTextStripper {

    /** How deep {@code q} may nest. */
    private static final int MAX_SAVE_DEPTH = PdfImageCollector.MAX_SAVE_DEPTH;

    private int ignoredSaves;

    /** How many content-stream operators run between deadline checks. */
    static final int OPERATORS_PER_DEADLINE_CHECK = 256;

    /**
     * {@link #getTextInReadingOrder}'s note on a page in columns, after "[Page N ".
     */
    static final String COLUMNS_NOTE = "has text in columns; its text follows the order the file stores it, usually a column at a time.";

    /** What the ingestion path tells the user when a file runs out of time. */
    static final String TOO_LONG = "This PDF took too long to read. Split it into smaller files and upload those.";

    /**
     * One laid-out line of a page, as PDFBox groups it.
     */
    @FunctionalInterface
    public interface LineListener {
        /**
         * @param page
         *            1-based page number
         * @param text
         *            the line's text, its words joined as {@link #getText} joins them
         * @param x
         *            left edge of the first glyph, in points from the page's left
         * @param xEnd
         *            right edge of the last glyph
         * @param top
         *            the tallest glyph's top, in points from the page's top
         * @param fontSize
         *            the largest font size on the line as rendered, in points: the
         *            vertical scale of the text rendering matrix, so a font set at size
         *            1 and scaled by the text matrix counts at its real size. Not
         *            {@code TextPosition.getFontSizeInPt()}, which rounds 17.5 down to
         *            17 and would split headings meant alike
         * @param segments
         *            the line's runs of glyphs as left and right edges, in pairs
         *            ({@code x0, xEnd0, x1, xEnd1, …}), a new run begun wherever a gap
         *            of at least {@link PageLayout#MIN_COLUMN_GAP} opens before a
         *            glyph. PDFBox lays out two column entries written one after the
         *            other on the same baseline as one line; the runs keep the gutter
         *            between them visible
         */
        void line(int page, String text, float x, float xEnd, float top, float fontSize, float[] segments);
    }

    private final long maxOperators;
    private final long deadlineNanos;
    private final Duration deadlineDescription;
    private final boolean unreadableOnRefusal;
    private long operators;
    private String tripped;
    /** In characters as they are written, see {@link #written}. */
    private long glyphsLeft;
    private boolean pageWasCut;
    /** Marked-content sequences begun and not yet ended on the current page. */
    private int markedContentDepth;

    /** Set while {@link #readPages} runs. */
    private PageVisitor visitor;
    /** Where the page being read is written, while {@link #readPages} runs. */
    private StringWriter visited;
    /** {@link #readPages}: the visitor asked for no further page. */
    private boolean stopped;

    private LineListener listener;
    private GlyphListener glyphListener;
    private final StringBuilder line = new StringBuilder();
    private float lineX;
    private float lineXEnd;
    private float lineTop;
    private float lineFontSize;
    private boolean lineStarted;
    /**
     * The current line's runs of glyphs, as {@link LineListener#line} reports them.
     */
    private float[] segments = new float[8];
    private int segmentEnds;

    /**
     * The ingestion bounds: no operator cap, the deadline the whole read shares, a
     * refusal that is an {@link UnreadableDocumentException}. Set the glyph
     * allowance with {@link #allowGlyphs} before each extraction.
     */
    public BoundedTextStripper(Instant deadline) {
        this(Long.MAX_VALUE, nanosUntil(deadline), null, Long.MAX_VALUE, true);
    }

    /** {@link #BoundedTextStripper(long, Duration, long)} with no glyph cap. */
    public BoundedTextStripper(long maxOperators, Duration deadline) {
        this(maxOperators, deadline, Long.MAX_VALUE);
    }

    /**
     * @param maxOperators
     *            content operators the whole extraction may interpret
     * @param deadline
     *            from now; the refusal names it in seconds
     * @param maxGlyphs
     *            glyphs the whole extraction may lay out
     */
    public BoundedTextStripper(long maxOperators, Duration deadline, long maxGlyphs) {
        this(maxOperators, System.nanoTime() + deadline.toNanos(), deadline, maxGlyphs, false);
    }

    private BoundedTextStripper(long maxOperators, long deadlineNanos, Duration deadlineDescription, long maxGlyphs,
            boolean unreadableOnRefusal) {
        this.maxOperators = maxOperators;
        this.deadlineNanos = deadlineNanos;
        this.deadlineDescription = deadlineDescription;
        this.glyphsLeft = maxGlyphs;
        this.unreadableOnRefusal = unreadableOnRefusal;
    }

    private static long nanosUntil(Instant deadline) {
        long now = System.nanoTime();
        try {
            return now + Duration.between(Instant.now(), deadline).toNanos();
        } catch (ArithmeticException e) {
            // A deadline centuries away: as good as none.
            return now + Long.MAX_VALUE / 2;
        }
    }

    /**
     * Sets the glyphs the next extraction may lay out, and clears
     * {@link #pageWasCut()}.
     */
    public void allowGlyphs(long glyphs) {
        this.glyphsLeft = glyphs;
        this.pageWasCut = false;
    }

    /** Whether a page was stopped at the glyph allowance. */
    public boolean pageWasCut() {
        return pageWasCut;
    }

    /** Reports every laid-out line to {@code listener}; null to stop. */
    public void setLineListener(LineListener listener) {
        this.listener = listener;
    }

    /**
     * Reports every glyph written to {@code listener}, with its box; null to stop.
     * Observes only: the text extracted is the same with or without it.
     */
    public void setGlyphListener(GlyphListener listener) {
        this.glyphListener = listener;
    }

    /** One glyph as it is written out, in points from the page's top-left. */
    @FunctionalInterface
    public interface GlyphListener {
        /**
         * @param page
         *            1-based page number
         * @param text
         *            the glyph's text (one character, or a few for a ligature)
         * @param x
         *            its left edge
         * @param right
         *            its right edge
         * @param top
         *            its top
         * @param bottom
         *            its baseline
         */
        void glyph(int page, String text, float x, float right, float top, float bottom);
    }

    /**
     * Pages read one after another in a single pass, by {@link #readPages}.
     */
    interface PageVisitor {
        /** The glyphs the next page may lay out, asked just before it is read. */
        long allowance();

        /**
         * Page {@code page} is laid out: its text (lines end in {@code \n}) and whether
         * it was stopped at its allowance. False reads no further page.
         */
        boolean ended(int page, String text, boolean cut);
    }

    /**
     * Lays out pages {@code first..last} in ONE pass over the page tree, each with
     * the allowance {@code visitor} gives it, and hands each page's text to
     * {@code visitor} as it ends. A pass per page visited every page of the tree
     * each time: at 250,000 pages and 500 read, 125 million visits. Lines end in
     * {@code \n} whatever the host, so the same PDF gives the same text everywhere.
     * Only one page's text is held at a time. The deadline is checked before every
     * page as well as every {@value #OPERATORS_PER_DEADLINE_CHECK} operators.
     */
    void readPages(PDDocument document, int first, int last, PageVisitor visitor) throws IOException {
        setStartPage(first);
        setEndPage(last);
        setLineSeparator("\n");
        this.visitor = visitor;
        this.visited = new StringWriter();
        this.stopped = false;
        try {
            writeText(document, visited);
        } finally {
            this.visitor = null;
            this.visited = null;
        }
        if (tripped != null) {
            throw refusal();
        }
    }

    /**
     * Each page's character count after {@link String#strip()}, pages
     * {@code first..last} in one pass, each with an allowance of
     * {@code glyphsPerPage}; page {@code first} first.
     */
    int[] measurePages(PDDocument document, int first, int last, long glyphsPerPage) throws IOException {
        int[] measured = new int[last - first + 1];
        readPages(document, first, last, new PageVisitor() {
            @Override
            public long allowance() {
                return glyphsPerPage;
            }

            @Override
            public boolean ended(int page, String text, boolean cut) {
                measured[page - first] = text.strip().length();
                return true;
            }
        });
        return measured;
    }

    /**
     * A page stopped at its glyph allowance still lays out the glyphs it gave
     * before that: dropping them made a readable PDF whose first page is dense — a
     * small-font table, a large drawing — look like a scan with no text layer.
     *
     * <p>
     * {@link PDFTextStripper#processPage} is startPage, the page's program,
     * writePage, endPage; the program is what the glyph cap leaves, so the
     * remaining two are done here on what was collected.
     *
     * <p>
     * PDFTextStripper calls this for every page that has content, in or out of the
     * requested range, and lays out only those in range. A page outside it is
     * skipped before its content is decoded or charged: reading a document one page
     * at a time otherwise charged every page on every pass, and the square of the
     * page count refused ordinary long documents as decompression bombs.
     */
    @Override
    public void processPage(PDPage page) throws IOException {
        if (getCurrentPageNo() < getStartPage() || getCurrentPageNo() > getEndPage()) {
            return;
        }
        if (visitor != null) {
            if (stopped) {
                return;
            }
            checkDeadline();
            allowGlyphs(visitor.allowance());
        }
        if (glyphsLeft < 0) {
            return;
        }
        PdfResourceUse.pageStarts(page, false);
        ignoredSaves = 0;
        chargePageContents(page);
        try {
            super.processPage(page);
        } catch (GlyphsExhausted e) {
            pageWasCut = true;
            closeOpenMarkedContent();
            writePage();
            endPage(page);
        } finally {
            closeOpenMarkedContent();
        }
    }

    @Override
    protected void startPage(PDPage page) throws IOException {
        if (visited != null) {
            visited.getBuffer().setLength(0);
        }
        super.startPage(page);
    }

    @Override
    public void beginMarkedContentSequence(COSName tag, COSDictionary properties) {
        spendReplacement(properties);
        markedContentDepth++;
        super.beginMarkedContentSequence(tag, properties);
    }

    @Override
    public void endMarkedContentSequence() {
        if (markedContentDepth > 0) {
            markedContentDepth--;
        }
        super.endMarkedContentSequence();
    }

    /**
     * Ends every marked-content sequence the page left open. A page cut at its
     * glyph allowance inside an {@code /ActualText} sequence never reaches its
     * {@code EMC}, and PDFBox keeps the replacement text pending — across pages and
     * across {@code getText} calls — so the next page's first glyph would read as
     * the previous page's replacement and the rest as nothing.
     */
    private void closeOpenMarkedContent() {
        while (markedContentDepth > 0) {
            endMarkedContentSequence();
        }
    }

    /**
     * The deadline and interrupt checks, made now rather than at the next 256th
     * operator.
     */
    private void checkDeadline() throws IOException {
        if (tripped == null) {
            if (System.nanoTime() - deadlineNanos > 0) {
                tripped = deadlineDescription == null
                        ? "text extraction ran past its deadline"
                        : "text extraction exceeded " + deadlineDescription.toSeconds() + " seconds";
            } else if (Thread.currentThread().isInterrupted()) {
                tripped = "text extraction was interrupted";
            }
        }
        if (tripped != null) {
            throw refusal();
        }
    }

    @Override
    protected void processTextPosition(TextPosition text) {
        spend(written(text.getUnicode()));
        super.processTextPosition(text);
    }

    private void spend(long characters) {
        glyphsLeft -= characters;
        if (glyphsLeft < 0) {
            throw new GlyphsExhausted();
        }
    }

    /**
     * The characters a glyph is written as, at least one: a code may stand for
     * hundreds, and PDFBox writes the presentation forms of Arabic out as the
     * letters they are made of, U+FDFA as eighteen.
     */
    static long written(String text) {
        if (text == null || text.length() <= 1 && (text.isEmpty() || text.charAt(0) < FIRST_FORM)) {
            return 1;
        }
        long characters = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            boolean form = c >= FIRST_FORM && c <= '\uFDFF' || c >= '\uFE70' && c <= '\uFEFF';
            characters += form ? Math.max(1, Normalizer.normalize(String.valueOf(c), Normalizer.Form.NFKC).length()) : 1;
        }
        return characters;
    }

    private static final char FIRST_FORM = '\uFB00';

    /** What an {@code /ActualText} may say before it counts besides its glyphs. */
    private static final int FREE_REPLACEMENT = 32;

    /**
     * A marked-content sequence may say what its glyphs read as, in a string that
     * any number of them can share. PDFBox turns it into text for each.
     */
    private void spendReplacement(COSDictionary properties) {
        if (properties != null && properties.getDictionaryObject(COSName.ACTUAL_TEXT) instanceof COSString replacement) {
            int bytes = replacement.getBytes().length;
            long characters = bytes <= PdfStrings.MAX_BYTES ? written(replacement.getString()) : bytes * LONGEST_FORM;
            spend(Math.max(0, characters - FREE_REPLACEMENT));
        }
    }

    private static final long LONGEST_FORM = 18;

    @Override
    protected void processOperator(Operator operator, List<COSBase> operands) throws IOException {
        if (tripped == null) {
            if (++operators > maxOperators) {
                tripped = "the PDF needs more than " + maxOperators + " content operators to extract";
            } else if (operators % OPERATORS_PER_DEADLINE_CHECK == 0 && System.nanoTime() - deadlineNanos > 0) {
                tripped = deadlineDescription == null
                        ? "text extraction ran past its deadline"
                        : "text extraction exceeded " + deadlineDescription.toSeconds() + " seconds";
            } else if (Thread.currentThread().isInterrupted()) {
                tripped = "text extraction was interrupted";
            }
        }
        if (tripped != null) {
            throw refusal();
        }
        // Every saved state is a copy of the current one, and "q " is two bytes.
        if ("q".equals(operator.getName()) && getGraphicsStackSize() >= MAX_SAVE_DEPTH) {
            ignoredSaves++;
            return;
        }
        if ("Q".equals(operator.getName()) && ignoredSaves > 0) {
            ignoredSaves--;
            return;
        }
        long held = PdfStructure.operatorStarts();
        try {
            PdfResourceUse.use(getResources(), operator, operands, false);
            super.processOperator(operator, operands);
        } finally {
            PdfStructure.operatorEnds(held);
        }
    }

    /** A form has saved states of its own: a page's ignored ones do not count. */
    @Override
    public void showForm(PDFormXObject form) throws IOException {
        int outer = ignoredSaves;
        ignoredSaves = 0;
        try {
            super.showForm(form);
        } finally {
            ignoredSaves = outer;
        }
    }

    @Override
    public void showTransparencyGroup(PDTransparencyGroup group) throws IOException {
        int outer = ignoredSaves;
        ignoredSaves = 0;
        try {
            super.showTransparencyGroup(group);
        } finally {
            ignoredSaves = outer;
        }
    }

    /**
     * The text of the pages {@link #setStartPage}..{@link #setEndPage}, each page's
     * lines in reading order — top to bottom, left to right within a row — as the
     * blocks of a document's parts give them ({@code PageLayout.readingOrder}),
     * rather than in the order the content stream draws them: a generated PDF that
     * draws a table's bottom row first reads here as it is printed. A page set in
     * columns is the exception: sorting its lines by height would interleave the
     * columns line by line, while the content stream usually draws a column at a
     * time, so such a page keeps the stream order, behind a note that says so.
     * Lines end in {@code \n} and blank ones are left out. Every bound of
     * {@link #getText} holds: the lines are the ones it lays out.
     */
    public String getTextInReadingOrder(PDDocument document) throws IOException {
        LineListener previous = listener;
        Map<Integer, List<PageLayout.Line>> pages = new TreeMap<>();
        setLineListener((page, text, x, xEnd, top, fontSize, runs) -> pages.computeIfAbsent(page, p -> new ArrayList<>())
                .add(new PageLayout.Line(text, x, xEnd, top, fontSize, runs)));
        try {
            getText(document);
        } finally {
            setLineListener(previous);
        }
        StringBuilder out = new StringBuilder();
        for (Map.Entry<Integer, List<PageLayout.Line>> page : pages.entrySet()) {
            List<PageLayout.Line> lines = page.getValue();
            List<PageLayout.Line> ordered = lines;
            if (PageLayout.multiColumn(lines, PageLayout.bodySize(lines))) {
                out.append("[Page ").append(page.getKey()).append(' ').append(COLUMNS_NOTE).append("]\n");
            } else {
                ordered = PageLayout.readingOrder(lines);
            }
            for (PageLayout.Line line : ordered) {
                String text = line.text().strip();
                if (!text.isEmpty()) {
                    out.append(text).append('\n');
                }
            }
        }
        return out.toString();
    }

    @Override
    public String getText(PDDocument document) throws IOException {
        String text = super.getText(document);
        if (tripped != null) {
            throw refusal();
        }
        return text;
    }

    private IOException refusal() {
        if (unreadableOnRefusal) {
            throw new UnreadableDocumentException(TOO_LONG);
        }
        return new IOException("Refused: " + tripped);
    }

    // --- positions: observed, never changing the output

    @Override
    protected void writeString(String text, List<TextPosition> textPositions) throws IOException {
        if (listener != null) {
            observe(text, textPositions);
        }
        if (glyphListener != null) {
            for (TextPosition position : textPositions) {
                float x = position.getXDirAdj();
                float bottom = position.getYDirAdj();
                glyphListener.glyph(getCurrentPageNo(), position.getUnicode(), x, x + position.getWidthDirAdj(),
                        bottom - position.getHeightDir(), bottom);
            }
        }
        super.writeString(text, textPositions);
    }

    @Override
    protected void writeWordSeparator() throws IOException {
        if (listener != null && lineStarted) {
            line.append(getWordSeparator());
        }
        super.writeWordSeparator();
    }

    @Override
    protected void writeLineSeparator() throws IOException {
        flushLine();
        super.writeLineSeparator();
    }

    @Override
    protected void writeParagraphEnd() throws IOException {
        flushLine();
        super.writeParagraphEnd();
    }

    @Override
    protected void writePageEnd() throws IOException {
        flushLine();
        super.writePageEnd();
    }

    @Override
    protected void endPage(PDPage page) throws IOException {
        flushLine();
        super.endPage(page);
        if (visitor != null && !visitor.ended(getCurrentPageNo(), visited.toString(), pageWasCut)) {
            stopped = true;
        }
    }

    private void observe(String text, List<TextPosition> positions) {
        line.append(text);
        for (TextPosition position : positions) {
            float x = position.getXDirAdj();
            float top = position.getYDirAdj() - position.getHeightDir();
            float right = x + position.getWidthDirAdj();
            if (!lineStarted) {
                lineStarted = true;
                lineX = x;
                lineXEnd = right;
                lineTop = top;
                lineFontSize = position.getYScale();
                segmentEnds = 0;
                addSegment(x, right);
                continue;
            }
            if (x - segments[segmentEnds - 1] >= PageLayout.MIN_COLUMN_GAP) {
                addSegment(x, right);
            } else {
                segments[segmentEnds - 2] = Math.min(segments[segmentEnds - 2], x);
                segments[segmentEnds - 1] = Math.max(segments[segmentEnds - 1], right);
            }
            lineX = Math.min(lineX, x);
            lineXEnd = Math.max(lineXEnd, right);
            lineTop = Math.min(lineTop, top);
            lineFontSize = Math.max(lineFontSize, position.getYScale());
        }
    }

    private void addSegment(float x, float right) {
        if (segmentEnds == segments.length) {
            segments = Arrays.copyOf(segments, segments.length * 2);
        }
        segments[segmentEnds++] = x;
        segments[segmentEnds++] = right;
    }

    private void flushLine() {
        if (listener != null && lineStarted && !line.isEmpty()) {
            listener.line(getCurrentPageNo(), line.toString(), lineX, lineXEnd, lineTop, lineFontSize,
                    Arrays.copyOf(segments, segmentEnds));
        }
        line.setLength(0);
        lineStarted = false;
    }

    // --- the decode budget

    /**
     * Charges the decode budget for the page content PDFBox reads around its
     * counted filters, before the page is parsed.
     *
     * <p>
     * Two paths bypass the counter. A page whose {@code /Contents} is one stream
     * (or an array whose members are) filtered by exactly {@code /FlateDecode} is
     * inflated by a decoder PDFBox constructs itself, not one from the filter
     * factory; each such stream is decoded once here through the counted filter, so
     * its real size is known before the parser is given it. And unfiltered content
     * is never decoded at all, so one unfiltered stream referenced thousands of
     * times from a {@code /Contents} array — each reference parsed in full, its
     * operands retained until an operator arrives — cost nothing; each reference is
     * now charged its length.
     */
    public static void chargePageContents(PDPage page) throws IOException {
        COSBase contents = page.getCOSObject().getDictionaryObject(COSName.CONTENTS);
        if (contents instanceof COSStream stream) {
            chargeContentStream(stream);
        } else if (contents instanceof COSArray array) {
            // PDFBox reads a member of the array exactly as it reads a lone stream, so a
            // member filtered by Flate alone takes the same uncounted path
            for (int i = 0; i < array.size(); i++) {
                if (array.getObject(i) instanceof COSStream stream) {
                    chargeContentStream(stream);
                }
            }
        }
    }

    private static void chargeContentStream(COSStream stream) throws IOException {
        if (COSName.FLATE_DECODE.equals(stream.getFilters())) {
            try (InputStream decoded = stream.createInputStream()) {
                decoded.transferTo(OutputStream.nullOutputStream());
            }
        } else if (isUnfiltered(stream)) {
            PdfDecodeBudget.charge(stream.getLength());
        }
    }

    /**
     * Whether PDFBox reads the stream as it is stored: it takes a {@code /Filter}
     * that is neither a name nor a non-empty array ({@code []}, a number, a string,
     * a dictionary) as zero filters.
     */
    private static boolean isUnfiltered(COSStream stream) {
        COSBase filters = stream.getFilters();
        return !(filters instanceof COSName || (filters instanceof COSArray list && list.size() > 0));
    }

    /** The glyph allowance is spent. */
    private static final class GlyphsExhausted extends RuntimeException {
        GlyphsExhausted() {
            super(null, null, false, false);
        }
    }
}
