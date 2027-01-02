/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import ai.labs.eddi.engine.alerts.AlertMaintenanceService;
import ai.labs.eddi.engine.alerts.AlertSchedules;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointSchedules;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointService;
import ai.labs.eddi.engine.documents.job.DocumentJobSchedules;
import ai.labs.eddi.engine.documents.job.DocumentJobSweeper;
import ai.labs.eddi.engine.documents.library.DocumentLibraryReaper;
import ai.labs.eddi.engine.documents.library.DocumentLibrarySchedules;
import ai.labs.eddi.engine.health.HealthRollupService;
import ai.labs.eddi.engine.health.HealthSchedules;
import ai.labs.eddi.engine.hitl.oversight.autonomy.HitlAutonomyMaintenanceService;
import ai.labs.eddi.engine.hitl.oversight.autonomy.HitlAutonomySchedules;
import ai.labs.eddi.engine.agenttests.AgentTestConversations;
import ai.labs.eddi.engine.schedule.ScheduleOwnerScope;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.directory.DirectoryUser;
import ai.labs.eddi.engine.security.spaces.directory.UserDirectory;
import ai.labs.eddi.engine.userevents.UserEvent;
import ai.labs.eddi.engine.userevents.UserEventAudience;
import ai.labs.eddi.engine.userevents.UserEventPublisher;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.IngestionReport;
import ai.labs.eddi.modules.ingestion.RagIngestionSchedules;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.TriggerType;
import ai.labs.eddi.engine.schedule.model.ScheduleFireLog;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.ClientContextGuard;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.security.TurnToolCeiling;
import ai.labs.eddi.integrations.email.EmailMailboxPoller;
import ai.labs.eddi.integrations.email.EmailPollSchedules;
import ai.labs.eddi.integrations.watch.WatchPollSchedules;
import ai.labs.eddi.integrations.watch.WatchPoller;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.continuation.ContinuationFireHandler;
import ai.labs.eddi.engine.continuation.ConversationContinuations;
import ai.labs.eddi.engine.hitl.HitlSchedules;
import ai.labs.eddi.engine.internal.HitlTimeoutHandler;
import ai.labs.eddi.engine.internal.TurnIdempotencyService;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.model.TurnError;
import ai.labs.eddi.modules.llm.tools.ToolCostTracker;
import ai.labs.eddi.modules.llm.tools.impl.FollowUpTools;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.concurrent.TimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Executes a scheduled fire by resolving the conversation strategy and calling
 * {@link IConversationService#say}.
 * <p>
 * These schedule kinds are recognised by their metadata and bypass the
 * strategy-based conversation path:
 * <ul>
 * <li>{@code hitlType=hitl_timeout} — HITL approval deadlines
 * ({@code HitlTimeoutHandler})</li>
 * <li>{@code dreamType=dream_consolidation} — background user-memory
 * maintenance ({@link DreamService})</li>
 * <li>{@code alertType=alert_maintenance} — alert delivery retries, digests and
 * retention ({@link AlertMaintenanceService})</li>
 * <li>{@code healthType=rollup} — the Agent Health daily rollup
 * ({@link HealthRollupService})</li>
 * <li>{@code continuationType=conversation_continuation} — the next turn of a
 * self-continuing conversation ({@link ContinuationFireHandler}); a turn, but
 * one whose input, identity and once-only check are the engine's, not a
 * schedule's</li>
 * <li>{@code hitlAutonomyType=maintenance} — HITL oversight maintenance (sample
 * expiry, earned-autonomy evaluation, retention)</li>
 * <li>{@code documentJobType=sweeper} — the document job sweeper: stale jobs
 * re-queued, queued ones claimed ({@link DocumentJobSweeper})</li>
 * <li>{@code documentLibraryType=reaper} — the personal library's retention and
 * soft-delete purge ({@link DocumentLibraryReaper})</li>
 * <li>{@code emailPoll=true} — a mailbox poll of an email channel
 * integration</li>
 * <li>{@code ragIngestion=true} — a crawl of a knowledge base's source</li>
 * <li>{@code teamCadenceType=team_cadence} — a backlog pull into a group
 * discussion ({@link TeamCadenceService})</li>
 * <li>{@code lessonType=lesson_consolidation} — a team's retro-lesson
 * consolidation ({@link LessonConsolidationService})</li>
 * </ul>
 * All of them still run under the poller's cluster-wide claim, lease,
 * retry/backoff and fire-log machinery.
 * <p>
 * All existing guards apply automatically:
 * <ul>
 * <li>{@code TenantQuotaService} — API call and cost quotas</li>
 * <li>{@code AuditLedgerService} — HMAC-SHA256 audit trail</li>
 * <li>{@code IConversationCoordinator} — ordered processing</li>
 * </ul>
 *
 * @author ginccc
 * @since 6.0.0
 */
@ApplicationScoped
public class ScheduleFireExecutor {

    private static final Logger LOGGER = Logger.getLogger(ScheduleFireExecutor.class);

    private static final Duration DEFAULT_FIRE_TIMEOUT = Duration.ofMinutes(5);

    @Inject
    IConversationService conversationService;

    @Inject
    IScheduleStore scheduleStore;

    @Inject
    HitlTimeoutHandler hitlTimeoutHandler;

    @Inject
    DreamService dreamService;

    @Inject
    TeamCadenceService teamCadenceService;

    @Inject
    LessonConsolidationService lessonConsolidationService;

    @Inject
    AlertMaintenanceService alertMaintenanceService;

    @Inject
    HitlAutonomyMaintenanceService hitlAutonomyMaintenanceService;

    @Inject
    AuditCheckpointService auditCheckpointService;

    @Inject
    HealthRollupService healthRollupService;

    @Inject
    DocumentJobSweeper documentJobSweeper;

    @Inject
    DocumentLibraryReaper documentLibraryReaper;

    @Inject
    ContinuationFireHandler continuationFireHandler;

    @Inject
    RagSourceIngestionService ragSourceIngestionService;

    @Inject
    ToolCostTracker toolCostTracker;

    /**
     * Polls an email integration's mailbox; null only in unit tests that never fire
     * one.
     */
    @Inject
    EmailMailboxPoller emailMailboxPoller;

    /**
     * Polls a source watch; null only in unit tests that never fire one.
     */
    @Inject
    WatchPoller watchPoller;

    /**
     * Re-checks, on every agent fire, that the schedule's creator may still use the
     * agent. Null only in unit tests that do not exercise the check.
     */
    @Inject
    ResourceAccessGuard resourceAccessGuard;

    /**
     * The freshest server-side record of the creator's teams, used to narrow the
     * create-time snapshot — see {@link #currentCreatorTeams}. Null only in unit
     * tests that do not exercise it.
     */
    @Inject
    UserDirectory userDirectory;

    /**
     * How long a single conversation fire may take before it is abandoned as
     * failed.
     * <p>
     * Defaults to the same 5 minutes the hard-coded constant used. The poller
     * bounds every fire (Dream, ingestion and cadence included) by the same
     * property, and keeps {@code eddi.schedule.lease-timeout} strictly longer so a
     * running fire's claim cannot be stolen.
     */
    @ConfigProperty(name = "eddi.schedule.fire-timeout", defaultValue = "5m")
    Duration fireTimeout = DEFAULT_FIRE_TIMEOUT;

    @Inject
    IConversationMemoryStore conversationMemoryStore;

    /**
     * To recognise a skipped retry whose turn had in fact committed. May be
     * {@code null} in unit tests.
     */
    @Inject
    TurnIdempotencyService turnIdempotency;

    /**
     * Announces finished and failed runs on the owner's event stream.
     * Field-injected like the rest; {@code null} in tests that build this class by
     * hand.
     */
    @Inject
    UserEventPublisher userEventPublisher;

    /**
     * Steps after which a {@code conversationStrategy=persistent} schedule rolls
     * over to a fresh conversation. {@code 0} (the default) disables the rollover.
     * <p>
     * A persistent heartbeat appends a step on every fire, forever, to one
     * conversation document, and nothing bounds that document: past MongoDB's 16 MB
     * limit every write of the conversation fails and every fire is lost. A
     * rollover ends the old conversation (its full history stays readable — nothing
     * is trimmed) and starts a new one, carrying over the
     * {@code conversation}-scoped properties. {@code longTerm} properties need no
     * carrying, they live in user memory; the LLM's conversation history does NOT
     * carry over. It is opt-in because that reset is visible to an agent that
     * relies on its history, and a rollover only happens while the conversation is
     * idle (READY, ERROR, EXECUTION_INTERRUPTED) — never over a pending approval or
     * a running turn.
     * <p>
     * While it is off, a persistent conversation that passes
     * {@link #PERSISTENT_CONVERSATION_WARN_STEPS} is reported once at WARN.
     */
    @ConfigProperty(name = "eddi.schedule.persistent-conversation-max-steps", defaultValue = "0")
    int persistentConversationMaxSteps = 0;

    /**
     * Size at which a persistent conversation is reported (once) while the rollover
     * is disabled — far enough below 16 MB for a heartbeat storing a few KB a turn.
     */
    static final int PERSISTENT_CONVERSATION_WARN_STEPS = 1000;

    /** Conversations already reported as oversized, so each is reported once. */
    private final Set<String> reportedOversizedConversations = ConcurrentHashMap.newKeySet();

    /**
     * States a persistent conversation may be rolled over from: nothing is running
     * or pending.
     */
    private static final Set<ConversationState> ROLLOVER_STATES = EnumSet.of(ConversationState.READY, ConversationState.ERROR,
            ConversationState.EXECUTION_INTERRUPTED);

    /**
     * Execute a schedule fire. Returns the fire log entry.
     *
     * @param schedule
     *            the schedule to fire
     * @param instanceId
     *            this cluster instance's ID
     * @param attemptNumber
     *            which retry attempt (1-based), passed by caller to avoid stale
     *            snapshot issues
     * @return the completed fire log
     */
    public ScheduleFireLog fire(ScheduleConfiguration schedule, String instanceId, int attemptNumber) {
        // A schedule a tainted turn created or changed carries the origin taint (email
        // plan v3 §5.3), and so does all its fire does — every branch, the team cadence
        // discussion and the conversation strategies alike — on top of whatever taint
        // the thread already has (a manual fire from a tainted request).
        String origin = TurnOrigin.fromMetadata(schedule.getMetadata());
        // So does the withholding of the turn that booked a check-back.
        try (CallerIdentityContext.WithheldBinding withheldBinding = CallerIdentityContext.withholdIf(FollowUpTools.bookedWithheld(schedule))) {
            if (origin == null) {
                return fireBound(schedule, instanceId, attemptNumber);
            }
            return TurnOrigin.callWith(origin, () -> fireBound(schedule, instanceId, attemptNumber));
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            // fireBound records every failure as a fire log; nothing checked escapes it.
            throw new IllegalStateException(e);
        }
    }

    private ScheduleFireLog fireBound(ScheduleConfiguration schedule, String instanceId, int attemptNumber) {
        Map<String, Object> md = schedule.getMetadata();
        if (HitlSchedules.isHitlTimeout(md)) {
            // HITL timeout fast-path — isolate exceptions and record a fire log for
            // parity with the normal path (observability + retry diagnostics).
            Instant hitlStartedAt = Instant.now();
            String hitlStatus = ScheduleConfiguration.FireStatus.COMPLETED.name();
            String hitlError = null;
            try {
                hitlTimeoutHandler.handleTimeout(md);
            } catch (Exception e) {
                hitlStatus = ScheduleConfiguration.FireStatus.FAILED.name();
                hitlError = e.getClass().getSimpleName() + ": " + e.getMessage();
                LOGGER.warnf(e, "[SCHEDULE] HITL timeout handling failed for schedule %s", schedule.getId());
            }
            return recordFire(null, schedule, hitlStartedAt, hitlStatus, instanceId,
                    (String) md.get(HitlSchedules.METADATA_CONVERSATION_ID_KEY), hitlError, attemptNumber, 0.0, "HITL timeout", false);
        }

        if (EmailPollSchedules.isEmailPollSchedule(md)) {
            // Mailbox poll fast-path — governed by its channel integration, not by an
            // agent's USE grant, so it runs before the creator check. Same machinery
            // (claim, lease, fire log) as the ingestion fast-path.
            return fireEmailPoll(schedule, instanceId, attemptNumber);
        }
        if (WatchPollSchedules.isWatchPollSchedule(md)) {
            // Source watch fast-path, governed by its channel integration like a
            // mailbox poll.
            return fireWatchPoll(schedule, instanceId, attemptNumber);
        }
        if (AlertSchedules.isMaintenanceSchedule(md)) {
            // Alert maintenance fast-path — a system job (delivery retries, digests,
            // retention), not a conversation turn and not anybody's schedule, so it
            // runs before the creator check. The poller's claim and lease make one
            // node run it at a time.
            return fireAlertMaintenance(schedule, instanceId, attemptNumber);
        }
        if (HealthSchedules.isRollup(md)) {
            // Agent Health rollup fast-path — a system job like alert maintenance:
            // recomputes the daily rows of dirty agent days.
            return fireHealthRollup(schedule, instanceId, attemptNumber);
        }
        if (HitlAutonomySchedules.isMaintenance(md)) {
            // HITL oversight maintenance fast-path (sample expiry, earned-autonomy
            // evaluation, retention) — a system job like alert maintenance.
            return fireHitlAutonomyMaintenance(schedule, instanceId, attemptNumber);
        }
        if (AuditCheckpointSchedules.isServerOwned(schedule)) {
            // Audit checkpoint fast-path — a system job like the two above.
            return fireAuditCheckpoint(schedule, instanceId, attemptNumber);
        }
        if (DocumentJobSchedules.isSweeper(md)) {
            // Document job sweeper fast-path — a system job like alert maintenance. The
            // fire re-queues stale jobs, claims queued ones and hands them to the runner,
            // then returns; the job records, not this fire, are what recovery rests on.
            return fireDocumentJobSweep(schedule, instanceId, attemptNumber);
        }
        if (DocumentLibrarySchedules.isReaper(md)) {
            // Library reaper fast-path — a system job like alert maintenance: deletes the
            // library documents whose retention ran out and purges soft-removed ones.
            return fireDocumentLibraryReap(schedule, instanceId, attemptNumber);
        }
        if (ConversationContinuations.isContinuationSchedule(md)) {
            // Self-continuation fast-path: the next turn of one conversation, armed by
            // the engine after the previous turn committed. Before the creator check
            // for the same reason as the HITL timeout: the engine minted it, there is
            // no creator, and the conversation's own owner and agent govern the turn.
            return fireContinuation(schedule, instanceId, attemptNumber);
        }

        ResourceAccessGuard.UseCheck creatorAccess = creatorUseCheck(schedule);
        if (creatorAccess == ResourceAccessGuard.UseCheck.DENIED) {
            return refuseRevokedFire(schedule, instanceId, attemptNumber, revokedReason(schedule));
        }
        if (creatorAccess == ResourceAccessGuard.UseCheck.UNKNOWN) {
            return failUnverifiedFire(schedule, instanceId, attemptNumber);
        }

        if (DreamService.isDreamSchedule(md)) {
            // Dream consolidation fast-path — a maintenance job over the user's
            // persistent memories, not a conversation turn, so it never goes
            // through say(). Everything else the schedule machinery provides
            // (cluster-wide CAS claim, lease, retry/backoff, dead-lettering, fire
            // log) applies unchanged.
            return fireDreamConsolidation(schedule, instanceId, attemptNumber);
        }

        if (RagIngestionSchedules.isIngestionSchedule(md)) {
            // RAG ingestion fast-path — a crawl of a knowledge base's source, not a
            // conversation turn. Same reasoning and machinery as the Dream and team
            // cadence fast-paths above.
            return fireRagIngestion(schedule, instanceId, attemptNumber);
        }

        if (TeamCadenceService.isTeamCadenceSchedule(md)) {
            // Team cadence fast-path (I13) — a backlog pull into a group
            // discussion, not a conversation turn. Same reasoning and machinery
            // as the Dream fast-path above.
            return fireTeamCadence(schedule, instanceId, attemptNumber);
        }

        if (LessonConsolidationService.isLessonConsolidationSchedule(md)) {
            // Team lesson consolidation fast-path — a maintenance job over a team's
            // retro lessons, not a conversation turn. Same machinery as the Dream and
            // team cadence fast-paths above.
            return fireLessonConsolidation(schedule, instanceId, attemptNumber);
        }

        Instant startedAt = Instant.now();
        String fireLogId = UUID.randomUUID().toString();
        // What a window:"RUN" tool quota counts within: stable across the retries of
        // one due fire, unlike fireLogId (one per attempt), so a retry cannot run again
        // the tools a failed attempt already ran.
        String runId = runIdOf(schedule);
        String conversationId = null;
        String errorMessage = null;
        String status;
        double cost = 0.0;
        boolean interrupted = false;
        double costBefore = 0.0;
        // The turn ran but ended paused on a human approval: the run is not over, and
        // the pause announces itself (approval.pending), so no run_completed.
        boolean awaitingHuman = false;
        // The turn has been handed to the conversation layer (so giving up on it means
        // cancelling it), and whether the conversation is this fire's own.
        boolean dispatched = false;
        boolean ownsConversation = false;

        try {
            Environment env = resolveEnvironment(schedule.getEnvironment());

            // 1. Resolve conversation
            ResolvedConversation resolved = resolveConversation(schedule, env, runId, attemptNumber);
            conversationId = resolved.id();
            ownsConversation = resolved.owned();
            if (resolved.alreadyRan()) {
                // An earlier attempt of this occurrence stored its turn here (it committed
                // after its fire timed out, or its node died after the commit). Decided
                // from the stored step, not by admission: admission's key lookup ends with
                // eddi.turns.idempotency.ttl-seconds, and a retry can come later than that
                // (a long outage, a lease longer than the TTL), when sending the turn would
                // run the message a second time.
                LOGGER.infof("[SCHEDULE] Fire of schedule '%s' (id=%s): an earlier attempt's turn is already stored in conversation %s",
                        schedule.getName(), schedule.getId(), conversationId);
                if (!resolved.awaitingHuman()) {
                    // As below: a run paused on an approval is not over, and the pause
                    // announces itself.
                    announceFire(schedule, conversationId, ScheduleConfiguration.FireStatus.COMPLETED.name(), UserEvent.JOB_SCHEDULE);
                }
                return recordFire(fireLogId, schedule, startedAt, ScheduleConfiguration.FireStatus.COMPLETED.name(), instanceId,
                        conversationId, null, attemptNumber, 0.0, "conversation", false);
            }
            if (schedule.isManualFire() && !ownsConversation) {
                // A manual fire's run id is its own (see runIdOf); a polled retry of it finds
                // that id on the row only if it is recorded before the turn is sent. The
                // conversationStrategy=new path records it together with its conversation.
                recordManualRun(schedule, runId, conversationId);
            }

            // The fire log's cost column was hard-wired to 0.0 on this path, so the
            // number operators (and Dream) read for a scheduled agent was meaningless.
            // Take a DELTA rather than the running total: a conversationStrategy=
            // persistent schedule reuses one conversation across every fire, so its
            // accumulated total would grow monotonically and attribute the whole
            // history to whichever fire happened to read it.
            costBefore = conversationCost(conversationId);

            // 2. Build InputData with scheduled context
            InputData inputData = buildInputData(schedule);
            addFireId(inputData, runId);
            // One key per due occurrence (see runIdOf): shared by the retries of a
            // failed attempt, and new for the next occurrence however this one ended.
            // Every attempt of the occurrence sends it to the SAME conversation (the
            // persistent one, or the one the first attempt of a "new" occurrence
            // recorded), and say() admits a keyed turn like any other keyed request: a
            // retry finds a first turn that committed late and is answered with it, waits
            // for one still running on this node, and one queued behind it on another
            // node is dropped when it finds the key under the conversation's lease. So
            // the message is not run twice.
            String idempotencyKey = idempotencyKeyOf(runId);
            inputData.setIdempotencyKey(idempotencyKey);
            // An occurrence's key is never reused (see runIdOf), so the conversation layer
            // checks it against every stored step, without admission's TTL, when it
            // builds the turn - with eddi.turns.idempotency.ttl-seconds=0 as well.
            // Admission's TTL stays as it is for ordinary request keys.
            inputData.setIdempotencyKeyPermanent(true);
            // The give-up time of this fire's turn: a turn still QUEUED then is dropped
            // instead of run (ProcessingTurn.callerHasGivenUp, unless
            // eddi.conversation.skip-turns-of-timed-out-callers is off), and this fire
            // stops waiting for it then. Counted from the moment the poller dispatched
            // the fire — the origin of the watchdog, which interrupts at that moment plus
            // fire timeout plus grace — so it always falls before the interrupt, however
            // long startup (creating the conversation) took. A turn already RUNNING then
            // is asked to stop at its next task boundary (cancelAbandonedTurn); one that
            // still commits records the idempotency key, which keeps the retry from
            // running it again.
            long givesUpAt = giveUpOrigin(schedule, startedAt).toEpochMilli() + effectiveFireTimeout().toMillis();
            inputData.setCallerGivesUpAtEpochMs(givesUpAt);
            // A conversation this fire started already ran its startup workflow under
            // the allowance (createNewConversation); the turn gets what is left, so
            // startup and turn share ONE maxCostPerFire instead of each getting it. A
            // retry that continues the conversation an earlier attempt of this
            // occurrence started keeps that deduction (resolved.startupSpend()); it is
            // not given the full allowance again on top of a startup already paid for.
            addMaxCostPerFire(inputData, resolved.created()
                    ? remainingAllowance(schedule.getMaxCostPerFire(), startupSpend(conversationId))
                    : remainingAllowance(schedule.getMaxCostPerFire(), resolved.startupSpend()));

            // 3. Execute via ConversationService.say()
            // This enforces tenant quotas, audit trail, conversation ordering
            var latch = new CountDownLatch(1);
            // The outcome must come from the SNAPSHOT, not from the latch. The latch is
            // counted down from Conversation.runStep's finally block, which also runs on
            // the failure branch, and ConversationService.say swallows the
            // LifecycleException — so "the handler was called" only means the turn was
            // attempted. Reporting COMPLETED there made every in-pipeline failure (LLM
            // outage, tool error, unresolvable workflow config) look like a green fire:
            // failCount never incremented, backoff never applied, nothing ever
            // dead-lettered.
            var outcome = new AtomicReference<SimpleConversationMemorySnapshot>();
            // Deliberately NOT a lambda. ConversationResponseHandler.onSkipped defaults
            // to onComplete, so a single-method handler cannot tell the two apart — and
            // a skipped turn is one the coordinator DROPPED without consuming the input
            // (the conversation was already IN_PROGRESS or AWAITING_HUMAN when the
            // queued turn ran). That is exactly the case a conversationStrategy=
            // persistent heartbeat hits when the previous fire is still executing, or
            // while a human is chatting in the same conversation. Recorded as COMPLETED
            // it re-armed the schedule and cleared failCount, so the message the
            // schedule existed to send was lost with a green fire log.
            var skipped = new AtomicBoolean(false);
            // Dropped because this fire had already given up on it (still queued at its
            // give-up time). Not a skip: the default onCallerGone -> onSkipped recorded
            // it SKIPPED, and a recurring schedule then moved on to its next occurrence
            // and lost this one. It is the same retryable failure as the latch timeout
            // below, reached when the drop is processed before the wait ends.
            var callerGone = new AtomicBoolean(false);
            conversationService.say(env, schedule.getAgentId(), conversationId, false, // returnDetailed
                    true, // returnCurrentStepOnly
                    List.of(), // returningFields (empty = all)
                    inputData, false, // rerunOnly
                    new IConversationService.ConversationResponseHandler() { // responseHandler
                        @Override
                        public void onComplete(SimpleConversationMemorySnapshot snapshot) {
                            outcome.set(snapshot);
                            latch.countDown();
                        }

                        @Override
                        public void onSkipped(SimpleConversationMemorySnapshot snapshot) {
                            skipped.set(true);
                            outcome.set(snapshot);
                            latch.countDown();
                        }

                        @Override
                        public void onCallerGone(SimpleConversationMemorySnapshot snapshot) {
                            callerGone.set(true);
                            outcome.set(snapshot);
                            latch.countDown();
                        }
                    });
            dispatched = true;

            Duration timeout = effectiveFireTimeout();
            if (!latch.await(Math.max(0L, givesUpAt - System.currentTimeMillis()), TimeUnit.MILLISECONDS)) {
                // The turn is still running (or still queued, and dropped at the same
                // moment). Stop it: its retry goes to the same conversation with the same
                // key, so a turn that commits anyway is found there, not run again.
                // A shutdown drain leaves it alone, as on the interrupt path below: the
                // lease and the key protect its retry, whichever timeout comes first.
                if (!draining) {
                    cancelAbandonedTurn(schedule, conversationId, runId);
                }
                throw new RuntimeException("Schedule fire timed out after " + timeout);
            }

            SimpleConversationMemorySnapshot snapshot = outcome.get();
            ConversationState state = snapshot != null ? snapshot.getConversationState() : null;
            if (callerGone.get() && !turnAlreadyRecorded(conversationId, idempotencyKey)) {
                // Nothing ran and nothing was consumed, so there is nothing to cancel: the
                // retry sends the input again, with the same key. (An earlier attempt's
                // turn that committed meanwhile is the duplicate branch below.)
                status = ScheduleConfiguration.FireStatus.FAILED.name();
                errorMessage = "The turn was still queued when the fire gave up after " + timeout + " and was dropped; retried later";
                LOGGER.warnf("[SCHEDULE] Fire of schedule '%s' (id=%s) gave up while its turn was still queued in conversation %s; "
                        + "retried later", schedule.getName(), schedule.getId(), conversationId);
            } else if ((skipped.get() || callerGone.get()) && turnAlreadyRecorded(conversationId, idempotencyKey)) {
                // The "skip" is a duplicate: an earlier attempt's turn committed after its
                // fire had timed out, so the message WAS delivered. The occurrence is done,
                // exactly as if this attempt had run it. If that turn paused on an approval,
                // the run has not completed: no completion is announced (approval.pending
                // says so), as for a paused turn of this attempt.
                status = ScheduleConfiguration.FireStatus.COMPLETED.name();
                awaitingHuman = isAwaitingHuman(conversationId);
                LOGGER.infof("[SCHEDULE] Fire of schedule '%s' (id=%s): an earlier attempt's turn had already committed in conversation %s",
                        schedule.getName(), schedule.getId(), conversationId);
            } else if (skipped.get() && snapshot != null && snapshot.getError() != null
                    && TurnError.CEILING_REFRESH_FAILED.equals(snapshot.getError().code())) {
                // The turn did not run: its tool authorization could not be refreshed, and
                // the input was not consumed. The error says it is safe to retry, so the
                // fire is FAILED (retried with the same key), not SKIPPED, which would
                // move the schedule on to its next cadence and lose this occurrence.
                status = ScheduleConfiguration.FireStatus.FAILED.name();
                errorMessage = "The turn was not run: its tool authorization could not be refreshed; retried later";
                LOGGER.warnf("[SCHEDULE] Fire of schedule '%s' (id=%s) was refused in conversation %s: tool authorization refresh failed; "
                        + "retried later", schedule.getName(), schedule.getId(), conversationId);
            } else if (skipped.get() && ownsConversation && (state == ConversationState.IN_PROGRESS || state == ConversationState.ENDED)) {
                // Nobody but this occurrence uses its own conversation, so busy there
                // means an earlier attempt's turn is still running in it, and ended means
                // it is gone. SKIPPED would re-arm the next cadence and drop this
                // occurrence if that turn then failed; FAILED retries it, and the retry
                // finds that turn's key if it committed (or starts a new conversation if
                // this one ended without it). A pause (AWAITING_HUMAN) stays a skip.
                status = ScheduleConfiguration.FireStatus.FAILED.name();
                errorMessage = "The conversation of this occurrence (" + conversationId + ") was in state " + state
                        + " — an earlier attempt may still be running; retried later";
                LOGGER.warnf("[SCHEDULE] Fire of schedule '%s' (id=%s) could not run in its conversation %s (state %s); retried later",
                        schedule.getName(), schedule.getId(), conversationId, state);
            } else if (skipped.get()) {
                // SKIPPED, not FAILED: nothing ran, but nothing broke either. Recorded as
                // a failure it fed the retry/backoff machine — and since a persistent
                // heartbeat is skipped on EVERY fire for as long as its conversation is
                // busy or paused, a HITL approval left open for ~21 minutes dead-lettered
                // the schedule outright, where the original bug merely lost one message.
                // SchedulePollerService.onFireSkipped re-arms the cadence instead.
                status = ScheduleConfiguration.FireStatus.SKIPPED.name();
                errorMessage = "Turn skipped without consuming the input — conversation was in state " + state;
                LOGGER.warnf("[SCHEDULE] Fire of schedule '%s' (id=%s) was skipped: conversation %s was in state %s, "
                        + "so the scheduled input was never processed", schedule.getName(), schedule.getId(), conversationId, state);
            } else if (state == ConversationState.ERROR || state == ConversationState.EXECUTION_INTERRUPTED) {
                // EXECUTION_INTERRUPTED belongs here with ERROR: the turn was cut short
                // mid-pipeline, so the schedule's work did not happen. Treating only
                // ERROR as a failure re-armed the schedule and cleared failCount for it.
                status = ScheduleConfiguration.FireStatus.FAILED.name();
                errorMessage = "Conversation ended in state " + state;
                LOGGER.warnf("[SCHEDULE] Fire of schedule '%s' (id=%s) left conversation %s in state %s", schedule.getName(),
                        schedule.getId(), conversationId, state);
            } else {
                status = ScheduleConfiguration.FireStatus.COMPLETED.name();
                awaitingHuman = state == ConversationState.AWAITING_HUMAN;
                LOGGER.infof("[SCHEDULE] Fired schedule '%s' (id=%s, type=%s) for Agent %s → conversation %s", schedule.getName(),
                        schedule.getId(), schedule.getTriggerType(), schedule.getAgentId(), conversationId);
            }

        } catch (TurnIdempotencyService.TurnAlreadyRecordedException e) {
            // The conversation layer found this occurrence's key stored in the
            // conversation it loaded for this turn (an earlier attempt's turn committed
            // after this attempt's own check above), and refused to run the input again.
            // That check holds with eddi.turns.idempotency.ttl-seconds=0 too. The
            // occurrence is done, exactly as in the alreadyRan branch above.
            status = ScheduleConfiguration.FireStatus.COMPLETED.name();
            awaitingHuman = isAwaitingHuman(conversationId);
            LOGGER.infof("[SCHEDULE] Fire of schedule '%s' (id=%s): an earlier attempt's turn had already committed in conversation %s",
                    schedule.getName(), schedule.getId(), conversationId);
        } catch (IConversationService.ConversationAwaitingApprovalException e) {
            // The SAME outcome as the onSkipped branch above, reached by the other
            // road. ConversationService.say fast-fails a conversation that is ALREADY
            // persisted AWAITING_HUMAN by throwing this before the response handler is
            // ever wired, so the handler-based skip detection cannot see it — that
            // branch only fires for the race where the pause commits after this say
            // loaded the memory. For a conversationStrategy=persistent heartbeat whose
            // conversation sits paused on an approval, the throw is the steady state
            // and every fire took it: recorded FAILED by the broad catch below, it
            // incremented failCount, applied backoff and dead-lettered the schedule
            // outright — the precise regression SKIPPED was introduced to prevent, and
            // the guarantee docs/scheduling.md makes to operators.
            status = ScheduleConfiguration.FireStatus.SKIPPED.name();
            errorMessage = "Turn skipped without consuming the input — conversation was in state "
                    + ConversationState.AWAITING_HUMAN;
            LOGGER.warnf("[SCHEDULE] Fire of schedule '%s' (id=%s) was skipped: conversation %s is awaiting a human "
                    + "approval, so the scheduled input was never processed", schedule.getName(), schedule.getId(), conversationId);
        } catch (Exception e) {
            // B2: latch.await() above CLEARS the interrupt flag when it throws
            // InterruptedException, and this broad catch would otherwise swallow the
            // cancellation signal entirely. Only REMEMBER it here — re-asserting the
            // flag now would break the fire log below (see the finally).
            if (e instanceof InterruptedException) {
                interrupted = true;
                // The poller's watchdog cut this fire off after it dispatched a turn. A
                // shutdown drain interrupts too, but that turn may still complete (the
                // lease and the idempotency key protect its retry), so it is left alone.
                if (dispatched && !draining) {
                    cancelAbandonedTurn(schedule, conversationId, runId);
                }
            }
            status = ScheduleConfiguration.FireStatus.FAILED.name();
            errorMessage = failureMessage(e);
            LOGGER.warnf(e, "[SCHEDULE] Fire failed for schedule '%s' (id=%s): %s", schedule.getName(), schedule.getId(), errorMessage);
        }

        // Charged whether the fire succeeded or failed: a turn that errored after
        // calling three tools still cost money, and a cost of 0.0 on every failure
        // would hide exactly the schedules worth investigating.
        //
        // This is TOOL spend, not total spend — ToolCostTracker is the only cost
        // tracker in the engine and it accumulates @Tool executions alone, so an
        // agent that only talks to the LLM still logs 0.0 here. The Dream fast-path
        // below writes an LLM estimate instead, so the column carries two different
        // quantities; see ScheduleFireLog#cost and docs/scheduling.md.
        cost = Math.max(0.0, conversationCost(conversationId) - costBefore);

        // Before the fire log: recordFire re-asserts a remembered interrupt, which
        // would
        // fail the owner lookup.
        if (!awaitingHuman) {
            announceFire(schedule, conversationId, status, UserEvent.JOB_SCHEDULE);
        }

        // 4. Log the fire attempt (Fix #4: use caller-provided attemptNumber)
        return recordFire(fireLogId, schedule, startedAt, status, instanceId, conversationId, errorMessage, attemptNumber, cost, "conversation",
                interrupted);
    }

    /**
     * Signals the turn of a timed-out fire to stop at its next task boundary,
     * through the conversation layer's own cancel. Cooperative: a call already in
     * flight (an LLM request) finishes first. Never throws — the fire is recorded
     * FAILED either way.
     */
    private void cancelAbandonedTurn(ScheduleConfiguration schedule, String conversationId, String runId) {
        try {
            // Only a turn that carries THIS fire's run id is signalled, on both strategies.
            // A persistent conversation is shared with humans, other channels and
            // continuations, whose turns, pauses and continuations are not touched. A
            // conversationStrategy=new one is this occurrence's alone, but a
            // whole-conversation cancel there could land just after the turn committed a
            // pause (AWAITING_HUMAN) and turn the pending approval into
            // EXECUTION_INTERRUPTED; a committed pause is left for its approver, and the
            // retry finds the stored turn by its key. A turn of this fire that is still
            // queued is dropped by its give-up time instead. The turn runs on this node
            // (the cluster coordinator runs a turn where it was submitted), which is where
            // the signal is looked for.
            if (conversationService.cancelInFlightTurn(conversationId, ScheduleConfiguration.CONTEXT_FIRE_ID, runId)) {
                LOGGER.warnf("[SCHEDULE] Fire of schedule '%s' (id=%s) gave up: signalled its running turn in conversation %s to stop",
                        schedule.getName(), sanitize(schedule.getId()), sanitize(conversationId));
            } else {
                // Still queued (dropped at its give-up time), already settled, or not
                // running on this node: there was no live turn of this fire to signal.
                LOGGER.warnf("[SCHEDULE] Fire of schedule '%s' (id=%s) gave up: no running turn of it to signal in conversation %s",
                        schedule.getName(), sanitize(schedule.getId()), sanitize(conversationId));
            }
        } catch (Exception e) {
            LOGGER.warnf("[SCHEDULE] Could not cancel the timed-out turn of conversation %s: %s", sanitize(conversationId), e.getMessage());
        }
    }

    /**
     * The {@code Idempotency-Key} of the turn of one due fire: {@code schedule:}
     * plus the run id, hashed when it would exceed the key limit.
     */
    static String idempotencyKeyOf(String runId) {
        String key = TurnIdempotencyService.SCHEDULE_KEY_PREFIX + runId;
        if (key.length() <= TurnIdempotencyService.MAX_KEY_LENGTH) {
            return key;
        }
        return TurnIdempotencyService.SCHEDULE_KEY_PREFIX + UUID.nameUUIDFromBytes(runId.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Tells the conversation's owner, on {@code GET /me/events}, that a scheduled
     * run completed or that a scheduled run or a continuation turn failed. The
     * owner is read from the conversation's descriptor — the record every ownership
     * check reads — never taken from the schedule. A completed continuation turn
     * announces nothing here: whether the job goes on is decided when that turn
     * commits ({@code job.finished}, from {@code ConversationContinuations}). A
     * skipped fire announces nothing, and neither does a scheduled run whose turn
     * ended paused on a human approval (its {@code approval.pending} says so; the
     * run has not completed). Never throws.
     */
    private void announceFire(ScheduleConfiguration schedule, String conversationId, String status, String jobKind) {
        UserEventPublisher publisher = userEventPublisher;
        if (publisher == null || conversationId == null) {
            return;
        }
        String kind;
        if (ScheduleConfiguration.FireStatus.FAILED.name().equals(status)) {
            kind = UserEvent.KIND_JOB_FAILED;
        } else if (ScheduleConfiguration.FireStatus.COMPLETED.name().equals(status) && UserEvent.JOB_SCHEDULE.equals(jobKind)) {
            kind = UserEvent.KIND_JOB_RUN_COMPLETED;
        } else {
            return;
        }
        try {
            UserEventPublisher.ConversationOwner owner = publisher.conversationOwner(conversationId);
            if (owner == null) {
                return;
            }
            publisher.publish(UserEvent.of(kind).withSurface(UserEvent.SURFACE_REGULAR).withConversation(conversationId, owner.agentId())
                    .withJob(jobKind, schedule.getId()).withState(status), UserEventAudience.principal(owner.userId()));
        } catch (RuntimeException e) {
            LOGGER.debugf("[SCHEDULE] Could not announce the fire of schedule %s: %s", sanitize(schedule.getId()), e.getMessage());
        }
    }

    private ScheduleFireLog fireContinuation(ScheduleConfiguration schedule, String instanceId, int attemptNumber) {
        Instant startedAt = Instant.now();
        Map<String, Object> md = schedule.getMetadata();
        String conversationId = (String) md.get(ConversationContinuations.METADATA_CONVERSATION_ID_KEY);
        Duration timeout = fireTimeout != null ? fireTimeout : DEFAULT_FIRE_TIMEOUT;
        ContinuationFireHandler.Result result = continuationFireHandler != null
                ? continuationFireHandler.fire(md, schedule.getId(), schedule.getUserId(), schedule.getMessage(), timeout)
                : new ContinuationFireHandler.Result(ScheduleConfiguration.FireStatus.FAILED.name(), "continuations are not available");
        // The handler re-asserts an interrupt it caught; park it across the fire-log
        // write (a set flag can fail the store's connection checkout), as fire() does.
        boolean interrupted = Thread.interrupted();
        announceFire(schedule, conversationId, result.status(), UserEvent.JOB_CONTINUATION);
        return recordFire(null, schedule, startedAt, result.status(), instanceId, conversationId, result.error(), attemptNumber, 0.0,
                "continuation", interrupted);
    }

    /**
     * Whether the person who created this schedule has lost the right to use its
     * agent since — the grant was revoked, the agent was unshared from their team,
     * or it stopped being published.
     * <p>
     * The USE gate runs at create time, where the human is; the fire runs with
     * server identity, so without this a schedule kept talking to an agent its
     * creator could no longer open. The check uses the creator's access snapshot
     * ({@code creatorTeams}, {@code creatorAdmin}) so a share with one of their
     * teams still counts — asking about the bare principal, as
     * {@code principalMayUse(id, principal)} does, would disable every schedule on
     * a team-shared agent. A team cadence is checked the same way against its group
     * (the resource id is the group from its metadata), since it runs the group's
     * discussion as its creator. Ingestion and HITL timeouts are governed by their
     * knowledge base and conversation instead and never reach here; a schedule with
     * no recorded creator or no access snapshot (older rows, internally minted
     * ones) is left alone, as there is nobody to re-check. With workspaces off,
     * everything is admitted, as everywhere else.
     *
     * @return null when the check does not apply; otherwise ALLOWED, DENIED, or
     *         UNKNOWN when the descriptor store could not answer
     */
    ResourceAccessGuard.UseCheck creatorUseCheck(ScheduleConfiguration schedule) {
        if (!creatorUseCheckApplies(schedule)) {
            return null;
        }
        return resourceAccessGuard.checkPrincipalUse(creatorUseCheckResourceId(schedule), schedule.getCreatedBy(), currentCreatorTeams(schedule),
                schedule.isCreatorAdmin());
    }

    /**
     * The resource the creator is checked against: a team cadence runs its group's
     * discussion as its creator, so it is checked against the group, as other
     * schedules are checked against their agent.
     */
    private static String creatorUseCheckResourceId(ScheduleConfiguration schedule) {
        return TeamCadenceService.isTeamCadenceSchedule(schedule.getMetadata())
                ? cadenceGroupId(schedule)
                : schedule.getAgentId();
    }

    /** Whether {@link #creatorUseCheck} judges this schedule at all. */
    private boolean creatorUseCheckApplies(ScheduleConfiguration schedule) {
        if (resourceAccessGuard == null || RagIngestionSchedules.isIngestionSchedule(schedule.getMetadata())) {
            return false;
        }
        String creator = schedule.getCreatedBy();
        String agentId = creatorUseCheckResourceId(schedule);
        if (ScheduleOwnerScope.isShared(creator) || agentId == null || agentId.isBlank()) {
            return false;
        }
        // No snapshot at all (null, as opposed to an empty list for "no teams") means
        // the row was created before the snapshot existed. Re-checking it with an
        // empty team set would refuse every schedule on a team-shared agent — and
        // every administrator's — on its first fire after an upgrade, so such a row
        // is left alone until it is next created afresh.
        return schedule.getCreatorTeams() != null;
    }

    /**
     * Whether a continuation chain this fire's turn starts is an administrator's
     * booking: the schedule's creator check applies and admits the fire by
     * {@code creatorAdmin}. The turn runs with no caller in the conversation of the
     * user the schedule runs as, so without this the chain's first continuation was
     * re-checked against that user ({@code system:scheduler}, or whoever the
     * schedule names) and stopped with {@code access_revoked} on an agent the
     * schedule itself may fire on. A schedule a non-administrator created gains
     * nothing: its chains stay re-checked against the conversation's owner.
     */
    boolean startedByAdminSchedule(ScheduleConfiguration schedule) {
        return schedule.isCreatorAdmin() && creatorUseCheckApplies(schedule);
    }

    /**
     * The creator's team subjects as far as the server knows them now: the snapshot
     * taken at create time, narrowed to the teams their most recent sign-in still
     * listed.
     * <p>
     * The snapshot alone is historical authority — a creator removed from a team
     * kept firing a schedule on an agent shared only with that team. EDDI has no
     * live directory of anybody's groups outside their own request, but the user
     * directory records the team subjects each signed-in token carried, refreshed
     * every few minutes while the person is active. When that record is newer than
     * the snapshot, a team it no longer lists is dropped. Only ever narrowing: a
     * team the person joined later never widens what the schedule was authorized
     * with. With no directory, no entry, or no entry newer than the snapshot (the
     * creator has not signed in since), the snapshot stands — there is nothing
     * fresher to go on.
     */
    List<String> currentCreatorTeams(ScheduleConfiguration schedule) {
        try {
            return narrowedCreatorTeams(schedule);
        } catch (RuntimeException e) {
            LOGGER.debugf(e, "[SCHEDULE] Could not read the user directory for schedule %s", sanitize(schedule.getId()));
            return schedule.getCreatorTeams();
        }
    }

    /**
     * The creator as a team cadence's fire hands them over, by the teams of
     * {@link #currentCreatorTeams} with one difference: these admit the run to a
     * team's documents, which its creator can read afterwards, so a directory that
     * cannot be read is no answer here and the snapshot does not stand in for it.
     */
    TeamCadenceService.Creator cadenceCreator(ScheduleConfiguration schedule) {
        try {
            return new TeamCadenceService.Creator(narrowedCreatorTeams(schedule), schedule.isCreatorAdmin());
        } catch (RuntimeException e) {
            LOGGER.debugf(e, "[SCHEDULE] Could not read the user directory for schedule %s", sanitize(schedule.getId()));
            return TeamCadenceService.Creator.unconfirmed(schedule.isCreatorAdmin());
        }
    }

    /**
     * See {@link #currentCreatorTeams}.
     *
     * @throws RuntimeException
     *             when the user directory cannot be read
     */
    private List<String> narrowedCreatorTeams(ScheduleConfiguration schedule) {
        List<String> snapshot = schedule.getCreatorTeams();
        if (snapshot == null || snapshot.isEmpty() || userDirectory == null || schedule.getCreatedAt() == null || !userDirectory.isActive()) {
            return snapshot;
        }
        DirectoryUser seen = userDirectory.findForAccessCheck(schedule.getCreatedBy()).orElse(null);
        if (seen == null || seen.lastSeen() == null || seen.lastSeen().isBefore(schedule.getCreatedAt())) {
            return snapshot;
        }
        Set<String> current = new HashSet<>(seen.teams());
        List<String> narrowed = snapshot.stream().filter(current::contains).toList();
        if (narrowed.size() < snapshot.size()) {
            LOGGER.infof("[SCHEDULE] Creator of schedule %s no longer lists team(s) %s at their last sign-in — not counted",
                    sanitize(schedule.getId()),
                    sanitize(String.valueOf(snapshot.stream().filter(t -> !current.contains(t)).toList())));
        }
        return narrowed;
    }

    private static String revokedReason(ScheduleConfiguration schedule) {
        String target = TeamCadenceService.isTeamCadenceSchedule(schedule.getMetadata())
                ? "group " + cadenceGroupId(schedule)
                : "agent " + schedule.getAgentId();
        return "The schedule's creator can no longer use " + target
                + " (access was revoked or unshared) — the schedule was disabled; re-enable it once access is restored";
    }

    /** The group a team cadence schedule belongs to, from its metadata. */
    private static String cadenceGroupId(ScheduleConfiguration schedule) {
        Object groupId = schedule.getMetadata() == null ? null : schedule.getMetadata().get(TeamCadenceService.METADATA_GROUP_ID_KEY);
        return groupId == null ? null : String.valueOf(groupId);
    }

    /**
     * The access check could not be answered (the descriptor store failed). Not a
     * denial, so nothing is disabled: the fire is recorded FAILED and goes through
     * the ordinary retry ladder, and the next attempt checks again. Disabling here
     * turned a short database outage into schedules marked access-revoked that no
     * redeploy brings back.
     */
    private ScheduleFireLog failUnverifiedFire(ScheduleConfiguration schedule, String instanceId, int attemptNumber) {
        String reason = "Could not verify that the schedule's creator may still use agent " + schedule.getAgentId()
                + " (access store unavailable) — not fired; it will be retried";
        LOGGER.warnf("[SCHEDULE] Fire of schedule '%s' (id=%s) not run: %s", sanitize(schedule.getName()), sanitize(schedule.getId()),
                reason);
        Instant now = Instant.now();
        return recordFire(null, schedule, now, ScheduleConfiguration.FireStatus.FAILED.name(), instanceId, null, reason, attemptNumber, 0.0,
                "unverified", false);
    }

    /**
     * Records a fire refused by {@link #creatorUseCheck} as FAILED and disables the
     * schedule with {@code disabledReason=access-revoked}, so it neither retries
     * into the same refusal nor comes back on the agent's next redeploy.
     * Re-enabling it is a deliberate act, and the next fire checks again.
     */
    private ScheduleFireLog refuseRevokedFire(ScheduleConfiguration schedule, String instanceId, int attemptNumber, String reason) {
        Instant now = Instant.now();
        LOGGER.warnf("[SCHEDULE] Fire of schedule '%s' (id=%s) refused: %s", sanitize(schedule.getName()), sanitize(schedule.getId()),
                reason);
        try {
            scheduleStore.setScheduleEnabled(schedule.getId(), false, null, ScheduleConfiguration.DISABLED_ACCESS_REVOKED);
        } catch (Exception e) {
            LOGGER.errorf(e, "[SCHEDULE] Could not disable schedule %s after its creator lost access", sanitize(schedule.getId()));
        }
        return recordFire(null, schedule, now, ScheduleConfiguration.FireStatus.FAILED.name(), instanceId, null, reason, attemptNumber, 0.0,
                "refused", false);
    }

    /**
     * The fire log of one attempt; {@code fireLogId} null for a fresh id. The
     * schedule's id, fire id and due time come from the schedule; the end time is
     * now.
     */
    private static ScheduleFireLog fireLogOf(String fireLogId, ScheduleConfiguration schedule, Instant startedAt, String status,
                                             String instanceId, String conversationId, String error, int attemptNumber, double cost) {
        return new ScheduleFireLog(fireLogId != null ? fireLogId : UUID.randomUUID().toString(), schedule.getId(), schedule.getFireId(),
                schedule.getNextFire(), startedAt, Instant.now(), status, instanceId, conversationId, error, attemptNumber, cost);
    }

    /**
     * Builds and writes the fire log of one attempt, and returns it. A failed write
     * is logged, never thrown: the fire already happened. {@code interrupted}
     * re-asserts an interrupt the fire consumed - only after the write, see
     * {@link #restoreInterrupt}.
     */
    private ScheduleFireLog recordFire(String fireLogId, ScheduleConfiguration schedule, Instant startedAt, String status, String instanceId,
                                       String conversationId, String error, int attemptNumber, double cost, String kind, boolean interrupted) {
        ScheduleFireLog fireLog = fireLogOf(fireLogId, schedule, startedAt, status, instanceId, conversationId, error, attemptNumber, cost);
        try {
            scheduleStore.logFire(fireLog);
        } catch (Exception e) {
            LOGGER.errorf(e, "[SCHEDULE] Failed to log %s fire for schedule %s", kind, sanitize(schedule.getId()));
        } finally {
            restoreInterrupt(interrupted);
        }
        return fireLog;
    }

    /**
     * Tool spend accumulated so far on a conversation, or {@code 0.0} when nothing
     * has been tracked for it (a brand-new conversation, or a turn that called no
     * tools). Never throws — a fire must not fail because its accounting did.
     */
    private double conversationCost(String conversationId) {
        if (conversationId == null) {
            return 0.0;
        }
        try {
            var metrics = toolCostTracker.getConversationCosts(conversationId);
            return metrics != null ? metrics.getTotalCost() : 0.0;
        } catch (RuntimeException e) {
            LOGGER.debugf(e, "[SCHEDULE] Could not read tool cost for conversation %s", conversationId);
            return 0.0;
        }
    }

    /**
     * The fire log's error text. An interrupt is named for what it almost always is
     * — the poller cutting the fire off at {@code eddi.schedule.fire-timeout} — so
     * a run that was too long is not mistaken for one that broke.
     */
    String failureMessage(Exception e) {
        if (e instanceof InterruptedException) {
            return "Interrupted: the fire exceeded eddi.schedule.fire-timeout (" + (fireTimeout != null ? fireTimeout : DEFAULT_FIRE_TIMEOUT)
                    + ") and was cancelled";
        }
        return e.getClass().getSimpleName() + ": " + e.getMessage();
    }

    /**
     * Re-assert an interrupt that was consumed by a blocking call inside this fire,
     * so the cancellation signal still reaches the caller.
     * <p>
     * Ordering matters: this MUST run only after the store round trips this method
     * owns. The synchronous MongoDB driver checks out a connection with
     * {@code lockInterruptibly()} and aborts with {@code MongoInterruptedException}
     * when the calling thread's flag is already set, so restoring the flag before
     * {@code logFire} would destroy the FAILED fire log that the interrupt path
     * exists to write — leaving the attempt invisible on exactly the path where it
     * matters most.
     */
    private static void restoreInterrupt(boolean interrupted) {
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Runs one ingestion source. Mirrors {@link #fireDreamConsolidation}: the
     * failure is recorded in the fire log rather than thrown, so the schedule's
     * retry and dead-lettering behave as they do for every other kind of fire.
     */
    private ScheduleFireLog fireRagIngestion(ScheduleConfiguration schedule, String instanceId, int attemptNumber) {
        Instant startedAt = Instant.now();
        String status;
        String errorMessage = null;
        double cost = 0.0;
        boolean interrupted = false;

        Map<String, Object> md = schedule.getMetadata();
        try {
            // The name is minted from the same two ids the metadata carries, so a
            // mismatch means this row was not written by syncSchedules. Refuse rather
            // than crawl: the fire runs with no caller and no access check of its own,
            // and the REST route to the same action requires EDIT on the knowledge
            // base. Thrown so the existing catch records it like any other failure.
            boolean continuation = RagIngestionSchedules.isContinuation(md);
            String expectedName = continuation
                    ? RagIngestionSchedules.continuationName(RagIngestionSchedules.ragConfigId(md),
                            RagIngestionSchedules.sourceId(md))
                    : RagIngestionSchedules.scheduleName(RagIngestionSchedules.ragConfigId(md),
                            RagIngestionSchedules.sourceId(md));
            if (schedule.getName() == null || !schedule.getName().equals(expectedName)) {
                throw new IllegalStateException("This ingestion schedule's name does not match the knowledge "
                        + "base and source in its metadata");
            }

            // A continuation drains the source's work table; the cron lists it.
            var report = continuation
                    ? ragSourceIngestionService.processContinuationFire(
                            RagIngestionSchedules.ragConfigId(md),
                            RagIngestionSchedules.sourceId(md),
                            finished -> logFailedRun(schedule, instanceId, attemptNumber, startedAt, finished))
                    : ragSourceIngestionService.processScheduledFire(
                            RagIngestionSchedules.ragConfigId(md),
                            RagIngestionSchedules.ragConfigVersion(md),
                            RagIngestionSchedules.sourceId(md),
                            finished -> logFailedRun(schedule, instanceId, attemptNumber, startedAt, finished));
            cost = report.costUsd();
            if (report.isSuccess() || isBenignOutcome(report)) {
                // ALREADY_RUNNING and SKIPPED are outcomes, not failures. A run can
                // outlast the interval between fires, so the next fire legitimately
                // finds the previous run still going and loses the database's
                // single-in-flight race. Calling that FAILED increments failCount on
                // every fire and dead-letters the schedule within days.
                // fireTeamCadence treats the same case the same way.
                status = ScheduleConfiguration.FireStatus.COMPLETED.name();
                if (report.outcome() == IngestionReport.Outcome.STARTED) {
                    // The fire starts the run and returns: a crawl outlasts the lease,
                    // and the scheduler cancels a fire it has waited a lease for.
                    LOGGER.infof("[SCHEDULE] Ingestion for schedule '%s' (id=%s): %s", schedule.getName(),
                            schedule.getId(), report.message());
                    return logIngestionFire(schedule, instanceId, attemptNumber, startedAt, status, null, 0.0,
                            false);
                }
                if (report.outcome() == IngestionReport.Outcome.THROTTLED && report.runId() == null) {
                    // Held back by the throttle gate: nothing ran and nothing failed. The
                    // reason goes into the fire log's text, as an email poll's outage does,
                    // so the fire log says why this fire did no work.
                    LOGGER.infof("[SCHEDULE] Ingestion for schedule '%s' (id=%s) did not run: %s",
                            schedule.getName(), schedule.getId(), report.message());
                    return logIngestionFire(schedule, instanceId, attemptNumber, startedAt, status,
                            report.message(), 0.0, false);
                }
                if (!report.isSuccess()) {
                    LOGGER.infof("[SCHEDULE] Ingestion for schedule '%s' (id=%s) did not run: %s",
                            schedule.getName(), schedule.getId(), report.message());
                }
                LOGGER.infof("[SCHEDULE] Ingestion for schedule '%s' (id=%s): %d ingested, %d unchanged, "
                        + "%d tombstoned, %d failed, %d segments",
                        schedule.getName(), schedule.getId(), report.documentsIngested(),
                        report.documentsUnchanged(), report.documentsTombstoned(), report.documentsFailed(),
                        report.segmentsStored());
            } else {
                status = ScheduleConfiguration.FireStatus.FAILED.name();
                errorMessage = report.message();
                LOGGER.errorf("[SCHEDULE] Ingestion failed for schedule '%s' (id=%s): %s",
                        schedule.getName(), schedule.getId(), errorMessage);
            }
        } catch (Exception e) {
            // Same ordering as the fast-paths above: a blocking call inside the crawl
            // clears the interrupt flag when it throws InterruptedException, so
            // remember it and re-assert it after the fire log is written.
            if (e instanceof InterruptedException) {
                interrupted = true;
            }
            status = ScheduleConfiguration.FireStatus.FAILED.name();
            errorMessage = failureMessage(e);
            LOGGER.errorf(e, "[SCHEDULE] Ingestion threw for schedule '%s' (id=%s)", schedule.getName(),
                    schedule.getId());
        }

        return logIngestionFire(schedule, instanceId, attemptNumber, startedAt, status, errorMessage, cost,
                interrupted);
    }

    /**
     * Polls one source watch. A feed outage is recorded on the source and the fire
     * counts as COMPLETED: the poller backs off per source, and the retry ladder
     * here would dead-letter the watch.
     */
    private ScheduleFireLog fireWatchPoll(ScheduleConfiguration schedule, String instanceId, int attemptNumber) {
        Instant startedAt = Instant.now();
        String status = ScheduleConfiguration.FireStatus.COMPLETED.name();
        String errorMessage = null;
        String integrationId = WatchPollSchedules.integrationId(schedule.getMetadata());
        if (integrationId == null || schedule.getName() == null || !schedule.getName().equals(WatchPollSchedules.scheduleName(integrationId))) {
            status = ScheduleConfiguration.FireStatus.FAILED.name();
            errorMessage = "This watch poll schedule's name does not match the integration in its metadata";
        } else if (watchPoller == null) {
            status = ScheduleConfiguration.FireStatus.FAILED.name();
            errorMessage = "Source watches are not available on this node";
        } else {
            var report = watchPoller.poll(integrationId);
            if (report.failed()) {
                errorMessage = report.message();
            }
            LOGGER.debugf("[SCHEDULE] Watch poll for schedule '%s': %s", schedule.getName(), report.message());
        }
        var fireLog = new ScheduleFireLog(UUID.randomUUID().toString(), schedule.getId(), schedule.getFireId(), schedule.getNextFire(), startedAt,
                Instant.now(), status, instanceId, null, errorMessage, attemptNumber, 0.0);
        try {
            scheduleStore.logFire(fireLog);
        } catch (Exception e) {
            LOGGER.errorf(e, "[SCHEDULE] Failed to log watch poll fire for schedule %s", schedule.getId());
        }
        return fireLog;
    }

    /**
     * Polls one mailbox. A mail server outage is recorded in the fire log's error
     * text but the fire counts as COMPLETED: the poller backs off on its own (see
     * {@code EmailMailboxPoller}), and the retry ladder here would dead-letter a
     * mailbox after a few minutes of outage.
     */
    private ScheduleFireLog fireEmailPoll(ScheduleConfiguration schedule, String instanceId, int attemptNumber) {
        Instant startedAt = Instant.now();
        String status = ScheduleConfiguration.FireStatus.COMPLETED.name();
        String errorMessage = null;
        Map<String, Object> md = schedule.getMetadata();
        String integrationId = EmailPollSchedules.integrationId(md);
        if (integrationId == null || schedule.getName() == null || !schedule.getName().equals(EmailPollSchedules.scheduleName(integrationId))) {
            // Minted only by EmailPollScheduler; a row whose name does not match its
            // metadata was not, and must not make this node read someone's mailbox.
            status = ScheduleConfiguration.FireStatus.FAILED.name();
            errorMessage = "This email poll schedule's name does not match the integration in its metadata";
        } else if (emailMailboxPoller == null) {
            status = ScheduleConfiguration.FireStatus.FAILED.name();
            errorMessage = "Email polling is not available on this node";
        } else {
            var report = emailMailboxPoller.poll(integrationId);
            if (report.failed()) {
                errorMessage = report.message();
            }
            LOGGER.debugf("[SCHEDULE] Email poll for schedule '%s': %s", schedule.getName(), report.message());
        }
        var fireLog = new ScheduleFireLog(UUID.randomUUID().toString(), schedule.getId(), schedule.getFireId(), schedule.getNextFire(), startedAt,
                Instant.now(), status, instanceId, null, errorMessage, attemptNumber, 0.0);
        try {
            scheduleStore.logFire(fireLog);
        } catch (Exception e) {
            LOGGER.errorf(e, "[SCHEDULE] Failed to log email poll fire for schedule %s", schedule.getId());
        }
        return fireLog;
    }

    /**
     * A second fire-log entry, written by the run's worker when the run it started
     * fails — so a crawl that fails every night shows up in the schedule's fire log
     * as a failure, not only in the source's run history. It does not raise the
     * schedule's failCount: that belongs to the claim the fire already released.
     */
    private void logFailedRun(ScheduleConfiguration schedule, String instanceId, int attemptNumber,
                              Instant startedAt, IngestionReport finished) {
        if (finished == null || finished.isSuccess() || isBenignOutcome(finished)) {
            return;
        }
        LOGGER.errorf("[SCHEDULE] Ingestion run started by schedule '%s' (id=%s) failed: %s", schedule.getName(),
                schedule.getId(), finished.message());
        logIngestionFire(schedule, instanceId, attemptNumber, startedAt, ScheduleConfiguration.FireStatus.FAILED.name(),
                "The run this fire started failed: " + finished.message(), finished.costUsd(), false);
    }

    private ScheduleFireLog logIngestionFire(ScheduleConfiguration schedule, String instanceId, int attemptNumber,
                                             Instant startedAt, String status, String errorMessage, double cost,
                                             boolean interrupted) {
        return recordFire(null, schedule, startedAt, status, instanceId, null, errorMessage, attemptNumber, cost, "ingestion", interrupted);
    }

    /**
     * Whether a run that did not happen should still count as a successful fire.
     */
    private static boolean isBenignOutcome(IngestionReport report) {
        var outcome = report.outcome();
        // THROTTLED: the embedding provider's quota stopped the run, which says
        // nothing about the schedule. Not benign, every throttled run would add a
        // FAILED row to the fire log (and a synchronous fire would count as failed).
        return outcome == IngestionReport.Outcome.ALREADY_RUNNING || outcome == IngestionReport.Outcome.SKIPPED
                || outcome == IngestionReport.Outcome.THROTTLED;
    }

    /**
     * One pass of the alert maintenance job. A pass that did nothing writes no fire
     * log: the job runs every minute, and a log row per idle minute would bury the
     * schedule's history (and the fire-log collection) in noise.
     */
    private ScheduleFireLog fireAlertMaintenance(ScheduleConfiguration schedule, String instanceId, int attemptNumber) {
        Instant startedAt = Instant.now();
        String status = ScheduleConfiguration.FireStatus.COMPLETED.name();
        String errorMessage = null;
        boolean worthLogging;
        try {
            AlertMaintenanceService.Result result = alertMaintenanceService.run();
            worthLogging = !result.isEmpty();
            if (worthLogging) {
                LOGGER.debugf("[SCHEDULE] Alert maintenance: retried=%d, digests=%d, deleted=%d, released=%d", result.retried(),
                        result.digests(), result.deleted(), result.released());
            }
        } catch (Exception e) {
            status = ScheduleConfiguration.FireStatus.FAILED.name();
            errorMessage = failureMessage(e);
            worthLogging = true;
            LOGGER.warnf(e, "[SCHEDULE] Alert maintenance failed (schedule %s)", schedule.getId());
        }
        if (!worthLogging) {
            return fireLogOf(null, schedule, startedAt, status, instanceId, null, errorMessage, attemptNumber, 0.0);
        }
        return recordFire(null, schedule, startedAt, status, instanceId, null, errorMessage, attemptNumber, 0.0, "alert maintenance", false);
    }

    /**
     * One pass of the Agent Health rollup. Like alert maintenance, a pass that did
     * nothing writes no fire log.
     */
    private ScheduleFireLog fireHealthRollup(ScheduleConfiguration schedule, String instanceId, int attemptNumber) {
        Instant startedAt = Instant.now();
        String status = ScheduleConfiguration.FireStatus.COMPLETED.name();
        String errorMessage = null;
        boolean worthLogging;
        try {
            HealthRollupService.Result result = healthRollupService.run();
            worthLogging = !result.isEmpty();
            if (worthLogging) {
                LOGGER.debugf("[SCHEDULE] Health rollup: sessions=%d, days=%d, rows=%d, skipped=%d, failed=%d, superseded=%d, pending=%d",
                        result.sessions(), result.days(), result.rows(), result.skipped(), result.failed(), result.superseded(), result.pending());
            }
        } catch (Exception e) {
            status = ScheduleConfiguration.FireStatus.FAILED.name();
            errorMessage = failureMessage(e);
            worthLogging = true;
            LOGGER.warnf(e, "[SCHEDULE] Health rollup failed (schedule %s)", schedule.getId());
        }
        // An interrupted outcome wait leaves the flag set; park it so the FAILED fire
        // log can check out a store connection, then restore it (see restoreInterrupt).
        boolean interrupted = Thread.interrupted();
        if (!worthLogging) {
            restoreInterrupt(interrupted);
            return fireLogOf(null, schedule, startedAt, status, instanceId, null, errorMessage, attemptNumber, 0.0);
        }
        return recordFire(null, schedule, startedAt, status, instanceId, null, errorMessage, attemptNumber, 0.0, "health rollup", interrupted);
    }

    /**
     * One pass of the document job sweeper. Like alert maintenance, a pass that did
     * nothing writes no fire log.
     */
    private ScheduleFireLog fireDocumentJobSweep(ScheduleConfiguration schedule, String instanceId, int attemptNumber) {
        Instant startedAt = Instant.now();
        String status = ScheduleConfiguration.FireStatus.COMPLETED.name();
        String errorMessage = null;
        boolean worthLogging;
        try {
            DocumentJobSweeper.Result result = documentJobSweeper.sweep();
            worthLogging = !result.isEmpty();
            if (worthLogging) {
                LOGGER.debugf("[SCHEDULE] Document job sweep: failed=%d, requeued=%d, claimed=%d, finished=%d, cancelled=%d, reconciled=%d, owed=%d",
                        result.failed(), result.requeued(), result.claimed(), result.finished(), result.cancelled(), result.reconciled(),
                        result.owed());
            }
        } catch (Exception e) {
            status = ScheduleConfiguration.FireStatus.FAILED.name();
            errorMessage = failureMessage(e);
            worthLogging = true;
            LOGGER.warnf(e, "[SCHEDULE] Document job sweep failed (schedule %s)", schedule.getId());
        }
        boolean interrupted = Thread.interrupted();
        if (!worthLogging) {
            restoreInterrupt(interrupted);
            return fireLogOf(null, schedule, startedAt, status, instanceId, null, errorMessage, attemptNumber, 0.0);
        }
        return recordFire(null, schedule, startedAt, status, instanceId, null, errorMessage, attemptNumber, 0.0, "document job sweep", interrupted);
    }

    /**
     * One pass of the personal library's reaper. Like alert maintenance, a pass
     * that did nothing writes no fire log; one in which a deletion or a step failed
     * is logged as failed (the reaper retries at the next pass).
     */
    private ScheduleFireLog fireDocumentLibraryReap(ScheduleConfiguration schedule, String instanceId, int attemptNumber) {
        Instant startedAt = Instant.now();
        String status = ScheduleConfiguration.FireStatus.COMPLETED.name();
        String errorMessage = null;
        boolean worthLogging;
        try {
            DocumentLibraryReaper.Result result = documentLibraryReaper.reap();
            worthLogging = !result.isEmpty();
            if (result.failed() > 0) {
                status = ScheduleConfiguration.FireStatus.FAILED.name();
                errorMessage = result.failed() + " library deletion(s) or maintenance step(s) failed; retried at the next pass";
            }
        } catch (Exception e) {
            status = ScheduleConfiguration.FireStatus.FAILED.name();
            errorMessage = failureMessage(e);
            worthLogging = true;
            LOGGER.warnf(e, "[SCHEDULE] Document library reaper failed (schedule %s)", schedule.getId());
        }
        boolean interrupted = Thread.interrupted();
        if (!worthLogging) {
            restoreInterrupt(interrupted);
            return fireLogOf(null, schedule, startedAt, status, instanceId, null, errorMessage, attemptNumber, 0.0);
        }
        return recordFire(null, schedule, startedAt, status, instanceId, null, errorMessage, attemptNumber, 0.0, "document library reaper",
                interrupted);
    }

    private ScheduleFireLog fireHitlAutonomyMaintenance(ScheduleConfiguration schedule, String instanceId, int attemptNumber) {
        Instant startedAt = Instant.now();
        String status = ScheduleConfiguration.FireStatus.COMPLETED.name();
        String errorMessage = null;
        boolean worthLogging;
        try {
            worthLogging = !hitlAutonomyMaintenanceService.run().isEmpty();
        } catch (Exception e) {
            status = ScheduleConfiguration.FireStatus.FAILED.name();
            errorMessage = failureMessage(e);
            worthLogging = true;
            LOGGER.warnf(e, "[SCHEDULE] HITL oversight maintenance failed (schedule %s)", schedule.getId());
        }
        if (!worthLogging) {
            return fireLogOf(null, schedule, startedAt, status, instanceId, null, errorMessage, attemptNumber, 0.0);
        }
        return recordFire(null, schedule, startedAt, status, instanceId, null, errorMessage, attemptNumber, 0.0, "hitl oversight maintenance",
                false);
    }

    /**
     * One audit checkpoint run; a run that wrote nothing leaves no fire log. A
     * failed run is logged FAILED but returned as completed, for the reason
     * {@link AuditCheckpointSchedules} gives: it must never be dead-lettered.
     */
    private ScheduleFireLog fireAuditCheckpoint(ScheduleConfiguration schedule, String instanceId, int attemptNumber) {
        Instant startedAt = Instant.now();
        String completed = ScheduleConfiguration.FireStatus.COMPLETED.name();
        try {
            if (auditCheckpointService.run(null).checkpoints() > 0) {
                return recordFire(null, schedule, startedAt, completed, instanceId, null, null, attemptNumber, 0.0, "audit checkpoint", false);
            }
        } catch (Exception e) {
            LOGGER.warnf(e, "[SCHEDULE] Audit checkpoint run failed (schedule %s); the next heartbeat retries", schedule.getId());
            recordFire(null, schedule, startedAt, ScheduleConfiguration.FireStatus.FAILED.name(), instanceId, null, failureMessage(e), attemptNumber,
                    0.0, "audit checkpoint", false);
        }
        return fireLogOf(null, schedule, startedAt, completed, instanceId, null, null, attemptNumber, 0.0);
    }

    /**
     * Run one Dream memory-consolidation cycle for the schedule's user and record
     * the fire.
     * <p>
     * A rejected or failed cycle is logged FAILED rather than swallowed, so a
     * misconfigured dream schedule surfaces in the fire log, retries with backoff
     * and eventually dead-letters instead of appearing to run while doing nothing.
     */
    private ScheduleFireLog fireDreamConsolidation(ScheduleConfiguration schedule, String instanceId, int attemptNumber) {
        Instant startedAt = Instant.now();
        String status;
        String errorMessage = null;
        double cost = 0.0;
        boolean interrupted = false;

        try {
            requireUnreservedUserId(schedule);
            // userId is passed through unchanged — DreamService rejects a missing or
            // placeholder identity loudly; defaulting it here would silently
            // consolidate an empty memory set.
            DreamService.DreamResult result = dreamService.processScheduledFire(
                    schedule.getAgentId(), schedule.getAgentVersion(), schedule.getUserId());
            cost = result.estimatedCostUsd();
            if (result.isSuccess()) {
                status = ScheduleConfiguration.FireStatus.COMPLETED.name();
                LOGGER.infof("[SCHEDULE] Dream consolidation for schedule '%s' (id=%s, agent=%s, user=%s): "
                        + "pruned=%d, contradictions=%d, summarized=%d, conflictsSkipped=%d, estimatedCost=$%.4f", schedule.getName(),
                        schedule.getId(),
                        schedule.getAgentId(), schedule.getUserId(), result.entriesPruned(), result.contradictionsFound(),
                        result.entriesSummarized(), result.conflictsSkipped(), cost);
            } else {
                status = ScheduleConfiguration.FireStatus.FAILED.name();
                errorMessage = result.error();
                LOGGER.errorf("[SCHEDULE] Dream consolidation failed for schedule '%s' (id=%s): %s", schedule.getName(), schedule.getId(),
                        errorMessage);
            }
        } catch (Exception e) {
            // Same B2 reasoning — and the same ordering — as fire() above, repeated here
            // because this catch is just as broad: a blocking call inside Dream
            // consolidation CLEARS the interrupt flag when it throws
            // InterruptedException. Remember it and re-assert it in the finally below,
            // AFTER the fire log is written.
            if (e instanceof InterruptedException) {
                interrupted = true;
            }
            status = ScheduleConfiguration.FireStatus.FAILED.name();
            errorMessage = failureMessage(e);
            LOGGER.errorf(e, "[SCHEDULE] Dream consolidation threw for schedule '%s' (id=%s)", schedule.getName(), schedule.getId());
        }

        return recordFire(null, schedule, startedAt, status, instanceId, null, errorMessage, attemptNumber, cost, "dream", interrupted);
    }

    /**
     * Run one team-cadence pull (I13) and record the fire. Mirrors
     * {@link #fireDreamConsolidation}: a deliberate skip (backlog empty, previous
     * discussion still running, lost claim, only handed-off tasks the team cannot
     * verify left) is COMPLETED with the reason in the fire log's
     * {@code errorMessage}, as a skipped conversation fire carries its own, so the
     * fire history says why a team did nothing; a real failure is FAILED so it
     * retries with backoff and eventually dead-letters instead of appearing to run
     * while doing nothing.
     */
    private ScheduleFireLog fireTeamCadence(ScheduleConfiguration schedule, String instanceId, int attemptNumber) {
        Instant startedAt = Instant.now();
        String status;
        String errorMessage = null;
        String conversationId = null;
        boolean interrupted = false;

        try {
            TeamCadenceService.CadenceResult result = teamCadenceService.processScheduledFire(schedule.getId(), schedule.getMetadata(),
                    cadenceCreator(schedule));
            conversationId = result.discussionId();
            if (result.isSuccess()) {
                status = ScheduleConfiguration.FireStatus.COMPLETED.name();
                if (result.skippedReason() != null) {
                    errorMessage = result.skippedReason();
                    LOGGER.infof("[SCHEDULE] Team cadence '%s' (id=%s) skipped: %s", schedule.getName(), schedule.getId(),
                            result.skippedReason());
                } else {
                    LOGGER.infof("[SCHEDULE] Team cadence '%s' (id=%s) started discussion %s with %d task(s)",
                            schedule.getName(), schedule.getId(), result.discussionId(), result.tasksPulled());
                }
            } else {
                status = ScheduleConfiguration.FireStatus.FAILED.name();
                errorMessage = result.error();
                LOGGER.errorf("[SCHEDULE] Team cadence failed for schedule '%s' (id=%s): %s", schedule.getName(),
                        schedule.getId(), errorMessage);
            }
        } catch (Exception e) {
            // Same B2 interrupt reasoning — and the same ordering — as fire() above.
            if (e instanceof InterruptedException) {
                interrupted = true;
            }
            status = ScheduleConfiguration.FireStatus.FAILED.name();
            errorMessage = failureMessage(e);
            LOGGER.errorf(e, "[SCHEDULE] Team cadence threw for schedule '%s' (id=%s)", schedule.getName(), schedule.getId());
        }

        return recordFire(null, schedule, startedAt, status, instanceId, conversationId, errorMessage, attemptNumber, 0.0, "team-cadence",
                interrupted);
    }

    /**
     * Run one team lesson consolidation and record the fire. A deliberate skip (too
     * few lessons, cost cap, a transient model failure) is COMPLETED with the
     * reason in the log; a real failure (no model configured, a permanent model
     * error) is FAILED so it retries with backoff and eventually dead-letters
     * instead of appearing to run while doing nothing.
     */
    private ScheduleFireLog fireLessonConsolidation(ScheduleConfiguration schedule, String instanceId, int attemptNumber) {
        Instant startedAt = Instant.now();
        String status;
        String errorMessage = null;
        double cost = 0.0;
        boolean interrupted = false;

        try {
            LessonConsolidationService.Result result = lessonConsolidationService.processScheduledFire(schedule.getMetadata());
            cost = result.estimatedCost();
            if (result.isSuccess()) {
                status = ScheduleConfiguration.FireStatus.COMPLETED.name();
                LOGGER.infof("[SCHEDULE] Lesson consolidation '%s' (id=%s): %s", schedule.getName(), schedule.getId(), result.message());
            } else {
                status = ScheduleConfiguration.FireStatus.FAILED.name();
                errorMessage = result.message();
                LOGGER.errorf("[SCHEDULE] Lesson consolidation failed for schedule '%s' (id=%s): %s", schedule.getName(), schedule.getId(),
                        errorMessage);
            }
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                interrupted = true;
            }
            status = ScheduleConfiguration.FireStatus.FAILED.name();
            errorMessage = failureMessage(e);
            LOGGER.errorf(e, "[SCHEDULE] Lesson consolidation threw for schedule '%s' (id=%s)", schedule.getName(), schedule.getId());
        }

        return recordFire(null, schedule, startedAt, status, instanceId, null, errorMessage, attemptNumber, cost, "lesson-consolidation",
                interrupted);
    }

    /**
     * The conversation a fire runs in; whether this fire started it; and whether it
     * belongs to this occurrence alone ({@code conversationStrategy=new}), where a
     * turn it found busy means an earlier attempt of the occurrence is still
     * running.
     */
    record ResolvedConversation(String id, boolean created, boolean owned, boolean alreadyRan, boolean awaitingHuman, double startupSpend) {

        ResolvedConversation(String id, boolean created, boolean owned) {
            this(id, created, owned, false, false, 0.0);
        }

        /**
         * An existing conversation the turn is sent to; {@code startupSpend} is what
         * its startup cost when an earlier attempt of this occurrence started it
         * ({@link ScheduleFireExecutor#occurrenceStartupSpend}), else {@code 0}.
         */
        static ResolvedConversation continuing(String id, boolean owned, double startupSpend) {
            return new ResolvedConversation(id, false, owned, false, false, startupSpend);
        }

        /** A conversation in which a turn of this occurrence is already stored. */
        static ResolvedConversation alreadyRanIn(String id, boolean owned, ConversationMemorySnapshot conversation) {
            return new ResolvedConversation(id, false, owned, true, conversation.getConversationState() == ConversationState.AWAITING_HUMAN,
                    0.0);
        }
    }

    private ResolvedConversation resolveConversation(ScheduleConfiguration schedule, Environment env, String runId, int attemptNumber)
            throws Exception {
        String strategy = schedule.getConversationStrategy();
        if (strategy == null) {
            // Default: heartbeats use persistent, cron uses new
            strategy = schedule.getTriggerType() == TriggerType.HEARTBEAT ? "persistent" : "new";
        }

        return switch (strategy) {
            case "persistent" -> resolveOrCreatePersistent(schedule, env, runId, attemptNumber);
            default -> resolveOccurrenceConversation(schedule, env, runId); // "new" or unknown
        };
    }

    /**
     * The conversation of a {@code conversationStrategy=new} occurrence: the one an
     * earlier attempt of the SAME occurrence started and recorded, or a new one,
     * recorded before its turn is sent.
     * <p>
     * A retry used to start yet another conversation. The occurrence's idempotency
     * key is scoped to a conversation, so a first turn that committed late (its
     * cancel came too late, or the attempt's node died after the turn was stored)
     * could not be found from there, and the message ran twice. Continuing the
     * recorded conversation covers all of it: a turn stored there is found by
     * admission, a turn still queued or running there is serialized ahead of the
     * retry, and a conversation whose turn was never stored simply runs it now. A
     * recorded conversation that cannot run the turn — gone, another agent's or
     * user's, or ended without having run it — is replaced by a new one.
     * <p>
     * The record is written before the turn is dispatched and its failure fails the
     * attempt: an attempt whose conversation a retry could not find must not send
     * the turn.
     */
    private ResolvedConversation resolveOccurrenceConversation(ScheduleConfiguration schedule, Environment env, String runId)
            throws Exception {
        // Before the reuse path below, which continues a recorded conversation without
        // ever starting one (and so without reaching the check in scheduleUserId).
        requireUnreservedUserId(schedule);
        String recorded = runId.equals(schedule.getOccurrenceRunId()) ? schedule.getOccurrenceConversationId() : null;
        if (recorded != null && !recorded.isBlank()) {
            ConversationMemorySnapshot existing = loadPersistentConversation(schedule, recorded);
            if (canContinueOccurrence(schedule, existing, runId)) {
                LOGGER.infof("[SCHEDULE] Fire of schedule %s continues conversation %s, which an earlier attempt of this occurrence started",
                        sanitize(schedule.getId()), sanitize(recorded));
                return occurrenceRecordedIn(existing, runId)
                        ? ResolvedConversation.alreadyRanIn(recorded, true, existing)
                        : ResolvedConversation.continuing(recorded, true, occurrenceStartupSpend(existing, runId));
            }
        } else {
            recorded = null;
        }
        String conversationId = createNewConversation(schedule, env, runId);
        if (scheduleStore.recordOccurrenceConversation(schedule.getId(), runId, conversationId, recorded, schedule.getFireId())) {
            return new ResolvedConversation(conversationId, true, true);
        }
        // Another attempt of this occurrence recorded its conversation first (a stolen
        // lease): the occurrence keeps that one, and this attempt's new conversation —
        // which has run only its startup — is left unused. The write is also refused
        // once this attempt's claim has been taken over; the row then names either the
        // conversation of this same occurrence (adopted below) or another run's, and
        // this attempt fails without sending anything.
        ScheduleConfiguration stored = scheduleStore.readSchedule(schedule.getId());
        String winner = stored != null && runId.equals(stored.getOccurrenceRunId()) ? stored.getOccurrenceConversationId() : null;
        if (winner == null || winner.isBlank()) {
            throw new IllegalStateException("Could not record the conversation of this occurrence of schedule " + schedule.getId());
        }
        LOGGER.infof("[SCHEDULE] Fire of schedule %s uses conversation %s, which a concurrent attempt of this occurrence recorded first",
                sanitize(schedule.getId()), sanitize(winner));
        return ResolvedConversation.continuing(winner, true, occurrenceStartupSpend(loadPersistentConversation(schedule, winner), runId));
    }

    /**
     * Whether the conversation an earlier attempt of this occurrence recorded can
     * take the turn: it exists, belongs to the schedule's agent and user, and is
     * not ended — unless it ended after storing this occurrence's turn, which then
     * completes the retry. A store that cannot answer propagates (the attempt fails
     * and is retried) rather than starting a second conversation.
     */
    private boolean canContinueOccurrence(ScheduleConfiguration schedule, ConversationMemorySnapshot existing, String runId) {
        if (existing == null || ownedByAnotherUser(existing, schedule)) {
            return false;
        }
        return existing.getConversationState() != ConversationState.ENDED || occurrenceRecordedIn(existing, runId);
    }

    /**
     * Whether a turn of this occurrence is stored in the conversation, however long
     * ago it committed. Unlike admission's lookup this has no TTL: an occurrence's
     * key names that occurrence alone (see {@link #runIdOf}), so a stored step with
     * it means the occurrence ran, however late its retry comes.
     */
    private boolean occurrenceRecordedIn(ConversationMemorySnapshot conversation, String runId) {
        return turnIdempotency != null && conversation != null && turnIdempotency.isRecordedAtAnyTime(conversation, idempotencyKeyOf(runId));
    }

    /**
     * Records the run id of a manual fire on the schedule row before its turn is
     * sent, fenced to its claim: a polled retry of a failed manual fire reads it
     * there ({@link #runIdOf}) and so keeps its key. A record that cannot be
     * written fails the attempt before anything is sent, as on the
     * {@code conversationStrategy=new} path.
     */
    private void recordManualRun(ScheduleConfiguration schedule, String runId, String conversationId)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        if (!scheduleStore.recordOccurrenceConversation(schedule.getId(), runId, conversationId, null, schedule.getFireId())) {
            ScheduleConfiguration stored = scheduleStore.readSchedule(schedule.getId());
            if (stored == null || !runId.equals(stored.getOccurrenceRunId())) {
                throw new IllegalStateException("Could not record the run of this manual fire of schedule " + schedule.getId());
            }
        }
    }

    /**
     * Where a fire's give-up time is counted from: when the poller dispatched it
     * (the origin of its watchdog), or — for a caller that did not stamp it — when
     * the fire started.
     */
    static Instant giveUpOrigin(ScheduleConfiguration schedule, Instant startedAt) {
        Instant dispatchedAt = schedule.getDispatchedAt();
        return dispatchedAt != null && dispatchedAt.isBefore(startedAt) ? dispatchedAt : startedAt;
    }

    private Duration effectiveFireTimeout() {
        return fireTimeout != null ? fireTimeout : DEFAULT_FIRE_TIMEOUT;
    }

    /**
     * Starts the fire's conversation with {@code maxCostPerFire} already in its
     * context: the agent's startup workflow (a CONVERSATION_START LLM task, say)
     * runs here, and with an empty context it spent outside the fire's allowance.
     */
    private String createNewConversation(ScheduleConfiguration schedule, Environment env, String runId) throws Exception {
        var userId = scheduleUserId(schedule);
        Map<String, Context> context = new HashMap<>();
        context.put(ScheduleConfiguration.CONTEXT_FIRE_ID, new Context(Context.ContextType.string, runId));
        double allowance = schedule.getMaxCostPerFire();
        if (allowance > 0 && Double.isFinite(allowance)) {
            context.put(ScheduleConfiguration.CONTEXT_MAX_COST_PER_FIRE, new Context(Context.ContextType.object, allowance));
        }
        // A check-back a mail-started turn booked starts a conversation that is just as
        // tainted (email plan v3 §5.3).
        String origin = TurnOrigin.fromMetadata(schedule.getMetadata());
        context = TurnOrigin.withOrigin(context, origin);
        // ... and runs under the email gate of the turn that booked it: the tool
        // overlay and the rule-call refusal apply from CONVERSATION_START on. The
        // value carries no preRun on purpose: the new conversation records the gate,
        // and the scheduled message - the turn the mail influenced - inherits
        // everyTurn's wait (EmailApprovalGate#preRunRequested), so it is held on its
        // own step and runs after the approval instead of being lost with a paused
        // start. Only for a tainted schedule: the gate is armed only with the taint.
        if (origin != null) {
            Context gate = EmailApprovalGate.startContextValue(carriedGateOf(schedule));
            if (gate != null) {
                context.put(EmailApprovalGate.CONTEXT_KEY, gate);
            }
        }
        // ... and under the sender role's tool ceiling it was booked under (§9).
        context = TurnToolCeiling.withCeiling(context, TurnToolCeiling.fromMetadata(schedule.getMetadata()));
        // ... and, for a check-back, as the check-back in a row it is: a startup turn
        // with tools counts its own bookings on from it, like the message turn.
        if (FollowUpTools.isCheckBack(schedule)) {
            context.put(ClientContextGuard.KEY_FOLLOW_UP_DEPTH,
                    new Context(Context.ContextType.string, String.valueOf(FollowUpTools.chainDepthOf(schedule))));
        }

        // An administrator's schedule hands its authority to the startup turn too: a
        // continuation CONVERSATION_START arms is booked as the administrator's, as the
        // scheduled message's own is. Any other schedule starts as an
        // ordinary booking.
        var result = startedByAdminSchedule(schedule)
                ? conversationService.startConversation(env, schedule.getAgentId(), userId, context, true)
                : conversationService.startConversation(env, schedule.getAgentId(), userId, context);

        return result.conversationId();
    }

    /**
     * The email gate a check-back carries in its metadata
     * ({@link EmailApprovalGate#carriedIn}), or null for none; an unreadable one
     * fails closed.
     */
    static Map<String, Object> carriedGateOf(ScheduleConfiguration schedule) {
        return EmailApprovalGate.carriedIn(schedule.getMetadata());
    }

    /**
     * Whether a persistent conversation runs this schedule's turns under the email
     * gate the schedule carries: true for an untainted or ungated schedule, and for
     * a check-back that continues its booker's conversation — that conversation's
     * own recorded gate (the latest mail's) governs, by design. Otherwise the
     * conversation must have recorded the same gate.
     */
    static boolean recordsScheduleGate(ScheduleConfiguration schedule, ConversationMemorySnapshot conversation) {
        if (TurnOrigin.fromMetadata(schedule.getMetadata()) == null || FollowUpTools.continuesBookersConversation(schedule)) {
            return true;
        }
        Map<String, Object> carried = carriedGateOf(schedule);
        if (carried == null || EmailApprovalGate.startContextValue(carried) == null) {
            return true;
        }
        return EmailApprovalGate.records(conversation.getEmailApprovalGate(), carried);
    }

    /**
     * The priced spend a conversation has recorded — for a conversation this fire
     * just started, what its startup workflow cost. Never throws: unreadable
     * accounting must not fail the fire, but it must not hand the turn the full
     * allowance on top of what startup may already have spent either, so it counts
     * as everything spent ({@link Double#POSITIVE_INFINITY}): the turn then runs
     * under the smallest positive allowance and is refused by the cost ceiling.
     */
    double startupSpend(String conversationId) {
        try {
            ConversationMemorySnapshot snapshot = conversationMemoryStore.loadConversationMemorySnapshot(conversationId);
            if (snapshot == null) {
                return 0.0;
            }
            var memory = ConversationMemoryUtilities.convertConversationMemorySnapshot(snapshot);
            double spent = 0.0;
            var steps = memory.getAllSteps();
            for (int i = 0; i < steps.size(); i++) {
                spent += ConversationMemory.recordedSpend(steps.get(i));
            }
            return spent;
        } catch (Exception e) {
            LOGGER.warnf(e, "[SCHEDULE] Could not read the startup spend of conversation %s; the turn gets no allowance rather than "
                    + "the full maxCostPerFire on top of an unknown startup spend", sanitize(conversationId));
            return Double.POSITIVE_INFINITY;
        }
    }

    /**
     * What the startup of {@code conversation} cost, when an attempt of the
     * occurrence {@code runId} started it - its first step carries the run id in
     * its context ({@link #createNewConversation}) - else {@code 0}. Only the
     * startup step counts: the turns of earlier attempts of the occurrence, and
     * everything of other occurrences or of humans in a shared persistent
     * conversation, are not deducted from this attempt's allowance.
     */
    static double occurrenceStartupSpend(ConversationMemorySnapshot conversation, String runId) {
        var steps = conversation == null ? null : conversation.getConversationSteps();
        if (steps == null || steps.isEmpty() || runId == null) {
            return 0.0;
        }
        var first = steps.get(0);
        if (first == null || first.getWorkflows() == null
                || !runId.equals(contextValue(first, "context:" + ScheduleConfiguration.CONTEXT_FIRE_ID))) {
            return 0.0;
        }
        double spent = 0.0;
        for (var workflow : first.getWorkflows()) {
            if (workflow == null || workflow.getLifecycleTasks() == null) {
                continue;
            }
            for (var result : workflow.getLifecycleTasks()) {
                if (result != null && (MemoryKeys.AUDIT_COST.equals(result.getKey()) || MemoryKeys.AUDIT_DISCARDED_COST.equals(result.getKey()))
                        && result.getResult() instanceof Number n && Double.isFinite(n.doubleValue()) && n.doubleValue() > 0.0) {
                    spent += n.doubleValue();
                }
            }
        }
        return spent;
    }

    /**
     * The value of a context datum of a stored step: a {@link Context}, or the map
     * it is read back as from the store.
     */
    private static String contextValue(ConversationMemorySnapshot.ConversationStepSnapshot step, String dataKey) {
        for (var workflow : step.getWorkflows()) {
            if (workflow == null || workflow.getLifecycleTasks() == null) {
                continue;
            }
            for (var result : workflow.getLifecycleTasks()) {
                if (result != null && dataKey.equals(result.getKey())) {
                    Object value = result.getResult();
                    if (value instanceof Context context) {
                        value = context.getValue();
                    } else if (value instanceof Map<?, ?> map) {
                        value = map.get("value");
                    }
                    return value == null ? null : String.valueOf(value).strip();
                }
            }
        }
        return null;
    }

    /** Whether the conversation is paused on a human approval. Never throws. */
    private boolean isAwaitingHuman(String conversationId) {
        try {
            return conversationId != null && conversationMemoryStore.getConversationState(conversationId) == ConversationState.AWAITING_HUMAN;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * What is left of {@code maxCostPerFire} after {@code spent}. An unlimited
     * allowance stays unlimited; an exhausted one becomes the smallest positive
     * amount rather than zero, because zero means "unlimited" on this field.
     */
    static double remainingAllowance(double allowance, double spent) {
        if (!(allowance > 0) || Double.isInfinite(allowance)) {
            return allowance;
        }
        double left = allowance - Math.max(0.0, spent);
        return left > 0 ? left : Double.MIN_VALUE;
    }

    /**
     * Only a provable mismatch — both owners known and different — counts; an
     * unowned conversation or schedule is left alone, matching the codebase's
     * legacy-data ownership semantics.
     */
    private static boolean ownedByAnotherUser(ConversationMemorySnapshot conversation, ScheduleConfiguration schedule) {
        String convOwner = conversation.getUserId();
        String schedOwner = schedule.getUserId();
        return convOwner != null && !convOwner.isBlank() && schedOwner != null && !schedOwner.isBlank() && !convOwner.equals(schedOwner);
    }

    /** The user a conversation this schedule starts belongs to. */
    static String scheduleUserId(ScheduleConfiguration schedule) {
        requireUnreservedUserId(schedule);
        return schedule.getUserId() != null ? schedule.getUserId() : DreamService.SCHEDULER_PLACEHOLDER_USER_ID;
    }

    /**
     * A run's tool mocks and call record are keyed on its conversations' user ids;
     * a fire acting as one would join a live run's session. Refused on every fire
     * path — new, reused and rolled-over conversations, Dream — whatever path
     * stored the schedule (a legacy row may predate the save-time check).
     */
    static void requireUnreservedUserId(ScheduleConfiguration schedule) {
        if (AgentTestConversations.isReservedUserId(schedule.getUserId())) {
            throw new IllegalStateException("Schedule " + schedule.getId() + " runs as a user id in the reserved '"
                    + AgentTestConversations.USER_ID_PREFIX + "' namespace; it is not fired. Change its userId.");
        }
    }

    private ResolvedConversation resolveOrCreatePersistent(ScheduleConfiguration schedule, Environment env, String runId, int attemptNumber)
            throws Exception {
        // Before the reuse path below, which returns an existing conversation without
        // ever starting one.
        requireUnreservedUserId(schedule);
        String conversationId = schedule.getPersistentConversationId();
        Map<String, Property> carriedProperties = Map.of();

        if (conversationId != null && !conversationId.isBlank()) {
            ConversationMemorySnapshot existing = loadPersistentConversation(schedule, conversationId);
            if (existing != null && ownedByAnotherUser(existing, schedule)) {
                // Defence in depth against a persistentConversationId that points at
                // another user's conversation (e.g. one seeded before create nulled the
                // field). The fire runs with server identity and no request context, so
                // the ownership guard on the interactive read path never engages here —
                // check it explicitly. Nothing of that conversation is carried over.
                LOGGER.warnf("[SCHEDULE] Persistent conversation %s is owned by another user than schedule %s — "
                        + "ignoring it and creating a fresh conversation", conversationId, schedule.getId());
            } else if (existing != null && occurrenceRecordedIn(existing, runId)) {
                // A retry of an occurrence whose keyed turn is already stored here — the
                // turn that ended the conversation, or that took it to the rollover limit.
                // Kept, neither replaced nor rolled over, and the turn is not sent again:
                // a new conversation would run the input a second time.
                return ResolvedConversation.alreadyRanIn(conversationId, false, existing);
            } else if (existing != null) {
                if (existing.getConversationState() == ConversationState.ENDED) {
                    // Every fire into an ended conversation was refused with "conversation
                    // has ended", and the schedule never recovered on its own.
                    LOGGER.infof("[SCHEDULE] Persistent conversation %s of schedule %s has ended — starting a new one",
                            sanitize(conversationId), sanitize(schedule.getId()));
                } else if (!recordsScheduleGate(schedule, existing) && attemptNumber > 1) {
                    // A retry cannot swap the conversation: an earlier attempt of this
                    // occurrence may have timed out with its turn still running, and it
                    // can commit in this conversation later. The occurrence key is scoped
                    // to one conversation, so a new one would run the input a second time.
                    // The attempt fails (ungated reuse would run it outside the gate); the
                    // next occurrence starts the replacement.
                    throw new IllegalStateException("Schedule " + schedule.getId() + " carries an email approval gate that its persistent "
                            + "conversation " + conversationId + " does not record, and an earlier attempt of this occurrence may still "
                            + "commit there; the conversation is replaced at the next occurrence");
                } else if (!recordsScheduleGate(schedule, existing)) {
                    // The schedule carries an email gate its conversation does not record
                    // (it was started before a tainted request created the gate, by an edit
                    // or an older version): its turns would run under the conversation's
                    // gate, or none. A new conversation starts under the schedule's gate
                    // (createNewConversation) and records it; nothing is carried over.
                    LOGGER.infof("[SCHEDULE] Persistent conversation %s of schedule %s does not record the schedule's email "
                            + "approval gate — starting a new one under it", sanitize(conversationId), sanitize(schedule.getId()));
                } else if (!rollOverIfDue(schedule, conversationId, existing)) {
                    // Started by an earlier attempt of this occurrence (after a rollover or
                    // an ended conversation) only if its first step carries this run id; a
                    // conversation of earlier occurrences deducts nothing.
                    return ResolvedConversation.continuing(conversationId, false, occurrenceStartupSpend(existing, runId));
                } else if (Objects.equals(existing.getUserId(), scheduleUserId(schedule))) {
                    carriedProperties = conversationScopedProperties(existing);
                } else {
                    // The new conversation belongs to the schedule's CURRENT user. State
                    // written for someone else must not be handed to them.
                    LOGGER.infof("[SCHEDULE] Rolled-over conversation %s of schedule %s belongs to another user — "
                            + "its conversation properties are not carried", conversationId, schedule.getId());
                }
            }
        }

        // Create new and record it with a SINGLE-FIELD write.
        //
        // Never updateSchedule() from here. `schedule` is the copy findDueSchedules
        // returned BEFORE tryClaim ran, so its fireStatus is still PENDING, its claim
        // columns are empty and its nextFire is still the past due time. Writing the
        // whole object back therefore un-claimed the row in the middle of its own fire:
        // the next poll (15s by default, while a fire may run for minutes) matched it
        // again, claimed it again, and pushed a second concurrent turn into this very
        // same persistent conversation.
        String newConversationId = createNewConversation(schedule, env, runId);
        if (!carriedProperties.isEmpty()) {
            carryProperties(schedule, newConversationId, carriedProperties);
        }
        schedule.setPersistentConversationId(newConversationId);
        // A failed write fails the attempt before its turn is sent. Swallowed, the turn
        // went out in a conversation the row did not name: a turn that committed after
        // a timeout was then invisible to the retry, which started yet another
        // conversation, where the occurrence's key (scoped to one conversation) could
        // not stop the message from running twice. The write is fenced to this
        // attempt's claim, and one that matched no row fails the attempt the same way:
        // the schedule was deleted meanwhile, or its lease was taken over by an attempt
        // whose pointer this one must not overwrite.
        if (!scheduleStore.recordPersistentConversation(schedule.getId(), newConversationId, schedule.getFireId())) {
            throw new IllegalStateException("Could not record the persistent conversation of schedule " + schedule.getId()
                    + ": it no longer exists or this attempt no longer holds its claim");
        }
        // Shared with humans and other channels from now on, so never this fire's
        // alone.
        return new ResolvedConversation(newConversationId, true, false);
    }

    /**
     * The stored persistent conversation, or {@code null} when it no longer exists,
     * belongs to another agent or its id cannot name a conversation in this store —
     * a new one is started then, as before. One raw load: the step count, the state
     * and the properties all come from it, without converting every step into a
     * response snapshot.
     * <p>
     * Any OTHER failure propagates. A store that is briefly unreachable is not a
     * missing conversation: answering {@code null} there repointed the schedule at
     * a brand-new conversation, which orphaned the old one with its history and
     * properties for good. Propagated, it fails this fire, which the fire log
     * records and the retry/backoff path runs again against the same conversation.
     */
    private ConversationMemorySnapshot loadPersistentConversation(ScheduleConfiguration schedule, String conversationId)
            throws IResourceStore.ResourceStoreException {
        try {
            ConversationMemorySnapshot existing = conversationMemoryStore.loadConversationMemorySnapshot(conversationId);
            if (existing != null && Objects.equals(schedule.getAgentId(), existing.getAgentId())) {
                return existing;
            }
        } catch (IResourceStore.ResourceNotFoundException | IllegalArgumentException e) {
            // IllegalArgumentException: an id this store cannot parse (e.g. not an
            // ObjectId) can never load — that is permanent, not transient.
            LOGGER.debugf("[SCHEDULE] Persistent conversation %s cannot be loaded: %s", conversationId, e.getMessage());
        }
        LOGGER.infof("[SCHEDULE] Persistent conversation %s no longer valid for schedule %s, creating new", conversationId, schedule.getId());
        return null;
    }

    /**
     * Whether an attempt of the schedule's current occurrence may still land in its
     * persistent conversation: a retry is pending ({@code FAILED}) and the
     * conversation is running a turn or already holds the occurrence's turn. A
     * reset then would send the retry into a new conversation, where the
     * occurrence's key cannot find that turn, and the input would run twice. A
     * conversation that cannot be read counts as "may" (the reset is refused, not
     * the retry endangered). Never throws.
     * <p>
     * A running turn is asked of the conversation layer, not read from the store: a
     * plain {@code say} keeps {@code IN_PROGRESS} in memory only, so the stored
     * state of a conversation whose timed-out attempt is still running reads
     * {@code READY}. Once that turn has stopped and left no record of the
     * occurrence, the reset is allowed.
     * <p>
     * The record is looked up under every key the run's attempts can have used
     * ({@link #storedRunIdsOf}), not only the one a polled retry would use next: a
     * dead-lettered row whose last attempt was a manual fire committed that turn
     * under the click's own key.
     */
    public boolean occurrenceMayStillLandIn(ScheduleConfiguration schedule) {
        String conversationId = schedule != null ? schedule.getPersistentConversationId() : null;
        if (conversationId == null || conversationId.isBlank()) {
            return false;
        }
        try {
            if (conversationService.mayHaveLiveTurn(conversationId)) {
                return true;
            }
            ConversationMemorySnapshot existing = loadPersistentConversation(schedule, conversationId);
            if (existing == null) {
                return false;
            }
            if (existing.getConversationState() == ConversationState.IN_PROGRESS) {
                return true;
            }
            for (String runId : storedRunIdsOf(schedule)) {
                if (occurrenceRecordedIn(existing, runId)) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            LOGGER.warnf("[SCHEDULE] Could not read persistent conversation %s of schedule %s: %s", sanitize(conversationId),
                    sanitize(schedule.getId()), e.getMessage());
            return true;
        }
    }

    /**
     * How long {@link #endPersistentConversation} waits for its end to be decided.
     * The end stays queued after that and is decided when its turn comes.
     */
    private static final Duration END_WAIT = Duration.ofSeconds(5);

    /**
     * Ends the persistent conversation of a schedule that is being deleted or
     * reset, when it is idle ({@link #ROLLOVER_STATES}); returns whether it did
     * within {@link #END_WAIT}. The end runs in the conversation's turn order
     * ({@code IConversationService.endInTurnOrder}). One that is running or paused
     * on a human is left as it is, for the same reason a rollover leaves it, and so
     * is one the schedule does not own (another agent's, another user's, gone, or
     * the conversation an agent check-back was booked into: that one is the user's
     * chat, which the check-back only continues). Never throws.
     */
    public boolean endPersistentConversation(ScheduleConfiguration schedule) {
        String conversationId = schedule != null ? schedule.getPersistentConversationId() : null;
        if (conversationId == null || conversationId.isBlank()) {
            return false;
        }
        if (FollowUpTools.continuesBookersConversation(schedule)) {
            LOGGER.debugf("[SCHEDULE] Check-back %s continues conversation %s it did not create — not ended", sanitize(schedule.getId()),
                    sanitize(conversationId));
            return false;
        }
        try {
            ConversationMemorySnapshot existing = loadPersistentConversation(schedule, conversationId);
            if (existing == null || ownedByAnotherUser(existing, schedule) || !ROLLOVER_STATES.contains(existing.getConversationState())) {
                return false;
            }
            // Decided and written between the conversation's turns, not here: a plain say
            // keeps IN_PROGRESS in memory, so idle by the store is not idle, and a check
            // made here could not stop a turn admitted right after it — nor could the end
            // be taken back without risking an explicit end that landed meanwhile. A turn
            // queued before the end runs first; one queued after it finds it ENDED.
            boolean ended;
            try {
                ended = conversationService.endInTurnOrder(conversationId, ROLLOVER_STATES).get(END_WAIT.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                // Still queued behind a running turn; it is decided when its turn comes.
                LOGGER.infof("[SCHEDULE] The end of persistent conversation %s of schedule %s is queued behind its running turn",
                        sanitize(conversationId), sanitize(schedule.getId()));
                return false;
            }
            if (!ended) {
                LOGGER.infof("[SCHEDULE] Persistent conversation %s of schedule %s was not idle when its end came — not ended",
                        sanitize(conversationId), sanitize(schedule.getId()));
                return false;
            }
            LOGGER.infof("[SCHEDULE] Ended persistent conversation %s of schedule %s", sanitize(conversationId), sanitize(schedule.getId()));
            return true;
        } catch (Exception e) {
            LOGGER.warnf("[SCHEDULE] Could not end persistent conversation %s of schedule %s: %s", sanitize(conversationId),
                    sanitize(schedule.getId()), e.getMessage());
            return false;
        }
    }

    /**
     * Ends the persistent conversation when it has reached
     * {@link #persistentConversationMaxSteps} AND is idle; returns whether it did.
     * <p>
     * Idle is not optional. A persistent heartbeat is routinely AWAITING_HUMAN or
     * busy with a human chatting in it; ending it then would terminate the pending
     * approval (audited as a scheduler decision, announced to Slack), abort a
     * running resume, or have the human's in-flight turn refused against the ENDED
     * state. Such a fire keeps the conversation, and the existing skip path handles
     * it; the rollover happens on a later, idle fire.
     */
    private boolean rollOverIfDue(ScheduleConfiguration schedule, String conversationId, ConversationMemorySnapshot existing) {
        int steps = existing.getConversationSteps() != null ? existing.getConversationSteps().size() : 0;
        if (persistentConversationMaxSteps <= 0) {
            if (steps >= PERSISTENT_CONVERSATION_WARN_STEPS && reportedOversizedConversations.add(conversationId)) {
                LOGGER.warnf("[SCHEDULE] Persistent conversation %s of schedule %s has %d steps and keeps growing with every fire. "
                        + "A MongoDB document cannot exceed 16 MB; once it does, every fire is lost. Set "
                        + "eddi.schedule.persistent-conversation-max-steps to roll it over to a new conversation.",
                        conversationId, schedule.getId(), steps);
            }
            return false;
        }
        if (steps < persistentConversationMaxSteps) {
            return false;
        }
        if (!ROLLOVER_STATES.contains(existing.getConversationState())) {
            LOGGER.debugf("[SCHEDULE] Persistent conversation %s is at the rollover limit but %s — keeping it for now",
                    conversationId, existing.getConversationState());
            return false;
        }
        LOGGER.infof("[SCHEDULE] Persistent conversation %s of schedule %s reached %d steps (limit %d) — ending it and starting a "
                + "new one with its conversation properties; its history stays readable", conversationId, schedule.getId(), steps,
                persistentConversationMaxSteps);
        try {
            conversationService.endConversation(conversationId, "system:scheduler");
        } catch (Exception e) {
            // Rolling over anyway would leave the old conversation READY but orphaned
            // beside the new one. Keep it; the next idle fire tries again.
            LOGGER.warnf(e, "[SCHEDULE] Could not end persistent conversation %s of schedule %s for rollover — keeping it for now",
                    conversationId, schedule.getId());
            return false;
        }
        return true;
    }

    private static Map<String, Property> conversationScopedProperties(ConversationMemorySnapshot snapshot) {
        Map<String, Property> carried = new LinkedHashMap<>();
        if (snapshot.getConversationProperties() != null) {
            snapshot.getConversationProperties().forEach((key, property) -> {
                if (property != null && property.getScope() == Property.Scope.conversation) {
                    carried.put(key, property);
                }
            });
        }
        return carried;
    }

    /**
     * Writes the rolled-over conversation's {@code conversation}-scoped properties
     * into the new one, without replacing anything its own start turn set. Nothing
     * else can be writing the new conversation yet — only this fire knows its id —
     * and the write is revision-guarded anyway. Best effort: a failure costs the
     * carried state, not the fire.
     */
    private void carryProperties(ScheduleConfiguration schedule, String newConversationId, Map<String, Property> carried) {
        try {
            ConversationMemorySnapshot fresh = conversationMemoryStore.loadConversationMemorySnapshot(newConversationId);
            if (fresh == null || fresh.getConversationState() != ConversationState.READY) {
                LOGGER.warnf("[SCHEDULE] Conversation properties not carried into %s (schedule %s): it is not READY after its start turn",
                        newConversationId, schedule.getId());
                return;
            }
            carried.forEach(fresh.getConversationProperties()::putIfAbsent);
            conversationMemoryStore.storeConversationMemorySnapshot(fresh);
        } catch (Exception e) {
            LOGGER.warnf(e, "[SCHEDULE] Conversation properties not carried into %s (schedule %s)", newConversationId, schedule.getId());
        }
    }

    /**
     * Carries {@code maxCostPerFire} into the fire's turn, where the LLM spend gate
     * and the tool loop hold it to the conversation's spend before the turn plus
     * this allowance — the ceiling machinery an agent's
     * {@code maxCostPerConversationUsd} already uses, so a
     * {@code conversationStrategy=persistent} schedule is capped per fire, not for
     * its lifetime. It travels in the input, so it applies on whichever node runs
     * the turn. Zero or below means unlimited, as it always has (Postgres stores
     * {@code 0} as NULL, so the two cannot be told apart).
     */
    static void addMaxCostPerFire(InputData inputData, ScheduleConfiguration schedule) {
        addMaxCostPerFire(inputData, schedule.getMaxCostPerFire());
    }

    static void addMaxCostPerFire(InputData inputData, double allowance) {
        if (!(allowance > 0) || Double.isInfinite(allowance)) {
            return;
        }
        inputData.getContext().put(ScheduleConfiguration.CONTEXT_MAX_COST_PER_FIRE, new Context(Context.ContextType.object, allowance));
    }

    /**
     * The run a scheduled fire belongs to, for {@code toolQuotas} rules with
     * {@code window: "RUN"}: the schedule plus its last COMPLETED fire. Only
     * {@code markCompleted} moves {@code lastFired}; a failed attempt, its retries
     * and a manual retry of it all leave it where it was, so they count as one run
     * and a retry cannot re-run the tools an earlier attempt already ran. The next
     * due fire after a completion is a new run. (A per-attempt id - the fire log id
     * - gave every retry a fresh counter.)
     */
    static String runIdOf(ScheduleConfiguration schedule) {
        // The due time of the occurrence, read at claim time. A failed attempt keeps it
        // (markFailed only sets nextRetryAt), so its retries share one run id; every
        // other outcome moves it (completed, skipped, dismissed) or ends the
        // occurrence (a requeued dead letter is re-armed at "now" and so is a new
        // occurrence). lastFired is not used: a skipped fire does not move it, so the
        // next regular fire would have reused the id.
        Instant due = schedule.getNextFire();
        String run = schedule.getId() + "@" + (due == null ? "none" : Long.toString(due.toEpochMilli()));
        // A manual "fire now" is one click, not a retry of anything: its claim id is
        // unique.
        if (schedule.isManualFire()) {
            return schedule.getFireId() != null ? run + "#" + schedule.getFireId() : run;
        }
        // A polled retry of a failed manual fire (or the takeover of its expired claim)
        // belongs to that click's run, not to the regular occurrence: it keeps the id
        // the manual attempt recorded on the row before sending its turn, so it finds
        // that turn's key and conversation. Only a retry does: a PENDING row is a new
        // occurrence even when its due time did not move (a cron fired manually keeps
        // its next regular fire), and a record of another due time is another
        // occurrence's. The status is the one read before the claim.
        String recorded = schedule.getOccurrenceRunId();
        ScheduleConfiguration.FireStatus before = schedule.getFireStatus();
        if ((before == ScheduleConfiguration.FireStatus.FAILED || before == ScheduleConfiguration.FireStatus.CLAIMED) && recorded != null
                && recorded.startsWith(run + "#")) {
            return recorded;
        }
        return run;
    }

    /**
     * Every run id the attempts of a stored row's current run can have sent their
     * turns under, for a check made outside a fire (the reset). A fire knows its
     * one run id ({@link #runIdOf}); a row read later does not know which kind of
     * attempt ran last. The run of its due time always counts. So does the run id a
     * manual fire recorded on the row before sending its turn, when it belongs to
     * that due time and the row is still on that run
     * ({@link ScheduleConfiguration.FireStatus#holdsUnresolvedRun}) - including a
     * {@code DEAD_LETTERED} row, which {@link #runIdOf} never sees (a requeue makes
     * it {@code PENDING} first) and so never reads the record for. Both can hold a
     * turn: a polled attempt under the plain id, then a "fire now" of the failed
     * row under its own.
     */
    static List<String> storedRunIdsOf(ScheduleConfiguration schedule) {
        Instant due = schedule.getNextFire();
        String run = schedule.getId() + "@" + (due == null ? "none" : Long.toString(due.toEpochMilli()));
        String recorded = schedule.getOccurrenceRunId();
        ScheduleConfiguration.FireStatus status = schedule.getFireStatus();
        if (status != null && status.holdsUnresolvedRun() && recorded != null && recorded.startsWith(run + "#")) {
            return List.of(run, recorded);
        }
        return List.of(run);
    }

    /**
     * Whether a turn with this fire's idempotency key is already stored in the
     * conversation — the sign that a "skipped" retry was a duplicate of a turn that
     * did run. Never throws; anything unreadable is "not recorded".
     */
    private boolean turnAlreadyRecorded(String conversationId, String key) {
        if (turnIdempotency == null || conversationId == null || key == null) {
            return false;
        }
        try {
            ConversationMemorySnapshot snapshot = conversationMemoryStore.loadConversationMemorySnapshot(conversationId);
            return snapshot != null && turnIdempotency.isRecordedAtAnyTime(snapshot, key);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Set by the poller when it starts draining: interrupts then are not timeouts.
     */
    private volatile boolean draining;

    /**
     * From now on an interrupt of a fire is a shutdown drain and cancels nothing.
     */
    public void beginShutdown() {
        draining = true;
    }

    /**
     * Names the run on its turn, so a {@code toolQuotas} rule with
     * {@code window: "RUN"} counts per run even on a persistent conversation.
     */
    static void addFireId(InputData inputData, String fireId) {
        if (fireId == null || fireId.isBlank()) {
            return;
        }
        inputData.getContext().put(ScheduleConfiguration.CONTEXT_FIRE_ID, new Context(Context.ContextType.string, fireId));
    }

    private InputData buildInputData(ScheduleConfiguration schedule) {
        InputData inputData = new InputData();
        inputData.setStartedByAdminSchedule(startedByAdminSchedule(schedule));

        // For heartbeats, default message to "heartbeat" if unset
        String message = schedule.getMessage();
        if ((message == null || message.isBlank()) && schedule.getTriggerType() == TriggerType.HEARTBEAT) {
            message = "heartbeat";
        }
        // A check-back's message is a note a model wrote for itself: the turn it starts
        // is told so, instead of receiving it like something the user typed.
        boolean checkBack = FollowUpTools.isCheckBack(schedule);
        inputData.setInput(checkBack ? FollowUpTools.firedInput(message) : message);

        Map<String, Context> contextMap = new HashMap<>();
        if (checkBack) {
            // Which check-back in a row this is: the turn's own bookings count on from it.
            contextMap.put(ClientContextGuard.KEY_FOLLOW_UP_DEPTH,
                    new Context(Context.ContextType.string, String.valueOf(FollowUpTools.chainDepthOf(schedule))));
        }

        // Inject schedule context so the Agent knows this is a scheduled trigger
        Map<String, Object> scheduleContext = new LinkedHashMap<>();
        scheduleContext.put("trigger", schedule.getTriggerType() == TriggerType.HEARTBEAT ? "heartbeat" : "scheduled");
        scheduleContext.put("triggerType", schedule.getTriggerType().name());
        scheduleContext.put("scheduleId", schedule.getId());
        scheduleContext.put("scheduleName", schedule.getName());
        scheduleContext.put("fireId", schedule.getFireId());
        scheduleContext.put("fireTime", schedule.getNextFire() != null ? schedule.getNextFire().toString() : null);
        if (schedule.getCronExpression() != null) {
            scheduleContext.put("cronExpression", schedule.getCronExpression());
        }
        if (schedule.getHeartbeatIntervalSeconds() != null) {
            scheduleContext.put("heartbeatIntervalSeconds", schedule.getHeartbeatIntervalSeconds());
        }

        contextMap.put("schedule", new Context(Context.ContextType.object, scheduleContext));

        // Set userId context
        String userId = schedule.getUserId() != null ? schedule.getUserId() : DreamService.SCHEDULER_PLACEHOLDER_USER_ID;
        contextMap.put("userId", new Context(Context.ContextType.string, userId));
        String origin = TurnOrigin.fromMetadata(schedule.getMetadata());
        if (origin != null) {
            contextMap.put(TurnOrigin.CONTEXT_KEY, new Context(Context.ContextType.string, origin));
        }
        Set<String> ceiling = TurnToolCeiling.fromMetadata(schedule.getMetadata());
        if (ceiling != null) {
            contextMap.put(TurnToolCeiling.CONTEXT_KEY, TurnToolCeiling.toContext(ceiling));
        }

        inputData.setContext(contextMap);
        return inputData;
    }

    private static Environment resolveEnvironment(String envStr) {
        return ScheduleConfiguration.resolveEnvironment(envStr);
    }
}
