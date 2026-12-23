/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.configs.rag.IRestRagStore;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.IRestAgentStore;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.IRestAgentGroupStore;
import ai.labs.eddi.configs.llm.ILlmStore;
import ai.labs.eddi.configs.llm.IRestLlmStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import ai.labs.eddi.modules.llm.impl.RestrictedProviderPointing;
import ai.labs.eddi.utils.RestUtilities;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Names, at startup, the stored configurations whose model
 * {@link RestrictedProviderPointing} will refuse to build, so an administrator
 * learns of them from the log of the upgrade rather than from a failed turn
 * (#1621).
 * <p>
 * The current version of every LLM, agent, group and knowledge-base (RAG)
 * configuration is read: the four kinds of document that name a chat provider,
 * a knowledge base through its {@code companionText} model. Advisory and never
 * fatal; it runs off the startup thread and changes nothing.
 */
@ApplicationScoped
public class RestrictedProviderPointingStartupCheck {

    private static final Logger LOGGER = Logger.getLogger(RestrictedProviderPointingStartupCheck.class);

    private static final int BATCH_SIZE = 200;

    /** Pages read at most per kind: 100 000 documents. */
    private static final int MAX_PAGES = 500;

    /** Configurations named in the warning; the rest are counted. */
    static final int MAX_NAMED = 50;

    private final LlmProviderAuthorPolicy policy;
    private final WorkspaceSettings workspaceSettings;
    private final IDocumentDescriptorStore descriptorStore;
    private final ILlmStore llmStore;
    private final IAgentStore agentStore;
    private final IAgentGroupStore groupStore;
    private final IRagStore ragStore;

    @Inject
    public RestrictedProviderPointingStartupCheck(LlmProviderAuthorPolicy policy, WorkspaceSettings workspaceSettings,
            IDocumentDescriptorStore descriptorStore, ILlmStore llmStore, IAgentStore agentStore, IAgentGroupStore groupStore,
            IRagStore ragStore) {
        this.policy = policy;
        this.workspaceSettings = workspaceSettings;
        this.descriptorStore = descriptorStore;
        this.llmStore = llmStore;
        this.agentStore = agentStore;
        this.groupStore = groupStore;
        this.ragStore = ragStore;
    }

    // CDI requires the @Observes parameter for event discovery; not read directly
    void onStart(@Observes StartupEvent event) {
        OrgJobs.run("startup:RestrictedProviderPointingStartupCheck.onStart",
                () -> Thread.ofVirtual().name("restricted-provider-pointing-check").start(OrgPropagation.wrap(() -> {
                    try {
                        check();
                    } catch (RuntimeException e) {
                        LOGGER.warnf("[LLM-PROVIDER] Could not check the stored configurations of restricted providers: %s",
                                sanitize(e.getMessage()));
                    }
                })));
    }

    /** Logs the affected configurations and returns them. */
    List<String> check() {
        List<String> affected = new ArrayList<>();
        List<String> unlisted = new ArrayList<>();
        int unreadable = scan("LLM configuration", IRestLlmStore.resourceURI, llmStore, affected, unlisted)
                + scan("agent", IRestAgentStore.resourceURI, agentStore, affected, unlisted)
                + scan("group", IRestAgentGroupStore.resourceURI, groupStore, affected, unlisted)
                + scan("knowledge base", IRestRagStore.resourceURI, ragStore, affected, unlisted);
        if (unreadable > 0 || !unlisted.isEmpty()) {
            LOGGER.warnf("[LLM-PROVIDER] The restricted-provider check is incomplete: %d configuration(s) could not be read%s. A "
                    + "configuration it did not check is still refused when its model is built.", unreadable,
                    unlisted.isEmpty() ? "" : ", and not every " + String.join(", ", unlisted) + " was listed");
        }
        if (!affected.isEmpty()) {
            List<String> named = affected.size() > MAX_NAMED ? affected.subList(0, MAX_NAMED) : affected;
            String more = affected.size() > MAX_NAMED ? " and " + (affected.size() - MAX_NAMED) + " more" : "";
            LOGGER.warnf("[LLM-PROVIDER] %d configuration(s) point a restricted LLM provider through a global variable an editor can "
                    + "change, so that model is NOT built. Affected (current version only): %s%s. Write the listed parameters literally, or "
                    + "keep them in a variable only an administrator can write "
                    + "(docs/security.md#llm-provider-settings-only-an-administrator-may-author).", affected.size(),
                    String.join(" | ", named), more);
        }
        return affected;
    }

    private <T> int scan(String kind, String resourceUri, IResourceStore<T> store, List<String> affected, List<String> unlisted) {
        String type = RestUtilities.extractDescriptorType(resourceUri);
        int unreadable = 0;
        boolean complete = false;
        for (int page = 0; page < MAX_PAGES; page++) {
            List<DocumentDescriptor> batch;
            try {
                batch = descriptorStore.readDescriptors(type, "", page, BATCH_SIZE, false);
            } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceNotFoundException e) {
                LOGGER.warnf("[LLM-PROVIDER] Could not list every %s for the restricted-provider check: %s", kind, sanitize(e.getMessage()));
                break;
            }
            if (batch == null || batch.isEmpty()) {
                complete = true;
                break;
            }
            for (DocumentDescriptor descriptor : batch) {
                var resource = descriptor == null || descriptor.getResource() == null
                        ? null
                        : RestUtilities.extractResourceId(descriptor.getResource());
                if (resource == null || resource.getId() == null) {
                    continue;
                }
                try {
                    IResourceStore.IResourceId current = store.getCurrentResourceId(resource.getId());
                    Set<String> steered = steeredParameters(store.read(current.getId(), current.getVersion()));
                    if (!steered.isEmpty()) {
                        String name = descriptor.getName() == null || descriptor.getName().isBlank() ? "(unnamed)" : descriptor.getName();
                        affected.add(kind + " " + sanitize(name) + " (" + current.getId() + " v" + current.getVersion() + "): "
                                + sanitize(String.join(", ", steered)));
                    }
                } catch (Exception e) {
                    unreadable++;
                    LOGGER.debugf("[LLM-PROVIDER] Could not check %s %s: %s", kind, sanitize(resource.getId()), sanitize(e.getMessage()));
                }
            }
            if (batch.size() < BATCH_SIZE) {
                complete = true;
                break;
            }
        }
        if (!complete) {
            unlisted.add(kind);
        }
        return unreadable;
    }

    /** {@code provider parameter=${vars:…}} for each refused parameter. */
    private Set<String> steeredParameters(Object document) {
        boolean enforced = workspaceSettings.isEnforcing();
        Set<String> steered = new TreeSet<>();
        for (LlmProviderAuthorPolicy.ProviderPointing pointing : policy.restrictedChatPointing(document)) {
            pointing.parameters().forEach((parameter, value) -> RestrictedProviderPointing.steeringReference(value, enforced)
                    .ifPresent(reference -> steered.add(pointing.provider() + " " + parameter + "=" + reference)));
        }
        return steered;
    }
}
