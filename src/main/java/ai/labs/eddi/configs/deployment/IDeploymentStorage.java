/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.deployment;

import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.datastore.IResourceStore;

import java.util.List;

/**
 * Database-agnostic storage interface for deployment information.
 * <p>
 * Implementations: {@code MongoDeploymentStorage} and
 * {@code PostgresDeploymentStorage}; the {@code DataStoreProducers} producer
 * picks one by the configured datastore type.
 */
public interface IDeploymentStorage {

    void setDeploymentInfo(String environment, String agentId, Integer agentVersion, DeploymentInfo.DeploymentStatus deploymentStatus);

    DeploymentInfo readDeploymentInfo(String environment, String agentId, Integer agentVersion) throws IResourceStore.ResourceStoreException;

    List<DeploymentInfo> readDeploymentInfos() throws IResourceStore.ResourceStoreException;

    /**
     * Every deployment record, or those with {@code deploymentStatus}. Fails with
     * {@link IResourceStore.ResourceStoreException} when a record cannot be read,
     * never returns a partial list: callers such as the orphan scan, the purge
     * re-check and the vault grant analysis read the absence of a record as "not
     * deployed", and a silently dropped row would let them delete or revoke what a
     * deployed agent still uses.
     */
    List<DeploymentInfo> readDeploymentInfos(String deploymentStatus) throws IResourceStore.ResourceStoreException;

    /**
     * As {@link #readDeploymentInfos(String)}, but a record this release cannot
     * read is logged and left out instead of failing the read. Only for callers to
     * which a missing record means nothing worse than not acting on it, such as the
     * deployment sweep: one bad row must not stop every other agent from being
     * deployed at startup. A caller that would act on a record's absence must
     * confirm it with the strict read first, as the sweep's cluster undeploy does.
     */
    default List<DeploymentInfo> readReadableDeploymentInfos(String deploymentStatus) throws IResourceStore.ResourceStoreException {
        return readDeploymentInfos(deploymentStatus);
    }

    /**
     * The {@code deployed} records this node met and could not read, as
     * {@code environment/agentId/version}: agents meant to be deployed that
     * {@link #readReadableDeploymentInfos} leaves out, so the readiness check can
     * count them. Empty for a storage that never leaves a record out.
     */
    default List<String> unreadableDeployedRows() {
        return List.of();
    }

    /**
     * Deletes every deployment record belonging to an Agent, across all
     * environments and versions. For when the Agent itself is gone — a deployment
     * record whose Agent no longer exists makes the runtime attempt (and fail) a
     * redeploy on every startup.
     *
     * @return the number of deployment records removed
     */
    int deleteDeploymentInfos(String agentId) throws IResourceStore.ResourceStoreException;

    /**
     * Deletes the single deployment record identified by environment, Agent and
     * version. For callers that have established only that <em>this</em> version is
     * gone: deleting agent-wide there would take out sibling records they never
     * checked.
     *
     * @return the number of deployment records removed (0 or 1)
     */
    int deleteDeploymentInfo(String environment, String agentId, Integer agentVersion) throws IResourceStore.ResourceStoreException;
}
