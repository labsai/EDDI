/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.configs.rag.approvals.KnowledgeBaseApprovals;
import ai.labs.eddi.connections.PersonalAccountAgents;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.engine.tenancy.model.AgentSlotReservation;
import ai.labs.eddi.engine.cluster.ClusterUnavailableException;
import ai.labs.eddi.engine.cluster.TransientDeployments;
import ai.labs.eddi.engine.health.HealthChangeMarkers;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.org.OrgQuotaKeys;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.hitl.HitlSchedules;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.RetiredSigningKeys;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.mongo.AgentStore;
import ai.labs.eddi.configs.channels.rest.RestChannelIntegrationStore;
import ai.labs.eddi.configs.migration.LegacyConnectorApprovals;
import ai.labs.eddi.engine.audit.rest.AdminActionRecorder;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.engine.security.LegacyChannelAuthorPolicy;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.SpaceReferenceGuard;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IDeploymentStatusReader;
import ai.labs.eddi.engine.api.IPromotionImpactReader;
import ai.labs.eddi.engine.api.IRestAgentAdministration;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.ConversationStatus;
import ai.labs.eddi.engine.memory.rest.IRestConversationStore;
import ai.labs.eddi.engine.model.AgentDeploymentStatus;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.model.DeploymentFailure;
import ai.labs.eddi.engine.model.DeploymentImpact;
import ai.labs.eddi.engine.model.DeploymentPreflight;
import ai.labs.eddi.engine.model.PromotionImpact;
import ai.labs.eddi.engine.model.Deployment.Status;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentDeploymentManagement;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.runtime.ThreadContext;
import ai.labs.eddi.engine.runtime.internal.IDeploymentListener;
import ai.labs.eddi.engine.runtime.model.DeploymentEvent;
import ai.labs.eddi.engine.runtime.service.ServiceException;
import ai.labs.eddi.engine.tenancy.QuotaAccountingUnavailableException;
import ai.labs.eddi.engine.tenancy.QuotaExceededException;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.secrets.VaultGrantGate;
import ai.labs.eddi.utils.RuntimeUtilities;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import io.quarkus.security.ForbiddenException;
import jakarta.inject.Inject;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.ServiceUnavailableException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.time.Instant;
import org.jboss.logging.Logger;
import static ai.labs.eddi.engine.exception.SneakyThrow.sneakyThrow;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;

import static ai.labs.eddi.engine.model.Deployment.Status.*;

/**
 * @author ginccc
 */
@ApplicationScoped
@OrgBound
public class RestAgentAdministration implements IRestAgentAdministration, IDeploymentStatusReader, IPromotionImpactReader {
    private final IAgentFactory agentFactory;
    private final IAgentStore agentStore;
    private final IDeploymentStore deploymentStore;
    private final IConversationMemoryStore conversationMemoryStore;
    private final IRestConversationStore restConversationStore;
    private final IDocumentDescriptorStore documentDescriptorStore;
    private final IDeploymentListener deploymentListener;
    private final IScheduleStore scheduleStore;
    private final IRuntime runtime;
    private final TenantQuotaService tenantQuotaService;

    private static final Logger log = Logger.getLogger(RestAgentAdministration.class);

    /**
     * Response header of a deploy that went through with something its author
     * should know: comma-separated stable codes, absent when there are none. The
     * sentences are in the body's {@code warnings}.
     */
    public static final String WARNINGS_HEADER = "X-Eddi-Warnings";

    /** How long a deploy with {@code waitForCompletion=true} waits. */
    private static final long DEPLOY_WAIT_SECONDS = 30;

    /**
     * How much longer it waits when the agent serves, but recording that has not
     * ended.
     */
    private static final long RECORD_WAIT_SECONDS = 2;

    private final ResourceAccessGuard resourceAccessGuard;
    private final SpaceReferenceGuard spaceReferenceGuard;

    /**
     * Cluster mode: told about unrecorded deploys. Field-injected; null in tests.
     */
    @Inject
    Instance<IAgentDeploymentManagement> agentDeploymentManagement;

    /**
     * Cluster mode: the deployments made with {@code autoDeploy=false} on any node.
     * Field-injected; null in tests.
     */
    @Inject
    Instance<TransientDeployments> transientDeployments;

    /**
     * Field-injected, like {@code AgentFactory}'s, so the test-seam constructors
     * keep their signatures; null there, which reports the check as not run.
     */
    @Inject
    VaultGrantGate vaultGrantGate;

    /**
     * Deletes the private half of a superseded signing key once no deployed version
     * signs with it, which a deploy or an undeploy can be what changes.
     * Field-injected for the same reason; null in the unit tests that build this
     * class by hand.
     */
    @Inject
    RetiredSigningKeys retiredSigningKeys;

    /**
     * Field-injected for the same reason; null in the unit tests that build this
     * class by hand.
     */
    @Inject
    ConversationUpgradeService conversationUpgradeService;

    /**
     * Agent Health change markers. Field-injected for the same reason; null in the
     * unit tests that build this class by hand.
     */
    @Inject
    Instance<HealthChangeMarkers> healthMarkers;

    /** Keeps the place of an agent that serves although its record failed. */
    @Inject
    UnrecordedDeployments unrecordedDeployments = new UnrecordedDeployments();

    @Inject
    public RestAgentAdministration(IRuntime runtime, IAgentFactory agentFactory, IAgentStore agentStore, IDeploymentStore deploymentStore,
            IConversationMemoryStore conversationMemoryStore, IRestConversationStore restConversationStore,
            IDocumentDescriptorStore documentDescriptorStore, IDeploymentListener deploymentListener, IScheduleStore scheduleStore,
            TenantQuotaService tenantQuotaService, ResourceAccessGuard resourceAccessGuard, SpaceReferenceGuard spaceReferenceGuard) {
        this.resourceAccessGuard = resourceAccessGuard;
        this.spaceReferenceGuard = spaceReferenceGuard;
        this.runtime = runtime;
        this.agentFactory = agentFactory;
        this.agentStore = agentStore;
        this.tenantQuotaService = tenantQuotaService;
        this.deploymentStore = deploymentStore;
        this.conversationMemoryStore = conversationMemoryStore;
        this.restConversationStore = restConversationStore;
        this.documentDescriptorStore = documentDescriptorStore;
        this.deploymentListener = deploymentListener;
        this.scheduleStore = scheduleStore;
    }

    /** Without the space-reference check. Test seam. */
    public RestAgentAdministration(IRuntime runtime, IAgentFactory agentFactory, IAgentStore agentStore, IDeploymentStore deploymentStore,
            IConversationMemoryStore conversationMemoryStore, IRestConversationStore restConversationStore,
            IDocumentDescriptorStore documentDescriptorStore, IDeploymentListener deploymentListener, IScheduleStore scheduleStore,
            TenantQuotaService tenantQuotaService, ResourceAccessGuard resourceAccessGuard) {
        this(runtime, agentFactory, agentStore, deploymentStore, conversationMemoryStore, restConversationStore, documentDescriptorStore,
                deploymentListener, scheduleStore, tenantQuotaService, resourceAccessGuard, null);
    }

    @Override
    public Response deployAgent(final Deployment.Environment environment, final String agentId, final Integer version, final Boolean autoDeploy,
                                final Boolean waitForCompletion, final Boolean approveChannels) {
        RuntimeUtilities.checkNotNull(environment, "environment");
        RuntimeUtilities.checkNotNull(agentId, "agentId");
        RuntimeUtilities.checkNotNull(version, "version");
        RuntimeUtilities.checkNotNull(autoDeploy, "autoDeploy");

        // Deploying is a change to the agent's live behaviour, so it takes EDIT — the
        // same level as editing it. Before the quota gate below, because refusing an
        // unauthorised deploy must not first consume the tenant's agent allowance.
        resourceAccessGuard.requireAccess(agentId, AccessLevel.EDIT, "agent");

        // Checked against the person deploying, on the request thread where their
        // identity is: deployment is what turns a reference to a space's secret into
        // a request that carries it. See SpaceReferenceGuard.
        if (spaceReferenceGuard != null) {
            spaceReferenceGuard.requireMayDeploy(agentId, version);
        }

        // MUST sit before the try below, for the same reason as the quota gate: the
        // catch(Exception) there rethrows as InternalServerErrorException, which
        // would turn this 404 into a 500.
        requireAgentExists(agentId, version);
        // Same placement, for the 403 and the 503.
        LegacyChannels legacyChannels = requireMayServeLegacyChannels(environment, agentId, version, Boolean.TRUE.equals(approveChannels));

        // MUST sit before the try below: the catch(Exception) there rethrows as
        // InternalServerErrorException, which would turn the mapper's 429 into a 500.
        // It must also stay on the request thread — anything inside the submitted
        // Callable runs on the runtime executor and can never produce a status code.
        // The quota's tenant is read here too: the deployment runs on another thread.
        var agentSlot = new AgentSlot(environment, agentId, version, OrgQuotaKeys.current(tenantQuotaService.getDefaultTenantId()));
        agentSlot.reserve();

        // Said now, to the person deploying, instead of later to a chat user: the
        // agent deploys, but its personal-account connections stay unused until an
        // administrator has approved this version.
        List<DeploymentPreflight.Notice> approvalsNeeded = approvalNotices(agentId, version);
        for (DeploymentPreflight.Notice needed : approvalsNeeded) {
            log.warnf("[%s] Agent %s v%s is being deployed without an approval it needs: %s", needed.code(), sanitize(agentId), version,
                    sanitize(needed.message()));
        }
        for (DeploymentPreflight.Notice notice : legacyChannels.notices()) {
            log.warnf("[%s] Agent %s v%s: %s", notice.code(), sanitize(agentId), version, sanitize(notice.message()));
        }
        approvalsNeeded.addAll(legacyChannels.notices());

        try {
            Future<String> deployFuture = deploy(environment, agentId, version, autoDeploy, agentSlot, legacyChannels);

            boolean shouldWait = waitForCompletion != null && waitForCompletion;
            if (shouldWait) {
                String deployError = null;
                boolean timedOut = false;
                try {
                    deployError = deploymentError(deployFuture, DEPLOY_WAIT_SECONDS, agentId, version);
                } catch (TimeoutException e) {
                    log.warn("Deployment wait timed out for Agent " + sanitize(agentId) + " v" + version);
                    deployError = "Deployment timed out";
                    timedOut = true;
                }

                // A deployment that ends with a message put the agent into service.
                boolean served = deployError != null && deployFuture.state() == Future.State.SUCCESS;
                // Return the actual status after waiting
                IAgent deployed = deployedAgent(environment, agentId, version);
                if (timedOut && deployed != null && deployed.getDeploymentStatus() == READY) {
                    served = true;
                    // Only slow. But the agent is in service before its deployment is
                    // recorded, so the outcome of that is still needed.
                    try {
                        deployError = deploymentError(deployFuture, RECORD_WAIT_SECONDS, agentId, version);
                    } catch (TimeoutException e) {
                        deployError = autoDeploy ? notConfirmed(environment, agentId, version) : null;
                    }
                    deployed = deployedAgent(environment, agentId, version);
                }
                if (served && (deployed == null || deployed.getDeploymentStatus() != READY)) {
                    deployError = noLongerInService(environment, agentId, version, deployed);
                }
                Status status = deployed != null ? deployed.getDeploymentStatus() : NOT_FOUND;
                var responseBody = new LinkedHashMap<String, Object>();
                responseBody.put("status", status.toString());
                responseBody.put("agentId", agentId);
                responseBody.put("version", version);
                responseBody.put("environment", environment.name());
                // Why it failed, when the factory recorded it. Still 200, deliberately:
                // every failed waited deploy has always answered 200 with the outcome in
                // the body, and every caller (the setup API, the MCP tools, the Manager,
                // quarkus-eddi) reads that body. A grant refusal answering 409 instead
                // would give one outcome two shapes. The caller passed EDIT above, so it
                // may see the secret NAMES the failure carries.
                // status is ERROR only when deployed is non-null (NOT_FOUND otherwise).
                DeploymentFailure failure = status == ERROR ? deployed.getDeploymentFailure() : null;
                if (deployError == null && failure != null) {
                    deployError = failure.message();
                }
                if (deployError != null) {
                    responseBody.put("error", deployError);
                }
                if (failure != null) {
                    responseBody.put("failure", failure);
                }
                if (deployFuture.isDone() && legacyChannels.leftUnapproved()) {
                    // The deployment failed, belongs to another caller, or the approval could
                    // not be stored: what was announced has not happened.
                    approvalsNeeded.removeIf(notice -> LEGACY_CHANNEL_APPROVED.equals(notice.code()));
                    approvalsNeeded.add(new DeploymentPreflight.Notice(LEGACY_CHANNEL_NOT_APPROVED, false, "The agent's legacy Slack connectors "
                            + "were not approved and are not served: the deployment did not end in service, another one of this version was running, "
                            + "or the approval could not be stored. Deploy the version again with approveChannels=true."));
                }
                if (!approvalsNeeded.isEmpty()) {
                    responseBody.put("warnings", messagesOf(approvalsNeeded));
                    return Response.ok(responseBody, MediaType.APPLICATION_JSON).header(WARNINGS_HEADER, codesOf(approvalsNeeded)).build();
                }
                return Response.ok(responseBody, MediaType.APPLICATION_JSON).build();
            }

            if (!approvalsNeeded.isEmpty()) {
                return Response.accepted(Map.of("warnings", messagesOf(approvalsNeeded))).type(MediaType.APPLICATION_JSON)
                        .header(WARNINGS_HEADER, codesOf(approvalsNeeded)).build();
            }
            return Response.accepted().build();
        } catch (Exception e) {
            log.error(e.getLocalizedMessage(), e);
            throw new InternalServerErrorException(e.getLocalizedMessage(), e);
        }
    }

    private static List<String> messagesOf(List<DeploymentPreflight.Notice> notices) {
        return notices.stream().map(DeploymentPreflight.Notice::message).toList();
    }

    private static String codesOf(List<DeploymentPreflight.Notice> notices) {
        return notices.stream().map(DeploymentPreflight.Notice::code).distinct().collect(Collectors.joining(","));
    }

    /**
     * Waits for a deployment to end.
     *
     * @return what the person deploying has to know about it, or null
     * @throws TimeoutException
     *             when it has not ended by then
     */
    private static String deploymentError(Future<String> deployment, long seconds, String agentId, Integer version) throws TimeoutException {
        try {
            return deployment.get(seconds, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            // Log full details server-side, expose only safe message to client.
            //
            // The MESSAGE is sanitized; the throwable is deliberately not, and
            // cannot be. quarkus.log.console.format ends in %s%e, so %e renders
            // the stack trace whose first line is the throwable's own toString()
            // — a CR/LF in an exception message therefore still reaches the log
            // through that half. That is not a property of this call site: ~415
            // log calls in src/main/java pass a throwable, and the only fix that
            // covers them is a sanitizing log handler or formatter, because
            // LogSanitizer collapses newlines and would flatten any stack trace
            // it was pointed at. Dropping the throwable here is not the trade:
            // the client is told only "Check server logs for details", so this
            // stack trace is the sole diagnostic a failed deployment leaves.
            log.warn("Deployment failed for Agent " + sanitize(agentId) + " v" + version + ": "
                    + sanitize(cause != null ? cause.getMessage() : e.getMessage()), cause != null ? cause : e);
            return "Deployment failed. Check server logs for details.";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "Deployment was interrupted";
        }
    }

    private static String notConfirmed(Deployment.Environment environment, String agentId, Integer version) {
        return String.format("Agent %s v%d runs on this server in %s, but it is not confirmed yet that its deployment was recorded. Without "
                + "the record it is not deployed on other servers or after a restart. Deploy the agent again in a minute to be sure; if that "
                + "fails, ask an administrator to check the database.", sanitize(agentId), version, environment);
    }

    /** Null when the agent says itself why it failed. */
    private static String noLongerInService(Deployment.Environment environment, String agentId, Integer version, IAgent agent) {
        if (agent != null && agent.getDeploymentStatus() == ERROR && agent.getDeploymentFailure() != null) {
            return null;
        }
        return String.format("Agent %s v%d is not in service on this server in %s. It may have been undeployed in the meantime. "
                + "Check its status, and deploy it again if it should run.", sanitize(agentId), version, environment);
    }

    /**
     * A legacy Slack connector on the agent ({@code channels[].config.groupId})
     * becomes a standing route into that group once the agent is deployed:
     * {@code ChannelTargetRouter} serves it to anyone who can message the channel.
     * The channel API refuses a group target its author may not USE; this applies
     * the same rule to the legacy form, against the person deploying. Fail-closed:
     * a configuration that cannot be read here cannot be checked, so the deploy is
     * refused (503) rather than let through unchecked - unlike
     * {@link #requireAgentExists}, which only guards against a false 404.
     * <p>
     * In production the connector's Slack identity is served too, but only once an
     * administrator has put exactly this connector into service
     * ({@link LegacyConnectorApprovals}), by asking for it in a deployment. Any
     * other deployment goes through and says when a connector stays silent, an
     * administrator's too: they also deploy by saving a prompt.
     */
    @SuppressWarnings("removal")
    private LegacyChannels requireMayServeLegacyChannels(Deployment.Environment environment, String agentId, Integer version,
                                                         boolean approveChannels) {
        AgentConfiguration config;
        try {
            config = agentStore.read(agentId, version);
        } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceNotFoundException | IllegalArgumentException e) {
            log.warnf("Could not read Agent %s v%s to check its legacy channel groups - deployment refused: %s", sanitize(agentId), version,
                    e.getMessage());
            throw new ServiceUnavailableException("The agent's configuration could not be read to check its channel groups. Try again.");
        }
        if (config == null || config.getChannels() == null) {
            return LegacyChannels.NONE;
        }
        for (AgentConfiguration.ChannelConnector connector : config.getChannels()) {
            String groupId = connector == null || connector.getConfig() == null ? null : connector.getConfig().get("groupId");
            if (groupId != null && !groupId.isBlank()) {
                // As stored: it is the id the router routes to.
                resourceAccessGuard.requireUseAccess(groupId, "group");
            }
        }
        return environment == Deployment.Environment.production && legacyChannelAuthorPolicy != null && legacyConnectorApprovals != null
                ? judgeLegacyChannels(agentId, version, LegacyChannelAuthorPolicy.slackConnectors(config), approveChannels)
                : LegacyChannels.NONE;
    }

    /**
     * @param notices
     *            what the person deploying should know about the connectors
     * @param toApprove
     *            the connectors to approve once the deployment has succeeded
     * @param approver
     *            who asked for that, for the audit ledger
     * @param approved
     *            set once that is done
     */
    private record LegacyChannels(List<DeploymentPreflight.Notice> notices, List<Map<String, String>> toApprove, String approver,
            AtomicBoolean approved) {
        static final LegacyChannels NONE = new LegacyChannels(List.of(), List.of(), null, new AtomicBoolean());

        boolean leftUnapproved() {
            return !toApprove.isEmpty() && !approved.get();
        }
    }

    /**
     * Notice code: this deployment puts a legacy channel connector into service.
     */
    public static final String LEGACY_CHANNEL_APPROVED = "LEGACY_CHANNEL_APPROVED";

    /** Notice code: a legacy channel connector of this version is not served. */
    public static final String LEGACY_CHANNEL_NOT_APPROVED = "LEGACY_CHANNEL_NOT_APPROVED";

    private LegacyChannels judgeLegacyChannels(String agentId, Integer version, List<Map<String, String>> connectors, boolean approveChannels) {
        List<DeploymentPreflight.Notice> notices = new ArrayList<>();
        List<Map<String, String>> toApprove = new ArrayList<>();
        boolean approves = legacyChannelAuthorPolicy.isOpen() || approveChannels && legacyChannelAuthorPolicy.mayAuthor();
        for (Map<String, String> connector : connectors) {
            String subject = "The agent's legacy Slack connector for channel " + connector.get("channelId") + " is ";
            try {
                boolean barred = legacyConnectorApprovals.isBarred(connector);
                if (approves && !barred) {
                    if (!legacyConnectorApprovals.isApproved(agentId, connector)) {
                        toApprove.add(connector);
                        notices.add(new DeploymentPreflight.Notice(LEGACY_CHANNEL_APPROVED, false, subject + "in service once this deployment "
                                + "has succeeded. Whoever knows its signing secret can write as any user of its Slack workspace."));
                    }
                } else if (!legacyConnectorApprovals.mayServe(agentId, connector)
                        && !channelIntegrations.get().hasSlackIntegrationFor(connector.get("channelId"))) {
                    notices.add(new DeploymentPreflight.Notice(LEGACY_CHANNEL_NOT_APPROVED, false, subject + (barred
                            ? "not served, and nobody can approve it: its author may know its signing secret and can change the value of its bot "
                                    + "token, and with it the Slack workspace. Move the bot token to a secret an administrator stores in the "
                                    + "shared vault, or create a channel integration with platformConfig.teamId for the channel."
                            : "not served. To put it into service, an eddi-admin deploys this version with approveChannels=true (a parameter of "
                                    + "POST /administration/production/deploy/{agentId} and of the MCP tool deploy_agent), or creates a channel "
                                    + "integration for the channel.")));
                }
            } catch (RuntimeException e) {
                log.warnf("Could not read the approval of the legacy channel connectors of Agent %s v%s - deployment refused: %s",
                        sanitize(agentId), version, sanitize(e.getMessage()));
                throw new ServiceUnavailableException("Whether the agent's legacy channel connectors may be served could not be read. Try again.");
            }
        }
        return new LegacyChannels(notices, toApprove, adminActions == null ? null : adminActions.caller(), new AtomicBoolean());
    }

    /**
     * Records the approvals asked for, now that the agent is in service, and who
     * asked for them.
     */
    private void approveLegacyChannels(String agentId, Integer version, LegacyChannels channels) {
        try {
            for (Map<String, String> connector : channels.toApprove()) {
                if (legacyConnectorApprovals.approve(agentId, connector) && adminActions != null) {
                    adminActions.recordChannelApproval(channels.approver(), agentId, version, connector.get("channelId"),
                            "RestAgentAdministration#deployAgent");
                }
            }
            channels.approved().set(true);
        } catch (RuntimeException e) {
            log.errorf(e, "Agent %s v%s is deployed, but the approval of its legacy channel connectors could not be recorded", sanitize(agentId),
                    version);
        }
    }

    /** Field-injected; null in the unit tests that build this class by hand. */
    @Inject
    AdminActionRecorder adminActions;

    /** Field-injected; null in the unit tests that build this class by hand. */
    @Inject
    LegacyConnectorApprovals legacyConnectorApprovals;

    /**
     * Who may write a legacy connector. Field-injected; null in the unit tests that
     * build this class by hand, where the check is skipped.
     */
    @Inject
    LegacyChannelAuthorPolicy legacyChannelAuthorPolicy;

    /**
     * The stored channel integrations. Field-injected and looked up late, since the
     * channel store reaches this class through the channel router; null in the unit
     * tests that build this class by hand.
     */
    @Inject
    Instance<RestChannelIntegrationStore> channelIntegrations;

    /**
     * Rejects a deploy of an agent that does not exist, with the 404 the endpoint
     * has always advertised.
     * <p>
     * Without this the asynchronous path answers {@code 202 Accepted} for any id at
     * all — a typo'd or already-deleted agent included. The deployment then fails
     * on the runtime executor, where no status code can reach the caller, so the
     * only signal is a line in the server log. Everything about the response says
     * the deploy was taken: a CI pipeline, the Manager and the setup API alike read
     * 202 as success and move on to start a conversation that can never exist.
     * <p>
     * Checked against the agent store rather than the deployment status, because
     * {@code checkDeploymentStatus} answers {@code NOT_FOUND} for a perfectly valid
     * agent that simply has not been deployed yet — which is the normal case here.
     *
     * @throws IResourceStore.ResourceNotFoundException
     *             mapped to 404 by {@code ResourceNotFoundExceptionMapper}
     */
    private void requireAgentExists(String agentId, Integer version) {
        try {
            agentStore.read(agentId, version);
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw sneakyThrow(e);
        } catch (IllegalArgumentException e) {
            // An id the datastore cannot even parse — the MongoDB driver rejects a
            // non-hex or wrong-length id with "state should be: hexString has 24
            // characters" before any lookup happens. That is still "there is no such
            // agent", and answering with the driver's sentence would both mislead
            // (the caller's mistake was the id, not its hex-ness) and leak which
            // datastore is behind the API.
            throw sneakyThrow(new IResourceStore.ResourceNotFoundException(
                    String.format("Resource not found. (id=%s, version=%s)", sanitize(agentId), version)));
        } catch (IResourceStore.ResourceStoreException e) {
            // A store outage is not "agent missing" — let the deploy proceed and fail
            // (or succeed) on its own terms rather than reporting a false 404.
            log.warnf("Could not verify that Agent %s v%s exists before deploying: %s",
                    sanitize(agentId), version, e.getMessage());
        }
    }

    /**
     * The place of one deployment within the tenant's {@code maxAgentsPerTenant}; a
     * deployment that would exceed it is rejected.
     *
     * <p>
     * Counts <em>distinct agent ids</em>, so redeploying an agent or bumping its
     * version is always free — necessary because the old-version undeploy sweep
     * legitimately keeps two versions of one agent deployed while the previous one
     * drains.
     * </p>
     *
     * <p>
     * The count unions two sources, and needs both. Persisted {@code deployed} rows
     * are the source of truth across restarts, but they are only written when
     * {@code autoDeploy=true} — while the in-memory deploy is unconditional (see
     * {@link #deploy}). Counting rows alone would therefore let a caller deploy
     * unlimited agents with {@code autoDeploy=false}, and those agents are
     * genuinely live: {@code getLatestReadyAgent} serves them without ever
     * consulting the deployment store, and a lazy re-deploy re-materialises them
     * after a restart. Counting live agents alone would be per-JVM and would miss
     * deployments owned by other cluster nodes.
     * </p>
     *
     * <p>
     * When the count cannot be read the gate fails <em>closed</em> — but only for a
     * tenant whose agent quota actually applies: with no quota, a disabled one or
     * an unlimited one a store outage blocks nothing. It used to fail open for
     * everyone, so an outage was exactly when an exhausted quota stopped holding.
     * The refusal is a 503 ({@link QuotaAccountingUnavailableException}), as for
     * the conversation and API-call gates, and is metered on
     * {@code eddi.tenant.quota.unavailable{type=agent}}.
     * </p>
     *
     * <p>
     * <strong>Exact under concurrency, on every node.</strong> The deployment is
     * recorded later, on the runtime executor, so the agent is first reserved in
     * the quota store and the deployed agents are counted after that: every
     * deployment that reserved earlier is then either in the count or still among
     * the reservations. One that gave its reservation back during the count is
     * counted again, so it is never in both. The reservation is extended while the
     * deployment runs, {@linkplain #confirm() confirmed} before the agent goes into
     * service, and held until the deployment is recorded or has failed. One gap
     * remains, in cluster mode only: a deploy with {@code autoDeploy=false} is
     * recorded nowhere but in the cluster's transient deployment records, so while
     * those cannot be read another node counts it only once it serves the agent
     * itself.
     * </p>
     */
    private final class AgentSlot {

        private final Deployment.Environment environment;
        private final String agentId;
        private final Integer version;
        private final String tenantId;
        /** Not held when no limit applies. */
        private AgentSlotReservation reservation = AgentSlotReservation.NOT_NEEDED;

        private AgentSlot(Deployment.Environment environment, String agentId, Integer version, String tenantId) {
            this.environment = environment;
            this.agentId = agentId;
            this.version = version;
            this.tenantId = tenantId;
        }

        /**
         * Reserves the agent's place, or refuses the deployment. An agent that is
         * counted already holds one, too: its other version may be undeployed while
         * this one loads.
         */
        synchronized void reserve() {
            AgentSlotReservation made = tenantQuotaService.reserveAgentSlot(tenantId, agentId);
            if (!made.check().allowed()) {
                throw refused(environment, agentId, made.check());
            }
            reservation = made;
            if (!made.isHeld()) {
                return;
            }
            boolean admitted = false;
            try {
                requireRoom(made.reservedBefore());
                admitted = true;
            } finally {
                if (!admitted) {
                    release();
                }
            }
        }

        private void requireRoom(Map<String, String> reservedBefore) {
            Map<String, String> earlier = reservedBefore;
            Set<String> deployed;
            while (true) {
                Map<String, String> still;
                try {
                    deployed = deployedAgentIds();
                    still = tenantQuotaService.stillReserved(tenantId, earlier);
                } catch (Exception e) {
                    var unavailable = tenantQuotaService.agentCountUnavailable(tenantId);
                    if (unavailable.allowed()) {
                        // The limit was lifted since the place was reserved.
                        return;
                    }
                    throw deployedAgentsUnreadable(agentId, unavailable, e);
                }
                if (still.size() == earlier.size()) {
                    break;
                }
                // One of them was given back during the count, so the count may or may not
                // hold its agent. Only ever fewer are left, so this ends.
                earlier = still;
            }
            // Redeploys and version bumps of an already-counted agent are always allowed.
            if (deployed.contains(agentId)) {
                return;
            }
            Set<String> beingDeployed = new HashSet<>(earlier.values());
            beingDeployed.removeAll(deployed);
            beingDeployed.remove(agentId);
            var result = tenantQuotaService.checkAgentQuota(tenantId, deployed.size(), beingDeployed.size());
            if (!result.allowed()) {
                throw refused(environment, agentId, result);
            }
        }

        /**
         * Asked before the loaded agent goes into service: its place must still be its
         * own. One that lapsed is asked for again, like a new deployment.
         *
         * @return why the agent must not go into service, or null
         */
        synchronized DeploymentFailure confirm() {
            if (!reservation.isHeld()) {
                return null;
            }
            try {
                if (!tenantQuotaService.renewAgentSlot(tenantId, reservation)) {
                    log.warnf("The place of Agent %s in the agent limit lapsed while it was being deployed; asking for it again",
                            sanitize(agentId));
                    release();
                    reserve();
                }
                return null;
            } catch (QuotaExceededException e) {
                return DeploymentFailure.generic("The agent was not put into service, because its place in the agent limit went to "
                        + "another deployment while it was loading. Undeploy an agent you no longer need and deploy this one again, or ask an "
                        + "administrator to raise the limit (maxAgentsPerTenant).");
            } catch (QuotaAccountingUnavailableException e) {
                log.warnf("The place of Agent %s in the agent limit could not be confirmed: %s", sanitize(agentId), sanitize(e.getMessage()));
                return DeploymentFailure.generic("The agent was not put into service, because the agent limit could not be checked: the "
                        + "database did not answer. Deploy it again in a minute; if that fails too, ask an administrator to check the database.");
            }
        }

        /**
         * Hands the place over to {@link UnrecordedDeployments}: {@link #release} no
         * longer gives it back.
         */
        synchronized void keepWhile(BooleanSupplier needed) {
            if (reservation.isHeld()) {
                AgentSlotReservation kept = reservation;
                reservation = AgentSlotReservation.NOT_NEEDED;
                unrecordedDeployments.keep(environment, agentId, version, needed, () -> tenantQuotaService.releaseAgentSlot(tenantId, kept));
            }
        }

        /**
         * Gives the place back once the deployment is recorded or has failed. Repeating
         * it does nothing, and it never throws.
         */
        synchronized void release() {
            tenantQuotaService.releaseAgentSlot(tenantId, reservation);
            reservation = AgentSlotReservation.NOT_NEEDED;
        }
    }

    private static QuotaAccountingUnavailableException deployedAgentsUnreadable(String agentId, QuotaCheckResult unavailable, Exception e) {
        log.warnf("Agent quota check: could not determine the deployed-agent count, refusing deploy of %s: %s", sanitize(agentId),
                sanitize(e.getMessage()));
        return new QuotaAccountingUnavailableException(unavailable.reason(), e);
    }

    private static RuntimeException refused(Deployment.Environment environment, String agentId, QuotaCheckResult result) {
        log.warnf("Denying deployment of Agent %s to %s: %s", sanitize(agentId), environment, result.reason());
        // A store that could not answer is a 503, not a 429 — same split as the
        // conversation and API-call gates in ConversationService. This one is
        // synchronous, so QuotaAccountingUnavailableExceptionMapper runs and
        // gives it the honest code; without the branch the deploy answered 429
        // quota_exceeded with Retry-After: 60 for an outage the dashboard was
        // already counting on eddi.tenant.quota.unavailable{type=agent}.
        return result.accountingUnavailable()
                ? new QuotaAccountingUnavailableException(result.reason())
                : new QuotaExceededException(result.reason());
    }

    /** Every distinct agent id that is deployed, as far as this node can tell. */
    private Set<String> deployedAgentIds() throws IResourceStore.ResourceStoreException, ServiceException {
        Set<String> agentIds = new HashSet<>();
        // From the primary: a deployment another node has just recorded must count.
        for (DeploymentInfo info : deploymentStore.readDeploymentInfosFromPrimary(DeploymentInfo.DeploymentStatus.deployed)) {
            if (info.getAgentId() != null) {
                agentIds.add(info.getAgentId());
            }
        }

        for (Deployment.Environment env : Deployment.Environment.values()) {
            // Every runtime version, not only the latest: a newer version that failed
            // to deploy must not hide an older one that is still live and serving.
            for (IAgent agent : agentFactory.getAllDeployedAgents(env)) {
                if (agent.getAgentId() != null && agent.getDeploymentStatus() == READY) {
                    agentIds.add(agent.getAgentId());
                }
            }
        }

        if (transientDeployments != null && transientDeployments.isResolvable()) {
            try {
                for (TransientDeployments.Entry entry : transientDeployments.get().list()) {
                    if (entry.state() == TransientDeployments.State.DEPLOYED) {
                        agentIds.add(entry.agentId());
                    }
                }
            } catch (ClusterUnavailableException e) {
                // The records above still count; refusing every deploy for this would
                // punish the far more common recorded ones.
                log.warnf("Agent quota check: the cluster's unrecorded deployments could not be read, counting this node's only: %s",
                        sanitize(e.getMessage()));
            }
        }
        return agentIds;
    }

    /**
     * @return what the person deploying has to know although the agent runs on this
     *         server, or null
     */
    private Future<String> deploy(final Deployment.Environment environment, final String agentId, final Integer version, final Boolean autoDeploy,
                                  final AgentSlot agentSlot, final LegacyChannels legacyChannels) {
        Callable<String> deployAgentCallable = () -> {
            try {
                Status outcome = checkDeploymentStatus(environment, agentId, version);
                boolean deployedNow = EnumSet.of(NOT_FOUND, ERROR).contains(outcome);
                // Read before this deploy records anything: a production version the
                // deployment store already lists as deployed was live for users, and this
                // node merely had not loaded it, so it is no change on the agent's chart.
                boolean markerWorthy = deployedNow && environment == Deployment.Environment.production
                        && !recordedDeployed(environment, agentId, version);
                if (deployedNow) {
                    var reported = new AtomicReference<Status>();
                    agentFactory.deployAgent(environment, agentId, version, new IAgentFactory.DeploymentProcess() {
                        @Override
                        public DeploymentFailure beforeReady() {
                            return agentSlot.confirm();
                        }

                        @Override
                        public void completed(Status status) {
                            reported.set(status);
                            if (status == READY && autoDeploy) {
                                recordDeployed(environment, agentId, version, agentSlot);
                            } else if (status == READY) {
                                // Not recorded on purpose; in cluster mode the other nodes still
                                // have to serve it.
                                deploymentStore.announceTransientDeployment(environment.toString(), agentId, version);
                                if (agentDeploymentManagement != null && agentDeploymentManagement.isResolvable()) {
                                    agentDeploymentManagement.get().noteUnrecordedDeployment(environment, agentId, version);
                                }
                            }
                        }
                    });
                    // AgentFactory.deployAgent does not throw on a failed deployment: a
                    // store/workflow error or a vault-grant refusal marks the agent ERROR,
                    // reports it to the callback and returns normally. Announcing READY
                    // regardless told every waiter the agent was up and re-enabled its
                    // schedules, which then failed on every fire.
                    outcome = reported.get() != null ? reported.get() : checkDeploymentStatus(environment, agentId, version);
                } else if (outcome == READY && Boolean.TRUE.equals(autoDeploy)) {
                    // Already served on this node, by a deploy with autoDeploy=false or by
                    // a conversation that needed this version. Nothing recorded it then,
                    // and "deployed again after a restart" is what autoDeploy=true promises:
                    // without the record the agent is gone after the next restart and no
                    // other node deploys it. The write is an upsert, so repeating it is safe.
                    recordDeployed(environment, agentId, version, agentSlot);
                }

                if (outcome == READY) {
                    // Only now: a deployment that was refused or failed approves nothing.
                    approveLegacyChannels(agentId, version, legacyChannels);
                    deploymentListener.onDeploymentEvent(new DeploymentEvent(agentId, version, environment, READY));
                    if (markerWorthy && healthMarkers != null && healthMarkers.isResolvable()) {
                        // A change marker for Agent Health charts, for production only: an
                        // agent-test run deploys to test on every node after every restart.
                        // A redeploy of an agent that was already READY, or already recorded
                        // deployed, changed nothing and records nothing.
                        healthMarkers.get().deployed(agentId, version, environment.toString());
                    }
                    // Lifecycle hook: re-enable the schedules the undeploy switched off.
                    enableSchedulesForAgent(environment, agentId);
                    discardRetiredSigningKeys(agentId);
                } else if (outcome != IN_PROGRESS) {
                    log.warnf("Deployment of agent %s v%s finished %s — not announcing READY and leaving its schedules as they are",
                            sanitize(agentId), version, outcome);
                    deploymentListener.onDeploymentEvent(new DeploymentEvent(agentId, version, environment, ERROR));
                }
                // IN_PROGRESS: another caller's deployment owns the outcome and fires it.

            } catch (DeploymentNotRecordedException e) {
                log.error(e.getMessage(), e);
                deploymentListener.onDeploymentEvent(new DeploymentEvent(agentId, version, environment, ERROR));
                return e.getMessage();
            } catch (Exception e) {
                handleDeploymentException(e, agentId, version, environment);
            } finally {
                // Recorded by now, or failed: either way the reservation has done its work.
                // The place of an agent that serves without a record was handed over in
                // recordDeployed.
                agentSlot.release();
                if (legacyChannels.leftUnapproved()) {
                    log.warnf("[%s] Agent %s v%s: its legacy Slack connectors were to be approved with this deployment, but were not. Deploy it "
                            + "again with approveChannels=true", LEGACY_CHANNEL_NOT_APPROVED, sanitize(agentId), version);
                }
            }

            return null;
        };

        boolean submitted = false;
        try {
            // Register BEFORE the deployment starts, so a concurrent getAgent that finds
            // the agent IN_PROGRESS has a future to await.
            //
            // This is what makes AgentFactory's wait machinery reachable at all. Only
            // RestImportService ever registered, so for every ordinary deploy
            // getRegisteredDeploymentEvent returned null, waitForDeploymentCompletion had
            // nothing to await, and a caller racing a deployment simply got a null agent.
            // Registration must precede agentFactory.deployAgent: that call is what
            // publishes the IN_PROGRESS placeholder a waiter can observe, so registering
            // afterwards would leave exactly the window this closes.
            deploymentListener.registerAgentDeployment(agentId, version);
            Future<String> future = runtime.submitCallable(deployAgentCallable, ThreadContext.getResources());
            submitted = true;
            return future;
        } finally {
            if (!submitted) {
                agentSlot.release();
            }
        }
    }

    /**
     * Records the deployment. When that fails although the agent serves on this
     * node, the deployment still ends as failed, but the agent stays in service and
     * keeps its place in the agent limit: see {@link UnrecordedDeployments}.
     */
    private void recordDeployed(Deployment.Environment environment, String agentId, Integer version, AgentSlot agentSlot) {
        try {
            deploymentStore.setDeploymentInfo(environment.toString(), agentId, version, DeploymentInfo.DeploymentStatus.deployed);
        } catch (RuntimeException e) {
            if (!servesHere(environment, agentId, version)) {
                throw e;
            }
            agentSlot.keepWhile(() -> servesHere(environment, agentId, version) && !countedByItsRecord(environment, agentId, version));
            throw new DeploymentNotRecordedException(
                    String.format("Agent %s v%d runs on this server in %s, but its deployment could not be recorded: it is "
                            + "not deployed on other servers or after a restart. Once the database answers again, deploy the agent again, or undeploy "
                            + "it.", sanitize(agentId), version, environment),
                    e);
        }
    }

    /**
     * The agent serves on this node, and its message is meant for the person
     * deploying.
     */
    private static final class DeploymentNotRecordedException extends RuntimeException {
        DeploymentNotRecordedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Whether the agent count finds this version in the deployment records. A
     * record that cannot be read does not count.
     */
    private boolean countedByItsRecord(Deployment.Environment environment, String agentId, Integer version) {
        try {
            return deploymentStore.readDeploymentInfosFromPrimary(DeploymentInfo.DeploymentStatus.deployed).stream()
                    .anyMatch(info -> environment == info.getEnvironment() && agentId.equals(info.getAgentId())
                            && version.equals(info.getAgentVersion()));
        } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
            log.debugf("Could not read the deployment record of Agent %s v%d: %s", sanitize(agentId), version, sanitize(e.getMessage()));
            return false;
        }
    }

    /**
     * Whether this version is in service on this node, without waiting for a
     * deployment still under way. Unknown counts as yes.
     */
    private boolean servesHere(Deployment.Environment environment, String agentId, Integer version) {
        try {
            return agentFactory.getAllDeployedAgents(environment).stream()
                    .anyMatch(agent -> agentId.equals(agent.getAgentId()) && version.equals(agent.getAgentVersion())
                            && agent.getDeploymentStatus() == READY);
        } catch (ServiceException e) {
            return true;
        }
    }

    private void handleDeploymentException(Exception e, String agentId, Integer version, Deployment.Environment environment) {
        deploymentListener.onDeploymentEvent(new DeploymentEvent(agentId, version, environment, ERROR));

        if (e instanceof ServiceException) {
            throwError(agentId, version, (ServiceException) e, "Error while deploying agent! (agentId=%s , version=%s)");
        } else {
            throw sneakyThrow(e);
        }
    }

    @Override
    public Response undeployAgent(Deployment.Environment environment, String agentId, Integer version, Boolean endAllActiveConversations,
                                  Boolean undeployThisAndAllPreviousAgentVersions) {
        RuntimeUtilities.checkNotNull(environment, "environment");
        RuntimeUtilities.checkNotNull(agentId, "agentId");
        RuntimeUtilities.checkNotNull(version, "version");

        // Undeploying takes an agent offline for everyone using it, which is a change
        // to the agent — EDIT, matching deploy. Without this any editor could take down
        // any colleague's live agent.
        resourceAccessGuard.requireAccess(agentId, AccessLevel.EDIT, "agent");

        // Every version this call takes out of service. None of them can be where a
        // conversation moves to: the undeploys run asynchronously, so while the loop
        // checks v5 the record for v6 — undeployed a moment ago in this same call —
        // may still say "deployed".
        final boolean thisAndAllPrevious = Boolean.TRUE.equals(undeployThisAndAllPreviousAgentVersions);
        if (thisAndAllPrevious) {
            // The range walks every version from `version` down to 1, one store read and
            // one undeploy task each. It used to walk whatever integer the caller sent, so
            // version=2147483647 tied up the request thread, the executor and the database
            // for billions of iterations and wrote an "undeployed" record for every
            // version that never existed. Versions are numbered 1..current, so the agent's
            // current version is the highest one there can be anything to undeploy.
            Response refusal = refuseVersionBeyondCurrent(environment, agentId, version);
            if (refusal != null) {
                return refusal;
            }
        } else if (version < 1) {
            // Versions start at 1. The loop below decrements an int, so at
            // Integer.MIN_VALUE `current--` wrapped to MAX_VALUE and the single-version
            // call never ended.
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(String.format("Version %d does not exist; agent versions start at 1", version))
                    .type(MediaType.TEXT_PLAIN).build();
        }
        final int highestUndeployed = version;
        final int lowestUndeployed = thisAndAllPrevious ? 1 : version;
        try {
            // Schedules belong to the agent, not to a version, and a fire starts on
            // whatever version is deployed. They used to be disabled by ANY undeploy —
            // so retiring v5 after deploying v6, the normal way to roll a version out,
            // silently switched every heartbeat of the agent off. Now only when this
            // call leaves no version of the agent deployed here.
            //
            // Uncertainty falls back to the old behaviour, deliberately. deployedVersions
            // swallows a failed lookup, so a failure can only SHRINK the set: an empty or
            // partial set makes this true and the schedules are disabled, exactly as every
            // undeploy did before. The alternative — keep them enabled when a lookup fails
            // — leaves heartbeats firing at an agent that may have no deployed version at
            // all, failing until they dead-letter. Keeping them enabled needs positive
            // evidence: another deployed version actually seen.
            final boolean agentLeavesEnvironment = deployedVersions(environment, agentId).stream()
                    .allMatch(deployed -> deployed >= lowestUndeployed && deployed <= highestUndeployed);
            // With undeployThisAndAllPreviousAgentVersions one failing version used to
            // abort the loop and leave every lower version deployed — and the caller with
            // a 500 that said nothing of the versions it never reached. Each version is
            // now attempted, and the failures and refusals are reported together at the
            // end. A single-version call has nothing to continue to, and fails as it
            // always did.
            final boolean continueOnFailure = lowestUndeployed < highestUndeployed;
            final List<String> failures = new ArrayList<>();
            final List<String> refusals = new ArrayList<>();
            for (int current = highestUndeployed; current >= lowestUndeployed; current--) {
                try {
                    Response refusal = undeployVersion(environment, agentId, current, lowestUndeployed, highestUndeployed,
                            Boolean.TRUE.equals(endAllActiveConversations), agentLeavesEnvironment);
                    if (refusal != null) {
                        if (!continueOnFailure) {
                            return refusal;
                        }
                        refusals.add(String.valueOf(refusal.getEntity()));
                    }
                } catch (Exception e) {
                    if (!continueOnFailure) {
                        throw e;
                    }
                    log.errorf(e, "Could not undeploy agent %s version %d — continuing with the lower versions", sanitize(agentId), current);
                    failures.add("version " + current + ": " + e.getLocalizedMessage());
                }
            }

            if (!failures.isEmpty()) {
                throw new IllegalStateException(String.format("Could not undeploy every version of agent %s (%s)%s", sanitize(agentId),
                        String.join("; ", failures), refusals.isEmpty() ? "" : " — and refused: " + String.join(" ", refusals)));
            }
            if (!refusals.isEmpty()) {
                return Response.status(Response.Status.CONFLICT).entity(String.join("\n", refusals)).type(MediaType.TEXT_PLAIN).build();
            }

            return Response.accepted().build();
        } catch (Exception e) {
            log.error(e.getLocalizedMessage(), e);
            throw new InternalServerErrorException(e.getLocalizedMessage(), e);
        }
    }

    /**
     * The refusal of a bulk undeploy that starts above the agent's current version,
     * or {@code null} when {@code version} is a version the agent has.
     */
    private Response refuseVersionBeyondCurrent(Deployment.Environment environment, String agentId, int version) {
        Integer currentVersion;
        // Whether the ceiling below is a version actually read, or only the highest one
        // a lookup happened to find.
        boolean ceilingIsAuthoritative = true;
        try {
            var currentId = documentDescriptorStore.getCurrentResourceId(agentId);
            currentVersion = currentId != null ? currentId.getVersion() : null;
        } catch (IResourceStore.ResourceNotFoundException e) {
            currentVersion = null;
        } catch (RuntimeException e) {
            log.errorf(e, "Could not read the current version of Agent %s", sanitize(agentId));
            throw new InternalServerErrorException("Could not read the current version of the agent", e);
        }
        if (currentVersion == null) {
            // The agent's documents are gone (deleted while still deployed): what is
            // left to undeploy is what is still deployed.
            var lookup = lookupDeployedVersions(environment, agentId);
            var deployed = lookup.versions();
            if (deployed.isEmpty() && !lookup.complete()) {
                // "None found" and "could not look" are different answers: a 404 here would
                // tell the operator the agent has nothing deployed while versions may still
                // be.
                throw new InternalServerErrorException("Could not read the deployed versions of Agent " + sanitize(agentId)
                        + "; retry once the deployment records are readable");
            }
            if (deployed.isEmpty()) {
                return Response.status(Response.Status.NOT_FOUND).entity("Agent " + sanitize(agentId) + " has no version to undeploy")
                        .type(MediaType.TEXT_PLAIN).build();
            }
            currentVersion = deployed.first();
            ceilingIsAuthoritative = lookup.complete();
        }
        if (version > currentVersion && !ceilingIsAuthoritative) {
            // A partial lookup can only have missed versions: the requested one may exist,
            // so this is the lookup's failure to report, not a 400 about the caller's
            // input.
            throw new InternalServerErrorException("Could not read every deployed version of Agent " + sanitize(agentId)
                    + "; retry once the deployment records are readable");
        }
        if (version < 1 || version > currentVersion) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(String.format("Agent %s has versions 1 to %d; version %d does not exist", sanitize(agentId), currentVersion,
                            version))
                    .type(MediaType.TEXT_PLAIN).build();
        }
        return null;
    }

    private List<ConversationStatus> openConversationsOf(String agentId, int version) throws Exception {
        var statuses = new ArrayList<ConversationStatus>();
        String after = null;
        while (true) {
            var batch = conversationMemoryStore.loadOpenConversationActivity(agentId, version, after, 500);
            if (batch.isEmpty()) {
                return statuses;
            }
            for (var activity : batch) {
                var status = new ConversationStatus();
                status.setConversationId(activity.conversationId());
                status.setAgentId(agentId);
                status.setAgentVersion(version);
                status.setConversationState(activity.conversationState());
                statuses.add(status);
            }
            after = batch.getLast().conversationId();
        }
    }

    /**
     * Undeploys one version: ends or refuses its open conversations as the caller
     * asked, then takes it out of service.
     *
     * @return {@code null} when the version was undeployed, or the 409 that refuses
     *         it because it still has open conversations
     */
    private Response undeployVersion(Deployment.Environment environment, String agentId, int version, int lowestUndeployed,
                                     int highestUndeployed, boolean endAllActiveConversations, boolean agentLeavesEnvironment)
            throws Exception {
        Long activeConversationCount = conversationMemoryStore.getActiveConversationCount(agentId, version);
        Integer successor = activeConversationCount > 0
                ? compatibleDeployedVersion(environment, agentId, version, lowestUndeployed, highestUndeployed)
                : null;
        if (successor != null) {
            // Nothing to end and nothing to refuse: these conversations move to the
            // compatible version on their next turn.
            log.infof("%d active conversation(s) of Agent %s v%d continue on compatible v%d", activeConversationCount, sanitize(agentId), version,
                    successor);
        } else if (activeConversationCount > 0) {
            if (endAllActiveConversations) {
                // Listed as a projection, never as full conversations, and without the
                // per-conversation descriptor read of the /active listing: ending needs only
                // the ids (the access check on the agent is the one undeploy already made).
                var activeConversations = openConversationsOf(agentId, version);
                // Ending continues past a failed conversation and reports it in
                // a 500; do not undeploy on top of conversations still open.
                var endResponse = restConversationStore.endActiveConversations(activeConversations,
                        IConversationService.END_REASON_AGENT_VERSION_RETIRED);
                if (endResponse != null && endResponse.getStatus() >= 300) {
                    throw new IllegalStateException(
                            String.format("Could not end every active conversation of agent %s (version %s) — not undeploying",
                                    sanitize(agentId), version));
                }
            } else {
                var message = getConflictExplanations(agentId, version, activeConversationCount);
                return Response.status(Response.Status.CONFLICT).entity(message).type(MediaType.TEXT_PLAIN).build();
            }
        }

        undeploy(environment, agentId, version, agentLeavesEnvironment);
        log.info(String.format("Successfully undeployed Agent (agentId=%s, agentVersion=%s, environment=%s)", sanitize(agentId), version,
                environment));
        return null;
    }

    /**
     * A deployed version outside {@code [lowestUndeployed, highestUndeployed]} with
     * the same compatibility generation as {@code version} — somewhere its
     * conversations can move — or {@code null} when there is none.
     * <p>
     * "Deployed" is the union of the deployment records, which every node follows,
     * and this node's own registry, which also holds deployments made with
     * {@code autoDeploy=false} that are never recorded. Anything that cannot be
     * read answers {@code null}: the undeploy then behaves as it always did — 409,
     * or end the conversations — rather than stranding them on a version that is
     * gone.
     */
    Integer compatibleDeployedVersion(Deployment.Environment environment, String agentId, int version, int lowestUndeployed,
                                      int highestUndeployed) {
        Integer generation = generationOf(agentId, version);
        if (generation == null) {
            return null;
        }
        for (Integer other : deployedVersions(environment, agentId)) {
            if ((other < lowestUndeployed || other > highestUndeployed) && generation.equals(generationOf(agentId, other))) {
                return other;
            }
        }
        return null;
    }

    /**
     * Every deployed version of the agent in {@code environment}, highest first.
     */
    private SortedSet<Integer> deployedVersions(Deployment.Environment environment, String agentId) {
        return lookupDeployedVersions(environment, agentId).versions();
    }

    /**
     * The deployed versions found, and whether both lookups answered (an empty set
     * is only "none" when they did).
     */
    private record DeployedVersions(SortedSet<Integer> versions, boolean complete) {
    }

    private DeployedVersions lookupDeployedVersions(Deployment.Environment environment, String agentId) {
        SortedSet<Integer> versions = new TreeSet<>(Comparator.reverseOrder());
        boolean complete = true;
        try {
            for (DeploymentInfo info : deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)) {
                if (agentId.equals(info.getAgentId()) && info.getEnvironment() == environment && info.getAgentVersion() != null) {
                    versions.add(info.getAgentVersion());
                }
            }
        } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
            complete = false;
            log.warnf("Could not read the deployment records of Agent %s: %s", sanitize(agentId), sanitize(e.getMessage()));
        }
        try {
            for (IAgent agent : agentFactory.getAllDeployedAgents(environment)) {
                if (agentId.equals(agent.getAgentId()) && agent.getDeploymentStatus() == READY && agent.getAgentVersion() != null) {
                    versions.add(agent.getAgentVersion());
                }
            }
        } catch (ServiceException | RuntimeException e) {
            complete = false;
            log.warnf("Could not list the running versions of Agent %s: %s", sanitize(agentId), sanitize(e.getMessage()));
        }
        return new DeployedVersions(versions, complete);
    }

    /**
     * The version's compatibility generation, or {@code null} when it has none or
     * cannot be read.
     */
    private Integer generationOf(String agentId, Integer version) {
        try {
            var configuration = agentStore.read(agentId, version);
            return configuration != null ? configuration.getCompatibilityGeneration() : null;
        } catch (IResourceStore.ResourceNotFoundException | IResourceStore.ResourceStoreException | RuntimeException e) {
            log.debugf("No compatibility generation for Agent %s v%s: %s", sanitize(agentId), version, sanitize(e.getMessage()));
            return null;
        }
    }

    @Override
    public Response upgradeConversations(Deployment.Environment environment, String agentId, Boolean dryRun, List<Integer> fromVersions,
                                         Integer limit, String after) {
        RuntimeUtilities.checkNotNull(environment, "environment");
        RuntimeUtilities.checkNotNull(agentId, "agentId");
        // Moving other people's running conversations onto a version is the counterpart
        // of ending them on undeploy, which takes EDIT. The dry run needs it too: its
        // counts describe the agent's conversations.
        resourceAccessGuard.requireAccess(agentId, AccessLevel.EDIT, "agent");
        if (conversationUpgradeService == null) {
            throw new InternalServerErrorException("The conversation upgrade service is not available");
        }
        try {
            // dryRun defaults to TRUE at the endpoint; a caller passing an explicit null
            // (the MCP tool, a test) gets the same safe default.
            var report = conversationUpgradeService.upgrade(environment, agentId, fromVersions, dryRun == null || dryRun, limit, after);
            return Response.ok(report, MediaType.APPLICATION_JSON).build();
        } catch (ConversationUpgradeService.UpgradeRefusedException e) {
            var status = switch (e.kind()) {
                case INVALID -> Response.Status.BAD_REQUEST;
                case NOT_FOUND -> Response.Status.NOT_FOUND;
                case CONFLICT -> Response.Status.CONFLICT;
            };
            return Response.status(status).entity(e.getMessage()).type(MediaType.TEXT_PLAIN).build();
        } catch (RuntimeException e) {
            log.error(e.getLocalizedMessage(), e);
            throw new InternalServerErrorException("Could not upgrade the conversations of agent " + sanitize(agentId)
                    + ". Check the server log for details.", e);
        }
    }

    @Override
    public DeploymentImpact getDeploymentImpact(Deployment.Environment environment, String agentId, Integer version) {
        RuntimeUtilities.checkNotNull(environment, "environment");
        RuntimeUtilities.checkNotNull(agentId, "agentId");
        RuntimeUtilities.checkNotNull(version, "version");
        // Conversation counts are an operator's view of the agent: the same EDIT the
        // undeploy that ends them takes.
        resourceAccessGuard.requireAccess(agentId, AccessLevel.EDIT, "agent");
        requireAgentExists(agentId, version);

        Integer generation = generationOf(agentId, version);
        List<DeploymentImpact.VersionImpact> impacts = new ArrayList<>();
        for (Integer deployed : deployedVersions(environment, agentId)) {
            if (deployed.equals(version)) {
                continue;
            }
            Integer deployedGeneration = generationOf(agentId, deployed);
            Long active = conversationMemoryStore.getActiveConversationCount(agentId, deployed);
            impacts.add(new DeploymentImpact.VersionImpact(deployed, deployedGeneration, active != null ? active : 0L,
                    outcomeFor(generation, version, deployedGeneration, deployed)));
        }
        return new DeploymentImpact(agentId, version, generation, impacts);
    }

    /**
     * The one rule for version following: conversations on {@code deployed} move to
     * {@code version} when both carry the same generation and {@code deployed} is
     * older. Shared by the impact of an existing version and the preview of one
     * about to be written, so the two cannot disagree.
     */
    private static DeploymentImpact.Outcome outcomeFor(Integer generation, int version, Integer deployedGeneration, int deployed) {
        boolean follows = generation != null && generation.equals(deployedGeneration) && deployed < version;
        return follows ? DeploymentImpact.Outcome.FOLLOW : DeploymentImpact.Outcome.STAY;
    }

    @Override
    public PromotionImpact previewNextVersion(String agentId) {
        RuntimeUtilities.checkNotNull(agentId, "agentId");
        // Conversation counts are an operator's view of the agent — the same EDIT
        // the write being previewed takes. A caller without it gets no counts rather
        // than a refusal: the preview itself stays available to them.
        if (!resourceAccessGuard.hasAccess(agentId, AccessLevel.EDIT)) {
            return null;
        }
        int currentVersion;
        AgentConfiguration current;
        try {
            currentVersion = documentDescriptorStore.getCurrentResourceId(agentId).getVersion();
            current = agentStore.read(agentId, currentVersion);
        } catch (IResourceStore.ResourceNotFoundException | IResourceStore.ResourceStoreException | RuntimeException e) {
            log.debugf("No promotion impact for Agent %s: %s", sanitize(agentId), sanitize(e.getMessage()));
            return null;
        }
        Integer currentGeneration = current != null ? current.getCompatibilityGeneration() : null;
        // The same rule AgentStore applies on the write, so the preview cannot promise
        // a generation the save will not produce.
        int generationIfCompatible = AgentStore.nextCompatibilityGeneration(current, true);
        int generationIfBreaking = AgentStore.nextCompatibilityGeneration(current, false);

        // Counted by what a conversation is, not by the version it last ran on: it
        // follows the newest ready version of its OWN generation, so after a few
        // compatible saves many idle conversations are stored on versions that are no
        // longer deployed, and a count per deployed version would leave them out. One
        // grouped count, never the conversations.
        Map<Integer, Long> byGeneration;
        try {
            byGeneration = conversationMemoryStore.getActiveConversationCountsByGeneration(agentId);
        } catch (RuntimeException e) {
            // The counts are a courtesy on the preview, not part of it: without them the
            // preview still answers, just with no conversation impact.
            log.debugf("No promotion impact for Agent %s: %s", sanitize(agentId), sanitize(e.getMessage()));
            return null;
        }
        boolean startsNewChain = currentGeneration == null;
        List<PromotionImpact.GenerationCount> generations = new ArrayList<>();
        long total = 0;
        long following = 0;
        for (Map.Entry<Integer, Long> entry : byGeneration.entrySet()) {
            long active = entry.getValue() != null ? entry.getValue() : 0L;
            // A version without a generation has no chain to continue, so nothing follows
            // it; and a conversation without one never follows anything.
            boolean follows = !startsNewChain && entry.getKey() != null && entry.getKey() == generationIfCompatible;
            total += active;
            if (follows) {
                following += active;
            }
            generations.add(new PromotionImpact.GenerationCount(entry.getKey(), active, follows));
        }
        // Newest generation first, conversations without one last.
        generations.sort(Comparator.comparing(PromotionImpact.GenerationCount::generation, Comparator.nullsFirst(Comparator.<Integer>naturalOrder()))
                .reversed());
        return new PromotionImpact(currentVersion, currentGeneration, generationIfCompatible, generationIfBreaking, startsNewChain,
                total, following, generations);
    }

    private static String getConflictExplanations(String agentId, Integer version, Long activeConversationCount) {
        var message = """
                %s active (thus not ENDED) conversation(s) going on with this agent!\

                Check GET /conversationstore/conversations/active/%s?agentVersion=%s \
                to see active conversations and end conversations with \
                POST /conversationstore/conversations/end , \
                providing the list you receive with GET\

                In order to end all active conversations, the query param 'endAllActiveConversations' \
                can be set to true.""";
        message = String.format(message, activeConversationCount, agentId, version);
        return message;
    }

    private void undeploy(Deployment.Environment environment, String agentId, Integer version, boolean disableSchedules) {
        Callable<Void> undeployAgentCallable = () -> {
            try {
                // The record first, the registry second. The deployment sweep reads the
                // registry and then the records, and deploys what is recorded deployed
                // but not served; with the registry dropped first, a sweep whose two
                // reads both fell between the drop and the record write deployed the
                // agent again, and on a single node it then stayed served under an
                // undeployed record until a restart.
                boolean wasRecordedDeployed = recordedDeployed(environment, agentId, version);
                deploymentStore.setDeploymentInfo(environment.toString(), agentId, version, DeploymentInfo.DeploymentStatus.undeployed);
                try {
                    agentFactory.undeployAgent(environment, agentId, version);
                } catch (RuntimeException e) {
                    // Still served: put the record back, or it says undeployed for an agent
                    // that answers — which nothing reconciles on a single node.
                    if (wasRecordedDeployed) {
                        restoreDeployedRecord(environment, agentId, version);
                    }
                    throw e;
                }

                // Lifecycle hook: auto-disable the agent's schedules once no version of
                // it is left to run them — see undeployAgent.
                if (disableSchedules) {
                    disableSchedulesForAgent(environment, agentId);
                }
                discardRetiredSigningKeys(agentId);
                unrecordedDeployments.lookAt(agentId);
            } catch (Exception e) {
                log.error(e.getLocalizedMessage(), e);
                throw new InternalServerErrorException(e.getLocalizedMessage(), e);
            }

            return null;
        };

        runtime.submitCallable(undeployAgentCallable, ThreadContext.getResources());
    }

    /**
     * Lifecycle hook: a superseded signing key stays in the vault while a deployed
     * version of the agent still signs with it, and which versions are deployed has
     * just changed. Never fails the deployment it follows (see
     * {@link RetiredSigningKeys#discardUnused}).
     */
    private void discardRetiredSigningKeys(String agentId) {
        if (retiredSigningKeys != null) {
            retiredSigningKeys.discardUnused(agentId);
        }
    }

    /**
     * Whether the record of this version says deployed. A read that fails answers
     * false: the undeploy goes ahead, and only the compensation for a failed
     * registry removal is skipped.
     */
    private boolean recordedDeployed(Deployment.Environment environment, String agentId, Integer version) {
        try {
            DeploymentInfo info = deploymentStore.getDeploymentInfo(environment.toString(), agentId, version);
            return info != null && info.getDeploymentStatus() == DeploymentInfo.DeploymentStatus.deployed;
        } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
            log.debugf("Could not read the deployment record of Agent %s v%d before undeploying it: %s", sanitize(agentId), version,
                    sanitize(e.getMessage()));
            return false;
        }
    }

    private void restoreDeployedRecord(Deployment.Environment environment, String agentId, Integer version) {
        try {
            deploymentStore.setDeploymentInfo(environment.toString(), agentId, version, DeploymentInfo.DeploymentStatus.deployed);
        } catch (RuntimeException e) {
            log.errorf("Agent %s v%d is still deployed in %s, but its deployment record now says undeployed: %s", sanitize(agentId), version,
                    environment, sanitize(e.getMessage()));
        }
    }

    @Override
    public Response getDeploymentStatus(Deployment.Environment environment, String agentId, Integer version, String format) {
        RuntimeUtilities.checkNotNull(environment, "environment");
        RuntimeUtilities.checkNotNull(agentId, "agentId");
        RuntimeUtilities.checkNotNull(version, "version");
        // The single-agent twin of getDeploymentStatuses, which lists only agents the
        // caller may USE. It had no check at all, so with workspaces enforced any
        // editor could probe whether — and which versions of — another team's agents
        // are deployed.
        resourceAccessGuard.requireUseAccess(agentId, "agent");

        IAgent deployed = deployedAgent(environment, agentId, version);
        String status = (deployed != null ? deployed.getDeploymentStatus() : NOT_FOUND).toString();

        if ("text".equalsIgnoreCase(format)) {
            return Response.ok(status, MediaType.TEXT_PLAIN).build();
        }

        var body = new LinkedHashMap<String, Object>();
        body.put("status", status);
        // The failure names secrets (never values) and the agent's grant situation, so
        // it goes only to someone who may edit, and so deploy, the agent. The endpoint
        // itself needs only USE on the agent (checked above).
        if (deployed != null && deployed.getDeploymentStatus() == ERROR && deployed.getDeploymentFailure() != null) {
            DeploymentFailure failure = deployed.getDeploymentFailure();
            if ("detailed".equalsIgnoreCase(format) && resourceAccessGuard.hasAccess(agentId, AccessLevel.EDIT)) {
                body.put("failure", failure);
            } else {
                // Everyone who may use the agent learns why it is not ready: the reason
                // code and its fixed message. Secret names and the grant fix stay behind
                // format=detailed for those who may edit it.
                // A grant failure's own message names the secrets, so it is replaced.
                String message = failure.isGrantMissing()
                        ? "This agent names a vault secret it has not been granted. Someone who may edit the agent can see which "
                                + "(deployment status with format=detailed)."
                        : failure.message();
                body.put("failure", new DeploymentFailure(failure.code(), message, null, null));
            }
        }
        return Response.ok(body, MediaType.APPLICATION_JSON).build();
    }

    @Override
    public DeploymentPreflight preflightDeployment(Deployment.Environment environment, String agentId, Integer version) {
        RuntimeUtilities.checkNotNull(environment, "environment");
        RuntimeUtilities.checkNotNull(agentId, "agentId");
        RuntimeUtilities.checkNotNull(version, "version");
        // EDIT, like the deploy it previews: the answer describes the agent's grants.
        resourceAccessGuard.requireAccess(agentId, AccessLevel.EDIT, "agent");
        requireAgentExists(agentId, version);

        List<DeploymentPreflight.Notice> notices = deploymentNotices(agentId, version);
        boolean permitted = notices.stream().noneMatch(DeploymentPreflight.Notice::blocking);
        if (vaultGrantGate == null) {
            return new DeploymentPreflight(agentId, version, VaultGrantGate.Mode.OFF.name(), false, permitted, List.of(), notices);
        }
        VaultGrantGate.GrantCheck check = vaultGrantGate.check(agentId, version);
        boolean admin = resourceAccessGuard.isAdmin();
        List<DeploymentPreflight.GrantIssue> issues = new ArrayList<>();
        for (String reference : check.ungranted()) {
            var parsed = VaultGrantGate.parseVaultReference(reference);
            var grant = parsed != null ? vaultGrantGate.grantOf(reference) : null;
            List<String> allowed = grant != null ? grant.allowedAgents() : null;
            issues.add(new DeploymentPreflight.GrantIssue(parsed != null ? parsed.tenantId() : null, parsed != null ? parsed.keyName() : null,
                    reference, false, allowed != null ? allowed.size() : null, admin && allowed != null ? List.copyOf(allowed) : null));
        }
        return new DeploymentPreflight(agentId, version, check.mode().name(), check.checked(), !check.blocked() && permitted, issues,
                notices);
    }

    /** Stable code of the notice for a deploy this caller would be refused. */
    static final String DEPLOY_NOT_PERMITTED = "DEPLOY_NOT_PERMITTED";

    /**
     * What a deploy would be refused for, for this caller, and what it would go
     * through with but not do as its author expects — asked without deploying, so
     * the person hears it in the editor rather than from a chat that fails.
     */
    private List<DeploymentPreflight.Notice> deploymentNotices(String agentId, Integer version) {
        List<DeploymentPreflight.Notice> notices = new ArrayList<>();
        if (spaceReferenceGuard != null) {
            try {
                spaceReferenceGuard.requireMayDeploy(agentId, version);
            } catch (ForbiddenException e) {
                notices.add(new DeploymentPreflight.Notice(DEPLOY_NOT_PERMITTED, true, e.getMessage()));
            }
        }
        notices.addAll(approvalNotices(agentId, version));
        return notices;
    }

    /**
     * The approvals this version does not have yet. It deploys without them; what
     * they are for is not used until they are given.
     */
    private List<DeploymentPreflight.Notice> approvalNotices(String agentId, Integer version) {
        List<DeploymentPreflight.Notice> notices = new ArrayList<>();
        String approval = personalAccountNotice(agentId, version);
        if (approval != null) {
            notices.add(new DeploymentPreflight.Notice(PersonalAccountAgents.NEEDS_APPROVAL, false, approval));
        }
        if (knowledgeBaseApprovals != null) {
            notices.addAll(knowledgeBaseApprovals.notices(agentId, version));
        }
        return notices;
    }

    /**
     * Says which personal knowledge bases an agent version names and is not
     * approved for by their owner. Null in tests built by hand, where nothing is
     * said.
     */
    @Inject
    KnowledgeBaseApprovals knowledgeBaseApprovals;

    /**
     * Says which of an agent's connections carry people's own accounts and whether
     * the version may use them. Field-injected for the same reason as
     * {@link #vaultGrantGate}; null in tests built by hand, where nothing is said.
     */
    @Inject
    PersonalAccountAgents personalAccountAgents;

    /**
     * The sentence for an agent version that names personal-account connections it
     * may not use until an administrator approves it, or null. A warning only: the
     * deploy goes through, and everything else in the agent works. Never fails a
     * deploy or a preflight — what cannot be read here is refused where it matters,
     * when the connection is resolved.
     */
    private String personalAccountNotice(String agentId, Integer version) {
        if (personalAccountAgents == null) {
            return null;
        }
        try {
            PersonalAccountAgents.Assessment assessment = personalAccountAgents.assess(agentId, version);
            return assessment.needsApproval() ? assessment.message() : null;
        } catch (RuntimeException e) {
            log.debugf("Could not tell whether agent %s v%s uses personal accounts: %s", sanitize(agentId), version, sanitize(e.getMessage()));
            return null;
        }
    }

    /**
     * The caller's view of the deployed-agent set: only the agents they may
     * {@link AccessLevel#USE}, each descriptor redacted for them.
     * <p>
     * This backs {@code GET /administration/{env}/deploymentstatus} and,
     * in-process, the MCP {@code list_agents} and {@code discover_agents} tools —
     * all of them reachable by a viewer. It used to serialise every deployed
     * agent's raw descriptor, grant list and access index included, which is the
     * audience of a private share disclosed to anybody who asked, and with
     * workspaces enforced it listed agents the caller could not even start a
     * conversation with.
     * <p>
     * Redaction applies with workspaces off as well: the grant list is recorded
     * whenever authentication is on, and
     * {@link ResourceAccessGuard#redactUnlessOwner} answers the owner-or-admin
     * question structurally in that state. Engine code that needs the full set
     * reads {@link #readAllDeploymentStatuses} instead.
     */
    @Override
    public List<AgentDeploymentStatus> getDeploymentStatuses(Deployment.Environment environment) {
        List<AgentDeploymentStatus> visible = new LinkedList<>();
        for (AgentDeploymentStatus status : readAllDeploymentStatuses(environment)) {
            // Decided against the CURRENT descriptor, not the deployed version's: sharing
            // writes land on the current version, so an older one can carry a previous
            // era's owner and grants.
            AccessLevel level = resourceAccessGuard.currentLevel(status.getAgentId());
            if (level == null || !level.includes(AccessLevel.USE)) {
                continue;
            }
            resourceAccessGuard.redactUnlessOwner(status.getDescriptor(), level);
            visible.add(status);
        }
        return visible;
    }

    @Override
    public List<AgentDeploymentStatus> readAllDeploymentStatuses(Deployment.Environment environment) {
        RuntimeUtilities.checkNotNull(environment, "environment");

        try {
            return deploymentStatusesOf(environment, agentFactory.getAllLatestAgents(environment));
        } catch (ServiceException | IResourceStore.ResourceStoreException | IResourceStore.ResourceNotFoundException e) {
            throw new InternalServerErrorException(e.getLocalizedMessage(), e);
        }
    }

    @Override
    public List<AgentDeploymentStatus> readServingDeployments(Deployment.Environment environment) {
        RuntimeUtilities.checkNotNull(environment, "environment");

        try {
            Map<String, IAgent> serving = new LinkedHashMap<>();
            for (IAgent agent : agentFactory.getAllDeployedAgents(environment)) {
                if (agent.getDeploymentStatus() == READY) {
                    serving.merge(agent.getAgentId(), agent, (a, b) -> a.getAgentVersion() >= b.getAgentVersion() ? a : b);
                }
            }
            return deploymentStatusesOf(environment, serving.values());
        } catch (ServiceException | IResourceStore.ResourceStoreException | IResourceStore.ResourceNotFoundException e) {
            throw new InternalServerErrorException(e.getLocalizedMessage(), e);
        }
    }

    /** The statuses of {@code agents}, newest first, with their descriptors. */
    private List<AgentDeploymentStatus> deploymentStatusesOf(Deployment.Environment environment, Collection<IAgent> agents)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        List<AgentDeploymentStatus> agentDeploymentStatuses = new LinkedList<>();
        for (IAgent latestAgent : agents) {
            var agentId = latestAgent.getAgentId();
            var agentVersion = latestAgent.getAgentVersion();
            var documentDescriptor = documentDescriptorStore.readDescriptor(agentId, agentVersion);
            var deploymentStatus = new AgentDeploymentStatus(environment, agentId, agentVersion, latestAgent.getDeploymentStatus(),
                    documentDescriptor);
            deploymentStatus.setWarnings(latestAgent.getDeploymentWarnings());
            agentDeploymentStatuses.add(deploymentStatus);
        }

        agentDeploymentStatuses.sort(Comparator.comparing(o -> o.getDescriptor().getLastModifiedOn()));
        Collections.reverse(agentDeploymentStatuses);

        return agentDeploymentStatuses;
    }

    private Status checkDeploymentStatus(Deployment.Environment environment, String agentId, Integer version) {
        IAgent agent = deployedAgent(environment, agentId, version);
        return agent != null ? agent.getDeploymentStatus() : NOT_FOUND;
    }

    /**
     * The registry entry for this version, carrying status and failure, or null.
     */
    private IAgent deployedAgent(Deployment.Environment environment, String agentId, Integer version) {
        try {
            return agentFactory.getAgent(environment, agentId, version);
        } catch (ServiceException e) {
            throwError(agentId, version, e, "Error while deploying agent! (agentId=%s , version=%s)");
            return null;
        }
    }

    private Status throwError(String agentId, Integer version, ServiceException e, String message) {
        message = String.format(message, sanitize(agentId), version);
        log.error(message, e);
        throw sneakyThrow(e);
    }

    // --- Schedule Lifecycle Hooks ---

    /**
     * Re-enables the schedules {@link #disableSchedulesForAgent} switched off —
     * those marked {@code disabledReason=agent-undeployed} — and nothing else. It
     * used to re-enable every disabled schedule of the agent on every deploy,
     * including a no-op redeploy, so a schedule a user had deliberately switched
     * off (or one disabled because its creator lost access) came back on its own.
     * <p>
     * Only the schedules that fire in {@code environment}: a deploy to {@code test}
     * says nothing about whether {@code production} can run its schedules again.
     * And never a one-shot that has already fired: it finished while the agent was
     * away and kept the undeploy's reason, so re-arming it would run it a second
     * time.
     */
    private void enableSchedulesForAgent(Deployment.Environment environment, String agentId) {
        try {
            var schedules = scheduleStore.readSchedulesByAgentId(agentId);
            for (var schedule : schedules) {
                if (!schedule.isEnabled() && ScheduleConfiguration.DISABLED_BY_UNDEPLOY.equals(schedule.getDisabledReason())
                        && firesIn(schedule, environment) && !isSpentOneShot(schedule)) {
                    var nextFire = schedule.getNextFire() != null ? schedule.getNextFire() : Instant.now();
                    scheduleStore.setScheduleEnabled(schedule.getId(), true, nextFire);
                    log.infof("[SCHEDULE] Auto-enabled schedule '%s' (id=%s) on Agent %s deploy", sanitize(schedule.getName()),
                            sanitize(schedule.getId()), sanitize(agentId));
                }
            }
        } catch (Exception e) {
            log.warnf(e, "[SCHEDULE] Failed to auto-enable schedules for Agent %s (non-fatal)", sanitize(agentId));
        }
    }

    /**
     * Switches the agent's schedules off while it is undeployed, marking each
     * {@code disabledReason=agent-undeployed} so the next deploy restores exactly
     * these. HITL approval timeouts are left armed: they belong to a waiting
     * conversation, not to the agent's cadence, and a timeout that falls due while
     * the agent is away is re-armed until it is back (SchedulePollerService).
     * Disabling one here and re-enabling it on redeploy used to fire it at once,
     * ahead of its due time.
     * <p>
     * Only the schedules that fire in {@code environment}, the one the agent just
     * left: its schedules for an environment it is still deployed in keep running.
     */
    private void disableSchedulesForAgent(Deployment.Environment environment, String agentId) {
        try {
            var schedules = scheduleStore.readSchedulesByAgentId(agentId);
            for (var schedule : schedules) {
                if (schedule.isEnabled() && !HitlSchedules.isHitlTimeout(schedule.getMetadata()) && firesIn(schedule, environment)) {
                    scheduleStore.setScheduleEnabled(schedule.getId(), false, null, ScheduleConfiguration.DISABLED_BY_UNDEPLOY);
                    log.infof("[SCHEDULE] Auto-disabled schedule '%s' (id=%s) on Agent %s undeploy", sanitize(schedule.getName()),
                            sanitize(schedule.getId()), sanitize(agentId));
                }
            }
        } catch (Exception e) {
            log.warnf(e, "[SCHEDULE] Failed to auto-disable schedules for Agent %s (non-fatal)", sanitize(agentId));
        }
    }

    /** Whether the schedule fires in {@code environment} (none set: production). */
    private static boolean firesIn(ScheduleConfiguration schedule, Deployment.Environment environment) {
        return ScheduleConfiguration.resolveEnvironment(schedule.getEnvironment()) == environment;
    }

    /**
     * A one-shot that has run: completing it cleared {@code nextFire} and left
     * {@code lastFired}. A recurring schedule always has a next fire, and a
     * schedule that never fired has no last one.
     */
    private static boolean isSpentOneShot(ScheduleConfiguration schedule) {
        return schedule.getNextFire() == null && schedule.getLastFired() != null;
    }
}
