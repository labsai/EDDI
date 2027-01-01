/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import java.util.Arrays;
import java.util.List;

/**
 * A kind of media a knowledge base can index, by the names {@code multimodal}
 * and {@code settings.media} use.
 *
 * <p>
 * All four are named so that a configuration written for a later release reads
 * the same way; only the ones whose segmenter exists are
 * {@linkplain #available() available}, and {@code validate()} refuses the
 * others by name rather than accepting a setting nothing reads.
 */
public enum MediaModality {

    /** One segment per image; its companion text is a caption. */
    IMAGE("image", "caption", true),
    /** One segment per PDF page; its companion text is OCR or the text layer. */
    PDF_PAGE("pdfPage", "ocr", false),
    /** A time window of an audio file; its companion text is a transcript. */
    AUDIO("audio", "transcript", false),
    /** A time window of a video; its companion text is a transcript. */
    VIDEO("video", "transcript", false);

    private final String id;
    private final String companionKind;
    private final boolean available;

    MediaModality(String id, String companionKind, boolean available) {
        this.id = id;
        this.companionKind = companionKind;
        this.available = available;
    }

    @JsonValue
    public String id() {
        return id;
    }

    /**
     * The {@code modality} metadata value of this modality's text entry:
     * {@code caption}, {@code ocr} or {@code transcript}.
     */
    public String companionKind() {
        return companionKind;
    }

    /** Whether this release can segment and embed this modality. */
    public boolean available() {
        return available;
    }

    /** The modalities this release reads. */
    public static List<MediaModality> availableModalities() {
        return Arrays.stream(values()).filter(MediaModality::available).toList();
    }

    /**
     * @throws IllegalArgumentException
     *             naming the accepted values
     */
    @JsonCreator
    public static MediaModality fromId(String id) {
        if (id != null) {
            for (MediaModality modality : values()) {
                if (modality.id.equalsIgnoreCase(id.trim())) {
                    return modality;
                }
            }
        }
        throw new IllegalArgumentException("Unknown media modality '" + id + "' (known: image, pdfPage, audio, video)");
    }
}
