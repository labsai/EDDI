/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.runtime.ConversationQueueRefusedException;
import java.util.logging.Logger;
import java.util.logging.LogRecord;
import java.util.logging.Level;
import java.util.logging.Handler;
import java.util.ArrayList;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IConversationService.ConversationNotFoundException;
import ai.labs.eddi.engine.api.IConversationService.*;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.gdpr.ProcessingRestrictedException;
import ai.labs.eddi.engine.gdpr.ProcessingRestrictionUnavailableException;
import ai.labs.eddi.engine.hitl.HitlAccessGuard;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.descriptor.model.ConversationDescriptor;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.security.ConversationAccessGuard;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.engine.tenancy.QuotaAccountingUnavailableException;
import ai.labs.eddi.engine.tenancy.QuotaExceededException;
import ai.labs.eddi.engine.tenancy.rest.QuotaAccountingUnavailableExceptionMapper;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.container.AsyncResponse;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import jakarta.ws.rs.NotFoundException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link RestAgentEngine}.
 */
class RestAgentEngineTest {

    private IConversationService conversationService;
    private IConversationDescriptorStore descriptorStore;
    private SecurityIdentity identity;
    private OwnershipValidator ownershipValidator;
    private RestAgentEngine restAgentEngine;

    @BeforeEach
    void setUp() throws Exception {
        conversationService = mock(IConversationService.class);
        descriptorStore = mock(IConversationDescriptorStore.class);
        identity = mock(SecurityIdentity.class);
        ownershipValidator = mock(OwnershipValidator.class);
        when(ownershipValidator.validateAndResolveUserId(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        // Default: every conversation has a descriptor owned by the caller. The
        // ownership decision itself is the (mocked) OwnershipValidator's; a MISSING
        // descriptor is no longer a pass-through (see descriptorMissing_* below).
        var ownedDescriptor = new ConversationDescriptor();
        ownedDescriptor.setUserId("test-user");
        when(descriptorStore.readDescriptor(anyString(), anyInt())).thenReturn(ownedDescriptor);
        var conversationMemoryStore = mock(IConversationMemoryStore.class);
        var hitlAccessGuard = new HitlAccessGuard(identity, ownershipValidator, descriptorStore, conversationService,
                mock(IGroupConversationService.class));
        var conversationAccessGuard = new ConversationAccessGuard(identity, ownershipValidator, descriptorStore);
        var hitlToolJournalStore = mock(IHitlToolJournalStore.class);
        restAgentEngine = new RestAgentEngine(conversationService, conversationMemoryStore, identity, ownershipValidator,
                conversationAccessGuard, mock(ResourceAccessGuard.class), hitlAccessGuard, hitlToolJournalStore, mock(AgentDisplayNameResolver.class),
                30);
    }

    @Nested
    @DisplayName("startConversation")
    class StartConversation {

        @Test
        @DisplayName("should return 201 with location on success")
        void success() throws Exception {
            var result = new IConversationService.ConversationResult("conv-1", URI.create("/conversations/conv-1"));
            when(conversationService.startConversation(any(), anyString(), any(), any()))
                    .thenReturn(result);

            Response response = restAgentEngine.startConversation("agent-1",
                    Deployment.Environment.production, "user-1");

            assertEquals(201, response.getStatus());
            assertEquals(URI.create("/conversations/conv-1"), response.getLocation());
            verify(conversationService).startConversation(Deployment.Environment.production, "agent-1", "user-1", Map.of());
        }

        @Test
        @DisplayName("should return 403 for GDPR restriction")
        void gdprRestriction() throws Exception {
            when(conversationService.startConversation(any(), anyString(), any(), any()))
                    .thenThrow(new ProcessingRestrictedException("Processing restricted for user-1"));

            Response response = restAgentEngine.startConversationWithContext("agent-1",
                    Deployment.Environment.production, "user-1", Map.of());

            assertEquals(403, response.getStatus());
        }

        @Test
        @DisplayName("should return 404 for agent not ready")
        void agentNotReady() throws Exception {
            when(conversationService.startConversation(any(), anyString(), any(), any()))
                    .thenThrow(new AgentNotReadyException("Not deployed"));

            Response response = restAgentEngine.startConversation("agent-1",
                    Deployment.Environment.production, "user-1");

            assertEquals(404, response.getStatus());
        }

        @Test
        @DisplayName("should throw ISE for store exceptions")
        void storeException() throws Exception {
            when(conversationService.startConversation(any(), anyString(), any(), any()))
                    .thenThrow(new ResourceStoreException("DB error"));

            assertThrows(InternalServerErrorException.class,
                    () -> restAgentEngine.startConversation("agent-1",
                            Deployment.Environment.production, "user-1"));
        }
    }

    @Nested
    @DisplayName("endConversation")
    class EndConversation {

        @Test
        @DisplayName("should return 200")
        void success() {
            Response response = restAgentEngine.endConversation("conv-1");

            assertEquals(200, response.getStatus());
            // G4: the engine attributes the end to the calling principal (null for the
            // unauthenticated mock identity here) via the 2-arg overload.
            verify(conversationService).endConversation("conv-1", null);
        }

        @Test
        @DisplayName("A11: an unknown conversation id answers 404 and ends nothing")
        void unknownConversationIsNotFound() {
            when(conversationService.getStoredConversationState("missing"))
                    .thenThrow(new IConversationService.ConversationNotFoundException("No conversation found! (conversationId=missing)"));

            assertThrows(IConversationService.ConversationNotFoundException.class, () -> restAgentEngine.endConversation("missing"));
            verify(conversationService, never()).endConversation(eq("missing"), any());
        }

        @Test
        @DisplayName("an end checks the store, not this node's cached state: a conversation deleted elsewhere answers 404")
        void endOfAConversationDeletedElsewhereIsNotFound() {
            // This node still caches READY; the store no longer has the conversation.
            lenient().when(conversationService.getConversationState("gone")).thenReturn(ConversationState.READY);
            when(conversationService.getStoredConversationState("gone"))
                    .thenThrow(new IConversationService.ConversationNotFoundException("No conversation found! (conversationId=gone)"));

            assertThrows(IConversationService.ConversationNotFoundException.class, () -> restAgentEngine.endConversation("gone"));
            verify(conversationService, never()).endConversation(eq("gone"), any());
        }

        @Test
        @DisplayName("A11: the sync timeout's 408 carries a JSON error body")
        void requestTimeoutHasABody() {
            Response timeout = RestAgentEngine.requestTimeout();

            assertEquals(408, timeout.getStatus());
            assertNotNull(timeout.getEntity());
            assertTrue(timeout.getEntity().toString().contains(RestAgentEngine.REQUEST_TIMEOUT_CODE));
        }
    }

    @Nested
    @DisplayName("readConversation")
    class ReadConversation {

        @Test
        @DisplayName("should return snapshot on success")
        void success() throws Exception {
            var snapshot = new SimpleConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.READY);
            when(conversationService.readConversation("conv-1", false, false, List.of()))
                    .thenReturn(snapshot);

            SimpleConversationMemorySnapshot result = restAgentEngine
                    .readConversation("conv-1", false, false, List.of());

            assertEquals(ConversationState.READY, result.getConversationState());
        }

        @Test
        @DisplayName("should throw ISE for store exceptions")
        void storeException() throws Exception {
            when(conversationService.readConversation(anyString(), any(), any(), any()))
                    .thenThrow(new ResourceStoreException("DB error"));

            assertThrows(InternalServerErrorException.class,
                    () -> restAgentEngine.readConversation("conv-1", false, false, List.of()));
        }

        @Test
        @DisplayName("should propagate ResourceNotFoundException")
        void notFound() throws Exception {
            when(conversationService.readConversation(anyString(), any(), any(), any()))
                    .thenThrow(new ResourceNotFoundException("Not found"));

            assertThrows(ResourceNotFoundException.class,
                    () -> restAgentEngine.readConversation("conv-1", false, false, List.of()));
        }
    }

    @Nested
    @DisplayName("getConversationState")
    class GetConversationState {

        @Test
        @DisplayName("should delegate to service")
        void delegatesToService() {
            when(conversationService.getConversationState("conv-1"))
                    .thenReturn(ConversationState.READY);

            assertEquals(ConversationState.READY,
                    restAgentEngine.getConversationState("conv-1"));
        }
    }

    @Nested
    @DisplayName("undo/redo")
    class UndoRedo {

        @Test
        @DisplayName("undo should return 200 when performed")
        void undoSuccess() throws Exception {
            when(conversationService.undo("conv-1")).thenReturn(true);

            Response response = restAgentEngine.undo("conv-1");

            assertEquals(200, response.getStatus());
        }

        @Test
        @DisplayName("undo should return 409 when not performed")
        void undoConflict() throws Exception {
            when(conversationService.undo("conv-1")).thenReturn(false);

            Response response = restAgentEngine.undo("conv-1");

            assertEquals(409, response.getStatus());
        }

        @Test
        @DisplayName("A9: undo and redo on an ENDED conversation answer 410, like say and rerun")
        void undoRedoOnEndedConversationIsGone() throws Exception {
            when(conversationService.undo("conv-1")).thenReturn(false);
            when(conversationService.redo("conv-1")).thenReturn(false);
            when(conversationService.getStoredConversationState("conv-1")).thenReturn(ConversationState.ENDED);

            assertEquals(410, restAgentEngine.undo("conv-1").getStatus());
            assertEquals(410, restAgentEngine.redo("conv-1").getStatus());
        }

        @Test
        @DisplayName("a refused undo/redo reads the store's state: ENDED by another node answers 410 although this node caches READY")
        void undoRedoRefusedOverAStaleCachedStateIsGone() throws Exception {
            when(conversationService.undo("conv-1")).thenReturn(false);
            when(conversationService.redo("conv-1")).thenReturn(false);
            lenient().when(conversationService.getConversationState("conv-1")).thenReturn(ConversationState.READY);
            when(conversationService.getStoredConversationState("conv-1")).thenReturn(ConversationState.ENDED);

            assertEquals(410, restAgentEngine.undo("conv-1").getStatus());
            assertEquals(410, restAgentEngine.redo("conv-1").getStatus());
        }

        @Test
        @DisplayName("redo should return 200 when performed")
        void redoSuccess() throws Exception {
            when(conversationService.redo("conv-1")).thenReturn(true);

            Response response = restAgentEngine.redo("conv-1");

            assertEquals(200, response.getStatus());
        }

        @Test
        @DisplayName("redo should return 409 when not performed")
        void redoConflict() throws Exception {
            when(conversationService.redo("conv-1")).thenReturn(false);

            Response response = restAgentEngine.redo("conv-1");

            assertEquals(409, response.getStatus());
        }

        @Test
        @DisplayName("isUndoAvailable should throw ISE for store errors")
        void isUndoStoreError() throws Exception {
            when(conversationService.isUndoAvailable("conv-1"))
                    .thenThrow(new ResourceStoreException("DB error"));

            assertThrows(InternalServerErrorException.class,
                    () -> restAgentEngine.isUndoAvailable("conv-1"));
        }

        @Test
        @DisplayName("isRedoAvailable should throw ISE for store errors")
        void isRedoStoreError() throws Exception {
            when(conversationService.isRedoAvailable("conv-1"))
                    .thenThrow(new ResourceStoreException("DB error"));

            assertThrows(InternalServerErrorException.class,
                    () -> restAgentEngine.isRedoAvailable("conv-1"));
        }
    }

    @Nested
    @DisplayName("sayWithinContext")
    class SayWithinContext {

        @Test
        @DisplayName("should set timeout and delegate to service")
        void delegatesToService() throws Exception {
            var asyncResponse = mock(AsyncResponse.class);
            var inputData = new InputData("Hello", Map.of());

            restAgentEngine.sayWithinContext("conv-1", false, false,
                    List.of(), inputData, asyncResponse);

            verify(asyncResponse).setTimeout(30, TimeUnit.SECONDS);
            verify(conversationService).say(eq("conv-1"), eq(false), eq(false),
                    eq(List.of()), eq(inputData), eq(false), any());
        }

        @Test
        @DisplayName("L4: every turn re-checks access to the conversation's agent, and a refusal stops the turn")
        void turnAccessRecheckedOnSayAndRerun() throws Exception {
            var guard = mock(ConversationAccessGuard.class);
            var engine = new RestAgentEngine(conversationService, mock(IConversationMemoryStore.class), identity, ownershipValidator, guard,
                    mock(ResourceAccessGuard.class), mock(HitlAccessGuard.class), mock(IHitlToolJournalStore.class),
                    mock(AgentDisplayNameResolver.class), 30);
            doThrow(new ForbiddenException("Access denied: you do not have access to this agent")).when(guard)
                    .requireConversationTurnAccess("conv-revoked");

            assertThrows(ForbiddenException.class, () -> engine.sayWithinContext("conv-revoked", false, false, List.of(),
                    new InputData("Hello", Map.of()), mock(AsyncResponse.class)));
            assertThrows(ForbiddenException.class, () -> engine.say("conv-revoked", false, false, List.of(), "Hello", mock(AsyncResponse.class)));
            assertThrows(ForbiddenException.class,
                    () -> engine.rerunLastConversationStep("conv-revoked", null, false, false, List.of(), mock(AsyncResponse.class)));
            verify(conversationService, never()).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
            verify(guard, never()).requireConversationOwner(anyString());
        }

        @Test
        @DisplayName("should resume with CONFLICT for agent mismatch")
        void agentMismatch() throws Exception {
            var asyncResponse = mock(AsyncResponse.class);
            var inputData = new InputData("Hello", Map.of());

            doThrow(new AgentMismatchException("mismatch"))
                    .when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());

            restAgentEngine.sayWithinContext("conv-1", false, false,
                    List.of(), inputData, asyncResponse);

            var captor = ArgumentCaptor.forClass(Response.class);
            verify(asyncResponse).resume(captor.capture());
            assertEquals(409, captor.getValue().getStatus());
        }

        @Test
        @DisplayName("should resume with GONE for ended conversation")
        void conversationEnded() throws Exception {
            var asyncResponse = mock(AsyncResponse.class);
            var inputData = new InputData("Hello", Map.of());

            doThrow(new ConversationEndedException("ended"))
                    .when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());

            restAgentEngine.sayWithinContext("conv-1", false, false,
                    List.of(), inputData, asyncResponse);

            var captor = ArgumentCaptor.forClass(Response.class);
            verify(asyncResponse).resume(captor.capture());
            assertEquals(410, captor.getValue().getStatus());
        }

        /**
         * A queued turn skipped because the conversation changed under it (a superseded
         * rerun, a turn that could not be rebuilt) must not be told to "retry shortly"
         * as if the conversation were merely busy; one skipped because it ended is
         * answered like any say into an ended conversation.
         */
        @ParameterizedTest
        @CsvSource({"ENDED,410,", "IN_PROGRESS,409,retry shortly", "READY,409,changed while your message was queued",
                "ERROR,409,changed while your message was queued"})
        @DisplayName("a skipped turn is answered according to the state it was skipped in")
        void skippedTurnAnswer(ConversationState state, int status, String reasonFragment) throws Exception {
            var asyncResponse = mock(AsyncResponse.class);
            doAnswer(inv -> {
                var snapshot = new SimpleConversationMemorySnapshot();
                snapshot.setConversationState(state);
                ((IConversationService.ConversationResponseHandler) inv.getArgument(6)).onSkipped(snapshot);
                return null;
            }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());

            restAgentEngine.sayWithinContext("conv-1", false, false, List.of(), new InputData("Hello", Map.of()), asyncResponse);

            var captor = ArgumentCaptor.forClass(Response.class);
            verify(asyncResponse).resume(captor.capture());
            assertEquals(status, captor.getValue().getStatus());
            if (reasonFragment != null) {
                assertTrue(String.valueOf(captor.getValue().getEntity()).contains(reasonFragment),
                        "got: " + captor.getValue().getEntity());
            }
        }

        @Test
        @DisplayName("should resume with NOT_FOUND for agent not ready")
        void agentNotReady() throws Exception {
            var asyncResponse = mock(AsyncResponse.class);
            var inputData = new InputData("Hello", Map.of());

            doThrow(new AgentNotReadyException("not deployed"))
                    .when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());

            restAgentEngine.sayWithinContext("conv-1", false, false,
                    List.of(), inputData, asyncResponse);

            verify(asyncResponse).resume(any(NotFoundException.class));
        }

        @Test
        @DisplayName("a deployment that failed on the server answers 503 agent_deployment_failed, not the 404 of a missing deployment")
        void agentDeploymentFailedIsServiceUnavailable() throws Exception {
            var asyncResponse = mock(AsyncResponse.class);
            var inputData = new InputData("Hello", Map.of());

            doThrow(new IConversationService.AgentDeploymentFailedException("deployment failed"))
                    .when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());

            restAgentEngine.sayWithinContext("conv-1", false, false,
                    List.of(), inputData, asyncResponse);

            ArgumentCaptor<Response> captor = ArgumentCaptor.forClass(Response.class);
            verify(asyncResponse).resume(captor.capture());
            assertEquals(503, captor.getValue().getStatus());
            assertTrue(String.valueOf(captor.getValue().getEntity()).contains(RestAgentEngine.AGENT_DEPLOYMENT_FAILED));
        }

        @Test
        @DisplayName("should resume with FORBIDDEN for GDPR restriction")
        void gdprRestricted() throws Exception {
            var asyncResponse = mock(AsyncResponse.class);
            var inputData = new InputData("Hello", Map.of());

            doThrow(new ProcessingRestrictedException("restricted"))
                    .when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());

            restAgentEngine.sayWithinContext("conv-1", false, false,
                    List.of(), inputData, asyncResponse);

            var captor = ArgumentCaptor.forClass(Response.class);
            verify(asyncResponse).resume(captor.capture());
            assertEquals(403, captor.getValue().getStatus());
        }

        /**
         * The honest-503 fix landed on the synchronous start endpoint only. {@code say}
         * is resumed through an {@code AsyncResponse}, which never reaches an
         * {@code ExceptionMapper}, so during a store failover the hottest path in the
         * system answered 500 "An internal error occurred" — not the promised 503
         * {@code restriction_status_unavailable} — and wrote two ERROR stack traces per
         * turn per user. Monitoring keyed on 5xx saw a code bug rather than an outage.
         */
        @Test
        @DisplayName("should resume with 503 restriction_status_unavailable, not 500, when the Art. 18 flag cannot be read")
        void gdprRestrictionStatusUnavailable() throws Exception {
            var asyncResponse = mock(AsyncResponse.class);
            var inputData = new InputData("Hello", Map.of());

            doThrow(new ProcessingRestrictionUnavailableException(
                    "Cannot determine processing-restriction status right now; the request was not processed",
                    new RuntimeException("connection refused")))
                    .when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());

            // Without the explicit catch this fell through to the generic handler,
            // which THROWS InternalServerErrorException instead of resuming — so
            // both assertions below fail on the old code.
            restAgentEngine.sayWithinContext("conv-1", false, false,
                    List.of(), inputData, asyncResponse);

            var captor = ArgumentCaptor.forClass(Response.class);
            verify(asyncResponse).resume(captor.capture());
            Response resumed = captor.getValue();
            assertEquals(503, resumed.getStatus());
            assertEquals("5", resumed.getHeaderString("Retry-After"));
            assertEquals(Map.of("error", "restriction_status_unavailable",
                    "message", "Cannot determine processing-restriction status right now; the request was not processed"),
                    resumed.getEntity());
        }

        /**
         * The branch above built its body with {@code Map.of("message",
         * e.getMessage())}, unguarded — unlike the quota branch two clauses down.
         * {@code Map.of} throws {@link NullPointerException} on a null value, and an
         * exception raised inside a catch clause is not seen by the sibling catches, so
         * a thrower carrying no message would leave the {@code AsyncResponse} unresumed
         * and the request hanging to its timeout: strictly worse than the 500 this
         * branch was added to replace.
         */
        @Test
        @DisplayName("a restriction failure carrying no message still resumes, with the mapper's fallback text")
        void gdprRestrictionStatusUnavailableWithoutAMessageStillResumes() throws Exception {
            var asyncResponse = mock(AsyncResponse.class);
            var inputData = new InputData("Hello", Map.of());

            doThrow(new ProcessingRestrictionUnavailableException(null, new RuntimeException("connection refused")))
                    .when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());

            restAgentEngine.sayWithinContext("conv-1", false, false,
                    List.of(), inputData, asyncResponse);

            var captor = ArgumentCaptor.forClass(Response.class);
            verify(asyncResponse).resume(captor.capture());
            Response resumed = captor.getValue();
            assertEquals(503, resumed.getStatus());
            assertEquals(Map.of("error", "restriction_status_unavailable",
                    "message", "Processing-restriction status unavailable"), resumed.getEntity());
        }

        /**
         * A quota store that cannot answer refuses the turn for safety, which is right
         * — but it is not the tenant being over a limit. Routing it through the
         * ordinary denial path answered 429 with {@code Retry-After: 60} and spiked
         * {@code eddi.tenant.quota.denied}, so neither the client nor the dashboard
         * could tell a database outage from an exhausted allowance.
         */
        @Test
        @DisplayName("should resume with 503 quota_accounting_unavailable, not 429, when the quota store cannot answer")
        void quotaAccountingUnavailable() throws Exception {
            var asyncResponse = mock(AsyncResponse.class);
            var inputData = new InputData("Hello", Map.of());

            doThrow(new QuotaAccountingUnavailableException("Quota accounting unavailable — denying request for safety"))
                    .when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());

            restAgentEngine.sayWithinContext("conv-1", false, false,
                    List.of(), inputData, asyncResponse);

            var captor = ArgumentCaptor.forClass(Response.class);
            verify(asyncResponse).resume(captor.capture());
            Response resumed = captor.getValue();
            assertEquals(503, resumed.getStatus());
            assertEquals(Map.of("error", "quota_accounting_unavailable",
                    "message", "Quota accounting unavailable — denying request for safety"),
                    resumed.getEntity());
        }

        /**
         * {@code Map.of} throws {@link NullPointerException} on a null value, and this
         * branch runs inside a {@code catch} — an exception raised there is not seen by
         * the sibling catches, so the {@code AsyncResponse} would never be resumed and
         * the request would hang to its timeout rather than answering 503. The fallback
         * text keeps the body identical to the one
         * {@code QuotaAccountingUnavailableExceptionMapper} produces on the synchronous
         * endpoints.
         */
        @Test
        @DisplayName("a quota-outage refusal carrying no message still resumes, with a fixed body")
        void quotaAccountingUnavailableWithoutAMessage() throws Exception {
            var asyncResponse = mock(AsyncResponse.class);
            var inputData = new InputData("Hello", Map.of());

            doThrow(new QuotaAccountingUnavailableException(null))
                    .when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());

            restAgentEngine.sayWithinContext("conv-1", false, false,
                    List.of(), inputData, asyncResponse);

            var captor = ArgumentCaptor.forClass(Response.class);
            verify(asyncResponse).resume(captor.capture());
            Response resumed = captor.getValue();
            assertEquals(503, resumed.getStatus());
            assertEquals(Map.of("error", "quota_accounting_unavailable",
                    "message", "Quota accounting unavailable"), resumed.getEntity());
        }

        /**
         * The branch exists because {@code say} is resumed through an
         * {@code AsyncResponse} and so never reaches
         * {@link QuotaAccountingUnavailableExceptionMapper}, which is what answers the
         * synchronous endpoints. Two code paths, one outage: a client that retries
         * {@code POST /agents/{env}/{agentId}} and then {@code POST
         * /agents/{conversationId}} must not be told two different things, and the
         * branch's own comment promises exactly that ("Body and headers mirror the
         * mapper so both surfaces look identical to clients").
         * <p>
         * So the mapper is the oracle here rather than a second copy of its expected
         * body — a duplicated literal drifts silently, while an equality against the
         * mapper cannot. The header is the half nothing else pins and the half most
         * likely to be wrong: the exception extends {@link RejectedExecutionException}
         * and sits one clause above the backpressure branch, and the sibling quota
         * branch two clauses up answers {@code Retry-After: 60}. A store failover
         * clears in seconds, so telling a client to wait a minute — or omitting the
         * header entirely and leaving the retry interval to the client — is a real
         * behaviour change that the status and body assertions above would not notice.
         */
        @Test
        @DisplayName("the async 503 for a quota-store outage is the mapper's own answer, Retry-After included")
        void quotaAccountingUnavailableMirrorsTheSynchronousMapper() throws Exception {
            var asyncResponse = mock(AsyncResponse.class);
            var inputData = new InputData("Hello", Map.of());
            var outage = new QuotaAccountingUnavailableException("Quota accounting unavailable — denying request for safety");

            doThrow(outage).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());

            restAgentEngine.sayWithinContext("conv-1", false, false,
                    List.of(), inputData, asyncResponse);

            var captor = ArgumentCaptor.forClass(Response.class);
            verify(asyncResponse).resume(captor.capture());
            Response resumed = captor.getValue();

            Response synchronousAnswer = new QuotaAccountingUnavailableExceptionMapper().toResponse(outage);

            assertEquals(synchronousAnswer.getStatus(), resumed.getStatus(),
                    "the same outage must not be a 503 on one endpoint and something else on the other");
            assertEquals(synchronousAnswer.getEntity(), resumed.getEntity(),
                    "a client switching endpoints mid-outage parses one error code, not two");
            assertEquals(synchronousAnswer.getMediaType(), resumed.getMediaType(),
                    "a JSON body announced as text/plain is unparseable to the same client");
            assertEquals(synchronousAnswer.getHeaderString("Retry-After"), resumed.getHeaderString("Retry-After"),
                    "the retry interval is part of the answer, and the two surfaces have to agree on it");
            assertEquals("5", resumed.getHeaderString("Retry-After"),
                    "a store failover clears in seconds — 60 is the over-quota backoff and would idle every client "
                            + "for a minute after the store came back");
        }

        @Test
        @DisplayName("should resume with 429 quota_exceeded, not 500, when the api-call quota denies")
        void quotaExceeded() throws Exception {
            var asyncResponse = mock(AsyncResponse.class);
            var inputData = new InputData("Hello", Map.of());

            doThrow(new QuotaExceededException("API rate limit (5/min) exceeded for tenant 'default'"))
                    .when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());

            restAgentEngine.sayWithinContext("conv-1", false, false,
                    List.of(), inputData, asyncResponse);

            // say() is resumed via AsyncResponse, so QuotaExceededExceptionMapper never
            // runs — without an explicit catch this fell through to the generic handler
            // and surfaced as a 500.
            var captor = ArgumentCaptor.forClass(Response.class);
            verify(asyncResponse).resume(captor.capture());
            Response resumed = captor.getValue();
            assertEquals(429, resumed.getStatus());
            assertEquals("60", resumed.getHeaderString("Retry-After"));
            assertEquals(Map.of("error", "quota_exceeded", "message", "API rate limit (5/min) exceeded for tenant 'default'"),
                    resumed.getEntity());
        }

        @Test
        @DisplayName("should resume with 404, not 500, when the conversation does not exist")
        void conversationNotFound() throws Exception {
            var asyncResponse = mock(AsyncResponse.class);
            var inputData = new InputData("Hello", Map.of());

            doThrow(new ConversationNotFoundException("No conversation found! (conversationId=conv-gone)"))
                    .when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());

            restAgentEngine.sayWithinContext("conv-gone", false, false,
                    List.of(), inputData, asyncResponse);

            // Same shape as the quota branch above: say() is resumed via
            // AsyncResponse, so ConversationNotFoundExceptionMapper never runs and
            // this fell through to the generic handler as a 500 — while every GET
            // on the same conversation already answered 404.
            var captor = ArgumentCaptor.forClass(Response.class);
            verify(asyncResponse).resume(captor.capture());
            Response resumed = captor.getValue();
            assertEquals(404, resumed.getStatus());
            assertEquals("No conversation found! (conversationId=conv-gone)", resumed.getEntity());
        }

        @Test
        @DisplayName("should resume with NotFoundException for resource not found")
        void resourceNotFound() throws Exception {
            var asyncResponse = mock(AsyncResponse.class);
            var inputData = new InputData("Hello", Map.of());

            doThrow(new ResourceNotFoundException("not found"))
                    .when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());

            restAgentEngine.sayWithinContext("conv-1", false, false,
                    List.of(), inputData, asyncResponse);

            verify(asyncResponse).resume(any(NotFoundException.class));
        }

        @Test
        @DisplayName("should resume with 503 + Retry-After, not 500, when the node is draining")
        void rejectedWhileShuttingDown() throws Exception {
            var asyncResponse = mock(AsyncResponse.class);
            var inputData = new InputData("Hello", Map.of());

            // ConversationService#rejectIfShuttingDown throws this synchronously on the
            // request thread once GracefulShutdownService flips isShuttingDown.
            doThrow(new RejectedExecutionException(
                    "This node is shutting down and no longer accepts new conversation turns — retry against another node"))
                    .when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());

            // Without the explicit catch this fell through to the generic handler, which
            // THROWS InternalServerErrorException instead of resuming — so the assertions
            // below (resume called at all, and with 503) both fail on the old code.
            restAgentEngine.sayWithinContext("conv-1", false, false,
                    List.of(), inputData, asyncResponse);

            var captor = ArgumentCaptor.forClass(Response.class);
            verify(asyncResponse).resume(captor.capture());
            Response resumed = captor.getValue();
            assertEquals(503, resumed.getStatus());
            assertEquals("5", resumed.getHeaderString("Retry-After"));
            assertEquals(Map.of("error", "capacity_exceeded",
                    "message", "This node is shutting down and no longer accepts new conversation turns"
                            + " — retry against another node"),
                    resumed.getEntity());
        }

        @Test
        @DisplayName("a coordinator refusal is a 503 with no second WARN line here")
        void coordinatorRefusalIsNotLoggedAgain() throws Exception {
            var asyncResponse = mock(AsyncResponse.class);
            doThrow(new ConversationQueueRefusedException("Conversation conv-1 already has 20 turns waiting"))
                    .when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());
            List<LogRecord> records = new ArrayList<>();
            Handler handler = new Handler() {
                @Override
                public void publish(LogRecord record) {
                    records.add(record);
                }

                @Override
                public void flush() {
                }

                @Override
                public void close() {
                }
            };
            Logger julLogger = Logger.getLogger(RestAgentEngine.class.getName());
            Level previous = julLogger.getLevel();
            julLogger.setLevel(Level.ALL);
            julLogger.addHandler(handler);
            try {
                restAgentEngine.sayWithinContext("conv-1", false, false, List.of(), new InputData("Hello", Map.of()), asyncResponse);
            } finally {
                julLogger.removeHandler(handler);
                julLogger.setLevel(previous);
            }

            var captor = ArgumentCaptor.forClass(Response.class);
            verify(asyncResponse).resume(captor.capture());
            assertEquals(503, captor.getValue().getStatus());
            assertEquals(List.of(), records.stream().filter(r -> r.getLevel().intValue() >= Level.WARNING.intValue()).toList());
        }

        @Test
        @DisplayName("should resume with 503 when the coordinator rejects with a null message")
        void rejectedWithoutMessage() throws Exception {
            var asyncResponse = mock(AsyncResponse.class);
            var inputData = new InputData("Hello", Map.of());

            doThrow(new RejectedExecutionException())
                    .when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());

            restAgentEngine.sayWithinContext("conv-1", false, false,
                    List.of(), inputData, asyncResponse);

            var captor = ArgumentCaptor.forClass(Response.class);
            verify(asyncResponse).resume(captor.capture());
            Response resumed = captor.getValue();
            assertEquals(503, resumed.getStatus());
            // mirrors RejectedExecutionExceptionMapper's null-message fallback
            assertEquals(Map.of("error", "capacity_exceeded", "message", "Service temporarily unavailable"),
                    resumed.getEntity());
        }

        @Test
        @DisplayName("should resume with 400 + JSON body, not 500, for a malformed conversation id")
        void malformedConversationIdIsBadRequest() throws Exception {
            var asyncResponse = mock(AsyncResponse.class);
            var inputData = new InputData("Hello", Map.of());

            // What the MongoDB driver throws for an id that is not a 24-char hex string —
            // raised inside the driver, so its text is not passed to the client.
            var driverRejection = new IllegalArgumentException("state should be: hexString has 24 characters");
            driverRejection.setStackTrace(new StackTraceElement[]{
                    new StackTraceElement("org.bson.types.ObjectId", "<init>", "ObjectId.java", 210)});
            // doAnswer, not doThrow: Mockito rewrites the stack trace of an exception it
            // throws.
            doAnswer(invocation -> {
                throw driverRejection;
            }).when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());

            restAgentEngine.sayWithinContext("not-an-id", false, false, List.of(), inputData, asyncResponse);

            var captor = ArgumentCaptor.forClass(Response.class);
            verify(asyncResponse).resume(captor.capture());
            Response resumed = captor.getValue();
            assertEquals(400, resumed.getStatus());
            @SuppressWarnings("unchecked")
            var body = (Map<String, String>) resumed.getEntity();
            assertEquals("bad_request", body.get("error"));
            assertTrue(body.get("message").startsWith("The request contains an invalid value (reference "), body.get("message"));
            assertFalse(body.get("message").contains("hexString"), "the driver's own text must not reach the client");
        }

        @Test
        @DisplayName("should throw ISE for generic exception")
        void genericException() throws Exception {
            var asyncResponse = mock(AsyncResponse.class);
            var inputData = new InputData("Hello", Map.of());

            doThrow(new RuntimeException("unexpected"))
                    .when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());

            assertThrows(InternalServerErrorException.class,
                    () -> restAgentEngine.sayWithinContext("conv-1", false, false,
                            List.of(), inputData, asyncResponse));
            verify(asyncResponse, never()).resume(any(Response.class));
        }
    }

    @Nested
    @DisplayName("say (plain string)")
    class SayPlainString {

        @Test
        @DisplayName("should delegate to sayWithinContext with InputData")
        void delegatesToSayWithinContext() throws Exception {
            var asyncResponse = mock(AsyncResponse.class);

            restAgentEngine.say("conv-1", false, false, List.of(), "Hello world", asyncResponse);

            verify(asyncResponse).setTimeout(30, TimeUnit.SECONDS);
            verify(conversationService).say(eq("conv-1"), eq(false), eq(false),
                    eq(List.of()), any(InputData.class), eq(false), any());
        }
    }

    @Nested
    @DisplayName("rerunLastConversationStep")
    class RerunLastStep {

        @Test
        @DisplayName("should pass rerunOnly=true and language context")
        void delegatesWithRerunFlag() throws Exception {
            var asyncResponse = mock(AsyncResponse.class);

            restAgentEngine.rerunLastConversationStep("conv-1", "en", false, false,
                    List.of(), asyncResponse);

            verify(asyncResponse).setTimeout(30, TimeUnit.SECONDS);
            var captor = ArgumentCaptor.forClass(InputData.class);
            verify(conversationService).say(eq("conv-1"), eq(false), eq(false),
                    eq(List.of()), captor.capture(), eq(true), any());
            InputData capturedInput = captor.getValue();
            assertEquals("", capturedInput.getInput());
            assertTrue(capturedInput.getContext().containsKey("lang"));
        }

        /**
         * {@code language} used to be mandatory ({@code checkNotEmpty}) and 400'd every
         * caller who followed the endpoint's own description, which never mentioned it.
         * It is optional now, like on {@code say()} — a rerun without it simply carries
         * no language context.
         */
        @Test
        @DisplayName("a rerun with no stored turn of its own to re-execute is answered 409")
        void nothingToRerunIs409() throws Exception {
            var asyncResponse = mock(AsyncResponse.class);
            doThrow(new IConversationService.NothingToRerunException("interrupted")).when(conversationService)
                    .say(eq("conv-1"), any(), any(), any(), any(), eq(true), any());

            restAgentEngine.rerunLastConversationStep("conv-1", null, false, false, List.of(), asyncResponse);

            var captor = ArgumentCaptor.forClass(Response.class);
            verify(asyncResponse).resume(captor.capture());
            assertEquals(409, captor.getValue().getStatus());
        }

        @Test
        @DisplayName("a rerun without a language proceeds, with no language context")
        void nullLanguageIsOptional() throws Exception {
            var asyncResponse = mock(AsyncResponse.class);

            restAgentEngine.rerunLastConversationStep("conv-1", null, false, false,
                    List.of(), asyncResponse);

            var captor = ArgumentCaptor.forClass(InputData.class);
            verify(conversationService).say(eq("conv-1"), eq(false), eq(false),
                    eq(List.of()), captor.capture(), eq(true), any());
            assertTrue(captor.getValue().getContext().isEmpty(),
                    "absent language means no context entry, exactly as on say()");
        }

        @Test
        @DisplayName("should resume with 503 while draining (rerun shares sayInternal)")
        void rejectedWhileShuttingDown() throws Exception {
            var asyncResponse = mock(AsyncResponse.class);

            doThrow(new RejectedExecutionException("node draining"))
                    .when(conversationService).say(anyString(), any(), any(), any(), any(), anyBoolean(), any());

            restAgentEngine.rerunLastConversationStep("conv-1", "en", false, false,
                    List.of(), asyncResponse);

            var captor = ArgumentCaptor.forClass(Response.class);
            verify(asyncResponse).resume(captor.capture());
            Response resumed = captor.getValue();
            assertEquals(503, resumed.getStatus());
            assertEquals("5", resumed.getHeaderString("Retry-After"));
        }
    }

    @Nested
    @DisplayName("readConversationLog")
    class ReadConversationLog {

        @Test
        @DisplayName("should return 200 with content on success")
        void success() throws Exception {
            var logResult = new IConversationService.ConversationLogResult("log content", "text/plain");
            when(conversationService.readConversationLog("conv-1", "text", null))
                    .thenReturn(logResult);

            Response response = restAgentEngine.readConversationLog("conv-1", "text", null);

            assertEquals(200, response.getStatus());
            assertEquals("log content", response.getEntity());
        }

        @Test
        @DisplayName("should throw ISE for store exceptions")
        void storeException() throws Exception {
            when(conversationService.readConversationLog(anyString(), any(), any()))
                    .thenThrow(new ResourceStoreException("DB error"));

            assertThrows(InternalServerErrorException.class,
                    () -> restAgentEngine.readConversationLog("conv-1", "text", null));
        }

        @Test
        @DisplayName("should propagate ResourceNotFoundException")
        void notFound() throws Exception {
            when(conversationService.readConversationLog(anyString(), any(), any()))
                    .thenThrow(new ResourceNotFoundException("Not found"));

            assertThrows(ResourceNotFoundException.class,
                    () -> restAgentEngine.readConversationLog("conv-1", "text", null));
        }
    }

    @Nested
    @DisplayName("isUndoAvailable / isRedoAvailable happy paths")
    class UndoRedoHappyPaths {

        @Test
        @DisplayName("isUndoAvailable returns true when available")
        void undoAvailable() throws Exception {
            when(conversationService.isUndoAvailable("conv-1")).thenReturn(true);

            assertTrue(restAgentEngine.isUndoAvailable("conv-1"));
        }

        @Test
        @DisplayName("isUndoAvailable returns false when not available")
        void undoNotAvailable() throws Exception {
            when(conversationService.isUndoAvailable("conv-1")).thenReturn(false);

            assertFalse(restAgentEngine.isUndoAvailable("conv-1"));
        }

        @Test
        @DisplayName("isRedoAvailable returns true when available")
        void redoAvailable() throws Exception {
            when(conversationService.isRedoAvailable("conv-1")).thenReturn(true);

            assertTrue(restAgentEngine.isRedoAvailable("conv-1"));
        }

        @Test
        @DisplayName("isRedoAvailable returns false when not available")
        void redoNotAvailable() throws Exception {
            when(conversationService.isRedoAvailable("conv-1")).thenReturn(false);

            assertFalse(restAgentEngine.isRedoAvailable("conv-1"));
        }

        @Test
        @DisplayName("isUndoAvailable propagates ResourceNotFoundException")
        void undoNotFoundPropagated() throws Exception {
            when(conversationService.isUndoAvailable("conv-1"))
                    .thenThrow(new ResourceNotFoundException("not found"));

            assertThrows(ResourceNotFoundException.class,
                    () -> restAgentEngine.isUndoAvailable("conv-1"));
        }

        @Test
        @DisplayName("isRedoAvailable propagates ResourceNotFoundException")
        void redoNotFoundPropagated() throws Exception {
            when(conversationService.isRedoAvailable("conv-1"))
                    .thenThrow(new ResourceNotFoundException("not found"));

            assertThrows(ResourceNotFoundException.class,
                    () -> restAgentEngine.isRedoAvailable("conv-1"));
        }

        @Test
        @DisplayName("undo propagates ResourceNotFoundException")
        void undoResourceNotFound() throws Exception {
            when(conversationService.undo("conv-1"))
                    .thenThrow(new ResourceNotFoundException("not found"));

            assertThrows(ResourceNotFoundException.class,
                    () -> restAgentEngine.undo("conv-1"));
        }

        @Test
        @DisplayName("redo propagates ResourceNotFoundException")
        void redoResourceNotFound() throws Exception {
            when(conversationService.redo("conv-1"))
                    .thenThrow(new ResourceNotFoundException("not found"));

            assertThrows(ResourceNotFoundException.class,
                    () -> restAgentEngine.redo("conv-1"));
        }

        @Test
        @DisplayName("undo throws ISE for store error")
        void undoStoreError() throws Exception {
            when(conversationService.undo("conv-1"))
                    .thenThrow(new ResourceStoreException("DB error"));

            assertThrows(InternalServerErrorException.class,
                    () -> restAgentEngine.undo("conv-1"));
        }

        @Test
        @DisplayName("redo throws ISE for store error")
        void redoStoreError() throws Exception {
            when(conversationService.redo("conv-1"))
                    .thenThrow(new ResourceStoreException("DB error"));

            assertThrows(InternalServerErrorException.class,
                    () -> restAgentEngine.redo("conv-1"));
        }
    }

    @Nested
    @DisplayName("OwnershipValidation")
    class OwnershipValidation {

        @Test
        @DisplayName("should pass resolved userId to startConversation")
        void startConversation_resolvesUserId() throws Exception {
            when(ownershipValidator.validateAndResolveUserId(identity, "user-1"))
                    .thenReturn("admin-resolved");
            var result = new IConversationService.ConversationResult("conv-1", URI.create("/conversations/conv-1"));
            when(conversationService.startConversation(any(), anyString(), eq("admin-resolved"), any()))
                    .thenReturn(result);

            Response response = restAgentEngine.startConversation("agent-1",
                    Deployment.Environment.production, "user-1");

            assertEquals(201, response.getStatus());
            verify(conversationService).startConversation(
                    Deployment.Environment.production, "agent-1", "admin-resolved", Map.of());
        }

        @Test
        @DisplayName("should throw ForbiddenException when caller tries to impersonate")
        void startConversation_rejectsImpersonation() {
            when(ownershipValidator.validateAndResolveUserId(identity, "other-user"))
                    .thenThrow(new ForbiddenException("Access denied"));

            assertThrows(ForbiddenException.class,
                    () -> restAgentEngine.startConversation("agent-1",
                            Deployment.Environment.production, "other-user"));
        }

        @Test
        @DisplayName("should throw ForbiddenException when caller does not own conversation (read)")
        void readConversation_rejectsNonOwner() throws Exception {
            var descriptor = mock(ConversationDescriptor.class);
            when(descriptor.getUserId()).thenReturn("other-user");
            doReturn(descriptor).when(descriptorStore).readDescriptor("conv-1", 0);
            doThrow(new ForbiddenException("Access denied"))
                    .when(ownershipValidator).requireOwnerOrAdminStrict(identity, "other-user", "conversation");

            assertThrows(ForbiddenException.class,
                    () -> restAgentEngine.readConversation("conv-1", false, false, List.of()));
        }

        @Test
        @DisplayName("should throw ForbiddenException when caller does not own conversation (end)")
        void endConversation_rejectsNonOwner() throws Exception {
            var descriptor = mock(ConversationDescriptor.class);
            when(descriptor.getUserId()).thenReturn("other-user");
            doReturn(descriptor).when(descriptorStore).readDescriptor("conv-1", 0);
            doThrow(new ForbiddenException("Access denied"))
                    .when(ownershipValidator).requireOwnerOrAdminStrict(identity, "other-user", "conversation");

            assertThrows(ForbiddenException.class,
                    () -> restAgentEngine.endConversation("conv-1"));
        }

        @Test
        @DisplayName("a conversation with no descriptor at all is a 404 for a non-admin — not a pass-through")
        void descriptorMissing_notFoundForNonAdmin() throws Exception {
            // Regression (C1): a missing descriptor used to skip the ownership check,
            // so any caller could read a soft-deleted or ownerless conversation.
            doThrow(new ResourceNotFoundException("gone")).when(descriptorStore).readDescriptor("conv-1", 0);
            doThrow(new ResourceNotFoundException("gone")).when(descriptorStore).readDescriptorWithHistory("conv-1", 0);

            assertThrows(NotFoundException.class,
                    () -> restAgentEngine.readConversation("conv-1", false, false, List.of()));
            verify(conversationService, never()).readConversation(anyString(), any(), any(), any());
        }

        @Test
        @DisplayName("a soft-deleted conversation is still checked against its archived owner")
        void softDeleted_checkedAgainstArchivedOwner() throws Exception {
            var archived = new ConversationDescriptor();
            archived.setUserId("other-user");
            doThrow(new ResourceNotFoundException("archived")).when(descriptorStore).readDescriptor("conv-1", 0);
            doReturn(archived).when(descriptorStore).readDescriptorWithHistory("conv-1", 0);
            doThrow(new ForbiddenException("Access denied"))
                    .when(ownershipValidator).requireOwnerOrAdminStrict(identity, "other-user", "conversation");

            assertThrows(ForbiddenException.class,
                    () -> restAgentEngine.readConversation("conv-1", false, false, List.of()));
            verify(conversationService, never()).readConversation(anyString(), any(), any(), any());
        }
    }

    @Nested
    @DisplayName("resetState")
    class ResetState {

        @Test
        @DisplayName("M-E5: an unknown conversation is a 404, not a 500 from a null dereference")
        void unknownConversationIsNotFound() throws Exception {
            // The memory store answers null for an unknown id (the setUp mock's default).
            assertThrows(NotFoundException.class, () -> restAgentEngine.resetState("conv-missing", "READY"));
            verify(conversationService, never()).resetConversationState(anyString(), any(), any());
        }

        @Test
        @DisplayName("a state that changed between the read and the reset answers 409 and is not overwritten")
        void stateChangedMeanwhileIsAConflict() throws Exception {
            var memoryStore = mock(IConversationMemoryStore.class);
            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.ERROR);
            when(memoryStore.loadConversationMemorySnapshot("conv-1")).thenReturn(snapshot);
            when(conversationService.resetConversationState("conv-1", ConversationState.ERROR, ConversationState.READY)).thenReturn(false);
            var engine = new RestAgentEngine(conversationService, memoryStore, identity, ownershipValidator,
                    new ConversationAccessGuard(identity, ownershipValidator, descriptorStore), mock(ResourceAccessGuard.class),
                    new HitlAccessGuard(identity, ownershipValidator, descriptorStore, conversationService, mock(IGroupConversationService.class)),
                    mock(IHitlToolJournalStore.class), mock(AgentDisplayNameResolver.class), 30);

            assertEquals(409, engine.resetState("conv-1", "READY").getStatus());
            verify(conversationService).resetConversationState("conv-1", ConversationState.ERROR, ConversationState.READY);
        }
    }
}
