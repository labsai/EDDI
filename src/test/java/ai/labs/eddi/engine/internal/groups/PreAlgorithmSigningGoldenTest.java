/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.configs.agents.AgentConfigurationCache;
import ai.labs.eddi.configs.agents.AgentSigningService;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.SigningTestSupport;
import ai.labs.eddi.configs.agents.crypto.AgentPublicKey;
import ai.labs.eddi.configs.agents.crypto.SignatureAlgorithm;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntry;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import ai.labs.eddi.engine.audit.AuditAgentSigner;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.internal.groups.GroupSigningGuard.Verdict;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Backward compatibility of agent signing, proven against data the release
 * <em>before</em> signature algorithms, key supersession and the
 * minimum-algorithm floor wrote.
 *
 * <p>
 * {@code fixtures/signing/pre-algorithms-golden.json} was produced by running
 * that release's own classes: its {@code AgentSigningService}, its
 * {@code GroupSigningGuard.sign}, its {@code AuditAgentSigner.sign}, and its
 * serialisation of an agent. It holds what such a deployment has in its stores:
 * two stored agents (neither has an {@code algorithm}, a {@code supersededAtMs}
 * or a {@code minimumSignatureAlgorithm}), a signed group-transcript entry of
 * each, an audit signature in each of the three forms the ledger ever wrote
 * ({@code v1:}, {@code v0:}, and the plain Base64 of 6.7.0 and earlier), and
 * one raw signature. No private key is in it.
 * </p>
 *
 * <p>
 * Every one of them must read and verify exactly as before. A test that signs
 * and verifies with today's code cannot show that: it would pass just as well
 * after a change to the signed bytes or to how a key is read. Do not regenerate
 * the fixture with newer code.
 * </p>
 */
class PreAlgorithmSigningGoldenTest {

    private static final ObjectMapper MAPPER = SerializationCustomizer.configureObjectMapper(new ObjectMapper(), false);

    private JsonNode golden;
    private AgentSigningService signing;
    private IAgentStore agentStore;
    private String versionedId;
    private String legacyId;
    private AgentConfiguration versioned;
    private AgentConfiguration legacy;

    @BeforeEach
    void setUp() throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/fixtures/signing/pre-algorithms-golden.json")) {
            assertNotNull(in, "the golden fixture is on the test classpath");
            golden = MAPPER.readTree(in);
        }
        // No private key anywhere: verification needs none.
        signing = SigningTestSupport.signingService(SigningTestSupport.inMemoryVault(), new SimpleMeterRegistry());
        agentStore = mock(IAgentStore.class);
        versionedId = golden.get("versionedAgentId").asText();
        legacyId = golden.get("legacyAgentId").asText();
        versioned = MAPPER.readValue(golden.get("versionedAgentJson").asText(), AgentConfiguration.class);
        legacy = MAPPER.readValue(golden.get("legacyAgentJson").asText(), AgentConfiguration.class);
        store(versionedId, versioned);
        store(legacyId, legacy);
    }

    private void store(String agentId, AgentConfiguration config) throws Exception {
        when(agentStore.getCurrentResourceId(agentId)).thenReturn(new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return agentId;
            }

            @Override
            public Integer getVersion() {
                return 1;
            }
        });
        when(agentStore.read(agentId, 1)).thenReturn(config);
        when(agentStore.readIncludingDeleted(agentId, 1)).thenReturn(config);
        when(agentStore.getNewestVersionIncludingDeleted(agentId)).thenReturn(1);
    }

    @Test
    @DisplayName("an agent stored before the new fields existed reads as Ed25519, not superseded, with no minimum")
    void aStoredAgentReadsAsBefore() {
        AgentPublicKey key = versioned.getIdentity().getKeys().get(0);
        assertEquals(1, key.version());
        assertNull(key.algorithm(), "no algorithm was stored, and none is invented on read");
        assertNull(key.supersededAtMs());
        assertFalse(key.superseded());
        assertFalse(key.revoked());
        assertEquals(SignatureAlgorithm.ED25519, signing.algorithmOf(key.publicKeyB64()), "the key itself says Ed25519");
        assertEquals(SignatureAlgorithm.ED25519, signing.algorithmOf(legacy.getIdentity().getPublicKey()));
        assertNull(versioned.getIdentity().getPublicKeySupersededAtMs());
        assertNull(versioned.getSecurity().getMinimumSignatureAlgorithm());
        assertNull(signing.effectiveFloor(versioned), "no minimum, from the agent or the deployment");
        assertEquals(1, versioned.getIdentity().signingKeyVersion());
        assertEquals(0, legacy.getIdentity().signingKeyVersion());
    }

    @Test
    @DisplayName("writing a pre-change agent back adds none of the new fields")
    void aStoredAgentIsWrittenBackUnchanged() throws Exception {
        assertEquals(MAPPER.readTree(golden.get("versionedAgentJson").asText()), MAPPER.readTree(MAPPER.writeValueAsString(versioned)));
        assertEquals(MAPPER.readTree(golden.get("legacyAgentJson").asText()), MAPPER.readTree(MAPPER.writeValueAsString(legacy)));
    }

    @Test
    @DisplayName("a raw Ed25519 signature of the old release verifies")
    void aRawSignatureVerifies() {
        JsonNode raw = golden.get("raw");

        assertTrue(signing.verify(raw.get("publicKeyB64").asText(), raw.get("payload").asText(), raw.get("signatureB64").asText()));
        assertFalse(signing.verify(raw.get("publicKeyB64").asText(), raw.get("payload").asText() + "!", raw.get("signatureB64").asText()),
                "and still only over what was signed");
    }

    @Test
    @DisplayName("group-transcript entries signed with key v1 and with the legacy key v0 verify for a verifying reader")
    void groupEntriesVerify() throws Exception {
        JsonNode group = golden.get("group");
        var gc = new GroupConversation();
        gc.setId(group.get("conversationId").asText());
        gc.setGroupId(group.get("groupId").asText());
        gc.setRound(group.get("round").asInt());
        gc.setCreated(Instant.parse(group.get("created").asText()));
        TranscriptEntry byKey1 = MAPPER.readValue(group.get("entrySignedWithKey1Json").asText(), TranscriptEntry.class);
        TranscriptEntry byKey0 = MAPPER.readValue(group.get("entrySignedWithKey0Json").asText(), TranscriptEntry.class);
        assertEquals(1, byKey1.signatureKeyVersion());
        assertEquals(0, byKey0.signatureKeyVersion());

        var guard = new GroupSigningGuard(agentStore, signing, "default");
        List<Verdict> verdicts = guard.verify(gc, List.of(byKey1, byKey0), "some-other-reader");

        assertEquals(List.of(Verdict.VERIFIED, Verdict.VERIFIED), verdicts);
    }

    @Test
    @DisplayName("audit signatures in all three stored forms verify: v1:, v0:, and the plain Base64 of 6.7.0")
    void auditSignaturesVerify() {
        JsonNode audit = golden.get("audit");
        var signer = new AuditAgentSigner(signing, new AgentConfigurationCache(agentStore), agentStore);

        assertEquals(AuditAgentSigner.Verdict.VALID, signer.verify(entry(versionedId, audit, "signatureOfKey1")));
        assertEquals(AuditAgentSigner.Verdict.VALID, signer.verify(entry(legacyId, audit, "signatureOfKey0")));
        assertEquals(AuditAgentSigner.Verdict.VALID, signer.verify(entry(legacyId, audit, "plainSignatureOf670")));
        // Not vacuous: the same rows under the other agent's keys are findings.
        assertEquals(AuditAgentSigner.Verdict.INVALID, signer.verify(entry(legacyId, audit, "signatureOfKey1")));
        assertEquals(AuditAgentSigner.Verdict.INVALID, signer.verify(entry(versionedId, audit, "plainSignatureOf670")));
    }

    private static AuditEntry entry(String agentId, JsonNode audit, String signatureField) {
        return new AuditEntry("golden-entry", "golden-conversation", agentId, audit.get("agentVersion").asInt(), "user-1", "production", 0,
                "task", "llm", 0, 10L, Map.of("input", "hi"), Map.of("output", "hello"), null, null, List.of(), 0.0,
                Instant.parse(audit.get("timestamp").asText()), audit.get("hmac").asText(), audit.get(signatureField).asText(), 0L);
    }
}
