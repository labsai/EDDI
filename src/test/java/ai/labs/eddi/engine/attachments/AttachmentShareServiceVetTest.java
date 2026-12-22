/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.attachments;

import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WP-7.5: {@link AttachmentShareService#vet} applies the rules of {@code share}
 * without granting, counting, metering or auditing, and
 * {@link AttachmentShareService#recordDelivered} does the counting, metering
 * and auditing for what was delivered.
 */
@DisplayName("AttachmentShareService — vet and recordDelivered")
class AttachmentShareServiceVetTest {

    private static final String SOURCE = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String GROUP_CONVERSATION = "64b7f0c2a1d3e4f5a6b7c8da";
    private static final String STRANGER = "64b7f0c2a1d3e4f5a6b7c8db";
    private static final String REF_PDF = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final String REF_PNG = "6560a1b2c3d4e5f6a7b8c9d1";
    private static final String REF_FOREIGN = "6560a1b2c3d4e5f6a7b8c9d3";

    private InMemoryAttachmentStore store;
    private SimpleMeterRegistry registry;
    private AuditLedgerService ledger;
    private AttachmentShareService service;
    private ConversationListing listing;

    @BeforeEach
    void setUp() {
        store = spy(new InMemoryAttachmentStore()
                .put(REF_PDF, "report.pdf", "application/pdf", 1200, SOURCE)
                .put(REF_PNG, "chart.png", "image/png", 300, SOURCE)
                .put(REF_FOREIGN, "secret.pdf", "application/pdf", 99, STRANGER));
        registry = new SimpleMeterRegistry();
        ledger = mock(AuditLedgerService.class);
        when(ledger.isEnabled()).thenReturn(true);
        service = new AttachmentShareService(store, registry, ledger);
        listing = ConversationListing.of(SOURCE, store, Set.of(), List.of());
    }

    private double sharedCount() {
        var c = registry.find(AttachmentShareService.SHARED_METER).tag("path", "group_delegation").counter();
        return c == null ? 0 : c.count();
    }

    @Test
    @DisplayName("vet admits listed files and grants, counts, meters and audits nothing")
    void vetGrantsNothing() throws Exception {
        TurnCounter turn = TurnCounter.local();
        var policy = new SharePolicy(5, 5, 3, 0, Set.of(), turn);

        ShareResult result = service.vet(SOURCE, listing, List.of(AttachmentSelector.wholeFile(REF_PDF)), ShareReason.GROUP_DELEGATION,
                policy);

        assertEquals(1, result.shared().size());
        assertEquals("report.pdf", result.shared().get(0).fileName());
        verify(store, never()).grantAccess(anyString(), anyString());
        verify(ledger, never()).submit(any());
        assertEquals(0, turn.get());
        assertEquals(0, sharedCount());
    }

    @Test
    @DisplayName("vet keeps every refusal of share: a file outside the listing, the depth limit, the per-call and per-turn caps")
    void vetKeepsTheRules() {
        var refusedForeign = service.vet(SOURCE, listing, List.of(AttachmentSelector.wholeFile(REF_FOREIGN)), ShareReason.GROUP_DELEGATION,
                new SharePolicy(5, 5, 3, 0, Set.of(), null));
        assertTrue(refusedForeign.shared().isEmpty());

        var atDepth = service.vet(SOURCE, listing, List.of(AttachmentSelector.wholeFile(REF_PDF)), ShareReason.GROUP_DELEGATION,
                new SharePolicy(5, 5, 1, 1, Set.of(), null));
        assertTrue(atDepth.shared().isEmpty());
        assertEquals("files cannot be passed on any further from here", atDepth.refused().get(0).reason());

        var both = List.of(AttachmentSelector.wholeFile(REF_PDF), AttachmentSelector.wholeFile(REF_PNG));
        var perCall = service.vet(SOURCE, listing, both, ShareReason.GROUP_DELEGATION, new SharePolicy(1, 5, 3, 0, Set.of(), null));
        assertEquals(1, perCall.shared().size());
        assertEquals("too many files for one share", perCall.refused().get(0).reason());

        // Nothing counted yet, so the call's own vetted files count against the turn.
        var perTurn = service.vet(SOURCE, listing, both, ShareReason.GROUP_DELEGATION, new SharePolicy(5, 1, 3, 0, Set.of(), null));
        assertEquals(1, perTurn.shared().size());
        assertEquals("too many files shared this turn", perTurn.refused().get(0).reason());
    }

    @Test
    @DisplayName("recordDelivered counts the turn, meters under group_delegation and audits each file against the group conversation")
    void recordDeliveredAccounts() {
        TurnCounter turn = TurnCounter.local();
        var policy = new SharePolicy(5, 5, 3, 0, Set.of(), turn);
        var vetted = service.vet(SOURCE, listing, List.of(AttachmentSelector.wholeFile(REF_PDF), AttachmentSelector.wholeFile(REF_PNG)),
                ShareReason.GROUP_DELEGATION, policy);

        service.recordDelivered(SOURCE, GROUP_CONVERSATION, ShareReason.GROUP_DELEGATION, vetted.shared(), policy,
                new ShareParties("user-1", "agent-a", 1, null, null));

        assertEquals(2, turn.get());
        assertEquals(2, sharedCount());
        ArgumentCaptor<AuditEntry> entries = ArgumentCaptor.forClass(AuditEntry.class);
        verify(ledger, times(2)).submit(entries.capture());
        assertEquals(GROUP_CONVERSATION, entries.getValue().output().get("targetConversationId"));
        assertEquals("GROUP_DELEGATION", entries.getValue().output().get("reason"));
        assertEquals(SOURCE, entries.getValue().conversationId());
    }
}
