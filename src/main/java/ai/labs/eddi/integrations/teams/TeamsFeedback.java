/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import ai.labs.eddi.configs.agents.model.AgentConfiguration.RatingConfig;
import ai.labs.eddi.engine.gdpr.ProcessingRestrictedException;
import ai.labs.eddi.engine.api.IRestConversationRating.RatingRequest;
import ai.labs.eddi.engine.memory.ConversationMemoryTail;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.ratings.ConversationRatingWriter;
import ai.labs.eddi.engine.ratings.RatingLimits;
import ai.labs.eddi.engine.ratings.model.ConversationRating;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.integrations.teams.TeamsActivityHandler.Activity;
import ai.labs.eddi.integrations.teams.feedback.ITeamsReplyStore;
import ai.labs.eddi.integrations.teams.feedback.ITeamsReplyStore.TeamsReply;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * The Teams AI-app features of a reply: the "AI generated" label, and the
 * thumbs up/down feedback buttons, whose clicks are filed as reply ratings
 * through {@link ConversationRatingWriter} — checked exactly as a rating from
 * the Chat UI is.
 * <ul>
 * <li>Feedback buttons appear only when the agent version that answered takes
 * reply ratings ({@code ratingConfig.messageRating.enabled}); the agent
 * designer decides, not the channel. The label follows the integration's
 * {@code aiLabel} (default on).</li>
 * <li>A click counts only from the conversation's owner. In a channel or group
 * chat anyone can click any message's buttons; a click from someone else is
 * dropped and counted.</li>
 * <li>The feedback text becomes the rating's comment when the agent accepts
 * comments, cut to its length limit; otherwise the score is stored without
 * it.</li>
 * </ul>
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class TeamsFeedback {

    private static final Logger LOGGER = Logger.getLogger(TeamsFeedback.class);

    /** The invoke a feedback click sends. */
    public static final String INVOKE_NAME = "message/submitAction";
    static final String ACTION_FEEDBACK = "feedback";

    /**
     * How long a reply stays ratable from Teams when its agent sets no rating
     * window ({@code ratingWindowHours} 0): the row has to expire some time.
     */
    static final Duration UNLIMITED_WINDOW_CAP = Duration.ofDays(30);

    /**
     * How a reply is to be posted. {@code stepIndex} is the step the reply is, as
     * the rating endpoints count it; -1 when there are no feedback buttons.
     */
    public record ReplyOptions(boolean aiLabel, boolean feedback, int ratingWindowHours, int stepIndex) {
        public static final ReplyOptions PLAIN = new ReplyOptions(false, false, 0, -1);
    }

    private final ConversationRatingWriter ratings;
    private final ITeamsReplyStore replies;
    private final IConversationMemoryStore memoryStore;
    private final ObjectMapper objectMapper;
    private final TeamsMetrics metrics;
    private final Clock clock;

    @Inject
    public TeamsFeedback(ConversationRatingWriter ratings, ITeamsReplyStore replies, IConversationMemoryStore memoryStore,
            ObjectMapper objectMapper, TeamsMetrics metrics) {
        this(ratings, replies, memoryStore, objectMapper, metrics, Clock.systemUTC());
    }

    TeamsFeedback(ConversationRatingWriter ratings, ITeamsReplyStore replies, IConversationMemoryStore memoryStore, ObjectMapper objectMapper,
            TeamsMetrics metrics, Clock clock) {
        this.ratings = ratings;
        this.replies = replies;
        this.memoryStore = memoryStore;
        this.objectMapper = objectMapper;
        this.metrics = metrics != null ? metrics : TeamsMetrics.none();
        this.clock = clock;
    }

    /**
     * The options for an agent's answer, from the integration and the agent version
     * that gave it. Feedback buttons are offered only when that version takes reply
     * ratings and the reply's step is known (see {@link #stepIndexOf}).
     */
    public ReplyOptions optionsFor(ChannelIntegrationConfiguration integration, String eddiConversationId,
                                   SimpleConversationMemorySnapshot snapshot) {
        boolean aiLabel = TeamsChannelType.aiLabel(integration.getPlatformConfig());
        Optional<RatingConfig> config = snapshot == null
                ? Optional.empty()
                : ratings.ratingConfigOf(snapshot.getAgentId(), snapshot.getAgentVersion());
        int window = config.map(RatingConfig::getRatingWindowHours).orElse(0);
        if (!config.map(RatingConfig::isMessageRatingEnabled).orElse(false)) {
            return new ReplyOptions(aiLabel, false, window, -1);
        }
        int stepIndex = stepIndexOf(eddiConversationId, snapshot);
        return new ReplyOptions(aiLabel, stepIndex >= 0, window, stepIndex);
    }

    /**
     * The step the turn's reply is: the conversation's last output, read right
     * after the turn and before the reply is posted — and only if that output is
     * the turn's own. The turn's snapshot holds just its own step, so its position
     * is not in it; another turn that was stored in between (a second message, the
     * Chat UI) makes the last output a different one, and then the step is unknown
     * (-1) and the reply gets no buttons, rather than buttons that rate a different
     * reply. Two turns with the same input and the same answer cannot be told
     * apart; rating either rates the same words.
     */
    int stepIndexOf(String eddiConversationId, SimpleConversationMemorySnapshot snapshot) {
        if (eddiConversationId == null || snapshot == null || snapshot.getConversationOutputs() == null
                || snapshot.getConversationOutputs().isEmpty()) {
            return -1;
        }
        try {
            ConversationMemoryTail tail = memoryStore.loadConversationMemoryTail(eddiConversationId);
            if (tail == null || tail.outputCount() < 1) {
                return -1;
            }
            List<ConversationOutput> stored = tail.snapshot().getConversationOutputs();
            ConversationOutput last = stored == null || stored.isEmpty() ? null : stored.getLast();
            return sameTurn(snapshot.getConversationOutputs().getLast(), last) ? tail.outputCount() - 1 : -1;
        } catch (Exception e) {
            LOGGER.warnf("[TEAMS] Could not read conversation %s for feedback buttons: %s", sanitize(eddiConversationId), e.getMessage());
            return -1;
        }
    }

    /**
     * Whether a stored output is the one a turn's snapshot shows. The snapshot
     * holds a filtered copy (input, actions, output, quick replies, plus a derived
     * finish reason), and its values may still be the objects the pipeline wrote
     * where the stored ones were read back as maps; so the keys both have are
     * compared as JSON, and at least one must be there.
     */
    boolean sameTurn(ConversationOutput shown, ConversationOutput stored) {
        if (shown == null || stored == null) {
            return false;
        }
        int compared = 0;
        for (Map.Entry<String, Object> entry : shown.entrySet()) {
            if (!stored.containsKey(entry.getKey())) {
                continue;
            }
            if (!objectMapper.valueToTree(entry.getValue()).equals(objectMapper.valueToTree(stored.get(entry.getKey())))) {
                return false;
            }
            compared++;
        }
        return compared > 0;
    }

    /**
     * Remembers which step a posted message carried
     * ({@link ReplyOptions#stepIndex}, bound before the message was posted).
     * Nothing is stored when the message has no id; its buttons then simply do
     * nothing.
     */
    void remember(String appId, Activity activity, String messageId, String eddiConversationId, String userId, ReplyOptions options) {
        if (!options.feedback() || options.stepIndex() < 0 || messageId == null || eddiConversationId == null || userId == null) {
            return;
        }
        int stepIndex = options.stepIndex();
        try {
            Duration window = options.ratingWindowHours() > 0 ? Duration.ofHours(options.ratingWindowHours()) : UNLIMITED_WINDOW_CAP;
            replies.put(new TeamsReply(appId, activity.baseConversationId(), messageId, eddiConversationId, stepIndex, userId,
                    clock.instant().plus(window)));
        } catch (Exception e) {
            LOGGER.warnf("[TEAMS] Could not remember reply %s for feedback: %s", sanitize(messageId), e.getMessage());
        }
    }

    /**
     * Files a feedback click as a rating of the reply it was on. Every refusal is a
     * log line and a counter; the click itself has already been answered.
     */
    void handleFeedback(String appId, String tenantId, Activity activity) {
        JsonNode value = activity.raw().path("value");
        if (!ACTION_FEEDBACK.equals(text(value, "actionName"))) {
            return;
        }
        JsonNode actionValue = value.path("actionValue");
        String reaction = text(actionValue, "reaction");
        Integer score = "like".equals(reaction) ? Integer.valueOf(1) : "dislike".equals(reaction) ? Integer.valueOf(0) : null;
        String messageId = text(activity.raw(), "replyToId");
        if (score == null || messageId == null || !TeamsChannelType.isGuid(activity.fromAadObjectId())) {
            metrics.activity(TeamsMetrics.FEEDBACK_INVALID);
            return;
        }
        Optional<TeamsReply> reply = replies.find(appId, activity.baseConversationId(), messageId);
        if (reply.isEmpty()) {
            LOGGER.debugf("[TEAMS] Feedback on message %s, which carried no ratable reply (or its window closed)", sanitize(messageId));
            metrics.activity(TeamsMetrics.FEEDBACK_UNKNOWN_MESSAGE);
            return;
        }
        String clicker = TeamsUserIdentity.eddiUserId(appId, tenantId, activity.fromAadObjectId());
        TeamsReply rated = reply.get();
        // The row names who the reply was for; the descriptor is asked as well, so a
        // conversation that changed hands (or was erased) is not rated in the old
        // owner's name.
        if (!clicker.equals(rated.userId()) || !ratings.ownerOf(rated.eddiConversationId()).map(clicker::equals).orElse(false)) {
            LOGGER.debugf("[TEAMS] Feedback on message %s from someone other than the conversation's owner — ignoring", sanitize(messageId));
            metrics.activity(TeamsMetrics.FEEDBACK_NOT_OWNER);
            return;
        }
        try {
            String comment = commentFor(rated.eddiConversationId(), feedbackText(text(actionValue, "feedback")));
            ConversationRating stored = ratings.rate(clicker, rated.eddiConversationId(), rated.stepIndex(),
                    new RatingRequest(score, List.of(), comment, TeamsChannelType.ID));
            LOGGER.debugf("[TEAMS] Feedback on message %s stored as rating %s", sanitize(messageId), sanitize(stored.id()));
            metrics.activity(TeamsMetrics.FEEDBACK_RECORDED);
        } catch (WebApplicationException | ProcessingRestrictedException e) {
            // Ratings switched off since, the window closed, the step gone, or the
            // user's processing restricted: the same refusals the REST endpoint gives.
            LOGGER.infof("[TEAMS] Feedback on message %s was not stored: %s", sanitize(messageId), sanitize(e.getMessage()));
            metrics.activity(TeamsMetrics.FEEDBACK_REFUSED);
        }
    }

    /**
     * The comment to store: the feedback text when the agent takes comments, cut to
     * its limit; null otherwise, so the score is still stored.
     */
    private String commentFor(String eddiConversationId, String feedbackText) {
        String comment = ConversationRatingWriter.sanitizeComment(feedbackText);
        if (comment == null) {
            return null;
        }
        Optional<RatingConfig> config = ratings.ratingConfigOf(eddiConversationId);
        if (config.isEmpty() || !config.get().isCommentEnabled()) {
            return null;
        }
        int max = RatingLimits.commentMaxLength(config.get());
        if (comment.codePointCount(0, comment.length()) <= max) {
            return comment;
        }
        return comment.substring(0, comment.offsetByCodePoints(0, max));
    }

    /**
     * The text of {@code actionValue.feedback}: Teams sends a JSON string
     * ({@code {"feedbackText":"…"}}); a plain string is taken as it is.
     */
    String feedbackText(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.startsWith("{")) {
            try {
                JsonNode node = objectMapper.readTree(trimmed);
                return node != null && node.isObject() ? text(node, "feedbackText") : null;
            } catch (IOException e) {
                return trimmed;
            }
        }
        return trimmed;
    }

    /** The "AI generated" entity of a message. */
    static Map<String, Object> aiGeneratedEntity() {
        return Map.of("type", "https://schema.org/Message", "@type", "Message", "@context", "https://schema.org", "@id", "",
                "additionalType", List.of("AIGeneratedContent"));
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value != null && value.isTextual() && !value.asText().isBlank() ? value.asText() : null;
    }
}
