/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.media;

import ai.labs.eddi.configs.rag.model.MediaModality;
import ai.labs.eddi.engine.attachments.MimeValidator;

import java.util.Locale;
import java.util.Set;

/**
 * Which file types are media, and of which modality — from the bytes, never
 * from a name or a claimed type alone.
 */
public final class MediaTypes {

    /**
     * Images this release reads. PNG and JPEG are what the Gemini API embeds (plan
     * §16); GIF, BMP and TIFF are converted to PNG. Not WebP: the JDK has no
     * decoder for it, so it is refused where it is met — at the listing, at upload
     * — rather than downloaded and then failed.
     */
    public static final Set<String> IMAGE_MIMES = Set.of("image/png", "image/jpeg", "image/gif", "image/bmp",
            "image/tiff");

    /** What an image is sent to a provider as, without conversion. */
    static final Set<String> PROVIDER_IMAGE_MIMES = Set.of("image/png", "image/jpeg");

    private MediaTypes() {
    }

    /**
     * The modality of a MIME type, or null when it is not media this release reads.
     */
    public static MediaModality modalityOf(String mimeType) {
        if (mimeType == null) {
            return null;
        }
        String normalised = mimeType.toLowerCase(Locale.ROOT).trim();
        return IMAGE_MIMES.contains(normalised) ? MediaModality.IMAGE : null;
    }

    /**
     * The media type the content's signature says it is, or null when it is not
     * media this release reads.
     */
    public static String detect(byte[] content) {
        String detected = MimeValidator.detectMime(content);
        return modalityOf(detected) == null ? null : detected;
    }
}
