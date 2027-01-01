/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools;

import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.caching.IWeighedValue;
import dev.langchain4j.service.tool.DefaultToolExecutor;
import dev.langchain4j.service.tool.ToolExecutor;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.NormalScope;
import jakarta.enterprise.inject.Vetoed;
import jakarta.inject.Inject;
import jakarta.inject.Scope;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.lang.annotation.Annotation;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.Counter;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Caffeine-backed cache service for tool results with smart TTL management.
 * Phase 4: Intelligent caching with tool-specific time-to-live values and
 * metrics.
 *
 * <p>
 * <strong>Every entry is partitioned by a scope tag.</strong> The cache used to
 * key purely on {@code toolName + arguments}, which made it a single global
 * namespace: one authenticated user's tool result was served verbatim to the
 * next caller that happened to ask the same tool the same question. The scope
 * tag — see {@link #resolveScopeTag} and {@link ToolCacheScope} — is now the
 * first segment of every key, so the identity that produced an entry decides
 * who may read it back.
 * </p>
 *
 * <p>
 * A {@code null} scope tag means no usable identity could be derived. It is
 * never substituted with a placeholder such as {@code ""} or {@code "unknown"},
 * because that would recreate exactly one shared partition for every anonymous
 * request. Instead the cache is bypassed: {@link #get} returns {@code null}
 * without a lookup and {@link #put} stores nothing.
 * </p>
 */
@ApplicationScoped
public class ToolCacheService {
    private static final Logger LOGGER = Logger.getLogger(ToolCacheService.class);

    private static final String CACHE_NAME = "tool-results";

    /** Scope tag for {@link ToolCacheScope#GLOBAL} — one partition for everyone. */
    private static final String GLOBAL_SCOPE_TAG = "g";

    /**
     * Prefix for the per-user partition; the userId is hashed, never stored raw.
     */
    private static final String USER_SCOPE_PREFIX = "u:";

    /** Prefix for the per-conversation partition. */
    private static final String CONVERSATION_SCOPE_PREFIX = "c:";

    /** Hex characters of the userId digest retained in a USER scope tag. */
    private static final int USER_HASH_LENGTH = 32;

    /** Separates the scope tag from the tool/arguments part of a cache key. */
    private static final String SCOPE_SEPARATOR = "|";

    /** Arguments longer than this are hashed into the key instead of inlined. */
    private static final int MAX_INLINE_ARGUMENT_LENGTH = 2048;

    // Smart TTL values based on data freshness requirements
    private static final Map<String, Long> TOOL_TTL_SECONDS = Map.ofEntries(
            // Real-time data - short TTL
            Map.entry("weather", 300L), // 5 minutes - weather changes frequently
            Map.entry("websearch", 1800L), // 30 minutes - web results change
            Map.entry("news", 600L), // 10 minutes - news updates quickly

            // Semi-static data - medium TTL
            Map.entry("webscraper", 3600L), // 1 hour - page content semi-static
            Map.entry("pdfreader", 86400L), // 24 hours - PDF content rarely changes

            // Static computations - long TTL
            Map.entry("calculator", 604800L), // 7 days - math results never change
            Map.entry("datetime", 60L), // 1 minute - current time changes
            Map.entry("dataformatter", 86400L), // 24 hours - format conversions are static
            Map.entry("textsummarizer", 86400L) // 24 hours - summaries are deterministic
    );

    private static final long DEFAULT_TTL_SECONDS = 300L; // 5 minutes default

    /**
     * Whether a tool's results belong to one conversation and may therefore never
     * be served from, or stored in, the cache.
     * <p>
     * Derived from how the tool object is built, not from a hand-kept list. A
     * shared CDI bean ({@code @ApplicationScoped} and friends) is one instance
     * serving every conversation, so whatever it returns is a function of its
     * arguments. A tool class that is <em>not</em> a bean ({@code @Vetoed}, or
     * simply never annotated with a scope) is constructed per turn with that
     * conversation's state baked in — the conversation id of
     * {@code ReadAttachmentTool}, the roster of the dynamic-agent tools, the
     * artifacts of a group discussion, the user-memory handle. Its result changes
     * with that state, and under the default USER scope two conversations of the
     * same user produced identical cache keys: {@code listAttachments()} in
     * conversation B answered with conversation A's files for five minutes, and
     * within one conversation a newly uploaded file stayed invisible for as long.
     * <p>
     * Not cached at all rather than narrowed to the conversation partition: the
     * state such a tool reads changes <em>within</em> a conversation too (a new
     * upload, a peer's artifact), and several of these tools have side effects a
     * cache hit would silently skip. This replaces the earlier hand-listed
     * {@code STATEFUL_TOOL_NAMES}, every member of which was such a per-turn
     * object; {@code ReadAttachmentTool} was the one nobody had remembered to add.
     *
     * @param executor
     *            the executor the call dispatches to; only a reflected
     *            {@link DefaultToolExecutor} names a tool class, every other kind
     *            (http, mcp, a2a) is governed by {@link #mayCache} instead
     */
    public static boolean isConversationBound(ToolExecutor executor) {
        if (!(executor instanceof DefaultToolExecutor reflected) || reflected.originalMethod() == null) {
            return false;
        }
        // A time-dependent method is never cached, whatever its class is.
        return reflected.originalMethod().isAnnotationPresent(NeverCached.class)
                || isConversationBound(reflected.originalMethod().getDeclaringClass());
    }

    /**
     * Class-level form of {@link #isConversationBound(ToolExecutor)}: true unless
     * the class is a CDI bean shared by every conversation.
     */
    public static boolean isConversationBound(Class<?> toolClass) {
        if (toolClass == null) {
            return false;
        }
        if (toolClass.isAnnotationPresent(Vetoed.class) || toolClass.isAnnotationPresent(ConversationBound.class)) {
            return true;
        }
        for (Annotation annotation : toolClass.getAnnotations()) {
            Class<? extends Annotation> type = annotation.annotationType();
            if (type.isAnnotationPresent(NormalScope.class) || type.isAnnotationPresent(Scope.class)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Tool sources whose calls reach systems EDDI does not control, or act on other
     * agents' work — an agent's HTTP calls, MCP servers, A2A peers, team handoffs,
     * and email send-out ({@code sendMail}: a cached "sent" would skip a real
     * send). Their results are not cached unless the agent opts the individual tool
     * in (see {@link #mayCache}).
     * <p>
     * They used to be cached by default: a POST, an MCP write or an A2A request
     * repeated with identical arguments within the TTL was answered from the cache
     * and never executed, so the second order was never placed and the model was
     * told it had been.
     */
    public static final Set<String> SIDE_EFFECTING_SOURCES = Set.of("http", "mcp", "a2a", "team", "email");

    /**
     * Whether a call from this source may use the cache at all. Built-in tools may
     * (unless {@link #isConversationBound conversation-bound}); HTTP, MCP, A2A and
     * team-handoff tools only when the task names the tool in
     * {@code toolCacheScopes} — naming it is the explicit statement that repeating
     * the call is safe to skip.
     *
     * @param source
     *            the tool's source tag ({@code builtin}, {@code http}, {@code mcp},
     *            {@code a2a}, …); null counts as built-in
     */
    public static boolean mayCache(String source, String dispatchName, String canonicalName, Map<String, String> toolCacheScopes) {
        if ("email".equals(source)) {
            // sendMail is never served from the cache, whatever toolCacheScopes names: a
            // cached "sent" skips a real send.
            return false;
        }
        if (source == null || !SIDE_EFFECTING_SOURCES.contains(source)) {
            return true;
        }
        return toolCacheScopes != null && (toolCacheScopes.containsKey(dispatchName) || toolCacheScopes.containsKey(canonicalName));
    }

    /**
     * Narrows a scope tag to the tool's source and the agent that defines it.
     * <p>
     * The key used to be scope + tool name + arguments, so two agents serving the
     * same user — or every scheduled run, which all share the scheduler's identity
     * — shared entries for any tool name they had in common. An HTTP tool
     * {@code lookup} on agent A answered agent B's unrelated {@code lookup}, and an
     * MCP tool shadowed a same-named built-in. The source is always part of the
     * key; the agent is too, except for a built-in on the global scope, whose
     * definition is the same for every agent and whose sharing is the point of
     * choosing {@code global}.
     *
     * @return null when {@code scopeTag} is null (the cache stays bypassed)
     */
    public static String namespacedScopeTag(String scopeTag, String agentId, String source) {
        if (scopeTag == null) {
            return null;
        }
        String effectiveSource = isBlank(source) ? "builtin" : source;
        boolean sharedDefinition = GLOBAL_SCOPE_TAG.equals(scopeTag) && "builtin".equals(effectiveSource);
        String tag = scopeTag + SCOPE_SEPARATOR + "src:" + effectiveSource;
        if (!sharedDefinition && !isBlank(agentId)) {
            tag += SCOPE_SEPARATOR + "agent:" + agentId;
        }
        return tag;
    }

    /**
     * Narrows a scope tag from {@link #resolveScopeTag} to one group discussion,
     * for a turn other people read. What the user's own chats stored, and what this
     * discussion stored while its starter was the only reader, may be the starter's
     * own; none of it answers such a turn. The {@code global} scope is left alone:
     * the task states that such a result does not depend on who asks.
     *
     * @return null when {@code scopeTag} is null (the cache stays bypassed)
     */
    public static String withinDiscussion(String scopeTag, String discussionId) {
        return scopeTag == null || GLOBAL_SCOPE_TAG.equals(scopeTag) || isBlank(discussionId)
                ? scopeTag
                : scopeTag + SCOPE_SEPARATOR + "discussion:" + discussionId;
    }

    @Inject
    ICacheFactory cacheFactory;

    @Inject
    MeterRegistry meterRegistry;

    private ICache<String, CachedResult> cache;

    // Metrics
    private Counter cacheHitCounter;
    private Counter cacheMissCounter;
    private Timer cacheGetTimer;
    private Timer cachePutTimer;

    private final AtomicInteger hits = new AtomicInteger(0);
    private final AtomicInteger misses = new AtomicInteger(0);
    private final Map<String, ToolCacheStats> perToolStats = new ConcurrentHashMap<>();

    /**
     * Cached result wrapper with metadata
     */
    private static class CachedResult implements IWeighedValue {
        final String result;
        final long cachedAt;

        CachedResult(String result, String toolName) {
            this.result = result;
            this.cachedAt = System.currentTimeMillis();
        }

        @Override
        public int weight() {
            return result == null ? 0 : result.length();
        }
    }

    /**
     * Results longer than this, in characters, are not cached at all:
     * {@value #MAX_ENTRY_CHARS_PROPERTY}. The cache is bounded by the characters it
     * holds ({@code eddi.tools.cache.max-total-chars}, see {@code CacheFactory}),
     * and one result as large as a web-scraper page would otherwise push out
     * hundreds of small ones. Not caching a result only costs the next identical
     * call its run.
     */
    static final String MAX_ENTRY_CHARS_PROPERTY = "eddi.tools.cache.max-entry-chars";
    static final int DEFAULT_MAX_ENTRY_CHARS = 256 * 1024;

    @ConfigProperty(name = MAX_ENTRY_CHARS_PROPERTY, defaultValue = "262144")
    int maxEntryChars = DEFAULT_MAX_ENTRY_CHARS;

    private int effectiveMaxEntryChars() {
        return maxEntryChars > 0 ? maxEntryChars : DEFAULT_MAX_ENTRY_CHARS;
    }

    /**
     * Per-tool cache statistics
     */
    private static class ToolCacheStats {
        final AtomicInteger hits = new AtomicInteger(0);
        final AtomicInteger misses = new AtomicInteger(0);

        double getHitRate() {
            int total = hits.get() + misses.get();
            return total > 0 ? (double) hits.get() / total * 100 : 0;
        }
    }

    @PostConstruct
    public void init() {
        this.cache = cacheFactory.getCache(CACHE_NAME);

        // Initialize metrics
        this.cacheHitCounter = meterRegistry.counter("eddi.tool.cache.hits");
        this.cacheMissCounter = meterRegistry.counter("eddi.tool.cache.misses");
        this.cacheGetTimer = meterRegistry.timer("eddi.tool.cache.get.duration");
        this.cachePutTimer = meterRegistry.timer("eddi.tool.cache.put.duration");

        // Register gauge for cache size
        meterRegistry.gauge("eddi.tool.cache.size", cache, ICache::size);

        LOGGER.info("Tool cache service initialized with Caffeine cache: " + CACHE_NAME);
    }

    /**
     * Resolve the cache scope tag for one tool call.
     *
     * <p>
     * Returns the first segment of every cache key this call may touch, or
     * {@code null} when no usable identity is available — in which case the caller
     * MUST bypass the cache entirely rather than fall back to a shared partition.
     * </p>
     *
     * <p>
     * A {@link ToolCacheScope#USER} scope without a usable {@code userId} degrades
     * to the conversation partition rather than widening to a shared one; if the
     * conversation id is missing too, there is nothing left to partition on and the
     * result is {@code null}.
     * </p>
     *
     * <p>
     * Both tool names are required: {@code toolCacheScopes} is keyed the same way
     * as {@code toolRateLimits} and {@code toolPricing} — dispatch name or
     * configuration slug, dispatch name first. See
     * {@link ToolCacheScope#resolve(Map, String, String, String)}.
     * </p>
     *
     * @param dispatchName
     *            the tool name the model invoked
     * @param canonicalName
     *            the tool's configuration slug (the dispatch name itself when the
     *            tool has no slug)
     * @param toolCacheScopes
     *            per-tool scope overrides from the task config, may be null
     * @param defaultToolCacheScope
     *            task-level default scope token, may be null
     * @param userId
     *            authenticated user id for this conversation, may be null/blank
     * @param conversationId
     *            current conversation id, may be null/blank
     * @return the scope tag, or {@code null} when the cache must be bypassed
     */
    public static String resolveScopeTag(String dispatchName, String canonicalName, Map<String, String> toolCacheScopes,
                                         String defaultToolCacheScope, String userId, String conversationId) {
        ToolCacheScope scope = ToolCacheScope.resolve(toolCacheScopes, defaultToolCacheScope, dispatchName, canonicalName);
        return scopeTagFor(scope, userId, conversationId);
    }

    /**
     * Maps an already-resolved scope plus the available identities onto a scope
     * tag. Exercised through {@link #resolveScopeTag}, which is the only entry
     * point callers should use.
     */
    private static String scopeTagFor(ToolCacheScope scope, String userId, String conversationId) {
        if (scope == ToolCacheScope.GLOBAL) {
            return GLOBAL_SCOPE_TAG;
        }

        if (scope == ToolCacheScope.USER && !isBlank(userId)) {
            return USER_SCOPE_PREFIX + sha256(userId).substring(0, USER_HASH_LENGTH);
        }

        // CONVERSATION scope lands here directly; USER scope lands here only when it
        // has no usable userId and must fail closed onto the narrower partition.
        if (!isBlank(conversationId)) {
            return CONVERSATION_SCOPE_PREFIX + conversationId;
        }

        return null;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /**
     * Get cached result if available Uses smart TTL based on tool type
     *
     * @param scopeTag
     *            partition tag from {@link #resolveScopeTag}; {@code null} bypasses
     *            the cache
     */
    public String get(String scopeTag, String toolName, String arguments) {
        if (scopeTag == null) {
            logBypass(toolName);
            return null;
        }

        return cacheGetTimer.record(() -> {
            String key = buildKey(scopeTag, toolName, arguments);
            CachedResult cached = cache.get(key);

            ToolCacheStats stats = perToolStats.computeIfAbsent(toolName, k -> new ToolCacheStats());

            if (cached == null) {
                misses.incrementAndGet();
                stats.misses.incrementAndGet();
                cacheMissCounter.increment();

                // Record miss by tool name
                meterRegistry.counter("eddi.tool.cache.misses.by_tool", "tool", toolName).increment();

                if (LOGGER.isDebugEnabled()) {
                    LOGGER.debugf("Cache miss for %s", sanitize(toolName));
                }
                return null;
            }

            hits.incrementAndGet();
            stats.hits.incrementAndGet();
            cacheHitCounter.increment();

            // Record hit by tool name
            meterRegistry.counter("eddi.tool.cache.hits.by_tool", "tool", toolName).increment();

            if (LOGGER.isDebugEnabled()) {
                LOGGER.debugf("Cache hit for %s (age: %dms)", sanitize(toolName), System.currentTimeMillis() - cached.cachedAt);
            }
            return cached.result;
        });
    }

    /**
     * Put result in cache with smart TTL based on tool type
     *
     * @param scopeTag
     *            partition tag from {@link #resolveScopeTag}; {@code null} stores
     *            nothing
     */
    public void put(String scopeTag, String toolName, String arguments, String result) {
        put(scopeTag, ToolInvocation.of(toolName), arguments, result);
    }

    /**
     * Put result in cache with the invocation's smart TTL, keyed on its
     * <em>dispatch</em> name.
     *
     * <p>
     * The TTL is resolved from the dispatch name first and only then from the
     * canonical slug — the same precedence {@code ToolLoopRunner.resolveRateLimit}
     * uses, and for the same reason: an entry that describes a single operation is
     * more specific than one describing the whole tool. Slug-only resolution made
     * the {@code news} bucket unreachable, because {@code searchNews} canonicalises
     * to {@code websearch} and matched its 30-minute entry before the 10-minute
     * news entry could ever be considered. The slug fallback stays, because it is
     * the only way a built-in whose dispatch name resembles nothing in the table
     * ({@code calculate} → {@code calculator}) matches at all.
     * </p>
     *
     * <p>
     * The KEY, however, must stay on the dispatch name: {@code searchWeb},
     * {@code searchNews} and {@code searchWikipedia} all canonicalise to
     * {@code websearch}, and keying on the slug would make them share one entry and
     * serve each other's results for identical arguments.
     * </p>
     *
     * @param scopeTag
     *            partition tag from {@link #resolveScopeTag}; {@code null} stores
     *            nothing
     */
    public void put(String scopeTag, ToolInvocation invocation, String arguments, String result) {
        long ttlSeconds = resolveSmartTTL(invocation.dispatchName(), invocation.canonicalName());
        put(scopeTag, invocation.dispatchName(), arguments, result, ttlSeconds, TimeUnit.SECONDS);
    }

    /**
     * Put result in cache with custom TTL
     *
     * @param scopeTag
     *            partition tag from {@link #resolveScopeTag}; {@code null} stores
     *            nothing
     */
    public void put(String scopeTag, String toolName, String arguments, String result, long ttl, TimeUnit unit) {
        if (scopeTag == null) {
            logBypass(toolName);
            return;
        }
        if (result != null && result.length() > effectiveMaxEntryChars()) {
            meterRegistry.counter("eddi.tool.cache.skipped.oversized", "tool", toolName).increment();
            if (LOGGER.isDebugEnabled()) {
                LOGGER.debugf("Not caching the result of %s: %d characters, over %s (%d)", sanitize(toolName), result.length(),
                        MAX_ENTRY_CHARS_PROPERTY, effectiveMaxEntryChars());
            }
            return;
        }

        cachePutTimer.record(() -> {
            String key = buildKey(scopeTag, toolName, arguments);
            CachedResult cached = new CachedResult(result, toolName);

            cache.put(key, cached, ttl, unit);

            // Record put by tool name
            meterRegistry.counter("eddi.tool.cache.puts.by_tool", "tool", toolName).increment();

            if (LOGGER.isDebugEnabled()) {
                LOGGER.debugf("Cached result for %s (TTL: %d %s)", sanitize(toolName), ttl, unit.toString().toLowerCase());
            }
        });
    }

    /**
     * Get smart TTL for a single tool name based on its data freshness
     * requirements, falling back to {@link #DEFAULT_TTL_SECONDS}.
     */
    private long getSmartTTL(String toolName) {
        Long ttl = lookupTTL(toolName);
        if (ttl != null) {
            return ttl;
        }

        // Default TTL for unknown tools
        if (LOGGER.isDebugEnabled()) {
            LOGGER.debugf("Using default TTL for unknown tool: %s", sanitize(toolName));
        }
        return DEFAULT_TTL_SECONDS;
    }

    /**
     * Get the smart TTL for one invocation: the dispatch name is consulted first,
     * the canonical slug second. See
     * {@link #put(String, ToolInvocation, String, String)}.
     */
    private long resolveSmartTTL(String dispatchName, String canonicalName) {
        Long ttl = lookupTTL(dispatchName);
        if (ttl == null) {
            ttl = lookupTTL(canonicalName);
        }
        if (ttl != null) {
            return ttl;
        }

        if (LOGGER.isDebugEnabled()) {
            LOGGER.debugf("Using default TTL for unknown tool: %s", sanitize(dispatchName));
        }
        return DEFAULT_TTL_SECONDS;
    }

    /**
     * Match one tool name against the TTL table, exact first then by substring.
     *
     * @return the configured TTL, or {@code null} when nothing matches — the
     *         distinction the caller needs in order to try a second name before
     *         settling for the default.
     */
    private static Long lookupTTL(String toolName) {
        if (toolName == null) {
            return null;
        }

        String lowerToolName = toolName.toLowerCase();

        // Check for exact match
        Long ttl = TOOL_TTL_SECONDS.get(lowerToolName);
        if (ttl != null) {
            return ttl;
        }

        // Check for partial match (e.g., "WebSearchTool" contains "websearch")
        for (Map.Entry<String, Long> entry : TOOL_TTL_SECONDS.entrySet()) {
            if (lowerToolName.contains(entry.getKey())) {
                return entry.getValue();
            }
        }

        return null;
    }

    /**
     * Invalidate cache entry
     *
     * @param scopeTag
     *            partition tag from {@link #resolveScopeTag}; {@code null} removes
     *            nothing
     */
    public void invalidate(String scopeTag, String toolName, String arguments) {
        if (scopeTag == null) {
            logBypass(toolName);
            return;
        }

        String key = buildKey(scopeTag, toolName, arguments);
        cache.remove(key);
        if (LOGGER.isDebugEnabled()) {
            LOGGER.debugf("Invalidated cache for %s", sanitize(toolName));
        }
    }

    private static void logBypass(String toolName) {
        if (LOGGER.isDebugEnabled()) {
            LOGGER.debugf("Cache bypassed for %s: no usable identity to scope the entry to", sanitize(toolName));
        }
    }

    /**
     * Clear all cache
     */
    public void clear() {
        cache.clear();
        hits.set(0);
        misses.set(0);
        perToolStats.clear();
        LOGGER.info("Tool cache cleared");
    }

    /**
     * Get cache statistics
     */
    public CacheStats getStats() {
        int totalRequests = hits.get() + misses.get();
        double hitRate = totalRequests > 0 ? (double) hits.get() / totalRequests * 100 : 0;

        return new CacheStats(cache.size(), hits.get(), misses.get(), hitRate, perToolStats);
    }

    /**
     * Get statistics for a specific tool
     */
    public ToolCacheStats getToolStats(String toolName) {
        return perToolStats.get(toolName);
    }

    /**
     * Build cache key from the scope tag, tool name and arguments:
     * {@code scopeTag|toolName:arguments}. For short arguments (≤2048 chars) the
     * arguments part stays readable; for longer arguments a SHA-256 digest is used
     * to keep keys bounded while avoiding collisions.
     * <p>
     * The scope tag comes first so that entries belonging to different identities
     * can never collide, whatever the tool name and arguments are.
     * <p>
     * {@code arguments} may legitimately be {@code null}: langchain4j's
     * {@code ToolExecutionRequest.arguments()} is an unvalidated field, and the
     * OpenAI chat-completions mapper passes the wire value straight through
     * ({@code OpenAiUtils.toolExecutionRequest}), so a provider that omits
     * {@code function.arguments} for a zero-argument call — common on
     * OpenAI-compatible endpoints — yields a null here. Dereferencing it threw
     * inside {@code ToolExecutionService.executeToolWrapped}'s try block, which
     * turned the NPE into an "Error executing tool" string BEFORE the tool ever
     * ran: with caching on (the default) the call failed, with caching off it
     * succeeded. A null and an empty argument string both mean "no arguments" and
     * deliberately share one entry.
     */
    private static String buildKey(String scopeTag, String toolName, String arguments) {
        String safeArguments = arguments != null ? arguments : "";
        String argumentPart = safeArguments.length() > MAX_INLINE_ARGUMENT_LENGTH ? sha256(safeArguments) : safeArguments;
        return scopeTag + SCOPE_SEPARATOR + toolName + ":" + argumentPart;
    }

    /**
     * Compute SHA-256 hex digest of the given input.
     */
    private static String sha256(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is guaranteed to be available in every JVM
            throw new AssertionError("SHA-256 not available", e);
        }
    }

    /**
     * Get the configured TTL for a tool (for informational purposes)
     */
    public long getConfiguredTTL(String toolName) {
        return getSmartTTL(toolName);
    }

    /**
     * Cache statistics
     */
    public static class CacheStats {
        public final int size;
        public final int hits;
        public final int misses;
        public final double hitRate;
        public final Map<String, ToolCacheStats> perToolStats;

        public CacheStats(int size, int hits, int misses, double hitRate, Map<String, ToolCacheStats> perToolStats) {
            this.size = size;
            this.hits = hits;
            this.misses = misses;
            this.hitRate = hitRate;
            this.perToolStats = new ConcurrentHashMap<>(perToolStats);
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder();
            sb.append(String.format("Cache Stats: size=%d, hits=%d, misses=%d, hit rate=%.1f%%\n", size, hits, misses, hitRate));

            if (!perToolStats.isEmpty()) {
                sb.append("Per-Tool Stats:\n");
                perToolStats.forEach((tool, stats) -> {
                    sb.append(String.format("  %s: %.1f%% hit rate (%d hits, %d misses)\n", tool, stats.getHitRate(), stats.hits.get(),
                            stats.misses.get()));
                });
            }

            return sb.toString();
        }
    }
}
