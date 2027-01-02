/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.channels;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.ChannelConnector;
import ai.labs.eddi.configs.channels.ChannelIntegrationsChanged;
import ai.labs.eddi.configs.channels.IChannelIntegrationStore;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.channels.model.WebhookChannelSettings;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.migration.LegacyConnectorApprovals;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDescriptorStore;
import ai.labs.eddi.engine.api.IDeploymentStatusReader;
import ai.labs.eddi.engine.caching.CacheFactory;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.model.AgentDeploymentStatus;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.integrations.slack.SlackConfig;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultHostAllowlist;
import ai.labs.eddi.secrets.model.SecretReference;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.*;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.LongSupplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;
import static ai.labs.eddi.utils.RestUtilities.extractResourceId;

/**
 * Target router for channel integrations. Resolves incoming channel messages to
 * the correct {@link ChannelTarget} based on configured trigger keywords
 * (colon-required syntax: {@code keyword: message}).
 * <p>
 * Platform-agnostic: signing-secret aggregation and target resolution are keyed
 * by {@code channelType} so multiple platform adapters can coexist. Currently
 * {@code slack}, {@code webhook} and {@code email} are registered (see
 * {@link ChannelTypeRegistry}, one {@link ChannelTypeDescriptor} per type);
 * only Slack also has legacy {@code ChannelConnector} entries.
 * Platform-specific adapters provide their own webhook and event-handler
 * classes.
 * <p>
 * <b>Fallback rule:</b> If any {@code ChannelIntegrationConfiguration} matches
 * a channelType + channelId pair, ALL legacy {@code ChannelConnector} entries
 * for that same type + channel are ignored. Legacy entries only activate for
 * channels with zero new-style coverage of the same type.
 *
 * @since 6.1.0
 */
@ApplicationScoped
public class ChannelTargetRouter {

    private static final Logger LOGGER = Logger.getLogger(ChannelTargetRouter.class);
    private static final long REFRESH_INTERVAL_MS = 60_000; // 1 minute
    /**
     * How soon a refresh that could not read everything is tried again. Doubles
     * with every such refresh in a row, up to {@link #REFRESH_INTERVAL_MS}: a store
     * that is down is not asked again by every inbound message, and one document
     * that stays unreadable ends up at the ordinary pace.
     */
    static final long RETRY_INCOMPLETE_MS = 5_000;
    /**
     * How long an integration or legacy connector that cannot be read stays in use
     * as it was last read. Past it, it is dropped: while the read fails nothing
     * tells whether it was deleted or changed meanwhile.
     */
    static final long KEEP_UNREAD_MS = 15 * 60_000;
    private static final String CHANNEL_TYPE_SLACK = "slack";
    private static final String CHANNEL_TYPE_WEBHOOK = "webhook";
    private static final String KEY_BOT_TOKEN = "botToken";
    private static final String KEY_SIGNING_SECRET = "signingSecret";

    /**
     * The only platform settings whose {@code ${vault:...}} references the router
     * resolves. Everything else in {@code platformConfig} is configuration or
     * content (a webhook's {@code inputTemplate} becomes conversation input), and
     * expanding a reference there would hand the plaintext of any secret the editor
     * can name to whoever reads that conversation.
     */
    static final Set<String> CREDENTIAL_KEYS = Set.of(KEY_BOT_TOKEN, KEY_SIGNING_SECRET);

    /**
     * Where a Slack bot token is sent — checked against the secret's allowedHosts.
     * The same bean the Slack client sends through, so the destination that is
     * judged is the destination that is called ({@code eddi.slack.api-base-url}).
     */
    private final SlackConfig slackConfig;

    private final IChannelIntegrationStore channelStore;
    private final IDocumentDescriptorStore descriptorStore;
    private final IDeploymentStatusReader agentAdmin;
    private final IAgentStore agentStore;
    private final SecretResolver secretResolver;
    private final VaultHostAllowlist vaultHostAllowlist;
    private final ChannelTypeRegistry channelTypes;

    // ─── Cached state (atomic reference swap) ──────────────────────────────────

    /**
     * channelType:channelId → deep-copied ChannelIntegrationConfiguration with
     * resolved secrets. These cached instances may be returned by router methods
     * (e.g., {@link #getIntegration}) and must be treated as sensitive internal
     * data that must not be logged or serialized. The REST layer reads from the
     * store directly and returns vault references instead.
     */
    private volatile Map<String, ChannelIntegrationConfiguration> integrationMap = Map.of();

    /**
     * Channel type → its distinct indexed integrations, ordered by their lowest
     * routing key. An integration indexed under several keys (a channel and an
     * application id) appears once here, so the scans that look for "the
     * integration with this name / secret / approval channel" see it once and do
     * not mistake it for two integrations.
     */
    private volatile TypeIndex integrationsByType = new TypeIndex(Map.of(), Map.of());

    /**
     * Each indexed integration (the router's own copy, by identity) → the resource
     * id of the channel integration it was loaded from. Lets an access check name
     * the descriptor behind an integration that was resolved by name. Swapped just
     * before {@link #integrationMap}, so a copy from a newer snapshot is never
     * reported without its id; a copy from an older snapshot may be, and then
     * {@link #resourceIdOf} answers empty, which callers treat as "not allowed".
     */
    private volatile Map<ChannelIntegrationConfiguration, String> resourceIds = Map.of();

    /**
     * The per-type view of one {@link #integrationMap} snapshot. Derived from the
     * map it was built from (and rebuilt when that map is swapped), so the two can
     * never disagree.
     */
    private record TypeIndex(Map<String, ChannelIntegrationConfiguration> source,
            Map<String, List<ChannelIntegrationConfiguration>> byType) {
    }

    /** Signing secrets per channel type (from both new + legacy configs). */
    private volatile Map<String, Set<String>> signingSecretsByType = Map.of();

    /** Legacy channelId → LegacyTarget for backward compat. */
    private volatile Map<String, LegacyTarget> legacyMap = Map.of();

    /**
     * Slack channels that the legacy connectors of several serving agents name and
     * none of them served before: nobody is served there, and the channel counts as
     * owned, so no event of it is routed by another app's signature either.
     */
    private volatile Set<String> contestedLegacyChannels = Set.of();

    /**
     * Collisions already logged, so a lasting one is one line, not one a minute.
     */
    private final Set<String> legacyCollisionsLogged = ConcurrentHashMap.newKeySet();

    /**
     * How long a request waits for a load while nothing was ever read. Slack and
     * Discord take an answer within three seconds, and the request still has its
     * own work to do.
     */
    private static final long FIRST_LOAD_WAIT_MS = 2_000;

    private volatile long lastRefreshTime = 0;
    /** The refresh that runs now, for the requests that wait for the first one. */
    private final AtomicReference<CountDownLatch> refreshInProgress = new AtomicReference<>();
    /**
     * Whether the integrations were ever read: until then there is nothing to
     * serve.
     */
    private volatile boolean integrationsRead;
    /** Package-private for tests. */
    long firstLoadWaitMs = FIRST_LOAD_WAIT_MS;
    /** Refreshes in a row that could not read everything, see {@link #stamp}. */
    private int incompleteRefreshes;
    /** The clock of the refresh. Package-private for tests. */
    LongSupplier clock = System::currentTimeMillis;

    /**
     * What the last refresh read, by integration id and by agent id: what the next
     * one falls back to for a document it cannot read. Written by the refresh only,
     * of which one runs at a time.
     */
    private volatile Map<String, LoadedIntegration> loadedIntegrations = Collections.emptyMap();
    private volatile Map<String, LoadedLegacyAgent> loadedLegacyAgents = Collections.emptyMap();
    /**
     * Until when the retained entries of the published maps may be served. Swapped
     * with them, see {@link #dropExpiredEntries}.
     */
    private volatile Retention retention = Retention.NONE;
    /**
     * Guards the swap of the published maps: by the refresh, and by a request that
     * removes a retained entry past its limit.
     */
    private final Object publishLock = new Object();
    /**
     * The integrations saved or deleted on this node since a refresh last started,
     * each with a marker of the latest change. What was read of them before is
     * known to be out of date, so the next refresh does not fall back to it.
     */
    private final Map<String, Object> changedIntegrations = new ConcurrentHashMap<>();

    /**
     * One channel integration as it was read.
     *
     * @param key
     *            {@code id:version}, for the warnings
     * @param stored
     *            the store's document, its vault references unresolved
     * @param resolved
     *            the router's own copy of it, credentials resolved
     * @param routingKeys
     *            the {@code type:key} entries it is indexed under
     * @param secretGeneration
     *            {@link #secretGeneration} its credentials were resolved at
     * @param readAt
     *            when the document was read
     */
    private record LoadedIntegration(String id, String key, ChannelIntegrationConfiguration stored, ChannelIntegrationConfiguration resolved,
            List<String> routingKeys, long secretGeneration, long readAt) {
        @Override
        public String toString() {
            return "LoadedIntegration[" + key + "]"; // resolved holds credentials
        }
    }

    /** The legacy Slack connectors of one deployed agent, as they were read. */
    private record LoadedLegacyAgent(String agentId, Integer agentVersion, List<ChannelConnector> connectors,
            Map<String, LegacyTarget> targets, long secretGeneration, long readAt) {
        @Override
        public String toString() {
            return "LoadedLegacyAgent[" + agentId + "]"; // targets hold credentials
        }
    }

    /**
     * What one half of a refresh found: the entries read now, those kept from
     * before because they could not be read, and whether everything was read.
     */
    private record Loaded<T>(Map<String, T> read, Map<String, T> kept, boolean complete) {
        Map<String, T> all() {
            var all = new LinkedHashMap<>(kept);
            all.putAll(read);
            return all;
        }
    }

    /**
     * One signing secret in the pool of its channel type, contributed by one entry
     * that may be served until {@code expiresAt}.
     */
    private record PooledSecret(String channelType, String value, long expiresAt) {
        @Override
        public String toString() {
            return "PooledSecret[" + channelType + "]";
        }
    }

    /**
     * What limits the published maps to the age of what they were built from.
     *
     * @param integrations
     *            the retained copies in {@link #integrationMap} (by identity) → the
     *            last moment each may be served
     * @param legacy
     *            the retained channel ids in {@link #legacyMap} → the same
     * @param secrets
     *            what {@link #signingSecretsByType} is pooled from; an entry read
     *            by the refresh never expires
     * @param firstExpiry
     *            the earliest of them, {@link Long#MAX_VALUE} when nothing is
     *            retained
     */
    private record Retention(Map<ChannelIntegrationConfiguration, Long> integrations, Map<String, Long> legacy, List<PooledSecret> secrets,
            long firstExpiry) {
        static final Retention NONE = new Retention(Map.of(), Map.of(), List.of(), Long.MAX_VALUE);

        static Retention of(Map<ChannelIntegrationConfiguration, Long> integrations, Map<String, Long> legacy, List<PooledSecret> secrets) {
            long first = Long.MAX_VALUE;
            for (long expiresAt : integrations.values()) {
                first = Math.min(first, expiresAt);
            }
            for (long expiresAt : legacy.values()) {
                first = Math.min(first, expiresAt);
            }
            return new Retention(integrations, legacy, secrets, first);
        }

        boolean expired(ChannelIntegrationConfiguration config, long now) {
            return integrations.getOrDefault(config, Long.MAX_VALUE) < now;
        }

        boolean expiredLegacy(String channelId, long now) {
            return legacy.getOrDefault(channelId, Long.MAX_VALUE) < now;
        }

        /** This without what is expired at {@code now}. */
        Retention at(long now) {
            var stillIntegrations = new IdentityHashMap<>(integrations);
            stillIntegrations.values().removeIf(expiresAt -> expiresAt < now);
            var stillLegacy = new HashMap<>(legacy);
            stillLegacy.values().removeIf(expiresAt -> expiresAt < now);
            return of(stillIntegrations, stillLegacy, secrets.stream().filter(secret -> secret.expiresAt() >= now).toList());
        }
    }

    /**
     * Counts invalidations, so a refresh can tell whether one landed while it was
     * reading. Without it the marker this class exists to set was simply lost — see
     * {@link #refreshIfNeeded}.
     */
    private final AtomicLong invalidationGeneration = new AtomicLong();
    /**
     * Counts vault changes. An entry kept from an earlier refresh is used as it is
     * only while no secret changed since its credentials were resolved: a rotated
     * or revoked one must not live on in it.
     */
    private final AtomicLong secretGeneration = new AtomicLong();

    /**
     * Shortest webhook signing secret the router will hand to the verifier: a floor
     * below which the key is brute-forceable offline from one captured request (the
     * endpoint is public), not a recommendation - use 32 random bytes.
     */
    public static final int MIN_WEBHOOK_SECRET_LENGTH = WebhookChannelSettings.MIN_SECRET_LENGTH;

    /**
     * Webhook integration versions already warned about, so a refresh does not
     * repeat it; cleared when a vault secret changes, so a secret that is still
     * wrong after a rotation is reported again.
     */
    private final Set<String> weakWebhookSecretWarned = ConcurrentHashMap.newKeySet();

    /**
     * Credentials already warned about as unusable (an unresolved reference, or a
     * bot token whose secret may not go to Slack), so a refresh does not repeat the
     * warning every minute.
     */
    private final Set<String> unusableCredentialWarned = ConcurrentHashMap.newKeySet();
    /**
     * Dropped keys already counted, per integration version and key. Separate from
     * {@link #unusableCredentialWarned}, which a vault change clears so rotated
     * credentials warn again: a dropped key is no credential, and a vault change
     * must not count it a second time.
     */
    private final Set<String> droppedKeyCounted = ConcurrentHashMap.newKeySet();
    private final AtomicInteger weakWebhookSecretWarnings = new AtomicInteger();

    /**
     * Guards the pair {@code (invalidationGeneration, lastRefreshTime)}.
     * <p>
     * Reading the generation and then stamping the timestamp is a check-then-act,
     * and an invalidation landing between those two steps is exactly the case being
     * defended against: it would zero the timestamp only for the stamp to overwrite
     * it a moment later. The counter alone narrows that window, it does not close
     * it. Both sides take this lock, so the check and the stamp are one step, as
     * are the increment and the zeroing.
     */
    private final Object cacheStateLock = new Object();

    /**
     * Thread → locked target (prevents mid-thread target switching). TTL-evicted.
     */
    private final ICache<String, ChannelTarget> threadTargetLock;

    /**
     * Discord's own: it fails closed while the cluster's shared state is
     * unreachable, and lasts as long as the thread's group discussion link.
     */
    private final ICache<String, ChannelTarget> discordThreadTargetLock;

    @Inject
    public ChannelTargetRouter(IChannelIntegrationStore channelStore,
            IDocumentDescriptorStore descriptorStore,
            IDeploymentStatusReader agentAdmin,
            IAgentStore agentStore,
            SecretResolver secretResolver,
            VaultHostAllowlist vaultHostAllowlist,
            ICacheFactory cacheFactory,
            ChannelTypeRegistry channelTypes,
            SlackConfig slackConfig) {
        this.channelTypes = channelTypes != null ? channelTypes : ChannelTypeRegistry.builtIns();
        this.channelStore = channelStore;
        this.descriptorStore = descriptorStore;
        this.agentAdmin = agentAdmin;
        this.agentStore = agentStore;
        this.secretResolver = secretResolver;
        this.vaultHostAllowlist = vaultHostAllowlist;
        this.threadTargetLock = cacheFactory.getCache("channel-thread-locks", Duration.ofHours(24));
        this.discordThreadTargetLock = cacheFactory.getCache(CacheFactory.DISCORD_THREAD_TARGETS, Duration.ofDays(7));
        this.slackConfig = slackConfig;
    }

    /**
     * With the given channel types, against the default Slack API base URL — for
     * tests.
     */
    public ChannelTargetRouter(IChannelIntegrationStore channelStore,
            IDocumentDescriptorStore descriptorStore,
            IDeploymentStatusReader agentAdmin,
            IAgentStore agentStore,
            SecretResolver secretResolver,
            VaultHostAllowlist vaultHostAllowlist,
            ICacheFactory cacheFactory,
            ChannelTypeRegistry channelTypes) {
        this(channelStore, descriptorStore, agentAdmin, agentStore, secretResolver, vaultHostAllowlist, cacheFactory, channelTypes,
                defaultSlackConfig());
    }

    /**
     * With the built-in channel types, against the given Slack API base URL — for
     * tests.
     */
    public ChannelTargetRouter(IChannelIntegrationStore channelStore,
            IDocumentDescriptorStore descriptorStore,
            IDeploymentStatusReader agentAdmin,
            IAgentStore agentStore,
            SecretResolver secretResolver,
            VaultHostAllowlist vaultHostAllowlist,
            ICacheFactory cacheFactory,
            SlackConfig slackConfig) {
        this(channelStore, descriptorStore, agentAdmin, agentStore, secretResolver, vaultHostAllowlist, cacheFactory, ChannelTypeRegistry.builtIns(),
                slackConfig);
    }

    /**
     * With the built-in channel types only, against the default Slack API base URL
     * — for tests that do not set one.
     */
    public ChannelTargetRouter(IChannelIntegrationStore channelStore,
            IDocumentDescriptorStore descriptorStore,
            IDeploymentStatusReader agentAdmin,
            IAgentStore agentStore,
            SecretResolver secretResolver,
            VaultHostAllowlist vaultHostAllowlist,
            ICacheFactory cacheFactory) {
        this(channelStore, descriptorStore, agentAdmin, agentStore, secretResolver, vaultHostAllowlist, cacheFactory, ChannelTypeRegistry.builtIns(),
                defaultSlackConfig());
    }

    private static SlackConfig defaultSlackConfig() {
        return new SlackConfig(SlackConfig.DEFAULT_REQUEST_TIMEOUT_SECONDS, SlackConfig.DEFAULT_GROUP_COMPLETION_TIMEOUT_SECONDS,
                SlackConfig.DEFAULT_API_MAX_RETRIES, SlackConfig.DEFAULT_API_RETRY_BASE_MS);
    }

    /** Without the destination check — for tests that do not exercise it. */
    public ChannelTargetRouter(IChannelIntegrationStore channelStore,
            IDocumentDescriptorStore descriptorStore,
            IDeploymentStatusReader agentAdmin,
            IAgentStore agentStore,
            SecretResolver secretResolver,
            ICacheFactory cacheFactory) {
        this(channelStore, descriptorStore, agentAdmin, agentStore, secretResolver, null, cacheFactory);
    }

    // ─── Public API ────────────────────────────────────────────────────────────

    /**
     * Resolve a target for a fresh message (not a thread reply). Scans for a
     * colon-delimited trigger keyword at the start of the message.
     *
     * @param channelType
     *            platform type (e.g., "slack")
     * @param platformChannelId
     *            the platform-specific channel ID
     * @param messageText
     *            the user's message (bot mention already stripped)
     * @return resolved target, or {@code null} if the message is "help" or no
     *         integration covers this channel
     */
    public ResolvedTarget resolveTarget(String channelType, String platformChannelId,
                                        String messageText) {
        refreshIfNeeded();
        String normalizedType = channelType != null ? channelType.toLowerCase(Locale.ROOT) : "";

        // 1. Try new-style ChannelIntegrationConfiguration
        String key = normalizedType + ":" + platformChannelId;
        ChannelIntegrationConfiguration integration = byChannel(key);
        if (integration != null) {
            return resolveFromIntegration(integration, messageText);
        }

        // 2. Fallback: legacy ChannelConnector (only if no new-style config covers this
        // channel)
        if (CHANNEL_TYPE_SLACK.equals(normalizedType)) {
            LegacyTarget legacy = legacyMap.get(platformChannelId);
            if (legacy != null) {
                // Apply same help/blank check as new-style path for consistency
                String trimmed = messageText != null ? messageText.trim() : "";
                if (trimmed.isEmpty() || "help".equalsIgnoreCase(trimmed)) {
                    return null;
                }
                return new ResolvedTarget(legacy.toChannelTarget(), messageText, null,
                        legacy.botToken(), legacy.signingSecret());
            }
        }

        return null; // No integration for this channel
    }

    /**
     * Resolve a default target for DMs or unconfigured channels. Used when the
     * platform channel ID isn't explicitly configured (e.g., Slack DMs use dynamic
     * D-prefixed IDs unique to each user-bot pair).
     * <p>
     * Resolves against the first available integration of the given channel type
     * (lowest routing key first; the trigger syntax of
     * {@link #resolveFromIntegration} applies), falling back to the first legacy
     * Slack connector. Returns {@code null} if no integrations exist or the message
     * is blank or "help", and always for a connection-backed type, whose
     * integrations may belong to different tenants (see
     * {@link #resolveDefaultForOrigin}).
     */
    public ResolvedTarget resolveDefaultForDm(String channelType, String messageText) {
        refreshIfNeeded();
        if (channelTypes.find(channelType).map(ChannelTypeDescriptor::connectionBacked).orElse(false)) {
            // A connection-backed type's integrations may belong to different tenants:
            // "the first one" is no owner. Its DMs go through resolveDefaultForOrigin.
            return null;
        }
        for (var integration : integrationsOf(channelType)) {
            return resolveFromIntegration(integration, messageText);
        }
        // Fallback to first legacy entry (Slack only)
        if (CHANNEL_TYPE_SLACK.equals(channelType) && !legacyMap.isEmpty()) {
            var firstLegacy = legacyMap.values().iterator().next();
            String trimmed = messageText != null ? messageText.trim() : "";
            if (trimmed.isEmpty() || "help".equalsIgnoreCase(trimmed)) {
                return null;
            }
            return new ResolvedTarget(firstLegacy.toChannelTarget(), messageText, null,
                    firstLegacy.botToken(), firstLegacy.signingSecret());
        }
        return null;
    }

    /**
     * Resolve a DM's default target from ONE named integration — the one whose
     * signing secret authenticated the event.
     * <p>
     * {@link #resolveDefaultForDm(String, String)} takes the first integration in
     * map order, which with several Slack apps is an arbitrary one: a DM to app B
     * could run on app A's default target and credentials. The webhook knows which
     * app signed the request, so it names the integration and this uses only that
     * one.
     *
     * @return the named integration's default (or trigger-matched) target, or
     *         {@code null} if the integration is unknown or has none
     */
    public ResolvedTarget resolveDefaultForDm(String channelType, String messageText, String integrationName) {
        if (integrationName == null) {
            return resolveDefaultForDm(channelType, messageText);
        }
        return getIntegrationByName(channelType, integrationName)
                .map(integration -> resolveFromIntegration(integration, messageText))
                .orElse(null);
    }

    /**
     * Resolve a DM's default target from the legacy connector whose secret verified
     * it — the DM counterpart of
     * {@link #resolveDefaultForDm(String, String, String)} for a legacy per-agent
     * connector, which has no name. Only legacy connectors holding
     * {@code verifiedSigningSecret} are considered (lowest channel key first); a
     * new-style integration never is, so a DM to a legacy app cannot be routed to
     * another app's agent and credentials.
     *
     * @return the connector's target with its credentials, or {@code null}
     */
    public ResolvedTarget resolveLegacyDefaultForDm(String messageText, String verifiedSigningSecret) {
        refreshIfNeeded();
        String trimmed = messageText != null ? messageText.trim() : "";
        if (trimmed.isEmpty() || "help".equalsIgnoreCase(trimmed)) {
            return null;
        }
        return legacyMap.entrySet().stream()
                .filter(entry -> secretsEqual(entry.getValue().signingSecret(), verifiedSigningSecret))
                .sorted(Map.Entry.comparingByKey())
                .map(entry -> new ResolvedTarget(entry.getValue().toChannelTarget(), messageText, null,
                        entry.getValue().botToken(), entry.getValue().signingSecret()))
                .findFirst()
                .orElse(null);
    }

    /**
     * Credentials for a thread reply whose lock carries none — a thread in a
     * channel no integration owns (a DM). Only an integration (lowest key first) or
     * legacy connector that holds {@code verifiedSigningSecret} AND has
     * {@code lockedTarget} among its own targets qualifies, so one app's secret
     * cannot continue a thread locked to another app's agent.
     *
     * @return the locked target with that owner's credentials, or {@code null} when
     *         no integration or connector of the verifying app serves it
     */
    public ResolvedTarget threadCredentialsForDm(String channelType, ChannelTarget lockedTarget,
                                                 String verifiedSigningSecret) {
        if (verifiedSigningSecret == null || verifiedSigningSecret.isBlank()) {
            return null;
        }
        return threadCredentialsForDm(lockedTarget, InboundOrigin.signedBy(channelType, null, verifiedSigningSecret));
    }

    /**
     * {@link #threadCredentialsForDm(String, ChannelTarget, String)} for any
     * {@link InboundOrigin}: only an integration (lowest routing key first) the
     * origin verifiably belongs to — the same signing secret, or the verified
     * application's channel-less integration (never a channel-bound one of the same
     * application) — AND that has {@code lockedTarget} among its own targets
     * qualifies; for a Slack signing secret, the legacy connectors after that.
     *
     * @return the locked target with that owner's credentials, or {@code null}
     */
    public ResolvedTarget threadCredentialsForDm(ChannelTarget lockedTarget, InboundOrigin origin) {
        refreshIfNeeded();
        if (lockedTarget == null || origin == null) {
            return null;
        }
        String normalizedType = origin.channelType() != null ? origin.channelType().toLowerCase(Locale.ROOT) : "";
        var integration = integrationsOf(normalizedType).stream()
                .filter(cfg -> belongsTo(cfg, origin))
                .filter(cfg -> cfg.getTargets() != null
                        && cfg.getTargets().stream().anyMatch(target -> sameTarget(target, lockedTarget)))
                .findFirst();
        if (integration.isPresent()) {
            return new ResolvedTarget(lockedTarget, null, integration.get(), null, null);
        }
        String verifiedSigningSecret = origin.verifiedSigningSecret();
        if (CHANNEL_TYPE_SLACK.equals(normalizedType) && verifiedSigningSecret != null && !verifiedSigningSecret.isBlank()) {
            return legacyMap.entrySet().stream()
                    .filter(entry -> secretsEqual(entry.getValue().signingSecret(), verifiedSigningSecret))
                    .filter(entry -> sameTarget(entry.getValue().toChannelTarget(), lockedTarget))
                    .sorted(Map.Entry.comparingByKey())
                    .map(entry -> new ResolvedTarget(lockedTarget, null, null, entry.getValue().botToken(),
                            entry.getValue().signingSecret()))
                    .findFirst()
                    .orElse(null);
        }
        return null;
    }

    /**
     * Resolve a DM's (or any channel-less message's) default target from the
     * integration its verified origin names. A verified application id resolves to
     * that application's channel-less integration only, and a name given with it
     * must name that same integration. A verified signing secret resolves to the
     * named integration if it holds that secret, else (Slack) to the legacy
     * connector holding it. Fails closed: an application id no integration answers
     * for, a name with no secret or application id, or no verified identity at all
     * resolves to nothing, never to some other integration of the type.
     *
     * @return the target, or {@code null} for help, a blank message or no owner
     */
    public ResolvedTarget resolveDefaultForOrigin(InboundOrigin origin, String messageText) {
        if (origin == null) {
            return null;
        }
        String applicationId = origin.verifiedApplicationId();
        if (applicationId != null && !applicationId.isBlank()) {
            // The application's DMs belong to its channel-less integration alone. A
            // name (which may come from a request body, a card action) can only
            // confirm that integration, never pick a channel-bound one of the same
            // application, which may be another tenant's.
            var owner = getIntegrationForApplication(origin.channelType(), applicationId);
            if (origin.integrationName() != null) {
                owner = owner.filter(integration -> getIntegrationByName(origin.channelType(), origin.integrationName())
                        .filter(named -> named == integration)
                        .isPresent());
            }
            return owner.map(integration -> resolveFromIntegration(integration, messageText)).orElse(null);
        }
        String signingSecret = origin.verifiedSigningSecret();
        if (signingSecret == null || signingSecret.isBlank()) {
            // A bare name proves nothing: it may come from a URL or a request body.
            return null;
        }
        if (origin.integrationName() != null) {
            return getIntegrationByName(origin.channelType(), origin.integrationName())
                    .filter(integration -> belongsTo(integration, origin))
                    .map(integration -> resolveFromIntegration(integration, messageText))
                    .orElse(null);
        }
        if (CHANNEL_TYPE_SLACK.equalsIgnoreCase(origin.channelType())) {
            return resolveLegacyDefaultForDm(messageText, signingSecret);
        }
        // No verified identity this method can map to an owner: never "the first
        // integration of the type".
        return null;
    }

    /**
     * The integration that answers for {@code applicationId} without a channel —
     * the one indexed under its application key (a Teams bot serving personal
     * chats), and only when it still declares that application.
     * <p>
     * Deliberately no fallback to a channel-bound integration that declares the
     * application: several integrations may declare one application (one per
     * Discord channel), and nothing proves which of them owns its DMs, so "the
     * lowest-keyed one" could hand one tenant's DM to another tenant's agent and
     * connection. Without a channel-less integration the application has no DM
     * route.
     */
    public Optional<ChannelIntegrationConfiguration> getIntegrationForApplication(String channelType, String applicationId) {
        refreshIfNeeded();
        if (applicationId == null || applicationId.isBlank()) {
            return Optional.empty();
        }
        String normalizedType = channelType != null ? channelType.toLowerCase(Locale.ROOT) : "";
        var direct = integrationMap.get(normalizedType + ":" + ChannelTypeDescriptor.applicationKey(applicationId));
        if (direct == null) {
            return Optional.empty();
        }
        // Re-checked rather than trusted from the key, so the answer is the
        // integration that declares this application and nothing else. A
        // descriptor's routing keys are not proof of channel-lessness either: one
        // that emits the application key for a channel-bound integration must not
        // hand that channel's tenant the application's direct messages.
        String boundChannel = direct.getPlatformConfig() == null
                ? null
                : direct.getPlatformConfig().get(ChannelTypeDescriptor.KEY_CHANNEL_ID);
        if (boundChannel != null && !boundChannel.isBlank()) {
            return Optional.empty();
        }
        boolean declares = channelTypes.find(normalizedType)
                .flatMap(descriptor -> descriptor.applicationId(direct.getPlatformConfig()))
                .filter(applicationId::equals)
                .isPresent();
        return declares ? Optional.of(direct) : Optional.empty();
    }

    /**
     * Whether {@code integration} is the one {@code origin} was verified for: the
     * same signing secret (constant-time), or — for a verified application id —
     * that application's channel-less integration
     * ({@link #getIntegrationForApplication}). Not merely any integration that
     * declares the application: channel-bound ones of one application may belong to
     * different tenants, and nothing in a DM says which.
     */
    private boolean belongsTo(ChannelIntegrationConfiguration integration, InboundOrigin origin) {
        Map<String, String> platformConfig = integration.getPlatformConfig();
        if (platformConfig == null) {
            return false;
        }
        if (origin.verifiedSigningSecret() != null && secretsEqual(platformConfig.get("signingSecret"), origin.verifiedSigningSecret())) {
            return true;
        }
        String applicationId = origin.verifiedApplicationId();
        if (applicationId == null || applicationId.isBlank()) {
            return false;
        }
        return getIntegrationForApplication(integration.getChannelType(), applicationId)
                .filter(owner -> owner == integration)
                .isPresent();
    }

    /**
     * The integration indexed under a {@code type:channelId} key, or {@code null}.
     * Never answers an application key: a channel id read from a request body that
     * happens to start with {@code @app:} must not reach the integration that
     * answers for that application.
     */
    private ChannelIntegrationConfiguration byChannel(String typeAndChannel) {
        int colon = typeAndChannel.indexOf(':');
        if (colon >= 0 && typeAndChannel.startsWith(ChannelTypeDescriptor.APPLICATION_KEY_PREFIX, colon + 1)) {
            return null;
        }
        return integrationMap.get(typeAndChannel);
    }

    /**
     * Every indexed integration of {@code channelType} that declares
     * {@code applicationId}, channel-bound ones included, lowest routing key first.
     * For an adapter that verifies a request with a key the application's
     * integrations carry (Discord's public key) before it may route by channel.
     * Treat the result as routing data: it says nothing about which of them owns
     * the request.
     */
    public List<ChannelIntegrationConfiguration> integrationsDeclaringApplication(String channelType, String applicationId) {
        refreshIfNeeded();
        if (applicationId == null || applicationId.isBlank()) {
            return List.of();
        }
        String normalizedType = channelType != null ? channelType.toLowerCase(Locale.ROOT) : "";
        Optional<ChannelTypeDescriptor> descriptor = channelTypes.find(normalizedType);
        if (descriptor.isEmpty()) {
            return List.of();
        }
        return integrationsOf(normalizedType).stream()
                .filter(cfg -> descriptor.get().applicationId(cfg.getPlatformConfig()).filter(applicationId::equals).isPresent())
                .toList();
    }

    /**
     * Whether any integration of {@code channelType}, channel-bound or not,
     * declares {@code applicationId}. Lets an adapter refuse a token whose audience
     * no integration names before doing any work for it.
     */
    public boolean declaresApplication(String channelType, String applicationId) {
        refreshIfNeeded();
        if (applicationId == null || applicationId.isBlank()) {
            return false;
        }
        String normalizedType = channelType != null ? channelType.toLowerCase(Locale.ROOT) : "";
        Optional<ChannelTypeDescriptor> descriptor = channelTypes.find(normalizedType);
        if (descriptor.isEmpty()) {
            return false;
        }
        return integrationsOf(normalizedType).stream()
                .anyMatch(cfg -> descriptor.get().applicationId(cfg.getPlatformConfig()).filter(applicationId::equals).isPresent());
    }

    /** The distinct indexed integrations of a type, lowest routing key first. */
    private List<ChannelIntegrationConfiguration> integrationsOf(String channelType) {
        String normalizedType = channelType != null ? channelType.toLowerCase(Locale.ROOT) : "";
        Map<String, ChannelIntegrationConfiguration> current = integrationMap;
        TypeIndex index = integrationsByType;
        if (index.source() != current) {
            // A benign race: two threads may both rebuild it from the same snapshot.
            index = new TypeIndex(current, distinctByType(current));
            integrationsByType = index;
        }
        return index.byType().getOrDefault(normalizedType, List.of());
    }

    private static boolean sameTarget(ChannelTarget a, ChannelTarget b) {
        return a != null && b != null && a.getType() == b.getType() && a.getTargetId() != null
                && a.getTargetId().equals(b.getTargetId());
    }

    /**
     * Constant-time comparison of two signing secrets; {@code false} when either is
     * missing or blank.
     */
    public static boolean secretsEqual(String a, String b) {
        if (a == null || b == null || a.isBlank() || b.isBlank()) {
            return false;
        }
        return HmacSignatures.constantTimeEquals(a, b);
    }

    /**
     * The signing secret of whoever owns {@code platformChannelId}: the new-style
     * integration configured for it, else (Slack only) the legacy connector.
     * <p>
     * The events webhook verifies every request against this once it has read the
     * channel out of the body. Verifying only against the POOLED set of secrets
     * proves the request came from SOME configured app, not from the one that owns
     * the channel — so a holder of one integration's secret could otherwise drive
     * another integration's agents, credentials and approval flow.
     *
     * @return the owner's secret; empty when nobody owns the channel (a DM, or an
     *         unconfigured channel) or the owner has no secret configured
     */
    public Optional<String> getSigningSecretForChannel(String channelType, String platformChannelId) {
        refreshIfNeeded();
        if (platformChannelId == null || platformChannelId.isBlank()) {
            return Optional.empty();
        }
        String normalizedType = channelType != null ? channelType.toLowerCase(Locale.ROOT) : "";
        ChannelIntegrationConfiguration integration = byChannel(normalizedType + ":" + platformChannelId);
        if (integration != null) {
            return nonBlank(integration.getPlatformConfig().get("signingSecret"));
        }
        if (CHANNEL_TYPE_SLACK.equals(normalizedType)) {
            LegacyTarget legacy = legacyMap.get(platformChannelId);
            if (legacy != null) {
                return nonBlank(legacy.signingSecret());
            }
        }
        return Optional.empty();
    }

    /**
     * Whether a deployed agent's legacy {@code ChannelConnector} binds
     * {@code platformChannelId} — the authority a channel-integration save asks
     * before it may claim a channel.
     *
     * <p>
     * Read from the deployments and the deployed agent configurations themselves,
     * not from {@link #legacyMap}: that cache is rebuilt at most once per
     * {@link #REFRESH_INTERVAL_MS} and only a vault-secret change invalidates it,
     * so a connector deployed a moment ago is absent from it, and a save judged
     * against it could take that agent's routing over. Standalone integrations are
     * ignored for the same reason in the other direction; the integration store is
     * the authority on them. Channel saves are rare, so a live read is affordable.
     * </p>
     *
     * @throws IllegalStateException
     *             when the deployments or a deployed agent cannot be read, so the
     *             caller can refuse the save rather than guess
     */
    public boolean isServedByLegacyConnector(String channelType, String platformChannelId) {
        if (platformChannelId == null || platformChannelId.isBlank()) {
            return false;
        }
        String normalizedType = channelType != null ? channelType.toLowerCase(Locale.ROOT) : "";
        if (!CHANNEL_TYPE_SLACK.equals(normalizedType)) {
            return false;
        }
        return anyLegacySlackConnector((agentId, config) -> platformChannelId.equals(config.get("channelId")));
    }

    /**
     * {@link #isServedByLegacyConnector}, leaving out connectors nobody approved
     * ({@link LegacyConnectorApprovals}): they keep the channel from everybody but
     * an administrator, who settles whose it is.
     */
    public boolean isServedByApprovedLegacyConnector(String channelType, String platformChannelId) {
        return platformChannelId != null && CHANNEL_TYPE_SLACK.equalsIgnoreCase(channelType)
                && anyLegacySlackConnector((agentId, config) -> platformChannelId.equals(config.get("channelId")) && mayServe(agentId, config));
    }

    /**
     * The deployed agents with a legacy Slack connector that {@code connectors}
     * accepts: it is given the agent's id and the connector's settings as stored.
     * Read live, like {@link #isServedByLegacyConnector} and for the same reason.
     *
     * @throws IllegalStateException
     *             when the deployments or a deployed agent cannot be read
     */
    public Set<String> agentsWithLegacySlackConnector(BiPredicate<String, Map<String, String>> connectors) {
        var agentIds = new LinkedHashSet<String>();
        anyLegacySlackConnector((agentId, config) -> {
            if (connectors.test(agentId, config)) {
                agentIds.add(agentId);
            }
            return false; // go on with the other agents
        });
        return agentIds;
    }

    /**
     * Whether {@code test} accepts a legacy Slack connector (agent id, settings) of
     * a deployed agent; it is asked for one after the other until it does.
     */
    private boolean anyLegacySlackConnector(BiPredicate<String, Map<String, String>> test) {
        List<AgentDeploymentStatus> statuses;
        try {
            statuses = new ArrayList<>(servingAgents());
            // The newest version too, whatever became of it: one being deployed is
            // about to serve its channel, and one that failed (after a restart, say)
            // must not lose it to whoever saves an integration meanwhile. Nor does an
            // unapproved connector, which is not served: whoever took its Slack
            // identity would own it.
            agentAdmin.readAllDeploymentStatuses(Deployment.Environment.production).stream()
                    .filter(status -> status.getStatus() != Deployment.Status.READY).forEach(statuses::add);
        } catch (RuntimeException e) {
            throw new IllegalStateException("Could not read the agent deployments", e);
        }
        for (AgentDeploymentStatus status : statuses) {
            if (status.getDescriptor() == null || status.getDescriptor().isDeleted()) {
                continue;
            }
            AgentConfiguration agentConfig;
            try {
                agentConfig = agentStore.read(status.getAgentId(), status.getAgentVersion());
            } catch (IResourceStore.ResourceNotFoundException gone) {
                continue; // a deployment of a deleted agent routes nothing
            } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
                throw new IllegalStateException("Could not read deployed agent " + sanitize(status.getAgentId()), e);
            }
            if (agentConfig != null && agentConfig.getChannels() != null) {
                for (ChannelConnector connector : agentConfig.getChannels()) {
                    if (connector != null && connector.getType() != null
                            && connector.getType().toString().equalsIgnoreCase(CHANNEL_TYPE_SLACK)
                            && connector.getConfig() != null
                            && test.test(status.getAgentId(), connector.getConfig())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * Whether any integration or legacy connector owns {@code platformChannelId}.
     * An owned channel whose owner has no signing secret can never be verified, and
     * the webhook refuses its events rather than falling back to the pool.
     */
    public boolean isChannelOwned(String channelType, String platformChannelId) {
        refreshIfNeeded();
        if (platformChannelId == null || platformChannelId.isBlank()) {
            return false;
        }
        String normalizedType = channelType != null ? channelType.toLowerCase(Locale.ROOT) : "";
        if (byChannel(normalizedType + ":" + platformChannelId) != null) {
            return true;
        }
        return CHANNEL_TYPE_SLACK.equals(normalizedType)
                && (legacyMap.containsKey(platformChannelId) || contestedLegacyChannels.contains(platformChannelId));
    }

    /**
     * The agent versions whose legacy connectors count: the one of each agent that
     * serves, and never one whose deployment was refused or failed — a deployment
     * refused for a secret the agent is not granted must not put the connector that
     * names it into service.
     */
    private List<AgentDeploymentStatus> servingAgents() {
        return agentAdmin.readServingDeployments(Deployment.Environment.production).stream()
                .filter(status -> status.getStatus() == Deployment.Status.READY).toList();
    }

    /**
     * Whether no new-style integration of {@code channelType} is configured at all,
     * from the router's cached index: a caller that can only act through one checks
     * this before reading anything else.
     */
    public boolean hasNoIntegrations(String channelType) {
        refreshIfNeeded();
        return integrationsOf(channelType).isEmpty();
    }

    /**
     * Every configured signing identity of a channel type: each new-style
     * integration's name with its secret, then each legacy connector's secret with
     * a {@code null} name. Used to find which app signed an event whose channel
     * nobody owns (a DM), so it can be routed to that app's integration.
     */
    public List<SigningIdentity> getSigningIdentities(String channelType) {
        refreshIfNeeded();
        String normalizedType = channelType != null ? channelType.toLowerCase(Locale.ROOT) : "";
        List<SigningIdentity> identities = new ArrayList<>();
        integrationsOf(normalizedType)
                .forEach(integration -> nonBlank(integration.getPlatformConfig().get("signingSecret"))
                        .ifPresent(secret -> identities.add(new SigningIdentity(integration.getName(), secret))));
        if (CHANNEL_TYPE_SLACK.equals(normalizedType)) {
            legacyMap.entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(entry -> nonBlank(entry.getValue().signingSecret())
                            .ifPresent(secret -> identities.add(new SigningIdentity(null, secret))));
        }
        return identities;
    }

    private static Optional<String> nonBlank(String value) {
        return value != null && !value.isBlank() ? Optional.of(value) : Optional.empty();
    }

    /**
     * Resolve the target for a thread reply using the thread→target lock.
     *
     * @return the locked target, or {@code null} if no lock exists for this thread
     */
    public ResolvedTarget resolveThreadTarget(String channelType, String platformChannelId,
                                              String threadTs) {
        String normalizedType = channelType != null ? channelType.toLowerCase(Locale.ROOT) : "";
        String lockKey = normalizedType + ":" + platformChannelId + ":" + threadTs;
        ChannelTarget locked = lockCache(normalizedType).get(lockKey);
        if (locked == null) {
            return null;
        }

        return threadRoute(channelType, platformChannelId, locked);
    }

    /**
     * {@code target} with the credentials of whoever serves the channel now — the
     * route a thread locked to {@code target} takes ({@link #resolveThreadTarget}).
     */
    public ResolvedTarget threadRoute(String channelType, String platformChannelId, ChannelTarget target) {
        String normalizedType = channelType != null ? channelType.toLowerCase(Locale.ROOT) : "";
        refreshIfNeeded();
        String key = normalizedType + ":" + platformChannelId;
        ChannelIntegrationConfiguration integration = byChannel(key);

        // Attach legacy credentials when no new-style integration exists
        String legacyBotToken = null;
        String legacySigningSecret = null;
        if (integration == null && CHANNEL_TYPE_SLACK.equals(normalizedType)) {
            LegacyTarget legacy = legacyMap.get(platformChannelId);
            if (legacy != null) {
                legacyBotToken = legacy.botToken();
                legacySigningSecret = legacy.signingSecret();
            }
        }
        return new ResolvedTarget(target, null, integration, legacyBotToken, legacySigningSecret);
    }

    /**
     * Lock a target for a thread. Subsequent messages in this thread will always
     * route to the same target, ignoring trigger keywords.
     *
     * @param channelType
     *            platform type (e.g., "slack")
     * @param platformChannelId
     *            the platform-specific channel ID
     * @param threadTs
     *            the thread timestamp
     * @param target
     *            the target to lock for this thread
     */
    public void lockThreadTarget(String channelType, String platformChannelId,
                                 String threadTs, ChannelTarget target) {
        String normalizedType = channelType != null ? channelType.toLowerCase(Locale.ROOT) : "";
        String lockKey = normalizedType + ":" + platformChannelId + ":" + threadTs;
        lockCache(normalizedType).put(lockKey, target);
    }

    /**
     * The lock cache of a channel type. Discord's throws
     * {@code ClusterUnavailableException} while the cluster's shared state cannot
     * be reached, and so do the three methods that use it.
     */
    private ICache<String, ChannelTarget> lockCache(String normalizedType) {
        return "discord".equals(normalizedType) ? discordThreadTargetLock : threadTargetLock;
    }

    /**
     * Locks {@code target} for a thread that has no lock yet, atomically: of two
     * first messages in one thread (on any nodes — the lock cache is shared in a
     * cluster), one lock lands and both route to it.
     *
     * @return the target the thread is locked to now: {@code target}, or the one
     *         another message locked first
     */
    public ChannelTarget claimThreadTarget(String channelType, String platformChannelId, String threadTs, ChannelTarget target) {
        String normalizedType = channelType != null ? channelType.toLowerCase(Locale.ROOT) : "";
        String lockKey = normalizedType + ":" + platformChannelId + ":" + threadTs;
        ChannelTarget existing = lockCache(normalizedType).putIfAbsent(lockKey, target);
        return existing != null ? existing : target;
    }

    /**
     * Replaces a thread's lock, atomically, but only while it still holds
     * {@code expected} (compared by type and id): of two commands that both found
     * the same obsolete lock, one replacement lands and both route to it.
     *
     * @return the target the thread is locked to now: {@code target}, or the one
     *         another command locked first
     */
    public ChannelTarget replaceThreadTarget(String channelType, String platformChannelId, String threadTs, ChannelTarget expected,
                                             ChannelTarget target) {
        String normalizedType = channelType != null ? channelType.toLowerCase(Locale.ROOT) : "";
        String lockKey = normalizedType + ":" + platformChannelId + ":" + threadTs;
        ICache<String, ChannelTarget> cache = lockCache(normalizedType);
        for (int attempt = 0; attempt < 3; attempt++) {
            ChannelTarget current = cache.get(lockKey);
            if (current == null) {
                ChannelTarget existing = cache.putIfAbsent(lockKey, target);
                return existing != null ? existing : target;
            }
            if (!current.equals(expected)) {
                return current;
            }
            if (cache.replace(lockKey, current, target)) {
                return target;
            }
        }
        ChannelTarget current = cache.get(lockKey);
        if (current != null) {
            return current;
        }
        // The entry vanished (expired) after the lost races: a lock must still be
        // stored
        // for the answer to be shared, so claim it, or take the winner's.
        ChannelTarget existing = cache.putIfAbsent(lockKey, target);
        return existing != null ? existing : target;
    }

    /**
     * Get all signing secrets for a given platform type. Used by webhook signature
     * verifiers.
     */
    public Set<String> getSigningSecrets(String channelType) {
        refreshIfNeeded();
        String normalizedType = channelType != null ? channelType.toLowerCase(Locale.ROOT) : "";
        return signingSecretsByType.getOrDefault(normalizedType, Set.of());
    }

    /**
     * Get the integration config for a specific channel. Returns empty if no
     * new-style config covers this channel.
     */
    public Optional<ChannelIntegrationConfiguration> getIntegration(String channelType,
                                                                    String platformChannelId) {
        refreshIfNeeded();
        String normalizedType = channelType != null ? channelType.toLowerCase(Locale.ROOT) : "";
        return Optional.ofNullable(byChannel(normalizedType + ":" + platformChannelId));
    }

    /**
     * The webhook integration with resource id {@code integrationId}, with its
     * platform secrets resolved. Treat the result as sensitive: never log or
     * serialize it.
     *
     * @return the integration, or empty when no webhook integration has that id (or
     *         it was created less than a refresh interval ago)
     */
    public Optional<ChannelIntegrationConfiguration> getWebhookIntegration(String integrationId) {
        if (integrationId == null || integrationId.isBlank()) {
            return Optional.empty();
        }
        return getIntegration(CHANNEL_TYPE_WEBHOOK, integrationId);
    }

    /**
     * Route an inbound event by its type.
     * <p>
     * The counterpart of {@link #resolveFromIntegration} for channels whose traffic
     * is events rather than chat: there is no {@code trigger: message} syntax to
     * parse, the event type IS the trigger. A target matches when one of its
     * triggers equals the type (case-insensitive) or, for a trigger ending in
     * {@code *}, when the type starts with what precedes the star
     * ({@code com.github.*}). An exact match wins over a prefix match, and a longer
     * prefix over a shorter one, so a specific route can carve an exception out of
     * a broad one. No match falls back to the default target. Observers are never
     * routed to, for the same reasons as on the chat path.
     *
     * @return the target, with {@code strippedMessage} left null; {@code null} when
     *         nothing matches and there is no usable default
     */
    public ResolvedTarget resolveEventTarget(ChannelIntegrationConfiguration integration, String eventType) {
        if (integration == null) {
            return null;
        }
        String type = eventType != null ? eventType.trim().toLowerCase(Locale.ROOT) : "";
        ChannelTarget best = null;
        int bestScore = -1;
        if (integration.getTargets() != null && !type.isEmpty()) {
            for (ChannelTarget target : integration.getTargets()) {
                if (target == null || target.isObserveMode() || target.getTriggers() == null) {
                    continue;
                }
                for (String trigger : target.getTriggers()) {
                    int score = triggerScore(trigger, type);
                    if (score > bestScore) {
                        best = target;
                        bestScore = score;
                    }
                }
            }
        }
        if (best == null) {
            best = findDefaultTarget(integration);
        }
        return best != null ? new ResolvedTarget(best, null, integration, null, null) : null;
    }

    /**
     * How specifically {@code trigger} matches {@code type}: -1 for no match, the
     * prefix length for a {@code prefix*} match, {@code Integer.MAX_VALUE} for an
     * exact match.
     */
    private static int triggerScore(String trigger, String type) {
        if (trigger == null || trigger.isBlank()) {
            return -1;
        }
        String normalized = trigger.trim().toLowerCase(Locale.ROOT);
        if (normalized.endsWith("*")) {
            String prefix = normalized.substring(0, normalized.length() - 1);
            return type.startsWith(prefix) ? prefix.length() : -1;
        }
        return normalized.equals(type) ? Integer.MAX_VALUE : -1;
    }

    /**
     * Find the integration whose {@code hitlApprovalChannel} equals
     * {@code approvalChannelId}. Used by the interactivity endpoint to resolve
     * which integration owns an approval message (and thus which approver list and
     * bot token govern the decision).
     * <p>
     * <b>Caveat:</b> when two integrations of the same type share one
     * {@code hitlApprovalChannel}, the first match (unspecified map order) is
     * returned — see {@link #getIntegrationByName}, which HITL decisions prefer
     * because the owning integration is carried explicitly in the button value.
     *
     * @return the owning integration, or empty if none is configured to post HITL
     *         approvals to this channel
     */
    public Optional<ChannelIntegrationConfiguration> getIntegrationByApprovalChannel(String channelType,
                                                                                     String approvalChannelId) {
        refreshIfNeeded();
        if (approvalChannelId == null || approvalChannelId.isBlank()) {
            return Optional.empty();
        }
        for (var cfg : integrationsOf(channelType)) {
            var platformConfig = cfg.getPlatformConfig();
            if (approvalChannelId.equals(platformConfig.get("hitlApprovalChannel"))) {
                return Optional.of(cfg);
            }
        }
        return Optional.empty();
    }

    /**
     * Find the new-style integration with the given (case-sensitive) name for a
     * channel type. Unlike {@link #getIntegrationByApprovalChannel}, this resolves
     * a specific integration deterministically even when several share one
     * {@code hitlApprovalChannel} — the HITL interactivity handler carries the
     * owning integration name in the approval button value and authorizes/verifies
     * against exactly that integration (prevents cross-integration IDOR and the
     * shared-channel nondeterminism).
     *
     * @return the named integration, or empty if none matches
     */
    public Optional<ChannelIntegrationConfiguration> getIntegrationByName(String channelType, String name) {
        refreshIfNeeded();
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        String prefix = (channelType != null ? channelType.toLowerCase(Locale.ROOT) : "") + ":";
        ChannelIntegrationConfiguration match = null;
        for (var cfg : integrationsOf(channelType)) {
            if (name.equals(cfg.getName())) {
                if (match != null) {
                    // AMBIGUOUS: two integrations share this display name. Names are not
                    // globally unique in older data, and a HITL decision authorizes and
                    // verifies against the integration this resolves to while the
                    // approval record is keyed by the same name string — so resolving to
                    // EITHER of two same-named integrations would let one approve the
                    // other's paused conversation (Finding C). Refuse rather than pick.
                    LOGGER.warnf("Multiple '%s' integrations are named '%s' — refusing to resolve by name",
                            prefix, name);
                    return Optional.empty();
                }
                match = cfg;
            }
        }
        return Optional.ofNullable(match);
    }

    /**
     * The resource id of an integration this router handed out, for an access check
     * on its descriptor; empty for an object it did not hand out, or one from a
     * snapshot that has since been replaced.
     */
    public Optional<String> resourceIdOf(ChannelIntegrationConfiguration integration) {
        return integration == null ? Optional.empty() : Optional.ofNullable(resourceIds.get(integration));
    }

    /**
     * The resource ids of every indexed integration of {@code channelType} named
     * {@code name} (case-sensitive, as {@link #getIntegrationByName} matches) — all
     * of them, not only an unambiguous one, so a save-time access check covers each
     * integration the name could resolve to.
     */
    public List<String> resourceIdsByName(String channelType, String name) {
        refreshIfNeeded();
        if (name == null || name.isBlank()) {
            return List.of();
        }
        Map<ChannelIntegrationConfiguration, String> ids = resourceIds;
        List<String> found = new ArrayList<>();
        for (var cfg : integrationsOf(channelType)) {
            String id = ids.get(cfg);
            if (name.equals(cfg.getName()) && id != null && !found.contains(id)) {
                found.add(id);
            }
        }
        return List.copyOf(found);
    }

    /**
     * The observe-mode targets configured for this channel, in configuration order.
     *
     * Deliberately separate from {@link #resolveTarget}, which answers "who was
     * this message addressed to". An observer is addressed to nobody: it watches
     * traffic it was not part of, so it must never be reachable as a trigger match
     * or as the default target for a mention, and a channel with no observers must
     * keep behaving exactly as it did before this existed. Whether any of these
     * should actually answer is {@code ObserveGate}'s decision, not the router's.
     *
     * Legacy {@code ChannelConnector} entries have no observe configuration and so
     * never appear here.
     *
     * @return the observers for this channel, or an empty list — never null
     */
    public List<ChannelTarget> observeCandidates(String channelType, String platformChannelId) {
        refreshIfNeeded();
        String normalizedType = channelType != null ? channelType.toLowerCase(Locale.ROOT) : "";
        ChannelIntegrationConfiguration integration = byChannel(normalizedType + ":" + platformChannelId);
        if (integration == null || integration.getTargets() == null) {
            return List.of();
        }
        return integration.getTargets().stream()
                .filter(ChannelTarget::isObserveMode)
                .toList();
    }

    /**
     * The integration serving this channel, for a caller that already holds a
     * target from {@link #observeCandidates} and needs its credentials.
     */
    public ChannelIntegrationConfiguration integrationFor(String channelType, String platformChannelId) {
        refreshIfNeeded();
        String normalizedType = channelType != null ? channelType.toLowerCase(Locale.ROOT) : "";
        return byChannel(normalizedType + ":" + platformChannelId);
    }

    /**
     * The target a legacy {@code ChannelConnector} routes this channel to — the one
     * {@link #resolveTarget} falls back to — or {@code null} when a new-style
     * integration covers the channel (it wins), the type is not Slack, or no legacy
     * connector binds the channel.
     */
    public ChannelTarget legacyTargetFor(String channelType, String platformChannelId) {
        refreshIfNeeded();
        String normalizedType = channelType != null ? channelType.toLowerCase(Locale.ROOT) : "";
        if (!CHANNEL_TYPE_SLACK.equals(normalizedType) || byChannel(normalizedType + ":" + platformChannelId) != null) {
            return null;
        }
        LegacyTarget legacy = legacyMap.get(platformChannelId);
        return legacy != null ? legacy.toChannelTarget() : null;
    }

    /**
     * Get the bot token for a channel, checking new-style integrations first, then
     * legacy. Returns {@code null} if no token is configured for this channel.
     */
    public String getBotToken(String channelType, String platformChannelId) {
        refreshIfNeeded();
        String normalizedType = channelType != null ? channelType.toLowerCase(Locale.ROOT) : "";
        String key = normalizedType + ":" + platformChannelId;
        ChannelIntegrationConfiguration integration = byChannel(key);
        if (integration != null) {
            String token = integration.getPlatformConfig().get("botToken");
            if (token != null && !token.isBlank()) {
                return token;
            }
        }
        // Fallback: legacy map (Slack only)
        if (CHANNEL_TYPE_SLACK.equals(normalizedType)) {
            LegacyTarget legacy = legacyMap.get(platformChannelId);
            if (legacy != null && legacy.botToken() != null) {
                return legacy.botToken();
            }
        }
        return null;
    }

    /**
     * The bot token of the app that signed an event in a channel no integration
     * owns — a DM, whose D-prefixed id is never configured, so {@link #getBotToken}
     * finds nothing for it.
     * <p>
     * The webhook establishes who signed: an integration (by name) or a legacy
     * connector (by secret). Only that app's token is returned, so a DM to one app
     * is never answered with another app's credentials.
     * <p>
     * A legacy signing secret can stand for more than one connector — a Slack app
     * distributed to several workspaces has one signing secret and a bot token per
     * workspace. A legacy connector declares no workspace, and the event's own
     * {@code team} is the sender's claim, so the connectors cannot be told apart:
     * the token is returned only when every connector holding the secret has the
     * same one.
     *
     * @return the signing app's bot token, or {@code null} when it cannot be
     *         determined, is ambiguous, or the app has none
     */
    public String getBotTokenForSigner(String channelType, String signingIntegrationName, String verifiedSigningSecret) {
        refreshIfNeeded();
        String normalizedType = channelType != null ? channelType.toLowerCase(Locale.ROOT) : "";
        if (signingIntegrationName != null) {
            return getIntegrationByName(normalizedType, signingIntegrationName)
                    .map(cfg -> cfg.getPlatformConfig() != null ? cfg.getPlatformConfig().get(KEY_BOT_TOKEN) : null)
                    .filter(token -> token != null && !token.isBlank())
                    .orElse(null);
        }
        if (CHANNEL_TYPE_SLACK.equals(normalizedType) && verifiedSigningSecret != null && !verifiedSigningSecret.isBlank()) {
            Set<String> tokens = new HashSet<>();
            for (LegacyTarget legacy : legacyMap.values()) {
                if (secretsEqual(legacy.signingSecret(), verifiedSigningSecret)) {
                    // A connector without a usable token is a candidate too: it may be the
                    // one that signed, and the other connector's token would be the wrong
                    // app's.
                    tokens.add(legacy.botToken() != null ? legacy.botToken() : "");
                }
            }
            return tokens.size() == 1 && !tokens.iterator().next().isBlank() ? tokens.iterator().next() : null;
        }
        return null;
    }

    /** {@link #signerKeyOf} prefix for a new-style integration, by name. */
    static final String SIGNER_INTEGRATION_PREFIX = "integration:";

    /** {@link #signerKeyOf} prefix for a legacy connector, by channel id. */
    static final String SIGNER_LEGACY_PREFIX = "legacy:";

    /**
     * A stable reference to the app whose credentials {@code route} carries, to be
     * stored with what that route started (a thread's conversation mapping) and
     * read back with {@link #getBotTokenForSignerKey} when the answer is posted
     * later from somewhere without an event (a resumed approval in a DM).
     * {@code integration:<name>} for a new-style integration;
     * {@code legacy:<channelId>} for a legacy connector — the lowest-keyed
     * connector holding the route's very token and secret, so the token read back
     * is the one the route used.
     *
     * @return the reference, or {@code null} when the route carries no app
     */
    public String signerKeyOf(ResolvedTarget route) {
        if (route == null) {
            return null;
        }
        if (route.integration() != null) {
            String name = route.integration().getName();
            return name != null && !name.isBlank() ? SIGNER_INTEGRATION_PREFIX + name : null;
        }
        if (route.legacyBotToken() == null || route.legacySigningSecret() == null) {
            return null;
        }
        refreshIfNeeded();
        return legacyMap.entrySet().stream()
                .filter(entry -> route.legacyBotToken().equals(entry.getValue().botToken())
                        && secretsEqual(entry.getValue().signingSecret(), route.legacySigningSecret()))
                .map(Map.Entry::getKey)
                .sorted()
                .findFirst()
                .map(channelId -> SIGNER_LEGACY_PREFIX + channelId)
                .orElse(null);
    }

    /**
     * The bot token of the app {@code signerKey} ({@link #signerKeyOf}) names —
     * exactly that app, never another serving the same agent.
     *
     * @return its token, or {@code null} when the app is gone, renamed, or has no
     *         usable token
     */
    public String getBotTokenForSignerKey(String channelType, String signerKey) {
        if (signerKey == null || signerKey.isBlank()) {
            return null;
        }
        refreshIfNeeded();
        String normalizedType = channelType != null ? channelType.toLowerCase(Locale.ROOT) : "";
        String token = null;
        if (signerKey.startsWith(SIGNER_INTEGRATION_PREFIX)) {
            token = getIntegrationByName(normalizedType, signerKey.substring(SIGNER_INTEGRATION_PREFIX.length()))
                    .map(cfg -> cfg.getPlatformConfig() != null ? cfg.getPlatformConfig().get(KEY_BOT_TOKEN) : null)
                    .orElse(null);
        } else if (signerKey.startsWith(SIGNER_LEGACY_PREFIX) && CHANNEL_TYPE_SLACK.equals(normalizedType)) {
            LegacyTarget legacy = legacyMap.get(signerKey.substring(SIGNER_LEGACY_PREFIX.length()));
            token = legacy != null ? legacy.botToken() : null;
        }
        return token != null && !token.isBlank() ? token : null;
    }

    /**
     * The bot token to answer a conversation of {@code targetId} (an agent or a
     * group) with, when the channel it ran in is owned by no integration — a DM,
     * seen from a place that has no event to read the signer from (a resumed
     * approval) and whose record names no signer ({@link #signerKeyOf}) because an
     * earlier release wrote it. Slack's {@code team_id} narrows the candidates: an
     * integration that declares another workspace is skipped.
     * <p>
     * Answers only when exactly one app serves the target: the candidates are the
     * integrations and legacy connectors that serve it, those without a usable
     * token included — such an app may be the one the user wrote to, and the other
     * app's token would then be the wrong one. Two integrations holding the same
     * token are one app. A legacy connector declares no workspace, so it is never
     * narrowed away. Guessing would post one app's answer with another app's
     * credentials, so ambiguity yields nothing.
     *
     * @return the one serving app's bot token, or {@code null}
     */
    public String getBotTokenForTarget(String channelType, String targetId, String teamId) {
        refreshIfNeeded();
        if (targetId == null || targetId.isBlank()) {
            return null;
        }
        String normalizedType = channelType != null ? channelType.toLowerCase(Locale.ROOT) : "";
        String prefix = normalizedType + ":";
        Set<String> tokens = new TreeSet<>();
        Set<String> tokenless = new HashSet<>();
        for (var entry : integrationMap.entrySet()) {
            if (!entry.getKey().startsWith(prefix)) {
                continue;
            }
            var cfg = entry.getValue();
            if (cfg.getTargets() == null || cfg.getTargets().stream().noneMatch(target -> targetId.equals(target.getTargetId()))) {
                continue;
            }
            Map<String, String> platform = cfg.getPlatformConfig() != null ? cfg.getPlatformConfig() : Map.of();
            String declaredTeam = platform.get("teamId");
            if (teamId != null && declaredTeam != null && !declaredTeam.isBlank() && !declaredTeam.equals(teamId)) {
                continue;
            }
            String token = platform.get(KEY_BOT_TOKEN);
            if (token != null && !token.isBlank()) {
                tokens.add(token);
            } else {
                // One integration is registered once per channel it covers: count it once.
                tokenless.add(SIGNER_INTEGRATION_PREFIX + cfg.getName());
            }
        }
        if (CHANNEL_TYPE_SLACK.equals(normalizedType)) {
            for (var legacy : legacyMap.entrySet()) {
                LegacyTarget connector = legacy.getValue();
                // The connector serves the target it routes to (toChannelTarget): its
                // group when it has one, else its agent — never both, or a connector for
                // group G would make every DM of agent A ambiguous.
                if (!targetId.equals(connector.toChannelTarget().getTargetId())) {
                    continue;
                }
                if (connector.botToken() != null && !connector.botToken().isBlank()) {
                    tokens.add(connector.botToken());
                } else {
                    tokenless.add(SIGNER_LEGACY_PREFIX + legacy.getKey());
                }
            }
        }
        return tokens.size() == 1 && tokenless.isEmpty() ? tokens.iterator().next() : null;
    }

    /**
     * Whether the integration serving this channel (the one whose bot token
     * {@link #getBotToken} returns) has an agent target pointing at {@code agentId}
     * — that is, whether the channel already belongs to that agent. False for a
     * channel nobody serves.
     */
    public boolean channelTargetsAgent(String channelType, String platformChannelId, String agentId) {
        if (agentId == null || platformChannelId == null) {
            return false;
        }
        refreshIfNeeded();
        String normalizedType = channelType != null ? channelType.toLowerCase(Locale.ROOT) : "";
        ChannelIntegrationConfiguration integration = byChannel(normalizedType + ":" + platformChannelId);
        if (integration != null) {
            String token = integration.getPlatformConfig() == null ? null : integration.getPlatformConfig().get("botToken");
            if (token != null && !token.isBlank()) {
                return targetsAgent(integration, agentId);
            }
        }
        if (CHANNEL_TYPE_SLACK.equals(normalizedType)) {
            LegacyTarget legacy = legacyMap.get(platformChannelId);
            return legacy != null && legacy.botToken() != null && agentId.equals(legacy.agentId());
        }
        return false;
    }

    /**
     * Whether {@code integration} has an agent target pointing at {@code agentId}.
     */
    public static boolean targetsAgent(ChannelIntegrationConfiguration integration, String agentId) {
        return agentId != null && integration.getTargets() != null && integration.getTargets().stream()
                .anyMatch(t -> t != null && t.getType() == ChannelTarget.TargetType.AGENT && agentId.equals(t.getTargetId()));
    }

    /**
     * Check if any channel integrations are configured (new or legacy).
     */
    public boolean hasAnyChannels(String channelType) {
        refreshIfNeeded();
        String normalizedType = channelType != null ? channelType.toLowerCase(Locale.ROOT) : "";
        if (CHANNEL_TYPE_SLACK.equals(normalizedType)) {
            return !integrationsOf(CHANNEL_TYPE_SLACK).isEmpty() || !legacyMap.isEmpty();
        }
        return !integrationsOf(normalizedType).isEmpty();
    }

    // ─── Trigger matching ──────────────────────────────────────────────────────

    /**
     * Resolve a target from a new-style integration config.
     * <p>
     * Matching rule (colon required):
     * <ol>
     * <li>If message equals "help" (no colon) → return null (signal for help)</li>
     * <li>If message contains ":" → check if text before first ":" matches a
     * trigger</li>
     * <li>Match found → return that target with stripped message (text after
     * colon)</li>
     * <li>No match → return default target with full message</li>
     * </ol>
     */
    ResolvedTarget resolveFromIntegration(ChannelIntegrationConfiguration integration,
                                          String messageText) {
        if (messageText == null || messageText.isBlank()) {
            return null; // Empty → help
        }

        String trimmed = messageText.trim();

        // "help" → signal help
        if ("help".equalsIgnoreCase(trimmed)) {
            return null;
        }

        // Check for colon-delimited trigger
        int colonIdx = trimmed.indexOf(':');
        if (colonIdx > 0) {
            String candidateTrigger = trimmed.substring(0, colonIdx).trim().toLowerCase(Locale.ROOT);
            String remainder = trimmed.substring(colonIdx + 1).trim();

            var targets = integration.getTargets();
            if (targets != null) {
                for (ChannelTarget target : targets) {
                    // Observers are excluded here for the same reason
                    // `findDefaultTarget` excludes them: an observer watches
                    // traffic it was not part of, under a cooldown and daily caps
                    // that the addressed path does not apply. Its `triggers` are
                    // an addressed-routing field it has no use for — keyword and
                    // MIME matching for an observer live in `ObserveConfig` — so
                    // one left set made the observer reachable as
                    // `architect: ...`, running its agent with no limits at all,
                    // as often as anyone cared to type it.
                    if (target.isObserveMode()) {
                        continue;
                    }
                    if (target.getTriggers() != null) {
                        for (String trigger : target.getTriggers()) {
                            if (trigger != null && trigger.toLowerCase(Locale.ROOT).trim().equals(candidateTrigger)) {
                                return new ResolvedTarget(target, remainder, integration,
                                        null, null);
                            }
                        }
                    }
                }
            }
        }

        // No trigger match → default target, full message
        ChannelTarget defaultTarget = findDefaultTarget(integration);
        if (defaultTarget != null) {
            return new ResolvedTarget(defaultTarget, trimmed, integration, null, null);
        }

        LOGGER.warnf("No default target found for integration '%s'", integration.getName());
        return null;
    }

    /**
     * The target an addressed message falls back to when no trigger matched.
     * <p>
     * Observers are excluded. An observer watches traffic it was not part of, so
     * making it the answer to "the user mentioned the bot and named no trigger"
     * inverts what it is for — and would let the same target answer both addressed
     * and unaddressed messages, each under a different set of limits.
     * {@code RestChannelIntegrationStore} refuses to store that pairing, so this
     * only fires for a document written straight to the datastore, past the REST
     * validation.
     */
    private ChannelTarget findDefaultTarget(ChannelIntegrationConfiguration integration) {
        String defaultName = integration.getDefaultTargetName();
        if (defaultName == null || integration.getTargets() == null)
            return null;
        return integration.getTargets().stream()
                .filter(t -> t.getName() != null
                        && t.getName().equalsIgnoreCase(defaultName))
                .filter(t -> !t.isObserveMode())
                .findFirst()
                .orElse(null);
    }

    // ─── Refresh ───────────────────────────────────────────────────────────────

    /**
     * Drop the resolved-secret cache the moment a vault secret changes, instead of
     * waiting out the poll interval.
     * <p>
     * This cache holds bot tokens and signing secrets already RESOLVED to their
     * plaintext values, so after a rotation it keeps presenting the revoked
     * credential — for up to a minute of inbound webhooks, every one of which fails
     * against the platform. Every other credential-holding cache in the codebase
     * registers for this; the poll made the gap look bounded rather than absent,
     * which is why it went unnoticed.
     * <p>
     * Zeroing the timestamp rather than refreshing inline: refreshing here would
     * run store reads on whatever thread happened to write a secret, and the next
     * inbound message rebuilds the maps anyway.
     */
    @PostConstruct
    void registerSecretInvalidation() {
        secretResolver.registerInvalidationListener(reference -> {
            secretGeneration.incrementAndGet();
            markStale();
            weakWebhookSecretWarned.clear();
            unusableCredentialWarned.clear();
            LOGGER.info("Channel integration cache marked stale after a vault secret change");
        });
    }

    /**
     * Mark the maps stale the moment a channel integration is saved or deleted on
     * this node, so the next lookup reads the stored integrations. Without it an
     * edit — a new {@code hitlApprovalChannel}, say — took effect only after the
     * {@link #REFRESH_INTERVAL_MS} poll: an approval card paused a few seconds
     * after the save went to the old channel, or was not posted at all. Other nodes
     * of a cluster still pick the change up at their next refresh.
     * <p>
     * What was read of it before is not kept either when that lookup cannot read
     * the store: this node knows that it no longer holds.
     */
    void onIntegrationsChanged(@Observes ChannelIntegrationsChanged event) {
        if (event != null && event.id() != null) {
            changedIntegrations.put(event.id(), new Object());
        }
        markStale();
        LOGGER.debugf("Channel integration cache marked stale after a change to integration %s",
                event == null ? null : sanitize(event.id()));
    }

    /**
     * Zero the refresh timestamp and count the invalidation, under the lock the
     * refresh stamps with (see {@link #refreshIfNeeded}).
     */
    private void markStale() {
        synchronized (cacheStateLock) {
            invalidationGeneration.incrementAndGet();
            lastRefreshTime = 0;
        }
    }

    private void refreshIfNeeded() {
        // Before anything is answered from the maps, also while another thread
        // refreshes and they are the previous ones.
        dropExpiredEntries();
        long now = clock.getAsLong();
        if (now - lastRefreshTime < REFRESH_INTERVAL_MS) {
            return;
        }
        var finished = new CountDownLatch(1);
        CountDownLatch running = refreshInProgress.compareAndExchange(null, finished);
        if (running != null) {
            awaitFirstLoad(running);
            return;
        }
        // Read BEFORE the store reads below. An invalidation that arrives while
        // they are in flight would otherwise zero the timestamp only for this
        // method to stamp it fresh again a moment later — with maps built from
        // rows read before the rotation. The cache would then serve the revoked
        // credential for a full interval, which is exactly the window the
        // invalidation listener exists to close.
        long generationAtStart = invalidationGeneration.get();
        boolean complete = false;
        try {
            complete = refreshInternal();
        } catch (Exception e) {
            LOGGER.warn("Failed to refresh channel target router", e);
        } finally {
            stamp(generationAtStart, now, complete);
            refreshInProgress.set(null);
            finished.countDown();
        }
        // What this refresh retained may have passed the limit while it read.
        dropExpiredEntries();
    }

    /**
     * Removes what was retained from an earlier read and is now older than
     * {@link #KEEP_UNREAD_MS}: a refresh checks that only when it runs, and the
     * next one may be a minute away or still reading. It only removes, so no key
     * passes to another entry and no legacy connector takes over a channel.
     */
    private void dropExpiredEntries() {
        long now = clock.getAsLong();
        if (now <= retention.firstExpiry()) {
            return;
        }
        synchronized (publishLock) {
            Retention current = retention;
            if (now <= current.firstExpiry()) {
                return;
            }
            var integrations = new HashMap<>(integrationMap);
            integrations.values().removeIf(config -> current.expired(config, now));
            var ids = new IdentityHashMap<>(resourceIds);
            ids.keySet().removeIf(config -> current.expired(config, now));
            var legacy = new HashMap<>(legacyMap);
            legacy.keySet().removeIf(channelId -> current.expiredLegacy(channelId, now));
            Retention remaining = current.at(now);

            integrationMap = Map.copyOf(integrations);
            resourceIds = Collections.unmodifiableMap(ids);
            legacyMap = Map.copyOf(legacy);
            signingSecretsByType = secretsByType(remaining.secrets());
            retention = remaining;
        }
        LOGGER.warnf("Channel configuration that could not be read for more than %d minutes is no longer served",
                TimeUnit.MILLISECONDS.toMinutes(KEEP_UNREAD_MS));
    }

    /**
     * Lets a request that arrives during the first load wait for it, since it would
     * be refused as unknown otherwise. Once the integrations were read, a refresh
     * keeps nobody waiting: the previous maps answer.
     * <p>
     * The wait ends with that one load, also when it fails, and after
     * {@link #firstLoadWaitMs}; the request is then answered from what is there.
     * The router holds no lock while it waits.
     */
    private void awaitFirstLoad(CountDownLatch running) {
        if (integrationsRead) {
            return;
        }
        try {
            if (!running.await(firstLoadWaitMs, TimeUnit.MILLISECONDS)) {
                LOGGER.warnf("The first load of the channel integrations takes longer than %d ms - a request is answered without them",
                        firstLoadWaitMs);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Records that a refresh ran. One that read everything counts from its start;
     * one that did not is due again after {@link #RETRY_INCOMPLETE_MS}, counted
     * from its end, since a store that is down may take long to say so. A refresh
     * an invalidation overtook is not recorded at all and leaves the maps stale:
     * the next lookup refreshes again. That is one more refresh per invalidation,
     * not one per message.
     */
    private void stamp(long generationAtStart, long startedAt, boolean complete) {
        synchronized (cacheStateLock) {
            if (invalidationGeneration.get() != generationAtStart) {
                return;
            }
            if (complete) {
                incompleteRefreshes = 0;
                lastRefreshTime = startedAt;
                return;
            }
            long retryIn = Math.min(REFRESH_INTERVAL_MS, RETRY_INCOMPLETE_MS << Math.min(incompleteRefreshes, 10));
            incompleteRefreshes++;
            lastRefreshTime = clock.getAsLong() - REFRESH_INTERVAL_MS + retryIn;
        }
    }

    /**
     * Reads the integrations and the legacy connectors and swaps the maps.
     * <p>
     * The two halves are independent, and so is every document: what cannot be read
     * keeps its previous entry ({@link #KEEP_UNREAD_MS} at most, see
     * {@link #dropExpiredEntries}), what was read is applied. A failure in one
     * place therefore neither empties the maps nor keeps an integration alive that
     * another, successful read shows as deleted or replaced: an entry is kept only
     * while the listing, if it could be read, names the version the entry was read
     * from.
     *
     * @return whether everything was read
     */
    private boolean refreshInternal() {
        forgetChangedIntegrations();
        long now = clock.getAsLong();
        long secrets = secretGeneration.get();
        var newIntegrationMap = new HashMap<String, ChannelIntegrationConfiguration>();
        var newResourceIds = new IdentityHashMap<ChannelIntegrationConfiguration, String>();
        var pooledSecrets = new ArrayList<PooledSecret>();
        var integrationExpiry = new IdentityHashMap<ChannelIntegrationConfiguration, Long>();
        var legacyExpiry = new HashMap<String, Long>();

        // 1. New-style ChannelIntegrationConfigurations
        Loaded<LoadedIntegration> integrations = loadIntegrations(now, secrets);
        for (LoadedIntegration integration : integrations.read().values()) {
            integration.routingKeys().forEach(key -> newIntegrationMap.put(key, integration.resolved()));
            newResourceIds.put(integration.resolved(), integration.id());
            poolSigningSecret(pooledSecrets, integration.resolved().getChannelType(),
                    integration.resolved().getPlatformConfig().get(KEY_SIGNING_SECRET), Long.MAX_VALUE);
        }
        for (LoadedIntegration integration : integrations.kept().values()) {
            // A key that an integration read just now claims is that one's.
            boolean indexed = false;
            for (String key : integration.routingKeys()) {
                indexed |= newIntegrationMap.putIfAbsent(key, integration.resolved()) == null;
            }
            if (indexed) {
                long expiresAt = integration.readAt() + KEEP_UNREAD_MS;
                integrationExpiry.put(integration.resolved(), expiresAt);
                newResourceIds.put(integration.resolved(), integration.id());
                poolSigningSecret(pooledSecrets, integration.resolved().getChannelType(),
                        integration.resolved().getPlatformConfig().get(KEY_SIGNING_SECRET), expiresAt);
            }
        }

        // 2. Legacy ChannelConnector entries (backward compat). Strict rule: a channel
        // a new-style config covers skips them (scoped by type — only a new-style Slack
        // config suppresses a legacy Slack connector).
        Loaded<LoadedLegacyAgent> legacyAgents = loadLegacyAgents(now, secrets, newIntegrationMap.keySet());
        var newLegacyMap = new HashMap<String, LegacyTarget>();
        var claims = new TreeMap<String, List<LegacyClaim>>();
        legacyAgents.read().values().forEach(agent -> agent.targets().forEach((channelId, target) -> claims
                .computeIfAbsent(channelId, k -> new ArrayList<>()).add(new LegacyClaim(target, Long.MAX_VALUE))));
        legacyAgents.kept().values().forEach(agent -> agent.targets().forEach((channelId, target) -> {
            if (!newIntegrationMap.containsKey(CHANNEL_TYPE_SLACK + ":" + channelId)) {
                claims.computeIfAbsent(channelId, k -> new ArrayList<>()).add(new LegacyClaim(target, agent.readAt() + KEEP_UNREAD_MS));
            }
        }));
        var contested = new HashSet<String>();
        claims.forEach((channelId, claimants) -> {
            LegacyClaim served = servedClaim(channelId, claimants);
            if (served == null) {
                contested.add(channelId);
                return;
            }
            newLegacyMap.put(channelId, served.target());
            if (served.expiresAt() != Long.MAX_VALUE) {
                legacyExpiry.put(channelId, served.expiresAt());
            }
            poolSigningSecret(pooledSecrets, CHANNEL_TYPE_SLACK, served.target().signingSecret(), served.expiresAt());
        });

        // Swap cached references — each volatile write is individually atomic,
        // but together they are NOT mutually atomic. A concurrent reader may
        // briefly observe a mixed snapshot (e.g., new integrationMap with old
        // signingSecretsByType). This is acceptable: the data converges within
        // nanoseconds, and stale reads only affect a single request at worst.
        Map<String, Set<String>> frozenSecrets;
        synchronized (publishLock) {
            // Reading took time: what passed the limit meanwhile is not published at all.
            long publishedAt = clock.getAsLong();
            Retention read = Retention.of(integrationExpiry, legacyExpiry, List.copyOf(pooledSecrets));
            newIntegrationMap.values().removeIf(config -> read.expired(config, publishedAt));
            newResourceIds.keySet().removeIf(config -> read.expired(config, publishedAt));
            newLegacyMap.keySet().removeIf(channelId -> read.expiredLegacy(channelId, publishedAt));
            Retention remaining = read.at(publishedAt);
            frozenSecrets = secretsByType(remaining.secrets());
            resourceIds = Collections.unmodifiableMap(newResourceIds);
            integrationMap = Map.copyOf(newIntegrationMap);
            legacyMap = Map.copyOf(newLegacyMap);
            contestedLegacyChannels = Set.copyOf(contested);
            signingSecretsByType = frozenSecrets;
            retention = remaining;
        }
        integrationsRead |= integrations.complete() || !integrations.all().isEmpty();
        loadedIntegrations = integrations.all();
        loadedLegacyAgents = legacyAgents.all();

        int totalSecrets = frozenSecrets.values().stream().mapToInt(Set::size).sum();
        LOGGER.debugf("Channel target router refreshed: %d integrations, %d legacy, %d signing secrets across %d channel types",
                newIntegrationMap.size(), newLegacyMap.size(), totalSecrets, frozenSecrets.size());
        return integrations.complete() && legacyAgents.complete();
    }

    /**
     * Drops what earlier refreshes read of the integrations changed on this node
     * since. A change that arrives while this refresh reads stays noted for the
     * next one, which the invalidation makes due at once.
     */
    private void forgetChangedIntegrations() {
        Map<String, Object> changed = Map.copyOf(changedIntegrations);
        if (changed.isEmpty()) {
            return;
        }
        var stillValid = new LinkedHashMap<>(loadedIntegrations);
        stillValid.keySet().removeAll(changed.keySet());
        loadedIntegrations = stillValid;
        changed.forEach(changedIntegrations::remove);
    }

    /**
     * Which connectors an administrator has put into service. Field-injected so the
     * constructors keep their shape; null in hand-built tests, where all are
     * served.
     */
    @Inject
    LegacyConnectorApprovals legacyConnectorApprovals;

    private final Set<String> unapprovedConnectorsLogged = ConcurrentHashMap.newKeySet();

    private boolean mayServe(String agentId, Map<String, String> connector) {
        return legacyConnectorApprovals == null || legacyConnectorApprovals.mayServe(agentId, connector);
    }

    /** One agent's claim on a channel, and until when it may be served. */
    private record LegacyClaim(LegacyTarget target, long expiresAt) {
    }

    /**
     * Which of the agents whose legacy connectors name {@code channelId} is served.
     * One never takes the channel over from another: the agent this node served
     * there until now keeps it, and when it served none of them (the first load
     * after a start, say) nobody is. Which one was meant cannot be told, and the
     * order the agents happen to be listed in must not decide it.
     *
     * @return the claim to serve, or {@code null} for nobody
     */
    private LegacyClaim servedClaim(String channelId, List<LegacyClaim> claimants) {
        if (claimants.size() == 1) {
            return claimants.get(0);
        }
        LegacyTarget until = legacyMap.get(channelId);
        LegacyClaim incumbent = until == null
                ? null
                : claimants.stream().filter(claim -> claim.target().agentId().equals(until.agentId())).findFirst().orElse(null);
        List<String> agentIds = claimants.stream().map(claim -> sanitize(claim.target().agentId())).sorted().toList();
        if (legacyCollisionsLogged.add(channelId + agentIds + (incumbent == null ? "" : until.agentId()))) {
            LOGGER.errorf("The legacy Slack connectors of agents %s all name channel %s - %s. Remove the connector from all but one of them, "
                    + "or replace them with one channel integration", agentIds, sanitize(channelId),
                    incumbent == null ? "none of them is served" : "only agent " + sanitize(until.agentId()) + ", which had it first, is served");
        }
        return incumbent;
    }

    private static void poolSigningSecret(List<PooledSecret> pool, String channelType, String signingSecret, long expiresAt) {
        if (signingSecret != null && !signingSecret.isBlank()) {
            pool.add(new PooledSecret(channelType.toLowerCase(Locale.ROOT), signingSecret, expiresAt));
        }
    }

    /** The pool as frozen per-type sets. */
    private static Map<String, Set<String>> secretsByType(List<PooledSecret> pool) {
        var byType = new HashMap<String, Set<String>>();
        pool.forEach(secret -> byType.computeIfAbsent(secret.channelType(), k -> new HashSet<>()).add(secret.value()));
        var frozen = new HashMap<String, Set<String>>();
        byType.forEach((type, values) -> frozen.put(type, Set.copyOf(values)));
        return Map.copyOf(frozen);
    }

    /**
     * Every stored integration that routes anything. One that is no longer listed,
     * or whose document is gone, is neither read nor kept.
     */
    private Loaded<LoadedIntegration> loadIntegrations(long now, long secrets) {
        Map<String, LoadedIntegration> previous = loadedIntegrations;
        var read = new LinkedHashMap<String, LoadedIntegration>();
        var kept = new LinkedHashMap<String, LoadedIntegration>();
        List<DocumentDescriptor> descriptors;
        try {
            // Touch the registry outside the per-document catch: a registry that refuses
            // to construct (a duplicate or malformed type id) must surface as the WARN
            // below, not as one unreadable document per integration.
            channelTypes.ids();
            descriptors = descriptorStore.readDescriptors("ai.labs.channel",
                    "", 0, IDescriptorStore.NO_LIMIT, false);
        } catch (Exception e) {
            previous.values().forEach(integration -> keep(integration, now, secrets, kept));
            LOGGER.warnf(e, "Failed to load channel integration configs - %d of %d stay in use as last read", kept.size(), previous.size());
            return new Loaded<>(read, kept, false);
        }
        var unread = new ArrayList<String>();
        var replaced = new ArrayList<String>();
        Exception firstFailure = null;
        for (var descriptor : descriptors) {
            String id = null;
            String key = null;
            try {
                var resId = extractResourceId(descriptor.getResource());
                id = resId.getId();
                key = id + ":" + resId.getVersion();
                var config = channelStore.read(id, resId.getVersion());
                LoadedIntegration loaded = config == null ? null : load(id, key, config, now, secrets);
                if (loaded != null) {
                    read.put(id, loaded);
                }
            } catch (IResourceStore.ResourceNotFoundException gone) {
                LOGGER.debugf("Channel integration %s is listed but no longer stored", sanitize(id));
            } catch (Exception e) {
                firstFailure = firstFailure != null ? firstFailure : e;
                LoadedIntegration before = id == null ? null : previous.get(id);
                if (before != null && !before.key().equals(key)) {
                    replaced.add(sanitize(key));
                } else {
                    unread.add(sanitize(key));
                    keep(before, now, secrets, kept);
                }
            }
        }
        if (!unread.isEmpty()) {
            LOGGER.warnf("Could not read channel integration(s) %s - %d of them stay in use as last read, the others are not served: %s", unread,
                    kept.size(), sanitize(String.valueOf(firstFailure)));
        }
        if (!replaced.isEmpty()) {
            LOGGER.warnf("A newer version of channel integration(s) %s exists and could not be read - the version in use until now is no longer "
                    + "served: %s", replaced, sanitize(String.valueOf(firstFailure)));
        }
        return new Loaded<>(read, kept, unread.isEmpty() && replaced.isEmpty());
    }

    /**
     * Adds an entry of an earlier refresh to {@code kept}, unless there is none or
     * it is older than {@link #KEEP_UNREAD_MS}. After a vault change its
     * credentials are resolved again: a rotated or revoked secret must not stay in
     * use because an unrelated read failed.
     */
    private void keep(LoadedIntegration previous, long now, long secrets, Map<String, LoadedIntegration> kept) {
        if (previous == null || now - previous.readAt() > KEEP_UNREAD_MS) {
            return;
        }
        if (previous.secretGeneration() == secrets) {
            kept.put(previous.id(), previous);
            return;
        }
        try {
            LoadedIntegration again = load(previous.id(), previous.key(), previous.stored(), previous.readAt(), secrets);
            if (again != null) {
                kept.put(previous.id(), again);
            }
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Channel integration %s could not be resolved again after a vault change - it is not served", sanitize(previous.key()));
        }
    }

    /**
     * The router's copy of one stored integration, with its routing keys, or
     * {@code null} when it routes nothing.
     */
    private LoadedIntegration load(String id, String integrationKey, ChannelIntegrationConfiguration config, long readAt, long secrets) {
        if (config.getChannelType() == null) {
            return null;
        }
        // Deep-copy before resolving secrets so the store's
        // cached instance keeps vault references intact.
        // The keys come from the type's descriptor: channelId for Slack,
        // the resource id for a webhook (POST /integrations/webhook/{id},
        // unique by construction), an application key for a channel-less
        // integration of a type that declares one, none for email.
        var typeDescriptor = channelTypes.find(config.getChannelType());
        boolean connectionBacked = typeDescriptor.isPresent() && typeDescriptor.get().connectionBacked();
        var copy = deepCopyConfig(config);
        if (connectionBacked) {
            // Holds no secret: its credential is resolved per send from the
            // connection it names. Nothing is resolved from the vault, and keys
            // outside the type's allow-list are dropped BEFORE the routing keys
            // are read — save validation refuses them, but a direct store write
            // never ran it, and an undeclared key must not route either.
            keepAllowedKeysOnly(integrationKey, typeDescriptor.get(), copy);
        }
        List<String> routingKeys = channelTypes.routingKeys(config.getChannelType(), id, copy.getPlatformConfig());
        if (routingKeys.isEmpty()) {
            return null;
        }
        if (!connectionBacked) {
            resolvePlatformSecrets(integrationKey, copy);
            if (CHANNEL_TYPE_WEBHOOK.equalsIgnoreCase(config.getChannelType())) {
                vetWebhookSigningSecret(integrationKey, config, copy);
            }
            dropUnresolvedCredentials(integrationKey, copy);
        }
        // type:key — scoped to prevent cross-type suppression
        String typePrefix = copy.getChannelType().toLowerCase(Locale.ROOT) + ":";
        List<String> keys = routingKeys.stream().filter(key -> key != null && !key.isBlank()).map(key -> typePrefix + key).toList();
        return new LoadedIntegration(id, integrationKey, config, copy, keys, secrets, readAt);
    }

    /**
     * The legacy Slack connectors of every agent version that serves, for the
     * channels no integration covers.
     */
    private Loaded<LoadedLegacyAgent> loadLegacyAgents(long now, long secrets, Set<String> coveredChannelKeys) {
        Map<String, LoadedLegacyAgent> previous = loadedLegacyAgents;
        var read = new LinkedHashMap<String, LoadedLegacyAgent>();
        var kept = new LinkedHashMap<String, LoadedLegacyAgent>();
        List<AgentDeploymentStatus> statuses;
        try {
            statuses = servingAgents();
        } catch (Exception e) {
            previous.values().forEach(agent -> keepLegacy(agent, now, secrets, coveredChannelKeys, kept));
            LOGGER.warnf(e, "Failed to scan legacy ChannelConnectors - those of %d agent(s) stay in use as last read", kept.size());
            return new Loaded<>(read, kept, false);
        }
        var unread = new ArrayList<String>();
        var replaced = new ArrayList<String>();
        Exception firstFailure = null;
        for (AgentDeploymentStatus status : statuses) {
            if (status.getDescriptor() == null || status.getDescriptor().isDeleted()) {
                continue;
            }
            String agentId = status.getAgentId();
            try {
                AgentConfiguration agentConfig = agentStore.read(
                        agentId, status.getAgentVersion());
                if (agentConfig != null && agentConfig.getChannels() != null) {
                    List<ChannelConnector> connectors = agentConfig.getChannels();
                    var targets = legacyTargets(agentId, connectors, coveredChannelKeys);
                    read.put(agentId, new LoadedLegacyAgent(agentId, status.getAgentVersion(), connectors, targets, secrets, now));
                }
            } catch (IResourceStore.ResourceNotFoundException gone) {
                LOGGER.debugf("Deployed agent %s is no longer stored", sanitize(agentId)); // it routes nothing
            } catch (Exception e) {
                firstFailure = firstFailure != null ? firstFailure : e;
                LoadedLegacyAgent before = previous.get(agentId);
                if (before != null && !Objects.equals(before.agentVersion(), status.getAgentVersion())) {
                    replaced.add(sanitize(agentId + ":" + status.getAgentVersion()));
                } else {
                    unread.add(sanitize(agentId));
                    keepLegacy(before, now, secrets, coveredChannelKeys, kept);
                }
            }
        }
        if (!unread.isEmpty()) {
            LOGGER.warnf("Could not read deployed agent(s) %s for the legacy channel scan - the connectors of %d stay in use as last read: %s",
                    unread, kept.size(), sanitize(String.valueOf(firstFailure)));
        }
        if (!replaced.isEmpty()) {
            LOGGER.warnf("Another version of agent(s) %s is deployed now and could not be read for the legacy channel scan - the connectors of the "
                    + "version read before are no longer served: %s", replaced, sanitize(String.valueOf(firstFailure)));
        }
        return new Loaded<>(read, kept, unread.isEmpty() && replaced.isEmpty());
    }

    /** {@link #keep} for the legacy connectors of one agent. */
    private void keepLegacy(LoadedLegacyAgent previous, long now, long secrets, Set<String> coveredChannelKeys,
                            Map<String, LoadedLegacyAgent> kept) {
        if (previous == null || now - previous.readAt() > KEEP_UNREAD_MS) {
            return;
        }
        if (previous.secretGeneration() == secrets) {
            kept.put(previous.agentId(), previous);
            return;
        }
        try {
            kept.put(previous.agentId(), new LoadedLegacyAgent(previous.agentId(), previous.agentVersion(), previous.connectors(),
                    legacyTargets(previous.agentId(), previous.connectors(), coveredChannelKeys), secrets, previous.readAt()));
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "The legacy connectors of agent %s could not be read again after a vault change - they are not served",
                    sanitize(previous.agentId()));
        }
    }

    /** Channel id → target of an agent's legacy Slack connectors. */
    private Map<String, LegacyTarget> legacyTargets(String agentId, List<ChannelConnector> connectors, Set<String> coveredChannelKeys) {
        var targets = new HashMap<String, LegacyTarget>();
        for (ChannelConnector connector : connectors) {
            if (connector.getType() == null || !connector.getType().toString().equalsIgnoreCase(CHANNEL_TYPE_SLACK)
                    || connector.getConfig() == null) {
                continue;
            }
            String chId = connector.getConfig().get("channelId");
            if (chId == null || coveredChannelKeys.contains(CHANNEL_TYPE_SLACK + ":" + chId)) {
                continue;
            }
            if (!mayServe(agentId, connector.getConfig())) {
                if (unapprovedConnectorsLogged.add(agentId + ":" + chId)) {
                    LOGGER.warnf("The legacy Slack connector of agent %s for channel %s is not served: %s. Or an administrator creates "
                            + "a channel integration with platformConfig.teamId for the channel", sanitize(agentId), sanitize(chId),
                            legacyConnectorApprovals.isBarred(connector.getConfig())
                                    ? "its author may know its signing secret and can change the value of its bot token. Move the token to a secret "
                                            + "an administrator stores in the shared vault"
                                    : "no administrator has put it into service. An administrator deploys that version of the agent with "
                                            + "approveChannels=true");
                }
                continue;
            }
            String legacyKey = "legacy:" + agentId + ":" + chId;
            // The agent's own configuration, so its grant: a secret the agent is not
            // granted is not resolved for its connector, whatever the deploy gate did.
            SecretAccess access = SecretAccess.agent(agentId);
            String bt = usableCredential(legacyKey, KEY_BOT_TOKEN, connector.getConfig().get(KEY_BOT_TOKEN), access);
            String ss = usableCredential(legacyKey, KEY_SIGNING_SECRET, connector.getConfig().get(KEY_SIGNING_SECRET), access);
            String gid = connector.getConfig().get("groupId");
            targets.put(chId, new LegacyTarget(agentId, bt, ss, gid != null && !gid.isBlank() ? gid : null));
        }
        return targets;
    }

    /**
     * The distinct integrations per type in {@code index}, each ordered by its
     * lowest key — so an integration indexed under several keys is listed once, and
     * one that lost every key to a colliding integration (save validation refuses
     * that, an import does not) is not listed at all, as it is not routable.
     */
    private static Map<String, List<ChannelIntegrationConfiguration>> distinctByType(
                                                                                     Map<String, ChannelIntegrationConfiguration> index) {
        var lowestKey = new IdentityHashMap<ChannelIntegrationConfiguration, String>();
        index.forEach((key, integration) -> lowestKey.merge(integration, key, (a, b) -> a.compareTo(b) <= 0 ? a : b));
        var byType = new HashMap<String, List<ChannelIntegrationConfiguration>>();
        lowestKey.entrySet().stream()
                .sorted(Map.Entry.comparingByValue())
                .forEach(entry -> {
                    // The integration's own type, not a parse of the key: a stored type may
                    // itself contain ':' (a fork's adapter), and splitting at the first one
                    // would file it under the wrong type and hide it from every scan.
                    String key = entry.getValue();
                    String type = entry.getKey().getChannelType() != null
                            ? entry.getKey().getChannelType().toLowerCase(Locale.ROOT)
                            : key.substring(0, key.indexOf(':'));
                    byType.computeIfAbsent(type, k -> new ArrayList<>()).add(entry.getKey());
                });
        var frozen = new HashMap<String, List<ChannelIntegrationConfiguration>>();
        byType.forEach((type, list) -> frozen.put(type, List.copyOf(list)));
        return Map.copyOf(frozen);
    }

    /**
     * Deep-copy a config so that secret resolution does not mutate the store's
     * cached instance (which must retain {@code ${vault:...}} references for the
     * REST API).
     * <p>
     * <b>Invariant:</b> {@code ChannelTarget} instances are shared by reference
     * between the copy and the original. The router must never mutate target
     * objects — they are read-only after construction. If a future change needs
     * per-target secret resolution, targets must be deep-copied too.
     */
    private ChannelIntegrationConfiguration deepCopyConfig(ChannelIntegrationConfiguration src) {
        var copy = new ChannelIntegrationConfiguration();
        copy.setName(src.getName());
        copy.setChannelType(src.getChannelType());
        copy.setDefaultTargetName(src.getDefaultTargetName());
        // The proof a save recorded: without it a saved binding would be re-proven
        // after
        // every restart.
        copy.setKeyProof(src.getKeyProof());
        copy.setPlatformConfig(new HashMap<>(src.getPlatformConfig()));
        if (src.getEmailControl() != null) {
            copy.setEmailControl(src.getEmailControl().copy());
        }
        if (src.getTargets() != null) {
            copy.setTargets(new ArrayList<>(src.getTargets()));
        }
        return copy;
    }

    /**
     * Resolves the vault references of the {@link #CREDENTIAL_KEYS} only. Every
     * other value is kept verbatim: a reference in one stays literal text. A Slack
     * bot token whose secret may not be sent to Slack is removed rather than
     * resolved.
     */
    private void resolvePlatformSecrets(String integrationKey, ChannelIntegrationConfiguration config) {
        Map<String, String> resolved = new HashMap<>(config.getPlatformConfig());
        for (String key : CREDENTIAL_KEYS) {
            if (!resolved.containsKey(key)) {
                continue;
            }
            String raw = resolved.get(key);
            if (KEY_BOT_TOKEN.equals(key) && CHANNEL_TYPE_SLACK.equalsIgnoreCase(config.getChannelType())
                    && !botTokenMayGoToSlack(integrationKey, raw)) {
                resolved.remove(key);
                continue;
            }
            resolved.put(key, resolveSecret(raw));
        }
        config.setPlatformConfig(resolved);
    }

    /**
     * Removes credentials whose vault reference did not resolve, for every channel
     * type. The resolver passes such a reference through unchanged, and its text is
     * public: kept as a signing secret it would let anyone who read the
     * configuration sign requests. A Slack integration without a usable signing
     * secret authenticates nothing, which is the point.
     */
    private void dropUnresolvedCredentials(String integrationKey, ChannelIntegrationConfiguration config) {
        // getPlatformConfig() hands out a copy: edit it, then set it back.
        Map<String, String> resolved = config.getPlatformConfig();
        for (String key : CREDENTIAL_KEYS) {
            String value = resolved.get(key);
            if (value != null && SecretReference.isVaultReference(value)) {
                resolved.remove(key);
                warnUnusable(integrationKey, key, "does not resolve to a vault value", false);
            }
        }
        config.setPlatformConfig(resolved);
    }

    /**
     * Removes every {@code platformConfig} key a connection-backed type does not
     * declare, warning once per integration version and key. Values are never
     * resolved, so whatever such a key held stays out of the router's cache.
     */
    private void keepAllowedKeysOnly(String integrationKey, ChannelTypeDescriptor descriptor,
                                     ChannelIntegrationConfiguration config) {
        Set<String> allowed = descriptor.allowedPlatformConfigKeys().orElse(Set.of());
        Map<String, String> kept = config.getPlatformConfig();
        for (String key : new TreeSet<>(kept.keySet())) {
            if (!allowed.contains(key)) {
                kept.remove(key);
                warnUnusable(integrationKey, key, "is not a " + descriptor.id() + " setting (" + descriptor.id()
                        + " credentials come from the named connection)", false);
                // Counted once per integration version and key — not on every refresh,
                // which would make the counter measure refresh frequency.
                if (droppedKeyCounted.add(integrationKey + "/" + key)) {
                    channelTypes.recordDroppedKey(descriptor.id());
                }
            }
        }
        config.setPlatformConfig(kept);
    }

    /**
     * The resolved value of one legacy credential, or {@code null} when it is
     * absent, unresolved, not granted to the agent, or a bot token that may not go
     * to Slack.
     */
    private String usableCredential(String integrationKey, String key, String raw, SecretAccess access) {
        if (KEY_BOT_TOKEN.equals(key) && !botTokenMayGoToSlack(integrationKey, raw)) {
            return null;
        }
        String value;
        try {
            value = raw == null || raw.isBlank() ? null : secretResolver.resolveValue(raw, access);
        } catch (SecretResolver.SecretNotGrantedException e) {
            warnUnusable(integrationKey, key, "could not be resolved for this agent (" + sanitize(e.getMessage()) + ")", true);
            return null;
        } catch (RuntimeException e) {
            LOGGER.warn("Failed to resolve secret", e);
            return null;
        }
        if (value != null && SecretReference.isVaultReference(value)) {
            warnUnusable(integrationKey, key, "does not resolve to a vault value", false);
            return null;
        }
        return value;
    }

    /**
     * Whether the secret behind a Slack bot token reference may be sent to the
     * Slack Web API under its {@code allowedHosts}. The destination is
     * {@link SlackConfig#getApiBaseUrl()} — the base URL the Slack client really
     * sends to — not a fixed slack.com, so a secret allowed only at slack.com is
     * withheld when {@code eddi.slack.api-base-url} points elsewhere. A plaintext
     * token is not the vault's business and passes.
     */
    private boolean botTokenMayGoToSlack(String integrationKey, String raw) {
        if (raw == null || !SecretReference.isVaultReference(raw)) {
            return true;
        }
        try {
            // Every reference in the value, not just the first: the resolver expands all
            // of them, so a token written as "${vault:a}${vault:b}" sends both secrets.
            List<String> references = List.copyOf(VaultHostAllowlist.referencesIn(List.of(raw)));
            vaultHostAllowlist.requireAllowed(references, slackConfig.getApiBaseUrl(),
                    "Slack integration " + integrationKey + " bot token");
            return true;
        } catch (VaultHostAllowlist.HostNotAllowedException e) {
            warnUnusable(integrationKey, KEY_BOT_TOKEN,
                    "may not be sent to the Slack Web API host (eddi.slack.api-base-url) (" + e.getMessage() + ")", true);
            return false;
        }
    }

    /**
     * @param security
     *            a refusal of a destination, tagged {@code [SECURITY]} for the
     *            operators who alert on it; an unresolved secret is a missing
     *            value, not that
     * @return whether this was the first warning for that integration version and
     *         key
     */
    private boolean warnUnusable(String integrationKey, String key, String problem, boolean security) {
        if (unusableCredentialWarned.add(integrationKey + "/" + key)) {
            // The key is the stored document's, not a constant: sanitized like the id.
            LOGGER.warnf("%sChannel integration %s: its %s %s - it is not used until that is fixed", security ? "[SECURITY] " : "",
                    sanitize(integrationKey), sanitize(key), problem);
            return true;
        }
        return false;
    }

    /**
     * Strips a webhook signing secret the endpoint must not trust: one stored in
     * plaintext (save-time validation refuses it, but a ZIP import or a direct
     * store write does not pass through that) or shorter than
     * {@link #MIN_WEBHOOK_SECRET_LENGTH} once resolved. With no secret the verifier
     * answers 401 to every request, so the integration fails closed instead of
     * authenticating with a guessable key. Warned about once per integration
     * version (and again after a vault secret changes).
     */
    private void vetWebhookSigningSecret(String integrationKey, ChannelIntegrationConfiguration stored,
                                         ChannelIntegrationConfiguration resolved) {
        String raw = stored.getPlatformConfig() == null ? null : stored.getPlatformConfig().get("signingSecret");
        String secret = resolved.getPlatformConfig().get("signingSecret");
        if (raw == null || raw.isBlank()) {
            return;
        }
        String problem = null;
        if (!raw.trim().startsWith("${vault:")) {
            problem = "is stored in plaintext (it must be a ${vault:...} reference)";
        } else if (secret != null && (secret.equals(raw) || secret.strip().equals(raw.strip()) || secret.contains("${vault:"))) {
            // Resolution leaves a reference it cannot resolve unchanged (also one with
            // surrounding whitespace). It is long enough to pass the length check, and
            // it is public knowledge - never a key.
            problem = "does not resolve to a vault value";
        } else if (secret != null && secret.length() < MIN_WEBHOOK_SECRET_LENGTH) {
            problem = "is shorter than " + MIN_WEBHOOK_SECRET_LENGTH + " characters";
        }
        if (problem == null) {
            return;
        }
        Map<String, String> without = resolved.getPlatformConfig();
        without.remove("signingSecret");
        resolved.setPlatformConfig(without);
        if (weakWebhookSecretWarned.add(integrationKey)) {
            weakWebhookSecretWarnings.incrementAndGet();
            LOGGER.warnf("Webhook integration %s: its signing secret %s - every request to it is refused (401) until it is fixed",
                    sanitize(integrationKey), problem);
        }
    }

    /** Test seam: weak-secret warnings logged so far. */
    int weakWebhookSecretWarningsLogged() {
        return weakWebhookSecretWarnings.get();
    }

    /**
     * A channel integration's platform credentials (bot token, signing secret) are
     * used by the channel adapter, not by the agent it routes to, and the agent
     * grant has never governed them (see {@link SecretAccess}). A legacy
     * connector's are different: they are part of an agent's configuration and are
     * resolved with that agent's grant ({@link #legacyTargets}).
     */
    private static final SecretAccess CHANNEL_CREDENTIALS = SecretAccess.outsideAgentGrants("channel integration");

    private String resolveSecret(String value) {
        if (value == null || value.isBlank())
            return null;
        try {
            return secretResolver.resolveValue(value, CHANNEL_CREDENTIALS);
        } catch (Exception e) {
            LOGGER.warn("Failed to resolve secret", e);
            return null;
        }
    }

    // ─── Inner types ───────────────────────────────────────────────────────────

    /**
     * Result of target resolution — includes the matched target, the message with
     * trigger keyword stripped, and (optionally) resolved credentials.
     */
    public record ResolvedTarget(
            ChannelTarget target,
            String strippedMessage,
            ChannelIntegrationConfiguration integration,
            String legacyBotToken,
            String legacySigningSecret) {
        /** Get bot token — from integration or legacy. */
        public String botToken() {
            if (integration != null) {
                return integration.getPlatformConfig().get("botToken");
            }
            return legacyBotToken;
        }

        /** Get signing secret — from integration or legacy. */
        public String signingSecret() {
            if (integration != null) {
                return integration.getPlatformConfig().get("signingSecret");
            }
            return legacySigningSecret;
        }
    }

    /**
     * A signing secret and the integration it belongs to — {@code null} name for a
     * legacy per-agent connector. Holds a resolved secret: never log or serialize.
     */
    public record SigningIdentity(String integrationName, String signingSecret) {
        @Override
        public String toString() {
            return "SigningIdentity[integrationName=" + integrationName + "]";
        }
    }

    /**
     * Backward-compatible representation of a legacy ChannelConnector entry.
     */
    record LegacyTarget(String agentId, String botToken, String signingSecret, String groupId) {
        ChannelTarget toChannelTarget() {
            var target = new ChannelTarget();
            target.setName("default");
            if (groupId != null) {
                target.setType(ChannelTarget.TargetType.GROUP);
                target.setTargetId(groupId);
            } else {
                target.setType(ChannelTarget.TargetType.AGENT);
                target.setTargetId(agentId);
            }
            return target;
        }
    }
}
