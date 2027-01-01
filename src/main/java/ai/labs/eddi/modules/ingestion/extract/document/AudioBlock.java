/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract.document;

/**
 * An audio file the document carries, at the place it is anchored.
 *
 * @param audioId
 *            identifies the audio among the document's derived files
 * @param mimeType
 *            recognised from the file's own bytes
 * @param bytes
 *            its size
 * @param seconds
 *            its duration as its headers give it, or null when it could not be
 *            read (the extractor takes no audio whose duration it cannot read)
 * @param label
 *            the file name the document gives it, cleaned and without a folder
 *            part: data, never instructions, never a path
 */
public record AudioBlock(int page, float y, int order, String audioId, String mimeType, long bytes, Double seconds,
        String label) implements Block {
}
