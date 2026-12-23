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
import ai.labs.eddi.configs.groups.model.HandoffPolicies.IntakeMode;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskItem;
import ai.labs.eddi.configs.groups.model.WorkspaceHandoffs.HandoffDocument;
import ai.labs.eddi.configs.groups.model.WorkspaceHandoffs.HandoffOrigin;
import ai.labs.eddi.configs.groups.model.WorkspaceHandoffs.InboxItem;
import ai.labs.eddi.configs.groups.model.WorkspaceHandoffs.SourceKind;
import ai.labs.eddi.configs.groups.model.WorkspaceHandoffs.Trigger;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.runtime.internal.handoff.HandoffResult.Outcome;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * WP-7.4: files go with a handoff only through the receiving team's library —
 * attached after every refusal the service can know in advance, at most once,
 * only into the library of the space the receiving group is filed in, and
 * recorded on the origin by name.
 */
@DisplayName("TeamHandoffService — documents")
class TeamHandoffServiceDocumentsTest {

    static final String TARGET = "target-group";
    static final String SPACE = "team:engineering";
    static final List<HandoffDocument> DOCS = List.of(new HandoffDocument("team:engineering/handbook", "Handbook"));

    HandoffFakes.WorkspaceStore workspaces;
    HandoffFakes.QuotaStore quotas;
    IAgentGroupStore groupStore;
    TeamHandoffServiceTest.MutableClock clock;
    TeamHandoffService service;
    AcceptPolicy accept;
    /** Where the receiving group is filed. */
    String filedIn = SPACE;

    /** Attachments that count their calls and return what the test says. */
    static final class CountingAttachments implements HandoffRequest.HandoffAttachments {
        final AtomicInteger calls = new AtomicInteger();
        final String spaceId;
        final Supplier<List<HandoffDocument>> answer;

        CountingAttachments(String spaceId, Supplier<List<HandoffDocument>> answer) {
            this.spaceId = spaceId;
            this.answer = answer;
        }

        @Override
        public String spaceId() {
            return spaceId;
        }

        @Override
        public List<HandoffDocument> attach() {
            calls.incrementAndGet();
            return answer.get();
        }
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        workspaces = new HandoffFakes.WorkspaceStore();
        quotas = new HandoffFakes.QuotaStore();
        groupStore = mock(IAgentGroupStore.class);
        AuditLedgerService audit = mock(AuditLedgerService.class);
        when(audit.isEnabled()).thenReturn(true);
        Instance<HandoffAdmission> admissions = mock(Instance.class);
        when(admissions.isUnsatisfied()).thenReturn(true);
        clock = new TeamHandoffServiceTest.MutableClock();
        accept = new AcceptPolicy(List.of(new AcceptRule("agent:agent-1", IntakeMode.AUTO, null)), 0, 0);
        var resourceId = new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return TARGET;
            }

            @Override
            public Integer getVersion() {
                return 1;
            }
        };
        when(groupStore.getCurrentResourceId(TARGET)).thenReturn(resourceId);
        when(groupStore.read(any(), any())).thenAnswer(inv -> {
            var config = new AgentGroupConfiguration();
            config.setHandoffConfig(new GroupHandoffConfig(null, null, 0, 0, 0, null, accept));
            return config;
        });
        service = new TeamHandoffService(workspaces, groupStore, quotas, audit, new SimpleMeterRegistry(), admissions, 3, Duration.ofDays(30),
                clock).withGroupSpaces(groupId -> TARGET.equals(groupId) ? Optional.ofNullable(filedIn) : Optional.empty());
    }

    HandoffRequest request(String subject, HandoffRequest.HandoffAttachments attachments) {
        return new HandoffRequest(SourceKind.AGENT, "agent-1", 3, "conv-1", null, "user-1", TARGET, subject, "Please review it.", null,
                Trigger.TOOL, null, null, null, 0, List.of(), null, 0, null, null, attachments);
    }

    GroupWorkspace workspace() throws Exception {
        return workspaces.readOrCreate(TARGET);
    }

    @Test
    @DisplayName("AUTO: the backlog task names the documents and the stored origin records them by name")
    void autoFiledRecordsDocuments() throws Exception {
        var attachments = new CountingAttachments(SPACE, () -> DOCS);
        HandoffResult result = service.file(request("Review handbook", attachments));

        assertEquals(Outcome.FILED, result.outcome(), result.message());
        assertEquals(1, attachments.calls.get());
        TaskItem task = workspace().getBacklog().getTasks().get(0);
        assertTrue(task.description().startsWith("Please review it.\n\nDocuments in the team library"), task.description());
        assertTrue(task.description().contains("team:engineering/handbook"), task.description());
        // Read back through the fake's production serialization: what a database keeps.
        HandoffOrigin origin = workspace().getHandoffs().originOf(task.id());
        assertEquals(DOCS, origin.documents());
    }

    @Test
    @DisplayName("REVIEW: the reviewer sees the filer's text as written; accepting names the documents even after an edit")
    void reviewKeepsDocumentsThroughAccept() throws Exception {
        accept = new AcceptPolicy(List.of(new AcceptRule("agent:agent-1", IntakeMode.REVIEW, null)), 0, 0);
        HandoffResult result = service.file(request("Review handbook", new CountingAttachments(SPACE, () -> DOCS)));
        assertEquals(Outcome.QUEUED_FOR_REVIEW, result.outcome(), result.message());
        InboxItem item = workspace().getHandoffs().findInbox(result.handoffId());
        assertEquals("Please review it.", item.description());
        assertEquals(DOCS, item.origin().documents());

        var intake = new TeamHandoffIntake(workspaces, null, new SimpleMeterRegistry(), clock);
        var accepted = intake.accept(TARGET, result.handoffId(), new TeamHandoffIntake.Edits(null, "Rewritten by the reviewer.", null, null),
                "reviewer");
        assertEquals(TeamHandoffIntake.Status.OK, accepted.status(), accepted.message());
        assertTrue(accepted.task().description().startsWith("Rewritten by the reviewer.\n\nDocuments in the team library"),
                accepted.task().description());
        assertTrue(accepted.task().description().contains("team:engineering/handbook"));
        assertEquals(DOCS, workspace().getHandoffs().originOf(accepted.task().id()).documents());
    }

    @Test
    @DisplayName("a receiving group not filed in the attachments' space: refused before anything moves or is reserved")
    void unfiledGroupRefusedBeforeAttach() throws Exception {
        filedIn = null;
        var attachments = new CountingAttachments(SPACE, () -> DOCS);
        HandoffResult result = service.file(request("Review handbook", attachments));
        assertEquals(Outcome.INVALID, result.outcome());
        assertTrue(result.message().contains("no file was moved"), result.message());
        assertEquals(0, attachments.calls.get());
        assertEquals(0, workspace().getBacklog().size());
        assertEquals(0, quotas.total());

        filedIn = "team:finance";
        assertEquals(Outcome.INVALID, service.file(request("Review handbook", attachments)).outcome(), "another team's space");
        filedIn = "user:alice";
        assertEquals(Outcome.INVALID, service.file(request("Review handbook", attachments)).outcome(), "a personal space");
        assertEquals(0, attachments.calls.get());
    }

    @Test
    @DisplayName("without a space lookup every handoff that carries files is refused")
    void noLookupRefuses() throws Exception {
        service.withGroupSpaces(null);
        var attachments = new CountingAttachments(SPACE, () -> DOCS);
        assertEquals(Outcome.INVALID, service.file(request("Review handbook", attachments)).outcome());
        assertEquals(0, attachments.calls.get());
    }

    @Test
    @DisplayName("a refusal knowable in advance (not accepted, duplicate, backlog full) never attaches")
    void knowableRefusalsNeverAttach() throws Exception {
        var attachments = new CountingAttachments(SPACE, () -> DOCS);
        accept = new AcceptPolicy(List.of(new AcceptRule("agent:somebody-else", IntakeMode.AUTO, null)), 0, 0);
        assertEquals(Outcome.NOT_ACCEPTED, service.file(request("Review handbook", attachments)).outcome());

        accept = new AcceptPolicy(List.of(new AcceptRule("agent:agent-1", IntakeMode.AUTO, null)), 0, 0);
        workspaces.mutate(TARGET, ws -> ws.getBacklog().addTask(new TaskItem("Review handbook", "", 1)));
        assertEquals(Outcome.DUPLICATE, service.file(request("Review handbook", attachments)).outcome());
        assertEquals(0, attachments.calls.get());
    }

    @Test
    @DisplayName("a document named outside the receiving team's library: nothing is filed")
    void foreignDocumentNotRecorded() throws Exception {
        for (List<HandoffDocument> foreign : List.of(List.of(new HandoffDocument("mine/handbook", "x")),
                List.of(new HandoffDocument("team:finance/handbook", "x")), List.of(new HandoffDocument("handbook.pdf", "x")),
                List.of(DOCS.get(0), new HandoffDocument("team:finance/q3", null)))) {
            HandoffResult result = service.file(request("Review " + foreign.size() + foreign.get(foreign.size() - 1).name().length(),
                    new CountingAttachments(SPACE, () -> foreign)));
            assertEquals(Outcome.INVALID, result.outcome(), foreign.toString());
        }
        assertEquals(0, workspace().getBacklog().size());
        assertEquals(0, workspace().getHandoffs().inboxSize());
    }

    @Test
    @DisplayName("an attach that throws reads as a refusal, never as an exception")
    void attachThrows() throws Exception {
        HandoffResult result = service.file(request("Review handbook", new CountingAttachments(SPACE, () -> {
            throw new IllegalStateException("boom");
        })));
        assertEquals(Outcome.INVALID, result.outcome());
        assertEquals(0, workspace().getBacklog().size());
    }

    @Test
    @DisplayName("a lost compare-and-set retries the write, never the library add")
    void lostCasAttachesOnce() throws Exception {
        workspaces.beforeNextCas = () -> {
            try {
                workspaces.mutate(TARGET, ws -> ws.getBacklog().addTask(new TaskItem("concurrent", "", 1)));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        var attachments = new CountingAttachments(SPACE, () -> DOCS);
        assertEquals(Outcome.FILED, service.file(request("Review handbook", attachments)).outcome());
        assertEquals(1, attachments.calls.get());
        assertEquals(2, workspace().getBacklog().size());
    }

    @Test
    @DisplayName("no file made it into the library: filed without documents")
    void emptyAttachFilesWithoutDocuments() throws Exception {
        HandoffResult result = service.file(request("Review handbook", new CountingAttachments(SPACE, List::of)));
        assertEquals(Outcome.FILED, result.outcome());
        TaskItem task = workspace().getBacklog().getTasks().get(0);
        assertEquals("Please review it.", task.description());
        assertEquals(List.of(), workspace().getHandoffs().originOf(task.id()).documents());
        assertFalse(task.description().contains("Documents"));
    }

    @Test
    @DisplayName("a handoff without attachments is unchanged: no lookup, no documents")
    void withoutAttachmentsUnchanged() throws Exception {
        service.withGroupSpaces(null);
        HandoffResult result = service.file(request("Plain work", null));
        assertEquals(Outcome.FILED, result.outcome());
        TaskItem task = workspace().getBacklog().getTasks().get(0);
        assertEquals("Please review it.", task.description());
        assertEquals(List.of(), workspace().getHandoffs().originOf(task.id()).documents());
        assertNull(result.status());
    }
}
