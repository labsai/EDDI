/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.ledger;

import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Direction;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Kind;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerEntry;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.RecipientRole;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.ReplyRecipient;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.State;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The behaviour both ledger stores must share, run against a real database by
 * {@link MongoEmailMessageLedgerIT} and {@link PostgresEmailMessageLedgerIT}:
 * the persistence boundary is where exactly-once is decided, so it is tested
 * there and not against a mock.
 */
interface EmailMessageLedgerContract {

    /**
     * Every field a row may store — and no body, subject or MIME.
     * {@code claimedmessageid} is a syntax-checked Message-ID, {@code notice} a
     * fixed code with the name of a configured role.
     */
    Set<String> ALLOWED_FIELDS = Set.of("id", "integrationid", "kind", "direction", "messageid", "conversationid", "sourceref",
            "idempotencykey", "recipient", "state", "attempts", "nextattemptat", "claimtoken", "providerid", "lasterror", "createdat",
            "updatedat", "expiresat", "threadkey", "approvalstate", "contenthash", "signed", "authverdict", "review", "reviewstate", "heldat",
            "requester", "submittedat", "claimedmessageid", "notice");

    IEmailMessageLedger ledger();

    /** Empties the store between tests. */
    void clear() throws Exception;

    /**
     * The field (column) names the store actually holds, lower-cased with
     * underscores removed.
     */
    Set<String> storedFieldNames() throws Exception;

    @BeforeEach
    default void reset() throws Exception {
        clear();
    }

    Instant NOW = Instant.now().truncatedTo(ChronoUnit.MILLIS);

    static LedgerEntry entry(String idempotencyKey, Instant nextAttemptAt, String recipient) {
        return new LedgerEntry(UUID.randomUUID().toString(), IEmailMessageLedger.SYSTEM_INTEGRATION, Kind.NOTIFY, Direction.OUT,
                "<eddi." + UUID.randomUUID() + "@example.com>", "conv-1", "pause-1", idempotencyKey, recipient, State.PENDING, 0, nextAttemptAt, null,
                null, null, NOW, NOW, NOW.plus(Duration.ofDays(30)));
    }

    @Test
    @DisplayName("whether an OUT row left S/MIME-signed is stored with its completion and read back (v3 C2)")
    default void signedFlag() {
        assertTrue(ledger().insertIfAbsent(entry("signed-1", NOW, "a@example.com")));
        assertTrue(ledger().insertIfAbsent(entry("signed-2", NOW, "b@example.com")));
        for (LedgerEntry row : ledger().claimDue(Kind.NOTIFY, NOW, NOW.plusSeconds(60), 10)) {
            boolean signed = "signed-1".equals(row.idempotencyKey());
            assertTrue(ledger().complete(row.id(), row.claimToken(), State.SENT, "250 ok", null, signed, NOW));
        }
        assertEquals(Boolean.TRUE, ledger().findByIdempotencyKey("signed-1").orElseThrow().signed());
        assertEquals(Boolean.FALSE, ledger().findByIdempotencyKey("signed-2").orElseThrow().signed());

        assertTrue(ledger().insertIfAbsent(entry("signed-3", NOW, "c@example.com")));
        assertNull(ledger().findByIdempotencyKey("signed-3").orElseThrow().signed(), "not known until sent");
    }

    @Test
    @DisplayName("a held row waits without spending an attempt, and is claimable again when its hold ends (v3 C2)")
    default void holdKeepsAttempts() {
        assertTrue(ledger().insertIfAbsent(entry("held-1", NOW, "a@example.com")));
        LedgerEntry claimed = ledger().claimDue(Kind.NOTIFY, NOW, NOW.plusSeconds(60), 10).get(0);
        assertEquals(1, claimed.attempts());
        assertTrue(ledger().hold(claimed.id(), claimed.claimToken(), NOW.plusSeconds(3600), "smime_unavailable: expired", NOW));
        LedgerEntry held = ledger().findById(claimed.id()).orElseThrow();
        assertEquals(State.PENDING, held.state());
        assertEquals(0, held.attempts());
        assertEquals("smime_unavailable: expired", held.lastError());
        assertTrue(ledger().claimDue(Kind.NOTIFY, NOW.plusSeconds(60), NOW.plusSeconds(120), 10).isEmpty(), "held for an hour");
        assertEquals(1, ledger().claimDue(Kind.NOTIFY, NOW.plusSeconds(3601), NOW.plusSeconds(3700), 10).size());
        assertFalse(ledger().hold(claimed.id(), "stale-token", NOW.plusSeconds(10), "x", NOW), "only the claim holds");
    }

    @Test
    @DisplayName("beginning a send renews the claim's lease and keeps its note until an outcome replaces it; a lost claim cannot begin")
    default void beginSend() {
        assertTrue(ledger().insertIfAbsent(entry("begin-1", NOW, "a@example.com")));
        LedgerEntry claimed = ledger().claimDue(Kind.NOTIFY, NOW, NOW.plusSeconds(60), 10).get(0);
        assertTrue(ledger().beginSend(claimed.id(), claimed.claimToken(), NOW.plusSeconds(300), "OUTCOME_UNKNOWN: in flight", NOW));
        LedgerEntry sending = ledger().findById(claimed.id()).orElseThrow();
        assertEquals(State.PENDING, sending.state());
        assertEquals(claimed.claimToken(), sending.claimToken());
        assertEquals(claimed.attempts(), sending.attempts());
        assertEquals("OUTCOME_UNKNOWN: in flight", sending.lastError());
        assertTrue(ledger().claimDue(Kind.NOTIFY, NOW.plusSeconds(61), NOW.plusSeconds(120), 10).isEmpty(), "the lease was renewed");
        LedgerEntry later = ledger().claimDue(Kind.NOTIFY, NOW.plusSeconds(301), NOW.plusSeconds(400), 10).get(0);
        assertEquals("OUTCOME_UNKNOWN: in flight", later.lastError(), "the next claim sees that a send was begun");
        assertFalse(ledger().beginSend(claimed.id(), claimed.claimToken(), NOW.plusSeconds(900), "x", NOW), "the claim was taken over");
        assertTrue(ledger().complete(later.id(), later.claimToken(), State.SENT, "250 ok", null, NOW));
        assertNull(ledger().findById(claimed.id()).orElseThrow().lastError());
    }

    @Test
    @DisplayName("a self-test slot row — terminal, no recipient, no next attempt — is a claim: its key is taken once")
    default void selfTestSlotRow() {
        LedgerEntry slot = new LedgerEntry(UUID.randomUUID().toString(), "integration-1", Kind.SELF_TEST, Direction.OUT,
                "<self-test-slot.1.0@eddi.invalid>", null, "slot", "self-test-slot:integration-1:1:0", null, State.DONE, 0, null, null, null, null,
                NOW, NOW, NOW.plus(Duration.ofHours(2)));
        assertTrue(ledger().insertIfAbsent(slot));
        LedgerEntry again = new LedgerEntry(UUID.randomUUID().toString(), "integration-1", Kind.SELF_TEST, Direction.OUT,
                "<self-test-slot.1.0.b@eddi.invalid>", null, "slot", "self-test-slot:integration-1:1:0", null, State.DONE, 0, null, null, null,
                null, NOW, NOW, NOW.plus(Duration.ofHours(2)));
        assertFalse(ledger().insertIfAbsent(again), "the slot is taken");
        LedgerEntry stored = ledger().findByIdempotencyKey("self-test-slot:integration-1:1:0").orElseThrow();
        assertNull(stored.recipient());
        assertEquals(State.DONE, stored.state());
        assertEquals(0, ledger().countPending(), "a slot is not pending");
    }

    /** Overwrites the stored kind of one row, as another version would write it. */
    void storeKind(String id, String kind) throws Exception;

    @Test
    @DisplayName("a row of a kind this version does not know reads as UNKNOWN; no worker picks it up and none is written")
    default void unknownKind() throws Exception {
        LedgerEntry row = entry("key-future", NOW.minusSeconds(5), "a@example.com");
        assertTrue(ledger().insertIfAbsent(row));
        storeKind(row.id(), "FUTURE_KIND");

        assertEquals(Kind.UNKNOWN, ledger().findById(row.id()).orElseThrow().kind());
        assertEquals(Kind.UNKNOWN, ledger().findOutboundByMessageId(row.messageId()).orElseThrow().kind());
        assertEquals(1, ledger().findByRecipient("a@example.com").size(), "a GDPR export reads it");
        assertEquals(1, ledger().findByIntegration(row.integrationId(), IEmailMessageLedger.LedgerQuery.all(10)).rows().size(), "the mail log");
        for (Kind kind : EnumSet.complementOf(EnumSet.of(Kind.UNKNOWN))) {
            assertTrue(ledger().findDue(kind, State.PENDING, NOW, 10).isEmpty(), kind.name());
            assertTrue(ledger().claimDue(kind, NOW, NOW.plusSeconds(60), 10).isEmpty(), kind.name());
        }
        LedgerEntry read = ledger().findById(row.id()).orElseThrow();
        assertEquals(1, ledger().deleteByRecipient("a@example.com"), "an erasure removes it");
        assertThrows(IllegalArgumentException.class, () -> ledger().insertIfAbsent(read));
    }

    @Test
    @DisplayName("a second row with the same idempotency key, or the same message id, is refused")
    default void uniqueKeys() {
        LedgerEntry first = entry("key-1", NOW, "a@example.com");
        assertTrue(ledger().insertIfAbsent(first));
        assertFalse(ledger().insertIfAbsent(entry("key-1", NOW, "a@example.com")), "same idempotency key");
        LedgerEntry sameMessage = new LedgerEntry(UUID.randomUUID().toString(), first.integrationId(), Kind.NOTIFY, Direction.OUT, first.messageId(),
                "conv-2", "pause-2", "key-2", "b@example.com", State.PENDING, 0, NOW, null, null, null, NOW, NOW, NOW.plus(Duration.ofDays(1)));
        assertFalse(ledger().insertIfAbsent(sameMessage), "same (integration, direction, messageId)");
        assertEquals(1, ledger().countPending());
        assertEquals("a@example.com", ledger().findByIdempotencyKey("key-1").orElseThrow().recipient());
    }

    @Test
    @DisplayName("of many concurrent inserts of one notification, exactly one wins")
    default void concurrentInsert() throws Exception {
        int writers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < writers; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return ledger().insertIfAbsent(entry("contended", NOW, "a@example.com"));
                }));
            }
            start.countDown();
            int winners = 0;
            for (Future<Boolean> result : results) {
                winners += result.get() ? 1 : 0;
            }
            assertEquals(1, winners);
            assertEquals(1, ledger().countPending());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("two sweepers claiming at once never claim the same row")
    default void claimIsExclusive() throws Exception {
        for (int i = 0; i < 20; i++) {
            ledger().insertIfAbsent(entry("due-" + i, NOW.minusSeconds(5), "a@example.com"));
        }
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Callable<List<LedgerEntry>> pod = () -> {
                start.await();
                List<LedgerEntry> all = new ArrayList<>();
                List<LedgerEntry> batch;
                while (!(batch = ledger().claimDue(Kind.NOTIFY, NOW, NOW.plusSeconds(60), 3)).isEmpty()) {
                    all.addAll(batch);
                }
                return all;
            };
            Future<List<LedgerEntry>> a = pool.submit(pod);
            Future<List<LedgerEntry>> b = pool.submit(pod);
            start.countDown();
            Set<String> idsA = ids(a.get());
            Set<String> idsB = ids(b.get());
            Set<String> overlap = new HashSet<>(idsA);
            overlap.retainAll(idsB);
            assertTrue(overlap.isEmpty(), "claimed by both: " + overlap);
            assertEquals(20, idsA.size() + idsB.size());
            for (LedgerEntry claimed : a.get()) {
                assertEquals(1, claimed.attempts());
                assertEquals(NOW.plusSeconds(60), claimed.nextAttemptAt());
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static Set<String> ids(List<LedgerEntry> entries) {
        Set<String> ids = new HashSet<>();
        for (LedgerEntry entry : entries) {
            ids.add(entry.id());
        }
        return ids;
    }

    /**
     * o31-1: HitlEmailNotifier writes a placeholder row (recipient "*") when a
     * pause cannot be read at pause time, created already claimed by its writer.
     * The store must keep it, hand it to the sweep once its lease ends, and let the
     * sweep finish it.
     */
    @Test
    @DisplayName("a placeholder notification row (recipient '*', created claimed) is stored, claimed after its lease and finished")
    default void placeholderRowRoundTrips() {
        var placeholder = new LedgerEntry(UUID.randomUUID().toString(), IEmailMessageLedger.SYSTEM_INTEGRATION, Kind.NOTIFY, Direction.OUT,
                "<eddi." + UUID.randomUUID() + "@example.com>", "conv-1", "pause-1", "notify:placeholder", "*", State.PENDING, 1,
                NOW.plusSeconds(300), UUID.randomUUID().toString(), null, "UNREADABLE: failover", NOW, NOW, NOW.plus(Duration.ofDays(30)));
        assertTrue(ledger().insertIfAbsent(placeholder));
        assertFalse(ledger().insertIfAbsent(placeholder), "one placeholder per pause");

        assertTrue(ledger().claimDue(Kind.NOTIFY, NOW.plusSeconds(10), NOW.plusSeconds(400), 10).isEmpty(), "leased by its writer");
        LedgerEntry claimed = ledger().claimDue(Kind.NOTIFY, NOW.plusSeconds(301), NOW.plusSeconds(600), 10).get(0);
        assertEquals("*", claimed.recipient());
        assertEquals("pause-1", claimed.sourceRef());
        assertTrue(ledger().complete(claimed.id(), claimed.claimToken(), State.SUPPRESSED, null, "EXPANDED", NOW.plusSeconds(302)));
        assertEquals(State.SUPPRESSED, ledger().findById(placeholder.id()).orElseThrow().state());
    }

    @Test
    @DisplayName("a claimed row is leased: not due again until the lease ends, and a stale claim cannot finish it")
    default void leaseAndStaleClaim() {
        ledger().insertIfAbsent(entry("leased", NOW.minusSeconds(1), "a@example.com"));
        LedgerEntry first = ledger().claimDue(Kind.NOTIFY, NOW, NOW.plusSeconds(30), 10).get(0);

        assertTrue(ledger().claimDue(Kind.NOTIFY, NOW.plusSeconds(10), NOW.plusSeconds(40), 10).isEmpty(), "still leased");

        LedgerEntry second = ledger().claimDue(Kind.NOTIFY, NOW.plusSeconds(31), NOW.plusSeconds(90), 10).get(0);
        assertEquals(2, second.attempts());
        assertFalse(ledger().complete(first.id(), first.claimToken(), State.SENT, "250 ok", null, NOW.plusSeconds(32)),
                "the first claim was taken over");
        assertFalse(ledger().reschedule(first.id(), first.claimToken(), NOW.plusSeconds(100), "x", NOW.plusSeconds(32)));
        assertTrue(ledger().complete(second.id(), second.claimToken(), State.SENT, "250 ok", null, NOW.plusSeconds(32)));

        LedgerEntry done = ledger().findById(first.id()).orElseThrow();
        assertEquals(State.SENT, done.state());
        assertEquals("250 ok", done.providerId());
        assertNull(done.claimToken());
        assertEquals(0, ledger().countPending());
        assertFalse(ledger().complete(second.id(), second.claimToken(), State.FAILED, null, "late", NOW.plusSeconds(33)),
                "a terminal row does not change again");
    }

    @Test
    @DisplayName("a sweeper claims only its own kind")
    default void claimByKind() {
        LedgerEntry reply = new LedgerEntry(UUID.randomUUID().toString(), IEmailMessageLedger.SYSTEM_INTEGRATION, Kind.REPLY, Direction.OUT,
                "<reply@example.com>", "c", "step-1", "reply-key", "a@example.com", State.PENDING, 0, NOW.minusSeconds(1), null, null, null, NOW,
                NOW, NOW.plus(Duration.ofDays(1)));
        ledger().insertIfAbsent(reply);

        assertTrue(ledger().claimDue(Kind.NOTIFY, NOW, NOW.plusSeconds(30), 10).isEmpty());
        assertEquals(1, ledger().claimDue(Kind.REPLY, NOW, NOW.plusSeconds(30), 10).size());
    }

    @Test
    @DisplayName("reschedule releases the claim for a later attempt")
    default void reschedule() {
        ledger().insertIfAbsent(entry("retry", NOW.minusSeconds(1), "a@example.com"));
        LedgerEntry claimed = ledger().claimDue(Kind.NOTIFY, NOW, NOW.plusSeconds(30), 10).get(0);

        assertTrue(ledger().reschedule(claimed.id(), claimed.claimToken(), NOW.plusSeconds(120), "CONNECT: refused", NOW));

        LedgerEntry after = ledger().findById(claimed.id()).orElseThrow();
        assertEquals(State.PENDING, after.state());
        assertNull(after.claimToken());
        assertEquals("CONNECT: refused", after.lastError());
        assertTrue(ledger().claimDue(Kind.NOTIFY, NOW.plusSeconds(119), NOW.plusSeconds(200), 10).isEmpty());
        assertEquals(1, ledger().claimDue(Kind.NOTIFY, NOW.plusSeconds(120), NOW.plusSeconds(200), 10).size());
    }

    @Test
    @DisplayName("an oversized error or relay reply is stored capped on every write, not refused with the row left claimed")
    default void oversizedFreeTextIsCapped() {
        String longError = "RENDER: " + "e".repeat(3000);
        String longReply = "250 " + "r".repeat(1000);
        ledger().insertIfAbsent(entry("cap-retry", NOW.minusSeconds(1), "a@example.com"));
        ledger().insertIfAbsent(entry("cap-done", NOW.minusSeconds(1), "b@example.com"));
        LedgerEntry inserted = new LedgerEntry(UUID.randomUUID().toString(), IEmailMessageLedger.SYSTEM_INTEGRATION, Kind.NOTIFY, Direction.OUT,
                "<eddi." + UUID.randomUUID() + "@example.com>", "conv-1", "pause-1", "cap-insert", "c@example.com", State.FAILED, 1, NOW, null,
                longReply, longError, NOW, NOW, NOW.plus(Duration.ofDays(1)));
        assertTrue(ledger().insertIfAbsent(inserted));
        List<LedgerEntry> claimed = ledger().claimDue(Kind.NOTIFY, NOW, NOW.plusSeconds(30), 10);
        assertEquals(2, claimed.size());

        assertTrue(ledger().reschedule(claimed.get(0).id(), claimed.get(0).claimToken(), NOW.plusSeconds(60), longError, NOW));
        assertTrue(ledger().complete(claimed.get(1).id(), claimed.get(1).claimToken(), State.FAILED, longReply, longError, NOW));

        assertEquals(longError.substring(0, IEmailMessageLedger.MAX_LAST_ERROR), ledger().findById(claimed.get(0).id()).orElseThrow().lastError());
        LedgerEntry completed = ledger().findById(claimed.get(1).id()).orElseThrow();
        assertEquals(State.FAILED, completed.state());
        assertEquals(longError.substring(0, IEmailMessageLedger.MAX_LAST_ERROR), completed.lastError());
        assertEquals(longReply.substring(0, IEmailMessageLedger.MAX_PROVIDER_ID), completed.providerId());
        LedgerEntry stored = ledger().findById(inserted.id()).orElseThrow();
        assertEquals(IEmailMessageLedger.MAX_LAST_ERROR, stored.lastError().length());
        assertEquals(IEmailMessageLedger.MAX_PROVIDER_ID, stored.providerId().length());
    }

    @Test
    @DisplayName("the cap never splits a surrogate pair")
    default void capKeepsSurrogatePairsWhole() {
        String value = "a".repeat(9) + new String(Character.toChars(0x1F600));
        assertEquals("a".repeat(9), IEmailMessageLedger.cap(value, 10));
        assertEquals(value, IEmailMessageLedger.cap(value, 11));
        assertNull(IEmailMessageLedger.cap(null, 10));
    }

    @Test
    @DisplayName("the rate-limit count covers one recipient and kind since a point in time, suppressed rows excluded")
    default void countCreatedSince() {
        Instant hourAgo = NOW.minus(Duration.ofHours(1));
        ledger().insertIfAbsent(entry("c1", NOW, "alice@example.com"));
        ledger().insertIfAbsent(entry("c2", NOW, "alice@example.com"));
        ledger().insertIfAbsent(entry("c3", NOW, "bob@example.com"));
        ledger().insertIfAbsent(new LedgerEntry(UUID.randomUUID().toString(), IEmailMessageLedger.SYSTEM_INTEGRATION, Kind.NOTIFY,
                Direction.OUT, "<old@example.com>", "c", "p", "c4", "alice@example.com", State.SENT, 1, null, null, null, null,
                hourAgo.minusSeconds(1), hourAgo, NOW.plus(Duration.ofDays(1))));
        ledger().insertIfAbsent(new LedgerEntry(UUID.randomUUID().toString(), IEmailMessageLedger.SYSTEM_INTEGRATION, Kind.NOTIFY,
                Direction.OUT, "<suppressed@example.com>", "c", "p", "c5", "alice@example.com", State.SUPPRESSED, 0, null, null, null,
                "RATE_LIMITED", NOW, NOW, NOW.plus(Duration.ofDays(1))));
        ledger().insertIfAbsent(new LedgerEntry(UUID.randomUUID().toString(), IEmailMessageLedger.SYSTEM_INTEGRATION, Kind.REPLY,
                Direction.OUT, "<reply2@example.com>", "c", "s", "c6", "alice@example.com", State.SENT, 1, null, null, null, null, NOW, NOW,
                NOW.plus(Duration.ofDays(1))));

        assertEquals(2, ledger().countCreatedSince("alice@example.com", Kind.NOTIFY, hourAgo));
        assertEquals(1, ledger().countCreatedSince("bob@example.com", Kind.NOTIFY, hourAgo));
        assertEquals(0, ledger().countCreatedSince("carol@example.com", Kind.NOTIFY, hourAgo));
    }

    @Test
    @DisplayName("retention removes expired rows only")
    default void retention() {
        LedgerEntry old = new LedgerEntry(UUID.randomUUID().toString(), IEmailMessageLedger.SYSTEM_INTEGRATION, Kind.NOTIFY, Direction.OUT,
                "<old@example.com>", "c", "p", "old", "a@example.com", State.SENT, 1, null, null, "250", null, NOW.minus(Duration.ofDays(31)),
                NOW.minus(Duration.ofDays(31)), NOW.minus(Duration.ofDays(1)));
        ledger().insertIfAbsent(old);
        ledger().insertIfAbsent(entry("fresh", NOW, "a@example.com"));

        assertEquals(1, ledger().deleteExpired(NOW));
        assertTrue(ledger().findById(old.id()).isEmpty());
        assertTrue(ledger().findByIdempotencyKey("fresh").isPresent());
    }

    @Test
    @DisplayName("erasure and export reach a recipient's rows and nobody else's")
    default void byRecipient() {
        ledger().insertIfAbsent(entry("r1", NOW, "alice@example.com"));
        ledger().insertIfAbsent(entry("r2", NOW, "alice@example.com"));
        ledger().insertIfAbsent(entry("r3", NOW, "bob@example.com"));

        assertEquals(2, ledger().findByRecipient("alice@example.com").size());
        assertEquals(2, ledger().deleteByRecipient("alice@example.com"));
        assertTrue(ledger().findByRecipient("alice@example.com").isEmpty());
        assertEquals(1, ledger().findByRecipient("bob@example.com").size());
    }

    @Test
    @DisplayName("a row stores ledger facts only — no field for a body, subject or MIME exists")
    default void noBodyPersisted() throws Exception {
        ledger().insertIfAbsent(entry("shape", NOW, "a@example.com"));

        Set<String> fields = storedFieldNames();
        assertTrue(ALLOWED_FIELDS.containsAll(fields), "unexpected stored fields: " + fields);
    }

    static LedgerEntry inbound(String integrationId, String messageId, String sender, Instant createdAt) {
        return new LedgerEntry(UUID.randomUUID().toString(), integrationId, Kind.TRIGGER, Direction.IN, messageId, null, "imap:INBOX:1:1",
                "in:" + integrationId + ":" + messageId, sender, State.RECEIVED, 0, null, null, null, null, createdAt, createdAt,
                createdAt.plus(Duration.ofDays(30)));
    }

    @Test
    @DisplayName("inbound: one row per (integration, IN, Message-ID); other integrations and directions are separate")
    default void inboundDedup() {
        assertTrue(ledger().insertIfAbsent(inbound("int-1", "<m1@example.com>", "alice@example.com", NOW)));
        assertFalse(ledger().insertIfAbsent(inbound("int-1", "<m1@example.com>", "alice@example.com", NOW)), "redelivery of the same mail");
        assertTrue(ledger().insertIfAbsent(inbound("int-2", "<m1@example.com>", "alice@example.com", NOW)), "another mailbox received it too");

        var found = ledger().findByMessage("int-1", Direction.IN, "<m1@example.com>").orElseThrow();
        assertEquals(State.RECEIVED, found.state());
        assertEquals("alice@example.com", found.recipient());
        assertTrue(ledger().findByMessage("int-1", Direction.OUT, "<m1@example.com>").isEmpty());
        assertTrue(ledger().findOutboundByMessageId("<m1@example.com>").isEmpty(), "inbound rows are not outbound ids");
    }

    @Test
    @DisplayName("inbound: RECEIVED -> TURN_SUBMITTED -> DONE are conditional; the loser of a claim changes nothing")
    default void inboundTransitions() {
        LedgerEntry row = inbound("int-1", "<m2@example.com>", "alice@example.com", NOW);
        ledger().insertIfAbsent(row);
        Instant deadline = NOW.plus(Duration.ofMinutes(30));

        assertTrue(ledger().transition(row.id(), State.RECEIVED, State.CLAIMED, null, deadline, null, true, NOW));
        assertFalse(State.CLAIMED.isTerminal());
        assertEquals(1, ledger().findDue(Kind.TRIGGER, State.CLAIMED, deadline, 10).size(), "a stale claim is found");
        assertTrue(ledger().transition(row.id(), State.CLAIMED, State.TURN_SUBMITTED, null, deadline, null, false, NOW));
        assertFalse(ledger().transition(row.id(), State.RECEIVED, State.TURN_SUBMITTED, null, deadline, null, true, NOW), "claimed twice");
        assertTrue(ledger().transition(row.id(), State.TURN_SUBMITTED, State.TURN_SUBMITTED, "conv-9", deadline, null, false, NOW));

        var submitted = ledger().findById(row.id()).orElseThrow();
        assertEquals(State.TURN_SUBMITTED, submitted.state());
        assertEquals("conv-9", submitted.conversationId());
        assertEquals(1, submitted.attempts());
        assertEquals(deadline, submitted.nextAttemptAt());

        assertTrue(ledger().transition(row.id(), State.TURN_SUBMITTED, State.DONE, null, null, null, false, NOW));
        var done = ledger().findById(row.id()).orElseThrow();
        assertEquals(State.DONE, done.state());
        assertEquals("conv-9", done.conversationId(), "a null conversation id keeps the recorded one");
        assertNull(done.nextAttemptAt());
        assertTrue(done.state().isTerminal());
        assertFalse(State.RECEIVED.isTerminal());
        assertFalse(State.TURN_SUBMITTED.isTerminal());
        assertEquals(0, ledger().countPending(), "inbound rows are not pending outbound mail");
    }

    @Test
    @DisplayName("inbound: findDue returns submitted turns past their deadline, oldest first")
    default void strandedQuery() {
        LedgerEntry late = inbound("int-1", "<late@example.com>", "a@example.com", NOW);
        LedgerEntry later = inbound("int-1", "<later@example.com>", "a@example.com", NOW);
        LedgerEntry fresh = inbound("int-1", "<fresh@example.com>", "a@example.com", NOW);
        for (LedgerEntry row : List.of(late, later, fresh)) {
            ledger().insertIfAbsent(row);
        }
        ledger().transition(late.id(), State.RECEIVED, State.TURN_SUBMITTED, "c1", NOW.minusSeconds(120), null, true, NOW);
        ledger().transition(later.id(), State.RECEIVED, State.TURN_SUBMITTED, "c2", NOW.minusSeconds(60), null, true, NOW);
        ledger().transition(fresh.id(), State.RECEIVED, State.TURN_SUBMITTED, "c3", NOW.plusSeconds(600), null, true, NOW);

        List<LedgerEntry> due = ledger().findDue(Kind.TRIGGER, State.TURN_SUBMITTED, NOW, 10);
        assertEquals(List.of(late.id(), later.id()), due.stream().map(LedgerEntry::id).toList());
        assertEquals(1, ledger().findDue(Kind.TRIGGER, State.TURN_SUBMITTED, NOW, 1).size());
        assertTrue(ledger().findDue(Kind.NOTIFY, State.TURN_SUBMITTED, NOW, 10).isEmpty());
    }

    @Test
    @DisplayName("inbound: a mail whose search ended at a limit waits longer each time, up to a bound, and later ones get their turn")
    default void postponedSearch() {
        LedgerEntry first = inbound("int-1", "<p1@example.com>", "a@example.com", NOW);
        LedgerEntry second = inbound("int-1", "<p2@example.com>", "a@example.com", NOW);
        for (LedgerEntry row : List.of(first, second)) {
            ledger().insertIfAbsent(row);
        }
        ledger().transition(first.id(), State.RECEIVED, State.RECEIVED, "c1", NOW, "resubmit", false, NOW);
        ledger().transition(second.id(), State.RECEIVED, State.RECEIVED, "c2", NOW.plusSeconds(1), "resubmit", false, NOW);
        Instant now = NOW.plusSeconds(5);
        LedgerEntry read = ledger().findDueResubmissions("int-1", now, 1).getFirst();
        assertEquals(first.id(), read.id());

        assertTrue(ledger().postponeSearch(read, now));
        assertFalse(ledger().postponeSearch(read, now), "moved since it was read");
        assertEquals(List.of(second.id()), ledger().findDueResubmissions("int-1", now, 1).stream().map(LedgerEntry::id).toList());

        for (int minutes : new int[]{2, 4, 8, 16, 32, 60, 60}) {
            LedgerEntry waiting = ledger().findById(first.id()).orElseThrow();
            assertEquals(now.plusSeconds(60L * minutes), waiting.nextAttemptAt());
            assertEquals(0, waiting.attempts());
            assertEquals("resubmit", waiting.lastError());
            assertEquals(State.RECEIVED, waiting.state());
            now = waiting.nextAttemptAt();
            assertTrue(ledger().postponeSearch(waiting, now));
        }
        LedgerEntry claimed = ledger().findById(first.id()).orElseThrow();
        ledger().transition(first.id(), State.RECEIVED, State.CLAIMED, null, claimed.nextAttemptAt(), null, false, now);
        assertFalse(ledger().postponeSearch(claimed, now), "taken by another run");
    }

    @Test
    @DisplayName("inbound: resubmissions are due RECEIVED rows of one integration that name a conversation, oldest first")
    default void resubmissionQuery() {
        LedgerEntry older = inbound("int-1", "<r1@example.com>", "a@example.com", NOW);
        LedgerEntry newer = inbound("int-1", "<r2@example.com>", "a@example.com", NOW);
        LedgerEntry noConversation = inbound("int-1", "<r3@example.com>", "a@example.com", NOW);
        LedgerEntry notDue = inbound("int-1", "<r4@example.com>", "a@example.com", NOW);
        LedgerEntry otherIntegration = inbound("int-2", "<r5@example.com>", "a@example.com", NOW);
        LedgerEntry submitted = inbound("int-1", "<r6@example.com>", "a@example.com", NOW);
        for (LedgerEntry row : List.of(older, newer, noConversation, notDue, otherIntegration, submitted)) {
            ledger().insertIfAbsent(row);
        }
        ledger().transition(older.id(), State.RECEIVED, State.RECEIVED, "c1", NOW.minusSeconds(120), "resubmit", false, NOW);
        ledger().transition(newer.id(), State.RECEIVED, State.RECEIVED, "c2", NOW.minusSeconds(60), "resubmit", false, NOW);
        ledger().transition(noConversation.id(), State.RECEIVED, State.RECEIVED, null, NOW.minusSeconds(180), "auth_temporary", false, NOW);
        ledger().transition(notDue.id(), State.RECEIVED, State.RECEIVED, "c4", NOW.plusSeconds(600), "resubmit", false, NOW);
        ledger().transition(otherIntegration.id(), State.RECEIVED, State.RECEIVED, "c5", NOW.minusSeconds(300), "resubmit", false, NOW);
        ledger().transition(submitted.id(), State.RECEIVED, State.TURN_SUBMITTED, "c6", NOW.minusSeconds(300), null, true, NOW);

        assertEquals(List.of(older.id(), newer.id()), ledger().findDueResubmissions("int-1", NOW, 10).stream().map(LedgerEntry::id).toList());
        assertEquals(List.of(older.id()), ledger().findDueResubmissions("int-1", NOW, 1).stream().map(LedgerEntry::id).toList(), "bounded");
        assertEquals(List.of(otherIntegration.id()), ledger().findDueResubmissions("int-2", NOW, 10).stream().map(LedgerEntry::id).toList());
    }

    @Test
    @DisplayName("inbound: the per-sender count reaches only this integration's submitted or done turns since the day began")
    default void perSenderCount() {
        Instant dayStart = NOW.minus(Duration.ofHours(1));
        LedgerEntry done = inbound("int-1", "<a1@example.com>", "alice@example.com", NOW);
        LedgerEntry submitted = inbound("int-1", "<a2@example.com>", "alice@example.com", NOW);
        LedgerEntry refused = inbound("int-1", "<a3@example.com>", "alice@example.com", NOW);
        LedgerEntry received = inbound("int-1", "<a4@example.com>", "alice@example.com", NOW);
        LedgerEntry yesterday = inbound("int-1", "<a5@example.com>", "alice@example.com", NOW.minus(Duration.ofDays(1)));
        LedgerEntry otherIntegration = inbound("int-2", "<a6@example.com>", "alice@example.com", NOW);
        LedgerEntry otherSender = inbound("int-1", "<a7@example.com>", "bob@example.com", NOW);
        for (LedgerEntry row : List.of(done, submitted, refused, received, yesterday, otherIntegration, otherSender)) {
            ledger().insertIfAbsent(row);
        }
        for (LedgerEntry row : List.of(done, submitted, yesterday, otherIntegration, otherSender)) {
            ledger().transition(row.id(), State.RECEIVED, State.TURN_SUBMITTED, "c", NOW.plusSeconds(600), null, true, NOW);
        }
        ledger().transition(done.id(), State.TURN_SUBMITTED, State.DONE, null, null, null, false, NOW);
        ledger().transition(refused.id(), State.RECEIVED, State.REFUSED, null, null, "loop", false, NOW);

        assertEquals(3, ledger().countInboundTurns("int-1", "alice@example.com", dayStart), "a mail counts on the day it runs");
        assertEquals(4, ledger().countInboundTurns("int-1", null, dayStart), "every sender of the integration");
        assertEquals(0, ledger().countInboundTurns("int-1", "alice@example.com", NOW.plusSeconds(1)));
        assertEquals(1, ledger().findByRecipient("bob@example.com").size(), "an inbound row's sender is reached by erasure and export");
    }

    @Test
    @DisplayName("the submission time is set on entering the turn, kept while it runs, and moves when the mail runs again")
    default void submissionTime() {
        LedgerEntry row = inbound("int-1", "<s1@example.com>", "alice@example.com", NOW.minus(Duration.ofDays(1)));
        ledger().insertIfAbsent(row);
        assertNull(ledger().findById(row.id()).orElseThrow().submittedAt());

        ledger().transition(row.id(), State.RECEIVED, State.TURN_SUBMITTED, null, null, null, true, NOW);
        ledger().transition(row.id(), State.TURN_SUBMITTED, State.TURN_SUBMITTED, "c", null, null, false, NOW.plusSeconds(5));
        assertEquals(NOW, ledger().findById(row.id()).orElseThrow().submittedAt());

        ledger().transition(row.id(), State.TURN_SUBMITTED, State.RECEIVED, null, NOW, "quota", false, NOW.plusSeconds(6));
        ledger().transition(row.id(), State.RECEIVED, State.TURN_SUBMITTED, null, null, null, true, NOW.plusSeconds(60));
        ledger().transition(row.id(), State.TURN_SUBMITTED, State.DONE, null, null, null, false, NOW.plusSeconds(90));
        assertEquals(NOW.plusSeconds(60), ledger().findById(row.id()).orElseThrow().submittedAt());
    }

    @Test
    @DisplayName("a row submitted before the submission time was recorded counts by its creation")
    default void oldRowsCountByCreation() {
        LedgerEntry template = inbound("int-1", "<s2@example.com>", "alice@example.com", NOW);
        LedgerEntry done = new LedgerEntry(template.id(), "int-1", Kind.TRIGGER, Direction.IN, template.messageId(), "c", template.sourceRef(),
                template.idempotencyKey(), "alice@example.com", State.DONE, 1, null, null, null, null, NOW, NOW, template.expiresAt());
        ledger().insertIfAbsent(done);

        assertEquals(1, ledger().countInboundTurns("int-1", "alice@example.com", NOW));
        assertEquals(0, ledger().countInboundTurns("int-1", "alice@example.com", NOW.plusSeconds(1)));
    }

    @Test
    @DisplayName("a row keyed otherwise keeps the Message-ID its mail names, and is keyed on it once it is free and the row still waits")
    default void claimedMessageId() {
        String key = "sha256:" + "a".repeat(64);
        LedgerEntry unproven = inbound("int-1", key, "alice@example.com", NOW).ofMail("<c1@example.com>", "a".repeat(64));
        LedgerEntry second = inbound("int-1", "sha256:" + "b".repeat(64), "alice@example.com", NOW.plusSeconds(1)).ofMail("<c1@example.com>",
                "b".repeat(64));
        LedgerEntry elsewhere = inbound("int-2", "sha256:" + "c".repeat(64), "alice@example.com", NOW).ofMail("<c1@example.com>", "c".repeat(64));
        for (LedgerEntry row : List.of(unproven, second, elsewhere)) {
            assertTrue(ledger().insertIfAbsent(row));
        }

        assertTrue(ledger().findByMessage("int-1", Direction.IN, "<c1@example.com>").isEmpty());
        assertEquals(List.of(second.id(), unproven.id()),
                ledger().findByClaimedMessageId("int-1", "<c1@example.com>", 10).stream().map(LedgerEntry::id).toList());
        LedgerEntry stored = ledger().findById(unproven.id()).orElseThrow();
        assertEquals("<c1@example.com>", stored.wireMessageId());
        assertEquals("a".repeat(64), stored.contentHash());

        assertTrue(ledger().rekeyMessage(second.id(), "<c1@example.com>", NOW));
        assertEquals(second.id(), ledger().findByMessage("int-1", Direction.IN, "<c1@example.com>").orElseThrow().id());
        assertFalse(ledger().rekeyMessage(unproven.id(), "<c1@example.com>", NOW), "another row holds the id");
        assertEquals(key, ledger().findById(unproven.id()).orElseThrow().messageId());

        LedgerEntry finished = inbound("int-1", "sha256:" + "d".repeat(64), "alice@example.com", NOW).ofMail("<c2@example.com>", "d".repeat(64));
        ledger().insertIfAbsent(finished);
        ledger().transition(finished.id(), State.RECEIVED, State.REFUSED, null, null, "unauthenticated:none", false, NOW);
        assertFalse(ledger().rekeyMessage(finished.id(), "<c2@example.com>", NOW), "a finished row keeps its key");
    }

    @Test
    @DisplayName("whether a mail was accepted is asked of all that name its Message-ID, however many were refused since")
    default void hasAcceptedMail() {
        LedgerEntry[] accepted = {inbound("int-1", "sha256:ran", "alice@example.com", NOW).ofMail("<ran@example.com>", "a"),
                inbound("int-1", "sha256:submitted", "alice@example.com", NOW).ofMail("<submitted@example.com>", "b"),
                inbound("int-1", "sha256:copied", "alice@example.com", NOW).ofMail("<copied@example.com>", "c"),
                inbound("int-1", "sha256:waiting", "alice@example.com", NOW).ofMail("<waiting@example.com>", "d")};
        for (LedgerEntry row : accepted) {
            ledger().insertIfAbsent(row);
        }
        ledger().transition(accepted[0].id(), State.RECEIVED, State.DONE, null, null, null, false, NOW);
        ledger().transition(accepted[1].id(), State.RECEIVED, State.TURN_SUBMITTED, null, null, null, false, NOW);
        ledger().transition(accepted[2].id(), State.RECEIVED, State.REFUSED, null, null, "not_addressed", false, NOW);
        for (int i = 0; i < 25; i++) {
            for (String id : List.of("<ran@example.com>", "<submitted@example.com>", "<copied@example.com>", "<refused@example.com>")) {
                LedgerEntry refused = inbound("int-1", "sha256:" + i + id, "alice@example.com", NOW.plusSeconds(i + 1)).ofMail(id, "r" + i);
                ledger().insertIfAbsent(refused);
                ledger().transition(refused.id(), State.RECEIVED, State.REFUSED, null, null, "unauthenticated:fail", false, NOW);
            }
        }

        assertTrue(ledger().hasAcceptedMail("int-1", "<ran@example.com>"));
        assertTrue(ledger().hasAcceptedMail("int-1", "<submitted@example.com>"));
        assertTrue(ledger().hasAcceptedMail("int-1", "<copied@example.com>"));
        assertFalse(ledger().hasAcceptedMail("int-1", "<refused@example.com>"));
        assertFalse(ledger().hasAcceptedMail("int-1", "<waiting@example.com>"));
        assertFalse(ledger().hasAcceptedMail("int-1", "<unknown@example.com>"));
        assertFalse(ledger().hasAcceptedMail("int-2", "<ran@example.com>"), "another integration's mail");
        assertEquals(20, ledger().findByClaimedMessageId("int-1", "<ran@example.com>", 20).stream().filter(r -> r.state() == State.REFUSED).count(),
                "the mail log's lookup still shows the refused ones");
    }

    @Test
    @DisplayName("a report nothing proves is noted once per recipient of a reply, whatever the row's state, until somebody decides")
    default void pendingBounces() {
        LedgerEntry sent = reply("int-1", "conv-7", "reply:pb1", "alice@example.com", State.SENT, NOW);
        LedgerEntry other = reply("int-1", "conv-8", "reply:pb2", "dave@example.com", State.SENT, NOW.minusSeconds(1));
        ledger().insertIfAbsent(sent);
        ledger().insertIfAbsent(other);
        ledger().addReplyRecipients(recipientsOf(sent, "alice@example.com", "bob@example.com", "carol@example.com"));
        ledger().addReplyRecipients(recipientsOf(other, "dave@example.com"));
        assertTrue(ledger().findPendingBounces(List.of(sent.id(), other.id())).isEmpty());
        assertTrue(ledger().findPendingBounces(List.of()).isEmpty());

        assertTrue(ledger().notePendingBounce(sent.id(), "bob@example.com", "5.1.1"));
        assertFalse(ledger().notePendingBounce(sent.id(), "bob@example.com", "5.2.2"), "noted before");
        assertTrue(ledger().notePendingBounce(sent.id(), "carol@example.com", "5.7.1" + "x".repeat(40)));
        assertFalse(ledger().notePendingBounce(sent.id(), "eve@example.com", "5.1.1"), "no recipient of that reply");
        assertTrue(ledger().notePendingBounce(other.id(), "dave@example.com", "5.1.1"));
        ledger().transition(sent.id(), State.SENT, State.FAILED, null, null, "BOUNCED: 5.1.1", false, NOW);
        ledger().markReplyRecipientBounced(sent.id(), "carol@example.com");

        List<ReplyRecipient> pending = ledger().findPendingBounces(List.of(sent.id()));
        assertEquals(List.of("bob@example.com", "carol@example.com"), pending.stream().map(ReplyRecipient::address).toList());
        assertEquals("5.1.1", pending.get(0).pendingBounce());
        assertEquals(IEmailMessageLedger.MAX_PENDING_BOUNCE, pending.get(1).pendingBounce().length());
        assertEquals(3, ledger().findPendingBounces(List.of(sent.id(), other.id())).size());

        assertTrue(ledger().clearPendingBounce(sent.id(), "bob@example.com"));
        assertFalse(ledger().clearPendingBounce(sent.id(), "bob@example.com"));
        assertEquals(List.of("carol@example.com"),
                ledger().findPendingBounces(List.of(sent.id())).stream().map(ReplyRecipient::address).toList());

        // A failed row that still waits for a decision is found by the reason too.
        ledger().setNotice(sent.id(), "BOUNCE_UNVERIFIED", NOW);
        ledger().transition(other.id(), State.SENT, State.SENT, null, null, "BOUNCE_UNVERIFIED: 5.1.1", false, NOW);
        assertEquals(List.of(sent.id(), other.id()), ledger().findByIntegration("int-1", new IEmailMessageLedger.LedgerQuery(null, null, null,
                "BOUNCE_UNVERIFIED", null, null, 10, null, false)).rows().stream().map(LedgerEntry::id).toList());
        ledger().setNotice(sent.id(), null, NOW);
        assertEquals(1, ledger().findByIntegration("int-1", new IEmailMessageLedger.LedgerQuery(null, null, null, "BOUNCE_UNVERIFIED", null, null,
                10, null, false)).rows().size());
    }

    @Test
    @DisplayName("a notice stays with the row until the mail is done")
    default void noticeSurvivesTheOutcome() {
        LedgerEntry row = inbound("int-1", "<n1@example.com>", "alice@example.com", NOW);
        ledger().insertIfAbsent(row);
        ledger().setNotice(row.id(), "role_withheld:" + "x".repeat(200), NOW);
        ledger().transition(row.id(), State.RECEIVED, State.TURN_SUBMITTED, null, null, null, true, NOW);
        ledger().transition(row.id(), State.TURN_SUBMITTED, State.DONE, null, null, null, false, NOW);

        String notice = ledger().findById(row.id()).orElseThrow().notice();
        assertTrue(notice.startsWith("role_withheld:"));
        assertEquals(IEmailMessageLedger.MAX_NOTICE, notice.length());
    }

    @Test
    @DisplayName("outbound ids are found across integrations, for the loop guard")
    default void outboundByMessageId() {
        LedgerEntry notification = entry("loop-1", NOW, "approver@example.com");
        ledger().insertIfAbsent(notification);

        assertEquals(notification.id(), ledger().findOutboundByMessageId(notification.messageId()).orElseThrow().id());
        assertTrue(ledger().findOutboundByMessageId("<unknown@example.com>").isEmpty());
    }

    static LedgerEntry reply(String integrationId, String conversationId, String key, String recipient, State state, Instant createdAt) {
        return new LedgerEntry(UUID.randomUUID().toString(), integrationId, Kind.REPLY, Direction.OUT, "<eddi." + UUID.randomUUID() + "@contoso.com>",
                conversationId, "row-1|1|reply", key, recipient, state, 1, createdAt, null, null, null, createdAt, createdAt,
                createdAt.plus(Duration.ofDays(30)));
    }

    static LedgerEntry threadReply(String integrationId, String conversationId, String threadKey, State state, Instant createdAt) {
        return new LedgerEntry(UUID.randomUUID().toString(), integrationId, Kind.REPLY, Direction.OUT, "<eddi." + UUID.randomUUID() + "@contoso.com>",
                conversationId, "row-1|1|reply", UUID.randomUUID().toString(), "alice@example.com", state, 1, createdAt, null, null, null, createdAt,
                createdAt, createdAt.plus(Duration.ofDays(30)), threadKey);
    }

    @Test
    @DisplayName("replies: the thread key is stored, survives transitions, and counts a thread's replies across its conversations")
    default void threadKeyCount() {
        Instant since = NOW.minus(Duration.ofHours(1));
        LedgerEntry first = threadReply("int-1", "conv-a", "t-1", State.SENT, NOW.minusSeconds(30));
        LedgerEntry second = threadReply("int-1", "conv-b", "t-1", State.PENDING, NOW.minusSeconds(20));
        LedgerEntry suppressed = threadReply("int-1", "conv-c", "t-1", State.SUPPRESSED, NOW.minusSeconds(10));
        LedgerEntry old = threadReply("int-1", "conv-a", "t-1", State.SENT, NOW.minus(Duration.ofHours(2)));
        LedgerEntry otherThread = threadReply("int-1", "conv-a", "t-2", State.SENT, NOW);
        LedgerEntry otherIntegration = threadReply("int-2", "conv-z", "t-1", State.SENT, NOW);
        LedgerEntry legacy = threadReply("int-1", "conv-a", null, State.SENT, NOW);
        for (LedgerEntry row : List.of(first, second, suppressed, old, otherThread, otherIntegration, legacy)) {
            assertTrue(ledger().insertIfAbsent(row));
        }

        assertEquals("t-1", ledger().findById(first.id()).orElseThrow().threadKey());
        assertNull(ledger().findById(legacy.id()).orElseThrow().threadKey(), "rows written before the key existed have none");
        assertEquals(2, ledger().countByThreadSince("int-1", "t-1", Kind.REPLY, since), "two conversations, one thread");
        assertEquals(0, ledger().countByThreadSince("int-1", "t-1", Kind.NOTIFY, since));
        assertEquals(1, ledger().countByThreadSince("int-2", "t-1", Kind.REPLY, since), "the key is per integration");
        assertEquals(0, ledger().countByThreadSince("int-1", null, Kind.REPLY, since), "no key, no count");

        assertTrue(ledger().transition(first.id(), State.SENT, State.FAILED, null, null, "BOUNCED", false, NOW));
        assertEquals("t-1", ledger().findById(first.id()).orElseThrow().threadKey(), "a transition keeps the key");
        List<LedgerEntry> claimed = ledger().claimDue(Kind.REPLY, NOW, NOW.plusSeconds(300), 10);
        assertTrue(claimed.stream().anyMatch(r -> r.id().equals(second.id()) && "t-1".equals(r.threadKey())), "a claim returns the key");
    }

    @Test
    @DisplayName("replies: a conversation's first and latest turn, its sent replies, and the per-thread count that skips suppressed rows")
    default void conversationRowsAndThreadCount() {
        LedgerEntry first = inbound("int-1", "<q0@example.com>", "alice@example.com", NOW.minusSeconds(40));
        LedgerEntry in = inbound("int-1", "<q1@example.com>", "bob@example.com", NOW.minusSeconds(30));
        LedgerEntry refused = inbound("int-1", "<q2@example.com>", "eve@example.com", NOW.minusSeconds(5));
        LedgerEntry otherIn = inbound("int-1", "<q3@example.com>", "eve@example.com", NOW);
        for (LedgerEntry row : List.of(first, in, refused, otherIn)) {
            ledger().insertIfAbsent(row);
        }
        ledger().transition(first.id(), State.RECEIVED, State.TURN_SUBMITTED, "conv-9", NOW.plusSeconds(600), null, true, NOW);
        ledger().transition(first.id(), State.TURN_SUBMITTED, State.DONE, null, null, null, false, NOW);
        ledger().transition(in.id(), State.RECEIVED, State.TURN_SUBMITTED, "conv-9", NOW.plusSeconds(600), null, true, NOW);
        ledger().transition(refused.id(), State.RECEIVED, State.REFUSED, "conv-9", null, "loop", false, NOW);
        ledger().transition(otherIn.id(), State.RECEIVED, State.TURN_SUBMITTED, "conv-other", NOW.plusSeconds(600), null, true, NOW);
        LedgerEntry sent = reply("int-1", "conv-9", "reply:a", "alice@example.com", State.SENT, NOW.minusSeconds(20));
        LedgerEntry suppressed = reply("int-1", "conv-9", "reply:b", "carol@example.com", State.SUPPRESSED, NOW.minusSeconds(10));
        LedgerEntry old = reply("int-1", "conv-9", "reply:c", "alice@example.com", State.SENT, NOW.minus(Duration.ofHours(2)));
        LedgerEntry other = reply("int-1", "conv-other", "reply:d", "dave@example.com", State.SENT, NOW);
        for (LedgerEntry row : List.of(sent, suppressed, old, other)) {
            assertTrue(ledger().insertIfAbsent(row));
        }

        assertEquals(first.id(), ledger().findInboundTurn("conv-9", false).orElseThrow().id(), "the mail that started it");
        assertEquals(in.id(), ledger().findInboundTurn("conv-9", true).orElseThrow().id(), "the latest mail that ran, not a refused one");
        assertTrue(ledger().findInboundTurn("conv-none", true).isEmpty());
        assertTrue(ledger().hasSentReply("conv-9", "alice@example.com"));
        assertFalse(ledger().hasSentReply("conv-9", "carol@example.com"), "a suppressed reply was not sent");
        assertFalse(ledger().hasSentReply("conv-9", "dave@example.com"), "another conversation's reply");
        assertEquals(1, ledger().countByConversationSince("conv-9", Kind.REPLY, NOW.minus(Duration.ofHours(1))));
        assertEquals(0, ledger().countByConversationSince("conv-9", Kind.NOTIFY, NOW.minus(Duration.ofHours(1))));
        assertEquals(sent.id(), ledger().findByMessage("int-1", Direction.OUT, sent.messageId()).orElseThrow().id(), "the thread index");
    }

    static List<ReplyRecipient> recipientsOf(LedgerEntry row, String to, String... cc) {
        List<ReplyRecipient> recipients = new ArrayList<>();
        recipients.add(new ReplyRecipient(row.id(), row.integrationId(), row.conversationId(), to, RecipientRole.TO, row.createdAt(),
                row.expiresAt()));
        for (String address : cc) {
            recipients.add(new ReplyRecipient(row.id(), row.integrationId(), row.conversationId(), address, RecipientRole.CC, row.createdAt(),
                    row.expiresAt()));
        }
        return recipients;
    }

    @Test
    @DisplayName("reply recipients (email v2 plan §9.5): To first, written once per address, narrowed by removal")
    default void replyRecipients() {
        LedgerEntry sent = reply("int-1", "conv-7", "reply:r1", "alice@example.com", State.SENT, NOW);
        ledger().insertIfAbsent(sent);
        ledger().addReplyRecipients(recipientsOf(sent, "alice@example.com", "bob@example.com", "carol@example.com"));
        ledger().addReplyRecipients(recipientsOf(sent, "alice@example.com", "bob@example.com"));

        List<ReplyRecipient> stored = ledger().findReplyRecipients(sent.id());
        assertEquals(List.of("alice@example.com", "bob@example.com", "carol@example.com"), stored.stream().map(ReplyRecipient::address).toList(),
                "written once each, To first");
        assertEquals(RecipientRole.TO, stored.get(0).role());
        assertEquals(RecipientRole.CC, stored.get(1).role());
        assertEquals("conv-7", stored.get(1).conversationId());

        assertEquals(1, ledger().removeReplyRecipients(sent.id(), List.of("carol@example.com", "nobody@example.com")));
        assertEquals(List.of("alice@example.com", "bob@example.com"),
                ledger().findReplyRecipients(sent.id()).stream().map(ReplyRecipient::address).toList());
        assertTrue(ledger().findReplyRecipients("no-such-row").isEmpty());
    }

    @Test
    @DisplayName("a bounced Cc is no participant and is not copied again, yet stays findable by address")
    default void bouncedCopyStaysFindable() {
        LedgerEntry sent = reply("int-1", "conv-9", "reply:b1", "alice@example.com", State.SENT, NOW);
        ledger().insertIfAbsent(sent);
        ledger().addReplyRecipients(recipientsOf(sent, "alice@example.com", "bob@example.com"));
        assertEquals(1, ledger().markReplyRecipientBounced(sent.id(), "bob@example.com"));
        assertEquals(0, ledger().markReplyRecipientBounced(sent.id(), "bob@example.com"), "only a Cc turns");
        assertFalse(ledger().hasSentReply("conv-9", "bob@example.com"));
        assertEquals(0, ledger().countSentRepliesTo("conv-9", "bob@example.com"));
        List<ReplyRecipient> kept = ledger().findReplyRecipientsByAddress("bob@example.com");
        assertEquals(1, kept.size());
        assertEquals(RecipientRole.BOUNCED, kept.get(0).role());
    }

    @Test
    @DisplayName("participants: a Cc of a SENT reply is one; of an unsent reply, or a Cc an attempt dropped, is not")
    default void ccParticipants() {
        LedgerEntry sent = reply("int-1", "conv-8", "reply:p1", "alice@example.com", State.SENT, NOW);
        LedgerEntry pending = reply("int-1", "conv-8", "reply:p2", "alice@example.com", State.PENDING, NOW);
        LedgerEntry other = reply("int-1", "conv-other", "reply:p3", "alice@example.com", State.SENT, NOW);
        ledger().insertIfAbsent(sent);
        ledger().insertIfAbsent(pending);
        ledger().insertIfAbsent(other);
        ledger().addReplyRecipients(recipientsOf(sent, "alice@example.com", "bob@example.com", "dave@example.com"));
        ledger().addReplyRecipients(recipientsOf(pending, "alice@example.com", "carol@example.com"));
        ledger().addReplyRecipients(recipientsOf(other, "alice@example.com", "erin@example.com"));

        assertTrue(ledger().hasSentReply("conv-8", "alice@example.com"), "the To");
        assertTrue(ledger().hasSentReply("conv-8", "bob@example.com"), "a Cc of a sent reply");
        assertFalse(ledger().hasSentReply("conv-8", "carol@example.com"), "a Cc of a reply that was never sent");
        assertFalse(ledger().hasSentReply("conv-8", "erin@example.com"), "a Cc of another conversation's reply");
        ledger().removeReplyRecipients(sent.id(), List.of("dave@example.com"));
        assertFalse(ledger().hasSentReply("conv-8", "dave@example.com"), "a Cc the attempt dropped never received it");
    }

    @Test
    @DisplayName("participants: a SENT pause notice authorizes nobody, not its To and not a Cc; a row without a source reference still counts")
    default void pauseNoticeIsNoParticipation() {
        LedgerEntry notice = reply("int-1", "conv-7", "reply:n1", "alice@example.com", State.SENT, NOW);
        notice = new LedgerEntry(notice.id(), notice.integrationId(), notice.kind(), notice.direction(), notice.messageId(), notice.conversationId(),
                "row-1|pause|p-1", notice.idempotencyKey(), notice.recipient(), notice.state(), notice.attempts(), notice.nextAttemptAt(), null,
                null, null, notice.createdAt(), notice.updatedAt(), notice.expiresAt());
        LedgerEntry continuation = reply("int-1", "conv-7", "reply:n2", "alice@example.com", State.SENT, NOW);
        continuation = new LedgerEntry(continuation.id(), continuation.integrationId(), continuation.kind(), continuation.direction(),
                continuation.messageId(), continuation.conversationId(), "row-1|resume|d-1", continuation.idempotencyKey(),
                continuation.recipient(), continuation.state(), continuation.attempts(), continuation.nextAttemptAt(), null, null, null,
                continuation.createdAt(), continuation.updatedAt(), continuation.expiresAt());
        ledger().insertIfAbsent(notice);
        ledger().insertIfAbsent(continuation);
        ledger().addReplyRecipients(recipientsOf(notice, "alice@example.com", "bob@example.com"));
        ledger().addReplyRecipients(recipientsOf(continuation, "alice@example.com"));

        assertTrue(ledger().hasSentReply("conv-7", "alice@example.com"), "the continuation reached its To");
        assertFalse(ledger().hasSentReply("conv-7", "bob@example.com"), "a Cc of the notice only was never sent the continuation");
        assertEquals(1, ledger().countSentReplies("conv-7"), "the notice is not a reply that carried content");
        assertEquals(0, ledger().countSentRepliesTo("conv-7", "bob@example.com"));
        assertEquals(Set.of("row-1"), ledger().answeredMailIdsSentTo("conv-7", "alice@example.com"));
        assertTrue(ledger().answeredMailIdsSentTo("conv-7", "bob@example.com").isEmpty());
    }

    @Test
    @DisplayName("participants: the sent replies of a conversation, counted in all and per address (To or Cc)")
    default void sentReplyCounts() {
        LedgerEntry first = reply("int-1", "conv-3", "reply:c1", "alice@example.com", State.SENT, NOW);
        LedgerEntry second = reply("int-1", "conv-3", "reply:c2", "alice@example.com", State.SENT, NOW);
        LedgerEntry unsent = reply("int-1", "conv-3", "reply:c3", "bob@example.com", State.FAILED, NOW);
        ledger().insertIfAbsent(first);
        ledger().insertIfAbsent(second);
        ledger().insertIfAbsent(unsent);
        ledger().addReplyRecipients(recipientsOf(first, "alice@example.com", "bob@example.com"));
        ledger().addReplyRecipients(recipientsOf(second, "alice@example.com"));
        ledger().addReplyRecipients(recipientsOf(unsent, "bob@example.com"));

        assertEquals(2, ledger().countSentReplies("conv-3"));
        assertEquals(2, ledger().countSentRepliesTo("conv-3", "alice@example.com"), "she read every reply");
        assertEquals(1, ledger().countSentRepliesTo("conv-3", "bob@example.com"), "he missed the second; the failed one does not count");
        assertEquals(0, ledger().countSentRepliesTo("conv-3", "carol@example.com"));
        assertEquals(0, ledger().countSentReplies("conv-none"));
    }

    /**
     * An inbound mail that ran a turn in {@code conversationId}, and a reply row
     * answering {@code mailId}.
     */
    private static LedgerEntry turnMail(String id, String conversationId) {
        return new LedgerEntry(id, "int-1", Kind.TRIGGER, Direction.IN, "<" + id + "@example.com>", conversationId, "imap:INBOX:1:1", "in:" + id,
                "alice@example.com", State.DONE, 1, null, null, null, null, NOW, NOW, NOW.plus(Duration.ofDays(30)));
    }

    private static LedgerEntry answer(String mailId, String kind, String conversationId, String recipient, State state) {
        return new LedgerEntry(UUID.randomUUID().toString(), "int-1", Kind.REPLY, Direction.OUT, "<eddi." + UUID.randomUUID() + "@contoso.com>",
                conversationId, mailId + "|" + kind + "|1", "reply:" + UUID.randomUUID(), recipient, state, 1, NOW, null, null, null, NOW, NOW,
                NOW.plus(Duration.ofDays(30)));
    }

    @Test
    @DisplayName("per-turn coverage: a pause notice and its resume reply cover one turn once, so they cannot stand in for a later unanswered turn")
    default void turnCoverage() {
        ledger().insertIfAbsent(turnMail("m-1", "conv-9"));
        ledger().insertIfAbsent(turnMail("m-2", "conv-9"));
        ledger().insertIfAbsent(turnMail("m-other", "conv-elsewhere"));
        LedgerEntry pause = answer("m-1", "pause", "conv-9", "alice@example.com", State.SENT);
        LedgerEntry resume = answer("m-1", "reply", "conv-9", "alice@example.com", State.SENT);
        LedgerEntry queued = answer("m-2", "reply", "conv-9", "alice@example.com", State.PENDING);
        ledger().insertIfAbsent(pause);
        ledger().insertIfAbsent(resume);
        ledger().insertIfAbsent(queued);
        ledger().addReplyRecipients(recipientsOf(pause, "alice@example.com", "bob@example.com"));
        ledger().addReplyRecipients(recipientsOf(resume, "alice@example.com", "bob@example.com"));
        ledger().addReplyRecipients(recipientsOf(queued, "alice@example.com"));

        assertEquals(Set.of("m-1", "m-2"), ledger().turnMailIds("conv-9"));
        assertEquals(Set.of("m-1"), ledger().answeredMailIdsSentTo("conv-9", "bob@example.com"),
                "two sent rows, one turn; the second turn's reply is still queued");
        assertEquals(Set.of("m-1"), ledger().answeredMailIdsSentTo("conv-9", "alice@example.com"), "a queued reply covers nothing yet");
        assertEquals(Set.of(), ledger().answeredMailIdsSentTo("conv-9", "carol@example.com"));
        assertEquals(Set.of(), ledger().turnMailIds("conv-none"));
    }

    @Test
    @DisplayName("a mail refused after it named the conversation never ran a turn, so it is not required to be answered")
    default void turnCoverageSkipsRefusedMail() {
        ledger().insertIfAbsent(turnMail("m-1", "conv-8"));
        LedgerEntry tooLarge = new LedgerEntry("m-big", "int-1", Kind.TRIGGER, Direction.IN, "<m-big@example.com>", "conv-8", "imap:INBOX:1:2",
                "in:m-big", "alice@example.com", State.REFUSED, 1, null, null, null, "input_too_large", NOW, NOW, NOW.plus(Duration.ofDays(30)));
        ledger().insertIfAbsent(tooLarge);

        assertEquals(Set.of("m-1"), ledger().turnMailIds("conv-8"), "the refused mail ran no turn and has no reply to wait for");
    }

    @Test
    @DisplayName("GDPR: recipients are found by address; erasing an address removes its entries and the children of its rows")
    default void recipientErasure() {
        LedgerEntry toAlice = reply("int-1", "conv-5", "reply:g1", "alice@example.com", State.SENT, NOW);
        LedgerEntry toBob = reply("int-1", "conv-6", "reply:g2", "bob@example.com", State.SENT, NOW);
        ledger().insertIfAbsent(toAlice);
        ledger().insertIfAbsent(toBob);
        ledger().addReplyRecipients(recipientsOf(toAlice, "alice@example.com", "carol@example.com"));
        ledger().addReplyRecipients(recipientsOf(toBob, "bob@example.com", "alice@example.com", "carol@example.com"));

        assertEquals(2, ledger().findReplyRecipientsByAddress("alice@example.com").size(), "To of one, Cc of the other");
        assertEquals(1, ledger().deleteByRecipient("alice@example.com"), "her own row");
        assertTrue(ledger().findReplyRecipientsByAddress("alice@example.com").isEmpty(), "her Cc entry on bob's reply too");
        assertTrue(ledger().findReplyRecipients(toAlice.id()).isEmpty(), "the children of her row");
        assertEquals(List.of("bob@example.com", "carol@example.com"),
                ledger().findReplyRecipients(toBob.id()).stream().map(ReplyRecipient::address).toList(), "bob's reply keeps its other recipients");
        assertFalse(ledger().hasSentReply("conv-6", "alice@example.com"));
    }

    @Test
    @DisplayName("retention removes reply recipients with their rows")
    default void recipientRetention() {
        LedgerEntry old = new LedgerEntry(UUID.randomUUID().toString(), "int-1", Kind.REPLY, Direction.OUT, "<eddi.old@contoso.com>", "conv-4",
                "row|reply|0", "reply:old", "alice@example.com", State.SENT, 1, null, null, null, null, NOW.minus(Duration.ofDays(31)),
                NOW.minus(Duration.ofDays(31)), NOW.minus(Duration.ofSeconds(1)));
        ledger().insertIfAbsent(old);
        ledger().addReplyRecipients(recipientsOf(old, "alice@example.com", "bob@example.com"));
        ledger().deleteExpired(NOW);
        assertTrue(ledger().findReplyRecipients(old.id()).isEmpty());
        assertTrue(ledger().findReplyRecipientsByAddress("bob@example.com").isEmpty());
    }

    @Test
    @DisplayName("replies: a bounce moves a SENT reply to FAILED by a conditional transition, once")
    default void bounceTransition() {
        LedgerEntry sent = reply("int-1", "conv-9", "reply:e", "alice@example.com", State.SENT, NOW);
        ledger().insertIfAbsent(sent);

        assertTrue(ledger().transition(sent.id(), State.SENT, State.FAILED, null, null, "BOUNCED: 5.1.1", false, NOW));
        assertFalse(ledger().transition(sent.id(), State.SENT, State.FAILED, null, null, "BOUNCED: 5.1.1", false, NOW));
        LedgerEntry after = ledger().findById(sent.id()).orElseThrow();
        assertEquals(State.FAILED, after.state());
        assertEquals("BOUNCED: 5.1.1", after.lastError());
        assertEquals("conv-9", after.conversationId());
    }

    @Test
    @DisplayName("approval hold: its own fields, changed only conditionally, untouched by a transition, a deferral or a claim")
    default void approvalHold() {
        LedgerEntry row = inbound("int-1", "<held@example.com>", "alice@example.com", NOW);
        ledger().insertIfAbsent(row);
        String hash = "0123456789abcdef".repeat(4);

        assertTrue(ledger().transitionApproval(row.id(), null, "email_gate:awaiting_start", hash, NOW));
        assertFalse(ledger().transitionApproval(row.id(), null, "email_gate:awaiting_start", hash, NOW), "only from the expected state");
        assertTrue(ledger().transition(row.id(), State.RECEIVED, State.DONE, "conv-h", null, "email_gate:awaiting_start", false, NOW));

        LedgerEntry held = ledger().findById(row.id()).orElseThrow();
        assertEquals("email_gate:awaiting_start", held.approvalState());
        assertEquals(hash, held.contentHash());
        assertEquals(List.of(row.id()), ledger().findByApprovalState("email_gate:awaiting_start", NOW, 10).stream().map(LedgerEntry::id).toList(),
                "a held row without a due time is found");

        assertTrue(ledger().transitionApproval(row.id(), "email_gate:awaiting_start", "email_gate:start_approved", null, NOW));
        assertTrue(ledger().transition(row.id(), State.DONE, State.RECEIVED, null, NOW, "email_gate:start_approved", false, NOW));
        // A deferral and a claim rewrite lastError; the approval stays.
        assertTrue(ledger().transition(row.id(), State.RECEIVED, State.RECEIVED, null, NOW.plusSeconds(60), "conversation_busy", false, NOW));
        assertTrue(ledger().transition(row.id(), State.RECEIVED, State.CLAIMED, null, NOW.plusSeconds(60), null, true, NOW));
        LedgerEntry claimed = ledger().findById(row.id()).orElseThrow();
        assertNull(claimed.lastError());
        assertEquals("email_gate:start_approved", claimed.approvalState());
        assertEquals(hash, claimed.contentHash(), "a null hash keeps the recorded one");
        assertTrue(ledger().findByApprovalState("email_gate:awaiting_start", NOW, 10).isEmpty());

        LedgerEntry later = inbound("int-1", "<later@example.com>", "alice@example.com", NOW);
        ledger().insertIfAbsent(later);
        ledger().transitionApproval(later.id(), null, "email_gate:awaiting_start", hash, NOW);
        ledger().transition(later.id(), State.RECEIVED, State.DONE, "conv-l", NOW.plusSeconds(600), "email_gate:awaiting_start", false, NOW);
        assertTrue(ledger().findByApprovalState("email_gate:awaiting_start", NOW, 10).isEmpty(), "not due before its next look");
        assertEquals(1, ledger().findByApprovalState("email_gate:awaiting_start", NOW.plusSeconds(601), 10).size());
    }

    @Test
    @DisplayName("held mail (v3 C3): HELD is its own, non-terminal state; the review, verdict and hash round-trip and survive transitions")
    default void heldMailRoundTrip() {
        assertFalse(State.HELD.isTerminal());
        LedgerEntry row = inbound("int-1", "<held-1@example.com>", "stranger@partner.com", NOW);
        assertTrue(ledger().insertIfAbsent(row));
        String review = EmailReviewState.held(List.of(EmailReviewState.UNAUTHENTICATED, EmailReviewState.NOT_ALLOWLISTED));
        assertEquals("held:not_allowlisted+unauthenticated", review);
        assertTrue(ledger().transitionReview(row.id(), State.RECEIVED, State.HELD, review, "fail", "abc123", NOW.plus(Duration.ofDays(7)),
                "held:not_allowlisted+unauthenticated", NOW));
        assertFalse(ledger().transitionReview(row.id(), State.RECEIVED, State.HELD, review, "fail", "abc123", NOW, "x", NOW),
                "conditional on the state it is in");
        LedgerEntry held = ledger().findById(row.id()).orElseThrow();
        assertEquals(State.HELD, held.state());
        assertEquals(review, held.review());
        assertEquals("fail", held.authVerdict());
        assertEquals("abc123", held.contentHash());
        assertEquals(NOW.plus(Duration.ofDays(7)), held.nextAttemptAt());
        // An unrelated transition (a deferral, the approval gate) keeps the review
        // fields.
        assertTrue(ledger().transitionApproval(row.id(), null, "email_gate:x", null, NOW));
        assertEquals(review, ledger().findById(row.id()).orElseThrow().review());
        assertEquals("fail", ledger().findById(row.id()).orElseThrow().authVerdict());
        // Released: back to RECEIVED, the verdict kept when not given again.
        String released = EmailReviewState.released(EmailReviewState.RUN_ONCE, EmailReviewState.reasons(review));
        assertTrue(ledger().transitionReview(row.id(), State.HELD, State.RECEIVED, released, null, null, NOW, "review_released", NOW));
        assertFalse(ledger().transitionReview(row.id(), State.HELD, State.REFUSED, "discarded:x", null, null, null, "review_discarded", NOW),
                "a second reviewer loses");
        assertTrue(ledger().transition(row.id(), State.RECEIVED, State.RECEIVED, null, NOW, "auth_temporary", false, NOW));
        LedgerEntry after = ledger().findById(row.id()).orElseThrow();
        assertEquals(released, after.review());
        assertEquals("fail", after.authVerdict());
        assertEquals("abc123", after.contentHash());
        assertEquals(List.of(EmailReviewState.NOT_ALLOWLISTED, EmailReviewState.UNAUTHENTICATED), EmailReviewState.reasons(after.review()));
        assertTrue(EmailReviewState.anonymousRelease(after));
    }

    @Test
    @DisplayName("held mail: the review queue lists HELD rows of one integration, oldest first")
    default void heldQueue() {
        LedgerEntry first = inbound("int-1", "<q1@example.com>", "a@partner.com", NOW.minusSeconds(20));
        LedgerEntry second = inbound("int-1", "<q2@example.com>", "b@partner.com", NOW.minusSeconds(10));
        LedgerEntry other = inbound("int-2", "<q3@example.com>", "c@partner.com", NOW);
        LedgerEntry notHeld = inbound("int-1", "<q4@example.com>", "d@partner.com", NOW);
        for (LedgerEntry row : List.of(second, first, other, notHeld)) {
            assertTrue(ledger().insertIfAbsent(row));
        }
        for (LedgerEntry row : List.of(second, first, other)) {
            assertTrue(ledger().transitionReview(row.id(), State.RECEIVED, State.HELD, "held:not_allowlisted", "aligned-pass", null,
                    NOW.plusSeconds(3600), "held:not_allowlisted", NOW));
        }
        assertEquals(List.of(first.id(), second.id()), ledger().findHeld("int-1", 10).stream().map(LedgerEntry::id).toList());
        assertEquals(List.of(first.id()), ledger().findHeld("int-1", 1).stream().map(LedgerEntry::id).toList());
        assertEquals(List.of(other.id()), ledger().findHeld("int-2", 10).stream().map(LedgerEntry::id).toList());
        assertTrue(ledger().findDue(Kind.TRIGGER, State.HELD, NOW, 10).isEmpty(), "not expired yet");
        assertEquals(3, ledger().findDue(Kind.TRIGGER, State.HELD, NOW.plusSeconds(3601), 10).size(), "the expiry sweep finds them");
    }

    @Test
    @DisplayName("held mail: the daily caps count every mail ever held today, per integration and per sender domain - a discard frees nothing")
    default void heldCounts() {
        LedgerEntry a = inbound("int-1", "<c1@example.com>", "a@partner.com", NOW);
        LedgerEntry b = inbound("int-1", "<c2@example.com>", "b@sub.partner.com", NOW);
        LedgerEntry c = inbound("int-1", "<c3@example.com>", "c@other_x.com", NOW);
        LedgerEntry forged = inbound("int-1", "<c6@example.com>", "f@partner.com", NOW);
        LedgerEntry heldYesterday = inbound("int-1", "<c4@example.com>", "d@partner.com", NOW);
        LedgerEntry arrivedEarlier = inbound("int-1", "<c7@example.com>", "g@partner.com", NOW.minus(Duration.ofDays(2)));
        LedgerEntry plain = inbound("int-1", "<c5@example.com>", "e@partner.com", NOW);
        for (LedgerEntry row : List.of(a, b, c, forged, heldYesterday, arrivedEarlier, plain)) {
            assertTrue(ledger().insertIfAbsent(row));
        }
        for (LedgerEntry row : List.of(a, b, c, arrivedEarlier)) {
            assertTrue(ledger().transitionReview(row.id(), State.RECEIVED, State.HELD, "held:not_allowlisted", "aligned-pass", null, NOW, "held",
                    NOW));
        }
        assertTrue(ledger().transitionReview(forged.id(), State.RECEIVED, State.HELD, "held:not_allowlisted+unauthenticated", "fail", null, NOW,
                "held", NOW));
        assertTrue(ledger().transitionReview(heldYesterday.id(), State.RECEIVED, State.HELD, "held:not_allowlisted", "aligned-pass", null, NOW,
                "held", NOW.minus(Duration.ofDays(1))));
        assertTrue(
                ledger().transitionReview(a.id(), State.HELD, State.REFUSED, "discarded:not_allowlisted", null, null, null, "review_discarded", NOW));
        Instant today = NOW.minus(Duration.ofHours(1));
        assertEquals(5, ledger().countHeldSince("int-1", null, null, today), "by when it was held: a mail that arrived earlier counts today");
        assertEquals(2, ledger().countHeldSince("int-1", "partner.com", true, today),
                "exact domain, aligned only, the discarded one included - the forged one is not partner.com's");
        assertEquals(1, ledger().countHeldSince("int-1", "other_x.com", true, today), "an underscore is not a wildcard");
        assertEquals(0, ledger().countHeldSince("int-1", "otherxx.com", true, today));
        assertEquals(1, ledger().countHeldSince("int-1", "anything.com", false, today), "unauthenticated mail shares one bucket");
        assertEquals(0, ledger().countHeldSince("int-2", null, null, today));
        assertNotNull(ledger().findById(forged.id()).orElseThrow().heldAt());
    }

    @Test
    @DisplayName("held mail: a release can extend the retention of the row, never shorten it")
    default void releaseExtendsRetention() {
        LedgerEntry row = inbound("int-1", "<x1@example.com>", "a@partner.com", NOW);
        assertTrue(ledger().insertIfAbsent(row));
        assertTrue(ledger().transitionReview(row.id(), State.RECEIVED, State.HELD, "held:not_allowlisted", "aligned-pass", null, NOW, "held", NOW));
        Instant later = NOW.plus(Duration.ofDays(60));
        assertTrue(ledger().transitionReview(row.id(), State.HELD, State.RECEIVED, "released:runOnce:not_allowlisted", null, null, NOW,
                "review_released", later, NOW));
        assertEquals(later, ledger().findById(row.id()).orElseThrow().expiresAt());
        assertTrue(ledger().transitionReview(row.id(), State.RECEIVED, State.RECEIVED, "released:runOnce:not_allowlisted:anon", null, null, NOW,
                "x", NOW, NOW));
        assertEquals(later, ledger().findById(row.id()).orElseThrow().expiresAt(), "never shortened");
    }

    @Test
    @DisplayName("held mail: a released row is due for resubmission without a conversation")
    default void releasedRowsAreResubmitted() {
        LedgerEntry held = inbound("int-1", "<r1@example.com>", "a@partner.com", NOW);
        LedgerEntry plain = inbound("int-1", "<r2@example.com>", "b@partner.com", NOW);
        assertTrue(ledger().insertIfAbsent(held));
        assertTrue(ledger().insertIfAbsent(plain));
        assertTrue(ledger().transition(plain.id(), State.RECEIVED, State.RECEIVED, null, NOW, "auth_temporary", false, NOW));
        assertTrue(ledger().transitionReview(held.id(), State.RECEIVED, State.HELD, "held:not_allowlisted", "aligned-pass", "h", NOW, "held", NOW));
        assertTrue(ledger().findDueResubmissions("int-1", NOW, 10).isEmpty(), "neither a held row nor a plain deferral without a conversation");
        assertTrue(ledger().transitionReview(held.id(), State.HELD, State.RECEIVED, "released:runOnce:not_allowlisted", null, null, NOW,
                "review_released", NOW));
        assertEquals(List.of(held.id()), ledger().findDueResubmissions("int-1", NOW, 10).stream().map(LedgerEntry::id).toList());
    }

    @Test
    @DisplayName("send-out row: the requester is stored, found and erased like the recipient; sent-to and the daily count")
    default void sendOutRow() {
        LedgerEntry pending = new LedgerEntry(UUID.randomUUID().toString(), "int-1", Kind.SENDOUT, Direction.OUT, "<so-1@eddi.example>", null,
                "sendout:conv-r:call-1", "sendout:conv-r:call-1", "jane@customer.com", State.PENDING, 1, NOW, "claim-1", null, null, NOW, NOW,
                NOW.plus(Duration.ofDays(30)), "sendout").withRequester("staff@company.com");
        assertTrue(ledger().insertIfAbsent(pending));
        assertEquals("staff@company.com", ledger().findById(pending.id()).orElseThrow().requester(), "the requester survives the store");
        assertFalse(ledger().hasSentOut("int-1", "jane@customer.com"), "not sent yet");
        assertEquals(1, ledger().countByThreadSince("int-1", "sendout", Kind.SENDOUT, NOW.minusSeconds(1)), "counted for the daily cap");

        assertTrue(ledger().complete(pending.id(), "claim-1", State.SENT, "250 OK", null, NOW));
        assertTrue(ledger().hasSentOut("int-1", "jane@customer.com"));
        assertFalse(ledger().hasSentOut("int-2", "jane@customer.com"), "per integration");
        assertEquals("staff@company.com", ledger().findById(pending.id()).orElseThrow().requester(), "a completion keeps the requester");

        assertEquals(List.of(pending.id()), ledger().findByRecipient("staff@company.com").stream().map(LedgerEntry::id).toList(),
                "the requester's export finds the row");
        assertEquals(1, ledger().deleteByRecipient("staff@company.com"), "the requester's erasure strips it");
        LedgerEntry stripped = ledger().findById(pending.id()).orElseThrow();
        assertNull(stripped.requester());
        assertNull(stripped.recipient());
        assertNull(stripped.providerId());
        assertTrue(ledger().findByRecipient("jane@customer.com").isEmpty());
    }
}
