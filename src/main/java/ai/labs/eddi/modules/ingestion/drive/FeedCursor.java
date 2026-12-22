/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.drive;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * What a Google Drive source keeps as its change-feed cursor: the
 * {@code changes.list} page token, and what that token was read under.
 *
 * <p>
 * The framework stores it as one opaque string ({@code DiscoveryContext}); only
 * this connector reads it. A cursor for another drive is not used. One taken
 * under another scope or other file filters is read on under the new ones, then
 * the source is listed in full: the feed cannot report the files a wider scope
 * or a looser filter now admits, nor those a narrower one now refuses.
 *
 * @param token
 *            the page token the next {@code changes.list} starts from
 * @param driveId
 *            the Shared Drive it belongs to
 * @param scopeSignature
 *            {@link DriveScope#signature()} of the scope it was taken under
 * @param listedAt
 *            when the last complete listing of this scope started; null when
 *            none has completed since the cursor was taken
 * @param relistOwed
 *            a full listing is still owed — the last one did not complete, or
 *            the feed reported something only a listing can settle
 * @param filterSignature
 *            the file filters (formats, name patterns, size limit) it was taken
 *            under; null on a cursor written before they were recorded
 * @param roots
 *            the folder ids the scope read, for the deletions a later scope
 *            change makes
 * @param excluded
 *            the folder ids the scope excluded
 * @param shortcutTargets
 *            the folders the last listing reached through a shortcut
 * @param shortcutsOverflow
 *            more shortcut targets than are kept: every change is settled by a
 *            listing
 */
record FeedCursor(String token, String driveId, String scopeSignature, Instant listedAt, boolean relistOwed,
        String filterSignature, List<String> roots, List<String> excluded, List<String> shortcutTargets,
        boolean shortcutsOverflow) {

    /** The stored form's version; a cursor of any other is not used. */
    static final int VERSION = 1;

    /** The longest page token kept; Drive's are far shorter. */
    static final int MAX_TOKEN_LENGTH = 2048;

    /** Shortcut targets kept at most; beyond it the feed lists on every run. */
    static final int MAX_SHORTCUT_TARGETS = 100;

    private static final ObjectMapper JSON = new ObjectMapper();

    FeedCursor {
        roots = roots == null ? List.of() : List.copyOf(roots);
        excluded = excluded == null ? List.of() : List.copyOf(excluded);
        if (shortcutTargets != null && shortcutTargets.size() > MAX_SHORTCUT_TARGETS) {
            shortcutTargets = List.of();
            shortcutsOverflow = true;
        }
        shortcutTargets = shortcutTargets == null ? List.of() : List.copyOf(shortcutTargets);
    }

    /**
     * Reads a stored cursor, or null when there is none or it cannot be read — an
     * unreadable cursor lists in full, which is the safe direction.
     */
    static FeedCursor parse(String stored) {
        if (stored == null || stored.isBlank()) {
            return null;
        }
        try {
            JsonNode node = JSON.readTree(stored);
            if (node == null || node.path("v").asInt(0) != VERSION) {
                return null;
            }
            String token = node.path("t").asText(null);
            String drive = node.path("d").asText(null);
            String scope = node.path("s").asText(null);
            if (token == null || token.isBlank() || token.length() > MAX_TOKEN_LENGTH || drive == null
                    || scope == null) {
                return null;
            }
            Instant listedAt = node.path("l").isNumber() ? Instant.ofEpochMilli(node.path("l").asLong()) : null;
            return new FeedCursor(token, drive, scope, listedAt, node.path("r").asBoolean(false),
                    node.path("h").asText(null), ids(node.path("ro")), ids(node.path("ex")), ids(node.path("sc")),
                    node.path("so").asBoolean(false));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static List<String> ids(JsonNode node) {
        List<String> ids = new ArrayList<>();
        if (node.isArray()) {
            node.forEach(id -> {
                if (id.isTextual()) {
                    ids.add(id.asText());
                }
            });
        }
        return ids;
    }

    /** The stored form. */
    String serialize() {
        ObjectNode node = JSON.createObjectNode();
        node.put("v", VERSION);
        node.put("t", token);
        node.put("d", driveId);
        node.put("s", scopeSignature);
        if (listedAt != null) {
            node.put("l", listedAt.toEpochMilli());
        }
        node.put("r", relistOwed);
        if (filterSignature != null) {
            node.put("h", filterSignature);
        }
        array(node, "ro", roots);
        array(node, "ex", excluded);
        array(node, "sc", shortcutTargets);
        if (shortcutsOverflow) {
            node.put("so", true);
        }
        return node.toString();
    }

    private static void array(ObjectNode node, String field, Collection<String> ids) {
        if (!ids.isEmpty()) {
            ArrayNode array = node.putArray(field);
            ids.forEach(array::add);
        }
    }

    /**
     * Whether a full listing is due: owed, never completed, or older than allowed.
     */
    boolean listingDue(Instant now, int relistEveryDays) {
        return relistOwed || shortcutsOverflow || listedAt == null
                || !listedAt.plus(Duration.ofDays(relistEveryDays)).isAfter(now);
    }

    /** The same cursor with these shortcut targets. */
    FeedCursor knowing(Collection<String> targets) {
        return new FeedCursor(token, driveId, scopeSignature, listedAt, relistOwed, filterSignature, roots, excluded,
                List.copyOf(targets), shortcutsOverflow);
    }

    /** The same cursor at another token, a listing owed or not. */
    FeedCursor at(String nextToken, boolean owed) {
        return new FeedCursor(nextToken, driveId, scopeSignature, listedAt, owed, filterSignature, roots, excluded,
                shortcutTargets, shortcutsOverflow);
    }
}
