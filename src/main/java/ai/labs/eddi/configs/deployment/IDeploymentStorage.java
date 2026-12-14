/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.deployment;

import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.configs.deployment.model.ReadableDeploymentInfos;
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

    /**
     * Writes the record's status. Clears any write token (see the overload): every
     * ordinary deploy or undeploy is a newer decision than the write that left it.
     */
    void setDeploymentInfo(String environment, String agentId, Integer agentVersion, DeploymentInfo.DeploymentStatus deploymentStatus);

    /**
     * Sets the record undeployed and stamps it with {@code writeToken} - only while
     * it still says deployed, as one storage-level step. The token stays on the
     * record until its next write. A sub-agent teardown stamps the records it marks
     * undeployed this way, so a later {@link #setDeployedIfUnchanged} can tell its
     * own write from any newer decision about the same record, and an undeploy
     * decided just before it is never stamped.
     *
     * @return whether the record was set undeployed
     */
    boolean setUndeployedIfDeployed(String environment, String agentId, Integer agentVersion, String writeToken);

    /**
     * Sets the record deployed - only while it still says undeployed and carries
     * {@code writeToken}, as one storage-level step. Any write since the stamped
     * one (a deploy, an undeploy, a delete) removed the token, and that newer
     * decision stands.
     *
     * @return whether the record was set deployed
     */
    boolean setDeployedIfUnchanged(String environment, String agentId, Integer agentVersion, String writeToken);

    /**
     * Removes the write token from every record of {@code agentId} that still says
     * undeployed and carries one, in every environment and version, as one
     * storage-level step; the status is not changed and nothing else is touched.
     * After it, no {@link #setDeployedIfUnchanged} of an earlier token matches: an
     * explicit undeploy uses it to supersede the restores an earlier teardown left.
     *
     * @return how many records lost their token
     */
    long clearWriteTokensOfUndeployed(String agentId);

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
     * As {@link #readDeploymentInfos(String)}, from the authoritative copy (the
     * replica-set primary on MongoDB). The default reads as
     * {@link #readDeploymentInfos(String)}: a backend without replicas has nothing
     * fresher to offer.
     */
    default List<DeploymentInfo> readDeploymentInfosFromPrimary(String deploymentStatus) throws IResourceStore.ResourceStoreException {
        return readDeploymentInfos(deploymentStatus);
    }

    /**
     * As {@link #readDeploymentInfos(String)}, but a record this release cannot
     * read is logged and left out instead of failing the read. Only for callers to
     * which a missing record means nothing worse than not acting on it, such as the
     * deployment sweep: one bad row must not stop every other agent from being
     * deployed at startup. A caller that would act on a record's absence must
     * confirm it with the strict read first, as the sweep's cluster undeploy does.
     * A storage that leaves rows out returns a {@link ReadableDeploymentInfos}
     * naming the rows this read skipped, so the readiness check can count them and
     * removal decisions can be held for the agents they are about.
     */
    default List<DeploymentInfo> readReadableDeploymentInfos(String deploymentStatus) throws IResourceStore.ResourceStoreException {
        return readDeploymentInfos(deploymentStatus);
    }

    /**
     * As {@link #readReadableDeploymentInfos(String)} over every record, whatever
     * its status — so a row whose status this release cannot read is reported as
     * skipped instead of being filtered out by the query.
     */
    default List<DeploymentInfo> readReadableDeploymentInfos() throws IResourceStore.ResourceStoreException {
        return readDeploymentInfos();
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
