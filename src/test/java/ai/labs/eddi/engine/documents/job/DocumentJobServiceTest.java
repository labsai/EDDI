/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentNotFoundException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.documents.job.DocumentJobService.Refusal;
import ai.labs.eddi.engine.documents.job.DocumentJobService.Request;
import ai.labs.eddi.engine.documents.job.DocumentJobService.RequestResult;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.engine.gdpr.ProcessingRestrictionUnavailableException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("DocumentJobService")
class DocumentJobServiceTest {

    static final String CONVERSATION = "65a1b2c3d4e5f6a7b8c9d0e1";
    static final String ROOT = "65a1b2c3d4e5f6a7b8c9d0e2";
    static final String USER = "user-1";
    static final Instant NOW = Instant.parse("2026-12-04T10:00:00Z");

    InMemoryDocumentJobStore store;
    IAttachmentStore attachments;
    GdprComplianceService gdpr;
    SimpleMeterRegistry registry;
    DocumentJobSweeperSchedule schedule;
    DocumentJobLimits limits;
    DocumentJobService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        store = new InMemoryDocumentJobStore();
        attachments = mock(IAttachmentStore.class);
        when(attachments.rootOf(anyString(), anyString())).thenAnswer(call -> call.getArgument(0));
        gdpr = mock(GdprComplianceService.class);
        registry = new SimpleMeterRegistry();
        schedule = mock(DocumentJobSweeperSchedule.class);
        limits = DocumentJobLimits.defaults();
        Instance<IAttachmentStore> instance = mock(Instance.class);
        when(instance.get()).thenReturn(attachments);
        service = new DocumentJobService(store, instance, gdpr, () -> limits, new DocumentJobMetrics(registry), schedule,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    static Request request(String root, String user) {
        return new Request(OwnerScope.CONVERSATION, CONVERSATION, root, List.of(Stage.OUTLINE, Stage.STRUCTURE), "cfg",
                new ActingAs(user, List.of("team:a"), "t1"), user);
    }

    double refused(Refusal reason) {
        var counter = registry.find("eddi.document.job.refused").tag("reason", reason.name().toLowerCase()).counter();
        return counter == null ? 0.0 : counter.count();
    }

    static Stream<Arguments> ends() {
        String outage = DocumentJob.outageReason(3, "the embedding provider of the document index could not be reached");
        Duration coolDown = DocumentJobService.FIRST_COOL_DOWN;
        return Stream.of(Arguments.of(State.FAILED, outage, coolDown, true), Arguments.of(State.FAILED, outage, coolDown.minusSeconds(1), false),
                Arguments.of(State.FAILED, DocumentJob.timeReason(120, true, Stage.STRUCTURE), coolDown, true),
                Arguments.of(State.FAILED, DocumentJob.timeReason(120, true, Stage.STRUCTURE), coolDown.minusSeconds(1), false),
                Arguments.of(State.FAILED, DocumentJob.timeReason(120, false, Stage.STRUCTURE), coolDown, false),
                Arguments.of(State.FAILED, "The index stage failed.", coolDown, false),
                Arguments.of(State.FAILED, "Its document index does not exist.", coolDown, false),
                Arguments.of(State.FAILED, "It was stopped after 3 attempts (eddi.documents.processing.max-attempts): each time, its spend.",
                        coolDown, false),
                Arguments.of(State.FAILED, DocumentJob.REASON_ATTEMPTS_EXHAUSTED, coolDown, true),
                Arguments.of(State.FAILED, DocumentJob.REASON_ATTEMPTS_EXHAUSTED, coolDown.minusSeconds(1), false),
                Arguments.of(State.CANCELLED, DocumentJob.REASON_PROCESSING_RESTRICTED, coolDown, false),
                Arguments.of(State.CANCELLED, DocumentJob.REASON_CANCELLED, coolDown, false),
                Arguments.of(State.CANCELLED, DocumentJob.REASON_ROOT_DELETED, coolDown, false),
                Arguments.of(State.READY, null, coolDown, false), Arguments.of(State.QUEUED, null, coolDown, false));
    }

    @ParameterizedTest
    @MethodSource("ends")
    @DisplayName("a tool may ask again only for a job that an outage ended, its time limit after it got further, or whose runs stopped "
            + "reporting, after the cool-down")
    void mayRunAgain(State state, String reason, Duration ago, boolean expected) {
        DocumentJob job = service.request(request(ROOT, USER)).job();
        var ended = new DocumentJob(job.id(), job.ownerScope(), job.ownerKey(), job.rootRef(), job.stages(), job.configHash(), state,
                job.actingAs(), job.requestedBy(), null, NOW.minus(ago), 3, 3, job.progress(), reason, NOW, NOW.minus(ago));
        assertEquals(expected, service.mayRunAgain(ended));
    }

    @Test
    @DisplayName("the cool-down runs from the later of the last heartbeat and the write of the end, which an outage can delay")
    void coolDownFromTheLaterTime() {
        DocumentJob job = service.request(request(ROOT, USER)).job();
        String outage = DocumentJob.outageReason(3, "the document store could not be reached");
        var writtenLate = new DocumentJob(job.id(), job.ownerScope(), job.ownerKey(), job.rootRef(), job.stages(), job.configHash(), State.FAILED,
                job.actingAs(), job.requestedBy(), null, NOW.minus(Duration.ofMinutes(40)), 3, 3, job.progress(), outage, NOW,
                NOW.minus(Duration.ofMinutes(1)));
        assertFalse(service.mayRunAgain(writtenLate));
        var longAgo = new DocumentJob(job.id(), job.ownerScope(), job.ownerKey(), job.rootRef(), job.stages(), job.configHash(), State.FAILED,
                job.actingAs(), job.requestedBy(), null, NOW.minus(Duration.ofMinutes(1)), 3, 3, job.progress(), outage, NOW,
                NOW.minus(Duration.ofMinutes(40)));
        assertFalse(service.mayRunAgain(longAgo), "a later heartbeat counts too");
    }

    @Test
    @DisplayName("a tool's request puts back only the end it judged, not one the job met after it was run again")
    void asksOnlyForTheEndItJudged() {
        DocumentJob job = service.request(request(ROOT, USER)).job();
        DocumentJob claimed = store.claim(job.id(), "node-a", NOW).orElseThrow();
        store.finish(job.id(), "node-a", claimed.claims(), State.FAILED, Progress.NONE,
                DocumentJob.outageReason(3, "the document store could not be reached"));
        DocumentJob judged = store.read(job.id()).orElseThrow();
        // Another request runs it again, and that run ends for good.
        service.request(request(ROOT, USER));
        claimed = store.claim(job.id(), "node-a", NOW).orElseThrow();
        store.finish(job.id(), "node-a", claimed.claims(), State.FAILED, Progress.NONE, "The index stage failed.");

        Request plain = request(ROOT, USER);
        var result = service.request(new Request(plain.ownerScope(), plain.ownerKey(), plain.rootRef(), plain.stages(), plain.configHash(),
                plain.actingAs(), plain.requestedBy(), judged));

        assertEquals(State.FAILED, result.job().state());
        assertEquals(State.FAILED, store.read(job.id()).orElseThrow().state());
        assertEquals(State.QUEUED, service.request(plain).job().state(), "an explicit request still runs it");
    }

    @Test
    @DisplayName("a tool that judged the end of the staleness rule does not run a job whose runner has corrected that end since")
    void correctedEndIsNotTheOneJudged() {
        DocumentJob job = service.request(request(ROOT, USER)).job();
        DocumentJob claimed = store.claim(job.id(), "node-a", NOW.minus(Duration.ofDays(1))).orElseThrow();
        store.failStale(NOW, 1);
        DocumentJob stale = store.read(job.id()).orElseThrow();
        assertTrue(store.finish(job.id(), "node-a", claimed.claims(), State.FAILED, Progress.NONE, "Its file is damaged."));

        Request plain = request(ROOT, USER);
        var result = service.request(new Request(plain.ownerScope(), plain.ownerKey(), plain.rootRef(), plain.stages(), plain.configHash(),
                plain.actingAs(), plain.requestedBy(), stale));

        assertEquals("Its file is damaged.", result.job().reason());
        assertEquals(State.FAILED, store.read(job.id()).orElseThrow().state());
    }

    @Test
    @DisplayName("a job whose runs stopped reporting is run again twice at most, however long it waits: it may be what kills its node")
    void staleJobIsBounded() {
        DocumentJob job = service.request(request(ROOT, USER)).job();
        Instant longAgo = NOW.minus(Duration.ofDays(30));
        Request plain = request(ROOT, USER);
        int claims = 0;
        for (int requests = 0; requests < 10; requests++) {
            DocumentJob last = store.read(job.id()).orElseThrow();
            if (last.state() == State.FAILED) {
                last = new DocumentJob(last.id(), last.ownerScope(), last.ownerKey(), last.rootRef(), last.stages(), last.configHash(),
                        last.state(), last.actingAs(), last.requestedBy(), last.claimedBy(), longAgo, last.attempts(), last.claims(),
                        last.reopens(), last.progress(), last.reason(), last.createdAt(), longAgo);
                store.put(last);
                if (!service.mayRunAgain(last)) {
                    assertEquals("", DocumentJobService.whenRunAgain(last), "nor is it promised");
                    continue;
                }
                assertTrue(DocumentJobService.whenRunAgain(last).contains("tries again"));
                service.request(new Request(plain.ownerScope(), plain.ownerKey(), plain.rootRef(), plain.stages(), plain.configHash(),
                        plain.actingAs(), plain.requestedBy(), last));
            }
            for (int attempt = 0; attempt < limits.maxAttempts(); attempt++) {
                store.claim(job.id(), "node-a", longAgo).orElseThrow();
                claims++;
                store.failStale(NOW, limits.maxAttempts());
                store.requeueStale(NOW, limits.maxAttempts());
            }
        }
        assertEquals(limits.maxAttempts() * (1 + DocumentJobService.MAX_STALE_REOPENS), claims);
        assertEquals(DocumentJob.REASON_ATTEMPTS_EXHAUSTED, store.read(job.id()).orElseThrow().reason());
    }

    static Stream<Arguments> coolDowns() {
        String outage = DocumentJob.outageReason(3, "the vector store of the document index could not be reached");
        String time = DocumentJob.timeReason(120, true, Stage.STRUCTURE);
        return Stream.of(Arguments.of(outage, 0, 15, "15 minutes"), Arguments.of(outage, 1, 30, "30 minutes"), Arguments.of(outage, 2, 60, "an hour"),
                Arguments.of(outage, 5, 480, "8 hours"), Arguments.of(outage, 6, 960, "16 hours"), Arguments.of(outage, 7, 1_440, "a day"),
                Arguments.of(outage, 5_000, 1_440, "a day"), Arguments.of(time, 0, 15, "15 minutes"), Arguments.of(time, 2, 15, "15 minutes"),
                Arguments.of(time, 3, 30, "30 minutes"), Arguments.of(time, 21, 1_440, "a day"));
    }

    @ParameterizedTest
    @MethodSource("coolDowns")
    @DisplayName("the cool-down grows with every time the job was run again, up to a day, and the sentence says how long it is; "
            + "claims that only waited for a limit do not count")
    void coolDownGrows(String reason, int reopens, long minutes, String words) {
        DocumentJob job = service.request(request(ROOT, USER)).job();
        var ended = new DocumentJob(job.id(), job.ownerScope(), job.ownerKey(), job.rootRef(), job.stages(), job.configHash(), State.FAILED,
                job.actingAs(), job.requestedBy(), null, NOW.minus(Duration.ofMinutes(minutes)), 3, 900, reopens, job.progress(), reason, NOW,
                NOW.minus(Duration.ofMinutes(minutes)));
        assertEquals(Duration.ofMinutes(minutes), DocumentJobService.coolDown(ended));
        assertTrue(service.mayRunAgain(ended));
        assertTrue(DocumentJobService.whenRunAgain(ended).contains(" " + words + " or more"), DocumentJobService.whenRunAgain(ended));
        var sooner = new DocumentJob(job.id(), job.ownerScope(), job.ownerKey(), job.rootRef(), job.stages(), job.configHash(), State.FAILED,
                job.actingAs(), job.requestedBy(), null, NOW.minus(Duration.ofMinutes(minutes)).plusSeconds(1), 3, 900, reopens, job.progress(),
                reason, NOW, NOW.minus(Duration.ofMinutes(minutes)).plusSeconds(1));
        assertFalse(service.mayRunAgain(sooner));
    }

    @Test
    @DisplayName("the time limit is written in words that fit its number")
    void minutesInWords() {
        assertTrue(DocumentJob.timeReason(1, true, Stage.STRUCTURE).contains(" (1 minute, "));
        assertTrue(DocumentJob.timeReason(120, true, Stage.STRUCTURE).contains(" (120 minutes, "));
    }

    @Test
    @DisplayName("nothing promises that a job is run again which is not")
    void finalJobPromisesNothing() {
        DocumentJob job = service.request(request(ROOT, USER)).job();
        for (String reason : List.of(DocumentJob.timeReason(120, false, Stage.STRUCTURE), "The index stage failed.")) {
            var ended = new DocumentJob(job.id(), job.ownerScope(), job.ownerKey(), job.rootRef(), job.stages(), job.configHash(), State.FAILED,
                    job.actingAs(), job.requestedBy(), null, NOW, 3, 3, job.progress(), reason, NOW, NOW);
            assertEquals("", DocumentJobService.whenRunAgain(ended));
        }
    }

    @Test
    @DisplayName("cancelFor acts on the QUEUED row it evaluated: a cancel and reopen for another actor in between is left running")
    void cancelForDoesNotCancelASuccessor() {
        DocumentJob snapshot = service.request(request(ROOT, USER)).job();
        assertTrue(store.cancel(snapshot.id(), "by the owner"));
        DocumentJob successor = store.reopen(snapshot.id(), new ActingAs("user-2", List.of(), null), "user-2", NOW.plusSeconds(5)).orElseThrow();

        assertFalse(service.cancelFor(snapshot, DocumentJobService.Allowance.RESTRICTED));

        assertEquals(State.QUEUED, store.read(successor.id()).orElseThrow().state());
        assertTrue(service.cancelFor(store.read(successor.id()).orElseThrow(), DocumentJobService.Allowance.RESTRICTED));
        assertEquals(DocumentJob.REASON_PROCESSING_RESTRICTED, store.read(successor.id()).orElseThrow().reason());
    }
    @Nested
    @DisplayName("request")
    class Requests {

        @Test
        @DisplayName("queues a job acting as the owner snapshot, and returns the same job for the same work")
        void queuesOnce() {
            RequestResult first = service.request(request(ROOT, USER));
            assertTrue(first.accepted());
            assertNull(first.refusal());
            DocumentJob job = first.job();
            assertEquals(State.QUEUED, job.state());
            assertEquals(new ActingAs(USER, List.of("team:a"), "t1"), job.actingAs());
            assertEquals(NOW, job.createdAt());
            assertEquals(job.id(), service.request(request(ROOT, USER)).job().id());
            verify(schedule, atLeastOnce()).ensureThrottled();
        }

        @Test
        @DisplayName("a newly queued or re-opened job nudges the runner; an existing or refused one does not")
        @SuppressWarnings("unchecked")
        void nudgesTheRunner() {
            Event<DocumentJobRequested> event = mock(Event.class);
            Instance<IAttachmentStore> instance = mock(Instance.class);
            when(instance.get()).thenReturn(attachments);
            DocumentJobService nudging = new DocumentJobService(store, instance, gdpr, () -> limits, new DocumentJobMetrics(registry), schedule,
                    Clock.fixed(NOW, ZoneOffset.UTC), event);

            DocumentJob job = nudging.request(request(ROOT, USER)).job();
            nudging.request(request(ROOT, USER));
            nudging.cancel(job.id());
            nudging.request(request(ROOT, USER));
            nudging.request(null);

            verify(event, times(2)).fire(new DocumentJobRequested(job.id()));
        }

        @Test
        @DisplayName("a malformed request is refused")
        void invalid() {
            assertEquals(Refusal.INVALID, service.request(null).refusal());
            assertEquals(Refusal.INVALID,
                    service.request(new Request(OwnerScope.CONVERSATION, CONVERSATION, ROOT, List.of(), "cfg", ActingAs.NOBODY, null)).refusal());
            assertEquals(Refusal.INVALID,
                    service.request(new Request(OwnerScope.CONVERSATION, " ", ROOT, List.of(Stage.OUTLINE), "cfg", ActingAs.NOBODY, null))
                            .refusal());
            assertEquals(Refusal.INVALID,
                    service.request(new Request(OwnerScope.CONVERSATION, CONVERSATION, ROOT, List.of(Stage.OUTLINE), "x".repeat(129),
                            ActingAs.NOBODY, null)).refusal());
            assertEquals(Refusal.INVALID, service.request(
                    new Request(OwnerScope.CONVERSATION, CONVERSATION, "r".repeat(256), List.of(Stage.OUTLINE), "cfg", ActingAs.NOBODY, null))
                    .refusal());
            assertEquals(5.0, refused(Refusal.INVALID));
            assertEquals(0, store.count(State.QUEUED));
        }

        @Test
        @DisplayName("a restricted user's request is refused and stores nothing")
        void restricted() {
            when(gdpr.isProcessingRestricted(USER)).thenReturn(true);
            RequestResult result = service.request(request(ROOT, USER));
            assertEquals(Refusal.PROCESSING_RESTRICTED, result.refusal());
            assertTrue(result.message().contains("Art. 18"));
            assertTrue(service.processingRestricted(USER));
            assertEquals(0, store.count(State.QUEUED));
            assertEquals(1.0, refused(Refusal.PROCESSING_RESTRICTED));
        }

        @Test
        @DisplayName("an unreadable restriction flag refuses (fail closed)")
        void restrictionUnavailable() {
            when(gdpr.isProcessingRestricted(USER)).thenThrow(new ProcessingRestrictionUnavailableException("down", null));
            assertEquals(Refusal.UNAVAILABLE, service.request(request(ROOT, USER)).refusal());
            assertEquals(0, store.count(State.QUEUED));
        }

        @Test
        @DisplayName("a missing root, or a derived blob, is refused")
        void rootMissing() throws Exception {
            when(attachments.rootOf(ROOT, CONVERSATION)).thenThrow(new AttachmentNotFoundException("gone"));
            assertEquals(Refusal.ROOT_NOT_FOUND, service.request(request(ROOT, USER)).refusal());
            String derived = "65a1b2c3d4e5f6a7b8c9d0e3";
            when(attachments.rootOf(derived, CONVERSATION)).thenReturn("65a1b2c3d4e5f6a7b8c9d0e4");
            assertEquals(Refusal.ROOT_NOT_FOUND, service.request(request(derived, USER)).refusal());
            when(attachments.rootOf("65a1b2c3d4e5f6a7b8c9d0e5", CONVERSATION)).thenThrow(new AttachmentStoreException("db down"));
            assertEquals(Refusal.UNAVAILABLE, service.request(request("65a1b2c3d4e5f6a7b8c9d0e5", USER)).refusal());
            assertEquals(0, store.count(State.QUEUED));
        }

        @Test
        @DisplayName("a library root is looked up by its owner key; a removed one is refused")
        void libraryRoot() {
            String tenant = "space-tenant-1";
            Request library = new Request(OwnerScope.USER, tenant, ROOT, List.of(Stage.OUTLINE), "cfg", new ActingAs(USER, List.of(), null), USER);
            when(attachments.getLibraryEntry(tenant, ROOT)).thenReturn(Optional.of(entry(null)));
            assertTrue(service.request(library).accepted());
            Request other = new Request(OwnerScope.USER, tenant, "65a1b2c3d4e5f6a7b8c9d0e6", List.of(Stage.OUTLINE), "cfg", ActingAs.NOBODY,
                    null);
            when(attachments.getLibraryEntry(tenant, "65a1b2c3d4e5f6a7b8c9d0e6")).thenReturn(Optional.of(entry(NOW)));
            assertEquals(Refusal.ROOT_NOT_FOUND, service.request(other).refusal());
        }

        @Test
        @DisplayName("a full user queue and a full deployment queue refuse, naming the limit")
        void queueLimits() {
            limits = new DocumentJobLimits(2, 1, 2, 2, 3, 3, Duration.ofMinutes(5));
            assertTrue(service.request(request("65a1b2c3d4e5f6a7b8c9d001", USER)).accepted());
            assertTrue(service.request(request("65a1b2c3d4e5f6a7b8c9d002", USER)).accepted());
            RequestResult perUser = service.request(request("65a1b2c3d4e5f6a7b8c9d003", USER));
            assertEquals(Refusal.QUEUED_PER_USER, perUser.refusal());
            assertTrue(perUser.message().contains("eddi.documents.processing.max-queued-per-user"), perUser.message());
            assertTrue(service.request(request("65a1b2c3d4e5f6a7b8c9d004", "user-2")).accepted());
            RequestResult deployment = service.request(request("65a1b2c3d4e5f6a7b8c9d005", "user-3"));
            assertEquals(Refusal.QUEUED_DEPLOYMENT, deployment.refusal());
            assertTrue(deployment.message().contains("eddi.documents.processing.max-queued"), deployment.message());
            assertEquals(1.0, refused(Refusal.QUEUED_PER_USER));
            assertEquals(1.0, refused(Refusal.QUEUED_DEPLOYMENT));
            assertEquals(3, store.count(State.QUEUED));
            // The same work as a queued job is answered with it, full queue or not.
            assertTrue(service.request(request("65a1b2c3d4e5f6a7b8c9d001", USER)).accepted());
        }

        private Request of(String root, String hash, Stage... stages) {
            return new Request(OwnerScope.CONVERSATION, CONVERSATION, root, List.of(stages), hash, new ActingAs(USER, List.of(), null), USER);
        }

        @Test
        @DisplayName("reading and indexing one document take one waiting place; other documents and each summary take their own")
        void oneDocumentOnePlace() {
            limits = new DocumentJobLimits(2, 1, 2, 2, 50, 3, Duration.ofMinutes(5));
            String second = "65a1b2c3d4e5f6a7b8c9d002";
            assertTrue(service.request(of(ROOT, "index", Stage.OUTLINE, Stage.STRUCTURE, Stage.INDEX)).accepted());
            assertTrue(service.request(of(ROOT, "read", Stage.OUTLINE, Stage.STRUCTURE)).accepted());
            assertTrue(service.request(of(second, "index", Stage.OUTLINE, Stage.STRUCTURE, Stage.INDEX)).accepted(),
                    "one document waits, so a second one fits a limit of 2");
            assertTrue(service.request(of(second, "read", Stage.OUTLINE, Stage.STRUCTURE)).accepted(), "it has its place already");
            assertEquals(Refusal.QUEUED_PER_USER,
                    service.request(of("65a1b2c3d4e5f6a7b8c9d003", "read", Stage.OUTLINE, Stage.STRUCTURE)).refusal());
            assertEquals(Refusal.QUEUED_PER_USER, service.request(of(ROOT, "focus", Stage.OUTLINE, Stage.STRUCTURE, Stage.SUMMARY)).refusal());
        }

        @Test
        @DisplayName("a document's summaries do not share its place: one per focus would never end")
        void summariesCountEach() {
            limits = new DocumentJobLimits(2, 1, 2, 2, 50, 3, Duration.ofMinutes(5));
            assertTrue(service.request(of(ROOT, "focus-1", Stage.OUTLINE, Stage.STRUCTURE, Stage.SUMMARY)).accepted());
            assertTrue(service.request(of(ROOT, "focus-2", Stage.OUTLINE, Stage.STRUCTURE, Stage.SUMMARY)).accepted());
            assertEquals(Refusal.QUEUED_PER_USER, service.request(of(ROOT, "focus-3", Stage.OUTLINE, Stage.STRUCTURE, Stage.SUMMARY)).refusal());
        }

        @Test
        @DisplayName("a queued job waits for the next day once its user's pages of today are used up")
        void waitsForDailyPages() {
            service.runLimits = () -> new DocumentJobRunLimits(5_000, 100, Duration.ofMinutes(5));
            DocumentJob job = service.request(request(ROOT, USER)).job();
            assertFalse(service.waitsForDailyPages(job));
            store.chargePages(USER, LocalDate.ofInstant(NOW, ZoneOffset.UTC), 100, 100);
            assertTrue(service.waitsForDailyPages(job));
            assertFalse(service.waitsForDailyPages(store.claim(job.id(), "node", NOW).orElseThrow()), "a running job does not wait");
        }

        @Test
        @DisplayName("a failed job is re-opened by a fresh request; a finished one is returned as it is")
        void reopen() {
            DocumentJob job = service.request(request(ROOT, USER)).job();
            DocumentJob claimed = store.claim(job.id(), "node", NOW).orElseThrow();
            store.finish(job.id(), "node", claimed.claims(), State.FAILED, Progress.NONE, "broke");
            DocumentJob reopened = service.request(request(ROOT, USER)).job();
            assertEquals(job.id(), reopened.id());
            assertEquals(State.QUEUED, reopened.state());
            assertEquals(0, reopened.attempts());

            DocumentJob again = store.claim(job.id(), "node", NOW).orElseThrow();
            store.finish(job.id(), "node", again.claims(), State.READY, Progress.NONE, null);
            when(gdpr.isProcessingRestricted(USER)).thenReturn(false);
            assertEquals(State.READY, service.request(request(ROOT, USER)).job().state());
        }

        @Test
        @DisplayName("a store failure is a refusal, never an exception")
        void storeDown() {
            IDocumentJobStore broken = mock(IDocumentJobStore.class);
            when(broken.findByKey(any(), any(), any(), any())).thenThrow(new DocumentJobStoreException("down"));
            @SuppressWarnings("unchecked")
            Instance<IAttachmentStore> instance = mock(Instance.class);
            when(instance.get()).thenReturn(attachments);
            DocumentJobService failing = new DocumentJobService(broken, instance, gdpr, () -> limits, new DocumentJobMetrics(registry), null,
                    Clock.fixed(NOW, ZoneOffset.UTC));
            assertEquals(Refusal.UNAVAILABLE, failing.request(request(ROOT, USER)).refusal());
        }
    }

    @Nested
    @DisplayName("guarded writes")
    class GuardedWrites {

        DocumentJob claimed;

        @BeforeEach
        void claim() {
            DocumentJob job = service.request(request(ROOT, USER)).job();
            claimed = store.claim(job.id(), "node", NOW).orElseThrow();
        }

        @Test
        @DisplayName("an allowed heartbeat and finish reach the store")
        void allowed() {
            Progress progress = new Progress(1, List.of(), 50, 100, 0.0);
            assertTrue(service.heartbeat(claimed, "node", progress));
            assertEquals(progress, store.read(claimed.id()).orElseThrow().progress());
            assertTrue(service.finish(claimed, "node", State.READY, progress, null));
            assertEquals(State.READY, store.read(claimed.id()).orElseThrow().state());
        }

        @Test
        @DisplayName("a restricted user's running job is cancelled at its next write")
        void restricted() {
            when(gdpr.isProcessingRestricted(USER)).thenReturn(true);
            assertFalse(service.heartbeat(claimed, "node", Progress.NONE));
            DocumentJob read = store.read(claimed.id()).orElseThrow();
            assertEquals(State.CANCELLED, read.state());
            assertEquals(DocumentJob.REASON_PROCESSING_RESTRICTED, read.reason());
        }

        @Test
        @DisplayName("a running job whose root is gone is cancelled at its next write, finish included")
        void rootGone() throws Exception {
            when(attachments.rootOf(ROOT, CONVERSATION)).thenThrow(new AttachmentNotFoundException("gone"));
            assertFalse(service.finish(claimed, "node", State.READY, Progress.NONE, null));
            DocumentJob read = store.read(claimed.id()).orElseThrow();
            assertEquals(State.CANCELLED, read.state());
            assertEquals(DocumentJob.REASON_ROOT_DELETED, read.reason());
        }

        @Test
        @DisplayName("when the check cannot be made, the write is withheld and the job left running")
        void unknown() {
            when(gdpr.isProcessingRestricted(USER)).thenThrow(new ProcessingRestrictionUnavailableException("down", null));
            assertFalse(service.heartbeat(claimed, "node", Progress.NONE));
            assertEquals(State.RUNNING, store.read(claimed.id()).orElseThrow().state());
        }

        @Test
        @DisplayName("a stalled run cannot cancel the job the sweeper re-queued and another node claimed")
        void staleRunDoesNotCancelTheSuccessor() throws Exception {
            // The first run stalled: the job was re-queued and claimed again.
            store.requeueStale(NOW.plusSeconds(3600), 3);
            DocumentJob successor = store.claim(claimed.id(), "node-b", NOW).orElseThrow();
            assertEquals(2, successor.claims());
            when(attachments.rootOf(ROOT, CONVERSATION)).thenThrow(new AttachmentNotFoundException("gone"));

            assertFalse(service.heartbeat(claimed, "node", Progress.NONE), "the stalled run is told to stop");

            assertEquals(State.RUNNING, store.read(claimed.id()).orElseThrow().state(), "the successor's claim is not cancelled");
            // The successor itself, holding the current claim, is cancelled.
            assertFalse(service.heartbeat(successor, "node-b", Progress.NONE));
            assertEquals(State.CANCELLED, store.read(claimed.id()).orElseThrow().state());
        }

        @Test
        @DisplayName("holdsClaim: true for the claim holder, false once the job is deleted, re-claimed or finished")
        void holdsClaim() {
            assertTrue(service.holdsClaim(claimed, "node"));
            assertFalse(service.holdsClaim(claimed, "node-b"));
            store.deleteByUser(USER);
            assertFalse(service.holdsClaim(claimed, "node"), "an erased user's job is gone");
        }

        @Test
        @DisplayName("mayPublish: false once the job was re-keyed to another owner or the root is owned by another")
        void mayPublish() throws Exception {
            when(attachments.ownerOf(ROOT, CONVERSATION)).thenReturn(new IAttachmentStore.OwnerRef(OwnerScope.CONVERSATION, CONVERSATION, USER));
            assertTrue(service.mayPublish(claimed, "node"));

            // The root was promoted to a library: the attachment store answers with its new
            // owner.
            when(attachments.ownerOf(ROOT, CONVERSATION)).thenReturn(new IAttachmentStore.OwnerRef(OwnerScope.USER, "library-user", USER));
            assertFalse(service.mayPublish(claimed, "node"));

            // ...and the listener re-keyed the job.
            when(attachments.ownerOf(ROOT, CONVERSATION)).thenReturn(new IAttachmentStore.OwnerRef(OwnerScope.CONVERSATION, CONVERSATION, USER));
            store.rekeyOwner(ROOT, "library-user", OwnerScope.USER);
            assertFalse(service.mayPublish(claimed, "node"));
        }

        @Test
        @DisplayName("mayPublish is false when the root is gone or its owner cannot be read")
        void mayPublishWithoutAnOwner() throws Exception {
            doThrow(new AttachmentNotFoundException("gone")).when(attachments).ownerOf(ROOT, CONVERSATION);
            assertFalse(service.mayPublish(claimed, "node"));
            doThrow(new AttachmentStoreException("down")).when(attachments).ownerOf(ROOT, CONVERSATION);
            assertFalse(service.mayPublish(claimed, "node"));
        }

        @Test
        @DisplayName("cancel stops a running job; status reports it")
        void cancelAndStatus() throws Exception {
            assertTrue(service.cancel(claimed.id()));
            assertFalse(service.heartbeat(claimed, "node", Progress.NONE), "the runner stops");
            assertEquals(State.CANCELLED, service.status(claimed.id()).orElseThrow().state());
            assertEquals(1, service.statusOfRoot(ROOT).size());
            assertFalse(service.cancel(null));
            assertTrue(service.status(null).isEmpty());
            verify(attachments, never()).load(any(), any());
        }
    }

    static LibraryEntry entry(Instant removedAt) {
        return new LibraryEntry(ROOT, "t", "t", OwnerScope.USER, "space-tenant-1", null, USER, "f.pdf", "application/pdf", 10L, null, NOW, NOW,
                removedAt, null);
    }

    @Test
    @DisplayName("any number of newer summary jobs does not hide the reading status or the index job")
    void summaryJobsDoNotHideTheReadingJob() {
        DocumentJob reading = service.request(request(ROOT, USER)).job();
        for (int i = 0; i < 60; i++) {
            store.create(DocumentJob.queued(OwnerScope.CONVERSATION, CONVERSATION, ROOT, List.of(Stage.OUTLINE, Stage.STRUCTURE, Stage.SUMMARY),
                    "summary-" + i, ActingAs.NOBODY, null, NOW.plusSeconds(1 + i)));
        }
        DocumentProcessing processing = new DocumentProcessing(() -> service, () -> attachments, () -> 40);

        assertEquals(DocumentProcessing.Phase.QUEUED, processing.status(ROOT).phase());
        assertEquals(List.of(reading.id()),
                service.statusOfRootWithout(ROOT, DocumentProcessing.NOT_READING).stream().map(DocumentJob::id).toList());
    }
}
