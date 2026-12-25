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
 * @param tables
 *            how to find tables, or null for none: then table text flows as
 *            text
 */
public record BlockOptions(Images images, Audio audio, Renders renders, Tables tables) {

    private static final BlockOptions TEXT_ONLY = new BlockOptions(null, null, null, null);

    /** Embedded images only: no audio, nothing rendered, no tables. */
    public BlockOptions(Images images) {
        this(images, null, null, null);
    }

    /** Embedded images, audio and renders; no table detection. */
    public BlockOptions(Images images, Audio audio, Renders renders) {
        this(images, audio, renders, null);
    }

    /**
     * Text, the embedded images {@code images} allows (null for none) and the
     * renders {@code renders} asks for (null for none); no audio, no tables.
     */
    public static BlockOptions of(Images images, Renders renders) {
        return images == null && renders == null ? TEXT_ONLY : new BlockOptions(images, null, renders, null);
    }

    /**
     * Text, the embedded images {@code images} allows, the renders {@code renders}
     * asks for and the tables {@code tables} detects (each null for none); no
     * audio.
     */
    public static BlockOptions of(Images images, Renders renders, Tables tables) {
        return images == null && renders == null && tables == null ? TEXT_ONLY : new BlockOptions(images, null, renders, tables);
    }

    /** Text blocks only. */
    public static BlockOptions textOnly() {
        return TEXT_ONLY;
    }

    /** Text, and the embedded images {@code images} allows. */
    public static BlockOptions withImages(Images images) {
        return new BlockOptions(Objects.requireNonNull(images, "images"), null, null, null);
    }

    /** These options, plus the embedded audio files {@code audio} allows. */
    public BlockOptions withAudio(Audio audio) {
        return new BlockOptions(images, Objects.requireNonNull(audio, "audio"), renders, tables);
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
     * @param time
     *            how long the read waits for a render thread and how long its
     *            renders may then take. The page it stops is told to
     *            {@link ImageSink#renderCut}. Pages not reached in time, or every
     *            page when no thread is free, become placeholders
     * @param maxReached
     *            what a rendering past {@code maxRenders} is told, or null for
     *            "this read's limit"
     * @param limitReached
     *            null, or why no renderings are made: one the sink already has is
     *            still shown, every other becomes a placeholder saying so
     * @param sink
     *            where each rendered image goes
     */
    public record Renders(Pages pages, boolean tableRegions, int dpi, int maxEdgePx, long maxPixels, int maxRenders,
            RenderTime time, String maxReached, String limitReached, ImageSink sink) {

        public Renders {
            Objects.requireNonNull(pages, "pages");
            Objects.requireNonNull(time, "time");
            Objects.requireNonNull(sink, "sink");
        }

        /** With the full time, and as long again for a thread. */
        public Renders(Pages pages, boolean tableRegions, int dpi, int maxEdgePx, long maxPixels, int maxRenders, Duration timeout,
                String limitReached, ImageSink sink) {
            this(pages, tableRegions, dpi, maxEdgePx, maxPixels, maxRenders, new RenderTime(timeout, null), null, limitReached, sink);
        }

        /** Whether anything at all may be rendered. */
        public boolean any() {
            return pages != Pages.NONE || tableRegions;
        }
    }

    // --- WP-8.3: structural tables ---

    /**
     * Whether and how a unit's tables are found ({@code TableDetector}): a table
     * found with at least {@code minConfidence} becomes a {@link TableBlock} and
     * its lines leave the text flow; one below it stays text. A ruled region's
     * rendering ({@link Renders#tableRegions()}) then goes beside a table only when
     * {@code renderOnlyUnsure} is false, or the table was not sure enough.
     *
     * @param minConfidence
     *            0 to 1
     * @param renderOnlyUnsure
     *            {@code tables.image: LOW_CONFIDENCE}
     * @param maxRows
     *            rows of one table, joined parts included
     * @param maxColumns
     *            columns of one table
     * @param maxCells
     *            cells of one table on one page
     * @param maxCellChars
     *            characters of one cell
     * @param maxTables
     *            tables one read turns into blocks; past it, text
     */
    public record Tables(float minConfidence, boolean renderOnlyUnsure, int maxRows, int maxColumns, int maxCells, int maxCellChars,
            int maxTables) {

        /** The built-in bounds. */
        public static Tables defaults(float minConfidence, boolean renderOnlyUnsure) {
            return new Tables(minConfidence, renderOnlyUnsure, 1_000, 64, 20_000, 2_000, 100);
        }
    }

    // --- end WP-8.3 ---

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
