/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.attachments;

import java.sql.SQLException;
import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.hitl.tools.ApprovedCallScope;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalAttribution;
import ai.labs.eddi.engine.hitl.tools.SelfUngatingGuard.Protection;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.security.ResolutionPrincipal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer.Form;
import java.text.Normalizer;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import com.mongodb.MongoGridFSException;
import com.mongodb.MongoTimeoutException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link EgressGate}: which files of a conversation may leave the deployment.
 * Ids are 24-hex, so nothing passes for a null id.
 */
class EgressGateTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String OTHER_CONV = "64b7f0c2a1d3e4f5a6b7c8da";
    private static final String STRANGER_CONV = "64b7f0c2a1d3e4f5a6b7c8db";
    private static final String USER = "user-6560a1";
    private static final String STRANGER = "user-ffee01";

    private static final String PDF = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final String PNG = "6560a1b2c3d4e5f6a7b8c9d1";
    private static final String MINE_ELSEWHERE = "6560a1b2c3d4e5f6a7b8c9d2";
    private static final String THEIRS = "6560a1b2c3d4e5f6a7b8c9d3";
    private static final String TEAM_DOC = "6560a1b2c3d4e5f6a7b8c9d4";
    private static final String TEAM_VIEW = "6560a1b2c3d4e5f6a7b8c9d5";
    private static final String TEAM_KEY = "tenant-team-research";

    private static final byte[] PDF_BYTES = "%PDF-1.7 report".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PNG_BYTES = new byte[]{(byte) 0x89, 'P', 'N', 'G', 1, 2, 3};

    private static final MandatoryApprovalAttribution APPROVED = new MandatoryApprovalAttribution("approver-1", null,
            MandatoryApprovalAttribution.ActingAs.APPROVER);

    private static final EgressGate.Policy OPEN = new EgressGate.Policy(true, Set.of(), 5, 10_485_760L);

    private InMemoryAttachmentStore store;
    private IConversationMemory memory;
    private IConversationMemory.IWritableConversationStep step;
    private AuditLedgerService ledger;
    private boolean teamAllows;
    private EgressGate gate;

    @BeforeEach
    void setUp() {
        store = new InMemoryAttachmentStore().put(PDF, "report.pdf", "application/pdf", PDF_BYTES, CONV)
                .put(PNG, "chart.png", "image/png", PNG_BYTES, CONV)
                .put(MINE_ELSEWHERE, "notes.pdf", "application/pdf", PDF_BYTES, OTHER_CONV)
                .put(THEIRS, "contract.pdf", "application/pdf", PDF_BYTES, STRANGER_CONV)
                .put(TEAM_DOC, "handbook.pdf", "application/pdf", PDF_BYTES, OTHER_CONV)
                .putDerived(TEAM_VIEW, "handbook-figure.png", "image/png", TEAM_DOC, Derivation.Kind.IMAGE)
                .owner(MINE_ELSEWHERE, new OwnerRef(OwnerScope.CONVERSATION, OTHER_CONV, USER))
                .owner(THEIRS, new OwnerRef(OwnerScope.CONVERSATION, STRANGER_CONV, STRANGER))
                .owner(TEAM_DOC, new OwnerRef(OwnerScope.TEAM, TEAM_KEY, STRANGER));
        grant(MINE_ELSEWHERE);
        grant(THEIRS);
        grant(TEAM_DOC);

        memory = mock(IConversationMemory.class);
        step = mock(IConversationMemory.IWritableConversationStep.class);
        when(memory.getConversationId()).thenReturn(CONV);
        when(memory.getUserId()).thenReturn(USER);
        when(memory.getResolutionProvenance()).thenReturn(ResolutionPrincipal.Provenance.VERIFIED);
        when(memory.getAgentId()).thenReturn("agent-1");
        when(memory.getCurrentStep()).thenReturn(step);
        when(memory.getAgentToolApprovalsConfig()).thenReturn(gateOn());

        ledger = mock(AuditLedgerService.class);
        when(ledger.isEnabled()).thenReturn(true);
        teamAllows = false;
        gate = new EgressGate(store, teamKey -> teamAllows && TEAM_KEY.equals(teamKey), ledger, true);
    }

    private void grant(String ref) {
        try {
            store.grantAccess(ref, CONV);
        } catch (IAttachmentStore.AttachmentStoreException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ToolApprovalsConfig gateOn() {
        ToolApprovalsConfig config = new ToolApprovalsConfig();
        config.setRequireApproval(List.of("a2a:*"));
        return config;
    }

    /** Records a stored view of a root on the current step, as a tool would. */
    private void recordView(String viewRef, String fileName, String rootRef) {
        Attachment a = new Attachment("image/png", fileName, 7, viewRef);
        a.getMetadata().put(AttachmentSelector.META_DERIVED, "true");
        a.getMetadata().put(AttachmentSelector.META_ROOT, rootRef);
        doReturn(new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(a))).when(step).getData(MemoryKeys.ATTACHMENTS);
    }

    private static <T> T approved(Supplier<T> work) {
        return ApprovedCallScope.run(Protection.ofAgent("agent-1"), CONV, APPROVED, work);
    }

    private EgressGate.Outcome clearApproved(List<String> names, EgressGate.Policy policy) {
        return approved(() -> gate.clear(memory, null, names, policy));
    }

    private static String reasonOf(EgressGate.Outcome outcome) {
        return outcome.refused().get(0).reason();
    }

    @Nested
    @DisplayName("call-level conditions")
    class CallLevel {

        @Test
        @DisplayName("while the store does not list the files, none is \"not found\"")
        void storeAway() {
            IAttachmentStore spyStore = spy(store);
            gate = new EgressGate(spyStore, (TeamExternalShare) null, ledger, true);
            doThrow(new MongoTimeoutException("db:27017")).when(spyStore).listAccessible(any());
            assertEquals(EgressGate.Refusal.UNREACHABLE.text(), reasonOf(clearApproved(List.of("report.pdf"), OPEN)));
        }

        @Test
        @DisplayName("a listed file the store does not check or hand out: an outage and lost bytes are named, a refusal is not")
        void notHandedOut() throws Exception {
            List<String> report = List.of("report.pdf");
            var away = new IAttachmentStore.AttachmentStoreException("Failed", new SQLException("db"));
            var denied = new IAttachmentStore.AttachmentAccessDeniedException("no");
            for (Exception failure : List.of(away, denied)) {
                String expected = (failure == away ? EgressGate.Refusal.UNREACHABLE : EgressGate.Refusal.NOT_FOUND).text();
                IAttachmentStore metadata = spyGate();
                doThrow(failure).when(metadata).getMetadata(any(), any());
                assertEquals(expected, reasonOf(clearApproved(report, OPEN)));
                IAttachmentStore root = spyGate();
                doThrow(failure).when(root).rootOf(any(), any());
                assertEquals(expected, reasonOf(clearApproved(report, OPEN)));
                IAttachmentStore owner = spyGate();
                doThrow(failure).when(owner).ownerOf(any(), any());
                assertEquals(expected, reasonOf(clearApproved(report, OPEN)));
                IAttachmentStore bytes = spyGate();
                doThrow(failure).when(bytes).load(any(), any());
                assertEquals(expected, reasonOf(clearApproved(report, OPEN)));
            }
        }

        @Test
        @DisplayName("lost bytes are not a store to try again later")
        void lostBytes() throws Exception {
            doThrow(new MongoGridFSException("chunk")).when(spyGate()).load(any(), any());
            assertEquals(EgressGate.Refusal.DAMAGED.text(), reasonOf(clearApproved(List.of("report.pdf"), OPEN)));
        }

        @Test
        @DisplayName("a listed file above the memory guard is too large, not misspelled")
        void aboveTheMemoryGuard() throws Exception {
            doThrow(new IAttachmentStore.AttachmentTooLargeForMemoryException(28_038_701, 20_971_520)).when(spyGate()).load(any(), any());
            assertEquals(EgressGate.Refusal.TOO_LARGE_TO_LOAD.text(), reasonOf(clearApproved(List.of("report.pdf"), OPEN)));
        }

        private IAttachmentStore spyGate() {
            IAttachmentStore spyStore = spy(store);
            gate = new EgressGate(spyStore, (TeamExternalShare) null, ledger, true);
            return spyStore;
        }

        @Test
        @DisplayName("a cleared call hands over the stored bytes, in the order named")
        void clearsOwnFiles() {
            EgressGate.Outcome outcome = clearApproved(List.of("report.pdf", "chart.png"), OPEN);

            assertTrue(outcome.cleared(), outcome.refusalText());
            assertEquals(List.of("report.pdf", "chart.png"), outcome.files().stream().map(EgressGate.ClearedFile::displayName).toList());
            assertArrayEquals(PDF_BYTES, outcome.files().get(0).bytes());
            assertEquals("image/png", outcome.files().get(1).mimeType());
        }

        @Test
        @DisplayName("a part named as it was spelled before 6.8.0 (p.7–7) is the part now named p.7")
        void legacyPartSpelling() {
            Attachment part = new Attachment("application/pdf", "report.pdf — p.7", 7, PDF);
            part.getMetadata().put(AttachmentSelector.META_DERIVED, "true");
            part.getMetadata().put(AttachmentSelector.META_PAGES, "7-7");
            part.getMetadata().put(AttachmentSelector.META_ROOT, PDF);
            doReturn(new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(part))).when(step).getData(MemoryKeys.ATTACHMENTS);

            EgressGate.Outcome current = clearApproved(List.of("report.pdf — p.7"), OPEN);
            EgressGate.Outcome legacy = clearApproved(List.of("report.pdf — p.7–7"), OPEN);

            assertEquals(current.files().stream().map(EgressGate.ClearedFile::displayName).toList(),
                    legacy.files().stream().map(EgressGate.ClearedFile::displayName).toList());
            assertEquals(current.refused().stream().map(ShareResult.Refused::reason).toList(),
                    legacy.refused().stream().map(ShareResult.Refused::reason).toList());
            assertTrue(current.files().size() + current.refused().size() == 1, current.refusalText());
            assertFalse(legacy.refusalText() != null && legacy.refusalText().contains("not found"), legacy.refusalText());
        }

        @Test
        @DisplayName("a file whose name is stored decomposed is found under its composed name")
        void otherUnicodeSpelling() {
            store.put("65a1b2c3d4e5f60718293aff", Normalizer.normalize("Übung.pdf", Form.NFD), "application/pdf", PDF_BYTES, CONV);

            EgressGate.Outcome outcome = clearApproved(List.of("Übung.pdf"), OPEN);

            assertTrue(outcome.cleared(), outcome.refusalText());
            assertEquals(1, outcome.files().size());
        }

        @Test
        @DisplayName("without the designer's opt-in nothing is read and nothing is cleared")
        void noOptIn() {
            IAttachmentStore spyStore = spy(store);
            gate = new EgressGate(spyStore, (TeamExternalShare) null, ledger, true);

            EgressGate.Outcome outcome = clearApproved(List.of("report.pdf"), new EgressGate.Policy(false, Set.of(), 5, 1_000_000));

            assertFalse(outcome.cleared());
            assertEquals(EgressGate.Refusal.NOT_ALLOWED.text(), reasonOf(outcome));
            verifyNoInteractions(spyStore);
        }

        @Test
        @DisplayName("without an active approval gate the call is refused, even when approved")
        void noApprovalGate() {
            when(memory.getAgentToolApprovalsConfig()).thenReturn(null);

            EgressGate.Outcome outcome = clearApproved(List.of("report.pdf"), OPEN);

            assertEquals(EgressGate.Refusal.NO_APPROVAL_GATE.text(), reasonOf(outcome));
            assertFalse(gate.approvalConfigured(memory, null));
        }

        @Test
        @DisplayName("a task-level requireApproval alone is an active gate")
        void taskLevelGate() {
            when(memory.getAgentToolApprovalsConfig()).thenReturn(null);

            assertTrue(gate.approvalConfigured(memory, gateOn()));
        }

        @Test
        @DisplayName("with tool HITL switched off there is no approval to ask for")
        void hitlOff() {
            gate = new EgressGate(store, (TeamExternalShare) null, ledger, false);

            assertFalse(gate.approvalConfigured(memory, gateOn()));
            assertEquals(EgressGate.Refusal.NO_APPROVAL_GATE.text(), reasonOf(clearApproved(List.of("report.pdf"), OPEN)));
        }

        @Test
        @DisplayName("a call not running as an approved mandatory call sends nothing")
        void notApproved() {
            EgressGate.Outcome outside = gate.clear(memory, null, List.of("report.pdf"), OPEN);
            // Approved by the pattern gate only (no mandatory attribution): still not
            // enough.
            EgressGate.Outcome patternOnly = ApprovedCallScope.run(Protection.ofAgent("agent-1"), CONV, null,
                    () -> gate.clear(memory, null, List.of("report.pdf"), OPEN));

            assertEquals(EgressGate.Refusal.NOT_APPROVED.text(), reasonOf(outside));
            assertEquals(EgressGate.Refusal.NOT_APPROVED.text(), reasonOf(patternOnly));
            assertTrue(outside.files().isEmpty());
        }

        @Test
        @DisplayName("no store: refused as unavailable")
        void noStore() {
            gate = new EgressGate((IAttachmentStore) null, (TeamExternalShare) null, ledger, true);

            assertEquals(EgressGate.Refusal.UNAVAILABLE.text(), reasonOf(clearApproved(List.of("report.pdf"), OPEN)));
        }

        @Test
        @DisplayName("no names, or only blank ones: nothing to decide")
        void nothingNamed() {
            assertTrue(clearApproved(List.of(" ", ""), OPEN).refused().isEmpty());
            assertFalse(clearApproved(List.of(), OPEN).cleared());
        }
    }

    @Nested
    @DisplayName("names")
    class Names {

        @Test
        @DisplayName("a listing number does not name a file: the listing may have changed since the approval")
        void numbersAreNotNames() {
            EgressGate.Outcome outcome = clearApproved(List.of("1"), OPEN);

            assertEquals(EgressGate.Refusal.NOT_FOUND.text(), reasonOf(outcome));
        }

        @Test
        @DisplayName("a page range is refused, never widened to the whole file")
        void partsAreRefused() {
            EgressGate.Outcome outcome = clearApproved(List.of("report.pdf#p2-3"), OPEN);

            assertEquals(EgressGate.Refusal.PART.text(), reasonOf(outcome));
            assertTrue(outcome.files().isEmpty());
        }

        @Test
        @DisplayName("an unknown name is 'not found' and is echoed bounded")
        void unknown() {
            EgressGate.Outcome outcome = clearApproved(List.of("x".repeat(500)), OPEN);

            assertEquals(EgressGate.Refusal.NOT_FOUND.text(), reasonOf(outcome));
            assertTrue(outcome.refused().get(0).requestedName().length() <= AttachmentShareService.MAX_ECHO_CHARS + 1);
        }

        @Test
        @DisplayName("two files listed under one name are refused as ambiguous")
        void ambiguous() {
            store.put("6560a1b2c3d4e5f6a7b8c9e0", "report.pdf", "application/pdf", PDF_BYTES, CONV);

            assertEquals(EgressGate.Refusal.AMBIGUOUS.text(), reasonOf(clearApproved(List.of("report.pdf"), OPEN)));
        }

        @Test
        @DisplayName("the same file named twice is sent once")
        void duplicates() {
            EgressGate.Outcome outcome = clearApproved(List.of("report.pdf", " report.pdf "), OPEN);

            assertEquals(1, outcome.files().size());
        }
    }

    @Nested
    @DisplayName("files of a refused turn")
    class Withheld {

        private static final String SLICE = "6560a1b2c3d4e5f6a7b8c9ef";

        /**
         * An earlier, refused turn named a view of the report by its bare reference.
         */
        @BeforeEach
        void refusedView() {
            store = spy(store.putDerived(SLICE, "slice.pdf", "application/pdf", PDF, Derivation.Kind.TEXT_PART));
            gate = new EgressGate(store, teamKey -> false, ledger, true);
            var refused = new ConversationMemory(CONV, "agent-1", 1, USER);
            refused.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                    List.of(new Attachment("application/pdf", "slice.pdf", 1, SLICE))));
            refused.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "t", true));
            refused.startNextStep();
            var previous = refused.getPreviousSteps();
            when(memory.getPreviousSteps()).thenReturn(previous);
        }

        @Test
        @DisplayName("the store cannot say what the refused reference is a view of: no file leaves, and none is loaded")
        void unresolvedSendsNothing() throws Exception {
            doThrow(new IAttachmentStore.AttachmentStoreException("down")).when(store).rootOf(eq(SLICE), any());

            for (String name : List.of("report.pdf", "chart.png")) {
                EgressGate.Outcome outcome = clearApproved(List.of(name), OPEN);
                assertFalse(outcome.cleared());
                assertEquals(EgressGate.Refusal.WITHHELD_UNKNOWN.text(), reasonOf(outcome));
            }
            verify(store, never()).load(any(), any());
        }

        @Test
        @DisplayName("the store answers: the refused view's root stays, another file leaves")
        void resolvedWithholdsTheRootOnly() {
            assertEquals(EgressGate.Refusal.NOT_FOUND.text(), reasonOf(clearApproved(List.of("report.pdf"), OPEN)));
            assertTrue(clearApproved(List.of("chart.png"), OPEN).cleared());
        }
    }

    @Nested
    @DisplayName("owners, evaluated on the root")
    class Owners {

        @Test
        @DisplayName("a file of another conversation of the same user may leave")
        void sameUserElsewhere() {
            assertTrue(clearApproved(List.of("notes.pdf"), OPEN).cleared());
        }

        @Test
        @DisplayName("a file another user owns never leaves, even granted to this conversation")
        void otherUser() {
            EgressGate.Outcome outcome = clearApproved(List.of("contract.pdf"), OPEN);

            assertEquals(EgressGate.Refusal.OTHER_OWNER.text(), reasonOf(outcome));
        }

        @Test
        @DisplayName("an anonymous conversation sends only its own files")
        void anonymous() {
            when(memory.getUserId()).thenReturn(null);

            assertTrue(clearApproved(List.of("report.pdf"), OPEN).cleared());
            assertEquals(EgressGate.Refusal.OTHER_OWNER.text(), reasonOf(clearApproved(List.of("notes.pdf"), OPEN)));
        }

        @Test
        @DisplayName("a self-asserted user id is not 'the same user': only the conversation's own files may leave")
        void selfAssertedUser() {
            when(memory.getResolutionProvenance()).thenReturn(ResolutionPrincipal.Provenance.SELF_ASSERTED);

            assertTrue(clearApproved(List.of("report.pdf"), OPEN).cleared());
            assertEquals(EgressGate.Refusal.OTHER_OWNER.text(), reasonOf(clearApproved(List.of("notes.pdf"), OPEN)));
        }

        @Test
        @DisplayName("a team file is refused while the team does not allow external sharing")
        void teamRootRefused() {
            EgressGate.Outcome outcome = clearApproved(List.of("handbook.pdf"), OPEN);

            assertEquals(EgressGate.Refusal.TEAM.text(), reasonOf(outcome));
        }

        @Test
        @DisplayName("a stored view of a team file is a team file")
        void teamViewRefused() {
            recordView(TEAM_VIEW, "handbook-figure.png", TEAM_DOC);

            EgressGate.Outcome outcome = clearApproved(List.of("handbook-figure.png"), OPEN);

            assertEquals(EgressGate.Refusal.TEAM.text(), reasonOf(outcome));
        }

        @Test
        @DisplayName("a team that allows external sharing lets its file and its views go")
        void teamAllowed() {
            teamAllows = true;
            recordView(TEAM_VIEW, "handbook-figure.png", TEAM_DOC);

            assertTrue(clearApproved(List.of("handbook.pdf", "handbook-figure.png"), OPEN).cleared());
        }

        @Test
        @DisplayName("no team setting at all refuses every team file")
        void noTeamSetting() {
            gate = new EgressGate(store, (TeamExternalShare) null, ledger, true);

            assertEquals(EgressGate.Refusal.TEAM.text(), reasonOf(clearApproved(List.of("handbook.pdf"), OPEN)));
        }

        @Test
        @DisplayName("a personal-library file is the user's own; another user's is not")
        void userScope() {
            assertEquals(null, gate.ownerRule(new OwnerRef(OwnerScope.USER, "space-1", USER), CONV, USER));
            assertEquals(EgressGate.Refusal.OTHER_OWNER, gate.ownerRule(new OwnerRef(OwnerScope.USER, "space-2", STRANGER), CONV, USER));
            assertEquals(EgressGate.Refusal.OTHER_OWNER, gate.ownerRule(null, CONV, USER));
        }
    }

    @Nested
    @DisplayName("limits — one refusal refuses the call")
    class Limits {

        @Test
        @DisplayName("a type the peer does not take refuses the call, and no bytes are loaded")
        void mimeType() throws Exception {
            IAttachmentStore spyStore = spy(store);
            gate = new EgressGate(spyStore, (TeamExternalShare) null, ledger, true);

            EgressGate.Outcome outcome = clearApproved(List.of("report.pdf", "chart.png"),
                    new EgressGate.Policy(true, Set.of("Application/PDF"), 5, 1_000_000));

            assertFalse(outcome.cleared());
            assertTrue(outcome.files().isEmpty());
            assertEquals("chart.png", outcome.refused().get(0).requestedName());
            assertEquals(EgressGate.Refusal.MIME_TYPE.text(), reasonOf(outcome));
            verify(spyStore, never()).load(anyString(), anyString());
        }

        @Test
        @DisplayName("more files than the cap")
        void tooMany() {
            EgressGate.Outcome outcome = clearApproved(List.of("report.pdf", "chart.png"), new EgressGate.Policy(true, Set.of(), 1, 1_000_000));

            assertEquals(EgressGate.Refusal.TOO_MANY.text(), reasonOf(outcome));
        }

        @Test
        @DisplayName("more bytes than the cap, all files together")
        void tooLarge() {
            long justBelowBoth = PDF_BYTES.length + PNG_BYTES.length - 1;
            EgressGate.Outcome outcome = clearApproved(List.of("report.pdf", "chart.png"),
                    new EgressGate.Policy(true, Set.of(), 5, justBelowBoth));

            assertEquals(EgressGate.Refusal.TOO_LARGE.text(), reasonOf(outcome));
            assertTrue(clearApproved(List.of("report.pdf", "chart.png"), new EgressGate.Policy(true, Set.of(), 5, justBelowBoth + 1))
                    .cleared());
        }
    }

    @Nested
    @DisplayName("audit")
    class Audit {

        @Test
        @DisplayName("an egress is recorded with destination, types, sizes and approver — no names, refs or bytes")
        void recorded() {
            EgressGate.Outcome outcome = clearApproved(List.of("report.pdf"), OPEN);
            approved(() -> {
                gate.recordSent(memory, outcome, "a2a", "https://peer.example.com/a2a");
                return null;
            });

            ArgumentCaptor<AuditEntry> captor = ArgumentCaptor.forClass(AuditEntry.class);
            verify(ledger).submit(captor.capture());
            AuditEntry entry = captor.getValue();
            assertEquals(EgressGate.AUDIT_TASK_ID, entry.taskId());
            assertEquals(CONV, entry.conversationId());
            Map<String, Object> output = entry.output();
            assertEquals("https://peer.example.com/a2a", output.get("destination"));
            assertEquals("approver-1", output.get("approvedBy"));
            assertEquals("APPROVER", output.get("actingAs"));
            String flat = String.valueOf(output);
            assertFalse(flat.contains("report.pdf"), flat);
            assertFalse(flat.contains(PDF), flat);
        }

        @Test
        @DisplayName("nothing cleared, nothing recorded")
        void nothingRecorded() {
            gate.recordSent(memory, new EgressGate.Outcome(List.of(), List.of()), "a2a", "x");

            verify(ledger, never()).submit(any());
        }
    }

    @Test
    @DisplayName("filesNamed: the file each name stands for now, and nothing for a name that is not exactly one file")
    void filesNamed() throws Exception {
        assertEquals(List.of(PDF, "", PNG), gate.filesNamed(memory, List.of("report.pdf", "missing.pdf", "chart.png")));

        String replacement = "6560a1b2c3d4e5f6a7b8c9e0";
        store.delete(PDF, CONV);
        store.put(replacement, "report.pdf", "application/pdf", PDF_BYTES, CONV);
        assertEquals(List.of(replacement), gate.filesNamed(memory, List.of("report.pdf")), "the same name and bytes, another file");

        assertEquals(List.of(), gate.filesNamed(memory, null));
        assertEquals(List.of(""), gate.filesNamed(null, List.of("report.pdf")));
        assertEquals(List.of(""), new EgressGate(null, k -> false, ledger, true).filesNamed(memory, List.of("report.pdf")));
    }
}
