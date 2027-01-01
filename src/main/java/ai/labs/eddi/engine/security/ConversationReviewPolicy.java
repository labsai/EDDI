/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.hitl.model.SampledAuditConfig;
import ai.labs.eddi.engine.hitl.oversight.OversightSettings;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.Optional;
import java.util.Set;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Decides which turns of somebody else's conversation the caller may read, with
 * an agent they maintain — see {@link AgentConfiguration.ConversationReview}.
 * <p>
 * Two conditions, both required:
 * <ol>
 * <li>the agent <em>version the turn ran on</em> had review enabled
 * ({@link #isStepReviewable}). Decided per turn, never by the version the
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
     * What the person chatting is told when a sample of the agent's tool calls is
     * put before people ({@code hitlConfig.oversight.sampledAudit}).
     */
    public static final String SAMPLED_AUDIT_NOTICE = "A sample of this agent's tool calls, including what was sent to the tools, "
            + "may be read by the people who maintain or oversee it.";

    /** As {@link #SAMPLED_AUDIT_NOTICE}, when samples hold the results too. */
    public static final String SAMPLED_AUDIT_WITH_RESULTS_NOTICE = "A sample of this agent's tool calls, including what was sent to the tools "
            + "and what they returned, may be read by the people who maintain or oversee it.";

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
     * What one agent version says about who reads its conversations.
     *
     * @param review
     *            its review setting, when review is enabled
     * @param samplingNotice
     *            what to tell the person chatting about sampled audit; null when
     *            the version samples nothing
     */
    private record VersionSettings(Optional<AgentConfiguration.ConversationReview> review, String samplingNotice) {
        static final VersionSettings NONE = new VersionSettings(Optional.empty(), null);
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
     * the person ever having been told.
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
                        samplingNotice(configuration.getHitlConfig()));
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
        return audit.effectiveIncludeResult() ? SAMPLED_AUDIT_WITH_RESULTS_NOTICE : SAMPLED_AUDIT_NOTICE;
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
        if (known == null) {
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
     * agent it ran on, and every one of them had review enabled. A turn that
     * records no version, or one whose configuration cannot be read, may not. Says
     * nothing about the caller — see {@link #maintains}.
     *
     * @param versions
     *            the versions the turn records (see {@code StepAgentVersions});
     *            empty when not known
     */
    public boolean isStepReviewable(String agentId, Set<Integer> versions) {
        return versions != null && !versions.isEmpty() && versions.stream().allMatch(version -> reviewOf(agentId, version).isPresent());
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
