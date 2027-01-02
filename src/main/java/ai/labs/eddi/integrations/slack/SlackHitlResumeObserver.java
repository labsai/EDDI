/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.slack;

import java.util.List;
import ai.labs.eddi.engine.events.HitlResumeCompletedEvent;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.triggermanagement.IUserConversationStore;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.channels.hitl.ChatHitlNotices;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.regex.Pattern;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Slack-side observer of {@link HitlResumeCompletedEvent}. When a paused
 * conversation resumes to a non-paused state, this pushes the outcome (verdict
 * + continuation output) to the Slack thread the conversation originated from —
 * so the chat user sees the result without polling.
 * <p>
 * The conversation is resolved back to its Slack routing via
 * {@link IUserConversationStore#readUserConversationByConversationId(String)}.
 * Two intent shapes route to Slack:
 * <ul>
 * <li>{@code channel:slack:{channelId}:{agentId}:{threadKey}} — 1:1 agent
 * conversations ("main" = no thread)</li>
 * <li>{@code channel:followup:{channelId}:{parentTs}} — agent-thread follow-ups
 * from a group discussion (the parentTs is the thread)</li>
 * </ul>
 * If the conversation is not Slack-routed, this is a no-op.
 * <p>
 * In a channel, the agent's answer is added only while the channel still has
 * the agent as a target; otherwise the outcome is posted alone. A direct
 * message is answered with the token of the app that signed it and a follow-up
 * belongs to a member of the group, so neither names a target of a channel to
 * compare with.
 * <p>
 * Timeout and cancellation outcomes flow through the same event: a verdict-less
 * event ({@code verdict == null}, terminal state
 * {@code EXECUTION_INTERRUPTED}/{@code ENDED}) is rendered as "approval
 * cancelled/expired", and a resumed turn that ended in {@code ERROR} is
 * rendered as a failure rather than "continuing". The observer is async and
 * best-effort — its failures never affect the engine.
 *
 * @since 6.1.0
 */
@ApplicationScoped
public class SlackHitlResumeObserver {

    private static final Logger LOGGER = Logger.getLogger(SlackHitlResumeObserver.class);
    private static final String SLACK_INTENT_PREFIX = "channel:slack:";
    private static final String FOLLOWUP_INTENT_PREFIX = "channel:followup:";
    private static final String THREAD_KEY_MAIN = "main";

    private final IUserConversationStore userConversationStore;
    private final ChannelTargetRouter channelTargetRouter;
    private final SlackWebApiClient slackApi;

    @Inject
    public SlackHitlResumeObserver(IUserConversationStore userConversationStore,
            ChannelTargetRouter channelTargetRouter,
            SlackWebApiClient slackApi) {
        this.userConversationStore = userConversationStore;
        this.channelTargetRouter = channelTargetRouter;
        this.slackApi = slackApi;
    }

    public void onResumeCompleted(@ObservesAsync HitlResumeCompletedEvent event) {
        try {
            deliver(event);
        } catch (Exception e) {
            // Best-effort: never let a delivery failure escape the observer.
            LOGGER.warnf("Failed to deliver HITL resume outcome to Slack for %s: %s",
                    sanitize(event.conversationId()), e.getMessage());
        }
    }

    private void deliver(HitlResumeCompletedEvent event) throws Exception {
        String conversationId = event.conversationId();
        UserConversation mapping = userConversationStore.readUserConversationByConversationId(conversationId);
        if (mapping == null || mapping.getIntent() == null) {
            return;
        }
        String intent = mapping.getIntent();
        if (!intent.startsWith(SLACK_INTENT_PREFIX) && !intent.startsWith(FOLLOWUP_INTENT_PREFIX)) {
            // Not a Slack-routed conversation — nothing to do.
            return;
        }

        // The intent is a general-purpose string: an editor can create a trigger
        // named "channel:slack:<someone else's channel>:..." for an agent of their
        // own. A conversation Slack started is owned by a Slack principal, which no
        // other identity source can produce, so that is what admits the post with
        // the channel's bot token.
        if (!SlackUserIdentity.isSlackPrincipal(mapping.getUserId())) {
            LOGGER.warnf("Conversation %s has a Slack-shaped intent but is not owned by a Slack user — not posting its HITL outcome",
                    sanitize(conversationId));
            return;
        }

        SlackRoute route = parseIntent(intent);
        if (route == null) {
            LOGGER.debugf("Could not parse Slack intent for HITL resume delivery: %s", sanitize(intent));
            return;
        }

        String botToken = channelTargetRouter.getBotToken("slack", route.channelId());
        boolean servedChannel = botToken != null && !botToken.isBlank();
        // The fallback is for a DM only, and needs positive evidence that the route IS
        // one: a Slack DM's conversation id starts with 'D'. An unowned channel may
        // simply be one whose integration was removed while the approval was pending;
        // another app serving the same agent must not post into it with its token.
        if ((botToken == null || botToken.isBlank()) && isDirectMessageChannel(route.channelId())
                && !channelTargetRouter.isChannelOwned("slack", route.channelId())) {
            botToken = dmBotToken(mapping, route, conversationId);
            if (botToken == null) {
                return;
            }
        }
        if (botToken == null || botToken.isBlank()) {
            LOGGER.debugf("No bot token for Slack channel %s — cannot deliver HITL outcome", sanitize(route.channelId()));
            return;
        }
        String auth = "Bearer " + botToken;

        String summary = decisionSummary(event.verdict(), event.decidedBy(), event.snapshot());

        // Append genuine agent continuation only when the resume actually continued
        // (APPROVED and not ERROR). A rejection/cancellation/failure carries no
        // continuation to show; placeholders (leading "_") are always suppressed.
        List<String> continuationChunks = List.of();
        if (event.verdict() == HitlVerdict.APPROVED && !isError(event.snapshot())) {
            String continuation = SlackHitlSupport.extractSlackResponseText(event.snapshot());
            if (servedChannel && route.agentId() != null && !channelTargetRouter.channelTargetsAgent("slack", route.channelId(), route.agentId())) {
                LOGGER.infof("The agent of conversation %s is no longer a target of Slack channel %s — its answer is not posted",
                        sanitize(conversationId), sanitize(route.channelId()));
            } else if (continuation != null && !SlackHitlSupport.producedNoText(continuation)) {
                // The agent's text, after EDDI's own summary (which may mention the
                // approver): only the continuation is escaped, and split so Slack does
                // not truncate it. The summary and its mention stay in the first message.
                continuationChunks = SlackMrkdwn.escapeInChunks(continuation, SlackMrkdwn.MAX_MESSAGE_LENGTH);
            }
        }

        if (continuationChunks.isEmpty()) {
            postSafe(auth, route.channelId(), route.threadTs(), summary);
            return;
        }
        String firstChunk = continuationChunks.getFirst();
        boolean delivered;
        if (summary.length() + 2 + firstChunk.length() <= SlackMrkdwn.MAX_MESSAGE_LENGTH) {
            delivered = postSafe(auth, route.channelId(), route.threadTs(), summary + "\n\n" + firstChunk);
            continuationChunks = continuationChunks.subList(1, continuationChunks.size());
        } else {
            delivered = postSafe(auth, route.channelId(), route.threadTs(), summary);
        }
        // A failed message ends the delivery: the rest of the continuation would
        // arrive without its beginning (or without the decision it follows).
        for (int i = 0; delivered && i < continuationChunks.size(); i++) {
            delivered = postSafe(auth, route.channelId(), route.threadTs(), continuationChunks.get(i));
        }
    }

    /**
     * The token for a DM, whose channel id belongs to no integration and so has
     * none of its own. The app that signed the DM is recorded on the mapping
     * ({@link UserConversation#getChannelSigner()}), and exactly that app's token
     * is used — never one of another app that serves the same agent. A mapping an
     * earlier release wrote names no app: then the token is used only when exactly
     * one app (with or without a usable token) serves the agent in the user's
     * workspace. A channel an integration owns but left without a token is not a DM
     * and never reaches here: it stays silent rather than borrowing another app's
     * credentials.
     *
     * @return the token, or {@code null} — with one WARN naming only ids — when it
     *         cannot be told which app's token to use
     */
    private String dmBotToken(UserConversation mapping, SlackRoute route, String conversationId) {
        String signer = mapping.getChannelSigner();
        String token;
        if (signer != null && !signer.isBlank()) {
            token = channelTargetRouter.getBotTokenForSignerKey("slack", signer);
        } else {
            String agentId = route.agentId() != null ? route.agentId() : mapping.getAgentId();
            token = agentId == null ? null : channelTargetRouter.getBotTokenForTarget("slack", agentId, teamOf(mapping.getUserId()));
        }
        if (token == null || token.isBlank()) {
            LOGGER.warnf("No bot token can be chosen for the DM %s of conversation %s (%s) — its HITL outcome is not posted",
                    sanitize(route.channelId()), sanitize(conversationId),
                    signer != null && !signer.isBlank()
                            ? "the app that signed it has no usable token now"
                            : "the mapping names no signing app and the agent is not served by exactly one");
            return null;
        }
        return token;
    }

    /**
     * Whether {@code channelId} is a direct message. Slack gives a DM's
     * conversation an id starting with {@code D} (public channels {@code C},
     * private channels and group DMs {@code G} or {@code C}); the stored route
     * carries nothing else that says "DM".
     */
    static boolean isDirectMessageChannel(String channelId) {
        return channelId != null && channelId.length() > 1 && channelId.charAt(0) == 'D';
    }

    private static boolean isError(SimpleConversationMemorySnapshot snapshot) {
        return snapshot != null && snapshot.getConversationState() == ConversationState.ERROR;
    }

    /**
     * Build a human-readable one-liner for the resume outcome. Distinguishes
     * automated outcomes ({@code system:*}) from human ones, and renders the
     * post-resume state:
     * <ul>
     * <li>{@code ERROR} — the approved continuation failed (config drift etc.);
     * never claim "continuing"</li>
     * <li>{@code null} verdict / terminal state (cancel / timeout-abort / end) —
     * the pending approval was cancelled or expired</li>
     * <li>APPROVED / REJECTED — the normal decision variants</li>
     * </ul>
     */
    static String decisionSummary(HitlVerdict verdict, String decidedBy,
                                  SimpleConversationMemorySnapshot snapshot) {
        // A resumed turn that failed is never rendered as "continuing".
        return ChatHitlNotices.decisionSummary(verdict, decidedBy, isError(snapshot), SlackHitlResumeObserver::slackMention);
    }

    /**
     * Render a {@code slack:T1:U123} (or, without a workspace, {@code slack:U123})
     * decidedBy as a Slack mention {@code <@U123>}; otherwise return it escaped
     * ({@link SlackMrkdwn}) — it is a principal name from the identity provider,
     * not EDDI's text, and a {@code <!channel>} in it must not broadcast. A
     * {@code slack:} id that is not a Slack user id is escaped the same way rather
     * than wrapped into a control sequence.
     */
    static String slackMention(String decidedBy) {
        if (decidedBy.startsWith("slack:")) {
            String team = teamOf(decidedBy);
            String userId = decidedBy.substring("slack:".length() + (team == null ? 0 : team.length() + 1));
            if (SLACK_USER_ID.matcher(userId).matches()) {
                return "<@" + userId + ">";
            }
        }
        return SlackMrkdwn.escape(decidedBy);
    }

    private static final Pattern SLACK_USER_ID = Pattern.compile("[A-Z0-9]{1,32}");

    /**
     * Parse a Slack-routed managed-conversation intent into channel + thread.
     * Supports both shapes:
     * <ul>
     * <li>{@code channel:slack:{channelId}:{agentId}:{threadKey}} — threadKey
     * "main" means no thread (top-level channel post)</li>
     * <li>{@code channel:followup:{channelId}:{parentTs}} — the parentTs is the
     * group-discussion thread the follow-up lives in</li>
     * </ul>
     * Returns {@code null} if the intent is malformed.
     */
    static SlackRoute parseIntent(String intent) {
        if (intent == null) {
            return null;
        }
        if (intent.startsWith(FOLLOWUP_INTENT_PREFIX)) {
            // ["channel", "followup", channelId, parentTs] — parentTs may itself
            // contain no ':' (a Slack ts is "<seconds>.<micros>"), so 4 parts.
            String[] parts = intent.split(":", 4);
            if (parts.length < 4 || parts[2].isBlank() || parts[3].isBlank()) {
                return null;
            }
            return new SlackRoute(parts[2], parts[3]);
        }
        // ["channel", "slack", channelId, agentId, threadKey]
        String[] parts = intent.split(":", 5);
        if (parts.length < 5 || !"channel".equals(parts[0]) || !"slack".equals(parts[1])) {
            return null;
        }
        String channelId = parts[2];
        String threadKey = parts[4];
        if (channelId.isBlank()) {
            return null;
        }
        String threadTs = THREAD_KEY_MAIN.equals(threadKey) ? null : threadKey;
        return new SlackRoute(channelId, threadTs, parts[3].isBlank() ? null : parts[3]);
    }

    /** @return whether Slack accepted the message */
    private boolean postSafe(String auth, String channelId, String threadTs, String text) {
        try {
            return slackApi.postMessage(auth, channelId, threadTs, text) != null;
        } catch (SlackDeliveryException e) {
            LOGGER.warnf("Slack HITL outcome post failed (channel=%s): %s", sanitize(channelId), e.getMessage());
            return false;
        }
    }

    /**
     * Parsed Slack routing from a stored managed-conversation intent.
     *
     * @param agentId
     *            the agent or group the thread runs, from a {@code channel:slack:}
     *            intent; {@code null} for a follow-up intent, which does not carry
     *            it
     */
    record SlackRoute(String channelId, String threadTs, String agentId) {
        SlackRoute(String channelId, String threadTs) {
            this(channelId, threadTs, null);
        }
    }

    /**
     * The workspace of an EDDI user id {@code slack:<team>:<user>}, or {@code null}
     * for a team-less {@code slack:<user>}.
     */
    static String teamOf(String eddiUserId) {
        if (eddiUserId == null || !eddiUserId.startsWith(SlackUserIdentity.PREFIX)) {
            return null;
        }
        String[] parts = eddiUserId.substring(SlackUserIdentity.PREFIX.length()).split(":", 2);
        return parts.length == 2 && !parts[0].isBlank() ? parts[0] : null;
    }
}
