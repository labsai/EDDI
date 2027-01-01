/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import ai.labs.eddi.configs.agents.AgentConfigurationCache;
import ai.labs.eddi.engine.compat.AgentCompatibilityLint;
import ai.labs.eddi.engine.lifecycle.IConversation;
import ai.labs.eddi.engine.lifecycle.IConversation.IConversationOutputRenderer;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IPropertiesHandler;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.IExecutableWorkflow;
import ai.labs.eddi.engine.runtime.client.agents.IAgentStoreClientLibrary;
import ai.labs.eddi.engine.runtime.model.DeploymentEvent;
import ai.labs.eddi.engine.runtime.service.ServiceException;
import ai.labs.eddi.modules.llm.impl.WorkflowTraversal;
import ai.labs.eddi.engine.model.DeploymentFailure;
import ai.labs.eddi.secrets.VaultGrantGate;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

import java.util.*;
import java.util.Objects;
import java.util.concurrent.*;

/**
 * @author ginccc
 */

@ApplicationScoped
public class AgentFactory implements IAgentFactory {
    private final Map<Deployment.Environment, ConcurrentHashMap<AgentId, IAgent>> environments;
    private final IAgentStoreClientLibrary agentStoreClientLibrary;
    private final IDeploymentListener deploymentListener;

    /**
     * Deploy-time vault-grant gate, applied HERE because this is the one place
     * every deployment funnels through — {@code AgentDeploymentManagement}'s
     * scheduled poll, {@code RestAgentAdministration}'s explicit deploy (which is
     * how {@code create_sub_agent} reaches production) and
     * {@code ConversationService}'s deploy-on-demand all call this method. Gating
     * any single caller leaves the others as a way round it.
     * <p>
     * Field-injected and null-checked so the many tests that construct this factory
     * directly keep working and simply skip the gate.
     */
    @Inject
    VaultGrantGate vaultGrantGate;

    /**
     * Deploy-time compatibility lint: advisory findings about configuration that
     * behaves differently than it did in 5.x. Field-injected and null-checked for
     * the same reason as the gate above. It runs after the agent is published and
     * reported READY, so it can neither fail a deployment nor delay READY.
     */
    @Inject
    AgentCompatibilityLint compatibilityLint;

    /**
     * Dropped for the agent on every deploy and undeploy, so cached configuration
     * never outlives the agent's presence in the runtime. Field-injected and
     * null-checked for the same reason as the gate above.
     */
    @Inject
    AgentConfigurationCache agentConfigurationCache;

    private static final Logger log = Logger.getLogger(AgentFactory.class);

    private final MeterRegistry meterRegistry;

    @Inject
    public AgentFactory(IAgentStoreClientLibrary agentStoreClientLibrary, IDeploymentListener deploymentListener, MeterRegistry meterRegistry) {
        this.agentStoreClientLibrary = agentStoreClientLibrary;
        this.deploymentListener = deploymentListener;
        this.meterRegistry = meterRegistry;
        this.environments = Collections.unmodifiableMap(createEmptyEnvironments());
        // DERIVED from the environment maps, not a parallel List<AgentId>.
        //
        // The list it replaces was a second structure holding the same fact, and
        // keeping the two in step was never actually possible: deployAgent appended
        // under a synchronized block while undeployAgent removed with no lock at all,
        // the gauge read size() from the metrics thread, and - once the store load
        // moved out of the map's bin lock - a deployment finishing after a concurrent
        // undeploy could re-add an entry the undeploy had just removed. Counting the
        // maps makes the metric exactly consistent with the registry by construction,
        // and leaves no second structure to linearize against.
        //
        // READY only: an IN_PROGRESS placeholder is not a deployment yet and an
        // ERROR one never became one — matching which deploys the old list recorded.
        // One DELIBERATE semantic delta: the old list keyed on (id, version) with no
        // environment, so an agent deployed to both production and test counted
        // once; counting map entries counts it per environment, i.e. per actual
        // deployment. The new reading is the truthful one.
        Gauge.builder("eddi_agents_deployed", environments, AgentFactory::countReadyAgents)
                .description("Agents currently deployed and READY in this node's runtime registry")
                .register(meterRegistry);
        // Every reason registered at 0: a counter first created by its first failure
        // starts at 1, and rate() shows no increase for a series' first sample.
        for (String reason : DeploymentFailures.REASONS) {
            try {
                meterRegistry.counter("eddi.deployment.failed", "reason", reason);
            } catch (RuntimeException metricsMustNotBlockStartup) {
                log.debugf("Could not register the failed-deployment counter for %s: %s", reason, metricsMustNotBlockStartup.getMessage());
            }
        }
    }

    private static double countReadyAgents(Map<Deployment.Environment, ConcurrentHashMap<AgentId, IAgent>> environments) {
        return environments.values().stream()
                .flatMap(agents -> agents.values().stream())
                .filter(agent -> agent.getDeploymentStatus() == Deployment.Status.READY)
                .count();
    }

    private Map<Deployment.Environment, ConcurrentHashMap<AgentId, IAgent>> createEmptyEnvironments() {
        Map<Deployment.Environment, ConcurrentHashMap<AgentId, IAgent>> environments = new HashMap<>(Deployment.Environment.values().length);
        environments.put(Deployment.Environment.production, new ConcurrentHashMap<>());
        environments.put(Deployment.Environment.test, new ConcurrentHashMap<>());
        return environments;
    }

    @Override
    public IAgent getLatestAgent(Deployment.Environment environment, String agentId) {
        return findLatestAgent(environment, agentId, null);
    }

    @Override
    public IAgent getLatestReadyAgent(Deployment.Environment environment, String agentId) {
        return findLatestAgent(environment, agentId, Deployment.Status.READY);
    }

    @Override
    public IAgent getLatestReadyAgentOfGeneration(Deployment.Environment environment, String agentId, int compatibilityGeneration) {
        IAgent latest = null;
        for (IAgent agent : getAgentEnvironment(environment).values()) {
            if (agent != null && agentId.equals(agent.getAgentId())
                    && agent.getDeploymentStatus() == Deployment.Status.READY
                    && Objects.equals(agent.getCompatibilityGeneration(), compatibilityGeneration)
                    && (latest == null || agent.getAgentVersion() > latest.getAgentVersion())) {
                latest = agent;
            }
        }
        return latest;
    }

    private IAgent findLatestAgent(Deployment.Environment environment, String agentId, Deployment.Status requiredStatus) {
        Map<AgentId, IAgent> agents = getAgentEnvironment(environment);
        List<AgentId> agentVersions = agents.keySet().stream().filter(id -> id.getId().equals(agentId))
                .sorted(Collections.reverseOrder(Comparator.comparingInt(AgentId::getVersion))).toList();

        for (AgentId agentVersion : agentVersions) {
            IAgent agent = agents.get(agentVersion);
            if (agent != null && (requiredStatus == null || agent.getDeploymentStatus() == requiredStatus)) {
                return agent;
            }
        }

        return null;
    }

    @Override
    public List<IAgent> getAllLatestAgents(Deployment.Environment environment) {
        Map<String, IAgent> ret = new LinkedHashMap<>();

        for (AgentId agentIdObj : getAgentEnvironment(environment).keySet()) {
            String agentId = agentIdObj.getId();
            // One resolve per distinct agent id. getLatestAgent already returns the
            // highest version, so the version comparison this loop used to do after
            // calling it could never be true — both calls for one id returned the
            // same instance.
            if (ret.containsKey(agentId)) {
                continue;
            }
            IAgent latest = getLatestAgent(environment, agentId);
            if (latest != null) {
                ret.put(agentId, latest);
            }
        }

        return new LinkedList<>(ret.values());
    }

    @Override
    public IAgent getAgent(Deployment.Environment environment, final String agentId, final Integer version) {
        var agents = getAgentEnvironment(environment);
        var agentIdObj = new AgentId(agentId, version);

        // Check if the agent is already in a non-IN_PROGRESS state
        IAgent agent = agents.get(agentIdObj);
        if (agent != null) {
            if (agent.getDeploymentStatus() != Deployment.Status.IN_PROGRESS) {
                return agent;
            } else {
                return waitForDeploymentCompletion(agentIdObj, environment);
            }
        }

        return null;
    }

    /** How long one {@code getAgent} caller waits on an in-flight deployment. */
    private static final long DEPLOYMENT_WAIT_SECONDS = 60;

    private IAgent waitForDeploymentCompletion(AgentId agentIdObj, Deployment.Environment environment) {
        var deploymentFuture = deploymentListener.getRegisteredDeploymentEvent(agentIdObj.getId(), agentIdObj.getVersion());
        // The id half of this key is a path parameter the caller chose, so every log
        // call below quotes the sanitized rendering rather than the object (CWE-117).
        var safeAgentId = sanitize(agentIdObj.toString());

        try {
            if (deploymentFuture != null) {
                // A timed get(), NOT orTimeout(...).join(). orTimeout mutates the
                // future it is called on, and this future is SHARED: DeploymentListener
                // hands the same instance to every waiter and to whoever registered the
                // deployment. One impatient caller arming orTimeout here would, at its
                // own 60s deadline, complete the shared future exceptionally for every
                // other consumer — failing waiters whose deployment was still
                // legitimately in flight, and evicting the registration from the
                // listener's map (its completion hook removes on ANY completion) before
                // the real deployment event arrives. get() waits without writing.
                deploymentFuture.get(DEPLOYMENT_WAIT_SECONDS, TimeUnit.SECONDS);
            }

            // Re-fetch the agent after deployment is complete
            IAgent agent = getAgentEnvironment(environment).get(agentIdObj);
            if (agent == null) {
                log.error("Agent deployment did not complete successfully for agentId: " + safeAgentId);
                return null;
            }
            if (agent.getDeploymentStatus() == Deployment.Status.IN_PROGRESS) {
                // Still in flight. Only a caller that registered a deployment future
                // can actually be waited for; without one there was nothing to await
                // and "not ready yet" is an ordinary answer, not a failure worth an
                // ERROR on every poll.
                if (deploymentFuture == null) {
                    log.debugf("Agent %s is still deploying and no deployment future was registered — reporting not ready", safeAgentId);
                } else {
                    log.error("Agent deployment did not complete successfully for agentId: " + safeAgentId);
                }
                return null;
            }

            return agent;
        } catch (TimeoutException e) {
            // This caller's own patience ran out — the deployment itself may still
            // finish, and the shared future stays pending for everyone else.
            log.warnf("Agent %s was still deploying after %ds — reporting not ready to this caller", safeAgentId, DEPLOYMENT_WAIT_SECONDS);
            return null;
        } catch (InterruptedException e) {
            // Newly reachable through the timed get() (join() threw unchecked).
            // Restore the flag so the interrupt is not silently swallowed.
            Thread.currentThread().interrupt();
            log.warnf("Interrupted while waiting for agent %s to deploy — reporting not ready", safeAgentId);
            return null;
        } catch (Exception e) {
            log.error("Error while waiting for agent deployment: " + e.getMessage(), e);
            return null;
        }
    }

    @Override
    public void deployAgent(Deployment.Environment environment, final String agentId, final Integer version, DeploymentProcess deploymentProcess) {
        invalidateConfigurationCache(agentId);
        var finalDeploymentProcess = defaultIfNull(deploymentProcess);

        AgentId id = new AgentId(agentId, version);
        ConcurrentHashMap<AgentId, IAgent> agentEnvironment = getAgentEnvironment(environment);

        // Claim the slot with an IN_PROGRESS placeholder, then load OUTSIDE the map.
        //
        // This whole body used to run inside agentEnvironment.compute(...), which
        // holds the bin lock for the key while the mapping function runs — and the
        // function's real work is agentStoreClientLibrary.getAgent(), a store read
        // plus full workflow construction. ConcurrentHashMap documents that a
        // mapping function must be short and must not touch other mappings of the
        // same map; holding a bin lock across multi-second I/O blocks every other
        // key that hashes to that bin, and any re-entrant agent resolution during
        // construction would deadlock outright.
        //
        // putIfAbsent is the same atomic claim without the long hold. It also
        // PUBLISHES the IN_PROGRESS placeholder, which compute never did (the dummy
        // was only ever returned on the failure path) — so a concurrent getAgent()
        // can now actually observe "deployment in progress" instead of a bare null.
        var placeholder = createInProgressDummyAgent(agentId, version);
        IAgent existingAgent = agentEnvironment.putIfAbsent(id, placeholder);
        if (existingAgent != null) {
            if (existingAgent.getDeploymentStatus() == Deployment.Status.READY) {
                log.debugf("Agent is already deployed: %s (environment=%s, version=%s)", sanitize(agentId), environment, version);
                finalDeploymentProcess.completed(Deployment.Status.READY);
                return;
            }
            if (existingAgent.getDeploymentStatus() == Deployment.Status.IN_PROGRESS) {
                log.debugf("Agent deployment is already in progress: %s (environment=%s, version=%s)", sanitize(agentId), environment, version);
                return;
            }
            // ERROR — retry, but only if nobody else claimed the retry first.
            if (!agentEnvironment.replace(id, existingAgent, placeholder)) {
                log.debugf("Agent redeploy already claimed by another caller: %s (environment=%s, version=%s)", sanitize(agentId), environment,
                        version);
                return;
            }
        }

        var grantCheck = vaultGrantGate != null ? vaultGrantGate.checkForDeployment(agentId, version) : null;
        if (grantCheck != null && grantCheck.blocked()) {
            // Refused: the agent names a vault secret it is not granted. Release the
            // placeholder we just claimed so the key does not stay IN_PROGRESS, and
            // report ERROR so the caller does not record a successful deployment.
            //
            // The reason is kept on the refused entry, so the deploy response and the
            // detailed deployment status can say WHICH secret and how to grant it. It
            // used to reach the server log only, and the API answered a bare ERROR. A
            // later successful deploy replaces the entry, which clears it.
            var refused = createInProgressDummyAgent(agentId, version);
            refused.setDeploymentStatus(Deployment.Status.ERROR);
            refused.setDeploymentFailure(grantCheck.toFailure(agentId, version));
            countFailedDeployment(DeploymentFailure.VAULT_GRANT_MISSING);
            agentEnvironment.replace(id, placeholder, refused);
            finalDeploymentProcess.completed(Deployment.Status.ERROR);
            logAgentDeployment(environment.toString(), agentId, version, Deployment.Status.ERROR);
            deploymentListener.onDeploymentEvent(new DeploymentEvent(agentId, version, environment, Deployment.Status.ERROR));
            return;
        }

        logAgentDeployment(environment.toString(), agentId, version, Deployment.Status.IN_PROGRESS);
        // Set once the deployment's outcome is decided as READY: what throws after that
        // (the caller's READY callback, the compatibility lint) is not a failed
        // deployment, and the placeholder it would mark is no longer the published
        // entry.
        boolean ready = false;
        try {
            IAgent agent = agentStoreClientLibrary.getAgent(agentId, version);
            // Before it is published: once it is, conversations can start on it.
            DeploymentFailure refusal = finalDeploymentProcess.beforeReady();
            if (refusal != null) {
                countFailedDeployment(refusal.code());
                placeholder.setDeploymentFailure(refusal);
                placeholder.setDeploymentStatus(Deployment.Status.ERROR);
                finalDeploymentProcess.completed(Deployment.Status.ERROR);
                logAgentDeployment(environment.toString(), agentId, version, Deployment.Status.ERROR);
                return;
            }
            ((Agent) agent).setDeploymentStatus(Deployment.Status.READY);

            // replace(key, OUR placeholder, agent), never put(key, agent).
            //
            // The load above deliberately runs outside the map, so an undeployAgent
            // for the same id can land while it is in flight. An unconditional put
            // would then resurrect an agent a caller had just torn down - the
            // deployment silently winning a race it started before the undeploy was
            // even requested. The CAS publishes only while our own placeholder is
            // still the mapped value, so an interleaved undeploy (or a competing
            // redeploy) keeps its outcome.
            if (!agentEnvironment.replace(id, placeholder, agent)) {
                log.infof("Agent %s v%s was undeployed or re-claimed while it was loading - not publishing this deployment",
                        sanitize(agentId), version);
                // The load itself succeeded, and the undeploy is a later, deliberate
                // action that legitimately wins; report success to the caller that
                // asked for the deployment rather than inventing a failure.
                ready = true;
                finalDeploymentProcess.completed(Deployment.Status.READY);
                return;
            }

            ready = true;
            finalDeploymentProcess.completed(Deployment.Status.READY);
            logAgentDeployment(environment.toString(), agentId, version, Deployment.Status.READY);
            // After the agent is published and the caller told: the lint reads stores and
            // must never delay READY. The warnings land on the already-published agent
            // (the field is volatile).
            lintCompatibility((Agent) agent, agentId, version);
        } catch (ServiceException e) {
            log.error("Agent deployment failed for " + sanitize(agentId) + " v" + version + ": " + e.getMessage(), e);
            placeholder.setDeploymentFailure(failedDeployment(e, agentId, version));
            placeholder.setDeploymentStatus(Deployment.Status.ERROR);
            finalDeploymentProcess.completed(Deployment.Status.ERROR);
            logAgentDeployment(environment.toString(), agentId, version, Deployment.Status.ERROR);
        } catch (IllegalAccessException e) {
            // The placeholder is still published; mark it ERROR so a retry is not
            // mistaken for a deployment still in flight.
            placeholder.setDeploymentFailure(failedDeployment(e, agentId, version));
            placeholder.setDeploymentStatus(Deployment.Status.ERROR);
            finalDeploymentProcess.completed(Deployment.Status.ERROR);
            throw new RuntimeException(e);
        } catch (RuntimeException e) {
            if (ready) {
                // The agent is published READY (or lost a race it reports as READY); the
                // failure is the caller's READY callback (recording the deployment) or the
                // lint. Not a failed deployment: nothing is counted, the detached
                // placeholder is left alone, and the callback is not told ERROR after READY.
                log.error("Agent " + sanitize(agentId) + " v" + version + " is deployed, but completing its deployment failed: "
                        + sanitize(e.getMessage()), e);
                throw e;
            }
            // Without this branch an unchecked failure while building the agent left
            // the IN_PROGRESS placeholder published for good: every later deploy of
            // this version answered "already in progress" and returned, and the only
            // way out was a restart.
            log.error("Agent deployment failed for " + sanitize(agentId) + " v" + version + ": " + sanitize(e.getMessage()), e);
            placeholder.setDeploymentFailure(failedDeployment(e, agentId, version));
            placeholder.setDeploymentStatus(Deployment.Status.ERROR);
            finalDeploymentProcess.completed(Deployment.Status.ERROR);
            logAgentDeployment(environment.toString(), agentId, version, Deployment.Status.ERROR);
            throw e;
        }
    }

    /**
     * The failure to record for a deployment that ended with {@code cause}: a
     * reason code from a closed set and a fixed message (see
     * {@link DeploymentFailures}), counted in {@code eddi.deployment.failed} by
     * that code.
     */
    private DeploymentFailure failedDeployment(Throwable cause, String agentId, Integer version) {
        DeploymentFailure failure = DeploymentFailures.failureOf(cause, agentId, version);
        countFailedDeployment(failure.code());
        return failure;
    }

    private void countFailedDeployment(String code) {
        try {
            meterRegistry.counter("eddi.deployment.failed", "reason", code).increment();
        } catch (RuntimeException metricsMustNotMaskTheFailure) {
            log.debugf("Could not count a failed deployment: %s", metricsMustNotMaskTheFailure.getMessage());
        }
    }

    /**
     * The message a {@link DeploymentFailure#DEPLOYMENT_FAILED} carries. Fixed on
     * purpose: it reaches the waited deploy response, the detailed status and the
     * MCP deploy result, and a cause's own message can hold a credential, a
     * connection string or an internal path. The cause itself is in the server log,
     * which is where this message sends the reader — as the waited deploy always
     * has ("Check server logs for details").
     */
    static String failureMessage(String agentId, Integer version) {
        return String.format("Agent '%s' v%s could not be deployed. Check the server log for details.", agentId, version);
    }

    private void lintCompatibility(Agent agent, String agentId, Integer version) {
        if (compatibilityLint == null) {
            return;
        }
        try {
            List<String> warnings = compatibilityLint.lint(agentId, version);
            agent.setDeploymentWarnings(warnings);
            for (String warning : warnings) {
                log.warnf("Agent %s v%s compatibility check: %s", sanitize(agentId), version, sanitize(warning));
            }
        } catch (RuntimeException e) {
            log.debugf(e, "Compatibility lint failed for agent %s v%s", sanitize(agentId), version);
        }
    }

    private DeploymentProcess defaultIfNull(DeploymentProcess deploymentProcess) {
        return deploymentProcess == null ? status -> {
        } : deploymentProcess;
    }

    /**
     * {@inheritDoc}
     * <p>
     * A {@code null} version means every deployed version of {@code agentId}.
     * {@link AgentId} keys on (id, version), so {@code new AgentId(id, null)}
     * equals no key this map ever holds — the removal used to be a silent no-op on
     * exactly the two call sites that pass null ({@code GroupLifecycleOps}'
     * ephemeral cleanup and {@code TeardownAgentTool}), leaving the constructed
     * agent resolvable in memory after its configuration had been deleted from the
     * store, and leaving the {@code eddi_agents_deployed} gauge to grow for the
     * lifetime of the process.
     */
    @Override
    public void undeployAgent(Deployment.Environment environment, String agentId, Integer version) {
        invalidateConfigurationCache(agentId);
        Map<AgentId, IAgent> agentEnvironment = getAgentEnvironment(environment);

        if (version == null) {
            List<AgentId> allVersions = agentEnvironment.keySet().stream()
                    .filter(key -> Objects.equals(key.getId(), agentId))
                    .toList();
            allVersions.forEach(agentEnvironment::remove);
            return;
        }

        agentEnvironment.remove(new AgentId(agentId, version));
    }

    @Override
    public void invalidateAgentCaches(String agentId) {
        invalidateConfigurationCache(agentId);
    }

    private void invalidateConfigurationCache(String agentId) {
        if (agentConfigurationCache != null) {
            agentConfigurationCache.invalidate(agentId);
        }
        // The LLM task's cached workflow traversals (httpcalls, mcpcalls, RAG) of the
        // agent's versions — same lifetime rule, see WorkflowTraversal#CACHE.
        WorkflowTraversal.invalidateAgent(agentId);
    }

    @Override
    public List<IAgent> getAllDeployedAgents(Deployment.Environment environment) {
        // A snapshot: the registry is concurrently modified by deployments.
        return List.copyOf(getAgentEnvironment(environment).values());
    }

    private ConcurrentHashMap<AgentId, IAgent> getAgentEnvironment(Deployment.Environment environment) {
        return environments.get(environment);
    }

    private Agent createInProgressDummyAgent(String agentId, Integer version) {
        Agent dummyAgent = new Agent(agentId, version) {
            @Override
            public void addWorkflow(IExecutableWorkflow executableWorkflow) throws IllegalAccessException {
                throw createAgentInProgressException();
            }

            @Override
            public IConversation startConversation(String userId, Map<String, Context> context, IPropertiesHandler propertiesHandler,
                                                   IConversationOutputRenderer outputProvider)
                    throws IllegalAccessException {

                throw createAgentInProgressException();
            }

            @Override
            public IConversation continueConversation(IConversationMemory conversationMemory, IPropertiesHandler propertiesHandler,
                                                      IConversationOutputRenderer outputProvider)
                    throws IllegalAccessException {

                throw createAgentInProgressException();
            }
        };

        dummyAgent.setDeploymentStatus(Deployment.Status.IN_PROGRESS);
        return dummyAgent;
    }

    private static IllegalAccessException createAgentInProgressException() {
        return new IllegalAccessException("Agent deployment is still in progress!");
    }

    private void logAgentDeployment(String environment, String agentId, Integer agentVersion, Deployment.Status status) {
        if (status == Deployment.Status.IN_PROGRESS) {
            log.info(String.format("Deploying agent... (environment=%s, agentId=%s, version=%s)", environment, sanitize(agentId), agentVersion));
        } else {
            log.info(String.format("Agent deployed with status: %s (environment=%s, agentId=%s, version=%s)", status, environment, sanitize(agentId),
                    agentVersion));
        }
    }

    private static class AgentId {
        private final String id;
        private final Integer version;

        @Override
        public String toString() {
            return id + ":" + version;
        }

        public AgentId(String id, Integer version) {
            this.id = id;
            this.version = version;
        }

        public String getId() {
            return id;
        }

        public Integer getVersion() {
            return version;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o)
                return true;
            if (o == null || getClass() != o.getClass())
                return false;
            AgentId that = (AgentId) o;
            return Objects.equals(id, that.id) && Objects.equals(version, that.version);
        }

        @Override
        public int hashCode() {
            return Objects.hash(id, version);
        }
    }
}
