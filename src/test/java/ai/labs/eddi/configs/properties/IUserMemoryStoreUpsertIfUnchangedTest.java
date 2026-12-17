/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.properties;

import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.withSettings;

/**
 * The default {@code upsertIfUnchanged}: an empty slot is filled only through
 * {@code insertIfAbsent}, an occupied one only through
 * {@code replaceIfUnchanged} on the entry that was read — never through a plain
 * {@code upsert}, which is the write that overwrote newer values.
 */
class IUserMemoryStoreUpsertIfUnchangedTest {

    private static final Instant READ_AT = Instant.parse("2026-11-01T10:00:00.123456Z");

    private static UserMemoryEntry entry(String id, String key, Visibility visibility, String agent) {
        return new UserMemoryEntry(id, "user-1", key, "v", "fact", visibility, agent, List.of(), null, false, 0, READ_AT, READ_AT);
    }

    private static IUserMemoryStore store() {
        return mock(IUserMemoryStore.class, withSettings().defaultAnswer(CALLS_REAL_METHODS));
    }

    @Test
    @DisplayName("an empty slot is written only if it is still empty")
    void emptySlotUsesInsertIfAbsent() throws Exception {
        var store = store();
        var write = entry(null, "K", Visibility.global, "agent-1");
        doReturn("new-id").when(store).insertIfAbsent(write);

        assertTrue(store.upsertIfUnchanged(write, null));

        doReturn(null).when(store).insertIfAbsent(write);
        assertFalse(store.upsertIfUnchanged(write, null), "an entry created after the read wins");
        verify(store, never()).upsert(any());
    }

    @Test
    @DisplayName("an occupied slot is written only if the entry read is still there, unchanged")
    void occupiedSlotUsesReplaceIfUnchanged() throws Exception {
        var store = store();
        var read = entry("e1", "K", Visibility.global, "agent-2");
        var write = entry(null, "K", Visibility.global, "agent-1");
        doReturn(true).when(store).replaceIfUnchanged("e1", write, READ_AT);

        assertTrue(store.upsertIfUnchanged(write, read));

        doReturn(false).when(store).replaceIfUnchanged("e1", write, READ_AT);
        assertFalse(store.upsertIfUnchanged(write, read), "a rewrite after the read wins");
        verify(store, never()).upsert(any());
        verify(store, never()).insertIfAbsent(any());
    }

    @Test
    @DisplayName("an expected entry at another identity is a caller error, and nothing is written")
    void expectedEntryMustBeAtTheIdentity() throws Exception {
        var store = store();
        var write = entry(null, "K", Visibility.self, "agent-1");

        assertThrows(IllegalArgumentException.class, () -> store.upsertIfUnchanged(write, entry("g", "K", Visibility.global, "agent-1")),
                "the global entry is not the slot of a self write");
        assertThrows(IllegalArgumentException.class, () -> store.upsertIfUnchanged(write, entry("o", "K", Visibility.self, "agent-2")),
                "another agent's row is not this agent's slot");
        assertThrows(IllegalArgumentException.class, () -> store.upsertIfUnchanged(write, entry("x", "other", Visibility.self, "agent-1")));
        assertThrows(IllegalArgumentException.class, () -> store.upsertIfUnchanged(write, entry(null, "K", Visibility.self, "agent-1")),
                "an expected entry without an id names nothing");
        verify(store, never()).replaceIfUnchanged(anyString(), any(), any());
        verify(store, never()).insertIfAbsent(any());
    }

    @Test
    @DisplayName("a group write's slot is the agent's own self row: the same identity")
    void groupWriteMatchesOwnSelfRow() throws Exception {
        var store = store();
        var read = entry("e1", "K", Visibility.self, "agent-1");
        var write = entry(null, "K", Visibility.group, "agent-1");
        doReturn(true).when(store).replaceIfUnchanged("e1", write, READ_AT);

        assertTrue(store.upsertIfUnchanged(write, read));
    }

    @Test
    @DisplayName("a reserved or engine key is refused like any ordinary write")
    void reservedKeyIsRefused() {
        var store = store();

        assertThrows(IUserMemoryStore.ReservedMemoryKeyException.class,
                () -> store.upsertIfUnchanged(entry(null, IUserMemoryStore.RESERVED_KEY_PREFIX + "x", Visibility.global, "a"), null));
        assertThrows(IUserMemoryStore.ReservedMemoryKeyException.class,
                () -> store.upsertIfUnchanged(entry(null, "conversation:running_summary", Visibility.global, "a"), null));
    }
}
