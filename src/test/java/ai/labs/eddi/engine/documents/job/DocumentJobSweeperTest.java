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
import ai.labs.eddi.engine.documents.index.DocumentIndexEligibility.Reference;
import ai.labs.eddi.engine.documents.index.DocumentIndexJobs;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.documents.job.DocumentJobStage.Postponed.Outage;
import ai.labs.eddi.engine.documents.job.DocumentJobStage.Postponed;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
    MutableClock clock;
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
        clock = new MutableClock(NOW);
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

    /**
     * The sweeper as a node runs it: an ended run looks for the next waiting job.
     * Runs are queued and done one after the other by {@link #drain}.
     */
    private List<Runnable> asOnANode() {
        List<Runnable> waiting = new ArrayList<>();
        var runner = new DocumentJobRunner(service, store, () -> attachments, null, DocumentJobRunLimits::defaults, () -> 5,
                () -> Duration.ofSeconds(5), () -> 1_000_000L, null, waiting::add, limits.maxConcurrent(), clock);
        sweeper = new DocumentJobSweeper(store, service, () -> limits, null, () -> ME, () -> stages, runner, clock);
        runner.whenRoom(sweeper::startWaiting);
        return waiting;
    }

    private static int drain(List<Runnable> waiting) {
        int steps = 0;
        while (!waiting.isEmpty()) {
            waiting.removeFirst().run();
            assertTrue(++steps < 1_000, "it never comes to rest");
        }
        return steps;
    }

    @Test
    @DisplayName("two starts at the same moment do not both take a user's only place")
    void overlappingStartsKeepTheUsersLimit() throws Exception {
        var counting = new CountDownLatch(2);
        store = new InMemoryDocumentJobStore() {
            @Override
            public long countForUser(String userId, State state) {
                long counted = super.countForUser(userId, state);
                if (state == State.RUNNING) {
                    // Holds no lock of the store: the other start can count meanwhile.
                    counting.countDown();
                    try {
                        counting.await(1, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return counted;
            }
        };
        @SuppressWarnings("unchecked")
        Instance<IAttachmentStore> instance = mock(Instance.class);
        when(instance.get()).thenReturn(attachments);
        service = new DocumentJobService(store, instance, gdpr, () -> limits, null, null, clock);
        List<Runnable> waiting = Collections.synchronizedList(new ArrayList<>());
        var runner = new DocumentJobRunner(service, store, () -> attachments, null, DocumentJobRunLimits::defaults, () -> 5,
                () -> Duration.ofSeconds(5), () -> 1_000_000L, null, waiting::add, 2, clock);
        sweeper = new DocumentJobSweeper(store, service, () -> limits, null, () -> ME, () -> stages, runner, clock);
        DocumentJob one = queue("conv-1", "u1");
        DocumentJob other = queue("conv-2", "u1");

        Thread first = Thread.ofVirtual().start(() -> sweeper.nudge(one.id()));
        Thread second = Thread.ofVirtual().start(() -> sweeper.nudge(other.id()));
        first.join(Duration.ofSeconds(20));
        second.join(Duration.ofSeconds(20));

        assertEquals(1, store.count(State.RUNNING));
    }

    @Test
    @DisplayName("one sweep drains a queue far longer than the node runs at once, users in turn, never above a limit")
    void anEndedJobStartsTheNext() {
        List<Runnable> waiting = asOnANode();
        AtomicInteger mostForOneUser = new AtomicInteger();
        stages.set(0, stage(Stage.OUTLINE, context -> {
            ran.add(context.job().actingAs().userId());
            mostForOneUser.accumulateAndGet((int) store.countForUser(context.job().actingAs().userId(), State.RUNNING), Math::max);
            assertTrue(store.countRunningOn(ME) <= 2);
            return context.progress();
        }));
        stages.set(1, stage(Stage.STRUCTURE, DocumentJobStage.Context::progress));
        for (int i = 0; i < 6; i++) {
            queue("conv-1", "u1", NOW.minusSeconds(600 - i));
        }
        queue("conv-2", "u2", NOW.minusSeconds(60));
        queue("conv-2", "u2", NOW.minusSeconds(59));

        sweeper.sweep();
        drain(waiting);

        assertEquals(8, ran.size(), "every waiting job ran without another sweep");
        assertEquals(0, store.count(State.QUEUED));
        assertEquals(1, mostForOneUser.get());
        assertTrue(ran.lastIndexOf("u2") < 5, "the user with two documents does not wait for the one with six: " + ran);
    }

    @Test
    @DisplayName("a job that goes back to the queue is not taken again at once, and one with an attempt behind it waits until it is due")
    void postponedJobsDoNotSpin() {
        List<Runnable> waiting = asOnANode();
        DocumentJob blocked = queue("conv-1", "u1");
        AtomicInteger tries = new AtomicInteger();
        stages.set(0, stage(Stage.OUTLINE, context -> {
            if (context.job().id().equals(blocked.id())) {
                tries.incrementAndGet();
                throw new Postponed("busy", true, "another upload held the document store for too long", Outage.NONE);
            }
            return context.progress();
        }));
        sweeper.sweep();
        drain(waiting);
        assertEquals(1, tries.get());
        assertEquals(State.QUEUED, store.read(blocked.id()).orElseThrow().state());

        for (int i = 2; i < 7; i++) {
            DocumentJob other = queue("conv-" + i, "u" + i);
            assertTrue(sweeper.nudge(other.id()));
            drain(waiting);
            assertEquals(State.READY, store.read(other.id()).orElseThrow().state());
        }
        assertEquals(1, tries.get(), "short jobs of others do not use up its attempts");
        clock.advance(Duration.ofSeconds(20));
        sweep(waiting);
        assertEquals(1, tries.get(), "nor does a sweep that comes 20 seconds after the last attempt");
        assertFalse(sweeper.nudge(blocked.id()), "nor another request for it");
        clock.advance(SWEEP);
        sweep(waiting);
        assertEquals(2, tries.get(), "the next one tries it again");
    }

    @Test
    @DisplayName("a job that waits for the next day, with no attempt used up, is not claimed again by its own end")
    void waitingJobDoesNotStartItself() {
        List<Runnable> waiting = asOnANode();
        DocumentJob job = queue("conv-1", "u1");
        AtomicInteger tries = new AtomicInteger();
        stages.set(0, stage(Stage.OUTLINE, context -> {
            tries.incrementAndGet();
            throw new DocumentJobStage.Postponed("today's pages are used up");
        }));
        sweeper.sweep();
        drain(waiting);
        assertEquals(1, tries.get());
        assertEquals(0, store.read(job.id()).orElseThrow().attempts(), "it could be claimed again at once");
    }

    @ParameterizedTest(name = "max-concurrent {0}")
    @ValueSource(ints = {1, 2})
    @DisplayName("a waiting job that can only wait does not hold up the others, and is tried once per sweep")
    void parkedJobDoesNotBreakTheChain(int maxConcurrent) {
        limits = new DocumentJobLimits(maxConcurrent, 1, 2, 3, 50, 3, Duration.ofMinutes(5));
        List<Runnable> waiting = asOnANode();
        DocumentJob parked = queue("conv-0", "u0", NOW.minusSeconds(900));
        DocumentJob alsoParked = queue("conv-9", "u9", NOW.minusSeconds(800));
        List<DocumentJob> others = new ArrayList<>();
        for (int i = 1; i < 7; i++) {
            others.add(queue("conv-" + i, "u" + i));
        }
        AtomicInteger tries = new AtomicInteger();
        stages.set(0, stage(Stage.OUTLINE, context -> {
            if (List.of(parked.id(), alsoParked.id()).contains(context.job().id())) {
                tries.incrementAndGet();
                throw new DocumentJobStage.Postponed("the daily spend ceiling is reached");
            }
            return context.progress();
        }));

        sweeper.sweep();
        drain(waiting);

        for (DocumentJob other : others) {
            assertEquals(State.READY, store.read(other.id()).orElseThrow().state());
        }
        assertEquals(2, tries.get(), "each once");
        assertEquals(State.QUEUED, store.read(parked.id()).orElseThrow().state());
        sweeper.sweep();
        drain(waiting);
        assertEquals(4, tries.get(), "the next sweep looks at them again");
    }

    @Test
    @DisplayName("an outage that ends fails none of many waiting jobs: all are indexed afterwards")
    void outageThenRecovery() {
        List<Runnable> waiting = asOnANode();
        AtomicBoolean down = new AtomicBoolean(true);
        AtomicInteger met = new AtomicInteger();
        stages.set(0, stage(Stage.OUTLINE, context -> {
            if (down.get()) {
                met.incrementAndGet();
                String what = "the vector store of the document index could not be reached";
                throw new Postponed(what, true, what, Outage.ATTACHMENT_STORE);
            }
            return context.progress();
        }));
        for (int i = 0; i < 12; i++) {
            queue("conv-" + i, "u" + i, NOW.minusSeconds(600 - i));
        }

        sweep(waiting);
        clock.advance(SWEEP);
        sweep(waiting);
        assertEquals(4, met.get(), "two jobs a sweep met it, not the whole queue");
        assertEquals(12, store.count(State.QUEUED));

        down.set(false);
        clock.advance(SWEEP);
        sweep(waiting);
        assertEquals(12, store.count(State.READY));
    }

    @Test
    @DisplayName("an outage that outlasts every attempt names itself in the job's reason, and ends the look for the next job")
    void outageThatNeverEnds() {
        List<Runnable> waiting = asOnANode();
        String what = "the vector store of the document index could not be reached";
        stages.set(0, stage(Stage.OUTLINE, context -> {
            throw new Postponed(what, true, what, Outage.ATTACHMENT_STORE);
        }));
        DocumentJob job = queue("conv-0", "u0", NOW.minusSeconds(900));
        for (int sweep = 0; sweep < 3; sweep++) {
            sweep(waiting);
            clock.advance(SWEEP);
        }
        DocumentJob read = store.read(job.id()).orElseThrow();
        assertEquals(State.FAILED, read.state());
        assertEquals("It could not continue after 3 attempts (eddi.documents.processing.max-attempts): " + what + ".", read.reason());
    }

    private static final Duration SWEEP = Duration.ofSeconds(DocumentJobSchedules.SWEEP_INTERVAL_SECONDS);

    private void sweep(List<Runnable> waiting) {
        sweeper.sweep();
        drain(waiting);
    }

    private DocumentJob indexJob(int document, int index, Instant createdAt) {
        String owner = "conv-" + document;
        return store.create(DocumentJob.queued(OwnerScope.CONVERSATION, owner, root(), List.of(Stage.INDEX), hash(index, owner),
                new ActingAs("u" + document, List.of(), null), "u" + document, createdAt));
    }

    private static String hash(int index, String owner) {
        return DocumentIndexJobs.configHash("structure-v1", new Reference(String.format("65f0aa11bb22cc33dd44%04x", index), null), owner);
    }

    /** Index stages that fail for every index below {@code broken}. */
    private void breakIndexesBelow(int broken) {
        stages.add(stage(Stage.INDEX, context -> {
            DocumentJob job = context.job();
            ran.add(job.id());
            for (int index = 0; index < broken; index++) {
                if (job.configHash().equals(hash(index, job.ownerKey()))) {
                    String what = "the vector store of the document index could not be reached";
                    throw new Postponed(what, true, what, Outage.DOCUMENT_INDEX);
                }
            }
            return context.progress();
        }));
    }

    private DocumentJob now(DocumentJob job) {
        return store.read(job.id()).orElseThrow();
    }

    @ParameterizedTest(name = "max-concurrent {0}")
    @ValueSource(ints = {1, 2})
    @DisplayName("a healthy job starts past any number of jobs whose indexes cannot be reached, fresh or tried before")
    void healthyJobPassesTheBrokenOnes(int maxConcurrent) {
        limits = new DocumentJobLimits(maxConcurrent, 1, 2, 3, 50, 3, Duration.ofMinutes(5));
        List<Runnable> waiting = asOnANode();
        breakIndexesBelow(10);
        List<DocumentJob> broken = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            broken.add(indexJob(i, i, NOW.minusSeconds(900 - i)));
        }
        DocumentJob healthy = indexJob(20, 20, NOW);
        sweep(waiting);
        assertEquals(State.READY, now(healthy).state(), "without another sweep");
        broken.forEach(job -> assertEquals(1, now(job).attempts()));

        clock.advance(SWEEP);
        DocumentJob another = indexJob(21, 21, clock.now);
        ran.clear();
        sweep(waiting);
        assertEquals(State.READY, now(another).state());
        assertTrue(ran.indexOf(another.id()) <= 1, "it waits for one attempt of the others at most: " + ran.indexOf(another.id()));
        broken.forEach(job -> assertEquals(2, now(job).attempts()));
    }

    @Test
    @DisplayName("many jobs on one index that cannot be reached: two a sweep meet it, and jobs of another index go on")
    void oneBrokenIndexIsNotTriedByAll() {
        List<Runnable> waiting = asOnANode();
        breakIndexesBelow(1);
        for (int i = 0; i < 12; i++) {
            indexJob(i, 0, NOW.minusSeconds(900 - i));
        }
        List<DocumentJob> healthy = List.of(indexJob(20, 20, NOW), indexJob(21, 21, NOW), indexJob(22, 20, NOW));
        sweep(waiting);
        healthy.forEach(job -> assertEquals(State.READY, now(job).state()));
        assertEquals(2 + 3, ran.size(), "one per place met the outage");
        assertEquals(12, store.count(State.QUEUED));
    }

    @Test
    @DisplayName("an index stage that fails unforeseen (a refused login) stops the look for that index only")
    void refusedIndexHoldsUpOnlyItself() {
        List<Runnable> waiting = asOnANode();
        stages.add(stage(Stage.INDEX, context -> {
            if (context.job().configHash().equals(hash(0, context.job().ownerKey()))) {
                throw new IllegalStateException("HTTP 401");
            }
            return context.progress();
        }));
        for (int i = 0; i < 6; i++) {
            indexJob(i, 0, NOW.minusSeconds(900 - i));
        }
        DocumentJob healthy = indexJob(20, 20, NOW);
        sweep(waiting);
        assertEquals(State.READY, now(healthy).state());
        assertEquals(2, store.count(State.FAILED), "one per place");
        assertEquals(4, store.count(State.QUEUED));
    }

    @Test
    @DisplayName("a steady stream of fresh jobs does not starve a delayed one, whatever a sweep finds")
    void delayedJobIsNotStarved() {
        limits = new DocumentJobLimits(1, 1, 2, 3, 50, 3, Duration.ofMinutes(5));
        List<Runnable> waiting = asOnANode();
        AtomicInteger document = new AtomicInteger(100);
        breakIndexesBelow(1);
        DocumentJobStage index = stages.removeLast();
        stages.add(stage(Stage.INDEX, context -> {
            clock.advance(Duration.ofSeconds(5));
            if (document.get() < 200) { // the next one waits before this one ends
                indexJob(document.incrementAndGet(), 20, clock.now);
            }
            try {
                return index.run(context);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }));
        DocumentJob delayed = indexJob(0, 0, NOW.minusSeconds(900));
        indexJob(100, 20, NOW);
        sweep(waiting);

        assertEquals(State.FAILED, now(delayed).state(), "it had its three attempts between the others");
        List<Integer> at = new ArrayList<>();
        for (int i = 0; i < ran.size(); i++) {
            if (ran.get(i).equals(delayed.id())) {
                at.add(i);
            }
        }
        assertEquals(3, at.size());
        assertTrue(at.get(1) - at.get(0) >= 9 && at.get(2) - at.get(1) >= 9, "45 seconds apart, at five seconds a job: " + at);
        assertTrue(at.get(2) <= 40, at.toString());
    }

    @Test
    @DisplayName("a failure no stage foresaw does not run the rest of the queue into it")
    void unforeseenFailureBacksOff() {
        List<Runnable> waiting = asOnANode();
        stages.set(0, stage(Stage.OUTLINE, context -> {
            throw new IllegalStateException("HTTP 401");
        }));
        for (int i = 0; i < 8; i++) {
            queue("conv-" + i, "u" + i, NOW.minusSeconds(600 - i));
        }
        sweeper.sweep();
        drain(waiting);
        assertEquals(2, store.count(State.FAILED), "one per place, then the next sweep");
        assertEquals(6, store.count(State.QUEUED));
    }

    @Test
    @DisplayName("a node that is drained while it indexes puts the job back once, with its attempts, and leaves it to the other nodes")
    void drainedNodeLeavesIndexJobs() {
        List<Runnable> waiting = asOnANode();
        AtomicBoolean drained = new AtomicBoolean();
        AtomicInteger tries = new AtomicInteger();
        DocumentJobStage index = new DocumentJobStage() {
            @Override
            public Stage stage() {
                return Stage.INDEX;
            }

            @Override
            public boolean paused() {
                return drained.get();
            }

            @Override
            public Progress run(Context context) {
                tries.incrementAndGet();
                drained.set(true);
                throw new Postponed("another one continues with it");
            }
        };
        stages.add(index);
        DocumentJob job = indexJob(1, 1, NOW.minusSeconds(60));
        for (int i = 0; i < 5; i++) {
            sweep(waiting);
            assertFalse(sweeper.nudge(job.id()));
            clock.advance(SWEEP);
        }
        assertEquals(1, tries.get());
        assertEquals(State.QUEUED, now(job).state());
        assertEquals(0, now(job).attempts());

        DocumentJob reading = queue("conv-7", "u7");
        sweep(waiting);
        assertEquals(State.READY, now(reading).state(), "what needs no lease goes on");

        stages.set(2, stage(Stage.INDEX, DocumentJobStage.Context::progress));
        sweep(waiting);
        assertEquals(State.READY, now(job).state(), "a node that is not drained takes it");
    }

    @Test
    @DisplayName("a job a drained node leaves is found by another node, also when the drained one holds every sweep")
    void anotherNodeFindsIt() throws Exception {
        List<String> ranOn = new ArrayList<>();
        DocumentJobSweeper drained = nodeWithIndexStage("node-drained", true, ranOn);
        DocumentJobSweeper idle = nodeWithIndexStage("node-idle", false, ranOn);
        DocumentJobSweeper third = nodeWithIndexStage("node-third", false, ranOn);
        DocumentJob job = indexJob(1, 1, NOW.minusSeconds(60));

        drained.sweep();
        drained.lookAtQueue();
        assertEquals(State.QUEUED, now(job).state());

        idle.lookAtQueue();
        third.lookAtQueue();
        assertEquals(State.READY, now(job).state());
        assertEquals(List.of("node-idle"), ranOn);

        Scheduled timer = DocumentJobSweeper.class.getDeclaredMethod("lookAtQueue").getAnnotation(Scheduled.class);
        assertEquals("60s", timer.every());
    }

    @ParameterizedTest(name = "of one team: {0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("a node that loses a claim to another one counts the running jobs of that user or team again before it takes their next job")
    void lostClaimCountsAgain(boolean ofOneTeam) throws Exception {
        limits = new DocumentJobLimits(4, 1, 1, 3, 50, 3, Duration.ofMinutes(5));
        store = new InMemoryDocumentJobStore() {
            private boolean lost;

            @Override
            public synchronized Optional<DocumentJob> claim(String jobId, String instanceId, Instant now, int maxPerUser, int maxPerTeam) {
                if (!lost) {
                    lost = true;
                    super.claim(jobId, "node-b/boot1", now, maxPerUser, maxPerTeam);
                }
                return super.claim(jobId, instanceId, now, maxPerUser, maxPerTeam);
            }
        };
        sweeper = new DocumentJobSweeper(store, service, () -> limits, null, () -> ME, () -> stages, clock);
        List<DocumentJob> both = twoOf(ofOneTeam);

        sweeper.lookAtQueue();
        assertEquals("node-b/boot1", now(both.get(0)).claimedBy());
        assertEquals(State.QUEUED, now(both.get(1)).state(), "the other node's job already takes the only place");
    }

    @ParameterizedTest(name = "of one team: {0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("a request's own start and a sweep that both counted a free place before either claimed run one job, not two")
    void overlappingLooksKeepTheLimit(boolean ofOneTeam) throws Exception {
        limits = new DocumentJobLimits(4, 1, 1, 3, 50, 3, Duration.ofMinutes(5));
        List<DocumentJob> both = new ArrayList<>();
        store = new InMemoryDocumentJobStore() {
            private boolean overlapped;

            @Override
            public synchronized Optional<DocumentJob> claim(String jobId, String instanceId, Instant now, int maxPerUser, int maxPerTeam) {
                if (!overlapped) {
                    // The sweep has counted; now the other look runs from its count to its claim.
                    overlapped = true;
                    assertTrue(claimsOnly("node-b/boot1").nudge(both.get(1).id()));
                }
                return super.claim(jobId, instanceId, now, maxPerUser, maxPerTeam);
            }
        };
        both.addAll(twoOf(ofOneTeam));

        claimsOnly(ME).sweep();

        assertEquals(1, store.count(State.RUNNING));
        assertEquals(State.RUNNING, now(both.get(1)).state());
        assertEquals(State.QUEUED, now(both.get(0)).state());
        assertEquals(0, now(both.get(0)).attempts(), "waiting for the place uses no attempt");
    }

    @Test
    @DisplayName("with a store that only counts, as MongoDB without its place indexes, a request's own start waits for the sweep of its node")
    void looksOfOneNodeTakeTurns() throws Exception {
        limits = new DocumentJobLimits(4, 1, 1, 3, 50, 3, Duration.ofMinutes(5));
        List<DocumentJob> both = new ArrayList<>();
        var node = new AtomicReference<DocumentJobSweeper>();
        var nudge = new AtomicReference<Thread>();
        store = new InMemoryDocumentJobStore() {
            @Override
            public Optional<DocumentJob> claim(String jobId, String instanceId, Instant now, int maxPerUser, int maxPerTeam) {
                var other = new Thread(() -> node.get().nudge(both.get(1).id()));
                if (nudge.compareAndSet(null, other)) {
                    other.start();
                    try {
                        other.join(500); // through, unless it waits for the look that claims here
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return super.claim(jobId, instanceId, now, Integer.MAX_VALUE, Integer.MAX_VALUE);
            }
        };
        both.addAll(twoOf(false));
        node.set(claimsOnly(ME));

        node.get().sweep();
        nudge.get().join(10_000);

        assertFalse(nudge.get().isAlive());
        assertEquals(1, store.count(State.RUNNING));
    }

    /** A node whose claimed jobs stay RUNNING. */
    private DocumentJobSweeper claimsOnly(String name) {
        var runner = new DocumentJobRunner(service, store, () -> attachments, null, DocumentJobRunLimits::defaults, () -> 5,
                () -> Duration.ofSeconds(5), () -> 1_000_000L, null, task -> {
                }, limits.maxConcurrent(), clock);
        return new DocumentJobSweeper(store, service, () -> limits, null, () -> name, () -> stages, runner, clock);
    }

    /** Two queued jobs of one user, or of one team. */
    private List<DocumentJob> twoOf(boolean oneTeam) throws Exception {
        List<DocumentJob> both = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            String user = oneTeam ? "u" + i : "u1";
            String root = root();
            when(attachments.getLibraryEntry("team-1", root)).thenReturn(Optional.of(new LibraryEntry(root, "Handbook", "handbook", OwnerScope.TEAM,
                    "team-1", null, user, "handbook.pdf", "application/pdf", 10, 1, NOW, NOW, null, null)));
            both.add(store.create(DocumentJob.queued(oneTeam ? OwnerScope.TEAM : OwnerScope.CONVERSATION, oneTeam ? "team-1" : "conv-" + i, root,
                    List.of(Stage.OUTLINE, Stage.STRUCTURE), "cfg", new ActingAs(user, List.of(), null), user, NOW.minusSeconds(60 - i))));
        }
        return both;
    }

    private DocumentJobSweeper nodeWithIndexStage(String name, boolean drained, List<String> ranOn) {
        DocumentJobStage index = new DocumentJobStage() {
            @Override
            public Stage stage() {
                return Stage.INDEX;
            }

            @Override
            public boolean paused() {
                return drained;
            }

            @Override
            public Progress run(Context context) {
                ranOn.add(name);
                return context.progress();
            }
        };
        return new DocumentJobSweeper(store, service, () -> limits, null, () -> name,
                () -> List.of(noOp(Stage.OUTLINE), noOp(Stage.STRUCTURE), index), clock);
    }

    @Test
    @DisplayName("a node that shuts down claims nothing, neither by a sweep nor for a request")
    void shutdownClaimsNothing() {
        DocumentJob job = queue("conv-1", "u1");
        sweeper.onShutdown(null);
        assertEquals(0, sweeper.sweep().claimed());
        assertFalse(sweeper.nudge(job.id()));
        assertEquals(State.QUEUED, now(job).state());
    }

    @Test
    @DisplayName("a node that shuts down starts no further job")
    void shutdownStartsNothing() {
        List<Runnable> waiting = asOnANode();
        for (int i = 1; i < 5; i++) {
            queue("conv-" + i, "u" + i);
        }
        sweeper.sweep();
        sweeper.onShutdown(null);
        drain(waiting);
        assertEquals(2, store.count(State.READY), "the two that ran end");
        assertEquals(2, store.count(State.QUEUED));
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
