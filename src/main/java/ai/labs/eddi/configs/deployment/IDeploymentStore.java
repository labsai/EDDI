/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.deployment;

import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo.DeploymentStatus;
import ai.labs.eddi.datastore.IResourceStore;

import java.util.List;

/**
 * Persistence store for which agent versions are deployed in each environment.
 * {@code AgentDeploymentManagement} and the administration REST API read and
 * write these records when an agent is deployed, undeployed, or deleted.
 */
public interface IDeploymentStore {

    DeploymentInfo getDeploymentInfo(String environment, String agentId, Integer agentVersion) throws IResourceStore.ResourceStoreException;

    /** Writes the record's status and clears its write token. */
    void setDeploymentInfo(String environment, String agentId, Integer agentVersion, DeploymentStatus deploymentStatus);

    /**
     * Sets the record undeployed, stamped with {@code writeToken}, only while it
     * still says deployed. See {@link IDeploymentStorage#setUndeployedIfDeployed}.
     *
     * @return whether the record was set undeployed
     */
    boolean setUndeployedIfDeployed(String environment, String agentId, Integer agentVersion, String writeToken);

    /**
     * Sets the record deployed only while it still says undeployed and carries
     * {@code writeToken}: a newer deploy or undeploy decision wins. See
     * {@link IDeploymentStorage#setDeployedIfUnchanged}.
     *
     * @return whether the record was set deployed
     */
    boolean setDeployedIfUnchanged(String environment, String agentId, Integer agentVersion, String writeToken);

    /**
     * See {@link IDeploymentStorage#clearWriteTokensOfUndeployed}. Not announced:
     * no record changes status.
     *
     * @return how many records lost their token
     */
    long clearWriteTokensOfUndeployed(String agentId);

    /**
     * Cluster mode: tells the other nodes that this node deployed an agent with
     * {@code autoDeploy=false} — a deployment that is deliberately not recorded (it
     * does not survive a restart), so without this the other nodes never learned of
     * it and answered 404 for the agent. A no-op on one node.
     */
    default void announceTransientDeployment(String environment, String agentId, Integer agentVersion) {
    }

    List<DeploymentInfo> readDeploymentInfos() throws IResourceStore.ResourceStoreException;

    List<DeploymentInfo> readDeploymentInfos(DeploymentStatus deploymentStatus) throws IResourceStore.ResourceStoreException;

    /**
     * As {@link #readDeploymentInfos(DeploymentStatus)}, read from the
     * authoritative copy (MongoDB: the primary) instead of the nearest member, for
     * a caller that lets something be deleted because a record is absent: a lagging
     * secondary that has not seen a deployment record would let a pinned version's
     * resources go. The default reads as {@link #readDeploymentInfos}.
     */
    default List<DeploymentInfo> readDeploymentInfosFromPrimary(DeploymentStatus deploymentStatus) throws IResourceStore.ResourceStoreException {
        return readDeploymentInfos(deploymentStatus);
    }

    /**
     * As {@link #readDeploymentInfos(DeploymentStatus)}, but leaving out a record
     * this release cannot read instead of failing (see
     * {@link IDeploymentStorage#readReadableDeploymentInfos}). Only for callers
     * that never read a missing record as "not deployed", or that confirm an
     * absence with the strict read before acting on it.
     */
    default List<DeploymentInfo> readReadableDeploymentInfos(DeploymentStatus deploymentStatus)
            throws IResourceStore.ResourceStoreException {
        return readDeploymentInfos(deploymentStatus);
    }

    /**
     * As {@link IDeploymentStorage#readReadableDeploymentInfos()}: every record,
     * whatever its status, leaving out (and reporting) the rows this release cannot
     * read.
     */
    default List<DeploymentInfo> readReadableDeploymentInfos() throws IResourceStore.ResourceStoreException {
        return readDeploymentInfos();
    }

    /**
     * Deletes every deployment record belonging to an Agent, across all
     * environments and versions. For when the whole Agent is gone.
     *
     * @return the number of deployment records removed
     */
    int deleteDeploymentInfos(String agentId) throws IResourceStore.ResourceStoreException;

    /**
     * Deletes the single deployment record identified by environment, Agent and
     * version — for callers that have established only that this version is gone.
     *
     * @return the number of deployment records removed (0 or 1)
     */
    int deleteDeploymentInfo(String environment, String agentId, Integer agentVersion) throws IResourceStore.ResourceStoreException;
}
