/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import ai.labs.eddi.engine.runtime.model.DeploymentEvent;

import java.util.Set;
import java.util.concurrent.CompletableFuture;

public interface IDeploymentListener {
    CompletableFuture<Void> getRegisteredDeploymentEvent(String agentId, Integer version);

    CompletableFuture<Void> registerAgentDeployment(String agentId, Integer version);

    void onDeploymentEvent(DeploymentEvent event);

    /**
     * The versions of {@code agentId} with a deployment registered here that has
     * not reported an outcome yet, one still waiting for a thread included.
     */
    Set<Integer> pendingVersions(String agentId);
}
