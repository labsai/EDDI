/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.changes.ConfigChangeContext;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.agents.CapabilityRegistryService;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryTurn.GroupFacts;
import ai.labs.eddi.engine.internal.groups.CreatedAgentRecruitGuard;
import ai.labs.eddi.engine.internal.groups.DiscussionPeople;
import ai.labs.eddi.engine.internal.groups.LiveDiscussionRegistry;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DynamicAgentConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.attachments.AttachmentShareService;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.SharePolicy;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.ReadTime;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.memory.DiscussionAudience;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.security.ClientContextGuard;
import ai.labs.eddi.engine.setup.AgentSetupService;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.integrations.email.EmailConsults;
import ai.labs.eddi.integrations.email.EmailUserIdentity;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.tools.AttachmentShareBinding.AnswerReaders;
import ai.labs.eddi.modules.llm.tools.impl.FollowUpTools;
import ai.labs.eddi.modules.llm.tools.AttachmentShareBinding;
import ai.labs.eddi.modules.llm.tools.ConverseWithAgentAndFilesTool;
import ai.labs.eddi.modules.llm.tools.ConverseWithAgentTool;
import ai.labs.eddi.modules.llm.tools.CreateSubAgentTool;
import ai.labs.eddi.modules.llm.tools.DelegateToGroupAndFilesTool;
import ai.labs.eddi.modules.llm.tools.DelegateToGroupTool;
import ai.labs.eddi.modules.llm.tools.DelegationBudget;
import ai.labs.eddi.modules.llm.tools.FindAgentsByCapabilityTool;
import ai.labs.eddi.modules.llm.tools.GroupDiscussionLauncher;
import ai.labs.eddi.modules.llm.tools.RecruitAgentTool;
import ai.labs.eddi.modules.llm.tools.TeardownAgentTool;
import ai.labs.eddi.modules.llm.tools.FileHandOn;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import ai.labs.eddi.modules.llm.tools.spi.ToolAssemblyContext;
import ai.labs.eddi.modules.llm.tools.spi.ToolContribution;
import ai.labs.eddi.modules.llm.tools.spi.ToolSourceProvider;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Builds the dynamic-agent tools — create / converse / discover-by-capability /
 * recruit / teardown — with their shared per-conversation tracking lists and
 * the guardrails ({@code allowRecruitment}, delegation depth,
 * {@code maxCreatedAgentsPerDiscussion} seeding) that bound them (R2 step 2).
 * Extracted from the anonymous block inside
 * {@code AgentOrchestrator#collectAllBuiltInTools} as a pure move — no behavior
 * change.
 * <p>
 * Constructed fresh per call (see {@code AgentOrchestrator
 * .dynamicAgentToolsProvider()}), mirroring {@code GroupAttachmentBinder}'s and
 * {@code GroupLifecycleOps}' pattern from Wave R: {@code deploymentStore} is
 * {@code @Inject}-field-injected on {@code AgentOrchestrator} and not yet
 * populated when that class's own constructor runs, so this provider must read
 * its current value at call time rather than capture it once eagerly.
 * <p>
 * <b>V7 — RESOLVED.</b> These tools used to be added only when a
 * {@code builtInToolsWhitelist} was configured, so an agent with
 * {@code enableBuiltInTools=true}, no whitelist and {@code
 * dynamicAgents.enabled=true} got none of them — the no-whitelist branch of
 * {@code collectAllBuiltInTools} never called this provider, while
 * {@code docs/langchain.md} says that omitting the whitelist enables all
 * available built-in tools. {@code collectAllBuiltInTools} now calls this
 * provider unconditionally, and {@link #addDynamicAgentTools} honours an
 * omitted whitelist <em>only under a governing group policy</em> — see the
 * reasoning there for why a standalone conversation still requires the explicit
 * entry.
 */
class DynamicAgentToolsProvider implements ToolSourceProvider {

    private static final Logger LOGGER = Logger.getLogger(DynamicAgentToolsProvider.class);

    /**
     * Refusal of {@code create_sub_agent} in a standalone conversation's opening
     * turn, which has no conversation id yet.
     */
    static final String NO_CONVERSATION_ID_YET = "⚠️ A sub-agent cannot be created in the conversation's opening turn, "
            + "before the conversation is stored. Create it in a later turn.";

    /**
     * Converts a stored context map back into a typed {@link DynamicAgentConfig}.
     * Built from the shared {@link SerializationCustomizer} recipe rather than as a
     * bare {@link ObjectMapper}, and a static instance is thread-safe for
     * {@code convertValue}.
     * <p>
     * The recipe matters for one setting: {@code FAIL_ON_UNKNOWN_PROPERTIES=false}.
     * This map is a first-party config POJO that the engine wrote — but not
     * necessarily <em>this</em> engine, and not necessarily this version of it. A
     * group conversation's context map outlives the release that created it, so
     * during a rolling upgrade, a rollback, or after any field is dropped from
     * {@code DynamicAgentConfig} (which this project treats as a safe change — see
     * {@code SerializationCustomizer}, where the same flag is pinned false for
     * exactly this reason), a strict mapper would throw, the catch below would fire
     * and every in-flight discussion would silently lose agent creation,
     * recruitment and delegation for the turn. Failing closed is right for a policy
     * we genuinely cannot read; a retired key is not that.
     * <p>
     * The recipe's other half is deliberately undone. It sets a default property
     * inclusion of {@code NON_NULL}, and Jackson turns a bare {@code Include} into
     * both a value <em>and</em> a content inclusion — content inclusion applies to
     * map entries, and {@code convertValue} serializes the source map before it
     * reads the POJO back. A stored {@code "allowDelegation": null} would therefore
     * be dropped rather than applied, leaving the primitive at its POJO default of
     * {@code true}, where feeding the null through yields {@code false}. On the one
     * path whose whole invariant is "never let a conversion failure widen the
     * policy", silently widening a stored {@code null} is that same mistake wearing
     * a different hat — so inclusion goes back to {@code ALWAYS} and nothing is
     * filtered on the way in.
     */
    private static final ObjectMapper MAPPER = SerializationCustomizer.configureObjectMapper(new ObjectMapper(), false)
            .setDefaultPropertyInclusion(JsonInclude.Include.ALWAYS);

    /** Well-known data keys for dynamic agent lifecycle tracking. */
    static final String KEY_DYNAMIC_CREATED_AGENT_IDS = MemoryKeys.DYNAMIC_CREATED_AGENT_IDS;
    static final String KEY_DYNAMIC_RETAINED_AGENT_IDS = MemoryKeys.DYNAMIC_RETAINED_AGENT_IDS;
    /**
     * Agents torn down during this conversation. Subtracted by
     * {@link #seedCreatedAgentIds} so a teardown frees a
     * {@code maxCreatedAgentsPerDiscussion} slot, and read by
     * {@code GroupLifecycleOps#propagateDynamicAgentTracking} so the group stops
     * tracking them too.
     */
    static final String KEY_DYNAMIC_TORN_DOWN_AGENT_IDS = MemoryKeys.DYNAMIC_TORN_DOWN_AGENT_IDS;

    /**
     * Step-data key prefix of an LLM task's delegation count this turn
     * ({@code maxDelegationsPerTask}); the task id follows. A task without an id
     * counts under {@code default}, as {@code LlmTask} names it elsewhere.
     */
    static final String KEY_DELEGATIONS_PREFIX = "tools:delegations:";

    /**
     * Step-data key of the conversation's file shares this turn
     * ({@code documents.sharing.maxSharesPerTurn}). One key for the whole turn, not
     * one per task: the limit counts every share made in the turn, whichever LLM
     * task makes it.
     */
    static final String KEY_SHARES = "documents:shares";

    /** The dispatch name of {@code delegateToGroup}. */
    static final String DELEGATE_TO_GROUP_TOOL = "delegateToGroup";

    /** The whitelist slug of {@code delegateToGroup}. */
    static final String DELEGATE_TO_GROUP_SLUG = "delegate_to_group";

    /**
     * Starts the group discussions of {@code delegate_to_group}; {@code null}
     * (hand- built tests) means the tool is never assembled.
     */
    private GroupDiscussionLauncher groupLauncher;

    /**
     * Reads who takes part in the discussion a turn answers into; {@code null}
     * (none wired) makes every such turn count as read by other people.
     */
    private TeamLibraryEnvironment teamEnvironment;

    DynamicAgentToolsProvider withTeamEnvironment(TeamLibraryEnvironment teamEnvironment) {
        this.teamEnvironment = teamEnvironment;
        return this;
    }

    /**
     * The discussion {@code memory}'s turn answers into and those it was started
     * from; just the former without an environment to read the chain through.
     */
    private Set<String> discussionChain(IConversationMemory memory) {
        String discussionId = DiscussionAudience.idOf(memory);
        if (discussionId == null) {
            return Set.of();
        }
        return teamEnvironment != null ? teamEnvironment.discussionChain(discussionId) : Set.of(discussionId);
    }

    DynamicAgentToolsProvider withGroupLauncher(GroupDiscussionLauncher groupLauncher) {
        this.groupLauncher = groupLauncher;
        return this;
    }

    /**
     * What handing files on through {@code converseWithAgent} needs. Absent (or
     * with a {@code null} service or store) means no file sharing at all: the
     * three-argument tool, as before.
     *
     * @param service
     *            the share rule
     * @param store
     *            the attachment store
     * @param settings
     *            the operator defaults and bounds for the {@code documents} block;
     *            {@code null} means none
     * @param maxAttachmentsPerTurn
     *            {@code eddi.attachments.max-per-turn}; a value below 1 means no
     *            cap, as it does for the turn itself (the share is then bounded by
     *            {@code maxFilesPerShare} alone)
     */
    record FileSharing(AttachmentShareService service, IAttachmentStore store, DocumentSettings settings, int maxAttachmentsPerTurn) {
    }

    private final AgentSetupService agentSetupService;
    private final CapabilityRegistryService capabilityRegistryService;
    private final IConversationService conversationService;
    private final IAgentFactory agentFactory;
    private final IAgentStore agentStore;
    private final IDeploymentStore deploymentStore;
    private final LiveDiscussionRegistry liveDiscussionRegistry;
    private final IAgentGroupStore agentGroupStore;
    /**
     * M-A1: {@code (agentId, principal) -> may that principal use that agent}.
     * Handed to {@link RecruitAgentTool}; {@code null} means no check (direct
     * construction in tests — CDI always supplies one).
     */
    private final BiPredicate<String, String> useCheck;

    /**
     * The per-user cap on standalone sub-agents. Set by {@code AgentOrchestrator};
     * {@code null} (direct construction) applies no cap.
     */
    StandaloneDynamicAgents standaloneAgents;

    /** File sharing through delegation, or {@code null} for none. */
    private final FileSharing fileSharing;

    /**
     * For the teardown tool's permanent delete; {@code null} in hand-built tests.
     */
    private IDocumentDescriptorStore descriptorStore;

    DynamicAgentToolsProvider withDescriptorStore(IDocumentDescriptorStore descriptorStore) {
        this.descriptorStore = descriptorStore;
        return this;
    }

    /**
     * Attributes a sub-agent's configuration writes; {@code null} in hand-built
     * tests.
     */
    private ConfigChangeContext changeContext;

    DynamicAgentToolsProvider withChangeContext(ConfigChangeContext changeContext) {
        this.changeContext = changeContext;
        return this;
    }

    /** See the constructor; may be {@code null}. */
    private final Function<String, String> resourceOwner;

    /**
     * Handed to {@code create_sub_agent}, which refuses what the LLM store would;
     * {@code null} in hand-built tests.
     */
    private CreateSubAgentTool.AuthoringCheck authoringCheck;

    DynamicAgentToolsProvider withAuthoringCheck(CreateSubAgentTool.AuthoringCheck authoringCheck) {
        this.authoringCheck = authoringCheck;
        return this;
    }

    DynamicAgentToolsProvider(AgentSetupService agentSetupService, CapabilityRegistryService capabilityRegistryService,
            IConversationService conversationService, IAgentFactory agentFactory, IAgentStore agentStore,
            IDeploymentStore deploymentStore, LiveDiscussionRegistry liveDiscussionRegistry,
            IAgentGroupStore agentGroupStore) {
        this(agentSetupService, capabilityRegistryService, conversationService, agentFactory, agentStore, deploymentStore,
                liveDiscussionRegistry, agentGroupStore, null);
    }

    DynamicAgentToolsProvider(AgentSetupService agentSetupService, CapabilityRegistryService capabilityRegistryService,
            IConversationService conversationService, IAgentFactory agentFactory, IAgentStore agentStore,
            IDeploymentStore deploymentStore, LiveDiscussionRegistry liveDiscussionRegistry,
            IAgentGroupStore agentGroupStore, BiPredicate<String, String> useCheck) {
        this(agentSetupService, capabilityRegistryService, conversationService, agentFactory, agentStore, deploymentStore,
                liveDiscussionRegistry, agentGroupStore, useCheck, null);
    }

    DynamicAgentToolsProvider(AgentSetupService agentSetupService, CapabilityRegistryService capabilityRegistryService,
            IConversationService conversationService, IAgentFactory agentFactory, IAgentStore agentStore,
            IDeploymentStore deploymentStore, LiveDiscussionRegistry liveDiscussionRegistry,
            IAgentGroupStore agentGroupStore, BiPredicate<String, String> useCheck, FileSharing fileSharing) {
        this(agentSetupService, capabilityRegistryService, conversationService, agentFactory, agentStore, deploymentStore,
                liveDiscussionRegistry, agentGroupStore, useCheck, fileSharing, null);
    }

    /**
     * @param fileSharing
     *            file sharing through delegation, or {@code null} for none
     * @param resourceOwner
     *            {@code resourceId -> owner principal or null}: whose USE rights an
     *            email turn's delegation is checked against (the email
     *            integration's owner). {@code null} leaves the email identity
     *            itself as the principal, which owns nothing.
     */
    DynamicAgentToolsProvider(AgentSetupService agentSetupService, CapabilityRegistryService capabilityRegistryService,
            IConversationService conversationService, IAgentFactory agentFactory, IAgentStore agentStore,
            IDeploymentStore deploymentStore, LiveDiscussionRegistry liveDiscussionRegistry,
            IAgentGroupStore agentGroupStore, BiPredicate<String, String> useCheck, FileSharing fileSharing,
            Function<String, String> resourceOwner) {
        this.fileSharing = fileSharing;
        this.resourceOwner = resourceOwner;
        this.useCheck = useCheck;
        this.agentSetupService = agentSetupService;
        this.capabilityRegistryService = capabilityRegistryService;
        this.conversationService = conversationService;
        this.agentFactory = agentFactory;
        this.agentStore = agentStore;
        this.deploymentStore = deploymentStore;
        this.liveDiscussionRegistry = liveDiscussionRegistry;
        this.agentGroupStore = agentGroupStore;
    }

    /**
     * The agent ids on a running discussion's CONFIGURED roster, for
     * {@link RecruitAgentTool}'s duplicate check.
     * <p>
     * Read from the group config, the same way {@code ArtifactToolsProvider}
     * resolves its artifact policy — the {@link GroupConversation} itself does not
     * carry the roster.
     * <p>
     * {@link Optional#empty()} means <b>unavailable</b>, which is not the same as a
     * group that genuinely has no members, and the caller must not conflate the
     * two: the duplicate check is the entire reason the tool receives this set, so
     * handing it an empty set on a store failure would silently restore exactly the
     * defect it exists to prevent. An unavailable roster withholds
     * {@code recruit_agent} for that turn instead — gate by absence, the same
     * fail-closed discipline the artifact and group-task providers use.
     */
    private Optional<Set<String>> configuredMemberIds(GroupConversation gc) {
        if (agentGroupStore == null || gc == null || gc.getGroupId() == null) {
            return Optional.empty();
        }
        try {
            var resourceId = agentGroupStore.getCurrentResourceId(gc.getGroupId());
            if (resourceId == null) {
                return Optional.empty();
            }
            var groupConfiguration = agentGroupStore.read(gc.getGroupId(), resourceId.getVersion());
            if (groupConfiguration == null) {
                return Optional.empty();
            }
            if (groupConfiguration.getMembers() == null) {
                // Read successfully, and it has no roster. Distinct from unavailable.
                return Optional.of(Set.of());
            }
            return Optional.of(groupConfiguration.getMembers().stream()
                    .map(GroupMember::agentId)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet()));
        } catch (Exception e) {
            LOGGER.warnf("[DYNAMIC] Could not read the configured roster of group '%s' — withholding recruit_agent for this turn: %s",
                    sanitize(gc.getGroupId()), e.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public String source() {
        return "dynamic";
    }

    /**
     * Gated on {@code enableBuiltInTools} as well as the whitelist, mirroring the
     * live path: {@code collectEnabledTools} returns before ever reaching
     * {@code collectAllBuiltInTools} when built-ins are off (null counts as off,
     * and null is the default), so these tools are unreachable in that case today.
     * <p>
     * The whitelist gate alone is NOT sufficient here. A config with
     * {@code enableBuiltInTools: false} and a stale {@code builtInToolsWhitelist}
     * still naming {@code "create_sub_agent"} currently gets nothing; without this
     * check it would get sub-agent creation, delegation and teardown — tools that
     * deploy real agents to production. That is the highest-blast-radius gate in
     * this class, so it is checked here rather than left to the caller.
     */
    @Override
    public ToolContribution contribute(ToolAssemblyContext ctx) {
        Boolean enableBuiltInTools = ctx.task().getEnableBuiltInTools();
        if (enableBuiltInTools == null || !enableBuiltInTools) {
            return ToolContribution.empty();
        }
        List<Object> tools = new ArrayList<>();
        // The execution timeout ToolExecutionService will hold delegateToGroup to: the
        // tool's own wait must end inside it, or its "still running" answer is lost.
        int toolTimeoutMs = ToolLoopRunner.resolveToolTimeoutMs(ctx.task().getToolTimeoutsMs(), DELEGATE_TO_GROUP_TOOL,
                DELEGATE_TO_GROUP_SLUG, ToolLoopRunner.defaultToolTimeoutMs(ctx.task()));
        addDynamicAgentTools(tools, ctx.builtInToolsWhitelist(), ctx.memory(), ctx.groupConversationId(), ctx.task().getId(),
                ctx.task().getDocuments(), ctx.task().getMaxContextTokens(), toolTimeoutMs);
        if (tools.isEmpty()) {
            return ToolContribution.empty();
        }
        var reflected = ToolObjectReflector.reflect(tools);
        return new ToolContribution(reflected.specs(), reflected.executors(), reflected.toolSources(), Map.of(),
                List.of(), reflected.toolCanonicalNames());
    }

    /**
     * Adds every whitelisted dynamic-agent tool to {@code tools}, wiring them to
     * one shared pair of tracking collections and persisting those collections into
     * step data so {@code GroupConversationService} can propagate them for
     * lifecycle cleanup.
     * <p>
     * Extracted verbatim from {@code collectAllBuiltInTools}; the whitelist is
     * passed in rather than re-read from the task so the caller keeps ownership of
     * the null/empty normalization.
     */
    void addDynamicAgentTools(List<Object> tools, List<String> whitelist, IConversationMemory memory) {
        addDynamicAgentTools(tools, whitelist, memory, null);
    }

    void addDynamicAgentTools(List<Object> tools, List<String> whitelist, IConversationMemory memory, String groupConversationId) {
        addDynamicAgentTools(tools, whitelist, memory, groupConversationId, null);
    }

    /**
     * @param taskId
     *            the id of the LLM task the tools serve; its delegations this turn
     *            are counted under it, so {@code maxDelegationsPerTask} holds
     *            across every assembly of the task's tools in the turn
     */
    void addDynamicAgentTools(List<Object> tools, List<String> whitelist, IConversationMemory memory, String groupConversationId,
                              String taskId) {
        addDynamicAgentTools(tools, whitelist, memory, groupConversationId, taskId, null);
    }

    /**
     * @param documents
     *            the LLM task's {@code documents} block (may be {@code null}); its
     *            {@code sharing.*} keys decide whether {@code converseWithAgent}
     *            can hand files on
     */
    void addDynamicAgentTools(List<Object> tools, List<String> whitelist, IConversationMemory memory, String groupConversationId,
                              String taskId, DocumentsConfig documents) {
        addDynamicAgentTools(tools, whitelist, memory, groupConversationId, taskId, documents, null);
    }

    /**
     * As above, for a task whose {@code maxContextTokens} is
     * {@code maxContextTokens}: a chapter named by its unit id is resolved under
     * the task's split clamped to it, the split its document tools show.
     */
    void addDynamicAgentTools(List<Object> tools, List<String> whitelist, IConversationMemory memory, String groupConversationId,
                              String taskId, DocumentsConfig documents, Integer maxContextTokens) {
        addDynamicAgentTools(tools, whitelist, memory, groupConversationId, taskId, documents, maxContextTokens,
                ToolLoopRunner.DEFAULT_TOOL_TIMEOUT_MS);
    }

    /**
     * As above, with the execution timeout {@code ToolExecutionService} applies to
     * {@code delegateToGroup} ({@code toolTimeoutMs}; non-positive means none): the
     * tool's own wait for the discussion is cut to end inside it.
     */
    void addDynamicAgentTools(List<Object> tools, List<String> whitelist, IConversationMemory memory, String groupConversationId,
                              String taskId, DocumentsConfig documents, Integer maxContextTokens, int toolTimeoutMs) {
        // V7. An omitted whitelist means "all built-in tools" everywhere else —
        // docs/langchain.md says so ("Omitting builtInToolsWhitelist enables all
        // available built-in tools") and BuiltinToolsProvider implements exactly
        // that for the nine plain beans.
        // This method alone returned early, so an agent with enableBuiltInTools=true,
        // no whitelist and dynamicAgents.enabled=true silently got none of them.
        //
        // The omitted case is honoured ONLY when a group policy governs this turn.
        // dynamicAgents is a field on AgentGroupConfiguration, so a standalone
        // conversation has no configuration surface on which an operator could have
        // said "no" to sub-agent creation — resolveDynamicAgentConfig invents a
        // fully-permissive default for it. Handing unconfigurable, production-
        // deploying capabilities to an agent because it omitted a list would be a
        // worse defect than the asymmetry it fixes. Under a group policy the
        // operator HAS an explicit surface (enabled / allowCreation /
        // allowRecruitment / allowDelegation), which is what makes "all" safe to
        // mean all.
        boolean whitelistOmitted = whitelist == null || whitelist.isEmpty();
        if (whitelistOmitted && !hasGroupPolicy(memory)) {
            return;
        }
        // Finding F17: this list used to start EMPTY on every buildToolList call,
        // i.e. once per LLM task execution — so maxCreatedAgentsPerDiscussion was
        // enforced per TURN, and a 5-member x 3-phase discussion with the default
        // cap of 5 could deploy up to 75 agents to production. Seed it with the
        // agents already created in this conversation so the cap actually bounds
        // the discussion.
        List<String> sharedCreatedIds = new CopyOnWriteArrayList<>(seedCreatedAgentIds(memory));
        // Seeded like sharedCreatedIds so a teardown recorded on an earlier turn is
        // still known on this one — otherwise a torn-down id would be subtracted from
        // the seed once and then re-appear the turn after.
        Set<String> sharedTornDownIds = ConcurrentHashMap.newKeySet();
        sharedTornDownIds.addAll(collectFromAllSteps(memory, KEY_DYNAMIC_TORN_DOWN_AGENT_IDS));
        // M-T2: this set used to start empty every turn, so retain=true lasted one
        // turn — on the next, teardown_agent no longer saw the flag and deleted an
        // agent the model had explicitly asked to keep.
        Set<String> sharedRetainedIds = ConcurrentHashMap.newKeySet();
        sharedRetainedIds.addAll(seedRetainedAgentIds(memory, sharedCreatedIds));
        String parentAgentId = memory.getAgentId();
        String callerConversationId = memory.getConversationId();
        String userId = memory.getUserId();
        DynamicAgentConfig dynamicConfig = resolveDynamicAgentConfig(memory);
        // The caller's cost ceilings reach the conversations it delegates to, and
        // their spend is charged back onto this one.
        DelegationBudget delegationBudget = new MemoryDelegationBudget(memory,
                dynamicConfig != null ? dynamicConfig.getDelegationBudgetShare() : DynamicAgentConfig.DEFAULT_DELEGATION_BUDGET_SHARE);

        boolean anyDynamicToolAdded = false;
        // Email v2 plan §10.3: a turn a mail started may reach only the agents the
        // inbound processor allowed (converse_with_agent's scope below). Creating,
        // discovering or recruiting agents would run as the sender's own identity,
        // with their memory and no such bound, so those tools are not assembled.
        boolean fromEmail = EmailUserIdentity.originatesFromEmail(userId);
        if (fromEmail && (allows(whitelist, whitelistOmitted, "create_sub_agent") || allows(whitelist, whitelistOmitted, "find_agents_by_capability")
                || allows(whitelist, whitelistOmitted, "recruit_agent"))) {
            LOGGER.debugf("[DYNAMIC] create_sub_agent, find_agents_by_capability and recruit_agent withheld from an email turn of agent='%s'",
                    sanitize(parentAgentId));
        }
        if (!fromEmail && allows(whitelist, whitelistOmitted, "create_sub_agent") && agentSetupService != null && conversationService != null) {
            // Outside a discussion nothing else bounds how many agents one user keeps
            // deployed across conversations, so the per-user cap applies there; a
            // discussion's agents are bounded and cleaned up by the group engine.
            StandaloneDynamicAgents standalone = standaloneAgents;
            boolean standaloneConversation = groupConversationId == null && standalone != null;
            // An ended conversation creates no sub-agent; one it created while the end
            // ran is torn down at once.
            Supplier<String> creationGate = standaloneConversation
                    ? () -> {
                        if (callerConversationId == null) {
                            // The opening (CONVERSATION_START) turn runs before the store
                            // assigns the conversation its id. An agent created now would
                            // carry an origin naming no conversation, which no end, delete
                            // or sweep could match — it would stay deployed for good.
                            return NO_CONVERSATION_ID_YET;
                        }
                        String ended = standalone.endedRefusal(callerConversationId);
                        // Check and reservation in one step, so concurrent creations of the
                        // same user cannot all pass the last free slot.
                        return ended != null ? ended : standalone.reserveCreation(userId);
                    }
                    : null;
            Runnable releaseGate = standaloneConversation ? () -> standalone.releaseCreation(userId) : null;
            Function<String, CreateSubAgentTool.AfterCreate> afterCreate = standaloneConversation
                    ? agentId -> switch (standalone.afterSetup(callerConversationId, agentId)) {
                        case OPEN -> CreateSubAgentTool.AfterCreate.USE;
                        case TORN_DOWN -> CreateSubAgentTool.AfterCreate.TORN_DOWN;
                        case LEFT_DEPLOYED -> {
                            // Ended, but the teardown was skipped: tracked in this turn's
                            // created list, so the cleanup when this turn settles
                            // (ConversationStepRunner.tearDownSubAgentsIfEnded) tries again.
                            // Still deployed, and the tool says so.
                            sharedCreatedIds.add(agentId);
                            yield CreateSubAgentTool.AfterCreate.LEFT_FOR_CLEANUP;
                        }
                        case UNCONFIRMED -> {
                            // The conversation's state could not be read: not used, not
                            // deleted. Tracked like any agent this turn created, so the end
                            // (or, for a turn that is not stored, its settlement, which
                            // counts a conversation that is gone as ended) tears it down.
                            sharedCreatedIds.add(agentId);
                            yield CreateSubAgentTool.AfterCreate.UNCONFIRMED;
                        }
                    }
                    : null;
            tools.add(new CreateSubAgentTool(agentSetupService,
                    conversationService, parentAgentId, userId, dynamicConfig,
                    sharedCreatedIds, sharedRetainedIds, callerConversationId, groupConversationId, delegationBudget, creationGate,
                    afterCreate, releaseGate,
                    groupConversationId != null && liveDiscussionRegistry != null
                            ? liveDiscussionRegistry.getForMember(groupConversationId, callerConversationId).orElse(null)
                            : null)
                    .withChangeContext(changeContext)
                    .withAuthoringCheck(authoringCheck)
                    .withHandOverContext(handOverContext(memory))
                    .markPeerOrigin(() -> reachedByA2aPeer(memory, callerConversationId)));
            LOGGER.debugf("[DYNAMIC] CreateSubAgentTool enabled for agent='%s' (%d already created)",
                    sanitize(parentAgentId), sharedCreatedIds.size());
            anyDynamicToolAdded = true;
        }
        if (allows(whitelist, whitelistOmitted, "converse_with_agent") && conversationService != null) {
            // Findings F18/I4: the tool used to take only (service, userId) and
            // consult no guardrails at all — allowDelegation was never read and
            // nothing bounded delegation depth or target.
            int delegationDepth = resolveDelegationDepth(memory);
            // M-A1: a delegation talks to a model-chosen agent as this user, through the
            // engine-internal start and say, which run no USE gate — so the gate runs
            // here, for a new conversation and a continued one alike (the continued one
            // is only ownership-checked). An agent this conversation (or its
            // discussion) created is exempt: the engine built it for this user, and a
            // setup-created agent may carry no descriptor to check. "Created" is
            // proven by the agent's own dynamicOrigin, not by the tracked list
            // alone: that list is seeded from earlier steps, which a conversation
            // stored before the reserved-context fix may have filled from forged
            // client context. Same proof teardown_agent requires.
            BiPredicate<String, String> delegationUseCheck = useCheck == null
                    ? null
                    : (agentId, principal) -> (sharedCreatedIds.contains(agentId)
                            && createdHere(agentId, callerConversationId, groupConversationId))
                            || useCheck.test(agentId, principal);
            // Counted on the step: this method runs once per tool assembly, and a turn
            // assembles once per cascade step and again on a HITL resume.
            TurnCounter delegations = TurnCounter.onStep(memory, KEY_DELEGATIONS_PREFIX + (taskId != null ? taskId : "default"));
            ConverseWithAgentTool.CallerScope scope = emailScope(memory, userId);
            Integer ceiling = resolveDelegationCeiling(memory);
            if (scope != null) {
                // Email v2 plan §10.3: depth 1. The consulted agent consults nobody, and
                // the ceiling rides into its conversation as delegationDepthMax.
                ceiling = ceiling == null ? EMAIL_MAX_DELEGATION_DEPTH : Math.min(ceiling, EMAIL_MAX_DELEGATION_DEPTH);
            }
            // A consulted agent runs memory-less and sends no reply, so a mail turn hands
            // it
            // no files.
            AttachmentShareBinding shareBinding = scope != null ? null : shareBinding(memory, documents, maxContextTokens);
            var converse = new ConverseWithAgentTool(conversationService, userId, dynamicConfig, delegationDepth, delegationUseCheck,
                    ceiling, delegations, delegationBudget, shareBinding, scope)
                    .withHandOverContext(handOverContext(memory))
                    .continueOnlyHandedOverWhen(() -> TeamLibraryEnvironment.sharedNow(teamEnvironment, memory), () -> discussionChain(memory))
                    .markPeerOrigin(() -> reachedByA2aPeer(memory, callerConversationId));
            // Exactly one of the two classes (I8): the files argument exists only when
            // delegation may hand files on and memory shows a stored file to hand on.
            boolean withFiles = shareBinding != null && dynamicConfig.isEnabled() && dynamicConfig.isAllowDelegation() && hasStoredFile(memory);
            // Read by the tools that tell the model what it can do with a file.
            FileHandOn.mark(memory, taskId, withFiles);
            if (withFiles) {
                tools.add(new ConverseWithAgentAndFilesTool(converse));
                LOGGER.debugf("[DYNAMIC] ConverseWithAgentTool enabled with files for agent='%s' at delegation depth %d",
                        sanitize(parentAgentId), delegationDepth);
            } else {
                tools.add(converse);
                LOGGER.debugf("[DYNAMIC] ConverseWithAgentTool enabled for agent='%s' at delegation depth %d",
                        sanitize(parentAgentId), delegationDepth);
            }
        }
        addDelegateToGroupTool(tools, whitelist, whitelistOmitted, memory, taskId, documents, maxContextTokens, toolTimeoutMs,
                dynamicConfig);
        // Finding I4: allowRecruitment was documented as an enforced cap but was
        // never read. Capability lookup is the recruitment entry point, so it is
        // gated here.
        if (!fromEmail && allows(whitelist, whitelistOmitted, "find_agents_by_capability") && capabilityRegistryService != null) {
            if (dynamicConfig.isEnabled() && dynamicConfig.isAllowRecruitment()) {
                // The caller's USE rule filters discovery as it does the REST search;
                // without it the model learned every agent's id and metadata.
                Predicate<String> discoveryFilter = useCheck == null ? null : agentId -> useCheck.test(agentId, userId);
                tools.add(new FindAgentsByCapabilityTool(capabilityRegistryService, discoveryFilter));
                LOGGER.debugf("[DYNAMIC] FindAgentsByCapabilityTool enabled for agent='%s'", sanitize(parentAgentId));
            } else {
                LOGGER.debugf("[DYNAMIC] FindAgentsByCapabilityTool suppressed for agent='%s': allowRecruitment is off",
                        sanitize(parentAgentId));
            }
        }
        // I7: acting on that discovery. Same gate as the lookup above — finding an
        // agent and bringing it in are two halves of one capability, and allowing
        // one without the other is either a dead end or an ungated roster write.
        // Additionally requires a live group discussion: recruiting into a
        // standalone conversation has no roster to join.
        // getForMember, not get: groupConversationId is a caller-supplied context
        // variable, so existence is not authorization. Without the membership check
        // any principal who can start a conversation could name another discussion's
        // id and recruit into it.
        // No null-check: this method already dereferences memory unconditionally above
        // (getAgentId/getUserId/seedCreatedAgentIds), so a null would have thrown long
        // before here. A guard only on this line implied a nullability the rest of the
        // method does not honour, which reads as though one path were safe and the
        // others overlooked.
        if (!fromEmail && allows(whitelist, whitelistOmitted, "recruit_agent") && dynamicConfig.isEnabled() && dynamicConfig.isAllowRecruitment()
                && groupConversationId != null && liveDiscussionRegistry != null) {
            var liveDiscussion = liveDiscussionRegistry.getForMember(groupConversationId, callerConversationId);
            // The roster must be READ, not merely attempted: without it the tool
            // cannot tell a configured member from an outsider, which is the whole
            // point of the duplicate check.
            var roster = liveDiscussion.flatMap(this::configuredMemberIds);
            if (liveDiscussion.isPresent() && roster.isPresent()) {
                tools.add(new RecruitAgentTool(liveDiscussionRegistry, groupConversationId, parentAgentId,
                        dynamicConfig, deploymentStore, roster.get(), useCheck,
                        agentStore != null ? id -> CreatedAgentRecruitGuard.isDynamicAgent(agentStore, id) : null));
                LOGGER.debugf("[DYNAMIC] RecruitAgentTool enabled for agent='%s'", sanitize(parentAgentId));
                anyDynamicToolAdded = true;
            } else if (liveDiscussion.isPresent()) {
                LOGGER.warnf("[DYNAMIC] RecruitAgentTool suppressed for agent='%s': the group's configured roster could not be read",
                        sanitize(parentAgentId));
            }
        }
        // dynamicConfig.isEnabled(): TeardownAgentTool takes no DynamicAgentConfig and
        // performs no policy check of its own, so without this gate a group whose
        // policy is disabled — or unreadable, which resolves fail-closed — could still
        // undeploy and PERMANENTLY DELETE a tracked agent. Every other dynamic tool is
        // either gated here or refuses internally; this one was neither.
        if (allows(whitelist, whitelistOmitted, "teardown_agent") && dynamicConfig.isEnabled()
                && agentFactory != null && agentStore != null) {
            tools.add(new TeardownAgentTool(agentFactory, agentStore, deploymentStore, sharedCreatedIds, sharedRetainedIds,
                    sharedTornDownIds, callerConversationId, groupConversationId,
                    standaloneAgents != null ? standaloneAgents.leaseManager() : null,
                    standaloneAgents != null ? standaloneAgents.pendingDeletes() : null).withDescriptorStore(descriptorStore)
                    .withLiveDiscussion(groupConversationId != null && liveDiscussionRegistry != null
                            ? liveDiscussionRegistry.getForMember(groupConversationId, callerConversationId).orElse(null)
                            : null));
            LOGGER.debugf("[DYNAMIC] TeardownAgentTool enabled for agent='%s'", sanitize(parentAgentId));
            anyDynamicToolAdded = true;
        }

        // Store tracking lists in memory step data so GroupConversationService
        // can read them from the snapshot after each member turn and propagate
        // to GroupConversation for lifecycle cleanup (Copilot PR review fix).
        // The lists are stored by reference — after tool execution, they'll
        // contain all agent IDs accumulated during this turn.
        // getCurrentStep() is treated as nullable by seedCreatedAgentIds a few lines
        // up; assume the same here rather than half-guarding one of two reads of the
        // same value in the same method.
        var currentStep = memory.getCurrentStep();
        if (anyDynamicToolAdded && currentStep != null) {
            currentStep.storeData(new Data<>(KEY_DYNAMIC_CREATED_AGENT_IDS, sharedCreatedIds));
            currentStep.storeData(new Data<>(KEY_DYNAMIC_RETAINED_AGENT_IDS, sharedRetainedIds));
            currentStep.storeData(new Data<>(KEY_DYNAMIC_TORN_DOWN_AGENT_IDS, sharedTornDownIds));
        }
    }

    /** Delegation depth ceiling of a turn a mail started (email v2 plan §10.3). */
    static final int EMAIL_MAX_DELEGATION_DEPTH = 1;

    /**
     * The start context of each consulted agent: the approval gate of the target
     * the mail named, for its tool calls. The wait before the agent runs
     * ({@code preRun}) is always off: a target whose direct mail would wait is not
     * in {@code mail.consultRequested} at all ({@code EmailInboundProcessor}).
     * {@code policy} comes from the processor's record of the consultation; an
     * entry whose policy cannot be read gets the strictest gate (actions, nothing
     * read-only) rather than none.
     */
    static Map<String, Map<String, Context>> consultGateContexts(IConversationMemory memory, Set<String> only) {
        Map<String, Map<String, Context>> contexts = new HashMap<>();
        if (only == null || only.isEmpty()) {
            return contexts;
        }
        Map<String, Map<String, Object>> gates = EmailConsults.consultGates(memory);
        for (String agentId : only) {
            Map<String, Object> gate = gates.get(agentId);
            Object recorded = gate == null ? null : gate.get("policy");
            String policy = recorded instanceof String text && !text.isBlank() ? text : EmailApprovalGate.POLICY_ACTIONS;
            @SuppressWarnings("unchecked")
            List<String> readOnly = gate == null ? List.of() : (List<String>) gate.get("readOnlyTools");
            contexts.put(agentId, Map.of(EmailApprovalGate.CONTEXT_KEY,
                    EmailApprovalGate.contextValue(policy, readOnly, false, null, null)));
        }
        return contexts;
    }

    /**
     * How a turn a mail started delegates (email v2 plan §10.3), or {@code null}
     * for every other caller:
     * <ul>
     * <li>The delegate runs as an {@code email-consult:} identity, which has no
     * long-term memory — never as the sender, whose {@code global} entries every
     * agent would see.</li>
     * <li>For the processor's consultations the USE check asks about the email
     * integration's owner: the sender owns nothing in any workspace, the owner
     * chose the integration's agents. A group member's turn is checked as the email
     * identity itself.</li>
     * <li>Without a group policy the turn may reach only the agents the inbound
     * processor put into {@code mail.consultRequested} ({@code EmailConsults}); a
     * standalone agent's delegation guardrails have no admin surface to narrow
     * them. A group member's turn keeps its group's
     * {@code allowedDelegationTargets}.</li>
     * <li>No continuation by id: the delegate conversation belongs to another
     * identity.</li>
     * </ul>
     * A consulted agent's own turn ({@code email-consult:}) and an anonymous
     * sender's get an empty target set: they consult nobody.
     */
    ConverseWithAgentTool.CallerScope emailScope(IConversationMemory memory, String userId) {
        if (!EmailUserIdentity.originatesFromEmail(userId)) {
            return null;
        }
        String integrationId = EmailUserIdentity.integrationIdOf(userId).orElse(null);
        Set<String> only;
        if (EmailUserIdentity.isConsultIdentity(userId)
                || !(userId.startsWith(EmailUserIdentity.PREFIX) || userId.startsWith(EmailUserIdentity.THREAD_PREFIX))) {
            only = Set.of();
        } else if (hasGroupPolicy(memory)) {
            only = null;
        } else {
            only = EmailConsults.requestedAgentIds(memory);
        }
        // The owner's USE right stands in for the sender's only where the set of agents
        // is the processor's (the integration owner chose those targets). A group
        // member's set is its group's allowedDelegationTargets, which may be empty
        // (= any agent): lending the owner's rights there would let a mail reach every
        // agent the owner may use, so that turn is checked as the email identity, which
        // holds USE nowhere under workspace enforcement.
        String accessPrincipal = userId;
        if (only != null) {
            String owner = null;
            if (integrationId != null && resourceOwner != null) {
                try {
                    owner = resourceOwner.apply(integrationId);
                } catch (RuntimeException e) {
                    LOGGER.debugf("[DYNAMIC] Owner of email integration '%s' could not be read: %s", sanitize(integrationId), e.getMessage());
                }
            }
            // Unknown owner: the email identity itself — fail closed.
            if (owner != null && !owner.isBlank()) {
                accessPrincipal = owner;
            }
        }
        // Keyed to the sender's address, so an erasure request for the address reaches
        // the consulted conversations (EmailIdentityGdprParticipant); the id carries a
        // hash, never the address.
        String delegate = EmailUserIdentity.addressOf(userId).or(() -> EmailConsults.consultSender(memory))
                .map(address -> EmailUserIdentity.consult(integrationId, address))
                .orElseGet(() -> EmailUserIdentity.consult(integrationId));
        return new ConverseWithAgentTool.CallerScope(delegate, accessPrincipal, only, true, consultGateContexts(memory, only));
    }

    /**
     * {@code delegate_to_group} (WP-7.5), assembled only when every gate holds —
     * gate by absence (I8):
     * <ul>
     * <li>the whitelist allows {@value #DELEGATE_TO_GROUP_SLUG} and a launcher is
     * wired;</li>
     * <li>a group policy governs this turn, its {@code enabled} and
     * {@code allowDelegation} are on and its {@code allowedGroupTargets} names at
     * least one group. A standalone conversation gets the permissive default, whose
     * list is empty, so it never gets the tool: no configuration surface could have
     * allowed it;</li>
     * <li>the depth of the discussion this turn belongs to is known
     * ({@code context:groupDepth}) and one more level still fits
     * {@code eddi.groups.max-depth} — the tool is offered inside a member turn only
     * where a nested group could run.</li>
     * </ul>
     * The files variant needs, as for {@code converseWithAgent}, the effective
     * {@code documents.sharing.delegation} and a stored file in memory.
     */
    private void addDelegateToGroupTool(List<Object> tools, List<String> whitelist, boolean whitelistOmitted, IConversationMemory memory,
                                        String taskId, DocumentsConfig documents, Integer maxContextTokens, int toolTimeoutMs,
                                        DynamicAgentConfig dynamicConfig) {
        GroupDiscussionLauncher launcher = groupLauncher;
        if (!allows(whitelist, whitelistOmitted, DELEGATE_TO_GROUP_SLUG) || launcher == null || !hasGroupPolicy(memory)
                || !dynamicConfig.isEnabled() || !dynamicConfig.isAllowDelegation() || !hasGroupTargets(dynamicConfig)) {
            return;
        }
        Integer groupDepth = resolveGroupDepth(memory);
        if (groupDepth == null) {
            LOGGER.warnf("[DYNAMIC] delegate_to_group withheld for agent='%s': the turn's group depth is unknown",
                    sanitize(memory.getAgentId()));
            return;
        }
        if (groupDepth + 1 > launcher.maxDepth()) {
            LOGGER.debugf("[DYNAMIC] delegate_to_group withheld for agent='%s': group depth %d leaves no room under %d",
                    sanitize(memory.getAgentId()), groupDepth, launcher.maxDepth());
            return;
        }
        TurnCounter delegations = TurnCounter.onStep(memory, KEY_DELEGATIONS_PREFIX + (taskId != null ? taskId : "default"));
        AttachmentShareBinding shareBinding = shareBinding(memory, documents, maxContextTokens);
        // The discussion this turn answers into: a discussion delegated to from here is
        // read there too, so it is recorded as started from it.
        // ... and in the check-back chain this turn runs in, so its members' own
        // bookings count on from it.
        var tool = new DelegateToGroupTool(
                launcher.startedFrom(DiscussionAudience.idOf(memory)).inCheckBackChain(FollowUpTools.chainDepthOf(memory)), memory.getUserId(),
                memory.getConversationId(), dynamicConfig, groupDepth,
                resolveContextString(memory, "context:" + ClientContextGuard.KEY_GROUP_ID), useCheck, delegations, shareBinding,
                groupWaitMillis(dynamicConfig, toolTimeoutMs))
                .markPeerOrigin(() -> reachedByA2aPeer(memory, memory.getConversationId())).withPeople(this::peopleOf)
                .withAnswerReaders(() -> answerReaders(memory));
        if (shareBinding != null && hasStoredFile(memory)) {
            tools.add(new DelegateToGroupAndFilesTool(tool));
        } else {
            tools.add(tool);
        }
        LOGGER.debugf("[DYNAMIC] DelegateToGroupTool enabled for agent='%s' at group depth %d", sanitize(memory.getAgentId()),
                groupDepth);
    }

    /** The people of a group and its nested groups, as configured now. */
    private DiscussionPeople peopleOf(String groupId) {
        var groups = DiscussionPeople.lookup(agentGroupStore);
        return DiscussionPeople.of(groups.read(groupId), groupId, groups);
    }

    /**
     * Who reads this turn's answer besides the starter of the discussion it goes
     * to: that discussion's people and those of every discussion it was started
     * from. {@code null} for a turn with no such discussion.
     */
    private AnswerReaders answerReaders(IConversationMemory memory) {
        String discussionId = DiscussionAudience.idOf(memory);
        if (discussionId == null) {
            return null;
        }
        GroupFacts facts = teamEnvironment != null ? teamEnvironment.audience(discussionId, memory).orElse(null) : null;
        if (facts == null || facts.humanMemberIds() == null) {
            return new AnswerReaders(discussionId, DiscussionPeople.unknown());
        }
        return new AnswerReaders(discussionId,
                DiscussionPeople.of(facts.humanMemberIds().stream().filter(id -> id == null || !id.equals(facts.starterUserId())).toList(),
                        !facts.rosterUnreadable()));
    }

    /**
     * What a conversation this turn hands work to inherits from it, as engine-owned
     * context on its start and on the message turn: the discussion whose
     * participants read this turn's answer ({@link DiscussionAudience}; kept across
     * further hops, so a rule about who is listening follows the work), and how
     * many check-backs in a row led to this turn, so a callee's own booking counts
     * on from it. Empty for a turn with neither.
     */
    static Map<String, Context> handOverContext(IConversationMemory memory) {
        Map<String, Context> context = new HashMap<>();
        DiscussionAudience.mark(context, DiscussionAudience.idOf(memory));
        int checkBacks = FollowUpTools.chainDepthOf(memory);
        if (checkBacks > 0) {
            context.put(ClientContextGuard.KEY_FOLLOW_UP_DEPTH, new Context(Context.ContextType.string, String.valueOf(checkBacks)));
        }
        return context;
    }

    /** Whether the policy names at least one non-blank group. */
    static boolean hasGroupTargets(DynamicAgentConfig config) {
        List<String> targets = config.getAllowedGroupTargets();
        return targets != null && targets.stream().anyMatch(t -> t != null && !t.isBlank());
    }

    /**
     * How long {@code delegateToGroup} waits for the discussion: the policy's
     * {@code delegationTimeoutSeconds}, cut to end before the tool's execution
     * timeout ({@code toolTimeoutMs}; non-positive means none) with a margin, so
     * the tool can still answer with the discussion's id.
     */
    static long groupWaitMillis(DynamicAgentConfig config, int toolTimeoutMs) {
        long wait = config.getDelegationTimeoutSeconds() * 1000L;
        if (toolTimeoutMs > 0) {
            long margin = Math.min(5_000L, toolTimeoutMs / 2L);
            wait = Math.min(wait, Math.max(1L, toolTimeoutMs - margin));
        }
        return wait;
    }

    /**
     * The depth of the group discussion this turn belongs to
     * ({@code context:groupDepth}): the current step first, then the deepest
     * earlier step — or {@code null} when no step carries a readable value. Exact
     * key reads, like every reserved key here.
     */
    static Integer resolveGroupDepth(IConversationMemory memory) {
        String key = "context:" + ClientContextGuard.KEY_GROUP_DEPTH;
        var currentStep = memory.getCurrentStep();
        if (currentStep != null) {
            Integer depth = parseDelegationDepth(currentStep.getData(key));
            if (depth != null) {
                return depth;
            }
        }
        var allSteps = memory.getAllSteps();
        List<IData<Object>> entries = allSteps != null ? allSteps.getExactDataPerStep(key) : null;
        Integer deepest = null;
        if (entries != null) {
            for (IData<Object> entry : entries) {
                Integer depth = parseDelegationDepth(entry);
                if (depth != null) {
                    deepest = deepest == null ? depth : Math.max(deepest, depth);
                }
            }
        }
        return deepest;
    }

    /**
     * A string context value: the current step first, then the most recent earlier
     * step; {@code null} when none.
     */
    private static String resolveContextString(IConversationMemory memory, String key) {
        var currentStep = memory.getCurrentStep();
        if (currentStep != null && currentStep.getData(key) != null && currentStep.getData(key).getResult() instanceof Context ctx
                && ctx.getValue() instanceof String value && !value.isBlank()) {
            return value;
        }
        var allSteps = memory.getAllSteps();
        List<IData<Object>> entries = allSteps != null ? allSteps.getExactDataPerStep(key) : null;
        if (entries != null) {
            for (int i = entries.size() - 1; i >= 0; i--) {
                IData<Object> entry = entries.get(i);
                if (entry != null && entry.getResult() instanceof Context ctx && ctx.getValue() instanceof String value
                        && !value.isBlank()) {
                    return value;
                }
            }
        }
        return null;
    }

    /**
     * Whether any step of this conversation recorded a sub-agent it created or tore
     * down. Unlike {@link #seedCreatedAgentIds}, a torn-down agent still counts:
     * the question is whether the conversation creates sub-agents at all.
     */
    static boolean hasSubAgentHistory(IConversationMemory memory) {
        return !collectFromAllSteps(memory, KEY_DYNAMIC_CREATED_AGENT_IDS).isEmpty()
                || !collectFromAllSteps(memory, KEY_DYNAMIC_TORN_DOWN_AGENT_IDS).isEmpty();
    }

    /**
     * Every String id stored under {@code key} across this conversation's steps,
     * de-duplicated. The cumulative read the tracking keys need — a per-turn
     * collection only ever holds what that turn produced.
     */
    private static Set<String> collectFromAllSteps(IConversationMemory memory, String key) {
        Set<String> collected = new LinkedHashSet<>();
        var allSteps = memory.getAllSteps();
        if (allSteps == null) {
            return collected;
        }
        List<IData<Object>> entries = allSteps.getAllLatestData(key);
        if (entries == null) {
            return collected;
        }
        for (IData<Object> entry : entries) {
            if (entry != null) {
                collectAgentIds(entry.getResult(), collected);
            }
        }
        return collected;
    }

    /**
     * Context key {@code MemberTurnExecutor} injects the group's policy under.
     * <p>
     * Every reserved context key in this class is read with an exact-key lookup
     * ({@code getData} / {@code getExactDataPerStep}). The prefix-matching
     * {@code getLatestData} would also return a client-sent
     * {@code context:dynamicAgentConfigX} — not a reserved key by name — and hand a
     * standalone agent a group policy of the client's choosing.
     */
    static final String CONTEXT_DYNAMIC_AGENT_CONFIG = "context:dynamicAgentConfig";

    /**
     * Whether {@code toolName} is enabled for this turn.
     * <p>
     * An omitted whitelist means every tool, matching {@code BuiltinToolsProvider}
     * and the documented contract; a present whitelist is an exact allow-list. The
     * caller decides whether the omitted case is admissible at all (see
     * {@link #addDynamicAgentTools}) — this only answers the membership question.
     */
    private static boolean allows(List<String> whitelist, boolean whitelistOmitted, String toolName) {
        return whitelistOmitted || whitelist.contains(toolName);
    }

    /**
     * Whether a group's {@link DynamicAgentConfig} governs this turn — i.e. the
     * conversation carries the context key {@code MemberTurnExecutor} injects on
     * every member turn.
     * <p>
     * Presence, not readability: an unreadable policy still means "a group is in
     * charge here", and {@link #resolveDynamicAgentConfig} independently resolves
     * that case to a fully-disabled config. Treating unreadable as "no group" would
     * hand the turn back to the permissive standalone path, which is precisely the
     * inversion both guards exist to prevent.
     */
    static boolean hasGroupPolicy(IConversationMemory memory) {
        return groupPolicyContext(memory) != null;
    }

    /**
     * The group policy context entry governing this turn, or {@code null} for a
     * standalone conversation.
     * <p>
     * The current step is consulted first — that is where
     * {@code MemberTurnExecutor} puts the policy on every member turn. Earlier
     * steps are the fallback: a member conversation belongs to the user who started
     * the discussion, so that user can also send a turn into it directly, and such
     * a turn carries no group context at all. Reading the current step alone
     * resolved that turn to "standalone" and handed it the permissive default — a
     * group's disabled policy disappeared exactly when the group was not the one
     * driving the turn. Once a conversation has been governed by a group, the most
     * recent policy it received keeps governing it. (A client cannot supply this
     * key itself — see {@code ClientContextGuard}.)
     * <p>
     * Both reads are exact ({@code getData} / {@code getExactDataPerStep}): the
     * prefix-matching lookups would also return a client-sent
     * {@code context:dynamicAgentConfigX} and hand a standalone agent a policy of
     * the client's choosing.
     */
    private static Context groupPolicyContext(IConversationMemory memory) {
        var currentStep = memory.getCurrentStep();
        if (currentStep != null) {
            Context current = policyEntry(currentStep.getData(CONTEXT_DYNAMIC_AGENT_CONFIG));
            if (current != null) {
                return current;
            }
        }
        var allSteps = memory.getAllSteps();
        if (allSteps != null) {
            List<IData<Object>> entries = allSteps.getExactDataPerStep(CONTEXT_DYNAMIC_AGENT_CONFIG);
            if (entries != null) {
                // Oldest step first — walk backwards for the most recent policy.
                for (int i = entries.size() - 1; i >= 0; i--) {
                    Context found = policyEntry(entries.get(i));
                    if (found != null) {
                        return found;
                    }
                }
            }
        }
        return null;
    }

    /**
     * One step's policy entry, read for PRESENCE: {@code null} only when the step
     * holds nothing under the key (no entry, no result, or a {@link Context} with
     * no value). Anything else is a policy that is present — and a result that is
     * not a {@link Context} at all is present but malformed, so it comes back as a
     * {@link MalformedPolicy} marker that {@link #resolveDynamicAgentConfig}
     * resolves to the disabled config. Skipping it instead would fall back to an
     * older (possibly more permissive) policy or to the permissive standalone
     * default — failing open on exactly the entry we could not read.
     */
    private static Context policyEntry(IData<?> entry) {
        if (entry == null || entry.getResult() == null) {
            return null;
        }
        if (entry.getResult() instanceof Context ctx) {
            return ctx.getValue() != null ? ctx : null;
        }
        return new Context(Context.ContextType.object, new MalformedPolicy(entry.getResult().getClass().getName()));
    }

    /**
     * Marks a group-policy entry that was present but not a {@link Context}.
     *
     * @param type
     *            the class that was found under the key, for the log line
     */
    private record MalformedPolicy(String type) {
    }

    /**
     * Resolves the DynamicAgentConfig for the current conversation.
     * <p>
     * A member turn inside a group carries the group's {@link DynamicAgentConfig}
     * as the {@code dynamicAgentConfig} context variable — injected by
     * {@code MemberTurnExecutor} on EVERY turn, including an explicitly disabled
     * one when the group configured none, precisely so a group can never inherit
     * the permissive standalone default. Only a conversation with no such context
     * at all is a standalone agent.
     * <p>
     * <b>Three-state, and the middle state is the point.</b> The key is absent →
     * standalone → permissive default. The key is present and readable → the
     * group's policy. The key is present but <em>unreadable</em> → the group said
     * something about this and we could not parse it, which must fail CLOSED.
     * <p>
     * That middle state is reachable, and was a live guardrail bypass. A
     * {@link Context} whose value round-trips through the conversation store comes
     * back as a raw {@code LinkedHashMap}, not a typed {@code DynamicAgentConfig} —
     * {@code ConversationMemoryStore} rebuilds it as
     * {@code new Context(type, map.get("value"))}. Any turn that runs against a
     * RELOADED step therefore missed the old {@code instanceof} and fell through to
     * the fully-permissive default: creation, recruitment and delegation all on,
     * for a group that may have disabled every one of them. The reachable trigger
     * is a member's gated tool call inside a group —
     * {@code MemberTurnExecutor#tryResolveMemberToolPause} auto-rejects it and
     * resumes the member conversation, and {@code Conversation#resume} re-enters
     * the same LlmTask at the same index against memory freshly loaded from the
     * store. The orchestrator is still blocked in that call, so the discussion is
     * still live in {@code LiveDiscussionRegistry} and the group-gated tools are
     * available too.
     *
     * @param memory
     *            the conversation memory to check for group context
     * @return the group's policy when one is present and readable, a fully-disabled
     *         policy when one is present but unreadable, and the permissive
     *         standalone default only when none is present at all
     */
    static DynamicAgentConfig resolveDynamicAgentConfig(IConversationMemory memory) {
        Context ctx = groupPolicyContext(memory);
        if (ctx == null) {
            // No group context on this or any earlier turn — a standalone agent whose
            // operator whitelisted these tools deliberately.
            return createDefaultDynamicConfig();
        }

        Object value = ctx.getValue();
        if (value instanceof MalformedPolicy malformed) {
            LOGGER.warnf("[DYNAMIC] The group DynamicAgentConfig entry for agent='%s' held a %s instead of a context entry — "
                    + "disabling dynamic agent capabilities for this turn", sanitize(memory.getAgentId()), sanitize(malformed.type()));
            return disabledDynamicConfig();
        }
        if (value instanceof DynamicAgentConfig groupConfig) {
            LOGGER.debugf("[DYNAMIC] Using group-level DynamicAgentConfig for agent='%s'", sanitize(memory.getAgentId()));
            return groupConfig;
        }
        if (value instanceof Map<?, ?> serialized) {
            // The store round-trip shape. Convert rather than give up: giving up here
            // would be indistinguishable from "no group context" and would hand back
            // the permissive default.
            try {
                DynamicAgentConfig converted = MAPPER.convertValue(serialized, DynamicAgentConfig.class);
                LOGGER.debugf("[DYNAMIC] Recovered group-level DynamicAgentConfig from a stored context map for agent='%s'",
                        sanitize(memory.getAgentId()));
                return converted;
            } catch (IllegalArgumentException e) {
                // A map that is not this config — a type mismatch, a value the model
                // cannot hold. (A merely unknown key is NOT this case: the mapper
                // ignores it, so a config written by a different version still
                // resolves.) Fall through to fail closed — never let a conversion
                // failure widen the policy.
                LOGGER.warnf("[DYNAMIC] A stored group DynamicAgentConfig for agent='%s' could not be converted (%s) — "
                        + "disabling dynamic agent capabilities for this turn", sanitize(memory.getAgentId()), e.getMessage());
                return disabledDynamicConfig();
            }
        }

        // Present but unreadable. Fail closed — see the Javadoc.
        LOGGER.warnf("[DYNAMIC] A group DynamicAgentConfig was present for agent='%s' but could not be read (type=%s) — "
                + "disabling dynamic agent capabilities for this turn rather than falling back to the permissive default",
                sanitize(memory.getAgentId()), value.getClass().getName());
        return disabledDynamicConfig();
    }

    /**
     * Creates a default DynamicAgentConfig for agents without explicit group
     * config. Used when individual agents have dynamic agent tools in their
     * whitelist.
     */
    static DynamicAgentConfig createDefaultDynamicConfig() {
        var config = new DynamicAgentConfig();
        config.setEnabled(true);
        config.setAllowCreation(true);
        config.setAllowRecruitment(true);
        config.setAllowDelegation(true);
        return config;
    }

    /**
     * The fail-closed policy: every capability off. Used when a group policy is
     * present but unreadable — "the operator said something we cannot parse" must
     * never resolve to "the operator said yes to everything".
     */
    static DynamicAgentConfig disabledDynamicConfig() {
        var config = new DynamicAgentConfig();
        config.setEnabled(false);
        config.setAllowCreation(false);
        config.setAllowRecruitment(false);
        config.setAllowDelegation(false);
        return config;
    }

    /**
     * Whether the agent's current configuration carries a {@code dynamicOrigin}
     * naming this conversation or its discussion. Anything unreadable is
     * {@code false}, so the caller falls back to the ordinary USE check.
     */
    private boolean createdHere(String agentId, String conversationId, String groupConversationId) {
        if (agentStore == null) {
            return false;
        }
        try {
            var current = agentStore.getCurrentResourceId(agentId);
            var configuration = current != null ? agentStore.read(agentId, current.getVersion()) : null;
            var origin = configuration != null ? configuration.getDynamicOrigin() : null;
            return origin != null && origin.namesConversationOrDiscussion(conversationId, groupConversationId);
        } catch (Exception e) {
            LOGGER.debugf("[DYNAMIC] Could not read agent '%s' to verify its origin: %s", sanitize(agentId), e.getMessage());
            return false;
        }
    }

    /**
     * Context key carrying the discussion-wide created-agent total into a member
     * turn. Written by {@code MemberTurnExecutor}, read by
     * {@link #seedCreatedAgentIds}.
     */
    static final String CONTEXT_DYNAMIC_CREATED_AGENT_IDS = "context:dynamicCreatedAgentIds";

    /**
     * Finding F17: the agent IDs already created in this conversation, so
     * {@code maxCreatedAgentsPerDiscussion} bounds every turn of a conversation
     * rather than a single turn. The list used to start EMPTY on every
     * {@code buildToolList} call — i.e. once per LLM task execution — so a 5-member
     * × 3-phase discussion with the default cap of 5 could deploy up to 75 agents.
     * <p>
     * Two sources are consulted, in order:
     * <ol>
     * <li>the {@code dynamicCreatedAgentIds} context variable — the discussion-wide
     * total, injected per member turn by {@code MemberTurnExecutor} from
     * {@code GroupConversation#getCreatedAgentIds()}, which
     * {@code propagateDynamicAgentTracking} keeps current after every member turn.
     * This is what makes {@code maxCreatedAgentsPerDiscussion} mean what its name
     * (and {@code docs/group-conversations.md}) says. Until it was injected, the
     * cap bounded each MEMBER conversation independently, so a 5-member group with
     * the default cap of 5 could deploy 25 agents to production per
     * discussion;</li>
     * <li>every {@code dynamic:created_agent_ids} entry already written to this
     * conversation's memory by an earlier turn — the per-conversation half, which
     * still matters for a standalone agent with no group around it.</li>
     * </ol>
     * Returns a de-duplicated list, never null.
     */
    static List<String> seedCreatedAgentIds(IConversationMemory memory) {
        Set<String> seeded = new LinkedHashSet<>();

        var currentStep = memory.getCurrentStep();
        if (currentStep != null) {
            IData<Object> contextData = currentStep.getData(CONTEXT_DYNAMIC_CREATED_AGENT_IDS);
            if (contextData != null && contextData.getResult() instanceof Context ctx) {
                collectAgentIds(ctx.getValue(), seeded);
            }
        }

        seeded.addAll(collectFromAllSteps(memory, KEY_DYNAMIC_CREATED_AGENT_IDS));

        // An agent that was torn down no longer exists and must not keep occupying a
        // maxCreatedAgentsPerDiscussion slot. Subtracted last so it wins over both
        // sources: the group-wide context total and this conversation's own history
        // can each still name an id whose teardown they have not observed yet.
        seeded.removeAll(collectFromAllSteps(memory, KEY_DYNAMIC_TORN_DOWN_AGENT_IDS));

        return new ArrayList<>(seeded);
    }

    /**
     * M-T2: the retained set as the most recent turn that recorded one left it.
     * <p>
     * The latest entry, not the union over all steps like the created list: a
     * retain flag can be <em>removed</em> ({@code unretainAgent}), and a union
     * would resurrect it from the turn that set it. Each turn stores the full set
     * it was seeded with plus its own changes, so the latest entry is the whole
     * state. Narrowed to agents still tracked as created — which excludes torn-down
     * ones, since {@link #seedCreatedAgentIds} already subtracted those — because a
     * retain flag on an agent this conversation no longer tracks means nothing.
     */
    static Set<String> seedRetainedAgentIds(IConversationMemory memory, Collection<String> createdAgentIds) {
        Set<String> retained = new LinkedHashSet<>();
        var allSteps = memory.getAllSteps();
        if (allSteps == null) {
            return retained;
        }
        List<IData<Object>> entries = allSteps.getAllLatestData(KEY_DYNAMIC_RETAINED_AGENT_IDS);
        if (entries == null) {
            return retained;
        }
        for (int i = entries.size() - 1; i >= 0; i--) {
            IData<Object> entry = entries.get(i);
            if (entry != null && entry.getResult() != null) {
                collectAgentIds(entry.getResult(), retained);
                break;
            }
        }
        retained.retainAll(createdAgentIds);
        return retained;
    }

    /**
     * Add every String element of {@code value} (if it is a collection) to sink.
     */
    private static void collectAgentIds(Object value, Set<String> sink) {
        if (value instanceof Collection<?> collection) {
            for (Object element : collection) {
                if (element instanceof String agentId && !agentId.isBlank()) {
                    sink.add(agentId);
                }
            }
        } else if (value instanceof String single && !single.isBlank()) {
            sink.add(single);
        }
    }

    /**
     * Finding F18: how many delegation hops led to the current conversation.
     * {@code ConverseWithAgentTool} propagates this as a {@code delegationDepth}
     * context variable on the callee's start context AND on every message it sends,
     * mirroring the {@code groupDepth} mechanism. 0 when a human started the
     * conversation.
     * <p>
     * The current step is consulted first — that is where the per-turn context
     * lands. Earlier steps are the fallback: the start context materializes on step
     * 0 only, and a turn issued without the delegation context (a resume, or any
     * other caller saying into the delegated conversation) must not silently reset
     * an already-delegated conversation back to depth 0. Without that fallback the
     * guard is inert on exactly the turns that matter.
     */
    static int resolveDelegationDepth(IConversationMemory memory) {
        return resolveHopCount(memory, "context:" + ConverseWithAgentTool.CONTEXT_DELEGATION_DEPTH);
    }

    /**
     * How many hops the files of this conversation have travelled
     * ({@code context:attachmentShareDepth}): 0 for a conversation no file was
     * handed into. Read like {@link #resolveDelegationDepth} — current step first,
     * else the deepest earlier step — so a later turn without the context cannot
     * reset it.
     */
    static int resolveAttachmentShareDepth(IConversationMemory memory) {
        return resolveHopCount(memory, "context:" + ConverseWithAgentTool.CONTEXT_ATTACHMENT_SHARE_DEPTH);
    }

    /**
     * The hop limit the files of this conversation arrived with
     * ({@code context:attachmentShareDepthMax}), or {@code null} when none did. The
     * <em>strictest</em> value on any step, the current one included: no later turn
     * can lift a ceiling an earlier hop set.
     */
    static Integer resolveAttachmentShareCeiling(IConversationMemory memory) {
        String contextKey = "context:" + ConverseWithAgentTool.CONTEXT_ATTACHMENT_SHARE_DEPTH_MAX;
        Integer strictest = null;
        var currentStep = memory.getCurrentStep();
        if (currentStep != null) {
            strictest = parseDelegationDepth(currentStep.getData(contextKey));
        }
        var allSteps = memory.getAllSteps();
        List<IData<Object>> priorEntries = allSteps != null ? allSteps.getExactDataPerStep(contextKey) : null;
        if (priorEntries != null) {
            for (IData<Object> entry : priorEntries) {
                Integer ceiling = parseDelegationDepth(entry);
                if (ceiling != null) {
                    strictest = strictest == null ? ceiling : Math.min(strictest, ceiling);
                }
            }
        }
        return strictest;
    }

    /**
     * The binding that lets {@code converseWithAgent} hand files on, or
     * {@code null} when the effective {@code documents.sharing.delegation} is off
     * or nothing to share with is wired. Reads configuration and memory only —
     * never the attachment store.
     */
    private AttachmentShareBinding shareBinding(IConversationMemory memory, DocumentsConfig documents, Integer maxContextTokens) {
        if (fileSharing == null || fileSharing.service() == null || fileSharing.store() == null) {
            return null;
        }
        EffectiveDocumentsConfig effective;
        try {
            effective = EffectiveDocumentsConfig.resolve(documents,
                    fileSharing.settings() != null ? fileSharing.settings() : DocumentSettings.none()).withContextLimit(maxContextTokens);
        } catch (RuntimeException e) {
            LOGGER.warnf("[DYNAMIC] The documents block could not be resolved (%s); converseWithAgent shares no files",
                    e.getClass().getSimpleName());
            return null;
        }
        EffectiveDocumentsConfig.Sharing sharing = effective.sharing();
        if (!sharing.delegation()) {
            return null;
        }
        // A delegate's turn takes at most eddi.attachments.max-per-turn files, so a
        // share never promises more than that. A non-positive value means no cap on
        // the turn (AttachmentContextExtractor.resolveAndGuard), so none here either.
        int perTurn = fileSharing.maxAttachmentsPerTurn() > 0 ? fileSharing.maxAttachmentsPerTurn() : Integer.MAX_VALUE;
        // The hop limit is the stricter of this agent's own and the one the files
        // arrived with: a delegate with a looser maxDepth cannot carry a file further
        // than the agent that first shared it allowed.
        int maxDepth = sharing.maxDepth();
        Integer inheritedCeiling = resolveAttachmentShareCeiling(memory);
        if (inheritedCeiling != null) {
            maxDepth = Math.min(maxDepth, inheritedCeiling);
        }
        // A chapter named by its unit id (report.pdf#u3) is resolved under this
        // task's split, the one its describeDocument shows.
        var policy = new SharePolicy(Math.min(sharing.maxFilesPerShare(), perTurn), sharing.maxSharesPerTurn(), maxDepth,
                resolveAttachmentShareDepth(memory), Set.of(),
                TurnCounter.onStep(memory, KEY_SHARES), DocumentStructureService.splitConfig(effective.split()), ReadTime.of(memory));
        return new AttachmentShareBinding(memory, fileSharing.service(), fileSharing.store(), policy);
    }

    /**
     * Whether memory shows a stored (blob-backed) file on this turn or an earlier
     * one — the same memory-only scan that gates {@code readAttachment}, so a turn
     * without files never reaches the attachment store (I8).
     */
    static boolean hasStoredFile(IConversationMemory memory) {
        var currentStep = memory.getCurrentStep();
        if (currentStep != null) {
            // Exact-match read: "attachments" is a prefix of attachments:extracts etc.
            IData<List<?>> current = currentStep.getData(MemoryKeys.ATTACHMENTS);
            if (current != null && AttachmentContextExtractor.attachmentsFrom(current.getResult()).stream()
                    .anyMatch(attachment -> attachment.getStorageRef() != null)) {
                return true;
            }
        }
        return !AttachmentContextExtractor.attachmentsFromPreviousTurns(memory).isEmpty();
    }

    /** {@link #resolveDelegationDepth}'s lookup, for any hop-count context key. */
    private static int resolveHopCount(IConversationMemory memory, String contextKey) {
        var currentStep = memory.getCurrentStep();
        if (currentStep != null) {
            Integer depth = parseDelegationDepth(currentStep.getData(contextKey));
            if (depth != null) {
                return depth;
            }
        }

        var allSteps = memory.getAllSteps();
        if (allSteps != null) {
            List<IData<Object>> priorEntries = allSteps.getExactDataPerStep(contextKey);
            if (priorEntries != null) {
                int deepest = 0;
                for (IData<Object> entry : priorEntries) {
                    Integer depth = parseDelegationDepth(entry);
                    if (depth != null) {
                        deepest = Math.max(deepest, depth);
                    }
                }
                return deepest;
            }
        }

        return 0;
    }

    /**
     * The depth ceiling the delegation chain carried into this conversation
     * ({@code context:delegationDepthMax}), or {@code null} when none did. Read
     * like {@link #resolveDelegationDepth}: the current step first, then every
     * earlier step — taking the <em>strictest</em> value there, so a turn issued
     * without the context cannot lift a ceiling an earlier hop set.
     */
    static Integer resolveDelegationCeiling(IConversationMemory memory) {
        String contextKey = "context:" + ConverseWithAgentTool.CONTEXT_DELEGATION_DEPTH_MAX;
        var currentStep = memory.getCurrentStep();
        if (currentStep != null) {
            Integer ceiling = parseDelegationDepth(currentStep.getData(contextKey));
            if (ceiling != null) {
                return ceiling;
            }
        }
        var allSteps = memory.getAllSteps();
        if (allSteps == null) {
            return null;
        }
        List<IData<Object>> priorEntries = allSteps.getExactDataPerStep(contextKey);
        if (priorEntries == null) {
            return null;
        }
        Integer strictest = null;
        for (IData<Object> entry : priorEntries) {
            Integer ceiling = parseDelegationDepth(entry);
            if (ceiling != null) {
                strictest = strictest == null ? ceiling : Math.min(strictest, ceiling);
            }
        }
        return strictest;
    }

    /**
     * The hop count carried by a {@code context:delegationDepth} entry, or
     * {@code null} when the entry is absent, not a {@link Context}, or carries a
     * non-numeric value.
     */
    private static Integer parseDelegationDepth(IData<Object> contextData) {
        if (contextData == null || !(contextData.getResult() instanceof Context ctx)) {
            return null;
        }
        Object value = ctx.getValue();
        if (value instanceof Number number) {
            return Math.max(0, number.intValue());
        }
        if (value instanceof String text) {
            try {
                return Math.max(0, Integer.parseInt(text.trim()));
            } catch (NumberFormatException e) {
                LOGGER.debugf("Ignoring non-numeric delegationDepth context value '%s'", sanitize(text));
            }
        }
        return null;
    }

    /**
     * The turn's memory, or the stored mark set after it was loaded. An unreadable
     * mark counts as set: the child then gets no document library.
     */
    private boolean reachedByA2aPeer(IConversationMemory memory, String conversationId) {
        if (memory.isA2aPeer()) {
            return true;
        }
        try {
            return conversationId != null && conversationService.isA2aPeer(conversationId);
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not read a conversation's A2A mark before delegating: %s", e.getClass().getSimpleName());
            return true;
        }
    }
}
