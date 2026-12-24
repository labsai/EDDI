/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentNotFoundException;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.attachments.TeamLibraryPolicy;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("DocumentJobSweeper")
class DocumentJobSweeperTest {

    static final Instant NOW = Instant.parse("2026-12-04T10:00:00Z");
    static final String ME = "node-a/boot1";

    InMemoryDocumentJobStore store;
    IAttachmentStore attachments;
    GdprComplianceService gdpr;
    SimpleMeterRegistry registry;
    DocumentJobLimits limits;
    List<DocumentJobStage> stages;
    List<String> ran;
    DocumentJobService service;
    DocumentJobSweeper sweeper;
    int rootSeq;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        store = new InMemoryDocumentJobStore();
        attachments = mock(IAttachmentStore.class);
        when(attachments.rootOf(anyString(), anyString())).thenAnswer(call -> call.getArgument(0));
        gdpr = mock(GdprComplianceService.class);
        registry = new SimpleMeterRegistry();
        limits = new DocumentJobLimits(2, 1, 2, 3, 50, 3, Duration.ofMinutes(5));
        ran = new ArrayList<>();
        stages = new ArrayList<>(List.of(noOp(Stage.OUTLINE), noOp(Stage.STRUCTURE)));
        Instance<IAttachmentStore> instance = mock(Instance.class);
        when(instance.get()).thenReturn(attachments);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        DocumentJobMetrics metrics = new DocumentJobMetrics(registry);
        service = new DocumentJobService(store, instance, gdpr, () -> limits, metrics, null, clock);
        sweeper = new DocumentJobSweeper(store, service, () -> limits, metrics, () -> ME, () -> stages, clock);
    }

    /** A stage that does nothing but heartbeat once. */
    DocumentJobStage noOp(Stage stage) {
        return stage(stage, context -> {
            ran.add(stage + ":" + context.job().id());
            Progress next = new Progress(context.progress().windowsDone() + 1, context.progress().failedWindows(), 10, 10, 0.0);
            context.heartbeat(next);
            return next;
        });
    }

    static DocumentJobStage stage(Stage stage, Function<DocumentJobStage.Context, Progress> body) {
        return new DocumentJobStage() {
            @Override
            public Stage stage() {
                return stage;
            }

            @Override
            public Progress run(Context context) {
                return body.apply(context);
            }
        };
    }

    String root() {
        return String.format("65a1b2c3d4e5f6a7b8c9%04x", rootSeq++);
    }

    DocumentJob queue(String owner, String user, Instant createdAt) {
        return store.create(DocumentJob.queued(OwnerScope.CONVERSATION, owner, root(), List.of(Stage.OUTLINE, Stage.STRUCTURE), "cfg",
                new ActingAs(user, List.of(), null), user, createdAt));
    }

    DocumentJob queue(String owner, String user) {
        return queue(owner, user, NOW.minusSeconds(60));
    }

    double gauge(String name) {
        return registry.find(name).gauge().value();
    }

    @Test
    @DisplayName("a no-op stage proves the machinery: claimed, run stage by stage, READY")
    void runsAQueuedJobToReady() {
        DocumentJob job = queue("conv-1", "u1");
        DocumentJobSweeper.Result result = sweeper.sweep();
        assertEquals(new DocumentJobSweeper.Result(0, 0, 1, 1, 0, 0, 0), result);
        assertEquals(List.of("OUTLINE:" + job.id(), "STRUCTURE:" + job.id()), ran);
        DocumentJob read = store.read(job.id()).orElseThrow();
        assertEquals(State.READY, read.state());
        assertEquals(1, read.attempts());
        assertEquals(ME, read.claimedBy());
        assertEquals(2, read.progress().windowsDone());
        assertEquals(0.0, gauge("eddi.document.jobs.queued"));
        assertTrue(sweeper.sweep().isEmpty(), "nothing left to do");
    }

    @Test
    @DisplayName("every pass reconciles, and what it repaired makes the pass worth a fire log")
    @SuppressWarnings("unchecked")
    void reconciles() {
        DocumentReconciler reconciler = mock(DocumentReconciler.class);
        when(reconciler.reconcile()).thenReturn(new DocumentReconciler.Outcome(3, 2));
        sweeper.reconciler = mock(Instance.class);
        when(sweeper.reconciler.isResolvable()).thenReturn(true);
        when(sweeper.reconciler.get()).thenReturn(reconciler);

        assertEquals(new DocumentJobSweeper.Result(0, 0, 0, 0, 0, 3, 2), sweeper.sweep());
        assertEquals(2.0, gauge("eddi.document.jobs.cleanup.owed"));
    }

    @Test
    @DisplayName("each claim is stamped with the time of the claim, not of the sweep start")
    void claimUsesTheCurrentTime() {
        Instant[] tick = {NOW};
        Clock moving = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return tick[0];
            }
        };
        stages.clear();
        stages.add(stage(Stage.OUTLINE, context -> {
            tick[0] = tick[0].plusSeconds(600);
            return context.progress();
        }));
        stages.add(stage(Stage.STRUCTURE, context -> context.progress()));
        DocumentJobSweeper timed = new DocumentJobSweeper(store, service, () -> limits, new DocumentJobMetrics(registry), () -> ME, () -> stages,
                moving);
        DocumentJob first = queue("conv-1", "u1", NOW.minusSeconds(120));
        DocumentJob second = queue("conv-2", "u2", NOW.minusSeconds(60));
        timed.sweep();
        assertEquals(NOW, store.read(first.id()).orElseThrow().heartbeatAt());
        assertEquals(NOW.plusSeconds(600), store.read(second.id()).orElseThrow().heartbeatAt());
    }

    @Test
    @DisplayName("a job whose stage no bean implements stays queued")
    void unknownStageStaysQueued() {
        stages.removeIf(s -> s.stage() == Stage.STRUCTURE);
        DocumentJob job = queue("conv-1", "u1");
        assertEquals(0, sweeper.sweep().claimed());
        assertEquals(State.QUEUED, store.read(job.id()).orElseThrow().state());
        assertEquals(1.0, gauge("eddi.document.jobs.queued"));
        stages.clear();
        assertEquals(0, sweeper.sweep().claimed(), "no stage at all: nothing is claimed");
    }

    @Test
    @DisplayName("a stale job is re-queued and claimed again with its next attempt")
    void staleJobIsRecovered() {
        DocumentJob job = queue("conv-1", "u1");
        store.claim(job.id(), "node-dead/boot0", NOW.minus(Duration.ofMinutes(10)));
        DocumentJobSweeper.Result result = sweeper.sweep();
        assertEquals(1, result.requeued());
        assertEquals(1, result.claimed());
        DocumentJob read = store.read(job.id()).orElseThrow();
        assertEquals(State.READY, read.state());
        assertEquals(2, read.attempts());
        assertEquals(1.0, registry.find("eddi.document.job.requeued").counter().count());
    }

    @Test
    @DisplayName("a fresh heartbeat is not stale; a stale job out of attempts fails")
    void exhaustedJobFails() {
        DocumentJob healthy = queue("conv-1", "u1");
        store.claim(healthy.id(), "node-b/boot", NOW.minusSeconds(10));
        DocumentJob exhausted = queue("conv-2", "u2");
        store.claim(exhausted.id(), "node-b/boot", NOW.minus(Duration.ofHours(1)));
        store.put(attempts(store.read(exhausted.id()).orElseThrow(), 3));
        DocumentJobSweeper.Result result = sweeper.sweep();
        assertEquals(1, result.failed());
        assertEquals(State.FAILED, store.read(exhausted.id()).orElseThrow().state());
        assertEquals(DocumentJob.REASON_ATTEMPTS_EXHAUSTED, store.read(exhausted.id()).orElseThrow().reason());
        assertEquals(State.RUNNING, store.read(healthy.id()).orElseThrow().state());
    }

    @Test
    @DisplayName("this instance claims no more than max-concurrent")
    void perNodeLimit() {
        limits = new DocumentJobLimits(1, 5, 5, 3, 50, 3, Duration.ofMinutes(5));
        DocumentJob running = queue("conv-1", "u1");
        store.claim(running.id(), ME, NOW);
        DocumentJob waiting = queue("conv-2", "u2");
        assertEquals(0, sweeper.sweep().claimed());
        assertEquals(State.QUEUED, store.read(waiting.id()).orElseThrow().state());
    }

    @Test
    @DisplayName("a user running max-concurrent-per-user jobs anywhere waits; another user goes first")
    void perUserLimit() {
        DocumentJob running = queue("conv-1", "u1");
        store.claim(running.id(), "node-b/boot", NOW);
        DocumentJob sameUser = queue("conv-2", "u1", NOW.minusSeconds(120));
        DocumentJob otherUser = queue("conv-3", "u2");
        assertEquals(1, sweeper.sweep().claimed());
        assertEquals(State.QUEUED, store.read(sameUser.id()).orElseThrow().state());
        assertEquals(State.READY, store.read(otherUser.id()).orElseThrow().state());
    }

    @Test
    @DisplayName("a team library running max-concurrent-per-team jobs waits")
    void perTeamLimit() {
        limits = new DocumentJobLimits(5, 5, 1, 3, 50, 3, Duration.ofMinutes(5));
        DocumentJob running = store.create(DocumentJob.queued(OwnerScope.TEAM, "team-tenant", root(), List.of(Stage.OUTLINE), "cfg",
                new ActingAs("u1", List.of(), null), "u1", NOW));
        store.claim(running.id(), "node-b/boot", NOW);
        DocumentJob teamJob = store.create(DocumentJob.queued(OwnerScope.TEAM, "team-tenant", root(), List.of(Stage.OUTLINE), "cfg",
                new ActingAs("u2", List.of(), null), "u2", NOW));
        assertEquals(0, sweeper.sweep().claimed());
        assertEquals(State.QUEUED, store.read(teamJob.id()).orElseThrow().state());
    }

    @Test
    @DisplayName("a team's own maxConcurrentJobs lowers max-concurrent-per-team, never raises it")
    void teamSettingLowersPerTeamLimit() {
        limits = new DocumentJobLimits(5, 5, 2, 3, 50, 3, Duration.ofMinutes(5));
        @SuppressWarnings("unchecked")
        Instance<TeamLibraryPolicy> policy = mock(Instance.class);
        TeamLibraryPolicy teamSaysOne = mock(TeamLibraryPolicy.class);
        when(teamSaysOne.maxConcurrentJobs("team-tenant", 2)).thenReturn(1);
        when(policy.isResolvable()).thenReturn(true);
        when(policy.get()).thenReturn(teamSaysOne);
        sweeper.teamLibraryPolicy = policy;
        DocumentJob running = store.create(DocumentJob.queued(OwnerScope.TEAM, "team-tenant", root(), List.of(Stage.OUTLINE), "cfg",
                new ActingAs("u1", List.of(), null), "u1", NOW));
        store.claim(running.id(), "node-b/boot", NOW);
        String teamRoot = root();
        Instant at = NOW;
        when(attachments.getLibraryEntry("team-tenant", teamRoot)).thenReturn(Optional.of(new LibraryEntry(teamRoot, "Handbook", "handbook",
                OwnerScope.TEAM, "team-tenant", null, "u2", "handbook.pdf", "application/pdf", 10, 1, at, at, null, null)));
        DocumentJob teamJob = store.create(DocumentJob.queued(OwnerScope.TEAM, "team-tenant", teamRoot, List.of(Stage.OUTLINE), "cfg",
                new ActingAs("u2", List.of(), null), "u2", NOW));
        assertEquals(0, sweeper.sweep().claimed(), "one running job is the team's own limit");
        assertEquals(State.QUEUED, store.read(teamJob.id()).orElseThrow().state());

        when(teamSaysOne.maxConcurrentJobs("team-tenant", 2)).thenReturn(9);
        assertEquals(1, sweeper.sweep().claimed(), "a team value above the operator's is the operator's");
        assertEquals(State.READY, store.read(teamJob.id()).orElseThrow().state());
    }

    @Test
    @DisplayName("round-robin: an owner with many queued jobs does not starve another")
    void roundRobinFairness() {
        limits = new DocumentJobLimits(2, 5, 5, 5, 50, 3, Duration.ofMinutes(5));
        DocumentJob a1 = queue("conv-a", "ua", NOW.minusSeconds(50));
        queue("conv-a", "ua", NOW.minusSeconds(40));
        queue("conv-a", "ua", NOW.minusSeconds(30));
        DocumentJob b1 = queue("conv-b", "ub", NOW.minusSeconds(10));
        assertEquals(2, sweeper.sweep().claimed());
        assertEquals(State.READY, store.read(a1.id()).orElseThrow().state());
        assertEquals(State.READY, store.read(b1.id()).orElseThrow().state());
    }

    @Test
    @DisplayName("a queued job whose root is gone or whose user is restricted is cancelled, not claimed")
    void cancelsInsteadOfClaiming() throws Exception {
        DocumentJob gone = queue("conv-1", "u1");
        DocumentJob restricted = queue("conv-2", "u2");
        when(attachments.rootOf(gone.rootRef(), "conv-1")).thenThrow(new AttachmentNotFoundException("gone"));
        when(gdpr.isProcessingRestricted("u2")).thenReturn(true);
        DocumentJobSweeper.Result result = sweeper.sweep();
        assertEquals(2, result.cancelled());
        assertEquals(0, result.claimed());
        assertEquals(DocumentJob.REASON_ROOT_DELETED, store.read(gone.id()).orElseThrow().reason());
        assertEquals(DocumentJob.REASON_PROCESSING_RESTRICTED, store.read(restricted.id()).orElseThrow().reason());
    }

    @Test
    @DisplayName("a stage that throws fails the job; failed windows make it PARTIAL")
    void failedAndPartial() {
        stages.set(1, stage(Stage.STRUCTURE, context -> {
            throw new IllegalStateException("boom");
        }));
        DocumentJob failing = queue("conv-1", "u1");
        sweeper.sweep();
        DocumentJob read = store.read(failing.id()).orElseThrow();
        assertEquals(State.FAILED, read.state());
        assertEquals("The structure stage failed.", read.reason());

        stages.set(1, stage(Stage.STRUCTURE, context -> new Progress(3, List.of("w51-100"), 150, 150, 0.0)));
        DocumentJob partial = queue("conv-2", "u2");
        sweeper.sweep();
        assertEquals(State.PARTIAL, store.read(partial.id()).orElseThrow().state());
    }

    @Test
    @DisplayName("a job cancelled while a stage runs is not finished and runs no further stage")
    void cancelledMidRun() {
        stages.set(0, stage(Stage.OUTLINE, context -> {
            store.cancel(context.job().id(), DocumentJob.REASON_CANCELLED);
            context.heartbeat(context.progress());
            return context.progress();
        }));
        DocumentJob job = queue("conv-1", "u1");
        DocumentJobSweeper.Result result = sweeper.sweep();
        assertEquals(1, result.claimed());
        assertEquals(0, result.finished());
        assertEquals(State.CANCELLED, store.read(job.id()).orElseThrow().state());
        assertTrue(ran.stream().noneMatch(entry -> entry.startsWith("STRUCTURE")));
    }

    static DocumentJob attempts(DocumentJob j, int attempts) {
        return new DocumentJob(j.id(), j.ownerScope(), j.ownerKey(), j.rootRef(), j.stages(), j.configHash(), j.state(), j.actingAs(),
                j.requestedBy(), j.claimedBy(), j.heartbeatAt(), attempts, j.claims(), j.progress(), j.reason(), j.createdAt(), j.updatedAt());
    }
}
