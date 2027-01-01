/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.rest;

import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.AuditRecoveryBudget;
import ai.labs.eddi.engine.audit.AuditVerificationStatus;
import ai.labs.eddi.engine.audit.IAuditStore;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.audit.model.AuditVerificationReport;
import ai.labs.eddi.engine.audit.model.AuditVerificationReport.ChainStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * How a verification sweep counts {@code AGENT_KEY_LEGACY}: an agent signature
 * that verified under a key the agent has superseded, or one below the minimum
 * signature algorithm in force. It is proven and old, so retiring a key or
 * raising the minimum must not turn an honest ledger red — and an auditor must
 * still be able to tell which entries they are.
 */
class RestAuditStoreLegacyKeyTest {

    private IAuditStore auditStore;
    private AuditLedgerService auditLedgerService;
    private RestAuditStore restAuditStore;

    @BeforeEach
    void setUp() {
        auditStore = mock(IAuditStore.class);
        auditLedgerService = mock(AuditLedgerService.class);
        when(auditLedgerService.isSigningEnabled()).thenReturn(true);
        when(auditLedgerService.newRecoveryBudget()).thenReturn(AuditRecoveryBudget.none());
        when(auditLedgerService.verifyEntry(any(), any())).thenReturn(AuditVerificationStatus.VALID);
        restAuditStore = new RestAuditStore(auditStore, auditLedgerService);
    }

    private static AuditEntry entryAt(String id, long sequence) {
        return new AuditEntry(id, "conv-1", "agent-1", 1, "user-1", "production", 0, "task-1", "test-type", 0, 42L,
                Map.of("userInput", "hello"), Map.of("output", List.of("world")), null, null, List.of("greet"), 0.0, Instant.now(),
                "v5:key-id:deadbeef", null, sequence);
    }

    @Test
    @DisplayName("a legacy-key signature is counted on its own: not valid, not invalid, not unproven")
    void aLegacyKeyIsItsOwnCount() {
        var legacy = entryAt("id-1", 0);
        var current = entryAt("id-2", 1);
        when(auditStore.getEntriesInChainOrder("conv-1", 0, 1000)).thenReturn(List.of(legacy, current));
        when(auditStore.countByConversation("conv-1")).thenReturn(2L);
        when(auditLedgerService.verifyEntry(eq(legacy), any())).thenReturn(AuditVerificationStatus.AGENT_KEY_LEGACY);

        AuditVerificationReport report = restAuditStore.verifyConversation("conv-1", 0, 1000);

        assertEquals(1, report.agentSignatureLegacy());
        assertEquals(1, report.valid(), "only the entry signed with the current key");
        assertEquals(0, report.invalid());
        assertEquals(0, report.agentSignatureUnproven());
        assertEquals(0, report.unsigned());
    }

    @Test
    @DisplayName("it is listed with the problems, so an auditor can tell which entries are old evidence")
    void aLegacyKeyIsListed() {
        var legacy = entryAt("id-1", 0);
        when(auditStore.getEntriesInChainOrder("conv-1", 0, 1000)).thenReturn(List.of(legacy));
        when(auditStore.countByConversation("conv-1")).thenReturn(1L);
        when(auditLedgerService.verifyEntry(eq(legacy), any())).thenReturn(AuditVerificationStatus.AGENT_KEY_LEGACY);

        AuditVerificationReport report = restAuditStore.verifyConversation("conv-1", 0, 1000);

        assertEquals(1, report.problems().size());
        assertEquals("id-1", report.problems().getFirst().entryId());
        assertEquals(AuditVerificationStatus.AGENT_KEY_LEGACY, report.problems().getFirst().status());
    }

    /**
     * The point of the status: raising the minimum, or retiring a key, on an honest
     * ledger leaves the sweep intact.
     */
    @Test
    @DisplayName("a ledger whose only finding is legacy keys is intact, and raises no tampering alarm")
    void legacyKeysDoNotDefeatIntact() {
        var legacy = entryAt("id-1", 0);
        when(auditStore.getEntriesInChainOrder("conv-1", 0, 1000)).thenReturn(List.of(legacy));
        when(auditStore.countByConversation("conv-1")).thenReturn(1L);
        when(auditLedgerService.verifyEntry(eq(legacy), any())).thenReturn(AuditVerificationStatus.AGENT_KEY_LEGACY);

        AuditVerificationReport report = restAuditStore.verifyConversation("conv-1", 0, 1000);

        assertEquals(ChainStatus.INTACT, report.chainStatus());
        assertTrue(report.intact());
        assertFalse(report.tamperingSuspected());
    }

    @Test
    @DisplayName("a revoked key next to a legacy one still defeats intact: only the legacy count is forgiven")
    void aRevokedKeyStillDefeatsIntact() {
        var legacy = entryAt("id-1", 0);
        var revoked = entryAt("id-2", 1);
        when(auditStore.getEntriesInChainOrder("conv-1", 0, 1000)).thenReturn(List.of(legacy, revoked));
        when(auditStore.countByConversation("conv-1")).thenReturn(2L);
        when(auditLedgerService.verifyEntry(eq(legacy), any())).thenReturn(AuditVerificationStatus.AGENT_KEY_LEGACY);
        when(auditLedgerService.verifyEntry(eq(revoked), any())).thenReturn(AuditVerificationStatus.AGENT_KEY_REVOKED);

        AuditVerificationReport report = restAuditStore.verifyConversation("conv-1", 0, 1000);

        assertEquals(1, report.agentSignatureLegacy());
        assertEquals(1, report.agentSignatureUnproven());
        assertFalse(report.intact());
    }

    @Test
    @DisplayName("a report built without the legacy count, as code written before it does, has none")
    void theOlderConstructorHasNoLegacyCount() {
        var report = new AuditVerificationReport("conversation", "conv-1", true, 1, 1, 0, 0, 0, 0, 0, ChainStatus.INTACT, List.of(), List.of(),
                List.of(), List.of(), Instant.now());

        assertEquals(0, report.agentSignatureLegacy());
        assertTrue(report.intact());
    }
}
