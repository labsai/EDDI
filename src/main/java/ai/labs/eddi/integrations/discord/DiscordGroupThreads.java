/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.GroupConversationState;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.caching.CacheFactory;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.cluster.ClusterUnavailableException;
import ai.labs.eddi.engine.groups.budget.TeamBudgetRefusedException;
import ai.labs.eddi.engine.lifecycle.model.ControlSignal;
import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.integrations.discord.DiscordGroupPauseNotices.Poster;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Group discussions in a Discord thread (D2, REST only).
 * <p>
 * The first command routed to a {@code GROUP} target in a thread starts a
 * discussion as that Discord user and links it to the thread; a later command
 * <em>by the same user, for the same group</em> continues it
 * ({@link IGroupConversationService#continueDiscussion}, another round). The
 * link is checked against the stored discussion before every continue:
 * <ul>
 * <li>another user's discussion is not continued — REST checks ownership before
 * a continue too, and a round runs the members' conversations with the owner's
 * memory — the command is refused with a notice;</li>
 * <li>one still running, synthesizing or waiting for a person is not split —
 * not even when the thread's target changed to another group: the thread is
 * told to wait;</li>
 * <li>a discussion of another group (the thread's target changed) or one that
 * ended without completing ({@code FAILED}, {@code CANCELLED},
 * {@code REJECTED}, {@code CLOSED}) is dropped and a new one starts.</li>
 * </ul>
 * Every change to a thread's discussion goes through a claim on its link, a
 * compare-and-set on the shared cache, so two commands (on any nodes) never act
 * on one thread at once; the second is told to wait:
 * <ul>
 * <li>a start writes a claim with {@code putIfAbsent} (or over the stopped
 * discussion it replaces) and swaps it for the new discussion's id;</li>
 * <li>a continuation swaps the discussion's id for a claim that names it, and
 * swaps it back when the round ends, so a command that would replace the
 * discussion (the thread's target changed) cannot do so mid-round.</li>
 * </ul>
 * A claim older than {@link #CLAIM_STALE_AFTER} is one whose node may have
 * stopped: a continuation's claim is judged by the discussion it names (still
 * running: wait), a start's claim is taken over. A start whose claim was taken
 * over meanwhile cancels the discussion it started, so a thread never ends up
 * with two. A failed start releases its claim by a compare-and-set to
 * {@link #RELEASED}, a claim that is stale at once, so it cannot remove a claim
 * that replaced its own (the shared cache's {@code remove(key, value)} reads,
 * then deletes unconditionally).
 * <p>
 * The link lives in the shared {@link CacheFactory#DISCORD_GROUP_THREADS} cache
 * for {@link #MAPPING_TTL} (its own cluster bucket, so its age is not another
 * cache's), ids only; once it expires a command starts a new discussion. The
 * cache fails closed: while the cluster's shared state cannot be reached, a
 * command is refused ({@link #CLUSTER_UNAVAILABLE}) rather than decided on one
 * node's copy.
 * <p>
 * {@link #run} returns when the run stops or
 * {@code eddi.discord.group-completion-timeout-seconds} pass, whichever comes
 * first — for a start (asynchronous in the group service) and for a continue
 * (synchronous there, so it runs on this bean's executor) alike. The caller's
 * turn slot is held that long and no longer: a discussion that runs past the
 * timeout keeps running without one.
 *
 * @since 6.7.0
 */
@ApplicationScoped
public class DiscordGroupThreads {

    private static final Logger LOGGER = Logger.getLogger(DiscordGroupThreads.class);

    static final Duration MAPPING_TTL = Duration.ofDays(7);

    /** What a link holds while a start is under way, before the discussion's id. */
    static final String CLAIM_PREFIX = "claim:";

    /**
     * What a released claim leaves: stale from the start, so the next command takes
     * it over.
     */
    static final String RELEASED = CLAIM_PREFIX + "0:released";

    /**
     * How long a claim keeps others waiting. A start returns in well under this
     * (the discussion itself runs asynchronously); an older claim is one whose node
     * stopped before swapping it.
     */
    static final Duration CLAIM_STALE_AFTER = Duration.ofMinutes(2);

    /** States in which a discussion is still going and must not be split. */
    static final Set<GroupConversationState> RUNNING = Set.of(GroupConversationState.CREATED, GroupConversationState.IN_PROGRESS,
            GroupConversationState.SYNTHESIZING, GroupConversationState.AWAITING_APPROVAL, GroupConversationState.AWAITING_HUMAN_INPUT);

    static final String START_FAILED = "⚠️ I couldn't start the group discussion. Please try again.";
    static final String STILL_RUNNING = "⏳ The discussion is still running or waiting for a person; ask again once it has finished.";
    static final String BUDGET_REFUSED = "⚠️ This team has no budget left for another round this month, so the discussion cannot be continued.";
    static final String NOT_YOURS = "This discussion was started by someone else, so only they can continue it. Run the command in "
            + "the channel to start your own.";
    static final String CLUSTER_UNAVAILABLE = "⚠️ EDDI cannot reach its shared state right now, so it cannot tell whether this "
            + "thread's discussion is running. Please try again in a minute.";
    static final String TOOK_TOO_LONG = "⏳ The discussion is taking longer than %d seconds; it keeps running, and its result is "
            + "kept in EDDI.";

    private final IGroupConversationService groups;
    private final ICache<String, String> threadDiscussions;
    private final DiscordGroupPauseNotices pauses;
    private final DiscordMetrics metrics;
    private final int completionTimeoutSeconds;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Clock clock = Clock.systemUTC();

    @Inject
    public DiscordGroupThreads(IGroupConversationService groups, ICacheFactory cacheFactory, Instance<DiscordGroupPauseNotices> pauses,
            DiscordMetrics metrics,
            @ConfigProperty(name = "eddi.discord.group-completion-timeout-seconds", defaultValue = "900") int completionTimeoutSeconds) {
        this(groups, cacheFactory.getCache(CacheFactory.DISCORD_GROUP_THREADS, MAPPING_TTL),
                pauses != null && pauses.isResolvable() ? pauses.get() : DiscordGroupPauseNotices.PLAIN, metrics, completionTimeoutSeconds);
    }

    DiscordGroupThreads(IGroupConversationService groups, ICache<String, String> threadDiscussions, DiscordGroupPauseNotices pauses,
            DiscordMetrics metrics, int completionTimeoutSeconds) {
        this.groups = groups;
        this.threadDiscussions = threadDiscussions;
        this.pauses = pauses != null ? pauses : DiscordGroupPauseNotices.PLAIN;
        this.metrics = metrics != null ? metrics : DiscordMetrics.none();
        this.completionTimeoutSeconds = completionTimeoutSeconds;
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    /**
     * Starts or continues the thread's discussion with {@code question} and posts
     * it into the thread.
     *
     * @param threadKey
     *            the application and thread ({@code <applicationId>|<threadId>})
     * @param eddiUserId
     *            {@code discord:<userId>}: who asks
     */
    public void run(String threadKey, String groupId, String eddiUserId, String question, Poster thread) throws InterruptedException {
        try {
            runClaimed(threadKey, groupId, eddiUserId, question, thread);
        } catch (ClusterUnavailableException e) {
            // Fail closed: one node's copy of the link cannot say whether another node is
            // starting or running this thread's discussion.
            LOGGER.warnf("[DISCORD] Group thread links unavailable: %s", e.getMessage());
            metrics.groupRun("cluster_unavailable");
            thread.post(CLUSTER_UNAVAILABLE);
        }
    }

    private void runClaimed(String threadKey, String groupId, String eddiUserId, String question, Poster thread)
            throws InterruptedException {
        // Nothing the discussion says reaches the thread until this command knows the
        // thread is its own: a start whose claim was taken over, or a continuation
        // fenced out by a replacement, is silent (see GatedPoster).
        GatedPoster gate = new GatedPoster(thread);
        DiscordGroupThreadListener listener = new DiscordGroupThreadListener(gate, pauses);
        String existing = threadDiscussions.get(threadKey);
        String linked = existing;
        if (existing != null && existing.startsWith(CLAIM_PREFIX)) {
            if (!staleClaim(existing)) {
                // Another command is starting or continuing this thread's discussion now.
                metrics.groupRun("busy");
                thread.post(STILL_RUNNING);
                return;
            }
            // A stale continuation claim is judged by its discussion; a stale start claim
            // is taken over below. Either way by a compare-and-set on the claim.
            linked = claimedDiscussion(existing);
        }
        if (linked != null) {
            switch (judge(linked, groupId, eddiUserId)) {
                case CONTINUE -> {
                    continueClaimed(threadKey, existing, linked, question, listener, gate, thread);
                    return;
                }
                case BUSY -> {
                    metrics.groupRun("busy");
                    thread.post(STILL_RUNNING);
                    return;
                }
                case NOT_OWNER -> {
                    metrics.groupRun("not_owner");
                    thread.post(NOT_YOURS);
                    return;
                }
                case REPLACE -> {
                    // the stopped discussion is replaced by the claim below
                }
            }
        }
        // Claim the thread before anything starts, so a concurrent command (on this
        // node
        // or another: the cache is shared) cannot start a second discussion. Both are
        // compare-and-set on the shared cache: a free thread with putIfAbsent, a stale
        // claim or a stopped discussion with replace against the value read above.
        // A replacement's claim names the discussion it replaces, so that when the
        // link cannot be put back (restore below during a cache outage) the next
        // command can still judge, and reach, that discussion once the claim is stale.
        String claim = newClaim(linked);
        boolean claimed = existing == null
                ? threadDiscussions.putIfAbsent(threadKey, claim) == null
                : threadDiscussions.replace(threadKey, existing, claim);
        if (!claimed) {
            metrics.groupRun("busy");
            thread.post(STILL_RUNNING);
            return;
        }
        if (linked != null && !stillReplaceable(linked, groupId, eddiUserId)) {
            // The verdict above was read before this command held the link, and a
            // continuation of the old discussion may have run (and paused for a person)
            // in between, restoring the same discussion id. Judged again while holding
            // the claim: a discussion that is going again keeps the thread.
            restore(threadKey, claim, existing);
            metrics.groupRun("busy");
            thread.post(STILL_RUNNING);
            return;
        }
        GroupConversation started;
        try {
            // The last look before the discussion is launched: a claim that went stale
            // and was taken over while this command was held up is not ours any more.
            // The service has no fence of its own, so what is left is the instant
            // between this read and the launch; the gate keeps even that start silent.
            if (!claim.equals(threadDiscussions.get(threadKey))) {
                gate.discard();
                metrics.groupRun("superseded");
                thread.post(STILL_RUNNING);
                return;
            }
            started = groups.startAndDiscussAsync(groupId, question, eddiUserId, listener);
        } catch (ClusterUnavailableException e) {
            gate.discard();
            throw e;
        } catch (Exception e) {
            gate.discard();
            release(threadKey, claim, linked);
            LOGGER.warnf("[DISCORD] Could not start group %s: %s", sanitize(groupId), e.getMessage());
            metrics.groupRun("start_failed");
            thread.post(START_FAILED);
            return;
        }
        if (started == null || started.getId() == null) {
            gate.discard();
            release(threadKey, claim, linked);
        } else if (!linkStrict(threadKey, claim, started.getId(), gate)) {
            // This start took longer than CLAIM_STALE_AFTER and another command took the
            // thread over meanwhile (or the link could not be written): the discussion it
            // started would run where no command reaches it, next to the other one.
            LOGGER.warnf("[DISCORD] The thread's claim was taken over before discussion %s was linked; cancelling it",
                    sanitize(started.getId()));
            gate.discard();
            cancelUnlinked(started.getId());
            metrics.groupRun("superseded");
            return;
        }
        gate.open();
        metrics.groupRun("started");
        await(listener, thread);
    }

    /**
     * Whether the thread's linked discussion may still be replaced, read again
     * while this command holds the thread's claim. A discussion that cannot be read
     * is not replaced.
     */
    private boolean stillReplaceable(String groupConversationId, String groupId, String eddiUserId) {
        return judge(groupConversationId, groupId, eddiUserId, true) == Verdict.REPLACE;
    }

    /**
     * Puts back the link a claim replaced, and only while the claim is still this
     * command's.
     */
    private void restore(String threadKey, String claim, String previous) {
        try {
            threadDiscussions.replace(threadKey, claim, previous);
        } catch (ClusterUnavailableException e) {
            // The claim goes stale; it names the old discussion (see newClaim at the
            // replacement), so the next command judges that discussion again.
            LOGGER.warnf("[DISCORD] Could not restore a group thread link: %s", e.getMessage());
        }
    }

    /**
     * The group of the discussion the thread is linked to, if there is one. A start
     * under way has no discussion yet, and a link whose discussion cannot be
     * resolved names nothing: the caller then routes as it would without a link. A
     * link that cannot be <em>read</em> (the shared cache is unreachable) is not an
     * absent one: the {@link ClusterUnavailableException} propagates, so the caller
     * refuses the command instead of routing the thread to the default target.
     */
    Optional<String> linkedGroupId(String threadKey) {
        try {
            String value = threadDiscussions.get(threadKey);
            String discussion = value == null ? null : value.startsWith(CLAIM_PREFIX) ? claimedDiscussion(value) : value;
            if (discussion == null) {
                return Optional.empty();
            }
            GroupConversation gc;
            try {
                gc = groups.readGroupConversation(discussion);
            } catch (IResourceStore.ResourceNotFoundException e) {
                // A secondary can lag the discussion's creation: not found there is
                // confirmed on the primary before the thread is routed as unlinked.
                gc = groups.readGroupConversationFromPrimary(discussion);
            }
            return gc == null || gc.getGroupId() == null ? Optional.empty() : Optional.of(gc.getGroupId());
        } catch (ClusterUnavailableException e) {
            throw e;
        } catch (IResourceStore.ResourceNotFoundException e) {
            return Optional.empty();
        } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
            LOGGER.debugf("[DISCORD] Could not read the thread's group link: %s", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Whether the discussion linked to the thread is still going, or its state is
     * unknown (a link that cannot be read is not a stopped discussion). A thread
     * without a link, or whose discussion has stopped, is not active. A cache
     * outage propagates as {@link ClusterUnavailableException}.
     */
    boolean linkedDiscussionActive(String threadKey) {
        String value = threadDiscussions.get(threadKey);
        if (value == null) {
            return false;
        }
        boolean claim = value.startsWith(CLAIM_PREFIX);
        String discussion = claim ? claimedDiscussion(value) : value;
        if (discussion == null) {
            // A start under way: no discussion yet, but one is about to run.
            return claim;
        }
        try {
            GroupConversation gc = groups.readGroupConversationFromPrimary(discussion);
            return gc != null && RUNNING.contains(gc.getState());
        } catch (IResourceStore.ResourceNotFoundException e) {
            return false;
        } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
            LOGGER.warnf("[DISCORD] Could not read group conversation %s: %s", sanitize(discussion), e.getMessage());
            return true;
        }
    }

    private String newClaim(String groupConversationId) {
        return CLAIM_PREFIX + clock.millis() + ":" + UUID.randomUUID() + (groupConversationId == null ? "" : ":" + groupConversationId);
    }

    /**
     * The discussion a continuation's claim names, or {@code null} for a start's
     * claim.
     */
    static String claimedDiscussion(String claim) {
        String[] parts = claim.substring(CLAIM_PREFIX.length()).split(":", 3);
        return parts.length == 3 && !parts[2].isBlank() ? parts[2] : null;
    }

    /**
     * As {@link #link}, for a start: a cache outage is not a lost claim. The
     * start's output is dropped and the discussion cancelled either way, but an
     * outage is thrown, so the caller says so (the thread's user otherwise gets no
     * word).
     */
    private boolean linkStrict(String threadKey, String claim, String groupConversationId, GatedPoster gate) {
        try {
            return threadDiscussions.replace(threadKey, claim, groupConversationId);
        } catch (ClusterUnavailableException e) {
            LOGGER.warnf("[DISCORD] Could not link discussion %s to its thread: %s", sanitize(groupConversationId), e.getMessage());
            // A write the server applied can still fail here (a lost reply), so the failure
            // does not say the link is absent: the link is read before anything is
            // cancelled.
            Boolean linked = linkedTo(threadKey, groupConversationId);
            if (linked == null) {
                // Neither written nor not written can be shown: cancelling could stop the
                // discussion the thread names, leaving it running only costs its own timeouts.
                gate.discard();
                throw e;
            }
            if (linked) {
                return true;
            }
            gate.discard();
            cancelUnlinked(groupConversationId);
            throw e;
        }
    }

    /**
     * Whether the thread's link names {@code groupConversationId} (directly, or in
     * a continuation's claim); {@code null} when it cannot be read.
     */
    private Boolean linkedTo(String threadKey, String groupConversationId) {
        try {
            String current = threadDiscussions.get(threadKey);
            // A follow-up that already claimed the thread names this discussion in its
            // claim: the link was written, only its reply was lost.
            return groupConversationId.equals(current)
                    || current != null && current.startsWith(CLAIM_PREFIX) && groupConversationId.equals(claimedDiscussion(current));
        } catch (ClusterUnavailableException e) {
            return null;
        }
    }

    /** Swaps the claim for the discussion's id; false if the claim was gone. */
    private boolean link(String threadKey, String claim, String groupConversationId) {
        try {
            return threadDiscussions.replace(threadKey, claim, groupConversationId);
        } catch (ClusterUnavailableException e) {
            LOGGER.warnf("[DISCORD] Could not link discussion %s to its thread: %s", sanitize(groupConversationId), e.getMessage());
            return false;
        }
    }

    /**
     * Puts back the link the claim replaced, or releases the claim when there was
     * none, and only while the claim is still this command's. A failed replacement
     * start must not drop the discussion the thread had: the next command, if the
     * thread is bound back to its group, continues it.
     */
    private void release(String threadKey, String claim, String previous) {
        try {
            threadDiscussions.replace(threadKey, claim, previous == null || previous.startsWith(CLAIM_PREFIX) ? RELEASED : previous);
        } catch (ClusterUnavailableException e) {
            // The claim goes stale and is taken over.
            LOGGER.warnf("[DISCORD] Could not release a group thread claim: %s", e.getMessage());
        }
    }

    private void cancelUnlinked(String groupConversationId) {
        try {
            groups.cancelDiscussion(groupConversationId, ControlSignal.CANCEL_IMMEDIATE);
        } catch (Exception e) {
            LOGGER.warnf("[DISCORD] Could not cancel unlinked discussion %s: %s", sanitize(groupConversationId), e.getMessage());
        }
    }

    /**
     * Whether {@code claim} is older than {@link #CLAIM_STALE_AFTER}, or
     * unreadable.
     */
    boolean staleClaim(String claim) {
        String at0 = claim.substring(CLAIM_PREFIX.length()).split(":", 2)[0];
        try {
            long at = Long.parseLong(at0);
            return clock.millis() - at > CLAIM_STALE_AFTER.toMillis();
        } catch (NumberFormatException e) {
            return true;
        }
    }

    enum Verdict {
        CONTINUE, BUSY, NOT_OWNER, REPLACE
    }

    /** What to do with the thread's linked discussion. */
    Verdict judge(String groupConversationId, String groupId, String eddiUserId) {
        return judge(groupConversationId, groupId, eddiUserId, false);
    }

    /**
     * As above; {@code fromPrimary} reads the discussion from the authoritative
     * copy, for the check made while holding the replacement claim: a replica that
     * still shows COMPLETED must not let a paused discussion lose its link.
     */
    private Verdict judge(String groupConversationId, String groupId, String eddiUserId, boolean fromPrimary) {
        GroupConversation gc;
        try {
            gc = fromPrimary ? groups.readGroupConversationFromPrimary(groupConversationId) : groups.readGroupConversation(groupConversationId);
        } catch (IResourceStore.ResourceNotFoundException e) {
            return Verdict.REPLACE;
        } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
            LOGGER.warnf("[DISCORD] Could not read group conversation %s: %s", sanitize(groupConversationId), e.getMessage());
            return Verdict.BUSY;
        }
        if (gc == null) {
            return Verdict.REPLACE;
        }
        if (gc.getGroupId() == null || !gc.getGroupId().equals(groupId)) {
            // The thread's target changed. A discussion that is still going (paused for
            // a reviewer, say) keeps the thread: replacing its link would leave it
            // running where no command can reach it.
            return RUNNING.contains(gc.getState()) ? Verdict.BUSY : Verdict.REPLACE;
        }
        if (gc.getUserId() == null || !gc.getUserId().equals(eddiUserId)) {
            return Verdict.NOT_OWNER;
        }
        if (gc.getState() == GroupConversationState.COMPLETED) {
            return Verdict.CONTINUE;
        }
        return RUNNING.contains(gc.getState()) ? Verdict.BUSY : Verdict.REPLACE;
    }

    /**
     * Swaps the link for a claim naming the discussion, then continues on this
     * bean's executor — the group service runs a continue on the caller's thread —
     * and waits for it within the completion timeout. The claim is swapped back
     * when the round ends, also after the timeout: until then no other command can
     * continue or replace the discussion.
     */
    private void continueClaimed(String threadKey, String current, String groupConversationId, String question,
                                 DiscordGroupThreadListener listener, GatedPoster gate, Poster thread)
            throws InterruptedException {
        String claim = newClaim(groupConversationId);
        if (!threadDiscussions.replace(threadKey, current, claim)) {
            metrics.groupRun("busy");
            thread.post(STILL_RUNNING);
            return;
        }
        AtomicBoolean fencedOut = new AtomicBoolean();
        AtomicBoolean fenceUnreadable = new AtomicBoolean();
        // A round can fail after the waiting caller gave up; the worker then reports
        // it, once, whichever side sees both facts first.
        AtomicBoolean timedOut = new AtomicBoolean();
        AtomicBoolean reported = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Future<GroupConversation> round = executor.submit(OrgPropagation.wrap(() -> {
            try {
                // Fence: a claim that went stale while this round waited for its turn may
                // have been taken over by a command that replaces the discussion. Only a
                // round whose claim is still the thread's changes the discussion's state.
                String held;
                try {
                    held = threadDiscussions.get(threadKey);
                } catch (ClusterUnavailableException e) {
                    // Not a takeover: the shared state could not be read, so nothing continues.
                    held = null;
                    fenceUnreadable.set(true);
                }
                if (!claim.equals(held)) {
                    fencedOut.set(true);
                    gate.discard();
                    return null;
                }
                gate.open();
                return groups.continueDiscussion(groupConversationId, question, listener);
            } catch (Exception e) {
                failure.set(e);
                if (timedOut.get() && reported.compareAndSet(false, true)) {
                    reportContinueFailure(e, groupConversationId, listener, thread);
                }
                throw e;
            } finally {
                link(threadKey, claim, groupConversationId);
            }
        }));
        try {
            round.get(completionTimeoutSeconds, TimeUnit.SECONDS);
            if (fencedOut.get() && fenceUnreadable.get()) {
                LOGGER.warnf("[DISCORD] The thread's claim could not be read before discussion %s was continued; not continuing it",
                        sanitize(groupConversationId));
                metrics.groupRun("cluster_unavailable");
                thread.post(CLUSTER_UNAVAILABLE);
            } else if (fencedOut.get()) {
                LOGGER.warnf("[DISCORD] The claim on the thread was taken over before discussion %s was continued; not continuing it",
                        sanitize(groupConversationId));
                metrics.groupRun("superseded");
                thread.post(STILL_RUNNING);
            } else {
                metrics.groupRun("continued");
            }
        } catch (TimeoutException e) {
            metrics.groupRun("timeout");
            thread.post(TOOK_TOO_LONG.formatted(completionTimeoutSeconds));
            timedOut.set(true);
            Throwable late = failure.get();
            if (late != null && reported.compareAndSet(false, true)) {
                reportContinueFailure(late, groupConversationId, listener, thread);
            }
        } catch (ExecutionException e) {
            reportContinueFailure(e.getCause() == null ? e : e.getCause(), groupConversationId, listener, thread);
        }
    }

    /** Tells the thread why a continued round failed. */
    private void reportContinueFailure(Throwable cause, String groupConversationId, DiscordGroupThreadListener listener, Poster thread) {
        if (cause instanceof IGroupConversationService.GroupExecutionException) {
            // A run that started and failed was reported by the listener; one refused
            // before it ran (no phases, say) was not — the listener posts the failure
            // once either way.
            listener.onGroupError(null);
            metrics.groupRun("failed");
        } else if (cause instanceof TeamBudgetRefusedException) {
            // Waiting cannot clear a monthly budget refusal; no amounts are shown.
            metrics.groupRun("budget_refused");
            thread.post(BUDGET_REFUSED);
        } else if (cause instanceof IGroupConversationService.GroupEmailGateLostException) {
            // For good: waiting cannot bring the gate back.
            metrics.groupRun("start_failed");
            thread.post("⚠️ " + IGroupConversationService.GroupEmailGateLostException.MESSAGE);
        } else if (cause instanceof IGroupConversationService.GroupDiscussionException) {
            // Lost a race with another operation on the same discussion.
            metrics.groupRun("busy");
            thread.post(STILL_RUNNING);
        } else {
            LOGGER.warnf("[DISCORD] Could not continue group conversation %s: %s", sanitize(groupConversationId), cause.getMessage());
            metrics.groupRun("start_failed");
            thread.post(START_FAILED);
        }
    }

    /**
     * What a discussion posts, held back until its command knows the thread is its
     * own. {@link #open} sends what was held and everything after; {@link #discard}
     * drops it and everything after, so a discussion that lost the thread cannot
     * speak in it.
     */
    static final class GatedPoster implements Poster {
        private final Poster delegate;
        private final List<String> held = new ArrayList<>();
        private boolean open;
        private boolean draining;
        private boolean discarded;

        GatedPoster(Poster delegate) {
            this.delegate = delegate;
        }

        @Override
        public void post(String text) {
            synchronized (this) {
                if (discarded) {
                    return;
                }
                if (!open) {
                    held.add(text);
                    return;
                }
            }
            delegate.post(text);
        }

        /**
         * Sends what was held, in order, and then opens. The gate stays closed while
         * the backlog goes out, so a message that arrives meanwhile (a speaker's reply
         * behind a phase header) joins the end of the same queue instead of overtaking
         * it; the monitor is not held during the sends.
         */
        void open() {
            synchronized (this) {
                if (discarded || open || draining) {
                    return;
                }
                draining = true;
            }
            try {
                while (true) {
                    String next;
                    synchronized (this) {
                        if (discarded) {
                            return;
                        }
                        if (held.isEmpty()) {
                            open = true;
                            return;
                        }
                        next = held.remove(0);
                    }
                    delegate.post(next);
                }
            } finally {
                synchronized (this) {
                    draining = false;
                }
            }
        }

        void discard() {
            synchronized (this) {
                discarded = true;
                held.clear();
            }
        }
    }

    private void await(DiscordGroupThreadListener listener, Poster thread) throws InterruptedException {
        String stop = listener.awaitStop(Duration.ofSeconds(completionTimeoutSeconds));
        if (stop == null) {
            metrics.groupRun("timeout");
            thread.post(TOOK_TOO_LONG.formatted(completionTimeoutSeconds));
        }
    }
}
