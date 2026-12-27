/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.continuation;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment.Readers;
import ai.labs.eddi.engine.gdpr.ProcessingRestrictedException;
import ai.labs.eddi.engine.internal.TurnIdempotencyService;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.ContinuationArm;
import ai.labs.eddi.engine.memory.model.PendingContinuation;
import ai.labs.eddi.engine.memory.model.PendingContinuationCandidate;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.FireStatus;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.directory.DirectoryUser;
import ai.labs.eddi.engine.security.spaces.directory.UserDirectory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Turns a claimed continuation schedule into the next turn of its conversation
 * (see {@link ConversationContinuations}). Called by
 * {@code ScheduleFireExecutor} under the poller's cluster-wide claim.
 * <p>
 * <b>At-least-once in, once out.</b> The schedule machinery delivers at least
 * once: a node that dies after the turn ran but before the fire was recorded
 * leaves the claim to be stolen, and the schedule fires again. Two guards keep
 * that from running the turn twice:
 * <ol>
 * <li>Before anything runs, the stored conversation is checked for a step
 * marked with this continuation's number ({@code continuation:number}) — the
 * marker the turn itself wrote before it was persisted. Found: the fire
 * completes and nothing runs.</li>
 * <li>The turn carries an automatic {@code Idempotency-Key}
 * ({@value #IDEMPOTENCY_KEY_PREFIX}{@code <n>}). Two fires that both pass the
 * first check — possible only while the first one's turn is still running —
 * meet in the {@code Idempotency-Key} machinery: on one node the duplicate is
 * answered with the running turn's outcome; on another, the conversation lease
 * serializes them and the duplicate, rebuilt over the newer document, finds the
 * key recorded and is dropped without running.</li>
 * </ol>
 * <p>
 * <b>What stops a continuation.</b> Answered {@code COMPLETED} (the schedule is
 * done, nothing is retried) and counted as refused: the conversation ended,
 * waits for a human, no longer exists, or is restricted (GDPR Art. 18); its
 * owner may no longer {@code USE} the agent (enforced workspaces); the job was
 * handed over from a discussion somebody else reads by now, or one that is
 * gone; the continuation already ran; a cancel or an end withdrew it
 * ({@code ContinuationWithdrawal}, asked again when the turn is about to
 * start); the stored conversation's pending decision is no longer the one the
 * schedule was armed for and the newer decision is confirmed armed (it carries
 * the job on; this can happen while a recovery sweep was enabling this one);
 * the continuation turn was interrupted (a cancel or the watchdog — the chain
 * stops). The decision check reads the stored conversation before the turn is
 * queued, outside the conversation lease: a newer decision committed between
 * that read and the turn starting is not caught by it. Answered {@code FAILED}
 * — retried with the schedule backoff and finally dead-lettered, like any lost
 * turn — when it could not run for a reason that may pass: the agent is not
 * deployed, a quota or capacity refusal, a store failure (also one that hides
 * who reads the discussion the job was handed over from), a turn that failed, a
 * conversation busy with another turn.
 * <p>
 * <b>Deferred.</b> Answered {@code SKIPPED} — the poller fires the schedule
 * again {@link ConversationContinuations#DEFER_INTERVAL} later, with no failure
 * counted — while the newer decision is not confirmed armed yet
 * ({@link ConversationContinuations#supersession}): if a later turn retires it
 * unarmed, this older one still carries the job on. Bounded by the decision's
 * age; past it the fire runs when the newer decision was never armed, and is
 * retired on an armed one — except, with the recovery sweep on, on an enabled
 * row whose record is not marked handled yet, which a recovery may still take
 * back: that keeps the fire deferred.
 * <p>
 * The turn runs with no caller identity, like every scheduled turn:
 * {@code ${caller:token}} fails closed in it.
 */
@ApplicationScoped
public class ContinuationFireHandler {

    private static final Logger LOGGER = Logger.getLogger(ContinuationFireHandler.class);

    /**
     * How often, and how far apart, a fire looks for its turn in the stored
     * conversation after the reply arrived: about two seconds in all, enough for
     * the persist that follows the reply.
     */
    static final int COMMIT_CHECK_ATTEMPTS = 20;
    static final long COMMIT_CHECK_INTERVAL_MS = 100;

    /** Prefix of the automatic {@code Idempotency-Key} of a continuation turn. */
    public static final String IDEMPOTENCY_KEY_PREFIX = "eddi-continuation-";

    /** The outcome of a fire: a {@link FireStatus} name and, when not run, why. */
    public record Result(String status, String error) {
        static Result completed() {
            return new Result(FireStatus.COMPLETED.name(), null);
        }

        static Result stopped(String reason) {
            return new Result(FireStatus.COMPLETED.name(), "Continuation not run: " + reason);
        }

        static Result failed(String error) {
            return new Result(FireStatus.FAILED.name(), error);
        }

        /**
         * {@code SKIPPED}: nothing ran and nothing broke. The poller re-arms a
         * continuation's one-shot {@link ConversationContinuations#DEFER_INTERVAL}
         * later without counting a failure.
         */
        static Result deferred(String reason) {
            return new Result(FireStatus.SKIPPED.name(), "Continuation deferred: " + reason);
        }
    }

    private final IConversationService conversationService;
    private final IConversationMemoryStore conversationMemoryStore;
    private final ConversationContinuations continuations;

    /**
     * The owner's {@code USE} re-check ({@link #refusalForAccess}). Field-injected
     * so the tests that build this handler with its constructor keep working; null
     * there, where no re-check runs.
     */
    @Inject
    ResourceAccessGuard resourceAccessGuard;

    /** Where the owner's team subjects come from; null in the same tests. */
    @Inject
    UserDirectory userDirectory;

    @Inject
    public ContinuationFireHandler(IConversationService conversationService, IConversationMemoryStore conversationMemoryStore,
            ConversationContinuations continuations) {
        this.conversationService = conversationService;
        this.conversationMemoryStore = conversationMemoryStore;
        this.continuations = continuations;
    }

    /**
     * Runs the continuation the schedule metadata names, waiting at most
     * {@code timeout} for the turn. Never throws.
     *
     * @param scheduleId
     *            the id of the claimed schedule: what a withdrawal names a schedule
     *            by that carries no epoch
     * @param scheduleUserId
     *            the schedule's {@code userId}, which the engine sets to the
     *            conversation's owner when it arms a continuation; a fire whose
     *            schedule names someone else runs nothing
     * @param input
     *            the agent designer's {@code continuationInput} (the schedule's
     *            message), {@code null} for an empty input
     */
    public Result fire(Map<String, Object> metadata, String scheduleId, String scheduleUserId, String input, Duration timeout) {
        String conversationId = metadata != null ? asString(metadata.get(ConversationContinuations.METADATA_CONVERSATION_ID_KEY)) : null;
        Integer number = metadata != null ? asInt(metadata.get(ConversationContinuations.METADATA_NUMBER_KEY)) : null;
        Integer max = metadata != null ? asInt(metadata.get(ConversationContinuations.METADATA_MAX_KEY)) : null;
        if (conversationId == null || number == null || number < 1) {
            return Result.stopped("the schedule names no conversation or continuation number");
        }
        // Absent on a chain booked before the marker existed and on a channel chain:
        // neither is re-checked (see refusalForAccess). A recovered schedule carries
        // the marker unless its record says the chain is a channel's
        // (ConversationContinuations#recoveredBookedByAdmin).
        Boolean bookedByAdmin = metadata.get(ConversationContinuations.METADATA_BOOKED_BY_ADMIN_KEY) instanceof Boolean b ? b : null;
        try {
            ContinuationArm arm = ConversationContinuations.armOf(metadata, scheduleId);
            Result refused = refusalBeforeRun(conversationId, number, arm, scheduleUserId, bookedByAdmin);
            if (refused != null) {
                return refused;
            }
            return run(conversationId, number, arm, max, scheduleUserId, input, timeout, bookedByAdmin);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Result.failed("Interrupted while waiting for continuation " + number);
        } catch (Exception e) {
            return outcomeOf(conversationId, number, e);
        }
    }

    /**
     * The checks that need no turn: the conversation is gone, belongs to someone
     * other than the schedule's user, ended, paused, already ran this continuation,
     * withdrew it, or has a newer decision than the one this schedule was armed
     * for. {@code null} when the turn may run.
     */
    private Result refusalBeforeRun(String conversationId, int number, ContinuationArm arm, String scheduleUserId,
                                    Boolean bookedByAdmin)
            throws IResourceStore.ResourceStoreException {
        ConversationMemorySnapshot snapshot;
        try {
            snapshot = conversationMemoryStore.loadConversationMemorySnapshot(conversationId);
        } catch (IResourceStore.ResourceNotFoundException e) {
            snapshot = null;
        }
        if (snapshot == null) {
            return stop(ConversationContinuations.REASON_GONE, conversationId, "the conversation no longer exists");
        }
        if (!Objects.equals(snapshot.getUserId(), scheduleUserId)) {
            // Defence in depth behind the REST refusal of the marker: whatever wrote
            // this schedule, it does not run a turn in a conversation it does not own.
            return stop(ConversationContinuations.REASON_OWNER_MISMATCH, conversationId,
                    "the schedule's user does not own the conversation");
        }
        if (ConversationContinuations.ranIn(snapshot, number)) {
            return stop(ConversationContinuations.REASON_DUPLICATE, conversationId, "continuation " + number + " already ran");
        }
        if (snapshot.getContinuationWithdrawal() != null && snapshot.getContinuationWithdrawal().covers(arm)) {
            return stop(ConversationContinuations.REASON_WITHDRAWN, conversationId,
                    "continuation " + number + " was withdrawn (the job was cancelled or the conversation ended)");
        }
        String decisionId = arm.decisionId();
        boolean deferred = false;
        PendingContinuation newer = storedDecision(conversationId, decisionId);
        if (superseded(newer, number, decisionId)) {
            switch (continuations.supersession(conversationId, newer)) {
                case RETIRE -> {
                    return stop(ConversationContinuations.REASON_SUPERSEDED, conversationId,
                            "continuation " + number + "'s decision was replaced by a newer turn's, which carries the job on");
                }
                case DEFER -> deferred = true;
                case RUN -> LOGGER.warnf("Continuation %d of conversation %s runs: the newer decision that replaced it (%s) was never armed",
                        number, sanitize(conversationId), sanitize(newer.getDecisionId()));
            }
        }
        // A person can join the discussion between the booking and this fire.
        Readers readers = continuations.readersOfJob(snapshot, number, decisionId);
        if (readers == Readers.OTHERS) {
            return stop(ConversationContinuations.REASON_SHARED_DISCUSSION, conversationId,
                    "continuation " + number + " works for a discussion other people read, or whose participants nobody can name any more");
        }
        if (readers == Readers.UNKNOWN) {
            return Result.failed("Could not read who takes part in the discussion continuation " + number + " works for");
        }
        Result revoked = refusalForAccess(conversationId, snapshot, bookedByAdmin);
        if (revoked != null) {
            return revoked;
        }
        Result stateRefusal = refusalForState(conversationId, snapshot.getConversationState());
        if (stateRefusal != null || !deferred) {
            return stateRefusal;
        }
        // Not dropped and not run: the newer decision may still be lost, and then this
        // one is what carries the job on (see ConversationContinuations#supersession).
        continuations.defer(conversationId, number);
        return Result
                .deferred("continuation " + number + "'s decision was replaced by a newer turn's that is not confirmed armed yet; looked at again in "
                        + ConversationContinuations.DEFER_INTERVAL);
    }

    /**
     * The stored outbox record this fire is compared with, read from the primary
     * ({@link IConversationMemoryStore#readPendingContinuation}) and not taken from
     * the snapshot, which may come from a lagging member: a stale record naming the
     * older decision would let that decision's fire run, and retire the newer
     * decision's own fire. Not read for a schedule without a decision id, which is
     * never fenced ({@link #superseded}).
     */
    private PendingContinuation storedDecision(String conversationId, String decisionId) throws IResourceStore.ResourceStoreException {
        if (decisionId == null) {
            return null;
        }
        PendingContinuationCandidate stored = conversationMemoryStore.readPendingContinuation(conversationId);
        return stored != null ? stored.pending() : null;
    }

    /**
     * Whether the stored outbox record names a decision other than the one this
     * schedule was armed for: a newer turn decided again. Whether this fire is then
     * retired, deferred or still run is
     * {@link ConversationContinuations#supersession}'s answer. Only a record that
     * is there and differs counts. A record that a newer turn removed without
     * deciding again (an ordinary user turn between two continuations) leaves an
     * armed continuation to run, as it always has; a cancel or an end stops it by
     * other means. A schedule or a record without a decision id (armed before the
     * id existed) is never fenced.
     */
    static boolean superseded(PendingContinuation stored, int number, String decisionId) {
        if (decisionId == null || stored == null || stored.getDecisionId() == null) {
            return false;
        }
        return stored.getNumber() == null || stored.getNumber() != number || !decisionId.equals(stored.getDecisionId());
    }

    /**
     * The {@code USE} re-check every other scheduled fire gets
     * ({@code ScheduleFireExecutor#creatorUseCheck}), asked for the conversation's
     * owner: continuations are routed past that check because the engine, not a
     * person, created their schedule — which used to mean nobody re-checked at all,
     * so a user whose access to the agent was revoked still had the rest of the
     * chain run on it.
     * <p>
     * The owner's team subjects are the ones their most recent sign-in listed in
     * the user directory, so a share with one of their teams still counts. With no
     * directory (switched off, or no record of the owner) the owner's own access is
     * checked without teams: admitted, the fire runs; denied, the chain stops —
     * unless the agent is shared with some team
     * ({@link ResourceAccessGuard#someTeamMayUse}), which cannot be decided without
     * the owner's teams, so the fire is then left alone. Denied: the chain stops
     * ({@link ConversationContinuations#REASON_ACCESS_REVOKED}). A descriptor store
     * that cannot answer fails the fire, so it is retried rather than run
     * unchecked. With workspaces off everything is admitted, as everywhere else.
     * <p>
     * A chain an administrator booked in their own conversation is admitted, as
     * {@code creatorAdmin} admits a schedule: the schedule records it
     * ({@link ConversationContinuations#METADATA_BOOKED_BY_ADMIN_KEY}). A chain
     * booked before that marker existed carries none and is not re-checked —
     * stopping it would break long jobs already running. A schedule the recovery
     * sweep wrote always carries the marker, except for a channel chain, so a
     * recovered link of a pre-marker chain is re-checked. Neither is a chain no
     * person started in a conversation a channel minted an owner for (a Slack,
     * email or webhook sender): that owner is no signed-in user, and the
     * integration's creator was checked when it was configured, so it records no
     * marker either ({@link ConversationContinuations#STEP_STARTED_BY_NO_PERSON}).
     * A chain a schedule fire or any other unbound turn started in anybody else's
     * conversation — {@code system:scheduler}'s included — is re-checked, except
     * the fire of a schedule an administrator created, which books its chain as an
     * administrator's ({@link ConversationContinuations#recordBookingCaller}).
     */
    private Result refusalForAccess(String conversationId, ConversationMemorySnapshot snapshot, Boolean bookedByAdmin) {
        String owner = snapshot.getUserId();
        String agentId = snapshot.getAgentId();
        if (bookedByAdmin == null || resourceAccessGuard == null || owner == null || owner.isBlank() || agentId == null || agentId.isBlank()) {
            return null;
        }
        if (bookedByAdmin) {
            // checkPrincipalUse admits an administrator's booking before it reads
            // anything; asking the directory first would only let a directory outage
            // fail, and in the end stop, a chain the check admits.
            return null;
        }
        List<String> teams = ownerTeams(owner);
        boolean teamsKnown = teams != null;
        ResourceAccessGuard.UseCheck check = resourceAccessGuard.checkPrincipalUse(agentId, owner, teamsKnown ? teams : List.of(), false);
        if (check == ResourceAccessGuard.UseCheck.DENIED && !teamsKnown && resourceAccessGuard.someTeamMayUse(agentId)) {
            // No directory (or no record of the owner) and the owner's own access is gone,
            // but a team could still admit them: that cannot be decided without their
            // teams, so the fire is left alone rather than stopping a team-shared chain.
            return null;
        }
        if (check == ResourceAccessGuard.UseCheck.DENIED) {
            return stop(ConversationContinuations.REASON_ACCESS_REVOKED, conversationId,
                    "the conversation's owner may no longer use its agent");
        }
        if (check == ResourceAccessGuard.UseCheck.UNKNOWN) {
            return Result.failed("Could not verify that the conversation's owner may still use its agent");
        }
        return null;
    }

    /**
     * The owner's team subjects at their last sign-in, or {@code null} when the
     * directory has no record of them. A directory store failure propagates. Only
     * consulted under enforced workspaces (with them off {@code checkPrincipalUse}
     * admits everything first).
     */
    private List<String> ownerTeams(String owner) {
        if (!resourceAccessGuard.settings().isEnforcing()) {
            return List.of();
        }
        if (userDirectory == null || !userDirectory.isActive()) {
            return null;
        }
        // Read through, not the label cache: a directory that cannot answer throws, and
        // the fire fails and is retried rather than running unchecked.
        return userDirectory.findForAccessCheck(owner).map(DirectoryUser::teams).orElse(null);
    }

    private Result refusalForState(String conversationId, ConversationState state) {
        if (state == ConversationState.ENDED) {
            return stop(ConversationContinuations.REASON_ENDED, conversationId, "the conversation has ended");
        }
        if (state == ConversationState.AWAITING_HUMAN) {
            return stop(ConversationContinuations.REASON_AWAITING_HUMAN, conversationId,
                    "the conversation is awaiting a human decision; a resumed turn may continue it again");
        }
        return null;
    }

    private Result run(String conversationId, int number, ContinuationArm arm, Integer max, String scheduleUserId, String input,
                       Duration timeout, Boolean bookedByAdmin)
            throws Exception {
        var latch = new CountDownLatch(1);
        var outcome = new AtomicReference<SimpleConversationMemorySnapshot>();
        var skipped = new AtomicBoolean(false);
        InputData inputData = inputData(number, max, input, bookedByAdmin);
        inputData.setContinuationArm(arm);
        conversationService.say(conversationId, false, true, List.of(), inputData, false,
                new IConversationService.ConversationResponseHandler() {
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
                });
        if (!latch.await(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
            // Retried: by then the turn has either been recorded (the retry is a no-op)
            // or it has not run (the retry runs it).
            return Result.failed("Continuation " + number + " did not finish within " + timeout);
        }
        ConversationState state = outcome.get() != null ? outcome.get().getConversationState() : null;
        if (skipped.get()) {
            return afterSkip(conversationId, number, arm, scheduleUserId, state, bookedByAdmin);
        }
        if (state == ConversationState.ERROR) {
            return Result.failed("Continuation " + number + " failed (state ERROR)");
        }
        if (state == ConversationState.EXECUTION_INTERRUPTED) {
            return stop(ConversationContinuations.REASON_INTERRUPTED, conversationId,
                    "continuation " + number + " was interrupted; the chain stops");
        }
        // The reply reaches this handler before the turn is stored (renderOutput runs
        // inside the pipeline; the persist follows). A store that then fails would
        // leave a fire recorded COMPLETED for a turn that never committed — and,
        // since the successor is armed only after a successful store, a stopped
        // chain. Confirm the turn's marker reached the stored conversation; if it did
        // not, fail so the schedule retries (the marker and the Idempotency-Key keep
        // the retry to one run if the store was merely slow).
        if (!committed(conversationId, number)) {
            return Result.failed("Continuation " + number + " answered, but its turn was not found in the stored conversation; retried");
        }
        continuations.countRun();
        LOGGER.infof("Continuation %d of conversation %s ran (state %s)", number, sanitize(conversationId), state);
        return Result.completed();
    }

    /**
     * Whether continuation {@code number}'s marker is in the stored conversation,
     * re-checked briefly: the turn's store can still be in progress when its reply
     * arrives.
     */
    private boolean committed(String conversationId, int number) throws InterruptedException, IResourceStore.ResourceStoreException {
        for (int attempt = 0; attempt < COMMIT_CHECK_ATTEMPTS; attempt++) {
            if (attempt > 0) {
                Thread.sleep(COMMIT_CHECK_INTERVAL_MS);
            }
            ConversationMemorySnapshot snapshot;
            try {
                snapshot = conversationMemoryStore.loadConversationMemorySnapshot(conversationId);
            } catch (IResourceStore.ResourceNotFoundException e) {
                return false;
            }
            if (snapshot != null && ConversationContinuations.ranIn(snapshot, number)) {
                return true;
            }
        }
        return false;
    }

    /**
     * A skipped turn did not consume its input: a duplicate that found the key
     * recorded, a continuation withdrawn while its turn was queued, or a
     * conversation that was paused or busy when the turn's lease came. The stored
     * document decides which.
     */
    private Result afterSkip(String conversationId, int number, ContinuationArm arm, String scheduleUserId, ConversationState skippedIn,
                             Boolean bookedByAdmin)
            throws IResourceStore.ResourceStoreException {
        Result refused = refusalBeforeRun(conversationId, number, arm, scheduleUserId, bookedByAdmin);
        if (refused != null) {
            return refused;
        }
        return Result.failed("Continuation " + number + " was skipped: the conversation was in state " + skippedIn);
    }

    private Result outcomeOf(String conversationId, int number, Exception e) {
        if (e instanceof TurnIdempotencyService.TurnAlreadyRecordedException) {
            // The turn found this number already run in the conversation it loaded:
            // another delivery committed it after this fire's own check.
            return stop(ConversationContinuations.REASON_DUPLICATE, conversationId, "continuation " + number + " already ran");
        }
        if (e instanceof IConversationService.ConversationEndedException) {
            return stop(ConversationContinuations.REASON_ENDED, conversationId, "the conversation has ended");
        }
        if (e instanceof IConversationService.ConversationAwaitingApprovalException) {
            return refusalForState(conversationId, ConversationState.AWAITING_HUMAN);
        }
        if (e instanceof IConversationService.ConversationNotFoundException || e instanceof IResourceStore.ResourceNotFoundException) {
            return stop(ConversationContinuations.REASON_GONE, conversationId, "the conversation no longer exists");
        }
        if (e instanceof ProcessingRestrictedException) {
            return stop(ConversationContinuations.REASON_RESTRICTED, conversationId, "processing is restricted for the user (GDPR Art. 18)");
        }
        if (e instanceof IConversationService.AgentNotReadyException) {
            // Not dropped: an undeploy also disables the schedule, and a redeploy
            // re-enables it — this is the window in between, or a node still deploying.
            continuations.refuse(ConversationContinuations.REASON_UNDEPLOYED, conversationId, e.getMessage());
            return Result.failed("Continuation " + number + " not run: " + e.getMessage());
        }
        LOGGER.warnf("Continuation %d of conversation %s could not run: %s", number, sanitize(conversationId), e.toString());
        return Result.failed(e.getClass().getSimpleName() + ": " + e.getMessage());
    }

    private Result stop(String reason, String conversationId, String detail) {
        continuations.refuse(reason, conversationId, detail);
        return Result.stopped(detail);
    }

    /**
     * The input of continuation {@code number}: the designer's literal input, the
     * reserved {@code selfContinuation} context, the engine-only continuation
     * number, and the automatic {@code Idempotency-Key}.
     */
    public static InputData inputData(int number, Integer max, String input) {
        return inputData(number, max, input, null);
    }

    /**
     * {@link #inputData(int, Integer, String)}, carrying the chain's
     * booked-by-administrator marker on to the turn, which hands it to the next
     * continuation it books ({@code ConversationContinuations#bookedByAdmin}).
     */
    public static InputData inputData(int number, Integer max, String input, Boolean bookedByAdmin) {
        Map<String, Object> marker = new LinkedHashMap<>();
        marker.put("number", number);
        if (max != null) {
            marker.put("max", max);
        }
        Map<String, Context> context = new HashMap<>();
        context.put(ConversationContinuations.CONTEXT_KEY, new Context(Context.ContextType.object, marker));
        var inputData = new InputData(input != null ? input : "", context);
        inputData.setContinuationNumber(number);
        inputData.setContinuationBookedByAdmin(bookedByAdmin);
        inputData.setIdempotencyKey(IDEMPOTENCY_KEY_PREFIX + number);
        return inputData;
    }

    private static String asString(Object value) {
        return value instanceof String s && !s.isBlank() ? s : null;
    }

    private static Integer asInt(Object value) {
        return value instanceof Number n ? n.intValue() : null;
    }
}
