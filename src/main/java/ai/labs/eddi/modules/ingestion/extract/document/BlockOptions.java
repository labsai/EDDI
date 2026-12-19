/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract.document;

import java.time.Duration;
import java.util.Objects;
import java.util.Set;

/**
 * What a unit's blocks should contain beyond its text.
 *
 * @param images
 *            how to take the unit's embedded images, or null for none: then
 *            nothing is collected and nothing decoded
 * @param audio
 *            how to take the unit's embedded audio files, or null for none:
 *            then no embedded file is even enumerated
 * @param renders
 *            which pages and regions to render as images, or null for none:
 *            then nothing is rendered and no graphics pass runs
 */
public record BlockOptions(Images images, Audio audio, Renders renders) {

    private static final BlockOptions TEXT_ONLY = new BlockOptions(null, null, null);

    /** Embedded images only: no audio, nothing rendered. */
    public BlockOptions(Images images) {
        this(images, null, null);
    }

    /**
     * Text, the embedded images {@code images} allows (null for none) and the
     * renders {@code renders} asks for (null for none); no audio.
     */
    public static BlockOptions of(Images images, Renders renders) {
        return images == null && renders == null ? TEXT_ONLY : new BlockOptions(images, null, renders);
    }

    /** Text blocks only. */
    public static BlockOptions textOnly() {
        return TEXT_ONLY;
    }

    /** Text, and the embedded images {@code images} allows. */
    public static BlockOptions withImages(Images images) {
        return new BlockOptions(Objects.requireNonNull(images, "images"), null, null);
    }

    /** These options, plus the embedded audio files {@code audio} allows. */
    public BlockOptions withAudio(Audio audio) {
        return new BlockOptions(images, Objects.requireNonNull(audio, "audio"), renders);
    }

    /**
     * Which embedded images a unit's blocks include, and where they go.
     *
     * <p>
     * An image is left out without a trace when it is smaller than
     * {@code minEdgePx} on either edge, when it is a rule (one edge more than 20
     * times the other), or when its raw bytes are among {@code repeatedImages}: a
     * logo or a page decoration. Past {@code maxPerUnit} the rest become
     * placeholders, without being decoded.
     *
     * @param maxPerUnit
     *            most images taken from one unit
     * @param maxEdgePx
     *            longest edge of a taken image; larger ones are downscaled
     * @param minEdgePx
     *            images smaller than this on either edge are left out
     * @param maxPixels
     *            most pixels one image may declare
     * @param repeatedImages
     *            lower-case hex SHA-256 of the raw stream of every image that
     *            recurs across the document; empty for none
     * @param sink
     *            where each taken image goes
     */
    public record Images(int maxPerUnit, int maxEdgePx, int minEdgePx, long maxPixels, Set<String> repeatedImages,
            ImageSink sink) {

        public Images {
            repeatedImages = repeatedImages == null ? Set.of() : Set.copyOf(repeatedImages);
            Objects.requireNonNull(sink, "sink");
        }
    }

    /**
     * Which embedded audio files a unit's blocks include, and where they go.
     *
     * <p>
     * Files attached by a page's {@code FileAttachment} annotations stand at the
     * annotation; files of the document's {@code EmbeddedFiles} name tree trail a
     * unit that starts on page 1. A file is audio when its own first bytes say so
     * ({@code MimeValidator}); every other embedded file is passed over and never
     * decoded beyond its first bytes. An audio file is read whole only within the
     * read's decode allowance and the per-stream bound of its limits; one that does
     * not fit, whose duration cannot be read, or that plays longer than
     * {@code maxDurationSeconds} becomes a placeholder.
     *
     * @param maxEnumerated
     *            most embedded files looked at in one read
     * @param maxDurationSeconds
     *            longest audio file taken, in seconds
     * @param sink
     *            where each taken file goes
     */
    public record Audio(int maxEnumerated, int maxDurationSeconds, AudioSink sink) {

        public Audio {
            Objects.requireNonNull(sink, "sink");
        }
    }

    /**
     * Which pages and regions of a unit are rendered as images: what a vision model
     * cannot get from the embedded images — vector figures, scanned pages, ruled
     * tables. Rendering executes the page's content, so it runs on a bounded
     * executor, under a deadline, and at a size fixed before anything is allocated.
     *
     * @param pages
     *            which pages or figures are rendered
     * @param tableRegions
     *            whether ruled table regions are rendered, beside their text
     * @param dpi
     *            resolution, already capped by the operator; the longest edge and
     *            the pixel cap may lower it further
     * @param maxEdgePx
     *            longest edge of a rendered image
     * @param maxPixels
     *            most pixels one rendered image may have
     * @param maxRenders
     *            most images this read renders; past it the rest become
     *            placeholders
     * @param timeout
     *            how long one read's renders may take once a render thread has
     *            them. A page that alone runs past it calls
     *            {@link ImageSink#renderTimedOut()}, as does work the executor has
     *            to abandon; pages not reached in time become placeholders
     * @param unavailable
     *            null, or why nothing is rendered for this read — every page or
     *            region that would be rendered becomes a placeholder saying so
     * @param sink
     *            where each rendered image goes
     */
    public record Renders(Pages pages, boolean tableRegions, int dpi, int maxEdgePx, long maxPixels, int maxRenders,
            Duration timeout, String unavailable, ImageSink sink) {

        public Renders {
            Objects.requireNonNull(pages, "pages");
            Objects.requireNonNull(timeout, "timeout");
            Objects.requireNonNull(sink, "sink");
        }

        /** Whether anything at all may be rendered. */
        public boolean any() {
            return pages != Pages.NONE || tableRegions;
        }
    }

    /**
     * Which pages, or parts of pages, are rendered. Each includes the ones before
     * it.
     */
    public enum Pages {
        /** No page and no figure. */
        NONE,
        /** Pages without a text layer: scans. */
        SCANNED,
        /** Scans, and the vector figures of other pages, each cropped to its region. */
        VECTOR,
        /** Every page, whole. */
        ALWAYS;

        /** Whether this includes {@code other}. */
        public boolean includes(Pages other) {
            return compareTo(other) >= 0;
        }
    }
}
