/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.ratings;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.RatingConfig;
import ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.InternalServerErrorException;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.Optional;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * The rating setting of one agent version — see {@link RatingConfig}. Mirrors
 * {@code ConversationReviewPolicy}: the decision is made against the agent
 * <em>version the conversation runs on</em>, read once per version and cached,
 * because versions are immutable.
 * <p>
 * A setting that could not be read is <em>not</em> cached, so a store that
 * blinked affects that one request rather than half an hour. Reads
 * ({@link #ratingConfigOf}) treat it as off; writes
 * ({@link #requireRatingConfig}) fail with a 500.
 */
@ApplicationScoped
public class ConversationRatingPolicy {

    private static final Logger LOGGER = Logger.getLogger(ConversationRatingPolicy.class);

    private final IAgentStore agentStore;

    /** id:version → enabled rating setting, or empty when off. */
    private final Cache<String, Optional<RatingConfig>> ratingByVersion = Caffeine.newBuilder()
            // After write, for the reason ConversationReviewPolicy gives: an id
            // re-imported after a permanent delete must be looked at again.
            .expireAfterWrite(Duration.ofMinutes(30)).maximumSize(10_000).build();

    @Inject
    public ConversationRatingPolicy(IAgentStore agentStore) {
        this.agentStore = agentStore;
    }

    /**
     * The rating setting of one agent version, when ratings are enabled on it;
     * empty when they are off, the version is unknown, or it could not be read.
     */
    public Optional<RatingConfig> ratingConfigOf(String agentId, Integer version) {
        try {
            return requireRatingConfig(agentId, version);
        } catch (InternalServerErrorException e) {
            return Optional.empty();
        }
    }

    /**
     * {@link #ratingConfigOf}, but a store that could not be read is reported: to a
     * write, "off" and "could not be read" are different answers.
     *
     * @throws InternalServerErrorException
     *             when the agent could not be read; nothing is cached then, so the
     *             next request reads the store again
     */
    public Optional<RatingConfig> requireRatingConfig(String agentId, Integer version) {
        if (agentId == null || version == null) {
            return Optional.empty();
        }
        String key = agentId + ":" + version;
        Optional<RatingConfig> known = ratingByVersion.getIfPresent(key);
        if (known != null) {
            return known;
        }
        Optional<RatingConfig> read;
        try {
            AgentConfiguration configuration = agentStore.read(agentId, version);
            RatingConfig rating = configuration == null ? null : configuration.getRatingConfig();
            read = rating != null && rating.isEnabled() ? Optional.of(rating) : Optional.empty();
        } catch (ResourceNotFoundException e) {
            LOGGER.debugf("Agent %s v%s is gone; it takes no ratings", sanitize(agentId), version);
            return Optional.empty();
        } catch (Exception e) {
            LOGGER.warnf("Could not read agent %s v%s for its rating setting: %s", sanitize(agentId), version, sanitize(e.getMessage()));
            throw new InternalServerErrorException("Could not load the agent's rating setting");
        }
        ratingByVersion.put(key, read);
        return read;
    }
}
