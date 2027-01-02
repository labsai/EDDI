/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.setup;

import ai.labs.eddi.configs.workflows.rest.RestWorkflowStore;
import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.LenientConfigWrite;
import ai.labs.eddi.configs.agents.IRestAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.rest.RestAgentStore;
import ai.labs.eddi.configs.apicalls.IRestApiCallsStore;
import ai.labs.eddi.configs.apicalls.model.ApiCall;
import ai.labs.eddi.configs.apicalls.model.ApiCallsConfiguration;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.hitl.HitlConfigValidation;
import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.configs.llm.IRestLlmStore;
import ai.labs.eddi.configs.llm.rest.RestLlmStore;
import ai.labs.eddi.configs.workflows.IRestWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalPatterns;
import ai.labs.eddi.engine.mcp.McpApiToolBuilder;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.runtime.client.factory.IRestInterfaceFactory;
import ai.labs.eddi.engine.runtime.client.factory.RestInterfaceFactory;
import ai.labs.eddi.engine.security.spaces.DescriptorAccess;
import ai.labs.eddi.engine.setup.AgentSetupService.AgentSetupException;
import ai.labs.eddi.engine.setup.AgentSetupService.AgentSetupInternalException;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.templating.TemplateEscaping;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.utils.RestUtilities;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.spi.CDI;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.net.URI;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Re-sync of an agent created by {@code setup-api} from a newer OpenAPI spec:
 * {@code POST /administration/agents/{agentId}/setup-api/sync}.
 * <p>
 * Only the httpcalls configurations setup stamped with
 * {@link ApiCallsConfiguration.OpenApiOrigin} are regenerated. Everything else
 * stays as the integrator left it: the LLM task (prompt, model, parameters,
 * {@code toolQuotas}, {@code responseSchema}, guardrails — only its
 * {@code tools} list and the generated API summary at the end of the system
 * prompt are rewritten), hand-written httpcalls, MCP calls and every agent
 * field. The new agent version is saved as <b>compatible</b>, so running
 * conversations move to it on their next turn once it is deployed.
 * <p>
 * Two refusals, both before anything is written:
 * <ul>
 * <li>a removed tool that something still names — a {@code toolQuotas} rule, a
 * {@code toolApprovals} exemption or {@code requireApproval} rule (agent or
 * task level), a tool-result guardrail exemption — is reported by reference and
 * the sync fails with 400. The same holds for a tool whose name survives but
 * now calls a different endpoint (a reused operationId): a reference by that
 * name would silently move to the other endpoint, so it is refused too;</li>
 * <li>an agent without any marked configuration (hand-written, or created
 * before the marker existed) is refused with how to add the marker.</li>
 * </ul>
 * The gate is never weakened: the agent's stored {@code hitlConfig} is kept,
 * and the request's {@code requireApproval} patterns are only ever added to it,
 * so method-based rules ({@code http.post:*}) gate new write endpoints the
 * moment they appear.
 * <p>
 * Deliberately not an MCP tool and not in the Platform Operator's allow-list:
 * one call rewrites an agent's toolset.
 */
@ApplicationScoped
public class ApiAgentSyncService {

    private static final Logger LOGGER = Logger.getLogger(ApiAgentSyncService.class);

    static final String HTTPCALLS_STEP_TYPE = "eddi://ai.labs.httpcalls";
    static final String LLM_STEP_TYPE = "eddi://ai.labs.llm";
    private static final String SUMMARY_START = "Available API endpoints (";

    private final IRestInterfaceFactory restInterfaceFactory;
    private final AgentSetupService setupService;
    private final ObjectMapper comparison = new ObjectMapper();

    /**
     * The local agent store, for reading the agent this sync writes back without
     * the read-redaction (see {@link RestAgentStore#readUnredacted}). Same access
     * check. Field-injected; {@code null} in tests built with {@code new}, which
     * falls back to the loopback read.
     */
    @Inject
    RestAgentStore localAgentStore;

    /**
     * The local LLM store, for the same reason: sync rewrites an LLM task's tools
     * list and API summary and writes the task back, and through the loopback
     * client an editor's copy carried the marker in place of a literal
     * {@code apiKey}, so the write was refused after the httpcalls had been
     * written. Field-injected; {@code null} in tests, which keeps the loopback
     * read.
     */
    @Inject
    RestLlmStore localLlmStore;

    /**
     * The local workflow store, for the same reason: the workflow is written back
     * too. Field-injected; {@code null} in tests built with {@code new}, which
     * falls back to the loopback read.
     */
    @Inject
    RestWorkflowStore localWorkflowStore;

    @Inject
    public ApiAgentSyncService(IRestInterfaceFactory restInterfaceFactory, AgentSetupService setupService) {
        this.restInterfaceFactory = restInterfaceFactory;
        this.setupService = setupService;
    }

    /** The agent does not exist. */
    public static class AgentSyncNotFoundException extends AgentSetupException {
        public AgentSyncNotFoundException(String message) {
            super(message);
        }
    }

    /** Removed tools are still referenced; nothing was written. */
    public static class DanglingReferencesException extends AgentSetupException {
        private final List<String> references;

        public DanglingReferencesException(List<String> references) {
            super("The new spec removes tools that the agent still references, or gives their names to other endpoints, so nothing was "
                    + "changed. Remove or update each reference (an endpoint-qualified pattern such as http.get:/path follows the endpoint, "
                    + "not the name), then sync again: " + String.join("; ", references));
            this.references = List.copyOf(references);
        }

        public List<String> references() {
            return references;
        }
    }

    /** One generated httpcalls step of the agent's workflow. */
    private record GeneratedStep(String location, String id, int version, ApiCallsConfiguration config) {
    }

    public SyncResult sync(String agentId, SyncApiAgentRequest request) throws AgentSetupException {
        if (request == null || request.openApiSpec() == null || request.openApiSpec().isBlank()) {
            throw new AgentSetupException("openApiSpec is required");
        }
        if (agentId == null || agentId.isBlank()) {
            throw new AgentSetupException("agentId is required");
        }
        try {
            HitlConfigValidation.validate(request.hitlConfig());
        } catch (IllegalArgumentException e) {
            throw new AgentSetupException("Invalid hitlConfig: " + e.getMessage(), e);
        }
        boolean dryRun = Boolean.TRUE.equals(request.dryRun());
        boolean deploy = request.deploy() == null || request.deploy();
        Deployment.Environment environment;
        try {
            environment = Deployment.Environment.parseStrict(request.environment());
        } catch (IllegalArgumentException e) {
            throw new AgentSetupException(e.getMessage(), e);
        }

        // ── Read: the agent, its workflow and the generated configurations ────────
        IRestAgentStore agentStore = rest(IRestAgentStore.class);
        Integer current = agentStore.getCurrentVersion(agentId);
        if (current == null || current < 1) {
            throw new AgentSyncNotFoundException("Agent not found: " + agentId);
        }
        AgentConfiguration agent = localAgentStore != null
                ? localAgentStore.readUnredacted(agentId, current)
                : agentStore.readAgent(agentId, current);
        if (agent == null || agent.getWorkflows() == null) {
            throw new AgentSyncNotFoundException("Agent not found: " + agentId + " version " + current);
        }

        IRestWorkflowStore workflowStore = rest(IRestWorkflowStore.class);
        IRestApiCallsStore apiCallsStore = rest(IRestApiCallsStore.class);
        URI workflowUri = null;
        WorkflowConfiguration workflow = null;
        Map<String, GeneratedStep> generatedByGroup = new LinkedHashMap<>();
        for (URI candidate : agent.getWorkflows()) {
            WorkflowConfiguration read = RestWorkflowStore.readUnredacted(localWorkflowStore != null ? localWorkflowStore : workflowStore,
                    idOf(candidate.toString()), versionOf(candidate.toString()));
            if (read == null || read.getWorkflowSteps() == null) {
                continue;
            }
            Map<String, GeneratedStep> found = new LinkedHashMap<>();
            for (var step : read.getWorkflowSteps()) {
                String location = stepUri(step, HTTPCALLS_STEP_TYPE);
                if (location == null) {
                    continue;
                }
                ApiCallsConfiguration config = apiCallsStore.readApiCalls(idOf(location), versionOf(location));
                if (config != null && config.getOpenApiOrigin() != null && config.getOpenApiOrigin().getGroup() != null) {
                    found.put(config.getOpenApiOrigin().getGroup(),
                            new GeneratedStep(location, idOf(location), versionOf(location), config));
                }
            }
            if (found.isEmpty()) {
                continue;
            }
            if (workflow != null) {
                throw new AgentSetupException("Agent " + agentId + " has generated httpcalls in more than one workflow; sync handles one. "
                        + "Nothing was changed.");
            }
            workflowUri = candidate;
            workflow = read;
            generatedByGroup.putAll(found);
        }
        if (workflow == null) {
            AgentSetupService.recordSetupApi("sync", "unmarked");
            throw new AgentSetupException("Agent " + agentId + " has no httpcalls configuration generated by setup-api, so there is nothing "
                    + "sync may regenerate. Agents created before sync existed carry no marker: add \"openApiOrigin\": {\"group\": \"<tag>\", "
                    + "\"authHeader\": \"Authorization\"} to each generated httpcalls configuration (and save it), or create the agent again "
                    + "with setup-api. Nothing was changed.");
        }

        // ── Regenerate from the new spec ──────────────────────────────────────────
        String authHeader = firstNonBlank(request.apiAuthHeader(), recordedAuthHeader(generatedByGroup.values()));
        String apiAuth = request.apiAuth() != null ? request.apiAuth() : recordedApiAuth(generatedByGroup.values());
        if (apiAuth != null && apiAuth.contains(ConfigSecretRedactor.MARKER_PREFIX)) {
            // The recorded header is a plaintext credential this caller reads redacted.
            // Carrying the marker forward vaulted the MARKER as the new secret (vault on)
            // or wrote it into the headers (vault off); carrying the stored literal
            // forward instead would let the caller bind it to a new apiBaseUrl of their
            // choosing. Neither: the caller supplies the credential.
            throw new AgentSetupException("The generated httpcalls send a plaintext credential in their " + authHeader
                    + " header, which is redacted for you. Pass apiAuth (a ${vault:...} reference, or the credential) with the sync, or ask "
                    + "an eddi-admin to run it. Nothing was changed.");
        }
        McpApiToolBuilder.ApiBuildResult built;
        try {
            built = McpApiToolBuilder.parseAndBuild(request.openApiSpec(), request.endpoints(), request.apiBaseUrl(), apiAuth, authHeader,
                    setupService.specFetcher());
        } catch (IllegalArgumentException e) {
            throw new AgentSetupException("OpenAPI parsing failed: " + e.getMessage(), e);
        }
        Map<String, ApiCall> oldCalls = callsByName(generatedByGroup.values().stream().map(GeneratedStep::config).toList());

        // ── Refusals first: nothing — not even a vault entry — is written for a sync
        // that is refused. Tool names and endpoints do not depend on apiAuth, so the
        // parse above (with the value as given) is enough to judge them.
        Map<String, ApiCall> candidateCalls = callsByName(built.configsByGroup().values());
        List<String> removedNames = new ArrayList<>();
        for (String name : oldCalls.keySet()) {
            if (!candidateCalls.containsKey(name)) {
                removedNames.add(name);
            }
        }
        IRestLlmStore llmStore = rest(IRestLlmStore.class);
        Map<String, LlmConfiguration> llmByLocation = new LinkedHashMap<>();
        for (var step : workflow.getWorkflowSteps()) {
            String location = stepUri(step, LLM_STEP_TYPE);
            if (location != null) {
                LlmConfiguration llm = localLlmStore != null
                        ? localLlmStore.readUnredacted(idOf(location), versionOf(location))
                        : llmStore.readLlm(idOf(location), versionOf(location));
                if (llm != null) {
                    llmByLocation.put(location, llm);
                }
            }
        }
        List<String> dangling = danglingReferences(removedNames, oldCalls, candidateCalls, agent, llmByLocation);
        if (!dangling.isEmpty()) {
            AgentSetupService.recordSetupApi("sync", "dangling_reference");
            throw new DanglingReferencesException(dangling);
        }

        // ── The gate: re-applied, never weakened ──────────────────────────────────
        List<String> warnings = new ArrayList<>();
        List<String> gateRulesAdded = mergeGate(agent, request.hitlConfig(), warnings);
        try {
            HitlConfigValidation.validate(agent.getHitlConfig());
        } catch (IllegalArgumentException e) {
            throw new AgentSetupException("The merged hitlConfig is invalid: " + e.getMessage(), e);
        }

        // ── Vault, then regenerate with the value the calls will carry ────────────
        // Every value — the request's or the one the calls already send — goes through
        // the same vault step: a reference (what setup wrote) comes back unchanged, a
        // plaintext is vaulted (or, in a dry run, shown as a placeholder).
        setupService.requireCredentialHeader(apiAuth, authHeader, request.allowedHosts());
        Map<String, Object> vaulted = new LinkedHashMap<>();
        var targets = built.configsByGroup().values().stream().map(ApiCallsConfiguration::getTargetServerUrl).toList();
        String effectiveApiAuth = setupService.writerFor(dryRun).vaultApiAuth(apiAuth, "agent-" + agentId, vaulted,
                new AgentSetupService.HostRule(AgentSetupService.apiAuthRequestedHosts(request.allowedHosts()), SetupSecretHosts.forUrls(targets),
                        "apiAuth"));
        if (!Objects.equals(effectiveApiAuth, apiAuth)) {
            built = McpApiToolBuilder.parseAndBuild(request.openApiSpec(), request.endpoints(), request.apiBaseUrl(), effectiveApiAuth, authHeader,
                    setupService.specFetcher());
        }
        AgentSetupService.markGenerated(built, effectiveApiAuth, authHeader);

        // ── Diff ──────────────────────────────────────────────────────────────────
        Map<String, ApiCall> newCalls = callsByName(built.configsByGroup().values());
        List<String> added = new ArrayList<>();
        List<String> changed = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        for (var entry : newCalls.entrySet()) {
            ApiCall old = oldCalls.get(entry.getKey());
            if (old == null) {
                added.add(entry.getKey());
            } else if (!sameJson(old, entry.getValue())) {
                changed.add(entry.getKey());
            }
        }
        for (String name : oldCalls.keySet()) {
            if (!newCalls.containsKey(name)) {
                removed.add(name);
            }
        }

        boolean toolsChanged = !added.isEmpty() || !changed.isEmpty() || !removed.isEmpty() || !sameGroups(generatedByGroup, built)
                || !sameConfigs(generatedByGroup, built);
        if (dryRun || (!toolsChanged && gateRulesAdded.isEmpty())) {
            AgentSetupService.recordSetupApi("sync", dryRun ? "dry_run" : "unchanged");
            return new SyncResult(agentId, current, current, dryRun, added, changed, removed, gateRulesAdded, built.unusableEndpoints(),
                    built.unmatchedEndpoints(), warnings, null);
        }

        // ── Write: apicalls, LLM, workflow, agent (compatible) ────────────────────
        Map<String, Object> created = new LinkedHashMap<>(vaulted);
        List<String> createdLocations = new ArrayList<>();
        created.put("httpCallsLocations", createdLocations);
        List<String> written = new ArrayList<>();
        try {
            Map<String, String> newLocationByOld = new LinkedHashMap<>();
            List<String> addedLocations = new ArrayList<>();
            for (var entry : built.configsByGroup().entrySet()) {
                GeneratedStep old = generatedByGroup.get(entry.getKey());
                if (old == null) {
                    String location = locationOf(apiCallsStore.createApiCalls(entry.getValue()));
                    createdLocations.add(location);
                    addedLocations.add(location);
                } else if (sameJson(old.config(), entry.getValue())) {
                    newLocationByOld.put(old.location(), old.location());
                } else {
                    String location = locationOf(apiCallsStore.updateApiCalls(old.id(), old.version(), entry.getValue()));
                    written.add(location);
                    newLocationByOld.put(old.location(), location);
                }
            }
            Set<String> dropped = new LinkedHashSet<>();
            for (GeneratedStep old : generatedByGroup.values()) {
                if (!newLocationByOld.containsKey(old.location())) {
                    dropped.add(old.location());
                }
            }

            // LLM tasks: rewrite the tools list and the generated API summary only.
            Map<String, String> llmLocationByOld = new LinkedHashMap<>();
            for (var entry : llmByLocation.entrySet()) {
                LlmConfiguration llm = entry.getValue();
                boolean llmChanged = false;
                for (LlmConfiguration.Task task : llm.tasks()) {
                    List<String> tools = task.getTools();
                    if (tools == null || tools.stream().noneMatch(t -> newLocationByOld.containsKey(t) || dropped.contains(t))) {
                        continue;
                    }
                    List<String> rewritten = new ArrayList<>();
                    for (String tool : tools) {
                        if (dropped.contains(tool)) {
                            continue;
                        }
                        rewritten.add(newLocationByOld.getOrDefault(tool, tool));
                    }
                    rewritten.addAll(addedLocations);
                    if (!rewritten.equals(tools)) {
                        task.setTools(rewritten);
                        llmChanged = true;
                    }
                    if (task.getParameters() != null && task.getParameters().get("systemMessage") != null) {
                        String prompt = task.getParameters().get("systemMessage");
                        String updated = replaceApiSummary(prompt, built.apiSummary());
                        if (updated == null) {
                            warnings.add("The system prompt of LLM task '" + task.getId() + "' holds no generated API summary sync can recognise; "
                                    + "it was left unchanged.");
                        } else if (!updated.equals(prompt)) {
                            task.getParameters().put("systemMessage", updated);
                            llmChanged = true;
                        }
                    }
                }
                if (llmChanged) {
                    String location = locationOf(rewriteStored(IRestLlmStore.class, llmStore,
                            store -> store.updateLlm(idOf(entry.getKey()), versionOf(entry.getKey()), llm)));
                    written.add(location);
                    llmLocationByOld.put(entry.getKey(), location);
                }
            }

            // Workflow: same order; new groups after the last generated step.
            var steps = new ArrayList<WorkflowConfiguration.WorkflowStep>();
            int lastGenerated = -1;
            for (var step : workflow.getWorkflowSteps()) {
                String httpcalls = stepUri(step, HTTPCALLS_STEP_TYPE);
                String llmLocation = stepUri(step, LLM_STEP_TYPE);
                if (httpcalls != null && dropped.contains(httpcalls)) {
                    continue;
                }
                if (httpcalls != null && newLocationByOld.containsKey(httpcalls)) {
                    step.setConfig(withUri(step.getConfig(), newLocationByOld.get(httpcalls)));
                    steps.add(step);
                    lastGenerated = steps.size() - 1;
                    continue;
                }
                if (llmLocation != null && llmLocationByOld.containsKey(llmLocation)) {
                    step.setConfig(withUri(step.getConfig(), llmLocationByOld.get(llmLocation)));
                }
                steps.add(step);
            }
            int insertAt = lastGenerated >= 0 ? lastGenerated + 1 : firstLlmIndex(steps);
            for (String location : addedLocations) {
                var step = new WorkflowConfiguration.WorkflowStep();
                step.setType(URI.create(HTTPCALLS_STEP_TYPE));
                step.setConfig(new LinkedHashMap<>(Map.of("uri", location)));
                steps.add(insertAt++, step);
            }
            workflow.setWorkflowSteps(steps);
            String storedWorkflow = workflowUri.toString();
            WorkflowConfiguration rewrittenWorkflow = workflow;
            String workflowLocation = locationOf(rewriteStored(IRestWorkflowStore.class, workflowStore,
                    store -> store.updateWorkflow(idOf(storedWorkflow), versionOf(storedWorkflow), rewrittenWorkflow)));
            written.add(workflowLocation);

            var workflows = new ArrayList<URI>();
            for (URI uri : agent.getWorkflows()) {
                workflows.add(uri.equals(workflowUri) ? URI.create(workflowLocation) : uri);
            }
            agent.setWorkflows(workflows);
            String agentLocation = locationOf(agentStore.updateAgent(agentId, current, agent, true));
            int newVersion = versionOf(agentLocation);
            AgentSetupService.recordSetupApi("sync", "synced");

            Map<String, Object> deployment = deploy ? setupService.deployAndWait(environment, agentId, newVersion) : null;
            return new SyncResult(agentId, current, newVersion, false, added, changed, removed, gateRulesAdded, built.unusableEndpoints(),
                    built.unmatchedEndpoints(), warnings, deployment);
        } catch (RuntimeException e) {
            // Newly created httpcalls (and a newly vaulted apiAuth) are removed; new
            // versions of existing documents stay as harmless orphans nothing references,
            // because the agent was not updated.
            setupService.rollbackCreatedResources(created, "agent-" + agentId, e);
            LOGGER.warnf("Sync of agent %s failed: %s", LogSanitizer.sanitize(agentId), LogSanitizer.sanitize(e.getMessage()));
            // The cause's text goes to the log under the correlation id, not to the
            // caller; what the caller needs to act on — the agent is unchanged, and
            // which orphaned versions exist — stays in the message.
            throw AgentSetupInternalException.internalFailure("Sync failed. Agent " + agentId + " was NOT changed (still version " + current
                    + ")." + (written.isEmpty() ? "" : " Versions written that nothing references yet: " + String.join(", ", written) + "."), e);
        }
    }

    // ── Gate ────────────────────────────────────────────────────────────────────

    /**
     * Adds the request's {@code requireApproval} patterns to the agent's gate and
     * returns those that were not there. Nothing is ever removed, and no other
     * field of the request's {@code hitlConfig} is applied — an exemption there
     * would weaken the gate.
     */
    static List<String> mergeGate(AgentConfiguration agent, AgentConfiguration.HitlConfig requested, List<String> warnings) {
        List<String> addedRules = new ArrayList<>();
        ToolApprovalsConfig requestedApprovals = requested == null ? null : requested.getToolApprovals();
        if (requestedApprovals == null || requestedApprovals.getRequireApproval() == null || requestedApprovals.getRequireApproval().isEmpty()) {
            return addedRules;
        }
        if (requestedApprovals.getExempt() != null && !requestedApprovals.getExempt().isEmpty()) {
            warnings.add("hitlConfig.toolApprovals.exempt in the sync request was ignored: sync only adds gate rules. Edit the agent to change "
                    + "exemptions.");
        }
        AgentConfiguration.HitlConfig hitl = agent.getHitlConfig();
        if (hitl == null) {
            hitl = new AgentConfiguration.HitlConfig();
            agent.setHitlConfig(hitl);
        }
        ToolApprovalsConfig approvals = hitl.getToolApprovals();
        if (approvals == null) {
            approvals = new ToolApprovalsConfig();
            hitl.setToolApprovals(approvals);
        }
        List<String> rules = approvals.getRequireApproval() == null ? new ArrayList<>() : new ArrayList<>(approvals.getRequireApproval());
        for (String pattern : requestedApprovals.getRequireApproval()) {
            if (pattern != null && !rules.contains(pattern)) {
                rules.add(pattern);
                addedRules.add(pattern);
            }
        }
        approvals.setRequireApproval(rules);
        return addedRules;
    }

    // ── Dangling references ─────────────────────────────────────────────────────

    /**
     * Every reference naming a removed tool and no remaining one, and every
     * reference naming a tool by a name that now belongs to a different endpoint.
     * The second case is a reused operationId: the generator can hand a surviving
     * name to another endpoint and rename the one it used to call, so a rule
     * written for the old endpoint — a {@code requireApproval} pause above all —
     * would silently gate the new one and leave the old one ungated. A pattern with
     * a wildcard is not a reference to a tool and is never reported; an
     * endpoint-qualified pattern ({@code http.get:/path}) follows the endpoint and
     * is unaffected by a rename.
     */
    static List<String> danglingReferences(List<String> removed, Map<String, ApiCall> oldCalls, Map<String, ApiCall> newCalls,
                                           AgentConfiguration agent, Map<String, LlmConfiguration> llms) {
        List<String> found = new ArrayList<>();
        Map<String, String> rebound = reboundNames(oldCalls, newCalls);
        if (removed.isEmpty() && rebound.isEmpty()) {
            return found;
        }
        Map<String, List<String>> removedAddresses = new LinkedHashMap<>();
        removed.forEach(name -> removedAddresses.put(name, addressesOf(name, oldCalls.get(name))));
        List<String> remainingAddresses = new ArrayList<>();
        newCalls.forEach((name, call) -> remainingAddresses.addAll(addressesOf(name, call)));
        var refs = new References(removedAddresses, remainingAddresses, rebound, found);

        if (agent.getHitlConfig() != null && agent.getHitlConfig().getToolApprovals() != null) {
            checkPatterns(agent.getHitlConfig().getToolApprovals().getExempt(), "agent hitlConfig.toolApprovals.exempt", refs);
            checkPatterns(agent.getHitlConfig().getToolApprovals().getRequireApproval(), "agent hitlConfig.toolApprovals.requireApproval", refs);
        }
        for (var llm : llms.values()) {
            for (LlmConfiguration.Task task : llm.tasks()) {
                String where = "LLM task '" + task.getId() + "' ";
                if (task.getToolQuotas() != null && task.getToolQuotas().getTools() != null) {
                    for (String key : task.getToolQuotas().getTools().keySet()) {
                        if (rebound.containsKey(key)) {
                            found.add(where + "toolQuotas.tools." + key + " (tool '" + key + "' " + rebound.get(key) + ")");
                        } else if (removedAddresses.containsKey(key) && !newCalls.containsKey(key)) {
                            found.add(where + "toolQuotas.tools." + key + " (tool '" + key + "')");
                        }
                    }
                }
                if (task.getToolApprovals() != null) {
                    checkPatterns(task.getToolApprovals().getExempt(), where + "toolApprovals.exempt", refs);
                    checkPatterns(task.getToolApprovals().getRequireApproval(), where + "toolApprovals.requireApproval", refs);
                }
                if (task.getToolResultGuardrails() != null) {
                    checkPatterns(task.getToolResultGuardrails().getExemptTools(), where + "toolResultGuardrails.exemptTools", refs);
                }
            }
        }
        return found;
    }

    /** What {@link #checkPatterns} compares a reference against. */
    private record References(Map<String, List<String>> removedAddresses, List<String> remainingAddresses, Map<String, String> rebound,
            List<String> found) {
    }

    /**
     * The tool names kept by the new spec that now call a different endpoint, each
     * with a description of the move ({@code now calls GET /b instead of GET /a}).
     */
    static Map<String, String> reboundNames(Map<String, ApiCall> oldCalls, Map<String, ApiCall> newCalls) {
        Map<String, String> rebound = new LinkedHashMap<>();
        oldCalls.forEach((name, old) -> {
            ApiCall now = newCalls.get(name);
            if (now == null) {
                return;
            }
            String before = endpointOf(old);
            String after = endpointOf(now);
            if (before != null && !before.equals(after)) {
                rebound.put(name, "now calls " + (after == null ? "an unknown endpoint" : after) + " instead of " + before);
            }
        });
        return rebound;
    }

    /** {@code GET /path} for a call, or {@code null} without a method and path. */
    private static String endpointOf(ApiCall call) {
        if (call == null || call.getRequest() == null || call.getRequest().getMethod() == null || call.getRequest().getPath() == null) {
            return null;
        }
        return call.getRequest().getMethod().toUpperCase(Locale.ROOT) + " " + normalizeEndpointPath(call.getRequest().getPath());
    }

    private static void checkPatterns(List<String> patterns, String where, References refs) {
        if (patterns == null) {
            return;
        }
        Map<String, List<String>> removedAddresses = refs.removedAddresses();
        List<String> remainingAddresses = refs.remainingAddresses();
        List<String> found = refs.found();
        for (String pattern : patterns) {
            if (pattern == null || pattern.contains("*")) {
                continue;
            }
            String reboundName = null;
            for (String name : refs.rebound().keySet()) {
                if (ToolApprovalPatterns.matches(pattern, "http:" + name) || ToolApprovalPatterns.matches(pattern, name)) {
                    reboundName = name;
                    break;
                }
            }
            if (reboundName != null) {
                found.add(where + " '" + pattern + "' (tool '" + reboundName + "' " + refs.rebound().get(reboundName) + ")");
                continue;
            }
            boolean stillMatches = remainingAddresses.stream().anyMatch(address -> ToolApprovalPatterns.matches(pattern, address));
            if (stillMatches) {
                continue;
            }
            for (var entry : removedAddresses.entrySet()) {
                if (entry.getValue().stream().anyMatch(address -> ToolApprovalPatterns.matches(pattern, address))) {
                    found.add(where + " '" + pattern + "' (tool '" + entry.getKey() + "')");
                    break;
                }
            }
        }
    }

    /** The addresses the approval gate matches an httpcall tool by. */
    static List<String> addressesOf(String name, ApiCall call) {
        List<String> addresses = new ArrayList<>(3);
        if (call != null && call.getRequest() != null && call.getRequest().getMethod() != null && call.getRequest().getPath() != null) {
            addresses.add("http." + call.getRequest().getMethod().toLowerCase(Locale.ROOT) + ":"
                    + normalizeEndpointPath(call.getRequest().getPath()));
        }
        addresses.add("http:" + name);
        addresses.add(name);
        return addresses;
    }

    /**
     * The path as the approval gate keys an httpcall tool by — the rule of
     * {@code HttpCallToolsProvider.normalizeEndpointPath}, for the paths setup
     * generates: leading slash, root as {@code /}, an absolute URL reduced to its
     * path.
     */
    static String normalizeEndpointPath(String rawPath) {
        String path = rawPath.trim();
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            try {
                String extracted = URI.create(path).getPath();
                path = extracted == null ? "" : extracted;
            } catch (IllegalArgumentException unparseable) {
                return path;
            }
        }
        if (path.isEmpty()) {
            return "/";
        }
        return path.startsWith("/") ? path : "/" + path;
    }

    // ── Prompt summary ──────────────────────────────────────────────────────────

    /**
     * The prompt with its generated API summary (the unparsed block setup appended)
     * replaced by {@code newSummary}, or {@code null} when the prompt holds no such
     * block or more than one.
     */
    static String replaceApiSummary(String prompt, String newSummary) {
        String opener = "{|" + SUMMARY_START;
        int start = prompt.indexOf(opener);
        if (start < 0 || prompt.indexOf(opener, start + 1) >= 0) {
            return null;
        }
        int end = prompt.indexOf("|}", start);
        if (end < 0) {
            return null;
        }
        return prompt.substring(0, start) + TemplateEscaping.unparsedBlock(newSummary) + prompt.substring(end + 2);
    }

    // ── Helpers ─────────────────────────────────────────────────────────────────

    private static String recordedAuthHeader(Iterable<GeneratedStep> steps) {
        for (GeneratedStep step : steps) {
            String header = step.config().getOpenApiOrigin().getAuthHeader();
            if (header != null && !header.isBlank()) {
                return header;
            }
        }
        return null;
    }

    /** The value the generated calls already send in the recorded auth header. */
    private static String recordedApiAuth(Iterable<GeneratedStep> steps) {
        for (GeneratedStep step : steps) {
            String header = step.config().getOpenApiOrigin().getAuthHeader();
            if (header == null || step.config().getHttpCalls() == null) {
                continue;
            }
            for (ApiCall call : step.config().getHttpCalls()) {
                if (call.getRequest() != null && call.getRequest().getHeaders() != null && call.getRequest().getHeaders().get(header) != null) {
                    return call.getRequest().getHeaders().get(header);
                }
            }
        }
        return null;
    }

    private static Map<String, ApiCall> callsByName(Iterable<ApiCallsConfiguration> configs) {
        Map<String, ApiCall> calls = new LinkedHashMap<>();
        for (ApiCallsConfiguration config : configs) {
            if (config.getHttpCalls() != null) {
                config.getHttpCalls().forEach(call -> calls.put(call.getName(), call));
            }
        }
        return calls;
    }

    private boolean sameJson(Object a, Object b) {
        return comparison.valueToTree(a).equals(comparison.valueToTree(b));
    }

    private static boolean sameGroups(Map<String, GeneratedStep> old, McpApiToolBuilder.ApiBuildResult built) {
        return old.keySet().equals(built.configsByGroup().keySet());
    }

    private boolean sameConfigs(Map<String, GeneratedStep> old, McpApiToolBuilder.ApiBuildResult built) {
        for (var entry : built.configsByGroup().entrySet()) {
            GeneratedStep step = old.get(entry.getKey());
            if (step == null || !sameJson(step.config(), entry.getValue())) {
                return false;
            }
        }
        return true;
    }

    private static int firstLlmIndex(List<WorkflowConfiguration.WorkflowStep> steps) {
        for (int i = 0; i < steps.size(); i++) {
            if (stepUri(steps.get(i), LLM_STEP_TYPE) != null) {
                return i;
            }
        }
        return steps.size();
    }

    private static String stepUri(WorkflowConfiguration.WorkflowStep step, String type) {
        if (step == null || step.getType() == null || !type.equals(step.getType().toString()) || step.getConfig() == null) {
            return null;
        }
        Object uri = step.getConfig().get("uri");
        return uri == null ? null : uri.toString();
    }

    private static Map<String, Object> withUri(Map<String, Object> config, String uri) {
        var copy = config == null ? new LinkedHashMap<String, Object>() : new LinkedHashMap<>(config);
        copy.put("uri", uri);
        return copy;
    }

    private static String locationOf(Response response) {
        String location = response == null ? null : response.getHeaderString("Location");
        if (location == null || location.isBlank()) {
            throw new IllegalStateException("a store write did not report the location it wrote");
        }
        return location;
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : b;
    }

    static String idOf(String location) {
        return AgentSetupService.extractIdFromLocation(location);
    }

    static int versionOf(String location) {
        return AgentSetupService.extractVersionFromLocation(location);
    }

    /**
     * Rewrites a stored LLM config or workflow — one sync created earlier — as the
     * write of an existing configuration: the stores' save-time checks only warn,
     * so an agent generated before a check existed keeps syncing.
     * <p>
     * The write goes to the REST bean in this process, inside
     * {@link LenientConfigWrite}: the marker is bound to this thread and cannot
     * travel over the loopback HTTP client {@link #rest} returns, and no request
     * parameter or header may switch a save to lenient (anyone could send it). The
     * bean runs the same access checks as the HTTP endpoint, against the same
     * caller. Without a container (unit tests) the loopback client is used.
     * <p>
     * An in-process write does not pass through {@code DocumentDescriptorFilter},
     * which over HTTP moves the resource's descriptor to the new version on every
     * {@code PUT}, so it is moved here. Without that the descriptor kept naming the
     * old version: the synced agent then pointed at an LLM config and a workflow
     * version whose descriptor a deployment cannot find, and the Manager listed the
     * pre-sync version.
     */
    private <S> Response rewriteStored(Class<S> type, S loopback, Function<S, Response> write) {
        S store;
        boolean inProcess;
        try {
            store = inProcessBean(type);
            inProcess = true;
        } catch (RuntimeException noContainer) {
            store = loopback;
            inProcess = false;
        }
        S target = store;
        Response response;
        try {
            response = LenientConfigWrite.call(() -> write.apply(target));
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            // The in-process REST beans rethrow the stores' checked exceptions unchanged
            // (RestVersionInfo.update: ResourceStoreException, ResourceModifiedException,
            // ResourceNotFoundException). Unwrapped they would pass the sync's
            // RuntimeException boundary, and what it created would never be rolled back.
            throw new IllegalStateException("The in-process write of a " + type.getSimpleName() + " failed", e);
        }
        if (inProcess) {
            advanceDescriptor(inProcessBean(IDocumentDescriptorStore.class), response);
        }
        return response;
    }

    /** The CDI bean of {@code type}; throws where no container runs. */
    <S> S inProcessBean(Class<S> type) {
        return CDI.current().select(type).get();
    }

    /**
     * Moves the descriptor of the version a {@code PUT} replaced to the version it
     * wrote ({@code Location}), as {@code DocumentDescriptorFilter} does for a
     * {@code PUT} over HTTP. A descriptor an earlier save never moved catches up
     * from where it is ({@link IDocumentDescriptorStore#advanceDescriptor}).
     *
     * @throws IllegalStateException
     *             when the descriptor cannot be moved: the new version is written
     *             but unreachable, and the agent must not be pointed at it
     */
    static void advanceDescriptor(IDocumentDescriptorStore descriptors, Response response) {
        String location = response == null ? null : response.getHeaderString("Location");
        if (location == null || location.isBlank() || response.getStatus() >= 300) {
            return; // locationOf reports a write without a location
        }
        IResourceStore.IResourceId written = RestUtilities.extractResourceId(URI.create(location));
        if (written == null || written.getId() == null || written.getVersion() == null || written.getVersion() < 2) {
            return;
        }
        int previous = written.getVersion() - 1;
        try {
            try {
                DocumentDescriptor descriptor = descriptors.readDescriptor(written.getId(), previous);
                descriptor.setLastModifiedOn(new Date());
                descriptor.setResource(URI.create(location));
                DescriptorAccess.rebuildIndex(descriptor);
                descriptors.updateDescriptor(written.getId(), previous, descriptor, ChangeKind.UPDATE);
            } catch (IResourceStore.ResourceNotFoundException | IResourceStore.ResourceModifiedException elsewhere) {
                // Lagging, or moved on already (by this store, or by a concurrent save).
                descriptors.advanceDescriptor(written.getId(), URI.create(location), ChangeKind.UPDATE);
            }
        } catch (Exception e) {
            throw new IllegalStateException("Wrote " + LogSanitizer.sanitize(location) + ", but its descriptor could not be moved from version "
                    + previous, e);
        }
    }

    private <T> T rest(Class<T> type) {
        try {
            return restInterfaceFactory.get(type);
        } catch (RestInterfaceFactory.RestInterfaceFactoryException e) {
            throw new IllegalStateException("Failed to get REST proxy for " + type.getSimpleName(), e);
        }
    }
}
