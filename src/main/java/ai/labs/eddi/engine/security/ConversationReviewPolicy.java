/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.hitl.model.SampledAuditConfig;
import ai.labs.eddi.datastore.IResourceStore.IResourceId;
import ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.StepAgentVersions;
import ai.labs.eddi.engine.hitl.oversight.OversightSettings;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Decides which turns of somebody else's conversation the caller may read, with
 * an agent they maintain — see {@link AgentConfiguration.ConversationReview}.
 * <p>
 * Two conditions, both required:
 * <ol>
 * <li>the agent <em>version the turn ran on</em> had review enabled
 * ({@link #reviewableTurns}). Decided per turn, never by the version the
 * conversation or its descriptor names now: a conversation follows its agent
 * across compatible versions, so that version says nothing about earlier
 * turns;</li>
 * <li>the caller holds an authoring role ({@code eddi-admin} or
 * {@code eddi-editor}) and {@code EDIT} on the agent now — its owner, anybody
 * it was shared with at edit level, members of the team space it is filed in.
 * Losing either ends review access with it.</li>
 * </ol>
 */
@ApplicationScoped
public class ConversationReviewPolicy {

    private static final Logger LOGGER = Logger.getLogger(ConversationReviewPolicy.class);

    /** What the person chatting is told when the agent does not say more. */
    public static final String DEFAULT_NOTICE = "Conversations with this agent may be read by the people who maintain it, to improve it.";

    /**
     * What the person chatting is told when some of the agent's tool calls are put
     * before people ({@code hitlConfig.oversight.sampledAudit}): which calls, and
     * what of them.
     *
     * @param everyCall
     *            whether a rule keeps every call it matches (rate 1.0)
     * @param results
     *            whether samples hold what the tools returned
     */
    static String samplingNotice(boolean everyCall, boolean results) {
        return (everyCall ? "This agent's tool calls, up to every one of them, including " : "A sample of this agent's tool calls, including ")
                + (results ? "what was sent to the tools and what they returned, " : "what was sent to the tools, ")
                + "may be read by the people who maintain or oversee it.";
    }

    /** The newest versions {@link #mayHaveReviewableTurns} looks at. */
    static final int MAX_VERSIONS = 100;

    private final IAgentStore agentStore;
    private final ResourceAccessGuard accessGuard;
    private final SecurityIdentity identity;

    /**
     * For the deployment-wide sampling switch. Field-injected so the constructor
     * and its tests are unaffected; without it sampling counts as enabled.
     */
    @Inject
    OversightSettings oversightSettings;

    /**
     * Where the versions of a conversation's turns are read for
     * {@link #entirelyReviewable}. Field-injected and lazy for the same reason;
     * without it no conversation counts as entirely reviewable.
     */
    @Inject
    Instance<IConversationMemoryStore> conversationMemoryStoreInstance;

    /**
     * What one agent version says about who reads its conversations.
     *
     * @param review
     *            its review setting, when review is enabled
     * @param samplingNotice
     *            what to tell the person chatting about sampled audit; null when
     *            the version samples nothing
     * @param missing
     *            whether the version is not stored (any more)
     */
    private record VersionSettings(Optional<AgentConfiguration.ConversationReview> review, String samplingNotice, boolean missing) {
        static final VersionSettings NONE = new VersionSettings(Optional.empty(), null, false);
        static final VersionSettings MISSING = new VersionSettings(Optional.empty(), null, true);
    }

    /**
     * id:version → its settings. Versions are immutable, so this never goes stale.
     */
    private final Cache<String, VersionSettings> settingsByVersion = Caffeine.newBuilder()
            // After write, not after access: a conversation read often keeps an entry
            // hot for ever, and an id re-imported after a permanent delete would then
            // never be looked at again.
            .expireAfterWrite(Duration.ofMinutes(30)).maximumSize(10_000).build();

    @Inject
    public ConversationReviewPolicy(IAgentStore agentStore, ResourceAccessGuard accessGuard, SecurityIdentity identity) {
        this.agentStore = agentStore;
        this.accessGuard = accessGuard;
        this.identity = identity;
    }

    /**
     * The review setting of one agent version, when review is enabled on it.
     */
    public Optional<AgentConfiguration.ConversationReview> reviewOf(String agentId, Integer version) {
        VersionSettings known = lookup(agentId, version);
        // Unknown denies: nobody reads a conversation on the strength of a setting that
        // could not be read.
        return known == null ? Optional.empty() : known.review();
    }

    /**
     * The version's settings, or {@code null} when they could not be read.
     * <p>
     * A failure is not cached — Caffeine stores nothing for a {@code null} — so a
     * store that blinked does not turn review off for half an hour. It used to: the
     * notice vanished for every conversation started in that window, and once the
     * entry expired the maintainers could read those conversations anyway, without
     * the person ever having been told. A version the store answers does not exist
     * is no failure and is remembered, as {@link VersionSettings#MISSING}: it
     * denies review like a failure, and still shows the notice.
     */
    private VersionSettings lookup(String agentId, Integer version) {
        if (agentId == null || version == null) {
            return VersionSettings.NONE;
        }
        return settingsByVersion.get(agentId + ":" + version, key -> {
            try {
                AgentConfiguration configuration = agentStore.read(agentId, version);
                if (configuration == null) {
                    return VersionSettings.NONE;
                }
                AgentConfiguration.ConversationReview review = configuration.getConversationReview();
                return new VersionSettings(review != null && review.isEnabled() ? Optional.of(review) : Optional.empty(),
                        samplingNotice(configuration.getHitlConfig()), false);
            } catch (ResourceNotFoundException e) {
                LOGGER.warnf("Agent %s v%s is not stored any more; its turns are not open to review", sanitize(agentId), version);
                return VersionSettings.MISSING;
            } catch (Exception e) {
                LOGGER.warnf("Could not read agent %s v%s for its review setting: %s", sanitize(agentId), version, sanitize(e.getMessage()));
                return null;
            }
        });
    }

    private static String samplingNotice(AgentConfiguration.HitlConfig hitlConfig) {
        SampledAuditConfig audit = hitlConfig == null || hitlConfig.getOversight() == null ? null : hitlConfig.getOversight().getSampledAudit();
        boolean samples = audit != null && audit.getRules() != null
                && audit.getRules().stream().anyMatch(rule -> rule != null && rule.getRate() != null && rule.getRate() > 0.0);
        if (!samples) {
            return null;
        }
        boolean everyCall = audit.getRules().stream().anyMatch(rule -> rule != null && rule.getRate() != null && rule.getRate() >= 1.0);
        return samplingNotice(everyCall, audit.effectiveIncludeResult());
    }

    /**
     * The notice to show for this agent version: that its maintainers may read the
     * conversation, that a sample of its tool calls is read, both, or empty when
     * neither is configured.
     * <p>
     * When the setting cannot be read, the default notice: telling somebody their
     * conversation may be read when it will not be costs nothing, and the opposite
     * is the one mistake this notice exists to prevent.
     */
    public Optional<String> noticeFor(String agentId, Integer version) {
        VersionSettings known = lookup(agentId, version);
        if (known == null || known.missing()) {
            return Optional.of(DEFAULT_NOTICE);
        }
        String review = known.review().map(r -> r.getNotice() == null || r.getNotice().isBlank() ? DEFAULT_NOTICE : r.getNotice().trim())
                .orElse(null);
        String sampling = oversightSettings == null || oversightSettings.samplesEnabled() ? known.samplingNotice() : null;
        if (review == null || sampling == null) {
            return Optional.ofNullable(review == null ? sampling : review);
        }
        return Optional.of(review + " " + sampling);
    }

    /**
     * Whether a turn may be shown to a reviewer: it is known which versions of the
     * agent it belongs to (see {@link StepAgentVersions}), and every one of them
     * had review enabled. A turn that records no version, or one whose
     * configuration cannot be read, may not. Says nothing about the caller — see
     * {@link #maintains}.
     * <p>
     * The test is for one call over many turns: it asks for each version once, also
     * for one that cannot be read.
     */
    public Predicate<Set<Integer>> reviewableTurns(String agentId) {
        Map<Integer, Boolean> reviewed = new HashMap<>();
        return versions -> versions != null && !versions.isEmpty()
                && versions.stream().allMatch(version -> reviewed.computeIfAbsent(version, v -> reviewOf(agentId, v).isPresent()));
    }

    /**
     * Whether any turn with this agent can be open to review at all: one of its
     * versions has review enabled. Spares an agent without review the reading of
     * its conversations. {@code true} when that is not certain — a version could
     * not be read, or the agent has more than {@link #MAX_VERSIONS}; the turns then
     * decide.
     */
    public boolean mayHaveReviewableTurns(String agentId) {
        int current;
        try {
            IResourceId currentId = agentStore.getCurrentResourceId(agentId);
            if (currentId == null || currentId.getVersion() == null) {
                return true;
            }
            current = currentId.getVersion();
        } catch (ResourceNotFoundException | RuntimeException e) {
            return true;
        }
        for (int version = current; version >= 1; version--) {
            if (current - version >= MAX_VERSIONS) {
                return true;
            }
            VersionSettings known = lookup(agentId, version);
            if (known == null || known.review().isPresent()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Those of these conversations with one agent whose every turn is open to
     * review. What a conversation holds outside its turns — its properties, and
     * what is derived from them — does not say which turn it came from, so it may
     * reach the maintainers only for these. Says nothing about the caller. A
     * conversation that is gone, or cannot be read, is not among them.
     */
    public Set<String> entirelyReviewable(String agentId, Collection<String> conversationIds) {
        if (conversationIds.isEmpty() || conversationMemoryStoreInstance == null || !conversationMemoryStoreInstance.isResolvable()
                || !mayHaveReviewableTurns(agentId)) {
            return Set.of();
        }
        Map<String, List<Set<Integer>>> turns;
        try {
            turns = conversationMemoryStoreInstance.get().loadStepAgentVersions(conversationIds);
        } catch (ResourceStoreException | RuntimeException e) {
            LOGGER.warnf("Could not read which versions the conversations of agent %s ran on: %s", sanitize(agentId), sanitize(e.getMessage()));
            return Set.of();
        }
        Predicate<Set<Integer>> reviewable = reviewableTurns(agentId);
        Set<String> entirely = new HashSet<>();
        turns.forEach((conversationId, versions) -> {
            if (!versions.isEmpty() && versions.stream().allMatch(reviewable)) {
                entirely.add(conversationId);
            }
        });
        return entirely;
    }

    /**
     * Whether the caller maintains the agent now: holds an authoring role
     * ({@code eddi-admin} or {@code eddi-editor}) and, under workspace enforcement,
     * {@code EDIT} on the agent as well.
     * <p>
     * Without workspace enforcement every caller "holds" everything, including a
     * chat-only {@code eddi-user}. There, maintaining an agent means what it always
     * meant: being allowed to author agents at all.
     * <p>
     * Under enforcement the role is required too: a team space grants {@code EDIT}
     * to every member regardless of role, so without it a chat-only
     * {@code eddi-user}, viewer or approver filed in the space could read other
     * people's conversations with any review-enabled agent there.
     */
    public boolean maintains(String agentId) {
        boolean author = accessGuard.isAdmin() || (identity != null && identity.hasRole("eddi-editor"));
        if (!author) {
            return false;
        }
        if (!accessGuard.settings().isEnforcing()) {
            return true;
        }
        try {
            accessGuard.requireAccess(agentId, AccessLevel.EDIT, "agent");
            return true;
        } catch (ForbiddenException e) {
            return false;
        }
    }
}
