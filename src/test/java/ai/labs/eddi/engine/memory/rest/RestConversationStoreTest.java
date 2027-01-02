/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory.rest;

import de.undercouch.bson4jackson.BsonFactory;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fasterxml.jackson.databind.ObjectMapper;
import ai.labs.eddi.engine.memory.RestrictedTaskErrors;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.engine.gdpr.erasure.AsyncErasureWriter;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard;
import ai.labs.eddi.engine.gdpr.erasure.ErasureMetrics;
import ai.labs.eddi.engine.gdpr.erasure.InMemoryErasureTombstoneStore;
import ai.labs.eddi.engine.gdpr.erasure.TestErasureGuards;
import java.util.Collection;
import java.util.concurrent.Callable;
import ai.labs.eddi.configs.migration.IMigrationLogStore;
import ai.labs.eddi.configs.migration.V6RenameMigration;
import io.quarkus.security.identity.SecurityIdentity;
import org.mockito.ArgumentCaptor;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.AutoVaultedSecrets;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationPurgeService;
import ai.labs.eddi.engine.memory.IConversationCheckpointStore;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.datastore.IResourceFilter;
import ai.labs.eddi.datastore.serialization.JsonMapperParityTest;
import ai.labs.eddi.datastore.IResourceStore.ResourceModifiedException;
import ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.descriptor.model.ConversationDescriptor;
import ai.labs.eddi.engine.memory.model.ConversationActivitySummary;
import ai.labs.eddi.engine.memory.model.ConversationListingSummary;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.ConversationStatus;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.security.ConversationAccessGuard;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.security.ForbiddenException;
import jakarta.annotation.security.RolesAllowed;
import ai.labs.eddi.engine.model.Deployment.Environment;
import com.mongodb.MongoTimeoutException;
import com.mongodb.client.MongoDatabase;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import ai.labs.eddi.engine.triggermanagement.IUserConversationStore;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import ai.labs.eddi.modules.llm.impl.StandaloneDynamicAgents;
import ai.labs.eddi.utils.PageBounds;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.ParameterizedTest;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link RestConversationStore}.
 */
class RestConversationStoreTest {

    private IDocumentDescriptorStore documentDescriptorStore;
    private IConversationDescriptorStore conversationDescriptorStore;
    private IConversationMemoryStore conversationMemoryStore;
    private IConversationService conversationService;
    private IUserMemoryStore userMemoryStore;
    private IRuntime runtime;
    private ConversationAccessGuard conversationAccessGuard;
    private ResourceAccessGuard resourceAccessGuard;
    private Instance<IAttachmentStore> attachmentStorageInstance;
    private IAttachmentStore attachmentStorage;
    private RestConversationStore restConversationStore;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() throws Exception {
        documentDescriptorStore = mock(IDocumentDescriptorStore.class);
        conversationDescriptorStore = mock(IConversationDescriptorStore.class);
        conversationMemoryStore = mock(IConversationMemoryStore.class);
        // The listing reads a page of summaries at once; route it through the per-id
        // stubs.
        lenient().when(conversationMemoryStore.loadListingSummaries(any())).thenCallRealMethod();
        conversationService = mock(IConversationService.class);
        userMemoryStore = mock(IUserMemoryStore.class);
        runtime = mock(IRuntime.class);
        conversationAccessGuard = mock(ConversationAccessGuard.class);
        resourceAccessGuard = mock(ResourceAccessGuard.class);
        // No named caller by default: actions are attributed to the fallback actor.
        when(conversationAccessGuard.callerActor(anyString())).thenAnswer(inv -> inv.getArgument(0));
        // These tests do not exercise ownership scoping — the caller sees everything,
        // so listing behaves exactly as before this endpoint became owner-filtered.
        when(conversationAccessGuard.seesAllConversations()).thenReturn(true);
        attachmentStorageInstance = mock(Instance.class);
        attachmentStorage = mock(IAttachmentStore.class);
        when(attachmentStorageInstance.isResolvable()).thenReturn(false);

        restConversationStore = new RestConversationStore(
                documentDescriptorStore, conversationDescriptorStore,
                conversationMemoryStore, conversationService, userMemoryStore, runtime, conversationAccessGuard, resourceAccessGuard,
                30, 90, attachmentStorageInstance);
        restConversationStore.erasureGuard = TestErasureGuards.withoutWriters();
    }

    private static ConversationActivitySummary activity(String id, int agentVersion, ConversationState state) {
        return new ConversationActivitySummary(id, state, "agent-1", agentVersion, null);
    }

    @Nested
    @DisplayName("readRawConversationLog")
    class ReadRawConversationLog {

        @Test
        @DisplayName("should delegate to memory store")
        void delegatesToStore() throws Exception {
            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.READY);
            when(conversationMemoryStore.loadConversationMemorySnapshot("conv-1"))
                    .thenReturn(snapshot);

            ConversationMemorySnapshot result = restConversationStore.readRawConversationLog("conv-1");

            assertEquals(ConversationState.READY, result.getConversationState());
        }

        @Test
        @DisplayName("leaves the org out of the response: it is where the record is stored, not part of the log")
        void leavesTheOrgOut() throws Exception {
            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.READY);
            snapshot.setOrgId("default");
            when(conversationMemoryStore.loadConversationMemorySnapshot("conv-1")).thenReturn(snapshot);

            var response = JsonMapperParityTest.restMapper().valueToTree(restConversationStore.readRawConversationLog("conv-1"));

            assertTrue(response.has("conversationState"), response.toString());
            assertFalse(response.has("orgId"), response.toString());
        }

        @Test
        @DisplayName("should throw for null conversationId")
        void throwsForNull() {
            assertThrows(IllegalArgumentException.class,
                    () -> restConversationStore.readRawConversationLog(null));
        }

        private ConversationMemorySnapshot snapshotWithCompiledPrompt() {
            var snapshot = new ConversationMemorySnapshot();
            snapshot.setAgentId("agent-1");
            snapshot.setConversationState(ConversationState.READY);
            var step = new ConversationMemorySnapshot.ConversationStepSnapshot();
            var workflow = new ConversationMemorySnapshot.WorkflowRunSnapshot();
            workflow.getLifecycleTasks().add(new ConversationMemorySnapshot.ResultSnapshot("audit:compiled_prompt", "SYSTEM PROMPT", null,
                    new Date(), null, false));
            workflow.getLifecycleTasks().add(new ConversationMemorySnapshot.ResultSnapshot("audit:token_usage", Map.of("input", 3), null,
                    new Date(), null, false));
            workflow.getLifecycleTasks().add(new ConversationMemorySnapshot.ResultSnapshot("output:text", "hi", null, new Date(), null, true));
            step.getWorkflows().add(workflow);
            snapshot.getConversationSteps().add(step);
            return snapshot;
        }

        private List<String> stepKeys(ConversationMemorySnapshot snapshot) {
            return snapshot.getConversationSteps().getFirst().getWorkflows().getFirst().getLifecycleTasks().stream()
                    .map(ConversationMemorySnapshot.ResultSnapshot::getKey).toList();
        }

        @Test
        @DisplayName("why a vault reference stopped a turn: both reads tell an administrator, not a chat user (#1744)")
        void restrictedTaskErrorsByAudience() throws Exception {
            String full = "Task 'x' failed: header references ${vault:crm-key}";
            var bson = new AtomicBoolean();
            when(conversationMemoryStore.loadConversationMemorySnapshot("conv-1")).thenAnswer(call -> {
                var memory = new ConversationMemory("507f1f77bcf86cd799439011", "agent-1", 1, "user-1");
                memory.setConversationState(ConversationState.ERROR);
                var step = memory.getCurrentStep();
                step.addConversationOutputList(MemoryKeys.TASK_ERRORS, List.of(Map.of("type", "errorDigest", "taskId", "x", "text", "generic")));
                step.set(MemoryKeys.RESTRICTED_TASK_ERRORS, List.of(RestrictedTaskErrors.stored(0, full, full)));
                // As each database stores it: PostgreSQL as JSON, MongoDB as BSON.
                var persistence = SerializationCustomizer.configureObjectMapper(bson.get() ? new ObjectMapper(new BsonFactory()) : new ObjectMapper(),
                        false);
                var snapshot = ConversationMemoryUtilities.convertConversationMemory(memory);
                return persistence.readValue(persistence.writeValueAsBytes(snapshot), ConversationMemorySnapshot.class);
            });
            var mapper = new ObjectMapper().registerModule(new JavaTimeModule());
            for (int run = 0; run < 4; run++) {
                boolean admin = run % 2 == 0;
                bson.set(run > 1);
                when(resourceAccessGuard.isAdmin()).thenReturn(admin);
                // VIEW open to everyone, as with workspaces off: the audience rule still holds.
                when(resourceAccessGuard.hasAccess("agent-1", AccessLevel.VIEW)).thenReturn(true);

                String raw = mapper.writeValueAsString(restConversationStore.readRawConversationLog("conv-1"));
                String simple = mapper.writeValueAsString(restConversationStore.readSimpleConversationLog("conv-1", true, false, List.of()));

                assertEquals(admin, raw.contains("crm-key"), raw);
                assertEquals(admin, simple.contains("crm-key"), simple);
            }
        }

        @Test
        @DisplayName("withholds the compiled system prompt from an owner who only chats, also with workspaces off")
        void withholdsCompiledPromptFromAChatUser() throws Exception {
            when(conversationMemoryStore.loadConversationMemorySnapshot("conv-1")).thenReturn(snapshotWithCompiledPrompt());
            // VIEW open to everyone, as with workspaces off.
            when(resourceAccessGuard.hasAccess("agent-1", AccessLevel.VIEW)).thenReturn(true);

            var keys = stepKeys(restConversationStore.readRawConversationLog("conv-1"));

            assertFalse(keys.contains("audit:compiled_prompt"));
            assertTrue(keys.contains("audit:token_usage"));
            assertTrue(keys.contains("output:text"));
        }

        @Test
        @DisplayName("leaves the file numbering out, from the steps and the redo cache, for an administrator too")
        void leavesFileNumberingOut() throws Exception {
            var snapshot = snapshotWithCompiledPrompt();
            snapshot.getRedoCache().push(snapshotWithCompiledPrompt().getConversationSteps().getFirst());
            for (var step : List.of(snapshot.getConversationSteps().getFirst(), snapshot.getRedoCache().peek())) {
                step.getWorkflows().getFirst().getLifecycleTasks().add(new ConversationMemorySnapshot.ResultSnapshot(
                        "attachments:numbering", List.of("digest-1"), List.of(), new Date(), null, false));
            }
            when(conversationMemoryStore.loadConversationMemorySnapshot("conv-1")).thenReturn(snapshot);
            when(resourceAccessGuard.isAdmin()).thenReturn(true);

            String raw = JsonMapperParityTest.restMapper().writeValueAsString(restConversationStore.readRawConversationLog("conv-1"));

            assertFalse(raw.contains("attachments:numbering") || raw.contains("digest-1"), raw);
            assertTrue(raw.contains("audit:compiled_prompt"), raw);
        }

        @Test
        @DisplayName("keeps the compiled system prompt for an editor who may view the agent, and for an administrator")
        void keepsCompiledPromptForItsAudience() throws Exception {
            when(conversationMemoryStore.loadConversationMemorySnapshot("conv-1")).thenAnswer(call -> snapshotWithCompiledPrompt());
            when(resourceAccessGuard.hasAccess("agent-1", AccessLevel.VIEW)).thenReturn(true);
            SecurityIdentity editor = mock(SecurityIdentity.class);
            when(editor.hasRole("eddi-editor")).thenReturn(true);
            when(resourceAccessGuard.checkPrincipalLevel(eq("agent-1"), any(), any(), eq(false), eq(AccessLevel.VIEW)))
                    .thenReturn(ResourceAccessGuard.UseCheck.ALLOWED);
            restConversationStore.identity = editor;

            assertTrue(stepKeys(restConversationStore.readRawConversationLog("conv-1")).contains("audit:compiled_prompt"));

            restConversationStore.identity = null;
            when(resourceAccessGuard.isAdmin()).thenReturn(true);
            assertTrue(stepKeys(restConversationStore.readRawConversationLog("conv-1")).contains("audit:compiled_prompt"));
        }
    }

    @Nested
    @DisplayName("readSimpleConversationLog")
    class ReadSimpleConversationLog {

        @Test
        @DisplayName("should throw for null conversationId")
        void throwsForNullConversationId() {
            assertThrows(IllegalArgumentException.class,
                    () -> restConversationStore.readSimpleConversationLog(null, true, false, null));
        }

        @Test
        @DisplayName("should throw for null returnDetailed")
        void throwsForNullReturnDetailed() {
            assertThrows(IllegalArgumentException.class,
                    () -> restConversationStore.readSimpleConversationLog("conv-1", null, false, null));
        }

        @Test
        @DisplayName("should throw for null returnCurrentStepOnly")
        void throwsForNullReturnCurrentStepOnly() {
            assertThrows(IllegalArgumentException.class,
                    () -> restConversationStore.readSimpleConversationLog("conv-1", true, null, null));
        }

        @Test
        @DisplayName("should delegate to memory store and convert")
        void delegatesAndConverts() throws Exception {
            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.READY);
            snapshot.setConversationSteps(new ArrayList<>());
            when(conversationMemoryStore.loadConversationMemorySnapshot("conv-1"))
                    .thenReturn(snapshot);

            var result = restConversationStore.readSimpleConversationLog("conv-1", false, false, null);

            assertNotNull(result);
        }
    }

    @Nested
    @DisplayName("reads of a conversation that is not there")
    class MissingConversationReads {

        /**
         * {@code loadConversationMemorySnapshot} answers {@code null} rather than
         * throwing, and these two surfaces passed it straight on. The raw read returned
         * it, which JAX-RS renders as 204 No Content — indistinguishable from an empty
         * conversation that does exist — and the simple read dereferenced it into a 500
         * with an error id. Both endpoints document a 404, which is also what the
         * troubleshooting guide tells people to expect when they are already trying to
         * work out what went wrong.
         */
        @Test
        @DisplayName("the raw read is a 404, not an empty 204")
        void rawReadIsNotFound() throws Exception {
            when(conversationMemoryStore.loadConversationMemorySnapshot("gone")).thenReturn(null);

            assertThrows(ResourceNotFoundException.class,
                    () -> restConversationStore.readRawConversationLog("gone"));
        }

        @Test
        @DisplayName("the simple read is a 404, not a 500")
        void simpleReadIsNotFound() throws Exception {
            when(conversationMemoryStore.loadConversationMemorySnapshot("gone")).thenReturn(null);

            assertThrows(ResourceNotFoundException.class,
                    () -> restConversationStore.readSimpleConversationLog("gone", false, true, null));
        }

        @Test
        @DisplayName("the message names the conversation asked for")
        void messageNamesTheConversation() throws Exception {
            when(conversationMemoryStore.loadConversationMemorySnapshot("gone")).thenReturn(null);

            var thrown = assertThrows(ResourceNotFoundException.class,
                    () -> restConversationStore.readRawConversationLog("gone"));

            assertTrue(thrown.getMessage().contains("gone"), thrown.getMessage());
        }
    }

    private static final String OLD_SECRET = "${vault:agent.u0123456789abcdef.0123456789ab.apiKey}";
    private static final String NEW_SECRET = "${vault:agent.u0123456789abcdef.ba9876543210.apiKey}";

    /**
     * A conversation whose secret was overwritten once, so undo can restore the old
     * slot.
     */
    private static ConversationMemorySnapshot snapshotWithSecretHistory() {
        var memory = new ConversationMemory("aabbccddeeff112233445566", "agent", 1, "user-1");
        memory.getConversationProperties().put("apiKey", vaultedProperty(OLD_SECRET));
        memory.startNextStep();
        var baseline = memory.serializedProperties();
        memory.getConversationProperties().put("apiKey", vaultedProperty(NEW_SECRET));
        memory.recordPropertyChanges(baseline);
        return ConversationMemoryUtilities.convertConversationMemory(memory);
    }

    private static Property vaultedProperty(String reference) {
        var property = new Property("apiKey", reference, Property.Scope.conversation);
        property.setAutoVaulted(Boolean.TRUE);
        return property;
    }

    @Nested
    @DisplayName("deleteConversationLog")
    class DeleteConversationLog {

        @Test
        @DisplayName("should permanently delete when flag is true")
        void permanentDelete() throws Exception {
            restConversationStore.deleteConversationLog("conv-1", true);

            verify(conversationMemoryStore).deleteConversationMemorySnapshot("conv-1");
            verify(conversationDescriptorStore).deleteAllDescriptor("conv-1");
        }

        @Test
        @DisplayName("Finding #44: HITL cleanup before permanently deleting a paused conversation")
        void permanentDelete_paused_runsHitlCleanupFirst() throws Exception {
            when(conversationMemoryStore.getConversationState("conv-paused"))
                    .thenReturn(ConversationState.AWAITING_HUMAN);

            restConversationStore.deleteConversationLog("conv-paused", true);

            // endConversation disarms the schedule, clears the bookmark, audits,
            // and clears the cached state before the document is removed. G4: the
            // pause-terminating end is attributed to system:admin-end.
            verify(conversationService).endConversation("conv-paused", "system:admin-end");
            verify(conversationMemoryStore).deleteConversationMemorySnapshot("conv-paused");
            verify(conversationDescriptorStore).deleteAllDescriptor("conv-paused");
        }

        /**
         * An open conversation that is not paused is ended through the conversation
         * service too: that end is what signals a turn still running (here or on the
         * lease holder) to stop. Whether there is HITL state to clean up is the
         * service's decision (the hitl.approval cancellation audit is written only for
         * a pause; the timeout disarm is idempotent).
         */
        @Test
        @DisplayName("a non-paused open conversation is ended through the service before the permanent delete")
        void permanentDelete_notPaused_endsThroughTheService() throws Exception {
            when(conversationMemoryStore.getConversationState("conv-ready"))
                    .thenReturn(ConversationState.READY);

            restConversationStore.deleteConversationLog("conv-ready", true);

            verify(conversationService).endConversation("conv-ready", "system:admin-end");
            verify(conversationService, never()).endConversation(any());
            verify(conversationMemoryStore).deleteConversationMemorySnapshot("conv-ready");
            verify(conversationDescriptorStore).deleteAllDescriptor("conv-ready");
        }

        @Test
        @DisplayName("an already ended conversation is deleted without ending it again")
        void permanentDelete_ended_skipsTheEnd() throws Exception {
            when(conversationMemoryStore.getConversationState("conv-ended"))
                    .thenReturn(ConversationState.ENDED);

            restConversationStore.deleteConversationLog("conv-ended", true);

            verify(conversationService, never()).endConversation(any());
            verify(conversationService, never()).endConversation(any(), any());
            verify(conversationMemoryStore).deleteConversationMemorySnapshot("conv-ended");
            verify(conversationDescriptorStore).deleteAllDescriptor("conv-ended");
        }

        @Test
        @DisplayName("should not delete snapshot when flag is false")
        void nonPermanentDelete() throws Exception {
            restConversationStore.deleteConversationLog("conv-1", false);

            verify(conversationMemoryStore, never()).deleteConversationMemorySnapshot("conv-1");
            verify(conversationDescriptorStore, never()).deleteAllDescriptor(any());
        }

        @Test
        @DisplayName("soft delete retires the descriptor, so the conversation stops being listed")
        void softDelete_retiresDescriptor() throws Exception {
            // The whole point of the non-permanent branch. It used to do nothing at
            // all — the endpoint answered 204, the descriptor stayed deleted=false,
            // and the Manager's "Conversation deleted" toast sat next to a row that
            // was still there.
            restConversationStore.deleteConversationLog("conv-1", false);

            verify(conversationDescriptorStore).deleteDescriptor("conv-1", 0);
        }

        @Test
        @DisplayName("C1a: soft delete ends an open conversation before retiring its descriptor")
        void softDelete_endsOpenConversationFirst() throws Exception {
            // A soft-deleted conversation left READY stayed drivable over
            // POST /agents/{id} and stayed "active", breaking undeploy-with-end.
            when(conversationMemoryStore.getConversationState("conv-1")).thenReturn(ConversationState.READY);

            restConversationStore.deleteConversationLog("conv-1", false);

            var order = inOrder(conversationService, conversationDescriptorStore);
            order.verify(conversationService).endConversation("conv-1", "system:delete");
            order.verify(conversationDescriptorStore).markEnded("conv-1");
            order.verify(conversationDescriptorStore).deleteDescriptor("conv-1", 0);
        }

        @Test
        @DisplayName("C1a: soft delete of a paused conversation resolves the approval through the service path")
        void softDelete_pausedConversationEndedThroughService() throws Exception {
            when(conversationMemoryStore.getConversationState("conv-paused")).thenReturn(ConversationState.AWAITING_HUMAN);

            restConversationStore.deleteConversationLog("conv-paused", false);

            verify(conversationService).endConversation("conv-paused", "system:delete");
            verify(conversationMemoryStore, never()).setConversationState(anyString(), any());
        }

        @Test
        @DisplayName("#3: soft delete attributes a terminated approval to the deleting caller")
        void softDelete_callerRecordedAsActor() throws Exception {
            when(conversationMemoryStore.getConversationState("conv-paused")).thenReturn(ConversationState.AWAITING_HUMAN);
            when(conversationAccessGuard.callerActor(anyString())).thenReturn("owner-1");

            restConversationStore.deleteConversationLog("conv-paused", false);

            verify(conversationService).endConversation("conv-paused", "owner-1");
        }

        @Test
        @DisplayName("soft delete still ends the conversation when there is no live descriptor to mark")
        void softDelete_noLiveDescriptor_stillEnds() throws Exception {
            when(conversationMemoryStore.getConversationState("conv-1")).thenReturn(ConversationState.READY);
            when(conversationDescriptorStore.markEnded("conv-1")).thenReturn(false);

            restConversationStore.deleteConversationLog("conv-1", false);

            verify(conversationService).endConversation("conv-1", "system:delete");
            verify(conversationDescriptorStore).markEnded("conv-1");
            verify(conversationDescriptorStore, never()).setDescriptor(anyString(), anyInt(), any());
            verify(conversationDescriptorStore).deleteDescriptor("conv-1", 0);
        }

        @Test
        @DisplayName("soft delete of an already ended conversation does not end it again")
        void softDelete_endedConversationNotReEnded() throws Exception {
            when(conversationMemoryStore.getConversationState("conv-1")).thenReturn(ConversationState.ENDED);

            restConversationStore.deleteConversationLog("conv-1", false);

            verify(conversationService, never()).endConversation(anyString(), anyString());
            verify(conversationDescriptorStore).deleteDescriptor("conv-1", 0);
        }

        @Test
        @DisplayName("a permanent delete does not also soft-delete")
        void permanentDelete_doesNotAlsoSoftDelete() throws Exception {
            restConversationStore.deleteConversationLog("conv-1", true);

            // deleteAllDescriptor already removed every version; calling
            // deleteDescriptor afterwards would only raise a spurious not-found.
            verify(conversationDescriptorStore, never()).deleteDescriptor(anyString(), anyInt());
        }

        @Test
        @DisplayName("a concurrent modification is reported, not swallowed")
        void softDelete_concurrentModificationSurfaces() throws Exception {
            doThrow(new ResourceModifiedException("moved"))
                    .when(conversationDescriptorStore).deleteDescriptor("conv-race", 0);

            assertThrows(ResourceStoreException.class,
                    () -> restConversationStore.deleteConversationLog("conv-race", false));
        }

        @Test
        @DisplayName("the ownership gate still runs before a soft delete")
        void softDelete_checksOwnershipFirst() {
            // Delete is irreversible, so it uses the STRICT owner guard (finding 10):
            // a legacy no-owner conversation is refused to a non-admin, not admitted.
            doThrow(new ForbiddenException("not yours"))
                    .when(conversationAccessGuard).requireConversationOwnerStrict(eq("conv-other"), any());

            assertThrows(ForbiddenException.class,
                    () -> restConversationStore.deleteConversationLog("conv-other", false));

            verifyNoInteractions(conversationDescriptorStore);
        }

        @Test
        @DisplayName("should throw for null conversationId")
        void throwsForNull() {
            assertThrows(IllegalArgumentException.class,
                    () -> restConversationStore.deleteConversationLog(null, true));
        }

        @Test
        @DisplayName("a vault failure keeps the conversation: its snapshot is the only record of the secret slots")
        @SuppressWarnings("unchecked")
        void vaultFailureKeepsTheConversation() throws Exception {
            var cleaner = mock(AutoVaultedSecrets.class);
            Instance<AutoVaultedSecrets> cleanerInstance = mock(Instance.class);
            when(cleanerInstance.isResolvable()).thenReturn(true);
            when(cleanerInstance.get()).thenReturn(cleaner);
            restConversationStore.autoVaultedSecretsInstance = cleanerInstance;
            when(conversationMemoryStore.loadConversationMemorySnapshot("conv-1")).thenReturn(snapshotWithSecretHistory());
            when(cleaner.deleteForConversation(any(), any())).thenThrow(new ISecretProvider.SecretProviderException("vault down"));

            assertThrows(ResourceStoreException.class, () -> restConversationStore.deleteConversationLog("conv-1", true));

            verify(conversationMemoryStore, never()).deleteConversationMemorySnapshot("conv-1");
            verify(conversationDescriptorStore, never()).deleteAllDescriptor("conv-1");
        }

        @Test
        @DisplayName("every secret version is swept, including the one only the undo history still references")
        @SuppressWarnings("unchecked")
        void sweepsEverySecretVersion() throws Exception {
            var cleaner = mock(AutoVaultedSecrets.class);
            Instance<AutoVaultedSecrets> cleanerInstance = mock(Instance.class);
            when(cleanerInstance.isResolvable()).thenReturn(true);
            when(cleanerInstance.get()).thenReturn(cleaner);
            restConversationStore.autoVaultedSecretsInstance = cleanerInstance;
            when(conversationMemoryStore.loadConversationMemorySnapshot("conv-1")).thenReturn(snapshotWithSecretHistory());

            restConversationStore.deleteConversationLog("conv-1", true);

            var versions = ArgumentCaptor.forClass(Collection.class);
            verify(cleaner).deleteForConversation(versions.capture(), eq("user-1"));
            var references = ((Collection<Property>) versions.getValue()).stream().map(Property::getValueString).toList();
            assertTrue(references.contains(OLD_SECRET), references.toString());
            assertTrue(references.contains(NEW_SECRET), references.toString());
            verify(conversationMemoryStore).deleteConversationMemorySnapshot("conv-1");
        }

        @Test
        @DisplayName("should delete attachments when storage is resolvable and permanently deleting")
        void deletesAttachments() throws Exception {
            when(attachmentStorageInstance.isResolvable()).thenReturn(true);
            when(attachmentStorageInstance.get()).thenReturn(attachmentStorage);
            when(attachmentStorage.deleteByConversation("conv-1")).thenReturn(3L);

            var store = new RestConversationStore(
                    documentDescriptorStore, conversationDescriptorStore,
                    conversationMemoryStore, conversationService, userMemoryStore, runtime, conversationAccessGuard, resourceAccessGuard,
                    30, 90, attachmentStorageInstance);
            store.erasureGuard = TestErasureGuards.withoutWriters();

            store.deleteConversationLog("conv-1", true);

            verify(attachmentStorage).deleteByConversation("conv-1");
            verify(conversationMemoryStore).deleteConversationMemorySnapshot("conv-1");
            verify(conversationDescriptorStore).deleteAllDescriptor("conv-1");
        }

        @Test
        @DisplayName("should handle attachment deletion failure gracefully")
        void handlesAttachmentDeletionFailure() throws Exception {
            when(attachmentStorageInstance.isResolvable()).thenReturn(true);
            when(attachmentStorageInstance.get()).thenReturn(attachmentStorage);
            when(attachmentStorage.deleteByConversation("conv-1")).thenThrow(new RuntimeException("Storage error"));

            var store = new RestConversationStore(
                    documentDescriptorStore, conversationDescriptorStore,
                    conversationMemoryStore, conversationService, userMemoryStore, runtime, conversationAccessGuard, resourceAccessGuard,
                    30, 90, attachmentStorageInstance);
            store.erasureGuard = TestErasureGuards.withoutWriters();

            // The delete fails and keeps the conversation findable, so it can be retried —
            // it used to delete the memory anyway and leave the attachments orphaned.
            assertThrows(ResourceStoreException.class, () -> store.deleteConversationLog("conv-1", true));
            verify(conversationMemoryStore, never()).deleteConversationMemorySnapshot("conv-1");
            verify(conversationDescriptorStore, never()).deleteAllDescriptor("conv-1");
        }
    }

    @Nested
    @DisplayName("A3 — conversation store roles")
    class ConversationStoreRoles {

        @Test
        @DisplayName("the deployment-wide bulk delete is admin-only")
        void bulkDeleteIsAdminOnly() throws Exception {
            RolesAllowed roles = IRestConversationStore.class
                    .getMethod("permanentlyDeleteEndedConversationLogs", Integer.class)
                    .getAnnotation(RolesAllowed.class);

            assertNotNull(roles, "permanentlyDeleteEndedConversationLogs must declare @RolesAllowed");
            assertEquals(List.of("eddi-admin"), Arrays.asList(roles.value()));
        }

        @Test
        @DisplayName("C1b: listing and bulk-ending an agent's active conversations need an operator role")
        void activeAndEndAreRoleGated() throws Exception {
            // They carried no role at all, so any authenticated principal — even one
            // holding no eddi-* role — could list every user's open conversation ids
            // and end any of them. Same roles as undeploy, which ends them all.
            RolesAllowed active = IRestConversationStore.class
                    .getMethod("getActiveConversations", String.class, Integer.class)
                    .getAnnotation(RolesAllowed.class);
            RolesAllowed end = IRestConversationStore.class
                    .getMethod("endActiveConversations", List.class, String.class)
                    .getAnnotation(RolesAllowed.class);

            assertNotNull(active, "getActiveConversations must declare @RolesAllowed");
            assertNotNull(end, "endActiveConversations must declare @RolesAllowed");
            assertEquals(List.of("eddi-admin", "eddi-editor"), Arrays.asList(active.value()));
            assertEquals(List.of("eddi-admin", "eddi-editor"), Arrays.asList(end.value()));
        }

        @Test
        @DisplayName("the deployment-wide bulk end of inactive conversations is admin-only, like the bulk delete")
        void endInactiveIsAdminOnly() throws Exception {
            RolesAllowed roles = IRestConversationStore.class
                    .getMethod("endInactiveConversations", Integer.class, String.class, boolean.class)
                    .getAnnotation(RolesAllowed.class);

            assertNotNull(roles, "endInactiveConversations must declare @RolesAllowed");
            assertEquals(List.of("eddi-admin"), Arrays.asList(roles.value()));
        }
    }

    @Nested
    @DisplayName("endInactiveConversations")
    class EndInactiveConversations {

        private AuditLedgerService auditLedger;

        @BeforeEach
        void ledger() {
            auditLedger = mock(AuditLedgerService.class);
            when(auditLedger.isEnabled()).thenReturn(true);
            restConversationStore.auditLedgerService = auditLedger;
        }

        @SuppressWarnings("unchecked")
        private Map<String, Object> bodyOf(Response response) {
            return (Map<String, Object>) response.getEntity();
        }

        @Test
        @DisplayName("ends READY conversations idle past the cutoff in one store call and returns the count")
        void endsInTheStore() throws Exception {
            when(conversationMemoryStore.endIdleConversations(any(), any(), any(), anyBoolean())).thenReturn(42L);
            Instant before = Instant.now();

            Response response = restConversationStore.endInactiveConversations(30, null, false);

            assertEquals(200, response.getStatus());
            assertEquals(42L, bodyOf(response).get("count"));
            assertEquals(false, bodyOf(response).get("dryRun"));
            ArgumentCaptor<Instant> cutoff = ArgumentCaptor.forClass(Instant.class);
            verify(conversationMemoryStore).endIdleConversations(cutoff.capture(), isNull(), eq("idle"), eq(false));
            // 30 days before "now", give or take the test's own run time
            assertFalse(cutoff.getValue().isBefore(before.minus(Duration.ofDays(30))));
            assertFalse(cutoff.getValue().isAfter(Instant.now().minus(Duration.ofDays(30))));
            // nothing was loaded, and no conversation was ended one by one
            verifyNoInteractions(conversationService);
            verify(conversationMemoryStore, never()).loadActiveConversationMemorySnapshot(any(), any());
        }

        @Test
        @DisplayName("dryRun asks the store to count only and reports it")
        void dryRunOnlyCounts() throws Exception {
            when(conversationMemoryStore.endIdleConversations(any(), any(), any(), eq(true))).thenReturn(7L);

            Response response = restConversationStore.endInactiveConversations(30, null, true);

            assertEquals(7L, bodyOf(response).get("count"));
            assertEquals(true, bodyOf(response).get("dryRun"));
            verify(conversationMemoryStore).endIdleConversations(any(), isNull(), eq("idle"), eq(true));
        }

        @Test
        @DisplayName("an agentId restricts the store call to that agent; a blank one means every agent")
        void agentFilter() throws Exception {
            when(conversationMemoryStore.endIdleConversations(any(), any(), any(), anyBoolean())).thenReturn(1L);

            restConversationStore.endInactiveConversations(30, "a1a1a1a1a1a1a1a1a1a1a1a1", false);
            restConversationStore.endInactiveConversations(30, "", false);

            verify(conversationMemoryStore).endIdleConversations(any(), eq("a1a1a1a1a1a1a1a1a1a1a1a1"), eq("idle"), eq(false));
            verify(conversationMemoryStore).endIdleConversations(any(), isNull(), eq("idle"), eq(false));
        }

        @Test
        @DisplayName("inactiveForDays is required and must be at least 1 — 0 would end every open conversation")
        void validatesInactiveForDays() throws Exception {
            assertThrows(BadRequestException.class, () -> restConversationStore.endInactiveConversations(null, null, false));
            assertThrows(BadRequestException.class, () -> restConversationStore.endInactiveConversations(0, null, false));
            assertThrows(BadRequestException.class, () -> restConversationStore.endInactiveConversations(-5, null, true));

            verifyNoInteractions(conversationMemoryStore);
        }

        @Test
        @DisplayName("records an audit entry naming the actor, the cutoff, the agent and the count")
        void audited() throws Exception {
            when(conversationMemoryStore.endIdleConversations(any(), any(), any(), anyBoolean())).thenReturn(5L);

            restConversationStore.endInactiveConversations(90, "a1a1a1a1a1a1a1a1a1a1a1a1", false);

            ArgumentCaptor<AuditEntry> entry = ArgumentCaptor.forClass(AuditEntry.class);
            verify(auditLedger).submit(entry.capture());
            assertEquals(RestConversationStore.BULK_END_ACTOR, entry.getValue().output().get("actor"));
            assertEquals(90, entry.getValue().output().get("inactiveForDays"));
            assertEquals(5L, entry.getValue().output().get("count"));
            assertEquals("a1a1a1a1a1a1a1a1a1a1a1a1", entry.getValue().output().get("agentId"));
        }

        @Test
        @DisplayName("a failing audit never fails the operation")
        void auditFailureIsSwallowed() throws Exception {
            when(conversationMemoryStore.endIdleConversations(any(), any(), any(), anyBoolean())).thenReturn(5L);
            doThrow(new RuntimeException("ledger down")).when(auditLedger).submit(any());

            Response response = restConversationStore.endInactiveConversations(90, null, false);

            assertEquals(5L, bodyOf(response).get("count"));
        }
    }

    /**
     * The interface javadoc claims the per-conversation operations are owner-scoped
     * through {@code ConversationAccessGuard}. These pin that claim: none of the
     * three may touch the stores when the guard denies, and each must consult the
     * guard on every call. Without the guard any authenticated caller could read
     * (raw memory document included) or permanently delete any conversation whose
     * id they learned.
     */
    @Nested
    @DisplayName("per-conversation operations are owner-scoped")
    class PerConversationOwnerScoping {

        @Test
        @DisplayName("readRawConversationLog denies a foreign conversation and never loads it")
        void rawReadIsGuarded() throws Exception {
            doThrow(new ForbiddenException("Access denied: you do not own this conversation"))
                    .when(conversationAccessGuard).requireConversationOwner("conv-of-user-a");

            assertThrows(ForbiddenException.class,
                    () -> restConversationStore.readRawConversationLog("conv-of-user-a"));

            verify(conversationMemoryStore, never()).loadConversationMemorySnapshot(anyString());
        }

        @Test
        @DisplayName("readSimpleConversationLog denies a foreign conversation and never loads it")
        void simpleReadIsGuarded() throws Exception {
            doThrow(new ForbiddenException("Access denied: you do not own this conversation"))
                    .when(conversationAccessGuard).requireConversationRead("conv-of-user-a");

            assertThrows(ForbiddenException.class,
                    () -> restConversationStore.readSimpleConversationLog("conv-of-user-a", false, false, null));

            verify(conversationMemoryStore, never()).loadConversationMemorySnapshot(anyString());
        }

        @Test
        @DisplayName("deleteConversationLog denies a foreign conversation and deletes nothing")
        void deleteIsGuarded() {
            // Delete uses the strict owner guard (finding 10).
            doThrow(new ForbiddenException("Access denied: you do not own this conversation"))
                    .when(conversationAccessGuard).requireConversationOwnerForPermanentDelete("conv-of-user-a");

            assertThrows(ForbiddenException.class,
                    () -> restConversationStore.deleteConversationLog("conv-of-user-a", true));

            verifyNoInteractions(conversationMemoryStore);
            verifyNoInteractions(conversationDescriptorStore);
            verifyNoInteractions(conversationService);
        }

        @Test
        @DisplayName("the owner check runs on every per-conversation call")
        void guardIsConsultedOnEveryCall() throws Exception {
            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.READY);
            snapshot.setConversationSteps(new ArrayList<>());
            when(conversationMemoryStore.loadConversationMemorySnapshot("conv-1")).thenReturn(snapshot);

            restConversationStore.readRawConversationLog("conv-1");
            restConversationStore.readSimpleConversationLog("conv-1", false, false, null);
            restConversationStore.deleteConversationLog("conv-1", false);

            // The raw document is owner-only; the simple log admits a reviewing
            // maintainer; the irreversible delete uses the strict owner variant
            // (finding 10) — no reviewer, no unowned legacy row.
            verify(conversationAccessGuard, times(1)).requireConversationOwner("conv-1");
            verify(conversationAccessGuard, times(1)).requireConversationRead("conv-1");
            verify(conversationAccessGuard, times(1)).requireConversationOwnerStrict(eq("conv-1"), any());
            verify(conversationAccessGuard, never()).requireConversationOwnerForPermanentDelete(anyString());
        }

        @Test
        @DisplayName("a reviewing maintainer sees the dialogue, never the person's properties or the detailed view")
        void reviewerSeesLess() throws Exception {
            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.READY);
            snapshot.setConversationSteps(new ArrayList<>());
            snapshot.getConversationProperties().put("favourite_food", new Property("favourite_food", "sushi", Property.Scope.longTerm));
            when(conversationMemoryStore.loadConversationMemorySnapshot("conv-1")).thenReturn(snapshot);

            when(conversationAccessGuard.requireConversationRead("conv-1")).thenReturn(new ConversationAccessGuard.ConversationRead("alice", false));
            var owners = restConversationStore.readSimpleConversationLog("conv-1", false, false, null);
            assertNotNull(owners.getConversationProperties(), "the owner keeps their properties");
            assertFalse(owners.getConversationProperties().isEmpty(), "the owner keeps their properties");

            when(conversationAccessGuard.requireConversationRead("conv-1")).thenReturn(new ConversationAccessGuard.ConversationRead("alice", true));
            when(conversationAccessGuard.retainReviewableSteps(any())).thenReturn(new ConversationAccessGuard.ReviewScope(List.of(0), 1));
            var reviewers = restConversationStore.readSimpleConversationLog("conv-1", true, false, null);
            assertTrue(reviewers.getConversationProperties() == null || reviewers.getConversationProperties().isEmpty(),
                    "long-term memory is not the reviewer's to read");
        }
    }

    @Nested
    @DisplayName("permanentlyDeleteEndedConversationLogs")
    class PermanentlyDeleteEndedConversations {

        // A3: this sweep deletes EVERY ended conversation in the deployment older
        // than the given age. An absent or sub-day age is rejected (400) rather
        // than silently treated as "everything" — and nothing is deleted.
        @Test
        @DisplayName("should reject a missing deleteOlderThanDays with 400 and delete nothing")
        void nullDays() {
            assertThrows(BadRequestException.class,
                    () -> restConversationStore.permanentlyDeleteEndedConversationLogs(null));

            verifyNoInteractions(conversationMemoryStore);
        }

        @Test
        @DisplayName("should reject deleteOlderThanDays=-1 with 400 and delete nothing")
        void negativeDays() {
            assertThrows(BadRequestException.class,
                    () -> restConversationStore.permanentlyDeleteEndedConversationLogs(-1));

            verifyNoInteractions(conversationMemoryStore);
        }

        @Test
        @DisplayName("should delete old ended conversations")
        void deletesOldConversations() throws Exception {
            when(conversationMemoryStore.getEndedConversationIds())
                    .thenReturn(List.of("conv-old"));
            var descriptor = new DocumentDescriptor();
            // Set to 100 days ago
            descriptor.setLastModifiedOn(new Date(System.currentTimeMillis() - 100L * 24 * 60 * 60 * 1000));
            when(documentDescriptorStore.readDescriptor("conv-old", 0)).thenReturn(descriptor);

            Integer result = restConversationStore.permanentlyDeleteEndedConversationLogs(30);

            assertEquals(1, result);
            verify(conversationMemoryStore).deleteConversationMemorySnapshot("conv-old");
            verify(documentDescriptorStore).deleteAllDescriptor("conv-old", ChangeKind.NONE);
            verify(conversationDescriptorStore).deleteAllDescriptor("conv-old");
        }

        @Test
        @DisplayName("the sweep erases the async-written rows of what it deletes first, with one barrier, and keeps a conversation it could not")
        void sweepGivesTheErasureGuarantee() throws Exception {
            // An async writer whose rows of conv-stuck cannot be erased right now.
            Map<String, String> rows = new HashMap<>(Map.of("r1", "conv-a", "r2", "conv-stuck", "r3", "conv-b"));
            AtomicInteger drains = new AtomicInteger();
            AsyncErasureWriter writer = new AsyncErasureWriter() {
                @Override
                public String name() {
                    return "fake";
                }

                @Override
                public boolean awaitDrained(Duration timeout) {
                    drains.incrementAndGet();
                    return true;
                }

                @Override
                public void removeRow(String rowId) {
                    rows.remove(rowId);
                }

                @Override
                public long eraseConversation(String conversationId) {
                    return "conv-stuck".equals(conversationId) ? 0 : rows.values().removeIf(conversationId::equals) ? 1 : 0;
                }

                @Override
                public long countForConversation(String conversationId) {
                    return rows.values().stream().filter(conversationId::equals).count();
                }
            };
            restConversationStore.erasureGuard = new ErasureGuard(new InMemoryErasureTombstoneStore(), List.of(writer),
                    new ErasureMetrics(new SimpleMeterRegistry()), Duration.ofDays(400), Duration.ofSeconds(1), Duration.ofMinutes(5),
                    Clock.systemUTC());
            when(conversationMemoryStore.getEndedConversationIds()).thenReturn(List.of("conv-a", "conv-stuck", "conv-b"));
            var old = new DocumentDescriptor();
            old.setLastModifiedOn(new Date(System.currentTimeMillis() - 100L * 24 * 60 * 60 * 1000));
            when(documentDescriptorStore.readDescriptor(anyString(), eq(0))).thenReturn(old);
            doAnswer(inv -> {
                assertFalse(rows.containsValue(inv.getArgument(0)), "the guarded erasure ran before the snapshot delete");
                return null;
            }).when(conversationMemoryStore).deleteConversationMemorySnapshot(anyString());

            Integer deleted = restConversationStore.permanentlyDeleteEndedConversationLogs(30);

            assertEquals(2, deleted);
            assertEquals(1, drains.get(), "one drain barrier for the whole sweep");
            verify(conversationMemoryStore).deleteConversationMemorySnapshot("conv-a");
            verify(conversationMemoryStore).deleteConversationMemorySnapshot("conv-b");
            verify(conversationMemoryStore, never()).deleteConversationMemorySnapshot("conv-stuck");
            verify(documentDescriptorStore, never()).deleteAllDescriptor(eq("conv-stuck"), any());
            assertEquals(Map.of("r2", "conv-stuck"), rows, "kept, with its rows, for the next run");
        }

        @Test
        @DisplayName("without an erasure guard the sweep deletes nothing")
        void sweepWithoutAGuardDeletesNothing() throws Exception {
            restConversationStore.erasureGuard = null;
            when(conversationMemoryStore.getEndedConversationIds()).thenReturn(List.of("conv-old"));
            var old = new DocumentDescriptor();
            old.setLastModifiedOn(new Date(System.currentTimeMillis() - 100L * 24 * 60 * 60 * 1000));
            when(documentDescriptorStore.readDescriptor("conv-old", 0)).thenReturn(old);

            assertEquals(0, restConversationStore.permanentlyDeleteEndedConversationLogs(30));
            verify(conversationMemoryStore, never()).deleteConversationMemorySnapshot(anyString());
        }

        @SuppressWarnings("unchecked")
        private IConversationCheckpointStore givenCheckpointStore() {
            IConversationCheckpointStore checkpoints = mock(IConversationCheckpointStore.class);
            Instance<IConversationCheckpointStore> checkpointInstance = mock(Instance.class);
            when(checkpointInstance.isResolvable()).thenReturn(true);
            when(checkpointInstance.get()).thenReturn(checkpoints);
            Instance<IHitlToolJournalStore> journalInstance = mock(Instance.class);
            when(journalInstance.isResolvable()).thenReturn(false);
            Instance<AutoVaultedSecrets> vault = mock(Instance.class);
            when(vault.isResolvable()).thenReturn(false);
            restConversationStore.conversationPurgeService = new ConversationPurgeService(conversationMemoryStore, conversationDescriptorStore,
                    conversationService, vault, attachmentStorageInstance, checkpointInstance, journalInstance);
            restConversationStore.conversationPurgeService.useErasureGuard(TestErasureGuards.withoutWriters());
            return checkpoints;
        }

        @Test
        @DisplayName("the sweep deletes a swept conversation's memory checkpoints before its snapshot")
        void deletesCheckpointsOfSweptConversation() throws Exception {
            IConversationCheckpointStore checkpoints = givenCheckpointStore();
            when(conversationMemoryStore.getEndedConversationIds()).thenReturn(List.of("conv-old"));
            var descriptor = new DocumentDescriptor();
            descriptor.setLastModifiedOn(new Date(System.currentTimeMillis() - 100L * 24 * 60 * 60 * 1000));
            when(documentDescriptorStore.readDescriptor("conv-old", 0)).thenReturn(descriptor);

            assertEquals(1, restConversationStore.permanentlyDeleteEndedConversationLogs(30));

            var order = inOrder(checkpoints, conversationMemoryStore);
            order.verify(checkpoints).deleteByConversationId("conv-old");
            order.verify(conversationMemoryStore).deleteConversationMemorySnapshot("conv-old");
        }

        @Test
        @DisplayName("a checkpoint delete that fails keeps the conversation — snapshot and descriptors — for the next run")
        void failedCheckpointDeleteKeepsTheConversation() throws Exception {
            IConversationCheckpointStore checkpoints = givenCheckpointStore();
            when(checkpoints.deleteByConversationId("conv-old")).thenThrow(new IllegalStateException("store down"));
            when(conversationMemoryStore.getEndedConversationIds()).thenReturn(List.of("conv-old"));
            var descriptor = new DocumentDescriptor();
            descriptor.setLastModifiedOn(new Date(System.currentTimeMillis() - 100L * 24 * 60 * 60 * 1000));
            when(documentDescriptorStore.readDescriptor("conv-old", 0)).thenReturn(descriptor);

            assertEquals(0, restConversationStore.permanentlyDeleteEndedConversationLogs(30));

            verify(conversationMemoryStore, never()).deleteConversationMemorySnapshot("conv-old");
            verify(documentDescriptorStore, never()).deleteAllDescriptor(eq("conv-old"), any());
            verify(conversationDescriptorStore, never()).deleteAllDescriptor("conv-old");
        }

        @SuppressWarnings("unchecked")
        private IUserConversationStore givenMappings(UserConversation... mappings) throws Exception {
            IUserConversationStore store = mock(IUserConversationStore.class);
            Instance<IUserConversationStore> instance = mock(Instance.class);
            when(instance.isResolvable()).thenReturn(true);
            when(instance.get()).thenReturn(store);
            restConversationStore.userConversationStoreInstance = instance;
            when(store.getAllForUser("owner-1")).thenReturn(List.of(mappings));
            var conversationDescriptor = new ConversationDescriptor();
            conversationDescriptor.setUserId("owner-1");
            when(conversationDescriptorStore.readDescriptor("conv-old", 0)).thenReturn(conversationDescriptor);
            when(conversationMemoryStore.getEndedConversationIds()).thenReturn(List.of("conv-old"));
            var descriptor = new DocumentDescriptor();
            descriptor.setLastModifiedOn(new Date(System.currentTimeMillis() - 100L * 24 * 60 * 60 * 1000));
            when(documentDescriptorStore.readDescriptor("conv-old", 0)).thenReturn(descriptor);
            return store;
        }

        @Test
        @DisplayName("deletes the channel mappings of a swept conversation, and only those")
        void deletesTheSweptConversationsMappings() throws Exception {
            IUserConversationStore mappings = givenMappings(
                    new UserConversation("channel:openai:a:h:1", "owner-1", Environment.production, "a", "conv-old"),
                    new UserConversation("channel:openai:a:h:2", "owner-1", Environment.production, "a", "conv-live"));

            assertEquals(1, restConversationStore.permanentlyDeleteEndedConversationLogs(30));

            verify(mappings).deleteUserConversationIfMatches("channel:openai:a:h:1", "owner-1", "conv-old");
            verify(mappings, never()).deleteUserConversationIfMatches(eq("channel:openai:a:h:2"), any(), any());
        }

        @Test
        @DisplayName("a failing mapping store does not stop the sweep")
        void aFailingMappingStoreDoesNotStopTheSweep() throws Exception {
            IUserConversationStore mappings = givenMappings();
            when(mappings.getAllForUser("owner-1")).thenThrow(new ResourceStoreException("down"));

            assertEquals(1, restConversationStore.permanentlyDeleteEndedConversationLogs(30));

            verify(conversationMemoryStore).deleteConversationMemorySnapshot("conv-old");
        }

        @Test
        @DisplayName("should not delete recent conversations")
        void doesNotDeleteRecent() throws Exception {
            when(conversationMemoryStore.getEndedConversationIds())
                    .thenReturn(List.of("conv-recent"));
            var descriptor = new DocumentDescriptor();
            descriptor.setLastModifiedOn(new Date()); // now
            when(documentDescriptorStore.readDescriptor("conv-recent", 0)).thenReturn(descriptor);

            Integer result = restConversationStore.permanentlyDeleteEndedConversationLogs(30);

            assertEquals(0, result);
            verify(conversationMemoryStore, never()).deleteConversationMemorySnapshot("conv-recent");
            verify(conversationDescriptorStore, never()).deleteAllDescriptor(any());
        }

        @Test
        @DisplayName("should handle orphaned conversations without descriptor")
        void handlesOrphaned() throws Exception {
            when(conversationMemoryStore.getEndedConversationIds())
                    .thenReturn(List.of("conv-orphan"));
            when(documentDescriptorStore.readDescriptor("conv-orphan", 0))
                    .thenThrow(new ResourceNotFoundException("not found"));

            Integer result = restConversationStore.permanentlyDeleteEndedConversationLogs(30);

            assertEquals(0, result);
            verify(conversationMemoryStore).deleteConversationMemorySnapshot("conv-orphan");
            verify(conversationDescriptorStore).deleteAllDescriptor("conv-orphan");
        }

        @Test
        @DisplayName("a soft-deleted conversation ages out on the retention schedule, not on the next sweep")
        void softDeletedWithinRetentionIsKept() throws Exception {
            // Soft delete now ends the conversation, so it reaches this sweep with no
            // live descriptor. Without the archive check it was purged at once,
            // however recently it was used.
            when(conversationMemoryStore.getEndedConversationIds()).thenReturn(List.of("conv-soft"));
            when(documentDescriptorStore.readDescriptor("conv-soft", 0)).thenThrow(new ResourceNotFoundException("archived"));
            var archived = new ConversationDescriptor();
            archived.setLastModifiedOn(new Date());
            when(conversationDescriptorStore.readDescriptorWithHistory("conv-soft", 0)).thenReturn(archived);

            Integer result = restConversationStore.permanentlyDeleteEndedConversationLogs(30);

            assertEquals(0, result);
            verify(conversationMemoryStore, never()).deleteConversationMemorySnapshot("conv-soft");
            verify(conversationDescriptorStore, never()).deleteAllDescriptor("conv-soft");
        }

        @Test
        @DisplayName("a soft-deleted conversation past retention is removed")
        void softDeletedPastRetentionIsRemoved() throws Exception {
            when(conversationMemoryStore.getEndedConversationIds()).thenReturn(List.of("conv-soft-old"));
            when(documentDescriptorStore.readDescriptor("conv-soft-old", 0)).thenThrow(new ResourceNotFoundException("archived"));
            var archived = new ConversationDescriptor();
            archived.setLastModifiedOn(new Date(System.currentTimeMillis() - 100L * 86400_000L));
            when(conversationDescriptorStore.readDescriptorWithHistory("conv-soft-old", 0)).thenReturn(archived);

            Integer result = restConversationStore.permanentlyDeleteEndedConversationLogs(30);

            // #6: an aged-out soft delete is an ordinary retention deletion and counts.
            assertEquals(1, result);
            verify(conversationMemoryStore).deleteConversationMemorySnapshot("conv-soft-old");
            verify(conversationDescriptorStore).deleteAllDescriptor("conv-soft-old");
        }

        @Test
        @DisplayName("a soft-deleted conversation whose archive has no date is treated as past retention")
        void softDeletedWithoutDateIsRemoved() throws Exception {
            when(conversationMemoryStore.getEndedConversationIds()).thenReturn(List.of("conv-undated"));
            when(documentDescriptorStore.readDescriptor("conv-undated", 0)).thenThrow(new ResourceNotFoundException("archived"));
            when(conversationDescriptorStore.readDescriptorWithHistory("conv-undated", 0)).thenReturn(new ConversationDescriptor());

            Integer result = restConversationStore.permanentlyDeleteEndedConversationLogs(30);

            assertEquals(1, result);
            verify(conversationMemoryStore).deleteConversationMemorySnapshot("conv-undated");
        }

        @Test
        @DisplayName("A3: deleteOlderThanDays=0 is rejected — it would wipe every ended conversation")
        void zeroIsRejected() {
            assertThrows(BadRequestException.class,
                    () -> restConversationStore.permanentlyDeleteEndedConversationLogs(0));

            // The whole point: not a single conversation may be touched.
            verifyNoInteractions(conversationMemoryStore);
            verifyNoInteractions(documentDescriptorStore);
            verifyNoInteractions(conversationDescriptorStore);
        }

        @Test
        @DisplayName("A3: the smallest accepted age is 1 day, and it still deletes")
        void oneDayIsAccepted() throws Exception {
            when(conversationMemoryStore.getEndedConversationIds())
                    .thenReturn(List.of("conv-1"));
            var descriptor = new DocumentDescriptor();
            // Set to 2 days ago so it's reliably older than the 1-day threshold
            descriptor.setLastModifiedOn(new Date(System.currentTimeMillis() - 2 * 86400_000L));
            when(documentDescriptorStore.readDescriptor("conv-1", 0)).thenReturn(descriptor);

            Integer result = restConversationStore.permanentlyDeleteEndedConversationLogs(1);

            assertEquals(1, result);
        }
    }

    @Nested
    @DisplayName("getActiveConversations")
    class GetActiveConversations {

        @Test
        @DisplayName("should return active conversation statuses")
        void returnsStatuses() throws Exception {
            when(conversationMemoryStore.loadOpenConversationActivity(eq("agent-1"), eq(1), isNull(), anyInt()))
                    .thenReturn(List.of(activity("conv-1", 1, ConversationState.READY)));
            var convDesc = new ConversationDescriptor();
            convDesc.setLastModifiedOn(new Date());
            when(conversationDescriptorStore.readDescriptor("conv-1", 0))
                    .thenReturn(convDesc);

            List<ConversationStatus> result = restConversationStore.getActiveConversations("agent-1", 1);

            assertEquals(1, result.size());
            assertEquals("conv-1", result.get(0).getConversationId());
            assertEquals(ConversationState.READY, result.get(0).getConversationState());
        }

        /**
         * With tens of thousands of open conversations of several hundred KB each this
         * listing ran out of heap, because it loaded every conversation in full just to
         * read three fields.
         */
        @Test
        @DisplayName("never loads a conversation in full — the listing is built from the projection")
        void neverLoadsFullSnapshots() throws Exception {
            when(conversationMemoryStore.loadOpenConversationActivity(eq("agent-1"), eq(1), isNull(), anyInt()))
                    .thenReturn(List.of(activity("conv-1", 1, ConversationState.READY)));
            when(conversationDescriptorStore.readDescriptor("conv-1", 0)).thenReturn(new ConversationDescriptor());

            restConversationStore.getActiveConversations("agent-1", 1);

            verify(conversationMemoryStore, never()).loadActiveConversationMemorySnapshot(any(), any());
            verify(conversationMemoryStore, never()).loadConversationMemorySnapshot(any());
        }

        @Test
        @DisplayName("pages through every batch, keyed on the last id of the previous one")
        void pagesThroughEveryBatch() throws Exception {
            when(conversationMemoryStore.loadOpenConversationActivity(eq("agent-1"), eq(1), isNull(), anyInt()))
                    .thenReturn(List.of(activity("conv-1", 1, ConversationState.READY)));
            when(conversationMemoryStore.loadOpenConversationActivity(eq("agent-1"), eq(1), eq("conv-1"), anyInt()))
                    .thenReturn(List.of(activity("conv-2", 1, ConversationState.IN_PROGRESS)));
            when(conversationDescriptorStore.readDescriptor(anyString(), eq(0))).thenReturn(new ConversationDescriptor());

            List<ConversationStatus> result = restConversationStore.getActiveConversations("agent-1", 1);

            assertEquals(List.of("conv-1", "conv-2"), result.stream().map(ConversationStatus::getConversationId).toList());
        }

        @Test
        @DisplayName("should throw for null agentId")
        void throwsForNull() {
            assertThrows(IllegalArgumentException.class,
                    () -> restConversationStore.getActiveConversations(null, 1));
        }

        @Test
        @DisplayName("C1b: requires EDIT access on the agent before listing anything")
        void requiresEditAccess() {
            doThrow(new ForbiddenException("no edit"))
                    .when(resourceAccessGuard).requireAccess("agent-1", AccessLevel.EDIT, "agent");

            assertThrows(ForbiddenException.class, () -> restConversationStore.getActiveConversations("agent-1", 1));

            verifyNoInteractions(conversationMemoryStore);
        }

        @Test
        @DisplayName("a conversation soft-deleted while open does not fail the listing — it falls back to the archived descriptor")
        void softDeletedActiveConversationDoesNotFailListing() throws Exception {
            // Regression: readDescriptor threw NotFound for it, which failed the whole
            // listing and with it undeploy-with-end — triggerable by any user
            // soft-deleting their own open conversation.
            when(conversationMemoryStore.loadOpenConversationActivity(eq("agent-1"), eq(1), isNull(), anyInt()))
                    .thenReturn(List.of(activity("conv-soft", 1, ConversationState.READY), activity("conv-gone", 1, ConversationState.READY)));
            when(conversationDescriptorStore.readDescriptor(anyString(), eq(0))).thenThrow(new ResourceNotFoundException("archived"));
            var archived = new ConversationDescriptor();
            var lastModified = new Date(1_000L);
            archived.setLastModifiedOn(lastModified);
            when(conversationDescriptorStore.readDescriptorWithHistory("conv-soft", 0)).thenReturn(archived);
            when(conversationDescriptorStore.readDescriptorWithHistory("conv-gone", 0))
                    .thenThrow(new ResourceNotFoundException("nothing"));

            List<ConversationStatus> result = restConversationStore.getActiveConversations("agent-1", 1);

            assertEquals(2, result.size());
            assertEquals(lastModified, result.get(0).getLastInteraction());
            assertNull(result.get(1).getLastInteraction());
        }

        @Test
        @DisplayName("a null agentVersion lists every version, reporting each snapshot's own version")
        void nullVersionMeansEveryVersion() throws Exception {
            when(conversationMemoryStore.loadOpenConversationActivity(eq("agent-1"), isNull(), isNull(), anyInt()))
                    .thenReturn(List.of(activity("conv-v1", 1, ConversationState.READY), activity("conv-v2", 2, ConversationState.IN_PROGRESS)));
            var convDesc = new ConversationDescriptor();
            convDesc.setLastModifiedOn(new Date());
            when(conversationDescriptorStore.readDescriptor(anyString(), eq(0))).thenReturn(convDesc);

            List<ConversationStatus> result = restConversationStore.getActiveConversations("agent-1", null);

            assertEquals(2, result.size());
            assertEquals(1, result.get(0).getAgentVersion());
            assertEquals(2, result.get(1).getAgentVersion());
        }
    }

    @Nested
    @DisplayName("endActiveConversations")
    class EndActiveConversations {

        // Agent ids must be real ids: they are parsed out of the descriptor's agent
        // URI.
        private static final String AGENT_A = "a1a1a1a1a1a1a1a1a1a1a1a1";
        private static final String AGENT_B = "b2b2b2b2b2b2b2b2b2b2b2b2";

        private ConversationStatus statusOf(String conversationId, ConversationState claimedState) {
            var status = new ConversationStatus();
            status.setConversationId(conversationId);
            status.setConversationState(claimedState);
            return status;
        }

        private ConversationDescriptor descriptorOfAgent(String agentId) {
            var descriptor = new ConversationDescriptor();
            descriptor.setAgentResource(URI.create("eddi://ai.labs.agent/agentstore/agents/" + agentId + "?version=1"));
            return descriptor;
        }

        private void storedConversation(String conversationId, String agentId, ConversationState state) throws Exception {
            when(conversationMemoryStore.getConversationState(conversationId)).thenReturn(state);
            when(conversationDescriptorStore.readDescriptor(conversationId, 0)).thenReturn(descriptorOfAgent(agentId));
        }

        @Test
        @DisplayName("#9: state and agent are read without loading the memory snapshot")
        void doesNotLoadSnapshots() throws Exception {
            storedConversation("conv-1", AGENT_A, ConversationState.READY);

            restConversationStore.endActiveConversations(List.of(statusOf("conv-1", null)), null);

            verify(conversationMemoryStore, never()).loadConversationMemorySnapshot(anyString());
            verify(resourceAccessGuard).requireAccess(AGENT_A, AccessLevel.EDIT, "agent");
        }

        @Test
        @DisplayName("#3: a terminated approval is attributed to the calling principal, not a synthetic admin")
        void callerRecordedAsActor() throws Exception {
            storedConversation("conv-paused", AGENT_A, ConversationState.AWAITING_HUMAN);
            when(conversationAccessGuard.callerActor(anyString())).thenReturn("editor-1");

            restConversationStore.endActiveConversations(List.of(statusOf("conv-paused", null)), null);

            verify(conversationService).endConversation("conv-paused", "editor-1");
        }

        /**
         * The agent delete leaves conversations paused for a human alone. Its bulk end
         * goes through the conditional end, which decides by compare-and-set; one that
         * pauses after the re-read here is reported by the service as not ended.
         */
        @Test
        @DisplayName("the agent delete's bulk end uses the conditional end and reports a conversation it left alone as skipped")
        void leavingPausedUsesTheConditionalEnd() throws Exception {
            storedConversation("conv-paused", AGENT_A, ConversationState.AWAITING_HUMAN);
            storedConversation("conv-raced", AGENT_A, ConversationState.IN_PROGRESS);
            storedConversation("conv-ready", AGENT_A, ConversationState.READY);
            when(conversationAccessGuard.callerActor(anyString())).thenReturn("editor-1");
            when(conversationService.endConversationUnlessAwaitingHuman("conv-raced", "editor-1", IConversationService.END_REASON_AGENT_DELETED))
                    .thenReturn(false);
            when(conversationService.endConversationUnlessAwaitingHuman("conv-ready", "editor-1", IConversationService.END_REASON_AGENT_DELETED))
                    .thenReturn(true);

            Response response = restConversationStore.endActiveConversationsLeavingPaused(
                    List.of(statusOf("conv-paused", ConversationState.IN_PROGRESS), statusOf("conv-raced", ConversationState.IN_PROGRESS),
                            statusOf("conv-ready", ConversationState.READY)),
                    IConversationService.END_REASON_AGENT_DELETED);

            @SuppressWarnings("unchecked")
            var body = (Map<String, List<String>>) response.getEntity();
            assertEquals(List.of("conv-ready"), body.get("ended"));
            assertEquals(List.of("conv-paused", "conv-raced"), body.get("skipped"));
            verify(conversationService, never()).endConversation(any(), any(), any());
            verify(conversationService, never()).endConversation(any(), any());
            verify(conversationService, never()).endConversationUnlessAwaitingHuman(eq("conv-paused"), any(), any());
        }

        @Test
        @DisplayName("a bulk end runs its ends inside one batched sub-agent cleanup, so the deployed agents are read once for all of them")
        @SuppressWarnings("unchecked")
        void bulkEndBatchesSubAgentCleanup() throws Exception {
            storedConversation("conv-1", AGENT_A, ConversationState.READY);
            storedConversation("conv-2", AGENT_A, ConversationState.READY);
            when(conversationAccessGuard.callerActor(anyString())).thenReturn("editor-1");
            StandaloneDynamicAgents standalone = mock(StandaloneDynamicAgents.class);
            AtomicBoolean inBatch = new AtomicBoolean();
            List<String> endedInBatch = new ArrayList<>();
            doAnswer(invocation -> {
                inBatch.set(true);
                ((Runnable) invocation.getArgument(0)).run();
                inBatch.set(false);
                return null;
            }).when(standalone).batchCleanups(any());
            doAnswer(invocation -> {
                if (inBatch.get()) {
                    endedInBatch.add(invocation.getArgument(0));
                }
                return null;
            }).when(conversationService).endConversation(anyString(), anyString());
            Instance<StandaloneDynamicAgents> instance = mock(Instance.class);
            when(instance.isResolvable()).thenReturn(true);
            when(instance.get()).thenReturn(standalone);
            restConversationStore.standaloneDynamicAgentsInstance = instance;

            restConversationStore.endActiveConversations(List.of(statusOf("conv-1", null), statusOf("conv-2", null)), null);

            verify(standalone, times(1)).batchCleanups(any());
            assertEquals(List.of("conv-1", "conv-2"), endedInBatch);
        }

        @Test
        @DisplayName("the public bulk end still ends a paused conversation, whatever the end reason")
        void publicBulkEndStillEndsPausedConversations() throws Exception {
            storedConversation("conv-paused", AGENT_A, ConversationState.AWAITING_HUMAN);
            when(conversationAccessGuard.callerActor(anyString())).thenReturn("editor-1");

            restConversationStore.endActiveConversations(List.of(statusOf("conv-paused", null)), IConversationService.END_REASON_AGENT_DELETED);

            verify(conversationService).endConversation("conv-paused", "editor-1", IConversationService.END_REASON_AGENT_DELETED);
            verify(conversationService, never()).endConversationUnlessAwaitingHuman(any(), any(), any());
        }

        @Test
        @DisplayName("an accepted endReason is recorded on every conversation ended")
        void recordsAcceptedEndReason() throws Exception {
            storedConversation("conv-1", AGENT_A, ConversationState.READY);
            when(conversationAccessGuard.callerActor(anyString())).thenReturn("editor-1");

            restConversationStore.endActiveConversations(List.of(statusOf("conv-1", null)),
                    IConversationService.END_REASON_AGENT_VERSION_RETIRED);

            verify(conversationService).endConversation("conv-1", "editor-1", IConversationService.END_REASON_AGENT_VERSION_RETIRED);
        }

        /**
         * The reason is stored on the conversation and shown to its user by clients, so
         * it must be a code they know — never caller-supplied text.
         */
        @Test
        @DisplayName("an unknown endReason is refused before anything is ended")
        void refusesUnknownEndReason() throws Exception {
            storedConversation("conv-1", AGENT_A, ConversationState.READY);

            assertThrows(BadRequestException.class,
                    () -> restConversationStore.endActiveConversations(List.of(statusOf("conv-1", null)), "<b>you were fired</b>"));

            verify(conversationService, never()).endConversation(anyString(), anyString());
            verify(conversationService, never()).endConversation(anyString(), anyString(), anyString());
        }

        @Test
        @DisplayName("a blank endReason means none")
        void blankEndReasonIsNone() throws Exception {
            storedConversation("conv-1", AGENT_A, ConversationState.READY);
            when(conversationAccessGuard.callerActor(anyString())).thenReturn("editor-1");

            restConversationStore.endActiveConversations(List.of(statusOf("conv-1", null)), "");

            verify(conversationService).endConversation("conv-1", "editor-1");
        }

        @Test
        @DisplayName("#5: one failing conversation does not stop the rest; the response lists every outcome as a 500")
        void continuesPastAFailureAndReportsIt() throws Exception {
            storedConversation("conv-bad", AGENT_A, ConversationState.READY);
            storedConversation("conv-good", AGENT_A, ConversationState.READY);
            storedConversation("conv-ended", AGENT_A, ConversationState.ENDED);
            doThrow(new IllegalStateException("boom")).when(conversationService).endConversation(eq("conv-bad"), anyString());

            Response response = restConversationStore.endActiveConversations(List.of(
                    statusOf("conv-bad", null), statusOf("conv-good", null), statusOf("conv-ended", null)), null);

            assertEquals(500, response.getStatus());
            verify(conversationService).endConversation("conv-good", "system:admin-end");
            @SuppressWarnings("unchecked")
            var body = (Map<String, List<String>>) response.getEntity();
            assertEquals(List.of("conv-good"), body.get("ended"));
            assertEquals(List.of("conv-ended"), body.get("skipped"));
            assertEquals(List.of("conv-bad"), body.get("failed"));
        }

        @Test
        @DisplayName("#5: a descriptor that cannot be marked ENDED does not fail an end that happened")
        void descriptorMarkingFailureIsNotAFailure() throws Exception {
            storedConversation("conv-1", AGENT_A, ConversationState.READY);
            doThrow(new IllegalStateException("db")).when(conversationDescriptorStore).markEnded("conv-1");

            Response response = restConversationStore.endActiveConversations(List.of(statusOf("conv-1", null)), null);

            assertEquals(200, response.getStatus());
            verify(conversationService).endConversation("conv-1", "system:admin-end");
        }

        @Test
        @DisplayName("ends every listed conversation through the HITL-aware service path and marks its descriptor")
        void endsThroughService() throws Exception {
            storedConversation("conv-1", AGENT_A, ConversationState.READY);
            storedConversation("conv-2", AGENT_A, ConversationState.IN_PROGRESS);

            Response response = restConversationStore.endActiveConversations(
                    List.of(statusOf("conv-1", null), statusOf("conv-2", null)), null);

            assertEquals(200, response.getStatus());
            verify(conversationService).endConversation("conv-1", "system:admin-end");
            verify(conversationService).endConversation("conv-2", "system:admin-end");
            verify(conversationDescriptorStore).markEnded("conv-1");
            // The raw write skipped the in-flight signal and the state cache.
            verify(conversationMemoryStore, never()).setConversationState(anyString(), any());
        }

        @Test
        @DisplayName("C1b: the stored state decides — a paused conversation sent as READY still gets the HITL end")
        void pausedClaimedReady_stillEndedThroughService() throws Exception {
            storedConversation("conv-paused", AGENT_A, ConversationState.AWAITING_HUMAN);

            restConversationStore.endActiveConversations(List.of(statusOf("conv-paused", ConversationState.READY)), null);

            // endConversation reads the previous state itself and runs the approval
            // cleanup + cancellation audit; the request's claim is never consulted.
            verify(conversationService).endConversation("conv-paused", "system:admin-end");
        }

        @Test
        @DisplayName("C1b: an ENDED conversation claimed as AWAITING_HUMAN is skipped — no forged cancellation")
        void endedClaimedPaused_isSkipped() throws Exception {
            storedConversation("conv-ended", AGENT_A, ConversationState.ENDED);

            restConversationStore.endActiveConversations(List.of(statusOf("conv-ended", ConversationState.AWAITING_HUMAN)), null);

            verify(conversationService, never()).endConversation(anyString(), anyString());
            verify(conversationService, never()).endConversation(anyString());
        }

        @Test
        @DisplayName("C1b: each conversation takes EDIT access on its stored agent, checked once per agent")
        void requiresEditOnStoredAgent() throws Exception {
            storedConversation("conv-1", AGENT_A, ConversationState.READY);
            storedConversation("conv-2", AGENT_A, ConversationState.READY);

            restConversationStore.endActiveConversations(List.of(statusOf("conv-1", null), statusOf("conv-2", null)), null);

            verify(resourceAccessGuard, times(1)).requireAccess(AGENT_A, AccessLevel.EDIT, "agent");
        }

        @Test
        @DisplayName("C1b: a caller without EDIT on the conversation's agent ends nothing")
        void deniedAgentAccess_endsNothing() throws Exception {
            storedConversation("conv-foreign", AGENT_B, ConversationState.READY);
            doThrow(new ForbiddenException("no edit"))
                    .when(resourceAccessGuard).requireAccess(AGENT_B, AccessLevel.EDIT, "agent");

            assertThrows(ForbiddenException.class,
                    () -> restConversationStore.endActiveConversations(List.of(statusOf("conv-foreign", null)), null));

            verify(conversationService, never()).endConversation(anyString(), anyString());
            verify(conversationDescriptorStore, never()).setDescriptor(anyString(), anyInt(), any());
        }

        @Test
        @DisplayName("a batch mixing an allowed and a forbidden agent is refused as a whole — nothing is ended")
        void mixedBatch_refusedAsWhole() throws Exception {
            storedConversation("conv-mine", AGENT_A, ConversationState.READY);
            storedConversation("conv-foreign", AGENT_B, ConversationState.READY);
            doThrow(new ForbiddenException("no edit"))
                    .when(resourceAccessGuard).requireAccess(AGENT_B, AccessLevel.EDIT, "agent");

            assertThrows(ForbiddenException.class, () -> restConversationStore.endActiveConversations(
                    List.of(statusOf("conv-mine", null), statusOf("conv-foreign", null)), null));

            verify(conversationService, never()).endConversation(anyString(), anyString());
        }

        @Test
        @DisplayName("unknown conversations are skipped rather than failing the batch")
        void unknownConversationSkipped() throws Exception {
            storedConversation("conv-1", AGENT_A, ConversationState.READY);

            Response response = restConversationStore.endActiveConversations(
                    List.of(statusOf("conv-missing", null), statusOf("conv-1", null)), null);

            assertEquals(200, response.getStatus());
            verify(conversationService, never()).endConversation(eq("conv-missing"), anyString());
            verify(conversationService).endConversation("conv-1", "system:admin-end");
        }

        @Test
        @DisplayName("a soft-deleted (descriptor-less) conversation is still ended on its snapshot")
        void noLiveDescriptor_stillEnded() throws Exception {
            storedConversation("conv-soft", AGENT_A, ConversationState.READY);
            when(conversationDescriptorStore.readDescriptor("conv-soft", 0))
                    .thenThrow(new ResourceNotFoundException("archived"));
            when(conversationDescriptorStore.readDescriptorWithHistory("conv-soft", 0)).thenReturn(descriptorOfAgent(AGENT_A));

            Response response = restConversationStore.endActiveConversations(List.of(statusOf("conv-soft", null)), null);

            assertEquals(200, response.getStatus());
            verify(conversationService).endConversation("conv-soft", "system:admin-end");
        }

        @Test
        @DisplayName("a missing body is a 400")
        void nullBodyRejected() {
            assertThrows(BadRequestException.class, () -> restConversationStore.endActiveConversations(null, null));
        }
    }

    @Nested
    @DisplayName("cleanupOldUserMemories")
    class CleanupOldUserMemories {

        @Test
        @DisplayName("should skip when deleteMemoriesOlderThanDays is 0")
        void skipsWhenZero() {
            var store = new RestConversationStore(
                    documentDescriptorStore, conversationDescriptorStore,
                    conversationMemoryStore, conversationService, userMemoryStore, runtime, conversationAccessGuard, resourceAccessGuard,
                    30, 0, attachmentStorageInstance);
            store.erasureGuard = TestErasureGuards.withoutWriters();

            // Should not throw
            store.cleanupOldUserMemories();

            verify(runtime, never()).submitCallable(any(), any());
        }

        @Test
        @DisplayName("should skip when deleteMemoriesOlderThanDays is null")
        void skipsWhenNull() {
            var store = new RestConversationStore(
                    documentDescriptorStore, conversationDescriptorStore,
                    conversationMemoryStore, conversationService, userMemoryStore, runtime, conversationAccessGuard, resourceAccessGuard,
                    30, null, attachmentStorageInstance);
            store.erasureGuard = TestErasureGuards.withoutWriters();

            store.cleanupOldUserMemories();

            verify(runtime, never()).submitCallable(any(), any());
        }

        @Test
        @DisplayName("should submit cleanup task when deleteMemoriesOlderThanDays is positive")
        void submitsTaskWhenPositive() {
            var store = new RestConversationStore(
                    documentDescriptorStore, conversationDescriptorStore,
                    conversationMemoryStore, conversationService, userMemoryStore, runtime, conversationAccessGuard, resourceAccessGuard,
                    30, 90, attachmentStorageInstance);
            store.erasureGuard = TestErasureGuards.withoutWriters();

            store.cleanupOldUserMemories();

            verify(runtime).submitCallable(any(), any());
        }
    }

    @Nested
    @DisplayName("readConversationDescriptors with conversation state filter")
    class DescriptorsStateFilter {

        @Test
        @DisplayName("a conversation that left the state after its id was read is still filtered out, row by row")
        void filtersConversationState() throws Exception {
            var descriptor = new ConversationDescriptor();
            descriptor.setResource(URI.create("eddi://conv/conversationstore/conversations/111111111111111111111111?version=1"));
            descriptor.setLastModifiedOn(new Date());
            // The id was READY when the listing read the ids in that state; it has ENDED
            // since. The id set only narrows the query; the summary decides.
            when(conversationMemoryStore.findConversationIdsByState(eq(ConversationState.READY), anyInt()))
                    .thenReturn(List.of("111111111111111111111111"));

            when(conversationDescriptorStore.readDescriptors(anyString(), any(), eq(0), eq(20), anyBoolean(), any()))
                    .thenReturn(List.of(descriptor));

            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.ENDED);
            snapshot.setAgentId("212121212121212121212121");
            snapshot.setAgentVersion(1);
            snapshot.setConversationSteps(new ArrayList<>());
            when(conversationMemoryStore.loadConversationMemorySnapshot("111111111111111111111111"))
                    .thenReturn(snapshot);

            var docDesc = new DocumentDescriptor();
            docDesc.setName("Agent Name");
            when(documentDescriptorStore.readDescriptor("212121212121212121212121", 1)).thenReturn(docDesc);

            // Filter by READY state — snapshot is ENDED, so it should be excluded
            List<ConversationDescriptor> result = restConversationStore.readConversationDescriptors(
                    0, 20, null, null, null, null, ConversationState.READY, null);

            assertEquals(0, result.size());
        }
    }

    @Nested
    @DisplayName("pagination parameter sanitization (CodeQL fix)")
    class PaginationParameterSanitization {

        @Test
        @DisplayName("should clamp null index to 0")
        void nullIndex() throws Exception {
            when(conversationDescriptorStore.readDescriptors(anyString(), any(), anyInt(), anyInt(), anyBoolean(), any()))
                    .thenReturn(List.of());

            List<ConversationDescriptor> result = restConversationStore.readConversationDescriptors(
                    null, 10, null, null, null, null, null, null);

            assertNotNull(result);
            verify(conversationDescriptorStore).readDescriptors(anyString(), any(), eq(0), eq(10), anyBoolean(), any());
        }

        @Test
        @DisplayName("L10: a negative index is refused with 400, not normalised to 0")
        void negativeIndex() throws Exception {
            assertThrows(BadRequestException.class, () -> restConversationStore.readConversationDescriptors(
                    -5, 10, null, null, null, null, null, null));

            verify(conversationDescriptorStore, never()).readDescriptors(anyString(), any(), anyInt(), anyInt(), anyBoolean(), any());
        }

        @Test
        @DisplayName("should clamp null limit to 20")
        void nullLimit() throws Exception {
            when(conversationDescriptorStore.readDescriptors(anyString(), any(), anyInt(), anyInt(), anyBoolean(), any()))
                    .thenReturn(List.of());

            restConversationStore.readConversationDescriptors(
                    0, null, null, null, null, null, null, null);

            verify(conversationDescriptorStore).readDescriptors(anyString(), any(), eq(0), eq(20), anyBoolean(), any());
        }

        @Test
        @DisplayName("L10: a limit above the deployment-wide page ceiling is refused with 400, not clamped")
        void excessiveLimit() throws Exception {
            assertThrows(BadRequestException.class, () -> restConversationStore.readConversationDescriptors(
                    0, PageBounds.maxLimit() + 1, null, null, null, null, null, null));

            verify(conversationDescriptorStore, never()).readDescriptors(anyString(), any(), anyInt(), anyInt(), anyBoolean(), any());
        }

        @Test
        @DisplayName("L10: a limit at the ceiling passes through unclamped")
        void limitAtTheCeiling() throws Exception {
            when(conversationDescriptorStore.readDescriptors(anyString(), any(), anyInt(), anyInt(), anyBoolean(), any()))
                    .thenReturn(List.of());

            restConversationStore.readConversationDescriptors(
                    0, PageBounds.maxLimit(), null, null, null, null, null, null);

            verify(conversationDescriptorStore).readDescriptors(anyString(), any(), eq(0), eq(PageBounds.maxLimit()), anyBoolean(), any());
        }

        @Test
        @DisplayName("should accept valid limit within bounds")
        void validLimit() throws Exception {
            when(conversationDescriptorStore.readDescriptors(anyString(), any(), anyInt(), anyInt(), anyBoolean(), any()))
                    .thenReturn(List.of());

            restConversationStore.readConversationDescriptors(
                    0, 50, null, null, null, null, null, null);

            verify(conversationDescriptorStore).readDescriptors(anyString(), any(), eq(0), eq(50), anyBoolean(), any());
        }

        @Test
        @DisplayName("should clamp zero limit to 20")
        void zeroLimit() throws Exception {
            when(conversationDescriptorStore.readDescriptors(anyString(), any(), anyInt(), anyInt(), anyBoolean(), any()))
                    .thenReturn(List.of());

            restConversationStore.readConversationDescriptors(
                    0, 0, null, null, null, null, null, null);

            verify(conversationDescriptorStore).readDescriptors(anyString(), any(), eq(0), eq(20), anyBoolean(), any());
        }
    }

    @Nested
    @DisplayName("deleteEndedConversationsOlderThanXDays scheduled task")
    class ScheduledDeletion {

        @Test
        @DisplayName("should submit callable to runtime")
        void submitsCallable() {
            restConversationStore.deleteEndedConversationsOlderThanXDays();

            verify(runtime).submitCallable(any(), any());
        }

        @Test
        @DisplayName("A3: a sub-day configured retention disables the sweep instead of wiping everything")
        void disabledWhenRetentionBelowOneDay() {
            var store = new RestConversationStore(
                    documentDescriptorStore, conversationDescriptorStore,
                    conversationMemoryStore, conversationService, userMemoryStore, runtime, conversationAccessGuard, resourceAccessGuard,
                    0, 90, attachmentStorageInstance);
            store.erasureGuard = TestErasureGuards.withoutWriters();

            store.deleteEndedConversationsOlderThanXDays();

            verifyNoInteractions(runtime);
        }

        // --- the boot that migrates an EDDI 5 database -----------------------

        /**
         * EDDI 5 kept ended conversations for ever; 6.x defaults to 365 days, and the
         * sweep has no initial delay. The first boot on 6.x therefore deleted every
         * ended conversation older than a year before anyone could notice. On the boot
         * that migrates a 5.x database the sweep deletes nothing unless the operator
         * allows it.
         */
        private void oneEndedConversationPastRetention() throws Exception {
            when(conversationMemoryStore.getEndedConversationIds()).thenReturn(List.of("old-conversation"));
            var descriptor = new DocumentDescriptor();
            descriptor.setLastModifiedOn(new Date(0));
            when(documentDescriptorStore.readDescriptor(eq("old-conversation"), anyInt())).thenReturn(descriptor);
        }

        @SuppressWarnings("unchecked")
        private void fromEddi5(boolean holdsRetention) {
            var migration = mock(V6RenameMigration.class);
            when(migration.holdsRetention()).thenReturn(holdsRetention);
            Instance<V6RenameMigration> instance = mock(Instance.class);
            when(instance.isResolvable()).thenReturn(true);
            when(instance.get()).thenReturn(migration);
            restConversationStore.v6RenameMigrationInstance = instance;
        }

        @SuppressWarnings("unchecked")
        private void runSubmittedSweep() throws Exception {
            restConversationStore.deleteEndedConversationsOlderThanXDays();
            ArgumentCaptor<Callable<Object>> task = ArgumentCaptor.forClass(Callable.class);
            verify(runtime).submitCallable(task.capture(), any());
            task.getValue().call();
        }

        @Test
        @DisplayName("on a database from EDDI 5, nothing is deleted until the operator confirms")
        void heldForADatabaseFromEddi5() throws Exception {
            oneEndedConversationPastRetention();
            fromEddi5(true);

            runSubmittedSweep();

            verify(conversationMemoryStore, never()).deleteConversationMemorySnapshot(anyString());
            assertEquals(1, restConversationStore.countEndedConversationsOlderThan(30));
        }

        @Test
        @DisplayName("once the operator confirms, the sweep deletes as configured")
        void confirmedByTheOperator() throws Exception {
            oneEndedConversationPastRetention();
            fromEddi5(true);
            restConversationStore.retentionConfirmed = true;

            runSubmittedSweep();

            verify(conversationMemoryStore).deleteConversationMemorySnapshot("old-conversation");
        }

        @Test
        @DisplayName("on a database that never came from EDDI 5 the sweep deletes as configured")
        void runsWithoutEddi5History() throws Exception {
            oneEndedConversationPastRetention();
            fromEddi5(false);

            runSubmittedSweep();

            verify(conversationMemoryStore).deleteConversationMemorySnapshot("old-conversation");
        }

        /**
         * The real migration bean, on PostgreSQL, with no MongoDB anywhere. Live, its
         * retention check opened a MongoClient against {@code mongodb:27017}, timed out
         * after 30 s, failed safe to "hold" — and the sweep never deleted anything,
         * logging that the database came from EDDI 5.
         */
        @SuppressWarnings("unchecked")
        @ParameterizedTest(name = "v6-rename.enabled={0}")
        @ValueSource(booleans = {false, true})
        @DisplayName("on PostgreSQL the sweep deletes as configured, without asking MongoDB anything")
        void runsOnPostgresWithoutMongo(boolean renameMigrationEnabled) throws Exception {
            oneEndedConversationPastRetention();
            MongoDatabase noMongo = mock(MongoDatabase.class, invocation -> {
                throw new MongoTimeoutException("Timed out while waiting for a server ... mongodb:27017");
            });
            var migration = new V6RenameMigration(noMongo, mock(IMigrationLogStore.class), renameMigrationEnabled, "postgres");
            Instance<V6RenameMigration> instance = mock(Instance.class);
            when(instance.isResolvable()).thenReturn(true);
            when(instance.get()).thenReturn(migration);
            restConversationStore.v6RenameMigrationInstance = instance;

            runSubmittedSweep();

            verify(conversationMemoryStore).deleteConversationMemorySnapshot("old-conversation");
            verifyNoInteractions(noMongo);
        }
    }
    @Nested
    @DisplayName("readConversationDescriptors with agentId filter")
    class DescriptorsAgentIdFilter {

        @Test
        @DisplayName("should include descriptor with matching agentId")
        void includesMatchingAgentId() throws Exception {
            var descriptor = new ConversationDescriptor();
            descriptor.setResource(URI.create("eddi://conv/conversationstore/conversations/111111111111111111111111?version=1"));
            descriptor.setAgentResource(URI.create("eddi://ai.labs.agent/agentstore/agents/212121212121212121212121?version=1"));
            descriptor.setLastModifiedOn(new Date());

            when(conversationDescriptorStore.readDescriptors(anyString(), any(), eq(0), eq(20), anyBoolean(), any()))
                    .thenReturn(List.of(descriptor));

            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.READY);
            snapshot.setAgentId("212121212121212121212121");
            snapshot.setAgentVersion(1);
            snapshot.setConversationSteps(new ArrayList<>());
            when(conversationMemoryStore.loadConversationMemorySnapshot("111111111111111111111111"))
                    .thenReturn(snapshot);

            var docDesc = new DocumentDescriptor();
            docDesc.setName("Test Agent");
            when(documentDescriptorStore.readDescriptor("212121212121212121212121", 1)).thenReturn(docDesc);

            List<ConversationDescriptor> result = restConversationStore.readConversationDescriptors(
                    0, 20, null, null, "212121212121212121212121", null, null, null);

            assertEquals(1, result.size());
        }

        @Test
        @DisplayName("should exclude descriptor with non-matching agentId")
        void excludesNonMatchingAgentId() throws Exception {
            var descriptor = new ConversationDescriptor();
            descriptor.setResource(URI.create("eddi://conv/conversationstore/conversations/111111111111111111111111?version=1"));
            descriptor.setAgentResource(URI.create("eddi://ai.labs.agent/agentstore/agents/222222222222222222222222?version=1"));
            descriptor.setLastModifiedOn(new Date());

            when(conversationDescriptorStore.readDescriptors(anyString(), any(), eq(0), eq(20), anyBoolean(), any()))
                    .thenReturn(List.of(descriptor))
                    .thenReturn(List.of());

            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.READY);
            snapshot.setAgentId("222222222222222222222222");
            snapshot.setAgentVersion(1);
            snapshot.setConversationSteps(new ArrayList<>());
            when(conversationMemoryStore.loadConversationMemorySnapshot("111111111111111111111111"))
                    .thenReturn(snapshot);

            var docDesc = new DocumentDescriptor();
            docDesc.setName("Agent 2");
            when(documentDescriptorStore.readDescriptor("222222222222222222222222", 1)).thenReturn(docDesc);

            List<ConversationDescriptor> result = restConversationStore.readConversationDescriptors(
                    0, 20, null, null, "212121212121212121212121", null, null, null);

            assertEquals(0, result.size());
        }

        @Test
        @DisplayName("should filter by agentVersion when provided")
        void filtersByAgentVersion() throws Exception {
            var descriptor = new ConversationDescriptor();
            descriptor.setResource(URI.create("eddi://conv/conversationstore/conversations/111111111111111111111111?version=1"));
            descriptor.setAgentResource(URI.create("eddi://ai.labs.agent/agentstore/agents/212121212121212121212121?version=2"));
            descriptor.setLastModifiedOn(new Date());

            when(conversationDescriptorStore.readDescriptors(anyString(), any(), eq(0), eq(20), anyBoolean(), any()))
                    .thenReturn(List.of(descriptor))
                    .thenReturn(List.of());

            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.READY);
            snapshot.setAgentId("212121212121212121212121");
            snapshot.setAgentVersion(2);
            snapshot.setConversationSteps(new ArrayList<>());
            when(conversationMemoryStore.loadConversationMemorySnapshot("111111111111111111111111"))
                    .thenReturn(snapshot);

            var docDesc = new DocumentDescriptor();
            docDesc.setName("Agent 1");
            when(documentDescriptorStore.readDescriptor("212121212121212121212121", 2)).thenReturn(docDesc);

            // Request version 1, but descriptor has version 2 — should be excluded
            List<ConversationDescriptor> result = restConversationStore.readConversationDescriptors(
                    0, 20, null, null, "212121212121212121212121", 1, null, null);

            assertEquals(0, result.size());
        }
    }

    @Nested
    @DisplayName("readConversationDescriptors with viewState filter")
    class DescriptorsViewStateFilter {

        @Test
        @DisplayName("should exclude descriptor with non-matching viewState")
        void excludesNonMatchingViewState() throws Exception {
            var descriptor = new ConversationDescriptor();
            descriptor.setResource(URI.create("eddi://conv/conversationstore/conversations/111111111111111111111111?version=1"));
            descriptor.setViewState(ConversationDescriptor.ViewState.UNSEEN);
            descriptor.setLastModifiedOn(new Date());

            when(conversationDescriptorStore.readDescriptors(anyString(), any(), eq(0), eq(20), anyBoolean(), any()))
                    .thenReturn(List.of(descriptor))
                    .thenReturn(List.of());

            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.READY);
            snapshot.setAgentId("212121212121212121212121");
            snapshot.setAgentVersion(1);
            snapshot.setConversationSteps(new ArrayList<>());
            when(conversationMemoryStore.loadConversationMemorySnapshot("111111111111111111111111"))
                    .thenReturn(snapshot);

            var docDesc = new DocumentDescriptor();
            docDesc.setName("Test Agent");
            when(documentDescriptorStore.readDescriptor("212121212121212121212121", 1)).thenReturn(docDesc);

            List<ConversationDescriptor> result = restConversationStore.readConversationDescriptors(
                    0, 20, null, null, null, null, null, ConversationDescriptor.ViewState.SEEN);

            assertEquals(0, result.size());
        }
    }

    @Nested
    @DisplayName("readConversationDescriptors filter fallback")
    class DescriptorsFilterFallback {

        @Test
        @DisplayName("should retry with null filter when initial filter returns empty at index 0")
        void retriesWithNullFilter() throws Exception {
            // First call with filter returns empty, second with null returns descriptors
            when(conversationDescriptorStore.readDescriptors(anyString(), eq("search-term"), eq(0), eq(20), anyBoolean(), any()))
                    .thenReturn(List.of());

            var descriptor = new ConversationDescriptor();
            descriptor.setResource(URI.create("eddi://conv/conversationstore/conversations/111111111111111111111111?version=1"));
            descriptor.setLastModifiedOn(new Date());

            when(conversationDescriptorStore.readDescriptors(anyString(), isNull(), eq(0), eq(20), anyBoolean(), any()))
                    .thenReturn(List.of(descriptor))
                    .thenReturn(List.of());

            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.READY);
            snapshot.setAgentId("212121212121212121212121");
            snapshot.setAgentVersion(1);
            snapshot.setConversationSteps(new ArrayList<>());
            when(conversationMemoryStore.loadConversationMemorySnapshot("111111111111111111111111"))
                    .thenReturn(snapshot);

            var docDesc = new DocumentDescriptor();
            docDesc.setName("Test Agent");
            when(documentDescriptorStore.readDescriptor("212121212121212121212121", 1)).thenReturn(docDesc);

            List<ConversationDescriptor> result = restConversationStore.readConversationDescriptors(
                    0, 20, "search-term", null, null, null, null, null);

            assertEquals(1, result.size());
        }
    }

    @Nested
    @DisplayName("populateDataToDescriptor edge cases")
    class PopulateDataEdgeCases {

        @Test
        @DisplayName("should set userId from snapshot when descriptor userId is null")
        void setsUserIdFromSnapshot() throws Exception {
            var descriptor = new ConversationDescriptor();
            descriptor.setResource(URI.create("eddi://conv/conversationstore/conversations/111111111111111111111111?version=1"));
            descriptor.setLastModifiedOn(new Date());
            descriptor.setUserId(null); // null userId triggers fallback

            when(conversationDescriptorStore.readDescriptors(anyString(), any(), eq(0), eq(20), anyBoolean(), any()))
                    .thenReturn(List.of(descriptor))
                    .thenReturn(List.of());

            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.READY);
            snapshot.setAgentId("212121212121212121212121");
            snapshot.setAgentVersion(1);
            snapshot.setUserId("fallback-user-id");
            snapshot.setConversationSteps(new ArrayList<>());
            when(conversationMemoryStore.loadConversationMemorySnapshot("111111111111111111111111"))
                    .thenReturn(snapshot);

            var docDesc = new DocumentDescriptor();
            docDesc.setName("Test Agent");
            when(documentDescriptorStore.readDescriptor("212121212121212121212121", 1)).thenReturn(docDesc);

            List<ConversationDescriptor> result = restConversationStore.readConversationDescriptors(
                    0, 20, null, null, null, null, null, null);

            assertEquals(1, result.size());
            assertEquals("fallback-user-id", result.get(0).getUserId());
        }

        @Test
        @DisplayName("should set agentName from document descriptor when empty")
        void setsAgentNameFromDocDescriptor() throws Exception {
            var descriptor = new ConversationDescriptor();
            descriptor.setResource(URI.create("eddi://conv/conversationstore/conversations/111111111111111111111111?version=1"));
            descriptor.setLastModifiedOn(new Date());
            descriptor.setAgentName(null); // empty triggers lookup

            when(conversationDescriptorStore.readDescriptors(anyString(), any(), eq(0), eq(20), anyBoolean(), any()))
                    .thenReturn(List.of(descriptor))
                    .thenReturn(List.of());

            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.READY);
            snapshot.setAgentId("212121212121212121212121");
            snapshot.setAgentVersion(1);
            snapshot.setConversationSteps(new ArrayList<>());
            when(conversationMemoryStore.loadConversationMemorySnapshot("111111111111111111111111"))
                    .thenReturn(snapshot);

            var docDesc = new DocumentDescriptor();
            docDesc.setName("My Cool Agent");
            when(documentDescriptorStore.readDescriptor("212121212121212121212121", 1)).thenReturn(docDesc);

            List<ConversationDescriptor> result = restConversationStore.readConversationDescriptors(
                    0, 20, null, null, null, null, null, null);

            assertEquals(1, result.size());
            assertEquals("My Cool Agent", result.get(0).getAgentName());
        }
    }

    @Nested
    @DisplayName("getActiveConversations empty list")
    class GetActiveConversationsEmpty {

        @Test
        @DisplayName("should return empty list when no active conversations")
        void returnsEmptyList() throws Exception {
            when(conversationMemoryStore.loadActiveConversationMemorySnapshot("agent-1", 1))
                    .thenReturn(List.of());

            List<ConversationStatus> result = restConversationStore.getActiveConversations("agent-1", 1);

            assertTrue(result.isEmpty());
        }
    }

    @Nested
    @DisplayName("permanentlyDeleteEndedConversationLogs with attachments")
    class DeleteWithAttachments {

        @Test
        @DisplayName("should delete attachments when storage is resolvable during permanent delete")
        void deletesAttachmentsDuringCleanup() throws Exception {
            when(attachmentStorageInstance.isResolvable()).thenReturn(true);
            when(attachmentStorageInstance.get()).thenReturn(attachmentStorage);
            when(attachmentStorage.deleteByConversation("conv-old")).thenReturn(2L);

            var store = new RestConversationStore(
                    documentDescriptorStore, conversationDescriptorStore,
                    conversationMemoryStore, conversationService, userMemoryStore, runtime, conversationAccessGuard, resourceAccessGuard,
                    30, 90, attachmentStorageInstance);
            store.erasureGuard = TestErasureGuards.withoutWriters();

            when(conversationMemoryStore.getEndedConversationIds())
                    .thenReturn(List.of("conv-old"));
            var docDesc = new DocumentDescriptor();
            docDesc.setLastModifiedOn(new Date(System.currentTimeMillis() - 100L * 24 * 60 * 60 * 1000));
            when(documentDescriptorStore.readDescriptor("conv-old", 0)).thenReturn(docDesc);

            Integer result = store.permanentlyDeleteEndedConversationLogs(30);

            assertEquals(1, result);
            verify(attachmentStorage).deleteByConversation("conv-old");
        }
    }

    @Nested
    @DisplayName("readConversationDescriptors — descriptor exception skips gracefully")
    class DescriptorExceptionHandling {

        @Test
        @DisplayName("should skip descriptor that throws RuntimeException during processing")
        void skipsDescriptorOnException() throws Exception {
            var goodDescriptor = new ConversationDescriptor();
            goodDescriptor.setResource(URI.create("eddi://conv/conversationstore/conversations/aaaaaaaaaaaaaaaaaaaaaaaa?version=1"));
            goodDescriptor.setLastModifiedOn(new Date());

            var badDescriptor = new ConversationDescriptor();
            badDescriptor.setResource(URI.create("eddi://conv/conversationstore/conversations/bbbbbbbbbbbbbbbbbbbbbbbb?version=1"));
            badDescriptor.setLastModifiedOn(new Date());

            when(conversationDescriptorStore.readDescriptors(anyString(), any(), eq(0), eq(20), anyBoolean(), any()))
                    .thenReturn(List.of(badDescriptor, goodDescriptor))
                    .thenReturn(List.of());

            // Bad descriptor throws on snapshot load
            when(conversationMemoryStore.loadConversationMemorySnapshot("bbbbbbbbbbbbbbbbbbbbbbbb"))
                    .thenThrow(new RuntimeException("Corrupted data"));

            // Good descriptor loads fine
            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.READY);
            snapshot.setAgentId("212121212121212121212121");
            snapshot.setAgentVersion(1);
            snapshot.setConversationSteps(new ArrayList<>());
            when(conversationMemoryStore.loadConversationMemorySnapshot("aaaaaaaaaaaaaaaaaaaaaaaa"))
                    .thenReturn(snapshot);

            var docDesc = new DocumentDescriptor();
            docDesc.setName("Agent");
            when(documentDescriptorStore.readDescriptor("212121212121212121212121", 1)).thenReturn(docDesc);

            List<ConversationDescriptor> result = restConversationStore.readConversationDescriptors(
                    0, 20, null, null, null, null, null, null);

            // Only the good descriptor should be returned
            assertEquals(1, result.size());
        }
    }

    @Nested
    @DisplayName("populateDataToDescriptor — memorySnapshot is null")
    class PopulateDataSnapshotNull {

        /**
         * A 5.x database carries descriptors whose conversation memory was deleted long
         * ago. The v6 rename gives them an {@code agentResource}, so without the orphan
         * check a by-agent listing returned them as conversations that cannot be opened
         * — 852 entries instead of 189 in a rehearsal on real 5.5.1 data.
         */
        @Test
        @DisplayName("leaves an orphaned descriptor out of a by-agent listing and keeps the live one")
        void skipsOrphanedDescriptor() throws Exception {
            var agentResource = URI.create("eddi://ai.labs.agent/agentstore/agents/212121212121212121212121?version=1");

            var orphan = new ConversationDescriptor();
            orphan.setResource(URI.create("eddi://conv/conversationstore/conversations/cccccccccccccccccccccccc?version=1"));
            orphan.setAgentResource(agentResource);
            orphan.setLastModifiedOn(new Date());

            var live = new ConversationDescriptor();
            live.setResource(URI.create("eddi://conv/conversationstore/conversations/aaaaaaaaaaaaaaaaaaaaaaaa?version=1"));
            live.setAgentResource(agentResource);
            live.setAgentName("Agent");
            live.setLastModifiedOn(new Date());

            when(conversationDescriptorStore.readDescriptors(anyString(), any(), eq(0), eq(20), anyBoolean(), any()))
                    .thenReturn(List.of(orphan, live))
                    .thenReturn(List.of());

            when(conversationMemoryStore.loadConversationMemorySnapshot("cccccccccccccccccccccccc"))
                    .thenReturn(null);
            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.READY);
            snapshot.setAgentId("212121212121212121212121");
            snapshot.setAgentVersion(1);
            snapshot.setConversationSteps(new ArrayList<>());
            when(conversationMemoryStore.loadConversationMemorySnapshot("aaaaaaaaaaaaaaaaaaaaaaaa"))
                    .thenReturn(snapshot);

            List<ConversationDescriptor> result = restConversationStore.readConversationDescriptors(
                    0, 20, null, null, "212121212121212121212121", null, null, null);

            assertEquals(List.of(live), result);
            assertEquals(1.0, restConversationStore.meterRegistry
                    .counter("eddi.conversations.listing.orphaned_descriptors").count());
        }
    }

    @Nested
    @DisplayName("populateDataToDescriptor — userId already set on descriptor")
    class PopulateDataUserIdPreSet {

        @Test
        @DisplayName("should NOT overwrite userId when descriptor already has one")
        void keepsExistingUserId() throws Exception {
            var descriptor = new ConversationDescriptor();
            descriptor.setResource(URI.create("eddi://conv/conversationstore/conversations/dddddddddddddddddddddddd?version=1"));
            descriptor.setLastModifiedOn(new Date());
            descriptor.setUserId("pre-existing-user");

            when(conversationDescriptorStore.readDescriptors(anyString(), any(), eq(0), eq(20), anyBoolean(), any()))
                    .thenReturn(List.of(descriptor))
                    .thenReturn(List.of());

            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.READY);
            snapshot.setAgentId("212121212121212121212121");
            snapshot.setAgentVersion(1);
            snapshot.setUserId("snapshot-user-id");
            snapshot.setConversationSteps(new ArrayList<>());
            when(conversationMemoryStore.loadConversationMemorySnapshot("dddddddddddddddddddddddd"))
                    .thenReturn(snapshot);

            var docDesc = new DocumentDescriptor();
            docDesc.setName("Agent");
            when(documentDescriptorStore.readDescriptor("212121212121212121212121", 1)).thenReturn(docDesc);

            List<ConversationDescriptor> result = restConversationStore.readConversationDescriptors(
                    0, 20, null, null, null, null, null, null);

            assertEquals(1, result.size());
            assertEquals("pre-existing-user", result.get(0).getUserId());
        }
    }

    @Nested
    @DisplayName("populateDataToDescriptor — agentName already set")
    class PopulateDataAgentNamePreSet {

        @Test
        @DisplayName("should NOT lookup document descriptor when agentName is already set")
        void skipsDocDescriptorLookup() throws Exception {
            var descriptor = new ConversationDescriptor();
            descriptor.setResource(URI.create("eddi://conv/conversationstore/conversations/eeeeeeeeeeeeeeeeeeeeeeee?version=1"));
            descriptor.setLastModifiedOn(new Date());
            descriptor.setAgentName("Already Set Agent");

            when(conversationDescriptorStore.readDescriptors(anyString(), any(), eq(0), eq(20), anyBoolean(), any()))
                    .thenReturn(List.of(descriptor))
                    .thenReturn(List.of());

            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.READY);
            snapshot.setAgentId("212121212121212121212121");
            snapshot.setAgentVersion(1);
            snapshot.setConversationSteps(new ArrayList<>());
            when(conversationMemoryStore.loadConversationMemorySnapshot("eeeeeeeeeeeeeeeeeeeeeeee"))
                    .thenReturn(snapshot);

            List<ConversationDescriptor> result = restConversationStore.readConversationDescriptors(
                    0, 20, null, null, null, null, null, null);

            assertEquals(1, result.size());
            assertEquals("Already Set Agent", result.get(0).getAgentName());
            // documentDescriptorStore.readDescriptor should NOT have been called for agent
            // name lookup
            verify(documentDescriptorStore, never()).readDescriptor(eq("212121212121212121212121"), anyInt());
        }
    }

    @Nested
    @DisplayName("readConversationDescriptors — conversationState filter matches")
    class DescriptorsConversationStateMatches {

        @Test
        @DisplayName("should include descriptor when conversationState matches filter")
        void includesMatchingConversationState() throws Exception {
            when(conversationMemoryStore.findConversationIdsByState(eq(ConversationState.READY), anyInt()))
                    .thenReturn(List.of("111111111111111111111111"));
            var descriptor = new ConversationDescriptor();
            descriptor.setResource(URI.create("eddi://conv/conversationstore/conversations/111111111111111111111111?version=1"));
            descriptor.setLastModifiedOn(new Date());

            when(conversationDescriptorStore.readDescriptors(anyString(), any(), eq(0), eq(20), anyBoolean(), any()))
                    .thenReturn(List.of(descriptor))
                    .thenReturn(List.of());

            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.READY);
            snapshot.setAgentId("212121212121212121212121");
            snapshot.setAgentVersion(1);
            snapshot.setConversationSteps(new ArrayList<>());
            when(conversationMemoryStore.loadConversationMemorySnapshot("111111111111111111111111"))
                    .thenReturn(snapshot);

            var docDesc = new DocumentDescriptor();
            docDesc.setName("Agent Name");
            when(documentDescriptorStore.readDescriptor("212121212121212121212121", 1)).thenReturn(docDesc);

            // Filter by READY state — snapshot IS READY, so it should pass
            List<ConversationDescriptor> result = restConversationStore.readConversationDescriptors(
                    0, 20, null, null, null, null, ConversationState.READY, null);

            assertEquals(1, result.size());
            assertEquals(ConversationState.READY, result.get(0).getConversationState());
        }
    }

    @Nested
    @DisplayName("readConversationDescriptors — viewState filter matches")
    class DescriptorsViewStateMatches {

        @Test
        @DisplayName("should include descriptor when viewState matches filter")
        void includesMatchingViewState() throws Exception {
            var descriptor = new ConversationDescriptor();
            descriptor.setResource(URI.create("eddi://conv/conversationstore/conversations/111111111111111111111111?version=1"));
            descriptor.setViewState(ConversationDescriptor.ViewState.UNSEEN);
            descriptor.setLastModifiedOn(new Date());

            when(conversationDescriptorStore.readDescriptors(anyString(), any(), eq(0), eq(20), anyBoolean(), any()))
                    .thenReturn(List.of(descriptor))
                    .thenReturn(List.of());

            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.READY);
            snapshot.setAgentId("212121212121212121212121");
            snapshot.setAgentVersion(1);
            snapshot.setConversationSteps(new ArrayList<>());
            when(conversationMemoryStore.loadConversationMemorySnapshot("111111111111111111111111"))
                    .thenReturn(snapshot);

            var docDesc = new DocumentDescriptor();
            docDesc.setName("Agent Name");
            when(documentDescriptorStore.readDescriptor("212121212121212121212121", 1)).thenReturn(docDesc);

            // Filter by UNSEEN — descriptor viewState is UNSEEN, so it should pass
            List<ConversationDescriptor> result = restConversationStore.readConversationDescriptors(
                    0, 20, null, null, null, null, null, ConversationDescriptor.ViewState.UNSEEN);

            assertEquals(1, result.size());
            assertEquals(ConversationDescriptor.ViewState.UNSEEN, result.get(0).getViewState());
        }
    }

    @Nested
    @DisplayName("endActiveConversations — exception path")
    class EndActiveConversationsException {

        @Test
        @DisplayName("a store error while resolving a conversation's agent fails the call before anything is ended")
        void throwsOnResourceStoreException() throws Exception {
            var status = new ConversationStatus();
            status.setConversationId("conv-err");
            when(conversationMemoryStore.getConversationState("conv-err")).thenReturn(ConversationState.READY);

            when(conversationDescriptorStore.readDescriptor("conv-err", 0))
                    .thenThrow(new ResourceStoreException("DB error"));

            assertThrows(ResourceStoreException.class,
                    () -> restConversationStore.endActiveConversations(List.of(status), null));
            verify(conversationService, never()).endConversation(anyString(), anyString());
        }
    }

    @Nested
    @DisplayName("deleteConversationLog — deletePermanently=false with attachments configured")
    class DeleteNonPermanentWithAttachments {

        @Test
        @DisplayName("should NOT delete attachments when deletePermanently is false")
        void noAttachmentDeletionOnNonPermanent() throws Exception {
            when(attachmentStorageInstance.isResolvable()).thenReturn(true);
            when(attachmentStorageInstance.get()).thenReturn(attachmentStorage);

            var store = new RestConversationStore(
                    documentDescriptorStore, conversationDescriptorStore,
                    conversationMemoryStore, conversationService, userMemoryStore, runtime, conversationAccessGuard, resourceAccessGuard,
                    30, 90, attachmentStorageInstance);
            store.erasureGuard = TestErasureGuards.withoutWriters();

            store.deleteConversationLog("conv-1", false);

            verify(attachmentStorage, never()).deleteByConversation(anyString());
            verify(conversationMemoryStore, never()).deleteConversationMemorySnapshot(anyString());
        }
    }

    @Nested
    @DisplayName("readConversationDescriptors — negative limit clamped to 20")
    class NegativeLimitClamped {

        @Test
        @DisplayName("should clamp negative limit to 20")
        void negativeLimitClampedTo20() throws Exception {
            when(conversationDescriptorStore.readDescriptors(anyString(), any(), anyInt(), anyInt(), anyBoolean(), any()))
                    .thenReturn(List.of());

            restConversationStore.readConversationDescriptors(
                    0, -5, null, null, null, null, null, null);

            verify(conversationDescriptorStore).readDescriptors(anyString(), any(), eq(0), eq(20), anyBoolean(), any());
        }
    }

    @Nested
    @DisplayName("readConversationDescriptors — null agentResourceUri with agentId filter")
    class NullAgentResourceWithFilter {

        @Test
        @DisplayName("a descriptor with no agentResource is listed by the agent its conversation names")
        void nullAgentResourceFallsBackToTheConversation() throws Exception {
            var descriptor = new ConversationDescriptor();
            descriptor.setResource(URI.create("eddi://conv/conversationstore/conversations/111111111111111111111111?version=1"));
            descriptor.setAgentResource(null); // no agentResource
            descriptor.setLastModifiedOn(new Date());

            when(conversationDescriptorStore.readDescriptors(anyString(), any(), eq(0), eq(20), anyBoolean(), any()))
                    .thenReturn(List.of(descriptor))
                    .thenReturn(List.of());

            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.READY);
            snapshot.setAgentId("212121212121212121212121");
            snapshot.setAgentVersion(1);
            snapshot.setConversationSteps(new ArrayList<>());
            when(conversationMemoryStore.loadConversationMemorySnapshot("111111111111111111111111"))
                    .thenReturn(snapshot);

            var docDesc = new DocumentDescriptor();
            docDesc.setName("Agent");
            when(documentDescriptorStore.readDescriptor("212121212121212121212121", 1)).thenReturn(docDesc);

            // An earlier 6.x rewrote v5 descriptors without their agent; the
            // conversation still names it, so the listing asks the conversation.
            List<ConversationDescriptor> result = restConversationStore.readConversationDescriptors(
                    0, 20, null, null, "212121212121212121212121", null, null, null);

            assertEquals(1, result.size());
            assertEquals(URI.create("eddi://ai.labs.agent/agentstore/agents/212121212121212121212121?version=1"),
                    result.getFirst().getAgentResource());
        }

        @Test
        @DisplayName("a descriptor with no agentResource whose conversation names no agent is skipped")
        void skipsNullAgentResourceWithoutAnAgentAnywhere() throws Exception {
            var descriptor = new ConversationDescriptor();
            descriptor.setResource(URI.create("eddi://conv/conversationstore/conversations/111111111111111111111111?version=1"));
            descriptor.setAgentName("Agent");
            descriptor.setLastModifiedOn(new Date());

            when(conversationDescriptorStore.readDescriptors(anyString(), any(), eq(0), eq(20), anyBoolean(), any()))
                    .thenReturn(List.of(descriptor))
                    .thenReturn(List.of());

            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.READY);
            snapshot.setConversationSteps(new ArrayList<>());
            when(conversationMemoryStore.loadConversationMemorySnapshot("111111111111111111111111"))
                    .thenReturn(snapshot);

            List<ConversationDescriptor> result = restConversationStore.readConversationDescriptors(
                    0, 20, null, null, "212121212121212121212121", null, null, null);

            assertEquals(0, result.size());
        }
    }

    /**
     * {@code index} pages through results, not descriptors: a filtered page holds
     * at most {@code limit} rows, and consecutive pages neither repeat nor skip
     * one. The store below honours index/limit but ignores the pushed-down
     * restrictions, which is the worst case — every row the query may return has to
     * be filtered here.
     */
    @Nested
    @DisplayName("filtered listings page through results")
    class FilteredPagination {

        private static final String AGENT_A = "0000000000000000000000a1";
        private static final String AGENT_B = "0000000000000000000000b2";

        /**
         * 60 descriptors, newest first; two of every three belong to agent A, so a
         * descriptor page of `limit` rows holds about two-thirds of a result page.
         */
        private List<ConversationDescriptor> store;

        @BeforeEach
        void descriptorStore() throws Exception {
            store = new ArrayList<>();
            for (int i = 0; i < 60; i++) {
                var descriptor = new ConversationDescriptor();
                descriptor.setResource(URI.create(
                        "eddi://ai.labs.conversation/conversationstore/conversations/" + String.format("%024x", 0xc000 + i) + "?version=1"));
                String agent = i % 3 == 2 ? AGENT_B : AGENT_A;
                descriptor.setAgentResource(URI.create("eddi://ai.labs.agent/agentstore/agents/" + agent + "?version=1"));
                descriptor.setAgentName("Agent");
                descriptor.setLastModifiedOn(new Date());
                store.add(descriptor);
            }
            when(conversationDescriptorStore.readDescriptors(anyString(), any(), anyInt(), anyInt(), anyBoolean(), any()))
                    .thenAnswer(invocation -> {
                        int index = invocation.getArgument(2);
                        int limit = invocation.getArgument(3);
                        List<IResourceFilter.QueryFilters> restrictions = invocation.getArgument(5);
                        // An id-set restriction (the state filter) narrows the rows the
                        // query pages through, as the storage backends do.
                        List<ConversationDescriptor> rows = new ArrayList<>(store);
                        if (restrictions != null) {
                            for (var group : restrictions) {
                                for (var filter : group.getQueryFilters()) {
                                    if (filter.getFilter() instanceof IResourceFilter.IdIn idIn) {
                                        rows.removeIf(row -> idIn.ids().stream().noneMatch(id -> row.getResource().toString().contains(id)));
                                    }
                                }
                            }
                        }
                        int from = Math.min(index * limit, rows.size());
                        return new ArrayList<>(rows.subList(from, Math.min(from + limit, rows.size())));
                    });

            // The conversations, as their listing summaries: READY unless a test
            // says otherwise, and missing (orphaned) if a test removes them.
            states = new HashMap<>();
            for (int i = 0; i < store.size(); i++) {
                states.put(conversationId(i), ConversationState.READY);
            }
            doAnswer(invocation -> {
                Collection<String> ids = invocation.getArgument(0);
                Map<String, ConversationListingSummary> summaries = new HashMap<>();
                for (String id : ids) {
                    if (states.containsKey(id)) {
                        summaries.put(id, new ConversationListingSummary(id, null, Deployment.Environment.production,
                                states.get(id), AGENT_A, 1, 2));
                    }
                }
                return summaries;
            }).when(conversationMemoryStore).loadListingSummaries(any());
            lenient().when(conversationMemoryStore.findConversationIdsByState(any(), anyInt())).thenAnswer(invocation -> {
                ConversationState wanted = invocation.getArgument(0);
                int limit = invocation.getArgument(1);
                return states.entrySet().stream().filter(entry -> entry.getValue() == wanted).map(Map.Entry::getKey).sorted()
                        .limit(limit).toList();
            });
        }

        private Map<String, ConversationState> states;

        private String conversationId(int position) {
            return String.format("%024x", 0xc000 + position);
        }

        private List<String> agentAConversations() {
            List<String> ids = new ArrayList<>();
            for (var descriptor : store) {
                if (descriptor.getAgentResource().toString().contains(AGENT_A)) {
                    ids.add(descriptor.getResource().toString());
                }
            }
            return ids;
        }

        private static List<String> resources(List<ConversationDescriptor> page) {
            return page.stream().map(descriptor -> descriptor.getResource().toString()).toList();
        }

        @Test
        @DisplayName("a filtered page never holds more than limit rows")
        void filteredPageStopsAtLimit() {
            // Descriptor page 0 holds 7 of agent A's rows and page 1 another 6: adding
            // whole descriptor pages returned 13.
            List<ConversationDescriptor> page = restConversationStore.readConversationDescriptors(
                    0, 10, null, null, AGENT_A, null, null, null);

            assertEquals(agentAConversations().subList(0, 10), resources(page));
        }

        @Test
        @DisplayName("consecutive filtered pages neither overlap nor skip a row")
        void filteredPagesDoNotOverlap() {
            List<String> listed = new ArrayList<>();
            for (int index = 0; index < 10; index++) {
                List<ConversationDescriptor> page = restConversationStore.readConversationDescriptors(
                        index, 10, null, null, AGENT_A, null, null, null);
                assertTrue(page.size() <= 10, "page " + index + " holds " + page.size() + " rows");
                if (page.isEmpty()) {
                    break;
                }
                listed.addAll(resources(page));
            }

            // Agent A owns 40 conversations: pages 0-3 list each of them once, in
            // order, and page 4 is empty.
            assertEquals(agentAConversations(), listed);
        }

        @Test
        @DisplayName("a page past the last result is empty")
        void pagePastTheEndIsEmpty() {
            assertTrue(restConversationStore.readConversationDescriptors(
                    4, 10, null, null, AGENT_A, null, null, null).isEmpty());
        }

        @Test
        @DisplayName("an unfiltered page reads only as many descriptors as it lists")
        void unfilteredPageReadsOneDescriptorPage() throws Exception {
            List<ConversationDescriptor> page = restConversationStore.readConversationDescriptors(
                    0, 10, null, null, null, null, null, null);

            assertEquals(10, page.size());
            verify(conversationDescriptorStore, times(1))
                    .readDescriptors(anyString(), any(), anyInt(), anyInt(), anyBoolean(), any());
        }

        @Test
        @DisplayName("the agent and view-state filters are pushed into the descriptor query")
        @SuppressWarnings("unchecked")
        void agentAndViewStateArePushedDown() throws Exception {
            restConversationStore.readConversationDescriptors(0, 10, null, null, AGENT_A, null, null,
                    ConversationDescriptor.ViewState.SEEN);

            ArgumentCaptor<List<IResourceFilter.QueryFilters>> captor = ArgumentCaptor.forClass(List.class);
            verify(conversationDescriptorStore, atLeastOnce())
                    .readDescriptors(anyString(), any(), anyInt(), anyInt(), anyBoolean(), captor.capture());
            List<IResourceFilter.QueryFilters> restrictions = captor.getValue();
            assertEquals(2, restrictions.size());

            // The agent, or no agent at all: a descriptor that lost its agentResource
            // gets it back from the conversation memory, so the query must keep it.
            var agent = restrictions.get(0);
            assertEquals(IResourceFilter.QueryFilters.ConnectingType.OR, agent.getConnectingType());
            assertEquals("agentResource", agent.getQueryFilters().get(0).getField());
            String agentPattern = (String) agent.getQueryFilters().get(0).getFilter();
            assertTrue(Pattern.compile(agentPattern)
                    .matcher("eddi://ai.labs.agent/agentstore/agents/" + AGENT_A + "?version=3").find());
            assertFalse(Pattern.compile(agentPattern)
                    .matcher("eddi://ai.labs.agent/agentstore/agents/" + AGENT_A + "ff?version=3").find());
            assertInstanceOf(IResourceFilter.NotMatching.class, agent.getQueryFilters().get(1).getFilter());

            var viewState = restrictions.get(1).getQueryFilters().getFirst();
            assertEquals("viewState", viewState.getField());
            assertEquals("SEEN", viewState.getFilter());
            assertTrue(viewState.isExact());
        }

        @Test
        @DisplayName("a page costs one summary read per descriptor page and never loads a conversation in full")
        void listingReadsSummariesNotConversations() throws Exception {
            List<ConversationDescriptor> page = restConversationStore.readConversationDescriptors(
                    2, 10, null, null, null, null, null, null);

            assertEquals(10, page.size());
            assertEquals(store.get(20).getResource(), page.getFirst().getResource());
            // A later page scans in batches of 100, so all 60 descriptors come back in
            // one read, with one summary read for them.
            verify(conversationDescriptorStore, times(1)).readDescriptors(anyString(), any(), eq(0), eq(100), anyBoolean(), any());
            verify(conversationMemoryStore, times(1)).loadListingSummaries(any());
            verify(conversationMemoryStore, never()).loadConversationMemorySnapshot(anyString());
            // The summary fills the row.
            assertEquals(ConversationState.READY, page.getFirst().getConversationState());
            assertEquals(2, page.getFirst().getConversationStepSize());
            assertEquals(Deployment.Environment.production, page.getFirst().getEnvironment());
        }

        @Test
        @DisplayName("an orphan among the counted-off rows does not shift the next page")
        void orphanBeforeThePageIsNotCounted() throws Exception {
            // The conversation of row 3 is gone.
            states.remove(conversationId(3));
            List<String> live = new ArrayList<>();
            for (var descriptor : store) {
                if (!descriptor.getResource().toString().contains(conversationId(3))) {
                    live.add(descriptor.getResource().toString());
                }
            }

            List<String> listed = new ArrayList<>();
            for (int index = 0; index < 3; index++) {
                listed.addAll(resources(restConversationStore.readConversationDescriptors(
                        index, 10, null, null, null, null, null, null)));
            }

            assertEquals(live.subList(0, 30), listed);
        }

        @Test
        @DisplayName("a conversation the store cannot read costs its own row, not the page, and is not counted as an orphan")
        void unreadableConversationCostsOnlyItsRow() throws Exception {
            // Any read that includes row 2 fails; reads without it succeed.
            doAnswer(invocation -> {
                Collection<String> ids = invocation.getArgument(0);
                if (ids.contains(conversationId(2))) {
                    throw new IllegalStateException("unreadable");
                }
                Map<String, ConversationListingSummary> summaries = new HashMap<>();
                ids.forEach(id -> summaries.put(id,
                        new ConversationListingSummary(id, null, Deployment.Environment.production, ConversationState.READY, AGENT_A, 1, 0)));
                return summaries;
            }).when(conversationMemoryStore).loadListingSummaries(any());
            var registry = new SimpleMeterRegistry();
            restConversationStore.meterRegistry = registry;

            List<ConversationDescriptor> page = restConversationStore.readConversationDescriptors(
                    0, 10, null, null, null, null, null, null);

            List<String> expected = new ArrayList<>(resources(store.subList(0, 11)));
            expected.remove(store.get(2).getResource().toString());
            assertEquals(expected, resources(page));
            assertEquals(0.0, registry.counter("eddi.conversations.listing.orphaned_descriptors").count());
        }

        @Test
        @DisplayName("the deepest page the ceiling allows is served")
        void deepestAllowedPageIsServed() {
            // index * limit == MAX_RESULT_OFFSET: allowed (the store holds fewer rows, so
            // empty).
            assertTrue(restConversationStore.readConversationDescriptors(
                    RestConversationStore.MAX_RESULT_OFFSET / 100, 100, null, null, null, null, null, null).isEmpty());
        }

        @Test
        @DisplayName("a page past the ceiling is refused with a 400 before any query, for an admin too")
        void pagePastTheCeilingIsRefused() throws Exception {
            // seesAllConversations is true for this store: no owner budget would stop the
            // scan.
            assertThrows(BadRequestException.class, () -> restConversationStore.readConversationDescriptors(
                    RestConversationStore.MAX_RESULT_OFFSET / 100 + 1, 100, null, null, null, null, null, null));
            assertThrows(BadRequestException.class, () -> restConversationStore.readConversationDescriptors(
                    Integer.MAX_VALUE, 100, null, null, AGENT_A, null, null, null));

            verify(conversationDescriptorStore, never()).readDescriptors(anyString(), any(), anyInt(), anyInt(), anyBoolean(), any());
        }

        @Test
        @DisplayName("a deep page counts off earlier rows in batches sized to that work, not in batches of 100")
        void deepPageReadsInLargerBatches() throws Exception {
            // index 50 at limit 20 counts off 1,000 matches: one batch of 1,000, not ten of
            // 100.
            restConversationStore.readConversationDescriptors(50, 20, null, null, null, null, null, null);

            verify(conversationDescriptorStore).readDescriptors(anyString(), any(), eq(0), eq(1000), anyBoolean(), any());
            verify(conversationDescriptorStore, never()).readDescriptors(anyString(), any(), anyInt(), eq(100), anyBoolean(), any());
        }

        @Test
        @DisplayName("a search that matches only outside the listing's filters lists nothing — it does not fall back to everything")
        void searchMatchingOutsideTheFiltersListsNothing() throws Exception {
            // Within agent A's conversations "Billing" matches nothing, but it does match
            // conversations of another agent: the search found something, so no fallback.
            when(conversationDescriptorStore.readDescriptors(anyString(), eq("Billing"), anyInt(), anyInt(), anyBoolean(),
                    argThat(restrictions -> restrictions != null && !restrictions.isEmpty())))
                    .thenReturn(List.of());
            when(conversationDescriptorStore.readDescriptors(anyString(), eq("Billing"), eq(0), eq(1), anyBoolean(), eq(List.of())))
                    .thenReturn(List.of(store.get(2)));

            assertTrue(restConversationStore.readConversationDescriptors(0, 10, "Billing", null, AGENT_A, null, null, null).isEmpty());
        }

        @Test
        @DisplayName("a search that matches no conversation at all falls back to the listing without it")
        void searchMatchingNothingFallsBack() throws Exception {
            when(conversationDescriptorStore.readDescriptors(anyString(), eq("zzz"), anyInt(), anyInt(), anyBoolean(), any()))
                    .thenReturn(List.of());

            List<ConversationDescriptor> page = restConversationStore.readConversationDescriptors(0, 10, "zzz", null, AGENT_A, null,
                    null, null);

            assertEquals(agentAConversations().subList(0, 10), resources(page));
        }

        @Test
        @DisplayName("a state filter pages through the conversations in that state")
        void stateFilterPagesThroughMatchingStates() throws Exception {
            // Every fourth conversation has ENDED.
            List<String> endedConversations = new ArrayList<>();
            for (int i = 0; i < store.size(); i += 4) {
                states.put(conversationId(i), ConversationState.ENDED);
                endedConversations.add(store.get(i).getResource().toString());
            }

            List<String> listed = new ArrayList<>();
            for (int index = 0; index < 3; index++) {
                listed.addAll(resources(restConversationStore.readConversationDescriptors(
                        index, 4, null, null, null, null, ConversationState.ENDED, null)));
            }

            assertEquals(endedConversations.subList(0, 12), listed);
        }

        @Test
        @DisplayName("an agent's name is read once per listing, not once per row")
        void agentNameIsReadOncePerAgentVersion() throws Exception {
            store.forEach(descriptor -> descriptor.setAgentName(null));
            var agent = new DocumentDescriptor();
            agent.setName("Agent A");
            when(documentDescriptorStore.readDescriptor(AGENT_A, 1)).thenReturn(agent);

            List<ConversationDescriptor> page = restConversationStore.readConversationDescriptors(
                    0, 10, null, null, null, null, null, null);

            assertEquals(10, page.size());
            assertTrue(page.stream().allMatch(descriptor -> "Agent A".equals(descriptor.getAgentName())));
            verify(documentDescriptorStore, times(1)).readDescriptor(AGENT_A, 1);
        }

        @Test
        @DisplayName("no conversation in the state: an empty page, and no descriptor is read")
        void noConversationInTheStateReadsNoDescriptor() throws Exception {
            List<ConversationDescriptor> page = restConversationStore.readConversationDescriptors(
                    0, 10, null, null, null, null, ConversationState.ENDED, null);

            assertTrue(page.isEmpty(), "every conversation in memory is READY");
            verify(conversationDescriptorStore, never()).readDescriptors(anyString(), any(), anyInt(), anyInt(), anyBoolean(), any());
            verify(conversationMemoryStore).findConversationIdsByState(ConversationState.ENDED, RestConversationStore.MAX_STATE_ID_SET + 1);
        }

        @Test
        @DisplayName("the conversation state is pushed into the query as the ids in that state")
        @SuppressWarnings("unchecked")
        void conversationStateIsPushedDownAsIds() throws Exception {
            states.put(conversationId(7), ConversationState.ENDED);
            states.put(conversationId(41), ConversationState.ENDED);

            List<ConversationDescriptor> page = restConversationStore.readConversationDescriptors(
                    0, 10, null, null, null, null, ConversationState.ENDED, null);

            assertEquals(List.of(store.get(7).getResource().toString(), store.get(41).getResource().toString()), resources(page));
            ArgumentCaptor<List<IResourceFilter.QueryFilters>> captor = ArgumentCaptor.forClass(List.class);
            verify(conversationDescriptorStore, atLeastOnce())
                    .readDescriptors(anyString(), any(), anyInt(), anyInt(), anyBoolean(), captor.capture());
            var idFilter = captor.getAllValues().getFirst().getFirst().getQueryFilters().getFirst();
            assertEquals(IResourceFilter.ID_FIELD, idFilter.getField());
            assertEquals(List.of(conversationId(7), conversationId(41)), ((IResourceFilter.IdIn) idFilter.getFilter()).ids());
            // One summary read, for the two rows: the 58 READY rows are never examined.
            verify(conversationMemoryStore, times(1)).loadListingSummaries(any());
        }

        @Test
        @DisplayName("a state too common for the id set is filtered row by row, with the same page")
        @SuppressWarnings("unchecked")
        void commonStateIsFilteredRowByRow() throws Exception {
            for (int i = 0; i < store.size(); i += 2) {
                states.put(conversationId(i), ConversationState.ENDED);
            }
            List<String> viaIds = resources(restConversationStore.readConversationDescriptors(
                    1, 10, null, null, null, null, ConversationState.ENDED, null));

            restConversationStore.maxStateIdSet = 29;
            clearInvocations(conversationDescriptorStore);
            List<String> rowByRow = resources(restConversationStore.readConversationDescriptors(
                    1, 10, null, null, null, null, ConversationState.ENDED, null));

            assertEquals(viaIds, rowByRow);
            assertEquals(store.get(20).getResource().toString(), rowByRow.getFirst());
            ArgumentCaptor<List<IResourceFilter.QueryFilters>> captor = ArgumentCaptor.forClass(List.class);
            verify(conversationDescriptorStore, atLeastOnce())
                    .readDescriptors(anyString(), any(), anyInt(), anyInt(), anyBoolean(), captor.capture());
            assertTrue(captor.getValue().isEmpty(), "30 ENDED ids are more than the set of 29 the query takes");
        }

        @Test
        @DisplayName("an id read that fails leaves the state to the per-row filter: nothing is left out")
        void failedIdReadFallsBackToRowByRow() throws Exception {
            states.put(conversationId(7), ConversationState.ENDED);
            when(conversationMemoryStore.findConversationIdsByState(any(), anyInt())).thenThrow(new IllegalStateException("index gone"));

            List<ConversationDescriptor> page = restConversationStore.readConversationDescriptors(
                    0, 10, null, null, null, null, ConversationState.ENDED, null);

            assertEquals(List.of(store.get(7).getResource().toString()), resources(page));
        }

        @Test
        @DisplayName("a listing that rejects its bound of rows without filling the page answers 422, never a short page")
        void scanBoundIsReportedNotTruncated() {
            states.put(conversationId(55), ConversationState.ENDED);
            restConversationStore.maxStateIdSet = -1;
            restConversationStore.maxRejectedScan = 25;

            var refused = assertThrows(WebApplicationException.class, () -> restConversationStore.readConversationDescriptors(
                    0, 10, null, null, null, null, ConversationState.ENDED, null));

            assertEquals(422, refused.getResponse().getStatus());
            @SuppressWarnings("unchecked")
            Map<String, String> body = (Map<String, String>) refused.getResponse().getEntity();
            assertEquals(RestConversationStore.SCAN_BOUND_EXCEEDED, body.get("error"));
            assertTrue(body.get("message").contains("rejected 30 conversations"), body.get("message"));
            assertEquals(1.0, restConversationStore.meterRegistry.counter("eddi.conversations.listing.scan_bound_exceeded").count());
        }

        @Test
        @DisplayName("a store that ends exactly at the bound is a complete (empty) answer, not a refusal")
        void storeEndingExactlyAtTheBoundIsNotRefused() {
            // Nothing is ENDED, so all 60 descriptors are rejected: the bound is reached on
            // the last, full batch of 10, with no descriptor left to examine.
            restConversationStore.maxStateIdSet = -1;
            restConversationStore.maxRejectedScan = store.size();

            assertTrue(restConversationStore.readConversationDescriptors(
                    0, 10, null, null, null, null, ConversationState.ENDED, null).isEmpty());
            assertEquals(0.0, restConversationStore.meterRegistry.counter("eddi.conversations.listing.scan_bound_exceeded").count());
        }

        @Test
        @DisplayName("within the bound, the per-row filter still finds a match far down the store")
        void withinTheBoundTheMatchIsFound() {
            states.put(conversationId(55), ConversationState.ENDED);
            restConversationStore.maxStateIdSet = -1;
            restConversationStore.maxRejectedScan = 60;

            List<ConversationDescriptor> page = restConversationStore.readConversationDescriptors(
                    0, 10, null, null, null, null, ConversationState.ENDED, null);

            assertEquals(List.of(store.get(55).getResource().toString()), resources(page));
        }

        @Test
        @DisplayName("a caller who sees only their own conversations keeps the owner budget and is never refused")
        void ownerScopedListingKeepsItsBudget() {
            when(conversationAccessGuard.seesAllConversations()).thenReturn(false);
            when(conversationAccessGuard.callerActor(null)).thenReturn("alice");
            when(conversationAccessGuard.canAccessConversation(any())).thenReturn(true);
            restConversationStore.maxStateIdSet = -1;
            restConversationStore.maxRejectedScan = 5;

            assertTrue(restConversationStore.readConversationDescriptors(
                    0, 10, null, null, null, null, ConversationState.ENDED, null).isEmpty());
        }

        @Test
        @DisplayName("agentVersion is pushed into the agent pattern")
        @SuppressWarnings("unchecked")
        void agentVersionIsPushedDown() throws Exception {
            restConversationStore.readConversationDescriptors(0, 10, null, null, AGENT_A, 3, null, null);

            ArgumentCaptor<List<IResourceFilter.QueryFilters>> captor = ArgumentCaptor.forClass(List.class);
            verify(conversationDescriptorStore, atLeastOnce())
                    .readDescriptors(anyString(), any(), anyInt(), anyInt(), anyBoolean(), captor.capture());
            Pattern agentPattern = Pattern.compile((String) captor.getValue().getFirst().getQueryFilters().getFirst().getFilter());
            String agent = "eddi://ai.labs.agent/agentstore/agents/" + AGENT_A;
            assertTrue(agentPattern.matcher(agent + "?version=3").find());
            assertTrue(agentPattern.matcher(agent + "?foo=1&version=3").find());
            assertTrue(agentPattern.matcher(agent).find(), "no version on the URI: left to the per-row check");
            assertFalse(agentPattern.matcher(agent + "?version=31").find());
            assertFalse(agentPattern.matcher(agent + "?version=4").find());
        }
    }
}
