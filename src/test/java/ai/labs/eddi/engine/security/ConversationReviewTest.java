/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.hitl.model.OversightConfig;
import ai.labs.eddi.configs.hitl.model.SampledAuditConfig;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.hitl.oversight.OversightSettings;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ConversationStepSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ResultSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.WorkflowRunSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.rest.RestConversationStore;
import ai.labs.eddi.engine.runtime.IRuntime;
import com.fasterxml.jackson.databind.ObjectMapper;
import ai.labs.eddi.engine.api.IRestAgentProfile;
import ai.labs.eddi.engine.internal.RestAgentProfile;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.descriptor.model.ConversationDescriptor;
import ai.labs.eddi.engine.memory.model.ConversationListingSummary;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.ratings.ConversationRatingPolicy;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.security.Principal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Conversation review lets an agent's maintainers read other people's
 * conversations with it. It is a decision about other people's data, so the
 * rules are strict and each is pinned: opt-in per agent version, only for
 * current maintainers, read-only, and announced.
 */
@DisplayName("conversation review")
class ConversationReviewTest {

    private static final String AGENT = "6aba70011a25f8be7920e055";
    private static final String CONVERSATION = "0a0a0a0a0a0a0a0a0a0a0a01";
    private static final String SECRET = "secret-before-review";
    private static final URI AGENT_V1 = URI.create("eddi://ai.labs.agent/agentstore/agents/" + AGENT + "?version=1");
    private static final URI AGENT_V2 = URI.create("eddi://ai.labs.agent/agentstore/agents/" + AGENT + "?version=2");

    private IAgentStore agentStore;
    private ResourceAccessGuard guard;
    private SecurityIdentity identity;
    private ConversationReviewPolicy policy;

    @BeforeEach
    void setUp() throws Exception {
        agentStore = mock(IAgentStore.class);
        guard = mock(ResourceAccessGuard.class);
        identity = mock(SecurityIdentity.class);
        when(guard.settings()).thenReturn(new WorkspaceSettings(true, true, "groups", WorkspaceSettings.LEGACY_SHARED, Optional.empty()));
        // v1 predates review; v2 turned it on.
        when(agentStore.read(AGENT, 1)).thenReturn(new AgentConfiguration());
        when(agentStore.read(AGENT, 2)).thenReturn(reviewing(null));
        // The caller authors agents; tests that need a chat-only caller turn it off.
        when(identity.hasRole("eddi-editor")).thenReturn(true);
        policy = new ConversationReviewPolicy(agentStore, guard, identity);
    }

    private static AgentConfiguration reviewing(String notice) {
        var configuration = new AgentConfiguration();
        var review = new AgentConfiguration.ConversationReview();
        review.setEnabled(true);
        review.setNotice(notice);
        configuration.setConversationReview(review);
        return configuration;
    }

    private static IResourceStore.IResourceId currentVersion(int version) {
        // No mock: this is called inside a when(...).
        return new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return AGENT;
            }

            @Override
            public Integer getVersion() {
                return version;
            }
        };
    }

    /** Whether the caller may review a turn that ran on this version. */
    private boolean reviews(int version) {
        return policy.maintains(AGENT) && policy.reviewableTurns(AGENT).test(Set.of(version));
    }

    /** As {@link #reviewing}, or not, with a sampled-audit rule. */
    private static AgentConfiguration sampling(boolean review, double rate, Boolean includeResult) {
        var configuration = review ? reviewing("The support team reads these.") : new AgentConfiguration();
        var rule = new SampledAuditConfig.Rule();
        rule.setMatch("*");
        rule.setRate(rate);
        var audit = new SampledAuditConfig();
        audit.setRules(List.of(rule));
        audit.setIncludeResult(includeResult);
        var oversight = new OversightConfig();
        oversight.setSampledAudit(audit);
        var hitl = new AgentConfiguration.HitlConfig();
        hitl.setOversight(oversight);
        configuration.setHitlConfig(hitl);
        return configuration;
    }

    /** One turn: what was said, and the versions the step records. */
    private record Turn(String input, Integer version, Integer ranBefore, Object movedFrom) {
        Turn(String input, Integer version) {
            this(input, version, null, null);
        }

        static Turn rerun(String input, Integer version, Integer ranBefore) {
            return new Turn(input, version, ranBefore, null);
        }

        /** The turn a conversation moved on. */
        static Turn moving(String input, Object from, Integer version) {
            return new Turn(input, version, null, from);
        }
    }

    private static ConversationMemorySnapshot memory(Integer currentVersion, Turn... turns) {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationId(CONVERSATION);
        snapshot.setUserId("alice");
        snapshot.setAgentId(AGENT);
        snapshot.setAgentVersion(currentVersion);
        snapshot.setConversationState(ConversationState.READY);
        snapshot.setEnvironment(Deployment.Environment.production);
        var steps = new ArrayList<ConversationStepSnapshot>();
        var outputs = new ArrayList<ConversationOutput>();
        for (Turn turn : turns) {
            var data = new WorkflowRunSnapshot();
            data.getLifecycleTasks().add(datum("input:initial", turn.input()));
            data.getLifecycleTasks().add(datum("output:text:reply", "You said " + turn.input()));
            if (turn.version() != null) {
                data.getLifecycleTasks().add(datum("agent:version", turn.version()));
            }
            if (turn.ranBefore() != null) {
                data.getLifecycleTasks().add(datum("agent:rerunOf", List.of(turn.ranBefore())));
            }
            if (turn.movedFrom() != null) {
                data.getLifecycleTasks().add(datum("agent:switch", Map.of("from", turn.movedFrom(), "to", turn.version())));
            }
            var step = new ConversationStepSnapshot();
            step.getWorkflows().add(data);
            steps.add(step);
            var output = new ConversationOutput();
            output.put("input", turn.input());
            output.put("output", List.of("You said " + turn.input()));
            outputs.add(output);
        }
        snapshot.setConversationSteps(steps);
        snapshot.setConversationOutputs(outputs);
        return snapshot;
    }

    private static ResultSnapshot datum(String key, Object value) {
        return new ResultSnapshot(key, value, null, new Date(), "wf", true);
    }

    @Nested
    @DisplayName("the policy")
    class Policy {

        @Test
        @DisplayName("a turn whose versions are not known, or not all reviewing, is not reviewable")
        void unknownOrMixedVersions() throws Exception {
            when(agentStore.read(AGENT, 9)).thenThrow(new IResourceStore.ResourceNotFoundException("purged"));

            assertFalse(policy.reviewableTurns(AGENT).test(Set.of()));
            assertFalse(policy.reviewableTurns(AGENT).test(null));
            assertFalse(policy.reviewableTurns(AGENT).test(Set.of(1, 2)), "a rerun on v2 still holds what was written to v1");
            assertFalse(policy.reviewableTurns(AGENT).test(Set.of(9)), "the configuration cannot be read any more");
            assertTrue(policy.reviewableTurns(AGENT).test(Set.of(2)));
        }

        @Test
        @DisplayName("the notice also says that tool calls are sampled, alone or next to the review notice")
        void samplingNotice() throws Exception {
            when(agentStore.read(AGENT, 3)).thenReturn(sampling(false, 0.1, null));
            when(agentStore.read(AGENT, 4)).thenReturn(sampling(true, 1.0, true));
            when(agentStore.read(AGENT, 5)).thenReturn(sampling(false, 0.0, true));

            assertEquals(Optional.of(ConversationReviewPolicy.samplingNotice(false, false)), policy.noticeFor(AGENT, 3));
            assertEquals(Optional.of("The support team reads these. " + ConversationReviewPolicy.samplingNotice(true, true)),
                    policy.noticeFor(AGENT, 4));
            assertEquals(Optional.empty(), policy.noticeFor(AGENT, 5), "a rate of 0 samples nothing");
            assertTrue(policy.reviewOf(AGENT, 3).isEmpty(), "sampling opens no conversation to review");
            assertTrue(policy.noticeFor(AGENT, 3).orElseThrow().startsWith("A sample of"));
            assertTrue(policy.noticeFor(AGENT, 4).orElseThrow().contains("every one of them"), "rate 1.0 is no sample");
        }

        @Test
        @DisplayName("a version that is not stored any more is read once, denies, and keeps the notice")
        void missingVersionIsRemembered() throws Exception {
            when(agentStore.read(AGENT, 9)).thenThrow(new IResourceStore.ResourceNotFoundException("purged"));

            for (int i = 0; i < 3; i++) {
                assertFalse(policy.reviewableTurns(AGENT).test(Set.of(9)));
            }

            verify(agentStore, times(1)).read(AGENT, 9);
            assertEquals(Optional.of(ConversationReviewPolicy.DEFAULT_NOTICE), policy.noticeFor(AGENT, 9));
        }

        @Test
        @DisplayName("one call asks for an unreadable version once, however many turns ran on it")
        void unreadableVersionOncePerCall() throws Exception {
            when(agentStore.read(AGENT, 8)).thenThrow(new RuntimeException("store down"));
            var reviewable = policy.reviewableTurns(AGENT);

            for (int i = 0; i < 200; i++) {
                assertFalse(reviewable.test(Set.of(8)));
            }

            verify(agentStore, times(1)).read(AGENT, 8);
        }

        @Test
        @DisplayName("knows an agent none of whose versions has review on, and never guesses")
        void agentWithoutReview() throws Exception {
            when(agentStore.getCurrentResourceId(AGENT)).thenReturn(currentVersion(1));
            assertFalse(policy.mayHaveReviewableTurns(AGENT));

            when(agentStore.getCurrentResourceId(AGENT)).thenReturn(currentVersion(2));
            assertTrue(policy.mayHaveReviewableTurns(AGENT));

            when(agentStore.read(AGENT, 1)).thenReturn(new AgentConfiguration());
            when(agentStore.getCurrentResourceId("other")).thenReturn(currentVersion(1));
            when(agentStore.read("other", 1)).thenThrow(new RuntimeException("store down"));
            assertTrue(policy.mayHaveReviewableTurns("other"), "not certain: the turns decide");
        }

        @Test
        @DisplayName("a conversation is entirely reviewable only when every turn is")
        void entirelyReviewable() throws Exception {
            var memories = mock(IConversationMemoryStore.class);
            when(memories.loadStepAgentVersions(any())).thenReturn(Map.of("all", List.of(Set.of(2), Set.of(2)), "moved",
                    List.of(Set.of(1), Set.of(2)), "unknown", List.of(Set.of(), Set.of(2)), "empty", List.of()));
            policy.conversationMemoryStoreInstance = instanceOf(memories);

            assertEquals(Set.of("all"), policy.entirelyReviewable(AGENT, List.of("all", "moved", "unknown", "empty", "gone")));

            doThrow(new ResourceStoreException("down")).when(memories).loadStepAgentVersions(any());
            assertEquals(Set.of(), policy.entirelyReviewable(AGENT, List.of("all")));
        }

        @Test
        @DisplayName("says nothing about sampling where the deployment switched it off")
        void samplingSwitchedOff() throws Exception {
            when(agentStore.read(AGENT, 3)).thenReturn(sampling(false, 1.0, null));
            policy.oversightSettings = mock(OversightSettings.class);

            assertEquals(Optional.empty(), policy.noticeFor(AGENT, 3));
            when(policy.oversightSettings.samplesEnabled()).thenReturn(true);
            assertEquals(Optional.of(ConversationReviewPolicy.samplingNotice(true, false)), policy.noticeFor(AGENT, 3));
        }

        @Test
        @DisplayName("admits a maintainer to a conversation on a version that had review enabled")
        void maintainerOnEnabledVersion() {
            assertTrue(reviews(2));
        }

        @Test
        @DisplayName("never exposes a conversation from before review was switched on")
        void notBeforeOptIn() {
            assertFalse(reviews(1), "nobody chatting on v1 was told their conversation could be read");
        }

        @Test
        @DisplayName("ends with the caller's edit access")
        void notWithoutEdit() {
            doThrow(new ForbiddenException("no")).when(guard).requireAccess(AGENT, AccessLevel.EDIT, "agent");

            assertFalse(reviews(2));
        }

        @Test
        @DisplayName("without enforcement, only people who may author agents count as maintainers")
        void withoutEnforcementEditorsOnly() {
            when(guard.settings()).thenReturn(new WorkspaceSettings(false, true, "groups", WorkspaceSettings.LEGACY_SHARED, Optional.empty()));
            when(identity.hasRole("eddi-editor")).thenReturn(false);

            assertFalse(reviews(2), "a chat-only eddi-user must not read other people's conversations");
            when(identity.hasRole("eddi-editor")).thenReturn(true);
            assertTrue(reviews(2));
        }

        @Test
        @DisplayName("under enforcement, edit access through a team space is not enough without an authoring role")
        void withEnforcementTeamMemberWithoutAuthoringRole() {
            // A team space gives EDIT to every member regardless of role: requireAccess
            // passes (the mock does not throw), but a chat-only member must not review.
            when(identity.hasRole("eddi-editor")).thenReturn(false);
            when(guard.isAdmin()).thenReturn(false);

            assertFalse(reviews(2), "an eddi-user in the team space must not read other people's conversations");
            assertFalse(policy.maintains(AGENT));

            when(guard.isAdmin()).thenReturn(true);
            assertTrue(reviews(2), "an admin still reviews");
        }

        @Test
        @DisplayName("gives a default notice, or the designer's own")
        void notice() throws Exception {
            assertEquals(Optional.of(ConversationReviewPolicy.DEFAULT_NOTICE), policy.noticeFor(AGENT, 2));
            assertEquals(Optional.empty(), policy.noticeFor(AGENT, 1));

            when(agentStore.read(AGENT, 3)).thenReturn(reviewing("  The support team reads these to improve answers.  "));
            assertEquals(Optional.of("The support team reads these to improve answers."), policy.noticeFor(AGENT, 3));
        }

        @Test
        @DisplayName("reads each version's setting once")
        void cachesPerVersion() throws Exception {
            reviews(2);
            reviews(2);

            verify(agentStore, times(1)).read(AGENT, 2);
        }

        @Test
        @DisplayName("a setting that cannot be read denies review, shows the notice, and is not remembered")
        void unreadableSettingIsNotReviewDisabled() throws Exception {
            // A blink used to be cached as "review off" for half an hour: no notice in
            // that window, and afterwards the maintainers could read those chats anyway.
            when(agentStore.read(AGENT, 2)).thenThrow(new RuntimeException("store down"));

            assertFalse(reviews(2), "unknown must deny");
            assertEquals(Optional.of(ConversationReviewPolicy.DEFAULT_NOTICE), policy.noticeFor(AGENT, 2),
                    "unknown must tell the person their chat may be read");

            doReturn(reviewing(null)).when(agentStore).read(AGENT, 2);
            assertTrue(reviews(2), "the failure was not cached");
        }
    }

    /** The real guard, as this caller, over the policy under test. */
    private ConversationAccessGuard guardOf(String caller, IConversationDescriptorStore descriptors, IConversationMemoryStore memories,
                                            String... roles) {
        var callerIdentity = mock(SecurityIdentity.class);
        Principal principal = () -> caller;
        when(callerIdentity.getPrincipal()).thenReturn(principal);
        for (String role : roles) {
            when(callerIdentity.hasRole(role)).thenReturn(true);
        }
        var accessGuard = new ConversationAccessGuard(callerIdentity, new OwnershipValidator(true), descriptors);
        accessGuard.reviewPolicyInstance = instanceOf(policy);
        accessGuard.conversationMemoryStoreInstance = instanceOf(memories);
        return accessGuard;
    }

    @SuppressWarnings("unchecked")
    private static <T> Instance<T> instanceOf(T bean) {
        Instance<T> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(bean);
        return instance;
    }

    /**
     * The conversation the security review read live: it began on v1, which told
     * nobody that it could be read, and followed the agent to v2, which enabled
     * review. Through the real store, guard and policy.
     */
    @Nested
    @DisplayName("a conversation that moved to a reviewing version")
    class MovedConversation {

        private IConversationDescriptorStore descriptors;
        private IConversationMemoryStore memories;
        private ConversationMemorySnapshot stored;

        @BeforeEach
        void setUp() throws Exception {
            descriptors = mock(IConversationDescriptorStore.class);
            memories = mock(IConversationMemoryStore.class);
            when(memories.loadStepAgentVersions(any())).thenCallRealMethod();
            when(memories.loadListingSummaries(any())).thenCallRealMethod();
            when(memories.loadConversationMemorySnapshot(CONVERSATION)).thenAnswer(invocation -> stored);
            when(descriptors.readDescriptor(CONVERSATION, 0)).thenAnswer(invocation -> descriptor());
            when(descriptors.readDescriptors(anyString(), any(), eq(0), anyInt(), anyBoolean(), any()))
                    .thenAnswer(invocation -> List.of(descriptor()));
            stored = memory(2, new Turn(SECRET, 1), Turn.moving(SECRET, 1, 2), new Turn("hello on v2", 2));
            stored.getConversationProperties().put("salary", new Property("salary", SECRET, Property.Scope.conversation));
        }

        /** The move rewrote it to v2. */
        private ConversationDescriptor descriptor() {
            var descriptor = new ConversationDescriptor();
            descriptor.setResource(URI.create("eddi://ai.labs.conversation/conversationstore/conversations/" + CONVERSATION + "?version=0"));
            descriptor.setUserId("alice");
            descriptor.setAgentName("Support Agent");
            descriptor.setAgentResource(AGENT_V2);
            descriptor.setTitle(SECRET);
            descriptor.setLastModifiedOn(new Date());
            return descriptor;
        }

        private RestConversationStore storeAs(String caller, String... roles) {
            return new RestConversationStore(mock(IDocumentDescriptorStore.class), descriptors, memories, mock(IConversationService.class),
                    mock(IUserMemoryStore.class), mock(IRuntime.class), guardOf(caller, descriptors, memories, roles), guard, 30, 90,
                    instanceOf(mock(IAttachmentStore.class)));
        }

        private List<ConversationDescriptor> list(RestConversationStore store, String filter) {
            return store.readConversationDescriptors(0, 20, filter, null, AGENT, null, null, null);
        }

        private static String json(Object response) throws Exception {
            return new ObjectMapper().findAndRegisterModules().writeValueAsString(response);
        }

        @Test
        @DisplayName("shows a reviewer the turns on v2 and nothing at all of the one before")
        void reviewerSeesOnlyReviewedTurns() throws Exception {
            var read = storeAs("bob").readSimpleConversationLog(CONVERSATION, true, false, null);

            assertEquals(1, read.getConversationOutputs().size());
            assertEquals(1, read.getConversationSteps().size());
            assertTrue(json(read).contains("hello on v2"));
            assertFalse(json(read).contains(SECRET), json(read));
        }

        @Test
        @DisplayName("says how many turns are withheld, and where the shown ones stood in the conversation")
        void keepsOriginalPositions() throws Exception {
            stored = memory(2, new Turn("start", 1), new Turn(SECRET, 1), new Turn("a", 2), new Turn(SECRET, null), new Turn("b", 2));

            var all = storeAs("bob").readSimpleConversationLog(CONVERSATION, false, false, null);
            assertEquals(List.of(2, 4), all.getReviewedStepIndexes());
            assertEquals(3, all.getWithheldStepCount());

            stored = memory(2, new Turn("start", 1), new Turn("a", 2), new Turn("b", 2));
            var current = storeAs("bob").readSimpleConversationLog(CONVERSATION, false, true, null);
            assertEquals(List.of(2), current.getReviewedStepIndexes());
            assertEquals(1, current.getConversationSteps().size());
        }

        @Test
        @DisplayName("a move between two reviewing versions hides nothing; one from an unreadable version hides the turn")
        void movesBetweenVersions() throws Exception {
            when(agentStore.read(AGENT, 3)).thenReturn(reviewing(null));
            stored = memory(3, new Turn("first", 2), Turn.moving("second", 2, 3));
            assertEquals(2, storeAs("bob").readSimpleConversationLog(CONVERSATION, false, false, null).getConversationOutputs().size());

            stored = memory(3, new Turn("first", 2), Turn.moving(SECRET, "garbage", 3));
            assertEquals(1, storeAs("bob").readSimpleConversationLog(CONVERSATION, false, false, null).getConversationOutputs().size());
        }

        @Test
        @DisplayName("an agent without a reviewing version: no conversation is looked at, and the query asks for the caller's own only")
        void noReviewNoReads() throws Exception {
            when(agentStore.getCurrentResourceId(AGENT)).thenReturn(currentVersion(1));

            assertTrue(list(storeAs("bob"), null).isEmpty());

            verify(memories, never()).loadStepAgentVersions(any());
            verify(memories, never()).loadConversationMemorySnapshot(anyString());
        }

        @Test
        @DisplayName("lists it to a reviewer without its title, counting only the turns they can open")
        void listedWithoutTitle() throws Exception {
            var rows = list(storeAs("bob"), null);

            assertEquals(1, rows.size());
            assertEquals(1, rows.getFirst().getConversationStepSize());
            assertFalse(json(rows).contains(SECRET), json(rows));
        }

        @Test
        @DisplayName("moved by upgradeconversations, it is neither listed nor readable until a turn ran on v2")
        void movedWithoutATurn() {
            stored = memory(2, new Turn(SECRET, 1));

            assertTrue(list(storeAs("bob"), null).isEmpty());
            assertTrue(list(storeAs("bob"), "alice").isEmpty(), "a search is no way around it");
            assertThrows(ForbiddenException.class, () -> storeAs("bob").readSimpleConversationLog(CONVERSATION, false, false, null));
        }

        @Test
        @DisplayName("the raw document, and every owner-only read such as the log and the MCP tools, stay closed to a reviewer")
        void ownerOnlyReads() {
            assertThrows(ForbiddenException.class, () -> storeAs("bob").readRawConversationLog(CONVERSATION));
            assertThrows(ForbiddenException.class, () -> guardOf("bob", descriptors, memories).requireConversationOwner(CONVERSATION));
        }

        @Test
        @DisplayName("the owner and an administrator still see everything")
        void ownerAndAdminSeeEverything() throws Exception {
            for (var store : List.of(storeAs("alice"), storeAs("root", "eddi-admin"))) {
                var read = store.readSimpleConversationLog(CONVERSATION, false, false, null);
                assertEquals(3, read.getConversationOutputs().size());
                assertNull(read.getWithheldStepCount());
                assertNull(read.getReviewedStepIndexes());
                assertTrue(read.getConversationProperties().containsKey("salary"));
                var row = list(store, null).getFirst();
                assertEquals(SECRET, row.getTitle());
                assertEquals(3, row.getConversationStepSize());
            }
        }

        @Test
        @DisplayName("one that started on the reviewing version is open in full, title included")
        void startedOnReviewingVersion() throws Exception {
            stored = memory(2, new Turn("first", 2), new Turn("second", 2));

            assertEquals(2, storeAs("bob").readSimpleConversationLog(CONVERSATION, false, false, null).getConversationOutputs().size());
            assertEquals(SECRET, list(storeAs("bob"), null).getFirst().getTitle());
        }

        @Test
        @DisplayName("withholds a turn without a recorded version, and one rerun on v2 after it was written to v1")
        void unknownAndRerunTurnsWithheld() throws Exception {
            stored = memory(2, new Turn(SECRET, null), Turn.rerun(SECRET, 2, 1), new Turn("hello on v2", 2));

            var read = storeAs("bob").readSimpleConversationLog(CONVERSATION, false, false, null);

            assertEquals(1, read.getConversationOutputs().size());
            assertFalse(json(read).contains(SECRET), json(read));
        }

        @Test
        @DisplayName("outputs that cannot be matched to steps are withheld altogether")
        void driftedDocument() throws Exception {
            stored.getConversationOutputs().removeLast();

            var read = storeAs("bob").readSimpleConversationLog(CONVERSATION, false, false, null);

            assertTrue(read.getConversationOutputs().isEmpty());
            assertFalse(json(read).contains(SECRET), json(read));
        }

        @Test
        @DisplayName("a pending approval of a withheld turn is withheld with it")
        void pendingApprovalOfWithheldTurn() throws Exception {
            stored = memory(1, new Turn("hello on v2", 2), new Turn(SECRET, 1));
            stored.setConversationState(ConversationState.AWAITING_HUMAN);
            stored.setHitlPausedAt(Instant.now());
            stored.setHitlPauseType("TOOL_CALL");

            var read = storeAs("bob").readSimpleConversationLog(CONVERSATION, false, true, null);

            assertNull(read.getHitlPausedAt());
            assertNull(read.getHitlPauseType());
            assertFalse(json(read).contains(SECRET), json(read));
        }
    }

    @Nested
    @DisplayName("the conversation guard")
    class Guard {

        private IConversationDescriptorStore descriptors;
        private IConversationMemoryStore memories;
        private ConversationAccessGuard sut;

        @BeforeEach
        void setUp() throws Exception {
            descriptors = mock(IConversationDescriptorStore.class);
            memories = mock(IConversationMemoryStore.class);
            when(memories.loadStepAgentVersions(any())).thenCallRealMethod();
            sut = guardOf("bob", descriptors, memories);
        }

        private void conversation(URI agentResource, Integer... stepVersions) throws Exception {
            var descriptor = new ConversationDescriptor();
            descriptor.setUserId("alice");
            descriptor.setAgentResource(agentResource);
            when(descriptors.readDescriptor(anyString(), eq(0))).thenReturn(descriptor);
            when(memories.loadConversationMemorySnapshot("c1"))
                    .thenReturn(memory(2, Arrays.stream(stepVersions).map(v -> new Turn("hi", v)).toArray(Turn[]::new)));
        }

        @Test
        @DisplayName("decides on the versions the turns ran on, never on the one the descriptor names now")
        void descriptorVersionDecidesNothing() throws Exception {
            conversation(AGENT_V2, 1, 1);
            assertThrows(ForbiddenException.class, () -> sut.requireConversationRead("c1"), "moved (upgradeconversations), no turn on v2 yet");

            conversation(AGENT_V2, 1, 2);
            assertTrue(sut.requireConversationRead("c1").review());

            conversation(AGENT_V1, 2, 1);
            assertTrue(sut.requireConversationRead("c1").review(), "rolled back: the v2 turn stays reviewable");

            conversation(AGENT_V2, (Integer) null);
            assertThrows(ForbiddenException.class, () -> sut.requireConversationRead("c1"), "no recorded version, no review");
        }

        @Test
        @DisplayName("refuses when the turns cannot be read")
        void unreadableTurnsRefuse() throws Exception {
            conversation(AGENT_V2, 2);
            doThrow(new ResourceStoreException("down")).when(memories).loadStepAgentVersions(any());

            assertThrows(ForbiddenException.class, () -> sut.requireConversationRead("c1"));
        }

        @Test
        @DisplayName("lets a maintainer read somebody else's conversation on a reviewed version")
        void readerAdmitted() throws Exception {
            conversation(AGENT_V2, 2);

            assertEquals("alice", sut.requireConversationReader("c1"));
            assertTrue(sut.requireConversationRead("c1").review(), "admitted as a reviewer, so read surfaces show less");
        }

        @Test
        @DisplayName("keeps every other conversation private")
        void othersStayPrivate() throws Exception {
            conversation(AGENT_V1, 1);

            assertThrows(ForbiddenException.class, () -> sut.requireConversationReader("c1"));
        }

        /**
         * A legacy descriptor that records neither owner nor agent: the listing
         * resolves both from the conversation memory and lists it for a reviewer, so
         * opening it must resolve them the same way (list-then-read).
         */
        private void legacyConversation(String agentId, Integer agentVersion) throws Exception {
            when(descriptors.readDescriptor(anyString(), eq(0))).thenReturn(new ConversationDescriptor());
            when(memories.loadListingSummaries(any())).thenReturn(Map.of("c1",
                    new ConversationListingSummary("c1", "alice", Deployment.Environment.production, ConversationState.READY, agentId,
                            agentVersion, 1)));
            when(memories.loadConversationMemorySnapshot("c1")).thenReturn(memory(agentVersion, new Turn("hi", agentVersion)));
        }

        @Test
        @DisplayName("opens a legacy conversation the listing showed, resolving its agent and owner from memory")
        void legacyDescriptorReadable() throws Exception {
            legacyConversation(AGENT, 2);

            var read = sut.requireConversationRead("c1");
            assertTrue(read.review());
            assertEquals("alice", read.ownerId());
        }

        @Test
        @DisplayName("keeps the version-specific check for a legacy conversation")
        void legacyDescriptorKeepsVersionCheck() throws Exception {
            legacyConversation(AGENT, 1);
            assertThrows(ForbiddenException.class, () -> sut.requireConversationRead("c1"));

            legacyConversation(AGENT, null);
            assertThrows(ForbiddenException.class, () -> sut.requireConversationRead("c1"), "no recorded version, no review");
        }

        @Test
        @DisplayName("a legacy conversation stays owner-only for writes")
        void legacyDescriptorReadOnly() throws Exception {
            legacyConversation(AGENT, 2);

            assertThrows(ForbiddenException.class, () -> sut.requireConversationOwner("c1"));
        }

        @Test
        @DisplayName("never extends to acting on the conversation")
        void readOnly() throws Exception {
            conversation(AGENT_V2, 2);

            assertThrows(ForbiddenException.class, () -> sut.requireConversationOwner("c1"),
                    "owner-only paths — continue, delete — must stay owner-only");
        }
    }

    @Nested
    @DisplayName("the chat profile")
    class Profile {

        @Test
        @DisplayName("carries the notice for the deployed version, so the chat can show it before the first message")
        void carriesNotice() throws Exception {
            var descriptorStore = mock(IDocumentDescriptorStore.class);
            var descriptor = new DocumentDescriptor();
            descriptor.setName("Support Agent");
            when(descriptorStore.readCurrentDescriptor(AGENT)).thenReturn(descriptor);
            var factory = mock(IAgentFactory.class);
            var deployed = mock(IAgent.class);
            when(deployed.getAgentVersion()).thenReturn(2);
            when(factory.getLatestReadyAgent(Deployment.Environment.production, AGENT)).thenReturn(deployed);

            IRestAgentProfile.AgentProfile profile = new RestAgentProfile(guard, descriptorStore, factory, policy,
                    new ConversationRatingPolicy(agentStore)).readProfile(AGENT,
                            Deployment.Environment.production);

            assertEquals("Support Agent", profile.name());
            assertEquals(ConversationReviewPolicy.DEFAULT_NOTICE, profile.reviewNotice());
            verify(guard).requireAgentUseAccess(AGENT);
        }

        @Test
        @DisplayName("tells the person chatting when a sample of the tool calls is read, without conversation review")
        void carriesSamplingNotice() throws Exception {
            when(agentStore.read(AGENT, 3)).thenReturn(sampling(false, 1.0, true));
            var factory = mock(IAgentFactory.class);
            var deployed = mock(IAgent.class);
            when(deployed.getAgentVersion()).thenReturn(3);
            when(factory.getLatestReadyAgent(Deployment.Environment.production, AGENT)).thenReturn(deployed);

            var profile = new RestAgentProfile(guard, mock(IDocumentDescriptorStore.class), factory, policy, new ConversationRatingPolicy(agentStore))
                    .readProfile(AGENT, null);

            assertEquals(ConversationReviewPolicy.samplingNotice(true, true), profile.reviewNotice());
        }

        @Test
        @DisplayName("says nothing when the deployed version does not review")
        void noNotice() throws Exception {
            var factory = mock(IAgentFactory.class);
            var deployed = mock(IAgent.class);
            when(deployed.getAgentVersion()).thenReturn(1);
            when(factory.getLatestReadyAgent(Deployment.Environment.production, AGENT)).thenReturn(deployed);

            var profile = new RestAgentProfile(guard, mock(IDocumentDescriptorStore.class), factory, policy, new ConversationRatingPolicy(agentStore))
                    .readProfile(AGENT, null);

            assertNull(profile.reviewNotice());
        }
    }
}
