/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ConversationStepSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ResultSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.WorkflowRunSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;

/**
 * Idempotent turns: the same {@code Idempotency-Key} on the same conversation
 * is one turn, however many times the request arrives.
 *
 * <p>
 * A caller whose own timeout is shorter than a turn gives up and sends the
 * request again. Without this the second request meets {@code 409 IN_PROGRESS},
 * and the first turn's answer — stored, but never seen — is lost. With a key it
 * is served instead:
 * </p>
 * <ol>
 * <li>the same key while the turn <b>runs</b>: wait for it (up to the caller's
 * budget) and answer with its result;</li>
 * <li>the same key shortly after it <b>completed</b> (a grace window on this
 * node, then the persisted step): the stored result, without a second run;</li>
 * <li>a different key, or none: an ordinary turn.</li>
 * </ol>
 *
 * <h2>Where the state lives</h2>
 * <ul>
 * <li><b>Persisted</b> — the key is stored on the turn's step
 * ({@value #STEP_KEY}), so a restart, or another node, still recognises
 * "already done" for as long as the step is among the conversation's latest and
 * the TTL has not passed. The stored result is the step itself, which is
 * persisted anyway.</li>
 * <li><b>In memory, this node only</b> — a map of in-flight keys to the future
 * of their turn, so a duplicate can <em>wait</em>, plus a short-lived copy of
 * the finished snapshot that bridges the moment between "the answer was handed
 * over" and "the step was persisted".</li>
 * </ul>
 *
 * <h2>Several nodes</h2>
 * <p>
 * In cluster mode a duplicate can land on a node other than the one running the
 * turn, where the in-flight map cannot see it, and is admitted as an owner. It
 * then queues for the conversation's lease behind the running turn and, when it
 * gets it, finds the conversation superseded and is rebuilt over the current
 * document — which is where {@link #isRecordedIn} catches it: the turn that
 * committed in the meantime carries the same key, so the duplicate is answered
 * as skipped ({@code 409} + {@code Retry-After}) instead of running a second
 * time, and its retry is served the stored answer by the persisted lookup on
 * any node. The lease makes the check and the run one step cluster-wide.
 * </p>
 *
 * <p>
 * Keys are scoped to the conversation — the same key on two conversations is
 * two different turns. A turn that <em>failed</em> is never remembered:
 * retrying a failed request with the same key must run it again, or the retry
 * the error invites would be useless.
 * </p>
 */
@ApplicationScoped
public class TurnIdempotencyService {

    private static final Logger LOGGER = Logger.getLogger(TurnIdempotencyService.class);

    /** The step-data key under which a completed turn records its key. */
    public static final String STEP_KEY = MemoryKeys.IDEMPOTENCY_KEY;

    /**
     * The prefix of a scheduled occurrence's key ({@code ScheduleFireExecutor}),
     * reserved: {@link #validateKey} refuses it from a client.
     */
    public static final String SCHEDULE_KEY_PREFIX = MemoryKeys.OCCURRENCE_KEY_PREFIX;

    /** Longest accepted key; longer is a 400. */
    public static final int MAX_KEY_LENGTH = 128;

    /** How many of the conversation's latest steps a persisted lookup inspects. */
    static final int MAX_STEPS_SCANNED = 50;

    /** How long a finished snapshot stays on this node to bridge the persist. */
    private static final Duration RECENT_GRACE = Duration.ofSeconds(30);

    private static final int MAX_TRACKED = 10_000;
    private static final int MAX_RECENT = 500;

    /**
     * What a finished turn handed its caller.
     *
     * @param cancelRequested
     *            somebody asked the turn to stop ({@code /cancel}, a cancelling
     *            disconnect): an interrupted turn then ended because it was
     *            cancelled, not because it timed out. Handed to the requests
     *            waiting on the same key, so they are told what the owner is told.
     *            In memory only, like the rest of this registry.
     */
    public record Outcome(SimpleConversationMemorySnapshot snapshot, boolean skipped, boolean cancelRequested) {
        public Outcome(SimpleConversationMemorySnapshot snapshot, boolean skipped) {
            this(snapshot, skipped, false);
        }
    }

    /** How a request relates to turns already seen with its key. */
    public enum Kind {
        /** First sight: run the turn, then {@code complete} or {@code abandon}. */
        OWNER,
        /** The turn is running: wait on {@link Admission#future()}. */
        WAIT,
        /** The turn finished: answer with {@link Admission#outcome()}. */
        REPLAY
    }

    /**
     * @param kind
     *            what the caller should do
     * @param future
     *            the running turn's result (OWNER: the one to complete; WAIT: the
     *            one to wait on)
     * @param outcome
     *            the stored result, for REPLAY
     */
    public record Admission(Kind kind, CompletableFuture<Outcome> future, Outcome outcome) {
    }

    /**
     * Looks the key up in the persisted conversation; empty when no turn holds it.
     */
    @FunctionalInterface
    public interface PersistedLookup {
        Outcome find() throws Exception;
    }

    private final Cache<String, CompletableFuture<Outcome>> inFlight;
    private final Cache<String, Outcome> recent;
    private final long ttlMs;
    private final long maxWaitMs;
    private final LongSupplier clock;
    private final MeterRegistry meterRegistry;

    @Inject
    public TurnIdempotencyService(
            @ConfigProperty(name = "eddi.turns.idempotency.ttl-seconds", defaultValue = "600") long ttlSeconds,
            @ConfigProperty(name = "systemRuntime.agentTimeoutInSeconds") int agentTimeoutSeconds,
            MeterRegistry meterRegistry) {
        this(ttlSeconds, agentTimeoutSeconds, meterRegistry, System::currentTimeMillis);
    }

    TurnIdempotencyService(long ttlSeconds, int agentTimeoutSeconds, MeterRegistry meterRegistry, LongSupplier clock) {
        this.meterRegistry = meterRegistry;
        this.ttlMs = Math.max(0, ttlSeconds) * 1000L;
        this.maxWaitMs = Math.max(1, agentTimeoutSeconds) * 1000L;
        this.clock = clock;
        // An owner whose turn never reaches a handler (the watchdog abandons it) would
        // otherwise leave its entry behind forever; the watchdog fires at the agent
        // timeout, so an entry older than that is dead.
        this.inFlight = Caffeine.newBuilder().maximumSize(MAX_TRACKED)
                .expireAfterWrite(Duration.ofMillis(maxWaitMs + 30_000L)).build();
        this.recent = Caffeine.newBuilder().maximumSize(MAX_RECENT).expireAfterWrite(RECENT_GRACE).build();
    }

    /** Whether the feature is on: a TTL of zero switches it off. */
    public boolean isEnabled() {
        return ttlMs > 0;
    }

    /**
     * Longest a duplicate waits for the running turn: the caller's own budget (the
     * {@code X-EDDI-Turn-Deadline-Ms} header) if it gave one, never more than the
     * agent timeout — the running turn is itself bounded by it.
     */
    public long waitBudgetMs(Long requestedDeadlineMs) {
        return requestedDeadlineMs != null && requestedDeadlineMs > 0 ? Math.min(requestedDeadlineMs, maxWaitMs) : maxWaitMs;
    }

    /**
     * Decides what to do with a request that carries {@code key}.
     * <p>
     * The order matters: in flight, then the on-node grace copy, then the persisted
     * step, and only then registration as the owner. A finishing turn fills the
     * grace copy <em>before</em> it leaves the in-flight map, so a duplicate that
     * misses the second always finds the first.
     */
    public Admission admit(String conversationId, String key, PersistedLookup persisted) throws Exception {
        String id = scoped(conversationId, key);

        CompletableFuture<Outcome> running = inFlight.getIfPresent(id);
        if (running != null) {
            return new Admission(Kind.WAIT, running, null);
        }
        Outcome finished = recent.getIfPresent(id);
        if (finished != null) {
            return new Admission(Kind.REPLAY, null, finished);
        }
        Outcome stored = persisted.find();
        if (stored != null) {
            return new Admission(Kind.REPLAY, null, stored);
        }

        CompletableFuture<Outcome> mine = new CompletableFuture<>();
        CompletableFuture<Outcome> raced = inFlight.asMap().putIfAbsent(id, mine);
        return raced != null ? new Admission(Kind.WAIT, raced, null) : new Admission(Kind.OWNER, mine, null);
    }

    /** Receives the result a request is answered with. */
    public interface SnapshotSink {
        void done(SimpleConversationMemorySnapshot snapshot);

        /**
         * {@link #done(SimpleConversationMemorySnapshot)}, saying whether the turn had
         * been asked to stop ({@link Outcome#cancelRequested()}): a sink that tells a
         * cancelled turn from a timed-out one overrides this.
         */
        default void done(SimpleConversationMemorySnapshot snapshot, boolean cancelRequested) {
            done(snapshot);
        }

        /** The turn was dropped without consuming the input (409 on REST). */
        void skipped(SimpleConversationMemorySnapshot snapshot);
    }

    /** The conversation as it stands now, converted for the caller. */
    @FunctionalInterface
    public interface CurrentSnapshot {
        SimpleConversationMemorySnapshot get() throws Exception;
    }

    /** Runs the request again from the top. */
    @FunctionalInterface
    public interface Retry {
        void run() throws Exception;
    }

    /**
     * Admits a keyed request and, unless it is the one to run the turn, answers it.
     * <p>
     * A duplicate of a <b>running</b> turn is answered when that turn finishes —
     * asynchronously, so no request thread is parked for the length of a model call
     * — or, once {@code requestedDeadlineMs} (capped at the agent timeout) has
     * passed, with the conversation as it then stands (an {@code IN_PROGRESS}
     * snapshot, i.e. today's {@code 409 retry shortly}). If the running turn is
     * refused before it ever ran, the duplicate becomes the owner and runs it
     * itself via {@code retry}.
     *
     * @return {@code true} if the caller owns the key and must now run the turn and
     *         report it through {@link #complete} / {@link #abandon}; {@code false}
     *         if the request has been (or will be) answered through {@code sink}
     */
    public boolean admitOrServe(String conversationId, String key, Long requestedDeadlineMs, PersistedLookup lookup, SnapshotSink sink,
                                CurrentSnapshot current, Retry retry)
            throws Exception {
        Admission admission = admit(conversationId, key, lookup);
        switch (admission.kind()) {
            case OWNER -> {
                return true;
            }
            case REPLAY -> {
                count("replayed");
                deliver(sink, admission.outcome());
                return false;
            }
            default -> {
                admission.future().copy().orTimeout(waitBudgetMs(requestedDeadlineMs), TimeUnit.MILLISECONDS).whenComplete((outcome, failure) -> {
                    try {
                        if (failure == null) {
                            count("waited");
                            deliver(sink, outcome);
                        } else if (failure instanceof TimeoutException) {
                            count("wait_timeout");
                            sink.skipped(current.get());
                        } else {
                            // The running turn was refused before it ran: nothing was
                            // consumed, so this request is simply the first one now.
                            retry.run();
                        }
                    } catch (Throwable e) {
                        LOGGER.warnf("Could not answer a duplicate of turn %s: %s", conversationId, e.getMessage());
                        answerWithCurrentState(sink, current, conversationId);
                    }
                });
                return false;
            }
        }
    }

    /** Last resort: a waiter must never be left to hit its own timeout. */
    private static void answerWithCurrentState(SnapshotSink sink, CurrentSnapshot current, String conversationId) {
        try {
            sink.skipped(current.get());
        } catch (Throwable fallback) {
            LOGGER.warnf("Could not answer a duplicate of turn %s even with the current state: %s", conversationId, fallback.getMessage());
        }
    }

    private static void deliver(SnapshotSink sink, Outcome outcome) {
        if (outcome.skipped()) {
            sink.skipped(outcome.snapshot());
        } else {
            sink.done(outcome.snapshot(), outcome.cancelRequested());
        }
    }

    private void count(String outcome) {
        if (meterRegistry != null) {
            meterRegistry.counter("eddi.turn.idempotency", "outcome", outcome).increment();
        }
    }

    /**
     * The owner's turn finished: wake the waiters and, for a result worth
     * replaying, keep it for the grace window.
     */
    public void complete(String conversationId, String key, Outcome outcome) {
        String id = scoped(conversationId, key);
        if (!outcome.skipped() && isReplayable(outcome.snapshot())) {
            recent.put(id, outcome);
        }
        CompletableFuture<Outcome> mine = inFlight.asMap().remove(id);
        if (mine != null) {
            mine.complete(outcome);
        }
    }

    /**
     * The conversation's last turn was answered but could not be persisted (a store
     * failure, a lost revision race, a fenced write): drop the answers kept for the
     * grace window, so a retry with the same key runs the turn again instead of
     * being handed a reply the conversation does not contain. The answer is kept
     * before the persist on purpose — the client gets it first — so this is the
     * other half of that order.
     */
    public void forgetUnpersisted(String conversationId) {
        if (conversationId == null) {
            return;
        }
        String prefix = scoped(conversationId, "");
        if (recent.asMap().keySet().removeIf(id -> id.startsWith(prefix))) {
            count("forgotten_unpersisted");
        }
    }

    /**
     * The owner's turn never produced a result (it was refused before running):
     * release the key so the next request can run it, and tell the waiters.
     */
    public void abandon(String conversationId, String key, Throwable cause) {
        CompletableFuture<Outcome> mine = inFlight.asMap().remove(scoped(conversationId, key));
        if (mine != null) {
            mine.completeExceptionally(cause);
        }
    }

    /**
     * A result is replayable when the turn settled. A failed or interrupted turn is
     * not: the caller is being told to retry it, and a replay would hand the same
     * failure back for the whole TTL (ten minutes by default).
     */
    public static boolean isReplayable(SimpleConversationMemorySnapshot snapshot) {
        ConversationState state = snapshot == null ? null : snapshot.getConversationState();
        return state == ConversationState.READY || state == ConversationState.ENDED || state == ConversationState.AWAITING_HUMAN;
    }

    /**
     * The index of the newest of the conversation's last steps that recorded
     * {@code key} no longer than the TTL ago, or {@code -1}.
     */
    public int findStoredStep(ConversationMemorySnapshot snapshot, String key) {
        List<ConversationStepSnapshot> steps = snapshot.getConversationSteps();
        if (steps == null || ttlMs <= 0) {
            return -1;
        }
        long now = clock.getAsLong();
        for (int i = steps.size() - 1, scanned = 0; i >= 0 && scanned < MAX_STEPS_SCANNED; i--, scanned++) {
            Date recordedAt = recordedAt(steps.get(i), key);
            if (recordedAt != null) {
                // The newest holder decides: an expired one means a new turn, and the
                // older ones are older still.
                return now - recordedAt.getTime() <= ttlMs ? i : -1;
            }
        }
        return -1;
    }

    private static Date recordedAt(ConversationStepSnapshot step, String key) {
        if (step == null || step.getWorkflows() == null) {
            return null;
        }
        for (WorkflowRunSnapshot workflow : step.getWorkflows()) {
            if (workflow == null || workflow.getLifecycleTasks() == null) {
                continue;
            }
            for (ResultSnapshot result : workflow.getLifecycleTasks()) {
                if (result != null && STEP_KEY.equals(result.getKey()) && key.equals(result.getResult())) {
                    return result.getTimestamp() != null ? result.getTimestamp() : new Date(0);
                }
            }
        }
        return null;
    }

    private static String scoped(String conversationId, String key) {
        // Keys are printable ASCII with no control characters, so the newline cannot
        // occur in either part and the pair cannot collide.
        return conversationId + '\n' + key;
    }

    /**
     * Checks a caller-supplied key: 1 to {@value #MAX_KEY_LENGTH} printable ASCII
     * characters (no spaces at the ends, no control characters). Returns it, or
     * {@code null} when {@code raw} is {@code null}.
     *
     * @throws InvalidIdempotencyKeyException
     *             when the key is blank, too long or not printable
     */
    public static String validateKey(String raw) {
        if (raw == null) {
            return null;
        }
        if (raw.startsWith(SCHEDULE_KEY_PREFIX)) {
            // The scheduler reads a stored key of this form as "this occurrence already
            // ran" (ScheduleFireExecutor): a client turn carrying one in a persistent
            // conversation would make the scheduler skip its input.
            throw new InvalidIdempotencyKeyException("Idempotency keys starting with '" + SCHEDULE_KEY_PREFIX + "' are reserved for the scheduler");
        }
        if (raw.isBlank()) {
            throw new InvalidIdempotencyKeyException("The idempotency key must not be blank");
        }
        if (raw.length() > MAX_KEY_LENGTH) {
            throw new InvalidIdempotencyKeyException("The idempotency key is longer than " + MAX_KEY_LENGTH + " characters");
        }
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < 0x20 || c > 0x7e) {
                throw new InvalidIdempotencyKeyException("The idempotency key may only contain printable ASCII characters");
            }
        }
        if (raw.charAt(0) == ' ' || raw.charAt(raw.length() - 1) == ' ') {
            throw new InvalidIdempotencyKeyException("The idempotency key must not start or end with a space");
        }
        return raw;
    }

    /**
     * Whether {@code snapshot} holds a turn recorded under {@code key} within the
     * TTL — a duplicate of that turn must not run again.
     */
    public boolean isRecordedIn(ConversationMemorySnapshot snapshot, String key) {
        return key != null && isEnabled() && findStoredStep(snapshot, key) >= 0;
    }

    /**
     * Whether any step of {@code snapshot} recorded {@code key}, however long ago
     * and however many turns back — or carries it for a turn an undo took off the
     * history ({@link MemoryKeys#SETTLED_OCCURRENCE_KEYS}): undoing the transcript
     * does not undo what the turn did. Only for a caller whose keys name one unit
     * of work for good and are never reused — a scheduled occurrence
     * ({@code ScheduleFireExecutor}), whose retry can come after the TTL has
     * passed. Request keys, which a client may reuse once the TTL is over, go
     * through {@link #isRecordedIn}.
     */
    public boolean isRecordedAtAnyTime(ConversationMemorySnapshot snapshot, String key) {
        List<ConversationStepSnapshot> steps = snapshot == null ? null : snapshot.getConversationSteps();
        if (key == null || steps == null) {
            return false;
        }
        for (int i = steps.size() - 1; i >= 0; i--) {
            ConversationStepSnapshot step = steps.get(i);
            if (step == null || step.getWorkflows() == null) {
                continue;
            }
            for (WorkflowRunSnapshot workflow : step.getWorkflows()) {
                if (workflow == null || workflow.getLifecycleTasks() == null) {
                    continue;
                }
                for (ResultSnapshot result : workflow.getLifecycleTasks()) {
                    if (result != null && marksSettled(result.getKey(), result.getResult(), key)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * {@link #isRecordedAtAnyTime(ConversationMemorySnapshot, String)} on the live
     * memory a turn is built over, without converting every step into a snapshot
     * first: same rule ({@link #marksSettled}), read from the steps' own data.
     */
    public boolean isRecordedInLiveMemory(IConversationMemory memory, String key) {
        IConversationMemory.IConversationStepStack steps = memory == null ? null : memory.getAllSteps();
        if (key == null || steps == null) {
            return false;
        }
        for (int i = 0; i < steps.size(); i++) {
            IConversationMemory.IConversationStep step = steps.get(i);
            if (step == null) {
                continue;
            }
            for (IData<?> data : step.getAllElements()) {
                if (data != null && marksSettled(data.getKey(), data.getResult(), key)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * The one rule both lookups share: a step datum settles {@code key} when it is
     * the step's own recorded key ({@link #STEP_KEY}), or a list of occurrences an
     * undo carried onto the step ({@link MemoryKeys#SETTLED_OCCURRENCE_KEYS}).
     * Exact keys: step lookups by key are otherwise prefix matches.
     */
    static boolean marksSettled(String dataKey, Object value, String key) {
        if (STEP_KEY.equals(dataKey)) {
            return key.equals(value);
        }
        return MemoryKeys.SETTLED_OCCURRENCE_KEYS.equals(dataKey) && value instanceof Collection<?> keys && keys.contains(key);
    }

    /**
     * A queued turn found, once it held the conversation's lease, that a turn with
     * its own {@code Idempotency-Key} committed while it waited: it is a duplicate
     * and is not run.
     */
    public static class TurnAlreadyRecordedException extends IllegalStateException {
        public TurnAlreadyRecordedException(String conversationId) {
            super("a turn with the same Idempotency-Key was recorded on conversation " + conversationId
                    + " while this request waited for it; not running it twice");
        }
    }

    /** A malformed {@code Idempotency-Key}; the REST layer answers 400. */
    public static class InvalidIdempotencyKeyException extends RuntimeException {
        public InvalidIdempotencyKeyException(String message) {
            super(message);
        }
    }

    /** Test hook: how many turns are currently tracked as running. */
    int inFlightCount() {
        ConcurrentMap<String, CompletableFuture<Outcome>> map = inFlight.asMap();
        return map.size();
    }
}
