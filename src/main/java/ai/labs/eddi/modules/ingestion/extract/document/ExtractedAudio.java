/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract.document;

import java.util.Objects;

/**
 * One audio file taken from a document, as embedded, ready to store: what an
 * {@link AudioSink} receives. Never logged — {@link #toString()} leaves the
 * bytes out.
 *
 * @param audioId
 *            {@code a-<page>-<n>} for the n-th file a page's annotations
 *            attach, {@code a-n<n>} for the n-th file of the document's name
 *            tree: stable for one document whatever the split
 * @param page
 *            the 1-based page it is anchored on, or 0 for a file of the
 *            document's name tree
 * @param bytes
 *            the file, exactly as embedded
 * @param mimeType
 *            recognised from the bytes ({@code audio/mpeg}, {@code audio/wav},
 *            {@code audio/ogg}, {@code audio/flac}), never from the name
 * @param seconds
 *            its duration as its headers give it
 * @param name
 *            the file name the document gives, cleaned; data, never a path
 */
public record ExtractedAudio(String audioId, int page, byte[] bytes, String mimeType, double seconds, String name) {

    public ExtractedAudio {
        Objects.requireNonNull(audioId, "audioId");
        Objects.requireNonNull(bytes, "bytes");
        Objects.requireNonNull(mimeType, "mimeType");
    }

    @Override
    public String toString() {
        return "ExtractedAudio[" + audioId + ", page " + page + ", " + mimeType + ", " + seconds + " s, " + bytes.length
                + " bytes]";
    }
}
