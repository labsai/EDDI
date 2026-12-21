/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract.document;

/**
 * Where the extractor hands each audio file it takes from a unit, one at a
 * time, while the document is still open — as {@link ImageSink} does for
 * images, so the extractor itself stores nothing.
 *
 * <p>
 * Called on the extracting thread, inside the read's deadline. Only files whose
 * bytes are audio ever reach it: an executable, an archive, a nested PDF or any
 * other embedded file is never handed over, whatever its name.
 */
public interface AudioSink {

    /**
     * Keeps an audio file, or says why it was not kept.
     *
     * @return {@link ImageSink.Kept#KEPT}, or a refusal whose reason becomes the
     *         file's placeholder
     */
    ImageSink.Kept accept(ExtractedAudio audio);

    /**
     * An audio file the unit carries that was not extracted.
     *
     * @param reason
     *            an enum-like name, such as {@code TOO_LARGE} — never text from the
     *            document
     */
    default void notExtracted(int page, String reason) {
    }
}
