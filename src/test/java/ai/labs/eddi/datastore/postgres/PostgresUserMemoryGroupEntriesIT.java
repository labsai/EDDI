/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The group's entries, asked of a real database: the recall and the search run
 * with the restriction in the statement, so their limits count group entries
 * alone, and a search raises no access count.
 */
@DisplayName("PostgreSQL user memory: the entries a group shares")
class PostgresUserMemoryGroupEntriesIT extends PostgresTestBase {

    private static final String USER = "user-group-entries";
    private static final String AGENT = "agent-group-entries";
    private static final List<String> GROUP = List.of("group-entries-1");

    private static PostgresUserMemoryStore store;

    @BeforeAll
    static void init() throws Exception {
        Instance<DataSource> dsInstance = createDataSourceInstance();
        store = new PostgresUserMemoryStore(dsInstance);
        store.upsert(entry("team_dog_name", "Rex", Visibility.group, GROUP));
        store.upsert(entry("team_color", "green", Visibility.group, GROUP));
        // Newer than both, and personal: must never take a place in the group's window.
        store.upsert(entry("own_dog_name", "Bello", Visibility.global, List.of()));
        store.upsert(entry("own_note", "private", Visibility.self, List.of()));
    }

    private static UserMemoryEntry entry(String key, String value, Visibility visibility, List<String> groups) {
        return new UserMemoryEntry(null, USER, key, value, "fact", visibility, AGENT, groups, null, false, 0, null, null);
    }

    private static List<String> keys(List<UserMemoryEntry> entries) {
        return entries.stream().map(UserMemoryEntry::key).sorted().toList();
    }

    @Test
    @DisplayName("the recall returns group entries only, in both orders, and a limit of one still returns a group entry")
    void recallIsTheGroupsAlone() throws Exception {
        for (String order : List.of("most_recent", "most_accessed")) {
            assertEquals(List.of("team_color", "team_dog_name"), keys(store.getGroupEntries(USER, AGENT, GROUP, order, 10, false, false)), order);
            assertEquals(List.of("team_color", "team_dog_name"), keys(store.getGroupEntries(USER, AGENT, GROUP, order, 10, true, true)), order);
            List<UserMemoryEntry> one = store.getGroupEntries(USER, AGENT, GROUP, order, 1, false, false);
            assertEquals(1, one.size(), order);
            assertEquals(Visibility.group, one.getFirst().visibility(), order);
        }
        assertTrue(store.getGroupEntries(USER, AGENT, List.of(), "most_recent", 10, false, false).isEmpty());
        assertTrue(store.getGroupEntries(USER, AGENT, List.of("another-group"), "most_recent", 10, false, false).isEmpty());
    }

    @Test
    @DisplayName("the search finds group entries only, treats a blank query as all of them and punctuation as nothing")
    void searchIsTheGroupsAlone() throws Exception {
        assertEquals(List.of("team_dog_name"), keys(store.searchGroupEntries(USER, AGENT, GROUP, "dog name", false, false)));
        assertEquals(List.of("team_dog_name"), keys(store.searchGroupEntries(USER, AGENT, GROUP, "dog", true, true)));
        assertEquals(List.of("team_color", "team_dog_name"), keys(store.searchGroupEntries(USER, AGENT, GROUP, " ", false, false)));
        assertTrue(store.searchGroupEntries(USER, AGENT, GROUP, "?!", false, false).isEmpty());
        assertTrue(store.searchGroupEntries(USER, AGENT, GROUP, "private", false, false).isEmpty());
    }

    @Test
    @DisplayName("a search raises no access count; a most_accessed recall raises it for the entries it returned and no others")
    void onlyARecallCountsAsAnAccess() throws Exception {
        int ownBefore = accessCount("own_dog_name");
        int teamBefore = accessCount("team_dog_name");

        store.searchGroupEntries(USER, AGENT, GROUP, "dog", false, false);
        assertEquals(teamBefore, accessCount("team_dog_name"));

        store.getGroupEntries(USER, AGENT, GROUP, "most_accessed", 10, false, false);
        assertEquals(teamBefore + 1, accessCount("team_dog_name"));
        assertEquals(ownBefore, accessCount("own_dog_name"), "not shown, so not counted");
    }

    private static int accessCount(String key) throws Exception {
        return store.getAllEntries(USER).stream().filter(entry -> key.equals(entry.key())).findFirst().orElseThrow().accessCount();
    }
}
