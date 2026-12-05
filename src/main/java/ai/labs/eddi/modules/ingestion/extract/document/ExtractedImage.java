/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract.document;

import java.util.Objects;

/**
 * One image taken from a document, encoded and ready to store: what an
 * {@link ImageSink} receives. Never logged — {@link #toString()} leaves the
 * bytes out.
 *
 * @param imageId
 *            {@code i-<page>-<n>}: the n-th image the page draws, stable for
 *            one document whatever the split
 * @param page
 *            the 1-based page it is drawn on
 * @param bytes
 *            the encoded image
 * @param mimeType
 *            {@code image/jpeg} or {@code image/png}
 * @param width
 *            pixels
 * @param height
 *            pixels
 * @param passThrough
 *            whether {@code bytes} are the embedded JPEG, unchanged
 */
public record ExtractedImage(String imageId, int page, byte[] bytes, String mimeType, int width, int height,
        boolean passThrough) {

    public ExtractedImage {
        Objects.requireNonNull(imageId, "imageId");
        Objects.requireNonNull(bytes, "bytes");
        Objects.requireNonNull(mimeType, "mimeType");
    }

    @Override
    public String toString() {
        return "ExtractedImage[" + imageId + ", page " + page + ", " + mimeType + ", " + width + "x" + height + ", "
                + bytes.length + " bytes]";
    }
}
