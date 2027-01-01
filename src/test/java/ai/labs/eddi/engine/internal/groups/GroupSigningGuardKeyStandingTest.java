/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.configs.agents.AgentSigningService;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.SigningTestSupport;
import ai.labs.eddi.configs.agents.crypto.AgentPublicKey;
import ai.labs.eddi.configs.agents.crypto.SignatureAlgorithm;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.AgentIdentity;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.SecurityConfig;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntry;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntryType;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.internal.groups.GroupSigningGuard.Verdict;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What {@link GroupSigningGuard} makes of a key's <em>standing</em>: its
 * algorithm, whether its agent has superseded it, and whether it meets the
 * minimum signature algorithm in force. Real keys of all three algorithms over
 * an in-memory vault; the agent store holds each agent's versions, and
 * {@code getCurrentResourceId} names the newest, as in production.
 */
class GroupSigningGuardKeyStandingTest {

    private static final String TENANT = "default";
    private static final String SPEAKER = "aabbccddee1122334455aa01";
    private static final String READER = "aabbccddee1122334455aa02";
    private static final long GRACE_MS = Duration.ofMinutes(2).toMillis();

    private ISecretProvider vault;
    private AgentSigningService signing;
    private IAgentStore agentStore;
    private final Map<String, List<AgentConfiguration>> versions = new HashMap<>();
    /** The verifier's clock, movable. */
    private final AtomicLong now = new AtomicLong(System.currentTimeMillis());

    @BeforeEach
    void setUp() throws Exception {
        vault = SigningTestSupport.inMemoryVault();
        signing = SigningTestSupport.signingService(vault, new SimpleMeterRegistry());
        agentStore = mock(IAgentStore.class);
        when(agentStore.getCurrentResourceId(anyString())).thenAnswer(invocation -> {
            String id = invocation.getArgument(0);
            List<AgentConfiguration> stored = versions.get(id);
            return stored == null ? null : resourceId(id, stored.size());
        });
        when(agentStore.read(anyString(), anyInt())).thenAnswer(invocation -> {
            List<AgentConfiguration> stored = versions.get(invocation.<String>getArgument(0));
            int version = invocation.getArgument(1);
            if (stored == null || version < 1 || version > stored.size()) {
                throw new IResourceStore.ResourceNotFoundException("no such version");
            }
            return stored.get(version - 1);
        });
        // The reader requires peer verification and does not sign.
        var reader = new AgentConfiguration();
        var security = new SecurityConfig();
        security.setRequirePeerVerification(true);
        reader.setSecurity(security);
        publish(READER, reader);
    }

    private static IResourceStore.IResourceId resourceId(String id, int version) {
        return new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return id;
            }

            @Override
            public Integer getVersion() {
                return version;
            }
        };
    }

    /** Stores {@code config} as the agent's next, and now current, version. */
    private void publish(String agentId, AgentConfiguration config) {
        versions.computeIfAbsent(agentId, id -> new ArrayList<>()).add(config);
    }

    private static AgentConfiguration signingAgent(String minimum, AgentPublicKey... keys) {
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
        var generated = signing.generateKey(TENANT, SPEAKER, version, algorithm);
        return new AgentPublicKey(generated.version(), generated.publicKeyB64(), 0, 0, false, algorithm.id(), null);
    }

    private GroupSigningGuard guard(AgentSigningService service) {
        var guard = new GroupSigningGuard(agentStore, service, TENANT);
        guard.clock = now::get;
        return guard;
    }

    private GroupSigningGuard guard() {
        return guard(signing);
    }

    private static GroupConversation conversation() {
        var gc = new GroupConversation();
        gc.setId("9f8e7d6c5b4a39281706f5e4");
        gc.setGroupId("0a1b2c3d4e5f60718293a4b5");
        gc.setRound(1);
        return gc;
    }

    private static TranscriptEntry entry(String content) {
        return new TranscriptEntry(SPEAKER, "Speaker", content, 0, "opinion", TranscriptEntryType.OPINION, Instant.now(), null, null);
    }

    private TranscriptEntry signed(GroupConversation gc, String content) {
        TranscriptEntry signed = guard().sign(gc, entry(content));
        assertNotNull(signed.signature(), "the speaker signs");
        return signed;
    }

    private Verdict verdict(GroupSigningGuard guard, GroupConversation gc, TranscriptEntry entry) {
        return guard.verify(gc, List.of(entry), READER).get(0);
    }

    private Verdict verdict(GroupConversation gc, TranscriptEntry entry) {
        return verdict(guard(), gc, entry);
    }

    private AgentSigningService withDeploymentMinimum(String minimum) {
        return SigningTestSupport.signingService(vault, new SimpleMeterRegistry(), minimum, Duration.ofMillis(GRACE_MS));
    }

    @Nested
    @DisplayName("Algorithms")
    class Algorithms {

        @ParameterizedTest
        @EnumSource(SignatureAlgorithm.class)
        @DisplayName("an entry signed with a key of the algorithm verifies, and an edited one does not")
        void signedEntriesVerify(SignatureAlgorithm algorithm) throws Exception {
            publish(SPEAKER, signingAgent(null, generate(1, algorithm)));
            var gc = conversation();

            TranscriptEntry signed = signed(gc, "what I said");

            assertEquals(1, signed.signatureKeyVersion());
            assertEquals(Verdict.VERIFIED, verdict(gc, signed));
            var edited = new TranscriptEntry(SPEAKER, signed.speakerDisplayName(), "what I never said", signed.phaseIndex(), signed.phaseName(),
                    signed.type(), signed.timestamp(), null, null, signed.signature(), signed.signatureNonce(),
                    signed.signatureTimestampMs(), signed.signatureKeyVersion(), signed.signatureRound());
            assertEquals(Verdict.BAD_SIGNATURE, verdict(gc, edited));
        }

        @Test
        @DisplayName("an agent that rotated from Ed25519 to ML-DSA signs with the new key, and both entries verify")
        void rotationAcrossAlgorithms() throws Exception {
            AgentPublicKey ed = generate(1, SignatureAlgorithm.ED25519);
            publish(SPEAKER, signingAgent(null, ed));
            var gc = conversation();
            TranscriptEntry before = signed(gc, "signed with Ed25519");

            publish(SPEAKER, signingAgent(null, ed, generate(2, SignatureAlgorithm.ML_DSA_65)));
            TranscriptEntry after = signed(gc, "signed with ML-DSA-65");

            assertEquals(2, after.signatureKeyVersion());
            assertEquals(List.of(Verdict.VERIFIED, Verdict.VERIFIED), guard().verify(gc, List.of(before, after), READER));
        }

        /**
         * The legacy unversioned key is Ed25519 by definition. A store writer who
         * plants another key as {@code identity.publicKey} has not made it the legacy
         * key.
         */
        @Test
        @DisplayName("an entry naming key v0 is not checked against a non-Ed25519 key planted as the legacy key")
        void theLegacyKeyIsAlwaysEd25519() throws Exception {
            AgentPublicKey mlDsa = generate(1, SignatureAlgorithm.ML_DSA_65);
            publish(SPEAKER, signingAgent(null, mlDsa));
            var gc = conversation();
            TranscriptEntry signed = signed(gc, "signed with v1");
            // The same signature, relabelled as key v0, with the ML-DSA key planted as
            // the legacy key so that the key lookup for v0 finds it.
            var planted = signingAgent(null);
            planted.getIdentity().setPublicKey(mlDsa.publicKeyB64());
            publish(SPEAKER, planted);
            var relabelled = new TranscriptEntry(SPEAKER, signed.speakerDisplayName(), signed.content(), signed.phaseIndex(),
                    signed.phaseName(), signed.type(), signed.timestamp(), null, null, signed.signature(), signed.signatureNonce(),
                    signed.signatureTimestampMs(), 0, signed.signatureRound());

            assertEquals(Verdict.UNKNOWN_KEY, verdict(gc, relabelled));
        }

        /**
         * The case where nothing else refuses the entry: the vault's unversioned key
         * really is the planted ML-DSA key, so the entry is genuinely signed as v0 and
         * its signature verifies. Only the rule that v0 is Ed25519 stands in the way.
         */
        @Test
        @DisplayName("a genuine v0 signature under a non-Ed25519 key planted as the legacy key vouches for nothing")
        void aGenuineSignatureUnderAPlantedLegacyKeyIsRefused() throws Exception {
            KeyPair planted = SignatureAlgorithm.ML_DSA_65.generateKeyPair();
            vault.storeIfAbsent(new SecretReference(TENANT, SecretReference.AGENT_SIGNING_KEY_PREFIX + SPEAKER),
                    Base64.getEncoder().encodeToString(planted.getPrivate().getEncoded()), "planted", List.of(SPEAKER));
            var legacyOnly = signingAgent(null);
            legacyOnly.getIdentity().setPublicKey(Base64.getEncoder().encodeToString(planted.getPublic().getEncoded()));
            publish(SPEAKER, legacyOnly);
            var gc = conversation();
            TranscriptEntry signedAsLegacy = signed(gc, "signed with the planted key");
            assertEquals(0, signedAsLegacy.signatureKeyVersion());

            assertEquals(Verdict.UNKNOWN_KEY, verdict(gc, signedAsLegacy));
            assertFalse(GroupSigningGuard.recordsTrustAgentText(guard(), null, SPEAKER), "nor does such an agent sign verifiably");
        }
    }

    @Nested
    @DisplayName("A superseded key")
    class Superseded {

        private GroupConversation gc;
        private AgentPublicKey ed;
        private AgentPublicKey mlDsa;
        private TranscriptEntry signedWithOldKey;

        /** Signs with v1, then rotates to v2: v1 is not superseded yet. */
        @BeforeEach
        void rotate() throws Exception {
            gc = conversation();
            ed = generate(1, SignatureAlgorithm.ED25519);
            publish(SPEAKER, signingAgent(null, ed));
            signedWithOldKey = signed(gc, "signed with the old key");
            mlDsa = generate(2, SignatureAlgorithm.ML_DSA_65);
            publish(SPEAKER, signingAgent(null, ed, mlDsa));
        }

        private void supersedeOldKeyAt(long supersededAt) {
            publish(SPEAKER, signingAgent(null, ed.supersede(supersededAt), mlDsa));
        }

        @Test
        @DisplayName("is still accepted after a rotation alone")
        void rotationAloneKeepsTheOldKey() {
            assertEquals(Verdict.VERIFIED, verdict(gc, signedWithOldKey));
        }

        @Test
        @DisplayName("is accepted during the grace, and refused once it has passed on the verifier's clock")
        void refusedAfterTheGrace() {
            supersedeOldKeyAt(now.get());

            assertEquals(Verdict.VERIFIED, verdict(gc, signedWithOldKey), "turns in flight still verify");
            now.addAndGet(GRACE_MS);
            assertEquals(Verdict.VERIFIED, verdict(gc, signedWithOldKey), "the grace is inclusive");
            now.addAndGet(1);
            assertEquals(Verdict.SUPERSEDED, verdict(gc, signedWithOldKey));
            assertFalse(Verdict.SUPERSEDED.trusted(), "a superseded entry is withheld");
        }

        /**
         * The entry was signed long before the key was superseded, and says so. That
         * time is the signer's own choice, so it must not matter: a forger holding the
         * old key would simply backdate.
         */
        @Test
        @DisplayName("is refused whatever time the entry claims to have been signed at")
        void refusedWhateverTimeTheEntryClaims() {
            // Superseded a minute after the entry says it was signed.
            now.set(signedWithOldKey.signatureTimestampMs() + 60_000L);
            supersedeOldKeyAt(now.get());
            now.addAndGet(GRACE_MS + 1);

            assertEquals(Verdict.SUPERSEDED, verdict(gc, signedWithOldKey));
        }

        @Test
        @DisplayName("is refused at once when the recorded time is not a real one")
        void aBogusSupersessionTimeDoesNotStretchTheGrace() {
            supersedeOldKeyAt(0);
            assertEquals(Verdict.SUPERSEDED, verdict(gc, signedWithOldKey));

            supersedeOldKeyAt(-5);
            assertEquals(Verdict.SUPERSEDED, verdict(gc, signedWithOldKey));
        }

        /**
         * A fast clock on the node that superseded the key, or a value a store writer
         * put far ahead, must not keep the key accepted until that time plus the grace.
         */
        @Test
        @DisplayName("is refused at once while the recorded time is ahead of the verifier's clock, by a millisecond or by years")
        void aFutureSupersessionTimeGetsNoGrace() {
            supersedeOldKeyAt(now.get() + 1);
            assertEquals(Verdict.SUPERSEDED, verdict(gc, signedWithOldKey), "one millisecond ahead");

            supersedeOldKeyAt(now.get() + GRACE_MS);
            assertEquals(Verdict.SUPERSEDED, verdict(gc, signedWithOldKey), "ahead by exactly the grace");

            long farAhead = now.get() + 10L * 365 * 24 * 3600 * 1000;
            supersedeOldKeyAt(farAhead);
            assertEquals(Verdict.SUPERSEDED, verdict(gc, signedWithOldKey), "years ahead");
            assertFalse(GroupSigningGuard.recordsTrustFeedback(guard(), null, SPEAKER, true, 1), "nor does it vouch for earlier text");
        }

        @Test
        @DisplayName("gets only what is left of the grace once the verifier's clock reaches a time that was ahead")
        void theGraceIsNotRestartedWhenALaggingClockCatchesUp() {
            long ahead = now.get() + 10_000;
            supersedeOldKeyAt(ahead);
            assertEquals(Verdict.SUPERSEDED, verdict(gc, signedWithOldKey));

            now.set(ahead);
            assertEquals(Verdict.VERIFIED, verdict(gc, signedWithOldKey), "the recorded time has been reached");
            now.set(ahead + GRACE_MS + 1);
            assertEquals(Verdict.SUPERSEDED, verdict(gc, signedWithOldKey));
        }

        @Test
        @DisplayName("the newer key's entries are untouched")
        void theNewKeyStillVerifies() {
            TranscriptEntry signedWithNewKey = signed(gc, "signed with the new key");
            supersedeOldKeyAt(now.get());
            now.addAndGet(GRACE_MS + 1);

            assertEquals(List.of(Verdict.SUPERSEDED, Verdict.VERIFIED), guard().verify(gc, List.of(signedWithOldKey, signedWithNewKey), READER));
        }

        @Test
        @DisplayName("a forgery under it is still reported as a forgery, and a revoked key as revoked")
        void forgedAndRevokedOutrankSuperseded() {
            supersedeOldKeyAt(now.get());
            now.addAndGet(GRACE_MS + 1);
            var forged = new TranscriptEntry(SPEAKER, "Speaker", "never signed", 0, "opinion", TranscriptEntryType.OPINION, Instant.now(), null,
                    null, signedWithOldKey.signature(), signedWithOldKey.signatureNonce(), signedWithOldKey.signatureTimestampMs(), 1,
                    signedWithOldKey.signatureRound());
            assertEquals(Verdict.BAD_SIGNATURE, verdict(gc, forged));

            publish(SPEAKER, signingAgent(null, ed.supersede(now.get()).revoke(), mlDsa));
            assertEquals(Verdict.REVOKED, verdict(gc, signedWithOldKey), "superseding never softens a revocation");
        }

        @Test
        @DisplayName("the legacy key v0 can be superseded too")
        void theLegacyKeyCanBeSuperseded() throws Exception {
            // An agent as the oldest ones are: one unversioned key, its private half
            // under the unversioned vault name.
            KeyPair legacy = SignatureAlgorithm.ED25519.generateKeyPair();
            vault.storeIfAbsent(new SecretReference(TENANT, SecretReference.AGENT_SIGNING_KEY_PREFIX + SPEAKER),
                    Base64.getEncoder().encodeToString(legacy.getPrivate().getEncoded()), "legacy", List.of(SPEAKER));
            String legacyPublicKey = Base64.getEncoder().encodeToString(legacy.getPublic().getEncoded());
            var legacyOnly = signingAgent(null);
            legacyOnly.getIdentity().setPublicKey(legacyPublicKey);
            publish(SPEAKER, legacyOnly);
            TranscriptEntry signedWithLegacyKey = signed(gc, "signed with the legacy key");
            assertEquals(0, signedWithLegacyKey.signatureKeyVersion());

            // It moves to ML-DSA; the legacy key stays declared, and trusted.
            var migrated = signingAgent(null, mlDsa);
            migrated.getIdentity().setPublicKey(legacyPublicKey);
            publish(SPEAKER, migrated);
            assertEquals(Verdict.VERIFIED, verdict(gc, signedWithLegacyKey));

            var superseded = signingAgent(null, mlDsa);
            superseded.getIdentity().setPublicKey(legacyPublicKey);
            superseded.getIdentity().setPublicKeySupersededAtMs(now.get());
            publish(SPEAKER, superseded);
            assertNull(superseded.getIdentity().supersededAtMs(2), "only the legacy key is superseded");
            assertEquals(Verdict.VERIFIED, verdict(gc, signedWithLegacyKey), "within the grace");
            now.addAndGet(GRACE_MS + 1);

            assertEquals(Verdict.SUPERSEDED, verdict(gc, signedWithLegacyKey));
        }

        @Test
        @DisplayName("no longer vouches for text it verified earlier, once the grace has passed")
        void aSupersededKeyNoLongerVouchesForRecordedText() {
            assertTrue(GroupSigningGuard.recordsTrustFeedback(guard(), null, SPEAKER, true, 1));
            supersedeOldKeyAt(now.get());
            assertTrue(GroupSigningGuard.recordsTrustFeedback(guard(), null, SPEAKER, true, 1), "within the grace");
            now.addAndGet(GRACE_MS + 1);

            assertFalse(GroupSigningGuard.recordsTrustFeedback(guard(), null, SPEAKER, true, 1));
            assertTrue(GroupSigningGuard.recordsTrustFeedback(guard(), null, SPEAKER, true, 2), "the newer key still does");
        }

        /**
         * Cannot arise through the API (a key is superseded only while a newer one is
         * current), but a stored document can say it.
         */
        @Test
        @DisplayName("an agent whose newest key is superseded signs nothing, with no grace")
        void aSupersededNewestKeySignsNothing() {
            publish(SPEAKER, signingAgent(null, ed, mlDsa.supersede(now.get())));
            var unsigned = entry("would be signed with a superseded key");

            assertSame(unsigned, guard().sign(gc, unsigned));
            assertFalse(GroupSigningGuard.recordsTrustAgentText(guard(), null, SPEAKER), "nor does it sign verifiably");
        }
    }

    @Nested
    @DisplayName("The minimum signature algorithm")
    class Minimum {

        private GroupConversation gc;
        private AgentPublicKey ed;
        private TranscriptEntry signedWithEd25519;

        @BeforeEach
        void signWithEd25519() throws Exception {
            gc = conversation();
            ed = generate(1, SignatureAlgorithm.ED25519);
            publish(SPEAKER, signingAgent(null, ed));
            signedWithEd25519 = signed(gc, "signed with Ed25519");
        }

        @Test
        @DisplayName("an Ed25519 signature is refused once the agent's newest version sets a stronger minimum")
        void theAgentsMinimumRefusesAWeakerKey() {
            assertEquals(Verdict.VERIFIED, verdict(gc, signedWithEd25519));

            publish(SPEAKER, signingAgent("ML-DSA-65", ed));

            assertEquals(Verdict.BELOW_MINIMUM, verdict(gc, signedWithEd25519));
            assertFalse(Verdict.BELOW_MINIMUM.trusted(), "refused like a missing signature");
        }

        @Test
        @DisplayName("the minimum is read from the agent's newest version: lowering it there accepts the key again")
        void theMinimumIsReadFromTheNewestVersion() {
            publish(SPEAKER, signingAgent("ML-DSA-65", ed));
            assertEquals(Verdict.BELOW_MINIMUM, verdict(gc, signedWithEd25519));

            publish(SPEAKER, signingAgent("Ed25519", ed));
            assertEquals(Verdict.VERIFIED, verdict(gc, signedWithEd25519));
        }

        @Test
        @DisplayName("the deployment's minimum refuses a weaker key whatever the agent says")
        void theDeploymentsMinimumRefusesAWeakerKey() {
            publish(SPEAKER, signingAgent("Ed25519", ed));

            assertEquals(Verdict.VERIFIED, verdict(gc, signedWithEd25519));
            assertEquals(Verdict.BELOW_MINIMUM, verdict(guard(withDeploymentMinimum("ML-DSA-65")), gc, signedWithEd25519));
        }

        @Test
        @DisplayName("ML-DSA-65 meets a minimum of ML-DSA-65 and not one of ML-DSA-87; ML-DSA-87 meets both")
        void strengthOrder() throws Exception {
            AgentPublicKey of65 = generate(2, SignatureAlgorithm.ML_DSA_65);
            publish(SPEAKER, signingAgent(null, ed, of65));
            TranscriptEntry by65 = signed(gc, "signed with ML-DSA-65");
            AgentPublicKey of87 = generate(3, SignatureAlgorithm.ML_DSA_87);
            publish(SPEAKER, signingAgent(null, ed, of65, of87));
            TranscriptEntry by87 = signed(gc, "signed with ML-DSA-87");

            publish(SPEAKER, signingAgent("ML-DSA-65", ed, of65, of87));
            assertEquals(List.of(Verdict.BELOW_MINIMUM, Verdict.VERIFIED, Verdict.VERIFIED),
                    guard().verify(gc, List.of(signedWithEd25519, by65, by87), READER));

            publish(SPEAKER, signingAgent("ML-DSA-87", ed, of65, of87));
            assertEquals(List.of(Verdict.BELOW_MINIMUM, Verdict.BELOW_MINIMUM, Verdict.VERIFIED),
                    guard().verify(gc, List.of(signedWithEd25519, by65, by87), READER));
        }

        /**
         * The strength is read from the key. If the declared {@code algorithm} were
         * believed, a store writer would meet any minimum by relabelling an Ed25519
         * key.
         */
        @Test
        @DisplayName("an Ed25519 key that declares itself ML-DSA-87 is still an Ed25519 key")
        void aDeclaredAlgorithmIsNotBelieved() {
            var lying = new AgentPublicKey(1, ed.publicKeyB64(), 0, 0, false, "ML-DSA-87", null);
            publish(SPEAKER, signingAgent("ML-DSA-65", lying));

            assertEquals(Verdict.BELOW_MINIMUM, verdict(gc, signedWithEd25519));
        }

        @Test
        @DisplayName("a stored minimum that names no algorithm counts as the strictest, not as none")
        void anUnreadableMinimumFailsClosed() {
            publish(SPEAKER, signingAgent("no-such-algorithm", ed));

            assertEquals(Verdict.BELOW_MINIMUM, verdict(gc, signedWithEd25519));
        }

        @Test
        @DisplayName("a forgery under a key below the minimum is still reported as a forgery")
        void forgedOutranksBelowMinimum() {
            publish(SPEAKER, signingAgent("ML-DSA-65", ed));
            var forged = new TranscriptEntry(SPEAKER, "Speaker", "never signed", 0, "opinion", TranscriptEntryType.OPINION, Instant.now(), null,
                    null, signedWithEd25519.signature(), signedWithEd25519.signatureNonce(), signedWithEd25519.signatureTimestampMs(), 1,
                    signedWithEd25519.signatureRound());

            assertEquals(Verdict.BAD_SIGNATURE, verdict(gc, forged));
        }

        @Test
        @DisplayName("an agent whose key is below its minimum signs nothing, and does not sign verifiably")
        void aKeyBelowTheMinimumSignsNothing() {
            publish(SPEAKER, signingAgent("ML-DSA-65", ed));
            var unsigned = entry("would be signed with a key below the minimum");

            assertSame(unsigned, guard().sign(gc, unsigned));
            assertFalse(GroupSigningGuard.recordsTrustAgentText(guard(), null, SPEAKER));
            assertFalse(GroupSigningGuard.recordsTrustFeedback(guard(), null, SPEAKER, true, 1),
                    "nor does the key vouch for text it verified before the minimum was raised");
        }

        @Test
        @DisplayName("under a deployment minimum an Ed25519 agent signs nothing, and an ML-DSA agent signs")
        void theDeploymentsMinimumStopsAWeakerSigner() throws Exception {
            var strict = guard(withDeploymentMinimum("ML-DSA-65"));
            var unsigned = entry("would be signed with Ed25519");
            assertSame(unsigned, strict.sign(gc, unsigned));

            publish(SPEAKER, signingAgent(null, ed, generate(2, SignatureAlgorithm.ML_DSA_65)));
            TranscriptEntry signed = strict.sign(gc, entry("signed with ML-DSA-65"));

            assertNotNull(signed.signature());
            assertEquals(Verdict.VERIFIED, verdict(strict, gc, signed));
        }
    }
}
