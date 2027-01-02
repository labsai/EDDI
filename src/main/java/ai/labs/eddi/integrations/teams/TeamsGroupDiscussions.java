/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.integrations.teams.TeamsGroupDiscussionListener.AgentContext;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.Optional;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Group discussions in Teams channels, and the follow-ups to their members.
 * <p>
 * A discussion runs only in a team channel, where every member gets a post and
 * a reply chain of its own ({@link TeamsGroupDiscussionListener}). Group chats
 * and personal chats have no reply chains, so a discussion is refused there
 * with a message rather than squeezed into one thread.
 * <p>
 * Each member post is remembered for {@link #FOLLOW_UP_TTL}, keyed by app,
 * channel and root message. A reply in that chain is a <em>follow-up</em>: it
 * goes to that member, with what it said and the feedback it received, and not
 * to the channel's targets. The record also names the integration that started
 * the discussion, so a reply delivered for another integration (another bot in
 * the same channel) is not taken for one.
 * <p>
 * The records are held in memory on the node that ran the discussion, as Slack
 * does: a follow-up that reaches another node, or arrives after a restart, is
 * routed as an ordinary message (an observer may answer it).
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class TeamsGroupDiscussions {

    private static final Logger LOGGER = Logger.getLogger(TeamsGroupDiscussions.class);

    static final Duration FOLLOW_UP_TTL = Duration.ofHours(24);
    static final int MAX_CONTEXT_CHARS = 500;

    static final String NOT_IN_A_CHANNEL = "Group discussions need a team channel, where every member gets a reply chain of its own. "
            + "Start it from a channel.";
    static final String START_FAILED = "⚠️ Sorry, I couldn't start the group discussion. Please try again.";

    /** A member post a follow-up can address. */
    public record FollowUp(String integrationName, String groupId, String agentId, TeamsGroupDiscussionListener listener) {

        /** What the member said, or {@code null} when it is gone. */
        public AgentContext context() {
            return listener.agentContext(agentId);
        }
    }

    private final IGroupConversationService groupConversationService;
    private final IAgentGroupStore groupStore;
    private final TeamsConnectorClient connector;
    private final TeamsMetrics metrics;
    private final Cache<String, FollowUp> followUps = Caffeine.newBuilder()
            .expireAfterWrite(FOLLOW_UP_TTL)
            .maximumSize(20_000)
            .build();

    @Inject
    public TeamsGroupDiscussions(IGroupConversationService groupConversationService, IAgentGroupStore groupStore, TeamsConnectorClient connector,
            TeamsMetrics metrics) {
        this.groupConversationService = groupConversationService;
        this.groupStore = groupStore;
        this.connector = connector;
        this.metrics = metrics != null ? metrics : TeamsMetrics.none();
    }

    /**
     * Starts the discussion of {@code groupId} on {@code question} and streams it
     * into the channel.
     *
     * @param channelId
     *            the channel, without {@code ;messageid=}
     * @param userRootId
     *            the root message of the reply chain the user asked in
     * @return whether it started; when not, the caller has nothing more to say (the
     *         reason was posted)
     */
    public boolean start(ChannelIntegrationConfiguration integration, String appId, String serviceUrl, String channelId, String userRootId,
                         String groupId, String question, String userId) {
        // The sink records the listener it belongs to, which exists only once it is
        // constructed: hence the holder.
        var holder = new TeamsGroupDiscussionListener[1];
        holder[0] = new TeamsGroupDiscussionListener(connector, integration, serviceUrl, channelId, userRootId,
                (root, agentId) -> followUps.put(key(appId, channelId, root), new FollowUp(integration.getName(), groupId, agentId, holder[0])));
        try {
            LOGGER.infof("[TEAMS] Starting group discussion %s in channel %s (question_len=%d)", sanitize(groupId), sanitize(channelId),
                    question.length());
            groupConversationService.startAndDiscussAsync(groupId, question, userId, holder[0]);
            metrics.activity(TeamsMetrics.GROUP_STARTED);
            return true;
        } catch (Exception e) {
            LOGGER.errorf(e, "[TEAMS] Could not start group discussion %s", sanitize(groupId));
            try {
                // Into the user's reply chain, like every other notice of the discussion.
                String conversation = userRootId == null ? channelId : channelId + ";messageid=" + userRootId;
                connector.sendText(integration, serviceUrl, conversation, userRootId, START_FAILED);
            } catch (RuntimeException again) {
                LOGGER.debugf("[TEAMS] The failure notice could not be posted either: %s", again.getMessage());
            }
            return false;
        }
    }

    /** The member post {@code rootMessageId} in this channel, if it is one. */
    public Optional<FollowUp> followUp(String appId, String channelId, String rootMessageId) {
        if (rootMessageId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(followUps.getIfPresent(key(appId, channelId, rootMessageId))).filter(f -> f.context() != null);
    }

    /**
     * Whether {@code agentId} is a member of the group as it is stored now. Unlike
     * {@link #followUp}, it holds on every node and after a restart.
     */
    public boolean isMember(String groupId, String agentId) {
        try {
            IResourceStore.IResourceId current = groupStore.getCurrentResourceId(groupId);
            AgentGroupConfiguration group = current == null ? null : groupStore.read(groupId, current.getVersion());
            return group != null && group.getMembers() != null
                    && group.getMembers().stream().anyMatch(m -> m != null && agentId.equals(m.agentId()));
        } catch (IResourceStore.ResourceNotFoundException e) {
            return false;
        } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
            LOGGER.warnf("[TEAMS] Could not read the members of group %s: %s", sanitize(groupId), sanitize(e.getMessage()));
            return false;
        }
    }

    /**
     * The message a member receives for a follow-up: the discussion's question, its
     * own contribution and the feedback it received (each cut to
     * {@link #MAX_CONTEXT_CHARS}), then the user's message.
     */
    static String followUpInput(AgentContext ctx, String userMessage) {
        var text = new StringBuilder("[Context: You previously participated in a group discussion]\n");
        text.append("Discussion question: \"").append(cut(ctx.groupQuestion())).append("\"\n");
        text.append("Your contribution: \"").append(cut(ctx.contribution())).append("\"\n");
        if (ctx.feedbackReceived() != null && !ctx.feedbackReceived().isEmpty()) {
            text.append("Peer feedback you received:\n").append(cut(ctx.feedbackReceived())).append('\n');
        }
        text.append("---\nUser follow-up question: ").append(userMessage);
        return text.toString();
    }

    static String cut(String text) {
        if (text == null) {
            return "";
        }
        return text.length() > MAX_CONTEXT_CHARS ? text.substring(0, MAX_CONTEXT_CHARS) + "..." : text;
    }

    static String key(String appId, String channelId, String rootMessageId) {
        return appId + "|" + channelId + "|" + rootMessageId;
    }
}
