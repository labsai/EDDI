/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.agents;

import ai.labs.eddi.configs.agents.AgentSigningService.AgentSigningException;
import ai.labs.eddi.configs.agents.AgentSigningService.WithdrawnKey;
import ai.labs.eddi.configs.agents.IAgentStore.CurrentAgent;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.AgentIdentity;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.datastore.IResourceStore.IResourceId;
import ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import ai.labs.eddi.engine.cluster.TransientDeployments;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.internal.IDeploymentListener;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Deletes the private half of an agent's <em>superseded</em> signing keys from
 * the vault, once no deployed version of the agent signs with them.
 *
 * <p>
 * <strong>Why the delete is deferred.</strong> Superseding records the state at
 * once, in a new agent version. But an agent's audit entries are signed by the
 * version a conversation runs, with the newest key <em>that version</em>
 * declares, and a deployed version is a stored document that keeps declaring
 * the old key until something newer is deployed. Deleting the private half
 * straight away would repeat revocation's outage on a key nobody suspects:
 * every entry of the deployed version unsigned until the redeploy. So the key
 * stays while a deployed version signs with it (its entries then verify as
 * signed with a legacy key), and goes as soon as none does.
 * </p>
 *
 * <p>
 * <strong>When it runs.</strong> When a key is superseded (and again whenever
 * that call is repeated), on every signing-key change of the agent, and after a
 * version of the agent is deployed or undeployed through the administration
 * API: those are the moments the answer can change. There is no timer: a sweep
 * over every agent on a schedule would read every agent and the vault to find
 * what a redeploy already tells us.
 * </p>
 *
 * <p>
 * <strong>It fails safe.</strong> If the deployment records, a deployed
 * version, a cluster record or the running agents cannot be read, nothing is
 * deleted: a key kept too long can still be removed on the next run, a key
 * deleted too early cannot be brought back. Deployments are read from the
 * shared records, which every node sees, and from this node's own runtime,
 * which also knows a deployment made with {@code autoDeploy=false} (never
 * recorded).
 * </p>
 *
 * <p>
 * <strong>Against a concurrent deployment.</strong> A version that is deployed
 * between the look at the deployments and the delete would start with its key
 * gone. So the deployments are looked at again after the delete, and a key a
 * version among them signs with is stored again. Both looks include the
 * deployments requested here through the administration API that are still
 * waiting to start: a request counts from the moment it registers, which is
 * before it is queued. One that registers after the second look is a version
 * deployed after the key is gone. In between the delete and that look, for the
 * time of those reads, that version's entries can go unsigned, and the key
 * exists only in this process: if it dies there, or the vault refuses the key,
 * the key is lost.
 * </p>
 *
 * <p>
 * <strong>Against a concurrent revocation or delete.</strong> Both write the
 * agent first and delete the private half after. So a key is put back only
 * while the newest version of the agent still says it is superseded and not
 * revoked, and that is asked again once it is back: a revocation or a delete
 * written before that second question is seen by it, and one written later
 * deletes the key itself.
 * </p>
 *
 * <p>
 * <strong>In a cluster</strong> an undeploy reaches the other nodes after the
 * record says undeployed, so they can still serve that version. The shared
 * {@link TransientDeployments} records close that gap: a version with a record
 * there, the tombstone of an undeploy included, keeps its key. A tombstone
 * lives for {@code eddi.cluster.deployments.transient-ttl}, so the key is
 * deleted by the first run after that, not by the undeploy itself. The same
 * records show a {@code autoDeploy=false} deployment on another node. The bound
 * is the lifetime: a node that keeps serving for longer than that after an
 * undeploy is not seen, and its entries then go unsigned and verify as
 * {@code AGENT_SIGNATURE_MISSING}. The same holds for a version older than the
 * supersession that is deployed after the key is gone, or whose deployment on
 * another node is still loading, or has only queued, and so has not recorded
 * yet, at the second look.
 * </p>
 *
 * <p>
 * Stateless. A revoked key is not this class's business: revoking deletes the
 * private half itself, at once.
 * </p>
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class RetiredSigningKeys {

    private static final Logger LOGGER = Logger.getLogger(RetiredSigningKeys.class);

    private final IAgentStore agentStore;
    private final IDeploymentStore deploymentStore;
    private final IAgentFactory agentFactory;
    private final AgentSigningService agentSigningService;
    private final String defaultTenantId;

    /**
     * Cluster mode: what other nodes may still serve. Field-injected; null in tests
     * that build this class by hand, and disabled on a single node.
     */
    @Inject
    TransientDeployments transientDeployments;

    /**
     * The deployments requested here that are not finished, which the runtime does
     * not list before they start. Null in tests that build this class by hand.
     */
    @Inject
    IDeploymentListener deploymentListener;

    @Inject
    public RetiredSigningKeys(IAgentStore agentStore, IDeploymentStore deploymentStore, IAgentFactory agentFactory,
            AgentSigningService agentSigningService,
            @ConfigProperty(name = "eddi.tenant.default-id", defaultValue = "default") String defaultTenantId) {
        this.agentStore = agentStore;
        this.deploymentStore = deploymentStore;
        this.agentFactory = agentFactory;
        this.agentSigningService = agentSigningService;
        this.defaultTenantId = defaultTenantId;
    }

    /**
     * For an owner that builds this class by hand, where the field injection above
     * does not happen.
     */
    public void useRuntimeSources(TransientDeployments transientDeployments, IDeploymentListener deploymentListener) {
        this.transientDeployments = transientDeployments;
        this.deploymentListener = deploymentListener;
    }

    /**
     * Deletes from the vault every superseded key of {@code agentId} that no
     * deployed version signs with. Never throws: it runs after a key change or a
     * deployment that has already succeeded, and must not turn that into a failure.
     *
     * @return the key versions whose private half was asked to be deleted (0 is the
     *         legacy unversioned key); empty when the agent has no superseded key,
     *         a deployed version still signs with each of them, or something could
     *         not be read
     */
    public Set<Integer> discardUnused(String agentId) {
        try {
            IResourceId current = agentStore.getCurrentResourceId(agentId);
            if (current == null) {
                return Set.of();
            }
            // The newest version says which keys are superseded, as for revocation: older
            // versions are stored documents that still declare them as current.
            Set<Integer> superseded = supersededKeys(agentStore.read(agentId, current.getVersion()));
            if (superseded.isEmpty()) {
                return Set.of();
            }
            Set<Integer> stillSigning = keysDeployedVersionsSignWith(agentId);
            Set<Integer> discarded = new TreeSet<>();
            List<WithdrawnKey> withdrawn = new ArrayList<>();
            for (int keyVersion : superseded) {
                if (stillSigning.contains(keyVersion)) {
                    LOGGER.infof("Superseded signing key v%d of agent '%s' stays in the vault: a version that is deployed, or was"
                            + " undeployed a moment ago in a cluster, signs with it. It is deleted by a later run", keyVersion, sanitize(agentId));
                    continue;
                }
                try {
                    agentSigningService.withdrawKey(defaultTenantId, agentId, keyVersion).ifPresent(withdrawn::add);
                    discarded.add(keyVersion);
                } catch (AgentSigningException e) {
                    LOGGER.warnf("Superseded signing key v%d of agent '%s' was not deleted: %s", keyVersion, sanitize(agentId),
                            sanitize(e.getMessage()));
                }
            }
            if (!withdrawn.isEmpty()) {
                discarded.removeAll(restoreNeededAgain(agentId, withdrawn));
            }
            return discarded;
        } catch (ResourceNotFoundException e) {
            // No current version: deleted since. A permanent delete sweeps its keys.
            return Set.of();
        } catch (Exception e) {
            LOGGER.warnf("Could not tell which superseded signing keys of agent '%s' are still in use (%s): none was deleted from the"
                    + " vault. The next deployment, undeployment or key change of the agent tries again", sanitize(agentId),
                    sanitize(e.getMessage()));
            return Set.of();
        }
    }

    /**
     * Looks at the deployments again now that {@code withdrawn} is out of the
     * vault, and puts back each key a version deployed since the first look signs
     * with. A deployment requested here counts from its registration, and any
     * deployment is on this node's runtime from its first step, before it loads
     * anything, so the two looks leave none on this node unseen that registered or
     * started before the delete. When the second look cannot be taken, everything
     * is put back.
     * <p>
     * Except a key that must be gone: one revoked meanwhile, or any key of an agent
     * deleted meanwhile. Nothing would remove those later.
     *
     * @return the key versions put back, or that should have been
     */
    private Set<Integer> restoreNeededAgain(String agentId, List<WithdrawnKey> withdrawn) {
        Set<Integer> signing = null;
        try {
            signing = keysDeployedVersionsSignWith(agentId);
        } catch (Exception e) {
            LOGGER.warnf("Could not confirm that no version of agent '%s' deployed meanwhile signs with a superseded key (%s): the keys"
                    + " just deleted are stored again, unless revoked", sanitize(agentId), sanitize(e.getMessage()));
        }
        List<WithdrawnKey> needed = new ArrayList<>();
        for (WithdrawnKey key : withdrawn) {
            if (signing == null || signing.contains(key.keyVersion())) {
                needed.add(key);
            }
        }
        if (needed.isEmpty()) {
            return Set.of();
        }
        Set<Integer> mayExist = keysThatMayExist(agentId);
        Set<Integer> restored = new HashSet<>();
        for (WithdrawnKey key : needed) {
            // null, the newest version cannot be read: put back. A key lost although a
            // deployed version signs with it cannot be recovered, and that version signs
            // nothing until it is replaced. A key put back although it was revoked is
            // refused by every verifier, and revoking it again deletes it. It also takes
            // two rare events at once, the failed read and the revocation, while dropping
            // the key would take only the first. The question is asked again below.
            if (mayExist != null && !mayExist.contains(key.keyVersion())) {
                LOGGER.infof("Superseded signing key v%d of agent '%s' stays deleted: it was revoked, or the agent deleted, meanwhile",
                        key.keyVersion(), sanitize(agentId));
                continue;
            }
            restored.add(key.keyVersion());
            try {
                agentSigningService.restoreKey(key);
                LOGGER.infof("Superseded signing key v%d of agent '%s' was stored again: a version deployed while it was being deleted signs"
                        + " with it", key.keyVersion(), sanitize(agentId));
            } catch (AgentSigningException e) {
                LOGGER.errorf("Superseded signing key v%d of agent '%s' is lost although a deployed version may sign with it; deploy a version"
                        + " that declares the newer key: %s", key.keyVersion(), sanitize(agentId), sanitize(e.getMessage()));
            }
        }
        if (!restored.isEmpty()) {
            discardIfGoneMeanwhile(agentId, restored);
        }
        return restored;
    }

    /**
     * The second question of the class comment: takes back out of the vault, and
     * out of {@code restored}, each key that was revoked, or whose agent was
     * deleted, before it was put back.
     */
    private void discardIfGoneMeanwhile(String agentId, Set<Integer> restored) {
        Set<Integer> mayExist = keysThatMayExist(agentId);
        if (mayExist == null) {
            LOGGER.errorf("Signing keys %s of agent '%s' were stored again without confirming that none was revoked and that the agent"
                    + " still exists. If one was revoked meanwhile, revoke it again to delete it", restored, sanitize(agentId));
            return;
        }
        for (int keyVersion : Set.copyOf(restored)) {
            if (!mayExist.contains(keyVersion)) {
                agentSigningService.discardKey(defaultTenantId, agentId, keyVersion);
                restored.remove(keyVersion);
                LOGGER.infof("Superseded signing key v%d of agent '%s' was deleted again: it was revoked, or the agent deleted, while it"
                        + " was being stored", keyVersion, sanitize(agentId));
            }
        }
    }

    /**
     * The superseded keys the newest version of {@code agentId} still allows a
     * private half for, read from the primary: a lagging secondary would miss the
     * revocation this asks about.
     *
     * @return empty when the agent is gone; {@code null} when it cannot be read
     */
    private Set<Integer> keysThatMayExist(String agentId) {
        try {
            CurrentAgent newest = agentStore.readCurrentOnPrimary(agentId);
            if (newest == null) {
                return Set.of();
            }
            Set<Integer> keys = supersededKeys(newest.configuration());
            AgentIdentity identity = newest.configuration().getIdentity();
            // Revoking the legacy key removes it and leaves its supersession date.
            if (identity != null && (identity.revoked(0) || !declaresLegacyKey(identity))) {
                keys.remove(0);
            }
            return keys;
        } catch (Exception e) {
            LOGGER.warnf("Could not read the newest version of agent '%s' to tell whether a signing key was revoked meanwhile: %s",
                    sanitize(agentId), sanitize(e.getMessage()));
            return null;
        }
    }

    private static boolean declaresLegacyKey(AgentIdentity identity) {
        return identity.getPublicKey() != null && !identity.getPublicKey().isBlank()
                || identity.getKeys() != null && identity.getKeys().stream().anyMatch(key -> key.version() == 0);
    }

    /**
     * The key versions {@code newest} records as superseded and not revoked; 0 is
     * the legacy unversioned key.
     */
    private static Set<Integer> supersededKeys(AgentConfiguration newest) {
        Set<Integer> superseded = new TreeSet<>();
        AgentIdentity identity = newest != null ? newest.getIdentity() : null;
        if (identity == null) {
            return superseded;
        }
        if (identity.getPublicKeySupersededAtMs() != null) {
            superseded.add(0);
        }
        if (identity.getKeys() != null) {
            identity.getKeys().stream().filter(key -> key.superseded() && key.version() >= 0 && !identity.revoked(key.version()))
                    .forEach(key -> superseded.add(key.version()));
        }
        return superseded;
    }

    /**
     * The key version each deployed version of {@code agentId} signs with, for
     * those that sign at all. Anything that cannot be read is thrown, so that the
     * caller deletes nothing.
     */
    private Set<Integer> keysDeployedVersionsSignWith(String agentId) throws Exception {
        Set<Integer> deployedVersions = new HashSet<>();
        // The primary: a key is deleted because a record is absent, and a lagging
        // secondary may not have seen it yet.
        for (DeploymentInfo info : deploymentStore.readDeploymentInfosFromPrimary(DeploymentInfo.DeploymentStatus.deployed)) {
            if (agentId.equals(info.getAgentId()) && info.getAgentVersion() != null) {
                deployedVersions.add(info.getAgentVersion());
            }
        }
        for (Deployment.Environment environment : Deployment.Environment.values()) {
            for (IAgent agent : agentFactory.getAllDeployedAgents(environment)) {
                if (agentId.equals(agent.getAgentId()) && agent.getAgentVersion() != null) {
                    deployedVersions.add(agent.getAgentVersion());
                }
            }
        }
        // A request registers before it is queued, and the runtime lists it only once
        // the queued deployment starts.
        if (deploymentListener != null) {
            deployedVersions.addAll(deploymentListener.pendingVersions(agentId));
        }
        // After the records: a version they no longer call deployed has its tombstone
        // here. Throws when the answer is unknown, so that nothing is deleted.
        if (transientDeployments != null) {
            for (TransientDeployments.Entry entry : transientDeployments.listOfAgent(agentId)) {
                deployedVersions.add(entry.version());
            }
        }
        Set<Integer> keyVersions = new HashSet<>();
        for (int agentVersion : deployedVersions) {
            AgentConfiguration deployed = readRunningVersion(agentId, agentVersion);
            var security = deployed.getSecurity();
            AgentIdentity identity = deployed.getIdentity();
            if (security != null && security.isSignInterAgentMessages() && identity != null) {
                keyVersions.add(identity.signingKeyVersion());
            }
        }
        return keyVersions;
    }

    /**
     * A version that is deployed, or may be. A soft delete removes the current row
     * before the runtime is undeployed, so it is read including deleted ones. One
     * that cannot be read at all may still be serving: that is thrown, and no key
     * is deleted.
     */
    private AgentConfiguration readRunningVersion(String agentId, int agentVersion) throws Exception {
        try {
            return agentStore.read(agentId, agentVersion);
        } catch (ResourceNotFoundException notCurrent) {
            AgentConfiguration deleted;
            try {
                deleted = agentStore.readIncludingDeleted(agentId, agentVersion);
            } catch (ResourceNotFoundException gone) {
                deleted = null;
            }
            if (deleted == null) {
                throw new IllegalStateException("version " + agentVersion + " is or may be running and cannot be read");
            }
            return deleted;
        }
    }
}
