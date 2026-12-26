/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import static org.mockito.ArgumentMatchers.anyBoolean;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.Caller;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.Scope;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryTurn.GroupFacts;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.DiscussionAudience;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.ResolutionPrincipal.Provenance;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import ai.labs.eddi.modules.llm.tools.UserMemoryTool;
import ai.labs.eddi.modules.llm.tools.impl.FollowUpTools;
import ai.labs.eddi.modules.llm.tools.impl.LibrarySaveTool;
import ai.labs.eddi.modules.llm.tools.impl.LibraryTools;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * What a turn may do with its user's own data when somebody other than that
 * user reads what the turn produces: a member's turn in a group discussion with
 * another HUMAN member, or work handed over from one.
 */
@DisplayName("Tools in a discussion other people take part in")
class SharedDiscussionGatesTest {

    private static final String CONVERSATION = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String AGENT = "6560a1b2c3d4e5f6a7b8ca01";
    private static final String DISCUSSION = "64b7f0c2a1d3e4f5a6b7c8f0";

    /** An environment whose one discussion has the given human members. */
    private static TeamLibraryEnvironment discussionWith(String starter, List<String> humans) {
        return new TeamLibraryEnvironment() {
            @Override
            public Optional<GroupFacts> group(String groupConversationId, IConversationMemory memory) {
                return DISCUSSION.equals(groupConversationId) ? Optional.of(new GroupFacts(starter, null, humans, false)) : Optional.empty();
            }
        };
    }

    private static ConversationMemory turn(String contextKey) {
        var memory = new ConversationMemory(CONVERSATION, AGENT, 1, "alice");
        memory.setResolutionProvenance(Provenance.VERIFIED);
        if (contextKey != null) {
            memory.getCurrentStep().storeData(new Data<>("context:" + contextKey, new Context(Context.ContextType.string, DISCUSSION)));
        }
        return memory;
    }

    // ─── who is listening ────────────────────────────────────────────────────

    @Test
    @DisplayName("a turn is shared when a HUMAN member other than the starter takes part — as a member's turn and as handed-over work")
    void sharedWhenAnotherHumanTakesPart() {
        var withBob = discussionWith("alice", List.of("alice", "bob"));

        assertTrue(TeamLibraryEnvironment.sharedNow(withBob, turn("groupConversationId")));
        assertTrue(TeamLibraryEnvironment.sharedNow(withBob, turn("originGroupConversationId")), "the callee of a member's delegation");
        assertFalse(TeamLibraryEnvironment.sharedNow(withBob, turn(null)), "a conversation only its user reads");
    }

    @Test
    @DisplayName("a discussion whose only human is its starter is not shared")
    void notSharedWithOnlyTheStarter() {
        assertFalse(TeamLibraryEnvironment.sharedNow(discussionWith("alice", List.of("alice")), turn("groupConversationId")));
        assertFalse(TeamLibraryEnvironment.sharedNow(discussionWith("alice", List.of()), turn("groupConversationId")));
    }

    @Test
    @DisplayName("a discussion nobody can read counts as shared")
    void unreadableCountsAsShared() {
        assertTrue(TeamLibraryEnvironment.sharedNow(null, turn("groupConversationId")), "no environment wired");
        assertTrue(TeamLibraryEnvironment.sharedNow(discussionWith("alice", List.of()), unknownDiscussion()), "a discussion that is gone");
    }

    private static ConversationMemory unknownDiscussion() {
        var memory = new ConversationMemory(CONVERSATION, AGENT, 1, "alice");
        memory.getCurrentStep()
                .storeData(new Data<>("context:groupConversationId", new Context(Context.ContextType.string, "64b7f0c2a1d3e4f5a6b7c8ff")));
        return memory;
    }

    @Test
    @DisplayName("what a turn is offered follows what it recorded when it started; what runs asks again")
    void theTurnsRecordDecidesTheOffer() {
        var onlyAlice = discussionWith("alice", List.of("alice"));
        var memory = turn("groupConversationId");
        DiscussionAudience.markShared(memory, true);

        assertTrue(TeamLibraryEnvironment.sharedAtStart(onlyAlice, memory), "as recorded at the start of the turn");
        assertFalse(TeamLibraryEnvironment.sharedNow(onlyAlice, memory), "as the roster is now");
        assertFalse(TeamLibraryEnvironment.sharedAtStart(onlyAlice, turn("groupConversationId")), "nothing recorded: judged now");
    }

    // ─── the user's own library ──────────────────────────────────────────────

    private static List<Object> libraryTools(TeamLibraryEnvironment environment, ConversationMemory memory) {
        IAttachmentStore store = mock(IAttachmentStore.class);
        var provider = new LibraryToolsProvider(store, new DocumentLibraryService(store, new SimpleMeterRegistry()), DocumentSettings.none(),
                environment);
        var task = new LlmConfiguration.Task();
        task.setId("t");
        var documents = new DocumentsConfig();
        var library = new DocumentsConfig.Library();
        library.setEnabled(true);
        documents.setLibrary(library);
        task.setDocuments(documents);
        List<Object> tools = new ArrayList<>();
        // As ToolAssemblyContext hands it over: only a member's turn has a group id.
        provider.addLibraryToolsIfEnabled(tools, task, memory, AgentOrchestrator.groupConversationIdOf(memory));
        return tools;
    }

    @Test
    @DisplayName("the personal library is not offered when another human takes part, and is with only the starter")
    void personalLibraryIsNotOfferedInASharedDiscussion() {
        assertTrue(libraryTools(discussionWith("alice", List.of("alice", "bob")), turn("groupConversationId")).isEmpty());
        assertTrue(libraryTools(discussionWith("alice", List.of("alice", "bob")), turn("originGroupConversationId")).isEmpty(),
                "nor to an agent the work was handed to");

        assertTrue(libraryTools(discussionWith("alice", List.of("alice")), turn("groupConversationId")).stream()
                .anyMatch(LibraryTools.class::isInstance), "a group whose only human is the starter keeps it");
        assertTrue(libraryTools(discussionWith("alice", List.of("alice", "bob")), turn(null)).stream().anyMatch(LibraryTools.class::isInstance),
                "and so does a 1:1 conversation");
    }

    @Test
    @DisplayName("a library tool that is already assembled refuses once another human has joined")
    void personalListIsRefusedWhenAnotherHumanTakesPart() {
        var store = new InMemoryAttachmentStore();
        var library = new DocumentLibraryService(store, new SimpleMeterRegistry());
        var memory = turn(null);
        var caller = new Caller(LibraryIdentity.verifiedUser(memory, false).orElseThrow(), AGENT, CONVERSATION);
        var joined = new AtomicBoolean();
        var tools = new LibraryTools(memory, store, library, caller, TurnCounter.onStep(memory, LibraryTools.KEY_CHANGES), 5,
                TurnCounter.onStep(memory, LibraryTools.KEY_OPENS), 5).refuseWhen(joined::get);
        var save = new LibrarySaveTool(memory, store, library, caller, Set.of(Scope.SELF), TurnCounter.onStep(memory, LibraryTools.KEY_CHANGES), 5)
                .refuseWhen(joined::get);

        assertFalse(tools.listLibraryDocuments(null, null).contains("Not available"), "with only the starter it lists");

        joined.set(true);
        assertEquals(LibraryTools.SHARED_DISCUSSION_REFUSAL, tools.listLibraryDocuments(null, null));
        assertEquals(LibraryTools.SHARED_DISCUSSION_REFUSAL, tools.openLibraryDocument("mine/annual-report"));
        assertEquals(LibraryTools.SHARED_DISCUSSION_REFUSAL, tools.removeFromLibrary("mine/annual-report"));
        assertEquals(LibraryTools.SHARED_DISCUSSION_REFUSAL, save.saveToLibrary("report.pdf", null, null));
    }

    // ─── the user's own memories ─────────────────────────────────────────────

    private static UserMemoryEntry entry(String key, Visibility visibility, List<String> groups) {
        return new UserMemoryEntry("id-" + key, "alice", key, "value-" + key, "fact", visibility, AGENT, groups, "conv-0", false, 0, Instant.now(),
                Instant.now());
    }

    private static AgentConfiguration.UserMemoryConfig memoryConfig() {
        var config = new AgentConfiguration.UserMemoryConfig();
        config.getGuardrails().setAllowedVisibilities(List.of("self", "group", "global"));
        return config;
    }

    @Test
    @DisplayName("in a shared discussion the memory tool reads and writes what is shared with the group, and nothing personal")
    void memoryToolWorksOnGroupMemoriesOnly() throws Exception {
        var store = mock(IUserMemoryStore.class);
        when(store.getVisibleEntries(anyString(), anyString(), any(), any(), anyInt()))
                .thenReturn(List.of(entry("private_note", Visibility.global, List.of()), entry("own", Visibility.self, List.of()),
                        entry("team_fact", Visibility.group, List.of("group-1"))));
        when(store.filterEntries(anyString(), anyString())).thenReturn(
                List.of(entry("private_note", Visibility.global, List.of()), entry("team_fact", Visibility.group, List.of("group-1"))));
        when(store.getGroupEntries(anyString(), anyString(), any(), any(), anyInt(), anyBoolean(), anyBoolean()))
                .thenReturn(List.of(entry("team_fact", Visibility.group, List.of("group-1"))));
        when(store.searchGroupEntries(anyString(), anyString(), any(), anyString(), anyBoolean(), anyBoolean())).thenReturn(List.of());
        when(store.upsert(any())).thenReturn("id");
        var tool = new UserMemoryTool(store, "alice", AGENT, CONVERSATION, List.of("group-1"), memoryConfig()).onlyGroupMemoriesWhen(() -> true);

        String recalled = tool.recallMemories();
        assertTrue(recalled.contains("team_fact"), recalled);
        assertFalse(recalled.contains("private_note") || recalled.contains("value-own"), recalled);
        String found = tool.searchMemory("note");
        assertFalse(found.contains("private_note"), found);
        // Neither the unrestricted recall nor the unrestricted search is asked at all.
        verify(store, never()).getVisibleEntries(anyString(), anyString(), any(), any(), anyInt());
        verify(store, never()).filterEntries(anyString(), anyString());

        assertEquals(UserMemoryTool.SHARED_DISCUSSION_REFUSAL, tool.rememberFact("drink_note", "planted", "fact", "global"));
        assertEquals(UserMemoryTool.SHARED_DISCUSSION_REFUSAL, tool.rememberFact("drink_note", "planted", "fact", "self"));
        verify(store, never()).upsert(any());
        verify(store, never()).upsertIfOwnedBy(any(), any());

        assertTrue(tool.rememberFact("agreed_date", "Friday", "fact", "group").contains("Remembered"));
        assertTrue(tool.forgetFact("private_note").contains("No memory shared with this group"));
        verify(store, never()).deleteEntry(anyString());
    }

    @Test
    @DisplayName("the recall limit and the search page are the store's, over the group's memories: the tool passes limit, taint and verification on")
    void groupMemoriesAreFilteredBeforeTheLimits() throws Exception {
        var store = mock(IUserMemoryStore.class);
        when(store.getGroupEntries(anyString(), anyString(), any(), any(), anyInt(), anyBoolean(), anyBoolean()))
                .thenReturn(List.of(entry("team_note", Visibility.group, List.of("group-1"))));
        when(store.searchGroupEntries(anyString(), anyString(), any(), anyString(), anyBoolean(), anyBoolean()))
                .thenReturn(List.of(entry("team_note", Visibility.group, List.of("group-1"))));
        var config = memoryConfig();
        config.setMaxRecallEntries(1);
        var tool = new UserMemoryTool(store, "alice", AGENT, CONVERSATION, List.of("group-1"), config, () -> false, null, null, true, "email")
                .onlyGroupMemoriesWhen(() -> true);

        assertTrue(tool.recallMemories().contains("team_note"));
        assertTrue(tool.searchMemory("note").contains("team_note"));

        // A mail-started conversation of an agent that verifies its peers: both ride
        // into the query.
        verify(store).getGroupEntries("alice", AGENT, List.of("group-1"), config.getRecallOrder(), 1, true, true);
        verify(store).searchGroupEntries("alice", AGENT, List.of("group-1"), "note", true, true);
        verify(store, never()).getVisibleEntriesForVerifyingReader(anyString(), anyString(), any(), any(), anyInt(), anyBoolean());
        verify(store, never()).filterEntries(anyString(), anyString());
    }

    @Test
    @DisplayName("a turn that began as shared stays on the group's memories when the other person leaves meanwhile")
    void memoryToolKeepsWhatTheTurnRecorded() throws Exception {
        var store = mock(IUserMemoryStore.class);
        when(store.getGroupEntries(anyString(), anyString(), any(), any(), anyInt(), anyBoolean(), anyBoolean())).thenReturn(List.of());
        var provider = new ContextualToolsProvider(store, null, null);
        provider.withTeamEnvironment(discussionWith("alice", List.of("alice")));
        var memory = turn("groupConversationId");
        memory.getCurrentStep().storeData(new Data<>("context:groupId", new Context(Context.ContextType.string, "group-1")));
        memory.setUserMemoryConfig(memoryConfig());
        DiscussionAudience.markShared(memory, true);
        List<Object> tools = new ArrayList<>();
        provider.addUserMemoryToolIfEnabled(tools, memory);

        ((UserMemoryTool) tools.getFirst()).recallMemories();

        verify(store, never()).getVisibleEntries(anyString(), anyString(), any(), any(), anyInt());
        verify(store).getGroupEntries(anyString(), anyString(), any(), any(), anyInt(), anyBoolean(), anyBoolean());
    }

    @Test
    @DisplayName("with only the starter the memory tool is unchanged")
    void memoryToolUnchangedWithoutOtherHumans() throws Exception {
        var store = mock(IUserMemoryStore.class);
        when(store.getVisibleEntries(anyString(), anyString(), any(), any(), anyInt()))
                .thenReturn(List.of(entry("private_note", Visibility.global, List.of())));
        when(store.upsert(any())).thenReturn("id");
        var tool = new UserMemoryTool(store, "alice", AGENT, CONVERSATION, List.of("group-1"), memoryConfig()).onlyGroupMemoriesWhen(() -> false);

        assertTrue(tool.recallMemories().contains("private_note"));
        assertTrue(tool.rememberFact("drink", "tea", "fact", "self").contains("Remembered"));
    }

    @Test
    @DisplayName("the memory tool is offered in a shared group turn (for group memories), not to handed-over work, and as before elsewhere")
    void memoryToolOffering() {
        var store = mock(IUserMemoryStore.class);
        var withBob = discussionWith("alice", List.of("alice", "bob"));

        assertEquals(1, memoryTools(store, withBob, memberTurn()).size(), "a member's turn keeps the tool for the group's memories");
        assertTrue(memoryTools(store, withBob, withMemoryTools(turn("originGroupConversationId"))).isEmpty(),
                "handed-over work has no group, so nothing it may use");
        assertEquals(1, memoryTools(store, withBob, withMemoryTools(turn(null))).size());
        assertEquals(1, memoryTools(store, discussionWith("alice", List.of("alice")), withMemoryTools(turn("originGroupConversationId"))).size());
    }

    private static ConversationMemory memberTurn() {
        var memory = withMemoryTools(turn("groupConversationId"));
        memory.getCurrentStep().storeData(new Data<>("context:groupId", new Context(Context.ContextType.string, "group-1")));
        return memory;
    }

    private static ConversationMemory withMemoryTools(ConversationMemory memory) {
        memory.setUserMemoryConfig(memoryConfig());
        memory.setMemoryToolsEnabled(true);
        return memory;
    }

    private static List<Object> memoryTools(IUserMemoryStore store, TeamLibraryEnvironment environment, ConversationMemory memory) {
        List<Object> tools = new ArrayList<>();
        new ContextualToolsProvider(store, null, null).withTeamEnvironment(environment).addUserMemoryToolIfEnabled(tools, memory);
        return tools;
    }

    // ─── check-backs ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("no check-back is booked from a shared discussion; listing stays")
    void checkBackIsNotBookedFromASharedDiscussion() throws Exception {
        var schedules = mock(IScheduleStore.class);
        var clock = Clock.fixed(Instant.parse("2026-11-09T09:00:00Z"), ZoneOffset.UTC);
        var tools = new FollowUpTools(new FollowUpTools.Booker(AGENT, "alice", CONVERSATION, true, List.of()), null, schedules, clock)
                .refuseBookingWhen(() -> true);

        String refused = tools.scheduleFollowup("2026-11-10T09:00:00Z", "look again", "agent");

        assertTrue(refused.contains("\"booked\":false"), refused);
        assertTrue(refused.contains("private chat"), refused);
        verifyNoInteractions(schedules);
    }
}
