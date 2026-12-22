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
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.secrets.ISecretProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A GDPR erasure of an audit row whose agent signature was made with a legacy
 * key: one the agent has superseded, or one below the minimum signature
 * algorithm in force.
 *
 * <p>
 * The signature covers the HMAC the redaction replaces, so it cannot be kept;
 * and a superseded key signs nothing new, so it is not made afresh. What must
 * not happen is that the row then looks like one its agent never signed. The
 * redaction marker, which the new HMAC covers, keeps the signature itself next
 * to the HMAC it covers, and verification checks it. A key that is only below
 * the minimum algorithm signs the redacted row afresh. Real keys over an
 * in-memory vault, a real ledger with an HMAC key.
 * </p>
 */
class AuditLedgerLegacyKeyErasureTest {

    private static final String AGENT = "aabbccddee1122334455dd01";
    private static final String TENANT = "default";

    private IAuditStore auditStore;
    private ISecretProvider vault;
    private AgentSigningService signingService;
    private IAgentStore agentStore;
    private AuditLedgerService service;
    private AgentPublicKey ed;
    private AuditEntry stored;

    @BeforeEach
    void anEntrySignedWithAnEd25519Key() throws Exception {
        auditStore = mock(IAuditStore.class);
        vault = SigningTestSupport.inMemoryVault();
        signingService = SigningTestSupport.signingService(vault, new SimpleMeterRegistry());
        agentStore = mock(IAgentStore.class);
        var generated = signingService.generateKey(TENANT, AGENT, 1, SignatureAlgorithm.ED25519);
        ed = new AgentPublicKey(1, generated.publicKeyB64(), 0, 0, false, "Ed25519", null);
        agentVersion(1, signing(null, ed));
        newestVersion(1);
        service = new AuditLedgerService(auditStore, true, 60, Optional.of("master-key"), "deadletter.jsonl", true, TENANT,
                AuditLedgerService.DEFAULT_MAX_QUEUE_SIZE, true, 500, new SimpleMeterRegistry(), null,
                new AuditAgentSigner(signingService, new AgentConfigurationCache(agentStore), agentStore), new ObjectMapper());
        service.init();

        service.submit(new AuditEntry("id1", "conv1", AGENT, 1, "user1", "production", 0, "taskId", "LlmTask", 0, 100L,
                Map.of("text", "hello"), Map.of("text", "response"), null, null, List.of("action1"), 0.0, Instant.now(), null, null));
        service.flush();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<AuditEntry>> batch = ArgumentCaptor.forClass(List.class);
        verify(auditStore).appendBatch(batch.capture());
        stored = batch.getValue().getFirst();
        assertTrue(stored.agentSignature().startsWith("v1:"), stored.agentSignature());
        assertEquals(AuditVerificationStatus.VALID, service.verifyEntry(stored));
    }

    @Test
    @DisplayName("no entry at all is INVALID, not an exception")
    void aNullEntryIsInvalid() {
        assertEquals(AuditVerificationStatus.INVALID, service.verifyEntry(null));
    }

    @AfterEach
    void shutDown() {
        service.shutdown();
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

    /** The agent moves to ML-DSA-65 and supersedes its Ed25519 key. */
    private void supersedeTheEd25519Key() throws Exception {
        var generated = signingService.generateKey(TENANT, AGENT, 2, SignatureAlgorithm.ML_DSA_65);
        agentVersion(2, signing(null, ed.supersede(1_000L),
                new AgentPublicKey(2, generated.publicKeyB64(), 0, 0, false, "ML-DSA-65", null)));
        newestVersion(2);
    }

    /** The row an erasure writes back for {@code row}. */
    private AuditEntry erased(AuditEntry row) {
        when(auditStore.getEntriesByUserId(eq("user1"), eq(0), anyInt())).thenReturn(List.of(row));
        when(auditStore.redactEntry(any(), eq(row.hmac()))).thenReturn(true);

        assertEquals(1, service.eraseUser("user1").resealed());
        var redacted = ArgumentCaptor.forClass(AuditEntry.class);
        verify(auditStore).redactEntry(redacted.capture(), eq(row.hmac()));
        return redacted.getValue();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> marker(AuditEntry redacted) {
        return (Map<String, Object>) redacted.input().get(AuditLedgerService.REDACTION_MARKER_KEY);
    }

    @Test
    @DisplayName("a signature under a superseded key is reported as a legacy key")
    void aSupersededKeysSignatureIsLegacy() throws Exception {
        supersedeTheEd25519Key();

        assertEquals(AuditVerificationStatus.AGENT_KEY_LEGACY, service.verifyEntry(stored));
    }

    /**
     * The private half is still in the vault here: the delete is deferred while a
     * deployed version signs with the key. The decision is made on the key's state,
     * not on whether the vault could still sign.
     */
    @Test
    @DisplayName("an erasure drops the signature of a superseded key, though its private half is still in the vault")
    void erasureDropsTheSignatureOfASupersededKey() throws Exception {
        supersedeTheEd25519Key();
        assertNotNull(signingService.signIfKeyPresent(TENANT, AGENT, 1, "probe"), "the vault could still sign with it");

        AuditEntry redacted = erased(stored);

        assertNull(redacted.agentSignature(), "a superseded key signs nothing new");
        assertFalse(redacted.hmac().equals(stored.hmac()), "the row was re-signed by the ledger");
    }

    @Test
    @DisplayName("the redaction marker records that the signature verified, under a legacy key, and why it is gone")
    void theMarkerRecordsTheResultAndTheReason() throws Exception {
        supersedeTheEd25519Key();

        Map<String, Object> marker = marker(erased(stored));

        assertEquals("VALID", marker.get("integrityBeforeRedaction"));
        assertEquals("AGENT_KEY_LEGACY", marker.get("agentSignatureBeforeRedaction"));
        assertTrue(String.valueOf(marker.get("agentSignatureDropped")).contains("legacy key"), String.valueOf(marker));
        assertEquals(stored.hmac(), marker.get("originalHmac"));
        assertEquals(stored.agentSignature(), marker.get("originalAgentSignature"), "the evidence, not only the claim");
    }

    /**
     * Otherwise an erasure would turn every row of a migrated agent from old
     * evidence into "signature missing", and an honest ledger would stop being
     * intact because someone exercised a right.
     */
    @Test
    @DisplayName("the redacted row still verifies as a legacy key, not as a missing signature")
    void theRedactedRowStaysLegacy() throws Exception {
        supersedeTheEd25519Key();

        AuditEntry redacted = erased(stored);

        assertEquals(AuditVerificationStatus.AGENT_KEY_LEGACY, service.verifyEntry(redacted));
    }

    @Test
    @DisplayName("the redacted row stays legacy when new agent signatures are switched off")
    void theRedactedRowStaysLegacyWithAgentSigningOff() throws Exception {
        supersedeTheEd25519Key();
        AuditEntry redacted = erased(stored);
        var signingOff = new AuditLedgerService(auditStore, true, 60, Optional.of("master-key"), "deadletter-off.jsonl", false, TENANT,
                AuditLedgerService.DEFAULT_MAX_QUEUE_SIZE, true, 500, new SimpleMeterRegistry(), null,
                new AuditAgentSigner(signingService, new AgentConfigurationCache(agentStore), agentStore), new ObjectMapper());
        signingOff.init();
        try {
            assertEquals(AuditVerificationStatus.AGENT_KEY_LEGACY, signingOff.verifyEntry(redacted));
        } finally {
            signingOff.shutdown();
        }
    }

    /**
     * The marker is inside what the HMAC covers, so its record cannot be edited.
     */
    @Test
    @DisplayName("a marker edited to claim a legacy signature fails the HMAC")
    void theMarkersRecordCannotBeForged() throws Exception {
        // A row that never had a legacy signature: redacted while the key is current.
        AuditEntry redacted = erased(stored);
        assertNull(marker(redacted).get("agentSignatureBeforeRedaction"), "a re-signed row records no dropped signature");
        var forgedDetails = new LinkedHashMap<>(marker(redacted));
        forgedDetails.put("agentSignatureBeforeRedaction", "AGENT_KEY_LEGACY");
        AuditEntry forged = redacted.withPayload(Map.of(AuditLedgerService.REDACTION_MARKER_KEY, forgedDetails), null, null, null)
                .withAgentSignature(null);

        assertEquals(AuditVerificationStatus.INVALID, service.verifyEntry(forged));
    }

    /**
     * What the holder of the ledger's HMAC key can write: {@code row} with its
     * content replaced by a redaction marker that claims the agent signature
     * verified under a legacy key and was dropped, no agent signature, and an HMAC
     * that verifies. The agent's signing key is the one thing that holder lacks.
     */
    private static AuditEntry passedOffAsRedactedLegacy(AuditEntry row) {
        var details = new LinkedHashMap<String, Object>();
        details.put("reason", "GDPR Art. 17 erasure");
        details.put("originalHmac", row.hmac());
        details.put("integrityBeforeRedaction", "VALID");
        details.put(AuditLedgerService.MARKER_AGENT_SIGNATURE_BEFORE, "AGENT_KEY_LEGACY");
        details.put(AuditLedgerService.MARKER_AGENT_SIGNATURE_DROPPED,
                AuditLedgerService.agentSignatureDropReason(AuditVerificationStatus.AGENT_KEY_LEGACY));
        AuditEntry forged = row.withPayload(Map.of(AuditLedgerService.REDACTION_MARKER_KEY, details), null, null, null).withAgentSignature(null);
        return forged.withHmac(AuditHmac.computeHmac(forged, AuditKeyring.fromMasterKey("master-key").signingKey()));
    }

    /**
     * The attacker agent signatures exist to catch holds the HMAC key, so the
     * marker being under the HMAC stops nothing. A genuine erasure of this row
     * would have signed it afresh with the current key; the forger cannot, and the
     * marker's claim is contradicted by the agent, whose key is not legacy.
     */
    @Test
    @DisplayName("the holder of the HMAC key cannot pass off a current key's row as a redacted legacy one: the signature is missing")
    void theHmacKeyHolderCannotClaimALegacySignatureForACurrentKey() {
        // Not INVALID: the forgery's HMAC does verify.
        assertEquals(AuditVerificationStatus.AGENT_SIGNATURE_MISSING, service.verifyEntry(passedOffAsRedactedLegacy(stored)));
    }

    @Test
    @DisplayName("nor after a rotation that left the old key current, or under a minimum the key meets")
    void aRotatedButCurrentKeyIsNotLegacyEither() throws Exception {
        var generated = signingService.generateKey(TENANT, AGENT, 2, SignatureAlgorithm.ML_DSA_65);
        agentVersion(2, signing("Ed25519", ed, new AgentPublicKey(2, generated.publicKeyB64(), 0, 0, false, "ML-DSA-65", null)));
        newestVersion(2);
        assertEquals(AuditVerificationStatus.VALID, service.verifyEntry(stored));

        assertEquals(AuditVerificationStatus.AGENT_SIGNATURE_MISSING, service.verifyEntry(passedOffAsRedactedLegacy(stored)));
    }

    /**
     * A claim is not evidence, whatever the agent says about the key: without the
     * signature itself, whoever holds the HMAC key could explain away a removed
     * one.
     */
    @Test
    @DisplayName("a marker that only claims a legacy signature is a missing signature, for a legacy key too")
    void aClaimAloneIsNotBelieved() throws Exception {
        AuditEntry claimed = passedOffAsRedactedLegacy(stored);
        assertEquals(AuditVerificationStatus.AGENT_SIGNATURE_MISSING, service.verifyEntry(claimed));

        supersedeTheEd25519Key();
        assertEquals(AuditVerificationStatus.AGENT_SIGNATURE_MISSING, service.verifyEntry(claimed));
    }

    /**
     * The claim of {@link #passedOffAsRedactedLegacy} with a signature attached.
     */
    private static AuditEntry withRetainedSignature(AuditEntry claimed, Object signature) {
        var details = new LinkedHashMap<>(marker(claimed));
        details.put(AuditLedgerService.MARKER_ORIGINAL_AGENT_SIGNATURE, signature);
        AuditEntry edited = claimed.withPayload(Map.of(AuditLedgerService.REDACTION_MARKER_KEY, details), null, null, null);
        return edited.withHmac(AuditHmac.computeHmac(edited, AuditKeyring.fromMasterKey("master-key").signingKey()));
    }

    @Test
    @DisplayName("a retained signature that does not verify is an invalid signature")
    void aRetainedSignatureThatDoesNotVerifyIsAFinding() throws Exception {
        supersedeTheEd25519Key();
        AuditEntry claimed = passedOffAsRedactedLegacy(stored);

        assertEquals(AuditVerificationStatus.AGENT_SIGNATURE_INVALID, service.verifyEntry(withRetainedSignature(claimed, "v1:AAAA")));
        assertEquals(AuditVerificationStatus.AGENT_SIGNATURE_INVALID, service.verifyEntry(withRetainedSignature(claimed, 7)));
    }

    /**
     * A genuine signature of a current key, copied onto a row that lost its own,
     * still vouches for nothing: an erasure signs a current key's row afresh.
     */
    @Test
    @DisplayName("a retained signature of a current key does not excuse the missing one")
    void aRetainedSignatureOfACurrentKeyExcusesNothing() {
        AuditEntry copied = withRetainedSignature(passedOffAsRedactedLegacy(stored), stored.agentSignature());

        assertEquals(AuditVerificationStatus.AGENT_SIGNATURE_MISSING, service.verifyEntry(copied));
    }

    /**
     * Without the retained signature, a row of a deleted agent has nothing to be
     * judged by and reads as never signed.
     */
    @Test
    @DisplayName("after a permanent delete, a redacted legacy row is unprovable, not unsigned")
    void aDeletedAgentsRedactedRowIsNotReadAsUnsigned() throws Exception {
        supersedeTheEd25519Key();
        AuditEntry redacted = erased(stored);
        when(agentStore.getNewestVersionIncludingDeleted(AGENT)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        when(agentStore.readIncludingDeleted(eq(AGENT), anyInt())).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        var afterDelete = new AuditLedgerService(auditStore, true, 60, Optional.of("master-key"), "deadletter-gone.jsonl", true, TENANT,
                AuditLedgerService.DEFAULT_MAX_QUEUE_SIZE, true, 500, new SimpleMeterRegistry(), null,
                new AuditAgentSigner(signingService, new AgentConfigurationCache(agentStore), agentStore), new ObjectMapper());
        afterDelete.init();
        try {
            assertEquals(AuditVerificationStatus.AGENT_KEY_UNAVAILABLE, afterDelete.verifyEntry(redacted));
        } finally {
            afterDelete.shutdown();
        }
    }

    /** A queued entry comes back after a failed write and is drained again. */
    @Test
    @DisplayName("redacting an already redacted queued entry again keeps the retained signature")
    void aSecondDrainKeepsTheRecord() throws Exception {
        supersedeTheEd25519Key();
        when(auditStore.getEntriesByUserId(eq("user1"), eq(0), anyInt())).thenReturn(List.of());
        service.eraseUser("user1");
        AuditEntry once = service.pseudonymiseIfErased(stored, true);

        AuditEntry twice = service.pseudonymiseIfErased(once, true);

        assertEquals(once.input(), twice.input());
        assertEquals(once.hmac(), twice.hmac());
        assertEquals(AuditVerificationStatus.AGENT_KEY_LEGACY, service.verifyEntry(twice));
    }

    @Test
    @DisplayName("a row of a legacy key that lost its signature without a marker saying so is a missing signature")
    void aLegacyKeysRowWithoutTheMarkerIsMissing() throws Exception {
        supersedeTheEd25519Key();
        AuditEntry stripped = stored.withAgentSignature(null);

        assertEquals(AuditVerificationStatus.AGENT_SIGNATURE_MISSING, service.verifyEntry(stripped));
    }

    @Test
    @DisplayName("while the key is current, an erasure signs the row afresh, as before")
    void aCurrentKeysRowIsResigned() {
        AuditEntry redacted = erased(stored);

        assertTrue(redacted.agentSignature().startsWith("v1:"), redacted.agentSignature());
        assertFalse(redacted.agentSignature().equals(stored.agentSignature()));
        assertEquals(AuditVerificationStatus.VALID, service.verifyEntry(redacted));
    }

    /**
     * A minimum can be lowered again, so no verdict may rest on it: the row is
     * signed afresh with the key, as new entries of that version are.
     */
    @Test
    @DisplayName("an erasure re-signs a row whose key is only below the minimum, so lowering the minimum again costs nothing")
    void erasureResignsARowOfAKeyBelowTheMinimum() throws Exception {
        agentVersion(2, signing("ML-DSA-65", ed));
        newestVersion(2);
        assertEquals(AuditVerificationStatus.AGENT_KEY_LEGACY, service.verifyEntry(stored));

        AuditEntry redacted = erased(stored);

        assertNotNull(redacted.agentSignature());
        assertNull(marker(redacted).get("agentSignatureBeforeRedaction"));
        assertEquals(AuditVerificationStatus.AGENT_KEY_LEGACY, service.verifyEntry(redacted));

        agentVersion(3, signing(null, ed));
        newestVersion(3);
        assertEquals(AuditVerificationStatus.VALID, service.verifyEntry(redacted));
    }

    @Test
    @DisplayName("a revocation after the erasure still wins: the redacted row is reported as revoked")
    void aLaterRevocationStillWins() throws Exception {
        supersedeTheEd25519Key();
        AuditEntry redacted = erased(stored);

        agentVersion(3, signing(null, ed.supersede(1_000L).revoke()));
        newestVersion(3);

        assertEquals(AuditVerificationStatus.AGENT_KEY_REVOKED, service.verifyEntry(redacted));
    }

    /**
     * The other place a row is redacted: an entry still in the write queue when its
     * user is erased. It is resealed by the same rule, and its marker says the
     * same.
     */
    @Test
    @DisplayName("an entry redacted as it leaves the queue drops a legacy key's signature and records why, like a stored row")
    void aQueuedEntryIsRedactedByTheSameRule() throws Exception {
        supersedeTheEd25519Key();
        when(auditStore.getEntriesByUserId(eq("user1"), eq(0), anyInt())).thenReturn(List.of());
        service.eraseUser("user1");

        AuditEntry redacted = service.pseudonymiseIfErased(stored, true);

        assertNull(redacted.agentSignature());
        assertFalse(redacted.hmac().equals(stored.hmac()), "re-signed by the ledger");
        assertEquals("AGENT_KEY_LEGACY", marker(redacted).get("agentSignatureBeforeRedaction"));
        assertNotNull(marker(redacted).get("agentSignatureDropped"));
        assertEquals(AuditVerificationStatus.AGENT_KEY_LEGACY, service.verifyEntry(redacted));
    }

    @Test
    @DisplayName("every dropped signature gets a stated reason")
    void dropReasons() {
        for (AuditVerificationStatus status : List.of(AuditVerificationStatus.AGENT_KEY_LEGACY,
                AuditVerificationStatus.AGENT_KEY_UNAVAILABLE, AuditVerificationStatus.VALID)) {
            assertNotNull(AuditLedgerService.agentSignatureDropReason(status), status.name());
        }
    }
}
