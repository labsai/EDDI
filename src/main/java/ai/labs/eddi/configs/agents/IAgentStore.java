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
     * Whether the agent has a current version, read from the authoritative copy
     * (the replica-set primary on MongoDB) rather than the nearest member. For
     * decisions that delete on a "no": a lagging secondary can still show a
     * configuration a permanent delete removed, or miss one just written.
     *
     * @throws RuntimeException
     *             when the store cannot be read — never taken as "no"
     */
    boolean hasCurrentVersionOnPrimary(String id);

    /**
     * The agent's current version and its configuration, read together from the
     * authoritative copy (the replica-set primary on MongoDB). For a decision that
     * deletes or undeploys on what the configuration says — a sub-agent's retain
     * flag, say: a lagging secondary can still answer the version before a
     * {@code retain_agent} stored {@code retained=true}.
     *
     * @return {@code null} when the agent has no current version
     * @throws IResourceStore.ResourceStoreException
     *             when it cannot be read — never taken as "no current version"
     */
    CurrentAgent readCurrentOnPrimary(String id) throws IResourceStore.ResourceStoreException;

    /** An agent's current version and its configuration, read together. */
    record CurrentAgent(int version, AgentConfiguration configuration) {
    }

    /**
     * Removes the agent's version history, but only while it has no current
     * version; a current version is never removed. For finishing a permanent delete
     * that removed the current version and then failed — a retry must not erase an
     * agent written under the id since. On PostgreSQL the check and the removal are
     * one statement; on MongoDB they are two, kept apart from same-node writes of
     * the id by the store's per-id lock but not from another node's.
     *
     * @return {@code true} when the agent has no current version (its history, if
     *         any, is gone now); {@code false} when it has one, and nothing was
     *         removed
     */
    boolean deleteHistoryIfNoCurrentVersion(String id);

    /**
     * Records {@code create_sub_agent}'s provenance on an agent as a new version,
     * the successor of {@code version}, and returns that new version.
     * <p>
     * In-process only, and deliberately not on {@code IRestAgentStore}: every REST
     * write drops a {@code dynamicOrigin} the body carries, because whoever could
     * set it could plant an agent that another user's sub-agent cap counts and
     * another conversation's cleanup deletes. {@code AgentSetupService} creates the
     * agent over the REST loopback without the marker, stamps it here, and deploys
     * the version this returns.
     * <p>
     * A new version rather than a rewrite of {@code version} in place: an update
     * that read {@code version} before the stamp copies the unmarked value it read,
     * and an in-place stamp leaves {@code version} current, so that update's
     * version check passed and its successor erased the marker. Advancing the
     * version makes that update's check fail instead.
     *
     * @return the new, marked version
     * @throws IResourceStore.ResourceModifiedException
     *             if {@code version} is no longer the agent's current version — the
     *             stamp never lands on a version a later write has replaced
     */
    Integer stampDynamicOrigin(String id, Integer version, AgentConfiguration.DynamicOrigin dynamicOrigin)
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
