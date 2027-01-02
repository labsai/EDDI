/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.IGroupConversationStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.HitlConfig;
import ai.labs.eddi.configs.groups.IGroupWorkspaceStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TaskDefinition;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.GroupConversationState;
import ai.labs.eddi.configs.groups.model.GroupConversation.HitlPauseType;
import ai.labs.eddi.configs.groups.model.GroupWorkspace;
import ai.labs.eddi.configs.groups.model.GroupWorkspace.BacklogFeedback;
import ai.labs.eddi.configs.groups.model.GroupWorkspace.Cadence;
import ai.labs.eddi.configs.groups.model.GroupWorkspace.MemberStats;
import ai.labs.eddi.configs.groups.model.GroupWorkspace.ParkedRun;
import ai.labs.eddi.configs.groups.model.SharedTaskList;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskApproval;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskItem;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskStatus;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment;
import ai.labs.eddi.engine.documents.library.team.TeamSpace;
import ai.labs.eddi.engine.groups.budget.TeamBudgetService;
import ai.labs.eddi.engine.internal.GroupConversationService;
import ai.labs.eddi.engine.internal.groups.GroupSigningGuard.RecordedFeedback;
import ai.labs.eddi.engine.runtime.internal.handoff.HandoffLineage;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.lifecycle.model.ControlSignal;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import ai.labs.eddi.secrets.ResolvedCredentials;
import ai.labs.eddi.utils.LogSanitizer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Executes team cadences (I13): scheduled pulls from a {@link GroupWorkspace}'s
 * backlog into a group discussion, and the writeback of that discussion's
 * outcomes. The scheduling itself rides {@code SchedulePollerService} whole —
 * cluster-wide claim, lease, retry/backoff, dead-lettering and fire logs come
 * free, exactly the DreamService precedent; this class is only the fire
 * handler.
 * <p>
 * <b>The run protocol is crash-proof by construction:</b>
 * <ol>
 * <li><b>Reconcile:</b> if the workspace records a running discussion, read it.
 * Terminal → write its outcomes back and release the claim. Still running (or
 * paused at an HITL gate) → skip this fire; a discussion may legitimately wait
 * on a human for days. With {@code hitlConfig.maxPausedCadenceRuns > 0}, a
 * paused one is instead <em>parked</em>: it keeps the tasks it pulled, releases
 * the claim, and is written back on its own when it ends — so a team no longer
 * waits on one undecided approval.</li>
 * <li><b>Pull:</b> top-N executable backlog tasks by priority. Empty → skip
 * (logged) — a cadence with no work must not burn a discussion.</li>
 * <li><b>Claim:</b> conditional store write on {@code runningDiscussionId} —
 * two pods firing concurrently cannot both start (no in-JVM locks).</li>
 * <li><b>Run:</b> the pulled tasks are injected as a runtime copy of
 * {@code config.tasks}; the cadence's dollar ceiling rides the
 * inherited-ceiling slot (dollar-primary, per the Dream precedent).</li>
 * </ol>
 * Writeback therefore happens on the fire AFTER the discussion ends (or on a
 * workspace read — see the REST layer's read-repair), never from inside the
 * discussion thread: a pod crash mid-discussion loses nothing, because the next
 * fire finds the terminal state and reconciles it.
 *
 * @author ginccc
 */
@ApplicationScoped
public class TeamCadenceService {

    private static final Logger LOGGER = Logger.getLogger(TeamCadenceService.class);

    /**
     * Metadata key marking a schedule as cadence-managed — the contract between
     * schedule authors (the workspace REST layer) and the dispatcher
     * ({@code ScheduleFireExecutor}), mirroring {@code DreamService}'s.
     */
    public static final String METADATA_TYPE_KEY = "teamCadenceType";
    /** Metadata value for team-cadence schedules. */
    public static final String METADATA_TYPE_CADENCE = "team_cadence";
    public static final String METADATA_GROUP_ID_KEY = "groupId";
    public static final String METADATA_CADENCE_ID_KEY = "cadenceId";

    /** Fallback identity when a cadence predates {@code createdBy}. */
    public static final String FALLBACK_USER_ID = "system:team-cadence";

    /**
     * How long a cadence run may hold its workspace claim before {@link #reconcile}
     * treats it as stale and reclaims it.
     * <p>
     * A claim is released by writeback when its discussion reaches a terminal
     * state, and an {@code AWAITING_APPROVAL} / {@code AWAITING_HUMAN_INPUT} pause
     * is not one. The default group HITL timeout policy is
     * {@code WAIT_INDEFINITELY}, so one unapproved cadence discussion held the
     * claim forever: every later fire for that group was skipped as "still
     * running", and the tasks it pulled stayed IN_PROGRESS on the backlog. Nothing
     * anywhere reaped it.
     * <p>
     * 24 hours is deliberately generous — an approval that arrives the next
     * business morning must still land on the discussion it belongs to, not on a
     * reclaimed corpse. This is a liveness backstop for a wedged team, not an SLA;
     * an operator who wants a tighter bound should set a finite
     * {@code hitlConfig.timeoutPolicy} on the group, which resolves the pause
     * properly instead of abandoning it.
     */
    static final Duration DEFAULT_CLAIM_TTL = Duration.ofHours(24);

    private final IGroupWorkspaceStore workspaceStore;
    private final IGroupConversationStore conversationStore;
    private final GroupConversationService groupConversationService;
    private final ITemplatingEngine templatingEngine;
    private final MeterRegistry meterRegistry;
    private final Duration claimTtl;

    /** F6; field-injected so direct construction in tests runs unbudgeted. */
    @Inject
    TeamBudgetService teamBudgetService;

    /**
     * Reads {@code hitlConfig.approvalCompletesBacklogTask} at writeback.
     * Field-injected like {@link #teamBudgetService}: direct construction in tests
     * leaves it null, which reads as the default (only VERIFIED counts).
     */
    @Inject
    IAgentGroupStore groupStore;

    /**
     * Which team's document library a run would read. Field-injected like
     * {@link #teamBudgetService}; without it no run reads one.
     */
    @Inject
    TeamLibraryEnvironment teamLibraryEnvironment;

    private Counter cadenceRunsStarted;
    private Counter cadenceRunsSkipped;
    private Counter cadenceWritebacks;
    private Counter cadenceClaimsReclaimed;
    private Counter cadenceRunsParked;

    @Inject
    public TeamCadenceService(IGroupWorkspaceStore workspaceStore, IGroupConversationStore conversationStore,
            GroupConversationService groupConversationService, ITemplatingEngine templatingEngine,
            MeterRegistry meterRegistry,
            @ConfigProperty(name = "eddi.groups.cadence.claim-ttl", defaultValue = "PT24H") Duration claimTtl) {
        this.workspaceStore = workspaceStore;
        this.conversationStore = conversationStore;
        this.groupConversationService = groupConversationService;
        this.templatingEngine = templatingEngine;
        this.meterRegistry = meterRegistry;
        // Non-positive disables reclaiming entirely, for an operator who would rather
        // wedge than risk abandoning a pause.
        this.claimTtl = claimTtl != null ? claimTtl : DEFAULT_CLAIM_TTL;
    }

    @PostConstruct
    void initMetrics() {
        cadenceRunsStarted = meterRegistry.counter("eddi_team_cadence_runs_started_total");
        cadenceRunsSkipped = meterRegistry.counter("eddi_team_cadence_runs_skipped_total");
        cadenceWritebacks = meterRegistry.counter("eddi_team_cadence_writebacks_total");
        cadenceClaimsReclaimed = meterRegistry.counter("eddi_team_cadence_claims_reclaimed_total");
        cadenceRunsParked = meterRegistry.counter("eddi_team_cadence_runs_parked_total");
    }

    /** True if the given schedule metadata marks a team-cadence schedule. */
    public static boolean isTeamCadenceSchedule(Map<String, Object> metadata) {
        return metadata != null && METADATA_TYPE_CADENCE.equals(metadata.get(METADATA_TYPE_KEY));
    }

    /**
     * One fire's outcome. {@code error == null} means the fire itself succeeded —
     * including the deliberate skips, which carry a {@code skippedReason} so the
     * fire log says WHY nothing ran.
     */
    public record CadenceResult(String groupId, String cadenceId, String discussionId, int tasksPulled,
            String skippedReason, String error) {

        public boolean isSuccess() {
            return error == null;
        }

        static CadenceResult skipped(String groupId, String cadenceId, String reason) {
            return new CadenceResult(groupId, cadenceId, null, 0, reason, null);
        }

        static CadenceResult failed(String groupId, String cadenceId, String error) {
            return new CadenceResult(groupId, cadenceId, null, 0, null, error);
        }
    }

    /**
     * Handles one schedule fire. Never throws — every failure lands in the result's
     * {@code error}, so the fire log records it and the schedule's retry/backoff
     * machinery decides what happens next.
     * <p>
     * <b>Only the schedule the cadence registered may fire it.</b> The metadata
     * names a group and a cadence, and metadata is just data on a schedule row: a
     * schedule forged to carry another team's ids would otherwise pull that team's
     * backlog and run it as the cadence's creator, with no access check anywhere on
     * the way. {@code Cadence.scheduleRef} is the id {@code RestGroupWorkspace}
     * stored when it created the real schedule, so a fire from any other schedule
     * is refused — as a failure, so the impostor retries into the dead-letter queue
     * where an operator will see it, rather than succeeding quietly.
     *
     * @param scheduleId
     *            the id of the schedule that is firing
     * @param metadata
     *            that schedule's metadata
     */
    public CadenceResult processScheduledFire(String scheduleId, Map<String, Object> metadata) {
        return processScheduledFire(scheduleId, metadata, null);
    }

    /**
     * Who created a cadence, as far as its schedule and the user directory tell at
     * this fire.
     *
     * @param teams
     *            their team subjects; {@code null} when the schedule recorded none
     * @param admin
     *            whether they created it as an administrator
     * @param teamsUnconfirmed
     *            whether the user directory could not be read, so that nobody can
     *            say which of the recorded teams they are still in; {@code teams}
     *            is {@code null} then
     */
    public record Creator(List<String> teams, boolean admin, boolean teamsUnconfirmed) {

        public Creator(List<String> teams, boolean admin) {
            this(teams, admin, false);
        }

        static Creator unconfirmed(boolean admin) {
            return new Creator(null, admin, true);
        }
    }

    /**
     * As {@link #processScheduledFire(String, Map)}, with the cadence's creator:
     * they decide whether the run may read its team's document library
     * ({@link GroupConversation#getCadenceLibrarySpace()}), anew at every fire. A
     * fire without one ({@code null}) runs without team documents.
     */
    public CadenceResult processScheduledFire(String scheduleId, Map<String, Object> metadata, Creator creator) {
        String groupId = metadata != null ? String.valueOf(metadata.get(METADATA_GROUP_ID_KEY)) : null;
        String cadenceId = metadata != null ? String.valueOf(metadata.get(METADATA_CADENCE_ID_KEY)) : null;
        if (groupId == null || "null".equals(groupId) || cadenceId == null || "null".equals(cadenceId)) {
            return CadenceResult.failed(groupId, cadenceId, "Schedule metadata names no groupId/cadenceId");
        }
        try {
            GroupWorkspace workspace = workspaceStore.find(groupId);
            if (workspace == null) {
                return CadenceResult.failed(groupId, cadenceId, "No workspace exists for group " + groupId);
            }

            Cadence registered = workspace.getCadences().stream()
                    .filter(c -> cadenceId.equals(c.cadenceId()))
                    .findFirst().orElse(null);
            if (registered != null && !Objects.equals(registered.scheduleRef(), scheduleId)) {
                LOGGER.warnf("Refused a fire of cadence %s for group %s from schedule %s — the cadence is registered to "
                        + "schedule %s", LogSanitizer.sanitize(cadenceId), LogSanitizer.sanitize(groupId),
                        LogSanitizer.sanitize(scheduleId), LogSanitizer.sanitize(registered.scheduleRef()));
                return CadenceResult.failed(groupId, cadenceId, "This schedule is not the one registered for cadence "
                        + cadenceId + " — refusing to run the group's backlog from it. Delete this schedule.");
            }

            // 1. Reconcile a previous run before anything else.
            //
            // Read the running id BEFORE reconciling. reconcile() returns false for two
            // different reasons — a discussion genuinely in flight, and a settle CAS this
            // caller lost — and in the second case settle() has already cleared
            // runningDiscussionId on this very object. Reading it afterwards therefore
            // produced "Previous cadence discussion is still running", with an empty id,
            // for precisely the case an operator most needs to tell apart.
            String previousDiscussionId = workspace.getRunningDiscussionId();
            // A paused run parked by this fire (hitlConfig.maxPausedCadenceRuns), or null.
            // The parking is applied to this in-memory copy only; it is persisted
            // together with this fire's claim, in the same revision-checked write, or
            // not at all.
            String parkedDiscussionId = null;
            int maxPaused = 0;
            if (!reconcile(workspace)) {
                maxPaused = maxPausedCadenceRuns(groupId);
                if (maxPaused > 0 && !previousDiscussionId.isEmpty()
                        && previousDiscussionId.equals(workspace.getRunningDiscussionId())
                        && workspace.getParkedRuns().size() < maxPaused && isPaused(previousDiscussionId)) {
                    park(workspace);
                    parkedDiscussionId = previousDiscussionId;
                } else {
                    cadenceRunsSkipped.increment();
                    return CadenceResult.skipped(groupId, cadenceId,
                            "Previous cadence discussion " + previousDiscussionId
                                    + " still holds the workspace (either still running, or settled concurrently by another reconciler)"
                                    + (maxPaused > 0 && workspace.getParkedRuns().size() >= maxPaused
                                            ? "; " + workspace.getParkedRuns().size()
                                                    + " paused run(s) are already parked (hitlConfig.maxPausedCadenceRuns)"
                                            : ""));
                }
            }

            Cadence cadence = workspace.getCadences().stream()
                    .filter(c -> cadenceId.equals(c.cadenceId()))
                    .findFirst().orElse(null);
            if (cadence == null) {
                return CadenceResult.failed(groupId, cadenceId,
                        "Cadence " + cadenceId + " no longer exists on the workspace — delete its schedule");
            }

            // F6: a team with no budget left this month does not start a run. A skip is a
            // success (not retried, the backlog is untouched); an unreadable budget is a
            // failure, so the poller's retry and dead-letter machinery makes it visible.
            if (teamBudgetService != null) {
                TeamBudgetService.Decision budget = teamBudgetService.decide(groupId);
                if (!budget.allowed()) {
                    teamBudgetService.countRefusal(TeamBudgetService.Surface.CADENCE, budget.reason());
                    if ("unavailable".equals(budget.reason())) {
                        return CadenceResult.failed(groupId, cadenceId, budget.message());
                    }
                    cadenceRunsSkipped.increment();
                    return CadenceResult.skipped(groupId, cadenceId, budget.message());
                }
            }

            // 2. Pull: top-N executable backlog tasks, highest priority first. A task
            // another team's agent handed off waits while a member that requires peer
            // verification could not take its text as that agent's: the member would
            // fail it unasked on every run, and the question would quote it to them.
            Map<String, Boolean> trusted = new HashMap<>();
            List<TaskItem> pulled = new ArrayList<>();
            List<TaskItem> held = new ArrayList<>();
            for (TaskItem task : workspace.getBacklog().findExecutableTasks().stream()
                    .sorted(Comparator.comparingInt(TaskItem::priority).reversed()).toList()) {
                if (pulled.size() == cadence.maxBacklogTasksPerRun()) {
                    break;
                }
                if (task.createdByAgentId() == null
                        || trusted.computeIfAbsent(task.createdByAgentId(), agent -> trustsHandoffsOf(groupId, cadenceId, agent))) {
                    pulled.add(task);
                } else {
                    held.add(task);
                }
            }
            if (pulled.isEmpty()) {
                cadenceRunsSkipped.increment();
                String reason = held.isEmpty() ? "No executable backlog tasks" : heldHandoffsReason(held);
                LOGGER.infof("Cadence %s for group %s skips this fire: %s", LogSanitizer.sanitize(cadenceId), LogSanitizer.sanitize(groupId),
                        LogSanitizer.sanitize(reason));
                return CadenceResult.skipped(groupId, cadenceId, reason);
            }

            // 3. Prepare — the conversation is created so the claim can carry the
            // real discussion id, but NOTHING runs yet. It used to be created and
            // submitted in one call, so a lost claim could only cancel a leg that
            // might already be inside phase 0 (and a graceful cancel lets the
            // current phase finish): an unclaimed run spent money and worked tasks
            // another run now owned.
            Map<String, String> descriptions = descriptionsForRun(workspace, pulled);
            String question = renderQuestion(cadence, workspace, pulled, descriptions);
            String userId = cadence.createdBy() != null && !cadence.createdBy().isBlank()
                    ? cadence.createdBy()
                    : FALLBACK_USER_ID;
            // A pulled task that a tainted turn filed or changed taints the whole run
            // (email plan v3 §5.3): its text is a mail's, and a member turn of an
            // untainted discussion could act on it with every tool the guard refuses.
            // createGroupConversation stamps the discussion from the bound taint, and
            // every member conversation inherits it from there.
            String runOrigin = originOf(pulled);
            List<TaskDefinition> taskDefinitions = toTaskDefinitions(pulled, descriptions);
            // The email approval gate of a cadence a mail-started turn added or edited:
            // the discussion carries it and hands it to every member turn, so their
            // tool calls and rule-driven calls are gated. Bound like the taint, for
            // createGroupConversation to stamp.
            Map<String, Object> gate = EmailApprovalGate.carriedByCadence(metadata);
            if (gate != null && EmailApprovalGate.carriedIn(metadata) == null) {
                LOGGER.warnf("Cadence %s for group %s was added, fired or enabled by a mail-started turn and carries no approval gate: its members "
                        + "run without tools that need approval. To change that, a person deletes it and adds it again.",
                        LogSanitizer.sanitize(cadenceId), LogSanitizer.sanitize(groupId));
            }
            GroupConversationService.CadenceDiscussion prepared = TurnOrigin.callWith(runOrigin,
                    () -> EmailApprovalGate.callWithDiscussionGate(gate,
                            () -> groupConversationService.prepareCadenceDiscussion(groupId, question, userId, taskDefinitions,
                                    cadence.maxCostPerRun(), null)));
            GroupConversation gc = prepared.conversation();
            HandoffLineage.stamp(gc, pulled, workspace);

            // 4. Claim: a revision-checked write (H14c), retried against a fresh read
            // while the workspace is still idle and every pulled task still waits.
            GroupWorkspace claimedWorkspace;
            try {
                claimedWorkspace = claim(workspace, gc.getId(), pulled, parkedDiscussionId, maxPaused);
            } catch (Exception e) {
                // A store failure during the claim leaves a discussion nobody
                // references — retire it before failing, or a later fire could never
                // tell it from a live run.
                prepared.abandon();
                throw e;
            }
            if (claimedWorkspace == null) {
                // Another pod claimed (or the pulled tasks moved) between our read and
                // our write — retire the discussion this fire prepared and stand down.
                LOGGER.infof("Cadence %s for group %s lost the run claim — retiring its unlaunched discussion %s",
                        LogSanitizer.sanitize(cadenceId), LogSanitizer.sanitize(groupId), gc.getId());
                prepared.abandon();
                cadenceRunsSkipped.increment();
                return CadenceResult.skipped(groupId, cadenceId, "Lost the run claim to a concurrent fire");
            }

            // 5. Run — only now, with the claim won.
            admitToTeamLibrary(gc, groupId, cadenceId, creator);
            prepared.launch();

            final String parkedId = parkedDiscussionId;
            if (parkedId != null && claimedWorkspace.getParkedRuns().stream()
                    .anyMatch(run -> parkedId.equals(run.discussionId()))) {
                cadenceRunsParked.increment();
                LOGGER.infof("Cadence %s for group %s parked paused discussion %s (it keeps its tasks) to start a new run",
                        LogSanitizer.sanitize(cadenceId), LogSanitizer.sanitize(groupId), parkedDiscussionId);
            }
            cadenceRunsStarted.increment();
            LOGGER.infof("Cadence %s for group %s started discussion %s with %d backlog task(s)",
                    LogSanitizer.sanitize(cadenceId), LogSanitizer.sanitize(groupId), gc.getId(), pulled.size());
            return new CadenceResult(groupId, cadenceId, gc.getId(), pulled.size(), null, null);
        } catch (Exception e) {
            LOGGER.errorf(e, "Cadence fire failed for group %s / cadence %s",
                    LogSanitizer.sanitize(groupId), LogSanitizer.sanitize(cadenceId));
            return CadenceResult.failed(groupId, cadenceId,
                    e.getClass().getSimpleName() + ": " + ResolvedCredentials.redactFailure(e, e.getMessage()));
        }
    }

    /**
     * Lets the run read the library of the team its group is filed in, when the
     * cadence's creator is an administrator or in that team. The creator owns the
     * run's transcript and its files, so without this anybody who may edit such a
     * group could read the team's documents through a cadence of their own.
     */
    private void admitToTeamLibrary(GroupConversation gc, String groupId, String cadenceId, Creator creator) {
        TeamSpace team = teamLibraryEnvironment == null ? null : teamLibraryEnvironment.cadenceTeam(groupId).orElse(null);
        if (team == null) {
            return;
        }
        if (creator != null && (creator.admin() || TeamSpace.memberTeamFor(creator.teams(), team.ownerKey()).isPresent())) {
            gc.setCadenceLibrarySpace(team.spaceId());
            return;
        }
        String reason;
        if (creator != null && creator.teamsUnconfirmed()) {
            reason = "the user directory could not be read, so its creator's teams are not confirmed (the next run asks again)";
        } else if (creator == null || creator.teams() == null) {
            reason = "its schedule has no record of its creator's teams (delete the cadence and create it again)";
        } else {
            reason = "its creator is not known to be in that team";
        }
        LOGGER.infof("Cadence %s of group %s runs without the document library of the group's team: %s", LogSanitizer.sanitize(cadenceId),
                LogSanitizer.sanitize(groupId), reason);
    }

    /**
     * Bound on re-read-and-retry for a claim or settle lost to an unrelated write.
     */
    static final int MAX_WRITE_ATTEMPTS = 3;

    /**
     * Claims the workspace for {@code discussionId}. The write is revision-checked,
     * so it also loses to an unrelated concurrent write (a backlog add, a cadence
     * edit) — which is not a lost claim. On such a loss the fresh document is
     * re-checked: still idle, and every pulled task still executable, means the
     * claim is still ours to take and it is re-applied to the fresh copy. Anything
     * else is a genuine loss.
     * <p>
     * With {@code parkedDiscussionId} set, the caller found that discussion paused
     * and parked it in its in-memory copy ({@link #park}); the park is persisted by
     * this same write. A fresh copy that still names that discussion as its running
     * one, with room left under {@code maxPaused}, is parked again before the
     * retry; a fresh copy that went idle meanwhile is claimed without parking.
     *
     * @return the workspace as persisted once the claim landed, or {@code null}
     */
    private GroupWorkspace claim(GroupWorkspace workspace, String discussionId, List<TaskItem> pulled,
                                 String parkedDiscussionId, int maxPaused)
            throws IResourceStore.ResourceStoreException {
        GroupWorkspace current = workspace;
        for (int attempt = 0; attempt < MAX_WRITE_ATTEMPTS; attempt++) {
            if (attempt > 0) {
                current = workspaceStore.find(workspace.getGroupId());
                if (current == null) {
                    return null;
                }
                if (parkedDiscussionId != null && parkedDiscussionId.equals(current.getRunningDiscussionId())
                        && current.getParkedRuns().size() < maxPaused) {
                    park(current);
                }
                if (!isIdle(current)) {
                    return null;
                }
                var executable = current.getBacklog().findExecutableTasks().stream().map(TaskItem::id).toList();
                if (!pulled.stream().map(TaskItem::id).allMatch(executable::contains)) {
                    return null;
                }
            }
            current.setRunningDiscussionId(discussionId);
            // Stamped with the claim so reconcile can tell a long-running discussion
            // from a wedged one. Set here, next to the id it belongs to, and cleared
            // in settle() alongside it — the two are one fact.
            current.setClaimedAt(Instant.now());
            current.setPulledTaskIds(pulled.stream().map(TaskItem::id).toList());
            for (TaskItem task : pulled) {
                TaskItem fresh = current.getBacklog().findById(task.id());
                current.getBacklog().updateTask(withStatus(fresh != null ? fresh : task, TaskStatus.IN_PROGRESS));
            }
            if (workspaceStore.casRunningDiscussion(current)) {
                return current;
            }
        }
        return null;
    }

    /**
     * Moves the run holding the claim into {@code parkedRuns}, in memory only: its
     * pulled tasks stay {@code IN_PROGRESS} (so no other run pulls them), its claim
     * time is kept (so the claim TTL still measures it), and the workspace is idle
     * again for the claim that will persist the park.
     */
    static void park(GroupWorkspace workspace) {
        List<ParkedRun> parked = new ArrayList<>(workspace.getParkedRuns());
        parked.add(new ParkedRun(workspace.getRunningDiscussionId(), workspace.getClaimedAt(),
                workspace.getPulledTaskIds()));
        workspace.setParkedRuns(parked);
        workspace.setRunningDiscussionId(GroupWorkspace.NO_RUNNING_DISCUSSION);
        workspace.setClaimedAt(null);
        workspace.setPulledTaskIds(List.of());
    }

    /**
     * Whether the discussion is waiting on a person — the only in-flight state a
     * run may be parked in. A run that is still working is never parked: two runs
     * of one team working at once is what {@code maxPausedCadenceRuns} bounds, not
     * what it is for.
     */
    private boolean isPaused(String discussionId) {
        try {
            GroupConversation gc = conversationStore.read(discussionId);
            return gc != null && isPausedState(gc.getState());
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isPausedState(GroupConversationState state) {
        return state == GroupConversationState.AWAITING_APPROVAL || state == GroupConversationState.AWAITING_HUMAN_INPUT;
    }

    private static boolean isIdle(GroupWorkspace workspace) {
        return workspace.getRunningDiscussionId() == null || workspace.getRunningDiscussionId().isEmpty();
    }

    /**
     * One cadence run as the writeback sees it: the run holding the claim
     * ({@code parked == false}) or a parked one. Settling the first clears the
     * claim; settling the second removes it from {@code parkedRuns}.
     */
    record Run(String discussionId, Instant claimedAt, List<String> pulledTaskIds, boolean parked) {

        static Run claimHolder(GroupWorkspace workspace) {
            return new Run(workspace.getRunningDiscussionId(), workspace.getClaimedAt(), workspace.getPulledTaskIds(),
                    false);
        }

        static Run of(ParkedRun parked) {
            return new Run(parked.discussionId(), parked.claimedAt(), parked.pulledTaskIds(), true);
        }

        /**
         * This run as {@code workspace} records it, or {@code null} if it no longer
         * does.
         */
        Run in(GroupWorkspace workspace) {
            if (!parked) {
                return discussionId != null && !discussionId.isEmpty()
                        && discussionId.equals(workspace.getRunningDiscussionId()) ? claimHolder(workspace) : null;
            }
            return workspace.getParkedRuns().stream()
                    .filter(p -> discussionId.equals(p.discussionId()))
                    .findFirst().map(Run::of).orElse(null);
        }
    }

    /**
     * Settles a previous cadence run, if any. Returns {@code true} when the
     * workspace is idle (possibly after writing back a finished discussion),
     * {@code false} when a previous discussion is genuinely still in flight.
     * <p>
     * Parked runs ({@code hitlConfig.maxPausedCadenceRuns}) are settled first, each
     * on its own: a parked run that ended is written back, one past the claim TTL
     * is reclaimed, and one still paused is left alone — it does not make the
     * workspace busy. Losing a parked run's settle race does: this caller's copy is
     * then stale.
     * <p>
     * Public beyond the fire path: the REST layer runs this as read-repair so a
     * human looking at the workspace sees settled metrics, not "running" state for
     * a discussion that ended an hour ago.
     */
    public boolean reconcile(GroupWorkspace workspace) {
        for (ParkedRun parked : List.copyOf(workspace.getParkedRuns())) {
            if (settleIfEnded(workspace, Run.of(parked)) == Settled.LOST) {
                return false;
            }
        }
        String runningId = workspace.getRunningDiscussionId();
        if (runningId == null || runningId.isEmpty()) {
            return true;
        }
        return settleIfEnded(workspace, Run.claimHolder(workspace)) == Settled.WRITTEN;
    }

    /** What {@link #settleIfEnded} did with one run. */
    private enum Settled {
        /** The run ended (or was reclaimed) and its writeback landed. */
        WRITTEN,
        /** The run is legitimately still in flight; nothing was written. */
        IN_FLIGHT,
        /** The writeback lost its settle race; this caller's copy is stale. */
        LOST
    }

    private Settled settleIfEnded(GroupWorkspace workspace, Run run) {
        GroupConversation gc;
        try {
            gc = conversationStore.read(run.discussionId());
        } catch (IResourceStore.ResourceNotFoundException e) {
            // Deleted — release the claim and return the pulled tasks; holding the
            // workspace hostage to a vanished discussion would stall every future fire.
            // But not while a leg of it still runs: deleting the document signals a
            // local leg without waiting for it, and a leg on another node stops only at
            // its next write. Returning its tasks now would let another run execute
            // them alongside it, so the claim is kept until the leg has stopped.
            if (legStillRunning(run.discussionId())) {
                return Settled.IN_FLIGHT;
            }
            LOGGER.warnf("Cadence discussion %s for group %s is gone — releasing the claim",
                    run.discussionId(), LogSanitizer.sanitize(workspace.getGroupId()));
            return written(writebackFailure(workspace, run, null, 0));
        } catch (Exception e) {
            // Unreadable is not gone: the discussion may still be running, and
            // returning its tasks to PENDING would let another run execute them
            // alongside it. The run keeps its claim -- past the TTL as well, because
            // releasing needs a read that shows the run has ended. Past the TTL it is
            // cancelled, so a live run stops; once it reads again it is CANCELLED and
            // written back the ordinary way. A document that never reads again is
            // released by deleting it (the not-found arm above), once no leg of it runs.
            if (pastTtl(run)) {
                LOGGER.warnf("Cadence discussion %s for group %s is unreadable (%s) past the %s claim TTL — cancelling it "
                        + "and keeping the claim until it reads as ended; delete the discussion to release it",
                        run.discussionId(), LogSanitizer.sanitize(workspace.getGroupId()), e.getClass().getSimpleName(),
                        claimTtl);
                cancelQuietly(run.discussionId());
            } else {
                LOGGER.warnf("Could not read cadence discussion %s for group %s (%s) — keeping the claim",
                        run.discussionId(), LogSanitizer.sanitize(workspace.getGroupId()), e.getClass().getSimpleName());
            }
            return Settled.IN_FLIGHT;
        }
        GroupConversationState endedAs = endedAs(gc);
        if (isEnded(endedAs) && legStillRunning(run.discussionId())) {
            return Settled.IN_FLIGHT;
        }
        return switch (endedAs) {
            // A lost settle race means another reconciler (or a fresh claim) got
            // there first — this caller must treat the workspace as busy and let
            // the next fire read fresh state.
            case COMPLETED -> written(writebackCompleted(workspace, run, gc, 0));
            // REJECTED belongs here, with the other terminal outcomes, and not in
            // the default arm: a human declining a cadence run's recommendation
            // ends it just as finally as a failure. Landing in `reclaimIfStale`
            // instead wedged the whole standing team -- the claim is held, every
            // later fire is skipped as "still running", and the pulled tasks stay
            // IN_PROGRESS on the backlog until claim-ttl (default PT24H) elapses,
            // or forever on a non-positive TTL. This is the only switch over the enum
            // in src/main with a default arm, and that arm would hide a state added
            // later: when
            // adding one, decide by hand which arm it belongs to.
            case FAILED, REJECTED, CANCELLED -> written(writebackFailure(workspace, run, gc, 0));
            // Closed before the close recorded the state it closed from (a document
            // closed by an older build): the run has ended -- close accepts only ended
            // states -- but how is unknown, so it is written back as a stop. Waiting
            // for the claim TTL instead, as the default arm would, wedged the team:
            // a cancel cannot move a CLOSED document, so the claim was never released.
            case CLOSED -> written(writebackFailure(workspace, run, gc, 0));
            // IN_PROGRESS, SYNTHESIZING, AWAITING_* — still running, unless the claim
            // has been held past its TTL. See reclaimIfStale.
            default -> reclaimIfStale(workspace, run, gc);
        };
    }

    private static Settled written(boolean won) {
        return won ? Settled.WRITTEN : Settled.LOST;
    }

    /**
     * Releases a claim held past {@link #claimTtl}, cancelling the discussion that
     * held it.
     * <p>
     * Without this a cadence discussion that pauses for an approval nobody gives
     * wedges its team permanently: the pause is not a terminal state, so writeback
     * never runs; the claim is never released; every subsequent fire is skipped as
     * "still running"; and the tasks that run pulled stay IN_PROGRESS on the
     * backlog. The default group HITL policy is {@code WAIT_INDEFINITELY}, so this
     * needs no unusual configuration to happen — one unapproved run is enough.
     * <p>
     * The discussion is cancelled before the claim is released, so a run cannot
     * keep spending against a budget nobody is tracking any more, and its tasks go
     * back to PENDING through the ordinary failure writeback rather than a bespoke
     * path. A parked run is measured from its original claim, the same way.
     */
    private Settled reclaimIfStale(GroupWorkspace workspace, Run run, GroupConversation gc) {
        if (!pastTtl(run)) {
            return Settled.IN_FLIGHT;
        }
        Instant claimedAt = run.claimedAt();

        LOGGER.warnf("Cadence claim on group %s has been held since %s (past the %s TTL) by %sdiscussion %s in state %s — "
                + "cancelling it and releasing the claim so the team's cadences can fire again",
                LogSanitizer.sanitize(workspace.getGroupId()), claimedAt, claimTtl, run.parked() ? "parked " : "",
                gc.getId(), gc.getState());
        cancelQuietly(gc.getId());
        // Write back from what the discussion is AFTER the cancel, never from the
        // snapshot read before it. A cancel only ends a discussion no leg is running:
        // the stored state is compare-and-set to CANCELLED. If an approval resumed the
        // pause between that read and the cancel, the cancel merely signals the live
        // leg, which goes on finishing tasks in its own copy -- a writeback from the
        // stale snapshot would return those tasks to PENDING and the next fire would
        // run them again. So the claim stays held until the discussion has really
        // ended, and the run is then settled from its final task list.
        GroupConversation after;
        try {
            after = conversationStore.read(gc.getId());
        } catch (Exception e) {
            // Retried at the next fire: a discussion that is really gone takes the
            // vanished-discussion path in settleIfEnded then.
            LOGGER.warnf("Could not re-read cadence discussion %s after cancelling it (%s) — keeping the claim",
                    gc.getId(), e.getClass().getSimpleName());
            return Settled.IN_FLIGHT;
        }
        if (!isEnded(endedAs(after))) {
            LOGGER.infof("Cadence discussion %s is still running after the cancel (state %s) — keeping the claim "
                    + "until it ends, so its writeback sees the tasks it finished", gc.getId(), after.getState());
            return Settled.IN_FLIGHT;
        }
        if (legStillRunning(gc.getId())) {
            // The cancel reached the database but not the leg -- its node did not
            // answer. The stored CANCELLED fences the leg's next write, but the work
            // it has in flight, and its side effects, go on until it stops.
            return Settled.IN_FLIGHT;
        }
        // The ordinary writeback for the state the run ended in, by the same rules as
        // any other ended run: a graceful cancel lets the current phase finish, so a
        // run can still end COMPLETED; a person can still have rejected it, and a
        // rejection at a PHASE pause keeps that rule rather than counting as a stop.
        boolean won = endedAs(after) == GroupConversationState.COMPLETED
                ? writebackCompleted(workspace, run, after, 0)
                : writebackFailure(workspace, run, after, 0);
        if (won) {
            // Counted only when THIS caller released the claim; a lost settle race
            // means another reconciler did, and it is not a reclaim of ours.
            cadenceClaimsReclaimed.increment();
        }
        return written(won);
    }

    /**
     * Whether {@code run}'s claim is older than {@link #claimTtl}. Never for a
     * non-positive TTL (reclaiming disabled) or a missing stamp: a workspace
     * written before the stamp existed gets one on its next claim, not a guessed
     * expiry.
     */
    private boolean pastTtl(Run run) {
        if (claimTtl == null || claimTtl.isZero() || claimTtl.isNegative() || run.claimedAt() == null) {
            return false;
        }
        return !Instant.now().isBefore(run.claimedAt().plus(claimTtl));
    }

    /**
     * Whether a leg of {@code discussionId} may still be running although the
     * stored state says it ended. A stored terminal state does not prove it: a
     * cancel that could not reach the node running the leg ends the document while
     * the leg finishes what it has in flight. Handing the run's tasks to another
     * run before that leg stops would run them twice, so the claim is kept until it
     * has.
     */
    private boolean legStillRunning(String discussionId) {
        if (!groupConversationService.isDiscussionLegRunning(discussionId)) {
            return false;
        }
        LOGGER.infof("Cadence discussion %s reads as ended but a leg of it is still running — keeping the claim "
                + "until that leg stops", discussionId);
        return true;
    }

    /**
     * States a discussion does not leave (stored): no further phase starts.
     * {@code CLOSED} is one: close accepts only the other four.
     */
    private static boolean isEnded(GroupConversationState state) {
        return state == GroupConversationState.COMPLETED || state == GroupConversationState.FAILED
                || state == GroupConversationState.REJECTED || state == GroupConversationState.CANCELLED
                || state == GroupConversationState.CLOSED;
    }

    /**
     * The state {@code gc}'s run ended in, as the writeback reads it: for a
     * {@code CLOSED} discussion the state it was closed from, because a close after
     * the run ended says nothing about how it ended. A {@code CLOSED} document
     * without that record (closed by an older build) stays {@code CLOSED}.
     */
    static GroupConversationState endedAs(GroupConversation gc) {
        GroupConversationState state = gc.getState();
        if (state == GroupConversationState.CLOSED && gc.getClosedFromState() != null) {
            return gc.getClosedFromState();
        }
        return state;
    }

    /**
     * Writeback for a COMPLETED cadence discussion: match every pulled backlog task
     * against the discussion's task list by subject — VERIFIED outcomes stay
     * VERIFIED on the backlog (and credit the assignee's stats); anything else
     * returns to PENDING with the reviewer feedback kept for it
     * ({@link GroupWorkspace#getBacklogFeedback}, with who wrote it), which the
     * next run quotes after the description: the cross-run retry loop.
     * <p>
     * With {@code hitlConfig.approvalCompletesBacklogTask} on, a third outcome
     * stays done: a task a person approved at a TASK gate. It lands COMPLETED (not
     * VERIFIED — nobody verified it) with the approved, possibly edited, result,
     * and is counted in {@code tasksApproved}. Without this, a team gated by a
     * human instead of a VERIFY phase re-ran every approved task on its next run.
     */
    boolean writebackCompleted(GroupWorkspace workspace, GroupConversation gc) {
        return writebackCompleted(workspace, Run.claimHolder(workspace), gc, 0);
    }

    private boolean writebackCompleted(GroupWorkspace workspace, Run run, GroupConversation gc, int attempt) {
        SharedTaskList discussionTasks = gc.getTaskList();
        HitlConfig hitl = run.pulledTaskIds().isEmpty() ? null : hitlConfig(workspace.getGroupId());
        boolean approvalCountsAsDone = hitl != null && hitl.isApprovalCompletesBacklogTask();
        // Feedback of a task that left the backlog has nothing left to retry.
        workspace.retainBacklogFeedback(taskId -> workspace.getBacklog().findById(taskId) != null);
        for (String pulledId : run.pulledTaskIds()) {
            TaskItem backlogTask = workspace.getBacklog().findById(pulledId);
            if (backlogTask == null) {
                continue;
            }
            TaskItem outcome = outcomeOf(discussionTasks, backlogTask);
            if (writeBackIfDone(workspace, gc, backlogTask, discussionTasks, outcome, approvalCountsAsDone)) {
                continue;
            }
            // The feedback is kept as the group's records count it (text that does not
            // verify for a member that requires peer verification is withheld, not
            // laundered) and with who wrote it, apart from the description: the next
            // run's readers may verify where these did not, and it is checked again
            // for them when it is quoted (descriptionsForRun).
            RecordedFeedback recorded = outcome != null ? groupConversationService.recordedFeedback(gc, outcome) : null;
            workspace.addBacklogFeedback(recorded != null
                    ? new BacklogFeedback(backlogTask.id(), gc.getId(), feedbackSlice(recorded.text()), recorded.authorAgentId(),
                            recorded.verified(), recorded.authorKeyVersion())
                    : new BacklogFeedback(backlogTask.id(), gc.getId(), "not completed this run", null, true));
            workspace.getBacklog().updateTask(new TaskItem(backlogTask.id(), backlogTask.subject(),
                    backlogTask.description(),
                    TaskStatus.PENDING, null, null, backlogTask.dependsOnIds(), null, null, false,
                    backlogTask.priority(), backlogTask.createdAt(), null, backlogTask.createdByAgentId(),
                    backlogTask.bet(), backlogTask.attachments()).taintedBy(gc.getOrigin()));
            if (outcome != null && outcome.assignedAgentId() != null) {
                memberStats(workspace, outcome.assignedAgentId()).setTasksFailed(
                        memberStats(workspace, outcome.assignedAgentId()).getTasksFailed() + 1);
            }
        }
        return settle(workspace, run, gc, attempt, fresh -> {
            Run freshRun = run.in(fresh);
            return freshRun != null && writebackCompleted(fresh, freshRun, gc, attempt + 1);
        });
    }

    /** The discussion task a pulled backlog task became — matched by subject. */
    private static TaskItem outcomeOf(SharedTaskList discussionTasks, TaskItem backlogTask) {
        return discussionTasks == null
                ? null
                : discussionTasks.getTasks().stream()
                        .filter(t -> backlogTask.subject().equals(t.subject()))
                        .findFirst().orElse(null);
    }

    /**
     * Writes {@code backlogTask} back as done when its discussion outcome is: a
     * VERIFIED outcome stays VERIFIED; with {@code approvalCountsAsDone}, an
     * outcome a person approved lands COMPLETED. Credits the metrics either way.
     *
     * @return {@code true} if the task was written back as done
     */
    private boolean writeBackIfDone(GroupWorkspace workspace, GroupConversation gc, TaskItem backlogTask, SharedTaskList discussionTasks,
                                    TaskItem outcome, boolean approvalCountsAsDone) {
        if (outcome != null && outcome.verified()) {
            workspace.getBacklog().updateTask(new TaskItem(backlogTask.id(), backlogTask.subject(),
                    backlogTask.description(), TaskStatus.VERIFIED, outcome.assignedAgentId(),
                    outcome.assignedDisplayName(), backlogTask.dependsOnIds(), outcome.result(),
                    outcome.verificationNote(), true, backlogTask.priority(), backlogTask.createdAt(),
                    Instant.now(), backlogTask.createdByAgentId(), backlogTask.bet(), backlogTask.attachments()).taintedBy(gc.getOrigin()));
            workspace.retainBacklogFeedback(taskId -> !taskId.equals(backlogTask.id()));
            workspace.getMetrics().setTasksVerified(workspace.getMetrics().getTasksVerified() + 1);
            if (outcome.assignedAgentId() != null) {
                memberStats(workspace, outcome.assignedAgentId()).setTasksVerified(
                        memberStats(workspace, outcome.assignedAgentId()).getTasksVerified() + 1);
            }
            return true;
        }
        if (approvalCountsAsDone && approvedByPerson(discussionTasks, outcome)) {
            // outcome.result() is the approver's edit when there was one
            // (approveTaskWithEditedResult stores it in place of the agent's).
            workspace.getBacklog().updateTask(new TaskItem(backlogTask.id(), backlogTask.subject(),
                    backlogTask.description(), TaskStatus.COMPLETED, outcome.assignedAgentId(),
                    outcome.assignedDisplayName(), backlogTask.dependsOnIds(), outcome.result(),
                    outcome.verificationNote(), false, backlogTask.priority(), backlogTask.createdAt(),
                    Instant.now(), backlogTask.createdByAgentId(), backlogTask.bet(), backlogTask.attachments()).taintedBy(gc.getOrigin()));
            workspace.retainBacklogFeedback(taskId -> !taskId.equals(backlogTask.id()));
            workspace.getMetrics().setTasksApproved(workspace.getMetrics().getTasksApproved() + 1);
            if (outcome.assignedAgentId() != null) {
                memberStats(workspace, outcome.assignedAgentId()).setTasksApproved(
                        memberStats(workspace, outcome.assignedAgentId()).getTasksApproved() + 1);
            }
            return true;
        }
        return false;
    }

    /**
     * Whether {@code outcome} completed through an approval a person gave: status
     * COMPLETED (a later VERIFY that failed it leaves it FAILED) and an approval on
     * record whose decider is not a {@code system:*} actor. A task that completed
     * in an ungated phase has no approval on record; a timeout auto-approval is a
     * decision nobody made, the same line the earned-autonomy evidence draws.
     */
    static boolean approvedByPerson(SharedTaskList discussionTasks, TaskItem outcome) {
        if (outcome == null || discussionTasks == null || outcome.status() != TaskStatus.COMPLETED) {
            return false;
        }
        TaskApproval approval = discussionTasks.approvalOf(outcome.id());
        return approval != null && approval.byPerson();
    }

    /**
     * The group's {@code hitlConfig}, read from its current version, or
     * {@code null} — no store, no group, no HITL config, or unreadable. Unreadable
     * is logged: every switch on it then reads as its default for this writeback or
     * fire.
     */
    private HitlConfig hitlConfig(String groupId) {
        if (groupStore == null || groupId == null) {
            return null;
        }
        try {
            var resourceId = groupStore.getCurrentResourceId(groupId);
            if (resourceId == null) {
                return null;
            }
            AgentGroupConfiguration config = groupStore.read(groupId, resourceId.getVersion());
            return config != null ? config.getHitlConfig() : null;
        } catch (Exception e) {
            LOGGER.warnf("Cadence run for group %s could not read the group's hitlConfig (%s) — its cadence switches "
                    + "(approvalCompletesBacklogTask, maxPausedCadenceRuns, stoppedRunKeepsFinishedTasks) read as "
                    + "their defaults this time", LogSanitizer.sanitize(groupId), e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * {@code hitlConfig.maxPausedCadenceRuns}, clamped; {@code 0} = parking off.
     */
    private int maxPausedCadenceRuns(String groupId) {
        HitlConfig hitl = hitlConfig(groupId);
        Integer max = hitl != null ? hitl.getMaxPausedCadenceRuns() : null;
        return max == null ? 0 : Math.clamp(max, 0, HitlConfig.MAX_PAUSED_CADENCE_RUNS);
    }

    /**
     * Writeback for a FAILED/CANCELLED/REJECTED (or vanished) discussion: every
     * pulled task returns to PENDING untouched — the work simply did not happen.
     * <p>
     * With {@code hitlConfig.stoppedRunKeepsFinishedTasks} on, the tasks the run
     * did finish are written back as done first, by the completed-run rule (see
     * {@link #keepsFinishedTasks}); only the rest return to PENDING.
     */
    boolean writebackFailure(GroupWorkspace workspace, GroupConversation gc) {
        return writebackFailure(workspace, Run.claimHolder(workspace), gc, 0);
    }

    private boolean writebackFailure(GroupWorkspace workspace, Run run, GroupConversation gc, int attempt) {
        boolean keepFinished = false;
        boolean approvalCountsAsDone = false;
        if (gc != null && !run.pulledTaskIds().isEmpty() && keepsFinishedTasks(gc)) {
            HitlConfig hitl = hitlConfig(workspace.getGroupId());
            keepFinished = hitl != null && hitl.isStoppedRunKeepsFinishedTasks();
            approvalCountsAsDone = keepFinished && hitl.isApprovalCompletesBacklogTask();
        }
        SharedTaskList discussionTasks = gc != null ? gc.getTaskList() : null;
        for (String pulledId : run.pulledTaskIds()) {
            TaskItem backlogTask = workspace.getBacklog().findById(pulledId);
            if (backlogTask == null || backlogTask.status() == TaskStatus.VERIFIED) {
                continue;
            }
            if (keepFinished && writeBackIfDone(workspace, gc, backlogTask, discussionTasks,
                    outcomeOf(discussionTasks, backlogTask), approvalCountsAsDone)) {
                continue;
            }
            workspace.getBacklog().updateTask(withStatus(backlogTask, TaskStatus.PENDING));
        }
        return settle(workspace, run, gc, attempt, fresh -> {
            Run freshRun = run.in(fresh);
            return freshRun != null && writebackFailure(fresh, freshRun, gc, attempt + 1);
        });
    }

    /**
     * Which stopped runs {@code stoppedRunKeepsFinishedTasks} applies to: every
     * stop nobody decided against the work — a failure, a cancel (an ABORT timeout,
     * a person's cancel, a claim-TTL reclaim, which is written back from the
     * CANCELLED state it ends in — and a rejection at a TASK pause, which is a
     * decision about the undecided tasks only (an AUTO_REJECT timeout, or a
     * person's phase-level "reject" while tasks waited). A rejection at a PHASE
     * pause is not: the person declined the phase's whole output. Nor is a stop of
     * a discussion that lost its email approval gate: nothing of it is kept, and
     * its timeout cancels even where it was set to reject.
     */
    static boolean keepsFinishedTasks(GroupConversation gc) {
        if (gc.hasLostEmailGate()) {
            return false;
        }
        return switch (endedAs(gc)) {
            case FAILED, CANCELLED -> true;
            case REJECTED -> gc.getHitlPauseType() == HitlPauseType.TASK;
            default -> false;
        };
    }

    /**
     * @return {@code true} if THIS caller's writeback won — the persisted claim
     *         still named the discussion being settled. {@code false} means a
     *         concurrent reconcile (schedule fire on another pod, or the REST
     *         read-repair) settled it first, or a new run already claimed the
     *         workspace; either way this caller's mutations are stale and MUST die
     *         unwritten — an unconditional write here clobbered a live claim,
     *         orphaning its discussion's outcomes (final-review finding).
     */
    private boolean settle(GroupWorkspace workspace, Run run, GroupConversation gc, int attempt,
                           Predicate<GroupWorkspace> redoOnFresh) {
        var metrics = workspace.getMetrics();
        metrics.setDiscussions(metrics.getDiscussions() + 1);
        metrics.setLastRunAt(Instant.now());
        if (gc != null) {
            metrics.setTotalCost(metrics.getTotalCost() + gc.getTotalCost());
        }
        if (run.parked()) {
            List<ParkedRun> remaining = new ArrayList<>(workspace.getParkedRuns());
            remaining.removeIf(p -> run.discussionId().equals(p.discussionId()));
            workspace.setParkedRuns(remaining);
        } else {
            workspace.setRunningDiscussionId(GroupWorkspace.NO_RUNNING_DISCUSSION);
            workspace.setClaimedAt(null);
            workspace.setPulledTaskIds(List.of());
        }
        String settledDiscussionId = run.discussionId();
        try {
            if (!workspaceStore.casRunningDiscussion(workspace)) {
                // H14c: the write is revision-checked, so it also loses to an
                // unrelated write (a backlog add, a cadence edit). If the fresh
                // document still records this run, nobody settled it — redo the
                // writeback on the fresh copy instead of dropping it.
                if (attempt + 1 < MAX_WRITE_ATTEMPTS && settledDiscussionId != null && !settledDiscussionId.isEmpty()) {
                    GroupWorkspace fresh = workspaceStore.find(workspace.getGroupId());
                    if (fresh != null && run.in(fresh) != null) {
                        return redoOnFresh.test(fresh);
                    }
                }
                LOGGER.infof("Cadence writeback for group %s lost the settle race on discussion %s — another "
                        + "reconciler settled it (or a new run claimed the workspace); dropping stale mutations",
                        LogSanitizer.sanitize(workspace.getGroupId()), settledDiscussionId);
                return false;
            }
            cadenceWritebacks.increment();
            return true;
        } catch (Exception e) {
            LOGGER.errorf(e, "Failed to persist cadence writeback for group %s",
                    LogSanitizer.sanitize(workspace.getGroupId()));
            return false;
        }
    }

    private MemberStats memberStats(GroupWorkspace workspace, String agentId) {
        return workspace.getMetrics().getPerMemberStats().computeIfAbsent(agentId, k -> new MemberStats());
    }

    /** One failed run's feedback slice — enough context, never a whole turn. */
    static final int MAX_FEEDBACK_CHARS = 500;

    /** One quoted feedback line: the run it came from, then its capped slice. */
    static String feedbackLine(String runId, String feedback) {
        return "\n[Cadence run " + runId + "] " + feedbackSlice(feedback);
    }

    /**
     * The task's description followed by the quoted feedback lines (oldest first),
     * within the shared task-description ceiling. The description is never cut to
     * make room: the room it takes is reserved first, and the OLDEST feedback lines
     * are dropped until the rest fits. A trailing note counts what was withheld as
     * unverified.
     */
    static String composeDescription(String description, List<String> feedbackLines, int withheld) {
        String base = description != null ? description : "";
        String withheldNote = withheld > 0 ? "\n(" + withheld + " earlier cadence feedback item(s) withheld: not verified)" : "";
        int budget = SharedTaskList.MAX_AGENT_TASK_DESCRIPTION_LENGTH - base.length() - withheldNote.length();
        int first = feedbackLines.size();
        int used = 0;
        while (first > 0 && used + feedbackLines.get(first - 1).length() <= budget) {
            used += feedbackLines.get(first - 1).length();
            first--;
        }
        StringBuilder out = new StringBuilder(base);
        for (int i = first; i < feedbackLines.size(); i++) {
            out.append(feedbackLines.get(i));
        }
        return out.append(withheldNote).toString();
    }

    private static String feedbackSlice(String feedback) {
        return feedback.length() <= MAX_FEEDBACK_CHARS ? feedback : feedback.substring(0, MAX_FEEDBACK_CHARS) + "…";
    }

    /**
     * Each pulled task's description as this run shows it, by task id: the
     * description, then the retry feedback earlier runs left, oldest first, each
     * item only if the group's records may quote it as the readers stand now
     * ({@link GroupConversationService#recordsTrustFeedback}). Feedback an agent
     * wrote while no reader verified, or whose author no longer signs verifiably,
     * is not quoted to a run whose readers verify; it is counted as withheld, as
     * the negotiation table counts concessions. Feedback no agent wrote is quoted.
     * Feedback a workspace written before {@link BacklogFeedback} existed appended
     * to the description stays part of it.
     */
    private Map<String, String> descriptionsForRun(GroupWorkspace workspace, List<TaskItem> pulled) {
        Map<String, Boolean> trusted = new HashMap<>();
        Map<String, String> descriptions = new HashMap<>();
        for (TaskItem task : pulled) {
            List<String> lines = new ArrayList<>();
            int withheld = 0;
            for (BacklogFeedback feedback : workspace.feedbackFor(task.id())) {
                boolean quoted = feedback.authorAgentId() == null || trusted.computeIfAbsent(
                        feedback.authorAgentId() + (feedback.verified() ? "|verified" : "|unchecked") + "|v" + feedback.authorKeyVersion(),
                        key -> groupConversationService.recordsTrustFeedback(workspace.getGroupId(), feedback.authorAgentId(),
                                feedback.verified(), feedback.authorKeyVersion()));
                if (quoted && feedback.text() != null) {
                    lines.add(feedbackLine(feedback.runId(), feedback.text()));
                } else if (!quoted) {
                    withheld++;
                }
            }
            String description = composeDescription(task.description(), lines, withheld);
            descriptions.put(task.id(), description);
        }
        return descriptions;
    }

    private static TaskItem withStatus(TaskItem task, TaskStatus status) {
        return new TaskItem(task.id(), task.subject(), task.description(), status, task.assignedAgentId(),
                task.assignedDisplayName(), task.dependsOnIds(), task.result(), task.verificationNote(),
                task.verified(), task.priority(), task.createdAt(), task.completedAt(), task.createdByAgentId(), task.bet(), task.origin(),
                task.attachments());
    }

    /**
     * Pulled backlog items as a runtime task plan. Dependencies are dropped on
     * purpose: {@code findExecutableTasks} already guaranteed every pulled task's
     * dependencies are met, and backlog ids mean nothing inside the discussion. The
     * agent that filed an item (a handoff) stays its creator, so the run shows it
     * to a member that requires peer verification as it shows a task filed with the
     * task tool, not as configured text.
     */
    /**
     * The taint of a run that works {@code pulled}: {@code TurnOrigin#EMAIL} when
     * any of them carries it, otherwise {@code null}.
     */
    static String originOf(List<TaskItem> pulled) {
        String origin = null;
        for (TaskItem task : pulled) {
            origin = TurnOrigin.combine(origin, task.origin());
        }
        return origin;
    }

    private static List<TaskDefinition> toTaskDefinitions(List<TaskItem> pulled, Map<String, String> descriptions) {
        List<TaskDefinition> defs = new ArrayList<>(pulled.size());
        for (TaskItem task : pulled) {
            defs.add(new TaskDefinition(task.subject(), descriptions.get(task.id()), "ALL", List.of(), task.priority(), null,
                    task.createdByAgentId()));
        }
        return defs;
    }

    /**
     * Whether group {@code groupId}'s records take the backlog tasks agent
     * {@code agentId} handed off as that agent's, so this fire may pull them. A
     * task held back stays {@code PENDING} on the backlog, so each fire that leaves
     * one logs it; a fire it leaves with nothing to run also gives the reason in
     * the fire history ({@link #heldHandoffsReason}).
     */
    private boolean trustsHandoffsOf(String groupId, String cadenceId, String agentId) {
        boolean trusted = groupConversationService.recordsTrustAgentText(groupId, agentId);
        if (!trusted) {
            LOGGER.infof("Cadence %s for group %s leaves the backlog tasks agent '%s' handed off waiting: a reader of the group "
                    + "requires peer verification (or the group could not be read) and that agent does not sign verifiably",
                    LogSanitizer.sanitize(cadenceId), LogSanitizer.sanitize(groupId), LogSanitizer.sanitize(agentId));
        }
        return trusted;
    }

    /**
     * Why a fire left with only held handoffs runs nothing. The tasks are
     * {@code PENDING} with their dependencies met, so the backlog shows them as
     * work to do; the fire history is where this says otherwise, and how to free
     * them. It names the agents, never the tasks' text, which is theirs and
     * unverified.
     */
    private static String heldHandoffsReason(List<TaskItem> held) {
        String agents = held.stream().map(TaskItem::createdByAgentId).distinct().collect(Collectors.joining(", "));
        return held.size() + " handed-off backlog task(s) wait unpulled: a reader of this team requires peer verification (or the team "
                + "could not be read) and the agent(s) that filed them (" + agents + ") do not sign verifiably. Give the agent a signing key "
                + "again (or turn its signing back on), or delete the task and file it again.";
    }

    /**
     * The discussion question: the cadence's Qute template rendered over a compact
     * backlog summary, or a plain default. A template failure degrades to the
     * default — a cadence must not stop pulling work because its prose template
     * broke.
     */
    private String renderQuestion(Cadence cadence, GroupWorkspace workspace, List<TaskItem> pulled, Map<String, String> descriptions) {
        StringBuilder summary = new StringBuilder("Work the following backlog tasks:\n");
        for (TaskItem task : pulled) {
            summary.append("- ").append(HandoffLineage.promptPrefix(task, workspace)).append(task.subject());
            String description = descriptions.get(task.id());
            if (description != null && !description.isBlank()) {
                summary.append(": ").append(description);
            }
            summary.append('\n');
        }
        if (cadence.inputTemplate() == null || cadence.inputTemplate().isBlank()) {
            return summary.toString();
        }
        try {
            return templatingEngine.processTemplate(cadence.inputTemplate(), Map.of(
                    "backlogSummary", summary.toString(),
                    "groupId", workspace.getGroupId(),
                    "taskCount", pulled.size()));
        } catch (Exception e) {
            LOGGER.warnf("Cadence %s input template failed to render (%s) — using the plain backlog summary",
                    LogSanitizer.sanitize(cadence.cadenceId()), LogSanitizer.sanitize(e.getMessage()));
            return summary.toString();
        }
    }

    private void cancelQuietly(String discussionId) {
        try {
            // Explicitly graceful: the stale-claim reclaim stops a run that did real
            // work, and lets its current phase finish. (A lost claim no longer
            // cancels anything — the run it prepared never launched; see
            // processScheduledFire.)
            groupConversationService.cancelDiscussion(discussionId, ControlSignal.CANCEL_GRACEFUL);
        } catch (Exception e) {
            LOGGER.warnf("Could not cancel discussion %s after an expired cadence claim: %s", discussionId, e.getMessage());
        }
    }
}
