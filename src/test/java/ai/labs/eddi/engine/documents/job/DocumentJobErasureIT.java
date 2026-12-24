/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.datastore.mongo.MongoDocumentJobStore;
import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.datastore.postgres.PostgresDocumentJobStore;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.engine.attachments.AttachmentRootDeleted;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.documents.index.DocumentIndexDirectory;
import ai.labs.eddi.engine.documents.index.DocumentIndexDirectory.Index;
import ai.labs.eddi.engine.documents.index.DocumentIndexLifecycleListener;
import ai.labs.eddi.engine.documents.index.DocumentIndexing;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.modules.rag.RagIngestionService;
import ai.labs.eddi.modules.rag.RagIngestionService.DeleteOutcome;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * GDPR erasure, root deletion and processing restriction of document jobs, on
 * MongoDB and PostgreSQL (Testcontainers, the containers shared by
 * {@link MongoTestBase} and {@link PostgresTestBase}): what the erasure test
 * matrix of the documents plan asks of the {@code documentJobs} participant.
 */
@DisplayName("document job erasure")
class DocumentJobErasureIT extends MongoTestBase {

    static Stream<Arguments> stores() {
        Supplier<IDocumentJobStore> mongo = () -> new MongoDocumentJobStore(getDatabase());
        Supplier<IDocumentJobStore> postgres = () -> new PostgresDocumentJobStore(PostgresTestBase.createDataSourceInstance());
        return Stream.of(Arguments.of("mongo", mongo), Arguments.of("postgres", postgres));
    }

    static String fresh(String prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
    }

    static DocumentJob queued(IDocumentJobStore store, String root, ActingAs actingAs, String requestedBy) {
        return store.create(DocumentJob.queued(OwnerScope.CONVERSATION, fresh("conv-"), root, List.of(Stage.OUTLINE, Stage.STRUCTURE), "cfg",
                actingAs, requestedBy, Instant.now()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    @DisplayName("erasing a user with queued and running jobs cancels them first, then leaves zero rows")
    void erasureLeavesNoRows(String name, Supplier<IDocumentJobStore> factory) {
        IDocumentJobStore store = factory.get();
        DocumentJobGdprParticipant participant = new DocumentJobGdprParticipant(store);
        String user = fresh("user-");
        ActingAs self = new ActingAs(user, List.of("team:research"), "tenant-1");
        DocumentJob queued = queued(store, fresh("root-"), self, user);
        DocumentJob running = queued(store, fresh("root-"), self, user);
        DocumentJob claimed = store.claim(running.id(), "node-a/boot", Instant.now()).orElseThrow();
        DocumentJob finished = queued(store, fresh("root-"), self, user);
        DocumentJob finishedClaim = store.claim(finished.id(), "node-a/boot", Instant.now()).orElseThrow();
        store.finish(finished.id(), "node-a/boot", finishedClaim.claims(), State.READY, Progress.NONE, null);
        DocumentJob onBehalf = queued(store, fresh("root-"), new ActingAs(fresh("admin-"), List.of(), null), user);
        DocumentJob stranger = queued(store, fresh("root-"), new ActingAs(fresh("user-"), List.of(), null), null);

        Object exported = participant.export(user);
        assertTrue(exported instanceof Map<?, ?> section && ((List<?>) section.get("jobs")).size() == 4, name + ": " + exported);
        assertFalse(String.valueOf(exported).contains(queued.rootRef()), "the export carries no storage reference");

        assertEquals(3, participant.stopInFlightWork(user), name);
        assertEquals(State.CANCELLED, store.read(queued.id()).orElseThrow().state());
        assertEquals(State.CANCELLED, store.read(onBehalf.id()).orElseThrow().state());
        assertFalse(store.heartbeat(running.id(), "node-a/boot", claimed.claims(), Progress.NONE, Instant.now()),
                "the running job's runner is stopped at its next write");
        assertTrue(store.claim(queued.id(), "node-b/boot", Instant.now()).isEmpty(), "a cancelled job is never claimed");

        assertEquals(4L, participant.erase(user), name);
        assertTrue(store.findByUser(user, 100).isEmpty(), name + ": zero job rows for the user");
        assertEquals(0, store.countForUser(user, State.QUEUED));
        assertFalse(store.finish(running.id(), "node-a/boot", claimed.claims(), State.READY, Progress.NONE, null),
                "nothing is written after the erasure");
        assertTrue(store.findByUser(user, 100).isEmpty());
        assertEquals(State.QUEUED, store.read(stranger.id()).orElseThrow().state(), "another user's job is untouched");
        assertNull(participant.export(user));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    @DisplayName("deleting a root removes its jobs, running ones included, once its index chunks are gone")
    void rootDeletionRemovesJobs(String name, Supplier<IDocumentJobStore> factory) {
        IDocumentJobStore store = factory.get();
        String root = fresh("root-");
        DocumentJob running = queued(store, root, new ActingAs(fresh("user-"), List.of(), null), null);
        DocumentJob claimed = store.claim(running.id(), "node-a/boot", Instant.now()).orElseThrow();
        queued(store, root, new ActingAs(fresh("user-"), List.of(), null), null);

        Index index = new Index("65f0aa11bb22cc33dd44ee77", new RagConfiguration());
        DocumentIndexDirectory directory = mock(DocumentIndexDirectory.class);
        when(directory.cached()).thenReturn(List.of(index));
        RagIngestionService ingestion = mock(RagIngestionService.class);
        when(ingestion.deleteByDocumentId(index.id(), index.config(), root)).thenReturn(DeleteOutcome.BUSY);
        // Retries are dropped, as when the node stops.
        DocumentIndexLifecycleListener chunks = new DocumentIndexLifecycleListener(directory, ingestion, store, mock(DocumentIndexing.class),
                retry -> {
                }, Duration.ZERO);

        AttachmentRootDeleted event = new AttachmentRootDeleted(root, OwnerScope.CONVERSATION, running.ownerKey(), null);
        new DocumentJobLifecycleListener(store).onRootDeleted(event);
        chunks.onRootDeleted(event);
        assertEquals(List.of(State.CANCELLED, State.CANCELLED), store.findByRoot(root, 10).stream().map(DocumentJob::state).toList(), name);

        when(ingestion.deleteByDocumentId(index.id(), index.config(), root)).thenReturn(DeleteOutcome.DELETED);
        assertTrue(chunks.deletedRootCleanup().test(root), "the sweep");
        assertTrue(store.findByRoot(root, 10).isEmpty(), name);
        assertFalse(store.heartbeat(running.id(), "node-a/boot", claimed.claims(), Progress.NONE, Instant.now()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    @DisplayName("a restricted user's running job refuses its next write and is cancelled")
    @SuppressWarnings("unchecked")
    void restrictionCancelsAtTheNextWrite(String name, Supplier<IDocumentJobStore> factory) throws Exception {
        IDocumentJobStore store = factory.get();
        String user = fresh("user-");
        DocumentJob job = queued(store, fresh("root-"), new ActingAs(user, List.of(), null), user);
        DocumentJob claimed = store.claim(job.id(), "node-a/boot", Instant.now()).orElseThrow();

        IAttachmentStore attachments = mock(IAttachmentStore.class);
        when(attachments.rootOf(anyString(), anyString())).thenAnswer(call -> call.getArgument(0));
        Instance<IAttachmentStore> instance = mock(Instance.class);
        when(instance.get()).thenReturn(attachments);
        GdprComplianceService gdpr = mock(GdprComplianceService.class);
        DocumentJobService service = new DocumentJobService(store, instance, gdpr, DocumentJobLimits::defaults,
                new DocumentJobMetrics(new SimpleMeterRegistry()), null, Clock.systemUTC());

        assertTrue(service.heartbeat(claimed, "node-a/boot", new Progress(1, List.of(), 50, 100, 0.0)), name);
        when(gdpr.isProcessingRestricted(user)).thenReturn(true);
        assertFalse(service.heartbeat(claimed, "node-a/boot", new Progress(2, List.of(), 100, 100, 0.0)), name);
        DocumentJob read = store.read(job.id()).orElseThrow();
        assertEquals(State.CANCELLED, read.state());
        assertEquals(DocumentJob.REASON_PROCESSING_RESTRICTED, read.reason());
        assertEquals(50, read.progress().pagesDone(), "the refused write recorded nothing");
    }
}
