/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.connector;

import java.util.Map;
import java.util.Objects;

/**
 * One document that discovery found, and what is to be done with it.
 *
 * @param documentId
 *            stable across renames and moves — what the document's state and
 *            chunks are keyed by
 * @param versionToken
 *            the provider's version of the document (a revision id, a content
 *            hash) when it knows one without downloading. When present and
 *            equal to the stored one, the document is unchanged and is not
 *            fetched. Null when only the content can tell
 * @param action
 *            what happened to the document
 * @param partitionId
 *            the {@link Partition} it was found in
 * @param hints
 *            connector-private values discovery already learned and fetch will
 *            need (a file name, a MIME type, a download link). The framework
 *            never reads them
 * @param prefetched
 *            the document itself, when discovering it meant reading it — a
 *            crawl. Null otherwise, and the framework calls
 *            {@link SourceConnector#fetch}
 * @param citation
 *            the title and citation URL the fetched document will carry, when
 *            discovery already knows them — exactly as {@code fetch} will put
 *            them under {@link SourceMetadataKeys#TITLE} and
 *            {@link SourceMetadataKeys#CITATION_URL}. Lets the framework notice
 *            a rename of a document whose version token says it is unchanged,
 *            and update its chunks' citation without fetching or embedding it.
 *            Null when only the fetch can tell
 */
public record WorkItem(String documentId, String versionToken, Action action, String partitionId,
        Map<String, String> hints, SourceDocument prefetched, Citation citation) {

    /**
     * What a document is cited as: the title and URL stored on each of its chunks,
     * and — for a source with folders — the chain of folder ids above it
     * ({@link SourceMetadataKeys#FOLDER_IDS}). Any may be null.
     */
    public record Citation(String title, String url, String folderIds) {

        /** A citation without a folder chain. */
        public Citation(String title, String url) {
            this(title, url, null);
        }

        /** The citation a document carries, read from its metadata. */
        public static Citation of(SourceDocument document) {
            Object folders = document.metadata() == null
                    ? null
                    : document.metadata().get(SourceMetadataKeys.FOLDER_IDS);
            return new Citation(document.title(), document.citationUrl(), folders == null ? null : folders.toString());
        }
    }

    /** A work item whose citation discovery does not know. */
    public WorkItem(String documentId, String versionToken, Action action, String partitionId,
            Map<String, String> hints, SourceDocument prefetched) {
        this(documentId, versionToken, action, partitionId, hints, prefetched, null);
    }

    /** What discovery learned about a document. */
    /**
     * The hint a connector sets on a media file's item — the modality id
     * ({@code image}). The framework keys a media document's version under its
     * media settings ({@code versionToken|media:<signature>}), and must know at the
     * listing, before the fetch, that an item is media.
     */
    public static final String HINT_MEDIA = "eddi.media";

    /**
     * The hint with a media file's stored size in bytes, where the listing knows
     * it.
     */
    public static final String HINT_MEDIA_BYTES = "eddi.media.bytes";

    public enum Action {
        /** New or possibly changed: ingest it unless its version says otherwise. */
        UPSERT,
        /**
         * The provider confirmed, without sending it, that the stored version is
         * current (an HTTP 304 against {@link DiscoveryContext#knownVersion}).
         */
        UNCHANGED,
        /** Explicitly removed at the source (a change feed's deletion record). */
        DELETE
    }

    public WorkItem {
        Objects.requireNonNull(documentId, "documentId");
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(partitionId, "partitionId");
        hints = hints == null ? Map.of() : Map.copyOf(hints);
        if (prefetched != null && action != Action.UPSERT) {
            throw new IllegalArgumentException("Only an UPSERT item can carry a document");
        }
        if (prefetched != null && !documentId.equals(prefetched.documentId())) {
            throw new IllegalArgumentException("A prefetched document must have the item's document id");
        }
    }

    /** A document to be fetched by {@link SourceConnector#fetch}. */
    public static WorkItem upsert(String documentId, String versionToken, Partition partition,
                                  Map<String, String> hints) {
        return upsert(documentId, versionToken, partition, hints, null);
    }

    /**
     * A document to be fetched, whose citation discovery already knows — see
     * {@link #citation()}.
     */
    public static WorkItem upsert(String documentId, String versionToken, Partition partition,
                                  Map<String, String> hints, Citation citation) {
        return new WorkItem(documentId, versionToken, Action.UPSERT, partition.id(), hints, null, citation);
    }

    /** A document discovery has already read. */
    public static WorkItem prefetched(SourceDocument document, Partition partition) {
        return new WorkItem(document.documentId(), document.versionToken(), Action.UPSERT, partition.id(), Map.of(),
                document);
    }

    /** A document the provider confirmed unchanged. */
    public static WorkItem unchanged(String documentId, Partition partition) {
        return new WorkItem(documentId, null, Action.UNCHANGED, partition.id(), Map.of(), null);
    }

    /**
     * A media file the source no longer reads — media was switched off, the file is
     * still there. Removed like a deleted document, except on a vector store that
     * cannot delete: its entries then stay retrievable, so its row is not retired.
     */
    public static WorkItem withdrawMedia(String documentId, Partition partition, String modality, String folderIds) {
        return new WorkItem(documentId, null, Action.DELETE, partition.id(), Map.of(HINT_MEDIA, modality), null,
                folderIds == null ? null : new Citation(null, null, folderIds));
    }

    /** A document removed at the source. */
    public static WorkItem delete(String documentId, Partition partition) {
        return new WorkItem(documentId, null, Action.DELETE, partition.id(), Map.of(), null);
    }
}
