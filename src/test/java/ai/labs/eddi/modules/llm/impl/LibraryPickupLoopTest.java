/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.agents.AgentSigningService;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.IGroupConversationStore;
import ai.labs.eddi.configs.groups.IGroupWorkspaceStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ContextScope;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionPhase;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionStyle;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.MemberType;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.PhaseType;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TurnOrder;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.GroupConversationState;
import ai.labs.eddi.configs.groups.model.GroupWorkspace;
import ai.labs.eddi.configs.groups.model.SharedTaskList;
import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.attachments.LibraryMeta;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.library.DocumentCardWriter;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment;
import ai.labs.eddi.engine.documents.library.team.TeamLibrarySettingsService;
import ai.labs.eddi.engine.documents.library.team.TeamSpace;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalRequiredException;
import ai.labs.eddi.engine.internal.GroupApprovalRequest;
import ai.labs.eddi.engine.internal.GroupConversationService;
import ai.labs.eddi.engine.internal.groups.LiveDiscussionRegistry;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.IMemoryItemConverter;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.MemorySnapshotService;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.runtime.internal.TeamCadenceService;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.ResolutionPrincipal.Provenance;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.modules.apicalls.impl.IApiCallExecutor;
import ai.labs.eddi.modules.ingestion.extract.PdfFixtures;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.ToolExecutionService;
import ai.labs.eddi.modules.llm.tools.ToolInvocation;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor;
import ai.labs.eddi.modules.llm.tools.impl.CalculatorTool;
import ai.labs.eddi.modules.llm.tools.impl.DataFormatterTool;
import ai.labs.eddi.modules.llm.tools.impl.DateTimeTool;
import ai.labs.eddi.modules.llm.tools.impl.FetchToolResponsePageTool;
import ai.labs.eddi.modules.llm.tools.impl.PdfReaderTool;
import ai.labs.eddi.modules.llm.tools.impl.TextSummarizerTool;
import ai.labs.eddi.modules.llm.tools.impl.WeatherTool;
import ai.labs.eddi.modules.llm.tools.impl.WebScraperTool;
import ai.labs.eddi.modules.llm.tools.impl.WebSearchTool;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Opening a library document and reading it on the same turn, through the real
 * chain: the discussion {@code GroupConversationService} runs, the facts
 * {@code TeamLibraryEnvironment} reads of it, the admission, the tools
 * {@code AgentOrchestrator} offers and the tool loop. Only the model, the
 * stores and the hand-over of a member's turn to the orchestrator are
 * stand-ins.
 */
@DisplayName("Library pickup — the real chain")
class LibraryPickupLoopTest {

    private static final String AGENT = "6560a1b2c3d4e5f6a7b8ca01";
    private static final String SECOND_AGENT = "6560a1b2c3d4e5f6a7b8ca02";
    private static final String GROUP = "6560a1b2c3d4e5f6a7b8cb01";
    private static final String UPLOAD_CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String MEMBER_CONV = "64b7f0c2a1d3e4f5a6b7c8da";
    private static final String OTHER_CONV = "64b7f0c2a1d3e4f5a6b7c8db";
    private static final String TEAM_PDF = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final String TEAM_NOTES = "6560a1b2c3d4e5f6a7b8c9d1";
    private static final String CREATORS_OWN = "6560a1b2c3d4e5f6a7b8c9d2";
    private static final String CREATOR = "team-creator";
    private static final String TEAM = "team:engineering";
    private static final TeamSpace ENG = TeamSpace.parse(TEAM).orElseThrow();
    private static final Set<String> LIBRARY_TOOLS = Set.of("listLibraryDocuments", "openLibraryDocument", "saveToLibrary",
            "removeFromLibrary", "addToTeamLibrary");
    private static final Set<String> READING_TOOLS = Set.of("describeDocument", "readDocumentUnit", "searchDocument", "readAttachment",
            "listAttachments");

    private InMemoryAttachmentStore store;
    private AuditLedgerService ledger;
    private IUserMemoryStore memories;
    private IGroupConversationStore discussions;
    private AgentGroupConfiguration groupConfig;
    private TeamLibrarySettingsService teamSettings;
    private LiveDiscussionRegistry registry;
    private CallerIdentityContext identities;
    private GroupConversationService groups;
    private AgentOrchestrator orchestrator;
    private IHitlToolJournalStore journal;

    /** Where a resource is filed. */
    private final Map<String, String> spaces = new ConcurrentHashMap<>(Map.of(GROUP, TEAM));
    /** The discussions as stored: a read never returns the running object. */
    private final Map<String, String> stored = new ConcurrentHashMap<>();
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
            false);
    /** What a member's turn does; it gets the turn's memory. */
    private BiConsumer<ConversationMemory, String> memberTurn;
    private final List<Throwable> failures = new CopyOnWriteArrayList<>();
    private final List<Integer> turns = new CopyOnWriteArrayList<>();
    /** Each member conversation with the provenance it was started with. */
    private final Map<String, Provenance> started = new ConcurrentHashMap<>();
    /** The turn the member's conversation has ended before, or 0 for none. */
    private int endedAtTurn;
    /** What each schedule fire finds out about the cadence's creator. */
    private TeamCadenceService.Creator creator = new TeamCadenceService.Creator(List.of(TEAM), false);
    private TeamCadenceService cadences;

    @SuppressWarnings("unchecked")
    private static <T> Instance<T> instance(T value) {
        Instance<T> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(value);
        return instance;
    }

    @BeforeEach
    void setUp() throws Exception {
        store = new InMemoryAttachmentStore().put(TEAM_PDF, "handbook.pdf", "application/pdf", PdfFixtures.outlined(2, 2), UPLOAD_CONV)
                .put(TEAM_NOTES, "notes.txt", "text/plain", "the valve opens at 40 bar".getBytes(StandardCharsets.UTF_8), UPLOAD_CONV)
                .put(CREATORS_OWN, "salary.pdf", "application/pdf", PdfFixtures.outlined(1, 1), UPLOAD_CONV);
        var team = new OwnerRef(OwnerScope.TEAM, ENG.ownerKey(), "carol");
        store.promote(TEAM_PDF, UPLOAD_CONV, team, new LibraryMeta("Handbook", "handbook", null, null, null, null));
        store.promote(TEAM_NOTES, UPLOAD_CONV, team, new LibraryMeta("Notes", "notes", null, null, null, null));
        store.promote(CREATORS_OWN, UPLOAD_CONV, LibraryIdentity.of(CREATOR, Provenance.VERIFIED, false).orElseThrow().owner(),
                new LibraryMeta("Salary", "salary", null, null, null, null));
        ledger = mock(AuditLedgerService.class);
        when(ledger.isEnabled()).thenReturn(true);
        when(ledger.submit(any())).thenReturn(true);
        memories = mock(IUserMemoryStore.class);
        registry = new LiveDiscussionRegistry();
        identities = new CallerIdentityContext(null, null);
        discussions();
        orchestrator();
    }

    private void discussions() throws Exception {
        groupConfig = new AgentGroupConfiguration();
        groupConfig.setName("Engineering");
        groupConfig.setStyle(DiscussionStyle.CUSTOM);
        groupConfig.setPhases(List.of(new DiscussionPhase("Work", PhaseType.OPINION, "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL, false,
                null, 1, false)));
        groupConfig.setMembers(List.of(new GroupMember(AGENT, "Worker", 1, null)));
        var groupStore = mock(IAgentGroupStore.class);
        IResourceStore.IResourceId current = mock(IResourceStore.IResourceId.class);
        when(current.getId()).thenReturn(GROUP);
        when(current.getVersion()).thenReturn(1);
        when(groupStore.getCurrentResourceId(GROUP)).thenReturn(current);
        // A copy, as from a store: the running discussion keeps the one it was started
        // with.
        when(groupStore.read(GROUP, 1)).thenAnswer(inv -> json.convertValue(groupConfig, AgentGroupConfiguration.class));
        discussions = mock(IGroupConversationStore.class);
        when(discussions.create(any())).thenAnswer(inv -> {
            GroupConversation gc = inv.getArgument(0);
            gc.setId("gc-" + (stored.size() + 1));
            store(gc);
            return gc.getId();
        });
        when(discussions.read(anyString())).thenAnswer(inv -> stored(inv.getArgument(0)));
        when(discussions.readFromPrimary(anyString())).thenAnswer(inv -> stored(inv.getArgument(0)));
        when(discussions.compareAndSetState(anyString(), any(), any())).thenAnswer(inv -> {
            GroupConversation gc = stored(inv.getArgument(0));
            if (gc.getState() != inv.getArgument(1)) {
                return false;
            }
            gc.setState(inv.getArgument(2));
            store(gc);
            return true;
        });
        doAnswer(inv -> store(inv.getArgument(0))).when(discussions).update(any());
        doAnswer(inv -> store(inv.getArgument(0))).when(discussions).updateIfState(any(), any());
        doAnswer(inv -> store(inv.getArgument(0))).when(discussions).updateIfStateAndPause(any(), any(), any());

        var conversations = mock(IConversationService.class);
        when(conversations.startConversation(any(), anyString(), anyString(), any())).thenAnswer(inv -> {
            // As the conversation service: the provenance is decided once, at the start.
            String id = started.isEmpty() ? MEMBER_CONV : MEMBER_CONV.substring(0, 22) + (10 + started.size());
            started.put(id, provenanceOf(inv.getArgument(2)));
            return new IConversationService.ConversationResult(id, null);
        });
        doAnswer(inv -> {
            if (endedAtTurn > 0 && turns.size() + 1 == endedAtTurn) {
                endedAtTurn = 0;
                throw new IConversationService.ConversationEndedException("ended");
            }
            InputData input = inv.getArgument(6);
            GroupConversation running = stored(String.valueOf(input.getContext().get("groupConversationId").getValue()));
            try {
                var memory = turn(inv.getArgument(2), running.getUserId(), started.get(inv.<String>getArgument(2)), input.getContext());
                memory.setDiscussionTurn(IConversationService.discussionTurnOf(inv.getArgument(8)),
                        IConversationService.isCadenceTurn(inv.getArgument(8)));
                memberTurn.accept(memory, running.getId());
            } catch (Throwable t) {
                failures.add(t);
            }
            turns.add(1);
            IConversationService.ConversationResponseHandler handler = inv.getArgument(8);
            var snapshot = new SimpleConversationMemorySnapshot();
            var output = new ConversationOutput();
            output.put("output", List.of("Done"));
            snapshot.setConversationOutputs(new ArrayList<>(List.of(output)));
            handler.onComplete(snapshot);
            return null;
        }).when(conversations).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        var agentFactory = mock(IAgentFactory.class);
        doReturn(mock(IAgent.class)).when(agentFactory).getLatestReadyAgent(any(), anyString());
        groups = new GroupConversationService(groupStore, discussions, conversations, agentFactory, mock(ITemplatingEngine.class),
                mock(IJsonSerialization.class), new SimpleMeterRegistry(), mock(AgentSigningService.class), mock(IAgentStore.class),
                mock(IScheduleStore.class), null, identities, "default", 3);
        inject(groups, "liveDiscussionRegistry", registry);

        teamSettings = mock(TeamLibrarySettingsService.class);
        when(teamSettings.enabled()).thenReturn(true);
        var descriptors = mock(IDocumentDescriptorStore.class);
        when(descriptors.readCurrentDescriptor(anyString())).thenAnswer(inv -> {
            var descriptor = new DocumentDescriptor();
            descriptor.setSpaceId(spaces.get(inv.<String>getArgument(0)));
            return descriptor;
        });
        environment = new TeamLibraryEnvironment(instance(teamSettings), instance(descriptors), instance(discussions), instance(groupStore),
                instance(identities));
        inject(environment, "liveDiscussions", instance(registry));
        var workspaces = mock(IGroupWorkspaceStore.class);
        when(workspaces.find(GROUP)).thenAnswer(inv -> {
            var workspace = new GroupWorkspace();
            workspace.setId("ws");
            workspace.setGroupId(GROUP);
            workspace.addCadence(new GroupWorkspace.Cadence("cadence", "schedule", null, 1, null, CREATOR));
            workspace.getBacklog().addTask(new SharedTaskList.TaskItem("Do the backlog", "Read the handbook", 1));
            return workspace;
        });
        when(workspaces.casRunningDiscussion(any())).thenReturn(true);
        cadences = new TeamCadenceService(workspaces, discussions, groups, mock(ITemplatingEngine.class), new SimpleMeterRegistry(),
                Duration.ofHours(24));
        inject(cadences, "teamLibraryEnvironment", environment);
        for (String counter : List.of("cadenceRunsStarted", "cadenceRunsSkipped")) {
            inject(cadences, counter, new SimpleMeterRegistry().counter(counter));
        }
    }

    private Void store(GroupConversation gc) throws Exception {
        stored.put(gc.getId(), json.writeValueAsString(gc));
        return null;
    }

    private GroupConversation stored(String id) throws Exception {
        String document = stored.get(id);
        if (document == null) {
            return null;
        }
        GroupConversation gc = json.readValue(document, GroupConversation.class);
        gc.setId(id);
        return gc;
    }

    private TeamLibraryEnvironment environment;

    /** As the conversation service: verified only for the bound caller. */
    private Provenance provenanceOf(String user) {
        CallerIdentity bound = identities.current();
        return bound != null && user.equals(bound.userId()) ? Provenance.VERIFIED : Provenance.SELF_ASSERTED;
    }

    private static void inject(Object target, String field, Object value) throws ReflectiveOperationException {
        Field f = target.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
    }

    @SuppressWarnings("unchecked")
    private void orchestrator() {
        var execution = mock(ToolExecutionService.class);
        when(execution.executeToolWrapped(any(ToolInvocation.class), anyString(), nullable(String.class), any(), any(Supplier.class),
                anyBoolean(), anyBoolean(), anyBoolean(), anyInt(), anyInt())).thenAnswer(inv -> inv.<Supplier<String>>getArgument(4).get());
        var truncator = mock(ToolResponseTruncator.class);
        when(truncator.truncateIfNeeded(any(), anyString(), anyString(), any(), any(), any(), any(), any())).thenAnswer(inv -> inv.getArgument(2));
        var quota = mock(TenantQuotaService.class);
        when(quota.getDefaultTenantId()).thenReturn("t");
        when(quota.checkCostBudget(any(), anyDouble())).thenReturn(QuotaCheckResult.OK);
        journal = mock(IHitlToolJournalStore.class);
        when(journal.tryClaim(any(), any(), any(), any(), any())).thenReturn(true);
        orchestrator = new AgentOrchestrator(mock(CalculatorTool.class), mock(DateTimeTool.class), mock(WebSearchTool.class),
                mock(DataFormatterTool.class), mock(WebScraperTool.class), mock(TextSummarizerTool.class), mock(PdfReaderTool.class),
                mock(WeatherTool.class), mock(FetchToolResponsePageTool.class), execution, mock(McpToolProviderManager.class),
                mock(A2AToolProviderManager.class), mock(IWorkflowStore.class), mock(IResourceClientLibrary.class), mock(IApiCallExecutor.class),
                mock(IJsonSerialization.class), mock(IMemoryItemConverter.class), memories, truncator, quota, mock(MemorySnapshotService.class),
                null, null, null, null, null, journal, new ConversationHistoryBuilder(), new TokenCounterFactory());
        orchestrator.attachmentStore = store;
        orchestrator.attachmentTextExtractor = new AttachmentTextExtractor(50_000);
        orchestrator.documentSettings = DocumentSettings.none();
        orchestrator.documentStructureService = new DocumentStructureService(store, new PdfStructureExtractor(), DocumentSettings.none());
        orchestrator.documentLibraryService = new DocumentLibraryService(store, new SimpleMeterRegistry(), new DocumentCardWriter(memories))
                .withAudit(new DocumentLibraryAudit(ledger));
        orchestrator.teamLibraryEnvironment = environment;
        orchestrator.liveDiscussionRegistry = registry;
    }

    private static ConversationMemory turn(String conversationId, String user, Provenance provenance, Map<String, Context> context) {
        var memory = new ConversationMemory(conversationId, AGENT, 1, user);
        memory.setResolutionProvenance(provenance);
        context.forEach((key, value) -> memory.getCurrentStep().storeData(new Data<>("context:" + key, value)));
        return memory;
    }

    private static Map<String, Context> inDiscussion(String discussionId) {
        return Map.of("groupConversationId", new Context(Context.ContextType.string, discussionId));
    }

    private static LlmConfiguration.Task task(List<String> teams, String structure) {
        var task = new LlmConfiguration.Task();
        task.setId("t");
        task.setEnableBuiltInTools(false);
        task.setEnableHttpCallTools(false);
        task.setEnableMcpCallTools(false);
        var documents = new DocumentsConfig();
        documents.setStructure(structure);
        if (teams != null) {
            var library = new DocumentsConfig.Library();
            library.setEnabled(true);
            library.setPromote("TOOL");
            library.setScopes(List.of("self", "team"));
            library.setTeams(teams);
            documents.setLibrary(library);
        }
        task.setDocuments(documents);
        return task;
    }

    private static LlmConfiguration.Task teamTask() {
        return task(List.of(TEAM), "ON_DEMAND");
    }

    private List<String> offered(ConversationMemory memory, LlmConfiguration.Task task) {
        return orchestrator.buildToolSetup(task, memory).toolSpecs().stream().map(ToolSpecification::name).toList();
    }

    private static void assertNoLibraryTool(List<String> names, String why) {
        assertTrue(names.stream().noneMatch(LIBRARY_TOOLS::contains), why + ": " + names);
        assertTrue(names.stream().noneMatch(READING_TOOLS::contains), why + ": " + names);
    }

    private static ToolExecutionRequest call(String tool, String arguments) {
        return ToolExecutionRequest.builder().id("c-" + tool).name(tool).arguments(arguments).build();
    }

    /** A model that makes the given calls one after the other, then answers. */
    private static final class ScriptedModel implements ChatModel {
        private final Deque<ToolExecutionRequest> calls;
        final List<List<String>> offered = new ArrayList<>();
        final List<String> results = new ArrayList<>();

        ScriptedModel(ToolExecutionRequest... calls) {
            this.calls = new ArrayDeque<>(List.of(calls));
        }

        @Override
        public ChatResponse chat(ChatRequest request) {
            offered.add(request.toolSpecifications().stream().map(ToolSpecification::name).toList());
            ChatMessage last = request.messages().getLast();
            if (last instanceof ToolExecutionResultMessage result) {
                results.add(result.text());
            }
            return ChatResponse.builder().aiMessage(calls.isEmpty() ? AiMessage.from("done") : AiMessage.from(List.of(calls.poll()))).build();
        }
    }

    private void run(ScriptedModel model, LlmConfiguration.Task task, ConversationMemory memory) {
        try {
            orchestrator.executeIfToolsEnabled(model, "sys", List.of(UserMessage.from("do the task")), task, memory);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    /**
     * One fire of the team's cadence, from its start to the end or pause of the
     * run, as stored.
     */
    private GroupConversation cadenceRun(BiConsumer<ConversationMemory, String> turn) throws Exception {
        memberTurn = turn;
        var fired = cadences.processScheduledFire("schedule", Map.of(TeamCadenceService.METADATA_TYPE_KEY,
                TeamCadenceService.METADATA_TYPE_CADENCE, TeamCadenceService.METADATA_GROUP_ID_KEY, GROUP,
                TeamCadenceService.METADATA_CADENCE_ID_KEY, "cadence"), creator);
        assertNotNull(fired.discussionId(), fired.toString());
        return stoppedRun(fired.discussionId());
    }

    private GroupConversation stoppedRun(String id) throws Exception {
        long deadline = System.nanoTime() + 60_000_000_000L;
        while (!Set.of(GroupConversationState.COMPLETED, GroupConversationState.AWAITING_APPROVAL, GroupConversationState.FAILED)
                .contains(stored(id).getState()) || registry.get(id).isPresent()) {
            assertTrue(System.nanoTime() < deadline, "the run did not stop: " + stored(id).getState() + failures);
            Thread.sleep(10);
        }
        if (!failures.isEmpty()) {
            throw new AssertionError(failures.get(0));
        }
        return stored(id);
    }

    /** Approves the run's phase as {@code approver}, and waits for the rest. */
    private GroupConversation approvedRun(String id, CallerIdentity approver) throws Exception {
        var decision = new HitlDecision();
        decision.setVerdict(HitlDecision.HitlVerdict.APPROVED);
        var request = new GroupApprovalRequest();
        request.setDecision(decision);
        identities.withIdentity(approver, () -> {
            try {
                groups.resumeDiscussion(id, request, null);
            } catch (Exception e) {
                failures.add(e);
            }
        }).run();
        return stoppedRun(id);
    }

    /** Two phases with an approval between them, each with its own member. */
    private void twoPhases() {
        groupConfig.setMembers(List.of(new GroupMember(AGENT, "Worker", 1, "WORK"), new GroupMember(SECOND_AGENT, "Finisher", 2, "FINISH")));
        groupConfig.setPhases(List.of(
                new DiscussionPhase("Work", PhaseType.OPINION, "ROLE:WORK", TurnOrder.SEQUENTIAL, ContextScope.FULL, false, null, 1, true),
                new DiscussionPhase("Finish", PhaseType.OPINION, "ROLE:FINISH", TurnOrder.SEQUENTIAL, ContextScope.FULL, false, null, 1, false)));
    }

    /**
     * The library tools {@code memory} is offered are the run's two and no other.
     */
    private void assertRunToolsOnly(ConversationMemory memory) {
        List<String> names = offered(memory, teamTask());
        assertEquals(Set.of("listLibraryDocuments", "openLibraryDocument"),
                Set.copyOf(names.stream().filter(LIBRARY_TOOLS::contains).toList()), names.toString());
        var model = new ScriptedModel(call("listLibraryDocuments", "{}"), call("openLibraryDocument", "{\"name\":\"mine/salary\"}"));
        run(model, teamTask(), memory);
        assertTrue(model.results.get(0).contains("team:engineering/handbook"), model.results.get(0));
        assertFalse(model.results.get(0).toLowerCase().contains("salary"), model.results.get(0));
        assertTrue(model.results.get(1).contains("No document of that name"), model.results.get(1));
    }

    private GroupConversation ended(GroupConversation gc) throws Exception {
        long deadline = System.nanoTime() + 60_000_000_000L;
        while (gc.getState() == GroupConversationState.IN_PROGRESS || registry.get(gc.getId()).isPresent()) {
            assertTrue(System.nanoTime() < deadline, "the discussion did not end");
            Thread.sleep(10);
        }
        if (!failures.isEmpty()) {
            throw new AssertionError(failures.get(0));
        }
        return gc;
    }

    private List<AuditEntry> audited() {
        ArgumentCaptor<AuditEntry> captor = ArgumentCaptor.forClass(AuditEntry.class);
        verify(ledger, atLeastOnce()).submit(captor.capture());
        return captor.getAllValues();
    }

    @Nested
    @DisplayName("a standing team's scheduled run")
    class CadenceRun {

        private final CallerIdentity creatorSignedIn = new CallerIdentity("token", CREATOR, null, Map.of(), false, List.of(TEAM));

        @Test
        @DisplayName("lists, opens and reads the team's document on its only turn, with nobody's token")
        void readsOnItsOnlyTurn() throws Exception {
            var model = new ScriptedModel(call("listLibraryDocuments", "{\"query\":\"handbook\"}"),
                    call("openLibraryDocument", "{\"name\":\"team:engineering/handbook\"}"),
                    call("readDocumentUnit", "{\"file\":\"handbook.pdf\",\"unit\":\"p2\"}"));
            GroupConversation gc = cadenceRun((memory, id) -> {
                assertEquals(Provenance.SELF_ASSERTED, memory.getResolutionProvenance());
                run(model, teamTask(), memory);
                IData<List<?>> files = memory.getCurrentStep().getLatestData(MemoryKeys.ATTACHMENTS);
                assertEquals(List.of(TEAM_PDF, TEAM_PDF), AttachmentContextExtractor.attachmentsFrom(files.getResult()).stream()
                        .map(Attachment::getStorageRef).toList(), "the opened file, then the page read of it");
            });

            assertEquals(1, turns.size());
            assertTrue(model.offered.get(0).containsAll(READING_TOOLS), model.offered.get(0).toString());
            assertEquals(Set.of("listLibraryDocuments", "openLibraryDocument"),
                    Set.copyOf(model.offered.get(0).stream().filter(LIBRARY_TOOLS::contains).toList()), "no save, no removal, no add");
            assertTrue(model.results.get(0).contains("team:engineering/handbook"), model.results.get(0));
            assertTrue(model.results.get(1).contains("Opened team:engineering/handbook"), model.results.get(1));
            assertTrue(model.results.get(1).contains("read it now, on this turn"), model.results.get(1));
            assertTrue(model.results.get(2).toLowerCase().contains("page 2"), model.results.get(2));
            assertTrue(store.isGranted(TEAM_PDF, MEMBER_CONV));

            // Nobody opened it: the record names the run, not the stored creator.
            List<AuditEntry> records = audited();
            assertEquals(List.of("TEAM_LIBRARY_SEARCHED", "TEAM_LIBRARY_OPENED"), records.stream().map(r -> r.actions().get(0)).toList());
            for (AuditEntry entry : records) {
                assertEquals("system:team-cadence", entry.userId());
                assertEquals(gc.getId(), entry.output().get("discussionId"));
                assertFalse(entry.toString().contains(CREATOR), entry.toString());
            }
            verifyNoInteractions(memories);
        }

        @Test
        @DisplayName("reaches nobody's personal library, not even its creator's")
        void noPersonalLibrary() throws Exception {
            var model = new ScriptedModel(call("listLibraryDocuments", "{}"), call("openLibraryDocument", "{\"name\":\"mine/salary\"}"),
                    call("openLibraryDocument", "{\"name\":\"salary\"}"), call("openLibraryDocument", "{\"name\":\"team:sales/plan\"}"));
            cadenceRun((memory, id) -> run(model, teamTask(), memory));

            assertFalse(model.results.get(0).toLowerCase().contains("salary"), model.results.get(0));
            for (String refused : model.results.subList(1, 4)) {
                assertTrue(refused.contains("No document of that name"), refused);
            }
            assertFalse(store.isGranted(CREATORS_OWN, MEMBER_CONV));
        }

        @Test
        @DisplayName("opens no more documents per turn than a user's turn, and none an input guardrail withheld")
        void limitsHold() throws Exception {
            cadenceRun((memory, id) -> {
                memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                        List.of(new Attachment("text/plain", "notes.txt", 25, TEAM_NOTES))));
                memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "t", true));
                var open = orchestrator.buildToolSetup(teamTask(), memory).toolExecutors().get("openLibraryDocument");
                String withheld = open.execute(call("openLibraryDocument", "{\"name\":\"team:engineering/notes\"}"), null);
                assertFalse(withheld.startsWith("Opened"), withheld);
                for (int opened = 1; opened < DocumentSettings.DEFAULT_LIBRARY_MAX_OPENS_PER_TURN; opened++) {
                    open.execute(call("openLibraryDocument", "{\"name\":\"team:engineering/none\"}"), null);
                }
                String over = open.execute(call("openLibraryDocument", "{\"name\":\"team:engineering/handbook\"}"), null);
                assertTrue(over.startsWith("Not opened: at most 5"), over);
            });
            assertFalse(store.isGranted(TEAM_NOTES, MEMBER_CONV));
            assertFalse(store.isGranted(TEAM_PDF, MEMBER_CONV));
        }

        @Test
        @DisplayName("gets nothing when the group is filed elsewhere, the agent is not entitled, or team libraries are off")
        void notAdmitted() throws Exception {
            cadenceRun((memory, id) -> assertNoLibraryTool(offered(memory, task(List.of("team:sales"), "ON_DEMAND")), "agent names another team"));
            spaces.put(GROUP, "team:sales");
            cadenceRun((memory, id) -> assertNoLibraryTool(offered(memory, teamTask()), "group filed elsewhere"));
            spaces.remove(GROUP);
            cadenceRun((memory, id) -> assertNoLibraryTool(offered(memory, teamTask()), "group filed nowhere"));
            spaces.put(GROUP, TEAM);
            when(teamSettings.enabled()).thenReturn(false);
            cadenceRun((memory, id) -> assertNoLibraryTool(offered(memory, teamTask()), "team libraries off"));
            assertEquals(4, turns.size());
        }

        @Test
        @DisplayName("gets nothing with a HUMAN member, the cadence's own creator included; one who joins mid-turn closes it")
        void humanMember() throws Exception {
            cadenceRun((memory, id) -> {
                var setup = orchestrator.buildToolSetup(teamTask(), memory);
                var open = setup.toolExecutors().get("openLibraryDocument");
                assertNotNull(open);
                registry.get(id).orElseThrow().getDynamicMembers().add(new GroupMember("erin", "Erin", 2, null, MemberType.HUMAN));
                assertTrue(open.execute(call("openLibraryDocument", "{\"name\":\"team:engineering/handbook\"}"), null)
                        .startsWith("No document of that name"));
                registry.get(id).orElseThrow().getDynamicMembers().clear();
                for (String human : List.of("erin", CREATOR)) {
                    groupConfig.setMembers(List.of(new GroupMember(AGENT, "Worker", 1, null),
                            new GroupMember(human, "Human", 2, null, MemberType.HUMAN)));
                    assertNoLibraryTool(offered(memory, teamTask()), human);
                }
                groupConfig.setMembers(List.of(new GroupMember(AGENT, "Worker", 1, null)));
            });
            assertFalse(store.isGranted(TEAM_PDF, MEMBER_CONV));
        }

        @Test
        @DisplayName("vouches only for its own member conversation, and not for one an A2A peer reached")
        void onlyItsOwnMember() throws Exception {
            cadenceRun((memory, id) -> {
                assertTrue(offered(memory, teamTask()).contains("openLibraryDocument"));
                assertNoLibraryTool(offered(turn(OTHER_CONV, CREATOR, Provenance.SELF_ASSERTED, inDiscussion(id)), teamTask()),
                        "another conversation naming the running discussion");
                assertNoLibraryTool(offered(turn(MEMBER_CONV, CREATOR, Provenance.SELF_ASSERTED, Map.of()), teamTask()),
                        "a message sent straight into the member conversation");
                var peer = turn(MEMBER_CONV, CREATOR, Provenance.SELF_ASSERTED, inDiscussion(id));
                peer.setDiscussionTurn(id, true);
                assertTrue(offered(peer, teamTask()).contains("openLibraryDocument"), "the control");
                peer.setA2aPeer(true);
                assertNoLibraryTool(offered(peer, teamTask()), "an A2A peer");
            });
        }

        @Test
        @DisplayName("ends with the run: neither a follow-up nor a continuation by a person reads without a token")
        void endsWithTheRun() throws Exception {
            GroupConversation gc = cadenceRun((memory, id) -> assertTrue(offered(memory, teamTask()).contains("openLibraryDocument")));
            assertEquals(GroupConversationState.COMPLETED, gc.getState());
            assertTrue(stored(gc.getId()).isRequiresGroupLease(), "still marked as started by the cadence: the mark alone is not enough");

            memberTurn = (memory, id) -> assertNoLibraryTool(offered(memory, teamTask()), "a follow-up");
            groups.followUpWithMember(gc.getId(), AGENT, "What does the handbook say?");
            assertEquals(2, turns.size());

            memberTurn = (memory, id) -> assertNoLibraryTool(offered(memory, teamTask()), "a continuation");
            ended(groups.continueDiscussion(gc.getId(), "And what does the handbook say?", null));
            assertEquals(3, turns.size());
        }

        @Test
        @DisplayName("goes on after a phase was approved: still the schedule's run")
        void afterAPhaseApproval() throws Exception {
            groupConfig.setPhases(List.of(
                    new DiscussionPhase("Work", PhaseType.OPINION, "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL, false, null, 1, true),
                    new DiscussionPhase("Finish", PhaseType.OPINION, "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL, false, null, 1, false)));
            GroupConversation gc = cadenceRun((memory, id) -> assertTrue(offered(memory, teamTask()).contains("openLibraryDocument")));
            assertEquals(GroupConversationState.AWAITING_APPROVAL, gc.getState());
            assertEquals(1, turns.size());

            assertEquals(GroupConversationState.COMPLETED, approvedRun(gc.getId(), null).getState());
            assertEquals(2, turns.size());
        }

        @Test
        @DisplayName("reads nothing unless the cadence's creator is an administrator or known to be in the team")
        void creatorNotInTheTeam() throws Exception {
            var refused = new ArrayList<TeamCadenceService.Creator>();
            refused.add(null);
            refused.add(new TeamCadenceService.Creator(null, false));
            refused.add(new TeamCadenceService.Creator(List.of(), false));
            refused.add(new TeamCadenceService.Creator(List.of("team:sales", "team:engineering-old", "user:" + CREATOR), false));
            for (TeamCadenceService.Creator outsider : refused) {
                creator = outsider;
                GroupConversation gc = cadenceRun((memory, id) -> assertNoLibraryTool(offered(memory, teamTask()), String.valueOf(outsider)));
                assertNull(gc.getCadenceLibrarySpace());
            }
            for (TeamCadenceService.Creator insider : List.of(new TeamCadenceService.Creator(null, true),
                    new TeamCadenceService.Creator(List.of("team:sales", "/engineering"), false))) {
                creator = insider;
                GroupConversation gc = cadenceRun((memory, id) -> assertTrue(offered(memory, teamTask()).contains("openLibraryDocument"),
                        insider.toString()));
                assertEquals(TEAM, gc.getCadenceLibrarySpace(), "the one team, never the creator's others");
            }
            assertEquals(6, turns.size());
        }

        @Test
        @DisplayName("a group filed in another team while the run was paused does not open that team's library")
        void filedElsewhereDuringThePause() throws Exception {
            twoPhases();
            GroupConversation gc = cadenceRun((memory, id) -> assertTrue(offered(memory, teamTask()).contains("openLibraryDocument")));
            spaces.put(GROUP, "team:sales");
            memberTurn = (memory, id) -> assertNoLibraryTool(offered(memory, task(List.of(TEAM, "team:sales"), "ON_DEMAND")), "filed in sales");
            approvedRun(gc.getId(), null);
            assertEquals(2, turns.size());
        }

        @Test
        @DisplayName("after its creator approved a phase, a member who starts then still reads only the team's documents")
        void memberStartedAfterTheCreatorsApproval() throws Exception {
            twoPhases();
            GroupConversation gc = cadenceRun((memory, id) -> assertRunToolsOnly(memory));
            memberTurn = (memory, id) -> {
                assertEquals(Provenance.VERIFIED, memory.getResolutionProvenance(), "started as the creator");
                assertRunToolsOnly(memory);
            };
            approvedRun(gc.getId(), creatorSignedIn);
            assertEquals(2, turns.size());
            assertEquals(2, started.size());

            // And nothing at all where the run is not admitted.
            creator = null;
            gc = cadenceRun((memory, id) -> assertNoLibraryTool(offered(memory, teamTask()), "not admitted"));
            memberTurn = (memory, id) -> {
                assertEquals(Provenance.VERIFIED, memory.getResolutionProvenance());
                assertNoLibraryTool(offered(memory, teamTask()), "not admitted, after the approval");
            };
            approvedRun(gc.getId(), creatorSignedIn);
            assertEquals(4, turns.size());
        }

        @Test
        @DisplayName("nor does a conversation that replaces a member's ended one")
        void replacedMemberConversation() throws Exception {
            twoPhases();
            groupConfig.setMembers(List.of(new GroupMember(AGENT, "Worker", 1, null)));
            GroupConversation gc = cadenceRun((memory, id) -> assertRunToolsOnly(memory));
            endedAtTurn = 2;
            memberTurn = (memory, id) -> {
                assertEquals(Provenance.VERIFIED, memory.getResolutionProvenance());
                assertRunToolsOnly(memory);
            };
            approvedRun(gc.getId(), creatorSignedIn);
            assertEquals(2, turns.size());
            assertEquals(2, started.size(), "the ended conversation was replaced");
        }

        @Test
        @DisplayName("nor does eddi.documents.library.allow-self-asserted open its creator's library")
        void allowSelfAsserted() throws Exception {
            System.setProperty(LibraryIdentity.ALLOW_SELF_ASSERTED, "true");
            try {
                orchestrator.documentSettings = new DocumentSettings();
                assertTrue(offered(turn(OTHER_CONV, CREATOR, Provenance.SELF_ASSERTED, Map.of()), teamTask()).contains("saveToLibrary"),
                        "the control: a self-asserted user's own conversation");
                cadenceRun((memory, id) -> assertRunToolsOnly(memory));
            } finally {
                System.clearProperty(LibraryIdentity.ALLOW_SELF_ASSERTED);
            }
        }

        @Test
        @DisplayName("a turn somebody else starts in a member's conversation while the run goes on is not the run's")
        void rerunDuringTheRun() throws Exception {
            cadenceRun((memory, id) -> {
                assertTrue(offered(memory, teamTask()).contains("openLibraryDocument"));
                for (Provenance provenance : List.of(Provenance.SELF_ASSERTED, Provenance.VERIFIED)) {
                    // A rerun keeps the step's context, the discussion's id included.
                    var rerun = turn(memory.getConversationId(), CREATOR, provenance, inDiscussion(id));
                    assertNoLibraryTool(offered(rerun, teamTask()), "a rerun, " + provenance);
                    rerun.setDiscussionTurn("gc-other", false);
                    assertNoLibraryTool(offered(rerun, teamTask()), "another discussion's turn, " + provenance);
                }
            });
        }

        @Test
        @DisplayName("a member's turn that outlives the run gets no library, not even its creator's own")
        void turnThatOutlivesTheRun() throws Exception {
            var late = new ArrayList<ConversationMemory>();
            GroupConversation gc = cadenceRun((memory, id) -> {
                assertTrue(offered(memory, teamTask()).contains("openLibraryDocument"));
                late.add(memory);
            });
            assertTrue(registry.get(gc.getId()).isEmpty(), "the run has ended");
            assertNoLibraryTool(offered(late.get(0), teamTask()), "the turn as the engine started it");

            var verified = turn(MEMBER_CONV, CREATOR, Provenance.VERIFIED, inDiscussion(gc.getId()));
            verified.setDiscussionTurn(gc.getId(), true);
            assertNoLibraryTool(offered(verified, teamTask()), "in a conversation started after the creator's approval");
            verified.setDiscussionTurn(gc.getId(), false);
            assertTrue(offered(verified, teamTask()).contains("saveToLibrary"), "an ordinary discussion's late turn keeps its tools");
        }

        @Test
        @DisplayName("counts a HUMAN member it was started with, also when they were taken out of the group since")
        void humanMemberOfTheRunningConfiguration() throws Exception {
            cadenceRun((memory, id) -> {
                var running = registry.get(id).orElseThrow().getGoverningConfig();
                running.setMembers(List.of(new GroupMember(AGENT, "Worker", 1, null), new GroupMember("erin", "Erin", 2, null, MemberType.HUMAN)));
                assertEquals(1, groupConfig.getMembers().size(), "the stored configuration has none");
                assertNoLibraryTool(offered(memory, teamTask()), "erin reads along");
            });
        }
    }

    @Nested
    @DisplayName("everything else without a token")
    class Refused {

        @Test
        @DisplayName("a discussion started with a made-up user id, the cadence's own fallback id included")
        void madeUpStarter() throws Exception {
            for (String user : List.of("made-up", CREATOR, "system:team-cadence")) {
                memberTurn = (memory, id) -> assertNoLibraryTool(offered(memory, teamTask()), user);
                ended(groups.discuss(GROUP, "What is in the handbook?", user, 0));
            }
            assertEquals(3, turns.size());
        }

        @Test
        @DisplayName("a scheduled or self-asserted 1:1 turn, also one that names a discussion that does not exist")
        void oneToOne() {
            for (Provenance provenance : new Provenance[]{Provenance.SELF_ASSERTED, null}) {
                assertNoLibraryTool(offered(turn(OTHER_CONV, CREATOR, provenance, Map.of()), teamTask()), "1:1 " + provenance);
                assertNoLibraryTool(offered(turn(OTHER_CONV, CREATOR, provenance, inDiscussion("gc-none")), teamTask()), "no such discussion");
            }
        }
    }

    @Nested
    @DisplayName("read on the turn it is opened")
    class SameTurn {

        private final CallerIdentity carol = new CallerIdentity("token", "carol", null, Map.of(), false, List.of(TEAM));

        private ConversationMemory carolsTurn(String user) {
            return turn(OTHER_CONV, user, Provenance.VERIFIED, Map.of());
        }

        @Test
        @DisplayName("1:1, personal library: a PDF through the document tools")
        void personal() {
            var model = new ScriptedModel(call("openLibraryDocument", "{\"name\":\"mine/salary\"}"),
                    call("describeDocument", "{\"file\":\"salary.pdf\"}"), call("readDocumentUnit", "{\"file\":\"salary.pdf\",\"unit\":\"p1\"}"));
            run(model, teamTask(), carolsTurn(CREATOR));

            assertTrue(model.results.get(0).contains("Opened mine/salary"), model.results.get(0));
            assertTrue(model.results.get(1).contains("Structure of 'salary.pdf'"), model.results.get(1));
            assertTrue(model.results.get(2).toLowerCase().contains("page 1"), model.results.get(2));
        }

        @Test
        @DisplayName("1:1, team library, no document tools: a text file through readAttachment")
        void teamTextFile() {
            var model = new ScriptedModel(call("openLibraryDocument", "{\"name\":\"team:engineering/notes\"}"),
                    call("readAttachment", "{\"nameOrRef\":\"notes.txt\",\"page\":0}"));
            identities.withIdentity(carol, () -> run(model, task(List.of(TEAM), null), carolsTurn("carol"))).run();

            assertFalse(model.offered.get(0).contains("readDocumentUnit"), "documents.structure is off");
            assertTrue(model.results.get(1).contains("40 bar"), model.results.get(1));
        }

        @Test
        @DisplayName("a member's discussion with a single turn")
        void group() throws Exception {
            var model = new ScriptedModel(call("openLibraryDocument", "{\"name\":\"team:engineering/handbook\"}"),
                    call("readDocumentUnit", "{\"file\":\"handbook.pdf\",\"unit\":\"p1\"}"));
            memberTurn = (memory, id) -> {
                assertEquals(Provenance.VERIFIED, memory.getResolutionProvenance());
                run(model, teamTask(), memory);
            };
            var ended = new ArrayList<GroupConversation>();
            identities.withIdentity(carol, () -> {
                try {
                    ended.add(groups.discuss(GROUP, "What is in the handbook?", "carol", 0));
                } catch (Exception e) {
                    failures.add(e);
                }
            }).run();
            assertTrue(failures.isEmpty(), failures.toString());
            assertEquals(List.of(GroupConversationState.COMPLETED), ended.stream().map(GroupConversation::getState).toList());
            assertEquals(1, turns.size());
            assertTrue(model.results.get(1).toLowerCase().contains("page 1"), model.results.get(1));
        }

        @Test
        @DisplayName("LAZY loading: the reading tools are found right after the opening")
        void lazy() {
            var lazy = teamTask();
            lazy.setEnableBuiltInTools(true);
            lazy.setBuiltInToolsWhitelist(List.of("calculator"));
            lazy.setToolLoadingStrategy(LlmConfiguration.ToolLoadingStrategy.LAZY);
            var model = new ScriptedModel(call("discover_tools", "{\"keywords\":\"openLibraryDocument\"}"),
                    call("openLibraryDocument", "{\"name\":\"mine/salary\"}"), call("discover_tools", "{\"keywords\":\"readDocumentUnit\"}"),
                    call("readDocumentUnit", "{\"file\":\"salary.pdf\",\"unit\":\"p1\"}"));
            run(model, lazy, carolsTurn(CREATOR));

            assertEquals(List.of("discover_tools"), model.offered.get(0));
            assertTrue(model.results.get(3).toLowerCase().contains("page 1"), model.results.toString());
        }

        @Test
        @DisplayName("an opening that waited for an approval is read on the resumed turn")
        void afterAnApproval() throws Exception {
            var approvals = new ToolApprovalsConfig();
            approvals.setRequireApproval(List.of("openLibraryDocument"));
            var memory = carolsTurn(CREATOR);
            var opening = new ScriptedModel(call("openLibraryDocument", "{\"name\":\"mine/salary\"}"));
            var pause = assertThrows(ToolApprovalRequiredException.class, () -> orchestrator.executeIfToolsEnabled(opening, "sys",
                    List.of(UserMessage.from("open it")), teamTask(), memory, approvals, 0));
            assertFalse(store.isGranted(CREATORS_OWN, OTHER_CONV));

            var decision = new HitlDecision();
            decision.setVerdict(HitlDecision.HitlVerdict.APPROVED);
            decision.setDecidedBy("approver");
            var reading = new ScriptedModel(call("readDocumentUnit", "{\"file\":\"salary.pdf\",\"unit\":\"p1\"}"));
            orchestrator.resumeToolLoop(reading, teamTask(), memory, pause.getBatch(), decision, true);

            assertTrue(reading.offered.get(0).contains("readDocumentUnit"), reading.offered.toString());
            assertTrue(reading.results.getLast().toLowerCase().contains("page 1"), reading.results.toString());
        }

        @Test
        @DisplayName("an agent without a library, or a user who has none, sees no new tool; both assembly paths agree")
        void nobodyElsePays() {
            assertEquals(List.of(), offered(carolsTurn("carol"), task(null, "ON_DEMAND")), "no library");
            assertEquals(List.of(), offered(turn(OTHER_CONV, "carol", Provenance.SELF_ASSERTED, Map.of()), teamTask()), "no verified user");

            List<String> viaObjects = new ArrayList<>();
            for (Object tool : orchestrator.collectEnabledTools(teamTask(), carolsTurn("carol"))) {
                ToolObjectReflector.reflect(List.of(tool)).specs().forEach(spec -> viaObjects.add(spec.name()));
            }
            assertEquals(offered(carolsTurn("carol"), teamTask()), viaObjects);
            assertTrue(viaObjects.containsAll(READING_TOOLS), viaObjects.toString());
        }
    }
}
