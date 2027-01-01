/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard;
import ai.labs.eddi.engine.gdpr.erasure.ErasureMetrics;
import ai.labs.eddi.engine.gdpr.erasure.InMemoryErasureTombstoneStore;
import ai.labs.eddi.engine.memory.OwedMemoryWriter.Outcome;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * An owed memory against an erasure of its user, before and during the write.
 */
@DisplayName("OwedMemoryWriter")
class OwedMemoryWriterTest {

    private static final Instant SAID = Instant.now().minusSeconds(60);

    private final InMemoryErasureTombstoneStore records = new InMemoryErasureTombstoneStore();
    private IUserMemoryStore store;
    private ErasureGuard guard;
    private OwedMemoryWriter writer;

    @BeforeEach
    void setUp() {
        store = mock(IUserMemoryStore.class);
        guard = new ErasureGuard(records, List.of(), new ErasureMetrics(new SimpleMeterRegistry()), Duration.ofDays(400), Duration.ofSeconds(1),
                Duration.ofMinutes(5), Clock.systemUTC());
        writer = new OwedMemoryWriter(store, guard);
    }

    private static UserMemoryEntry entry(String id) {
        return new UserMemoryEntry(id, "alice", "diet", "vegan", "fact", Visibility.self, "agent-1", List.of(), "conv-1", false, 0,
                Instant.now(), Instant.now());
    }

    private void erased() {
        guard.tombstoneUser("alice", List.of());
    }

    @Test
    @DisplayName("nobody was erased: the empty slot is filled")
    void written() throws Exception {
        when(store.insertIfAbsent(any())).thenReturn("row-1");

        assertEquals(Outcome.WRITTEN, writer.write(entry(null), null, SAID));
        verify(store, never()).deleteEntry(any());
    }

    @Test
    @DisplayName("somebody else filled the slot first: left as it is")
    void slotTaken() throws Exception {
        assertEquals(Outcome.SLOT_CHANGED, writer.write(entry(null), null, SAID));
    }

    @Test
    @DisplayName("the user was erased after the memory was said: not written")
    void erasedBefore() throws Exception {
        erased();

        assertEquals(Outcome.ERASED, writer.write(entry(null), null, SAID));
        assertEquals(Outcome.ERASED, writer.write(entry(null), null, null), "a memory without a time may be from before");
        verify(store, never()).insertIfAbsent(any());
    }

    @Test
    @DisplayName("said after the erasure: a new memory of a user who came back")
    void saidAfterTheErasure() throws Exception {
        erased();
        when(store.insertIfAbsent(any())).thenReturn("row-1");

        // Past the clock skew the guard allows for.
        assertEquals(Outcome.WRITTEN, writer.write(entry(null), null, Instant.now().plusSeconds(3600)));
    }

    @Test
    @DisplayName("erased between the check and the insert: the row is removed again")
    void erasedWhileWriting() throws Exception {
        when(store.insertIfAbsent(any())).thenAnswer(inv -> {
            erased();
            return "row-1";
        });

        assertThrows(ResourceStoreException.class, () -> writer.write(entry(null), null, SAID));
        verify(store).deleteEntry("row-1");
    }

    @Test
    @DisplayName("the erasure records cannot be read: not written, still owed")
    void unreadableRecords() throws Exception {
        records.failReads = true;

        assertThrows(ResourceStoreException.class, () -> writer.write(entry(null), null, SAID));
        verify(store, never()).insertIfAbsent(any());
    }

    @Test
    @DisplayName("over an entry that was read the store's own condition decides")
    void overAnExistingEntry() throws Exception {
        var read = entry("row-0");
        when(store.upsertIfUnchanged(any(), any())).thenReturn(true, false);

        assertEquals(Outcome.WRITTEN, writer.write(entry(null), read, SAID));
        assertEquals(Outcome.SLOT_CHANGED, writer.write(entry(null), read, SAID));
        verify(store, never()).insertIfAbsent(any());
    }

    @Test
    @DisplayName("an erasure waits for a write that is running")
    void theErasureWaits() throws Exception {
        var inserting = new CountDownLatch(1);
        var go = new CountDownLatch(1);
        when(store.insertIfAbsent(any())).thenAnswer(inv -> {
            inserting.countDown();
            assertTrue(go.await(10, TimeUnit.SECONDS));
            return "row-1";
        });
        var write = CompletableFuture.supplyAsync(() -> {
            try {
                return writer.write(entry(null), null, SAID);
            } catch (ResourceStoreException e) {
                throw new IllegalStateException(e);
            }
        });
        assertTrue(inserting.await(10, TimeUnit.SECONDS));

        assertFalse(writer.awaitDrained(Duration.ofMillis(50)));
        go.countDown();
        assertEquals(Outcome.WRITTEN, write.get(10, TimeUnit.SECONDS));
        assertTrue(writer.awaitDrained(Duration.ofSeconds(10)));
    }
}
