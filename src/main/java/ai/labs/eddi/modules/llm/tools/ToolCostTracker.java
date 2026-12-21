/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools;

import java.util.OptionalDouble;
import java.nio.charset.StandardCharsets;
import jakarta.enterprise.inject.Instance;
import ai.labs.eddi.engine.cluster.SharedBucket;
import ai.labs.eddi.engine.cluster.NatsSharedStateFactory;
import ai.labs.eddi.engine.cluster.KvKeys;
import ai.labs.eddi.engine.cluster.ISharedKv;
import ai.labs.eddi.engine.cluster.ClusterUnavailableException;
import ai.labs.eddi.engine.cluster.ClusterConfig;
import ai.labs.eddi.engine.org.OrgJobs;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.event.Observes;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.ConfigProvider;
import org.jboss.logging.Logger;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

import java.util.Comparator;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.DoubleAdder;

/**
 * Tracks API costs for tool executions. Phase 4: Monitors and limits costs per
 * tool and per conversation with metrics.
 */
@ApplicationScoped
public class ToolCostTracker {
    private static final Logger LOGGER = Logger.getLogger(ToolCostTracker.class);

    /** Maximum number of conversation cost entries before eviction */
    static final int MAX_CONVERSATION_ENTRIES = 10_000;

    @Inject
    MeterRegistry meterRegistry;

    /**
     * Default price in USD per call, keyed on the <em>canonical</em> tool slug —
     * the same tokens as {@code builtInToolsWhitelist}. Looked up with
     * {@link ToolInvocation#canonicalName()}, never with the dispatch name: no
     * built-in declares {@code @Tool(name = …)}, so the dispatch name is a method
     * name ({@code searchWeb}) that shares no key with this table and would price
     * every built-in at $0.00.
     */
    static final Map<String, Double> DEFAULT_TOOL_PRICES = Map.of("websearch", 0.001, // $0.001 per search (duckduckgo)
            "weather", 0.0005, // $0.0005 per weather call
            "calculator", 0.0, // Free
            "datetime", 0.0, // Free
            "dataformatter", 0.0, // Free
            "webscraper", 0.002, // $0.002 per scrape
            "textsummarizer", 0.0, // Free (local)
            "pdfreader", 0.001 // $0.001 per PDF
    );

    /**
     * Gauge of the USD accrued by every priced tool call since start.
     * <p>
     * It was {@code eddi.tool.costs.total}, which Prometheus renders as
     * {@code eddi_tool_costs_total} — exactly the name it gives the tagged counter
     * {@code eddi.tool.costs{tool}} below, since counters gain a {@code _total}
     * suffix. Two meters under one name with different tag keys is illegal, so the
     * first priced call threw "Prometheus requires that all meters with the same
     * name have the same set of tag keys" — and because that happened inside the
     * tool wrapper, every priced tool (websearch, weather, webscraper, pdfreader,
     * anything given a {@code toolPricing} override) returned the exception text to
     * the model instead of its result, and budget enforcement never saw a cost.
     */
    static final String ACCRUED_COST_GAUGE = "eddi.tool.costs.accrued";

    private final Map<String, ToolCostMetrics> toolCosts = new ConcurrentHashMap<>();
    /**
     * The same costs keyed by configuration slug ({@code websearch}), aggregating
     * every dispatch name priced under it. The REST lookup accepts either name:
     * {@code /cache/ttl} and {@code toolPricing} speak slugs, so a slug lookup that
     * found nothing looked like a tool that had never run.
     */
    private final Map<String, ToolCostMetrics> canonicalToolCosts = new ConcurrentHashMap<>();
    private final Map<String, ConversationCostMetrics> conversationCosts = new ConcurrentHashMap<>();
    private final DoubleAdder totalCost = new DoubleAdder();

    /**
     * Warns once per process, not once per call, when a meter cannot be recorded.
     */
    private final AtomicBoolean meterFailureWarned = new AtomicBoolean();

    @PostConstruct
    public void init() {
        meterRegistry.gauge(ACCRUED_COST_GAUGE, totalCost, DoubleAdder::sum);
        LOGGER.info("Tool cost tracker initialized with metrics");
    }

    /**
     * The configuration WARN, at startup. It was logged from {@link #init()}, and
     * an {@code @ApplicationScoped} bean is created on first use, so an invalid
     * price was reported only at the first tool call: an operator watching the
     * startup log was never told the setting had been ignored. Observing the
     * startup event also creates the bean then.
     */
    void logConfigurationWarnings(@Observes StartupEvent event) {
        OrgJobs.run("startup:ToolCostTracker.logConfigurationWarnings", this::warnAboutUnusableConfiguration);
    }

    private void warnAboutUnusableConfiguration() {
        String warning = invalidWebSearchPriceWarning(configuredWebSearchPrice());
        if (warning != null) {
            LOGGER.warn(warning);
        }
    }

    /**
     * The WARN for an unusable {@value #WEBSEARCH_PRICE_PROPERTY}, or {@code null}
     * when it is unset or valid.
     */
    static String invalidWebSearchPriceWarning(String rawPrice) {
        if (rawPrice == null || rawPrice.isBlank() || parseWebSearchPrice(rawPrice) != null) {
            return null;
        }
        return WEBSEARCH_PRICE_PROPERTY + "=" + sanitize(rawPrice)
                + " is not a finite, non-negative number; the websearch price falls back to the provider default.";
    }

    /**
     * Records a meter without letting a metrics-backend failure escape.
     * <p>
     * Cost accounting is the part budget enforcement depends on and is done before
     * any meter is touched; a meter that cannot be registered or incremented must
     * cost observability, never the tool result or the accounting.
     */
    private void recordMeter(Runnable recording) {
        try {
            recording.run();
        } catch (RuntimeException e) {
            if (meterFailureWarned.compareAndSet(false, true)) {
                LOGGER.warnf("Tool cost metric could not be recorded (further failures are not logged): %s", sanitize(e.getMessage()));
            }
        }
    }

    /**
     * Cost metrics for a specific tool
     */
    public static class ToolCostMetrics {
        private final String toolName;
        private final AtomicInteger callCount = new AtomicInteger(0);
        private final DoubleAdder totalCost = new DoubleAdder();

        public ToolCostMetrics(String toolName) {
            this.toolName = toolName;
        }

        public void addCost(double cost) {
            callCount.incrementAndGet();
            totalCost.add(cost);
        }

        public int getCallCount() {
            return callCount.get();
        }

        public double getTotalCost() {
            return totalCost.sum();
        }

        public double getAverageCost() {
            int count = callCount.get();
            return count > 0 ? totalCost.sum() / count : 0;
        }
    }

    /**
     * Cost metrics for a conversation
     */
    public static class ConversationCostMetrics {
        private final AtomicInteger toolCallCount = new AtomicInteger(0);
        private final DoubleAdder totalCost = new DoubleAdder();
        private final Map<String, Integer> toolUsage = new ConcurrentHashMap<>();

        /**
         * When this conversation was last written to or read. Drives eviction order —
         * see {@link ToolCostTracker#evictIfNeeded(String)}. {@code volatile} rather
         * than atomic because it is only ever overwritten with "now", so a lost update
         * between two racing touches costs nanoseconds of accuracy.
         */
        private volatile long lastTouchedNanos = System.nanoTime();

        public ConversationCostMetrics(String conversationId) {
            // conversationId is the map key in the parent; no need to store it here
        }

        void touch() {
            lastTouchedNanos = System.nanoTime();
        }

        long lastTouchedNanos() {
            return lastTouchedNanos;
        }

        /**
         * Set once a budget check found this conversation over its budget. Such an
         * entry is the conversation's only enforcement record — evicting it would hand
         * the conversation its whole budget again — so eviction takes it last.
         */
        private volatile boolean exhausted;

        void markExhausted() {
            exhausted = true;
        }

        boolean isExhausted() {
            return exhausted;
        }

        public void addToolCost(String toolName, double cost) {
            touch();
            toolCallCount.incrementAndGet();
            totalCost.add(cost);
            toolUsage.merge(toolName, 1, (a, b) -> a + b);
        }

        public int getToolCallCount() {
            return toolCallCount.get();
        }

        public double getTotalCost() {
            return totalCost.sum();
        }

        public Map<String, Integer> getToolUsage() {
            return Map.copyOf(toolUsage);
        }
    }

    // ---- cluster mode: per-conversation totals shared by every node ----

    /** Field-injected; null in tests built with {@code new}. */
    @Inject
    ClusterConfig clusterConfig;

    @Inject
    Instance<NatsSharedStateFactory> natsSharedState;

    private volatile ISharedKv costs;

    private ISharedKv costs() {
        if (clusterConfig == null || !clusterConfig.isNats()) {
            return null;
        }
        ISharedKv kv = costs;
        if (kv == null) {
            kv = natsSharedState.get().bucket(new SharedBucket("COSTS", clusterConfig.costTtl(), 256));
            costs = kv;
        }
        return kv;
    }

    /**
     * Cluster mode: adds {@code cost} to the conversation's shared total (CAS; the
     * turn holds the conversation's lease, so it is uncontended). A turn that runs
     * on another node therefore sees what earlier turns spent anywhere — the
     * per-conversation budget is enforced cluster-wide. NATS unreachable: the cost
     * is still counted locally, and the budget check falls back to the local total.
     */
    private void addSharedCost(String conversationId, double cost) {
        ISharedKv kv = costs();
        if (kv == null || conversationId == null || cost <= 0) {
            return;
        }
        String key = "c." + KvKeys.safe(conversationId);
        try {
            for (int attempt = 0; attempt < 5; attempt++) {
                var current = kv.get(key);
                double total = current.map(v -> Double.parseDouble(new String(v.value(), StandardCharsets.UTF_8))).orElse(0.0);
                byte[] next = Double.toString(total + cost).getBytes(StandardCharsets.UTF_8);
                var written = current.isPresent() ? kv.update(key, next, current.get().revision()) : kv.create(key, next);
                if (written.isPresent()) {
                    return;
                }
            }
        } catch (ClusterUnavailableException | NumberFormatException e) {
            LOGGER.debugf("Shared cost total of %s not updated: %s", sanitize(conversationId), e.getMessage());
        }
    }

    /** The shared total, or empty when not clustered or unreachable. */
    private OptionalDouble sharedCost(String conversationId) {
        ISharedKv kv = costs();
        if (kv == null || conversationId == null) {
            return OptionalDouble.empty();
        }
        try {
            return kv.get("c." + KvKeys.safe(conversationId))
                    .map(v -> OptionalDouble.of(Double.parseDouble(new String(v.value(), StandardCharsets.UTF_8))))
                    .orElse(OptionalDouble.of(0.0));
        } catch (ClusterUnavailableException | NumberFormatException e) {
            return OptionalDouble.empty();
        }
    }

    /**
     * What one call of the tool costs: the operator-supplied price clamped at zero
     * (a negative double would *credit* the conversation and let
     * maxBudgetPerConversation be evaded outright), else the built-in default. A
     * non-finite override (NaN, Infinity) is ignored for the default price. The
     * price {@link #trackToolCall} charges and the tenant cost reservation holds.
     */
    public static double priceOf(ToolInvocation invocation) {
        Double priceOverride = invocation.priceOverride();
        return priceOverride != null && Double.isFinite(priceOverride)
                ? Math.max(0.0, priceOverride)
                : defaultPriceOf(invocation.canonicalName());
    }

    /**
     * Default per-search price of the paid web-search providers, keyed on
     * {@code eddi.tools.websearch.provider}: Brave Search API and Google Custom
     * Search both list $5 per 1,000 requests. Any other provider keeps the
     * {@link #DEFAULT_TOOL_PRICES} entry.
     */
    static final Map<String, Double> WEBSEARCH_PROVIDER_PRICES = Map.of("brave", 0.005, "google", 0.005);

    /**
     * Optional deployment-wide price of one {@code websearch} call, in dollars. It
     * replaces the provider default of {@link #WEBSEARCH_PROVIDER_PRICES} for
     * whichever provider is configured (only one is active at a time), so a
     * contract that is not list price needs no rebuild. A per-agent
     * {@code toolPricing} entry still wins over it.
     */
    static final String WEBSEARCH_PRICE_PROPERTY = "eddi.tools.websearch.price-per-call";

    /**
     * The built-in default for {@code slug}. {@code websearch} is priced by the
     * configured provider — a deployment-wide setting, so it is read from the
     * config rather than carried on every invocation — unless
     * {@value #WEBSEARCH_PRICE_PROPERTY} sets a price. A paid provider configured
     * without its key falls back to DuckDuckGo but is still priced as configured:
     * the safe direction for a budget, and the startup log already warns.
     */
    static double defaultPriceOf(String slug) {
        boolean webSearch = "websearch".equals(slug);
        return defaultPriceOf(slug, webSearch ? configuredWebSearchProvider() : null, webSearch ? configuredWebSearchPrice() : null);
    }

    static double defaultPriceOf(String slug, String webSearchProvider) {
        return defaultPriceOf(slug, webSearchProvider, null);
    }

    static double defaultPriceOf(String slug, String webSearchProvider, String webSearchPriceOverride) {
        if ("websearch".equals(slug)) {
            Double override = parseWebSearchPrice(webSearchPriceOverride);
            if (override != null) {
                return override;
            }
            if (webSearchProvider != null) {
                Double providerPrice = WEBSEARCH_PROVIDER_PRICES.get(webSearchProvider.trim().toLowerCase(Locale.ROOT));
                if (providerPrice != null) {
                    return providerPrice;
                }
            }
        }
        return DEFAULT_TOOL_PRICES.getOrDefault(slug, 0.0);
    }

    /**
     * Parses {@value #WEBSEARCH_PRICE_PROPERTY}; null for a blank, non-numeric,
     * negative or non-finite value, which means "use the provider default".
     */
    static Double parseWebSearchPrice(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            double price = Double.parseDouble(raw.trim());
            return Double.isFinite(price) && price >= 0.0 ? price : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String configuredWebSearchPrice() {
        try {
            return ConfigProvider.getConfig().getOptionalValue(WEBSEARCH_PRICE_PROPERTY, String.class).orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String configuredWebSearchProvider() {
        try {
            return ConfigProvider.getConfig().getOptionalValue("eddi.tools.websearch.provider", String.class).orElse("duckduckgo");
        } catch (RuntimeException e) {
            return "duckduckgo";
        }
    }

    /**
     * Track cost for a tool call.
     *
     * <p>
     * The price is resolved from {@link ToolInvocation#canonicalName()} (or the
     * per-call override), while every accounting key — the per-tool map, the
     * per-conversation usage breakdown and the {@code tool} metric tag — stays on
     * {@link ToolInvocation#dispatchName()}. Splitting them this way keeps the
     * {@code eddi.tool.calls}/{@code eddi.tool.costs} tag vocabulary identical to
     * every other {@code tool}-tagged meter in this package (which all report the
     * dispatched method name), so no dashboard or alert has to be rewritten, while
     * still charging the right amount.
     * </p>
     *
     * @param invocation
     *            the call being priced
     * @param conversationId
     *            conversation to bill
     * @return the cost charged, in USD
     */
    public double trackToolCall(ToolInvocation invocation, String conversationId) {
        String toolName = invocation.dispatchName();
        Double priceOverride = invocation.priceOverride();

        // An operator-supplied price is clamped at zero: a negative double would
        // *credit* the conversation and let maxBudgetPerConversation be evaded
        // outright. A non-finite one (NaN, Infinity) is ignored for the default
        // price: Math.max(0, NaN) is NaN, and one NaN added to a DoubleAdder makes
        // every later total NaN — and "NaN <= maxBudget" is false, so the
        // conversation (and the process-wide gauge) could never be judged again.
        double cost = priceOf(invocation);
        if (priceOverride != null && !Double.isFinite(priceOverride)) {
            LOGGER.warnf("Tool '%s' has a non-finite price override (%s); charging the default price instead", sanitize(toolName),
                    priceOverride);
        }

        // Track per-tool costs
        toolCosts.computeIfAbsent(toolName, ToolCostMetrics::new).addCost(cost);
        if (!toolName.equals(invocation.canonicalName())) {
            canonicalToolCosts.computeIfAbsent(invocation.canonicalName(), ToolCostMetrics::new).addCost(cost);
        }

        // Track per-conversation costs
        conversationCosts.computeIfAbsent(conversationId, ConversationCostMetrics::new).addToolCost(toolName, cost);
        addSharedCost(conversationId, cost);

        // Evict oldest entries if map exceeds max size — never the one just charged
        evictIfNeeded(conversationId);

        // Track total cost
        totalCost.add(cost);

        // Record per-tool metrics (aggregate available via PromQL sum)
        recordMeter(() -> meterRegistry.counter("eddi.tool.calls", "tool", toolName).increment());

        if (cost > 0) {
            recordMeter(() -> meterRegistry.counter("eddi.tool.costs", "tool", toolName).increment(cost));
            if (LOGGER.isDebugEnabled()) {
                LOGGER.debugf("Tool '%s' cost: $%.4f", sanitize(toolName), cost);
            }
        }

        return cost;
    }

    /**
     * Get cost for a specific tool, by dispatch name ({@code searchWeb}) or by
     * configuration slug ({@code websearch}). A slug aggregates every dispatch name
     * priced under it; a dispatch name wins when a string is both.
     */
    public ToolCostMetrics getToolCosts(String toolName) {
        ToolCostMetrics byDispatchName = toolCosts.get(toolName);
        return byDispatchName != null ? byDispatchName : canonicalToolCosts.get(toolName);
    }

    /**
     * Get cost for a conversation. Counts as activity: a conversation whose spend
     * is still being inspected must not be picked as an eviction victim.
     */
    public ConversationCostMetrics getConversationCosts(String conversationId) {
        ConversationCostMetrics metrics = conversationCosts.get(conversationId);
        if (metrics != null) {
            metrics.touch();
        }
        return metrics;
    }

    /**
     * Get total cost across all tools and conversations
     */
    public double getTotalCost() {
        return totalCost.sum();
    }

    /**
     * Check if conversation is within budget
     */
    public boolean isWithinBudget(String conversationId, double maxBudget) {
        var shared = sharedCost(conversationId);
        if (shared.isPresent()) {
            // The larger of the two: a charge whose shared update lost every CAS attempt
            // is in the local total only, and must still count against the budget.
            ConversationCostMetrics local = conversationCosts.get(conversationId);
            double total = Math.max(shared.getAsDouble(), local == null ? 0.0 : local.getTotalCost());
            boolean within = total <= maxBudget;
            if (!within) {
                if (local != null) {
                    local.markExhausted();
                }
                recordMeter(() -> meterRegistry.counter("eddi.tool.budget.exceeded").increment());
                LOGGER.warn(String.format("Conversation %s exceeded budget (cluster-wide): $%.4f > $%.4f", sanitize(conversationId),
                        total, maxBudget));
            }
            return within;
        }
        ConversationCostMetrics metrics = conversationCosts.get(conversationId);
        if (metrics == null) {
            return true;
        }
        metrics.touch();

        boolean withinBudget = metrics.getTotalCost() <= maxBudget;

        if (!withinBudget) {
            metrics.markExhausted();
            // Record budget exceeded event
            recordMeter(() -> meterRegistry.counter("eddi.tool.budget.exceeded").increment());

            LOGGER.warn(String.format("Conversation %s exceeded budget: $%.4f > $%.4f", sanitize(conversationId), metrics.getTotalCost(), maxBudget));
        }

        return withinBudget;
    }

    /**
     * Evict the <em>least recently touched</em> conversation cost entries once the
     * map exceeds {@link #MAX_CONVERSATION_ENTRIES}, down to 90% of the cap.
     * <p>
     * Order matters, and the previous implementation had none: it iterated
     * {@code ConcurrentHashMap.keySet()}, whose order is a function of hash bucket
     * layout, and removed whatever came first. Above the cap it could therefore
     * drop a conversation that was mid-turn — and dropping an entry here is not
     * merely a lost metric, it resets that conversation's accumulated spend to $0,
     * so {@link #isWithinBudget} would let it start spending its whole budget
     * again. Ordering by last touch makes the victims the conversations that have
     * actually gone quiet.
     * <p>
     * {@link #getConversationCosts} and {@link #isWithinBudget} count as touches,
     * so a conversation that is only being budget-checked still looks alive.
     * <p>
     * A conversation already found over its budget ({@code exhausted}) is evicted
     * only after every under-budget entry, however quiet it has been: dropping it
     * would turn "over budget" into "never spent" for its next turn. The cap still
     * holds — if exhausted entries alone exceed it, the oldest of them go.
     * <p>
     * The conversation being charged is never a victim. It is the most recently
     * touched entry, so it normally sorts last anyway — but when exhausted entries
     * fill nearly the whole map, every under-budget entry goes first, and that
     * included the one this very call just charged: its next budget check then
     * found no record and treated it as new.
     *
     * @param chargedConversationId
     *            the conversation whose charge triggered this pass, kept whatever
     *            the ordering says; {@code null} for none
     */
    void evictIfNeeded(String chargedConversationId) {
        if (conversationCosts.size() <= MAX_CONVERSATION_ENTRIES) {
            return;
        }
        int toRemove = conversationCosts.size() - (int) (MAX_CONVERSATION_ENTRIES * 0.9);
        var oldestFirst = conversationCosts.entrySet().stream()
                .filter(entry -> !entry.getKey().equals(chargedConversationId))
                .sorted(Comparator
                        .comparing((Map.Entry<String, ConversationCostMetrics> entry) -> entry.getValue().isExhausted())
                        .thenComparingLong(entry -> entry.getValue().lastTouchedNanos()))
                .limit(toRemove)
                .map(Map.Entry::getKey)
                .toList();

        int removed = 0;
        for (String conversationId : oldestFirst) {
            if (conversationCosts.remove(conversationId) != null) {
                removed++;
            }
        }
        LOGGER.info("Evicted " + removed + " least-recently-used conversation cost entries (size is now " + conversationCosts.size() + ")");
    }

    /**
     * Reset all cost tracking
     */
    public void resetAll() {
        toolCosts.clear();
        canonicalToolCosts.clear();
        conversationCosts.clear();
        totalCost.reset();
        LOGGER.info("Reset all tool cost tracking");
    }

    /**
     * Get cost summary
     */
    public String getCostSummary() {
        StringBuilder sb = new StringBuilder();
        sb.append("Tool Cost Summary:\n");
        sb.append(String.format("Total Cost: $%.4f\n", totalCost.sum()));
        sb.append("Per-Tool Costs:\n");

        toolCosts.values().forEach(metrics -> {
            sb.append(String.format("  - %s: %d calls, $%.4f total, $%.4f avg\n", metrics.toolName, metrics.getCallCount(), metrics.getTotalCost(),
                    metrics.getAverageCost()));
        });

        return sb.toString();
    }
}
