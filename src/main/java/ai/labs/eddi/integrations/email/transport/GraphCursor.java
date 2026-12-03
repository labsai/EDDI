/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.transport;

import ai.labs.eddi.configs.channels.model.EmailChannelSettings;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;

/**
 * The position of a Graph mail poll, as {@link MailboxCursor#position()}:
 * {@code g1|<mailbox>|<folderId>|<floor>|<afterId>|<link>}, each part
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
 * <li>{@code afterId}: a page is settled in parts. When a poll stops inside a
 * page, the cursor keeps that page's link and the id of the last settled
 * message, and the next poll skips the page's messages up to it. Empty when
 * nothing of the page is settled.</li>
 * </ul>
 */
record GraphCursor(String mailbox, String folderId, long floor, String afterId, String link) {

    static final String VERSION = "g1";

    static GraphCursor start(String mailbox, String folderId, Instant floor) {
        return new GraphCursor(mailbox, folderId, floor.getEpochSecond(), null, null);
    }

    GraphCursor at(String nextLink, String nextAfterId) {
        return new GraphCursor(mailbox, folderId, floor, nextAfterId, nextLink);
    }

    /**
     * As a mailbox cursor. A position over the length limit drops {@code afterId}
     * (the page is then listed again, deduplicated by the ledger); a link alone
     * over it cannot be kept and fails.
     */
    MailboxCursor toMailboxCursor() {
        String position = position(afterId);
        if (position.length() > MailboxCursor.MAX_POSITION_LENGTH && afterId != null) {
            position = position(null);
        }
        return new MailboxCursor(EmailChannelSettings.TRANSPORT_GRAPH, position);
    }

    private String position(String after) {
        return String.join("|", VERSION, enc(mailbox), enc(folderId), Long.toString(floor), enc(after), enc(link));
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
            return Optional.of(new GraphCursor(mailbox, folderId, Long.parseLong(parts[3]), dec(parts[4]), dec(parts[5])));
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
        return "GraphCursor[" + folderId + (afterId != null ? ", mid-page" : "") + "]";
    }
}
