/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.cluster.lease;

import ai.labs.eddi.engine.cluster.ClusterConfig;
import ai.labs.eddi.engine.cluster.ClusterUnavailableException;
import ai.labs.eddi.engine.cluster.ISharedKv;
import ai.labs.eddi.engine.cluster.InMemorySharedKv;
import ai.labs.eddi.engine.cluster.NodeIdentity;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("KvLeaseManager")
class KvLeaseManagerTest {

    /**
     * How long a renewal pass whose outcome the test asserts may take: a loaded
     * runner can stall the I/O executor past the one-heartbeat budget of the real
     * tick.
     */
    private static final Duration RENEWALS_DONE = Duration.ofSeconds(10);

    /**
     * Core NATS between the managers sharing it: broadcasts reach every manager,
     * addressed notifications only the manager of the node they name.
     */
    static final class Bus implements KvLeaseManager.LeaseNotifier {
        final List<Consumer<String>> listeners = new CopyOnWriteArrayList<>();
        final Map<String, KvLeaseManager.AddressedListener> nodes = new ConcurrentHashMap<>();
        final AtomicInteger broadcasts = new AtomicInteger();
        final Map<String, AtomicInteger> releasesTo = new ConcurrentHashMap<>();
        volatile boolean deliver = true;

        @Override
        public void publishReleased(String key) {
            broadcasts.incrementAndGet();
            if (deliver) {
                listeners.forEach(l -> l.accept(key));
            }
        }

        @Override
        public void onReleased(Consumer<String> listener) {
            listeners.add(listener);
        }

        @Override
        public void publishReleasedTo(String toNode, String key, long deleteRevision) {
            releasesTo.computeIfAbsent(toNode, n -> new AtomicInteger()).incrementAndGet();
            KvLeaseManager.AddressedListener listener = nodes.get(toNode);
            if (deliver && listener != null) {
                listener.released(key, deleteRevision);
            }
        }

        @Override
        public void publishWaiting(String toNode, String key, String fromNode) {
            KvLeaseManager.AddressedListener listener = nodes.get(toNode);
            if (deliver && listener != null) {
                listener.waiting(key, fromNode);
            }
        }

        @Override
        public void onAddressed(String nodeId, KvLeaseManager.AddressedListener listener) {
            nodes.put(nodeId, listener);
        }

        int releasesTo(String node) {
            AtomicInteger n = releasesTo.get(node);
            return n == null ? 0 : n.get();
        }
    }

    static final class View implements KvLeaseManager.ClusterView {
        volatile boolean connected = true;
        volatile boolean degraded;
        volatile boolean presenceDown;
        volatile boolean duplicate;
        final Map<String, String> live = new ConcurrentHashMap<>();

        @Override
        public boolean isConnected() {
            return connected;
        }

        @Override
        public boolean isDegraded() {
            return degraded;
        }

        @Override
        public Optional<String> liveBoot(String nodeId) {
            if (presenceDown) {
                throw new ClusterUnavailableException("presence bucket unreachable");
            }
            return Optional.ofNullable(live.get(nodeId));
        }

        @Override
        public boolean isDuplicateNode() {
            return duplicate;
        }

        /** Presence has settled this node's id; true unless a test says otherwise. */
        volatile boolean identityConfirmed = true;

        @Override
        public boolean isNodeIdentityConfirmed() {
            return identityConfirmed && !duplicate;
        }
    }

    private ScheduledExecutorService scheduler;
    private ExecutorService io;
    private InMemorySharedKv kv;
    private Bus bus;
    private View view;
    private ClusterConfig config;

    @BeforeEach
    void setUp() {
        scheduler = Executors.newScheduledThreadPool(2);
        io = Executors.newCachedThreadPool();
        kv = new InMemorySharedKv("LEASES", Duration.ofSeconds(20));
        bus = new Bus();
        view = new View();
        config = ClusterConfig.defaults().withMessagingType("nats")
                .withLeaseTimings(Duration.ofMillis(400), Duration.ofMillis(100), Duration.ofSeconds(5));
    }

    @AfterEach
    void tearDown() {
        scheduler.shutdownNow();
        io.shutdownNow();
    }

    private KvLeaseManager manager(String node, String boot) {
        return manager(kv, node, boot);
    }

    private KvLeaseManager manager(ISharedKv store, String node, String boot) {
        view.live.put(node, boot);
        return new KvLeaseManager(store, new NodeIdentity(node, boot), config, scheduler, io, bus, view, new SimpleMeterRegistry());
    }

    private static LeaseHandle get(CompletionStage<LeaseHandle> stage) throws Exception {
        return stage.toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Test
    @DisplayName("a free lease is granted with the KV revision as fencing token")
    void freeLeaseIsGrantedWithFence() throws Exception {
        KvLeaseManager a = manager("a", "a1");
        LeaseHandle lease = get(a.acquire("conv1", Duration.ofSeconds(1)));
        assertNotNull(lease.fence());
        assertEquals("conv1", lease.conversationId());
        assertEquals(1, a.heldCount());
        assertEquals("a", a.peek("conv1").orElseThrow().node());
        a.release(lease);
        assertEquals(0, a.heldCount());
        assertTrue(a.peek("conv1").isEmpty());
    }

    @Test
    @DisplayName("confirmHeld asks the bucket: true while the key is this lease, false once it was taken over or released")
    void confirmHeldAsksTheBucket() throws Exception {
        KvLeaseManager a = manager("a", "a1");
        KvLeaseManager b = manager("b", "b1");
        LeaseHandle first = get(a.acquire("conv1", Duration.ofSeconds(1)));
        assertTrue(first.confirmHeld());

        // an administrator force-releases it and b takes it before a's heartbeat
        // notices
        long revision = kv.getConsistent("c.conv1").orElseThrow().revision();
        assertTrue(kv.delete("c.conv1", revision));
        LeaseHandle second = get(b.acquire("conv1", Duration.ofSeconds(1)));
        assertFalse(first.confirmHeld(), "the key holds b's lease now");
        assertTrue(second.confirmHeld());

        b.release(second);
        assertFalse(second.confirmHeld(), "a released lease is never confirmed");
    }

    @Test
    @DisplayName("liftFence only ever raises the fence, and leaves the renewal revision alone")
    void liftFenceOnlyRaises() throws Exception {
        KvLeaseManager a = manager("a", "a1");
        LeaseHandle lease = get(a.acquire("conv1", Duration.ofSeconds(1)));
        long acquired = lease.fence();
        lease.liftFence(acquired + 413);
        assertEquals(acquired + 413, lease.fence());
        lease.liftFence(acquired);
        assertEquals(acquired + 413, lease.fence(), "never lowered");
        assertTrue(lease.confirmHeld(), "the KV value is untouched by the lift");
        assertFalse(lease.fenceEstablished(), "a lifted fence is not established until it is put on the conversation");
        lease.establishFence();
        assertTrue(lease.fenceEstablished());
        lease.liftFence(acquired + 500);
        assertFalse(lease.fenceEstablished(), "a later lift needs establishing again");
        a.release(lease);
        assertTrue(a.peek("conv1").isEmpty(), "the release deletes at the KV revision, not at the lifted fence");
    }

    @Test
    @DisplayName("a held lease parks the second node, which wakes on the release notification with a larger fence")
    void contendedLeaseWakesOnRelease() throws Exception {
        KvLeaseManager a = manager("a", "a1");
        KvLeaseManager b = manager("b", "b1");
        LeaseHandle first = get(a.acquire("conv1", Duration.ofSeconds(1)));
        var waiting = b.acquire("conv1", Duration.ofSeconds(5)).toCompletableFuture();
        Thread.sleep(50);
        assertFalse(waiting.isDone(), "b must wait while a holds the lease");
        long releasedAt = System.nanoTime();
        a.release(first);
        LeaseHandle second = waiting.get(5, TimeUnit.SECONDS);
        // The poll interval is ttl/4 = 100 ms ± jitter; the notification makes it
        // immediate.
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - releasedAt) < 80, "woken by the notification, not the poll");
        assertTrue(second.fence() > first.fence(), "fencing tokens only grow");
    }

    @Test
    @DisplayName("without a notification the waiter still gets the lease once it is released (poll)")
    void pollWakesWithoutNotification() throws Exception {
        bus.deliver = false;
        KvLeaseManager a = manager("a", "a1");
        KvLeaseManager b = manager("b", "b1");
        LeaseHandle first = get(a.acquire("conv1", Duration.ofSeconds(1)));
        var waiting = b.acquire("conv1", Duration.ofSeconds(5)).toCompletableFuture();
        a.release(first);
        assertNotNull(waiting.get(2, TimeUnit.SECONDS).fence());
    }

    @Test
    @DisplayName("a crashed holder's lease expires on the server and the waiter takes it")
    void crashedHolderExpires() throws Exception {
        AtomicReference<Long> now = new AtomicReference<>(0L);
        InMemorySharedKv clocked = new InMemorySharedKv("LEASES", Duration.ofMillis(400), now::get);
        KvLeaseManager a = manager(clocked, "a", "a1");
        KvLeaseManager b = manager(clocked, "b", "b1");
        get(a.acquire("conv1", Duration.ofSeconds(1)));
        // a "crashes": it never heartbeats and never releases (start() is not called)
        var waiting = b.acquire("conv1", Duration.ofSeconds(5)).toCompletableFuture();
        Thread.sleep(150);
        assertFalse(waiting.isDone());
        now.set(1_000L); // server-side TTL passed
        assertNotNull(waiting.get(3, TimeUnit.SECONDS).fence());
    }

    @Test
    @DisplayName("a holder whose presence is gone (dead node) is taken over at once")
    void deadHolderIsTakenOver() throws Exception {
        // A lease written long ago by a node that is not present any more.
        String stale = "{\"node\":\"ghost\",\"boot\":\"g1\",\"since\":1}";
        OptionalLong rev = kv.create("c.conv1", stale.getBytes(StandardCharsets.UTF_8));
        assertTrue(rev.isPresent());
        KvLeaseManager b = manager("b", "b1");
        LeaseHandle lease = get(b.acquire("conv1", Duration.ofSeconds(2)));
        assertTrue(lease.wasTakenOver());
        assertTrue(lease.fence() > rev.getAsLong());
    }

    @Test
    @DisplayName("a live holder with the boot it registered in presence is never taken over")
    void liveHolderIsNotTakenOver() throws Exception {
        KvLeaseManager a = manager("a", "a1");
        KvLeaseManager b = manager("b", "b1");
        get(a.acquire("conv1", Duration.ofSeconds(1)));
        var waiting = b.acquire("conv1", Duration.ofMillis(300)).toCompletableFuture();
        ExecutionException e = assertThrows(ExecutionException.class, () -> waiting.get(3, TimeUnit.SECONDS));
        LeaseUnavailableException cause = assertInstanceOf(LeaseUnavailableException.class, e.getCause());
        assertEquals(LeaseUnavailableException.Reason.TIMEOUT, cause.reason());
        assertEquals("a", cause.holderNode());
    }

    @Test
    @DisplayName("a lease taken over while held fires onLost at the next heartbeat")
    void heartbeatConflictFiresOnLost() throws Exception {
        KvLeaseManager a = manager("a", "a1");
        LeaseHandle lease = get(a.acquire("conv1", Duration.ofSeconds(1)));
        AtomicBoolean lost = new AtomicBoolean();
        lease.onLost(() -> lost.set(true));
        // Somebody else rewrote the key (e.g. it expired during a long GC pause and was
        // re-acquired).
        kv.delete("c.conv1");
        kv.create("c.conv1", "{\"node\":\"b\",\"boot\":\"b1\",\"since\":1}".getBytes(StandardCharsets.UTF_8));
        a.heartbeatAll(RENEWALS_DONE);
        assertTrue(lost.get());
        assertTrue(lease.isLost());
        assertEquals(0, a.heldCount());
    }

    @Test
    @DisplayName("a heartbeat that cannot reach NATS keeps the lease only until its validity (ttl - 2 x heartbeat) runs out")
    void heartbeatIoFailureKeepsLeaseOnlyUntilItsValidityRunsOut() throws Exception {
        // Rewritten: this test used to assert that an unreachable NATS never cost the
        // lease ("the DB fence decides"). That let a holder cut off from NATS run on
        // past the TTL while another node had taken the conversation over (review A1).
        InMemorySharedKv backing = new InMemorySharedKv("LEASES", Duration.ofSeconds(20));
        AtomicBoolean down = new AtomicBoolean();
        ISharedKv flaky = new FlakyKv(backing, down);
        // The renewal runs on this thread: on the shared pool, an I/O worker that
        // started it more than the 200 ms validity after the acquire found the lease
        // already expired and lost it before the first assertion.
        view.live.put("a", "a1");
        KvLeaseManager a = new KvLeaseManager(flaky, new NodeIdentity("a", "a1"), config, scheduler, Runnable::run, bus, view,
                new SimpleMeterRegistry());
        LeaseHandle lease = get(a.acquire("conv1", Duration.ofSeconds(1)));
        AtomicBoolean lostFired = new AtomicBoolean();
        lease.onLost(() -> lostFired.set(true));
        down.set(true);
        a.heartbeatAll(RENEWALS_DONE);
        assertFalse(lease.isLost(), "one missed renewal is within the margin");
        assertEquals(1, a.heldCount());
        // test config: ttl 400 ms, heartbeat 100 ms -> validity 200 ms
        Thread.sleep(250);
        assertTrue(lease.isLost(), "no renewal acknowledged for ttl - 2 x heartbeat: the lease cannot be trusted any more");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!lostFired.get() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertTrue(lostFired.get(), "the lost callbacks fire, so the turn is cancelled");
        assertEquals(0, a.heldCount());
    }

    @Test
    @DisplayName("a lease this process is still writing is not deleted as an orphan by another acquire of it")
    void inFlightWriteIsNotAnOrphan() throws Exception {
        CountDownLatch written = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        AtomicBoolean armed = new AtomicBoolean(true);
        InMemorySharedKv store = new InMemorySharedKv("LEASES", Duration.ofSeconds(20)) {
            @Override
            public OptionalLong create(String key, byte[] value) {
                OptionalLong revision = super.create(key, value);
                if (armed.compareAndSet(true, false)) {
                    // the write is in the bucket; its caller has not recorded it yet
                    written.countDown();
                    try {
                        proceed.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return revision;
            }
        };
        KvLeaseManager a = manager(store, "a", "a1");
        CompletableFuture<Optional<LeaseHandle>> first = CompletableFuture.supplyAsync(() -> a.tryAcquireKey("c.conv1"));
        assertTrue(written.await(5, TimeUnit.SECONDS));
        var second = a.acquire("conv1", Duration.ofSeconds(5)).toCompletableFuture();
        Thread.sleep(300); // the second acquire reads the in-flight lease meanwhile
        proceed.countDown();
        LeaseHandle h = first.get(5, TimeUnit.SECONDS).orElseThrow();
        assertEquals(h.fence(), store.get("c.conv1").map(ISharedKv.Versioned::revision).orElse(-1L),
                "the first acquire's lease is still the one in the bucket");
        assertFalse(second.isDone(), "the second acquire waits for it instead of taking the conversation");
        a.release(h);
        assertNotNull(second.get(5, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("the boot sweep deletes only this node's leases from an earlier boot")
    void bootSweepDeletesOnlyOwnStaleBoots() {
        kv.create("c.mine-old", "{\"node\":\"a\",\"boot\":\"old\",\"since\":1}".getBytes(StandardCharsets.UTF_8));
        kv.create("c.other", "{\"node\":\"b\",\"boot\":\"b1\",\"since\":1}".getBytes(StandardCharsets.UTF_8));
        KvLeaseManager a = manager("a", "new");
        kv.create("c.mine-current", "{\"node\":\"a\",\"boot\":\"new\",\"since\":1}".getBytes(StandardCharsets.UTF_8));
        a.sweepOwnStaleLeases();
        assertTrue(kv.get("c.mine-old").isEmpty());
        assertTrue(kv.get("c.other").isPresent());
        assertTrue(kv.get("c.mine-current").isPresent());
    }

    @Test
    @DisplayName("a node flagged as a duplicate id does not sweep its twin's leases, and sweeps once it no longer is")
    void duplicateNodeSkipsBootSweep() {
        kv.create("c.twin", "{\"node\":\"a\",\"boot\":\"twin\",\"since\":1}".getBytes(StandardCharsets.UTF_8));
        KvLeaseManager a = manager("a", "new");
        view.duplicate = true;
        a.sweepOwnStaleLeases();
        assertTrue(kv.get("c.twin").isPresent(), "a live twin's lease is not an earlier boot's");
        view.duplicate = false;
        a.sweepOwnStaleLeases();
        assertTrue(kv.get("c.twin").isEmpty(), "the skipped sweep runs on a later connect");
    }

    @Test
    @DisplayName("on a twin's first connect, before presence has settled the id, the sweep leaves the live twin's leases alone")
    void unconfirmedIdentityDefersBootSweep() {
        kv.create("c.twin", "{\"node\":\"a\",\"boot\":\"twin\",\"since\":1}".getBytes(StandardCharsets.UTF_8));
        KvLeaseManager a = manager("a", "new");
        view.identityConfirmed = false; // first connect: not yet flagged a duplicate, not yet confirmed
        a.sweepOwnStaleLeases();
        assertTrue(kv.get("c.twin").isPresent(), "an unconfirmed id must not sweep a lease that may be a live twin's");
        view.identityConfirmed = true; // presence took the id over from a dead predecessor
        a.sweepOwnStaleLeases();
        assertTrue(kv.get("c.twin").isEmpty(), "the deferred sweep runs once presence confirms the id");
    }

    @Test
    @DisplayName("after releasing to another node's waiter, the holder yields its next acquire for the handoff grace")
    void handoffGraceYieldsToOtherNode() throws Exception {
        config = ClusterConfig.defaults().withMessagingType("nats")
                .withLeaseTimings(Duration.ofSeconds(2), Duration.ofMillis(500), Duration.ofSeconds(5));
        // The grace (25 ms by default) runs on a clock the test moves by hand. On the
        // system clock, a runner that stalled the main or an I/O thread for longer than
        // the grace let a re-acquire before b, nobody released a, and b's wait timed
        // out.
        AtomicLong graceNow = new AtomicLong(TimeUnit.SECONDS.toNanos(1));
        view.live.put("a", "a1");
        view.live.put("b", "b1");
        KvLeaseManager a = new KvLeaseManager(kv, new NodeIdentity("a", "a1"), config, scheduler, io, bus, view,
                new SimpleMeterRegistry(), graceNow::get);
        KvLeaseManager b = new KvLeaseManager(kv, new NodeIdentity("b", "b1"), config, scheduler, io, bus, view,
                new SimpleMeterRegistry(), graceNow::get);
        LeaseHandle first = get(a.acquire("conv1", Duration.ofSeconds(1)));
        var bWaiting = b.acquire("conv1", Duration.ofSeconds(15)).toCompletableFuture();
        // wait until b has registered its waiter marker
        long deadline = System.currentTimeMillis() + 2000;
        while (kv.get("w.c.conv1").isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        assertTrue(kv.get("w.c.conv1").isPresent());
        bus.deliver = false; // let b win only through fairness, not luck
        a.release(first);
        var aAgain = a.acquire("conv1", Duration.ofSeconds(5)).toCompletableFuture();
        bus.deliver = true;
        bus.publishReleased("c.conv1");
        // The grace is frozen, so a holds back however long any thread stalls; the
        // timeout only bounds b's wake-up (or its poll fallback).
        LeaseHandle bLease = bWaiting.get(10, TimeUnit.SECONDS);
        assertNotNull(bLease);
        assertFalse(aAgain.isDone(), "a must not re-acquire ahead of the waiting node");
        graceNow.addAndGet(config.leaseHandoffGrace().toNanos() + 1); // the grace ends
        b.release(bLease);
        assertNotNull(aAgain.get(3, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("a handoff grace too long for nanoseconds still lets the release tell the waiting node")
    void handoffGraceBeyondNanosStillNotifiesWaiter() throws Exception {
        // ~1000 years: fits in milliseconds, overflows a long of nanoseconds.
        config.withLeaseHandoffGrace(Duration.ofDays(365L * 1000));
        KvLeaseManager a = manager("a", "a1");
        KvLeaseManager b = manager("b", "b1");
        LeaseHandle first = get(a.acquire("conv1", Duration.ofSeconds(1)));
        var bWaiting = b.acquire("conv1", Duration.ofSeconds(15)).toCompletableFuture();
        long deadline = System.currentTimeMillis() + 2000;
        while (kv.get("w.c.conv1").isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        assertTrue(kv.get("w.c.conv1").isPresent());
        assertDoesNotThrow(() -> a.release(first));
        assertEquals(1, bus.releasesTo("b"), "the waiting node is told the lease is free");
        assertNotNull(bWaiting.get(10, TimeUnit.SECONDS));
    }

    /**
     * {@code a}, whose I/O runs inline on the calling thread and whose grace clock
     * is {@code clock}, holding {@code c.conv1} while node {@code b} — no manager,
     * only its "waiting" notice — waits for it. Returns {@code a}'s lease.
     */
    private LeaseHandle holdWithWaitingNode(KvLeaseManager a) throws Exception {
        LeaseHandle lease = get(a.acquire("conv1", Duration.ofSeconds(1)));
        bus.nodes.get("a").waiting("c.conv1", "b");
        return lease;
    }

    private KvLeaseManager inlineManager(LongSupplier graceClock) {
        return inlineManager(kv, graceClock);
    }

    private KvLeaseManager inlineManager(ISharedKv store, LongSupplier graceClock) {
        view.live.put("a", "a1");
        return new KvLeaseManager(store, new NodeIdentity("a", "a1"), config, scheduler, Runnable::run, bus, view,
                new SimpleMeterRegistry(), graceClock);
    }

    /**
     * A KV with one-shot hooks for interleaving a release with an acquire on one
     * thread: {@code beforeLatest} runs before the next {@code latest} read,
     * {@code afterDelete} after the next delete that succeeded. With
     * {@code loseNextWrite} set, the next write that succeeds is applied and then
     * reported as a timeout (a lost reply), after which {@code downAfterLostWrite}
     * decides whether NATS stays unreachable.
     */
    static final class HookKv extends FlakyKv {
        final AtomicReference<Runnable> beforeLatest = new AtomicReference<>();
        final AtomicReference<Runnable> afterDelete = new AtomicReference<>();
        final AtomicBoolean loseNextWrite = new AtomicBoolean();
        final AtomicBoolean down;
        volatile boolean downAfterLostWrite;

        HookKv(ISharedKv delegate, AtomicBoolean down) {
            super(delegate, down);
            this.down = down;
        }

        private OptionalLong lose(OptionalLong result) {
            if (result.isPresent() && loseNextWrite.compareAndSet(true, false)) {
                down.set(downAfterLostWrite);
                throw new ClusterUnavailableException("timeout waiting for the reply (the write was applied)");
            }
            return result;
        }

        @Override
        public OptionalLong update(String key, byte[] value, long expectedRevision) {
            return lose(super.update(key, value, expectedRevision));
        }

        @Override
        public OptionalLong create(String key, byte[] value) {
            return lose(super.create(key, value));
        }

        @Override
        public Latest latest(String key) {
            Runnable hook = beforeLatest.getAndSet(null);
            if (hook != null) {
                hook.run();
            }
            return super.latest(key);
        }

        @Override
        public OptionalLong deleteReturningRevision(String key, long expectedRevision) {
            OptionalLong result = super.deleteReturningRevision(key, expectedRevision);
            Runnable hook = result.isPresent() ? afterDelete.getAndSet(null) : null;
            if (hook != null) {
                hook.run();
            }
            return result;
        }
    }

    @Test
    @DisplayName("an acquire that starts while a release to another node deletes the lease already finds the grace")
    void acquireDuringReleaseDeleteYields() throws Exception {
        AtomicLong now = new AtomicLong(TimeUnit.SECONDS.toNanos(1));
        HookKv hooked = new HookKv(kv, new AtomicBoolean());
        KvLeaseManager a = inlineManager(hooked, now::get);
        LeaseHandle first = holdWithWaitingNode(a);
        AtomicReference<CompletableFuture<LeaseHandle>> inWindow = new AtomicReference<>();
        hooked.afterDelete.set(() -> inWindow.set(a.acquire("conv1", Duration.ofSeconds(30)).toCompletableFuture()));
        a.release(first);
        assertNotNull(inWindow.get(), "the acquire ran between the delete and the end of the release");
        assertFalse(inWindow.get().isDone(), "the key was released to b: this node's acquire yields, even right after the delete");
        assertTrue(a.hasHoldback("c.conv1"));
        assertEquals(1, bus.releasesTo("b"));

        now.addAndGet(config.leaseHandoffGrace().toNanos() + 1); // b never claimed it
        bus.publishReleased("c.conv1");
        LeaseHandle second = inWindow.get().get(5, TimeUnit.SECONDS);
        assertFalse(a.hasHoldback("c.conv1"), "the grant clears the grace");
        a.release(second); // nobody waits now
        assertFalse(a.hasHoldback("c.conv1"), "a release without waiting nodes installs none");
        var free = a.acquire("conv1", Duration.ofSeconds(5)).toCompletableFuture();
        assertTrue(free.isDone(), "nothing re-armed a grace after the newer grant");
    }

    @Test
    @DisplayName("a delayed release installs no grace over a newer grant and release of the key")
    void delayedReleaseInstallsNoStaleGrace() throws Exception {
        AtomicLong now = new AtomicLong(TimeUnit.SECONDS.toNanos(1));
        AtomicReference<Runnable> duringRead = new AtomicReference<>();
        // The release samples the grace clock for the hold-back it installs; the hook
        // runs in that moment — the release thread delayed there.
        KvLeaseManager a = inlineManager(() -> {
            long sample = now.get();
            Runnable hook = duringRead.getAndSet(null);
            if (hook != null) {
                hook.run();
            }
            return sample;
        });
        LeaseHandle first = holdWithWaitingNode(a);
        AtomicReference<LeaseHandle> second = new AtomicReference<>();
        duringRead.set(() -> {
            // Meanwhile an acquire of this node finds the key free (it deletes the
            // record nobody here holds any more as an orphan, if the release has not
            // deleted it yet), takes it, and its turn releases it with nobody waiting.
            try {
                second.set(get(a.acquire("conv1", Duration.ofSeconds(5))));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            a.release(second.get());
        });
        a.release(first);
        assertNull(duringRead.get(), "the release sampled the grace clock");
        assertNotNull(second.get(), "the newer acquire took the key and released it");
        assertFalse(a.hasHoldback("c.conv1"), "the delayed release must not re-arm a grace after the newer grant");
        var free = a.acquire("conv1", Duration.ofSeconds(5)).toCompletableFuture();
        assertTrue(free.isDone(), "the key is free and nothing holds this node back");
        assertNotNull(free.get());
    }

    @Test
    @DisplayName("an acquire whose write landed without a reply during the grace withdraws that write instead of keeping the key")
    void lostWriteDuringGraceIsWithdrawn() throws Exception {
        AtomicLong now = new AtomicLong(TimeUnit.SECONDS.toNanos(1));
        HookKv hooked = new HookKv(kv, new AtomicBoolean());
        KvLeaseManager a = inlineManager(hooked, now::get);
        LeaseHandle first = holdWithWaitingNode(a);
        // The acquire passes the hold-back check; the release runs while it reads the
        // key, so it finds the key free and writes — and that write's reply is lost.
        hooked.beforeLatest.set(() -> a.release(first));
        hooked.loseNextWrite.set(true);
        var waiter = a.acquire("conv1", Duration.ofSeconds(30)).toCompletableFuture();
        assertNull(hooked.beforeLatest.get(), "the release ran inside the acquire");
        assertFalse(hooked.loseNextWrite.get(), "the acquire's write landed and its reply was lost");
        assertFalse(waiter.isDone(), "the acquire yields to b");
        assertTrue(kv.get("c.conv1").isEmpty(), "the landed write is withdrawn, so b finds the key free as it was told");
        waiter.cancel(false);
    }

    @Test
    @DisplayName("an acquire that gives up while its write's outcome is unknown deletes that write")
    void lostWriteWithdrawnOnGiveUp() throws Exception {
        AtomicLong now = new AtomicLong(TimeUnit.SECONDS.toNanos(1));
        AtomicBoolean down = new AtomicBoolean();
        HookKv hooked = new HookKv(kv, down);
        KvLeaseManager a = inlineManager(hooked, now::get);
        LeaseHandle first = holdWithWaitingNode(a);
        hooked.beforeLatest.set(() -> a.release(first));
        hooked.loseNextWrite.set(true);
        hooked.downAfterLostWrite = true; // and NATS stays unreachable for the retry
        var waiter = a.acquire("conv1", Duration.ofSeconds(30)).toCompletableFuture();
        assertFalse(hooked.loseNextWrite.get(), "the acquire's write landed and its reply was lost");
        assertTrue(kv.get("c.conv1").isPresent(), "nothing could withdraw it while NATS was unreachable");
        down.set(false);
        waiter.cancel(false); // the caller gives up
        assertTrue(kv.get("c.conv1").isEmpty(), "giving up deletes the write the acquire never took");
    }

    @Test
    @DisplayName("a sweep that read the clock before a release installed a saturated grace keeps the holdback")
    void sweepWithStaleClockKeepsSaturatedHoldback() throws Exception {
        config.withLeaseHandoffGrace(Duration.ofDays(365L * 1000)); // saturates at Long.MAX_VALUE ns
        AtomicLong now = new AtomicLong(TimeUnit.SECONDS.toNanos(1));
        AtomicReference<Runnable> duringRead = new AtomicReference<>();
        // The clock is sampled, then — before the caller uses the sample — the hook
        // runs: a heartbeat sweep interleaved with a concurrent release.
        KvLeaseManager a = inlineManager(() -> {
            long sample = now.get();
            Runnable hook = duringRead.getAndSet(null);
            if (hook != null) {
                hook.run();
            }
            return sample;
        });
        LeaseHandle first = holdWithWaitingNode(a);
        duringRead.set(() -> {
            now.addAndGet(1_000);
            a.release(first);
        });
        a.expireUnconfirmed();
        assertNull(duringRead.get(), "the sweep read the grace clock");
        assertEquals(1, bus.releasesTo("b"), "the release ran inside the sweep and told the waiting node");
        var aAgain = a.acquire("conv1", Duration.ofSeconds(30)).toCompletableFuture();
        assertFalse(aAgain.isDone(), "the sweep must not drop the holdback the release installed");
        aAgain.cancel(false);
    }

    @Test
    @DisplayName("an acquire with no holdback is not held back when the grace clock reads negative")
    void negativeGraceClockDoesNotHoldBackPlainAcquire() throws Exception {
        KvLeaseManager a = inlineManager(() -> Long.MIN_VALUE + 1_000);
        var lease = a.acquire("conv1", Duration.ofSeconds(5)).toCompletableFuture();
        assertTrue(lease.isDone(), "nothing was released to another node, so nothing holds the acquire back");
        assertNotNull(lease.get());
    }

    @Test
    @DisplayName("the handoff grace holds back across the grace clock wrapping from Long.MAX_VALUE to Long.MIN_VALUE")
    void handoffGraceSurvivesClockWrap() throws Exception {
        long grace = config.leaseHandoffGrace().toNanos();
        AtomicLong now = new AtomicLong(Long.MAX_VALUE - grace / 2);
        KvLeaseManager a = inlineManager(now::get);
        a.release(holdWithWaitingNode(a));
        now.addAndGet(grace / 4); // still before the wrap
        a.expireUnconfirmed();
        now.addAndGet(grace / 2); // past Long.MAX_VALUE, inside the grace
        assertTrue(now.get() < 0, "the clock wrapped");
        a.expireUnconfirmed();
        var held = a.acquire("conv1", Duration.ofSeconds(30)).toCompletableFuture();
        assertFalse(held.isDone(), "the grace has not run out");
        held.cancel(false);
        // The hold-back outlives the cancelled acquire; let it run out and be swept.
        now.addAndGet(grace);
        a.expireUnconfirmed();
        assertFalse(a.hasHoldback("c.conv1"));

        // Once more, letting the grace run out past the wrap.
        now.set(Long.MAX_VALUE - grace / 2);
        a.release(holdWithWaitingNode(a));
        now.addAndGet(grace + 1);
        a.expireUnconfirmed();
        var free = a.acquire("conv1", Duration.ofSeconds(5)).toCompletableFuture();
        assertTrue(free.isDone(), "the grace ran out");
        assertNotNull(free.get());
    }

    @Test
    @DisplayName("an acquire that times out during the handoff grace leaves the rest of the grace to the next acquire")
    void holdbackOutlivesTimedOutAcquire() throws Exception {
        config.withLeaseHandoffGrace(Duration.ofSeconds(10));
        long grace = config.leaseHandoffGrace().toNanos();
        AtomicLong now = new AtomicLong(TimeUnit.SECONDS.toNanos(1));
        KvLeaseManager a = inlineManager(now::get);
        a.release(holdWithWaitingNode(a));
        assertTrue(a.hasHoldback("c.conv1"));

        // A wait shorter than the grace times out at its own deadline...
        var shortWait = a.acquire("conv1", Duration.ofMillis(50)).toCompletableFuture();
        ExecutionException e = assertThrows(ExecutionException.class, () -> shortWait.get(5, TimeUnit.SECONDS));
        assertEquals(LeaseUnavailableException.Reason.TIMEOUT, assertInstanceOf(LeaseUnavailableException.class, e.getCause()).reason());
        // ...but the grace belongs to the key, not to that acquire.
        assertTrue(a.hasHoldback("c.conv1"), "a timed-out acquire must not end the grace");

        now.addAndGet(grace / 2);
        a.expireUnconfirmed();
        assertTrue(a.hasHoldback("c.conv1"), "the sweep keeps a grace that has not run out");
        var next = a.acquire("conv1", Duration.ofSeconds(30)).toCompletableFuture();
        assertFalse(next.isDone(), "the next acquire still waits out what is left of the grace");

        now.addAndGet(grace / 2 + 1); // the grace ends
        bus.publishReleased("c.conv1"); // any wake-up; the peer never claimed the key
        assertNotNull(next.get(5, TimeUnit.SECONDS), "once the grace is over the acquire proceeds");
        assertFalse(a.hasHoldback("c.conv1"), "acquiring the key clears its hold-back");
    }

    @Test
    @DisplayName("the heartbeat sweep removes a hold-back once its grace has run out, and the next acquire is not held back")
    void sweepRemovesElapsedHoldback() throws Exception {
        long grace = config.leaseHandoffGrace().toNanos();
        AtomicLong now = new AtomicLong(TimeUnit.SECONDS.toNanos(1));
        KvLeaseManager a = inlineManager(now::get);
        a.release(holdWithWaitingNode(a));
        assertTrue(a.hasHoldback("c.conv1"));
        now.addAndGet(grace + 1);
        a.expireUnconfirmed();
        assertFalse(a.hasHoldback("c.conv1"), "an elapsed hold-back must not stay in the map");
        var free = a.acquire("conv1", Duration.ofSeconds(5)).toCompletableFuture();
        assertTrue(free.isDone(), "nothing holds the acquire back any more");
        assertNotNull(free.get());
    }

    @Test
    @DisplayName("an acquire whose wait is too long for nanoseconds waits instead of throwing")
    void maxWaitBeyondNanosDoesNotThrow() throws Exception {
        KvLeaseManager a = manager("a", "a1");
        CompletionStage<LeaseHandle> stage = assertDoesNotThrow(() -> a.acquire("conv1", Duration.ofDays(365L * 1000)));
        assertNotNull(get(stage));
    }

    @Test
    @DisplayName("a holdback compares elapsed time, never a wrapped deadline")
    void holdbackRemaining() {
        long max = Long.MAX_VALUE;
        assertEquals(max, new KvLeaseManager.Holdback(100, max).remainingNanos(100));
        assertEquals(max, new KvLeaseManager.Holdback(100, max).remainingNanos(40), "a sample older than the release");
        assertEquals(max - 50, new KvLeaseManager.Holdback(100, max).remainingNanos(150));
        assertEquals(max - 50, new KvLeaseManager.Holdback(max - 10, max).remainingNanos(Long.MIN_VALUE + 39), "across the wrap");
        assertEquals(25, new KvLeaseManager.Holdback(5, 30).remainingNanos(10));
        assertEquals(30, new KvLeaseManager.Holdback(5, 30).remainingNanos(-5), "a sample older than the release");
        assertTrue(new KvLeaseManager.Holdback(5, 30).remainingNanos(35) <= 0);
        assertTrue(new KvLeaseManager.Holdback(max - 10, 30).remainingNanos(Long.MIN_VALUE + 30) <= 0, "ran out across the wrap");
        assertEquals(0, KvLeaseManager.saturatedNanos(Duration.ofSeconds(-1)));
        assertEquals(max, KvLeaseManager.saturatedNanos(Duration.ofDays(365L * 1000)));
        assertEquals(25_000_000, KvLeaseManager.saturatedNanos(Duration.ofMillis(25)));
    }

    @Test
    @DisplayName("acquire never touches the KV on the caller's thread")
    void acquireDoesNoIoOnCallerThread() throws Exception {
        Thread caller = Thread.currentThread();
        AtomicReference<Thread> ioThread = new AtomicReference<>();
        ISharedKv recording = new FlakyKv(kv, new AtomicBoolean()) {
            @Override
            public OptionalLong create(String key, byte[] value) {
                ioThread.set(Thread.currentThread());
                return super.create(key, value);
            }
        };
        KvLeaseManager a = manager(recording, "a", "a1");
        get(a.acquire("conv1", Duration.ofSeconds(1)));
        assertNotNull(ioThread.get());
        assertNotSame(caller, ioThread.get());
    }

    @Test
    @DisplayName("degraded with turns=local: an unfenced lease is granted at once")
    void degradedLocalGrantsUnfenced() throws Exception {
        view.connected = false;
        view.degraded = true;
        KvLeaseManager a = manager("a", "a1");
        LeaseHandle lease = get(a.acquire("conv1", Duration.ofSeconds(1)));
        assertNull(lease.fence());
    }

    @Test
    @DisplayName("degraded with turns=reject: the acquire fails with DEGRADED")
    void degradedRejectFails() {
        config = config.withDegradedTurns(ClusterConfig.REJECT);
        view.connected = false;
        view.degraded = true;
        KvLeaseManager a = manager("a", "a1");
        CompletableFuture<LeaseHandle> f = a.acquire("conv1", Duration.ofSeconds(1)).toCompletableFuture();
        ExecutionException e = assertThrows(ExecutionException.class, () -> f.get(3, TimeUnit.SECONDS));
        assertEquals(LeaseUnavailableException.Reason.DEGRADED, ((LeaseUnavailableException) e.getCause()).reason());
    }

    @Test
    @DisplayName("a short NATS blip within the grace is ridden out — the lease stays fenced")
    void blipWithinGraceStaysFenced() throws Exception {
        view.connected = false;
        KvLeaseManager a = manager("a", "a1");
        var pending = a.acquire("conv1", Duration.ofSeconds(3)).toCompletableFuture();
        Thread.sleep(300);
        assertFalse(pending.isDone());
        view.connected = true;
        assertNotNull(pending.get(3, TimeUnit.SECONDS).fence());
    }

    @Test
    @DisplayName("releaseAll on shutdown releases held leases and fails pending waiters")
    void releaseAllOnShutdown() throws Exception {
        KvLeaseManager a = manager("a", "a1");
        KvLeaseManager b = manager("b", "b1");
        get(b.acquire("conv1", Duration.ofSeconds(1)));
        get(a.acquire("conv2", Duration.ofSeconds(1)));
        var waiting = a.acquire("conv1", Duration.ofSeconds(5)).toCompletableFuture();
        a.releaseAll();
        assertEquals(0, a.heldCount());
        assertTrue(kv.get("c.conv2").isEmpty());
        ExecutionException e = assertThrows(ExecutionException.class, () -> waiting.get(3, TimeUnit.SECONDS));
        assertEquals(LeaseUnavailableException.Reason.SHUTTING_DOWN, ((LeaseUnavailableException) e.getCause()).reason());
        assertThrows(ExecutionException.class,
                () -> a.acquire("conv3", Duration.ofSeconds(1)).toCompletableFuture().get(1, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("stopAcquiring at the start of a drain fails waiters at once but keeps the leases of running turns")
    void stopAcquiringKeepsHeldLeases() throws Exception {
        KvLeaseManager a = manager("a", "a1");
        KvLeaseManager b = manager("b", "b1");
        get(b.acquire("conv1", Duration.ofSeconds(1)));
        LeaseHandle running = get(a.acquire("conv2", Duration.ofSeconds(1)));
        var waiting = a.acquire("conv1", Duration.ofSeconds(30)).toCompletableFuture();

        assertFalse(a.refusesNewLeases());
        a.stopAcquiring();
        assertTrue(a.refusesNewLeases());

        ExecutionException e = assertThrows(ExecutionException.class, () -> waiting.get(3, TimeUnit.SECONDS),
                "a turn waiting for its lease must be answered now, not after its 30 s acquire timeout");
        assertEquals(LeaseUnavailableException.Reason.SHUTTING_DOWN, ((LeaseUnavailableException) e.getCause()).reason());
        assertEquals(1, a.heldCount(), "the running turn keeps its lease until it finishes");
        assertTrue(kv.get("c.conv2").isPresent());
        assertThrows(ExecutionException.class,
                () -> a.acquire("conv3", Duration.ofSeconds(1)).toCompletableFuture().get(1, TimeUnit.SECONDS));

        a.release(running);
        assertEquals(0, a.heldCount());
    }

    @Test
    @DisplayName("tryAcquireKey is a single non-waiting attempt (leader election)")
    void tryAcquireForLeaders() {
        KvLeaseManager a = manager("a", "a1");
        KvLeaseManager b = manager("b", "b1");
        assertTrue(a.tryAcquireKey("leader.x").isPresent());
        assertTrue(b.tryAcquireKey("leader.x").isEmpty());
        assertTrue(a.tryAcquireKey("leader.x").isPresent(), "re-entrant for the holder");
    }

    @Test
    @DisplayName("the timeout outcome is reported while another node keeps the lease")
    void timeoutWhileHeld() throws TimeoutException, InterruptedException {
        KvLeaseManager a = manager("a", "a1");
        KvLeaseManager b = manager("b", "b1");
        a.tryAcquireKey("c.conv9");
        var f = b.acquire("conv9", Duration.ofMillis(200)).toCompletableFuture();
        assertThrows(ExecutionException.class, () -> f.get(3, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("a holder missing from presence is taken over only after its lease revision sat still for three heartbeats")
    void missingPresenceNeedsAnUnchangedRevisionForThreeHeartbeats() throws Exception {
        // heartbeat 100 ms in this test config, so the window is 300 ms
        kv.create("c.conv1", "{\"node\":\"ghost\",\"boot\":\"g1\",\"since\":1}".getBytes(StandardCharsets.UTF_8));
        KvLeaseManager b = manager("b", "b1");
        long start = System.nanoTime();
        LeaseHandle lease = get(b.acquire("conv1", Duration.ofSeconds(3)));
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(lease.wasTakenOver());
        assertTrue(elapsedMillis >= 280, "taken over after " + elapsedMillis + " ms, before the observation window had passed");
    }

    @Test
    @DisplayName("a holder is not robbed because the presence lookup failed")
    void unreadablePresenceIsNotAbandonment() throws Exception {
        // A lease from a node the presence bucket cannot be asked about: the lookup
        // failing says nothing about the holder, however old the lease looks.
        OptionalLong rev = kv.create("c.conv1", "{\"node\":\"ghost\",\"boot\":\"g1\",\"since\":1}".getBytes(StandardCharsets.UTF_8));
        assertTrue(rev.isPresent());
        view.presenceDown = true;
        KvLeaseManager b = manager("b", "b1");
        var waiting = b.acquire("conv1", Duration.ofMillis(900)).toCompletableFuture();
        ExecutionException e = assertThrows(ExecutionException.class, () -> waiting.get(5, TimeUnit.SECONDS));
        assertEquals(LeaseUnavailableException.Reason.TIMEOUT, assertInstanceOf(LeaseUnavailableException.class, e.getCause()).reason());
        assertTrue(kv.get("c.conv1").isPresent(), "the lease is untouched");
    }

    @Test
    @DisplayName("a holder missing from presence that keeps renewing its lease is not robbed, whatever its clock says")
    void renewingHolderWithoutPresenceIsNotRobbed() throws Exception {
        // "since" is the holder's own clock, here decades behind ours.
        String value = "{\"node\":\"ghost\",\"boot\":\"g1\",\"since\":1}";
        long[] revision = {kv.create("c.conv1", value.getBytes(StandardCharsets.UTF_8)).getAsLong()};
        AtomicBoolean renew = new AtomicBoolean(true);
        Thread renewer = Thread.ofPlatform().daemon().start(() -> {
            while (renew.get()) {
                // a live holder rewrites its lease every heartbeat interval (100 ms here)
                revision[0] = kv.update("c.conv1", value.getBytes(StandardCharsets.UTF_8), revision[0]).orElse(revision[0]);
                try {
                    Thread.sleep(40);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        });
        try {
            KvLeaseManager b = manager("b", "b1");
            var waiting = b.acquire("conv1", Duration.ofMillis(1200)).toCompletableFuture();
            ExecutionException e = assertThrows(ExecutionException.class, () -> waiting.get(5, TimeUnit.SECONDS));
            assertEquals(LeaseUnavailableException.Reason.TIMEOUT, assertInstanceOf(LeaseUnavailableException.class, e.getCause()).reason());
        } finally {
            renew.set(false);
            renewer.join(1000);
        }
    }

    @Test
    @DisplayName("a release that races the heartbeat's renewal still frees the lease")
    void releaseAfterRenewalFreesTheKey() throws Exception {
        KvLeaseManager a = manager("a", "a1");
        LeaseHandle lease = get(a.acquire("conv1", Duration.ofSeconds(1)));
        // The heartbeat renewed the key on the server, but its new revision had not
        // been recorded yet when the turn finished and the lease was released.
        ISharedKv.Versioned current = kv.get("c.conv1").orElseThrow();
        assertTrue(kv.update("c.conv1", current.value(), current.revision()).isPresent());
        a.release(lease);
        assertTrue(kv.get("c.conv1").isEmpty(), "the key must not be left to expire after the TTL");
    }

    @Test
    @DisplayName("a release never deletes a lease another node holds now")
    void releaseDoesNotDeleteTheirLease() throws Exception {
        KvLeaseManager a = manager("a", "a1");
        LeaseHandle lease = get(a.acquire("conv1", Duration.ofSeconds(1)));
        kv.delete("c.conv1");
        kv.create("c.conv1", "{\"node\":\"b\",\"boot\":\"b1\",\"since\":1}".getBytes(StandardCharsets.UTF_8));
        a.release(lease);
        assertTrue(kv.get("c.conv1").isPresent(), "b's lease survives a's late release");
    }

    /**
     * A KV whose compare-and-set writes and guarded deletes each take
     * {@code millis}.
     */
    private static ISharedKv slow(ISharedKv backing, long millis) {
        return new FlakyKv(backing, new AtomicBoolean()) {
            @Override
            public OptionalLong update(String key, byte[] value, long expectedRevision) {
                pause(millis);
                return super.update(key, value, expectedRevision);
            }

            @Override
            public boolean delete(String key, long expectedRevision) {
                pause(millis);
                return super.delete(key, expectedRevision);
            }

            @Override
            public OptionalLong deleteReturningRevision(String key, long expectedRevision) {
                pause(millis);
                return super.deleteReturningRevision(key, expectedRevision);
            }
        };
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    @DisplayName("a heartbeat renews every held lease side by side, so a slow NATS cannot stretch one pass past the TTL")
    void heartbeatRenewsInParallel() throws Exception {
        // A heartbeat interval longer than one renewal, which heartbeatAll waits for.
        config = ClusterConfig.defaults().withMessagingType("nats")
                .withLeaseTimings(Duration.ofSeconds(4), Duration.ofSeconds(1), Duration.ofSeconds(5));
        KvLeaseManager a = manager(slow(kv, 300), "a", "a1");
        List<LeaseHandle> leases = new CopyOnWriteArrayList<>();
        for (int i = 0; i < 6; i++) {
            leases.add(get(a.acquire("conv" + i, Duration.ofSeconds(1))));
        }
        Map<String, Long> before = new ConcurrentHashMap<>();
        for (int i = 0; i < 6; i++) {
            before.put("c.conv" + i, kv.get("c.conv" + i).orElseThrow().revision());
        }

        long start = System.nanoTime();
        a.heartbeatAll();
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        // One after another this pass takes 6 x 300 ms = 1.8 s; side by side about 300
        // ms.
        assertTrue(elapsedMillis < 1_200, "the renewals ran one after another: " + elapsedMillis + " ms");
        for (int i = 0; i < 6; i++) {
            assertTrue(kv.get("c.conv" + i).orElseThrow().revision() > before.get("c.conv" + i),
                    "heartbeatAll must return only once every lease is renewed (c.conv" + i + ")");
        }
        assertTrue(leases.stream().noneMatch(LeaseHandle::isLost));
    }

    @Test
    @DisplayName("a lease whose renewal is still in flight is not renewed a second time concurrently")
    void heartbeatSkipsALeaseStillBeingRenewed() throws Exception {
        AtomicInteger updates = new AtomicInteger();
        CompletableFuture<Void> gate = new CompletableFuture<>();
        ISharedKv gated = new FlakyKv(kv, new AtomicBoolean()) {
            @Override
            public OptionalLong update(String key, byte[] value, long expectedRevision) {
                updates.incrementAndGet();
                gate.join();
                return super.update(key, value, expectedRevision);
            }
        };
        KvLeaseManager a = manager(gated, "a", "a1");
        LeaseHandle lease = get(a.acquire("conv1", Duration.ofSeconds(1)));

        CompletableFuture<Void> first = CompletableFuture.runAsync(a::heartbeatAll);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (updates.get() == 0 && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        try {
            a.heartbeatAll(); // the first renewal is still blocked
            assertEquals(1, updates.get(), "a second pass must skip the lease whose renewal is in flight");
        } finally {
            gate.complete(null); // never leave an I/O worker blocked, even when the assertion fails
        }
        first.get(3, TimeUnit.SECONDS);
        assertFalse(lease.isLost(), "the in-flight renewal used the current revision and must not read as a takeover");
    }

    @Test
    @DisplayName("a stalled renewal holds the heartbeat thread for at most one interval, so the next tick is not delayed")
    void stalledRenewalDoesNotDelayTheNextTick() throws Exception {
        CompletableFuture<Void> gate = new CompletableFuture<>();
        ISharedKv stalled = new FlakyKv(kv, new AtomicBoolean()) {
            @Override
            public OptionalLong update(String key, byte[] value, long expectedRevision) {
                gate.join();
                return super.update(key, value, expectedRevision);
            }
        };
        KvLeaseManager a = manager(stalled, "a", "a1");
        get(a.acquire("conv1", Duration.ofSeconds(1)));
        try {
            long start = System.nanoTime();
            a.heartbeatAll(); // test config: heartbeat 100 ms, TTL 400 ms
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsedMillis < 350, "heartbeatAll waited " + elapsedMillis + " ms, past the 100 ms interval");
        } finally {
            gate.complete(null);
        }
    }

    @Test
    @DisplayName("a leader lease whose create was in flight when a drain began is handed back, not kept")
    void leaderAcquiredDuringADrainIsReleased() throws Exception {
        AtomicReference<KvLeaseManager> self = new AtomicReference<>();
        ISharedKv drainingMidCreate = new FlakyKv(kv, new AtomicBoolean()) {
            @Override
            public OptionalLong create(String key, byte[] value) {
                OptionalLong revision = super.create(key, value);
                self.get().setDraining(true); // the drain's sweep runs while the create is in flight
                return revision;
            }
        };
        KvLeaseManager a = manager(drainingMidCreate, "a", "a1");
        self.set(a);
        KvLeaseManager b = manager("b", "b1");

        assertTrue(a.tryAcquireKey("leader.hitl-recovery").isEmpty(), "a drained node must not come out leading");
        assertEquals(0, a.heldCount());
        assertTrue(kv.get("leader.hitl-recovery").isEmpty(), "the lease must not stay behind for the heartbeat to keep alive");
        assertTrue(b.tryAcquireKey("leader.hitl-recovery").isPresent(), "another node can lead");
    }

    @Test
    @DisplayName("the scheduler tick only dispatches a heartbeat pass: a stalled pass never blocks the lease scheduler")
    void heartbeatTickNeverBlocksTheScheduler() throws Exception {
        CompletableFuture<Void> gate = new CompletableFuture<>();
        AtomicInteger updates = new AtomicInteger();
        ISharedKv stalled = new FlakyKv(kv, new AtomicBoolean()) {
            @Override
            public OptionalLong update(String key, byte[] value, long expectedRevision) {
                updates.incrementAndGet();
                gate.join();
                return super.update(key, value, expectedRevision);
            }
        };
        KvLeaseManager a = manager(stalled, "a", "a1");
        get(a.acquire("conv1", Duration.ofSeconds(1)));
        Thread.sleep(90); // the tick renews leases whose last renewal is 3/4 heartbeat (75 ms) old
        try {
            long start = System.nanoTime();
            a.dispatchHeartbeat();
            a.dispatchHeartbeat(); // the first pass is still running: skipped
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsedMillis < 50, "the tick waited " + elapsedMillis + " ms on the lease scheduler");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (updates.get() == 0 && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertEquals(1, updates.get(), "one pass ran, and the overlapping tick did not start a second");
        } finally {
            gate.complete(null);
        }
    }

    @Test
    @DisplayName("releaseAll at shutdown releases the leases side by side, within a bounded time")
    void releaseAllReleasesInParallel() throws Exception {
        KvLeaseManager a = manager(slow(kv, 300), "a", "a1");
        for (int i = 0; i < 6; i++) {
            get(a.acquire("conv" + i, Duration.ofSeconds(1)));
        }
        long start = System.nanoTime();
        a.releaseAll();
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(elapsedMillis < 1_200, "the releases ran one after another: " + elapsedMillis + " ms");
        assertEquals(0, a.heldCount());
        for (int i = 0; i < 6; i++) {
            assertTrue(kv.get("c.conv" + i).isEmpty(), "c.conv" + i + " was not released");
        }
    }

    @Test
    @DisplayName("draining hands a leader lease over at once, so another node takes up the leader's work")
    void drainReleasesLeaderLeases() throws Exception {
        KvLeaseManager a = manager("a", "a1");
        KvLeaseManager b = manager("b", "b1");
        assertTrue(a.tryAcquireKey("leader.hitl-recovery").isPresent());
        LeaseHandle running = get(a.acquire("conv1", Duration.ofSeconds(1)));
        assertTrue(b.tryAcquireKey("leader.hitl-recovery").isEmpty(), "precondition: a leads");
        assertFalse(a.refusesNewLeases());

        a.setDraining(true);
        assertTrue(a.refusesNewLeases());
        assertFalse(b.refusesNewLeases());

        assertTrue(kv.get("leader.hitl-recovery").isEmpty(), "the drained node kept its leader lease");
        assertTrue(b.tryAcquireKey("leader.hitl-recovery").isPresent(), "another node must be able to lead now");
        assertTrue(a.tryAcquireKey("leader.hitl-recovery").isEmpty(), "a drained node does not lead");
        assertTrue(kv.get("c.conv1").isPresent(), "a running turn keeps its conversation lease through a drain");
        assertFalse(running.isLost());
        a.heartbeatAll(RENEWALS_DONE);
        assertTrue(b.tryAcquireKey("leader.hitl-recovery").isPresent(), "the drained node's heartbeat must not take it back");
    }

    /**
     * Delegates to a backing KV but throws ClusterUnavailableException while down.
     */
    static class FlakyKv implements ISharedKv {
        private final ISharedKv delegate;
        private final AtomicBoolean down;

        FlakyKv(ISharedKv delegate, AtomicBoolean down) {
            this.delegate = delegate;
            this.down = down;
        }

        private void check() {
            if (down.get()) {
                throw new ClusterUnavailableException("down");
            }
        }

        @Override
        public String bucket() {
            return delegate.bucket();
        }

        @Override
        public OptionalLong create(String key, byte[] value) {
            check();
            return delegate.create(key, value);
        }

        @Override
        public Optional<Versioned> get(String key) {
            check();
            return delegate.get(key);
        }

        @Override
        public OptionalLong update(String key, byte[] value, long expectedRevision) {
            check();
            return delegate.update(key, value, expectedRevision);
        }

        @Override
        public long put(String key, byte[] value) {
            check();
            return delegate.put(key, value);
        }

        @Override
        public boolean delete(String key, long expectedRevision) {
            check();
            return delegate.delete(key, expectedRevision);
        }

        @Override
        public OptionalLong deleteReturningRevision(String key, long expectedRevision) {
            check();
            return delegate.deleteReturningRevision(key, expectedRevision);
        }

        @Override
        public Latest latest(String key) {
            check();
            return delegate.latest(key);
        }

        @Override
        public Optional<Versioned> getConsistent(String key) {
            check();
            return delegate.getConsistent(key);
        }

        @Override
        public void delete(String key) {
            check();
            delegate.delete(key);
        }

        @Override
        public List<String> keys() {
            check();
            return delegate.keys();
        }

        @Override
        public List<Entry> entries(String prefix, int max) {
            check();
            return delegate.entries(prefix, max);
        }
    }
}
