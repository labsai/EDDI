/* Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.impl;

import ai.labs.eddi.secrets.ISecretProvider.GrantConflictException;
import ai.labs.eddi.secrets.ISecretProvider.GrantIntegrityException;
import ai.labs.eddi.secrets.ISecretProvider.SecretNotFoundException;
import ai.labs.eddi.secrets.ISecretProvider.SecretProviderException;
import ai.labs.eddi.secrets.ISecretProvider.WriteOutcomeUnknownException;
import ai.labs.eddi.secrets.crypto.EnvelopeCrypto;
import ai.labs.eddi.secrets.crypto.VaultChecksum;
import ai.labs.eddi.secrets.crypto.VaultSaltManager;
import ai.labs.eddi.secrets.model.EncryptedDek;
import ai.labs.eddi.secrets.model.EncryptedSecret;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import ai.labs.eddi.secrets.persistence.ISecretPersistence;
import ai.labs.eddi.secrets.persistence.PersistenceException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.runtime.LaunchMode;
import io.quarkus.runtime.StartupEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * Behavioural tests for {@link VaultSecretProvider#updateGrant}, the write path
 * that changes who may use a secret without being given its value.
 * <p>
 * Real AES-256-GCM crypto over a stateful in-memory {@link ISecretPersistence},
 * rather than a Mockito mock per call. The central claim — "the value is
 * untouched" — is only worth anything if the secret can actually be decrypted
 * again afterwards, and a mock that returns whatever the test told it to return
 * cannot demonstrate that.
 */
class VaultSecretProviderGrantTest {

    private static final String MASTER_KEY = "test-master-key-12345678901234";
    private static final byte[] FIXED_SALT = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
    private static final String TENANT_ID = "test-tenant";
    private static final String KEY_NAME = "llm-api-key";
    private static final String PLAINTEXT = "AIzaSy-super-secret-value";
    private static final SecretReference REF = new SecretReference(TENANT_ID, KEY_NAME);

    private InMemorySecretPersistence persistence;
    private VaultSecretProvider provider;

    @BeforeEach
    void setUp() {
        persistence = new InMemorySecretPersistence();
        VaultSaltManager saltManager = mock(VaultSaltManager.class);
        when(saltManager.getSalt()).thenReturn(FIXED_SALT);
        when(saltManager.isUsingLegacySalt()).thenReturn(false);

        provider = new VaultSecretProvider(Optional.of(MASTER_KEY), persistence, saltManager, new SimpleMeterRegistry());
        provider.initMetrics();
        provider.onStartup(mock(StartupEvent.class));
    }

    /** A secret granted to exactly {@code allowedAgents}, stored for real. */
    private void storeSecret(List<String> allowedAgents) throws Exception {
        provider.store(REF, PLAINTEXT, "LLM provider key", allowedAgents);
    }

    // ─── Create-if-absent ───

    @Test
    @DisplayName("storeIfAbsent creates a missing secret and it resolves")
    void storeIfAbsentCreates() throws Exception {
        assertTrue(provider.storeIfAbsent(REF, PLAINTEXT, "first", List.of("*")));

        assertEquals(PLAINTEXT, provider.resolve(REF));
        assertEquals(1, persistence.insertIfAbsentCalls);
        assertEquals(0, persistence.upsertSecretCalls, "a create-if-absent must never reach the upsert");
    }

    @Test
    @DisplayName("storeIfAbsent leaves an existing secret exactly as it was")
    void storeIfAbsentDoesNotOverwrite() throws Exception {
        provider.store(REF, PLAINTEXT, "original", List.of("agent-one"));
        SecretMetadata before = provider.getMetadata(REF);

        assertFalse(provider.storeIfAbsent(REF, "a-different-value", "second", List.of("*")));

        // Metadata first: resolve() stamps lastAccessedAt, which is not what is under
        // test.
        assertEquals(before, provider.getMetadata(REF), "checksum, grant and description all untouched");
        assertEquals(PLAINTEXT, provider.resolve(REF));
    }

    @Test
    @DisplayName("storeIfAbsent does not read before it writes — the insert is the existence check")
    void storeIfAbsentDoesNotReadFirst() throws Exception {
        int readsBefore = persistence.findSecretCalls;

        provider.storeIfAbsent(REF, PLAINTEXT, "first", List.of("*"));

        assertEquals(readsBefore, persistence.findSecretCalls);
    }

    // ─── What a write says about itself ───

    @Test
    @DisplayName("a write names the lists it replaced and stored, also when another editor's write landed after its read")
    void aWriteNamesWhatItReplacedAndStored() throws Exception {
        provider.store(REF, PLAINTEXT, "d", List.of("agent-one"), List.of("a.example.com"));

        persistence.afterNextFind = () -> persistence.updateSecretAllowedHosts(TENANT_ID, KEY_NAME, List.of("b.example.com"), "g1:x");
        var grant = provider.updateGrant(REF, List.of("agent-two"), null);
        assertEquals(List.of("agent-one"), grant.before().allowedAgents());
        assertEquals(List.of("agent-two"), grant.after().allowedAgents());
        assertEquals(List.of("b.example.com"), grant.before().allowedHosts());
        assertEquals(List.of("b.example.com"), grant.after().allowedHosts());

        persistence.afterNextFind = () -> persistence.updateSecretGrant(TENANT_ID, KEY_NAME, List.of("agent-three"), "d", "g1:x");
        var stored = provider.store(REF, "v2", null, null, List.of("c.example.com"));
        assertEquals(List.of("agent-three"), stored.before().allowedAgents());
        assertEquals(List.of("agent-three"), stored.after().allowedAgents());
        assertEquals(List.of("b.example.com"), stored.before().allowedHosts());
        assertEquals(List.of("c.example.com"), stored.after().allowedHosts());
        assertEquals("d", stored.after().description());

        var hosts = provider.updateAllowedHosts(REF, List.of());
        assertEquals(List.of("agent-three"), hosts.after().allowedAgents());
        assertEquals(List.of("c.example.com"), hosts.before().allowedHosts());
        assertEquals(List.of(), hosts.after().allowedHosts());
    }

    @Test
    @DisplayName("a create replaces nothing; one that lost the race for the name says what it replaced")
    void aCreateSaysWhetherItReplacedSomething() throws Exception {
        assertNull(provider.store(REF, PLAINTEXT, null, List.of("agent-one")).before());

        SecretReference raced = new SecretReference(TENANT_ID, "raced");
        persistence.afterNextFind = () -> {
            try {
                provider.storeIfAbsent(raced, "winner", null, List.of("agent-winner"));
            } catch (SecretProviderException e) {
                throw new IllegalStateException(e);
            }
        };
        var write = provider.store(raced, PLAINTEXT, null, List.of("agent-one"));

        assertEquals(List.of("agent-winner"), write.before().allowedAgents());
        assertEquals(List.of("agent-one"), write.after().allowedAgents());
        assertEquals(PLAINTEXT, provider.resolve(raced));

        // The same race, and the acknowledgement of the update is lost.
        SecretReference again = new SecretReference(TENANT_ID, "raced-again");
        persistence.afterNextFind = () -> {
            try {
                provider.storeIfAbsent(again, "winner", null, List.of("agent-winner"));
            } catch (SecretProviderException e) {
                throw new IllegalStateException(e);
            }
            persistence.loseNextAcknowledgement = new PersistenceException("acknowledgement lost");
        };
        assertTrue(assertThrows(WriteOutcomeUnknownException.class, () -> provider.store(again, PLAINTEXT, null, List.of("agent-one"))).isUpdate());
    }

    @Test
    @DisplayName("only a failure of the write itself leaves the outcome open; a failure before it does not")
    void onlyAFailedWriteLeavesTheOutcomeOpen() throws Exception {
        storeSecret(List.of("agent-one"));

        persistence.loseNextAcknowledgement = new PersistenceException("acknowledgement lost");
        assertThrows(WriteOutcomeUnknownException.class, () -> provider.updateGrant(REF, List.of("agent-two"), null));
        assertEquals(List.of("agent-two"), provider.getStoredMetadata(REF).allowedAgents());
        persistence.loseNextAcknowledgement = new PersistenceException("acknowledgement lost");
        assertThrows(WriteOutcomeUnknownException.class, () -> provider.updateAllowedHosts(REF, List.of("a.example.com")));
        persistence.loseNextAcknowledgement = new PersistenceException("acknowledgement lost");
        assertTrue(assertThrows(WriteOutcomeUnknownException.class, () -> provider.store(REF, "v2", null, List.of("agent-two"))).isUpdate());

        persistence.afterNextFind = () -> {
            throw new PersistenceException("store unreachable");
        };
        var failedRead = assertThrows(SecretProviderException.class, () -> provider.updateGrant(REF, List.of("agent-two"), null));
        assertFalse(failedRead instanceof WriteOutcomeUnknownException);
    }

    // ─── Widening ───

    @Test
    @DisplayName("widening a grant adds the agent, without the caller ever holding the plaintext")
    void widenGrant() throws Exception {
        storeSecret(List.of("agent-one", "agent-two"));

        // The operational case this exists for: a third agent is deployed and
        // references the same key. Nothing here supplies a value.
        SecretMetadata updated = provider.updateGrant(REF, List.of("agent-one", "agent-two", "agent-three"), null).after();

        assertEquals(List.of("agent-one", "agent-two", "agent-three"), updated.allowedAgents());
        assertEquals(List.of("agent-one", "agent-two", "agent-three"), provider.getMetadata(REF).allowedAgents());
    }

    @Test
    @DisplayName("a grant edit leaves the description alone when none is given")
    void widenGrantKeepsDescription() throws Exception {
        storeSecret(List.of("agent-one"));

        SecretMetadata updated = provider.updateGrant(REF, List.of("agent-one", "agent-two"), null).after();

        assertEquals("LLM provider key", updated.description());
        assertEquals("LLM provider key", provider.getMetadata(REF).description());
    }

    @Test
    @DisplayName("a grant edit can also replace the description")
    void grantEditReplacesDescription() throws Exception {
        storeSecret(List.of("agent-one"));

        provider.updateGrant(REF, List.of("agent-one"), "LLM provider key (production)");

        assertEquals("LLM provider key (production)", provider.getMetadata(REF).description());
    }

    @Test
    @DisplayName("an empty description clears it (null keeping it is covered above)")
    void emptyDescriptionClears() throws Exception {
        storeSecret(List.of("agent-one"));

        provider.updateGrant(REF, List.of("agent-one"), "");

        assertEquals("", provider.getMetadata(REF).description());
    }

    // ─── Tightening ───

    @Test
    @DisplayName("tightening a grant removes agents, and the secret still resolves for the ones left")
    void tightenGrant() throws Exception {
        storeSecret(List.of("agent-one", "agent-two", "agent-three"));

        SecretMetadata updated = provider.updateGrant(REF, List.of("agent-one"), null).after();

        assertEquals(List.of("agent-one"), updated.allowedAgents());
        assertEquals(List.of("agent-one"), provider.getMetadata(REF).allowedAgents());
        // Narrowing a grant is not a revocation of the value: resolution is not
        // grant-aware, which is exactly why the REST layer has to warn about
        // deployed agents rather than rely on resolution failing.
        assertEquals(PLAINTEXT, provider.resolve(REF));
    }

    // ─── The wildcard ───

    @Test
    @DisplayName("the wildcard can be set on a narrowed secret")
    void setWildcard() throws Exception {
        storeSecret(List.of("agent-one"));

        SecretMetadata updated = provider.updateGrant(REF, List.of("*"), null).after();

        assertEquals(List.of("*"), updated.allowedAgents());
        assertTrue(SecretMetadata.grantsAllAgents(provider.getMetadata(REF).allowedAgents()));
    }

    @Test
    @DisplayName("the wildcard can be cleared, replacing it with a specific list")
    void clearWildcard() throws Exception {
        storeSecret(List.of("*"));

        SecretMetadata updated = provider.updateGrant(REF, List.of("agent-one"), null).after();

        assertEquals(List.of("agent-one"), updated.allowedAgents());
        assertEquals(List.of("agent-one"), provider.getMetadata(REF).allowedAgents());
        // Not "everyone" any more — the check that gates deployments will now say no
        // to every other agent.
        assertFalse(SecretMetadata.grantsAllAgents(provider.getMetadata(REF).allowedAgents()));
    }

    @Test
    @DisplayName("every shape that means 'all agents' is stored as the one documented spelling")
    void everyoneHasOneSpelling() throws Exception {
        // null, empty and a wildcard mixed with real ids all mean unrestricted to
        // VaultGrantChecker. They must not each get their own storage form, or a
        // narrow-looking list would behave as an open one. Passed raw, so the
        // canonicalisation being tested is the provider's and not the test's.
        storeSecret(List.of("agent-one"));
        assertEquals(List.of("*"), provider.updateGrant(REF, null, null).after().allowedAgents());

        provider.updateGrant(REF, List.of("agent-one"), null);
        assertEquals(List.of("*"), provider.updateGrant(REF, List.of(), null).after().allowedAgents());

        provider.updateGrant(REF, List.of("agent-one"), null);
        assertEquals(List.of("*"), provider.updateGrant(REF, List.of("*", "agent-one"), null).after().allowedAgents());
        assertEquals(List.of("*"), provider.getMetadata(REF).allowedAgents());
    }

    // ─── The value is untouched ───

    @Test
    @DisplayName("the value is unchanged by a grant edit — it still resolves to the same plaintext")
    void valueSurvivesGrantEdit() throws Exception {
        storeSecret(List.of("agent-one"));
        assertEquals(PLAINTEXT, provider.resolve(REF));
        String ciphertextBefore = persistence.findSecret(TENANT_ID, KEY_NAME).orElseThrow().getEncryptedValue();
        String ivBefore = persistence.findSecret(TENANT_ID, KEY_NAME).orElseThrow().getIv();
        String checksumBefore = provider.getMetadata(REF).checksum();

        provider.updateGrant(REF, List.of("agent-one", "agent-two"), "a new description too");

        EncryptedSecret after = persistence.findSecret(TENANT_ID, KEY_NAME).orElseThrow();
        assertEquals(ciphertextBefore, after.getEncryptedValue());
        assertEquals(ivBefore, after.getIv());
        assertEquals(checksumBefore, provider.getMetadata(REF).checksum());
        // And it decrypts, which is the assertion that would survive somebody
        // "fixing" the three above by copying stale fields around.
        assertEquals(PLAINTEXT, provider.resolve(REF));
    }

    @Test
    @DisplayName("a grant edit goes through updateSecretGrant only — never through the whole-row write")
    void grantEditNeverWritesTheWholeRow() throws Exception {
        storeSecret(List.of("agent-one"));
        int upsertsBefore = persistence.upsertSecretCalls;

        provider.updateGrant(REF, List.of("agent-one", "agent-two"), null);

        // upsertSecret is the only call that can carry ciphertext. Reaching for it
        // here is how a grant edit would become able to blank a value, so the
        // absence is asserted rather than assumed.
        assertEquals(upsertsBefore, persistence.upsertSecretCalls);
        assertEquals(1, persistence.updateSecretGrantCalls);
    }

    @Test
    @DisplayName("a grant edit does not look like a rotation: createdAt and lastRotatedAt stand still")
    void grantEditIsNotARotation() throws Exception {
        storeSecret(List.of("agent-one"));
        SecretMetadata before = provider.getMetadata(REF);
        assertNotNull(before.createdAt());
        // Freshly stored, never updated: the store path leaves lastRotatedAt null,
        // and a grant edit must not be what finally sets it.
        assertNull(before.lastRotatedAt());

        SecretMetadata after = provider.updateGrant(REF, List.of("agent-one", "agent-two"), null).after();

        assertEquals(before.createdAt(), after.createdAt());
        assertNull(after.lastRotatedAt());
        assertEquals(before.createdAt(), provider.getMetadata(REF).createdAt());
        assertNull(provider.getMetadata(REF).lastRotatedAt());
    }

    @Test
    @DisplayName("a grant edit does not need the DEK — it reads no key and seals nothing")
    void grantEditDoesNotTouchTheDek() throws Exception {
        storeSecret(List.of("agent-one"));
        int dekLookupsBefore = persistence.findDekCalls;

        provider.updateGrant(REF, List.of("agent-one", "agent-two"), null);

        assertEquals(dekLookupsBefore, persistence.findDekCalls);
    }

    // ─── Concurrency ───

    @Test
    @DisplayName("a resolve that read the row before a grant edit does not write the old grant back")
    void concurrentResolveDoesNotRevertAGrantEdit() throws Exception {
        storeSecret(List.of("agent-one"));

        // The grant edit lands after resolve() has read the row and before it records
        // the access. When access was recorded by re-upserting that whole row, the old
        // allowedAgents went straight back over the new ones.
        persistence.afterNextFind = () -> {
            try {
                provider.updateGrant(REF, List.of("agent-one", "agent-two"), null);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        assertEquals(PLAINTEXT, provider.resolve(REF));

        assertEquals(List.of("agent-one", "agent-two"), provider.getMetadata(REF).allowedAgents());
        assertNotNull(provider.getMetadata(REF).lastAccessedAt(), "the access is still recorded");
    }

    // ─── S6: an optional precondition on the grant the editor loaded ───

    @Test
    @DisplayName("a conditional edit whose precondition still holds is applied — order and wildcard spelling do not matter")
    void conditionalEditApplies() throws Exception {
        storeSecret(List.of("agent-one", "agent-two"));

        SecretMetadata after = provider.updateGrant(REF, List.of("agent-one"), null, List.of("agent-two", "agent-one")).after();

        assertEquals(List.of("agent-one"), after.allowedAgents());
        assertEquals(List.of("agent-one"), provider.getMetadata(REF).allowedAgents());

        // [] and ["*"] both mean every agent, so either spelling matches the other.
        provider.updateGrant(REF, List.of("*"), null);
        assertEquals(List.of("agent-two"), provider.updateGrant(REF, List.of("agent-two"), null, List.of()).after().allowedAgents());
    }

    /**
     * S6: two operators editing the same grant from what they each loaded. Without
     * a precondition the later write silently reinstated the agent the earlier one
     * had just removed.
     */
    @Test
    @DisplayName("a conditional edit built on a stale grant is refused with the current grant, and writes nothing")
    void staleConditionalEditIsRefused() throws Exception {
        storeSecret(List.of("agent-one", "agent-two"));
        provider.updateGrant(REF, List.of("agent-one"), null); // the other operator's narrowing

        var conflict = assertThrows(GrantConflictException.class,
                () -> provider.updateGrant(REF, List.of("agent-one", "agent-two", "agent-three"), null, List.of("agent-one", "agent-two")));

        assertEquals(List.of("agent-one"), conflict.getCurrentAllowedAgents());
        assertEquals(List.of("agent-one"), provider.getMetadata(REF).allowedAgents());
    }

    @Test
    @DisplayName("an edit landing between the conditional edit's read and its write is still detected")
    void conditionalEditLosesARaceCleanly() throws Exception {
        storeSecret(List.of("agent-one", "agent-two"));

        persistence.afterNextFind = () -> {
            try {
                provider.updateGrant(REF, List.of("agent-two"), null);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };

        var conflict = assertThrows(GrantConflictException.class,
                () -> provider.updateGrant(REF, List.of("agent-one", "agent-two", "agent-three"), null, List.of("agent-one", "agent-two")));

        assertEquals(List.of("agent-two"), conflict.getCurrentAllowedAgents());
        assertEquals(List.of("agent-two"), provider.getMetadata(REF).allowedAgents(), "the concurrent edit must survive");
    }

    // ─── Absent secrets ───

    @Test
    @DisplayName("a grant edit on an unknown key is not found — and creates nothing")
    void unknownKeyIsNotFound() {
        assertThrows(SecretNotFoundException.class, () -> provider.updateGrant(new SecretReference(TENANT_ID, "no-such-key"), List.of("*"), null));

        // The important half: an upsert would have left a row with a grant and no
        // value, which resolves to a decryption failure at the worst moment.
        assertTrue(persistence.findSecret(TENANT_ID, "no-such-key").isEmpty());
    }

    @Test
    @DisplayName("a grant edit needs a live vault, as every other write does")
    void unavailableVaultRefuses() {
        VaultSecretProvider unavailable = new VaultSecretProvider(Optional.empty(), persistence, mock(VaultSaltManager.class),
                new SimpleMeterRegistry());
        unavailable.initMetrics();

        assertThrows(SecretProviderException.class, () -> unavailable.updateGrant(REF, List.of("*"), null));
    }

    @Test
    @DisplayName("the in-memory persistence really does round-trip a stored secret")
    void selfCheckOfTheDouble() {
        // Guards the tests above from passing because the double never stored
        // anything in the first place.
        assertDoesNotThrow(() -> {
            storeSecret(List.of("agent-one"));
            assertEquals(PLAINTEXT, provider.resolve(REF));
            // Checksum is now a keyed HMAC (finding #2), not a plain SHA-256 — verify it
            // through the provider, which holds the checksum key, and confirm it is the
            // keyed form rather than the brute-forceable digest.
            String checksum = provider.getMetadata(REF).checksum();
            assertTrue(checksum.startsWith("h1:"), checksum);
            assertTrue(provider.matchesChecksum(REF.tenantId(), checksum, PLAINTEXT));
        });
    }

    @Test
    @DisplayName("finding #2: a keyed checksum still verifies after KEK rotation + restart (checksum key survives)")
    void checksumSurvivesKekRotation() throws Exception {
        // Store a secret; its h1: checksum is written with the deployment checksum key,
        // which is itself persisted SEALED under a tenant DEK.
        storeSecret(List.of("*"));
        String checksumBefore = provider.getMetadata(REF).checksum();
        assertTrue(checksumBefore.startsWith("h1:"), checksumBefore);
        assertTrue(provider.matchesChecksum(TENANT_ID, checksumBefore, PLAINTEXT));

        // Rotate the KEK — re-wraps every DEK, including the one the checksum key is
        // sealed under, but does not change any DEK's plaintext.
        String newMasterKey = "rotated-master-key-98765432109876";
        provider.rotateKek(MASTER_KEY, newMasterKey);

        // A fresh provider on the NEW master key (the post-rotation restart), sharing
        // the
        // same persistence, must unseal the SAME checksum key and still verify the
        // pre-rotation checksum. A KEK-derived checksum key would change here and turn
        // a
        // legitimate same-value re-setup into a spurious "value does not match"
        // failure.
        VaultSaltManager saltManager2 = mock(VaultSaltManager.class);
        when(saltManager2.getSalt()).thenReturn(FIXED_SALT);
        when(saltManager2.isUsingLegacySalt()).thenReturn(false);
        VaultSecretProvider provider2 = new VaultSecretProvider(Optional.of(newMasterKey), persistence, saltManager2, new SimpleMeterRegistry());
        provider2.initMetrics();
        provider2.onStartup(mock(StartupEvent.class));

        String checksumAfter = provider2.getMetadata(REF).checksum();
        assertEquals(checksumBefore, checksumAfter, "the stored checksum bytes are unchanged by KEK rotation");
        assertTrue(provider2.matchesChecksum(TENANT_ID, checksumAfter, PLAINTEXT),
                "the same value must still match its checksum after KEK rotation + restart — proving the checksum key is stable");
    }

    // ─── The checksum key is created only when truly absent ───

    private static final String CHECKSUM_KEY_META = "vault-checksum-key";

    /** A second node (or a restart) on the same store. */
    private VaultSecretProvider newProvider(String masterKey) {
        VaultSaltManager saltManager = mock(VaultSaltManager.class);
        when(saltManager.getSalt()).thenReturn(FIXED_SALT);
        when(saltManager.isUsingLegacySalt()).thenReturn(false);
        VaultSecretProvider p = new VaultSecretProvider(Optional.of(masterKey), persistence, saltManager, new SimpleMeterRegistry());
        p.initMetrics();
        p.onStartup(mock(StartupEvent.class));
        return p;
    }

    @Test
    @DisplayName("a failed READ of the checksum key never replaces the stored key, and nothing is cached from the failure")
    void checksumKeyNotReplacedAfterReadFailure() throws Exception {
        storeSecret(List.of("*"));
        String storedKey = persistence.meta.get(CHECKSUM_KEY_META);
        assertNotNull(storedKey);
        String checksum = provider.getMetadata(REF).checksum();

        VaultSecretProvider restarted = newProvider(MASTER_KEY);
        persistence.metaReadFailure = new PersistenceException("transient read failure");
        assertThrows(SecretProviderException.class,
                () -> restarted.store(new SecretReference(TENANT_ID, "other-key"), "other-value", null, List.of("*")));
        assertEquals(storedKey, persistence.meta.get(CHECKSUM_KEY_META),
                "a transient read error must not be taken for 'no key yet' — replacing it strands every h1: checksum");

        persistence.metaReadFailure = null;
        assertTrue(restarted.matchesChecksum(TENANT_ID, checksum, PLAINTEXT),
                "once the store recovers the same node uses the stored key — no fallback key was cached");
    }

    @Test
    @DisplayName("a checksum key that cannot be UNWRAPPED (KEK mismatch) is never replaced")
    void checksumKeyNotReplacedAfterUnwrapFailure() throws Exception {
        storeSecret(List.of("*"));
        String storedKey = persistence.meta.get(CHECKSUM_KEY_META);
        String checksum = provider.getMetadata(REF).checksum();

        VaultSecretProvider wrongKek = newProvider("a-different-master-key-9876543210");
        assertThrows(RuntimeException.class, () -> wrongKek.matchesChecksum(TENANT_ID, checksum, PLAINTEXT));
        assertEquals(storedKey, persistence.meta.get(CHECKSUM_KEY_META),
                "a node on the wrong KEK must not overwrite the key every existing checksum was written with");

        assertTrue(newProvider(MASTER_KEY).matchesChecksum(TENANT_ID, checksum, PLAINTEXT),
                "the original key is intact, so a correctly configured node still verifies");
    }

    @Test
    @DisplayName("a creator that raced another node's first write adopts the winner's key instead of overwriting it")
    void racingCreatorAdoptsTheStoredKey() throws Exception {
        storeSecret(List.of("*"));
        String storedKey = persistence.meta.get(CHECKSUM_KEY_META);
        String checksum = provider.getMetadata(REF).checksum();

        // Node B read "absent" just before node A's key landed.
        persistence.hideMetaOnceFor = CHECKSUM_KEY_META;
        VaultSecretProvider nodeB = newProvider(MASTER_KEY);

        assertTrue(nodeB.matchesChecksum(TENANT_ID, checksum, PLAINTEXT),
                "node B must end on node A's key, or checksums written by A are unverifiable on B");
        assertEquals(storedKey, persistence.meta.get(CHECKSUM_KEY_META), "the create is insert-if-absent, never an overwrite");
    }

    @Test
    @DisplayName("a store without metadata refuses a keyed checksum instead of using a key that dies with the process")
    void metadataLessStoreRefusesKeyedChecksum() {
        persistence.noMetadata = true;

        assertThrows(SecretProviderException.class, () -> storeSecret(List.of("*")),
                "a process-local checksum key would make every h1: checksum unverifiable after a restart");
        assertTrue(provider.matchesChecksum(TENANT_ID, VaultChecksum.legacy(PLAINTEXT), PLAINTEXT),
                "a legacy checksum needs no key, so it still verifies without metadata");
    }

    // ─── KEK rotation: nothing half-committed ───

    /** tenant/generation → the DEK's current wrapped ciphertext. */
    private Map<String, String> dekSnapshot() {
        Map<String, String> snapshot = new LinkedHashMap<>();
        for (EncryptedDek dek : persistence.listAllDeks()) {
            snapshot.put(dek.getTenantId() + "/" + dek.getGeneration(), dek.getEncryptedDek() + "|" + dek.getIv());
        }
        return snapshot;
    }

    @Test
    @DisplayName("KEK rotation to a weak master key is refused in production before anything is written")
    void rotateToWeakMasterKeyRefusedInProduction() throws Exception {
        storeSecret(List.of("*"));
        Map<String, String> before = dekSnapshot();
        VaultSecretProvider production = spy(provider);
        doReturn(LaunchMode.NORMAL).when(production).getLaunchMode();

        assertThrows(SecretProviderException.class, () -> production.rotateKek(MASTER_KEY, "changeme"));

        assertEquals(before, dekSnapshot(), "a refused rotation must leave every DEK on the old KEK");
        assertEquals(PLAINTEXT, newProvider(MASTER_KEY).resolve(REF));
    }

    @Test
    @DisplayName("an unwrappable checksum key aborts KEK rotation before any DEK is re-wrapped")
    void malformedChecksumKeyAbortsRotationBeforeAnyWrite() throws Exception {
        storeSecret(List.of("*"));
        persistence.meta.put(CHECKSUM_KEY_META, "not-a-wrapped-key");
        Map<String, String> before = dekSnapshot();

        assertThrows(SecretProviderException.class, () -> provider.rotateKek(MASTER_KEY, "rotated-master-key-98765432109876"));

        assertEquals(before, dekSnapshot(), "the checksum key is verified in phase 1, so no DEK may have moved to the new KEK");
        // The key grant tags are checked with is the damaged one, so the secret is not
        // handed out unchecked. The refusal names the way back, and it works.
        VaultSecretProvider restarted = newProvider(MASTER_KEY);
        var refused = assertThrows(GrantIntegrityException.class, () -> restarted.resolve(REF));
        assertTrue(refused.getMessage().contains("adopt-master-key"), refused.getMessage());
        assertTrue(restarted.adoptCurrentMasterKey().checksumKeyReset());
        assertEquals(PLAINTEXT, restarted.resolve(REF), "nothing was lost: the value still opens with the configured master key");
    }

    @Test
    @DisplayName("a failed checksum-key write during KEK rotation rolls every DEK back to the old KEK")
    void failedChecksumKeyWriteRollsBackDeks() throws Exception {
        storeSecret(List.of("*"));
        Map<String, String> before = dekSnapshot();
        persistence.metaWriteFailure = new PersistenceException("meta write failed");
        // Only the checksum key's write: the rotation's earlier KEK-check announcement
        // must succeed, or nothing would be re-wrapped for the rollback to undo.
        persistence.metaWriteFailureKey = CHECKSUM_KEY_META;

        assertThrows(SecretProviderException.class, () -> provider.rotateKek(MASTER_KEY, "rotated-master-key-98765432109876"));

        persistence.metaWriteFailure = null;
        assertEquals(before, dekSnapshot(), "DEKs written before the failure must be restored to their old wrapping");
        assertEquals(PLAINTEXT, newProvider(MASTER_KEY).resolve(REF), "the vault still opens with the configured master key");
    }

    @Test
    @DisplayName("an UNCHECKED failure of the checksum-key write also rolls the DEKs back and surfaces as SecretProviderException")
    void uncheckedChecksumKeyWriteFailureRollsBackDeks() throws Exception {
        storeSecret(List.of("*"));
        Map<String, String> before = dekSnapshot();
        // Not a PersistenceException — e.g. a driver/pool error the store does not
        // wrap.
        persistence.metaWriteFailure = new IllegalStateException("connection pool closed");
        persistence.metaWriteFailureKey = CHECKSUM_KEY_META;

        SecretProviderException thrown = assertThrows(SecretProviderException.class,
                () -> provider.rotateKek(MASTER_KEY, "rotated-master-key-98765432109876"));
        assertTrue(thrown.getCause() instanceof IllegalStateException, "the original failure is kept as the cause");

        persistence.metaWriteFailure = null;
        assertEquals(before, dekSnapshot(), "DEKs written before the failure must be restored to their old wrapping");
        assertEquals(PLAINTEXT, newProvider(MASTER_KEY).resolve(REF), "the vault still opens with the configured master key");
    }
}
