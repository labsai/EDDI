/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.lifecycle.IComponentCache;
import ai.labs.eddi.engine.lifecycle.ILifecycleTask;
import ai.labs.eddi.engine.lifecycle.internal.LifecycleManager;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.lifecycle.TaskId;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.ForbiddenException;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.security.Principal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Who may assemble a workflow or agent that runs {@code ${caller:token}}, and
 * when the token may be released — see {@link CallerTokenChainPolicy}.
 */
class CallerTokenChainPolicyTest {

    private static final String TOKEN_CALL = "eddi://ai.labs.httpcalls/httpcallsstore/httpcalls/0000000000000000000000c1?version=1";
    private static final String PLAIN_CALL = "eddi://ai.labs.httpcalls/httpcallsstore/httpcalls/0000000000000000000000c2?version=1";
    private static final String WORKFLOW_ID = "0000000000000000000000f1";
    private static final String AGENT_ID = "0000000000000000000000a1";
    private static final ExecutingChain CHAIN = new ExecutingChain(AGENT_ID, 3, WORKFLOW_ID, 2);

    private SecurityIdentity identity;
    private IResourceClientLibrary library;
    private IWorkflowStore workflowStore;
    private IAgentStore agentStore;
    private final Map<String, Object> configs = new HashMap<>();

    @BeforeEach
    void setUp() throws Exception {
        identity = mock(SecurityIdentity.class);
        library = mock(IResourceClientLibrary.class);
        workflowStore = mock(IWorkflowStore.class);
        agentStore = mock(IAgentStore.class);
        when(library.getResource(any(URI.class), any())).thenAnswer(i -> configs.get(i.getArgument(0).toString()));
        configs.put(TOKEN_CALL, Map.of("headers", Map.of("Authorization", "Bearer ${caller:token}")));
        configs.put(PLAIN_CALL, Map.of("headers", Map.of("X-User", "${caller:userId}")));
    }

    @AfterEach
    void unbind() {
        CallerIdentityContext.bindExecutingChain(null);
    }

    private CallerTokenChainPolicy policy(boolean authorizationEnabled, String... roles) throws Exception {
        for (String role : roles) {
            when(identity.hasRole(role)).thenReturn(true);
        }
        IJsonSerialization json = mock(IJsonSerialization.class);
        var mapper = new ObjectMapper();
        when(json.serialize(any())).thenAnswer(i -> mapper.writeValueAsString(i.getArgument(0)));
        var authorPolicy = new CallerTokenAuthorPolicy(identity, json, authorizationEnabled, List.of("eddi-admin"));
        var policy = new CallerTokenChainPolicy(authorPolicy, () -> library, () -> workflowStore, () -> agentStore);
        policy.pseudonymizer = writerTokens();
        return policy;
    }

    /** A pseudonymizer whose token for a user id is readable: the id itself. */
    @SuppressWarnings("unchecked")
    private static Instance<GdprPseudonymizer> writerTokens() {
        GdprPseudonymizer pseudonymizer = mock(GdprPseudonymizer.class);
        when(pseudonymizer.stableTokenFor(anyString())).thenAnswer(i -> "gdpr-erased:s1:" + i.getArgument(0));
        Instance<GdprPseudonymizer> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(pseudonymizer);
        return instance;
    }

    private static WorkflowConfiguration workflowRunning(String... configUris) {
        var workflow = new WorkflowConfiguration();
        for (String uri : configUris) {
            var step = new WorkflowConfiguration.WorkflowStep();
            step.setType(URI.create(URI.create(uri).getScheme() + "://" + URI.create(uri).getHost()));
            step.setConfig(new HashMap<>(Map.of("uri", uri)));
            workflow.getWorkflowSteps().add(step);
        }
        return workflow;
    }

    private static AgentConfiguration agentOn(String workflowId, int version) {
        var agent = new AgentConfiguration();
        agent.setWorkflows(
                new ArrayList<>(List.of(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + workflowId + "?version=" + version))));
        return agent;
    }

    private static String errorOf(ForbiddenException refused) {
        return String.valueOf(((Map<?, ?>) refused.getResponse().getEntity()).get("error"));
    }

    @Nested
    @DisplayName("assembling a workflow")
    class AssembleWorkflow {

        @Test
        @DisplayName("a non-author may not reference a caller-token configuration: 403 naming it and the policy")
        void nonAuthorIsRefused() throws Exception {
            var refused = assertThrows(ForbiddenException.class,
                    () -> policy(true, "eddi-editor").requireMayAssembleWorkflow(workflowRunning(PLAIN_CALL, TOKEN_CALL)));

            assertEquals(403, refused.getResponse().getStatus());
            assertTrue(errorOf(refused).contains(CallerTokenAuthorPolicy.AUTHOR_ROLES_PROPERTY), errorOf(refused));
            assertTrue(errorOf(refused).contains("0000000000000000000000c1"), errorOf(refused));
        }

        @Test
        @DisplayName("an author may")
        void authorIsAllowed() throws Exception {
            assertDoesNotThrow(() -> policy(true, "eddi-admin").requireMayAssembleWorkflow(workflowRunning(TOKEN_CALL)));
        }

        @Test
        @DisplayName("inactive without authorization")
        void inactiveWithoutAuthorization() throws Exception {
            assertDoesNotThrow(() -> policy(false).requireMayAssembleWorkflow(workflowRunning(TOKEN_CALL)));
            verifyNoInteractions(library);
        }

        @Test
        @DisplayName("${caller:userId} and plain configurations stay open to everyone")
        void plainConfigurationIsAllowed() throws Exception {
            assertDoesNotThrow(() -> policy(true, "eddi-editor").requireMayAssembleWorkflow(workflowRunning(PLAIN_CALL)));
        }

        @Test
        @DisplayName("a host spelled in upper case is read like the lower-case one")
        void hostCaseDoesNotHideTheReference() throws Exception {
            String shouted = TOKEN_CALL.replace("ai.labs.httpcalls", "AI.LABS.HTTPCALLS");
            assertThrows(ForbiddenException.class, () -> policy(true, "eddi-editor").requireMayAssembleWorkflow(workflowRunning(shouted)));
        }

        @Test
        @DisplayName("a reference that does not exist is skipped: the engine cannot run it either")
        void missingReferenceIsSkipped() throws Exception {
            when(library.getResource(eq(URI.create(TOKEN_CALL)), any()))
                    .thenThrow(new RuntimeException(new IResourceStore.ResourceNotFoundException("gone")));
            assertDoesNotThrow(() -> policy(true, "eddi-editor").requireMayAssembleWorkflow(workflowRunning(TOKEN_CALL)));
        }

        @Test
        @DisplayName("a reference that cannot be read fails closed")
        void unreadableReferenceIsRefused() throws Exception {
            when(library.getResource(eq(URI.create(PLAIN_CALL)), any())).thenThrow(new IllegalStateException("db down"));
            assertThrows(ForbiddenException.class, () -> policy(true, "eddi-editor").requireMayAssembleWorkflow(workflowRunning(PLAIN_CALL)));
        }

        @Test
        @DisplayName("an agent or group named by a step is its own chain and is not read")
        void agentReferencesAreNotFollowed() throws Exception {
            String agentRef = "eddi://ai.labs.agent/agentstore/agents/0000000000000000000000a9?version=1";
            configs.put(agentRef, Map.of("x", "${caller:token}"));
            assertDoesNotThrow(() -> policy(true, "eddi-editor").requireMayAssembleWorkflow(workflowRunning(agentRef)));
        }
    }

    @Nested
    @DisplayName("assembling an agent")
    class AssembleAgent {

        @Test
        @DisplayName("a non-author may not put a workflow that runs a caller-token configuration into an agent")
        void nonAuthorIsRefused() throws Exception {
            when(workflowStore.read(WORKFLOW_ID, 2)).thenReturn(workflowRunning(TOKEN_CALL));

            var refused = assertThrows(ForbiddenException.class, () -> policy(true, "eddi-editor").requireMayAssembleAgent(agentOn(WORKFLOW_ID, 2)));
            assertTrue(errorOf(refused).contains(WORKFLOW_ID), errorOf(refused));
        }

        @Test
        @DisplayName("an author may")
        void authorIsAllowed() throws Exception {
            when(workflowStore.read(WORKFLOW_ID, 2)).thenReturn(workflowRunning(TOKEN_CALL));
            assertDoesNotThrow(() -> policy(true, "eddi-admin").requireMayAssembleAgent(agentOn(WORKFLOW_ID, 2)));
        }

        @Test
        @DisplayName("a missing workflow is left to the agent store's own check")
        void missingWorkflowIsSkipped() throws Exception {
            when(workflowStore.read(WORKFLOW_ID, 2)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
            assertDoesNotThrow(() -> policy(true, "eddi-editor").requireMayAssembleAgent(agentOn(WORKFLOW_ID, 2)));
        }
    }

    @Nested
    @DisplayName("the mark a write leaves")
    class Mark {

        @Test
        @DisplayName("TRUE for an author, FALSE for anyone else and without authorization — never absent")
        void markFollowsTheWriter() throws Exception {
            assertEquals(Boolean.TRUE, policy(true, "eddi-admin").authorMark());
            assertEquals(Boolean.FALSE, policy(false, "eddi-admin").authorMark());
            reset(identity);
            assertEquals(Boolean.FALSE, policy(true, "eddi-editor").authorMark());
        }

        @Test
        @DisplayName("an anonymous identity is no author, whatever hasRole says")
        void anonymousIsNoAuthor() throws Exception {
            when(identity.isAnonymous()).thenReturn(true);
            assertEquals(Boolean.FALSE, policy(true, "eddi-admin").authorMark());
        }
    }

    @Nested
    @DisplayName("acting with a person's own account")
    class PersonalAccount {

        private static final String CONNECTION_CALL = "eddi://ai.labs.httpcalls/httpcallsstore/httpcalls/0000000000000000000000c3?version=1";
        private static final String OTHER_WORKFLOW = "0000000000000000000000f2";

        private AgentConfiguration stored(Boolean agentMark, Boolean workflowMark) throws Exception {
            configs.put(CONNECTION_CALL, Map.of("headers", Map.of("Authorization", "${connection:personal-mail}")));
            var agent = agentOn(WORKFLOW_ID, 2);
            agent.setCallerTokenAuthor(agentMark);
            var workflow = workflowRunning(CONNECTION_CALL);
            workflow.setCallerTokenAuthor(workflowMark);
            when(agentStore.read(AGENT_ID, 3)).thenReturn(agent);
            when(workflowStore.read(WORKFLOW_ID, 2)).thenReturn(workflow);
            return agent;
        }

        private void sibling(AgentConfiguration agent, Boolean mark, String... configUris) throws Exception {
            agent.getWorkflows().add(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + OTHER_WORKFLOW + "?version=1"));
            var other = workflowRunning(configUris);
            other.setCallerTokenAuthor(mark);
            when(workflowStore.read(OTHER_WORKFLOW, 1)).thenReturn(other);
        }

        @Test
        @DisplayName("used when an author wrote both the agent version and the workflow version")
        void authorChainPasses() throws Exception {
            stored(true, true);
            assertDoesNotThrow(() -> policy(true).requireAuthorAssembledForConnection(CHAIN, "personal-mail"));
        }

        @Test
        @DisplayName("whoever saved the agent version and every workflow version uses their own account in it; nobody else does")
        void theWriterMayUseTheirOwnAccount() throws Exception {
            var agent = stored(false, false);
            agent.setSavedBy("alice");
            workflowStore.read(WORKFLOW_ID, 2).setSavedBy("alice");
            var policy = policy(true);

            assertDoesNotThrow(() -> policy.requireAuthorAssembledForConnection(CHAIN, "personal-mail", "alice", Set.of()));
            assertThrows(CallerTokenChainPolicy.PersonalAccountRefusedException.class,
                    () -> policy.requireAuthorAssembledForConnection(CHAIN, "personal-mail", "bob", Set.of()));
            assertThrows(CallerTokenChainPolicy.PersonalAccountRefusedException.class,
                    () -> policy.requireAuthorAssembledForConnection(CHAIN, "personal-mail", null, Set.of()));
            assertThrows(CallerTokenChainPolicy.PersonalAccountRefusedException.class,
                    () -> policy.requireAuthorAssembledForConnection(CHAIN, "personal-mail"));
        }

        @Test
        @DisplayName("one part somebody else saved, or a part saved before writers were recorded, and the writer's own account is not used")
        void aPartSomebodyElseSavedIsNotTheWritersOwn() throws Exception {
            var agent = stored(false, false);
            agent.setSavedBy("alice");
            workflowStore.read(WORKFLOW_ID, 2).setSavedBy("alice");
            sibling(agent, false, PLAIN_CALL);
            assertThrows(CallerTokenChainPolicy.PersonalAccountRefusedException.class,
                    () -> policy(true).requireAuthorAssembledForConnection(CHAIN, "personal-mail", "alice", Set.of()));

            workflowStore.read(OTHER_WORKFLOW, 1).setSavedBy("mallory");
            assertThrows(CallerTokenChainPolicy.PersonalAccountRefusedException.class,
                    () -> policy(true).requireAuthorAssembledForConnection(CHAIN, "personal-mail", "alice", Set.of()));

            // An author's part needs no writer: it is vouched for already.
            workflowStore.read(OTHER_WORKFLOW, 1).setCallerTokenAuthor(true);
            assertDoesNotThrow(() -> policy(true).requireAuthorAssembledForConnection(CHAIN, "personal-mail", "alice", Set.of()));
        }

        @Test
        @DisplayName("the writer recorded on a version is the signed-in caller, and nobody without authorization")
        void theWriterIsTheSignedInCaller() throws Exception {
            var principal = mock(Principal.class);
            when(principal.getName()).thenReturn("alice");
            when(identity.getPrincipal()).thenReturn(principal);

            // A keyed token, never the id itself.
            assertEquals("alice", policy(true).saver());
            assertNull(policy(false).saver());

            // No token can be made (no salt): nobody is recorded, and nobody matches.
            var unkeyed = policy(true);
            when(unkeyed.pseudonymizer.get().stableTokenFor(anyString())).thenThrow(new IllegalStateException("no salt"));
            assertNull(unkeyed.saver());
            unkeyed.pseudonymizer = null;
            assertNull(unkeyed.saver());

            when(identity.isAnonymous()).thenReturn(true);
            assertNull(policy(true).saver());
        }

        @Test
        @DisplayName("refused for an agent version or a workflow version no author saved, in a sentence without property names")
        void unmarkedChainIsRefused() throws Exception {
            stored(false, true);
            var agent = assertThrows(CallerTokenChainPolicy.PersonalAccountRefusedException.class,
                    () -> policy(true).requireAuthorAssembledForConnection(CHAIN, "personal-mail"));
            assertTrue(agent.getMessage().contains("'personal-mail'") && agent.getMessage().contains("administrator"), agent.getMessage());
            assertFalse(agent.getMessage().contains("eddi."), "what a chat user may see names no property: " + agent.getMessage());
            assertTrue(agent.detail().contains("agent " + AGENT_ID + " version 3"), agent.detail());
            assertTrue(agent.detail().contains(CallerTokenAuthorPolicy.AUTHOR_ROLES_PROPERTY), agent.detail());

            reset(agentStore, workflowStore);
            stored(true, null);
            var workflow = assertThrows(CallerTokenChainPolicy.PersonalAccountRefusedException.class,
                    () -> policy(true).requireAuthorAssembledForConnection(CHAIN, "personal-mail"));
            assertTrue(workflow.detail().contains("workflow " + WORKFLOW_ID + " version 2"), workflow.detail());
        }

        @Test
        @DisplayName("refused when another workflow of the agent, saved by no author, names a connection — and not when it names none")
        void unmarkedSiblingWithAConnectionIsRefused() throws Exception {
            sibling(stored(true, true), false, CONNECTION_CALL);
            var refused = assertThrows(CallerTokenChainPolicy.PersonalAccountRefusedException.class,
                    () -> policy(true).requireAuthorAssembledForConnection(CHAIN, "personal-mail"));
            assertTrue(refused.detail().contains(OTHER_WORKFLOW), refused.detail());

            reset(agentStore, workflowStore);
            sibling(stored(true, true), false, PLAIN_CALL);
            assertDoesNotThrow(() -> policy(true).requireAuthorAssembledForConnection(CHAIN, "personal-mail"));
        }

        @Test
        @DisplayName("a configuration that cannot be read refuses this attempt, asks for no approval, and is not remembered")
        void unreadableConfigurationIsNotCached() throws Exception {
            sibling(stored(true, true), false, PLAIN_CALL);
            var policy = policy(true);
            doThrow(new IllegalStateException("db down")).when(library).getResource(eq(URI.create(PLAIN_CALL)), any());

            var refused = assertThrows(CallerTokenChainPolicy.PersonalAccountRefusedException.class,
                    () -> policy.requireAuthorAssembledForConnection(CHAIN, "personal-mail"));
            assertTrue(refused.getMessage().contains("try again") && !refused.getMessage().contains("administrator"), refused.getMessage());
            assertFalse(refused.detail().contains("personal-accounts/approval"), refused.detail());

            doReturn(Map.of("path", "/")).when(library).getResource(eq(URI.create(PLAIN_CALL)), any());
            assertDoesNotThrow(() -> policy.requireAuthorAssembledForConnection(CHAIN, "personal-mail"));
        }

        @Test
        @DisplayName("refused outside any agent or workflow, and inactive without authorization")
        void noChainIsRefused() throws Exception {
            var policy = policy(true);
            assertThrows(CallerTokenChainPolicy.PersonalAccountRefusedException.class,
                    () -> policy.requireAuthorAssembledForConnection(null, "personal-mail"));
            assertThrows(CallerTokenChainPolicy.PersonalAccountRefusedException.class,
                    () -> policy.requireAuthorAssembledForConnection(new ExecutingChain(AGENT_ID, 3, null, null), "personal-mail"));
            assertDoesNotThrow(() -> policy(false).requireAuthorAssembledForConnection(null, "personal-mail"));
        }

        @Test
        @DisplayName("the token rule is not widened: a sibling that only names a connection does not stop a token release")
        void tokenRuleIsUnchanged() throws Exception {
            var agent = stored(true, true);
            sibling(agent, false, CONNECTION_CALL);
            assertDoesNotThrow(() -> policy(true).requireAuthorAssembled(CHAIN));
        }

        @Test
        @DisplayName("the blockers of an agent version are listed for a preview: the agent, and each unmarked workflow that names a connection")
        void blockersAreListed() throws Exception {
            var agent = stored(false, true);
            sibling(agent, null, CONNECTION_CALL);

            List<String> blockers = policy(true).personalAccountBlockers(AGENT_ID, 3);

            assertEquals(2, blockers.size(), String.valueOf(blockers));
            assertTrue(blockers.get(0).contains("agent " + AGENT_ID), blockers.get(0));
            assertTrue(blockers.get(1).contains(OTHER_WORKFLOW) && blockers.get(1).contains("before the upgrade"), blockers.get(1));
            assertEquals(List.of(), policy(false).personalAccountBlockers(AGENT_ID, 3));
        }

        @Test
        @DisplayName("an agent whose workflow runs a caller-token configuration is known to forward the sign-in token")
        void forwardsCallerTokenIsDetected() throws Exception {
            stored(false, false);
            assertFalse(policy(true).forwardsCallerToken(AGENT_ID, 3));

            var agent = agentOn(WORKFLOW_ID, 2);
            when(agentStore.read(AGENT_ID, 3)).thenReturn(agent);
            when(workflowStore.read(WORKFLOW_ID, 2)).thenReturn(workflowRunning(TOKEN_CALL));
            assertTrue(policy(true).forwardsCallerToken(AGENT_ID, 3));
            assertFalse(policy(false).forwardsCallerToken(AGENT_ID, 3));
        }

        @Test
        @DisplayName("a workflow saved again by an author is recognised as a copy of the one it replaces, and nothing else is")
        void authorSavedCopy() throws Exception {
            // With a serializer that reads back what it wrote, as the real one does.
            IJsonSerialization json = mock(IJsonSerialization.class);
            var mapper = new ObjectMapper();
            when(json.serialize(any())).thenAnswer(i -> mapper.writeValueAsString(i.getArgument(0)));
            when(json.deserialize(anyString())).thenAnswer(i -> mapper.readValue(i.<String>getArgument(0), Object.class));
            var comparing = new CallerTokenChainPolicy(new CallerTokenAuthorPolicy(identity, json, true, List.of("eddi-admin")), () -> library,
                    () -> workflowStore, () -> agentStore);

            var pinned = workflowRunning(CONNECTION_CALL);
            pinned.setCallerTokenAuthor(false);
            var copy = workflowRunning(CONNECTION_CALL);
            copy.setCallerTokenAuthor(true);
            assertTrue(comparing.isAuthorSavedCopyOf(copy, pinned));

            var unmarkedCopy = workflowRunning(CONNECTION_CALL);
            unmarkedCopy.setCallerTokenAuthor(false);
            assertFalse(comparing.isAuthorSavedCopyOf(unmarkedCopy, pinned));
            var other = workflowRunning(PLAIN_CALL);
            other.setCallerTokenAuthor(true);
            assertFalse(comparing.isAuthorSavedCopyOf(other, pinned));
        }

        @Test
        @DisplayName("a turn started from an agent no author assembled runs withheld")
        void nestedTurnIsWithheld() throws Exception {
            stored(false, false);
            var policy = policy(true);
            CallerIdentityContext.bindExecutingChain(CHAIN);

            assertTrue(policy.outerChainWithholds());

            reset(agentStore, workflowStore);
            stored(true, true);
            assertFalse(policy(true).outerChainWithholds());
            CallerIdentityContext.bindExecutingChain(null);
            assertFalse(policy.outerChainWithholds(), "no outer chain: an ordinary turn");
        }

        @Test
        @DisplayName("a turn without a caller has no identity to mark, so whether it is withheld is answered on its own")
        void turnWithoutCallerIsJudgedToo() throws Exception {
            stored(false, false);
            var policy = policy(true);
            assertFalse(policy.outerChainWithholds(), "no outer chain: an ordinary turn");
            CallerIdentityContext.bindExecutingChain(CHAIN);

            assertTrue(policy.outerChainWithholds());
            assertTrue(CallerTokenChainPolicy.withholdsHere(policy));
            assertFalse(policy(false).outerChainWithholds(), "authorization disabled judges nothing");
            assertFalse(CallerTokenChainPolicy.withholdsHere(null));
            assertTrue(CallerIdentityContext.withCredentialsWithheldIf(true, () -> CallerTokenChainPolicy.withholdsHere(null)),
                    "what is withheld on the thread stays withheld");

            reset(agentStore, workflowStore);
            stored(true, true);
            assertFalse(policy(true).outerChainWithholds(), "an approved agent");

            reset(agentStore, workflowStore);
            when(agentStore.read(any(), any())).thenThrow(new IllegalStateException("store down"));
            assertTrue(policy(true).outerChainWithholds(), "a chain that cannot be judged withholds");
        }

        @Test
        @DisplayName("the step says that its turn ran withheld; a rerun of the step replaces what an earlier run left")
        void withheldIsRecordedWithTheStep() {
            var memory = new ConversationMemory("agent", 1);
            CallerTokenChainPolicy.recordWithheld(memory, false);
            assertNull(memory.getCurrentStep().getData(CallerTokenChainPolicy.STEP_CREDENTIALS_WITHHELD), "ordinary steps carry nothing");
            assertFalse(CallerTokenChainPolicy.ranWithheld(memory));

            CallerTokenChainPolicy.recordWithheld(memory, true);
            assertTrue(CallerTokenChainPolicy.ranWithheld(memory));
            assertFalse(memory.getCurrentStep().getData(CallerTokenChainPolicy.STEP_CREDENTIALS_WITHHELD).isPublic());

            CallerTokenChainPolicy.recordWithheld(memory, false);
            assertTrue(CallerTokenChainPolicy.ranWithheld(memory), "the mark stays with the step");
        }

        @Test
        @DisplayName("undo and redo: the mark belongs to its step, and is stored with an undone one")
        void markFollowsItsStepThroughUndoAndRedo() {
            var memory = new ConversationMemory("agent", 1);
            memory.startNextStep();
            CallerTokenChainPolicy.recordWithheld(memory, true);

            memory.undoLastStep();
            assertFalse(CallerTokenChainPolicy.ranWithheld(memory), "the step before it ran as usual");
            var reloaded = (ConversationMemory) ConversationMemoryUtilities.convertConversationMemorySnapshot(
                    ConversationMemoryUtilities.convertConversationMemory(memory));
            assertFalse(CallerTokenChainPolicy.ranWithheld(reloaded));
            reloaded.redoLastStep();
            assertTrue(CallerTokenChainPolicy.ranWithheld(reloaded), "redo brings it back with its step");

            reloaded.undoLastStep();
            reloaded.startNextStep();
            assertFalse(CallerTokenChainPolicy.ranWithheld(reloaded), "a new message starts unmarked");
        }

        @Test
        @DisplayName("a global variable that stands for a connection counts like the reference itself, by its value at the call")
        void aConnectionBehindAVariableCounts() throws Exception {
            configs.put(PLAIN_CALL, Map.of("url", "${vars:base}", "headers", Map.of("Authorization", "${vars:mail}")));
            var variables = mock(GlobalVariableResolver.class);
            var policy = policy(true);
            policy.globalVariables = () -> variables;
            var agent = stored(true, true);
            sibling(agent, false, PLAIN_CALL);
            CallerIdentityContext.bindExecutingChain(CHAIN);

            assertDoesNotThrow(() -> policy.requireAuthorAssembledForConnection(CHAIN, "personal-mail"), "ordinary variables are no reason");
            assertFalse(policy.outerChainWithholds());

            // Changed while the chain's verdict is cached.
            when(variables.namesConnection("${vars:mail}")).thenReturn(true);
            var refused = assertThrows(CallerTokenChainPolicy.PersonalAccountRefusedException.class,
                    () -> policy.requireAuthorAssembledForConnection(CHAIN, "personal-mail"));
            assertTrue(refused.detail().contains(OTHER_WORKFLOW) && refused.detail().contains("${vars:mail}")
                    && refused.detail().contains("personal-accounts/approval"), refused.detail());
            assertTrue(policy.outerChainWithholds(), "nor does a turn it starts use the person's accounts");

            when(variables.namesConnection("${vars:mail}")).thenReturn(false);
            assertDoesNotThrow(() -> policy.requireAuthorAssembledForConnection(CHAIN, "personal-mail"));

            when(variables.namesConnection("${vars:mail}")).thenThrow(new IllegalStateException("store"));
            assertThrows(CallerTokenChainPolicy.PersonalAccountRefusedException.class,
                    () -> policy.requireAuthorAssembledForConnection(CHAIN, "personal-mail"));
            assertTrue(policy.outerChainWithholds());

            // Approved: an author saved that workflow too.
            reset(agentStore, workflowStore);
            sibling(stored(true, true), true, PLAIN_CALL);
            var approved = policy(true);
            approved.globalVariables = () -> variables;
            assertDoesNotThrow(() -> approved.requireAuthorAssembledForConnection(CHAIN, "personal-mail"));
        }

        @Test
        @DisplayName("a credential that came from a variable of a workflow no author saved is refused, also when that variable holds something else by now")
        void aCredentialKeepsItsVariables() throws Exception {
            configs.put(PLAIN_CALL, Map.of("url", "${vars:base}", "headers", Map.of("Authorization", "${vars:mail}")));
            var policy = policy(true);
            // Neither names a connection any more.
            policy.globalVariables = () -> mock(GlobalVariableResolver.class);
            sibling(stored(true, true), false, PLAIN_CALL);

            var refused = assertThrows(CallerTokenChainPolicy.PersonalAccountRefusedException.class,
                    () -> policy.requireAuthorAssembledForConnection(CHAIN, "personal-mail", null, Set.of("${vars:mail}")));
            assertTrue(refused.detail().contains(OTHER_WORKFLOW) && refused.detail().contains("${vars:mail}"), refused.detail());
            // One that came from the approved workflow's own variable is not.
            assertDoesNotThrow(() -> policy.requireAuthorAssembledForConnection(CHAIN, "personal-mail", null, Set.of("${vars:own}")));
        }

        @Test
        @DisplayName("a nested turn is judged by the connection rule too: another workflow no author saved counts once it names a connection")
        void nestedTurnFollowsTheConnectionRule() throws Exception {
            CallerIdentityContext.bindExecutingChain(CHAIN);
            var agent = stored(true, true);
            sibling(agent, false, CONNECTION_CALL);
            assertTrue(policy(true).outerChainWithholds());

            // Approved: every workflow was saved by an author.
            reset(agentStore, workflowStore);
            sibling(stored(true, true), true, CONNECTION_CALL);
            assertFalse(policy(true).outerChainWithholds());

            // An unmarked workflow that names no connection changes nothing.
            reset(agentStore, workflowStore);
            sibling(stored(true, true), false, PLAIN_CALL);
            assertFalse(policy(true).outerChainWithholds());
        }
    }

    @Nested
    @DisplayName("releasing the token")
    class Release {

        private void stored(Boolean agentMark, Boolean workflowMark) throws Exception {
            var agent = agentOn(WORKFLOW_ID, 2);
            agent.setCallerTokenAuthor(agentMark);
            var workflow = workflowRunning(TOKEN_CALL);
            workflow.setCallerTokenAuthor(workflowMark);
            when(agentStore.read(AGENT_ID, 3)).thenReturn(agent);
            when(workflowStore.read(WORKFLOW_ID, 2)).thenReturn(workflow);
        }

        @Test
        @DisplayName("released when an author wrote both the agent version and the workflow version")
        void authorChainReleases() throws Exception {
            stored(true, true);
            assertDoesNotThrow(() -> policy(true).requireAuthorAssembled(CHAIN));
        }

        @Test
        @DisplayName("refused when the agent version carries no mark")
        void unmarkedAgentIsRefused() throws Exception {
            stored(null, true);
            var refused = assertThrows(CallerIdentityResolver.CallerIdentityException.class, () -> policy(true).requireAuthorAssembled(CHAIN));
            assertTrue(refused.getMessage().contains("agent " + AGENT_ID + " version 3"), refused.getMessage());
            assertTrue(refused.getMessage().contains(CallerTokenAuthorPolicy.AUTHOR_ROLES_PROPERTY), refused.getMessage());
        }

        @Test
        @DisplayName("refused when the workflow version carries no mark")
        void unmarkedWorkflowIsRefused() throws Exception {
            stored(true, null);
            var refused = assertThrows(CallerIdentityResolver.CallerIdentityException.class, () -> policy(true).requireAuthorAssembled(CHAIN));
            assertTrue(refused.getMessage().contains("workflow " + WORKFLOW_ID + " version 2"), refused.getMessage());
        }

        @Test
        @DisplayName("refused outside any agent or workflow")
        void noChainIsRefused() throws Exception {
            var policy = policy(true);
            assertThrows(CallerIdentityResolver.CallerIdentityException.class, () -> policy.requireAuthorAssembled(null));
            assertThrows(CallerIdentityResolver.CallerIdentityException.class,
                    () -> policy.requireAuthorAssembled(new ExecutingChain(AGENT_ID, 3, null, null)));
        }

        @Test
        @DisplayName("inactive without authorization")
        void inactiveWithoutAuthorization() throws Exception {
            assertDoesNotThrow(() -> policy(false).requireAuthorAssembled(null));
        }

        @Test
        @DisplayName("a version saved before the upgrade (no mark) is refused by default, naming the opt-out")
        void preUpgradeVersionIsRefusedByDefault() throws Exception {
            stored(null, true);
            var refused = assertThrows(CallerIdentityResolver.CallerIdentityException.class, () -> policy(true).requireAuthorAssembled(CHAIN));
            assertTrue(refused.getMessage().contains(CallerTokenChainPolicy.GRANDFATHER_PROPERTY), refused.getMessage());
            assertTrue(refused.getMessage().contains("before the upgrade"), refused.getMessage());
        }

        @Test
        @DisplayName("the opt-out accepts a version with no mark, never one marked false")
        void grandfatherSwitchAcceptsOnlyUnmarkedVersions() throws Exception {
            stored(null, null);
            assertDoesNotThrow(() -> grandfathering().requireAuthorAssembled(CHAIN));

            reset(agentStore, workflowStore);
            stored(false, null);
            var refused = assertThrows(CallerIdentityResolver.CallerIdentityException.class, () -> grandfathering().requireAuthorAssembled(CHAIN));
            assertFalse(refused.getMessage().contains(CallerTokenChainPolicy.GRANDFATHER_PROPERTY), "a false mark is not the switch's to "
                    + "accept, so the message must not offer it: " + refused.getMessage());

            reset(agentStore, workflowStore);
            stored(true, false);
            assertThrows(CallerIdentityResolver.CallerIdentityException.class, () -> grandfathering().requireAuthorAssembled(CHAIN));
        }

        @Test
        @DisplayName("releasesNoCallerToken names an agent that runs a token call from an unaccepted chain")
        void releasesNoCallerToken() throws Exception {
            stored(null, true);
            var agent = agentStore.read(AGENT_ID, 3);
            assertTrue(policy(true).releasesNoCallerToken(agent));
            assertFalse(grandfathering().releasesNoCallerToken(agent));
            assertFalse(policy(false).releasesNoCallerToken(agent), "inactive without authorization");

            reset(agentStore, workflowStore);
            stored(null, null);
            when(workflowStore.read(WORKFLOW_ID, 2)).thenReturn(workflowRunning(PLAIN_CALL));
            assertFalse(policy(true).releasesNoCallerToken(agentOn(WORKFLOW_ID, 2)), "no token call, nothing to warn about");
        }

        private CallerTokenChainPolicy grandfathering() throws Exception {
            IJsonSerialization json = mock(IJsonSerialization.class);
            var mapper = new ObjectMapper();
            when(json.serialize(any())).thenAnswer(i -> mapper.writeValueAsString(i.getArgument(0)));
            var authorPolicy = new CallerTokenAuthorPolicy(identity, json, true, List.of("eddi-admin"));
            return new CallerTokenChainPolicy(authorPolicy, () -> library, () -> workflowStore, () -> agentStore, true);
        }

        @Test
        @DisplayName("a store failure refuses this release but is not remembered as a refusal")
        void storeFailureIsNotCached() throws Exception {
            var policy = policy(true);
            when(agentStore.read(AGENT_ID, 3)).thenThrow(new IResourceStore.ResourceStoreException("db down"));
            assertThrows(CallerIdentityResolver.CallerIdentityException.class, () -> policy.requireAuthorAssembled(CHAIN));

            reset(agentStore);
            stored(true, true);
            assertDoesNotThrow(() -> policy.requireAuthorAssembled(CHAIN));
        }

        @Test
        @DisplayName("a configuration of another workflow that cannot be read refuses this release but is not remembered either")
        void unreadableConfigurationIsNotCached() throws Exception {
            stored(true, true);
            String other = "0000000000000000000000f2";
            agentStore.read(AGENT_ID, 3).getWorkflows()
                    .add(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + other + "?version=1"));
            when(workflowStore.read(other, 1)).thenReturn(workflowRunning(PLAIN_CALL));
            var policy = policy(true);
            doThrow(new IllegalStateException("db down")).when(library).getResource(eq(URI.create(PLAIN_CALL)), any());
            assertThrows(CallerIdentityResolver.CallerIdentityException.class, () -> policy.requireAuthorAssembled(CHAIN));

            doReturn(Map.of("path", "/")).when(library).getResource(eq(URI.create(PLAIN_CALL)), any());
            assertDoesNotThrow(() -> policy.requireAuthorAssembled(CHAIN));
        }

        @Test
        @DisplayName("the resolver refuses before the origin check, and resolves for an author's chain")
        void resolverConsultsThePolicy() throws Exception {
            var context = mock(CallerIdentityContext.class);
            when(context.current()).thenReturn(new CallerIdentity("tok", "alice", "https://eddi.example:443"));
            var resolver = new CallerIdentityResolver(context, true);
            resolver.callerTokenChainPolicy = policy(true);
            URI self = URI.create("https://eddi.example/administration/logs");

            stored(true, null);
            CallerIdentityContext.bindExecutingChain(CHAIN);
            assertThrows(CallerIdentityResolver.CallerIdentityException.class, () -> resolver.resolveValue("Bearer ${caller:token}", self));
            // ${caller:userId} is not a credential and does not ask.
            assertEquals("alice", resolver.resolveValue("${caller:userId}", self));

            // A fresh policy (the refusal above is cached for this chain), on a chain an
            // author saved: the agent version 5 pins the marked workflow version 4.
            resolver.callerTokenChainPolicy = policy(true);
            var marked = workflowRunning(TOKEN_CALL);
            marked.setCallerTokenAuthor(true);
            when(workflowStore.read(WORKFLOW_ID, 4)).thenReturn(marked);
            var markedAgent = agentOn(WORKFLOW_ID, 4);
            markedAgent.setCallerTokenAuthor(true);
            when(agentStore.read(AGENT_ID, 5)).thenReturn(markedAgent);
            CallerIdentityContext.bindExecutingChain(new ExecutingChain(AGENT_ID, 5, WORKFLOW_ID, 4));
            assertEquals("Bearer tok", resolver.resolveValue("Bearer ${caller:token}", self));
        }
    }

    @Nested
    @DisplayName("restoring during a merge import")
    class Restore {

        @Test
        @DisplayName("a non-author may not replace a workflow they could not write back")
        void nonAuthorIsRefused() throws Exception {
            var refused = assertThrows(ForbiddenException.class,
                    () -> policy(true, "eddi-editor").requireMayRestore(workflowRunning(TOKEN_CALL), "resource 'x'"));
            assertTrue(errorOf(refused).contains("resource 'x'"), errorOf(refused));
        }

        @Test
        @DisplayName("an author may, and anything that is not a chain passes")
        void othersPass() throws Exception {
            assertDoesNotThrow(() -> policy(true, "eddi-admin").requireMayRestore(workflowRunning(TOKEN_CALL), "x"));
            assertDoesNotThrow(() -> policy(true, "eddi-editor").requireMayRestore(Map.of("k", "${caller:token}"), "x"));
            assertDoesNotThrow(() -> policy(true, "eddi-editor").requireMayRestore(workflowRunning(PLAIN_CALL), "x"));
        }
    }

    @Nested
    @DisplayName("binding the chain")
    class Binding {

        @Test
        @DisplayName("propagate carries the chain to another thread, and the thread is clean afterwards")
        void propagateCarriesTheChain() throws Exception {
            var context = new CallerIdentityContext(null, null);
            AtomicReference<ExecutingChain> seen = new AtomicReference<>();
            CallerIdentityContext.bindExecutingChain(CHAIN);
            Callable<Void> work = context.propagate(() -> {
                seen.set(CallerIdentityContext.currentExecutingChain());
                return null;
            });
            CallerIdentityContext.bindExecutingChain(null);

            var executor = Executors.newSingleThreadExecutor();
            try {
                executor.submit(work).get();
                assertEquals(CHAIN, seen.get());
                assertNull(executor.submit(CallerIdentityContext::currentExecutingChain).get());
            } finally {
                executor.shutdownNow();
            }
        }

        @Test
        @DisplayName("LifecycleManager binds the conversation's agent and its own workflow around its tasks, then restores")
        void lifecycleManagerBindsItsChain() throws Exception {
            var workflowId = mock(IResourceStore.IResourceId.class);
            when(workflowId.getId()).thenReturn(WORKFLOW_ID);
            when(workflowId.getVersion()).thenReturn(2);
            var componentCache = mock(IComponentCache.class);
            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());
            var manager = new LifecycleManager(componentCache, workflowId);

            AtomicReference<ExecutingChain> seen = new AtomicReference<>();
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("httpcalls"));
            when(task.getType()).thenReturn("httpcalls");
            doAnswer(i -> {
                seen.set(CallerIdentityContext.currentExecutingChain());
                return null;
            }).when(task).execute(any(), any());
            manager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            when(memory.getCurrentStep()).thenReturn(mock(IConversationMemory.IWritableConversationStep.class));
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn(AGENT_ID);
            when(memory.getAgentVersion()).thenReturn(3);

            var outer = new ExecutingChain("parent", 1, "parentWorkflow", 1);
            CallerIdentityContext.bindExecutingChain(outer);
            manager.executeLifecycle(memory, null);

            assertEquals(CHAIN, seen.get());
            assertEquals(outer, CallerIdentityContext.currentExecutingChain(), "a nested pipeline restores its parent's chain");
        }
    }
}
