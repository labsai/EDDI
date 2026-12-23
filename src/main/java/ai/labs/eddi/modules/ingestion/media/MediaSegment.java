/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.media;

import ai.labs.eddi.configs.rag.model.MediaModality;

import java.util.Arrays;
import java.util.Objects;

/**
 * One piece of a media file that is embedded on its own: a whole image, and in
 * later phases a PDF page or a time window of audio or video.
 *
 * <p>
 * The bytes are held only for as long as the segment is embedded and described;
 * they are never stored — not in vectors, state rows, work payloads or logs.
 *
 * @param mimeType
 *            what the bytes are as sent to the provider, which may differ from
 *            the file's own type after a conversion
 */
public record MediaSegment(MediaModality modality, String mimeType, byte[] bytes, Locator locator) {

    public MediaSegment {
        Objects.requireNonNull(modality, "modality");
        Objects.requireNonNull(mimeType, "mimeType");
        Objects.requireNonNull(bytes, "bytes");
        Objects.requireNonNull(locator, "locator");
    }

    /**
     * Where a segment sits in its file. Part of the segment's id, so it must be
     * stable for unchanged content.
     */
    public sealed interface Locator permits Locator.Whole, Locator.Page, Locator.TimeRange {

        /** The id suffix: {@code whole}, {@code page:3}, {@code t:750000-780000}. */
        String id();

        /** The whole file: an image. */
        record Whole() implements Locator {
            @Override
            public String id() {
                return "whole";
            }
        }

        /** One page of a PDF, from 1. Reserved for phase M2. */
        record Page(int number) implements Locator {
            @Override
            public String id() {
                return "page:" + number;
            }
        }

        /** A time window, in milliseconds. Reserved for phases M3 and M4. */
        record TimeRange(long startMs, long endMs) implements Locator {
            @Override
            public String id() {
                return "t:" + startMs + "-" + endMs;
            }
        }
    }

    /**
     * The id both store entries of this segment carry: {@code documentId#locator}.
     */
    public String segmentId(String documentId) {
        return documentId + "#" + locator.id();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof MediaSegment that && modality == that.modality && mimeType.equals(that.mimeType)
                && Arrays.equals(bytes, that.bytes) && locator.equals(that.locator);
    }

    @Override
    public int hashCode() {
        return Objects.hash(modality, mimeType, locator) * 31 + Arrays.hashCode(bytes);
    }

    @Override
    public String toString() {
        // Never the bytes.
        return "MediaSegment[" + modality.id() + ", " + mimeType + ", " + bytes.length + " bytes, " + locator.id()
                + "]";
    }
}
