/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.deployment.mongo;

import java.util.Map;
import java.util.HashMap;
import ai.labs.eddi.engine.cluster.TransientDeployments;
import ai.labs.eddi.engine.cluster.events.IClusterEventBus;
import ai.labs.eddi.engine.cluster.events.ClusterEvent;
import ai.labs.eddi.configs.deployment.IDeploymentStorage;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.datastore.IResourceStore;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.List;

/**
 * DeploymentStore delegates to {@link IDeploymentStorage} for all persistence.
 * The underlying storage is injected via CDI (MongoDB by default, PostgreSQL
 * when configured).
 *
 * @author ginccc
 */
@ApplicationScoped
public class DeploymentStore implements IDeploymentStore {

    private final IDeploymentStorage storage;

    /**
     * Cluster mode: every change of a deployment record is announced, so the other
     * nodes deploy or undeploy within about a second instead of at their next
     * reconciliation sweep. Field-injected (null in tests); a no-op on one node.
     */
    @Inject
    IClusterEventBus clusterEvents;

    /**
     * Cluster mode: the shared record of {@code autoDeploy=false} deployments. An
     * undeploy or a deletion writes its tombstone there <em>before</em> the event
     * goes out, so a node that misses the event, or receives it out of order, still
     * converges on it. Field-injected; null in tests.
     */
    @Inject
    TransientDeployments transientDeployments;

    @Inject
    public DeploymentStore(IDeploymentStorage storage) {
        this.storage = storage;
    }

    private void announce(String environment, String agentId, Integer agentVersion, String status) {
        if (clusterEvents != null) {
            Map<String, Object> payload = new HashMap<>();
            payload.put("env", environment);
            payload.put("agentId", agentId);
            payload.put("version", agentVersion);
            payload.put("status", status);
            clusterEvents.publish(ClusterEvent.DEPLOYMENT_CHANGED, payload);
        }
    }

    @Override
    public DeploymentInfo getDeploymentInfo(String environment, String agentId, Integer agentVersion) throws IResourceStore.ResourceStoreException {
        return storage.readDeploymentInfo(environment, agentId, agentVersion);
    }

    @Override
    public void setDeploymentInfo(String environment, String agentId, Integer agentVersion, DeploymentInfo.DeploymentStatus deploymentStatus) {
        storage.setDeploymentInfo(environment, agentId, agentVersion, deploymentStatus);
        afterWrite(environment, agentId, agentVersion, deploymentStatus);
    }

    /** Announced only when the record changed: a refused write decided nothing. */
    @Override
    public boolean setUndeployedIfDeployed(String environment, String agentId, Integer agentVersion, String writeToken) {
        boolean applied = storage.setUndeployedIfDeployed(environment, agentId, agentVersion, writeToken);
        if (applied) {
            afterWrite(environment, agentId, agentVersion, DeploymentInfo.DeploymentStatus.undeployed);
        }
        return applied;
    }

    /** Announced only when the record changed: a refused write decided nothing. */
    @Override
    public boolean setDeployedIfUnchanged(String environment, String agentId, Integer agentVersion, String writeToken) {
        boolean applied = storage.setDeployedIfUnchanged(environment, agentId, agentVersion, writeToken);
        if (applied) {
            afterWrite(environment, agentId, agentVersion, DeploymentInfo.DeploymentStatus.deployed);
        }
        return applied;
    }

    /** Not announced: no record changes status. */
    @Override
    public long clearWriteTokensOfUndeployed(String agentId) {
        return storage.clearWriteTokensOfUndeployed(agentId);
    }

    private void afterWrite(String environment, String agentId, Integer agentVersion, DeploymentInfo.DeploymentStatus deploymentStatus) {
        if (deploymentStatus == DeploymentInfo.DeploymentStatus.undeployed && transientDeployments != null) {
            transientDeployments.markUndeployed(environment, agentId, agentVersion);
        }
        announce(environment, agentId, agentVersion, deploymentStatus == null ? null : deploymentStatus.toString());
    }

    /**
     * Status {@value #TRANSIENT} — the receiving nodes deploy it without a record
     * in the deployment collection. In cluster mode it is recorded in
     * {@link TransientDeployments} first, which is what a node that joins later, or
     * one that missed this event, deploys it from.
     */
    @Override
    public void announceTransientDeployment(String environment, String agentId, Integer agentVersion) {
        if (transientDeployments != null) {
            transientDeployments.markDeployed(environment, agentId, agentVersion);
        }
        announce(environment, agentId, agentVersion, TRANSIENT);
    }

    /**
     * The {@code status} of a {@code deployment.changed} event for an unrecorded
     * deploy.
     */
    public static final String TRANSIENT = "deployed-transient";

    @Override
    public List<DeploymentInfo> readDeploymentInfos() throws IResourceStore.ResourceStoreException {
        return storage.readDeploymentInfos();
    }

    @Override
    public List<DeploymentInfo> readDeploymentInfos(DeploymentInfo.DeploymentStatus deploymentStatus) throws IResourceStore.ResourceStoreException {
        return storage.readDeploymentInfos(deploymentStatus.toString());
    }

    @Override
    public List<DeploymentInfo> readDeploymentInfosFromPrimary(DeploymentInfo.DeploymentStatus deploymentStatus)
            throws IResourceStore.ResourceStoreException {
        return storage.readDeploymentInfosFromPrimary(deploymentStatus.toString());
    }

    @Override
    public List<DeploymentInfo> readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus deploymentStatus)
            throws IResourceStore.ResourceStoreException {
        return storage.readReadableDeploymentInfos(deploymentStatus.toString());
    }

    @Override
    public List<DeploymentInfo> readReadableDeploymentInfos() throws IResourceStore.ResourceStoreException {
        return storage.readReadableDeploymentInfos();
    }

    @Override
    public int deleteDeploymentInfos(String agentId) throws IResourceStore.ResourceStoreException {
        int deleted = storage.deleteDeploymentInfos(agentId);
        if (transientDeployments != null) {
            transientDeployments.markAgentUndeployed(null, agentId);
        }
        announce(null, agentId, null, "deleted");
        return deleted;
    }

    @Override
    public int deleteDeploymentInfo(String environment, String agentId, Integer agentVersion) throws IResourceStore.ResourceStoreException {
        int deleted = storage.deleteDeploymentInfo(environment, agentId, agentVersion);
        if (transientDeployments != null) {
            transientDeployments.markUndeployed(environment, agentId, agentVersion);
        }
        announce(environment, agentId, agentVersion, "deleted");
        return deleted;
    }
}
