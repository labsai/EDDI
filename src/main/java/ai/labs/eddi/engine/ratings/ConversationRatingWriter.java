/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.ratings;

import ai.labs.eddi.configs.agents.model.AgentConfiguration.RatingConfig;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.RatingConfig.Scale;
import ai.labs.eddi.datastore.IResourceStore.IResourceId;
import ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.engine.api.IRestConversationRating.RatingRequest;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.engine.gdpr.ProcessingRestrictedException;
import ai.labs.eddi.engine.gdpr.ProcessingRestrictionUnavailableException;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.descriptor.ConversationDescriptorMemo;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.descriptor.model.ConversationDescriptor;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.ratings.model.ConversationRating;
import ai.labs.eddi.engine.ratings.rest.RatingErrors;
import ai.labs.eddi.utils.RestUtilities;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.WebApplicationException;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Writes a rating once it is settled <em>who</em> gives it: everything a rating
 * is checked for after that — the conversation is live, its agent version takes
 * this kind of rating, the rating window is open, a reply rating names a step
 * with an agent reply, the score, tags and comment are valid, the rater's
 * processing is not restricted — and then the store, the metrics and the alert
 * hook.
 * <p>
 * Two callers decide the "who" differently: the REST resource from the
 * signed-in identity, a chat channel (Teams feedback buttons) from the
 * platform's verified user. Both end here, so a rating is checked the same way
 * whichever way it came in.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class ConversationRatingWriter {

    private static final Logger LOGGER = Logger.getLogger(ConversationRatingWriter.class);

    /** The channels a rating may name; anything else is stored as {@code other}. */
    public static final Set<String> KNOWN_CHANNELS = Set.of("chat-ui", "manager", "api", "mcp", "slack", "teams", "other");
    public static final String DEFAULT_CHANNEL = "api";
    public static final String OTHER_CHANNEL = "other";

    private final IConversationDescriptorStore descriptorStore;
    private final Instance<ConversationDescriptorMemo> descriptorMemo;
    private final IConversationMemoryStore memoryStore;
    private final ConversationRatingPolicy ratingPolicy;
    private final IConversationRatingStore ratingStore;
    private final GdprComplianceService gdprComplianceService;
    private final ConversationRatingMetrics metrics;
    private final Clock clock;

    /**
     * The alert hook for ratings, observed by {@code AlertDispatcher} (which only
     * enqueues). Field-injected; {@code null} in unit tests that build the writer
     * by hand.
     */
    @Inject
    Event<ConversationRatingSaved> ratingSaved;

    @Inject
    public ConversationRatingWriter(IConversationDescriptorStore descriptorStore, Instance<ConversationDescriptorMemo> descriptorMemo,
            IConversationMemoryStore memoryStore, ConversationRatingPolicy ratingPolicy, IConversationRatingStore ratingStore,
            GdprComplianceService gdprComplianceService, ConversationRatingMetrics metrics) {
        this(descriptorStore, descriptorMemo, memoryStore, ratingPolicy, ratingStore, gdprComplianceService, metrics, Clock.systemUTC());
    }

    /** Test seam: a fixed clock for the rating window. */
    public ConversationRatingWriter(IConversationDescriptorStore descriptorStore, Instance<ConversationDescriptorMemo> descriptorMemo,
            IConversationMemoryStore memoryStore, ConversationRatingPolicy ratingPolicy, IConversationRatingStore ratingStore,
            GdprComplianceService gdprComplianceService, ConversationRatingMetrics metrics, Clock clock) {
        this.descriptorStore = descriptorStore;
        this.descriptorMemo = descriptorMemo;
        this.memoryStore = memoryStore;
        this.ratingPolicy = ratingPolicy;
        this.ratingStore = ratingStore;
        this.gdprComplianceService = gdprComplianceService;
        this.metrics = metrics;
        this.clock = clock;
    }

    /**
     * Stores the rating {@code owner} gives. The caller has established that
     * {@code owner} is the conversation's owner and that the request is theirs.
     *
     * @return the stored rating, with its triage fields
     * @throws WebApplicationException
     *             a {@link RatingErrors} status for every refusal, and a 500 when
     *             the checks before the store could not be made. Any other
     *             exception but those of the processing restriction comes from the
     *             store itself, so only then may the rating have been written
     */
    public ConversationRating rate(String owner, String conversationId, int stepIndex, RatingRequest request) {
        ConversationRating rating;
        try {
            rating = checked(owner, conversationId, stepIndex, request);
        } catch (WebApplicationException | ProcessingRestrictedException | ProcessingRestrictionUnavailableException e) {
            throw e;
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not check a rating of conversation %s: %s", sanitize(conversationId), sanitize(e.toString()));
            throw new InternalServerErrorException("Could not check the rating", e);
        }
        ConversationRating stored = ratingStore.upsert(rating);
        metrics.recordRating(stored);
        announce(stored);
        return stored;
    }

    /** Everything before the store: the rating to write, or the refusal. */
    private ConversationRating checked(String owner, String conversationId, int stepIndex, RatingRequest request) {
        if (gdprComplianceService.isProcessingRestricted(owner)) {
            throw new ProcessingRestrictedException("Processing is restricted for this user (GDPR Art. 18)");
        }

        // Which conversation, on which agent version.
        ConversationDescriptor descriptor = liveDescriptor(conversationId);
        ConversationMemorySnapshot snapshot = loadSnapshot(conversationId);
        String agentId = snapshot != null && snapshot.getAgentId() != null ? snapshot.getAgentId() : agentIdOf(descriptor);
        Integer agentVersion = snapshot != null && snapshot.getAgentVersion() != null ? snapshot.getAgentVersion() : agentVersionOf(descriptor);

        // Whether that version takes this rating, and whether it is too late.
        boolean conversationRating = stepIndex == ConversationRating.CONVERSATION_STEP_INDEX;
        RatingConfig config = ratingPolicy.requireRatingConfig(agentId, agentVersion)
                .orElseThrow(() -> RatingErrors.conflict(RatingErrors.RATING_DISABLED, "Ratings are not enabled for this agent"));
        if (conversationRating ? !config.isConversationRatingEnabled() : !config.isMessageRatingEnabled()) {
            throw RatingErrors.conflict(RatingErrors.RATING_DISABLED,
                    conversationRating ? "This agent does not ask for conversation ratings" : "This agent does not ask for reply ratings");
        }
        requireWithinWindow(config, descriptor);
        if (!conversationRating) {
            requireAgentOutput(snapshot, stepIndex);
        }

        // What: score, tags, comment.
        if (request == null) {
            throw RatingErrors.badRequest(RatingErrors.INVALID_SCORE, "A rating needs a body with a score");
        }
        Scale scale = conversationRating ? config.getScale() : Scale.THUMBS;
        if (!RatingScales.isValid(scale, request.score())) {
            throw RatingErrors.badRequest(RatingErrors.INVALID_SCORE,
                    scale == Scale.THUMBS ? "score must be 0 (down) or 1 (up)" : "score must be between 1 and 5");
        }
        List<String> tags = validTags(config, request.tags());
        String comment = validComment(config, request.comment());

        return new ConversationRating(null, conversationId, stepIndex, agentId, agentVersion,
                environmentOf(snapshot, descriptor), channelOf(request.channel()), owner, scale, request.score(),
                RatingScales.normalize(scale, request.score()), tags, comment, null, null);
    }

    /**
     * The owner a live conversation's descriptor records; empty when the
     * conversation is gone or names nobody.
     *
     * @throws InternalServerErrorException
     *             when the descriptor could not be read
     */
    public Optional<String> ownerOf(String conversationId) {
        try {
            ConversationDescriptor descriptor = liveDescriptor(conversationId);
            String owner = descriptor.getUserId();
            return owner == null || owner.isBlank() ? Optional.empty() : Optional.of(owner);
        } catch (InternalServerErrorException e) {
            throw e;
        } catch (WebApplicationException e) {
            return Optional.empty();
        }
    }

    /**
     * The rating setting of the version this conversation runs on — resolved the
     * same way {@link #rate} resolves it, so a client never shows a control whose
     * write would be refused. Empty when that version takes no ratings, or when the
     * conversation can no longer be resolved.
     */
    public Optional<RatingConfig> ratingConfigOf(String conversationId) {
        try {
            return requireRatingConfigOf(conversationId);
        } catch (InternalServerErrorException e) {
            return Optional.empty();
        }
    }

    /**
     * {@link #ratingConfigOf(String)}, but a store that could not be read is
     * reported rather than taken for "no ratings".
     *
     * @throws InternalServerErrorException
     *             when the conversation or its agent could not be read
     */
    public Optional<RatingConfig> requireRatingConfigOf(String conversationId) {
        try {
            ConversationDescriptor descriptor = liveDescriptor(conversationId);
            ConversationMemorySnapshot snapshot = loadSnapshot(conversationId);
            String agentId = snapshot != null && snapshot.getAgentId() != null ? snapshot.getAgentId() : agentIdOf(descriptor);
            Integer agentVersion = snapshot != null && snapshot.getAgentVersion() != null
                    ? snapshot.getAgentVersion()
                    : agentVersionOf(descriptor);
            return ratingPolicy.requireRatingConfig(agentId, agentVersion);
        } catch (InternalServerErrorException e) {
            throw e;
        } catch (WebApplicationException e) {
            return Optional.empty();
        }
    }

    /**
     * The rating setting of one agent version — for a channel deciding, right after
     * a turn, whether to offer reply ratings on it.
     */
    public Optional<RatingConfig> ratingConfigOf(String agentId, Integer agentVersion) {
        return ratingPolicy.ratingConfigOf(agentId, agentVersion);
    }

    /** Tells the alert hook; a failure there never fails the rating. */
    private void announce(ConversationRating stored) {
        Event<ConversationRatingSaved> event = ratingSaved;
        if (event == null) {
            return;
        }
        try {
            event.fire(new ConversationRatingSaved(stored));
        } catch (RuntimeException e) {
            LOGGER.debugf("Alert hook for rating %s failed: %s", sanitize(stored.id()), e.getMessage());
        }
    }

    private ConversationDescriptor liveDescriptor(String conversationId) {
        ConversationDescriptorMemo.Resolved resolved;
        try {
            resolved = ConversationDescriptorMemo.resolve(descriptorStore, descriptorMemo, conversationId);
        } catch (ResourceStoreException e) {
            LOGGER.warnf("Could not load the descriptor of conversation %s for a rating: %s", sanitize(conversationId),
                    sanitize(e.getMessage()));
            throw new InternalServerErrorException("Could not load the conversation");
        }
        if (resolved.descriptor() == null || resolved.archived()) {
            // A deleted conversation takes no new ratings; existing ones stay readable.
            throw RatingErrors.notFound(RatingErrors.CONVERSATION_NOT_FOUND, "Conversation not found");
        }
        return resolved.descriptor();
    }

    private ConversationMemorySnapshot loadSnapshot(String conversationId) {
        try {
            return memoryStore.loadConversationMemorySnapshot(conversationId);
        } catch (ResourceNotFoundException e) {
            // Purged memory with a surviving descriptor: the descriptor still names the
            // agent; a reply rating then finds no step and is refused.
            return null;
        } catch (ResourceStoreException e) {
            LOGGER.warnf("Could not load conversation %s for a rating: %s", sanitize(conversationId), sanitize(e.getMessage()));
            throw new InternalServerErrorException("Could not load the conversation");
        }
    }

    private void requireWithinWindow(RatingConfig config, ConversationDescriptor descriptor) {
        int hours = config.getRatingWindowHours();
        if (hours <= 0 || descriptor.getLastModifiedOn() == null) {
            return;
        }
        Instant closes = descriptor.getLastModifiedOn().toInstant().plus(Duration.ofHours(hours));
        if (clock.instant().isAfter(closes)) {
            throw RatingErrors.conflict(RatingErrors.RATING_WINDOW_CLOSED, "This conversation can no longer be rated");
        }
    }

    private static void requireAgentOutput(ConversationMemorySnapshot snapshot, int stepIndex) {
        List<ConversationOutput> outputs = snapshot == null ? null : snapshot.getConversationOutputs();
        if (outputs == null || stepIndex >= outputs.size() || !hasOutput(outputs.get(stepIndex))) {
            throw RatingErrors.badRequest(RatingErrors.INVALID_STEP, "Step " + stepIndex + " holds no agent reply");
        }
    }

    private static boolean hasOutput(Map<String, Object> output) {
        Object value = output == null ? null : output.get("output");
        if (value instanceof Collection<?> collection) {
            return !collection.isEmpty();
        }
        if (value instanceof CharSequence text) {
            return !text.toString().isBlank();
        }
        return value != null;
    }

    private static List<String> validTags(RatingConfig config, List<String> requested) {
        if (requested == null || requested.isEmpty()) {
            return List.of();
        }
        List<String> allowed = config.getReasonTags() == null ? List.of() : config.getReasonTags();
        Set<String> tags = new LinkedHashSet<>();
        for (String tag : requested) {
            if (tag == null || !allowed.contains(tag)) {
                throw RatingErrors.badRequest(RatingErrors.INVALID_TAG,
                        allowed.isEmpty() ? "This agent defines no reason tags" : "Unknown reason tag; allowed are " + allowed);
            }
            tags.add(tag);
        }
        return List.copyOf(tags);
    }

    private static String validComment(RatingConfig config, String requested) {
        String comment = sanitizeComment(requested);
        if (comment == null) {
            return null;
        }
        if (!config.isCommentEnabled()) {
            throw RatingErrors.badRequest(RatingErrors.COMMENT_NOT_ALLOWED, "This agent does not accept comments");
        }
        int max = RatingLimits.commentMaxLength(config);
        if (comment.codePointCount(0, comment.length()) > max) {
            throw RatingErrors.badRequest(RatingErrors.COMMENT_TOO_LONG, "The comment may be at most " + max + " characters");
        }
        return comment;
    }

    /**
     * Trims the comment and drops control characters other than line breaks and
     * tabs (a NUL cannot even be stored in PostgreSQL); blank becomes null. The
     * comment stays plain text — clients render it escaped.
     */
    public static String sanitizeComment(String comment) {
        if (comment == null) {
            return null;
        }
        StringBuilder cleaned = new StringBuilder(comment.length());
        comment.codePoints().filter(cp -> cp == '\n' || cp == '\r' || cp == '\t' || !Character.isISOControl(cp))
                .forEach(cleaned::appendCodePoint);
        String trimmed = cleaned.toString().strip();
        return trimmed.isEmpty() ? null : trimmed;
    }

    public static String channelOf(String requested) {
        if (requested == null || requested.isBlank()) {
            return DEFAULT_CHANNEL;
        }
        String channel = requested.trim().toLowerCase(Locale.ROOT);
        return KNOWN_CHANNELS.contains(channel) ? channel : OTHER_CHANNEL;
    }

    private static String environmentOf(ConversationMemorySnapshot snapshot, ConversationDescriptor descriptor) {
        if (snapshot != null && snapshot.getEnvironment() != null) {
            return snapshot.getEnvironment().name();
        }
        return descriptor.getEnvironment() == null ? null : descriptor.getEnvironment().name();
    }

    private static String agentIdOf(ConversationDescriptor descriptor) {
        IResourceId id = resourceIdOf(descriptor);
        return id == null ? null : id.getId();
    }

    private static Integer agentVersionOf(ConversationDescriptor descriptor) {
        IResourceId id = resourceIdOf(descriptor);
        return id == null ? null : id.getVersion();
    }

    private static IResourceId resourceIdOf(ConversationDescriptor descriptor) {
        if (descriptor == null || descriptor.getAgentResource() == null) {
            return null;
        }
        try {
            return RestUtilities.extractResourceId(descriptor.getAgentResource());
        } catch (RuntimeException e) {
            return null;
        }
    }

}
