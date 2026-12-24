/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.modules.ingestion.IngestionWorkQueue.WorkClaim;
import ai.labs.eddi.modules.ingestion.connector.WorkItem;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What a queued row carries so the drain can rebuild the {@link WorkItem}
 * discovery listed: the partition, the connector's hints and the citation — the
 * folder chain included, which the retrieval-time scope filter reads off every
 * chunk.
 *
 * <p>
 * The document id and the version token are columns of their own, so they are
 * not repeated here. Hints are connector-private; the framework stores them and
 * hands them back unread.
 */
final class WorkPayloads {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String PARTITION = "p";
    private static final String HINTS = "h";
    private static final String TITLE = "t";
    private static final String URL = "u";
    private static final String FOLDERS = "f";
    /** Absent for an upsert, which is every row written before deletions queued. */
    private static final String ACTION = "a";
    private static final String DELETE = "delete";

    private WorkPayloads() {
    }

    /**
     * The payload of an item, or null when it cannot be queued: it carries a
     * prefetched document, or its payload would exceed
     * {@link IngestionWorkQueue#MAX_PAYLOAD_LENGTH}. Such an item is processed
     * where it was found, as before the work table.
     */
    static String encode(WorkItem item) {
        if (item.prefetched() != null || item.action() == WorkItem.Action.UNCHANGED) {
            return null;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(PARTITION, item.partitionId());
        if (item.action() == WorkItem.Action.DELETE) {
            // Nothing to fetch: the partition and the action are all the drain needs, and
            // the media hint when the file was withdrawn rather than deleted.
            payload.put(ACTION, DELETE);
            if (!item.hints().isEmpty()) {
                payload.put(HINTS, item.hints());
            }
            return write(payload);
        }
        if (!item.hints().isEmpty()) {
            payload.put(HINTS, item.hints());
        }
        if (item.citation() != null) {
            putIfPresent(payload, TITLE, item.citation().title());
            putIfPresent(payload, URL, item.citation().url());
            putIfPresent(payload, FOLDERS, item.citation().folderIds());
        }
        return write(payload);
    }

    private static String write(Map<String, Object> payload) {
        try {
            String encoded = JSON.writeValueAsString(payload);
            return encoded.length() <= IngestionWorkQueue.MAX_PAYLOAD_LENGTH ? encoded : null;
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    /**
     * The work item a claim stands for, or null when its payload cannot be read — a
     * row written by a build whose payload this one does not understand.
     */
    static WorkItem decode(WorkClaim claim) {
        if (claim.payload() == null) {
            return null;
        }
        Map<String, Object> payload;
        try {
            payload = JSON.readValue(claim.payload(), new TypeReference<>() {
            });
        } catch (JsonProcessingException e) {
            return null;
        }
        Object partition = payload.get(PARTITION);
        if (!(partition instanceof String partitionId)) {
            return null;
        }
        Object action = payload.get(ACTION);
        if (action != null && !DELETE.equals(action)) {
            // An action this build does not know: not something to guess at.
            return null;
        }
        Map<String, String> hints = new LinkedHashMap<>();
        if (payload.get(HINTS) instanceof Map<?, ?> stored) {
            for (Map.Entry<?, ?> entry : stored.entrySet()) {
                if (entry.getKey() instanceof String key && entry.getValue() instanceof String value) {
                    hints.put(key, value);
                }
            }
        }
        if (action != null) {
            return new WorkItem(claim.documentId(), null, WorkItem.Action.DELETE, partitionId, hints, null);
        }
        String title = text(payload, TITLE);
        String url = text(payload, URL);
        String folders = text(payload, FOLDERS);
        WorkItem.Citation citation = title == null && url == null && folders == null
                ? null
                : new WorkItem.Citation(title, url, folders);
        return new WorkItem(claim.documentId(), itemToken(claim.versionToken()), WorkItem.Action.UPSERT, partitionId,
                hints,
                null, citation);
    }

    /** Separates the parts of a stored work token. */
    private static final char SEPARATOR = '\u001f';

    /**
     * The token the work table stores for an item: its own version token, then the
     * source's validator (a Google-native file has no token, only a validator) and
     * the segment limit it was queued under. Two requests are the same work only
     * when all three match, so an edited native file, or a document settled as too
     * large for a limit that was since raised, is queued again.
     */
    static String storedToken(WorkItem item, String validatorHint, int segmentLimit) {
        String validator = item.hints() == null ? null : item.hints().get(validatorHint);
        return (item.versionToken() == null ? "" : item.versionToken()) + SEPARATOR + (validator == null ? "" : validator)
                + SEPARATOR + segmentLimit;
    }

    /**
     * As {@link #storedToken(WorkItem, String, int)}, with the key the item is
     * compared under when that is not its bare version (a media file's version
     * combined with the settings that shape its entries): a change to those
     * settings queues the file again. It is kept as a further part, so
     * {@link #itemToken} still returns the bare version a drained item is rebuilt
     * with.
     */
    static String storedToken(WorkItem item, String comparedKey, String validatorHint, int segmentLimit) {
        String base = storedToken(item, validatorHint, segmentLimit);
        return comparedKey == null || comparedKey.equals(item.versionToken()) ? base : base + SEPARATOR + comparedKey;
    }

    /**
     * Whether a stored token carries a compared key: the work was queued as a media
     * file, under the settings that key stands for.
     */
    static boolean hasComparedKey(String stored) {
        return stored != null && stored.chars().filter(c -> c == SEPARATOR).count() > 2;
    }

    /**
     * The item's own version token out of a stored one; rows from before the parts
     * were added hold it whole.
     */
    static String itemToken(String stored) {
        if (stored == null) {
            return null;
        }
        int separator = stored.indexOf(SEPARATOR);
        if (separator < 0) {
            return stored;
        }
        return separator == 0 ? null : stored.substring(0, separator);
    }

    private static void putIfPresent(Map<String, Object> payload, String key, String value) {
        if (value != null) {
            payload.put(key, value);
        }
    }

    private static String text(Map<String, Object> payload, String key) {
        return payload.get(key) instanceof String value ? value : null;
    }
}
