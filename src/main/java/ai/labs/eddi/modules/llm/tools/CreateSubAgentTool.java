/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools;

import ai.labs.eddi.engine.a2a.A2AConversations;
import java.util.function.BooleanSupplier;
import java.time.Instant;
import java.util.UUID;
import ai.labs.eddi.configs.changes.ConfigChangeContext;
import ai.labs.eddi.configs.changes.ChangeOrigin;
import ai.labs.eddi.configs.changes.ChangeContext;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.DynamicOrigin;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DynamicAgentConfig;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.internal.TurnNotStored;
import ai.labs.eddi.engine.api.IConversationService.ConversationResult;
import ai.labs.eddi.engine.memory.ConversationOutputExtractor;
import ai.labs.eddi.engine.memory.DiscussionAudience;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.model.TurnError;
import ai.labs.eddi.engine.setup.AgentSetupService;
import ai.labs.eddi.engine.setup.AgentSetupService.AgentSetupException;
import ai.labs.eddi.engine.setup.SetupAgentRequest;
import ai.labs.eddi.engine.setup.SetupResult;
import ai.labs.eddi.modules.llm.impl.ProviderTypes;
import ai.labs.eddi.modules.llm.impl.builder.OpenAiCompatibleEndpoint;
import ai.labs.eddi.modules.templating.TemplateEscaping;
import ai.labs.eddi.secrets.ResolvedCredentials;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import jakarta.enterprise.inject.Vetoed;
import org.jboss.logging.Logger;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Objects;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;

/**
 * LLM tool for dynamically creating sub-agents during group conversations.
 * Constructed per-invocation by {@code DynamicAgentToolsProvider} with the
 * parent agent's context and the group's {@link DynamicAgentConfig} guardrails.
 *
 * <p>
 * The LLM can call this tool to spin up a new specialist agent on the fly,
 * optionally sending it an initial message to bootstrap its context.
 *
 * @since 6.0.0
 */
@Vetoed // Instantiated per-invocation by DynamicAgentToolsProvider — must NOT be a CDI
        // bean
public class CreateSubAgentTool {

    /**
     * Marks the conversation this tool opens as another agent's, whose answer goes
     * back into that agent's conversation. Only ever read to withhold: a knowledge
     * base with audience {@code OWNER} does not answer in it.
     */
    public static final String CONTEXT_OPENED_BY_AGENT = "openedByAgent";

    private static final Logger LOGGER = Logger.getLogger(CreateSubAgentTool.class);
    private static final Environment DEFAULT_ENV = Environment.production;

    /**
     * The first message was refused because somebody joined the discussion while
     * the sub-agent was started, at once or when its turn came up.
     */
    private static final String NOT_FOR_AUDIENCE = "[Initial message not delivered: another person joined this discussion while the "
            + "sub-agent was being started. Send it with converse_with_agent, without a conversationId]";

    private volatile BooleanSupplier peerOrigin = () -> false;
    private final AgentSetupService agentSetupService;
    private final IConversationService conversationService;
    private final String parentAgentId;
    private final String userId;

    /** Attributes the sub-agent's writes; {@code null} in hand-built tests. */
    private ConfigChangeContext changeContext;

    /**
     * How this tool learns whether an A2A peer reached the conversation it acts
     * for; asked before the sub-agent's conversation is started.
     */
    public CreateSubAgentTool markPeerOrigin(BooleanSupplier peerOrigin) {
        this.peerOrigin = peerOrigin;
        return this;
    }

    private Map<String, Context> handOverContext = Map.of();

    /**
     * Engine-owned context the sub-agent's conversation is given, on its start and
     * on the initial message: what it inherits from the creating turn (the
     * discussion whose participants read the answer, the check-back chain it runs
     * in).
     */
    public CreateSubAgentTool withHandOverContext(Map<String, Context> handOverContext) {
        this.handOverContext = handOverContext == null ? Map.of() : Map.copyOf(handOverContext);
        return this;
    }

    /**
     * The change context the sub-agent's configuration writes are attributed
     * through.
     */
    public CreateSubAgentTool withChangeContext(ConfigChangeContext changeContext) {
        this.changeContext = changeContext;
        return this;
    }

    /**
     * Whether the LLM store would refuse what setup writes for the sub-agent, asked
     * as the person whose credential the write carries. {@code null} (hand built)
     * asks nothing.
     */
    public interface AuthoringCheck {
        /** Whether a new LLM configuration on {@code provider} would be refused. */
        boolean refusesProvider(String provider);

        /** Whether a new LLM configuration with content logging on would be refused. */
        boolean refusesContentLogging();
    }

    private AuthoringCheck authoringCheck;

    /**
     * The check against the LLM store's author policy; see {@link AuthoringCheck}.
     */
    public CreateSubAgentTool withAuthoringCheck(AuthoringCheck authoringCheck) {
        this.authoringCheck = authoringCheck;
        return this;
    }
    private final DynamicAgentConfig config;
    private final List<String> createdAgentIds;
    private final Set<String> retainedAgentIds;
    /**
     * The conversation this tool runs in — recorded as the created agent's origin.
     */
    private final String callerConversationId;
    /** The group discussion that conversation belongs to, or null. */
    private final String groupConversationId;
    /** The creating conversation's cost ceiling. Never null. */
    private final DelegationBudget budget;
    /** Asked before setup; a non-null answer refuses. May be null. */
    private final Supplier<String> creationGate;
    /** Asked after setup whether the new agent may be used. May be null. */
    private final Function<String, AfterCreate> afterCreate;

    /** What the {@code afterCreate} check found once the agent was set up. */
    public enum AfterCreate {
        /** The conversation is open: the agent is used. */
        USE,
        /** The conversation ended meanwhile, and the agent was torn down. */
        TORN_DOWN,
        /**
         * The conversation ended meanwhile, but the teardown had to be skipped: the
         * agent is still deployed, tracked for the cleanup when this turn settles.
         */
        LEFT_FOR_CLEANUP,
        /**
         * Whether the conversation is still open could not be read: the agent is
         * neither used nor torn down, and is tracked by the caller with this turn's
         * created agents, so the conversation's end tears it down.
         */
        UNCONFIRMED
    }
    /** Run after setup when the gate admitted the creation. May be null. */
    private final Runnable releaseGate;
    /** The live discussion slots are reserved on, or null outside a discussion. */
    private final GroupConversation liveDiscussion;

    public CreateSubAgentTool(AgentSetupService agentSetupService,
            IConversationService conversationService,
            String parentAgentId,
            String userId,
            DynamicAgentConfig config,
            List<String> createdAgentIds,
            Set<String> retainedAgentIds) {
        this(agentSetupService, conversationService, parentAgentId, userId, config, createdAgentIds, retainedAgentIds, null, null);
    }

    /**
     * @param callerConversationId
     *            the calling conversation, stamped into the created agent's
     *            {@link DynamicOrigin} so {@code teardown_agent} can later prove
     *            this conversation created it
     * @param groupConversationId
     *            the discussion that conversation belongs to, or {@code null} —
     *            lets another member of the same discussion tear the agent down
     */
    public CreateSubAgentTool(AgentSetupService agentSetupService,
            IConversationService conversationService,
            String parentAgentId,
            String userId,
            DynamicAgentConfig config,
            List<String> createdAgentIds,
            Set<String> retainedAgentIds,
            String callerConversationId,
            String groupConversationId) {
        this(agentSetupService, conversationService, parentAgentId, userId, config, createdAgentIds, retainedAgentIds,
                callerConversationId, groupConversationId, (DelegationBudget) null);
    }

    /**
     * @param liveDiscussion
     *            the running discussion this conversation is a member of, or
     *            {@code null}. When present, every creation first reserves a slot
     *            on it ({@link GroupConversation#tryReserveAgentCreation}), so
     *            {@code maxCreatedAgentsPerDiscussion} holds across members whose
     *            turns run in parallel — {@code createdAgentIds} alone is the total
     *            as of this turn's dispatch
     */
    public CreateSubAgentTool(AgentSetupService agentSetupService,
            IConversationService conversationService,
            String parentAgentId,
            String userId,
            DynamicAgentConfig config,
            List<String> createdAgentIds,
            Set<String> retainedAgentIds,
            String callerConversationId,
            String groupConversationId,
            GroupConversation liveDiscussion) {
        this(agentSetupService, conversationService, parentAgentId, userId, config, createdAgentIds, retainedAgentIds,
                callerConversationId, groupConversationId, null, null, null, null, liveDiscussion);
    }

    /**
     * @param budget
     *            the creating conversation's cost ceiling, applied to the initial
     *            message's turn ({@link DelegationBudget}); {@code null} means none
     */
    public CreateSubAgentTool(AgentSetupService agentSetupService,
            IConversationService conversationService,
            String parentAgentId,
            String userId,
            DynamicAgentConfig config,
            List<String> createdAgentIds,
            Set<String> retainedAgentIds,
            String callerConversationId,
            String groupConversationId,
            DelegationBudget budget) {
        this(agentSetupService, conversationService, parentAgentId, userId, config, createdAgentIds, retainedAgentIds,
                callerConversationId, groupConversationId, budget, null);
    }

    /**
     * @param creationGate
     *            asked before an agent is set up: a refusal the model is shown, or
     *            {@code null} to proceed — the per-user cap on standalone
     *            sub-agents ({@code StandaloneDynamicAgents#capRefusal}).
     *            {@code null} asks nothing.
     */
    public CreateSubAgentTool(AgentSetupService agentSetupService,
            IConversationService conversationService,
            String parentAgentId,
            String userId,
            DynamicAgentConfig config,
            List<String> createdAgentIds,
            Set<String> retainedAgentIds,
            String callerConversationId,
            String groupConversationId,
            DelegationBudget budget,
            Supplier<String> creationGate) {
        this(agentSetupService, conversationService, parentAgentId, userId, config, createdAgentIds, retainedAgentIds,
                callerConversationId, groupConversationId, budget, creationGate, null);
    }

    /**
     * @param afterCreate
     *            asked with the new agent's id once it is set up: anything but
     *            {@link AfterCreate#USE} when the conversation ended meanwhile
     *            ({@code StandaloneDynamicAgents#afterSetup}), saying whether the
     *            agent was torn down or left for a later cleanup. {@code null} asks
     *            nothing.
     */
    public CreateSubAgentTool(AgentSetupService agentSetupService,
            IConversationService conversationService,
            String parentAgentId,
            String userId,
            DynamicAgentConfig config,
            List<String> createdAgentIds,
            Set<String> retainedAgentIds,
            String callerConversationId,
            String groupConversationId,
            DelegationBudget budget,
            Supplier<String> creationGate,
            Function<String, AfterCreate> afterCreate) {
        this(agentSetupService, conversationService, parentAgentId, userId, config, createdAgentIds, retainedAgentIds,
                callerConversationId, groupConversationId, budget, creationGate, afterCreate, null);
    }

    /**
     * @param releaseGate
     *            run once setup has finished, success or failure, when the
     *            {@code creationGate} admitted the creation — gives back the slot
     *            it reserved ({@code StandaloneDynamicAgents#releaseCreation}).
     *            {@code null} runs nothing.
     */
    public CreateSubAgentTool(AgentSetupService agentSetupService,
            IConversationService conversationService,
            String parentAgentId,
            String userId,
            DynamicAgentConfig config,
            List<String> createdAgentIds,
            Set<String> retainedAgentIds,
            String callerConversationId,
            String groupConversationId,
            DelegationBudget budget,
            Supplier<String> creationGate,
            Function<String, AfterCreate> afterCreate,
            Runnable releaseGate) {
        this(agentSetupService, conversationService, parentAgentId, userId, config, createdAgentIds, retainedAgentIds,
                callerConversationId, groupConversationId, budget, creationGate, afterCreate, releaseGate, null);
    }

    /**
     * @param liveDiscussion
     *            the running discussion this conversation is a member of, or
     *            {@code null}. When present, every creation first reserves a slot
     *            on it ({@link GroupConversation#tryReserveAgentCreation}), so
     *            {@code maxCreatedAgentsPerDiscussion} holds across members whose
     *            turns run in parallel — {@code createdAgentIds} alone is the total
     *            as of this turn's dispatch
     */
    public CreateSubAgentTool(AgentSetupService agentSetupService,
            IConversationService conversationService,
            String parentAgentId,
            String userId,
            DynamicAgentConfig config,
            List<String> createdAgentIds,
            Set<String> retainedAgentIds,
            String callerConversationId,
            String groupConversationId,
            DelegationBudget budget,
            Supplier<String> creationGate,
            Function<String, AfterCreate> afterCreate,
            Runnable releaseGate,
            GroupConversation liveDiscussion) {
        this.liveDiscussion = liveDiscussion;
        this.releaseGate = releaseGate;
        this.afterCreate = afterCreate;
        this.creationGate = creationGate;
        this.budget = budget != null ? budget : DelegationBudget.UNLIMITED;
        this.callerConversationId = callerConversationId;
        this.groupConversationId = groupConversationId;
        this.agentSetupService = agentSetupService;
        this.conversationService = conversationService;
        this.parentAgentId = parentAgentId;
        this.userId = userId;
        this.config = config != null ? config : new DynamicAgentConfig();
        this.createdAgentIds = createdAgentIds != null ? createdAgentIds : new CopyOnWriteArrayList<>();
        this.retainedAgentIds = retainedAgentIds != null ? retainedAgentIds : ConcurrentHashMap.newKeySet();
    }

    /** Gives back the discussion-wide slot a failed creation reserved. */
    private void releaseReservation() {
        if (liveDiscussion != null) {
            liveDiscussion.releaseAgentCreation();
        }
    }

    /**
     * The models permitted for {@code provider}, or {@code null} when the policy
     * has no entry for it. Null elements are filtered — a hand-written config can
     * carry them, and they must neither crash the check nor widen the list.
     */
    private List<String> allowedModelsFor(String provider) {
        if (config.getAllowedModels() == null || provider == null) {
            return null;
        }
        return config.getAllowedModels().entrySet().stream()
                .filter(e -> e.getKey() != null && e.getKey().equalsIgnoreCase(provider))
                .map(Map.Entry::getValue)
                .filter(Objects::nonNull)
                .findFirst()
                .map(models -> models.stream().filter(Objects::nonNull).toList())
                .orElse(null);
    }

    @Tool("Create a new sub-agent dynamically. The agent is set up, deployed, and optionally sent an initial message. "
            + "Use this when the current discussion requires a specialist that doesn't exist yet. "
            + "The created agent's name will be auto-prefixed with the parent agent's ID.")
    public String createSubAgent(
                                 @P("Name for the new agent (will be prefixed with parent agent ID)") String name,
                                 @P("System prompt defining the agent's behavior and expertise") String systemPrompt,
                                 @P("LLM provider (e.g. 'openai', 'anthropic'). Optional — inherits parent if omitted") String provider,
                                 @P("Model name (e.g. 'gpt-6.2-sol'). Optional — inherits parent if omitted") String model,
                                 @P("Optional initial message to send to the agent after creation") String initialMessage,
                                 @P(value = "If true, the agent will be retained after the discussion ends. Default: false",
                                    required = false) Boolean retain) {

        // The admission time of the sub-agent's writes, taken before anything else
        // runs (the parent profile read below included): an erasure that completes
        // while this tool runs is then after it, and the recorder scrubs the rows
        // (ConfigChangeRecorder).
        Instant admittedAt = ChangeContext.admittedNow();
        try {
            // --- Guardrail: creation allowed ---
            if (!config.isEnabled() || !config.isAllowCreation()) {
                return "⚠️ Dynamic agent creation is not enabled for this group.";
            }

            // --- Guardrail: max created agents ---
            if (createdAgentIds.size() >= config.getMaxCreatedAgentsPerDiscussion()) {
                return "⚠️ Maximum created agents (%d) reached for this discussion."
                        .formatted(config.getMaxCreatedAgentsPerDiscussion());
            }

            // --- Guardrail: required parameters ---
            if (name == null || name.isBlank()) {
                return "⚠️ Agent name is required.";
            }
            if (systemPrompt == null || systemPrompt.isBlank()) {
                return "⚠️ System prompt is required.";
            }

            // --- Inherit the parent's LLM identity where the caller omitted it ---
            // The @P docs above promised this and nothing implemented it: apiKey was
            // passed as null with a comment claiming vault inheritance, so
            // AgentSetupService's required-API-key check rejected every provider that
            // needs one — including the default (anthropic) that an omitted provider
            // resolves to. Sub-agent creation only ever worked for ollama/jlama/
            // bedrock/oracle-genai.
            //
            // Only a vault REFERENCE is inherited, never a plaintext key — see
            // AgentSetupService#resolveParentLlmProfile.
            var parentProfile = agentSetupService.resolveParentLlmProfile(parentAgentId);
            boolean inherit = config.isInheritParentModel() && parentProfile != null;
            // Without an allowedModels policy the sub-agent runs on the parent's own
            // provider and model: nothing else was authorised, and a free choice let a
            // steered model put a sub-agent on the provider's most expensive model.
            boolean modelPolicy = config.getAllowedModels() != null && !config.getAllowedModels().isEmpty();
            boolean defaultToParent = parentProfile != null && (inherit || !modelPolicy);

            // TRIMMED before anything compares it. AgentSetupService.resolveParams
            // trims, so " openai " is accepted downstream as openai while an untrimmed
            // guardrail here would reject it against allowedProviders=["openai"] and
            // fail to match the parent for credential inheritance — the policy and the
            // deployment disagreeing about the same string.
            String requestedProvider = (provider == null || provider.isBlank()) && defaultToParent
                    ? parentProfile.provider()
                    : provider;
            requestedProvider = requestedProvider != null ? requestedProvider.trim() : null;

            // The provider AgentSetupService will ACTUALLY use, defaults applied.
            // Guarding the merely-requested value left the bypass open: with
            // inheritParentModel=false and no provider argument nothing was inherited,
            // the value stayed null, the allow-list check below skipped it, and
            // resolveParams then substituted the default.
            final String resolvedProvider = requestedProvider == null || requestedProvider.isBlank()
                    ? AgentSetupService.DEFAULT_PROVIDER
                    : requestedProvider;

            // A self-hosted OpenAI-compatible server needs a base URL, which this tool
            // has no parameter for and a parent cannot hand down yet. Refused here, with
            // a message the model can act on, rather than as setup's bare 'requires
            // baseUrl' after the guardrails have run.
            // A provider that authenticates with the server's own cloud identity (or
            // runs models in the JVM) is never the model's choice: only the parent's
            // own, already admin-authored, provider may be one.
            if (ProviderTypes.isRestricted(resolvedProvider)
                    && (parentProfile == null || !resolvedProvider.equalsIgnoreCase(parentProfile.provider()))) {
                return ("⚠️ Provider '%s' is restricted to administrators (eddi.llm.restricted-providers) and is not the parent's "
                        + "provider, so a sub-agent cannot use it.").formatted(resolvedProvider);
            }
            // Setup saves the sub-agent's LLM configuration through the LLM store with
            // the credential of the person whose turn this is, and the store lets only an
            // eddi-admin create one on a restricted provider — the parent's own included —
            // or with content logging on. Refused here, with what to do, instead of as a
            // setup failure after the parser and rules were already written; and before
            // the cap below reserves a slot.
            if (authoringCheck != null && authoringCheck.refusesProvider(resolvedProvider)) {
                return ("⚠️ The parent's provider '%s' is restricted to administrators (eddi.llm.restricted-providers), and a "
                        + "sub-agent's configuration is saved as the person whose turn this is, who is not an eddi-admin. A sub-agent "
                        + "on this provider can only be created in a turn of an administrator; ask one, or continue without a "
                        + "sub-agent.").formatted(resolvedProvider);
            }
            if (authoringCheck != null && agentSetupService.logsConversationContent() && authoringCheck.refusesContentLogging()) {
                return "⚠️ This server writes content logging (logRequests, logResponses) into every new sub-agent's configuration "
                        + "(eddi.setup.llm.log-conversation-content), which only an eddi-admin may set "
                        + "(eddi.llm.content-logging.editors-allowed is off), and the person whose turn this is is not one. A "
                        + "sub-agent can only be created in a turn of an administrator; ask one, or continue without a sub-agent.";
            }
            if (OpenAiCompatibleEndpoint.isType(resolvedProvider)) {
                return "⚠️ Dynamic sub-agents cannot target a self-hosted OpenAI-compatible endpoint (provider 'openai-compatible') yet: "
                        + "it needs a baseUrl, which this tool cannot pass. Pick another provider, or ask an administrator to create "
                        + "the agent in the Manager and recruit it into the group instead.";
            }

            // Model inheritance is gated on the provider STILL being the parent's.
            // The two are independent inputs, so an anthropic parent creating a
            // sub-agent with provider="ollama" and no model would otherwise pair Ollama
            // with the parent's Claude model — and because Ollama needs no key, nothing
            // downstream rejects it and the failure surfaces only at model load.
            String requestedModel = model;
            if ((requestedModel == null || requestedModel.isBlank()) && defaultToParent
                    && resolvedProvider.equalsIgnoreCase(parentProfile.provider())) {
                requestedModel = parentProfile.model();
            }
            requestedModel = requestedModel != null ? requestedModel.trim() : null;

            // Same reasoning as the provider: the model allow-list was skippable by
            // omission, because a null model skipped the guard and AgentSetupService
            // then substituted DEFAULT_MODEL — deploying a model the policy never saw.
            final String resolvedModel = requestedModel == null || requestedModel.isBlank()
                    ? AgentSetupService.defaultModelFor(resolvedProvider)
                    : requestedModel;

            // A vault reference names ONE provider's secret. Handing the parent's
            // anthropic reference to an openai sub-agent both breaks it at model load
            // and writes a reference to the parent's secret into an unrelated config.
            // And only when inheritance is on: inheritParentModel=false used to hand
            // over the parent's key all the same whenever the provider matched, so the
            // switch that reads as "do not inherit" still spent the parent's key.
            String inheritedApiKey = inherit
                    && resolvedProvider.equalsIgnoreCase(parentProfile.provider())
                            ? parentProfile.apiKeyReference()
                            : null;

            // --- Guardrail: allowed providers ---
            // Checked against the EFFECTIVE provider, not the requested one. Guarding
            // the requested value left the allow-list skippable: with
            // inheritParentModel=false and no provider argument nothing was inherited,
            // the value stayed null, this branch was skipped, and AgentSetupService
            // then substituted its default — so a group restricting allowedProviders
            // was bypassed by simply omitting the parameter.
            if (config.getAllowedProviders() != null
                    && !config.getAllowedProviders().isEmpty()) {
                boolean providerAllowed = config.getAllowedProviders().stream()
                        .filter(Objects::nonNull)
                        .anyMatch(p -> p.equalsIgnoreCase(resolvedProvider));
                if (!providerAllowed) {
                    return "⚠️ Provider '%s' is not allowed. Allowed: %s"
                            .formatted(resolvedProvider, config.getAllowedProviders());
                }
            }

            // --- Guardrail: allowed models ---
            // allowedModels maps a provider to the models permitted FOR THAT PROVIDER,
            // so a model may only be judged against the provider it will be paired
            // with. The two branches differ in what an absent entry means, and
            // deliberately so.
            // resolvedModel always carries a value now (the effective default when the
            // caller named none), so there is no "no model requested" escape from this
            // guard any more.
            if (!modelPolicy) {
                // No allowedModels: the parent's own provider and model, or nothing. A
                // parent whose configuration could not be read leaves only the defaults
                // — which carry no inherited key — so an explicit choice is refused.
                if (parentProfile != null) {
                    if (!resolvedProvider.equalsIgnoreCase(parentProfile.provider()) || parentProfile.model() == null
                            || !resolvedModel.equalsIgnoreCase(parentProfile.model())) {
                        return ("⚠️ Without an allowedModels policy a sub-agent runs on the parent's own model ('%s' on '%s'). "
                                + "Omit provider and model, or ask an administrator to list '%s' for '%s' in dynamicAgents.allowedModels.")
                                .formatted(parentProfile.model(), parentProfile.provider(), resolvedModel, resolvedProvider);
                    }
                } else if ((provider != null && !provider.isBlank()) || (model != null && !model.isBlank())) {
                    return "⚠️ The parent agent's LLM configuration could not be read, and without an allowedModels policy a "
                            + "sub-agent may only run on the parent's own model. Omit provider and model, or ask an administrator "
                            + "to configure dynamicAgents.allowedModels.";
                }
            } else {
                List<String> allowedForProvider = allowedModelsFor(resolvedProvider);

                if (requestedProvider != null && !requestedProvider.isBlank()) {
                    // A provider was named (or inherited from the parent). An absent or
                    // empty list means "no restriction for that provider" — a documented
                    // behaviour, and a defensible one: the operator made a deliberate
                    // per-provider statement and said nothing about this one.
                    if (allowedForProvider != null && !allowedForProvider.isEmpty()
                            && allowedForProvider.stream().noneMatch(m -> m.equalsIgnoreCase(resolvedModel))) {
                        return "⚠️ Model '%s' is not allowed for provider '%s'. Allowed: %s"
                                .formatted(resolvedModel, resolvedProvider, allowedForProvider);
                    }
                } else if (allowedForProvider == null || allowedForProvider.isEmpty()) {
                    // No provider named, so the model is about to be paired with the
                    // DEFAULT provider — one the caller never chose and the policy never
                    // mentions. The previous rule accepted any model appearing in ANY
                    // provider's list, which meant a config restricting openai to
                    // "gpt-4o-mini" would happily build an ANTHROPIC agent running
                    // "gpt-4o-mini": a combination that fails at model load and that the
                    // operator plainly did not authorise. An unnamed provider must land
                    // on a provider the policy actually covers.
                    return ("⚠️ Model '%s' cannot be used without naming a provider: the default provider '%s' has no "
                            + "allowed models configured. Name one of: %s")
                            .formatted(resolvedModel, resolvedProvider, config.getAllowedModels().keySet());
                } else if (allowedForProvider.stream().noneMatch(m -> m.equalsIgnoreCase(resolvedModel))) {
                    return "⚠️ Model '%s' is not allowed for provider '%s'. Allowed: %s"
                            .formatted(resolvedModel, resolvedProvider, allowedForProvider);
                }
            }

            // --- Guardrail: the per-user cap on standalone sub-agents ---
            // Last, after every cheap check: it counts deployments.
            String gateRefusal = creationGate != null ? creationGate.get() : null;
            if (gateRefusal != null) {
                return gateRefusal;
            }

            // --- Build and execute setup ---
            String prefixedName = parentAgentId + "/" + name.trim();
            SetupAgentRequest request = new SetupAgentRequest(
                    prefixedName,
                    // The prompt is written by the parent MODEL, which a chat user can steer,
                    // and it is stored as the sub-agent's system prompt — a template LlmTask
                    // renders on every turn. Unescaped, "{vars.apiKey}" or a "{#for}" loop in
                    // it would be evaluated with the server's template data. An unparsed
                    // block makes it literal text; the rendered prompt is byte-identical.
                    TemplateEscaping.unparsedBlock(systemPrompt),
                    resolvedProvider,
                    resolvedModel,
                    inheritedApiKey, // the parent's vault reference, or null if it has none
                    null, // baseUrl
                    null, // introMessage (handled separately below)
                    null, // enableBuiltInTools
                    null, // builtInToolsWhitelist
                    null, // enableQuickReplies
                    null, // enableSentimentAnalysis
                    null, // mcpServerUrls
                    true, // deploy
                    null, // environment
                    null, // hitlConfig — dynamic sub-agents are not gated; see the
                          // dynamicAgents.allowCreation escalation flag on the group
                          // that provisioned this one
                    null // vaultKeyName — a sub-agent inherits the parent's ${vault:...}
                         // reference through inheritedApiKey above, which is already the
                         // shared-key case this field exists for
            );

            // --- Guardrail: a discussion-wide slot, claimed atomically ---
            // The size check above reads this turn's dispatch-time snapshot, which
            // parallel members all share; the reservation is what bounds the total.
            if (liveDiscussion != null && !liveDiscussion.tryReserveAgentCreation(config.getMaxCreatedAgentsPerDiscussion())) {
                return "⚠️ Maximum created agents (%d) reached for this discussion."
                        .formatted(config.getMaxCreatedAgentsPerDiscussion());
            }
            SetupResult result;
            try {
                // Recorded as the parent agent's change on its user's behalf: the
                // sub-agent's versions are written through the loopback, which forwards
                // this context, signed.
                // The actor is the verified caller (the request's principal or the turn's
                // bound caller), never the conversation's userId, which a channel or an
                // unauthenticated client supplies.
                String via = "sub-agent of " + parentAgentId;
                ChangeContext agentContext = changeContext != null
                        ? changeContext.derive(ChangeOrigin.AGENT, via)
                        : new ChangeContext(ChangeContext.SYSTEM_ACTOR, ChangeOrigin.AGENT, null, via, null, UUID.randomUUID().toString(),
                                null, null, admittedAt);
                // The earlier of the context's own admission (an outer request) and this
                // tool call's: derive() stamps "now" when nothing in effect has one.
                if (agentContext.admittedAt() == null || agentContext.admittedAt().isAfter(admittedAt)) {
                    agentContext = agentContext.withAdmittedAt(admittedAt);
                }
                result = ConfigChangeContext.with(agentContext, () -> agentSetupService.setupAgent(request,
                        origin(Boolean.TRUE.equals(retain))));
            } catch (RuntimeException | Error e) {
                // An Error too: the slot was reserved for an agent that was never
                // committed, and the live discussion may survive it.
                releaseReservation();
                throw e;
            } catch (AgentSetupException e) {
                releaseReservation();
                // Inheritance was asked for but supplied no key: say why, instead of
                // leaving the model with a bare "API key is required" it cannot act on.
                if (config.isInheritParentModel() && inheritedApiKey == null) {
                    String reason = parentProfile == null
                            ? "the parent agent's LLM configuration could not be read (see the server log)"
                            : "the parent agent has no vault-referenced key for provider '" + resolvedProvider + "'";
                    throw new AgentSetupException(e.getMessage() + " — nothing was inherited: " + reason);
                }
                throw e;
            } finally {
                // The agent is deployed (and counted) or setup failed: either way the
                // reserved slot is no longer pending.
                if (releaseGate != null) {
                    releaseGate.run();
                }
            }
            String agentId = result.agentId();
            AfterCreate outcome = afterCreate != null ? afterCreate.apply(agentId) : AfterCreate.USE;
            if (outcome == AfterCreate.TORN_DOWN) {
                // The conversation ended while the agent was being set up, possibly after
                // the end's own cleanup ran: torn down at once rather than left deployed.
                return "⚠️ This conversation ended while the sub-agent was being created, so it is torn down and not used.";
            }
            if (outcome == AfterCreate.LEFT_FOR_CLEANUP) {
                // Ended too, but the teardown had to be skipped: still deployed, and left to
                // the cleanup when this turn settles. Not used either way.
                return "⚠️ This conversation ended while the sub-agent was being created, so it is not used. It could not be "
                        + "torn down yet and is left for the conversation's cleanup.";
            }
            if (outcome == AfterCreate.UNCONFIRMED) {
                // Tracked by the caller (it belongs to this conversation until its end), but
                // not used: the conversation may have ended while it was created.
                if (Boolean.TRUE.equals(retain)) {
                    // Its durable flag already says retained: the set this conversation's
                    // unretain_agent and teardown_agent read must say so too.
                    retainedAgentIds.add(agentId);
                    return ("⚠️ Sub-agent %s was created and retained, but whether this conversation is still open could not be "
                            + "checked, so it was not used and no initial message was sent. Being retained, it outlives this "
                            + "conversation until it is torn down.").formatted(agentId);
                }
                return ("⚠️ Sub-agent %s was created, but whether this conversation is still open could not be checked, so it "
                        + "was not used and no initial message was sent. It stays with this conversation and is torn down when the "
                        + "conversation ends.").formatted(agentId);
            }
            if (liveDiscussion != null) {
                liveDiscussion.commitAgentCreation(agentId, Boolean.TRUE.equals(retain));
            }
            createdAgentIds.add(agentId);
            if (Boolean.TRUE.equals(retain)) {
                retainedAgentIds.add(agentId);
            }

            LOGGER.infof("[SUB-AGENT] Created sub-agent: name='%s', agentId='%s', parent='%s'",
                    prefixedName, agentId, parentAgentId);

            // --- Optional: send initial message ---
            String conversationId = null;
            String response = null;
            // Admitted only when there is a message to send: it holds the allowance for
            // the initial turn, so a parallel delegation of this turn cannot reuse it.
            // Never null: without a message there is nothing to hold (Hold.NONE).
            DelegationBudget.Hold hold = initialMessage != null && !initialMessage.isBlank() ? budget.admit() : DelegationBudget.Hold.NONE;
            OptionalDouble remaining = hold.allowance();
            if (initialMessage != null && !initialMessage.isBlank() && remaining.isPresent() && !(remaining.getAsDouble() > 0.0)) {
                hold.release();
                // The sub-agent exists; its first turn would spend past the creating
                // conversation's ceiling, so it is not sent.
                response = hold.storeUnavailable()
                        ? "[Initial message not sent: the delegation's budget could not be recorded]"
                        : "[Initial message not sent: this conversation's cost ceiling is reached]";
            } else if (initialMessage != null && !initialMessage.isBlank()) {
                boolean charged = false;
                // The new conversation's total as last read (after its start turn), or NaN:
                // spent even when the settlement read fails.
                double knownCost = Double.NaN;
                OptionalDouble messageAllowance = remaining;
                try {
                    // The creating conversation's remaining allowance holds the sub-agent's
                    // first turn (and its start), as for converse_with_agent.
                    Map<String, Context> ceilingContext = new HashMap<>();
                    DelegationBudget.addCeiling(ceilingContext, remaining);
                    hold.mark(ceilingContext);
                    ceilingContext.put(CONTEXT_OPENED_BY_AGENT, new Context(Context.ContextType.string, "true"));
                    // What the sub-agent inherits from this turn; the message turn below
                    // copies this context, so it rides on both.
                    handOverContext.forEach(ceilingContext::putIfAbsent);
                    if (peerOrigin.getAsBoolean()) {
                        // As converse_with_agent: a peer's sub-agent gets no document library.
                        ceilingContext.put(A2AConversations.CONTEXT_PEER, new Context(Context.ContextType.string, "true"));
                    }
                    ConversationResult convResult;
                    try {
                        convResult = conversationService.startConversation(
                                DEFAULT_ENV, agentId, userId, ceilingContext);
                    } catch (Exception startFailure) {
                        // No conversation id to read the start turn's spend from: a failure
                        // after the start turn ran keeps the allowance held for this turn.
                        DelegationBudget.settleFailedStart(hold, remaining, startFailure);
                        charged = true;
                        throw startFailure;
                    }
                    conversationId = convResult.conversationId();
                    boolean calleeRecorded = hold.started(conversationId);

                    // One allowance for both turns: the start turn's spend is not handed to
                    // the message turn again.
                    if (remaining.isPresent()) {
                        DelegationBudget.Observed started = DelegationBudget.observe(conversationService, conversationId);
                        double startCost = started.cost();
                        if (Double.isNaN(startCost)) {
                            // Unreadable start spend: the message is not sent, nothing is
                            // charged, and the allowance stays held for the rest of this turn.
                            hold.keep(remaining.getAsDouble());
                            charged = true;
                            throw new IllegalStateException("what the sub-agent spent starting could not be read");
                        }
                        knownCost = startCost;
                        if (started.awaitingHuman()) {
                            // The start turn paused for approval: the message is not sent,
                            // and the pause is reported (below) — also when the start used up
                            // the whole allowance. The rest stays held: it can be resumed.
                            DelegationBudget.settlePaused(budget, hold, startCost, remaining);
                            charged = true;
                            throw new IConversationService.ConversationAwaitingApprovalException(
                                    "the sub-agent's start turn is awaiting approval");
                        }
                        if (!calleeRecorded) {
                            // As converse_with_agent: no message, and the start turn's spend
                            // charged.
                            hold.charge(budget, startCost);
                            hold.finish(startCost);
                            charged = true;
                            throw new IllegalStateException("the sub-agent's budget could not be recorded, so the message was not sent");
                        }
                        messageAllowance = DelegationBudget.remainderAfter(remaining, startCost);
                        if (!(messageAllowance.getAsDouble() > 0.0)) {
                            hold.charge(budget, startCost);
                            hold.finish(startCost);
                            charged = true;
                            throw new IllegalStateException("this conversation's cost ceiling was reached while the sub-agent started");
                        }
                    }

                    InputData inputData = new InputData();
                    inputData.setInput(initialMessage);
                    if (!ceilingContext.isEmpty()) {
                        Map<String, Context> messageContext = new HashMap<>(ceilingContext);
                        DelegationBudget.addCeiling(messageContext, messageAllowance);
                        inputData.setContext(messageContext);
                        // Somebody may join the discussion between the start and this message:
                        // the turn is then not run on what the start loaded for its user alone.
                        String discussionId = DiscussionAudience.idOf(messageContext);
                        inputData.setHistoryAudience(discussionId == null ? null : Set.of(discussionId));
                    }

                    CompletableFuture<SimpleConversationMemorySnapshot> responseFuture = new CompletableFuture<>();
                    final AtomicBoolean skipped = new AtomicBoolean();

                    // Finding H7: a busy-skip (onSkipped, e.g. IN_PROGRESS) must NOT be
                    // treated as a fresh response — the default onSkipped→onComplete would
                    // report the PREVIOUS turn's output as the "Initial response".
                    // Flag the skip and discriminate below (busy vs not-active).
                    hold.messageSent();
                    conversationService.say(DEFAULT_ENV, agentId, conversationId,
                            false, true, null, inputData, false,
                            new IConversationService.ConversationResponseHandler() {
                                @Override
                                public void onComplete(SimpleConversationMemorySnapshot snapshot) {
                                    responseFuture.complete(snapshot);
                                }

                                @Override
                                public void onSkipped(SimpleConversationMemorySnapshot snapshot) {
                                    skipped.set(true);
                                    responseFuture.complete(snapshot);
                                }
                            });

                    var snapshot = responseFuture.get(60, TimeUnit.SECONDS);
                    // Charge-back: the new conversation's whole spend so far is this
                    // tool's doing.
                    double spent = DelegationBudget.spentSince(0.0, snapshot);
                    if (snapshot != null && (snapshot.getConversationState() == ConversationState.AWAITING_HUMAN
                            || TurnNotStored.mayHaveBeenStored(snapshot.getError()))) {
                        // Paused for approval, not finished: a reviewer can resume the turn
                        // within the allowance it was handed, so the rest stays held. The
                        // same for a turn whose write was never confirmed: it may have been
                        // stored paused (its snapshot reads ERROR either way), so it is
                        // settled as a pause would be (as converse_with_agent does).
                        DelegationBudget.settlePaused(budget, hold, spent, remaining);
                    } else {
                        hold.charge(budget, spent);
                        hold.finish(spent);
                    }
                    charged = true;
                    // Finding 25: a sub-agent that pauses for approval on its first
                    // message must report the pending approval, not "[no response]".
                    if (skipped.get() && refusedForAudience(snapshot)) {
                        // Refused when its turn came up, as say() refuses it at once: neither
                        // busy nor worth a retry in this conversation.
                        response = NOT_FOR_AUDIENCE;
                    } else if (snapshot != null && snapshot.getConversationState() == ConversationState.AWAITING_HUMAN) {
                        response = "PAUSED_FOR_APPROVAL: the sub-agent's conversation " + conversationId
                                + " requires human approval before it can continue. A reviewer must decide via "
                                + "POST /agents/" + conversationId + "/resume." + toolPauseSuffix(snapshot);
                    } else if (skipped.get()) {
                        // Finding H7: the initial message was dropped without being
                        // processed (busy or no longer active) — report accurately
                        // instead of returning the stale previous-turn output.
                        var state = snapshot != null ? snapshot.getConversationState() : null;
                        if (state == ConversationState.ENDED
                                || state == ConversationState.EXECUTION_INTERRUPTED) {
                            response = "[Sub-agent conversation " + conversationId + " is no longer active (state: "
                                    + state + "); initial message not delivered]";
                        } else {
                            response = "[Sub-agent conversation " + conversationId + " is busy processing another turn; "
                                    + "initial message not delivered — retry shortly]";
                        }
                    } else if (snapshot != null && TurnNotStored.isNotStored(snapshot.getError())) {
                        // Ran but not stored in the sub-agent's conversation: never a reply.
                        response = "[Initial message storage problem: " + TurnNotStored.userMessage(snapshot.getError()) + "]";
                    } else {
                        response = extractResponse(snapshot);
                    }
                } catch (IConversationService.ConversationAwaitingApprovalException e) {
                    if (!charged) {
                        DelegationBudget.settleUnfinished(budget, hold, conversationService, conversationId, 0.0, knownCost, remaining, false);
                    }
                    response = "PAUSED_FOR_APPROVAL: the sub-agent's conversation " + conversationId
                            + " is awaiting human approval; a reviewer must decide via POST /agents/"
                            + conversationId + "/resume before it can continue.";
                } catch (Exception e) {
                    boolean cutOff = conversationId != null && (e instanceof InterruptedException || Thread.currentThread().isInterrupted());
                    // As converse_with_agent: a call that is cut off leaves the accounting to
                    // the stored allowance.
                    if (!charged && !(cutOff && hold.abandon())) {
                        // The start turn may have run (and spent) before the message failed;
                        // a timed-out message may still be spending.
                        // The original allowance: the observed spend already includes the start turn.
                        DelegationBudget.settleUnfinished(budget, hold, conversationService, conversationId, 0.0, knownCost, remaining,
                                e instanceof TimeoutException || e instanceof InterruptedException);
                    }
                    if (e instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }
                    LOGGER.warnf("[SUB-AGENT] Initial message failed for agent '%s': %s",
                            agentId, e.getMessage());
                    response = e instanceof IConversationService.ConversationHistoryAudienceException
                            ? NOT_FOR_AUDIENCE
                            : "[Initial message failed: " + ResolvedCredentials.redactFailure(e, e.getMessage()) + "]";
                }
            }

            // --- Build result string ---
            var sb = new StringBuilder();
            sb.append("✅ Sub-agent created successfully!\n");
            sb.append("• Agent ID: ").append(agentId).append("\n");
            sb.append("• Name: ").append(prefixedName).append("\n");
            if (result.provider() != null) {
                sb.append("• Provider: ").append(result.provider()).append("\n");
            }
            if (result.model() != null) {
                sb.append("• Model: ").append(result.model()).append("\n");
            }
            if (conversationId != null) {
                sb.append("• Conversation ID: ").append(conversationId).append("\n");
            }
            if (response != null) {
                sb.append("• Initial response: ").append(response).append("\n");
            }
            if (Boolean.TRUE.equals(retain)) {
                sb.append("• Lifecycle: retained (will not be auto-deleted)\n");
            }

            return sb.toString();

        } catch (AgentSetupException e) {
            LOGGER.errorf("[SUB-AGENT] Failed to create sub-agent: %s", e.getMessage());
            return "❌ Failed to create sub-agent: " + e.getMessage();
        } catch (Exception e) {
            LOGGER.errorf("[SUB-AGENT] Unexpected error creating sub-agent: %s", e.getMessage());
            return "❌ Unexpected error: " + e.getMessage();
        }
    }

    /**
     * The provenance stamped on the created agent, with the retain flag: an end
     * that finds the agent by its origin keeps a retained one even when the turn
     * that created it was never stored.
     */
    private DynamicOrigin origin(boolean retained) {
        var origin = new DynamicOrigin(parentAgentId, callerConversationId, groupConversationId, userId);
        origin.setRetained(retained);
        return origin;
    }

    /**
     * Extracts the human-readable text from a conversation memory snapshot.
     * Delegates to shared utility.
     */
    private String extractResponse(SimpleConversationMemorySnapshot snapshot) {
        return ConversationOutputExtractor.extractResponse(snapshot);
    }

    private static boolean refusedForAudience(SimpleConversationMemorySnapshot snapshot) {
        return snapshot != null && snapshot.getError() != null
                && TurnError.HISTORY_NOT_FOR_AUDIENCE.equals(snapshot.getError().code());
    }

    /**
     * Task 13 (additive): for a TOOL_CALL pause, a suffix naming the pause type and
     * the gated tool NAMES (names ONLY — never arguments, raw or redacted). Empty
     * for a RULE pause so the existing message shape is preserved.
     */
    private String toolPauseSuffix(SimpleConversationMemorySnapshot snapshot) {
        if (snapshot == null || !"TOOL_CALL".equals(snapshot.getHitlPauseType())) {
            return "";
        }
        var suffix = new StringBuilder(" pauseType=TOOL_CALL.");
        var batch = snapshot.getHitlPendingToolCalls();
        if (batch != null && batch.getCalls() != null) {
            var toolNames = batch.getCalls().stream()
                    .map(PendingToolCallBatch.PendingToolCall::getToolName)
                    .filter(Objects::nonNull)
                    .toList();
            if (!toolNames.isEmpty()) {
                suffix.append(" Gated tools: ").append(String.join(", ", toolNames)).append('.');
            }
        }
        return suffix.toString();
    }
}
