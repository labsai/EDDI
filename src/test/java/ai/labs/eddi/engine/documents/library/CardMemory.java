/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library;

import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A user-memory store mock backed by a map, with the stores' upsert identity —
 * {@code (userId, key, sourceAgentId)} for self and group,
 * {@code (userId, key)} for global — and a clock that moves one second per
 * write, so "most recently written" is deterministic.
 */
final class CardMemory {

    final IUserMemoryStore store = mock(IUserMemoryStore.class);
    final Map<String, UserMemoryEntry> rows = new LinkedHashMap<>();
    private final AtomicLong clock = new AtomicLong(Instant.parse("2026-01-01T00:00:00Z").getEpochSecond());
    private final AtomicLong ids = new AtomicLong();

    CardMemory() {
        try {
            when(store.upsert(any())).thenAnswer(inv -> upsert(inv.getArgument(0)));
            when(store.getEntriesByCategory(anyString(), anyString())).thenAnswer(inv -> byCategory(inv.getArgument(0), inv.getArgument(1)));
            when(store.getAllEntries(anyString())).thenAnswer(inv -> rows.values().stream().filter(e -> e.userId().equals(inv.getArgument(0)))
                    .toList());
            when(store.deleteAllExceptReserved(anyString())).thenCallRealMethod();
            doAnswer(inv -> {
                rows.values().removeIf(e -> e.id().equals(inv.getArgument(0)));
                return null;
            }).when(store).deleteEntry(anyString());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String identity(UserMemoryEntry e) {
        return e.userId() + "|" + e.key() + "|" + (e.visibility() == Visibility.global ? "*" : e.sourceAgentId());
    }

    private String upsert(UserMemoryEntry entry) {
        Instant now = Instant.ofEpochSecond(clock.incrementAndGet());
        UserMemoryEntry existing = rows.get(identity(entry));
        String id = existing != null ? existing.id() : "mem-" + ids.incrementAndGet();
        rows.put(identity(entry), new UserMemoryEntry(id, entry.userId(), entry.key(), entry.value(), entry.category(), entry.visibility(),
                entry.sourceAgentId(), entry.groupIds(), entry.sourceConversationId(), false, 0,
                existing != null ? existing.createdAt() : now, now, entry.lastWriterAgentId()).withOrigin(entry.origin()));
        return id;
    }

    private List<UserMemoryEntry> byCategory(String userId, String category) {
        List<UserMemoryEntry> found = new ArrayList<>(
                rows.values().stream().filter(e -> e.userId().equals(userId) && Objects.equals(category, e.category())).toList());
        found.sort(Comparator.comparing(UserMemoryEntry::updatedAt).reversed());
        return found;
    }

    List<UserMemoryEntry> cards(String userId) {
        return byCategory(userId, "document");
    }
}
