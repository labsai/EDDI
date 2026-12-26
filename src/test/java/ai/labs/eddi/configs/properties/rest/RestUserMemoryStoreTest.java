/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.properties.rest;

import ai.labs.eddi.engine.security.GroupMemoryAccessGuard;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.utils.PageBounds;
import jakarta.ws.rs.BadRequestException;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link RestUserMemoryStore}.
 */
class RestUserMemoryStoreTest {

    private IUserMemoryStore store;
    private SecurityIdentity identity;
    private OwnershipValidator ownershipValidator;
    private RestUserMemoryStore rest;
    private GroupMemoryAccessGuard groupMemoryAccessGuard;

    @BeforeEach
    void setUp() {
        store = mock(IUserMemoryStore.class);
        identity = mock(SecurityIdentity.class);
        ownershipValidator = mock(OwnershipValidator.class);
        groupMemoryAccessGuard = mock(GroupMemoryAccessGuard.class);
        rest = new RestUserMemoryStore(store, identity, ownershipValidator, groupMemoryAccessGuard);
    }

    // === copying a Slack user's memories from the team-less id ===

    private static UserMemoryEntry memory(String userId, String key) {
        return new UserMemoryEntry("id-" + key, userId, key, "v", "fact", Visibility.global, "agent-1", List.of(), "conv-1", false, 3,
                Instant.EPOCH, Instant.EPOCH, UserMemoryEntry.Assessment.ACCEPTED, null, List.of(), "agent-1", null);
    }

    @Test
    @DisplayName("an administrator copies the team-less id's memories to the workspace id; existing and engine-owned entries are left")
    void copyTeamlessSlackMemories_copiesWithoutOverwriting() throws Exception {
        when(ownershipValidator.isAdmin(identity)).thenReturn(true);
        when(store.getAllEntries("slack:U0ALICE"))
                .thenReturn(List.of(memory("slack:U0ALICE", "likes"), memory("slack:U0ALICE", "city"), memory("slack:U0ALICE", "_gdpr_x")));
        when(store.insertCopyIfAbsent(argThat(e -> e != null && "likes".equals(e.key())))).thenReturn("new-id");
        when(store.insertCopyIfAbsent(argThat(e -> e != null && "city".equals(e.key())))).thenReturn(null);

        Response response = rest.copyTeamlessSlackMemories("U0ALICE", "T024BE7LD");

        assertEquals(200, response.getStatus());
        Map<?, ?> body = (Map<?, ?>) response.getEntity();
        assertEquals("slack:T024BE7LD:U0ALICE", body.get("to"));
        assertEquals(1, body.get("copied"));
        assertEquals(1, body.get("alreadyThere"));
        assertEquals(1, body.get("notCopied"));
        verify(store).insertCopyIfAbsent(argThat(e -> "slack:T024BE7LD:U0ALICE".equals(e.userId()) && e.id() == null && "likes".equals(e.key())));
        assertEquals(0, body.get("supersededNotCopied"));
        verify(store, never()).insertIfAbsent(any());
        verify(store, never()).upsert(any());
        verify(store, never()).deleteAllForUser(any());
    }

    private static UserMemoryEntry assessed(String userId, String id, String key, String value, UserMemoryEntry.Assessment assessment,
                                            String supersededBy) {
        return new UserMemoryEntry(id, userId, key, value, "fact", Visibility.global, "agent-1", List.of(), "conv-1", false, 3,
                Instant.EPOCH, Instant.EPOCH, assessment, supersededBy, List.of(), "agent-1", null);
    }

    @Test
    @DisplayName("a copy keeps what was judged: contested stays contested, superseded names the copy of its replacement")
    void copyTeamlessSlackMemories_keepsAssessments() throws Exception {
        String from = "slack:U0ALICE";
        String to = "slack:T024BE7LD:U0ALICE";
        when(ownershipValidator.isAdmin(identity)).thenReturn(true);
        when(store.getAllEntries(from)).thenReturn(List.of(
                assessed(from, "o1", "city-oldest", "Linz", UserMemoryEntry.Assessment.SUPERSEDED, "o2"),
                assessed(from, "o2", "city-old", "Graz", UserMemoryEntry.Assessment.SUPERSEDED, "o3"),
                assessed(from, "o3", "city", "Vienna", UserMemoryEntry.Assessment.ACCEPTED, null),
                assessed(from, "o4", "diet", "vegan", UserMemoryEntry.Assessment.CONTESTED, null),
                assessed(from, "o5", "job-old", "nurse", UserMemoryEntry.Assessment.SUPERSEDED, "deleted-since"),
                assessed(from, "o6", "pet-old", "cat", UserMemoryEntry.Assessment.SUPERSEDED, "o7"),
                assessed(from, "o7", "pet", "dog", UserMemoryEntry.Assessment.ACCEPTED, null),
                assessed(from, "o8", "car-old", "red", UserMemoryEntry.Assessment.SUPERSEDED, "o9"),
                assessed(from, "o9", "car", "blue", UserMemoryEntry.Assessment.ACCEPTED, null)));
        // "pet" is there with another value, "car" with the same one (a repeated copy).
        when(store.getAllEntries(to)).thenReturn(List.of(
                assessed(to, "t7", "pet", "bird", UserMemoryEntry.Assessment.ACCEPTED, null),
                assessed(to, "t9", "car", "blue", UserMemoryEntry.Assessment.ACCEPTED, null)));
        var written = new HashMap<String, UserMemoryEntry>();
        when(store.insertCopyIfAbsent(any())).thenAnswer(inv -> {
            UserMemoryEntry entry = inv.getArgument(0);
            if (List.of("pet", "car").contains(entry.key())) {
                return null;
            }
            written.put(entry.key(), entry);
            return "new-" + entry.key();
        });

        Map<?, ?> body = (Map<?, ?>) rest.copyTeamlessSlackMemories("U0ALICE", "T024BE7LD").getEntity();

        assertEquals(Set.of("city", "city-old", "city-oldest", "diet", "car-old"), written.keySet());
        assertEquals("new-city", written.get("city-old").supersededBy());
        assertEquals("new-city-old", written.get("city-oldest").supersededBy());
        assertEquals("t9", written.get("car-old").supersededBy());
        assertEquals(UserMemoryEntry.Assessment.SUPERSEDED, written.get("city-old").assessment());
        assertEquals(UserMemoryEntry.Assessment.CONTESTED, written.get("diet").assessment());
        assertEquals(5, body.get("copied"));
        assertEquals(2, body.get("alreadyThere"));
        assertEquals(2, body.get("supersededNotCopied"), "a replacement that is gone, and one another value stands in for");
    }

    @Test
    @DisplayName("only an administrator copies, and only between a Slack user's own two ids")
    void copyTeamlessSlackMemories_isForAdministratorsAndSlackIdsOnly() throws Exception {
        assertThrows(ForbiddenException.class, () -> rest.copyTeamlessSlackMemories("U0ALICE", "T024BE7LD"));

        when(ownershipValidator.isAdmin(identity)).thenReturn(true);
        assertEquals(400, rest.copyTeamlessSlackMemories("T1:U2", "T024BE7LD").getStatus());
        assertEquals(400, rest.copyTeamlessSlackMemories("U0ALICE", null).getStatus());
        assertEquals(400, rest.copyTeamlessSlackMemories("U0ALICE", "T1:T2").getStatus());
        // The name of a workspace, or an id in lower case: no id an event carries.
        assertEquals(400, rest.copyTeamlessSlackMemories("U0ALICE", "acme").getStatus());
        assertEquals(400, rest.copyTeamlessSlackMemories("U0ALICE", "t024be7ld").getStatus());
        verifyNoInteractions(store);
    }

    // === group scoping of a recall (H3) ===

    @Test
    void getVisibleMemories_namingAGroupTheCallerMayNotUse_isRefusedBeforeTheStoreIsRead() throws Exception {
        doThrow(new ForbiddenException("no")).when(groupMemoryAccessGuard)
                .requireEntitledToEach(List.of("other-team"));

        assertThrows(ForbiddenException.class,
                () -> rest.getVisibleMemories("user-1", "agent-1", List.of("other-team"), "most_recent", 50));

        verify(store, never()).getVisibleEntries(any(), any(), any(), any(), anyInt());
    }

    @Test
    void getVisibleMemories_limitAboveTheCeiling_isRefusedBeforeTheStoreIsRead() throws Exception {
        assertThrows(BadRequestException.class,
                () -> rest.getVisibleMemories("user-1", "agent-1", List.of(), "most_recent", PageBounds.maxLimit() + 1));

        verify(store, never()).getVisibleEntries(anyString(), anyString(), anyList(), anyString(), anyInt());
    }

    @Test
    void getVisibleMemories_checksEveryNamedGroup() throws Exception {
        when(store.getVisibleEntries("user-1", "agent-1", List.of("g1", "g2"), "most_recent", 50)).thenReturn(List.of());

        rest.getVisibleMemories("user-1", "agent-1", List.of("g1", "g2"), "most_recent", 50);

        verify(groupMemoryAccessGuard).requireEntitledToEach(List.of("g1", "g2"));
    }

    // === getAllMemories ===

    @Test
    void getAllMemories_shouldReturnEntries() throws Exception {
        var entries = List.of(entry("1", "fav_color", "blue"));
        when(store.getAllEntries("user-1")).thenReturn(entries);

        var result = rest.getAllMemories("user-1");

        assertEquals(1, result.size());
        assertEquals("fav_color", result.get(0).key());
    }

    @Test
    void getAllMemories_shouldThrowOnStoreError() throws Exception {
        when(store.getAllEntries("user-1")).thenThrow(new IResourceStore.ResourceStoreException("fail"));

        assertThrows(InternalServerErrorException.class, () -> rest.getAllMemories("user-1"));
    }

    // === getVisibleMemories ===

    @Test
    void getVisibleMemories_shouldDelegateWithDefaults() throws Exception {
        when(store.getVisibleEntries("user-1", "agent-1", List.of(), "most_recent", 50)).thenReturn(List.of(entry("1", "k", "v")));

        var result = rest.getVisibleMemories("user-1", "agent-1", null, "most_recent", 50);

        assertEquals(1, result.size());
    }

    // === searchMemories ===

    @Test
    void searchMemories_shouldDelegateToFilter() throws Exception {
        when(store.filterEntries("user-1", "color")).thenReturn(List.of(entry("1", "fav_color", "blue")));

        var result = rest.searchMemories("user-1", "color");

        assertEquals(1, result.size());
    }

    // === getMemoriesByCategory ===

    @Test
    void getMemoriesByCategory_shouldFilterByCategory() throws Exception {
        when(store.getEntriesByCategory("user-1", "preference")).thenReturn(List.of(entry("1", "lang", "en")));

        var result = rest.getMemoriesByCategory("user-1", "preference");

        assertEquals(1, result.size());
    }

    // === getMemoryByKey ===

    @Test
    void getMemoryByKey_shouldReturnEntry() throws Exception {
        when(store.getByKey("user-1", "name")).thenReturn(Optional.of(entry("1", "name", "Alice")));

        Response response = rest.getMemoryByKey("user-1", "name");

        assertEquals(200, response.getStatus());
    }

    @Test
    void getMemoryByKey_shouldThrow404WhenNotFound() throws Exception {
        when(store.getByKey("user-1", "missing")).thenReturn(Optional.empty());

        assertThrows(NotFoundException.class, () -> rest.getMemoryByKey("user-1", "missing"));
    }

    // === upsertMemory ===

    @Test
    void upsertMemory_shouldReturnId() throws Exception {
        var entry = entry("1", "key", "val");
        when(store.upsert(entry)).thenReturn("entry-id");

        Response response = rest.upsertMemory(entry);

        assertEquals(200, response.getStatus());
        @SuppressWarnings("unchecked")
        var body = (Map<String, Object>) response.getEntity();
        assertEquals("entry-id", body.get("id"));
    }

    /**
     * A client reads a contested entry, edits the value and PUTs the whole body
     * back: the stale verdict must not ride along onto the new value.
     */
    @Test
    void upsertMemory_editedContestedEntryIsStoredAsAccepted() throws Exception {
        var echoed = entry("1", "key", "edited").withAssessment(UserMemoryEntry.Assessment.CONTESTED, null);
        when(store.upsert(any())).thenReturn("entry-id");

        assertEquals(200, rest.upsertMemory(echoed).getStatus());

        verify(store).upsert(argThat(e -> e.assessment() == UserMemoryEntry.Assessment.ACCEPTED && !e.conflicted() && e.supersededBy() == null
                && "edited".equals(e.value())));
    }

    /**
     * A client echoes a consolidated entry's sourceEntryIds back with an edited
     * value. The new value is the client's statement, not derived from those
     * entries, so the provenance is dropped.
     */
    @Test
    void upsertMemory_echoedSourceEntryIdsAreNotStored() throws Exception {
        var echoed = entry("1", "key", "edited").withSourceEntryIds(List.of("e1", "e2"));
        when(store.upsert(any())).thenReturn("entry-id");

        assertEquals(200, rest.upsertMemory(echoed).getStatus());

        verify(store).upsert(argThat(e -> e.sourceEntryIds().isEmpty() && "edited".equals(e.value())));
    }

    @Test
    void upsertMemory_shouldRejectNullEntry() {
        Response response = rest.upsertMemory(null);
        assertEquals(400, response.getStatus());
    }

    @Test
    void upsertMemory_shouldRejectBlankUserId() {
        var entry = new UserMemoryEntry(null, "", "key", "val", "fact", Visibility.self, "agent-1", List.of(), "conv-1", false, 0, Instant.now(),
                Instant.now());
        Response response = rest.upsertMemory(entry);
        assertEquals(400, response.getStatus());
    }

    @Test
    void upsertMemory_shouldRejectBlankKey() {
        var entry = new UserMemoryEntry(null, "user-1", "", "val", "fact", Visibility.self, "agent-1", List.of(), "conv-1", false, 0, Instant.now(),
                Instant.now());
        Response response = rest.upsertMemory(entry);
        assertEquals(400, response.getStatus());
    }

    @Test
    void upsertMemory_shouldRejectKeyTooLong() {
        String longKey = "a".repeat(256);
        var entry = new UserMemoryEntry(null, "user-1", longKey, "val", "fact", Visibility.self, "agent-1", List.of(), "conv-1", false, 0,
                Instant.now(), Instant.now());
        Response response = rest.upsertMemory(entry);
        assertEquals(400, response.getStatus());
    }

    // === deleteMemory ===

    @Nested
    @DisplayName("deleteMemory")
    class DeleteMemory {

        @Test
        @DisplayName("should return 204 when owner matches")
        void deleteMemory_shouldReturn204WhenOwnerMatches() throws Exception {
            var memEntry = new UserMemoryEntry("entry-1", "user-1", "key", "value", "fact",
                    Visibility.global, null, List.of(), null, false, 0, Instant.now(), Instant.now());
            when(store.findEntryById("entry-1")).thenReturn(Optional.of(memEntry));

            Response response = rest.deleteMemory("entry-1");

            assertEquals(204, response.getStatus());
            verify(store).deleteEntry("entry-1");
        }

        @Test
        @DisplayName("should throw NotFoundException when entry not found")
        void deleteMemory_shouldThrow404WhenNotFound() throws Exception {
            when(store.findEntryById("entry-1")).thenReturn(Optional.empty());

            assertThrows(NotFoundException.class, () -> rest.deleteMemory("entry-1"));
        }

        @Test
        @DisplayName("should throw ForbiddenException when caller does not own entry")
        void deleteMemory_shouldRejectNonOwner() throws Exception {
            var memEntry = new UserMemoryEntry("entry-1", "other-user", "key", "value", "fact",
                    Visibility.global, null, List.of(), null, false, 0, Instant.now(), Instant.now());
            when(store.findEntryById("entry-1")).thenReturn(Optional.of(memEntry));
            doThrow(new ForbiddenException("Access denied"))
                    .when(ownershipValidator).validateUserAccess(identity, "other-user");

            assertThrows(ForbiddenException.class, () -> rest.deleteMemory("entry-1"));
            verify(store, never()).deleteEntry(anyString());
        }
    }

    // === deleteAllForUser ===

    @Test
    void deleteAllForUser_shouldReturn204() throws Exception {
        Response response = rest.deleteAllForUser("user-1");

        assertEquals(204, response.getStatus());
        // H9c: a user clearing their memories must not lift their own Art. 18 flag.
        verify(store).deleteAllExceptReserved("user-1");
        verify(store, never()).deleteAllForUser(any());
    }

    @Test
    void upsertMemory_refusesAReservedKeyWith400() throws Exception {
        var entry = new UserMemoryEntry(null, "user-1", "_gdpr_processing_restricted", "false", "fact",
                Visibility.global, null, List.of(), null, false, 0, null, null);

        Response response = rest.upsertMemory(entry);

        assertEquals(400, response.getStatus());
        verify(store, never()).upsert(any());
    }

    /**
     * Review N3: a caller without access gets the ordinary 403, not a 400 revealing
     * key rules.
     */
    @Test
    void upsertMemory_checksOwnershipBeforeTheReservedKeyRule() {
        var entry = new UserMemoryEntry(null, "someone-else", "_gdpr_processing_restricted", "false", "fact",
                Visibility.global, null, List.of(), null, false, 0, null, null);
        doThrow(new ForbiddenException("no")).when(ownershipValidator).validateUserAccess(any(), eq("someone-else"));

        assertThrows(ForbiddenException.class, () -> rest.upsertMemory(entry));
    }

    @Test
    void deleteMemory_refusesTheRestrictionRowWith400() throws Exception {
        var row = new UserMemoryEntry("e1", "user-1", "_gdpr_processing_restricted", "true", "gdpr",
                Visibility.global, null, List.of(), null, false, 0, Instant.now(), Instant.now());
        when(store.findEntryById("e1")).thenReturn(Optional.of(row));

        Response response = rest.deleteMemory("e1");

        assertEquals(400, response.getStatus());
        verify(store, never()).deleteEntry(any());
    }

    // === countMemories ===

    @Test
    void countMemories_shouldReturnCount() throws Exception {
        when(store.countEntries("user-1")).thenReturn(42L);

        Response response = rest.countMemories("user-1");

        assertEquals(200, response.getStatus());
        @SuppressWarnings("unchecked")
        var body = (Map<String, Object>) response.getEntity();
        assertEquals(42L, body.get("count"));
        assertEquals("user-1", body.get("userId"));
    }

    // === Helper ===

    private UserMemoryEntry entry(String id, String key, Object value) {
        return new UserMemoryEntry(id, "user-1", key, value, "fact", Visibility.self, "agent-1", List.of(), "conv-1", false, 0, Instant.now(),
                Instant.now());
    }
}
