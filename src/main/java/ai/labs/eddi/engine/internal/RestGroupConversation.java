/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;
import ai.labs.eddi.configs.groups.IGroupConversationStore;

import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.SharedTaskList;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.internal.groups.ReviewRefusalException;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionEventListener;
import ai.labs.eddi.engine.lifecycle.model.ControlSignal;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.api.IRestGroupConversation;
import ai.labs.eddi.engine.groups.budget.TeamBudgetRefusedException;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink;
import ai.labs.eddi.engine.hitl.HitlAccessGuard;
import ai.labs.eddi.engine.hitl.HitlPlanBinding;
import ai.labs.eddi.engine.hitl.HitlPlanHash;
import ai.labs.eddi.engine.hitl.context.ApprovalContextViews;
import ai.labs.eddi.engine.internal.groups.GroupAttachmentLimits;
import ai.labs.eddi.engine.internal.groups.GroupQuestionLimits;
import ai.labs.eddi.engine.internal.groups.HumanTieBreakEngine;
import ai.labs.eddi.engine.internal.groups.PendingHumanInputView;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.model.PendingApprovalSummary;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.security.GroupHumanMembers;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.utils.RestUtilities;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import io.smallrye.common.annotation.RunOnVirtualThread;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.sse.Sse;
import jakarta.ws.rs.sse.SseEventSink;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import jakarta.ws.rs.NotFoundException;
import static ai.labs.eddi.engine.exception.SneakyThrow.sneakyThrow;
import static ai.labs.eddi.engine.internal.groups.GroupQuestionLimits.rejectionReason;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;
import static jakarta.ws.rs.core.MediaType.TEXT_PLAIN;

/**
 * REST implementation for group conversation operations.
 * <p>
 * The endpoints that run discussion work inline &mdash; {@code discuss},
 * {@code followUpWithMember}, {@code continueDiscussion},
 * {@code approveGroupPhase}, {@code submitHumanInput} and
 * {@code approveGroupPhaseStreaming} &mdash; are {@link RunOnVirtualThread}: on
 * a worker thread each held one of the pool's ~200 platform threads for an
 * entire multi-agent discussion, every member turn and LLM call included, which
 * is the ceiling conversation turns no longer have. The member turns themselves
 * already run on virtual threads. {@link #identity} is the request-scoped
 * proxy, which Quarkus keeps resolvable on the request's virtual thread.
 *
 * @author ginccc
 */
@ApplicationScoped
@OrgBound
public class RestGroupConversation implements IRestGroupConversation {

    private static final Logger LOGGER = Logger.getLogger(RestGroupConversation.class);

    private final IGroupConversationService groupConversationService;
    private final IJsonSerialization jsonSerialization;
    private final SecurityIdentity identity;
    private final OwnershipValidator ownershipValidator;
    private final ExecutorService executorService = Executors.newVirtualThreadPerTaskExecutor();
    private final HitlAccessGuard hitlAccessGuard;
    private final ResourceAccessGuard resourceAccessGuard;

    /**
     * Carries the caller onto {@link #executorService}, the one place this class
     * hands discussion work to a thread of its own: see
     * {@link #continueDiscussionStreaming}.
     */
    private final CallerIdentityContext callerIdentityContext;

    /**
     * The limits a 1:1 upload is held to, re-checked for a discussion's inline
     * attachments before anything is decoded or stored — see
     * {@link GroupAttachmentLimits}. Field-injected so the constructor the tests
     * use stays as it is; the initialisers are the shipped defaults.
     */
    @ConfigProperty(name = "eddi.attachments.max-size-bytes", defaultValue = "20971520")
    long maxAttachmentBytes = 20_971_520L;

    @ConfigProperty(name = "eddi.attachments.max-per-conversation", defaultValue = "50")
    int maxAttachmentsPerConversation = 50;

    @ConfigProperty(name = "eddi.attachments.max-total-bytes-per-conversation", defaultValue = "104857600")
    long maxAttachmentBytesPerConversation = 104_857_600L;

    /**
     * The shared SSE transport the discussion streams write through — the same one
     * the agent turn stream uses. Field-injected with an unmetered default so the
     * constructor the tests use stays as it is.
     */
    @Inject
    SseStreams sseStreams = SseStreams.unmetered();

    /**
     * As on the agent stream: {@code eddi.streaming.keepalive-interval-seconds}.
     */
    @ConfigProperty(name = "eddi.streaming.keepalive-interval-seconds", defaultValue = RestAgentEngineStreaming.DEFAULT_KEEPALIVE_INTERVAL_SECONDS)
    int keepAliveIntervalSeconds = RestAgentEngineStreaming.DEFAULT_KEEPALIVE_INTERVAL;

    @Inject
    public RestGroupConversation(IGroupConversationService groupConversationService,
            IJsonSerialization jsonSerialization,
            SecurityIdentity identity,
            OwnershipValidator ownershipValidator,
            HitlAccessGuard hitlAccessGuard,
            ResourceAccessGuard resourceAccessGuard,
            CallerIdentityContext callerIdentityContext) {
        this.groupConversationService = groupConversationService;
        this.jsonSerialization = jsonSerialization;
        this.identity = identity;
        this.ownershipValidator = ownershipValidator;
        this.hitlAccessGuard = hitlAccessGuard;
        this.resourceAccessGuard = resourceAccessGuard;
        this.callerIdentityContext = callerIdentityContext;
    }

    /**
     * The USE gate on running a group: the group-level twin of {@code POST
     * /agents/{id}/start}.
     * <p>
     * A discussion (or a continuation round) fans the question out to every member
     * agent, at the group owner's cost, and the member turns themselves run below
     * the agent USE gate because no interactive caller exists for them. The group
     * save path checks USE on every member agent for the author; this check is what
     * stops anybody else from borrowing that authority by naming a group id they
     * were never given. A no-op while workspaces are not enforced.
     */
    private void requireGroupUseAccess(String groupId) {
        resourceAccessGuard.requireUseAccess(groupId, "group");
    }

    /**
     * The USE gate on resuming a paused discussion. An approval resumes the run —
     * every remaining member turn, at the group owner's cost — so an owner whose
     * access to the group was revoked while it was paused must not be able to drive
     * it to completion. Admins and designated approvers decide approvals by role,
     * independently of group access, and keep doing so.
     */
    private void requireResumeUseAccess(String groupId) {
        if (ownershipValidator.isAdmin(identity) || ownershipValidator.isApprover(identity)) {
            return;
        }
        requireGroupUseAccess(groupId);
    }

    @PreDestroy
    void shutdown() {
        executorService.shutdown();
        try {
            if (!executorService.awaitTermination(10, TimeUnit.SECONDS)) {
                executorService.shutdownNow();
            }
        } catch (InterruptedException e) {
            executorService.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Load a group conversation and verify it belongs to the group in the path.
     * Throws {@link IResourceStore.ResourceNotFoundException} on mismatch so each
     * caller's existing not-found handling (404 or SSE error) applies uniformly.
     */
    private GroupConversation loadInGroup(String groupId, String gcId)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        GroupConversation gc;
        try {
            gc = groupConversationService.readGroupConversation(gcId);
        } catch (IllegalArgumentException e) {
            // Scoped deliberately to the id lookup ONLY. A malformed id reaches the
            // storage layer's ObjectId parser, whose message embeds the raw caller string
            // ("invalid hexadecimal representation of an ObjectId: [...]") and would be
            // echoed by the global mapper — a reflected-value sink. A malformed id cannot
            // name a conversation, so "not found" is the honest answer. Catching this any
            // wider would mask a genuine internal IllegalArgumentException as a 404.
            LOGGER.infof("Malformed group conversation id: %s", sanitize(gcId));
            throw new IResourceStore.ResourceNotFoundException("Group conversation not found.");
        }
        if (gc.getGroupId() == null || !gc.getGroupId().equals(groupId)) {
            // Curated body: the caller-supplied groupId/gcId are never reflected back
            // (CodeQL reflected-value/XSS) — several callers echo e.getMessage() into the
            // 404. The detail is logged server-side with both ids sanitized.
            LOGGER.infof("Group conversation %s does not belong to group %s", sanitize(gcId), sanitize(groupId));
            throw new IResourceStore.ResourceNotFoundException("Group conversation not found.");
        }
        return gc;
    }

    /** {@link GroupAttachmentLimits} with this deployment's limits. */
    private String attachmentRejectionReason(DiscussRequest request) {
        return GroupAttachmentLimits.rejectionReason(request.attachments(), maxAttachmentBytes, maxAttachmentsPerConversation,
                maxAttachmentBytesPerConversation);
    }

    /**
     * Client-safe text for a quota refusal at materialization — names the scope,
     * never the store's message.
     */
    private static String quotaRejection(IGroupConversationService.GroupAttachmentRejectedException e) {
        return GroupAttachmentLimits.quotaRejection(e.getScope());
    }

    /**
     * A spent team budget: 409 with the refusal's own text (docs/team-budgets.md).
     * Unlike the curated bodies elsewhere in this class, this message is written
     * for the caller by {@code TeamBudgetService} (team name, spend, cap, reset
     * instant and what an administrator can do). It names the team by its display
     * name and by its <em>stored</em> group id &mdash; the id a successful group
     * read already resolved before admission ran, which the exhausted message's
     * administrator {@code PUT} path needs &mdash; and carries no raw request text.
     * Caught before {@link IGroupConversationService.GroupDiscussionException}, its
     * parent, whose canned "must be COMPLETED" text would name the wrong cause.
     */
    private static Response budgetRefused(TeamBudgetRefusedException e) {
        return Response.status(Response.Status.CONFLICT).type(TEXT_PLAIN).entity(budgetRefusalText(e)).build();
    }

    /**
     * 409 for a discussion that lost its email approval gate, with the reason: the
     * canned wrong-state texts would invite a retry that can never succeed.
     */
    private static Response emailGateLost(String gcId) {
        LOGGER.warnf("Group conversation %s refused: it lost its email approval gate", sanitize(gcId));
        return Response.status(Response.Status.CONFLICT).type(TEXT_PLAIN)
                .entity(IGroupConversationService.GroupEmailGateLostException.MESSAGE).build();
    }

    private static String budgetRefusalText(TeamBudgetRefusedException e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? "The team's budget does not allow new work right now." : message;
    }

    /**
     * 409 for a {@link IGroupConversationService.DiscussionRefusedException}: the
     * refusal's own text (written by the engine for the caller, no request text)
     * with the id of the discussion it ended, which {@code Location} also names.
     */
    static Response discussionRefused(String groupId, IGroupConversationService.DiscussionRefusedException e) {
        var response = Response.status(Response.Status.CONFLICT).type(TEXT_PLAIN).entity(e.callerMessage());
        String gcId = e.getGroupConversationId();
        if (gcId != null && RestUtilities.isValidId(gcId) && RestUtilities.isValidId(groupId)) {
            response.location(URI.create("/groups/" + groupId + "/conversations/" + gcId));
        }
        return response.build();
    }

    private static Response badRequest(String reason) {
        return Response.status(Response.Status.BAD_REQUEST).type(TEXT_PLAIN).entity(reason).build();
    }

    @Override
    @RunOnVirtualThread
    public Response discuss(String groupId, DiscussRequest request) {
        if (request == null) {
            return badRequest("A request body is required.");
        }
        String rejection = rejectionReason(request.question(), request.userId());
        if (rejection == null) {
            rejection = attachmentRejectionReason(request);
        }
        if (rejection != null) {
            return badRequest(rejection);
        }
        requireGroupUseAccess(groupId);
        try {
            String userId = ownershipValidator.validateAndResolveUserId(identity, request.userId());
            if (userId == null || userId.isBlank())
                userId = "anonymous";
            List<Attachment> attachments = GroupAttachmentLimits.toAttachments(request.attachments());
            GroupConversation gc = attachments == null
                    ? groupConversationService.discuss(groupId, request.question(), userId, 0)
                    : groupConversationService.discuss(groupId, request.question(), userId, 0, null, attachments);
            URI location = URI.create("/groups/" + groupId + "/conversations/" + gc.getId());
            return Response.created(location).entity(gc).build();
        } catch (IGroupConversationService.DiscussionRefusedException e) {
            // A deterministic refusal before any member turn (the document split's cost
            // estimate): its message is written for the caller, with both amounts, and
            // the discussion it ended is named in the body and in Location.
            LOGGER.infof("Group discussion refused for group %s: %s", sanitize(groupId), sanitize(e.getMessage()));
            return discussionRefused(groupId, e);
        } catch (IGroupConversationService.GroupAttachmentRejectedException e) {
            LOGGER.infof("Group discussion rejected (attachment %s quota) for group %s", e.getScope(), sanitize(groupId));
            return badRequest(quotaRejection(e));
        } catch (TeamBudgetRefusedException e) {
            LOGGER.infof("Group discussion refused (team budget, %s) for group %s", e.reason(), sanitize(groupId));
            return budgetRefused(e);
        } catch (IGroupConversationService.GroupMembersUnresolvableException e) {
            // GR4: fixed text written for the caller, carrying no ids.
            LOGGER.infof("Group discussion refused for group %s: no member can take a turn", sanitize(groupId));
            return Response.status(422).type(TEXT_PLAIN).entity(e.getMessage()).build();
        } catch (IGroupConversationService.GroupDepthExceededException e) {
            // Curated bodies throughout this class: the raw exception text is never
            // returned to the caller (CodeQL: information exposure / reflected value —
            // several of these messages used to embed the caller-supplied groupId/gcId).
            // The detail is logged server-side with the ids sanitized.
            LOGGER.infof("Group discussion rejected (depth) for group %s", sanitize(groupId));
            return Response.status(Response.Status.BAD_REQUEST).type(TEXT_PLAIN)
                    .entity("Maximum group nesting depth exceeded.").build();
        } catch (IResourceStore.ResourceNotFoundException e) {
            LOGGER.infof("Group discussion → not found for group %s", sanitize(groupId));
            return Response.status(Response.Status.NOT_FOUND).type(TEXT_PLAIN)
                    .entity("Group not found.").build();
        } catch (IllegalArgumentException e) {
            // Usually a malformed groupId: it reaches the storage layer's ObjectId parser,
            // whose message embeds the raw caller string and would be echoed by the global
            // mapper. discuss() has no loadInGroup to scope this to the id lookup, so log
            // the full exception — a genuine internal IllegalArgumentException must stay
            // diagnosable rather than vanish behind a "not found".
            LOGGER.error("Group discussion rejected for group " + sanitize(groupId)
                    + " (malformed id, or an internal IllegalArgumentException)", e);
            return Response.status(Response.Status.NOT_FOUND).type(TEXT_PLAIN)
                    .entity("Group not found.").build();
        } catch (Exception e) {
            LOGGER.errorf("Group discussion failed: %s", e.getMessage());
            throw sneakyThrow(e);
        }
    }

    /**
     * The 400 body of an invalid approval request, on both the plain and the
     * streaming path: which field was refused and why, because the caller needs it
     * to correct the request (a fixed "unknown task id" text named the wrong cause
     * for every review-field refusal). The rule is the same for both: only a
     * {@link ReviewRefusalException} - the review validation's own message, written
     * for the caller, control characters stripped and capped at 300 characters - is
     * returned; any other {@code IllegalArgumentException} (its message was not
     * written for a caller and may carry internal or request data) gets the fixed
     * hint.
     */
    static String invalidApprovalDetail(IllegalArgumentException e) {
        if (e instanceof ReviewRefusalException && e.getMessage() != null && !e.getMessage().isBlank()) {
            return "Invalid approval request: " + e.getMessage();
        }
        // Strict plan binding's refusal: its message is fixed text that names the
        // planHash field and no value, so it is appended like a review refusal's.
        if (e instanceof HitlPlanBinding.PlanHashRequired) {
            return "Invalid approval request: " + e.getMessage();
        }
        return "Invalid approval request: an unknown task id was referenced, or a task is not awaiting approval.";
    }

    @Override
    public void discussStreaming(String groupId, DiscussRequest request, SseEventSink eventSink, Sse sse) {
        SseChannel channel = openGroupStream(eventSink, sse);
        try {
            discussStreaming(groupId, request, channel);
        } catch (RuntimeException e) {
            releaseIfUnused(channel);
            throw e;
        }
    }

    private void discussStreaming(String groupId, DiscussRequest request, SseChannel channel) {
        String rejection = request == null ? "A request body is required." : rejectionReason(request.question(), request.userId());
        if (rejection == null) {
            rejection = attachmentRejectionReason(request);
        }
        if (rejection != null) {
            String reason = rejection;
            endStream(channel, SseChannel.CloseReason.FAILED, () -> sendErrorEvent(channel, reason));
            return;
        }
        // Thrown, not turned into an SSE event: nothing has been written to the sink
        // yet, so the refusal still reaches the client as a plain 403 — the same
        // contract continueDiscussionStreaming has for its ownership check.
        requireGroupUseAccess(groupId);
        admitted(channel);
        try {
            String userId = ownershipValidator.validateAndResolveUserId(identity, request.userId());
            if (userId == null || userId.isBlank())
                userId = "anonymous";

            var listener = createStreamingListener(channel);
            List<Attachment> attachments = GroupAttachmentLimits.toAttachments(request.attachments());
            if (attachments == null) {
                groupConversationService.startAndDiscussAsync(groupId, request.question(), userId, listener);
            } else {
                groupConversationService.startAndDiscussAsync(groupId, request.question(), userId, listener, attachments);
            }

        } catch (IGroupConversationService.GroupAttachmentRejectedException e) {
            LOGGER.infof("Group streaming discussion rejected (attachment %s quota) for group %s", e.getScope(), sanitize(groupId));
            endStream(channel, SseChannel.CloseReason.FAILED, () -> sendErrorEvent(channel, quotaRejection(e)));
        } catch (TeamBudgetRefusedException e) {
            LOGGER.infof("Group streaming discussion refused (team budget, %s) for group %s", e.reason(), sanitize(groupId));
            endStream(channel, SseChannel.CloseReason.FAILED, () -> sendErrorEvent(channel, budgetRefusalText(e)));
        } catch (IGroupConversationService.GroupMembersUnresolvableException e) {
            LOGGER.infof("Group streaming discussion refused for group %s: no member can take a turn", sanitize(groupId));
            endStream(channel, SseChannel.CloseReason.FAILED, () -> sendErrorEvent(channel, e.getMessage()));
        } catch (IResourceStore.ResourceNotFoundException e) {
            // Curated event text: the SSE body is rendered by the chat UI, so never push
            // the raw message (it used to embed the caller-supplied groupId).
            LOGGER.infof("Group streaming discussion → not found for group %s: %s", sanitize(groupId), e.getMessage());
            endStream(channel, SseChannel.CloseReason.FAILED, () -> sendErrorEvent(channel, "Group not found."));
        } catch (Exception e) {
            LOGGER.errorf("Group streaming discussion failed: %s", e.getMessage());
            endStream(channel, SseChannel.CloseReason.FAILED, () -> sendErrorEvent(channel, "Group discussion could not be started."));
        }
    }

    @Override
    public GroupConversation readGroupConversation(String groupId, String groupConversationId) {
        try {
            GroupConversation gc = loadInGroup(groupId, groupConversationId);
            // Strict (L2): an unowned record is an administrator's to read, as it already
            // is to continue, close or delete — a transcript is not less private than
            // the right to append to it.
            ownershipValidator.requireOwnerOrAdminStrict(identity, gc.getUserId(), "group conversation");
            // The pause's approvalContext rides on this document: served through the
            // current filter.
            gc.setHitlApprovalContext(ApprovalContextViews.reRedacted(gc.getHitlApprovalContext()));
            return gc;
        } catch (ForbiddenException e) {
            throw e;
        } catch (IResourceStore.ResourceNotFoundException | IResourceStore.ResourceStoreException e) {
            throw sneakyThrow(e);
        }
    }

    @Override
    public Response deleteGroupConversation(String groupId, String groupConversationId) {
        try {
            GroupConversation gc = loadInGroup(groupId, groupConversationId);
            // Strict: deletion is irreversible, so a legacy record that names no owner is
            // an administrator's to remove — not, as requireOwnerOrAdmin would have it,
            // every authenticated caller's.
            ownershipValidator.requireOwnerOrAdminStrict(identity, gc.getUserId(), "group conversation");
            groupConversationService.deleteGroupConversation(groupConversationId);
            return Response.ok().build();
        } catch (ForbiddenException e) {
            throw e;
        } catch (IGroupConversationService.GroupDiscussionException e) {
            // Another operation (follow-up / continue / close) is mid-flight, or a
            // dynamically created agent could not be cleaned up yet — a retryable
            // conflict, not a server error. Curated body: never surface the raw exception
            // text to the client (CodeQL: information exposure through an error message);
            // the detail is logged server-side with the id sanitized.
            LOGGER.infof("Delete of group conversation %s conflicted: %s",
                    sanitize(groupConversationId), sanitize(e.getMessage()));
            return Response.status(Response.Status.CONFLICT).type(TEXT_PLAIN)
                    .entity("Group conversation is busy — another operation is in progress, or its agents are still being cleaned up. Please retry.")
                    .build();
        } catch (IResourceStore.ResourceNotFoundException | IResourceStore.ResourceStoreException e) {
            throw sneakyThrow(e);
        }
    }

    @Override
    public List<GroupConversation> listGroupConversations(String groupId, Integer index, Integer limit, Boolean mine) {
        try {
            // Owned conversations only, unless admin — and restricted IN THE QUERY, so
            // index/limit page through the caller's own conversations. Filtering the
            // fetched page afterwards gave a non-admin short or empty pages while their
            // conversations sat further back (the Workforce history's missing rows).
            // mine=true applies the same restriction to an admin (the Workforce sidebar).
            if (ownershipValidator.isAuthEnabled() && identity != null && !identity.isAnonymous()
                    && (Boolean.TRUE.equals(mine) || !identity.hasRole("eddi-admin"))) {
                // A nameless principal owns nothing — an empty list, not an NPE.
                String callerId = OwnershipValidator.principalName(identity);
                if (callerId == null) {
                    return List.of();
                }
                return groupConversationService.listGroupConversations(groupId, callerId, index, limit).stream()
                        .filter(gc -> callerId.equals(gc.getUserId()))
                        .toList();
            }
            return groupConversationService.listGroupConversations(groupId, index, limit);
        } catch (IResourceStore.ResourceStoreException e) {
            throw sneakyThrow(e);
        }
    }

    @Override
    @RunOnVirtualThread
    public Response followUpWithMember(String groupId, String gcId, FollowUpRequest request) {
        // Reject an incomplete body up front: without this a missing targetAgentId NPEs
        // during member resolution and surfaces as a 500 rather than a 400. Then the
        // same ceilings as discuss() — see GroupQuestionLimits.
        if (request == null) {
            return badRequest("Both 'question' and 'targetAgentId' are required.");
        }
        String rejection = GroupQuestionLimits.followUpRejectionReason(request.question(), request.targetAgentId(), request.userId());
        if (rejection != null) {
            return badRequest(rejection);
        }
        try {
            GroupConversation gc = loadInGroup(groupId, gcId);
            // Strict, as for delete: a follow-up runs a member agent and writes the
            // transcript, so a legacy record that names no owner is an administrator's
            // to drive — not every authenticated caller's, as requireOwnerOrAdmin would
            // have it (L9 of the 2026-10-15 security review).
            ownershipValidator.requireOwnerOrAdminStrict(identity, gc.getUserId(), "group conversation");
            // A follow-up runs a member agent at the group's cost, like a continuation:
            // owning the transcript is not the same as still being allowed to run it.
            requireGroupUseAccess(groupId);
            if (gc.getDepth() > 0) {
                return nestedChildRefused();
            }
            GroupConversation result = groupConversationService.followUpWithMember(gcId, request.targetAgentId(), request.question());
            return Response.ok(result).build();
        } catch (ForbiddenException e) {
            throw e;
        } catch (IGroupConversationService.GroupMemberNotFoundException e) {
            // A typo'd / non-member agent — a client error, not a conflict. 404, curated:
            // the exception text carries the member list (server data), never the caller
            // id.
            LOGGER.infof("Follow-up on %s → target not a member: %s", sanitize(gcId), sanitize(e.getMessage()));
            return Response.status(Response.Status.NOT_FOUND).type(TEXT_PLAIN)
                    .entity("The target agent is not a member of this group conversation.").build();
        } catch (IGroupConversationService.GroupTimeoutException e) {
            LOGGER.warn("Follow-up on " + sanitize(gcId) + " timed out", e);
            return Response.status(Response.Status.GATEWAY_TIMEOUT).type(TEXT_PLAIN)
                    .entity("The member agent did not respond in time. Try again.").build();
        } catch (IGroupConversationService.GroupExecutionException e) {
            // A member agent / model call failed — an upstream-dependency failure, 5xx, not
            // a retryable "conflict". Log the full cause; the client gets a curated body.
            LOGGER.error("Follow-up on " + sanitize(gcId) + " failed to execute", e);
            return Response.status(Response.Status.BAD_GATEWAY).type(TEXT_PLAIN)
                    .entity("The follow-up could not be completed because the member agent could not be reached.")
                    .build();
        } catch (IGroupConversationService.GroupCostCeilingExceededException e) {
            LOGGER.infof("Follow-up on %s refused: the discussion's cost ceiling is spent", sanitize(gcId));
            return Response.status(Response.Status.CONFLICT).type(TEXT_PLAIN)
                    .entity("The follow-up was refused: this discussion has already reached its cost ceiling "
                            + "(protocol.maxCostPerDiscussion).")
                    .build();
        } catch (TeamBudgetRefusedException e) {
            LOGGER.infof("Follow-up on %s refused (team budget, %s)", sanitize(gcId), e.reason());
            return budgetRefused(e);
        } catch (IGroupConversationService.GroupEmailGateLostException e) {
            return emailGateLost(gcId);
        } catch (IGroupConversationService.GroupDiscussionException e) {
            // Base type now means only a state / concurrency conflict.
            LOGGER.infof("Follow-up on %s conflicted: %s", sanitize(gcId), sanitize(e.getMessage()));
            return Response.status(Response.Status.CONFLICT).type(TEXT_PLAIN)
                    .entity("The follow-up could not be applied: the conversation must be COMPLETED and have no "
                            + "other operation in progress.")
                    .build();
        } catch (IResourceStore.ResourceNotFoundException e) {
            return Response.status(Response.Status.NOT_FOUND).type(TEXT_PLAIN)
                    .entity("Group conversation not found.").build();
        } catch (Exception e) {
            LOGGER.errorf("Follow-up with member failed: %s", e.getMessage());
            throw sneakyThrow(e);
        }
    }

    @Override
    public Response cancelDiscussion(String groupId, String gcId) {
        String ownerId = hitlAccessGuard.requireGroupConversationHitlAccess(groupId, gcId);
        try {
            if (!hitlAccessGuard.mayCancelExecuting(ownerId)) {
                // A caller who is only an approver: the role decides pauses, it does
                // not stop another user's running discussion (parity with the 1:1
                // surface). The paused-only cancel is one CAS on the paused state, so
                // a resume landing in between cannot turn it into a stop of a running
                // discussion. And the approver gets a receipt, not the transcript —
                // their full-read window is the approval pause, which is now over.
                if (!groupConversationService.cancelPausedDiscussion(gcId, ControlSignal.CANCEL_GRACEFUL)) {
                    LOGGER.warnf("Cancel of group conversation %s refused: the caller holds only the approver role "
                            + "and the discussion is not awaiting a decision", sanitize(gcId));
                    throw new ForbiddenException(
                            "Access denied: an approver may only cancel a group discussion that is awaiting a decision");
                }
                return Response.ok(stateReceipt(GroupConversation.GroupConversationState.CANCELLED)).build();
            }
            boolean cancelled = groupConversationService.cancelDiscussion(gcId, ControlSignal.CANCEL_GRACEFUL);
            if (!cancelled) {
                // Terminal state or lost a concurrent state race — report honestly
                // instead of a 200 that implies the cancel took effect.
                return Response.status(Response.Status.CONFLICT)
                        .entity("Group conversation is already in a terminal state — nothing to cancel")
                        .build();
            }
            var gc = groupConversationService.readGroupConversation(gcId);
            // K2: a running discussion was signalled and stops before its next member
            // turn — say so (202) instead of a 200 that reads as "cancelled".
            return Response.status(isRunning(gc) ? Response.Status.ACCEPTED : Response.Status.OK).entity(gc).build();
        } catch (ForbiddenException e) {
            throw e;
        } catch (IResourceStore.ResourceNotFoundException
                | IGroupConversationStore.GroupConversationGoneException e) {
            // Curated body: GroupConversationGoneException embeds the caller-supplied
            // gcId — never reflect it (CodeQL reflected-value/XSS) and never echo the
            // raw exception text; the detail is logged server-side with the id sanitized
            // (parity with RestAgentEngine).
            LOGGER.infof("Cancel of group conversation %s → not found: %s", sanitize(gcId), e.getMessage());
            return Response.status(Response.Status.NOT_FOUND).type(TEXT_PLAIN)
                    .entity("Group conversation not found.").build();
        } catch (Exception e) {
            LOGGER.error("Failed to cancel group conversation " + sanitize(gcId), e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).type(TEXT_PLAIN)
                    .entity("Failed to cancel group discussion.").build();
        }
    }

    /**
     * Whether a discussion is still running (a cancel of it has not landed yet).
     */
    static boolean isRunning(GroupConversation gc) {
        var state = gc != null ? gc.getState() : null;
        return state == GroupConversation.GroupConversationState.IN_PROGRESS
                || state == GroupConversation.GroupConversationState.SYNTHESIZING
                || state == GroupConversation.GroupConversationState.CREATED;
    }

    /** Upper bound for the free-text reviewer note persisted with a decision. */
    private static final int MAX_HITL_NOTE_LENGTH = HitlDecision.MAX_NOTE_LENGTH;
    private static final String PAUSE_CHANGED_MESSAGE = "The pending approval changed since this decision was made "
            + "(pauseId no longer current) — re-read approval-status and decide again.";
    private static final String PLAN_CHANGED_MESSAGE = "The pending approval's plan is not the one this decision was made for "
            + "(planHash does not match) — re-read approval-status and decide again.";

    @Override
    @RunOnVirtualThread
    public Response approveGroupPhase(String groupId, String gcId, GroupApprovalRequest request) {
        if (request == null || request.getDecision() == null || request.getDecision().getVerdict() == null) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity("Request body must include a 'decision' with a 'verdict' field (APPROVED or REJECTED)")
                    .build();
        }
        if (request.getDecision().getNote() != null
                && request.getDecision().getNote().length() > MAX_HITL_NOTE_LENGTH) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity("Decision note exceeds the maximum length of " + MAX_HITL_NOTE_LENGTH + " characters")
                    .build();
        }
        validateGroupConversationOwnership(groupId, gcId);
        requireResumeUseAccess(groupId);
        setDecidedByFromIdentity(request);
        try {
            var gc = groupConversationService.resumeDiscussion(gcId, request, null);
            // The result is re-read after the resume was enqueued, so it can already
            // hold member turns produced after the approval — outside an approver-only
            // caller's read window (the streaming twin draws the same line).
            return Response.ok(readableResult(gc)).build();
        } catch (IResourceStore.ResourceModifiedException e) {
            // Curated bodies throughout (parity with RestAgentEngine): the HTTP status
            // carries the outcome; the raw exception text (and any caller-supplied id
            // it embeds) is logged server-side, never reflected to the client.
            return Response.status(Response.Status.CONFLICT).type(TEXT_PLAIN)
                    .entity("The group conversation was modified concurrently — reload and retry.").build();
        } catch (IResourceStore.ResourceNotFoundException
                | IGroupConversationStore.GroupConversationGoneException e) {
            // deleted concurrently — a genuine 404, not a state conflict
            LOGGER.infof("Approve of group conversation %s → not found: %s", sanitize(gcId), e.getMessage());
            return Response.status(Response.Status.NOT_FOUND).type(TEXT_PLAIN)
                    .entity("Group conversation not found.").build();
        } catch (IGroupConversationService.GroupPlanMismatchException e) {
            // The decision named a plan (planHash) other than the pending one.
            LOGGER.infof("Approve of group conversation %s rejected (plan changed)", sanitize(gcId));
            return Response.status(Response.Status.CONFLICT).type(TEXT_PLAIN)
                    .entity(PLAN_CHANGED_MESSAGE).build();
        } catch (IGroupConversationService.GroupPauseMismatchException e) {
            // The decision named a pause (pauseId) that is no longer current: the
            // discussion is still awaiting approval, but on something the reviewer
            // never saw. Same 409 as the conversation resume endpoint.
            LOGGER.infof("Approve of group conversation %s rejected (pause changed)", sanitize(gcId));
            return Response.status(Response.Status.CONFLICT).type(TEXT_PLAIN)
                    .entity(PAUSE_CHANGED_MESSAGE).build();
        } catch (IGroupConversationService.GroupEmailGateLostException e) {
            return emailGateLost(gcId);
        } catch (IGroupConversationService.GroupDiscussionException e) {
            // #12: wrong-state (e.g., double-approve) → 409, not 500. The current state
            // is discoverable via the approval-status endpoint.
            LOGGER.infof("Approve of group conversation %s rejected (wrong state): %s", sanitize(gcId), e.getMessage());
            return Response.status(Response.Status.CONFLICT).type(TEXT_PLAIN)
                    .entity("Group conversation is not awaiting approval — it may have been resolved, cancelled, "
                            + "or already approved.")
                    .build();
        } catch (IllegalArgumentException e) {
            // #13: an invalid approval request → 400 naming the field and why (see
            // invalidApprovalDetail for the one rule both approve paths follow).
            LOGGER.infof("Approve of group conversation %s rejected (invalid request): %s", sanitize(gcId), sanitize(e.getMessage()));
            return Response.status(Response.Status.BAD_REQUEST).type(TEXT_PLAIN)
                    .entity(invalidApprovalDetail(e))
                    .build();
        } catch (Exception e) {
            LOGGER.error("Failed to approve group conversation " + sanitize(gcId), e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).type(TEXT_PLAIN)
                    .entity("Failed to process group approval.").build();
        }
    }

    @Override
    @RunOnVirtualThread
    public Response submitHumanInput(String groupId, String gcId, HumanInputRequest request) {
        if (request == null || request.memberId() == null || request.memberId().isBlank()
                || ((request.content() == null || request.content().isBlank())
                        && (request.choice() == null || request.choice().isBlank()))) {
            return Response.status(Response.Status.BAD_REQUEST).type(TEXT_PLAIN)
                    .entity("Request body must include a non-blank 'memberId' and 'content' (or 'choice' for a tie-break)").build();
        }
        // I6: NOT the approve guard — speaking as a member is impersonation unless
        // the caller IS that member (or an admin); an eddi-approver may decide
        // approvals but not talk for people.
        try {
            hitlAccessGuard.requireGroupHumanInputAccess(groupId, gcId, request.memberId());
        } catch (ForbiddenException e) {
            return removedMemberOrRethrow(e);
        }
        String submittedBy = identity != null && identity.getPrincipal() != null
                ? identity.getPrincipal().getName()
                : "anonymous";
        try {
            var gc = request.choice() != null
                    ? groupConversationService.submitHumanInput(gcId, request.memberId(), request.content(), request.choice(), submittedBy)
                    : groupConversationService.submitHumanInput(gcId, request.memberId(), request.content(), submittedBy);
            // The pending member may speak, but the full conversation is not theirs
            // to read (approval-status withholds it from them too).
            return Response.ok(readableSubmission(gc)).build();
        } catch (IResourceStore.ResourceModifiedException e) {
            // Double-submit or a concurrent cancel won the CAS.
            return Response.status(Response.Status.CONFLICT).type(TEXT_PLAIN)
                    .entity("The group conversation was modified concurrently — reload and retry.").build();
        } catch (IResourceStore.ResourceNotFoundException
                | IGroupConversationStore.GroupConversationGoneException e) {
            LOGGER.infof("Human input for group conversation %s → not found: %s", sanitize(gcId), e.getMessage());
            return Response.status(Response.Status.NOT_FOUND).type(TEXT_PLAIN)
                    .entity("Group conversation not found.").build();
        } catch (IGroupConversationService.GroupEmailGateLostException e) {
            return emailGateLost(gcId);
        } catch (IGroupConversationService.GroupDiscussionException e) {
            LOGGER.infof("Human input for group conversation %s rejected (wrong state): %s", sanitize(gcId), e.getMessage());
            // Review finding: the blanket "not awaiting human input" body affirmatively
            // misstated the config-drift case — the conversation IS still awaiting
            // input, and every retry fails identically while the real cause (a config
            // edit invalidated the bookmark) lived only in server logs. The two drift
            // messages are static server-side text (no caller input), so they are safe
            // to surface; everything else keeps the curated generic body.
            String message = e.getMessage() != null
                    && (e.getMessage().startsWith("Group config changed while paused")
                            || e.getMessage().startsWith("The paused turn's bookmark"))
                                    ? e.getMessage()
                                    : "Group conversation is not awaiting human input — the turn may have been resolved, "
                                            + "timed out, or cancelled.";
            return Response.status(Response.Status.CONFLICT).type(TEXT_PLAIN)
                    .entity(message)
                    .build();
        } catch (IllegalArgumentException e) {
            LOGGER.infof("Human input for group conversation %s rejected (invalid request): %s", sanitize(gcId), e.getMessage());
            // A tie-break's option list is the group author's own text, never caller
            // input, so naming the options back is safe — and the only useful answer.
            String message = e.getMessage() != null && e.getMessage().startsWith(HumanTieBreakEngine.INVALID_CHOICE_PREFIX)
                    ? e.getMessage()
                    : "Invalid submission: the memberId does not match the pending turn, or the content is "
                            + "blank or too long.";
            return Response.status(Response.Status.BAD_REQUEST).type(TEXT_PLAIN)
                    .entity(message)
                    .build();
        } catch (Exception e) {
            LOGGER.error("Failed to submit human input for group conversation " + sanitize(gcId), e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).type(TEXT_PLAIN)
                    .entity("Failed to submit human input.").build();
        }
    }

    /**
     * A continuation round cannot share NEW files: attachments are granted and
     * injected to a member only on its first-ever turn, and on a continuation every
     * member conversation already exists. Rather than accept them and silently drop
     * them (or store an orphaned blob), reject them explicitly. Honouring them
     * requires reworking the attachment fan-out — tracked as follow-up work.
     */
    private static Response rejectAttachmentsOnContinue() {
        return Response.status(Response.Status.BAD_REQUEST).type(TEXT_PLAIN)
                .entity("Attachments cannot be added on a continuation round — they are only "
                        + "shared with member agents when the discussion starts. Start a new "
                        + "discussion to share new files.")
                .build();
    }

    /**
     * 409 for a follow-up or continuation of a nested discussion — see
     * {@code GroupConversationService.rejectIfNestedChild}.
     */
    private static Response nestedChildRefused() {
        return Response.status(Response.Status.CONFLICT).type(TEXT_PLAIN)
                .entity(GroupConversationService.NESTED_CHILD_REFUSAL).build();
    }

    @Override
    @RunOnVirtualThread
    public Response continueDiscussion(String groupId, String gcId, DiscussRequest request) {
        String rejection = request == null ? "'question' is required." : rejectionReason(request.question(), request.userId());
        if (rejection != null) {
            return badRequest(rejection);
        }
        if (request.attachments() != null && !request.attachments().isEmpty()) {
            return rejectAttachmentsOnContinue();
        }
        try {
            GroupConversation gc = loadInGroup(groupId, gcId);
            // Strict: a continuation is a write (see followUpWithMember).
            ownershipValidator.requireOwnerOrAdminStrict(identity, gc.getUserId(), "group conversation");
            // A continuation re-runs every member, exactly like a new discussion: owning
            // the transcript is not the same as still being allowed to run the group.
            requireGroupUseAccess(groupId);
            if (gc.getDepth() > 0) {
                return nestedChildRefused();
            }
            GroupConversation result = groupConversationService.continueDiscussion(gcId, request.question(), null);
            return Response.ok(result).build();
        } catch (ForbiddenException e) {
            throw e;
        } catch (IGroupConversationService.DiscussionRefusedException e) {
            // A continuation re-runs the PLAN phase, which can refuse on the cumulative
            // cost: the same deterministic refusal as discuss(), with both amounts. It
            // precedes GroupExecutionException, which it extends.
            LOGGER.infof("Continue on %s refused: %s", sanitize(gcId), sanitize(e.getMessage()));
            return discussionRefused(groupId, e);
        } catch (IGroupConversationService.GroupTimeoutException e) {
            LOGGER.warn("Continue on " + sanitize(gcId) + " timed out", e);
            return Response.status(Response.Status.GATEWAY_TIMEOUT).type(TEXT_PLAIN)
                    .entity("A member agent did not respond in time. Try again.").build();
        } catch (IGroupConversationService.GroupExecutionException e) {
            // The round could not be executed — a member agent / model call failed, or the
            // group config is unrunnable. An upstream/server failure (5xx), not a retryable
            // conflict. Hedged body: this catch covers both the agent-call and config
            // paths.
            LOGGER.error("Continue on " + sanitize(gcId) + " failed to execute", e);
            return Response.status(Response.Status.BAD_GATEWAY).type(TEXT_PLAIN)
                    .entity("The continuation round could not be completed: a member agent or a required "
                            + "dependency could not be reached, or the group is misconfigured.")
                    .build();
        } catch (TeamBudgetRefusedException e) {
            LOGGER.infof("Continue on %s refused (team budget, %s)", sanitize(gcId), e.reason());
            return budgetRefused(e);
        } catch (IGroupConversationService.GroupEmailGateLostException e) {
            return emailGateLost(gcId);
        } catch (IGroupConversationService.GroupDiscussionException e) {
            // Base type now means only a state / concurrency conflict.
            LOGGER.infof("Continue on %s conflicted: %s", sanitize(gcId), sanitize(e.getMessage()));
            return Response.status(Response.Status.CONFLICT).type(TEXT_PLAIN)
                    .entity("The continuation could not be applied: the conversation must be COMPLETED and have no "
                            + "other operation in progress.")
                    .build();
        } catch (IResourceStore.ResourceNotFoundException e) {
            return Response.status(Response.Status.NOT_FOUND).type(TEXT_PLAIN)
                    .entity("Group conversation not found.").build();
        } catch (Exception e) {
            LOGGER.errorf("Continue discussion failed: %s", e.getMessage());
            throw sneakyThrow(e);
        }
    }

    @Override
    public void continueDiscussionStreaming(String groupId, String gcId, DiscussRequest request,
                                            SseEventSink eventSink, Sse sse) {
        SseChannel channel = openGroupStream(eventSink, sse);
        try {
            continueDiscussionStreaming(groupId, gcId, request, channel);
        } catch (RuntimeException e) {
            releaseIfUnused(channel);
            throw e;
        }
    }

    private void continueDiscussionStreaming(String groupId, String gcId, DiscussRequest request, SseChannel channel) {
        String rejection = request == null ? "'question' is required" : rejectionReason(request.question(), request.userId());
        if (rejection != null) {
            endStream(channel, SseChannel.CloseReason.FAILED, () -> sendEvent(channel, GroupConversationEventSink.EVENT_GROUP_ERROR,
                    toJson(new GroupConversationEventSink.GroupErrorEvent(rejection))));
            return;
        }
        if (request.attachments() != null && !request.attachments().isEmpty()) {
            // See rejectAttachmentsOnContinue — a continuation cannot share new files.
            endStream(channel, SseChannel.CloseReason.FAILED, () -> sendEvent(channel, GroupConversationEventSink.EVENT_GROUP_ERROR,
                    toJson(new GroupConversationEventSink.GroupErrorEvent(
                            "Attachments cannot be added on a continuation round."))));
            return;
        }
        try {
            GroupConversation gc = loadInGroup(groupId, gcId);
            // Strict: a continuation is a write (see followUpWithMember).
            ownershipValidator.requireOwnerOrAdminStrict(identity, gc.getUserId(), "group conversation");
            requireGroupUseAccess(groupId);
            if (gc.getDepth() > 0) {
                endStream(channel, SseChannel.CloseReason.FAILED,
                        () -> sendErrorEvent(channel, GroupConversationService.NESTED_CHILD_REFUSAL));
                return;
            }
            admitted(channel);

            // Reuse the shared streaming listener so a continuation that pauses or is
            // cancelled for HITL streams the awaiting_approval / cancelled /
            // member_pause_skipped events (and round_start) instead of silently
            // swallowing them and hanging the client.
            var listener = createStreamingListener(channel);

            // Captured here, on the request thread: on the executor's thread the request
            // scope is gone, so the member turns' own capture finds nobody and every
            // ${caller:...} reference fails closed — on this path alone, since
            // startAndDiscussAsync captures for a streamed start the same way.
            // Nobody when the request says the turns it starts run without a caller.
            final CallerIdentity caller = callerIdentityContext.callerForStartedTurn();
            // The origin taint likewise (email plan v3 §5.3): read from the request here,
            // bound again around the continuation, which taints the discussion with it.
            final String origin = TurnOrigin.current();
            executorService.submit(callerIdentityContext.withIdentity(caller, () -> {
                try {
                    TurnOrigin.callWith(origin, () -> groupConversationService.continueDiscussion(gcId, request.question(), listener));
                } catch (TeamBudgetRefusedException e) {
                    LOGGER.infof("Continue streaming on %s refused (team budget, %s)", sanitize(gcId), e.reason());
                    listener.onGroupError(new GroupConversationEventSink.GroupErrorEvent(budgetRefusalText(e)));
                } catch (IGroupConversationService.GroupEmailGateLostException e) {
                    LOGGER.warnf("Group conversation %s refused: it lost its email approval gate", sanitize(gcId));
                    listener.onGroupError(new GroupConversationEventSink.GroupErrorEvent(
                            IGroupConversationService.GroupEmailGateLostException.MESSAGE));
                } catch (Exception e) {
                    // Curated event text — never forward the raw message over SSE.
                    LOGGER.errorf("Continue discussion streaming failed: %s", e.getMessage());
                    reportWorkerFailure(listener, channel, "The continuation could not be completed.");
                } catch (Error e) {
                    // An Error ends the worker without notifying anyone, and the channel has
                    // no silence backstop: the client would get keep-alives for good and the
                    // slot would stay taken. End the stream, then let the Error go on.
                    LOGGER.errorf(e, "Continue discussion streaming aborted");
                    reportWorkerFailure(listener, channel, "The continuation could not be completed.");
                    throw e;
                }
            }));

        } catch (ForbiddenException e) {
            throw e;
        } catch (IResourceStore.ResourceNotFoundException e) {
            endStream(channel, SseChannel.CloseReason.FAILED, () -> sendErrorEvent(channel, "Group conversation not found."));
        } catch (Exception e) {
            LOGGER.errorf("Continue discussion streaming setup failed: %s", e.getMessage());
            endStream(channel, SseChannel.CloseReason.FAILED, () -> sendErrorEvent(channel, "The continuation could not be started."));
        }
    }

    /**
     * Ends a continuation whose worker failed with the curated error, and releases
     * the channel even if reporting the error fails.
     */
    private void reportWorkerFailure(GroupDiscussionEventListener listener, SseChannel channel, String text) {
        try {
            // admitted: the server took the continuation before the worker failed.
            listener.onGroupError(new GroupConversationEventSink.GroupErrorEvent(text, true));
        } catch (Throwable reportFailed) {
            LOGGER.debugf("Reporting a failed continuation failed: %s", reportFailed.getMessage());
        } finally {
            // Released here only when no path claimed the terminal frame (reporting
            // failed before it could); a claimant, the listener or a shutdown, closes
            // the stream itself once its frame is written.
            if (channel.tryMarkTerminal()) {
                channel.close(SseChannel.CloseReason.FAILED);
            }
        }
    }

    @Override
    @RunOnVirtualThread
    public void approveGroupPhaseStreaming(String groupId, String gcId, GroupApprovalRequest request,
                                           SseEventSink eventSink, Sse sse) {
        SseChannel channel = openGroupStream(eventSink, sse);
        try {
            approveGroupPhaseStreaming(groupId, gcId, request, channel);
        } catch (RuntimeException e) {
            releaseIfUnused(channel);
            throw e;
        }
    }

    private void approveGroupPhaseStreaming(String groupId, String gcId, GroupApprovalRequest request, SseChannel channel) {
        if (request == null || request.getDecision() == null || request.getDecision().getVerdict() == null) {
            endStream(channel, SseChannel.CloseReason.FAILED,
                    () -> sendErrorEvent(channel, "Request body must include a 'decision' with a 'verdict' field"));
            return;
        }
        if (request.getDecision().getNote() != null
                && request.getDecision().getNote().length() > MAX_HITL_NOTE_LENGTH) {
            endStream(channel, SseChannel.CloseReason.FAILED,
                    () -> sendErrorEvent(channel, "Decision note exceeds the maximum length of " + MAX_HITL_NOTE_LENGTH + " characters"));
            return;
        }
        try {
            validateGroupConversationOwnership(groupId, gcId);
        } catch (NotFoundException e) {
            // Streaming endpoint has no Response to return — surface the mismatch as
            // a terminal SSE error instead of letting a WebApplicationException abort
            // the stream opaquely.
            endStream(channel, SseChannel.CloseReason.FAILED, () -> sendErrorEvent(channel, e.getMessage()));
            return;
        }
        requireResumeUseAccess(groupId);
        setDecidedByFromIdentity(request);
        admitted(channel);
        try {
            // Deciding a pause and reading the resumed discussion are separate rights
            // (as on the agent resume: "a reply is a read"). An approver-only caller
            // gets the outcome of their decision, not the member turns that follow it.
            var owner = groupConversationService.readGroupConversation(gcId).getUserId();
            if (hitlAccessGuard.mayReadResumedDiscussion(owner)) {
                groupConversationService.resumeDiscussion(gcId, request, createStreamingListener(channel));
            } else {
                var approverListener = new ApproverStreamingListener(channel);
                groupConversationService.resumeDiscussion(gcId, request, approverListener);
                // Only now is the resumed run enqueued: a submit failure throws
                // above with the pause restored, and the catch below reports it.
                approverListener.resumeEnqueued();
            }
        } catch (IResourceStore.ResourceModifiedException e) {
            // Curated messages throughout (parity with the non-streaming
            // approveGroupPhase): never forward e.getMessage() over SSE — it can
            // embed the caller-supplied gcId/taskIds and internal detail.
            endStream(channel, SseChannel.CloseReason.FAILED, () -> sendErrorEvent(channel,
                    "The group conversation was modified concurrently — reload and retry."));
        } catch (IResourceStore.ResourceNotFoundException
                | IGroupConversationStore.GroupConversationGoneException e) {
            // deleted concurrently — a genuine 404 equivalent
            endStream(channel, SseChannel.CloseReason.FAILED, () -> sendErrorEvent(channel, "Group conversation not found."));
        } catch (IGroupConversationService.GroupPlanMismatchException e) {
            // Still awaiting approval, but not on the plan this decision was made for.
            endStream(channel, SseChannel.CloseReason.FAILED, () -> sendErrorEvent(channel, PLAN_CHANGED_MESSAGE));
        } catch (IGroupConversationService.GroupPauseMismatchException e) {
            // Still awaiting approval, but not the pause this decision was made for.
            endStream(channel, SseChannel.CloseReason.FAILED, () -> sendErrorEvent(channel, PAUSE_CHANGED_MESSAGE));
        } catch (IGroupConversationService.GroupEmailGateLostException e) {
            LOGGER.warnf("Group conversation %s refused: it lost its email approval gate", sanitize(gcId));
            endStream(channel, SseChannel.CloseReason.FAILED,
                    () -> sendErrorEvent(channel, IGroupConversationService.GroupEmailGateLostException.MESSAGE));
        } catch (IGroupConversationService.GroupDiscussionException e) {
            // wrong-state (e.g., double-approve) — the current state is discoverable
            // via the approval-status endpoint.
            endStream(channel, SseChannel.CloseReason.FAILED, () -> sendErrorEvent(channel,
                    "Group conversation is not awaiting approval — it may have been resolved, cancelled, "
                            + "or already approved."));
        } catch (IllegalArgumentException e) {
            // the same 400 detail as the non-streaming path
            LOGGER.infof("Streaming approve of group conversation %s rejected (invalid request): %s", sanitize(gcId), sanitize(e.getMessage()));
            endStream(channel, SseChannel.CloseReason.FAILED, () -> sendErrorEvent(channel, invalidApprovalDetail(e)));
        } catch (Exception e) {
            LOGGER.error("Failed to approve group conversation " + sanitize(gcId), e);
            endStream(channel, SseChannel.CloseReason.FAILED, () -> sendEvent(channel, GroupConversationEventSink.EVENT_GROUP_ERROR,
                    toJson(new GroupConversationEventSink.GroupErrorEvent("Failed to process group approval."))));
        }
    }

    @Override
    public Response closeGroupConversation(String groupId, String gcId) {
        try {
            GroupConversation gc = loadInGroup(groupId, gcId);
            // Strict, as delete: closing is terminal.
            ownershipValidator.requireOwnerOrAdminStrict(identity, gc.getUserId(), "group conversation");
            GroupConversation result = groupConversationService.closeGroupConversation(gcId);
            return Response.ok(result).build();
        } catch (ForbiddenException e) {
            throw e;
        } catch (IGroupConversationService.GroupDiscussionException e) {
            LOGGER.infof("Close of %s conflicted: %s", sanitize(gcId), sanitize(e.getMessage()));
            return Response.status(Response.Status.CONFLICT).type(TEXT_PLAIN)
                    .entity("Close not possible: the conversation must be COMPLETED, FAILED, REJECTED or CANCELLED "
                            + "(it may still be running or already closed), and no other operation may be in progress.")
                    .build();
        } catch (IResourceStore.ResourceNotFoundException e) {
            return Response.status(Response.Status.NOT_FOUND).type(TEXT_PLAIN)
                    .entity("Group conversation not found.").build();
        } catch (Exception e) {
            // Genuine store/DB failures (ResourceStoreException) map to 500 via the
            // global mapper — only business conflicts above are 409.
            LOGGER.errorf("Close group conversation failed: %s", e.getMessage());
            throw sneakyThrow(e);
        }
    }

    /**
     * JSON-safe error event — the message goes through the serializer, never string
     * concatenation.
     */
    private void sendErrorEvent(SseChannel channel, String message) {
        // The documented event set uses "group_error" for every application-level
        // failure; a raw "error" name additionally collides with the browser
        // EventSource's built-in transport-error event, so clients cannot tell an
        // invalid approval body from a dropped connection (#36).
        sendEvent(channel, GroupConversationEventSink.EVENT_GROUP_ERROR,
                toJson(new GroupConversationEventSink.GroupErrorEvent(message)));
    }

    /**
     * The plain answer for a person who was taken out of the group while a turn
     * waited on them; any other refusal is rethrown for the usual 403.
     */
    private static Response removedMemberOrRethrow(ForbiddenException e) {
        if (GroupHumanMembers.REMOVED_MESSAGE.equals(e.getMessage()) || GroupHumanMembers.UNCHECKED_MESSAGE.equals(e.getMessage())) {
            return Response.status(Response.Status.FORBIDDEN).type(TEXT_PLAIN).entity(e.getMessage()).build();
        }
        throw e;
    }

    @Override
    public Response getGroupApprovalStatus(String groupId, String gcId, String detail) {
        // I6: the READ guard, not the strict HITL guard — the pending HUMAN
        // member must be able to see the status of the turn they owe (their
        // rendered prompt lives in the summary below).
        try {
            hitlAccessGuard.requireGroupConversationReadAccess(groupId, gcId);
        } catch (ForbiddenException e) {
            return removedMemberOrRethrow(e);
        }
        try {
            var gc = groupConversationService.readGroupConversation(gcId);
            boolean paused = gc.getState() == GroupConversation.GroupConversationState.AWAITING_APPROVAL
                    || gc.getState() == GroupConversation.GroupConversationState.AWAITING_HUMAN_INPUT;
            // The approver full-view window is the APPROVAL pause only — `paused`
            // also covers AWAITING_HUMAN_INPUT, where nothing awaits an approver's
            // decision and the transcript would leak outside their remit (review
            // finding). Summary fields keep the wider predicate.
            boolean awaitingApproval = gc.getState() == GroupConversation.GroupConversationState.AWAITING_APPROVAL;
            if ("full".equals(detail)) {
                // Approver-only callers (not owner, not admin) may read the full
                // conversation (incl. transcript) only while it is actually awaiting
                // approval — mirrors the regular surface's read-scope gate. The
                // pending human member does NOT get the full view either: their
                // working material is the rendered prompt in the summary.
                if (!ownershipValidator.isAdmin(identity)
                        && !ownershipValidator.isOwner(identity, gc.getUserId())
                        && !(awaitingApproval && ownershipValidator.isApprover(identity))) {
                    return Response.status(Response.Status.FORBIDDEN)
                            .entity("Full approval status is available to approvers only while the group "
                                    + "conversation is awaiting approval — use the summary view")
                            .build();
                }
                // Served to the approver, but through the current filter like the rest.
                gc.setHitlApprovalContext(ApprovalContextViews.reRedacted(gc.getHitlApprovalContext()));
                return Response.ok(gc).build();
            }
            // Summary (default): pause coordinates only — no transcript. Pause
            // fields are suppressed outside AWAITING_APPROVAL so stale values
            // never mislead dashboards.
            List<String> awaitingTaskIds = paused && gc.getTaskList() != null
                    ? gc.getTaskList().all().stream()
                            .filter(t -> t.status() == SharedTaskList.TaskStatus.AWAITING_APPROVAL)
                            .map(SharedTaskList.TaskItem::id)
                            .toList()
                    : List.of();
            var summary = new LinkedHashMap<String, Object>();
            summary.put("groupConversationId", gcId);
            summary.put("state", gc.getState() != null ? gc.getState().name() : "");
            summary.put("pausedAt", paused && gc.getPausedAt() != null ? gc.getPausedAt().toString() : "");
            // The id a decision passes back as HitlDecision.pauseId, so it applies only
            // to the pause the reviewer is looking at.
            summary.put("pauseId", paused && gc.getPausedAt() != null ? HitlDecision.pauseIdOf(gc.getPausedAt()) : "");
            // The plan hash a decision passes back as HitlDecision.planHash
            // (HitlPlanHash#forGroup) — derived from what is awaiting approval, so it
            // is reported only for an approval pause.
            summary.put("planHash", awaitingApproval ? HitlPlanHash.forGroup(gc) : "");
            summary.put("pausedPhaseName", paused && gc.getPausedPhaseName() != null ? gc.getPausedPhaseName() : "");
            summary.put("pauseType", paused && gc.getHitlPauseType() != null ? gc.getHitlPauseType().name() : "");
            summary.put("pauseReason", paused && gc.getHitlPauseReason() != null ? gc.getHitlPauseReason() : "");
            summary.put("timeoutPolicy", paused && gc.getHitlTimeoutPolicy() != null ? gc.getHitlTimeoutPolicy().name() : "");
            summary.put("awaitingApprovalTaskIds", awaitingTaskIds);
            // I6: a human-turn pause carries WHO is up and WHAT they were asked —
            // the summary is that member's working view, no transcript needed. The
            // prompt itself is discussion content, so only the member, the owner,
            // admins (and an approver inside an APPROVAL pause) receive it.
            if (gc.getPendingHumanInput() != null) {
                summary.put("pendingMemberId", gc.getPendingHumanInput().memberId());
                summary.put("pendingMemberDisplayName", gc.getPendingHumanInput().displayName());
                // Whoever may read this (the owner, an administrator, an approver) learns
                // that the person the turn waits on can no longer answer it.
                if (groupConversationService.isPendingMemberRemoved(gc)) {
                    summary.put("pendingMemberRemoved", true);
                }
                boolean mayReadPrompt = hitlAccessGuard.mayReadPendingHumanPrompt(gc);
                if (mayReadPrompt) {
                    summary.put("pendingHumanPrompt", gc.getPendingHumanInput().renderedPrompt());
                }
                PendingHumanInputView.addTo(summary, gc, mayReadPrompt);
            }
            // The designer's approvalContext, rendered once at pause commit and
            // re-redacted here — same audience as the prompt above (owner, admin, an
            // approver inside the APPROVAL pause), and only while awaiting approval.
            summary.put("approvalContext",
                    awaitingApproval && hitlAccessGuard.mayReadPendingHumanPrompt(gc)
                            ? ApprovalContextViews.toView(gc.getHitlApprovalContext())
                            : null);
            return Response.ok(summary).build();
        } catch (IResourceStore.ResourceNotFoundException e) {
            return Response.status(Response.Status.NOT_FOUND).type(TEXT_PLAIN)
                    .entity("Group conversation not found.").build();
        } catch (Exception e) {
            LOGGER.error("Failed to read group approval status for " + sanitize(gcId), e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).type(TEXT_PLAIN)
                    .entity("Failed to read group approval status.").build();
        }
    }

    /**
     * Validates that the caller owns the group conversation (or is admin/approver)
     * and — when {@code groupId} is non-null — that the target conversation belongs
     * to that group: the strict HITL check (group membership, then
     * owner/admin/approver, fail-closed) shared with the MCP surface via
     * {@link HitlAccessGuard}.
     * <p>
     * Every caller is a HITL operation. The lenient branch this used to have —
     * {@code requireOwnerOrAdmin}, which admits anyone to an unowned record — had
     * no caller left, and was removed rather than kept as a trap (L2).
     *
     * @param groupId
     *            when non-null, also verifies the target conversation belongs to
     *            this group — a mismatch (or unknown conversation) yields 404 so
     *            approve/cancel/status cannot act on a conversation under the wrong
     *            group path (CodeQL: unused path param → consistency hole).
     */
    private void validateGroupConversationOwnership(String groupId, String gcId) {
        hitlAccessGuard.requireGroupConversationHitlAccess(groupId, gcId);
    }

    /**
     * The full conversation for its owner or an admin; a state-only receipt for
     * anyone else whose action was authorized (an approver, a pending HUMAN member)
     * but whose read authority does not extend past that action.
     */
    private Object readableResult(GroupConversation gc) {
        if (gc == null || hitlAccessGuard.mayReadResumedDiscussion(gc.getUserId())) {
            return gc;
        }
        return stateReceipt(gc.getState());
    }

    /**
     * A submitted turn answers the owner or an admin with the conversation; anyone
     * else gets the acknowledgement {@code {groupConversationId, accepted, state}}.
     */
    private Object readableSubmission(GroupConversation gc) {
        if (gc == null || hitlAccessGuard.mayReadResumedDiscussion(gc.getUserId())) {
            return gc;
        }
        var acknowledgement = new LinkedHashMap<String, Object>();
        acknowledgement.put("groupConversationId", gc.getId());
        acknowledgement.put("accepted", true);
        acknowledgement.put("state", gc.getState() != null ? gc.getState().name() : "");
        return acknowledgement;
    }

    private static Map<String, Object> stateReceipt(GroupConversation.GroupConversationState state) {
        var receipt = new LinkedHashMap<String, Object>();
        receipt.put("state", state != null ? state.name() : null);
        return receipt;
    }

    /**
     * Sets decidedBy from the authenticated identity (server-side), not from the
     * request body — a caller must never be able to self-assert who approved
     * something.
     * <p>
     * A blank principal name is written as {@code null}, not as {@code ""}. With
     * {@code eddi.security.allow-unauthenticated=true} there is no principal to
     * name, and the ledger then recorded {@code "decidedBy": ""} — which reads as
     * "we recorded an empty answer" rather than "there was nobody to record". The
     * audit writer already renders a null decider as {@code "unknown"}, so this
     * routes the unauthenticated case onto that same, honest value. The
     * client-supplied value is still discarded either way. The decision's channel
     * is likewise set server-side, from the {@code X-EDDI-Client} header.
     */
    private void setDecidedByFromIdentity(GroupApprovalRequest request) {
        if (request.getDecision() == null) {
            return;
        }
        // Unconditional, so the caller's claim never survives ANY branch. Guarding
        // the whole assignment on a non-null principal left the client-supplied
        // value standing whenever there was no principal to overwrite it with --
        // the one case where a self-asserted decider could have reached the
        // ledger.
        String name = identity == null || identity.getPrincipal() == null ? null : identity.getPrincipal().getName();
        request.getDecision().setDecidedBy(name == null || name.isBlank() ? null : name);
        request.getDecision().setChannel(HitlClientChannelReader.of(hitlClientChannelReader));
    }

    /**
     * Reads {@code X-EDDI-Client} for the HITL audit channel; nullable in unit
     * tests.
     */
    @Inject
    HitlClientChannelReader hitlClientChannelReader;

    // --- SSE Helpers ---

    private GroupDiscussionEventListener createStreamingListener(SseChannel channel) {
        return new GroupDiscussionEventListener() {
            @Override
            public void onRoundStart(GroupConversationEventSink.RoundStartEvent event) {
                sendEvent(channel, GroupConversationEventSink.EVENT_ROUND_START, toJson(event));
            }

            @Override
            public void onGroupStart(GroupConversationEventSink.GroupStartEvent event) {
                sendEvent(channel, GroupConversationEventSink.EVENT_GROUP_START, toJson(event));
            }

            @Override
            public void onPhaseStart(GroupConversationEventSink.PhaseStartEvent event) {
                sendEvent(channel, GroupConversationEventSink.EVENT_PHASE_START, toJson(event));
            }

            @Override
            public void onSpeakerStart(GroupConversationEventSink.SpeakerStartEvent event) {
                sendEvent(channel, GroupConversationEventSink.EVENT_SPEAKER_START, toJson(event));
            }

            @Override
            public void onSpeakerComplete(GroupConversationEventSink.SpeakerCompleteEvent event) {
                sendEvent(channel, GroupConversationEventSink.EVENT_SPEAKER_COMPLETE, toJson(event));
            }

            @Override
            public void onPhaseComplete(GroupConversationEventSink.PhaseCompleteEvent event) {
                sendEvent(channel, GroupConversationEventSink.EVENT_PHASE_COMPLETE, toJson(event));
            }

            @Override
            public void onSynthesisStart(GroupConversationEventSink.SynthesisStartEvent event) {
                sendEvent(channel, GroupConversationEventSink.EVENT_SYNTHESIS_START, toJson(event));
            }

            @Override
            public void onGroupComplete(GroupConversationEventSink.GroupCompleteEvent event) {
                endStream(channel, SseChannel.CloseReason.COMPLETED,
                        () -> sendEvent(channel, GroupConversationEventSink.EVENT_GROUP_COMPLETE, toJson(event)));
            }

            @Override
            public void onGroupError(GroupConversationEventSink.GroupErrorEvent event) {
                endStream(channel, SseChannel.CloseReason.FAILED,
                        () -> sendEvent(channel, GroupConversationEventSink.EVENT_GROUP_ERROR, toJson(event)));
            }

            @Override
            public void onTaskPlanCreated(GroupConversationEventSink.TaskPlanCreatedEvent event) {
                sendEvent(channel, GroupConversationEventSink.EVENT_TASK_PLAN_CREATED, toJson(event));
            }

            @Override
            public void onTaskVerified(GroupConversationEventSink.TaskVerifiedEvent event) {
                sendEvent(channel, GroupConversationEventSink.EVENT_TASK_VERIFIED, toJson(event));
            }

            @Override
            public void onHitlPause(GroupConversationEventSink.HitlPauseEvent event) {
                endStream(channel, SseChannel.CloseReason.COMPLETED,
                        () -> sendEvent(channel, GroupConversationEventSink.EVENT_AWAITING_APPROVAL, toJson(event)));
            }

            @Override
            public void onHumanInputRequested(GroupConversationEventSink.HumanInputRequestedEvent event) {
                // I6: terminal for THIS stream, like an approval pause — the leg
                // ends; a submission opens its own resumed stream if it wants one.
                endStream(channel, SseChannel.CloseReason.COMPLETED,
                        () -> sendEvent(channel, GroupConversationEventSink.EVENT_HUMAN_INPUT_REQUESTED, toJson(event)));
            }

            @Override
            public void onHitlResume(GroupConversationEventSink.HitlResumeEvent event) {
                // Deliberately does NOT close — the stream continues with the
                // resumed discussion's phase/speaker events.
                sendEvent(channel, GroupConversationEventSink.EVENT_HITL_RESUME, toJson(event));
            }

            @Override
            public void onCancelled(GroupConversationEventSink.CancelledEvent event) {
                endStream(channel, SseChannel.CloseReason.CANCELLED,
                        () -> sendEvent(channel, GroupConversationEventSink.EVENT_CANCELLED, toJson(event)));
            }

            @Override
            public void onMemberPauseSkipped(GroupConversationEventSink.MemberPauseSkippedEvent event) {
                // Not terminal — the discussion continues past the skipped member.
                sendEvent(channel, GroupConversationEventSink.EVENT_MEMBER_PAUSE_SKIPPED, toJson(event));
            }

            @Override
            public void onConvergenceChecked(GroupConversationEventSink.ConvergenceCheckedEvent event) {
                sendEvent(channel, GroupConversationEventSink.EVENT_CONVERGENCE_CHECKED, toJson(event));
            }

            @Override
            public void onConvergenceReached(GroupConversationEventSink.ConvergenceReachedEvent event) {
                // Not terminal — the discussion carries on with the phases that follow.
                sendEvent(channel, GroupConversationEventSink.EVENT_CONVERGENCE_REACHED, toJson(event));
            }

            @Override
            public void onDecisionReached(GroupConversationEventSink.DecisionReachedEvent event) {
                // Not terminal — a decision can be reached mid-discussion (e.g. a
                // debate verdict before a later synthesis phase).
                sendEvent(channel, GroupConversationEventSink.EVENT_DECISION_REACHED, toJson(event));
            }

            @Override
            public void onRetroRecorded(GroupConversationEventSink.RetroRecordedEvent event) {
                // Not terminal — a retro can precede further phases.
                sendEvent(channel, GroupConversationEventSink.EVENT_RETRO_RECORDED, toJson(event));
            }

            @Override
            public void onArtifactUpdated(GroupConversationEventSink.ArtifactUpdatedEvent event) {
                // Not terminal — artifacts are edited throughout the discussion.
                sendEvent(channel, GroupConversationEventSink.EVENT_ARTIFACT_UPDATED, toJson(event));
            }

            @Override
            public void onTeamHandoff(GroupConversationEventSink.TeamHandoffEvent event) {
                // Not terminal — a handoff can happen at any turn or at completion.
                sendEvent(channel, GroupConversationEventSink.EVENT_TEAM_HANDOFF, toJson(event));
            }

            @Override
            public void onCostUpdated(GroupConversationEventSink.CostUpdatedEvent event) {
                // Not terminal — spend accrues for the whole run.
                sendEvent(channel, GroupConversationEventSink.EVENT_COST_UPDATED, toJson(event));
            }

            @Override
            public void onStanceUpdated(GroupConversationEventSink.StanceUpdatedEvent event) {
                // Not terminal — a stance is recomputed at every phase boundary.
                sendEvent(channel, GroupConversationEventSink.EVENT_STANCE_UPDATED, toJson(event));
            }

            @Override
            public void onMemberToolCall(GroupConversationEventSink.MemberToolCallEvent event) {
                // Not terminal — liveness signal while a member's tool loop runs.
                sendEvent(channel, GroupConversationEventSink.EVENT_MEMBER_TOOL_CALL, toJson(event));
            }
        };
    }

    /**
     * The stream an approver-only caller (neither owner nor admin) gets from
     * {@code approve/stream}: the outcome of their decision and nothing after it.
     * The {@code hitl_resume} event confirms the decision was applied and ends the
     * stream; a rejection ends it with the terminal state but no synthesized
     * answer; errors and cancellation are forwarded as usual. Every content-bearing
     * event of the resumed run (member responses, decisions, artifacts, stances,
     * the synthesis) falls through to the listener's no-op defaults.
     * <p>
     * {@code onHitlResume} fires when the resume is committed, before the resumed
     * run is submitted, and a submit failure rolls the pause back and throws. So
     * the event is held until {@link #resumeEnqueued()} — called once
     * {@code resumeDiscussion} has returned — and only then sent with the stream
     * closed behind it. Until then the stream stays open for the error the endpoint
     * sends when the submit fails. A terminal event that lands in that window is
     * the run's real outcome and is reported as such: completion means the resume
     * ran, so the held {@code hitl_resume} ends the stream; an error or a
     * cancellation (a cancel signalled during a rolled-back submit, say) replaces
     * it.
     */
    private final class ApproverStreamingListener implements GroupDiscussionEventListener {

        private final SseChannel channel;
        private GroupConversationEventSink.HitlResumeEvent pendingResume;

        private ApproverStreamingListener(SseChannel channel) {
            this.channel = channel;
        }

        @Override
        public synchronized void onHitlResume(GroupConversationEventSink.HitlResumeEvent event) {
            pendingResume = event;
        }

        /**
         * The resumed run is enqueued: send the held {@code hitl_resume} and end the
         * stream.
         */
        synchronized void resumeEnqueued() {
            if (pendingResume == null) {
                return;
            }
            String resume = toJson(pendingResume);
            pendingResume = null;
            endStream(channel, SseChannel.CloseReason.COMPLETED, () -> sendEvent(channel, GroupConversationEventSink.EVENT_HITL_RESUME, resume));
        }

        @Override
        public synchronized void onGroupComplete(GroupConversationEventSink.GroupCompleteEvent event) {
            if (pendingResume != null) {
                resumeEnqueued();
                return;
            }
            endStream(channel, SseChannel.CloseReason.COMPLETED, () -> sendEvent(channel, GroupConversationEventSink.EVENT_GROUP_COMPLETE,
                    toJson(new GroupConversationEventSink.GroupCompleteEvent(event.state(), null, event.outcome(), event.outcomeReason()))));
        }

        @Override
        public synchronized void onGroupError(GroupConversationEventSink.GroupErrorEvent event) {
            pendingResume = null;
            endStream(channel, SseChannel.CloseReason.FAILED, () -> sendEvent(channel, GroupConversationEventSink.EVENT_GROUP_ERROR, toJson(event)));
        }

        @Override
        public synchronized void onCancelled(GroupConversationEventSink.CancelledEvent event) {
            pendingResume = null;
            endStream(channel, SseChannel.CloseReason.CANCELLED, () -> sendEvent(channel, GroupConversationEventSink.EVENT_CANCELLED, toJson(event)));
        }
    }

    /**
     * Opens a discussion stream on the shared SSE transport ({@link SseStreams}):
     * the same keep-alive, disconnect detection and bounded buffering as the agent
     * turn stream. Refused with {@code 503} when the node is at its stream
     * capacity.
     * <p>
     * No silence backstop. Between two events of a discussion lies a whole member
     * turn, and a member's timeout is its own — a member may be a group, an agent
     * on a slow model or a human whose turn waits for input — so no single
     * deployment timeout says when a silent discussion is stuck. Ending the stream
     * then would leave a live discussion without a stream. The discussion ends its
     * stream itself ({@code group_complete}, {@code group_error},
     * {@code cancelled}); a client that leaves frees the slot at once, and the
     * pending-write bound closes a sink that stops accepting writes (the keep-alive
     * comments fill it).
     * <p>
     * A client that leaves does not cancel the discussion: a discussion is
     * persisted round by round and costs several turns, so it runs on and the
     * client reads the outcome when it reloads. Its stream is closed and released
     * at once instead of being written to (and buffered for) nobody.
     */
    private SseChannel openGroupStream(SseEventSink eventSink, Sse sse) {
        SseChannel channel = sseStreams.open(SseStreams.Kind.GROUP, "group discussion stream", eventSink, sse, keepAliveIntervalSeconds,
                0L, () -> LOGGER.info("Group discussion stream client disconnected — the discussion continues and persists"), () -> {
                });
        // No keep-alive yet: a comment written before the ownership and USE checks
        // return commits the response as 200, and a refusal could no longer reach the
        // caller as a 403. Each path starts it once it is admitted (admitted()).
        return channel;
    }

    /**
     * The stream's caller passed its checks: this request thread writes the
     * response head, before the discussion's thread can
     * ({@link SseChannel#openResponse()}), and from here on the silence is kept
     * alive.
     */
    private static void admitted(SseChannel channel) {
        channel.openResponse();
        channel.startKeepAlive();
    }

    /**
     * Frees the slot of a stream refused before it wrote anything (a plain HTTP
     * error follows).
     */
    private static void releaseIfUnused(SseChannel channel) {
        if (!channel.eventSent()) {
            channel.releaseUnused();
        }
    }

    private void sendEvent(SseChannel channel, String eventName, String data) {
        channel.send(eventName, data);
    }

    /**
     * Ends the stream with its terminal frame under the same claim as the agent
     * stream ({@link SseChannel#tryMarkTerminal}): the path that claims the
     * terminal writes {@code terminalFrame} and closes, in a {@code finally}. A
     * path that loses the claim — to a node shutdown writing its own
     * {@code group_error} — neither writes nor closes, so the claimant's frame is
     * never cut off and the client never receives two terminal frames.
     */
    private void endStream(SseChannel channel, SseChannel.CloseReason reason, Runnable terminalFrame) {
        if (!channel.tryMarkTerminal()) {
            return;
        }
        try {
            terminalFrame.run();
        } finally {
            channel.close(reason);
        }
    }

    private String toJson(Object obj) {
        try {
            return jsonSerialization.serialize(obj);
        } catch (Exception e) {
            LOGGER.warnf("Failed to serialize SSE event: %s", e.getMessage());
            return "{}";
        }
    }

    @Override
    public List<PendingApprovalSummary> listGroupPendingApprovals(String groupId, Integer limit) {
        // Scoped to the group in the path — the query-level filter keeps the listing
        // from leaking other groups.
        return listPendingApprovals(groupId, limit);
    }

    @Override
    public List<PendingApprovalSummary> listAllGroupPendingApprovals(Integer limit) {
        // #21: cross-group inbox — groupId=null lists pending approvals across all
        // groups (the store's existing findByState(state, null, limit) variant, the
        // same one crash recovery uses). Same authz as the per-group endpoint.
        return listPendingApprovals(null, limit);
    }

    /**
     * Shared listing + ownership filter for the per-group and cross-group inboxes.
     * Mirrors RestAgentEngine.listPendingApprovals: admins and designated approvers
     * see all pending items, other callers only their own conversations; anonymous
     * or principal-less callers see nothing (fail-closed).
     */
    private List<PendingApprovalSummary> listPendingApprovals(String groupId, Integer limit) {
        try {
            // Owner-scoping (admins/approvers see all; others see only their own;
            // anonymous sees nothing) lives in HitlAccessGuard so the MCP surface
            // shares the exact same rule verbatim.
            return hitlAccessGuard.listScopedGroupPendingApprovals(groupId, limit != null ? limit : 100);
        } catch (IResourceStore.ResourceStoreException e) {
            throw new InternalServerErrorException("Failed to list pending approvals: " + e.getMessage(), e);
        }
    }
}
