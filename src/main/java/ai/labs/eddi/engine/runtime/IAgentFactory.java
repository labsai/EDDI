/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime;

import ai.labs.eddi.engine.model.DeploymentFailure;
import ai.labs.eddi.engine.runtime.service.ServiceException;
import ai.labs.eddi.engine.model.Deployment;

import java.util.List;

/**
 * @author ginccc
 */
public interface IAgentFactory {
    IAgent getLatestAgent(Deployment.Environment environment, String agentId) throws ServiceException;

    IAgent getLatestReadyAgent(Deployment.Environment environment, String agentId) throws ServiceException;

    /**
     * The highest {@code READY} version of {@code agentId} on this node whose
     * compatibility generation is {@code compatibilityGeneration}, or {@code null}
     * when there is none. Versions without a generation never match.
     * <p>
     * This node only, on purpose: it answers "what can this turn run on here, now",
     * without a store read. A version another node has already deployed and this
     * one has not yet swept is simply not a candidate yet.
     *
     * @since 6.5.0
     */
    IAgent getLatestReadyAgentOfGeneration(Deployment.Environment environment, String agentId, int compatibilityGeneration)
            throws ServiceException;

    List<IAgent> getAllLatestAgents(Deployment.Environment environment) throws ServiceException;

    /**
     * Every agent version registered in {@code environment} on this node, in any
     * deployment status — not only the latest version per agent id.
     * <p>
     * Exists for questions about what is actually <em>running</em>. The latest
     * version can be registered but not {@code READY} while an older one is still
     * serving, and two versions can be {@code READY} at once;
     * {@link #getAllLatestAgents} hides both.
     */
    List<IAgent> getAllDeployedAgents(Deployment.Environment environment) throws ServiceException;

    IAgent getAgent(Deployment.Environment environment, String agentId, Integer version) throws ServiceException;

    /**
     * Deploys a version on this node. Never throws for a deployment that fails: a
     * store or workflow error, or a refused vault grant, marks the version
     * {@code ERROR} and reports it to {@code deploymentProcess} — which is
     * therefore the only reliable way to learn the outcome. Callers must not treat
     * a normal return as success.
     */
    void deployAgent(Deployment.Environment environment, String agentId, Integer version, DeploymentProcess deploymentProcess);

    /**
     * Removes a deployed agent from this node's runtime registry.
     *
     * @param version
     *            the exact version to undeploy, or {@code null} for <em>every</em>
     *            deployed version of {@code agentId}. The null form is what the
     *            dynamic-agent teardown paths use: they know the agent id they
     *            created but never carry its version, and "this agent is gone" has
     *            to mean all of it. Passing null used to build an
     *            {@code AgentId(id, null)} that equalled no deployed key, so the
     *            removal silently did nothing while the caller logged success.
     */
    void undeployAgent(Deployment.Environment environment, String agentId, Integer version);

    /**
     * Drops what the runtime remembers of the agent's stored versions (the
     * configuration cache and the cached workflow traversals), deployed or not.
     * {@link #undeployAgent} does this only for deployments that were live; a
     * permanent delete with none live must still call it, or a cached version of
     * the deleted agent stays readable. The default does nothing.
     */
    default void invalidateAgentCaches(String agentId) {
    }

    interface DeploymentProcess {
        void completed(Deployment.Status status);

        /**
         * Asked once the agent is loaded and before it is put into service.
         *
         * @return why it must not go into service, or null when it may. After a refusal
         *         the deployment ends in {@code ERROR} with this failure, and nothing
         *         of it serves anybody
         */
        default DeploymentFailure beforeReady() {
            return null;
        }
    }
}
