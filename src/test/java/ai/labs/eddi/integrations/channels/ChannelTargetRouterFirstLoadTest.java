/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.channels;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.channels.IChannelIntegrationStore;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.engine.api.IDeploymentStatusReader;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultHostAllowlist;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Requests that arrive while the router loads its configuration: before the
 * first load there is nothing to serve from, so they wait for it; afterwards
 * nobody waits.
 */
@DisplayName("ChannelTargetRouter — requests during a refresh")
@Timeout(60)
class ChannelTargetRouterFirstLoadTest {

    private static final String ID = "5262b802dc6c4008b54a";

    private final AtomicLong now = new AtomicLong(1_800_000_000_000L);
    /** Counted down when a refresh has reached the store. */
    private volatile CountDownLatch reading = new CountDownLatch(1);
    /** Holds the store's answer back until counted down. */
    private volatile CountDownLatch answer = new CountDownLatch(1);
    private volatile boolean storeDown;
    private Thread lastRequest;
    private ChannelTargetRouter router;

    @BeforeEach
    void setUp() throws Exception {
        var config = new ChannelIntegrationConfiguration();
        config.setName("ops");
        config.setChannelType("slack");
        config.setPlatformConfig(new HashMap<>(Map.of("channelId", "C_OPS", "botToken", "xoxb-1", "signingSecret", "sign-ops")));
        config.setDefaultTargetName("helper");
        var target = new ChannelTarget();
        target.setName("helper");
        target.setType(ChannelTarget.TargetType.AGENT);
        target.setTargetId("agent-1");
        config.setTargets(List.of(target));
        var descriptor = new DocumentDescriptor();
        descriptor.setResource(URI.create("eddi://ai.labs.channel/channelstore/channels/" + ID + "?version=1"));
        var channelStore = mock(IChannelIntegrationStore.class);
        when(channelStore.read(ID, 1)).thenReturn(config);
        var descriptorStore = mock(IDocumentDescriptorStore.class);
        when(descriptorStore.readDescriptors(anyString(), anyString(), anyInt(), anyInt(), anyBoolean())).thenAnswer(inv -> {
            reading.countDown();
            answer.await();
            if (storeDown) {
                throw new ResourceStoreException("down");
            }
            return List.of(descriptor);
        });
        var secretResolver = mock(SecretResolver.class);
        when(secretResolver.resolveValue(anyString(), any())).thenAnswer(inv -> inv.getArgument(0));
        router = new ChannelTargetRouter(channelStore, descriptorStore, mock(IDeploymentStatusReader.class), mock(IAgentStore.class),
                secretResolver, mock(VaultHostAllowlist.class), mock(ICacheFactory.class));
        router.clock = now::get;
    }

    @AfterEach
    void releaseThreads() {
        answer.countDown();
    }

    /** What one webhook asks first: the signing secrets of its type. */
    private CompletableFuture<Set<String>> request() {
        var result = new CompletableFuture<Set<String>>();
        lastRequest = Thread.startVirtualThread(() -> {
            try {
                result.complete(router.getSigningSecrets("slack"));
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        });
        return result;
    }

    /**
     * Returns once the request started last is in the router's time-limited wait,
     * the only one it has: the mocked read, which another thread is held in, waits
     * without a limit.
     */
    private void awaitRequestWaiting() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (lastRequest.getState() != Thread.State.TIMED_WAITING) {
            assertTrue(lastRequest.isAlive() && System.nanoTime() < deadline, "the request never waited for the load");
            Thread.onSpinWait();
        }
    }

    /** Starts the request that runs the refresh and waits until it reads. */
    private CompletableFuture<Set<String>> refreshingRequest() throws Exception {
        var refreshing = request();
        assertTrue(reading.await(20, TimeUnit.SECONDS));
        return refreshing;
    }

    private void holdNextRead() {
        reading = new CountDownLatch(1);
        answer = new CountDownLatch(1);
    }

    @Test
    @DisplayName("a request during the first load waits for it and is served")
    void waitsForTheFirstLoad() throws Exception {
        router.firstLoadWaitMs = 30_000;
        var first = refreshingRequest();
        var second = request();
        awaitRequestWaiting();
        assertFalse(second.isDone(), "there is nothing to answer from yet");

        answer.countDown();

        assertEquals(Set.of("sign-ops"), second.get(20, TimeUnit.SECONDS));
        assertEquals(Set.of("sign-ops"), first.get(20, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("the wait is limited: a store that does not answer refuses the request, it does not hold it")
    void waitIsLimited() throws Exception {
        router.firstLoadWaitMs = 100;
        var first = refreshingRequest();

        assertEquals(Set.of(), request().get(20, TimeUnit.SECONDS));
        assertFalse(first.isDone());
    }

    @Test
    @DisplayName("a failed first load releases the waiting requests at once, and the next load is waited for again")
    void failedFirstLoad() throws Exception {
        router.firstLoadWaitMs = 30_000;
        storeDown = true;
        refreshingRequest();
        var second = request();
        answer.countDown();
        assertEquals(Set.of(), second.get(20, TimeUnit.SECONDS), "released by the failure, not by the time limit");

        storeDown = false;
        holdNextRead();
        now.addAndGet(ChannelTargetRouter.RETRY_INCOMPLETE_MS);
        refreshingRequest();
        var third = request();
        awaitRequestWaiting();
        assertFalse(third.isDone());
        answer.countDown();
        assertEquals(Set.of("sign-ops"), third.get(20, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("a later refresh keeps nobody waiting: requests are served from the previous read")
    void laterRefreshDoesNotBlock() throws Exception {
        router.firstLoadWaitMs = 30_000;
        answer.countDown();
        assertEquals(Set.of("sign-ops"), router.getSigningSecrets("slack"));

        holdNextRead();
        now.addAndGet(61_000);
        var refreshing = refreshingRequest();

        assertEquals(Set.of("sign-ops"), request().get(10, TimeUnit.SECONDS));
        assertFalse(refreshing.isDone(), "the refresh is still reading");
    }

    @Test
    @DisplayName("a request during a refresh is not answered from an entry retained longer than the limit")
    void retainedEntryExpiresDuringARefresh() throws Exception {
        answer.countDown();
        assertEquals(Set.of("sign-ops"), router.getSigningSecrets("slack"));
        storeDown = true;
        now.addAndGet(61_000);
        assertEquals(Set.of("sign-ops"), router.getSigningSecrets("slack"), "retained: the read failed");

        holdNextRead();
        now.addAndGet(ChannelTargetRouter.KEEP_UNREAD_MS);
        var refreshing = refreshingRequest();

        assertEquals(Set.of(), request().get(10, TimeUnit.SECONDS));
        assertFalse(refreshing.isDone(), "the refresh is still reading");
    }
}
