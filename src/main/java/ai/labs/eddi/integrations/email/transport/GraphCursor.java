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
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The position of a Graph mail poll, as {@link MailboxCursor#position()}:
 * {@code g1|<mailbox>|<folderId>|<floor>|<settled>|<link>}, mailbox, folder and
 * link percent-encoded. The counters below travel as one more entry of
 * {@code settled}, {@code ~<listed>.<renewedAt>.<caughtUp>.<endedAt>}, which
 * matches no message key: a worker from before them reads the cursor and goes
 * on with the same link instead of starting over.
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
 * <li>{@code listed} is how many entries this chain has returned: Microsoft
 * caps a filtered delta at 5,000 messages, so a chain is replaced well before
 * that ({@link #renewed}). A cursor written before this count existed counts as
 * {@link #RENEW_AFTER}, because nobody counted.</li>
 * <li>{@code renewedAt}, for a chain that replaced another, is when it caught
 * up, and until then when it started (epoch seconds; 0: it replaced none).
 * Listing a long backlog again can take hours, and those do not count as its
 * age.</li>
 * <li>{@code caughtUp} is {@code listed} when this chain first reached the end,
 * -1 before. A new chain lists again what could not be moved; only entries
 * after that count as new mail ({@link #dueForRenewal}).</li>
 * <li>{@code endedAt} is when this chain was last at its end (epoch seconds; 0:
 * never). Everything that arrived until then was listed, so a new chain has to
 * reach back at least to it.</li>
 * </ul>
 */
record GraphCursor(String mailbox, String folderId, long floor, Set<String> settled, String link, int listed,
        long renewedAt, int caughtUp, long endedAt) {

    static final String VERSION = "g1";
    private static final String COUNTERS = "~";
    /** Microsoft: a delta with a filter "returns only up to 5,000 messages". */
    static final int CHAIN_CAP = 5_000;
    /** Entries after which a chain that has caught up is replaced by a new one. */
    static final int RENEW_AFTER = 2_500;
    /** New entries after which a long chain is replaced, however young it is. */
    static final int RENEW_STEP = 1_000;
    /** Without that many: the least time between two renewals. */
    static final Duration MIN_CHAIN_AGE = Duration.ofDays(1);
    /** The same for a chain that may have been cut short. */
    static final Duration MIN_CUT_CHAIN_AGE = Duration.ofHours(1);

    GraphCursor {
        settled = settled == null ? Set.of() : Set.copyOf(settled);
    }

    static GraphCursor start(String mailbox, String folderId, Instant floor) {
        return new GraphCursor(mailbox, folderId, floor.getEpochSecond(), Set.of(), null, 0, 0, -1, 0);
    }

    GraphCursor at(String nextLink, Set<String> nextSettled) {
        return new GraphCursor(mailbox, folderId, floor, nextSettled, nextLink, listed, renewedAt, caughtUp, endedAt);
    }

    /** This cursor after a page with that many entries. */
    GraphCursor counting(int entries) {
        return new GraphCursor(mailbox, folderId, floor, settled, link, listed + entries, renewedAt, caughtUp, endedAt);
    }

    /** This cursor at the end of its chain, reached {@code now}. */
    GraphCursor atEnd(Instant now) {
        boolean first = caughtUp < 0;
        return new GraphCursor(mailbox, folderId, floor, settled, link, listed, first && renewedAt != 0 ? now.getEpochSecond() : renewedAt,
                first ? listed : caughtUp, now.getEpochSecond());
    }

    /** Whether this chain reached the cap before it caught up. */
    boolean cutShort() {
        return caughtUp >= CHAIN_CAP;
    }

    /**
     * Whether this chain, which has caught up, is to be replaced by a new one. By
     * the new mail it listed, not by its length alone: with much mail that cannot
     * be moved, every new chain would be long enough to be replaced at once.
     */
    boolean dueForRenewal(Instant now) {
        long age = now.getEpochSecond() - renewedAt;
        return listed >= RENEW_AFTER && (listed - Math.max(0, caughtUp) >= RENEW_STEP || age >= MIN_CHAIN_AGE.toSeconds())
                || listed >= CHAIN_CAP && age >= MIN_CUT_CHAIN_AGE.toSeconds();
    }

    /** A new chain of the same folder, from {@code newFloor} on. */
    GraphCursor renewed(long newFloor, Instant now) {
        return new GraphCursor(mailbox, folderId, newFloor, Set.of(), null, 0, now.getEpochSecond(), -1, 0);
    }

    /** This cursor with a later start of its chain. */
    GraphCursor floored(long newFloor) {
        return new GraphCursor(mailbox, folderId, newFloor, settled, link, listed, renewedAt, caughtUp, endedAt);
    }

    /** The same chain from its start, after Graph stopped accepting its link. */
    GraphCursor restarted() {
        return new GraphCursor(mailbox, folderId, floor, Set.of(), null, 0, renewedAt, -1, 0);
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
        List<String> entries = new ArrayList<>(keys);
        entries.add(COUNTERS + listed + "." + renewedAt + "." + caughtUp + "." + endedAt);
        return String.join("|", VERSION, enc(mailbox), enc(folderId), Long.toString(floor), String.join(",", entries), enc(link));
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
            String link = dec(parts[5]);
            long floor = Long.parseLong(parts[3]);
            Optional<String> counters = keys.stream().filter(k -> k.startsWith(COUNTERS)).findFirst();
            if (counters.isEmpty()) {
                return Optional.of(new GraphCursor(mailbox, folderId, floor, keys, link, link == null ? 0 : RENEW_AFTER, 0, -1, 0));
            }
            keys.remove(counters.get());
            String[] counts = counters.get().substring(COUNTERS.length()).split("\\.", -1);
            if (counts.length != 4) {
                return Optional.empty();
            }
            return Optional.of(new GraphCursor(mailbox, folderId, floor, keys, link, Integer.parseInt(counts[0]),
                    Long.parseLong(counts[1]), Integer.parseInt(counts[2]), Long.parseLong(counts[3])));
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
