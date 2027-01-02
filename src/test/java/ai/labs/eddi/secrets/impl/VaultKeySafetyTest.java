/* Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.impl;

import ai.labs.eddi.secrets.ResolvedCredentials;
import ai.labs.eddi.secrets.ISecretProvider.SecretProviderException;
import ai.labs.eddi.secrets.SealedDataRotationParticipant;
import ai.labs.eddi.secrets.crypto.EnvelopeCrypto;
import ai.labs.eddi.secrets.crypto.VaultChecksum;
import ai.labs.eddi.secrets.crypto.VaultSaltManager;
import ai.labs.eddi.secrets.model.EncryptedDek;
import ai.labs.eddi.secrets.model.EncryptedSecret;
import ai.labs.eddi.secrets.model.SecretReference;
import ai.labs.eddi.secrets.persistence.PersistenceException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Key-material safety of the vault: races on the salt and on a tenant's first
 * DEK, KEK rotation that is interrupted and re-run, replicas left on a retired
 * master key, ciphertext bound to its row, and what a tenant reset leaves
 * behind.
 * <p>
 * Real AES-256-GCM and PBKDF2 over a stateful in-memory persistence with the
 * production stores' conditional-write semantics, and a real
 * {@link VaultSaltManager}: every claim here is "this still decrypts
 * afterwards" (or "this refuses"), which only a real decrypt can show.
 */
class VaultKeySafetyTest {

    private static final String MASTER = "master-key-one-1234567890";
    private static final String NEW_MASTER = "master-key-two-0987654321";
    private static final byte[] LEGACY_SALT = "eddi-vault-kek-v1".getBytes(StandardCharsets.UTF_8);

    private InMemorySecretPersistence persistence;

    @BeforeEach
    void setUp() {
        persistence = new InMemorySecretPersistence();
    }

    private VaultSecretProvider provider(String masterKey) {
        return provider(masterKey, null);
    }

    private VaultSecretProvider provider(String masterKey, Instance<SealedDataRotationParticipant> participants) {
        var provider = new VaultSecretProvider(Optional.of(masterKey), persistence, new VaultSaltManager(persistence), new SimpleMeterRegistry(),
                participants);
        provider.initMetrics();
        provider.onStartup(mock(StartupEvent.class));
        return provider;
    }

    @SuppressWarnings("unchecked")
    private static Instance<SealedDataRotationParticipant> participants(SealedDataRotationParticipant... participants) {
        Instance<SealedDataRotationParticipant> instance = mock(Instance.class);
        when(instance.isUnsatisfied()).thenReturn(false);
        when(instance.iterator()).thenAnswer(inv -> List.of(participants).iterator());
        return instance;
    }

    private static SecretReference ref(String tenant, String key) {
        return new SecretReference(tenant, key);
    }

    private byte[] persistedSalt() {
        return Base64.getDecoder().decode(persistence.meta.get("vault-kek-salt"));
    }

    // ─── H6b ───

    @Nested
    @DisplayName("a tenant's first DEK")
    class FirstDek {

        /**
         * H6b: two stores for a brand-new tenant race to create generation 1. The first
         * DEK used to be written with an upsert, so the second writer replaced the
         * first one's key and the secret already sealed with it was lost for good.
         */
        @Test
        @DisplayName("two concurrent first stores end up on one DEK, and both secrets decrypt")
        void concurrentFirstStoresShareOneDek() throws Exception {
            var first = provider(MASTER);
            var second = provider(MASTER);

            // The second replica creates the tenant's DEK and seals its secret with it
            // while the first is between generating a DEK and writing it.
            persistence.beforeNextInsertDek = () -> {
                try {
                    second.store(ref("acme", "key-b"), "value-b", null, List.of("*"));
                } catch (SecretProviderException e) {
                    throw new IllegalStateException(e);
                }
            };
            first.store(ref("acme", "key-a"), "value-a", null, List.of("*"));

            assertEquals(1, persistence.listDeks("acme").size());
            assertEquals("value-a", first.resolve(ref("acme", "key-a")));
            assertEquals("value-b", first.resolve(ref("acme", "key-b")), "the race winner's secret must survive the loser's store");
            assertEquals("value-a", second.resolve(ref("acme", "key-a")));
        }
    }

    // ─── H6a ───

    @Test
    @DisplayName("replicas booting against an empty database agree on one salt")
    void replicasAgreeOnOneSalt() throws Exception {
        var first = provider(MASTER);
        byte[] salt = persistedSalt();
        var second = provider(MASTER);

        assertArrayEquals(salt, persistedSalt());
        first.store(ref("acme", "key"), "value", null, List.of("*"));
        assertEquals("value", second.resolve(ref("acme", "key")));
    }

    // ─── H6c ───

    @Nested
    @DisplayName("KEK rotation")
    class KekRotation {

        /**
         * H6c: a rotation that stopped part-way used to leave DEKs on the new KEK that
         * phase 1 of a retry could not open with the old one — so the documented "the
         * operator can retry" failed every time.
         */
        @Test
        @DisplayName("an interrupted rotation is completed by re-running it with the same keys")
        void interruptedRotationIsCompletedByARetry() throws Exception {
            var provider = provider(MASTER);
            provider.store(ref("t1", "key"), "one", null, List.of("*"));
            provider.store(ref("t2", "key"), "two", null, List.of("*"));
            provider.store(ref("t3", "key"), "three", null, List.of("*"));

            persistence.failDekRewrapsAfter = 1;
            var failure = assertThrows(SecretProviderException.class, () -> provider.rotateKek(MASTER, NEW_MASTER));
            assertTrue(failure.getMessage().contains("re-running the rotation"), failure.getMessage());

            persistence.failDekRewrapsAfter = -1;
            assertEquals(3, provider.rotateKek(MASTER, NEW_MASTER));

            var restarted = provider(NEW_MASTER);
            assertEquals("one", restarted.resolve(ref("t1", "key")));
            assertEquals("two", restarted.resolve(ref("t2", "key")));
            assertEquals("three", restarted.resolve(ref("t3", "key")));
        }

        /**
         * H6c, the worse half: migrating off the legacy salt. The new salt used to live
         * in memory until the very end, so a rotation that failed after re-wrapping
         * some DEKs left them under a KEK derived from a salt nobody had kept —
         * unrecoverable even with both master keys.
         */
        @Test
        @DisplayName("an interrupted legacy-salt migration persisted its salt first, so a retry recovers every DEK")
        void interruptedLegacySaltMigrationIsRecoverable() throws Exception {
            seedLegacyTenant("t1", "one");
            seedLegacyTenant("t2", "two");
            var provider = provider(MASTER);
            assertEquals("one", provider.resolve(ref("t1", "key")), "the seeded deployment must be on the legacy salt");

            persistence.failDekRewrapsAfter = 1;
            assertThrows(SecretProviderException.class, () -> provider.rotateKek(MASTER, NEW_MASTER));
            String pending = persistence.meta.get("vault-kek-salt-pending");
            assertTrue(pending != null, "the new salt must be persisted before any DEK is wrapped under it");
            assertNull(persistence.meta.get("vault-kek-salt"), "not promoted until every DEK is re-wrapped");

            persistence.failDekRewrapsAfter = -1;
            assertEquals(2, provider.rotateKek(MASTER, NEW_MASTER));
            assertEquals(pending, persistence.meta.get("vault-kek-salt"), "the retry must promote the salt the first run wrapped DEKs under");
            assertNull(persistence.meta.get("vault-kek-salt-pending"));

            var restarted = provider(NEW_MASTER);
            assertEquals("one", restarted.resolve(ref("t1", "key")));
            assertEquals("two", restarted.resolve(ref("t2", "key")));
        }

        @Test
        @DisplayName("a replica restarted with the new key mid-migration opens re-wrapped DEKs and wraps new ones under the new KEK")
        void restartMidLegacyMigrationUsesTheAnnouncedKek() throws Exception {
            seedLegacyTenant("t1", "one");
            seedLegacyTenant("t2", "two");
            var provider = provider(MASTER);
            persistence.failDekRewrapsAfter = 1;
            assertThrows(SecretProviderException.class, () -> provider.rotateKek(MASTER, NEW_MASTER));
            persistence.failDekRewrapsAfter = -1;

            var restarted = provider(NEW_MASTER);
            // A new tenant is not refused — this node's KEK is the announced one — and
            // its DEK is wrapped under the KEK the rotation is moving to.
            restarted.store(ref("t9", "key"), "nine", null, List.of("*"));

            assertEquals(3, restarted.rotateKek(MASTER, NEW_MASTER));
            var again = provider(NEW_MASTER);
            assertEquals("one", again.resolve(ref("t1", "key")));
            assertEquals("two", again.resolve(ref("t2", "key")));
            assertEquals("nine", again.resolve(ref("t9", "key")));
        }

        /**
         * H6c: other replicas keep the old master key until they are restarted. One of
         * them creating a tenant's DEK after the rotation wrapped it under the retired
         * KEK, and that tenant's secrets were lost at the replica's restart.
         */
        @Test
        @DisplayName("a replica still on the old master key refuses to wrap a new DEK after a rotation")
        void staleReplicaRefusesToWrapANewDek() throws Exception {
            var rotating = provider(MASTER);
            var stale = provider(MASTER);
            rotating.store(ref("t1", "key"), "one", null, List.of("*"));

            rotating.rotateKek(MASTER, NEW_MASTER);

            var refusal = assertThrows(SecretProviderException.class, () -> stale.store(ref("t9", "key"), "nine", null, List.of("*")));
            assertTrue(refusal.getMessage().contains("no longer the vault's master key"), refusal.getMessage());
            assertTrue(persistence.listDeks("t9").isEmpty(), "nothing may be wrapped under the retired KEK");
        }

        @Test
        @DisplayName("a DEK another replica wrapped under the old KEK during the rotation is caught up")
        void dekCreatedDuringRotationIsCaughtUp() throws Exception {
            var provider = provider(MASTER);
            provider.store(ref("t1", "key"), "one", null, List.of("*"));
            byte[] oldKek = EnvelopeCrypto.deriveKeyFromString(MASTER, persistedSalt());

            // A replica that read the KEK check just before the announcement, and wrapped
            // a DEK under the old KEK after the rotation listed the DEKs.
            persistence.beforeNextDekRewrap = () -> seedTenant("t2", "two", oldKek);
            provider.rotateKek(MASTER, NEW_MASTER);

            assertEquals("two", provider(NEW_MASTER).resolve(ref("t2", "key")));
        }

        /**
         * A refused legacy-salt rotation (wrong old key, say) used to leave the salt it
         * had reserved behind, and every later boot and decrypt failure then reported
         * an unfinished rotation that never wrapped anything. A pending salt an
         * earlier, interrupted run left must survive a refusal, though: DEKs are under
         * it.
         */
        @Test
        @DisplayName("a refused legacy-salt rotation takes back only the pending salt it reserved itself")
        void refusedLegacyRotationDiscardsItsFreshPendingSalt() throws Exception {
            seedLegacyTenant("t1", "one");
            var provider = provider(MASTER);

            assertThrows(SecretProviderException.class, () -> provider.rotateKek("not-the-master-key-at-all", NEW_MASTER));
            assertNull(persistence.meta.get("vault-kek-salt-pending"), "a refusal before any write must not leave a pending salt");

            seedLegacyTenant("t2", "two");
            persistence.failDekRewrapsAfter = 1;
            assertThrows(SecretProviderException.class, () -> provider.rotateKek(MASTER, NEW_MASTER));
            String pending = persistence.meta.get("vault-kek-salt-pending");
            assertTrue(pending != null);
            persistence.failDekRewrapsAfter = -1;

            assertThrows(SecretProviderException.class, () -> provider.rotateKek("not-the-master-key-at-all", NEW_MASTER));
            assertEquals(pending, persistence.meta.get("vault-kek-salt-pending"), "an earlier run's pending salt has DEKs under it");
        }

        @Test
        @DisplayName("a DEK that opens with neither key stops the rotation before anything is written")
        void unopenableDekRefusesUpFront() throws Exception {
            var provider = provider(MASTER);
            provider.store(ref("t1", "key"), "one", null, List.of("*"));
            String checkBefore = persistence.meta.get("vault-kek-check");
            seedTenant("t2", "two", EnvelopeCrypto.deriveKeyFromString("somebody-else-entirely", persistedSalt()));

            assertThrows(SecretProviderException.class, () -> provider.rotateKek(MASTER, NEW_MASTER));

            assertEquals(checkBefore, persistence.meta.get("vault-kek-check"), "nothing announced");
            assertEquals("one", provider(MASTER).resolve(ref("t1", "key")), "nothing re-wrapped");
        }
    }

    // ─── S1 (backend half) ───

    @Nested
    @DisplayName("storing a new value for an existing secret")
    class ValueRotation {

        @Test
        @DisplayName("keeps a narrowed grant and the description when the request does not restate them")
        void keepsGrantAndDescription() throws Exception {
            var provider = provider(MASTER);
            var key = ref("acme", "llm-key");
            provider.store(key, "v1", "production LLM key", List.of("agent-a"));

            provider.store(key, "v2", null, null);

            var metadata = provider.getMetadata(key);
            assertEquals(List.of("agent-a"), metadata.allowedAgents(), "a value rotation must never widen a grant to every agent");
            assertEquals("production LLM key", metadata.description());
            assertEquals("v2", provider.resolve(key));
        }

        @Test
        @DisplayName("a grant edit landing between the store's read and its write survives")
        void concurrentGrantEditSurvives() throws Exception {
            var provider = provider(MASTER);
            var key = ref("acme", "llm-key");
            provider.store(key, "v1", "desc", List.of("agent-a"));

            persistence.afterNextFind = () -> {
                try {
                    provider.updateGrant(key, List.of("agent-b"), null);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            };
            provider.store(key, "v2", null, null);

            assertEquals(List.of("agent-b"), provider.getMetadata(key).allowedAgents());
        }

        @Test
        @DisplayName("a new secret stored without a grant is refused; an explicit wildcard grant is kept")
        void newSecretWithoutGrantIsRefused() throws Exception {
            // No default any more: a create names its grant, or it is refused.
            var provider = provider(MASTER);
            assertThrows(IllegalArgumentException.class, () -> provider.store(ref("acme", "fresh"), "v1", null, null));
            provider.store(ref("acme", "fresh"), "v1", null, List.of("*"));
            assertEquals(List.of("*"), provider.getMetadata(ref("acme", "fresh")).allowedAgents());
        }
    }

    // ─── L-S1 ───

    @Nested
    @DisplayName("ciphertext bound to its row")
    class RowBinding {

        @Test
        @DisplayName("a secret's ciphertext copied into another secret's row does not decrypt there")
        void swappedCiphertextIsRefused() throws Exception {
            var provider = provider(MASTER);
            provider.store(ref("acme", "admin-key"), "admin-secret", null, List.of("*"));
            provider.store(ref("acme", "public-key"), "public-value", null, List.of("*"));

            EncryptedSecret admin = persistence.secrets.get("acme/admin-key");
            EncryptedSecret victim = persistence.secrets.get("acme/public-key");
            victim.setEncryptedValue(admin.getEncryptedValue());
            victim.setIv(admin.getIv());

            assertThrows(SecretProviderException.class, () -> provider.resolve(ref("acme", "public-key")));
        }

        @Test
        @DisplayName("a row written before AAD existed still resolves, and a DEK rotation moves it onto the bound form")
        void legacyRowsKeepWorkingAndMigrate() throws Exception {
            var provider = provider(MASTER);
            provider.store(ref("acme", "bound"), "bound-value", null, List.of("*"));
            byte[] kek = EnvelopeCrypto.deriveKeyFromString(MASTER, persistedSalt());
            EncryptedDek dek = persistence.deks.get("acme/1");
            byte[] rawDek = EnvelopeCrypto.decryptDek(dek.getEncryptedDek(), dek.getIv(), kek);
            var legacy = EnvelopeCrypto.encrypt("legacy-value", rawDek);
            persistence.secrets.put("acme/legacy", new EncryptedSecret(UUID.randomUUID().toString(), "acme", "legacy", legacy.ciphertext(),
                    legacy.iv(), dek.dekId(), null, null, List.of("*"), Instant.now(), null, null));

            assertEquals("legacy-value", provider.resolve(ref("acme", "legacy")));

            provider.rotateDek("acme");

            // Re-sealed with its row identity as associated data: it no longer opens
            // without it, which is what binds it.
            EncryptedSecret migrated = persistence.secrets.get("acme/legacy");
            EncryptedDek second = persistence.deks.get("acme/2");
            byte[] secondDek = EnvelopeCrypto.decryptDek(second.getEncryptedDek(), second.getIv(), kek);
            assertThrows(EnvelopeCrypto.CryptoException.class,
                    () -> EnvelopeCrypto.decrypt(migrated.getEncryptedValue(), migrated.getIv(), secondDek));
            assertEquals("legacy-value", provider.resolve(ref("acme", "legacy")));
        }

        /**
         * A bare SHA-256 checksum verifies plaintext guesses for anyone holding the row
         * or a backup, with no key at all. The rotation has the authenticated plaintext
         * in hand, so it is where the row moves onto the keyed form.
         */
        @Test
        @DisplayName("a DEK rotation replaces a legacy bare SHA-256 checksum with the keyed one, and leaves a keyed one alone")
        void rotationRetiresLegacyChecksums() throws Exception {
            var provider = provider(MASTER);
            provider.store(ref("acme", "old"), "guessable", null, List.of("*"));
            provider.store(ref("acme", "new"), "already-keyed", null, List.of("*"));
            persistence.secrets.get("acme/old").setChecksum(VaultChecksum.legacy("guessable"));
            String keyed = persistence.secrets.get("acme/new").getChecksum();

            provider.rotateDek("acme");

            String upgraded = persistence.secrets.get("acme/old").getChecksum();
            assertTrue(upgraded.startsWith(VaultChecksum.KEYED_PREFIX), upgraded);
            assertTrue(provider.matchesChecksum("acme", upgraded, "guessable"), "the upgraded checksum still verifies the real value");
            assertFalse(upgraded.contains(VaultChecksum.legacy("guessable")), "nothing of the unkeyed digest survives");
            assertEquals(keyed, persistence.secrets.get("acme/new").getChecksum());
        }
    }

    // ─── L-S3 ───

    @Nested
    @DisplayName("tenant reset")
    class TenantReset {

        @Test
        @DisplayName("other sealed data is discarded while the DEKs still exist, then the DEKs go")
        void participantsDiscardBeforeTheDeksAreDeleted() throws Exception {
            var participant = mock(SealedDataRotationParticipant.class);
            var calls = new AtomicInteger();
            when(participant.discardAll("acme")).thenAnswer(inv -> {
                // First while the DEKs still exist; then once more after they are gone,
                // for a value sealed in between (m4).
                boolean first = calls.getAndIncrement() == 0;
                assertEquals(first, !persistence.listDeks("acme").isEmpty(),
                        first ? "the first discard must run before the DEKs are deleted" : "the second one after");
                return first ? 3 : 0;
            });
            var provider = provider(MASTER, participants(participant));
            provider.store(ref("acme", "key"), "value", null, List.of("*"));
            provider.resolvedCredentials = new ResolvedCredentials();
            provider.resolvedCredentials.rememberConfigured("deleted-key-1", ResolvedCredentials.ownerOf(ref("acme", "key")));

            assertEquals(1, provider.resetTenant("acme"));

            assertEquals("deleted-key-1", provider.resolvedCredentials.scrubberForOutput(null, null).apply("deleted-key-1"));
            assertTrue(persistence.listDeks("acme").isEmpty());
            // m4: and once more after the DEKs are gone, for a value sealed in between.
            verify(participant, times(2)).discardAll("acme");
        }

        @Test
        @DisplayName("a participant that cannot discard stops the reset with the DEKs in place")
        void failingParticipantKeepsTheDeks() throws Exception {
            var participant = mock(SealedDataRotationParticipant.class);
            when(participant.discardAll(anyString())).thenThrow(new IllegalStateException("grant store down"));
            when(participant.sealedDataDescription()).thenReturn("OAuth connection grants");
            var provider = provider(MASTER, participants(participant));
            provider.store(ref("acme", "key"), "value", null, List.of("*"));

            var failure = assertThrows(SecretProviderException.class, () -> provider.resetTenant("acme"));

            assertTrue(failure.getMessage().contains("re-run"), failure.getMessage());
            assertFalse(persistence.listDeks("acme").isEmpty(), "rows must not be stranded under deleted keys");
        }

        @Test
        @DisplayName("the system tenant cannot be reset")
        void systemTenantIsRefused() {
            var provider = provider(MASTER);
            assertThrows(SecretProviderException.class, () -> provider.resetTenant(VaultSecretProvider.SYSTEM_TENANT));
        }
    }

    // ─── pinned system values (H6d's storage) ───

    @Test
    @DisplayName("a pinned system value is insert-if-absent and survives a KEK rotation")
    void pinnedSystemValueSurvivesKekRotation() throws Exception {
        var provider = provider(MASTER);
        assertEquals("first", provider.pinSystemValue("audit-hmac-key", "first"));
        assertEquals("first", provider.pinSystemValue("audit-hmac-key", "second"), "a later candidate must adopt the pinned value");

        provider.rotateKek(MASTER, NEW_MASTER);

        assertEquals("first", provider(NEW_MASTER).pinSystemValue("audit-hmac-key", "third"));
    }

    // ─── B1: a lost master key ───

    @Nested
    @DisplayName("lost master key")
    class LostMasterKey {

        private static final String LOST = "the-key-that-was-lost-123";
        private static final String REPLACEMENT = "the-replacement-key-4567";

        /**
         * B1: the KEK check value refuses DEK creation under any KEK but the recorded
         * one, which cannot tell a lost key from a stale replica. Without an explicit
         * adoption the documented recovery — reset the tenant and store again — was
         * refused forever, for every tenant, including ones that never existed.
         */
        @Test
        @DisplayName("adopting the replacement key re-enables storing, resets the system tenant, and lists what needs a reset")
        void adoptionRecoversFromALostKey() throws Exception {
            var before = provider(LOST);
            before.store(ref("t1", "key"), "one", null, List.of("*"));
            before.pinSystemValue("audit-hmac-key", "pinned-under-the-lost-key");

            var after = provider(REPLACEMENT);
            var refused = assertThrows(SecretProviderException.class, () -> after.store(ref("t2", "key"), "two", null, List.of("*")));
            assertTrue(refused.getMessage().contains("no longer the vault's master key"), refused.getMessage());

            var adoption = after.adoptCurrentMasterKey();

            assertEquals(List.of("t1"), adoption.tenantsNeedingReset());
            assertTrue(adoption.systemValuesReset());
            // The checksum key was wrapped under the lost key: without discarding it every
            // store() below would fail on it for good.
            assertTrue(adoption.checksumKeyReset());
            after.store(ref("t2", "key"), "two", null, List.of("*"));
            assertEquals("two", after.resolve(ref("t2", "key")));
            after.resetTenant("t1");
            after.store(ref("t1", "key"), "one-again", null, List.of("*"));
            assertEquals("one-again", provider(REPLACEMENT).resolve(ref("t1", "key")));
            assertEquals("fresh", after.pinSystemValue("audit-hmac-key", "fresh"), "system values are re-created under the new key");
        }

        /**
         * An adoption that stopped after deleting the system DEKs but before its second
         * clear leaves a system value no DEK can open. The re-run has no unreadable
         * system DEK to notice, so it must clear orphaned system values on its own.
         */
        @Test
        @DisplayName("re-running an interrupted adoption clears system values left without a system DEK")
        void rerunAdoptionClearsOrphanedSystemValues() throws Exception {
            var before = provider(LOST);
            before.store(ref("t1", "key"), "one", null, List.of("*"));
            before.pinSystemValue("audit-hmac-key", "pinned-under-the-lost-key");
            String orphan = persistence.meta.get(VaultSecretProvider.SYSTEM_VALUE_META_PREFIX + "audit-hmac-key");
            var after = provider(REPLACEMENT);
            after.adoptCurrentMasterKey();
            // What an interrupted run leaves: system DEKs gone, the value still there.
            persistence.meta.put(VaultSecretProvider.SYSTEM_VALUE_META_PREFIX + "audit-hmac-key", orphan);

            var rerun = after.adoptCurrentMasterKey();

            assertTrue(rerun.systemValuesReset());
            assertEquals("fresh", after.pinSystemValue("audit-hmac-key", "fresh"), "the pin must not fail on the orphaned value");
        }

        @Test
        @DisplayName("a vault holding no DEKs adopts a different key at startup — the dev 'restarted with another key' case")
        void emptyVaultAdoptsTheConfiguredKey() throws Exception {
            provider(LOST);
            assertTrue(persistence.meta.containsKey(VaultSecretProvider.KEK_CHECK_META_KEY));

            var after = provider(REPLACEMENT);

            after.store(ref("t1", "key"), "one", null, List.of("*"));
            assertEquals("one", after.resolve(ref("t1", "key")));
        }

        @Test
        @DisplayName("a DEK the configured key cannot open names adopt-master-key as a recovery option")
        void decryptFailureNamesAdoption() throws Exception {
            provider(LOST).store(ref("t1", "key"), "one", null, List.of("*"));

            var failure = assertThrows(SecretProviderException.class, () -> provider(REPLACEMENT).resolve(ref("t1", "key")));

            assertTrue(failure.getMessage().contains("adopt-master-key"), failure.getMessage());
        }
    }

    // ─── m1: a later rotation after an interrupted legacy migration ───

    @Nested
    @DisplayName("rotation after an interrupted legacy-salt migration")
    class AfterInterruptedMigration {

        private static final String NEWER = "master-key-three-5555555";

        @Test
        @DisplayName("every DEK re-wrapped, salt never promoted, nodes restarted: a later rotation still succeeds")
        void laterRotationSucceedsWhenEveryDekWasReached() throws Exception {
            seedLegacyTenant("t1", "one");
            seedLegacyTenant("t2", "two");
            var provider = provider(MASTER);
            persistence.failNextSetIfAbsentFor = "vault-kek-salt";
            assertThrows(SecretProviderException.class, () -> provider.rotateKek(MASTER, NEW_MASTER));

            var restarted = provider(NEW_MASTER);
            restarted.store(ref("t9", "key"), "nine", null, List.of("*"));

            // The legacy-salt derivation of NEW_MASTER opens none of these DEKs; the
            // pending-salt one opens all of them.
            assertEquals(3, restarted.rotateKek(NEW_MASTER, NEWER));

            var again = provider(NEWER);
            assertEquals("one", again.resolve(ref("t1", "key")));
            assertEquals("two", again.resolve(ref("t2", "key")));
            assertEquals("nine", again.resolve(ref("t9", "key")));
        }

        @Test
        @DisplayName("a DEK the migration never reached refuses a later rotation with guidance, and finishing the earlier one fixes it")
        void unreachedDekGetsGuidance() throws Exception {
            seedLegacyTenant("t1", "one");
            seedLegacyTenant("t2", "two");
            var provider = provider(MASTER);
            persistence.failDekRewrapsAfter = 1;
            assertThrows(SecretProviderException.class, () -> provider.rotateKek(MASTER, NEW_MASTER));
            persistence.failDekRewrapsAfter = -1;

            var restarted = provider(NEW_MASTER);
            var refusal = assertThrows(SecretProviderException.class, () -> restarted.rotateKek(NEW_MASTER, NEWER));
            assertTrue(refusal.getMessage().contains("previous key to the current one"), refusal.getMessage());

            assertEquals(2, restarted.rotateKek(MASTER, NEW_MASTER));
            assertEquals(2, restarted.rotateKek(NEW_MASTER, NEWER));
            var again = provider(NEWER);
            assertEquals("one", again.resolve(ref("t1", "key")));
            assertEquals("two", again.resolve(ref("t2", "key")));
        }

        @Test
        @DisplayName("salt promoted but the pending marker not deleted: a re-run completes it")
        void promotedSaltWithLeftoverPendingIsCompletedByARerun() throws Exception {
            seedLegacyTenant("t1", "one");
            var provider = provider(MASTER);
            persistence.failNextMetaDelete = new PersistenceException("delete failed");
            assertThrows(SecretProviderException.class, () -> provider.rotateKek(MASTER, NEW_MASTER));
            assertTrue(persistence.meta.containsKey("vault-kek-salt"));
            assertTrue(persistence.meta.containsKey("vault-kek-salt-pending"));

            assertEquals(1, provider.rotateKek(MASTER, NEW_MASTER));

            assertNull(persistence.meta.get("vault-kek-salt-pending"));
            assertEquals("one", provider(NEW_MASTER).resolve(ref("t1", "key")));
        }

        /**
         * Salt promoted, marker left behind, and the nodes restarted instead of
         * re-running the rotation. The marker must no longer make a DEK failure read as
         * an unfinished rotation: that message drops the reset and adopt-master-key
         * guidance, which is what a genuinely lost key needs.
         */
        @Test
        @DisplayName("a pending marker left after the salt was promoted does not hide the lost-key guidance")
        void stalePendingMarkerDoesNotHideLostKeyGuidance() throws Exception {
            seedLegacyTenant("t1", "one");
            var provider = provider(MASTER);
            persistence.failNextMetaDelete = new PersistenceException("delete failed");
            assertThrows(SecretProviderException.class, () -> provider.rotateKek(MASTER, NEW_MASTER));
            // The restart's own clean-up fails too, so the marker survives it.
            persistence.failNextMetaDelete = new PersistenceException("delete failed again");
            var restarted = provider("some-other-master-key-777");
            assertTrue(persistence.meta.containsKey("vault-kek-salt-pending"));

            var failure = assertThrows(SecretProviderException.class, () -> restarted.resolve(ref("t1", "key")));

            assertTrue(failure.getMessage().contains("adopt-master-key"), failure.getMessage());
            assertFalse(failure.getMessage().contains("did not finish"), failure.getMessage());
        }

        @Test
        @DisplayName("a restart on a promoted salt removes the pending marker a failed delete left behind")
        void restartRemovesAStalePendingMarker() throws Exception {
            seedLegacyTenant("t1", "one");
            var provider = provider(MASTER);
            persistence.failNextMetaDelete = new PersistenceException("delete failed");
            assertThrows(SecretProviderException.class, () -> provider.rotateKek(MASTER, NEW_MASTER));
            assertTrue(persistence.meta.containsKey("vault-kek-salt-pending"));

            var restarted = provider(NEW_MASTER);

            assertNull(persistence.meta.get("vault-kek-salt-pending"));
            assertEquals("one", restarted.resolve(ref("t1", "key")));
        }
    }

    // ─── m2: a replica that stalls across the announcement ───

    @Nested
    @DisplayName("stale replica racing a KEK rotation")
    class StaleReplicaRace {

        private static final String CHECKSUM_KEY_META = "vault-checksum-key";

        @Test
        @DisplayName("a first DEK inserted after the announcement is taken back before anything is sealed with it")
        void firstDekIsTakenBack() throws Exception {
            var rotating = provider(MASTER);
            var stale = provider(MASTER);
            rotating.store(ref("t1", "key"), "one", null, List.of("*"));

            persistence.beforeNextInsertDek = () -> rotate(rotating);
            var failure = assertThrows(SecretProviderException.class, () -> stale.store(ref("t9", "key"), "nine", null, List.of("*")));

            assertTrue(failure.getMessage().contains("taken back"), failure.getMessage());
            assertTrue(persistence.listDeks("t9").isEmpty());
            assertTrue(persistence.listSecretsByTenant("t9").isEmpty());
        }

        @Test
        @DisplayName("a DEK rotation on a stale replica takes its new generation back before sweeping any secret onto it")
        void rotateDekOnAStaleReplica() throws Exception {
            var rotating = provider(MASTER);
            var stale = provider(MASTER);
            stale.store(ref("t9", "key"), "nine", null, List.of("*"));

            persistence.beforeNextInsertDek = () -> rotate(rotating);
            assertThrows(SecretProviderException.class, () -> stale.rotateDek("t9"));

            assertEquals(1, persistence.listDeks("t9").size());
            assertEquals("nine", provider(NEW_MASTER).resolve(ref("t9", "key")));
        }

        /**
         * The rotation re-reads the checksum key as its last step, so a key a stale
         * replica inserts after that read — wrapped under the retired KEK — would be
         * seen by nobody, and every node restarted with the new master key would fail
         * on its next store. The DEK rotation reaches this through the legacy-checksum
         * upgrade.
         */
        @Test
        @DisplayName("a first checksum key a DEK rotation inserts after the KEK rotation is taken back")
        void checksumKeyFromRotateDekIsTakenBack() throws Exception {
            var rotating = provider(MASTER);
            provider(MASTER).store(ref("t9", "key"), "nine", null, List.of("*"));
            persistence.secrets.get("t9/key").setChecksum(VaultChecksum.legacy("nine"));
            persistence.meta.remove(CHECKSUM_KEY_META);
            // A deployment that never had a checksum key never tagged a grant either.
            persistence.stripTags("t9", "key");
            persistence.meta.remove(VaultGrantGuard.META_KEY);
            var stale = provider(MASTER);

            persistence.beforeNextSetIfAbsent = () -> rotate(rotating);
            assertThrows(SecretProviderException.class, () -> stale.rotateDek("t9"));

            assertNull(persistence.meta.get(CHECKSUM_KEY_META), "nothing may stay wrapped under the retired KEK");
            assertNewMasterKeyNodeCanStore();
            assertEquals("nine", provider(NEW_MASTER).resolve(ref("t9", "key")));
        }

        @Test
        @DisplayName("a first checksum key a store inserts after the KEK rotation is taken back")
        void checksumKeyFromStoreIsTakenBack() throws Exception {
            var rotating = provider(MASTER);
            rotating.store(ref("t1", "key"), "one", null, List.of("*"));
            persistence.meta.remove(CHECKSUM_KEY_META);
            var stale = provider(MASTER);

            persistence.beforeNextSetIfAbsent = () -> rotate(rotating);
            assertThrows(Exception.class, () -> stale.store(ref("t1", "other"), "two", null, List.of("*")));

            assertNull(persistence.meta.get(CHECKSUM_KEY_META), "nothing may stay wrapped under the retired KEK");
            assertNewMasterKeyNodeCanStore();
        }

        private void assertNewMasterKeyNodeCanStore() throws Exception {
            var restarted = provider(NEW_MASTER);
            restarted.store(ref("t1", "after-restart"), "fresh", null, List.of("*"));
            String checksum = persistence.secrets.get("t1/after-restart").getChecksum();
            assertTrue(restarted.matchesChecksum("t1", checksum, "fresh"));
        }

        private void rotate(VaultSecretProvider provider) {
            try {
                provider.rotateKek(MASTER, NEW_MASTER);
            } catch (SecretProviderException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    // ─── m3: the decrypt-failure message during an unfinished rotation ───

    @Test
    @DisplayName("a DEK an unfinished rotation did not reach says to re-run the rotation, not to reset")
    void unfinishedRotationMessage() throws Exception {
        var provider = provider(MASTER);
        provider.store(ref("t1", "key"), "one", null, List.of("*"));
        provider.store(ref("t2", "key"), "two", null, List.of("*"));
        persistence.failDekRewrapsAfter = 1;
        assertThrows(SecretProviderException.class, () -> provider.rotateKek(MASTER, NEW_MASTER));
        persistence.failDekRewrapsAfter = -1;

        var failure = assertThrows(SecretProviderException.class, () -> provider(NEW_MASTER).resolve(ref("t2", "key")));

        assertTrue(failure.getMessage().contains("did not finish") && failure.getMessage().contains("rotate-kek"), failure.getMessage());
        assertTrue(failure.getMessage().contains("Only if the previous master key is lost"), failure.getMessage());
        // The endpoint answers 400 without confirm=true, so the hint has to carry it.
        assertTrue(failure.getMessage().contains("/reset?confirm=true"), failure.getMessage());
    }

    @Test
    @DisplayName("during an unfinished legacy-salt migration the message offers no reset at all")
    void unfinishedLegacyMigrationMessageOffersNoReset() throws Exception {
        seedLegacyTenant("t1", "one");
        seedLegacyTenant("t2", "two");
        var provider = provider(MASTER);
        persistence.failDekRewrapsAfter = 1;
        assertThrows(SecretProviderException.class, () -> provider.rotateKek(MASTER, NEW_MASTER));
        persistence.failDekRewrapsAfter = -1;

        var failure = assertThrows(SecretProviderException.class, () -> provider(NEW_MASTER).resolve(ref("t2", "key")));

        assertTrue(failure.getMessage().contains("rotate-kek"), failure.getMessage());
        assertFalse(failure.getMessage().contains("/reset"), failure.getMessage());
    }

    // ─── reconciled with main: rollback, checksum key ───

    @Nested
    @DisplayName("KEK rotation on main's rollback")
    class RollbackAndChecksumKey {

        private static final String CHECKSUM_KEY_META = "vault-checksum-key";

        @Test
        @DisplayName("a transient commit failure rolls every DEK back, restores the check value and discards a fresh pending salt")
        void transientFailureIsRolledBackCompletely() throws Exception {
            seedLegacyTenant("t1", "one");
            seedLegacyTenant("t2", "two");
            var provider = provider(MASTER);
            String checkBefore = persistence.meta.get(VaultSecretProvider.KEK_CHECK_META_KEY);
            String t1Before = persistence.deks.get("t1/1").getEncryptedDek();
            String t2Before = persistence.deks.get("t2/1").getEncryptedDek();

            // The first re-wrap succeeds, the second fails once; the rollback's own write
            // then succeeds.
            persistence.beforeNextDekRewrap = () -> persistence.beforeNextDekRewrap = () -> persistence.failNextDekRewrap = new PersistenceException(
                    "transient");
            var failure = assertThrows(SecretProviderException.class, () -> provider.rotateKek(MASTER, NEW_MASTER));

            assertTrue(failure.getMessage().contains("rolled back"), failure.getMessage());
            assertEquals(t1Before, persistence.deks.get("t1/1").getEncryptedDek(), "the DEK re-wrapped first is restored");
            assertEquals(t2Before, persistence.deks.get("t2/1").getEncryptedDek());
            assertEquals(checkBefore, persistence.meta.get(VaultSecretProvider.KEK_CHECK_META_KEY), "the announcement is taken back");
            assertNull(persistence.meta.get("vault-kek-salt-pending"), "nothing is wrapped under the reserved salt any more");
            assertEquals("one", provider(MASTER).resolve(ref("t1", "key")));
            assertEquals("two", provider(MASTER).resolve(ref("t2", "key")));

            assertEquals(2, provider.rotateKek(MASTER, NEW_MASTER));
            assertEquals("one", provider(NEW_MASTER).resolve(ref("t1", "key")));
        }

        @Test
        @DisplayName("a checksum key another replica created during the rotation is re-wrapped too")
        void checksumKeyCreatedMidRotationIsCaughtUp() throws Exception {
            var provider = provider(MASTER);
            provider.store(ref("t1", "key"), "one", null, List.of("*"));
            persistence.meta.remove(CHECKSUM_KEY_META);
            byte[] oldKek = EnvelopeCrypto.deriveKeyFromString(MASTER, persistedSalt());
            byte[] raw = EnvelopeCrypto.generateDek();

            persistence.beforeNextDekRewrap = () -> {
                var wrapped = EnvelopeCrypto.encryptDek(raw, oldKek);
                persistence.meta.put(CHECKSUM_KEY_META, wrapped.iv() + "|" + wrapped.ciphertext());
            };
            provider.rotateKek(MASTER, NEW_MASTER);

            String checksum = VaultChecksum.compute(raw, "t1", "one");
            assertTrue(provider(NEW_MASTER).matchesChecksum("t1", checksum, "one"), "the key must open under the new master key");
        }

        @Test
        @DisplayName("a node whose KEK is no longer the vault's does not create the checksum key")
        void staleNodeDoesNotCreateTheChecksumKey() throws Exception {
            provider(MASTER).store(ref("t1", "key"), "one", null, List.of("*"));
            persistence.meta.remove(CHECKSUM_KEY_META);
            // A node that has not loaded the key yet.
            var provider = provider(MASTER);
            // A rotation elsewhere announced another KEK; this node's DEK is still
            // readable.
            byte[] otherKek = EnvelopeCrypto.deriveKeyFromString(NEW_MASTER, persistedSalt());
            var announced = EnvelopeCrypto.encrypt("eddi-vault-kek-check", otherKek, "eddi-kek-check|v1".getBytes(StandardCharsets.UTF_8));
            persistence.meta.put(VaultSecretProvider.KEK_CHECK_META_KEY, announced.iv() + ":" + announced.ciphertext());

            assertThrows(SecretProviderException.class, () -> provider.store(ref("t1", "other"), "two", null, List.of("*")));

            assertNull(persistence.meta.get(CHECKSUM_KEY_META), "nothing may be wrapped under the retired KEK");
        }
    }

    // ─── helpers ───

    /**
     * A tenant as a pre-6.0.2 deployment left it: a DEK wrapped under the KEK from
     * the legacy fixed salt, no salt in the metadata, and one secret — all written
     * without associated data.
     */
    private void seedLegacyTenant(String tenant, String value) {
        byte[] kek = EnvelopeCrypto.deriveKeyFromString(MASTER, LEGACY_SALT);
        byte[] dek = EnvelopeCrypto.generateDek();
        var wrapped = EnvelopeCrypto.encryptDek(dek, kek);
        persistence.deks.put(tenant + "/1", new EncryptedDek(UUID.randomUUID().toString(), tenant, 1, wrapped.ciphertext(), wrapped.iv(),
                Instant.now()));
        var sealed = EnvelopeCrypto.encrypt(value, dek);
        persistence.secrets.put(tenant + "/key", new EncryptedSecret(UUID.randomUUID().toString(), tenant, "key", sealed.ciphertext(), sealed.iv(),
                EncryptedDek.dekId(tenant, 1), null, null, List.of("*"), Instant.now(), null, null));
    }

    /**
     * A tenant whose DEK is wrapped under {@code kek}; its secret is sealed in the
     * unbound form, which still resolves.
     */
    private void seedTenant(String tenant, String value, byte[] kek) {
        byte[] dek = EnvelopeCrypto.generateDek();
        var wrapped = EnvelopeCrypto.encryptDek(dek, kek);
        persistence.deks.put(tenant + "/1", new EncryptedDek(UUID.randomUUID().toString(), tenant, 1, wrapped.ciphertext(), wrapped.iv(),
                Instant.now()));
        var sealed = EnvelopeCrypto.encrypt(value, dek);
        persistence.secrets.put(tenant + "/key", new EncryptedSecret(UUID.randomUUID().toString(), tenant, "key", sealed.ciphertext(), sealed.iv(),
                EncryptedDek.dekId(tenant, 1), null, null, List.of("*"), Instant.now(), null, null));
    }
}
