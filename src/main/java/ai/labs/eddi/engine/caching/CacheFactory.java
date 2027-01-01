/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.caching;

import ai.labs.eddi.engine.cluster.ClusterConfig;
import ai.labs.eddi.engine.cluster.ClusterMessageSigner;
import ai.labs.eddi.engine.cluster.KvKeys;
import ai.labs.eddi.engine.cluster.NatsSharedStateFactory;
import ai.labs.eddi.engine.cluster.SharedBucket;
import ai.labs.eddi.engine.cluster.events.ClusterEvent;
import ai.labs.eddi.engine.cluster.events.IClusterEventBus;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Creates and registers the named caches. Every cache is a size-bounded
 * Caffeine cache wrapped in {@link CacheImpl}: {@link #getCache(String)} has no
 * default expiry, {@link #getCache(String, Duration)} expires entries a TTL
 * after their last write, and either kind honours a per-entry lifespan. A
 * {@code null} cache name selects the cache {@code local}. In cluster mode
 * ({@code eddi.messaging.type=nats}) a few caches are wrapped to be shared
 * ({@link #SHARED_BUCKETS}) or to announce their changes to the other nodes
 * ({@link #INVALIDATED}); every other cache stays node-local.
 */
@ApplicationScoped
public class CacheFactory implements ICacheFactory, ClusterInvalidatingCache.Announcer {

    /**
     * Discord interaction and webhook-event de-duplication (Discord retries an
     * event it saw no 2xx for, and an interaction id must never run twice).
     */
    public static final String DISCORD_INTERACTION_DEDUP = "discord-interaction-dedup";

    /**
     * Discord thread → group conversation id, so a command in a group thread
     * continues that thread's discussion on any node.
     */
    public static final String DISCORD_GROUP_THREADS = "discord-group-threads";

    /**
     * Discord thread → the target its first command chose. Its own cache, unlike
     * the other channels' {@code channel-thread-locks}: it fails closed (two nodes
     * handing the same thread different targets, from node-local copies during an
     * outage, would run two conversations in it) and lives as long as the thread's
     * group discussion link does.
     */
    public static final String DISCORD_THREAD_TARGETS = "discord-thread-targets";

    /**
     * Bot Connector activity de-duplication (Teams retries a delivery it saw no 2xx
     * for).
     */
    public static final String TEAMS_ACTIVITY_DEDUP = "teams-activity-dedup";

    private final ConcurrentHashMap<String, Cache<?, ?>> caches = new ConcurrentHashMap<>();

    // ---- cluster mode (eddi.messaging.type=nats) ----
    //
    // Field-injected so the many tests that build this factory with `new` keep the
    // node-local behaviour: with clusterConfig null — or in-memory mode — every
    // cache is exactly what it always was.

    /**
     * Caches that hold state rather than copies, and are therefore shared by every
     * node through a KV bucket (name → bucket): replay nonces, A2A task mappings,
     * paginated tool responses, Slack, webhook, Discord and Teams event
     * de-duplication, channel thread locks, and knowledge-base ingestion statuses,
     * which a poll may ask any node for.
     */
    static final Map<String, String> SHARED_BUCKETS = Map.ofEntries(
            Map.entry("nonce-replay-protection", "NONCES"),
            Map.entry("a2aTaskMapping", "A2A_TASKS"),
            Map.entry("a2aTaskMapping:context", "A2A_CONTEXTS"),
            Map.entry("a2aTaskMapping:erasing", "A2A_ERASING"),
            Map.entry("a2aTaskMapping:index", "A2A_INDEX"),
            Map.entry("paginated-tool-responses", "TOOL_PAGES"),
            Map.entry("slack-event-dedup", "DEDUP"),
            Map.entry("webhook-event-dedup", "DEDUP"),
            Map.entry(DISCORD_INTERACTION_DEDUP, "DEDUP"),
            // Its own bucket: a bucket's age is the first registrant's, and these links
            // live a week while channel-thread-locks live a day.
            Map.entry(DISCORD_GROUP_THREADS, "DISCORD_GROUPS"),
            Map.entry(DISCORD_THREAD_TARGETS, "DISCORD_TARGETS"),
            Map.entry(TEAMS_ACTIVITY_DEDUP, "DEDUP"),
            Map.entry("channel-thread-locks", "CHANNEL"),
            // The group discussion each Slack thread started: lives as long as the
            // thread locks, so it shares their bucket; its keys are prefixed.
            Map.entry("slack-thread-discussions", "CHANNEL"),
            Map.entry("rag-ingestion-status", "RAG_INGESTION"));

    /**
     * Node-local copies of database state that the other nodes must drop when this
     * node changes them (eviction events), with a TTL backstop for the two that had
     * none.
     */
    static final Set<String> INVALIDATED = Set.of("agentTriggers", "userConversations", "conversationState",
            "gdprProcessingRestrictions", "slack-thread-nonparticipants");

    @Inject
    ClusterConfig clusterConfig;

    @Inject
    Instance<NatsSharedStateFactory> natsSharedState;

    @Inject
    Instance<IClusterEventBus> clusterEvents;

    /**
     * Cluster mode: keys an eviction's key hash with the signing key when one is
     * set (B5) — a plain SHA-256 of a key that contains a user id is reversible by
     * dictionary for anyone who reads NATS. Field-injected; null in tests.
     */
    @Inject
    Instance<ClusterMessageSigner> clusterSigner;

    /**
     * Key text to its keyed hash, like {@link #keyHashes}; used only with a signing
     * key.
     */
    private final Cache<String, String> keyedHashes = Caffeine.newBuilder().maximumSize(KEY_HASH_MEMO_SIZE).build();

    private final AtomicBoolean subscribed = new AtomicBoolean();

    /**
     * Key text to its hash, for {@link #evictLocal}. An eviction event names the
     * key only by hash, so every cached key has to be hashed to find it — a SHA-256
     * per key per event, on the event bus's dispatch thread, for every cache write
     * anywhere in the cluster. Remembering the hashes turns all but the first event
     * into map lookups. Bounded; a forgotten hash is simply computed again.
     */
    private final Cache<String, String> keyHashes = Caffeine.newBuilder().maximumSize(KEY_HASH_MEMO_SIZE).build();

    static final long KEY_HASH_MEMO_SIZE = 100_000L;

    /**
     * Cluster mode: the shared wrapper of each local cache, by the same key as the
     * local cache. One wrapper per cache, because its record of the keys that live
     * on this node only must be seen by every caller of that cache.
     */
    private final Map<String, ICache<?, ?>> sharedWrappers = new ConcurrentHashMap<>();

    private boolean clustered() {
        return clusterConfig != null && clusterConfig.isNats();
    }

    /**
     * Whether {@code cacheName} is a shared cache that refuses (throws
     * {@code ClusterUnavailableException}) instead of answering from a node-local
     * copy while the cluster's shared state is unreachable, under
     * {@code eddi.cluster.degraded.nonces=reject} (the Discord group-thread links
     * do so under either setting).
     * <p>
     * {@code slack-event-dedup} is left out on purpose. Its lookup runs after an
     * admission permit was taken for the event, and a refusal there would leave the
     * permit held. While the shared state is unreachable a repeated Slack delivery
     * can therefore be answered once per node.
     */
    public static boolean failsClosed(String cacheName) {
        return "nonce-replay-protection".equals(cacheName) || WEBHOOK_DEDUP.equals(cacheName) || DISCORD_INTERACTION_DEDUP.equals(cacheName)
                || DISCORD_GROUP_THREADS.equals(cacheName) || DISCORD_THREAD_TARGETS.equals(cacheName)
                || TEAMS_ACTIVITY_DEDUP.equals(cacheName);
    }

    @SuppressWarnings("unchecked")
    private <K, V> ICache<K, V> clusterAware(String name, String localKey, Duration ttl, ICache<K, V> local) {
        if (!clustered()) {
            return local;
        }
        String bucket = SHARED_BUCKETS.get(name);
        if (bucket != null) {
            Duration bucketTtl = ttl != null ? ttl : defaultSharedTtl(name);
            // Replay protection fails closed (B4): signed-envelope nonces, and the webhook
            // delivery de-duplication, which is the only replay protection of the github
            // and
            // generic-hmac schemes — a node-local fallback let a captured delivery be
            // replayed
            // against another node while NATS was down.
            // Discord's interaction de-duplication too: a redelivered interaction that
            // reached another node would otherwise run a second agent turn. And the
            // Discord group-thread links: their claims are what keeps two nodes from
            // starting two discussions in one thread, which node-local copies cannot. The
            // Teams activity claim too: a Bot Connector redelivery reaching a node that
            // could check only its own cache would run the same activity as a second
            // agent turn.
            // The Discord group-thread links fail closed whatever the setting says: a claim
            // granted from one node's copy during an outage is a second discussion in the
            // thread, and there is nothing to replay after recovery (an existing shared
            // value wins), so the "local" choice (which exists for replay protection that
            // can tolerate it) does not apply to them.
            boolean failClosed = DISCORD_GROUP_THREADS.equals(name) || DISCORD_THREAD_TARGETS.equals(name)
                    || failsClosed(name) && ClusterConfig.REJECT.equals(clusterConfig.degradedNonces());
            return (ICache<K, V>) sharedWrappers.computeIfAbsent(localKey,
                    k -> new SharedKvCache<>(local, natsSharedState.get().bucket(new SharedBucket(bucket, bucketTtl, -1)), failClosed));
        }
        if (INVALIDATED.contains(name)) {
            subscribeOnce();
            return new ClusterInvalidatingCache<>(local, this);
        }
        return local;
    }

    private Duration defaultSharedTtl(String name) {
        if ("a2aTaskMapping:erasing".equals(name)) {
            // The GDPR erasure marker: shared so every node refuses the principal's
            // A2A writes while the cascade runs, and short-lived by design.
            return Duration.ofMinutes(5);
        }
        if (name.startsWith("a2aTaskMapping")) {
            return clusterConfig.a2aTaskTtl();
        }
        if ("paginated-tool-responses".equals(name)) {
            return Duration.ofMinutes(15);
        }
        return Duration.ofHours(1);
    }

    private void subscribeOnce() {
        if (!subscribed.compareAndSet(false, true)) {
            return;
        }
        IClusterEventBus events = clusterEvents.get();
        events.subscribe(ClusterEvent.CACHE_EVICT, e -> evictLocal(e.getString("cache"), e.getString("key")));
        events.subscribe(ClusterEvent.CACHE_CLEAR, e -> clearLocal(e.getString("cache")));
        events.onResync(() -> INVALIDATED.forEach(this::clearLocal));
    }

    /** The cache whose shared bucket fails closed with the replay nonces (B4). */
    static final String WEBHOOK_DEDUP = "webhook-event-dedup";

    private ClusterMessageSigner signer() {
        return clusterSigner != null && clusterSigner.isResolvable() ? clusterSigner.get() : null;
    }

    @Override
    public void evicted(String cacheName, Object key) {
        // The memos hold the raw key text (it can carry a user id): forget it with the
        // entry
        keyHashes.invalidate(String.valueOf(key));
        keyedHashes.invalidate(String.valueOf(key));
        ClusterMessageSigner signer = signer();
        String keyed = signer == null ? null : signer.keyedHash(String.valueOf(key));
        clusterEvents.get().publish(ClusterEvent.CACHE_EVICT,
                Map.of("cache", cacheName, "key", keyed != null ? keyed : KvKeys.hashed(String.valueOf(key))));
    }

    @Override
    public void cleared(String cacheName) {
        clusterEvents.get().publish(ClusterEvent.CACHE_CLEAR, Map.of("cache", cacheName));
    }

    /** Drops a key another node changed — matched by hash, never sent in clear. */
    void evictLocal(String cacheName, String keyHash) {
        if (cacheName == null || keyHash == null) {
            return;
        }
        // A keyed hash (k_) comes from a node with the signing key, a plain one (h_)
        // from a
        // node without it — an older one during a rolling upgrade: match whichever
        // arrived.
        ClusterMessageSigner signer = keyHash.startsWith("k_") ? signer() : null;
        if (keyHash.startsWith("k_") && (signer == null || !signer.isSigning())) {
            return; // cannot be matched here; the TTL backstop and resyncs cover it
        }
        caches.forEach((registered, cache) -> {
            if (registered.equals(cacheName) || registered.startsWith(cacheName + ":ttl=")) {
                cache.asMap().keySet().removeIf(k -> signer != null
                        ? keyHash.equals(keyedHashes.get(String.valueOf(k), signer::keyedHash))
                        : keyHashes.get(String.valueOf(k), KvKeys::hashed).equals(keyHash));
            }
        });
    }

    void clearLocal(String cacheName) {
        if (cacheName == null) {
            return;
        }
        caches.forEach((registered, cache) -> {
            if (registered.equals(cacheName) || registered.startsWith(cacheName + ":ttl=")) {
                cache.invalidateAll();
            }
        });
    }

    // Cache size configs (previously in infinispan-embedded.xml).
    //
    // Keyed by string on purpose — this is a registry, and importing the service
    // classes that request each cache would point the dependency the wrong way.
    // CacheFactoryTest binds the entries that have a named constant
    // (GdprComplianceService.RESTRICTION_CACHE_NAME,
    // TenantQuotaService.QUOTA_CACHE_NAME) back to it, so renaming one without
    // updating this map fails there rather than silently reverting that cache to
    // DEFAULT_MAX_SIZE.
    private static final Map<String, Long> CACHE_SIZES = Map.ofEntries(
            Map.entry("userConversations", 10_000L),
            Map.entry("agentTriggers", 1_000L),
            Map.entry("conversationState", 1_000L),
            Map.entry("local", 1_000L),
            Map.entry("parser", 1_000L),

            // Tool-result entries are partitioned per user (see ToolCacheService),
            // so the keyspace is multiplied by the number of active users and the
            // 1_000 default would thrash.
            Map.entry("tool-results", 10_000L),

            // One entry holds an entire oversized tool response split into pages, so
            // entries are large. The 15-minute TTL is the primary eviction path here;
            // this cap only exists to bound memory if pages are produced faster than
            // they age out.
            Map.entry("paginated-tool-responses", 1_000L),

            // Keyed by userId like "userConversations", so the keyspace is the number
            // of ACTIVE users rather than a fixed set: at the 1_000 default a
            // deployment with a few thousand concurrent users thrashes precisely under
            // load, and Caffeine's W-TinyLFU then rejects the newly inserted key
            // rather than an old one (see RATE_SIZED_EVICTION_HEADROOM). A miss is not
            // an error, so nothing would log it — the per-turn store round trip on the
            // hottest path in the system would simply come back. One Boolean per user.
            Map.entry("gdprProcessingRestrictions", 10_000L),

            // Keyed by "type:channelId:targetName", so occupancy is channels times
            // observers — a live population, not a fixed set. At the 1_000 default
            // an eviction is not a miss that simply reloads: a dropped window
            // restarts the daily allowance AND clears the cooldown, because a window
            // rebuilt from nothing has lastResponseEpochSeconds == 0 and ObserveGate
            // skips the cooldown check entirely for that. Evicting under load is
            // therefore the one moment an observer would be least rate-limited.
            Map.entry("channel-observe-windows", 10_000L),

            // Keyed by tenantId, and tenants are few even in multi-tenant deployments.
            // Listed rather than left to the default so the sizing sits on record next
            // to the per-user caches above.
            Map.entry("tenantQuotas", 1_000L),

            // RagIngestionService: a status and at most one warning per ingestion of
            // the last hour, under two keys. The two caches this replaced held 10_000
            // each; at the 1_000 default a busy hour would forget ingestions still
            // being polled, and the poll would answer 404.
            Map.entry("rag-ingestion-status", 20_000L),

            // Floor only — the real capacity is derived from the TTL the cache is
            // asked for, see RATE_SIZED_CACHES. This entry applies solely if something
            // ever takes the nonce cache from the size-only getCache(name) overload.
            Map.entry("nonce-replay-protection", 100_000L),

            // Floor only, like the nonce cache - the real capacity is derived from the
            // TTL, see RATE_SIZED_CACHES. Shared by every webhook integration and
            // holding up to two keys per delivery, and for the github / generic-hmac
            // schemes the only replay protection there is: at the 1_000 default ~500
            // deliveries in the 10-minute window from one tenant's integration
            // evicted another's keys, and a captured request then ran again.
            Map.entry("webhook-event-dedup", 10_000L),

            // Floor only, like the webhook cache - the real capacity is derived from the
            // TTL, see RATE_SIZED_CACHES. One key per verified Discord interaction or event
            // for its 10-minute window, shared by every Discord integration of the
            // deployment; an evicted key lets a redelivery run a second turn.
            Map.entry(DISCORD_INTERACTION_DEDUP, 10_000L),

            // One key per Discord thread that runs a group discussion, kept for a week. An
            // evicted link is a missing link: the thread's next command starts a second
            // discussion, even while the first is still waiting for a person. Each entry
            // is two ids (about 200 bytes with the key), so the cap is set far beyond the
            // traffic it serves - 7 days of a new group thread every 6 seconds - rather
            // than near it; in a cluster the link is in its NATS bucket, which has no
            // entry cap.
            Map.entry(DISCORD_GROUP_THREADS, 100_000L),

            // One key per Discord thread that answered a command, kept for a week like the
            // group link. An evicted target is a missing target: the thread's next command
            // routes by its own trigger again.
            Map.entry(DISCORD_THREAD_TARGETS, 100_000L),

            // Floor only, like the webhook cache - the real capacity is derived from
            // the TTL, see RATE_SIZED_CACHES. Every event of every Slack app takes a
            // key, and every message one more; at the 1,000 default a busy channel
            // evicted keys before Slack's retries (after 1 and 5 minutes) arrived, and
            // the retry was processed a second time.
            Map.entry("slack-event-dedup", 10_000L),

            // SlackEventHandler: "this user has no part in this thread", 5 minutes.
            // Keyed by channel, thread and user, so occupancy is the human threads
            // active in that window times their posters.
            Map.entry("slack-thread-nonparticipants", 10_000L),

            // ChannelTargetRouter's thread target locks, 24 hours (node-local outside
            // cluster mode). A lock is written for every thread the bot handles,
            // every top-level DM message included, and it is the only record that
            // lets the bot answer an unmentioned reply from anyone but the thread's
            // starter. At the 1,000 default a busy deployment dropped new locks
            // within the day (the admission filter keeps the older keys), and
            // colleagues' replies in a thread the bot was mentioned in were ignored.
            Map.entry("channel-thread-locks", 50_000L),

            // SlackEventHandler: the group discussion each Slack thread started, 24
            // hours like the thread locks, so an unmentioned reply continues it. One
            // entry per thread a group discussion was started in.
            Map.entry("slack-thread-discussions", 50_000L),

            // Floor only, like the Slack cache - the real capacity is derived from the
            // TTL, see RATE_SIZED_CACHES. One key per verified Teams activity, shared by
            // every Teams integration; within a Bot Connector token's lifetime it is the
            // only replay control, so a key evicted early lets a captured request run
            // again.
            Map.entry(TEAMS_ACTIVITY_DEDUP, 10_000L));

    private static final long DEFAULT_MAX_SIZE = 1_000L;

    /**
     * Peak sustained rate of signed A2A envelopes the nonce cache is sized to
     * survive, in requests per second.
     */
    public static final int NONCE_PEAK_SIGNED_RPS = 300;

    /**
     * Peak sustained rate of dedup keys the webhook cache is sized to hold, per
     * second across ALL webhook integrations (a delivery writes up to two keys, so
     * this is 50 deliveries per second). The webhook handler refuses new deliveries
     * once the cache is half full instead of evicting, see
     * {@code WebhookEventHandler.DEDUP_REFUSE_AT}.
     */
    public static final int WEBHOOK_PEAK_DEDUP_KEYS_PER_SECOND = 100;

    /**
     * Peak sustained rate of dedup keys the Slack event cache is sized to hold, per
     * second across ALL Slack apps: an event writes its {@code event_id}, and a
     * message one more key, so this is roughly 50 messages per second (a mention
     * arrives as two events and one message key). At the 10-minute TTL the cache
     * holds 120,000 keys.
     */
    public static final int SLACK_PEAK_DEDUP_KEYS_PER_SECOND = 100;

    /**
     * Peak sustained rate of dedup keys the Discord interaction cache is sized to
     * hold, per second across ALL Discord integrations: one key per verified
     * interaction or event. At the 10-minute TTL the cache holds 60,000 keys.
     */
    public static final int DISCORD_PEAK_DEDUP_KEYS_PER_SECOND = 50;

    /**
     * Peak sustained rate of verified Teams activities the dedup cache is sized to
     * hold, per second across ALL Teams bots: one key per activity. At the
     * 10-minute TTL the cache holds 120,000 keys.
     */
    public static final int TEAMS_PEAK_DEDUP_KEYS_PER_SECOND = 100;

    /**
     * Head-room multiplier applied on top of the steady-state occupancy of a
     * rate-sized cache.
     * <p>
     * Sizing at exactly {@code rps * ttl} is not enough, because Caffeine's
     * W-TinyLFU admission is <em>frequency</em>-based rather than LRU. A nonce is
     * written once via {@code putIfAbsent} and never read, so every entry ties at
     * the same estimated frequency and, once the cache is full, the admission
     * filter rejects the <em>candidate</em> — the newly inserted nonce is dropped
     * while older ones stay. Retention then degrades non-uniformly and precisely
     * for the most recent nonces, which are the replayable ones. Keeping the cap
     * out of reach for the whole window is the only way to avoid that.
     */
    static final double RATE_SIZED_EVICTION_HEADROOM = 2.0;

    /**
     * Caches whose capacity is a function of the TTL they are requested with,
     * mapped to the peak write rate (entries per second) they must absorb.
     * <p>
     * Replay protection is only as strong as the cache is deep: forgetting a nonce
     * while a replay carrying it would still pass the freshness and clock-skew
     * checks re-opens the replay window. Deriving the size from the requested TTL
     * means a future change to {@code NonceCacheService}'s TTL cannot silently
     * outgrow a hard-coded capacity.
     */
    private static final Map<String, Integer> RATE_SIZED_CACHES = Map.of(
            "nonce-replay-protection", NONCE_PEAK_SIGNED_RPS,
            "webhook-event-dedup", WEBHOOK_PEAK_DEDUP_KEYS_PER_SECOND,
            "slack-event-dedup", SLACK_PEAK_DEDUP_KEYS_PER_SECOND,
            DISCORD_INTERACTION_DEDUP, DISCORD_PEAK_DEDUP_KEYS_PER_SECOND,
            TEAMS_ACTIVITY_DEDUP, TEAMS_PEAK_DEDUP_KEYS_PER_SECOND);

    /**
     * Maximum entry count for {@code cacheName} when built with {@code ttl}
     * ({@code null} for the size-only overload).
     * <p>
     * For a rate-sized cache this is
     * {@code peakRps * ttlSeconds * RATE_SIZED_EVICTION_HEADROOM}, never below the
     * cache's configured floor. For every other cache it is the configured size.
     */
    public static long maximumSizeFor(String cacheName, Duration ttl) {
        long configured = CACHE_SIZES.getOrDefault(cacheName, DEFAULT_MAX_SIZE);
        Integer peakRps = RATE_SIZED_CACHES.get(cacheName);
        if (peakRps == null || ttl == null || ttl.isNegative() || ttl.isZero()) {
            return configured;
        }

        double ttlSeconds = ttl.toMillis() / 1000.0;
        long required = (long) Math.ceil(peakRps * ttlSeconds * RATE_SIZED_EVICTION_HEADROOM);
        return Math.max(configured, required);
    }

    /**
     * Whether {@code cacheName} has its own entry in {@link #CACHE_SIZES}, as
     * opposed to inheriting {@link #DEFAULT_MAX_SIZE}.
     * <p>
     * Exists because {@link #maximumSizeFor} cannot tell the two apart: a cache
     * deliberately listed at 1,000 and a cache nobody sized both answer 1,000, so a
     * test asserting the number alone stays green when the entry is deleted — which
     * is precisely the regression the entries were added to prevent, and a cache
     * that silently reverts to the default logs nothing.
     */
    static boolean hasExplicitSize(String cacheName) {
        return CACHE_SIZES.containsKey(cacheName);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <K, V> ICache<K, V> getCache(String cacheName) {
        String name = cacheName != null ? cacheName : "local";
        if (clustered() && INVALIDATED.contains(name)) {
            // In a cluster a lost eviction must not pin a stale entry forever.
            return getCache(name, clusterConfig.localCacheTtl());
        }
        // expireAfter (rather than no expiry policy at all) is what exposes
        // Caffeine's variable-expiry view, which CacheImpl needs to honour the
        // per-entry TTLs of ICache.put(key, value, lifespan, unit). Entries written
        // without a lifespan still never expire on their own.
        Cache<K, V> cache = (Cache<K, V>) caches.computeIfAbsent(name,
                n -> bounded(Caffeine.newBuilder(), n, maximumSizeFor(n, null))
                        .expireAfter(WriteExpiry.<Object, Object>never())
                        .recordStats()
                        .build());
        return clusterAware(name, name, null, new CacheImpl<>(name, cache));
    }

    @Override
    @SuppressWarnings("unchecked")
    public <K, V> ICache<K, V> getCache(String cacheName, Duration ttl) {
        if (ttl == null) {
            throw new IllegalArgumentException("TTL must not be null; use getCache(cacheName) for caches without expiry");
        }
        String name = cacheName != null ? cacheName : "local";
        // Use a distinct key to prevent collision with size-only caches.
        //
        // The TTL is rendered with Duration.toString() rather than toSeconds():
        // toSeconds() TRUNCATES, so every sub-second TTL collapsed onto ":ttl=0" and
        // any two durations sharing a whole-second part collapsed together. Two
        // callers asking the same cache name for different TTLs then shared ONE
        // instance whose expiry policy was whichever of them built it first — the
        // later TTL was accepted and silently ignored. Duration.toString() is
        // injective over distinct Durations and identical for equal ones (so
        // ofSeconds(60) and ofMinutes(1) still share, as they should), and it is
        // strictly finer-grained than the toMillis() maximumSizeFor() below derives
        // the capacity from, so a key can never span two different capacities.
        String cacheKey = name + ":ttl=" + ttl.toString();
        // WriteExpiry.of(ttl) rather than expireAfterWrite(ttl): the two are
        // mutually exclusive in Caffeine, and only the expireAfter form leaves the
        // per-entry override available. Entries written without their own lifespan
        // expire after ttl exactly as expireAfterWrite would have expired them.
        Cache<K, V> cache = (Cache<K, V>) caches.computeIfAbsent(cacheKey,
                n -> bounded(Caffeine.newBuilder(), name, maximumSizeFor(name, ttl))
                        .expireAfter(WriteExpiry.<Object, Object>of(ttl))
                        .recordStats()
                        .build());
        return clusterAware(name, cacheKey, ttl, new CacheImpl<>(name, cache));
    }

    /**
     * Caches bounded by the characters they hold rather than by entry count, with
     * the property that sets the bound. A tool result is whatever the tool returned
     * — a web-scraper page is up to 5 MB — so ten thousand of them were bounded in
     * number and not in size: a few large results pinned as much heap as they liked
     * for their TTL.
     */
    static final String TOOL_RESULTS_MAX_CHARS_PROPERTY = "eddi.tools.cache.max-total-chars";
    static final long DEFAULT_TOOL_RESULTS_MAX_CHARS = 64L * 1024 * 1024;

    @ConfigProperty(name = TOOL_RESULTS_MAX_CHARS_PROPERTY, defaultValue = "67108864")
    long toolResultsMaxChars = DEFAULT_TOOL_RESULTS_MAX_CHARS;

    /**
     * The weight bound of {@code cacheName}, or 0 when it is bounded by count. The
     * paginated tool responses hold the same kind of content as the tool results,
     * whole (up to 500,000 characters each), so they get the same character bound
     * of their own; counted, their 1,000 entries could pin about half a billion
     * characters for their 15-minute TTL.
     */
    long maximumWeightFor(String cacheName) {
        if (!"tool-results".equals(cacheName) && !"paginated-tool-responses".equals(cacheName)) {
            return 0;
        }
        return toolResultsMaxChars > 0 ? toolResultsMaxChars : DEFAULT_TOOL_RESULTS_MAX_CHARS;
    }

    /**
     * Applies the cache's bound: its entry count, or for a weighed cache its total
     * characters. A weighed entry is charged at least {@code maxWeight / maxSize},
     * so the entry count stays bounded by {@code maxSize} as before and only large
     * values are held to fewer.
     */
    private Caffeine<Object, Object> bounded(Caffeine<Object, Object> builder, String cacheName, long maxSize) {
        long maxWeight = maximumWeightFor(cacheName);
        if (maxWeight <= 0) {
            return builder.maximumSize(maxSize);
        }
        int minWeight = minimumWeight(maxWeight, maxSize);
        return builder.maximumWeight(maxWeight).<Object, Object>weigher((key, value) -> weightOf(key, value, minWeight));
    }

    /**
     * The least one entry of a weighed cache is charged:
     * {@code maxWeight / maxSize} rounded UP. Rounded down, {@code maxSize + 1}
     * entries at the floor still fit the weight bound (64 MiB over 10,000 is
     * 6,710.8; 10,001 entries at 6,710 are 67,106,710 characters), so the entry
     * count was no longer bounded by {@code maxSize}.
     */
    static int minimumWeight(long maxWeight, long maxSize) {
        return (int) Math.min(Integer.MAX_VALUE, Math.max(1, Math.ceilDiv(maxWeight, Math.max(1, maxSize))));
    }

    /** What one entry of a weighed cache is charged. */
    static int weightOf(Object key, Object value, int minWeight) {
        long weight = (key instanceof String text ? text.length() : 0L) + (value instanceof IWeighedValue weighed ? weighed.weight() : 0L);
        return (int) Math.min(Integer.MAX_VALUE, Math.max(minWeight, weight));
    }
}
