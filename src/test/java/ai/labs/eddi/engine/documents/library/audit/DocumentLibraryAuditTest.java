/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.audit;

import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit.DeletionReason;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit.Event;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit.Surface;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalAttribution;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalAttribution.ActingAs;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DocumentLibraryAuditTest {

    private static final String TEAM = "team:engineering";
    private static final String REF = "6650aa11bb22cc33dd44ee55";

    private AuditLedgerService ledger;
    private DocumentLibraryAudit audit;

    @BeforeEach
    void setUp() {
        ledger = mock(AuditLedgerService.class);
        when(ledger.isEnabled()).thenReturn(true);
        when(ledger.pseudonymOf(any())).thenAnswer(inv -> "pseudo:" + Integer.toHexString(inv.getArgument(0, String.class).hashCode()));
        audit = new DocumentLibraryAudit(ledger);
    }

    private AuditEntry recorded() {
        ArgumentCaptor<AuditEntry> captor = ArgumentCaptor.forClass(AuditEntry.class);
        verify(ledger).submit(captor.capture());
        return captor.getValue();
    }

    private void assertConversationless(AuditEntry entry, String actor, Event event) {
        assertNull(entry.conversationId());
        assertNull(entry.agentId());
        assertEquals(actor, entry.userId(), "the actor is the entry's userId, which erasure pseudonymises");
        assertEquals(DocumentLibraryAudit.TASK_ID, entry.taskId());
        assertEquals(event.action(), entry.input().get("action"));
        assertEquals(List.of(event.action()), entry.actions());
        assertEquals(AuditEntry.UNSEQUENCED, entry.sequence());
    }

    private void assertNoRawRef(AuditEntry entry) {
        assertFalse(String.valueOf(entry.output()).contains(REF), "the storage reference never enters the ledger");
    }

    @Test
    void added_byTheUser_recordsTeamDocumentAndActingAs() {
        audit.added("alice", Surface.TOOL, TEAM, REF, new MandatoryApprovalAttribution("alice", null, ActingAs.USER));
        AuditEntry entry = recorded();
        assertConversationless(entry, "alice", Event.ADDED);
        assertEquals(TEAM, entry.output().get("team"));
        assertEquals(DocumentLibraryAudit.documentId(REF), entry.output().get("documentId"));
        assertEquals("USER", entry.output().get("actingAs"));
        assertFalse(entry.output().containsKey("onBehalfOf"));
        assertEquals("tool", entry.output().get("surface"));
        assertNoRawRef(entry);
    }

    @Test
    void added_byAnAdminOnBehalf_pseudonymisesTheUser() {
        audit.added("alice", Surface.TOOL, TEAM, REF, new MandatoryApprovalAttribution("root-admin", "alice", ActingAs.ADMIN_ON_BEHALF));
        AuditEntry entry = recorded();
        assertConversationless(entry, "alice", Event.ADDED);
        assertEquals("ADMIN_ON_BEHALF", entry.output().get("actingAs"));
        assertEquals(ledger.pseudonymOf("root-admin"), entry.output().get("approvedBy"), "the administrator is on record");
        assertFalse(String.valueOf(entry.output()).contains("root-admin"), "as a pseudonym");
        assertEquals(ledger.pseudonymOf("alice"), entry.output().get("onBehalfOf"));
        assertFalse(String.valueOf(entry.output()).contains("alice"), "the user approved for never appears raw");
    }

    @Test
    void searched_carriesNoQueryText() {
        audit.searched("alice", Surface.TOOL, TEAM, 3);
        AuditEntry entry = recorded();
        assertConversationless(entry, "alice", Event.SEARCHED);
        assertEquals(3, entry.output().get("matched"));
        assertEquals(Set.of("surface", "team", "matched"), entry.output().keySet(),
                "a search record holds the count, never the query");
    }

    @Test
    void everyOtherEvent_isRecorded() {
        check(Event.OPENED, a -> a.opened("alice", Surface.TOOL, TEAM, REF));
        check(Event.SHARED_ONWARD, a -> a.sharedOnward("alice", Surface.TOOL, TEAM, REF, "agent-2"));
        check(Event.DOWNLOADED, a -> a.downloaded("alice", Surface.REST, TEAM, REF));
        check(Event.REMOVED, a -> a.removed("alice", Surface.REST, TEAM, REF));
        check(Event.RESTORED, a -> a.restored("alice", Surface.REST, TEAM, REF));
        check(Event.MOVED, a -> a.moved("alice", Surface.REST, TEAM, "team:ops", REF));
        check(Event.EXPIRED, a -> a.expired(TEAM, REF));
        check(Event.DELETED, a -> a.deleted(TEAM, REF, DeletionReason.CONTRIBUTOR_ERASED));
        check(Event.CONTRIBUTOR_PSEUDONYMIZED, a -> a.contributorPseudonymized(TEAM, REF));
        check(Event.ORPHANED, a -> a.orphaned(TEAM));
        check(Event.RETURNED, a -> a.returned(TEAM));
        check(Event.SETTINGS_CHANGED, a -> a.settingsChanged("root-admin", Surface.REST, TEAM));
    }

    private void check(Event event, Consumer<DocumentLibraryAudit> action) {
        AuditLedgerService own = mock(AuditLedgerService.class);
        when(own.isEnabled()).thenReturn(true);
        action.accept(new DocumentLibraryAudit(own));
        ArgumentCaptor<AuditEntry> captor = ArgumentCaptor.forClass(AuditEntry.class);
        verify(own).submit(captor.capture());
        AuditEntry entry = captor.getValue();
        assertEquals(event.action(), entry.input().get("action"), event.name());
        assertFalse(String.valueOf(entry.output()).contains(REF), event.name());
        assertTrue(entry.output().containsKey("team"), event.name());
    }

    @Test
    void aDeletionByTheSystem_saysWhy_andNamesNobody() {
        audit.deleted(TEAM, REF, DeletionReason.ORPHANED);
        AuditEntry entry = recorded();
        assertConversationless(entry, "system:document-library", Event.DELETED);
        assertEquals("orphaned", entry.output().get("reason"));
        assertEquals("system", entry.output().get("surface"));
    }

    @Test
    void moved_namesBothTeams() {
        audit.moved("alice", Surface.REST, TEAM, "team:ops", REF);
        AuditEntry entry = recorded();
        assertEquals(TEAM, entry.output().get("team"));
        assertEquals("team:ops", entry.output().get("toTeam"));
    }

    @Test
    void disabledLedger_writesNothing() {
        when(ledger.isEnabled()).thenReturn(false);
        audit.opened("alice", Surface.TOOL, TEAM, REF);
        verify(ledger, never()).submit(any());
    }

    @Test
    void ledgerFailure_neverFailsTheOperation() {
        when(ledger.submit(any())).thenThrow(new IllegalStateException("down"));
        assertDoesNotThrow(() -> audit.opened("alice", Surface.TOOL, TEAM, REF));
        assertDoesNotThrow(() -> new DocumentLibraryAudit((AuditLedgerService) null).opened("alice", Surface.TOOL, TEAM, REF));
    }

    @Test
    void aRecordTheLedgerDoesNotTake_isCounted() {
        var registry = new SimpleMeterRegistry();
        var counted = new DocumentLibraryAudit(ledger, registry);
        when(ledger.submit(any())).thenReturn(true);
        counted.opened("alice", Surface.TOOL, TEAM, REF);
        assertEquals(0.0, registry.counter("eddi.document.library.audit.lost").count());

        when(ledger.submit(any())).thenReturn(false);
        counted.opened("alice", Surface.TOOL, TEAM, REF);
        when(ledger.submit(any())).thenThrow(new IllegalStateException("down"));
        counted.opened("alice", Surface.TOOL, TEAM, REF);
        assertEquals(2.0, registry.counter("eddi.document.library.audit.lost").count());
    }

    @Test
    void documentId_isStableAndNotTheRef() {
        assertEquals(DocumentLibraryAudit.documentId(REF), DocumentLibraryAudit.documentId(REF));
        assertEquals(32, DocumentLibraryAudit.documentId(REF).length());
        assertFalse(DocumentLibraryAudit.documentId(REF).contains(REF));
    }
}
