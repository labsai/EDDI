/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.mcpcalls.model.McpCallsConfiguration;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.engine.hitl.tools.SelfUngatingGuard.Protection;
import ai.labs.eddi.engine.hitl.tools.SelfUngatingGuard.StoredGateLookup;
import ai.labs.eddi.engine.hitl.tools.SelfUngatingGuard.StoredLlmLookup;
import ai.labs.eddi.engine.hitl.tools.SelfUngatingGuard.StoredMcpLookup;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jboss.logging.Logger;

import java.net.URI;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Resolves, at gate time, what an approved tool call must not write to: the
 * acting agent, the workflows it lists and every extension resource those
 * workflows reference (security review 2026-10-15, finding L13).
 * <p>
 * The agent id alone recognised only the loop's hinge. The LLM configuration,
 * rules and api-call documents an agent runs on carry their own ids, and a
 * write to one of them — {@code PUT /llmstore/llms/{own-llm-id}} with a
 * permissive document — rewrites what the agent does without naming the agent
 * anywhere. Those ids are read from the stores here, once per resumed batch,
 * and handed to {@link ai.labs.eddi.engine.hitl.tools.SelfUngatingGuard} as a
 * {@link Protection}.
 * <p>
 * A read that fails does not weaken the gate: the protection is marked
 * unresolved and the guard then refuses every write to a configuration store,
 * because it cannot tell the agent's own documents from another's.
 */
final class ActingAgentResources {

    private static final Logger LOGGER = Logger.getLogger(ActingAgentResources.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String LLM_URI_PREFIX = "eddi://ai.labs.llm/llmstore/llms/";
    private static final String MCP_URI_PREFIX = "eddi://ai.labs.mcpcalls/mcpcallsstore/mcpcalls/";

    /**
     * The id at the end of an {@code eddi://…/{id}?version=n} URI, in either shape
     * a backend mints: a 24-hex MongoDB ObjectId or a canonical 8-4-4-4-12 UUID
     * (PostgreSQL). Matching only the former made every id on a PostgreSQL
     * deployment invisible to the gate — and "no id found" read as "nothing to
     * protect", not as a failure.
     */
    private static final Pattern RESOURCE_ID = Pattern
            .compile("/([0-9a-fA-F]{24}|[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})(?:\\?|$)");
    private static final Pattern VERSION = Pattern.compile("(?:^|[?&])version=(\\d+)");

    private ActingAgentResources() {
    }

    static Protection resolve(IAgentStore agentStore, IWorkflowStore workflowStore, String agentId, Integer agentVersion) {
        return resolve(agentStore, workflowStore, null, agentId, agentVersion);
    }

    /**
     * @param resourceClientLibrary
     *            reads the stored LLM configuration an LLM-store write targets, so
     *            the guard can refuse one that drops a stored task gate by
     *            omission; also reads the stored MCP configuration a patch targets;
     *            nullable
     */
    static Protection resolve(IAgentStore agentStore, IWorkflowStore workflowStore, IResourceClientLibrary resourceClientLibrary,
                              String agentId, Integer agentVersion) {
        StoredGateLookup storedGatesLookup = agentStore == null ? null : targetId -> {
            AgentConfiguration target = agentStore.read(targetId, agentStore.getCurrentResourceId(targetId).getVersion());
            return target.getHitlConfig() == null ? null : MAPPER.valueToTree(target.getHitlConfig());
        };
        StoredLlmLookup storedLlms = resourceClientLibrary == null ? null : (llmId, version) -> {
            if (version == null) {
                // An update names its version; without one nothing can be compared.
                throw new IllegalArgumentException("no version");
            }
            return MAPPER.valueToTree(
                    resourceClientLibrary.getResource(URI.create(LLM_URI_PREFIX + llmId + "?version=" + version), LlmConfiguration.class));
        };
        StoredMcpLookup storedMcps = resourceClientLibrary == null
                ? null
                : (mcpCallsId, version) -> MAPPER.valueToTree(
                        resourceClientLibrary.getResource(URI.create(MCP_URI_PREFIX + mcpCallsId + "?version=" + version),
                                McpCallsConfiguration.class));
        Protection p = resolve(agentStore, workflowStore, agentId, agentVersion, storedGatesLookup, storedLlms);
        return new Protection(p.actingAgentId(), p.ownResourceIds(), p.resourcesUnresolved(), p.storedGates(), p.storedLlms(), storedMcps);
    }

    private static Protection resolve(IAgentStore agentStore, IWorkflowStore workflowStore, String agentId, Integer agentVersion,
                                      StoredGateLookup storedGatesLookup, StoredLlmLookup storedLlms) {
        if (agentId == null || agentId.isBlank()) {
            return new Protection(agentId, Set.of(), false, storedGatesLookup, storedLlms);
        }
        if (agentStore == null || workflowStore == null) {
            LOGGER.warnf("Own resources of agent '%s' cannot be resolved without the agent and workflow stores — every configuration "
                    + "store write in this approved batch is refused", sanitize(agentId));
            return new Protection(agentId, Set.of(), true, storedGatesLookup, storedLlms);
        }
        Set<String> ids = new HashSet<>();
        try {
            int version = agentVersion != null && agentVersion > 0 ? agentVersion : agentStore.getCurrentResourceId(agentId).getVersion();
            AgentConfiguration agent = agentStore.read(agentId, version);
            if (agent.getWorkflows() != null) {
                for (URI workflowUri : agent.getWorkflows()) {
                    String workflowId = idOf(workflowUri.toString());
                    if (workflowId == null) {
                        continue;
                    }
                    ids.add(workflowId);
                    Integer workflowVersion = versionOf(workflowUri.toString());
                    WorkflowConfiguration workflow = workflowStore.read(workflowId,
                            workflowVersion != null ? workflowVersion : workflowStore.getCurrentResourceId(workflowId).getVersion());
                    if (workflow.getWorkflowSteps() == null) {
                        continue;
                    }
                    for (WorkflowConfiguration.WorkflowStep step : workflow.getWorkflowSteps()) {
                        // A step names its resource as config.uri — and a parser step names
                        // several more under extensions.dictionaries[].config.uri and
                        // extensions.corrections[].config.uri. Every uri at any depth of
                        // either map is a document the agent runs on.
                        collectUris(step.getConfig(), ids);
                        collectUris(step.getExtensions(), ids);
                    }
                }
            }
        } catch (Exception e) {
            LOGGER.warnf("Own resources of agent '%s' could not be resolved (%s) — every configuration store write in this approved "
                    + "batch is refused", sanitize(agentId), e.getClass().getSimpleName());
            return new Protection(agentId, ids, true, storedGatesLookup, storedLlms);
        }
        return new Protection(agentId, ids, false, storedGatesLookup, storedLlms);
    }

    /**
     * Adds the id of every {@code uri} value found at any depth of {@code node}.
     */
    static void collectUris(Object node, Set<String> ids) {
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if ("uri".equals(entry.getKey()) && entry.getValue() != null) {
                    String id = idOf(entry.getValue().toString());
                    if (id != null) {
                        ids.add(id);
                    }
                } else {
                    collectUris(entry.getValue(), ids);
                }
            }
        } else if (node instanceof Iterable<?> list) {
            for (Object element : list) {
                collectUris(element, ids);
            }
        }
    }

    static String idOf(String uri) {
        if (uri == null) {
            return null;
        }
        Matcher m = RESOURCE_ID.matcher(uri);
        return m.find() ? m.group(1) : null;
    }

    static Integer versionOf(String uri) {
        if (uri == null) {
            return null;
        }
        Matcher m = VERSION.matcher(uri);
        if (!m.find()) {
            return null;
        }
        try {
            return Integer.valueOf(m.group(1));
        } catch (NumberFormatException e) {
            // A digit run too long for an int is not a version; the caller then reads
            // the current one, as for a URI with no version at all.
            return null;
        }
    }

    /** Exposed for the stored-gate comparison test. */
    static JsonNode hitlConfigJson(AgentConfiguration agent) {
        return agent == null || agent.getHitlConfig() == null ? null : MAPPER.valueToTree(agent.getHitlConfig());
    }
}
