/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal.handoff;

import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.GroupWorkspace;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.AcceptPolicy;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.AcceptRule;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.GroupHandoffConfig;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.HandoffTarget;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.IntakeMode;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskItem;
import ai.labs.eddi.configs.groups.model.WorkspaceHandoffs.HandoffDocument;
import ai.labs.eddi.configs.groups.model.WorkspaceHandoffs.HandoffOrigin;
import ai.labs.eddi.configs.groups.model.WorkspaceHandoffs.SourceKind;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.LibraryMeta;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.documents.job.DocumentProcessing.Phase;
import ai.labs.eddi.engine.documents.job.DocumentProcessing.Status;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit.Surface;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.Caller;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import ai.labs.eddi.engine.documents.library.QualifiedName;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit.Surface;
import ai.labs.eddi.engine.documents.library.team.TeamSpace;
import ai.labs.eddi.engine.hitl.tools.ApprovedCallScope;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalAttribution;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalAttribution.ActingAs;
import ai.labs.eddi.engine.hitl.tools.SelfUngatingGuard.Protection;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.security.ResolutionPrincipal.Provenance;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import ai.labs.eddi.modules.llm.tools.impl.TeamHandoffFiles;
import ai.labs.eddi.modules.llm.tools.impl.TeamHandoffTool;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WP-7.4 end to end, below the provider: {@code handoff_to_team} with files,
 * the real library service on an in-memory attachment store, the real handoff
 * pipeline on a workspace store that serializes like a database. Every branch:
 * confirmed and added; no confirmation; a target that takes no files; a handoff
 * refused before anything moves; a missing file; too many files.
 */
@DisplayName("handoff_to_team — files through the team library")
class TeamHandoffAttachmentsTest {

    static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    static final String AGENT = "6560a1b2c3d4e5f6a7b8ca01";
    static final String FILE = "6560a1b2c3d4e5f6a7b8c9d0";
    static final String FILE_2 = "6560a1b2c3d4e5f6a7b8c9d1";
    static final String TARGET = "target-group";
    static final String OTHER = "other-group";
    static final TeamSpace ENG = TeamSpace.parse("team:engineering").orElseThrow();

    InMemoryAttachmentStore store;
    AuditLedgerService ledger;
    DocumentLibraryService library;
    ConversationMemory memory;
    HandoffFakes.WorkspaceStore workspaces;
    TeamHandoffService service;
    AcceptPolicy accept;
    List<HandoffTarget> targets;
    /** Whether the user is a member of the receiving team when the call runs. */
    boolean member = true;
    /** The roots the approval was pinned to; {@code null}: to none. */
    Set<String> pinnedRoots = Set.of(FILE);

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        store = new InMemoryAttachmentStore().put(FILE, "handbook.pdf", "application/pdf", 1200, CONV);
        ledger = mock(AuditLedgerService.class);
        when(ledger.isEnabled()).thenReturn(true);
        library = new DocumentLibraryService(store, new SimpleMeterRegistry()).withAudit(new DocumentLibraryAudit(ledger));
        memory = new ConversationMemory(CONV, AGENT, 1, "alice");
        memory.setResolutionProvenance(Provenance.VERIFIED);
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                List.of(new Attachment("application/pdf", "handbook.pdf", 1200, FILE))));

        workspaces = new HandoffFakes.WorkspaceStore();
        IAgentGroupStore groupStore = mock(IAgentGroupStore.class);
        when(groupStore.getCurrentResourceId(any())).thenAnswer(inv -> resourceId(inv.getArgument(0)));
        accept = new AcceptPolicy(List.of(new AcceptRule("agent:" + AGENT, IntakeMode.AUTO, null)), 0, 0);
        when(groupStore.read(any(), any())).thenAnswer(inv -> {
            var config = new AgentGroupConfiguration();
            config.setHandoffConfig(new GroupHandoffConfig(null, null, 0, 0, 0, null, accept));
            return config;
        });
        Instance<HandoffAdmission> admissions = mock(Instance.class);
        when(admissions.isUnsatisfied()).thenReturn(true);
        service = new TeamHandoffService(workspaces, groupStore, new HandoffFakes.QuotaStore(), null, new SimpleMeterRegistry(), admissions,
                3, Duration.ofDays(30), new TeamHandoffServiceTest.MutableClock())
                .withGroupSpaces(groupId -> TARGET.equals(groupId) ? Optional.of(ENG.spaceId()) : Optional.empty());
        targets = List.of(new HandoffTarget("eng", TARGET, "Engineering", null), new HandoffTarget("other", OTHER, "Elsewhere", null));
    }

    static IResourceStore.IResourceId resourceId(String id) {
        return new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return id;
            }

            @Override
            public Integer getVersion() {
                return 1;
            }
        };
    }

    TeamHandoffFiles files() {
        return files(5);
    }

    TeamHandoffFiles files(int maxFiles) {
        Caller caller = new Caller(LibraryIdentity.verifiedUser(memory, false).orElseThrow(), AGENT, CONV);
        return new TeamHandoffFiles(memory, store, library, caller, Map.of(TARGET, ENG),
                Map.of(OTHER, "that team's group is not filed in a team space."), maxFiles, TurnCounter.onStep(memory, "documents:library:changes"),
                10,
                authority());
    }

    TeamHandoffFiles.Authority authority() {
        return new TeamHandoffFiles.Authority() {
            @Override
            public boolean isApproved(String targetGroupId, TeamSpace team, List<String> rootRefs) {
                return TARGET.equals(targetGroupId) && ENG.equals(team) && Set.copyOf(rootRefs).equals(pinnedRoots);
            }

            @Override
            public boolean contributorIsMember(TeamSpace team) {
                return member;
            }
        };
    }

    TeamHandoffTool tool(TeamHandoffFiles files) {
        return new TeamHandoffTool(service, new TeamHandoffTool.Context(SourceKind.AGENT, AGENT, 1, CONV, null, "alice", targets, 3, 2000, 0,
                List.of(), null, null, null, files));
    }

    static ToolExecutionRequest call(String team, String subject, String attachments) {
        return ToolExecutionRequest.builder().id("c1").name(TeamHandoffTool.TOOL_NAME).arguments("{\"team\":\"" + team + "\",\"subject\":\""
                + subject + "\",\"description\":\"Please review it.\"" + (attachments != null ? ",\"attachments\":" + attachments : "") + "}")
                .build();
    }

    String run(TeamHandoffTool tool, ToolExecutionRequest request) {
        return tool.executor().execute(request, null);
    }

    String approvedRun(TeamHandoffTool tool, ToolExecutionRequest request, MandatoryApprovalAttribution by) {
        return ApprovedCallScope.run(Protection.ofAgent(AGENT), CONV, by, true, () -> run(tool, request));
    }

    static MandatoryApprovalAttribution byUser() {
        return new MandatoryApprovalAttribution("alice", null, ActingAs.USER);
    }

    GroupWorkspace workspace(String groupId) throws Exception {
        return workspaces.readOrCreate(groupId);
    }

    OwnerScope ownerScope() throws Exception {
        return store.ownerOf(FILE, CONV).scope();
    }

    @Test
    @DisplayName("confirmed by the user: the file moves into the team library and the persisted handoff names it there, never by reference")
    void confirmedAddsAndRecords() throws Exception {
        String result = approvedRun(tool(files()), call("eng", "Review the handbook", "[\"handbook.pdf\"]"), byUser());

        assertTrue(result.startsWith("Handed off as \"Review the handbook\""), result);
        assertTrue(result.contains("Added to the document library of team engineering and named in the handoff: 'handbook.pdf' as "
                + "team:engineering/handbook"), result);
        LibraryEntry entry = store.getLibraryEntry(ENG.ownerKey(), FILE).orElseThrow();
        assertEquals(OwnerScope.TEAM, entry.scope());
        assertEquals("alice", entry.contributedBy());
        assertEquals("alice", entry.approvedBy());

        GroupWorkspace ws = workspace(TARGET);
        TaskItem task = ws.getBacklog().getTasks().get(0);
        HandoffOrigin origin = ws.getHandoffs().originOf(task.id());
        assertEquals(List.of(new HandoffDocument("team:engineering/handbook", "handbook.pdf")), origin.documents());
        // The acceptance: no conversation-owned or personal-library reference is
        // stored.
        for (HandoffDocument document : origin.documents()) {
            QualifiedName name = QualifiedName.parse(document.name()).orElseThrow();
            assertEquals(QualifiedName.Kind.TEAM, name.kind());
            assertEquals(ENG.ownerKey(), TeamSpace.parse(name.team()).orElseThrow().ownerKey());
        }
        String persisted = new JsonSerialization(SerializationCustomizer.configureObjectMapper(new ObjectMapper(), false)).serialize(ws);
        assertFalse(persisted.contains(FILE), "the storage reference never reaches the workspace: " + persisted);
        assertTrue(task.description().contains("team:engineering/handbook"), task.description());

        ArgumentCaptor<AuditEntry> captor = ArgumentCaptor.forClass(AuditEntry.class);
        verify(ledger, atLeastOnce()).submit(captor.capture());
        List<Object> actions = captor.getAllValues().stream().map(e -> e.input().get("action")).toList();
        assertEquals(List.of("TEAM_LIBRARY_ADDED", "TEAM_LIBRARY_SHARED_ONWARD"), actions);
    }

    @Test
    @DisplayName("the user's membership cannot be established when the call runs (an administrator's approval, or they left): nothing happens")
    void withoutCurrentMembershipNothingHappens() throws Exception {
        member = false;
        for (MandatoryApprovalAttribution by : List.of(byUser(),
                new MandatoryApprovalAttribution("root-admin", "alice", ActingAs.ADMIN_ON_BEHALF))) {
            String result = approvedRun(tool(files()), call("eng", "Review the handbook", "[\"handbook.pdf\"]"), by);
            assertTrue(result.startsWith("Nothing was handed off: the user's current membership of engineering could not be established."),
                    result);
        }
        assertEquals(OwnerScope.CONVERSATION, ownerScope());
        assertEquals(0, workspace(TARGET).getBacklog().size());
    }

    @Test
    @DisplayName("files other than the ones the approval was pinned to, or an approval pinned to none: nothing happens")
    void onlyTheApprovedFiles() throws Exception {
        for (Set<String> pinned : Arrays.asList(Set.of("6560a1b2c3d4e5f6a7b8c9ff"), Set.of(FILE, "6560a1b2c3d4e5f6a7b8c9ff"), null)) {
            pinnedRoots = pinned;
            String result = approvedRun(tool(files()), call("eng", "Review the handbook", "[\"handbook.pdf\"]"), byUser());
            assertTrue(result.startsWith("Nothing was handed off: the files or the team are not"), result);
        }
        assertEquals(OwnerScope.CONVERSATION, ownerScope());
        assertEquals(0, workspace(TARGET).getBacklog().size());
    }

    @Test
    @DisplayName("withheld files are read again at the add itself: a file withheld since the call was checked, or an undeterminable set, does not go")
    void withheldIsReadAgainAtTheAdd() throws Exception {
        TeamHandoffFiles files = files();
        var prepared = files.prepare(List.of("handbook.pdf"));
        assertEquals(List.of(FILE), prepared.rootRefs());
        store.putDerived(FILE_2, "figure.png", "image/png", FILE, Derivation.Kind.IMAGE);
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(new Attachment("image/png", "figure.png", 1, FILE_2))));
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "t", true));

        var attacher = files.attacher(ENG, prepared, byUser());
        assertEquals(List.of(), attacher.attach());
        assertTrue(attacher.refused().get("handbook.pdf").contains("part of a message that was refused"), attacher.refused().toString());

        store = spy(store);
        doThrow(new IAttachmentStore.AttachmentStoreException("down")).when(store).rootOf(eq(FILE_2), any());
        attacher = files().attacher(ENG, prepared, byUser());
        assertEquals(List.of(), attacher.attach());
        assertTrue(attacher.refused().get("handbook.pdf").startsWith("Which files of this conversation are withheld"),
                attacher.refused().toString());
        assertEquals(OwnerScope.CONVERSATION, ownerScope());
    }

    @Test
    @DisplayName("the store fails on a file: the handoff is filed without it, and the result does not claim that the file stayed")
    void storeFailureMayHaveMovedTheFile() throws Exception {
        store = spy(store);
        doThrow(new IAttachmentStore.AttachmentStoreException("down")).when(store).promote(any(), any(), any(), any());
        library = new DocumentLibraryService(store, new SimpleMeterRegistry());
        String result = approvedRun(tool(files()), call("eng", "Review the handbook", "[\"handbook.pdf\"]"), byUser());
        assertTrue(result.startsWith("Handed off as"), result);
        assertTrue(result.contains("Not attached: 'handbook.pdf' — The file could not be added to the team library right now. "
                + "It may have moved there all the same"), result);
        GroupWorkspace ws = workspace(TARGET);
        assertEquals(List.of(), ws.getHandoffs().originOf(ws.getBacklog().getTasks().get(0).id()).documents());
    }

    @Test
    @DisplayName("one of two files cannot be added: the handoff names the other one, and the result reports both")
    void partialFailureIsReported() throws Exception {
        store.put(FILE_2, "annex.pdf", "application/pdf", 800, CONV).libraryMaxDocuments(1);
        pinnedRoots = Set.of(FILE, FILE_2);
        String result = approvedRun(tool(files()), call("eng", "Review both", "[\"handbook.pdf\",\"annex.pdf\"]"), byUser());
        assertTrue(result.startsWith("Handed off as \"Review both\""), result);
        assertTrue(result.contains("named in the handoff: 'handbook.pdf' as team:engineering/handbook."), result);
        assertTrue(result.contains("Not attached: 'annex.pdf'"), result);
        assertEquals(OwnerScope.CONVERSATION, store.ownerOf(FILE_2, CONV).scope());
        GroupWorkspace ws = workspace(TARGET);
        assertEquals(List.of(new HandoffDocument("team:engineering/handbook", "handbook.pdf")),
                ws.getHandoffs().originOf(ws.getBacklog().getTasks().get(0).id()).documents());
    }

    @Test
    @DisplayName("without the user's confirmation (no approval, an approver's, another user's): nothing is handed off, nothing moves")
    void withoutConfirmationNothingHappens() throws Exception {
        TeamHandoffTool tool = tool(files());
        for (String result : List.of(run(tool, call("eng", "A", "[\"handbook.pdf\"]")),
                approvedRun(tool, call("eng", "B", "[\"handbook.pdf\"]"), new MandatoryApprovalAttribution("approver-1", null, ActingAs.APPROVER)),
                approvedRun(tool, call("eng", "C", "[\"handbook.pdf\"]"), new MandatoryApprovalAttribution("mallory", null, ActingAs.USER)))) {
            assertTrue(result.startsWith("Nothing was handed off: files go with a handoff only into the receiving team's document library"),
                    result);
        }
        assertEquals(OwnerScope.CONVERSATION, ownerScope());
        assertEquals(0, workspace(TARGET).getBacklog().size());
    }

    @Test
    @DisplayName("a target that takes no files: the handoff is filed without the file, and the result says why")
    void ineligibleTargetFilesWithoutFile() throws Exception {
        String result = run(tool(files()), call("other", "Look at this", "[\"handbook.pdf\"]"));
        assertTrue(result.startsWith("Handed off as \"Look at this\""), result);
        assertTrue(result.endsWith("No file went with it: that team's group is not filed in a team space."), result);
        assertEquals(OwnerScope.CONVERSATION, ownerScope());
        assertEquals(List.of(), workspace(OTHER).getHandoffs().originOf(workspace(OTHER).getBacklog().getTasks().get(0).id()).documents());
    }

    @Test
    @DisplayName("files not offered at all (no binding): the handoff is filed, the file stays, the result says so")
    void notOffered() throws Exception {
        String result = run(tool(null), call("eng", "Look at this", "[\"handbook.pdf\"]"));
        assertTrue(result.startsWith("Handed off as"), result);
        assertTrue(result.endsWith("No file went with it: files cannot go with a handoff here."), result);
        assertEquals(OwnerScope.CONVERSATION, ownerScope());
        String refused = run(tool(TeamHandoffFiles.refused("team document libraries are not enabled on this deployment.")),
                call("eng", "Look again", "[\"handbook.pdf\"]"));
        assertTrue(refused.endsWith("No file went with it: team document libraries are not enabled on this deployment."), refused);
    }

    @Test
    @DisplayName("a handoff the team does not accept: refused before anything moves")
    void notAcceptedMovesNothing() throws Exception {
        accept = new AcceptPolicy(List.of(new AcceptRule("agent:somebody-else", IntakeMode.AUTO, null)), 0, 0);
        String result = approvedRun(tool(files()), call("eng", "Review the handbook", "[\"handbook.pdf\"]"), byUser());
        assertTrue(result.startsWith("That team does not accept handoffs from you."), result);
        assertTrue(result.endsWith("No file was moved."), result);
        assertEquals(OwnerScope.CONVERSATION, ownerScope());
    }

    @Test
    @DisplayName("a handoff filed meanwhile under the same subject: a duplicate, and the file stays")
    void duplicateMovesNothing() throws Exception {
        workspaces.mutate(TARGET, ws -> ws.getBacklog().addTask(new TaskItem("Review the handbook", "", 1)));
        String result = approvedRun(tool(files()), call("eng", "Review the handbook", "[\"handbook.pdf\"]"), byUser());
        assertTrue(result.contains("not filed again"), result);
        assertTrue(result.endsWith("No file was moved."), result);
        assertEquals(OwnerScope.CONVERSATION, ownerScope());
    }

    @Test
    @DisplayName("a name that matches no file: the handoff goes, without it, and says so")
    void unknownFile() throws Exception {
        pinnedRoots = Set.of();
        String result = approvedRun(tool(files()), call("eng", "Review the handbook", "[\"nope.pdf\"]"), byUser());
        assertTrue(result.startsWith("Handed off as"), result);
        assertTrue(result.contains("Not attached: no file named 'nope.pdf' was found in this conversation."), result);
        assertEquals(OwnerScope.CONVERSATION, ownerScope());
    }

    @Test
    @DisplayName("more files than one handoff may carry, or an unreadable list: nothing is handed off")
    void tooManyOrUnreadable() throws Exception {
        TeamHandoffTool tool = tool(files());
        String many = approvedRun(tool, call("eng", "X", "[\"a\",\"b\",\"c\",\"d\",\"e\",\"f\"]"), byUser());
        assertEquals("At most 5 file(s) can go with one handoff. Nothing was handed off.", many);
        String unreadable = approvedRun(tool, call("eng", "Y", "\"handbook.pdf\""), byUser());
        assertEquals("Nothing was handed off: 'attachments' must be a list of file names.", unreadable);
        assertEquals(0, workspace(TARGET).getBacklog().size());
        assertEquals(OwnerScope.CONVERSATION, ownerScope());
    }

    @Test
    @DisplayName("a file named twice counts once against the limit")
    void namedTwiceCountsOnce() throws Exception {
        String result = approvedRun(tool(files(1)), call("eng", "X", "[\"handbook.pdf\",\"handbook.pdf\"]"), byUser());
        assertTrue(result.startsWith("Handed off as \"X\""), result);
    }

    @Test
    @DisplayName("an add that does not end up in the receiving team's library is never recorded on the handoff")
    void foreignEntryNeverRecorded() throws Exception {
        // A library whose add answers with a personal-library entry: the attacher keeps
        // only entries owned by the receiving team.
        DocumentLibraryService personal = new DocumentLibraryService(store, new SimpleMeterRegistry()) {
            @Override
            public TeamAdd saveToTeamOrFind(Caller caller, TeamSpace team, String rootRef, Set<String> withheldRootRefs, String title,
                                            String fileName, MandatoryApprovalAttribution approval, Surface surface) {
                return new TeamAdd(new LibraryEntry(rootRef, "handbook", "handbook", OwnerScope.USER, "user-key", null, "alice", "handbook.pdf",
                        "application/pdf", 1200, null, null, null, null, null), false);
            }
        };
        Caller caller = new Caller(LibraryIdentity.verifiedUser(memory, false).orElseThrow(), AGENT, CONV);
        var files = new TeamHandoffFiles(memory, store, personal, caller, Map.of(TARGET, ENG), Map.of(), 5,
                TurnCounter.onStep(memory, "documents:library:changes"), 10, authority());
        String result = approvedRun(tool(files), call("eng", "Review the handbook", "[\"handbook.pdf\"]"), byUser());
        assertTrue(result.contains("Not attached: 'handbook.pdf' — it did not end up in the team library."), result);
        GroupWorkspace ws = workspace(TARGET);
        assertEquals(List.of(), ws.getHandoffs().originOf(ws.getBacklog().getTasks().get(0).id()).documents());
    }

    @Test
    @DisplayName("added, then the write fails: the result says the files stay in the team library; no SHARED_ONWARD record")
    void addedButNotFiled() throws Exception {
        workspaces.failWrites = true;
        String result = approvedRun(tool(files()), call("eng", "Review the handbook", "[\"handbook.pdf\"]"), byUser());
        assertTrue(result.startsWith("The handoff could not be saved right now."), result);
        assertTrue(result.contains("These files were added to the document library of team engineering all the same, and stay there: "
                + "'handbook.pdf' as team:engineering/handbook."), result);
        assertEquals(OwnerScope.TEAM, store.getLibraryEntry(ENG.ownerKey(), FILE).orElseThrow().scope());
        ArgumentCaptor<AuditEntry> captor = ArgumentCaptor.forClass(AuditEntry.class);
        verify(ledger, atLeastOnce()).submit(captor.capture());
        assertEquals(List.of("TEAM_LIBRARY_ADDED"), captor.getAllValues().stream().map(e -> e.input().get("action")).toList());
    }

    @Test
    @DisplayName("no attachments, or an empty list: an ordinary handoff, no confirmation needed")
    void noFiles() throws Exception {
        TeamHandoffTool tool = tool(files());
        assertTrue(run(tool, call("eng", "Plain", null)).startsWith("Handed off as \"Plain\""));
        String empty = run(tool, call("eng", "Plain too", "[]"));
        assertTrue(empty.startsWith("Handed off as \"Plain too\""), empty);
        assertFalse(empty.contains("file"), empty);
    }

    private static Status at(Phase phase) {
        return new Status(phase, 3, 10, List.of(), phase.label() + ": 3 of 10 pages read.");
    }

    /** The handbook is a large PDF that only a background job can read. */
    private DocumentProcessing largeHandbook() {
        DocumentProcessing processing = mock(DocumentProcessing.class);
        when(processing.available()).thenReturn(true);
        library.withProcessing(processing, 1000);
        return processing;
    }

    private void assertNothingFiled() throws Exception {
        assertEquals(0, workspace(TARGET).getBacklog().size());
        assertEquals(OwnerScope.CONVERSATION, ownerScope());
    }

    @Test
    @DisplayName("a large file nobody has read: no handoff and no confirmation, its reading starts, and the same call goes once it is read")
    void unreadFileHandsNothingOff() throws Exception {
        DocumentProcessing processing = largeHandbook();
        when(processing.status(FILE)).thenReturn(at(Phase.NOT_STARTED));
        when(processing.request(FILE, CONV, "alice")).thenReturn(at(Phase.QUEUED));
        ToolExecutionRequest request = call("eng", "Review the handbook", "[\"handbook.pdf\"]");

        String refused = run(tool(files()), request);

        assertTrue(refused.startsWith("Nothing was handed off. Not attached: 'handbook.pdf'"), refused);
        assertTrue(refused.contains("still being read"), refused);
        verify(processing).request(FILE, CONV, "alice");
        assertNothingFiled();

        when(processing.status(FILE)).thenReturn(at(Phase.READY));
        String filed = approvedRun(tool(files()), request, byUser());
        assertTrue(filed.startsWith("Handed off as \"Review the handbook\""), filed);
        assertTrue(filed.contains("named in the handoff: 'handbook.pdf'"), filed);
    }

    @Test
    @DisplayName("the file turns out unread after the confirmation: nothing is filed and no other file moves, so the repeat is no duplicate")
    void unreadBetweenApprovalAndFiling() throws Exception {
        DocumentProcessing processing = largeHandbook();
        store.put(FILE_2, "annex.pdf", "application/pdf", 800, CONV);
        pinnedRoots = Set.of(FILE, FILE_2);
        ToolExecutionRequest request = call("eng", "Review both", "[\"annex.pdf\",\"handbook.pdf\"]");
        // Read when the call was checked, no more when its files are attached.
        when(processing.status(FILE)).thenReturn(at(Phase.READY), at(Phase.RUNNING));

        String refused = approvedRun(tool(files()), request, byUser());

        assertTrue(refused.contains("nothing was handed off"), refused);
        assertTrue(refused.contains("Not attached: 'handbook.pdf'"), refused);
        assertNothingFiled();
        assertEquals(OwnerScope.CONVERSATION, store.ownerOf(FILE_2, CONV).scope(), "the other file stays too");

        when(processing.status(FILE)).thenReturn(at(Phase.READY));
        String filed = approvedRun(tool(files()), request, byUser());
        assertTrue(filed.startsWith("Handed off as \"Review both\""), filed);
        assertEquals(1, workspace(TARGET).getBacklog().size());
    }

    @Test
    @DisplayName("the add itself finds the file unread: nothing is filed")
    void unreadAtTheAdd() throws Exception {
        DocumentProcessing processing = largeHandbook();
        when(processing.status(FILE)).thenReturn(at(Phase.READY), at(Phase.READY), at(Phase.RUNNING));

        String refused = approvedRun(tool(files()), call("eng", "Review the handbook", "[\"handbook.pdf\"]"), byUser());

        assertTrue(refused.contains("nothing was handed off"), refused);
        assertNothingFiled();
    }

    private List<String> documentsOfTheHandoff() throws Exception {
        GroupWorkspace ws = workspace(TARGET);
        assertEquals(1, ws.getBacklog().size());
        return ws.getHandoffs().originOf(ws.getBacklog().getTasks().get(0).id()).documents().stream().map(d -> d.name()).toList();
    }

    @Test
    @DisplayName("one of two files turns out unread after the other was added: nothing is filed, and the repeat names both files")
    void repeatNamesTheFileAddedBefore() throws Exception {
        DocumentProcessing processing = largeHandbook();
        store.put(FILE_2, "annex.pdf", "application/pdf", 800, CONV);
        pinnedRoots = Set.of(FILE, FILE_2);
        ToolExecutionRequest request = call("eng", "Review both", "[\"annex.pdf\",\"handbook.pdf\"]");
        when(processing.status(FILE)).thenReturn(at(Phase.READY), at(Phase.READY), at(Phase.RUNNING));

        String refused = approvedRun(tool(files()), request, byUser());

        assertTrue(refused.contains("nothing was handed off"), refused);
        assertTrue(refused.contains("added to the document library of team engineering all the same, and stay there: 'annex.pdf'"), refused);
        assertEquals(0, workspace(TARGET).getBacklog().size());
        assertEquals(OwnerScope.TEAM, store.ownerOf(FILE_2, CONV).scope());

        when(processing.status(FILE)).thenReturn(at(Phase.READY));
        String filed = approvedRun(tool(files()), request, byUser());

        assertTrue(filed.startsWith("Handed off as \"Review both\""), filed);
        assertTrue(filed.contains("since an earlier add, and named in the handoff: 'annex.pdf' as team:engineering/annex"), filed);
        assertFalse(filed.contains("Not attached"), filed);
        assertEquals(List.of("team:engineering/annex", "team:engineering/handbook"), documentsOfTheHandoff());
        ArgumentCaptor<AuditEntry> captor = ArgumentCaptor.forClass(AuditEntry.class);
        verify(ledger, atLeastOnce()).submit(captor.capture());
        assertEquals(2, captor.getAllValues().stream().filter(e -> "TEAM_LIBRARY_ADDED".equals(e.input().get("action"))).count(),
                "each file was added once");
    }

    @Test
    @DisplayName("a document somebody else added, or one removed since, is not named again")
    void onlyTheUsersOwnLiveDocumentIsNamedAgain() throws Exception {
        store.put(FILE_2, "annex.pdf", "application/pdf", 800, CONV);
        pinnedRoots = Set.of(FILE_2);
        store.promote(FILE_2, CONV, new OwnerRef(OwnerScope.TEAM, ENG.ownerKey(), "bob"), new LibraryMeta("Annex", "annex", null, null));

        String others = approvedRun(tool(files()), call("eng", "Review the annex", "[\"annex.pdf\"]"), byUser());

        assertTrue(others.contains("Not attached: 'annex.pdf'"), others);
        assertEquals(List.of(), documentsOfTheHandoff());
        Caller alice = new Caller(LibraryIdentity.verifiedUser(memory, false).orElseThrow(), AGENT, CONV);
        assertTrue(library.addedToTeamBy(alice, ENG, FILE_2).isEmpty());

        library.saveToTeam(alice, ENG, FILE, Set.of(), null, "handbook.pdf", byUser(), Surface.TOOL);
        assertTrue(library.addedToTeamBy(alice, ENG, FILE).isPresent());
        assertTrue(store.softRemove(ENG.ownerKey(), FILE, Instant.EPOCH));
        assertTrue(library.addedToTeamBy(alice, ENG, FILE).isEmpty());
    }

    /** What happens to the file between the look at the library and the add. */
    interface Meanwhile {
        void run(Caller caller) throws Exception;
    }

    private String handOffWhile(SimpleMeterRegistry meters, Meanwhile meanwhile) {
        Caller caller = new Caller(LibraryIdentity.verifiedUser(memory, false).orElseThrow(), AGENT, CONV);
        DocumentLibraryService racing = new DocumentLibraryService(store, meters) {
            @Override
            public TeamAdd saveToTeamOrFind(Caller by, TeamSpace team, String rootRef, Set<String> withheldRootRefs, String title,
                                            String fileName, MandatoryApprovalAttribution approval, Surface surface)
                    throws LibraryRefusal {
                try {
                    meanwhile.run(by);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                return super.saveToTeamOrFind(by, team, rootRef, withheldRootRefs, title, fileName, approval, surface);
            }
        };
        var files = new TeamHandoffFiles(memory, store, racing, caller, Map.of(TARGET, ENG), Map.of(), 5,
                TurnCounter.onStep(memory, "documents:library:changes"), 10, authority());
        return approvedRun(tool(files), call("eng", "Review the handbook", "[\"handbook.pdf\"]"), byUser());
    }

    @Test
    @DisplayName("of two calls at once both name the file: the one whose add came second finds the first one's, and counts no refusal")
    void theSecondOfTwoCallsAtOnceNamesTheFileToo() throws Exception {
        var meters = new SimpleMeterRegistry();
        String filed = handOffWhile(meters,
                caller -> library.saveToTeam(caller, ENG, FILE, Set.of(), null, "handbook.pdf", byUser(), Surface.TOOL));

        assertTrue(filed.contains("since an earlier add, and named in the handoff: 'handbook.pdf' as team:engineering/handbook"), filed);
        assertFalse(filed.contains("Not attached"), filed);
        assertEquals(List.of("team:engineering/handbook"), documentsOfTheHandoff());
        assertTrue(meters.find(DocumentLibraryService.METER_REFUSED).counters().isEmpty(), "nothing was refused");
    }

    private static final String CHANGES = "documents:library:changes";

    @Test
    @DisplayName("the second of two calls at once uses up no library change, a call that adds uses exactly one")
    void onlyACallThatAddsUsesUpALibraryChange() throws Exception {
        handOffWhile(new SimpleMeterRegistry(),
                caller -> library.saveToTeam(caller, ENG, FILE, Set.of(), null, "handbook.pdf", byUser(), Surface.TOOL));
        assertEquals(0, TurnCounter.onStep(memory, CHANGES).get(), "another call added it");

        store.put(FILE_2, "annex.pdf", "application/pdf", 800, CONV);
        pinnedRoots = Set.of(FILE_2);
        approvedRun(tool(files()), call("eng", "Review the annex", "[\"annex.pdf\"]"), byUser());
        assertEquals(1, TurnCounter.onStep(memory, CHANGES).get());
    }

    @Test
    @DisplayName("at the turn's limit a file another call adds at the same moment is named, one nobody added is not")
    void atTheLimitAFileAddedJustNowIsNamed() throws Exception {
        Caller alice = new Caller(LibraryIdentity.verifiedUser(memory, false).orElseThrow(), AGENT, CONV);
        TurnCounter changes = TurnCounter.onStep(memory, CHANGES);
        changes.increment();
        for (boolean addedMeanwhile : new boolean[]{false, true}) {
            DocumentLibraryService racing = new DocumentLibraryService(store, new SimpleMeterRegistry()) {
                private boolean asked;

                @Override
                public Optional<LibraryEntry> addedToTeamBy(Caller by, TeamSpace team, String rootRef) {
                    if (asked || !addedMeanwhile) {
                        return super.addedToTeamBy(by, team, rootRef);
                    }
                    asked = true;
                    try {
                        library.saveToTeam(by, team, rootRef, Set.of(), null, "handbook.pdf", byUser(), Surface.TOOL);
                    } catch (LibraryRefusal e) {
                        throw new IllegalStateException(e);
                    }
                    return Optional.empty();
                }
            };
            var files = new TeamHandoffFiles(memory, store, racing, alice, Map.of(TARGET, ENG), Map.of(), 5, changes, 1, authority());
            String filed = approvedRun(tool(files), call("eng", "Review " + addedMeanwhile, "[\"handbook.pdf\"]"), byUser());
            assertEquals(addedMeanwhile, filed.contains("'handbook.pdf' as team:engineering/handbook"), filed);
            assertEquals(!addedMeanwhile, filed.contains("at most 1 library changes"), filed);
            assertEquals(1, changes.get());
        }
    }

    @Test
    @DisplayName("a file added before and removed while the handoff is made is not named as attached")
    void aFileRemovedInBetweenIsNotNamed() throws Exception {
        Caller alice = new Caller(LibraryIdentity.verifiedUser(memory, false).orElseThrow(), AGENT, CONV);
        library.saveToTeam(alice, ENG, FILE, Set.of(), null, "handbook.pdf", byUser(), Surface.TOOL);

        String filed = handOffWhile(new SimpleMeterRegistry(), caller -> assertTrue(store.softRemove(ENG.ownerKey(), FILE, Instant.EPOCH)));

        assertTrue(filed.contains("Not attached: 'handbook.pdf'"), filed);
        assertEquals(List.of(), documentsOfTheHandoff());
    }

    @Test
    @DisplayName("a file that cannot be checked is that file's own failure: the handoff is filed with the others and names it")
    void uncheckableFileDoesNotStopTheOthers() throws Exception {
        DocumentProcessing processing = largeHandbook();
        when(processing.available()).thenThrow(new IllegalStateException("down"));
        store.put(FILE_2, "annex.pdf", "application/pdf", 800, CONV);
        pinnedRoots = Set.of(FILE, FILE_2);

        String filed = approvedRun(tool(files()), call("eng", "Review both", "[\"handbook.pdf\",\"annex.pdf\"]"), byUser());

        assertTrue(filed.startsWith("Handed off as \"Review both\""), filed);
        assertTrue(filed.contains("Not attached: 'handbook.pdf'"), filed);
        assertEquals(List.of("team:engineering/annex"), documentsOfTheHandoff());
        assertEquals(OwnerScope.CONVERSATION, ownerScope());
    }

    @Test
    @DisplayName("approved as an ordinary call while the file was unread, read since: the answer asks for the call again and does not deny the approval")
    void ordinaryApprovalIsNotTheConfirmation() throws Exception {
        String refused = approvedRun(tool(files()), call("eng", "Review the handbook", "[\"handbook.pdf\"]"), null);

        assertTrue(refused.contains("Call handoff_to_team again so the user can confirm it"), refused);
        assertFalse(refused.contains("does not carry"), refused);
        assertNothingFiled();
    }
}
