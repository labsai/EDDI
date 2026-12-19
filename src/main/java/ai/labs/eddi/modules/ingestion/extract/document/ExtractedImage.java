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
 * @param origin
 *            where the pixels come from: embedded, or rendered
 * @param renderDpi
 *            the resolution a rendering was asked for; 0 for an embedded image
 */
public record ExtractedImage(String imageId, int page, byte[] bytes, String mimeType, int width, int height,
        boolean passThrough, ImageBlock.Origin origin, int renderDpi) {

    public ExtractedImage {
        Objects.requireNonNull(imageId, "imageId");
        Objects.requireNonNull(bytes, "bytes");
        Objects.requireNonNull(mimeType, "mimeType");
        Objects.requireNonNull(origin, "origin");
    }

    /** An embedded image. */
    public ExtractedImage(String imageId, int page, byte[] bytes, String mimeType, int width, int height, boolean passThrough) {
        this(imageId, page, bytes, mimeType, width, height, passThrough, ImageBlock.Origin.EMBEDDED, 0);
    }

    @Override
    public String toString() {
        return "ExtractedImage[" + imageId + ", " + origin + ", page " + page + ", " + mimeType + ", " + width + "x" + height + ", "
                + bytes.length + " bytes]";
    }
}
