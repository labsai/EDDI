/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.runtime.ConversationQueueRefusedException;
import ai.labs.eddi.engine.memory.RestrictedTaskErrors;
import ai.labs.eddi.configs.hitl.HitlTimeoutPolicy;
import ai.labs.eddi.configs.agents.AgentConfigurationCache;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.engine.hitl.review.HitlReviewDetails;
import ai.labs.eddi.datastore.ConnectionWaitTimeouts;
import ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IConversationService.*;
import ai.labs.eddi.engine.exception.IllegalArgumentExceptionMapper;
import ai.labs.eddi.engine.exception.InputTooLargeExceptionMapper;
import ai.labs.eddi.engine.gdpr.ProcessingRestrictedException;
import ai.labs.eddi.engine.gdpr.ProcessingRestrictionUnavailableException;
import ai.labs.eddi.engine.gdpr.ProcessingRestrictionUnavailableExceptionMapper;
import ai.labs.eddi.engine.hitl.HitlAccessGuard;
import ai.labs.eddi.engine.hitl.HitlPlanHash;
import ai.labs.eddi.engine.hitl.HitlToolCallPreview;
import ai.labs.eddi.engine.hitl.context.ApprovalContextViews;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.api.IRestAgentEngine;
import ai.labs.eddi.engine.lifecycle.exceptions.AgentConfigurationRefusal;
import ai.labs.eddi.engine.lifecycle.exceptions.AgentStartFailure;
import ai.labs.eddi.engine.lifecycle.model.ControlSignal;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.memory.ConversationTooLargeException;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.model.PendingApprovalSummary;
import ai.labs.eddi.engine.memory.ConversationLogGenerator;
import ai.labs.eddi.engine.memory.ConversationMemoryTail;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.sanitize.JsonArgumentRedactor;
import ai.labs.eddi.secrets.sanitize.SecretRedactionFilter;
import ai.labs.eddi.secrets.sanitize.UriRedactor;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ConversationStepSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.WorkflowRunSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ResultSnapshot;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch.PendingToolCall;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.model.TurnError;
import ai.labs.eddi.engine.security.ClientContextGuard;
import ai.labs.eddi.engine.security.ConfigurationDetailAudience;
import ai.labs.eddi.engine.security.ConversationAccessGuard;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.engine.security.ReservedPrincipals;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.tenancy.QuotaAccountingUnavailableException;
import ai.labs.eddi.engine.tenancy.QuotaExceededException;
import ai.labs.eddi.engine.tenancy.rest.QuotaAccountingUnavailableExceptionMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.security.identity.SecurityIdentity;
import io.smallrye.common.annotation.RunOnVirtualThread;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalRefusedException;
import io.quarkus.security.ForbiddenException;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.container.AsyncResponse;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import static ai.labs.eddi.engine.exception.SneakyThrow.sneakyThrow;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static ai.labs.eddi.engine.internal.RestAgentManagement.KEY_LANG;
import static ai.labs.eddi.engine.model.Context.ContextType.string;
import static ai.labs.eddi.utils.RuntimeUtilities.isNullOrEmpty;
import static ai.labs.eddi.utils.RuntimeUtilities.checkNotNull;
import static jakarta.ws.rs.core.MediaType.TEXT_PLAIN;

/**
 * Thin REST adapter — delegates all business logic to
 * {@link IConversationService}. v6: simplified paths — conversation-scoped
 * operations use only conversationId.
 */
@ApplicationScoped
@OrgBound
public class RestAgentEngine implements IRestAgentEngine {

    private final IConversationService conversationService;
    private final IConversationMemoryStore conversationMemoryStore;
    private final SecurityIdentity identity;
    private final OwnershipValidator ownershipValidator;
    private final ConversationAccessGuard conversationAccessGuard;
    private final ResourceAccessGuard resourceAccessGuard;
    private final HitlAccessGuard hitlAccessGuard;
    private final IHitlToolJournalStore hitlToolJournalStore;
    private final AgentDisplayNameResolver agentDisplayNameResolver;
    private final int agentTimeout;

    private static final Logger LOGGER = Logger.getLogger(RestAgentEngine.class);

    /** Mirrors QuotaExceededExceptionMapper; jakarta.ws.rs has no 429 constant. */
    private static final int TOO_MANY_REQUESTS = 429;

    /**
     * Removes the engine-reserved keys from client-supplied context. Field-injected
     * with the strict default so directly constructed unit tests keep it non-null
     * (CDI overwrites it with the configured bean in production).
     */
    @Inject
    ClientContextGuard clientContextGuard = ClientContextGuard.strict();

    /**
     * Reads {@code X-EDDI-Turn-Deadline-Ms}. Field-injected and nullable for the
     * same reason as the guard above: directly constructed unit tests have no
     * request to read it from.
     */
    @Inject
    TurnDeadlineHeaderReader turnDeadlineHeaderReader;

    /**
     * Reads {@code Idempotency-Key} / {@code X-EDDI-Request-Id}; nullable in unit
     * tests for the same reason.
     */
    @Inject
    IdempotencyKeyHeaderReader idempotencyKeyHeaderReader;

    /**
     * Reads {@code X-EDDI-Client} for the HITL audit channel; nullable in unit
     * tests.
     */
    @Inject
    HitlClientChannelReader hitlClientChannelReader;

    /**
     * The pinned agent config for approval-status review fields; nullable in unit
     * tests.
     */
    @Inject
    AgentConfigurationCache agentConfigurationCache;

    /**
     * The HITL config of the agent version the paused conversation is pinned to, or
     * null when it cannot be read — the review fields then fall back to their
     * defaults (derived category, built-in reason codes, no editable draft).
     */
    private AgentConfiguration.HitlConfig pinnedHitlConfig(ConversationMemorySnapshot snapshot) {
        if (agentConfigurationCache == null || snapshot == null || snapshot.getAgentId() == null || snapshot.getAgentVersion() == null) {
            return null;
        }
        try {
            AgentConfiguration config = agentConfigurationCache.read(snapshot.getAgentId(), snapshot.getAgentVersion());
            return config != null ? config.getHitlConfig() : null;
        } catch (Exception e) {
            LOGGER.debugf("Review details of %s fall back to defaults: %s", sanitize(snapshot.getAgentId()), e.getMessage());
            return null;
        }
    }

    /**
     * Counts turns refused because their caller had already timed out; nullable in
     * unit tests.
     */
    @Inject
    MeterRegistry meterRegistry;

    @Inject
    public RestAgentEngine(IConversationService conversationService,
            IConversationMemoryStore conversationMemoryStore,
            SecurityIdentity identity,
            OwnershipValidator ownershipValidator,
            ConversationAccessGuard conversationAccessGuard,
            ResourceAccessGuard resourceAccessGuard,
            HitlAccessGuard hitlAccessGuard,
            IHitlToolJournalStore hitlToolJournalStore,
            AgentDisplayNameResolver agentDisplayNameResolver,
            @ConfigProperty(name = "systemRuntime.agentTimeoutInSeconds") int agentTimeout) {
        this.conversationService = conversationService;
        this.conversationMemoryStore = conversationMemoryStore;
        this.identity = identity;
        this.ownershipValidator = ownershipValidator;
        this.conversationAccessGuard = conversationAccessGuard;
        this.resourceAccessGuard = resourceAccessGuard;
        this.hitlAccessGuard = hitlAccessGuard;
        this.hitlToolJournalStore = hitlToolJournalStore;
        this.agentDisplayNameResolver = agentDisplayNameResolver;
        this.agentTimeout = agentTimeout;
    }

    @Override
    public Response startConversation(String agentId, Environment environment, String userId) {
        return startConversationWithContext(agentId, environment, userId, Collections.emptyMap());
    }

    @Override
    public Response startConversationWithContext(String agentId, Environment environment, String userId, Map<String, Context> context) {
        // As on say(): a start that is going to be refused for capacity must not first
        // spend the access check, the GDPR read and the agent lookup. Under a burst
        // every
        // refused client comes back after Retry-After, so that work repeats per refusal
        // and takes the CPU the admitted turns need. admitTurn stays the real check.
        conversationService.refuseIfAtCapacity("(new conversation of agent " + agentId + ")");
        requireTypedContext(context);
        clientContextGuard.requireWithinLimits(context);
        try {
            // USE, not VIEW: talking to an agent is not reading how it was built. Checked
            // here rather than in ConversationService, because the system-initiated starts
            // (group members, schedule fires, sub-agents, Slack, A2A) legitimately run with
            // no interactive caller and must not be gated on one.
            resourceAccessGuard.requireAgentUseAccess(agentId);
            String resolvedUserId = ownershipValidator.validateAndResolveUserId(identity, userId);
            var result = conversationService.startConversation(environment, agentId, resolvedUserId, clientContextGuard.strip(context));
            return Response.created(result.conversationUri()).build();
        } catch (ProcessingRestrictedException e) {
            LOGGER.warnf("GDPR processing restricted for user: %s", e.getMessage());
            return Response.status(Response.Status.FORBIDDEN).type(TEXT_PLAIN).entity(e.getMessage()).build();
        } catch (AgentNotReadyException e) {
            LOGGER.warn("Agent not ready: " + e.getMessage());
            return Response.status(Response.Status.NOT_FOUND).type(TEXT_PLAIN).entity("Agent is not deployed or not ready").build();
        } catch (ResourceStoreException | ResourceNotFoundException e) {
            if (ConnectionWaitTimeouts.isConnectionWaitTimeout(e)) {
                LOGGER.warnf("Conversation start refused for agent %s: no database connection within the pool's wait limit", sanitize(agentId));
                return datastoreBusy();
            }
            Throwable refusal = AgentConfigurationRefusal.find(e);
            if (refusal != null) {
                return configurationRefused(agentId, refusal, callerSeesConfigurationDetail(agentId));
            }
            Response secretRefusal = startSecretRefusal(agentId, e, () -> callerSeesConfigurationDetail(agentId));
            if (secretRefusal != null) {
                return secretRefusal;
            }
            if (AgentStartFailure.find(e) != null) {
                return startTurnFailed(agentId, e);
            }
            ConversationTooLargeException tooLarge = startTooLargeCause(e);
            if (tooLarge != null) {
                return startTooLarge(agentId, tooLarge);
            }
            LOGGER.error(e.getLocalizedMessage(), e);
            throw new InternalServerErrorException("Failed to start conversation");
        } catch (RuntimeException e) {
            if (ConnectionWaitTimeouts.isConnectionWaitTimeout(e)) {
                LOGGER.warnf("Conversation start refused for agent %s: no database connection within the pool's wait limit", sanitize(agentId));
                return datastoreBusy();
            }
            Throwable refusal = AgentConfigurationRefusal.find(e);
            if (refusal != null) {
                return configurationRefused(agentId, refusal, callerSeesConfigurationDetail(agentId));
            }
            Response secretRefusal = startSecretRefusal(agentId, e, () -> callerSeesConfigurationDetail(agentId));
            if (secretRefusal != null) {
                return secretRefusal;
            }
            throw e;
        }
    }

    /**
     * The {@code error} code of a conversation start the agent's configuration
     * refused.
     */
    static final String AGENT_MISCONFIGURED = "agent_misconfigured";

    /**
     * The {@code error} code of a turn on an agent whose deployment failed on the
     * server ({@code 503}).
     */
    static final String AGENT_DEPLOYMENT_FAILED = "agent_deployment_failed";

    /** Longest refusal message a 422 carries; the full one is in the server log. */
    static final int MAX_REFUSAL_MESSAGE_CHARS = 1000;

    /**
     * {@code 422} for a conversation start that failed because the agent's own
     * configuration cannot run — its {@code CONVERSATION_START} turn hit an
     * {@link AgentConfigurationRefusal} (an httpcall whose vault reference names no
     * secret, a secret sent to a host it may not reach). Not a 500: nothing on the
     * server broke, and repeating the request fails the same way until the
     * configuration changes. Not a 409 either: no state of the request's target
     * conflicts — the request is well-formed, and what cannot be processed is the
     * agent it addresses.
     * <p>
     * The body is the flat {@code {"error", "message"}} envelope this endpoint
     * already answers its 503 with, so a client reads the code and shows the
     * sentence. The message is the refusal's own — written to name the call and the
     * reference, never a value — redacted again and bounded, with no stack trace. A
     * say turn reports the same sentence in its {@code taskErrors}, to the same
     * audience ({@link ConfigurationDetailAudience}).
     */
    static Response configurationRefused(String agentId, Throwable refusal) {
        return configurationRefused(agentId, refusal, true);
    }

    /**
     * {@link #configurationRefused(String, Throwable)}, telling the reason only to
     * a caller who may see how the agent is configured.
     *
     * @param detailed
     *            whether the caller is an administrator, or an editor who may view
     *            this agent's configuration. Anyone else may start a conversation
     *            (an {@code eddi-user}, or an editor who holds only USE on the
     *            agent) but must not be shown the agent's vault reference names,
     *            its id or the administrator call that fixes it: they get the code
     *            and a generic sentence, and the full reason goes to the server log
     *            as before.
     */
    static Response configurationRefused(String agentId, Throwable refusal, boolean detailed) {
        String message = boundedRefusalMessage(refusal);
        LOGGER.warnf("Conversation start of agent %s refused by its configuration: %s", sanitize(agentId), sanitize(message));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", AGENT_MISCONFIGURED);
        body.put("message", detailed ? message : GENERIC_MISCONFIGURED_MESSAGE);
        body.put("retryable", false);
        return Response.status(UNPROCESSABLE_CONTENT).type(MediaType.APPLICATION_JSON).entity(body).build();
    }

    static final String GENERIC_MISCONFIGURED_MESSAGE = "This agent's configuration cannot run, so no conversation was created. "
            + "An administrator can see the reason in the server log.";
    static final String GENERIC_NOT_GRANTED_MESSAGE = "This agent is not allowed to use a secret it needs, so no conversation was created. "
            + "Ask an administrator to check the agent's secret grants.";
    static final String GENERIC_CHANGING_MESSAGE = "A secret this agent needs is being changed. Retry shortly.";

    /**
     * Whether the caller may read why a conversation start was refused by the
     * agent's configuration: an administrator (or anyone, with authorization off),
     * or an editor who may also VIEW this agent. The role alone is not enough:
     * starting a conversation takes only USE, so an editor of another workspace can
     * reach this answer for a configuration they may not read. See
     * {@link #configurationRefused(String, Throwable, boolean)}.
     */
    private boolean callerSeesConfigurationDetail(String agentId) {
        if (resourceAccessGuard.isAdmin()) {
            return true;
        }
        if (identity == null || !identity.hasRole("eddi-editor")) {
            return false;
        }
        try {
            return resourceAccessGuard.hasAccess(agentId, AccessLevel.VIEW);
        } catch (RuntimeException e) {
            // The refusal is still answered; only its detail is withheld.
            LOGGER.warnf("Could not check view access to agent %s for a refused start: %s", sanitize(agentId), sanitize(e.getMessage()));
            return false;
        }
    }

    /**
     * Who the caller is for the detail of a refused turn.
     * {@link #startConversation} asks on the request thread
     * ({@link #callerSeesConfigurationDetail}); a turn's answer is written on the
     * pipeline's.
     */
    private ConfigurationDetailAudience detailAudience() {
        return ConfigurationDetailAudience.of(identity, resourceAccessGuard);
    }

    private static String boundedRefusalMessage(Throwable refusal) {
        String message = SecretRedactionFilter.redact(String.valueOf(refusal.getMessage()));
        return message.length() > MAX_REFUSAL_MESSAGE_CHARS ? message.substring(0, MAX_REFUSAL_MESSAGE_CHARS) + "..." : message;
    }

    /**
     * The {@code error} code of a conversation start refused because a vault secret
     * its start turn resolves is not granted to the agent ({@code 403}).
     */
    static final String SECRET_NOT_GRANTED = "secret_not_granted";

    /**
     * The {@code error} code of a conversation start whose start turn met a secret
     * that was being changed, or whose grant could not be read, while it was
     * resolved ({@code 503}).
     */
    static final String SECRET_CHANGING = "secret_changing";

    /**
     * The typed answer for a start turn that a vault grant check refused, or
     * {@code null} when {@code failure}'s cause chain carries no such refusal.
     * <p>
     * The grant is checked whenever a secret is resolved, so a refusal on the
     * {@code CONVERSATION_START} turn reaches this endpoint wrapped in a
     * {@link ResourceStoreException}, which bypassed
     * {@code SecretNotGrantedExceptionMapper}: the caller got a bare 500 for what
     * is a configuration fact. Each kind answers in this endpoint's flat envelope:
     * <ul>
     * <li>a secret that does not exist (an LLM task's vault key that was deleted)
     * &mdash; {@code 422 agent_misconfigured}, like every other configuration
     * refusal of the start turn: no grant change fixes it;</li>
     * <li>a secret whose grant leaves the agent out &mdash; {@code 403
     * secret_not_granted}, the status every grant refusal that escapes a REST
     * endpoint answers; the message names the grant call that fixes it;</li>
     * <li>a secret that was being changed, or whose grant could not be read &mdash;
     * {@code 503 secret_changing}, retryable.</li>
     * </ul>
     * The message is the refusal's own &mdash; built from the reference and the
     * agent, never a value &mdash; redacted again and bounded, for an administrator
     * or an editor who may view the agent; anyone else gets a generic sentence (see
     * {@link #configurationRefused(String, Throwable, boolean)}).
     */
    static Response startSecretRefusal(String agentId, Throwable failure, BooleanSupplier detailAllowed) {
        SecretResolver.SecretNotGrantedException refused = null;
        Throwable current = failure;
        for (int depth = 0; current != null && depth < AgentConfigurationRefusal.MAX_CAUSE_DEPTH; depth++) {
            if (current instanceof SecretResolver.SecretNotGrantedException secretRefusal) {
                refused = secretRefusal;
                break;
            }
            Throwable cause = current.getCause();
            current = cause == current ? null : cause;
        }
        if (refused == null) {
            return null;
        }
        // Asked only once there is a refusal to describe: it reads the descriptor.
        boolean detailed = detailAllowed.getAsBoolean();
        if (refused instanceof SecretResolver.SecretMissingException) {
            return configurationRefused(agentId, refused, detailed);
        }
        String message = boundedRefusalMessage(refused);
        Map<String, Object> body = new LinkedHashMap<>();
        if (refused instanceof SecretResolver.SecretChangingException) {
            LOGGER.warnf("Conversation start of agent %s deferred: %s", sanitize(agentId), sanitize(message));
            body.put("error", SECRET_CHANGING);
            body.put("message", detailed ? message : GENERIC_CHANGING_MESSAGE);
            body.put("retryable", true);
            return Response.status(Response.Status.SERVICE_UNAVAILABLE).type(MediaType.APPLICATION_JSON).header("Retry-After", "5")
                    .entity(body).build();
        }
        LOGGER.warnf("Conversation start of agent %s refused by a vault grant: %s", sanitize(agentId), sanitize(message));
        body.put("error", SECRET_NOT_GRANTED);
        body.put("message", detailed ? message : GENERIC_NOT_GRANTED_MESSAGE);
        body.put("retryable", false);
        return Response.status(Response.Status.FORBIDDEN).type(MediaType.APPLICATION_JSON).entity(body).build();
    }

    /** The {@code error} code of a conversation start whose start turn failed. */
    static final String AGENT_START_FAILED = "agent_start_failed";

    /**
     * {@code 422} for a conversation start whose start turn failed for a reason
     * that is that is not a configuration refusal ({@link AgentStartFailure}). Same
     * flat envelope as {@code agent_misconfigured}, and as there no conversation
     * was created. The message is fixed text: the cause (which may carry driver or
     * exception text) goes to the server log only.
     */
    static Response startTurnFailed(String agentId, Throwable failure) {
        LOGGER.errorf(failure, "The start turn of a conversation with agent %s failed", sanitize(agentId));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", AGENT_START_FAILED);
        body.put("message", "A task of the agent failed while it was starting the conversation, so no conversation was created. "
                + "The cause is in the server log; repeating the request fails the same way until the agent's configuration changes.");
        body.put("retryable", false);
        return Response.status(UNPROCESSABLE_CONTENT).type(MediaType.APPLICATION_JSON).entity(body).build();
    }

    /**
     * The {@code error} code of a conversation start whose first turn could not be
     * stored because the document would exceed
     * {@code eddi.conversations.max-document-bytes} ({@code 507}).
     */
    static final String CONVERSATION_TOO_LARGE = "conversation_too_large";

    /** The size-guard refusal in a failed start's cause chain, or {@code null}. */
    static ConversationTooLargeException startTooLargeCause(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < 16; depth++) {
            if (current instanceof ConversationTooLargeException tooLarge) {
                return tooLarge;
            }
            Throwable cause = current.getCause();
            current = cause == current ? null : cause;
        }
        return null;
    }

    /**
     * {@code 507} for a conversation start whose {@code CONVERSATION_START} turn
     * (the greeting) would make a document larger than
     * {@code eddi.conversations.max-document-bytes}: the size guard refused the
     * write, so no conversation was created. A server fault would be a 500; this is
     * the configured limit, and the body says which one.
     */
    static Response startTooLarge(String agentId, ConversationTooLargeException failure) {
        LOGGER.warnf("Conversation start of agent %s not stored: %s", sanitize(agentId), failure.getMessage());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", CONVERSATION_TOO_LARGE);
        body.put("message", "The conversation's first turn would exceed the conversation size limit "
                + "(eddi.conversations.max-document-bytes), so no conversation was created.");
        body.put("limitBytes", failure.getLimitBytes());
        body.put("retryable", false);
        return Response.status(INSUFFICIENT_STORAGE).type(MediaType.APPLICATION_JSON).entity(body).build();
    }

    /** RFC 9110's 422; {@link Response.Status} has no constant for it. */
    private static final int UNPROCESSABLE_CONTENT = 422;

    /** RFC 4918's 507; no {@link Response.Status} constant either. */
    private static final int INSUFFICIENT_STORAGE = 507;

    @Override
    public Response endConversation(String conversationId) {
        validateConversationOwnership(conversationId);
        // A11: the store's end is an update that matches nothing for an unknown id, and
        // the owner guard admits an admin (and everyone with auth off) for a
        // conversation with no descriptor — so an unknown id was answered 200. Every
        // sibling endpoint answers 404; so does this one now (ConversationNotFound is
        // mapped to 404). Read from the store, not this node's cache: another node may
        // have deleted the conversation since this one cached its state.
        conversationService.getStoredConversationState(conversationId);
        // G4: attribute a pause-terminating end to the calling principal so it lands
        // in the hitl.approval audit trail (null-safe for anonymous callers).
        String endedBy = identity.getPrincipal() != null ? identity.getPrincipal().getName() : null;
        conversationService.endConversation(conversationId, endedBy);
        return Response.ok().build();
    }

    @Override
    public SimpleConversationMemorySnapshot readConversation(String conversationId, Boolean returnDetailed, Boolean returnCurrentStepOnly,
                                                             List<String> returningFields) {
        validateConversationOwnership(conversationId);
        try {
            var snapshot = conversationService.readConversation(conversationId, returnDetailed, returnCurrentStepOnly, returningFields);
            // The agent's display name, so a chat user holding only eddi-user can see
            // whom they are talking to without read access to the descriptor store.
            // Resolved here, after the ownership check and against the caller's own
            // access to the agent — see AgentDisplayNameResolver.
            if (snapshot != null) {
                snapshot.setAgentName(agentDisplayNameResolver.resolve(snapshot.getAgentId(), snapshot.getAgentVersion()));
            }
            return detailAudience().render(snapshot);
        } catch (ResourceStoreException e) {
            LOGGER.error(e.getLocalizedMessage(), e);
            throw new InternalServerErrorException("Failed to read conversation");
        } catch (ResourceNotFoundException e) {
            throw sneakyThrow(e);
        }
    }

    @Override
    public Response readConversationLog(String conversationId, String outputType, Integer logSize) {
        validateConversationOwnership(conversationId);
        try {
            var result = conversationService.readConversationLog(conversationId, outputType, logSize);
            return Response.ok(result.content(), result.mediaType()).build();
        } catch (ResourceNotFoundException e) {
            throw sneakyThrow(e);
        } catch (ResourceStoreException e) {
            LOGGER.error(e.getLocalizedMessage(), e);
            throw new InternalServerErrorException("Failed to read conversation log");
        }
    }

    @Override
    public ConversationState getConversationState(String conversationId) {
        validateConversationOwnership(conversationId);
        return conversationService.getConversationState(conversationId);
    }

    @Override
    @RunOnVirtualThread
    public void rerunLastConversationStep(String conversationId, String language, Boolean returnDetailed, Boolean returnCurrentStepOnly,
                                          List<String> returningFields, final AsyncResponse response) {
        checkNotNull(conversationId, "conversationId");
        conversationService.refuseIfAtCapacity(conversationId);
        // Runs a turn, so the agent's USE is re-checked as for say() (L4).
        conversationAccessGuard.requireConversationTurnAccess(conversationId);

        // language is optional, as it is on say(). Requiring it here 400'd every
        // rerun call that followed the endpoint's own description, which never
        // mentioned it. Absent, the turn simply carries no language context —
        // exactly what say() does.
        var contexts = isNullOrEmpty(language)
                ? Map.<String, Context>of()
                : Map.of(KEY_LANG, new Context(string, language));

        sayInternal(conversationId, returnDetailed, returnCurrentStepOnly, returningFields,
                new InputData("", contexts), true, response);
    }

    @Override
    @RunOnVirtualThread
    public void say(final String conversationId, final Boolean returnDetailed, final Boolean returnCurrentStepOnly,
                    final List<String> returningFields, final String message, final AsyncResponse response) {

        sayWithinContext(conversationId, returnDetailed, returnCurrentStepOnly, returningFields, new InputData(message, new HashMap<>()), response);
    }

    @Override
    @RunOnVirtualThread
    public void sayWithinContext(final String conversationId, final Boolean returnDetailed, final Boolean returnCurrentStepOnly,
                                 final List<String> returningFields, final InputData inputData, final AsyncResponse response) {

        checkNotNull(conversationId, "conversationId");
        checkNotNull(inputData, "inputData");
        checkNotNull(inputData.getInput(), "inputData.input");
        // Before the access check: under overload a turn that is going to be
        // refused should not first spend database reads on its descriptor.
        conversationService.refuseIfAtCapacity(conversationId);
        // Owner or admin, and — under enforced workspaces — still allowed to USE the
        // conversation's agent (L4): a revoked share stops the next turn, not only the
        // next conversation.
        conversationAccessGuard.requireConversationTurnAccess(conversationId);
        requireTypedContext(inputData.getContext());
        clientContextGuard.requireWithinLimits(inputData.getContext());

        sayInternal(conversationId, returnDetailed, returnCurrentStepOnly, returningFields, clientContextGuard.strip(inputData), false,
                response);
    }

    /**
     * Arms the {@code 408} at {@code systemRuntime.agentTimeoutInSeconds} after the
     * request <em>arrived</em>, and stamps on {@code inputData} when that is, so a
     * turn still queued by then is not run for nobody.
     * <p>
     * Measured from here instead, the wait for a request thread was free: under
     * saturation requests waited up to a minute before the timeout was armed, and
     * were answered {@code 200} well after it. A request whose budget is already
     * spent when it gets here is answered at once, without queueing a turn its
     * caller will not wait for.
     *
     * @return {@code false} when the request was answered here
     */
    private boolean armCallerTimeout(InputData inputData, AsyncResponse response) {
        response.setTimeoutHandler(asyncResp -> asyncResp.resume(requestTimeout()));
        // Read from the request itself, never from the body-bound InputData: the
        // arrival is the server's own timestamp.
        Long arrival = turnDeadlineHeaderReader != null ? turnDeadlineHeaderReader.requestArrivalEpochMs() : null;
        if (agentTimeout <= 0 || arrival == null || inputData == null) {
            // No arrival (a direct call, not over HTTP): the budget starts now, as it
            // always did.
            response.setTimeout(agentTimeout, TimeUnit.SECONDS);
            return true;
        }
        long now = System.currentTimeMillis();
        // Never negative, even if the clock stepped back since the stamp.
        long waitedMs = Math.max(0L, now - arrival);
        long remainingMs = TimeUnit.SECONDS.toMillis(agentTimeout) - waitedMs;
        if (remainingMs <= 0) {
            LOGGER.debugf("Turn not queued: the request waited %d ms for a thread, beyond systemRuntime.agentTimeoutInSeconds=%d",
                    waitedMs, agentTimeout);
            if (meterRegistry != null) {
                meterRegistry.counter("eddi.turn.rejected", "reason", "caller_timed_out").increment();
            }
            response.resume(requestTimeout());
            return false;
        }
        inputData.setCallerGivesUpAtEpochMs(now + remainingMs);
        response.setTimeout(remainingMs, TimeUnit.MILLISECONDS);
        return true;
    }

    /**
     * 503 for a database pool that had no connection in time; mirrors the capacity
     * refusal.
     */
    private static Response datastoreBusy() {
        return Response.status(Response.Status.SERVICE_UNAVAILABLE)
                .entity(Map.of("error", "capacity_exceeded", "message", "The database is busy: no connection was free in time — retry shortly"))
                .type(MediaType.APPLICATION_JSON).header("Retry-After", "5").build();
    }

    /**
     * The caller's wait ran out (A11: it used to be an empty body). The turn may
     * still finish and be stored, so the body says to read the conversation before
     * sending the message again.
     */
    static Response requestTimeout() {
        return Response.status(Response.Status.REQUEST_TIMEOUT).type(MediaType.APPLICATION_JSON)
                .entity(errorBody(new TurnError(REQUEST_TIMEOUT_CODE, false, null,
                        "The turn did not finish within the time this request waits (systemRuntime.agentTimeoutInSeconds). It may still "
                                + "complete: read the conversation before sending the message again.")))
                .build();
    }

    /** The {@code error.code} of a request whose wait for its turn ran out. */
    static final String REQUEST_TIMEOUT_CODE = "REQUEST_TIMEOUT";

    /**
     * The answer for a turn that was dropped without consuming its input (say) or a
     * resume that was dropped without being applied: 410 when the conversation has
     * ended, otherwise 409 naming why. One mapping for both, so they cannot drift.
     */
    private static Response skippedResponse(String conversationId, SimpleConversationMemorySnapshot snapshot, boolean resume) {
        ConversationState state = snapshot.getConversationState();
        if (state == ConversationState.ENDED) {
            // Ended while the message was queued — the same answer as ending first.
            return Response.status(Response.Status.GONE).entity("Conversation has ended").build();
        }
        String reason;
        if (snapshot.getError() != null && TurnError.HISTORY_NOT_FOR_AUDIENCE.equals(snapshot.getError().code())) {
            // Says itself why nothing ran and what comes next; repeating it cannot help.
            reason = snapshot.getError().message();
        } else if (state == ConversationState.AWAITING_HUMAN) {
            reason = resume
                    ? "Conversation is awaiting human approval — your decision was not applied, or only in part"
                            + " (a call that already ran is not run again); decide again via POST /agents/" + conversationId + "/resume (or cancel)"
                    : "Conversation is awaiting human approval — your message was not processed;"
                            + " a reviewer must resolve it via POST /agents/" + conversationId + "/resume (or cancel)";
        } else if (state == ConversationState.IN_PROGRESS) {
            reason = "Conversation is processing another turn — your " + (resume ? "decision was not fully applied" : "message was not processed")
                    + "; retry shortly";
        } else {
            // Idle, yet skipped: the conversation changed while the message was
            // queued (a superseded rerun, or a turn that could not be rebuilt over
            // the current conversation). Retrying blindly is not necessarily right.
            reason = "The conversation changed while your " + (resume ? "decision" : "message") + " was queued — it was not "
                    + (resume ? "fully applied" : "processed") + "; reload the conversation before sending it again";
        }
        var conflict = Response.status(Response.Status.CONFLICT).type(TEXT_PLAIN).entity(reason);
        if (state == ConversationState.IN_PROGRESS) {
            // Busy: another turn (in a cluster, possibly on another node) holds the
            // conversation. Retrying shortly is exactly right, so say when.
            conflict.header("Retry-After", "2");
        }
        return conflict.build();
    }

    private void sayInternal(String conversationId, Boolean returnDetailed, Boolean returnCurrentStepOnly, List<String> returningFields,
                             InputData inputData, boolean rerunOnly, AsyncResponse response) {

        // The caller's own budget for this turn and the request's arrival — read
        // here, on the request thread.
        if (turnDeadlineHeaderReader != null) {
            turnDeadlineHeaderReader.apply(inputData);
        }
        if (!armCallerTimeout(inputData, response)) {
            return;
        }
        if (idempotencyKeyHeaderReader != null) {
            try {
                idempotencyKeyHeaderReader.apply(inputData);
            } catch (TurnIdempotencyService.InvalidIdempotencyKeyException e) {
                response.resume(Response.status(Response.Status.BAD_REQUEST).type(MediaType.APPLICATION_JSON)
                        .entity(errorBody(new TurnError("INVALID_IDEMPOTENCY_KEY", false, null, e.getMessage()))).build());
                return;
            }
        }

        // Captured here: the answer is written on the pipeline's thread.
        var audience = detailAudience();

        // onSkipped: the queued turn was dropped without consuming the input
        // (pause/busy committed after the request was accepted) — answer honestly
        // with 409 instead of letting the request run into the timeout handler.
        var responseHandler = new ConversationResponseHandler() {
            @Override
            public void onComplete(SimpleConversationMemorySnapshot snapshot) {
                // A failed turn is still answered with its snapshot (and the status it
                // always had); the structured reason rides along under `error`, and the
                // provider's own wait, when it gave one, as Retry-After.
                TurnError error = snapshot.getError();
                if (TurnNotStored.isNotStored(error)) {
                    // The turn ran but its write failed: never a 200 for it (A1).
                    response.resume(notStoredResponse(error));
                    return;
                }
                snapshot = audience.render(snapshot);
                Long retryAfterSeconds = error != null ? error.retryAfterSeconds() : null;
                if (retryAfterSeconds != null) {
                    response.resume(Response.ok(snapshot).header("Retry-After", retryAfterSeconds).build());
                } else {
                    response.resume(snapshot);
                }
            }

            @Override
            public void onCallerGone(SimpleConversationMemorySnapshot snapshot) {
                // Normally a no-op: the timeout answered the caller already. It is
                // not when the timeout's own timer is late, and then this is the
                // answer the caller was owed.
                response.resume(requestTimeout());
            }

            @Override
            public void onSkipped(SimpleConversationMemorySnapshot snapshot) {
                response.resume(skippedResponse(conversationId, snapshot, false));
            }
        };

        try {
            conversationService.say(conversationId, returnDetailed, returnCurrentStepOnly, returningFields, inputData, rerunOnly, responseHandler);
        } catch (AgentMismatchException e) {
            LOGGER.warn("Agent mismatch for conversation " + sanitize(conversationId) + ": " + sanitize(e.getMessage()));
            response.resume(Response.status(Response.Status.CONFLICT).type(TEXT_PLAIN).entity("Agent version mismatch").build());
        } catch (AgentDeploymentFailedException e) {
            // Before its superclass: a deployment that failed on the server is a server
            // fault (503), not a missing deployment (404).
            LOGGER.warnf("Agent deployment failed for conversation %s: %s", sanitize(conversationId), sanitize(e.getMessage()));
            response.resume(Response.status(Response.Status.SERVICE_UNAVAILABLE).type(MediaType.APPLICATION_JSON)
                    .entity(Map.of("error", AGENT_DEPLOYMENT_FAILED, "message", "The agent's deployment failed on the server")).build());
        } catch (AgentNotReadyException e) {
            LOGGER.warn("Agent not ready for conversation " + sanitize(conversationId) + ": " + sanitize(e.getMessage()));
            response.resume(new NotFoundException("Agent is not deployed or not ready"));
        } catch (InputTooLargeException e) {
            // Resumed through the AsyncResponse, so InputTooLargeExceptionMapper never
            // runs here — the body mirrors it.
            response.resume(InputTooLargeExceptionMapper.responseOf(e));
        } catch (ConversationEndedException e) {
            response.resume(Response.status(Response.Status.GONE).entity("Conversation has ended").build());
        } catch (ConversationTooLargeException e) {
            // S6: refused before it ran — the stored conversation is already over
            // eddi.conversations.max-document-bytes, so no further turn can be stored.
            LOGGER.warnf("Turn refused for conversation %s: %s", sanitize(conversationId), e.getMessage());
            response.resume(Response.status(INSUFFICIENT_STORAGE).type(MediaType.APPLICATION_JSON)
                    .entity(errorBody(TurnNotStored.conversationFull())).build());
        } catch (ConversationAwaitingApprovalException | NothingToRerunException e) {
            // docs/hitl.md: say() into a paused conversation is REJECTED — promptly.
            // A rerun with no stored turn of its own to re-execute is refused the same way.
            response.resume(Response.status(Response.Status.CONFLICT).type(TEXT_PLAIN).entity(e.getMessage()).build());
        } catch (ProcessingRestrictedException e) {
            LOGGER.warnf("GDPR processing restricted: %s", e.getMessage());
            response.resume(Response.status(Response.Status.FORBIDDEN).type(TEXT_PLAIN).entity(e.getMessage()).build());
        } catch (ProcessingRestrictionUnavailableException e) {
            // Same reason as the quota and backpressure branches below: say() is
            // resumed through an AsyncResponse, so
            // ProcessingRestrictionUnavailableExceptionMapper never runs and the
            // generic handler turned a store failover into a 500 with two ERROR stack
            // traces per turn — hiding an outage from any monitoring keyed on 503,
            // and on the hottest path in the system. Body and headers mirror the
            // mapper so both surfaces look identical to clients — including the null
            // guard, because Map.of throws NullPointerException on a null value and an
            // exception raised inside a catch clause is not seen by the sibling
            // catches: the AsyncResponse would never be resumed and the request would
            // hang to its timeout.
            LOGGER.warnf("GDPR restriction status unavailable for conversation %s: %s", sanitize(conversationId), e.getMessage());
            response.resume(Response.status(Response.Status.SERVICE_UNAVAILABLE)
                    .entity(Map.of("error", "restriction_status_unavailable",
                            "message", ProcessingRestrictionUnavailableExceptionMapper.messageOf(e)))
                    .type(MediaType.APPLICATION_JSON).header("Retry-After", "5").build());
        } catch (ResourceNotFoundException e) {
            response.resume(new NotFoundException());
        } catch (ConversationNotFoundException e) {
            // Must be caught explicitly, for the same reason as the two branches
            // below: say() is resumed through an AsyncResponse, so the exception
            // never reaches ConversationNotFoundExceptionMapper and the generic
            // handler at the bottom turned "no such conversation" into a 500 with
            // an error id. Every GET on the same conversation already answers 404,
            // so posting to a deleted or mistyped id was the one place left that
            // claimed the server had broken.
            LOGGER.warnf("No such conversation: %s", sanitize(conversationId));
            response.resume(Response.status(Response.Status.NOT_FOUND).type(TEXT_PLAIN).entity(e.getMessage()).build());
        } catch (QuotaExceededException e) {
            // Must be caught explicitly: say() is resumed through an AsyncResponse, so
            // the exception never reaches QuotaExceededExceptionMapper — without this
            // branch it fell through to the generic handler below and the api-call
            // quota surfaced as a 500 instead of a 429. Body and headers mirror the
            // mapper so both quota denials look identical to clients.
            LOGGER.warnf("Quota exceeded for conversation %s: %s", sanitize(conversationId), e.getMessage());
            response.resume(Response.status(TOO_MANY_REQUESTS)
                    .entity(Map.of("error", "quota_exceeded", "message", e.getMessage()))
                    .type(MediaType.APPLICATION_JSON).header("Retry-After", "60").build());
        } catch (QuotaAccountingUnavailableException e) {
            // Before the RejectedExecutionException branch below, which it extends:
            // that branch would already answer 503 rather than 500, but with
            // "capacity_exceeded", and this is not capacity. The quota store could
            // not answer at all, so the honest error code names that. The message
            // comes from the mapper's accessor so all three surfaces that report this
            // condition read one fallback rather than three copies of a literal.
            LOGGER.warnf("Quota accounting unavailable for conversation %s: %s", sanitize(conversationId), e.getMessage());
            response.resume(Response.status(Response.Status.SERVICE_UNAVAILABLE)
                    .entity(Map.of("error", "quota_accounting_unavailable",
                            "message", QuotaAccountingUnavailableExceptionMapper.messageOf(e)))
                    .type(MediaType.APPLICATION_JSON).header("Retry-After", "5").build());
        } catch (RejectedExecutionException e) {
            // Same reason as the quota branch above: say() is resumed through an
            // AsyncResponse, so RejectedExecutionExceptionMapper never runs and the
            // generic handler below turned backpressure into a 500. Both sources —
            // coordinator saturation and the graceful-shutdown gate
            // (ConversationService#rejectIfShuttingDown, which fires on the request
            // thread once a SIGTERM drain starts) — are retryable elsewhere, so the
            // status/body/Retry-After mirror the mapper verbatim. Without this,
            // POST /agents/{agentId}/conversations answered a draining node with 503
            // while say()/rerun answered 500, and clients keyed on 503 never failed over.
            if (e instanceof ConversationQueueRefusedException) {
                // The coordinator logged this one at WARN already.
                LOGGER.debugf("Turn rejected for conversation %s: %s", sanitize(conversationId), sanitize(e.getMessage()));
            } else {
                LOGGER.warnf("Turn rejected for conversation %s: %s", sanitize(conversationId), e.getMessage());
            }
            response.resume(Response.status(Response.Status.SERVICE_UNAVAILABLE)
                    .entity(Map.of("error", "capacity_exceeded",
                            "message", e.getMessage() != null ? e.getMessage() : "Service temporarily unavailable"))
                    .type(MediaType.APPLICATION_JSON).header("Retry-After", "5").build());
        } catch (IllegalArgumentException e) {
            // A malformed conversation id (the store rejects it before any lookup) or
            // another invalid argument. GET on the same id already answers 400 through
            // IllegalArgumentExceptionMapper; this path is resumed through an
            // AsyncResponse, which no mapper sees, so the catch-all below turned it
            // into a 500 with an ERROR stack trace for what is a client mistake.
            LOGGER.debugf("Rejected turn for conversation %s: %s", sanitize(conversationId), sanitize(e.getMessage()));
            response.resume(IllegalArgumentExceptionMapper.responseOf(e));
        } catch (Exception e) {
            if (ConnectionWaitTimeouts.isConnectionWaitTimeout(e)) {
                // The database pool had no connection for this turn in time: the node is
                // overloaded, not broken, so the caller is told to come back (as for the
                // in-flight limit) instead of being handed a 500 and an ERROR trace each.
                LOGGER.warnf("Turn refused for conversation %s: no database connection within the pool's wait limit",
                        sanitize(conversationId));
                response.resume(datastoreBusy());
                return;
            }
            LOGGER.error(e.getLocalizedMessage(), e);
            // Still a 500, now with the structured body — and never the exception's text.
            throw new InternalServerErrorException("An internal error occurred",
                    Response.status(Response.Status.INTERNAL_SERVER_ERROR).type(MediaType.APPLICATION_JSON)
                            .entity(errorBody(TurnError.internal("An internal error occurred"))).build());
        }
    }

    /** {@code {"error": {code, retryable, retryAfterMs, message}}} */
    static Map<String, TurnError> errorBody(TurnError error) {
        return Map.of("error", error);
    }

    /**
     * The answer to a turn that ran but was not stored: the status of its
     * {@linkplain TurnNotStored.Reason reason} (507 too large, 422 data rejected,
     * 409 conflict or fenced, 503 store failure), the error under {@code error}
     * with the reason as {@code errorType}, and {@code Retry-After} when retrying
     * can succeed. No snapshot: the conversation does not contain this turn.
     */
    static Response notStoredResponse(TurnError error) {
        TurnNotStored.Reason reason = TurnNotStored.reasonOf(error);
        var builder = Response.status(reason.httpStatus()).type(MediaType.APPLICATION_JSON).entity(errorBody(error));
        Long retryAfterSeconds = error.retryAfterSeconds();
        if (retryAfterSeconds != null) {
            builder.header("Retry-After", retryAfterSeconds);
        }
        return builder.build();
    }

    /**
     * Refuses client context with an entry that has no {@code type} (or a null
     * entry): a {@code 400 INVALID_CONTEXT} naming the key, instead of the
     * {@code 500} the pipeline produced when it switched on the missing type. The
     * usual cause is a body shaped {@code {"context": {...}}} sent to an endpoint
     * that takes the context map itself, which turns {@code context} into one
     * untyped entry.
     */
    static void requireTypedContext(Map<String, Context> context) {
        if (context == null) {
            return;
        }
        for (var entry : context.entrySet()) {
            if (entry.getValue() == null || entry.getValue().getType() == null) {
                throw invalidContext("Context entry '" + sanitize(entry.getKey()) + "' has no \"type\"; use one of "
                        + Arrays.toString(Context.ContextType.values()));
            }
            if (ConversationLogGenerator.KEY_INPUT_FILES.equals(entry.getKey())) {
                // The legacy multimodal key: its URLs became model content parts with no
                // URL policy at all, and some model clients fetch such a URL from inside
                // the EDDI JVM. attachment_<n> entries go through the attachment
                // pipeline's checks instead (docs/attachments-guide.md).
                throw invalidContext("Context entry 'inputFiles' is no longer accepted. Send each file as its own "
                        + "'attachment_<n>' entry of type object, e.g. {\"attachment_0\": {\"type\": \"object\", \"value\": "
                        + "{\"mimeType\": \"image/png\", \"url\": \"https://...\"}}}, or upload it and send its storageRef "
                        + "(see the attachments guide).");
            }
            // Keys only: a NUL in a value is stored (PostgreSQL stores U+FFFD in its
            // place),
            // but on MongoDB a key inside an object value is a BSON field name, which
            // cannot hold one, so the turn ran and then failed to save.
            if (ClientContextGuard.containsNulKey(entry.getKey(), entry.getValue().getValue())) {
                throw invalidContext("Context entry '" + sanitize(entry.getKey()) + "' has a key containing a NUL character "
                        + "(U+0000), which a conversation cannot store. Remove the character from the key.");
            }
        }
    }

    private static BadRequestException invalidContext(String message) {
        return new BadRequestException(message, Response.status(Response.Status.BAD_REQUEST).type(MediaType.APPLICATION_JSON)
                .entity(errorBody(new TurnError("INVALID_CONTEXT", false, null, message))).build());
    }

    @Override
    public Boolean isUndoAvailable(String conversationId) {
        validateConversationOwnership(conversationId);
        try {
            return conversationService.isUndoAvailable(conversationId);
        } catch (ResourceStoreException e) {
            LOGGER.error(e.getLocalizedMessage(), e);
            throw new InternalServerErrorException("Failed to check undo availability");
        } catch (ResourceNotFoundException e) {
            throw sneakyThrow(e);
        }
    }

    @Override
    public Response undo(final String conversationId) {
        validateConversationOwnership(conversationId);
        try {
            boolean performed = conversationService.undo(conversationId);
            return performed ? Response.ok().build() : historyEditRefused(conversationId);
        } catch (ResourceNotFoundException e) {
            throw sneakyThrow(e);
        } catch (ResourceStoreException e) {
            LOGGER.error(e.getLocalizedMessage(), e);
            throw new InternalServerErrorException("Failed to undo");
        }
    }

    @Override
    public Boolean isRedoAvailable(final String conversationId) {
        validateConversationOwnership(conversationId);
        try {
            return conversationService.isRedoAvailable(conversationId);
        } catch (ResourceStoreException e) {
            LOGGER.error(e.getLocalizedMessage(), e);
            throw new InternalServerErrorException("Failed to check redo availability");
        } catch (ResourceNotFoundException e) {
            throw sneakyThrow(e);
        }
    }

    @Override
    public Response redo(final String conversationId) {
        validateConversationOwnership(conversationId);
        try {
            boolean performed = conversationService.redo(conversationId);
            return performed ? Response.ok().build() : historyEditRefused(conversationId);
        } catch (ResourceNotFoundException e) {
            throw sneakyThrow(e);
        } catch (ResourceStoreException e) {
            LOGGER.error(e.getLocalizedMessage(), e);
            throw new InternalServerErrorException("Failed to redo");
        }
    }

    /**
     * An undo or redo that changed nothing: {@code 410} when the conversation has
     * ended (A9 — the same answer say and rerun give), otherwise {@code 409} as
     * before (nothing to undo/redo, paused, running, or a concurrent writer won).
     */
    private Response historyEditRefused(String conversationId) {
        // The store's state, not this node's cache: the edit read ENDED from the store,
        // and another node may have ended the conversation since this one cached READY.
        if (conversationService.getStoredConversationState(conversationId) == ConversationState.ENDED) {
            return Response.status(Response.Status.GONE).entity("Conversation has ended").build();
        }
        return Response.status(Response.Status.CONFLICT).build();
    }

    @Override
    public Response cancelConversation(String conversationId) {
        String ownerId = validateConversationOwnership(conversationId, true);
        try {
            String cancelledBy = identity.getPrincipal() != null ? identity.getPrincipal().getName() : null;
            IConversationService.CancelOutcome outcome;
            if (hitlAccessGuard.mayCancelExecuting(ownerId)) {
                // GRACEFUL is deliberate and is the ONLY mode this endpoint offers: the
                // REST contract (IRestAgentEngine#cancelConversation) takes no mode
                // parameter and documents a graceful cancel, so there is no caller
                // intent to downgrade here. On the regular surface CANCEL_IMMEDIATE has
                // no implementation at all — ConversationService silently degrades it to
                // graceful — which is why it is not, and must not be, reachable from
                // this API until it either does something or is deleted from the enum.
                outcome = conversationService.cancelConversation(conversationId, ControlSignal.CANCEL_GRACEFUL, cancelledBy);
            } else {
                // A caller who is only an approver (L9 of the 2026-10-15 security
                // review): the role exists to decide pauses, and a cancel of an
                // executing turn is the owner's or an admin's to make. The paused-only
                // cancel is one compare-and-set on AWAITING_HUMAN, so the entitlement
                // check and the cancel are the same operation — a resume that lands in
                // between cannot turn this into a stop of another user's running turn.
                outcome = conversationService.cancelPausedConversation(conversationId, cancelledBy);
                if (outcome == IConversationService.CancelOutcome.NOTHING_TO_CANCEL) {
                    LOGGER.warnf("Cancel of conversation %s refused: the caller holds only the approver role and the conversation is "
                            + "not awaiting a decision", sanitize(conversationId));
                    throw new ForbiddenException(
                            "Access denied: an approver may only cancel a conversation that is awaiting a human decision");
                }
            }
            // Plain-text, curated bodies: never reflect the raw conversationId (it is
            // a caller-supplied path param — echoing it is a reflected-XSS vector) and
            // never leak internal exception detail to the client.
            return switch (outcome) {
                case CANCELLED -> Response.ok().build();
                case NOT_FOUND -> Response.status(Response.Status.NOT_FOUND)
                        .type(TEXT_PLAIN).entity("Conversation not found.").build();
                case NOTHING_TO_CANCEL -> Response.status(Response.Status.CONFLICT)
                        .type(TEXT_PLAIN)
                        .entity("Nothing to cancel: conversation is neither awaiting approval nor executing."
                                + " Use endConversation to close it.")
                        .build();
            };
        } catch (ResourceStoreException e) {
            LOGGER.error("Failed to cancel conversation: " + sanitize(conversationId), e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                    .type(TEXT_PLAIN).entity("Failed to cancel conversation.").build();
        }
    }

    /** Upper bound for the free-text reviewer note persisted with a decision. */
    private static final int MAX_HITL_NOTE_LENGTH = HitlDecision.MAX_NOTE_LENGTH;

    @Override
    public void resumeConversation(String conversationId, HitlDecision decision, Boolean returnDetailed, Boolean returnCurrentStepOnly,
                                   List<String> returningFields, AsyncResponse response) {
        // Same budget and timeout answer as say. The resumed turn keeps running past a
        // timeout, exactly as a say turn does; only this request stops waiting.
        response.setTimeout(agentTimeout, TimeUnit.SECONDS);
        response.setTimeoutHandler(asyncResp -> asyncResp.resume(requestTimeout()));

        // Opt-in: without any of the say flags the answer is the empty 200 it has
        // always been, and the service is called without a handler.
        boolean wantsReply = returnDetailed != null || returnCurrentStepOnly != null
                || (returningFields != null && !returningFields.isEmpty());
        ConversationResponseHandler handler = null;
        if (wantsReply) {
            var audience = detailAudience();
            handler = new ConversationResponseHandler() {
                @Override
                public void onComplete(SimpleConversationMemorySnapshot snapshot) {
                    TurnError error = snapshot.getError();
                    snapshot = audience.render(snapshot);
                    Long retryAfterSeconds = error != null ? error.retryAfterSeconds() : null;
                    if (retryAfterSeconds != null) {
                        response.resume(Response.ok(snapshot).header("Retry-After", retryAfterSeconds).build());
                    } else {
                        response.resume(snapshot);
                    }
                }

                @Override
                public void onSkipped(SimpleConversationMemorySnapshot snapshot) {
                    response.resume(skippedResponse(conversationId, snapshot, true));
                }
            };
        }
        try {
            Response immediate = resume(conversationId, decision, handler, null,
                    returnDetailed != null ? returnDetailed : Boolean.FALSE,
                    returnCurrentStepOnly != null ? returnCurrentStepOnly : Boolean.TRUE,
                    returningFields != null ? returningFields : List.of());
            if (immediate != null) {
                response.resume(immediate);
            }
        } catch (RuntimeException e) {
            // Ownership/permission exceptions reach the mappers through the AsyncResponse.
            response.resume(e);
        }
    }

    /**
     * Resume without a reply: the empty 200 (or the error) as ever. The plain,
     * synchronous form of the endpoint.
     */
    public Response resumeConversation(String conversationId, HitlDecision decision) {
        return resume(conversationId, decision, null, null, false, true, List.of());
    }

    /**
     * The admission half of {@code POST /agents/{id}/resume/stream}: the very same
     * checks, decision handling and error mapping as the plain resume (this is the
     * same method), for a client that watches the resumed turn live.
     *
     * @return {@code null} once the decision is committed - from then on
     *         {@code streaming} is the only channel; otherwise the plain HTTP
     *         answer to refuse the request with. Nothing has been sent to
     *         {@code streaming} in that case.
     */
    public Response resumeStreaming(String conversationId, HitlDecision decision, StreamingResponseHandler streaming,
                                    Boolean returnDetailed, Boolean returnCurrentStepOnly, List<String> returningFields) {
        return resume(conversationId, decision, null, streaming,
                returnDetailed != null ? returnDetailed : Boolean.FALSE,
                returnCurrentStepOnly != null ? returnCurrentStepOnly : Boolean.TRUE,
                returningFields != null ? returningFields : List.of());
    }

    /** Maximum length of an unverified approver claim recorded from the body. */
    private static final int MAX_UNVERIFIED_APPROVER_LENGTH = 128;

    /**
     * The approver to record. An authenticated principal always wins and the body
     * is ignored. Only when nobody is authenticated is a body {@code decidedBy}
     * kept, prefixed {@code unverified:}: it is a claim the caller made about
     * itself, not an identity, and is restricted to a safe character set.
     */
    static String resolveApprover(String principalName, boolean anonymous, String claimed) {
        if (principalName != null && !principalName.isBlank() && !anonymous) {
            return principalName;
        }
        if (claimed == null || claimed.isBlank()) {
            return null;
        }
        String trimmed = claimed.trim();
        if (trimmed.length() > MAX_UNVERIFIED_APPROVER_LENGTH) {
            trimmed = trimmed.substring(0, MAX_UNVERIFIED_APPROVER_LENGTH);
        }
        return ReservedPrincipals.UNVERIFIED_APPROVER_PREFIX + trimmed.replaceAll("[^A-Za-z0-9._@:+-]", "_");
    }

    /**
     * @return the response to send now, or {@code null} when {@code handler} (or
     *         {@code streaming}) will answer once the resumed turn has run
     */
    private Response resume(String conversationId, HitlDecision decision, ConversationResponseHandler handler,
                            StreamingResponseHandler streaming, Boolean returnDetailed, Boolean returnCurrentStepOnly,
                            List<String> returningFields) {
        if (decision == null || decision.getVerdict() == null) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity("Request body must include a 'verdict' field (APPROVED or REJECTED)")
                    .build();
        }
        if (decision.getNote() != null && decision.getNote().length() > MAX_HITL_NOTE_LENGTH) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity("Decision note exceeds the maximum length of " + MAX_HITL_NOTE_LENGTH + " characters")
                    .build();
        }
        // Owner, admin or approver; an owner must also still be allowed to USE the
        // agent, as for say — the resume runs the rest of the turn. An owner's
        // admission is bound to the pause it was checked against.
        hitlAccessGuard.requireConversationResumeAccess(conversationId, decision);
        if (handler != null || streaming != null) {
            // A reply is a read of the conversation, and resume admits approver-only
            // callers: the approver role decides a pause, it does not license reading
            // the conversation (approval-status limits an approver to the paused turn).
            // So a reply takes the owner-or-admin access say takes. Checked before the
            // resume runs, so a refused request leaves the pause untouched.
            validateConversationOwnership(conversationId);
        }
        // Null-safe principal (parity with the cancel/end paths): an anonymous caller
        // must not NPE; see resolveApprover for what is recorded instead.
        String principalName = identity.getPrincipal() != null ? identity.getPrincipal().getName() : null;
        decision.setDecidedBy(resolveApprover(principalName, identity.isAnonymous(), decision.getDecidedBy()));
        decision.setChannel(HitlClientChannelReader.of(hitlClientChannelReader));
        try {
            if (streaming != null) {
                conversationService.resumeConversationStreaming(conversationId, decision, streaming, returnDetailed, returnCurrentStepOnly,
                        returningFields);
            } else if (handler == null) {
                conversationService.resumeConversation(conversationId, decision, null);
            } else {
                conversationService.resumeConversation(conversationId, decision, handler, returnDetailed, returnCurrentStepOnly, returningFields);
            }
            return handler == null && streaming == null ? Response.ok().build() : null;
        } catch (ResourceNotFoundException e) {
            return Response.status(Response.Status.NOT_FOUND).type(TEXT_PLAIN)
                    .entity("Conversation not found.").build();
        } catch (IllegalArgumentException e) {
            // Task 7: toolDecisions validation (unknown callId, missing per-call
            // verdict, amendedArguments misuse, …) — validated BEFORE the resume CAS,
            // so the pause was never consumed. Mirrors the group taskApprovals 400
            // precedent (RestGroupConversation).
            LOGGER.infof("Resume of conversation %s rejected (invalid request): %s", sanitize(conversationId), e.getMessage());
            return Response.status(Response.Status.BAD_REQUEST).type(TEXT_PLAIN)
                    .entity(e.getMessage()).build();
        } catch (MandatoryApprovalRefusedException e) {
            // The decision approves a call that needs a mandatory approval (e.g. the
            // conversation user's consent) this approver cannot give. Nothing ran; the
            // pause is untouched and the call stays pending. Fixed text.
            return Response.status(Response.Status.FORBIDDEN).type(TEXT_PLAIN).entity(e.getMessage()).build();
        } catch (IConversationService.PlanMismatchException e) {
            // The decision named a plan (planHash) other than the pending one, or the
            // stored plan no longer verifies. Nothing ran; the pause is untouched.
            return Response.status(Response.Status.CONFLICT).type(TEXT_PLAIN)
                    .entity("The pending approval's plan is not the one this decision was made for (planHash does not match) — "
                            + "re-read approval-status and decide again.")
                    .build();
        } catch (IConversationService.PauseMismatchException e) {
            // The decision named a pause (pauseId) that is no longer the current one.
            // Fixed text: the current pause is untouched and awaits a fresh decision.
            return Response.status(Response.Status.CONFLICT).type(TEXT_PLAIN)
                    .entity("The pending approval changed since this decision was made (pauseId no longer current) — "
                            + "re-read approval-status and decide again.")
                    .build();
        } catch (IllegalStateException e) {
            // wrong state (already resumed/cancelled/timed out, agent not deployed).
            // Contract (docs/hitl.md): the 409 body names the CURRENT state so the
            // client knows why. Build it from the safe ConversationState enum — not
            // the raw exception message (avoids the CodeQL error-exposure sink while
            // preserving the documented, useful state hint).
            String currentState;
            try {
                currentState = conversationService.getConversationState(conversationId).name();
            } catch (RuntimeException lookupFailure) {
                currentState = "unknown";
            }
            return Response.status(Response.Status.CONFLICT).type(TEXT_PLAIN)
                    .entity("Conversation is not in a resumable state (current state: " + currentState
                            + ") — it may have been resumed, cancelled, or timed out already, or its agent is not deployed.")
                    .build();
        } catch (ResourceStoreException e) {
            // genuine infrastructure failure — the pause was restored by the service
            LOGGER.error("Resume failed for conversation " + sanitize(conversationId), e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).type(TEXT_PLAIN)
                    .entity("Failed to resume conversation.").build();
        }
    }

    @Override
    public Response getApprovalStatus(String conversationId, String detail) {
        String ownerId = validateConversationOwnership(conversationId, true);
        try {
            if ("full".equals(detail)) {
                // The whole snapshot is the response here, so only the pending batch's
                // resume-only fields — stripped below anyway — are left on the server.
                var snapshot = conversationService.getConversationMemorySnapshotForApprover(conversationId);
                boolean paused = snapshot.getConversationState() == ConversationState.AWAITING_HUMAN;
                // Approver-only callers (not owner, not admin) may read the full
                // memory only while the conversation is actually awaiting approval —
                // the approver role exists to decide pending approvals, not as a
                // universal read-everything grant over all conversations.
                if (!paused && !ownershipValidator.isAdmin(identity)
                        && !ownershipValidator.isOwner(identity, ownerId)) {
                    return Response.status(Response.Status.FORBIDDEN)
                            .entity("Full approval status is available to approvers only while the conversation "
                                    + "is awaiting approval — use the summary view")
                            .build();
                }
                // The approver's contract is the REDACTED arguments and preview.
                // Beyond the fingerprint (which digests the raw values the preview
                // redacts), this strips argumentsRaw, the frozen LLM transcript and
                // the running trace — all resume machinery carrying raw arguments —
                // and re-redacts the served fields through the CURRENT filter, so a
                // pause stored before a filter improvement stops leaking.
                // See ConversationMemoryUtilities#sanitizePendingToolCallsForApprover.
                var sanitized = ConversationMemoryUtilities.sanitizePendingToolCallsForApprover(snapshot);
                // Why a configuration was refused (vault references, a steered provider) and
                // the compiled system prompt are for the configuration's audience only, as
                // on the raw read. The errors before stripAuditData, which removes the
                // record strip() judges entries by.
                if (!ConfigurationDetailAudience.of(identity, resourceAccessGuard).sees(snapshot.getAgentId())) {
                    RestrictedTaskErrors.strip(sanitized);
                    ConversationMemoryUtilities.stripAuditData(sanitized);
                }
                return Response.ok(sanitized).build();
            }
            // The summary describes the pause, not the history: the tail read leaves the
            // step history (0.5-3 MB for a tool-using agent) on the server. This card
            // used to wait tens of seconds for it on a slow database link.
            var tail = conversationService.getConversationMemoryTail(conversationId);
            var snapshot = tail.snapshot();
            boolean paused = snapshot.getConversationState() == ConversationState.AWAITING_HUMAN;
            // Bookmark fields describe the pause — suppress them once the
            // conversation left AWAITING_HUMAN so stale fields (e.g. after a
            // cancel that predates bookmark clearing) never mislead dashboards.
            // approvalTimeout lets a UI render the auto-decision deadline
            // (pausedAt + approvalTimeout) without extra round trips.
            var summary = new LinkedHashMap<String, Object>();
            summary.put("conversationId", conversationId);
            summary.put("state", snapshot.getConversationState().name());
            summary.put("pausedAt", paused && snapshot.getHitlPausedAt() != null ? snapshot.getHitlPausedAt().toString() : "");
            // The id a decision passes back as HitlDecision.pauseId, so it applies only
            // to the pause the reviewer is looking at.
            summary.put("pauseId", paused && snapshot.getHitlPausedAt() != null ? HitlDecision.pauseIdOf(snapshot.getHitlPausedAt()) : "");
            // The plan hash a decision passes back as HitlDecision.planHash, so it
            // applies only to exactly the plan shown here (HitlPlanHash). Empty for a
            // pause committed before plan hashing, and for one whose hash could not be
            // computed (HitlPlanHash.UNAVAILABLE is not a plan a decision can name).
            String planHash = paused ? HitlPlanHash.presentable(snapshot.getHitlPlanHash()) : null;
            summary.put("planHash", planHash != null ? planHash : "");
            summary.put("pauseReason", paused && snapshot.getHitlPauseReason() != null ? snapshot.getHitlPauseReason() : "");
            summary.put("timeoutPolicy", paused && snapshot.getHitlTimeoutPolicy() != null ? snapshot.getHitlTimeoutPolicy().name() : "");
            // Only under a finite policy: a deadline that never fires is not one to render.
            String reportedTimeout = paused && snapshot.getHitlTimeoutPolicy() != null
                    ? HitlTimeoutPolicy.reportedTimeout(snapshot.getHitlTimeoutPolicy().name(), snapshot.getHitlApprovalTimeout())
                    : null;
            summary.put("approvalTimeout", reportedTimeout != null ? reportedTimeout : "");
            // Structured pauseDetails (Task 11) — computed at read time, never
            // persisted. Absent entirely once the conversation is no longer
            // paused, same suppression rule as the bookmark fields above.
            summary.put("pauseDetails", paused ? buildPauseDetails(conversationId, tail) : null);
            // The designer's approvalContext, rendered once at pause commit and
            // re-redacted here; applies to both pause types, hence outside pauseDetails.
            summary.put("approvalContext", paused ? ApprovalContextViews.toView(snapshot.getHitlApprovalContext()) : null);
            return Response.ok(summary).build();
        } catch (ResourceNotFoundException e) {
            return Response.status(Response.Status.NOT_FOUND).type(TEXT_PLAIN)
                    .entity("Conversation not found.").build();
        } catch (ResourceStoreException e) {
            LOGGER.error("Failed to read approval status for conversation " + sanitize(conversationId), e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).type(TEXT_PLAIN)
                    .entity("Failed to read approval status.").build();
        }
    }

    /**
     * Builds the structured {@code pauseDetails} object for a paused conversation
     * (Task 11) — computed at read time from the snapshot, never persisted.
     * TOOL_CALL pauses expose ONLY the redacted arguments (never
     * {@code argumentsRaw}); RULE pauses (and legacy null-pauseType snapshots)
     * expose the pause reason and the ACTIONS data of the paused step.
     */
    private Map<String, Object> buildPauseDetails(String conversationId, ConversationMemoryTail tail)
            throws ResourceStoreException, ResourceNotFoundException {
        var snapshot = tail.snapshot();
        String pauseType = snapshot.getHitlPauseType();
        if ("TOOL_CALL".equals(pauseType)) {
            return buildToolCallPauseDetails(conversationId, snapshot);
        }
        return buildRulePauseDetails(conversationId, tail);
    }

    private Map<String, Object> buildToolCallPauseDetails(String conversationId, ConversationMemorySnapshot snapshot) {
        var details = new LinkedHashMap<String, Object>();
        details.put("type", "TOOL_CALL");

        PendingToolCallBatch batch = snapshot.getHitlPendingToolCalls();
        List<PendingToolCall> pendingCalls = batch != null && batch.getCalls() != null
                ? batch.getCalls()
                : List.of();
        String pauseEpoch = batch != null ? batch.getPauseEpoch() : null;

        List<Map<String, Object>> calls = new ArrayList<>();
        List<String> outcomeUnknown = new ArrayList<>();
        for (PendingToolCall call : pendingCalls) {
            var callView = new LinkedHashMap<String, Object>();
            callView.put("callId", call.getCallId());
            callView.put("toolName", call.getToolName());
            callView.put("source", call.getSource());
            // ONLY the redacted, capped value is ever surfaced here — never
            // call.getArgumentsRaw() itself. Redacted through the CURRENT filter at
            // serve time: argumentsRedacted was computed once, at pause time, so a
            // pause stored before a filter improvement (e.g. the underscored
            // sk-ant fix) would otherwise keep serving its old, leaky redaction.
            HitlToolCallPreview.Shown shown = HitlToolCallPreview.shown(call);
            callView.put("arguments", shown.text());
            // A pause written before argsTruncated covered the shown copy is judged again
            // here, so its approver is told the call will not run (as the resume does).
            callView.put("argsTruncated", shown.truncated());
            callView.put("argsNotShownReason", shown.reason());
            callView.put("gateReason", call.getGateReason());
            // A call a mandatory, argument-aware rule gated: why it is asked and whose
            // decision it needs. Server-built text only; absent for every other call.
            if (call.isMandatory()) {
                callView.put("mandatoryReasonCode", call.getMandatoryReasonCode());
                callView.put("mandatoryApprover", call.getMandatoryApprover());
                callView.put("mandatorySummary", call.getMandatorySummary());
            }
            // The approver's honest replacement for guessing a method/path from a
            // tool name: what this call actually resolves to, already redacted at
            // gate time. requestPinned tells the caller whether that preview is
            // backed by a fingerprint that will be re-checked immediately before
            // execution (see IApiCallExecutor#resolve) — false for every non-http
            // tool, so a client must not read its absence as "this call is
            // somehow less real", only "there is nothing to preview here".
            callView.put("requestPinned", call.isRequestPinned());
            callView.put("requestPreview", toRequestPreviewView(call.getRequestPreview()));
            calls.add(callView);

            if (pauseEpoch != null && call.getCallId() != null) {
                hitlToolJournalStore.find(conversationId, pauseEpoch, call.getCallId())
                        .filter(entry -> entry.status() == IHitlToolJournalStore.Status.EXECUTING)
                        .ifPresent(entry -> outcomeUnknown.add(call.getCallId()));
            }
        }
        details.put("calls", calls);
        details.put("executedUngatedCalls",
                batch != null && batch.getExecutedUngatedCallNames() != null
                        ? batch.getExecutedUngatedCallNames()
                        : List.of());
        details.put("outcomeUnknown", outcomeUnknown);
        HitlReviewDetails.forToolCall(details, batch, pinnedHitlConfig(snapshot));
        return details;
    }

    /**
     * View of a {@link PendingToolCallBatch.ResolvedRequestPreview}, or
     * {@code null} when the call could not be resolved ahead of execution (every
     * non-http tool, and an http call whose config could not be previewed without
     * side effects — see {@code IApiCallExecutor#resolve}).
     * <p>
     * Explicit field-by-field like the rest of this method rather than handing back
     * the POJO for Jackson to serialize: this keeps the exposed shape under the
     * same review as {@code arguments} above, and the redaction already happened
     * before this object was ever persisted — nothing here is sensitive to begin
     * with, but the pattern of "build the view explicitly" stays uniform across
     * every field in {@code callView}.
     */
    private Map<String, Object> toRequestPreviewView(PendingToolCallBatch.ResolvedRequestPreview preview) {
        if (preview == null) {
            return null;
        }
        var view = new LinkedHashMap<String, Object>();
        // Serve-time re-redaction, same reasoning as the arguments field above:
        // the preview was redacted once, at gate time, with the filter of that
        // day. The method stays literal — a fixed verb, never user data.
        view.put("method", preview.getMethod());
        view.put("uri", UriRedactor.redactUri(preview.getUri()));
        view.put("queryParams", redactValues(preview.getQueryParams()));
        view.put("headers", redactValues(preview.getHeaders()));
        view.put("body", JsonArgumentRedactor.redactBody(preview.getBody()));
        view.put("bodyTruncated", preview.isBodyTruncated());
        return view;
    }

    /** Value-wise re-redaction of a preview map; keys are structural names. */
    private static Map<String, String> redactValues(Map<String, String> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        var redacted = new LinkedHashMap<String, String>(source.size());
        source.forEach((key, value) -> redacted.put(key, SecretRedactionFilter.redact(value)));
        return redacted;
    }

    private Map<String, Object> buildRulePauseDetails(String conversationId, ConversationMemoryTail tail)
            throws ResourceStoreException, ResourceNotFoundException {
        var details = new LinkedHashMap<String, Object>();
        details.put("type", "RULE");
        details.put("reason", tail.snapshot().getHitlPauseReason());
        details.put("actions", findPausedStepActions(conversationId, tail));
        HitlReviewDetails.forRule(details, tail.snapshot(), pinnedHitlConfig(tail.snapshot()));
        return details;
    }

    /**
     * {@link #findPausedStepActions(ConversationMemorySnapshot)} from the tail. A
     * rule pause stores its actions in the paused (last) step, so the tail's one
     * step answers it. Only when that step carries no actions does the search walk
     * further back — and then over the full history, loaded for that case alone, so
     * the answer is the one the full snapshot always gave.
     */
    private List<String> findPausedStepActions(String conversationId, ConversationMemoryTail tail)
            throws ResourceStoreException, ResourceNotFoundException {
        var actions = findPausedStepActions(tail.snapshot());
        if (actions.isEmpty() && !tail.holdsAllSteps()) {
            return findPausedStepActions(conversationService.getConversationMemorySnapshot(conversationId));
        }
        return actions;
    }

    /**
     * The ACTIONS data of the most recent (paused) conversation step — read-time
     * lookup over the snapshot's step history, no new persistence.
     * <p>
     * {@code ConversationMemorySnapshot.getConversationSteps()} is CHRONOLOGICAL,
     * index 0 being the oldest step. {@code convertConversationMemory} does count
     * down from {@code size() - 1}, which reads as a reversal — but it indexes a
     * {@code ConversationStepStack}, whose own {@code get(i)} already counts from
     * the most recent, so the two inversions cancel. {@code
     * convertConversationMemorySnapshot} relies on that too, pairing steps with the
     * chronological {@code conversationOutputs} by index.
     * <p>
     * Walking forward from index 0 therefore returned the FIRST step's actions, and
     * step 0 is the CONVERSATION_START turn — so a paused conversation reported
     * {@code ["CONVERSATION_START"]} as the actions that caused the pause, on every
     * rule pause, no matter which rule fired.
     * <p>
     * Within a step, {@code lifecycleTasks} preserve insertion order, so the LAST
     * matching "actions" entry is the most recent one (same semantics as
     * {@code IConversationStep.getLatestData}).
     */
    private List<String> findPausedStepActions(ConversationMemorySnapshot snapshot) {
        List<ConversationStepSnapshot> steps = snapshot.getConversationSteps();
        if (steps == null || steps.isEmpty()) {
            return List.of();
        }
        for (int i = steps.size() - 1; i >= 0; i--) {
            List<String> latestActionsInStep = null;
            for (WorkflowRunSnapshot workflow : steps.get(i).getWorkflows()) {
                for (ResultSnapshot data : workflow.getLifecycleTasks()) {
                    if ("actions".equals(data.getKey()) && data.getResult() instanceof List<?> actions) {
                        @SuppressWarnings("unchecked")
                        List<String> typed = (List<String>) actions;
                        latestActionsInStep = typed;
                    }
                }
            }
            if (latestActionsInStep != null) {
                return latestActionsInStep;
            }
        }
        return List.of();
    }

    @Override
    public List<PendingApprovalSummary> listPendingApprovals(Integer limit) {
        try {
            int effectiveLimit = limit != null ? limit : 200;
            // Owner-scoping (admins/approvers see all; others see only their own;
            // anonymous sees nothing) lives in HitlAccessGuard so the MCP surface
            // shares the exact same rule verbatim.
            return hitlAccessGuard.listScopedPendingApprovals(effectiveLimit);
        } catch (ResourceStoreException e) {
            throw new InternalServerErrorException(e.getMessage(), e);
        }
    }

    /**
     * Validates that the caller owns the conversation identified by
     * {@code conversationId}. Admin role bypasses the check. If the descriptor
     * cannot be loaded due to a store error, access is denied (fail-closed). A
     * soft-deleted conversation is checked against its archived descriptor; one
     * with no descriptor at all is a 404 for everyone but an admin (see
     * {@link ConversationAccessGuard#requireConversationOwner}).
     */
    private void validateConversationOwnership(String conversationId) {
        validateConversationOwnership(conversationId, false);
    }

    /**
     * @param hitlOperation
     *            if true, uses strict ownership + approver role check
     * @return the conversation owner's userId; {@code null} for a legacy unowned
     *         conversation or for an admin addressing one without a descriptor (the
     *         actual operation then handles the 404)
     */
    private String validateConversationOwnership(String conversationId, boolean hitlOperation) {
        if (hitlOperation) {
            // Strict HITL ownership (owner/admin/approver, fail-closed on a missing
            // descriptor) is shared with the MCP surface via HitlAccessGuard.
            return hitlAccessGuard.requireConversationHitlAccess(conversationId);
        }
        // Plain owner-or-admin access is shared with the MCP surface via
        // ConversationAccessGuard, so REST and MCP cannot drift apart on who may
        // read or drive a conversation.
        return conversationAccessGuard.requireConversationOwner(conversationId);
    }

    @Override
    public Response resetState(String conversationId, String targetState) {
        if (!"READY".equalsIgnoreCase(targetState)) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", "Only READY is supported as target state"))
                    .build();
        }
        try {
            var snapshot = conversationMemoryStore.loadConversationMemorySnapshot(conversationId);
            if (snapshot == null) {
                // The store answers null for an unknown id; dereferencing it was a 500.
                throw new NotFoundException("Conversation not found");
            }
            var currentState = snapshot.getConversationState();
            if (currentState == ConversationState.IN_PROGRESS) {
                return Response.status(Response.Status.CONFLICT)
                        .entity(Map.of("error", "Cannot reset while conversation is IN_PROGRESS"))
                        .build();
            }
            if (currentState == ConversationState.ENDED) {
                return Response.status(Response.Status.CONFLICT)
                        .entity(Map.of("error", "Cannot reset an ENDED conversation"))
                        .build();
            }
            if (currentState == ConversationState.READY) {
                return Response.ok(Map.of("message", "Conversation already in READY state")).build();
            }
            if (!conversationService.resetConversationState(conversationId, currentState, ConversationState.READY)) {
                // The state moved on between the read above and the reset — a turn
                // started, the conversation was ended or resumed. Nothing was written.
                return Response.status(Response.Status.CONFLICT)
                        .entity(Map.of("error", "Conversation state changed while resetting it — read it again and retry"))
                        .build();
            }
            LOGGER.infof("Admin reset conversation %s from %s to READY", conversationId, currentState);
            return Response.ok(Map.of("message", "State reset from " + currentState + " to READY")).build();
        } catch (ResourceStoreException e) {
            LOGGER.errorf(e, "Failed to reset conversation state for %s", conversationId);
            throw new InternalServerErrorException("Failed to reset state");
        } catch (ResourceNotFoundException e) {
            throw new NotFoundException("Conversation not found: " + conversationId);
        }
    }
}
