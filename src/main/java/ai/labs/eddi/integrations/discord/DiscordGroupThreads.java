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

import java.time.Duration;
import java.util.Set;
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
 * <li>a discussion of another group (the thread's target changed) or one that
 * ended without completing ({@code FAILED}, {@code CANCELLED},
 * {@code REJECTED}, {@code CLOSED}) is dropped and a new one starts;</li>
 * <li>one still running, synthesizing or waiting for a person is not split: the
 * thread is told to wait.</li>
 * </ul>
 * The link lives in the shared {@link CacheFactory#DISCORD_GROUP_THREADS} cache
 * for {@link #MAPPING_TTL} (its own cluster bucket, so its age is not another
 * cache's), ids only; once it expires a command starts a new discussion.
 * <p>
 * {@link #run} returns when the run stops or
 * {@code eddi.discord.group-completion-timeout-seconds} pass — for a start
 * (asynchronous in the group service) and for a continue (synchronous there, so
 * it runs on this bean's executor) alike — so the caller's turn slot is held,
 * bounded, for the whole discussion.
 *
 * @since 6.7.0
 */
@ApplicationScoped
public class DiscordGroupThreads {

    private static final Logger LOGGER = Logger.getLogger(DiscordGroupThreads.class);

    static final Duration MAPPING_TTL = Duration.ofDays(7);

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
        if (existing != null) {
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
                case REPLACE -> threadDiscussions.remove(threadKey, existing);
            }
        }
        GroupConversation started;
        try {
            started = groups.startAndDiscussAsync(groupId, question, eddiUserId, listener);
        } catch (Exception e) {
            LOGGER.warnf("[DISCORD] Could not start group %s: %s", sanitize(groupId), e.getMessage());
            metrics.groupRun("start_failed");
            thread.post(START_FAILED);
            return;
        }
        if (started != null && started.getId() != null && threadDiscussions.putIfAbsent(threadKey, started.getId()) != null) {
            // Two first commands raced: the first link wins, this run still answers.
            LOGGER.debugf("[DISCORD] Thread already linked to another discussion; %s runs unlinked", sanitize(started.getId()));
        }
        metrics.groupRun("started");
        await(listener, thread);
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
        if (gc == null || gc.getGroupId() == null || !gc.getGroupId().equals(groupId)) {
            return Verdict.REPLACE;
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
