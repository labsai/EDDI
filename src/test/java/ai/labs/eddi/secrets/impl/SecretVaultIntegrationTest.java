/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.impl;

import ai.labs.eddi.engine.cluster.events.ClusterEvent;
import ai.labs.eddi.engine.cluster.events.IClusterEventBus;
import ai.labs.eddi.secrets.ResolvedCredentials;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.model.EncryptedDek;
import ai.labs.eddi.secrets.model.EncryptedSecret;
import ai.labs.eddi.secrets.model.SecretReference;
import ai.labs.eddi.secrets.persistence.ISecretPersistence;
import ai.labs.eddi.secrets.crypto.EnvelopeCrypto;
import ai.labs.eddi.secrets.crypto.VaultSaltManager;
import ai.labs.eddi.secrets.persistence.PersistenceException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.runtime.StartupEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Integration-style tests that exercise the full vault stack: SecretResolver →
 * VaultSecretProvider → (mock) persistence.
 * <p>
 * Tests verify end-to-end behavior including:
 * <ul>
 * <li>Negative caching fix — failed resolutions never cached</li>
 * <li>Cache invalidation on store/delete</li>
 * <li>DEK rotation — re-encrypt all secrets with new DEK</li>
 * <li>KEK rotation — re-encrypt all DEKs with new master key</li>
 * <li>Metrics emission — counters and timers fire correctly</li>
 * <li>Exception propagation — persistence failures surface correctly</li>
 * </ul>
 *
 * @author ginccc
 * @since 6.0.0
 */
class SecretVaultIntegrationTest {

    private static final String MASTER_KEY = "test-master-key-for-integration-tests";
    private static final String TENANT = "default";
    private static final String KEY_NAME = "openaiKey";
    private static final String SECRET_VALUE = "sk-test-12345";

    private ISecretPersistence persistence;
    private SimpleMeterRegistry meterRegistry;
    private VaultSecretProvider provider;
    private SecretResolver resolver;

    // In-memory stores to simulate real persistence. The DEK store is keyed by
    // dekId — tenant AND generation — because a tenant holds one row per
    // generation and rotation adds to that set rather than replacing it.
    private final Map<String, EncryptedDek> dekStore = new HashMap<>();
    private final Map<String, EncryptedSecret> secretStore = new HashMap<>();

    @BeforeEach
    void setUp() {
        persistence = mock(ISecretPersistence.class);
        // The checksum key must be durably stored before a keyed checksum is written;
        // a bare mock keeps no metadata, so accept the insert and hand the value back.
        lenient().when(persistence.setMetaValueIfAbsent(anyString(), anyString())).thenAnswer(inv -> inv.getArgument(1));
        meterRegistry = new SimpleMeterRegistry();
        dekStore.clear();
        secretStore.clear();

        // Create provider with real crypto, mocked persistence
        var saltManager = new VaultSaltManager(persistence);
        // No salt and no DEKs yet: a fresh deployment, whose salt is created with the
        // same insert-if-absent stubbed above.
        saltManager.initialize();
        provider = new VaultSecretProvider(Optional.of(MASTER_KEY), persistence, saltManager, meterRegistry);
        provider.initMetrics();
        provider.onStartup(new StartupEvent());

        // Create resolver with the real provider — call @PostConstruct via reflection
        // since init() is package-private in ai.labs.eddi.secrets
        resolver = new SecretResolver(provider, meterRegistry, 5, 1000);
        try {
            var initMethod = SecretResolver.class.getDeclaredMethod("init");
            initMethod.setAccessible(true);
            initMethod.invoke(resolver);
        } catch (Exception e) {
            throw new RuntimeException("Failed to initialize SecretResolver for test", e);
        }
    }

    /**
     * Set up mock persistence to simulate a working DEK store — one row per
     * (tenant, generation), with {@code insertDek} refusing a generation that is
     * already taken, exactly as the unique key does in both real stores.
     */
    private void setupDekMocking() {
        doAnswer(inv -> {
            EncryptedDek dek = inv.getArgument(0);
            dekStore.put(dek.dekId(), dek);
            return null;
        }).when(persistence).upsertDek(any());

        lenient().when(persistence.insertDek(any())).thenAnswer(inv -> {
            EncryptedDek dek = inv.getArgument(0);
            return dekStore.putIfAbsent(dek.dekId(), dek) == null;
        });

        // The tenant's ACTIVE generation is the highest one it holds, not "the row".
        when(persistence.findDek(anyString()))
                .thenAnswer(inv -> generationsOf(inv.getArgument(0)).max(Comparator.comparingInt(EncryptedDek::getGeneration)));

        // The generation a stored row names, so ciphertext is opened with the key
        // that sealed it rather than with whichever is newest.
        lenient().when(persistence.findDek(anyString(), anyInt())).thenAnswer(inv -> {
            String tenantId = inv.getArgument(0);
            int generation = inv.getArgument(1);
            return Optional.ofNullable(dekStore.get(EncryptedDek.dekId(tenantId, generation)));
        });

        lenient().when(persistence.listDeks(anyString()))
                .thenAnswer(inv -> generationsOf(inv.getArgument(0)).sorted(Comparator.comparingInt(EncryptedDek::getGeneration)).toList());

        lenient().when(persistence.listAllDeks()).thenAnswer(inv -> new ArrayList<>(dekStore.values()));

        lenient().doAnswer(inv -> {
            String tenantId = inv.getArgument(0);
            dekStore.values().removeIf(dek -> tenantId.equals(dek.getTenantId()));
            return null;
        }).when(persistence).deleteDek(anyString());
    }

    private Stream<EncryptedDek> generationsOf(String tenantId) {
        return dekStore.values().stream().filter(dek -> tenantId.equals(dek.getTenantId()));
    }

    /**
     * Set up mock persistence to simulate a working secret store.
     * <p>
     * Reads hand back a detached copy, as both real stores do. Handing back the
     * live instance would let the rotation sweep mutate the row it is about to
     * guard on, and {@code updateSecretSealing} would then compare the new dekId
     * with itself.
     */
    private void setupSecretMocking() {
        lenient().when(persistence.insertSecretIfAbsent(any())).thenAnswer(inv -> {
            EncryptedSecret secret = inv.getArgument(0);
            return secretStore.putIfAbsent(secret.getTenantId() + "/" + secret.getKeyName(), copyOf(secret)) == null;
        });

        // Update-only, as both real stores implement it: the replaced row when it
        // exists (a same-value rotation included), empty only when it is gone.
        lenient().when(persistence.updateSecretIfPresent(any())).thenAnswer(inv -> {
            EncryptedSecret secret = inv.getArgument(0);
            String key = secret.getTenantId() + "/" + secret.getKeyName();
            if (!secretStore.containsKey(key)) {
                return Optional.empty();
            }
            return Optional.of(secretStore.put(key, copyOf(secret)));
        });

        when(persistence.findSecret(anyString(), anyString())).thenAnswer(inv -> {
            String tid = inv.getArgument(0);
            String kn = inv.getArgument(1);
            return Optional.ofNullable(secretStore.get(tid + "/" + kn)).map(SecretVaultIntegrationTest::copyOf);
        });

        when(persistence.listSecretsByTenant(anyString())).thenAnswer(inv -> {
            String tid = inv.getArgument(0);
            return secretStore.values().stream().filter(s -> s.getTenantId().equals(tid)).map(SecretVaultIntegrationTest::copyOf).toList();
        });

        when(persistence.deleteSecret(anyString(), anyString())).thenAnswer(inv -> {
            String tid = inv.getArgument(0);
            String kn = inv.getArgument(1);
            return secretStore.remove(tid + "/" + kn) != null;
        });

        lenient().when(persistence.updateSecretSealing(any(), any())).thenAnswer(inv -> {
            EncryptedSecret secret = inv.getArgument(0);
            String expectedDekId = inv.getArgument(1);
            String key = secret.getTenantId() + "/" + secret.getKeyName();
            EncryptedSecret current = secretStore.get(key);
            // The guard: a store() that landed in between has already sealed with the
            // active key and must not be overwritten by a re-seal of what it replaced.
            if (current == null || !Objects.equals(current.getDekId(), expectedDekId)) {
                return false;
            }
            secretStore.put(key, copyOf(secret));
            return true;
        });
    }

    private static EncryptedSecret copyOf(EncryptedSecret secret) {
        return new EncryptedSecret(secret.getId(), secret.getTenantId(), secret.getKeyName(), secret.getEncryptedValue(), secret.getIv(),
                secret.getDekId(), secret.getChecksum(), secret.getDescription(), secret.getAllowedAgents(), secret.getCreatedAt(),
                secret.getLastAccessedAt(), secret.getLastRotatedAt());
    }

    // ─── Full Round-Trip ───

    @Test
    @DisplayName("deleting a secret ends the log scrub of its value, here and on the other nodes")
    void deletionIsAnnouncedToTheLogScrub() throws Exception {
        when(persistence.deleteSecret("default", "gone")).thenReturn(true);
        var reference = new SecretReference("default", "gone");
        provider.resolvedCredentials = new ResolvedCredentials();
        provider.resolvedCredentials.rememberConfigured("deleted-key-1", ResolvedCredentials.ownerOf(reference));
        provider.clusterEvents = mock(IClusterEventBus.class);

        provider.delete(reference);

        assertEquals("deleted-key-1", provider.resolvedCredentials.scrubberForOutput(null, null).apply("deleted-key-1"));
        verify(provider.clusterEvents).publish(ClusterEvent.SECRET_CHANGED, Map.of("tenantId", "default", "keyName", "gone", "deleted", true));
    }

    @Nested
    @DisplayName("Full Round-Trip: Store → Resolve via SecretResolver")
    class FullRoundTrip {

        @Test
        @DisplayName("store and resolve a secret through the full stack")
        void storeAndResolve() throws Exception {
            setupDekMocking();
            setupSecretMocking();

            var ref = new SecretReference(TENANT, KEY_NAME);
            provider.store(ref, SECRET_VALUE, "Test API key", List.of("*"));

            String resolved = resolver.resolveValue("${vault:" + KEY_NAME + "}", SecretAccess.outsideAgentGrants("test"));
            assertEquals(SECRET_VALUE, resolved);
        }

        @Test
        @DisplayName("resolve full-form reference with tenant")
        void resolveFullForm() throws Exception {
            setupDekMocking();
            setupSecretMocking();

            var ref = new SecretReference("production", KEY_NAME);
            provider.store(ref, SECRET_VALUE, "Prod key", List.of("*"));

            String resolved = resolver.resolveValue("${vault:production/" + KEY_NAME + "}", SecretAccess.outsideAgentGrants("test"));
            assertEquals(SECRET_VALUE, resolved);
        }

        @Test
        @DisplayName("resolve multiple vault references in one string")
        void resolveMultipleRefs() throws Exception {
            setupDekMocking();
            setupSecretMocking();

            provider.store(new SecretReference(TENANT, "apiKey"), "key-123", null, List.of("*"));
            provider.store(new SecretReference(TENANT, "apiSecret"), "secret-456", null, List.of("*"));

            String input = "key=${vault:apiKey}&secret=${vault:apiSecret}";
            String resolved = resolver.resolveValue(input, SecretAccess.outsideAgentGrants("test"));
            assertEquals("key=key-123&secret=secret-456", resolved);
        }
    }

    // ─── Negative Caching Fix ───

    @Nested
    @DisplayName("Negative Caching Fix")
    class NegativeCachingFix {

        @Test
        @DisplayName("failed resolution is NOT cached — subsequent resolve succeeds after store")
        void failedResolutionNotCached() throws Exception {
            setupDekMocking();
            setupSecretMocking();

            // First attempt — secret doesn't exist yet
            String result1 = resolver.resolveValue("${vault:" + KEY_NAME + "}", SecretAccess.outsideAgentGrants("test"));
            // Should pass through unchanged (not found)
            assertEquals("${vault:" + KEY_NAME + "}", result1);

            // Now store the secret
            provider.store(new SecretReference(TENANT, KEY_NAME), SECRET_VALUE, null, List.of("*"));

            // Second attempt — should now resolve successfully
            // The POINT of this test: we DON'T call invalidateAll()
            // because failed resolutions should NEVER be cached.
            String result2 = resolver.resolveValue("${vault:" + KEY_NAME + "}", SecretAccess.outsideAgentGrants("test"));
            assertEquals(SECRET_VALUE, result2);
        }

        @Test
        @DisplayName("successful resolution IS cached — provider only called once for reads")
        void successfulResolutionIsCached() throws Exception {
            setupDekMocking();
            setupSecretMocking();

            provider.store(new SecretReference(TENANT, KEY_NAME), SECRET_VALUE, null, List.of("*"));

            // Resolve twice
            resolver.resolveValue("${vault:" + KEY_NAME + "}", SecretAccess.outsideAgentGrants("test"));
            resolver.resolveValue("${vault:" + KEY_NAME + "}", SecretAccess.outsideAgentGrants("test"));

            // Second resolve should use cache — verify cache hit counter
            assertEquals(1.0, meterRegistry.counter("eddi.vault.cache.hits").count());
        }
    }

    // ─── DEK Rotation ───

    @Nested
    @DisplayName("DEK Rotation")
    class DekRotation {

        @Test
        @DisplayName("rotate DEK and verify secrets still resolve")
        void rotateDekAndResolve() throws Exception {
            setupDekMocking();
            setupSecretMocking();

            provider.store(new SecretReference(TENANT, "key1"), "value1", null, List.of("*"));
            provider.store(new SecretReference(TENANT, "key2"), "value2", null, List.of("*"));

            // Verify pre-rotation
            assertEquals("value1", resolver.resolveValue("${vault:key1}", SecretAccess.outsideAgentGrants("test")));
            assertEquals("value2", resolver.resolveValue("${vault:key2}", SecretAccess.outsideAgentGrants("test")));

            // Clear cache and rotate DEK
            resolver.invalidateAll();
            int count = provider.rotateDek(TENANT);
            assertEquals(2, count);

            // Clear cache (rotation changes ciphertexts)
            resolver.invalidateAll();

            // Verify post-rotation — secrets should still resolve to same values
            assertEquals("value1", resolver.resolveValue("${vault:key1}", SecretAccess.outsideAgentGrants("test")));
            assertEquals("value2", resolver.resolveValue("${vault:key2}", SecretAccess.outsideAgentGrants("test")));
        }

        @Test
        @DisplayName("rotate DEK updates lastRotatedAt on all secrets")
        void rotateDekUpdatesTimestamps() throws Exception {
            setupDekMocking();
            setupSecretMocking();

            provider.store(new SecretReference(TENANT, KEY_NAME), SECRET_VALUE, null, List.of("*"));

            Instant before = Instant.now();
            provider.rotateDek(TENANT);

            EncryptedSecret stored = secretStore.get(TENANT + "/" + KEY_NAME);
            assertNotNull(stored.getLastRotatedAt());
            assertTrue(stored.getLastRotatedAt().isAfter(before) || stored.getLastRotatedAt().equals(before));
        }

        @Test
        @DisplayName("a row the sweep could not move still resolves, because the old generation is kept")
        void olderGenerationKeepsWorking() throws Exception {
            setupDekMocking();
            setupSecretMocking();

            provider.store(new SecretReference(TENANT, KEY_NAME), SECRET_VALUE, null, List.of("*"));
            // The sweep loses this row's guard on both attempts, so it stays on
            // generation 1 — the state an interrupted rotation leaves behind.
            // doReturn, not when(...): when() CALLS the mock, and setupSecretMocking's
            // answer dereferences its argument, so this line would throw before it
            // ever re-stubbed anything.
            doReturn(false).when(persistence).updateSecretSealing(any(), any());

            var ex = assertThrows(ISecretProvider.SecretProviderException.class, () -> provider.rotateDek(TENANT));
            assertTrue(ex.getMessage().contains("safe to re-run"), "nothing is lost, and the message must say so: " + ex.getMessage());

            resolver.invalidateAll();
            assertEquals(SECRET_VALUE, resolver.resolveValue("${vault:" + KEY_NAME + "}", SecretAccess.outsideAgentGrants("test")),
                    "deleting the generation a row still names is what made a partly swept tenant unreadable");
        }

        @Test
        @DisplayName("rotate DEK for empty tenant returns 0")
        void rotateDekEmptyTenant() throws Exception {
            setupDekMocking();
            setupSecretMocking();

            // Store a secret to create the DEK, then remove it
            provider.store(new SecretReference(TENANT, "setup"), "val", null, List.of("*"));
            secretStore.clear();
            when(persistence.listSecretsByTenant(TENANT)).thenReturn(List.of());

            int count = provider.rotateDek(TENANT);
            assertEquals(0, count);
        }

        @Test
        @DisplayName("rotate DEK fails if no DEK exists")
        void rotateDekNoDek() {
            setupDekMocking();
            assertThrows(ISecretProvider.SecretProviderException.class, () -> provider.rotateDek(TENANT));
        }
    }

    // ─── KEK Rotation ───

    @Nested
    @DisplayName("KEK Rotation")
    class KekRotation {

        @Test
        @DisplayName("rotate KEK and verify secrets still resolve with new key")
        void rotateKekAndResolve() throws Exception {
            setupDekMocking();
            setupSecretMocking();

            provider.store(new SecretReference(TENANT, KEY_NAME), SECRET_VALUE, null, List.of("*"));

            // Rotate KEK
            String newMasterKey = "brand-new-master-key-2024";
            int count = provider.rotateKek(MASTER_KEY, newMasterKey);
            assertEquals(1, count);

            // Clear cache
            resolver.invalidateAll();

            // The in-memory provider now uses the new KEK — secrets should still resolve
            assertEquals(SECRET_VALUE, resolver.resolveValue("${vault:" + KEY_NAME + "}", SecretAccess.outsideAgentGrants("test")));
        }

        @Test
        @DisplayName("rotate KEK with wrong old key fails")
        void rotateKekWrongOldKey() throws Exception {
            setupDekMocking();
            setupSecretMocking();

            provider.store(new SecretReference(TENANT, KEY_NAME), SECRET_VALUE, null, List.of("*"));

            clearInvocations(persistence); // only the rotation's own writes count below

            // A STRONG replacement key, so the new-key strength gate cannot be what fails:
            // the failure asserted here must come from the wrong old key not unwrapping
            // the DEK (a CryptoException in the verification phase).
            var thrown = assertThrows(ISecretProvider.SecretProviderException.class,
                    () -> provider.rotateKek("wrong-old-key", "replacement-master-key-Xq7vR2mK9pL4"));
            // The refusal names the DEK and says nothing was changed; the cause is still
            // the
            // failed unwrap under the wrong old key.
            assertTrue(thrown.getMessage().startsWith("KEK rotation failed"), thrown.getMessage());
            assertInstanceOf(EnvelopeCrypto.CryptoException.class, thrown.getCause(), "the wrong old key must fail to unwrap the DEK");
            verify(persistence, never()).upsertDek(any());
            verify(persistence, never()).updateDekWrapping(any(), any());
            verify(persistence, never()).setMetaValue(anyString(), anyString());
        }
    }

    // ─── Metrics ───

    @Nested
    @DisplayName("Metrics Emission")
    class MetricsEmission {

        @Test
        @DisplayName("store increments store counter")
        void storeMetric() throws Exception {
            setupDekMocking();
            setupSecretMocking();

            provider.store(new SecretReference(TENANT, KEY_NAME), SECRET_VALUE, null, List.of("*"));

            assertEquals(1.0, meterRegistry.counter("eddi.vault.store.count").count());
        }

        @Test
        @DisplayName("resolve increments resolve counter and timer")
        void resolveMetric() throws Exception {
            setupDekMocking();
            setupSecretMocking();

            provider.store(new SecretReference(TENANT, KEY_NAME), SECRET_VALUE, null, List.of("*"));
            provider.resolve(new SecretReference(TENANT, KEY_NAME));

            assertEquals(1.0, meterRegistry.counter("eddi.vault.resolve.count").count());
            assertTrue(meterRegistry.timer("eddi.vault.resolve.duration").count() > 0);
        }

        @Test
        @DisplayName("a missing secret is not a vault error; a store that fails is")
        void resolveErrorMetric() {
            setupDekMocking();
            setupSecretMocking();

            // The store answered "no such key": the caller's problem, not the vault's.
            // Agent signing probes for keys most agents never have, once per turn, so
            // counting this made the error counter climb on every healthy deployment.
            assertThrows(ISecretProvider.SecretNotFoundException.class, () -> provider.resolve(new SecretReference(TENANT, "nonexistent")));
            assertEquals(0.0, meterRegistry.counter("eddi.vault.errors.count").count());

            when(persistence.findSecret(anyString(), anyString())).thenThrow(new PersistenceException("DB down"));
            assertThrows(ISecretProvider.SecretProviderException.class, () -> provider.resolve(new SecretReference(TENANT, KEY_NAME)));
            assertEquals(1.0, meterRegistry.counter("eddi.vault.errors.count").count());
        }

        @Test
        @DisplayName("SecretResolver tracks cache hits and misses")
        void cacheMetrics() throws Exception {
            setupDekMocking();
            setupSecretMocking();

            provider.store(new SecretReference(TENANT, KEY_NAME), SECRET_VALUE, null, List.of("*"));

            // First resolve — cache miss
            resolver.resolveValue("${vault:" + KEY_NAME + "}", SecretAccess.outsideAgentGrants("test"));
            assertEquals(1.0, meterRegistry.counter("eddi.vault.cache.misses").count());

            // Second resolve — cache hit
            resolver.resolveValue("${vault:" + KEY_NAME + "}", SecretAccess.outsideAgentGrants("test"));
            assertEquals(1.0, meterRegistry.counter("eddi.vault.cache.hits").count());
        }

        @Test
        @DisplayName("DEK rotation increments rotate counter")
        void rotateMetric() throws Exception {
            setupDekMocking();
            setupSecretMocking();

            provider.store(new SecretReference(TENANT, KEY_NAME), SECRET_VALUE, null, List.of("*"));
            provider.rotateDek(TENANT);

            assertEquals(1.0, meterRegistry.counter("eddi.vault.rotate.count").count());
        }
    }

    // ─── Exception Propagation ───

    @Nested
    @DisplayName("Exception Propagation")
    class ExceptionPropagation {

        @Test
        @DisplayName("persistence failure on store throws SecretProviderException")
        void persistenceFailureOnStore() {
            setupDekMocking();
            doThrow(new PersistenceException("DB down")).when(persistence).insertSecretIfAbsent(any());
            when(persistence.findSecret(anyString(), anyString())).thenReturn(Optional.empty());

            assertThrows(ISecretProvider.SecretProviderException.class,
                    () -> provider.store(new SecretReference(TENANT, KEY_NAME), SECRET_VALUE, null, List.of("*")));
        }

        @Test
        @DisplayName("persistence failure on resolve throws SecretProviderException")
        void persistenceFailureOnResolve() {
            when(persistence.findSecret(anyString(), anyString())).thenThrow(new PersistenceException("DB down"));

            assertThrows(ISecretProvider.SecretProviderException.class, () -> provider.resolve(new SecretReference(TENANT, KEY_NAME)));
        }

        @Test
        @DisplayName("vault unavailable throws SecretProviderException")
        void vaultUnavailable() {
            var sm = new VaultSaltManager(persistence);
            sm.initialize();
            var unavailableProvider = new VaultSecretProvider(Optional.empty(), persistence, sm, meterRegistry);
            unavailableProvider.initMetrics();

            assertThrows(ISecretProvider.SecretProviderException.class, () -> unavailableProvider.resolve(new SecretReference(TENANT, KEY_NAME)));
        }
    }

    // ─── Cache Invalidation ───

    @Nested
    @DisplayName("Cache Invalidation")
    class CacheInvalidation {

        @Test
        @DisplayName("cache is invalidated after secret update via store")
        void cacheInvalidatedOnUpdate() throws Exception {
            setupDekMocking();
            setupSecretMocking();

            provider.store(new SecretReference(TENANT, KEY_NAME), "old-value", null, List.of("*"));

            String v1 = resolver.resolveValue("${vault:" + KEY_NAME + "}", SecretAccess.outsideAgentGrants("test"));
            assertEquals("old-value", v1);

            provider.store(new SecretReference(TENANT, KEY_NAME), "new-value", null, List.of("*"));
            resolver.invalidateCache(new SecretReference(TENANT, KEY_NAME));

            String v2 = resolver.resolveValue("${vault:" + KEY_NAME + "}", SecretAccess.outsideAgentGrants("test"));
            assertEquals("new-value", v2);
        }

        @Test
        @DisplayName("invalidateAll clears entire cache")
        void invalidateAllClearsCache() throws Exception {
            setupDekMocking();
            setupSecretMocking();

            provider.store(new SecretReference(TENANT, "k1"), "v1", null, List.of("*"));
            provider.store(new SecretReference(TENANT, "k2"), "v2", null, List.of("*"));

            resolver.resolveValue("${vault:k1}", SecretAccess.outsideAgentGrants("test"));
            resolver.resolveValue("${vault:k2}", SecretAccess.outsideAgentGrants("test"));

            resolver.invalidateAll();
            provider.store(new SecretReference(TENANT, "k1"), "v1-updated", null, List.of("*"));
            provider.store(new SecretReference(TENANT, "k2"), "v2-updated", null, List.of("*"));

            assertEquals("v1-updated", resolver.resolveValue("${vault:k1}", SecretAccess.outsideAgentGrants("test")));
            assertEquals("v2-updated", resolver.resolveValue("${vault:k2}", SecretAccess.outsideAgentGrants("test")));
        }
    }
}
