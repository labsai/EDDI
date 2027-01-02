/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.changes.ConfigChangeContext;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.engine.hitl.oversight.autonomy.AutonomyOverlayService;
import ai.labs.eddi.engine.hitl.oversight.samples.SampledAuditRecorder;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalRule;
import ai.labs.eddi.engine.hitl.tools.AllowedToolCallObserver;
import ai.labs.eddi.engine.hitl.tools.SelfUngatingGuard;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.agents.CapabilityRegistryService;
import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.engine.hitl.tools.ChatTranscriptCodec;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalGate;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionEventListener;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.attachments.AttachmentShareService;
import ai.labs.eddi.engine.attachments.EgressGate;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.documents.index.DocumentIndexing;
import ai.labs.eddi.engine.documents.search.LexicalDocumentSearch;
import ai.labs.eddi.engine.documents.search.SemanticDocumentSearch;
import ai.labs.eddi.engine.documents.summary.DocumentSummaryService;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IMemoryItemConverter;
import ai.labs.eddi.engine.memory.MemorySnapshotService;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.LlmProviderAuthorPolicy;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.security.TurnToolCeiling;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.runtime.internal.handoff.TeamHandoffService;
import ai.labs.eddi.engine.setup.AgentSetupService;
import ai.labs.eddi.modules.apicalls.impl.IApiCallExecutor;
import ai.labs.eddi.modules.llm.capability.JsonResponseFormatPolicy;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.modules.llm.guardrails.ToolResultGuardrail;
import ai.labs.eddi.modules.llm.impl.orchestration.ToolApprovalGateSupport;
import ai.labs.eddi.modules.llm.impl.orchestration.ToolContextBudget;
import ai.labs.eddi.modules.llm.tools.CreateSubAgentTool;
import ai.labs.eddi.modules.llm.tools.impl.DiscoverToolsTool;
import ai.labs.eddi.integrations.email.sendout.SendMailToolsProvider;
import ai.labs.eddi.modules.llm.tools.spi.ToolAssemblyContext;
import ai.labs.eddi.modules.llm.tools.spi.ToolContribution;
import ai.labs.eddi.modules.llm.tools.spi.ToolRequestResolver;
import ai.labs.eddi.modules.llm.tools.spi.ToolSourceProvider;
import ai.labs.eddi.modules.llm.tools.spi.ToolSourceRegistry;
import ai.labs.eddi.modules.llm.tools.ToolExecutionService;
import ai.labs.eddi.modules.llm.tools.impl.*;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.agent.tool.ToolSpecifications;
import dev.langchain4j.data.message.*;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.service.tool.ToolExecutor;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import ai.labs.eddi.engine.internal.GroupConversationService;
import ai.labs.eddi.engine.internal.groups.LiveDiscussionRegistry;
import ai.labs.eddi.modules.llm.tools.GroupDiscussionLauncher;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.ISharedArtifactStore;
import ai.labs.eddi.engine.groups.evidence.EvidenceService;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.ConfigProvider;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import ai.labs.eddi.modules.llm.guardrails.GuardrailService;
import org.jboss.logging.Logger;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

import ai.labs.eddi.engine.tenancy.TenantQuotaService;

import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * Executes the tool-calling agent loop against a ChatModel.
 * <p>
 * Responsibilities:
 * <ul>
 * <li>Assemble the turn's tools (built-in, HTTP-call, MCP, A2A and the other
 * {@code ToolSourceProvider} sources) into specifications and executors</li>
 * <li>Run the iterative tool-calling loop (10 iterations by default, set per
 * task by {@code maxToolIterations}, engine ceiling 100)</li>
 * <li>Manage budget checks, rate limiting, caching, and cost tracking via
 * ToolExecutionService</li>
 * <li>Produce an execution trace for debugging</li>
 * </ul>
 * <p>
 * A stateless singleton, per the pipeline-component contract: the only
 * non-{@code final} fields are the {@code volatile} field-injected
 * collaborators (attachment, deployment, group, artifact, audit and guardrail
 * services), which are deployment-scoped rather than per-conversation state.
 * All conversational state travels through the {@code IConversationMemory}
 * argument. Constructing it directly (as the unit tests do) stays supported —
 * the annotations below only add the managed instance that {@code LlmTask}
 * injects.
 */
@ApplicationScoped
class AgentOrchestrator implements IAgentOrchestrator {
    private static final Logger LOGGER = Logger.getLogger(AgentOrchestrator.class);

    /**
     * Well-known data keys for dynamic agent lifecycle tracking. Aliases of the
     * {@link DynamicAgentToolsProvider} constants (R2 step 2) — kept declared here
     * because tests reference them by this class name.
     */
    public static final String KEY_DYNAMIC_CREATED_AGENT_IDS = DynamicAgentToolsProvider.KEY_DYNAMIC_CREATED_AGENT_IDS;
    public static final String KEY_DYNAMIC_RETAINED_AGENT_IDS = DynamicAgentToolsProvider.KEY_DYNAMIC_RETAINED_AGENT_IDS;

    // === Tool-level HITL (tool-approval gate) ===
    /** Step-data key holding this turn's cumulative gated-pause count (int). */
    static final String KEY_TOOL_PAUSE_COUNT = "hitl:tool_pause_count";
    /** Default transcript serialization cap (bytes). */
    static final int DEFAULT_TRANSCRIPT_MAX_BYTES = PendingToolCallBatch.TRANSCRIPT_MAX_BYTES_DEFAULT;

    /**
     * Fallback for {@code LlmConfiguration.Task#getMaxToolContextTokens()} when a
     * stored config carries an explicit {@code null}. Alias of
     * {@link ToolContextBudget#DEFAULT_MAX_TOOL_CONTEXT_TOKENS} (R2 step 3) kept
     * declared here since it is reflected/referenced by class name in tests.
     *
     * @see ToolContextBudget#enforceToolContextBudget
     */
    static final int DEFAULT_MAX_TOOL_CONTEXT_TOKENS = ToolContextBudget.DEFAULT_MAX_TOOL_CONTEXT_TOKENS;

    /**
     * Deployment-wide fallback for {@code LlmConfiguration.Task#getEnforceBudget()}
     * ({@code eddi.tools.budget.enforce-by-default}, default {@code true}).
     * <p>
     * A configured {@code maxBudgetPerConversation} is <em>enforced</em> unless
     * somebody says otherwise. It used to be the other way round — the ceiling
     * recorded cost and refused nothing until {@code enforceBudget: true} was
     * added, and the deployment-wide key was not even declared in
     * {@code application.properties} — so a ceiling an operator had written down
     * was advisory everywhere (security review 2026-10-15, finding M8). The
     * original reason for the opt-in (built-in tools priced at $0.00 until their
     * pricing was repaired, so a default-on gate would have bound for the first
     * time on upgrade) has passed: pricing has been correct for several releases
     * and the one-time startup WARN that named every unenforced ceiling has run on
     * every deployment since.
     * <p>
     * Opting <em>out</em> is still possible and is now the thing that gets named:
     * {@code "enforceBudget": false} on a task, or
     * {@code eddi.tools.budget.enforce-by-default=false} for the deployment, keeps
     * cost tracking and reporting and turns the refusal off —
     * {@link #warnAboutUnenforcedBudgets} says so once per task so an advisory
     * ceiling is a visible decision, never a default.
     * <p>
     * Read through {@link ConfigProvider} rather than {@code @ConfigProperty}
     * because the value is {@code static final}: CDI injects into instance fields,
     * so an injection annotation here would never fire and the constant would sit
     * at its initializer while looking configurable. (This class became an
     * {@code @ApplicationScoped} bean in PR #604 — that makes
     * {@code @ConfigProperty} viable for *instance* state, but not for this one.)
     */
    static final boolean BUDGET_ENFORCE_DEFAULT = resolveBudgetEnforceDefault();

    private static boolean resolveBudgetEnforceDefault() {
        try {
            return ConfigProvider.getConfig()
                    .getOptionalValue("eddi.tools.budget.enforce-by-default", Boolean.class)
                    .orElse(true);
        } catch (Exception e) {
            // No MicroProfile config available (plain unit test JVM): fall back to the
            // documented default so a test JVM and a deployment agree.
            return true;
        }
    }

    /**
     * Whether a {@code maxBudgetPerConversation} ceiling is refused against on this
     * deployment when the task does not say. Surfaced by the MCP {@code get_agent}
     * and {@code deploy_agent} tools so an operator reading an agent sees the
     * effective state, not just the stored ceiling.
     */
    public static boolean isBudgetEnforcedByDefault() {
        return BUDGET_ENFORCE_DEFAULT;
    }

    /**
     * The effective enforcement state of one task's ceiling: the task's own
     * {@code enforceBudget} when set, else {@link #BUDGET_ENFORCE_DEFAULT}.
     */
    public static boolean isBudgetEnforced(LlmConfiguration.Task task) {
        return task.getEnforceBudget() != null ? task.getEnforceBudget() : BUDGET_ENFORCE_DEFAULT;
    }

    /**
     * Warns, once per configured task, that a {@code maxBudgetPerConversation}
     * ceiling is present but has been opted out of enforcement — on the task
     * ({@code enforceBudget: false}) or deployment-wide
     * ({@code eddi.tools.budget.enforce-by-default=false}).
     * <p>
     * A ceiling that records but never refuses is exactly the "config that silently
     * does nothing" that made this an opt-out: whoever reads the logs must be able
     * to tell an enforced ceiling from an advisory one without opening the task.
     *
     * @param task
     *            the configured LLM task about to run
     */
    static void warnAboutUnenforcedBudgets(LlmConfiguration.Task task) {
        if (task.getMaxBudgetPerConversation() == null || isBudgetEnforced(task)) {
            return;
        }
        if (UNENFORCED_BUDGET_WARNED.add(String.valueOf(task.getId()))) {
            String optOut = task.getEnforceBudget() != null
                    ? "the task opts out with \"enforceBudget\": false"
                    : "this deployment opts out with eddi.tools.budget.enforce-by-default=false";
            LOGGER.warnf("LLM task '%s' sets maxBudgetPerConversation=%s but %s, so the ceiling records cost "
                    + "without ever refusing a tool call. Remove the opt-out to enforce it.",
                    sanitize(String.valueOf(task.getId())), task.getMaxBudgetPerConversation(), optOut);
        }
    }

    /**
     * Task ids already named by {@link #warnAboutUnenforcedBudgets}, so a per-turn
     * check does not emit a per-turn log line. Bounded by the number of configured
     * tasks, not by traffic.
     */
    private static final Set<String> UNENFORCED_BUDGET_WARNED = ConcurrentHashMap.newKeySet();

    // Stateless helpers — safe to instantiate directly (no CDI needed).
    private final ToolApprovalGate toolApprovalGate = new ToolApprovalGate();
    private final ChatTranscriptCodec chatTranscriptCodec = new ChatTranscriptCodec();

    /**
     * Gate supporting cast, extracted to {@link ToolApprovalGateSupport} (R2 step
     * 4).
     */
    private final ToolApprovalGateSupport gateSupport = new ToolApprovalGateSupport(chatTranscriptCodec);

    /**
     * The live tool-calling loop, extracted to {@link ToolLoopRunner} (R2 step 5).
     */
    private final ToolLoopRunner toolLoopRunner;

    /** The HITL resume path, extracted to {@link ToolLoopResumer} (R2 step 5). */
    private final ToolLoopResumer toolLoopResumer;

    // Built-in tools
    private final CalculatorTool calculatorTool;
    private final DateTimeTool dateTimeTool;
    private final WebSearchTool webSearchTool;
    private final DataFormatterTool dataFormatterTool;
    private final WebScraperTool webScraperTool;
    private final TextSummarizerTool textSummarizerTool;
    private final PdfReaderTool pdfReaderTool;
    private final WeatherTool weatherTool;
    private final FetchToolResponsePageTool fetchToolResponsePageTool;
    private final ToolExecutionService toolExecutionService;
    private final A2AToolProviderManager a2aToolProviderManager;

    // For httpcall auto-discovery from workflow
    private final IUserMemoryStore userMemoryStore;
    private final ToolResponseTruncator toolResponseTruncator;
    private final TenantQuotaService tenantQuotaService;
    private final MemorySnapshotService memorySnapshotService;

    // Dynamic agent creation dependencies
    private final AgentSetupService agentSetupService;
    private final CapabilityRegistryService capabilityRegistryService;
    private final IConversationService conversationService;
    private final IAgentFactory agentFactory;
    private final IAgentStore agentStore;
    private final IWorkflowStore workflowStore;
    private final IResourceClientLibrary resourceClientLibrary;

    // Injected by the container after construction, past the constructor's
    // final-field freeze; `volatile` publishes these write-once fields to the
    // per-turn reader threads. Null under direct construction (unit tests), in
    // which case the readAttachment tool is simply never added.
    //
    // Field- rather than constructor-injected only to keep the constructor's
    // signature — and therefore the eight AgentOrchestrator*Test classes that
    // call it directly — untouched.
    @Inject
    volatile IAttachmentStore attachmentStore;

    // Same reason. Handed to TeardownAgentTool so a deleted dynamic agent leaves
    // no deployment record the runtime keeps trying to redeploy.
    @Inject
    volatile IDeploymentStore deploymentStore;

    /**
     * For the teardown tool's permanent delete, which flags the agent's descriptor.
     */
    @Inject
    volatile IDocumentDescriptorStore documentDescriptorStore;

    /** Attributes a sub-agent's configuration writes to the verified caller. */
    @Inject
    volatile ConfigChangeContext configChangeContext;

    @Inject
    volatile AttachmentTextExtractor attachmentTextExtractor;

    /**
     * File sharing through {@code converseWithAgent} (the agent's
     * {@code documents.sharing.*}). Field-injected for the same reason as the
     * stores above; null under direct construction, which means the three-argument
     * tool and no sharing.
     */
    @Inject
    volatile AttachmentShareService attachmentShareService;

    @Inject
    volatile DocumentSettings documentSettings;

    /**
     * The one rule for files leaving the deployment (A2A peers' {@code files}).
     * Field-injected for the same reason as the stores above; null under direct
     * construction, where no A2A tool takes files.
     */
    @Inject
    volatile EgressGate egressGate;

    /**
     * The structure of stored PDFs, for {@code describeDocument} and
     * {@code readDocumentUnit} ({@link DocumentToolsProvider}). Field-injected for
     * the same reason as the stores above; null under direct construction, where
     * the document tools are never assembled.
     */
    @Inject
    volatile DocumentStructureService documentStructureService;

    /**
     * Where the background reading of a large document stands, for the document
     * tools; null under direct construction, where the tools read documents in the
     * turn as before.
     */
    @Inject
    volatile DocumentProcessing documentProcessing;

    /**
     * The search behind {@code searchDocument}; null under direct construction,
     * where the tool searches without counting a meter.
     */
    @Inject
    volatile LexicalDocumentSearch lexicalDocumentSearch;

    /**
     * Semantic {@code searchDocument} for a task with a document index, and where a
     * root's index stands; null under direct construction, where every search is
     * lexical.
     */
    @Inject
    volatile SemanticDocumentSearch semanticDocumentSearch;

    @Inject
    volatile DocumentIndexing documentIndexing;

    /**
     * The background summary behind {@code summarizeDocument}; null under direct
     * construction, where the tool is not offered.
     */
    @Inject
    volatile DocumentSummaryService documentSummaryService;

    /**
     * The personal document library, for the library tools
     * ({@link LibraryToolsProvider}). Field-injected for the same reason as the
     * stores above; null under direct construction, where the library tools are
     * never assembled.
     */
    @Inject
    volatile DocumentLibraryService documentLibraryService;

    /**
     * What the library tools need to decide a turn's team libraries (WP-5b.2); null
     * under direct construction, where no team library is open.
     */
    @Inject
    volatile TeamLibraryEnvironment teamLibraryEnvironment;

    /**
     * {@code eddi.attachments.max-per-turn}: a delegate's turn takes no more files,
     * so a share is capped at it; non-positive means no cap, as for the turn. The
     * initializer is the built-in default for direct construction, where nothing
     * injects the property.
     */
    @ConfigProperty(name = "eddi.attachments.max-per-turn", defaultValue = "5")
    int maxAttachmentsPerTurn = AttachmentContextExtractor.DEFAULT_MAX_ATTACHMENTS_PER_TURN;

    /**
     * I5's two dependencies, field-injected rather than constructor-injected for
     * the same reason as the stores above: the orchestrator is constructed directly
     * by a large number of test classes, and widening the constructor would touch
     * every one. {@code GroupTaskToolsProvider} treats either being null as "no
     * task tools", which is also what a non-group turn means.
     */
    @Inject
    volatile LiveDiscussionRegistry liveDiscussionRegistry;

    @Inject
    volatile IAgentGroupStore agentGroupStore;

    /**
     * Cross-team handoff. Null in tests that build the orchestrator by hand, which
     * {@code TeamHandoffToolsProvider} reads as "no handoff tool".
     */
    @Inject
    volatile TeamHandoffService teamHandoffService;

    /**
     * I17's store, field-injected for the same reason as the two above.
     * {@code ArtifactToolsProvider} treats null as "no artifact tools".
     */
    @Inject
    volatile ISharedArtifactStore sharedArtifactStore;

    /**
     * Evidence sheets. Field-injected like the above; {@code EvidenceToolsProvider}
     * treats null as "no evidence tools".
     */
    @Inject
    volatile EvidenceService evidenceService;

    /**
     * The agent-operations tools (team scorecard, budget proposal, follow-up
     * booking). A CDI bean of its own because it needs a handful of services no
     * other provider does; null under direct construction, where the tools are
     * simply absent.
     */
    @Inject
    volatile AgentOpsToolsProvider agentOpsToolsProvider;

    /**
     * Email send-out's {@code sendMail} (email plan v3 §10), contributed only to a
     * mail turn carrying the channel's send-out grant. Null under direct
     * construction, where the tool is simply absent.
     */
    @Inject
    volatile SendMailToolsProvider sendMailToolsProvider;

    /**
     * The sampled audit, told about every allowed tool call. Field-injected for the
     * same reason as the stores above; null under direct construction, where no
     * call is sampled.
     */
    @Inject
    volatile SampledAuditRecorder sampledAuditRecorder;

    /**
     * M-A1: the USE check {@code recruit_agent} applies on behalf of the
     * discussion's owner. Field-injected for the same reason as the stores above;
     * null under direct construction, where recruitment is unchecked as before.
     */
    @Inject
    volatile ResourceAccessGuard resourceAccessGuard;

    /**
     * Read when the dynamic-agent tools are built, on the turn's own thread, to
     * learn whether the principal the USE check asks about is an administrator
     * (M-A1 / review #5). Field-injected for the same reason as the fields above.
     */
    @Inject
    volatile CallerIdentityContext callerIdentityContext;

    /**
     * Starts the discussions of {@code delegate_to_group}. An {@link Instance},
     * resolved when the tools are built: the group service reaches this class
     * through the conversation pipeline, so it is never needed while either bean is
     * created. Null under direct construction, where the tool is never offered.
     */
    @Inject
    volatile Instance<GroupConversationService> groupConversationService;

    /**
     * The per-user cap on sub-agents created outside a group discussion.
     * Field-injected for the same reason as the fields above; null under direct
     * construction, where no cap applies.
     */
    @Inject
    volatile StandaloneDynamicAgents standaloneDynamicAgents;

    /**
     * Lets {@code create_sub_agent} refuse up front what the LLM store would refuse
     * from the turn's caller. Field-injected for the same reason as the fields
     * above; null under direct construction, where nothing is refused.
     */
    @Inject
    volatile LlmProviderAuthorPolicy llmProviderAuthorPolicy;

    /**
     * Re-applies a task's input guardrails to the earlier turns the recall tool
     * returns ({@link ContextualToolsProvider}). Field-injected for the same reason
     * as the fields above; null under direct construction, where recalled turns are
     * returned as stored.
     */
    @Inject
    volatile GuardrailService guardrailService;

    /**
     * Agent Health's {@code report_conversation_outcome}, handed to
     * {@link BuiltinToolsProvider} through a supplier. Field-injected for the same
     * reason as the fields above; null under direct construction, where the tool is
     * never offered.
     */
    @Inject
    volatile ReportConversationOutcomeTool reportConversationOutcomeTool;

    /**
     * Puts an agent's suspended earned-autonomy categories on the gate of a
     * <em>resumed</em> tool loop, as {@code LlmTask} does on the live one.
     * Field-injected for the same reason as the fields above; null under direct
     * construction, where no suspension is overlaid.
     */
    @Inject
    volatile AutonomyOverlayService autonomyOverlay;

    /**
     * Hands the {@code toolCallGuardrails} engine to the tool loop, which is not a
     * CDI bean; an initializer rather than a constructor parameter for the same
     * reason as the fields above. Never called under direct construction, where the
     * loop runs without argument guardrails as before.
     */
    @Inject
    void setToolCallGuardrails(ToolCallGuardrails toolCallGuardrails) {
        toolLoopRunner.toolCallGuardrails = toolCallGuardrails;
    }

    /**
     * Hands the tool loop what tells who reads a discussion, for the same reason as
     * {@link #setToolCallGuardrails}. Without it every turn in a discussion counts
     * as read by other people there.
     */
    @Inject
    void setToolLoopTeamEnvironment(TeamLibraryEnvironment environment) {
        toolLoopRunner.teamLibraryEnvironment = environment;
    }

    /**
     * Test seam for supplying the attachment services to a directly-constructed
     * orchestrator (CDI populates the fields above in production). Previously this
     * was the sole wiring path, pushed in by {@code LlmTask}'s
     * {@code @PostConstruct} — which left any other future injector of this bean
     * holding an orchestrator with no attachment services, since {@code LlmTask} is
     * itself lazily created.
     */
    void setAttachmentServices(IAttachmentStore attachmentStore, AttachmentTextExtractor attachmentTextExtractor) {
        this.attachmentStore = attachmentStore;
        this.attachmentTextExtractor = attachmentTextExtractor;
    }

    // HITL tool-approval resume dependencies (Task 9)
    private final IHitlToolJournalStore journalStore;
    final ConversationHistoryBuilder conversationHistoryBuilder;

    /**
     * Governs what a tool result looks like by the time the model sees it. Held
     * here rather than in {@link ToolLoopRunner} alone because the runner is
     * constructed, not injected.
     */
    private final ToolResultGuardrail toolResultGuardrail;

    /**
     * In-turn tool-context budget enforcement, extracted to
     * {@link ToolContextBudget} (R2 step 3). Constructed here (not a CDI bean, per
     * the collaborator pattern rule 3.0-4) since its only dependency —
     * {@code tokenCounterFactory} — is already a constructor parameter.
     * <p>
     * That is the SAME estimator factory {@code LlmTask} uses to window
     * conversation history, reused to meter the in-turn tool context. Deliberately
     * not a second estimator: one accounting rule for both halves of the request
     * means a budget expressed in tokens keeps meaning the same thing wherever it
     * is set.
     * <p>
     * Named {@code toolContextBudgetGuard}, not {@code toolContextBudget} — {@code
     * runToolCallLoop} already has a local {@code int toolContextBudget} (the
     * resolved token ceiling) that would otherwise shadow this field.
     */
    private final ToolContextBudget toolContextBudgetGuard;

    /**
     * Httpcall tool discovery, extracted to {@link HttpCallToolsProvider} (R2 step
     * 2). Constructed here since all six dependencies it needs are already
     * constructor parameters.
     */
    private final HttpCallToolsProvider httpCallToolsProvider;

    /**
     * MCP tool discovery, extracted to {@link McpToolsProvider} (R2 step 2).
     */
    private final McpToolsProvider mcpToolsProvider;

    /**
     * The nine plain built-in tool beans, extracted to {@link BuiltinToolsProvider}
     * (R2 step 2). Constructed here rather than per call because every one of its
     * dependencies is a {@code final} constructor-injected bean.
     */
    private final BuiltinToolsProvider builtinToolsProvider;

    /**
     * Convenience constructor without a tool-result guardrail, for tests and for
     * callers that construct an orchestrator directly.
     * <p>
     * The guardrail is still applied — it is constructed here with a {@code null}
     * meter registry, which only turns metrics off. A constructor that skipped
     * governance entirely would let a test pass while asserting behaviour that
     * production does not have.
     */
    AgentOrchestrator(CalculatorTool calculatorTool, DateTimeTool dateTimeTool, WebSearchTool webSearchTool, DataFormatterTool dataFormatterTool,
            WebScraperTool webScraperTool, TextSummarizerTool textSummarizerTool, PdfReaderTool pdfReaderTool, WeatherTool weatherTool,
            FetchToolResponsePageTool fetchToolResponsePageTool,
            ToolExecutionService toolExecutionService, McpToolProviderManager mcpToolProviderManager, A2AToolProviderManager a2aToolProviderManager,
            IWorkflowStore workflowStore, IResourceClientLibrary resourceClientLibrary,
            IApiCallExecutor apiCallExecutor, IJsonSerialization jsonSerialization, IMemoryItemConverter memoryItemConverter,
            IUserMemoryStore userMemoryStore, ToolResponseTruncator toolResponseTruncator, TenantQuotaService tenantQuotaService,
            MemorySnapshotService memorySnapshotService,
            AgentSetupService agentSetupService, CapabilityRegistryService capabilityRegistryService,
            IConversationService conversationService, IAgentFactory agentFactory, IAgentStore agentStore,
            IHitlToolJournalStore journalStore, ConversationHistoryBuilder conversationHistoryBuilder,
            TokenCounterFactory tokenCounterFactory) {
        this(calculatorTool, dateTimeTool, webSearchTool, dataFormatterTool, webScraperTool, textSummarizerTool, pdfReaderTool, weatherTool,
                fetchToolResponsePageTool, toolExecutionService, mcpToolProviderManager, a2aToolProviderManager, workflowStore,
                resourceClientLibrary, apiCallExecutor, jsonSerialization, memoryItemConverter, userMemoryStore, toolResponseTruncator,
                tenantQuotaService, memorySnapshotService, agentSetupService, capabilityRegistryService, conversationService, agentFactory,
                agentStore, journalStore, conversationHistoryBuilder, tokenCounterFactory, new ToolResultGuardrail(null));
    }

    @Inject
    AgentOrchestrator(CalculatorTool calculatorTool, DateTimeTool dateTimeTool, WebSearchTool webSearchTool, DataFormatterTool dataFormatterTool,
            WebScraperTool webScraperTool, TextSummarizerTool textSummarizerTool, PdfReaderTool pdfReaderTool, WeatherTool weatherTool,
            FetchToolResponsePageTool fetchToolResponsePageTool,
            ToolExecutionService toolExecutionService, McpToolProviderManager mcpToolProviderManager, A2AToolProviderManager a2aToolProviderManager,
            IWorkflowStore workflowStore, IResourceClientLibrary resourceClientLibrary,
            IApiCallExecutor apiCallExecutor, IJsonSerialization jsonSerialization, IMemoryItemConverter memoryItemConverter,
            IUserMemoryStore userMemoryStore, ToolResponseTruncator toolResponseTruncator, TenantQuotaService tenantQuotaService,
            MemorySnapshotService memorySnapshotService,
            AgentSetupService agentSetupService, CapabilityRegistryService capabilityRegistryService,
            IConversationService conversationService, IAgentFactory agentFactory, IAgentStore agentStore,
            IHitlToolJournalStore journalStore, ConversationHistoryBuilder conversationHistoryBuilder,
            TokenCounterFactory tokenCounterFactory, ToolResultGuardrail toolResultGuardrail) {
        this.calculatorTool = calculatorTool;
        this.dateTimeTool = dateTimeTool;
        this.webSearchTool = webSearchTool;
        this.dataFormatterTool = dataFormatterTool;
        this.webScraperTool = webScraperTool;
        this.textSummarizerTool = textSummarizerTool;
        this.pdfReaderTool = pdfReaderTool;
        this.weatherTool = weatherTool;
        this.toolExecutionService = toolExecutionService;
        this.a2aToolProviderManager = a2aToolProviderManager;
        this.fetchToolResponsePageTool = fetchToolResponsePageTool;
        this.userMemoryStore = userMemoryStore;
        this.toolResponseTruncator = toolResponseTruncator;
        this.tenantQuotaService = tenantQuotaService;
        this.memorySnapshotService = memorySnapshotService;
        this.agentSetupService = agentSetupService;
        this.capabilityRegistryService = capabilityRegistryService;
        this.conversationService = conversationService;
        this.agentFactory = agentFactory;
        this.agentStore = agentStore;
        this.workflowStore = workflowStore;
        this.resourceClientLibrary = resourceClientLibrary;
        this.journalStore = journalStore;
        this.conversationHistoryBuilder = conversationHistoryBuilder;
        this.toolContextBudgetGuard = new ToolContextBudget(tokenCounterFactory);
        this.toolResultGuardrail = toolResultGuardrail;
        this.httpCallToolsProvider = new HttpCallToolsProvider(agentStore, workflowStore, resourceClientLibrary,
                apiCallExecutor, jsonSerialization, memoryItemConverter);
        this.mcpToolsProvider = new McpToolsProvider(agentStore, workflowStore, resourceClientLibrary, mcpToolProviderManager);
        this.toolLoopRunner = new ToolLoopRunner(toolExecutionService, toolResponseTruncator, tenantQuotaService,
                memorySnapshotService, toolApprovalGate, gateSupport, toolContextBudgetGuard, toolResultGuardrail);
        this.toolLoopRunner.setAllowedCallObserver(AllowedToolCallObserver.deferred(() -> sampledAuditRecorder));
        this.toolLoopResumer = new ToolLoopResumer(this, toolLoopRunner, gateSupport, chatTranscriptCodec, journalStore);
        this.builtinToolsProvider = new BuiltinToolsProvider(calculatorTool, dateTimeTool, webSearchTool,
                dataFormatterTool, webScraperTool, textSummarizerTool, pdfReaderTool, weatherTool,
                fetchToolResponsePageTool, () -> reportConversationOutcomeTool);
    }

    /**
     * Result of an agent execution.
     *
     * @param response
     *            the final LLM text response
     * @param trace
     *            list of tool call/result trace entries for debugging
     * @param responseMetadata
     *            metadata about the execution (aggregate token usage across
     *            tool-loop iterations). Never null; empty when unavailable.
     * @param toolExchange
     *            the tool calls the loop executed and their results, in order
     *            (never the history it started from, never the final answer). Never
     *            null; empty when no tool ran or the path does not record it.
     * @param resumeTranscript
     *            set only by a HITL resume: the complete message list the
     *            continuation sent the model for its final answer (the frozen
     *            system prompt and history, every tool exchange before and after
     *            the pause, without the final answer itself) — what a same-model
     *            re-ask of that answer starts from. Empty on every other path, and
     *            when the resume did not record it.
     */
    record ExecutionResult(String response, List<Map<String, Object>> trace, Map<String, Object> responseMetadata,
            List<ChatMessage> toolExchange, List<ChatMessage> resumeTranscript) {
        ExecutionResult {
            toolExchange = toolExchange != null ? List.copyOf(toolExchange) : List.of();
            resumeTranscript = resumeTranscript != null ? List.copyOf(resumeTranscript) : List.of();
        }

        /** Convenience constructor — no resume transcript recorded. */
        ExecutionResult(String response, List<Map<String, Object>> trace, Map<String, Object> responseMetadata, List<ChatMessage> toolExchange) {
            this(response, trace, responseMetadata, toolExchange, List.of());
        }

        /** Convenience constructor — no tool exchange recorded. */
        ExecutionResult(String response, List<Map<String, Object>> trace, Map<String, Object> responseMetadata) {
            this(response, trace, responseMetadata, List.of());
        }

        /** Convenience constructor — no response metadata (empty map). */
        ExecutionResult(String response, List<Map<String, Object>> trace) {
            this(response, trace, Map.of());
        }
    }

    /**
     * Collect enabled tools, append tool instructions to system message, and
     * execute the tool-calling loop.
     *
     * @return null if no tools are enabled (caller should use legacy mode),
     *         otherwise the execution result
     */
    ExecutionResult executeIfToolsEnabled(ChatModel chatModel, String systemMessage, List<ChatMessage> chatMessages, LlmConfiguration.Task task,
                                          IConversationMemory memory)
            throws LifecycleException {
        // Backward-compatible overload: no tool-approval gate (config null, index -1).
        return executeIfToolsEnabled(chatModel, systemMessage, chatMessages, task, memory, null, -1);
    }

    /**
     * Backward-compatible overload without an explicit JSON response-format policy
     * — the tool loop's requests carry no response format.
     */
    ExecutionResult executeIfToolsEnabled(ChatModel chatModel, String systemMessage, List<ChatMessage> chatMessages, LlmConfiguration.Task task,
                                          IConversationMemory memory, ToolApprovalsConfig effectiveToolApprovals, int llmTaskIndex,
                                          int transcriptMaxBytes)
            throws LifecycleException {
        return executeIfToolsEnabled(chatModel, systemMessage, chatMessages, task, memory, effectiveToolApprovals, llmTaskIndex, transcriptMaxBytes,
                JsonResponseFormatPolicy.DISABLED);
    }

    /**
     * Collect enabled tools and run the tool-calling loop with the tool-approval
     * gate active.
     *
     * @param effectiveToolApprovals
     *            the resolved tool-approval config (task override or agent
     *            default); {@code null}/empty means the gate is inert —
     *            byte-identical to the pre-HITL behavior.
     * @param llmTaskIndex
     *            the position of {@code task} in the llmConfig task list — recorded
     *            on the pending batch so resume re-enters the correct task.
     */
    ExecutionResult executeIfToolsEnabled(ChatModel chatModel, String systemMessage, List<ChatMessage> chatMessages, LlmConfiguration.Task task,
                                          IConversationMemory memory, ToolApprovalsConfig effectiveToolApprovals, int llmTaskIndex)
            throws LifecycleException {
        // Backward-compatible overload: transcript cap defaults to the constant
        // (callers that have not been updated to pass the configured value keep the
        // exact pre-existing behavior).
        return executeIfToolsEnabled(chatModel, systemMessage, chatMessages, task, memory, effectiveToolApprovals, llmTaskIndex,
                DEFAULT_TRANSCRIPT_MAX_BYTES);
    }

    /**
     * Collect enabled tools and run the tool-calling loop with the tool-approval
     * gate active.
     *
     * @param effectiveToolApprovals
     *            the resolved tool-approval config (task override or agent
     *            default); {@code null}/empty means the gate is inert —
     *            byte-identical to the pre-HITL behavior.
     * @param llmTaskIndex
     *            the position of {@code task} in the llmConfig task list — recorded
     *            on the pending batch so resume re-enters the correct task.
     * @param transcriptMaxBytes
     *            the configured cap (bytes) for serializing the frozen transcript
     *            into a {@link PendingToolCallBatch} on a tool pause — resolved by
     *            {@code LlmTask} from {@code eddi.hitl.tool.transcript-max-bytes}
     *            (default
     *            {@link PendingToolCallBatch#TRANSCRIPT_MAX_BYTES_DEFAULT}).
     * @param jsonPolicy
     *            decides whether the tool-loop's model requests carry
     *            {@code ResponseFormat.JSON}. Resolved per request against whether
     *            that request actually carries tool specifications, so a provider
     *            that rejects JSON mode alongside function calling (Gemini) is
     *            never sent both.
     */
    @Override
    public ExecutionResult executeIfToolsEnabled(ChatModel chatModel, String systemMessage, List<ChatMessage> chatMessages,
                                                 LlmConfiguration.Task task,
                                                 IConversationMemory memory, ToolApprovalsConfig effectiveToolApprovals, int llmTaskIndex,
                                                 int transcriptMaxBytes, JsonResponseFormatPolicy jsonPolicy)
            throws LifecycleException {
        return executeIfToolsEnabled(chatModel, systemMessage, chatMessages, task, memory, effectiveToolApprovals, llmTaskIndex,
                transcriptMaxBytes, jsonPolicy, null);
    }

    @Override
    public ExecutionResult executeIfToolsEnabled(ChatModel chatModel, String systemMessage, List<ChatMessage> chatMessages,
                                                 LlmConfiguration.Task task,
                                                 IConversationMemory memory, ToolApprovalsConfig effectiveToolApprovals, int llmTaskIndex,
                                                 int transcriptMaxBytes, JsonResponseFormatPolicy jsonPolicy,
                                                 ToolExchangeRecorder exchangeRecorder)
            throws LifecycleException {

        // Discover + register all tools (every ToolSourceProvider: built-in, http,
        // mcp, a2a, ...) — the SAME prologue the resume path uses.
        ToolSetup setup = buildToolSetup(task, memory);

        // No tools? Return null — caller should use legacy mode.
        if (setup.toolSpecs().isEmpty()) {
            return null;
        }

        // The trace records where each call went, for a later turn's tool context.
        return ToolTraceAddresses.enrich(executeWithTools(chatModel, systemMessage, chatMessages, setup, task, memory, effectiveToolApprovals,
                llmTaskIndex, transcriptMaxBytes, jsonPolicy, exchangeRecorder), setup);
    }

    /**
     * Assembles the turn's tools exactly as {@link #executeIfToolsEnabled} does and
     * reports whether any of them is not the reply tool.
     *
     * @see IAgentOrchestrator#offersTools
     */
    @Override
    public boolean offersTools(LlmConfiguration.Task task, IConversationMemory memory) {
        ToolSetup setup = buildToolSetup(task, memory);
        String replyTool = setup.answerToolName();
        return setup.toolSpecs().stream().anyMatch(spec -> !spec.name().equals(replyTool));
    }

    /**
     * @see IAgentOrchestrator#reaskFinalAnswer
     */
    @Override
    public ExecutionResult reaskFinalAnswer(ChatModel chatModel, List<ChatMessage> transcript, Integer maxOutputTokens,
                                            LlmConfiguration.Task task, IConversationMemory memory, JsonResponseFormatPolicy jsonPolicy)
            throws LifecycleException {
        ToolSetup setup = buildToolSetup(task, memory);
        List<ToolSpecification> specs = setup.toolSpecs();
        String answerToolName = setup.answerToolName();
        ChatRequest.Builder requestBuilder = ChatRequest.builder().messages(transcript);
        if (!specs.isEmpty()) {
            requestBuilder.toolSpecifications(specs);
        }
        // Gemini under a forced call: this request carries every tool of the task
        // (a LAZY catalog included), so it is the likeliest to be too large.
        var toolChoiceGuard = GeminiToolChoiceGuard.forRun(task, jsonPolicy != null ? jsonPolicy.provider() : null);
        if (answerToolName != null) {
            // answerMode "tool": the re-ask is answered through the reply tool too, so
            // no response format; the forced call where the provider has one.
            var toolChoice = toolChoiceGuard.choose(AnswerTool.toolChoice(task, jsonPolicy), specs);
            if (toolChoice != null) {
                requestBuilder.toolChoice(toolChoice);
            }
        } else if (jsonPolicy != null) {
            var responseFormat = jsonPolicy.resolve(!specs.isEmpty());
            if (responseFormat != null) {
                requestBuilder.responseFormat(responseFormat);
            }
        }
        if (maxOutputTokens != null) {
            requestBuilder.maxOutputTokens(maxOutputTokens);
        }
        ChatRequest request = requestBuilder.build();
        // The turn's cancel flag: a cancelled turn starts no further re-ask attempt and
        // waits out no backoff.
        BooleanSupplier cancelled = memory != null ? memory::isCancelled : null;
        ChatResponse response = AgentExecutionHelper.executeWithRetry(() -> toolChoiceGuard.chat(chatModel, request), task,
                "Agent final-answer re-ask", new long[1], null, cancelled);
        // A tool request is never executed here (that is the point): an answer that
        // asks for one is simply an unusable reply.
        AiMessage answer = response.aiMessage();
        // ... except the reply tool of answerMode "tool", which is not executed
        // either: its arguments are the answer.
        var extraction = AnswerTool.extract(answer, answerToolName);
        String text;
        if (extraction.answered()) {
            text = extraction.answerText();
            AnswerTool.count(AnswerTool.OUTCOME_REPLY);
        } else {
            text = answer != null && !answer.hasToolExecutionRequests() && answer.text() != null ? answer.text() : "";
        }
        Map<String, Object> metadata = new HashMap<>();
        if (response.metadata() != null && response.metadata().tokenUsage() != null) {
            metadata.put("tokenUsage", tokenUsageMap(response.metadata().tokenUsage()));
        }
        return new ExecutionResult(text, List.of(), metadata);
    }

    /**
     * Re-enter the tool-calling loop after a HITL tool pause was resolved by a
     * human. Replays the persisted transcript, applies the per-call verdicts from
     * {@code decision} (approved calls execute at-most-once via the write-ahead
     * journal; rejected calls become synthetic error tool results), then continues
     * the loop until the model produces a final response — or re-pauses on a fresh
     * gated call.
     * <p>
     * Delegates to {@link ToolLoopResumer#resumeToolLoop}, with a tool setup
     * rebuilt from the task exactly as the live path builds it. This overload
     * resumes with {@link JsonResponseFormatPolicy#DISABLED}.
     * {@code LlmTask.executeResume} calls it.
     *
     * @param chatModel
     *            the resolved chat model for the paused task (rebuilt by
     *            {@code LlmTask.executeResume} exactly as the normal path does)
     * @param task
     *            the paused LLM task (identity-bound to {@code batch})
     * @param memory
     *            the live conversation memory
     * @param batch
     *            the interrupted tool-call batch carrying the frozen transcript and
     *            gated calls
     * @param decision
     *            the human decision being applied
     * @param toolHitlEnabled
     *            whether the tool-approval gate is active for the resumed turn, so
     *            a fresh gated call can pause again
     * @return the execution result (final response + tool trace)
     */
    ExecutionResult resumeToolLoop(ChatModel chatModel, LlmConfiguration.Task task, IConversationMemory memory, PendingToolCallBatch batch,
                                   HitlDecision decision, boolean toolHitlEnabled)
            throws LifecycleException {
        return resumeToolLoop(chatModel, task, memory, batch, decision, toolHitlEnabled, JsonResponseFormatPolicy.DISABLED);
    }

    /** @see ToolLoopResumer#resumeToolLoop */
    @Override
    public ExecutionResult resumeToolLoop(ChatModel chatModel, LlmConfiguration.Task task, IConversationMemory memory,
                                          PendingToolCallBatch batch,
                                          HitlDecision decision, boolean toolHitlEnabled,
                                          JsonResponseFormatPolicy jsonPolicy)
            throws LifecycleException {
        // buildToolSetup is called HERE, on this instance, rather than inside the
        // resumer through its back-reference: the resumer captured the orchestrator at
        // construction, so resolving it there would bypass a spy/override of this
        // method — and the toolRequestResolvers map it produces is what enforces
        // request pinning on resume.
        ToolSetup setup = buildToolSetup(task, memory);
        return ToolTraceAddresses.enrich(toolLoopResumer.resumeToolLoop(chatModel, task, memory, batch, decision, toolHitlEnabled, jsonPolicy,
                setup), setup);
    }

    /** Journal-stored result cap (bytes) — matches the journal store's own cap. */
    static final int JOURNAL_RESULT_MAX_BYTES = 32_768;

    /** @see ToolLoopResumer#auditOutcomeUnknown */
    void auditOutcomeUnknown(IConversationMemory memory, PendingToolCallBatch.PendingToolCall c) {
        toolLoopResumer.auditOutcomeUnknown(memory, c);
    }

    /**
     * The tool discovery + registration result shared by the live path
     * ({@link #executeWithTools}) and the HITL resume path
     * ({@link #resumeToolLoop}). Holds the fully merged specs/executors/sources
     * plus the built-in-only specs (needed for LAZY activation).
     *
     * @param toolSpecs
     *            every registered tool spec (built-in, http, mcp, a2a and the other
     *            sources)
     * @param toolExecutors
     *            dispatch name → executor for every registered tool
     * @param toolSources
     *            dispatch name → provenance tag for gate qualified matching
     * @param builtInSpecs
     *            the specs LAZY keeps behind {@code discover_tools} and activates
     *            from: by default the built-in specs (copy taken before external
     *            merge); with {@code lazySources} naming http/mcp/a2a, every
     *            lazily-managed spec of those sources too (see
     *            {@link LazyToolCatalog#complete}). A call to one of them that is
     *            not active is refused, not run
     * @param toolCanonicalNames
     *            dispatch name → configuration slug, for built-ins only. Lets the
     *            executor boundary price a call and pick its cache TTL under the
     *            token the agent designer actually configured
     *            ({@code searchWeb → websearch}); tools that are configured under
     *            their dispatch name (http/mcp/a2a) are simply absent
     * @param toolRequestResolvers
     *            dispatch name → how to resolve what the tool would send, http
     *            source only. Populated by the registry only for names whose http
     *            spec actually survived collision resolution, so a builtin that won
     *            a collision can never be pinned against the losing http tool's
     *            request
     * @param answerTool
     *            the terminal reply tool of {@code answerMode: "tool"} (also
     *            present in {@code toolSpecs}, with no executor), or null when the
     *            task answers in text
     * @param mandatoryApprovalRules
     *            the mandatory, argument-aware approval rules the tool sources
     *            attached this turn
     *            ({@code ToolSourceProvider#mandatoryApprovals}); a call one
     *            matches is gated whatever the agent's approval patterns say. Never
     *            null
     */
    record ToolSetup(List<ToolSpecification> toolSpecs, Map<String, ToolExecutor> toolExecutors,
            Map<String, String> toolSources, List<ToolSpecification> builtInSpecs,
            Map<String, String> toolCanonicalNames, Map<String, String> toolEndpoints,
            Map<String, ToolRequestResolver> toolRequestResolvers, ToolSpecification answerTool,
            List<MandatoryApprovalRule> mandatoryApprovalRules) {

        ToolSetup {
            mandatoryApprovalRules = mandatoryApprovalRules == null ? List.of() : List.copyOf(mandatoryApprovalRules);
        }

        /** A setup without mandatory-approval rules. */
        ToolSetup(List<ToolSpecification> toolSpecs, Map<String, ToolExecutor> toolExecutors,
                Map<String, String> toolSources, List<ToolSpecification> builtInSpecs,
                Map<String, String> toolCanonicalNames, Map<String, String> toolEndpoints,
                Map<String, ToolRequestResolver> toolRequestResolvers, ToolSpecification answerTool) {
            this(toolSpecs, toolExecutors, toolSources, builtInSpecs, toolCanonicalNames, toolEndpoints, toolRequestResolvers, answerTool,
                    List.of());
        }

        /** This setup with {@code rules} as its mandatory-approval rules. */
        ToolSetup withMandatoryApprovalRules(List<MandatoryApprovalRule> rules) {
            return new ToolSetup(toolSpecs, toolExecutors, toolSources, builtInSpecs, toolCanonicalNames, toolEndpoints, toolRequestResolvers,
                    answerTool, rules);
        }

        /** A setup without a reply tool. */
        ToolSetup(List<ToolSpecification> toolSpecs, Map<String, ToolExecutor> toolExecutors,
                Map<String, String> toolSources, List<ToolSpecification> builtInSpecs,
                Map<String, String> toolCanonicalNames, Map<String, String> toolEndpoints,
                Map<String, ToolRequestResolver> toolRequestResolvers) {
            this(toolSpecs, toolExecutors, toolSources, builtInSpecs, toolCanonicalNames, toolEndpoints, toolRequestResolvers, null);
        }

        /** The reply tool's name, or null when the task answers in text. */
        String answerToolName() {
            return answerTool != null ? answerTool.name() : null;
        }
    }

    /**
     * Runs the same tool discovery + registration prologue for a task that the live
     * loop uses, so the live path and {@link #resumeToolLoop} share ONE copy.
     * Collects enabled built-in tools, discovers httpcall/mcpcall/a2a tools from
     * the workflow, builds specs + executors via reflection, and merges external
     * tools — returning the fully populated {@link ToolSetup}.
     */
    ToolSetup buildToolSetup(LlmConfiguration.Task task, IConversationMemory memory) {
        var ctx = toolAssemblyContext(task, memory);
        var merger = ToolSourceRegistry.newMerger();

        // Phase 1 — the object-producing sources, in the order collectAllBuiltInTools
        // adds its share of them: the nine plain beans, then user memory and
        // conversation recall, then the dynamic-agent block, then the group-task,
        // team-handoff and artifact sources, then the document tools, the library tools
        // and readAttachment
        // (the optional
        // agent-ops provider is appended after it). That late position is why
        // AttachmentToolsProvider exists separately from ContextualToolsProvider. Every
        // one is a provider now, so a single
        // failing source costs the turn only its own tools.
        var contextual = contextualToolsProvider();
        // Asked first, contributed in its place: a turn that can open a library
        // document gets the tools that read files, although it has no file yet.
        var libraryTools = libraryToolsProvider();
        boolean openableFiles = libraryTools.offersOpening(ctx);
        var phaseOne = new ArrayList<ToolSourceProvider>(List.of(builtinToolsProvider, contextual, dynamicAgentToolsProvider(),
                new GroupTaskToolsProvider(liveDiscussionRegistry, agentGroupStore),
                new TeamHandoffToolsProvider(liveDiscussionRegistry, agentGroupStore, teamHandoffService,
                        new HandoffFileSupport(attachmentStore, documentLibraryService, documentSettings, teamLibraryEnvironment)),
                new ArtifactToolsProvider(liveDiscussionRegistry, agentGroupStore, sharedArtifactStore),
                new EvidenceToolsProvider(liveDiscussionRegistry, agentGroupStore, evidenceService),
                new GroupShareToolsProvider(liveDiscussionRegistry, agentGroupStore, attachmentShareService, attachmentStore, documentSettings,
                        maxAttachmentsPerTurn).withTeamEnvironment(teamLibraryEnvironment),
                documentToolsProvider().withOpenableFiles(openableFiles), libraryTools, new AttachmentToolsProvider(contextual, openableFiles)));
        if (agentOpsToolsProvider != null) {
            phaseOne.add(agentOpsToolsProvider);
        }
        if (sendMailToolsProvider != null) {
            phaseOne.add(sendMailToolsProvider);
        }
        merger.addAll(phaseOne, ctx);

        // LAZY registers every built-in's executor but shows the model only
        // discover_tools until it asks. The meta-tool advertises the specs phase 1
        // just contributed, so it can only be built here — between the two phases —
        // and it must land before the builtInSpecs snapshot, exactly as it did when
        // collectEnabledTools appended it to the list reflection then ran over.
        //
        // Gated on built-ins being enabled, restoring the pre-R2 shape: the path this
        // replaced (collectEnabledTools) returned BEFORE its LAZY branch when
        // enableBuiltInTools was null/false. Without the gate, an agent with
        // built-ins off, LAZY, and no http/mcp/a2a tools went from an empty toolSpecs
        // — which makes buildToolList return null and the turn fall back to legacy
        // non-tool completion — to a single discover_tools spec, entering the full
        // tool loop and being offered a meta-tool that can activate nothing. A
        // different request shape and a different cost, from a refactor billed as a
        // pure move.
        Boolean builtInsEnabled = task.getEnableBuiltInTools();
        // lazySources naming http/mcp/a2a: the meta-tool's catalog is only known
        // once phase 2 has merged, so the name is reserved here (a remote tool still
        // cannot take it) and LazyToolCatalog.complete fills it in. Without such a
        // source this is the unchanged built-in-only path below.
        boolean externalLazy = LazyToolCatalog.externalLazy(task);
        boolean lazyBuiltins = task.getToolLoadingStrategy() == LlmConfiguration.ToolLoadingStrategy.LAZY
                && builtInsEnabled != null && builtInsEnabled
                && LazyToolCatalog.lazySources(task).contains(LazyToolCatalog.SOURCE_BUILTIN);
        Set<String> phaseOneNames = new HashSet<>();
        if (externalLazy) {
            merger.specsSoFar().forEach(spec -> phaseOneNames.add(spec.name()));
            merger.addContribution("builtin", LazyToolCatalog.placeholder());
        } else if (lazyBuiltins) {
            merger.addContribution("builtin", discoverToolsContribution(merger.specsSoFar(), task));
        }

        // The LAZY activation target: what phase 1 produced, before any external
        // source merges in.
        List<ToolSpecification> builtInSpecs = merger.specsSoFar();

        // Phase 2 — the externally-discovered sources. Merged after phase 1 so a
        // remote tool can never displace a governed built-in of the same name.
        merger.addAll(List.of(httpCallToolsProvider, mcpToolsProvider, a2aToolsProvider()), ctx);

        var assembled = merger.build();
        // The mandatory, argument-aware approval rules the providers attached to their
        // tools this turn. Carried on the setup through the LAZY completion and the
        // reply tool alike, so the live loop and the resume classify with the same
        // rules.
        var mandatoryRules = merger.mandatoryApprovalRules();
        Set<String> ceiling = TurnToolCeiling.current();
        if (externalLazy) {
            return withAnswerTool(withinToolCeiling(
                    LazyToolCatalog.complete(assembled, phaseOneNames, lazyBuiltins, task).withMandatoryApprovalRules(mandatoryRules), ceiling),
                    task);
        }
        var setup = new ToolSetup(new ArrayList<>(assembled.specs()), new HashMap<>(assembled.executors()),
                new HashMap<>(assembled.toolSources()), builtInSpecs, assembled.toolCanonicalNames(),
                assembled.toolEndpoints(), assembled.toolRequestResolvers(), null, mandatoryRules);
        return withAnswerTool(withinToolCeiling(setup, ceiling), task);
    }

    /**
     * The setup under an email sender role's tool ceiling (email plan v3 §9): the
     * model is offered only the tools the ceiling permits, so it never plans around
     * a tool that would be refused. {@code ToolExecutionService} still refuses at
     * run time; this only hides. LAZY loading is switched off under a ceiling: the
     * {@code discover_tools} meta-tool is dropped and the permitted tools are
     * offered directly (a role's list is short), so the meta-tool needs no
     * exemption from the ceiling and cannot advertise hidden tools.
     */
    static ToolSetup withinToolCeiling(ToolSetup setup, Set<String> ceiling) {
        if (ceiling == null || setup == null) {
            return setup;
        }
        List<ToolSpecification> specs = new ArrayList<>();
        for (ToolSpecification spec : setup.toolSpecs()) {
            if (!DiscoverToolsTool.NAME.equals(spec.name()) && TurnToolCeiling.permits(ceiling, spec.name())) {
                specs.add(spec);
            }
        }
        Set<String> kept = new HashSet<>();
        specs.forEach(spec -> kept.add(spec.name()));
        Map<String, ToolExecutor> executors = copyOf(setup.toolExecutors());
        executors.keySet().retainAll(kept);
        Map<String, String> sources = copyOf(setup.toolSources());
        sources.keySet().retainAll(kept);
        Map<String, String> canonicalNames = copyOf(setup.toolCanonicalNames());
        canonicalNames.keySet().retainAll(kept);
        Map<String, String> endpoints = copyOf(setup.toolEndpoints());
        endpoints.keySet().retainAll(kept);
        Map<String, ToolRequestResolver> resolvers = copyOf(setup.toolRequestResolvers());
        resolvers.keySet().retainAll(kept);
        return new ToolSetup(specs, executors, sources, List.of(), canonicalNames, endpoints, resolvers, setup.answerTool(),
                setup.mandatoryApprovalRules());
    }

    /**
     * Adds the terminal reply tool of {@code answerMode: "tool"} to an assembled
     * setup — last, after every source, so no source can displace it. A tool that a
     * source contributed under the same name (one discovered only at runtime, e.g.
     * from an MCP server; save-time validation refuses every name it can see) is
     * dropped with a WARN: the reply tool's name ends the turn, so it may mean
     * nothing else. The reply tool gets no executor, so nothing can run it.
     */
    static ToolSetup withAnswerTool(ToolSetup setup, LlmConfiguration.Task task) {
        ToolSpecification answerTool = AnswerTool.specFor(task);
        if (answerTool == null) {
            return setup;
        }
        String name = answerTool.name();
        List<ToolSpecification> specs = new ArrayList<>();
        boolean collided = false;
        for (ToolSpecification spec : setup.toolSpecs()) {
            if (name.equals(spec.name())) {
                collided = true;
            } else {
                specs.add(spec);
            }
        }
        boolean onlyTool = specs.isEmpty();
        specs.add(answerTool);
        Map<String, ToolExecutor> executors = copyOf(setup.toolExecutors());
        Map<String, String> sources = copyOf(setup.toolSources());
        Map<String, String> canonicalNames = copyOf(setup.toolCanonicalNames());
        Map<String, String> endpoints = copyOf(setup.toolEndpoints());
        Map<String, ToolRequestResolver> resolvers = copyOf(setup.toolRequestResolvers());
        List<ToolSpecification> builtIns = setup.builtInSpecs() != null ? new ArrayList<>(setup.builtInSpecs()) : new ArrayList<>();
        if (collided) {
            LOGGER.warnf("LLM task '%s': a %s tool is named '%s', the name of the answerMode reply tool; that tool is not offered to "
                    + "the model. Rename it at its source or set answerToolName.", sanitize(String.valueOf(task.getId())),
                    sanitize(String.valueOf(sources.get(name))), sanitize(name));
            AnswerTool.count(AnswerTool.OUTCOME_COLLISION);
            builtIns.removeIf(spec -> name.equals(spec.name()));
        }
        executors.remove(name);
        sources.remove(name);
        canonicalNames.remove(name);
        endpoints.remove(name);
        resolvers.remove(name);
        if (onlyTool) {
            AnswerTool.noteOnlyTool(task);
        }
        return new ToolSetup(specs, executors, sources, builtIns, canonicalNames, endpoints, resolvers, answerTool,
                setup.mandatoryApprovalRules());
    }

    private static <V> Map<String, V> copyOf(Map<String, V> map) {
        return map != null ? new HashMap<>(map) : new HashMap<>();
    }

    /**
     * The {@code discover_tools} meta-tool as a contribution, advertising
     * {@code availableSpecs}.
     * <p>
     * Reflected here rather than inside a provider because it is not a tool source
     * at all — it is a view over what the other local sources contributed, and no
     * provider can see that from inside its own {@code contribute}.
     */
    private ToolContribution discoverToolsContribution(List<ToolSpecification> availableSpecs,
                                                       LlmConfiguration.Task task) {
        var discoverTool = new DiscoverToolsTool(availableSpecs, task.getMaxToolsInContext());
        LOGGER.debugf("LAZY tool loading: %d built-in tools + discover_tools meta-tool registered", availableSpecs.size());
        var reflected = ToolObjectReflector.reflect(List.of(discoverTool));
        return new ToolContribution(reflected.specs(), reflected.executors(), reflected.toolSources(), Map.of(),
                List.of(), reflected.toolCanonicalNames());
    }

    /**
     * A2A tool discovery, extracted to {@link A2AToolsProvider} (R2 step 2).
     * Constructed per call, and it must stay so: it remembers which of this turn's
     * tools take files, so its mandatory-approval rules answer for exactly the
     * tools it offered.
     */
    private A2AToolsProvider a2aToolsProvider() {
        return new A2AToolsProvider(a2aToolProviderManager, egressGate);
    }

    /** @see ToolLoopRunner#executeWithTools */
    private ExecutionResult executeWithTools(ChatModel chatModel, String systemMessage, List<ChatMessage> chatMessages, ToolSetup setup,
                                             LlmConfiguration.Task task, IConversationMemory memory,
                                             ToolApprovalsConfig effectiveToolApprovals, int llmTaskIndex, int transcriptMaxBytes,
                                             JsonResponseFormatPolicy jsonPolicy, ToolExchangeRecorder exchangeRecorder)
            throws LifecycleException {
        return toolLoopRunner.executeWithTools(chatModel, systemMessage, chatMessages, setup, task, memory,
                effectiveToolApprovals, llmTaskIndex, transcriptMaxBytes, jsonPolicy, exchangeRecorder);
    }

    /** @see ToolLoopRunner#conversationToolCost */
    @Override
    public double conversationToolCost(String conversationId) {
        return toolLoopRunner.conversationToolCost(conversationId);
    }

    // ─── In-turn tool-context budget (D6b) — extracted to ToolContextBudget (R2
    // step 3). These two stay as aliases because LegacyChatExecutor,
    // CascadingModelExecutor and LlmTask read them by this class name. ───

    static final List<String> TOKEN_USAGE_FIELDS = ToolContextBudget.TOKEN_USAGE_FIELDS;

    static Map<String, Object> tokenUsageMap(TokenUsage usage) {
        return ToolContextBudget.tokenUsageMap(usage);
    }

    /** @see ToolLoopRunner#resolveRateLimit */
    static int resolveRateLimit(Map<String, Integer> toolRateLimits, String dispatchName, String canonicalName,
                                int defaultRateLimit) {
        return ToolLoopRunner.resolveRateLimit(toolRateLimits, dispatchName, canonicalName, defaultRateLimit);
    }

    /** @see ToolLoopRunner#resolveOverride */
    static Double resolveOverride(Map<String, Double> toolPricing, String dispatchName, String canonicalName) {
        return ToolLoopRunner.resolveOverride(toolPricing, dispatchName, canonicalName);
    }

    // ─── Tool-approval gate helpers ───
    //
    // Bodies live in ToolApprovalGateSupport (R2 step 4). Only the delegators a
    // caller still uses remain: buildPendingBatch is called directly as an instance
    // method by the gate's characterization tests. The private, uncalled copies of
    // the other helpers — kept alive only by tests reflecting on this class — were
    // removed; those tests now exercise ToolApprovalGateSupport itself.

    /**
     * Backward-compatible overload: transcript cap defaults to
     * {@link #DEFAULT_TRANSCRIPT_MAX_BYTES}.
     */
    PendingToolCallBatch buildPendingBatch(List<ChatMessage> currentMessages, ToolApprovalGate.GateResult gateResult,
                                           LlmConfiguration.Task task, IConversationMemory memory, int iterationIndex,
                                           List<String> activatedToolNames, List<Map<String, Object>> trace,
                                           int pauseCountThisTurn, int llmTaskIndex,
                                           Map<String, String> toolSources, ToolApprovalsConfig effectiveToolApprovals) {
        return buildPendingBatch(currentMessages, gateResult, task, memory, iterationIndex, activatedToolNames, trace,
                pauseCountThisTurn, llmTaskIndex, toolSources, effectiveToolApprovals, DEFAULT_TRANSCRIPT_MAX_BYTES);
    }

    /**
     * Backward-compatible overload: no per-tool friction rules resolved (the batch
     * falls back to the {@code toolApprovals} scalars, exactly as before iteration
     * 1).
     */
    PendingToolCallBatch buildPendingBatch(List<ChatMessage> currentMessages, ToolApprovalGate.GateResult gateResult,
                                           LlmConfiguration.Task task, IConversationMemory memory, int iterationIndex,
                                           List<String> activatedToolNames, List<Map<String, Object>> trace,
                                           int pauseCountThisTurn, int llmTaskIndex,
                                           Map<String, String> toolSources, ToolApprovalsConfig effectiveToolApprovals,
                                           int transcriptMaxBytes) {
        return buildPendingBatch(currentMessages, gateResult, task, memory, iterationIndex, activatedToolNames, trace,
                pauseCountThisTurn, llmTaskIndex, toolSources, effectiveToolApprovals, transcriptMaxBytes, Map.of(), null, Map.of());
    }

    /** @see ToolApprovalGateSupport#buildPendingBatch */
    PendingToolCallBatch buildPendingBatch(List<ChatMessage> currentMessages, ToolApprovalGate.GateResult gateResult,
                                           LlmConfiguration.Task task, IConversationMemory memory, int iterationIndex,
                                           List<String> activatedToolNames, List<Map<String, Object>> trace,
                                           int pauseCountThisTurn, int llmTaskIndex,
                                           Map<String, String> toolSources, ToolApprovalsConfig effectiveToolApprovals,
                                           int transcriptMaxBytes,
                                           Map<String, ToolApprovalsConfig.ApprovalRule> ruleByCallId,
                                           ToolApprovalsConfig.ApprovalRule governingRule,
                                           Map<String, ToolRequestResolver> resolvers) {
        return gateSupport.buildPendingBatch(currentMessages, gateResult, task, memory, iterationIndex,
                activatedToolNames, trace, pauseCountThisTurn, llmTaskIndex, toolSources, effectiveToolApprovals,
                transcriptMaxBytes, ruleByCallId, governingRule, resolvers);
    }

    /** @see ToolLoopResumer#requestChangedSinceApproval */
    String requestChangedSinceApproval(PendingToolCallBatch.PendingToolCall c, String amendedArguments,
                                       Map<String, ToolRequestResolver> resolvers) {
        return toolLoopResumer.requestChangedSinceApproval(c, amendedArguments, resolvers);
    }

    /** @see ToolApprovalGateSupport#recordWriteApprovalDecision */
    void recordWriteApprovalDecision(HitlDecision.HitlVerdict verdict, String decidedBy) {
        gateSupport.recordWriteApprovalDecision(verdict, decidedBy);
    }

    /**
     * Collects enabled built-in tools based on task configuration, as tool
     * <em>objects</em>.
     * <p>
     * When {@link LlmConfiguration.ToolLoadingStrategy#LAZY} is set, ALL tools are
     * returned (so executors get registered), plus a {@link DiscoverToolsTool}
     * meta-tool. The {@code executeWithTools} method handles presenting only
     * {@code discover_tools} spec initially and activating matching specs after
     * discovery.
     * <p>
     * <b>No production caller since the R2 rewiring.</b> {@code buildToolSetup} now
     * assembles the same sources through {@link ToolSourceRegistry}, which works in
     * specs and executors rather than objects. This method survives because several
     * characterization tests call it directly, and it deliberately routes through
     * the very same provider instances so the two paths cannot drift: a change to
     * any provider's enablement rule shows up here too.
     * {@code AgentOrchestratorLocalToolAssemblyTest} pins that the two agree tool
     * for tool — without it, this method would be exactly the kind of dead
     * lookalike that keeps a test suite green while production diverges.
     */
    List<Object> collectEnabledTools(LlmConfiguration.Task task, IConversationMemory memory) {
        List<Object> tools = new ArrayList<>();

        if (task.getEnableBuiltInTools() == null || !task.getEnableBuiltInTools()) {
            // readAttachment is not governed by the built-in tools config at all —
            // it is part of attachment support, added here and in
            // collectAllBuiltInTools whenever the conversation actually has files.
            // See the note there for why neither the switch nor the whitelist gates
            // it. The document tools are part of the same support and come just
            // before it, as in buildToolSetup.
            addFileTools(tools, task, memory);
            return tools;
        }

        // Collect the full set of tools first (needed for both EAGER and LAZY)
        List<Object> allTools = collectAllBuiltInTools(task, memory);

        // LAZY strategy: return ALL tools + DiscoverToolsTool (so executors get
        // registered)
        // The executeWithTools method handles initially presenting only discover_tools
        if (task.getToolLoadingStrategy() == LlmConfiguration.ToolLoadingStrategy.LAZY) {
            // Build tool specs from all available tools for discovery
            List<ToolSpecification> allSpecs = new ArrayList<>();
            for (Object tool : allTools) {
                Class<?> toolClass = tool.getClass();
                if (toolClass.getName().contains("_ClientProxy") || toolClass.getName().contains("$$")) {
                    toolClass = toolClass.getSuperclass();
                }
                allSpecs.addAll(ToolSpecifications.toolSpecificationsFrom(toolClass));
            }
            int maxToolsInContext = task.getMaxToolsInContext();
            allTools.add(new DiscoverToolsTool(allSpecs, maxToolsInContext));
            LOGGER.debugf("LAZY tool loading: %d built-in tools + discover_tools meta-tool registered", allSpecs.size());
            return allTools;
        }

        // EAGER strategy (default): return all tools directly
        LOGGER.debugf("Enabled %d built-in tools for agent", allTools.size());
        return allTools;
    }

    /**
     * Collects all built-in tools without considering loading strategy.
     */
    private List<Object> collectAllBuiltInTools(LlmConfiguration.Task task, IConversationMemory memory) {
        List<Object> tools = new ArrayList<>();
        List<String> whitelist = task.getBuiltInToolsWhitelist();

        // The nine plain tool beans, in catalog order — one call now serves both the
        // whitelist and no-whitelist cases, because "no whitelist" has always meant
        // "every entry applies". Previously these nine were listed twice, once per
        // branch; see BuiltinToolsProvider for why that duplication was worth
        // removing.
        var assemblyContext = toolAssemblyContext(task, memory);
        tools.addAll(builtinToolsProvider.collect(assemblyContext));

        if (whitelist != null && !whitelist.isEmpty()) {
            if (whitelist.contains("usermemory"))
                addUserMemoryToolIfEnabled(tools, memory);
            if (whitelist.contains("conversationRecall"))
                addConversationRecallToolIfEnabled(tools, task, memory);
        } else {
            // Auto-add user memory tool if agent has it enabled
            addUserMemoryToolIfEnabled(tools, memory);
            // Auto-add conversation recall tool if rolling summary is active
            addConversationRecallToolIfEnabled(tools, task, memory);
        }

        // V7: outside the branch now, like the nine plain beans above. An omitted
        // whitelist means "all built-in tools" per docs/langchain.md, and this call
        // used to sit in the whitelist arm only — so an agent with
        // enableBuiltInTools=true, no whitelist and dynamicAgents.enabled=true got
        // none of the dynamic-agent tools. The provider itself decides what an
        // omitted whitelist may unlock (it requires a governing group policy before
        // honouring "all"); this method's job is only to stop skipping it.
        // Constructed per call since deploymentStore is field-injected (see that
        // class's Javadoc).
        dynamicAgentToolsProvider().addDynamicAgentTools(tools, whitelist, memory, null, null, task.getDocuments());

        // Outside the whitelist branch on purpose: readAttachment is part of
        // attachment support, not a capability the built-in tools config governs.
        //
        // It only ever appears when the conversation actually has files, and it
        // reads a blob already stored under that conversation and authorized by
        // ownership or an explicit grant — no outbound call, no cost. That is
        // nothing like the web search / scraping / HTTP tools enableBuiltInTools
        // exists to gate.
        //
        // Two things make gating it actively wrong rather than merely strict.
        // AttachmentForwarder inlines a document on the turn it arrives with no
        // whitelist check at all, so excluding this tool never stopped the model
        // seeing the file — it only stopped it seeing the file on any LATER turn.
        // And the Manager could not even offer "readattachment" as a choice until
        // 6.2.0, so every whitelist written before then omits it by construction;
        // honouring that omission would leave attachment recall broken for every
        // existing whitelisted agent.
        //
        // The document tools (documents.structure) are part of the same support and
        // come just before it, as in buildToolSetup, and so do the library tools.
        addFileTools(tools, task, memory);

        return tools;
    }

    /**
     * What an approved tool call of this conversation must not write to: the acting
     * agent, its workflows and their extension resources, resolved from the stores
     * now (L13). See {@link ActingAgentResources}.
     */
    SelfUngatingGuard.Protection protectionFor(IConversationMemory memory) {
        return ActingAgentResources.resolve(agentStore, workflowStore, resourceClientLibrary, memory.getAgentId(), memory.getAgentVersion());
    }

    /**
     * The turn's {@link ToolAssemblyContext}, built once and shared by every
     * provider so they all read one consistent snapshot.
     * <p>
     * {@code dynamicAgentConfig} in particular is resolved here rather than inside
     * each provider: it can come from a group-injected context variable, and two
     * providers resolving it independently could disagree if the step data changed
     * between reads.
     */
    ToolAssemblyContext toolAssemblyContext(LlmConfiguration.Task task, IConversationMemory memory) {
        return new ToolAssemblyContext(memory, task, task.getBuiltInToolsWhitelist(),
                DynamicAgentToolsProvider.resolveDynamicAgentConfig(memory),
                memory.getUserId(), memory.getAgentId(), groupConversationIdOf(memory));
    }

    /**
     * The {@code groupConversationId} context variable, or null outside a group
     * discussion. Read defensively — this runs on every turn, group or not, and a
     * malformed context value must not cost the agent its entire tool set.
     */
    static String groupConversationIdOf(IConversationMemory memory) {
        try {
            var currentStep = memory.getCurrentStep();
            if (currentStep == null) {
                return null;
            }
            var data = currentStep.getData("context:groupConversationId");
            if (data != null && data.getResult() instanceof Context ctx && ctx.getValue() != null) {
                return String.valueOf(ctx.getValue());
            }
        } catch (Exception e) {
            LOGGER.debugf("groupConversationId context lookup failed: %s", e.getMessage());
        }
        return null;
    }

    /**
     * User-memory / conversation-recall / attachment tool construction, extracted
     * to {@link ContextualToolsProvider} (R2 step 2). Constructed per call —
     * {@link #attachmentStore} and {@link #attachmentTextExtractor} are
     * field-injected and still null when this class's constructor runs.
     */
    ContextualToolsProvider contextualToolsProvider() {
        return new ContextualToolsProvider(userMemoryStore, attachmentStore, attachmentTextExtractor, liveDiscussionRegistry, guardrailService)
                .withDocumentSettings(documentSettings).withProcessing(documentProcessing).withTeamEnvironment(teamLibraryEnvironment);
    }

    /** What {@link #sharedDiscussionNotice} adds to the system prompt. */
    static final String SHARED_DISCUSSION_NOTICE = "\n\n## Shared discussion\n"
            + "Other people take part in this discussion. The personal document library and the personal memories of the person who "
            + "started it are therefore not available to you here, and nothing said here is saved to them; files shared into the "
            + "discussion and memories shared with the group still are. If something personal is needed, say so plainly and suggest "
            + "that they share the file into the discussion or ask you in a private chat.";

    @Override
    public String sharedDiscussionNotice(LlmConfiguration.Task task, IConversationMemory memory) {
        if (task == null || memory == null || !TeamLibraryEnvironment.sharedAtStart(teamLibraryEnvironment, memory)) {
            return "";
        }
        boolean memories = memory.isMemoryToolsEnabled() && memory.getUserMemoryConfig() != null;
        boolean library = false;
        try {
            library = EffectiveDocumentsConfig.resolve(task.getDocuments(), documentSettings != null ? documentSettings : DocumentSettings.none())
                    .library().enabled();
        } catch (RuntimeException e) {
            // An unreadable documents block offers no library tools either.
        }
        return memories || library ? SHARED_DISCUSSION_NOTICE : "";
    }

    /**
     * {@code describeDocument} / {@code readDocumentUnit}. Constructed per call for
     * the same reason as {@link #contextualToolsProvider()}: its collaborators are
     * field-injected.
     */
    private DocumentToolsProvider documentToolsProvider() {
        return new DocumentToolsProvider(attachmentStore, documentStructureService, attachmentTextExtractor, documentSettings)
                .withProcessing(documentProcessing).withSearch(lexicalDocumentSearch)
                .withSemanticSearch(semanticDocumentSearch, documentIndexing).withSummaries(documentSummaryService);
    }

    /**
     * The library tools ({@code documents.library.enabled} and a verified user, or
     * a standing team's scheduled run). Constructed per call for the same reason as
     * {@link #documentToolsProvider()}.
     */
    private LibraryToolsProvider libraryToolsProvider() {
        return new LibraryToolsProvider(attachmentStore, documentLibraryService, documentSettings, teamLibraryEnvironment);
    }

    // Kept as declared delegators (not inlined) — each has two call sites in
    // collectAllBuiltInTools' whitelist/no-whitelist branches. Logic extracted to
    // ContextualToolsProvider (R2 step 2).

    private void addUserMemoryToolIfEnabled(List<Object> tools, IConversationMemory memory) {
        contextualToolsProvider().addUserMemoryToolIfEnabled(tools, memory);
    }

    private void addConversationRecallToolIfEnabled(List<Object> tools, LlmConfiguration.Task task, IConversationMemory memory) {
        contextualToolsProvider().addConversationRecallToolIfEnabled(tools, task, memory);
    }

    /** The document tools, the library tools and {@code readAttachment}. */
    private void addFileTools(List<Object> tools, LlmConfiguration.Task task, IConversationMemory memory) {
        List<Object> libraryTools = new ArrayList<>();
        libraryToolsProvider().addLibraryToolsIfEnabled(libraryTools, task, memory);
        boolean openableFiles = LibraryToolsProvider.opensDocuments(libraryTools);
        documentToolsProvider().withOpenableFiles(openableFiles).addDocumentToolsIfEnabled(tools, task, memory);
        tools.addAll(libraryTools);
        contextualToolsProvider().addReadAttachmentToolIfEnabled(tools, memory, task, openableFiles);
    }

    /**
     * Dynamic-agent tool construction, extracted to
     * {@link DynamicAgentToolsProvider} (R2 step 2). Constructed per call — not
     * once in the constructor like the http/mcp providers — because
     * {@link #deploymentStore} is field-injected and still null when this class's
     * constructor runs; see that class's Javadoc.
     */
    private DynamicAgentToolsProvider dynamicAgentToolsProvider() {
        var guard = resourceAccessGuard;
        var identityContext = callerIdentityContext;
        // Captured now, on the turn's thread where the caller is bound: the tools may
        // run on another executor. Admin-ness is only ever taken from the principal's
        // own identity — isAdminActingAs compares the user id too.
        CallerIdentity caller = identityContext != null ? identityContext.current() : null;
        var provider = new DynamicAgentToolsProvider(agentSetupService, capabilityRegistryService, conversationService,
                agentFactory, agentStore, deploymentStore, liveDiscussionRegistry, agentGroupStore,
                guard != null
                        ? (agentId, principal) -> guard.principalMayUse(agentId, principal,
                                caller != null && caller.isAdminActingAs(principal))
                        : null,
                new DynamicAgentToolsProvider.FileSharing(attachmentShareService, attachmentStore, documentSettings, maxAttachmentsPerTurn),
                guard != null ? guard::ownerOf : null)
                .withDescriptorStore(documentDescriptorStore)
                .withChangeContext(configChangeContext)
                .withAuthoringCheck(subAgentAuthoringCheck(llmProviderAuthorPolicy, identityContext))
                .withGroupLauncher(groupDiscussionLauncher(groupConversationService, identityContext))
                .withTeamEnvironment(teamLibraryEnvironment);
        provider.standaloneAgents = standaloneDynamicAgents;
        return provider;
    }

    /**
     * The launcher {@code delegate_to_group} starts its discussions with, or
     * {@code null} when no group service is available. The work it prepares runs on
     * the tool's worker thread carrying what the tool's own thread carries: the
     * caller's identity (none when somebody other than the conversation's owner
     * approved the call) and the turn's origin taint, as a nested group does
     * ({@code MemberTurnExecutor}). The discussion runs under its own cost ceiling.
     */
    static GroupDiscussionLauncher groupDiscussionLauncher(Instance<GroupConversationService> services,
                                                           CallerIdentityContext identityContext) {
        if (services == null || !services.isResolvable()) {
            return null;
        }
        GroupConversationService service = services.get();
        return new GroupDiscussionLauncher() {
            @Override
            public Callable<GroupConversation> prepare(String groupId, String question, String userId, int depth,
                                                       GroupDiscussionEventListener listener, List<Attachment> attachments,
                                                       String sourceConversationId, int shareDepth, int shareDepthMax) {
                String origin = TurnOrigin.current();
                Callable<GroupConversation> work = () -> TurnOrigin.callWith(origin, () -> service.discussDelegated(groupId, question, userId,
                        depth, listener, attachments, sourceConversationId, shareDepth, shareDepthMax));
                // Not the approver's identity when somebody else approved this call: the
                // discussion's member turns work on text the approver never saw.
                return identityContext != null ? identityContext.propagateToStartedDiscussion(work) : work;
            }

            @Override
            public Callable<GroupConversation> prepare(String groupId, String question, String userId, int depth,
                                                       GroupDiscussionEventListener listener, List<Attachment> attachments,
                                                       String sourceConversationId) {
                return prepare(groupId, question, userId, depth, listener, attachments, sourceConversationId, -1, -1);
            }

            @Override
            public int maxDepth() {
                return service.maxDepth();
            }
        };
    }

    /**
     * The author check {@code create_sub_agent} applies before setup, or
     * {@code null} without a policy. Asked when the tool runs, as the identity
     * whose token {@code LoopbackCallerAuthFilter} would forward to the LLM store
     * then — on a replayed approved call, the approver.
     */
    static CreateSubAgentTool.AuthoringCheck subAgentAuthoringCheck(LlmProviderAuthorPolicy policy, CallerIdentityContext identityContext) {
        if (policy == null) {
            return null;
        }
        return new CreateSubAgentTool.AuthoringCheck() {
            @Override
            public boolean refusesProvider(String provider) {
                return policy.refusesNewProvider(provider, forwardedCallerIsAdmin(identityContext));
            }

            @Override
            public boolean refusesContentLogging() {
                return policy.refusesNewContentLogging(forwardedCallerIsAdmin(identityContext));
            }
        };
    }

    /**
     * Whether the credential a loopback write would carry now is an
     * administrator's: the bound caller's when it has a token, else the current
     * request's, as {@code LoopbackCallerAuthFilter} picks it.
     */
    static boolean forwardedCallerIsAdmin(CallerIdentityContext identityContext) {
        if (identityContext == null) {
            return false;
        }
        try {
            CallerIdentity bound = identityContext.current();
            if (bound != null && bound.hasToken()) {
                return bound.admin();
            }
            CallerIdentity captured = identityContext.capture();
            return captured != null && captured.hasToken() && captured.admin();
        } catch (RuntimeException e) {
            return false;
        }
    }

    // Kept as declared delegators (not inlined) since tests reference them by
    // class name. Logic extracted to DynamicAgentToolsProvider (R2 step 2).

    static List<String> seedCreatedAgentIds(IConversationMemory memory) {
        return DynamicAgentToolsProvider.seedCreatedAgentIds(memory);
    }

    static int resolveDelegationDepth(IConversationMemory memory) {
        return DynamicAgentToolsProvider.resolveDelegationDepth(memory);
    }

    // --- Httpcall auto-discovery from workflow ---

    /**
     * Result of httpcall tool discovery.
     *
     * @param endpoints
     *            tool name to {@code method:path} (e.g.
     *            {@code post:/agentstore/agents}), so an approval pattern can
     *            address the endpoint a tool calls rather than its generated name.
     *            Names come from {@code operationId} or a slug, which drift; the
     *            method and path are what the agent designer actually wrote in the
     *            endpoint allow-list.
     * @param resolvers
     *            tool name → how to resolve what it would send, without sending it
     *            (request pinning). Only httpcall tools have one — a builtin, MCP
     *            or A2A tool is not an HTTP request this side of the boundary, so
     *            there is nothing to pin.
     */
    record HttpCallToolsResult(List<ToolSpecification> toolSpecs, Map<String, ToolExecutor> executors, Map<String, String> endpoints,
            Map<String, ToolRequestResolver> resolvers) {
    }

    // Kept as declared delegators (not inlined) since they're reflected/hard
    // class-referenced in tests. Logic extracted to HttpCallToolsProvider (R2
    // step 2); buildToolSetup's merge flow is unchanged, so this still returns
    // the legacy HttpCallToolsResult shape (adapted from the new ToolContribution).

    static String normalizeEndpointPath(String rawPath) {
        return HttpCallToolsProvider.normalizeEndpointPath(rawPath);
    }

    HttpCallToolsResult discoverHttpCallTools(IConversationMemory memory) {
        var contribution = httpCallToolsProvider.discover(memory);
        return new HttpCallToolsResult(contribution.specs(), contribution.executors(), contribution.toolEndpoints(),
                contribution.toolRequestResolvers());
    }

    // Kept as a declared delegator (not inlined). Logic extracted to
    // McpToolsProvider (R2 step 2); buildToolSetup's merge flow is unchanged, so
    // this still returns the legacy McpToolsResult shape.
    McpToolProviderManager.McpToolsResult discoverMcpCallTools(IConversationMemory memory) {
        return mcpToolsProvider.discover(memory);
    }

}
