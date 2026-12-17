/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets;

import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link SecretResolver#credentialBinding}: the fingerprint an OAuth token is
 * bound to (#1179). It must change with everything that decides whether the
 * token may still be handed out, and with nothing else.
 */
class SecretResolverCredentialBindingTest {

    private static final SecretReference KEY = new SecretReference("default", "crm-client-secret");
    private static final SecretReference OTHER_KEY = new SecretReference("default", "crm-client-secret-2");
    private static final String REF = "${vault:crm-client-secret}";
    private static final String OTHER_REF = "${vault:crm-client-secret-2}";
    private static final String AGENT_A = "aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String AGENT_B = "bbbbbbbbbbbbbbbbbbbbbbbb";

    private ISecretProvider provider;
    private SecretResolver resolver;

    /**
     * The stored records the fake provider's single-record read answers from: the
     * value and the metadata of one row, read together as the vault reads them.
     */
    private final Map<SecretReference, SecretMetadata> records = new ConcurrentHashMap<>();
    private final Map<SecretReference, String> values = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() throws Exception {
        provider = mock(ISecretProvider.class);
        when(provider.isAvailable()).thenReturn(true);
        stored(KEY, "h1:checksum-1", List.of(AGENT_A, AGENT_B));
        stored(OTHER_KEY, "h1:checksum-1", List.of(AGENT_A, AGENT_B));
        when(provider.resolveWithMetadata(any(), any())).thenAnswer(inv -> {
            SecretReference key = inv.getArgument(0);
            if (key == null) {
                return null; // a stubbing call, with matchers
            }
            Consumer<SecretMetadata> beforeDecrypt = inv.getArgument(1);
            SecretMetadata record = records.get(key);
            if (record == null) {
                throw new ISecretProvider.SecretNotFoundException("gone");
            }
            if (beforeDecrypt != null) {
                beforeDecrypt.accept(record);
            }
            return new ISecretProvider.ResolvedSecret(values.get(key), record);
        });
        when(provider.resolve(any())).thenAnswer(inv -> {
            SecretReference key = inv.getArgument(0);
            String value = key == null ? null : values.get(key);
            if (value == null) {
                throw new ISecretProvider.SecretNotFoundException("gone");
            }
            return value;
        });
        resolver = new SecretResolver(provider, new SimpleMeterRegistry(), 5, 100, "enforce");
        resolver.init();
    }

    private void stored(SecretReference key, String checksum, List<String> allowedAgents) throws Exception {
        stored(new SecretMetadata(key.tenantId(), key.keyName(), Instant.now(), null, null, checksum, null, allowedAgents));
    }

    private void stored(SecretMetadata metadata) throws Exception {
        var key = new SecretReference(metadata.tenantId(), metadata.keyName());
        records.put(key, metadata);
        when(provider.getMetadata(key)).thenReturn(metadata);
    }

    @Test
    @DisplayName("the same secret, revision and grant give the same fingerprint, whatever order the grant lists its agents in")
    void stableForAnUnchangedSecret() throws Exception {
        String first = resolver.credentialBinding(REF, true);
        stored(KEY, "h1:checksum-1", List.of(AGENT_B, AGENT_A));

        assertEquals(first, resolver.credentialBinding(REF, true));
        assertTrue(first.startsWith("v1:"));
        assertFalse(first.contains("checksum-1"), "the fingerprint carries no part of the checksum it was taken over");
    }

    @Test
    @DisplayName("a rotated value changes the fingerprint")
    void rotationChangesIt() throws Exception {
        String before = resolver.credentialBinding(REF, true);
        stored(KEY, "h1:checksum-2", List.of(AGENT_A, AGENT_B));

        assertNotEquals(before, resolver.credentialBinding(REF, true));
    }

    @Test
    @DisplayName("a changed grant changes the fingerprint")
    void grantChangeChangesIt() throws Exception {
        String before = resolver.credentialBinding(REF, true);
        stored(KEY, "h1:checksum-1", List.of(AGENT_A));

        assertNotEquals(before, resolver.credentialBinding(REF, true));
    }

    @Test
    @DisplayName("another secret with the same value and grant has another fingerprint: a repointed variable is a change")
    void anotherSecretHasAnotherFingerprint() {
        assertNotEquals(resolver.credentialBinding(REF, true), resolver.credentialBinding(OTHER_REF, true));
    }

    @Test
    @DisplayName("the cached read answers from the grant cache; the fresh read goes to the vault and refreshes the cache")
    void cachedAndFreshReads() throws Exception {
        String before = resolver.credentialBinding(REF, true);
        stored(KEY, "h1:checksum-2", List.of(AGENT_A, AGENT_B)); // rotated where this node did not see it

        assertEquals(before, resolver.credentialBinding(REF, false), "the cached state, until an invalidation or the TTL");
        String fresh = resolver.credentialBinding(REF, true);
        assertNotEquals(before, fresh);
        assertEquals(fresh, resolver.credentialBinding(REF, false), "the fresh read replaced the cached entry");
        verify(provider, times(2)).getMetadata(KEY);
    }

    @Test
    @DisplayName("nothing to bind to: no vault, no single vault reference, a reserved key, a missing secret")
    void nothingToBindTo() throws Exception {
        when(provider.getMetadata(OTHER_KEY)).thenThrow(new ISecretProvider.SecretNotFoundException("gone"));
        assertNull(resolver.credentialBinding(OTHER_REF, true));
        assertNull(resolver.credentialBinding("plain-text", true));
        assertNull(resolver.credentialBinding(null, true));
        assertNull(resolver.credentialBinding("${vault:agent-signing-key:" + AGENT_A + "}", true));

        when(provider.isAvailable()).thenReturn(false);
        assertNull(resolver.credentialBinding(REF, true));
        verify(provider, never()).getMetadata(KEY);
    }

    // ── resolveWithBinding: the value and the fingerprint of the revision it was
    // read from ──

    private void storedValue(SecretReference key, String value) throws Exception {
        values.put(key, value);
    }

    @Test
    @DisplayName("a value cached before a replacement on another node is never paired with the new revision's fingerprint")
    void staleCachedValueIsNotBoundToTheNewRevision() throws Exception {
        SecretAccess tokenEndpoint = SecretAccess.outsideAgentGrants("OAuth token endpoint of a connection");
        storedValue(KEY, "old-secret");
        assertEquals("old-secret", resolver.resolveValue(REF, tokenEndpoint)); // cached on this node, revision unrecorded

        // Replaced on another node; this node has not received the invalidation.
        stored(KEY, "h1:checksum-2", List.of(AGENT_A, AGENT_B));
        storedValue(KEY, "new-secret");
        String newBinding = resolver.credentialBinding(REF, true);
        SecretResolver.BoundValue bound = resolver.resolveWithBinding(REF, tokenEndpoint);

        assertEquals("new-secret", bound.value(), "read from the vault, not the cache");
        assertEquals(newBinding, bound.binding(), "and bound to the revision it was read from");
    }

    @Test
    @DisplayName("the fingerprint returned with a value is the one credentialBinding gives for the same state")
    void boundFingerprintEqualsTheStandaloneOne() throws Exception {
        storedValue(KEY, "secret");

        SecretResolver.BoundValue bound = resolver.resolveWithBinding(REF, SecretAccess.agent(AGENT_A));

        assertEquals("secret", bound.value());
        assertEquals(resolver.credentialBinding(REF, true), bound.binding());
        assertEquals(resolver.credentialBinding(REF, false), bound.binding());
    }

    @Test
    @DisplayName("a value replaced and restored around the read is bound to the record it was decrypted from, not the restored state")
    void replacedAndRestoredIsBoundToTheRecordRead() throws Exception {
        // The restored state (A) is what every metadata read on either side of the
        // value would report; the record the value is decrypted from is the
        // intervening one (B), granted to AGENT_B only.
        SecretMetadata intervening = new SecretMetadata(KEY.tenantId(), KEY.keyName(), Instant.now(), null, null, "h1:checksum-B", null,
                List.of(AGENT_B));
        records.put(KEY, intervening);
        values.put(KEY, "B-secret");
        String restoredBinding = resolver.credentialBinding(REF, true); // getMetadata still answers A

        SecretResolver.BoundValue bound = resolver.resolveWithBinding(REF, SecretAccess.outsideAgentGrants("test"));

        assertEquals("B-secret", bound.value());
        assertNotEquals(restoredBinding, bound.binding(), "a token minted with B must never be stored under A's fingerprint");
        stored(intervening);
        assertEquals(resolver.credentialBinding(REF, true), bound.binding(), "it is B's fingerprint");
        verify(provider, times(1)).resolveWithMetadata(eq(KEY), any());
        verify(provider, never()).resolve(KEY);
    }

    @Test
    @DisplayName("the grant is checked on the record the value comes from: the intervening state's grant refuses, whatever the metadata reads say")
    void grantOfTheRecordReadIsChecked() throws Exception {
        records.put(KEY, new SecretMetadata(KEY.tenantId(), KEY.keyName(), Instant.now(), null, null, "h1:checksum-B", null, List.of(AGENT_B)));
        values.put(KEY, "B-secret");

        assertThrows(SecretResolver.SecretNotGrantedException.class, () -> resolver.resolveWithBinding(REF, SecretAccess.agent(AGENT_A)));
    }

    @Test
    @DisplayName("a grant-only edit completing after the grant check is not released past: the read is retried and the removed agent refused")
    void grantEditAfterTheCheckRefusesTheValue() throws Exception {
        values.put(KEY, "secret");
        AtomicInteger reads = new AtomicInteger();
        when(provider.resolveWithMetadata(eq(KEY), any())).thenAnswer(inv -> {
            Consumer<SecretMetadata> beforeDecrypt = inv.getArgument(1);
            SecretMetadata record = records.get(KEY);
            int read = reads.getAndIncrement();
            beforeDecrypt.accept(record);
            if (read == 0) {
                // the grant-only edit lands (and invalidates locally) after A was admitted
                stored(KEY, "h1:checksum-1", List.of(AGENT_B));
                resolver.invalidateGrantLocal(KEY);
            }
            return new ISecretProvider.ResolvedSecret("secret", record);
        });

        assertThrows(SecretResolver.SecretNotGrantedException.class, () -> resolver.resolveWithBinding(REF, SecretAccess.agent(AGENT_A)));
        assertEquals(2, reads.get(), "retried once against the new grant");
    }

    @Test
    @DisplayName("a provider that cannot read a value with its metadata binds nothing: the read fails rather than fall back to two reads")
    void providerWithoutTheSingleReadFails() throws Exception {
        storedValue(KEY, "secret");
        when(provider.resolveWithMetadata(eq(KEY), any())).thenReturn(null);
        assertThrows(SecretResolver.CredentialBindingUnavailableException.class,
                () -> resolver.resolveWithBinding(REF, SecretAccess.outsideAgentGrants("test")));

        when(provider.resolveWithMetadata(eq(KEY), any())).thenThrow(new IllegalStateException("driver failure"));
        assertThrows(SecretResolver.CredentialBindingUnavailableException.class,
                () -> resolver.resolveWithBinding(REF, SecretAccess.outsideAgentGrants("test")));
        verify(provider, never()).resolve(KEY);
    }

    // ── ordinary resolution reads the value with its own record, in every mode ──

    @Test
    @DisplayName("an ordinary resolution checks the grant of the record the value comes from, whatever the metadata reads say")
    void ordinaryResolutionChecksTheGrantOfTheRecordRead() throws Exception {
        // Every metadata read reports the restored state (both agents); the record the
        // value would be decrypted from is the intervening one, granted to B only.
        records.put(KEY, new SecretMetadata(KEY.tenantId(), KEY.keyName(), Instant.now(), null, null, "h1:checksum-B", null, List.of(AGENT_B)));
        values.put(KEY, "B-secret");

        assertThrows(SecretResolver.SecretNotGrantedException.class, () -> resolver.resolveValue(REF, SecretAccess.agent(AGENT_A)));
        verify(provider, never()).resolve(KEY);
        verify(provider, never()).getMetadata(KEY);
    }

    @Test
    @DisplayName("a value replaced and restored around the read is cached as the record it came from, never as the restored revision")
    void replacedAndRestoredIsNotCachedAsTheRestoredRevision() throws Exception {
        for (SecretAccess access : List.of(SecretAccess.agent(AGENT_A), SecretAccess.outsideAgentGrants("A2A session"))) {
            resolver.invalidateAllLocal();
            // A (h1:checksum-1) is what the metadata reads report on both sides; the
            // record read is B.
            SecretMetadata intervening = new SecretMetadata(KEY.tenantId(), KEY.keyName(), Instant.now(), null, null, "h1:checksum-B", null,
                    List.of(AGENT_A, AGENT_B));
            records.put(KEY, intervening);
            values.put(KEY, "B-secret");
            assertEquals("B-secret", resolver.resolveValue(REF, access), "the value of the record read");

            // Restored to A on another node; this node has applied no invalidation, but a
            // fresh read of the row learns A.
            records.put(KEY, new SecretMetadata(KEY.tenantId(), KEY.keyName(), Instant.now(), null, null, "h1:checksum-1", null,
                    List.of(AGENT_A, AGENT_B)));
            values.put(KEY, "A-secret");
            resolver.credentialBinding(REF, true);

            assertEquals("A-secret", resolver.resolveValue(REF, access),
                    "the cached B carries B's revision, so it is not released on the restored state's grant: " + access.describe());
        }
    }

    @Test
    @DisplayName("an ordinary resolution's record is read once: no metadata read on either side of the value")
    void ordinaryResolutionReadsTheRecordOnce() throws Exception {
        storedValue(KEY, "secret");

        for (String mode : List.of("enforce", "warn", "off")) {
            var other = new SecretResolver(provider, new SimpleMeterRegistry(), 5, 100, mode);
            other.init();
            assertEquals("secret", other.resolveValue(REF, SecretAccess.agent(AGENT_A)), mode);
            assertEquals("secret", other.resolveValue(REF, SecretAccess.outsideAgentGrants("test")), mode + ", from the cache");
        }
        verify(provider, times(3)).resolveWithMetadata(eq(KEY), any());
        verify(provider, never()).getMetadata(KEY);
        verify(provider, never()).resolve(KEY);
    }

    @Test
    @DisplayName("the grant is checked as resolveValue checks it: an agent it leaves out gets nothing")
    void grantIsChecked() throws Exception {
        stored(KEY, "h1:checksum-1", List.of(AGENT_B));
        storedValue(KEY, "secret");

        assertThrows(SecretResolver.SecretNotGrantedException.class, () -> resolver.resolveWithBinding(REF, SecretAccess.agent(AGENT_A)));
        verify(provider, never()).resolve(KEY);
    }

    @Test
    @DisplayName("a missing secret is left unresolved and bound to nothing; an unreadable record fails")
    void missingAndUnreadable() throws Exception {
        records.remove(OTHER_KEY);
        SecretResolver.BoundValue missing = resolver.resolveWithBinding(OTHER_REF, SecretAccess.outsideAgentGrants("test"));
        assertEquals(OTHER_REF, missing.value());
        assertNull(missing.binding());

        when(provider.resolveWithMetadata(eq(KEY), any())).thenThrow(new ISecretProvider.SecretProviderException("vault sealed"));
        assertThrows(SecretResolver.CredentialBindingUnavailableException.class,
                () -> resolver.resolveWithBinding(REF, SecretAccess.outsideAgentGrants("test")));
    }

    @Test
    @DisplayName("a resolution outside agent grants gets the rotated value once this node knows the new revision")
    void rotatedValueReachesAnAccessOutsideGrants() throws Exception {
        SecretAccess a2aSession = SecretAccess.outsideAgentGrants("A2A session");
        storedValue(KEY, "R1");
        assertEquals("R1", resolver.resolveValue(REF, a2aSession));

        // Rotated on another node whose invalidation this node missed; any fresh read
        // of the row here (a grant check, a binding read) learns the new revision.
        stored(KEY, "h1:checksum-2", List.of(AGENT_A, AGENT_B));
        storedValue(KEY, "R2");
        resolver.credentialBinding(REF, true);

        assertEquals("R2", resolver.resolveValue(REF, a2aSession), "a cached value of a superseded revision must not be sent");
    }

    @Test
    @DisplayName("a value of the current revision is served from the cache, outside agent grants too")
    void currentRevisionIsServedFromTheCache() throws Exception {
        SecretAccess a2aSession = SecretAccess.outsideAgentGrants("A2A session");
        storedValue(KEY, "R1");

        assertEquals("R1", resolver.resolveValue(REF, a2aSession));
        assertEquals("R1", resolver.resolveValue(REF, a2aSession));

        verify(provider, times(1)).resolveWithMetadata(eq(KEY), any());
    }

    @Test
    @DisplayName("the rotated value reaches an access outside grants under warn and off as well")
    void rotatedValueReachesItInEveryMode() throws Exception {
        for (String mode : List.of("warn", "off")) {
            var other = new SecretResolver(provider, new SimpleMeterRegistry(), 5, 100, mode);
            other.init();
            stored(KEY, "h1:checksum-1", List.of(AGENT_A, AGENT_B));
            storedValue(KEY, "R1");
            assertEquals("R1", other.resolveValue(REF, SecretAccess.agent(AGENT_A)), mode);

            stored(KEY, "h1:checksum-2", List.of(AGENT_A, AGENT_B));
            storedValue(KEY, "R2");
            other.credentialBinding(REF, true);

            assertEquals("R2", other.resolveValue(REF, SecretAccess.agent(AGENT_A)), mode);
        }
    }

    private static SecretMetadata withHosts(SecretReference key, List<String> allowedHosts) {
        return new SecretMetadata(key.tenantId(), key.keyName(), Instant.now(), null, null, "h1:checksum-1", null, List.of(AGENT_A, AGENT_B),
                allowedHosts);
    }

    @Test
    @DisplayName("the revision check sees the record the value is read from: a host list narrowed by the time of the read refuses")
    void revisionCheckSeesTheRecordRead() throws Exception {
        // The metadata read on its own still lists idp.example.com; the record the
        // value would be decrypted from no longer does. allowedHosts is not covered by
        // the checksum, so only a check on that record can see the narrowing.
        stored(withHosts(KEY, List.of("idp.example.com")));
        records.put(KEY, withHosts(KEY, List.of("other.example.com")));
        storedValue(KEY, "secret");
        List<List<String>> checked = new ArrayList<>();

        assertThrows(IllegalStateException.class, () -> resolver.resolveWithBinding(REF, SecretAccess.outsideAgentGrants("test"), metadata -> {
            checked.add(metadata.allowedHosts());
            if (!metadata.allowedHosts().contains("idp.example.com")) {
                throw new IllegalStateException("not on allowedHosts");
            }
        }));
        assertEquals(List.of(List.of("other.example.com")), checked, "checked once, on the record read, and refused there");
    }

    @Test
    @DisplayName("a revision the check refuses is never decrypted, and its refusal reaches the caller unchanged")
    void revisionRefusedBeforeTheReadIsNotDecrypted() throws Exception {
        storedValue(KEY, "secret");
        var refusal = new IllegalStateException("refused");

        var thrown = assertThrows(IllegalStateException.class,
                () -> resolver.resolveWithBinding(REF, SecretAccess.outsideAgentGrants("test"), metadata -> {
                    throw refusal;
                }));
        assertEquals(refusal, thrown, "a check's verdict, not a vault outage");
        verify(provider, never()).resolve(KEY);
    }

    // ── bindingAdmits: admission and fingerprint from one snapshot ──

    @Test
    @DisplayName("a credential is released on the snapshot whose fingerprint it carries, only when that snapshot's grant admits the agent")
    void bindingAdmitsOnTheMatchingSnapshotOnly() throws Exception {
        stored(KEY, "h1:checksum-1", List.of(AGENT_B));
        String narrow = resolver.credentialBinding(REF, true);
        stored(KEY, "h1:checksum-1", List.of(AGENT_A, AGENT_B));
        String wide = resolver.credentialBinding(REF, true); // cached: wide

        assertTrue(resolver.bindingAdmits(REF, wide, SecretAccess.agent(AGENT_A), "test"));
        // A token of the narrow state: the cached wide snapshot has another
        // fingerprint and decides nothing; a fresh read finds the wide state too.
        assertFalse(resolver.bindingAdmits(REF, narrow, SecretAccess.agent(AGENT_A), "test"));

        // Narrowed now: the snapshot carrying the token's fingerprint refuses AGENT_A,
        // even though a check of the earlier, wider grant admitted it.
        stored(KEY, "h1:checksum-1", List.of(AGENT_B));
        assertThrows(SecretResolver.SecretNotGrantedException.class,
                () -> resolver.bindingAdmits(REF, narrow, SecretAccess.agent(AGENT_A), "test"));
        assertTrue(resolver.bindingAdmits(REF, narrow, SecretAccess.agent(AGENT_B), "test"));
        assertFalse(resolver.bindingAdmits(REF, null, SecretAccess.agent(AGENT_B), "test"));
    }

    @Test
    @DisplayName("a cached snapshot that matches decides on its own grant: one narrowed locally refuses without a vault read")
    void cachedMatchingSnapshotDecides() throws Exception {
        stored(KEY, "h1:checksum-1", List.of(AGENT_B));
        String narrow = resolver.credentialBinding(REF, true); // cached: narrow

        assertThrows(SecretResolver.SecretNotGrantedException.class,
                () -> resolver.bindingAdmits(REF, narrow, SecretAccess.agent(AGENT_A), "test"));
        verify(provider, times(1)).getMetadata(KEY);
    }

    // ── the grant cache keeps the newest observation ──

    @Test
    @DisplayName("an older metadata read finishing late does not undo a rotation this node has observed")
    void olderMetadataReadDoesNotUndoAnObservedRotation() throws Exception {
        SecretAccess a2aSession = SecretAccess.outsideAgentGrants("A2A session");
        storedValue(KEY, "R1");
        assertEquals("R1", resolver.resolveValue(REF, a2aSession)); // cached with revision checksum-1

        // A metadata read of R1 starts and pauses before it publishes.
        SecretMetadata r1 = records.get(KEY);
        var paused = new AtomicBoolean(true);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(provider.getMetadata(KEY)).thenAnswer(inv -> {
            if (paused.compareAndSet(true, false)) {
                entered.countDown();
                // A wait that timed out fails the worker, and with it the test, rather
                // than letting the reads run in an order the test did not arrange.
                assertTrue(release.await(5, TimeUnit.SECONDS), "the paused read was never released");
                return r1;
            }
            return records.get(KEY);
        });
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<String> slow = executor.submit(() -> resolver.credentialBinding(REF, true));
            assertTrue(entered.await(5, TimeUnit.SECONDS));

            // Meanwhile R2 is stored on another node and this node reads it.
            records.put(KEY, new SecretMetadata(KEY.tenantId(), KEY.keyName(), Instant.now(), null, null, "h1:checksum-2", null,
                    List.of(AGENT_A, AGENT_B)));
            values.put(KEY, "R2");
            resolver.credentialBinding(REF, true);

            release.countDown();
            // Finished, and without an exception, before the cache is looked at: a
            // late publication not yet made would pass the assertion below.
            slow.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }

        assertEquals("R2", resolver.resolveValue(REF, a2aSession), "the late R1 read must not make the cached R1 value current again");
    }

    @Test
    @DisplayName("an earlier-started read that saw the newer state is not undone by a later-started read that finishes with the older one")
    void laterStartedOlderReadDoesNotUndoAnEarlierStartedNewerOne() throws Exception {
        SecretAccess a2aSession = SecretAccess.outsideAgentGrants("A2A session");
        storedValue(KEY, "R1");
        assertEquals("R1", resolver.resolveValue(REF, a2aSession)); // cached with revision checksum-1
        SecretMetadata r1 = records.get(KEY);
        SecretMetadata r2 = new SecretMetadata(KEY.tenantId(), KEY.keyName(), Instant.now(), null, null, "h1:checksum-2", null,
                List.of(AGENT_A, AGENT_B));

        // The earlier read starts, then the later one; the earlier sees R2 and
        // publishes first, the later sees R1 (a replica that had not applied the write
        // yet) and publishes last, with the higher start order.
        var calls = new AtomicInteger();
        var earlierEntered = new CountDownLatch(1);
        var laterEntered = new CountDownLatch(1);
        var earlierPublished = new CountDownLatch(1);
        when(provider.getMetadata(KEY)).thenAnswer(inv -> {
            int call = calls.incrementAndGet();
            if (call == 1) {
                earlierEntered.countDown();
                assertTrue(laterEntered.await(5, TimeUnit.SECONDS), "the later read never started");
                return r2;
            }
            if (call == 2) {
                laterEntered.countDown();
                assertTrue(earlierPublished.await(5, TimeUnit.SECONDS), "the earlier read never published");
                return r1;
            }
            return records.get(KEY);
        });
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<String> earlier = executor.submit(() -> resolver.credentialBinding(REF, true));
            assertTrue(earlierEntered.await(5, TimeUnit.SECONDS));
            Future<String> later = executor.submit(() -> resolver.credentialBinding(REF, true));
            earlier.get(5, TimeUnit.SECONDS);
            earlierPublished.countDown();
            later.get(5, TimeUnit.SECONDS);
        } finally {
            laterEntered.countDown();
            earlierPublished.countDown();
            executor.shutdownNow();
        }
        records.put(KEY, r2);
        values.put(KEY, "R2");

        assertEquals("R2", resolver.resolveValue(REF, a2aSession),
                "the two overlapping reads disagree, so neither is kept: the next lookup reads the row again");
    }

    @Test
    @DisplayName("a late read that saw the same state keeps the cached entry, so a warm value stays a cache hit")
    void lateReadOfTheSameStateKeepsTheEntry() throws Exception {
        SecretAccess a2aSession = SecretAccess.outsideAgentGrants("A2A session");
        storedValue(KEY, "R1");
        assertEquals("R1", resolver.resolveValue(REF, a2aSession));

        SecretMetadata r1 = records.get(KEY);
        var paused = new AtomicBoolean(true);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(provider.getMetadata(KEY)).thenAnswer(inv -> {
            if (paused.compareAndSet(true, false)) {
                entered.countDown();
                // A wait that timed out fails the worker, and with it the test, rather
                // than letting the reads run in an order the test did not arrange.
                assertTrue(release.await(5, TimeUnit.SECONDS), "the paused read was never released");
            }
            return r1;
        });
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<String> slow = executor.submit(() -> resolver.credentialBinding(REF, true));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            resolver.credentialBinding(REF, true);
            release.countDown();
            slow.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }

        assertEquals("R1", resolver.resolveValue(REF, a2aSession));
        verify(provider, times(1)).resolveWithMetadata(eq(KEY), any());
        // The two reads above, and none for the final resolution: the grant entry was
        // kept, not dropped and read again.
        verify(provider, times(2)).getMetadata(KEY);
    }

    @Test
    @DisplayName("metadata that cannot be read is neither a match nor a mismatch: it fails")
    void unreadableMetadataFails() throws Exception {
        when(provider.getMetadata(KEY)).thenThrow(new ISecretProvider.SecretProviderException("vault sealed"));

        assertThrows(SecretResolver.CredentialBindingUnavailableException.class, () -> resolver.credentialBinding(REF, true));
    }
}
