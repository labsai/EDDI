/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Answers, for the upload endpoint, whether a conversation's agent asks for a
 * large document to be processed as soon as it is uploaded (WP-4.5 step 5).
 * <p>
 * {@code large.processOnUpload} is a setting of an LLM task, and an upload has
 * no task: the agent is asked instead. The answer is yes when <b>any</b> LLM
 * task of the agent has the document tools ({@code documents.structure} not
 * {@code OFF}) and {@code large.processOnUpload} — the same pair the forwarder
 * reads on the first turn that sees the file, which stays the backstop for
 * every case this answers no or cannot answer. Never throws: a configuration
 * that cannot be read answers no.
 */
@ApplicationScoped
public class DocumentUploadPolicy {

    private static final Logger LOGGER = Logger.getLogger(DocumentUploadPolicy.class);

    static final String LLM_TYPE = "eddi://ai.labs.llm";

    private final IAgentStore agentStore;
    private final IWorkflowStore workflowStore;
    private final IResourceClientLibrary resourceClientLibrary;
    private final DocumentSettings documentSettings;

    @Inject
    public DocumentUploadPolicy(IAgentStore agentStore, IWorkflowStore workflowStore, IResourceClientLibrary resourceClientLibrary,
            DocumentSettings documentSettings) {
        this.agentStore = agentStore;
        this.workflowStore = workflowStore;
        this.resourceClientLibrary = resourceClientLibrary;
        this.documentSettings = documentSettings;
    }

    /**
     * Whether the agent asks for processing on upload.
     *
     * @param agentId
     *            the conversation's agent; {@code null} answers no
     * @param agentVersion
     *            its version; {@code null} answers no
     */
    public boolean processOnUpload(String agentId, Integer agentVersion) {
        if (agentId == null || agentVersion == null) {
            return false;
        }
        try {
            var steps = WorkflowTraversal.discoverConfigs(new ConversationMemory(agentId, agentVersion), LLM_TYPE, LlmConfiguration.class,
                    agentStore, workflowStore, resourceClientLibrary);
            for (var step : steps) {
                LlmConfiguration config = step.config();
                if (config == null || config.tasks() == null) {
                    continue;
                }
                for (LlmConfiguration.Task task : config.tasks()) {
                    if (task == null) {
                        continue;
                    }
                    EffectiveDocumentsConfig documents = EffectiveDocumentsConfig.resolve(task.getDocuments(), documentSettings);
                    if (DocumentForwardPlanner.hasDocumentTools(documents) && documents.large() != null
                            && documents.large().processOnUpload()) {
                        return true;
                    }
                }
            }
            return false;
        } catch (RuntimeException e) {
            LOGGER.debugf("Whether the agent processes large documents on upload could not be read: %s", e.getClass().getSimpleName());
            return false;
        }
    }
}
