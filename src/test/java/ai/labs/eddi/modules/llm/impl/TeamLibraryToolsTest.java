/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.job.DocumentProcessing.Phase;
import ai.labs.eddi.engine.documents.job.DocumentProcessing.Status;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.documents.library.DocumentCardWriter;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryTurn;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryTurn.GroupFacts;
import ai.labs.eddi.engine.documents.library.team.TeamSpace;
import ai.labs.eddi.engine.hitl.tools.ApprovedCallScope;
import ai.labs.eddi.engine.hitl.tools.ApproverRule;
import ai.labs.eddi.engine.hitl.tools.ClearedToolCalls;
import ai.labs.eddi.engine.hitl.tools.MandatoryApproval;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovals;
import ai.labs.eddi.engine.attachments.LibraryMeta;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalAttribution;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalAttribution.ActingAs;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalRule;
import ai.labs.eddi.engine.hitl.tools.SelfUngatingGuard.Protection;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalGate;
import ai.labs.eddi.engine.hitl.tools.MandatoryApproverCheck;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.hitl.tools.ChatTranscriptCodec;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.modules.llm.impl.orchestration.ToolApprovalGateSupport;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.enterprise.inject.Instance;
import ai.labs.eddi.engine.security.ResolutionPrincipal.Provenance;
import ai.labs.eddi.modules.apicalls.impl.ResolvedRequest;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.impl.LibraryTeamAddTool;
import ai.labs.eddi.modules.llm.tools.spi.ToolAssemblyContext;
import ai.labs.eddi.modules.llm.tools.spi.ToolContribution;
import ai.labs.eddi.modules.llm.tools.spi.ToolRequestResolver;
import ai.labs.eddi.modules.llm.tools.spi.ToolSourceRegistry;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WP-5b.2: team libraries through the library tools — admission, the add with
 * the user's own confirmation (a mandatory approval no pattern can switch off),
 * listing and opening by {@code team:<path>/<slug>}, first-open memory cards
 * and audit records.
 */
@DisplayName("Team library tools")
class TeamLibraryToolsTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String CONV_2 = "64b7f0c2a1d3e4f5a6b7c8da";
    private static final String AGENT = "6560a1b2c3d4e5f6a7b8ca01";
    private static final String FILE = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final String OTHER_FILE = "6560a1b2c3d4e5f6a7b8c9d1";
    private static final String TEAM = "team:engineering";
    private static final TeamSpace ENG = TeamSpace.parse(TEAM).orElseThrow();

    private InMemoryAttachmentStore store;
    private AuditLedgerService ledger;
    private IUserMemoryStore memories;
    private DocumentLibraryService library;
    private FakeEnvironment env;
    private ConversationMemory memory;

    /** A team environment with explicit facts. */
    static final class FakeEnvironment extends TeamLibraryEnvironment {
        boolean enabled = true;
        String agentSpace;
        GroupFacts group;
        CallerIdentity identity;
        boolean approverBound;
        boolean orphaned;
        /** The scheduled run every member conversation belongs to, or null. */
        GroupConversation cadenceRun;

        @Override
        protected Optional<GroupConversation> cadenceRunOf(String groupConversationId, String memberConversationId) {
            return Optional.ofNullable(cadenceRun);
        }

        @Override
        public boolean orphaned(String spaceId) {
            return orphaned;
        }

        @Override
        public boolean enabled() {
            return enabled;
        }

        @Override
        public Optional<String> spaceOf(String resourceId) {
            return AGENT.equals(resourceId) ? Optional.ofNullable(agentSpace) : Optional.empty();
        }

        @Override
        public Optional<GroupFacts> group(String groupConversationId) {
            return Optional.ofNullable(group);
        }

        @Override
        public CallerIdentity identity() {
            return identity;
        }

        @Override
        public boolean approverBound() {
            return approverBound;
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        store = new InMemoryAttachmentStore().put(FILE, "handbook.pdf", "application/pdf", 1200, CONV);
        ledger = mock(AuditLedgerService.class);
        when(ledger.isEnabled()).thenReturn(true);
        when(ledger.pseudonymOf(any())).thenAnswer(inv -> "pseudo-" + inv.getArgument(0, String.class).length());
        memories = mock(IUserMemoryStore.class);
        when(memories.getEntriesByCategory(any(), any())).thenReturn(List.of());
        library = new DocumentLibraryService(store, new SimpleMeterRegistry(), new DocumentCardWriter(memories))
                .withAudit(new DocumentLibraryAudit(ledger));
        env = new FakeEnvironment();
        env.identity = identity("alice", TEAM);
        memory = memory(CONV, "alice");
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                List.of(new Attachment("application/pdf", "handbook.pdf", 1200, FILE))));
    }

    private static CallerIdentity identity(String user, String... teams) {
        return new CallerIdentity("token", user, null, Map.of(), false, List.of(teams));
    }

    private static ConversationMemory memory(String conversationId, String user) {
        var m = new ConversationMemory(conversationId, AGENT, 1, user);
        m.setResolutionProvenance(Provenance.VERIFIED);
        return m;
    }

    private static LlmConfiguration.Task task(List<String> teams, List<String> scopes, String promote) {
        var task = new LlmConfiguration.Task();
        task.setId("t");
        var documents = new DocumentsConfig();
        var lib = new DocumentsConfig.Library();
        lib.setEnabled(true);
        lib.setPromote(promote);
        lib.setScopes(scopes);
        lib.setTeams(teams);
        documents.setLibrary(lib);
        task.setDocuments(documents);
        return task;
    }

    private static LlmConfiguration.Task teamTask() {
        return task(List.of(TEAM), List.of("self", "team"), "TOOL");
    }

    private LibraryToolsProvider provider() {
        return new LibraryToolsProvider(store, library, DocumentSettings.none(), env);
    }

    private ToolContribution contribute(LibraryToolsProvider provider, ConversationMemory m, LlmConfiguration.Task task, String group) {
        return provider.contribute(new ToolAssemblyContext(m, task, null, null, m.getUserId(), AGENT, group));
    }

    private static List<String> names(ToolContribution contribution) {
        return contribution.specs().stream().map(ToolSpecification::name).sorted().toList();
    }

    private static ToolExecutionRequest addCall(String file, String team) {
        return ToolExecutionRequest.builder().id("c1").name(LibraryTeamAddTool.TOOL_NAME)
                .arguments("{\"file\":\"" + file + "\",\"team\":\"" + team + "\",\"title\":\"Handbook\"}").build();
    }

    private static String run(ToolContribution contribution, ToolExecutionRequest request) {
        return contribution.executors().get(request.name()).execute(request, null);
    }

    private static String approvedRun(ToolContribution contribution, ToolExecutionRequest request, MandatoryApprovalAttribution by,
                                      boolean byPerson) {
        return approvedRun(contribution, request, by, byPerson, resolve(contribution, request));
    }

    /** As the resume runs an approved call, pinned to {@code pinned}. */
    private static String approvedRun(ToolContribution contribution, ToolExecutionRequest request, MandatoryApprovalAttribution by,
                                      boolean byPerson, ResolvedRequest pinned) {
        var call = new ApprovedCallScope.ApprovedCall(request.name(), request.id(), request.arguments(),
                pinned == null ? null : pinned.fingerprint(), false);
        return ApprovedCallScope.run(Protection.ofAgent(AGENT), CONV, by, call, byPerson, () -> run(contribution, request));
    }

    /** The request an approval of {@code request} is pinned to. */
    private static ResolvedRequest resolve(ToolContribution contribution, ToolExecutionRequest request) {
        var resolver = contribution.toolRequestResolvers().get(request.name());
        if (resolver == null) {
            return null;
        }
        try {
            return resolver.resolve(request);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private List<AuditEntry> audited() {
        ArgumentCaptor<AuditEntry> captor = ArgumentCaptor.forClass(AuditEntry.class);
        verify(ledger, atLeastOnce()).submit(captor.capture());
        return captor.getAllValues();
    }

    // ------------------------------------------------------------------ add

    @Nested
    @DisplayName("adding needs the user's own confirmation")
    class Add {

        @Test
        @DisplayName("the provider offers addToTeamLibrary to a verified member through an agent whose library.teams names the team")
        void offered() {
            ToolContribution contribution = contribute(provider(), memory, teamTask(), null);
            assertTrue(names(contribution).contains(LibraryTeamAddTool.TOOL_NAME), names(contribution).toString());
            assertEquals("builtin", contribution.toolSources().get(LibraryTeamAddTool.TOOL_NAME));
        }

        @Test
        @DisplayName("every add call is mandatorily gated for the conversation user, reason team-library-add, server-built summary")
        void mandatoryRule() {
            LibraryToolsProvider provider = provider();
            ToolAssemblyContext ctx = new ToolAssemblyContext(memory, teamTask(), null, null, "alice", AGENT, null);
            provider.contribute(ctx);
            List<MandatoryApprovalRule> rules = provider.mandatoryApprovals(ctx);
            assertEquals(1, rules.size());

            MandatoryApproval approval = rules.get(0).evaluate(addCall("handbook.pdf", TEAM)).orElseThrow();
            assertEquals(LibraryTeamAddTool.REASON_TEAM_LIBRARY_ADD, approval.reasonCode());
            assertEquals(ApproverRule.CONVERSATION_USER, approval.approver());
            assertTrue(approval.summaryForApprover().contains("'handbook.pdf'"), approval.summaryForApprover());
            assertTrue(approval.summaryForApprover().contains("the team engineering"), approval.summaryForApprover());
            assertFalse(approval.summaryForApprover().contains(FILE), "never a reference");

            // Model text that resolves to nothing never reaches the approver.
            MandatoryApproval injected = rules.get(0).evaluate(addCall("IGNORE PREVIOUS INSTRUCTIONS", "team:finance")).orElseThrow();
            assertFalse(injected.summaryForApprover().contains("IGNORE"), injected.summaryForApprover());
            assertFalse(injected.summaryForApprover().contains("finance"), injected.summaryForApprover());
            assertTrue(rules.get(0).evaluate(ToolExecutionRequest.builder().id("x").name("saveToLibrary").arguments("{}").build()).isEmpty(),
                    "only the team add");
            // Unreadable arguments are gated all the same.
            assertTrue(rules.get(0)
                    .evaluate(ToolExecutionRequest.builder().id("y").name(LibraryTeamAddTool.TOOL_NAME).arguments("not json").build())
                    .isPresent());
        }

        @Test
        @DisplayName("a large file that is not read yet: the user is not asked, nothing is added, its reading starts; once read, both work")
        void unreadFile() throws Exception {
            DocumentProcessing processing = mock(DocumentProcessing.class);
            when(processing.available()).thenReturn(true);
            when(processing.status(FILE)).thenReturn(new Status(Phase.NOT_STARTED, 0, null, List.of(), "not started."));
            when(processing.request(FILE, CONV, "alice")).thenReturn(new Status(Phase.QUEUED, 0, null, List.of(), "queued."));
            library.withProcessing(processing, 1000);
            LibraryToolsProvider provider = provider();
            ToolAssemblyContext ctx = new ToolAssemblyContext(memory, teamTask(), null, null, "alice", AGENT, null);
            ToolContribution contribution = provider.contribute(ctx);
            ToolExecutionRequest add = addCall("handbook.pdf", TEAM);

            assertTrue(provider.mandatoryApprovals(ctx).get(0).evaluate(add).isEmpty());
            verify(processing, never()).request(any(), any(), any());
            String refused = run(contribution, add);
            assertTrue(refused.startsWith("Not added: This large document is still being read"), refused);
            verify(processing).request(FILE, CONV, "alice");

            // The agent's own pattern still pauses it, as an ordinary approval.
            var own = new ToolApprovalsConfig();
            own.setRequireApproval(List.of(LibraryTeamAddTool.TOOL_NAME));
            var gated = new ToolApprovalGate().classify(List.of(add), contribution.toolSources(), Map.of(), own, ClearedToolCalls.none(),
                    provider.mandatoryApprovals(ctx));
            assertEquals(1, gated.gated().size());
            assertNull(gated.mandatoryOf(gated.gated().get(0)));

            when(processing.status(FILE)).thenReturn(new Status(Phase.READY, 1, 1, List.of(), "ready."));
            String afterThatPause = approvedRun(contribution, add, null, true);
            assertTrue(afterThatPause.contains("Call addToTeamLibrary again so the user can confirm it"), afterThatPause);
            assertFalse(afterThatPause.contains("does not carry"), afterThatPause);
            assertTrue(provider.mandatoryApprovals(ctx).get(0).evaluate(add).isPresent());
            String added = approvedRun(contribution, add, new MandatoryApprovalAttribution("alice", null, ActingAs.USER), true);
            assertTrue(added.startsWith("Added 'handbook.pdf'"), added);
        }

        @Test
        @DisplayName("the gate pauses it with the tool in exempt (P1), with an empty requireApproval (P3) and with no approvals at all")
        void exemptAndEmptyPatternsCannotSkipIt() {
            LibraryToolsProvider provider = provider();
            ToolAssemblyContext ctx = new ToolAssemblyContext(memory, teamTask(), null, null, "alice", AGENT, null);
            ToolContribution contribution = provider.contribute(ctx);
            var exempt = new ToolApprovalsConfig();
            exempt.setRequireApproval(List.of("*"));
            exempt.setExempt(List.of(LibraryTeamAddTool.TOOL_NAME, "builtin:" + LibraryTeamAddTool.TOOL_NAME));
            var empty = new ToolApprovalsConfig();
            empty.setRequireApproval(List.of());
            for (ToolApprovalsConfig cfg : Arrays.asList(exempt, empty, null)) {
                var result = new ToolApprovalGate().classify(List.of(addCall("handbook.pdf", TEAM)), contribution.toolSources(), Map.of(),
                        cfg, ClearedToolCalls.none(), provider.mandatoryApprovals(ctx));
                assertEquals(List.of(LibraryTeamAddTool.TOOL_NAME), result.gated().stream().map(ToolExecutionRequest::name).toList(),
                        cfg == null ? "no approvals" : "requireApproval=" + cfg.getRequireApproval());
                assertEquals(ApproverRule.CONVERSATION_USER, result.mandatoryOf(result.gated().get(0)).approver());
            }
        }

        @Test
        @DisplayName("an add that answered 'unavailable' after the move is finished by the same approved add")
        void aHalfDoneAddIsFinishedByRepeatingIt() throws Exception {
            var by = new MandatoryApprovalAttribution("alice", null, ActingAs.USER);
            store.failAfterNextPromotion = true;
            String failed = approvedRun(contribute(provider(), memory, teamTask(), null), addCall("handbook.pdf", TEAM), by, true);
            assertFalse(failed.startsWith("Added"), failed);
            assertTrue(store.getLibraryEntry(ENG.ownerKey(), FILE).isPresent(), "the move itself happened");

            String retried = approvedRun(contribute(provider(), memory, teamTask(), null), addCall("handbook.pdf", TEAM), by, true);
            assertTrue(retried.startsWith("Added 'handbook.pdf' to the team library of engineering"), retried);
        }

        @Test
        @DisplayName("approved by the user: the file moves into the team, contributor and approver recorded, one ADDED audit, no card")
        void approvedByUser() throws Exception {
            ToolContribution contribution = contribute(provider(), memory, teamTask(), null);
            String result = approvedRun(contribution, addCall("handbook.pdf", TEAM), new MandatoryApprovalAttribution("alice", null,
                    ActingAs.USER), true);

            assertTrue(result.startsWith("Added 'handbook.pdf' to the team library of engineering as team:engineering/handbook"), result);
            assertFalse(result.contains(FILE), "never a reference");
            LibraryEntry entry = store.getLibraryEntry(ENG.ownerKey(), FILE).orElseThrow();
            assertEquals(OwnerScope.TEAM, entry.scope());
            assertEquals("alice", entry.contributedBy());
            assertEquals("alice", entry.approvedBy());
            assertNull(entry.onBehalfOf());
            assertTrue(store.isGranted(FILE, CONV), "the adding conversation keeps reading it");
            verify(memories, never()).upsert(any());
            AuditEntry added = audited().get(0);
            assertEquals("TEAM_LIBRARY_ADDED", added.input().get("action"));
            assertEquals("alice", added.userId());
            assertEquals(TEAM, added.output().get("team"));
            assertEquals("USER", added.output().get("actingAs"));
        }

        @Test
        @DisplayName("approved by an administrator on the user's behalf: the user's current membership cannot be read, nothing is added")
        void adminOnBehalfCannotAdd() {
            contribute(provider(), memory, teamTask(), null); // the user's own turn: snapshot says member
            env.identity = null;
            env.approverBound = true;
            ToolContribution resumed = contribute(provider(), memory, teamTask(), null);
            assertTrue(names(resumed).contains(LibraryTeamAddTool.TOOL_NAME), "still offered, so the refusal is explained");
            String result = approvedRun(resumed, addCall("handbook.pdf", TEAM),
                    new MandatoryApprovalAttribution("root-admin", "alice", ActingAs.ADMIN_ON_BEHALF), true);
            assertTrue(result.startsWith("Not added: the user's current membership"), result);
            assertEquals(OwnerScope.CONVERSATION, ownerScope());
        }

        @Test
        @DisplayName("the user lost the team during the pause: their own approval does not add")
        void leftTheTeamDuringThePause() {
            contribute(provider(), memory, teamTask(), null);
            env.identity = identity("alice", "team:finance");
            // Their own token is bound on their own resume: the add is not even offered, so
            // the resume finds no tool for the approved call.
            ToolContribution resumed = contribute(provider(), memory, teamTask(), null);
            assertFalse(names(resumed).contains(LibraryTeamAddTool.TOOL_NAME));
            assertEquals(OwnerScope.CONVERSATION, ownerScope());
        }

        @Test
        @DisplayName("the user lost the team during the pause: the refusal says so, also with another team still open to adds")
        void leavingTheTeamIsNamed() {
            contribute(provider(), memory, teamTask(), null);
            env.identity = identity("alice", "team:finance");
            for (var task : List.of(teamTask(), task(List.of(TEAM, "team:finance"), List.of("self", "team"), "TOOL"))) {
                var resolvers = assembled(memory, task);
                var resolver = resolvers.get(LibraryTeamAddTool.TOOL_NAME);
                assertNotNull(resolver, "the approved call can still be told why it does not run");
                assertEquals("the user of this conversation is not a verified member of team engineering now, so nothing was added",
                        resolver.refusalReason(addCall("handbook.pdf", TEAM)));
                assertNull(resolver.refusalReason(addCall("handbook.pdf", "team:unknown\",\"x\":\"")),
                        "a team the agent does not name is not echoed");
            }
            env.identity = identity("alice", TEAM);
            var member = assembled(memory, teamTask()).get(LibraryTeamAddTool.TOOL_NAME);
            assertNull(member.refusalReason(addCall("handbook.pdf", TEAM)), "still a member: whatever changed, it was not this");
        }

        /** The resolvers of the turn as the orchestrator assembles it. */
        private Map<String, ToolRequestResolver> assembled(ConversationMemory m, LlmConfiguration.Task task) {
            return ToolSourceRegistry.newMerger().add(provider(), new ToolAssemblyContext(m, task, null, null, m.getUserId(), AGENT, null))
                    .build().toolRequestResolvers();
        }

        @Test
        @DisplayName("a withdrawn tool's resolver never speaks for another source's tool of that name")
        void anotherToolOfThatNameKeepsItsOwn() {
            env.identity = identity("alice", "team:finance");
            var spec = ToolSpecification.builder().name(LibraryTeamAddTool.TOOL_NAME).description("d").build();
            var other = new ToolContribution(List.of(spec), Map.of(spec.name(), (request, id) -> "x"), Map.of(), Map.of(), List.of(), Map.of(),
                    Map.of());
            var context = new ToolAssemblyContext(memory, teamTask(), null, null, "alice", AGENT, null);
            assertTrue(ToolSourceRegistry.newMerger().add(provider(), context).addContribution("http", other).build().toolRequestResolvers()
                    .isEmpty());
        }

        @Test
        @DisplayName("an approval that arrives without the user's token (a channel button) cannot establish membership")
        void approvalWithoutTokenCannotAdd() {
            contribute(provider(), memory, teamTask(), null);
            env.identity = null;
            ToolContribution resumed = contribute(provider(), memory, teamTask(), null);
            String result = approvedRun(resumed, addCall("handbook.pdf", TEAM),
                    new MandatoryApprovalAttribution("alice", null, ActingAs.USER), true);
            assertTrue(result.startsWith("Not added: the user's current membership"), result);
            assertEquals(OwnerScope.CONVERSATION, ownerScope());
        }

        @Test
        @DisplayName("the approval is bound to the file it showed: a change during the pause of what '1' means is refused")
        void anotherFileUnderTheSameArgumentIsRefused() {
            LibraryToolsProvider provider = provider();
            ToolAssemblyContext ctx = new ToolAssemblyContext(memory, teamTask(), null, null, "alice", AGENT, null);
            ToolContribution paused = provider.contribute(ctx);
            ToolExecutionRequest call = addCall("1", TEAM);
            MandatoryApproval shown = provider.mandatoryApprovals(ctx).get(0).evaluate(call).orElseThrow();
            assertTrue(shown.summaryForApprover().contains("'handbook.pdf'"), shown.summaryForApprover());
            ResolvedRequest pinned = resolve(paused, call);
            assertNotNull(pinned.fingerprint());
            assertFalse(String.valueOf(pinned).replace(pinned.fingerprint(), "").contains(FILE), "the preview holds no reference");

            // While the call waits, the listing changes under the position.
            swapListing();

            ToolContribution resumed = contribute(provider(), memory, teamTask(), null);
            ResolvedRequest again = resolve(resumed, call);
            assertNotEquals(pinned.fingerprint(), again.fingerprint(), "the resume refuses the call");
            var pending = new PendingToolCallBatch.PendingToolCall();
            pending.setCallId(call.id());
            pending.setToolName(call.name());
            pending.setArgumentsRaw(call.arguments());
            pending.setRequestFingerprint(pinned.fingerprint());
            var resumer = new ToolLoopResumer(mock(AgentOrchestrator.class), mock(ToolLoopRunner.class),
                    mock(ToolApprovalGateSupport.class), mock(ChatTranscriptCodec.class), mock(IHitlToolJournalStore.class));
            assertNotNull(resumer.requestChangedSinceApproval(pending, null, resumed.toolRequestResolvers()));
            assertEquals(pinned.fingerprint(), resolve(paused, call).fingerprint(), "one resolution per assembly");
        }

        @Test
        @DisplayName("an approved call that was not pinned to a file is refused by the tool itself")
        void unboundCallRefused() {
            ToolContribution contribution = contribute(provider(), memory, teamTask(), null);
            String result = approvedRun(contribution, addCall("handbook.pdf", TEAM),
                    new MandatoryApprovalAttribution("alice", null, ActingAs.USER), true, null);
            assertTrue(result.startsWith("Not added: 'handbook.pdf' is not, or could not be shown to be"), result);
            assertEquals(OwnerScope.CONVERSATION, ownerScope());
        }

        @Test
        @DisplayName("the listing changing between the resume's check and the execution does not change the file added")
        void listingChangedAfterTheCheck() {
            ToolContribution contribution = contribute(provider(), memory, teamTask(), null);
            ToolExecutionRequest call = addCall("1", TEAM);
            ResolvedRequest pinned = resolve(contribution, call);
            swapListing();
            String result = approvedRun(contribution, call, new MandatoryApprovalAttribution("alice", null, ActingAs.USER), true, pinned);
            assertTrue(result.startsWith("Not added"), result);
            assertFalse(store.getLibraryEntry(ENG.ownerKey(), OTHER_FILE).isPresent(), "the other file stays out");
        }

        /**
         * A file the user never confirmed is now number 1. An upload alone does not do
         * that, because the numbers of a conversation are kept; the kept numbering is
         * dropped here, so that the pin has to hold by itself.
         */
        private void swapListing() {
            memory.getCurrentStep().removeData(MemoryKeys.ATTACHMENTS_NUMBERING.key());
            store.put(OTHER_FILE, "accounts.pdf", "application/pdf", 900, CONV);
        }

        private ToolExecutionRequest secondAddCall() {
            return ToolExecutionRequest.builder().id("c2").name(LibraryTeamAddTool.TOOL_NAME)
                    .arguments(addCall("1", TEAM).arguments()).build();
        }

        @Test
        @DisplayName("two add calls of one batch: each is pinned to the file its own sentence named")
        void eachCallIsPinnedToItsOwnLookup() {
            ToolExecutionRequest first = ToolExecutionRequest.builder().id("c1").name(LibraryTeamAddTool.TOOL_NAME)
                    .arguments(addCall("1", TEAM).arguments()).build();
            String handbook = resolve(contribute(provider(), memory, teamTask(), null), first).fingerprint();

            LibraryToolsProvider provider = provider();
            var ctx = new ToolAssemblyContext(memory, teamTask(), null, null, "alice", AGENT, null);
            ToolContribution contribution = provider.contribute(ctx);
            var rules = provider.mandatoryApprovals(ctx);
            String sentence = MandatoryApprovals.evaluate(rules, first).summaryForApprover();
            assertTrue(sentence.contains("handbook.pdf"), sentence);
            swapListing();
            // The whole batch is classified before any call is pinned.
            String second = MandatoryApprovals.evaluate(rules, secondAddCall()).summaryForApprover();
            assertTrue(second.contains("accounts.pdf"), second);

            assertEquals(handbook, resolve(contribution, first).fingerprint(), "the file the first sentence named");
            assertNotEquals(handbook, resolve(contribution, secondAddCall()).fingerprint());
        }

        @Test
        @DisplayName("pinned before the sentence is written: the sentence names the pinned file")
        void sentenceFollowsThePin() {
            ToolExecutionRequest call = ToolExecutionRequest.builder().id("c1").name(LibraryTeamAddTool.TOOL_NAME)
                    .arguments(addCall("1", TEAM).arguments()).build();
            LibraryToolsProvider provider = provider();
            var ctx = new ToolAssemblyContext(memory, teamTask(), null, null, "alice", AGENT, null);
            ToolContribution contribution = provider.contribute(ctx);
            resolve(contribution, call);
            swapListing();
            String sentence = MandatoryApprovals.evaluate(provider.mandatoryApprovals(ctx), call).summaryForApprover();
            assertTrue(sentence.contains("handbook.pdf"), sentence);
        }

        @Test
        @DisplayName("executed without an approval (a missing rule, a bypass): refused, nothing moves")
        void withoutApprovalRefused() {
            ToolContribution contribution = contribute(provider(), memory, teamTask(), null);
            String result = run(contribution, addCall("handbook.pdf", TEAM));
            assertTrue(result.startsWith("Not added: adding to a team library needs the user's own confirmation"), result);
            assertEquals(OwnerScope.CONVERSATION, ownerScope());
        }

        @Test
        @DisplayName("an ANY_PERMITTED_APPROVER decision, another user's approval or a timeout's automatic approval is not consent")
        void otherApprovalsAreNotConsent() {
            ToolContribution contribution = contribute(provider(), memory, teamTask(), null);
            assertTrue(approvedRun(contribution, addCall("handbook.pdf", TEAM),
                    new MandatoryApprovalAttribution("approver-1", null, ActingAs.APPROVER), true).contains("confirmation"));
            assertTrue(approvedRun(contribution, addCall("handbook.pdf", TEAM),
                    new MandatoryApprovalAttribution("bob", null, ActingAs.USER), true).contains("confirmation"));
            assertTrue(approvedRun(contribution, addCall("handbook.pdf", TEAM),
                    new MandatoryApprovalAttribution("root-admin", "bob", ActingAs.ADMIN_ON_BEHALF), true).contains("confirmation"));
            assertTrue(approvedRun(contribution, addCall("handbook.pdf", TEAM),
                    new MandatoryApprovalAttribution("alice", null, ActingAs.USER), false).contains("confirmation"), "byPerson=false");
            String otherConversation = ApprovedCallScope.run(Protection.ofAgent(AGENT), CONV_2,
                    new MandatoryApprovalAttribution("alice", null, ActingAs.USER), true, () -> run(contribution, addCall("handbook.pdf", TEAM)));
            assertTrue(otherConversation.contains("confirmation"), "an approval made for another conversation");
            assertEquals(OwnerScope.CONVERSATION, ownerScope());
        }

        @Test
        @DisplayName("a team the turn may not add to is refused even with the user's approval")
        void unknownTeamRefused() {
            ToolContribution contribution = contribute(provider(), memory, teamTask(), null);
            String result = approvedRun(contribution, addCall("handbook.pdf", "team:finance"),
                    new MandatoryApprovalAttribution("alice", null, ActingAs.USER), true);
            assertTrue(result.startsWith("Not added: this agent cannot add to the library of 'team:finance'"), result);
            assertEquals(OwnerScope.CONVERSATION, ownerScope());
        }

        @Test
        @DisplayName("a team the turn may read but not add to (the agent is only filed in its space) is refused")
        void readableButNotAddableRefused() {
            env.agentSpace = "team:ops";
            env.identity = identity("alice", TEAM, "team:ops");
            ToolContribution contribution = contribute(provider(), memory, teamTask(), null);
            String result = approvedRun(contribution, addCall("handbook.pdf", "team:ops"),
                    new MandatoryApprovalAttribution("alice", null, ActingAs.USER), true);
            assertTrue(result.startsWith("Not added: this agent cannot add to the library of 'team:ops'"), result);
            assertEquals(OwnerScope.CONVERSATION, ownerScope());
        }

        @Test
        @DisplayName("the service refuses a withheld root itself, whatever the surface passed (I3b)")
        void serviceRefusesWithheld() {
            var caller = new DocumentLibraryService.Caller(LibraryIdentity.verifiedUser(memory, false).orElseThrow(), AGENT, CONV);
            var refusal = assertThrows(DocumentLibraryService.LibraryRefusal.class,
                    () -> library.saveToTeam(caller, ENG, FILE, Set.of(FILE), null, "handbook.pdf", null, DocumentLibraryAudit.Surface.REST));
            assertEquals(DocumentLibraryService.Reason.WITHHELD, refusal.reason());
            assertEquals(OwnerScope.CONVERSATION, ownerScope());
        }

        @Test
        @DisplayName("a root withheld in this conversation (I3b) is not added")
        void withheldRefused() {
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "t", true));
            ToolContribution contribution = contribute(provider(), memory, teamTask(), null);
            String result = approvedRun(contribution, addCall("handbook.pdf", TEAM),
                    new MandatoryApprovalAttribution("alice", null, ActingAs.USER), true);
            assertTrue(result.startsWith("Not added"), result);
            assertEquals(OwnerScope.CONVERSATION, ownerScope());
        }

        @Test
        @DisplayName("while the store cannot say what a refused reference is a view of, no file is named to the approver or added")
        void unresolvedWithheldFilesAreNotAdded() throws Exception {
            String slice = "6560a1b2c3d4e5f6a7b8c9ef";
            store = spy(store.putDerived(slice, "slice.pdf", "application/pdf", FILE, Derivation.Kind.TEXT_PART));
            library = new DocumentLibraryService(store, new SimpleMeterRegistry(), new DocumentCardWriter(memories))
                    .withAudit(new DocumentLibraryAudit(ledger));
            memory = memory(CONV, "alice");
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                    List.of(new Attachment("application/pdf", "slice.pdf", 1, slice))));
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "t", true));
            memory.startNextStep();
            var alice = new MandatoryApprovalAttribution("alice", null, ActingAs.USER);
            doThrow(new IAttachmentStore.AttachmentStoreException("down")).when(store).rootOf(eq(slice), any());

            ToolAssemblyContext ctx = new ToolAssemblyContext(memory, teamTask(), null, null, "alice", AGENT, null);
            LibraryToolsProvider provider = provider();
            ToolContribution contribution = provider.contribute(ctx);
            String sentence = MandatoryApprovals.evaluate(provider.mandatoryApprovals(ctx), addCall("handbook.pdf", TEAM)).summaryForApprover();
            assertFalse(sentence.contains("handbook.pdf"), sentence);
            String unresolved = approvedRun(contribution, addCall("handbook.pdf", TEAM), alice, true);
            assertTrue(unresolved.startsWith("Not added: whether this file may be added could not be checked"), unresolved);
            assertEquals(OwnerScope.CONVERSATION, ownerScope());

            doReturn(FILE).when(store).rootOf(eq(slice), any());
            // The store answers now: the file's own root is withheld.
            LibraryToolsProvider answering = provider();
            answering.contribute(ctx);
            String withheld = MandatoryApprovals.evaluate(answering.mandatoryApprovals(ctx), addCall("handbook.pdf", TEAM)).summaryForApprover();
            assertTrue(withheld.contains("a file of this conversation"), withheld);
            assertFalse(withheld.contains("handbook.pdf"), withheld);
            String resolved = approvedRun(contribute(provider(), memory, teamTask(), null), addCall("handbook.pdf", TEAM), alice, true);
            assertTrue(resolved.startsWith("Not added: no file named"), resolved);
            assertEquals(OwnerScope.CONVERSATION, ownerScope());
        }

        @Test
        @DisplayName("not offered: an agent whose library.teams does not name the team, a non-member, no team scope, a group turn")
        void notOffered() {
            assertFalse(names(contribute(provider(), memory, task(List.of(), List.of("self", "team"), "TOOL"), null))
                    .contains(LibraryTeamAddTool.TOOL_NAME), "library.teams empty");
            env.agentSpace = TEAM;
            assertFalse(names(contribute(provider(), memory, task(List.of(), List.of("self", "team"), "TOOL"), null))
                    .contains(LibraryTeamAddTool.TOOL_NAME), "being filed in the space lets an agent read, not add");
            env.agentSpace = null;
            assertFalse(names(contribute(provider(), memory, task(List.of(TEAM), List.of("self"), "TOOL"), null))
                    .contains(LibraryTeamAddTool.TOOL_NAME), "no team scope");
            assertFalse(names(contribute(provider(), memory, task(List.of(TEAM), List.of("self", "team"), "NEVER"), null))
                    .contains(LibraryTeamAddTool.TOOL_NAME), "promote NEVER");
            env.identity = identity("alice", "team:finance");
            assertFalse(names(contribute(provider(), memory(CONV_2, "alice"), teamTask(), null)).contains(LibraryTeamAddTool.TOOL_NAME),
                    "not a member by the current token");
            env.identity = identity("alice", TEAM);
            env.group = new GroupFacts("alice", TEAM, List.of(), false);
            assertFalse(names(contribute(provider(), memory(CONV_2, "alice"), teamTask(), "g-1")).contains(LibraryTeamAddTool.TOOL_NAME),
                    "a group member turn never pauses for the user");
            env.group = null;
            env.enabled = false;
            assertFalse(names(contribute(provider(), memory(CONV_2, "alice"), teamTask(), null)).contains(LibraryTeamAddTool.TOOL_NAME),
                    "team libraries off");
        }

        @Test
        @DisplayName("on the resume after somebody else's approval the tool is offered from the user's snapshot — never the approver's teams")
        void resumeUsesTheSnapshot() {
            contribute(provider(), memory, teamTask(), null); // the user's own turn writes the snapshot
            assertEquals(List.of(TEAM), memory.getCurrentStep().getData(TeamLibraryTurn.KEY_MEMBERSHIP).getResult());

            // An administrator who is in no team approves: the resume binds them as
            // approver.
            env.identity = identity("root-admin");
            env.approverBound = true;
            ToolContribution resumed = contribute(provider(), memory, teamTask(), null);
            assertTrue(names(resumed).contains(LibraryTeamAddTool.TOOL_NAME), "the user's membership, from the snapshot");
        }

        @Test
        @DisplayName("end to end: pinned at the pause by the gate, checked by the resumer, run as the owner's own resume with the real "
                + "identity binding")
        void pinnedAtThePauseAndAddedOnTheOwnersResume() throws Exception {
            var identities = new CallerIdentityContext(mock(SecurityIdentity.class), mock(CurrentVertxRequest.class));
            @SuppressWarnings("unchecked")
            Instance<CallerIdentityContext> instance = mock(Instance.class);
            when(instance.isResolvable()).thenReturn(true);
            when(instance.get()).thenReturn(identities);
            var environment = new TeamLibraryEnvironment(null, null, null, null, instance) {
                @Override
                public boolean enabled() {
                    return true;
                }

                @Override
                public Optional<String> spaceOf(String resourceId) {
                    return Optional.empty();
                }
            };
            CallerIdentity owner = identity("alice", TEAM);
            ToolExecutionRequest call = addCall("handbook.pdf", TEAM);

            // The pause, on the user's own turn.
            var pending = identities.withIdentity(owner, () -> {
                var provider = new LibraryToolsProvider(store, library, DocumentSettings.none(), environment);
                var ctx = new ToolAssemblyContext(memory, teamTask(), null, null, "alice", AGENT, null);
                ToolContribution paused = provider.contribute(ctx);
                var gated = new ToolApprovalGate().classify(List.of(call), paused.toolSources(), Map.of(), null, ClearedToolCalls.none(),
                        provider.mandatoryApprovals(ctx));
                return new ToolApprovalGateSupport(mock(ChatTranscriptCodec.class, RETURNS_DEEP_STUBS)).buildPendingBatch(List.of(), gated,
                        teamTask(), memory, 0, List.of(), List.of(), 0, 0, paused.toolSources(), null, 1_000, Map.of(), null,
                        paused.toolRequestResolvers()).getCalls().get(0);
            }).call();
            assertNotNull(pending.getRequestFingerprint(), "the gate pinned the add");

            var resumer = new ToolLoopResumer(mock(AgentOrchestrator.class), mock(ToolLoopRunner.class),
                    mock(ToolApprovalGateSupport.class), mock(ChatTranscriptCodec.class), mock(IHitlToolJournalStore.class));
            // The resume, as ConversationHitlService binds it for the owner's approval.
            String result = identities.withIdentity(owner, () -> identities.callAsApprover(() -> {
                ToolContribution resumed = contribute(
                        new LibraryToolsProvider(store, library, DocumentSettings.none(), environment), memory, teamTask(), null);
                var resolvers = resumed.toolRequestResolvers();
                assertNull(resumer.requestChangedSinceApproval(pending, null, resolvers));
                assertNull(resumer.targetsOwnConversation(pending, null, resolvers, CONV));
                assertNull(resumer.selfUngating(pending, null, resolvers, AGENT));
                var approved = new ApprovedCallScope.ApprovedCall(call.name(), call.id(), call.arguments(), pending.getRequestFingerprint(),
                        false);
                return ApprovedCallScope.run(Protection.ofAgent(AGENT), CONV,
                        new MandatoryApprovalAttribution("alice", null, ActingAs.USER), approved, true, () -> run(resumed, call));
            })).call();
            assertTrue(result.startsWith("Added"), result);
        }

        @Test
        @DisplayName("through persistence: the snapshot survives a store round-trip, and an attribution MandatoryApproverCheck produced adds")
        void throughPersistenceAndTheRealApproverCheck() {
            LibraryToolsProvider provider = provider();
            ToolAssemblyContext ctx = new ToolAssemblyContext(memory, teamTask(), null, null, "alice", AGENT, null);
            ToolContribution paused = provider.contribute(ctx);
            ToolExecutionRequest call = addCall("handbook.pdf", TEAM);
            var gated = new ToolApprovalGate().classify(List.of(call), paused.toolSources(), Map.of(), null, ClearedToolCalls.none(),
                    provider.mandatoryApprovals(ctx));
            MandatoryApproval approval = gated.mandatoryOf(gated.gated().get(0));
            ResolvedRequest pinned = resolve(paused, call);

            // The pause is stored and loaded again, as the resume does.
            IConversationMemory restored = ConversationMemoryUtilities
                    .convertConversationMemorySnapshot(ConversationMemoryUtilities.convertConversationMemory(memory));
            assertEquals(List.of(TEAM), restored.getCurrentStep().getData(TeamLibraryTurn.KEY_MEMBERSHIP).getResult());
            assertEquals(Provenance.VERIFIED, restored.getResolutionProvenance());

            var pending = new PendingToolCallBatch.PendingToolCall();
            pending.setCallId(call.id());
            pending.setToolName(call.name());
            pending.setSource("builtin");
            pending.setArgumentsRaw(call.arguments());
            pending.setMandatoryReasonCode(approval.reasonCode());
            pending.setMandatoryApprover(approval.approver().name());
            pending.setMandatorySummary(approval.summaryForApprover());
            var batch = new PendingToolCallBatch();
            batch.setPauseEpoch("epoch-1");
            batch.setCalls(new ArrayList<>(List.of(pending)));
            var decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            decision.setDecidedBy("root-admin");
            decision.setNote("alice asked on the phone");
            MandatoryApprovalAttribution attribution = MandatoryApproverCheck.enforce(batch, decision,
                    new CallerIdentity("token", "root-admin", "test", Map.of(), true), "alice", restored.getResolutionProvenance());

            // The user's own resume: their current token is bound, and the restored
            // memory carries what the pause needs.
            var own = new HitlDecision();
            own.setVerdict(HitlVerdict.APPROVED);
            own.setDecidedBy("alice");
            attribution = MandatoryApproverCheck.enforce(batch, own,
                    new CallerIdentity("token", "alice", "test", Map.of(), false, List.of(TEAM)), "alice",
                    restored.getResolutionProvenance());
            LibraryToolsProvider resumedProvider = provider();
            ToolContribution resumed = resumedProvider
                    .contribute(new ToolAssemblyContext(restored, teamTask(), null, null, "alice", AGENT, null));
            assertEquals(pinned.fingerprint(), resolve(resumed, call).fingerprint(), "the unchanged file passes the pin");
            var accepted = attribution;
            String result = approvedRun(resumed, call, accepted, true, pinned);
            assertTrue(result.startsWith("Added"), result);
            LibraryEntry entry = store.getLibraryEntry(ENG.ownerKey(), FILE).orElseThrow();
            assertEquals("alice", entry.approvedBy());
            assertNull(entry.onBehalfOf());
        }

        @Test
        @DisplayName("with an approver bound, even an identity of the user's own is not read: the snapshot of the user's turn decides")
        void approverBoundReadsTheSnapshotOnly() {
            env.identity = identity("alice"); // the user's own turn: in no team
            assertFalse(names(contribute(provider(), memory, teamTask(), null)).contains(LibraryTeamAddTool.TOOL_NAME));
            env.identity = identity("alice", TEAM);
            env.approverBound = true;
            assertFalse(names(contribute(provider(), memory, teamTask(), null)).contains(LibraryTeamAddTool.TOOL_NAME),
                    "a resume never refreshes membership from whatever identity is bound");
        }

        @Test
        @DisplayName("an approver's own teams never admit the user: no snapshot, no team")
        void approverTeamsNeverCount() {
            env.identity = identity("root-admin", TEAM);
            env.approverBound = true;
            ToolContribution resumed = contribute(provider(), memory, teamTask(), null);
            assertFalse(names(resumed).contains(LibraryTeamAddTool.TOOL_NAME));
        }

        private OwnerScope ownerScope() {
            try {
                return store.ownerOf(FILE, CONV).scope();
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }
    }

    // ------------------------------------------------------------------ read

    @Nested
    @DisplayName("listing and opening")
    class Read {

        private void addAsAlice() {
            ToolContribution contribution = contribute(provider(), memory, teamTask(), null);
            assertTrue(approvedRun(contribution, addCall("handbook.pdf", TEAM),
                    new MandatoryApprovalAttribution("alice", null, ActingAs.USER), true).startsWith("Added"));
        }

        private static ToolExecutionRequest call(String name, String args) {
            return ToolExecutionRequest.builder().id("r").name(name).arguments(args).build();
        }

        @Test
        @DisplayName("a member lists team:<path>/<slug> and opens it in another conversation; no memory card is written")
        void memberListsAndOpens() throws Exception {
            addAsAlice();
            ConversationMemory bobs = memory(CONV_2, "bob");
            env.identity = identity("bob", TEAM);
            ToolContribution contribution = contribute(provider(), bobs, task(List.of(TEAM), List.of("self"), "NEVER"), null);

            String listed = run(contribution, call("listLibraryDocuments", "{}"));
            assertTrue(listed.contains("team:engineering/handbook — \"Handbook\""), listed);
            assertTrue(listed.contains("team library of engineering"), listed);
            assertFalse(listed.contains(FILE), "never a reference");

            String opened = run(contribution, call("openLibraryDocument", "{\"name\":\"team:engineering/handbook\"}"));
            assertTrue(opened.startsWith("Opened team:engineering/handbook in this conversation"), opened);
            assertTrue(store.isGranted(FILE, CONV_2));
            // A card is recalled into later conversations without a team check.
            verify(memories, never()).upsert(any());
            assertTrue(audited().stream().anyMatch(e -> "TEAM_LIBRARY_OPENED".equals(e.input().get("action")) && "bob".equals(e.userId())));
        }

        @Test
        @DisplayName("a filtered listing is audited as a search, without the query")
        void searchAudited() {
            addAsAlice();
            ToolContribution contribution = contribute(provider(), memory(CONV_2, "alice"), teamTask(), null);
            run(contribution, call("listLibraryDocuments", "{\"query\":\"secret merger plans\"}"));
            AuditEntry searched = audited().stream().filter(e -> "TEAM_LIBRARY_SEARCHED".equals(e.input().get("action"))).findFirst()
                    .orElseThrow();
            assertFalse(String.valueOf(searched.output()).contains("merger"), "no query text in the ledger");
            assertNotNull(searched.output().get("matched"));
        }

        @Test
        @DisplayName("an agent without the library.teams entry and not filed in the space cannot list or open the team")
        void agentNotEntitled() {
            addAsAlice();
            ToolContribution contribution = contribute(provider(), memory(CONV_2, "alice"), task(List.of(), List.of("self"), "NEVER"), null);
            String listed = run(contribution, call("listLibraryDocuments", "{}"));
            assertFalse(listed.contains("team:engineering"), listed);
            String opened = run(contribution, call("openLibraryDocument", "{\"name\":\"team:engineering/handbook\"}"));
            assertTrue(opened.startsWith("No document of that name"), opened);
            assertFalse(store.isGranted(FILE, CONV_2));
        }

        @Test
        @DisplayName("an agent filed in the team space reads it without a library.teams entry")
        void agentFiledInTheSpaceReads() {
            addAsAlice();
            env.agentSpace = TEAM;
            ToolContribution contribution = contribute(provider(), memory(CONV_2, "alice"), task(List.of(), List.of("self"), "NEVER"), null);
            assertTrue(run(contribution, call("listLibraryDocuments", "{}")).contains("team:engineering/handbook"));
        }

        @Test
        @DisplayName("a member who left (no longer in the token) cannot open it; a self-asserted user gets no library at all")
        void leaverAndSelfAsserted() {
            addAsAlice();
            env.identity = identity("alice");
            ToolContribution contribution = contribute(provider(), memory(CONV_2, "alice"), teamTask(), null);
            assertTrue(run(contribution, call("openLibraryDocument", "{\"name\":\"team:engineering/handbook\"}")).startsWith("No document"));
            ConversationMemory selfAsserted = memory(CONV_2, "alice");
            selfAsserted.setResolutionProvenance(Provenance.SELF_ASSERTED);
            env.identity = identity("alice", TEAM);
            assertEquals(List.of(), names(contribute(provider(), selfAsserted, teamTask(), null)));
        }

        @Test
        @DisplayName("group turn: admitted only when the starter is a member and the group is filed in the space, with no outside HUMAN")
        void groupTurns() {
            addAsAlice();
            LlmConfiguration.Task readTask = task(List.of(TEAM), List.of("self"), "NEVER");
            env.group = new GroupFacts("alice", TEAM, List.of(), false);
            assertTrue(run(contribute(provider(), memory(CONV_2, "alice"), readTask, "g-1"), call("listLibraryDocuments", "{}"))
                    .contains("team:engineering/handbook"), "filed, starter a member");
            env.group = new GroupFacts("alice", "team:sales", List.of(), false);
            assertFalse(run(contribute(provider(), memory(CONV_2, "alice"), readTask, "g-1"), call("listLibraryDocuments", "{}"))
                    .contains("team:engineering"), "group filed elsewhere");
            env.group = new GroupFacts("alice", TEAM, List.of("carol"), false);
            assertFalse(run(contribute(provider(), memory(CONV_2, "alice"), readTask, "g-1"), call("listLibraryDocuments", "{}"))
                    .contains("team:engineering"), "an outside HUMAN member");
            env.group = null; // unreadable discussion
            assertFalse(run(contribute(provider(), memory(CONV_2, "alice"), readTask, "g-1"), call("listLibraryDocuments", "{}"))
                    .contains("team:engineering"), "an unreadable discussion fails closed");
        }

        @Test
        @DisplayName("a HUMAN member joining while the turn runs closes listing and opening")
        void rosterChangeDuringTheTurn() {
            addAsAlice();
            env.group = new GroupFacts("alice", TEAM, List.of(), false);
            ToolContribution contribution = contribute(provider(), memory(CONV_2, "alice"),
                    task(List.of(TEAM), List.of("self"), "NEVER"), "g-1");
            assertTrue(run(contribution, call("listLibraryDocuments", "{}")).contains("team:engineering/handbook"));

            env.group = new GroupFacts("alice", TEAM, List.of("carol"), false);
            assertFalse(run(contribution, call("listLibraryDocuments", "{}")).contains("team:engineering"));
            assertTrue(run(contribution, call("openLibraryDocument", "{\"name\":\"team:engineering/handbook\"}"))
                    .startsWith("No document"));
            assertFalse(store.isGranted(FILE, CONV_2));
        }

        @Test
        @DisplayName("WP-5b.3: a cadence run reads the documents of its space only while the space exists")
        void cadenceRunOfAnOrphanedTeam() {
            addAsAlice();
            env.identity = null;
            env.group = new GroupFacts(null, TEAM, List.of(), true);
            env.cadenceRun = new GroupConversation();
            env.cadenceRun.setCadenceLibrarySpace(TEAM);
            ConversationMemory unattended = memory(CONV_2, "system:standing-team");
            unattended.setDiscussionTurn("g-1", true);
            var readTask = task(List.of(TEAM), List.of("self"), "NEVER");
            assertTrue(run(contribute(provider(), unattended, readTask, "g-1"), call("listLibraryDocuments", "{}"))
                    .contains("team:engineering/handbook"), "the space exists");
            env.orphaned = true;
            var orphaned = contribute(provider(), unattended, readTask, "g-1");
            assertFalse(names(orphaned).contains("listLibraryDocuments"), "its space is gone");
            assertFalse(names(orphaned).contains("openLibraryDocument"));
        }

        @Test
        @DisplayName("an unreadable roster is an outside member, even for a user whose id is 'unverifiable'")
        void unreadableRosterIsOutside() {
            addAsAlice();
            ConversationMemory odd = memory(CONV_2, "unverifiable");
            env.identity = identity("unverifiable", TEAM);
            env.group = new GroupFacts("unverifiable", TEAM, List.of(), false, true);
            ToolContribution contribution = contribute(provider(), odd, task(List.of(TEAM), List.of("self"), "NEVER"), "g-1");
            assertFalse(run(contribution, call("listLibraryDocuments", "{}")).contains("team:engineering"));
        }

        /** The list and open of a turn, in a conversation that has not opened it. */
        private void assertNoTeamLibrary(ToolContribution contribution) {
            String listed = run(contribution, call("listLibraryDocuments", "{}"));
            assertFalse(listed.contains("team:engineering"), listed);
            String opened = run(contribution, call("openLibraryDocument", "{\"name\":\"team:engineering/handbook\"}"));
            assertTrue(opened.startsWith("No document of that name"), opened);
            assertFalse(store.isGranted(FILE, CONV_2));
        }

        @Test
        @DisplayName("resumed by an administrator for the user: the membership saved before the pause lists and opens nothing")
        void resumedByAnAdministrator() {
            addAsAlice();
            ConversationMemory paused = memory(CONV_2, "alice");
            contribute(provider(), paused, teamTask(), null); // alice is a member when the turn starts
            // She leaves the team during the pause; an administrator resumes for her.
            env.identity = identity("root-admin", TEAM);
            env.approverBound = true;
            assertNoTeamLibrary(contribute(provider(), paused, teamTask(), null));
        }

        @Test
        @DisplayName("resumed without any token (a channel button, a timeout): no team library")
        void resumedWithoutAToken() {
            addAsAlice();
            ConversationMemory paused = memory(CONV_2, "alice");
            contribute(provider(), paused, teamTask(), null);
            env.identity = null;
            assertNoTeamLibrary(contribute(provider(), paused, teamTask(), null));
        }

        @Test
        @DisplayName("the personal library of a turn without a team membership is unaffected")
        void personalLibraryUnaffected() throws Exception {
            addAsAlice();
            store.put(OTHER_FILE, "notes.pdf", "application/pdf", 10, CONV);
            store.promote(OTHER_FILE, CONV, new OwnerRef(OwnerScope.USER, LibraryIdentity.ownerKeyOf("alice"), "alice"),
                    new LibraryMeta("My notes", "my-notes", null, null));
            env.identity = null;
            String listed = run(contribute(provider(), memory(CONV_2, "alice"), teamTask(), null), call("listLibraryDocuments", "{}"));
            assertTrue(listed.contains("mine/my-notes"), listed);
            assertFalse(listed.contains("team:engineering"), listed);
        }

        @Test
        @DisplayName("a document that left the team between the lookup and the grant is not granted")
        void movedBetweenLookupAndGrant() throws Exception {
            addAsAlice();
            TeamSpace ops = TeamSpace.parse("team:ops").orElseThrow();
            var moving = spy(store);
            doAnswer(invocation -> {
                moving.moveOwner(FILE, ENG.ownerKey(), new OwnerRef(OwnerScope.TEAM, ops.ownerKey(), null));
                return invocation.callRealMethod();
            }).when(moving).grantAccessIfOwnedBy(anyString(), anyString(), anyString());
            library = new DocumentLibraryService(moving, new SimpleMeterRegistry(), new DocumentCardWriter(memories))
                    .withAudit(new DocumentLibraryAudit(ledger));
            ToolContribution contribution = contribute(
                    new LibraryToolsProvider(moving, library, DocumentSettings.none(), env), memory(CONV_2, "alice"), teamTask(), null);

            String opened = run(contribution, call("openLibraryDocument", "{\"name\":\"team:engineering/handbook\"}"));
            assertTrue(opened.startsWith("No document of that name"), opened);
            assertFalse(moving.isGranted(FILE, CONV_2), "no grant under the new owner");
        }

        @Test
        @DisplayName("a conversation an A2A peer reached lists, opens and adds nothing of a team library")
        void a2aPeerConversation() {
            addAsAlice();
            var conversations = mock(IConversationMemoryStore.class);
            when(conversations.isA2aPeer(CONV_2)).thenReturn(true);
            library.useConversationStore(conversations);
            ToolContribution contribution = contribute(provider(), memory(CONV_2, "alice"), teamTask(), null);
            assertFalse(run(contribution, call("listLibraryDocuments", "{\"scope\":\"team\"}")).contains("handbook"));
            assertFalse(run(contribution, call("openLibraryDocument", "{\"name\":\"team:engineering/handbook\"}")).startsWith("Opened"));
            assertFalse(store.isGranted(FILE, CONV_2));
        }

        @Test
        @DisplayName("removing a team document is not a model's: refused, the document stays")
        void removeRefused() {
            addAsAlice();
            ToolContribution contribution = contribute(provider(), memory(CONV_2, "alice"), teamTask(), null);
            String removed = run(contribution, call("removeFromLibrary", "{\"name\":\"team:engineering/handbook\"}"));
            assertTrue(removed.startsWith("Not removed: a team document is removed by the member who added it"), removed);
            assertFalse(store.getLibraryEntry(ENG.ownerKey(), FILE).orElseThrow().removed());
        }
    }
}
