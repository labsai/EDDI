/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.agents;

import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.ReferringVersions;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;

import java.util.Collection;
import java.util.List;

/**
 * Versioned store for agent configurations, the resources that tie workflows,
 * channels and capabilities together into a deployable agent. The runtime
 * orchestrators and the REST layer read agents through this interface; the
 * lookup below lists which agents reference a given workflow so callers can
 * warn about destructive changes before they happen.
 */
public interface IAgentStore extends IResourceStore<AgentConfiguration> {
    /**
     * {@link #update(String, Integer, Object)}, declaring whether the new version
     * is compatible with the one it replaces — see
     * {@link AgentConfiguration#getCompatibilityGeneration()}. The plain update is
     * this with {@code compatible = false}: every new version is a breaking change
     * unless the caller says otherwise.
     */
    Integer update(String id, Integer version, AgentConfiguration agentConfiguration, boolean compatible)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException;

    /**
     * The agent's newest version, a soft-deleted one included. A soft delete leaves
     * no current version, so {@link #getCurrentResourceId(String)} throws, while
     * the deleted version — and whatever it recorded, a key revocation for instance
     * — stays readable through {@link #readIncludingDeleted(String, Integer)}.
     *
     * @throws IResourceStore.ResourceNotFoundException
     *             if the agent has no version left (deleted permanently, or never
     *             created)
     */
    Integer getNewestVersionIncludingDeleted(String id) throws IResourceStore.ResourceNotFoundException;

    /**
     * Records {@code create_sub_agent}'s provenance on an agent version in place,
     * without writing a new version.
     * <p>
     * In-process only, and deliberately not on {@code IRestAgentStore}: every REST
     * write drops a {@code dynamicOrigin} the body carries, because whoever could
     * set it could plant an agent that another user's sub-agent cap counts and
     * another conversation's cleanup deletes. {@code AgentSetupService} creates the
     * agent over the REST loopback without the marker and stamps it here, on the
     * version it just created, before deploying it.
     *
     * @throws IResourceStore.ResourceModifiedException
     *             if {@code version} is no longer the agent's current version — the
     *             stamp never lands on a version a later write has replaced
     */
    void stampDynamicOrigin(String id, Integer version, AgentConfiguration.DynamicOrigin dynamicOrigin)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException;

    List<DocumentDescriptor> getAgentDescriptorsContainingWorkflow(String workflowId, Integer workflowVersion, boolean includePreviousVersions)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException;

    /**
     * The agent versions, live and historical, whose {@code workflows} list any of
     * {@code workflowUris} exactly ({@code ...?version=<n>}). Ids only — nothing is
     * read — in two indexed queries per {@value #REFERENCE_QUERY_CHUNK} URIs
     * (MongoDB: the {@code workflows} field; PostgreSQL: the {@code jsonb_path_ops}
     * GIN index on {@code resources.data} and {@code resources_history.data}).
     */
    ReferringVersions findAgentVersionsListing(Collection<String> workflowUris);

    /** How many URIs one reverse-lookup query carries. */
    int REFERENCE_QUERY_CHUNK = 50;
}
