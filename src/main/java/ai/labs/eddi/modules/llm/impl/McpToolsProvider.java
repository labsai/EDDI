/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.mcpcalls.model.McpCallsConfiguration;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.McpServerConfig;
import ai.labs.eddi.modules.llm.tools.spi.ProviderFailure;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.modules.llm.tools.spi.ToolAssemblyContext;
import ai.labs.eddi.modules.llm.tools.spi.ToolContribution;
import ai.labs.eddi.modules.llm.tools.spi.ToolGroup;
import ai.labs.eddi.modules.llm.tools.spi.ToolRequestResolver;
import ai.labs.eddi.modules.llm.tools.spi.ToolSourceProvider;
import ai.labs.eddi.secrets.sanitize.UriRedactor;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.mcp.client.McpToolMetadataKeys;
import dev.langchain4j.service.tool.ToolExecutor;
import org.jboss.logging.Logger;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Discovers mcpcalls configurations from the agent's workflow and connects to
 * each configured MCP server, applying per-config whitelist/blacklist filtering
 * (R2 step 2). Extracted from {@code AgentOrchestrator} as a pure move — no
 * behavior change. {@code AgentOrchestrator.discoverMcpCallTools} remains as a
 * declared delegator, adapting {@link ToolContribution} back to the legacy
 * {@code McpToolProviderManager.McpToolsResult} shape, because the
 * reflection-based characterization tests look that method up by name on
 * {@code AgentOrchestrator} itself.
 * <p>
 * Lives in {@code ai.labs.eddi.modules.llm.impl} — same package as {@code
 * AgentOrchestrator} and {@link HttpCallToolsProvider} — for the same reason:
 * it depends on the package-private {@link WorkflowTraversal}.
 * <p>
 * {@code McpToolsResult.failures()} — per-server discovery failures with a
 * reason, populated by {@code McpToolProviderManager.discoverTools} — used to
 * be computed and then dropped: the pre-SPI {@code discoverMcpCallTools}
 * consulted only {@code toolSpecs()}/{@code executors()}, so an unreachable or
 * misconfigured server had no signal above the manager's own log line. The
 * extraction preserved that; the rewiring fixes it. {@link #discover} now
 * accumulates them across servers and {@link #contribute} maps them onto
 * {@link ProviderFailure}, which {@code ToolSourceRegistry} collects for the
 * turn. The two {@code Kind} enums were already one-to-one.
 */
class McpToolsProvider implements ToolSourceProvider {

    private static final Logger LOGGER = Logger.getLogger(McpToolsProvider.class);
    private static final String MCPCALLS_TYPE = "eddi://ai.labs.mcpcalls";

    /**
     * The endpoint half of a read-only tool's address: with the source it reads
     * {@code mcp.readonly:<name>} ({@code ToolApprovalGate#addressesOf}).
     */
    private static final String READ_ONLY_ENDPOINT = "readonly:";

    private final IAgentStore agentStore;
    private final IWorkflowStore workflowStore;
    private final IResourceClientLibrary resourceClientLibrary;
    private final McpToolProviderManager mcpToolProviderManager;

    McpToolsProvider(IAgentStore agentStore, IWorkflowStore workflowStore,
            IResourceClientLibrary resourceClientLibrary, McpToolProviderManager mcpToolProviderManager) {
        this.agentStore = agentStore;
        this.workflowStore = workflowStore;
        this.resourceClientLibrary = resourceClientLibrary;
        this.mcpToolProviderManager = mcpToolProviderManager;
    }

    @Override
    public String source() {
        return "mcp";
    }

    @Override
    public ToolContribution contribute(ToolAssemblyContext ctx) {
        boolean enabled = ctx.task().getEnableMcpCallTools() == null || ctx.task().getEnableMcpCallTools();
        if (!enabled) {
            return ToolContribution.empty();
        }
        var resolvers = new HashMap<String, ToolRequestResolver>();
        var groups = new HashMap<String, ToolGroup>();
        var endpoints = new HashMap<String, String>();
        var result = discover(ctx.memory(), resolvers, groups, endpoints);
        return new ToolContribution(result.toolSpecs(), result.executors(), Map.of(), endpoints,
                asProviderFailures(result.failures()), Map.of(), resolvers, groups);
    }

    /**
     * Whether the server marks this tool read-only. Anything but a plain
     * {@code true} is no: a missing hint, another type, or a tool that also calls
     * itself destructive.
     */
    static boolean claimsReadOnly(ToolSpecification spec) {
        Map<String, Object> metadata = spec.metadata();
        return metadata != null && Boolean.TRUE.equals(metadata.get(McpToolMetadataKeys.READ_ONLY_HINT))
                && !Boolean.TRUE.equals(metadata.get(McpToolMetadataKeys.DESTRUCTIVE_HINT));
    }

    /**
     * The group id of one MCP server, for LAZY {@code discover_tools}: its
     * configured {@code name}, else the host of its URL — never the whole URL,
     * which the model would be shown and which may carry credentials.
     */
    static String groupId(McpCallsConfiguration config) {
        if (config.getName() != null && !config.getName().isBlank()) {
            return config.getName();
        }
        try {
            String host = URI.create(String.valueOf(config.getMcpServerUrl())).getHost();
            if (host != null) {
                return host;
            }
        } catch (IllegalArgumentException e) {
            // The parser's message quotes the URL, which can carry a credential.
            LOGGER.debugf("mcpServerUrl is not a URI, grouping its tools as 'mcp': %s",
                    sanitize(UriRedactor.redactUri(String.valueOf(config.getMcpServerUrl()))));
        }
        return "mcp";
    }

    /**
     * Adapts per-server MCP failures onto the SPI's structured failure shape.
     * <p>
     * Before the rewiring these were computed and then dropped — {@code
     * buildToolSetup} consulted only specs and executors, so a misconfigured or
     * unreachable server had no signal above this manager's own log line. Carrying
     * them into the contribution costs nothing and puts them where a caller can
     * finally surface them; the two {@code Kind} enums were already one-to-one.
     */
    private static List<ProviderFailure> asProviderFailures(List<McpToolProviderManager.McpServerFailure> failures) {
        if (failures == null || failures.isEmpty()) {
            return List.of();
        }
        return failures.stream()
                .map(f -> new ProviderFailure("mcp", f.serverName(), switch (f.kind()) {
                    case INVALID_CONFIGURATION -> ProviderFailure.Kind.INVALID_CONFIGURATION;
                    case CONNECTION_FAILURE -> ProviderFailure.Kind.CONNECTION_FAILURE;
                    case CIRCUIT_OPEN -> ProviderFailure.Kind.CIRCUIT_OPEN;
                    case AUTHENTICATION_REQUIRED -> ProviderFailure.Kind.AUTHENTICATION_REQUIRED;
                }, f.message()))
                .toList();
    }

    /**
     * Discovers mcpcalls configurations from the workflow and creates filtered
     * ToolSpecification + ToolExecutor pairs via McpToolProviderManager.
     * <p>
     * Traverses: memory → agentId/version → AgentConfiguration → workflows →
     * WorkflowConfiguration → filter mcpCalls steps → load McpCallsConfiguration →
     * apply whitelist/blacklist → return filtered tools.
     */
    McpToolProviderManager.McpToolsResult discover(IConversationMemory memory) {
        return discover(memory, new HashMap<>());
    }

    /**
     * As {@link #discover(IConversationMemory)}, additionally populating
     * {@code resolversOut} with one {@link ToolRequestResolver} per surviving tool.
     * <p>
     * Separate overload rather than a fourth component on {@code McpToolsResult}:
     * that record is the manager's public shape and is consumed by the REST
     * discovery endpoint and the orchestrator's legacy delegator, neither of which
     * has any use for a resolver.
     */
    McpToolProviderManager.McpToolsResult discover(IConversationMemory memory, Map<String, ToolRequestResolver> resolversOut) {
        return discover(memory, resolversOut, new HashMap<>());
    }

    /**
     * As {@link #discover(IConversationMemory, Map)}, additionally recording in
     * {@code groupsOut} the server each surviving tool comes from — its group for
     * LAZY {@code discover_tools}.
     */
    McpToolProviderManager.McpToolsResult discover(IConversationMemory memory, Map<String, ToolRequestResolver> resolversOut,
                                                   Map<String, ToolGroup> groupsOut) {
        return discover(memory, resolversOut, groupsOut, new HashMap<>());
    }

    /**
     * As {@link #discover(IConversationMemory, Map, Map)}, additionally recording
     * in {@code endpointsOut} the {@code readonly:<name>} address of each tool a
     * trusted server marks read-only ({@code trustToolHints}).
     */
    McpToolProviderManager.McpToolsResult discover(IConversationMemory memory, Map<String, ToolRequestResolver> resolversOut,
                                                   Map<String, ToolGroup> groupsOut, Map<String, String> endpointsOut) {
        List<ToolSpecification> toolSpecs = new ArrayList<>();
        Map<String, ToolExecutor> executors = new HashMap<>();
        // Accumulated across servers so a misconfigured or unreachable one has a
        // signal above this class's own log line — see asProviderFailures.
        List<McpToolProviderManager.McpServerFailure> failures = new ArrayList<>();
        // Tools kept per server URL, across every mcpcalls config naming it: the cap is
        // per server and agent, and two configs for one server must not double it.
        Map<String, Integer> keptByServerUrl = new HashMap<>();

        try {
            LOGGER.debugf("Discovering mcpcalls tools for agent: %s v%s", memory.getAgentId(), memory.getAgentVersion());

            var stepConfigs = WorkflowTraversal.discoverConfigs(memory, MCPCALLS_TYPE, McpCallsConfiguration.class, agentStore, workflowStore,
                    resourceClientLibrary);

            for (var stepConfig : stepConfigs) {
                McpCallsConfiguration mcpCallsConfig = stepConfig.config();

                // Build server config from McpCallsConfiguration
                McpServerConfig serverConfig = new McpServerConfig();
                serverConfig.setUrl(mcpCallsConfig.getMcpServerUrl());
                serverConfig.setName(mcpCallsConfig.getName());
                serverConfig.setTransport(mcpCallsConfig.getTransport());
                serverConfig.setApiKey(mcpCallsConfig.getApiKey());
                serverConfig.setTimeoutMs(mcpCallsConfig.getTimeoutMs());
                var group = new ToolGroup(groupId(mcpCallsConfig), null);
                boolean trustHints = Boolean.TRUE.equals(mcpCallsConfig.getTrustToolHints());

                // Discover tools from this MCP server
                McpToolProviderManager.McpToolsResult result = mcpToolProviderManager.discoverTools(List.of(serverConfig),
                        SecretAccess.agent(memory.getAgentId()));
                failures.addAll(result.failures());

                // Apply whitelist/blacklist filtering
                List<String> whitelist = mcpCallsConfig.getToolsWhitelist();
                List<String> blacklist = mcpCallsConfig.getToolsBlacklist();

                // eddi.mcp.tools.max-per-server, counted AFTER this agent's whitelist and
                // blacklist: the discovered list is cached per server and shared by every
                // agent, so capping it there would hide a whitelisted tool past position
                // N on a large server.
                int toolCap = mcpToolProviderManager.toolsPerServerCap() > 0
                        ? mcpToolProviderManager.toolsPerServerCap()
                        : McpToolProviderManager.DEFAULT_MAX_TOOLS_PER_SERVER;
                String serverUrl = String.valueOf(mcpCallsConfig.getMcpServerUrl());
                int keptFromServer = keptByServerUrl.getOrDefault(serverUrl, 0);
                int droppedByCap = 0;
                for (ToolSpecification spec : result.toolSpecs()) {
                    String name = spec.name();
                    if (whitelist != null && !whitelist.isEmpty() && !whitelist.contains(name))
                        continue;
                    if (blacklist != null && blacklist.contains(name))
                        continue;
                    if (keptFromServer >= toolCap) {
                        droppedByCap++;
                        continue;
                    }

                    // First-write-wins WITHIN this provider, and only when the spec has
                    // an executor. Without it, two MCP servers exposing the same tool
                    // name put two specs in the list while `executors` (a map) kept the
                    // LAST server's — and the registry then pairs the FIRST spec with
                    // that executor. The model is shown one server's signature and a
                    // different server's tool runs, which is a tool-confusion bug one
                    // hostile or careless server can trigger against another's name.
                    ToolExecutor executor = result.executors().get(name);
                    if (executor == null) {
                        LOGGER.warnf("mcpcalls tool '%s' has a specification but no executor — skipping", sanitize(name));
                        continue;
                    }
                    if (executors.containsKey(name)) {
                        LOGGER.warnf("mcpcalls tool name collision: '%s' is exposed by more than one MCP server — "
                                + "keeping the first and dropping the duplicate. Use 'toolsBlacklist' on the losing "
                                + "server to make the choice explicit.", sanitize(name));
                        continue;
                    }
                    toolSpecs.add(spec);
                    executors.put(name, executor);
                    keptFromServer++;
                    keptByServerUrl.put(serverUrl, keptFromServer);
                    // Pin the call: without this the approver saw a tool name and
                    // nothing else, and the pre-execution re-check had nothing to
                    // compare against.
                    resolversOut.put(name, RemoteToolRequestResolvers.forMcp(mcpCallsConfig.getMcpServerUrl(), name,
                            mcpCallsConfig.getApiKey() != null && !mcpCallsConfig.getApiKey().isBlank()));
                    groupsOut.put(name, group);
                    if (trustHints && claimsReadOnly(spec)) {
                        endpointsOut.put(name, READ_ONLY_ENDPOINT + name);
                    }
                }
                if (droppedByCap > 0) {
                    LOGGER.warnf("MCP server '%s' offers this agent %d tools after its whitelist/blacklist — keeping the first %d, "
                            + "dropping %d (eddi.mcp.tools.max-per-server). Name the tools the agent needs in toolsWhitelist.",
                            sanitize(groupId(mcpCallsConfig)), keptFromServer + droppedByCap, toolCap, droppedByCap);
                }

                // Resource bridge — explicit opt-in per config, and deliberately NOT
                // run through the whitelist above: that filter governs names the
                // SERVER advertises, while these two are synthesized by EDDI (see
                // resourceBridgeTools' own doc comment). Collision handling matches
                // the loop above: first writer keeps the name, loudly.
                if (Boolean.TRUE.equals(mcpCallsConfig.getExposeResources())) {
                    try {
                        var bridge = mcpToolProviderManager.resourceBridgeTools(serverConfig, SecretAccess.agent(memory.getAgentId()));
                        for (ToolSpecification spec : bridge.toolSpecs()) {
                            ToolExecutor executor = bridge.executors().get(spec.name());
                            if (executor == null || executors.containsKey(spec.name())) {
                                LOGGER.warnf("mcpcalls resource-bridge tool '%s' dropped (missing executor or name collision)",
                                        sanitize(spec.name()));
                                continue;
                            }
                            toolSpecs.add(spec);
                            executors.put(spec.name(), executor);
                            resolversOut.put(spec.name(), RemoteToolRequestResolvers.forMcp(mcpCallsConfig.getMcpServerUrl(), spec.name(),
                                    mcpCallsConfig.getApiKey() != null && !mcpCallsConfig.getApiKey().isBlank()));
                            groupsOut.put(spec.name(), group);
                            if (trustHints) {
                                // Listing and reading resources, synthesized by EDDI: read-only
                                // for the same trusted server.
                                endpointsOut.put(spec.name(), READ_ONLY_ENDPOINT + spec.name());
                            }
                        }
                    } catch (IllegalArgumentException e) {
                        // Same static-configuration rejection discoverTools reports for
                        // the server's tools — surfaced the same way instead of thrown,
                        // so a bad bridge config cannot take down the whole discovery.
                        failures.add(new McpToolProviderManager.McpServerFailure(
                                mcpCallsConfig.getName() != null ? mcpCallsConfig.getName() : mcpCallsConfig.getMcpServerUrl(),
                                mcpCallsConfig.getMcpServerUrl(),
                                McpToolProviderManager.McpFailureKind.INVALID_CONFIGURATION, e.getMessage()));
                    }
                }
            }

            LOGGER.debugf("Discovered %d mcpcalls tools from workflow", toolSpecs.size());
        } catch (Exception e) {
            LOGGER.warn("Failed to discover mcpcalls tools from workflow", e);
        }

        return new McpToolProviderManager.McpToolsResult(toolSpecs, executors, failures);
    }
}
