/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.configs.properties.model.Property.Scope;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry.Assessment;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.engine.lifecycle.IConversation;
import ai.labs.eddi.engine.lifecycle.ILifecycleManager;
import ai.labs.eddi.engine.lifecycle.exceptions.ConversationPauseException;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.IPropertiesHandler;
import ai.labs.eddi.engine.memory.OwedMemoryWriter;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.runtime.IExecutableWorkflow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.LinkedHashMap;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

/**
 * G6 — {@code storePropertiesPermanently} re-upserted EVERY longTerm property
 * on EVERY turn. Since all recalled entries are tagged {@code longTerm},
 * untouched memories had their {@code updatedAt} refreshed each turn, which
 * degenerated {@code recallOrder: "most_recent"} into "everything is recent"
 * and stopped {@code deleteOlderThan} retention from ever expiring anything for
 * an active user.
 * <p>
 * G10 — a {@code step}-scoped property is dropped at the end of the turn.
 */
class ConversationLongTermPersistenceTest {

    private ConversationMemory memory;
    private IUserMemoryStore userMemoryStore;
    private IPropertiesHandler propertiesHandler;

    @BeforeEach
    void setUp() throws Exception {
        memory = new ConversationMemory("aabbccddeeff112233445566", "agent-1", 1, "user-1");
        userMemoryStore = mock(IUserMemoryStore.class);
        propertiesHandler = mock(IPropertiesHandler.class);
        when(propertiesHandler.getUserMemoryStore()).thenReturn(userMemoryStore);
        // The conditional make-up write wins unless a test says otherwise.
        when(userMemoryStore.upsertIfUnchanged(any(UserMemoryEntry.class), any())).thenReturn(true);
    }

    /**
     * Mirrors {@code Agent#continueConversation}: a NEW Conversation per turn over
     * an already-hydrated memory.
     */
    private Conversation nextTurn() {
        return new Conversation(List.<IExecutableWorkflow>of(), memory, propertiesHandler,
                (IConversation.IConversationOutputRenderer) null);
    }

    /**
     * What the turn's committer does once the turn is stored: runs the long-term
     * write the turn deferred (A5). ConversationStepRunner does this after a
     * successful store.
     */
    private void commit() throws Exception {
        var afterCommit = memory.takeAfterCommit();
        if (afterCommit != null) {
            afterCommit.run();
        }
    }

    @Test
    @DisplayName("A5 — a changed longTerm property is written only once the turn is stored; an unstored turn writes nothing")
    void longTermWriteWaitsForTheCommit() throws Exception {
        Conversation conversation = nextTurn();
        memory.getConversationProperties().put("dietary_restriction", new Property("dietary_restriction", "vegan", Scope.longTerm));

        conversation.say("I am vegan", new LinkedHashMap<>());

        verify(userMemoryStore, never()).upsert(any(UserMemoryEntry.class));
        assertEquals(Set.of("dietary_restriction"), memory.getPendingLongTermWrites(),
                "the stored document names what the deferred write owes until it succeeded (S5)");
        assertNotNull(memory.takeAfterCommit(), "the write waits for the committer");
        // The turn's store failed: the committer never runs it.
        verify(userMemoryStore, never()).upsert(any(UserMemoryEntry.class));
    }

    /**
     * F4: this conversation wrote K=1, the node stopped between the user-memory
     * upsert and the marker clean-up, then another conversation of the same user
     * wrote K=2. The make-up write of this conversation's next turn must not put
     * K=1 back.
     */
    @Test
    @DisplayName("F4 — an owed make-up write yields to a newer value another conversation stored")
    void makeUpWriteYieldsToANewerValue() throws Exception {
        long changedAt = System.currentTimeMillis() - 60_000;
        memory.setConversationState(ConversationState.READY);
        memory.getConversationProperties().put("K", new Property("K", "1", Scope.longTerm));
        memory.setPendingLongTermWrites(Set.of("K"));
        memory.setPendingLongTermWritesSince(Map.of("K", changedAt));
        var newer = new UserMemoryEntry("e", "user-1", "K", "2", "fact", Visibility.global, "agent-2", List.of(), "conv-b", false, 0,
                Instant.ofEpochMilli(changedAt + 1_000), Instant.ofEpochMilli(changedAt + 1_000));
        when(userMemoryStore.getAllEntries("user-1")).thenReturn(List.of(newer));

        nextTurn().say("thanks", new LinkedHashMap<>());
        commit();

        verify(userMemoryStore, never()).upsert(any(UserMemoryEntry.class));
        verify(propertiesHandler).countLongTermWrite("skipped_newer");
        assertTrue(memory.getPendingLongTermWrites().isEmpty(), "the marker is settled, not retried forever");
    }

    @Test
    @DisplayName("F4 — the make-up of a key carried over by an errored or paused turn also yields to a newer stored value")
    void makeUpWriteAfterAnErroredTurnYieldsToANewerValue() throws Exception {
        long changedAt = System.currentTimeMillis() - 60_000;
        // Not trusted as persisted: the baseline is empty, yet K is unchanged in this
        // turn.
        memory.setConversationState(ConversationState.ERROR);
        memory.getConversationProperties().put("K", new Property("K", "1", Scope.longTerm));
        memory.setPendingLongTermWrites(Set.of("K"));
        memory.setPendingLongTermWritesSince(Map.of("K", changedAt));
        var newer = new UserMemoryEntry("e", "user-1", "K", "2", "fact", Visibility.global, "agent-2", List.of(), "conv-b", false, 0,
                Instant.ofEpochMilli(changedAt + 1_000), Instant.ofEpochMilli(changedAt + 1_000));
        when(userMemoryStore.getAllEntries("user-1")).thenReturn(List.of(newer));

        nextTurn().say("thanks", new LinkedHashMap<>());
        commit();

        verify(userMemoryStore, never()).upsert(any(UserMemoryEntry.class));
        verify(propertiesHandler).countLongTermWrite("skipped_newer");
    }

    @Test
    @DisplayName("F4 — an owed marker saved without a time (older conversation) still counts as old and yields to a stored value")
    void markerWithoutATimeStaysOld() throws Exception {
        memory.setConversationState(ConversationState.ERROR);
        memory.getConversationProperties().put("K", new Property("K", "1", Scope.longTerm));
        memory.setPendingLongTermWrites(Set.of("K"));
        var stored = new UserMemoryEntry("e", "user-1", "K", "2", "fact", Visibility.global, "agent-2", List.of(), "conv-b", false, 0,
                Instant.now().minusSeconds(60), Instant.now().minusSeconds(60));
        when(userMemoryStore.getAllEntries("user-1")).thenReturn(List.of(stored));

        nextTurn().say("thanks", new LinkedHashMap<>());
        commit();

        verify(userMemoryStore, never()).upsert(any(UserMemoryEntry.class));
    }

    /**
     * The key was loaded into this conversation and never changed by it. The
     * conversation paused (or errored), so the resumed turn's baseline is empty and
     * the key becomes owed. Meanwhile another conversation stored a newer value:
     * the carried-over copy must not overwrite it.
     */
    @Test
    @DisplayName("F4 — a key carried over unchanged into a resumed turn does not overwrite a value stored meanwhile")
    void carriedOverUnchangedKeyYieldsToAStoredValue() throws Exception {
        memory.setConversationState(ConversationState.ERROR);
        memory.getConversationProperties().put("K", new Property("K", "A", Scope.longTerm));
        var meanwhile = new UserMemoryEntry("e", "user-1", "K", "B", "fact", Visibility.global, "agent-2", List.of(), "conv-y", false, 0,
                Instant.now().minusSeconds(5), Instant.now().minusSeconds(5));
        when(userMemoryStore.getAllEntries("user-1")).thenReturn(List.of(meanwhile));

        nextTurn().say("thanks", new LinkedHashMap<>());
        commit();

        verify(userMemoryStore, never()).upsert(any(UserMemoryEntry.class));
        // The upsertIfUnchanged stub accepts any expected entry, so pin the argument: a
        // key with no
        // change time may be written only when the store holds no value (expected ==
        // null), never
        // against the stored B as if this conversation had last seen it.
        verify(userMemoryStore, never()).upsertIfUnchanged(any(UserMemoryEntry.class), argThat(expected -> expected != null));
        assertTrue(memory.getPendingLongTermWrites().isEmpty(), "the marker is settled, not retried forever");
    }

    @Test
    @DisplayName("F4 — lists that print alike but differ are not 'already the same'")
    void listsThatPrintAlikeAreDifferent() {
        long changedAt = System.currentTimeMillis();
        var stored = new UserMemoryEntry("e", "user-1", "K", List.of("a", "b"), "fact", Visibility.global, "agent-2", List.of(), "conv-b",
                false, 0, Instant.ofEpochMilli(changedAt - 60_000), Instant.ofEpochMilli(changedAt - 60_000));
        var owed = new Property("K", List.<Object>of("a, b"), Scope.longTerm);

        assertFalse(Conversation.isNewerElsewhere(List.of(stored), "K", owed, Visibility.global, List.of(), "agent-1", changedAt),
                "an older, different stored value must not suppress the owed write");
    }

    @Test
    @DisplayName("F4 — the right value at the wrong visibility or in other groups is not 'already the same'")
    void sameValueAtAnotherDestinationIsNotAlreadyStored() {
        long changedAt = System.currentTimeMillis();
        Instant older = Instant.ofEpochMilli(changedAt - 60_000);
        var owed = new Property("K", "1", Scope.longTerm);
        var asSelf = new UserMemoryEntry("e", "user-1", "K", "1", "fact", Visibility.self, "agent-1", List.of(), "conv-b", false, 0,
                older, older);
        var inOtherGroup = new UserMemoryEntry("e", "user-1", "K", "1", "fact", Visibility.group, "agent-1", List.of("g2"), "conv-b",
                false, 0, older, older);
        var inSameGroups = new UserMemoryEntry("e", "user-1", "K", "1", "fact", Visibility.group, "agent-1", List.of("g2", "g1"),
                "conv-b", false, 0, older, older);

        assertFalse(Conversation.isNewerElsewhere(List.of(asSelf), "K", owed, Visibility.group, List.of("g1"), "agent-1", changedAt),
                "a self row must still be moved to group, or its group readers never see it");
        assertFalse(Conversation.isNewerElsewhere(List.of(inOtherGroup), "K", owed, Visibility.group, List.of("g1"), "agent-1", changedAt),
                "a group row in other groups must still be rewritten");
        assertTrue(Conversation.isNewerElsewhere(List.of(inSameGroups), "K", owed, Visibility.group, List.of("g1", "g2"), "agent-1",
                changedAt), "same value, visibility and groups (in any order) is already stored");
        assertTrue(Conversation.isNewerElsewhere(List.of(asSelf), "K", owed, Visibility.self, List.of(), "agent-1", changedAt));
    }

    @Test
    @DisplayName("F4 — the same value in an older CONTESTED row is not 'already the same': the write accepts it")
    void sameValueInAnOlderContestedRowIsNotAlreadyStored() {
        long changedAt = System.currentTimeMillis();
        Instant older = Instant.ofEpochMilli(changedAt - 60_000);
        Instant newer = Instant.ofEpochMilli(changedAt + 60_000);
        var owed = new Property("lang", "fr", Scope.longTerm);
        var contested = new UserMemoryEntry("e", "user-1", "lang", "fr", "fact", Visibility.self, "agent-1", List.of(), "conv-b", true, 0,
                older, older, UserMemoryEntry.Assessment.CONTESTED, null, List.of());
        var newerContested = new UserMemoryEntry("e", "user-1", "lang", "fr", "fact", Visibility.self, "agent-1", List.of(), "conv-b", true,
                0, newer, newer, UserMemoryEntry.Assessment.CONTESTED, null, List.of());

        assertFalse(Conversation.isNewerElsewhere(List.of(contested), "lang", owed, Visibility.self, List.of(), "agent-1", changedAt),
                "the owed write must still run, or the confirmed value stays contested");
        assertTrue(Conversation.isNewerElsewhere(List.of(newerContested), "lang", owed, Visibility.self, List.of(), "agent-1", changedAt),
                "a row updated after the change still wins by time");
    }

    @Test
    @DisplayName("F4 — an owed make-up write with nothing newer stored is still made")
    void makeUpWriteWithNothingNewerIsMade() throws Exception {
        long changedAt = System.currentTimeMillis() - 60_000;
        memory.setConversationState(ConversationState.READY);
        memory.getConversationProperties().put("K", new Property("K", "1", Scope.longTerm));
        memory.setPendingLongTermWrites(Set.of("K"));
        memory.setPendingLongTermWritesSince(Map.of("K", changedAt));
        var older = new UserMemoryEntry("e", "user-1", "K", "0", "fact", Visibility.global, "agent-1", List.of(), "conv-a", false, 0,
                Instant.ofEpochMilli(changedAt - 1_000), Instant.ofEpochMilli(changedAt - 1_000));
        when(userMemoryStore.getAllEntries("user-1")).thenReturn(List.of(older));

        nextTurn().say("thanks", new LinkedHashMap<>());
        commit();

        // Conditional on the entry it read, never a plain upsert.
        verify(userMemoryStore).upsertIfUnchanged(argThat(e -> "K".equals(e.key()) && "1".equals(String.valueOf(e.value()))), eq(older));
        verify(userMemoryStore, never()).upsert(any(UserMemoryEntry.class));
        assertTrue(memory.getPendingLongTermWrites().isEmpty());
    }

    /**
     * The race the conditional write closes: the read found an older value, then
     * another conversation of the same user wrote K=2 before the make-up write. The
     * store refuses the write, and the newer value stands.
     */
    @Test
    @DisplayName("F4 — a value written between the read and the make-up write is not overwritten")
    void makeUpWriteLosesToAValueWrittenAfterTheRead() throws Exception {
        long changedAt = System.currentTimeMillis() - 60_000;
        memory.setConversationState(ConversationState.READY);
        memory.getConversationProperties().put("K", new Property("K", "1", Scope.longTerm));
        memory.setPendingLongTermWrites(Set.of("K"));
        memory.setPendingLongTermWritesSince(Map.of("K", changedAt));
        var older = new UserMemoryEntry("e", "user-1", "K", "0", "fact", Visibility.global, "agent-1", List.of(), "conv-a", false, 0,
                Instant.ofEpochMilli(changedAt - 1_000), Instant.ofEpochMilli(changedAt - 1_000));
        when(userMemoryStore.getAllEntries("user-1")).thenReturn(List.of(older));
        when(userMemoryStore.upsertIfUnchanged(any(UserMemoryEntry.class), any())).thenReturn(false);

        nextTurn().say("thanks", new LinkedHashMap<>());
        commit();

        verify(userMemoryStore).upsertIfUnchanged(any(UserMemoryEntry.class), eq(older));
        verify(userMemoryStore, never()).upsert(any(UserMemoryEntry.class));
        verify(propertiesHandler).countLongTermWrite("skipped_newer");
        assertTrue(memory.getPendingLongTermWrites().isEmpty(), "the newer value settles the marker; it is not retried");
        assertTrue(memory.getPendingLongTermWritesSince().isEmpty());
    }

    @Test
    @DisplayName("F4 — a refused make-up write keeps the key contested")
    void contestedMarkerFollowsTheConfirmedMakeUpOutcome() throws Exception {
        long changedAt = System.currentTimeMillis() - 60_000;
        memory.setConversationState(ConversationState.READY);
        memory.getConversationProperties().put("K", new Property("K", "1", Scope.longTerm));
        memory.getConversationProperties().put(Conversation.KEY_CONTESTED_MEMORIES,
                new Property(Conversation.KEY_CONTESTED_MEMORIES, new LinkedHashMap<>(Map.of("K", true)), Scope.conversation));
        memory.setPendingLongTermWrites(Set.of("K"));
        memory.setPendingLongTermWritesSince(Map.of("K", changedAt));
        var older = new UserMemoryEntry("e", "user-1", "K", "0", "fact", Visibility.global, "agent-1", List.of(), "conv-a", false, 0,
                Instant.ofEpochMilli(changedAt - 1_000), Instant.ofEpochMilli(changedAt - 1_000));
        when(userMemoryStore.getAllEntries("user-1")).thenReturn(List.of(older));
        when(userMemoryStore.upsertIfUnchanged(any(UserMemoryEntry.class), any())).thenReturn(false);

        nextTurn().say("thanks", new LinkedHashMap<>());
        // Scheduled, not yet confirmed: the marker stays until the write has an
        // outcome.
        assertTrue(memory.getConversationProperties().containsKey(Conversation.KEY_CONTESTED_MEMORIES));
        commit();

        verify(propertiesHandler).countLongTermWrite("skipped_newer");
        assertEquals(Map.of("K", true), memory.getConversationProperties().get(Conversation.KEY_CONTESTED_MEMORIES).getValueObject(),
                "the store refused the write, so nothing was accepted: K is still contested");
    }

    @Test
    @DisplayName("F4 — a conditional make-up write the store fails is still owed, and retried by the next turn")
    void failedConditionalWriteStaysOwed() throws Exception {
        long changedAt = System.currentTimeMillis() - 60_000;
        memory.setConversationState(ConversationState.READY);
        memory.getConversationProperties().put("K", new Property("K", "1", Scope.longTerm));
        memory.setPendingLongTermWrites(Set.of("K"));
        memory.setPendingLongTermWritesSince(Map.of("K", changedAt));
        when(userMemoryStore.getAllEntries("user-1")).thenReturn(List.of());
        when(userMemoryStore.upsertIfUnchanged(any(UserMemoryEntry.class), any())).thenThrow(new ResourceStoreException("mongo down"));

        nextTurn().say("thanks", new LinkedHashMap<>());
        assertThrows(ResourceStoreException.class, this::commit);

        assertEquals(Set.of("K"), memory.getPendingLongTermWrites(), "a store failure is not a newer value: K stays owed");
        assertEquals(Map.of("K", changedAt), memory.getPendingLongTermWritesSince(), "and keeps the time of its change");
        verify(propertiesHandler, never()).countLongTermWrite("skipped_newer");
    }

    @Test
    @DisplayName("F4 — an entry created between the read of an empty slot and the make-up write is not overwritten")
    void makeUpWriteIntoAnEmptySlotLosesToAnEntryCreatedAfterTheRead() throws Exception {
        long changedAt = System.currentTimeMillis() - 60_000;
        memory.setConversationState(ConversationState.READY);
        memory.getConversationProperties().put("K", new Property("K", "1", Scope.longTerm));
        memory.setPendingLongTermWrites(Set.of("K"));
        memory.setPendingLongTermWritesSince(Map.of("K", changedAt));
        // Another agent's self row is not the slot of a global write.
        var otherSlot = new UserMemoryEntry("o", "user-1", "K", "9", "fact", Visibility.self, "agent-2", List.of(), "conv-c", false, 0,
                Instant.now(), Instant.now());
        when(userMemoryStore.getAllEntries("user-1")).thenReturn(List.of(otherSlot));
        when(userMemoryStore.upsertIfUnchanged(any(UserMemoryEntry.class), any())).thenReturn(false);

        nextTurn().say("thanks", new LinkedHashMap<>());
        commit();

        verify(userMemoryStore).upsertIfUnchanged(argThat(e -> "K".equals(e.key()) && e.visibility() == Visibility.global), isNull());
        verify(userMemoryStore, never()).upsert(any(UserMemoryEntry.class));
        verify(propertiesHandler).countLongTermWrite("skipped_newer");
        assertTrue(memory.getPendingLongTermWrites().isEmpty());
    }

    @Test
    @DisplayName("an owed memory of a user erased since is given up, with and without a turn; an unreadable record leaves it owed")
    void makeUpWriteOfAnErasedUserIsNotMade() throws Exception {
        var changedAt = Instant.ofEpochMilli(System.currentTimeMillis() - 60_000);
        var writer = mock(OwedMemoryWriter.class);
        when(propertiesHandler.getOwedMemoryWriter()).thenReturn(writer);
        when(writer.write(any(), isNull(), eq(changedAt))).thenReturn(OwedMemoryWriter.Outcome.ERASED);

        owe(changedAt);
        nextTurn().say("thanks", new LinkedHashMap<>());
        commit();
        assertTrue(memory.getPendingLongTermWrites().isEmpty());

        owe(changedAt);
        assertTrue(nextTurn().storeOwedMemories());
        assertTrue(memory.getPendingLongTermWrites().isEmpty());

        verify(propertiesHandler, times(2)).countLongTermWrite("skipped_erased");
        verify(propertiesHandler, never()).countLongTermWrite("skipped_newer");
        verify(userMemoryStore, never()).upsertIfUnchanged(any(UserMemoryEntry.class), any());
        verify(userMemoryStore, never()).upsert(any(UserMemoryEntry.class));

        doThrow(new ResourceStoreException("unreadable")).when(writer).write(any(), isNull(), eq(changedAt));
        owe(changedAt);
        assertThrows(ResourceStoreException.class, () -> nextTurn().storeOwedMemories());
        assertEquals(Set.of("K"), memory.getPendingLongTermWrites());
    }

    private void owe(Instant changedAt) {
        memory.setConversationState(ConversationState.READY);
        memory.getConversationProperties().put("K", new Property("K", "1", Scope.longTerm));
        memory.setPendingLongTermWrites(Set.of("K"));
        memory.setPendingLongTermWritesSince(Map.of("K", changedAt.toEpochMilli()));
    }

    @Test
    @DisplayName("F4 — the slot of a write is the shared global entry, or the writing agent's own non-global one")
    void slotEntryIsTheUpsertIdentity() {
        Instant now = Instant.now();
        var global = new UserMemoryEntry("g", "user-1", "K", "1", "fact", Visibility.global, "agent-1", List.of(), "c", false, 0, now, now);
        var ownSelf = new UserMemoryEntry("s", "user-1", "K", "1", "fact", Visibility.self, "agent-1", List.of(), "c", false, 0, now, now);
        var otherGroup = new UserMemoryEntry("o", "user-1", "K", "1", "fact", Visibility.group, "agent-2", List.of("g1"), "c", false, 0, now,
                now);
        var stored = List.of(otherGroup, ownSelf, global);

        assertSame(global, Conversation.slotEntry(stored, "K", Visibility.global, "agent-2"));
        assertSame(ownSelf, Conversation.slotEntry(stored, "K", Visibility.group, "agent-1"));
        assertSame(otherGroup, Conversation.slotEntry(stored, "K", Visibility.self, "agent-2"));
        assertNull(Conversation.slotEntry(stored, "K", Visibility.self, "agent-3"));
        assertNull(Conversation.slotEntry(stored, "other", Visibility.global, "agent-1"));
    }

    @Test
    @DisplayName("F4 — a key changed in the current turn keeps last-writer-wins, whatever is stored")
    void currentTurnChangeIsWrittenRegardless() throws Exception {
        var newer = new UserMemoryEntry("e", "user-1", "K", "2", "fact", Visibility.global, "agent-2", List.of(), "conv-b", false, 0,
                Instant.now(), Instant.now());
        when(userMemoryStore.getAllEntries("user-1")).thenReturn(List.of(newer));
        Conversation conversation = nextTurn();
        memory.getConversationProperties().put("K", new Property("K", "3", Scope.longTerm));

        conversation.say("make it 3", new LinkedHashMap<>());
        commit();

        verify(userMemoryStore).upsert(argThat(e -> "K".equals(e.key()) && "3".equals(String.valueOf(e.value()))));
        assertTrue(memory.getPendingLongTermWritesSince().isEmpty());
    }

    @Test
    @DisplayName("A6 — a longTerm property under an engine key (conversation:*) is never written back")
    void engineKeyLongTermPropertyIsNotWritten() throws Exception {
        Conversation conversation = nextTurn();
        memory.getConversationProperties().put("conversation:running_summary",
                new Property("conversation:running_summary", "planted", Scope.longTerm));
        memory.getConversationProperties().put("dietary_restriction", new Property("dietary_restriction", "vegan", Scope.longTerm));

        conversation.say("I am vegan", new LinkedHashMap<>());
        commit();

        ArgumentCaptor<UserMemoryEntry> entry = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(userMemoryStore).upsert(entry.capture());
        assertEquals("dietary_restriction", entry.getValue().key());
    }

    @Test
    @DisplayName("A6 — a stored memory under an engine key is ignored when memories are loaded into a conversation")
    void engineKeyMemoryIsNotLoaded() throws Exception {
        Instant now = Instant.now();
        var planted = new UserMemoryEntry("p", "user-1", "conversation:summary_through_step", "99999", "fact", Visibility.global, null,
                List.of(), null, false, 0, now, now);
        var real = new UserMemoryEntry("r", "user-1", "color", "teal", "fact", Visibility.global, null, List.of(), null, false, 0, now, now);
        when(userMemoryStore.getVisibleEntries(any(), any(), any(), any(), anyInt())).thenReturn(List.of(planted, real));

        nextTurn().init(new LinkedHashMap<>());

        assertFalse(memory.getConversationProperties().containsKey("conversation:summary_through_step"));
        assertEquals("teal", memory.getConversationProperties().get("color").getValueString());
    }

    @Test
    @DisplayName("G6 — an untouched recalled memory is not re-upserted, so its updatedAt survives")
    void untouchedLongTermPropertyIsNotRewritten() throws Exception {
        memory.getConversationProperties().put("favorite_color", new Property("favorite_color", "blue", Scope.longTerm));

        nextTurn().say("hello", new LinkedHashMap<>());
        commit();

        verify(userMemoryStore, never()).upsert(any(UserMemoryEntry.class));
    }

    @Test
    @DisplayName("G6 — a longTerm property whose value CHANGED this turn is upserted")
    void changedLongTermPropertyIsWritten() throws Exception {
        memory.getConversationProperties().put("favorite_color", new Property("favorite_color", "blue", Scope.longTerm));

        Conversation conversation = nextTurn();
        // the turn changes the value
        memory.getConversationProperties().put("favorite_color", new Property("favorite_color", "green", Scope.longTerm));
        conversation.say("make it green", new LinkedHashMap<>());
        commit();

        ArgumentCaptor<UserMemoryEntry> entry = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(userMemoryStore).upsert(entry.capture());
        assertEquals("favorite_color", entry.getValue().key());
        assertEquals("green", entry.getValue().value());
    }

    @Test
    @DisplayName("G6 — a longTerm property created during the turn is upserted")
    void newLongTermPropertyIsWritten() throws Exception {
        Conversation conversation = nextTurn();
        memory.getConversationProperties().put("dietary_restriction", new Property("dietary_restriction", "vegan", Scope.longTerm));

        conversation.say("I am vegan", new LinkedHashMap<>());
        commit();

        ArgumentCaptor<UserMemoryEntry> entry = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(userMemoryStore).upsert(entry.capture());
        assertEquals("dietary_restriction", entry.getValue().key());
    }

    /**
     * An agent that requires peer verification is not shown a global memory whose
     * value another agent wrote. When the user tells it the fact again, its
     * longTerm property is written like any agent's: dropped, the user's statement
     * was lost on every turn, and the agent, never shown the stored value and never
     * its writer, asked again in every conversation. Written, the agent is the
     * value's last writer and is shown it from then on.
     */
    @Test
    @DisplayName("a verifying agent's global write replaces a value another agent last wrote, and the agent becomes its writer")
    void aVerifyingAgentsGlobalWriteReplacesAnotherAgentsValue() throws Exception {
        memory.setPeerVerificationRequired(true);
        var othersValue = new UserMemoryEntry("e1", "user-1", "preferred_language", "de", "fact", Visibility.global, null, List.of(), "conv-o",
                false, 0, Instant.now(), Instant.now(), "agent-o");
        when(userMemoryStore.getAllEntries("user-1")).thenReturn(List.of(othersValue));

        Conversation conversation = nextTurn();
        memory.getConversationProperties().put("preferred_language", new Property("preferred_language", "en", Scope.longTerm));
        conversation.say("I speak English now", new LinkedHashMap<>());
        commit();

        ArgumentCaptor<UserMemoryEntry> written = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(userMemoryStore).upsert(written.capture());
        assertEquals("preferred_language", written.getValue().key());
        assertEquals("en", written.getValue().value());
        assertEquals(Visibility.global, written.getValue().visibility());
        assertEquals("agent-1", written.getValue().lastWriterAgentId());
        assertTrue(memory.getPendingLongTermWrites().isEmpty());
    }

    @Test
    @DisplayName("G6 — a second turn that changes nothing writes nothing either")
    void secondTurnWithoutChangesWritesNothing() throws Exception {
        Conversation first = nextTurn();
        memory.getConversationProperties().put("dietary_restriction", new Property("dietary_restriction", "vegan", Scope.longTerm));
        first.say("I am vegan", new LinkedHashMap<>());
        commit();
        verify(userMemoryStore, times(1)).upsert(any(UserMemoryEntry.class));

        nextTurn().say("thanks", new LinkedHashMap<>());
        commit();

        verify(userMemoryStore, times(1)).upsert(any(UserMemoryEntry.class));
    }

    // =================================================================
    // Visibility at the persistence boundary
    // =================================================================

    private UserMemoryEntry persistedAfterTurn(Property property, Map<String, Context> context) throws Exception {
        // One no-op workflow: a turn's context is written into the step as it enters
        // each workflow, and a real turn always has at least one.
        Conversation conversation = turnWith(workflowThat(() -> {
        }));
        memory.getConversationProperties().put(property.getName(), property);
        conversation.say("turn", context);
        commit();
        ArgumentCaptor<UserMemoryEntry> entry = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(userMemoryStore).upsert(entry.capture());
        return entry.getValue();
    }

    @Test
    @DisplayName("a group-visible longTerm property carries the conversation's group id — without it no reader can ever match it")
    void groupPropertyCarriesTheGroupId() throws Exception {
        var property = new Property("sprint_goal", "ship billing", Scope.longTerm);
        property.setVisibility(Visibility.group);
        var context = new LinkedHashMap<String, Context>();
        context.put("groupId", new Context(Context.ContextType.string, "team-1"));

        UserMemoryEntry stored = persistedAfterTurn(property, context);

        assertEquals(Visibility.group, stored.visibility());
        assertEquals(List.of("team-1"), stored.groupIds());
    }

    @Test
    @DisplayName("a group-visible property outside any group is stored as self — reachable by its owner, never wider")
    void groupPropertyWithoutAGroupFallsBackToSelf() throws Exception {
        var property = new Property("sprint_goal", "ship billing", Scope.longTerm);
        property.setVisibility(Visibility.group);

        UserMemoryEntry stored = persistedAfterTurn(property, new LinkedHashMap<>());

        assertEquals(Visibility.self, stored.visibility());
        assertEquals(List.of(), stored.groupIds());
    }

    /** An earlier step on which the group orchestrator put the member's group. */
    private void earlierStepInGroup(String groupId, String groupConversationId) {
        memory.getCurrentStep().storeData(new Data<Object>("context:groupId", new Context(Context.ContextType.string, groupId)));
        memory.getCurrentStep()
                .storeData(new Data<Object>("context:groupConversationId", new Context(Context.ContextType.string, groupConversationId)));
        memory.startNextStep();
    }

    @Test
    @DisplayName("an earlier step's groupId scopes a group property when the running discussion confirms the membership")
    void earlierStepGroupIdIsUsedWhenVerified() throws Exception {
        earlierStepInGroup("team-1", "gc-1");
        when(propertiesHandler.getGroupMembershipCheck())
                .thenReturn((discussion, conversation, group) -> "gc-1".equals(discussion) && memory.getConversationId().equals(conversation)
                        && "team-1".equals(group));
        var property = new Property("sprint_goal", "ship billing", Scope.longTerm);
        property.setVisibility(Visibility.group);

        UserMemoryEntry stored = persistedAfterTurn(property, new LinkedHashMap<>());

        assertEquals(Visibility.group, stored.visibility());
        assertEquals(List.of("team-1"), stored.groupIds());
    }

    @Test
    @DisplayName("an unverified earlier-step groupId (e.g. forged before ClientContextGuard) does not scope a group property")
    void earlierStepGroupIdIsIgnoredWhenUnverified() throws Exception {
        earlierStepInGroup("another-team", "gc-gone");
        when(propertiesHandler.getGroupMembershipCheck()).thenReturn((discussion, conversation, group) -> false);
        var property = new Property("sprint_goal", "ship billing", Scope.longTerm);
        property.setVisibility(Visibility.group);

        UserMemoryEntry stored = persistedAfterTurn(property, new LinkedHashMap<>());

        assertEquals(Visibility.self, stored.visibility());
        assertEquals(List.of(), stored.groupIds());
    }

    @Test
    @DisplayName("defaultVisibility applies to a property that sets none, with the memory tools OFF")
    void defaultVisibilityAppliesWithoutMemoryTools() throws Exception {
        var config = new AgentConfiguration.UserMemoryConfig();
        config.setDefaultVisibility("self");
        when(propertiesHandler.getUserMemoryConfig()).thenReturn(config);
        when(propertiesHandler.isMemoryToolsEnabled()).thenReturn(false);

        UserMemoryEntry stored = persistedAfterTurn(new Property("internal_note", "x", Scope.longTerm), new LinkedHashMap<>());

        assertEquals(Visibility.self, stored.visibility(), "an agent's defaultVisibility must not require the LLM memory tool");
    }

    /**
     * H9c: a property setter naming a {@code _gdpr_} key must not reach the store
     * (which refuses it, failing the turn) and must not stop the turn's other
     * longTerm writes from landing.
     */
    @Test
    @DisplayName("H9c — a reserved _gdpr_ longTerm property is never written back; the others still are")
    void reservedLongTermPropertyIsNotWritten() throws Exception {
        Conversation conversation = nextTurn();
        memory.getConversationProperties().put("_gdpr_processing_restricted",
                new Property("_gdpr_processing_restricted", "false", Scope.longTerm));
        memory.getConversationProperties().put("dietary_restriction", new Property("dietary_restriction", "vegan", Scope.longTerm));

        assertDoesNotThrow(() -> conversation.say("I am vegan", new LinkedHashMap<>()));
        commit();

        ArgumentCaptor<UserMemoryEntry> entry = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(userMemoryStore).upsert(entry.capture());
        assertEquals("dietary_restriction", entry.getValue().key());
        verify(userMemoryStore, never()).upsertReserved(any());
    }

    /** A workflow whose lifecycle does {@code action} and nothing else. */
    private IExecutableWorkflow workflowThat(ThrowingAction action) throws Exception {
        IExecutableWorkflow workflow = mock(IExecutableWorkflow.class);
        ILifecycleManager lifecycleManager = mock(ILifecycleManager.class);
        when(workflow.getWorkflowId()).thenReturn("wf1");
        when(workflow.getLifecycleManager()).thenReturn(lifecycleManager);
        doAnswer(invocation -> {
            action.run();
            return null;
        }).when(lifecycleManager).executeLifecycle(any(), any());
        return workflow;
    }

    @FunctionalInterface
    private interface ThrowingAction {
        void run() throws Exception;
    }

    private Conversation turnWith(IExecutableWorkflow workflow) {
        return new Conversation(List.of(workflow), memory, propertiesHandler,
                (IConversation.IConversationOutputRenderer) null);
    }

    private static HitlDecision approved() {
        var decision = new HitlDecision();
        decision.setVerdict(HitlVerdict.APPROVED);
        return decision;
    }

    @Test
    @DisplayName("a longTerm property set by a turn that PAUSES for approval is still written on resume")
    void longTermWriteSurvivesAHitlPause() throws Exception {
        IExecutableWorkflow pausing = workflowThat(() -> {
            memory.getConversationProperties().put("dietary_restriction",
                    new Property("dietary_restriction", "vegan", Scope.longTerm));
            throw new ConversationPauseException("wf1", 2, "needs approval");
        });

        turnWith(pausing).say("I am vegan", new LinkedHashMap<>());

        assertEquals(ConversationState.AWAITING_HUMAN, memory.getConversationState());
        verify(userMemoryStore, never()).upsert(any(UserMemoryEntry.class));

        // The human approves. ConversationService builds a NEW Conversation over the
        // memory it reloaded from the conversation document — which already carries
        // the un-persisted property, so a value diff alone can never see it as changed.
        turnWith(pausing).resume(approved());
        commit();

        ArgumentCaptor<UserMemoryEntry> entry = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(userMemoryStore).upsertIfUnchanged(entry.capture(), isNull());
        assertEquals("dietary_restriction", entry.getValue().key());
        assertEquals("vegan", entry.getValue().value());
    }

    /**
     * The baseline must model what the USER MEMORY STORE holds, not what the
     * conversation document holds. A HITL pause persists the document (properties
     * included) without ever upserting, so a resume that re-captured the document
     * as its baseline would see "unchanged" and drop the property forever.
     * <p>
     * Same scenario as {@link #longTermWriteSurvivesAHitlPause()}, but resumed with
     * a REJECTED verdict — the owed write must not depend on the verdict.
     */
    @Test
    @DisplayName("G6 — a longTerm property set in a turn that HITL-pauses is still persisted on resume")
    void longTermPropertySetBeforeAPauseIsPersistedOnResume() throws Exception {
        IExecutableWorkflow workflow = workflowThat(() -> {
            // The turn sets the property and THEN trips the human-approval gate.
            memory.getConversationProperties().put("dietary_restriction",
                    new Property("dietary_restriction", "vegan", Scope.longTerm));
            throw new ConversationPauseException("wf1", 2, "needs approval");
        });

        turnWith(workflow).say("I am vegan", new LinkedHashMap<>());

        // The pause skips the post-conversation tasks, so nothing reached the store —
        // but the AWAITING_HUMAN snapshot DID carry the property into the document.
        assertEquals(ConversationState.AWAITING_HUMAN, memory.getConversationState());
        verify(userMemoryStore, never()).upsert(any(UserMemoryEntry.class));

        // Resume: a FRESH Conversation over the hydrated memory, as
        // Agent#continueConversation builds for the resume request.
        HitlDecision decision = new HitlDecision();
        decision.setVerdict(HitlVerdict.REJECTED);
        turnWith(workflow).resume(decision);
        commit();

        ArgumentCaptor<UserMemoryEntry> entry = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(userMemoryStore).upsertIfUnchanged(entry.capture(), isNull());
        assertEquals("dietary_restriction", entry.getValue().key());
        assertEquals("vegan", entry.getValue().value());
    }

    @Test
    @DisplayName("a longTerm property set by a turn that ERRORS is still written by the next completed turn")
    void longTermWriteSurvivesAFailedTurn() throws Exception {
        IExecutableWorkflow failing = workflowThat(() -> {
            memory.getConversationProperties().put("allergy", new Property("allergy", "peanuts", Scope.longTerm));
            throw new LifecycleException("task blew up");
        });

        Conversation errored = turnWith(failing);
        assertThrows(LifecycleException.class, () -> errored.say("I am allergic to peanuts", new LinkedHashMap<>()));
        assertEquals(ConversationState.ERROR, memory.getConversationState());
        verify(userMemoryStore, never()).upsert(any(UserMemoryEntry.class));

        nextTurn().say("ok", new LinkedHashMap<>());
        commit();

        ArgumentCaptor<UserMemoryEntry> entry = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(userMemoryStore).upsertIfUnchanged(entry.capture(), isNull());
        assertEquals("allergy", entry.getValue().key());
    }

    /**
     * Same divergence, reached through a turn that ended in ERROR: the post-tasks
     * never ran, so the restored document is not a persisted baseline either.
     */
    @Test
    @DisplayName("G6 — a longTerm property left over from an ERRORed turn is persisted on the next turn")
    void longTermPropertyFromAnErroredTurnIsPersistedOnTheNextTurn() throws Exception {
        memory.getConversationProperties().put("favorite_color", new Property("favorite_color", "blue", Scope.longTerm));
        memory.setConversationState(ConversationState.ERROR);

        nextTurn().say("hello again", new LinkedHashMap<>());
        commit();

        ArgumentCaptor<UserMemoryEntry> entry = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(userMemoryStore).upsertIfUnchanged(entry.capture(), isNull());
        assertEquals("favorite_color", entry.getValue().key());
        assertEquals("blue", entry.getValue().value());
    }

    @Test
    @DisplayName("an owed write that the store rejects is retried by the following turn, not swallowed")
    void failedUpsertIsRetriedOnTheNextTurn() throws Exception {
        doThrow(new ResourceStoreException("mongo down"))
                .when(userMemoryStore).upsert(any(UserMemoryEntry.class));

        Conversation first = nextTurn();
        memory.getConversationProperties().put("home_city", new Property("home_city", "Vienna", Scope.longTerm));
        // The turn itself completes and is stored (READY); its write runs after the
        // store (A5) and fails there. The owed key stays recorded in the conversation
        // the turn stored — no ERROR, no hand-set state — and that is what makes the
        // next turn write it.
        assertDoesNotThrow(() -> first.say("I live in Vienna", new LinkedHashMap<>()));
        assertTrue(memory.getPendingLongTermWrites().contains("home_city"), "the stored document names the owed key");
        assertThrows(ResourceStoreException.class, this::commit);
        assertEquals(ConversationState.READY, memory.getConversationState());
        assertTrue(memory.getPendingLongTermWrites().contains("home_city"), "still owed after the failed write");

        reset(userMemoryStore);
        when(userMemoryStore.upsertIfUnchanged(any(UserMemoryEntry.class), any())).thenReturn(true);

        nextTurn().say("thanks", new LinkedHashMap<>());
        commit();

        ArgumentCaptor<UserMemoryEntry> entry = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(userMemoryStore).upsertIfUnchanged(entry.capture(), isNull());
        assertEquals("home_city", entry.getValue().key());
    }

    /**
     * G10 narrowed the step scope too far: the mirror that backs
     * {@code {memory.current.properties.X}} was suppressed outright, so a
     * step-scoped property was invisible to templates even during the turn that set
     * it. The documented contract is that step scope lives FOR the turn and is
     * cleared at the END of it — so the mirror is written and then stripped again
     * when the property is dropped, before the step is persisted.
     */
    @Test
    @DisplayName("G10 — a step-scoped property resolves via {memory.current.properties.X} during its turn only")
    void stepScopedPropertyIsMirroredForTheTurnAndUnmirroredAfterIt() throws Exception {
        Map<String, Object> visibleDuringTurn = new LinkedHashMap<>();
        IExecutableWorkflow workflow = workflowThat(() -> {
            memory.getConversationProperties().put("tmp", new Property("tmp", "scratch", Scope.step));
            memory.getConversationProperties().put("keep", new Property("keep", "kept", Scope.conversation));
            visibleDuringTurn.putAll(mirroredProperties());
        });

        turnWith(workflow).say("hi", new LinkedHashMap<>());

        assertEquals("scratch", visibleDuringTurn.get("tmp"),
                "{memory.current.properties.tmp} must resolve during the turn that set it");
        assertEquals("kept", visibleDuringTurn.get("keep"));

        Map<String, Object> afterTurn = mirroredProperties();
        assertNull(afterTurn.get("tmp"), "the step-scoped mirror must not survive into the persisted step");
        assertEquals("kept", afterTurn.get("keep"));
    }

    /** The {@code properties} conversation output of the current step. */
    private Map<String, Object> mirroredProperties() {
        Object mirrored = memory.getCurrentStep().getConversationOutput().get("properties");
        if (mirrored instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            map.forEach((key, value) -> copy.put(String.valueOf(key), value));
            return copy;
        }
        return new LinkedHashMap<>();
    }

    @Test
    @DisplayName("G10 — a step-scoped property is dropped at the end of the turn")
    void stepScopedPropertyIsDroppedAfterTheTurn() throws Exception {
        Conversation conversation = nextTurn();
        memory.getConversationProperties().put("temp", new Property("temp", "value", Scope.step));
        memory.getConversationProperties().put("keep", new Property("keep", "value", Scope.conversation));

        conversation.say("hi", new LinkedHashMap<>());

        assertFalse(memory.getConversationProperties().containsKey("temp"));
        assertNull(memory.getConversationProperties().toMap().get("temp"));
        assertTrue(memory.getConversationProperties().containsKey("keep"));
    }

    /**
     * A key visible twice — the shared global row and this agent's own self row —
     * lands in one property slot. The last one listed used to win, which for a
     * recall ordered by update time was the older global value.
     */
    @Test
    @DisplayName("a self entry wins over a global entry with the same key, whatever the recall order")
    void mostSpecificScopeWinsAtLoad() {
        Instant now = Instant.now();
        var self = new UserMemoryEntry("s", "user-1", "lang", "fr", "fact", Visibility.self, "agent-1", List.of(), null, false, 0, now, now);
        var global = new UserMemoryEntry("g", "user-1", "lang", "en", "fact", Visibility.global, null, List.of(), null, false, 0,
                now.minusSeconds(3600), now.minusSeconds(3600));
        var other = new UserMemoryEntry("o", "user-1", "color", "teal", "fact", Visibility.global, null, List.of(), null, false, 0, now, now);

        var chosen = Conversation.mostSpecificPerKey(List.of(self, global, other));

        assertEquals(List.of("s", "o"), chosen.stream().map(UserMemoryEntry::id).toList());
        assertEquals(List.of("s", "o"), Conversation.mostSpecificPerKey(List.of(global, self, other)).stream().map(UserMemoryEntry::id).toList());
    }

    @Test
    @DisplayName("a superseded entry gives way to its visible replacement, more specific scope or not")
    void supersededEntryGivesWayAtLoad() {
        Instant now = Instant.now();
        var superseded = new UserMemoryEntry("s", "user-1", "lang", "fr", "fact", Visibility.self, "agent-1", List.of(), null, false, 0,
                now.minusSeconds(60), now.minusSeconds(60), Assessment.SUPERSEDED, "g");
        var replacement = new UserMemoryEntry("g", "user-1", "lang", "de", "fact", Visibility.global, "agent-2", List.of(), null, false, 0, now,
                now);

        assertEquals(List.of("g"), Conversation.mostSpecificPerKey(List.of(superseded, replacement)).stream().map(UserMemoryEntry::id).toList());
    }

    @Test
    @DisplayName("a superseded entry that is the reader's only one for its key is still loaded")
    void lonelySupersededEntryIsKept() {
        Instant now = Instant.now();
        var superseded = new UserMemoryEntry("s", "user-1", "lang", "fr", "fact", Visibility.self, "agent-1", List.of(), null, false, 0, now,
                now, Assessment.SUPERSEDED, "invisible");

        assertEquals(List.of("s"), Conversation.mostSpecificPerKey(List.of(superseded)).stream().map(UserMemoryEntry::id).toList());
    }

    @Test
    @DisplayName("a contested memory is loaded as usual and listed in properties.contestedMemories")
    void contestedMemoryIsMarked() throws Exception {
        Instant now = Instant.now();
        var contested = new UserMemoryEntry("c", "user-1", "lang", "fr", "fact", Visibility.self, "agent-1", List.of(), null, true, 0, now, now,
                Assessment.CONTESTED, null);
        var accepted = new UserMemoryEntry("a", "user-1", "color", "teal", "fact", Visibility.self, "agent-1", List.of(), null, false, 0, now,
                now);
        when(userMemoryStore.getVisibleEntries(any(), any(), any(), any(), anyInt())).thenReturn(List.of(contested, accepted));

        nextTurn().init(new LinkedHashMap<>());

        assertEquals("fr", memory.getConversationProperties().get("lang").getValueString());
        Property marker = memory.getConversationProperties().get(Conversation.KEY_CONTESTED_MEMORIES);
        assertNotNull(marker);
        assertEquals(Scope.conversation, marker.getScope(), "the marker must never be persisted as a memory");
        assertEquals(Map.of("lang", true), marker.getValueObject());
        verify(userMemoryStore, never()).upsert(any(UserMemoryEntry.class));
    }

    @Test
    @DisplayName("no contested memory, no marker")
    void noContestNoMarker() throws Exception {
        Instant now = Instant.now();
        var accepted = new UserMemoryEntry("a", "user-1", "color", "teal", "fact", Visibility.self, "agent-1", List.of(), null, false, 0, now,
                now);
        when(userMemoryStore.getVisibleEntries(any(), any(), any(), any(), anyInt())).thenReturn(List.of(accepted));

        nextTurn().init(new LinkedHashMap<>());

        assertFalse(memory.getConversationProperties().containsKey(Conversation.KEY_CONTESTED_MEMORIES));
    }

    @Test
    @DisplayName("rewriting a contested key lifts it from the marker for the rest of the conversation")
    void rewritingLiftsTheMarker() throws Exception {
        Instant now = Instant.now();
        var lang = new UserMemoryEntry("c", "user-1", "lang", "fr", "fact", Visibility.self, "agent-1", List.of(), null, true, 0, now, now,
                Assessment.CONTESTED, null);
        var city = new UserMemoryEntry("d", "user-1", "city", "Vienna", "fact", Visibility.self, "agent-1", List.of(), null, true, 0, now, now,
                Assessment.CONTESTED, null);
        when(userMemoryStore.getVisibleEntries(any(), any(), any(), any(), anyInt())).thenReturn(List.of(lang, city));
        nextTurn().init(new LinkedHashMap<>());

        Conversation turn = nextTurn();
        memory.getConversationProperties().put("lang", new Property("lang", "de", Scope.longTerm));
        turn.say("I speak German", new LinkedHashMap<>());
        commit();

        verify(userMemoryStore).upsert(argThat(e -> "lang".equals(e.key()) && e.assessment() == Assessment.ACCEPTED));
        assertEquals(Map.of("city", true), memory.getConversationProperties().get(Conversation.KEY_CONTESTED_MEMORIES).getValueObject());

        Conversation next = nextTurn();
        memory.getConversationProperties().put("city", new Property("city", "Graz", Scope.longTerm));
        next.say("I moved to Graz", new LinkedHashMap<>());
        commit();

        assertFalse(memory.getConversationProperties().containsKey(Conversation.KEY_CONTESTED_MEMORIES));
    }

    @Test
    @DisplayName("within one scope, the newest entry wins")
    void newestWinsWithinAScope() {
        Instant now = Instant.now();
        var older = new UserMemoryEntry("old", "user-1", "lang", "en", "fact", Visibility.group, "agent-1", List.of("g"), null, false, 0, now,
                now.minusSeconds(60));
        var newer = new UserMemoryEntry("new", "user-1", "lang", "de", "fact", Visibility.group, "agent-2", List.of("g"), null, false, 0, now,
                now);

        assertEquals("new", Conversation.mostSpecificPerKey(List.of(older, newer)).getFirst().id());
        assertEquals("new", Conversation.mostSpecificPerKey(List.of(newer, older)).getFirst().id());
    }

    @Test
    @DisplayName("a step-scoped property is dropped even when the turn ERRORs")
    void stepScopedPropertyIsDroppedWhenTheTurnFails() throws Exception {
        IExecutableWorkflow failing = workflowThat(() -> {
            memory.getConversationProperties().put("temp", new Property("temp", "value", Scope.step));
            throw new LifecycleException("task blew up");
        });

        Conversation errored = turnWith(failing);
        assertThrows(LifecycleException.class, () -> errored.say("hi", new LinkedHashMap<>()));

        // The ERROR snapshot is still persisted — before, it carried the step property
        // into the next turn's {properties.temp} and rule matching.
        assertEquals(ConversationState.ERROR, memory.getConversationState());
        assertFalse(memory.getConversationProperties().containsKey("temp"),
                "step scope means cleared at the end of the turn — a failed turn ends too");
        assertNull(mirroredProperties().get("temp"));
    }

    @Test
    @DisplayName("a step-scoped property survives a HITL pause, and is dropped when the resumed step ends")
    void stepScopedPropertySurvivesAPauseUntilTheResumedStepEnds() throws Exception {
        IExecutableWorkflow pausing = workflowThat(() -> {
            memory.getConversationProperties().put("temp", new Property("temp", "value", Scope.step));
            throw new ConversationPauseException("wf1", 2, "needs approval");
        });

        turnWith(pausing).say("hi", new LinkedHashMap<>());

        assertEquals(ConversationState.AWAITING_HUMAN, memory.getConversationState());
        assertTrue(memory.getConversationProperties().containsKey("temp"),
                "the paused step is not over: the resumed pipeline may still read it");

        turnWith(pausing).resume(approved());
        commit();

        assertFalse(memory.getConversationProperties().containsKey("temp"));
    }
}
