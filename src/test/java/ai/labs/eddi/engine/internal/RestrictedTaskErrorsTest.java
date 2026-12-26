/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import org.junit.jupiter.params.provider.CsvSource;
import ai.labs.eddi.modules.apicalls.impl.StoredReferenceRefusedException;
import ai.labs.eddi.modules.llm.impl.RestrictedProviderPointing;
import ai.labs.eddi.engine.security.LlmProviderAuthorPolicy;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IConversationService.ConversationResponseHandler;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.lifecycle.ConversationEventSink;
import ai.labs.eddi.engine.lifecycle.IComponentCache;
import ai.labs.eddi.engine.lifecycle.ILifecycleTask;
import ai.labs.eddi.engine.lifecycle.TaskId;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.lifecycle.internal.LifecycleManager;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.RestrictedTaskErrors;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.security.ConversationAccessGuard;
import ai.labs.eddi.engine.hitl.HitlAccessGuard;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard.UseCheck;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultHostAllowlist;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.container.AsyncResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #1744: a task a vault reference stopped reported EDDI's own refusal,
 * {@code ${vault:name}} included, to whoever chats with the agent. The
 * conversation start already told such a caller a generic sentence only.
 */
@DisplayName("Task errors that name a vault reference: who reads what")
class RestrictedTaskErrorsTest {

    private static final String REFERENCE = "${vault:crm-key}";
    private static final String AGENT = "aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final ObjectMapper MAPPER = new ObjectMapper().registerModule(new JavaTimeModule());

    private IConversationService conversationService;
    private SecurityIdentity identity;
    private ResourceAccessGuard guard;
    private RestAgentEngine engine;

    @BeforeEach
    void setUp() {
        conversationService = mock(IConversationService.class);
        identity = mock(SecurityIdentity.class);
        guard = mock(ResourceAccessGuard.class);
        when(guard.currentPrincipal()).thenReturn("ed");
        when(guard.currentTeamSubjects()).thenReturn(List.of("team:crm"));
        var ownershipValidator = mock(OwnershipValidator.class);
        engine = new RestAgentEngine(conversationService, mock(IConversationMemoryStore.class), identity, ownershipValidator,
                mock(ConversationAccessGuard.class), guard, mock(HitlAccessGuard.class), mock(IHitlToolJournalStore.class),
                mock(AgentDisplayNameResolver.class), 30);
    }

    /** Runs a turn whose only task fails with {@code failure}. */
    private static ConversationMemory failedTurn(Exception failure, ConversationEventSink sink) throws Exception {
        return failedTurn(failure, sink, false);
    }

    private static ConversationMemory failedTurn(Exception failure, ConversationEventSink sink, boolean strictWrite) throws Exception {
        var workflowId = mock(IResourceStore.IResourceId.class);
        when(workflowId.getId()).thenReturn("bbbbbbbbbbbbbbbbbbbbbbbb");
        when(workflowId.getVersion()).thenReturn(1);
        var cache = mock(IComponentCache.class);
        when(cache.getComponentMap(anyString())).thenReturn(new HashMap<>());
        var task = mock(ILifecycleTask.class);
        when(task.getId()).thenReturn(new TaskId("ai.labs.httpcalls"));
        when(task.getType()).thenReturn("httpCalls");
        doThrow(failure).when(task).execute(any(), any());
        var manager = new LifecycleManager(cache, workflowId);
        manager.addLifecycleTask(task);
        var memory = new ConversationMemory("conv-1", AGENT, 1, "user-1");
        memory.setConversationState(ConversationState.ERROR);
        memory.setEventSink(sink);
        if (strictWrite) {
            var discipline = new AgentConfiguration.StrictWriteDiscipline();
            discipline.setEnabled(true);
            var policy = new AgentConfiguration.MemoryPolicy();
            policy.setStrictWriteDiscipline(discipline);
            memory.setMemoryPolicy(policy);
        }
        assertThrows(LifecycleException.class, () -> manager.executeLifecycle(memory, null));
        return memory;
    }

    private static Exception refusal(String kind) {
        Exception cause = switch (kind) {
            case "missing" -> new SecretResolver.SecretMissingException("header uses " + REFERENCE + ", which does not exist");
            case "notGranted" -> new SecretResolver.SecretNotGrantedException("Vault secret " + REFERENCE + " is not granted to agent " + AGENT);
            case "changing" -> new SecretResolver.SecretChangingException("Vault secret " + REFERENCE + " is being changed");
            case "misconfigured" -> new SecretResolver.MisconfiguredVaultReferenceException("header references " + REFERENCE);
            case "host" -> new VaultHostAllowlist.HostRefusedException("call sends " + REFERENCE + " to evil.example");
            case "steered" -> new RestrictedProviderPointing.SteerableException("parameter crm-key " + LlmProviderAuthorPolicy.STEERED);
            // A cascade lists the steps that failed before the one it reports as the cause.
            case "steeredStep" -> new IllegalStateException("all steps failed: Step 0: parameter crm-key " + LlmProviderAuthorPolicy.STEERED
                    + "; Step 1: timeout");
            // An api call rewraps the refusal and keeps only its message.
            default -> new IllegalArgumentException("API call 'crm': header references " + REFERENCE);
        };
        return new LifecycleException("API call failed: " + cause.getMessage(), cause);
    }

    private static ConversationMemorySnapshot stored(ConversationMemory memory) {
        return ConversationMemoryUtilities.convertConversationMemory(memory);
    }

    private static SimpleConversationMemorySnapshot simple(ConversationMemory memory, boolean detailed) {
        return ConversationMemoryUtilities.convertSimpleConversationMemorySnapshot(stored(memory), detailed, false, List.of());
    }

    private void caller(boolean admin, boolean editor, UseCheck view) {
        when(guard.isAdmin()).thenReturn(admin);
        when(identity.hasRole("eddi-editor")).thenReturn(editor);
        when(guard.checkPrincipalLevel(eq(AGENT), eq("ed"), eq(List.of("team:crm")), anyBoolean(), eq(AccessLevel.VIEW))).thenReturn(view);
    }

    private String said(SimpleConversationMemorySnapshot snapshot) throws Exception {
        var response = mock(AsyncResponse.class);
        var input = new InputData();
        input.setInput("hi");
        engine.sayWithinContext("conv-1", false, true, List.of(), input, response);
        var handler = ArgumentCaptor.forClass(ConversationResponseHandler.class);
        verify(conversationService).say(eq("conv-1"), any(), any(), any(), any(), anyBoolean(), handler.capture());
        // As on the pipeline's thread: the request's identity is gone.
        when(identity.hasRole(anyString())).thenThrow(new IllegalStateException("no request"));
        when(guard.isAdmin()).thenThrow(new IllegalStateException("no request"));
        handler.getValue().onComplete(snapshot);
        var body = ArgumentCaptor.forClass(Object.class);
        verify(response).resume(body.capture());
        return MAPPER.writeValueAsString(body.getValue());
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "notGranted", "changing", "misconfigured", "host", "rewrapped", "steered", "steeredStep"})
    @DisplayName("every projection of the turn withholds the reference, by default and detailed")
    void projectionsAreGeneric(String kind) throws Exception {
        var memory = failedTurn(refusal(kind), null);
        String generic = switch (kind) {
            case "notGranted" -> RestrictedTaskErrors.GENERIC_NOT_GRANTED_MESSAGE;
            case "changing" -> RestrictedTaskErrors.GENERIC_CHANGING_MESSAGE;
            default -> RestrictedTaskErrors.GENERIC_MISCONFIGURED_MESSAGE;
        };

        for (boolean detailed : new boolean[]{false, true}) {
            var snapshot = simple(memory, detailed);
            String json = MAPPER.writeValueAsString(snapshot);
            assertFalse(json.contains("crm-key"), json);
            assertTrue(json.contains("Task 'eddi://ai.labs.httpcalls' failed: "), json);
            assertEquals("Task 'eddi://ai.labs.httpcalls' failed: " + generic, snapshot.getError().message());
        }
        String turnError = String.valueOf(ConversationService.turnErrorOf(memory));
        assertFalse(turnError.contains("crm-key"), turnError);
    }

    @Test
    @DisplayName("each refusal has its own sentence, and none claims that no conversation exists")
    void sentences() {
        assertEquals(RestrictedTaskErrors.GENERIC_MISCONFIGURED_MESSAGE, RestrictedTaskErrors.genericMessage(refusal("missing"), ""));
        assertEquals(RestrictedTaskErrors.GENERIC_NOT_GRANTED_MESSAGE, RestrictedTaskErrors.genericMessage(refusal("notGranted"), ""));
        assertEquals(RestrictedTaskErrors.GENERIC_CHANGING_MESSAGE, RestrictedTaskErrors.genericMessage(refusal("changing"), ""));
        assertFalse(RestrictedTaskErrors.GENERIC_NOT_GRANTED_MESSAGE.contains("no conversation"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "quota exceeded | quota exceeded",
            "header references ${caller:token}, but nobody is signed in | header references $(details omitted), but nobody is signed in",
            "${connection:crm} is not connected for this user | $(details omitted) is not connected for this user"})
    @DisplayName("any other failure still tells every caller its reason, on every read and in the stream alike")
    void otherFailuresUnchanged(String failure, String reason) throws Exception {
        String told = "Task 'eddi://ai.labs.httpcalls' failed: " + reason;
        var sink = mock(ConversationEventSink.class);
        var memory = failedTurn(new LifecycleException(failure), sink, true);

        verify(sink).onTaskFailed(any(), anyString(), anyLong(), anyString(), eq(told));
        for (boolean detailed : new boolean[]{false, true}) {
            var snapshot = simple(memory, detailed);
            assertEquals(told, snapshot.getError().message());
            assertTrue(MAPPER.writeValueAsString(snapshot.getConversationOutputs()).contains(reason));
            assertEquals(detailed, MAPPER.writeValueAsString(snapshot.getConversationSteps()).contains(reason));
            assertFalse(RestrictedTaskErrors.hasDetail(snapshot));
        }
        var raw = stored(memory);
        assertTrue(MAPPER.writeValueAsString(RestrictedTaskErrors.withholdIn(raw)).contains(reason));
        RestrictedTaskErrors.strip(raw);
        assertTrue(MAPPER.writeValueAsString(raw.getConversationOutputs()).contains(reason));
        assertTrue(MAPPER.writeValueAsString(raw.getConversationSteps()).contains(reason));
        assertFalse(MAPPER.writeValueAsString(raw).contains(MemoryKeys.RESTRICTED_TASK_ERRORS.key()));
    }

    @Test
    @DisplayName("say: a chat user reads the generic sentence, an administrator and a viewing editor the reference")
    void sayByAudience() throws Exception {
        var memory = failedTurn(refusal("notGranted"), null);
        caller(true, false, UseCheck.DENIED);
        String asAdmin = said(simple(memory, false));
        assertTrue(asAdmin.contains(REFERENCE), asAdmin);
        assertFalse(asAdmin.contains("restrictedTaskErrors"), asAdmin);

        setUp();
        caller(false, true, UseCheck.ALLOWED);
        String asEditor = said(simple(memory, false));
        assertTrue(asEditor.contains(REFERENCE), asEditor);

        setUp();
        caller(false, true, UseCheck.DENIED);
        assertFalse(said(simple(memory, false)).contains("crm-key"));

        setUp();
        caller(false, false, UseCheck.ALLOWED);
        assertFalse(said(simple(memory, false)).contains("crm-key"));
    }

    @Test
    @DisplayName("the sentence of a refused stored reference is generic too, so an administrator reads the reference behind it")
    void storedReferenceRefusal() throws Exception {
        var memory = failedTurn(new LifecycleException("failed", new StoredReferenceRefusedException("X-Partner-Key")), null);
        var snapshot = simple(memory, false);
        assertTrue(snapshot.getError().message().contains(StoredReferenceRefusedException.CHAT_MESSAGE), snapshot.getError().message());

        caller(false, false, UseCheck.ALLOWED);
        assertFalse(said(simple(memory, false)).contains("X-Partner-Key"));
        setUp();
        caller(true, false, UseCheck.DENIED);
        String asAdmin = said(simple(memory, false));
        assertTrue(asAdmin.contains("X-Partner-Key"), asAdmin);
        assertFalse(asAdmin.contains(StoredReferenceRefusedException.CHAT_MESSAGE), asAdmin);
    }

    @Test
    @DisplayName("reading the conversation follows the same rule, and revealing it changes neither the snapshot nor the memory")
    void readByAudience() throws Exception {
        var memory = failedTurn(refusal("misconfigured"), null);
        var shared = simple(memory, false);
        when(conversationService.readConversation(any(), any(), any(), any())).thenReturn(shared);

        caller(true, false, UseCheck.DENIED);
        var full = engine.readConversation("conv-1", false, false, List.of());
        assertTrue(full.getError().message().contains(REFERENCE));
        assertTrue(MAPPER.writeValueAsString(full.getConversationOutputs()).contains(REFERENCE));

        caller(false, false, UseCheck.DENIED);
        assertFalse(MAPPER.writeValueAsString(engine.readConversation("conv-1", false, false, List.of())).contains("crm-key"));
        assertFalse(MAPPER.writeValueAsString(memory.getCurrentStep().getConversationOutput()).contains("crm-key"));
    }

    @Test
    @DisplayName("the stream's task_failed event carries the generic sentence; the full one travels apart")
    void streamEvent() throws Exception {
        var sink = mock(ConversationEventSink.class);
        failedTurn(refusal("host"), sink);

        var generic = ArgumentCaptor.forClass(String.class);
        var restricted = ArgumentCaptor.forClass(RestrictedTaskErrors.Failure.class);
        verify(sink).onTaskFailed(any(), anyString(), anyLong(), anyString(), generic.capture(), restricted.capture());
        assertFalse(generic.getValue().contains("crm-key"), generic.getValue());
        assertTrue(restricted.getValue().summary().contains(REFERENCE));
        assertEquals(AGENT, restricted.getValue().agentId());
    }

    @Test
    @DisplayName("a turn stored before the rule, with the full text in the entry, is read generically")
    void storedBeforeTheRule() throws Exception {
        String text = "Task 'ai.labs.httpcalls' failed: header references " + REFERENCE;
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setAgentId(AGENT);
        snapshot.setConversationState(ConversationState.ERROR);
        var output = new ConversationOutput();
        output.put(MemoryKeys.TASK_ERRORS, List.of(Map.of("type", "errorDigest", "taskId", "ai.labs.httpcalls", "text", text)));
        snapshot.getConversationOutputs().add(output);
        snapshot.getConversationSteps().add(new ConversationMemorySnapshot.ConversationStepSnapshot());

        var read = ConversationMemoryUtilities.convertSimpleConversationMemorySnapshot(snapshot, false, true, List.of());

        assertFalse(MAPPER.writeValueAsString(read).contains("crm-key"));
        assertEquals(text, RestrictedTaskErrors.reveal(read).getError().message());
        assertFalse(MAPPER.writeValueAsString(RestrictedTaskErrors.withholdIn(snapshot)).contains("crm-key"));
        assertTrue(MAPPER.writeValueAsString(snapshot.getConversationOutputs()).contains("crm-key"), "the stored outputs are not changed");
    }

    @Test
    @DisplayName("a digest an earlier release cut, and one strict write kept as a step datum, are read generically too")
    void cutByAnEarlierRelease() throws Exception {
        String cut = "Task 'ai.labs.httpcalls' failed: API call 'crm' sends $(details omitted) to evil.example:443";
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setAgentId(AGENT);
        snapshot.setConversationState(ConversationState.ERROR);
        var output = new ConversationOutput();
        output.put(MemoryKeys.TASK_ERRORS, List.of(Map.of("type", "errorDigest", "taskId", "ai.labs.httpcalls", "text", cut)));
        snapshot.getConversationOutputs().add(output);
        var step = new ConversationMemorySnapshot.ConversationStepSnapshot();
        var workflow = new ConversationMemorySnapshot.WorkflowRunSnapshot();
        workflow.getLifecycleTasks().add(new ConversationMemorySnapshot.ResultSnapshot("taskError:ai.labs.httpcalls", cut, null, null, null, true));
        step.getWorkflows().add(workflow);
        snapshot.getConversationSteps().add(step);

        var read = ConversationMemoryUtilities.convertSimpleConversationMemorySnapshot(snapshot, true, false, List.of());

        assertFalse(MAPPER.writeValueAsString(read).contains("evil.example"));
        assertEquals(cut, RestrictedTaskErrors.reveal(read).getError().message());
        RestrictedTaskErrors.strip(snapshot);
        assertFalse(MAPPER.writeValueAsString(snapshot).contains("evil.example"));
    }

    @Test
    @DisplayName("a resume that answers with the turn follows the same rule")
    void resumeByAudience() throws Exception {
        var snapshot = simple(failedTurn(refusal("host"), null), false);
        for (boolean admin : new boolean[]{true, false}) {
            setUp();
            caller(admin, false, UseCheck.DENIED);
            var decision = new HitlDecision();
            decision.setVerdict(HitlDecision.HitlVerdict.APPROVED);
            var response = mock(AsyncResponse.class);
            engine.resumeConversation("conv-1", decision, false, true, List.of(), response);
            var handler = ArgumentCaptor.forClass(ConversationResponseHandler.class);
            verify(conversationService).resumeConversation(eq("conv-1"), any(), handler.capture(), any(), any(), any());
            handler.getValue().onComplete(snapshot);
            var body = ArgumentCaptor.forClass(Object.class);
            verify(response).resume(body.capture());

            assertEquals(admin, MAPPER.writeValueAsString(body.getValue()).contains("crm-key"), "admin=" + admin);
        }
    }

    @Test
    @DisplayName("the raw document keeps the full text for an administrator and loses it when stripped")
    void rawDocument() throws Exception {
        var raw = stored(failedTurn(refusal("missing"), null));
        assertTrue(MAPPER.writeValueAsString(raw).contains("crm-key"), "the full text is stored for whoever may read it");

        RestrictedTaskErrors.strip(raw);

        assertFalse(MAPPER.writeValueAsString(raw).contains("crm-key"));
    }

    private static ConversationMemorySnapshot pausedSnapshot(Exception failure) throws Exception {
        var snapshot = stored(failedTurn(failure, null));
        snapshot.setConversationState(ConversationState.AWAITING_HUMAN);
        return snapshot;
    }

    private String approvalStatusFull(Exception failure) throws Exception {
        var paused = pausedSnapshot(failure);
        when(conversationService.getConversationMemorySnapshotForApprover("c")).thenReturn(paused);
        return MAPPER.writeValueAsString(engine.getApprovalStatus("c", "full").getEntity());
    }

    @Test
    @DisplayName("full approval status: a caller outside the configuration audience reads no reference, even with VIEW for all")
    void approvalStatusFullByAudience() throws Exception {
        caller(false, false, UseCheck.ALLOWED);
        when(guard.hasAccess(AGENT, AccessLevel.VIEW)).thenReturn(true);
        assertFalse(approvalStatusFull(refusal("notGranted")).contains(REFERENCE));

        caller(true, false, UseCheck.DENIED);
        assertTrue(approvalStatusFull(refusal("notGranted")).contains(REFERENCE));
    }

    @Test
    @DisplayName("full approval status without VIEW keeps a reason that was judged to be for every caller")
    void approvalStatusFullKeepsPublicReason() throws Exception {
        String status = approvalStatusFull(new LifecycleException("header references ${caller:token}, but nobody is signed in"));

        assertTrue(status.contains("but nobody is signed in"), status);
    }

    @Test
    @DisplayName("an older release, which strips only audit:* from a raw read, withholds the full text too")
    void olderReadersWithholdTheDetail() throws Exception {
        var raw = stored(failedTurn(refusal("notGranted"), null));
        assertTrue(MAPPER.writeValueAsString(raw).contains(REFERENCE));

        ConversationMemoryUtilities.stripAuditData(raw);

        assertFalse(MAPPER.writeValueAsString(raw).contains(REFERENCE));
    }
}
