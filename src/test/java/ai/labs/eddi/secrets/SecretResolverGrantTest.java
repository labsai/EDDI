/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets;

import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.engine.cluster.events.ClusterEvent;
import ai.labs.eddi.engine.cluster.events.RecordingEventBus;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The agent grant enforced where a secret is resolved (#1179).
 */
class SecretResolverGrantTest {

    private static final String AGENT_A = "aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String AGENT_B = "bbbbbbbbbbbbbbbbbbbbbbbb";
    private static final SecretReference KEY = new SecretReference("default", "openai-key");
    private static final String REF = "${vault:openai-key}";

    private ISecretProvider provider;
    private SimpleMeterRegistry meters;
    private SecretResolver resolver;

    @BeforeEach
    void setUp() throws Exception {
        provider = mock(ISecretProvider.class);
        SingleRecordReads.composedFrom(provider);
        meters = new SimpleMeterRegistry();
        when(provider.isAvailable()).thenReturn(true);
        when(provider.resolve(KEY)).thenReturn("sk-plaintext");
        grant(List.of(AGENT_A));
        resolver = resolver("enforce");
    }

    private SecretResolver resolver(String mode) {
        var r = new SecretResolver(provider, meters, 5, 100, mode);
        r.init();
        return r;
    }

    private void grant(List<String> allowedAgents) throws Exception {
        when(provider.getMetadata(KEY)).thenReturn(new SecretMetadata("default", "openai-key", Instant.now(), null, null, "c", null, allowedAgents));
    }

    private double refusals() {
        return meters.counter("eddi.vault.grant.refusals").count();
    }

    @Nested
    @DisplayName("the two cluster gaps of the deploy-time scan")
    class ClusterGaps {

        /**
         * Neither gap can be reproduced in a unit test, and neither needs to be: the
         * resolver reads no deployment record and no runtime registry, so what any scan
         * saw cannot matter to it. These tests pin that down: a scan that reports a
         * complete, empty answer, and a refusal anyway.
         * <p>
         * The scan sees no deployment of agent B — B passed the deploy gate on another
         * node after the scan read the records, or was deployed there with
         * autoDeploy=false and so has no record — and reports a complete, empty answer.
         * The resolver refuses B anyway, because it never asks the deployments.
         */
        private void assertScanMissesB() {
            IAgentFactory factory = mock(IAgentFactory.class);
            IDeploymentStore records = mock(IDeploymentStore.class);
            try {
                when(factory.getAllDeployedAgents(any())).thenReturn(List.of());
                when(records.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            var scan = new VaultGrantImpactAnalyzer(mock(VaultGrantChecker.class), factory, records).agentsLosingAccess(KEY, List.of(AGENT_A));
            assertTrue(scan.complete(), "every source was read");
            assertTrue(scan.agentsLosingAccess().isEmpty(), "and still B is not in it: complete() is not 'every deployment'");
        }

        @Test
        @DisplayName("a deployment that passed the gate on another node after the scan cannot resolve the secret")
        void deploymentRacingTheScanIsRefused() {
            assertScanMissesB();
            var e = assertThrows(SecretResolver.SecretNotGrantedException.class, () -> resolver.resolveValue(REF, SecretAccess.agent(AGENT_B)));
            assertTrue(e.getMessage().contains(AGENT_B), e.getMessage());
            assertTrue(e.getMessage().contains("/grant/agents/" + AGENT_B), "names the fix: " + e.getMessage());
            assertTrue(!e.getMessage().contains("sk-plaintext"), "never the value");
        }

        @Test
        @DisplayName("an autoDeploy=false deployment on another node cannot resolve the secret")
        void unrecordedDeploymentIsRefused() throws Exception {
            assertScanMissesB();
            assertThrows(SecretResolver.SecretNotGrantedException.class,
                    () -> resolver.resolveSecrets(Map.of("apiKey", REF, "model", "gpt"), SecretAccess.agent(AGENT_B)));
            verify(provider, never()).resolve(KEY);
            assertEquals(1.0, refusals());
        }
    }

    @Nested
    @DisplayName("the cache")
    class Cache {

        @Test
        @DisplayName("a value cached for a granted agent is not handed to an agent the grant leaves out")
        void cacheHitIsCheckedPerAgent() throws Exception {
            assertEquals("sk-plaintext", resolver.resolveValue(REF, SecretAccess.agent(AGENT_A)));
            assertEquals("sk-plaintext", resolver.resolveValue(REF, SecretAccess.agent(AGENT_A)));
            assertThrows(SecretResolver.SecretNotGrantedException.class, () -> resolver.resolveValue(REF, SecretAccess.agent(AGENT_B)));
            verify(provider, times(1)).resolve(KEY);
            assertEquals(1.0, meters.counter("eddi.vault.cache.hits").count(), "the second A read was a hit, B never reached the cache");
        }

        @Test
        @DisplayName("a narrowed grant takes effect at the next resolution, cached value or not")
        void narrowedGrantCutsOffACachedAgent() throws Exception {
            grant(List.of(AGENT_A, AGENT_B));
            assertEquals("sk-plaintext", resolver.resolveValue(REF, SecretAccess.agent(AGENT_B)));
            grant(List.of(AGENT_A));
            resolver.invalidateCache(KEY); // what every grant write does
            assertThrows(SecretResolver.SecretNotGrantedException.class, () -> resolver.resolveValue(REF, SecretAccess.agent(AGENT_B)));
        }

        @Test
        @DisplayName("a value read from the vault is released on a grant read with it, not on a cached one")
        void freshValueGetsAFreshGrant() throws Exception {
            grant(List.of(AGENT_A, AGENT_B));
            // A pre-cache check caches the grant, and only the grant.
            resolver.requireGranted(List.of(REF), SecretAccess.agent(AGENT_B), "test");
            // B is cut off by a write whose event this node never receives.
            grant(List.of(AGENT_A));

            assertThrows(SecretResolver.SecretNotGrantedException.class, () -> resolver.resolveValue(REF, SecretAccess.agent(AGENT_B)),
                    "the value comes from the vault, so the grant must too");
            verify(provider, never()).resolve(KEY);
            assertEquals("sk-plaintext", resolver.resolveValue(REF, SecretAccess.agent(AGENT_A)));
        }

        @Test
        @DisplayName("the grant is cached too: a hit reads no metadata")
        void grantIsCached() throws Exception {
            resolver.resolveValue(REF, SecretAccess.agent(AGENT_A));
            clearInvocations(provider); // the miss read the row on both sides of the value
            resolver.resolveValue(REF, SecretAccess.agent(AGENT_A));
            verify(provider, never()).getMetadata(KEY);
        }

        @Test
        @DisplayName("a grant read that races a grant write is not kept: the retry reads the new grant and refuses")
        void grantReadRacingAWriteIsNotCached() throws Exception {
            var reads = new int[]{0};
            when(provider.getMetadata(KEY)).thenAnswer(invocation -> {
                if (reads[0]++ == 0) {
                    // The write (B removed) lands while this node is still reading the old grant.
                    resolver.invalidateCache(KEY);
                    return new SecretMetadata("default", "openai-key", Instant.now(), null, null, "c", null, List.of(AGENT_A, AGENT_B));
                }
                return new SecretMetadata("default", "openai-key", Instant.now(), null, null, "c", null, List.of(AGENT_A));
            });
            // Had the stale grant been cached, the retry would hit it and admit B.
            assertThrows(SecretResolver.SecretNotGrantedException.class, () -> resolver.resolveValue(REF, SecretAccess.agent(AGENT_B)),
                    "the stale grant read during the write must neither be cached nor released on");
            // The first attempt reads the record once, with the value; the retry reads it
            // again.
            assertEquals(2, reads[0], "the retry read the grant again");
        }

        @Test
        @DisplayName("a grant narrowed between the check and the read does not release the value on the old check")
        void grantNarrowedDuringTheReadIsCheckedAgain() throws Exception {
            var writes = new int[]{0};
            when(provider.resolve(KEY)).thenAnswer(invocation -> {
                if (writes[0]++ == 0) {
                    // A's grant passed; before the value comes back, A is cut off.
                    grant(List.of(AGENT_B));
                    resolver.invalidateGrant(KEY);
                }
                return "sk-plaintext";
            });
            assertThrows(SecretResolver.SecretNotGrantedException.class, () -> resolver.resolveValue(REF, SecretAccess.agent(AGENT_A)),
                    "the value read after the grant changed is released only on a check of the new grant");
        }

        @Test
        @DisplayName("invalidations of other secrets, a bulk grant edit, do not make a resolution retry")
        void otherSecretsInvalidationsAreIgnored() throws Exception {
            when(provider.resolve(KEY)).thenAnswer(invocation -> {
                resolver.invalidateGrant(new SecretReference("default", "unrelated-key"));
                return "sk-plaintext";
            });
            assertEquals("sk-plaintext", resolver.resolveValue(REF, SecretAccess.agent(AGENT_A)));
            verify(provider, times(1)).resolve(KEY);
        }

        @Test
        @DisplayName("a resolution that reads no grant has nothing to bind, and is not retried")
        void resolutionOutsideGrantsIsNotRetried() throws Exception {
            when(provider.resolve(KEY)).thenAnswer(invocation -> {
                resolver.invalidateGrant(KEY);
                return "sk-plaintext";
            });
            assertEquals("sk-plaintext", resolver.resolveValue(REF, SecretAccess.outsideAgentGrants("test")));
            verify(provider, times(1)).resolve(KEY);
        }

        @Test
        @DisplayName("a resolution during an invalidation waits for its evictions: the old grant is never paired with the new value")
        void resolutionDuringAnInvalidationWaitsForIt() throws Exception {
            assertEquals("sk-plaintext", resolver.resolveValue(REF, SecretAccess.agent(AGENT_A)), "value and grant now cached");
            // The replacement: a new value, granted to B only.
            grant(List.of(AGENT_B));
            when(provider.resolve(KEY)).thenReturn("sk-new");
            var outcome = new AtomicReference<Object>();
            var executor = Executors.newSingleThreadExecutor();
            var waiting = new CountDownLatch(1);
            resolver.awaitingInvalidationHook = waiting::countDown;
            try {
                resolver.invalidationStartedHook = () -> {
                    // The value is evicted, the old grant (A) is still cached: A resolves now,
                    // on another thread. Without the wait it pairs that grant with sk-new.
                    executor.submit(() -> {
                        try {
                            outcome.set(resolver.resolveValue(REF, SecretAccess.agent(AGENT_A)));
                        } catch (RuntimeException e) {
                            outcome.set(e);
                        }
                    });
                    // Released only once the resolver has seen this invalidation in progress
                    // and is waiting for it: the overlap is established, not timed.
                    try {
                        assertTrue(waiting.await(10, TimeUnit.SECONDS), "the resolution never waited for the invalidation");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                };
                resolver.invalidateLocal(KEY);
                resolver.invalidationStartedHook = null;
                executor.shutdown();
                assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
            } finally {
                executor.shutdownNow();
            }
            // Exactly the refusal: a transient SecretChangingException or a
            // SecretMissingException would mean the new grant was never checked.
            assertEquals(SecretResolver.SecretNotGrantedException.class, outcome.get() == null ? null : outcome.get().getClass(),
                    "A must be refused by the new grant, got: " + outcome.get());
        }

        @Test
        @DisplayName("a pre-cache grant check between the value's eviction and the grant's refuses rather than read the old grant")
        void requireGrantedDuringAnInvalidationRefuses() throws Exception {
            assertEquals("sk-plaintext", resolver.resolveValue(REF, SecretAccess.agent(AGENT_A)), "value and grant (A) now cached");
            grant(List.of(AGENT_B)); // the replacement excludes A
            var outcome = new AtomicReference<Object>();
            resolver.invalidationStartedHook = () -> {
                // The value is evicted, the old grant (A) still cached: a caller about to
                // fetch with the new value checks the grant now. This invalidation cannot
                // finish while the hook runs, so the check must refuse, not read A's grant.
                try {
                    resolver.requireGranted(List.of(REF), SecretAccess.agent(AGENT_A), "A2A agent at test");
                    outcome.set("admitted");
                } catch (SecretResolver.SecretNotGrantedException e) {
                    outcome.set(e);
                }
            };
            resolver.invalidateLocal(KEY);
            resolver.invalidationStartedHook = null;

            assertTrue(outcome.get() instanceof SecretResolver.SecretChangingException, "got: " + outcome.get());
            var settled = assertThrows(SecretResolver.SecretNotGrantedException.class,
                    () -> resolver.requireGranted(List.of(REF), SecretAccess.agent(AGENT_A), "A2A agent at test"),
                    "and once settled, the new grant refuses A");
            assertFalse(settled instanceof SecretResolver.SecretChangingException);
            assertFalse(settled instanceof SecretResolver.SecretMissingException);
        }

        @Test
        @DisplayName("a pre-cache grant check whose grant read races an invalidation reads the grant again")
        void requireGrantedRacingAnInvalidationReadsAgain() throws Exception {
            var reads = new int[]{0};
            when(provider.getMetadata(KEY)).thenAnswer(invocation -> {
                if (reads[0]++ == 0) {
                    // The settled sample was taken; the invalidation (A removed) starts and
                    // finishes while the old grant is being read.
                    resolver.invalidateLocal(KEY);
                    return new SecretMetadata("default", "openai-key", Instant.now(), null, null, "c", null, List.of(AGENT_A));
                }
                return new SecretMetadata("default", "openai-key", Instant.now(), null, null, "c", null, List.of(AGENT_B));
            });

            var refused = assertThrows(SecretResolver.SecretNotGrantedException.class,
                    () -> resolver.requireGranted(List.of(REF), SecretAccess.agent(AGENT_A), "A2A agent at test"),
                    "the grant read across the invalidation must not admit A");
            assertFalse(refused instanceof SecretResolver.SecretChangingException, "refused by the settled grant, not as changing");
            assertEquals(2, reads[0], "the grant was read again, bound to the settled state");
        }

        @Test
        @DisplayName("an invalidation that starts between the generation sample and the settled comparison does not admit on the old grant")
        void invalidationStartingAfterTheSampleIsCaught() throws Exception {
            assertEquals("sk-plaintext", resolver.resolveValue(REF, SecretAccess.agent(AGENT_A)), "value and grant (A) now cached");
            grant(List.of(AGENT_B)); // what the invalidation below makes current
            var inside = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var invalidator = Executors.newSingleThreadExecutor();
            try {
                resolver.invalidationStartedHook = () -> {
                    // On the invalidating thread: value evicted, old grant still cached.
                    inside.countDown();
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                };
                var firstSample = new boolean[]{true};
                resolver.generationSampledHook = () -> {
                    if (firstSample[0]) {
                        firstSample[0] = false;
                        // The generation is sampled; the invalidation starts now and stops
                        // between its two evictions, before the comparison runs.
                        invalidator.submit(() -> resolver.invalidateLocal(KEY));
                        try {
                            assertTrue(inside.await(10, TimeUnit.SECONDS));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                };
                // Once the resolver sees the invalidation in progress, it may finish.
                resolver.awaitingInvalidationHook = release::countDown;

                var refused = assertThrows(SecretResolver.SecretNotGrantedException.class,
                        () -> resolver.requireGranted(List.of(REF), SecretAccess.agent(AGENT_A), "A2A agent at test"),
                        "A must not be admitted on the grant cached before the invalidation");
                assertFalse(refused instanceof SecretResolver.SecretChangingException, "refused by the settled grant (B only)");
            } finally {
                release.countDown();
                invalidator.shutdown();
                assertTrue(invalidator.awaitTermination(10, TimeUnit.SECONDS));
            }
        }

        @Test
        @DisplayName("a vault that changes during every attempt is refused as changing (retryable), not as a missing secret")
        void vaultChangingOnEveryAttemptIsRefused() throws Exception {
            when(provider.resolve(KEY)).thenAnswer(invocation -> {
                resolver.invalidateGrant(KEY);
                return "sk-plaintext";
            });
            assertThrows(SecretResolver.SecretChangingException.class, () -> resolver.resolveValue(REF, SecretAccess.agent(AGENT_A)));
            verify(provider, times(SecretResolver.GRANT_BINDING_ATTEMPTS)).resolve(KEY);
        }

        @Test
        @DisplayName("warn mode refuses nothing: a vault changing during every attempt still resolves, against the grant read now")
        void warnModeResolvesAVaultChangingOnEveryAttempt() throws Exception {
            var warn = resolver("warn");
            when(provider.resolve(KEY)).thenAnswer(invocation -> {
                warn.invalidateGrant(KEY);
                return "sk-plaintext";
            });
            assertEquals("sk-plaintext", warn.resolveValue(REF, SecretAccess.agent(AGENT_A)));
            verify(provider, times(SecretResolver.GRANT_BINDING_ATTEMPTS + 1)).resolve(KEY);
            assertEquals(0.0, meters.counter("eddi.vault.resolve.errors").count(), "it did resolve");
        }

        /**
         * The vault's single read of the record, answering {@code record} and
         * {@code value} together.
         */
        private void recordRead(SecretMetadata record, String value) throws Exception {
            when(provider.resolveWithMetadata(eq(KEY), any())).thenAnswer(invocation -> {
                Consumer<SecretMetadata> beforeDecrypt = invocation.getArgument(1);
                beforeDecrypt.accept(record);
                return new ISecretProvider.ResolvedSecret(value, record);
            });
        }

        @Test
        @DisplayName("a value replaced with its grant on another node is checked on the grant of its own record, not on the old one")
        void replacementIsCheckedOnItsOwnRecordsGrant() throws Exception {
            // Every metadata read still reports the old state, granted to A; the record
            // the value is read from is the replacement, granted to B.
            grant(List.of(AGENT_A));
            recordRead(revision("c2", List.of(AGENT_B)), "sk-new");

            var e = assertThrows(SecretResolver.SecretNotGrantedException.class, () -> resolver.resolveValue(REF, SecretAccess.agent(AGENT_A)),
                    "sk-new belongs to a revision whose grant excludes A");
            assertEquals(SecretResolver.SecretNotGrantedException.class, e.getClass(), "settled, so a refusal, not a transient one");
            assertFalse(e.getMessage().contains("sk-new"), "never the value");
            verify(provider, never()).getMetadata(KEY);
        }

        @Test
        @DisplayName("a value is read once, with its record: the value released and cached is the checked revision's")
        void valueIsReadOnceWithItsRecord() throws Exception {
            grant(List.of(AGENT_A)); // an older revision, as a separate metadata read would see it
            recordRead(revision("c2", List.of(AGENT_A)), "sk-new");

            assertEquals("sk-new", resolver.resolveValue(REF, SecretAccess.agent(AGENT_A)));
            assertEquals("sk-new", resolver.resolveValue(REF, SecretAccess.agent(AGENT_A)), "a cache hit on the record's own revision");
            verify(provider, times(1)).resolveWithMetadata(eq(KEY), any());
            verify(provider, never()).getMetadata(KEY);
        }

        @Test
        @DisplayName("a cached value is not released on a grant reloaded from a later revision: replaced on another node, then a grant-only edit here")
        void cachedValueIsNotReleasedOnALaterRevisionsGrant() throws Exception {
            var row = new AtomicReference<>(revision("c1", List.of(AGENT_A)));
            when(provider.getMetadata(KEY)).thenAnswer(invocation -> row.get());
            when(provider.resolve(KEY)).thenAnswer(invocation -> "c1".equals(row.get().checksum()) ? "sk-old" : "sk-new");
            assertEquals("sk-old", resolver.resolveValue(REF, SecretAccess.agent(AGENT_A)));

            // Replaced on another node, granted to B; its invalidation has not reached
            // this node. Then a grant-only edit here evicts the grant alone.
            row.set(revision("c2", List.of(AGENT_B)));
            resolver.invalidateGrant(KEY);

            assertEquals("sk-new", resolver.resolveValue(REF, SecretAccess.agent(AGENT_B)),
                    "the grant read now belongs to c2, so A's cached c1 value is read again, not handed to B");
        }

        @Test
        @DisplayName("an older resolution caching its value after a newer revision's grant was cached does not pair the two")
        void olderValuePublishedAfterANewerGrantIsReadAgain() throws Exception {
            var row = new AtomicReference<>(revision("c1", List.of(AGENT_A)));
            when(provider.getMetadata(KEY)).thenAnswer(invocation -> row.get());
            when(provider.resolve(KEY)).thenAnswer(invocation -> "c1".equals(row.get().checksum()) ? "sk-old" : "sk-new");
            var firstPause = new boolean[]{true};
            resolver.valueCheckedHook = () -> {
                if (firstPause[0]) {
                    firstPause[0] = false;
                    // A, checked against c1, pauses before caching. Another node replaces the
                    // secret, granted to B, and its event is late. B misses and caches c2.
                    row.set(revision("c2", List.of(AGENT_B)));
                    assertEquals("sk-new", resolver.resolveValue(REF, SecretAccess.agent(AGENT_B)));
                }
            };
            assertEquals("sk-old", resolver.resolveValue(REF, SecretAccess.agent(AGENT_A)), "A was granted the revision it read");

            // A's c1 value is now cached over B's, next to B's c2 grant.
            assertEquals("sk-new", resolver.resolveValue(REF, SecretAccess.agent(AGENT_B)),
                    "the cached c1 value does not match the c2 grant, so it is read again");
        }

        private SecretMetadata revision(String checksum, List<String> allowedAgents) {
            return new SecretMetadata("default", "openai-key", Instant.now(), null, null, checksum, null, allowedAgents);
        }

        @Test
        @DisplayName("a resolution whose grant read races an invalidation reads the grant again instead of refusing on the old one")
        void resolutionRefusalRacingAnInvalidationReadsAgain() throws Exception {
            var reads = new int[]{0};
            when(provider.getMetadata(KEY)).thenAnswer(invocation -> {
                if (reads[0]++ == 0) {
                    // The settled sample was taken; the invalidation (A added) starts and
                    // finishes while the old grant, without A, is being read.
                    resolver.invalidateLocal(KEY);
                    return new SecretMetadata("default", "openai-key", Instant.now(), null, null, "c", null, List.of(AGENT_B));
                }
                return new SecretMetadata("default", "openai-key", Instant.now(), null, null, "c", null, List.of(AGENT_A, AGENT_B));
            });

            assertEquals("sk-plaintext", resolver.resolveValue(REF, SecretAccess.agent(AGENT_A)),
                    "the refusal came from a grant that changed meanwhile; the settled grant admits A");
            // Once racing, then once, with the value, in the settled attempt.
            assertEquals(2, reads[0], "the grant was read again, bound to the settled state");
        }

        @Test
        @DisplayName("a grant changed on another node reaches this node's grant cache through the cluster event")
        void clusterEventEvictsTheGrant() throws Exception {
            var bus = new RecordingEventBus();
            var clustered = new SecretResolver(provider, meters, 5, 100, "enforce");
            clustered.clusterEvents = bus;
            clustered.init();
            grant(List.of(AGENT_A, AGENT_B));
            clustered.resolveValue(REF, SecretAccess.agent(AGENT_B));
            grant(List.of(AGENT_A));
            bus.deliver(ClusterEvent.SECRET_CHANGED, Map.of("tenantId", "default", "keyName", "openai-key"));
            assertThrows(SecretResolver.SecretNotGrantedException.class, () -> clustered.resolveValue(REF, SecretAccess.agent(AGENT_B)));
        }

        @Test
        @DisplayName("a grant-only change evicts the grant, on every node, without notifying the listeners that close clients")
        void grantOnlyChangeKeepsClients() throws Exception {
            var bus = new RecordingEventBus();
            var clustered = new SecretResolver(provider, meters, 5, 100, "enforce");
            clustered.clusterEvents = bus;
            clustered.init();
            var notified = new ArrayList<SecretReference>();
            clustered.registerInvalidationListener(notified::add);
            grant(List.of(AGENT_A, AGENT_B));
            clustered.resolveValue(REF, SecretAccess.agent(AGENT_B));
            grant(List.of(AGENT_A));

            bus.deliver(ClusterEvent.SECRET_CHANGED, Map.of("tenantId", "default", "keyName", "openai-key", "grantOnly", true));

            assertThrows(SecretResolver.SecretNotGrantedException.class, () -> clustered.resolveValue(REF, SecretAccess.agent(AGENT_B)));
            assertTrue(notified.isEmpty(), "no client may be closed for a grant-only edit");
            // Read by an agent still granted, so the plaintext cache is actually consulted
            // (B is refused before it): still one provider read, the cache was kept.
            assertEquals("sk-plaintext", clustered.resolveValue(REF, SecretAccess.agent(AGENT_A)));
            verify(provider, times(1)).resolve(KEY);
        }

        @Test
        @DisplayName("invalidateGrant takes effect locally and announces a grant-only change")
        void invalidateGrantIsLocalAndAnnounced() throws Exception {
            var bus = new RecordingEventBus();
            var clustered = new SecretResolver(provider, meters, 5, 100, "enforce");
            clustered.clusterEvents = bus;
            clustered.init();
            grant(List.of(AGENT_A, AGENT_B));
            clustered.resolveValue(REF, SecretAccess.agent(AGENT_B));
            grant(List.of(AGENT_A));

            clustered.invalidateGrant(KEY);

            assertThrows(SecretResolver.SecretNotGrantedException.class, () -> clustered.resolveValue(REF, SecretAccess.agent(AGENT_B)));
            assertTrue(bus.published.stream().anyMatch(p -> Boolean.TRUE.equals(p.payload().get("grantOnly"))), "the cluster is told");
        }
    }

    @Nested
    @DisplayName("who asks")
    class Accesses {

        @Test
        void agentWithoutIdOnlyResolvesSecretsOpenToEveryAgent() throws Exception {
            assertThrows(SecretResolver.SecretNotGrantedException.class, () -> resolver.resolveValue(REF, SecretAccess.agent(null)));
            assertThrows(SecretResolver.SecretNotGrantedException.class, () -> resolver.resolveValue(REF, null));
            grant(List.of("*"));
            resolver.invalidateLocal(KEY);
            assertEquals("sk-plaintext", resolver.resolveValue(REF, SecretAccess.agent(null)));
        }

        @Test
        void withoutAgentNeedsTheWildcard() throws Exception {
            var e = assertThrows(SecretResolver.SecretNotGrantedException.class,
                    () -> resolver.resolveValue(REF, SecretAccess.withoutAgent("knowledge base ingestion")));
            assertTrue(e.getMessage().contains("[\"*\"]"), e.getMessage());
            grant(null); // a legacy secret with no list is open
            resolver.invalidateLocal(KEY);
            assertEquals("sk-plaintext", resolver.resolveValue(REF, SecretAccess.withoutAgent("knowledge base ingestion")));
        }

        @Test
        void outsideAgentGrantsDoesNotReadTheGrant() throws Exception {
            // The value and its record are one read: a record that cannot be read leaves
            // the reference unresolved, as any failed read does, but refuses nothing
            // outside agent grants.
            doThrow(new ISecretProvider.SecretProviderException("record unreadable")).when(provider).getMetadata(KEY);
            assertEquals(REF, assertDoesNotThrow(() -> resolver.resolveValue(REF, SecretAccess.outsideAgentGrants("outbound proxy"))));
            assertEquals(0.0, refusals());
        }

        @Test
        void grantedAgentResolves() {
            assertEquals("Bearer sk-plaintext", resolver.resolveValue("Bearer " + REF, SecretAccess.agent(AGENT_A)));
        }
    }

    @Nested
    @DisplayName("failure modes")
    class Failures {

        @Test
        @DisplayName("an unreadable grant refuses (fail closed) as a temporary condition, not as a denial")
        void unreadableGrantRefuses() throws Exception {
            when(provider.getMetadata(KEY)).thenThrow(new ISecretProvider.SecretProviderException("db down"));
            double before = refusals();
            var e = assertThrows(SecretResolver.SecretChangingException.class, () -> resolver.resolveValue(REF, SecretAccess.agent(AGENT_A)));
            assertTrue(e.getMessage().contains("could not be read") && e.getMessage().contains("access list"), e.getMessage());
            assertFalse(e.getMessage().contains("Fix (") || e.getMessage().contains("temporary"), e.getMessage());
            assertEquals(before, refusals(), "an outage is not a refusal, so a background job retries instead of dead-lettering");
            verify(provider, never()).resolve(KEY);
        }

        @Test
        @DisplayName("a missing secret is left unresolved, as before")
        void missingSecretPassesThrough() throws Exception {
            when(provider.getMetadata(KEY)).thenThrow(new ISecretProvider.SecretNotFoundException("gone"));
            assertEquals(REF, resolver.resolveValue(REF, SecretAccess.agent(AGENT_A)));
        }

        @Test
        void warnModeLogsAndResolves() throws Exception {
            var warn = resolver("warn");
            assertEquals("sk-plaintext", warn.resolveValue(REF, SecretAccess.agent(AGENT_B)));
            assertEquals(0.0, refusals());
        }

        @Test
        void offModeReadsNoGrant() throws Exception {
            var off = resolver("off");
            off.requireGranted(List.of(REF), SecretAccess.agent(AGENT_B), "test");
            verify(provider, never()).getMetadata(KEY);
            // A resolution reads the record with its value: one that cannot be read leaves
            // the reference unresolved, but refuses nothing when grants are off.
            doThrow(new ISecretProvider.SecretProviderException("record unreadable")).when(provider).getMetadata(KEY);
            assertEquals(REF, assertDoesNotThrow(() -> off.resolveValue(REF, SecretAccess.agent(AGENT_B))));
            assertEquals(0.0, refusals());
        }

        @Test
        void unknownModeFailsConstruction() {
            assertThrows(IllegalArgumentException.class, () -> new SecretResolver(provider, meters, 5, 100, "enforced"));
        }
    }

    @Nested
    @DisplayName("requireGranted, for callers with a cache of their own")
    class RequireGranted {

        @Test
        void refusesWithoutResolvingAnything() throws Exception {
            assertThrows(SecretResolver.SecretNotGrantedException.class,
                    () -> resolver.requireGranted(Map.of("apiKey", REF), SecretAccess.agent(AGENT_B), "LLM provider 'openai'"));
            verify(provider, never()).resolve(KEY);
        }

        @Test
        void admitsTheGrantedAgent() {
            assertDoesNotThrow(() -> resolver.requireGranted(Map.of("apiKey", REF), SecretAccess.agent(AGENT_A), "LLM provider 'openai'"));
        }

        @Test
        @DisplayName("a missing secret is refused, as a configuration error: a cached client may still carry its old value")
        void missingSecretRefused() throws Exception {
            when(provider.getMetadata(KEY)).thenThrow(new ISecretProvider.SecretNotFoundException("gone"));
            var e = assertThrows(SecretResolver.SecretMissingException.class,
                    () -> resolver.requireGranted(List.of(REF), SecretAccess.agent(AGENT_A), "MCP server 'x'"));
            assertTrue(e.getMessage().contains("does not exist"), e.getMessage());
            assertEquals(0.0, refusals(), "a missing secret is not a grant refusal");
        }

        @Test
        @DisplayName("warn mode admits an agent the grant leaves out, without counting a refusal")
        void warnModeAdmits() {
            var warn = resolver("warn");
            assertDoesNotThrow(() -> warn.requireGranted(List.of(REF), SecretAccess.agent(AGENT_B), "x"));
            assertEquals(0.0, refusals());
        }

        @Test
        @DisplayName("warn mode still refuses a missing secret, which has nothing to admit")
        void warnModeRefusesAMissingSecret() throws Exception {
            when(provider.getMetadata(KEY)).thenThrow(new ISecretProvider.SecretNotFoundException("gone"));
            var warn = resolver("warn");
            assertThrows(SecretResolver.SecretMissingException.class, () -> warn.requireGranted(List.of(REF), SecretAccess.agent(AGENT_A), "x"));
            assertEquals(0.0, refusals());
        }

        @Test
        @DisplayName("a refusal is a SecretNotGrantedException but not a SecretMissingException, and is counted")
        void refusalIsCounted() {
            var e = assertThrows(SecretResolver.SecretNotGrantedException.class,
                    () -> resolver.requireGranted(List.of(REF), SecretAccess.agent(AGENT_B), "x"));
            assertFalse(e instanceof SecretResolver.SecretMissingException);
            assertEquals(1.0, refusals());
        }

        @Test
        void reservedNamesAndPlainValuesAreSkipped() throws Exception {
            assertDoesNotThrow(() -> resolver.requireGranted(List.of("plain", "${vault:" + SecretReference.AGENT_SIGNING_KEY_PREFIX + "x}"),
                    SecretAccess.agent(AGENT_B), "x"));
        }

        @Test
        void vaultNotConfiguredDoesNothing() throws Exception {
            when(provider.isAvailable()).thenReturn(false);
            assertDoesNotThrow(() -> resolver.requireGranted(List.of(REF), SecretAccess.agent(AGENT_B), "x"));
        }
    }

    @Test
    @DisplayName("a cache-miss read the record's grant refuses publishes that grant, so a later cached check refuses too")
    void refusedCacheMissPublishesTheObservedGrant() throws Exception {
        // The grant cache holds [A]; no value is cached.
        resolver.requireGranted(List.of(REF), SecretAccess.agent(AGENT_A), "test");
        // The record no longer admits A, and this node has not been told.
        grant(List.of(AGENT_B));

        assertThrows(SecretResolver.SecretNotGrantedException.class, () -> resolver.resolveValue(REF, SecretAccess.agent(AGENT_A)));

        assertThrows(SecretResolver.SecretNotGrantedException.class,
                () -> resolver.requireGranted(List.of(REF), SecretAccess.agent(AGENT_A), "test"),
                "a cached check must not admit what the record just refused");
        verify(provider, never()).resolve(KEY);
    }
}
