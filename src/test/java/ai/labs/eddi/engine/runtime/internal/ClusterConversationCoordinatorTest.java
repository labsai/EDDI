/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.datastore.IResourceStore;
import jakarta.enterprise.inject.Instance;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.cluster.ClusterPresence;
import ai.labs.eddi.engine.cluster.ClusterUnavailableException;
import ai.labs.eddi.engine.cluster.ErasureTombstones;
import ai.labs.eddi.engine.cluster.InMemorySharedKv;
import ai.labs.eddi.engine.cluster.IDeadLetterStore;
import ai.labs.eddi.engine.cluster.NatsConnectionManager;
import ai.labs.eddi.engine.cluster.lease.IConversationLeaseManager;
import ai.labs.eddi.engine.cluster.lease.LeaseHandle;
import ai.labs.eddi.engine.cluster.lease.LeaseInfo;
import ai.labs.eddi.engine.cluster.lease.LeaseUnavailableException;
import ai.labs.eddi.engine.cluster.lease.LocalLeaseManager;
import ai.labs.eddi.engine.model.DeadLetterEntry;
import ai.labs.eddi.engine.runtime.IDescribedTask;
import ai.labs.eddi.engine.runtime.ILeaseAwareTask;
import ai.labs.eddi.engine.runtime.IRuntime;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("ClusterConversationCoordinator")
class ClusterConversationCoordinatorTest {

    /** A lease manager whose grants the test controls. */
    static final class ScriptedLeases implements IConversationLeaseManager {
        final List<CompletableFuture<LeaseHandle>> pending = new CopyOnWriteArrayList<>();
        final List<LeaseHandle> released = new CopyOnWriteArrayList<>();
        volatile boolean grantImmediately = true;
        final AtomicInteger fence = new AtomicInteger();

        LeaseHandle handle(String key) {
            long f = fence.incrementAndGet();
            return new LeaseHandle() {
                @Override
                public String key() {
                    return key;
                }

                @Override
                public String conversationId() {
                    return key.substring(2);
                }

                @Override
                public Long fence() {
                    return f;
                }

                @Override
                public boolean isLost() {
                    return false;
                }

                @Override
                public void onLost(Runnable callback) {
                }
            };
        }

        volatile boolean stopped;
        volatile boolean releasedAll;

        @Override
        public void stopAcquiring() {
            stopped = true;
            for (CompletableFuture<LeaseHandle> f : pending) {
                f.completeExceptionally(new LeaseUnavailableException(LeaseUnavailableException.Reason.SHUTTING_DOWN, null, "stopping"));
            }
        }

        @Override
        public void releaseAll() {
            releasedAll = true;
        }

        volatile boolean handOverAllowed;
        final AtomicInteger acquired = new AtomicInteger();
        final List<LeaseHandle> handedOver = new CopyOnWriteArrayList<>();

        @Override
        public boolean handOver(LeaseHandle handle) {
            if (handOverAllowed) {
                handedOver.add(handle);
            }
            return handOverAllowed;
        }

        @Override
        public CompletionStage<LeaseHandle> acquireKey(String key, Duration maxWait) {
            acquired.incrementAndGet();
            CompletableFuture<LeaseHandle> f = new CompletableFuture<>();
            if (stopped) {
                f.completeExceptionally(new LeaseUnavailableException(LeaseUnavailableException.Reason.SHUTTING_DOWN, null, "stopping"));
            } else if (grantImmediately) {
                f.complete(handle(key));
            } else {
                pending.add(f);
            }
            return f;
        }

        @Override
        public Optional<LeaseHandle> tryAcquireKey(String key) {
            return Optional.empty();
        }

        @Override
        public void release(LeaseHandle handle) {
            released.add(handle);
        }

        @Override
        public Optional<LeaseInfo> peekKey(String key) {
            return Optional.empty();
        }

        @Override
        public int heldCount() {
            return 0;
        }
    }

    /**
     * Runs each callable on a pool and reports to the callbacks, like BaseRuntime.
     */
    static final class PoolRuntime implements IRuntime {
        final ExecutorService pool = Executors.newCachedThreadPool();
        volatile boolean reject;
        /** Submissions whose callback did not mark them as turns (WS2). */
        final AtomicInteger plainCallbacks = new AtomicInteger();
        /**
         * The org binding each submission was made under; BaseRuntime carries it on.
         */
        final List<Optional<OrgId>> boundAtSubmission = new CopyOnWriteArrayList<>();

        @Override
        public void init() {
        }

        @Override
        public String getVersion() {
            return "test";
        }

        @Override
        public ExecutorService getExecutorService() {
            return pool;
        }

        @Override
        public ScheduledExecutorService getScheduledExecutorService() {
            return null;
        }

        @Override
        public void logVersion() {
        }

        @Override
        public <T> Future<T> submitCallable(Callable<T> callable, Map<Object, Object> threadBindings) {
            return pool.submit(callable);
        }

        @Override
        public <T> Future<T> submitCallable(Callable<T> callable, IFinishedExecution<T> done, Map<Object, Object> threadBindings) {
            if (reject) {
                throw new RejectedExecutionException("pool saturated");
            }
            if (!(done instanceof ITurnExecution)) {
                plainCallbacks.incrementAndGet();
            }
            boundAtSubmission.add(OrgContext.current());
            return pool.submit(() -> {
                try {
                    T result = callable.call();
                    done.onComplete(result);
                    return result;
                } catch (Throwable t) {
                    done.onFailure(t);
                    return null;
                }
            });
        }
    }

    /** A turn that records what it saw. */
    static class Turn implements ILeaseAwareTask, IDescribedTask {
        final String name;
        final List<String> log;
        final AtomicReference<LeaseHandle> lease = new AtomicReference<>();
        final AtomicReference<Throwable> discarded = new AtomicReference<>();
        final CountDownLatch done = new CountDownLatch(1);
        volatile RuntimeException failWith;
        /** What the step runner adds when it stops a turn: reason and tokens. */
        volatile Map<String, Object> why = Map.of();

        Turn(String name, List<String> log) {
            this.name = name;
            this.log = log;
        }

        @Override
        public void bindLease(LeaseHandle l) {
            lease.set(l);
        }

        @Override
        public Map<String, Object> describe() {
            Map<String, Object> described = new LinkedHashMap<>(Map.of("input", name, "agentId", "agent1"));
            described.putAll(why);
            return described;
        }

        @Override
        public Void call() {
            try {
                log.add(name);
                if (failWith != null) {
                    throw failWith;
                }
                return null;
            } finally {
                done.countDown();
            }
        }

        @Override
        public void onDiscarded(Throwable cause) {
            discarded.set(cause);
            done.countDown();
        }
    }

    /** A dead-letter store kept in a list. */
    static class ListStore implements IDeadLetterStore {
        final List<DeadLetterEntry> entries = new CopyOnWriteArrayList<>();
        volatile boolean down;
        /**
         * Runs after an entry was appended: the window a concurrent erasure can hit.
         */
        volatile Runnable afterAppend;
        /** Makes {@link #purgeConversation} fail while set. */
        volatile boolean failPurge;
        final AtomicInteger seq = new AtomicInteger();

        @Override
        public String append(String conversationId, String error, long timestamp, Map<String, Object> turn, String reason,
                             Map<String, Object> fence) {
            if (down) {
                throw new ClusterUnavailableException("down");
            }
            String id = String.valueOf(seq.incrementAndGet());
            entries.add(new DeadLetterEntry(id, conversationId, error, timestamp, "{}", turn, reason, "node-under-test", fence));
            if (afterAppend != null) {
                afterAppend.run();
            }
            return id;
        }

        @Override
        public List<DeadLetterEntry> list(int limit, String after) {
            return new ArrayList<>(entries);
        }

        @Override
        public Optional<DeadLetterEntry> get(String id) {
            return entries.stream().filter(e -> e.id().equals(id)).findFirst();
        }

        @Override
        public boolean delete(String id) {
            return entries.removeIf(e -> e.id().equals(id));
        }

        @Override
        public int purge() {
            int n = entries.size();
            entries.clear();
            return n;
        }

        @Override
        public int purgeConversation(String conversationId) {
            if (failPurge) {
                throw new ClusterUnavailableException("purge failed");
            }
            int before = entries.size();
            entries.removeIf(e -> conversationId.equals(e.conversationId()));
            return before - entries.size();
        }

        @Override
        public long count() {
            return entries.size();
        }
    }

    private ScriptedLeases leases;
    private NatsConnectionManager connections;
    private PoolRuntime runtime;
    private ListStore store;
    private ClusterConversationCoordinator coordinator;
    private final List<String> log = Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    void setUp() {
        leases = new ScriptedLeases();
        runtime = new PoolRuntime();
        store = new ListStore();
        connections = mock(NatsConnectionManager.class);
        when(connections.isConnected()).thenReturn(true);
        coordinator = new ClusterConversationCoordinator(runtime, new SimpleMeterRegistry(), leases, store, connections,
                mock(ClusterPresence.class), 10_000, 1000, Duration.ofSeconds(45));
    }

    @AfterEach
    void tearDown() {
        runtime.pool.shutdownNow();
    }

    private static void await(Turn t) throws InterruptedException {
        assertTrue(t.done.await(5, TimeUnit.SECONDS), "turn " + t.name + " did not finish");
    }

    private void awaitIdle() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (!coordinator.getQueueDepths().isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
    }

    @Test
    @DisplayName("turns of one conversation run FIFO, each under its own lease, and every lease is released")
    void fifoUnderLease() throws Exception {
        List<Turn> turns = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            Turn t = new Turn("t" + i, log);
            turns.add(t);
            coordinator.submitInOrder("conv1", t);
        }
        for (Turn t : turns) {
            await(t);
        }
        awaitIdle();
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            expected.add("t" + i);
            assertNotNull(turns.get(i).lease.get(), "lease bound to the task before it ran");
        }
        assertEquals(expected, log);
        assertEquals(20, leases.released.size());
        assertEquals(20, coordinator.getTotalProcessed());
        assertEquals(0, runtime.plainCallbacks.get(),
                "every turn, including those scheduled from a completion callback, must be submitted as a turn (virtual thread)");
    }

    @Test
    @DisplayName("D2: a lease the manager lets go is handed to the next queued turn instead of being released and re-acquired")
    void leaseIsHandedToTheNextQueuedTurn() throws Exception {
        leases.handOverAllowed = true;
        CountDownLatch gate = new CountDownLatch(1);
        Turn first = new Turn("first", log) {
            @Override
            public Void call() {
                try {
                    gate.await(5, TimeUnit.SECONDS); // the others queue up behind it
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return super.call();
            }
        };
        coordinator.submitInOrder("conv1", first);
        List<Turn> rest = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Turn t = new Turn("t" + i, log);
            rest.add(t);
            coordinator.submitInOrder("conv1", t);
        }
        gate.countDown();
        await(first);
        for (Turn t : rest) {
            await(t);
        }
        awaitIdle();
        assertEquals(List.of("first", "t0", "t1", "t2", "t3", "t4"), log);
        assertEquals(1, leases.acquired.get(), "one acquire for the whole queue");
        for (Turn t : rest) {
            assertSame(first.lease.get(), t.lease.get(), "each queued turn ran under the handed-over lease");
        }
        long deadline = System.currentTimeMillis() + 2000;
        while (leases.released.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(List.of(first.lease.get()), leases.released, "released once, after the last queued turn");
    }

    @Test
    @DisplayName("D2: a handed-over lease that no queued turn takes is released at once")
    void unclaimedHandoffIsReleased() throws Exception {
        leases.handOverAllowed = true;
        Turn only = new Turn("only", log);
        coordinator.submitInOrder("conv1", only);
        await(only);
        awaitIdle();
        long deadline = System.currentTimeMillis() + 2000;
        while (leases.released.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(1, leases.released.size());
        assertEquals(1, leases.handedOver.size());
    }

    @Test
    @DisplayName("a turn waiting for its lease is submitted under its enqueuer's org binding, wherever the lease arrives (plan §6.3)")
    void aTurnWaitingForItsLeaseKeepsItsEnqueuersBinding() throws Exception {
        leases.grantImmediately = false;
        Turn turn = new Turn("bound", log);
        OrgContext.callAs(OrgId.DEFAULT, () -> {
            coordinator.submitInOrder("conv-org", turn);
            return null;
        });
        assertEquals(1, leases.pending.size());

        // the lease arrives on an unbound thread
        leases.pending.get(0).complete(leases.handle("c.conv-org"));
        await(turn);

        assertEquals(List.of(Optional.of(OrgId.DEFAULT)), runtime.boundAtSubmission);
        assertEquals("conv-org", turn.lease.get().conversationId(), "the lease reached the original task");
    }

    @Test
    @DisplayName("a lease that does not come in time discards the turn as busy — not dead-lettered — and the queue moves on")
    void acquireTimeoutDiscardsWithoutDeadLetter() throws Exception {
        leases.grantImmediately = false;
        Turn first = new Turn("first", log);
        Turn second = new Turn("second", log);
        coordinator.submitInOrder("conv1", first);
        coordinator.submitInOrder("conv1", second);
        assertEquals(1, leases.pending.size(), "only the head waits for the lease");
        leases.pending.get(0).completeExceptionally(
                new LeaseUnavailableException(LeaseUnavailableException.Reason.TIMEOUT, "nodeB", "held by nodeB"));
        await(first);
        assertInstanceOf(LeaseUnavailableException.class, first.discarded.get());
        assertTrue(log.isEmpty(), "the discarded turn never ran");
        assertTrue(store.entries.isEmpty(), "input never consumed — no dead letter");
        // the next queued turn now asks for the lease
        long deadline = System.currentTimeMillis() + 2000;
        while (leases.pending.size() < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        leases.pending.get(1).complete(leases.handle("c.conv1"));
        await(second);
        assertEquals(List.of("second"), log);
    }

    @Test
    @DisplayName("shutdown: turns waiting for their lease are discarded at once (409, no dead letter); leases go back after the drain")
    void shutdownAnswersWaitersAndReleasesLeases() throws Exception {
        leases.grantImmediately = false;
        Turn first = new Turn("first", log);
        Turn second = new Turn("second", log);
        coordinator.submitInOrder("conv1", first);
        coordinator.submitInOrder("conv1", second);

        coordinator.beginShutdown();

        await(first);
        await(second);
        assertInstanceOf(LeaseUnavailableException.class, first.discarded.get());
        assertInstanceOf(LeaseUnavailableException.class, second.discarded.get(),
                "the turn queued behind it must not wait for a lease either");
        assertTrue(log.isEmpty(), "neither turn ran");
        assertTrue(store.entries.isEmpty(), "their input was never consumed — no dead letters");
        assertFalse(leases.releasedAll, "held leases stay held while the drain runs");

        coordinator.completeShutdown();
        assertTrue(leases.releasedAll);
    }

    @Test
    @DisplayName("a runtime rejection after the lease came dead-letters the turn, tells it, releases the lease")
    void rejectionAfterLeaseDeadLettersAndDiscards() throws Exception {
        runtime.reject = true;
        Turn t = new Turn("t", log);
        coordinator.submitInOrder("conv1", t);
        await(t);
        assertInstanceOf(RejectedExecutionException.class, t.discarded.get());
        assertEquals(1, store.entries.size());
        assertEquals("t", store.entries.get(0).turn().get("input"), "the turn descriptor travels with the dead letter");
        assertEquals(1, leases.released.size());
        awaitIdle();
        assertTrue(coordinator.getQueueDepths().isEmpty());
    }

    @Test
    @DisplayName("a turn that fails after it started is dead-lettered once and its lease released")
    void failureDeadLettersAndReleases() throws Exception {
        Turn t = new Turn("boom", log);
        t.failWith = new IllegalStateException("LLM said 500");
        coordinator.submitInOrder("conv1", t);
        await(t);
        awaitIdle();
        assertEquals(1, store.entries.size());
        assertEquals("LLM said 500", store.entries.get(0).error());
        assertEquals(1, leases.released.size());
        assertEquals(1, coordinator.getTotalDeadLettered());
        assertTrue(store.entries.get(0).isReplayable());
    }

    @Test
    @DisplayName("a turn stopped by a lost lease is dead-lettered as lease-lost with its token — shared and node-local alike")
    void leaseLostReasonComesFromTheTurn() throws Exception {
        Turn t = new Turn("lost", log);
        t.why = Map.of("reason", "lease-lost", "fence", 41L);
        t.failWith = new IllegalStateException("lease-lost: this node lost the lease");
        coordinator.submitInOrder("conv1", t);
        await(t);
        awaitIdle();
        assertEquals(DeadLetterEntry.REASON_LEASE_LOST, store.entries.get(0).reason());
        assertEquals(Map.of("token", 41L), store.entries.get(0).fence());

        store.down = true;
        Turn local = new Turn("lost2", log);
        local.why = Map.of("reason", "fenced", "fence", 5L, "storedFence", 9L);
        local.failWith = new IllegalStateException("refused");
        coordinator.submitInOrder("conv2", local);
        await(local);
        awaitIdle();
        DeadLetterEntry kept = coordinator.getDeadLetters().stream().filter(e -> e.id().startsWith("local-")).findFirst().orElseThrow();
        assertEquals(DeadLetterEntry.REASON_FENCED, kept.reason());
        assertEquals(Map.of("token", 5L, "storedFence", 9L), kept.fence());
    }

    @Test
    @DisplayName("a dead letter kept locally is announced with the id it was recorded under, not read back from the ring")
    void localDeadLetterAnnouncedWithItsOwnId() throws Exception {
        // A ring that keeps nothing: reading the last entry back finds none (or, under
        // concurrent failures, another one), while the id recorded is still the right
        // one.
        var noRing = new ClusterConversationCoordinator(runtime, new SimpleMeterRegistry(), leases, store, connections,
                mock(ClusterPresence.class), 10_000, 0, Duration.ofSeconds(45));
        List<DeadLetterEntry> announced = new CopyOnWriteArrayList<>();
        noRing.onDeadLetter(announced::add);
        store.down = true;
        Turn t = new Turn("boom", log);
        t.failWith = new IllegalStateException("x");
        noRing.submitInOrder("conv1", t);
        await(t);
        long deadline = System.currentTimeMillis() + 5_000;
        while (announced.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(1, announced.size());
        assertNotNull(announced.get(0).id());
        assertTrue(announced.get(0).id().startsWith("local-"));
    }

    @Test
    @DisplayName("dead letters fall back to the node-local ring while the stream is unavailable")
    void deadLetterFallsBackWhenStreamDown() throws Exception {
        store.down = true;
        Turn t = new Turn("boom", log);
        t.failWith = new IllegalStateException("x");
        coordinator.submitInOrder("conv1", t);
        await(t);
        awaitIdle();
        List<DeadLetterEntry> entries = coordinator.getDeadLetters();
        assertEquals(1, entries.size());
        assertTrue(entries.get(0).id().startsWith("local-"));
        assertTrue(coordinator.discardDeadLetter(entries.get(0).id()));
    }

    @Test
    @DisplayName("a dead letter on the shared stream is redacted like the node-local ring's")
    void deadLetterOnTheStreamIsRedacted() throws Exception {
        // Assembled at runtime: a literal in this shape trips the repository's secret
        // scan.
        String key = "sk-" + "abcdefghij" + "1234567890" + "abcdef";
        List<DeadLetterEntry> announced = new CopyOnWriteArrayList<>();
        coordinator.onDeadLetter(announced::add);
        Turn t = new Turn("boom", log);
        t.failWith = new IllegalStateException("401 calling provider with key " + key);
        coordinator.submitInOrder("conv1", t);
        await(t);
        awaitIdle();
        long deadline = System.currentTimeMillis() + 5_000;
        while ((store.entries.isEmpty() || announced.isEmpty()) && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(1, store.entries.size());
        String stored = store.entries.get(0).error();
        assertFalse(stored.contains(key), stored);
        assertTrue(stored.startsWith("401 calling provider with key "), stored);
        assertFalse(announced.get(0).error().contains(key), announced.get(0).error());
    }

    @Test
    @DisplayName("discard, replay-acknowledge and per-conversation purge act on the shared stream")
    void deadLetterAdmin() {
        store.append("conv1", "e1", 1, Map.of("input", "a", "agentId", "x"));
        store.append("conv2", "e2", 2, null);
        store.append("conv1", "e3", 3, null);
        assertEquals(3, coordinator.getDeadLetters().size());
        assertTrue(coordinator.discardDeadLetter("2"));
        assertFalse(coordinator.discardDeadLetter("2"));
        assertEquals(2, coordinator.purgeDeadLetters("conv1"));
        assertFalse(coordinator.replayDeadLetter("1"), "already purged");
        assertEquals(0, coordinator.getDeadLetters().size());
    }

    @Test
    @DisplayName("the lease is never requested while the submitting thread holds a queue monitor long enough to matter")
    void submitReturnsBeforeLeaseCompletes() {
        leases.grantImmediately = false;
        AtomicBoolean returned = new AtomicBoolean();
        coordinator.submitInOrder("conv1", new Turn("t", log));
        returned.set(true);
        assertTrue(returned.get());
        assertEquals(1, leases.pending.size(), "submit registered the acquire and returned without waiting for it");
    }

    @Test
    @DisplayName("with the in-memory lease manager the coordinator behaves like the single-node one")
    void localLeasesBehaveLikeInMemory() throws Exception {
        var local = new ClusterConversationCoordinator(runtime, new SimpleMeterRegistry(), new LocalLeaseManager(), store,
                mock(NatsConnectionManager.class), mock(ClusterPresence.class), 10_000, 1000, Duration.ofSeconds(1));
        Turn a = new Turn("a", log);
        Turn b = new Turn("b", log);
        local.submitInOrder("c", a);
        local.submitInOrder("c", b);
        await(a);
        await(b);
        assertEquals(List.of("a", "b"), log);
        assertNull(a.lease.get().fence());
    }

    @Test
    @DisplayName("dead letters kept locally while NATS was down move to the shared stream on reconnect")
    void localDeadLettersAreForwardedOnReconnect() throws Exception {
        store.down = true;
        Turn failing = new Turn("boom", log);
        failing.failWith = new IllegalStateException("x");
        coordinator.submitInOrder("conv-local", failing);
        await(failing);
        awaitIdle();
        assertTrue(coordinator.getDeadLetters().get(0).id().startsWith("local-"), "kept node-locally while NATS is down");

        assertEquals(0, coordinator.forwardLocalDeadLetters(), "nothing moves while the stream is still unreachable");
        store.down = false;
        assertEquals(1, coordinator.forwardLocalDeadLetters());

        assertEquals(1, store.entries.size(), "now in the shared stream");
        List<DeadLetterEntry> listed = coordinator.getDeadLetters();
        assertEquals(1, listed.size(), "and no longer kept locally");
        assertFalse(listed.get(0).id().startsWith("local-"));
    }

    /**
     * A node cut off from NATS during a GDPR erasure missed the stop and the shared
     * purge; forwarding its local copy afterwards re-published the erased input.
     */
    @Test
    @DisplayName("a local dead letter of a conversation that no longer exists is discarded, not forwarded")
    @SuppressWarnings("unchecked")
    void localDeadLetterOfAnErasedConversationIsDiscarded() throws Exception {
        store.down = true;
        Turn failing = new Turn("boom", log);
        failing.failWith = new IllegalStateException("x");
        coordinator.submitInOrder("conv-erased", failing);
        await(failing);
        awaitIdle();
        Instance<IConversationMemoryStore> memory = mock(Instance.class);
        IConversationMemoryStore memoryStore = mock(IConversationMemoryStore.class);
        when(memory.isResolvable()).thenReturn(true);
        when(memory.get()).thenReturn(memoryStore);
        when(memoryStore.getConversationState("conv-erased")).thenReturn(null);
        // No document either: this is a missing conversation, not just a missing state.
        when(memoryStore.loadConversationMemorySnapshot("conv-erased")).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        coordinator.memoryStore = memory;

        store.down = false;
        assertEquals(0, coordinator.forwardLocalDeadLetters());

        assertTrue(store.entries.isEmpty(), "the erased turn must not reach the shared stream");
        assertTrue(coordinator.getDeadLetters().isEmpty(), "nor stay on this node");
    }

    @Test
    @DisplayName("a local dead letter whose conversation cannot be checked stays on this node, not published")
    @SuppressWarnings("unchecked")
    void localDeadLetterIsKeptWhenTheStoreCannotBeChecked() throws Exception {
        store.down = true;
        Turn failing = new Turn("boom", log);
        failing.failWith = new IllegalStateException("x");
        coordinator.submitInOrder("conv-unknown", failing);
        await(failing);
        awaitIdle();
        Instance<IConversationMemoryStore> memory = mock(Instance.class);
        IConversationMemoryStore memoryStore = mock(IConversationMemoryStore.class);
        when(memory.isResolvable()).thenReturn(true);
        when(memory.get()).thenReturn(memoryStore);
        when(memoryStore.getConversationState("conv-unknown")).thenThrow(new IllegalStateException("database not back yet"));
        coordinator.memoryStore = memory;

        store.down = false;
        assertEquals(0, coordinator.forwardLocalDeadLetters());

        assertTrue(store.entries.isEmpty(), "an erased turn may be among them: nothing is published while the store cannot say");
        assertEquals(1, coordinator.getDeadLetters().size(), "and the entry is not lost");
    }

    // ---- the shared erasure marker ----

    @SuppressWarnings("unchecked")
    private static Instance<ErasureTombstones> instanceOf(ErasureTombstones tombstones) {
        Instance<ErasureTombstones> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(tombstones);
        return instance;
    }

    private static ErasureTombstones sharedTombstones() {
        return new ErasureTombstones(new InMemorySharedKv("ERASED", Duration.ofDays(7)));
    }

    /**
     * A dead letter kept on this node while NATS was down; NATS is back on return.
     */
    private void keepLocally(String conversationId) throws Exception {
        store.down = true;
        Turn failing = new Turn("boom", log);
        failing.failWith = new IllegalStateException("x");
        coordinator.submitInOrder(conversationId, failing);
        await(failing);
        awaitIdle();
        store.down = false;
    }

    /**
     * The erasure purges the shared stream and only later deletes the snapshot: in
     * between, the conversation still "exists", which is when a reconnecting node
     * used to publish its local copy of the erased turn.
     */
    @Test
    @DisplayName("a local dead letter of a conversation marked as erased is discarded even while its snapshot still exists")
    @SuppressWarnings("unchecked")
    void markedConversationIsNotForwardedWhileItsSnapshotStillExists() throws Exception {
        keepLocally("conv-condemned");
        Instance<IConversationMemoryStore> memory = mock(Instance.class);
        IConversationMemoryStore memoryStore = mock(IConversationMemoryStore.class);
        when(memory.isResolvable()).thenReturn(true);
        when(memory.get()).thenReturn(memoryStore);
        when(memoryStore.getConversationState("conv-condemned")).thenReturn(ConversationState.READY);
        coordinator.memoryStore = memory;
        var tombstones = sharedTombstones();
        tombstones.mark("conv-condemned");
        coordinator.erasureTombstones = instanceOf(tombstones);

        assertEquals(0, coordinator.forwardLocalDeadLetters());

        assertTrue(store.entries.isEmpty(), "the erased turn must not reach the shared stream");
        assertTrue(coordinator.getDeadLetters().isEmpty(), "nor stay on this node");
    }

    @Test
    @DisplayName("a conversation that is not marked is forwarded as before")
    void unmarkedConversationIsForwarded() throws Exception {
        keepLocally("conv-fine");
        coordinator.erasureTombstones = instanceOf(sharedTombstones());

        assertEquals(1, coordinator.forwardLocalDeadLetters());

        assertEquals(1, store.entries.size());
    }

    @Test
    @DisplayName("a dead letter stays on the node while the erasure marker cannot be read")
    void unreadableMarkerKeepsTheDeadLetter() throws Exception {
        keepLocally("conv-unsure");
        var tombstones = mock(ErasureTombstones.class);
        when(tombstones.isMarked("conv-unsure")).thenThrow(new ClusterUnavailableException("kv down"));
        coordinator.erasureTombstones = instanceOf(tombstones);

        assertEquals(0, coordinator.forwardLocalDeadLetters());

        assertTrue(store.entries.isEmpty(), "nothing is published while the marker cannot say");
        assertEquals(1, coordinator.getDeadLetters().size(), "and the entry is not lost");
    }

    @Test
    @DisplayName("an erasure that lands between the check and the publish purges the published copy again")
    void erasureDuringPublishPurgesAgain() throws Exception {
        keepLocally("conv-racing");
        var tombstones = sharedTombstones();
        coordinator.erasureTombstones = instanceOf(tombstones);
        // The erasure's marker lands just after the forwarding node looked, and its
        // shared purge had already run: only a second look after the publish catches
        // it.
        store.afterAppend = () -> tombstones.mark("conv-racing");

        coordinator.forwardLocalDeadLetters();

        assertTrue(store.entries.isEmpty(), "the published copy of an erased turn is purged again");
        assertTrue(coordinator.getDeadLetters().isEmpty());
    }

    @Test
    @DisplayName("a failed purge after the publish does not escape, and the published copy is purged on the next attempt")
    void failedPurgeAfterPublishIsRetried() throws Exception {
        keepLocally("conv-racing");
        var tombstones = sharedTombstones();
        coordinator.erasureTombstones = instanceOf(tombstones);
        store.afterAppend = () -> tombstones.mark("conv-racing");
        store.failPurge = true;

        assertDoesNotThrow(() -> coordinator.forwardLocalDeadLetters());
        assertEquals(1, store.entries.size(), "the erased turn is still published: the purge failed");

        store.failPurge = false;
        coordinator.forwardLocalDeadLetters();

        assertTrue(store.entries.isEmpty(), "the retry purges it");
    }

    @Test
    @DisplayName("a marker that cannot be read after the publish keeps the verification pending until it can")
    void unreadableMarkerAfterPublishIsRetried() throws Exception {
        keepLocally("conv-racing");
        var tombstones = mock(ErasureTombstones.class);
        // readable before the publish, unreadable right after it, erased by the time it
        // can be read again
        when(tombstones.isMarked("conv-racing")).thenReturn(false).thenThrow(new ClusterUnavailableException("kv down")).thenReturn(true);
        coordinator.erasureTombstones = instanceOf(tombstones);

        coordinator.forwardLocalDeadLetters();
        assertEquals(1, store.entries.size(), "published, and its erasure could not be checked");

        coordinator.forwardLocalDeadLetters();

        assertTrue(store.entries.isEmpty(), "the later look found the erasure and purged");
    }

    @Test
    @DisplayName("erasing a conversation's dead letters writes the marker before it purges the shared stream")
    void purgeMarksBeforePurging() throws Exception {
        var order = new ArrayList<String>();
        var tombstones = mock(ErasureTombstones.class);
        doAnswer(inv -> order.add("mark")).when(tombstones).mark("conv-1");
        store.entries.add(new DeadLetterEntry("1", "conv-1", "e", 1L, "{}", Map.of(), null, "n", null));
        var recording = new ListStore() {
            @Override
            public int purgeConversation(String conversationId) {
                order.add("purge");
                return super.purgeConversation(conversationId);
            }
        };
        recording.entries.addAll(store.entries);
        var erasing = new ClusterConversationCoordinator(runtime, new SimpleMeterRegistry(), leases, recording, connections,
                mock(ClusterPresence.class), 10_000, 1000, Duration.ofSeconds(45));
        erasing.erasureTombstones = instanceOf(tombstones);

        assertEquals(1, erasing.purgeDeadLetters("conv-1"));

        assertEquals(List.of("mark", "purge"), order);
    }

    @Test
    @DisplayName("if the marker cannot be written the shared stream is still purged, and the cascade is told")
    void failedMarkerStillPurgesAndReports() throws Exception {
        store.entries.add(new DeadLetterEntry("1", "conv-1", "e", 1L, "{}", Map.of(), null, "n", null));
        var tombstones = mock(ErasureTombstones.class);
        doThrow(new ClusterUnavailableException("kv down")).when(tombstones).mark("conv-1");
        coordinator.erasureTombstones = instanceOf(tombstones);

        assertThrows(ClusterUnavailableException.class, () -> coordinator.purgeDeadLetters("conv-1"));

        assertTrue(store.entries.isEmpty(), "the purge ran regardless");
    }

    @Test
    @DisplayName("a legacy conversation that stores no state still exists, so its dead letter is forwarded")
    @SuppressWarnings("unchecked")
    void stateLessLegacyConversationStillForwards() throws Exception {
        store.down = true;
        Turn failing = new Turn("boom", log);
        failing.failWith = new IllegalStateException("x");
        coordinator.submitInOrder("conv-legacy", failing);
        await(failing);
        awaitIdle();
        Instance<IConversationMemoryStore> memory = mock(Instance.class);
        IConversationMemoryStore memoryStore = mock(IConversationMemoryStore.class);
        when(memory.isResolvable()).thenReturn(true);
        when(memory.get()).thenReturn(memoryStore);
        when(memoryStore.getConversationState("conv-legacy")).thenReturn(null); // no state stored
        when(memoryStore.loadConversationMemorySnapshot("conv-legacy")).thenReturn(new ConversationMemorySnapshot());
        coordinator.memoryStore = memory;

        store.down = false;
        assertEquals(1, coordinator.forwardLocalDeadLetters());

        assertEquals(1, store.entries.size());
    }

    @Test
    @DisplayName("a turn whose lease binding throws is answered, its lease released, and the queue behind it still runs")
    void bindFailureDoesNotWedgeTheConversation() throws Exception {
        Turn broken = new Turn("broken", log) {
            @Override
            public void bindLease(LeaseHandle l) {
                throw new IllegalStateException("bind failed");
            }
        };
        Turn next = new Turn("next", log);
        coordinator.submitInOrder("conv1", broken);
        coordinator.submitInOrder("conv1", next);
        await(broken);
        await(next);
        awaitIdle();
        assertInstanceOf(IllegalStateException.class, broken.discarded.get(), "the caller is answered");
        assertEquals(List.of("next"), log, "the turn behind it ran");
        assertEquals(2, leases.released.size(), "both leases went back");
        assertTrue(coordinator.getQueueDepths().isEmpty());
    }

    @Test
    @DisplayName("paging past a local dead letter never repeats one — even when the cursor entry is gone")
    void localDeadLettersPage() throws Exception {
        store.down = true;
        for (int i = 0; i < 3; i++) {
            Turn t = new Turn("boom" + i, log);
            t.failWith = new IllegalStateException("x" + i);
            coordinator.submitInOrder("conv" + i, t);
            await(t);
        }
        awaitIdle();
        List<DeadLetterEntry> first = coordinator.getDeadLetters(2, null);
        assertEquals(2, first.size());
        String cursor = first.get(1).id();
        List<DeadLetterEntry> second = coordinator.getDeadLetters(2, cursor);
        assertEquals(1, second.size(), "only the entry after the cursor: " + second);
        assertFalse(first.stream().anyMatch(e -> e.id().equals(second.get(0).id())), "no entry on two pages");

        assertTrue(coordinator.discardDeadLetter(cursor));
        assertEquals(second, coordinator.getDeadLetters(2, cursor), "a discarded cursor still pages from where it was");
    }

    @Test
    @DisplayName("two local dead letters recorded concurrently keep id order in the ring, so a cursor skips neither")
    void concurrentLocalDeadLettersPageInIdOrder() throws Exception {
        CountDownLatch slowEntered = new CountDownLatch(1);
        CountDownLatch releaseSlow = new CountDownLatch(1);
        // Describing the failed turn is the work between "this failure starts
        // recording"
        // and "its entry is in the ring"; holding it open lets a second failure finish
        // first, the interleaving that put local-2 ahead of local-1 in CI.
        Turn slow = new Turn("slow", log) {
            @Override
            public Map<String, Object> describe() {
                slowEntered.countDown();
                try {
                    // An AssertionError escapes describe(task), which catches only
                    // RuntimeException, and fails the test through slowId.get().
                    assertTrue(releaseSlow.await(5, TimeUnit.SECONDS), "the slow failure was not released after the fast one");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    fail("the slow failure was interrupted before it was released");
                }
                return super.describe();
            }
        };
        ExecutorService recorder = Executors.newSingleThreadExecutor();
        try {
            Future<String> slowId = recorder.submit(() -> coordinator.recordLocalDeadLetter("conv-slow", new IllegalStateException("slow"), slow));
            assertTrue(slowEntered.await(5, TimeUnit.SECONDS), "the slow failure started recording");
            coordinator.recordLocalDeadLetter("conv-fast", new IllegalStateException("fast"), new Turn("fast", log));
            releaseSlow.countDown();
            slowId.get(5, TimeUnit.SECONDS);
        } finally {
            releaseSlow.countDown();
            recorder.shutdownNow();
        }

        List<DeadLetterEntry> first = coordinator.getDeadLetters(1, null);
        assertEquals(1, first.size());
        List<DeadLetterEntry> second = coordinator.getDeadLetters(1, first.get(0).id());
        assertEquals(1, second.size(), "the entry after the cursor is not skipped: first page " + first + ", ring "
                + coordinator.getDeadLetters());
        assertNotEquals(first.get(0).id(), second.get(0).id());
    }
    @Test
    @DisplayName("a dead letter that fails over locally while NATS is connected is forwarded shortly, not only at the next reconnect")
    void localDeadLetterIsRetriedWhileConnected() throws Exception {
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        List<Runnable> scheduled = new CopyOnWriteArrayList<>();
        when(scheduler.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class))).thenAnswer(inv -> {
            scheduled.add(inv.getArgument(0));
            return null;
        });
        when(connections.scheduler()).thenReturn(scheduler);
        store.down = true;
        Turn failing = new Turn("boom", log);
        failing.failWith = new IllegalStateException("x");
        coordinator.submitInOrder("conv-retry", failing);
        await(failing);
        awaitIdle();
        assertEquals(1, scheduled.size(), "a retry is scheduled when a dead letter stays local");

        store.down = false;
        scheduled.forEach(Runnable::run);
        assertEquals(1, store.entries.size(), "forwarded to the shared stream without waiting for a reconnect");
        assertTrue(coordinator.getDeadLetters().stream().noneMatch(e -> e.id().startsWith("local-")));
    }
}
