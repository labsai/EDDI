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
import ai.labs.eddi.integrations.discord.DiscordGroupPauseNotices.Poster;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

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
 * A new discussion is started only after the thread is claimed: a claim is
 * written to the link with {@code putIfAbsent} before the start and swapped for
 * the discussion's id after it, so two first commands (on any nodes) cannot
 * both start one; the second is told to wait. A claim its node never swapped
 * (it stopped mid-start) is given up after {@link #CLAIM_STALE_AFTER}.
 * <p>
 * The link lives in the shared {@link CacheFactory#DISCORD_GROUP_THREADS} cache
 * for {@link #MAPPING_TTL} (its own cluster bucket, so its age is not another
 * cache's), ids only; once it expires a command starts a new discussion.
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
    static final String NOT_YOURS = "This discussion was started by someone else, so only they can continue it. Run the command in "
            + "the channel to start your own.";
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
        DiscordGroupThreadListener listener = new DiscordGroupThreadListener(thread, pauses);
        String existing = threadDiscussions.get(threadKey);
        if (existing != null && existing.startsWith(CLAIM_PREFIX)) {
            if (!staleClaim(existing)) {
                // Another command is starting this thread's discussion right now.
                metrics.groupRun("busy");
                thread.post(STILL_RUNNING);
                return;
            }
            // A stale claim is taken over below, by a compare-and-set on it.
        } else if (existing != null) {
            switch (judge(existing, groupId, eddiUserId)) {
                case CONTINUE -> {
                    continueExisting(existing, question, listener, thread);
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
        // Claim the thread before anything starts, so a concurrent first command (on
        // this node or another: the cache is shared) cannot start a second discussion.
        // Both are compare-and-set on the shared cache: a free thread with
        // putIfAbsent, a stale claim or a stopped discussion with replace against the
        // value read above. (Not remove-then-put: the shared remove(key, value) is a
        // read followed by a delete, so two nodes could both clear and both claim.)
        String claim = CLAIM_PREFIX + clock.millis() + ":" + UUID.randomUUID();
        boolean claimed = existing == null
                ? threadDiscussions.putIfAbsent(threadKey, claim) == null
                : threadDiscussions.replace(threadKey, existing, claim);
        if (!claimed) {
            metrics.groupRun("busy");
            thread.post(STILL_RUNNING);
            return;
        }
        GroupConversation started;
        try {
            started = groups.startAndDiscussAsync(groupId, question, eddiUserId, listener);
        } catch (Exception e) {
            threadDiscussions.remove(threadKey, claim);
            LOGGER.warnf("[DISCORD] Could not start group %s: %s", sanitize(groupId), e.getMessage());
            metrics.groupRun("start_failed");
            thread.post(START_FAILED);
            return;
        }
        if (started == null || started.getId() == null) {
            threadDiscussions.remove(threadKey, claim);
        } else if (!threadDiscussions.replace(threadKey, claim, started.getId())) {
            LOGGER.debugf("[DISCORD] The thread's claim was gone before the link to %s could replace it", sanitize(started.getId()));
        }
        metrics.groupRun("started");
        await(listener, thread);
    }

    /**
     * Whether {@code claim} is older than {@link #CLAIM_STALE_AFTER}, or
     * unreadable.
     */
    boolean staleClaim(String claim) {
        String rest = claim.substring(CLAIM_PREFIX.length());
        int colon = rest.indexOf(':');
        try {
            long at = Long.parseLong(colon < 0 ? rest : rest.substring(0, colon));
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
        GroupConversation gc;
        try {
            gc = groups.readGroupConversation(groupConversationId);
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
     * Continues on this bean's executor — the group service runs a continue on the
     * caller's thread — and waits for it within the completion timeout.
     */
    private void continueExisting(String groupConversationId, String question, DiscordGroupThreadListener listener, Poster thread)
            throws InterruptedException {
        Future<GroupConversation> round = executor.submit(() -> groups.continueDiscussion(groupConversationId, question, listener));
        try {
            round.get(completionTimeoutSeconds, TimeUnit.SECONDS);
            metrics.groupRun("continued");
        } catch (TimeoutException e) {
            metrics.groupRun("timeout");
            thread.post(TOOK_TOO_LONG.formatted(completionTimeoutSeconds));
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IGroupConversationService.GroupExecutionException) {
                // The run started and failed: the listener has posted the failure.
                metrics.groupRun("failed");
            } else if (cause instanceof IGroupConversationService.GroupDiscussionException) {
                // Lost a race with another operation on the same discussion.
                metrics.groupRun("busy");
                thread.post(STILL_RUNNING);
            } else {
                LOGGER.warnf("[DISCORD] Could not continue group conversation %s: %s", sanitize(groupConversationId),
                        cause == null ? e.getMessage() : cause.getMessage());
                metrics.groupRun("start_failed");
                thread.post(START_FAILED);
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
