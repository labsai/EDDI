/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.schedule.rest;

import ai.labs.eddi.engine.alerts.AlertSchedules;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointSchedules;
import ai.labs.eddi.engine.documents.job.DocumentJobSchedules;
import ai.labs.eddi.engine.documents.library.DocumentLibrarySchedules;
import ai.labs.eddi.engine.health.HealthSchedules;
import ai.labs.eddi.engine.hitl.oversight.autonomy.HitlAutonomySchedules;
import ai.labs.eddi.engine.exception.ErrorResponses;
import ai.labs.eddi.engine.agenttests.AgentTestConversations;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.schedule.IRestScheduleStore;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.ScheduleOwnerScope;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.FireStatus;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.TriggerType;
import ai.labs.eddi.engine.schedule.model.ScheduleFireLog;
import ai.labs.eddi.engine.schedule.model.ScheduleTiming;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.runtime.internal.CronDescriber;
import ai.labs.eddi.engine.runtime.internal.CronParser;
import ai.labs.eddi.engine.runtime.internal.DreamService;
import ai.labs.eddi.engine.runtime.internal.LessonConsolidationService;
import ai.labs.eddi.engine.runtime.internal.ScheduleFireExecutor;
import ai.labs.eddi.engine.runtime.internal.SchedulePollerService;
import ai.labs.eddi.engine.runtime.internal.TeamCadenceService;
import ai.labs.eddi.engine.continuation.ConversationContinuations;
import ai.labs.eddi.engine.hitl.HitlSchedules;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.integrations.email.EmailPollSchedules;
import ai.labs.eddi.integrations.watch.WatchPollSchedules;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseAudience;
import ai.labs.eddi.configs.rag.rest.KnowledgeBaseOwnerGuard;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.modules.ingestion.RagIngestionSchedules;
import ai.labs.eddi.modules.ingestion.SourceConnectionAccess;
import ai.labs.eddi.modules.llm.tools.impl.FollowUpTools;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.net.URI;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * JAX-RS implementation of {@link IRestScheduleStore}.
 *
 * @author ginccc
 * @since 6.0.0
 */
@ApplicationScoped
@OrgBound
public class RestScheduleStore implements IRestScheduleStore {

    private static final Logger LOGGER = Logger.getLogger(RestScheduleStore.class);

    /**
     * Metadata marker key/value identifying HITL approval-timeout schedules. Such
     * schedules are safety timers behind the human-oversight gate — the general
     * schedule CRUD surface must not let a non-admin fire them (which would
     * side-step the owner/admin/approver check on {@code /resume}) or disarm them
     * (defeating an ABORT/AUTO_REJECT deadline).
     */
    private static final String HITL_TYPE_KEY = HitlSchedules.METADATA_TYPE_KEY;
    private static final String HITL_TYPE_TIMEOUT = HitlSchedules.METADATA_TYPE_TIMEOUT;

    /**
     * Placeholder identity for schedules that act for the system rather than for a
     * specific end user. It is not a real principal — {@code DreamService} refuses
     * to consolidate memories for it — so ownership checks treat it as unowned.
     */
    private static final String SCHEDULER_USER_ID = DreamService.SCHEDULER_PLACEHOLDER_USER_ID;

    /** Server-side ceiling for the schedule listing page size. */
    private static final int MAX_LIST_LIMIT = 1000;

    /** Server-side ceiling for fire-log page sizes. */
    private static final int MAX_FIRE_LOG_LIMIT = 500;

    @Inject
    IScheduleStore scheduleStore;

    @Inject
    ScheduleFireExecutor fireExecutor;

    @Inject
    SchedulePollerService pollerService;

    @Inject
    SecurityIdentity identity;

    @Inject
    OwnershipValidator ownershipValidator;

    @Inject
    ResourceAccessGuard resourceAccessGuard;

    /**
     * USE on the connection an ingestion schedule's source names, for a manual
     * fire. Null outside the container, where the check is skipped, as in the other
     * places that make it.
     */
    @Inject
    SourceConnectionAccess sourceConnectionAccess;

    @Inject
    KnowledgeBaseOwnerGuard ownerGuard = new KnowledgeBaseOwnerGuard();

    @Inject
    IRagStore ragStore;

    @ConfigProperty(name = "eddi.schedule.default-timezone", defaultValue = "UTC")
    String defaultTimeZone;

    @ConfigProperty(name = "eddi.schedule.min-interval-seconds", defaultValue = "60")
    long minIntervalSeconds;

    /**
     * Most enabled schedules one creator may have; {@code <= 0} for no limit.
     */
    @ConfigProperty(name = "eddi.schedule.max-per-owner", defaultValue = "200")
    int maxSchedulesPerOwner;

    /**
     * Most enabled schedules created through the API in the whole deployment;
     * {@code <= 0} for no limit.
     */
    @ConfigProperty(name = "eddi.schedule.max-total", defaultValue = "10000")
    int maxSchedulesTotal;

    /**
     * Read only to warn on create when a persistent conversation never rolls over.
     */
    @ConfigProperty(name = "eddi.schedule.persistent-conversation-max-steps", defaultValue = "0")
    int persistentConversationMaxSteps;

    @Override
    public List<ScheduleConfiguration> readAllSchedules(String agentId, int limit, int offset) {
        try {
            // Paged and deterministically ordered. The listing used to be a single
            // hard-capped page of 500 in whatever order the store returned, so once a
            // deployment held more than that — HITL timeouts, per-user dream schedules
            // and team cadences are all created programmatically — the surplus was
            // invisible and could not be disabled or deleted through the list at all.
            int pageSize = boundedLimit(limit, MAX_LIST_LIMIT);
            int pageOffset = Math.max(0, offset);
            // Redact HITL timeout schedules from non-admins so a plain editor cannot
            // enumerate hitl-timeout-* entries to locate and fire them — as part of the
            // QUERY, not after the page came back. Filtering afterwards counted
            // limit/offset over rows the caller cannot see, so an editor's first page
            // could come back short or empty (HITL timeouts are minted in bursts and
            // sort newest-first) while later pages held their own schedules — and the
            // documented "a full page may be truncated, ask for the next one" rule then
            // told a well-behaved client to stop paging.
            boolean admin = ownershipValidator.isAdmin(identity);
            boolean excludeHitlTimeouts = !admin;
            // Owner-scope the listing IN THE QUERY for the same reason: a non-admin
            // sees only schedules that run as themselves plus unowned/system ones, and
            // filtering a fetched page counted limit/offset over other users' rows —
            // a short or empty page while their own schedules sat on later pages,
            // which the documented paging rule (only a full page may be truncated)
            // tells a client to treat as the end. Admins, and every caller when
            // authorization is disabled, get no owner filter.
            ScheduleOwnerScope ownerScope = admin ? ScheduleOwnerScope.ALL : listingOwnerScope(agentId);
            List<ScheduleConfiguration> schedules;
            if (agentId != null && !agentId.isBlank()) {
                schedules = scheduleStore.readSchedulesByAgentId(agentId, pageSize, pageOffset, excludeHitlTimeouts, ownerScope);
            } else {
                schedules = scheduleStore.readAllSchedules(pageSize, pageOffset, excludeHitlTimeouts, ownerScope);
            }
            // Defence in depth only: the query above already returned just the rows
            // mayRead allows, so this drops nothing.
            List<ScheduleConfiguration> visible = schedules.stream().filter(this::mayRead).toList();
            // Enrich with cron descriptions
            visible.forEach(this::enrichCronDescription);
            return visible;
        } catch (IllegalArgumentException e) {
            LOGGER.warn("Invalid schedule listing request: " + e.getMessage());
            throw new BadRequestException(e.getMessage());
        } catch (Exception e) {
            LOGGER.error("Failed to read schedules", e);
            throw new InternalServerErrorException("Failed to read schedules");
        }
    }

    @Override
    public ScheduleConfiguration readSchedule(String scheduleId) {
        try {
            ScheduleConfiguration schedule = scheduleStore.readSchedule(scheduleId);
            // A schedule runs as (and, for dream consolidation, prunes the memories of)
            // its userId. A non-admin may only read a schedule that runs as themselves,
            // or an unowned/system one — otherwise a plain editor could enumerate
            // another user's per-user schedules through this endpoint. The rest of the
            // listing's rule applies too (mayRead): HITL timeouts stay hidden from
            // non-admins, and under workspace enforcement a system schedule belongs to
            // its creator and to the team of what it drives.
            if (!mayRead(schedule)) {
                throw new ForbiddenException("Access denied: this schedule runs as another user, or belongs to a "
                        + "resource you may not view.");
            }
            enrichCronDescription(schedule);
            return schedule;
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw new NotFoundException("Schedule not found: " + scheduleId);
        } catch (ForbiddenException e) {
            throw e;
        } catch (Exception e) {
            LOGGER.error("Failed to read schedule " + sanitize(scheduleId), e);
            throw new InternalServerErrorException("Failed to read schedule");
        }
    }

    @Override
    public Response createSchedule(ScheduleConfiguration schedule) {
        try {
            // G3: HITL timeout schedules are minted ONLY internally (ConversationService,
            // GroupConversationService, crash recovery — none of which go through REST).
            // Reject any request body carrying the hitl_timeout marker for EVERYONE
            // (even admins): a forged timeout schedule would let the poller
            // force-resume/abort a victim's pending approval with a system actor,
            // side-stepping the owner/admin/approver check on /resume.
            Response bodyGuard = rejectHitlTimeoutBody(schedule, "create");
            if (bodyGuard != null) {
                return bodyGuard;
            }

            Response continuationGuard = rejectContinuationBody(schedule, "create");
            if (continuationGuard != null) {
                return continuationGuard;
            }

            Response ingestionGuard = rejectIngestionBody(schedule, "create");
            if (ingestionGuard != null) {
                return ingestionGuard;
            }

            Response alertGuard = rejectAlertBody(schedule, "create");
            if (alertGuard != null) {
                return alertGuard;
            }

            Response cadenceGuard = rejectTeamCadenceBody(schedule, null, "create");
            if (cadenceGuard != null) {
                return cadenceGuard;
            }

            Response lessonGuard = rejectLessonConsolidationBody(schedule, null, "create");
            if (lessonGuard != null) {
                return lessonGuard;
            }

            // A schedule runs AS its userId — refuse to mint one that acts as
            // somebody else (see requireOwnUserId).
            Response ownerGuard = requireOwnUserId(schedule != null ? schedule.getUserId() : null, "create");
            if (ownerGuard != null) {
                return ownerGuard;
            }

            // A schedule converses with its agent on every fire, and the fire itself is
            // system-initiated — deliberately below the USE gate, because no interactive
            // caller exists then. The gate therefore applies HERE, where the human is:
            // without it, scheduling a private agent is a standing bypass of
            // /agents/{id}/start's check.
            if (schedule != null && schedule.getAgentId() != null && !schedule.getAgentId().isBlank()) {
                resourceAccessGuard.requireAgentUseAccess(schedule.getAgentId());
            }

            // Validate
            validateSchedule(schedule);

            // Apply trigger-type-aware defaults
            applyDefaults(schedule);

            // Stamp the creator from the authenticated identity rather than trusting
            // the body. createdBy exists to answer "who created this schedule" when a
            // rogue one keeps starting conversations, and nothing on this path ever
            // set it — every schedule created through the public API had it null.
            schedule.setCreatedBy(callerPrincipal());
            // ...and what the creator could reach at the time, so every fire can
            // re-check that they may still use the agent (shares with their teams
            // included) without a request around. Never taken from the body.
            schedule.setCreatorTeams(resourceAccessGuard.currentTeamSubjects());
            schedule.setCreatorAdmin(resourceAccessGuard.isAdmin());
            schedule.setDisabledReason(null);

            // A caller must not seed a schedule with a persistent conversation it does
            // not own: the fire path reuses persistentConversationId verbatim and
            // (running below the USE gate, with no request context) would push turns
            // into that conversation. It is populated only by the fire path's own
            // single-field write — never on create. Mirrors the import path, which
            // nulls it for the same reason.
            schedule.setPersistentConversationId(null);
            // Nor may it declare the schedule an agent check-back: those markers tell
            // delete and reset that the conversation is the user's and must be left
            // alone, so only the booking (FollowUpTools, straight to the store) writes
            // them. Dropped rather than refused, so an archive that carries a
            // check-back still imports — as the plain schedule it otherwise is.
            FollowUpTools.stripCheckBackMarkers(schedule);

            // The origin taint (email plan v3 §5.3): a schedule a mail-started turn
            // creates — over httpcalls, MCP or the loopback — fires tainted. Added to
            // what the body says, never taken away by it.
            schedule.setMetadata(TurnOrigin.stampMetadata(schedule.getMetadata(), TurnOrigin.current()));
            // ... and it fires under the email gate of the turn that created it, so the
            // mail cannot book work that later runs ungated. A gate the body names is
            // dropped (only EDDI writes one), and a tainted schedule whose turn's gate
            // is unknown gets the fail-closed one. Decided on the resulting metadata: a
            // body (an imported archive) that says it is tainted is gated too.
            schedule.setMetadata(EmailApprovalGate.gateCreatedSchedule(schedule.getMetadata(), requestEmailGate()));

            // Compute initial nextFire
            computeInitialNextFire(schedule);

            // Counted AFTER the schedule is fully formed and BEFORE it is written: a
            // refused create leaves nothing behind.
            if (schedule.isEnabled()) {
                Response capGuard = requireWithinScheduleCaps(schedule.getCreatedBy());
                if (capGuard != null) {
                    return capGuard;
                }
            }

            String id = scheduleStore.createSchedule(schedule);
            schedule.setId(id);
            enrichCronDescription(schedule);
            schedule.setWarnings(creationWarnings(schedule));

            return Response.created(URI.create("/schedulestore/schedules/" + id)).entity(schedule).build();
        } catch (IllegalArgumentException e) {
            LOGGER.warn("Invalid schedule configuration: " + e.getMessage());
            return invalidSchedule(e);
        } catch (ForbiddenException e) {
            // The USE gate's refusal. Without this rethrow the generic catch below
            // turns a clean 403 into a 500 — the caller cannot tell "you may not
            // schedule that agent" from "the server broke".
            throw e;
        } catch (Exception e) {
            LOGGER.error("Failed to create schedule", e);
            throw new InternalServerErrorException("Failed to create schedule");
        }
    }

    @Override
    public Response updateSchedule(String scheduleId, ScheduleConfiguration schedule) {
        try {
            // G3: reject any request body that would CONVERT a schedule into a HITL
            // timeout (checked on the incoming body — for EVERYONE, even admins),
            // closing the create/update forgery path that side-steps the /resume gate.
            Response bodyGuard = rejectHitlTimeoutBody(schedule, "update");
            if (bodyGuard != null) {
                return bodyGuard;
            }

            Response continuationGuard = rejectContinuationBody(schedule, "update");
            if (continuationGuard != null) {
                return continuationGuard;
            }

            Response ingestionGuard = rejectIngestionBody(schedule, "update");
            if (ingestionGuard != null) {
                return ingestionGuard;
            }

            Response alertGuard = rejectAlertBody(schedule, "update");
            if (alertGuard != null) {
                return alertGuard;
            }

            // ONE read of the stored row, shared by every guard below and by the
            // carry-over. It used to be read three times per PUT — once per guard and
            // once more for the carry-over — so the fields that were carried over were
            // observed by a different query than the one the guards judged, and the
            // unit test had to stub the reads in call order to say anything at all.
            //
            // A genuine not-found leaves `stored` null and falls through: the store's
            // own update surfaces the 404, and this guard cannot be used to probe which
            // schedule ids exist. Any OTHER read failure fails CLOSED — we cannot prove
            // the target is not a HITL safety timeout, nor whose it is.
            ScheduleConfiguration stored;
            try {
                stored = scheduleStore.readSchedule(scheduleId);
            } catch (IResourceStore.ResourceNotFoundException e) {
                stored = null;
            } catch (Exception e) {
                LOGGER.error("Failed to read schedule " + sanitize(scheduleId) + " while authorizing an update", e);
                return Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                        .entity("Unable to verify schedule authorization; refusing to update schedule.")
                        .build();
            }

            // A HITL timeout schedule is a safety timer — a plain editor must not
            // be able to mutate it (e.g. push its nextFire far out to defeat an
            // ABORT/AUTO_REJECT deadline). Detect via the STORED schedule so a
            // request body that omits the metadata cannot bypass the check.
            Response systemGuard = rejectSystemSchedule(stored, "update");
            if (systemGuard != null) {
                return systemGuard;
            }

            Response guard = requireAdminForHitl(stored, "update");
            if (guard != null) {
                return guard;
            }

            // Judged on the STORED row, for the same reason as the HITL guard: a PUT
            // that omits metadata keeps the stored markers (carryOverNonEditableFields),
            // so the body alone cannot say what the schedule will be after the write.
            Response managedGuard = guardManagedSchedule(stored);
            if (managedGuard != null) {
                return managedGuard;
            }

            Response cadenceGuard = rejectTeamCadenceBody(schedule, stored, "update");
            if (cadenceGuard != null) {
                return cadenceGuard;
            }

            Response lessonGuard = rejectLessonConsolidationBody(schedule, stored, "update");
            if (lessonGuard != null) {
                return lessonGuard;
            }

            // Same USE gate as create: an update can re-point an existing schedule at a
            // different agent, which is the same act as scheduling that agent afresh.
            if (schedule != null && schedule.getAgentId() != null && !schedule.getAgentId().isBlank()) {
                resourceAccessGuard.requireAgentUseAccess(schedule.getAgentId());
            }

            // BOTH sides matter, and checking only one is the bug this replaces.
            //
            // STORED userId — "may I touch this schedule at all?". Guarding only the
            // body let a non-admin PUT over a schedule owned by victim-42 as long as
            // the body left userId unset (or "system:scheduler", which is exempt):
            // the guard passed and the update ran, so the caller could retarget the
            // agent/cron/message or effectively disarm the victim's dream schedule.
            // fireNow already checks the stored value for exactly this reason.
            //
            // BODY userId — "may I make it act as this identity?", i.e. the re-point
            // path that would aim an otherwise harmless schedule at another user.
            Response storedOwnerGuard = requireOwnUserId(stored != null ? stored.getUserId() : null, "update");
            if (storedOwnerGuard != null) {
                return storedOwnerGuard;
            }

            // Under workspace enforcement a system schedule belongs to its creator and
            // to the team of what it drives (mayManage) — the owner check above passes
            // every unowned row.
            if (stored != null) {
                Response manageGuard = requireMayManage(stored, "update");
                if (manageGuard != null) {
                    return manageGuard;
                }
            }

            Response ownerGuard = requireOwnUserId(schedule != null ? schedule.getUserId() : null, "update");
            if (ownerGuard != null) {
                return ownerGuard;
            }

            validateSchedule(schedule);

            // Same order as createSchedule, and for the same reason: PUT is a full
            // replace, so a field the body omits must be defaulted rather than
            // persisted empty. Update skipped this entirely, so an absent userId was
            // stored as null instead of SCHEDULER_USER_ID — and because ownership
            // treats null as unowned, an editor updating their OWN schedule silently
            // made it writable by every other editor.
            //
            // (The blank-timeZone half of that report was a different bug in a
            // different place: validateSchedule runs BEFORE this on both paths, and it
            // was validateSchedule's own ZoneId.of that threw. Fixed in zoneOf().)
            //
            // Deliberately AFTER the ownership guards above, so they judge what the
            // caller actually sent rather than what defaulting turned it into.
            applyDefaults(schedule);

            // A PUT edits CONFIGURATION; it must not rewrite provenance or the fire
            // lifecycle. Both are absent from the normal request shape (the Manager,
            // curl and MCP all send the editable fields only), so taking them from the
            // body meant an edit nulled createdAt/createdBy/lastFired and reset an
            // in-flight fire's state — re-opening a claim on a schedule that was
            // running. Carry them over from the stored row instead.
            carryOverNonEditableFields(stored, schedule);
            // The administrator booking belongs to the administrator's own approval of
            // what the schedule runs. An edit by anybody else that changes what it runs
            // (the agent it targets, the message) is not that approval, so the flag does
            // not survive it: the chain such a schedule starts is re-checked against the
            // user it runs as. A rename or a timing change keeps the booking.
            if (stored != null && stored.isCreatorAdmin() && !resourceAccessGuard.isAdmin()
                    && (!Objects.equals(stored.getAgentId(), schedule.getAgentId()) || !Objects.equals(stored.getMessage(), schedule.getMessage()))) {
                schedule.setCreatorAdmin(false);
            }

            // The origin taint is sticky: an edit keeps the stored one whatever the body
            // says, and an edit from a tainted turn taints the schedule (email plan v3
            // §5.3) — otherwise rewriting the message of an existing schedule would be
            // an untainted conversation start.
            schedule.setMetadata(TurnOrigin.stampMetadata(schedule.getMetadata(),
                    TurnOrigin.combine(TurnOrigin.fromMetadata(stored != null ? stored.getMetadata() : null), TurnOrigin.current())));
            // The email gate a check-back carries is as sticky as the origin it travels
            // with.
            schedule.setMetadata(EmailApprovalGate.keepStoredGate(schedule.getMetadata(), stored != null ? stored.getMetadata() : null));
            // An edit from a tainted request of a schedule without an armed gate gates
            // it, as a create from that request would: the edit can rewrite the message.
            // So does an edit whose body brings a taint the stored row did not have (an
            // import over an existing id): it is gated exactly as the same body created
            // anew would be.
            boolean newlyOrStillTaintedByThisEdit = TurnOrigin.current() != null
                    || !TurnOrigin.isEmail(TurnOrigin.fromMetadata(stored != null ? stored.getMetadata() : null));
            schedule.setMetadata(
                    EmailApprovalGate.gateEditedSchedule(schedule.getMetadata(), newlyOrStillTaintedByThisEdit, requestEmailGate()));

            // Recompute nextFire from the edited timing, and hand it to the store as it
            // is. A row on an unresolved run keeps the due time that names that run
            // (FireStatus.holdsUnresolvedRun) - but the store decides that, in the same
            // atomic write, against the status the row has when the write lands. Putting
            // the due time read above into the body instead wrote an occurrence that had
            // completed in the meantime back onto the now PENDING row, and the next poll
            // fired it a second time.
            computeInitialNextFire(schedule);

            scheduleStore.updateSchedule(scheduleId, schedule);
            return Response.ok().build();
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw new NotFoundException("Schedule not found: " + scheduleId);
        } catch (IllegalArgumentException e) {
            LOGGER.warn("Invalid schedule update for " + sanitize(scheduleId) + ": " + sanitize(e.getMessage()));
            return invalidSchedule(e);
        } catch (ForbiddenException e) {
            // The USE gate's refusal. Without this rethrow the generic catch below
            // turns a clean 403 into a 500 — the caller cannot tell "you may not
            // schedule that agent" from "the server broke".
            throw e;
        } catch (Exception e) {
            LOGGER.error("Failed to update schedule " + sanitize(scheduleId), e);
            throw new InternalServerErrorException("Failed to update schedule");
        }
    }

    @Override
    public Response deleteSchedule(String scheduleId) {
        try {
            // Deleting a HITL timeout schedule disarms a safety deadline (admin-only),
            // and deleting another user's schedule is an ownership violation — both are
            // enforced here. The conventional HITL cleanup path is
            // POST /agents/{conversationId}/resume or .../cancel.
            Response guard = requireMutableSchedule(scheduleId, "delete");
            if (guard != null) {
                return guard;
            }
            ScheduleConfiguration stored = readOrNull(scheduleId);
            scheduleStore.deleteSchedule(scheduleId);
            if (stored != null) {
                // The schedule is gone for good, so nothing will ever fire into its
                // persistent conversation again; leaving it READY kept it open (and,
                // for a heartbeat, a long document) with no owner to end it.
                fireExecutor.endPersistentConversation(stored);
            }
            return Response.noContent().build();
        } catch (ForbiddenException | WebApplicationException e) {
            // Keep a downstream 403/404 (or any other mapped status) as-is instead of
            // flattening it into a 500 — the same rethrow the other mutation paths do.
            throw e;
        } catch (Exception e) {
            LOGGER.error("Failed to delete schedule " + sanitize(scheduleId), e);
            throw new InternalServerErrorException("Failed to delete schedule");
        }
    }

    @Override
    public Response enableSchedule(String scheduleId) {
        Response guard = requireMutableSchedule(scheduleId, "enable");
        if (guard != null) {
            return guard;
        }
        return setEnabled(scheduleId, true);
    }

    @Override
    public Response disableSchedule(String scheduleId) {
        // Disabling a HITL timeout schedule is equivalent to disarming it, and
        // disabling another user's schedule is an ownership violation.
        Response guard = requireMutableSchedule(scheduleId, "disable");
        if (guard != null) {
            return guard;
        }
        return setEnabled(scheduleId, false);
    }

    @Override
    public Response fireNow(String scheduleId) {
        try {
            ScheduleConfiguration schedule = scheduleStore.readSchedule(scheduleId);
            // A HITL timeout schedule fires the configured AUTO_APPROVE/AUTO_REJECT/
            // ABORT decision with a system actor and NO owner/admin/approver check.
            // Manually firing it here would side-step the authorization gate on
            // POST /agents/{conversationId}/resume, so refuse for EVERYONE — the
            // human decision must go through /resume or /cancel. Internal firing
            // via SchedulePollerService bypasses this REST surface and is unaffected.
            if (RagIngestionSchedules.isIngestionSchedule(schedule != null ? schedule.getMetadata() : null)) {
                // Firing one crawls, re-embeds and can tombstone a knowledge base, which
                // the REST endpoints for the same action gate on EDIT of that knowledge
                // base. Without this check, USE on any agent plus a schedule id is a
                // standing bypass of it.
                String ragConfigId = RagIngestionSchedules.ragConfigId(schedule.getMetadata());
                if (ragConfigId == null || ragConfigId.isBlank()) {
                    return Response.status(Response.Status.BAD_REQUEST)
                            .entity("This ingestion schedule names no knowledge base and cannot be fired.").build();
                }
                resourceAccessGuard.requireAccess(ragConfigId, AccessLevel.EDIT, "RAG configuration");
                requireMayUseScheduledSourceConnection(schedule.getMetadata(), ragConfigId);
            }
            if (EmailPollSchedules.isEmailPollSchedule(schedule != null ? schedule.getMetadata() : null)) {
                // Polling now reads the mailbox and starts turns: the authority of
                // editing the integration.
                String integrationId = EmailPollSchedules.integrationId(schedule.getMetadata());
                if (integrationId == null || integrationId.isBlank()) {
                    return Response.status(Response.Status.BAD_REQUEST)
                            .entity("This email poll schedule names no integration and cannot be fired.").build();
                }
                resourceAccessGuard.requireAccess(integrationId, AccessLevel.EDIT, "channel integration");
            }
            if (WatchPollSchedules.isWatchPollSchedule(schedule != null ? schedule.getMetadata() : null)) {
                // A poll fetches the watch's sources and starts turns: the authority of
                // editing the integration.
                String integrationId = WatchPollSchedules.integrationId(schedule.getMetadata());
                if (integrationId == null || integrationId.isBlank()) {
                    return Response.status(Response.Status.BAD_REQUEST)
                            .entity("This watch poll schedule names no integration and cannot be fired.").build();
                }
                resourceAccessGuard.requireAccess(integrationId, AccessLevel.EDIT, "channel integration");
                // Judged on the schedule row, so the limit holds across the cluster.
                Instant last = schedule.getLastFired();
                if (last != null && last.isAfter(Instant.now().minusSeconds(60))) {
                    return Response.status(429).type(MediaType.TEXT_PLAIN).entity("This watch was polled less than a minute ago.").build();
                }
            }
            if (TeamCadenceService.isTeamCadenceSchedule(schedule != null ? schedule.getMetadata() : null)) {
                // A cadence fire pulls the group's backlog and runs a discussion as the
                // cadence's creator: the same authority as editing the group's cadences,
                // which RestGroupWorkspace and guardManagedSchedule gate on EDIT of the group.
                resourceAccessGuard.requireAccess(governingResourceId(schedule), AccessLevel.EDIT, "group");
            }
            if (LessonConsolidationService.isLessonConsolidationSchedule(schedule != null ? schedule.getMetadata() : null)) {
                // A fire runs a model-backed consolidation that merges and retires the
                // team's lessons, at its cost: the authority of RestGroupLessons.run,
                // EDIT of the group. Checked before the owner/manage checks below, so
                // the schedule's creator cannot fire it after losing EDIT.
                Object groupId = schedule.getMetadata().get(LessonConsolidationService.METADATA_GROUP_ID_KEY);
                if (groupId == null || groupId.toString().isBlank()) {
                    return Response.status(Response.Status.BAD_REQUEST)
                            .entity("This lesson consolidation schedule names no group and cannot be fired.").build();
                }
                resourceAccessGuard.requireAccess(groupId.toString(), AccessLevel.EDIT, "group");
            }
            if (AuditCheckpointSchedules.isCheckpoint(schedule != null ? schedule.getMetadata() : null) && !resourceAccessGuard.isAdmin()) {
                // A fire runs a deployment-wide checkpoint, which POST /auditstore/checkpoints
                // reserves to eddi-admin. With workspace restrictions off the owner and
                // manage checks below pass for an unowned system row, so an editor would
                // otherwise reach that operation through here.
                return Response.status(Response.Status.FORBIDDEN).entity("Firing the audit checkpoint schedule requires eddi-admin.").build();
            }
            if (DocumentLibrarySchedules.isReaper(schedule != null ? schedule.getMetadata() : null) && !resourceAccessGuard.isAdmin()) {
                // A fire runs a deployment-wide retention pass that deletes documents of
                // every user: the same authority as recovering its schedule.
                return Response.status(Response.Status.FORBIDDEN).entity("Firing the document library reaper schedule requires eddi-admin.")
                        .build();
            }

            if (isHitlSchedule(schedule)) {
                LOGGER.warnf("Refused manual fire of HITL timeout schedule %s (name=%s) — "
                        + "human decisions must go through /resume or /cancel", sanitize(scheduleId), sanitize(schedule.getName()));
                return Response.status(Response.Status.CONFLICT)
                        .entity("This schedule is a human-in-the-loop approval timeout and cannot be fired manually. "
                                + "Approve or reject via POST /agents/{conversationId}/resume, "
                                + "or terminate via POST /agents/{conversationId}/cancel.")
                        .build();
            }
            if (ConversationContinuations.isContinuationSchedule(schedule != null ? schedule.getMetadata() : null)) {
                // The next turn of a self-continuing conversation: the engine armed it
                // after a committed turn and runs it once, with its own input and
                // once-only check. Firing it by hand would run another user's job early,
                // on the request's identity rather than none.
                LOGGER.warnf("Refused manual fire of continuation schedule %s (name=%s)", sanitize(scheduleId),
                        sanitize(schedule.getName()));
                return Response.status(Response.Status.CONFLICT)
                        .entity("This schedule is the next turn of a self-continuing conversation and cannot be fired manually. "
                                + "It runs on its own; end or cancel the conversation to stop it.")
                        .build();
            }
            // Checked on the STORED schedule: firing one that acts as another user is
            // the step that actually executes as them — including the
            // dreamType=dream_consolidation fast-path, which prunes and rewrites that
            // user's persistent memories.
            Response ownerGuard = requireOwnUserId(schedule.getUserId(), "fire");
            if (ownerGuard != null) {
                return ownerGuard;
            }
            Response manageGuard = requireMayManage(schedule, "fire");
            if (manageGuard != null) {
                return manageGuard;
            }
            // Claim it first, on the poller's own terms. Without a claim a manual fire
            // ran concurrently with the poller's fire of the same schedule — and with
            // conversationStrategy=persistent both pushed a turn into the SAME
            // conversation. A refused claim is a conflict, not a server error — but
            // WHY it was refused matters to the operator, so say which state blocked
            // it (see manualFireRefusalReason).
            if (!pollerService.claimForManualFire(schedule)) {
                LOGGER.warnf("Refused manual fire of schedule %s — could not claim it (fireStatus=%s)",
                        sanitize(scheduleId), schedule.getFireStatus());
                return Response.status(Response.Status.CONFLICT)
                        .entity(manualFireRefusalReason(schedule))
                        .build();
            }
            // The attempt this actually is, not a constant 1: a schedule already on its
            // third failed attempt used to log a manual retry as "attempt 1", so the
            // fire log read as a fresh first try and hid the failure history.
            int attemptNumber = schedule.getFailCount() + 1;
            ScheduleFireLog fireLog = null;
            boolean abandoned = false;
            try {
                // A manual fire from a tainted turn taints the schedule itself (email plan
                // v3 §5.3), as its retry or enable would: the fire below binds the
                // request's taint on this attempt, but a retry of the same occurrence after
                // a failure or an expired lease runs on the poller, which knows only what
                // is stored. Once claimed, so a refused fire changes nothing; before the
                // fire, so a stamp that fails stops it (the claim is released below). The
                // stamp writes metadata.turnOrigin alone and leaves the claim as it is.
                stampTurnOrigin(scheduleId);
                // Bounded like a polled fire: unbounded, a long run outlived its claim's
                // lease and the poller started the same schedule a second time.
                String instanceId = pollerService.getInstanceId();
                // Read here, on the request thread: the fire runs on another one, and a
                // manual fire from a tainted turn must run tainted (email plan v3 §5.3).
                String origin = TurnOrigin.current();
                fireLog = SchedulePollerService.runWithinDeadline(
                        () -> TurnOrigin.callWith(origin, () -> fireExecutor.fire(schedule, instanceId, attemptNumber)),
                        pollerService.manualFireDeadline());
            } catch (SchedulePollerService.FireAbandonedException e) {
                // Not released: a worker that ignores the interrupt is still acting, and
                // releasing the
                // claim would let the poller start another attempt alongside it. The lease
                // expiry
                // counts it as a failed attempt.
                abandoned = true;
                LOGGER.warnf("Manual fire of schedule %s was abandoned (%s); its claim is left to expire", sanitize(scheduleId),
                        e.getMessage());
            } finally {
                // Always release the claim, whatever happened — a manual fire that left
                // the row CLAIMED would block the poller until the lease expired.
                //
                // Park the interrupt across that write, exactly as
                // SchedulePollerService.fireClaimedSchedule does. ScheduleFireExecutor
                // re-asserts a consumed interrupt before returning, so on the interrupted
                // path (client disconnect, shutdown, RESTEasy cancellation) this block
                // would otherwise run with the flag set — and the synchronous Mongo driver
                // throws MongoInterruptedException on connection checkout.
                // recordManualFireOutcome swallows that, so the claim would never be
                // released and failCount never incremented: precisely the leak this
                // finally exists to prevent, self-healing only once the lease expires. The
                // flag is re-asserted immediately afterwards so the cancellation signal
                // still reaches the caller.
                boolean wasInterrupted = Thread.interrupted();
                try {
                    if (!abandoned) {
                        pollerService.recordManualFireOutcome(schedule, fireLog);
                    }
                } finally {
                    if (wasInterrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
            if (abandoned) {
                return Response.status(Response.Status.GATEWAY_TIMEOUT)
                        .entity("The fire did not finish within its bound and was interrupted; it may still be running. The schedule stays claimed "
                                + "until its lease expires, then counts as a failed attempt.")
                        .build();
            }
            return Response.ok(fireLog).build();
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw new NotFoundException("Schedule not found: " + scheduleId);
        } catch (ForbiddenException e) {
            // The EDIT gates above (knowledge base, group). The generic catch below used to
            // turn their clean 403 into a 500.
            throw e;
        } catch (Exception e) {
            LOGGER.error("Failed to manually fire schedule " + sanitize(scheduleId), e);
            throw new InternalServerErrorException("Failed to fire schedule");
        }
    }

    @Override
    public List<ScheduleFireLog> readFireLogs(String scheduleId, int limit) {
        try {
            int bounded = boundedLimit(limit, MAX_FIRE_LOG_LIMIT);
            // A fire log carries the conversation ids and errors of every run; it is part
            // of the schedule and visible exactly when the schedule is (readSchedule's
            // rule and answer). A schedule that no longer exists leaves its logs to
            // administrators.
            ScheduleConfiguration schedule;
            try {
                schedule = scheduleStore.readSchedule(scheduleId);
            } catch (IResourceStore.ResourceNotFoundException e) {
                schedule = null;
            }
            if (schedule == null && !ownershipValidator.isAdmin(identity)) {
                throw new NotFoundException("Schedule not found: " + scheduleId);
            }
            if (schedule != null && !mayRead(schedule)) {
                throw new ForbiddenException("Access denied: this schedule runs as another user, or belongs to a "
                        + "resource you may not view.");
            }
            return scheduleStore.readFireLogs(scheduleId, bounded);
        } catch (NotFoundException | ForbiddenException e) {
            throw e;
        } catch (IllegalArgumentException e) {
            LOGGER.warn("Invalid fire log limit: " + e.getMessage());
            throw new BadRequestException(e.getMessage());
        } catch (Exception e) {
            LOGGER.error("Failed to read fire logs for schedule " + sanitize(scheduleId), e);
            throw new InternalServerErrorException("Failed to read fire logs");
        }
    }

    @Override
    public List<ScheduleFireLog> readFailedFires(int limit) {
        try {
            List<ScheduleFireLog> failed = scheduleStore.readFailedFireLogs(boundedLimit(limit, MAX_FIRE_LOG_LIMIT));
            if (ownershipValidator.isAdmin(identity)) {
                return failed;
            }
            // The dead-letter view carries the conversation ids and error text of every
            // failed run — the same data /{id}/fires shows only when its schedule is
            // visible. Non-admins get the entries of schedules mayRead admits, which can
            // leave the page shorter than the limit: this is an operator view, not a
            // paged listing, so a short page is honest rather than a truncation signal.
            Map<String, Boolean> visible = new HashMap<>();
            List<ScheduleFireLog> scoped = new ArrayList<>();
            for (ScheduleFireLog log : failed) {
                if (log != null && visible.computeIfAbsent(log.scheduleId(), this::mayReadById)) {
                    scoped.add(log);
                }
            }
            return scoped;
        } catch (IllegalArgumentException e) {
            LOGGER.warn("Invalid fire log limit: " + e.getMessage());
            throw new BadRequestException(e.getMessage());
        } catch (Exception e) {
            LOGGER.error("Failed to read failed fires", e);
            throw new InternalServerErrorException("Failed to read failed fires");
        }
    }

    /**
     * Validate and cap a caller-supplied {@code limit}.
     * <p>
     * The value used to be passed straight through, and the two backends read it
     * differently: the MongoDB driver treats {@code limit(0)} as "no limit" while
     * PostgreSQL's {@code LIMIT 0} returns nothing, so {@code ?limit=0} dumped
     * every fire log ever written on one backend and an empty list on the other. An
     * unbounded positive value was accepted on both. Rejecting non-positive values
     * and capping the rest gives the parameter one meaning everywhere.
     */
    private static int boundedLimit(int limit, int max) {
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be greater than 0");
        }
        return Math.min(limit, max);
    }

    /**
     * A manual fire of an ingestion schedule runs its source now, on the caller's
     * request: the same USE on the source's connection a direct run needs
     * ({@code RestRagIngestion.runSource}), checked against the version the fire
     * will run. An unattended fire keeps running on the authority of the save that
     * scheduled it. A knowledge base that cannot be read is refused rather than
     * waved through.
     */
    private void requireMayUseScheduledSourceConnection(Map<String, Object> metadata, String ragConfigId) {
        if (sourceConnectionAccess == null) {
            return;
        }
        Integer version = RagIngestionSchedules.ragConfigVersion(metadata);
        RagConfiguration knowledgeBase;
        try {
            // The version the fire reads: a continuation names none and drains the current
            // one.
            if (RagIngestionSchedules.isContinuation(metadata)) {
                version = ragStore.getCurrentResourceId(ragConfigId).getVersion();
            }
            knowledgeBase = ragStore.read(ragConfigId, version == null ? 1 : version);
        } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceNotFoundException e) {
            throw new ForbiddenException("The knowledge base this schedule runs could not be read to check the "
                    + "connection its source uses; it was not fired.");
        }
        IngestionSource source = knowledgeBase == null
                ? null
                : knowledgeBase.findSource(RagIngestionSchedules.sourceId(metadata));
        // One person's own sources run on their request only.
        if (KnowledgeBaseAudience.isOwnerOnly(knowledgeBase) && !ownerGuard.isOwner(knowledgeBase)) {
            throw new ForbiddenException("Only the owner of this knowledge base may run its sources.");
        }
        if (source != null) {
            // A source that is gone fails the fire without reading anything.
            sourceConnectionAccess.requireMayUse(source);
        }
    }

    @Override
    public Response retryDeadLetter(String scheduleId) {
        try {
            // A HITL timeout schedule is a safety timer: requeuing it re-arms the
            // AUTO_REJECT/AUTO_APPROVE/ABORT decision on a system actor. Like every
            // other HITL mutation (update/delete/enable/disable), restrict it to
            // admins so an editor cannot manipulate another user's pending approval —
            // and, like them, refuse a non-owner retrying another user's schedule.
            Response guard = requireMutableSchedule(scheduleId, "retry");
            if (guard != null) {
                return guard;
            }
            // The retry fires later, on the poller: a tainted turn's retry taints the
            // schedule itself (email plan v3 §5.3), as an edit from it would — once the
            // retry is known to be possible, so a refused retry changes nothing. The
            // requeue stays conditional on DEAD_LETTERED for a state that moves in
            // between.
            if (TurnOrigin.current() != null) {
                ScheduleConfiguration deadLettered = scheduleStore.readSchedule(scheduleId);
                if (deadLettered == null || deadLettered.getFireStatus() != FireStatus.DEAD_LETTERED) {
                    throw new IResourceStore.ResourceNotFoundException("Schedule not dead-lettered: " + scheduleId);
                }
                stampTurnOrigin(scheduleId);
            }
            scheduleStore.requeueDeadLetter(scheduleId);
            return Response.ok().build();
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw new NotFoundException("Schedule not found or not dead-lettered: " + scheduleId);
        } catch (Exception e) {
            LOGGER.error("Failed to retry dead-letter " + sanitize(scheduleId), e);
            throw new InternalServerErrorException("Failed to retry dead-letter");
        }
    }

    /**
     * Writes the origin taint of the request into the stored schedule's metadata
     * when the request is tainted and the schedule is not yet; otherwise nothing.
     * The write sets the origin alone ({@link IScheduleStore#setTurnOrigin}): the
     * copy read here only decides whether to write, so a configuration edit
     * committed since that read is not reverted.
     */
    private void stampTurnOrigin(String scheduleId) throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        String origin = TurnOrigin.current();
        if (origin == null) {
            return;
        }
        ScheduleConfiguration stored = scheduleStore.readSchedule(scheduleId);
        if (stored == null) {
            return;
        }
        String known = TurnOrigin.fromMetadata(stored.getMetadata());
        String raised = TurnOrigin.combine(known, origin);
        if (!raised.equals(known)) {
            scheduleStore.setTurnOrigin(scheduleId, raised);
        }
    }

    /**
     * The email gate of the turn behind a tainted request, in its sticky form, or
     * null when it is not known — the caller then gates fail-closed. Only the
     * origin taint crosses the HTTP hop into this resource (as the sender-role tool
     * ceiling does not), so the gate itself is unknown here.
     */
    private static Map<String, Object> requestEmailGate() {
        return null;
    }

    /**
     * Clear a dead letter without retrying it, re-armed at its next regular fire.
     * <p>
     * Only a DEAD_LETTERED schedule can be dismissed; anything else is a 409. The
     * state is checked twice, and only the second check is authoritative: the read
     * gives an honest error for the common case (the Manager offers "Dismiss" on
     * failed fire LOGS, whose schedule may since have recovered or be running), and
     * the store's write is itself conditional on DEAD_LETTERED, so a requeue and
     * claim racing in between cannot be reset to PENDING under a running fire.
     */
    @Override
    public Response dismissDeadLetter(String scheduleId) {
        try {
            // Dismissing a one-shot HITL timeout schedule disarms it permanently
            // (markCompleted with a null nextFire disables it) — exactly the
            // "editor cannot disarm an ABORT/AUTO_REJECT safety timeout" guarantee the
            // other mutation paths enforce. Require admin here too, and refuse a
            // non-owner dismissing another user's schedule.
            Response guard = requireMutableSchedule(scheduleId, "dismiss");
            if (guard != null) {
                return guard;
            }
            // The next fire is computed from the timing stored when the write lands: an
            // edit made while the run was dead-lettered kept the run's due time and
            // stored its new timing, which is what the dismissal must re-arm from. The
            // write is conditional on the timing that was read; when an edit lands in
            // between, it matches nothing and the row is read again. Every attempt is
            // conditional: a deadline computed from a timing that is no longer stored
            // is never written, and a timing still changing when the attempts run out
            // is a 409 the caller can repeat.
            for (int attempt = 1; attempt <= RESOLVE_ATTEMPTS; attempt++) {
                ScheduleConfiguration schedule = scheduleStore.readSchedule(scheduleId);
                if (schedule.getFireStatus() != FireStatus.DEAD_LETTERED) {
                    return notDeadLettered(attempt == 1 ? schedule.getFireStatus() : null);
                }
                // A dismissed schedule fires again at its next regular time: a tainted
                // turn's dismissal taints it (email plan v3 §5.3), as its retry would.
                // The taint travels INTO the conditional write, so a written dismissal
                // is tainted in that same write and a 409 leaves the stored origin as
                // it was: no window in which the re-armed schedule is untainted.
                if (scheduleStore.dismissDeadLetterIfTimingUnchanged(scheduleId, computeNextFireForSchedule(schedule),
                        ScheduleTiming.of(schedule), TurnOrigin.current())) {
                    return Response.ok().build();
                }
            }
            return timingKeptChanging("dismissed");
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw new NotFoundException("Schedule not found: " + scheduleId);
        } catch (Exception e) {
            LOGGER.error("Failed to dismiss dead-letter " + sanitize(scheduleId), e);
            throw new InternalServerErrorException("Failed to dismiss dead-letter");
        }
    }

    // --- Helpers ---

    /**
     * How often {@code /enable} and {@code /dismiss} read the row again when an
     * edit changed its timing between their read and their write. Every attempt is
     * conditional; when the timing changed on each of them, the request is a 409
     * ({@link #timingKeptChanging}).
     */
    private static final int RESOLVE_ATTEMPTS = 3;

    /**
     * The timing was edited between every read and write of a resolution: nothing
     * was written, and repeating the request re-arms from the timing stored then.
     */
    private static Response timingKeptChanging(String action) {
        return Response.status(Response.Status.CONFLICT)
                .entity("The schedule's timing was changed while it was being " + action + "; nothing was written. Repeat the request.")
                .build();
    }

    private static Response notDeadLettered(FireStatus current) {
        return Response.status(Response.Status.CONFLICT)
                .entity("Only a dead-lettered schedule can be dismissed; this one is "
                        + (current != null ? current.name() : "no longer dead-lettered") + ".")
                .build();
    }

    /**
     * Why a manual fire could not claim the schedule, phrased for the operator who
     * just pressed "Fire now".
     * <p>
     * {@code tryClaim} accepts exactly three states — PENDING, FAILED whose
     * {@code nextRetryAt} has fallen due, and a CLAIMED row whose lease has expired
     * — so a refusal is by no means always "someone else is firing it". A schedule
     * still waiting out its retry backoff, or one that has been dead-lettered, is
     * refused too, and those are precisely the states an operator reaches for the
     * manual fire from. Answering all three with "already being fired" sends them
     * hunting for a fire that does not exist, and hides the one endpoint that would
     * actually help.
     */
    private static String manualFireRefusalReason(ScheduleConfiguration schedule) {
        FireStatus status = schedule != null ? schedule.getFireStatus() : null;
        if (schedule != null && !schedule.isEnabled()) {
            return "This schedule is disabled, and a disabled schedule cannot be claimed or fired. "
                    + "Use POST /schedulestore/schedules/{id}/enable first.";
        }
        if (FireStatus.DEAD_LETTERED == status) {
            return "This schedule is dead-lettered after " + schedule.getFailCount()
                    + " failed attempt(s) and will not fire until it is requeued. "
                    + "Use POST /schedulestore/schedules/{id}/retry.";
        }
        if (FireStatus.FAILED == status) {
            // NOT /retry: requeueDeadLetter filters on fireStatus=DEAD_LETTERED on both
            // backends, so a FAILED schedule sent there gets a 404 "not found or not
            // dead-lettered" — the operator ends up hunting for something that does not
            // exist, which is exactly what this message was rewritten to avoid.
            // setScheduleEnabled clears fireStatus, failCount and nextRetryAt
            // unconditionally, so /enable is the endpoint that actually recovers it.
            return "This schedule is in the FAILED state and its retry is not due yet"
                    + (schedule.getNextRetryAt() != null ? " (next retry at " + schedule.getNextRetryAt() + ")" : "")
                    + ". Use POST /schedulestore/schedules/{id}/enable to clear the failure state, "
                    + "or wait for the retry to fall due.";
        }
        return "This schedule is already being fired (claimed by another instance or the poller). Try again shortly.";
    }

    /**
     * Copy the fields a PUT may not edit from the stored schedule onto the incoming
     * body: provenance ({@code createdAt}, {@code createdBy} and the creator's
     * access snapshot), why the system disabled it, fire history
     * ({@code lastFired}), the claim record ({@code claimedBy}, {@code claimedAt},
     * {@code fireId}, {@code nextRetryAt}) and {@code persistentConversationId}.
     * <p>
     * On MongoDB the update was a whole-document replace, so every one of these
     * read back null after any edit that did not echo them — the audit trail simply
     * vanished.
     * <p>
     * {@code fireStatus} and {@code failCount} are deliberately absent from this
     * list, and from both stores' {@code updateSchedule}. Carrying them over made
     * the PUT a read-modify-write over live lifecycle state: a carry-over that
     * observed PENDING, followed by a poller {@code tryClaim} before the UPDATE
     * landed, wrote PENDING back over the fresh claim and let the next poll fire a
     * schedule that was still running. Narrowing that window is not the same as
     * closing it, so the two columns are simply not part of an ordinary
     * configuration update — they belong to {@code tryClaim},
     * {@code markCompleted}, {@code markFailed}, {@code setScheduleEnabled} and
     * {@code requeueDeadLetter}.
     * <p>
     * {@code enabled} is carried over unconditionally, whatever the body says. It
     * is a runtime switch owned by {@code /enable} and {@code /disable}, and both
     * stores' {@code updateSchedule} leave it out of the write, so the stored value
     * survives even if it changed after this read. Taking it from the body let an
     * editor whose copy predated another operator's disable re-enable the schedule
     * by saving — and the model defaults it to {@code true}, so omitting it did the
     * same. Setting it here only keeps the in-memory body honest about what the row
     * will hold; the store is what guarantees it.
     * <p>
     * Recovering a FAILED or DEAD_LETTERED schedule is therefore deliberately NOT a
     * side effect of editing it: {@code POST /schedulestore/schedules/{id}/enable}
     * and {@code POST /schedulestore/schedules/{id}/retry} both clear the failure
     * state explicitly.
     * <p>
     * Three EDITABLE fields are carried over too, but only when the body omits
     * them: {@code metadata}, {@code tenantId} and {@code allowSelfScheduling}.
     * {@code metadata} is what selects the fire path — dream consolidation, team
     * cadence, RAG ingestion, HITL timeout — so a client that does not echo it (the
     * Manager's schedule editor never did) silently turned an edited system
     * schedule into a plain chat schedule that messaged the agent instead of
     * crawling or consolidating. A body that names the field still sets it —
     * {@code "metadata": null} and {@code {}} both clear it — and only absence
     * means "keep" — except for an agent check-back, whose markers (its origin
     * taint included) always come from the stored row
     * ({@code FollowUpTools.carryCheckBackMarkers}). {@code tenantId} has no such
     * marker: null (or absent) keeps the stored tenant, because a PUT is not how a
     * schedule changes tenant.
     * <p>
     * {@code stored} is null only when the schedule is genuinely absent, in which
     * case there is nothing to carry over and the store's own update is about to
     * surface the 404. A read that FAILED never reaches here — the caller fails
     * closed on it, because {@link #applyDefaults} has already stamped the body and
     * proceeding blind would write over state this method exists to protect.
     */
    private static void carryOverNonEditableFields(ScheduleConfiguration stored, ScheduleConfiguration schedule) {
        if (stored == null) {
            return;
        }
        schedule.setCreatedAt(stored.getCreatedAt());
        schedule.setCreatedBy(stored.getCreatedBy());
        schedule.setCreatorTeams(stored.getCreatorTeams());
        schedule.setCreatorAdmin(stored.isCreatorAdmin());
        schedule.setDisabledReason(stored.getDisabledReason());
        schedule.setLastFired(stored.getLastFired());
        schedule.setClaimedBy(stored.getClaimedBy());
        schedule.setClaimedAt(stored.getClaimedAt());
        schedule.setFireId(stored.getFireId());
        schedule.setNextRetryAt(stored.getNextRetryAt());
        schedule.setPersistentConversationId(stored.getPersistentConversationId());
        schedule.setEnabled(stored.isEnabled());

        if (!schedule.hasMetadata()) {
            schedule.setMetadata(stored.getMetadata());
        }
        FollowUpTools.carryCheckBackMarkers(stored, schedule);
        if (schedule.getTenantId() == null) {
            schedule.setTenantId(stored.getTenantId());
        }
        if (!schedule.hasAllowSelfScheduling()) {
            schedule.setAllowSelfScheduling(stored.isAllowSelfScheduling());
        }
    }

    /**
     * The authenticated caller's principal name, or {@value #SCHEDULER_USER_ID}
     * when there is none (authorization disabled, or a system-initiated call).
     * Never throws — an audit stamp must not be able to fail a create.
     */
    private String callerPrincipal() {
        try {
            var principal = identity != null ? identity.getPrincipal() : null;
            String name = principal != null ? principal.getName() : null;
            return name != null && !name.isBlank() ? name : SCHEDULER_USER_ID;
        } catch (RuntimeException e) {
            return SCHEDULER_USER_ID;
        }
    }

    /**
     * Update rules for schedules another resource owns, judged on the stored row.
     * <ul>
     * <li><b>RAG ingestion</b> — refused for everyone. The row is minted from a
     * knowledge base's ingestion source ({@code RagSourceIngestionService}), whose
     * {@code cron} is the source of truth, and a fire crawls, re-embeds and can
     * tombstone that knowledge base — which the ingestion endpoints gate on EDIT of
     * it. Once a metadata-less PUT stopped stripping the marker, an edit here let
     * anyone with USE on some agent and VIEW on the knowledge base re-cron it to
     * fire every minute. Change the cadence on the knowledge base instead.</li>
     * <li><b>Team cadence</b> — requires EDIT on the group, the same gate
     * {@code RestGroupWorkspace.addCadence} applies. There is no cadence update
     * endpoint, so this PUT is the only way to change a cadence's cron, and it must
     * not be open to someone who could not have created the cadence.</li>
     * </ul>
     *
     * @return a response to short-circuit with, or null when the update may
     *         proceed; a missing EDIT grant surfaces as the guard's
     *         {@link ForbiddenException}
     */
    private Response guardManagedSchedule(ScheduleConfiguration stored) {
        Map<String, Object> md = stored != null ? stored.getMetadata() : null;
        if (EmailPollSchedules.isEmailPollSchedule(md)) {
            return Response.status(Response.Status.CONFLICT)
                    .entity("This schedule is managed by email channel integration '" + EmailPollSchedules.integrationId(md)
                            + "'. Change pollSeconds on the integration instead; it re-creates this schedule when saved.")
                    .build();
        }
        if (WatchPollSchedules.isWatchPollSchedule(md)) {
            return Response.status(Response.Status.CONFLICT)
                    .entity("This schedule is managed by watch channel integration '" + WatchPollSchedules.integrationId(md)
                            + "'. Change watch.pollSeconds or watch.cron on the integration instead; saving it updates this schedule.")
                    .build();
        }
        // A continuation schedule is the engine's own next turn of a conversation:
        // changing its input or timing, or clearing its marker with an empty metadata
        // object, would let an editor steer or orphan another user's job. Judged on the
        // STORED row, since the request body can omit or blank the marker.
        if (ConversationContinuations.isContinuationSchedule(md)) {
            LOGGER.warnf("Refused update of continuation schedule %s — it is managed by the conversation engine",
                    sanitize(stored.getId()));
            return Response.status(Response.Status.CONFLICT)
                    .entity("This schedule is the next turn of a self-continuing conversation and cannot be updated. "
                            + "End or cancel the conversation to stop it.")
                    .build();
        }
        if (RagIngestionSchedules.isIngestionSchedule(md)) {
            LOGGER.warnf("Refused update of ingestion schedule %s — it is managed by knowledge base %s",
                    sanitize(stored.getId()), sanitize(RagIngestionSchedules.ragConfigId(md)));
            return Response.status(Response.Status.CONFLICT)
                    .entity("This schedule is managed by knowledge base '" + RagIngestionSchedules.ragConfigId(md)
                            + "'. Change the ingestion source's cron on the knowledge base instead; "
                            + "it re-creates this schedule when saved.")
                    .build();
        }
        if (TeamCadenceService.isTeamCadenceSchedule(md)) {
            Object groupId = md.get(TeamCadenceService.METADATA_GROUP_ID_KEY);
            if (groupId == null || groupId.toString().isBlank()) {
                return Response.status(Response.Status.BAD_REQUEST)
                        .entity("This team cadence schedule names no group and cannot be updated.").build();
            }
            resourceAccessGuard.requireAccess(groupId.toString(), AccessLevel.EDIT, "group");
        }
        // Same gate as RestGroupLessons.schedule: changing when a team's lessons are
        // consolidated is an edit of that team.
        if (LessonConsolidationService.isLessonConsolidationSchedule(md)) {
            Object groupId = md.get(LessonConsolidationService.METADATA_GROUP_ID_KEY);
            if (groupId == null || groupId.toString().isBlank()) {
                return Response.status(Response.Status.BAD_REQUEST)
                        .entity("This lesson consolidation schedule names no group and cannot be updated.").build();
            }
            resourceAccessGuard.requireAccess(groupId.toString(), AccessLevel.EDIT, "group");
        }
        return null;
    }

    /**
     * The 400 for a schedule that failed validation, carrying the reason.
     * <p>
     * It used to say only "Invalid schedule configuration" and log the actual
     * reason server-side, so a caller who sent a six-field cron could not learn
     * that cron expressions here have exactly five. Every validation message is
     * written for the caller (field names and the expected form, never stored
     * data), so it is returned as is — the same JSON shape on create and update.
     */
    static Response invalidSchedule(IllegalArgumentException e) {
        String reason = e.getMessage() != null && !e.getMessage().isBlank() ? e.getMessage() : "Invalid schedule configuration";
        return Response.status(Response.Status.BAD_REQUEST)
                .type(MediaType.APPLICATION_JSON)
                .entity(Map.of("error", "invalid_schedule", "message", reason))
                .build();
    }

    /** True if the schedule carries the HITL approval-timeout metadata marker. */
    private static boolean isHitlSchedule(ScheduleConfiguration schedule) {
        Map<String, Object> md = schedule != null ? schedule.getMetadata() : null;
        return md != null && HITL_TYPE_TIMEOUT.equals(md.get(HITL_TYPE_KEY));
    }

    /**
     * Refuses a schedule body that claims to be a RAG ingestion schedule.
     *
     * <p>
     * These are minted only by {@code RagSourceIngestionService.syncSchedules} when
     * a knowledge base is saved, and a fire of one crawls, re-embeds and can
     * tombstone that knowledge base — which the ingestion REST endpoints gate on
     * EDIT of the knowledge base itself. Accepting the metadata from a client made
     * that gate optional: anyone who could create a schedule could name any
     * knowledge base in it, fire it, and have the server rewrite a knowledge base
     * they have no access to. The ids needed are readable by anyone with VIEW.
     */
    private Response rejectIngestionBody(ScheduleConfiguration schedule, String operation) {
        if (schedule != null && EmailPollSchedules.declaresEmailPoll(schedule.getMetadata())) {
            // A poll fire reads a mailbox with its integration's credentials and starts
            // turns; a forged body naming someone's integration would do that on demand.
            LOGGER.warnf("Refused %s of a schedule whose body declares %s — email poll schedules are minted internally only",
                    sanitize(operation), EmailPollSchedules.METADATA_TYPE_KEY);
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity("Schedules marked as email polls (metadata " + EmailPollSchedules.METADATA_TYPE_KEY + ") cannot be created or "
                            + "updated via this API. They are managed automatically when an email channel integration is saved.")
                    .build();
        }
        if (schedule != null && WatchPollSchedules.declaresWatchPoll(schedule.getMetadata())) {
            // A poll fire reads a watch and starts turns; a forged body naming
            // someone's integration would do that on demand.
            LOGGER.warnf("Refused %s of a schedule whose body declares %s — watch poll schedules are minted internally only",
                    sanitize(operation), WatchPollSchedules.METADATA_TYPE_KEY);
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity("Schedules marked as watch polls (metadata " + WatchPollSchedules.METADATA_TYPE_KEY + ") cannot be created or "
                            + "updated via this API. They are managed automatically when a watch channel integration is saved.")
                    .build();
        }
        if (schedule != null && RagIngestionSchedules.isIngestionSchedule(schedule.getMetadata())) {
            LOGGER.warnf("Refused %s of a schedule whose body declares %s — ingestion schedules are minted "
                    + "internally only", operation, RagIngestionSchedules.METADATA_TYPE_KEY);
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity("Schedules marked as RAG ingestion (metadata "
                            + RagIngestionSchedules.METADATA_TYPE_KEY + "=true) cannot be created or updated via "
                            + "this API. They are managed automatically when a knowledge base is saved. "
                            + "Run a source via POST /ragstore/rags/{id}/sources/{sourceId}/run.")
                    .build();
        }
        return null;
    }

    /**
     * Refuses a schedule body that claims an alert role ({@code alertType}) or the
     * reserved name {@code alerts-maintenance}. That schedule is created by the
     * server itself: a second one made by hand would only run the same job twice,
     * and a same-named row without the marker would pass for the real one by name.
     */
    private Response rejectAlertBody(ScheduleConfiguration schedule, String operation) {
        if (schedule == null) {
            return null;
        }
        String name;
        String key;
        if (HealthSchedules.claims(schedule)) {
            name = HealthSchedules.SCHEDULE_NAME;
            key = HealthSchedules.METADATA_TYPE_KEY;
        } else if (HitlAutonomySchedules.claims(schedule)) {
            name = HitlAutonomySchedules.SCHEDULE_NAME;
            key = HitlAutonomySchedules.METADATA_TYPE_KEY;
        } else if (DocumentJobSchedules.claims(schedule)) {
            name = DocumentJobSchedules.SCHEDULE_NAME;
            key = DocumentJobSchedules.METADATA_TYPE_KEY;
        } else if (AuditCheckpointSchedules.claims(schedule)) {
            name = AuditCheckpointSchedules.SCHEDULE_NAME;
            key = AuditCheckpointSchedules.METADATA_TYPE_KEY;
        } else if (DocumentLibrarySchedules.claims(schedule)) {
            name = DocumentLibrarySchedules.SCHEDULE_NAME;
            key = DocumentLibrarySchedules.METADATA_TYPE_KEY;
        } else if (AlertSchedules.claimsAlertType(schedule.getMetadata()) || AlertSchedules.isReservedName(schedule.getName())) {
            name = AlertSchedules.SCHEDULE_NAME;
            key = AlertSchedules.METADATA_TYPE_KEY;
        } else {
            return null;
        }
        LOGGER.warnf("Refused %s of a schedule claiming the reserved name %s or metadata %s — the server mints that schedule itself",
                operation, name, key);
        return Response.status(Response.Status.BAD_REQUEST)
                .entity("Schedules named " + name + " or carrying the metadata key " + key + " cannot be created or updated via this API. "
                        + "The server manages the " + name + " schedule itself (" + purposeOf(name) + ").")
                .build();
    }

    /** What a system schedule does, for the refusals that name it. */
    private static String purposeOf(String systemScheduleName) {
        if (HealthSchedules.SCHEDULE_NAME.equals(systemScheduleName)) {
            return "it rolls up the Agent Health daily rows";
        }
        if (HitlAutonomySchedules.SCHEDULE_NAME.equals(systemScheduleName)) {
            return "it runs the HITL earned-autonomy maintenance";
        }
        if (DocumentJobSchedules.SCHEDULE_NAME.equals(systemScheduleName)) {
            return "it runs the background document job sweeper";
        }
        if (AuditCheckpointSchedules.SCHEDULE_NAME.equals(systemScheduleName)) {
            return "it writes the audit ledger's checkpoints; to stop them, set eddi.audit.checkpoints.enabled=false";
        }
        if (DocumentLibrarySchedules.SCHEDULE_NAME.equals(systemScheduleName)) {
            return "it deletes expired and soft-removed personal library documents";
        }
        return "it runs alert retries, digests and retention";
    }

    /**
     * Continuation schedules are minted only by {@code ConversationContinuations}
     * after a committed turn, carrying that conversation and its owner. A fire of
     * one runs a turn in the named conversation, so accepting the marker from a
     * client would let anyone who may create a schedule inject a turn into another
     * user's conversation. Refused for everyone, as the HITL timeout and ingestion
     * markers are; ZIP import goes through this same method.
     */
    private Response rejectContinuationBody(ScheduleConfiguration schedule, String operation) {
        if (schedule != null && ConversationContinuations.isContinuationSchedule(schedule.getMetadata())) {
            LOGGER.warnf("Refused %s of a schedule whose body declares %s — continuation schedules are minted "
                    + "internally only", operation, ConversationContinuations.METADATA_TYPE_KEY);
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity("Schedules marked as conversation continuations (metadata "
                            + ConversationContinuations.METADATA_TYPE_KEY + "=" + ConversationContinuations.METADATA_TYPE_VALUE
                            + ") cannot be created or updated via this API. The engine arms them after a turn that "
                            + "emits CONTINUE_CONVERSATION.")
                    .build();
        }
        return null;
    }

    /**
     * Refuses changing a system schedule — the {@code alerts-maintenance} schedule,
     * or any schedule carrying the {@code alertType} metadata — for everyone,
     * administrators included: 409 {@code SYSTEM_SCHEDULE}. Judged on the STORED
     * row. The server recreates the schedule on startup and on every alert-rule
     * save as a backstop, but deleting or disabling it would silently stop alert
     * retries and digests until then. Firing it manually stays allowed (it only
     * runs the maintenance pass), and so does recovery — retry, enable and dismiss
     * (see {@code requireMutableSchedule}) — so an exhausted schedule can be
     * re-armed over REST.
     */
    private static Response rejectSystemSchedule(ScheduleConfiguration stored, String operation) {
        if (stored == null || !isSystemSchedule(stored)) {
            return null;
        }
        LOGGER.warnf("Refused %s of the system schedule %s", operation, sanitize(stored.getName()));
        return Response.status(Response.Status.CONFLICT).type(MediaType.APPLICATION_JSON_TYPE)
                .entity(ErrorResponses.body(SYSTEM_SCHEDULE,
                        "The " + stored.getName() + " schedule is managed by the server and cannot be changed or deleted (" + operation
                                + "): " + purposeOf(systemNameOf(stored)) + "."))
                .build();
    }

    /** What a stored system schedule is for, as the refusal tells the caller. */
    static String systemSchedulePurpose(ScheduleConfiguration stored) {
        return purposeOf(systemNameOf(stored));
    }

    /** Which system schedule a stored row is, by its marker. */
    private static String systemNameOf(ScheduleConfiguration stored) {
        if (HealthSchedules.isSystem(stored)) {
            return HealthSchedules.SCHEDULE_NAME;
        }
        if (HitlAutonomySchedules.isSystem(stored)) {
            return HitlAutonomySchedules.SCHEDULE_NAME;
        }
        if (DocumentJobSchedules.isSystem(stored)) {
            return DocumentJobSchedules.SCHEDULE_NAME;
        }
        if (AuditCheckpointSchedules.isSystem(stored)) {
            return AuditCheckpointSchedules.SCHEDULE_NAME;
        }
        if (DocumentLibrarySchedules.isSystem(stored)) {
            return DocumentLibrarySchedules.SCHEDULE_NAME;
        }
        return AlertSchedules.SCHEDULE_NAME;
    }

    /** Error code of a refused change to a system-managed schedule. */
    public static final String SYSTEM_SCHEDULE = "SYSTEM_SCHEDULE";

    /** Whether the schedule is managed by the server itself. */
    public static boolean isSystemSchedule(ScheduleConfiguration schedule) {
        return schedule != null && (AlertSchedules.claimsAlertType(schedule.getMetadata())
                || AlertSchedules.SCHEDULE_NAME.equals(schedule.getName()) && schedule.getAgentId() == null
                || HitlAutonomySchedules.isSystem(schedule) || HealthSchedules.isSystem(schedule)
                || DocumentJobSchedules.isSystem(schedule) || AuditCheckpointSchedules.isSystem(schedule)
                || DocumentLibrarySchedules.isSystem(schedule));
    }

    /**
     * G3: refuses a create/update whose request BODY declares the schedule as a
     * HITL approval timeout. These schedules are only ever minted internally (they
     * bypass REST), so no REST caller — admin or editor — has a legitimate reason
     * to forge one; letting them would hand an attacker a way to force-resume/abort
     * another user's pending approval with a system actor and no authorization
     * check.
     *
     * @return a 400 {@link Response} to short-circuit the caller when the body is a
     *         HITL timeout schedule; {@code null} when the operation may proceed
     */
    private Response rejectHitlTimeoutBody(ScheduleConfiguration schedule, String operation) {
        if (isHitlSchedule(schedule) || (schedule != null && HitlSchedules.isReservedTimeoutName(schedule.getName()))) {
            LOGGER.warnf("Refused %s of a schedule whose body declares hitlType=%s or a reserved hitl-timeout-* name — "
                    + "HITL timeout schedules are minted internally only", operation, HITL_TYPE_TIMEOUT);
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity("Schedules marked as human-in-the-loop approval timeouts (metadata hitlType="
                            + HITL_TYPE_TIMEOUT + ", or a name starting with hitl-timeout-) cannot be created or updated via this API. "
                            + "They are managed automatically by the HITL framework. "
                            + "Resolve a pending approval via POST /agents/{conversationId}/resume or .../cancel.")
                    .build();
        }
        return null;
    }

    /**
     * A schedule's {@code userId} is the identity every fire ACTS AS: it becomes
     * the owner of the conversation the fire starts, and for a
     * {@code dreamType=dream_consolidation} schedule it is the user whose
     * persistent memories {@code DreamService} prunes, rewrites and permanently
     * deletes. The direct memory API ({@code IRestUserMemoryStore}) refuses a
     * non-admin access to another user's memories on every method, so this surface
     * must not become a back door around it: a non-admin may only create, re-point
     * or manually fire a schedule that runs as themselves, or as the unowned
     * {@value #SCHEDULER_USER_ID} placeholder (which Dream consolidation explicitly
     * rejects).
     * <p>
     * Deliberately refuses instead of silently rewriting {@code userId} to the
     * caller: a rewrite would hand back a schedule that does something other than
     * what was asked for, and would hide the attempt. Blank/absent and placeholder
     * identities are left alone, so existing stored schedules and system schedules
     * keep working unchanged. All checks are no-ops when
     * {@code authorization.enabled=false}.
     *
     * @param userId
     *            the identity the schedule would run as (may be {@code null})
     * @param operation
     *            the operation name, for the log line and error message
     * @return a 403 {@link Response} to short-circuit the caller, or {@code null}
     *         when the operation may proceed
     */
    private Response requireOwnUserId(String userId, String operation) {
        if (userId == null || userId.isBlank() || SCHEDULER_USER_ID.equals(userId)) {
            return null; // no end-user identity to act as
        }
        if (ownershipValidator.isAdmin(identity) || ownershipValidator.isOwner(identity, userId)) {
            return null;
        }
        LOGGER.warnf("Refused %s of a schedule running as another user by a non-admin caller", sanitize(operation));
        LOGGER.debugf("Schedule ownership detail: operation='%s', userId='%s'", sanitize(operation), sanitize(userId));
        return Response.status(Response.Status.FORBIDDEN)
                .entity("A schedule may only run as yourself: set userId to your own identity, or leave it "
                        + "unset to run as the system scheduler. Only an administrator may " + operation
                        + " a schedule that runs as another user.")
                .build();
    }

    /**
     * Refuses a schedule body that claims to be a team cadence it is not already.
     * <p>
     * Cadence schedules are minted only by {@code RestGroupWorkspace.addCadence},
     * which checks EDIT on the group. A fire of one pulls that group's backlog into
     * a task-force discussion run as the cadence's creator, so a forged body naming
     * another team's group and cadence id let any editor run a group they cannot
     * touch, at its owner's cost. A PUT to an existing cadence may echo its own
     * markers back (a read-modify-write of the cron); {@link #guardManagedSchedule}
     * has already required EDIT on its group.
     *
     * @param stored
     *            the stored row for an update, {@code null} for a create
     */
    private Response rejectTeamCadenceBody(ScheduleConfiguration schedule, ScheduleConfiguration stored, String operation) {
        Map<String, Object> body = schedule != null ? schedule.getMetadata() : null;
        if (body == null || !body.containsKey(TeamCadenceService.METADATA_TYPE_KEY)) {
            return null;
        }
        Map<String, Object> current = stored != null ? stored.getMetadata() : null;
        if (TeamCadenceService.isTeamCadenceSchedule(current)
                && TeamCadenceService.isTeamCadenceSchedule(body)
                && String.valueOf(current.get(TeamCadenceService.METADATA_GROUP_ID_KEY))
                        .equals(String.valueOf(body.get(TeamCadenceService.METADATA_GROUP_ID_KEY)))
                && String.valueOf(current.get(TeamCadenceService.METADATA_CADENCE_ID_KEY))
                        .equals(String.valueOf(body.get(TeamCadenceService.METADATA_CADENCE_ID_KEY)))) {
            return null;
        }
        LOGGER.warnf("Refused %s of a schedule whose body declares %s — team cadence schedules are minted internally "
                + "only", sanitize(operation), TeamCadenceService.METADATA_TYPE_KEY);
        return Response.status(Response.Status.BAD_REQUEST)
                .entity("Schedules marked as team cadences (metadata " + TeamCadenceService.METADATA_TYPE_KEY
                        + ") cannot be created via this API, and a schedule cannot be turned into one. Manage cadences "
                        + "via POST /groups/{groupId}/workspace/cadences.")
                .build();
    }

    /**
     * Refuses a schedule body that claims to be a lesson consolidation it is not
     * already.
     * <p>
     * These schedules are minted only by {@code RestGroupLessons.schedule}, which
     * checks EDIT on the group. A fire runs a model-backed consolidation of the
     * named group's lessons under server identity, reading nothing from the
     * schedule but {@code groupId}; accepting the marker from a client let anyone
     * who may create a schedule consolidate (and retire lessons of) a team they
     * cannot edit, at its cost. A PUT to an existing consolidation schedule may
     * echo its own markers back; {@link #guardManagedSchedule} has already required
     * EDIT on its group. ZIP import goes through this same method.
     *
     * @param stored
     *            the stored row for an update, {@code null} for a create
     */
    private Response rejectLessonConsolidationBody(ScheduleConfiguration schedule, ScheduleConfiguration stored, String operation) {
        Map<String, Object> body = schedule != null ? schedule.getMetadata() : null;
        if (body == null || !body.containsKey(LessonConsolidationService.METADATA_TYPE_KEY)) {
            return null;
        }
        Map<String, Object> current = stored != null ? stored.getMetadata() : null;
        // The name must stay too: status, replacement and removal find a group's
        // schedule by "lesson-consolidation-<groupId>", so renaming G's schedule to
        // H's name would hand H's endpoints a row that consolidates G.
        if (LessonConsolidationService.isLessonConsolidationSchedule(current)
                && LessonConsolidationService.isLessonConsolidationSchedule(body)
                && String.valueOf(current.get(LessonConsolidationService.METADATA_GROUP_ID_KEY))
                        .equals(String.valueOf(body.get(LessonConsolidationService.METADATA_GROUP_ID_KEY)))
                && Objects.equals(stored.getName(), schedule.getName())) {
            return null;
        }
        LOGGER.warnf("Refused %s of a schedule whose body declares %s — lesson consolidation schedules are minted "
                + "internally only", sanitize(operation), LessonConsolidationService.METADATA_TYPE_KEY);
        return Response.status(Response.Status.BAD_REQUEST)
                .entity("Schedules marked as lesson consolidations (metadata " + LessonConsolidationService.METADATA_TYPE_KEY
                        + ") cannot be created via this API, and a schedule cannot be turned into one. Manage them via "
                        + "PUT /groupstore/groups/{groupId}/lessons/consolidation/schedule.")
                .build();
    }

    /**
     * The owner scope of a non-admin listing (admins get
     * {@link ScheduleOwnerScope#ALL}): {@link ScheduleOwnerScope#visibleTo} the
     * caller, refined for workspaces. With them off every caller may view every
     * group, so every team cadence is listed. With them enforced a shared schedule
     * belongs to the team of what it drives, which a schedule query cannot judge:
     * the caller sees the shared schedules they created, plus — when listing by an
     * agent they may EDIT — every shared schedule of that agent. Other shared rows
     * and other members' cadences are still reachable by id ({@link #mayRead}).
     */
    private ScheduleOwnerScope listingOwnerScope(String agentId) {
        ScheduleOwnerScope scope = ScheduleOwnerScope.visibleTo(callerIdForOwnerScope());
        if (resourceAccessGuard.seesEverything()) {
            return scope.withTeamCadences();
        }
        boolean editsAgent = agentId != null && !agentId.isBlank() && resourceAccessGuard.hasAccess(agentId, AccessLevel.EDIT);
        return editsAgent ? scope : scope.sharedOnlyIfCreatedByCaller();
    }

    /**
     * Whether the caller may see an existing schedule: {@link #mayAccess} at
     * {@link AccessLevel#VIEW}, and never a HITL timeout unless an admin — the
     * listing's rule.
     */
    private boolean mayRead(ScheduleConfiguration schedule) {
        if (isHitlSchedule(schedule) && !ownershipValidator.isAdmin(identity)) {
            return false;
        }
        return mayAccess(schedule, AccessLevel.VIEW);
    }

    /**
     * The schedule access rule.
     * <ul>
     * <li>An administrator may do everything (every caller, with authorization
     * disabled).</li>
     * <li>A schedule that runs as a real user belongs to that user, workspaces on
     * or off, because it acts as them. The one exception is a team cadence: it runs
     * as its creator but belongs to its group, so whoever holds {@code level} on
     * the group reaches it too — VIEW to see it, EDIT to toggle or delete it.
     * (Firing and re-pointing still go through {@link #requireOwnUserId}, because
     * those act as the creator.)</li>
     * <li>A shared schedule (see {@link ScheduleOwnerScope#isShared}) is open to
     * everyone while workspaces are off. With them enforced, to its creator and to
     * whoever holds {@code level} on the resource it drives
     * ({@link #governingResourceId}); one created before {@code createdBy} was
     * stamped is therefore reached through its agent.</li>
     * </ul>
     */
    private boolean mayAccess(ScheduleConfiguration schedule, AccessLevel level) {
        if (schedule == null || ownershipValidator.isAdmin(identity)) {
            return true;
        }
        String owner = schedule.getUserId();
        if (!ScheduleOwnerScope.isShared(owner)) {
            if (ownershipValidator.isOwner(identity, owner)) {
                return true;
            }
            return TeamCadenceService.isTeamCadenceSchedule(schedule.getMetadata())
                    && resourceAccessGuard.hasAccess(governingResourceId(schedule), level);
        }
        if (resourceAccessGuard.seesEverything()) {
            return true;
        }
        String createdBy = schedule.getCreatedBy();
        if (!ScheduleOwnerScope.isShared(createdBy) && ownershipValidator.isOwner(identity, createdBy)) {
            return true;
        }
        return resourceAccessGuard.hasAccess(governingResourceId(schedule), level);
    }

    /**
     * The resource whose access governs a schedule beyond its owner: the knowledge
     * base of an ingestion schedule, the group of a team cadence, otherwise the
     * agent.
     */
    private static String governingResourceId(ScheduleConfiguration schedule) {
        Map<String, Object> metadata = schedule.getMetadata();
        if (RagIngestionSchedules.isIngestionSchedule(metadata)) {
            return RagIngestionSchedules.ragConfigId(metadata);
        }
        if (EmailPollSchedules.isEmailPollSchedule(metadata)) {
            return EmailPollSchedules.integrationId(metadata);
        }
        if (WatchPollSchedules.isWatchPollSchedule(metadata)) {
            return WatchPollSchedules.integrationId(metadata);
        }
        if (TeamCadenceService.isTeamCadenceSchedule(metadata)) {
            Object groupId = metadata.get(TeamCadenceService.METADATA_GROUP_ID_KEY);
            return groupId != null ? groupId.toString() : null;
        }
        return schedule.getAgentId();
    }

    /**
     * {@link #mayRead} for a schedule addressed by id; a missing or unreadable
     * schedule is not visible to a non-admin.
     */
    private boolean mayReadById(String scheduleId) {
        if (scheduleId == null) {
            return false;
        }
        try {
            return mayRead(scheduleStore.readSchedule(scheduleId));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * A 403 when {@link #mayAccess} at EDIT refuses the stored schedule, else
     * {@code null}. A schedule that runs as another user is refused with
     * {@link #requireOwnUserId}'s answer.
     */
    private Response requireMayManage(ScheduleConfiguration stored, String operation) {
        if (mayAccess(stored, AccessLevel.EDIT)) {
            return null;
        }
        Response ownerGuard = requireOwnUserId(stored.getUserId(), operation);
        if (ownerGuard != null) {
            return ownerGuard;
        }
        LOGGER.warnf("Refused %s of schedule %s: the caller neither created it nor may edit what it drives",
                sanitize(operation), sanitize(stored.getId()));
        return Response.status(Response.Status.FORBIDDEN)
                .entity("You may not " + operation + " this schedule: it belongs to a resource you may not edit.")
                .build();
    }

    /**
     * The single identity form {@link OwnershipValidator#isOwner} compares a
     * schedule owner against, for a non-admin listing's {@link ScheduleOwnerScope}:
     * the principal name, or {@code null} for an anonymous or nameless caller (who
     * owns nothing, so only shared schedules are listed). Only meaningful with
     * authorization enabled, where isOwner is not short-circuited.
     */
    private String callerIdForOwnerScope() {
        if (identity == null || identity.isAnonymous()) {
            return null;
        }
        return OwnershipValidator.principalName(identity);
    }

    /**
     * Combined HITL + ownership guard for a state-changing operation on an existing
     * schedule, reading the stored row once. Returns a short-circuit
     * {@link Response} when the operation is blocked (HITL-admin-only, or a
     * non-owner), or {@code null} when it may proceed — including when the schedule
     * is genuinely absent, so the downstream operation surfaces its own
     * 404/idempotent result. Fails CLOSED on a store read error, exactly as
     * {@link #requireAdminForHitl(String, String)} does.
     */
    private Response requireMutableSchedule(String scheduleId, String operation) {
        ScheduleConfiguration stored;
        try {
            stored = scheduleStore.readSchedule(scheduleId);
        } catch (IResourceStore.ResourceNotFoundException e) {
            return null; // absent — let the downstream operation decide
        } catch (Exception e) {
            LOGGER.error("Failed to read schedule " + sanitize(scheduleId) + " while authorizing " + sanitize(operation), e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                    .entity("Unable to verify schedule authorization; refusing to " + operation + " schedule.")
                    .build();
        }
        if (stored == null) {
            return null; // absent — let the downstream operation surface its own 404/no-op
        }
        // Recovery (retry, enable, dismiss) stays open for the system schedule: after
        // its retries are exhausted nothing else re-arms it. Only removing or stopping
        // it is refused.
        if ("delete".equals(operation) || "disable".equals(operation)) {
            Response systemGuard = rejectSystemSchedule(stored, operation);
            if (systemGuard != null) {
                return systemGuard;
            }
        }
        boolean checkpoint = AuditCheckpointSchedules.isCheckpoint(stored.getMetadata());
        boolean libraryReaper = DocumentLibrarySchedules.isReaper(stored.getMetadata());
        if ((checkpoint || libraryReaper) && !resourceAccessGuard.isAdmin()) {
            // Recovery stays open, but to eddi-admin (the audit checkpoint and the library
            // retention reaper alike): enabling an enabled schedule moves
            // its next fire to a full interval from now, so an editor could keep pushing
            // the deployment-wide checkpoint back. With workspace restrictions off the
            // owner and manage checks below pass for an unowned system row.
            return Response.status(Response.Status.FORBIDDEN)
                    .entity("Changing the " + (checkpoint ? "audit checkpoint" : "document library reaper") + " schedule (" + operation
                            + ") requires eddi-admin.")
                    .build();
        }
        Response hitlGuard = requireAdminForHitl(stored, operation);
        if (hitlGuard != null) {
            return hitlGuard;
        }
        return requireMayManage(stored, operation);
    }

    /**
     * For mutating operations on a HITL timeout schedule, require the eddi-admin
     * role. Reads the STORED schedule so a request body cannot hide the marker. The
     * guard fails CLOSED: only a genuine not-found falls through (so the downstream
     * op surfaces its own 404); any other read/verification failure returns 500 and
     * STOPS the operation, so a transient store error can never let a non-admin
     * mutate a schedule that might be a HITL safety timeout.
     *
     * @return a 403/500 {@link Response} to short-circuit the caller when the
     *         target is (or cannot be proven not to be) a HITL schedule;
     *         {@code null} only when the schedule is confirmed non-HITL or
     *         genuinely absent
     */
    private Response requireAdminForHitl(String scheduleId, String operation) {
        ScheduleConfiguration stored;
        try {
            stored = scheduleStore.readSchedule(scheduleId);
        } catch (IResourceStore.ResourceNotFoundException e) {
            return null; // no schedule to protect — let the downstream op surface its 404
        } catch (Exception e) {
            // Fail closed: we could not prove this is NOT a HITL safety timeout, so we
            // must not let the mutation proceed unauthenticated.
            LOGGER.error("Failed to verify HITL guard for schedule " + sanitize(scheduleId) + " (" + sanitize(operation) + ")", e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                    .entity("Unable to verify schedule authorization; refusing to " + operation + " schedule.")
                    .build();
        }
        return requireAdminForHitl(stored, operation);
    }

    /**
     * The check itself, on a schedule the caller has already read — see
     * {@link #requireAdminForHitl(String, String)}. {@code stored} is null only for
     * a schedule that is genuinely absent, which is left to the downstream
     * operation's own 404.
     */
    private Response requireAdminForHitl(ScheduleConfiguration stored, String operation) {
        if (isHitlSchedule(stored) && !ownershipValidator.isAdmin(identity)) {
            LOGGER.warnf("Refused %s of HITL timeout schedule %s (name=%s) by non-admin",
                    sanitize(operation), sanitize(stored.getId()), sanitize(stored.getName()));
            return Response.status(Response.Status.FORBIDDEN)
                    .entity("This schedule is a human-in-the-loop approval timeout; only an administrator may " + operation
                            + " it. The pending approval is resolved via POST /agents/{conversationId}/resume or .../cancel.")
                    .build();
        }
        return null;
    }

    @Override
    public Response resetPersistentConversation(String scheduleId) {
        try {
            Response guard = requireMutableSchedule(scheduleId, "reset the conversation of");
            if (guard != null) {
                return guard;
            }
            ScheduleConfiguration stored = scheduleStore.readSchedule(scheduleId);
            if (stored.getPersistentConversationId() == null || stored.getPersistentConversationId().isBlank()) {
                return Response.ok().build();
            }
            // A check-back booked into a conversation continues the user's own chat: it
            // has no conversation of its own to reset, and detaching it would send the
            // check-back into a fresh conversation the user never sees. The one exception
            // is the recovery the reset exists for, below: a failed run — retrying
            // (FAILED) or out of retries (DEAD_LETTERED) — whose turn cannot reach that
            // chat any more.
            boolean usersConversation = FollowUpTools.continuesBookersConversation(stored);
            // Not while an occurrence may still land in the old conversation: a fire in
            // flight, or a pending retry whose turn is running there or already stored
            // there. Its retry would go to a new conversation, where the occurrence's
            // key cannot find that turn, and run the input a second time. A retry whose
            // turn never reached the conversation (the conversation outgrew the document
            // limit, say) may be reset: that is what the reset is for.
            ScheduleConfiguration.FireStatus status = stored.getFireStatus();
            if (status == ScheduleConfiguration.FireStatus.CLAIMED
                    || (status == ScheduleConfiguration.FireStatus.FAILED && fireExecutor.occurrenceMayStillLandIn(stored))) {
                return resetRefused();
            }
            if (usersConversation) {
                boolean failedRun = status == ScheduleConfiguration.FireStatus.FAILED
                        || status == ScheduleConfiguration.FireStatus.DEAD_LETTERED;
                if (!failedRun) {
                    return Response.status(Response.Status.CONFLICT)
                            .entity("This schedule is an agent check-back that continues the conversation it was booked in; that "
                                    + "conversation is not the schedule's to reset. It can be detached only after a run failed "
                                    + "(or was dead-lettered) without reaching it; otherwise delete the check-back instead.")
                            .build();
                }
                // A dead-lettered run gets the same check as a retrying one: its requeue
                // would follow the detached pointer, so a turn still running in the chat,
                // or one already stored there, must keep it.
                // Its own refusal: the run is already over, so "reset it once that run has
                // completed or failed for good" sends the operator to wait for a state the
                // row is in. A stored turn never clears; a running one clears only if it stops
                // without storing the run.
                if (status == ScheduleConfiguration.FireStatus.DEAD_LETTERED && fireExecutor.occurrenceMayStillLandIn(stored)) {
                    return Response.status(Response.Status.CONFLICT)
                            .entity("This check-back's last run was dead-lettered, but its turn is running or already stored in "
                                    + "the conversation it was booked in, so it cannot be detached from it. Delete the "
                                    + "check-back instead (or, if its turn is still running, try again once it has stopped).")
                            .build();
                }
            }
            // Detach first: the next fire must not meet the old conversation whatever
            // happens to it. Conditional on what was just read and judged, so a fire that
            // claimed the row or recorded another conversation since is not cut off.
            if (!scheduleStore.clearPersistentConversation(scheduleId, stored.getPersistentConversationId(), status, stored.getFireId())) {
                return resetRefused();
            }
            // A detached check-back leaves the user's chat as it is: only the pointer goes.
            if (!usersConversation) {
                fireExecutor.endPersistentConversation(stored);
            }
            return Response.ok().build();
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw new NotFoundException("Schedule not found: " + scheduleId);
        } catch (ForbiddenException | WebApplicationException e) {
            throw e;
        } catch (Exception e) {
            LOGGER.error("Failed to reset the persistent conversation of schedule " + sanitize(scheduleId), e);
            throw new InternalServerErrorException("Failed to reset the persistent conversation");
        }
    }

    private static Response resetRefused() {
        return Response.status(Response.Status.CONFLICT)
                .entity("This schedule is firing, or a retry of its current run may still land in its conversation. "
                        + "Reset it once that run has completed or failed for good.")
                .build();
    }

    /** The stored schedule, or {@code null} when it is absent or unreadable. */
    private ScheduleConfiguration readOrNull(String scheduleId) {
        try {
            return scheduleStore.readSchedule(scheduleId);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Refuses (429) a new or re-enabled schedule that would exceed the per-creator
     * or the overall cap on enabled schedules, or {@code null} when it fits. A
     * limit {@code <= 0} is off. A count the store could not answer is not a reason
     * to refuse.
     */
    private Response requireWithinScheduleCaps(String createdBy) {
        try {
            // With authorization off every caller is the one placeholder principal, so a
            // per-owner limit would be a second deployment-wide bucket: only the total
            // applies.
            if (maxSchedulesPerOwner > 0 && createdBy != null && !SCHEDULER_USER_ID.equals(createdBy)
                    && scheduleStore.countEnabledSchedulesCreatedBy(createdBy) >= maxSchedulesPerOwner) {
                LOGGER.warnf("Refused a schedule for %s: it already has %d enabled schedules (eddi.schedule.max-per-owner)", sanitize(createdBy),
                        maxSchedulesPerOwner);
                return scheduleLimit("You already have " + maxSchedulesPerOwner
                        + " enabled schedules, the limit per user. Disable or delete one first, or ask an administrator to raise "
                        + "eddi.schedule.max-per-owner.");
            }
            if (maxSchedulesTotal > 0 && scheduleStore.countEnabledSchedulesCreatedBy(null) >= maxSchedulesTotal) {
                LOGGER.warnf("Refused a schedule: the deployment already has %d enabled schedules (eddi.schedule.max-total)", maxSchedulesTotal);
                return scheduleLimit("This deployment already has " + maxSchedulesTotal
                        + " enabled schedules, its limit. Disable or delete one first, or ask an administrator to raise "
                        + "eddi.schedule.max-total.");
            }
        } catch (Exception e) {
            LOGGER.warnf("Could not count the enabled schedules: %s", e.getMessage());
        }
        return null;
    }

    private static Response scheduleLimit(String message) {
        return Response.status(Response.Status.TOO_MANY_REQUESTS).type(MediaType.APPLICATION_JSON)
                .entity(ErrorResponses.body(SCHEDULE_LIMIT, message)).build();
    }

    /** Error code of a create or enable refused by a schedule cap. */
    public static final String SCHEDULE_LIMIT = "SCHEDULE_LIMIT";

    /**
     * What the creator should know about a recurring schedule that cannot stop
     * itself: no {@code maxCostPerFire}, and (for a persistent conversation) no
     * rollover. Advice only — nothing here refuses the schedule.
     */
    List<String> creationWarnings(ScheduleConfiguration schedule) {
        boolean recurring = schedule.getOneTimeAt() == null || schedule.getOneTimeAt().isBlank();
        if (!recurring) {
            return null;
        }
        List<String> warnings = new ArrayList<>();
        if (schedule.getMaxCostPerFire() <= 0) {
            warnings.add("No maxCostPerFire is set, so every fire may spend without limit. Set maxCostPerFire to cap what one fire may cost.");
        }
        if ("persistent".equals(schedule.getConversationStrategy()) && persistentConversationMaxSteps <= 0) {
            warnings.add("Every fire adds to one persistent conversation that never rolls over; once its document exceeds the store's size "
                    + "limit every fire fails. Ask an administrator to set eddi.schedule.persistent-conversation-max-steps, or use "
                    + "POST /schedulestore/schedules/{id}/reset-conversation to start over.");
        }
        return warnings.isEmpty() ? null : warnings;
    }

    // Fix #3: Atomic enable/disable instead of read-then-write race
    private Response setEnabled(String scheduleId, boolean enabled) {
        try {
            if (!enabled) {
                scheduleStore.setScheduleEnabled(scheduleId, false, null);
                return Response.ok().build();
            }
            // Enabling resolves a failed or dead-lettered run and re-arms from the
            // timing stored when the write lands - an edit made while the run was
            // unresolved kept its due time and stored the new timing. Every attempt is
            // conditional on the timing that was read, as in dismissDeadLetter.
            for (int attempt = 1; attempt <= RESOLVE_ATTEMPTS; attempt++) {
                ScheduleConfiguration schedule = scheduleStore.readSchedule(scheduleId);
                if (!schedule.isEnabled() && schedule.getCreatedBy() != null) {
                    Response capGuard = requireWithinScheduleCaps(schedule.getCreatedBy());
                    if (capGuard != null) {
                        return capGuard;
                    }
                }
                Instant nextFire = computeRearmNextFire(schedule);
                // Enabling re-arms the schedule's fires: a tainted turn's enable taints it
                // (email plan v3 §5.3), as its edit or retry would. The taint travels INTO
                // the conditional write, so an enable that is written is tainted in that
                // same write and a 409 leaves the stored origin as it was.
                if (scheduleStore.enableIfTimingUnchanged(scheduleId, nextFire, ScheduleTiming.of(schedule), TurnOrigin.current())) {
                    return Response.ok().build();
                }
            }
            return timingKeptChanging("enabled");
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw new NotFoundException("Schedule not found: " + scheduleId);
        } catch (Exception e) {
            LOGGER.error("Failed to set enabled=" + enabled + " for schedule " + sanitize(scheduleId), e);
            throw new InternalServerErrorException("Failed to update schedule");
        }
    }

    /**
     * The schedule's time zone, or the configured default when it is absent.
     * <p>
     * "Absent" means null OR blank. The three {@code ZoneId.of} call sites used to
     * disagree about this: one passed the raw value, two null-checked but not blank
     * — and a blank string is non-null, so it reached {@code ZoneId.of("")} and
     * threw {@code DateTimeException}. That surfaced as a 500 on both create and
     * update for a body carrying {@code "timeZone": ""}, even though
     * {@link #applyDefaults} treats blank as "use the default" and
     * {@link #validateSchedule} deliberately skips validating a blank value. One
     * accessor, one definition of absent.
     */
    private ZoneId zoneOf(ScheduleConfiguration schedule) {
        String zone = schedule.getTimeZone();
        return ZoneId.of(zone == null || zone.isBlank() ? defaultTimeZone : zone);
    }

    private void applyDefaults(ScheduleConfiguration schedule) {
        // Infer trigger type from fields — must also handle the case where the
        // default CRON value is set but heartbeatIntervalSeconds indicates HEARTBEAT
        if (schedule.getTriggerType() == null || schedule.getHeartbeatIntervalSeconds() != null) {
            if (schedule.getHeartbeatIntervalSeconds() != null) {
                schedule.setTriggerType(TriggerType.HEARTBEAT);
            } else {
                schedule.setTriggerType(TriggerType.CRON);
            }
        }

        if (schedule.getEnvironment() == null || schedule.getEnvironment().isBlank()) {
            schedule.setEnvironment("production");
        }
        if (schedule.getUserId() == null || schedule.getUserId().isBlank()) {
            schedule.setUserId(SCHEDULER_USER_ID);
        }
        if (schedule.getConversationStrategy() == null || schedule.getConversationStrategy().isBlank()) {
            // Heartbeats default to persistent, cron to new
            schedule.setConversationStrategy(schedule.getTriggerType() == TriggerType.HEARTBEAT ? "persistent" : "new");
        }
        if (schedule.getTimeZone() == null || schedule.getTimeZone().isBlank()) {
            schedule.setTimeZone(defaultTimeZone);
        }
        if (schedule.getFireStatus() == null) {
            schedule.setFireStatus(FireStatus.PENDING);
        }
        // Heartbeat: default message if unset
        if (schedule.getTriggerType() == TriggerType.HEARTBEAT && (schedule.getMessage() == null || schedule.getMessage().isBlank())) {
            schedule.setMessage("heartbeat");
        }
    }

    private void computeInitialNextFire(ScheduleConfiguration schedule) {
        Instant nextFire = computeRearmNextFire(schedule);
        if (nextFire != null) {
            schedule.setNextFire(nextFire);
        }
    }

    /**
     * The next fire of a <em>recurring</em> schedule, or {@code null} when it has
     * no recurrence.
     * <p>
     * {@code oneTimeAt} is deliberately absent: this feeds {@code markCompleted},
     * where {@code null} is the signal that a one-shot is finished and must be
     * disabled. Answering with a one-shot's (now past) instant here would re-arm
     * the schedule to fire again immediately. Arming a one-shot is
     * {@link #computeRearmNextFire}'s job.
     */
    private Instant computeNextFireForSchedule(ScheduleConfiguration schedule) {
        if (schedule.getTriggerType() == TriggerType.HEARTBEAT && schedule.getHeartbeatIntervalSeconds() != null) {
            return Instant.now().plusSeconds(schedule.getHeartbeatIntervalSeconds());
        }
        if (schedule.getCronExpression() != null && !schedule.getCronExpression().isBlank()) {
            return computeNextFire(schedule);
        }
        return null;
    }

    /**
     * {@link CronParser#computeNextFire} for a schedule, with the "syntactically
     * valid but can never match" case (e.g. {@code 0 0 30 2 *} — February 30th)
     * reported as a client error. The parser signals it with
     * {@link IllegalStateException}, which is not an
     * {@link IllegalArgumentException}, so it used to escape as a 500.
     */
    private Instant computeNextFire(ScheduleConfiguration schedule) {
        try {
            return CronParser.computeNextFire(schedule.getCronExpression(), Instant.now(), zoneOf(schedule));
        } catch (IllegalStateException e) {
            throw new IllegalArgumentException(
                    "cronExpression '" + schedule.getCronExpression() + "' has no matching fire time: it can never fire", e);
        }
    }

    /** See {@link #computeNextFire} — same unsatisfiable-cron translation. */
    private long computeMinIntervalSeconds(ScheduleConfiguration schedule) {
        try {
            return CronParser.computeMinIntervalSeconds(schedule.getCronExpression(), zoneOf(schedule));
        } catch (IllegalStateException e) {
            throw new IllegalArgumentException(
                    "cronExpression '" + schedule.getCronExpression() + "' has no matching fire time: it can never fire", e);
        }
    }

    /**
     * The instant a schedule should next fire when it is being (re-)armed — on
     * create, on update, and on {@code POST /schedulestore/schedules/{id}/enable}.
     * <p>
     * Unlike {@link #computeNextFireForSchedule} this handles a one-shot
     * ({@code oneTimeAt}) schedule, and that is the whole point. Enabling used to
     * fall through to {@code null} for one-shots, and both stores skip the re-arm
     * when nextFire is null — so the endpoint answered 200, the row read back
     * {@code enabled=true}, and {@code nextFire} stayed NULL, which
     * {@code findDueSchedules} can never match ({@code next_fire <= ?} is UNKNOWN
     * for NULL on Postgres, and BSON type bracketing excludes null on Mongo). The
     * schedule sat enabled-but-dead forever, with no error anywhere.
     * <p>
     * A {@code oneTimeAt} that has already passed arms for {@code now} rather than
     * the past instant, so a re-enabled one-shot fires on the next poll instead of
     * relying on {@code <=} semantics against a stale timestamp.
     */
    private Instant computeRearmNextFire(ScheduleConfiguration schedule) {
        Instant recurring = computeNextFireForSchedule(schedule);
        if (recurring != null) {
            return recurring;
        }
        if (schedule.getOneTimeAt() != null && !schedule.getOneTimeAt().isBlank()) {
            Instant at = parseOneTimeAt(schedule.getOneTimeAt());
            Instant now = Instant.now();
            return at.isBefore(now) ? now : at;
        }
        return null;
    }

    /**
     * Parse a {@code oneTimeAt} value, reporting a malformed one as a client error.
     * <p>
     * {@link Instant#parse} throws {@link DateTimeParseException}, which is a
     * {@link java.time.DateTimeException} and NOT an
     * {@link IllegalArgumentException} — so it slipped past the 400 handler on
     * create/update and surfaced as a 500 "Failed to create schedule" with a stack
     * trace, for nothing worse than a typo such as {@code "2026-09-03 10:00"}.
     */
    private static Instant parseOneTimeAt(String oneTimeAt) {
        try {
            return Instant.parse(oneTimeAt);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("oneTimeAt must be an ISO-8601 instant (e.g. 2026-09-03T10:00:00Z), got: " + oneTimeAt, e);
        }
    }

    private void validateSchedule(ScheduleConfiguration schedule) {
        // An empty POST/PUT body deserializes to null. Dereferencing it produced an
        // NPE and a 500 for what is plainly a client mistake.
        if (schedule == null) {
            throw new IllegalArgumentException("request body is required");
        }
        if (schedule.getAgentId() == null || schedule.getAgentId().isBlank()) {
            throw new IllegalArgumentException("agentId is required");
        }
        if (AgentTestConversations.isReservedUserId(schedule.getUserId())) {
            throw new IllegalArgumentException("userId may not start with '" + AgentTestConversations.USER_ID_PREFIX
                    + "': that namespace is reserved for agent test runs");
        }

        // Validate time zone early — before cron parsing which also uses ZoneId.of()
        if (schedule.getTimeZone() != null && !schedule.getTimeZone().isBlank()) {
            try {
                ZoneId.of(schedule.getTimeZone());
            } catch (Exception e) {
                throw new IllegalArgumentException("Invalid time zone: " + schedule.getTimeZone());
            }
        }

        boolean dreamSchedule = DreamService.isDreamSchedule(schedule.getMetadata());
        if (dreamSchedule) {
            // A Dream cycle consolidates ONE user's memories. Without a real userId it
            // falls back to the scheduler placeholder, which DreamService refuses —
            // so the schedule was accepted here and failed on every fire until it
            // dead-lettered. Say so when it is created instead.
            String userId = schedule.getUserId();
            if (userId == null || userId.isBlank() || SCHEDULER_USER_ID.equals(userId)) {
                throw new IllegalArgumentException("A dream consolidation schedule (metadata dreamType=" + DreamService.METADATA_TYPE_CONSOLIDATION
                        + ") needs userId: the user whose memories it consolidates.");
            }
        }

        // Infer trigger type: if heartbeatIntervalSeconds is set, treat as HEARTBEAT
        // regardless of the default value in ScheduleConfiguration
        TriggerType type = schedule.getTriggerType();
        if (type == null || schedule.getHeartbeatIntervalSeconds() != null) {
            type = schedule.getHeartbeatIntervalSeconds() != null ? TriggerType.HEARTBEAT : TriggerType.CRON;
        }

        if (type == TriggerType.HEARTBEAT) {
            // Heartbeat: must have interval
            if (schedule.getHeartbeatIntervalSeconds() == null || schedule.getHeartbeatIntervalSeconds() <= 0) {
                throw new IllegalArgumentException("heartbeatIntervalSeconds is required and must be > 0 for HEARTBEAT triggers");
            }
            // Enforce minimum interval
            if (schedule.getHeartbeatIntervalSeconds() < minIntervalSeconds) {
                throw new IllegalArgumentException(String.format("Heartbeat interval (%ds) is below minimum allowed (%ds)",
                        schedule.getHeartbeatIntervalSeconds(), minIntervalSeconds));
            }
            // Message is optional for heartbeats (will default to "heartbeat")
        } else {
            // CRON type: validate message required — except for a Dream consolidation
            // schedule, which never sends one: it dispatches to DreamService, not to a
            // conversation. The documented Dream schedule has no message and was
            // rejected here.
            if (!dreamSchedule && (schedule.getMessage() == null || schedule.getMessage().isBlank())) {
                throw new IllegalArgumentException("message is required for CRON triggers");
            }

            // Exactly one of cron or oneTimeAt
            boolean hasCron = schedule.getCronExpression() != null && !schedule.getCronExpression().isBlank();
            boolean hasOneTime = schedule.getOneTimeAt() != null && !schedule.getOneTimeAt().isBlank();
            if (!hasCron && !hasOneTime) {
                throw new IllegalArgumentException("Either cronExpression or oneTimeAt is required for CRON triggers");
            }
            if (hasCron && hasOneTime) {
                throw new IllegalArgumentException("Cannot set both cronExpression and oneTimeAt");
            }

            // A malformed one-shot instant is a client error, not a server error.
            if (hasOneTime) {
                parseOneTimeAt(schedule.getOneTimeAt());
            }

            // Validate cron
            if (hasCron) {
                CronParser.validate(schedule.getCronExpression());

                // Enforce minimum interval
                long intervalSec = computeMinIntervalSeconds(schedule);
                if (intervalSec < minIntervalSeconds) {
                    throw new IllegalArgumentException(String.format(
                            "Cron interval (%ds) is below minimum allowed (%ds). "
                                    + "Use a less frequent schedule or contact admin to adjust eddi.schedule.min-interval-seconds",
                            intervalSec, minIntervalSeconds));
                }
            }
        }

        // Validate conversation strategy
        String strategy = schedule.getConversationStrategy();
        if (strategy != null && !strategy.isBlank() && !strategy.equals("new") && !strategy.equals("persistent")) {
            throw new IllegalArgumentException("conversationStrategy must be 'new' or 'persistent', got: " + strategy);
        }
    }

    private void enrichCronDescription(ScheduleConfiguration schedule) {
        if (schedule.getCronExpression() != null && !schedule.getCronExpression().isBlank()) {
            schedule.setCronDescription(CronDescriber.describe(schedule.getCronExpression()));
        } else if (schedule.getTriggerType() == TriggerType.HEARTBEAT && schedule.getHeartbeatIntervalSeconds() != null) {
            schedule.setCronDescription(describeHeartbeat(schedule.getHeartbeatIntervalSeconds()));
        }
    }

    /**
     * Human-readable heartbeat interval.
     * <p>
     * A coarser unit is only used when the interval divides into it exactly.
     * Truncating integer division described 90 s as "Every minute", 5400 s as
     * "Every hour" and 129600 s as "Every day" — telling an operator the agent
     * fires 1.5x more often than it does.
     */
    private static String describeHeartbeat(long seconds) {
        if (seconds < 60 || seconds % 60 != 0) {
            return "Every " + seconds + " seconds";
        }
        long minutes = seconds / 60;
        if (minutes < 60 || minutes % 60 != 0) {
            return minutes == 1 ? "Every minute" : "Every " + minutes + " minutes";
        }
        long hours = minutes / 60;
        if (hours < 24 || hours % 24 != 0) {
            return hours == 1 ? "Every hour" : "Every " + hours + " hours";
        }
        long days = hours / 24;
        return days == 1 ? "Every day" : "Every " + days + " days";
    }
}
