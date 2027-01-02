/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.datastore.IResourceStore.IResourceId;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.utils.RestUtilities;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * The httpcalls and LLM configurations the deployed agents run, by the exact
 * version each agent pins. That is often not the current one, and it is the one
 * whose calls are sent.
 * <p>
 * Reads the deployment records, which all nodes share, and this node's running
 * agents. An agent deployed on another node with {@code autoDeploy=false} is in
 * neither.
 */
@ApplicationScoped
public class DeployedConfigurations {

    private static final Logger LOGGER = Logger.getLogger(DeployedConfigurations.class);

    private static final Set<String> CONFIG_HOSTS = Set.of("ai.labs.apicalls", "ai.labs.httpcalls", "ai.labs.llm");

    /**
     * @param resources
     *            the configurations, each once
     * @param complete
     *            false when something on the way could not be read
     */
    public record Found(List<URI> resources, boolean complete) {
    }

    private final IDeploymentStore deploymentStore;
    private final IAgentFactory agentFactory;
    private final IAgentStore agentStore;
    private final IWorkflowStore workflowStore;

    @Inject
    public DeployedConfigurations(IDeploymentStore deploymentStore, IAgentFactory agentFactory, IAgentStore agentStore,
            IWorkflowStore workflowStore) {
        this.deploymentStore = deploymentStore;
        this.agentFactory = agentFactory;
        this.agentStore = agentStore;
        this.workflowStore = workflowStore;
    }

    /** Never throws. */
    public Found find() {
        boolean complete = true;
        // Agents share workflows and configurations: each document is read once.
        Map<String, AgentVersion> agents = new LinkedHashMap<>();
        complete &= collectRecorded(agents);
        complete &= collectRunning(agents);
        Set<URI> workflows = new LinkedHashSet<>();
        for (AgentVersion agent : agents.values()) {
            try {
                AgentConfiguration configuration = agentStore.read(agent.id(), agent.version());
                if (configuration.getWorkflows() != null) {
                    workflows.addAll(configuration.getWorkflows());
                }
            } catch (Exception e) {
                complete = unread("agent", agent.id() + " v" + agent.version(), e);
            }
        }
        Set<URI> resources = new LinkedHashSet<>();
        for (URI workflow : workflows) {
            try {
                IResourceId id = RestUtilities.extractResourceId(workflow);
                collectSteps(workflowStore.read(id.getId(), id.getVersion()), resources);
            } catch (Exception e) {
                complete = unread("workflow", String.valueOf(workflow), e);
            }
        }
        return new Found(List.copyOf(resources), complete);
    }

    private record AgentVersion(String id, Integer version) {
    }

    private boolean collectRecorded(Map<String, AgentVersion> agents) {
        try {
            List<DeploymentInfo> records = deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed);
            for (DeploymentInfo deployment : records == null ? List.<DeploymentInfo>of() : records) {
                add(agents, deployment.getAgentId(), deployment.getAgentVersion());
            }
            return true;
        } catch (Exception e) {
            return unread("the deployment records", "", e);
        }
    }

    private boolean collectRunning(Map<String, AgentVersion> agents) {
        try {
            for (Deployment.Environment environment : Deployment.Environment.values()) {
                List<IAgent> running = agentFactory.getAllDeployedAgents(environment);
                for (IAgent agent : running == null ? List.<IAgent>of() : running) {
                    add(agents, agent.getAgentId(), agent.getAgentVersion());
                }
            }
            return true;
        } catch (Exception e) {
            return unread("the running agents", "", e);
        }
    }

    private static void add(Map<String, AgentVersion> agents, String id, Integer version) {
        if (id != null && version != null) {
            agents.putIfAbsent(id + "/" + version, new AgentVersion(id, version));
        }
    }

    private static void collectSteps(WorkflowConfiguration workflow, Set<URI> sink) {
        if (workflow.getWorkflowSteps() == null) {
            return;
        }
        for (WorkflowConfiguration.WorkflowStep step : workflow.getWorkflowSteps()) {
            Object configured = step.getConfig() == null ? null : step.getConfig().get("uri");
            if (configured != null) {
                URI uri = URI.create(configured.toString().trim());
                if (uri.getHost() != null && CONFIG_HOSTS.contains(uri.getHost())) {
                    sink.add(uri);
                }
            }
        }
    }

    /** Always false, for the caller's {@code complete}. */
    private static boolean unread(String what, String name, Exception e) {
        LOGGER.debugf("Could not read %s %s while looking for deployed configurations: %s", what, sanitize(name), sanitize(e.getMessage()));
        return false;
    }
}
