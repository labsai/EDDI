/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.continuation;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment.Readers;
import ai.labs.eddi.engine.lifecycle.IConversation;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.DiscussionAudience;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.IConversationMemory.IConversationStep;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ConversationStepSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ResultSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.WorkflowRunSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.memory.model.ContinuationArm;
import ai.labs.eddi.engine.memory.model.ContinuationWithdrawal;
import ai.labs.eddi.engine.memory.model.PendingContinuation;
import ai.labs.eddi.engine.memory.model.PendingContinuationCandidate;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.security.CallerTokenChainPolicy;
import ai.labs.eddi.engine.security.ClientContextGuard;
import ai.labs.eddi.engine.userevents.UserEvent;
import ai.labs.eddi.engine.userevents.UserEventAudience;
import ai.labs.eddi.engine.userevents.UserEventPublisher;
import ai.labs.eddi.integrations.email.EmailUserIdentity;
import ai.labs.eddi.integrations.slack.SlackUserIdentity;
import ai.labs.eddi.integrations.watch.WatchDelivery;
import ai.labs.eddi.integrations.webhook.WebhookEventHandler;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.UUID;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Self-continuation: a turn that emits the reserved
 * {@link IConversation#CONTINUE_CONVERSATION} action queues the next turn of
 * the same conversation, without user input, once it has been committed. A job
 * of many model calls becomes many ordinary turns — each traced, audited,
 * bounded by the turn deadline and persisted — and its phases are behaviour
 * rules routing on a property. The conversation is the job log.
 * <p>
 * <b>Three steps, at three moments of a turn.</b>
 * <ol>
 * <li>{@link #recordContinuationTurn} — from the turn's completion callback,
 * before the persist, exactly where the {@code Idempotency-Key} is recorded: a
 * continuation turn marks its step with its number
 * ({@value #STEP_NUMBER}).</li>
 * <li>{@link #decide} — still before the persist: whether the turn asked to
 * continue and may. The answer is written to the step — the number it scheduled
 * ({@value #STEP_NEXT}) or why it did not ({@value #STEP_REFUSED}) — so it is
 * part of the committed turn.</li>
 * <li>{@link #armIfDecided} — only after the turn was committed: a one-shot
 * schedule on the cluster-aware schedule machinery, which the poller claims and
 * {@code ContinuationFireHandler} turns into a turn.</li>
 * </ol>
 * Nothing is armed for a turn that paused, failed, was cancelled, lost its
 * lease or could not be stored: those never reach step 3.
 * <p>
 * <b>Crash recovery (an outbox).</b> Step 2 also leaves a
 * {@link PendingContinuation} on the memory, and the snapshot conversion writes
 * it at the top level of the stored conversation in the same document write as
 * the step. A node that dies between the commit and step 3 therefore leaves the
 * decision behind, and {@link ContinuationRecoverySweep} arms it from there
 * ({@link #recover}). Every decision gets an id of its own, stored in the step
 * ({@value #STEP_DECISION}) and in the record; the schedule's id is derived
 * from the conversation, the continuation number and that decision id
 * ({@link #scheduleId}) and written with
 * {@link IScheduleStore#createScheduleIfAbsent}, so the original arm, a retry
 * of it and any number of sweeping nodes write one row between them, while a
 * later decision of the same number (a turn that decides again before the
 * continuation ran) gets a row of its own. The record is marked handled once
 * its schedule is known to exist, removed when the conversation is ended or
 * cancelled ({@link #disarm}), and replaced by the next committed turn, which
 * derives it from its own step.
 * <p>
 * <b>Why a schedule and not the conversation coordinator's queue.</b> The
 * coordinator's queue is in memory: a continuation queued there dies with the
 * node. A one-shot schedule is a row in the database — it survives a restart,
 * exactly one node claims it (CAS, lease, fencing token), a failed fire is
 * retried with backoff and finally dead-lettered with its fire log, and the
 * turn it starts still goes through {@code say} and therefore through the
 * coordinator, the conversation lease, quotas and audit like any other. The
 * price is the poll interval ({@code eddi.schedule.poll-interval}, 15 s)
 * between two continuation turns.
 * <p>
 * <b>Bounds.</b> {@code maxContinuations} counts over the whole conversation:
 * the number of steps that carry {@value #STEP_NUMBER}. A turn that asks once
 * the count is reached is refused ({@code limit}). The conversation's cost
 * ceiling ({@code maxCostPerConversationUsd}) is checked before anything is
 * armed and again by every model call of the continuation turns, because it
 * sums {@code audit:cost} over every step.
 * <p>
 * Stateless; everything per conversation lives in its memory.
 */
@ApplicationScoped
public class ConversationContinuations {

    private static final Logger LOGGER = Logger.getLogger(ConversationContinuations.class);

    /** Attempts at writing a continuation's schedule after its turn committed. */
    static final int ARM_ATTEMPTS = 3;
    /** Pause before each retry of that write, times the attempt number. */
    static final long ARM_RETRY_BACKOFF_MS = 100;

    /** Step key: the number of the continuation this turn ran as. */
    public static final String STEP_NUMBER = "continuation:number";
    /** Step key: the number of the continuation this turn asked for and got. */
    public static final String STEP_NEXT = "continuation:next";
    /** Step key: why this turn's {@code CONTINUE_CONVERSATION} was ignored. */
    public static final String STEP_REFUSED = "continuation:refused";
    /**
     * Step key: the id of this step's decision to continue — what binds the outbox
     * record and the schedule to the step that decided, so a second decision of the
     * same number (or an undo back to an earlier one) is never mistaken for it.
     */
    public static final String STEP_DECISION = "continuation:decision";
    /**
     * Step key of a continuation turn: whether its chain was booked by an
     * administrator — see {@link #bookedByAdmin}.
     */
    public static final String STEP_BOOKED_BY_ADMIN = "continuation:bookedByAdmin";
    /**
     * Step key of a turn no signed-in person drove in a conversation no person
     * owns: no caller was bound to it, and the owner is the user id an inbound
     * channel minted ({@link #isChannelUser} — a Slack, email or webhook sender, or
     * a source watch). A chain such a turn starts is not re-checked against that
     * owner — see {@link #bookedByAdmin}.
     */
    public static final String STEP_STARTED_BY_NO_PERSON = "continuation:startedByNoPerson";

    /** Context key of a continuation turn, reserved for the engine. */
    public static final String CONTEXT_KEY = ClientContextGuard.KEY_SELF_CONTINUATION;

    /** Metadata key marking a continuation schedule. */
    public static final String METADATA_TYPE_KEY = "continuationType";
    /** Metadata value of {@link #METADATA_TYPE_KEY}. */
    public static final String METADATA_TYPE_VALUE = "conversation_continuation";
    /** Metadata key: the conversation to continue. */
    public static final String METADATA_CONVERSATION_ID_KEY = "conversationId";
    /** Metadata key: the number of the continuation the schedule runs. */
    public static final String METADATA_NUMBER_KEY = "continuationNumber";
    /** Metadata key: the agent's {@code maxContinuations} when it was armed. */
    public static final String METADATA_MAX_KEY = "maxContinuations";
    /** Metadata key: the id of the decision the schedule arms. */
    public static final String METADATA_DECISION_KEY = "continuationDecision";
    /**
     * Metadata key: the conversation's withdrawal epoch the decision was taken in
     * ({@link ContinuationWithdrawal#epoch()}). Absent on a schedule armed before
     * it existed, or by a node that does not know it.
     */
    public static final String METADATA_EPOCH_KEY = "continuationEpoch";

    /**
     * What {@link #disarm} returns when the withdrawal cannot be confirmed: the
     * stored outbox record could not be removed (the schedules are deleted, but the
     * recovery sweep could still arm the decision while the conversation stays
     * READY), the decision's row could not be fenced, or the delete failed while a
     * row that can still fire was found, or could not be ruled out.
     */
    public static final int WITHDRAWAL_FAILED = -1;

    /**
     * {@code disabledReason} of the row {@link #recover} writes: disabled until the
     * recovery has seen that the decision is still pending, and enabled from this
     * reason only ({@link IScheduleStore#transitionDisabledSchedule}).
     */
    public static final String DISABLED_ARMING = "continuation-arming";
    /**
     * {@code disabledReason} of the row of a decision {@link #disarm} withdrew,
     * written before the record is removed: a recovery that writes or enables the
     * row afterwards finds it taken.
     */
    public static final String DISABLED_WITHDRAWN = "continuation-withdrawn";
    /**
     * {@code disabledReason} of a row {@link #recover} wrote and takes back without
     * ever enabling it — the record no longer named its decision, or the
     * conversation left READY — just before it deletes the row. Not a cancel's
     * fence: an older fire that finds the newer decision's row in this state reads
     * that decision as never armed ({@link #supersession}), where
     * {@link #DISABLED_WITHDRAWN} retires it. Like that reason, it never fires and
     * is never enabled again; a delete that fails leaves it behind harmlessly.
     */
    public static final String DISABLED_ABANDONED = "continuation-abandoned";

    /**
     * How many of a conversation's continuation rows {@link #disarm} reads at first
     * ({@link #allRows} reads on when that is not all): a conversation holds at
     * most its latest spent continuation, the pending one and a recovery's row or
     * two.
     */
    static final int FENCE_SCAN_LIMIT = 100;

    /**
     * Metadata key: whether the chain was booked by an administrator acting in
     * their own conversation ({@link #bookedByAdmin}). Absent on a chain booked
     * before it existed. Engine-written only: a schedule write from outside that
     * carries the continuation marker is refused.
     */
    public static final String METADATA_BOOKED_BY_ADMIN_KEY = "bookedByAdmin";

    private static final String NAME_PREFIX = "continuation-";

    static final String METRIC_SCHEDULED = "eddi.continuation.scheduled";
    static final String METRIC_RUN = "eddi.continuation.run";
    static final String METRIC_REFUSED = "eddi.continuation.refused";
    static final String METRIC_RECOVERED = "eddi.continuation.recovered";
    static final String METRIC_DEFERRED = "eddi.continuation.deferred";

    /**
     * How long a fire deferred behind a newer, still unarmed decision
     * ({@link Supersession#DEFER}) waits before its schedule fires again. The
     * poller re-arms the one-shot this far ahead without counting a failure.
     */
    public static final Duration DEFER_INTERVAL = Duration.ofSeconds(30);

    /**
     * How long after its decision a record whose conversation has no descriptor is
     * kept for the descriptor to appear ({@link Recovery#AWAITING_DESCRIPTOR}). A
     * start turn writes its descriptor right after it stored its memory, and never
     * later than {@link #DESCRIPTOR_PUBLISH_LIMIT} after its decision (it discards
     * the conversation instead); one that has not done so a day later stopped in
     * between, and nothing can arm the decision of a conversation without an owner.
     * Past it the record is removed ({@link Recovery#NO_DESCRIPTOR}), so such
     * records do not pile up in the sweep's queue — the retention job, which starts
     * from ended conversations, never reaches them.
     */
    static final Duration DESCRIPTOR_WAIT_LIMIT = Duration.ofHours(24);

    /**
     * How long after its decision a start turn may still write its conversation's
     * descriptor: half of {@link #DESCRIPTOR_WAIT_LIMIT}. A start that stalled
     * longer between storing the decision and writing the descriptor discards the
     * conversation instead ({@link #descriptorWindowClosed}). So the sweep never
     * drops a decision whose start can still publish the descriptor and then stop
     * before its own arm — unless that one descriptor write itself takes longer
     * than the other half (twelve hours).
     */
    public static final Duration DESCRIPTOR_PUBLISH_LIMIT = DESCRIPTOR_WAIT_LIMIT.dividedBy(2);

    /**
     * Whether a start turn whose memory holds {@code memory}'s decision is past
     * {@link #DESCRIPTOR_PUBLISH_LIMIT} and must not write its descriptor any more.
     * {@code false} for a start that decided nothing.
     */
    public boolean descriptorWindowClosed(IConversationMemory memory) {
        // This component's clock: the one that stamped the decision's decidedAt.
        return descriptorWindowClosed(memory, clock.millis());
    }

    /**
     * {@link #descriptorWindowClosed(IConversationMemory)} at {@code nowMillis}.
     */
    static boolean descriptorWindowClosed(IConversationMemory memory, long nowMillis) {
        PendingContinuation pending = memory != null ? memory.getPendingContinuation() : null;
        Long decidedAt = pending != null ? pending.getDecidedAt() : null;
        return decidedAt != null && nowMillis - decidedAt > DESCRIPTOR_PUBLISH_LIMIT.toMillis();
    }

    /** The agent does not set {@code maxContinuations}. */
    public static final String REASON_DISABLED = "disabled";
    /** The conversation has used its {@code maxContinuations}. */
    public static final String REASON_LIMIT = "limit";
    /** The conversation's cost ceiling is reached. */
    public static final String REASON_COST_CEILING = "cost_ceiling";
    /** The turn did not settle READY (failed, ended, interrupted). */
    public static final String REASON_NOT_SETTLED = "not_settled";
    /** A group member's turn: the group orchestrates its members' turns. */
    public static final String REASON_GROUP_MEMBER = "group_member";
    /**
     * The turn works for a discussion other people read, or whose roster cannot be
     * read: the next turn would be a private one of the conversation's user. Also
     * decided at fire time, since a person can join after the booking.
     */
    public static final String REASON_SHARED_DISCUSSION = "shared_discussion";
    /** The schedule could not be written. */
    public static final String REASON_SCHEDULE_FAILED = "schedule_failed";
    /** At fire time: the conversation ended in between. */
    public static final String REASON_ENDED = "ended";
    /** At fire time: the conversation is waiting for a human decision. */
    public static final String REASON_AWAITING_HUMAN = "awaiting_human";
    /** At fire time: the conversation no longer exists (deleted, erased). */
    public static final String REASON_GONE = "gone";
    /** At fire time: GDPR Art. 18 restriction of processing. */
    public static final String REASON_RESTRICTED = "restricted";
    /** At fire time: the agent version is not deployed (retried). */
    public static final String REASON_UNDEPLOYED = "undeployed";
    /**
     * The continuation turn was interrupted (cancel, watchdog): the chain stops.
     */
    public static final String REASON_INTERRUPTED = "interrupted";
    /**
     * At fire time: the schedule's {@code userId} is not the conversation's owner.
     * The engine stamps the owner on every continuation it arms, so a mismatch is a
     * schedule the engine did not mint for this conversation; it never runs.
     */
    public static final String REASON_OWNER_MISMATCH = "owner_mismatch";
    /**
     * At fire time: a cancel or an end withdrew this continuation after its
     * schedule was claimed, or its schedule outlived the withdrawal (a delete that
     * failed, a recovery that raced the cancel).
     */
    public static final String REASON_WITHDRAWN = "withdrawn";
    /** At fire time: this continuation already ran (re-delivered schedule). */
    public static final String REASON_DUPLICATE = "duplicate";
    /**
     * At fire time: the stored conversation's pending decision is a different one,
     * so a newer turn decided again and that decision carries the job on; this
     * older decision's schedule must not drive a turn.
     */
    public static final String REASON_SUPERSEDED = "superseded";
    /**
     * At fire time, under enforced workspaces: the conversation's owner may no
     * longer {@code USE} its agent (the grant or share was withdrawn). The same
     * re-check every other scheduled fire gets; the chain stops.
     */
    public static final String REASON_ACCESS_REVOKED = "access_revoked";

    private final IScheduleStore scheduleStore;
    /**
     * Where the outbox record is cleared; {@code null} in tests that do not care.
     */
    private final IConversationMemoryStore memoryStore;
    private final MeterRegistry meterRegistry;
    private final Clock clock;

    /**
     * Tells the owner's tabs when a job's last turn ran ({@code GET /me/events}).
     * Field-injected so the constructors keep their signatures; {@code null} in
     * tests that build this class by hand, which then announce nothing.
     */
    @Inject
    UserEventPublisher userEventPublisher;

    /**
     * Whether {@link ContinuationRecoverySweep} runs — then a schedule write that
     * failed does not end the job, because the sweep arms the next turn from the
     * stored decision. Field-injected for the same reason as the publisher;
     * {@code false} in tests that build this class by hand.
     */
    @ConfigProperty(name = "eddi.continuation.recovery.enabled", defaultValue = "true")
    boolean recoveryEnabled;

    /**
     * The sweep's grace period and interval: together they bound how long a fire
     * waits behind a newer decision that is not armed yet ({@link #supersession}).
     * Field-injected like {@link #recoveryEnabled}; the defaults hold in tests that
     * build this class by hand.
     */
    @ConfigProperty(name = "eddi.continuation.recovery.grace-period", defaultValue = "60s")
    Duration recoveryGracePeriod = Duration.ofSeconds(60);

    @ConfigProperty(name = "eddi.continuation.recovery.interval", defaultValue = "60s")
    Duration recoveryInterval = Duration.ofSeconds(60);

    /**
     * Where {@link #recover} checks that the conversation has its descriptor before
     * it arms anything. Field-injected for the same reason as the publisher;
     * {@code null} in tests that build this class by hand, which then skip the
     * check.
     */
    @Inject
    IConversationDescriptorStore conversationDescriptorStore;

    /**
     * Who reads the discussion a turn was handed over from
     * ({@link #sharedDiscussionBehind}). Field-injected for the same reason as the
     * publisher; without it such a discussion counts as shared.
     */
    @Inject
    Instance<TeamLibraryEnvironment> teamLibraryEnvironment;

    @Inject
    public ConversationContinuations(IScheduleStore scheduleStore, IConversationMemoryStore memoryStore, MeterRegistry meterRegistry) {
        this(scheduleStore, memoryStore, meterRegistry, Clock.systemUTC());
    }

    /** Without the memory store: the outbox record is never cleared (tests). */
    public ConversationContinuations(IScheduleStore scheduleStore, MeterRegistry meterRegistry) {
        this(scheduleStore, null, meterRegistry, Clock.systemUTC());
    }

    ConversationContinuations(IScheduleStore scheduleStore, MeterRegistry meterRegistry, Clock clock) {
        this(scheduleStore, null, meterRegistry, clock);
    }

    ConversationContinuations(IScheduleStore scheduleStore, IConversationMemoryStore memoryStore, MeterRegistry meterRegistry, Clock clock) {
        this.scheduleStore = scheduleStore;
        this.memoryStore = memoryStore;
        this.meterRegistry = meterRegistry;
        this.clock = clock;
    }

    // --- step 1: the continuation turn marks itself
    // -------------------------------

    /**
     * Marks the current step as continuation {@code inputData.continuationNumber} —
     * called before the turn is persisted, and only for a turn that settled (a
     * failed or interrupted one is not marked, so its retry runs it again). The
     * marker is written by the engine, never taken from client data: it is what
     * makes a re-delivered continuation a no-op and what {@code maxContinuations}
     * counts.
     */
    public static void recordContinuationTurn(IWritableConversationStep step, InputData inputData) {
        if (step == null || inputData == null || inputData.getContinuationNumber() == null) {
            return;
        }
        var marker = new Data<Object>(STEP_NUMBER, inputData.getContinuationNumber());
        marker.setPublic(false);
        step.storeData(marker);
        if (inputData.getContinuationBookedByAdmin() != null) {
            var booked = new Data<Object>(STEP_BOOKED_BY_ADMIN, inputData.getContinuationBookedByAdmin());
            booked.setPublic(false);
            step.storeData(booked);
        }
    }

    // --- step 2: decide, before the persist
    // ---------------------------------------

    /**
     * Whether the turn that just ran asked to continue, and may. Writes the outcome
     * to the current step — {@value #STEP_NEXT} with the number to run, or
     * {@value #STEP_REFUSED} with the reason — so it is stored with the turn. A
     * refusal is logged at WARN and counted as
     * {@code eddi.continuation.refused{reason}}.
     * <p>
     * An approved continuation is also recorded on the memory as its
     * {@link PendingContinuation} — the outbox record that is stored with the turn
     * and that the recovery sweep arms from if this node never reaches
     * {@link #armIfDecided}.
     *
     * @param environment
     *            the environment the turn runs in, recorded for a recovered arm
     * @return the number of the continuation to arm after the commit, or
     *         {@code null} when there is none
     */
    public Integer decide(IConversationMemory memory, Environment environment) {
        IWritableConversationStep step = memory != null ? memory.getCurrentStep() : null;
        if (memory != null) {
            // Never carry a record decided by an earlier step into this turn's write.
            memory.setPendingContinuation(null);
        }
        if (step == null || !requested(step)) {
            return null;
        }
        ContinuationPolicy policy = memory.getContinuationPolicy();
        int used = usedContinuations(memory);
        if (memory.isCancelled() && policy != null && policy.enabled()) {
            // A cancel that reached the turn after its pipeline finished: the job is
            // stopped, so its decision must not reach the store, where the recovery
            // sweep would arm it.
            var refused = new Data<Object>(STEP_REFUSED, REASON_INTERRUPTED);
            refused.setPublic(false);
            step.storeData(refused);
            refuse(REASON_INTERRUPTED, memory.getConversationId(), "the turn was cancelled before it was stored");
            return null;
        }
        String reason = refusalReason(memory, step, policy, used);
        if (reason != null) {
            var refused = new Data<Object>(STEP_REFUSED, reason);
            refused.setPublic(false);
            step.storeData(refused);
            refuse(reason, memory.getConversationId(), detail(reason, policy, used));
            return null;
        }
        int next = used + 1;
        String decisionId = UUID.randomUUID().toString();
        var scheduled = new Data<Object>(STEP_NEXT, next);
        scheduled.setPublic(false);
        step.storeData(scheduled);
        var decision = new Data<Object>(STEP_DECISION, decisionId);
        decision.setPublic(false);
        step.storeData(decision);
        var pending = new PendingContinuation(next, policy.maxContinuations(), policy.input(),
                environment != null ? environment.toString() : null, clock.millis(), decisionId, bookingOf(step, memory.getUserId()));
        pending.setEpoch(epochOf(memory));
        memory.setPendingContinuation(pending);
        return next;
    }

    /**
     * The withdrawal epoch the turn loaded its conversation in: what a decision of
     * it carries. A cancel that lands while the turn runs — on whichever node —
     * raises the stored one, so the decision is outdated the moment it is stored.
     */
    private static long epochOf(IConversationMemory memory) {
        ContinuationWithdrawal withdrawal = memory.getContinuationWithdrawal();
        return withdrawal != null ? withdrawal.epoch() : 0L;
    }

    /** {@link #decide(IConversationMemory, Environment)} without an environment. */
    public Integer decide(IConversationMemory memory) {
        return decide(memory, null);
    }

    /**
     * The outbox record to store with the memory's current step: the one
     * {@link #decide} recorded while the step still carries the matching
     * {@value #STEP_NEXT} and {@value #STEP_DECISION}, {@code null} when the step
     * did not decide to continue. The decision id, not the number, is what binds
     * the two: after an undo, a record of the undone turn's decision never rides
     * along with an earlier step that decided the same number. Called by the
     * snapshot conversion on every write, which is what removes a record once a
     * later step is committed.
     * <p>
     * Only {@link #decide} creates a record. A memory whose record was removed (a
     * cancel, an end, a sweep that found the conversation not READY) keeps it
     * removed on a re-store of the same step: rebuilding it from the step would
     * hand the sweep a job that was stopped.
     */
    public static PendingContinuation pendingOf(IConversationMemory memory) {
        IConversationStep step = memory != null ? memory.getCurrentStep() : null;
        IData<Object> next = step != null ? step.getData(STEP_NEXT) : null;
        if (next == null || !(next.getResult() instanceof Number number)) {
            return null;
        }
        PendingContinuation recorded = memory.getPendingContinuation();
        return recorded != null && recorded.getNumber() != null && recorded.getNumber() == number.intValue()
                && Objects.equals(recorded.getDecisionId(), decisionOf(step)) ? recorded : null;
    }

    /** The decision id the step stored with its {@value #STEP_NEXT}, if any. */
    private static String decisionOf(IConversationStep step) {
        IData<Object> decision = step.getData(STEP_DECISION);
        return decision != null && decision.getResult() instanceof String id ? id : null;
    }

    private String refusalReason(IConversationMemory memory, IConversationStep step, ContinuationPolicy policy, int used) {
        if (policy == null || !policy.enabled()) {
            return REASON_DISABLED;
        }
        if (memory.getConversationState() != ConversationState.READY) {
            return REASON_NOT_SETTLED;
        }
        if (step.getData(MemoryKeys.CONTEXT_PREFIX + ":" + ClientContextGuard.KEY_GROUP_CONVERSATION_ID) != null) {
            return REASON_GROUP_MEMBER;
        }
        if (used >= policy.maxContinuations()) {
            return REASON_LIMIT;
        }
        OptionalDouble ceiling = memory.getConversationCostCeilingUsd();
        if (ceiling != null && ceiling.isPresent() && Double.isFinite(ceiling.getAsDouble()) && ceiling.getAsDouble() >= 0
                && conversationCost(memory) >= ceiling.getAsDouble()) {
            return REASON_COST_CEILING;
        }
        // Last, because it may read the discussion.
        var snapshot = ConversationMemoryUtilities.convertConversationMemory(memory);
        List<ConversationStepSnapshot> steps = snapshot.getConversationSteps();
        // A store that does not answer now does not end the job: the fire asks again
        // before anything runs.
        return !steps.isEmpty() && readersBehind(steps, List.of(steps.getLast())) == Readers.OTHERS ? REASON_SHARED_DISCUSSION : null;
    }

    /**
     * Who reads the discussion the job that continues with {@code number} works for
     * ({@link Readers#STARTER_ONLY} when it works for none) — asked when its
     * schedule fires. The step that booked it is the one with the schedule's
     * decision id; a schedule without one is matched by the number.
     */
    Readers readersOfJob(ConversationMemorySnapshot snapshot, int number, String decisionId) {
        List<ConversationStepSnapshot> steps = snapshot.getConversationSteps();
        if (steps == null) {
            return Readers.STARTER_ONLY;
        }
        List<ConversationStepSnapshot> booked = decisionId == null
                ? List.of()
                : steps.stream().filter(step -> step != null && decisionId.equals(DiscussionAudience.stored(step, STEP_DECISION))).toList();
        return readersBehind(steps, booked.isEmpty() ? bookedBy(steps, number) : booked);
    }

    /**
     * Who reads the discussion that a job at one of the steps {@code at} was handed
     * over from. Only the turn that was handed over names the discussion; a
     * continuation turn names none, so the chain is followed back to it. The same
     * number can have been decided by more than one step (a decision replaced by a
     * newer turn's): all of them are followed, so the answer never misses the one
     * that counts.
     */
    private Readers readersBehind(List<ConversationStepSnapshot> steps, List<ConversationStepSnapshot> at) {
        Readers readers = Readers.STARTER_ONLY;
        Deque<ConversationStepSnapshot> open = new ArrayDeque<>(at);
        Set<Integer> followed = new HashSet<>();
        Set<String> asked = new HashSet<>();
        while (!open.isEmpty()) {
            ConversationStepSnapshot step = open.pop();
            String discussionId = DiscussionAudience.handedOverFrom(step);
            if (discussionId != null && DiscussionAudience.recordedShared(step)) {
                return Readers.OTHERS;
            }
            if (discussionId != null && asked.add(discussionId)) {
                Readers now = TeamLibraryEnvironment.readersOf(teamLibraryEnvironment, discussionId);
                if (now == Readers.OTHERS) {
                    return now;
                }
                if (now == Readers.UNKNOWN) {
                    readers = now;
                }
            }
            if (DiscussionAudience.stored(step, STEP_NUMBER) instanceof Number ranAs && followed.add(ranAs.intValue())) {
                open.addAll(bookedBy(steps, ranAs.intValue()));
            }
        }
        return readers;
    }

    /** The stored steps that decided to continue with {@code number}. */
    private static List<ConversationStepSnapshot> bookedBy(List<ConversationStepSnapshot> steps, int number) {
        return steps.stream()
                .filter(step -> step != null && DiscussionAudience.stored(step, STEP_NEXT) instanceof Number next && next.intValue() == number)
                .toList();
    }

    private static String detail(String reason, ContinuationPolicy policy, int used) {
        return switch (reason) {
            case REASON_DISABLED -> "the agent does not set maxContinuations";
            case REASON_LIMIT -> "the conversation has used " + used + " of its " + policy.maxContinuations() + " continuations";
            case REASON_COST_CEILING -> "the conversation's cost ceiling (maxCostPerConversationUsd) is reached";
            case REASON_NOT_SETTLED -> "the turn did not settle READY";
            case REASON_GROUP_MEMBER -> "a group member's turn cannot continue itself; the group orchestrates its members";
            case REASON_SHARED_DISCUSSION -> "the turn works for a discussion other people read, or whose participants nobody can name any more; "
                    + "the next turn would be a private one of the conversation's user";
            default -> reason;
        };
    }

    /** Whether the current step's actions contain the reserved action. */
    static boolean requested(IConversationStep step) {
        IData<List<String>> actions = step.getLatestData(MemoryKeys.ACTIONS);
        List<String> result = actions != null ? actions.getResult() : null;
        return result != null && result.contains(IConversation.CONTINUE_CONVERSATION);
    }

    /**
     * Whether continuation {@code number} runs with credentials withheld, because
     * the step that asked for it did
     * ({@link CallerTokenChainPolicy#recordWithheld}). Read from that step rather
     * than from the schedule: every writer of the schedule, a recovery included,
     * would have to repeat it. A number whose continuation never ran is asked for
     * again: the newest step decides (index 0). Withheld as well when no step of
     * the loaded conversation asked for it (a lagging read), since then nothing
     * says how it ran.
     */
    public static boolean decidedWithheld(IConversationMemory memory, int number) {
        var steps = memory.getAllSteps();
        for (int i = 0; steps != null && i < steps.size(); i++) {
            IConversationStep step = steps.get(i);
            IData<Object> next = step.getData(STEP_NEXT);
            if (next != null && next.getResult() instanceof Number asked && asked.intValue() == number) {
                return CallerTokenChainPolicy.ranWithheld(step);
            }
        }
        return true;
    }

    /**
     * How many continuation turns the conversation has run: steps carrying the
     * marker.
     */
    public static int usedContinuations(IConversationMemory memory) {
        var steps = memory.getAllSteps();
        if (steps == null) {
            return 0;
        }
        int count = 0;
        for (IData<Object> marker : steps.<Object>getExactDataPerStep(STEP_NUMBER)) {
            if (marker != null && marker.getResult() instanceof Number) {
                count++;
            }
        }
        return count;
    }

    /**
     * The sum of every step's {@code audit:cost} — what the cost ceiling compares.
     */
    static double conversationCost(IConversationMemory memory) {
        var steps = memory.getAllSteps();
        if (steps == null) {
            return 0.0;
        }
        double total = 0.0;
        for (IData<Object> cost : steps.<Object>getExactDataPerStep(MemoryKeys.AUDIT_COST)) {
            if (cost != null && cost.getResult() instanceof Number n && Double.isFinite(n.doubleValue())) {
                total += n.doubleValue();
            }
        }
        return total;
    }

    // --- step 3: arm, after the commit
    // --------------------------------------------

    /**
     * Arms the continuation {@link #decide} wrote to the current step — called only
     * once the turn has been committed. A one-shot schedule due now: the next poll
     * claims it. Never throws: a schedule that cannot be written is logged and
     * counted ({@code schedule_failed}); the committed turn stands, and the
     * recovery sweep arms the schedule from the stored decision.
     * <p>
     * <b>Spent rows.</b> A fired one-shot is disabled, not deleted, so every
     * continuation that ran would stay behind under the conversation's schedule
     * name, with its fire log. Before writing the next schedule — and on the last
     * continuation turn of a job, which writes none — the used-up ones are pruned
     * ({@link IScheduleStore#deleteUsedUpOneShotsByName}). The row of the
     * continuation that is running now is still claimed and is kept, so a
     * conversation holds at most its latest spent continuation and the pending one.
     * A prune that fails is logged and never stops the arm.
     * <p>
     * <b>A row that is there already.</b> The row's id is derived from the
     * decision, so it may exist before this arm writes it: an earlier attempt of
     * the write landed, or a recovery sweep wrote it. A recovery writes it disabled
     * ({@link #DISABLED_ARMING}), and this arm enables that row itself under the
     * recovery's own rule — only while the stored record still names this decision,
     * and only from {@link #DISABLED_ARMING} — so the decision never waits on that
     * sweep finishing. A row a cancel took ({@link #DISABLED_WITHDRAWN}, or
     * deleted) is never armed.
     *
     * @return whether the decision's schedule can fire (or has fired): written or
     *         enabled here, or enabled already; {@code false} when nothing can fire
     *         it, or when the recovery sweep that wrote its disabled row decides
     */
    public boolean armIfDecided(String conversationId, IConversationMemory memory, Environment environment) {
        IWritableConversationStep step = memory != null ? memory.getCurrentStep() : null;
        if (conversationId == null || step == null) {
            return false;
        }
        IData<Object> next = step.getData(STEP_NEXT);
        if (next == null || !(next.getResult() instanceof Number number)) {
            if (step.getData(STEP_NUMBER) != null) {
                // The last continuation turn of a job arms nothing: prune here, or the
                // continuation before it would stay behind for good.
                pruneUsedUp(conversationId);
                announceFinished(conversationId, memory, step);
            }
            return false;
        }
        ContinuationPolicy policy = memory.getContinuationPolicy();
        String decisionId = decisionOf(step);
        if (memory.isCancelled()) {
            // A cancel that signalled this turn found no schedule to withdraw yet; the
            // job it cancelled must not queue its next turn now — nor leave the stored
            // outbox record behind for the recovery sweep to arm.
            tryWithdrawDecision(conversationId, number.intValue(), decisionId);
            refuse(REASON_INTERRUPTED, conversationId, "the turn was cancelled before its continuation was armed");
            return false;
        }
        pruneUsedUp(conversationId);
        boolean existingRow = false;
        try {
            var schedule = schedule(conversationId, memory.getAgentId(), memory.getUserId(),
                    environment != null ? environment.toString() : null, number.intValue(), policy.maxContinuations(), policy.input(),
                    decisionId, bookedByAdmin(step, memory.getUserId()), epochOf(memory));
            if (!createWithRetry(schedule)) {
                existingRow = true;
                Boolean armed = armExistingRow(conversationId, schedule.getId(), number.intValue(), decisionId);
                if (armed == null) {
                    // A recovery's disabled row, and the record no longer names this
                    // decision: the sweep that wrote the row settles it.
                    LOGGER.infof("Continuation %d of conversation %s is left to the recovery sweep that wrote its schedule",
                            number.intValue(), sanitize(conversationId));
                    return false;
                }
                if (!armed) {
                    refuse(REASON_INTERRUPTED, conversationId, "the continuation was withdrawn before it was armed");
                    return false;
                }
            }
            if (withdrawnMeanwhile(conversationId, armOf(schedule))) {
                // A cancel this turn was never told of — it reached another node — came
                // before the row existed, or is deleting the rows right now. The fire
                // would refuse the row all the same.
                deleteQuietly(schedule.getId());
                refuse(REASON_INTERRUPTED, conversationId, "the continuation was withdrawn while its turn ran");
                return false;
            }
            if (memory.isCancelled()) {
                // The cancel landed while the schedule was being written: its disarm
                // ran before the row existed, so withdraw the row here. Only this arm's
                // own decision: the flag also stands for a lost lease, and by now the new
                // holder may have committed and armed a newer decision, whose record
                // and schedule a withdrawal by conversation would remove.
                PendingContinuation attempted = pendingOf(memory);
                disarmDecision(conversationId, memory.getAgentId(), memory.getUserId(), attempted != null
                        ? attempted
                        : new PendingContinuation(number.intValue(), policy.maxContinuations(), policy.input(),
                                environment != null ? environment.toString() : null, null, decisionId));
                refuse(REASON_INTERRUPTED, conversationId, "the turn was cancelled while its continuation was armed");
                return false;
            }
            meterRegistry.counter(METRIC_SCHEDULED).increment();
            LOGGER.infof("Continuation %d of %d scheduled for conversation %s", number.intValue(), policy.maxContinuations(),
                    sanitize(conversationId));
            return true;
        } catch (Exception e) {
            if (existingRow) {
                // The decision's row exists, and reading or enabling it failed: whether it
                // can fire is unknown. It may well fire (an earlier attempt of this write
                // landed enabled), so the job is neither retired nor announced as ended;
                // the record stays for the recovery sweep.
                refuse(REASON_SCHEDULE_FAILED, conversationId, "the state of the continuation's existing schedule could not be read: "
                        + e.getMessage());
                LOGGER.warnf("Continuation %d of conversation %s has a schedule whose state could not be read; its end is not announced",
                        number.intValue(), sanitize(conversationId));
                return false;
            }
            refuse(REASON_SCHEDULE_FAILED, conversationId, "the schedule could not be written: " + e.getMessage());
            if (recoveryWillArm(memory, number.intValue())) {
                // Not the end of the job: the decision is stored with the committed step,
                // and the recovery sweep arms the next turn from it. Announcing
                // job.finished now would be followed by the job carrying on.
                LOGGER.infof("Continuation %d of conversation %s is left to the recovery sweep", number.intValue(), sanitize(conversationId));
            } else if (!confirmedNoRow(scheduleId(conversationId, number.intValue(), decisionId))) {
                // An attempt of the write may have committed before it reported a failure:
                // the row is there (and can fire), or whether it is cannot be read. The job
                // is then neither retired nor announced as ended — the owner must not hear
                // it finished and then see it run.
                LOGGER.warnf("Continuation %d of conversation %s may have been scheduled by a write that reported a failure; its end "
                        + "is not announced", number.intValue(), sanitize(conversationId));
            } else {
                // Nothing will fire the next turn: the job stops here as surely as at its
                // limit, so its owner hears that it ended, and why. The decision is
                // retired first, so a sweep switched on later cannot arm a job its
                // owner was told had finished. A decision that could not be retired is
                // still armable, so its end is not announced: telling the owner the job
                // finished and then running it would be the worse of the two.
                if (tryWithdrawDecision(conversationId, number.intValue(), decisionId) != null) {
                    announceFinished(conversationId, memory, REASON_SCHEDULE_FAILED);
                } else {
                    LOGGER.warnf("Continuation %d of conversation %s could neither be armed nor retired; its end is not announced, "
                            + "since a recovery sweep could still arm it", number.intValue(), sanitize(conversationId));
                }
            }
            return false;
        }
    }

    /**
     * Whether a read from the primary confirms that the decision's row does not
     * exist; {@code false} when it exists or the read fails.
     */
    private boolean confirmedNoRow(String scheduleId) {
        try {
            return readRow(scheduleId) == null;
        } catch (Exception e) {
            LOGGER.debugf("Could not read the continuation schedule %s: %s", sanitize(scheduleId), e.toString());
            return false;
        }
    }

    /**
     * Whether the recovery sweep will arm this continuation after a failed write:
     * the sweep runs, the record can be stored and read back, and the memory holds
     * the unhandled record of exactly this decision.
     */
    private boolean recoveryWillArm(IConversationMemory memory, int number) {
        PendingContinuation pending = memory.getPendingContinuation();
        return recoveryEnabled && memoryStore != null && pending != null && pending.getNumber() != null && pending.getNumber() == number
                && pending.getDecidedAt() != null;
    }

    /**
     * The job ended: this continuation turn committed and asks for no successor —
     * it finished its work, reached its limit or its cost ceiling. Raises
     * {@code job.finished} for the conversation's owner, with the refusal reason as
     * its state when there is one ({@code limit}, {@code cost_ceiling}, …) and
     * {@code done} otherwise. A next turn that was decided but whose schedule could
     * not be written ends the job too, with state {@code schedule_failed}, and its
     * record is removed — unless the recovery sweep will arm it
     * ({@link #recoveryWillArm}). Never throws.
     */
    private void announceFinished(String conversationId, IConversationMemory memory, IWritableConversationStep step) {
        String reason;
        try {
            IData<Object> refused = step.getData(STEP_REFUSED);
            reason = refused != null && refused.getResult() instanceof String r && !r.isBlank() ? r : null;
        } catch (RuntimeException e) {
            reason = null;
        }
        announceFinished(conversationId, memory, reason != null ? reason : "done");
    }

    private void announceFinished(String conversationId, IConversationMemory memory, String state) {
        UserEventPublisher publisher = userEventPublisher;
        if (publisher == null) {
            return;
        }
        try {
            publisher.publish(UserEvent.of(UserEvent.KIND_JOB_FINISHED).withSurface(UserEvent.SURFACE_REGULAR)
                    .withConversation(conversationId, memory.getAgentId()).withJob(UserEvent.JOB_CONTINUATION, null).withState(state),
                    UserEventAudience.principal(memory.getUserId()));
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not announce the end of the job of conversation %s: %s", sanitize(conversationId), e.getMessage());
        }
    }

    /**
     * Deletes the conversation's used-up continuation schedules, with their fire
     * logs. Never throws: a failure is logged and the arm goes on.
     */
    private void pruneUsedUp(String conversationId) {
        try {
            scheduleStore.deleteUsedUpOneShotsByName(scheduleName(conversationId));
        } catch (Exception e) {
            LOGGER.warnf("Could not prune the used-up continuations of conversation %s: %s", sanitize(conversationId), e.toString());
        }
    }

    /**
     * The one-shot schedule of continuation {@code number}, due now, under the id
     * derived from its decision ({@link #scheduleId}), carrying the chain's
     * {@link #METADATA_BOOKED_BY_ADMIN_KEY} unless {@code bookedByAdmin} is
     * {@code null} (a chain whose fires are not re-checked against the owner).
     * Every writer of a decision's row builds it here — the arm, a recovery and a
     * cancel's fence — and the first write wins
     * ({@link IScheduleStore#createScheduleIfAbsent}), so they all stamp the same
     * marker.
     */
    private ScheduleConfiguration schedule(String conversationId, String agentId, String userId, String environment, int number,
                                           Integer max, String input, String decisionId, Boolean bookedByAdmin, Long epoch) {
        Instant now = clock.instant();
        var schedule = new ScheduleConfiguration();
        schedule.setId(scheduleId(conversationId, number, decisionId));
        schedule.setName(scheduleName(conversationId));
        schedule.setAgentId(agentId);
        schedule.setEnvironment(environment);
        // Erasure deletes a user's schedules by userId: a pending continuation of an
        // erased user goes with them.
        schedule.setUserId(userId);
        schedule.setMessage(input != null ? input : "");
        schedule.setOneTimeAt(now.toString());
        schedule.setNextFire(now);
        schedule.setEnabled(true);
        schedule.setCreatedAt(now);
        schedule.setMetadata(metadata(conversationId, number, max != null ? max : 0, decisionId));
        if (bookedByAdmin != null) {
            schedule.getMetadata().put(METADATA_BOOKED_BY_ADMIN_KEY, bookedByAdmin);
        }
        if (epoch != null) {
            schedule.getMetadata().put(METADATA_EPOCH_KEY, epoch);
        }
        return schedule;
    }

    /**
     * The booking classification {@link #decide} stores in the outbox record
     * ({@link PendingContinuation#getBooking()}): what {@link #bookedByAdmin}
     * answers for the deciding step, so a recovered arm stamps what the turn's own
     * arm would have. {@code null} from {@link #bookedByAdmin} is recorded as
     * {@link PendingContinuation#BOOKING_CHANNEL} only while the owner is a
     * {@linkplain #isChannelUser channel user}; for anybody else it is a chain
     * booked before the marker existed, and the record says
     * {@link PendingContinuation#BOOKING_PERSON} — a recovered link of it is
     * re-checked.
     */
    static String bookingOf(IConversationStep step, String owner) {
        Boolean bookedByAdmin = bookedByAdmin(step, owner);
        if (Boolean.TRUE.equals(bookedByAdmin)) {
            return PendingContinuation.BOOKING_ADMIN;
        }
        return bookedByAdmin == null && isChannelUser(owner) ? PendingContinuation.BOOKING_CHANNEL : PendingContinuation.BOOKING_PERSON;
    }

    /**
     * The {@link #METADATA_BOOKED_BY_ADMIN_KEY} of the schedule a recovery writes
     * from a stored outbox record — never more lenient than the record allows:
     * {@code true} for {@link PendingContinuation#BOOKING_ADMIN}; {@code null} (no
     * re-check) only for {@link PendingContinuation#BOOKING_CHANNEL} in a
     * conversation whose owner is a {@linkplain #isChannelUser channel user};
     * {@code false} — the owner is re-checked at every fire — for everything else,
     * a record written before the classification existed and one this version does
     * not know included. A schedule without the marker is what the fire handler
     * exempts, so a recovered chain must never end up without it by accident.
     */
    static Boolean recoveredBookedByAdmin(PendingContinuation pending, String owner) {
        String booking = pending != null ? pending.getBooking() : null;
        if (PendingContinuation.BOOKING_ADMIN.equals(booking)) {
            return Boolean.TRUE;
        }
        if (PendingContinuation.BOOKING_CHANNEL.equals(booking) && isChannelUser(owner)) {
            return null;
        }
        return Boolean.FALSE;
    }

    /**
     * The id of the schedule of one decision to run continuation {@code number}: a
     * name-based UUID of the conversation, the number and the decision id. Every
     * writer of that decision derives the same id, and
     * {@link IScheduleStore#createScheduleIfAbsent} lets only the first one write
     * the row. A later decision of the same number has another id, so it never
     * mistakes the row of an earlier one — still firing, spent or dead-lettered —
     * for its own; the fire's once-only check ({@link #ranIn}) still runs the
     * number once.
     */
    public static String scheduleId(String conversationId, int number, String decisionId) {
        String name = NAME_PREFIX + conversationId + ":" + number + (decisionId != null ? ":" + decisionId : "");
        return UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8)).toString();
    }

    /**
     * Writes the schedule, retrying a failed write a few times with a short pause.
     * The turn is already committed with its decision, so a write that fails for a
     * moment would otherwise stop the job; a write that keeps failing is reported
     * by the caller as {@code schedule_failed}.
     *
     * @return {@code true} when this call wrote the row; {@code false} when a row
     *         of this decision was there already — an earlier attempt that reported
     *         a failure did land, or a recovery sweep wrote it — and
     *         {@link #armExistingRow} decides whether it can fire
     */
    private boolean createWithRetry(ScheduleConfiguration schedule) throws Exception {
        for (int attempt = 1;; attempt++) {
            try {
                return scheduleStore.createScheduleIfAbsent(schedule);
            } catch (Exception e) {
                if (attempt >= ARM_ATTEMPTS) {
                    throw e;
                }
                LOGGER.warnf("Continuation schedule write failed (attempt %d of %d), retrying: %s", attempt, ARM_ATTEMPTS, e.toString());
                try {
                    Thread.sleep(ARM_RETRY_BACKOFF_MS * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    /**
     * The arm found its decision's row there already. A row a recovery wrote
     * disabled ({@link #DISABLED_ARMING}) is enabled here under {@link #recover}'s
     * own rule: only while the stored record still names this decision, and only
     * from {@link #DISABLED_ARMING} — so a cancel's fence, which moves the row to
     * {@link #DISABLED_WITHDRAWN} before it removes the record, wins either way.
     * The row's metadata is never rewritten: the recovery stamped the same booking
     * from the record, or a stricter one.
     *
     * @return {@code true} when the row can fire (or has fired) — enabled here,
     *         enabled already, or an earlier attempt of this arm wrote it;
     *         {@code false} when a cancel withdrew it (fenced or deleted) or a
     *         recovery took it back unarmed ({@link #DISABLED_ABANDONED});
     *         {@code null} when it is a recovery's row still disabled and the
     *         record no longer names this decision — the sweep settles it
     */
    private Boolean armExistingRow(String conversationId, String scheduleId, int number, String decisionId) throws Exception {
        if (memoryStore == null) {
            // No outbox, no recovery: the row can only be an earlier attempt of this arm.
            return Boolean.TRUE;
        }
        // The row first: only a recovery's disabled row needs the record read before
        // it is enabled. A row that can fire already (an earlier attempt of this arm
        // that reported a failure but landed) counts as armed without the outbox read,
        // so a failing outbox read never reports a fireable row as schedule_failed.
        Boolean state = armedState(readRow(scheduleId));
        if (state != null) {
            return state;
        }
        if (namesDecision(memoryStore.readPendingContinuation(conversationId), number, decisionId)
                && scheduleStore.transitionDisabledSchedule(scheduleId, DISABLED_ARMING, null)) {
            return Boolean.TRUE;
        }
        // Not enabled here: the record moved on, or someone else moved the row first (a
        // recovery enabled it, a cancel fenced or deleted it). Read it again.
        return armedState(readRow(scheduleId));
    }

    /**
     * {@link #armExistingRow}'s reading of a row: {@code false} when a cancel took
     * it (deleted or {@link #DISABLED_WITHDRAWN}) or a recovery took it back
     * ({@link #DISABLED_ABANDONED}), {@code null} while it is a recovery's
     * {@link #DISABLED_ARMING} row, {@code true} otherwise (enabled, or spent).
     */
    private static Boolean armedState(ScheduleConfiguration row) {
        if (row == null) {
            return Boolean.FALSE;
        }
        if (!row.isEnabled() && (DISABLED_WITHDRAWN.equals(row.getDisabledReason()) || DISABLED_ABANDONED.equals(row.getDisabledReason()))) {
            return Boolean.FALSE;
        }
        if (!row.isEnabled() && DISABLED_ARMING.equals(row.getDisabledReason())) {
            return null;
        }
        return Boolean.TRUE;
    }

    /**
     * Records on the turn's step who drove it — read later by
     * {@link #bookedByAdmin} when the turn's continuation is armed: an
     * administrator acting in their own conversation, or no person at all.
     * <p>
     * Called while the turn's caller is still bound: the arm runs from the
     * pipeline's completion callback, after {@code CallerIdentityContext} has
     * restored the previous binding (or on another thread), so reading the live
     * caller there recorded every administrator's booking as an ordinary one. A
     * non-admin caller records {@value #STEP_BOOKED_BY_ADMIN} {@code false}: a
     * rerun reuses the step, so whatever an earlier run recorded on it is replaced
     * by this caller's classification, never inherited. A {@code null} caller in a
     * conversation whose owner is a {@linkplain #isChannelUser channel user}
     * records {@value #STEP_STARTED_BY_NO_PERSON}, unless the turn is itself a
     * continuation ({@code continuationTurn}): that one runs with no caller by
     * design and carries its chain's marker instead.
     * <p>
     * A {@code null} caller alone proves nothing about who the chain belongs to: a
     * schedule fire runs unbound in the conversation of the person it runs as, and
     * a schedule a non-admin created may run as {@code system:scheduler}. Such a
     * chain records {@code false} and stays re-checked against its owner — unless
     * the fire was admitted on its schedule's {@code creatorAdmin}
     * ({@code adminSchedule}): that is an administrator's booking, recorded as
     * {@code true}: the chain runs on the schedule's stored {@code creatorAdmin}
     * snapshot, as the fire itself was admitted, and is not re-checked against the
     * user the schedule runs as. Re-checked against the user the schedule runs as,
     * an administrator's schedule on an agent that user may not use stopped at its
     * first continuation.
     */
    public static void recordBookingCaller(IConversationMemory memory, CallerIdentity caller, boolean continuationTurn,
                                           boolean adminSchedule) {
        IWritableConversationStep step = memory != null ? memory.getCurrentStep() : null;
        if (step == null) {
            return;
        }
        if (caller == null) {
            if (continuationTurn) {
                return;
            }
            if (adminSchedule) {
                storeBookedByAdmin(step, true);
                return;
            }
            if (isChannelUser(memory.getUserId())) {
                var marker = new Data<Object>(STEP_STARTED_BY_NO_PERSON, Boolean.TRUE);
                marker.setPublic(false);
                step.storeData(marker);
                // A rerun reuses the step: a booking marker an earlier run left on it
                // must not stand for this one, and it is replaced by the re-checked one.
                if (step.getData(STEP_BOOKED_BY_ADMIN) != null) {
                    storeBookedByAdmin(step, false);
                }
                return;
            }
            storeBookedByAdmin(step, false);
            return;
        }
        // Written for every caller, not only an administrator: a rerun reuses the
        // step, so the classification of an earlier run on it (an administrator's
        // booking) is replaced by this caller's, never inherited.
        storeBookedByAdmin(step, caller.isAdminActingAs(memory.getUserId()));
    }

    private static void storeBookedByAdmin(IWritableConversationStep step, boolean bookedByAdmin) {
        var marker = new Data<Object>(STEP_BOOKED_BY_ADMIN, bookedByAdmin);
        marker.setPublic(false);
        step.storeData(marker);
    }

    /**
     * {@link #recordBookingCaller(IConversationMemory, CallerIdentity, boolean)}
     * for a turn that is not a continuation (the {@code CONVERSATION_START} turn).
     */
    public static void recordBookingCaller(IConversationMemory memory, CallerIdentity caller) {
        recordBookingCaller(memory, caller, false, false);
    }

    /**
     * {@link #recordBookingCaller(IConversationMemory, CallerIdentity, boolean, boolean)}
     * for a turn no schedule fire started.
     */
    public static void recordBookingCaller(IConversationMemory memory, CallerIdentity caller, boolean continuationTurn) {
        recordBookingCaller(memory, caller, continuationTurn, false);
    }

    /**
     * Whether the chain this continuation belongs to was booked by an administrator
     * acting in their own conversation — the continuation's equivalent of a
     * schedule's {@code creatorAdmin}, which the fire-time {@code USE} re-check
     * honours ({@code ContinuationFireHandler}).
     * <p>
     * Read from the step, never from the live caller: a turn a person drove carries
     * {@value #STEP_BOOKED_BY_ADMIN} — {@code true} when
     * {@link #recordBookingCaller} saw an administrator in their own conversation,
     * {@code false} for anyone else, rewritten on every run of the step so a rerun
     * never inherits an earlier run's — and a continuation turn carries what the
     * schedule that started it recorded (set from the schedule by the fire).
     * {@code null} — no marker is written, so the chain is not re-checked against
     * the owner — for a continuation of a chain booked before the marker existed,
     * as before, and for a chain no person started in a conversation no person owns
     * ({@value #STEP_STARTED_BY_NO_PERSON}): its owner is a user id a channel
     * minted, which is no signed-in user and is not what admitted the turn — the
     * integration's creator passed a {@code USE} check on its targets when it was
     * configured — so a re-check of the owner stopped every channel chain on its
     * first link. The marker counts only while {@code owner} is a channel user, so
     * a stray one never exempts anybody else's conversation. A step with no marker
     * at all is an ordinary booking ({@code false}), so a path that records nothing
     * stays re-checked.
     */
    static Boolean bookedByAdmin(IConversationStep step, String owner) {
        IData<Object> recorded = step.getData(STEP_BOOKED_BY_ADMIN);
        if (recorded != null && recorded.getResult() instanceof Boolean b) {
            return b;
        }
        if (step.getData(STEP_STARTED_BY_NO_PERSON) != null && isChannelUser(owner)) {
            return null;
        }
        return step.getData(STEP_NUMBER) != null ? null : Boolean.FALSE;
    }

    /**
     * Whether {@code owner} is a user id an inbound channel minted for its sender:
     * {@code slack:…}, {@code email:…}, {@code email-anon:…}, {@code webhook:…} or
     * {@code watch:…}. No signed-in user can carry one
     * ({@code ReservedPrincipals}). Deliberately not every reserved principal:
     * {@code system:scheduler} is what a schedule a non-admin created runs as, and
     * its chains stay re-checked.
     */
    static boolean isChannelUser(String owner) {
        if (owner == null) {
            return false;
        }
        String lowered = owner.strip().toLowerCase(Locale.ROOT);
        return lowered.startsWith(SlackUserIdentity.PREFIX) || lowered.startsWith(EmailUserIdentity.PREFIX)
                || lowered.startsWith(EmailUserIdentity.ANONYMOUS_PREFIX) || lowered.startsWith(WebhookEventHandler.USER_PREFIX)
                || lowered.startsWith(WatchDelivery.USER_PREFIX);
    }

    public static Map<String, Object> metadata(String conversationId, int number, int max) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(METADATA_TYPE_KEY, METADATA_TYPE_VALUE);
        metadata.put(METADATA_CONVERSATION_ID_KEY, conversationId);
        metadata.put(METADATA_NUMBER_KEY, number);
        metadata.put(METADATA_MAX_KEY, max);
        return metadata;
    }

    /** {@link #metadata(String, int, int)} of one decision. */
    public static Map<String, Object> metadata(String conversationId, int number, int max, String decisionId) {
        Map<String, Object> metadata = metadata(conversationId, number, max);
        if (decisionId != null) {
            metadata.put(METADATA_DECISION_KEY, decisionId);
        }
        return metadata;
    }

    /**
     * Withdraws the conversation's continuations for a cancel: records the
     * withdrawal, then deletes the schedules it withdrew, so a stopped job does not
     * start again. A job started after the withdrawal was recorded (a user's turn
     * that took the new epoch) keeps its schedule. Never throws.
     * <p>
     * Deleted by id: every row found before the withdrawal was recorded, whatever
     * its state or age, and every row the stored withdrawal covers
     * ({@link ContinuationWithdrawal#covers}), which catches one an arm of an older
     * decision wrote meanwhile. A schedule id belongs to one decision, so this
     * never reaches a later one.
     * <p>
     * A continuation that already ran stays behind as a disabled one-shot under the
     * same name ({@code markCompleted} disables a fired one-shot rather than
     * deleting it), so the rows deleted here are not what was pending. The count
     * returned is the pending ones only: a cancel of a job that has finished must
     * find nothing to cancel, not report the job's spent schedules as cancelled.
     *
     * @return how many pending continuations were withdrawn, or
     *         {@link #WITHDRAWAL_FAILED} when the stored outbox record could not be
     *         removed — the rows found are deleted all the same, but while the
     *         conversation stays READY the recovery sweep could arm the decision
     *         again, so a cancel must not report success — or when a row that can
     *         still fire could not be deleted, or the rows could not be read
     */
    public int disarm(String conversationId) {
        return disarm(conversationId, false);
    }

    /**
     * {@link #disarm} for a conversation that has ended: it runs no more turns, so
     * every continuation schedule under its name is deleted.
     */
    public int disarmEnded(String conversationId) {
        return disarm(conversationId, true);
    }

    private int disarm(String conversationId, boolean ended) {
        if (conversationId == null || scheduleStore == null) {
            return 0;
        }
        // The decision's row is taken BEFORE the record goes, so a recovery that
        // read the record a moment ago can never make it fire (see recover).
        var known = new KnownDecisions();
        Boolean fencedUnhandled = fenceWithdrawn(conversationId, known);
        boolean fenced = fencedUnhandled != null;
        // Without a memory store there is no withdrawal to bound the delete by.
        boolean byName = ended || memoryStore == null;
        if (!byName && !fenced) {
            // The fence stopped early: still list what was there before the withdrawal.
            rememberRows(conversationId, known);
        }
        // Then the withdrawal itself, in one write with the removal of the outbox
        // record. It outlives the rows deleted below: whatever arms, enables, claims or
        // re-stores the decision from here on finds that it was withdrawn.
        Boolean recordCleared = tryWithdrawAll(conversationId, known);
        String name = scheduleName(conversationId);
        // The count is only for the report; if it fails the delete must still run, or a
        // cancelled job stays armed. An unknown count reports 0 withdrawn, never the
        // deleted-row count, which includes spent one-shots. Null while unknown.
        Integer pending = null;
        try {
            if (byName) {
                try {
                    pending = scheduleStore.countPendingSchedulesByName(name);
                } catch (Exception e) {
                    LOGGER.warnf("Could not count the pending continuation of conversation %s: %s", sanitize(conversationId), e.getMessage());
                }
            }
            int withdrawn;
            if (byName) {
                int deleted = scheduleStore.deleteSchedulesByName(name);
                withdrawn = Math.min(pending != null ? pending : 0, deleted);
            } else {
                withdrawn = deleteWithdrawn(conversationId, known.rows, recordCleared != null);
            }
            if (recordCleared == null || !fenced) {
                return WITHDRAWAL_FAILED;
            }
            if (withdrawn == 0 && (recordCleared || fencedUnhandled)) {
                // A decided continuation whose arm was lost to a crash is still pending:
                // the recovery sweep would have armed it. Withdrawing it is withdrawing one.
                // That holds too when the fence read it unhandled and a recovery, finding
                // its row fenced, removed the record before this cancel's own clear did.
                withdrawn = 1;
            }
            if (withdrawn > 0) {
                LOGGER.infof("Withdrew %d pending continuation(s) of conversation %s", withdrawn, sanitize(conversationId));
            }
            return withdrawn;
        } catch (Exception e) {
            LOGGER.warnf("Could not withdraw the pending continuation of conversation %s: %s", sanitize(conversationId), e.getMessage());
            if (recordCleared == null || !fenced) {
                // The record is still there too: the sweep could arm it.
                return WITHDRAWAL_FAILED;
            }
            if (pending == null || pending > 0) {
                // A row that can still fire was found, or could not be ruled out, and it is
                // still there: neither "cancelled" nor "nothing to cancel".
                return WITHDRAWAL_FAILED;
            }
            // Nothing left that can fire. A decided continuation whose arm was lost was
            // withdrawn all the same, as on the path above.
            return recordCleared || Boolean.TRUE.equals(fencedUnhandled) ? 1 : 0;
        }
    }

    /**
     * A cancel's delete: each row listed in {@code before} and, when the withdrawal
     * was written, each row it covers.
     *
     * @return how many of the deleted rows could still have fired
     * @throws IResourceStore.ResourceStoreException
     *             when the rows cannot be read, or one that can still fire cannot
     *             be deleted
     */
    private int deleteWithdrawn(String conversationId, Set<String> before, boolean recorded) throws IResourceStore.ResourceStoreException {
        ContinuationWithdrawal withdrawal = null;
        if (recorded) {
            try {
                withdrawal = memoryStore.readContinuationWithdrawal(conversationId);
            } catch (Exception e) {
                // The rows listed before are deleted all the same; a newer row of an older
                // decision is refused by its fire.
                LOGGER.warnf("Could not read what was withdrawn from conversation %s: %s", sanitize(conversationId), e.getMessage());
            }
        }
        String name = scheduleName(conversationId);
        int pending = 0;
        int stuck = 0;
        for (ScheduleConfiguration row : allRows(name)) {
            if (!before.contains(row.getId()) && (withdrawal == null || !withdrawal.covers(armOf(row)))) {
                continue;
            }
            boolean canFire = row.isEnabled() || ScheduleConfiguration.DISABLED_BY_UNDEPLOY.equals(row.getDisabledReason());
            try {
                scheduleStore.deleteSchedule(row.getId());
                pending += canFire ? 1 : 0;
            } catch (Exception e) {
                LOGGER.warnf("Could not delete a continuation schedule of conversation %s: %s", sanitize(conversationId), e.getMessage());
                stuck += canFire ? 1 : 0;
            }
        }
        if (stuck > 0) {
            throw new IResourceStore.ResourceStoreException(stuck + " continuation schedule(s) that can still fire were not deleted");
        }
        return pending;
    }

    /**
     * Every row under {@code name}. The store has no offset, so the read is widened
     * until it is not cut off: a row left unread would not be fenced or listed, and
     * one without an epoch is not covered by the recorded withdrawal either.
     */
    private List<ScheduleConfiguration> allRows(String name) throws IResourceStore.ResourceStoreException {
        int limit = FENCE_SCAN_LIMIT;
        List<ScheduleConfiguration> rows = scheduleStore.readSchedulesByName(name, limit);
        while (rows.size() >= limit) {
            limit *= 4;
            rows = scheduleStore.readSchedulesByName(name, limit);
        }
        return rows;
    }

    /** Adds the ids of the rows the conversation has now. Never throws. */
    private void rememberRows(String conversationId, KnownDecisions known) {
        try {
            for (ScheduleConfiguration row : allRows(scheduleName(conversationId))) {
                known.rows.add(row.getId());
            }
        } catch (Exception e) {
            LOGGER.warnf("Could not list the continuations of conversation %s: %s", sanitize(conversationId), e.getMessage());
        }
    }

    /**
     * Withdraws one decision only — the one {@code decision} names — and never
     * anything else of the conversation: for a cancel of a turn whose node may no
     * longer hold the conversation, where another node may already have stored and
     * armed a newer decision under the conversation's name, which {@link #disarm}
     * would withdraw with the rest. Never throws.
     * <ol>
     * <li>The decision's row is taken first, as {@link #disarm} takes it: written
     * disabled for {@link #DISABLED_WITHDRAWN} if it does not exist, or moved there
     * from a recovery's {@link #DISABLED_ARMING} — so a recovery that read the
     * record cannot enable it any more.</li>
     * <li>The decision is recorded as withdrawn by its id, and the stored record
     * removed only while it names it
     * ({@link IConversationMemoryStore#withdrawContinuation}); a newer decision
     * stays.</li>
     * <li>The decision's row is deleted by its id, which no other decision
     * shares.</li>
     * </ol>
     *
     * @param agentId
     *            the conversation's agent, for the fence row
     * @param userId
     *            the conversation's owner, for the fence row
     * @return 1 when the record still named the decision unhandled, 0 when it did
     *         not (or there is no decision), {@link #WITHDRAWAL_FAILED} when the
     *         row could not be taken or deleted or the record not removed
     */
    public int disarmDecision(String conversationId, String agentId, String userId, PendingContinuation decision) {
        if (conversationId == null || scheduleStore == null || decision == null || decision.getNumber() == null) {
            return 0;
        }
        int number = decision.getNumber();
        String decisionId = decision.getDecisionId();
        var marker = schedule(conversationId, agentId, userId, decision.getEnvironment(), number, decision.getMaxContinuations(),
                decision.getInput(), decisionId, recoveredBookedByAdmin(decision, userId), decision.getEpoch());
        marker.setEnabled(false);
        marker.setNextFire(null);
        marker.setDisabledReason(DISABLED_WITHDRAWN);
        for (int attempt = 1;; attempt++) {
            try {
                if (!scheduleStore.createScheduleIfAbsent(marker)) {
                    scheduleStore.transitionDisabledSchedule(marker.getId(), DISABLED_ARMING, DISABLED_WITHDRAWN);
                }
                break;
            } catch (Exception e) {
                if (attempt >= ARM_ATTEMPTS) {
                    LOGGER.errorf("Could not withdraw continuation %d of conversation %s from recovery after %d attempts (%s)", number,
                            sanitize(conversationId), ARM_ATTEMPTS, e.toString());
                    return WITHDRAWAL_FAILED;
                }
                try {
                    Thread.sleep(ARM_RETRY_BACKOFF_MS * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return WITHDRAWAL_FAILED;
                }
            }
        }
        Boolean cleared = tryWithdrawDecision(conversationId, number, decisionId);
        if (cleared == null) {
            return WITHDRAWAL_FAILED;
        }
        try {
            scheduleStore.deleteSchedule(marker.getId());
        } catch (Exception e) {
            LOGGER.warnf("Could not delete continuation %d of conversation %s: %s", number, sanitize(conversationId), e.getMessage());
            return WITHDRAWAL_FAILED;
        }
        if (cleared) {
            LOGGER.infof("Withdrew continuation %d of conversation %s", number, sanitize(conversationId));
        }
        return cleared ? 1 : 0;
    }

    /**
     * Takes the row of the decision the stored record names, before {@link #disarm}
     * removes the record: writes it disabled for {@link #DISABLED_WITHDRAWN} if it
     * does not exist yet, or moves a recovery's {@link #DISABLED_ARMING} row to
     * that reason; then moves every other {@link #DISABLED_ARMING} row of the
     * conversation to it too (a recovery of an older decision a newer turn
     * replaced). Either way {@link #recover} can no longer enable them — its insert
     * finds the id taken, its enable finds the reason changed — and the delete that
     * follows removes them with the others. A row that is enabled already was armed
     * before this fence; the delete takes it like any armed row. Retried like the
     * other writes.
     *
     * @param known
     *            receives what the withdrawal needs to cover the decisions found
     * @return {@code null} when the store kept failing, which the cancel reports as
     *         a failed withdrawal; otherwise whether the record it fenced was still
     *         unhandled — a decided continuation nobody had confirmed armed, which
     *         the cancel counts as withdrawn even when a recovery removes the
     *         record before the cancel's own clear does
     */
    private Boolean fenceWithdrawn(String conversationId, KnownDecisions known) {
        if (memoryStore == null) {
            return Boolean.FALSE;
        }
        for (int attempt = 1;; attempt++) {
            try {
                PendingContinuationCandidate stored = memoryStore.readPendingContinuation(conversationId);
                PendingContinuation pending = stored != null ? stored.pending() : null;
                if (pending != null && pending.getNumber() != null) {
                    known.add(pending.getEpoch());
                    var marker = schedule(conversationId, stored.agentId(), stored.userId(), pending.getEnvironment(), pending.getNumber(),
                            pending.getMaxContinuations(), pending.getInput(), pending.getDecisionId(),
                            recoveredBookedByAdmin(pending, stored.userId()), pending.getEpoch());
                    known.rows.add(marker.getId());
                    marker.setEnabled(false);
                    marker.setNextFire(null);
                    marker.setDisabledReason(DISABLED_WITHDRAWN);
                    if (!scheduleStore.createScheduleIfAbsent(marker)) {
                        scheduleStore.transitionDisabledSchedule(marker.getId(), DISABLED_ARMING, DISABLED_WITHDRAWN);
                    }
                }
                // Every other recovery in flight too: one that read an older decision just
                // before a newer turn replaced it has its row already, still disabled, and
                // must not enable it after this cancel.
                for (ScheduleConfiguration row : allRows(scheduleName(conversationId))) {
                    boolean arming = !row.isEnabled() && DISABLED_ARMING.equals(row.getDisabledReason());
                    Long epoch = armOf(row).epoch();
                    known.rows.add(row.getId());
                    known.add(epoch);
                    if ((arming || row.isEnabled()) && epoch == null) {
                        known.withoutEpoch.add(row.getId());
                    }
                    if (arming) {
                        scheduleStore.transitionDisabledSchedule(row.getId(), DISABLED_ARMING, DISABLED_WITHDRAWN);
                    }
                }
                return pending != null && pending.getNumber() != null && pending.getDecidedAt() != null;
            } catch (Exception e) {
                if (attempt >= ARM_ATTEMPTS) {
                    LOGGER.errorf("Could not withdraw the pending continuation of conversation %s from recovery after %d attempts (%s)",
                            sanitize(conversationId), ARM_ATTEMPTS, e.toString());
                    return null;
                }
                LOGGER.warnf("Withdrawing the pending continuation of conversation %s from recovery failed (attempt %d of %d), retrying: %s",
                        sanitize(conversationId), attempt, ARM_ATTEMPTS, e.toString());
                try {
                    Thread.sleep(ARM_RETRY_BACKOFF_MS * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
    }

    /** What {@link #disarm} found stored of the decisions it withdraws. */
    private static final class KnownDecisions {
        /**
         * The rows that can still fire and carry no epoch: the withdrawal has to name
         * them one by one.
         */
        private final Set<String> withoutEpoch = new LinkedHashSet<>();
        /** Every row seen before the withdrawal was recorded. */
        private final Set<String> rows = new LinkedHashSet<>();
        private long highestEpoch;

        private void add(Long epoch) {
            if (epoch != null) {
                highestEpoch = Math.max(highestEpoch, epoch);
            }
        }
    }

    /** One of the two withdrawals of the conversation store. */
    @FunctionalInterface
    private interface Withdrawal {
        boolean write() throws IResourceStore.ResourceStoreException;
    }

    /**
     * Withdraws every continuation of the conversation decided so far
     * ({@link IConversationMemoryStore#withdrawContinuations}).
     *
     * @return see {@link #tryWithdraw}
     */
    private Boolean tryWithdrawAll(String conversationId, KnownDecisions known) {
        // The store raises its own epoch by one at least. The clock, and what the known
        // decisions carry, keep it growing even when a node that does not know the
        // field
        // dropped the stored one from the document.
        long epoch = Math.max(clock.millis(), known.highestEpoch + 1);
        return tryWithdraw(conversationId, () -> memoryStore.withdrawContinuations(conversationId, epoch, known.withoutEpoch));
    }

    /**
     * Withdraws one decision
     * ({@link IConversationMemoryStore#withdrawContinuation}).
     *
     * @return see {@link #tryWithdraw}
     */
    private Boolean tryWithdrawDecision(String conversationId, int number, String decisionId) {
        return tryWithdraw(conversationId, () -> memoryStore.withdrawContinuation(conversationId, number, decisionId,
                scheduleId(conversationId, number, decisionId)));
    }

    /**
     * Writes a withdrawal, retrying a failed write like the arm does. Never throws.
     * One that keeps failing leaves the record, which the sweep arms later if the
     * conversation is still READY — which a cancel between two turns leaves it — so
     * that is logged at ERROR.
     *
     * @return whether an unhandled record was removed; {@code null} when the
     *         withdrawal could not be written
     */
    private Boolean tryWithdraw(String conversationId, Withdrawal withdrawal) {
        if (memoryStore == null) {
            return false;
        }
        for (int attempt = 1;; attempt++) {
            try {
                return withdrawal.write();
            } catch (Exception e) {
                if (attempt >= ARM_ATTEMPTS) {
                    LOGGER.errorf("Could not withdraw the pending continuation record of conversation %s after %d attempts (%s); while the "
                            + "conversation stays READY the recovery sweep may still arm it", sanitize(conversationId), ARM_ATTEMPTS, e.toString());
                    return null;
                }
                LOGGER.warnf("Withdrawing the pending continuation record of conversation %s failed (attempt %d of %d), retrying: %s",
                        sanitize(conversationId), attempt, ARM_ATTEMPTS, e.toString());
                try {
                    Thread.sleep(ARM_RETRY_BACKOFF_MS * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
    }

    // --- crash recovery: arm from the outbox
    // --------------------------------------

    /** What {@link #recover} did with a candidate. */
    public enum Recovery {
        /** The continuation's schedule was missing and has been written. */
        RECOVERED,
        /** The schedule existed: the original arm (or another sweep) wrote it. */
        ALREADY_ARMED,
        /** The conversation is no longer READY (ended, paused): nothing armed. */
        NOT_READY,
        /**
         * The conversation's descriptor was deleted (a soft delete archived it), or
         * never appeared within {@link #DESCRIPTOR_WAIT_LIMIT} of the decision: nothing
         * armed, the record is removed.
         */
        NO_DESCRIPTOR,
        /**
         * The conversation has no descriptor yet, and none was deleted: its start turn
         * stores the memory (and the decision) before it writes the descriptor, and may
         * still be between the two — a miss does not prove it stopped. Nothing armed,
         * nothing removed: the sweep moves it to the back of its queue, tries again
         * after its backoff, and arms the decision once the descriptor exists — or
         * removes it once {@link #DESCRIPTOR_WAIT_LIMIT} has passed. A start that fails
         * to write the descriptor discards the memory, which takes the record with it.
         */
        AWAITING_DESCRIPTOR,
        /**
         * Between the read and the enable the record was removed or replaced (a cancel,
         * an end, a newer turn), or a cancel took the row: the row this sweep wrote was
         * never enabled, and was withdrawn.
         */
        SUPERSEDED
    }

    /**
     * Arms the continuation a stored outbox record names, if its schedule does not
     * exist — the recovery of a turn whose node died between its commit and
     * {@link #armIfDecided}. Called by {@link ContinuationRecoverySweep} for
     * records older than its grace period.
     * <ol>
     * <li>A conversation that is not READY any more (ended, paused for a human) is
     * not revived: its record is removed. Neither is one whose descriptor was
     * deleted ({@link Recovery#NO_DESCRIPTOR}). One that has no descriptor yet is
     * left as it is ({@link Recovery#AWAITING_DESCRIPTOR}): its start turn writes
     * the descriptor after it stored the decision, and may still do so — removing
     * the record then would leave nothing to recover if that start stopped after
     * the descriptor and before its arm — until {@link #DESCRIPTOR_WAIT_LIMIT} has
     * passed since the decision, when it is removed as
     * {@link Recovery#NO_DESCRIPTOR}.</li>
     * <li>The schedule is written <em>disabled</em> ({@link #DISABLED_ARMING})
     * under the id derived from the record's decision with
     * {@link IScheduleStore#createScheduleIfAbsent}: when the original arm or
     * another node already wrote it, nothing is written.</li>
     * <li>The record is read again. When it no longer names this decision (a
     * cancel, an end or a newer turn removed or replaced it), or the conversation
     * is no longer READY, the row is never enabled: it is moved to
     * {@link #DISABLED_ABANDONED} and deleted while it is still
     * {@link #DISABLED_ARMING} — a row the turn's own arm enabled meanwhile is
     * armed and stays — and a delete that fails leaves a row that cannot fire. A
     * conversation that left READY also loses the record, as in step 1.</li>
     * <li>The row is enabled, from {@link #DISABLED_ARMING} only
     * ({@link IScheduleStore#transitionDisabledSchedule}). A cancel takes the row
     * of the decision it withdraws, and every other row still
     * {@link #DISABLED_ARMING}, to {@link #DISABLED_WITHDRAWN} <em>before</em> it
     * removes the record. So either the cancel's fence came first — this step finds
     * the row taken and drops the record — or this row was enabled before that
     * fence, and the cancel deletes it like any armed row. No row becomes fireable
     * after a cancel's fence, whatever fails or stops in between; a recovery that
     * stops before this step leaves a disabled row the next sweep enables.</li>
     * <li>The record is then marked handled
     * ({@link IConversationMemoryStore#markPendingContinuationHandled}), which
     * takes it out of the sweep's index. Both the mark and the removal match the
     * decision id, not only the number, so a later decision of the same number is
     * never marked or removed in this one's name. Two sweeps write one row and both
     * keep it. A mark that misses — a turn or a cancel took the record after the
     * enable — leaves the enabled row in place: it is armed, like any armed
     * continuation whose record a later turn takes. A cancel deletes it (the row
     * existed before the cancel removed the record), and its fire decides the rest.
     * It is never taken back here: that could not tell a cancel from an ordinary
     * turn, and it deleted the retry of a row the poller had already claimed, and a
     * row another sweep had already confirmed.</li>
     * </ol>
     * The decision itself — {@code maxContinuations}, the cost ceiling, a group
     * member's turn — was taken by the turn and is not taken again; everything the
     * fire checks (a duplicate, the owner, an ended, paused, erased or restricted
     * conversation, a decision a newer turn replaced) still applies when the
     * recovered schedule fires. The last one covers the window this method cannot
     * fence: a newer turn that replaces the record after step 3 read it, while this
     * method enables the row. That row's fire then finds the newer decision and is
     * deferred, retired or run by {@link #supersession}.
     * <p>
     * The owner's {@code USE} re-check applies too: the row carries the booking the
     * deciding turn recorded in the record ({@link #recoveredBookedByAdmin}) — an
     * administrator's booking stays admitted, a channel chain stays exempt only
     * while its owner is a channel user, and everything else, a record written
     * before the booking was recorded included, is re-checked. A recovered row is
     * never left without the marker by default, which the fire would read as a
     * chain booked before the marker existed and not re-check.
     *
     * @throws Exception
     *             when the schedule store or the memory store fails; the record
     *             stays and the next sweep tries again
     */
    public Recovery recover(PendingContinuationCandidate candidate) throws Exception {
        String conversationId = candidate.conversationId();
        PendingContinuation pending = candidate.pending();
        int number = pending.getNumber();
        String decisionId = pending.getDecisionId();
        if (candidate.state() != ConversationState.READY) {
            memoryStore.clearPendingContinuation(conversationId, number, decisionId);
            LOGGER.infof("Pending continuation %d of conversation %s dropped: the conversation is %s", number, sanitize(conversationId),
                    candidate.state());
            return Recovery.NOT_READY;
        }
        switch (descriptorOf(conversationId)) {
            case DELETED -> {
                // Deleted: not revived.
                memoryStore.clearPendingContinuation(conversationId, number, decisionId);
                LOGGER.warnf("Pending continuation %d of conversation %s dropped: the conversation was deleted", number,
                        sanitize(conversationId));
                return Recovery.NO_DESCRIPTOR;
            }
            case ABSENT -> {
                Long decidedAt = pending.getDecidedAt();
                if (decidedAt != null && clock.millis() - decidedAt > DESCRIPTOR_WAIT_LIMIT.toMillis()) {
                    // A day on, the start that stored this decision stopped before its
                    // descriptor: nothing will ever arm it.
                    memoryStore.clearPendingContinuation(conversationId, number, decisionId);
                    LOGGER.warnf("Pending continuation %d of conversation %s dropped: the conversation still has no descriptor %d h "
                            + "after the decision", number, sanitize(conversationId), DESCRIPTOR_WAIT_LIMIT.toHours());
                    return Recovery.NO_DESCRIPTOR;
                }
                // A conversation's owner is recorded in its descriptor, and the access guard
                // admits only administrators to one without: nothing is armed without it.
                // But the record stays. A start turn stores the memory (and its decision)
                // before the descriptor, and a primary miss does not prove it stopped in
                // between: a start that stalled there writes the descriptor later, and if
                // its node then stops before the arm, this record is all that is left of the
                // job. A start whose descriptor write failed discards the memory, record and
                // all; so does a delete.
                LOGGER.debugf("Pending continuation %d of conversation %s waits: the conversation has no descriptor yet", number,
                        sanitize(conversationId));
                return Recovery.AWAITING_DESCRIPTOR;
            }
            case LIVE -> {
                // armed below
            }
        }
        // The booking the deciding turn recorded, so the recovered chain keeps the
        // owner's USE re-check at fire time (a record without one is re-checked).
        var schedule = schedule(conversationId, candidate.agentId(), candidate.userId(), pending.getEnvironment(), number,
                pending.getMaxContinuations(), pending.getInput(), decisionId, recoveredBookedByAdmin(pending, candidate.userId()),
                pending.getEpoch());
        // Written disabled: nothing can fire it until the record has been seen to
        // still name this decision — after the row exists, so a cancel that removes
        // the record later finds the row and fences it.
        schedule.setEnabled(false);
        schedule.setDisabledReason(DISABLED_ARMING);
        scheduleStore.createScheduleIfAbsent(schedule);
        PendingContinuationCandidate current = memoryStore.readPendingContinuation(conversationId);
        if (!namesDecision(current, number, decisionId)) {
            // Withdrawn or superseded before this recovery could arm it: the row stays
            // disabled, so a failed delete leaves nothing that can fire.
            withdrawUnenabled(schedule.getId());
            LOGGER.infof("Recovered continuation %d of conversation %s not armed: the conversation moved on meanwhile", number,
                    sanitize(conversationId));
            return Recovery.SUPERSEDED;
        }
        if (current.state() != ConversationState.READY) {
            // Left READY since the sweep read it (a turn that timed out, a pause): not
            // revived, as in step 1.
            withdrawUnenabled(schedule.getId());
            memoryStore.clearPendingContinuation(conversationId, number, decisionId);
            LOGGER.infof("Pending continuation %d of conversation %s dropped: the conversation is %s", number, sanitize(conversationId),
                    current.state());
            return Recovery.NOT_READY;
        }
        if (isWithdrawn(conversationId, armOf(schedule))) {
            // Withdrawn, and the record is back all the same: a node that does not know
            // the withdrawal wrote an older copy of the conversation.
            withdrawUnenabled(schedule.getId());
            memoryStore.clearPendingContinuation(conversationId, number, decisionId);
            LOGGER.infof("Recovered continuation %d of conversation %s not armed: it was withdrawn", number, sanitize(conversationId));
            return Recovery.SUPERSEDED;
        }
        // Enabled only from DISABLED_ARMING: a cancel that fenced the row since
        // (DISABLED_WITHDRAWN) or deleted it wins. A row that was there already is
        // enabled here too when an earlier recovery stopped before this step.
        boolean enabled = scheduleStore.transitionDisabledSchedule(schedule.getId(), DISABLED_ARMING, null);
        if (!enabled && withdrawnOrGone(schedule.getId())) {
            memoryStore.clearPendingContinuation(conversationId, number, decisionId);
            LOGGER.infof("Recovered continuation %d of conversation %s not armed: it was withdrawn meanwhile", number,
                    sanitize(conversationId));
            return Recovery.SUPERSEDED;
        }
        if (enabled && isWithdrawn(conversationId, armOf(schedule))) {
            // A cancel ran in full since the check above, and the row just enabled is one
            // another recovery wrote after it. Unlike a missing record, this proves a
            // withdrawal, so the row is taken back; its fire would refuse it anyway.
            deleteQuietly(schedule.getId());
            LOGGER.infof("Recovered continuation %d of conversation %s taken back: it was withdrawn meanwhile", number,
                    sanitize(conversationId));
            return Recovery.SUPERSEDED;
        }
        // Marks, never removes: another sweep that finds the row this one enabled marks
        // the record too, and must not look like a cancel to this one.
        boolean stillPending = memoryStore.markPendingContinuationHandled(conversationId, number, decisionId);
        if (!enabled) {
            return Recovery.ALREADY_ARMED;
        }
        meterRegistry.counter(METRIC_RECOVERED).increment();
        if (!stillPending) {
            // Enabled, and then a turn or a cancel took the record before the mark. The
            // row is armed and stays, like any armed continuation whose record a later
            // turn takes: a cancel's delete removes it (the row existed before
            // the cancel cleared the record), and its fire decides the rest — a newer
            // decision, a duplicate, an ended or paused conversation. Taking it back here
            // could not tell those cases apart and lost the job: a row the poller had
            // already claimed lost its retry, and a row another sweep had confirmed
            // (which let the older decision retire) was gone with nothing left to carry
            // the job on.
            LOGGER.infof("Continuation %d of conversation %s armed by the recovery; the conversation moved on before its record "
                    + "was marked, so its fire decides whether it runs", number, sanitize(conversationId));
            return Recovery.RECOVERED;
        }
        LOGGER.warnf("Continuation %d of conversation %s was decided but never armed (the node stopped after the commit); armed it now",
                number, sanitize(conversationId));
        return Recovery.RECOVERED;
    }

    /**
     * What a fire does whose decision a newer stored decision replaced
     * ({@code ContinuationFireHandler#superseded}).
     */
    public enum Supersession {
        /** The newer decision carries the job on: this schedule is retired. */
        RETIRE,
        /**
         * The newer decision is not confirmed armed yet: this schedule fires again
         * {@link #DEFER_INTERVAL} later, and nothing else changes.
         */
        DEFER,
        /**
         * The newer decision was never armed within the bound ({@link #deferBound}):
         * this schedule runs, as it did before the fence.
         */
        RUN
    }

    /**
     * Decides what an older decision's fire does while the stored record names the
     * newer decision {@code newer}. Dropping the older one at once lost the job
     * when the newer decision was never armed (its node stopped after the commit)
     * and an ordinary turn then retired its record before the recovery sweep came:
     * neither ran. So the older one waits until the newer one is settled:
     * <ul>
     * <li>{@link Supersession#RETIRE} once the newer decision is confirmed armed —
     * its record is marked handled, which a recovery writes only after it enabled
     * the row and the record still named the decision — or when a cancel has fenced
     * its row ({@link #DISABLED_WITHDRAWN}): a cancel always wins. A row a recovery
     * took back unarmed ({@link #DISABLED_ABANDONED}) is no cancel and is read as
     * no row.</li>
     * <li>{@link Supersession#RETIRE} at any age when the poller dead-lettered the
     * newer decision's row: it was armed, fired and will not fire again, so it
     * settled the job as far as a schedule can.</li>
     * <li>{@link Supersession#DEFER} otherwise, while the newer decision is younger
     * than {@link #deferBound}. A row that is merely enabled does not retire it:
     * only the handled mark confirms the arm. If a later turn removes the record
     * without deciding again, the next fire finds no newer decision and runs, as it
     * did before the fence; if the newer decision's own fire runs first, the older
     * one is a {@code duplicate} of the same number.</li>
     * <li>Past the bound, {@link Supersession#RUN} when the newer decision has no
     * row, only a recovery's unfinished {@link #DISABLED_ARMING} row, or one a
     * recovery took back ({@link #DISABLED_ABANDONED}): it was never armed, and the
     * older one runs as it would have before the fence. Otherwise the row was
     * armed. With the sweep off nothing marks the record, and nothing takes an
     * armed row back but a cancel, so it carries the job:
     * {@link Supersession#RETIRE}. With the sweep on, an enabled row whose record
     * is not marked handled still {@link Supersession#DEFER}s, at any age, until
     * the sweep confirms it: its next pass marks any record whose row exists. The
     * wait also ends when the newer row fires (the older one is then a
     * {@code duplicate}), when a turn removes the newer record (the older one then
     * runs, and whichever of the two fires second is a {@code duplicate}), or with
     * a cancel.</li>
     * </ul>
     * Nothing is written. A record without a number, which cannot name a row, is
     * retired as before.
     *
     * @throws IResourceStore.ResourceStoreException
     *             when the row cannot be read; the fire fails and is retried rather
     *             than guessing
     */
    public Supersession supersession(String conversationId, PendingContinuation newer) throws IResourceStore.ResourceStoreException {
        if (newer == null || newer.getNumber() == null || newer.getDecidedAt() == null) {
            return Supersession.RETIRE;
        }
        ScheduleConfiguration row = readRow(scheduleId(conversationId, newer.getNumber(), newer.getDecisionId()));
        if (row != null && !row.isEnabled() && DISABLED_ABANDONED.equals(row.getDisabledReason())) {
            // A recovery took the newer decision's row back without ever enabling it (the
            // record had moved on): never armed, and no cancel. Read as no row, so the
            // older fire waits and then runs; a cancel's own fence still retires it.
            row = null;
        }
        if (row != null && !row.isEnabled() && DISABLED_WITHDRAWN.equals(row.getDisabledReason())) {
            return Supersession.RETIRE;
        }
        if (row != null && row.isEnabled() && row.getFireStatus() == ScheduleConfiguration.FireStatus.DEAD_LETTERED) {
            // Armed, fired and given up on: it will not fire again, so waiting for it,
            // inside the bound or past it, only re-arms the older one for nothing.
            return Supersession.RETIRE;
        }
        if (clock.millis() < newer.getDecidedAt() + deferBound().toMillis()) {
            return Supersession.DEFER;
        }
        boolean armed = row != null && (row.isEnabled() || !DISABLED_ARMING.equals(row.getDisabledReason()));
        if (!armed) {
            return Supersession.RUN;
        }
        // Unmarked (decidedAt is still set): with the sweep on, the older one waits for
        // the sweep to confirm the enabled row (its next pass marks the record). A
        // dead-lettered row retired it above.
        return recoveryEnabled && row.isEnabled() ? Supersession.DEFER : Supersession.RETIRE;
    }

    /**
     * How long after a decision an older fire keeps waiting for it to be armed: the
     * sweep's grace period plus two of its passes while the sweep runs (it arms a
     * lost decision by then, and marks an armed one handled); the grace period
     * alone while it is off, when nothing but the deciding turn's own arm —
     * milliseconds after its commit — ever arms it.
     */
    Duration deferBound() {
        Duration grace = recoveryGracePeriod != null ? recoveryGracePeriod : Duration.ofSeconds(60);
        Duration interval = recoveryInterval != null ? recoveryInterval : Duration.ofSeconds(60);
        return recoveryEnabled ? grace.plus(interval.multipliedBy(2)) : grace;
    }

    /** The row with this id, or {@code null} when there is none. */
    private ScheduleConfiguration readRow(String scheduleId) throws IResourceStore.ResourceStoreException {
        try {
            return scheduleStore.readScheduleFromPrimary(scheduleId);
        } catch (IResourceStore.ResourceNotFoundException e) {
            return null;
        }
    }

    /**
     * Count and log a fire deferred behind a newer decision not yet confirmed
     * armed.
     */
    void defer(String conversationId, int number) {
        meterRegistry.counter(METRIC_DEFERRED).increment();
        LOGGER.infof("Continuation %d of conversation %s deferred by %s: a newer turn's decision is not confirmed armed yet", number,
                sanitize(conversationId), DEFER_INTERVAL);
    }

    /**
     * Whether the conversation's live descriptor exists, read from the primary.
     * Only a definite answer counts as missing — not found, or {@code null}; a
     * store that fails throws, so the record stays and the next sweep tries again.
     */
    /** What {@link #descriptorOf} found. */
    private enum Descriptor {
        LIVE, DELETED, ABSENT
    }

    /**
     * Whether the conversation has a live descriptor, had one that was deleted, or
     * has none (yet). Only a deletion is a fact the record may be removed on:
     * {@link Descriptor#ABSENT} is also what a start turn that has not written its
     * descriptor yet looks like.
     * <p>
     * The live read is from the primary, so a lagging replica's miss never counts.
     * On a miss, the descriptor's history is read: a soft delete archives the
     * descriptor there. Whatever that read finds — the archived copy, or a live
     * descriptor written since the first read — the primary is read once more, and
     * only a second miss is a deletion: a descriptor is never written again under
     * an id that was deleted.
     */
    private Descriptor descriptorOf(String conversationId) throws IResourceStore.ResourceStoreException {
        if (conversationDescriptorStore == null) {
            return Descriptor.LIVE;
        }
        if (liveDescriptorOnPrimary(conversationId)) {
            return Descriptor.LIVE;
        }
        try {
            if (conversationDescriptorStore.readDescriptorWithHistory(conversationId, 0) == null) {
                return Descriptor.ABSENT;
            }
        } catch (IResourceStore.ResourceNotFoundException e) {
            return Descriptor.ABSENT;
        }
        return liveDescriptorOnPrimary(conversationId) ? Descriptor.LIVE : Descriptor.DELETED;
    }

    private boolean liveDescriptorOnPrimary(String conversationId) throws IResourceStore.ResourceStoreException {
        try {
            return conversationDescriptorStore.readDescriptorFromPrimary(conversationId, 0) != null;
        } catch (IResourceStore.ResourceNotFoundException e) {
            return false;
        }
    }

    /** Whether the stored record names this decision, handled or not. */
    private static boolean namesDecision(PendingContinuationCandidate stored, int number, String decisionId) {
        PendingContinuation pending = stored != null ? stored.pending() : null;
        return pending != null && pending.getNumber() != null && pending.getNumber() == number
                && Objects.equals(pending.getDecisionId(), decisionId);
    }

    /**
     * Whether a row that could not be enabled was withdrawn by a cancel — fenced
     * ({@link #DISABLED_WITHDRAWN}) or already deleted — or taken back by another
     * recovery ({@link #DISABLED_ABANDONED}), rather than enabled by someone else.
     */
    private boolean withdrawnOrGone(String scheduleId) throws Exception {
        try {
            String reason = scheduleStore.readScheduleFromPrimary(scheduleId).getDisabledReason();
            return DISABLED_WITHDRAWN.equals(reason) || DISABLED_ABANDONED.equals(reason);
        } catch (IResourceStore.ResourceNotFoundException e) {
            return true;
        }
    }

    /**
     * Takes back a row this recovery wrote and must not enable: moved from
     * {@link #DISABLED_ARMING} to {@link #DISABLED_ABANDONED} — not
     * {@link #DISABLED_WITHDRAWN}, which an older fire reads as a cancel — then
     * deleted — only when that move went through, in one conditional write. The
     * turn's own arm may have enabled the row meanwhile ({@link #armExistingRow},
     * while the record still named the decision); that row is armed and stays, as
     * an armed continuation does when a later turn takes the record. A failure only
     * leaves a row that cannot fire.
     */
    private void withdrawUnenabled(String scheduleId) {
        try {
            if (scheduleStore.transitionDisabledSchedule(scheduleId, DISABLED_ARMING, DISABLED_ABANDONED)) {
                deleteQuietly(scheduleId);
            }
        } catch (Exception e) {
            LOGGER.debugf("Could not withdraw the disabled continuation schedule %s: %s", sanitize(scheduleId), e.toString());
        }
    }

    /** Deletes a row that can no longer fire; a failure only leaves it behind. */
    private void deleteQuietly(String scheduleId) {
        try {
            scheduleStore.deleteSchedule(scheduleId);
        } catch (Exception e) {
            LOGGER.debugf("Could not delete the disabled continuation schedule %s: %s", sanitize(scheduleId), e.toString());
        }
    }

    // --- shared with the fire handler
    // ---------------------------------------------

    /**
     * What identifies the continuation of this schedule against a withdrawal.
     */
    static ContinuationArm armOf(ScheduleConfiguration schedule) {
        return armOf(schedule.getMetadata(), schedule.getId());
    }

    static ContinuationArm armOf(Map<String, Object> metadata, String scheduleId) {
        Object epoch = metadata != null ? metadata.get(METADATA_EPOCH_KEY) : null;
        Object decision = metadata != null ? metadata.get(METADATA_DECISION_KEY) : null;
        return new ContinuationArm(epoch instanceof Number n ? n.longValue() : null, scheduleId, decision instanceof String d ? d : null);
    }

    /** Whether a cancel or an end withdrew this continuation. */
    private boolean isWithdrawn(String conversationId, ContinuationArm arm) throws IResourceStore.ResourceStoreException {
        ContinuationWithdrawal withdrawal = memoryStore != null ? memoryStore.readContinuationWithdrawal(conversationId) : null;
        return withdrawal != null && withdrawal.covers(arm);
    }

    /**
     * {@link #isWithdrawn} for the turn's own arm: a read that fails counts as not
     * withdrawn, since the fire asks again before anything runs.
     */
    private boolean withdrawnMeanwhile(String conversationId, ContinuationArm arm) {
        try {
            return isWithdrawn(conversationId, arm);
        } catch (Exception e) {
            LOGGER.debugf("Could not read what was withdrawn from conversation %s: %s", sanitize(conversationId), e.toString());
            return false;
        }
    }

    /** The name of every continuation schedule of a conversation. */
    public static String scheduleName(String conversationId) {
        return NAME_PREFIX + conversationId;
    }

    /** Whether the schedule metadata marks a continuation. */
    public static boolean isContinuationSchedule(Map<String, Object> metadata) {
        return metadata != null && METADATA_TYPE_VALUE.equals(metadata.get(METADATA_TYPE_KEY));
    }

    /**
     * Whether a step of the stored conversation already ran continuation
     * {@code number} — the once-only check of a fire. Every step is scanned, not
     * only the newest ones: unlike an {@code Idempotency-Key}, the marker never
     * expires.
     */
    public static boolean ranIn(ConversationMemorySnapshot snapshot, int number) {
        List<ConversationStepSnapshot> steps = snapshot != null ? snapshot.getConversationSteps() : null;
        if (steps == null) {
            return false;
        }
        for (ConversationStepSnapshot step : steps) {
            if (step == null || step.getWorkflows() == null) {
                continue;
            }
            for (WorkflowRunSnapshot workflow : step.getWorkflows()) {
                if (workflow == null || workflow.getLifecycleTasks() == null) {
                    continue;
                }
                for (ResultSnapshot result : workflow.getLifecycleTasks()) {
                    if (result != null && STEP_NUMBER.equals(result.getKey()) && result.getResult() instanceof Number n
                            && n.intValue() == number) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** Count a continuation turn that ran. */
    void countRun() {
        meterRegistry.counter(METRIC_RUN).increment();
    }

    /** Count and log a continuation that was not scheduled or not run. */
    void refuse(String reason, String conversationId, String detail) {
        meterRegistry.counter(METRIC_REFUSED, "reason", reason).increment();
        LOGGER.warnf("CONTINUE_CONVERSATION ignored for conversation %s (%s): %s", sanitize(conversationId), reason, detail);
    }
}
