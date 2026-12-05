/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit;

import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.datastore.postgres.PostgresText;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;
import java.lang.reflect.Field;
import java.nio.channels.SeekableByteChannel;
import java.io.IOException;
import java.util.Arrays;
import ai.labs.eddi.engine.cluster.KvKeys;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.ArgumentMatchers.anyString;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * One entry the store refuses on its own content must cost nothing but that
 * entry; a store that is down must still take the back-off path.
 */
@DisplayName("AuditLedgerService - a poisoned entry does not take its batch down")
class AuditLedgerPoisonEntryTest {

    /** What PostgresAuditStore answers to {@link IAuditStore#storableText()}. */
    private static final UnaryOperator<String> POSTGRES_TEXT = PostgresText::text;

    @TempDir
    Path tempDir;

    private IAuditStore store;
    private Path deadLetter;
    private final List<AuditEntry> stored = new ArrayList<>();

    @BeforeEach
    void setUp() {
        store = mock(IAuditStore.class);
        deadLetter = tempDir.resolve("deadletter.jsonl");
        doReturn(true).when(store).supportsSequence();
    }

    private AuditLedgerService ledger() {
        var service = AuditLedgerService.createForTesting(store, true, 60, null, new SimpleMeterRegistry(), 1000, deadLetter.toString());
        service.init();
        return service;
    }

    private static AuditEntry entry(String id, String conversationId, Map<String, Object> input) {
        return new AuditEntry(id, conversationId, "agent", 1, "user", "production", 0, "task", "LlmTask", 0, 5L, input, Map.of("text", "out"), null,
                null, List.of("a"), 0.0, Instant.now(), null, null);
    }

    private static RuntimeException refusal(String sqlState) {
        return new RuntimeException("Failed to insert audit entry", new SQLException("refused", sqlState));
    }

    /**
     * The batch write fails as a whole; single inserts fail only for ids starting
     * "poison".
     */
    private void storeRejectsPoisonEntries() {
        doThrow(refusal("22P05")).when(store).appendBatch(anyList());
        doAnswer(invocation -> {
            AuditEntry e = invocation.getArgument(0);
            if (e.id().startsWith("poison")) {
                throw refusal("22P05");
            }
            stored.add(e);
            return null;
        }).when(store).appendEntry(any());
    }

    @Test
    @DisplayName("four consecutive poison entries do not count as an outage: every other entry is stored")
    void poisonEntriesAreIsolated() throws Exception {
        storeRejectsPoisonEntries();
        var service = ledger();
        service.submit(entry("ok-1", "conv-a", Map.of("text", "x")));
        service.submit(entry("poison-1", "conv-b", Map.of("text", "x")));
        service.submit(entry("poison-2", "conv-b", Map.of("text", "x")));
        service.submit(entry("poison-3", "conv-b", Map.of("text", "x")));
        service.submit(entry("poison-4", "conv-b", Map.of("text", "x")));
        service.submit(entry("ok-2", "conv-c", Map.of("text", "x")));
        service.submit(entry("ok-3", "conv-a", Map.of("text", "x")));

        service.flush();

        assertEquals(List.of("ok-1", "ok-2", "ok-3"), stored.stream().map(AuditEntry::id).toList());
        assertEquals(0, service.getQueueSize(), "a refused entry is not re-queued for another three rounds");
        List<String> lines = Files.readAllLines(deadLetter);
        assertEquals(4, lines.size());
        assertTrue(lines.stream().allMatch(l -> l.contains("\"reason\":\"store rejected the entry: SQLException SQLState 22P05\"")),
                lines.toString());
        assertTrue(lines.get(0).contains("\"id\":\"poison-1\""));
        assertEquals(4, service.undeliveredSequences("conv-b").size(), "the verifier can tell these gaps were the ledger's own");
        assertTrue(service.undeliveredSequences("conv-a").isEmpty());
    }

    @Test
    @DisplayName("a refused entry no dead-letter sink accepts is held and delivered once a sink accepts it")
    void aRefusedEntryIsHeldUntilTheSinkAcceptsIt() throws Exception {
        storeRejectsPoisonEntries();
        // the sink's directory cannot be created: its parent is a regular file
        Path blocker = Files.createFile(tempDir.resolve("blocker"));
        deadLetter = blocker.resolve("deadletter.jsonl");
        var service = ledger();
        service.submit(entry("ok-1", "conv-a", Map.of("text", "x")));
        service.submit(entry("poison-1", "conv-b", Map.of("text", "x")));

        service.flush();

        assertEquals(List.of("ok-1"), stored.stream().map(AuditEntry::id).toList());
        assertEquals(1, service.getPendingDeadLetterCount(), "no sink took the record, so the entry is not given up");
        assertEquals(0, service.getQueueSize(), "the store refuses its content, so it is not offered to the store again");

        Files.delete(blocker);
        service.flush();
        service.flush();

        assertEquals(0, service.getPendingDeadLetterCount());
        List<String> lines = Files.readAllLines(deadLetter);
        assertEquals(1, lines.size(), "delivered exactly once: " + lines);
        assertTrue(lines.get(0).contains("\"id\":\"poison-1\""));
        assertTrue(lines.get(0).contains("\"reason\":\"store rejected the entry: SQLException SQLState 22P05\""), lines.get(0));
    }

    @Test
    @DisplayName("held entries are offered to the sink after the flush's fresh entries are stored, not ahead of them")
    void freshEntriesAreStoredBeforeTheHeldBacklogIsRetried() throws Exception {
        storeRejectsPoisonEntries();
        Path blocker = Files.createFile(tempDir.resolve("blocker"));
        deadLetter = blocker.resolve("deadletter.jsonl");
        var service = ledger();
        service.submit(entry("poison-1", "conv-b", Map.of("text", "x")));
        service.flush();
        assertEquals(1, service.getPendingDeadLetterCount());

        List<Boolean> sinkWrittenWhenStored = new ArrayList<>();
        doAnswer(invocation -> {
            sinkWrittenWhenStored.add(Files.exists(deadLetter));
            stored.add(invocation.getArgument(0));
            return null;
        }).when(store).appendEntry(any());
        Files.delete(blocker);
        service.submit(entry("ok-2", "conv-a", Map.of("text", "x")));

        service.flush();

        assertEquals(List.of(false), sinkWrittenWhenStored, "the fresh entry was stored before the backlog reached the sink");
        assertEquals(0, service.getPendingDeadLetterCount());
        assertEquals(1, Files.readAllLines(deadLetter).size());
    }

    @Test
    @DisplayName("a held entry that cannot be prepared stays held, unpublished, and fresh entries are still stored")
    void aHeldEntryThatCannotBePreparedDoesNotStopTheFlush() throws Exception {
        storeRejectsPoisonEntries();
        Path blocker = Files.createFile(tempDir.resolve("blocker"));
        deadLetter = blocker.resolve("deadletter.jsonl");
        var service = ledger();
        service.submit(entry("poison-1", "conv-b", Map.of("text", "x")));
        service.flush();
        assertEquals(1, service.getPendingDeadLetterCount());

        // re-signing a redacted held entry verifies it first, and that can throw
        AtomicBoolean preparationFails = new AtomicBoolean(true);
        var spy = spy(service);
        doAnswer(invocation -> {
            AuditEntry e = invocation.getArgument(0);
            if (preparationFails.get() && e.id().startsWith("poison")) {
                throw new IllegalStateException("agent key store unreadable");
            }
            return invocation.callRealMethod();
        }).when(spy).pseudonymiseIfErased(any(), eq(true));
        Files.delete(blocker);
        spy.submit(entry("ok-2", "conv-a", Map.of("text", "x")));

        assertDoesNotThrow(spy::flush, "a failure here would cancel the scheduled flush");

        assertEquals(List.of("ok-2"), stored.stream().map(AuditEntry::id).toList());
        assertEquals(1, spy.getPendingDeadLetterCount(), "kept, not dropped");
        assertFalse(Files.exists(deadLetter), "and not published unprepared");

        preparationFails.set(false);
        spy.flush();

        assertEquals(0, spy.getPendingDeadLetterCount());
        List<String> lines = Files.readAllLines(deadLetter);
        assertEquals(1, lines.size(), lines.toString());
        assertTrue(lines.get(0).contains("\"id\":\"poison-1\""));
    }

    @Test
    @DisplayName("a connection failure still backs off: nothing is dead-lettered, everything is re-queued")
    void anOutageStillTakesTheBackOffPath() {
        doThrow(refusal("08006")).when(store).appendBatch(anyList());
        doThrow(refusal("08006")).when(store).appendEntry(any());
        var service = ledger();
        for (int i = 0; i < 6; i++) {
            service.submit(entry("e-" + i, "conv-" + i, Map.of("text", "x")));
        }

        service.flush();

        assertEquals(6, service.getQueueSize(), "the store was not answering, so nothing is given up on yet");
        assertFalse(Files.exists(deadLetter));
    }

    @Test
    @DisplayName("an unpaired surrogate in one dead letter cannot lose that line or the ones after it")
    void deadLetterWriterSurvivesMalformedText() throws Exception {
        storeRejectsPoisonEntries();
        var service = ledger();
        service.submit(entry("poison-1", "conv-a", Map.of("text", "bad \uD83D here")));
        service.submit(entry("poison-2", "conv-a", Map.of("text", "fine")));

        service.flush();

        List<String> lines = Files.readAllLines(deadLetter, StandardCharsets.UTF_8);
        assertEquals(2, lines.size());
        // escaped, not replaced: reading the record back restores the code unit the
        // HMAC was computed over, so a replayed entry still verifies
        assertTrue(lines.get(0).contains("bad \\uD83D here"), lines.get(0));
        Map<String, Object> record = new ObjectMapper().readValue(lines.get(0), new TypeReference<>() {
        });
        assertEquals("bad \uD83D here", ((Map<?, ?>) record.get("input")).get("text"));
        assertTrue(lines.get(1).contains("\"id\":\"poison-2\""));
    }

    @Test
    @DisplayName("escapeUnpairedSurrogates escapes lone surrogates only and leaves pairs and clean text as they are")
    void escapeUnpairedSurrogates() {
        String clean = "{\"t\":\"h\u00e9llo \uD83D\uDE00\"}";
        assertSame(clean, AuditLedgerService.escapeUnpairedSurrogates(clean));
        assertEquals("{\"t\":\"a\\uDE00b\\uD83D\"}", AuditLedgerService.escapeUnpairedSurrogates("{\"t\":\"a\uDE00b\uD83D\"}"));
    }

    @Test
    @DisplayName("lenientUtf8 replaces malformed input with U+FFFD and leaves valid text byte-identical")
    void lenientUtf8() throws CharacterCodingException {
        assertArrayEquals("héllo 😀".getBytes(StandardCharsets.UTF_8), AuditLedgerService.lenientUtf8("héllo 😀"));
        assertArrayEquals("a�b".getBytes(StandardCharsets.UTF_8), AuditLedgerService.lenientUtf8("a\uDE00b"));
        // the strict decoder accepts what was produced
        StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(AuditLedgerService.lenientUtf8("x\uD83D")));
    }

    @Test
    @DisplayName("undeliveredSequences finds the positions of a conversation id the store changes, asked with the id as the caller has it")
    void undeliveredSequencesAnswersForTheCallersRawId() throws Exception {
        doReturn(POSTGRES_TEXT).when(store).storableText();
        storeRejectsPoisonEntries();
        var service = ledger();
        String raw = "conv\u0000x";
        for (int i = 1; i <= 4; i++) {
            service.submit(entry("poison-" + i, raw, Map.of("text", "x")));
        }

        service.flush();

        assertEquals(4, service.undeliveredSequences(raw).size(), "the raw id must reach the positions tracked under the stored one");
        assertEquals(4, service.undeliveredSequences("conv\uFFFDx").size());
        assertTrue(service.undeliveredSequences("conv-other").isEmpty());
    }

    @Test
    @DisplayName("for a store that replaces NUL, the entry is made storable BEFORE it is signed")
    void nulIsReplacedBeforeSigning() {
        doReturn(POSTGRES_TEXT).when(store).storableText();
        var service = ledger();
        service.submit(new AuditEntry("n-1", "conv-a", "agent", 1, "us\u0000er", "production", 0, "task", "LlmTask", 0, 5L,
                Map.of("text", "a\u0000b", "nested", Map.of("k\u0000", List.of("x\u0000y"))), Map.of(), null, null, List.of("act\u0000"), 0.0,
                Instant.now(), null, null));

        service.flush();

        var captured = ArgumentCaptor.forClass(List.class);
        verify(store, times(1)).appendBatch(captured.capture());
        AuditEntry e = (AuditEntry) captured.getValue().getFirst();
        assertEquals("us�er", e.userId());
        assertEquals("a�b", e.input().get("text"));
        assertEquals(Map.of("k�", List.of("x�y")), e.input().get("nested"));
        assertEquals(List.of("act�"), e.actions());
    }

    /**
     * A payload value that is neither a String, a Map nor a List before the ledger
     * normalises it.
     */
    public static class Payload {
        private final String text;

        public Payload(String text) {
            this.text = text;
        }

        public String getText() {
            return text;
        }
    }

    @Test
    @DisplayName("a POJO payload and a conversation id holding NUL sign what the PostgreSQL layer will store, so the row verifies")
    void aSignedEntryStillVerifiesAfterThePostgresReplacement() throws Exception {
        doReturn(POSTGRES_TEXT).when(store).storableText();
        var signing = AuditLedgerService.createForTesting(store, true, 60, "test-master-key-for-the-audit-hmac-0123456789", new SimpleMeterRegistry(),
                1000, deadLetter.toString());
        signing.init();
        signing.submit(new AuditEntry("sign-1", "conv\u0000a", "agent\u0000", 1, "us\u0000er", "production", 0, "task", "LlmTask", 0, 5L,
                Map.of("pojo", new Payload("a\u0000b"), "arr", new String[]{"x\u0000"}, "set", Set.of("s\u0000"), "node",
                        new ObjectMapper().readTree("{\"n\":\"v\\u0000\"}")),
                Map.of("text", "out"), null, null, List.of("act\u0000"), 0.0, Instant.now(), null, null));

        signing.flush();

        var captured = ArgumentCaptor.forClass(List.class);
        verify(store).appendBatch(captured.capture());
        AuditEntry signed = (AuditEntry) captured.getValue().getFirst();
        assertNotNull(signed.hmac(), "the test needs a signing key");
        // what the PostgreSQL layer does to the row on the way in: identifiers are text
        // parameters, the
        // payload maps are serialised and bound as jsonb (both pass through
        // PostgresText)
        ObjectMapper mapper = new ObjectMapper();
        AuditEntry stored = new AuditEntry(signed.id(), PostgresText.text(signed.conversationId()), PostgresText.text(signed.agentId()),
                signed.agentVersion(), PostgresText.text(signed.userId()), PostgresText.text(signed.environment()), signed.stepIndex(),
                PostgresText.text(signed.taskId()), PostgresText.text(signed.taskType()), signed.taskIndex(), signed.durationMs(),
                roundTrip(mapper, signed.input()), roundTrip(mapper, signed.output()), roundTrip(mapper, signed.llmDetail()),
                roundTrip(mapper, signed.toolCalls()), signed.actions().stream().map(PostgresText::text).toList(), signed.cost(), signed.timestamp(),
                signed.hmac(), signed.agentSignature(), signed.sequence());

        assertFalse(signed.input().toString().contains("\u0000"), "nothing is left for the proxy to replace");
        assertEquals(AuditVerificationStatus.VALID, signing.verifyEntry(stored));
    }

    private static Map<String, Object> roundTrip(ObjectMapper mapper, Map<String, Object> map) throws Exception {
        if (map == null) {
            return null;
        }
        String json = PostgresText.json(mapper.writeValueAsString(map));
        return mapper.readValue(json, new TypeReference<Map<String, Object>>() {
        });
    }

    @Test
    @DisplayName("for a store that keeps NUL (MongoDB), the entry is left as it is")
    void nulIsKeptWhenTheStoreKeepsIt() {
        var service = ledger();
        service.submit(new AuditEntry("n-2", "conv-a", "agent", 1, "user", "production", 0, "task", "LlmTask", 0, 5L, Map.of("text", "a\u0000b"),
                Map.of(), null, null, List.of(), 0.0, Instant.now(), null, null));

        service.flush();

        var captured = ArgumentCaptor.forClass(List.class);
        verify(store).appendBatch(captured.capture());
        assertEquals("a\u0000b", ((AuditEntry) captured.getValue().getFirst()).input().get("text"));
    }

    @Test
    @DisplayName("a conversation id holding NUL chains its entries under the id the store holds")
    void sequencesAreKeyedByTheStoredConversationId() {
        doReturn(POSTGRES_TEXT).when(store).storableText();
        var service = ledger();
        service.submit(entry("c-1", "conv\u0000a", Map.of("text", "x")));
        service.submit(entry("c-2", "conv�a", Map.of("text", "x")));

        service.flush();

        var captured = ArgumentCaptor.forClass(List.class);
        verify(store).appendBatch(captured.capture());
        AuditEntry first = (AuditEntry) captured.getValue().get(0);
        AuditEntry second = (AuditEntry) captured.getValue().get(1);
        assertEquals("conv�a", first.conversationId());
        assertEquals("conv�a", second.conversationId());
        assertEquals(first.sequence() + 1, second.sequence(), "one chain: the two ids are one row key in the store");
    }

    @Test
    @DisplayName("a duplicate key on the single retry means the entry is stored: not dead-lettered, not re-queued")
    void aDuplicateKeyCountsAsStored() {
        doThrow(refusal("08006")).when(store).appendBatch(anyList());
        doAnswer(invocation -> {
            AuditEntry e = invocation.getArgument(0);
            if (e.id().startsWith("dup")) {
                throw refusal("23505");
            }
            stored.add(e);
            return null;
        }).when(store).appendEntry(any());
        var service = ledger();
        service.submit(entry("dup-1", "conv-a", Map.of("text", "x")));
        service.submit(entry("ok-1", "conv-a", Map.of("text", "x")));

        service.flush();

        assertEquals(List.of("ok-1"), stored.stream().map(AuditEntry::id).toList());
        assertEquals(0, service.getQueueSize());
        assertFalse(Files.exists(deadLetter));
        assertTrue(service.undeliveredSequences("conv-a").isEmpty());
    }

    @Test
    @DisplayName("an entry with nothing to replace comes back as the same instance (no copy per entry)")
    void cleanEntriesAreNotCopied() {
        AuditEntry clean = entry("x-1", "conv-a", Map.of("text", "plain 😀", "nested", Map.of("k", List.of("v", 1))));
        assertSame(clean, AuditLedgerService.withStorableIdentifiers(clean, POSTGRES_TEXT));
        assertSame(clean, AuditLedgerService.withStorablePayload(clean, POSTGRES_TEXT));
    }

    @Test
    @DisplayName("replacement keeps the key order of a map and the elements before the first change")
    void replacementKeepsOrder() {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("a", "1");
        input.put("b\u0000", List.of("x", "y\u0000", "z"));
        input.put("c", "3");
        AuditEntry replaced = AuditLedgerService.withStorablePayload(entry("x-2", "conv-a", input), POSTGRES_TEXT);
        assertEquals(List.of("a", "b�", "c"), List.copyOf(replaced.input().keySet()));
        assertEquals(List.of("x", "y�", "z"), replaced.input().get("b�"));
    }

    @Test
    @DisplayName("a held entry whose erasure could not be prepared still owes it after the erasure mark expires")
    void anUnpreparedErasureOutlivesTheErasureMark() throws Exception {
        storeRejectsPoisonEntries();
        Path blocker = Files.createFile(tempDir.resolve("blocker"));
        deadLetter = blocker.resolve("deadletter.jsonl");
        var service = ledger();
        service.submit(entry("poison-1", "conv-b", Map.of("text", "private words")));
        service.flush();
        assertEquals(1, service.getPendingDeadLetterCount());

        AtomicBoolean preparationFails = new AtomicBoolean(true);
        var spy = spy(service);
        doAnswer(invocation -> {
            if (preparationFails.get()) {
                throw new IllegalStateException("agent key store unreadable");
            }
            return invocation.callRealMethod();
        }).when(spy).rewriteForErasure(any(), anyString(), eq(true));
        spy.markUserErased("user");
        Files.delete(blocker);

        spy.flush();

        assertEquals(1, spy.getPendingDeadLetterCount(), "kept while the erasure cannot be applied");
        assertFalse(Files.exists(deadLetter), "and not published unredacted");

        // an hour later: the user-level mark is gone, the entry's obligation is not
        expireErasureMarks(spy);
        preparationFails.set(false);
        spy.flush();

        assertEquals(0, spy.getPendingDeadLetterCount());
        List<String> lines = Files.readAllLines(deadLetter);
        assertEquals(1, lines.size(), lines.toString());
        assertFalse(lines.get(0).contains("private words"), "delivered redacted: " + lines.get(0));
        assertFalse(lines.get(0).contains("\"userId\":\"user\""), "under the pseudonym: " + lines.get(0));
    }

    @SuppressWarnings("unchecked")
    private static void expireErasureMarks(AuditLedgerService service) throws ReflectiveOperationException {
        Field marks = AuditLedgerService.class.getDeclaredField("recentlyErasedUsers");
        marks.setAccessible(true);
        ((Map<String, Instant>) marks.get(service)).replaceAll((user, until) -> Instant.EPOCH);
    }

    @Test
    @DisplayName("a record whose write fails part-way is cut off, so the next record keeps a line of its own")
    void aPartialDeadLetterWriteIsCutBack() {
        var channel = new FlakyChannel(2, false);

        var result = AuditLedgerService.appendDeadLetterRecords(channel, records("a", "bb", "c"), false);

        assertEquals(List.of(1), result.notWritten(), "only the failed record is reported");
        assertFalse(result.tailTorn());
        assertEquals("a\nc\n", channel.text());
    }

    @Test
    @DisplayName("a partial record that cannot be cut off stops the writes, and the next write starts on a new line")
    void anUncutPartialDeadLetterWriteStopsTheBatch() {
        var channel = new FlakyChannel(2, true);

        var result = AuditLedgerService.appendDeadLetterRecords(channel, records("a", "bb", "c"), false);

        assertEquals(List.of(1, 2), result.notWritten(), "the failed record and every one after it");
        assertTrue(result.tailTorn());
        assertEquals("a\nb", channel.text());

        var next = AuditLedgerService.appendDeadLetterRecords(channel, records("d"), true);

        assertEquals(List.of(), next.notWritten());
        assertFalse(next.tailTorn());
        assertEquals("a\nb\nd\n", channel.text(), "the fragment is a line of its own; d is whole");
    }

    private static List<byte[]> records(String... lines) {
        List<byte[]> records = new ArrayList<>();
        for (String line : lines) {
            records.add((line + "\n").getBytes(StandardCharsets.UTF_8));
        }
        return records;
    }

    /** A file channel whose n-th write stores half its bytes and then fails. */
    private static final class FlakyChannel implements SeekableByteChannel {
        private final int failingWrite;
        private final boolean truncateFails;
        private byte[] data = new byte[0];
        private int writes;

        FlakyChannel(int failingWrite, boolean truncateFails) {
            this.failingWrite = failingWrite;
            this.truncateFails = truncateFails;
        }

        @Override
        public int write(ByteBuffer src) throws IOException {
            writes++;
            if (writes == failingWrite) {
                append(src, src.remaining() / 2);
                throw new IOException("No space left on device");
            }
            int n = src.remaining();
            append(src, n);
            return n;
        }

        private void append(ByteBuffer src, int n) {
            byte[] bytes = new byte[n];
            src.get(bytes);
            data = Arrays.copyOf(data, data.length + n);
            System.arraycopy(bytes, 0, data, data.length - n, n);
        }

        @Override
        public SeekableByteChannel truncate(long size) throws IOException {
            if (truncateFails) {
                throw new IOException("I/O error");
            }
            data = Arrays.copyOf(data, (int) Math.min(size, data.length));
            return this;
        }

        @Override
        public long size() {
            return data.length;
        }

        @Override
        public long position() {
            return data.length;
        }

        @Override
        public SeekableByteChannel position(long newPosition) {
            return this;
        }

        @Override
        public int read(ByteBuffer dst) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public void close() {
        }

        String text() {
            return new String(data, StandardCharsets.UTF_8);
        }
    }

    @Test
    @DisplayName("a gdpr-stop naming the stored form marks it: a queued entry under that form is rewritten on drain")
    void theStoredFormNamedByAGdprStopIsMarked() {
        doReturn(POSTGRES_TEXT).when(store).storableText();
        var service = ledger();
        AuditEntry queued = entry("e-1", "conv-a", Map.of("text", "x")).withUserId("us\uFFFDer");

        service.noteStoredUserIdHash(KvKeys.sha256("us\uFFFDer"));

        assertNotEquals("us\uFFFDer", service.pseudonymiseIfErased(queued, true).userId(), "the queued entry is pseudonymised");
    }
}
