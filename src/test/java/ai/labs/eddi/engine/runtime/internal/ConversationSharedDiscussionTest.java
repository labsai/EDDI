/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import java.util.Set;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import static org.mockito.ArgumentMatchers.anyBoolean;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.configs.properties.model.Property.Scope;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.engine.lifecycle.IConversation;
import ai.labs.eddi.engine.lifecycle.ILifecycleManager;
import ai.labs.eddi.engine.lifecycle.exceptions.ConversationPauseException;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.DiscussionAudience;
import ai.labs.eddi.engine.memory.IPropertiesHandler;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.runtime.IExecutableWorkflow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A conversation that answers into a group discussion other people take part in
 * loads and stores none of its user's own memories.
 */
@DisplayName("Conversation — memories in a discussion other people take part in")
class ConversationSharedDiscussionTest {

    private static final String DISCUSSION = "64b7f0c2a1d3e4f5a6b7c8f0";

    private ConversationMemory memory;
    private IUserMemoryStore store;
    private IPropertiesHandler propertiesHandler;
    private IExecutableWorkflow workflow;
    private ILifecycleManager lifecycleManager;

    @BeforeEach
    void setUp() throws Exception {
        memory = new ConversationMemory("aabbccddeeff112233445566", "agent-1", 1, "alice");
        store = mock(IUserMemoryStore.class);
        propertiesHandler = mock(IPropertiesHandler.class);
        when(propertiesHandler.getUserMemoryStore()).thenReturn(store);
        workflow = mock(IExecutableWorkflow.class);
        when(workflow.getWorkflowId()).thenReturn("wf-1");
        lifecycleManager = mock(ILifecycleManager.class);
        when(workflow.getLifecycleManager()).thenReturn(lifecycleManager);
        when(store.getVisibleEntries(eq("alice"), eq("agent-1"), anyList(), anyString(), anyInt())).thenReturn(List.of(
                entry("private_note", Visibility.global, List.of()), entry("own_note", Visibility.self, List.of()),
                entry("team_fact", Visibility.group, List.of("group-1"))));
        // What the store answers when asked for the group's entries only.
        when(store.getGroupEntries(eq("alice"), eq("agent-1"), anyList(), anyString(), anyInt(), anyBoolean(), anyBoolean()))
                .thenAnswer(invocation -> ((List<?>) invocation.getArgument(2)).isEmpty()
                        ? List.of()
                        : List.of(entry("team_fact", Visibility.group, List.of("group-1"))));
    }

    private static UserMemoryEntry entry(String key, Visibility visibility, List<String> groups) {
        return new UserMemoryEntry("id-" + key, "alice", key, "value", "fact", visibility, "agent-1", groups, "conv-0", false, 0, Instant.now(),
                Instant.now());
    }

    private Conversation conversation() {
        return new Conversation(List.of(workflow), memory, propertiesHandler, (IConversation.IConversationOutputRenderer) null);
    }

    private static Map<String, Context> memberContext() {
        Map<String, Context> context = new LinkedHashMap<>();
        context.put("groupId", new Context(Context.ContextType.string, "group-1"));
        context.put("groupConversationId", new Context(Context.ContextType.string, DISCUSSION));
        return context;
    }

    private void commit() throws Exception {
        var afterCommit = memory.takeAfterCommit();
        if (afterCommit != null) {
            afterCommit.run();
        }
    }

    @Test
    @DisplayName("a member's conversation in a shared discussion loads only what is shared with the group")
    void noPersonalMemoriesLoadedInASharedDiscussion() throws Exception {
        when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(true);

        conversation().init(memberContext());

        assertTrue(memory.getConversationProperties().containsKey("team_fact"));
        assertFalse(memory.getConversationProperties().containsKey("private_note"));
        assertFalse(memory.getConversationProperties().containsKey("own_note"));
        assertEquals(Boolean.TRUE, DiscussionAudience.markedShared(memory), "recorded for everything the turn is offered");
    }

    @Test
    @DisplayName("the start step of a member's conversation counts as a shared turn, so a discussion shared from the start keeps one conversation")
    void theStartStepIsAMemberTurnOfTheSharedDiscussion() throws Exception {
        when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(true);

        conversation().init(memberContext());

        assertTrue(DiscussionAudience.everyMemberTurnSharedWith(ConversationMemoryUtilities.convertConversationMemory(memory), Set.of(DISCUSSION)));
    }

    @Test
    @DisplayName("with only the starter in the discussion everything is loaded as before")
    void personalMemoriesLoadedWithOnlyTheStarter() throws Exception {
        when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(false);

        conversation().init(memberContext());

        assertTrue(memory.getConversationProperties().containsKey("private_note"));
        assertTrue(memory.getConversationProperties().containsKey("own_note"));
        assertEquals(Boolean.FALSE, DiscussionAudience.markedShared(memory));
    }

    @Test
    @DisplayName("a 1:1 conversation records nothing and loads everything")
    void oneToOneIsUnchanged() throws Exception {
        conversation().init(new LinkedHashMap<>());

        assertTrue(memory.getConversationProperties().containsKey("private_note"));
        assertNull(DiscussionAudience.markedShared(memory));
        verify(propertiesHandler, never()).isSharedDiscussion(DISCUSSION);
    }

    @Test
    @DisplayName("work handed over from a shared discussion loads none of the user's own memories either")
    void handedOverWorkLoadsNoPersonalMemories() throws Exception {
        when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(true);
        Map<String, Context> context = new LinkedHashMap<>();
        DiscussionAudience.mark(context, DISCUSSION);

        conversation().init(context);

        assertFalse(memory.getConversationProperties().containsKey("private_note"));
        assertFalse(memory.getConversationProperties().containsKey("own_note"));
    }

    @Test
    @DisplayName("a turn in a shared discussion stores a longTerm property only when it is shared with the group")
    void onlyGroupPropertiesStoredInASharedDiscussion() throws Exception {
        when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(true);
        conversation().init(memberContext());
        commit();

        // What a property setter does while the turn runs.
        doAnswer(invocation -> {
            var personal = new Property("drink_note", "planted", Scope.longTerm);
            personal.setVisibility(Visibility.global);
            memory.getConversationProperties().put("drink_note", personal);
            var shared = new Property("agreed_date", "Friday", Scope.longTerm);
            shared.setVisibility(Visibility.group);
            memory.getConversationProperties().put("agreed_date", shared);
            return null;
        }).when(lifecycleManager).executeLifecycle(any(), any());
        conversation().say("the other person's words", memberContext());
        commit();

        ArgumentCaptor<UserMemoryEntry> written = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(store).upsert(written.capture());
        assertEquals("agreed_date", written.getValue().key());
        assertEquals(Visibility.group, written.getValue().visibility());
        verify(propertiesHandler).countLongTermWrite("skipped_shared_discussion");
    }

    @Test
    @DisplayName("control: with only the starter the same property is stored")
    void personalPropertyStoredWithOnlyTheStarter() throws Exception {
        when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(false);
        conversation().init(memberContext());
        commit();

        doAnswer(invocation -> {
            var personal = new Property("drink_note", "tea", Scope.longTerm);
            personal.setVisibility(Visibility.global);
            memory.getConversationProperties().put("drink_note", personal);
            return null;
        }).when(lifecycleManager).executeLifecycle(any(), any());
        conversation().say("my own words", memberContext());
        commit();

        ArgumentCaptor<UserMemoryEntry> written = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(store).upsert(written.capture());
        assertEquals("drink_note", written.getValue().key());
    }

    @Test
    @DisplayName("a member's conversation gives up its user's own memories once somebody else has joined")
    void personalMemoriesAreDroppedWhenSomebodyJoinsLater() throws Exception {
        when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(false);
        conversation().init(memberContext());
        commit();
        assertTrue(memory.getConversationProperties().containsKey("private_note"));

        when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(true);
        conversation().say("next round", memberContext());

        assertFalse(memory.getConversationProperties().containsKey("private_note"));
        assertFalse(memory.getConversationProperties().containsKey("own_note"));
        assertTrue(memory.getConversationProperties().containsKey("team_fact"));
        verify(store, never()).upsert(any());
    }

    @Test
    @DisplayName("a shared discussion asks the store for the group's entries, with the agent's limit, and never for the personal ones")
    void sharedDiscussionRecallsThroughTheGroupQuery() throws Exception {
        when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(true);
        var config = new AgentConfiguration.UserMemoryConfig();
        config.setMaxRecallEntries(1);
        memory.setUserMemoryConfig(config);

        conversation().init(memberContext());

        // The limit goes to the store with the restriction: its window counts group
        // entries alone.
        verify(store).getGroupEntries(eq("alice"), eq("agent-1"), eq(List.of("group-1")), anyString(), eq(1), eq(false), eq(false));
        verify(store, never()).getVisibleEntries(anyString(), anyString(), anyList(), anyString(), anyInt());
        verify(store, never()).getVisibleEntries(anyString(), anyString(), anyList(), anyString(), anyInt(), anyBoolean());
        assertTrue(memory.getConversationProperties().containsKey("team_fact"));
    }

    @Test
    @DisplayName("recalled userInfo is given up like any other personal memory once somebody else has joined, unless it is the group's")
    void recalledUserInfoIsDroppedWhenSomebodyJoinsLater() throws Exception {
        for (Visibility stored : List.of(Visibility.global, Visibility.group)) {
            memory = new ConversationMemory("aabbccddeeff112233445566", "agent-1", 1, "alice");
            var userInfo = new UserMemoryEntry("id-userInfo", "alice", "userInfo", Map.of("city", "Vienna"), "fact", stored, "agent-1",
                    List.of("group-1"), "conv-0", false, 0, Instant.now(), Instant.now());
            when(store.getVisibleEntries(eq("alice"), eq("agent-1"), anyList(), anyString(), anyInt())).thenReturn(List.of(userInfo));
            when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(false);
            conversation().init(memberContext());
            commit();
            assertEquals(stored, memory.getConversationProperties().get("userInfo").getVisibility(), "kept from the stored entry");

            when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(true);
            conversation().say("next round", memberContext());

            assertEquals(stored == Visibility.group, memory.getConversationProperties().containsKey("userInfo"), "stored as " + stored);
        }
    }

    @Test
    @DisplayName("somebody joins while a turn waits for a decision: the resumed turn gives up its user's own memories too")
    void resumedTurnReadsTheRosterAgain() throws Exception {
        when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(false);
        conversation().init(memberContext());
        commit();
        assertTrue(memory.getConversationProperties().containsKey("private_note"), "only the starter so far");

        // The turn pauses; a second person joins before it is decided.
        memory.setConversationState(ConversationState.AWAITING_HUMAN);
        memory.setHitlPausedWorkflowId("wf-1");
        memory.setHitlPausedAbsoluteTaskIndex(0);
        when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(true);
        var decision = new HitlDecision();
        decision.setVerdict(HitlDecision.HitlVerdict.APPROVED);
        conversation().resume(decision);

        assertFalse(memory.getConversationProperties().containsKey("private_note"));
        assertTrue(memory.getConversationProperties().containsKey("team_fact"));
        assertEquals(Boolean.TRUE, DiscussionAudience.markedShared(memory));
    }

    @Test
    @DisplayName("the note of contested memories keeps only the entries that stay")
    void contestedNoteFollowsTheMemoriesGivenUp() throws Exception {
        when(store.getVisibleEntries(eq("alice"), eq("agent-1"), anyList(), anyString(), anyInt()))
                .thenReturn(List.of(contested("private_note", Visibility.global, List.of()),
                        contested("team_fact", Visibility.group, List.of("group-1"))));
        when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(false);
        conversation().init(memberContext());
        commit();
        assertEquals(Set.of("private_note", "team_fact"),
                memory.getConversationProperties().get(Conversation.KEY_CONTESTED_MEMORIES).getValueObject().keySet(), "as init recalls them");

        when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(true);
        conversation().say("next round", memberContext());

        assertEquals(Set.of("team_fact"), memory.getConversationProperties().get(Conversation.KEY_CONTESTED_MEMORIES).getValueObject().keySet());
    }

    private static UserMemoryEntry contested(String key, Visibility visibility, List<String> groups) {
        return new UserMemoryEntry("id-" + key, "alice", key, "value", "fact", visibility, "agent-1", groups, "conv-0", true, 0, Instant.now(),
                Instant.now(), UserMemoryEntry.Assessment.CONTESTED, null);
    }

    @Test
    @DisplayName("a property that is the group's by the agent's default visibility stays when somebody else has joined")
    void propertySharedByDefaultVisibilityIsKept() throws Exception {
        var config = new AgentConfiguration.UserMemoryConfig();
        config.setDefaultVisibility("group");
        memory.setUserMemoryConfig(config);
        when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(false);
        conversation().init(memberContext());
        commit();
        // Set by an earlier turn without a visibility of its own: stored as the
        // group's.
        memory.getConversationProperties().put("agreed_date", new Property("agreed_date", "Friday", Scope.longTerm));
        var own = new Property("own_fact", "x", Scope.longTerm);
        own.setVisibility(Visibility.self);
        memory.getConversationProperties().put("own_fact", own);

        when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(true);
        conversation().say("next round", memberContext());

        assertTrue(memory.getConversationProperties().containsKey("agreed_date"));
        assertFalse(memory.getConversationProperties().containsKey("own_fact"));
    }

    /** The starter's own memory, set by the turn that pauses next. */
    private void pauseOwing(String key, String value) throws Exception {
        doAnswer(invocation -> {
            var own = new Property(key, value, Scope.longTerm);
            own.setVisibility(Visibility.self);
            memory.getConversationProperties().put(key, own);
            throw new ConversationPauseException("wf-1", 0, "approval");
        }).when(lifecycleManager).executeLifecycle(any(), any());
        conversation().say("I am vegan", memberContext());
        reset(lifecycleManager);
        assertEquals(ConversationState.AWAITING_HUMAN, memory.getConversationState());
    }

    private void resume() throws Exception {
        var decision = new HitlDecision();
        decision.setVerdict(HitlDecision.HitlVerdict.APPROVED);
        conversation().resume(decision);
    }

    private void startWithOnlyTheStarter() throws Exception {
        when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(false);
        conversation().init(memberContext());
        commit();
    }

    @Test
    @DisplayName("a memory a paused turn owes is written before somebody who joined reads on, and the shared turn does not see it")
    void owedMemoryIsWrittenBeforeTheTurnIsShared() throws Exception {
        startWithOnlyTheStarter();
        pauseOwing("diet", "vegan");
        assertEquals(Set.of("diet"), memory.getPendingLongTermWrites());
        when(store.upsertIfUnchanged(any(), any())).thenReturn(true);
        when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(true);

        resume();

        ArgumentCaptor<UserMemoryEntry> written = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(store).upsertIfUnchanged(written.capture(), isNull());
        assertEquals("diet", written.getValue().key());
        assertEquals("vegan", written.getValue().value());
        assertEquals(Visibility.self, written.getValue().visibility());
        assertEquals("alice", written.getValue().userId());
        assertFalse(memory.getConversationProperties().containsKey("diet"));
        assertEquals(Set.of("team_fact"), memory.getPendingLongTermWrites(), "after a pause the group's own entry is made up as before");
        commit();
        assertTrue(memory.getPendingLongTermWrites().isEmpty());
        verify(store, never()).upsert(any());
    }

    @Test
    @DisplayName("an owed memory does not replace a newer value of the store when somebody joins")
    void owedMemoryYieldsToANewerValue() throws Exception {
        startWithOnlyTheStarter();
        pauseOwing("diet", "vegan");
        var newer = Instant.now().plusSeconds(60);
        when(store.getAllEntries("alice")).thenReturn(List.of(new UserMemoryEntry("id-diet", "alice", "diet", "none", "fact", Visibility.self,
                "agent-1", List.of(), "conv-9", false, 0, newer, newer)));
        when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(true);

        resume();

        verify(store, never()).upsertIfUnchanged(any(), any());
        verify(propertiesHandler).countLongTermWrite("skipped_newer");
        assertFalse(memory.getConversationProperties().containsKey("diet"));
    }

    @Test
    @DisplayName("an owed memory that cannot be written when somebody joins is given up visibly")
    void owedMemoryThatCannotBeWrittenIsCounted() throws Exception {
        startWithOnlyTheStarter();
        pauseOwing("diet", "vegan");
        when(store.upsertIfUnchanged(any(), any())).thenThrow(new IllegalStateException("db"));
        when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(true);

        resume();

        verify(propertiesHandler).countLongTermWrite("dropped_shared_discussion");
        assertFalse(memory.getConversationProperties().containsKey("diet"), "the shared turn must not see it either way");
        assertFalse(memory.getPendingLongTermWrites().contains("diet"));
    }

    @Test
    @DisplayName("what a turn other people read sets for its user is not owed, whoever reads the next one")
    void aSharedTurnOwesNoPersonalMemory() throws Exception {
        when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(true);
        conversation().init(memberContext());
        commit();
        pauseOwing("diet", "somebody else's words");

        assertTrue(memory.getPendingLongTermWrites().isEmpty());
        resume();
        commit();
        verify(store, never()).upsertIfUnchanged(argThat(entry -> "diet".equals(entry.key())), any());
        verify(store, never()).upsert(any());
    }

    @Test
    @DisplayName("a conversation of the user's own that a shared discussion continues keeps owing what could not be written")
    void handedOverConversationKeepsWhatItOwes() throws Exception {
        conversation().init(new LinkedHashMap<>());
        commit();
        var own = new Property("diet", "vegan", Scope.longTerm);
        own.setVisibility(Visibility.self);
        memory.getConversationProperties().put("diet", own);
        memory.setPendingLongTermWrites(Set.of("diet"));
        when(store.upsertIfUnchanged(any(), any())).thenThrow(new IllegalStateException("db"));
        when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(true);

        conversation().say("next round", handOver());
        commit();

        assertEquals(Set.of("diet"), memory.getPendingLongTermWrites());
        assertTrue(memory.getConversationProperties().containsKey("diet"), "the user's own next turn writes it");
    }

    @Test
    @DisplayName("a conversation that gets no further turn writes what it owes, the group's memories too")
    void storeOwedMemoriesWithoutATurn() throws Exception {
        startWithOnlyTheStarter();
        pauseOwing("diet", "vegan");
        var date = new Property("agreed_date", "Friday", Scope.longTerm);
        date.setVisibility(Visibility.group);
        memory.getConversationProperties().put("agreed_date", date);
        memory.setPendingLongTermWrites(Set.of("diet", "agreed_date"));
        when(store.upsertIfUnchanged(any(), any())).thenReturn(true);

        assertTrue(conversation().storeOwedMemories());

        verify(store, times(2)).upsertIfUnchanged(any(), any());
        assertTrue(memory.getPendingLongTermWrites().isEmpty());
        assertFalse(conversation().storeOwedMemories(), "nothing is owed any more");
    }

    private boolean readableByTheDiscussion() {
        return DiscussionAudience.everyTurnSharedWith(ConversationMemoryUtilities.convertConversationMemory(memory), Set.of(DISCUSSION));
    }

    private static Map<String, Context> handOver() {
        Map<String, Context> context = new LinkedHashMap<>();
        DiscussionAudience.mark(context, DISCUSSION);
        return context;
    }

    @Test
    @DisplayName("a handed-over conversation shared from its start may be continued there; one started with only the starter may not")
    void onlySharedTurnsCountAsShared() throws Exception {
        when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(true);
        conversation().init(handOver());
        assertTrue(readableByTheDiscussion());

        memory = new ConversationMemory("aabbccddeeff112233445566", "agent-1", 1, "alice");
        when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(false);
        conversation().init(handOver());
        when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(true);
        conversation().say("more", handOver());
        assertFalse(readableByTheDiscussion(), "its first turn loaded the starter's own memories");
    }

    @Test
    @DisplayName("somebody joins between loading the memories and the first task: the turn does not count as shared")
    void joiningRightAfterTheMemoriesAreLoaded() throws Exception {
        when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(false, true);

        conversation().init(handOver());

        assertTrue(memory.getConversationProperties().containsKey("private_note"));
        assertEquals(Boolean.TRUE, DiscussionAudience.markedShared(memory), "what the turn is offered follows the latest reading");
        assertFalse(readableByTheDiscussion());
    }

    @Test
    @DisplayName("somebody joins while a turn waits for a decision: resumed as shared, it still does not count as shared from its start")
    void resumedTurnKeepsWhatItRecordedAtItsStart() throws Exception {
        when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(false);
        conversation().init(handOver());
        memory.setConversationState(ConversationState.AWAITING_HUMAN);
        memory.setHitlPausedWorkflowId("wf-1");
        memory.setHitlPausedAbsoluteTaskIndex(0);
        when(propertiesHandler.isSharedDiscussion(DISCUSSION)).thenReturn(true);
        var decision = new HitlDecision();
        decision.setVerdict(HitlDecision.HitlVerdict.APPROVED);

        conversation().resume(decision);

        assertEquals(Boolean.TRUE, DiscussionAudience.markedShared(memory));
        assertFalse(readableByTheDiscussion());
    }
}
