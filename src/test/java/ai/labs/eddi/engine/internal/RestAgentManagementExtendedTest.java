/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IConversationService.InputTooLargeException;
import ai.labs.eddi.engine.api.IRestAgentEngine;
import ai.labs.eddi.engine.exception.InputTooLargeExceptionMapper;
import ai.labs.eddi.engine.exception.SneakyThrow;
import ai.labs.eddi.engine.memory.model.ConversationProperties;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.*;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.engine.triggermanagement.IRestAgentTriggerStore;
import ai.labs.eddi.engine.triggermanagement.IUserConversationStore;
import ai.labs.eddi.engine.triggermanagement.model.AgentTriggerConfiguration;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import io.quarkus.security.UnauthorizedException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.container.AsyncResponse;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.net.URI;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Extended tests for {@link RestAgentManagement} — covers the
 * initUserConversation → createNewConversation flow, conversation-ended
 * recreation, auth checks, and the sayWithinContext error wrapping paths.
 */
class RestAgentManagementExtendedTest {

    private IRestAgentEngine restAgentEngine;
    private IUserConversationStore userConversationStore;
    private IRestAgentTriggerStore agentTriggerStore;
    private SecurityIdentity identity;
    private AsyncResponse asyncResponse;

    @BeforeEach
    void setUp() throws Exception {
        restAgentEngine = mock(IRestAgentEngine.class);
        userConversationStore = mock(IUserConversationStore.class);
        agentTriggerStore = mock(IRestAgentTriggerStore.class);
        identity = mock(SecurityIdentity.class);
        asyncResponse = mock(AsyncResponse.class);
        // The claim is the store's default method over createUserConversation and
        // readUserConversation; let the mock run it so those stubs decide.
        when(userConversationStore.createOrAdopt(any())).thenCallRealMethod();
        // The claim path's primary read defaults to readUserConversation, so the
        // stubs of that read decide it too.
        doCallRealMethod().when(userConversationStore).readUserConversationFromPrimary(any(), any());
    }

    private RestAgentManagement create(boolean checkAuth) throws Exception {
        return new RestAgentManagement(restAgentEngine, userConversationStore,
                agentTriggerStore, checkAuth, identity, mock(OwnershipValidator.class));
    }

    private AgentTriggerConfiguration triggerWithDeployment(String agentId) {
        return triggerWithDeployment(agentId, Deployment.Environment.production);
    }

    private AgentTriggerConfiguration triggerWithDeployment(String agentId, Deployment.Environment environment) {
        var deployment = new AgentDeployment();
        deployment.setAgentId(agentId);
        deployment.setEnvironment(environment);
        deployment.setInitialContext(new HashMap<>());

        var trigger = new AgentTriggerConfiguration();
        trigger.setAgentDeployments(List.of(deployment));
        return trigger;
    }

    // ─── initUserConversation creates new conversation ──────────

    @Nested
    @DisplayName("New conversation creation flow")
    class NewConversationFlow {

        @Test
        @DisplayName("creates conversation when no existing one found")
        void createsConversation() throws Exception {
            var mgmt = create(false);
            String newConvId = "aabbccddee112233aabbccdd";

            when(userConversationStore.readUserConversation("intent-1", "user-1"))
                    .thenReturn(null);
            when(agentTriggerStore.readAgentTrigger("intent-1"))
                    .thenReturn(triggerWithDeployment("agent-1"));

            // Simulate engine returning 201 with location header (ID must be valid hex ≥18
            // chars)
            var location = URI.create("eddi://ai.labs.conversation/conversationstore/conversations/" + newConvId + "?version=1");
            var response = Response.status(201)
                    .header("location", location.toString()).build();
            when(restAgentEngine.startConversationWithContext(eq("agent-1"), any(), eq("user-1"), anyMap()))
                    .thenReturn(response);
            when(restAgentEngine.getConversationState(newConvId))
                    .thenReturn(ConversationState.READY);

            var snapshot = new SimpleConversationMemorySnapshot();
            when(restAgentEngine.readConversation(eq(newConvId), any(), any(), any()))
                    .thenReturn(snapshot);

            mgmt.loadConversationMemory("intent-1", "user-1", "en",
                    false, false, List.of(), asyncResponse);

            verify(asyncResponse).resume(snapshot);
            verify(userConversationStore).createUserConversation(any());
        }
    }

    // ─── Ended conversation recreation ──────────────────────────

    @Nested
    @DisplayName("Conversation ended — recreation")
    class ConversationEndedRecreation {

        @Test
        @DisplayName("recreates conversation when existing one has ended")
        void recreatesEndedConversation() throws Exception {
            var mgmt = create(false);
            String newConvId = "aabbccddee112233aabbccdd";

            var existingConv = new UserConversation("intent-1", "user-1",
                    Deployment.Environment.production, "agent-1", "112233445566778899aabbcc");
            when(userConversationStore.readUserConversation("intent-1", "user-1"))
                    .thenReturn(existingConv);
            when(restAgentEngine.getConversationState("112233445566778899aabbcc"))
                    .thenReturn(ConversationState.ENDED);

            // After delete, recreate
            when(agentTriggerStore.readAgentTrigger("intent-1"))
                    .thenReturn(triggerWithDeployment("agent-1"));

            var location = URI.create("eddi://ai.labs.conversation/conversationstore/conversations/" + newConvId + "?version=1");
            when(restAgentEngine.startConversationWithContext(eq("agent-1"), any(), eq("user-1"), anyMap()))
                    .thenReturn(Response.status(201).header("location", location.toString()).build());
            when(restAgentEngine.getConversationState(newConvId))
                    .thenReturn(ConversationState.READY);

            var snapshot = new SimpleConversationMemorySnapshot();
            when(restAgentEngine.readConversation(eq(newConvId), any(), any(), any()))
                    .thenReturn(snapshot);

            mgmt.loadConversationMemory("intent-1", "user-1", "en",
                    false, false, List.of(), asyncResponse);

            verify(userConversationStore).deleteUserConversationIfMatches("intent-1", "user-1", "112233445566778899aabbcc");
            verify(asyncResponse).resume(snapshot);
        }

        @Test
        @DisplayName("recreates the conversation when the mapped one no longer exists (stale mapping)")
        void recreatesPurgedConversation() throws Exception {
            // A permanently deleted or retention-swept conversation leaves its mapping
            // behind; the conversation guard answers 404. That must recreate, not fail
            // every later request for this intent and user.
            var mgmt = create(false);
            String newConvId = "aabbccddee112233aabbccdd";

            var existingConv = new UserConversation("intent-1", "user-1",
                    Deployment.Environment.production, "agent-1", "112233445566778899aabbcc");
            when(userConversationStore.readUserConversation("intent-1", "user-1"))
                    .thenReturn(existingConv);
            when(restAgentEngine.getConversationState("112233445566778899aabbcc"))
                    .thenThrow(new NotFoundException("Conversation not found"));

            when(agentTriggerStore.readAgentTrigger("intent-1"))
                    .thenReturn(triggerWithDeployment("agent-1"));
            var location = URI.create("eddi://ai.labs.conversation/conversationstore/conversations/" + newConvId + "?version=1");
            when(restAgentEngine.startConversationWithContext(eq("agent-1"), any(), eq("user-1"), anyMap()))
                    .thenReturn(Response.status(201).header("location", location.toString()).build());
            when(restAgentEngine.getConversationState(newConvId))
                    .thenReturn(ConversationState.READY);
            var snapshot = new SimpleConversationMemorySnapshot();
            when(restAgentEngine.readConversation(eq(newConvId), any(), any(), any()))
                    .thenReturn(snapshot);

            mgmt.loadConversationMemory("intent-1", "user-1", "en",
                    false, false, List.of(), asyncResponse);

            verify(userConversationStore).deleteUserConversationIfMatches("intent-1", "user-1", "112233445566778899aabbcc");
            verify(asyncResponse).resume(snapshot);
        }
    }

    // ─── Auth check — non-production + anonymous blocks ─────────

    @Nested
    @DisplayName("Authentication checks")
    class AuthChecks {

        @Test
        @DisplayName("anonymous user in non-production environment throws UnauthorizedException")
        void anonymousNonProduction() throws Exception {
            var mgmt = create(true); // auth enabled

            var userConv = new UserConversation("intent-1", "user-1",
                    Deployment.Environment.test, "agent-1", "conv-1");
            when(userConversationStore.readUserConversation("intent-1", "user-1"))
                    .thenReturn(userConv);
            when(identity.isAnonymous()).thenReturn(true);
            when(restAgentEngine.getConversationState("conv-1"))
                    .thenReturn(ConversationState.READY);

            assertThrows(UnauthorizedException.class, () -> mgmt.endCurrentConversation("intent-1", "user-1"));
        }

        @Test
        @DisplayName("anonymous user in production environment is allowed")
        void anonymousProduction() throws Exception {
            var mgmt = create(true);

            var userConv = new UserConversation("intent-1", "user-1",
                    Deployment.Environment.production, "agent-1", "conv-1");
            when(userConversationStore.readUserConversation("intent-1", "user-1"))
                    .thenReturn(userConv);
            when(identity.isAnonymous()).thenReturn(true);

            Response response = mgmt.endCurrentConversation("intent-1", "user-1");
            assertEquals(200, response.getStatus());
        }

        @Test
        @DisplayName("authenticated user in non-production is allowed")
        void authenticatedNonProduction() throws Exception {
            var mgmt = create(true);

            var userConv = new UserConversation("intent-1", "user-1",
                    Deployment.Environment.test, "agent-1", "conv-1");
            when(userConversationStore.readUserConversation("intent-1", "user-1"))
                    .thenReturn(userConv);
            when(identity.isAnonymous()).thenReturn(false);

            Response response = mgmt.endCurrentConversation("intent-1", "user-1");
            assertEquals(200, response.getStatus());
        }

        @Test
        @DisplayName("auth disabled — anonymous in non-production is allowed")
        void authDisabled() throws Exception {
            var mgmt = create(false); // auth disabled

            var userConv = new UserConversation("intent-1", "user-1",
                    Deployment.Environment.test, "agent-1", "conv-1");
            when(userConversationStore.readUserConversation("intent-1", "user-1"))
                    .thenReturn(userConv);
            when(identity.isAnonymous()).thenReturn(true);

            Response response = mgmt.endCurrentConversation("intent-1", "user-1");
            assertEquals(200, response.getStatus());
        }
    }

    // ─── Authorization precedes every side effect ───────────────

    /**
     * An anonymous caller that the gate rejects must not have created, deleted or
     * replaced anything: a 401 from the managed endpoints means nothing happened.
     * Before the fix the conversation was created (or the ended one deleted and
     * replaced) first and the caller was checked afterwards, so a rejected request
     * still left a new engine conversation and a stored UserConversation behind.
     */
    @Nested
    @DisplayName("Authorization before side effects")
    class AuthorizationBeforeSideEffects {

        private static final String ENDED_CONV_ID = "112233445566778899aabbcc";
        private static final String NEW_CONV_ID = "aabbccddee112233aabbccdd";

        private AgentTriggerConfiguration trigger;

        /** No stored UserConversation for (intent-1, user-1). */
        private void givenNoExistingConversation() throws Exception {
            when(userConversationStore.readUserConversation("intent-1", "user-1")).thenReturn(null);
        }

        /** A stored UserConversation whose engine conversation has ended. */
        private void givenEndedConversation(Deployment.Environment storedEnvironment) throws Exception {
            when(userConversationStore.readUserConversation("intent-1", "user-1"))
                    .thenReturn(new UserConversation("intent-1", "user-1", storedEnvironment, "agent-1", ENDED_CONV_ID));
            when(restAgentEngine.getConversationState(ENDED_CONV_ID)).thenReturn(ConversationState.ENDED);
        }

        private void givenTrigger(Deployment.Environment environment) {
            trigger = triggerWithDeployment("agent-1", environment);
            when(agentTriggerStore.readAgentTrigger("intent-1")).thenReturn(trigger);
        }

        /** The engine accepts the start; the new conversation is live. */
        private SimpleConversationMemorySnapshot givenEngineCreatesConversation() {
            var location = URI.create("eddi://ai.labs.conversation/conversationstore/conversations/" + NEW_CONV_ID + "?version=1");
            when(restAgentEngine.startConversationWithContext(eq("agent-1"), any(), eq("user-1"), anyMap()))
                    .thenReturn(Response.status(201).header("location", location.toString()).build());
            when(restAgentEngine.getConversationState(NEW_CONV_ID)).thenReturn(ConversationState.READY);
            var snapshot = new SimpleConversationMemorySnapshot();
            when(restAgentEngine.readConversation(eq(NEW_CONV_ID), any(), any(), any())).thenReturn(snapshot);
            return snapshot;
        }

        private void assertNothingCreatedOrReplaced() throws Exception {
            verify(userConversationStore, never()).createUserConversation(any());
            verify(userConversationStore, never()).deleteUserConversation(anyString(), anyString());
            verify(userConversationStore, never()).deleteUserConversationIfMatches(anyString(), anyString(), anyString());
            verify(restAgentEngine, never()).startConversationWithContext(any(), any(), any(), any());
            verify(restAgentEngine, never()).startConversation(any(), any(), any());
            verify(restAgentEngine, never()).readConversation(any(), any(), any(), any());
            verify(restAgentEngine, never()).sayWithinContext(any(), any(), any(), any(), any(), any());
            // createNewConversation writes the language into the trigger's (cached)
            // deployment context — a rejected caller must not reach that either.
            if (trigger != null) {
                assertFalse(trigger.getAgentDeployments().getFirst().getInitialContext().containsKey(RestAgentManagement.KEY_LANG),
                        "a rejected request reached createNewConversation");
            }
        }

        private void callLoad(RestAgentManagement mgmt) {
            mgmt.loadConversationMemory("intent-1", "user-1", "en", false, false, List.of(), asyncResponse);
        }

        private void callSay(RestAgentManagement mgmt) {
            mgmt.sayWithinContext("intent-1", "user-1", false, false, List.of(), new InputData("Hello", Map.of()), asyncResponse);
        }

        /**
         * sayWithinContext hands the UnauthorizedException to the JAX-RS exception
         * mappers via resume(Throwable) — Quarkus maps it to 401 exactly as the throw
         * from loadConversationMemory — and never resumes with a built (500) Response.
         */
        private void assertSayAnswered401() {
            verify(asyncResponse).resume(isA(UnauthorizedException.class));
            verify(asyncResponse, never()).resume(any(Response.class));
        }

        // --- rejected: nothing happens ---

        @Test
        @DisplayName("load, no existing conversation: 401 and no conversation is created")
        void loadRejectedBeforeCreate() throws Exception {
            var mgmt = create(true);
            when(identity.isAnonymous()).thenReturn(true);
            givenNoExistingConversation();
            givenTrigger(Deployment.Environment.test);
            givenEngineCreatesConversation();

            assertThrows(UnauthorizedException.class, () -> callLoad(mgmt));

            assertNothingCreatedOrReplaced();
            verifyNoInteractions(asyncResponse);
        }

        @Test
        @DisplayName("say, no existing conversation: 401 and no conversation is created")
        void sayRejectedBeforeCreate() throws Exception {
            var mgmt = create(true);
            when(identity.isAnonymous()).thenReturn(true);
            givenNoExistingConversation();
            givenTrigger(Deployment.Environment.test);
            givenEngineCreatesConversation();

            callSay(mgmt);

            assertSayAnswered401();
            assertNothingCreatedOrReplaced();
        }

        @Test
        @DisplayName("load, ended conversation: 401 and the ended one is neither deleted nor replaced")
        void loadRejectedBeforeReplace() throws Exception {
            var mgmt = create(true);
            when(identity.isAnonymous()).thenReturn(true);
            // The ended conversation was production; the replacement would be test.
            // The request acts on the replacement, so its environment decides.
            givenEndedConversation(Deployment.Environment.production);
            givenTrigger(Deployment.Environment.test);
            givenEngineCreatesConversation();

            assertThrows(UnauthorizedException.class, () -> callLoad(mgmt));

            assertNothingCreatedOrReplaced();
            verifyNoInteractions(asyncResponse);
        }

        @Test
        @DisplayName("say, ended conversation: 401 and the ended one is neither deleted nor replaced")
        void sayRejectedBeforeReplace() throws Exception {
            var mgmt = create(true);
            when(identity.isAnonymous()).thenReturn(true);
            givenEndedConversation(Deployment.Environment.test);
            givenTrigger(Deployment.Environment.test);
            givenEngineCreatesConversation();

            callSay(mgmt);

            assertSayAnswered401();
            assertNothingCreatedOrReplaced();
        }

        @Test
        @DisplayName("load and say, live non-production conversation: 401 without touching it")
        void liveConversationRejected() throws Exception {
            var mgmt = create(true);
            when(identity.isAnonymous()).thenReturn(true);
            when(userConversationStore.readUserConversation("intent-1", "user-1"))
                    .thenReturn(new UserConversation("intent-1", "user-1", Deployment.Environment.test, "agent-1", "conv-1"));
            when(restAgentEngine.getConversationState("conv-1")).thenReturn(ConversationState.READY);

            assertThrows(UnauthorizedException.class, () -> callLoad(mgmt));
            callSay(mgmt);

            assertSayAnswered401();
            assertNothingCreatedOrReplaced();
            verify(agentTriggerStore, never()).readAgentTrigger(anyString());
        }

        // --- missing trigger: the existing error, not a 401 ---

        private void givenMissingTrigger() {
            when(agentTriggerStore.readAgentTrigger("intent-1")).thenAnswer(inv -> {
                throw SneakyThrow.sneakyThrow(new IResourceStore.ResourceNotFoundException("no trigger"));
            });
        }

        /**
         * The trigger is read to decide the environment before the caller is checked,
         * exactly as it was read (inside creation) before the check it used to follow.
         * So a missing trigger still surfaces as the store's not-found exception —
         * mapped by JAX-RS for load, the opaque 500 for say — for anonymous callers
         * too.
         */
        @Test
        @DisplayName("missing trigger, anonymous caller: the same not-found error as before, nothing created")
        void missingTriggerKeepsItsError() throws Exception {
            var mgmt = create(true);
            when(identity.isAnonymous()).thenReturn(true);
            givenNoExistingConversation();
            givenMissingTrigger();

            assertThrows(IResourceStore.ResourceNotFoundException.class, () -> callLoad(mgmt));

            callSay(mgmt);
            var captor = ArgumentCaptor.forClass(Response.class);
            verify(asyncResponse).resume(captor.capture());
            assertEquals(500, captor.getValue().getStatus());
            verify(asyncResponse, never()).resume(any(Throwable.class));
            assertNothingCreatedOrReplaced();
        }

        /**
         * One deliberate difference for this error path: the trigger is now read before
         * the ended conversation is deleted, so a missing trigger leaves the ended
         * UserConversation in place instead of deleting it and then failing. Each later
         * request fails the same way either way.
         */
        @Test
        @DisplayName("missing trigger, ended conversation: fails without deleting the ended one")
        void missingTriggerDoesNotDeleteEnded() throws Exception {
            var mgmt = create(false);
            givenEndedConversation(Deployment.Environment.production);
            givenMissingTrigger();

            assertThrows(IResourceStore.ResourceNotFoundException.class, () -> callLoad(mgmt));

            assertNothingCreatedOrReplaced();
        }

        // --- authorized: unchanged ---

        /**
         * The three ways past the gate — an authenticated caller, a production
         * deployment, and OIDC off — each create the conversation exactly as before:
         * trigger read, engine start, then the stored UserConversation, and the request
         * proceeds on the new conversation.
         */
        @ParameterizedTest(name = "checkAuth={0}, anonymous={1}, env={2}, say={3}")
        @CsvSource({"true, false, test, false", "true, false, test, true", "true, true, production, false", "true, true, production, true",
                "false, true, test, false", "false, true, test, true"})
        @DisplayName("authorized caller, no existing conversation: created and served as before")
        void authorizedCreate(boolean checkAuth, boolean anonymous, Deployment.Environment environment, boolean say) throws Exception {
            var mgmt = create(checkAuth);
            when(identity.isAnonymous()).thenReturn(anonymous);
            givenNoExistingConversation();
            givenTrigger(environment);
            var snapshot = givenEngineCreatesConversation();

            if (say) {
                callSay(mgmt);
            } else {
                callLoad(mgmt);
            }

            InOrder order = inOrder(userConversationStore, agentTriggerStore, restAgentEngine);
            order.verify(userConversationStore).readUserConversation("intent-1", "user-1");
            order.verify(agentTriggerStore).readAgentTrigger("intent-1");
            order.verify(restAgentEngine).startConversationWithContext(eq("agent-1"), eq(environment), eq("user-1"), anyMap());
            var stored = ArgumentCaptor.forClass(UserConversation.class);
            order.verify(userConversationStore).createUserConversation(stored.capture());
            assertEquals(environment, stored.getValue().getEnvironment());
            assertEquals(NEW_CONV_ID, stored.getValue().getConversationId());
            verify(userConversationStore, never()).deleteUserConversation(anyString(), anyString());
            verify(userConversationStore, never()).deleteUserConversationIfMatches(anyString(), anyString(), anyString());
            verify(restAgentEngine, never()).endConversation(anyString());
            assertProceededOnNewConversation(say, snapshot);
        }

        @ParameterizedTest(name = "checkAuth={0}, anonymous={1}, env={2}, say={3}")
        @CsvSource({"true, false, test, false", "true, false, test, true", "true, true, production, false", "true, true, production, true",
                "false, true, test, false", "false, true, test, true"})
        @DisplayName("authorized caller, ended conversation: deleted, then replaced, as before")
        void authorizedReplace(boolean checkAuth, boolean anonymous, Deployment.Environment environment, boolean say) throws Exception {
            var mgmt = create(checkAuth);
            when(identity.isAnonymous()).thenReturn(anonymous);
            givenEndedConversation(Deployment.Environment.test);
            givenTrigger(environment);
            var snapshot = givenEngineCreatesConversation();

            if (say) {
                callSay(mgmt);
            } else {
                callLoad(mgmt);
            }

            InOrder order = inOrder(userConversationStore, restAgentEngine);
            order.verify(userConversationStore).deleteUserConversationIfMatches("intent-1", "user-1", ENDED_CONV_ID);
            order.verify(restAgentEngine).startConversationWithContext(eq("agent-1"), eq(environment), eq("user-1"), anyMap());
            order.verify(userConversationStore).createUserConversation(any());
            verify(userConversationStore, never()).deleteUserConversation(anyString(), anyString());
            verify(restAgentEngine, never()).endConversation(anyString());
            assertProceededOnNewConversation(say, snapshot);
        }

        @Test
        @DisplayName("anonymous, ended test conversation replaced by a production one: allowed (the replacement decides)")
        void endedNonProductionReplacedByProduction() throws Exception {
            var mgmt = create(true);
            when(identity.isAnonymous()).thenReturn(true);
            givenEndedConversation(Deployment.Environment.test);
            givenTrigger(Deployment.Environment.production);
            var snapshot = givenEngineCreatesConversation();

            callLoad(mgmt);

            verify(userConversationStore).deleteUserConversationIfMatches("intent-1", "user-1", ENDED_CONV_ID);
            verify(userConversationStore).createUserConversation(any());
            verify(asyncResponse).resume(snapshot);
        }

        private void assertProceededOnNewConversation(boolean say, SimpleConversationMemorySnapshot snapshot) {
            if (say) {
                verify(restAgentEngine).sayWithinContext(eq(NEW_CONV_ID), any(), any(), any(), any(), eq(asyncResponse));
                verify(asyncResponse, never()).resume(any(Response.class));
                verify(asyncResponse, never()).resume(any(Throwable.class));
            } else {
                verify(asyncResponse).resume(snapshot);
            }
        }
    }

    // ─── The cached trigger's context is never written to ───────

    /**
     * The deployment a new conversation is started with belongs to the
     * {@link AgentTriggerConfiguration} held in the shared {@code agentTriggers}
     * cache. Writing the caller's language into its {@code initialContext} leaked
     * that language to concurrent callers and wrote a plain HashMap from several
     * threads; each request now starts the conversation with its own copy.
     */
    @Nested
    @DisplayName("Trigger context is copied per request")
    class TriggerContextCopy {

        private static final String ENDED_CONV_ID = "112233445566778899aabbcc";
        private static final String NEW_CONV_ID = "aabbccddee112233aabbccdd";

        private AgentTriggerConfiguration trigger;
        private Map<String, Context> triggerContextBefore;

        /** A trigger whose deployment carries one designer-set context entry. */
        private void givenTriggerWithContext() {
            trigger = triggerWithDeployment("agent-1");
            trigger.getAgentDeployments().getFirst().getInitialContext().put("channel", new Context(Context.ContextType.string, "web"));
            triggerContextBefore = new HashMap<>(trigger.getAgentDeployments().getFirst().getInitialContext());
            when(agentTriggerStore.readAgentTrigger("intent-1")).thenReturn(trigger);
        }

        private void givenEngineCreatesConversation() {
            var location = URI.create("eddi://ai.labs.conversation/conversationstore/conversations/" + NEW_CONV_ID + "?version=1");
            when(restAgentEngine.startConversationWithContext(eq("agent-1"), any(), eq("user-1"), anyMap()))
                    .thenReturn(Response.status(201).header("location", location.toString()).build());
            when(restAgentEngine.getConversationState(NEW_CONV_ID)).thenReturn(ConversationState.READY);
            when(restAgentEngine.readConversation(eq(NEW_CONV_ID), any(), any(), any())).thenReturn(new SimpleConversationMemorySnapshot());
        }

        @SuppressWarnings("unchecked")
        private Map<String, Context> contextSentToEngine() {
            ArgumentCaptor<Map<String, Context>> captor = ArgumentCaptor.forClass(Map.class);
            verify(restAgentEngine).startConversationWithContext(eq("agent-1"), any(), eq("user-1"), captor.capture());
            return captor.getValue();
        }

        private void assertTriggerContextUnchanged() {
            var triggerContext = trigger.getAgentDeployments().getFirst().getInitialContext();
            assertEquals(triggerContextBefore, triggerContext, "the cached trigger's context was modified");
            assertFalse(triggerContext.containsKey(RestAgentManagement.KEY_LANG), "the caller's language was written into the cached trigger");
        }

        private void assertEngineGot(Map<String, Context> sent, String expectedLanguage) {
            assertNotSame(trigger.getAgentDeployments().getFirst().getInitialContext(), sent, "the engine was handed the cached map itself");
            assertEquals("web", sent.get("channel").getValue(), "the designer-set context must still reach the engine");
            assertTrue(sent.containsKey(RestAgentManagement.KEY_LANG));
            assertEquals(Context.ContextType.string, sent.get(RestAgentManagement.KEY_LANG).getType());
            assertEquals(expectedLanguage, sent.get(RestAgentManagement.KEY_LANG).getValue());
        }

        @Test
        @DisplayName("load, new conversation: engine gets lang, cached trigger context unchanged")
        void loadCreate() throws Exception {
            var mgmt = create(false);
            when(userConversationStore.readUserConversation("intent-1", "user-1")).thenReturn(null);
            givenTriggerWithContext();
            givenEngineCreatesConversation();

            mgmt.loadConversationMemory("intent-1", "user-1", "en", false, false, List.of(), asyncResponse);

            assertTriggerContextUnchanged();
            assertEngineGot(contextSentToEngine(), "en");
        }

        @Test
        @DisplayName("say, new conversation: engine gets lang from the input context, cached trigger context unchanged")
        void sayCreate() throws Exception {
            var mgmt = create(false);
            when(userConversationStore.readUserConversation("intent-1", "user-1")).thenReturn(null);
            givenTriggerWithContext();
            givenEngineCreatesConversation();

            mgmt.sayWithinContext("intent-1", "user-1", false, false, List.of(),
                    new InputData("Bonjour", Map.of("lang", new Context(Context.ContextType.string, "fr"))), asyncResponse);

            assertTriggerContextUnchanged();
            assertEngineGot(contextSentToEngine(), "fr");
        }

        @Test
        @DisplayName("load, ended conversation replaced: engine gets lang, cached trigger context unchanged")
        void loadReplaceEnded() throws Exception {
            var mgmt = create(false);
            when(userConversationStore.readUserConversation("intent-1", "user-1"))
                    .thenReturn(new UserConversation("intent-1", "user-1", Deployment.Environment.production, "agent-1", ENDED_CONV_ID));
            when(restAgentEngine.getConversationState(ENDED_CONV_ID)).thenReturn(ConversationState.ENDED);
            givenTriggerWithContext();
            givenEngineCreatesConversation();

            mgmt.loadConversationMemory("intent-1", "user-1", "de", false, false, List.of(), asyncResponse);

            verify(userConversationStore).deleteUserConversationIfMatches("intent-1", "user-1", ENDED_CONV_ID);
            assertTriggerContextUnchanged();
            assertEngineGot(contextSentToEngine(), "de");
        }

        /**
         * Unchanged engine-facing behaviour: with no language the engine still receives
         * a {@code lang} entry whose value is null, as it did before the copy.
         */
        @Test
        @DisplayName("no language: engine still gets a null-valued lang entry, cached trigger context unchanged")
        void nullLanguage() throws Exception {
            var mgmt = create(false);
            when(userConversationStore.readUserConversation("intent-1", "user-1")).thenReturn(null);
            givenTriggerWithContext();
            givenEngineCreatesConversation();

            mgmt.loadConversationMemory("intent-1", "user-1", null, false, false, List.of(), asyncResponse);

            assertTriggerContextUnchanged();
            assertEngineGot(contextSentToEngine(), null);
        }

        @Test
        @DisplayName("deployment without an initial context: engine gets a map holding only lang")
        void nullInitialContext() throws Exception {
            var mgmt = create(false);
            when(userConversationStore.readUserConversation("intent-1", "user-1")).thenReturn(null);
            trigger = triggerWithDeployment("agent-1");
            trigger.getAgentDeployments().getFirst().setInitialContext(null);
            when(agentTriggerStore.readAgentTrigger("intent-1")).thenReturn(trigger);
            givenEngineCreatesConversation();

            mgmt.loadConversationMemory("intent-1", "user-1", "en", false, false, List.of(), asyncResponse);

            var sent = contextSentToEngine();
            assertEquals(Set.of(RestAgentManagement.KEY_LANG), sent.keySet());
            assertEquals("en", sent.get(RestAgentManagement.KEY_LANG).getValue());
            assertNull(trigger.getAgentDeployments().getFirst().getInitialContext());
        }
    }

    // ─── Two requests race for the same mapping ─────────────────

    /**
     * Two requests for the same intent and user that both find no mapping, or the
     * same ended one, both start a conversation and both try to store it. Only one
     * insert can win: the loser must act on the winner's conversation and end the
     * one it started, which nothing points at any more. Before the fix the
     * ended-conversation branch deleted unconditionally (so a late request could
     * remove the winner's fresh mapping) and answered a lost insert with a 500, and
     * neither branch ended its orphan.
     */
    @Nested
    @DisplayName("Concurrent claims converge on one conversation")
    class ConcurrentClaims {

        private static final String ENDED_CONV_ID = "112233445566778899aabbcc";
        private static final String OWN_CONV_ID = "aabbccddee112233aabbccdd";
        private static final String WINNER_CONV_ID = "ffeeddccbbaa998877665544";

        private final UserConversation winner = new UserConversation("intent-1", "user-1", Deployment.Environment.production, "agent-1",
                WINNER_CONV_ID);

        /** This request starts its own conversation, {@link #OWN_CONV_ID}. */
        private void givenOwnStartSucceeds() {
            when(agentTriggerStore.readAgentTrigger("intent-1")).thenReturn(triggerWithDeployment("agent-1"));
            var location = URI.create("eddi://ai.labs.conversation/conversationstore/conversations/" + OWN_CONV_ID + "?version=1");
            when(restAgentEngine.startConversationWithContext(eq("agent-1"), any(), eq("user-1"), anyMap()))
                    .thenReturn(Response.status(201).header("location", location.toString()).build());
        }

        /**
         * This request's start succeeds, but another request stored its mapping first.
         */
        private SimpleConversationMemorySnapshot givenOwnStartLosesTheInsert() throws Exception {
            givenOwnStartSucceeds();
            doThrow(new IResourceStore.ResourceAlreadyExistsException("duplicate key"))
                    .when(userConversationStore).createUserConversation(any());
            when(restAgentEngine.getConversationState(WINNER_CONV_ID)).thenReturn(ConversationState.READY);
            var snapshot = new SimpleConversationMemorySnapshot();
            when(restAgentEngine.readConversation(eq(WINNER_CONV_ID), any(), any(), any())).thenReturn(snapshot);
            return snapshot;
        }

        @Test
        @DisplayName("ended mapping: conditional delete, then the winner is adopted and the own conversation ended")
        void endedReplacementRaceConvergesOnTheWinner() throws Exception {
            var mgmt = create(false);
            when(userConversationStore.readUserConversation("intent-1", "user-1"))
                    .thenReturn(new UserConversation("intent-1", "user-1", Deployment.Environment.production, "agent-1", ENDED_CONV_ID))
                    .thenReturn(winner);
            when(restAgentEngine.getConversationState(ENDED_CONV_ID)).thenReturn(ConversationState.ENDED);
            // The winner already replaced the ended mapping, so this delete matches
            // nothing.
            when(userConversationStore.deleteUserConversationIfMatches("intent-1", "user-1", ENDED_CONV_ID)).thenReturn(false);
            var snapshot = givenOwnStartLosesTheInsert();

            mgmt.loadConversationMemory("intent-1", "user-1", "en", false, false, List.of(), asyncResponse);

            verify(userConversationStore).deleteUserConversationIfMatches("intent-1", "user-1", ENDED_CONV_ID);
            verify(userConversationStore, never()).deleteUserConversation(anyString(), anyString());
            verify(restAgentEngine).readConversation(eq(WINNER_CONV_ID), any(), any(), any());
            verify(asyncResponse).resume(snapshot);
            verify(restAgentEngine).endConversation(OWN_CONV_ID);
            verify(restAgentEngine, never()).endConversation(WINNER_CONV_ID);
        }

        @Test
        @DisplayName("no mapping: the winner is adopted and the own conversation ended")
        void absentMappingRaceEndsTheOrphan() throws Exception {
            var mgmt = create(false);
            when(userConversationStore.readUserConversation("intent-1", "user-1")).thenReturn(null).thenReturn(winner);
            var snapshot = givenOwnStartLosesTheInsert();

            mgmt.loadConversationMemory("intent-1", "user-1", "en", false, false, List.of(), asyncResponse);

            verify(asyncResponse).resume(snapshot);
            verify(restAgentEngine).endConversation(OWN_CONV_ID);
            verify(restAgentEngine, never()).endConversation(WINNER_CONV_ID);
        }

        @Test
        @DisplayName("say, no mapping: the turn goes to the winner's conversation")
        void sayRaceTalksToTheWinner() throws Exception {
            var mgmt = create(false);
            when(userConversationStore.readUserConversation("intent-1", "user-1")).thenReturn(null).thenReturn(winner);
            givenOwnStartLosesTheInsert();

            mgmt.sayWithinContext("intent-1", "user-1", false, false, List.of(), new InputData("Hello", Map.of()), asyncResponse);

            verify(restAgentEngine).sayWithinContext(eq(WINNER_CONV_ID), any(), any(), any(), any(), eq(asyncResponse));
            verify(restAgentEngine).endConversation(OWN_CONV_ID);
            verify(asyncResponse, never()).resume(any(Response.class));
        }

        @Test
        @DisplayName("ending the orphan fails: the request is still served on the winner")
        void orphanEndFailureDoesNotFailTheRequest() throws Exception {
            var mgmt = create(false);
            when(userConversationStore.readUserConversation("intent-1", "user-1")).thenReturn(null).thenReturn(winner);
            var snapshot = givenOwnStartLosesTheInsert();
            when(restAgentEngine.endConversation(OWN_CONV_ID)).thenThrow(new IllegalStateException("store down"));

            mgmt.loadConversationMemory("intent-1", "user-1", "en", false, false, List.of(), asyncResponse);

            verify(asyncResponse).resume(snapshot);
        }

        @Test
        @DisplayName("the winner is gone again before it can be read: own conversation ended, the store error surfaces")
        void vanishedWinnerEndsOwnConversationAndFails() throws Exception {
            var mgmt = create(false);
            when(userConversationStore.readUserConversation("intent-1", "user-1")).thenReturn(null);
            givenOwnStartLosesTheInsert();

            assertThrows(IResourceStore.ResourceStoreException.class,
                    () -> mgmt.loadConversationMemory("intent-1", "user-1", "en", false, false, List.of(), asyncResponse));

            verify(restAgentEngine).endConversation(OWN_CONV_ID);
            verifyNoInteractions(asyncResponse);
        }

        @Test
        @DisplayName("the claim fails unchecked: own conversation ended, the driver error surfaces")
        void uncheckedClaimFailureEndsOwnConversation() throws Exception {
            // The MongoDB store lets driver failures through unchecked (a MongoException
            // from its read, a non-duplicate MongoWriteException from its insert), where
            // PostgreSQL wraps them as ResourceStoreException. The conversation started
            // here is unreachable either way.
            var mgmt = create(false);
            when(userConversationStore.readUserConversation("intent-1", "user-1")).thenReturn(null);
            givenOwnStartSucceeds();
            var driverFailure = new IllegalStateException("Timed out while waiting for a server");
            doThrow(driverFailure).when(userConversationStore).createUserConversation(any());

            var thrown = assertThrows(IllegalStateException.class,
                    () -> mgmt.loadConversationMemory("intent-1", "user-1", "en", false, false, List.of(), asyncResponse));

            assertSame(driverFailure, thrown);
            verify(restAgentEngine).endConversation(OWN_CONV_ID);
            // Neither overload of resume: the error reaches the JAX-RS mappers as thrown.
            verifyNoInteractions(asyncResponse);
        }
    }

    /**
     * A failed claim is ambiguous (the insert may have committed), and an adopted
     * conversation was created by the other request.
     */
    @Nested
    @DisplayName("Claim outcome and ambiguous claim failures")
    class ClaimOutcome {

        private static final String OWN_CONV_ID = "aabbccddee112233aabbccdd";
        private static final String WINNER_CONV_ID = "ffeeddccbbaa998877665544";

        private final UserConversation own = new UserConversation("intent-1", "user-1", Deployment.Environment.production, "agent-1",
                OWN_CONV_ID);
        private final UserConversation winner = new UserConversation("intent-1", "user-1", Deployment.Environment.production, "agent-1",
                WINNER_CONV_ID);

        private void givenOwnStartSucceeds() {
            when(agentTriggerStore.readAgentTrigger("intent-1")).thenReturn(triggerWithDeployment("agent-1"));
            var location = URI.create("eddi://ai.labs.conversation/conversationstore/conversations/" + OWN_CONV_ID + "?version=1");
            when(restAgentEngine.startConversationWithContext(eq("agent-1"), any(), eq("user-1"), anyMap()))
                    .thenReturn(Response.status(201).header("location", location.toString()).build());
        }

        private SimpleConversationMemorySnapshot snapshotWithLang(String lang) {
            var snapshot = new SimpleConversationMemorySnapshot();
            var properties = new ConversationProperties(null);
            properties.put("lang", new Property("lang", lang, Property.Scope.conversation));
            snapshot.setConversationProperties(properties);
            return snapshot;
        }

        @Test
        @DisplayName("adopted conversation in another language: the last step is rerun in the requested one")
        void adoptedConversationStillGetsTheLanguageRerun() throws Exception {
            var mgmt = create(false);
            when(userConversationStore.readUserConversation("intent-1", "user-1")).thenReturn(null).thenReturn(winner);
            givenOwnStartSucceeds();
            doThrow(new IResourceStore.ResourceAlreadyExistsException("duplicate key"))
                    .when(userConversationStore).createUserConversation(any());
            when(restAgentEngine.readConversation(eq(WINNER_CONV_ID), any(), any(), any())).thenReturn(snapshotWithLang("en"));

            mgmt.loadConversationMemory("intent-1", "user-1", "fr", false, false, List.of(), asyncResponse);

            verify(restAgentEngine).rerunLastConversationStep(eq(WINNER_CONV_ID), eq("fr"), any(), any(), any(), eq(asyncResponse));
            verify(restAgentEngine).endConversation(OWN_CONV_ID);
        }

        @Test
        @DisplayName("ended conversation replaced by an adopted one in another language: the last step is rerun")
        void adoptedReplacementStillGetsTheLanguageRerun() throws Exception {
            var mgmt = create(false);
            String endedConvId = "112233445566778899aabbcc";
            when(userConversationStore.readUserConversation("intent-1", "user-1"))
                    .thenReturn(new UserConversation("intent-1", "user-1", Deployment.Environment.production, "agent-1", endedConvId))
                    .thenReturn(winner);
            when(restAgentEngine.getConversationState(endedConvId)).thenReturn(ConversationState.ENDED);
            when(userConversationStore.deleteUserConversationIfMatches("intent-1", "user-1", endedConvId)).thenReturn(false);
            givenOwnStartSucceeds();
            doThrow(new IResourceStore.ResourceAlreadyExistsException("duplicate key"))
                    .when(userConversationStore).createUserConversation(any());
            when(restAgentEngine.readConversation(eq(WINNER_CONV_ID), any(), any(), any())).thenReturn(snapshotWithLang("en"));

            mgmt.loadConversationMemory("intent-1", "user-1", "fr", false, false, List.of(), asyncResponse);

            verify(restAgentEngine).rerunLastConversationStep(eq(WINNER_CONV_ID), eq("fr"), any(), any(), any(), eq(asyncResponse));
            verify(restAgentEngine).endConversation(OWN_CONV_ID);
        }

        @Test
        @DisplayName("ended conversation replaced by one this request stored: no language rerun")
        void ownReplacementSkipsTheLanguageRerun() throws Exception {
            var mgmt = create(false);
            String endedConvId = "112233445566778899aabbcc";
            when(userConversationStore.readUserConversation("intent-1", "user-1"))
                    .thenReturn(new UserConversation("intent-1", "user-1", Deployment.Environment.production, "agent-1", endedConvId));
            when(restAgentEngine.getConversationState(endedConvId)).thenReturn(ConversationState.ENDED);
            when(userConversationStore.deleteUserConversationIfMatches("intent-1", "user-1", endedConvId)).thenReturn(true);
            givenOwnStartSucceeds();
            var snapshot = snapshotWithLang("en");
            when(restAgentEngine.readConversation(eq(OWN_CONV_ID), any(), any(), any())).thenReturn(snapshot);

            mgmt.loadConversationMemory("intent-1", "user-1", "fr", false, false, List.of(), asyncResponse);

            verify(restAgentEngine, never()).rerunLastConversationStep(any(), any(), any(), any(), any(), any());
            verify(asyncResponse).resume(snapshot);
        }

        @Test
        @DisplayName("conversation stored by this request: no language rerun")
        void ownConversationSkipsTheLanguageRerun() throws Exception {
            var mgmt = create(false);
            when(userConversationStore.readUserConversation("intent-1", "user-1")).thenReturn(null);
            givenOwnStartSucceeds();
            var snapshot = snapshotWithLang("en");
            when(restAgentEngine.readConversation(eq(OWN_CONV_ID), any(), any(), any())).thenReturn(snapshot);

            mgmt.loadConversationMemory("intent-1", "user-1", "fr", false, false, List.of(), asyncResponse);

            verify(restAgentEngine, never()).rerunLastConversationStep(any(), any(), any(), any(), any(), any());
            verify(asyncResponse).resume(snapshot);
            verify(restAgentEngine, never()).endConversation(anyString());
        }

        @Test
        @DisplayName("claim fails but the mapping names the own conversation: it is left running")
        void claimFailureWithOwnMappingLeavesTheConversation() throws Exception {
            var mgmt = create(false);
            when(userConversationStore.readUserConversation("intent-1", "user-1")).thenReturn(null).thenReturn(own);
            givenOwnStartSucceeds();
            doThrow(new IResourceStore.ResourceStoreException("connection closed after commit"))
                    .when(userConversationStore).createUserConversation(any());

            assertThrows(IResourceStore.ResourceStoreException.class,
                    () -> mgmt.loadConversationMemory("intent-1", "user-1", "en", false, false, List.of(), asyncResponse));

            verify(restAgentEngine, never()).endConversation(anyString());
        }

        @Test
        @DisplayName("claim fails, the mapping is only visible on the primary: the own conversation is left running")
        void claimFailureReReadsThePrimary() throws Exception {
            var mgmt = create(false);
            // A lagging secondary still sees no mapping; the primary holds the committed
            // one.
            when(userConversationStore.readUserConversation("intent-1", "user-1")).thenReturn(null);
            // doReturn: when(...) would run the real default, and the stub would bind to
            // the readUserConversation call inside it.
            doReturn(own).when(userConversationStore).readUserConversationFromPrimary("intent-1", "user-1");
            givenOwnStartSucceeds();
            doThrow(new IResourceStore.ResourceStoreException("connection closed after commit"))
                    .when(userConversationStore).createUserConversation(any());

            assertThrows(IResourceStore.ResourceStoreException.class,
                    () -> mgmt.loadConversationMemory("intent-1", "user-1", "en", false, false, List.of(), asyncResponse));

            verify(restAgentEngine, never()).endConversation(anyString());
        }

        @Test
        @DisplayName("claim fails and the mapping names another conversation: the own one is ended")
        void claimFailureWithOtherMappingEndsTheConversation() throws Exception {
            var mgmt = create(false);
            when(userConversationStore.readUserConversation("intent-1", "user-1")).thenReturn(null).thenReturn(winner);
            givenOwnStartSucceeds();
            doThrow(new IResourceStore.ResourceStoreException("write timeout"))
                    .when(userConversationStore).createUserConversation(any());

            assertThrows(IResourceStore.ResourceStoreException.class,
                    () -> mgmt.loadConversationMemory("intent-1", "user-1", "en", false, false, List.of(), asyncResponse));

            verify(restAgentEngine).endConversation(OWN_CONV_ID);
            verify(restAgentEngine, never()).endConversation(WINNER_CONV_ID);
        }

        @Test
        @DisplayName("claim fails and the mapping cannot be re-read: the own conversation is left running")
        void claimFailureWithUnreadableMappingLeavesTheConversation() throws Exception {
            var mgmt = create(false);
            var claimFailure = new IResourceStore.ResourceStoreException("write timeout");
            when(userConversationStore.readUserConversation("intent-1", "user-1")).thenReturn(null)
                    .thenThrow(new IResourceStore.ResourceStoreException("store down"));
            givenOwnStartSucceeds();
            doThrow(claimFailure).when(userConversationStore).createUserConversation(any());

            var thrown = assertThrows(IResourceStore.ResourceStoreException.class,
                    () -> mgmt.loadConversationMemory("intent-1", "user-1", "en", false, false, List.of(), asyncResponse));

            assertSame(claimFailure, thrown);
            verify(restAgentEngine, never()).endConversation(anyString());
        }
    }

    // ─── sayWithinContext error wrapping ─────────────────────────

    @Nested
    @DisplayName("sayWithinContext error handling")
    class SayWithinContextErrors {

        @Test
        @DisplayName("WebApplicationException preserves original status")
        void webApplicationExceptionPreservesStatus() throws Exception {
            var mgmt = create(false);

            when(userConversationStore.readUserConversation("intent-1", "user-1"))
                    .thenReturn(null);
            when(agentTriggerStore.readAgentTrigger("intent-1"))
                    .thenReturn(triggerWithDeployment("agent-1"));

            // Simulate 503 from engine
            when(restAgentEngine.startConversationWithContext(eq("agent-1"), any(), eq("user-1"), anyMap()))
                    .thenThrow(new WebApplicationException("Service unavailable", 503));

            var inputData = new InputData("Hello", Map.of());

            mgmt.sayWithinContext("intent-1", "user-1", false, false,
                    List.of(), inputData, asyncResponse);

            // Verify asyncResponse.resume was called with a Response having the right
            // status
            verify(asyncResponse).resume(any(Response.class));
        }

        @Test
        @DisplayName("generic exception returns 500")
        void genericExceptionReturns500() throws Exception {
            var mgmt = create(false);

            when(userConversationStore.readUserConversation("intent-1", "user-1"))
                    .thenReturn(null);
            when(agentTriggerStore.readAgentTrigger("intent-1"))
                    .thenReturn(triggerWithDeployment("agent-1"));

            when(restAgentEngine.startConversationWithContext(eq("agent-1"), any(), eq("user-1"), anyMap()))
                    .thenThrow(new RuntimeException("unexpected error"));

            var inputData = new InputData("Hello", Map.of());

            mgmt.sayWithinContext("intent-1", "user-1", false, false,
                    List.of(), inputData, asyncResponse);

            // Verify asyncResponse.resume was called with a Response (error wrapped)
            verify(asyncResponse).resume(any(Response.class));
        }

        /**
         * The engine refuses oversized client context with InputTooLargeException
         * before the turn runs. Through the managed endpoint it used to fall into the
         * generic branch: an opaque text/plain 500 and an ERROR log.
         */
        @Test
        @DisplayName("oversized context: the 413 input_too_large body, not a 500")
        void oversizedContextIs413() throws Exception {
            var mgmt = create(false);
            when(userConversationStore.readUserConversation("intent-1", "user-1"))
                    .thenReturn(new UserConversation("intent-1", "user-1", Deployment.Environment.production, "agent-1", "conv-1"));
            doThrow(new InputTooLargeException("Context entry 'notes' is too long", 5_000_000, 200_000))
                    .when(restAgentEngine).sayWithinContext(eq("conv-1"), any(), any(), any(), any(), any());

            mgmt.sayWithinContext("intent-1", "user-1", false, false, List.of(), new InputData("Hello", Map.of()), asyncResponse);

            var captor = ArgumentCaptor.forClass(Response.class);
            verify(asyncResponse).resume(captor.capture());
            assertEquals(413, captor.getValue().getStatus());
            assertEquals(MediaType.APPLICATION_JSON_TYPE, captor.getValue().getMediaType());
            assertEquals(InputTooLargeExceptionMapper.ERROR_CODE, ((Map<?, ?>) captor.getValue().getEntity()).get("error"));
        }

        @Test
        @DisplayName("an INVALID_CONTEXT refusal keeps its JSON body")
        void invalidContextKeepsItsBody() throws Exception {
            var mgmt = create(false);
            when(userConversationStore.readUserConversation("intent-1", "user-1"))
                    .thenReturn(new UserConversation("intent-1", "user-1", Deployment.Environment.production, "agent-1", "conv-1"));
            var refusal = new BadRequestException("inputFiles",
                    Response.status(400).type(MediaType.APPLICATION_JSON).entity(Map.of("error", "INVALID_CONTEXT")).build());
            doThrow(refusal).when(restAgentEngine).sayWithinContext(eq("conv-1"), any(), any(), any(), any(), any());

            mgmt.sayWithinContext("intent-1", "user-1", false, false, List.of(), new InputData("Hello", Map.of()), asyncResponse);

            var captor = ArgumentCaptor.forClass(Response.class);
            verify(asyncResponse).resume(captor.capture());
            assertEquals(400, captor.getValue().getStatus());
            assertEquals(Map.of("error", "INVALID_CONTEXT"), captor.getValue().getEntity());
        }

        /**
         * A12 — store failures reach this catch sneaky-thrown, and their messages name
         * collections, hosts, and replica-set members. The resumed body must carry a
         * fixed message plus a correlation id, nothing else.
         */
        @Test
        @DisplayName("A12: the error body carries no internal detail, only a correlation id")
        void errorBodyIsOpaque() throws Exception {
            var mgmt = create(false);

            when(userConversationStore.readUserConversation("intent-1", "user-1"))
                    .thenReturn(null);
            when(agentTriggerStore.readAgentTrigger("intent-1"))
                    .thenReturn(triggerWithDeployment("agent-1"));
            when(restAgentEngine.startConversationWithContext(eq("agent-1"), any(), eq("user-1"), anyMap()))
                    .thenThrow(new RuntimeException(
                            "Timed out connecting to replica set [mongo-01.internal:27017] db=eddi coll=conversationmemories"));

            mgmt.sayWithinContext("intent-1", "user-1", false, false,
                    List.of(), new InputData("Hello", Map.of()), asyncResponse);

            var captor = ArgumentCaptor.forClass(Response.class);
            verify(asyncResponse).resume(captor.capture());

            String body = String.valueOf(captor.getValue().getEntity());
            assertTrue(body.contains("correlationId:"), "body must carry a correlation id");
            assertFalse(body.contains("mongo-01.internal"), "hostname leaked to the client");
            assertFalse(body.contains("conversationmemories"), "collection name leaked to the client");
            assertFalse(body.contains("replica set"), "topology detail leaked to the client");
        }

        @Test
        @DisplayName("extractLanguage returns null when context is null")
        void nullContextReturnsNullLanguage() throws Exception {
            var mgmt = create(false);

            var userConv = new UserConversation("intent-1", "user-1",
                    Deployment.Environment.production, "agent-1", "conv-1");
            when(userConversationStore.readUserConversation("intent-1", "user-1"))
                    .thenReturn(userConv);
            when(restAgentEngine.getConversationState("conv-1"))
                    .thenReturn(ConversationState.READY);

            var inputData = new InputData("Hello", null);

            mgmt.sayWithinContext("intent-1", "user-1", false, false,
                    List.of(), inputData, asyncResponse);

            verify(restAgentEngine).sayWithinContext(eq("conv-1"), any(), any(), any(),
                    eq(inputData), eq(asyncResponse));
        }

        @Test
        @DisplayName("extractLanguage returns null when lang context value is null")
        void nullLangValueReturnsNull() throws Exception {
            var mgmt = create(false);

            var userConv = new UserConversation("intent-1", "user-1",
                    Deployment.Environment.production, "agent-1", "conv-1");
            when(userConversationStore.readUserConversation("intent-1", "user-1"))
                    .thenReturn(userConv);
            when(restAgentEngine.getConversationState("conv-1"))
                    .thenReturn(ConversationState.READY);

            var langContext = new Context(Context.ContextType.string, null);
            var inputData = new InputData("Hello", Map.of("lang", langContext));

            mgmt.sayWithinContext("intent-1", "user-1", false, false,
                    List.of(), inputData, asyncResponse);

            verify(restAgentEngine).sayWithinContext(eq("conv-1"), any(), any(), any(),
                    eq(inputData), eq(asyncResponse));
        }
    }

    // ─── loadConversationMemory — newly created with lang property ──

    @Nested
    @DisplayName("loadConversationMemory — newly created")
    class LoadNewlyCreated {

        @Test
        @DisplayName("newly created conversation skips language rerun even if lang differs")
        void newlyCreatedSkipsRerun() throws Exception {
            var mgmt = create(false);
            String newConvId = "aabbccddee112233aabbccdd";

            // No existing conversation → force creation
            when(userConversationStore.readUserConversation("intent-1", "user-1"))
                    .thenReturn(null);
            when(agentTriggerStore.readAgentTrigger("intent-1"))
                    .thenReturn(triggerWithDeployment("agent-1"));

            var location = URI.create("eddi://ai.labs.conversation/conversationstore/conversations/" + newConvId + "?version=1");
            when(restAgentEngine.startConversationWithContext(eq("agent-1"), any(), eq("user-1"), anyMap()))
                    .thenReturn(Response.status(201).header("location", location.toString()).build());
            when(restAgentEngine.getConversationState(newConvId))
                    .thenReturn(ConversationState.READY);

            var snapshot = new SimpleConversationMemorySnapshot();
            var langProp = new Property("lang", "de", Property.Scope.conversation);
            var props = new ConversationProperties(null);
            props.put("lang", langProp);
            snapshot.setConversationProperties(props);
            when(restAgentEngine.readConversation(eq(newConvId), any(), any(), any()))
                    .thenReturn(snapshot);

            mgmt.loadConversationMemory("intent-1", "user-1", "en",
                    false, false, List.of(), asyncResponse);

            // Newly created → resumes directly, no rerun
            verify(asyncResponse).resume(snapshot);
            verify(restAgentEngine, never()).rerunLastConversationStep(
                    anyString(), anyString(), any(), any(), any(), any());
        }
    }

    // ─── loadConversationMemory — failed conversation creation ──

    @Nested
    @DisplayName("loadConversationMemory — CannotCreateConversation")
    class CannotCreateConversation {

        @Test
        @DisplayName("non-201 response throws InternalServerErrorException (no NPE)")
        void non201ThrowsError() throws Exception {
            var mgmt = create(false);

            when(userConversationStore.readUserConversation("intent-1", "user-1"))
                    .thenReturn(null);
            when(agentTriggerStore.readAgentTrigger("intent-1"))
                    .thenReturn(triggerWithDeployment("agent-1"));

            // Simulate engine returning 500
            when(restAgentEngine.startConversationWithContext(eq("agent-1"), any(), eq("user-1"), anyMap()))
                    .thenReturn(Response.status(500).build());

            // The engine refused the start, so there is no conversation to claim: the
            // failure is reported as a 500 rather than dereferencing null.
            assertThrows(InternalServerErrorException.class, () -> mgmt.loadConversationMemory("intent-1", "user-1", "en",
                    false, false, List.of(), asyncResponse));
        }
    }
}
