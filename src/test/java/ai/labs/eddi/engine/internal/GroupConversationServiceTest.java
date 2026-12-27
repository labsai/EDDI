/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.security.TurnOriginTestSupport;
import ai.labs.eddi.configs.agents.AgentSigningService;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.IGroupConversationStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionPhase;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionStyle;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.PhaseType;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.GroupConversationState;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntry;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntryType;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupAttachmentRejectedException;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDepthExceededException;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionException;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionEventListener;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.lifecycle.model.ControlSignal;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.internal.groups.MemberTurnExecutor;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.lang.reflect.Method;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Comprehensive unit tests for {@link GroupConversationService}. Tests public
 * API methods directly and private helper methods via reflection.
 *
 * @author tests
 */
class GroupConversationServiceTest {

    @Mock
    private IAgentGroupStore groupStore;
    @Mock
    private IGroupConversationStore conversationStore;
    @Mock
    private IConversationService conversationService;
    @Mock
    private IAgentFactory agentFactory;
    @Mock
    private ITemplatingEngine templatingEngine;
    @Mock
    private IJsonSerialization jsonSerialization;
    @Mock
    private AgentSigningService agentSigningService;
    @Mock
    private IAgentStore agentStore;

    private GroupConversationService service;
    /** Real registry (not a mock) so the new operation counters can be asserted. */
    private SimpleMeterRegistry meterRegistry;

    private static final int MAX_DEPTH = 3;
    private static final String DEFAULT_TENANT = "default";

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        meterRegistry = new SimpleMeterRegistry();
        service = new GroupConversationService(
                groupStore, conversationStore, conversationService,
                agentFactory, templatingEngine, jsonSerialization,
                meterRegistry, agentSigningService, agentStore,
                mock(IScheduleStore.class), null, new CallerIdentityContext(null, null), DEFAULT_TENANT, MAX_DEPTH);
    }

    // =================================================================
    // attachment materialize / grant / inject — moved to
    // ai.labs.eddi.engine.internal.groups.GroupAttachmentBinderTest
    // (Wave R, R1 step 1: logic extracted to GroupAttachmentBinder)
    // =================================================================

    @Test
    void materializeAttachments_quotaExceeded_failsTheNewDiscussionAndRejects() throws Exception {
        var store = mock(IAttachmentStore.class);
        service.attachmentStore = store;
        when(store.store(any(), any(), any(), any(), any(), any()))
                .thenThrow(new IAttachmentStore.AttachmentQuotaExceededException(
                        IAttachmentStore.AttachmentQuotaExceededException.SCOPE_USER, "500 files"));
        var gc = new GroupConversation();
        gc.setId("gc-1");
        gc.setUserId("alice");
        gc.setState(GroupConversationState.IN_PROGRESS);
        var inline = new Attachment();
        inline.setMimeType("image/png");
        inline.setFileName("a.png");
        inline.setBase64Data(Base64.getEncoder().encodeToString("png".getBytes()));

        var thrown = assertThrows(GroupAttachmentRejectedException.class,
                () -> service.materializeAttachments(gc, List.of(inline), null));

        assertEquals("user", thrown.getScope());
        // The discussion was created but will never run: it must not be left
        // IN_PROGRESS for crash recovery to find.
        assertEquals(GroupConversationState.FAILED, gc.getState());
        verify(conversationStore).updateIfState(gc, GroupConversationState.IN_PROGRESS);
    }

    // =================================================================
    // discuss() tests
    // =================================================================

    @Nested
    class DiscussTests {

        @Test
        void discuss_nullGroupId_throwsIllegalArgumentException() {
            assertThrows(IllegalArgumentException.class,
                    () -> service.discuss(null, "question", "user1", 0));
        }

        @Test
        void discuss_depthExceedsMaxDepth_throwsGroupDepthExceededException() {
            assertThrows(GroupDepthExceededException.class,
                    () -> service.discuss("group1", "question", "user1", MAX_DEPTH + 1));
        }

        @Test
        void discuss_getCurrentResourceIdReturnsNull_throwsResourceNotFoundException() throws Exception {
            doReturn(null).when(groupStore).getCurrentResourceId("group1");

            assertThrows(IResourceStore.ResourceNotFoundException.class,
                    () -> service.discuss("group1", "question", "user1", 0));
        }

        @Test
        void discuss_configIsNull_throwsResourceNotFoundException() throws Exception {
            var resourceId = mock(IResourceStore.IResourceId.class);
            doReturn(1).when(resourceId).getVersion();
            doReturn(resourceId).when(groupStore).getCurrentResourceId("group1");
            doReturn(null).when(groupStore).read("group1", 1);

            assertThrows(IResourceStore.ResourceNotFoundException.class,
                    () -> service.discuss("group1", "question", "user1", 0));
        }

        @Test
        void discuss_noPhases_throwsException() throws Exception {
            var resourceId = mock(IResourceStore.IResourceId.class);
            doReturn(1).when(resourceId).getVersion();
            doReturn(resourceId).when(groupStore).getCurrentResourceId("group1");

            var config = new AgentGroupConfiguration();
            // Empty phases list — code will fail before reaching discussion logic
            config.setPhases(List.of());
            doReturn(config).when(groupStore).read("group1", 1);

            // Empty phases causes NPE or GroupDiscussionException depending on code path
            assertThrows(Exception.class,
                    () -> service.discuss("group1", "question", "user1", 0));
        }
    }

    // =================================================================
    // startAndDiscussAsync() tests
    // =================================================================

    @Nested
    class StartAndDiscussAsyncTests {

        @Test
        void startAndDiscussAsync_nullGroupId_throwsIllegalArgumentException() {
            assertThrows(IllegalArgumentException.class,
                    () -> service.startAndDiscussAsync(null, "question", "user1", null));
        }

        @Test
        void startAndDiscussAsync_groupNotFound_throwsResourceNotFoundException() throws Exception {
            doReturn(null).when(groupStore).getCurrentResourceId("group1");

            assertThrows(IResourceStore.ResourceNotFoundException.class,
                    () -> service.startAndDiscussAsync("group1", "question", "user1", null));
        }
    }

    // =================================================================
    // readGroupConversation() test
    // =================================================================

    @Nested
    class ReadGroupConversationTests {

        @Test
        void readGroupConversation_delegatesToStore() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            doReturn(gc).when(conversationStore).read("gc-1");

            GroupConversation result = service.readGroupConversation("gc-1");

            assertSame(gc, result);
            verify(conversationStore).read("gc-1");
        }
    }

    // =================================================================
    // deleteGroupConversation() tests
    // =================================================================

    @Nested
    class DeleteGroupConversationTests {

        @Test
        void deleteGroupConversation_endsMemberConversationsAndDeletes() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setMemberConversationIds(new LinkedHashMap<>(Map.of(
                    "agent1", "conv1",
                    "agent2", "conv2")));
            doReturn(gc).when(conversationStore).read("gc-1");

            service.deleteGroupConversation("gc-1");

            verify(conversationService).endConversation("conv1");
            verify(conversationService).endConversation("conv2");
            verify(conversationStore).delete("gc-1");
        }

        @Test
        void deleteGroupConversation_handlesNotFoundGracefully() throws Exception {
            doThrow(new IResourceStore.ResourceNotFoundException("not found"))
                    .when(conversationStore).read("gc-missing");

            // Should not throw
            assertDoesNotThrow(() -> service.deleteGroupConversation("gc-missing"));
        }

        @Test
        void deleteGroupConversation_endConversationFailureDoesNotPreventDeletion() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setMemberConversationIds(new LinkedHashMap<>(Map.of(
                    "agent1", "conv1")));
            doReturn(gc).when(conversationStore).read("gc-1");
            doThrow(new RuntimeException("end failed")).when(conversationService).endConversation("conv1");

            // Should still delete from store despite endConversation failure
            assertDoesNotThrow(() -> service.deleteGroupConversation("gc-1"));
            verify(conversationStore).delete("gc-1");
        }
    }

    // =================================================================
    // listGroupConversations() test
    // =================================================================

    @Nested
    class ListGroupConversationsTests {

        @Test
        void listGroupConversations_delegatesToStore() throws Exception {
            var list = List.of(new GroupConversation(), new GroupConversation());
            doReturn(list).when(conversationStore).listByGroupId("group1", 0, 10);

            List<GroupConversation> result = service.listGroupConversations("group1", 0, 10);

            assertSame(list, result);
            verify(conversationStore).listByGroupId("group1", 0, 10);
        }
    }

    // =================================================================
    // resolveParticipants (private) — tested via reflection
    // =================================================================

    @Nested
    class ResolveParticipantsTests {

        private Method resolveParticipantsMethod;

        @BeforeEach
        void setUp() throws Exception {
            resolveParticipantsMethod = GroupConversationService.class.getDeclaredMethod(
                    "resolveParticipants", DiscussionPhase.class, List.class, String.class);
            resolveParticipantsMethod.setAccessible(true);
        }

        @SuppressWarnings("unchecked")
        private List<GroupMember> invoke(DiscussionPhase phase, List<GroupMember> members, String moderatorId)
                throws Exception {
            return (List<GroupMember>) resolveParticipantsMethod.invoke(service, phase, members, moderatorId);
        }

        @Test
        void moderator_withValidModerator_returnsSingleModeratorMember() throws Exception {
            var phase = new DiscussionPhase("Synth", PhaseType.SYNTHESIS, "MODERATOR",
                    AgentGroupConfiguration.TurnOrder.SEQUENTIAL, AgentGroupConfiguration.ContextScope.FULL,
                    false, null, 1);
            var members = List.of(
                    new GroupMember("a1", "Alice", 1, "MEMBER"),
                    new GroupMember("a2", "Bob", 2, "MEMBER"));

            List<GroupMember> result = invoke(phase, members, "mod-agent");

            assertEquals(1, result.size());
            assertEquals("mod-agent", result.get(0).agentId());
            assertEquals("Moderator", result.get(0).displayName());
        }

        @Test
        void moderator_whoIsAHumanMember_keepsHumanTypeAndName() throws Exception {
            var phase = new DiscussionPhase("Synth", PhaseType.SYNTHESIS, "MODERATOR",
                    AgentGroupConfiguration.TurnOrder.SEQUENTIAL, AgentGroupConfiguration.ContextScope.FULL,
                    false, null, 1);
            var members = List.of(
                    new GroupMember("a1", "Alice", 1, "MEMBER"),
                    new GroupMember("h-1", "Hannah", 2, null, AgentGroupConfiguration.MemberType.HUMAN));

            List<GroupMember> result = invoke(phase, members, "h-1");

            assertEquals(1, result.size());
            assertEquals("h-1", result.get(0).agentId());
            // I6: the 4-arg ctor synthesized a fresh AGENT-typed moderator, silently
            // demoting a HUMAN — their synthesis turn then went to a (nonexistent)
            // LLM agent instead of pausing for their input.
            assertEquals(AgentGroupConfiguration.MemberType.HUMAN, result.get(0).memberType());
            assertEquals("Hannah", result.get(0).displayName());
        }

        @Test
        void moderator_withNullModerator_picksOneDeterministicSynthesizer() throws Exception {
            var phase = new DiscussionPhase("Synth", PhaseType.SYNTHESIS, "MODERATOR",
                    AgentGroupConfiguration.TurnOrder.SEQUENTIAL, AgentGroupConfiguration.ContextScope.FULL,
                    false, null, 1);
            var members = List.of(
                    new GroupMember("a1", "Alice", 1, "MEMBER"),
                    new GroupMember("a2", "Bob", 2, "MEMBER"));

            List<GroupMember> result = invoke(phase, members, null);

            // I3(a): used to return both members. executeDiscussion takes the LAST
            // SYNTHESIS entry as the answer, so "everyone synthesizes" meant the
            // conclusion was whatever the last speaker happened to say.
            assertEquals(1, result.size());
            assertEquals("a1", result.get(0).agentId(), "lowest speakingOrder synthesizes");
        }

        @Test
        void moderator_withBlankModerator_picksOneDeterministicSynthesizer() throws Exception {
            var phase = new DiscussionPhase("Synth", PhaseType.SYNTHESIS, "MODERATOR",
                    AgentGroupConfiguration.TurnOrder.SEQUENTIAL, AgentGroupConfiguration.ContextScope.FULL,
                    false, null, 1);
            var members = List.of(
                    new GroupMember("a1", "Alice", 1, "MEMBER"));

            List<GroupMember> result = invoke(phase, members, "   ");

            assertEquals(1, result.size());
            assertEquals("a1", result.get(0).agentId());
        }

        @Test
        void role_filtersMatchingMembers() throws Exception {
            var phase = new DiscussionPhase("Challenge", PhaseType.CHALLENGE, "ROLE:DEVIL",
                    AgentGroupConfiguration.TurnOrder.SEQUENTIAL, AgentGroupConfiguration.ContextScope.FULL,
                    false, null, 1);
            var members = List.of(
                    new GroupMember("a1", "Alice", 1, "DEVIL"),
                    new GroupMember("a2", "Bob", 2, "MEMBER"),
                    new GroupMember("a3", "Charlie", 3, "DEVIL"));

            List<GroupMember> result = invoke(phase, members, null);

            assertEquals(2, result.size());
            assertEquals("a1", result.get(0).agentId());
            assertEquals("a3", result.get(1).agentId());
        }

        @Test
        void role_noMatchingRole_fallsBackToAll() throws Exception {
            var phase = new DiscussionPhase("Phase", PhaseType.OPINION, "ROLE:NONEXISTENT",
                    AgentGroupConfiguration.TurnOrder.SEQUENTIAL, AgentGroupConfiguration.ContextScope.FULL,
                    false, null, 1);
            var members = List.of(
                    new GroupMember("a1", "Alice", 1, "MEMBER"));

            List<GroupMember> result = invoke(phase, members, null);

            assertEquals(1, result.size());
        }

        @Test
        void all_sortsBySpeakingOrder() throws Exception {
            var phase = new DiscussionPhase("Opinion", PhaseType.OPINION, "ALL",
                    AgentGroupConfiguration.TurnOrder.SEQUENTIAL, AgentGroupConfiguration.ContextScope.FULL,
                    false, null, 1);
            var members = List.of(
                    new GroupMember("a3", "Charlie", 3, null),
                    new GroupMember("a1", "Alice", 1, null),
                    new GroupMember("a2", "Bob", 2, null));

            List<GroupMember> result = invoke(phase, members, null);

            assertEquals("a1", result.get(0).agentId());
            assertEquals("a2", result.get(1).agentId());
            assertEquals("a3", result.get(2).agentId());
        }

        @Test
        void all_nullSpeakingOrderSortsLast() throws Exception {
            var phase = new DiscussionPhase("Opinion", PhaseType.OPINION);
            var members = List.of(
                    new GroupMember("a2", "Bob", null, null),
                    new GroupMember("a1", "Alice", 1, null));

            List<GroupMember> result = invoke(phase, members, null);

            assertEquals("a1", result.get(0).agentId());
            assertEquals("a2", result.get(1).agentId());
        }

        @Test
        void nullParticipants_defaultsToAll() throws Exception {
            var phase = new DiscussionPhase("Opinion", PhaseType.OPINION, null,
                    AgentGroupConfiguration.TurnOrder.SEQUENTIAL, AgentGroupConfiguration.ContextScope.FULL,
                    false, null, 1);
            var members = List.of(
                    new GroupMember("a1", "Alice", 1, null));

            List<GroupMember> result = invoke(phase, members, null);

            assertEquals(1, result.size());
            assertEquals("a1", result.get(0).agentId());
        }
    }

    // =================================================================
    // mapPhaseToEntryType (private) — tested via reflection
    // =================================================================

    @Nested
    class MapPhaseToEntryTypeTests {

        private Method mapPhaseToEntryTypeMethod;

        @BeforeEach
        void setUp() throws Exception {
            mapPhaseToEntryTypeMethod = GroupConversationService.class.getDeclaredMethod(
                    "mapPhaseToEntryType", PhaseType.class);
            mapPhaseToEntryTypeMethod.setAccessible(true);
        }

        private TranscriptEntryType invoke(PhaseType type) throws Exception {
            return (TranscriptEntryType) mapPhaseToEntryTypeMethod.invoke(service, type);
        }

        @Test
        void opinion_mapsToOpinion() throws Exception {
            assertEquals(TranscriptEntryType.OPINION, invoke(PhaseType.OPINION));
        }

        @Test
        void critique_mapsToCritique() throws Exception {
            assertEquals(TranscriptEntryType.CRITIQUE, invoke(PhaseType.CRITIQUE));
        }

        @Test
        void revision_mapsToRevision() throws Exception {
            assertEquals(TranscriptEntryType.REVISION, invoke(PhaseType.REVISION));
        }

        @Test
        void challenge_mapsToChallenge() throws Exception {
            assertEquals(TranscriptEntryType.CHALLENGE, invoke(PhaseType.CHALLENGE));
        }

        @Test
        void defense_mapsToDefense() throws Exception {
            assertEquals(TranscriptEntryType.DEFENSE, invoke(PhaseType.DEFENSE));
        }

        @Test
        void argue_mapsToArgument() throws Exception {
            assertEquals(TranscriptEntryType.ARGUMENT, invoke(PhaseType.ARGUE));
        }

        @Test
        void rebuttal_mapsToRebuttal() throws Exception {
            assertEquals(TranscriptEntryType.REBUTTAL, invoke(PhaseType.REBUTTAL));
        }

        @Test
        void synthesis_mapsToSynthesis() throws Exception {
            assertEquals(TranscriptEntryType.SYNTHESIS, invoke(PhaseType.SYNTHESIS));
        }
    }

    // =================================================================
    // errorEntry (private) — tested via reflection
    // =================================================================

    @Nested
    class ErrorEntryTests {

        private Method errorEntryMethod;

        @BeforeEach
        void setUp() throws Exception {
            errorEntryMethod = GroupConversationService.class.getDeclaredMethod(
                    "errorEntry", GroupMember.class, int.class, DiscussionPhase.class, String.class);
            errorEntryMethod.setAccessible(true);
        }

        private TranscriptEntry invoke(GroupMember member, int phaseIdx, DiscussionPhase phase, String message)
                throws Exception {
            return (TranscriptEntry) errorEntryMethod.invoke(service, member, phaseIdx, phase, message);
        }

        @Test
        void nullMember_usesUnknownDefaults() throws Exception {
            var phase = new DiscussionPhase("TestPhase", PhaseType.OPINION);

            TranscriptEntry entry = invoke(null, 0, phase, "some error");

            assertEquals("unknown", entry.speakerAgentId());
            assertEquals("Unknown", entry.speakerDisplayName());
            assertNull(entry.content());
            assertEquals(TranscriptEntryType.ERROR, entry.type());
            assertEquals(MemberTurnExecutor.REASON_EXECUTION_FAILED, entry.errorReason()); // K9: the message is logged, not stored
            assertEquals(0, entry.phaseIndex());
            assertEquals("TestPhase", entry.phaseName());
        }

        @Test
        void validMember_usesAgentIdAndDisplayName() throws Exception {
            var member = new GroupMember("agent-x", "Agent X", 1, "MEMBER");
            var phase = new DiscussionPhase("Phase1", PhaseType.CRITIQUE);

            TranscriptEntry entry = invoke(member, 2, phase, "timeout occurred");

            assertEquals("agent-x", entry.speakerAgentId());
            assertEquals("Agent X", entry.speakerDisplayName());
            assertNull(entry.content());
            assertEquals(TranscriptEntryType.ERROR, entry.type());
            assertEquals(MemberTurnExecutor.REASON_EXECUTION_FAILED, entry.errorReason());
            assertEquals(2, entry.phaseIndex());
        }
    }

    // =================================================================
    // extractResponse (private) — tested via reflection
    // =================================================================

    @Nested
    class ExtractResponseTests {

        private Method extractResponseMethod;

        @BeforeEach
        void setUp() throws Exception {
            extractResponseMethod = GroupConversationService.class.getDeclaredMethod(
                    "extractResponse", SimpleConversationMemorySnapshot.class);
            extractResponseMethod.setAccessible(true);
        }

        private String invoke(SimpleConversationMemorySnapshot snapshot) throws Exception {
            return (String) extractResponseMethod.invoke(service, snapshot);
        }

        @Test
        void nullSnapshot_returnsEmptyString() throws Exception {
            assertEquals("", invoke(null));
        }

        @Test
        void emptyOutputs_returnsEmptyString() throws Exception {
            var snapshot = new SimpleConversationMemorySnapshot();
            snapshot.setConversationOutputs(new LinkedList<>());

            assertEquals("", invoke(snapshot));
        }

        @Test
        void nullLastOutput_returnsEmptyString() throws Exception {
            var snapshot = new SimpleConversationMemorySnapshot();
            var outputs = new LinkedList<ConversationOutput>();
            outputs.add(null);
            snapshot.setConversationOutputs(outputs);

            assertEquals("", invoke(snapshot));
        }

        @Test
        void nestedOutputArrayWithStrings_concatenatesWithNewlines() throws Exception {
            var snapshot = new SimpleConversationMemorySnapshot();
            var output = new ConversationOutput();
            output.put("output", List.of("Hello", "World"));
            snapshot.setConversationOutputs(new LinkedList<>(List.of(output)));

            assertEquals("Hello\nWorld", invoke(snapshot));
        }

        @Test
        void nestedOutputArrayWithMapItems_extractsTextKey() throws Exception {
            var snapshot = new SimpleConversationMemorySnapshot();
            var output = new ConversationOutput();
            output.put("output", List.of(Map.of("text", "from map")));
            snapshot.setConversationOutputs(new LinkedList<>(List.of(output)));

            assertEquals("from map", invoke(snapshot));
        }

        @Test
        void flatOutputTextKeys_extractsValues() throws Exception {
            var snapshot = new SimpleConversationMemorySnapshot();
            var output = new ConversationOutput();
            // No "output" key — use flat keys
            output.put("output:text:greeting", "Hi there");
            snapshot.setConversationOutputs(new LinkedList<>(List.of(output)));

            assertEquals("Hi there", invoke(snapshot));
        }

        @Test
        void flatOutputTextKeys_withListValue() throws Exception {
            var snapshot = new SimpleConversationMemorySnapshot();
            var output = new ConversationOutput();
            output.put("output:text:items", List.of("item1", "item2"));
            snapshot.setConversationOutputs(new LinkedList<>(List.of(output)));

            assertEquals("item1\nitem2", invoke(snapshot));
        }

        @Test
        void flatOutputTextKeys_withMapValue() throws Exception {
            var snapshot = new SimpleConversationMemorySnapshot();
            var output = new ConversationOutput();
            output.put("output:text:single", Map.of("text", "mapped-value"));
            snapshot.setConversationOutputs(new LinkedList<>(List.of(output)));

            assertEquals("mapped-value", invoke(snapshot));
        }

        @Test
        void noOutputKeys_returnsEmptyString() throws Exception {
            var snapshot = new SimpleConversationMemorySnapshot();
            var output = new ConversationOutput();
            // Only pipeline metadata keys — no "output" or "reply" keys
            output.put("actions", List.of("action1"));
            output.put("input", "some input");
            snapshot.setConversationOutputs(new LinkedList<>(List.of(output)));

            // ConversationOutputExtractor returns null for metadata-only;
            // GCS wrapper converts null → "" for backward compat
            assertEquals("", invoke(snapshot));
        }

        @Test
        void hasOutputKeyButNoTexts_returnsEmpty() throws Exception {
            var snapshot = new SimpleConversationMemorySnapshot();
            var output = new ConversationOutput();
            // Has keys that don't match any extraction format
            output.put("outputUnknown", "value");
            output.put("output-status", "done");
            snapshot.setConversationOutputs(new LinkedList<>(List.of(output)));

            // ConversationOutputExtractor returns null (no recognizable text),
            // GCS wrapper converts null → "" for backward compat.
            assertEquals("", invoke(snapshot),
                    "Unrecognized output keys should produce empty string, not a toString() dump");
        }

        @Test
        void multipleOutputs_usesLastOutput() throws Exception {
            var snapshot = new SimpleConversationMemorySnapshot();
            var first = new ConversationOutput();
            first.put("output", List.of("first response"));
            var second = new ConversationOutput();
            second.put("output", List.of("second response"));
            snapshot.setConversationOutputs(new LinkedList<>(List.of(first, second)));

            assertEquals("second response", invoke(snapshot));
        }
    }

    // =================================================================
    // buildPlainTextFallback (private) — tested via reflection
    // =================================================================

    @Nested
    class BuildPlainTextFallbackTests {

        private Method buildPlainTextFallbackMethod;

        @BeforeEach
        void setUp() throws Exception {
            buildPlainTextFallbackMethod = GroupConversationService.class.getDeclaredMethod(
                    "buildPlainTextFallback", DiscussionPhase.class, GroupMember.class,
                    String.class, List.class);
            buildPlainTextFallbackMethod.setAccessible(true);
        }

        @Test
        void buildPlainTextFallback_containsPhaseNameQuestionAndSpeaker() throws Exception {
            var phase = new DiscussionPhase("Initial Opinions", PhaseType.OPINION);
            var speaker = new GroupMember("a1", "Alice", 1, "MEMBER");
            var transcript = new ArrayList<TranscriptEntry>();

            String result = (String) buildPlainTextFallbackMethod.invoke(
                    service, phase, speaker, "What is AI?", transcript);

            assertTrue(result.contains("Initial Opinions"));
            assertTrue(result.contains("What is AI?"));
            assertTrue(result.contains("Alice"));
            assertTrue(result.contains("please contribute"));
        }
    }

    // =================================================================
    // failConversation (private) — tested via reflection
    // =================================================================

    @Nested
    class FailConversationTests {

        private Method failConversationMethod;

        @BeforeEach
        void setUp() throws Exception {
            failConversationMethod = GroupConversationService.class.getDeclaredMethod(
                    "failConversation", GroupConversation.class);
            failConversationMethod.setAccessible(true);
        }

        @Test
        void failConversation_setsStateToFailed() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setState(GroupConversationState.IN_PROGRESS);

            failConversationMethod.invoke(service, gc);

            assertEquals(GroupConversationState.FAILED, gc.getState());
            assertNotNull(gc.getLastModified());
            // Conditional write (CAS on the running state) — an unconditional update() is
            // an upsert and would resurrect a conversation another pod deleted, or
            // overwrite a terminal CANCELLED with FAILED.
            verify(conversationStore).updateIfState(gc, GroupConversationState.IN_PROGRESS);
            verify(conversationStore, never()).update(gc);
        }

        @Test
        void failConversation_handlesUpdateException() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setState(GroupConversationState.IN_PROGRESS);
            doThrow(new IResourceStore.ResourceStoreException("DB error"))
                    .when(conversationStore).updateIfState(gc, GroupConversationState.IN_PROGRESS);

            // Should not throw — logs warning instead
            assertDoesNotThrow(() -> failConversationMethod.invoke(service, gc));

            assertEquals(GroupConversationState.FAILED, gc.getState());
        }

        @Test
        void failConversation_countsTheFailureEvenWhenTheCasIsLost() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setState(GroupConversationState.IN_PROGRESS);
            var persisted = new GroupConversation();
            persisted.setId("gc-1");
            persisted.setState(GroupConversationState.CANCELLED);
            when(conversationStore.read("gc-1")).thenReturn(persisted);

            failConversationMethod.invoke(service, gc);

            // The metric must record the failure itself, not the outcome of the race —
            // otherwise a lost CAS hides the failure from operators entirely.
            assertEquals(1.0, meterRegistry.counter("eddi_group_discussion_failure_count").count());
        }

        @Test
        void failConversation_casesOnThePersistedState_notTheStaleInMemoryOne() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            // executeDiscussion flips the conversation to SYNTHESIZING in memory BEFORE the
            // synthesis phase runs, and only persists it afterwards. A CAS on the in-memory
            // value would therefore expect SYNTHESIZING while the document still says
            // IN_PROGRESS — it would lose, skip the write, and strand the conversation
            // IN_PROGRESS forever.
            gc.setState(GroupConversationState.SYNTHESIZING);
            var persisted = new GroupConversation();
            persisted.setId("gc-1");
            persisted.setState(GroupConversationState.IN_PROGRESS);
            when(conversationStore.read("gc-1")).thenReturn(persisted);

            failConversationMethod.invoke(service, gc);

            assertEquals(GroupConversationState.FAILED, gc.getState());
            verify(conversationStore).updateIfState(gc, GroupConversationState.IN_PROGRESS);
        }

        @Test
        void failConversation_alreadyTerminalInStore_writesNothing() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setState(GroupConversationState.IN_PROGRESS);
            var persisted = new GroupConversation();
            persisted.setId("gc-1");
            persisted.setState(GroupConversationState.CANCELLED); // another pod cancelled it
            when(conversationStore.read("gc-1")).thenReturn(persisted);

            failConversationMethod.invoke(service, gc);

            // Neither a conditional nor an unconditional write — the terminal state stands.
            verify(conversationStore, never()).updateIfState(any(), any());
            verify(conversationStore, never()).update(any());
        }

        @Test
        void failConversation_doesNotResurrectATerminalOrDeletedConversation() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setState(GroupConversationState.IN_PROGRESS);
            // Another pod already cancelled (or deleted) it — the CAS must lose.
            doThrow(new IResourceStore.ResourceModifiedException("cancelled elsewhere"))
                    .when(conversationStore).updateIfState(gc, GroupConversationState.IN_PROGRESS);

            assertDoesNotThrow(() -> failConversationMethod.invoke(service, gc));

            // Crucially: no unconditional write — update() upserts and would re-create a
            // deleted document / clobber the terminal state.
            verify(conversationStore, never()).update(any());
        }
    }

    // =================================================================
    // Post-discussion operations: follow-up / continue / close
    // =================================================================

    /** Reflectively access the private per-conversation concurrency guard set. */
    @SuppressWarnings("unchecked")
    private Set<String> operationsInProgress() throws Exception {
        var field = GroupConversationService.class.getDeclaredField("operationsInProgress");
        field.setAccessible(true);
        return (Set<String>) field.get(service);
    }

    @Nested
    class FollowUpWithMemberTests {

        private GroupConversation completedGc() {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setGroupId("group-1");
            gc.setState(GroupConversationState.COMPLETED);
            gc.setMemberConversationIds(new LinkedHashMap<>(Map.of("agentA", "convA")));
            gc.addMemberDisplayName("agentA", "Alice");
            return gc;
        }

        /**
         * The follow-up ceiling lookup reads the group config; these tests are about
         * the turn.
         */
        private void givenGroupConfigReadable() throws Exception {
            var resourceId = mock(IResourceStore.IResourceId.class);
            doReturn(1).when(resourceId).getVersion();
            doReturn(resourceId).when(groupStore).getCurrentResourceId(any());
            doReturn(new AgentGroupConfiguration()).when(groupStore).read(any(), any());
        }

        @Test
        void followUp_resolvesDisplayName_callsCorrectAgentAndRecordsTranscript() throws Exception {
            givenGroupConfigReadable();
            var gc = completedGc();
            when(conversationStore.read("gc-1")).thenReturn(gc);
            when(conversationStore.compareAndSetState("gc-1",
                    GroupConversationState.COMPLETED, GroupConversationState.IN_PROGRESS)).thenReturn(true);

            var snapshot = new SimpleConversationMemorySnapshot();
            var output = new ConversationOutput();
            output.put("output", List.of("Sure, here is the answer"));
            snapshot.setConversationOutputs(new LinkedList<>(List.of(output)));
            doAnswer(inv -> {
                IConversationService.ConversationResponseHandler handler = inv.getArgument(8);
                handler.onComplete(snapshot);
                return null;
            }).when(conversationService).say(any(), eq("agentA"), eq("convA"),
                    any(), any(), any(), any(), anyBoolean(), any());

            // Address the member by display name (case-insensitive) rather than agent id
            GroupConversation result = service.followUpWithMember("gc-1", "alice", "What now?");

            verify(conversationService).say(any(), eq("agentA"), eq("convA"),
                    any(), any(), any(), any(), anyBoolean(), any());
            assertEquals(GroupConversationState.COMPLETED, result.getState());
            var transcript = result.getTranscript();
            assertEquals(2, transcript.size());
            assertEquals(TranscriptEntryType.FOLLOW_UP, transcript.get(0).type());
            assertEquals("What now?", transcript.get(0).content());
            assertEquals("agentA", transcript.get(1).speakerAgentId());
            assertEquals("Sure, here is the answer", transcript.get(1).content());
            // Success path now writes atomically (CAS on IN_PROGRESS) so a racing cancel
            // cannot be clobbered — see followUpWithMember.
            verify(conversationStore).updateIfState(gc, GroupConversationState.IN_PROGRESS);
            // New feature => must be observable (AGENTS.md).
            assertEquals(1.0, meterRegistry.counter("eddi_group_followup_count").count());
        }

        /**
         * Email plan v3 §5.3: MCP {@code followup_with_member} (or its REST endpoint)
         * from a tainted turn taints the discussion, persisted with the follow-up, and
         * the member turn it runs — whose conversation an untainted round started.
         */
        @Test
        void followUp_fromTaintedRequest_taintsTheDiscussionAndTheMemberTurn() throws Exception {
            givenGroupConfigReadable();
            var gc = completedGc();
            when(conversationStore.read("gc-1")).thenReturn(gc);
            when(conversationStore.compareAndSetState("gc-1",
                    GroupConversationState.COMPLETED, GroupConversationState.IN_PROGRESS)).thenReturn(true);
            var snapshot = new SimpleConversationMemorySnapshot();
            snapshot.setConversationOutputs(new LinkedList<>(List.of(new ConversationOutput())));
            doAnswer(inv -> {
                IConversationService.ConversationResponseHandler handler = inv.getArgument(8);
                handler.onComplete(snapshot);
                return null;
            }).when(conversationService).say(any(), eq("agentA"), eq("convA"),
                    any(), any(), any(), any(), anyBoolean(), any());

            GroupConversation result;
            try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL)) {
                result = service.followUpWithMember("gc-1", "alice", "What now?");
            }

            assertEquals(TurnOrigin.EMAIL, result.getOrigin());
            verify(conversationStore).updateIfState(argThat(stored -> TurnOrigin.EMAIL.equals(stored.getOrigin())),
                    eq(GroupConversationState.IN_PROGRESS));
            verify(conversationService).say(any(), eq("agentA"), eq("convA"), any(), any(), any(),
                    argThat(input -> TurnOrigin.EMAIL.equals(TurnOrigin.fromContext(input.getContext()))), anyBoolean(), any());
        }

        /** A follow-up of a gated discussion runs the member's turn under its gate. */
        @Test
        void followUp_ofAGatedDiscussion_gatesTheMemberTurn() throws Exception {
            givenGroupConfigReadable();
            var gc = completedGc();
            gc.setOrigin(TurnOrigin.EMAIL);
            gc.setEmailApprovalGate(EmailApprovalGate.failClosedCarried());
            when(conversationStore.read("gc-1")).thenReturn(gc);
            when(conversationStore.compareAndSetState("gc-1",
                    GroupConversationState.COMPLETED, GroupConversationState.IN_PROGRESS)).thenReturn(true);
            var snapshot = new SimpleConversationMemorySnapshot();
            snapshot.setConversationOutputs(new LinkedList<>(List.of(new ConversationOutput())));
            doAnswer(inv -> {
                IConversationService.ConversationResponseHandler handler = inv.getArgument(8);
                handler.onComplete(snapshot);
                return null;
            }).when(conversationService).say(any(), eq("agentA"), eq("convA"),
                    any(), any(), any(), any(), anyBoolean(), any());

            service.followUpWithMember("gc-1", "alice", "What now?");

            Object expected = EmailApprovalGate.startContextValue(EmailApprovalGate.failClosedCarried()).getValue();
            verify(conversationService).say(any(), eq("agentA"), eq("convA"), any(), any(), any(),
                    argThat(input -> input.getContext().get(EmailApprovalGate.CONTEXT_KEY) != null
                            && expected.equals(input.getContext().get(EmailApprovalGate.CONTEXT_KEY).getValue())),
                    anyBoolean(), any());
        }

        private GroupConversation pausingFollowUp(boolean gated, String pauseType) throws Exception {
            givenGroupConfigReadable();
            var gc = completedGc();
            if (gated) {
                gc.setOrigin(TurnOrigin.EMAIL);
                gc.setEmailApprovalGate(EmailApprovalGate.failClosedCarried());
            }
            when(conversationStore.read("gc-1")).thenReturn(gc);
            when(conversationStore.compareAndSetState("gc-1",
                    GroupConversationState.COMPLETED, GroupConversationState.IN_PROGRESS)).thenReturn(true);
            var paused = answering("Waiting for approval");
            paused.setConversationState(ConversationState.AWAITING_HUMAN);
            paused.setHitlPauseType(pauseType);
            doAnswer(inv -> {
                IConversationService.ConversationResponseHandler handler = inv.getArgument(8);
                handler.onComplete(paused);
                return null;
            }).when(conversationService).say(any(), eq("agentA"), eq("convA"),
                    any(), any(), any(), any(), anyBoolean(), any());
            return gc;
        }

        private SimpleConversationMemorySnapshot answering(String text) {
            var snapshot = new SimpleConversationMemorySnapshot();
            var output = new ConversationOutput();
            output.put("output", List.of(text));
            snapshot.setConversationOutputs(new LinkedList<>(List.of(output)));
            return snapshot;
        }

        private void resumeEndsWith(SimpleConversationMemorySnapshot resumed) throws Exception {
            doAnswer(inv -> {
                IConversationService.ConversationResponseHandler handler = inv.getArgument(2);
                handler.onComplete(resumed);
                return null;
            }).when(conversationService).resumeConversation(eq("convA"), any(), any(), any(), any(), any());
        }

        /**
         * Nobody decides a gated discussion's calls: the group rejects them, as in a
         * phase turn.
         */
        @Test
        void followUp_ofAGatedDiscussion_toolPause_isRejectedAndAnsweredWithoutTheTool() throws Exception {
            pausingFollowUp(true, "TOOL_CALL");
            resumeEndsWith(answering("Answer without the tool"));

            GroupConversation result = service.followUpWithMember("gc-1", "alice", "What now?");

            verify(conversationService).resumeConversation(eq("convA"),
                    argThat(decision -> decision.getVerdict() == HitlVerdict.REJECTED), any(), any(), any(), any());
            assertEquals(2, result.getTranscript().size());
            assertEquals("Answer without the tool", result.getTranscript().get(1).content());
            assertEquals(TranscriptEntryType.FOLLOW_UP, result.getTranscript().get(1).type());
        }

        @Test
        void followUp_ofAGatedDiscussion_pausingAgainAfterTheRejection_failsAndCancelsThePause() throws Exception {
            var gc = pausingFollowUp(true, "TOOL_CALL");
            var again = answering("Waiting for approval");
            again.setConversationState(ConversationState.AWAITING_HUMAN);
            resumeEndsWith(again);

            assertThrows(IGroupConversationService.GroupExecutionException.class,
                    () -> service.followUpWithMember("gc-1", "alice", "What now?"));

            verify(conversationService).cancelConversation(eq("convA"), any(), eq("system:group"));
            assertTrue(gc.getTranscript().isEmpty(), "neither the question nor the pending text is kept");
            assertEquals(GroupConversationState.COMPLETED, gc.getState());
        }

        /**
         * Somebody joined while the follow-up waited, or while it went on without the
         * tool: its answer is not recorded and the pause ends.
         */
        @Test
        void followUp_ofAGatedDiscussion_somebodyJoinedMeanwhile_failsAndCancelsThePause() throws Exception {
            var gc = pausingFollowUp(true, "TOOL_CALL");
            resumeEndsWith(answering("Answer from the starter's history"));
            when(conversationService.memberHistoryIsNotFor("convA", "gc-1")).thenReturn(false, true);

            assertThrows(IGroupConversationService.GroupExecutionException.class,
                    () -> service.followUpWithMember("gc-1", "alice", "What now?"));

            verify(conversationService).cancelConversation(eq("convA"), any(), eq("system:group"));
            assertTrue(gc.getTranscript().isEmpty());
            assertEquals(GroupConversationState.COMPLETED, gc.getState());
        }

        @Test
        void followUp_ofAGatedDiscussion_blankAnswerAfterTheRejection_fails() throws Exception {
            var gc = pausingFollowUp(true, "TOOL_CALL");
            resumeEndsWith(answering(""));

            assertThrows(IGroupConversationService.GroupExecutionException.class,
                    () -> service.followUpWithMember("gc-1", "alice", "What now?"));

            assertTrue(gc.getTranscript().isEmpty(), "a blank answer is not recorded");
        }

        @Test
        void followUp_ofAGatedDiscussion_rulePause_isCancelledNotResumed() throws Exception {
            pausingFollowUp(true, "RULE");

            assertThrows(IGroupConversationService.GroupExecutionException.class,
                    () -> service.followUpWithMember("gc-1", "alice", "What now?"));

            verify(conversationService).cancelConversation(eq("convA"), any(), eq("system:group"));
            verify(conversationService, never()).resumeConversation(any(), any(), any(), any(), any(), any());
        }

        /** Without the gate a person decides the member's pause, as before. */
        @Test
        void followUp_ofAnUngatedDiscussion_leavesThePauseToAPerson() throws Exception {
            pausingFollowUp(false, "TOOL_CALL");

            service.followUpWithMember("gc-1", "alice", "What now?");

            verify(conversationService, never()).resumeConversation(any(), any(), any(), any(), any(), any());
            verify(conversationService, never()).cancelConversation(any(), any(), any());
        }

        @Test
        void followUp_unknownMember_throwsAndDoesNotCallAgent() throws Exception {
            var gc = completedGc();
            when(conversationStore.read("gc-1")).thenReturn(gc);
            when(conversationStore.compareAndSetState("gc-1",
                    GroupConversationState.COMPLETED, GroupConversationState.IN_PROGRESS)).thenReturn(true);

            // Specific subtype so REST can map an unknown member to 404 (not a 409
            // conflict).
            assertThrows(IGroupConversationService.GroupMemberNotFoundException.class,
                    () -> service.followUpWithMember("gc-1", "ghost", "hello"));
            verify(conversationService, never())
                    .say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        }

        @Test
        void followUp_agentCallFails_throwsGroupExecutionException() throws Exception {
            givenGroupConfigReadable();
            var gc = completedGc();
            when(conversationStore.read("gc-1")).thenReturn(gc);
            when(conversationStore.compareAndSetState("gc-1",
                    GroupConversationState.COMPLETED, GroupConversationState.IN_PROGRESS)).thenReturn(true);
            // The agent call itself blows up (provider error) — an upstream failure, which
            // REST must map to 5xx, not a 409 "conflict, retry".
            doThrow(new RuntimeException("provider 500")).when(conversationService)
                    .say(any(), eq("agentA"), any(), any(), any(), any(), any(), anyBoolean(), any());

            assertThrows(IGroupConversationService.GroupExecutionException.class,
                    () -> service.followUpWithMember("gc-1", "agentA", "hello"));
        }

        @Test
        void followUp_notCompleted_throwsAndDoesNotCallAgent() throws Exception {
            var gc = completedGc();
            gc.setState(GroupConversationState.IN_PROGRESS);
            when(conversationStore.read("gc-1")).thenReturn(gc);
            when(conversationStore.compareAndSetState("gc-1",
                    GroupConversationState.COMPLETED, GroupConversationState.IN_PROGRESS)).thenReturn(false);

            assertThrows(GroupDiscussionException.class,
                    () -> service.followUpWithMember("gc-1", "Alice", "hello"));
            verify(conversationService, never())
                    .say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        }

        @Test
        void followUp_concurrentOperation_rejected() throws Exception {
            operationsInProgress().add("gc-1");

            assertThrows(GroupDiscussionException.class,
                    () -> service.followUpWithMember("gc-1", "Alice", "hello"));
            verify(conversationStore, never()).compareAndSetState(any(), any(), any());
        }

        @Test
        void followUp_agentCallFails_restoresCompletedState() throws Exception {
            givenGroupConfigReadable();
            var gc = completedGc();
            when(conversationStore.read("gc-1")).thenReturn(gc);
            when(conversationStore.compareAndSetState("gc-1",
                    GroupConversationState.COMPLETED, GroupConversationState.IN_PROGRESS)).thenReturn(true);
            doThrow(new RuntimeException("agent boom")).when(conversationService)
                    .say(any(), eq("agentA"), eq("convA"), any(), any(), any(), any(), anyBoolean(), any());

            assertThrows(GroupDiscussionException.class,
                    () -> service.followUpWithMember("gc-1", "Alice", "hello"));
            // finally-block must restore COMPLETED so the conversation stays usable — now
            // by
            // a conditional write that also keeps the failed turn's bookkeeping
            verify(conversationStore).updateIfState(gc, GroupConversationState.IN_PROGRESS);
            assertEquals(GroupConversationState.COMPLETED, gc.getState());
        }

        @Test
        void followUp_agentCallFails_andTheBookkeepingWriteFails_stillRestoresCompletedState() throws Exception {
            givenGroupConfigReadable();
            var gc = completedGc();
            when(conversationStore.read("gc-1")).thenReturn(gc);
            // The stored state, changed only by a compare-and-set that matches it: the
            // in-memory document is set COMPLETED before the failed write, so it cannot
            // show whether the restore reached the store.
            var stored = new AtomicReference<>(GroupConversationState.COMPLETED);
            when(conversationStore.compareAndSetState(eq("gc-1"), any(), any()))
                    .thenAnswer(inv -> stored.compareAndSet(inv.getArgument(1), inv.getArgument(2)));
            doThrow(new RuntimeException("agent boom")).when(conversationService)
                    .say(any(), eq("agentA"), eq("convA"), any(), any(), any(), any(), anyBoolean(), any());
            doThrow(new RuntimeException("store down")).when(conversationStore).updateIfState(any(), any());

            assertThrows(GroupDiscussionException.class,
                    () -> service.followUpWithMember("gc-1", "Alice", "hello"));

            assertEquals(GroupConversationState.COMPLETED, stored.get(), "the stored state is back at COMPLETED");
            verify(conversationStore).compareAndSetState("gc-1",
                    GroupConversationState.IN_PROGRESS, GroupConversationState.COMPLETED);
        }
    }

    @Nested
    class ContinueDiscussionTests {

        @Test
        void continue_notCompleted_throws() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setState(GroupConversationState.IN_PROGRESS);
            when(conversationStore.read("gc-1")).thenReturn(gc);
            when(conversationStore.compareAndSetState("gc-1",
                    GroupConversationState.COMPLETED, GroupConversationState.IN_PROGRESS)).thenReturn(false);

            assertThrows(GroupDiscussionException.class,
                    () -> service.continueDiscussion("gc-1", "next", null));
        }

        @Test
        void continue_concurrentOperation_rejected() throws Exception {
            operationsInProgress().add("gc-1");

            assertThrows(GroupDiscussionException.class,
                    () -> service.continueDiscussion("gc-1", "q", null));
            verify(conversationStore, never()).compareAndSetState(any(), any(), any());
        }

        /**
         * Email plan v3 §5.3: {@code continue_group_discussion} from a tainted turn
         * taints the discussion before its round is persisted, so every member turn of
         * the round reads the taint from it.
         */
        @Test
        void continue_fromTaintedRequest_taintsTheDiscussionBeforeTheRoundIsPersisted() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setGroupId("group-1");
            gc.setState(GroupConversationState.COMPLETED);
            var inProgress = new GroupConversation();
            inProgress.setId("gc-1");
            inProgress.setGroupId("group-1");
            inProgress.setState(GroupConversationState.IN_PROGRESS);
            when(conversationStore.read("gc-1")).thenReturn(gc, inProgress);
            when(conversationStore.compareAndSetState("gc-1",
                    GroupConversationState.COMPLETED, GroupConversationState.IN_PROGRESS)).thenReturn(true);
            when(groupStore.getCurrentResourceId("group-1")).thenReturn(null);
            // What the FIRST write carries, captured as it is made: the config lookup
            // fails after it and the failure path writes the same mutable object again,
            // so the object's final state says nothing about the round write itself.
            var firstWrite = new ArrayList<String>();
            doAnswer(inv -> {
                GroupConversation written = inv.getArgument(0);
                if (firstWrite.isEmpty()) {
                    firstWrite.add(String.valueOf(written.getOrigin()));
                    firstWrite.add(String.valueOf(written.getState()));
                    firstWrite.add(String.valueOf(written.getRound()));
                }
                return null;
            }).when(conversationStore).updateIfState(any(), any());

            try (var request = TurnOriginTestSupport.inboundRequest(TurnOrigin.EMAIL)) {
                assertThrows(IResourceStore.ResourceNotFoundException.class, () -> service.continueDiscussion("gc-1", "next", null));
            }

            assertEquals(List.of(TurnOrigin.EMAIL, GroupConversationState.IN_PROGRESS.name(), "2"), firstWrite,
                    "the round write itself carries the taint");
            verify(conversationStore, atLeastOnce()).updateIfState(inProgress, GroupConversationState.IN_PROGRESS);
        }

        @Test
        void continue_incrementsRoundAndAppendsQuestion() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setGroupId("group-1");
            gc.setState(GroupConversationState.COMPLETED);
            gc.setRound(1);
            // Model the real sequence: the pre-CAS read sees COMPLETED, the post-CAS
            // re-read sees IN_PROGRESS. Without this the config-load failure would skip
            // failConversation() and the FAILED recovery path would never be exercised.
            var inProgress = new GroupConversation();
            inProgress.setId("gc-1");
            inProgress.setGroupId("group-1");
            inProgress.setState(GroupConversationState.IN_PROGRESS);
            inProgress.setRound(1);
            // Final-review finding: the negotiation table is a round-scoped
            // conclusion. Seed round 1's table with a signed proposal — round 2
            // must NOT be able to reach "unanimous agreement" on it.
            inProgress.negotiationState().addProposal(new GroupConversation.Proposal(
                    "p1", "a1", 0, "round 1 terms", GroupConversation.PROPOSAL_OPEN,
                    List.of("a1"), Map.of("a1", 3)));
            when(conversationStore.read("gc-1")).thenReturn(gc, inProgress);
            when(conversationStore.compareAndSetState("gc-1",
                    GroupConversationState.COMPLETED, GroupConversationState.IN_PROGRESS)).thenReturn(true);
            // Fail fast right after the round/question mutation: group config not found.
            when(groupStore.getCurrentResourceId("group-1")).thenReturn(null);

            assertThrows(IResourceStore.ResourceNotFoundException.class,
                    () -> service.continueDiscussion("gc-1", "round two question", null));

            assertEquals(2, inProgress.getRound());
            assertNull(inProgress.getNegotiation(),
                    "round 1's proposals and signatures must not survive into round 2's bargaining");
            var transcript = inProgress.getTranscript();
            assertFalse(transcript.isEmpty());
            var last = transcript.get(transcript.size() - 1);
            assertEquals(TranscriptEntryType.QUESTION, last.type());
            assertEquals("round two question", last.content());
            // The round/question mutation is persisted with a CAS on IN_PROGRESS so a
            // racing cancel/close cannot be resurrected by an unconditional write.
            // (failConversation below also CASes on IN_PROGRESS, hence atLeastOnce.)
            verify(conversationStore, atLeastOnce()).updateIfState(inProgress, GroupConversationState.IN_PROGRESS);
            verify(conversationStore, never()).update(inProgress);
            // The round was committed, so the continuation is counted (AGENTS.md: new
            // features must be observable).
            assertEquals(1.0, meterRegistry.counter("eddi_group_continue_count").count());
            // Config load failed after the transition — the conversation must be FAILED,
            // not left stranded IN_PROGRESS.
            assertEquals(GroupConversationState.FAILED, inProgress.getState());
        }

        @Test
        void continue_concurrentTerminalTransition_isNotResurrected() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setGroupId("group-1");
            gc.setState(GroupConversationState.COMPLETED);
            var inProgress = new GroupConversation();
            inProgress.setId("gc-1");
            inProgress.setGroupId("group-1");
            inProgress.setState(GroupConversationState.IN_PROGRESS);
            when(conversationStore.read("gc-1")).thenReturn(gc, inProgress);
            when(conversationStore.compareAndSetState("gc-1",
                    GroupConversationState.COMPLETED, GroupConversationState.IN_PROGRESS)).thenReturn(true);
            // A cancel/close/delete on another node wins the window after our CAS.
            doThrow(new IResourceStore.ResourceModifiedException("terminal elsewhere"))
                    .when(conversationStore).updateIfState(inProgress, GroupConversationState.IN_PROGRESS);

            assertThrows(GroupDiscussionException.class,
                    () -> service.continueDiscussion("gc-1", "round two", null));

            // Must NOT fall through to running the discussion on a terminal conversation.
            verify(groupStore, never()).getCurrentResourceId(any());
        }
    }

    /** Reflective access to the private control-token map. */
    @SuppressWarnings("unchecked")
    private Map<String, ?> activeTokens() throws Exception {
        var field = GroupConversationService.class.getDeclaredField("discussionControls");
        field.setAccessible(true);
        return (Map<String, ?>) field.get(service);
    }

    /**
     * Regression tests for the cross-feature defects found reviewing the
     * origin/main merge (continue/follow-up/close vs HITL pause/cancel/resume).
     */
    @Nested
    class MergeReviewFixTests {

        private GroupConversation completedGc() {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setGroupId("group-1");
            gc.setState(GroupConversationState.COMPLETED);
            gc.setOriginalQuestion("round one");
            gc.setRound(1);
            return gc;
        }

        /**
         * Arms the CAS and fails fast at config load, after the round/question
         * mutation.
         */
        private GroupConversation armContinue() throws Exception {
            var gc = completedGc();
            when(conversationStore.read("gc-1")).thenReturn(gc);
            when(conversationStore.compareAndSetState("gc-1",
                    GroupConversationState.COMPLETED, GroupConversationState.IN_PROGRESS)).thenReturn(true);
            return gc;
        }

        @Test
        void continue_persistsResumeQuestion_andLeavesOriginalQuestionAlone() throws Exception {
            var gc = armContinue();
            when(groupStore.getCurrentResourceId("group-1")).thenReturn(null);

            assertThrows(IResourceStore.ResourceNotFoundException.class,
                    () -> service.continueDiscussion("gc-1", "round two", null));

            // resumeDiscussion reads resumeQuestion — a paused continuation must resume
            // with
            // THIS question, while originalQuestion (the UI title) stays as round one.
            assertEquals("round two", gc.getResumeQuestion());
            assertEquals("round one", gc.getOriginalQuestion());
        }

        @Test
        void continue_preRegistersControlToken_andRemovesItWhenExecutionNeverStarts() throws Exception {
            armContinue();
            var tokenPresentInWindow = new AtomicBoolean(false);
            when(groupStore.getCurrentResourceId("group-1")).thenAnswer(inv -> {
                tokenPresentInWindow.set(activeTokens().containsKey("gc-1"));
                return null; // -> ResourceNotFoundException, so executeDiscussion is never reached
            });

            assertThrows(IResourceStore.ResourceNotFoundException.class,
                    () -> service.continueDiscussion("gc-1", "q", null));

            assertTrue(tokenPresentInWindow.get(),
                    "a cancel racing the CAS->execute window must find a signalable token");
            assertFalse(activeTokens().containsKey("gc-1"),
                    "the pre-registered token must not leak when execution never started");
        }

        @Test
        void followUp_blankInput_rejectedBeforeAnyStateChange() {
            assertThrows(IllegalArgumentException.class,
                    () -> service.followUpWithMember("gc-1", "   ", "question"));
            assertThrows(IllegalArgumentException.class,
                    () -> service.followUpWithMember("gc-1", "agentA", null));
            verifyNoInteractions(conversationStore);
        }

        @Test
        void continue_blankQuestion_rejectedBeforeAnyStateChange() {
            assertThrows(IllegalArgumentException.class,
                    () -> service.continueDiscussion("gc-1", "  ", null));
            verifyNoInteractions(conversationStore);
        }

        @Test
        void delete_whileAnotherOperationRuns_isAConflictNotAStoreError() throws Exception {
            operationsInProgress().add("gc-1");

            // GroupDiscussionException -> REST 409; a ResourceStoreException would be a
            // 500.
            assertThrows(GroupDiscussionException.class,
                    () -> service.deleteGroupConversation("gc-1"));
        }

        @Test
        void cancel_closedConversation_isATerminalNoOp() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setState(GroupConversationState.CLOSED);
            when(conversationStore.read("gc-1")).thenReturn(gc);

            boolean cancelled = service.cancelDiscussion("gc-1", ControlSignal.CANCEL_GRACEFUL);

            assertFalse(cancelled, "CLOSED is irreversible — a cancel must not un-terminalize it");
            verify(conversationStore, never()).compareAndSetState(any(),
                    eq(GroupConversationState.CLOSED), eq(GroupConversationState.CANCELLED));
        }

        @Test
        void persistedTerminalOverride_stopsTheLegAndAlignsStateForEveryTerminalState() throws Exception {
            var method = GroupConversationService.class.getDeclaredMethod(
                    "persistedTerminalOverride", GroupConversation.class, GroupDiscussionEventListener.class);
            method.setAccessible(true);

            for (var terminal : List.of(GroupConversationState.CANCELLED, GroupConversationState.FAILED,
                    GroupConversationState.COMPLETED, GroupConversationState.CLOSED)) {
                var running = new GroupConversation();
                running.setId("gc-1");
                running.setState(GroupConversationState.IN_PROGRESS);

                var persisted = new GroupConversation();
                persisted.setId("gc-1");
                persisted.setState(terminal);
                when(conversationStore.read("gc-1")).thenReturn(persisted);

                boolean stop = (boolean) method.invoke(service, running, null);

                assertTrue(stop, "the leg must stop when another writer moved the state to " + terminal);
                // Without the alignment the finally would decide cleanup on a stale running
                // state (leaking ephemeral agents); CLOSED additionally prevents the leg's
                // whole-document write from resurrecting a closed conversation.
                assertEquals(terminal, running.getState(),
                        "in-memory state must be aligned to the persisted terminal state: " + terminal);
            }
        }
    }

    @Nested
    class CloseGroupConversationTests {

        @Test
        void close_completed_transitionsToClosedAndEndsMembers() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setGroupId("group-1");
            gc.setState(GroupConversationState.COMPLETED);
            gc.setMemberConversationIds(new LinkedHashMap<>(Map.of("agentA", "convA", "agentB", "convB")));
            // close() re-reads the conversation to return the final state; the mocked CAS
            // does not mutate gc, so model the post-transition read explicitly — otherwise
            // asserting on the returned object would accept a stale, non-CLOSED response.
            var closed = new GroupConversation();
            closed.setId("gc-1");
            closed.setGroupId("group-1");
            closed.setState(GroupConversationState.CLOSED);
            when(conversationStore.read("gc-1")).thenReturn(gc, closed);
            when(conversationStore.compareAndSetState("gc-1",
                    GroupConversationState.COMPLETED, GroupConversationState.CLOSED)).thenReturn(true);
            when(groupStore.getCurrentResourceId("group-1")).thenReturn(null); // ephemeral cleanup no-op

            GroupConversation result = service.closeGroupConversation("gc-1");

            verify(conversationService).endConversation("convA");
            verify(conversationService).endConversation("convB");
            assertEquals(GroupConversationState.CLOSED, result.getState());
            assertEquals(1.0, meterRegistry.counter("eddi_group_close_count").count());
        }

        @Test
        void close_failedState_usesFallbackCas() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setGroupId("group-1");
            gc.setState(GroupConversationState.FAILED);
            when(conversationStore.read("gc-1")).thenReturn(gc);
            when(conversationStore.compareAndSetState("gc-1",
                    GroupConversationState.COMPLETED, GroupConversationState.CLOSED)).thenReturn(false);
            when(conversationStore.compareAndSetState("gc-1",
                    GroupConversationState.FAILED, GroupConversationState.CLOSED)).thenReturn(true);
            when(groupStore.getCurrentResourceId("group-1")).thenReturn(null);

            assertDoesNotThrow(() -> service.closeGroupConversation("gc-1"));
            verify(conversationStore).compareAndSetState("gc-1",
                    GroupConversationState.FAILED, GroupConversationState.CLOSED);
        }

        @Test
        void close_cancelledState_usesCancelledCas() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setGroupId("group-1");
            gc.setState(GroupConversationState.CANCELLED);
            when(conversationStore.read("gc-1")).thenReturn(gc);
            when(conversationStore.compareAndSetState("gc-1",
                    GroupConversationState.COMPLETED, GroupConversationState.CLOSED)).thenReturn(false);
            when(conversationStore.compareAndSetState("gc-1",
                    GroupConversationState.FAILED, GroupConversationState.CLOSED)).thenReturn(false);
            when(conversationStore.compareAndSetState("gc-1",
                    GroupConversationState.CANCELLED, GroupConversationState.CLOSED)).thenReturn(true);
            when(groupStore.getCurrentResourceId("group-1")).thenReturn(null);

            assertDoesNotThrow(() -> service.closeGroupConversation("gc-1"));
            verify(conversationStore).compareAndSetState("gc-1",
                    GroupConversationState.CANCELLED, GroupConversationState.CLOSED);
        }

        @Test
        void close_wrongState_throwsGroupDiscussionException() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setState(GroupConversationState.IN_PROGRESS);
            when(conversationStore.read("gc-1")).thenReturn(gc);
            when(conversationStore.compareAndSetState(eq("gc-1"), any(), eq(GroupConversationState.CLOSED)))
                    .thenReturn(false);

            assertThrows(GroupDiscussionException.class,
                    () -> service.closeGroupConversation("gc-1"));
        }

        @Test
        void close_concurrentOperation_rejected() throws Exception {
            operationsInProgress().add("gc-1");

            assertThrows(GroupDiscussionException.class,
                    () -> service.closeGroupConversation("gc-1"));
            verify(conversationStore, never()).compareAndSetState(any(), any(), any());
        }
    }
    // =================================================================
    // formatVerificationForDisplay (private) — tested via reflection
    // =================================================================

    @Nested
    class FormatVerificationForDisplayTests {

        private Method formatMethod;

        @BeforeEach
        void setUp() throws Exception {
            formatMethod = GroupConversationService.class.getDeclaredMethod(
                    "formatVerificationForDisplay", String.class);
            formatMethod.setAccessible(true);
        }

        private String invoke(String rawContent) throws Exception {
            return (String) formatMethod.invoke(service, rawContent);
        }

        @Test
        void nullContent_returnsNull() throws Exception {
            assertNull(invoke(null));
        }

        @Test
        void noJsonBracket_returnsRawContent() throws Exception {
            assertEquals("No json here", invoke("No json here"));
        }

        @Test
        void validJson_passedTrue_showsCheckmark() throws Exception {
            String raw = "[{\"subject\":\"Task 1\", \"passed\":true, \"feedback\":\"Good\"}]";
            when(jsonSerialization.deserialize(raw, List.class)).thenReturn(List.of(
                    Map.of("subject", "Task 1", "passed", true, "feedback", "Good")));

            String result = invoke(raw);
            assertTrue(result.contains("✅ **Task 1**: Passed"));
            assertTrue(result.contains("Good"));
            assertTrue(result.startsWith("## Task Verification Results"));
        }

        /**
         * An explicit JSON null satisfies containsKey, so String.valueOf used to render
         * the literal word "null" to the user instead of the fallback. Deserialized LLM
         * output is exactly where a null-valued key shows up.
         */
        @Test
        void nullSubjectAndFeedback_useFallbacksNotTheWordNull() throws Exception {
            String raw = "[{\"subject\":null, \"passed\":true, \"feedback\":null}]";
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("subject", null);
            item.put("passed", true);
            item.put("feedback", null);
            when(jsonSerialization.deserialize(raw, List.class)).thenReturn(List.of(item));

            String result = invoke(raw);
            assertTrue(result.contains("**Unknown Task**"), result);
            assertFalse(result.contains("null"), "the literal word 'null' must never reach the user: " + result);
        }

        @Test
        void validJson_passedFalse_showsX() throws Exception {
            String raw = "[{\"subject\":\"Task 2\", \"passed\":false, \"feedback\":\"Bad\"}]";
            when(jsonSerialization.deserialize(raw, List.class)).thenReturn(List.of(
                    Map.of("subject", "Task 2", "passed", false, "feedback", "Bad")));

            String result = invoke(raw);
            assertTrue(result.contains("❌ **Task 2**: Failed"));
            assertTrue(result.contains("Bad"));
        }

        @Test
        void withMarkdownFencesAndTextAfter_stripsFencesAndAppendsText() throws Exception {
            String raw = "```json\n[{\"subject\":\"T1\", \"passed\":true}]\n```\nOverall Assessment: Great";
            String jsonPart = "[{\"subject\":\"T1\", \"passed\":true}]";
            when(jsonSerialization.deserialize(jsonPart, List.class)).thenReturn(List.of(
                    Map.of("subject", "T1", "passed", true)));

            String result = invoke(raw);
            assertTrue(result.contains("✅ **T1**: Passed"));
            assertTrue(result.endsWith("Overall Assessment: Great"));
            assertFalse(result.contains("```"));
        }

        @Test
        void invalidJson_returnsRawContent() throws Exception {
            String raw = "[invalid json]";
            when(jsonSerialization.deserialize(raw, List.class)).thenThrow(new RuntimeException("Parse error"));

            String result = invoke(raw);
            assertEquals(raw, result);
        }
    }
}
