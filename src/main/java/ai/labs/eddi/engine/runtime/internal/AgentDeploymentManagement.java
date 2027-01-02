/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.engine.org.OrgPropagation;
import java.util.Set;
import java.util.HashMap;
import java.util.HashSet;
import ai.labs.eddi.engine.cluster.events.IClusterEventBus;
import ai.labs.eddi.engine.cluster.events.ClusterEvent;
import ai.labs.eddi.engine.cluster.ClusterConfig;
import ai.labs.eddi.engine.cluster.TransientDeployments;
import ai.labs.eddi.engine.cluster.lease.IConversationLeaseManager;
import ai.labs.eddi.engine.cluster.lease.LeaseHandle;
import ai.labs.eddi.engine.cluster.lease.LeaseUnavailableException;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.mongo.DeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.configs.deployment.model.ReadableDeploymentInfos;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.migration.ChannelConnectorMigration;
import ai.labs.eddi.configs.properties.mongo.PropertiesMigrationService;
import ai.labs.eddi.configs.migration.IMigrationManager;
import ai.labs.eddi.configs.migration.V6QuteMigration;
import ai.labs.eddi.configs.migration.V6RenameMigration;
import ai.labs.eddi.configs.migration.WorkspaceAccessIndexMigration;
import ai.labs.eddi.configs.rules.IRuleSetStore;
import ai.labs.eddi.configs.rules.model.RuleConfiguration;
import ai.labs.eddi.configs.rules.model.RuleGroupConfiguration;
import ai.labs.eddi.configs.rules.model.RuleSetConfiguration;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.datastore.IResourceStore.IResourceId;
import ai.labs.eddi.engine.hitl.lint.ReservedActionLint;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.lifecycle.IConversation;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.ConversationActivitySummary;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentDeploymentManagement;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.runtime.internal.readiness.IAgentsReadiness;
import ai.labs.eddi.engine.runtime.service.ServiceException;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.utils.RestUtilities;
import ai.labs.eddi.modules.llm.impl.StandaloneDynamicAgents;
import io.quarkus.runtime.Startup;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static ai.labs.eddi.configs.deployment.model.DeploymentInfo.DeploymentStatus.deployed;
import static ai.labs.eddi.configs.deployment.model.DeploymentInfo.DeploymentStatus.undeployed;
import static ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import static ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;
import static java.lang.String.format;
import static java.time.temporal.ChronoUnit.DAYS;

/**
 * @author ginccc
 */

@Startup
@Priority(4000)
@ApplicationScoped
public class AgentDeploymentManagement implements IAgentDeploymentManagement {
    private final IDeploymentStore deploymentStore;
    private final IAgentFactory agentFactory;
    private final IAgentStore agentStore;
    private final IConversationMemoryStore conversationMemoryStore;
    private final IDocumentDescriptorStore documentDescriptorStore;
    private final IMigrationManager migrationManager;
    private final V6RenameMigration v6RenameMigration;
    private final V6QuteMigration v6QuteMigration;
    private final ChannelConnectorMigration channelConnectorMigration;
    private final WorkspaceAccessIndexMigration workspaceAccessIndexMigration;
    private final IAgentsReadiness agentsReadiness;
    private final IRuntime runtime;
    private final IWorkflowStore workflowStore;
    private final IRuleSetStore ruleSetStore;
    /**
     * The legacy-properties migration. Field-injected (and null in plain unit
     * tests) so the constructor keeps its shape; absent means nothing to migrate.
     */
    @Inject
    Instance<PropertiesMigrationService> propertiesMigrationInstance;
    /**
     * Tears down the standalone sub-agents of a conversation the idle sweep ended,
     * as an explicit end does. Field-injected for the same reason; absent means
     * none.
     */
    @Inject
    Instance<StandaloneDynamicAgents> standaloneDynamicAgents;
    private final int maximumLifeTimeOfIdleConversationsInDays;
    private Instant lastDeploymentCheck = null;
    private static final Logger LOGGER = Logger.getLogger(AgentDeploymentManagement.class);

    /**
     * How many open conversations the idle sweep reads per batch. Each is a handful
     * of scalar fields, so a batch is small whatever the conversations weigh.
     */
    static final int IDLE_SWEEP_BATCH_SIZE = 200;
    /**
     * The deployment rows the sweep has confirmed READY on this node, and so skips
     * apart from the periodic config check.
     *
     * <p>
     * Derived from the registry at the start of every sweep (see
     * {@link #untrackWhatIsNotServed}). Only an undeploy event from another node
     * used to remove a row: an undeploy this node made itself — REST, the daily
     * retirement, the delete cascade, sub-agent teardown — left it tracked, so when
     * the same version was deployed again from another node, this node's sweep
     * skipped it until a restart. A concurrent set, so the cluster event thread
     * that applies an undeploy never waits for a running sweep.
     * </p>
     */
    private final Set<DeploymentInfo> deploymentInfos = ConcurrentHashMap.newKeySet();
    /** Whether the "sweep parked" warning has been logged; see checkDeployments. */
    private final AtomicBoolean sweepParkedLogged = new AtomicBoolean();
    /**
     * Set when the startup path could not report ready because the rename migration
     * was still pending, and taken by the first scheduled sweep that completes once
     * it is not. Only the taker grants readiness, so however many ticks follow, it
     * happens exactly once.
     */
    private final AtomicBoolean readinessDeferred = new AtomicBoolean();
    /**
     * Set when startup parked the document-level migrations behind a pending rename
     * migration, and taken by the first sweep that sees it complete — which runs
     * them before it deploys anything or grants readiness. Without this, a
     * migration-log read that failed transiently at boot skipped them until the
     * next restart while the sweep went on to deploy agents and report ready.
     * <p>
     * Guarded by {@link #documentMigrationsLock}, and cleared only once the run has
     * finished: the startup callback and the scheduled sweep can both be in
     * {@link #checkDeployments()} at once (the scheduler's SKIP only keeps sweeps
     * from overlapping each other), and a flag cleared when the run STARTED let the
     * second caller deploy from documents the first was still migrating.
     * <p>
     * Volatile so {@link #awaitClusterDeployment} can read it without the lock: a
     * request must not wait for the migrations, only refrain from deploying while
     * they are owed.
     */
    private volatile boolean documentMigrationsDeferred;
    /**
     * Held while the deferred document migrations run, so every caller of
     * {@link #checkDeployments()} waits for them before deploying anything or
     * granting readiness. Never held across anything that re-enters this class.
     */
    private final Object documentMigrationsLock = new Object();

    /** The wait before the first retry of a deployment that failed. */
    static final Duration FIRST_RETRY_DELAY = Duration.ofSeconds(10);
    /** The longest wait between two retries of a deployment that keeps failing. */
    static final Duration MAX_RETRY_DELAY = Duration.ofMinutes(5);

    /**
     * How often the missing-config check runs for a row this node already tracks.
     * The agent store has no read cache, so checking every tracked row on every
     * sweep would cost one database read per deployed agent every few seconds.
     */
    static final Duration TRACKED_CONFIG_CHECK_INTERVAL = Duration.ofMinutes(5);

    /**
     * Deployments that failed, and when each may be tried again.
     *
     * <p>
     * A deployment used to be recorded as handled whatever its outcome:
     * {@code deployAgent} reports some failures by leaving the agent in ERROR and
     * returning normally, so the record went into {@link #deploymentInfos} and no
     * later sweep looked at it again. The agent stayed in ERROR until a restart,
     * even after its cause — a missing index, a vault secret — had been fixed under
     * the running instance. It is now recorded only once it is READY, and a failure
     * is retried with a doubling delay, capped at {@link #MAX_RETRY_DELAY}, for as
     * long as its deployment record says it should be deployed. The ERROR is logged
     * once when the deployment starts failing and once more when it recovers, not
     * on every retry.
     * </p>
     */
    private final Map<DeploymentInfo, RetryState> failingDeployments = new ConcurrentHashMap<>();

    /**
     * When the config of a locally tracked row was last checked; see
     * {@link #TRACKED_CONFIG_CHECK_INTERVAL}.
     */
    private final Map<DeploymentInfo, Instant> trackedConfigChecks = new ConcurrentHashMap<>();

    /** What is known about one failing deployment. */
    record RetryState(int failures, Instant nextAttempt) {
    }

    /** Replaced in tests, so that the backoff can be stepped through. */
    Clock clock = Clock.systemUTC();

    /**
     * True while {@link #autoDeployAgents()} runs the startup migrations.
     *
     * <p>
     * The sweep used to wait for the rename migration only. The scheduled tick that
     * followed its completion then deployed agents while the startup thread was
     * still converting their Thymeleaf templates to Qute; such an agent kept the
     * templates it had loaded, was READY, and so was never redeployed — it rendered
     * its templates as literal text until a restart. The sweep now waits for all of
     * them.
     * </p>
     */
    private final AtomicBoolean startupMigrationsRunning = new AtomicBoolean();

    /** Whether the startup path reached the point where it grants readiness. */
    private final AtomicBoolean startupCallbackRan = new AtomicBoolean();

    /**
     * Serializes {@link #checkDeployments()}. {@code SKIP} only stops one scheduled
     * tick overlapping the next; the startup path calls the sweep itself, and two
     * passes deploying the same agents at once shared an unsynchronized list and
     * could record a deployment the other pass then failed.
     */
    private final Object sweepLock = new Object();

    /**
     * Cluster mode only. Deployment changes made on other nodes arrive as events
     * (an undeploy is applied at once; a deploy runs the sweep), and the sweep
     * becomes two-way: an agent this node serves whose record is no longer
     * {@code deployed} is undeployed here too. Field-injected; null in tests.
     */
    @Inject
    ClusterConfig clusterConfig;

    @Inject
    IClusterEventBus clusterEvents;

    /**
     * Holds {@link #DOCUMENT_MIGRATIONS_LEASE} while the document migrations run;
     * see {@link #runDocumentMigrations()}. The local manager (single node) grants
     * it at once. Field-injected; null in tests built with {@code new}, which then
     * run the migrations without it.
     */
    @Inject
    IConversationLeaseManager leaseManager;

    /**
     * The cluster lease the document migrations run under. Not a {@code leader.}
     * key: a drained node hands those back at once, which would let a second node
     * start the pass while this one is still writing.
     */
    static final String DOCUMENT_MIGRATIONS_LEASE = "migration.documents";

    /**
     * How long a node waits for another node's document migrations. The holder
     * renews the lease only while it is alive, so a node that crashed mid-pass is
     * taken over after the lease TTL; this bound only matters for a live holder
     * that is still working. Readiness is DOWN for the whole wait.
     */
    Duration documentMigrationsLeaseWait = Duration.ofMinutes(15);

    /**
     * Cluster mode: the shared record of {@code autoDeploy=false} deployments,
     * which the sweep reconciles like the deployment collection and which decides
     * whether a deployment event is stale. Field-injected; null in tests.
     */
    @Inject
    TransientDeployments transientDeployments;

    /**
     * When this node last saw a {@code DEPLOYED} transient record for a key. A
     * record that vanished (expired: NATS kept nothing for longer than the TTL) is
     * re-created only for a deployment confirmed within the TTL, so a node that was
     * cut off long enough to miss the tombstone of an undeploy never brings the
     * agent back on every node.
     */
    private final Map<String, Instant> transientConfirmed = new ConcurrentHashMap<>();

    private boolean transientRecorded() {
        return clustered() && transientDeployments != null && transientDeployments.enabled();
    }

    /**
     * Locally deployed agents first seen without a {@code deployed} record — an
     * undeploy needs two consecutive sweeps, so an agent whose REST deploy has not
     * written its record yet is never taken down by the race.
     */
    private final Map<String, Instant> missingSince = new ConcurrentHashMap<>();

    /**
     * Cluster mode: transient deployments this node saw tombstoned but kept,
     * because the confirmation read could not rule out a persistent redeploy (the
     * read failed, or a row of that agent version cannot be read). The removal
     * stays pending here, so it is still applied once the store can be read again,
     * even if the tombstone has expired by then.
     */
    private final Set<String> heldTombstones = ConcurrentHashMap.newKeySet();

    private boolean clustered() {
        return clusterConfig != null && clusterConfig.isNats();
    }

    /**
     * On-demand deployments submitted and not yet finished, so a burst of requests
     * for one agent queues one deployment, not one per request — each of which
     * would invalidate the agent's config caches before finding it deployed.
     */
    private final Set<String> onDemandDeploys = ConcurrentHashMap.newKeySet();

    /**
     * Never enters the sweep. It used to run {@link #checkDeployments()} first: the
     * request queued behind any sweep in progress, deployed every agent this node
     * was missing before its own, and a burst of requests ran one full sweep each —
     * all before the {@code maxWait} clock started.
     */
    @Override
    public <T> T awaitClusterDeployment(Environment environment, String agentId, Supplier<T> resolve, Duration maxWait) {
        if (!clustered() || agentId == null) {
            return null;
        }
        long deadline = System.nanoTime() + maxWait.toNanos();
        List<Integer> recordedVersions;
        Map<Integer, Deployment.Status> local = new HashMap<>();
        try {
            recordedVersions = deploymentStore.readReadableDeploymentInfos(deployed).stream()
                    .filter(info -> info.getEnvironment() == environment && agentId.equals(info.getAgentId()) && info.getAgentVersion() != null)
                    .map(DeploymentInfo::getAgentVersion).distinct().toList();
            if (recordedVersions.isEmpty()) {
                return null;
            }
            // Not getAgent(): it blocks for up to a minute on a deployment in progress.
            for (IAgent agent : agentFactory.getAllDeployedAgents(environment)) {
                if (agentId.equals(agent.getAgentId())) {
                    local.put(agent.getAgentVersion(), agent.getDeploymentStatus());
                }
            }
        } catch (RuntimeException | ResourceStoreException | ServiceException e) {
            LOGGER.debugf("On-demand deployment check of %s failed: %s", sanitize(agentId), e.getMessage());
            return null;
        }
        // While the startup migrations run or are owed, nothing is deployed: an agent
        // built from unmigrated templates stays READY with them until a restart.
        boolean deployAllowed = !startupMigrationsRunning.get() && !documentMigrationsDeferred && !v6RenameMigration.isPending();
        boolean worthWaiting = false;
        for (Integer version : recordedVersions) {
            Deployment.Status status = local.get(version);
            if (status == Deployment.Status.ERROR) {
                // Failed here: the sweep retries it with its backoff, and no wait makes it
                // ready.
                continue;
            }
            if (status == null) {
                if (!deployAllowed) {
                    // Not here, and nothing will deploy it before the migrations are done:
                    // waiting would only cost the request the full maxWait.
                    continue;
                }
                deployOnDemand(environment, agentId, version);
            }
            worthWaiting = true;
        }
        if (!worthWaiting) {
            return null;
        }
        while (true) {
            T found = resolve.get();
            if (found != null) {
                LOGGER.debugf("Agent %s deployed on demand on this node", sanitize(agentId));
                return found;
            }
            if (System.nanoTime() >= deadline) {
                return null;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
    }

    /**
     * Deploys one version on the runtime executor. The sweep records it once it
     * sees it READY, as after a REST deploy; a failure leaves it in ERROR, which
     * the sweep retries with its backoff.
     */
    private void deployOnDemand(Environment environment, String agentId, Integer version) {
        String key = keyOf(environment, agentId, version);
        if (!onDemandDeploys.add(key)) {
            return;
        }
        try {
            // asked for by a request: the deployment runs in the requester's org (plan
            // §6.3)
            runtime.getExecutorService().submit(OrgPropagation.wrap((Runnable) () -> {
                try {
                    LOGGER.debugf("Deploying agent %s version %d in %s on demand on this node", sanitize(agentId), version, environment);
                    agentFactory.deployAgent(environment, agentId, version, null);
                } catch (Exception e) {
                    LOGGER.warnf("Could not deploy agent %s version %d on demand: %s", sanitize(agentId), version, e.getMessage());
                } finally {
                    onDemandDeploys.remove(key);
                }
            }));
        } catch (RuntimeException e) {
            onDemandDeploys.remove(key);
            LOGGER.debugf("Could not submit the on-demand deployment of %s: %s", sanitize(agentId), e.getMessage());
        }
    }

    @Inject
    public AgentDeploymentManagement(IDeploymentStore deploymentStore, IAgentFactory agentFactory, IAgentStore agentStore,
            IAgentsReadiness agentsReadiness, IConversationMemoryStore conversationMemoryStore, IDocumentDescriptorStore documentDescriptorStore,
            IMigrationManager migrationManager, V6RenameMigration v6RenameMigration, V6QuteMigration v6QuteMigration,
            ChannelConnectorMigration channelConnectorMigration, WorkspaceAccessIndexMigration workspaceAccessIndexMigration,
            IRuntime runtime, IWorkflowStore workflowStore, IRuleSetStore ruleSetStore,
            @ConfigProperty(name = "eddi.conversations.maximumLifeTimeOfIdleConversationsInDays") int maximumLifeTimeOfIdleConversationsInDays) {
        this.deploymentStore = deploymentStore;
        this.agentFactory = agentFactory;
        this.agentStore = agentStore;
        this.agentsReadiness = agentsReadiness;
        this.conversationMemoryStore = conversationMemoryStore;
        this.documentDescriptorStore = documentDescriptorStore;
        this.migrationManager = migrationManager;
        this.v6RenameMigration = v6RenameMigration;
        this.v6QuteMigration = v6QuteMigration;
        this.channelConnectorMigration = channelConnectorMigration;
        this.workspaceAccessIndexMigration = workspaceAccessIndexMigration;
        this.runtime = runtime;
        this.workflowStore = workflowStore;
        this.ruleSetStore = ruleSetStore;
        this.maximumLifeTimeOfIdleConversationsInDays = maximumLifeTimeOfIdleConversationsInDays;
    }

    /**
     * Whether the daily sweep ends conversations for being idle.
     *
     * <p>
     * A limit below one day turns it off. It used to be taken literally: the check
     * is {@code DAYS.between(lastInteraction, today) >= limit}, which every
     * conversation passes for a limit of {@code 0} or {@code -1}, so both ENDED
     * every conversation the sweep reached. {@code -1} is how the neighbouring
     * {@code deleteEndedConversationsOnceOlderThanDays} and
     * {@code eddi.usermemories.deleteOlderThanDays} say "never", and an operator
     * copying that idiom closed every open conversation five minutes after boot.
     * The same threshold as the retention sweep ({@code < 1} is off), so all three
     * settings read {@code -1} the same way.
     * </p>
     *
     * <p>
     * Only the ENDING is switched off. The sweep still deploys the latest version
     * of each agent, still retires an old version whose conversations can move to a
     * newer compatible one, and still undeploys an old version that has <em>no</em>
     * active conversation left. A version is old only when a newer version of the
     * agent is recorded deployed in the same environment: the only deployed version
     * serves every new conversation, open ones or not, and a newer version that was
     * merely saved deploys nothing. None of that ends a conversation or loses
     * anything — an old version with no active conversation serves nobody, and
     * {@code getActiveConversationCount} counts idle-but-open conversations as
     * active, so an old version keeps its deployment for exactly as long as one of
     * them is still open. Stopping those too would leave superseded versions
     * holding memory for ever, which is a different decision from "don't close
     * conversations" and would need a setting of its own.
     * </p>
     */
    boolean idleEndingEnabled() {
        return maximumLifeTimeOfIdleConversationsInDays >= 1;
    }

    void subscribeToCluster(@Observes
    @Priority(60) StartupEvent ev) {
        OrgJobs.run("startup:AgentDeploymentManagement.subscribeToCluster", () -> {
            if (!clustered() || clusterEvents == null) {
                return;
            }
            // These run on NATS threads, unbound until the event carries its org (plan
            // §8.9). A resync and a deploy event hand off to checkDeployments and
            // deployTransient, which bind as jobs. The undeploy branch and the staleness
            // check of onRemoteDeploymentChange still run inline, unbound.
            clusterEvents.subscribe(ClusterEvent.DEPLOYMENT_CHANGED, this::onRemoteDeploymentChange);
            clusterEvents.onResync(() -> runtime.getExecutorService().submit(this::checkDeployments));
        });
    }

    /**
     * Another node changed a deployment record. An undeploy (or a deleted record)
     * is applied here immediately; a deploy runs the sweep, which deploys whatever
     * the records say is missing. Idempotent: both read the database, never the
     * event.
     */
    void onRemoteDeploymentChange(ClusterEvent event) {
        String status = event.getString("status");
        String agentId = event.getString("agentId");
        if (agentId == null) {
            return;
        }
        if ("deployed".equals(status)) {
            runtime.getExecutorService().submit(this::checkDeployments);
            return;
        }
        if (DeploymentStore.TRANSIENT.equals(status)) {
            if (transientEventIsStale(event.getString("env"), agentId, event.get("version"))) {
                LOGGER.debugf("Ignoring a stale transient deployment event for %s version %s: its record says otherwise",
                        sanitize(agentId), event.get("version"));
                return;
            }
            deployTransient(event.getString("env"), agentId, event.get("version"));
            return;
        }
        Object version = event.get("version");
        String env = event.getString("env");
        for (Environment environment : Environment.values()) {
            if (env != null && !environment.toString().equals(env)) {
                continue;
            }
            try {
                for (IAgent agent : agentFactory.getAllDeployedAgents(environment)) {
                    if (agentId.equals(agent.getAgentId())
                            && (version == null || String.valueOf(version).equals(String.valueOf(agent.getAgentVersion())))) {
                        if (stillMeantToBeDeployed(environment, agent.getAgentId(), agent.getAgentVersion())) {
                            // The event is older than the record: a redeploy (recorded, or
                            // autoDeploy=false) followed the undeploy it announces, and its own
                            // event may have arrived first.
                            LOGGER.debugf("Ignoring a stale undeploy event for %s version %s: it is deployed again",
                                    sanitize(agentId), agent.getAgentVersion());
                            continue;
                        }
                        undeployLocally(environment, agent.getAgentId(), agent.getAgentVersion(), "undeployed on node " + event.originNode());
                    }
                }
            } catch (ServiceException e) {
                LOGGER.warnf("Could not apply a remote undeploy of %s: %s", agentId, e.getMessage());
            }
        }
    }

    /**
     * A transient-deploy event is stale when the shared record no longer says
     * {@code DEPLOYED} (a tombstone was written after it, or it was never written —
     * the record goes in before the event). Unknown (NATS unreachable, single node)
     * is not stale: the event is applied as before, and the sweep corrects it.
     */
    private boolean transientEventIsStale(String env, String agentId, Object version) {
        if (!transientRecorded() || env == null || version == null) {
            return false;
        }
        try {
            return transientDeployments.read(env, agentId, version).map(e -> e.state() != TransientDeployments.State.DEPLOYED)
                    .orElse(true);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Whether the authoritative records — the deployment collection and the
     * transient record — still want this version deployed, read now. An undeploy
     * event older than either is stale and dropped. A read that fails answers
     * false: the event is applied as before, and the sweep redeploys whatever the
     * records still want.
     */
    private boolean stillMeantToBeDeployed(Environment environment, String agentId, Integer agentVersion) {
        if (!clustered()) {
            return false;
        }
        try {
            DeploymentInfo record = deploymentStore.getDeploymentInfo(environment.toString(), agentId, agentVersion);
            if (record != null && record.getDeploymentStatus() == deployed) {
                return true;
            }
        } catch (RuntimeException | ResourceStoreException e) {
            return false;
        }
        if (transientRecorded()) {
            try {
                return transientDeployments.read(environment.toString(), agentId, agentVersion)
                        .map(e -> e.state() == TransientDeployments.State.DEPLOYED).orElse(false);
            } catch (RuntimeException e) {
                return false;
            }
        }
        return false;
    }

    /**
     * Another node deployed {@code agentId} with {@code autoDeploy=false}: deploy
     * it here as well, equally unrecorded, so every node serves it.
     */
    private void deployTransient(String env, String agentId, Object version) {
        if (env == null || version == null) {
            return;
        }
        try {
            Environment environment = Environment.valueOf(env);
            Integer agentVersion = Integer.valueOf(String.valueOf(version));
            noteUnrecordedDeployment(environment, agentId, agentVersion);
            // another node's deployment event, on a NATS thread: a background deploy until
            // the event carries its org (plan §8.9)
            runtime.getExecutorService().submit(() -> OrgJobs.run("job:AgentDeploymentManagement.deployTransient", () -> {
                try {
                    IAgent existing = agentFactory.getAgent(environment, agentId, agentVersion);
                    if (existing == null) {
                        agentFactory.deployAgent(environment, agentId, agentVersion, null);
                        LOGGER.infof("Deployed agent %s version %d in %s on this node (deployed on another node, not recorded)",
                                agentId, agentVersion, environment);
                    }
                } catch (Exception e) {
                    LOGGER.warnf("Could not deploy agent %s version %s locally: %s", agentId, agentVersion, e.getMessage());
                }
            }));
        } catch (IllegalArgumentException e) {
            LOGGER.debugf("Ignoring a transient deployment event with env=%s version=%s", env, version);
        }
    }

    private void undeployLocally(Environment environment, String agentId, Integer agentVersion, String why) {
        try {
            agentFactory.undeployAgent(environment, agentId, agentVersion);
            // Forget the key entirely: if an unrecorded (autoDeploy=false) redeploy of
            // the same version lands after this — its event can overtake the undeploy —
            // only a new record may make the sweep take it for one that went away.
            String key = keyOf(environment, agentId, agentVersion);
            unrecorded.remove(key);
            everRecorded.remove(key);
            missingSince.remove(key);
            heldTombstones.remove(key);
            // No sweepLock: this runs on the cluster event thread, and waiting for a
            // running sweep stalled every later event on the node behind it.
            deploymentInfos.removeIf(info -> info.getEnvironment() == environment && agentId.equals(info.getAgentId())
                    && agentVersion.equals(info.getAgentVersion()));
            LOGGER.infof("Undeployed agent %s version %d in %s on this node (%s)", agentId, agentVersion, environment, why);
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not undeploy agent %s version %d locally: %s", agentId, agentVersion, e.getMessage());
        }
    }

    /**
     * Every deployment this node has seen a record of — only those can lose one.
     */
    private final Set<String> everRecorded = ConcurrentHashMap.newKeySet();

    /**
     * Deployments made without a record (autoDeploy=false), here or announced by
     * another node. Exempt from the reconciliation even if the same version was
     * recorded once, then undeployed, before this unrecorded deploy.
     */
    private final Set<String> unrecorded = ConcurrentHashMap.newKeySet();

    private static String keyOf(Environment environment, String agentId, Object version) {
        return environment + "/" + agentId + "/" + version;
    }

    @Override
    public void noteUnrecordedDeployment(Environment environment, String agentId, Integer agentVersion) {
        if (clustered() && environment != null && agentId != null && agentVersion != null) {
            String key = keyOf(environment, agentId, agentVersion);
            unrecorded.add(key);
            // Deployed again: a removal still pending for an older tombstone is void.
            heldTombstones.remove(key);
        }
    }

    /**
     * The second direction of the sweep, cluster mode only: an agent this node
     * serves whose record is no longer {@code deployed} — undeployed or deleted on
     * another node — is undeployed here as well. Runs only on a list the store
     * actually returned (an exception means "no information", never "undeploy
     * everything"), and only after the agent was missing in consecutive sweeps at
     * least five seconds apart.
     * <p>
     * {@code meantToBeDeployed} comes from the lenient read, which leaves out a row
     * this release cannot read, so absence from it does not prove a record is gone.
     * Before the first undeploy of a sweep every record is read again, whatever its
     * status ({@link ConfirmationRead}). If that read fails (the store is down),
     * nothing is undeployed this sweep and the agents stay pending. If it skipped a
     * row it cannot read, only what that row may be about stays pending: its own
     * environment, agent and version when its stored environment is a known one,
     * that agent version in every environment when the environment is the part that
     * cannot be read. One bad row does not stop the cleanup of unrelated agents,
     * nor of the same agent version in another environment. Otherwise only an agent
     * missing from it as well is undeployed.
     */
    private void reconcileUndeployed(List<DeploymentInfo> meantToBeDeployed, ConfirmationRead confirmation) {
        Set<String> wanted = new HashSet<>();
        for (DeploymentInfo info : meantToBeDeployed) {
            wanted.add(info.getEnvironment() + "/" + info.getAgentId() + "/" + info.getAgentVersion());
        }
        everRecorded.addAll(wanted);
        unrecorded.removeAll(wanted); // a record exists now: the sweep owns it again
        Instant now = clock.instant();
        Set<String> seenMissing = new HashSet<>();
        for (Environment environment : Environment.values()) {
            List<IAgent> served;
            try {
                served = agentFactory.getAllDeployedAgents(environment);
            } catch (ServiceException e) {
                continue;
            }
            for (IAgent agent : served) {
                String key = environment + "/" + agent.getAgentId() + "/" + agent.getAgentVersion();
                if (wanted.contains(key)) {
                    continue;
                }
                if (unrecorded.contains(key) || !everRecorded.contains(key)) {
                    // Never had a record: deployed with autoDeploy=false (here or, through
                    // the cluster event, on another node). Its undeploy arrives as an event;
                    // the sweep must not take it for a record that went away.
                    continue;
                }
                seenMissing.add(key);
                Instant first = missingSince.putIfAbsent(key, now);
                if (first != null && Duration.between(first, now).toSeconds() >= 5) {
                    Confirmation confirmed = confirmation.get();
                    if (confirmed == null || confirmed.holds(environment, agent.getAgentId(), agent.getAgentVersion())) {
                        // No information, or this agent's own row cannot be read: keep
                        // missingSince and decide on a later sweep.
                        continue;
                    }
                    missingSince.remove(key);
                    if (confirmed.deployedKeys().contains(key)) {
                        // There after all: a record the lenient read left out, or one written
                        // between the two reads.
                        seenMissing.remove(key);
                        continue;
                    }
                    undeployLocally(environment, agent.getAgentId(), agent.getAgentVersion(), "its deployment record is gone");
                }
            }
        }
        missingSince.keySet().retainAll(seenMissing);
    }

    /**
     * Whether the last confirmation read failed: its WARN is logged once per
     * streak.
     */
    private final AtomicBoolean strictReadFailing = new AtomicBoolean();

    /**
     * What the confirmation read found: every {@code deployed} record as an
     * environment/agent/version key, and what the rows it could not read may be
     * about. A row whose stored environment is a known one holds removals of its
     * own environment/agent/version ({@code heldKeys}); its status is the part that
     * cannot be read, and it may be {@code deployed}. A row whose environment
     * cannot be read holds its agent version in every environment
     * ({@code heldAgentVersions}, {@code agentId/version}), since it may be about
     * any of them.
     */
    record Confirmation(Set<String> deployedKeys, Set<String> heldKeys, Set<String> heldAgentVersions) {
        boolean holds(Environment environment, String agentId, Object version) {
            return heldKeys.contains(keyOf(environment, agentId, version)) || heldAgentVersions.contains(agentId + "/" + version);
        }
    }

    /**
     * The confirmation read of one sweep: made at most once, and only when a
     * removal is due. Shared by {@link #reconcileUndeployed} and the tombstone
     * branch of {@link #reconcileTransient}.
     */
    final class ConfirmationRead {
        private boolean attempted;
        private Confirmation result;

        /** The confirmation, or {@code null} when the read failed. */
        Confirmation get() {
            if (!attempted) {
                attempted = true;
                result = readConfirmation();
            }
            return result;
        }
    }

    /**
     * Every record, whatever its status, read leniently: a status filter in the
     * query would leave out a row whose status this release cannot read, and its
     * agent would look undeployed. A row the read skips holds removals only for
     * what it may be about (see {@link Confirmation}; logged at DEBUG here, the
     * storage WARNs the row itself once). {@code null} when the read fails.
     */
    private Confirmation readConfirmation() {
        try {
            List<DeploymentInfo> all = deploymentStore.readReadableDeploymentInfos();
            Set<String> keys = new HashSet<>();
            for (DeploymentInfo info : all) {
                if (info.getDeploymentStatus() == deployed) {
                    keys.add(keyOf(info.getEnvironment(), info.getAgentId(), info.getAgentVersion()));
                }
            }
            Set<String> heldKeys = new HashSet<>();
            Set<String> heldAgentVersions = new HashSet<>();
            for (ReadableDeploymentInfos.SkippedRow row : ReadableDeploymentInfos.skippedRowsOf(all)) {
                Environment environment = exactEnvironment(row.environment());
                if (environment != null) {
                    heldKeys.add(keyOf(environment, row.agentId(), row.agentVersion()));
                } else {
                    heldAgentVersions.add(row.agentVersionKey());
                }
                LOGGER.debugf("Deployment row %s cannot be read: removals of agent %s version %d (%s) are held until it can",
                        sanitize(row.key()), sanitize(row.agentId()), row.agentVersion(),
                        environment != null ? environment : "every environment");
            }
            if (strictReadFailing.compareAndSet(true, false)) {
                LOGGER.info("Deployment records can be read again: undeploys for missing records resume");
            }
            return new Confirmation(keys, heldKeys, heldAgentVersions);
        } catch (ResourceStoreException | RuntimeException e) {
            // Retried on every sweep while an undeploy is due: WARN once per streak.
            if (strictReadFailing.compareAndSet(false, true)) {
                LOGGER.warnf("Deployment records could not be read (%s): no agent is undeployed for a missing record "
                        + "until they can be", e.getMessage());
            } else {
                LOGGER.debugf("Deployment records still not readable (%s); undeploys for missing records stay held", e.getMessage());
            }
            return null;
        }
    }

    /**
     * The environment whose name is exactly {@code name} (what the deployment
     * storage writes), else {@code null}.
     */
    private static Environment exactEnvironment(String name) {
        for (Environment candidate : Environment.values()) {
            if (candidate.name().equals(name)) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * Cluster mode: brings this node in line with the shared record of
     * {@code autoDeploy=false} deployments — deploys what it says is
     * {@code DEPLOYED} and this node lacks (a node that joined later, or missed the
     * event), takes down what it serves and the record now tombstones (a lost or
     * out-of-order undeploy event), refreshes the records of what it serves before
     * they expire, and re-creates a record that expired under a deployment it still
     * serves and saw confirmed within the TTL. An unreadable bucket changes
     * nothing: no information is never read as "undeploy". Nor does a tombstone
     * whose agent version has a persistent row the confirmation read cannot read
     * (or a persistent {@code deployed} record): {@code meantToBeDeployed} leaves
     * such a row out, and a tombstone can outlive a later persistent redeploy. Such
     * a held tombstone stays pending on this node ({@link #heldTombstones}) and is
     * applied once the confirmation clears, whether or not the tombstone itself has
     * expired by then.
     */
    private void reconcileTransient(List<DeploymentInfo> meantToBeDeployed, ConfirmationRead confirmation) {
        if (!transientRecorded()) {
            return;
        }
        transientDeployments.retryPending();
        List<TransientDeployments.Entry> entries;
        try {
            entries = transientDeployments.list();
        } catch (RuntimeException e) {
            LOGGER.debugf("Transient deployments not reconciled this sweep: %s", e.getMessage());
            return;
        }
        Set<String> recorded = new HashSet<>();
        for (DeploymentInfo info : meantToBeDeployed) {
            recorded.add(keyOf(info.getEnvironment(), info.getAgentId(), info.getAgentVersion()));
        }
        Map<String, TransientDeployments.Entry> byKey = new HashMap<>();
        Set<String> served = new HashSet<>();
        Instant now = clock.instant();
        for (TransientDeployments.Entry entry : entries) {
            Environment environment;
            try {
                environment = Environment.valueOf(entry.environment());
            } catch (IllegalArgumentException e) {
                continue;
            }
            String key = keyOf(environment, entry.agentId(), entry.version());
            byKey.put(key, entry);
            if (entry.state() != TransientDeployments.State.DEPLOYED || recorded.contains(key)) {
                continue;
            }
            transientConfirmed.put(key, now);
            IAgent local = null;
            try {
                local = agentFactory.getAgent(environment, entry.agentId(), entry.version());
            } catch (Exception e) {
                LOGGER.debugf("Could not look up agent %s locally: %s", sanitize(entry.agentId()), e.getMessage());
            }
            if (local == null) {
                deployTransient(entry.environment(), entry.agentId(), entry.version());
            } else {
                noteUnrecordedDeployment(environment, entry.agentId(), entry.version());
                transientDeployments.refreshIfOld(entry, now.toEpochMilli());
            }
        }
        boolean listedEveryEnvironment = true;
        for (Environment environment : Environment.values()) {
            List<IAgent> servedHere;
            try {
                servedHere = agentFactory.getAllDeployedAgents(environment);
            } catch (ServiceException e) {
                listedEveryEnvironment = false;
                continue;
            }
            for (IAgent agent : servedHere) {
                String key = keyOf(environment, agent.getAgentId(), agent.getAgentVersion());
                served.add(key);
                if (!unrecorded.contains(key) || recorded.contains(key)) {
                    // A persistent record owns it now: a removal pending for an old
                    // tombstone is void.
                    heldTombstones.remove(key);
                    continue;
                }
                TransientDeployments.Entry entry = byKey.get(key);
                if (entry != null && entry.state() == TransientDeployments.State.UNDEPLOYED) {
                    applyTombstone(environment, agent, key, confirmation);
                } else if (entry == null
                        && !transientDeployments.isPending(environment.toString(), agent.getAgentId(), agent.getAgentVersion())) {
                    if (heldTombstones.contains(key)) {
                        // Its tombstone expired while the removal was held: still owed,
                        // and never re-created.
                        applyTombstone(environment, agent, key, confirmation);
                        continue;
                    }
                    Instant confirmed = transientConfirmed.get(key);
                    if (confirmed == null) {
                        // Deployed here before this node ever read its record (this node's own
                        // REST deploy, whose record may still be in flight): judged next sweep.
                        transientConfirmed.put(key, now);
                    } else if (Duration.between(confirmed, now).compareTo(transientDeployments.ttl()) < 0
                            && transientDeployments.recreate(environment.toString(), agent.getAgentId(), agent.getAgentVersion())) {
                        LOGGER.infof("Re-created the expired cluster record of agent %s version %d (%s, autoDeploy=false)",
                                sanitize(agent.getAgentId()), agent.getAgentVersion(), environment);
                    }
                }
            }
        }
        if (listedEveryEnvironment) {
            // No longer served here (undeployed by an event, or by hand): nothing owed.
            heldTombstones.retainAll(served);
        }
    }

    /**
     * Applies a tombstone this node saw for a transient deployment it serves,
     * unless the persistent rows say otherwise: the confirmation read failed, or a
     * row it cannot read may be this deployment's (held: the removal stays pending
     * in {@link #heldTombstones}), or it finds a {@code deployed} record (a
     * persistent redeploy: the tombstone is void).
     */
    private void applyTombstone(Environment environment, IAgent agent, String key, ConfirmationRead confirmation) {
        Confirmation confirmed = confirmation.get();
        if (confirmed == null || confirmed.holds(environment, agent.getAgentId(), agent.getAgentVersion())) {
            heldTombstones.add(key);
            return;
        }
        if (confirmed.deployedKeys().contains(key)) {
            heldTombstones.remove(key);
            return;
        }
        transientConfirmed.remove(key);
        undeployLocally(environment, agent.getAgentId(), agent.getAgentVersion(), "its autoDeploy=false deployment was undeployed");
    }

    void onStart(@Observes StartupEvent ev) {
        OrgJobs.run("startup:AgentDeploymentManagement.onStart", () -> {
            if (!idleEndingEnabled()) {
                LOGGER.infof("Idle conversations are never ended: eddi.conversations.maximumLifeTimeOfIdleConversationsInDays=%d "
                        + "(below 1 disables it). Old agent versions with no active conversation are still undeployed.",
                        maximumLifeTimeOfIdleConversationsInDays);
            }
        });
        // the startup deployment runs later on the scheduler thread, which binds it
        // itself
        runtime.getScheduledExecutorService().schedule(() -> {
            OrgJobs.run("startup:AgentDeploymentManagement.autoDeployAgents", this::autoDeployAgents);

            return null;
        }, 1000, TimeUnit.MILLISECONDS);
    }

    @Override
    public void autoDeployAgents() {
        LOGGER.info("Starting deployment of agents...");
        startupMigrationsRunning.set(true);
        try {
            runStartupMigrationsAndDeploy();
        } finally {
            // Also when a migration threw past its own guard: a sweep parked for good
            // would never deploy anything, which is worse than deploying on configs
            // a failed migration left as they were.
            startupMigrationsRunning.set(false);
            if (!startupCallbackRan.get()) {
                // The startup path never got to grant readiness. Hand it to the first
                // sweep that completes, as for a pending rename migration, rather than
                // leave the instance DOWN while the sweep deploys and serves its agents.
                LOGGER.error("The startup deployment did not complete (logged above); readiness is granted by the first "
                        + "scheduled deployment sweep that does.");
                readinessDeferred.set(true);
            }
        }
        LOGGER.info("Finished deployment of agents.");
    }

    private void runStartupMigrationsAndDeploy() {

        // V6 rename migration must run before document-level migrations.
        // Each migration is independently guarded: a failure logs the error
        // and lets the remaining migrations + agent deployment proceed.
        // The failed migration will retry on next startup (flag not set).
        try {
            v6RenameMigration.runIfNeeded();
        } catch (Exception e) {
            LOGGER.error("V6 rename migration failed — will retry on next startup", e);
        }
        runPropertiesMigration();
        // E3: the document-level migrations read the v6 collections the rename
        // migration creates. Running them while it is still pending (it failed above,
        // or its log could not be read) let each one scan empty collections, find
        // nothing to do and record itself as COMPLETE — so it never ran again, and
        // the documents the rename later moved into place were never migrated. Park
        // them instead; they are unflagged, and the first deployment sweep that sees
        // the rename complete runs them before it deploys anything.
        if (v6RenameMigration.isPending()) {
            synchronized (documentMigrationsLock) {
                documentMigrationsDeferred = true;
            }
            LOGGER.error("Deferring the V6 Qute, channel connector and workspace access-index migrations: the V6 rename "
                    + "migration has not completed, and they would run against collections it has not populated yet. "
                    + "They run as soon as the deployment sweep sees the rename migration complete.");
        } else {
            runDocumentMigrations();
        }

        migrationManager.startMigrationIfFirstTimeRun(() -> {
            startupCallbackRan.set(true);
            startupMigrationsRunning.set(false);
            checkDeployments();
            if (v6RenameMigration.isPending()) {
                // The sweep above was parked, so nothing has been deployed yet.
                // Reporting ready now would send traffic to an instance with no agents.
                //
                // Deferred rather than abandoned. isPending() is fail-safe: a
                // migration-log read that fails answers "pending", because guessing
                // "not pending" would let the sweep read every agent config as
                // deleted and retire its deployment row. That is the right answer
                // for the sweep and the wrong one to hang readiness on for ever —
                // this used to be the only call site of setAgentsReadiness in the
                // process, so a read that failed in this one second left the
                // instance permanently not-ready while checkDeployments() deployed
                // its agents ten seconds later and served them correctly.
                LOGGER.error("Not reporting ready yet: the V6 rename migration has not completed, so no agent has "
                        + "been deployed. Its own error is logged above. The scheduled deployment sweep reports "
                        + "ready if the migration completes; if it does not, resolve it and restart.");
                readinessDeferred.set(true);
                return;
            }
            reportReady();
        });
    }

    /**
     * Moves the legacy 5.x {@code properties} documents into the user-memory store.
     * It runs here, on the scheduler thread, and not on the main thread at startup:
     * with tens of thousands of documents it blocked HTTP, and so the liveness
     * probe, for minutes. It sits before the readiness callback and before the
     * first deployment, so readiness stays DOWN while it runs, and no agent is
     * deployed (so no conversation can load properties) until it has finished.
     */
    private void runPropertiesMigration() {
        if (propertiesMigrationInstance == null || !propertiesMigrationInstance.isResolvable()) {
            return;
        }
        try {
            propertiesMigrationInstance.get().runIfNeeded();
        } catch (Exception e) {
            LOGGER.error("Legacy properties migration failed — will retry on next startup", e);
        }
    }

    /**
     * Runs the document migrations under the cluster lease
     * {@link #DOCUMENT_MIGRATIONS_LEASE}, so that replicas starting together do not
     * run them at the same time.
     * <p>
     * Each migration checks its completion flag and writes it at the end, with
     * nothing in between that another node could see. Two nodes starting together
     * both found the flag unset and both ran the pass: the in-place rewrites of the
     * Qute and access-index migrations converge on the same result, but the channel
     * connector migration <em>creates</em> a configuration per channel, under a
     * fresh id each time, and its duplicate check could not see what the other node
     * was creating at that moment, so every channel was migrated once per node.
     * <p>
     * A node that waits gets the lease once the holder is done and then finds every
     * flag set, so the pass is a no-op there. A node that cannot get the lease
     * within {@link #documentMigrationsLeaseWait}, or because NATS is unreachable
     * and the degraded policy is {@code reject}, skips the pass: whatever the other
     * node does not finish is retried on the next start, as for any failed
     * migration. Under the {@code local} degraded policy the lease comes back
     * unfenced and the pass runs, as a turn would.
     */
    private void runDocumentMigrations() {
        if (leaseManager == null) {
            runDocumentMigrationsNow();
            return;
        }
        LeaseHandle lease = acquireDocumentMigrationsLease();
        if (lease == null) {
            return;
        }
        try {
            runDocumentMigrationsNow();
        } finally {
            try {
                leaseManager.release(lease);
            } catch (RuntimeException e) {
                LOGGER.warnf("Could not release the document-migration lease (it expires on its own): %s", e.getMessage());
            }
        }
    }

    /**
     * The document-migration lease, or {@code null} when this node skips the pass.
     */
    private LeaseHandle acquireDocumentMigrationsLease() {
        CompletableFuture<LeaseHandle> pending = leaseManager.acquireKey(DOCUMENT_MIGRATIONS_LEASE, documentMigrationsLeaseWait)
                .toCompletableFuture();
        try {
            // A little longer than the lease manager's own deadline, which answers first.
            long waitMillis = documentMigrationsLeaseWait.toMillis();
            return pending.get(waitMillis + Math.min(30_000, waitMillis), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            pending.cancel(false);
            LOGGER.warn("Interrupted while waiting for the document-migration lease — skipping the document migrations; "
                    + "they are retried on the next start.");
        } catch (TimeoutException e) {
            // Completing the future here makes a grant that arrives later hand the lease
            // straight back.
            pending.cancel(false);
            LOGGER.warnf("Another node has held the document-migration lease for more than %s — skipping the document "
                    + "migrations here; whatever that node does not finish is retried on the next start.",
                    documentMigrationsLeaseWait);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof LeaseUnavailableException unavailable
                    && unavailable.reason() == LeaseUnavailableException.Reason.TIMEOUT) {
                LOGGER.warnf("Another node has held the document-migration lease for more than %s — skipping the document "
                        + "migrations here; whatever that node does not finish is retried on the next start.",
                        documentMigrationsLeaseWait);
            } else {
                LOGGER.warnf("Could not take the document-migration lease (%s) — skipping the document migrations, so "
                        + "that two nodes cannot run them at once; they are retried on the next start.",
                        cause == null ? e.getMessage() : cause.getMessage());
            }
        }
        return null;
    }

    private void runDocumentMigrationsNow() {
        try {
            v6QuteMigration.runIfNeeded();
        } catch (Exception e) {
            LOGGER.error("V6 Qute migration failed — will retry on next startup", e);
        }
        try {
            channelConnectorMigration.runIfNeeded();
        } catch (Exception e) {
            LOGGER.error("Channel connector migration failed — will retry in a few minutes", e);
        }
        try {
            // Last of the migrations: it re-derives the access index from whatever the
            // earlier ones left behind, so running it before them would index stale state.
            workspaceAccessIndexMigration.runIfNeeded();
        } catch (Exception e) {
            LOGGER.error("Workspace access-index migration failed — will retry on next startup", e);
        }
    }

    /**
     * Runs the document migrations startup parked, if it parked them — before the
     * sweep deploys agents and before readiness is granted, the same order the
     * startup path uses. A caller that arrives while another is running them blocks
     * here until they have finished, then finds nothing left to do.
     */
    private void runDeferredDocumentMigrations() {
        synchronized (documentMigrationsLock) {
            if (!documentMigrationsDeferred) {
                return;
            }
            LOGGER.info("The V6 rename migration has completed — running the deferred document-level migrations.");
            try {
                runDocumentMigrations();
            } finally {
                documentMigrationsDeferred = false;
            }
        }
    }

    /**
     * Grants readiness once, and logs the line that says so in the same place.
     *
     * <p>
     * The two used to be independent: the flag was set inside the startup lambda
     * and {@code E.D.D.I is ready!} was logged afterwards from a second
     * {@code isPending()} call, so a migration-log read that failed in the first
     * and succeeded in the second logged "ready" against an instance whose
     * readiness flag was false.
     * </p>
     */
    private void reportReady() {
        agentsReadiness.setAgentsReadiness(true);
        LOGGER.info("E.D.D.I is ready!");
    }

    // delayed, not delay: Scheduled#delayUnit defaults to MINUTES, so the numeric
    // form meant this first ran ten minutes after boot rather than ten seconds.
    // SKIP because a slow pass must not overlap the next tick and double-deploy.
    @Scheduled(every = "10s", delayed = "10s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    public void checkDeployments() {
        OrgJobs.run("job:AgentDeploymentManagement.checkDeployments", () -> {
            synchronized (sweepLock) {
                sweep();
            }
        });
    }

    @Override
    public void reconcileNow() {
        checkDeployments();
    }

    private void sweep() {
        if (startupMigrationsRunning.get()) {
            LOGGER.debug("Deployment sweep parked: the startup migrations are still running.");
            return;
        }
        // This sweep retires — deletes — the deployment row of any agent whose config
        // it cannot read, and it runs on its own schedule rather than after the
        // startup migrations. While the 6.x rename migration is outstanding the agent
        // configs are still in `bots` and `agents` does not exist, so every deployed
        // agent reads as deleted: on a real staging upgrade this deleted the
        // deployment rows of both deployed agents before the migration had started. A
        // migration that failed keeps the sweep parked deliberately — the collection
        // names are then genuinely unknown, and not deploying beats deleting the
        // record of what was deployed.
        if (v6RenameMigration.isPending()) {
            // Logged once: this runs every ten seconds, and a migration that takes minutes
            // would otherwise print the same warning over and over.
            if (sweepParkedLogged.compareAndSet(false, true)) {
                LOGGER.warn("Deployment sweep parked: the V6 rename migration has not completed, so agent configs "
                        + "cannot be read yet and every deployment would look stale. It stays parked until the "
                        + "migration completes.");
            } else {
                LOGGER.debug("Deployment sweep still parked: the V6 rename migration has not completed.");
            }
            return;
        }
        runDeferredDocumentMigrations();
        if (channelConnectorMigration.isRetryDue()) {
            // Slack or the vault did not answer: not left for the next start, since the
            // connectors concerned are not served meanwhile. The others are complete.
            runDocumentMigrations();
        }
        try {
            // The registry before the records, not after, and every undeploy path
            // (REST, the daily retirement, sub-agent teardown, the end-of-discussion
            // cleanup) flips the record BEFORE it leaves the registry. Together that
            // means a registry read that no longer finds the agent is always followed
            // by a records read that no longer wants it. Either half alone redeploys
            // an undeploy in flight: with the records read first, one landing between
            // the two reads; with the registry dropped first, one whose gap held both
            // reads — and on a single node the agent then stayed served under an
            // undeployed record until a restart.
            untrackWhatIsNotServed();
            // Readable records only: one row this release cannot read must not stop
            // every other agent from being deployed. A row left out is an agent not
            // deployed, never one removed: reconcileUndeployed confirms an absence
            // with the strict read before it undeploys anything.
            List<DeploymentInfo> readable = deploymentStore.readReadableDeploymentInfos(deployed);
            List<DeploymentInfo> meantToBeDeployed = readable.stream()
                    .filter(deploymentInfo -> deploymentInfo.getAgentId() != null && deploymentInfo.getAgentVersion() != null).toList();
            // A deployment that is no longer meant to be deployed is no longer failing.
            failingDeployments.keySet().retainAll(meantToBeDeployed);
            trackedConfigChecks.keySet().retainAll(meantToBeDeployed);
            if (clustered()) {
                ConfirmationRead confirmation = new ConfirmationRead();
                reconcileUndeployed(meantToBeDeployed, confirmation);
                reconcileTransient(meantToBeDeployed, confirmation);
            }
            Instant now = clock.instant();
            meantToBeDeployed.stream()
                    .filter(deploymentInfo -> isRetryDue(deploymentInfo, now)).forEach(deploymentInfo -> {
                        boolean trackedLocally = this.deploymentInfos.contains(deploymentInfo);
                        if (trackedLocally) {
                            Instant lastChecked = trackedConfigChecks.get(deploymentInfo);
                            if (lastChecked != null && now.isBefore(lastChecked.plus(TRACKED_CONFIG_CHECK_INTERVAL))) {
                                return;
                            }
                            trackedConfigChecks.put(deploymentInfo, now);
                        } else {
                            trackedConfigChecks.remove(deploymentInfo);
                        }
                        try {
                            // A deployment record can outlive its Agent. deployAgent reports that by
                            // logging an ERROR and returning normally, so the catch blocks below never
                            // see it and the record is retried on every startup. Catch it up front.
                            if (isAgentConfigMissing(deploymentInfo.getAgentId(), deploymentInfo.getAgentVersion())) {
                                LOGGER.warn(format("Agent config no longer exists (id=%s, version=%d) — retiring stale deployment record",
                                        deploymentInfo.getAgentId(), deploymentInfo.getAgentVersion()));
                                // Delete rather than mark undeployed: setDeploymentInfo upserts, so
                                // if the Agent went away between reading this list and getting here,
                                // marking it would resurrect the row the cascade just removed.
                                // Scoped to this one record — the check above proves only that THIS
                                // version is gone, and an agent-wide delete would take out sibling
                                // records for versions nobody looked at.
                                deploymentStore.deleteDeploymentInfo(deploymentInfo.getEnvironment().toString(), deploymentInfo.getAgentId(),
                                        deploymentInfo.getAgentVersion());
                                // A row this node already tracks is checked too: when the delete
                                // cascade could not remove the shared row, the local set would
                                // otherwise keep it out of this check forever, and the vault
                                // grant analyzer keeps scanning a row for an Agent that is gone.
                                if (trackedLocally) {
                                    undeployLocally(deploymentInfo.getEnvironment(), deploymentInfo.getAgentId(), deploymentInfo.getAgentVersion(),
                                            "its config no longer exists");
                                }
                                return;
                            }

                            if (trackedLocally) {
                                return;
                            }

                            agentFactory.deployAgent(deploymentInfo.getEnvironment(), deploymentInfo.getAgentId(), deploymentInfo.getAgentVersion(),
                                    null);

                            Deployment.Status outcome = deployedStatus(deploymentInfo);
                            if (outcome == Deployment.Status.ERROR) {
                                recordFailure(deploymentInfo, "the deployment ended in ERROR — its cause is logged above", null);
                                return;
                            }
                            if (outcome != Deployment.Status.READY) {
                                // Still in progress elsewhere (a REST deploy), or not registered:
                                // not done, and not a failure either — the next sweep looks again.
                                LOGGER.debugf("Deployment of agent %s version %d not confirmed yet (%s); checked again on the next sweep",
                                        deploymentInfo.getAgentId(), deploymentInfo.getAgentVersion(), outcome);
                                return;
                            }
                            recordSuccess(deploymentInfo);
                            this.deploymentInfos.add(deploymentInfo);

                            lintInertHitlConfig(deploymentInfo.getAgentId(), deploymentInfo.getAgentVersion());
                        } catch (Exception e) {
                            // Catch any other exception (e.g. IllegalStateException wrapping
                            // ResourceNotFoundException) so one broken Agent doesn't block all others
                            // If the root cause is a missing resource, auto-clean the stale record
                            if (!isCausedByResourceNotFound(e)) {
                                recordFailure(deploymentInfo, e.getMessage(), null);
                            } else {
                                LOGGER.warn(format("Agent config not found for id=%s version=%d — marking deployment as undeployed",
                                        deploymentInfo.getAgentId(), deploymentInfo.getAgentVersion()));
                                deploymentStore.setDeploymentInfo(deploymentInfo.getEnvironment().toString(), deploymentInfo.getAgentId(),
                                        deploymentInfo.getAgentVersion(), undeployed);
                            }
                        }
                    });
            // A deployed record the lenient read left out is an agent meant to be
            // deployed that is not: counted with the failing ones, so a sweep that
            // skipped a row is not reported as a clean one. Taken from this sweep's own
            // read, not from state the storage shares with other reads, which a
            // concurrent read could have changed since.
            List<String> inError = new ArrayList<>(failingDeployments.keySet().stream()
                    .map(info -> info.getEnvironment() + "/" + info.getAgentId() + "/" + info.getAgentVersion()).toList());
            inError.addAll(ReadableDeploymentInfos.unreadableDeployedRowsOf(readable));
            agentsReadiness.setAgentsInError(inError.stream().sorted().toList());
            // The sweep ran to completion with the migration no longer pending, so
            // the agents this instance is supposed to serve are deployed. If the
            // startup path had to defer readiness, this is where it is granted —
            // there is no other scheduled path that would, and without this the
            // instance stays not-ready for the life of the process after a single
            // transient migration-log read failure at boot.
            // Granted only after this sweep's error list is published: a health check in
            // between would otherwise see UP with the previous count (zero at boot).
            if (readinessDeferred.compareAndSet(true, false)) {
                reportReady();
            }
        } catch (ResourceStoreException e) {
            LOGGER.error(e.getLocalizedMessage(), e);
        }
    }

    /**
     * Drops every tracked row this node's registry does not hold READY, so the
     * sweep deploys it again if its record still says deployed. A registry that
     * cannot be read untracks nothing: no information is never read as "gone".
     */
    private void untrackWhatIsNotServed() {
        Set<String> ready = new HashSet<>();
        for (Environment environment : Environment.values()) {
            try {
                for (IAgent agent : agentFactory.getAllDeployedAgents(environment)) {
                    if (agent.getDeploymentStatus() == Deployment.Status.READY) {
                        ready.add(keyOf(environment, agent.getAgentId(), agent.getAgentVersion()));
                    }
                }
            } catch (ServiceException e) {
                LOGGER.debugf("Tracked deployments not checked against the registry this sweep: %s", e.getMessage());
                return;
            }
        }
        deploymentInfos.removeIf(info -> !ready.contains(keyOf(info.getEnvironment(), info.getAgentId(), info.getAgentVersion())));
    }

    private boolean isRetryDue(DeploymentInfo deploymentInfo, Instant now) {
        RetryState state = failingDeployments.get(deploymentInfo);
        return state == null || !now.isBefore(state.nextAttempt());
    }

    /**
     * The status the registry reports after {@code deployAgent} returned, or
     * {@code null} when it has none. {@code deployAgent} reports a workflow that
     * cannot be built by leaving the agent in ERROR and returning normally, and it
     * returns at once when another caller holds the deployment IN_PROGRESS — so
     * only READY means this deployment is done.
     */
    private Deployment.Status deployedStatus(DeploymentInfo deploymentInfo) {
        try {
            var agent = agentFactory.getAgent(deploymentInfo.getEnvironment(), deploymentInfo.getAgentId(), deploymentInfo.getAgentVersion());
            return agent == null ? null : agent.getDeploymentStatus();
        } catch (Exception e) {
            return null;
        }
    }

    private void recordFailure(DeploymentInfo deploymentInfo, String cause, Throwable error) {
        RetryState previous = failingDeployments.get(deploymentInfo);
        int failures = previous == null ? 1 : previous.failures() + 1;
        Duration delay = retryDelay(failures);
        failingDeployments.put(deploymentInfo, new RetryState(failures, clock.instant().plus(delay)));
        String message = format("Agent %s version %d (%s) failed to deploy: %s. Retrying with a growing delay (next in %ds, at most "
                + "every %d min) while its deployment record says it is deployed.", deploymentInfo.getAgentId(),
                deploymentInfo.getAgentVersion(), deploymentInfo.getEnvironment(), cause, delay.toSeconds(), MAX_RETRY_DELAY.toMinutes());
        if (previous == null) {
            // Once per state change: the retries below would otherwise repeat this
            // every few seconds for as long as the agent stays broken.
            LOGGER.error(message, error);
        } else {
            LOGGER.debugf("%s (failure %d)", message, failures);
        }
    }

    private void recordSuccess(DeploymentInfo deploymentInfo) {
        RetryState previous = failingDeployments.remove(deploymentInfo);
        if (previous != null) {
            LOGGER.infof("Agent %s version %d (%s) deployed after %d failed attempt(s)", deploymentInfo.getAgentId(),
                    deploymentInfo.getAgentVersion(), deploymentInfo.getEnvironment(), previous.failures());
        }
    }

    /**
     * {@link #FIRST_RETRY_DELAY}, doubled per further failure, capped at
     * {@link #MAX_RETRY_DELAY}.
     */
    static Duration retryDelay(int failures) {
        Duration delay = FIRST_RETRY_DELAY;
        for (int i = 1; i < failures && delay.compareTo(MAX_RETRY_DELAY) < 0; i++) {
            delay = delay.multipliedBy(2);
        }
        return delay.compareTo(MAX_RETRY_DELAY) > 0 ? MAX_RETRY_DELAY : delay;
    }

    /**
     * True only when the Agent config is provably gone. A store failure is not
     * proof of absence, so anything other than a not-found answer leaves the
     * deployment record untouched.
     */
    private boolean isAgentConfigMissing(String agentId, Integer agentVersion) {
        try {
            agentStore.read(agentId, agentVersion);
            return false;
        } catch (ResourceNotFoundException e) {
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isCausedByResourceNotFound(Throwable t) {
        while (t != null) {
            if (t instanceof ResourceNotFoundException)
                return true;
            t = t.getCause();
        }
        return false;
    }

    /**
     * Non-fatal deploy-time lint (Task 15): WARNs when a deployed agent's
     * hitlConfig can never actually trigger a pause — i.e. no rule in any ruleset
     * reachable from this agent's workflows emits {@code PAUSE_CONVERSATION}, and
     * {@code hitlConfig.toolApprovals} has no {@code requireApproval} patterns
     * either. Never blocks or fails the deployment; a lookup failure while
     * resolving rulesets is swallowed (logged) so a broken workflow/ruleset
     * reference can't turn an informational lint into a deployment failure.
     */
    private void lintInertHitlConfig(String agentId, Integer agentVersion) {
        try {
            AgentConfiguration agentConfiguration = agentStore.read(agentId, agentVersion);
            AgentConfiguration.HitlConfig hitlConfig = agentConfiguration.getHitlConfig();
            if (hitlConfig == null) {
                return;
            }

            boolean anyRulesetEmitsPause = anyRulesetEmitsPauseConversation(agentConfiguration);
            ReservedActionLint.checkInertHitlConfig(agentId, hitlConfig, anyRulesetEmitsPause)
                    .ifPresent(LOGGER::warn);
        } catch (Exception e) {
            // Non-fatal: this is an informational lint, not a deployment gate.
            LOGGER.warn(format("Skipping inert-hitlConfig lint for Agent (id=%s, version=%d) — could not resolve "
                    + "workflows/rulesets: %s", agentId, agentVersion, e.getMessage()));
        }
    }

    private boolean anyRulesetEmitsPauseConversation(AgentConfiguration agentConfiguration) {
        for (URI workflowUri : agentConfiguration.getWorkflows()) {
            IResourceId workflowId = RestUtilities.extractResourceId(workflowUri);
            if (workflowId == null) {
                continue;
            }

            WorkflowConfiguration workflowConfiguration;
            try {
                workflowConfiguration = workflowStore.read(workflowId.getId(), workflowId.getVersion());
            } catch (Exception e) {
                continue;
            }
            if (workflowConfiguration == null || workflowConfiguration.getWorkflowSteps() == null) {
                continue;
            }

            for (WorkflowConfiguration.WorkflowStep step : workflowConfiguration.getWorkflowSteps()) {
                if (step.getType() == null || !step.getType().toString().contains("ai.labs.behavior")) {
                    continue;
                }

                Object uriObj = step.getConfig() != null ? step.getConfig().get("uri") : null;
                if (uriObj == null) {
                    continue;
                }

                IResourceId ruleSetId = RestUtilities.extractResourceId(URI.create(uriObj.toString()));
                if (ruleSetId == null) {
                    continue;
                }

                RuleSetConfiguration ruleSetConfiguration;
                try {
                    ruleSetConfiguration = ruleSetStore.read(ruleSetId.getId(), ruleSetId.getVersion());
                } catch (Exception e) {
                    continue;
                }

                if (ruleSetEmitsPauseConversation(ruleSetConfiguration)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean ruleSetEmitsPauseConversation(RuleSetConfiguration ruleSetConfiguration) {
        if (ruleSetConfiguration == null || ruleSetConfiguration.getBehaviorGroups() == null) {
            return false;
        }
        for (RuleGroupConfiguration group : ruleSetConfiguration.getBehaviorGroups()) {
            if (group == null || group.getRules() == null) {
                continue;
            }
            for (RuleConfiguration rule : group.getRules()) {
                if (rule != null && rule.getActions() != null && rule.getActions().contains(IConversation.PAUSE_CONVERSATION)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * The agents with a deployment row that cannot be read and may be
     * {@code deployed}: its status is {@code deployed} or one this release does not
     * know. Read from every row, whatever its status: the daily job's own
     * {@code deployed} read filters in the query, so it never meets a row whose
     * status is unknown. A row with a known other status (only its environment
     * cannot be read) is not a deployed successor and holds nothing. {@code null}
     * when the read fails: then no agent's conversations are ended through the
     * fallback this run.
     */
    private Set<String> agentsWithUnreadableRows() {
        try {
            Set<String> agents = new HashSet<>();
            for (ReadableDeploymentInfos.SkippedRow row : ReadableDeploymentInfos.skippedRowsOf(deploymentStore.readReadableDeploymentInfos())) {
                if (row.mayBeDeployed()) {
                    agents.add(row.agentId());
                }
            }
            return agents;
        } catch (ResourceStoreException | RuntimeException e) {
            LOGGER.warnf("Deployment records could not all be read (%s): no conversation of an old agent version is ended "
                    + "through the fallback this run", e.getMessage());
            return null;
        }
    }

    // delayed, not delay: the numeric form is MINUTES, so 300 meant five hours
    // after
    // boot. A pod restarted more often than that never ran this at all, leaving
    // superseded agent versions deployed and idle conversations never ended.
    @Scheduled(every = "24h", delayed = "5m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    public void manageAgentDeployments() {
        OrgJobs.run("job:AgentDeploymentManagement.manageAgentDeployments", this::manageAgentDeploymentsBound);
    }

    private void manageAgentDeploymentsBound() {
        try {
            var oneHourAgo = Instant.now().minus(1, ChronoUnit.HOURS);
            if (lastDeploymentCheck == null || lastDeploymentCheck.isBefore(oneHourAgo)) {
                lastDeploymentCheck = Instant.now();
                List<DeploymentInfo> readable = deploymentStore.readReadableDeploymentInfos(deployed);
                // An agent with a row that cannot be read may have its compatible successor
                // in that row: its old versions are not pushed into the fallback that ends
                // their conversations this run.
                Set<String> agentsWithSkippedRows = agentsWithUnreadableRows();
                // From the readable rows: an unreadable newer row then leaves the version it
                // would have superseded deployed, which errs on the side of serving.
                Map<String, Integer> newestDeployed = newestDeployedVersions(readable);
                var postUndeloymentAttempts = readable.stream()
                        .filter(deploymentInfo -> deploymentInfo.getAgentId() != null && deploymentInfo.getAgentVersion() != null)
                        .map(deploymentInfo -> {
                            var environmentName = deploymentInfo.getEnvironment().toString();
                            var environment = Environment.valueOf(environmentName);
                            var agentId = deploymentInfo.getAgentId();
                            var agentVersion = deploymentInfo.getAgentVersion();
                            try {
                                IResourceId latestAgent;
                                try {
                                    latestAgent = agentStore.getCurrentResourceId(agentId);
                                } catch (ResourceNotFoundException e) {
                                    // there is no latest Agent version found, so this Agent was very likely
                                    // deleted,
                                    // therefore we will treat it like an older Agent version and try to undeploy
                                    // if no longer in use
                                    latestAgent = null;
                                }

                                // A version is old only when a newer one is DEPLOYED in this
                                // environment (or the agent was deleted). A newer version that
                                // was merely saved deploys nothing, and retiring the version
                                // that is deployed took the agent offline with nothing in its
                                // place, under an "undeployed" record a restart keeps.
                                Integer newestHere = newestDeployed.get(environmentName + "/" + agentId);
                                boolean newestDeployedHere = newestHere == null || newestHere <= agentVersion;
                                if (latestAgent != null && (latestAgent.getVersion() <= agentVersion || newestDeployedHere)) {
                                    // we attempt to deploy a Agent if it is the latest
                                    agentFactory.deployAgent(environment, agentId, agentVersion, null);
                                } else {
                                    manageDeploymentOfOldAgent(environment, agentId, agentVersion);

                                    return (UndeploymentExecutor) () -> {
                                        try {
                                            // Evaluated here, after every current version has been
                                            // deployed above, so a newer compatible version is ready.
                                            if (retireIfConversationsCanMove(environment, agentId, agentVersion)) {
                                                return;
                                            }
                                            if (agentsWithSkippedRows == null || agentsWithSkippedRows.contains(agentId)) {
                                                LOGGER.infof("Not ending the conversations of agent %s version %d: a deployment row of this "
                                                        + "agent cannot be read, and it may be the newer version they belong on",
                                                        sanitize(agentId), agentVersion);
                                                return;
                                            }
                                            // attempt to undeploy Agent if this Agent version is no longer in use
                                            endOldConversationsWithOldAgents(agentId, agentVersion);

                                            manageDeploymentOfOldAgent(environment, agentId, agentVersion);
                                        } catch (ResourceStoreException | ResourceNotFoundException | ServiceException | IllegalAccessException e) {
                                            LOGGER.error(e.getLocalizedMessage(), e);
                                        }
                                    };
                                }
                            } catch (ServiceException | IllegalAccessException | IllegalArgumentException e) {
                                var message = "Error while deployment management of Agent " + "(environment=%s, agentId=%s, version=%s)!\n";

                                LOGGER.error(format(message, environment, agentId, agentVersion));
                                LOGGER.error(e.getLocalizedMessage(), e);
                            }

                            return (UndeploymentExecutor) () -> {
                            };
                        }).toList();

                // run all undeploy attempts of old agents after all current agents have been
                // deployed and see
                // if we can undeploy Agent version if we end old conversations
                // The conversations this pass ends have their sub-agents torn down once
                // every end is written, through one origin index read after them all:
                // reading every deployed agent once per ended conversation grows with
                // conversations times agents, and an index read before an end could
                // miss a sub-agent deployed between the two.
                endedInPass = new ArrayList<>();
                try {
                    postUndeloymentAttempts.forEach(UndeploymentExecutor::attemptUndeploy);
                } finally {
                    List<String> ended = endedInPass;
                    endedInPass = null;
                    tearDownSubAgentsOfEnded(ended);
                }
            }
        } catch (ResourceStoreException e) {
            LOGGER.error(e.getLocalizedMessage(), e);
        }
    }

    /**
     * The newest version recorded {@code deployed} per environment and agent, keyed
     * {@code environment/agentId}.
     */
    static Map<String, Integer> newestDeployedVersions(List<DeploymentInfo> deployedInfos) {
        Map<String, Integer> newest = new HashMap<>();
        for (DeploymentInfo info : deployedInfos) {
            if (info != null && info.getEnvironment() != null && info.getAgentId() != null && info.getAgentVersion() != null) {
                newest.merge(info.getEnvironment() + "/" + info.getAgentId(), info.getAgentVersion(), Math::max);
            }
        }
        return newest;
    }

    /**
     * Retires an old version at once when its conversations have somewhere to go: a
     * newer version of the same compatibility generation that is ready on this
     * node.
     * <p>
     * Without this the sweep treated such a version like any other old one — it
     * ENDED its idle conversations and kept it deployed while any were left. Those
     * conversations can simply continue on the newer version whenever they return,
     * so ending them destroys exactly what version following exists to keep, and
     * keeping the old version deployed for them serves no one. A version without a
     * generation, or with no newer compatible version ready, takes the old path.
     *
     * @return {@code true} when the version was undeployed here
     */
    boolean retireIfConversationsCanMove(Environment environment, String agentId, Integer agentVersion)
            throws ServiceException, IllegalAccessException {
        Integer generation;
        try {
            var configuration = agentStore.read(agentId, agentVersion);
            generation = configuration != null ? configuration.getCompatibilityGeneration() : null;
        } catch (ResourceNotFoundException | ResourceStoreException | RuntimeException e) {
            return false;
        }
        if (generation == null) {
            return false;
        }
        IAgent successor = agentFactory.getLatestReadyAgentOfGeneration(environment, agentId, generation);
        if (successor == null || successor.getAgentVersion() <= agentVersion) {
            return false;
        }
        undeployRecordFirst(environment, agentId, agentVersion);
        LOGGER.info(format("Retired Agent (id: %s, version: %d): its conversations continue on compatible version %d", sanitize(agentId),
                agentVersion, successor.getAgentVersion()));
        return true;
    }

    /**
     * Retires a version whose record says deployed: the record first, the registry
     * second. The daily retirement does not hold the sweep's lock, and the sweep
     * deploys what is recorded deployed and not served — with the registry dropped
     * first, a sweep that read both between the drop and the record write deployed
     * the version again, and on a single node it then stayed served under an
     * undeployed record. A registry removal that fails puts the record back, so the
     * two never disagree that way.
     */
    private void undeployRecordFirst(Environment environment, String agentId, Integer agentVersion) {
        deploymentStore.setDeploymentInfo(environment.toString(), agentId, agentVersion, undeployed);
        try {
            agentFactory.undeployAgent(environment, agentId, agentVersion);
        } catch (RuntimeException e) {
            try {
                deploymentStore.setDeploymentInfo(environment.toString(), agentId, agentVersion, deployed);
            } catch (RuntimeException restoreFailure) {
                LOGGER.errorf("Agent %s version %d is still deployed in %s, but its deployment record now says undeployed: %s",
                        sanitize(agentId), agentVersion, environment, restoreFailure.getMessage());
            }
            throw e;
        }
    }

    private void manageDeploymentOfOldAgent(Environment environment, String agentId, Integer agentVersion)
            throws ServiceException, IllegalAccessException {

        var conversationCount = conversationMemoryStore.getActiveConversationCount(agentId, agentVersion);
        if (conversationCount == 0) {
            // this old Agent version has no more active conversations connected to it,
            // so we undeploy it
            undeployRecordFirst(environment, agentId, agentVersion);
            LOGGER.info(format("Successfully undeployed Agent (id: %s, version: %d)", agentId, agentVersion));
        } else {
            // not the latest agent, but still has active conversations connected to it,
            // therefore we deploy it as well to make sure we don't interrupt UX
            agentFactory.deployAgent(environment, agentId, agentVersion, null);
        }
    }

    private void endOldConversationsWithOldAgents(String agentId, Integer agentVersion) throws ResourceStoreException, ResourceNotFoundException {
        if (!idleEndingEnabled()) {
            // Disabled (see idleEndingEnabled): no conversation is loaded, let alone
            // ended. The caller's undeploy check still runs, and keeps this version
            // deployed while it has any conversation open.
            return;
        }

        int sparedPausedConversations = 0;
        String afterConversationId = null;
        while (true) {
            // A projected batch — id, state, agent, version, last-interaction — never the
            // conversation itself. This used to load every open conversation in full
            // (loadActiveConversationMemorySnapshot): a production 5.x deployment with
            // tens of thousands of open conversations of several hundred KB each ran out
            // of heap shortly after boot, before it had ended anything.
            var batch = conversationMemoryStore.loadOpenConversationActivity(agentId, agentVersion, afterConversationId, IDLE_SWEEP_BATCH_SIZE);
            if (batch.isEmpty()) {
                break;
            }
            afterConversationId = batch.getLast().conversationId();
            sparedPausedConversations += endIdleConversationsOf(batch, agentId, agentVersion);
        }

        if (sparedPausedConversations > 0) {
            LOGGER.info(format(
                    "Spared %d paused (AWAITING_HUMAN) conversation(s) of Agent (id: %s, version: %d) from the idle sweep — "
                            + "their pending approvals are preserved",
                    sparedPausedConversations, agentId, agentVersion));
        }
    }

    /**
     * Ends the idle conversations of one batch; returns how many paused ones it
     * spared.
     */
    private int endIdleConversationsOf(List<ConversationActivitySummary> batch, String agentId, Integer agentVersion) {
        int sparedPausedConversations = 0;
        for (var conversation : batch) {
            // A paused (AWAITING_HUMAN) conversation is a live pending approval:
            // ending it here with a raw setConversationState(ENDED) would leave its
            // armed timeout schedule and HITL bookmark behind, skip the EU AI Act
            // oversight audit, and destroy the pause that getActiveConversationCount
            // deliberately excludes so it survives undeploy. Skip it — reaping
            // paused conversations needs an explicit, audited HITL-aware policy
            // (see the HITL pending-approval retention sweep).
            if (conversation.conversationState() == ConversationState.AWAITING_HUMAN) {
                sparedPausedConversations++;
                continue;
            }

            // Age comes from the CONVERSATION's own newest step timestamp.
            //
            // It used to come from the AGENT document's lastModifiedOn, which is not a
            // property of the conversation at all: every conversation on a given agent
            // version shared one age, so a conversation the user was talking in an hour
            // ago counted as idle whenever its agent config happened to be old. That
            // mis-signal was masked by the arithmetic bug in isOlderThanDays below —
            // fixing the arithmetic alone would have started ENDing live conversations,
            // which is why both are corrected together.
            var lastInteraction = conversation.lastInteraction();
            if (lastInteraction == null) {
                // No step ever carried a timestamp. Fall back to the agent descriptor,
                // and skip entirely when even that is unavailable: "cannot prove it is
                // idle" must never end a conversation.
                //
                // Read LAZILY, and never fatally. This lookup used to run
                // unconditionally at the top of the loop, but readDescriptor THROWS for
                // a deleted agent — and manageAgentDeployments deliberately routes
                // deleted agents down this very path (getCurrentResourceId throwing is
                // how it decides the agent is gone). One deleted agent therefore
                // aborted the whole sweep, including conversations that carry a
                // perfectly good timestamp of their own and never needed the descriptor.
                Instant descriptorLastModified = descriptorLastModifiedOf(agentId, agentVersion);
                if (descriptorLastModified == null) {
                    continue;
                }
                lastInteraction = descriptorLastModified;
            }
            // ONE calendar date drives both the decision and the message, and ONE
            // reference "today" drives both this check and the age it reports. The
            // sweep expires by LocalDate, so reporting elapsed 24-hour periods could
            // end a conversation on its 30th calendar day while the log said 29 — and
            // evaluating LocalDate.now() twice could disagree across midnight.
            var lastInteractionDate = lastInteraction.atZone(ZoneId.systemDefault()).toLocalDate();
            var today = LocalDate.now();

            var isOlderThanMaximumAmountOfDays = isOlderThanDays(lastInteractionDate, maximumLifeTimeOfIdleConversationsInDays, today);

            if (isOlderThanMaximumAmountOfDays) {
                String conversationId = conversation.conversationId();
                // Re-read immediately before the write. The batch was read at the top of
                // the pass, so without this the window in which a user can send a turn
                // spans the whole scan.
                //
                // The state CAS alone is not enough: a turn that starts AND completes
                // inside the window returns the state to the value we observed, so the
                // CAS succeeds against a conversation that is demonstrably active. The
                // age is the ABA-resistant part — a completed turn moves the newest
                // step timestamp, so re-checking it here catches exactly that case.
                //
                // What remains is a turn completing entirely between this re-read and
                // the CAS below. Closing that needs a revision-conditional update in
                // IConversationMemoryStore (and in both backends) rather than a
                // state-only CAS; that is a store-contract change, deliberately not
                // bundled here.
                if (!stillIdle(conversationId, maximumLifeTimeOfIdleConversationsInDays, today)) {
                    LOGGER.info(format("Skipped ending conversation (id: %s): it became active while the sweep was running",
                            conversationId));
                    continue;
                }
                // Conditional on the state the batch was read with, NOT an unconditional
                // write: between that read and this write the conversation can pause at
                // an HITL gate, and an unconditional ENDED would destroy the approval.
                ConversationState observedState = conversation.conversationState();
                if (observedState == null || !compareAndSetStateToEnded(conversationId, observedState)) {
                    LOGGER.info(format("Skipped ending conversation (id: %s): its state changed from %s since the sweep read it",
                            conversationId, observedState));
                    continue;
                }
                recordIdleEndReason(conversationId);
                tearDownStandaloneSubAgents(conversationId);
                var message = format(
                        "Ended conversation (id: %s) with Agent (name: %s, id: %s, version: %d) "
                                + "because it has been idle for %d days, longer than the maximum idle time of %d days",
                        conversationId, descriptorNameOf(agentId, agentVersion), agentId, agentVersion,
                        DAYS.between(lastInteractionDate, today), maximumLifeTimeOfIdleConversationsInDays);

                LOGGER.info(message);
            }
        }
        return sparedPausedConversations;
    }

    /**
     * The conversations the running {@link #manageAgentDeployments} pass ended,
     * whose sub-agents it tears down once it has ended them all; {@code null}
     * outside a pass (a cleanup then runs at once). The pass never runs
     * concurrently with itself.
     */
    private List<String> endedInPass;

    private StandaloneDynamicAgents.OriginIndex newSweepOriginIndex() {
        if (standaloneDynamicAgents == null || !standaloneDynamicAgents.isResolvable()) {
            return null;
        }
        try {
            return standaloneDynamicAgents.get().newOriginIndex();
        } catch (RuntimeException e) {
            LOGGER.warn(format("Could not prepare the sub-agent origin index for this sweep: %s", e.getMessage()));
            return null;
        }
    }

    /**
     * The standalone sub-agents an ended conversation created and did not retain go
     * with it — inside a pass, once the pass has ended every conversation it ends.
     * Never fatal to the sweep.
     */
    private void tearDownStandaloneSubAgents(String conversationId) {
        if (endedInPass != null) {
            endedInPass.add(conversationId);
            return;
        }
        tearDownSubAgentsOfEnded(List.of(conversationId));
    }

    /**
     * Tears down the sub-agents of {@code ended} through one origin index, read now
     * — after every one of them was ended. An agent deployed before its
     * conversation's end is therefore in the index; one whose setup finishes after
     * the end is torn down by its own post-setup check
     * ({@code StandaloneDynamicAgents#afterSetup}).
     */
    private void tearDownSubAgentsOfEnded(List<String> ended) {
        if (ended == null || ended.isEmpty() || standaloneDynamicAgents == null || !standaloneDynamicAgents.isResolvable()) {
            return;
        }
        StandaloneDynamicAgents.OriginIndex index = newSweepOriginIndex();
        for (String conversationId : ended) {
            try {
                standaloneDynamicAgents.get().cleanupInSweep(conversationId, index);
            } catch (RuntimeException e) {
                LOGGER.warn(format("Could not tear down the sub-agents of ended conversation (id: %s): %s", conversationId, e.getMessage()));
            }
        }
    }

    private boolean compareAndSetStateToEnded(String conversationId, ConversationState observedState) {
        try {
            return conversationMemoryStore.compareAndSetState(conversationId, observedState, ConversationState.ENDED);
        } catch (ResourceStoreException e) {
            LOGGER.warn(format("Could not end conversation (id: %s): %s", conversationId, e.getMessage()));
            return false;
        }
    }

    /**
     * Records why the sweep ended a conversation, so a client can tell the user.
     * Best-effort, as in {@code ConversationService.endConversation}: failing to
     * record the reason never un-ends the conversation.
     */
    private void recordIdleEndReason(String conversationId) {
        try {
            conversationMemoryStore.setConversationEndReason(conversationId, IConversationService.END_REASON_IDLE);
        } catch (RuntimeException e) {
            LOGGER.warn(format("Conversation (id: %s) was ended, but its end reason could not be recorded: %s", conversationId,
                    e.getMessage()));
        }
    }

    /**
     * Re-reads the conversation's activity — a projection, never the conversation
     * in full — and re-checks its age against the same limit and reference date the
     * sweep used.
     * <p>
     * A store failure answers {@code false}: unable to confirm it is still idle is
     * not permission to end it.
     */
    private boolean stillIdle(String conversationId, int maxIdleDays, LocalDate today) {
        try {
            var fresh = conversationMemoryStore.loadConversationActivity(conversationId);
            if (fresh == null) {
                return false;
            }
            Instant freshLastInteraction = fresh.lastInteraction();
            if (freshLastInteraction == null) {
                // No conversation-side signal on the re-read; the original decision
                // already used the descriptor fallback, so nothing new to check.
                return true;
            }
            return isOlderThanDays(freshLastInteraction.atZone(ZoneId.systemDefault()).toLocalDate(), maxIdleDays, today);
        } catch (Exception e) {
            LOGGER.warn(format("Could not re-check conversation (id: %s) before ending it (%s) — leaving it alone",
                    conversationId, e.getMessage()));
            return false;
        }
    }

    /**
     * The agent descriptor's {@code lastModifiedOn}, or {@code null} when it cannot
     * be read. Never throws: the descriptor is a fallback age signal and a
     * best-effort display name, and a deleted agent — which this sweep is
     * specifically reached for — makes {@code readDescriptor} throw.
     */
    private Instant descriptorLastModifiedOf(String agentId, Integer agentVersion) {
        try {
            var descriptor = documentDescriptorStore.readDescriptor(agentId, agentVersion);
            return descriptor != null && descriptor.getLastModifiedOn() != null ? descriptor.getLastModifiedOn().toInstant() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** The agent's display name for the log line, or its id when unavailable. */
    private String descriptorNameOf(String agentId, Integer agentVersion) {
        try {
            var descriptor = documentDescriptorStore.readDescriptor(agentId, agentVersion);
            return descriptor != null && descriptor.getName() != null ? descriptor.getName() : agentId;
        } catch (Exception e) {
            return agentId;
        }
    }

    /**
     * True when {@code date} is at least {@code days} days in the past.
     * <p>
     * This was written against {@code java.time.Period}, which normalizes into
     * years/months/days — and the check only ever looked at the years and days
     * components, never the months. For a 35-day-old date and a 30-day limit,
     * {@code Period.between(now, date)} is {@code P-1M-4D}, so the test read
     * {@code -4 <= -30} and answered "not old". Whole bands of ages between
     * {@code days} and one year were therefore never reaped, and the ones that were
     * passed only by coincidence of where the month boundary fell. Day arithmetic
     * has no such components.
     */
    static boolean isOlderThanDays(final LocalDate date, final int days) {
        return isOlderThanDays(date, days, LocalDate.now());
    }

    /**
     * Reference-date overload. {@code today} is a parameter so a test can pin both
     * sides of the comparison: with {@code LocalDate.now()} evaluated independently
     * in the test and in this method, a case built at 23:59:59.999 and evaluated at
     * 00:00:00.001 shifts by a day, which is exactly the kind of once-a-day flake
     * that gets a boundary test deleted rather than fixed.
     */
    static boolean isOlderThanDays(final LocalDate date, final int days, final LocalDate today) {
        return DAYS.between(date, today) >= days;
    }

    private interface UndeploymentExecutor {
        void attemptUndeploy();
    }
}
