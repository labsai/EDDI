/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.cluster.events;

import ai.labs.eddi.engine.cluster.ClusterConfig;
import ai.labs.eddi.engine.cluster.ClusterMessageSigner;
import ai.labs.eddi.engine.cluster.ClusterSigningConfig;
import ai.labs.eddi.engine.cluster.NatsConnectionManager;
import ai.labs.eddi.engine.cluster.NodeIdentity;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.nats.client.Connection;
import io.nats.client.Dispatcher;
import io.nats.client.JetStream;
import io.nats.client.JetStreamApiException;
import io.nats.client.JetStreamManagement;
import io.nats.client.Message;
import io.nats.client.MessageHandler;
import io.nats.client.api.StreamConfiguration;
import io.nats.client.api.StreamInfo;
import io.nats.client.impl.Headers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B2 (resync after the first subscription, recreated stream), B3 (bounded,
 * split dispatch), D7 (provision only on drift, resync jitter) and the signing
 * of events (C4).
 */
@DisplayName("JetStreamEventBus — hardening")
class JetStreamEventBusHardeningTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String KEY = "fixturefixturefixturefixturefixture-test-key";

    private NatsConnectionManager connections;
    private JetStreamManagement jsm;
    private JetStream jetStream;
    private ScheduledExecutorService scheduler;
    private SimpleMeterRegistry registry;

    @BeforeEach
    void setUp() throws Exception {
        connections = mock(NatsConnectionManager.class);
        when(connections.node()).thenReturn(new NodeIdentity("n1", "boot1"));
        when(connections.config()).thenReturn(ClusterConfig.defaults().withMessagingType("nats"));
        scheduler = mock(ScheduledExecutorService.class);
        when(connections.scheduler()).thenReturn(scheduler);
        when(connections.isConnected()).thenReturn(true);
        Connection connection = mock(Connection.class);
        when(connection.createDispatcher()).thenReturn(mock(Dispatcher.class));
        when(connections.requireConnected()).thenReturn(connection);
        jetStream = mock(JetStream.class);
        when(connections.jetStream()).thenReturn(jetStream);
        jsm = mock(JetStreamManagement.class);
        when(connections.jetStreamManagement()).thenReturn(jsm);
        registry = new SimpleMeterRegistry();
    }

    private Runnable connectHook(JetStreamEventBus bus) {
        bus.startCluster();
        ArgumentCaptor<Runnable> hook = ArgumentCaptor.forClass(Runnable.class);
        verify(connections).onConnected(hook.capture());
        return hook.getValue();
    }

    private StreamInfo streamInfo(StreamConfiguration configuration, ZonedDateTime created) {
        StreamInfo info = mock(StreamInfo.class);
        when(info.getConfiguration()).thenReturn(configuration);
        when(info.getCreateTime()).thenReturn(created);
        return info;
    }

    private static byte[] event(String type, String node) throws Exception {
        return JSON.writeValueAsBytes(Map.of("v", 1, "id", "x", "type", type, "originNode", node, "originBoot", "b", "ts", 1,
                "payload", Map.of("k", "v")));
    }

    @Test
    @DisplayName("B2: the first subscription of a boot resyncs once; later reconnects do not")
    void firstSubscriptionResyncs() throws Exception {
        JetStreamEventBus bus = new JetStreamEventBus(connections, registry);
        StreamInfo info = streamInfo(bus.desiredStream(), ZonedDateTime.parse("2026-11-01T00:00:00Z"));
        when(jsm.getStreamInfo(anyString())).thenReturn(info);
        AtomicInteger flushes = new AtomicInteger();
        CountDownLatch flushed = new CountDownLatch(1);
        bus.onResync(() -> {
            flushes.incrementAndGet();
            flushed.countDown();
        });
        Runnable onConnected = connectHook(bus);

        onConnected.run();
        assertTrue(flushed.await(3, TimeUnit.SECONDS), "events published before the first subscription are unknown");
        onConnected.run();
        Thread.sleep(200);
        assertEquals(1, flushes.get(), "a reconnect within the retention does not flush again");
    }

    @Test
    @DisplayName("D7: the stream is updated only when its configuration differs")
    void provisionOnlyOnDrift() throws Exception {
        JetStreamEventBus bus = new JetStreamEventBus(connections, registry);
        ZonedDateTime created = ZonedDateTime.parse("2026-11-01T00:00:00Z");
        StreamInfo same = streamInfo(bus.desiredStream(), created);
        when(jsm.getStreamInfo(anyString())).thenReturn(same);
        Runnable onConnected = connectHook(bus);
        onConnected.run();
        onConnected.run();
        verify(jsm, never()).updateStream(any());

        StreamConfiguration drifted = StreamConfiguration.builder(bus.desiredStream()).maxAge(Duration.ofMinutes(5)).build();
        StreamInfo driftedInfo = streamInfo(drifted, created);
        when(jsm.getStreamInfo(anyString())).thenReturn(driftedInfo);
        onConnected.run();
        verify(jsm, times(1)).updateStream(any());
    }

    @Test
    @DisplayName("B2: a stream recreated under a connected node is re-subscribed and resynced")
    void recreatedStreamIsDetected() throws Exception {
        JetStreamEventBus bus = new JetStreamEventBus(connections, registry);
        StreamInfo original = streamInfo(bus.desiredStream(), ZonedDateTime.parse("2026-11-01T00:00:00Z"));
        when(jsm.getStreamInfo(anyString())).thenReturn(original);
        AtomicInteger flushes = new AtomicInteger();
        bus.onResync(flushes::incrementAndGet);
        connectHook(bus).run();
        waitFor(() -> flushes.get() == 1);

        StreamInfo recreated = streamInfo(bus.desiredStream(), ZonedDateTime.parse("2026-11-02T00:00:00Z"));
        when(jsm.getStreamInfo(anyString())).thenReturn(recreated);
        bus.checkStreamIdentity();

        waitFor(() -> flushes.get() == 2);
        assertEquals(2, flushes.get());
        verify(jetStream, times(2)).subscribe(anyString(), any(Dispatcher.class), any(), anyBoolean(), any());
    }

    @Test
    @DisplayName("B2: a re-subscribe that failed after a recreation is retried by the next stream check, which resyncs")
    void failedResubscribeIsRetriedByTheCheck() throws Exception {
        JetStreamEventBus bus = new JetStreamEventBus(connections, registry);
        StreamInfo original = streamInfo(bus.desiredStream(), ZonedDateTime.parse("2026-11-01T00:00:00Z"));
        when(jsm.getStreamInfo(anyString())).thenReturn(original);
        AtomicInteger flushes = new AtomicInteger();
        bus.onResync(flushes::incrementAndGet);
        connectHook(bus).run();
        waitFor(() -> flushes.get() == 1);

        StreamInfo recreated = streamInfo(bus.desiredStream(), ZonedDateTime.parse("2026-11-02T00:00:00Z"));
        when(jsm.getStreamInfo(anyString())).thenReturn(recreated);
        when(jetStream.subscribe(anyString(), any(Dispatcher.class), any(), anyBoolean(), any()))
                .thenThrow(new IOException("timeout right after the recreation")).thenReturn(null);
        bus.checkStreamIdentity(); // detects the recreation; its re-subscribe fails
        waitFor(() -> flushes.get() == 2);

        bus.checkStreamIdentity(); // the connection stayed up: no onConnected, the check retries
        waitFor(() -> flushes.get() == 3);
        verify(jetStream, times(3)).subscribe(anyString(), any(Dispatcher.class), any(), anyBoolean(), any());

        bus.checkStreamIdentity(); // subscribed again: nothing more to do
        Thread.sleep(200);
        assertEquals(3, flushes.get());
        verify(jetStream, times(3)).subscribe(anyString(), any(Dispatcher.class), any(), anyBoolean(), any());
    }

    @Test
    @DisplayName("B2: a subscribe retry that fails because the stream is gone recreates the stream, subscribes and resyncs")
    void failedRetryProvisionsAMissingStream() throws Exception {
        JetStreamEventBus bus = new JetStreamEventBus(connections, registry);
        StreamInfo original = streamInfo(bus.desiredStream(), ZonedDateTime.parse("2026-11-01T00:00:00Z"));
        when(jsm.getStreamInfo(anyString())).thenReturn(original);
        when(jetStream.subscribe(anyString(), any(Dispatcher.class), any(), anyBoolean(), any()))
                .thenThrow(new IOException("no stream")).thenThrow(new IOException("no stream")).thenReturn(null);
        AtomicInteger flushes = new AtomicInteger();
        bus.onResync(flushes::incrementAndGet);
        connectHook(bus).run(); // the subscribe fails: not subscribed

        when(jsm.getStreamInfo(anyString())).thenThrow(mock(JetStreamApiException.class));
        StreamInfo recreated = streamInfo(bus.desiredStream(), ZonedDateTime.parse("2026-11-02T00:00:00Z"));
        when(jsm.addStream(any())).thenReturn(recreated);
        bus.checkStreamIdentity(); // the retry fails again, then the check finds the stream missing

        verify(jsm).addStream(any());
        verify(jetStream, times(3)).subscribe(anyString(), any(Dispatcher.class), any(), anyBoolean(), any());
        waitFor(() -> flushes.get() > 0);
        assertTrue(flushes.get() > 0, "the recreated stream is resynced");
    }

    @Test
    @DisplayName("B3: a resync the full control lane refuses is kept and retried shortly, not lost until the next request")
    void refusedResyncIsRetried() throws Exception {
        JetStreamEventBus bus = new JetStreamEventBus(connections, registry);
        bus.startCluster();
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        bus.subscribe(ClusterEvent.SECRET_CHANGED, e -> {
            running.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        AtomicInteger flushes = new AtomicInteger();
        bus.onResync(flushes::incrementAndGet);

        byte[] secret = event(ClusterEvent.SECRET_CHANGED, "n2");
        bus.receive(secret, 0);
        assertTrue(running.await(3, TimeUnit.SECONDS));
        for (int i = 0; i < JetStreamEventBus.LANE_CAPACITY + 3; i++) {
            bus.receive(secret, 0); // the last ones are dropped, and so is the resync they ask for
        }
        ArgumentCaptor<Runnable> retry = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).schedule(retry.capture(), eq(JetStreamEventBus.RESYNC_RETRY_MILLIS), eq(TimeUnit.MILLISECONDS));

        release.countDown();
        waitFor(() -> registry.get("eddi.cluster.events.dispatch.queue").gauge().value() == 0);
        retry.getValue().run();
        waitFor(() -> flushes.get() == 1);
        assertEquals(1, flushes.get(), "the drops coalesce into one pending retry, which flushes once the lane has room");
    }

    @Test
    @DisplayName("B2: a stream sequence that goes back means the stream was recreated")
    void sequenceGoingBackResyncs() throws Exception {
        JetStreamEventBus bus = new JetStreamEventBus(connections, registry);
        bus.startCluster();
        CountDownLatch flushed = new CountDownLatch(1);
        bus.onResync(flushed::countDown);
        bus.receive(event("x", "n2"), 10);
        bus.receive(event("x", "n2"), 11);
        assertEquals(1, flushed.getCount());
        bus.receive(event("x", "n2"), 1);
        assertTrue(flushed.await(3, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("B3: a burst of cache evictions neither delays a secret change nor grows without bound")
    void dispatchIsSplitAndBounded() throws Exception {
        JetStreamEventBus bus = new JetStreamEventBus(connections, registry);
        bus.startCluster();
        CountDownLatch release = new CountDownLatch(1);
        bus.subscribe(ClusterEvent.CACHE_EVICT, e -> {
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        CountDownLatch secret = new CountDownLatch(1);
        bus.subscribe(ClusterEvent.SECRET_CHANGED, e -> secret.countDown());
        CountDownLatch flushed = new CountDownLatch(1);
        bus.onResync(flushed::countDown);

        byte[] evict = event(ClusterEvent.CACHE_EVICT, "n2");
        for (int i = 0; i < JetStreamEventBus.LANE_CAPACITY + 5; i++) {
            bus.receive(evict, 0);
        }
        bus.receive(event(ClusterEvent.SECRET_CHANGED, "n2"), 0);

        assertTrue(secret.await(3, TimeUnit.SECONDS), "a secret change must not wait behind cache evictions");
        assertTrue(registry.counter("eddi.cluster.events.dropped").count() > 0, "the full lane drops instead of growing");
        assertTrue(flushed.await(3, TimeUnit.SECONDS), "a dropped eviction is repaired by a resync");
        release.countDown();
    }

    @Test
    @DisplayName("D7: a cluster-wide resync starts after a random delay; an administrator's own request runs at once")
    void resyncJitter() throws Exception {
        JetStreamEventBus bus = new JetStreamEventBus(connections, registry, ClusterMessageSigner.unsigned(), Duration.ofSeconds(5));
        bus.startCluster();
        AtomicInteger flushes = new AtomicInteger();
        bus.onResync(flushes::incrementAndGet);

        // A delay of 0 is possible but has a chance of 1 in 5001; retry a few times.
        boolean scheduled = false;
        for (int i = 0; i < 5 && !scheduled; i++) {
            bus.resync("cluster-wide " + i);
            try {
                verify(scheduler).schedule(any(Runnable.class), anyLong(), eq(TimeUnit.MILLISECONDS));
                scheduled = true;
            } catch (AssertionError notYet) {
                waitFor(() -> flushes.get() > 0);
            }
        }
        assertTrue(scheduled, "a jittered resync goes through the scheduler");

        JetStreamEventBus admin = new JetStreamEventBus(connections, registry, ClusterMessageSigner.unsigned(), Duration.ofSeconds(5));
        AtomicInteger adminFlushes = new AtomicInteger();
        admin.onResync(adminFlushes::incrementAndGet);
        when(jetStream.publishAsync(anyString(), any(Headers.class), any(byte[].class)))
                .thenReturn(CompletableFuture.completedFuture(null));
        admin.requestResyncAll("admin");
        waitFor(() -> adminFlushes.get() == 1);
        assertEquals(1, adminFlushes.get());
    }

    @Test
    @DisplayName("C4: signed events are accepted once; a forged, tampered, replayed or (when required) unsigned one is dropped")
    void signedEvents() throws Exception {
        ClusterMessageSigner signer = new ClusterMessageSigner(ClusterSigningConfig.of(KEY, List.of(), false, Duration.ofSeconds(60)),
                registry);
        JetStreamEventBus bus = new JetStreamEventBus(connections, registry, signer, Duration.ZERO);
        bus.startCluster();
        List<ClusterEvent> seen = new CopyOnWriteArrayList<>();
        bus.subscribe(ClusterEvent.SECRET_CHANGED, seen::add);
        String subject = "eddi.EDDI.evt." + ClusterEvent.SECRET_CHANGED;
        byte[] data = event(ClusterEvent.SECRET_CHANGED, "n2");
        Headers headers = signer.sign(subject, data, null, ClusterEvent.VERSION);

        bus.receive(subject, headers, data, 0);
        waitFor(() -> seen.size() == 1);
        bus.receive(subject, headers, data, 0); // captured and replayed
        byte[] tampered = event(ClusterEvent.SECRET_CHANGED, "n3");
        bus.receive(subject, headers, tampered, 0);
        ClusterMessageSigner attacker = new ClusterMessageSigner(
                ClusterSigningConfig.of("another-key-that-is-long-enough-to-pass", List.of(), false, Duration.ofSeconds(60)), registry);
        bus.receive(subject, attacker.sign(subject, data, null, 1), data, 0);
        // The signature covers the timestamp and the nonce: changing either one of a
        // fresh, never-delivered event's header is refused.
        byte[] fresh = event(ClusterEvent.SECRET_CHANGED, "n4");
        Headers freshHeaders = signer.sign(subject, fresh, null, ClusterEvent.VERSION);
        String sig = freshHeaders.getFirst(ClusterMessageSigner.HEADER_SIGNATURE);
        long ts = Long.parseLong(sig.replaceAll(".*;t=(\\d+);.*", "$1"));
        bus.receive(subject, withSignature(freshHeaders, sig.replace(";t=" + ts + ";", ";t=" + (ts - 1) + ";")), fresh, 0);
        bus.receive(subject, withSignature(freshHeaders, sig.replaceAll(";n=[^;]+;", ";n=AAAAAAAAAAAAAAAAAAAAAA;")), fresh, 0);
        Thread.sleep(200);
        assertEquals(1, seen.size(), "only the genuine event is handled");

        bus.receive(subject, null, event(ClusterEvent.SECRET_CHANGED, "old-node"), 0);
        waitFor(() -> seen.size() == 2);
        assertEquals(2, seen.size(), "an unsigned event from an older node is accepted while signing is not required");

        ClusterMessageSigner strict = new ClusterMessageSigner(ClusterSigningConfig.of(KEY, List.of(), true, Duration.ofSeconds(60)),
                registry);
        JetStreamEventBus strictBus = new JetStreamEventBus(connections, registry, strict, Duration.ZERO);
        List<ClusterEvent> strictSeen = new CopyOnWriteArrayList<>();
        strictBus.subscribe(ClusterEvent.SECRET_CHANGED, strictSeen::add);
        strictBus.receive(subject, null, event(ClusterEvent.SECRET_CHANGED, "old-node"), 0);
        Thread.sleep(200);
        assertTrue(strictSeen.isEmpty(), "eddi.cluster.signing.required=true refuses unsigned events");
    }

    /**
     * concurrency-cluster-1: transient events went out on core NATS unsigned, and
     * the transient dispatcher dropped the subject and headers. With
     * signing.required=true every other node refused every USER_EVENT as UNSIGNED.
     */
    @Test
    @DisplayName("C4: a transient event is signed and delivered to a node that requires signatures")
    void transientEventsAreSigned() throws Exception {
        // The publishing node, n9 — another node than the receiver, which ignores its
        // own events.
        NatsConnectionManager publisherConnections = mock(NatsConnectionManager.class);
        when(publisherConnections.node()).thenReturn(new NodeIdentity("n9", "boot9"));
        when(publisherConnections.config()).thenReturn(ClusterConfig.defaults().withMessagingType("nats"));
        when(publisherConnections.scheduler()).thenReturn(scheduler);
        when(publisherConnections.isConnected()).thenReturn(true);
        Connection publisherConnection = mock(Connection.class);
        when(publisherConnections.requireConnected()).thenReturn(publisherConnection);
        ClusterMessageSigner strict = new ClusterMessageSigner(ClusterSigningConfig.of(KEY, List.of(), true, Duration.ofSeconds(60)),
                registry);
        new JetStreamEventBus(publisherConnections, registry, strict, Duration.ZERO).publishTransient(ClusterEvent.USER_EVENT,
                Map.of("k", "v"));
        ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Headers> headers = ArgumentCaptor.forClass(Headers.class);
        ArgumentCaptor<byte[]> data = ArgumentCaptor.forClass(byte[].class);
        verify(publisherConnection).publish(subject.capture(), headers.capture(), data.capture());
        assertTrue(headers.getValue() != null && headers.getValue().getFirst(ClusterMessageSigner.HEADER_SIGNATURE) != null,
                "the transient event carries a signature");

        JetStreamEventBus receiver = new JetStreamEventBus(connections, registry, strict, Duration.ZERO);
        List<ClusterEvent> seen = new CopyOnWriteArrayList<>();
        receiver.subscribe(ClusterEvent.USER_EVENT, seen::add);
        // Delivered through the transient dispatcher the receiver creates when it
        // connects, not through receive() itself: that callback is what has to pass
        // the subject and the headers on, and what once dropped them.
        Connection receiverConnection = connections.requireConnected();
        when(receiverConnection.createDispatcher(any(MessageHandler.class))).thenReturn(mock(Dispatcher.class));
        StreamInfo info = streamInfo(receiver.desiredStream(), ZonedDateTime.parse("2026-11-01T00:00:00Z"));
        when(jsm.getStreamInfo(anyString())).thenReturn(info);
        connectHook(receiver).run();
        ArgumentCaptor<MessageHandler> transientHandler = ArgumentCaptor.forClass(MessageHandler.class);
        verify(receiverConnection).createDispatcher(transientHandler.capture());
        Message delivered = mock(Message.class);
        when(delivered.getSubject()).thenReturn(subject.getValue());
        when(delivered.hasHeaders()).thenReturn(true);
        when(delivered.getHeaders()).thenReturn(headers.getValue());
        when(delivered.getData()).thenReturn(data.getValue());
        transientHandler.getValue().onMessage(delivered);
        waitFor(() -> seen.size() == 1);
        assertEquals(1, seen.size(), "and a node requiring signatures accepts it");
    }

    @Test
    @DisplayName("C4: a genuine event refused only because the nonce cache is full resyncs; a replayed or forged one does not")
    void nonceCapacityRejectionResyncs() throws Exception {
        ClusterMessageSigner signer = new ClusterMessageSigner(
                ClusterSigningConfig.of(KEY, List.of(), true, Duration.ofSeconds(60)).withMaxRememberedNonces(1), registry);
        JetStreamEventBus bus = new JetStreamEventBus(connections, registry, signer, Duration.ZERO);
        bus.startCluster();
        AtomicInteger flushes = new AtomicInteger();
        bus.onResync(flushes::incrementAndGet);
        List<ClusterEvent> seen = new CopyOnWriteArrayList<>();
        bus.subscribe(ClusterEvent.SECRET_CHANGED, seen::add);
        String subject = "eddi.EDDI.evt." + ClusterEvent.SECRET_CHANGED;

        byte[] first = event(ClusterEvent.SECRET_CHANGED, "n2");
        Headers firstHeaders = signer.sign(subject, first, null, ClusterEvent.VERSION);
        bus.receive(subject, firstHeaders, first, 1);
        waitFor(() -> seen.size() == 1);
        bus.receive(subject, firstHeaders, first, 2); // replayed: dropped, no resync
        ClusterMessageSigner attacker = new ClusterMessageSigner(
                ClusterSigningConfig.of("another-key-that-is-long-enough-to-pass", List.of(), true, Duration.ofSeconds(60)), registry);
        byte[] forged = event(ClusterEvent.SECRET_CHANGED, "n3");
        bus.receive(subject, attacker.sign(subject, forged, null, ClusterEvent.VERSION), forged, 3); // forged: dropped, no resync
        Thread.sleep(200);
        assertEquals(0, flushes.get(), "a replayed or forged event is dropped without a resync");

        byte[] second = event(ClusterEvent.SECRET_CHANGED, "n4");
        bus.receive(subject, signer.sign(subject, second, null, ClusterEvent.VERSION), second, 4);
        waitFor(() -> flushes.get() == 1);
        assertEquals(1, flushes.get(), "the genuine event the full cache refused is repaired by a resync");
        assertEquals(1, seen.size(), "the refused event itself is not handled");

        // Its nonce was not remembered, so a copy replayed on the stream is refused for
        // capacity again. Inside the interval that costs no further flush now, only
        // one resync scheduled for the interval's end, however many copies arrive.
        Headers secondHeaders = signer.sign(subject, second, null, ClusterEvent.VERSION);
        for (int i = 0; i < 5; i++) {
            bus.receive(subject, secondHeaders, second, 5 + i);
        }
        Thread.sleep(200);
        assertEquals(1, flushes.get(), "replays inside the interval do not flush the caches again");
        ArgumentCaptor<Runnable> deferred = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler, times(1)).schedule(deferred.capture(), anyLong(), eq(TimeUnit.MILLISECONDS));
        deferred.getValue().run();
        waitFor(() -> flushes.get() == 2);
        assertEquals(2, flushes.get(), "the refusals inside the interval are repaired by one resync at its end");
    }

    @Test
    @DisplayName("an event refused because the nonce cache is full still reaches the idempotent handlers; an expired or forged one does not")
    void nonceCapacityRejectionReachesIdempotentHandlers() throws Exception {
        AtomicLong clock = new AtomicLong(System.currentTimeMillis());
        ClusterMessageSigner signer = new ClusterMessageSigner(
                ClusterSigningConfig.of(KEY, List.of(), true, Duration.ofSeconds(60)).withMaxRememberedNonces(1), registry)
                .withClock(clock::get);
        JetStreamEventBus bus = new JetStreamEventBus(connections, registry, signer, Duration.ZERO);
        bus.startCluster();
        List<String> marked = new CopyOnWriteArrayList<>();
        List<String> plain = new CopyOnWriteArrayList<>();
        bus.subscribeIdempotent(ClusterEvent.GDPR_USER_ERASED, e -> marked.add(e.originNode()));
        bus.subscribe(ClusterEvent.GDPR_USER_ERASED, e -> plain.add(e.originNode()));
        String subject = "eddi.EDDI.evt." + ClusterEvent.GDPR_USER_ERASED;

        byte[] first = event(ClusterEvent.GDPR_USER_ERASED, "n2");
        bus.receive(subject, signer.sign(subject, first, null, ClusterEvent.VERSION), first, 1);
        waitFor(() -> marked.size() == 1 && plain.size() == 1);
        assertEquals(List.of("n2"), marked, "an accepted event reaches it once");

        byte[] refused = event(ClusterEvent.GDPR_USER_ERASED, "n3");
        Headers refusedHeaders = signer.sign(subject, refused, null, ClusterEvent.VERSION);
        bus.receive(subject, refusedHeaders, refused, 2);
        waitFor(() -> marked.size() == 2);
        assertEquals(List.of("n2", "n3"), marked, "no resync marks the user as erased, so the event does");
        assertEquals(List.of("n2"), plain, "a handler that did not say it is idempotent never sees an event whose replay cannot be refused");

        ClusterMessageSigner attacker = new ClusterMessageSigner(
                ClusterSigningConfig.of("another-key-that-is-long-enough-to-pass", List.of(), true, Duration.ofSeconds(60)), registry);
        byte[] forged = event(ClusterEvent.GDPR_USER_ERASED, "n4");
        bus.receive(subject, attacker.sign(subject, forged, null, ClusterEvent.VERSION), forged, 3);
        clock.addAndGet(Duration.ofHours(48).toMillis());
        bus.receive(subject, refusedHeaders, refused, 4); // captured, and sent again two days later
        Thread.sleep(200);
        assertEquals(2, marked.size(), "neither a forged event nor an expired copy is handled");
    }

    @Test
    @DisplayName("C4: a genuine event refused as expired (signed before this node started) resyncs, rate-limited; a forged one does not")
    void expiredRejectionResyncs() throws Exception {
        ClusterMessageSigner sender = new ClusterMessageSigner(ClusterSigningConfig.of(KEY, List.of(), true, Duration.ofSeconds(60)), registry);
        // this node's clock is an hour ahead of the sender's: every event reads as
        // expired
        ClusterMessageSigner verifier = new ClusterMessageSigner(ClusterSigningConfig.of(KEY, List.of(), true, Duration.ofSeconds(60)), registry)
                .withClock(() -> System.currentTimeMillis() + 3_600_000L);
        JetStreamEventBus bus = new JetStreamEventBus(connections, registry, verifier, Duration.ZERO);
        bus.startCluster();
        AtomicInteger flushes = new AtomicInteger();
        bus.onResync(flushes::incrementAndGet);
        String subject = "eddi.EDDI.evt." + ClusterEvent.SECRET_CHANGED;

        ClusterMessageSigner attacker = new ClusterMessageSigner(
                ClusterSigningConfig.of("another-key-that-is-long-enough-to-pass", List.of(), true, Duration.ofSeconds(60)), registry);
        byte[] forged = event(ClusterEvent.SECRET_CHANGED, "n3");
        bus.receive(subject, attacker.sign(subject, forged, null, ClusterEvent.VERSION), forged, 1);
        Thread.sleep(200);
        assertEquals(0, flushes.get(), "a forged event is dropped without a resync");

        byte[] genuine = event(ClusterEvent.SECRET_CHANGED, "n2");
        Headers headers = sender.sign(subject, genuine, null, ClusterEvent.VERSION);
        bus.receive(subject, headers, genuine, 2);
        waitFor(() -> flushes.get() == 1);
        for (int i = 0; i < 5; i++) {
            bus.receive(subject, headers, genuine, 3 + i); // replays: at most one more resync, at the interval's end
        }
        Thread.sleep(200);
        assertEquals(1, flushes.get(), "replays of the refused event do not flush the caches again inside the interval");
    }

    private static Headers withSignature(Headers signed, String signature) {
        Headers copy = new Headers();
        for (String key : signed.keySet()) {
            copy.put(key, signed.get(key));
        }
        copy.put(ClusterMessageSigner.HEADER_SIGNATURE, signature);
        return copy;
    }

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
    }
}
