/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.GroupHandoffConfig;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.HandoffTarget;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.TeamHandoffConfig;
import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.job.DocumentProcessing.Phase;
import ai.labs.eddi.engine.documents.job.DocumentProcessing.Status;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit.Surface;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryTurn.GroupFacts;
import ai.labs.eddi.engine.documents.library.team.TeamSpace;
import ai.labs.eddi.engine.hitl.tools.ApprovedCallScope;
import ai.labs.eddi.engine.hitl.tools.ApproverRule;
import ai.labs.eddi.engine.hitl.tools.ChatTranscriptCodec;
import ai.labs.eddi.engine.hitl.tools.ClearedToolCalls;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.hitl.tools.MandatoryApproval;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalAttribution;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalAttribution.ActingAs;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalRule;
import ai.labs.eddi.engine.hitl.tools.SelfUngatingGuard.Protection;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalGate;
import ai.labs.eddi.engine.internal.groups.LiveDiscussionRegistry;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.runtime.internal.handoff.HandoffRequest;
import ai.labs.eddi.engine.runtime.internal.handoff.HandoffResult;
import ai.labs.eddi.engine.runtime.internal.handoff.TeamHandoffService;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.security.ResolutionPrincipal.Provenance;
import ai.labs.eddi.modules.llm.impl.orchestration.ToolApprovalGateSupport;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.impl.LibraryTeamAddTool;
import ai.labs.eddi.modules.llm.tools.impl.TeamHandoffFiles;
import ai.labs.eddi.modules.llm.tools.impl.TeamHandoffTool;
import ai.labs.eddi.modules.llm.tools.spi.ToolAssemblyContext;
import ai.labs.eddi.modules.llm.tools.spi.ToolContribution;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WP-7.4 at the provider: when {@code handoff_to_team} gains its
 * {@code attachments} argument (exactly when the turn could
 * {@code addToTeamLibrary} the receiving team), the mandatory approval no
 * pattern can switch off, the reasons a target takes no files, the membership
 * snapshot on the resume, and the pickup by the receiving team.
 */
@DisplayName("handoff_to_team — files, at the provider")
class TeamHandoffFilesProviderTest {

    static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    static final String CONV_2 = "64b7f0c2a1d3e4f5a6b7c8da";
    static final String AGENT = "6560a1b2c3d4e5f6a7b8ca01";
    static final String FILE = "6560a1b2c3d4e5f6a7b8c9d0";
    static final String FILE_2 = "6560a1b2c3d4e5f6a7b8c9d1";
    static final String VIEW = "6560a1b2c3d4e5f6a7b8c9d2";
    static final String TEAM = "team:engineering";
    static final TeamSpace ENG = TeamSpace.parse(TEAM).orElseThrow();
    static final String ENG_GROUP = "eng-group";
    static final String SALES_GROUP = "sales-group";
    static final String LOOSE_GROUP = "loose-group";

    InMemoryAttachmentStore store;
    DocumentLibraryService library;
    Env env;
    ConversationMemory memory;
    IAgentGroupStore groupStore;

    /** Explicit facts: where each resource is filed, who calls. */
    static final class Env extends TeamLibraryEnvironment {
        boolean enabled = true;
        final Map<String, String> spaces = new HashMap<>(Map.of(ENG_GROUP, TEAM, SALES_GROUP, "team:sales"));
        GroupFacts group;
        CallerIdentity identity;
        boolean approverBound;
        boolean orphaned;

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
            return Optional.ofNullable(spaces.get(resourceId));
        }

        @Override
        public Optional<GroupFacts> group(String groupConversationId) {
            return Optional.ofNullable(group);
        }

        @Override
        protected Optional<GroupConversation> cadenceRunOf(String groupConversationId, String memberConversationId) {
            return group(groupConversationId).filter(GroupFacts::cadenceRun).map(facts -> {
                var run = new GroupConversation();
                run.setCadenceLibrarySpace(facts.cadenceLibrarySpaceId());
                return run;
            });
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
        library = new DocumentLibraryService(store, new SimpleMeterRegistry());
        env = new Env();
        env.identity = identity("alice", TEAM);
        memory = memory(CONV, "alice");
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                List.of(new Attachment("application/pdf", "handbook.pdf", 1200, FILE))));
        groupStore = mock(IAgentGroupStore.class);
        when(groupStore.getCurrentResourceId(any())).thenAnswer(inv -> resourceId(inv.getArgument(0)));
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

    static CallerIdentity identity(String user, String... teams) {
        return new CallerIdentity("token", user, null, Map.of(), false, List.of(teams));
    }

    static ConversationMemory memory(String conversationId, String user) {
        var m = new ConversationMemory(conversationId, AGENT, 1, user);
        m.setResolutionProvenance(Provenance.VERIFIED);
        return m;
    }

    /**
     * An agent with a handoff policy (targets eng, sales, loose) and a documents
     * block.
     */
    static LlmConfiguration.Task task(Boolean handoffFiles, List<String> teams, List<String> scopes) {
        var task = new LlmConfiguration.Task();
        task.setId("t");
        task.setEnableBuiltInTools(true);
        task.setTeamHandoff(new TeamHandoffConfig(List.of(new HandoffTarget("eng", ENG_GROUP, "Engineering", null),
                new HandoffTarget("sales", SALES_GROUP, "Sales", null), new HandoffTarget("loose", LOOSE_GROUP, "Not filed", null)), 0, 0, 0));
        var documents = new DocumentsConfig();
        var lib = new DocumentsConfig.Library();
        lib.setEnabled(true);
        lib.setPromote("TOOL");
        lib.setScopes(scopes);
        lib.setTeams(teams);
        documents.setLibrary(lib);
        if (handoffFiles != null) {
            var sharing = new DocumentsConfig.Sharing();
            sharing.setHandoff(handoffFiles);
            documents.setSharing(sharing);
        }
        task.setDocuments(documents);
        return task;
    }

    static LlmConfiguration.Task filesTask() {
        return task(true, List.of(TEAM), List.of("self", "team"));
    }

    TeamHandoffToolsProvider provider() {
        return new TeamHandoffToolsProvider(new LiveDiscussionRegistry(), groupStore, mock(TeamHandoffService.class),
                new HandoffFileSupport(store, library, DocumentSettings.none(), env));
    }

    static ToolAssemblyContext ctx(ConversationMemory m, LlmConfiguration.Task task, String group) {
        return new ToolAssemblyContext(m, task, null, null, m.getUserId(), AGENT, group);
    }

    static JsonObjectSchema schema(ToolContribution contribution) {
        return (JsonObjectSchema) contribution.specs().get(0).parameters();
    }

    static ToolExecutionRequest call(String team, String attachments) {
        return ToolExecutionRequest.builder().id("c1").name(TeamHandoffTool.TOOL_NAME).arguments("{\"team\":\"" + team
                + "\",\"subject\":\"S\",\"description\":\"D\"" + (attachments != null ? ",\"attachments\":" + attachments : "") + "}").build();
    }

    // ------------------------------------------------------------------ spec

    @Nested
    @DisplayName("the argument")
    class Argument {

        @Test
        @DisplayName("with sharing.handoff off (or unset) the spec is exactly the spec without file support, and no rule is attached")
        void offMeansUnchangedSpec() {
            ToolSpecification without = new TeamHandoffToolsProvider(new LiveDiscussionRegistry(), groupStore, mock(TeamHandoffService.class))
                    .contribute(ctx(memory, task(null, List.of(TEAM), List.of("self", "team")), null)).specs().get(0);
            for (Boolean flag : Arrays.asList(null, false)) {
                TeamHandoffToolsProvider provider = provider();
                ToolAssemblyContext c = ctx(memory, task(flag, List.of(TEAM), List.of("self", "team")), null);
                ToolContribution contribution = provider.contribute(c);
                assertEquals(without, contribution.specs().get(0), String.valueOf(flag));
                assertEquals(List.of(), provider.mandatoryApprovals(c));
            }
            assertEquals(TeamHandoffToolsProviderSpecs.ARGUMENTS_WITHOUT_FILES, schema(provider()
                    .contribute(ctx(memory, task(false, List.of(TEAM), List.of("self", "team")), null))).properties().keySet().stream().toList());
        }

        @Test
        @DisplayName("on, with a target the turn may add to: an attachments argument naming the teams that take files")
        void offeredWithAnEligibleTarget() {
            ToolContribution contribution = provider().contribute(ctx(memory, filesTask(), null));
            JsonObjectSchema schema = schema(contribution);
            List<String> expected = new ArrayList<>(TeamHandoffToolsProviderSpecs.ARGUMENTS_WITHOUT_FILES);
            expected.add(TeamHandoffTool.ARG_ATTACHMENTS);
            assertEquals(expected, schema.properties().keySet().stream().toList(), "declared parameters equal the ones the executor reads");
            String description = contribution.specs().get(0).description();
            assertTrue(description.contains("can go with a handoff to: eng."), description);
            assertFalse(description.contains("to: eng, sales"), description);
        }

        @Test
        @DisplayName("on, but no target the turn may add to: no argument (a tool that always refuses invites retries)")
        void noEligibleTargetNoArgument() {
            env.identity = identity("alice", "team:finance");
            ToolContribution contribution = provider().contribute(ctx(memory(CONV_2, "alice"), filesTask(), null));
            assertFalse(schema(contribution).properties().containsKey(TeamHandoffTool.ARG_ATTACHMENTS));
        }
    }

    // ----------------------------------------------------------- eligibility

    @Nested
    @DisplayName("which targets take files")
    class Eligibility {

        TeamHandoffFiles bind(ConversationMemory m, LlmConfiguration.Task task) {
            return new HandoffFileSupport(store, library, DocumentSettings.none(), env).bind(m, task, task.getTeamHandoff().targets());
        }

        @Test
        @DisplayName("exactly the addToTeamLibrary conditions; each refusal names its reason")
        void reasons() {
            TeamHandoffFiles files = bind(memory, filesTask());
            assertTrue(files.spaceFor(target("eng")).isPresent());
            assertEquals(ENG.ownerKey(), files.spaceFor(target("eng")).get().ownerKey());
            assertTrue(files.refusalFor(target("sales")).contains("library.teams does not name team sales"), files.refusalFor(target("sales")));
            assertTrue(files.refusalFor(target("loose")).contains("not filed in a team space"), files.refusalFor(target("loose")));

            env.identity = identity("alice", "team:finance");
            TeamHandoffFiles notMember = bind(memory(CONV_2, "alice"), filesTask());
            assertTrue(notMember.spaceFor(target("eng")).isEmpty());
            assertTrue(notMember.refusalFor(target("eng")).contains("not a verified member of team engineering"),
                    notMember.refusalFor(target("eng")));

            env.identity = identity("alice", TEAM);
            TeamHandoffFiles noScope = bind(memory(CONV_2, "alice"), task(true, List.of(TEAM), List.of("self")));
            assertTrue(noScope.spaceFor(target("eng")).isEmpty());
            assertTrue(noScope.refusalFor(target("eng")).contains("team library scope"), noScope.refusalFor(target("eng")));
        }

        @Test
        @DisplayName("a team path so long that the document list could not stay whole in a task takes no files")
        void longTeamPath() {
            String path = "team:" + "a".repeat(201);
            env.spaces.put(ENG_GROUP, path);
            env.identity = identity("alice", path);
            TeamHandoffFiles files = bind(memory, task(true, List.of(path), List.of("self", "team")));
            assertTrue(files.spaceFor(target("eng")).isEmpty());
            assertTrue(files.refusalFor(target("eng")).contains("too long"), files.refusalFor(target("eng")));
        }

        @Test
        @DisplayName("refused everywhere: libraries off, library or promote off, a self-asserted user; null with sharing.handoff off")
        void refusedEverywhere() {
            assertNull(bind(memory, task(false, List.of(TEAM), List.of("self", "team"))));
            assertNull(bind(memory, task(null, List.of(TEAM), List.of("self", "team"))));

            var noPromote = filesTask();
            noPromote.getDocuments().getLibrary().setPromote("NEVER");
            assertFalse(bind(memory, noPromote).offered());
            assertTrue(bind(memory, noPromote).refusalFor(target("eng")).contains("may not add files"));

            ConversationMemory selfAsserted = memory(CONV_2, "alice");
            selfAsserted.setResolutionProvenance(Provenance.SELF_ASSERTED);
            assertFalse(bind(selfAsserted, filesTask()).offered());
            assertTrue(bind(selfAsserted, filesTask()).refusalFor(target("eng")).contains("not verified"));

            env.enabled = false;
            assertFalse(bind(memory, filesTask()).offered());
            assertTrue(bind(memory, filesTask()).refusalFor(target("eng")).contains("not enabled"));
        }

        @Test
        @DisplayName("on the resume after an approval, membership is the user's own snapshot — never the approver's teams")
        void resumeUsesTheSnapshot() {
            assertTrue(bind(memory, filesTask()).offered()); // the user's own turn writes the snapshot
            assertEquals(List.of(TEAM), memory.getCurrentStep().getData(HandoffFileSupport.KEY_MEMBERSHIP).getResult());

            env.approverBound = true;
            env.identity = identity("root-admin");
            assertTrue(bind(memory, filesTask()).offered(), "the snapshot carries the resume");

            // An approver binding carries no teams (WP-5b.0): the token must not be
            // re-read and the snapshot overwritten.
            env.identity = identity("alice");
            assertTrue(bind(memory, filesTask()).offered(), "still offered, so that the call is told why it cannot run");
            assertEquals(List.of(TEAM), memory.getCurrentStep().getData(HandoffFileSupport.KEY_MEMBERSHIP).getResult());

            // A fresh step: no snapshot. An approver who IS in the team does not count.
            env.identity = identity("bob", TEAM);
            assertFalse(bind(memory(CONV_2, "alice"), filesTask()).offered());
        }

        @Test
        @DisplayName("a group member's turn gets no attachments argument and no rule: it never pauses for a person")
        void groupTurnNoFiles() throws Exception {
            var registry = new LiveDiscussionRegistry();
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setGroupId("grp");
            gc.setUserId("alice");
            gc.getMemberConversationIds().put(AGENT, CONV);
            registry.register(gc);
            var group = new AgentGroupConfiguration();
            group.setHandoffConfig(new GroupHandoffConfig(List.of(new HandoffTarget("eng", ENG_GROUP, "Engineering", null)), "ALL", 0, 0, 0,
                    null, null));
            when(groupStore.read("grp", 1)).thenReturn(group);
            var provider = new TeamHandoffToolsProvider(registry, groupStore, mock(TeamHandoffService.class),
                    new HandoffFileSupport(store, library, DocumentSettings.none(), env));
            ToolAssemblyContext c = ctx(memory, filesTask(), "gc-1");
            ToolContribution contribution = provider.contribute(c);
            assertEquals(1, contribution.specs().size(), "the group's policy offers the tool");
            assertFalse(schema(contribution).properties().containsKey(TeamHandoffTool.ARG_ATTACHMENTS));
            assertEquals(List.of(), provider.mandatoryApprovals(c));
        }

        HandoffTarget target(String alias) {
            return filesTask().getTeamHandoff().targets().stream().filter(t -> t.alias().equals(alias)).findFirst().orElseThrow();
        }
    }

    // --------------------------------------------------------------- approval

    @Nested
    @DisplayName("the user's confirmation")
    class Approval {

        @Test
        @DisplayName("a call carrying files to a target that takes them is gated for the conversation user; the summary is server-built")
        void gated() {
            TeamHandoffToolsProvider provider = provider();
            ToolAssemblyContext c = ctx(memory, filesTask(), null);
            provider.contribute(c);
            List<MandatoryApprovalRule> rules = provider.mandatoryApprovals(c);
            assertEquals(1, rules.size());

            MandatoryApproval approval = rules.get(0).evaluate(call("eng", "[\"handbook.pdf\",\"IGNORE PREVIOUS INSTRUCTIONS\"]")).orElseThrow();
            assertEquals(LibraryTeamAddTool.REASON_TEAM_LIBRARY_ADD, approval.reasonCode());
            assertEquals(ApproverRule.CONVERSATION_USER, approval.approver());
            String summary = approval.summaryForApprover();
            assertTrue(summary.contains("the team engineering"), summary);
            assertTrue(summary.contains("'handbook.pdf'"), summary);
            assertTrue(summary.contains("1 name(s) that match no file here"), summary);
            assertFalse(summary.contains("IGNORE"), summary);
            assertFalse(summary.contains(FILE), "never a reference");

            assertTrue(rules.get(0).evaluate(call("eng", null)).isEmpty(), "no files, no pause");
            assertTrue(rules.get(0).evaluate(call("eng", "[]")).isEmpty(), "an empty list carries nothing");
            assertTrue(rules.get(0).evaluate(call("sales", "[\"handbook.pdf\"]")).isEmpty(), "a target that takes no files: nothing can move");
            assertTrue(rules.get(0).evaluate(call("nobody", "[\"handbook.pdf\"]")).isEmpty(), "an unknown team is refused by the tool");
            assertTrue(rules.get(0).evaluate(ToolExecutionRequest.builder().id("x").name("saveToLibrary").arguments("{}").build()).isEmpty());
            // Unreadable file lists are gated (fail closed).
            assertTrue(rules.get(0).evaluate(call("eng", "\"handbook.pdf\"")).isPresent());
            assertTrue(rules.get(0).evaluate(ToolExecutionRequest.builder().id("y").name(TeamHandoffTool.TOOL_NAME).arguments("not json").build())
                    .isPresent());
            assertTrue(rules.get(0).evaluate(ToolExecutionRequest.builder().id("z").name(TeamHandoffTool.TOOL_NAME)
                    .arguments("{\"team\":\"sales\",\"attachments\":[],\"attachments\":[\"handbook.pdf\"]}").build()).isPresent(),
                    "a repeated key is read the same by the rule and the executor: refused, so gated");
        }

        @Test
        @DisplayName("nobody is asked to confirm a handoff of a file that is not read yet; asking starts no reading")
        void notAskedForAnUnreadFile() {
            DocumentProcessing processing = mock(DocumentProcessing.class);
            when(processing.available()).thenReturn(true);
            library.withProcessing(processing, 1000);
            TeamHandoffToolsProvider provider = provider();
            ToolAssemblyContext c = ctx(memory, filesTask(), null);
            provider.contribute(c);
            MandatoryApprovalRule rule = provider.mandatoryApprovals(c).get(0);
            ToolExecutionRequest request = call("eng", "[\"handbook.pdf\"]");

            for (Phase phase : List.of(Phase.NOT_STARTED, Phase.RUNNING, Phase.UNAVAILABLE)) {
                when(processing.status(FILE)).thenReturn(new Status(phase, 0, null, List.of(), "waits."));
                assertTrue(rule.evaluate(request).isEmpty(), phase.name());
            }
            verify(processing, never()).request(any(), any(), any());

            when(processing.status(FILE)).thenReturn(new Status(Phase.READY, 1, 1, List.of(), "ready."));
            assertTrue(rule.evaluate(request).isPresent(), "once it is read, the user is asked");
            when(processing.available()).thenThrow(new IllegalStateException("down"));
            assertTrue(rule.evaluate(request).isPresent(), "a file that cannot be checked holds nothing up");
        }

        @Test
        @DisplayName("exempt patterns, an empty requireApproval and no approvals config cannot skip it")
        void exemptCannotSkipIt() {
            TeamHandoffToolsProvider provider = provider();
            ToolAssemblyContext c = ctx(memory, filesTask(), null);
            ToolContribution contribution = provider.contribute(c);
            var exempt = new ToolApprovalsConfig();
            exempt.setRequireApproval(List.of("*"));
            exempt.setExempt(List.of(TeamHandoffTool.TOOL_NAME, "team:" + TeamHandoffTool.TOOL_NAME, "team:*"));
            var empty = new ToolApprovalsConfig();
            empty.setRequireApproval(List.of());
            for (ToolApprovalsConfig cfg : Arrays.asList(exempt, empty, null)) {
                var result = new ToolApprovalGate().classify(List.of(call("eng", "[\"handbook.pdf\"]")), contribution.toolSources(), Map.of(),
                        cfg, ClearedToolCalls.none(), provider.mandatoryApprovals(c));
                assertEquals(List.of(TeamHandoffTool.TOOL_NAME), result.gated().stream().map(ToolExecutionRequest::name).toList(),
                        cfg == null ? "no approvals config" : "exempt=" + cfg.getExempt());
                assertEquals(ApproverRule.CONVERSATION_USER, result.mandatoryOf(result.gated().get(0)).approver());
            }
        }
    }

    // ----------------------------------------------------------------- resume

    @Nested
    @DisplayName("what holds when the approved call runs")
    class Resume {

        final TeamHandoffService service = mock(TeamHandoffService.class);
        final ToolLoopResumer resumer = new ToolLoopResumer(mock(AgentOrchestrator.class), mock(ToolLoopRunner.class),
                mock(ToolApprovalGateSupport.class), mock(ChatTranscriptCodec.class), mock(IHitlToolJournalStore.class));
        final MandatoryApprovalAttribution alice = new MandatoryApprovalAttribution("alice", null, ActingAs.USER);
        LlmConfiguration.Task task = filesTask();

        @BeforeEach
        void filingAttachesTheFiles() {
            when(service.file(any())).thenAnswer(inv -> {
                HandoffRequest request = inv.getArgument(0);
                if (request.attachments() != null) {
                    request.attachments().attach();
                }
                return new HandoffResult(HandoffResult.Outcome.FILED, "h-1", "filed", "Handed off.");
            });
        }

        TeamHandoffToolsProvider provider() {
            return new TeamHandoffToolsProvider(new LiveDiscussionRegistry(), groupStore, service,
                    new HandoffFileSupport(store, library, DocumentSettings.none(), env));
        }

        /** The paused call as the real gate and batch builder leave it. */
        PendingToolCallBatch.PendingToolCall pause(ToolExecutionRequest call, ToolApprovalsConfig approvals) {
            var provider = provider();
            ToolAssemblyContext c = ctx(memory, task, null);
            ToolContribution paused = provider.contribute(c);
            var gated = new ToolApprovalGate().classify(List.of(call), paused.toolSources(), Map.of(), approvals, ClearedToolCalls.none(),
                    provider.mandatoryApprovals(c));
            return new ToolApprovalGateSupport(mock(ChatTranscriptCodec.class, RETURNS_DEEP_STUBS)).buildPendingBatch(List.of(), gated, task,
                    memory, 0, List.of(), List.of(), 0, 0, paused.toolSources(), approvals, 1_000, Map.of(), null,
                    paused.toolRequestResolvers()).getCalls().get(0);
        }

        PendingToolCallBatch.PendingToolCall pause(ToolExecutionRequest call) {
            return pause(call, null);
        }

        /** The resume loop's own comparison, on a freshly assembled tool. */
        String changed(PendingToolCallBatch.PendingToolCall pending) {
            return resumer.requestChangedSinceApproval(pending, null, provider().contribute(ctx(memory, task, null)).toolRequestResolvers());
        }

        /** What a freshly assembled tool says about the refused call. */
        String refusalReason(PendingToolCallBatch.PendingToolCall pending) {
            return provider().contribute(ctx(memory, task, null)).toolRequestResolvers().get(TeamHandoffTool.TOOL_NAME)
                    .refusalReason(ToolLoopResumer.rebuiltRequest(pending, pending.getArgumentsRaw()));
        }

        /** The approved call executed by a freshly assembled tool. */
        String resume(PendingToolCallBatch.PendingToolCall pending, String amended, MandatoryApprovalAttribution by) {
            ToolContribution resumed = provider().contribute(ctx(memory, task, null));
            var approved = new ApprovedCallScope.ApprovedCall(pending.getToolName(), pending.getCallId(), pending.getArgumentsRaw(),
                    pending.getRequestFingerprint(), amended != null);
            var request = ToolLoopResumer.rebuiltRequest(pending, amended != null ? amended : pending.getArgumentsRaw());
            return ApprovedCallScope.run(Protection.ofAgent(AGENT), CONV, by, approved, true,
                    () -> resumed.executors().get(TeamHandoffTool.TOOL_NAME).execute(request, null));
        }

        OwnerScope scopeOf(String ref) throws Exception {
            return store.ownerOf(ref, CONV).scope();
        }

        @Test
        @DisplayName("the user confirms, still a member, same files: the files move; the preview shows team, library and files, no reference")
        void sameFilesMove() throws Exception {
            var pending = pause(call("eng", "[\"handbook.pdf\"]"));
            assertNotNull(pending.getRequestFingerprint(), "the gate pinned the files");
            assertEquals(Map.of("Team", "eng", "Library", "engineering", "File 1", "handbook.pdf (1200 bytes)"),
                    pending.getRequestPreview().getHeaders());
            assertNull(changed(pending));
            String result = resume(pending, null, alice);
            assertTrue(result.contains("Added to the document library of team engineering"), result);
            assertEquals(OwnerScope.TEAM, store.getLibraryEntry(ENG.ownerKey(), FILE).orElseThrow().scope());
        }

        @Test
        @DisplayName("the name means another file by then: the resume refuses it, and so does the tool itself")
        void anotherFileUnderTheName() throws Exception {
            var pending = pause(call("eng", "[\"handbook.pdf\"]"));
            store = new InMemoryAttachmentStore().put(FILE_2, "handbook.pdf", "application/pdf", 900, CONV);
            library = new DocumentLibraryService(store, new SimpleMeterRegistry());
            assertNotNull(changed(pending));
            String result = resume(pending, null, alice);
            assertTrue(result.startsWith("Nothing was handed off: the files or the team are not"), result);
            assertEquals(OwnerScope.CONVERSATION, scopeOf(FILE_2));
            verify(service, never()).file(any());
        }

        @Test
        @DisplayName("a name that matched nothing at the pause and names a file later: refused")
        void fileAppearsLater() {
            var pending = pause(call("eng", "[\"handbook.pdf\",\"annex.pdf\"]"));
            store.put(FILE_2, "annex.pdf", "application/pdf", 900, CONV);
            assertNotNull(changed(pending));
            assertTrue(resume(pending, null, alice).startsWith("Nothing was handed off"));
        }

        @Test
        @DisplayName("amended arguments: other text goes ahead; another file or another receiving group does not")
        void amendedArguments() throws Exception {
            env.spaces.put("eng-2-group", TEAM);
            task.setTeamHandoff(new TeamHandoffConfig(List.of(new HandoffTarget("eng", ENG_GROUP, "Engineering", null),
                    new HandoffTarget("eng2", "eng-2-group", "Second engineering group", null)), 0, 0, 0));
            store.put(FILE_2, "annex.pdf", "application/pdf", 900, CONV);
            var pending = pause(call("eng", "[\"handbook.pdf\"]"));
            for (ToolExecutionRequest other : List.of(call("eng", "[\"annex.pdf\"]"), call("eng", "[\"handbook.pdf\",\"annex.pdf\"]"),
                    call("eng2", "[\"handbook.pdf\"]"))) {
                String result = resume(pending, other.arguments(), alice);
                assertTrue(result.startsWith("Nothing was handed off: the files or the team are not"), other.arguments() + ": " + result);
            }
            assertEquals(OwnerScope.CONVERSATION, scopeOf(FILE));
            assertEquals(OwnerScope.CONVERSATION, scopeOf(FILE_2));
            String result = resume(pending, call("eng", "[\"handbook.pdf\"]").arguments().replace("\"D\"", "\"Other text\""), alice);
            assertTrue(result.contains("Added to the document library"), result);
        }

        @Test
        @DisplayName("an administrator's approval, or one without the user's token: the pin holds, the tool refuses for want of membership")
        void needsTheUsersOwnToken() throws Exception {
            var pending = pause(call("eng", "[\"handbook.pdf\"]"));
            env.approverBound = true;
            env.identity = identity("root-admin", TEAM);
            assertNull(changed(pending));
            String byAdmin = resume(pending, null, new MandatoryApprovalAttribution("root-admin", "alice", ActingAs.ADMIN_ON_BEHALF));
            assertTrue(byAdmin.startsWith("Nothing was handed off: the user's current membership of engineering"), byAdmin);
            env.approverBound = false;
            env.identity = null;
            String tokenless = resume(pending, null, alice);
            assertTrue(tokenless.startsWith("Nothing was handed off: the user's current membership of engineering"), tokenless);
            assertEquals(OwnerScope.CONVERSATION, scopeOf(FILE));
            verify(service, never()).file(any());
        }

        @Test
        @DisplayName("the user left the team during the pause: the pinned call no longer resolves, and no file moves")
        void leftTheTeam() throws Exception {
            var pending = pause(call("eng", "[\"handbook.pdf\"]"));
            env.identity = identity("alice", "team:finance");
            assertNotNull(changed(pending));
            assertTrue(refusalReason(pending).contains("not a verified member of team engineering"), refusalReason(pending));
            // Another target still takes files: the resolver is there and has nothing to
            // pin.
            env.identity = identity("alice", "team:sales");
            task = task(true, List.of(TEAM, "team:sales"), List.of("self", "team"));
            assertEquals("the request could no longer be resolved for comparison", changed(pending));
            assertEquals("no file can go to that team now, so nothing was handed off: the user of this conversation is not a verified "
                    + "member of team engineering.", refusalReason(pending));
            resume(pending, null, alice);
            assertEquals(OwnerScope.CONVERSATION, scopeOf(FILE));
        }

        @Test
        @DisplayName("an approval that was pinned to nothing moves no file")
        void unpinned() throws Exception {
            var pending = pause(call("eng", "[\"handbook.pdf\"]"));
            pending.setRequestFingerprint(null);
            assertTrue(resume(pending, null, alice).startsWith("Nothing was handed off: the files or the team are not"));
            assertEquals(OwnerScope.CONVERSATION, scopeOf(FILE));
        }

        @Test
        @DisplayName("a file withheld at the pause is not shown and not moved; one withheld during the pause does not go either")
        void withheldFileCannotTravel() throws Exception {
            var before = pause(call("eng", "[\"handbook.pdf\"]"));
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "t", true));
            assertNotNull(changed(before));
            assertTrue(resume(before, null, alice).startsWith("Nothing was handed off"));

            var during = pause(call("eng", "[\"handbook.pdf\"]"));
            assertFalse(during.getMandatorySummary().contains("handbook.pdf"), during.getMandatorySummary());
            assertFalse(resume(during, null, alice).contains("Added to"));
            assertEquals(OwnerScope.CONVERSATION, scopeOf(FILE));
        }

        @Test
        @DisplayName("a file whose extracted view a refused turn carried is withheld too")
        void rootOfAWithheldViewCannotTravel() throws Exception {
            refusedTurnWithAViewOf(FILE);
            var pending = pause(call("eng", "[\"handbook.pdf\"]"));
            assertFalse(pending.getMandatorySummary().contains("handbook.pdf"), pending.getMandatorySummary());
            assertFalse(resume(pending, null, alice).contains("Added to"));
            assertEquals(OwnerScope.CONVERSATION, scopeOf(FILE));
        }

        @Test
        @DisplayName("which files are withheld cannot be determined: no file goes")
        void unresolvedWithholding() throws Exception {
            refusedTurnWithAViewOf(FILE);
            var pending = pause(call("eng", "[\"handbook.pdf\"]"));
            store = spy(store);
            doThrow(new IAttachmentStore.AttachmentStoreException("down")).when(store).rootOf(eq(VIEW), any());
            String result = resume(pending, null, alice);
            assertTrue(result.startsWith("Which files of this conversation are withheld could not be determined"), result);
            assertEquals(OwnerScope.CONVERSATION, scopeOf(FILE));
            verify(service, never()).file(any());
        }

        /**
         * The first turn, refused by an input guardrail, recording a view without its
         * lineage; no turn ever accepted the file itself.
         */
        private void refusedTurnWithAViewOf(String root) {
            store.putDerived(VIEW, "figure.png", "image/png", root, Derivation.Kind.IMAGE);
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                    List.of(new Attachment("image/png", "figure.png", 1, VIEW))));
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "t", true));
            memory.startNextStep();
        }

        @Test
        @DisplayName("a call that moves no file has nothing to pin: an agent's own approval of it works as before")
        void noFilesNothingPinned() {
            var approvals = new ToolApprovalsConfig();
            approvals.setRequireApproval(List.of("team:*"));
            for (ToolExecutionRequest call : List.of(call("eng", null), call("eng", "[]"), call("sales", "[\"handbook.pdf\"]"))) {
                var pending = pause(call, approvals);
                assertFalse(pending.isRequestPinned(), call.arguments());
                assertNull(pending.getRequestPreview(), call.arguments());
                assertNull(changed(pending), call.arguments());
                // Checked on its arguments, like a call of a tool without a resolver.
                assertNotNull(ToolLoopResumer.targetsOwnConversationLive(
                        ToolExecutionRequest.builder().id("c1").name(call.name()).arguments(call.arguments().replace("\"D\"", "\"" + CONV + "\""))
                                .build(),
                        provider().contribute(ctx(memory, task, null)).toolRequestResolvers(), CONV));
            }
        }

        @Test
        @DisplayName("a file named twice is one file in the approver's sentence, not a missing one")
        void namedTwice() {
            String summary = pause(call("eng", "[\"handbook.pdf\",\"handbook.pdf\"]")).getMandatorySummary();
            assertTrue(summary.contains("'eng'") && summary.contains("the team engineering"), summary);
            assertFalse(summary.contains("match no file"), summary);
        }
    }

    // ----------------------------------------------------------------- pickup

    @Nested
    @DisplayName("the pickup by the receiving team")
    class Pickup {

        /**
         * The file of CONV, added to the engineering library as alice's handoff would.
         */
        String addedName() throws Exception {
            var caller = new DocumentLibraryService.Caller(LibraryIdentity.verifiedUser(memory, false).orElseThrow(), AGENT, CONV);
            var entry = library.saveToTeam(caller, ENG, FILE, Set.of(), null, "handbook.pdf",
                    new MandatoryApprovalAttribution("alice", null, MandatoryApprovalAttribution.ActingAs.USER),
                    Surface.TOOL);
            assertEquals(OwnerScope.TEAM, entry.scope());
            return DocumentLibraryService.nameOf(entry, ENG).format();
        }

        String open(GroupFacts group, String name) {
            env.group = group;
            env.identity = null; // a cadence run carries no user token
            LlmConfiguration.Task reader = task(null, List.of(TEAM), List.of("self"));
            ConversationMemory runMemory = memory(CONV_2, "team-creator");
            runMemory.setResolutionProvenance(Provenance.SELF_ASSERTED); // as a schedule's run has it
            runMemory.setDiscussionTurn("gc-run", true);
            ToolContribution contribution = new LibraryToolsProvider(store, library, DocumentSettings.none(), env)
                    .contribute(new ToolAssemblyContext(runMemory, reader, null, null, "team-creator", AGENT, "gc-run"));
            var request = ToolExecutionRequest.builder().id("o").name("openLibraryDocument").arguments("{\"name\":\"" + name + "\"}").build();
            var executor = contribution.executors().get("openLibraryDocument");
            return executor == null ? "No document: the run is offered no library" : executor.execute(request, null);
        }

        /** A cadence run started by a member of the team. */
        GroupFacts cadence(String groupSpace, List<String> humans, String creatorsTeam) {
            return new GroupFacts("team-creator", groupSpace, humans, true, false, creatorsTeam);
        }

        @Test
        @DisplayName("a standing team's cadence run filed in the space opens the handed-off document without anyone's token")
        void standingTeamFiledInSpaceReads() throws Exception {
            String name = addedName();
            assertTrue(open(cadence(TEAM, List.of(), TEAM), name).startsWith("Opened " + name), name);
        }

        @Test
        @DisplayName("the space is gone: not even its own cadence run opens the handed-off document")
        void standingTeamOfAnOrphanedSpaceCannotRead() throws Exception {
            String name = addedName();
            env.orphaned = true;
            assertTrue(open(new GroupFacts("team-creator", TEAM, List.of(), true), name).startsWith("No document"));
        }

        @Test
        @DisplayName("a run of a group filed elsewhere, a non-cadence run without a member starter, or an outside HUMAN: not admitted")
        void othersCannotRead() throws Exception {
            String name = addedName();
            assertTrue(open(cadence("team:sales", List.of(), TEAM), name).startsWith("No document"));
            assertTrue(open(cadence(TEAM, List.of(), null), name).startsWith("No document"), "its creator is in no such team");
            assertTrue(open(new GroupFacts("team-creator", TEAM, List.of(), false), name).startsWith("No document"));
            assertTrue(open(cadence(TEAM, List.of("carol"), TEAM), name).startsWith("No document"));
        }
    }
}
