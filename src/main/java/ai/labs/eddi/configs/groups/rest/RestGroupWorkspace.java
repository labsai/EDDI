/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.rest;

import ai.labs.eddi.engine.org.OrgBound;
import java.util.List;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.configs.groups.IGroupWorkspaceStore;
import ai.labs.eddi.configs.groups.IRestGroupWorkspace;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionPhase;
import ai.labs.eddi.configs.groups.model.GroupWorkspace;
import ai.labs.eddi.configs.groups.model.GroupWorkspace.Cadence;
import ai.labs.eddi.configs.groups.model.SharedTaskList;
import ai.labs.eddi.configs.groups.model.SharedTaskList.Bet;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskItem;
import ai.labs.eddi.configs.hitl.HitlTimeoutPolicy;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.runtime.internal.CronParser;
import ai.labs.eddi.engine.runtime.internal.TeamCadenceService;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.EscalationGuard;
import ai.labs.eddi.engine.security.TurnOrigin;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import java.time.DateTimeException;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.time.ZoneId;
import java.util.Map;
import java.util.UUID;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * REST implementation for {@link IRestGroupWorkspace} (I13).
 * <p>
 * Reads run {@link TeamCadenceService#reconcile} first (read-repair): a cadence
 * discussion that finished since the last fire is settled before the workspace
 * is rendered, so a human never reads hour-old "running" state or stale
 * metrics.
 *
 * @author ginccc
 */
@ApplicationScoped
@OrgBound
public class RestGroupWorkspace implements IRestGroupWorkspace {

    private static final Logger LOG = Logger.getLogger(RestGroupWorkspace.class);

    /** A workspace is a team's schedule, not a cron farm. */
    static final int MAX_CADENCES_PER_WORKSPACE = 20;
    /** The template renders into a discussion question — bound the prose. */
    static final int MAX_INPUT_TEMPLATE_LENGTH = 4000;
    /** Lost-CAS retries before telling the caller to try again. */
    public static final int MAX_CAS_ATTEMPTS = 3;

    private final IGroupWorkspaceStore workspaceStore;
    private final IAgentGroupStore groupStore;
    private final IScheduleStore scheduleStore;
    private final TeamCadenceService teamCadenceService;
    private final SecurityIdentity identity;
    private final ResourceAccessGuard accessGuard;

    /**
     * The minimum cron interval every schedule must keep (shared with
     * {@code RestScheduleStore} and {@code RestGroupLessons}); field-injected so
     * the constructor stays as it was.
     */
    @ConfigProperty(name = "eddi.schedule.min-interval-seconds", defaultValue = "60")
    long minIntervalSeconds = 60;

    @Inject
    public RestGroupWorkspace(IGroupWorkspaceStore workspaceStore, IAgentGroupStore groupStore,
            IScheduleStore scheduleStore, TeamCadenceService teamCadenceService, SecurityIdentity identity,
            ResourceAccessGuard accessGuard) {
        this.workspaceStore = workspaceStore;
        this.groupStore = groupStore;
        this.scheduleStore = scheduleStore;
        this.teamCadenceService = teamCadenceService;
        this.identity = identity;
        this.accessGuard = accessGuard;
    }

    @Override
    public Response readWorkspace(String groupId) {
        try {
            requireGroupAccess(groupId, AccessLevel.VIEW);
            GroupWorkspace workspace = workspaceStore.readOrCreate(groupId);
            teamCadenceService.reconcile(workspace);
            return Response.ok(workspace).build();
        } catch (IResourceStore.ResourceNotFoundException e) {
            return Response.status(Response.Status.NOT_FOUND).entity(Map.of("error", e.getMessage())).build();
        } catch (ForbiddenException e) {
            // the access guard\'s denial is a 403, not a failure of this endpoint
            throw e;
        } catch (Exception e) {
            LOG.errorf(e, "Failed to read workspace for group %s", sanitize(groupId));
            return Response.serverError().build();
        }
    }

    @Override
    public Response readBacklog(String groupId) {
        try {
            requireGroupAccess(groupId, AccessLevel.VIEW);
            GroupWorkspace workspace = workspaceStore.readOrCreate(groupId);
            teamCadenceService.reconcile(workspace);
            return Response.ok(workspace.getBacklog().getTasks()).build();
        } catch (IResourceStore.ResourceNotFoundException e) {
            return Response.status(Response.Status.NOT_FOUND).entity(Map.of("error", e.getMessage())).build();
        } catch (ForbiddenException e) {
            // the access guard\'s denial is a 403, not a failure of this endpoint
            throw e;
        } catch (Exception e) {
            LOG.errorf(e, "Failed to read backlog for group %s", sanitize(groupId));
            return Response.serverError().build();
        }
    }

    @Override
    public Response addBacklogTask(String groupId, BacklogTaskRequest request) {
        if (request == null || request.subject() == null || request.subject().isBlank()) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", "subject is required")).build();
        }
        // Final-review finding: the agent tool surface enforces these; a human
        // surface bypassing them let one request grow the persisted document
        // arbitrarily and made duplicate subjects ambiguous for the writeback's
        // subject-based outcome matching.
        if (request.subject().trim().length() > SharedTaskList.MAX_AGENT_TASK_SUBJECT_LENGTH) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", "subject exceeds " + SharedTaskList.MAX_AGENT_TASK_SUBJECT_LENGTH
                            + " characters"))
                    .build();
        }
        if (request.description() != null
                && request.description().length() > SharedTaskList.MAX_AGENT_TASK_DESCRIPTION_LENGTH) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", "description exceeds " + SharedTaskList.MAX_AGENT_TASK_DESCRIPTION_LENGTH
                            + " characters"))
                    .build();
        }
        Bet bet;
        try {
            bet = Bet.of(request.hypothesis(), request.metric(), request.target(), request.reviewDate());
        } catch (IllegalArgumentException e) {
            return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", e.getMessage())).build();
        }
        try {
            requireGroupAccess(groupId, AccessLevel.EDIT);
            String subject = request.subject().trim();
            // Optimistic-concurrency retry (review finding): the cap and duplicate
            // checks run against THIS caller's snapshot; a plain whole-document
            // update let two concurrent adds both pass under the cap and the later
            // write drop the earlier task. A lost CAS re-reads and re-validates.
            for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
                GroupWorkspace workspace = workspaceStore.readOrCreate(groupId);
                if (workspace.getBacklog().size() >= GroupWorkspace.MAX_BACKLOG_SIZE) {
                    // Actionable, not silent: say WHAT is full and what to do about it.
                    return Response.status(Response.Status.CONFLICT)
                            .entity(Map.of("error", "The backlog already holds " + GroupWorkspace.MAX_BACKLOG_SIZE
                                    + " tasks — complete or delete existing tasks before adding more"))
                            .build();
                }
                if (workspace.getBacklog().getTasks().stream().anyMatch(t -> subject.equalsIgnoreCase(t.subject()))) {
                    return Response.status(Response.Status.CONFLICT)
                            .entity(Map.of("error", "A backlog task with that subject already exists — "
                                    + "writeback matches outcomes by subject, so subjects must be unique"))
                            .build();
                }
                TaskItem task = workspace.getBacklog().addTask(new TaskItem(
                        subject,
                        request.description() != null ? request.description() : "",
                        request.priority(), bet));
                if (workspaceStore.casRevision(workspace)) {
                    return Response.status(Response.Status.CREATED).entity(task).build();
                }
            }
            return Response.status(Response.Status.CONFLICT)
                    .entity(Map.of("error", "The workspace is being modified concurrently — retry the request"))
                    .build();
        } catch (IResourceStore.ResourceNotFoundException e) {
            return Response.status(Response.Status.NOT_FOUND).entity(Map.of("error", e.getMessage())).build();
        } catch (ForbiddenException e) {
            // the access guard\'s denial is a 403, not a failure of this endpoint
            throw e;
        } catch (Exception e) {
            LOG.errorf(e, "Failed to add backlog task for group %s", sanitize(groupId));
            return Response.serverError().build();
        }
    }

    @Override
    public Response readDueBetReviews(String groupId, String asOf) {
        Instant at;
        try {
            at = asOf == null || asOf.isBlank() ? Instant.now() : Bet.parseReviewDate(asOf);
        } catch (IllegalArgumentException e) {
            return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", "asOf must be an ISO date or instant")).build();
        }
        try {
            requireGroupAccess(groupId, AccessLevel.VIEW);
            GroupWorkspace workspace = workspaceStore.find(groupId);
            return Response.ok(workspace != null ? workspace.getBacklog().findDueReviews(at) : List.of()).build();
        } catch (IResourceStore.ResourceNotFoundException e) {
            return Response.status(Response.Status.NOT_FOUND).entity(Map.of("error", e.getMessage())).build();
        } catch (ForbiddenException e) {
            // the access guard's denial is a 403, not a failure of this endpoint
            throw e;
        } catch (Exception e) {
            LOG.errorf(e, "Failed to read due bet reviews for group %s", sanitize(groupId));
            return Response.serverError().build();
        }
    }

    @Override
    public Response reviewBet(String groupId, String taskId, BetReviewRequest request) {
        Instant reschedule = null;
        if (request != null && request.rescheduleTo() != null && !request.rescheduleTo().isBlank()) {
            try {
                reschedule = Bet.parseReviewDate(request.rescheduleTo());
            } catch (IllegalArgumentException e) {
                return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", e.getMessage())).build();
            }
        }
        try {
            requireGroupAccess(groupId, AccessLevel.EDIT);
            for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
                GroupWorkspace workspace = workspaceStore.readOrCreate(groupId);
                TaskItem task = workspace.getBacklog().getTasks().stream().filter(t -> taskId.equals(t.id())).findFirst().orElse(null);
                if (task == null) {
                    return Response.status(Response.Status.NOT_FOUND).entity(Map.of("error", "No such backlog task")).build();
                }
                if (task.bet() == null) {
                    return Response.status(Response.Status.CONFLICT).entity(Map.of("error", "That task is not a bet")).build();
                }
                TaskItem updated = task.withBet(reschedule != null ? task.bet().rescheduled(reschedule) : task.bet().reviewed(Instant.now()));
                workspace.getBacklog().updateTask(updated);
                if (workspaceStore.casRevision(workspace)) {
                    return Response.ok(updated).build();
                }
            }
            return Response.status(Response.Status.CONFLICT)
                    .entity(Map.of("error", "The workspace is being modified concurrently — retry the request")).build();
        } catch (IResourceStore.ResourceNotFoundException e) {
            return Response.status(Response.Status.NOT_FOUND).entity(Map.of("error", e.getMessage())).build();
        } catch (ForbiddenException e) {
            // the access guard's denial is a 403, not a failure of this endpoint
            throw e;
        } catch (Exception e) {
            LOG.errorf(e, "Failed to review bet %s for group %s", sanitize(taskId), sanitize(groupId));
            return Response.serverError().build();
        }
    }

    @Override
    public Response addCadence(String groupId, CadenceRequest request) {
        if (request == null || request.cronExpression() == null || request.cronExpression().isBlank()) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", "cronExpression is required")).build();
        }
        try {
            requireGroupAccess(groupId, AccessLevel.EDIT);
            ZoneId zone = request.timeZone() != null && !request.timeZone().isBlank()
                    ? ZoneId.of(request.timeZone())
                    : ZoneId.of("UTC");
            // Validate the cron by computing the first fire — an unparseable
            // expression must fail HERE, not silently never fire.
            Instant firstFire = CronParser.computeNextFire(request.cronExpression().trim(), Instant.now(), zone);
            // The same floor RestScheduleStore.validateSchedule applies to every
            // schedule. A cadence is created straight in the store, so without this an
            // operator's higher floor did not apply to scheduled team discussions.
            long intervalSeconds = CronParser.computeMinIntervalSeconds(request.cronExpression().trim(), zone);
            if (intervalSeconds < minIntervalSeconds) {
                return Response.status(Response.Status.BAD_REQUEST)
                        .entity(Map.of("error", String.format("Invalid cadence definition: the cron interval (%ds) is below the minimum allowed "
                                + "(%ds, eddi.schedule.min-interval-seconds)", intervalSeconds, minIntervalSeconds)))
                        .build();
            }

            GroupWorkspace workspace = workspaceStore.readOrCreate(groupId);
            if (workspace.getCadences().size() >= MAX_CADENCES_PER_WORKSPACE) {
                return Response.status(Response.Status.CONFLICT)
                        .entity(Map.of("error", "This workspace already has " + MAX_CADENCES_PER_WORKSPACE
                                + " cadences — delete one before adding more"))
                        .build();
            }
            if (request.inputTemplate() != null && request.inputTemplate().length() > MAX_INPUT_TEMPLATE_LENGTH) {
                return Response.status(Response.Status.BAD_REQUEST)
                        .entity(Map.of("error", "inputTemplate exceeds " + MAX_INPUT_TEMPLATE_LENGTH + " characters"))
                        .build();
            }
            String indefinitePause = indefinitePauseWarning(groupId);
            if (indefinitePause != null) {
                LOG.warnf("Cadence added to group %s which pauses for approval under WAIT_INDEFINITELY: %s",
                        sanitize(groupId), indefinitePause);
            }
            String cadenceId = UUID.randomUUID().toString();
            String principal = identity != null && identity.getPrincipal() != null
                    && identity.getPrincipal().getName() != null && !identity.getPrincipal().getName().isBlank()
                            ? identity.getPrincipal().getName()
                            : TeamCadenceService.FALLBACK_USER_ID;

            var schedule = new ScheduleConfiguration();
            schedule.setName("team-cadence-" + groupId + "-" + cadenceId);
            schedule.setTriggerType(ScheduleConfiguration.TriggerType.CRON);
            schedule.setCronExpression(request.cronExpression().trim());
            schedule.setTimeZone(zone.getId());
            schedule.setEnabled(true);
            schedule.setUserId(principal);
            schedule.setCreatedBy(principal);
            // The creator's access, as every other schedule records it: each fire checks
            // that the creator may still use the group (ScheduleFireExecutor), and
            // disables the cadence once they may not.
            if (accessGuard != null) {
                schedule.setCreatorTeams(accessGuard.currentTeamSubjects());
                schedule.setCreatorAdmin(accessGuard.isAdmin());
            }
            schedule.setNextFire(firstFire);
            schedule.setCreatedAt(Instant.now());
            // A cadence a mail-started turn adds runs its discussions tainted (email plan
            // v3 §5.3): ScheduleFireExecutor binds the taint around every fire.
            // Under the fail-closed email approval gate, as a schedule created through the
            // schedule API: only the taint reaches this request, not the gate of the turn
            // behind it.
            schedule.setMetadata(EmailApprovalGate.gateCreatedSchedule(TurnOrigin.stampBooked(Map.of(
                    TeamCadenceService.METADATA_TYPE_KEY, TeamCadenceService.METADATA_TYPE_CADENCE,
                    TeamCadenceService.METADATA_GROUP_ID_KEY, groupId,
                    TeamCadenceService.METADATA_CADENCE_ID_KEY, cadenceId), TurnOrigin.current()), null));
            String scheduleId = scheduleStore.createSchedule(schedule);

            var cadence = new Cadence(cadenceId, scheduleId, request.inputTemplate(),
                    request.maxBacklogTasksPerRun(), request.maxCostPerRun(), principal);
            // H14c: revision-checked like every other workspace write. The plain
            // whole-document update this used to be dropped a backlog task added
            // concurrently, and wrote away a cadence run claim taken in between —
            // orphaning that run and letting its tasks be pulled twice. A lost write
            // re-reads and re-validates the cap against the fresh document.
            boolean written = false;
            try {
                for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS && !written; attempt++) {
                    if (attempt > 0) {
                        workspace = workspaceStore.readOrCreate(groupId);
                        if (workspace.getCadences().size() >= MAX_CADENCES_PER_WORKSPACE) {
                            break;
                        }
                    }
                    workspace.addCadence(cadence);
                    written = workspaceStore.casRevision(workspace);
                }
            } catch (Exception e) {
                deleteOrphanedSchedule(scheduleId, groupId);
                throw e;
            }
            if (!written) {
                deleteOrphanedSchedule(scheduleId, groupId);
                return Response.status(Response.Status.CONFLICT)
                        .entity(Map.of("error", "The workspace is being modified concurrently, or its cadence limit of "
                                + MAX_CADENCES_PER_WORKSPACE + " was reached meanwhile — retry the request"))
                        .build();
            }
            LOG.infof("Cadence %s created for group %s (schedule %s, cron '%s')", cadenceId, sanitize(groupId),
                    scheduleId, sanitize(request.cronExpression()));
            return Response.status(Response.Status.CREATED).entity(cadence).build();
        } catch (IResourceStore.ResourceNotFoundException e) {
            return Response.status(Response.Status.NOT_FOUND).entity(Map.of("error", e.getMessage())).build();
        } catch (IllegalArgumentException | DateTimeException e) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", "Invalid cadence definition: " + e.getMessage())).build();
        } catch (ForbiddenException e) {
            // the access guard\'s denial is a 403, not a failure of this endpoint
            throw e;
        } catch (Exception e) {
            LOG.errorf(e, "Failed to add cadence for group %s", sanitize(groupId));
            return Response.serverError().build();
        }
    }

    /**
     * Whether an email-started turn may stop this cadence's schedule: only one that
     * an email booked. A schedule that no longer exists has nothing left to stop.
     */
    private boolean mayStop(String scheduleId) throws IResourceStore.ResourceStoreException {
        try {
            ScheduleConfiguration stored = scheduleStore.readSchedule(scheduleId);
            return stored == null || TurnOrigin.mayStopSchedule(stored.getMetadata());
        } catch (IResourceStore.ResourceNotFoundException e) {
            return true;
        }
    }

    @Override
    public Response deleteCadence(String groupId, String cadenceId) {
        try {
            requireGroupAccess(groupId, AccessLevel.EDIT);
            GroupWorkspace workspace = workspaceStore.find(groupId);
            if (workspace == null) {
                return Response.status(Response.Status.NOT_FOUND)
                        .entity(Map.of("error", "No workspace exists for this group")).build();
            }
            Cadence cadence = workspace.getCadences().stream()
                    .filter(c -> cadenceId.equals(c.cadenceId()))
                    .findFirst().orElse(null);
            if (cadence == null) {
                return Response.status(Response.Status.NOT_FOUND)
                        .entity(Map.of("error", "No such cadence")).build();
            }
            if (TurnOrigin.current() != null && !mayStop(cadence.scheduleRef())) {
                return Response.status(Response.Status.FORBIDDEN)
                        .entity(Map.of("error", EscalationGuard.SCHEDULE_REFUSAL, "errorCode", "EMAIL_ORIGIN")).build();
            }
            // H14c: revision-checked, with a re-read on a lost write — see addCadence.
            // The workspace write goes FIRST and the schedule is deleted only once it
            // has landed: a lost write (409) must leave the cadence and its schedule
            // intact together. The reverse order left a cadence whose scheduleRef
            // pointed at an already-deleted schedule whenever the write lost.
            boolean removed = false;
            for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS && !removed; attempt++) {
                if (attempt > 0) {
                    workspace = workspaceStore.find(groupId);
                    if (workspace == null || workspace.getCadences().stream().noneMatch(c -> cadenceId.equals(c.cadenceId()))) {
                        // removed concurrently — the outcome the caller asked for
                        removed = true;
                        break;
                    }
                }
                workspace.removeCadence(cadenceId);
                removed = workspaceStore.casRevision(workspace);
            }
            if (removed) {
                // A fire landing between the two writes finds no cadence and fails that
                // one fire; the schedule is gone right after.
                try {
                    scheduleStore.deleteSchedule(cadence.scheduleRef());
                } catch (Exception e) {
                    LOG.warnf("Could not delete schedule %s for cadence %s: %s", cadence.scheduleRef(),
                            sanitize(cadenceId), sanitize(e.getMessage()));
                }
                return Response.noContent().build();
            }
            return Response.status(Response.Status.CONFLICT)
                    .entity(Map.of("error", "The workspace is being modified concurrently — retry the request"))
                    .build();
        } catch (IResourceStore.ResourceNotFoundException e) {
            return Response.status(Response.Status.NOT_FOUND).entity(Map.of("error", e.getMessage())).build();
        } catch (ForbiddenException e) {
            // the access guard\'s denial is a 403, not a failure of this endpoint
            throw e;
        } catch (Exception e) {
            LOG.errorf(e, "Failed to delete cadence %s for group %s", sanitize(cadenceId), sanitize(groupId));
            return Response.serverError().build();
        }
    }

    /**
     * Compensation for a cadence whose workspace write did not land (review
     * finding): the schedule exists but no cadence names its scheduleRef — it would
     * fire into "cadence no longer exists" forever and deleteCadence could never
     * reach it.
     */
    private void deleteOrphanedSchedule(String scheduleId, String groupId) {
        try {
            scheduleStore.deleteSchedule(scheduleId);
        } catch (Exception cleanupFailure) {
            LOG.errorf(cleanupFailure, "Orphaned schedule %s for group %s after a failed workspace write",
                    scheduleId, sanitize(groupId));
        }
    }

    /**
     * 404 for a workspace under a group id that names no stored group config, and
     * 403 when the caller may not reach that group.
     * <p>
     * A workspace has no descriptor of its own — its backlog, cadences and metrics
     * belong to the group. So access is decided against the <em>group's</em>
     * descriptor, which is what every one of these endpoints is really operating
     * on. Existence is checked first deliberately: a caller who cannot see a group
     * should not be able to distinguish "not yours" from "does not exist", and the
     * group id is not a secret anyway once it appears in a URL the caller composed.
     */
    private void requireGroupAccess(String groupId, AccessLevel required) throws IResourceStore.ResourceNotFoundException,
            IResourceStore.ResourceStoreException {
        if (groupStore.getCurrentResourceId(groupId) == null) {
            throw new IResourceStore.ResourceNotFoundException("Group not found.");
        }
        accessGuard.requireAccess(groupId, required, "group");
    }

    /**
     * Warns when a group combines automated cadences with an approval gate that
     * never times out.
     * <p>
     * A cadence discussion that pauses for an approval nobody gives is not a
     * terminal state, so writeback never releases the workspace claim. The claim
     * TTL in {@code TeamCadenceService} reclaims it eventually, but "eventually,
     * after a day, by abandoning the run" is a backstop — the operator almost
     * certainly wanted either a finite {@code hitlConfig.timeoutPolicy} or no
     * approval gate on an unattended recurring run. Warn rather than reject: the
     * combination is legitimate for a team whose approver genuinely is always
     * available, and refusing it would break existing configs.
     *
     * @return a human-readable reason, or {@code null} when the combination is not
     *         present (or the config cannot be read — never fail an otherwise valid
     *         cadence over a diagnostic)
     */
    private String indefinitePauseWarning(String groupId) {
        try {
            var resourceId = groupStore.getCurrentResourceId(groupId);
            if (resourceId == null) {
                return null;
            }
            var config = groupStore.read(groupId, resourceId.getVersion());
            if (config == null || config.getPhases() == null) {
                return null;
            }
            boolean gatesForApproval = config.getPhases().stream().anyMatch(DiscussionPhase::requiresApproval);
            if (!gatesForApproval) {
                return null;
            }
            var hitl = config.getHitlConfig();
            boolean waitsForever = hitl == null || hitl.getTimeoutPolicy() == null
                    || hitl.getTimeoutPolicy() == HitlTimeoutPolicy.WAIT_INDEFINITELY;
            if (!waitsForever) {
                return null;
            }
            return "the group has requiresApproval phase(s) and hitlConfig.timeoutPolicy=WAIT_INDEFINITELY, so an "
                    + "unapproved run holds this team's cadence claim until the claim TTL reclaims it; set a finite "
                    + "timeoutPolicy to resolve such pauses properly";
        } catch (Exception e) {
            return null;
        }
    }
}
