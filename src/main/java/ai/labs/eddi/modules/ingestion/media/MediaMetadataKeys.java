/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.media;

import ai.labs.eddi.configs.rag.model.MediaModality;
import dev.langchain4j.data.document.Metadata;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The metadata a media segment's store entries carry, on top of every chunk's
 * own ({@code documentId}, {@code sourceKey}, {@code runId}, {@code kbId},
 * {@code folderIds}, …).
 */
public final class MediaMetadataKeys {

    /**
     * What the entry's vector is of: a modality id ({@code image}) for the native
     * entry, or the companion kind ({@code caption}, {@code ocr},
     * {@code transcript}) for the text entry. Absent on a text chunk.
     */
    public static final String MODALITY = "modality";

    /** The type of the media as it was sent to the provider. */
    public static final String MIME_TYPE = "mimeType";

    /**
     * {@code documentId#locator} — shared by both entries of one segment, and what
     * retrieval groups on so the segment is returned once.
     */
    public static final String MEDIA_SEGMENT_ID = "mediaSegmentId";

    /** The chat model that wrote the companion text; absent when none did. */
    public static final String COMPANION_MODEL = "companionModel";

    /** Reserved for audio and video (M3, M4). */
    public static final String MEDIA_START_MS = "mediaStartMs";
    public static final String MEDIA_END_MS = "mediaEndMs";

    /** Reserved for PDF pages (M2). */
    public static final String PAGE = "page";

    /** The {@link #MODALITY} values of native media entries. */
    public static final Set<String> NATIVE_MODALITIES = Arrays.stream(MediaModality.values())
            .map(MediaModality::id)
            .collect(Collectors.toUnmodifiableSet());

    private MediaMetadataKeys() {
    }

    /** Whether an entry holds a native media vector rather than text. */
    public static boolean isNativeMediaEntry(Metadata metadata) {
        if (metadata == null) {
            return false;
        }
        String modality = metadata.getString(MODALITY);
        return modality != null && NATIVE_MODALITIES.contains(modality);
    }

    /** The entry's segment id, or null for a text chunk. */
    public static String segmentIdOf(Metadata metadata) {
        return metadata == null ? null : metadata.getString(MEDIA_SEGMENT_ID);
    }
}
