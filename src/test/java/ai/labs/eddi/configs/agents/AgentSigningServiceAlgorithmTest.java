/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.agents;

import ai.labs.eddi.configs.agents.AgentSigningService.SigningKeyStatus;
import ai.labs.eddi.configs.agents.crypto.SignatureAlgorithm;
import ai.labs.eddi.configs.agents.crypto.SignedEnvelope;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.model.SecretReference;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AgentSigningService} across the three key algorithms, and the
 * deployment-wide signing policy it holds. Real keys over an in-memory vault.
 */
class AgentSigningServiceAlgorithmTest {

    private static final String TENANT = "default";
    private static final String AGENT = "aabbccddee11223344556601";

    private ISecretProvider vault;
    private AgentSigningService service;

    @BeforeEach
    void setUp() throws Exception {
        vault = SigningTestSupport.inMemoryVault();
        service = SigningTestSupport.signingService(vault, new SimpleMeterRegistry());
    }

    private AgentSigningService withPolicy(String minimum, Duration grace) {
        var configured = new AgentSigningService(vault, new SimpleMeterRegistry(), minimum, grace);
        configured.initMetrics();
        return configured;
    }

    private static AgentConfiguration agentWithMinimum(String minimum) {
        var config = new AgentConfiguration();
        var security = new AgentConfiguration.SecurityConfig();
        security.setMinimumSignatureAlgorithm(minimum);
        config.setSecurity(security);
        return config;
    }

    @Nested
    @DisplayName("Keys of each algorithm")
    class Algorithms {

        @ParameterizedTest
        @EnumSource(SignatureAlgorithm.class)
        @DisplayName("a generated key signs, verifies, and is usable; its algorithm is read from the public key")
        void generateSignVerify(SignatureAlgorithm algorithm) throws Exception {
            var generated = service.generateKey(TENANT, AGENT, 1, algorithm);

            assertSame(algorithm, service.algorithmOf(generated.publicKeyB64()));
            String signature = service.sign(TENANT, AGENT, 1, "payload");
            assertTrue(service.verify(generated.publicKeyB64(), "payload", signature));
            assertFalse(service.verify(generated.publicKeyB64(), "another payload", signature));
            assertEquals(SigningKeyStatus.USABLE, service.checkSigningKey(TENANT, AGENT, 1, generated.publicKeyB64()));
            assertTrue(service.verify(generated.publicKeyB64(), "payload", service.signIfKeyPresent(TENANT, AGENT, 1, "payload")));
        }

        @ParameterizedTest
        @EnumSource(SignatureAlgorithm.class)
        @DisplayName("an envelope signed with a key of the algorithm verifies under that key")
        void envelopeRoundTrip(SignatureAlgorithm algorithm) throws Exception {
            var generated = service.generateKey(TENANT, AGENT, 1, algorithm);
            SignedEnvelope signed = service.signEnvelope(TENANT, AGENT, SignedEnvelope.forSigning(AGENT, "group", Map.of("content", "hi")), 1);

            assertTrue(service.verifyEnvelope(signed, generated.publicKeyB64()));
            assertEquals(1, signed.keyVersion());
        }

        @Test
        @DisplayName("the signature sizes are the algorithms' own: 64, 3309 and 4627 bytes")
        void signatureSizes() throws Exception {
            service.generateKey(TENANT, AGENT, 1, SignatureAlgorithm.ED25519);
            service.generateKey(TENANT, AGENT, 2, SignatureAlgorithm.ML_DSA_65);
            service.generateKey(TENANT, AGENT, 3, SignatureAlgorithm.ML_DSA_87);

            assertEquals(64, Base64.getDecoder().decode(service.sign(TENANT, AGENT, 1, "p")).length);
            assertEquals(3309, Base64.getDecoder().decode(service.sign(TENANT, AGENT, 2, "p")).length);
            assertEquals(4627, Base64.getDecoder().decode(service.sign(TENANT, AGENT, 3, "p")).length);
        }

        @Test
        @DisplayName("the default algorithm of a generated key is ML-DSA-65")
        void defaultIsMlDsa65() throws Exception {
            var generated = service.generateKey(TENANT, AGENT, 1);

            assertSame(SignatureAlgorithm.ML_DSA_65, service.algorithmOf(generated.publicKeyB64()));
            assertFalse(AgentSigningService.isEd25519PublicKey(generated.publicKeyB64()));
        }

        @Test
        @DisplayName("a signature never verifies under a key of another algorithm or parameter set")
        void aSignatureVerifiesOnlyUnderItsOwnKey() throws Exception {
            var ed = service.generateKey(TENANT, AGENT, 1, SignatureAlgorithm.ED25519);
            var of65 = service.generateKey(TENANT, AGENT, 2, SignatureAlgorithm.ML_DSA_65);
            var of87 = service.generateKey(TENANT, AGENT, 3, SignatureAlgorithm.ML_DSA_87);
            String by65 = service.sign(TENANT, AGENT, 2, "payload");

            assertTrue(service.verify(of65.publicKeyB64(), "payload", by65));
            assertFalse(service.verify(ed.publicKeyB64(), "payload", by65));
            assertFalse(service.verify(of87.publicKeyB64(), "payload", by65));
            assertFalse(service.verify(of65.publicKeyB64(), "payload", service.sign(TENANT, AGENT, 1, "payload")));
        }

        @Test
        @DisplayName("a public key of no supported algorithm verifies nothing and is an invalid public key")
        void unsupportedPublicKey() throws Exception {
            service.generateKey(TENANT, AGENT, 1, SignatureAlgorithm.ML_DSA_65);
            String signature = service.sign(TENANT, AGENT, 1, "payload");

            assertFalse(service.verify("base64key==", "payload", signature));
            assertNull(service.algorithmOf("base64key=="));
            assertNull(service.algorithmOf(null));
            assertEquals(SigningKeyStatus.INVALID_PUBLIC_KEY, service.checkSigningKey(TENANT, AGENT, 1, "base64key=="));
        }

        /**
         * The probe signature alone would also say "mismatch", through a JCA exception;
         * this is the explicit case of two halves that are not one pair.
         */
        @Test
        @DisplayName("a vault key of another algorithm than the declared public key is a mismatch")
        void aVaultKeyOfAnotherAlgorithmIsAMismatch() throws Exception {
            service.generateKey(TENANT, AGENT, 1, SignatureAlgorithm.ED25519);
            String mlDsaPublicKey = service.generateKey(TENANT, "another-agent", 1, SignatureAlgorithm.ML_DSA_65).publicKeyB64();
            String sameAlgorithmOtherKey = service.generateKey(TENANT, "another-agent", 2, SignatureAlgorithm.ED25519).publicKeyB64();

            assertEquals(SigningKeyStatus.MISMATCH, service.checkSigningKey(TENANT, AGENT, 1, mlDsaPublicKey));
            assertEquals(SigningKeyStatus.MISMATCH, service.checkSigningKey(TENANT, AGENT, 1, sameAlgorithmOtherKey));
        }

        @Test
        @DisplayName("a vault entry that is a key of no supported algorithm is unreadable, and signs nothing")
        void anUnsupportedVaultKeyIsUnreadable() throws Exception {
            String publicKey = service.generateKey(TENANT, "another-agent", 1, SignatureAlgorithm.ML_DSA_65).publicKeyB64();
            var of44 = KeyPairGenerator.getInstance("ML-DSA-44").generateKeyPair();
            vault.storeIfAbsent(new SecretReference(TENANT, SecretReference.AGENT_SIGNING_KEY_PREFIX + AGENT + ":v1"),
                    Base64.getEncoder().encodeToString(of44.getPrivate().getEncoded()), "planted", List.of(AGENT));

            assertEquals(SigningKeyStatus.UNREADABLE, service.checkSigningKey(TENANT, AGENT, 1, publicKey));
            assertThrows(AgentSigningService.AgentSigningException.class, () -> service.sign(TENANT, AGENT, 1, "payload"));
        }

        @Test
        @DisplayName("a null algorithm is refused rather than defaulted")
        void aNullAlgorithmIsRefused() {
            assertThrows(IllegalArgumentException.class, () -> service.generateKey(TENANT, AGENT, 1, null));
        }
    }

    @Nested
    @DisplayName("Deployment policy")
    class Policy {

        @Test
        @DisplayName("by default there is no minimum algorithm and the grace is two minutes")
        void defaults() {
            assertNull(service.minimumAlgorithm());
            assertEquals(120_000L, service.retiredKeyGraceMs());
            assertNull(service.effectiveFloor(new AgentConfiguration()));
            assertNull(service.effectiveFloor(null));
        }

        @ParameterizedTest
        @ValueSource(strings = {"none", "NONE", "", "  "})
        @DisplayName("'none' or an empty value sets no deployment minimum")
        void noMinimum(String configured) {
            assertNull(withPolicy(configured, Duration.ofMinutes(2)).minimumAlgorithm());
        }

        @Test
        @DisplayName("a configured minimum is read without regard to case")
        void configuredMinimum() {
            assertSame(SignatureAlgorithm.ML_DSA_65, withPolicy("ml-dsa-65", Duration.ZERO).minimumAlgorithm());
            assertEquals(0L, withPolicy("ML-DSA-87", Duration.ZERO).retiredKeyGraceMs());
        }

        /**
         * Fail closed: a typo that read as "no minimum" would silently switch the floor
         * off for the whole deployment.
         */
        @ParameterizedTest
        @ValueSource(strings = {"ML-DSA", "ML-DSA-44", "mldsa65", "Ed448", "true"})
        @DisplayName("a minimum that names no algorithm fails construction rather than meaning none")
        void anUnknownMinimumFailsStartup(String configured) {
            var e = assertThrows(IllegalArgumentException.class, () -> withPolicy(configured, Duration.ofMinutes(2)));
            assertTrue(e.getMessage().contains("eddi.agents.signing.minimum-algorithm"), e.getMessage());
        }

        @Test
        @DisplayName("a negative grace fails construction")
        void aNegativeGraceFailsStartup() {
            assertThrows(IllegalArgumentException.class, () -> withPolicy("none", Duration.ofSeconds(-1)));
        }

        @Test
        @DisplayName("the floor in force is the stricter of the deployment's and the agent's")
        void effectiveFloorIsTheStricter() {
            var deployment65 = withPolicy("ML-DSA-65", Duration.ZERO);

            assertSame(SignatureAlgorithm.ML_DSA_65, deployment65.effectiveFloor(new AgentConfiguration()));
            assertSame(SignatureAlgorithm.ML_DSA_65, deployment65.effectiveFloor(agentWithMinimum("Ed25519")),
                    "an agent cannot go below the deployment");
            assertSame(SignatureAlgorithm.ML_DSA_87, deployment65.effectiveFloor(agentWithMinimum("ML-DSA-87")));
            assertSame(SignatureAlgorithm.ML_DSA_87, service.effectiveFloor(agentWithMinimum("ML-DSA-87")));
            assertSame(SignatureAlgorithm.ED25519, service.effectiveFloor(agentWithMinimum("Ed25519")));
        }

        /**
         * Fail closed: such a value cannot be saved through the API, so it is damage or
         * a hand edit of the stored document — and "no floor" is what an attacker
         * editing it would want it to mean.
         */
        @ParameterizedTest
        @ValueSource(strings = {"ML-DSA", "none", "garbage", "ML-DSA-44"})
        @DisplayName("a stored agent minimum that names no algorithm counts as the strictest, never as none")
        void anUnreadableAgentMinimumIsTheStrictest(String stored) {
            assertSame(SignatureAlgorithm.ML_DSA_87, service.effectiveFloor(agentWithMinimum(stored)));
            assertSame(SignatureAlgorithm.ML_DSA_87, AgentSigningService.declaredFloor(agentWithMinimum(stored)));
        }

        @Test
        @DisplayName("a blank agent minimum is no minimum")
        void aBlankAgentMinimumIsNone() {
            assertNull(AgentSigningService.declaredFloor(agentWithMinimum(" ")));
            assertNull(AgentSigningService.declaredFloor(agentWithMinimum(null)));
            assertNull(AgentSigningService.declaredFloor(null));
        }

        @Test
        @DisplayName("a key meets a floor by its own algorithm; an unreadable key meets no floor, and any key meets none")
        void meetsFloor() throws Exception {
            String ed = service.generateKey(TENANT, AGENT, 1, SignatureAlgorithm.ED25519).publicKeyB64();
            String of65 = service.generateKey(TENANT, AGENT, 2, SignatureAlgorithm.ML_DSA_65).publicKeyB64();

            assertTrue(service.meetsFloor(ed, null));
            assertTrue(service.meetsFloor("base64key==", null));
            assertTrue(service.meetsFloor(ed, SignatureAlgorithm.ED25519));
            assertFalse(service.meetsFloor(ed, SignatureAlgorithm.ML_DSA_65));
            assertTrue(service.meetsFloor(of65, SignatureAlgorithm.ML_DSA_65));
            assertFalse(service.meetsFloor(of65, SignatureAlgorithm.ML_DSA_87));
            assertFalse(service.meetsFloor("base64key==", SignatureAlgorithm.ED25519));
            assertFalse(service.meetsFloor(null, SignatureAlgorithm.ED25519));
            assertNotNull(service.algorithmOf(of65));
        }
    }
}
