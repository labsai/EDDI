/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.engine.events.HitlPauseCommittedEvent;
import ai.labs.eddi.engine.events.HitlResumeCompletedEvent;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.triggermanagement.IUserConversationStore;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.channels.hitl.ChatHitlNotices;
import ai.labs.eddi.integrations.slack.SlackHitlSupport;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Posts the outcome of a resumed Discord conversation into the thread it
 * belongs to: {@link ChatHitlNotices#decisionSummary} and, after an approval
 * that continued, the agent's answer (chunked like every answer). A pause
 * committed for such a conversation — a resumed turn that reached another gate
 * — gets its approval card there ({@link #onPauseCommitted}).
 * <p>
 * The conversation is found from its thread mapping
 * ({@code channel:discord:<applicationId>:<channelId>:<threadOrChannelId>:<agentId>}),
 * and only when it is owned by a {@code discord:} user: the intent is a
 * general-purpose string an editor could write for an agent of their own, but
 * only the Discord adapter creates conversations for {@code discord:} users.
 * The message goes out with the bot token of the integration bound to that
 * channel and declaring that application — never one named by the intent alone.
 * The agent's answer is added only while that integration still has the agent
 * as a target.
 *
 * @since 6.7.0
 */
@ApplicationScoped
public class DiscordHitlResumeObserver {

    private static final Logger LOGGER = Logger.getLogger(DiscordHitlResumeObserver.class);

    static final String INTENT_PREFIX = "channel:discord:";

    private final IUserConversationStore userConversationStore;
    private final ChannelTargetRouter router;
    private final DiscordApiClient api;
    private final DiscordHitlSupport hitl;

    @Inject
    public DiscordHitlResumeObserver(IUserConversationStore userConversationStore, ChannelTargetRouter router, DiscordApiClient api,
            DiscordHitlSupport hitl) {
        this.userConversationStore = userConversationStore;
        this.router = router;
        this.api = api;
        this.hitl = hitl;
    }

    /** Where a Discord conversation lives, and its agent. */
    record Route(String applicationId, String channelId, String threadId, String agentId) {
    }

    /** The intent of a Discord thread conversation. */
    static String intent(String applicationId, String channelId, String threadOrChannelId, String agentId) {
        return INTENT_PREFIX + applicationId + ":" + channelId + ":" + threadOrChannelId + ":" + agentId;
    }

    /** Parses {@link #intent}; every id but the agent's is a snowflake. */
    static Route parseIntent(String intent) {
        if (intent == null || !intent.startsWith(INTENT_PREFIX)) {
            return null;
        }
        String[] parts = intent.substring(INTENT_PREFIX.length()).split(":", -1);
        if (parts.length != 4 || !DiscordChannelType.isSnowflake(parts[0]) || !DiscordChannelType.isSnowflake(parts[1])
                || !DiscordChannelType.isSnowflake(parts[2]) || parts[3].isBlank()) {
            return null;
        }
        return new Route(parts[0], parts[1], parts[2], parts[3]);
    }

    public void onResumeCompleted(@ObservesAsync HitlResumeCompletedEvent event) {
        try {
            if (event.org() == null) {
                deliver(event);
            } else {
                // the engine does not bind this thread: run under the org that fired the event
                event.org().call(() -> {
                    deliver(event);
                    return null;
                });
            }
        } catch (Exception e) {
            LOGGER.warnf("[DISCORD] Could not deliver the HITL outcome of %s: %s", sanitize(event.conversationId()), e.getMessage());
        }
    }

    /**
     * A pause of a Discord conversation was committed — in particular a resumed
     * turn that reached another gate, for which the engine fires this event and not
     * {@link HitlResumeCompletedEvent}: its card, in the same thread, so it can be
     * decided from Discord like the first. Posted only while the stored pause is
     * the one announced, and once per pause (the approval record), so a pause the
     * command path already carded gets no second card.
     */
    public void onPauseCommitted(@ObservesAsync HitlPauseCommittedEvent event) {
        try {
            if (event.org() == null) {
                deliverPause(event);
            } else {
                event.org().call(() -> {
                    deliverPause(event);
                    return null;
                });
            }
        } catch (Exception e) {
            LOGGER.warnf("[DISCORD] Could not post the approval card of %s: %s", sanitize(event.conversationId()), e.getMessage());
        }
    }

    void deliverPause(HitlPauseCommittedEvent event) throws Exception {
        if (hitl == null || event.pauseId() == null) {
            return;
        }
        Target target = targetOf(event.conversationId());
        if (target == null) {
            return;
        }
        ConversationMemorySnapshot bookmark = hitl.loadBookmark(event.conversationId());
        if (bookmark == null || bookmark.getConversationState() != ConversationState.AWAITING_HUMAN
                || !event.pauseId().equals(HitlDecision.pauseIdOf(bookmark.getHitlPausedAt()))) {
            LOGGER.debugf("[DISCORD] The pause of %s announced is no longer current — no card", sanitize(event.conversationId()));
            return;
        }
        hitl.notifyApprovers(target.integration(), target.route().threadId(), event.conversationId(), target.route().agentId(), bookmark);
    }

    /** A Discord conversation's route and the integration still serving it. */
    record Target(Route route, ChannelIntegrationConfiguration integration) {
    }

    private Target targetOf(String conversationId) throws Exception {
        UserConversation mapping = userConversationStore.readUserConversationByConversationId(conversationId);
        Route route = mapping == null ? null : parseIntent(mapping.getIntent());
        if (route == null) {
            return null;
        }
        if (mapping.getUserId() == null || !mapping.getUserId().startsWith(DiscordUserIdentity.PREFIX)) {
            LOGGER.warnf("[DISCORD] Conversation %s has a Discord-shaped intent but is not owned by a Discord user — not posting to it",
                    sanitize(conversationId));
            return null;
        }
        ChannelIntegrationConfiguration integration = router.getIntegration(DiscordChannelType.ID, route.channelId())
                .filter(cfg -> cfg.getPlatformConfig() != null
                        && route.applicationId().equals(cfg.getPlatformConfig().get(DiscordChannelType.KEY_APPLICATION_ID)))
                .orElse(null);
        if (integration == null) {
            LOGGER.debugf("[DISCORD] No integration serves channel %s for application %s any more — nothing posted",
                    sanitize(route.channelId()), sanitize(route.applicationId()));
            return null;
        }
        return new Target(route, integration);
    }

    void deliver(HitlResumeCompletedEvent event) throws Exception {
        Target target = targetOf(event.conversationId());
        if (target == null) {
            return;
        }
        boolean failed = event.snapshot() != null && event.snapshot().getConversationState() == ConversationState.ERROR;
        StringBuilder text = new StringBuilder(
                ChatHitlNotices.decisionSummary(event.verdict(), event.decidedBy(), failed, DiscordHitlResumeObserver::decider));
        if (event.verdict() == HitlVerdict.APPROVED && !failed) {
            String continuation = SlackHitlSupport.extractSlackResponseText(event.snapshot());
            // Compared with the placeholders themselves: an answer may start with "_" too.
            if (!ChannelTargetRouter.targetsAgent(target.integration(), target.route().agentId())) {
                LOGGER.infof("[DISCORD] The agent of conversation %s is no longer a target of integration '%s' — its answer is not posted",
                        sanitize(event.conversationId()), sanitize(target.integration().getName()));
            } else if (continuation != null && !SlackHitlSupport.producedNoText(continuation)) {
                text.append("\n\n").append(continuation);
            }
        }
        // A settled outcome only: a resume that pauses again fires
        // HitlPauseCommittedEvent
        // instead, and its card comes from onPauseCommitted, apart from these posts.
        for (String chunk : DiscordMessageChunker.chunk(text.toString())) {
            if (!api.createMessage(target.integration(), target.route().threadId(), chunk).ok()) {
                LOGGER.debugf("[DISCORD] Discord refused the HITL outcome of %s", sanitize(event.conversationId()));
                break;
            }
        }
    }

    /**
     * A Discord decider as a mention (it renders as the user's name; it pings
     * nobody, since no message parses mentions); anyone else escaped.
     */
    static String decider(String decidedBy) {
        if (decidedBy != null && decidedBy.startsWith(DiscordUserIdentity.PREFIX)
                && DiscordChannelType.isSnowflake(decidedBy.substring(DiscordUserIdentity.PREFIX.length()))) {
            return "<@" + decidedBy.substring(DiscordUserIdentity.PREFIX.length()) + ">";
        }
        return DiscordMarkdown.escape(decidedBy);
    }
}
