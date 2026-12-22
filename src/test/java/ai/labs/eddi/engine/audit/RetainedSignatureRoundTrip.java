/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit;

import ai.labs.eddi.configs.agents.AgentConfigurationCache;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.SigningTestSupport;
import ai.labs.eddi.configs.agents.crypto.AgentPublicKey;
import ai.labs.eddi.configs.agents.crypto.SignatureAlgorithm;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.AgentIdentity;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.SecurityConfig;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Sign, store, erase, read back and verify against a real audit store: the
 * signature an erasure retains in its marker (a multi-kilobyte ML-DSA one) must
 * come back from the database exactly as the ledger's HMAC covered it.
 */
final class RetainedSignatureRoundTrip {

    private RetainedSignatureRoundTrip() {
    }

    static void run(IAuditStore store, Path tempDir) throws Exception {
        String agentId = "aabbccddee1122334455" + UUID.randomUUID().toString().substring(0, 4);
        String userId = "user-" + UUID.randomUUID();
        String conversationId = "conv-" + UUID.randomUUID();
        var signingService = SigningTestSupport.signingService(SigningTestSupport.inMemoryVault(), new SimpleMeterRegistry());
        var old = signingService.generateKey("default", agentId, 1, SignatureAlgorithm.ML_DSA_65);
        var oldKey = new AgentPublicKey(1, old.publicKeyB64(), 0, 0, false, "ML-DSA-65", null);
        var agentStore = mock(IAgentStore.class);
        AgentConfiguration version1 = signing(oldKey);
        when(agentStore.readIncludingDeleted(agentId, 1)).thenReturn(version1);
        when(agentStore.getNewestVersionIncludingDeleted(agentId)).thenReturn(1);

        var ledger = new AuditLedgerService(store, true, 60, Optional.of("test-master-key-for-the-audit-hmac-0123456789"),
                tempDir.resolve("deadletter.jsonl").toString(), true, "default", AuditLedgerService.DEFAULT_MAX_QUEUE_SIZE, true, 500,
                new SimpleMeterRegistry(), null,
                new AuditAgentSigner(signingService, new AgentConfigurationCache(agentStore), agentStore), new ObjectMapper());
        ledger.init();
        try {
            ledger.submit(new AuditEntry(UUID.randomUUID().toString(), conversationId, agentId, 1, userId, "production", 0, "task",
                    "LlmTask", 0, 5L, Map.of("text", "hello"), Map.of("text", "response"), null, null, List.of("a"), 0.0, Instant.now(),
                    null, null));
            ledger.flush();
            AuditEntry signed = store.getEntries(conversationId, 0, 10).getFirst();
            assertNotNull(signed.agentSignature());

            var next = signingService.generateKey("default", agentId, 2, SignatureAlgorithm.ML_DSA_65);
            AgentConfiguration version2 = signing(oldKey.supersede(1_000L),
                    new AgentPublicKey(2, next.publicKeyB64(), 0, 0, false, "ML-DSA-65", null));
            when(agentStore.readIncludingDeleted(agentId, 2)).thenReturn(version2);
            when(agentStore.getNewestVersionIncludingDeleted(agentId)).thenReturn(2);

            assertEquals(1, ledger.eraseUser(userId).resealed());

            AuditEntry redacted = store.getEntries(conversationId, 0, 10).getFirst();
            assertNull(redacted.agentSignature());
            var marker = (Map<?, ?>) redacted.input().get(AuditLedgerService.REDACTION_MARKER_KEY);
            assertEquals(signed.agentSignature(), marker.get(AuditLedgerService.MARKER_ORIGINAL_AGENT_SIGNATURE));
            assertEquals(AuditVerificationStatus.AGENT_KEY_LEGACY, ledger.verifyEntry(redacted));
        } finally {
            ledger.shutdown();
        }
    }

    private static AgentConfiguration signing(AgentPublicKey... keys) {
        var config = new AgentConfiguration();
        var security = new SecurityConfig();
        security.setSignInterAgentMessages(true);
        config.setSecurity(security);
        var identity = new AgentIdentity();
        identity.setKeys(new ArrayList<>(List.of(keys)));
        config.setIdentity(identity);
        return config;
    }
}
