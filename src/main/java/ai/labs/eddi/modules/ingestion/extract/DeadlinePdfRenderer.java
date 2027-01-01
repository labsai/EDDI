/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.rendering.PageDrawer;
import org.apache.pdfbox.rendering.PageDrawerParameters;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * A {@link PDFRenderer} whose pages are drawn by {@link DeadlinePageDrawer}:
 * every render it does stops at {@code deadline}, when it is abandoned, or past
 * {@code maxOperators}. Images are never subsampled — the guard checks them at
 * the size PDFBox will decode them.
 */
final class DeadlinePdfRenderer extends PDFRenderer {

    private final Instant deadline;
    private final BooleanSupplier abandoned;
    private final long maxOperators;
    private final ImageLimits imageLimits;
    private final ImageNormalizer normalizer;
    private int pageNumber;
    private final List<DeadlinePageDrawer> drawers = new ArrayList<>();

    DeadlinePdfRenderer(PDDocument document, Instant deadline, BooleanSupplier abandoned, long maxOperators, ImageLimits imageLimits,
            ImageNormalizer normalizer) {
        super(document);
        this.deadline = deadline;
        this.abandoned = abandoned;
        this.maxOperators = maxOperators;
        this.imageLimits = imageLimits;
        this.normalizer = normalizer;
        setSubsamplingAllowed(false);
    }

    /** The 1-based page the next render draws, for the image checks. */
    void forPage(int page) {
        this.pageNumber = page;
    }

    /** Images left out of the renders so far because they failed a check. */
    int skippedImages() {
        int skipped = 0;
        for (DeadlinePageDrawer drawer : drawers) {
            skipped += drawer.skippedImages();
        }
        return skipped;
    }

    @Override
    protected PageDrawer createPageDrawer(PageDrawerParameters parameters) throws IOException {
        var drawer = new DeadlinePageDrawer(parameters, pageNumber, deadline, abandoned, maxOperators, imageLimits, normalizer);
        drawers.add(drawer);
        return drawer;
    }
}
