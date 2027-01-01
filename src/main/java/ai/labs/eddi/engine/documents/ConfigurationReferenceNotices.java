/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.llm.ILlmStore;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.configs.workflows.rest.RestWorkflowStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.documents.summary.SummaryModel;
import ai.labs.eddi.engine.model.DeploymentPreflight;
import ai.labs.eddi.utils.RestUtilities;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.URI;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Tells whoever saves or deploys an agent which of the configurations its tasks
 * name by id will not work for it ({@link ConfigurationReferenceAccess}). The
 * save of the LLM configuration cannot: it knows its author, not the agents
 * that will run it or who owns them. Without this a document search would
 * quietly stay lexical.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class ConfigurationReferenceNotices {

    private static final Logger LOGGER = Logger.getLogger(ConfigurationReferenceNotices.class);

    /** Stable code of the notice. */
    public static final String NOT_USABLE = "NAMED_CONFIGURATION_NOT_USABLE";

    private final ConfigurationReferenceAccess access;
    private final IAgentStore agentStore;
    private final IWorkflowStore workflowStore;
    private final ILlmStore llmStore;

    @Inject
    public ConfigurationReferenceNotices(ConfigurationReferenceAccess access, IAgentStore agentStore, IWorkflowStore workflowStore,
            ILlmStore llmStore) {
        this.access = access;
        this.agentStore = agentStore;
        this.workflowStore = workflowStore;
        this.llmStore = llmStore;
    }

    /**
     * One notice per reference that will not work. Never fails: what cannot be read
     * here is refused when the agent runs.
     */
    public List<DeploymentPreflight.Notice> notices(String agentId, Integer version) {
        if (agentId == null || version == null) {
            return List.of();
        }
        Set<String> said = new LinkedHashSet<>();
        try {
            AgentConfiguration agent = agentStore.read(agentId, version);
            if (agent == null || agent.getWorkflows() == null) {
                return List.of();
            }
            for (URI workflowUri : agent.getWorkflows()) {
                IResourceStore.IResourceId workflowId = RestUtilities.extractResourceId(workflowUri);
                WorkflowConfiguration workflow = workflowId == null ? null : workflowStore.read(workflowId.getId(), workflowId.getVersion());
                for (URI uri : RestWorkflowStore.referencedResources(workflow).values()) {
                    if (SummaryModel.LLM_RESOURCE_HOST.equals(uri.getHost())) {
                        IResourceStore.IResourceId llm = RestUtilities.extractResourceId(uri);
                        said.addAll(access.unusableBy(agentId, llmStore.read(llm.getId(), llm.getVersion())));
                    }
                }
            }
        } catch (IResourceStore.ResourceNotFoundException | IResourceStore.ResourceStoreException | RuntimeException e) {
            LOGGER.debugf("Could not tell which configurations agent %s v%s names but may not use: %s", sanitize(agentId), version,
                    sanitize(e.getMessage()));
        }
        return said.stream().map(message -> new DeploymentPreflight.Notice(NOT_USABLE, false, message)).toList();
    }
}
