/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.properties;

import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.configs.properties.mongo.MongoUserMemoryStoreGroupEntriesShape;
import ai.labs.eddi.datastore.postgres.PostgresUserMemoryStoreGroupEntriesShape;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

/**
 * The entries a group shares, asked of both stores: the restriction to
 * {@code group} visibility is part of the query each store runs, in the same
 * place, so the recall window and the search page that follow count those
 * entries alone on MongoDB and on PostgreSQL alike. The two shapes are pinned
 * side by side so they cannot drift.
 */
@DisplayName("User memory stores — the group's entries, the same on both")
class UserMemoryStoreGroupEntriesParityTest {

    @Test
    @DisplayName("both stores keep the whole recall scope and add the group restriction to it, taint and verification included")
    void bothStoresRestrictInTheQuery() {
        for (boolean includeTainted : List.of(true, false)) {
            for (boolean verifying : List.of(true, false)) {
                String mongo = MongoUserMemoryStoreGroupEntriesShape.filter("user-1", "agent-a", List.of("g1"), includeTainted, verifying);
                String postgres = PostgresUserMemoryStoreGroupEntriesShape.query(List.of("g1"), verifying, includeTainted);
                String mongoRecall = MongoUserMemoryStoreGroupEntriesShape.recallFilter("user-1", "agent-a", List.of("g1"), includeTainted,
                        verifying);
                String postgresRecall = PostgresUserMemoryStoreGroupEntriesShape.recallQuery(List.of("g1"), verifying, includeTainted);

                // The whole recall scope (the user's entries and the team's lessons, the
                // writer rule of a verifying reader, the taint rule) with one condition
                // added to it: nothing is substituted, on either store.
                assertEquals("{\"$and\": [" + mongoRecall + ", {\"visibility\": \"group\"}]}", mongo);
                String postgresScope = PostgresUserMemoryStoreGroupEntriesShape.recallQuery(List.of("g1"), verifying, true);
                assertEquals(postgresScope + " AND visibility = 'group'" + (includeTainted ? "" : " AND origin IS NULL"), postgres);
                assertEquals(postgresRecall.contains("origin IS NULL"), postgres.contains("origin IS NULL"));
                // Taint is left out in the query on both, or on neither.
                assertEquals(!includeTainted, mongo.contains("\"origin\""), mongo);
                // The team's lessons stay reachable on both, and document cards never count.
                assertTrue(mongo.contains("\"group:g1\""), mongo);
                assertTrue(postgres.contains("user_id IN (") && postgres.contains("category <> 'document'"), postgres);
            }
        }
    }

    private static UserMemoryEntry entry(String key, Visibility visibility, List<String> groups, String origin) {
        return new UserMemoryEntry("id-" + key, "user-1", key, "v", "fact", visibility, "agent-a", groups, "conv-0", false, 0, Instant.now(),
                Instant.now(), UserMemoryEntry.Assessment.ACCEPTED, null, List.of(), "agent-a", origin);
    }

    @Test
    @DisplayName("a store without a query of its own filters its bounded result: too little at worst, never a personal entry")
    void theDefaultNeverShowsAPersonalEntry() throws Exception {
        IUserMemoryStore store = mock(IUserMemoryStore.class, CALLS_REAL_METHODS);
        List<UserMemoryEntry> visible = List.of(entry("personal", Visibility.global, List.of(), null),
                entry("team", Visibility.group, List.of("g1"), null), entry("tainted_team", Visibility.group, List.of("g1"), "email"),
                entry("other_group", Visibility.group, List.of("g2"), null));
        doReturn(visible).when(store).getVisibleEntries(anyString(), anyString(), any(), any(), anyInt());
        doReturn(visible).when(store).filterEntries(anyString(), anyString());

        List<String> recalled = store.getGroupEntries("user-1", "agent-a", List.of("g1"), "most_recent", 10, false, false).stream()
                .map(UserMemoryEntry::key).toList();
        List<String> found = store.searchGroupEntries("user-1", "agent-a", List.of("g1"), "x", false, false).stream().map(UserMemoryEntry::key)
                .toList();

        assertFalse(recalled.contains("personal"));
        assertTrue(recalled.contains("team"));
        assertEquals(List.of("team"), found, "of this group, untainted");
        assertTrue(store.getGroupEntries("user-1", "agent-a", List.of(), "most_recent", 10, false, false).isEmpty(), "no groups: nothing");
        assertTrue(store.searchGroupEntries("user-1", "agent-a", List.of(), "x", false, false).isEmpty());
    }
}
