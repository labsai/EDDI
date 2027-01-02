/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.setup;

import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.rules.IRestRuleSetStore;
import ai.labs.eddi.configs.parser.IRestParserStore;
import ai.labs.eddi.configs.parser.model.ParserConfiguration;
import ai.labs.eddi.configs.rules.model.RuleSetConfiguration;
import ai.labs.eddi.configs.rules.model.RuleGroupConfiguration;
import ai.labs.eddi.configs.rules.model.RuleConditionConfiguration;
import ai.labs.eddi.configs.rules.model.RuleConfiguration;
import ai.labs.eddi.configs.apicalls.model.ApiCallsConfiguration;
import ai.labs.eddi.configs.apicalls.model.OutputBuildingInstruction;
import ai.labs.eddi.configs.apicalls.model.PostResponse;
import ai.labs.eddi.configs.apicalls.model.QuickRepliesBuildingInstruction;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.IRestAgentStore;
import ai.labs.eddi.configs.llm.ILlmStore;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.IRestDocumentDescriptorStore;
import ai.labs.eddi.configs.hitl.HitlConfigValidation;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.apicalls.IRestApiCallsStore;
import ai.labs.eddi.configs.mcpcalls.IRestMcpCallsStore;
import ai.labs.eddi.configs.mcpcalls.model.McpCallsConfiguration;
import ai.labs.eddi.configs.patch.PatchInstruction;
import ai.labs.eddi.configs.llm.IRestLlmStore;
import ai.labs.eddi.configs.output.IRestOutputStore;
import ai.labs.eddi.configs.output.model.OutputConfiguration;
import ai.labs.eddi.configs.output.model.OutputConfigurationSet;
import ai.labs.eddi.configs.workflows.IRestWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.engine.api.IRestAgentAdministration;
import ai.labs.eddi.engine.httpclient.OutboundTargetPolicy;
import ai.labs.eddi.engine.mcp.McpApiToolBuilder;
import ai.labs.eddi.engine.mcp.OpenApiSpecFetcher;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.model.DeploymentFailure;
import ai.labs.eddi.engine.security.spaces.DescriptorAccess;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.runtime.client.factory.IRestInterfaceFactory;
import ai.labs.eddi.engine.runtime.client.factory.RestInterfaceFactory;
import ai.labs.eddi.engine.tenancy.QuotaRefusal;
import ai.labs.eddi.modules.llm.impl.builder.OpenAiCompatibleEndpoint;
import ai.labs.eddi.modules.llm.impl.builder.OpenAiCompatibleProvider;
import ai.labs.eddi.modules.llm.impl.builder.OpenAiCompatibleProviders;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.UrlValidationUtils;
import ai.labs.eddi.modules.output.model.types.TextOutputItem;
import ai.labs.eddi.modules.templating.TemplateEscaping;
import ai.labs.eddi.secrets.AutoVaultedSecrets;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultGrantGate;
import ai.labs.eddi.secrets.VaultGrantService;
import ai.labs.eddi.secrets.CredentialPlacement;
import ai.labs.eddi.secrets.VaultDataPlacement;
import ai.labs.eddi.secrets.VaultHostAllowlist;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import ai.labs.eddi.utils.LogSanitizer;
import io.micrometer.core.instrument.Metrics;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.net.URI;
import java.time.Instant;
import java.util.*;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.JsonProcessingException;

/**
 * Service that encapsulates the business logic for setting up EDDI agents. Used
 * by both the MCP {@code setup_agent}/{@code create_api_agent} tools and the
 * REST {@code POST /administration/agents/setup*} endpoints.
 *
 * <p>
 * This replaces the former monolithic approach where all logic lived inside MCP
 * {@code @Tool} annotated methods.
 * </p>
 *
 * @author ginccc
 */
@ApplicationScoped
public class AgentSetupService {

    private static final Logger LOGGER = Logger.getLogger(AgentSetupService.class);

    private final IRestInterfaceFactory restInterfaceFactory;
    private final IRestAgentAdministration agentAdmin;
    private final ISecretProvider secretProvider;
    private final String ollamaDefaultBaseUrl;

    /**
     * Whether a wizard-created agent should log full LLM prompts and completions.
     * <p>
     * Defaults to {@code false}: {@code logRequests}/{@code logResponses} make
     * {@code ObservableChatModel} write conversation content — user input, system
     * prompt, model output — to the application log, and hardcoding them to
     * {@code true} gave every agent this wizard has ever created that behaviour
     * with no opt-out. Content logging is a debugging choice, not a default, so it
     * belongs in configuration: flip
     * {@code eddi.setup.llm.log-conversation-content=true} to have the wizard emit
     * the noisy variant, or edit the two parameters on the generated LLM config in
     * the Manager at any time.
     * <p>
     * Field-injected rather than a constructor parameter so that a directly
     * constructed instance (tests, non-CDI callers) gets the safe default.
     */
    @Inject
    @ConfigProperty(name = "eddi.setup.llm.log-conversation-content", defaultValue = "false")
    boolean logConversationContent;

    /**
     * Whether the LLM configurations this service writes turn content logging on
     * ({@link #logConversationContent}).
     */
    public boolean logsConversationContent() {
        return logConversationContent;
    }

    /**
     * {@link #vaultKeyReuse} value: reuse a vault entry that already holds the same
     * value.
     */
    static final String VAULT_KEY_REUSE_CHECKSUM = "checksum";

    /** {@link #vaultKeyReuse} value: always vault a fresh, uniquely named entry. */
    static final String VAULT_KEY_REUSE_NEVER = "never";

    /**
     * What setup does when it is handed a <b>plaintext</b> API key that the vault
     * already holds under some key name.
     * <ul>
     * <li>{@code checksum} (default) — reuse that entry and reference it, so
     * provisioning ten agents with one provider key leaves one secret in the vault
     * rather than ten copies of it. Matching is by the SHA-256 checksum the vault
     * already stores per entry, so no stored plaintext is decrypted to make the
     * decision, and only unrestricted entries ({@code allowedAgents} unset or
     * {@code ["*"]}) are candidates — reusing a narrowly granted secret would hand
     * the new agent a reference that {@code VaultGrantGate} rejects at deploy
     * time.</li>
     * <li>{@code never} — restores the pre-6.3 behaviour: every setup writes its
     * own {@code setup.<agent>.<timestamp>-<random>.apiKey} entry.</li>
     * </ul>
     * Neither value affects an {@code apiKey} that is already a
     * {@code ${vault:...}} reference (always used as-is) or a request carrying an
     * explicit {@code vaultKeyName} (always honoured) — those are caller decisions,
     * not defaults.
     * <p>
     * Field-injected for the same reason as {@link #logConversationContent}: a
     * directly constructed instance gets the default.
     */
    @Inject
    @ConfigProperty(name = "eddi.setup.vault-key-reuse", defaultValue = VAULT_KEY_REUSE_CHECKSUM)
    String vaultKeyReuse = VAULT_KEY_REUSE_CHECKSUM;

    /**
     * {@code eddi.vault.grant-enforcement}: under {@code enforce} a secret this
     * service cannot restrict to a destination is refused rather than stored open —
     * see {@link #allowedHostsFor}. Field-injected like {@link #vaultKeyReuse}; a
     * directly constructed instance gets the shipped default.
     */
    @Inject
    @ConfigProperty(name = "eddi.vault.grant-enforcement", defaultValue = VaultGrantGate.DEFAULT_MODE_NAME)
    String grantEnforcement = VaultGrantGate.DEFAULT_MODE_NAME;

    /**
     * Cache invalidation for secrets this service writes, exactly as
     * {@code RestSecretStore} does after its own store.
     * <p>
     * It matters most on <em>creation</em>, which is counter-intuitive enough that
     * {@code RestSecretStore} spells it out: a model may already be cached having
     * resolved the reference to nothing and kept the literal {@code ${vault:...}}
     * string as its API key. This service deliberately accepts such dangling
     * references (it warns rather than refusing), so it is precisely the path that
     * later fills one in — and without invalidating, every agent already pointing
     * at that name keeps its broken cached model until the model cache expires.
     * <p>
     * Field-injected for the same reason as {@link #logConversationContent}: a
     * directly constructed instance (tests, non-CDI callers) simply has none, and
     * {@link #storeSecret} null-checks rather than requiring every call site to
     * wire a resolver it does not otherwise need.
     */
    @Inject
    SecretResolver secretResolver;

    /**
     * The streaming backstop written into generated LLM tasks: the engine default
     * ({@code StreamingLegacyChatExecutor}), stated explicitly.
     */
    static final int STREAMING_BACKSTOP_SECONDS = 120;

    /**
     * In-process stores {@link #resolveParentLlmProfile} reads through.
     * Field-injected for the same reason as {@link #secretResolver}: a directly
     * constructed instance (tests, non-CDI callers) has none and falls back to the
     * REST stores.
     */
    @Inject
    IAgentStore agentStore;

    /**
     * Moves the agent's descriptor onto the version the in-process
     * {@code dynamicOrigin} stamp writes, which no JAX-RS filter sees. Without it
     * (a directly constructed instance) a sub-agent setup fails and rolls back.
     */
    @Inject
    IDocumentDescriptorStore documentDescriptorStore;

    @Inject
    IWorkflowStore workflowStore;

    @Inject
    ILlmStore llmStore;

    /**
     * The grant check a deploy runs, and the audited append that settles it — for
     * {@code grantReferencedSecrets}. Field-injected so the constructor and its
     * many test call sites stay as they are; a directly constructed instance
     * (tests) without them simply grants nothing.
     */
    @Inject
    VaultGrantGate vaultGrantGate;

    @Inject
    VaultGrantService vaultGrantService;

    /** Who is calling: the flag is for administrators only. */
    @Inject
    ResourceAccessGuard resourceAccessGuard;

    /**
     * {@code eddi.security.ssrf-protection.enabled} for {@code llmBaseUrl} and the
     * OpenAPI spec location. Field-injected like the collaborators above; a
     * directly constructed instance (tests) has neither and validates as with
     * protection off.
     */
    @Inject
    OutboundTargetPolicy targetPolicy;

    @Inject
    OpenApiSpecFetcher specFetcher;

    /**
     * Strict parse, same reasoning as {@code VaultGrantGate.Mode.parseStrict}: an
     * unrecognised value fails startup rather than degrading. The degraded
     * behaviour here would be "no reuse" — exactly the vault growth this setting
     * exists to prevent, with every visible sign saying it is on. Runs only under
     * CDI; a directly constructed instance (tests) keeps the default.
     */
    @PostConstruct
    void validateVaultKeyReuse() {
        if (!VAULT_KEY_REUSE_CHECKSUM.equalsIgnoreCase(vaultKeyReuse) && !VAULT_KEY_REUSE_NEVER.equalsIgnoreCase(vaultKeyReuse)) {
            throw new IllegalArgumentException("Unknown eddi.setup.vault-key-reuse value '" + vaultKeyReuse + "'. Valid values: "
                    + VAULT_KEY_REUSE_CHECKSUM + ", " + VAULT_KEY_REUSE_NEVER);
        }
    }

    @Inject
    public AgentSetupService(IRestInterfaceFactory restInterfaceFactory, IRestAgentAdministration agentAdmin,
            ISecretProvider secretProvider,
            @ConfigProperty(name = "eddi.ollama.default-base-url", defaultValue = "http://localhost:11434") String ollamaDefaultBaseUrl) {
        this.restInterfaceFactory = restInterfaceFactory;
        this.agentAdmin = agentAdmin;
        this.secretProvider = secretProvider;
        this.ollamaDefaultBaseUrl = ollamaDefaultBaseUrl;
    }

    /**
     * Create a fully configured and optionally deployed agent: parser, behaviour
     * rules, LLM config, optional MCP calls and output set, workflow and agent, in
     * one call.
     *
     * @param request
     *            the setup parameters
     * @return result with created resource IDs
     * @throws AgentSetupException
     *             if the setup fails
     */
    public SetupResult setupAgent(SetupAgentRequest request) throws AgentSetupException {
        return setupAgent(request, null);
    }

    /**
     * {@link #setupAgent(SetupAgentRequest)} for {@code create_sub_agent}: stamps
     * {@code dynamicOrigin} on the agent's first version, which is what
     * {@code teardown_agent} later requires before it will delete anything.
     * <p>
     * A separate overload rather than a field on {@link SetupAgentRequest}, which
     * is a REST and MCP body: the marker must be something only the engine can
     * write.
     *
     * @param dynamicOrigin
     *            provenance to record, or {@code null} for an agent a person
     *            created
     */
    public SetupResult setupAgent(SetupAgentRequest request, AgentConfiguration.DynamicOrigin dynamicOrigin) throws AgentSetupException {
        // Validate required params
        requireAdminForGrants(request.grantReferencedSecrets());
        validateNameAndPrompt(request.agentName(), request.systemPrompt());
        rejectUnprovisionableProvider(request.provider());
        requireSelfHostedEndpoint(request.provider(), request.model(), request.baseUrl(), "baseUrl");
        if (OpenAiCompatibleEndpoint.isType(request.provider())) {
            // Same policy the LLM builders apply to a base URL later (protection off by
            // default, so an in-cluster address passes), refused here before anything
            // exists.
            try {
                OutboundTargetPolicy.orPermissive(targetPolicy).validateUrl(request.baseUrl().trim());
            } catch (IllegalArgumentException e) {
                throw new AgentSetupException("baseUrl refused: " + e.getMessage(), e);
            }
        }
        boolean isLocalLLM = isLocalLlmProvider(request.provider());
        // vaultKeyName alone is enough: it names a key the vault already holds, which
        // is the whole point of provisioning a second agent against an existing one.
        if (!isLocalLLM && isNullOrBlank(request.apiKey()) && isNullOrBlank(request.vaultKeyName())) {
            throw new AgentSetupException(
                    "API key is required for cloud LLM providers (anthropic, openai, gemini, xai, deepseek, ...) — pass apiKey, or vaultKeyName to reuse a key "
                            + "already in the vault. Local and self-hosted providers (ollama, jlama, openai-compatible) need none");
        }
        // Validate the HITL config HERE, before a single resource exists — same
        // reasoning as createApiAgent: AgentStore.create validates it too, but only
        // at step 7, and a bad pattern would otherwise surface after the parser,
        // behaviour, LLM and workflow had all been created, leaving every one of
        // them orphaned.
        try {
            HitlConfigValidation.validate(request.hitlConfig());
        } catch (IllegalArgumentException e) {
            throw new AgentSetupException("Invalid hitlConfig: " + e.getMessage(), e);
        }
        validateMcpServerUrls(request.mcpServerUrls());

        var params = resolveParamsValidated(request.provider(), request.model(), request.deploy(), request.environment());
        boolean toolsEnabled = request.enableBuiltInTools() != null && request.enableBuiltInTools();
        boolean quickReplies = request.enableQuickReplies() != null && request.enableQuickReplies();
        boolean sentiment = request.enableSentimentAnalysis() != null && request.enableSentimentAnalysis();
        String promptResponseJson = buildPromptResponseJson(quickReplies, sentiment);

        var createdResources = new LinkedHashMap<String, Object>();
        // Always the live writer: this path has no dry run. Written through it anyway,
        // so every document is created, recorded for rollback and named by the same
        // code createApiAgent uses.
        ResourceWriter writer = writerFor(false);

        // --- Step 0: Resolve the API key against the vault ---
        // Outside the try, for the same reason the HITL config is validated above: an
        // unusable vaultKeyName (missing, or holding a different value) has to fail
        // while rollback still has nothing to undo, not after a parser, a ruleset and
        // a workflow already exist. Outside also keeps the message intact — a caller
        // reading a 400 wants "vaultKeyName 'x' does not exist", not that sentence
        // wrapped in "Failed to set up agent".
        String llmEndpoint = "ollama".equals(params.providerType) && isNullOrBlank(request.baseUrl()) ? ollamaDefaultBaseUrl : request.baseUrl();
        String effectiveApiKey = writer.vaultApiKey(request.apiKey(), request.agentName(), request.vaultKeyName(), createdResources,
                new HostRule(request.allowedHosts(), SetupSecretHosts.forLlm(params.providerType, llmEndpoint), "apiKey"));

        try {
            // --- Step 1: Create Parser ---
            var parserConfig = createParserConfig();
            String parserLocation = writer.createDescribed(createdResources, "parserLocation", PARSER_PREFIX,
                    () -> getRestStore(IRestParserStore.class).createParser(parserConfig), request.agentName());

            // --- Step 2: Create Behavior Rules ---
            var behaviorConfig = createBehaviorConfig();
            String behaviorLocation = writer.createDescribed(createdResources, "behaviorLocation", RULES_PREFIX,
                    () -> getRestStore(IRestRuleSetStore.class).createRuleSet(behaviorConfig), request.agentName());

            // --- Step 3: Create LLM Configuration ---
            var llmConfig = createLlmConfig(params.providerType, params.modelId, effectiveApiKey, request.systemPrompt(), toolsEnabled,
                    request.builtInToolsWhitelist(), request.baseUrl(), promptResponseJson, quickReplies, sentiment, null);
            String langchainLocation = writer.createDescribed(createdResources, "langchainLocation", LLM_PREFIX,
                    () -> getRestStore(IRestLlmStore.class).createLlm(llmConfig), request.agentName());

            // --- Step 4: Create MCP Calls Configurations (if MCP server URLs provided) ---
            List<String> mcpCallsLocations = createMcpCallsResources(writer, request.mcpServerUrls(), request.agentName(), createdResources,
                    new ArrayList<>());

            // --- Step 5: Create Output Set (if intro message provided) ---
            String outputLocation = null;
            if (request.introMessage() != null && !request.introMessage().isBlank()) {
                var outputConfig = createOutputConfig(request.introMessage());
                outputLocation = writer.createDescribed(createdResources, "outputLocation", OUTPUT_PREFIX,
                        () -> getRestStore(IRestOutputStore.class).createOutputSet(outputConfig), request.agentName());
            }

            // --- Step 6: Create Workflow ---
            var workflowConfig = createWorkflowConfig(parserLocation, behaviorLocation, null, mcpCallsLocations, langchainLocation, outputLocation);
            String workflowLocation = writer.createDescribed(createdResources, "packageLocation", WORKFLOW_PREFIX,
                    () -> getRestStore(IRestWorkflowStore.class).createWorkflow(workflowConfig), request.agentName());

            // --- Step 7: Create Agent ---
            var agentConfig = new AgentConfiguration();
            agentConfig.setWorkflows(List.of(URI.create(workflowLocation)));
            // The gate is installed on v1 of the agent document. It has to be created
            // WITH the agent rather than PUT afterwards: an update writes version + 1 and
            // leaves the ungated v1 reachable by a redeploy, so a two-step provision would
            // ship an agent that can be returned to an ungated state.
            agentConfig.setHitlConfig(request.hitlConfig());
            // dynamicOrigin is NOT sent: the create endpoint drops it from every body,
            // since this POST travels the REST loopback like any client's. It is
            // stamped in-process below, as the version after the one just created,
            // and that marked version is the one deployed.
            String agentLocation = writer.createDescribed(createdResources, "agentLocation", AGENT_PREFIX,
                    () -> getRestStore(IRestAgentStore.class).createAgent(agentConfig), request.agentName());
            String agentId = extractIdFromLocation(agentLocation);
            int agentVersion = stampDynamicOrigin(writer, createdResources, agentLocation, agentId,
                    extractVersionFromLocation(agentLocation), dynamicOrigin);

            // --- Step 8: Deploy ---
            var resultBuilder = SetupResult.builder().action("setup_complete").agentId(agentId != null ? agentId : "unknown")
                    .agentName(request.agentName()).provider(params.providerType).model(params.modelId)
                    // So the next agent can be put on this same credential without the
                    // caller having to go digging for the generated key name.
                    .apiKeyVaultReference(vaultReferenceOrNull(effectiveApiKey));

            if (quickReplies)
                resultBuilder.quickRepliesEnabled(true);
            if (sentiment)
                resultBuilder.sentimentAnalysisEnabled(true);

            grantAndDeploy(resultBuilder, createdResources, params, agentId, agentVersion, request.grantReferencedSecrets());

            resultBuilder.resources(createdResources);
            return resultBuilder.build();

        } catch (Exception e) {
            // No separate AgentSetupException arm here, unlike createApiAgent: nothing
            // inside this try declares one, and every vault error is raised at step 0
            // above, outside it. A catch for an unreachable case is not symmetry.
            writer.rollback(createdResources, request.agentName(), e);
            throw AgentSetupInternalException.internalFailure("Failed to set up agent", e);
        }
    }

    /**
     * Records {@code create_sub_agent}'s provenance on the agent setup just
     * created, before it is deployed, and returns the version to deploy: the marked
     * one. Through the in-process store, never the REST body, which drops the field
     * for every caller.
     * <p>
     * The stamp writes a new version ({@link IAgentStore#stampDynamicOrigin}), so a
     * PUT that read the unmarked version is refused instead of erasing the marker.
     * That new version is recorded as the agent's creation receipt at once, so a
     * failure from here on rolls back the version that is current, and the agent's
     * descriptor is moved onto it as {@code DocumentDescriptorFilter} does for a
     * PUT: the in-process write passes no JAX-RS filter, and listings, version 0
     * and the deployment read the descriptor.
     * <p>
     * A failure throws, inside the setup's {@code try}, so the agent and everything
     * created before it are rolled back: an unmarked sub-agent would escape both
     * the caller's cap and its conversation's cleanup.
     */
    private int stampDynamicOrigin(ResourceWriter writer, Map<String, Object> createdResources, String agentLocation, String agentId,
                                   int agentVersion, AgentConfiguration.DynamicOrigin dynamicOrigin)
            throws Exception {
        if (dynamicOrigin == null) {
            return agentVersion;
        }
        if (agentStore == null || documentDescriptorStore == null || agentId == null) {
            throw new IllegalStateException("Cannot record the sub-agent's dynamicOrigin: "
                    + (agentId == null ? "the created agent's id is unknown" : "no in-process agent or descriptor store"));
        }
        int markedVersion = agentStore.stampDynamicOrigin(agentId, agentVersion, dynamicOrigin);
        writer.record(createdResources, "agentLocation", withVersion(agentLocation, markedVersion));
        DocumentDescriptor descriptor = documentDescriptorStore.readDescriptor(agentId, agentVersion);
        descriptor.setLastModifiedOn(new Date());
        descriptor.setResource(descriptor.getResource() != null ? URI.create(withVersion(descriptor.getResource().toString(), markedVersion)) : null);
        DescriptorAccess.rebuildIndex(descriptor);
        documentDescriptorStore.updateDescriptor(agentId, agentVersion, descriptor, ChangeKind.UPDATE);
        return markedVersion;
    }

    /**
     * The same resource location carrying {@code version}, as
     * {@code DocumentDescriptorFilter.createNewVersionOfResource} builds it.
     */
    static String withVersion(String location, int version) {
        return location.contains("version=")
                ? location.substring(0, location.lastIndexOf('=') + 1) + version
                : location + "?version=" + version;
    }

    /**
     * Whether no version of the agent is left, asked of the primary after its
     * rollback delete reported a failure. Only a definite "not found" counts: no
     * in-process store, or any other error, is treated as the agent surviving,
     * which keeps its dependencies.
     */
    private boolean agentIsGone(String agentId) {
        if (agentStore == null || agentId == null) {
            return false;
        }
        try {
            agentStore.getNewestVersionIncludingDeleted(agentId);
            return false;
        } catch (IResourceStore.ResourceNotFoundException e) {
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Best-effort compensating delete for a setup that failed part-way.
     * <p>
     * Setup creates six to eight documents across as many stores and has no
     * transaction. The failure path used to wrap-and-rethrow, leaving every
     * document created before the failing step orphaned — a parser, a ruleset, an
     * LLM config, MCP calls, an output set and a workflow, with nothing referencing
     * them and nothing to find them by. This path is LLM-reachable through
     * {@code create_sub_agent} and retryable, so a failure loop was unbounded
     * storage growth.
     * <p>
     * Reverse creation order, and every individual delete is isolated: a
     * compensating action must never mask the original failure, which is what the
     * caller actually needs to see.
     */
    void rollbackCreatedResources(Map<String, Object> createdResources, String agentName, Exception cause) {
        if (createdResources.isEmpty()) {
            return;
        }
        LOGGER.warnf("Agent setup for '%s' failed (%s) — rolling back %d already-created resource(s)",
                LogSanitizer.sanitize(agentName), LogSanitizer.sanitize(cause.getMessage()), createdResources.size());

        // Flattened, because not every recorded value is a scalar: createApiAgent
        // records its generated api-call locations as a List, and a String-only loop
        // silently left every one of those documents behind.
        //
        // Only the entries this invocation recorded as creation receipts (Location
        // headers): the map also carries result metadata, and some of it is copied
        // from the imported spec — httpCallsGroups is the operations' first tag — so
        // a tag spelled like "/agentstore/agents/{id}?version=1" selected an existing
        // agent for permanent deletion when a later step failed.
        var locations = new ArrayList<String>();
        for (Map.Entry<String, Object> entry : createdResources.entrySet()) {
            if (!isLocationKey(entry.getKey())) {
                continue;
            }
            Object value = entry.getValue();
            if (value instanceof String uri) {
                locations.add(uri);
            } else if (value instanceof Collection<?> many) {
                many.stream().filter(String.class::isInstance).map(String.class::cast).forEach(locations::add);
            }
        }
        Collections.reverse(locations);
        boolean agentSurvives = false;
        for (String uri : locations) {
            if (uri.isBlank()) {
                continue;
            }
            try {
                deleteCreatedResource(uri);
            } catch (Exception e) {
                LOGGER.warnf("Rollback could not delete '%s': %s — it is orphaned and must be removed manually",
                        LogSanitizer.sanitize(uri), LogSanitizer.sanitize(e.getMessage()));
                if (uri.contains("/agentstore/") && !agentIsGone(extractIdFromLocation(uri))) {
                    // The agent is created last, so it is deleted first. A refused delete
                    // (typically stale: another writer saved a newer version) means the
                    // agent survives, and that version may reference the workflow and the
                    // extension documents below. Their permanent deletes check only their
                    // own version, not who refers to them, so carrying on would leave a
                    // live agent pointing at deleted documents. An orphan is the
                    // recoverable failure of the two; stop here. A delete that did
                    // commit but answered with an error (a lost response) left no
                    // agent to protect, so that case carries on.
                    agentSurvives = true;
                    break;
                }
            }
        }
        if (agentSurvives) {
            LOGGER.warnf("Rollback for '%s' kept the dependent documents and the vaulted secret: the agent could not be deleted and may still "
                    + "reference them", LogSanitizer.sanitize(agentName));
            return;
        }

        // The auto-vaulted secret is created BEFORE the LLM document, so a later
        // failure would leave a unique setup.<name>.<timestamp>.apiKey behind and a
        // retry loop would grow the vault without bound. Only ever set for an entry
        // no other setup can be referencing — see vaultApiKey for when that holds.
        for (String registryKey : List.of(VAULTED_SECRET_KEY, VAULTED_API_AUTH_KEY)) {
            if (createdResources.get(registryKey) instanceof String keyName) {
                try {
                    secretProvider.delete(new SecretReference(SecretReference.DEFAULT_TENANT, keyName));
                } catch (Exception e) {
                    LOGGER.warnf("Rollback could not remove the auto-vaulted secret '%s': %s",
                            LogSanitizer.sanitize(keyName), LogSanitizer.sanitize(e.getMessage()));
                }
            }
        }
    }

    /**
     * {@code createdResources} key under which a secret vaulted by THIS invocation
     * is recorded, so rollback can remove it. Not a resource location, so
     * {@link #deleteCreatedResource} skips it — it is handled explicitly.
     */
    static final String VAULTED_SECRET_KEY = "vaultedSecretKeyName";

    /**
     * {@code createdResources} key for the {@code apiAuth} entry a
     * {@code createApiAgent} call vaulted, rolled back like
     * {@link #VAULTED_SECRET_KEY}.
     */
    static final String VAULTED_API_AUTH_KEY = "vaultedApiAuthKeyName";

    /**
     * Whether a {@code createdResources} key records Location headers of resources
     * this setup created — {@code parserLocation}, {@code httpCallsLocations},
     * {@code mcpCallsLocation_0} — rather than result metadata.
     */
    static boolean isLocationKey(String key) {
        return key != null && (key.endsWith("Location") || key.endsWith("Locations") || key.startsWith("mcpCallsLocation_"));
    }

    /**
     * Deletes one resource created during setup, dispatched by its Location URI.
     */
    private void deleteCreatedResource(String location) {
        String id = extractIdFromLocation(location);
        if (id == null) {
            return;
        }
        // Permanent, never cascading: these documents were created moments ago by
        // this very call and nothing else references them, so a soft delete would
        // leave the debris this rollback exists to remove — while a cascade could
        // reach resources it does not own.
        Integer version = extractVersionFromLocation(location);
        if (location.contains("/agentstore/")) {
            getRestStore(IRestAgentStore.class).deleteAgent(id, version, true, false);
        } else if (location.contains("/workflowstore/")) {
            getRestStore(IRestWorkflowStore.class).deleteWorkflow(id, version, true, false);
        } else if (location.contains("/llmstore/")) {
            getRestStore(IRestLlmStore.class).deleteLlm(id, version, true);
        } else if (location.contains("/mcpcallsstore/")) {
            getRestStore(IRestMcpCallsStore.class).deleteMcpCalls(id, version, true);
        } else if (location.contains("/outputstore/")) {
            getRestStore(IRestOutputStore.class).deleteOutputSet(id, version, true);
        } else if (location.contains("/rulestore/")) {
            getRestStore(IRestRuleSetStore.class).deleteRuleSet(id, version, true);
        } else if (location.contains("/parserstore/")) {
            getRestStore(IRestParserStore.class).deleteParser(id, version, true);
        } else if (location.contains("/apicallstore/")) {
            getRestStore(IRestApiCallsStore.class).deleteApiCalls(id, version, true);
        }
    }

    /** The injected spec fetcher, or the protection-off one outside CDI. */
    OpenApiSpecFetcher specFetcher() {
        return specFetcher != null ? specFetcher : OpenApiSpecFetcher.permissive();
    }

    /**
     * Create an API agent from an OpenAPI specification. Parses the spec, generates
     * ApiCalls configurations grouped by tag, and creates a fully deployed agent.
     *
     * @param request
     *            the API agent creation parameters
     * @return result with created resource IDs
     * @throws AgentSetupException
     *             if the setup fails
     */
    public SetupResult createApiAgent(CreateApiAgentRequest request) throws AgentSetupException {
        // Validate required params
        requireAdminForGrants(request.grantReferencedSecrets());
        validateNameAndPrompt(request.agentName(), request.systemPrompt());
        if (request.openApiSpec() == null || request.openApiSpec().isBlank()) {
            throw new AgentSetupException("OpenAPI spec is required");
        }
        rejectUnprovisionableProvider(request.provider());
        requireSelfHostedEndpoint(request.provider(), request.model(), request.llmBaseUrl(), "llmBaseUrl");
        boolean isLocalLLM = isLocalLlmProvider(request.provider());
        // See setupAgent: vaultKeyName alone names a key the vault already holds.
        if (!isLocalLLM && isNullOrBlank(request.apiKey()) && isNullOrBlank(request.vaultKeyName())) {
            throw new AgentSetupException(
                    "API key is required for cloud LLM providers — pass apiKey, or vaultKeyName to reuse a key already in the vault");
        }
        // The same target policy the LLM builders apply when the model is built:
        // with protection off (the default) a loopback or private address is fine —
        // it is precisely where a local LLM provider lives, the reason this field
        // exists — but never the cloud instance-metadata service; with
        // eddi.security.ssrf-protection.enabled only a public address or this
        // deployment's own origin passes.
        if (request.llmBaseUrl() != null && !request.llmBaseUrl().isBlank()) {
            if (!UrlValidationUtils.isValidHttpUrl(request.llmBaseUrl())) {
                throw new AgentSetupException("llmBaseUrl must be a valid http(s) URL");
            }
            try {
                OutboundTargetPolicy.orPermissive(targetPolicy).validateUrl(request.llmBaseUrl());
            } catch (IllegalArgumentException e) {
                throw new AgentSetupException("llmBaseUrl refused: " + e.getMessage(), e);
            }
        }
        // Validate the HITL config HERE, before a single resource exists.
        // AgentStore.create validates it too, but only at step 7 — so an unusable
        // approval pattern would surface after the apicalls, parser, behaviour, LLM
        // and workflow had all been created, leaving every one of them orphaned.
        // The caller gets the same actionable message either way; only the debris
        // differs.
        try {
            HitlConfigValidation.validate(request.hitlConfig());
        } catch (IllegalArgumentException e) {
            throw new AgentSetupException("Invalid hitlConfig: " + e.getMessage(), e);
        }
        validateMcpServerUrls(request.mcpServerUrls());
        // Same up-front reasoning as hitlConfig: an out-of-range value must fail
        // before the first resource exists, not after six of them do.
        validateMaxToolIterations(request.maxToolIterations());
        requireCredentialHeader(request.apiAuth(), request.apiAuthHeader(), request.allowedHosts());

        var params = resolveParamsValidated(request.provider(), request.model(), request.deploy(), request.environment());
        var createdResources = new LinkedHashMap<String, Object>();

        // --- Step 0a: Parse the OpenAPI spec ---
        // Before the vault, deliberately. Parsing creates nothing, so ordering it
        // first means an unparseable spec — the likeliest way this call fails — never
        // reaches the vault at all, rather than relying on rollback to remove a secret
        // it should not have written. Key resolution still precedes every store call.
        McpApiToolBuilder.ApiBuildResult buildResult;
        try {
            buildResult = McpApiToolBuilder.parseAndBuild(request.openApiSpec(), request.endpoints(), request.apiBaseUrl(), request.apiAuth(),
                    request.apiAuthHeader(), specFetcher());
        } catch (IllegalArgumentException e) {
            throw new AgentSetupException("OpenAPI parsing failed: " + e.getMessage(), e);
        }

        // Generate-only: the configurations below are built exactly as for a real
        // setup; every write goes through the writer, which a dry run replaces with
        // one that writes nothing (see ResourceWriter).
        ResourceWriter writer = writerFor(Boolean.TRUE.equals(request.dryRun()));

        // --- Step 0b: Resolve the API key against the vault ---
        // Outside the try, so an unusable vaultKeyName fails while rollback still has
        // nothing to undo and its message reaches the caller unwrapped. See setupAgent
        // for the full note.
        String llmEndpoint = "ollama".equals(params.providerType) && isNullOrBlank(request.llmBaseUrl())
                ? ollamaDefaultBaseUrl
                : request.llmBaseUrl();
        String effectiveApiKey = writer.vaultApiKey(request.apiKey(), request.agentName(), request.vaultKeyName(), createdResources,
                new HostRule(request.allowedHosts(), SetupSecretHosts.forLlm(params.providerType, llmEndpoint), "apiKey"));

        try {

            // --- Step 1: Vault a plaintext apiAuth ---
            // Inside the try, so a failure here rolls back the apiKey entry vaulted just
            // above. The spec was parsed with the value as given (to fail an unparseable
            // spec before anything is written); when the value is vaulted it is parsed
            // again, so the generated headers carry the reference and never the
            // plaintext.
            // Its destination is the API the generated httpcalls call, not the LLM.
            var apiTargets = buildResult.configsByGroup().values().stream().map(ApiCallsConfiguration::getTargetServerUrl).toList();
            String effectiveApiAuth = writer.vaultApiAuth(request.apiAuth(), request.agentName(), createdResources,
                    new HostRule(apiAuthRequestedHosts(request.allowedHosts()), SetupSecretHosts.forUrls(apiTargets), "apiAuth"));
            if (!Objects.equals(effectiveApiAuth, request.apiAuth())) {
                buildResult = McpApiToolBuilder.parseAndBuild(request.openApiSpec(), request.endpoints(), request.apiBaseUrl(), effectiveApiAuth,
                        request.apiAuthHeader(), specFetcher());
            }
            markGenerated(buildResult, effectiveApiAuth, request.apiAuthHeader());

            // --- Step 2: Create ApiCalls resources (one per group) ---
            var httpCallsLocations = new ArrayList<String>();
            var groupNames = new ArrayList<String>();
            // Registered before the loop, so a later createApiCalls failure still leaves
            // the earlier locations visible to rollback.
            createdResources.put("httpCallsGroups", groupNames);
            writer.record(createdResources, "httpCallsLocations", httpCallsLocations);
            for (var entry : buildResult.configsByGroup().entrySet()) {
                String groupName = entry.getKey();
                var config = entry.getValue();
                String httpCallsLocation = writer.create(APICALLS_PREFIX,
                        () -> getRestStore(IRestApiCallsStore.class).createApiCalls(config));
                httpCallsLocations.add(httpCallsLocation);
                groupNames.add(groupName);

                writer.describe(httpCallsLocation, request.agentName() + " - " + groupName);
            }
            // Filter entries that matched nothing were silently ignored — report them.
            if (!buildResult.unmatchedEndpoints().isEmpty()) {
                createdResources.put("unmatchedEndpoints", buildResult.unmatchedEndpoints());
            }
            // Operations the filter selected but that need an input a generated tool
            // cannot send (e.g. a body type other than JSON or plain text). They were
            // skipped, not generated half-working — report them so the caller can
            // refuse to proceed instead of finding out at the first call.
            if (!buildResult.unusableEndpoints().isEmpty()) {
                createdResources.put("unusableEndpoints", buildResult.unusableEndpoints());
            }

            // --- Step 3: Create Parser ---
            var parserConfig = createParserConfig();
            String parserLocation = writer.createDescribed(createdResources, "parserLocation", PARSER_PREFIX,
                    () -> getRestStore(IRestParserStore.class).createParser(parserConfig), request.agentName());

            // --- Step 4: Create Behavior Rules ---
            var behaviorConfig = createBehaviorConfig();
            String behaviorLocation = writer.createDescribed(createdResources, "behaviorLocation", RULES_PREFIX,
                    () -> getRestStore(IRestRuleSetStore.class).createRuleSet(behaviorConfig), request.agentName());

            String enrichedPrompt = enrichSystemPrompt(request.systemPrompt(), buildResult.apiSummary());
            boolean quickReplies = request.enableQuickReplies() != null && request.enableQuickReplies();
            boolean sentiment = request.enableSentimentAnalysis() != null && request.enableSentimentAnalysis();
            String promptResponseJson = buildPromptResponseJson(quickReplies, sentiment);
            // 7th slot is the LLM's own base URL — not apiBaseUrl, which is the target
            // server of the generated tools. Passing null here left local providers
            // (Ollama, Jlama) with no endpoint to reach.
            var llmConfig = createLlmConfig(params.providerType, params.modelId, effectiveApiKey, enrichedPrompt, false, null,
                    request.llmBaseUrl(), promptResponseJson, quickReplies, sentiment, httpCallsLocations);
            // Set post-build rather than threading a 12th parameter through
            // createLlmConfig: the task is mutable, only this path accepts the value,
            // and every other caller (setupAgent, four test sites) keeps the engine
            // default untouched. Validated up front — see validateMaxToolIterations.
            if (request.maxToolIterations() != null) {
                llmConfig.tasks().getFirst().setMaxToolIterations(request.maxToolIterations());
            }
            if (Boolean.TRUE.equals(request.promptCaching())) {
                applyPromptCaching(llmConfig.tasks().getFirst(), params.providerType);
            }
            String langchainLocation = writer.createDescribed(createdResources, "langchainLocation", LLM_PREFIX,
                    () -> getRestStore(IRestLlmStore.class).createLlm(llmConfig), request.agentName());

            // --- Step 5b: Create MCP Calls Configurations (if MCP URLs provided) ---
            var mcpConfigs = new ArrayList<McpCallsConfiguration>();
            List<String> mcpCallsLocations = createMcpCallsResources(writer, request.mcpServerUrls(), request.agentName(), createdResources,
                    mcpConfigs);

            // --- Step 6: Create Workflow (with httpcalls in pipeline) ---
            var workflowConfig = createWorkflowConfig(parserLocation, behaviorLocation, httpCallsLocations, mcpCallsLocations, langchainLocation,
                    null);
            String workflowLocation = writer.createDescribed(createdResources, "packageLocation", WORKFLOW_PREFIX,
                    () -> getRestStore(IRestWorkflowStore.class).createWorkflow(workflowConfig), request.agentName());

            // --- Step 7: Create Agent ---
            var agentConfig = new AgentConfiguration();
            agentConfig.setWorkflows(List.of(URI.create(workflowLocation)));
            // The gate is installed on v1 of the agent document. It has to be created
            // WITH the agent rather than PUT afterwards: an update writes version + 1 and
            // leaves the ungated v1 reachable by a redeploy, so a two-step provision would
            // ship an agent that can be returned to an ungated state.
            agentConfig.setHitlConfig(request.hitlConfig());

            // Captured for the two final steps below.
            final McpApiToolBuilder.ApiBuildResult generated = buildResult;
            return writer.finish(() -> {
                recordDryRun("api_agent");
                var preview = new LinkedHashMap<String, Object>(createdResources);
                preview.put("apiCallsConfigurations", generated.configsByGroup());
                preview.put("toolNames", toolNamesOf(generated.configsByGroup().values()));
                preview.put("llmConfiguration", llmConfig);
                if (!mcpConfigs.isEmpty()) {
                    preview.put("mcpCallsConfigurations", mcpConfigs);
                }
                preview.put("workflowConfiguration", workflowConfig);
                preview.put("agentConfiguration", agentConfig);
                return SetupResult.builder().action("api_agent_dry_run").agentName(request.agentName()).provider(params.providerType)
                        .model(params.modelId).endpointCount(generated.endpointCount()).groups(groupNames).deployed(false)
                        .apiKeyVaultReference(vaultReferenceOrNull(effectiveApiKey)).resources(preview).build();
            }, () -> {
                String agentLocation = writer.createDescribed(createdResources, "agentLocation", AGENT_PREFIX,
                        () -> getRestStore(IRestAgentStore.class).createAgent(agentConfig), request.agentName());
                String agentId = extractIdFromLocation(agentLocation);
                int agentVersion = extractVersionFromLocation(agentLocation);

                // --- Step 8: Deploy ---
                var resultBuilder = SetupResult.builder().action("api_agent_created").agentId(agentId != null ? agentId : "unknown")
                        .agentName(request.agentName()).provider(params.providerType).model(params.modelId)
                        .endpointCount(generated.endpointCount()).groups(groupNames)
                        // See setupAgent: hands the caller the reference to reuse next time.
                        .apiKeyVaultReference(vaultReferenceOrNull(effectiveApiKey));

                grantAndDeploy(resultBuilder, createdResources, params, agentId, agentVersion, request.grantReferencedSecrets());

                resultBuilder.resources(createdResources);
                return resultBuilder.build();
            });

        } catch (AgentSetupException e) {
            // Rethrown unwrapped, so the caller sees the real reason rather than it
            // nested inside "Failed to create API agent:" — but it still has to roll
            // back. Without this, every AgentSetupException raised AFTER the first
            // store (an unparseable spec, a rejected maxToolIterations) orphaned
            // everything created up to that point, and once key resolution moved
            // ahead of the try that included the vaulted secret.
            writer.rollback(createdResources, request.agentName(), e);
            throw e;
        } catch (Exception e) {
            writer.rollback(createdResources, request.agentName(), e);
            throw AgentSetupInternalException.internalFailure("Failed to create API agent", e);
        }
    }

    /**
     * What a dry run shows in place of a plaintext {@code apiKey} or
     * {@code apiAuth}: a real setup vaults it and writes the reference, and a dry
     * run must neither vault it nor echo the plaintext back.
     */
    public static final String DRY_RUN_VAULT_PLACEHOLDER = "<vaulted when the agent is created>";

    /** Id given to the Nth resource a dry run would create. */
    static final String DRY_RUN_ID_PREFIX = "dry-run-";

    static final String APICALLS_PREFIX = "eddi://ai.labs.apicalls/apicallstore/apicalls/";
    static final String PARSER_PREFIX = "eddi://ai.labs.parser/parserstore/parsers/";
    static final String RULES_PREFIX = "eddi://ai.labs.rules/rulestore/rulesets/";
    static final String LLM_PREFIX = "eddi://ai.labs.llm/llmstore/llms/";
    static final String MCPCALLS_PREFIX = "eddi://ai.labs.mcpcalls/mcpcallsstore/mcpcalls/";
    static final String OUTPUT_PREFIX = "eddi://ai.labs.output/outputstore/outputsets/";
    static final String WORKFLOW_PREFIX = "eddi://ai.labs.workflow/workflowstore/workflows/";
    static final String AGENT_PREFIX = "eddi://ai.labs.agent/agentstore/agents/";

    /** Counter for the generate-only and re-sync decisions. */
    static final String SETUP_API_METRIC = "eddi.setup.api";

    static void recordSetupApi(String operation, String outcome) {
        Metrics.globalRegistry.counter(SETUP_API_METRIC, "operation", operation, "outcome", outcome).increment();
    }

    private static void recordDryRun(String operation) {
        recordSetupApi(operation, "dry_run");
    }

    /**
     * A write of the final setup step, which may throw like the steps before it.
     */
    @FunctionalInterface
    interface SetupStep<T> {
        T run() throws AgentSetupException;
    }

    /**
     * Every write {@code setupAgent}, {@code createApiAgent} and the re-sync make —
     * documents, vault entries, descriptors, rollback — goes through one of these,
     * so a dry run runs every line of a real setup and skips exactly the writes.
     * <p>
     * Two implementations, chosen once by {@link #writerFor}: the live one writes,
     * the preview one returns what would have been written (a placeholder location
     * of the right store; the reference a vaulting would produce, or a placeholder
     * for a plaintext). No write is guarded by a flag at its call site.
     */
    abstract static class ResourceWriter {
        abstract String create(String storePrefix, Supplier<Response> creator);

        abstract void describe(String location, String name);

        abstract void record(Map<String, Object> createdResources, String key, Object location);

        /**
         * Creates one document, records it under {@code key} and names its descriptor
         * after the agent: the three steps every document a setup owns outright takes.
         * Recorded before it is described, so a failure from then on still rolls it
         * back.
         */
        final String createDescribed(Map<String, Object> createdResources, String key, String storePrefix, Supplier<Response> creator,
                                     String name) {
            String location = create(storePrefix, creator);
            record(createdResources, key, location);
            describe(location, name);
            return location;
        }

        abstract String vaultApiKey(String apiKey, String agentName, String vaultKeyName, Map<String, Object> createdResources, HostRule hosts)
                throws AgentSetupException;

        abstract String vaultApiAuth(String apiAuth, String agentName, Map<String, Object> createdResources, HostRule hosts)
                throws AgentSetupException;

        /**
         * The live writer runs {@code live}; the preview writer returns
         * {@code preview}.
         */
        abstract <T> T finish(SetupStep<T> preview, SetupStep<T> live) throws AgentSetupException;

        abstract void rollback(Map<String, Object> createdResources, String agentName, Exception cause);
    }

    /** {@code createdResources} key of what a dry run could not decide. */
    static final String DRY_RUN_WARNINGS = "warnings";

    @SuppressWarnings("unchecked")
    private static void previewWarning(Map<String, Object> createdResources, String warning) {
        if (createdResources != null) {
            ((List<String>) createdResources.computeIfAbsent(DRY_RUN_WARNINGS, k -> new ArrayList<String>())).add(warning);
        }
    }

    /** The writer for a real setup, or for a dry run. */
    ResourceWriter writerFor(boolean dryRun) {
        return dryRun ? new PreviewWriter() : new LiveWriter();
    }

    private final class LiveWriter extends ResourceWriter {
        @Override
        String create(String storePrefix, Supplier<Response> creator) {
            return creator.get().getHeaderString("Location");
        }

        @Override
        void describe(String location, String name) {
            patchDescriptor(extractIdFromLocation(location), extractVersionFromLocation(location), name);
        }

        @Override
        void record(Map<String, Object> createdResources, String key, Object location) {
            createdResources.put(key, location);
        }

        @Override
        String vaultApiKey(String apiKey, String agentName, String vaultKeyName, Map<String, Object> createdResources, HostRule hosts)
                throws AgentSetupException {
            return AgentSetupService.this.vaultApiKey(apiKey, agentName, vaultKeyName, createdResources, hosts);
        }

        @Override
        String vaultApiAuth(String apiAuth, String agentName, Map<String, Object> createdResources, HostRule hosts) throws AgentSetupException {
            return AgentSetupService.this.vaultApiAuth(apiAuth, agentName, createdResources, hosts);
        }

        @Override
        <T> T finish(SetupStep<T> preview, SetupStep<T> live) throws AgentSetupException {
            return live.run();
        }

        @Override
        void rollback(Map<String, Object> createdResources, String agentName, Exception cause) {
            rollbackCreatedResources(createdResources, agentName, cause);
        }
    }

    private final class PreviewWriter extends ResourceWriter {
        private int previewIds;

        @Override
        String create(String storePrefix, Supplier<Response> creator) {
            return storePrefix + DRY_RUN_ID_PREFIX + (++previewIds) + "?version=1";
        }

        @Override
        void describe(String location, String name) {
            // nothing is written in a dry run
        }

        @Override
        void record(Map<String, Object> createdResources, String key, Object location) {
            // nothing was created, so there is nothing to roll back
        }

        @Override
        String vaultApiKey(String apiKey, String agentName, String vaultKeyName, Map<String, Object> createdResources, HostRule hosts)
                throws AgentSetupException {
            // The refusals of the live path, minus what needs the vault's contents: a
            // dry run cannot say whether a named key already exists, or holds the same
            // value — that is decided when the agent is created.
            String name = vaultKeyName == null ? null : vaultKeyName.trim();
            String key = apiKey == null ? null : apiKey.trim();
            if (name != null && !name.isEmpty()) {
                SecretReference ref = namedVaultKey(name, key);
                if (!secretProvider.isAvailable()) {
                    throw namedKeyWithoutVault(ref);
                }
                if (key != null && !key.isEmpty() && !isVaultReference(key)) {
                    // The live path applies the destination rule only when it CREATES
                    // the named key; an existing key holding the same value is reused
                    // as stored. Which of the two happens needs the vault's metadata, so
                    // a refusal here is reported, not enforced.
                    try {
                        allowedHostsFor(hosts);
                    } catch (AgentSetupException hostRule) {
                        previewWarning(createdResources, "host rule not checked: vault key '" + ref.keyName() + "' may already exist and "
                                + "would then be reused as stored; if it does not exist, creating the agent fails with: "
                                + hostRule.getMessage());
                    }
                }
                return previewApiKey(apiKey, vaultKeyName);
            }
            if (key != null && !key.isEmpty() && !isVaultReference(key) && secretProvider.isAvailable()) {
                // Only where the live path would vault the plaintext.
                allowedHostsFor(hosts);
            }
            return previewApiKey(apiKey, vaultKeyName);
        }

        @Override
        String vaultApiAuth(String apiAuth, String agentName, Map<String, Object> createdResources, HostRule hosts) throws AgentSetupException {
            if (apiAuthNeedsVaulting(apiAuth) && secretProvider.isAvailable()) {
                allowedHostsFor(hosts);
            }
            return previewApiAuth(apiAuth);
        }

        @Override
        <T> T finish(SetupStep<T> preview, SetupStep<T> live) throws AgentSetupException {
            return preview.run();
        }

        @Override
        void rollback(Map<String, Object> createdResources, String agentName, Exception cause) {
            // nothing to undo
        }
    }

    /**
     * The {@code apiKey} a dry run shows: a reference as the setup would write it,
     * a placeholder for a plaintext key. Nothing is read from or written to the
     * vault.
     */
    static String previewApiKey(String apiKey, String vaultKeyName) {
        String name = vaultKeyName == null ? null : vaultKeyName.trim();
        if (name != null && !name.isEmpty()) {
            return name.startsWith("${") ? name : "${vault:" + name + "}";
        }
        String key = apiKey == null ? null : apiKey.trim();
        if (key == null || key.isEmpty()) {
            return apiKey;
        }
        return isVaultReference(key) ? key : DRY_RUN_VAULT_PLACEHOLDER;
    }

    /**
     * The {@code apiAuth} a dry run shows, refused exactly as a real setup refuses
     * it ({@link #apiAuthNeedsVaulting}).
     */
    static String previewApiAuth(String apiAuth) throws AgentSetupException {
        return apiAuthNeedsVaulting(apiAuth) ? DRY_RUN_VAULT_PLACEHOLDER : apiAuth;
    }

    /**
     * Whether {@code apiAuth} is a literal credential the setup must vault:
     * {@code false} for nothing and for a reference alone (optionally after a
     * scheme).
     *
     * @throws AgentSetupException
     *             when the value mixes a reference with other text, which would be
     *             written into the httpcalls in plaintext
     */
    static boolean apiAuthNeedsVaulting(String apiAuth) throws AgentSetupException {
        String value = apiAuth == null ? null : apiAuth.trim();
        if (value == null || value.isEmpty() || API_AUTH_REFERENCE.matcher(value).matches()) {
            return false;
        }
        if (SUPPORTED_REFERENCE.matcher(value).find()) {
            throw new AgentSetupException("apiAuth mixes a ${…} reference with other text, which would be stored in plaintext. Pass either "
                    + "the credential itself (it is vaulted) or a reference alone, optionally after a scheme such as 'Bearer '.");
        }
        return true;
    }

    /**
     * Stamps every generated configuration with its provenance, which is how sync
     * later tells generated configurations from hand-written ones.
     */
    static void markGenerated(McpApiToolBuilder.ApiBuildResult buildResult, String effectiveApiAuth, String apiAuthHeader) {
        String authHeader = isNullOrBlank(effectiveApiAuth)
                ? null
                : isNullOrBlank(apiAuthHeader) ? DEFAULT_API_AUTH_HEADER : apiAuthHeader.trim();
        buildResult.configsByGroup().forEach((group, config) -> config.setOpenApiOrigin(new ApiCallsConfiguration.OpenApiOrigin(group, authHeader)));
    }

    /**
     * Refuses to vault an {@code apiAuth} for a header that a secret restricted to
     * hosts is not sent in ({@link CredentialPlacement#isCredentialHeaderName}).
     * Said before anything is written: the save of the generated httpcalls would
     * refuse it too, naming a secret the rollback has removed by then.
     */
    void requireCredentialHeader(String apiAuth, String apiAuthHeader, List<String> allowedHosts) throws AgentSetupException {
        if (isNullOrBlank(apiAuthHeader) || CredentialPlacement.isCredentialHeaderName(apiAuthHeader) || vaultDataPlacement == null
                || vaultDataPlacement.mode() != VaultGrantGate.Mode.ENFORCE || SetupSecretHosts.isExplicitlyUnrestricted(allowedHosts)
                || !secretProvider.isAvailable() || !apiAuthNeedsVaulting(apiAuth)) {
            return;
        }
        throw new AgentSetupException("apiAuthHeader '" + apiAuthHeader.trim() + "' does not read as a credential header, and setup stores apiAuth "
                + "as a secret restricted to the API's hosts, which is sent in no other header without permission. Have an administrator store the "
                + "credential with PUT /secretstore/secrets/default/{keyName} and \"sendAsData\": true, and pass ${vault:<keyName>} as apiAuth.");
    }

    /** Field-injected; null in tests built with {@code new}. */
    @Inject
    VaultDataPlacement vaultDataPlacement;

    /** The header {@code apiAuth} goes in when the request names none. */
    static final String DEFAULT_API_AUTH_HEADER = "Authorization";

    /** The tool names a set of generated configurations gives the model. */
    static List<String> toolNamesOf(Collection<ApiCallsConfiguration> configs) {
        var names = new ArrayList<String>();
        for (ApiCallsConfiguration config : configs) {
            if (config.getHttpCalls() != null) {
                config.getHttpCalls().forEach(call -> names.add(call.getName()));
            }
        }
        return names;
    }

    /**
     * Ceiling for a caller-supplied {@code maxToolIterations}. Each iteration is a
     * full LLM round-trip carrying the tool context, so the value multiplies both
     * cost and worst-case turn latency. {@code ToolLoopRunner} clamps a stored
     * value to its own engine ceiling of 100 at run time (with a warning); this
     * check rejects an out-of-range value at setup time instead. 100 is ten times
     * the engine default of 10 — and deliberately exactly the value the Platform
     * Operator provisions with: an operator turn is one admin task of arbitrary
     * length (an agent build via granular endpoints already burns ~22 calls), and
     * it runs under the HITL gate, which paces every write regardless of budget.
     * The ceiling exists to cap a typo like 5000, not to second-guess a legitimate
     * long chain; raising it is a deliberate one-line change, not a config knob.
     */
    public static final int MAX_TOOL_ITERATIONS = 100;

    /**
     * Same up-front contract as the other validators: reject before the first
     * resource exists. {@code null} is valid and keeps the engine default.
     */
    private void validateMaxToolIterations(Integer maxToolIterations) throws AgentSetupException {
        if (maxToolIterations == null) {
            return;
        }
        if (maxToolIterations < 1 || maxToolIterations > MAX_TOOL_ITERATIONS) {
            throw new AgentSetupException(
                    "maxToolIterations must be between 1 and " + MAX_TOOL_ITERATIONS + " (was " + maxToolIterations
                            + "); omit it to use the engine default");
        }
    }

    /**
     * Marks the task's system prompt and tool definitions as cacheable where the
     * provider has to be asked: on {@code anthropic}, the builder's
     * {@code cacheSystemMessages} and {@code cacheTools} (see
     * {@code AnthropicLanguageModelBuilder}). Every other provider is left alone:
     * the OpenAI family caches a repeated prefix without being asked, and the
     * others either do the same or have no switch this service can set safely.
     * Writes nothing a caller already set, so an explicit choice survives.
     */
    static void applyPromptCaching(LlmConfiguration.Task task, String providerType) {
        if (!"anthropic".equals(providerType)) {
            return;
        }
        var params = new LinkedHashMap<>(task.getParameters() == null ? Map.of() : task.getParameters());
        params.putIfAbsent("cacheSystemMessages", "true");
        params.putIfAbsent("cacheTools", "true");
        task.setParameters(params);
    }

    /**
     * Validates every MCP server URL before any of them is written.
     * <p>
     * {@code McpCallsConfiguration.validate()} rejects a non-http(s) URL at save
     * time, so without this the second bad URL in a list would abort the run with
     * the first one's resource already persisted — and in {@code createApiAgent}
     * with the apicalls, parser, behaviour and LLM resources persisted too. Same
     * reasoning as the up-front {@code hitlConfig} check: a config error is cheap
     * to detect before the first write, and the caller gets the same message with
     * no debris.
     */
    private void validateMcpServerUrls(String mcpServerUrls) throws AgentSetupException {
        if (mcpServerUrls == null || mcpServerUrls.isBlank()) {
            return;
        }
        for (String url : mcpServerUrls.split(",")) {
            String trimmed = url.trim();
            if (trimmed.isEmpty())
                continue;
            try {
                createMcpCallsConfig(trimmed).validate();
            } catch (IllegalArgumentException e) {
                throw new AgentSetupException("Invalid mcpServerUrls entry '" + trimmed + "': " + e.getMessage(), e);
            }
        }
    }

    /**
     * Creates one McpCalls resource per comma-separated server URL through
     * {@code writer}, recording each location in {@code createdResources} and
     * adding each configuration to {@code built} (what a dry run shows in their
     * place). Returns null when no URLs were given, which is what
     * {@code createWorkflowConfig} expects for "no MCP step".
     * <p>
     * Shared by {@code setupAgent} and {@code createApiAgent} so an API agent can
     * hold both the tools generated from its OpenAPI spec and an MCP server's —
     * previously only the former, which made "REST plus MCP" unreachable through
     * the wizard.
     */
    private List<String> createMcpCallsResources(ResourceWriter writer, String mcpServerUrls, String agentName,
                                                 Map<String, Object> createdResources, List<McpCallsConfiguration> built) {
        if (mcpServerUrls == null || mcpServerUrls.isBlank()) {
            return null;
        }
        var locations = new ArrayList<String>();
        for (String url : mcpServerUrls.split(",")) {
            String trimmed = url.trim();
            if (trimmed.isEmpty())
                continue;
            var mcpConfig = createMcpCallsConfig(trimmed);
            built.add(mcpConfig);
            locations.add(writer.createDescribed(createdResources, "mcpCallsLocation_" + (locations.size() + 1), MCPCALLS_PREFIX,
                    () -> getRestStore(IRestMcpCallsStore.class).createMcpCalls(mcpConfig), agentName));
        }
        return locations;
    }

    // ==================== Config Builders ====================

    /**
     * Create a minimal parser config with basic built-in dictionaries.
     */
    public ParserConfiguration createParserConfig() {
        var config = new ParserConfiguration();
        config.setExtensions(Map.of("dictionaries", List.of(), "corrections", List.of()));
        // The wizard's single rule is a catch-all, so one unknown expression for the
        // whole
        // text is all the parser has to produce: no tokenising of pasted text.
        config.setConfig(Map.of("passThrough", true));
        return config;
    }

    /**
     * Create behavior rules: catch-all inputmatcher(*) → send_message action.
     */
    public RuleSetConfiguration createBehaviorConfig() {
        var condition = new RuleConditionConfiguration();
        condition.setType("inputmatcher");
        condition.setConfigs(Map.of("expressions", "*"));

        var rule = new RuleConfiguration();
        rule.setName("Send Message to LLM");
        rule.setActions(List.of("send_message"));
        rule.setConditions(List.of(condition));

        var group = new RuleGroupConfiguration();
        group.setRules(List.of(rule));

        var config = new RuleSetConfiguration();
        // expressionsAsActions stays at its default (false). It used to be forced on,
        // which nothing here needs — the single rule fires on any input — and it
        // turned every expression the parser produced into an action.
        config.setBehaviorGroups(List.of(group));
        return config;
    }

    /**
     * Appends the generated API endpoint summary to the caller's system prompt, so
     * the LLM knows which endpoints exist and how to use them.
     * <p>
     * The summary is wrapped in a Qute unparsed block; the caller's own prompt is
     * not. A summary line is a raw OpenAPI path, and a path parameter is
     * indistinguishable from a Qute expression —
     * {@code /administration/docs/{name}} <em>is</em> <code>{name}</code>.
     * {@code LlmTask} renders the system prompt on every turn, so an unescaped
     * summary failed the render with {@code Key "name" not found}, naming a key
     * nobody wrote in a prompt fragment the agent's author never saw.
     * <p>
     * The turn then continued, which is the part worth knowing:
     * {@code runTemplateEngineOnParams} logs the failure per parameter and leaves
     * the RAW value in place, so the model was sent the whole system prompt
     * unrendered — including the caller's own <code>{#if}</code> sections,
     * verbatim. A silently degraded prompt on every turn, plus a stack trace per
     * turn, rather than a clean failure. Escaping only the generated half leaves
     * the caller's prompt a live template, which is what it is meant to be: the
     * Manager's operator prompt uses <code>{#if context.screen}</code>.
     */
    static String enrichSystemPrompt(String systemPrompt, String apiSummary) {
        return systemPrompt + "\n\n" + TemplateEscaping.unparsedBlock(apiSummary);
    }

    /**
     * Create LLM config with the specified model, system prompt, and tool settings.
     */
    public LlmConfiguration createLlmConfig(String modelType, String modelId, String apiKey, String systemPrompt, boolean enableTooling,
                                            String toolsWhitelist, String baseUrl, String promptResponseJson, boolean quickReplies, boolean sentiment,
                                            List<String> toolUris) {
        var task = new LlmConfiguration.Task();
        task.setActions(List.of("send_message"));
        task.setId(modelType);
        task.setType(modelType);
        task.setDescription("LLM integration via " + modelType);

        String effectiveSystemPrompt = systemPrompt;
        if (promptResponseJson != null) {
            effectiveSystemPrompt = systemPrompt + "\n\n" + promptResponseJson;
        }

        var params = new LinkedHashMap<String, String>();
        params.put("systemMessage", effectiveSystemPrompt);
        params.put("addToOutput", promptResponseJson == null ? "true" : "false");
        params.put("timeout", "60000");
        // No "temperature" is written. It used to be pinned to 0.3 for every provider
        // and every model, which is not a value this service is in a position to have
        // an opinion about: current frontier models REJECT the parameter outright
        // ("`temperature` is deprecated for this model" — a 400 from Anthropic on the
        // default model, so every turn of a wizard-created agent failed). Omitting it
        // lets each provider apply its own default; an agent designer who wants a
        // specific sampling temperature adds it to the generated config, where it is
        // an explicit choice rather than an invisible inherited one.
        // Written explicitly (rather than omitted) so the setting is visible and
        // flippable on the generated config in the Manager. See
        // #logConversationContent for why the default is off.
        params.put("logRequests", String.valueOf(logConversationContent));
        params.put("logResponses", String.valueOf(logConversationContent));

        if (promptResponseJson != null) {
            params.put("convertToObject", "true");
            task.setResponseObjectName("aiOutput");
        }

        // No builder-level "responseFormat" parameter is injected here. It was only
        // ever
        // read by OpenAILanguageModelBuilder (dead for mistral and azure-openai), and
        // it
        // bakes JSON mode into a CACHED model that is then reused for tool-calling and
        // streaming requests — the shape that produced the Gemini 400 (see
        // docs/changelog.md, 2026-04-02). convertToObject alone now drives API-level
        // JSON,
        // applied per request by JsonResponseFormatPolicy for every execution mode.
        // A hand-written config may still set responseFormat=json; the builder still
        // honours it.

        switch (modelType) {
            case "ollama" -> {
                params.put("model", modelId);
                String effectiveBaseUrl = (baseUrl != null && !baseUrl.isBlank()) ? baseUrl : ollamaDefaultBaseUrl;
                params.put("baseUrl", effectiveBaseUrl);
            }
            case "jlama" -> {
                params.put("modelName", modelId);
                if (apiKey != null && !apiKey.isBlank()) {
                    params.put("authToken", apiKey);
                }
            }
            case "bedrock" -> {
                params.put("modelId", modelId);
                // Auth via AWS credential chain (env vars, IAM roles, ~/.aws/credentials)
            }
            case "azure-openai" -> {
                params.put("deploymentName", modelId);
                if (apiKey != null && !apiKey.isBlank()) {
                    params.put("apiKey", apiKey);
                }
                if (baseUrl != null && !baseUrl.isBlank()) {
                    params.put("endpoint", baseUrl);
                }
            }
            case "oracle-genai" -> {
                params.put("modelName", modelId);
                // Auth via OCI config file (~/.oci/config)
            }
            case "huggingface" -> {
                // HuggingFaceLanguageModelBuilder reads modelId and accessToken. The
                // default branch below wrote modelName and apiKey, which it ignores:
                // the agent deployed, then failed on its first turn with no model.
                params.put("modelId", modelId);
                if (apiKey != null && !apiKey.isBlank()) {
                    params.put("accessToken", apiKey);
                }
            }
            case "gemini-vertex" -> {
                // VertexGeminiLanguageModelBuilder reads modelId (modelName is not
                // one of its parameters). Authentication is Google's Application
                // Default Credentials, so no key is written. projectId and location
                // are required as well and neither setup request carries them;
                // the Manager's wizards therefore do not offer this provider, and
                // an agent created here needs both added in the LLM configuration.
                params.put("modelId", modelId);
            }
            default -> {
                params.put("modelName", modelId);
                if (apiKey != null && !apiKey.isBlank()) {
                    params.put("apiKey", apiKey);
                }
                if (baseUrl != null && !baseUrl.isBlank()) {
                    params.put("baseUrl", baseUrl);
                }
            }
        }

        task.setParameters(params);

        if (enableTooling) {
            task.setEnableBuiltInTools(true);
            if (toolsWhitelist != null && !toolsWhitelist.isBlank()) {
                task.setBuiltInToolsWhitelist(List.of(toolsWhitelist.split(",")).stream().map(String::trim).filter(s -> !s.isEmpty()).toList());
            }
        }

        // Record the API agent's httpcall URIs on the task. Setting them is what puts
        // the task into agent (tool-calling) mode; the tools themselves are discovered
        // from the workflow's httpcalls step by HttpCallToolsProvider
        if (toolUris != null && !toolUris.isEmpty()) {
            task.setTools(toolUris);
        }

        task.setConversationHistoryLimit(10);
        // The 60s "timeout" parameter bounds the provider's time to first response; the
        // streaming backstop is a separate whole-stream bound. Left unset, every
        // created agent's first streamed turn logged that the timeout is shorter than
        // the backstop and does not lower it. State the backstop explicitly instead.
        task.setStreamingTimeoutSeconds(STREAMING_BACKSTOP_SECONDS);

        if (promptResponseJson != null) {
            task.setPostResponse(buildPostResponse(quickReplies, sentiment));
            addFallbackSettings(task);
        }

        return new LlmConfiguration(List.of(task));
    }

    /**
     * Gives a JSON-answering task a readable answer when the model's reply is
     * unusable: it is asked for once more, and what still fails serves
     * {@link #FALLBACK_MESSAGE} in the field the output template reads. Without it
     * the user sees an empty bubble, and every deployment logs that the task has no
     * fallback path.
     * <p>
     * {@code onError} is deliberately left at {@code error}. A fallback there turns
     * a failed model call into a completed turn, so a schedule or a long job would
     * not retry it, an A2A peer would receive the apology as the task's result, and
     * a rejected API key would be hidden from whoever is setting the agent up.
     * <p>
     * Only for JSON tasks: a validation policy that can replace the answer buffers
     * it, which would cost a plain-text agent its live streaming. A JSON task here
     * has {@code addToOutput=false} and streams nothing anyway.
     */
    private static void addFallbackSettings(LlmConfiguration.Task task) {
        var validation = new LlmConfiguration.ResponseValidation();
        validation.setEnabled(true);
        validation.setOnEmpty("retry");
        validation.setOnTruncation("retry");
        validation.setOnContentFilter("fallback");
        validation.setOnInvalidJson("retry");
        validation.setMaxRetries(1);
        validation.setFallbackAction("fallback");
        validation.setFallbackMessage(FALLBACK_MESSAGE);
        validation.setFallbackField(RESPONSE_TEXT_FIELD);
        task.setResponseValidation(validation);
    }

    /**
     * The JSON field that holds the user-visible reply of a JSON-answering agent:
     * named in the prompt, read by the output template and filled by the fallback.
     */
    static final String RESPONSE_TEXT_FIELD = "htmlResponseText";

    /** What a JSON-answering agent says when no usable answer was produced. */
    static final String FALLBACK_MESSAGE = "Sorry, I could not answer that just now. Please try again.";

    /**
     * The provider an omitted {@code provider} resolves to. Public because a caller
     * that must validate against its own allow-list has to know the value this
     * service will actually use — guarding the raw argument instead let a caller
     * skip the allow-list entirely by omitting the parameter.
     */
    public static final String DEFAULT_PROVIDER = "anthropic";

    /** The model an omitted {@code model} resolves to. */
    public static final String DEFAULT_MODEL = "claude-sonnet-4-6";

    /** Upper bound on a setup-supplied agent name. */
    public static final int MAX_AGENT_NAME_LENGTH = 200;

    /**
     * Upper bound on a setup-supplied system prompt. Generous — a real system
     * prompt can be long — but bounded: this input reaches the service from
     * {@code create_sub_agent}, i.e. it is LLM-authored and retryable.
     * <p>
     * The Manager also provisions the Platform Operator through {@code setup-api}
     * with a prompt of its own, which grows with every release: about 110,000
     * characters in 6.7.0, which the former cap of 100,000 refused, so no 6.7.0
     * deployment could activate or upgrade its Operator. 250,000 leaves room for
     * that prompt to keep growing and still bounds an LLM-authored one. The Manager
     * mirrors this value as {@code SETUP_MAX_SYSTEM_PROMPT_LENGTH} in
     * {@code ui/packages/app-kit/src/lib/api/agent-setup.ts};
     * {@code SetupPromptCapMirrorTest} fails when the two differ, and the Manager's
     * {@code operator-prompt-size.test.ts} fails when the Operator prompt exceeds
     * 80% of it. Change both values together.
     */
    public static final int MAX_SYSTEM_PROMPT_LENGTH = 250_000;

    /**
     * Validates the two free-text fields every setup flow requires.
     * <p>
     * Both were checked only for blankness. They are LLM-supplied on the
     * {@code create_sub_agent} path, where a failure is retryable, and they are
     * persisted — the name into descriptors and into the vault key namespace, the
     * prompt verbatim into the LLM config. An unbounded value is a storage-growth
     * and log-noise vector with no legitimate use.
     */
    private void validateNameAndPrompt(String agentName, String systemPrompt) throws AgentSetupException {
        if (agentName == null || agentName.isBlank()) {
            throw new AgentSetupException("Agent name is required");
        }
        if (agentName.length() > MAX_AGENT_NAME_LENGTH) {
            throw new AgentSetupException(
                    "Agent name is too long (" + agentName.length() + " characters, maximum " + MAX_AGENT_NAME_LENGTH + ")");
        }
        if (systemPrompt == null || systemPrompt.isBlank()) {
            throw new AgentSetupException("System prompt is required");
        }
        if (systemPrompt.length() > MAX_SYSTEM_PROMPT_LENGTH) {
            throw new AgentSetupException(
                    "System prompt is too long (" + systemPrompt.length() + " characters, maximum " + MAX_SYSTEM_PROMPT_LENGTH + ")");
        }
    }

    /**
     * The LLM credential a sub-agent should inherit from its parent, or
     * {@code null} when there is nothing safe to inherit.
     * <p>
     * {@code create_sub_agent} passed {@code null} for {@code apiKey} with the
     * comment "inherited from vault", and nothing implemented that inheritance — so
     * every sub-agent creation for a provider that needs a key (which includes the
     * default, {@code anthropic}) failed outright on the required-API-key check.
     * The tool's own parameter documentation promised the same behaviour.
     * <p>
     * <b>Only a vault REFERENCE is inherited, never a plaintext key.</b> When the
     * vault is unavailable {@code vaultApiKey} falls back to storing the key in
     * clear, and copying such a value into a second config would multiply the blast
     * radius of that fallback instead of referencing one secret from two places. A
     * parent whose key is plaintext therefore inherits nothing, and the caller gets
     * the ordinary "API key is required" error.
     *
     * @return the parent's provider, model and {@code ${vault:...}} key reference
     *         (any of which may be {@code null}), or {@code null} when nothing is
     *         inheritable
     */
    public ParentLlmProfile resolveParentLlmProfile(String parentAgentId) {
        if (parentAgentId == null || parentAgentId.isBlank()) {
            return null;
        }
        ParentConfigReader reader = parentConfigReader();
        try {
            // The version must be resolved first. RestVersionInfo.read does
            // checkNotNull(version), so readAgent(id, null) ALWAYS throws — which this
            // method's catch swallowed, making inheritance silently return null and
            // leaving create_sub_agent failing with "API key is required", i.e. the
            // exact defect it was written to fix.
            Integer currentVersion = reader.currentAgentVersion(parentAgentId);
            if (currentVersion == null) {
                return null;
            }
            AgentConfiguration parent = reader.agent(parentAgentId, currentVersion);
            if (parent == null || parent.getWorkflows() == null) {
                return null;
            }
            for (URI workflowUri : parent.getWorkflows()) {
                LlmConfiguration.Task task = firstLlmTaskOf(reader, workflowUri);
                if (task == null) {
                    continue;
                }
                Map<String, String> parameters = task.getParameters() != null ? task.getParameters() : Map.of();
                String credential = firstNonBlank(parameters.get("apiKey"), parameters.get("authToken"), parameters.get("accessToken"));
                // A reference, not a secret — see the method Javadoc.
                // Full-pattern match, not isVaultReference: that only asks whether the
                // value CONTAINS "${vault:", so "plaintext${vault:key}" would be
                // treated as a safe reference and the plaintext half copied into the
                // child's config — the exact thing this method promises never to do.
                if (credential != null && !SecretReference.compiledPattern().matcher(credential).matches()) {
                    credential = null;
                }
                String model = firstNonBlank(parameters.get("modelName"), parameters.get("model"), parameters.get("modelId"),
                        parameters.get("deploymentName"));
                if (task.getType() == null && model == null && credential == null) {
                    // Nothing inheritable here. Returning an all-null profile would make
                    // the caller's `parentProfile != null` mean "inheritance available"
                    // and resolve provider and model to null, while also skipping every
                    // remaining workflow.
                    continue;
                }
                return new ParentLlmProfile(task.getType(), model, credential);
            }
        } catch (Exception e) {
            LOGGER.warnf("Could not resolve the LLM profile of parent agent '%s' for inheritance: %s",
                    LogSanitizer.sanitize(parentAgentId), e.getMessage());
        }
        return null;
    }

    /**
     * How {@link #resolveParentLlmProfile} reads the parent's agent, workflow and
     * LLM documents.
     */
    private interface ParentConfigReader {
        Integer currentAgentVersion(String agentId) throws Exception;

        AgentConfiguration agent(String agentId, int version) throws Exception;

        WorkflowConfiguration workflow(String workflowId, int version) throws Exception;

        LlmConfiguration llm(String llmId, int version) throws Exception;
    }

    /**
     * The in-process stores when the container provides them; the REST stores
     * otherwise (a directly constructed instance).
     * <p>
     * The REST stores are an HTTP loopback. {@code create_sub_agent} calls
     * inheritance on the LLM tool-execution thread, which has no inbound request —
     * so the loopback's caller-auth filter has nothing to forward, a read that
     * fails for that (or any transport) reason was swallowed by the catch, and the
     * sub-agent failed with "API key is required": the inheritance this exists for
     * silently did not happen. The stores have no request, hop or serialization in
     * between. There is no access decision to lose either: the parent is the agent
     * running the tool.
     */
    private ParentConfigReader parentConfigReader() {
        if (agentStore != null && workflowStore != null && llmStore != null) {
            return new ParentConfigReader() {
                @Override
                public Integer currentAgentVersion(String agentId) throws Exception {
                    IResourceStore.IResourceId current = agentStore.getCurrentResourceId(agentId);
                    return current != null ? current.getVersion() : null;
                }

                @Override
                public AgentConfiguration agent(String agentId, int version) throws Exception {
                    return agentStore.read(agentId, version);
                }

                @Override
                public WorkflowConfiguration workflow(String workflowId, int version) throws Exception {
                    return workflowStore.read(workflowId, version);
                }

                @Override
                public LlmConfiguration llm(String llmId, int version) throws Exception {
                    return llmStore.read(llmId, version);
                }
            };
        }
        return new ParentConfigReader() {
            @Override
            public Integer currentAgentVersion(String agentId) {
                return getRestStore(IRestAgentStore.class).getCurrentVersion(agentId);
            }

            @Override
            public AgentConfiguration agent(String agentId, int version) {
                return getRestStore(IRestAgentStore.class).readAgent(agentId, version);
            }

            @Override
            public WorkflowConfiguration workflow(String workflowId, int version) {
                return getRestStore(IRestWorkflowStore.class).readWorkflow(workflowId, version);
            }

            @Override
            public LlmConfiguration llm(String llmId, int version) {
                return getRestStore(IRestLlmStore.class).readLlm(llmId, version);
            }
        };
    }

    /** The first LLM task reachable from a workflow, or {@code null}. */
    private LlmConfiguration.Task firstLlmTaskOf(ParentConfigReader reader, URI workflowUri) {
        try {
            String workflowId = extractIdFromLocation(workflowUri.toString());
            if (workflowId == null) {
                return null;
            }
            WorkflowConfiguration workflow = reader.workflow(workflowId, extractVersionFromLocation(workflowUri.toString()));
            if (workflow == null || workflow.getWorkflowSteps() == null) {
                return null;
            }
            for (WorkflowConfiguration.WorkflowStep step : workflow.getWorkflowSteps()) {
                if (step.getType() == null || !step.getType().toString().contains("ai.labs.llm")) {
                    continue;
                }
                Object uri = step.getConfig() != null ? step.getConfig().get("uri") : null;
                if (uri == null) {
                    continue;
                }
                String llmId = extractIdFromLocation(uri.toString());
                if (llmId == null) {
                    continue;
                }
                LlmConfiguration llm = reader.llm(llmId, extractVersionFromLocation(uri.toString()));
                if (llm != null && llm.tasks() != null && !llm.tasks().isEmpty()) {
                    return llm.tasks().getFirst();
                }
            }
        } catch (Exception e) {
            LOGGER.debugf("Could not read the LLM task of workflow '%s': %s", LogSanitizer.sanitize(String.valueOf(workflowUri)),
                    e.getMessage());
        }
        return null;
    }

    private static boolean isNullOrBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    /**
     * A parent agent's LLM identity, as far as it can be inherited.
     *
     * @param apiKeyReference
     *            always a {@code ${vault:...}} reference or {@code null} — never a
     *            plaintext secret
     */
    public record ParentLlmProfile(String provider, String model, String apiKeyReference) {
    }

    /**
     * Resolve the value that goes into the generated LLM config's {@code apiKey}
     * parameter, vaulting the plaintext only when the vault does not already hold
     * it.
     * <p>
     * Four inputs, in the order they are considered:
     * <ol>
     * <li><b>{@code vaultKeyName} given</b> — the caller names the entry, so the
     * caller decides. An existing entry is referenced (and, when {@code apiKey} is
     * also given, must hold the same value — setup will not silently overwrite a
     * secret other agents already point at); a missing one is created under exactly
     * that name from the supplied {@code apiKey}. This is the field that makes
     * "provision N agents against one key" a single, stable, human-readable
     * reference.</li>
     * <li><b>{@code apiKey} is already a {@code ${vault:...}} reference</b> — used
     * as-is, never re-vaulted. Note the {@link String#trim()} below: the check is a
     * full-string match, so before it a value pasted out of a UI list carried its
     * trailing newline into the "not a reference" branch and was vaulted <em>as
     * plaintext whose content is a reference</em> — a fresh, useless key on every
     * setup, which is the very thing this method exists to prevent.</li>
     * <li><b>{@code apiKey} is plaintext the vault already holds</b> — reused by
     * checksum, unless {@code eddi.setup.vault-key-reuse=never}. See
     * {@link #vaultKeyReuse}.</li>
     * <li><b>{@code apiKey} is plaintext the vault does not hold</b> — stored under
     * the generated {@code setup.<agent>.<timestamp>-<random>.apiKey} name, as
     * before.</li>
     * </ol>
     *
     * @param vaultKeyName
     *            explicit vault key name (or full {@code ${vault:...}} reference)
     *            to store under and reuse; null or blank to let this method choose
     * @param createdResources
     *            when non-null, the key name of a secret <b>newly created</b> by
     *            this call — and that no other setup can find — is recorded here so
     *            a failed setup can remove it again. A <em>reused</em> entry, a
     *            caller-<em>named</em> entry, and (under {@code checksum} reuse) a
     *            generated one are deliberately never recorded: rollback deletes
     *            what it finds there, and a key another agent may already point at
     *            must survive the failure of the one that happened to create it.
     *            Also used to carry non-fatal warnings (see {@link #VAULT_WARNING})
     *            into {@code SetupResult.resources}.
     */
    private String vaultApiKey(String apiKey, String agentName, String vaultKeyName, Map<String, Object> createdResources, HostRule hosts)
            throws AgentSetupException {
        // Trimmed once, here, and used for every subsequent decision AND as the stored
        // value: a key with a stray newline is not a usable credential either.
        String key = apiKey == null ? null : apiKey.trim();
        String requestedName = vaultKeyName == null ? null : vaultKeyName.trim();

        if (requestedName != null && !requestedName.isEmpty()) {
            return useNamedVaultKey(requestedName, key, agentName, createdResources, hosts);
        }

        if (key == null || key.isEmpty()) {
            return apiKey;
        }

        // Already a vault reference — use it directly, don't re-vault (supports legacy
        // ${eddivault:...})
        if (isVaultReference(key)) {
            LOGGER.infof("API key for agent '%s' is already a vault reference — using as-is.", LogSanitizer.sanitize(agentName));
            checkReferencedSecret(SecretReference.parse(key), agentName, createdResources);
            return key;
        }

        if (!secretProvider.isAvailable()) {
            LOGGER.warn("Secrets Vault is not configured — API key will be stored in plaintext. "
                    + "Set EDDI_VAULT_MASTER_KEY to enable encrypted storage.");
            return key;
        }

        // Before the reuse scan: an entry is only reusable if it is restricted the way
        // this one would be, and a refusal must come before anything is written.
        List<String> allowedHosts = allowedHostsFor(hosts);
        String reusable = findReusableSecret(key, allowedHosts);
        if (reusable != null) {
            LOGGER.infof("API key for agent '%s' is already in the vault as '%s' — reusing it instead of storing a second copy.",
                    LogSanitizer.sanitize(agentName), LogSanitizer.sanitize(reusable));
            return reusable;
        }

        try {
            // Namespace: setup.<sanitized-agent-name>.<timestamp>-<random>.apiKey
            //
            // The timestamp alone did not make this unique. Two setups for agents with
            // the same name, landing in the same millisecond, produced the same key
            // name — and secretProvider.store is an UPSERT, so the second silently
            // overwrote the first, leaving one agent referencing the other's
            // credential. The random suffix is what actually prevents that; the
            // timestamp stays because it tells an operator reading the vault when the
            // entry was made.
            String sanitizedName = agentName.toLowerCase().replaceAll("[^a-z0-9]", "-");
            String keyName = "setup." + sanitizedName + "." + System.currentTimeMillis() + "-"
                    + UUID.randomUUID().toString().substring(0, 8) + ".apiKey";
            // Rollback deletes what is recorded here, and that is only safe while nobody
            // else can be referencing the entry. Under `never` that holds: the name is
            // unique and no other setup will find it. Under `checksum` it does not — the
            // moment a second setup with the same key runs, this entry is THEIR
            // reference too, and a rollback triggered by this setup's later failure
            // would break every agent that reused it in the meantime. The growth this
            // rollback was added to prevent (a retry loop minting a key per attempt)
            // cannot happen under `checksum` anyway: the retry finds this very entry by
            // value and reuses it. So under `checksum` the entry is left in place, and
            // is either reused by the retry or is one harmless orphan.
            Map<String, Object> rollbackRegistry = VAULT_KEY_REUSE_NEVER.equalsIgnoreCase(vaultKeyReuse) ? createdResources : null;
            return storeSecret(new SecretReference(SecretReference.DEFAULT_TENANT, keyName), key, agentName, rollbackRegistry, VAULTED_SECRET_KEY,
                    allowedHosts);
        } catch (ISecretProvider.SecretProviderException e) {
            // Fail closed. The vault is configured (checked above) but the write failed —
            // a transient database error, a locked DEK. Falling back to plaintext here
            // wrote the key into the LLM document of an instance whose operator had
            // explicitly asked for encrypted storage. A disabled vault is the one case
            // that still passes the key through, and it says so above.
            // The provider's detail stays in the server log: it can name internal
            // infrastructure, and the caller needs only what to do next.
            LOGGER.error("Failed to vault API key for agent '" + LogSanitizer.sanitize(agentName) + "': " + LogSanitizer.sanitize(e.getMessage()));
            throw AgentSetupInternalException
                    .internalFailure("The API key could not be stored in the secrets vault. Refusing to store it in plaintext on an "
                            + "instance with the vault enabled — retry, or pass vaultKeyName.", e);
        }
    }

    /**
     * Vault a plaintext {@code apiAuth} before it is written into every generated
     * httpcall header.
     * <p>
     * It used to be copied into the ApiCalls documents verbatim, while the LLM
     * {@code apiKey} of the same request was vaulted. A value that IS a supported
     * reference ({@code ${vault:…}}, {@code ${eddivault:…}},
     * {@code ${connection:…}}, {@code ${vars:…}}, {@code ${caller:…}},
     * {@code ${context:…}}), optionally after a scheme such as {@code Bearer }, is
     * used as-is ({@link #API_AUTH_REFERENCE}). A value that mixes a reference with
     * other text is refused, because that text would be written into the httpcalls
     * in plaintext. Anything else is a literal credential and is vaulted, even when
     * it happens to contain {@code ${} — it used to be taken for a reference on
     * that alone and stored in plaintext. With the vault disabled the value passes
     * through with a warning, exactly like {@code apiKey}; with the vault enabled a
     * failed write fails the setup.
     *
     * @return the value to put in the headers — a vault reference when vaulted
     *
     * @throws AgentSetupException
     *             when the value mixes a reference with other text, or the vault
     *             write fails
     */
    String vaultApiAuth(String apiAuth, String agentName, Map<String, Object> createdResources, HostRule hosts)
            throws AgentSetupException {
        if (!apiAuthNeedsVaulting(apiAuth)) {
            return apiAuth;
        }
        String value = apiAuth.trim();
        if (!secretProvider.isAvailable()) {
            LOGGER.warn("Secrets Vault is not configured — apiAuth will be stored in plaintext in the generated httpcalls. "
                    + "Set EDDI_VAULT_MASTER_KEY to enable encrypted storage, or pass a ${connection:name} reference.");
            return apiAuth;
        }
        List<String> allowedHosts = allowedHostsFor(hosts);
        String reusable = findReusableSecret(value, allowedHosts);
        if (reusable != null) {
            return reusable;
        }
        try {
            String sanitizedName = agentName.toLowerCase().replaceAll("[^a-z0-9]", "-");
            String keyName = "setup." + sanitizedName + "." + System.currentTimeMillis() + "-" + UUID.randomUUID().toString().substring(0, 8)
                    + ".apiAuth";
            // Same rollback rule as the apiKey entry — see vaultApiKey.
            Map<String, Object> rollbackRegistry = VAULT_KEY_REUSE_NEVER.equalsIgnoreCase(vaultKeyReuse) ? createdResources : null;
            return storeSecret(new SecretReference(SecretReference.DEFAULT_TENANT, keyName), value, agentName, rollbackRegistry,
                    VAULTED_API_AUTH_KEY, allowedHosts);
        } catch (ISecretProvider.SecretProviderException e) {
            // As for the API key: the provider's detail stays in the server log.
            LOGGER.error("Failed to vault apiAuth for agent '" + LogSanitizer.sanitize(agentName) + "': " + LogSanitizer.sanitize(e.getMessage()));
            throw AgentSetupInternalException
                    .internalFailure("apiAuth could not be stored in the secrets vault. Refusing to write it into the generated "
                            + "httpcalls in plaintext — retry, or pass a ${vault:…} or ${connection:…} reference.", e);
        }
    }

    /**
     * Honour an explicit {@code vaultKeyName}. Unlike the generated-name path this
     * one fails loudly rather than degrading: a caller who named a key asked for
     * one specific shared secret, and quietly writing a plaintext key or a second
     * copy under a different name would defeat the reason they named it.
     */
    private String useNamedVaultKey(String requestedName, String key, String agentName, Map<String, Object> createdResources,
                                    HostRule hosts)
            throws AgentSetupException {
        // Accept both "my-openai-key" and "${vault:my-openai-key}" — the Manager and
        // the stored configs show the reference form, so pasting that form into a
        // field labelled "key name" is the obvious mistake to absorb rather than
        // reject.
        SecretReference ref = namedVaultKey(requestedName, key);

        if (!secretProvider.isAvailable()) {
            throw namedKeyWithoutVault(ref);
        }

        SecretMetadata existing;
        try {
            existing = secretProvider.getMetadata(ref);
        } catch (ISecretProvider.SecretNotFoundException e) {
            existing = null;
        } catch (ISecretProvider.GrantIntegrityException e) {
            throw unconfirmedKey(ref, e);
        } catch (ISecretProvider.SecretProviderException e) {
            throw AgentSetupInternalException.internalFailure("Could not read vault key '" + ref.keyName() + "'", e);
        }
        return useNamedVaultKey(ref, existing, key, agentName, createdResources, hosts);
    }

    /** The vault refuses this secret. */
    private AgentSetupException unconfirmedKey(SecretReference ref, ISecretProvider.GrantIntegrityException e) {
        return new AgentSetupException("Vault key '" + ref.keyName() + "' cannot be used right now. " + vaultRefusal(ref, e), e);
    }

    /**
     * Why the vault refuses a secret, for the caller: an administrator gets the
     * vault's own message, which names the vault's state and the call that settles
     * it. Anybody else, a model included, gets what they can do; the rest is
     * logged.
     */
    private String vaultRefusal(SecretReference ref, ISecretProvider.GrantIntegrityException e) {
        if (resourceAccessGuard != null && resourceAccessGuard.isAdmin()) {
            return e.getMessage();
        }
        LOGGER.warnf("Vault key '%s' is refused: %s", LogSanitizer.sanitize(ref.keyName()), LogSanitizer.sanitize(e.getMessage()));
        return "Ask an administrator to confirm this key.";
    }

    private static AgentSetupException namedKeyWithoutVault(SecretReference ref) {
        return new AgentSetupException("vaultKeyName '" + ref.keyName() + "' cannot be used: the secrets vault is unavailable or "
                + "disabled. Set EDDI_VAULT_MASTER_KEY, or omit vaultKeyName to pass the key through as plaintext.");
    }

    /**
     * The checks a named vault key passes before the vault is consulted — shared by
     * a real setup and a dry run: the name's syntax, a second key named through
     * {@code apiKey}, and the reserved auto-vault shape.
     */
    static SecretReference namedVaultKey(String requestedName, String key) throws AgentSetupException {
        SecretReference ref = isVaultReference(requestedName)
                ? SecretReference.parse(requestedName)
                : new SecretReference(SecretReference.DEFAULT_TENANT, requestedName);
        // Same charset the secrets REST API enforces on create. Not decoration: the
        // value is about to be embedded in "${vault:<tenant>/<key>}", where a '/' in a
        // BARE name would silently re-parse as a tenant separator and a '}' would
        // truncate the reference — the agent would then resolve a different secret, or
        // none. Multi-tenant callers use the ${vault:tenant/key} form, which is parsed
        // above rather than guessed at here.
        validateSecretName(ref.tenantId(), "tenant in vaultKeyName");
        validateSecretName(ref.keyName(), "vaultKeyName");

        // Two different keys named in one request. Honouring vaultKeyName and dropping
        // the apiKey reference on the floor would deploy an agent against a credential
        // the caller did not pick, so say so instead.
        if (key != null && isVaultReference(key) && !SecretReference.parse(key).equals(ref)) {
            throw new AgentSetupException("apiKey references vault key '" + SecretReference.parse(key).keyName()
                    + "' but vaultKeyName says '" + ref.keyName() + "'. Pass one or the other.");
        }

        if (AutoVaultedSecrets.isReservedName(ref.keyName())) {
            throw new AgentSetupException("vaultKeyName '" + ref.keyName() + "' has the reserved shape of an auto-vaulted conversation "
                    + "secret, which belongs to one user's conversation. Choose another name.");
        }
        return ref;
    }

    private String useNamedVaultKey(SecretReference ref, SecretMetadata existing, String key, String agentName,
                                    Map<String, Object> createdResources, HostRule hosts)
            throws AgentSetupException {
        boolean haveNewPlaintext = key != null && !key.isEmpty() && !isVaultReference(key);

        if (existing != null) {
            boolean matches;
            try {
                matches = !haveNewPlaintext || secretProvider.matchesChecksum(ref.tenantId(), existing.checksum(), key);
            } catch (RuntimeException e) {
                // A keyed checksum needs the checksum key, which may have to be read and
                // unwrapped first. A failure there means "could not compare", not "does
                // not match" — so it must not fall through to the mismatch message.
                throw AgentSetupInternalException.internalFailure("Could not verify the value of vault key '" + ref.keyName() + "'", e);
            }
            if (!matches) {
                throw new AgentSetupException("vaultKeyName '" + ref.keyName() + "' already holds a value that does not match the "
                        + "apiKey supplied. Setup will not overwrite it, because other agents may reference it. Use a different "
                        + "vaultKeyName, omit apiKey to reuse the stored value, or rotate the key through the secrets API first.");
            }
            LOGGER.infof("Agent '%s' reuses existing vault key '%s'.", LogSanitizer.sanitize(agentName),
                    LogSanitizer.sanitize(ref.keyName()));
            warnIfRestricted(existing, agentName, createdResources);
            return ref.toReferenceString();
        }

        if (!haveNewPlaintext) {
            throw new AgentSetupException("vaultKeyName '" + ref.keyName() + "' does not exist in the vault and no plaintext apiKey was "
                    + "supplied to create it. Supply the key in apiKey to store it under that name, or name an existing vault key.");
        }

        // An existing named key above is the admin's own, restricted however they left
        // it; a key this call creates gets the destination list every wizard key gets.
        List<String> allowedHosts = allowedHostsFor(hosts);
        try {
            // Deliberately NOT registered for rollback (null, not createdResources).
            // Rollback exists to stop a retry loop growing the vault without bound, and
            // a caller-chosen name cannot: a retry reuses the same name. Deleting it
            // would be the more dangerous act — between this store and the failure that
            // triggers rollback, a concurrent setup may already have reused the entry,
            // and rollback would pull the key out from under an agent that is not ours.
            // Leaving it also means the retry finds the key already in place.
            if (storeSecretIfAbsent(ref, key, agentName, allowedHosts)) {
                return ref.toReferenceString();
            }
            // Lost the race for the name: another setup created it between the metadata
            // read above and the insert. The insert left it untouched, so the outcome
            // depends only on what it holds.
            return reuseConcurrentlyCreatedKey(ref, key, agentName, createdResources);
        } catch (ISecretProvider.SecretProviderException e) {
            throw AgentSetupInternalException.internalFailure("Could not store the API key under vault key '" + ref.keyName() + "'", e);
        }
    }

    /**
     * A create-if-absent insert found the named key already there. Reuse it when it
     * holds the value this setup meant to store — two setups naming one key with
     * one value converge — and refuse when it holds a different one.
     * <p>
     * The insert is atomic (see {@link ISecretProvider#storeIfAbsent}), so nothing
     * was overwritten and no window remains: whichever setup created the entry owns
     * it, and every other one sees exactly that value here.
     */
    private String reuseConcurrentlyCreatedKey(SecretReference ref, String expectedPlaintext, String agentName,
                                               Map<String, Object> createdResources)
            throws AgentSetupException {
        SecretMetadata winner;
        try {
            winner = secretProvider.getMetadata(ref);
        } catch (ISecretProvider.SecretNotFoundException e) {
            // Created and deleted again inside one setup call. Not something to paper
            // over by writing: report it and let the caller retry.
            throw new AgentSetupException("Vault key '" + ref.keyName() + "' was created and removed concurrently. Retry the setup.", e);
        } catch (ISecretProvider.GrantIntegrityException e) {
            throw unconfirmedKey(ref, e);
        } catch (ISecretProvider.SecretProviderException e) {
            throw AgentSetupInternalException.internalFailure("Could not read vault key '" + ref.keyName() + "'", e);
        }
        boolean sameValue;
        try {
            sameValue = winner.checksum() != null && secretProvider.matchesChecksum(ref.tenantId(), winner.checksum(), expectedPlaintext);
        } catch (RuntimeException e) {
            throw AgentSetupInternalException.internalFailure("Could not verify the value of vault key '" + ref.keyName() + "'", e);
        }
        if (!sameValue) {
            throw new AgentSetupException("Vault key '" + ref.keyName() + "' was created concurrently by another setup and holds a "
                    + "different value. Nothing was created; retry, or choose a vaultKeyName that is not in contention.");
        }
        LOGGER.infof("Agent '%s' reuses vault key '%s', created concurrently with the same value.", LogSanitizer.sanitize(agentName),
                LogSanitizer.sanitize(ref.keyName()));
        warnIfRestricted(winner, agentName, createdResources);
        return ref.toReferenceString();
    }

    /**
     * Write one secret and record it for rollback. Split out so the named and the
     * generated path cannot drift on the grant list or the rollback bookkeeping.
     */
    private String storeSecret(SecretReference ref, String plaintext, String agentName, Map<String, Object> createdResources,
                               String registryKey, List<String> allowedHosts)
            throws ISecretProvider.SecretProviderException {
        // "*" is deliberate. allowedAgents IS enforced now (VaultGrantGate, at
        // deploy time), so this list is a real access-control decision — but the
        // agent being set up does not have an ID yet at this point, and the key is
        // created for whichever agent this setup produces. Narrowing it here would
        // have to guess that ID, and guessing wrong blocks the very agent the key
        // was vaulted for.
        //
        // Operators who want a narrow grant set it after setup, via the secrets
        // REST API; see docs/secrets-vault.md "Agent Grants".
        //
        // allowedHosts is the other half, and is not "*" by default: see
        // allowedHostsFor.
        secretProvider.store(ref, plaintext, "Auto-vaulted by AgentSetupService for agent: " + agentName, List.of("*"), allowedHosts);
        if (secretResolver != null) {
            secretResolver.invalidateCache(ref);
        }
        // Recorded only once the write succeeded: a name whose store threw does not
        // exist, and rollback would log a spurious "could not remove" warning for it.
        if (createdResources != null) {
            createdResources.put(registryKey, ref.keyName());
        }
        LOGGER.infof("Credential vaulted for agent '%s' (key: %s)", LogSanitizer.sanitize(agentName), LogSanitizer.sanitize(ref.keyName()));
        return ref.toReferenceString();
    }

    /**
     * The create-if-absent counterpart of {@link #storeSecret}, for a caller-chosen
     * name that must never replace what is there. Not registered for rollback: the
     * caller decides that.
     *
     * @return {@code true} if this call created the entry
     */
    private boolean storeSecretIfAbsent(SecretReference ref, String plaintext, String agentName, List<String> allowedHosts)
            throws ISecretProvider.SecretProviderException {
        // "*" for the same reason as in storeSecret: the agent has no id yet.
        boolean created = secretProvider.storeIfAbsent(ref, plaintext, "Auto-vaulted by AgentSetupService for agent: " + agentName,
                List.of("*"), allowedHosts);
        if (created) {
            if (secretResolver != null) {
                secretResolver.invalidateCache(ref);
            }
            LOGGER.infof("Credential vaulted for agent '%s' (key: %s)", LogSanitizer.sanitize(agentName), LogSanitizer.sanitize(ref.keyName()));
        }
        return created;
    }

    /**
     * Find a vault entry that already holds {@code plaintext}, so setup references
     * it instead of storing a duplicate.
     * <p>
     * Matching is on the SHA-256 checksum the vault stores alongside every entry —
     * nothing is decrypted, and the digest being compared is one this call computes
     * from a value it was already handed, so the comparison reveals nothing the
     * caller did not already know.
     * <p>
     * Only unrestricted entries qualify. A secret granted to specific agents was
     * scoped deliberately, and handing its reference to a new agent would produce a
     * config that {@code VaultGrantGate} refuses at deploy time — a reuse that
     * "works" until the moment it matters.
     * <p>
     * <b>Convergence is eventual, not immediate.</b> The scan and the write that
     * follows it are separate operations, so N setups running <em>concurrently</em>
     * with the same first-time key can all see nothing to reuse and each store
     * their own entry. Every later setup then finds one of them and reuses it, so
     * the vault stops growing — but a parallel bulk provision can still leave more
     * than one copy. Collapsing those would need a checksum reservation in the
     * persistence layer; sequential provisioning, which is what the wizard and the
     * setup API actually do, converges on the first entry immediately.
     *
     * @return the reference string of the entry to reuse, or null
     */
    private String findReusableSecret(String plaintext, List<String> allowedHosts) {
        if (!VAULT_KEY_REUSE_CHECKSUM.equalsIgnoreCase(vaultKeyReuse)) {
            return null;
        }
        try {
            // The stored checksum may be keyed (only the provider can verify it) or a
            // legacy bare SHA-256, so match through the provider rather than computing a
            // digest here — a caller no longer holds the checksum key.
            return secretProvider.listKeys(SecretReference.DEFAULT_TENANT).stream()
                    .filter(metadata -> secretProvider.matchesChecksum(
                            metadata.tenantId() == null ? SecretReference.DEFAULT_TENANT : metadata.tenantId(), metadata.checksum(), plaintext))
                    .filter(AgentSetupService::isUnrestricted)
                    .filter(metadata -> coversHosts(metadata, allowedHosts))
                    // A key setup stores is never sent as data (VaultDataPlacement), so an entry
                    // an administrator opened for that is not one either.
                    .filter(metadata -> !metadata.sendAsData())
                    // Oldest first, key name as tie-break: repeated setups with the same key
                    // must converge on ONE entry, so the choice cannot depend on listing order.
                    .min(Comparator
                            .<SecretMetadata, Instant>comparing(
                                    metadata -> metadata.createdAt() == null ? Instant.EPOCH : metadata.createdAt())
                            .thenComparing(SecretMetadata::keyName))
                    .map(metadata -> new SecretReference(
                            metadata.tenantId() == null ? SecretReference.DEFAULT_TENANT : metadata.tenantId(), metadata.keyName())
                            .toReferenceString())
                    .orElse(null);
        } catch (Exception e) {
            // Reuse is an optimisation, never a gate: if the vault cannot be listed,
            // fall through and store a new entry rather than failing the setup.
            LOGGER.debugf("Could not scan the vault for a reusable API key: %s", e.getMessage());
            return null;
        }
    }

    /**
     * {@code SetupResult.resources} key under which a non-fatal problem with the
     * vault key the new agent points at is returned to the caller — the key does
     * not exist, or it is granted only to other agents. Both end the same way, in
     * an agent that was created successfully and cannot use its credential, so both
     * belong in the response: {@code resources} is already the channel for
     * {@code deployWarning}/{@code deployError}, and a server-side log line alone
     * does not reach the caller. Only one vault key is resolved per setup, so the
     * two cases cannot collide over this entry.
     */
    static final String VAULT_WARNING = "vaultWarning";

    /**
     * A pass-through {@code apiKey} reference is accepted as-is — that has always
     * been the contract, and callers may legitimately vault the key after setup or
     * hold it under a tenant this check cannot see. But by far the commonest cause
     * of a dangling reference is a typo in a paste, and the result is an agent that
     * deploys fine and fails on its first turn. Say so now, while the caller is
     * still looking. Likewise for a grant the new agent cannot satisfy — see
     * {@link #warnIfRestricted}.
     */
    private void checkReferencedSecret(SecretReference ref, String agentName, Map<String, Object> resources) {
        if (!secretProvider.isAvailable()) {
            return;
        }
        try {
            warnIfRestricted(secretProvider.getMetadata(ref), agentName, resources);
        } catch (ISecretProvider.SecretNotFoundException e) {
            warn(resources, agentName, "Vault key '" + ref.keyName() + "' does not exist. The agent was created, but cannot resolve its "
                    + "API key at runtime until that secret is stored (secrets REST API).");
        } catch (ISecretProvider.GrantIntegrityException e) {
            warn(resources, agentName, "The agent was created, but cannot use its API key yet. " + vaultRefusal(ref, e));
        } catch (ISecretProvider.SecretProviderException e) {
            LOGGER.debugf("Could not check vault key '%s': %s", LogSanitizer.sanitize(ref.keyName()), e.getMessage());
        }
    }

    /**
     * The checksum path simply skips a narrowly granted entry, but a caller who
     * NAMED one, or pasted its reference, meant it — and a brand-new agent's ID
     * cannot be in any grant list that already exists, so under
     * {@code eddi.vault.grant-enforcement=enforce} the deployment WILL be blocked.
     * That is not a reason to refuse the setup: the legitimate flow is exactly
     * setup without deploy, widen the grant to the new agent ID, then deploy. It is
     * a reason to say so now, in the response as well as the log, instead of
     * letting the caller discover it as {@code deployed: false}.
     */
    private void warnIfRestricted(SecretMetadata metadata, String agentName, Map<String, Object> resources) {
        if (metadata == null || isUnrestricted(metadata)) {
            return;
        }
        warn(resources, agentName, "Vault key '" + metadata.keyName() + "' is granted only to " + metadata.allowedAgents()
                + ". The agent being created cannot be on that list yet, so with eddi.vault.grant-enforcement=enforce its "
                + "deployment will be blocked until the grant is widened to the new agent's ID — PUT /secretstore/secrets/"
                // The concrete path, not the template: an operator copies this line
                // straight into curl, and {tenantId}/{keyName} would 404 there.
                + metadata.tenantId() + "/" + metadata.keyName()
                + "/grant, which does not need the secret's value (add ?dryRun=true to preview it first).");
    }

    /** Log a non-fatal vault problem and return it to the caller. */
    private void warn(Map<String, Object> resources, String agentName, String warning) {
        LOGGER.warnf("Agent '%s': %s", LogSanitizer.sanitize(agentName), LogSanitizer.sanitize(warning));
        if (resources != null) {
            resources.put(VAULT_WARNING, warning);
        }
    }

    /**
     * Same charset the secrets REST API enforces, so a name created here stays
     * addressable there.
     */
    private static final Pattern VALID_SECRET_NAME = Pattern.compile("[a-zA-Z0-9._-]{1,128}");

    /**
     * A reference the generated httpcalls resolve in a header: vault (and its
     * legacy spelling), connection, global variable, caller identity, or the turn's
     * secret context ({@code ${context:userToken}}, the per-user token of a
     * deployment whose own OIDC is off).
     */
    private static final Pattern SUPPORTED_REFERENCE = Pattern.compile("\\$\\{(?:vault|eddivault|connection|vars|caller|context):[^}\\s]+}");

    /**
     * An {@code apiAuth} that is only a reference, optionally after an
     * authorization scheme ({@code Bearer ${vault:crm-token}}).
     */
    private static final Pattern API_AUTH_REFERENCE = Pattern
            .compile("(?:[A-Za-z][A-Za-z0-9-]*\\s+)?\\$\\{(?:vault|eddivault|connection|vars|caller|context):[^}\\s]+}");

    private static void validateSecretName(String value, String label) throws AgentSetupException {
        if (value == null || !VALID_SECRET_NAME.matcher(value).matches()) {
            throw new AgentSetupException(label + " must match [a-zA-Z0-9._-]{1,128}, got: " + value);
        }
    }

    /**
     * The reference, or null when the value is a plaintext key. Guards what reaches
     * {@link SetupResult}: with the vault disabled the "effective api key" IS the
     * caller's secret, and echoing that back in an HTTP response body would put it
     * through every proxy log between here and the client.
     */
    private static String vaultReferenceOrNull(String effectiveApiKey) {
        return effectiveApiKey != null && isVaultReference(effectiveApiKey) ? effectiveApiKey : null;
    }

    /**
     * {@code allowedAgents} unset, empty or {@code ["*"]} — usable by any agent.
     */
    private static boolean isUnrestricted(SecretMetadata metadata) {
        // Delegates rather than repeating the three shapes, so this cannot drift from
        // the deploy-time check's idea of "everyone".
        return SecretMetadata.grantsAllAgents(metadata.allowedAgents());
    }

    /**
     * Where a secret this setup vaults may be sent.
     *
     * @param requested
     *            the request's {@code allowedHosts}: {@code null} to derive,
     *            {@code ["*"]} for no restriction, else the exact list
     * @param derived
     *            what {@link SetupSecretHosts} worked out from the request — the
     *            base URL the admin typed, or the provider's own endpoint —
     *            {@code null} when it could not
     * @param field
     *            the request field the secret came from, for the message
     */
    record HostRule(List<String> requested, List<String> derived, String field) {
    }

    /**
     * The requested list that applies to the {@code apiAuth} secret of
     * {@code /setup-api}. The request's {@code allowedHosts} names where the LLM
     * {@code apiKey} may go; the {@code apiAuth} credential goes to the API the
     * generated httpcalls call, whose hosts are known exactly from their target
     * servers. Applying an explicit LLM list to it as well locked the credential to
     * the model provider, and every generated call was then refused. So only an
     * explicit {@code ["*"]} — "store it open", said out loud — carries over; any
     * other list leaves {@code apiAuth} to its derived hosts.
     */
    static List<String> apiAuthRequestedHosts(List<String> requested) {
        return SetupSecretHosts.isExplicitlyUnrestricted(requested) ? requested : null;
    }

    /**
     * The {@code allowedHosts} a newly vaulted secret is stored with, or
     * {@code null} for none.
     * <p>
     * A wizard key used to be stored with none, so any editor could copy the
     * reference into a configuration pointed at their own host and receive the key
     * (security review 2026-10-17, H1). Now the list is derived from the request,
     * and an unrestricted secret is created only when the request says
     * {@code allowedHosts: ["*"]} — or, outside {@code grant-enforcement=enforce},
     * when nothing could be derived, with a warning. That is the same rule
     * {@code allowedAgents} follows on the secrets REST API.
     */
    List<String> allowedHostsFor(HostRule rule) throws AgentSetupException {
        List<String> requested = rule == null ? null : rule.requested();
        String field = rule == null ? "the secret" : rule.field();
        if (requested != null) {
            if (SetupSecretHosts.isExplicitlyUnrestricted(requested)) {
                LOGGER.warnf("[SECURITY] Setup stores %s with no destination restriction (allowedHosts [\"*\"] requested): any configuration "
                        + "that references it may send it to any host.", field);
                return null;
            }
            if (requested.isEmpty()) {
                throw new AgentSetupException("allowedHosts must not be empty. List the host[:port] values " + field + " may be sent to, or "
                        + "send [\"*\"] to store it with no destination restriction.");
            }
            try {
                return VaultHostAllowlist.validatedHosts(requested);
            } catch (IllegalArgumentException e) {
                throw new AgentSetupException("Invalid allowedHosts: " + e.getMessage() + " Send [\"*\"] alone for no restriction.", e);
            }
        }
        if (rule != null && rule.derived() != null && !rule.derived().isEmpty()) {
            return rule.derived();
        }
        if (VaultGrantGate.Mode.parseStrict(grantEnforcement) == VaultGrantGate.Mode.ENFORCE) {
            throw new AgentSetupException("Setup cannot tell where " + field + " is meant to be sent, so it would be stored with no destination "
                    + "restriction, which eddi.vault.grant-enforcement=enforce does not do silently. Pass the endpoint (baseUrl / llmBaseUrl "
                    + "/ apiBaseUrl), or allowedHosts with the host[:port] values it may go to, or allowedHosts [\"*\"] to allow any host.");
        }
        LOGGER.warnf("[SECURITY] Setup stores %s with no destination restriction: no endpoint was given and none is known for the provider. "
                + "Restrict it with PUT /secretstore/secrets/{tenant}/{key}/grant {\"allowedHosts\": [...]}.", field);
        return null;
    }

    /**
     * Whether an existing entry is restricted exactly as the one setup would store:
     * an unrestricted entry for an unrestricted wish, otherwise a restricted entry
     * with the same hosts. Reusing a legacy, unrestricted wizard key for a new
     * agent would carry the exposure forward; reusing a wider list would too, by
     * less.
     */
    private static boolean coversHosts(SecretMetadata metadata, List<String> wanted) {
        boolean restricted = SecretMetadata.restrictsHosts(metadata.allowedHosts());
        if (wanted == null) {
            return !restricted;
        }
        if (!restricted) {
            return false;
        }
        var stored = metadata.allowedHosts().stream().filter(Objects::nonNull).map(h -> h.trim().toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());
        return stored.equals(new HashSet<>(wanted));
    }

    /**
     * True when the whole string is a {@code ${vault:...}} reference, not merely
     * contains one — {@code "plaintext${vault:key}"} is not a reference.
     */
    private static boolean isVaultReference(String value) {
        return SecretReference.isVaultReference(value) && SecretReference.compiledPattern().matcher(value).matches();
    }

    /**
     * Build the postResponse that extracts structured data from LLM JSON output.
     */
    public PostResponse buildPostResponse(boolean quickReplies, boolean sentiment) {
        var postResponse = new PostResponse();

        var outputInstruction = new OutputBuildingInstruction();
        outputInstruction.setIterationObjectName("obj");
        outputInstruction.setTemplateFilterExpression("");
        outputInstruction.setOutputType("text");
        outputInstruction.setOutputValue("{aiOutput." + RESPONSE_TEXT_FIELD + "}");
        postResponse.setOutputBuildInstructions(List.of(outputInstruction));

        if (quickReplies) {
            var qrInstruction = new QuickRepliesBuildingInstruction();
            qrInstruction.setPathToTargetArray("aiOutput.quickReplies");
            qrInstruction.setIterationObjectName("quickReply");
            qrInstruction.setTemplateFilterExpression("");
            qrInstruction.setQuickReplyValue("{quickReply}");
            qrInstruction.setQuickReplyExpressions("trigger(quick_reply)");
            postResponse.setQrBuildInstructions(List.of(qrInstruction));
        }

        return postResponse;
    }

    /**
     * Create output set with a CONVERSATION_START intro message.
     */
    public OutputConfigurationSet createOutputConfig(String introMessage) {
        var textItem = new TextOutputItem(introMessage, 0);

        var output = new OutputConfiguration.Output();
        output.setValueAlternatives(List.of(textItem));

        var outputEntry = new OutputConfiguration();
        outputEntry.setAction("CONVERSATION_START");
        outputEntry.setTimesOccurred(0);
        outputEntry.setOutputs(List.of(output));

        var outputSet = new OutputConfigurationSet();
        outputSet.setOutputSet(List.of(outputEntry));
        return outputSet;
    }

    /**
     * Create a minimal McpCallsConfiguration for a single MCP server URL.
     */
    public McpCallsConfiguration createMcpCallsConfig(String mcpServerUrl) {
        var config = new McpCallsConfiguration();
        config.setMcpServerUrl(mcpServerUrl);
        config.setTransport("http");
        config.setTimeoutMs(30000L);
        return config;
    }

    /**
     * Create workflow with parser + behavior + [httpcalls...] + [mcpcalls...] +
     * langchain [+ output].
     */
    public WorkflowConfiguration createWorkflowConfig(String parserLocation, String behaviorLocation, List<String> httpCallsLocations,
                                                      List<String> mcpCallsLocations, String langchainLocation, String outputLocation) {
        var extensions = new ArrayList<WorkflowConfiguration.WorkflowStep>();

        if (parserLocation != null) {
            var parser = new WorkflowConfiguration.WorkflowStep();
            parser.setType(URI.create("eddi://ai.labs.parser"));
            parser.setConfig(Map.of("uri", parserLocation));
            extensions.add(parser);
        }

        var behavior = new WorkflowConfiguration.WorkflowStep();
        behavior.setType(URI.create("eddi://ai.labs.behavior"));
        behavior.setConfig(Map.of("uri", behaviorLocation));
        extensions.add(behavior);

        if (httpCallsLocations != null) {
            for (String httpCallsLocation : httpCallsLocations) {
                var httpCalls = new WorkflowConfiguration.WorkflowStep();
                httpCalls.setType(URI.create("eddi://ai.labs.httpcalls"));
                httpCalls.setConfig(Map.of("uri", httpCallsLocation));
                extensions.add(httpCalls);
            }
        }

        if (mcpCallsLocations != null) {
            for (String mcpCallsLocation : mcpCallsLocations) {
                var mcpCalls = new WorkflowConfiguration.WorkflowStep();
                mcpCalls.setType(URI.create("eddi://ai.labs.mcpcalls"));
                mcpCalls.setConfig(Map.of("uri", mcpCallsLocation));
                extensions.add(mcpCalls);
            }
        }

        var langchain = new WorkflowConfiguration.WorkflowStep();
        langchain.setType(URI.create("eddi://ai.labs.llm"));
        langchain.setConfig(Map.of("uri", langchainLocation));
        extensions.add(langchain);

        if (outputLocation != null) {
            var output = new WorkflowConfiguration.WorkflowStep();
            output.setType(URI.create("eddi://ai.labs.output"));
            output.setConfig(Map.of("uri", outputLocation));
            extensions.add(output);
        }

        var config = new WorkflowConfiguration();
        config.setWorkflowSteps(extensions);
        return config;
    }

    // ==================== Static Utility Methods ====================

    /**
     * Refuse a provider setup cannot turn into a working agent, before anything is
     * created or vaulted.
     * <p>
     * {@code gemini-vertex} needs a GCP {@code projectId} and {@code location}
     * (langchain4j refuses to build the model without either), and neither setup
     * request carries them. Setup used to accept it anyway: it demanded an API key
     * the provider never reads, vaulted that key under a new name, and produced an
     * agent that deployed and then failed on its first turn. The caller is told how
     * to get there instead.
     */
    static void rejectUnprovisionableProvider(String provider) throws AgentSetupException {
        if (provider != null && "gemini-vertex".equals(provider.trim().toLowerCase())) {
            throw new AgentSetupException("Provider 'gemini-vertex' cannot be set up here: it requires a GCP projectId and location, "
                    + "which the setup request does not carry. Create the agent with another provider, then switch its LLM "
                    + "configuration to gemini-vertex and set projectId and location there.");
        }
    }

    /**
     * A self-hosted {@code openai-compatible} endpoint has neither a default URL
     * nor a default model, so both must be named — substituting the SaaS default
     * model ({@link #DEFAULT_MODEL}) would deploy an agent that asks a vLLM server
     * for a Claude model. Checked before anything is created. {@code http://} is
     * accepted (in-cluster inference); the cloud-metadata service is not.
     *
     * @param urlField
     *            the request field the URL came from, for the message
     */
    static void requireSelfHostedEndpoint(String provider, String model, String baseUrl, String urlField) throws AgentSetupException {
        if (!OpenAiCompatibleEndpoint.isType(provider)) {
            return;
        }
        if (isNullOrBlank(model)) {
            throw new AgentSetupException("Provider '" + OpenAiCompatibleEndpoint.TYPE + "' requires model — the model id your server "
                    + "serves, e.g. 'ibm-granite/granite-4.0-h-small'; there is no default for a self-hosted endpoint");
        }
        if (isNullOrBlank(baseUrl)) {
            throw new AgentSetupException("Provider '" + OpenAiCompatibleEndpoint.TYPE + "' requires " + urlField
                    + " — the URL of the server's OpenAI API, e.g. 'http://vllm.inference.svc:8000/v1'");
        }
        if (!UrlValidationUtils.isValidHttpUrl(baseUrl.trim())) {
            throw new AgentSetupException(urlField + " must be a valid http(s) URL");
        }
        try {
            UrlValidationUtils.rejectCloudMetadataTarget(baseUrl.trim());
        } catch (IllegalArgumentException e) {
            throw new AgentSetupException(e.getMessage(), e);
        }
    }

    /**
     * Check if the given provider is a local LLM (no API key needed).
     */
    public static boolean isLocalLlmProvider(String provider) {
        if (provider == null || provider.isBlank())
            return false;
        String normalized = provider.trim().toLowerCase();
        // Providers that don't require an apiKey parameter:
        // - ollama/jlama: local inference
        // - bedrock: AWS credential chain (env vars, IAM roles)
        // - oracle-genai: OCI config file (~/.oci/config)
        // - openai-compatible: a self-hosted server; many need no key, so it is
        // optional
        return "ollama".equals(normalized) || "jlama".equals(normalized) || "bedrock".equals(normalized) || "oracle-genai".equals(normalized)
                || OpenAiCompatibleEndpoint.isType(normalized);
    }

    /**
     * Build the promptResponseJson format instruction for the LLM. Returns null if
     * neither feature is enabled.
     */
    public static String buildPromptResponseJson(boolean quickReplies, boolean sentiment) {
        if (!quickReplies && !sentiment) {
            return null;
        }

        var schema = new LinkedHashMap<String, Object>();
        schema.put(RESPONSE_TEXT_FIELD, "String - your main reply to the user, optionally formatted with basic inline HTML tags for readability.");

        if (quickReplies) {
            schema.put("quickReplies",
                    List.of("short, button-like suggestions for how the user might want to respond next: "
                            + "Provide 2-4 concise quick reply buttons that are relevant to your latest answer "
                            + "and any recent user input. They should prompt fast responses or encourage deeper "
                            + "exploration (e.g., 'Yes, I agree', 'Tell me more')"));
        }

        if (sentiment) {
            var sentimentObj = new LinkedHashMap<String, Object>();
            sentimentObj.put("score", "Float - range from -1.0 (very negative) to +1.0 (very positive)");
            sentimentObj.put("trend", "String - e.g., 'improved', 'worsened', or 'unchanged'");
            sentimentObj.put("emotions", List.of("String - e.g., 'anger', 'joy', 'frustration', etc."));
            sentimentObj.put("intent", "String - e.g., 'complaint', 'question', 'feedback', 'feature_request'");
            sentimentObj.put("urgency", "String - 'low', 'medium', or 'high'");
            sentimentObj.put("confidence", "Float - 0.0 to 1.0, how confident you are in the sentiment assessment");
            sentimentObj.put("topicTags", List.of("String - e.g., 'billing', 'shipping', 'product_quality', 'account'"));
            sentimentObj.put("userFeedback", "String - direct user feedback if present; otherwise empty");
            schema.put("sentiment", sentimentObj);
        }

        try {
            String jsonSchema = new ObjectMapper().writeValueAsString(schema);
            return "Response with one single valid JSON Object (without wrapping it in "
                    + "any formatting or markdown). Always use the following json structure as response:" + jsonSchema;
        } catch (JsonProcessingException e) {
            throw new RuntimeException("Failed to serialize JSON schema", e);
        }
    }

    // ==================== Private Helpers ====================

    record ResolvedParams(String providerType, String modelId, boolean shouldDeploy, Deployment.Environment env) {
    }

    /**
     * {@link #resolveParams} with the environment rejection mapped onto the
     * service's validation channel, so an unknown environment is reported to the
     * caller as a bad request naming the valid values instead of escaping as an
     * unchecked exception (a 500 / "check server logs").
     */
    ResolvedParams resolveParamsValidated(String provider, String model, Boolean deploy, String environment) throws AgentSetupException {
        try {
            return resolveParams(provider, model, deploy, environment);
        } catch (IllegalArgumentException e) {
            throw new AgentSetupException(e.getMessage(), e);
        }
    }

    /**
     * The model to use for {@code provider} when none was named: a named
     * OpenAI-compatible provider's own preset default (falling back to
     * {@link #DEFAULT_MODEL} would hand e.g. xAI a Claude model name), otherwise
     * {@link #DEFAULT_MODEL}.
     */
    public static String defaultModelFor(String provider) {
        return OpenAiCompatibleProviders.find(provider).map(OpenAiCompatibleProvider::defaultModel).orElse(DEFAULT_MODEL);
    }

    /**
     * Resolve the caller-supplied setup parameters, applying defaults.
     * <p>
     * The environment is parsed with {@link Deployment.Environment#parseStrict} —
     * the single strict parser shared with the MCP tools. An unknown value (a typo
     * such as {@code "staging"}) is rejected instead of silently resolving to
     * production, which would create <em>and deploy</em> the agent to the live
     * environment. Callers turn the {@link IllegalArgumentException} into an
     * {@link AgentSetupException}, i.e. a 400 with an actionable message.
     *
     * @throws IllegalArgumentException
     *             if {@code environment} is neither blank nor a known environment
     */
    ResolvedParams resolveParams(String provider, String model, Boolean deploy, String environment) {
        String resolvedProvider = provider != null && !provider.isBlank() ? provider.trim().toLowerCase() : DEFAULT_PROVIDER;
        String resolvedModel = model != null && !model.isBlank() ? model.trim() : defaultModelFor(resolvedProvider);
        return new ResolvedParams(resolvedProvider, resolvedModel, deploy == null || deploy, Deployment.Environment.parseStrict(environment));
    }

    /**
     * Refuses {@code grantReferencedSecrets} for anyone but an administrator,
     * before anything is created. The REST resource is admin-only already; this
     * holds for every in-process caller too, so the flag can never become a way for
     * a non-admin, or a model, to widen a grant.
     */
    void requireAdminForGrants(Boolean grantReferencedSecrets) throws AgentSetupException {
        if (Boolean.TRUE.equals(grantReferencedSecrets) && (resourceAccessGuard == null || !resourceAccessGuard.isAdmin())) {
            throw new AgentSetupForbiddenException("grantReferencedSecrets adds the new agent to the grant of the vault secrets it uses, "
                    + "which only an administrator (eddi-admin) may do. Leave it unset: the response then names each secret and the "
                    + "grant call an administrator can make for this agent.");
        }
    }

    /**
     * The tail every setup shares: settle the grants when asked, then deploy.
     * <p>
     * The grant runs on the agent just created, so the deploy right after it
     * succeeds. Without the flag a refused deploy now reports the structured
     * failure — which secret, which call — together with the new agent's id, so the
     * caller can grant and redeploy THIS agent instead of running the setup again
     * and creating another one that is refused the same way.
     */
    private void grantAndDeploy(SetupResult.Builder resultBuilder, Map<String, Object> createdResources, ResolvedParams params, String agentId,
                                int agentVersion, Boolean grantReferencedSecrets) {
        if (agentId == null) {
            return;
        }
        if (Boolean.TRUE.equals(grantReferencedSecrets)) {
            List<String> granted = grantReferencedSecrets(agentId, agentVersion, createdResources);
            if (!granted.isEmpty()) {
                resultBuilder.grantedSecrets(granted);
            }
        }
        if (params.shouldDeploy) {
            var deployResult = deployAndWait(params.env, agentId, agentVersion);
            if (deployResult.remove("deploymentFailure") instanceof DeploymentFailure failure) {
                resultBuilder.deploymentFailure(failure);
            }
            createdResources.putAll(deployResult);
            resultBuilder.deployed((Boolean) deployResult.getOrDefault("deployed", false));
            resultBuilder.deploymentStatus((String) deployResult.getOrDefault("deploymentStatus", "UNKNOWN"));
        }
    }

    /**
     * Adds {@code agentId} to the grant of every restricted vault secret its
     * configuration references and is not yet granted. A secret open to every agent
     * is never in that set (the checker reports only real violations) and
     * {@link VaultGrantService} would leave it untouched anyway. Each change is
     * audited by the service.
     * <p>
     * A grant that fails is reported, not thrown: the agent exists, the deploy that
     * follows names what is still missing, and rolling the whole setup back over it
     * would throw away a correct agent.
     *
     * @return the references whose grant was extended
     */
    List<String> grantReferencedSecrets(String agentId, int agentVersion, Map<String, Object> createdResources) {
        if (vaultGrantGate == null || vaultGrantService == null) {
            return List.of();
        }
        List<String> granted = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        String actor = resourceAccessGuard != null ? resourceAccessGuard.currentPrincipal() : null;
        for (String reference : vaultGrantGate.check(agentId, agentVersion).ungranted()) {
            SecretReference secret = VaultGrantGate.parseVaultReference(reference);
            if (secret == null) {
                failed.add(reference);
                continue;
            }
            try {
                if (vaultGrantService.grantAgent(secret, agentId, actor, "setup", false).changed()) {
                    granted.add(reference);
                }
            } catch (Exception e) {
                LOGGER.warnf("Could not add Agent %s to the grant of %s: %s", LogSanitizer.sanitize(agentId), LogSanitizer.sanitize(reference),
                        LogSanitizer.sanitize(e.getMessage()));
                failed.add(reference);
            }
        }
        if (!failed.isEmpty()) {
            createdResources.put("grantWarning", "Could not add the agent to the grant of: " + String.join(", ", failed)
                    + ". The deploy result names what is still missing.");
        }
        return granted;
    }

    /**
     * Deploy an agent and wait for completion.
     */
    Map<String, Object> deployAndWait(Deployment.Environment env, String agentId, int agentVersion) {
        var result = new LinkedHashMap<String, Object>();
        result.put("environment", env.name());
        try {
            Response response = agentAdmin.deployAgent(env, agentId, agentVersion, true, true);
            int httpStatus = response.getStatus();

            if (httpStatus == 200) {
                try {
                    @SuppressWarnings("unchecked")
                    var body = (Map<String, Object>) response.getEntity();
                    String deployStatus = body != null && body.containsKey("status") ? body.get("status").toString() : "UNKNOWN";
                    result.put("deployed", "READY".equals(deployStatus));
                    result.put("deploymentStatus", deployStatus);
                    if (body != null && body.containsKey("error")) {
                        result.put("deployError", body.get("error").toString());
                    }
                    DeploymentFailure failure = body != null && body.get("failure") instanceof DeploymentFailure f ? f : null;
                    if (failure != null) {
                        result.put("deploymentFailure", failure);
                    }
                    if (!"READY".equals(deployStatus)) {
                        String warning;
                        if (failure != null && failure.isGrantMissing()) {
                            // Specific, and pointing at THIS agent: retrying the setup would
                            // only create another agent that is refused the same way.
                            warning = "Agent " + agentId + " was created but not deployed: " + failure.message()
                                    + " Grant it and deploy this agent again (POST /administration/" + env + "/deploy/" + agentId + "?version="
                                    + agentVersion + "); do not run the setup again, which would create another agent.";
                        } else {
                            warning = "Agent created but deployment status is " + deployStatus + ". Check Agent configuration and credentials.";
                            if (body != null && body.containsKey("error")) {
                                warning += " Error: " + body.get("error");
                            }
                        }
                        result.put("deployWarning", warning);
                    }
                } catch (Exception parseError) {
                    LOGGER.debug("Could not parse deploy response", parseError);
                    result.put("deployed", false);
                    result.put("deploymentStatus", "UNKNOWN");
                    result.put("deployWarning", "Deploy returned 200 but could not parse status.");
                }
            } else if (httpStatus == 202) {
                result.put("deployed", false);
                result.put("deploymentStatus", "IN_PROGRESS");
                result.put("deployWarning", "Deployment accepted but not yet complete.");
            } else {
                result.put("deployed", false);
                result.put("deployError", "Unexpected deploy response: HTTP " + httpStatus);
            }
        } catch (Exception deployError) {
            // Match the QuotaRefusal marker rather than one concrete class: the
            // accounting-outage refusal is a sibling of QuotaExceededException, not a
            // subclass, so a catch naming only the latter drops a store outage into
            // the generic branch below.
            if (deployError instanceof QuotaRefusal) {
                // agentAdmin is the CDI bean, not an HTTP proxy, so no exception mapper
                // runs here. Surface the reason verbatim — it is actionable ("undeploy an
                // agent first") and the generic branch would hide it behind "check the
                // logs", leaving an agent designer or a sub-agent-creating model unable
                // to self-correct.
                LOGGER.warn("Deploy refused by quota layer for Agent " + LogSanitizer.sanitize(agentId) + ": "
                        + LogSanitizer.sanitize(deployError.getMessage()));
                result.put("deployed", false);
                result.put("deployError", deployError.getMessage());
            } else {
                LOGGER.warn("Deploy failed for Agent " + LogSanitizer.sanitize(agentId), deployError);
                result.put("deployed", false);
                result.put("deployError", "Deployment failed. Check server logs for details.");
            }
        }
        return result;
    }

    private void patchDescriptor(String id, int version, String name) {
        if (id == null)
            return;
        try {
            var patchDoc = new DocumentDescriptor();
            patchDoc.setName(name);

            var patch = new PatchInstruction<DocumentDescriptor>();
            patch.setOperation(PatchInstruction.PatchOperation.SET);
            patch.setDocument(patchDoc);
            getRestStore(IRestDocumentDescriptorStore.class).patchDescriptor(id, version, patch);
        } catch (Exception e) {
            LOGGER.warn("patchDescriptor failed for " + id, e);
        }
    }

    private <T> T getRestStore(Class<T> clazz) {
        try {
            return restInterfaceFactory.get(clazz);
        } catch (RestInterfaceFactory.RestInterfaceFactoryException e) {
            throw new RuntimeException("Failed to get REST proxy for " + clazz.getSimpleName(), e);
        }
    }

    static String extractIdFromLocation(String location) {
        if (location == null || location.isBlank())
            return null;
        String path = location.contains("?") ? location.substring(0, location.indexOf('?')) : location;
        int lastSlash = path.lastIndexOf('/');
        return lastSlash >= 0 && lastSlash < path.length() - 1 ? path.substring(lastSlash + 1) : null;
    }

    static int extractVersionFromLocation(String location) {
        if (location == null || !location.contains("version="))
            return 1;
        try {
            int idx = location.indexOf("version=") + "version=".length();
            int end = location.indexOf('&', idx);
            String ver = end > 0 ? location.substring(idx, end) : location.substring(idx);
            return Integer.parseInt(ver.trim());
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    /**
     * Exception thrown when agent setup fails.
     */
    public static class AgentSetupException extends Exception {
        public AgentSetupException(String message) {
            super(message);
        }

        public AgentSetupException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * The caller may not ask for what the request asks — mapped to 403, not the 400
     * a plain {@link AgentSetupException} gets.
     */
    public static class AgentSetupForbiddenException extends AgentSetupException {
        public AgentSetupForbiddenException(String message) {
            super(message);
        }
    }

    /**
     * Setup failed for a reason that is not the caller's: a store, the vault or the
     * deployment threw something unexpected. Mapped to 500, not the 400 a plain
     * {@link AgentSetupException} gets.
     * <p>
     * The cause's message is never part of this message. It was written for an
     * operator, not the caller — a database timeout names the replica it waited
     * for, a vault provider echoes its backend's error — so
     * {@link #internalFailure} logs the full cause at ERROR under a correlation id,
     * and the message carries only a sentence safe to show plus that id. The cause
     * is still attached, for code that inspects it.
     */
    public static class AgentSetupInternalException extends AgentSetupException {
        private final String correlationId;

        private AgentSetupInternalException(String message, Throwable cause, String correlationId) {
            super(message, cause);
            this.correlationId = correlationId;
        }

        /**
         * Logs {@code cause} under a fresh correlation id and returns the exception to
         * throw. {@code safeMessage} must not contain any text taken from the cause.
         */
        public static AgentSetupInternalException internalFailure(String safeMessage, Throwable cause) {
            String correlationId = UUID.randomUUID().toString();
            LOGGER.errorf(cause, "%s [correlationId=%s]", LogSanitizer.sanitize(safeMessage), correlationId);
            return new AgentSetupInternalException(safeMessage + " (correlationId: " + correlationId + ")", cause, correlationId);
        }

        public String correlationId() {
            return correlationId;
        }
    }
}
