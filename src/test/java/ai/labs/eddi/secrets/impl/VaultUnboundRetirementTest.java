/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.impl;

import ai.labs.eddi.secrets.ISecretProvider.SealedValue;
import ai.labs.eddi.secrets.ISecretProvider.SecretProviderException;
import ai.labs.eddi.secrets.SealedDataRotationParticipant;
import ai.labs.eddi.secrets.crypto.EnvelopeCrypto;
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
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Values sealed before ciphertexts were bound to their rows are re-sealed by
 * the pass at startup, and stop being opened once the pass at the end of the
 * settle period has found none left either — unless the operator's setting says
 * otherwise. Real AES-GCM over the in-memory store.
 */
class VaultUnboundRetirementTest {

    private static final String MASTER = "master-key-one-1234567890";
    private static final String TENANT = "acme";
    private static final String CONTEXT = "connection-grant|access|4:jira|5:alice";
    private static final Instant START = Instant.parse("2026-12-25T08:00:00Z");
    private static final Duration SETTLE = Duration.ofHours(24);

    private InMemorySecretPersistence persistence;
    private Instant now;
    private Grants grants;
    private VaultSecretProvider vault;
    private byte[] rawDek;
    private EncryptedDek dek;

    /** Something else that keeps values sealed with the tenant's DEK. */
    private static final class Grants implements SealedDataRotationParticipant {
        SealedValue held;
        boolean writeLosesItsGuard;
        Runnable duringThePass = () -> {
        };

        @Override
        public String sealedDataDescription() {
            return "test grants";
        }

        @Override
        public int resealAll(String tenantId, String activeDekId, Resealer resealer) {
            return 0;
        }

        @Override
        public int rebindAll(String tenantId, Resealer rebinder) {
            duringThePass.run();
            if (held == null || !TENANT.equals(tenantId)) {
                return 0;
            }
            SealedValue bound = rebinder.reseal(held, CONTEXT);
            if (bound == held) {
                return 0;
            }
            if (writeLosesItsGuard) {
                return 1;
            }
            held = bound;
            return 0;
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        persistence = new InMemorySecretPersistence();
        now = START;
        grants = new Grants();
        vault = node();
        // A bound secret creates the tenant's first DEK generation.
        vault.store(new SecretReference(TENANT, "bound"), "bound-value", null, List.of("*"));
        byte[] kek = EnvelopeCrypto.deriveKeyFromString(MASTER, Base64.getDecoder().decode(persistence.meta.get("vault-kek-salt")));
        dek = persistence.deks.get(TENANT + "/1");
        rawDek = EnvelopeCrypto.decryptDek(dek.getEncryptedDek(), dek.getIv(), kek);
    }

    @SuppressWarnings("unchecked")
    private VaultSecretProvider node() {
        Instance<SealedDataRotationParticipant> participants = mock(Instance.class);
        when(participants.isUnsatisfied()).thenReturn(false);
        when(participants.iterator()).thenAnswer(call -> List.<SealedDataRotationParticipant>of(grants).iterator());
        var provider = new VaultSecretProvider(Optional.of(MASTER), persistence, new VaultSaltManager(persistence), new SimpleMeterRegistry(),
                participants);
        provider.initMetrics();
        provider.clock = () -> now;
        provider.bindingSettlePeriod = SETTLE;
        // The seeded rows carry no grant tags; that check has its own test.
        provider.grantBinding = "off";
        provider.onStartup(mock(StartupEvent.class));
        return provider;
    }

    /** A named secret as it was written before AAD binding existed. */
    private SecretReference seedUnboundSecret(String key, String value) {
        var unbound = EnvelopeCrypto.encrypt(value, rawDek);
        var row = new EncryptedSecret(UUID.randomUUID().toString(), TENANT, key, unbound.ciphertext(), unbound.iv(), dek.dekId(), null, null,
                List.of("*"), Instant.now(), null, null);
        persistence.secrets.put(TENANT + "/" + key, row);
        return new SecretReference(TENANT, key);
    }

    /** A sealed runtime value as it was written before context binding existed. */
    private SealedValue unboundValue(String value) {
        var unbound = EnvelopeCrypto.encrypt(value, rawDek);
        return new SealedValue(unbound.ciphertext(), unbound.iv(), dek.dekId());
    }

    private boolean opensWithoutBinding(String key) {
        EncryptedSecret row = persistence.secrets.get(TENANT + "/" + key);
        try {
            EnvelopeCrypto.decrypt(row.getEncryptedValue(), row.getIv(), rawDek);
            return true;
        } catch (EnvelopeCrypto.CryptoException e) {
            return false;
        }
    }

    private void afterTheSettlePeriod() {
        now = START.plus(SETTLE).plusSeconds(1);
    }

    @Test
    @DisplayName("the pass re-seals a named secret nobody has read, and sealed runtime data on the generation it is on")
    void passResealsEverything() throws Exception {
        seedUnboundSecret("never-read", "old-value");
        grants.held = unboundValue("refresh-token");

        var result = vault.migrateBindings();

        assertEquals(2, result.unboundResealed());
        assertEquals(0, result.unboundLeft());
        assertFalse(opensWithoutBinding("never-read"));
        assertEquals(dek.dekId(), grants.held.dekId(), "binding is not a rotation");
        // Bound now: opens with the setting that refuses everything unbound.
        vault.acceptUnboundLegacyData = Optional.of(false);
        assertEquals("old-value", vault.resolve(new SecretReference(TENANT, "never-read")));
        assertEquals("refresh-token", vault.unseal(TENANT, grants.held, CONTEXT));
    }

    @Test
    @DisplayName("a clean pass starts the period; refusal starts only when the pass at its end has found nothing either")
    void retiresAfterTheLastPass() throws Exception {
        var result = vault.migrateBindings();
        assertEquals(START.plus(SETTLE), result.unboundRetiresAt());
        assertEquals(START.plus(SETTLE), result.nextPassDue(), "the pass is asked to run again when the period ends");
        assertFalse(vault.unboundDataRetired());

        afterTheSettlePeriod();
        assertFalse(vault.unboundDataRetired(), "the end of the period alone refuses nothing");

        var last = vault.migrateBindings();
        assertNull(last.nextPassDue());
        assertNull(last.unboundRetiresAt());
        assertTrue(vault.unboundDataRetired());
        SecretReference late = seedUnboundSecret("appeared-later", "moved-here");

        assertThrows(SecretProviderException.class, () -> vault.resolve(late));
        assertTrue(opensWithoutBinding("appeared-later"), "a refused value is not re-sealed either");
        assertThrows(SecretProviderException.class, () -> vault.unseal(TENANT, unboundValue("token"), CONTEXT));
        assertEquals("bound-value", vault.resolve(new SecretReference(TENANT, "bound")));
        assertTrue(node().unboundDataRetired(), "another node goes by the same records");
    }

    @Test
    @DisplayName("a value an older node wrote late in the period, and nobody read, is re-sealed by the last pass and not refused")
    void anOlderNodeWritingLate() throws Exception {
        vault.migrateBindings();
        now = START.plus(SETTLE).minusSeconds(60);
        SecretReference cold = seedUnboundSecret("cold", "written-late");
        grants.held = unboundValue("refresh-token");
        AtomicInteger asked = new AtomicInteger();
        vault.onLastPassOwed(asked::incrementAndGet);

        afterTheSettlePeriod();
        // Read before the last pass got to it: still opens, and asks for the pass.
        assertEquals("refresh-token", vault.unseal(TENANT, grants.held, CONTEXT));
        assertTrue(asked.get() > 0);

        var last = vault.migrateBindings();

        assertEquals(2, last.unboundResealed());
        assertFalse(opensWithoutBinding("cold"));
        assertTrue(vault.unboundDataRetired());
        assertEquals("written-late", vault.resolve(cold));
        assertEquals("refresh-token", vault.unseal(TENANT, grants.held, CONTEXT));
    }

    @Test
    @DisplayName("an unbound value read inside the period is accepted, and the read writes no vault metadata")
    void aReadInsideThePeriodChangesNoRecord() throws Exception {
        vault.migrateBindings();
        String record = persistence.meta.get(VaultUnboundRetirement.META_KEY);
        now = START.plus(Duration.ofHours(1));

        assertEquals("v", vault.resolve(seedUnboundSecret("from-old-node", "v")));
        assertEquals("token", vault.unseal(TENANT, unboundValue("token"), CONTEXT));

        assertEquals(record, persistence.meta.get(VaultUnboundRetirement.META_KEY), "an allowed read does not depend on a metadata write");
        assertNull(persistence.meta.get(VaultUnboundRetirement.FINAL_META_KEY));
    }

    @Test
    @DisplayName("a last pass that leaves something, or began before the period ended, records nothing and is owed again")
    void anUnfinishedLastPassIsRepeated() throws Exception {
        vault.migrateBindings();
        afterTheSettlePeriod();
        grants.held = unboundValue("refresh-token");
        grants.writeLosesItsGuard = true;

        var unfinished = vault.migrateBindings();

        assertEquals(1, unfinished.unboundLeft());
        assertEquals(START.plus(SETTLE), unfinished.nextPassDue(), "due and not done: the runner repeats it");
        assertFalse(vault.unboundDataRetired());
        assertEquals("refresh-token", vault.unseal(TENANT, grants.held, CONTEXT));

        grants.writeLosesItsGuard = false;
        assertNull(vault.migrateBindings().nextPassDue());
        assertTrue(vault.unboundDataRetired());
    }

    @Test
    @DisplayName("a pass that began before the period ended is not the last pass, even if it ends after it")
    void aPassAcrossTheDeadlineIsNotTheLastPass() throws Exception {
        vault.migrateBindings();
        now = START.plus(SETTLE).minusSeconds(1);
        grants.duringThePass = this::afterTheSettlePeriod;

        var across = vault.migrateBindings();

        assertNotNull(across.nextPassDue());
        assertFalse(vault.unboundDataRetired());
    }

    @Test
    @DisplayName("while something unbound is left, nothing is recorded and everything keeps opening")
    void notCleanMeansNotRetired() throws Exception {
        grants.held = unboundValue("refresh-token");
        grants.writeLosesItsGuard = true;

        var result = vault.migrateBindings();

        assertEquals(1, result.unboundLeft());
        assertNull(result.unboundRetiresAt());
        afterTheSettlePeriod();
        assertEquals("refresh-token", vault.unseal(TENANT, grants.held, CONTEXT));

        grants.writeLosesItsGuard = false;
        assertEquals(0, vault.migrateBindings().unboundLeft(), "the next start moves it");
    }

    @Test
    @DisplayName("a row the pass could not look at is not a clean row: nothing is recorded, and the next pass re-seals it")
    void uninspectedRowIsNotClean() throws Exception {
        SecretReference unbound = seedUnboundSecret("unbound", "v");
        // The store is briefly unreachable while this row's data key is read.
        persistence.secrets.remove(TENANT + "/bound");
        persistence.failNextFindDek = new PersistenceException("store unreachable");

        var result = vault.migrateBindings();

        assertEquals(1, result.unboundLeft());
        assertNull(result.unboundRetiresAt(), "an incomplete pass must not start the countdown");
        assertNull(persistence.meta.get(VaultUnboundRetirement.META_KEY));
        afterTheSettlePeriod();
        assertEquals("v", vault.resolve(unbound), "the value keeps opening");

        var next = vault.migrateBindings();
        assertEquals(0, next.unboundLeft());
        assertNotNull(next.unboundRetiresAt());
    }

    @Test
    @DisplayName("the operator's false refuses unbound values at once, and the pass leaves them alone")
    void explicitFalseWins() throws Exception {
        SecretReference unbound = seedUnboundSecret("unbound", "v");
        vault.acceptUnboundLegacyData = Optional.of(false);

        var result = vault.migrateBindings();

        assertEquals(1, result.unboundLeft());
        assertTrue(opensWithoutBinding("unbound"));
        assertTrue(vault.unboundDataRetired());
        assertThrows(SecretProviderException.class, () -> vault.resolve(unbound));
    }

    @Test
    @DisplayName("the operator's true keeps opening unbound values after the vault's own record would refuse them")
    void explicitTrueWins() throws Exception {
        vault.migrateBindings();
        afterTheSettlePeriod();
        vault.migrateBindings();
        assertTrue(vault.unboundDataRetired());
        vault.acceptUnboundLegacyData = Optional.of(true);

        assertEquals("v", vault.resolve(seedUnboundSecret("unbound", "v")));
        assertFalse(opensWithoutBinding("unbound"), "and it is still re-sealed on read");
    }

    @Test
    @DisplayName("a copy restored from before the binding is brought back with the setting, and stays readable without it")
    void restoredCopyIsRecoverable() throws Exception {
        vault.migrateBindings();
        afterTheSettlePeriod();
        vault.migrateBindings();
        SecretReference restored = seedUnboundSecret("restored", "from-backup");
        grants.held = unboundValue("restored-token");
        assertThrows(SecretProviderException.class, () -> vault.resolve(restored));

        VaultSecretProvider restarted = node();
        restarted.acceptUnboundLegacyData = Optional.of(true);
        assertEquals(2, restarted.migrateBindings().unboundResealed());

        VaultSecretProvider withoutTheSetting = node();
        assertEquals("from-backup", withoutTheSetting.resolve(restored));
        assertEquals("restored-token", withoutTheSetting.unseal(TENANT, grants.held, CONTEXT));
    }

    @Test
    @DisplayName("the record cannot be forged or moved in time; removing it reopens acceptance, which only false prevents")
    void theRecordIsSigned() throws Exception {
        vault.migrateBindings();
        String record = persistence.meta.get(VaultUnboundRetirement.META_KEY);
        assertNotNull(record);

        // An unsigned record claiming "clean since long ago" is not believed.
        persistence.meta.put(VaultUnboundRetirement.META_KEY, "v1|0|forged");
        assertFalse(vault.unboundDataRetired());

        persistence.meta.put(VaultUnboundRetirement.META_KEY, record);
        afterTheSettlePeriod();
        // Nor is an unsigned record of the last pass.
        persistence.meta.put(VaultUnboundRetirement.FINAL_META_KEY, "v1|" + now.toEpochMilli() + "|forged");
        assertFalse(vault.unboundDataRetired());
        persistence.meta.remove(VaultUnboundRetirement.FINAL_META_KEY);
        vault.migrateBindings();
        assertTrue(vault.unboundDataRetired());

        persistence.meta.remove(VaultUnboundRetirement.META_KEY);
        assertFalse(node().unboundDataRetired());
        vault.acceptUnboundLegacyData = Optional.of(false);
        assertTrue(vault.unboundDataRetired());
    }
}
