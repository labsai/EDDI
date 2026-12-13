/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit;

import ai.labs.eddi.engine.audit.model.AuditEntry;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The ledger as the record of erasures that predate the erased-subject table:
 * every erasure wrote a {@code GDPR_ERASURE} compliance entry under the
 * person's pseudonym, and {@link AuditLedgerService#lastRecordedErasure} finds
 * it again from the raw id.
 */
@DisplayName("AuditLedgerService — the erasure a compliance entry recorded")
class AuditLedgerErasureRecordTest {

    private static final Instant ERASED = Instant.parse("2026-10-01T08:00:00Z");

    private IAuditStore auditStore;

    @BeforeEach
    void setUp() {
        auditStore = mock(IAuditStore.class);
        when(auditStore.getEntriesByTask(anyString(), anyString(), anyInt(), anyInt())).thenReturn(List.of());
    }

    private AuditLedgerService ledger(Optional<String> hmacKey) {
        var service = new AuditLedgerService(auditStore, true, 60, hmacKey, "deadletter.jsonl", false, "default",
                AuditLedgerService.DEFAULT_MAX_QUEUE_SIZE, true, 500, new SimpleMeterRegistry(), null, null, new ObjectMapper());
        // builds the keyring from the key given
        service.init();
        return service;
    }

    private static AuditEntry compliance(String pseudonym, String eventType, Instant at) {
        return new AuditEntry("id-" + eventType + at.toEpochMilli(), null, null, null, pseudonym, null, 0, AuditLedgerService.COMPLIANCE_TASK_ID,
                "compliance", 0, 0, Map.of("eventType", eventType), Map.of("pseudonym", pseudonym), null, null, List.of(eventType), 0.0, at,
                null, null);
    }

    @Test
    @DisplayName("an erasure entry filed under the unkeyed pseudonym of an earlier release is found from the raw id")
    void findsAnEntryUnderTheUnkeyedPseudonym() {
        String pseudonym = AuditHmac.pseudonymFor("bob");
        when(auditStore.getEntriesByTask(eq(AuditLedgerService.COMPLIANCE_TASK_ID), eq(pseudonym), eq(0), anyInt()))
                // newest first: an export after the erasure, the erasure, an earlier one
                .thenReturn(List.of(compliance(pseudonym, "GDPR_EXPORT", ERASED.plusSeconds(60)),
                        compliance(pseudonym, AuditLedgerService.GDPR_ERASURE_EVENT, ERASED),
                        compliance(pseudonym, AuditLedgerService.GDPR_ERASURE_EVENT, ERASED.minusSeconds(3600))));

        assertEquals(Optional.of(ERASED), ledger(Optional.empty()).lastRecordedErasure("bob", null));
        // never asked under the raw id: the entry was not filed under it
        verify(auditStore, never()).getEntriesByTask(anyString(), eq("bob"), anyInt(), anyInt());
    }

    @Test
    @DisplayName("the keyed pseudonym and a pseudonym the caller names are searched too, and the latest erasure wins")
    void searchesEveryPseudonym() {
        AuditLedgerService signing = ledger(Optional.of("master-key-for-the-audit-ledger-0123456789"));
        String keyed = signing.pseudonymOf("bob");
        assertTrue(keyed.startsWith(AuditHmac.KEYED_PSEUDONYM_PREFIX), keyed);
        String salted = "gdpr-erased:s1:bob";
        when(auditStore.getEntriesByTask(eq(AuditLedgerService.COMPLIANCE_TASK_ID), eq(keyed), eq(0), anyInt()))
                .thenReturn(List.of(compliance(keyed, AuditLedgerService.GDPR_ERASURE_EVENT, ERASED)));
        when(auditStore.getEntriesByTask(eq(AuditLedgerService.COMPLIANCE_TASK_ID), eq(salted), eq(0), anyInt()))
                .thenReturn(List.of(compliance(salted, AuditLedgerService.GDPR_ERASURE_EVENT, ERASED.plusSeconds(5))));

        assertEquals(Optional.of(ERASED.plusSeconds(5)), signing.lastRecordedErasure("bob", List.of(salted)));
        assertEquals(Optional.of(ERASED), signing.lastRecordedErasure("bob", null));
    }

    @Test
    @DisplayName("compliance entries that record no erasure are not one, however many there are")
    void otherComplianceEntriesAreNotAnErasure() {
        String pseudonym = AuditHmac.pseudonymFor("carol");
        List<AuditEntry> page = new ArrayList<>();
        for (int i = 0; i < AuditLedgerService.ERASURE_LOOKUP_PAGE_SIZE; i++) {
            page.add(compliance(pseudonym, "GDPR_EXPORT", ERASED.plusSeconds(i)));
        }
        when(auditStore.getEntriesByTask(eq(AuditLedgerService.COMPLIANCE_TASK_ID), eq(pseudonym), eq(0), anyInt())).thenReturn(page);
        // the erasure is on the second page
        when(auditStore.getEntriesByTask(eq(AuditLedgerService.COMPLIANCE_TASK_ID), eq(pseudonym), eq(AuditLedgerService.ERASURE_LOOKUP_PAGE_SIZE),
                anyInt())).thenReturn(List.of(compliance(pseudonym, AuditLedgerService.GDPR_ERASURE_EVENT, ERASED.minusSeconds(1))));

        assertEquals(Optional.of(ERASED.minusSeconds(1)), ledger(Optional.empty()).lastRecordedErasure("carol", null));
        assertEquals(Optional.empty(), ledger(Optional.empty()).lastRecordedErasure("dave", null));
        assertEquals(Optional.empty(), ledger(Optional.empty()).lastRecordedErasure(null, null));
    }

    @Test
    @DisplayName("an entry the store returns for another pseudonym is not this person's erasure")
    void anotherPersonsEntryIsNotCounted() {
        String pseudonym = AuditHmac.pseudonymFor("bob");
        when(auditStore.getEntriesByTask(eq(AuditLedgerService.COMPLIANCE_TASK_ID), eq(pseudonym), eq(0), anyInt()))
                .thenReturn(List.of(compliance(AuditHmac.pseudonymFor("mallory"), AuditLedgerService.GDPR_ERASURE_EVENT, ERASED)));

        assertEquals(Optional.empty(), ledger(Optional.empty()).lastRecordedErasure("bob", null));
    }

    @Test
    @DisplayName("a store that cannot be read is an unknown answer, not 'never erased'")
    void storeFailurePropagates() {
        when(auditStore.getEntriesByTask(anyString(), anyString(), anyInt(), anyInt())).thenThrow(new IllegalStateException("store down"));

        assertThrows(IllegalStateException.class, () -> ledger(Optional.empty()).lastRecordedErasure("bob", null));
    }

    @Test
    @DisplayName("a search that reaches the scan bound with every page full is unknown, not 'never erased'")
    void exhaustedScanBoundIsUnknown() {
        String pseudonym = AuditHmac.pseudonymFor("erin");
        List<AuditEntry> full = new ArrayList<>();
        for (int i = 0; i < AuditLedgerService.ERASURE_LOOKUP_PAGE_SIZE; i++) {
            full.add(compliance(pseudonym, "GDPR_EXPORT", ERASED.plusSeconds(i)));
        }
        when(auditStore.getEntriesByTask(eq(AuditLedgerService.COMPLIANCE_TASK_ID), eq(pseudonym), anyInt(), anyInt())).thenReturn(full);

        assertThrows(IllegalStateException.class, () -> ledger(Optional.empty()).lastRecordedErasure("erin", null));
    }
}
