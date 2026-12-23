/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.transport;

import ai.labs.eddi.configs.channels.model.EmailChannelSettings;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;

/**
 * The position of a Graph mail poll, as {@link MailboxCursor#position()}:
 * {@code g1|<mailbox>|<folderId>|<floor>|<settled>|<link>}, each part
 * percent-encoded.
 * <ul>
 * <li>{@code mailbox} and {@code folderId} bind the cursor to what it was
 * written for: a cursor of another mailbox or folder is never continued.</li>
 * <li>{@code floor} is when the delta chain started (epoch seconds). A delta
 * chain starts with {@code receivedDateTime ge <floor>}, and a chain that can
 * no longer be continued starts again from the same floor, deduplicated by the
 * message ledger.</li>
 * <li>{@code link} is the Graph link to request next ({@code @odata.nextLink}
 * or {@code @odata.deltaLink}); empty before the first request.</li>
 * <li>{@code settled}: a page is settled in parts. When a poll stops inside a
 * page, the cursor keeps that page's link and a short key of every message of
 * the page already settled ({@link #key}); the next poll lists the page again
 * and skips exactly those. Not a position in the page: a page Graph lists again
 * in another order or with other messages loses nothing. Empty when nothing of
 * the page is settled.</li>
 * </ul>
 */
record GraphCursor(String mailbox, String folderId, long floor, Set<String> settled, String link) {

    static final String VERSION = "g1";

    GraphCursor {
        settled = settled == null ? Set.of() : Set.copyOf(settled);
    }

    static GraphCursor start(String mailbox, String folderId, Instant floor) {
        return new GraphCursor(mailbox, folderId, floor.getEpochSecond(), Set.of(), null);
    }

    GraphCursor at(String nextLink, Set<String> nextSettled) {
        return new GraphCursor(mailbox, folderId, floor, nextSettled, nextLink);
    }

    /**
     * A short, fixed-length key of a message id (the first 12 bytes of its SHA-256,
     * hex): an immutable id is about 150 characters, a page of keys has to fit the
     * cursor.
     */
    static String key(String messageId) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(messageId.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * As a mailbox cursor. A position over the length limit drops {@code settled}
     * (the page is then listed again in full, deduplicated by the ledger); a link
     * alone over it cannot be kept and fails.
     */
    MailboxCursor toMailboxCursor() throws MailboxException {
        String position = position(settled);
        if (position.length() > MailboxCursor.MAX_POSITION_LENGTH && !settled.isEmpty()) {
            position = position(Set.of());
        }
        if (position.length() > MailboxCursor.MAX_POSITION_LENGTH) {
            // Not seen with real delta links (a few hundred characters); named rather than
            // an
            // IllegalArgumentException, so the poll's failure says why.
            throw new MailboxException(MailboxException.Category.CONNECTION,
                    "Graph returned a delta link longer than " + MailboxCursor.MAX_POSITION_LENGTH + " characters, which cannot be stored.", null);
        }
        return new MailboxCursor(EmailChannelSettings.TRANSPORT_GRAPH, position);
    }

    private String position(Set<String> keys) {
        return String.join("|", VERSION, enc(mailbox), enc(folderId), Long.toString(floor), String.join(",", keys), enc(link));
    }

    /** Reads a cursor this transport wrote; empty for anything else. */
    static Optional<GraphCursor> parse(MailboxCursor cursor) {
        if (cursor == null || !cursor.belongsTo(EmailChannelSettings.TRANSPORT_GRAPH)) {
            return Optional.empty();
        }
        String[] parts = cursor.position().split("\\|", -1);
        if (parts.length != 6 || !VERSION.equals(parts[0])) {
            return Optional.empty();
        }
        try {
            String mailbox = dec(parts[1]);
            String folderId = dec(parts[2]);
            if (mailbox == null || folderId == null) {
                return Optional.empty();
            }
            Set<String> keys = new LinkedHashSet<>();
            if (!parts[4].isEmpty()) {
                keys.addAll(Arrays.asList(parts[4].split(",")));
            }
            return Optional.of(new GraphCursor(mailbox, folderId, Long.parseLong(parts[3]), keys, dec(parts[5])));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private static String enc(String value) {
        return value == null ? "" : URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String dec(String value) {
        return value.isEmpty() ? null : URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    @Override
    public String toString() {
        return "GraphCursor[" + folderId + (settled.isEmpty() ? "" : ", " + settled.size() + " settled in page") + "]";
    }
}
