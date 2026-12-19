/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract.document;

/**
 * Where the extractor hands each image it takes from a unit, one at a time,
 * while the document is still open: so that a unit's images are never all held
 * in memory at once, and so that the extractor itself stores nothing.
 *
 * <p>
 * Called on the extracting thread, inside the read's deadline.
 */
public interface ImageSink {

    /**
     * Keeps an image, or says why it was not kept.
     *
     * @return {@link Kept#KEPT}, or a refusal whose reason becomes the image's
     *         placeholder
     */
    Kept accept(ExtractedImage image);

    /**
     * An image the unit draws that could not be extracted at all.
     *
     * @param reason
     *            an enum-like name, such as {@code TOO_MANY_PIXELS} — never text
     *            from the document
     */
    default void notExtracted(int page, String reason) {
    }

    /**
     * Whether a rendering is already kept — asked before anything is rendered, so
     * that a page rendered on an earlier read is not rendered again. A sink that
     * answers {@code true} remembers where it is kept, as {@link #accept} would.
     *
     * @param imageId
     *            the rendering's id, such as {@code p-3} or {@code t-3-1}
     * @param renderDpi
     *            the resolution it is asked for
     */
    default boolean has(String imageId, int renderDpi) {
        return false;
    }

    /**
     * Rendering this document's pages took longer than its deadline: the work was
     * abandoned, and nothing of it was kept. A sink that can remember it disables
     * rendering for the document.
     */
    default void renderTimedOut() {
    }

    /**
     * Whether an image was kept.
     *
     * @param kept
     *            whether it was stored
     * @param reason
     *            why not, as a clause that completes "not included: …"; null when
     *            kept
     */
    record Kept(boolean kept, String reason) {

        /** Kept. */
        public static final Kept KEPT = new Kept(true, null);

        /** Not kept, for {@code reason}. */
        public static Kept refused(String reason) {
            return new Kept(false, reason);
        }
    }
}
