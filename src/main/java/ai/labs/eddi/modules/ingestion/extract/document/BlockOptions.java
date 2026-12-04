/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract.document;

import java.util.Objects;
import java.util.Set;

/**
 * What a unit's blocks should contain beyond its text.
 *
 * @param images
 *            how to take the unit's embedded images, or null for none: then
 *            nothing is collected and nothing decoded
 */
public record BlockOptions(Images images) {

    private static final BlockOptions TEXT_ONLY = new BlockOptions(null);

    /** Text blocks only. */
    public static BlockOptions textOnly() {
        return TEXT_ONLY;
    }

    /** Text, and the embedded images {@code images} allows. */
    public static BlockOptions withImages(Images images) {
        return new BlockOptions(Objects.requireNonNull(images, "images"));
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
}
