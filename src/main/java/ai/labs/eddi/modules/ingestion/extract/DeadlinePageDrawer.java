/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSInteger;
import org.apache.pdfbox.cos.COSNumber;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType3Font;
import org.apache.pdfbox.pdmodel.graphics.color.PDColor;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.form.PDTransparencyGroup;
import org.apache.pdfbox.pdmodel.graphics.image.PDImage;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.pdmodel.graphics.image.PDInlineImage;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotation;
import org.apache.pdfbox.rendering.PageDrawer;
import org.apache.pdfbox.rendering.PageDrawerParameters;
import org.apache.pdfbox.util.Matrix;
import org.apache.pdfbox.util.Vector;

import java.awt.geom.GeneralPath;
import java.awt.geom.PathIterator;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * A {@link PageDrawer} that a page's own program cannot hold: rendering runs
 * the operators the document's author wrote, and a page of a few compressed
 * bytes can loop a form a billion times.
 *
 * <ul>
 * <li>every {@value #OPERATORS_PER_CHECK} operators and glyphs — and at every
 * form — the deadline, the abandon flag ({@link RenderExecutor}) and the
 * thread's interrupt are checked, and the render stops with
 * {@link RenderStopped};</li>
 * <li>past {@link #maxOperators} operators the render stops the same way;</li>
 * <li>forms and transparency groups nest at most {@value #MAX_FORM_DEPTH} deep,
 * a form never inside itself; transparency groups and soft masks, each of which
 * allocates a raster, at most {@value #MAX_GROUP_DEPTH} deep; {@code q} at most
 * {@value #MAX_SAVE_DEPTH} deep;</li>
 * <li>an image is drawn only after it passes the checks the image normalizer
 * runs before anything is decoded ({@link ImageNormalizer#check}) — declared
 * size against the pixel cap and the decode budget, JPEG frame and JBIG2
 * segment headers — at full size, which is how PDFBox decodes it here. An image
 * that fails is left out of the rendering; the rest of the page is drawn.</li>
 * </ul>
 */
final class DeadlinePageDrawer extends PageDrawer {

    /** Operators (and glyphs) between two checks of the deadline. */
    static final int OPERATORS_PER_CHECK = 256;

    /** How deep forms and transparency groups are followed. */
    static final int MAX_FORM_DEPTH = PdfImageCollector.MAX_FORM_DEPTH;

    /**
     * How deep transparency groups and soft masks nest. Each allocates a raster of
     * its own, up to the rendering's size, so this bounds the rasters one render
     * holds at once.
     */
    static final int MAX_GROUP_DEPTH = 4;

    /** How deep {@code q} may nest. */
    static final int MAX_SAVE_DEPTH = PdfImageCollector.MAX_SAVE_DEPTH;

    /** Parts of a clipping path; 300 lines that all cross take 6 MB. */
    static final int MAX_CLIP_PARTS = 300;

    /** Lengths in a dash pattern; drawings use two to six. */
    static final int MAX_DASHES = 256;

    private static final String SAVE = "q";
    private static final String RESTORE = "Q";
    private static final String BEGIN_INLINE_IMAGE = "BI";

    private final Instant deadline;
    private final BooleanSupplier abandoned;
    private final long maxOperators;
    private final ImageLimits imageLimits;
    private final ImageNormalizer normalizer;
    private final int pageNumber;
    private final Deque<COSBase> forms = new ArrayDeque<>();
    private long operators;
    private int groupDepth;
    private int ignoredSaves;
    private int skippedImages;

    /**
     * Thrown to unwind a render that ran out of time, was abandoned or hit a cap.
     */
    static final class RenderStopped extends RuntimeException {
        RenderStopped(String why) {
            super(why, null, false, false);
        }
    }

    DeadlinePageDrawer(PageDrawerParameters parameters, int pageNumber, Instant deadline, BooleanSupplier abandoned,
            long maxOperators, ImageLimits imageLimits, ImageNormalizer normalizer)
            throws IOException {
        super(parameters);
        this.pageNumber = pageNumber;
        this.deadline = deadline;
        this.abandoned = abandoned;
        this.maxOperators = maxOperators;
        this.imageLimits = imageLimits;
        this.normalizer = normalizer;
    }

    /** Images left out of the rendering because they failed a check. */
    int skippedImages() {
        return skippedImages;
    }

    @Override
    protected void processOperator(Operator operator, List<COSBase> operands) throws IOException {
        long held = PdfStructure.operatorStarts();
        try {
            carryOut(operator, operands);
        } finally {
            PdfStructure.operatorEnds(held);
        }
    }

    private void carryOut(Operator operator, List<COSBase> operands) throws IOException {
        tick();
        String name = operator.getName();
        if (SAVE.equals(name) && getGraphicsStackSize() >= MAX_SAVE_DEPTH) {
            ignoredSaves++;
            return;
        }
        if (RESTORE.equals(name) && ignoredSaves > 0) {
            ignoredSaves--;
            return;
        }
        if (BEGIN_INLINE_IMAGE.equals(name) && !mayDecodeInline(operator)) {
            // PDFBox runs an inline image's filters before it calls drawImage, so the
            // checks must come first, on the raw bytes and parameters
            skippedImages++;
            return;
        }
        if ("d".equals(name) && operands.stream().anyMatch(dash -> dash instanceof COSArray list && list.size() > MAX_DASHES)) {
            return; // copied into every state that is saved
        }
        switch (PdfResourceUse.use(getResources(), operator, operands, true)) {
            case TOO_LARGE -> skippedImages++; // the rendering is not whole
            case LEFT_OUT -> leaveOut(name);
            case DRAWN -> super.processOperator(operator, "Tr".equals(name) ? withoutClip(operands) : operands);
        }
    }

    /**
     * A shading of triangles or patches: nothing is drawn where it would be. A
     * colour that belongs to no colour space is what PDFBox draws nothing with.
     */
    private void leaveOut(String operator) {
        var nothing = new PDColor(new float[0], null);
        if ("scn".equals(operator)) {
            getGraphicsState().setNonStrokingColor(nothing);
        } else if ("SCN".equals(operator)) {
            getGraphicsState().setStrokingColor(nothing);
        }
    }

    /**
     * Text may be added to the clip as well as drawn: modes 4 to 7 are 0 to 3 with
     * that. The clip is an intersection of outlines, and its cost grows with the
     * square of theirs.
     */
    private static List<COSBase> withoutClip(List<COSBase> operands) {
        return operands.size() == 1 && operands.getFirst() instanceof COSNumber mode && mode.intValue() >= 4 && mode.intValue() <= 7
                ? List.of(COSInteger.get(mode.intValue() - 4L))
                : operands;
    }

    /**
     * Clips to the path, or to the box around it when it has very many parts: each
     * may cross every other, and the crossings are kept.
     */
    @Override
    public void clip(int windingRule) {
        GeneralPath path = getLinePath();
        int parts = 0;
        for (PathIterator part = path.getPathIterator(null); !part.isDone() && parts <= MAX_CLIP_PARTS; part.next()) {
            parts++;
        }
        if (parts <= MAX_CLIP_PARTS) {
            super.clip(windingRule);
            return;
        }
        var whole = new GeneralPath(path);
        path.reset();
        path.append(whole.getBounds2D(), false);
        super.clip(windingRule);
        // it may be filled as well
        path.reset();
        path.append(whole, false);
    }

    /**
     * An annotation is drawn as the file pictures it. PDFBox would make a picture
     * for one that has none, from numbers of the file's choosing.
     */
    @Override
    public void showAnnotation(PDAnnotation annotation) throws IOException {
        if (annotation.getNormalAppearanceStream() != null && !(annotation.isNoRotate() && getCurrentPage().getRotation() != 0)) {
            super.showAnnotation(annotation);
        }
    }

    @Override
    protected void showFontGlyph(Matrix matrix, PDFont font, int code, Vector displacement) throws IOException {
        tick();
        super.showFontGlyph(matrix, font, code, displacement);
    }

    @Override
    protected void showType3Glyph(Matrix matrix, PDType3Font font, int code, Vector displacement) throws IOException {
        tick();
        super.showType3Glyph(matrix, font, code, displacement);
    }

    @Override
    public void showForm(PDFormXObject form) throws IOException {
        COSStream stream = form.getCOSObject();
        if (!enter(stream)) {
            skippedImages++; // a form left out: the rendering is not whole
            return;
        }
        int outerIgnoredSaves = ignoredSaves;
        ignoredSaves = 0;
        try {
            super.showForm(form);
        } finally {
            ignoredSaves = outerIgnoredSaves;
            forms.removeLast();
        }
    }

    @Override
    public void showTransparencyGroup(PDTransparencyGroup group) throws IOException {
        COSStream stream = group.getCOSObject();
        if (!enter(stream)) {
            skippedImages++; // a group left out: the rendering is not whole
            return;
        }
        int outerIgnoredSaves = ignoredSaves;
        ignoredSaves = 0;
        try {
            super.showTransparencyGroup(group);
        } finally {
            ignoredSaves = outerIgnoredSaves;
            forms.removeLast();
        }
    }

    /** Whether a form may be drawn here; if so it is pushed and must be popped. */
    private boolean enter(COSStream stream) {
        check();
        if (forms.size() >= MAX_FORM_DEPTH) {
            return false;
        }
        for (COSBase open : forms) {
            if (open == stream) {
                return false;
            }
        }
        forms.addLast(stream);
        return true;
    }

    @Override
    protected void processTransparencyGroup(PDTransparencyGroup group) throws IOException {
        if (!enterGroup()) {
            skippedImages++;
            return;
        }
        try {
            super.processTransparencyGroup(group);
        } finally {
            groupDepth--;
        }
    }

    @Override
    protected void processSoftMask(PDTransparencyGroup group) throws IOException {
        if (!enterGroup()) {
            skippedImages++;
            return;
        }
        try {
            super.processSoftMask(group);
        } finally {
            groupDepth--;
        }
    }

    /**
     * Whether one more group or soft mask may be drawn; if so it is counted and
     * must be uncounted.
     */
    private boolean enterGroup() {
        check();
        if (groupDepth >= MAX_GROUP_DEPTH) {
            return false;
        }
        groupDepth++;
        return true;
    }

    @Override
    public void drawImage(PDImage image) throws IOException {
        check();
        // an inline image passed its checks at its BI operator, before PDFBox decoded
        // it
        if (!(image instanceof PDInlineImage) && !mayDecode(image)) {
            skippedImages++;
            return;
        }
        try {
            super.drawImage(image);
        } catch (IOException e) {
            // PDFBox may log and swallow this for a Do: count it first, so the rendering
            // is not stored as whole
            skippedImages++;
            throw e;
        }
    }

    /**
     * Whether an image passes the normalizer's checks at full size. An image that
     * is neither an XObject nor an inline image is not drawn.
     */
    private boolean mayDecode(PDImage image) {
        PdfImageCollector.Placement placement;
        if (image instanceof PDImageXObject xObject) {
            placement = PdfImageCollector.Placement.drawn(pageNumber, xObject.getCOSObject(), xObject.getCOSObject(), null,
                    getResources());
        } else {
            return false;
        }
        return passes(placement);
    }

    /**
     * Whether an inline image passes the same checks, run on its raw (still
     * encoded) bytes and its parameters. One over the inline byte cap is refused.
     */
    private boolean mayDecodeInline(Operator operator) {
        COSDictionary parameters = operator.getImageParameters();
        byte[] data = operator.getImageData();
        if (parameters == null || data == null || data.length > PdfImageCollector.MAX_INLINE_BYTES) {
            return false;
        }
        return passes(PdfImageCollector.Placement.drawn(pageNumber, parameters, null, data, getResources()));
    }

    private boolean passes(PdfImageCollector.Placement placement) {
        long remaining = PdfDecodeBudget.remaining();
        try {
            return normalizer.check(placement, imageLimits, remaining < 0 ? Long.MAX_VALUE : remaining, 1).refused() == null;
        } catch (IOException | RuntimeException e) {
            PdfDecodeBudget.requireNotExceeded();
            return false;
        }
    }

    private void tick() {
        operators++;
        if (operators > maxOperators) {
            throw new RenderStopped("operator cap reached");
        }
        if (operators % OPERATORS_PER_CHECK == 0) {
            check();
        }
    }

    private void check() {
        if (abandoned.getAsBoolean() || Thread.currentThread().isInterrupted() || Instant.now().isAfter(deadline)) {
            throw new RenderStopped("render stopped");
        }
    }
}
