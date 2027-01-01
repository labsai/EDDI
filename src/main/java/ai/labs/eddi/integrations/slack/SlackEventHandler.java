/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.slack;

import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.hitl.HitlPlanHash;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.engine.triggermanagement.IUserConversationStore;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.channels.ObserveGate;
import ai.labs.eddi.integrations.channels.hitl.ChannelApproverAuthority;
import ai.labs.eddi.integrations.channels.hitl.ChatHitlNotices;
import ai.labs.eddi.integrations.slack.hitl.ISlackApprovalRecordStore;
import ai.labs.eddi.modules.llm.tools.ToolCostTracker;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter.ResolvedTarget;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Core Slack event handler. Receives parsed events from
 * {@link ai.labs.eddi.integrations.slack.rest.RestSlackWebhook}, routes them to
 * the correct EDDI target (agent or group) via {@link ChannelTargetRouter},
 * manages conversation state (via {@link IUserConversationStore}), and posts
 * responses back to Slack (via {@link SlackWebApiClient}).
 * <p>
 * All credentials (bot tokens, signing secrets) are resolved from
 * {@link ChannelTargetRouter} — either from new-style
 * {@code ChannelIntegrationConfiguration} or legacy {@code ChannelConnector}.
 * <p>
 * Key behaviors:
 * <ul>
 * <li>De-duplicates events by {@code event_id} (Slack retries up to 3x)</li>
 * <li>Filters out bot's own messages to prevent infinite loops</li>
 * <li>Strips bot mention prefix from message text</li>
 * <li>Routes via colon-delimited trigger keywords (e.g.,
 * {@code architect:})</li>
 * <li>Thread target locking — first message locks the target for the
 * thread</li>
 * <li>Detects replies in agent threads to route context-aware follow-ups</li>
 * <li>Maps Slack threads → EDDI conversations via IUserConversationStore</li>
 * <li>Processes async to meet Slack's 3-second response requirement</li>
 * </ul>
 *
 * @since 6.0.0
 */
@ApplicationScoped
public class SlackEventHandler {

    private static final Logger LOGGER = Logger.getLogger(SlackEventHandler.class);

    /**
     * A leading user mention: {@code <@U0123BOTID> actual message}. It cannot tell
     * the bot from anybody else, so it only strips when the envelope named no bot
     * id; whether a message mentions THIS bot is {@code mentionsThisBot}.
     */
    private static final Pattern BOT_MENTION_PATTERN = Pattern.compile("^<@[A-Z0-9]+>\\s*");

    /**
     * Any user mention, anywhere in the text, in either of the two forms Slack
     * writes. Used only when the event envelope named no bot authorization, so this
     * app's own user id is unknown and every mention has to be treated as possibly
     * its own — see {@code mentionsThisBot}.
     */
    private static final Pattern ANY_MENTION_PATTERN = Pattern.compile("<@[A-Z0-9]+(\\|[^>]*)?>");

    /** Retry budget for reading the HITL bookmark after a pause (see H10). */
    private static final int HITL_BOOKMARK_READ_ATTEMPTS = 5;
    private static final long HITL_BOOKMARK_READ_DELAY_MS = 100;

    /**
     * Sentinel snapshots returned by {@link #sendAndWait} when a queued turn was
     * DROPPED (onSkipped) rather than executed. Distinguishing them from a real
     * pause snapshot prevents a dropped input from being mistaken for a fresh pause
     * (→ duplicate approval card, H4) or for a fresh agent response (→ stale
     * replay, H7). Identity-compared with {@code ==} — never inspected as data.
     */
    private static final SimpleConversationMemorySnapshot SKIPPED_STILL_AWAITING = new SimpleConversationMemorySnapshot();
    private static final SimpleConversationMemorySnapshot SKIPPED_NOT_ACTIVE = new SimpleConversationMemorySnapshot();
    /**
     * The queued turn was dropped because the conversation had ENDED by the time it
     * ran. Unlike {@link #SKIPPED_NOT_ACTIVE} this is not worth retrying on the
     * same conversation, so it is recovered from like an ended conversation found
     * up front: the thread gets a fresh one.
     */
    private static final SimpleConversationMemorySnapshot SKIPPED_ENDED = new SimpleConversationMemorySnapshot();

    /**
     * Posted in a thread before its first message goes to a fresh conversation,
     * when the conversation it replaces was ended because the agent version it ran
     * on was retired. Any other end is replaced silently — the thread's history is
     * still on screen, so nothing is lost for the user.
     */
    static final String AGENT_UPDATED_NOTICE = "🔄 I've been updated, so I'm starting a fresh conversation in this thread.";

    private final ChannelTargetRouter channelTargetRouter;
    private final ObserveGate observeGate;
    private final ToolCostTracker toolCostTracker;
    private final SlackWebApiClient slackApi;
    private final IConversationService conversationService;
    private final IGroupConversationService groupConversationService;
    private final IUserConversationStore userConversationStore;
    private final ICache<String, Boolean> eventDedup;
    private final ExecutorService executorService;

    /**
     * Unmentioned thread replies dropped because the bot takes no part in the
     * thread. Not an error: it is the rule working, and the number tells an
     * operator how much human-only thread traffic reaches the app.
     */
    private final Counter ignoredThreadReplies;

    private final MeterRegistry meterRegistry;

    /**
     * Turns that outlived the wait and are still being waited for. Bounded by
     * {@link #MAX_PENDING_LATE_ANSWERS}: each is only a callback on the turn's
     * future — no thread and no timer of its own — and each is released when the
     * turn completes, fails or runs out its window.
     */
    private final AtomicInteger pendingLateAnswers = new AtomicInteger();

    /**
     * How many late answers may be pending at once. Past it a turn that outlives
     * the wait gets the old notice (ask again) instead of a promise EDDI may not
     * keep.
     */
    static final int MAX_PENDING_LATE_ANSWERS = 200;

    /** The longest {@code Retry-After} a post waits out; a longer one is capped. */
    static final long MAX_RETRY_AFTER_MILLIS = 30_000L;

    /** Posted when a turn failed after the wait gave up. */
    static final String LATE_ANSWER_FAILED_NOTICE = "⚠️ Sorry, I could not finish that — the agent ran into an error. Please try again.";

    /** Posted when the wait gave up and the answer will follow. */
    static String lateAnswerPendingNotice(int waitedSeconds) {
        return "⏳ That is taking longer than " + waitedSeconds
                + " seconds. I'll post the answer in this thread when it is ready.";
    }

    /** Posted when a turn was still running after the late-answer window. */
    static String lateAnswerExpiredNotice(int windowSeconds) {
        return "⚠️ I stopped waiting for that answer after " + windowSeconds + " more seconds. Please ask again.";
    }

    /**
     * Inbound events admitted and not yet finished — running or waiting to run.
     * Taken on the webhook thread with {@code tryAcquire}, so the HTTP request
     * never waits for it. The executor creates a virtual thread per task, which
     * bounds nothing by itself: a burst of events (or of Slack's retries) used to
     * start as many concurrent turns as there were events.
     */
    private final Semaphore admittedEvents;

    /**
     * Events actually being processed. An admitted event's virtual thread blocks on
     * this — cheap for a virtual thread — which is what makes the excess of
     * {@link #admittedEvents} over this a queue.
     */
    private final Semaphore runningEvents;

    /** Last time an overload was logged, so a burst logs once, not per event. */
    private final AtomicLong lastOverloadWarnMillis = new AtomicLong();

    private static final long OVERLOAD_WARN_INTERVAL_MILLIS = 10_000L;

    /**
     * Timeouts and the API retry budget. These were compile-time constants, so an
     * agent whose turn legitimately ran past sixty seconds always failed on Slack
     * and worked over {@code /v1}, with no way to tune it short of a rebuild.
     */
    private final SlackConfig slackConfig;

    /**
     * Tracks active group discussion listeners keyed by Slack message ts. Used to
     * detect user thread-replies for follow-up conversations. Uses ICache with TTL
     * to prevent unbounded growth — follow-ups are only useful shortly after a
     * discussion finishes.
     */
    private final ICache<String, GroupFollowUp> activeGroupListeners;

    /**
     * {@code channel:thread} of a thread a group discussion was started in, to the
     * discussion's id, so an unmentioned reply in that thread continues it instead
     * of starting and paying for a new one. As long-lived as the thread lock, and
     * shared across nodes in cluster mode like it.
     */
    private final ICache<String, String> threadDiscussions;

    /**
     * {@code channel:thread:user} keys of users known to have no part in a thread
     * (see {@code participatesInThread}): a node-local copy of "the database holds
     * no mapping", whose removals are announced to the other nodes in cluster mode
     * ({@code CacheFactory.INVALIDATED}). Bounded by size and
     * {@link #NON_PARTICIPATION_TTL}.
     */
    private final ICache<String, Boolean> nonParticipants;

    /**
     * Persisted record of every approval card posted, keyed by
     * {@code (integrationName, conversationId, pause identity)}. It is both the
     * idempotency marker — one card per pending pause: a card is posted once when a
     * pause is first observed (a normal-turn pause, or an
     * init-turn/CONVERSATION_START pause detected on the next say — H8), and
     * re-message-while-paused must not re-post, while a later distinct pause in the
     * same conversation still gets its own card (F12) — and the binding the
     * interactivity endpoint checks before it accepts a decision (see
     * {@link ISlackApprovalRecordStore}). Persisted rather than cached, so neither
     * guarantee is lost on a restart. The record is removed on FAILED delivery so a
     * retry can re-attempt.
     */
    private final ISlackApprovalRecordStore approvalRecords;

    /**
     * Retained but intentionally NOT used to migrate memories out of the shared
     * bare Slack-id namespace (Finding B): the raw id carries no workspace, the
     * namespace is shared across every source, and team_id is attacker-supplied in
     * a validly-signed event — so any standalone move could relocate a victim's
     * legacy memories into an attacker's namespace. Kept so the no-migration
     * invariant is enforceable in tests and for a future workspace-safe migration.
     */
    @SuppressWarnings("unused")
    private final IUserMemoryStore userMemoryStore;

    /** With meters kept locally — for tests that do not look at them. */
    public SlackEventHandler(ChannelTargetRouter channelTargetRouter,
            ObserveGate observeGate,
            ToolCostTracker toolCostTracker,
            SlackWebApiClient slackApi,
            IConversationService conversationService,
            IGroupConversationService groupConversationService,
            IUserConversationStore userConversationStore,
            ICacheFactory cacheFactory,
            SlackConfig slackConfig,
            ISlackApprovalRecordStore approvalRecords,
            IUserMemoryStore userMemoryStore) {
        this(channelTargetRouter, observeGate, toolCostTracker, slackApi, conversationService, groupConversationService,
                userConversationStore, cacheFactory, slackConfig, approvalRecords, userMemoryStore,
                new SimpleMeterRegistry());
    }

    /**
     * Whether an integration's approver list may decide for an agent or group.
     * Field-injected so the constructors keep their shape; null in hand-built
     * tests, where every list may.
     */
    @Inject
    ChannelApproverAuthority approverAuthority;

    @Inject
    public SlackEventHandler(ChannelTargetRouter channelTargetRouter,
            ObserveGate observeGate,
            ToolCostTracker toolCostTracker,
            SlackWebApiClient slackApi,
            IConversationService conversationService,
            IGroupConversationService groupConversationService,
            IUserConversationStore userConversationStore,
            ICacheFactory cacheFactory,
            SlackConfig slackConfig,
            ISlackApprovalRecordStore approvalRecords,
            IUserMemoryStore userMemoryStore,
            MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
        this.ignoredThreadReplies = meterRegistry.counter("eddi.slack.thread.replies.ignored");
        this.nonParticipants = cacheFactory.getCache(NON_PARTICIPATION_CACHE, NON_PARTICIPATION_TTL);
        this.channelTargetRouter = channelTargetRouter;
        this.observeGate = observeGate;
        this.toolCostTracker = toolCostTracker;
        this.slackApi = slackApi;
        this.conversationService = conversationService;
        this.groupConversationService = groupConversationService;
        this.userConversationStore = userConversationStore;
        this.slackConfig = slackConfig;
        this.eventDedup = cacheFactory.getCache("slack-event-dedup", Duration.ofMinutes(10));
        this.activeGroupListeners = cacheFactory.getCache("slack-group-listeners", Duration.ofHours(2));
        this.threadDiscussions = cacheFactory.getCache(THREAD_DISCUSSIONS_CACHE, Duration.ofHours(24));
        this.approvalRecords = approvalRecords;
        this.userMemoryStore = userMemoryStore;
        this.executorService = Executors.newVirtualThreadPerTaskExecutor();
        int running = Math.max(1, slackConfig.getMaxConcurrentEvents());
        this.runningEvents = new Semaphore(running);
        // Summed as a long and saturated: running + queued near Integer.MAX_VALUE
        // wrapped to a negative permit count, which Semaphore accepts — and then
        // every event was refused and no worker could ever release a permit.
        long admitted = (long) running + Math.max(0, slackConfig.getMaxQueuedEvents());
        this.admittedEvents = new Semaphore((int) Math.min(Integer.MAX_VALUE, admitted));
    }

    /**
     * What became of an inbound event. Only {@link #OVERLOADED} changes the HTTP
     * answer: the webhook refuses the delivery with a retryable status so that
     * Slack sends it again.
     */
    public enum Admission {
        /** Handed to a worker. */
        ACCEPTED,
        /** Already seen under the same {@code event_id} — a Slack retry. */
        DUPLICATE,
        /**
         * Every processing slot and queue place is taken. The event's {@code event_id}
         * is not claimed, so Slack's redelivery is processed rather than taken for a
         * duplicate.
         */
        OVERLOADED
    }

    /** How long shutdown waits for admitted events before interrupting them. */
    private static final Duration SHUTDOWN_GRACE = Duration.ofSeconds(10);

    @PreDestroy
    void shutdown() {
        shutdown(SHUTDOWN_GRACE);
    }

    /** {@link #shutdown()} with the grace period as a parameter, for tests. */
    void shutdown(Duration grace) {
        executorService.shutdown();
        try {
            if (!executorService.awaitTermination(grace.toMillis(), TimeUnit.MILLISECONDS)) {
                executorService.shutdownNow();
            }
        } catch (InterruptedException e) {
            executorService.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Handle an incoming Slack event asynchronously. Called from the webhook
     * endpoint after signature verification. Returns immediately — processing
     * happens on a virtual thread.
     *
     * @param eventId
     *            the unique event ID (for dedup)
     * @param event
     *            the parsed event JSON as a Map
     * @param botUserId
     *            this app's own Slack user id, from the event envelope, or
     *            {@code null} when it did not carry one. Used only to tell a
     *            message addressed to this bot from one that merely mentions
     *            somebody — see {@code handleObservedMessage}.
     */
    public Admission handleEventAsync(String eventId, Map<String, Object> event, String botUserId) {
        return handleEventAsync(eventId, event, botUserId, EventOrigin.UNKNOWN);
    }

    /**
     * What the webhook established about an event beyond its body.
     *
     * @param teamId
     *            the workspace from the envelope's {@code team_id} — qualifies the
     *            EDDI user id (see {@link SlackUserIdentity}); {@code null} falls
     *            back to the event's own {@code team} field
     * @param signingIntegrationName
     *            for an event in a channel no integration owns (a DM), the
     *            integration whose signing secret authenticated it — the DM is
     *            routed to that integration's default target rather than to an
     *            arbitrary one. {@code null} when routing goes by channel, or the
     *            signer was a legacy connector
     * @param verifiedSigningSecret
     *            the signing secret that verified the event (the channel owner's,
     *            or for an unowned channel the signer's). Every route the event
     *            takes — including a thread lock or a group follow-up, both found
     *            by a timestamp the sender chooses — must belong to an integration
     *            or legacy connector holding this secret. {@code null} only for an
     *            event with no channel (which is dropped anyway); with no secret no
     *            route matches. A resolved secret, so never logged
     */
    public record EventOrigin(String teamId, String signingIntegrationName, String verifiedSigningSecret) {
        /** Nothing verified: such an event routes nowhere. */
        public static final EventOrigin UNKNOWN = new EventOrigin(null, null, null);

        @Override
        public String toString() {
            return "EventOrigin[teamId=" + teamId + ", signingIntegrationName=" + signingIntegrationName + "]";
        }
    }

    /**
     * A group discussion's agent message, registered for follow-up routing: the
     * listener that holds its context, the route that started the discussion (its
     * credentials, and the app a follow-up must come from) and the channel it ran
     * in.
     */
    record GroupFollowUp(SlackGroupDiscussionListener listener, ResolvedTarget route, String channelId) {
    }

    /**
     * @param origin
     *            workspace and signing integration established by the webhook — see
     *            {@link EventOrigin}
     * @return whether the event was handed to a worker, skipped as a duplicate, or
     *         refused because inbound processing is at capacity
     *         ({@code eddi.slack.max-concurrent-events} running plus
     *         {@code eddi.slack.max-queued-events} waiting)
     */
    public Admission handleEventAsync(String eventId, Map<String, Object> event, String botUserId, EventOrigin origin) {
        EventOrigin effectiveOrigin = origin != null ? origin : EventOrigin.UNKNOWN;
        // De-duplicate: Slack retries events up to 3 times. putIfAbsent, not
        // get-then-put:
        // two deliveries racing through the gap were both processed (a double reply).
        // In cluster mode the cache is shared by every node, so a retry that the load
        // balancer sends to another replica is caught too.
        //
        // An event without an event_id is processed without de-duplication. A null
        // key threw from the node-local cache (so the webhook answered 400 and the
        // event was never handled), and the shared cache stringified it to "null",
        // so every id-less event after the first was dropped as a "duplicate".
        // Slack always sends an event_id on event_callback; a key derived from
        // channel and ts instead would collapse a message and its app_mention, which
        // Slack delivers as two events for one ts.
        //
        // Capacity is taken before the id is claimed. The other way round, a claim
        // existed for an event that might still be refused: a retry arriving in that
        // gap was answered 200 as a duplicate, the first delivery was then refused
        // with 503 and its claim dropped — and since Slack stops redelivering on the
        // 200, neither delivery processed the event. Now only an admitted event
        // holds a claim, so a duplicate is always of an event that was admitted.
        boolean deduplicated = eventId != null && !eventId.isBlank();
        if (!admittedEvents.tryAcquire()) {
            return refuseOverloaded(eventId, false);
        }
        if (deduplicated && eventDedup.putIfAbsent(eventId, Boolean.TRUE) != null) {
            admittedEvents.release();
            LOGGER.debugf("Duplicate Slack event %s — skipping", sanitize(eventId));
            return Admission.DUPLICATE;
        }
        try {
            executorService.submit(OrgPropagation.wrap((Runnable) () -> runAdmitted(eventId, event, botUserId, effectiveOrigin)));
        } catch (RejectedExecutionException e) {
            // Shutting down: same outcome as a full queue, so Slack retries elsewhere.
            admittedEvents.release();
            return refuseOverloaded(eventId, deduplicated);
        }
        return Admission.ACCEPTED;
    }

    /**
     * Refuses an event for want of capacity. An event refused after its id was
     * claimed (only when the executor rejects it at shutdown) gives the claim back
     * first: the webhook answers with a retryable status, and the redelivery
     * carries the same {@code event_id} — left claimed, it would be skipped as a
     * duplicate and the event lost after all.
     */
    private Admission refuseOverloaded(String eventId, boolean claimed) {
        if (claimed) {
            eventDedup.remove(eventId);
        }
        long now = System.currentTimeMillis();
        long last = lastOverloadWarnMillis.get();
        if (now - last >= OVERLOAD_WARN_INTERVAL_MILLIS && lastOverloadWarnMillis.compareAndSet(last, now)) {
            LOGGER.warnf("Slack inbound events at capacity (%d running, %d queued) — refusing event %s so Slack redelivers it. "
                    + "Raise eddi.slack.max-concurrent-events / eddi.slack.max-queued-events if this persists.",
                    slackConfig.getMaxConcurrentEvents(), slackConfig.getMaxQueuedEvents(), sanitize(eventId));
        }
        return Admission.OVERLOADED;
    }

    /** Runs one admitted event once a processing slot is free. */
    private void runAdmitted(String eventId, Map<String, Object> event, String botUserId, EventOrigin origin) {
        try {
            runningEvents.acquire();
        } catch (InterruptedException e) {
            // Only shutdownNow() interrupts a waiting worker, once the shutdown grace
            // period has passed with every slot still taken. Slack was answered 200
            // when the event was admitted and will not redeliver it, so the event is
            // lost — say so rather than dropping it silently.
            LOGGER.warnf("Shutting down — dropping Slack event %s, which was accepted but was still waiting for a processing slot "
                    + "(eddi.slack.max-concurrent-events). Slack will not redeliver it.", sanitize(eventId));
            admittedEvents.release();
            Thread.currentThread().interrupt();
            return;
        }
        try {
            handleEventGuarded(eventId, event, botUserId, origin);
        } finally {
            runningEvents.release();
            admittedEvents.release();
        }
    }

    private void handleEventGuarded(String eventId, Map<String, Object> event, String botUserId, EventOrigin effectiveOrigin) {
        try {
            handleEvent(event, botUserId, effectiveOrigin);
        } catch (Exception e) {
            LOGGER.errorf(e, "Error handling Slack event %s", sanitize(eventId));

            // Best-effort error response to user (never leak internal details).
            // A timeout gets its own notice: the generic line reads as "the agent
            // broke" when what actually happened is that the turn is still running
            // and Slack stopped waiting, which is an operator-tunable limit rather
            // than a fault. Naming the property is the difference between a support
            // ticket and a one-line config change.
            String channelId = (String) event.get("channel");
            String threadTs = getThreadTs(event);
            if (channelId != null) {
                boolean timedOut = hasCause(e, TimeoutException.class);
                String notice = timedOut
                        ? "⏳ That took longer than " + slackConfig.getRequestTimeoutSeconds()
                                + " seconds, so I stopped waiting. The agent may still be working — "
                                + "ask again in a moment, or raise eddi.slack.request-timeout-seconds."
                        : "⚠️ Sorry, I encountered an error processing your message. Please try again.";
                try {
                    postMessage(channelId, threadTs, notice,
                            botTokenFor(channelId, effectiveOrigin, "im".equals(event.get("channel_type"))));
                } catch (Exception ignored) {
                    // Can't post error — nothing more we can do
                }
            }
        }
    }

    /**
     * Whether {@code route} belongs to the app whose signing secret verified the
     * event: its integration's (or legacy connector's) secret equals the verified
     * one. Fails closed when nothing was verified.
     */
    static boolean routeMatchesSigner(ResolvedTarget route, EventOrigin origin) {
        return route != null && origin != null
                && ChannelTargetRouter.secretsEqual(route.signingSecret(), origin.verifiedSigningSecret());
    }

    /**
     * Whether the channel still offers the target a thread is locked to. The lock
     * keeps the target the thread started with and every message renews it, so an
     * agent or group that was removed from the channel would go on answering in its
     * active threads. A DM's lock is matched with the targets of the app that
     * signed the reply instead ({@code threadCredentialsForDm}).
     */
    private boolean isStillServed(ResolvedTarget locked, String channelId) {
        var integration = locked.integration();
        if (integration != null) {
            return integration.getTargets() != null
                    && integration.getTargets().stream().anyMatch(target -> isSameTarget(target, locked.target()));
        }
        // A channel only a legacy connector serves: that connector's one target.
        ChannelTarget legacyTarget = channelTargetRouter.legacyTargetFor("slack", channelId);
        return legacyTarget == null || isSameTarget(legacyTarget, locked.target());
    }

    private static boolean isSameTarget(ChannelTarget a, ChannelTarget b) {
        return a != null && b != null && a.getType() == b.getType() && Objects.equals(a.getTargetId(), b.getTargetId());
    }

    /**
     * Whether {@code type} appears anywhere in the throwable's cause chain.
     * {@code sendAndWait}'s {@link TimeoutException} is wrapped by the layers
     * between it and the handler, so a top-level {@code instanceof} would miss it.
     */
    private static boolean hasCause(Throwable t, Class<? extends Throwable> type) {
        for (Throwable c = t; c != null; c = c.getCause() == c ? null : c.getCause()) {
            if (type.isInstance(c)) {
                return true;
            }
        }
        return false;
    }

    private void handleEvent(Map<String, Object> event, String botUserId, EventOrigin origin) throws Exception {
        String eventType = (String) event.get("type");
        String eventSubtype = (String) event.get("subtype");
        String eventChannel = (String) event.get("channel");
        String eventThreadTs = (String) event.get("thread_ts");
        // Never log the message BODY, at any level — a Slack message is end-user
        // content and may carry secrets pasted into a channel, and sanitize() strips
        // control characters, not credentials. Only its length is logged.
        int textLength = event.get("text") instanceof String t ? t.length() : 0;
        LOGGER.infof("[SLACK] Event received: type=%s, subtype=%s, channel=%s, thread_ts=%s, has_bot_id=%s, text_len=%d",
                sanitize(eventType), sanitize(eventSubtype), sanitize(eventChannel),
                sanitize(eventThreadTs), event.containsKey("bot_id"), textLength);

        // Filter bot's own messages (prevent infinite loop)
        if (event.containsKey("bot_id") || "bot_message".equals(event.get("subtype"))) {
            LOGGER.debugf("[SLACK] Ignoring bot message in channel %s", sanitize(String.valueOf(event.get("channel"))));
            return;
        }
        // The same loop guard for an event that names this app's own user as the
        // sender without a bot_id: answering it would be the bot talking to itself.
        if (botUserId != null && !botUserId.isBlank() && botUserId.equals(event.get("user"))) {
            LOGGER.debugf("[SLACK] Ignoring a message sent by this bot's own user in channel %s",
                    sanitize(String.valueOf(event.get("channel"))));
            return;
        }

        // Extract once — used for DM detection in both the message filter and
        // the DM fallback resolution (step 4 below)
        String channelType = (String) event.get("channel_type");
        boolean isDirectMessage = "im".equals(channelType);

        // For "message" events (from message.channels/groups/im subscriptions):
        // - DMs (channel_type: "im") → always process (no app_mention in DMs)
        // - Top-level channel messages → handled by app_mention, skip here
        // - Thread replies that mention THIS bot → app_mention handles them, skip here
        // - Thread replies without a mention → answered only in a thread the bot
        // already takes part in (it was mentioned there, or has spoken there)
        // The thread lock the participation check read, so routing does not read it a
        // second time; null when the check did not run or found no lock.
        ResolvedTarget participationLock = null;
        if ("message".equals(eventType)) {
            if (eventThreadTs == null && !isDirectMessage) {
                // Top-level channel message. Only app_mention answers these — unless
                // an observer is configured for the channel, which is the one case
                // where the bot may speak without being addressed. A channel with no
                // observers behaves exactly as it did before observe mode existed.
                if (handleObservedMessage(event, eventChannel, botUserId, origin)) {
                    return;
                }
                LOGGER.debugf("[SLACK] Ignoring top-level message event (use @mention)");
                return;
            }
            if (!isDirectMessage) {
                // A DM never gets an app_mention, so the mention test only applies in
                // a channel: a mention of THIS bot anywhere in the text, not any user's
                // mention at the start. A message and its app_mention therefore yield
                // one turn, whichever order the two arrive in. Only a CONFIRMED mention
                // steps aside: without the bot's id (an envelope with no authorization)
                // "thanks <@U0ALICE>" would read as the bot's own mention and be
                // dropped, though Slack sends no app_mention for it. Such a reply goes
                // on to the participation check, and the per-message de-duplication
                // below still makes a real mention of the bot one turn.
                if (botUserId != null && !botUserId.isBlank() && mentionsThisBot((String) event.get("text"), botUserId)) {
                    LOGGER.debugf("[SLACK] Ignoring a thread reply that mentions the bot (handled by app_mention)");
                    return;
                }
                Participation participation = participatesInThread(eventChannel, eventThreadTs, event, origin);
                if (participation == null) {
                    // A human-only thread: the bot was never part of it and the reply is
                    // addressed to somebody else. Answering would send private team talk
                    // to the model, at the agent's cost.
                    ignoredThreadReplies.increment();
                    LOGGER.debugf("[SLACK] Ignoring a thread reply in channel %s: the bot takes no part in the thread",
                            sanitize(eventChannel));
                    return;
                }
                participationLock = participation.lock();
            }
        }

        String text = (String) event.get("text");
        String slackUserId = (String) event.get("user");
        String channelId = (String) event.get("channel");

        if (text == null || text.isBlank() || slackUserId == null || channelId == null) {
            LOGGER.debugf("Incomplete Slack event — missing text/user/channel");
            return;
        }
        if (!SlackUserIdentity.isValidSlackUserId(slackUserId)) {
            LOGGER.warnf("Slack event with a malformed user id %s — ignoring", sanitize(slackUserId));
            return;
        }
        if (hasNoWorkspace(origin)) {
            return;
        }
        SlackUser user = slackUser(origin, slackUserId);

        // Whether the raw text names this bot, read before the mention is stripped: a
        // DM
        // gets only a message event, so "<@bot> start over" in a threaded DM is a
        // mention
        // that must start a new discussion, not continue the remembered one. Without
        // the
        // bot's id a mention cannot be detected, so a DM is then never taken for
        // unmentioned.
        boolean mentionDetectable = botUserId != null && !botUserId.isBlank();
        boolean mentionsBot = mentionDetectable && mentionsThisBot(text, botUserId);
        boolean unmentionedReply = "message".equals(eventType) && !mentionsBot && (mentionDetectable || !isDirectMessage);

        // Strip this bot's leading mention: "<@U0123BOTID> hello" → "hello". Another
        // user's mention is part of the message and stays.
        text = stripBotMention(text, botUserId);

        String threadTs = getThreadTs(event);

        if (text.isBlank()) {
            if ("message".equals(eventType) && !isDirectMessage) {
                // A channel thread reply that was only a mention — possible here only
                // without the bot's id, where any leading mention is stripped. If it
                // named the bot, its app_mention answers with the help text; if it
                // named somebody else, help would be noise.
                return;
            }
            postHelp(channelId, threadTs, botTokenFor(channelId, origin, isDirectMessage));
            return;
        }

        // One Slack message, one turn. Slack delivers a message that mentions the bot
        // as
        // two events (message + app_mention) with different event ids, which the
        // event-id de-duplication cannot see are one. The message path already steps
        // aside for a mention of this bot; this is the net under it for what that test
        // cannot tell. A DM has no second event, so it is not marked.
        String messageTs = (String) event.get("ts");
        if (messageTs != null && !isDirectMessage
                && eventDedup.putIfAbsent(messageDedupKey(origin, channelId, messageTs), Boolean.TRUE) != null) {
            LOGGER.debugf("[SLACK] Message %s in channel %s was already handled — skipping", sanitize(messageTs),
                    sanitize(channelId));
            return;
        }

        // 1. Check thread target lock (existing threads keep their target)
        String parentTs = (String) event.get("thread_ts");
        ResolvedTarget resolved = null;

        if (parentTs != null) {
            resolved = participationLock != null
                    ? participationLock
                    : channelTargetRouter.resolveThreadTarget("slack", channelId, parentTs);
            if (resolved != null && resolved.integration() == null && resolved.legacySigningSecret() == null) {
                // A channel no integration owns (a DM) gives the lock no credentials.
                // Take those of an integration or legacy connector that holds the
                // verifying secret AND has the locked target among its own targets;
                // otherwise one app's secret could continue a thread locked to
                // another app's agent.
                resolved = channelTargetRouter.threadCredentialsForDm("slack", resolved.target(),
                        origin.verifiedSigningSecret());
                if (resolved == null) {
                    LOGGER.warnf("[SLACK] Thread %s in channel %s is locked to a target the sending app does not "
                            + "serve — ignoring", sanitize(parentTs), sanitize(channelId));
                    return;
                }
            } else if (resolved != null && !isStillServed(resolved, channelId)) {
                // Resolved afresh below, as a new message would be; the thread is then
                // locked to that target.
                LOGGER.warnf("[SLACK] Thread %s in channel %s is locked to a target the channel no longer offers — choosing its "
                        + "target again", sanitize(parentTs), sanitize(channelId));
                resolved = null;
            }
        }

        // 2. Check group follow-up (thread root was a group discussion)
        if (resolved == null && parentTs != null
                && tryHandleAgentFollowUp(parentTs, channelId, user, text, threadTs, origin)) {
            return;
        }

        // 3. Fresh resolution via ChannelTargetRouter
        if (resolved == null) {
            resolved = channelTargetRouter.resolveTarget("slack", channelId, text);
        }

        // 4. DM fallback: if no explicit config for this channel (DMs use dynamic
        // D-prefixed IDs), fall back to any configured Slack integration's default
        // target
        if (resolved == null && isDirectMessage) {
            // Route to the integration whose secret signed this DM (the webhook
            // established it), not to whichever integration happens to be first. A
            // DM signed by a legacy connector goes to a legacy connector with that
            // secret — never to the first new-style integration.
            if (origin.signingIntegrationName() == null && origin.verifiedSigningSecret() != null) {
                resolved = channelTargetRouter.resolveLegacyDefaultForDm(text, origin.verifiedSigningSecret());
            } else {
                resolved = channelTargetRouter.resolveDefaultForDm("slack", text, origin.signingIntegrationName());
            }
        }

        if (resolved == null) {
            postHelp(channelId, threadTs, botTokenFor(channelId, origin, isDirectMessage));
            return;
        }

        // 5. The route must belong to the app that signed the event. The webhook
        // bound the signature to the channel's owner, but a route can come from
        // elsewhere — the DM fallback, a thread lock — so without this an event
        // signed by one app could run another app's target with its bot token.
        if (!routeMatchesSigner(resolved, origin)) {
            LOGGER.warnf("[SLACK] Event for channel %s resolved to a route of a different app — ignoring",
                    sanitize(channelId));
            return;
        }

        // A trigger word with nothing after it ("architect:") names a target and asks
        // nothing. It gets the help text, like a mention without text, and before the
        // lock: the question that follows chooses the thread's target.
        if (resolved.strippedMessage() != null && resolved.strippedMessage().isBlank()) {
            postHelp(channelId, threadTs, resolved.botToken());
            return;
        }

        // A reply in a thread that does not mention the bot (Slack sends a mention as
        // app_mention) continues the thread's discussion rather than starting one.
        boolean discussionReply = unmentionedReply && parentTs != null
                && resolved.target().getType() == ChannelTarget.TargetType.GROUP;

        // Lock target for this thread. For a reply to a discussion this waits until it
        // is known whose discussion it is: a reply that is ignored must not renew the
        // lock.
        if (threadTs != null && !discussionReply) {
            channelTargetRouter.lockThreadTarget("slack", channelId, threadTs, resolved.target());
        }

        // Resolve bot token once — passed explicitly to all post methods
        String botToken = resolved.botToken();
        switch (resolved.target().getType()) {
            case AGENT -> handleAgentConversation(resolved, channelId, user, threadTs, text, botToken);
            case GROUP -> handleGroupDiscussion(resolved, channelId, user.eddiUserId(), threadTs, text, botToken, discussionReply);
            default -> LOGGER.warnf("Unsupported target type: %s", resolved.target().getType());
        }
    }

    /**
     * Give a passive observer the chance to answer a message it was not addressed
     * in.
     *
     * Ordinary routing never reaches an unmentioned top-level channel message. An
     * observer does, so what "the user @mentioned the bot" would normally imply has
     * to be checked explicitly here. The bot's own messages are filtered for every
     * event before this point, which is what stops two observers in one channel
     * answering each other forever.
     *
     * @return {@code true} when an observer took the message, so the caller stops
     */
    private boolean handleObservedMessage(Map<String, Object> event, String channelId,
                                          String botUserId, EventOrigin origin) {
        try {
            return observeMessage(event, channelId, botUserId, origin);
        } catch (RuntimeException e) {
            // Selection runs synchronously inside handleEvent, whose catch posts
            // a user-visible apology into the channel. Nobody addressed the bot
            // here, so that apology would be the bot speaking uninvited about its
            // own internals. Fall through to the ordinary "ignore" instead.
            LOGGER.errorf(e, "[OBSERVE] Selection failed in channel %s", sanitize(channelId));
            return false;
        }
    }

    /**
     * The Slack message subtypes an observer may act on.
     * <p>
     * An absent subtype is an ordinary message and {@code file_share} is how a MIME
     * trigger is meant to fire. Everything else carried by this event is the
     * channel describing itself — joins, leaves, topic and name changes, pins --
     * and an observer watching all traffic would answer "@someone has joined the
     * channel" with an LLM turn, a thread, and a reply off its daily allowance. The
     * bot-message filter upstream does not cover these: they carry a human
     * {@code user} and no {@code bot_id}.
     */
    private static final Set<String> OBSERVABLE_SUBTYPES = Set.of("file_share");

    /** @see #OBSERVABLE_SUBTYPES */
    static boolean isObservableSubtype(String subtype) {
        return subtype == null || OBSERVABLE_SUBTYPES.contains(subtype);
    }

    private boolean observeMessage(Map<String, Object> event, String channelId,
                                   String botUserId, EventOrigin origin) {
        if (channelId == null) {
            return false;
        }
        String subtype = (String) event.get("subtype");
        if (!isObservableSubtype(subtype)) {
            LOGGER.debugf("[OBSERVE] Ignoring subtype %s in channel %s",
                    sanitize(subtype), sanitize(channelId));
            return false;
        }
        List<ChannelTarget> candidates = channelTargetRouter.observeCandidates("slack", channelId);
        if (candidates.isEmpty()) {
            return false;
        }

        String text = (String) event.get("text");
        String slackUserId = (String) event.get("user");
        if (!SlackUserIdentity.isValidSlackUserId(slackUserId) || hasNoWorkspace(origin)) {
            return false;
        }
        SlackUser user = slackUser(origin, slackUserId);
        // Slack delivers a channel mention TWICE: once as `message` and once as
        // `app_mention`. `app_mention` is the one that routes, so observing the
        // `message` copy would answer the same sentence a second time, possibly
        // from a different target.
        if (mentionsThisBot(text, botUserId)) {
            LOGGER.debugf("[OBSERVE] Skipping a mention in channel %s — app_mention answers it",
                    sanitize(channelId));
            return false;
        }
        // Files are how an observer watching for, say, PDFs is meant to fire, so a
        // message that is only an upload still counts even with empty text.
        List<String> mimeTypes = attachedMimeTypes(event);
        if ((text == null || text.isBlank()) && mimeTypes.isEmpty()) {
            return false;
        }

        // Before `select`, not after: selection now books the reply in the same
        // compare-and-set that grants it, so discovering the channel has no
        // credentials afterwards would burn a reply — and the cooldown — on a
        // message the bot was never able to answer.
        String botToken = channelTargetRouter.getBotToken("slack", channelId);
        if (botToken == null || botToken.isBlank()) {
            LOGGER.warnf("[OBSERVE] No bot token for channel %s — observers cannot reply",
                    sanitize(channelId));
            return false;
        }

        var match = observeGate.select("slack", channelId, candidates, text, mimeTypes);
        if (match.isEmpty()) {
            return false;
        }
        ChannelTarget target = match.get().target();

        // An observer answers in a thread under the message it reacted to. Replying
        // at top level would read as the bot joining the conversation, and every
        // reply would be a new root nobody can follow.
        String threadTs = firstNonBlank((String) event.get("thread_ts"), (String) event.get("ts"));
        var integration = channelTargetRouter.integrationFor("slack", channelId);
        ResolvedTarget resolved = new ResolvedTarget(target, text, integration, null, null);
        String message = text != null ? text : "";

        // No `recordResponse` here: `select` already booked the reply in the
        // same compare-and-set that granted it, which is what stops two events
        // arriving together from both being told there is room for one more.
        // The allowance is therefore spent at the moment the observer commits —
        // a turn that fails still used it, so a failing observer cannot retry
        // all day — and the spend is added below, once the figure exists.

        LOGGER.infof("[OBSERVE] Target '%s' answering an unaddressed message in channel %s",
                sanitize(target.getName()), sanitize(channelId));

        // Inline, on the worker that admitted this event: submitted to the executor,
        // the turn ran outside eddi.slack.max-concurrent-events — this handler
        // returned, released its slot, and the next observed message started another
        // turn while the first was still running.
        String conversationId = null;
        OptionalDouble costBefore = OptionalDouble.empty();
        CompletableFuture<SimpleConversationMemorySnapshot> stillRunning = null;
        // Set once a fresh conversation replaces an ended one, before the turn is
        // sent to it — so a re-sent turn that then FAILS is still charged on the
        // conversation it ran in, not on the ended one.
        AtomicReference<String> freshConversation = new AtomicReference<>();
        try {
            String intent = threadIntent(channelId, target.getTargetId(), threadTs);
            // Not addressed: a mapping this creates is marked as an observer's that
            // has not spoken, so it alone never makes the thread one the bot takes
            // part in (see participatesInThread).
            ThreadConversation thread = openThreadConversation(target.getTargetId(), user, intent, resolved, false);
            conversationId = thread.conversationId();
            costBefore = conversationCost(conversationId);
            // Nobody addressed the bot, so an observer's turn is never deferred: no
            // "taking longer" line, and no thread lock on the strength of one. This
            // virtual thread waits instead — the late-answer window on top of the
            // request timeout — so the spend below is read once the turn has ended.
            Sent sent = sendInThread(resolved, target.getTargetId(), user, intent, thread, channelId, threadTs,
                    message, botToken, LateWait.block(slackConfig.getLateAnswerWindowSeconds() * 1000L),
                    freshConversation::set, false);
            String deliveredTo = sent.conversationId();
            if (!deliveredTo.equals(conversationId)) {
                // The conversation ended between opening and sending and the
                // thread was given a fresh one. Its spend so far is this turn's,
                // so it is measured from zero.
                conversationId = deliveredTo;
                costBefore = OptionalDouble.of(0.0);
            }
            // Locked only now, once the observer has actually spoken. The
            // lock exists so a human replying under the observer's answer
            // reaches the observer rather than the channel's DEFAULT target.
            // Taken before the turn, a failure that posted nothing still left
            // the thread bound: for the 24h the lock lives, a colleague
            // replying there with an explicit `architect:` trigger would have
            // been silently routed to an observer that never said anything.
            // For the same reason a post Slack refused (ok:false) locks
            // nothing: the turn ran, but the observer did not speak.
            if (threadTs != null && sent.delivered()) {
                channelTargetRouter.lockThreadTarget("slack", channelId, threadTs, target);
                // And the durable record of it, which outlives the lock (24h,
                // and gone with a single node's restart): the mapping stops
                // being a silent observer's.
                confirmParticipation(intent, user.eddiUserId());
            }
        } catch (TurnTimeoutException e) {
            // Still running after the request timeout and the late-answer window:
            // nothing is posted (nobody asked), nothing is locked. What the turn
            // spends from here on is charged when it ends, below.
            stillRunning = e.pending();
            if (e.conversationId() != null && !e.conversationId().equals(conversationId)) {
                // The turn that timed out is the re-send to a fresh conversation —
                // the first had ended. Charge that one, measured from zero.
                conversationId = e.conversationId();
                costBefore = OptionalDouble.of(0.0);
            }
            LOGGER.warnf("[OBSERVE] Target '%s' was still answering in channel %s after the late-answer window "
                    + "— nothing posted", sanitize(target.getName()), sanitize(channelId));
        } catch (Exception e) {
            String fresh = freshConversation.get();
            if (fresh != null && !fresh.equals(conversationId)) {
                // The re-send to a fresh conversation failed — its spend so far is
                // still this turn's, measured from zero, as on the other paths.
                conversationId = fresh;
                costBefore = OptionalDouble.of(0.0);
            }
            LOGGER.errorf(e, "[OBSERVE] Target '%s' failed to answer in channel %s",
                    sanitize(target.getName()), sanitize(channelId));
        } finally {
            // Both reads or neither (see chargeObserver).
            //
            // Caught here, not left to the caller: the turn now runs inline, and a
            // failure escaping from here would be logged as a failed selection.
            try {
                OptionalDouble costAfter = conversationCost(conversationId);
                chargeObserver(channelId, target, conversationId, costBefore, costAfter);
                if (stillRunning != null && costAfter.isPresent()) {
                    // The rest of the spend, once the turn really ends — a callback on its
                    // future, no thread. Measured from the figure just charged, so nothing
                    // is charged twice.
                    String runningConversation = conversationId;
                    stillRunning.whenComplete((snapshot, error) -> chargeObserver(channelId, target, runningConversation,
                            costAfter, conversationCost(runningConversation)));
                }
            } catch (RuntimeException e) {
                LOGGER.warnf(e, "[OBSERVE] Could not record the cost of target '%s' answering in channel %s",
                        sanitize(target.getName()), sanitize(channelId));
            }
        }
        return true;
    }

    /**
     * Charge an observer what a turn spent between two readings. Both readings or
     * neither: a baseline that failed and a total that did not would make the delta
     * the conversation's ENTIRE history of tool spend, charged to this one turn —
     * which would retire the observer's daily budget on its first reply.
     */
    private void chargeObserver(String channelId, ChannelTarget target, String conversationId, OptionalDouble before,
                                OptionalDouble after) {
        if (before.isPresent() && after.isPresent()) {
            double spent = after.getAsDouble() - before.getAsDouble();
            if (spent > 0) {
                observeGate.addCost("slack", channelId, target, spent);
            }
        } else if (conversationId != null) {
            LOGGER.debugf("[OBSERVE] Cost for conversation %s is unknown — not charged", sanitize(conversationId));
        }
    }

    /**
     * Whether this message is addressed to THIS bot, anywhere in its text.
     *
     * With the envelope's bot user id this is exact: `<@U123>` matched anywhere, so
     * a mention after other text ("thanks @alice — @eddi can you look?") is
     * recognised, while a mention of somebody else is not.
     *
     * Without it — an envelope shape that carries no bot authorization — it falls
     * back to {@link #ANY_MENTION_PATTERN}: any mention of anyone, anywhere, is
     * treated as possibly this bot's. That errs towards silence in one direction
     * only. An observer stays quiet on "@alice can you check this?", which is a
     * miss; the alternative is answering a sentence `app_mention` is answering too,
     * which is the bot replying twice. The anchored {@link #BOT_MENTION_PATTERN}
     * used to serve here and could do neither: being anchored it missed a trailing
     * mention entirely, and produced exactly that double reply. The thread-reply
     * branch uses it only with a known bot id: there the per-message de-duplication
     * answers a mention once, so the fallback's silence is not needed.
     */
    static boolean mentionsThisBot(String text, String botUserId) {
        if (text == null || text.isBlank()) {
            return false;
        }
        if (botUserId == null || botUserId.isBlank()) {
            return ANY_MENTION_PATTERN.matcher(text).find();
        }
        // Slack writes a mention as `<@U123>` and, where the client had a label
        // to hand, as `<@U123|eddi>`. Matching only the first form let the
        // labelled variant through as "not addressed to us".
        return text.contains("<@" + botUserId + ">") || text.contains("<@" + botUserId + "|");
    }

    /**
     * MIME types of the files on a Slack message.
     *
     * Slack puts them on {@code files[].mimetype}; an entry shaped any other way is
     * skipped rather than guessed at.
     */
    static List<String> attachedMimeTypes(Map<String, Object> event) {
        if (!(event.get("files") instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        List<String> types = new ArrayList<>();
        for (Object file : list) {
            if (file instanceof Map<?, ?> map && map.get("mimetype") instanceof String mimeType
                    && !mimeType.isBlank()) {
                types.add(mimeType);
            }
        }
        return types;
    }

    private static String firstNonBlank(String first, String second) {
        return first != null && !first.isBlank() ? first : second;
    }

    /**
     * Tool spend accumulated on a conversation so far, or {@code 0.0} when nothing
     * has been tracked for it.
     *
     * Tool spend, not total spend: {@code ToolCostTracker} is the engine's only
     * cost tracker and it accumulates {@code @Tool} executions alone, so an
     * observer that only talks to an LLM reads 0.0 and is bounded by its daily
     * response count instead. Same quantity, and the same caveat, as the cost a
     * scheduled fire logs. Never throws — an observer must not fail because its
     * accounting did.
     */
    private OptionalDouble conversationCost(String conversationId) {
        if (conversationId == null) {
            return OptionalDouble.empty();
        }
        try {
            var metrics = toolCostTracker.getConversationCosts(conversationId);
            // No metrics yet is a real zero — a conversation that has called no
            // priced tool. Only a throw is "unknown".
            return OptionalDouble.of(metrics != null ? metrics.getTotalCost() : 0.0);
        } catch (RuntimeException e) {
            LOGGER.debugf(e, "[OBSERVE] Could not read tool cost for conversation %s", conversationId);
            return OptionalDouble.empty();
        }
    }

    /**
     * Handle a standard 1:1 agent conversation routed via ChannelTargetRouter.
     */
    private void handleAgentConversation(ResolvedTarget resolved, String channelId,
                                         SlackUser user, String threadTs, String originalText,
                                         String botToken)
            throws Exception {
        String agentId = resolved.target().getTargetId();
        String intent = threadIntent(channelId, agentId, threadTs);

        // Use strippedMessage (trigger keyword removed) or fall back to original text
        // (thread replies from resolveThreadTarget have strippedMessage=null)
        String message = resolved.strippedMessage() != null ? resolved.strippedMessage() : originalText;

        ThreadConversation thread = openThreadConversation(agentId, user, intent, resolved, true);
        sendInThread(resolved, agentId, user, intent, thread, channelId, threadTs, message, botToken);
    }

    /**
     * The stable key a thread's conversation is tracked under. An observed turn
     * uses the same key an addressed turn would, so an observer and a mention in
     * the same channel and thread share one conversation rather than talking past
     * each other.
     * <p>
     * Uses channelId + targetId (agentId/groupId) — NOT mutable display names like
     * integration name or target name, which would break IUserConversationStore
     * lookups on rename.
     */
    private static String threadIntent(String channelId, String agentId, String threadTs) {
        String threadKey = threadTs != null ? threadTs : "main";
        return "channel:slack:" + channelId + ":" + agentId + ":" + threadKey;
    }

    /**
     * {@link #sendAndDeliver}, recovering once from a conversation that turns out
     * to have ended between being opened and being sent to — an undeploy or the
     * idle sweep can end it at any moment. The thread gets a fresh conversation and
     * the message goes there; a second end in a row propagates.
     *
     * @return the conversation the message was delivered to
     */
    // Package-private for unit testing.
    String sendInThread(ResolvedTarget resolved, String agentId, SlackUser user, String intent,
                        ThreadConversation thread, String channelId, String threadTs, String message,
                        String botToken)
            throws Exception {
        return sendInThread(resolved, agentId, user, intent, thread, channelId, threadTs, message, botToken, LateWait.DEFER,
                fresh -> {
                }, true).conversationId();
    }

    /**
     * As above, with the handling of a turn that outlives the first wait.
     * <p>
     * A deferred turn whose conversation turns out to have ENDED by the time it ran
     * is recovered from in the late callback exactly as here: a fresh conversation
     * and the message sent again — waited for on that callback's thread within what
     * is left of the late-answer window, never deferred a second time.
     *
     * @return the conversation the message was delivered to, and whether Slack
     *         accepted its outcome ({@code true} for a deferred turn, which counts
     *         its own delivery)
     * @param onFreshConversation
     *            told the id of a fresh conversation as soon as it replaces an
     *            ended one, before the message is sent to it — so a caller that
     *            accounts for the turn still knows where it ran when the re-send
     *            fails
     * @param addressed
     *            {@code false} for an observer's turn, whose fresh conversation —
     *            should the thread's have ended — is mapped as a silent observer's
     */
    private Sent sendInThread(ResolvedTarget resolved, String agentId, SlackUser user, String intent,
                              ThreadConversation thread, String channelId, String threadTs, String message,
                              String botToken, LateWait wait, Consumer<String> onFreshConversation,
                              boolean addressed)
            throws Exception {
        announceReplacement(thread, channelId, threadTs, botToken);
        String endedId = thread.conversationId();
        EndedRecovery lateRecovery = remainingMillis -> {
            requireTimeLeft(remainingMillis);
            return resendInFreshConversation(resolved, agentId, user, intent, endedId, channelId, threadTs, message,
                    botToken, LateWait.within(remainingMillis), onFreshConversation, addressed).delivered();
        };
        try {
            boolean delivered = sendAndDeliver(resolved, endedId, agentId, channelId, threadTs, message, botToken, wait,
                    lateRecovery);
            return new Sent(endedId, delivered);
        } catch (IConversationService.ConversationEndedException e) {
            return resendInFreshConversation(resolved, agentId, user, intent, endedId, channelId, threadTs, message,
                    botToken, wait, onFreshConversation, addressed);
        }
    }

    /**
     * Give the thread a fresh conversation in place of an ended one and send the
     * message there. A second end in a row propagates.
     *
     * @return the fresh conversation, and whether Slack accepted its answer
     */
    private Sent resendInFreshConversation(ResolvedTarget resolved, String agentId, SlackUser user, String intent,
                                           String endedId, String channelId, String threadTs, String message,
                                           String botToken, LateWait wait, Consumer<String> onFreshConversation,
                                           boolean addressed)
            throws Exception {
        ThreadConversation fresh = replaceEndedThreadConversation(agentId, user, intent, endedId, endReasonOf(endedId),
                resolved, addressed);
        onFreshConversation.accept(fresh.conversationId());
        announceReplacement(fresh, channelId, threadTs, botToken);
        boolean delivered = sendAndDeliver(resolved, fresh.conversationId(), agentId, channelId, threadTs, message, botToken,
                wait, null);
        return new Sent(fresh.conversationId(), delivered);
    }

    private long requestTimeoutMillis() {
        return slackConfig.getRequestTimeoutSeconds() * 1000L;
    }

    /**
     * What a turn that outlives the first wait ({@code request-timeout-seconds})
     * gets.
     *
     * @param defer
     *            {@code true}: the thread is told the answer will follow and it is
     *            posted from a callback on the turn — an addressed message.
     *            {@code false}: the caller keeps waiting on its own virtual thread
     *            for at most {@code extraMillis} more and posts nothing in between
     *            — an observer, which nobody addressed, and the re-send of a late
     *            answer, which must not defer a second time
     */
    record LateWait(boolean defer, long extraMillis, long budgetMillis) {
        static final LateWait DEFER = new LateWait(true, 0, -1);

        static LateWait block(long extraMillis) {
            return new LateWait(false, Math.max(0, extraMillis), -1);
        }

        /**
         * Wait at most {@code remainingMillis} in all, the first wait included — the
         * re-send of a deferred turn, which has only what is left of the late-answer
         * window, however long the request timeout is.
         */
        static LateWait within(long remainingMillis) {
            return new LateWait(false, 0, Math.max(0, remainingMillis));
        }

        /** The first wait: the request timeout, or less when a budget is set. */
        long firstWaitMillis(long requestTimeoutMillis) {
            return budgetMillis < 0 ? requestTimeoutMillis : Math.min(requestTimeoutMillis, budgetMillis);
        }
    }

    /**
     * Re-sends a deferred turn's message in a fresh conversation when the one it
     * was queued on had ended, within {@code remainingMillis} of the late-answer
     * window.
     */
    @FunctionalInterface
    private interface EndedRecovery {
        /** @return whether Slack accepted the re-sent turn's answer */
        boolean resend(long remainingMillis) throws Exception;
    }

    /**
     * A re-send with no time left in the window is not made: no fresh conversation,
     * no turn whose answer could never be posted. Reported as the window running
     * out.
     */
    private static void requireTimeLeft(long remainingMillis) throws TurnTimeoutException {
        if (remainingMillis <= 0) {
            throw new TurnTimeoutException("the late-answer window has run out", null, null);
        }
    }

    /**
     * A message sent to a conversation, and whether Slack accepted what it
     * produced.
     */
    private record Sent(String conversationId, boolean delivered) {
    }

    /**
     * Tell the thread that its conversation starts over, if the one it replaced
     * ended because the agent was updated. Best-effort: a failed notice must not
     * cost the user the answer that follows it.
     */
    private void announceReplacement(ThreadConversation thread, String channelId, String threadTs, String botToken) {
        if (thread.replaced() && IConversationService.END_REASON_AGENT_VERSION_RETIRED.equals(thread.replacedEndReason())) {
            try {
                postMessage(channelId, threadTs, AGENT_UPDATED_NOTICE, botToken);
            } catch (RuntimeException e) {
                LOGGER.debugf("Could not post the agent-updated notice in channel %s: %s", sanitize(channelId), e.getMessage());
            }
        }
    }

    /**
     * Send a message to a conversation, then deliver the outcome to Slack —
     * handling the HITL pause cases:
     * <ul>
     * <li>If {@code say} throws {@link ConversationAwaitingApprovalException} (a
     * follow-up while already paused), post the "still awaiting" notice.</li>
     * <li>If the returned snapshot is {@code AWAITING_HUMAN} (this turn paused),
     * post any output-so-far plus a pause notice, and — when configured — an
     * approval notification with Approve/Reject buttons.</li>
     * <li>Otherwise post the response normally.</li>
     * </ul>
     *
     * @return whether Slack accepted the outcome; {@code true} for a turn handed to
     *         the late-answer path, which counts its own delivery
     */
    private boolean sendAndDeliver(ResolvedTarget resolved, String conversationId, String agentId,
                                   String channelId, String threadTs, String message, String botToken, LateWait wait,
                                   EndedRecovery lateRecovery)
            throws Exception {
        SimpleConversationMemorySnapshot snapshot;
        try {
            snapshot = sendAndWait(conversationId, message, wait);
        } catch (IConversationService.ConversationAwaitingApprovalException e) {
            // The conversation is already paused — input was NOT consumed. Never
            // surface the generic error message.
            boolean delivered = postMessage(channelId, threadTs, SlackHitlSupport.STILL_AWAITING_NOTICE, botToken);
            // H8: a CONVERSATION_START (init-turn) pause happens inside
            // getOrCreateConversation → startConversation, so no approval card was
            // ever posted for it. If we have not notified for this pause yet, post
            // the approval card now (idempotent via the persisted approval record).
            notifyApprovers(resolved, conversationId, agentId, loadHitlBookmark(conversationId));
            return delivered;
        } catch (TurnTimeoutException e) {
            // The wait gave up, the turn did not: the answer is posted when it ends —
            // the same outcome handling as in time, the approval card included. A
            // blocking caller has already waited its extra time in sendAndWait.
            if (wait.defer() && deferToLateAnswer(e.pending(), channelId, threadTs, botToken, (late, remainingMillis) -> {
                try {
                    return deliverOutcome(resolved, conversationId, agentId, channelId, threadTs, botToken, late);
                } catch (IConversationService.ConversationEndedException ended) {
                    if (lateRecovery == null) {
                        throw ended;
                    }
                    return lateRecovery.resend(remainingMillis);
                }
            })) {
                return true;
            }
            throw e;
        }
        return deliverOutcome(resolved, conversationId, agentId, channelId, threadTs, botToken, snapshot);
    }

    /**
     * Post what a turn produced — the answer, or the notice for a turn that was
     * dropped or paused — and, for a pause, the approval card. Shared by the normal
     * path and by a turn that completes after the wait gave up.
     *
     * @return whether Slack accepted the post that carries the outcome — every
     *         chunk of the answer, or the notice
     */
    private boolean deliverOutcome(ResolvedTarget resolved, String conversationId, String agentId, String channelId,
                                   String threadTs, String botToken, SimpleConversationMemorySnapshot snapshot)
            throws Exception {
        // A queued-say skip (pause/busy committed by a prior turn) surfaces here as
        // the STILL_AWAITING marker — the input was dropped, not this turn pausing.
        // Post the "still awaiting" notice and do NOT re-notify approvers (no second
        // approval card for the same pending pause).
        if (snapshot == SKIPPED_STILL_AWAITING) {
            return postMessage(channelId, threadTs, SlackHitlSupport.STILL_AWAITING_NOTICE, botToken);
        }
        // Ended while the turn was queued: the same situation as say() refusing an
        // ended conversation, so it is reported the same way and the caller gives
        // the thread a fresh conversation.
        if (snapshot == SKIPPED_ENDED) {
            throw new IConversationService.ConversationEndedException("Conversation has ended!");
        }
        // A skip for a non-active conversation (busy/interrupted) — the message was
        // dropped; tell the user rather than replaying a stale turn.
        if (snapshot == SKIPPED_NOT_ACTIVE) {
            return postMessage(channelId, threadTs, SlackHitlSupport.CONVERSATION_NOT_ACTIVE_NOTICE, botToken);
        }

        boolean paused = snapshot != null
                && snapshot.getConversationState() == ConversationState.AWAITING_HUMAN;

        // Post output-so-far (if any). extractSlackResponseText never returns null;
        // when paused with no output it returns a placeholder we suppress.
        String response = SlackHitlSupport.extractSlackResponseText(snapshot);
        if (paused) {
            // Load the HITL bookmark ONCE (with a brief retry until the pause is
            // persisted) and reuse it for both the in-thread notice and the approval
            // card — the say callback can fire before the bookmark is stored (H10),
            // so a naive re-read returns the previous turn's null pause fields.
            var bookmark = loadHitlBookmark(conversationId);
            boolean delivered = true;
            if (response != null && !SlackHitlSupport.producedNoText(response)) {
                delivered = postMessageChunked(channelId, threadTs, response, botToken);
            }
            delivered &= postMessage(channelId, threadTs, buildPauseNotice(bookmark), botToken);
            notifyApprovers(resolved, conversationId, agentId, bookmark);
            return delivered;
        }
        return postMessageChunked(channelId, threadTs, response, botToken);
    }

    /**
     * Load the HITL bookmark for a just-paused conversation, retrying briefly until
     * the stored snapshot reports {@code AWAITING_HUMAN}. The say callback
     * completes from the Conversation {@code finally} block BEFORE
     * ConversationService persists the bookmark, so an immediate re-read can return
     * the previous turn (pauseReason/timeout come back null, and the configurable
     * pause reason would be invisible on Slack). Best-effort: returns whatever the
     * last read produced — possibly {@code null} — so the notices degrade
     * gracefully.
     */
    private ConversationMemorySnapshot loadHitlBookmark(String conversationId) {
        ConversationMemorySnapshot last = null;
        for (int attempt = 0; attempt < HITL_BOOKMARK_READ_ATTEMPTS; attempt++) {
            try {
                last = conversationService.getConversationMemorySnapshot(conversationId);
                if (last != null && last.getConversationState() == ConversationState.AWAITING_HUMAN) {
                    return last;
                }
            } catch (Exception e) {
                LOGGER.debugf("Could not load HITL bookmark for %s (attempt %d): %s",
                        sanitize(conversationId), attempt + 1, e.getMessage());
            }
            if (attempt < HITL_BOOKMARK_READ_ATTEMPTS - 1) {
                try {
                    Thread.sleep(HITL_BOOKMARK_READ_DELAY_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return last;
    }

    /**
     * Build the in-thread pause notice, appending the pause reason from the HITL
     * bookmark when available.
     */
    static String buildPauseNotice(ConversationMemorySnapshot bookmark) {
        // Escaped like the approval card's reason: it is posted under EDDI's own
        // notice, so a <!channel> or <url|label> in it must stay literal text.
        return ChatHitlNotices.pauseNotice(bookmark, reason -> "\n> " + SlackMrkdwn.escape(reason));
    }

    /**
     * Post an interactive approval notification to the configured approval channel
     * for a paused conversation. No-op when no {@code hitlApprovalChannel} is
     * configured. Fail-closed: buttons are only rendered when
     * {@code hitlApproverUserIds} is configured (otherwise notification-only).
     * <p>
     * Data minimization: only the pause reason (which the agent designer controls)
     * is included — never the user's raw message.
     */
    // Package-private for unit testing (F12): the idempotency keying and
    // failed-delivery marker-clear are verified directly against this method.
    void notifyApprovers(ResolvedTarget resolved, String conversationId,
                         String agentId, ConversationMemorySnapshot bookmark) {
        var integration = resolved.integration();
        if (integration == null || integration.getPlatformConfig() == null) {
            return; // legacy connectors have no HITL config
        }
        Map<String, String> platformConfig = integration.getPlatformConfig();
        String approvalChannel = platformConfig.get(SlackHitlSupport.CFG_HITL_APPROVAL_CHANNEL);
        if (approvalChannel == null || approvalChannel.isBlank()) {
            return; // notification-only disabled
        }

        String approverIds = platformConfig.get(SlackHitlSupport.CFG_HITL_APPROVER_USER_IDS);
        boolean includeButtons = !SlackHitlSupport.parseApproverUserIds(approverIds).isEmpty();
        // The list is the integration author's word; it decides only for an agent they
        // may speak for.
        boolean entitled = !includeButtons || approverAuthority == null
                || approverAuthority.mayDecideForAgent(integration, agentId, bookmark != null ? bookmark.getAgentVersion() : null);

        // Idempotency (H8/F12) and decision binding: record the card BEFORE posting
        // it, keyed by PAUSE IDENTITY (the bookmark's hitlPausedAt), NOT by
        // conversationId alone — so a second distinct pause in the same conversation
        // (pause → resume → pause) is NOT suppressed, and a card can only ever
        // resolve the pause it was posted for. When the best-effort bookmark load
        // returns a non-AWAITING snapshot (hitlPausedAt null) the card is posted as a
        // notification without buttons and nothing is recorded: a card that does not
        // know its pause could otherwise approve a later one. The conversation's own
        // user writing in the thread again posts a card for the real pause. A
        // normal-turn pause and an
        // init-turn pause detected on the next say both route here — the first wins
        // the record; re-message-while-paused is a no-op. The record is removed
        // below if delivery fails. The record also carries a fresh card id that goes
        // into this card's buttons, so only THIS card can resolve this pause — an
        // older card for the same conversation cannot approve it.
        String integrationName = integration.getName();
        boolean bindable = SlackHitlSupport.isBindableIntegrationName(integrationName);
        RuntimeException[] recordFailure = new RuntimeException[1];
        ChatHitlNotices.CardPlan plan = ChatHitlNotices.planApprovalCard(approvalChannel, includeButtons, entitled, bindable, bookmark,
                (cardId, pauseEpoch) -> {
                    try {
                        return approvalRecords.tryRecord(integrationName, conversationId, pauseEpoch, cardId, approvalChannel);
                    } catch (RuntimeException e) {
                        recordFailure[0] = e;
                        throw e;
                    }
                });
        if (!plan.post()) {
            return;
        }
        switch (plan.noActionsReason()) {
            case UNBINDABLE_INTEGRATION -> {
                // Unbindable — a decision on it would be refused. A name containing '|'
                // (stored before the save-time rule) would split the button value.
                if (integrationName != null && !integrationName.isBlank()) {
                    LOGGER.warnf("Slack integration '%s' has a name containing '|', which approval buttons cannot carry "
                            + "— posting the approval card without buttons; rename the integration", sanitize(integrationName));
                }
            }
            case RECORD_FAILED -> LOGGER.errorf("Could not record the HITL approval card for %s — posting it without buttons: %s",
                    sanitize(conversationId), recordFailure[0] != null ? recordFailure[0].getMessage() : "unknown");
            default -> {
                if (bindable && ChatHitlNotices.UNKNOWN_PAUSE.equals(plan.pauseEpoch())) {
                    LOGGER.warnf("The pause of %s could not be read yet — posting its approval card without buttons",
                            sanitize(conversationId));
                }
            }
        }
        includeButtons = plan.withActions();
        String cardId = plan.cardId();
        String pauseEpoch = plan.pauseEpoch();
        boolean recorded = plan.recorded();
        String noButtonsNote = plan.note();
        String pauseReason = plan.pauseReason();
        String timeoutInfo = plan.timeoutInfo();

        // The button value carries the owning integration name and this card's id,
        // so the decision is bound to THIS integration and THIS card.
        String actionValue = SlackHitlSupport.buildActionValue(integrationName, conversationId, cardId,
                bookmark != null ? HitlPlanHash.presentable(bookmark.getHitlPlanHash()) : null);
        String pauseType = bookmark != null ? bookmark.getHitlPauseType() : null;
        var pendingToolCalls = bookmark != null ? bookmark.getHitlPendingToolCalls() : null;
        var blocks = SlackHitlSupport.buildApprovalBlocks(
                "⏸️ Conversation awaiting approval", "Conversation", conversationId,
                agentId, pauseReason, timeoutInfo, actionValue, includeButtons,
                pauseType, pendingToolCalls, SlackHitlEditModal.forCard(pauseType, pendingToolCalls, bookmark, platformConfig),
                noButtonsNote);
        // The agent's approvalContext (rendered at pause commit), between the facts and
        // the buttons.
        boolean contextShown = SlackApprovalContextBlocks.insertBeforeActions(blocks,
                bookmark != null ? bookmark.getHitlApprovalContext() : null, SlackApprovalContextBlocks.enabled(platformConfig));
        String fallback = "Conversation " + conversationId + " is awaiting human approval.";

        // H6: never send "Bearer null". Only the originating integration's own token
        // may post its approval card. There is deliberately no fallback to the token
        // of whatever integration serves the approval channel: that channel is an
        // editor-supplied setting, so the fallback let a token-less integration post
        // with another integration's bot identity into a channel it has no authority
        // over. Without a token, log an explicit non-delivery error.
        String botToken = resolved.botToken();
        if (botToken == null || botToken.isBlank()) {
            LOGGER.errorf("No bot token — HITL approval notification NOT delivered for %s",
                    sanitize(conversationId));
            if (recorded) {
                forgetApprovalRecord(integrationName, conversationId, pauseEpoch);
            }
            return;
        }
        String ts = SlackApprovalCardPoster.post(slackApi, slackConfig, "Bearer " + botToken, approvalChannel, blocks, fallback, contextShown,
                conversationId);
        if (ts == null) {
            // Refused with ok:false (the bot is not in the approval channel, say), or not
            // delivered after the retries: there is no card, so the record must not mark
            // this pause as announced.
            LOGGER.warnf("No HITL approval card was posted for %s. Once the reason is fixed, another message in the paused thread posts it",
                    sanitize(conversationId));
            if (recorded) {
                forgetApprovalRecord(integrationName, conversationId, pauseEpoch);
            }
            return;
        }
        if (recorded) {
            // Remembered so the card is updated when its pause ends somewhere else. A
            // storage failure must not turn a delivered card into a failed delivery.
            try {
                approvalRecords.markPosted(integrationName, conversationId, pauseEpoch, ts);
            } catch (RuntimeException e) {
                LOGGER.warnf("Could not store the Slack timestamp of the HITL approval card for %s: %s", sanitize(conversationId),
                        e.getMessage());
            }
        }
    }

    private void forgetApprovalRecord(String integrationName, String subject, String pauseEpoch) {
        try {
            approvalRecords.delete(integrationName, subject, pauseEpoch);
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not delete the record of an undelivered HITL card for %s: %s",
                    sanitize(subject), e.getMessage());
        }
    }

    /**
     * Format the HITL timeout policy + duration into a readable one-liner for the
     * approval notification.
     */
    static String formatTimeoutInfo(String policy, String approvalTimeout) {
        return ChatHitlNotices.timeoutInfo(policy, approvalTimeout);
    }

    // ─── Group Discussion ───

    /**
     * Cache of the discussion each Slack thread started (see
     * {@code threadDiscussions}).
     */
    static final String THREAD_DISCUSSIONS_CACHE = "slack-thread-discussions";

    /** Answer to a reply whose thread's discussion cannot take a follow-up now. */
    static final String DISCUSSION_NOT_CONTINUABLE_TEXT = "⏳ The discussion in this thread cannot take a follow-up right now, "
            + "so your message was not added to it. Reply again once it has answered, or mention me to start a new discussion.";

    /**
     * Answer to a reply whose thread's discussion could not be read or continued.
     */
    private static final String DISCUSSION_FAILED_TEXT = "⚠️ Sorry, I couldn't continue the group discussion. Please try again.";

    /**
     * The key of a thread's discussion. Prefixed: in cluster mode the cache shares
     * its bucket with the thread locks, whose keys start with the channel type.
     */
    static String threadDiscussionKey(String integrationName, String groupId, String channelId, String threadTs) {
        // Bound to the integration and group that started the discussion: after a
        // channel's integration is replaced, a reply signed by the new app finds no
        // entry and cannot continue the previous app's discussion.
        return "discussion:" + keyPart(integrationName) + ":" + keyPart(groupId) + ":" + channelId + ":" + threadTs;
    }

    private static String keyPart(String value) {
        return value == null ? "" : value.replace("%", "%25").replace(":", "%3A");
    }

    /**
     * Handle a group discussion trigger routed via ChannelTargetRouter.
     *
     * @param unmentionedReply
     *            a reply in an existing thread that does not mention the bot: it
     *            continues the discussion started in that thread, when one is known
     *            and the replying user started it. The caller has not locked the
     *            thread for it
     */
    private void handleGroupDiscussion(ResolvedTarget resolved, String channelId,
                                       String userId, String threadTs, String originalText,
                                       String botToken, boolean unmentionedReply) {
        String groupId = resolved.target().getTargetId();

        if (botToken == null || botToken.isEmpty()) {
            LOGGER.errorf("No bot token configured for Slack channel %s — cannot run group discussion.", sanitize(channelId));
            return;
        }

        String token = "Bearer " + botToken;

        // HITL approval config (optional) — flows into the listener so a group
        // pause can notify approvers with buttons.
        String hitlApprovalChannel = null;
        String hitlApproverUserIds = null;
        String integrationName = null;
        var integration = resolved.integration();
        if (integration != null && integration.getPlatformConfig() != null) {
            hitlApprovalChannel = integration.getPlatformConfig().get(SlackHitlSupport.CFG_HITL_APPROVAL_CHANNEL);
            hitlApproverUserIds = integration.getPlatformConfig().get(SlackHitlSupport.CFG_HITL_APPROVER_USER_IDS);
            integrationName = integration.getName();
        }

        // Create the listener that streams discussion into Slack. The integration
        // name is carried into the approval button value so a group HITL decision
        // binds to THIS integration at the interactivity endpoint (IDOR-safe).
        var listener = new SlackGroupDiscussionListener(slackApi, token, channelId, threadTs,
                hitlApprovalChannel, hitlApproverUserIds, integrationName, approvalRecords);
        listener.setShowApprovalContext(SlackApprovalContextBlocks.enabled(integration != null ? integration.getPlatformConfig() : null));
        listener.deliverApprovalCardsWith(slackConfig, executorService);
        if (approverAuthority != null) {
            listener.setApproversEntitled(() -> approverAuthority.mayDecideForGroup(integration, groupId));
        }

        String question = resolved.strippedMessage() != null ? resolved.strippedMessage() : originalText;
        String threadKey = threadTs != null ? threadDiscussionKey(integrationName, groupId, channelId, threadTs) : null;
        String existing = unmentionedReply && threadKey != null ? threadDiscussions.get(threadKey) : null;
        if (existing != null) {
            continueThreadDiscussion(existing, threadKey, resolved, channelId, threadTs, userId, question, botToken, listener);
            return;
        }
        if (unmentionedReply && threadTs != null) {
            channelTargetRouter.lockThreadTarget("slack", channelId, threadTs, resolved.target());
        }
        try {
            // The question is end-user message content — log its length, not its text.
            LOGGER.infof("Starting group discussion in channel %s, group %s (question_len=%d)",
                    sanitize(channelId), sanitize(groupId), question.length());

            GroupConversation started = groupConversationService.startAndDiscussAsync(groupId, question, userId, listener);
            if (threadKey != null && started != null && started.getId() != null) {
                threadDiscussions.put(threadKey, started.getId());
            }

            // Only register for follow-up routing in expanded mode (compact has no
            // channel-level messages)
            if (listener.isExpandedMode()) {
                executorService.submit(OrgPropagation.wrap((Runnable) () -> registerAgentThreadMappings(listener, resolved, channelId)));
            }

        } catch (Exception e) {
            LOGGER.errorf(e, "Failed to start group discussion: %s", e.getMessage());
            postMessage(channelId, threadTs,
                    "⚠️ Sorry, I couldn't start the group discussion. Please try again.",
                    botToken);
        }
    }

    /**
     * Continues the discussion a thread started with an unmentioned reply in it, on
     * the worker that admitted the event (the webhook has long been answered): a
     * continuation runs every phase again before it returns, and keeps the event's
     * admission and running permits until then, so it stays inside
     * {@code max-concurrent-events} instead of running beside it. A discussion that
     * cannot take a follow-up now (still running, paused for an approval, closed)
     * gets a notice in the thread, never a new discussion.
     * <p>
     * Only the user who started the discussion continues it: every further round
     * runs the member agents under the starter's identity, with their memory and at
     * their cost. A reply by anyone else is ignored without a post. With
     * {@code message.channels} every message of the thread arrives here, so a
     * notice would answer each comment two people make to one another. An ignored
     * reply renews neither the discussion's record nor the thread lock; the lock
     * alone must not live on, because the first comment after the record's end
     * would then start a new discussion.
     */
    private void continueThreadDiscussion(String groupConversationId, String threadKey, ResolvedTarget resolved, String channelId,
                                          String threadTs, String userId, String question, String botToken,
                                          SlackGroupDiscussionListener listener) {
        String owner;
        try {
            GroupConversation discussion = groupConversationService.readGroupConversation(groupConversationId);
            owner = discussion != null ? discussion.getUserId() : null;
        } catch (IResourceStore.ResourceNotFoundException e) {
            forgetDeletedDiscussion(groupConversationId, threadKey, channelId);
            String successor = successorOf(groupConversationId, threadKey, channelId);
            if (successor != null) {
                continueThreadDiscussion(successor, threadKey, resolved, channelId, threadTs, userId, question, botToken, listener);
            } else {
                postMessage(channelId, threadTs, DISCUSSION_NOT_CONTINUABLE_TEXT, botToken);
            }
            return;
        } catch (Exception e) {
            LOGGER.errorf(e, "Failed to read group discussion %s: %s", sanitize(groupConversationId), e.getMessage());
            postMessage(channelId, threadTs, DISCUSSION_FAILED_TEXT, botToken);
            return;
        }
        if (owner == null || !(owner.equals(userId) || startedUnderOlderId(owner, userId, resolved, channelId))) {
            // Not theirs, but the thread may have moved on to one that is: a mention
            // stores its discussion after the reply that follows it was routed.
            String successor = successorOf(groupConversationId, threadKey, channelId);
            if (successor != null) {
                continueThreadDiscussion(successor, threadKey, resolved, channelId, threadTs, userId, question, botToken, listener);
            } else {
                LOGGER.infof("Ignoring a reply in the thread of group discussion %s in channel %s: another user started it",
                        sanitize(groupConversationId), sanitize(channelId));
            }
            return;
        }
        // Written again on every continuation, as the thread lock is: an active thread
        // must not outlive the record of its discussion. Only while the mapping still
        // holds this discussion: a mention that started a newer one in the meantime
        // must not be overwritten by this older work.
        if (!threadDiscussions.replace(threadKey, groupConversationId, groupConversationId)) {
            // The mapping no longer holds this discussion: a mention stored a successor
            // (or the record ended) since the reply was routed. Continuing the
            // predecessor would start a round on a discussion the thread has left.
            String successor = successorOf(groupConversationId, threadKey, channelId);
            if (successor != null) {
                continueThreadDiscussion(successor, threadKey, resolved, channelId, threadTs, userId, question, botToken, listener);
            } else {
                LOGGER.infof("Group discussion %s of a thread in channel %s is no longer the thread's discussion",
                        sanitize(groupConversationId), sanitize(channelId));
                postMessage(channelId, threadTs, DISCUSSION_NOT_CONTINUABLE_TEXT, botToken);
            }
            return;
        }
        channelTargetRouter.lockThreadTarget("slack", channelId, threadTs, resolved.target());
        LOGGER.infof("Continuing group discussion %s in channel %s (question_len=%d)", sanitize(groupConversationId),
                sanitize(channelId), question.length());
        try {
            groupConversationService.continueDiscussion(groupConversationId, question, listener);
            if (listener.isExpandedMode()) {
                registerAgentThreadMappings(listener, resolved, channelId);
            }
        } catch (IGroupConversationService.GroupEmailGateLostException e) {
            // For good, unlike the refusals below: "reply again" would never help.
            LOGGER.warnf("Group discussion %s in channel %s refused: it lost its email approval gate", sanitize(groupConversationId),
                    sanitize(channelId));
            postMessage(channelId, threadTs, "⚠️ " + IGroupConversationService.GroupEmailGateLostException.MESSAGE, botToken);
        } catch (IGroupConversationService.GroupDiscussionException e) {
            LOGGER.infof("Group discussion %s in channel %s cannot be continued now: %s", sanitize(groupConversationId),
                    sanitize(channelId), sanitize(e.getMessage()));
            postMessage(channelId, threadTs, DISCUSSION_NOT_CONTINUABLE_TEXT, botToken);
        } catch (IResourceStore.ResourceNotFoundException e) {
            forgetDeletedDiscussion(groupConversationId, threadKey, channelId);
            postMessage(channelId, threadTs, DISCUSSION_NOT_CONTINUABLE_TEXT, botToken);
        } catch (Exception e) {
            LOGGER.errorf(e, "Failed to continue group discussion %s: %s", sanitize(groupConversationId), e.getMessage());
            postMessage(channelId, threadTs, DISCUSSION_FAILED_TEXT, botToken);
        }
    }

    /**
     * Whether {@code owner} is the replying user under an id stored before ids
     * carried their workspace. That id alone says nothing about a workspace, so it
     * counts only for what this is asked about: a discussion found under a thread
     * record that names the integration, the group, the channel and the thread, in
     * a channel that integration owns, for an event that integration's app signed.
     * A legacy connector has no name such a record could be bound to; there the
     * person mentions the agent again.
     */
    private boolean startedUnderOlderId(String owner, String userId, ResolvedTarget resolved, String channelId) {
        return resolved.integration() != null && resolved.integration().getName() != null
                && channelTargetRouter.isChannelOwned("slack", channelId)
                && olderUserIds(userId.substring(userId.lastIndexOf(':') + 1)).contains(owner);
    }

    /**
     * The thread no longer has this discussion to continue, and the next reply must
     * not try again. Only the discussion's own mapping goes: a newer discussion
     * stored since stays.
     */
    private void forgetDeletedDiscussion(String groupConversationId, String threadKey, String channelId) {
        threadDiscussions.remove(threadKey, groupConversationId);
        LOGGER.infof("Group discussion %s of a thread in channel %s no longer exists", sanitize(groupConversationId),
                sanitize(channelId));
    }

    /**
     * The discussion a mention stored for the thread since
     * {@code groupConversationId} was read from its mapping, or {@code null} when
     * there is none.
     */
    private String successorOf(String groupConversationId, String threadKey, String channelId) {
        String current = threadDiscussions.get(threadKey);
        if (current == null || current.equals(groupConversationId)) {
            return null;
        }
        LOGGER.infof("Group discussion %s was superseded in channel %s by %s; the reply goes to the current one",
                sanitize(groupConversationId), sanitize(channelId), sanitize(current));
        return current;
    }

    /**
     * Wait for the group discussion to complete, then register all agent message ts
     * mappings for follow-up routing.
     */
    private void registerAgentThreadMappings(SlackGroupDiscussionListener listener, ResolvedTarget route,
                                             String channelId) {
        // Wait for the group discussion to complete via the listener's latch
        int groupTimeout = slackConfig.getGroupCompletionTimeoutSeconds();
        boolean completed = listener.awaitCompletion(groupTimeout, TimeUnit.SECONDS);
        if (!completed) {
            // Name the limit: without it the operator cannot tell a hung discussion from
            // one that simply needed longer than
            // eddi.slack.group-completion-timeout-seconds.
            LOGGER.warnf("Group discussion did not complete within %ds (eddi.slack.group-completion-timeout-seconds) "
                    + "— follow-up routing may be incomplete", groupTimeout);
        }

        // Register all agent message ts → listener for follow-up detection
        for (String ts : listener.getAgentMessageTsMap().values()) {
            activeGroupListeners.put(ts, new GroupFollowUp(listener, route, channelId));
            LOGGER.debugf("Registered agent thread ts=%s for follow-up routing", ts);
        }
    }

    // ─── Agent Thread Follow-up ───

    /**
     * Check if the user's reply is in an agent's thread from a group discussion. If
     * so, route to that agent with group context.
     *
     * @return true if this was handled as a follow-up, false otherwise
     */
    private boolean tryHandleAgentFollowUp(String parentTs, String channelId,
                                           SlackUser user, String text, String threadTs,
                                           EventOrigin origin)
            throws Exception {
        GroupFollowUp followUp = activeGroupListeners.get(parentTs);
        if (followUp == null) {
            // Not a discussion this node registered — or one it no longer holds: the
            // listener is node-local and lives two hours. A user who already followed
            // up here has a mapping in the database; continue that conversation, which
            // carries the discussion's context from its first turn.
            return continueStoredFollowUp(parentTs, channelId, user, text, threadTs, origin);
        }
        // The key is a bare Slack timestamp the sender chooses, so the reply must
        // also be in the discussion's channel and come from the app whose route
        // started it — otherwise another app could run the discussion's agent, with
        // its context, in a channel of its own.
        if (!channelId.equals(followUp.channelId()) || !routeMatchesSigner(followUp.route(), origin)) {
            LOGGER.warnf("[SLACK] Follow-up for thread %s does not match the discussion's channel or app — ignoring",
                    sanitize(parentTs));
            return true;
        }
        SlackGroupDiscussionListener listener = followUp.listener();
        String botToken = followUp.route().botToken();

        String agentId = listener.getAgentIdForMessageTs(parentTs);
        if (agentId == null) {
            return false;
        }

        SlackGroupDiscussionListener.AgentContext ctx = listener.getAgentContext(agentId);
        if (ctx == null) {
            return false;
        }

        // Log routing identity but never the message body, at any level — it is
        // end-user content that may contain secrets. Length only.
        LOGGER.infof("Follow-up in agent %s thread from user %s (text_len=%d)",
                sanitize(ctx.displayName()), sanitize(user.slackUserId()), text.length());

        // Build context-enriched input
        String enrichedInput = buildFollowUpInput(ctx, text);

        // Route to the specific agent from the group discussion
        sendFollowUp(agentId, user, followUpIntent(channelId, parentTs), followUp.route(), channelId, threadTs,
                enrichedInput, botToken, LateWait.DEFER);
        return true;
    }

    /** The mapping key of a follow-up under a group discussion's agent message. */
    private static String followUpIntent(String channelId, String parentTs) {
        return "channel:followup:" + channelId + ":" + parentTs;
    }

    /**
     * A follow-up under a group discussion's agent message that this node holds no
     * listener for — another node registered the discussion, the two hours are up,
     * or the node restarted. The replying user's own follow-up mapping says which
     * agent they were talking to; that conversation is continued with the message
     * as it is (its first turn already carried the discussion's context), with the
     * credentials of the integration that owns the channel. Without a mapping, or
     * in a channel no integration owns, it is not handled here.
     *
     * @return whether the reply was handled (or refused) as a follow-up
     */
    private boolean continueStoredFollowUp(String parentTs, String channelId, SlackUser user, String text,
                                           String threadTs, EventOrigin origin)
            throws Exception {
        String intent = followUpIntent(channelId, parentTs);
        // A failed read propagates to handleEvent's error notice. "Not handled" would
        // send the reply on to ordinary routing, which locks the thread to the
        // channel's default target — one transient store error would then move this
        // thread, and every later reply in it, to another agent for 24 hours.
        UserConversation stored = userConversationStore.readUserConversation(intent, user.eddiUserId());
        var integration = channelTargetRouter.integrationFor("slack", channelId);
        if (integration == null) {
            return false;
        }
        ResolvedTarget route = new ResolvedTarget(null, null, integration, null, null);
        if (stored == null) {
            stored = olderFollowUpMapping(intent, user.slackUserId(), route);
        }
        if (stored == null || stored.getAgentId() == null) {
            return false;
        }
        if (!routeMatchesSigner(route, origin)) {
            LOGGER.warnf("[SLACK] Follow-up for thread %s does not come from the app that owns the channel — ignoring",
                    sanitize(parentTs));
            return true;
        }
        LOGGER.infof("Follow-up in thread %s continues the stored conversation of user %s (text_len=%d)",
                sanitize(parentTs), sanitize(user.slackUserId()), text.length());
        sendFollowUp(stored.getAgentId(), user, intent, route, channelId, threadTs, text, route.botToken(), LateWait.DEFER);
        return true;
    }

    /**
     * The follow-up mapping this Slack user has under an id stored before ids
     * carried their workspace, or {@code null}. Such a mapping counts only when it
     * records the app that started it and that is the app {@code route} belongs to:
     * one without that record cannot be told apart from another app's, and the
     * person mentions the agent again. {@link #openThreadConversation} moves an
     * accepted one to the current id.
     */
    private UserConversation olderFollowUpMapping(String intent, String slackUserId, ResolvedTarget route)
            throws IResourceStore.ResourceStoreException {
        for (String olderUserId : olderUserIds(slackUserId)) {
            UserConversation older = userConversationStore.readUserConversation(intent, olderUserId);
            if (hasConversation(older) && older.getChannelSigner() != null && mayAdoptOlderMapping(older, intent, route)) {
                return older;
            }
        }
        return null;
    }

    /**
     * Open (or reuse) the follow-up conversation and send to it, recovering once
     * from a conversation that has ended — in time or, for a deferred turn, in the
     * late callback, without deferring a second time.
     */
    private void sendFollowUp(String agentId, SlackUser user, String intent, ResolvedTarget route, String channelId,
                              String threadTs, String input, String botToken, LateWait wait)
            throws Exception {
        ThreadConversation thread = openThreadConversation(agentId, user, intent, route, true);
        announceReplacement(thread, channelId, threadTs, botToken);
        String endedId = thread.conversationId();
        EndedRecovery lateRecovery = remainingMillis -> {
            requireTimeLeft(remainingMillis);
            return resendFollowUpInFreshConversation(agentId, user, intent, route, endedId, channelId, threadTs, input,
                    botToken, LateWait.within(remainingMillis));
        };
        try {
            deliverFollowUp(endedId, channelId, threadTs, input, botToken, wait, lateRecovery);
        } catch (IConversationService.ConversationEndedException e) {
            // Ended between opening and sending — once, like sendInThread.
            resendFollowUpInFreshConversation(agentId, user, intent, route, endedId, channelId, threadTs, input, botToken,
                    wait);
        }
    }

    private boolean resendFollowUpInFreshConversation(String agentId, SlackUser user, String intent, ResolvedTarget route,
                                                      String endedId, String channelId, String threadTs, String input,
                                                      String botToken, LateWait wait)
            throws Exception {
        ThreadConversation fresh = replaceEndedThreadConversation(agentId, user, intent, endedId, endReasonOf(endedId), route,
                true);
        announceReplacement(fresh, channelId, threadTs, botToken);
        return deliverFollowUp(fresh.conversationId(), channelId, threadTs, input, botToken, wait, null);
    }

    /**
     * Send a follow-up and post its outcome, as the app that started the
     * discussion. Follow-ups carry no approver configuration, so no approver
     * notification is sent — but the pause notice and "still awaiting" handling
     * still apply so the user is never left with a generic error.
     *
     * @return whether Slack accepted the outcome ({@code true} for a turn handed to
     *         the late-answer path)
     * @throws IConversationService.ConversationEndedException
     *             if the conversation has ended, so the caller can replace it
     */
    private boolean deliverFollowUp(String conversationId, String channelId, String threadTs, String enrichedInput,
                                    String botToken, LateWait wait, EndedRecovery lateRecovery)
            throws Exception {
        SimpleConversationMemorySnapshot snapshot;
        try {
            snapshot = sendAndWait(conversationId, enrichedInput, wait);
        } catch (IConversationService.ConversationAwaitingApprovalException e) {
            return postMessage(channelId, threadTs, SlackHitlSupport.STILL_AWAITING_NOTICE, botToken);
        } catch (TurnTimeoutException e) {
            // The wait gave up, the turn did not: the answer is posted when it ends.
            if (wait.defer() && deferToLateAnswer(e.pending(), channelId, threadTs, botToken, (late, remainingMillis) -> {
                try {
                    return deliverFollowUpOutcome(conversationId, channelId, threadTs, botToken, late);
                } catch (IConversationService.ConversationEndedException ended) {
                    if (lateRecovery == null) {
                        throw ended;
                    }
                    return lateRecovery.resend(remainingMillis);
                }
            })) {
                return true;
            }
            throw e;
        }
        return deliverFollowUpOutcome(conversationId, channelId, threadTs, botToken, snapshot);
    }

    /** @return whether Slack accepted the post that carries the outcome */
    private boolean deliverFollowUpOutcome(String conversationId, String channelId, String threadTs, String botToken,
                                           SimpleConversationMemorySnapshot snapshot)
            throws Exception {
        if (snapshot == SKIPPED_STILL_AWAITING) {
            return postMessage(channelId, threadTs, SlackHitlSupport.STILL_AWAITING_NOTICE, botToken);
        }
        if (snapshot == SKIPPED_ENDED) {
            throw new IConversationService.ConversationEndedException("Conversation has ended!");
        }
        if (snapshot == SKIPPED_NOT_ACTIVE) {
            return postMessage(channelId, threadTs, SlackHitlSupport.CONVERSATION_NOT_ACTIVE_NOTICE, botToken);
        }
        boolean paused = snapshot != null
                && snapshot.getConversationState() == ConversationState.AWAITING_HUMAN;
        String response = SlackHitlSupport.extractSlackResponseText(snapshot);
        if (paused) {
            boolean delivered = true;
            if (response != null && !SlackHitlSupport.producedNoText(response)) {
                delivered = postMessageChunked(channelId, threadTs, response, botToken);
            }
            delivered &= postMessage(channelId, threadTs, buildPauseNotice(loadHitlBookmark(conversationId)), botToken);
            return delivered;
        }
        return postMessageChunked(channelId, threadTs, response, botToken);
    }

    /**
     * Build a context-enriched input for an agent follow-up. Prepends the group
     * discussion context so the agent understands what was discussed.
     */
    private String buildFollowUpInput(SlackGroupDiscussionListener.AgentContext ctx, String userMessage) {
        var sb = new StringBuilder();
        sb.append("[Context: You previously participated in a group discussion]\n");
        sb.append("Discussion question: \"").append(ctx.groupQuestion()).append("\"\n");
        sb.append("Your contribution: \"").append(truncate(ctx.contribution(), 500)).append("\"\n");
        if (ctx.feedbackReceived() != null && !ctx.feedbackReceived().isEmpty()) {
            sb.append("Peer feedback you received:\n").append(truncate(ctx.feedbackReceived(), 500)).append("\n");
        }
        sb.append("---\n");
        sb.append("User follow-up question: ").append(userMessage);
        return sb.toString();
    }

    private static String truncate(String text, int maxLen) {
        if (text == null)
            return "";
        return text.length() > maxLen ? text.substring(0, maxLen) + "..." : text;
    }

    /**
     * A Slack user: the raw id Slack sends, and the namespaced id EDDI stores (see
     * {@link SlackUserIdentity}). The raw id is kept only for display, approver
     * checks and the one-time compatibility lookups below.
     */
    record SlackUser(String slackUserId, String eddiUserId) {
    }

    /**
     * Whether an event arrived without the workspace its users are named in. The
     * webhook refuses such an event; this is the backstop for any other way in,
     * since no user id is built without a workspace.
     */
    private static boolean hasNoWorkspace(EventOrigin origin) {
        if (origin != null && origin.teamId() != null && !origin.teamId().isBlank()) {
            return false;
        }
        LOGGER.warnf("A Slack event without a confirmed workspace was ignored: no user id is built without one");
        return true;
    }

    private static SlackUser slackUser(EventOrigin origin, String slackUserId) {
        // The workspace comes ONLY from the webhook-pinned origin.teamId(): the
        // signing/owning integration's declared teamId, or the workspace Slack names
        // for its bot token when it declares none. The event's own `team` field is
        // the sender's claim and is deliberately NOT used here. Without a workspace
        // there is no id: the webhook refuses such an event before it gets here.
        return new SlackUser(slackUserId, SlackUserIdentity.eddiUserId(origin.teamId(), slackUserId));
    }

    /**
     * Map a Slack thread to an EDDI conversation. Uses
     * {@link IUserConversationStore} with intent key composed from integration +
     * target + thread, owned by the NAMESPACED user id.
     * <p>
     * Compatibility (see {@link SlackUserIdentity}): a mapping stored under the raw
     * Slack id by an earlier release is honoured and re-keyed to the namespaced id,
     * so an ongoing thread keeps its conversation. Nothing else is migrated: a
     * brand-new conversation does not inherit long-term memories stored under the
     * raw id.
     */
    // Package-private for unit testing (the identity-namespacing compatibility
    // paths).
    String getOrCreateConversation(String agentId, SlackUser user, String intent)
            throws Exception {
        return openThreadConversation(agentId, user, intent).conversationId();
    }

    /**
     * A thread's conversation, and whether this call replaced an ended one — in
     * which case {@code replacedEndReason} is that conversation's end reason, if it
     * had one.
     */
    record ThreadConversation(String conversationId, boolean replaced, String replacedEndReason) {
        static ThreadConversation existing(String conversationId) {
            return new ThreadConversation(conversationId, false, null);
        }
    }

    /**
     * The conversation a thread's next message goes to.
     * <p>
     * A mapped conversation that has ENDED — or no longer exists at all — cannot
     * take another turn, and used to strand the thread for good: every further
     * message was refused. The idle sweep ends conversations, and so does an
     * undeploy with {@code endAllActiveConversations}. Such a mapping is replaced
     * by a fresh conversation. The user's long-term memories are keyed on the user,
     * not the conversation, so what the agent knows about them carries over; only
     * the conversation's own state starts over, which is what ended means.
     */
    // Package-private for unit testing.
    ThreadConversation openThreadConversation(String agentId, SlackUser user, String intent)
            throws Exception {
        return openThreadConversation(agentId, user, intent, null, true);
    }

    /**
     * As above, recording on a mapping it creates which app {@code route} belongs
     * to ({@link ChannelTargetRouter#signerKeyOf}), so an answer posted later
     * without an event — a resumed approval in a DM — uses exactly that app's
     * token.
     *
     * @param addressed
     *            {@code false} for an observer's turn — nobody addressed the bot. A
     *            mapping it creates is marked as a silent observer's
     *            ({@link UserConversation#getSilentObserver()}); an addressed turn
     *            that finds such a mark clears it, since the bot now takes part in
     *            the thread.
     */
    private ThreadConversation openThreadConversation(String agentId, SlackUser user, String intent, ResolvedTarget route,
                                                      boolean addressed)
            throws Exception {
        String eddiUserId = user.eddiUserId();
        // Try existing — readUserConversation returns null when not found,
        // throws ResourceStoreException only on real DB errors (which should propagate)
        UserConversation existing = userConversationStore.readUserConversation(intent, eddiUserId);
        if (existing != null) {
            if (addressed && isSilentObserver(existing)) {
                confirmParticipation(intent, eddiUserId);
            }
            EndedConversation ended = endedConversation(existing.getConversationId());
            if (ended == null) {
                return ThreadConversation.existing(existing.getConversationId());
            }
            return replaceEndedThreadConversation(agentId, user, intent, existing.getConversationId(), ended.endReason(),
                    route, addressed);
        }

        // Adopt the mapping this thread was stored under before ids carried their
        // workspace: the raw Slack id, or the team-less slack:<user> an integration
        // without a declared workspace produced. The conversation keeps the owner it
        // was started with, so its long-term memories load without any move. Memories
        // are deliberately never moved here: an event must not relocate anyone's
        // data. Adoption is scoped to a conversation MAPPING under
        // this exact intent, and only where the intent cannot be chosen by the sender
        // (mayAdoptOlderMapping).
        for (String olderUserId : olderUserIds(user.slackUserId())) {
            UserConversation older = userConversationStore.readUserConversation(intent, olderUserId);
            if (older != null && older.getConversationId() != null && mayAdoptOlderMapping(older, intent, route)) {
                EndedConversation ended = endedConversation(older.getConversationId());
                String conversationId = rekeyLegacyMapping(older, eddiUserId);
                if (addressed && isSilentObserver(older)) {
                    // The mark moved with the mapping; the bot takes part from here on.
                    confirmParticipation(intent, eddiUserId);
                }
                if (ended != null) {
                    // As under the current id: a conversation that ended or is gone takes no
                    // further turn, so the message gets a fresh one.
                    return replaceEndedThreadConversation(agentId, user, intent, conversationId, ended.endReason(), route, addressed);
                }
                return ThreadConversation.existing(conversationId);
            }
        }

        return ThreadConversation.existing(createThreadConversation(agentId, eddiUserId, intent, route, !addressed)
                .conversationId());
    }

    /**
     * Give a thread a fresh conversation in place of {@code endedConversationId}.
     * <p>
     * The mapping is removed only while it still names the ended conversation. Two
     * messages that find the same ended conversation both get here; the second
     * one's delete then matches nothing — the first has already replaced the
     * mapping — and its create collides with the first one's, so both end up on one
     * conversation instead of each starting its own. Only the caller whose
     * conversation won reports {@code replaced}, so the thread is told about it
     * once.
     */
    // Package-private for unit testing.
    ThreadConversation replaceEndedThreadConversation(String agentId, SlackUser user, String intent,
                                                      String endedConversationId, String endReason)
            throws Exception {
        return replaceEndedThreadConversation(agentId, user, intent, endedConversationId, endReason, null, true);
    }

    private ThreadConversation replaceEndedThreadConversation(String agentId, SlackUser user, String intent,
                                                              String endedConversationId, String endReason,
                                                              ResolvedTarget route, boolean addressed)
            throws Exception {
        String eddiUserId = user.eddiUserId();
        // An observer replacing a mapping the bot had already taken part through
        // keeps that: the thread's participation is not the ended conversation's.
        // Read only on this rare path, and only for an observer.
        boolean silent = !addressed && !confirmedMapping(intent, eddiUserId);
        userConversationStore.deleteUserConversationIfMatches(intent, eddiUserId, endedConversationId);
        CreatedConversation created = createThreadConversation(agentId, eddiUserId, intent, route, silent);
        if (created.won()) {
            LOGGER.infof("Replaced ended conversation %s in %s with %s (end reason: %s)",
                    sanitize(endedConversationId), sanitize(intent), sanitize(created.conversationId()),
                    endReason != null ? sanitize(endReason) : "none");
        }
        return new ThreadConversation(created.conversationId(), created.won(), created.won() ? endReason : null);
    }

    /**
     * A conversation this thread may use, and whether it is the one this call
     * started ({@code won}) rather than one a concurrent message stored first.
     */
    private record CreatedConversation(String conversationId, boolean won) {
    }

    /**
     * @param silentObserver
     *            mark the mapping as a silent observer's — created by a turn nobody
     *            addressed — and, when it loses the create race, leave the winner
     *            as it is; otherwise clear such a mark on the winner
     */
    private CreatedConversation createThreadConversation(String agentId, String eddiUserId, String intent,
                                                         ResolvedTarget route, boolean silentObserver)
            throws Exception {
        var result = conversationService.startConversation(
                Deployment.Environment.production, agentId, eddiUserId,
                Map.of("channelIntent", new Context(Context.ContextType.string, intent)));

        // Store mapping — with the app whose credentials started it, when known
        var mapping = new UserConversation(intent, eddiUserId,
                Deployment.Environment.production, agentId, result.conversationId());
        mapping.setChannelSigner(route != null ? channelTargetRouter.signerKeyOf(route) : null);
        mapping.setSilentObserver(silentObserver ? Boolean.TRUE : null);
        try {
            userConversationStore.createUserConversation(mapping);
            forgetNonParticipation(intent, eddiUserId);
        } catch (IResourceStore.ResourceAlreadyExistsException e) {
            // Someone else created the mapping between the read above and this
            // write. Returning our own id would leave the two callers talking to
            // two different conversations about the same thread — previously
            // rare, and reachable now that an observer runs asynchronously
            // alongside the mention and thread-reply paths. The stored mapping
            // is the winner; ours is an orphan.
            UserConversation winner = userConversationStore.readUserConversation(intent, eddiUserId);
            if (winner != null && winner.getConversationId() != null) {
                LOGGER.debugf("Lost the create race for %s/%s — using the stored conversation",
                        sanitize(intent), sanitize(eddiUserId));
                if (!silentObserver && isSilentObserver(winner)) {
                    // An observer created it while this addressed turn was on its way.
                    confirmParticipation(intent, eddiUserId);
                }
                endOrphanedConversation(result.conversationId());
                return new CreatedConversation(winner.getConversationId(), false);
            }
            // The mapping existed a moment ago and cannot be read now. Ours is
            // the only conversation we can name, so use it rather than fail.
            LOGGER.warnf("Create conflict for %s/%s but no stored mapping could be read",
                    sanitize(intent), sanitize(eddiUserId));
        }

        return new CreatedConversation(result.conversationId(), true);
    }

    /** A mapped conversation that can take no further turn, and why it ended. */
    private record EndedConversation(String endReason) {
    }

    /**
     * {@code null} while the conversation can still take a turn; otherwise why it
     * cannot. A conversation that has vanished (retention, erasure) counts as
     * ended. A state that cannot be read does NOT: a store hiccup must never cost a
     * thread its conversation, so it is left to the turn to succeed or fail as
     * before.
     */
    private EndedConversation endedConversation(String conversationId) {
        ConversationState state;
        try {
            state = conversationService.getConversationState(conversationId);
        } catch (IConversationService.ConversationNotFoundException e) {
            return new EndedConversation(null);
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not read the state of conversation %s — keeping it: %s", sanitize(conversationId),
                    e.getMessage());
            return null;
        }
        return state == ConversationState.ENDED ? new EndedConversation(endReasonOf(conversationId)) : null;
    }

    /**
     * The recorded end reason, or {@code null} when there is none or it cannot be
     * read.
     */
    private String endReasonOf(String conversationId) {
        try {
            ConversationMemorySnapshot snapshot = conversationService.getConversationMemorySnapshot(conversationId);
            return snapshot != null ? snapshot.getEndReason() : null;
        } catch (Exception e) {
            LOGGER.debugf("Could not read the end reason of conversation %s: %s", sanitize(conversationId), e.getMessage());
            return null;
        }
    }

    /**
     * Whether a mapping stored under an older form of the user's id — the raw id,
     * or the id without a workspace — shows that the bot takes part in the thread.
     * Only a mapping {@link #mayAdoptOlderMapping} would hand to the turn counts:
     * another app's would let a reply through that then starts a conversation in a
     * thread this app never joined.
     *
     * @param route
     *            the route the reply takes once its thread is locked
     */
    private boolean olderMappingParticipates(String intent, String slackUserId, ResolvedTarget route) throws IResourceStore.ResourceStoreException {
        for (String olderUserId : olderUserIds(slackUserId)) {
            UserConversation older = userConversationStore.readUserConversation(intent, olderUserId);
            if (countsAsLegacyParticipation(older) && mayAdoptOlderMapping(older, intent, route)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The ids a thread mapping of this Slack user may have been stored under
     * before.
     */
    private static List<String> olderUserIds(String slackUserId) {
        List<String> older = new ArrayList<>(2);
        if (SlackUserIdentity.isLegacySlackUserId(slackUserId)) {
            older.add(slackUserId);
        }
        if (SlackUserIdentity.isValidSlackUserId(slackUserId)) {
            older.add(SlackUserIdentity.teamlessUserId(slackUserId));
        }
        return older;
    }

    /**
     * Whether a thread mapping stored under an older form of the user's id may be
     * taken over by the id the event has now.
     * <p>
     * Only in a channel an integration (or legacy connector) owns: the intent names
     * the channel, the agent and the thread, and in a direct message all three are
     * the sender's to choose, so whoever can sign events for their own app could
     * name another person's old thread. And only a mapping the same app started —
     * or one stored before the app was recorded, in a channel that has an owner.
     */
    private boolean mayAdoptOlderMapping(UserConversation older, String intent, ResolvedTarget route) {
        String[] parts = intent == null ? new String[0] : intent.split(":");
        if (parts.length < 3 || !channelTargetRouter.isChannelOwned("slack", parts[2])) {
            return false;
        }
        String startedBy = older.getChannelSigner();
        return startedBy == null || (route != null && startedBy.equals(channelTargetRouter.signerKeyOf(route)));
    }

    /**
     * Move a thread mapping stored under the raw Slack id to the namespaced id and
     * return its conversation. The conversation itself is not touched — it keeps
     * the owner it was started with, and with it the memories it has always loaded.
     * Best-effort: if re-keying fails the legacy mapping stays, and the next
     * message simply finds it again.
     */
    private String rekeyLegacyMapping(UserConversation legacy, String eddiUserId) {
        String intent = legacy.getIntent();
        try {
            var rekeyed = new UserConversation(intent, eddiUserId, legacy.getEnvironment(), legacy.getAgentId(),
                    legacy.getConversationId());
            rekeyed.setChannelSigner(legacy.getChannelSigner());
            rekeyed.setSilentObserver(legacy.getSilentObserver());
            userConversationStore.createUserConversation(rekeyed);
        } catch (IResourceStore.ResourceAlreadyExistsException e) {
            // A concurrent message re-keyed it first; fall through and drop the
            // legacy mapping all the same.
            LOGGER.debugf("Namespaced mapping for %s already exists", sanitize(intent));
        } catch (Exception e) {
            LOGGER.warnf("Could not re-key the legacy Slack mapping for %s: %s", sanitize(intent), e.getMessage());
            return legacy.getConversationId();
        }
        try {
            userConversationStore.deleteUserConversation(intent, legacy.getUserId());
        } catch (Exception e) {
            LOGGER.debugf("Could not delete the legacy Slack mapping for %s: %s", sanitize(intent), e.getMessage());
        }
        LOGGER.infof("Re-keyed legacy Slack conversation mapping %s to the namespaced user id", sanitize(intent));
        return legacy.getConversationId();
    }

    /**
     * Close the conversation this caller created before discovering it had lost the
     * mapping race.
     * <p>
     * Nothing points at it: the stored mapping names the winner, so this one would
     * sit in Mongo as a live conversation nobody can reach, counted by every query
     * that looks for open conversations. Ending it is best-effort — the caller
     * already has a usable conversation, so a failure here must not turn a
     * recovered race into a failed turn.
     */
    private void endOrphanedConversation(String conversationId) {
        if (conversationId == null) {
            return;
        }
        try {
            conversationService.endConversation(conversationId, "system:lost-create-race");
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not end the orphaned conversation %s", sanitize(conversationId));
        }
    }

    /**
     * Send a message to EDDI and wait synchronously for the response snapshot.
     * <p>
     * Throws {@link IConversationService.ConversationAwaitingApprovalException}
     * (synchronously, from {@code say}) when the conversation is already paused —
     * the caller must translate that into a "still awaiting" notice rather than a
     * generic error. When THIS turn pauses, {@code say} completes normally
     * ({@code onComplete}) and the returned snapshot carries state
     * {@code AWAITING_HUMAN}.
     * <p>
     * A queued-say skip ({@code onSkipped}) means the input was DROPPED without
     * being processed — the conversation was paused/busy/ended by the time the
     * queued turn ran. It is NOT a fresh pause and NOT a fresh response: it is
     * mapped to a sentinel ({@link #SKIPPED_STILL_AWAITING} when the drop was a
     * pause, else {@link #SKIPPED_NOT_ACTIVE}) so callers post the right notice
     * instead of a duplicate approval card (H4) or a stale replay (H7).
     */
    private SimpleConversationMemorySnapshot sendAndWait(String conversationId, String message, LateWait wait)
            throws Exception {
        var inputData = new InputData();
        inputData.setInput(message);
        inputData.setContext(Map.of("slack", new Context(Context.ContextType.string, "true")));

        var responseFuture = new CompletableFuture<SimpleConversationMemorySnapshot>();

        conversationService.say(conversationId, false, true, Collections.emptyList(), inputData, false,
                new IConversationService.ConversationResponseHandler() {
                    @Override
                    public void onComplete(SimpleConversationMemorySnapshot snapshot) {
                        if (snapshot != null) {
                            responseFuture.complete(snapshot);
                        } else {
                            responseFuture.completeExceptionally(new RuntimeException("Agent returned null response"));
                        }
                    }

                    @Override
                    public void onSkipped(SimpleConversationMemorySnapshot snapshot) {
                        // Dropped turn — do NOT deliver the (stale) snapshot as a
                        // fresh outcome. AWAITING_HUMAN → still-awaiting; ENDED →
                        // ended (the caller replaces the conversation); anything
                        // else (IN_PROGRESS/EXECUTION_INTERRUPTED) → not-active.
                        ConversationState state = snapshot != null ? snapshot.getConversationState() : null;
                        responseFuture.complete(state == ConversationState.AWAITING_HUMAN
                                ? SKIPPED_STILL_AWAITING
                                : state == ConversationState.ENDED ? SKIPPED_ENDED : SKIPPED_NOT_ACTIVE);
                    }
                });

        try {
            return responseFuture.get(wait.firstWaitMillis(requestTimeoutMillis()), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            long extraMillis = wait.budgetMillis() < 0
                    ? wait.extraMillis()
                    : Math.max(0, wait.budgetMillis() - requestTimeoutMillis());
            if (!wait.defer() && extraMillis > 0) {
                // A blocking caller keeps waiting here, on its own virtual thread, and
                // posts nothing meanwhile.
                try {
                    return responseFuture.get(extraMillis, TimeUnit.MILLISECONDS);
                } catch (TimeoutException stillRunning) {
                    throw new TurnTimeoutException(stillRunning.getMessage(), conversationId, responseFuture);
                }
            }
            // The turn is still running. The caller may keep waiting for it (see
            // deferToLateAnswer), so the future travels with the exception.
            throw new TurnTimeoutException(e.getMessage(), conversationId, responseFuture);
        }
    }

    /**
     * The wait for a turn gave up, but the turn did not: {@link #pending()} is its
     * outcome, still to come, and {@link #conversationId()} the conversation the
     * turn runs in — after a re-send not the one the caller opened. Still a
     * {@link TimeoutException}, so a caller that does not defer sees what it always
     * saw.
     */
    static final class TurnTimeoutException extends TimeoutException {
        private static final long serialVersionUID = 1L;

        private final String conversationId;
        private final transient CompletableFuture<SimpleConversationMemorySnapshot> pending;

        TurnTimeoutException(String message, String conversationId,
                CompletableFuture<SimpleConversationMemorySnapshot> pending) {
            super(message);
            this.conversationId = conversationId;
            this.pending = pending;
        }

        /** {@code null} when no turn was sent at all (the window had run out). */
        CompletableFuture<SimpleConversationMemorySnapshot> pending() {
            return pending;
        }

        /** The conversation the turn was sent to, or {@code null} when none was. */
        String conversationId() {
            return conversationId;
        }
    }

    /**
     * What to do with the outcome of a turn that completes after the wait gave up.
     * {@code remainingMillis} is what is left of the late-answer window, for a
     * re-send that has to stay inside it.
     */
    @FunctionalInterface
    private interface LateDelivery {
        /** @return whether Slack accepted the outcome */
        boolean deliver(SimpleConversationMemorySnapshot snapshot, long remainingMillis) throws Exception;
    }

    /**
     * Keep waiting, without waiting, for a turn the first wait gave up on: tell the
     * thread its answer will follow, and post the answer — or a failure notice —
     * when the turn completes, exactly once.
     * <p>
     * Costs a callback on a copy of the turn's future and one entry in the JDK's
     * shared {@code CompletableFuture} delay scheduler for the window: no thread
     * and no timer of EDDI's own per pending answer. The turn's own future is left
     * untouched. The wait is bounded by
     * {@code eddi.slack.late-answer-window-seconds} (a turn still running then gets
     * a notice asking the user to try again) and the number of pending answers by
     * {@link #MAX_PENDING_LATE_ANSWERS}; a slot is released once the late outcome
     * has been handled — or at once, if the node is shutting down and the callback
     * can no longer run. A pending answer does not survive a restart: the turn dies
     * with the node.
     *
     * @return {@code true} when the late answer is taken on and the thread has been
     *         told; {@code false} when it is off or full, so the caller reports the
     *         timeout as before
     */
    private boolean deferToLateAnswer(CompletableFuture<SimpleConversationMemorySnapshot> pending, String channelId,
                                      String threadTs, String botToken, LateDelivery delivery) {
        int window = slackConfig.getLateAnswerWindowSeconds();
        if (window <= 0) {
            return false;
        }
        if (pendingLateAnswers.incrementAndGet() > MAX_PENDING_LATE_ANSWERS) {
            pendingLateAnswers.decrementAndGet();
            LOGGER.warnf("[SLACK] %d turns are already being waited for after the timeout — not taking on another "
                    + "(channel %s)", MAX_PENDING_LATE_ANSWERS, sanitize(channelId));
            return false;
        }
        // The window starts now, when the wait gave up — not after the notice, whose
        // post can spend seconds in rate-limit retries. Armed before the post, the
        // timeout expires a turn still running when the window ends even while the
        // notice is in flight; armed after, a turn that finished past the window but
        // during the post was already complete and was posted as if in time.
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(window);
        // org-carried: its completion below runs under the captured org
        CompletableFuture<SimpleConversationMemorySnapshot> bounded = pending.copy().orTimeout(window, TimeUnit.SECONDS);
        // The notice first: a turn that finishes in the next instant must not post its
        // answer ahead of the line that says one is coming, so the outcome is handled
        // only once the notice has been attempted.
        postMessage(channelId, threadTs, lateAnswerPendingNotice(slackConfig.getRequestTimeoutSeconds()), botToken);
        // The late answer is delivered on another thread and may re-send the turn to a
        // fresh conversation: capture the org while this thread still has it (plan
        // §6.2).
        OrgPropagation.Captured org = OrgPropagation.capture();
        bounded.whenComplete((snapshot, error) -> {
            // Runs on whichever thread completed the turn (or the delay scheduler):
            // hand the work to a virtual thread at once.
            try {
                executorService.execute(() -> {
                    try {
                        org.run(() -> completeLateAnswer(snapshot, error, window, deadlineNanos, channelId, threadTs, botToken, delivery));
                    } finally {
                        pendingLateAnswers.decrementAndGet();
                    }
                });
            } catch (RejectedExecutionException shuttingDown) {
                pendingLateAnswers.decrementAndGet();
                LOGGER.warnf("[SLACK] Shutting down — the late answer in channel %s is not posted", sanitize(channelId));
            }
        });
        return true;
    }

    private void completeLateAnswer(SimpleConversationMemorySnapshot snapshot, Throwable error, int windowSeconds,
                                    long deadlineNanos, String channelId, String threadTs, String botToken,
                                    LateDelivery delivery) {
        if (error != null) {
            boolean expired = error instanceof TimeoutException;
            LOGGER.warnf("[SLACK] A turn that outlived the wait %s (channel %s)",
                    expired ? "was still running after the late-answer window" : "failed", sanitize(channelId));
            countLateAnswer(expired ? "expired" : "failed");
            postMessage(channelId, threadTs,
                    expired ? lateAnswerExpiredNotice(windowSeconds) : LATE_ANSWER_FAILED_NOTICE, botToken);
            return;
        }
        try {
            if (delivery.deliver(snapshot, Math.max(0, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())))) {
                countLateAnswer("posted");
            } else {
                // Slack refused it (ok:false) or a later chunk did not arrive. Not
                // posted, and not retried: the chunks Slack took are in the thread, and
                // a failure notice would be refused or read as the whole answer.
                LOGGER.warnf("[SLACK] Slack did not accept the late answer in channel %s (or all of it)",
                        sanitize(channelId));
                countLateAnswer("failed");
            }
        } catch (TurnTimeoutException e) {
            // The re-send of a turn whose conversation had ended ran out the window.
            LOGGER.warnf("[SLACK] The re-sent late turn was still running after the late-answer window (channel %s)",
                    sanitize(channelId));
            countLateAnswer("expired");
            postMessage(channelId, threadTs, lateAnswerExpiredNotice(windowSeconds), botToken);
        } catch (Exception e) {
            LOGGER.errorf(e, "[SLACK] Could not deliver the late answer in channel %s", sanitize(channelId));
            countLateAnswer("failed");
            postMessage(channelId, threadTs, LATE_ANSWER_FAILED_NOTICE, botToken);
        }
    }

    private void countLateAnswer(String outcome) {
        meterRegistry.counter("eddi.slack.late.answers", "outcome", outcome).increment();
    }

    /**
     * Post a message to Slack, escaped and split into at most
     * {@link SlackMrkdwn#MAX_MESSAGES} messages of at most
     * {@link SlackMrkdwn#MAX_MESSAGE_LENGTH} characters (Slack recommends staying
     * under 4,000).
     *
     * @param botToken
     *            explicit bot token (if {@code null}, falls back to router lookup)
     */
    private boolean postMessageChunked(String channelId, String threadTs, String text,
                                       String botToken) {
        // The agent's reply is not EDDI's text: escaped so a "<!channel>" in it is
        // shown, not broadcast, and split after escaping — escaping can lengthen it —
        // without cutting an entity in half (SlackMrkdwn, shared with the group and
        // HITL listeners).
        for (String chunk : SlackMrkdwn.escapeInChunks(text, SlackMrkdwn.MAX_MESSAGE_LENGTH)) {
            if (!postMessage(channelId, threadTs, chunk, botToken)) {
                // Not delivered even after the retries: the rest would arrive without
                // this part, so stop here.
                return false;
            }
        }
        return true;
    }

    /**
     * The bot token to answer in {@code channelId} with, for a message sent before
     * (or without) a resolved route — an error notice, the help text.
     * <p>
     * A channel an integration owns has its token. A DM's channel id belongs to no
     * integration, so it has none; the DM is answered with the token of the app
     * that signed it, as the normal answer path does ({@code resolved.botToken()}).
     * Without this a DM got nothing back on these paths: the notice, the help text
     * and the timeout line all vanished. Only a DM: a channel no integration owns
     * (one an integration was removed from to silence the bot, say) stays silent,
     * as SlackHitlResumeObserver's fallback does.
     *
     * @param directMessage
     *            whether the event came from a DM ({@code channel_type: "im"})
     * @return the token, or {@code null} when none can be determined
     */
    private String botTokenFor(String channelId, EventOrigin origin, boolean directMessage) {
        String token = channelTargetRouter.getBotToken("slack", channelId);
        if (token != null && !token.isBlank()) {
            return token;
        }
        if (origin == null || !directMessage) {
            return null;
        }
        return channelTargetRouter.getBotTokenForSigner("slack", origin.signingIntegrationName(),
                origin.verifiedSigningSecret());
    }

    /**
     * Post a single message to Slack via the Web API.
     *
     * @param botToken
     *            explicit bot token; if {@code null}, falls back to
     *            {@link ChannelTargetRouter#getBotToken}
     */
    private boolean postMessage(String channelId, String threadTs, String text,
                                String botToken) {
        // Resolve bot token: prefer explicit parameter, fallback to router
        String resolvedToken = botToken;
        if (resolvedToken == null || resolvedToken.isEmpty()) {
            resolvedToken = channelTargetRouter.getBotToken("slack", channelId);
        }

        if (resolvedToken == null || resolvedToken.isEmpty()) {
            LOGGER.warnf("No bot token configured for Slack channel %s — cannot post message", sanitize(channelId));
            return false;
        }

        String auth = "Bearer " + resolvedToken;

        int maxRetries = slackConfig.getApiMaxRetries();
        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                // null is a non-retryable API error (already logged by the client)
                return slackApi.postMessage(auth, channelId, threadTs, text) != null;
            } catch (SlackDeliveryException e) {
                if (attempt < maxRetries) {
                    long backoff = retryDelayMillis(slackConfig.getApiRetryBaseMs(), attempt, e);
                    LOGGER.warnf("Slack API call failed (attempt %d/%d), retrying in %dms: %s",
                            attempt, maxRetries, backoff, e.getMessage());
                    try {
                        Thread.sleep(backoff);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                } else {
                    LOGGER.errorf("SLACK_DELIVERY_FAILED | channel=%s | threadTs=%s | textLength=%d | attempts=%d | error=%s",
                            sanitize(channelId), sanitize(threadTs), text != null ? text.length() : 0,
                            maxRetries, e.getMessage());
                }
            }
        }
        return false;
    }

    /**
     * How long to wait after a post failed before trying it again: the backoff,
     * which doubles with every attempt, or the time Slack asked for on a
     * rate-limited call (HTTP 429, {@code Retry-After}) when that is longer —
     * retrying sooner is refused again. Bounded, since the sender is a worker
     * holding an event.
     */
    static long retryDelayMillis(long baseMillis, int attempt, SlackDeliveryException failure) {
        return Math.max(baseMillis * (1L << (attempt - 1)), Math.min(failure.getRetryAfterMillis(), MAX_RETRY_AFTER_MILLIS));
    }

    /**
     * Post a help message listing available targets for this channel.
     *
     * @param botToken
     *            explicit bot token (if {@code null}, falls back to router lookup)
     */
    private void postHelp(String channelId, String threadTs, String botToken) {
        var integration = channelTargetRouter.getIntegration("slack", channelId);
        if (integration.isEmpty()) {
            postMessage(channelId, threadTs,
                    "👋 Hi! Send me a message and I'll respond.", botToken);
            return;
        }

        var config = integration.get();
        var sb = new StringBuilder();
        sb.append("👋 *Available targets in this channel:*\n\n");

        for (ChannelTarget target : config.getTargets()) {
            String name = target.getName() != null ? target.getName() : "(unnamed)";
            String type = target.getType() == ChannelTarget.TargetType.GROUP ? "group" : "agent";
            String isDefault = config.getDefaultTargetName() != null
                    && name.equalsIgnoreCase(config.getDefaultTargetName())
                            ? " _(default)_"
                            : "";
            sb.append("• *").append(SlackMrkdwn.escape(name)).append("*").append(isDefault);
            sb.append(" [").append(type).append("]\n");
            if (target.getTriggers() != null && !target.getTriggers().isEmpty()) {
                sb.append("  Triggers: ");
                sb.append(String.join(", ", target.getTriggers().stream()
                        .map(t -> "`" + t + "`" + ":")
                        .toList()));
                sb.append("\n");
            }
        }

        sb.append("\n_Type a message to talk to the default target, or use a trigger keyword._");
        postMessage(channelId, threadTs, sb.toString(), botToken);
    }

    /**
     * Get the thread timestamp for threading replies. Returns the original
     * message's ts for new threads, or the existing thread_ts for replies within a
     * thread.
     */
    private String getThreadTs(Map<String, Object> event) {
        String threadTs = (String) event.get("thread_ts");
        if (threadTs != null) {
            return threadTs;
        }
        // For new @mentions, use the event ts so the reply starts a thread
        return (String) event.get("ts");
    }

    /**
     * Strip the bot mention prefix from message text.
     * {@code "<@U0123BOTID> what is EDDI?" → "what is EDDI?"}
     */
    static String stripBotMention(String text) {
        Matcher matcher = BOT_MENTION_PATTERN.matcher(text);
        return matcher.replaceFirst("").trim();
    }

    /**
     * Strip THIS bot's mention from the start of the text:
     * {@code "<@U0BOT> what is EDDI?" → "what is EDDI?"}. A leading mention of
     * somebody else is part of the message and stays ("<@U0ALICE> look at this").
     * Without the bot's own id (an envelope that carried no authorization) any
     * leading mention is stripped, as {@link #stripBotMention(String)} does.
     */
    static String stripBotMention(String text, String botUserId) {
        if (botUserId == null || botUserId.isBlank()) {
            return stripBotMention(text);
        }
        return text.replaceFirst("^<@" + Pattern.quote(botUserId) + "(\\|[^>]*)?>\\s*", "").trim();
    }

    /**
     * Why an unmentioned thread reply is addressed to the bot.
     *
     * @param lock
     *            the thread lock the check read, handed to routing so it is not
     *            read twice; {@code null} when the bot's part in the thread was
     *            established otherwise
     */
    record Participation(ResolvedTarget lock) {
        static final Participation WITHOUT_LOCK = new Participation(null);
    }

    /**
     * Whether the bot already takes part in this thread, so that an unmentioned
     * reply in it is addressed to the bot and not to the people in the thread.
     * <p>
     * The bot takes part in a thread when it was mentioned in it or has spoken in
     * it. These records say so, in order of cost:
     * <ol>
     * <li>the thread's target lock — written for every thread the bot handles (24
     * hours, shared across nodes in cluster mode)</li>
     * <li>a group discussion's agent message the reply is under, registered on this
     * node (two hours)</li>
     * <li>the replying user's own conversation mappings in this thread — one per
     * target of the channel's integration (or the one target of a legacy connector
     * that alone serves the channel), and the follow-up mapping of a reply under a
     * group discussion's agent message. They live in the database, so they survive
     * a restart and hold on every node. They are the replying user's own, so after
     * a restart a thread revives only for people who had already talked to the bot
     * in it; a colleague who had not must mention the bot once. The lock is written
     * back when a channel-target mapping is found. A channel-target mapping still
     * keyed by the raw Slack id (written before ids were namespaced) counts too, so
     * a legacy-shaped id costs a second read per target. A mapping an observer
     * created counts only once the bot has taken part: an observer maps the thread
     * before its turn runs, so until Slack accepts its answer — or somebody
     * mentions the bot there — the mapping is marked as a silent observer's
     * ({@link UserConversation#getSilentObserver()}) and counts for nothing; a turn
     * that timed out, failed or was refused leaves the thread to its people.</li>
     * </ol>
     * A user found to have none is remembered for {@link #NON_PARTICIPATION_TTL},
     * so the second and every further ignored reply of that user in that thread
     * costs the lock read and a local lookup, not the database reads. The entry is
     * consulted only after the lock, so a lock written since — on any node — wins
     * over it; and it is dropped, cluster-wide, when a mapping for that user and
     * thread is created.
     *
     * @return why the bot takes part, or {@code null} when it does not
     */
    private Participation participatesInThread(String channelId, String parentTs, Map<String, Object> event,
                                               EventOrigin origin) {
        if (channelId == null || parentTs == null) {
            return null;
        }
        ResolvedTarget lock = channelTargetRouter.resolveThreadTarget("slack", channelId, parentTs);
        if (lock != null) {
            return new Participation(lock);
        }
        GroupFollowUp followUp = activeGroupListeners.get(parentTs);
        if (followUp != null && channelId.equals(followUp.channelId())) {
            return Participation.WITHOUT_LOCK;
        }
        if (!(event.get("user") instanceof String slackUserId) || !SlackUserIdentity.isValidSlackUserId(slackUserId)
                || hasNoWorkspace(origin)) {
            return null;
        }
        String eddiUserId = slackUser(origin, slackUserId).eddiUserId();
        String negativeKey = nonParticipationKey(channelId, parentTs, eddiUserId);
        if (nonParticipants.get(negativeKey) != null) {
            return null;
        }
        boolean complete = true;
        var integration = channelTargetRouter.integrationFor("slack", channelId);
        List<ChannelTarget> targets = null;
        if (integration != null) {
            targets = integration.getTargets();
        } else {
            // A channel only a legacy ChannelConnector serves: its one target, the
            // route resolveTarget falls back to, keys the mapping the same way.
            ChannelTarget legacyTarget = channelTargetRouter.legacyTargetFor("slack", channelId);
            if (legacyTarget != null) {
                targets = List.of(legacyTarget);
            }
        }
        if (targets != null) {
            for (ChannelTarget target : targets) {
                if (target.getTargetId() == null || target.getTargetId().isBlank()) {
                    continue;
                }
                try {
                    String intent = threadIntent(channelId, target.getTargetId(), parentTs);
                    // The namespaced id first; then, for this exact intent only, a
                    // mapping written before ids were namespaced — the one
                    // openThreadConversation adopts and re-keys. Without it such a
                    // thread would be ignored before it ever got the chance.
                    // Like that adoption, a raw-id row counts only when it carries
                    // a conversation: one without (the Postgres store can persist
                    // it) is never adopted, so the reply would start a conversation
                    // in a thread the bot never joined.
                    // A silent observer's mapping counts for neither: an observer
                    // creates it before its turn runs, so it proves nothing until
                    // Slack accepted an answer or somebody mentioned the bot.
                    if (countsAsParticipation(userConversationStore.readUserConversation(intent, eddiUserId))
                            || olderMappingParticipates(intent, slackUserId, channelTargetRouter.threadRoute("slack", channelId, target))) {
                        channelTargetRouter.lockThreadTarget("slack", channelId, parentTs, target);
                        return Participation.WITHOUT_LOCK;
                    }
                } catch (Exception e) {
                    complete = false;
                    LOGGER.debugf("Could not read the thread mapping for channel %s: %s", sanitize(channelId), e.getMessage());
                }
            }
        }
        try {
            String intent = followUpIntent(channelId, parentTs);
            if (userConversationStore.readUserConversation(intent, eddiUserId) != null) {
                return Participation.WITHOUT_LOCK;
            }
            // As continueStoredFollowUp reads it, so a reply let through here is one it
            // continues.
            if (integration != null) {
                ResolvedTarget route = new ResolvedTarget(null, null, integration, null, null);
                if (routeMatchesSigner(route, origin) && olderFollowUpMapping(intent, slackUserId, route) != null) {
                    return Participation.WITHOUT_LOCK;
                }
            }
        } catch (Exception e) {
            complete = false;
            LOGGER.debugf("Could not read the follow-up mapping for channel %s: %s", sanitize(channelId), e.getMessage());
        }
        if (complete) {
            // Read from the database, so a fill: nothing changed that another node
            // must hear about.
            nonParticipants.fill(negativeKey, Boolean.TRUE);
        }
        return null;
    }

    /** A stored mapping that names a conversation — the only kind ever adopted. */
    private static boolean hasConversation(UserConversation mapping) {
        return mapping != null && mapping.getConversationId() != null;
    }

    /** A thread mapping that shows the bot takes part in its thread. */
    private static boolean countsAsParticipation(UserConversation mapping) {
        return mapping != null && !isSilentObserver(mapping);
    }

    /**
     * A mapping still keyed by the raw Slack id that shows the bot takes part: one
     * that names a conversation, the only kind ever adopted.
     */
    private static boolean countsAsLegacyParticipation(UserConversation mapping) {
        return hasConversation(mapping) && countsAsParticipation(mapping);
    }

    private static boolean isSilentObserver(UserConversation mapping) {
        return Boolean.TRUE.equals(mapping.getSilentObserver());
    }

    /**
     * Whether the stored mapping records that the bot takes part in its thread. One
     * that cannot be read counts as not — the safe side: at worst a later reply
     * needs a mention.
     */
    private boolean confirmedMapping(String intent, String eddiUserId) {
        try {
            UserConversation mapping = userConversationStore.readUserConversation(intent, eddiUserId);
            return mapping != null && !isSilentObserver(mapping);
        } catch (Exception e) {
            LOGGER.debugf("Could not read the thread mapping %s: %s", sanitize(intent), e.getMessage());
            return false;
        }
    }

    /**
     * Record durably that the bot takes part in the thread {@code intent} names:
     * clear a silent observer's mark on the user's mapping. Best-effort — the turn
     * has happened either way, and the thread lock still says so for its lifetime.
     */
    private void confirmParticipation(String intent, String eddiUserId) {
        try {
            if (userConversationStore.confirmThreadParticipation(intent, eddiUserId)) {
                forgetNonParticipation(intent, eddiUserId);
            }
        } catch (Exception e) {
            LOGGER.warnf("Could not record the bot's part in thread mapping %s: %s", sanitize(intent), e.getMessage());
        }
    }

    /** How long "this user has no part in this thread" is remembered. */
    static final Duration NON_PARTICIPATION_TTL = Duration.ofMinutes(5);

    /** The cache of users known to have no mapping in a thread. */
    static final String NON_PARTICIPATION_CACHE = "slack-thread-nonparticipants";

    private static String nonParticipationKey(String channelId, String threadTs, String eddiUserId) {
        return channelId + ":" + threadTs + ":" + eddiUserId;
    }

    /**
     * Forget that {@code eddiUserId} has no part in the thread {@code intent}
     * names, now that a mapping for it exists. Removal is announced to the other
     * nodes in cluster mode.
     */
    private void forgetNonParticipation(String intent, String eddiUserId) {
        String[] parts;
        if (intent.startsWith("channel:slack:")) {
            parts = intent.split(":", 5);
            if (parts.length == 5 && !"main".equals(parts[4])) {
                nonParticipants.remove(nonParticipationKey(parts[2], parts[4], eddiUserId));
            }
        } else if (intent.startsWith("channel:followup:")) {
            parts = intent.split(":", 4);
            if (parts.length == 4) {
                nonParticipants.remove(nonParticipationKey(parts[2], parts[3], eddiUserId));
            }
        }
    }

    /**
     * The key that makes a Slack message and its {@code app_mention} — two events
     * with different event ids — one turn. Scoped by the workspace the webhook
     * pinned, so one app's message cannot take another workspace's slot.
     * <p>
     * It shares a cache with the raw {@code event_id} keys; a Slack event id is
     * {@code Ev…} with no colon, so the {@code msg:} prefix cannot meet one.
     */
    static String messageDedupKey(EventOrigin origin, String channelId, String messageTs) {
        String scope = origin != null && origin.teamId() != null && !origin.teamId().isBlank() ? origin.teamId() : "-";
        return "msg:" + scope + ":" + channelId + ":" + messageTs;
    }
}
