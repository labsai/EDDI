/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit;

import ai.labs.eddi.configs.agents.AgentConfigurationCache;
import ai.labs.eddi.configs.agents.AgentSigningService;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.SigningTestSupport;
import ai.labs.eddi.configs.agents.crypto.AgentPublicKey;
import ai.labs.eddi.configs.agents.crypto.SignatureAlgorithm;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.AgentIdentity;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.SecurityConfig;
import ai.labs.eddi.engine.audit.AuditAgentSigner.Verdict;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.model.SecretReference;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.security.KeyPair;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What {@link AuditAgentSigner#verify} makes of a key's <em>standing</em> once
 * a signature has verified: its algorithm, whether the agent has superseded it,
 * and whether it meets the minimum signature algorithm in force — each read
 * from the agent's newest version, never from the version the entry names. Real
 * keys over an in-memory vault.
 */
class AuditAgentSignerKeyStandingTest {

    private static final String TENANT = "default";
    private static final String AGENT = "aabbccddee1122334455bb01";
    private static final String HMAC = "v5:key-id:0123456789abcdef";

    private ISecretProvider vault;
    private AgentSigningService signingService;
    private IAgentStore agentStore;
    private AuditAgentSigner signer;

    @BeforeEach
    void setUp() throws Exception {
        vault = SigningTestSupport.inMemoryVault();
        signingService = SigningTestSupport.signingService(vault, new SimpleMeterRegistry());
        agentStore = mock(IAgentStore.class);
        signer = signerOver(signingService);
    }

    private AuditAgentSigner signerOver(AgentSigningService service) {
        return new AuditAgentSigner(service, new AgentConfigurationCache(agentStore), agentStore);
    }

    private AgentSigningService withDeploymentMinimum(String minimum) {
        return SigningTestSupport.signingService(vault, new SimpleMeterRegistry(), minimum, Duration.ofMinutes(2));
    }

    private void newestVersion(int version) throws Exception {
        when(agentStore.getNewestVersionIncludingDeleted(AGENT)).thenReturn(version);
    }

    private void agentVersion(int version, AgentConfiguration config) throws Exception {
        when(agentStore.read(AGENT, version)).thenReturn(config);
        when(agentStore.readIncludingDeleted(AGENT, version)).thenReturn(config);
    }

    private static AgentConfiguration signing(String minimum, AgentPublicKey... keys) {
        var config = new AgentConfiguration();
        var security = new SecurityConfig();
        security.setSignInterAgentMessages(true);
        security.setMinimumSignatureAlgorithm(minimum);
        config.setSecurity(security);
        var identity = new AgentIdentity();
        identity.setKeys(new ArrayList<>(List.of(keys)));
        config.setIdentity(identity);
        return config;
    }

    private AgentPublicKey generate(int version, SignatureAlgorithm algorithm) throws Exception {
        var generated = signingService.generateKey(TENANT, AGENT, version, algorithm);
        return new AgentPublicKey(generated.version(), generated.publicKeyB64(), 0, 0, false, algorithm.id(), null);
    }

    private static AuditEntry entry(int agentVersion) {
        return new AuditEntry("entry-1", "conv-1", AGENT, agentVersion, "user-1", "production", 0, "task", "llm", 0, 10L,
                Map.of("input", "hi"), Map.of("output", "hello"), null, null, List.of(), 0.0, Instant.EPOCH, HMAC, null, 0L);
    }

    @Nested
    @DisplayName("Algorithms")
    class Algorithms {

        @ParameterizedTest
        @EnumSource(SignatureAlgorithm.class)
        @DisplayName("an entry signed with a key of the algorithm is stored as v<n>: and verifies")
        void signAndVerify(SignatureAlgorithm algorithm) throws Exception {
            agentVersion(1, signing(null, generate(1, algorithm)));
            newestVersion(1);

            AuditEntry signed = signer.sign(TENANT, entry(1));

            assertNotNull(signed.agentSignature());
            assertTrue(signed.agentSignature().startsWith("v1:"), signed.agentSignature());
            assertEquals(Verdict.VALID, signer.verify(signed));
            assertEquals(Verdict.INVALID, signer.verify(signed.withAgentSignature(signed.agentSignature().replace("v1:", "v1:AAAA"))));
        }

        @Test
        @DisplayName("an entry signed with ML-DSA still verifies after the agent rotated to another key")
        void verifiesAfterRotation() throws Exception {
            AgentPublicKey of65 = generate(1, SignatureAlgorithm.ML_DSA_65);
            agentVersion(1, signing(null, of65));
            AuditEntry signed = signer.sign(TENANT, entry(1));
            agentVersion(2, signing(null, of65, generate(2, SignatureAlgorithm.ML_DSA_87)));
            newestVersion(2);

            assertEquals(Verdict.VALID, signer.verify(signed));
        }

        /**
         * The legacy unversioned key is Ed25519 by definition: the ledger could not
         * have signed as v0 with anything else.
         */
        @Test
        @DisplayName("a v0 signature under a non-Ed25519 key declared as the legacy key is a finding")
        void theLegacyKeyIsAlwaysEd25519() throws Exception {
            KeyPair mlDsa = SignatureAlgorithm.ML_DSA_65.generateKeyPair();
            vault.storeIfAbsent(new SecretReference(TENANT, SecretReference.AGENT_SIGNING_KEY_PREFIX + AGENT),
                    Base64.getEncoder().encodeToString(mlDsa.getPrivate().getEncoded()), "planted", List.of(AGENT));
            var planted = signing(null);
            planted.getIdentity().setPublicKey(Base64.getEncoder().encodeToString(mlDsa.getPublic().getEncoded()));
            agentVersion(1, planted);
            newestVersion(1);
            String genuineUnderThePlantedKey = signingService.sign(TENANT, AGENT, 0, AuditAgentSigner.SIGNED_PREFIX + HMAC);
            assertTrue(signingService.verify(planted.getIdentity().getPublicKey(), AuditAgentSigner.SIGNED_PREFIX + HMAC,
                    genuineUnderThePlantedKey), "the signature itself is good: only the key's algorithm is wrong");

            assertEquals(Verdict.INVALID, signer.verify(entry(1).withAgentSignature("v0:" + genuineUnderThePlantedKey)));
            // And in the plain form 6.7.0 wrote, over the bare HMAC: nothing declares
            // the Ed25519 key that would have made it.
            assertEquals(Verdict.KEY_UNAVAILABLE, signer.verify(entry(1).withAgentSignature(signingService.sign(TENANT, AGENT, 0, HMAC))));
        }
    }

    @Nested
    @DisplayName("A superseded key")
    class Superseded {

        private AgentPublicKey ed;
        private AgentPublicKey mlDsa;
        private AuditEntry signedWithOldKey;

        /** Version 1 signs with v1; version 2 rotates to v2. */
        @BeforeEach
        void rotate() throws Exception {
            ed = generate(1, SignatureAlgorithm.ED25519);
            agentVersion(1, signing(null, ed));
            signedWithOldKey = signer.sign(TENANT, entry(1));
            mlDsa = generate(2, SignatureAlgorithm.ML_DSA_65);
            agentVersion(2, signing(null, ed, mlDsa));
            newestVersion(2);
        }

        @Test
        @DisplayName("is reported as a legacy key: not valid, not revoked, not a finding")
        void reportedAsLegacy() throws Exception {
            assertEquals(Verdict.VALID, signer.verify(signedWithOldKey), "a rotation alone changes nothing");

            agentVersion(3, signing(null, ed.supersede(1_000L), mlDsa));
            newestVersion(3);

            assertEquals(Verdict.KEY_LEGACY, signer.verify(signedWithOldKey));
        }

        /**
         * The entry names agent version 1, which is a stored document that still
         * declares the key as current. Asking it would never see the supersession.
         */
        @Test
        @DisplayName("is read from the agent's newest version, not from the version the entry names")
        void readFromTheNewestVersion() throws Exception {
            agentVersion(3, signing(null, ed.supersede(1_000L), mlDsa));
            // Version 3 exists but is not named as the newest: nothing says superseded.
            assertEquals(Verdict.VALID, signer.verify(signedWithOldKey));

            newestVersion(3);
            assertEquals(Verdict.KEY_LEGACY, signer.verify(signedWithOldKey));
        }

        @Test
        @DisplayName("an entry the newer key signed stays valid")
        void theNewKeyIsUntouched() throws Exception {
            AuditEntry signedWithNewKey = signer.sign(TENANT, entry(2));
            agentVersion(3, signing(null, ed.supersede(1_000L), mlDsa));
            newestVersion(3);

            assertEquals(Verdict.VALID, signer.verify(signedWithNewKey));
        }

        @Test
        @DisplayName("a signature that does not verify stays a finding, and a revoked key stays revoked")
        void invalidAndRevokedOutrankLegacy() throws Exception {
            agentVersion(3, signing(null, ed.supersede(1_000L), mlDsa));
            newestVersion(3);
            String stored = signedWithOldKey.agentSignature();
            String tampered = stored.substring(0, stored.length() - 4) + (stored.endsWith("AA==") ? "BB==" : "AA==");
            assertEquals(Verdict.INVALID, signer.verify(signedWithOldKey.withAgentSignature(tampered)));

            agentVersion(4, signing(null, ed.supersede(1_000L).revoke(), mlDsa));
            newestVersion(4);
            assertEquals(Verdict.KEY_REVOKED, signer.verify(signedWithOldKey), "superseding never softens a revocation");
        }

        /**
         * The vault delete is deferred while a deployed version signs with the key, so
         * that version keeps signing: its entries are old evidence, not missing ones.
         */
        @Test
        @DisplayName("a version still deployed keeps signing with it, and those entries verify as legacy")
        void aDeployedVersionKeepsSigningUntilTheKeyIsDeleted() throws Exception {
            agentVersion(3, signing(null, ed.supersede(1_000L), mlDsa));
            newestVersion(3);

            AuditEntry signedAfterSupersession = signer.sign(TENANT, entry(1));

            assertNotNull(signedAfterSupersession.agentSignature());
            assertEquals(Verdict.KEY_LEGACY, signer.verify(signedAfterSupersession));

            // Once the private half is gone, the version signs nothing.
            signingService.discardKey(TENANT, AGENT, 1);
            AuditEntry unsigned = signer.sign(TENANT, entry(1));
            assertNull(unsigned.agentSignature());
            // Still a missing signature (the ledger reports it as one). The verdict only
            // adds that the key is a legacy one, the one state in which a redaction
            // marker may say a verified signature was dropped.
            assertEquals(Verdict.MISSING_UNDER_LEGACY_KEY, signer.verify(unsigned));
        }

        @Test
        @DisplayName("the legacy key v0 is superseded through identity.publicKeySupersededAtMs, in both stored forms")
        void theLegacyKeyCanBeSuperseded() throws Exception {
            KeyPair legacy = SignatureAlgorithm.ED25519.generateKeyPair();
            vault.storeIfAbsent(new SecretReference(TENANT, SecretReference.AGENT_SIGNING_KEY_PREFIX + AGENT),
                    Base64.getEncoder().encodeToString(legacy.getPrivate().getEncoded()), "legacy", List.of(AGENT));
            String legacyPublicKey = Base64.getEncoder().encodeToString(legacy.getPublic().getEncoded());
            var legacyOnly = signing(null);
            legacyOnly.getIdentity().setPublicKey(legacyPublicKey);
            agentVersion(5, legacyOnly);
            AuditEntry versionedForm = signer.sign(TENANT, entry(5));
            assertTrue(versionedForm.agentSignature().startsWith("v0:"), versionedForm.agentSignature());
            AuditEntry plainForm = entry(5).withAgentSignature(signingService.sign(TENANT, AGENT, 0, HMAC));
            newestVersion(5);
            assertEquals(Verdict.VALID, signer.verify(versionedForm));
            assertEquals(Verdict.VALID, signer.verify(plainForm));

            var migrated = signing(null, mlDsa);
            migrated.getIdentity().setPublicKey(legacyPublicKey);
            migrated.getIdentity().setPublicKeySupersededAtMs(1_000L);
            agentVersion(6, migrated);
            newestVersion(6);

            assertEquals(Verdict.KEY_LEGACY, signer.verify(versionedForm));
            assertEquals(Verdict.KEY_LEGACY, signer.verify(plainForm));
        }
    }

    @Nested
    @DisplayName("The minimum signature algorithm")
    class Minimum {

        private AgentPublicKey ed;
        private AuditEntry signedWithEd25519;

        @BeforeEach
        void signWithEd25519() throws Exception {
            ed = generate(1, SignatureAlgorithm.ED25519);
            agentVersion(1, signing(null, ed));
            newestVersion(1);
            signedWithEd25519 = signer.sign(TENANT, entry(1));
        }

        @Test
        @DisplayName("an Ed25519 signature is legacy, not invalid, once the agent's newest version sets a stronger minimum")
        void theAgentsMinimumMakesAWeakerKeyLegacy() throws Exception {
            assertEquals(Verdict.VALID, signer.verify(signedWithEd25519));

            agentVersion(2, signing("ML-DSA-65", ed));
            newestVersion(2);

            assertEquals(Verdict.KEY_LEGACY, signer.verify(signedWithEd25519));
        }

        /**
         * An audit row carries an {@code agentVersion} chosen by whoever wrote it. If
         * the minimum were read from that version, a forger with only Ed25519 would
         * name a version from before the minimum was raised.
         */
        @Test
        @DisplayName("the minimum is read from the agent's newest version, never from the version the entry names")
        void theMinimumIsReadFromTheNewestVersion() throws Exception {
            // The entry's own version declares a strict minimum; the newest declares none.
            AgentPublicKey other = generate(2, SignatureAlgorithm.ED25519);
            agentVersion(3, signing("ML-DSA-87", ed, other));
            AuditEntry byVersion3 = signer.sign(TENANT, entry(3));
            agentVersion(4, signing(null, ed, other));
            newestVersion(4);
            assertEquals(Verdict.VALID, signer.verify(byVersion3), "what version 3 said about the minimum no longer counts");

            // The reverse: the entry's version declares none, the newest a strict one.
            agentVersion(5, signing("ML-DSA-87", ed, other));
            newestVersion(5);
            assertEquals(Verdict.KEY_LEGACY, signer.verify(signedWithEd25519));
        }

        /**
         * The deployment's setting changes without any new agent version, so it must be
         * checked even when the entry's version is the agent's newest one.
         */
        @Test
        @DisplayName("the deployment's minimum applies even when the entry's version is the newest")
        void theDeploymentsMinimumAppliesWithoutANewerVersion() throws Exception {
            AuditAgentSigner strict = signerOver(withDeploymentMinimum("ML-DSA-65"));

            assertEquals(Verdict.VALID, signer.verify(signedWithEd25519));
            assertEquals(Verdict.KEY_LEGACY, strict.verify(signedWithEd25519));
        }

        @Test
        @DisplayName("ML-DSA-65 meets a minimum of ML-DSA-65 and is legacy under one of ML-DSA-87")
        void strengthOrder() throws Exception {
            AgentPublicKey of65 = generate(2, SignatureAlgorithm.ML_DSA_65);
            agentVersion(2, signing("ML-DSA-65", ed, of65));
            newestVersion(2);
            AuditEntry by65 = signer.sign(TENANT, entry(2));
            assertEquals(Verdict.VALID, signer.verify(by65));

            agentVersion(3, signing("ML-DSA-87", ed, of65));
            newestVersion(3);
            assertEquals(Verdict.KEY_LEGACY, signer.verify(by65));
        }

        @Test
        @DisplayName("an Ed25519 key that declares itself ML-DSA-87 is still an Ed25519 key")
        void aDeclaredAlgorithmIsNotBelieved() throws Exception {
            var lying = new AgentPublicKey(1, ed.publicKeyB64(), 0, 0, false, "ML-DSA-87", null);
            agentVersion(2, signing("ML-DSA-65", lying));
            newestVersion(2);

            assertEquals(Verdict.KEY_LEGACY, signer.verify(signedWithEd25519));
        }

        @Test
        @DisplayName("a stored minimum that names no algorithm counts as the strictest, not as none")
        void anUnreadableMinimumFailsClosed() throws Exception {
            agentVersion(2, signing("no-such-algorithm", ed));
            newestVersion(2);

            assertEquals(Verdict.KEY_LEGACY, signer.verify(signedWithEd25519));
        }

        @Test
        @DisplayName("a signature that does not verify stays a finding under a raised minimum")
        void invalidOutranksLegacy() throws Exception {
            agentVersion(2, signing("ML-DSA-65", ed));
            newestVersion(2);
            String genuineOverAnotherHmac = signingService.sign(TENANT, AGENT, 1, AuditAgentSigner.SIGNED_PREFIX + "another-hmac");

            assertEquals(Verdict.INVALID, signer.verify(signedWithEd25519.withAgentSignature("v1:" + genuineOverAnotherHmac)));
        }
    }
}
