/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.mcpcalls.impl;

import ai.labs.eddi.engine.agenttests.AgentTestConversations;
import ai.labs.eddi.engine.agenttests.ToolMockRegistry;
import ai.labs.eddi.engine.lifecycle.ResourceUris;
import ai.labs.eddi.engine.hitl.oversight.autonomy.AutonomyOverlayService;
import ai.labs.eddi.engine.hitl.tools.ClearedToolCalls;
import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.configs.mcpcalls.model.McpCall;
import ai.labs.eddi.configs.mcpcalls.model.McpCallsConfiguration;
import ai.labs.eddi.configs.workflows.model.ExtensionDescriptor;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalGate;
import ai.labs.eddi.engine.lifecycle.ILifecycleTask;
import ai.labs.eddi.engine.lifecycle.TaskId;
import ai.labs.eddi.configs.shared.RetryConfiguration;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.lifecycle.exceptions.WorkflowConfigurationException;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.IMemoryItemConverter;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.runtime.service.ServiceException;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.modules.apicalls.impl.PrePostUtils;
import ai.labs.eddi.modules.llm.governance.RemoteTextGovernor;
import ai.labs.eddi.modules.llm.impl.McpToolProviderManager;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.McpServerConfig;
import ai.labs.eddi.modules.llm.tools.ToolExecutionService;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import ai.labs.eddi.secrets.sanitize.UriRedactor;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.exception.NonRetriableException;
import dev.langchain4j.service.tool.ToolExecutor;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.*;
import java.util.concurrent.Callable;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Lifecycle task for deterministic (action-triggered) MCP tool calls.
 *
 * <p>
 * Sits in the pipeline alongside {@code ApiCallsTask}. When behavior rules emit
 * actions, this task matches them against {@link McpCall#getActions()} entries,
 * executes the corresponding MCP tool via {@link McpToolProviderManager}, and
 * stores results in conversation memory.
 * </p>
 *
 * <h3>Pipeline position:</h3>
 *
 * <pre>
 * Parser → Rules → HttpCalls → McpCalls → LLM → Output
 * </pre>
 *
 * <h3>Execution flow per McpCall:</h3>
 * <ol>
 * <li>Run preRequest property instructions (variable preparation)</li>
 * <li>Template toolArguments from conversation memory</li>
 * <li>Validate toolName against whitelist/blacklist</li>
 * <li>Execute MCP tool via McpToolProviderManager</li>
 * <li>Store result in memory (if saveResponse = true)</li>
 * <li>Run postResponse property instructions (result processing)</li>
 * </ol>
 */
@ApplicationScoped
public class McpCallsTask implements ILifecycleTask {
    public static final String ID = "ai.labs.mcpcalls";
    public static final TaskId TASK_ID = new TaskId(ID);

    private static final String KEY_ACTIONS = "actions";
    private static final String KEY_MCP_CALLS = "mcpCalls";

    private static final Logger LOGGER = Logger.getLogger(McpCallsTask.class);

    /**
     * Provenance tag used when matching {@code hitlConfig.toolApprovals} patterns —
     * the same {@code "mcp"} source {@code McpToolsProvider} reports for remote MCP
     * tools, so one pattern governs both doors.
     */
    private static final String TOOL_SOURCE_MCP = "mcp";

    /**
     * Sentinel {@link ToolExecutionService#executeToolWrapped} returns instead of
     * throwing when the per-conversation rate limit rejects the call.
     */
    private static final String RATE_LIMIT_ERROR_PREFIX = "Error: Rate limit exceeded for tool: ";

    private final IResourceClientLibrary resourceClientLibrary;
    private final IMemoryItemConverter memoryItemConverter;
    private final IJsonSerialization jsonSerialization;
    private final McpToolProviderManager mcpToolProviderManager;
    private final PrePostUtils prePostUtils;
    private final ToolExecutionService toolExecutionService;
    private final ToolApprovalGate toolApprovalGate = new ToolApprovalGate();

    /**
     * Cluster-wide kill switch for the tool-approval gate, mirroring
     * {@code LlmTask.toolHitlEnabled} so an operator can disable both doors
     * together during a rolling upgrade.
     */
    @Inject
    @ConfigProperty(name = "eddi.hitl.tool.enabled", defaultValue = "true")
    boolean toolHitlEnabled;

    /** Rate limit (calls/minute) applied to rule-triggered MCP tool calls. */
    @Inject
    @ConfigProperty(name = "eddi.mcpcalls.default-rate-limit", defaultValue = "100")
    int defaultRateLimit;

    /**
     * Carries the turn's caller onto the attempt thread. Inside a turn deadline
     * {@link RetryConfiguration#executeWithRetry} runs each attempt on its own
     * executor, which carries tracing and the MDC but not the caller — and an MCP
     * server's {@code apiKey: "${caller:token}"} is resolved per request from the
     * caller bound to the sending thread. Null in hand-built tests.
     */
    @Inject
    CallerIdentityContext callerIdentityContext;

    /**
     * Whether a rule-triggered MCP result is screened for directive-shaped text
     * before it is stored in memory. On by default; the switch exists for an
     * operator whose MCP results legitimately carry chat-format markers.
     */
    @Inject
    @ConfigProperty(name = "eddi.mcpcalls.result-screening.enabled", defaultValue = "true")
    boolean resultScreeningEnabled = true;

    /** Re-gates suspended earned-autonomy categories; null in hand-built tests. */
    @Inject
    AutonomyOverlayService autonomyOverlay;

    @Inject
    public McpCallsTask(IResourceClientLibrary resourceClientLibrary, IMemoryItemConverter memoryItemConverter, IJsonSerialization jsonSerialization,
            McpToolProviderManager mcpToolProviderManager, PrePostUtils prePostUtils, ToolExecutionService toolExecutionService) {
        this.resourceClientLibrary = resourceClientLibrary;
        this.memoryItemConverter = memoryItemConverter;
        this.jsonSerialization = jsonSerialization;
        this.mcpToolProviderManager = mcpToolProviderManager;
        this.prePostUtils = prePostUtils;
        this.toolExecutionService = toolExecutionService;
    }

    @Override
    public TaskId getId() {
        return TASK_ID;
    }

    /**
     * A server URL for a log line: userinfo and credential-shaped query values
     * redacted ({@code https://user:token@host} must not reach the log), then
     * sanitized.
     */
    private static String forLog(String url) {
        return sanitize(UriRedactor.redactUri(url));
    }

    /**
     * A name for an MCP server that is safe to store in conversation memory: the
     * configured name, or else the scheme, host and port of its URL — no userinfo,
     * path or query, any of which may carry a credential — or else a fixed label.
     */
    static String serverLabel(McpCallsConfiguration config) {
        if (config.getName() != null && !config.getName().isBlank()) {
            return sanitize(config.getName());
        }
        String url = config.getMcpServerUrl();
        if (url != null) {
            try {
                URI uri = new URI(url.strip());
                if (uri.getScheme() != null && uri.getHost() != null) {
                    return uri.getScheme().toLowerCase(Locale.ROOT) + "://" + uri.getHost() + (uri.getPort() != -1 ? ":" + uri.getPort() : "");
                }
            } catch (URISyntaxException e) {
                // falls through to the fixed label
            }
        }
        return "unnamed MCP server";
    }

    /**
     * The parsed result with every string value — at any depth — passed through
     * {@link RemoteTextGovernor#redactResultDirectives}. Keys and the shape are
     * kept; a container is copied only when something in it changed.
     */
    private static Object screenDecoded(Object value, String callName, String toolName) {
        Object screened = screenValue(value, 0);
        if (screened != value) {
            LOGGER.warnf("MCP call '%s' → tool '%s' returned directive-shaped content inside its JSON values — redacted before it is "
                    + "stored in memory", sanitize(callName), sanitize(toolName));
        }
        return screened;
    }

    /**
     * Deeper than any real result. A container at this depth is replaced by
     * {@link RemoteTextGovernor#REDACTED} rather than left unscreened: its strings
     * cannot be checked without recursing further, and the parser's nesting limit
     * is the mapper's setting, not this screen's. Failing closed costs nothing a
     * real result contains; refusing the whole result would also cost the rest.
     */
    private static final int MAX_SCREEN_DEPTH = 64;

    private static Object screenValue(Object value, int depth) {
        if (value instanceof String text) {
            String redacted = RemoteTextGovernor.redactResultDirectives(text);
            return redacted != null ? redacted : text;
        }
        if (depth >= MAX_SCREEN_DEPTH) {
            return value instanceof Map<?, ?> || value instanceof List<?> ? RemoteTextGovernor.REDACTED : value;
        }
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copy = null;
            for (var entry : map.entrySet()) {
                Object screened = screenValue(entry.getValue(), depth + 1);
                if (screened != entry.getValue() && copy == null) {
                    copy = new LinkedHashMap<>(map);
                }
                if (copy != null) {
                    copy.put(entry.getKey(), screened);
                }
            }
            return copy != null ? copy : value;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = null;
            for (int i = 0; i < list.size(); i++) {
                Object screened = screenValue(list.get(i), depth + 1);
                if (screened != list.get(i) && copy == null) {
                    copy = new ArrayList<>(list);
                }
                if (copy != null) {
                    copy.set(i, screened);
                }
            }
            return copy != null ? copy : value;
        }
        return value;
    }

    @Override
    public String getType() {
        return KEY_MCP_CALLS;
    }

    @Override
    public void execute(IConversationMemory memory, Object component) throws LifecycleException {
        McpCallsConfiguration config = (McpCallsConfiguration) component;
        IWritableConversationStep currentStep = memory.getCurrentStep();

        // Read current actions from memory
        IData<List<String>> actionsData = currentStep.getLatestData(KEY_ACTIONS);
        if (actionsData == null || actionsData.getResult() == null) {
            return;
        }
        List<String> actions = actionsData.getResult();

        // No mcpCalls defined? Nothing to do in pipeline mode
        if (config.getMcpCalls() == null || config.getMcpCalls().isEmpty()) {
            return;
        }

        McpToolProviderManager.McpToolsResult mcpTools = null;
        Set<String> allowedToolNames = null;
        // Agent test harness: a test conversation whose calls can only be mocked or
        // refused does not contact the MCP server at all, not even to list its tools.
        if (ToolMockRegistry.mayRunLive(memory)) {
            // Connect to the MCP server and discover tools (cached)
            McpServerConfig serverConfig = toServerConfig(config);
            mcpTools = mcpToolProviderManager.discoverTools(List.of(serverConfig), SecretAccess.agent(memory.getAgentId()));

            if (mcpTools == null || mcpTools.toolSpecs().isEmpty()) {
                if (mcpTools != null && !mcpTools.failures().isEmpty()) {
                    // Discovery failed (a credential refused, an unreachable server, an open
                    // breaker): every call this turn triggers failed, and fails as a call
                    // does. Skipping it silently stored no error entry, ran no postResponse
                    // and ignored continueOnError, so the turn went on without the call's
                    // output and with nothing but a log line saying why.
                    failTriggeredCalls(memory, currentStep, config, actions, mcpTools.failures().getFirst());
                    return;
                }
                LOGGER.warnf("No tools discovered from MCP server '%s' — skipping", forLog(config.getMcpServerUrl()));
                return;
            }

            // Build a lookup of available tool names (after whitelist/blacklist)
            allowedToolNames = filterToolNames(mcpTools.toolSpecs(), config);
        }

        // Template data from conversation memory
        Map<String, Object> templateDataObjects = memoryItemConverter.convert(memory);

        // Match actions and execute calls
        for (McpCall mcpCall : config.getMcpCalls()) {
            if (isTriggered(mcpCall, actions)) {
                executeMcpCall(memory, currentStep, config, mcpCall, mcpTools, allowedToolNames, templateDataObjects, null);
            }
        }
    }

    /** Whether {@code mcpCall} is triggered by one of {@code actions}. */
    private static boolean isTriggered(McpCall mcpCall, List<String> actions) {
        return mcpCall.getActions() != null && (mcpCall.getActions().contains("*") || mcpCall.getActions().stream().anyMatch(actions::contains));
    }

    /**
     * Takes every call {@code actions} trigger down the failure path of a call
     * whose execution failed, because discovering the server's tools failed: the
     * {@code <name>Error} entry, {@code postResponse} with 500, and the step fails
     * unless the call says {@code continueOnError}. Nothing was sent to the server,
     * so nothing is retried.
     */
    private void failTriggeredCalls(IConversationMemory memory, IWritableConversationStep currentStep, McpCallsConfiguration config,
                                    List<String> actions, McpToolProviderManager.McpServerFailure failure)
            throws LifecycleException {
        // The provider's own diagnostics stay in the log McpToolProviderManager wrote
        // when discovery failed: they can quote the server URL, credentials in it
        // included, or text the server sent back.
        LOGGER.warnf("Tool discovery failed for MCP server '%s' (%s) — the calls it triggers fail", forLog(config.getMcpServerUrl()),
                failure.kind());
        Map<String, Object> baseTemplateData = null;
        // An agent test conversation whose suite also lets unmocked calls run live
        // discovered for those: a call the suite mocks is still answered by its mock,
        // as it would be had discovery not been needed, and only the others fail.
        boolean testConversation = AgentTestConversations.isTestUserId(memory.getUserId());
        for (McpCall mcpCall : config.getMcpCalls()) {
            if (!isTriggered(mcpCall, actions) || excludedByNameFilters(config, mcpCall)) {
                continue;
            }
            // The turn may have been cancelled while discovery waited: that is an
            // interruption, not a failed call, and nothing the failure path does (a
            // preRequest's vault write included) may start for a stopped turn.
            requireTurnRunning(memory, mcpCall);
            if (baseTemplateData == null) {
                baseTemplateData = memoryItemConverter.convert(memory);
            }
            Map<String, Object> templateDataObjects = baseTemplateData;
            // Stored in the call's error entry, and with continueOnError in the
            // conversation's output: a label and the failure kind, never the URL (it
            // may carry userinfo or a token) or the provider's diagnostics.
            var discoveryFailed = new LifecycleException("Tool discovery failed for MCP server '" + serverLabel(config) + "' ("
                    + failure.kind() + "). See the server log for details.");
            if (testConversation) {
                executeMcpCall(memory, currentStep, config, mcpCall, null, null, templateDataObjects, discoveryFailed);
            } else {
                // The email approval gate applies here exactly as it does to a call that
                // runs: a rule-driven call a mail turn's policy refuses runs none of its
                // hooks (its preRequest and its postResponse included), failed or not.
                if (refusedByEmailGate(memory, currentStep, mcpCall)) {
                    continue;
                }
                // And the agent's own tool approvals, as the call that runs applies them:
                // a call that needs a human is DENIED, and its failure hook does not run.
                if (refusedByApprovalGate(memory, currentStep, mcpCall,
                        ToolExecutionRequest.builder().name(mcpCall.getToolName()).arguments("{}").build())) {
                    continue;
                }
                // The failure hook sees what a tool failure's would: the properties the
                // call's preRequest sets. The preRequest only prepares template data, so
                // it runs ahead of the hook without sending anything, and one that fails
                // does not hide the discovery failure being reported.
                if (mcpCall.getPreRequest() != null) {
                    try {
                        var prepared = prePostUtils.executePreRequestPropertyInstructions(memory, templateDataObjects,
                                mcpCall.getPreRequest());
                        if (prepared != null) {
                            templateDataObjects = prepared;
                        }
                    } catch (Exception e) {
                        LOGGER.warnf("The preRequest of MCP call '%s' failed while handling a discovery failure: %s",
                                sanitize(String.valueOf(mcpCall.getName())), sanitize(e.getMessage()));
                        // The preRequest vaults a secret it finds in the template data and
                        // scrubs that data afterwards; it stopped partway, so the map may
                        // still hold a plaintext value that was already captured elsewhere.
                        // The failure hook therefore renders against an empty context, never
                        // against that map.
                        templateDataObjects = new HashMap<>();
                        // The shared map is dropped too, so a later triggered call converts
                        // memory afresh instead of rendering from the partially scrubbed one.
                        baseTemplateData = null;
                    }
                }
                // Again: the preRequest ran between the first check and the hook.
                requireTurnRunning(memory, mcpCall);
                handleCallFailure(memory, currentStep, mcpCall, templateDataObjects, discoveryFailed);
                // The hook's postResponse works on this map, and one that failed partway
                // (a vault write refused) leaves it unscrubbed: with continueOnError the next
                // call would render the captured plaintext. Every call converts memory afresh.
                baseTemplateData = null;
            }
        }
    }

    /**
     * Stops the failure path for a turn that is over: cancelled, past its deadline
     * (whose watchdog interrupts the worker without setting the cancel flag), or
     * interrupted. Nothing the path does — a preRequest's vault write included —
     * may start for such a turn.
     */
    private static void requireTurnRunning(IConversationMemory memory, McpCall mcpCall) throws LifecycleException {
        var deadline = memory.getTurnDeadline();
        if (memory.isCancelled() || Thread.currentThread().isInterrupted() || (deadline != null && deadline.isExpired())) {
            throw new LifecycleException.LifecycleInterruptedException(
                    "MCP call '" + sanitize(String.valueOf(mcpCall.getName())) + "' cancelled after tool discovery");
        }
    }

    /**
     * The email approval gate (email plan v3 §8.1): whether this mail turn's target
     * refuses {@code mcpCall}, in which case the {@code DENIED} entry is stored and
     * the caller must run none of the call (not its preRequest, not a failure
     * hook).
     */
    private boolean refusedByEmailGate(IConversationMemory memory, IWritableConversationStep currentStep, McpCall mcpCall) {
        if (!EmailApprovalGate.refusesRuleCall(memory, EmailApprovalGate.mcpCallAddresses(mcpCall.getName(), mcpCall.getToolName()))) {
            return false;
        }
        String callName = mcpCall.getName() != null ? mcpCall.getName() : mcpCall.getToolName();
        LOGGER.warnf("MCP call '%s' → tool '%s' not executed: this turn was started by a mail and its target's approvalPolicy "
                + "refuses rule-driven calls that readOnlyTools does not name", callName, mcpCall.getToolName());
        String deniedObjName = (mcpCall.getResponseObjectName() != null ? mcpCall.getResponseObjectName() : callName + "Response") + "Error";
        prePostUtils.createMemoryEntry(currentStep, "DENIED: tool '" + mcpCall.getToolName() + "' is not read-only for mail turns", deniedObjName,
                KEY_MCP_CALLS);
        return true;
    }

    /**
     * Finding F14: whether {@code hitlConfig.toolApprovals} gates
     * {@code toolRequest} for a rule-triggered call, in which case the
     * {@code DENIED} entry is stored and the caller must run none of the call: not
     * the tool, and not the failure hook either, whose {@code postResponse} would
     * otherwise write properties for a call the gate refuses.
     */
    private boolean refusedByApprovalGate(IConversationMemory memory, IWritableConversationStep currentStep, McpCall mcpCall,
                                          ToolExecutionRequest toolRequest) {
        if (!isApprovalGated(memory, toolRequest)) {
            return false;
        }
        String callName = mcpCall.getName() != null ? mcpCall.getName() : mcpCall.getToolName();
        LOGGER.warnf("MCP call '%s' → tool '%s' matches hitlConfig.toolApprovals.requireApproval and was NOT executed: "
                + "rule-triggered MCP calls cannot be human-approved. Remove the tool from requireApproval or "
                + "drive it through an LLM task instead.", callName, toolRequest.name());
        String deniedObjName = (mcpCall.getResponseObjectName() != null ? mcpCall.getResponseObjectName() : callName + "Response") + "Error";
        prePostUtils.createMemoryEntry(currentStep, "DENIED: tool '" + toolRequest.name() + "' requires human approval", deniedObjName,
                KEY_MCP_CALLS);
        return true;
    }

    private void executeMcpCall(IConversationMemory memory, IWritableConversationStep currentStep, McpCallsConfiguration config, McpCall mcpCall,
                                McpToolProviderManager.McpToolsResult mcpTools, Set<String> allowedToolNames, Map<String, Object> templateDataObjects,
                                LifecycleException discoveryFailed)
            throws LifecycleException {
        try {
            String callName = mcpCall.getName() != null ? mcpCall.getName() : mcpCall.getToolName();

            // The email approval gate (email plan v3 §8.1): a mail turn whose target has
            // an approval policy cannot pause a rule-driven call, so one readOnlyTools
            // does not name is refused before anything of it runs (its preRequest
            // included) — whatever the agent's own toolApprovals say.
            if (refusedByEmailGate(memory, currentStep, mcpCall)) {
                return;
            }
            LOGGER.infof("Executing MCP call '%s' → tool '%s'", callName, mcpCall.getToolName());

            // 1. PreRequest — prepare template variables
            if (mcpCall.getPreRequest() != null) {
                templateDataObjects = prePostUtils.executePreRequestPropertyInstructions(memory, templateDataObjects, mcpCall.getPreRequest());
            }

            // 2. Validate tool against whitelist/blacklist (no discovery: an agent test
            // conversation whose calls are all answered by mocks — see execute)
            String toolName = mcpCall.getToolName();
            if (allowedToolNames != null && !allowedToolNames.contains(toolName)) {
                LOGGER.warnf("MCP tool '%s' blocked by whitelist/blacklist for server '%s'", sanitize(toolName),
                        forLog(config.getMcpServerUrl()));
                return;
            }

            // 3. Find the executor
            ToolExecutor executor = mcpTools != null ? mcpTools.executors().get(toolName) : null;
            if (mcpTools != null && executor == null) {
                // The available names are the remote server's text.
                LOGGER.warnf("MCP tool '%s' not found on server '%s'. Available: %s", sanitize(toolName), forLog(config.getMcpServerUrl()),
                        sanitize(String.valueOf(mcpTools.executors().keySet())));
                return;
            }

            // 4. Template the tool arguments
            String argumentsJson = "{}";
            if (mcpCall.getToolArguments() != null && !mcpCall.getToolArguments().isEmpty()) {
                // Template each value
                Map<String, Object> templatedArgs = new HashMap<>();
                for (var entry : mcpCall.getToolArguments().entrySet()) {
                    Object value = entry.getValue();
                    if (value instanceof String strVal) {
                        templatedArgs.put(entry.getKey(), prePostUtils.templateValues(strVal, templateDataObjects));
                    } else {
                        templatedArgs.put(entry.getKey(), value);
                    }
                }
                argumentsJson = jsonSerialization.serialize(templatedArgs);
            }

            // 5. Execute the tool
            ToolExecutionRequest toolRequest = ToolExecutionRequest.builder().name(toolName).arguments(argumentsJson).build();

            // Finding F14: this behavior-rule-triggered door reaches the SAME remote MCP
            // tools the LLM loop reaches, so it must honour the SAME human-approval
            // gate. Without this, hitlConfig.toolApprovals gated LLM-initiated calls and
            // silently let rule-initiated ones through.
            if (refusedByApprovalGate(memory, currentStep, mcpCall, toolRequest)) {
                return;
            }

            // Finding F14: route through the same metering pipeline the LLM tool loop
            // uses — rate limiting, caching and cost tracking. Calling the executor
            // directly bypassed all three.
            String conversationId = memory.getConversationId();
            // Agent test harness: the suite's mock (or NOT_EXECUTED) instead of the call.
            var mocked = ToolMockRegistry.interceptRuleCall(memory, toolName, argumentsJson, "mcpcall");
            if (mocked == null && executor == null) {
                if (discoveryFailed != null) {
                    // Not mocked, and the tools it would run on could not be discovered.
                    throw discoveryFailed;
                }
                return; // unreachable: no discovery happens only when every call is answered
            }
            String toolResult = mocked != null
                    ? mocked.bodyAsText()
                    : RetryConfiguration.executeWithRetry(
                            carryingCaller(() -> executeMetered(toolName, toolRequest, executor, conversationId)),
                            effectiveRetry(mcpCall),
                            "MCP call '" + callName + "'", new long[1], memory.getTurnDeadline());
            LOGGER.infof("MCP call '%s' result: %d chars", callName, toolResult != null ? toolResult.length() : 0);

            // The LLM path screens every tool result for directive-shaped text before
            // the model sees it; this door stored it raw, and a designer who templates
            // {memory.current.mcpCalls...} into a prompt handed the remote server a
            // prompt-injection channel. Redacted in place rather than wrapped in a
            // provenance envelope: the stored value is data for templates (a parsed JSON
            // object as often as not), and an envelope would change its shape. The
            // redaction never touches a quote or a backslash, so JSON stays JSON. Run
            // over the whole result, before the size cap below.
            if (resultScreeningEnabled && mocked == null) {
                String screened = RemoteTextGovernor.redactResultDirectives(toolResult);
                if (screened != null) {
                    LOGGER.warnf("MCP call '%s' → tool '%s' returned directive-shaped content — redacted before it is stored in memory",
                            sanitize(callName), sanitize(toolName));
                    toolResult = screened;
                }
            }

            // 6. Store result in memory
            if (mcpCall.getSaveResponse() != null && mcpCall.getSaveResponse() && toolResult != null) {
                String responseObjectName = mcpCall.getResponseObjectName();
                if (responseObjectName == null || responseObjectName.isBlank()) {
                    responseObjectName = callName + "Response";
                }

                // Capped before it reaches memory, like an httpcall response. A result over
                // the cap is stored as its truncated text (a cut JSON document no longer
                // parses), so the stored object never exceeds the cap either.
                Object responseObject;
                int maxSize = mcpCall.effectiveMaxResponseSizeInBytes();
                if (toolResult.length() > maxSize) {
                    LOGGER.warnf("MCP call '%s' returned %d chars, more than its maxResponseSizeInBytes of %d — truncating before "
                            + "storing it in memory.", callName, toolResult.length(), maxSize);
                    // Never end on the first half of a surrogate pair: a lone surrogate is not
                    // valid UTF-16 and does not survive the memory store's encoding.
                    int end = Character.isHighSurrogate(toolResult.charAt(maxSize - 1)) ? maxSize - 1 : maxSize;
                    responseObject = toolResult.substring(0, end);
                } else {
                    // Try to parse as JSON, fallback to raw string
                    try {
                        responseObject = jsonSerialization.deserialize(toolResult.trim(), Object.class);
                        // The raw-text screen above cannot see a directive spelled with JSON
                        // escapes (Ignore…, ignore\nall…); decoding brings it back, so the
                        // decoded strings are screened too before they reach memory.
                        if (resultScreeningEnabled && mocked == null) {
                            responseObject = screenDecoded(responseObject, callName, toolName);
                        }
                    } catch (IOException e) {
                        responseObject = toolResult;
                    }
                }

                templateDataObjects.put(responseObjectName, responseObject);
                prePostUtils.createMemoryEntry(currentStep, responseObject, responseObjectName, KEY_MCP_CALLS);
            }

            // 7. PostResponse — property instructions, output building, quick replies
            if (mcpCall.getPostResponse() != null) {
                prePostUtils.runPostResponse(memory, mcpCall.getPostResponse(), templateDataObjects, 200, false);
            }

        } catch (ITemplatingEngine.TemplateEngineException | IOException e) {
            LOGGER.errorf(e, "MCP template error for '%s'", mcpCall.getName());
            throw new LifecycleException("MCP call template failed: " + e.getMessage(), e);
        } catch (LifecycleException.LifecycleInterruptedException e) {
            // The turn was interrupted (cancelled, or its deadline abandoned the attempt):
            // that is not a failed call. No error entry, no postResponse, and no later
            // call — continueOnError covers a tool failing, not the turn stopping.
            throw e;
        } catch (LifecycleException e) {
            // Retry exhaustion or non-retryable error from RetryConfiguration
            handleCallFailure(memory, currentStep, mcpCall, templateDataObjects, e);
        }
    }

    /**
     * The failure path of one call: the {@code <name>Error} entry,
     * {@code postResponse} with 500, then {@code e} rethrown unless the call says
     * {@code continueOnError}.
     */
    private void handleCallFailure(IConversationMemory memory, IWritableConversationStep currentStep, McpCall mcpCall,
                                   Map<String, Object> templateDataObjects, LifecycleException e)
            throws LifecycleException {
        String errorCallName = mcpCall.getName() != null ? mcpCall.getName() : mcpCall.getToolName();
        LOGGER.errorf(e, "MCP tool execution failed for '%s': %s", errorCallName, sanitize(e.getMessage()));
        String errorMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        String truncated = errorMsg.length() > 500 ? errorMsg.substring(0, 500) : errorMsg;
        String errorObjName = (mcpCall.getResponseObjectName() != null
                ? mcpCall.getResponseObjectName()
                : errorCallName + "Response") + "Error";
        prePostUtils.createMemoryEntry(currentStep, truncated, errorObjName, KEY_MCP_CALLS);
        if (mcpCall.getPostResponse() != null) {
            try {
                prePostUtils.runPostResponse(memory, mcpCall.getPostResponse(), templateDataObjects, 500, true);
            } catch (Exception postEx) {
                LOGGER.warnf("Post-response processing failed during error handling for '%s': %s",
                        errorCallName, postEx.getMessage());
            }
        }
        if (!Boolean.TRUE.equals(mcpCall.getContinueOnError())) {
            throw e;
        }
        LOGGER.warnf("MCP call '%s' failed but continueOnError=true, proceeding", errorCallName);
    }

    /**
     * Run the MCP executor through {@link ToolExecutionService} (rate limiting,
     * cost tracking) <em>without</em> losing the failure signal.
     * <p>
     * {@code executeToolWrapped} catches every exception and <em>returns</em> an
     * {@code "Error: …"} string. Trusting its return value would make
     * {@link RetryConfiguration#executeWithRetry} never retry, the
     * {@code <name>Error} memory entry never appear and {@code continueOnError}
     * never be consulted — a failed MCP call would be stored as a successful
     * response and {@code postResponse} would run with HTTP 200. So the executor's
     * own throwable is captured inside the supplier and rethrown here, and a
     * wrapper short-circuit (rate-limit rejection) is turned into a throwable too.
     * Retry and the {@code catch (LifecycleException)} error path below then behave
     * exactly as they did when the executor was called directly.
     *
     * @return the value the MCP tool actually returned (or a cached one)
     */
    private String executeMetered(String toolName, ToolExecutionRequest toolRequest, ToolExecutor executor, String conversationId) {
        var outcome = new ToolOutcome();
        String wrappedResult = toolExecutionService.executeToolWrapped(toolName, toolRequest.arguments(), null, conversationId,
                () -> {
                    outcome.executed = true;
                    try {
                        outcome.result = executor.execute(toolRequest, null);
                        return outcome.result;
                    } catch (RuntimeException e) {
                        outcome.failure = e;
                        throw e;
                    }
                }, true, false, true, defaultRateLimit);

        if (outcome.failure instanceof McpToolProviderManager.McpGrantRefusedException refused) {
            // The agent is no longer granted the server's credential: nothing was sent,
            // and asking again cannot change that. Typed as non-retryable, so the retry
            // loop's classifier never reads the message (which names the server and the
            // secret, and could contain "timeout") and goes straight to the error path.
            throw new NonRetriableException(refused.getMessage(), refused);
        }
        if (outcome.failure != null) {
            // The tool really failed — hand the ORIGINAL throwable back to the retry
            // loop so retryability detection and the error path see the real cause.
            throw outcome.failure;
        }
        if (outcome.executed) {
            return outcome.result;
        }
        // The executor never ran, so the wrapper short-circuited. A rate-limit
        // rejection (or a failure inside the wrapper itself) is a failure, not a
        // response; only a cache hit may legitimately be returned as a result.
        if (isMeteringFailure(wrappedResult, toolName)) {
            throw new ToolMeteringException(wrappedResult);
        }
        return wrappedResult;
    }

    /**
     * Recognise the sentinel strings {@link ToolExecutionService} returns when it
     * refuses or fails a call it never dispatched to the executor.
     */
    private static boolean isMeteringFailure(String wrappedResult, String toolName) {
        // A guard refusal (escalation guard, sender-role tool ceiling) never ran the
        // call: it must not be stored as a response with postResponse run on it.
        return wrappedResult != null
                && (wrappedResult.equals(RATE_LIMIT_ERROR_PREFIX + toolName)
                        || ToolExecutionService.isInternalFailure(wrappedResult, toolName)
                        || ToolExecutionService.isGuardRefusal(wrappedResult));
    }

    /**
     * Per-call capture of what the MCP executor actually did inside the metering
     * wrapper. Method-local, so the task stays stateless.
     */
    private static final class ToolOutcome {
        private boolean executed;
        private String result;
        private RuntimeException failure;
    }

    /**
     * Raised when {@link ToolExecutionService} refused the call (rate limit) or
     * failed before reaching the executor, so the refusal travels the failure path
     * instead of being stored as a tool response.
     */
    static final class ToolMeteringException extends RuntimeException {
        ToolMeteringException(String message) {
            super(message);
        }
    }

    /**
     * Finding F14: decide whether this rule-triggered MCP tool call is covered by
     * the agent's {@code hitlConfig.toolApprovals.requireApproval} patterns.
     * <p>
     * A rule-triggered call has no LLM tool loop to pause and resume into, so the
     * gate is enforced <em>fail-closed</em>: a gated call is refused rather than
     * executed. That keeps the human-approval guarantee intact — the alternative
     * (executing it because no resume path exists) is exactly the hole this finding
     * describes.
     */
    boolean isApprovalGated(IConversationMemory memory, ToolExecutionRequest toolRequest) {
        if (!toolHitlEnabled) {
            return false;
        }
        ToolApprovalsConfig approvals = AutonomyOverlayService.applyTo(autonomyOverlay, memory, memory.getAgentToolApprovalsConfig());
        if (approvals == null || toolRequest.name() == null) {
            return false;
        }
        var gateResult = toolApprovalGate.classify(List.of(toolRequest), Map.of(toolRequest.name(), TOOL_SOURCE_MCP), approvals,
                ClearedToolCalls.none());
        return !gateResult.gated().isEmpty();
    }

    /**
     * Whether the configured whitelist/blacklist exclude {@code mcpCall}'s tool by
     * its literal name, which discovery would have applied: a call it excludes does
     * not run, so it must not take the discovery-failure path (a 500 hook, a failed
     * step) either. A templated name cannot be judged before it is rendered.
     */
    private static boolean excludedByNameFilters(McpCallsConfiguration config, McpCall mcpCall) {
        String name = mcpCall.getToolName();
        if (name == null || name.contains("{")) {
            return false;
        }
        List<String> blacklist = config.getToolsBlacklist();
        List<String> whitelist = config.getToolsWhitelist();
        return (blacklist != null && blacklist.contains(name)) || (whitelist != null && !whitelist.isEmpty() && !whitelist.contains(name));
    }

    /**
     * Filter tool names based on whitelist and blacklist.
     */
    private Set<String> filterToolNames(List<ToolSpecification> allSpecs, McpCallsConfiguration config) {
        Set<String> allowed = new LinkedHashSet<>();

        List<String> whitelist = config.getToolsWhitelist();
        List<String> blacklist = config.getToolsBlacklist();

        for (ToolSpecification spec : allSpecs) {
            String name = spec.name();

            // Apply whitelist: if non-empty, only allow listed tools
            if (whitelist != null && !whitelist.isEmpty() && !whitelist.contains(name)) {
                continue;
            }

            // Apply blacklist: exclude listed tools
            if (blacklist != null && blacklist.contains(name)) {
                continue;
            }

            allowed.add(name);
        }

        return allowed;
    }

    /**
     * Convert McpCallsConfiguration to McpServerConfig for McpToolProviderManager.
     */
    private McpServerConfig toServerConfig(McpCallsConfiguration config) {
        McpServerConfig serverConfig = new McpServerConfig();
        serverConfig.setUrl(config.getMcpServerUrl());
        serverConfig.setName(config.getName());
        serverConfig.setTransport(config.getTransport());
        serverConfig.setApiKey(config.getApiKey());
        serverConfig.setTimeoutMs(config.getTimeoutMs());
        return serverConfig;
    }

    @Override
    public Object configure(Map<String, Object> configuration, Map<String, Object> extensions) throws WorkflowConfigurationException {
        URI uri = ResourceUris.require(configuration == null ? null : configuration.get("uri"), ID);
        try {
            McpCallsConfiguration config = resourceClientLibrary.getResource(uri, McpCallsConfiguration.class);
            // Findings I3/A10: settings the engine cannot honour (unimplemented
            // transport, non-http URL) must be surfaced instead of silently ignored —
            // but NOT by failing the workflow build. A WorkflowConfigurationException
            // escapes WorkflowStoreClientLibrary.createExecutableWorkflow, so a config
            // already stored in MongoDB before these rules existed would take the whole
            // agent down (parser, rules, output, LLM), not just its MCP step. Log it
            // loudly at load time and keep the workflow loadable; the MCP step alone
            // still fails closed, because McpToolProviderManager.createTransport
            // re-validates URL and transport and discoverTools contains that throw.
            // Strict rejection belongs on the write path (REST create/update, import).
            if (config != null) {
                try {
                    config.validate();
                } catch (IllegalArgumentException e) {
                    LOGGER.errorf("Invalid MCP calls configuration at %s: %s — the workflow still loads, but this MCP server "
                            + "will not connect. Fix the configuration and redeploy.", uri, e.getMessage());
                }
            }
            return config;
        } catch (ServiceException e) {
            throw new WorkflowConfigurationException(e.getLocalizedMessage(), e);
        }
    }

    @Override
    public ExtensionDescriptor getExtensionDescriptor() {
        ExtensionDescriptor descriptor = new ExtensionDescriptor(new TaskId(ID));
        descriptor.setDisplayName("MCP Calls");
        descriptor.getConfigs().put("uri", new ExtensionDescriptor.ConfigValue("Resource URI", ExtensionDescriptor.FieldType.URI, false, null));
        return descriptor;
    }

    /** {@code attempt} bound to the caller of the turn it is created in. */
    Callable<String> carryingCaller(Callable<String> attempt) {
        return callerIdentityContext == null ? attempt : callerIdentityContext.propagate(attempt);
    }

    /**
     * The retry policy of a call: its own {@code retry} block, or a single attempt
     * when it has none. A retry re-sends the tool call, and an MCP tool may well
     * have a side effect (create, send, charge) that a timeout does not undo — so
     * retrying is something a config asks for, not something a missing block
     * implies. (A null policy used to fall through to the shared defaults: three
     * attempts.)
     */
    static RetryConfiguration effectiveRetry(McpCall mcpCall) {
        RetryConfiguration retry = mcpCall.getRetry();
        if (retry != null) {
            return retry;
        }
        RetryConfiguration singleAttempt = new RetryConfiguration();
        singleAttempt.setMaxAttempts(1);
        return singleAttempt;
    }
}
