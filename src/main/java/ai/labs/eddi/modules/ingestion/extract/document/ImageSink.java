/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract.document;

import java.time.Duration;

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
     * Why no rendering of a page is made now, as a clause that completes "not
     * included: …", or null: it may be made. Asked before anything is rendered, and
     * again after renderings were cut short, for what to tell of the rest.
     */
    default String whyNotRendered(int page) {
        return null;
    }

    /**
     * The most time an earlier drawing of the page had that was cut short or failed
     * slowly; zero: there was none. The pages with the least are drawn first, equal
     * ones in page order; {@linkplain #renderFailedBefore those that failed} come
     * after all others.
     */
    default Duration renderTimeHad(int page) {
        return Duration.ZERO;
    }

    /**
     * Whether the last drawing of the page failed for a reason of its own
     * ({@link #renderFailed}), which more time does not help.
     */
    default boolean renderFailedBefore(int page) {
        return false;
    }

    /**
     * The deadline stopped the drawing of a page. Told once per read at most, after
     * what was drawn before was {@linkplain #accept accepted}.
     *
     * @param page
     *            1-based; 0 when the time was over before any page was begun
     * @param had
     *            how long it was drawn; less than {@code given} by what opening the
     *            document and the pages before it took
     * @param alone
     *            whether no other page took the read's time
     * @param given
     *            the time all drawings of this read had. Only a page that was alone
     *            and itself had nearly the operator's whole limit is known to be
     *            too slow
     */
    default void renderCut(int page, Duration had, boolean alone, Duration given) {
    }

    /**
     * A page could not be drawn for a reason of its own, which took {@code took}:
     * later reads should have the others first.
     */
    default void renderFailed(int page, Duration took) {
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
