/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels.model;

import ai.labs.eddi.engine.runtime.internal.CronParser;
import ai.labs.eddi.modules.ingestion.crawl.CrawlUrls;
import ai.labs.eddi.modules.llm.tools.UrlValidationUtils;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.net.InetAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The {@code watch} block of a {@code channelType: "watch"} integration: which
 * feeds to read, which items count, and how they are delivered to the targets.
 * Every field but {@code sources} may be left out; the {@code effective*}
 * methods apply the default, and {@link #validate()} holds the bounds.
 *
 * @see ChannelIntegrationConfiguration#getWatch()
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record WatchSettings(
        Integer pollSeconds,
        List<Source> sources,
        Filter filter,
        List<String> events,
        String firstRun,
        DeliveryOptions delivery,
        Limits limits,
        String inputTemplate,
        String cron,
        String timeZone) {

    /** Settings polled on an interval: no {@code cron}, no {@code timeZone}. */
    public WatchSettings(Integer pollSeconds, List<Source> sources, Filter filter, List<String> events, String firstRun, DeliveryOptions delivery,
            Limits limits, String inputTemplate) {
        this(pollSeconds, sources, filter, events, firstRun, delivery, limits, inputTemplate, null, null);
    }

    /** The channel type this applies to. */
    public static final String CHANNEL_TYPE = "watch";

    public static final int DEFAULT_POLL_SECONDS = 900;
    public static final int MIN_POLL_SECONDS = 300;
    public static final int MAX_POLL_SECONDS = 86_400;
    public static final int MAX_SOURCES = 50;
    public static final int MAX_TAGS = 10;
    public static final int MAX_TAG_LENGTH = 50;
    public static final int MAX_LABEL_LENGTH = 200;
    public static final int MAX_URL_LENGTH = 2048;
    public static final int MAX_TERMS = 100;
    public static final int MAX_TERM_LENGTH = 200;
    public static final int MAX_AGE_HOURS = 8760;
    public static final int DEFAULT_MAX_ITEMS = 20;
    public static final int MAX_ITEMS = 50;
    public static final int DEFAULT_MAX_ITEMS_PER_POLL = 50;
    public static final int MAX_ITEMS_PER_POLL = 200;
    public static final int DEFAULT_MAX_DELIVERIES_PER_DAY = 100;
    public static final int MAX_DELIVERIES_PER_DAY = 1000;
    public static final int MAX_INPUT_TEMPLATE_LENGTH = 4000;
    public static final int DEFAULT_MAX_ATTEMPTS = 5;
    public static final int MAX_MAX_ATTEMPTS = 20;
    public static final int DEFAULT_MAX_WAITING_ITEMS = 1000;
    public static final int MIN_WAITING_ITEMS = 50;
    public static final int MAX_WAITING_ITEMS = 5000;

    public static final String TYPE_FEED = "feed";
    public static final String EVENT_NEW = "NEW";
    public static final String EVENT_CHANGED = "CHANGED";
    public static final String FIRST_RUN_BASELINE = "BASELINE";
    public static final String FIRST_RUN_LATEST = "LATEST";
    public static final String MODE_DIGEST = "DIGEST";
    public static final String MODE_PER_ITEM = "PER_ITEM";

    private static final Pattern SOURCE_ID = Pattern.compile("[a-z0-9-]{1,40}");

    /** Query parameters that name a credential. */
    private static final Set<String> CREDENTIAL_PARAMETERS = Set.of("access_token", "api_key", "apikey", "auth", "auth_token",
            "client_secret", "password", "passwd", "secret", "token");

    /** One feed. {@code id} keys the item history, so it must stay stable. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Source(String id, String type, String url, String label, List<String> tags) {

        /** The label, or the id when there is none. */
        public String effectiveLabel() {
            return label == null || label.isBlank() ? id : label;
        }

        public List<String> effectiveTags() {
            return tags == null ? List.of() : tags;
        }
    }

    /** Which new items are delivered. All conditions must hold. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Filter(List<String> includeAny, List<String> excludeAny, Integer maxAgeHours) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DeliveryOptions(String mode, Integer maxItems) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Limits(Integer maxItemsPerPoll, Integer maxDeliveriesPerDay, Double dailyCostBudgetUsd, Integer maxAttempts,
            Integer maxWaitingItems) {

        /** Limits with the default attempts and waiting items. */
        public Limits(Integer maxItemsPerPoll, Integer maxDeliveriesPerDay, Double dailyCostBudgetUsd) {
            this(maxItemsPerPoll, maxDeliveriesPerDay, dailyCostBudgetUsd, null, null);
        }
    }

    public int effectivePollSeconds() {
        return pollSeconds == null ? DEFAULT_POLL_SECONDS : pollSeconds;
    }

    /** Whether the feeds are read at fixed times instead of on an interval. */
    public boolean usesCron() {
        return cron != null && !cron.isBlank();
    }

    /**
     * The zone {@code cron} is read in: {@code timeZone}, else the given default.
     */
    public ZoneId zone(String defaultZone) {
        return ZoneId.of(timeZone == null || timeZone.isBlank() ? defaultZone : timeZone);
    }

    /**
     * The interval the back-off of a failing source or delivery grows from:
     * {@code pollSeconds}, or under a cron its shortest gap, at most
     * {@value #DEFAULT_POLL_SECONDS} seconds, so that a cron with long gaps retries
     * at its next time.
     */
    public int backoffBaseSeconds() {
        if (!usesCron()) {
            return effectivePollSeconds();
        }
        try {
            long gap = CronParser.computeMinIntervalSeconds(cron.strip(), ZoneOffset.UTC);
            return (int) Math.max(MIN_POLL_SECONDS, Math.min(DEFAULT_POLL_SECONDS, gap));
        } catch (RuntimeException e) {
            return DEFAULT_POLL_SECONDS;
        }
    }

    /**
     * Why {@code cron} and {@code timeZone} cannot make a schedule, as messages fit
     * for a 400; empty without a cron.
     */
    public List<String> cronErrors(String defaultZone) {
        List<String> errors = new ArrayList<>();
        if (cron == null) {
            if (timeZone != null) {
                errors.add("watch.timeZone applies only together with watch.cron.");
            }
            return errors;
        }
        if (timeZone != null && !ZoneId.getAvailableZoneIds().contains(timeZone)) {
            errors.add("watch.timeZone must be an IANA time zone such as Europe/Vienna.");
            return errors;
        }
        if (cron.isBlank()) {
            errors.add("watch.cron must be a 5-field cron expression, or left out.");
            return errors;
        }
        try {
            String expression = cron.strip();
            ZoneId zone = zone(defaultZone);
            CronParser.validate(expression);
            long gap = CronParser.computeMinIntervalSeconds(expression, zone);
            if (gap < MIN_POLL_SECONDS) {
                errors.add("watch.cron fires every " + gap + " s; two polls must be at least " + MIN_POLL_SECONDS + " s apart.");
            }
            CronParser.computeNextFire(expression, Instant.now(), zone);
        } catch (RuntimeException e) {
            errors.add("watch.cron is not a usable 5-field cron expression: " + e.getMessage());
        }
        return errors;
    }

    public List<Source> effectiveSources() {
        return sources == null ? List.of() : sources;
    }

    public Filter effectiveFilter() {
        return filter == null ? new Filter(null, null, null) : filter;
    }

    /** Whether changes of known items are delivered too. */
    public boolean deliversChanges() {
        return events != null && events.stream().anyMatch(e -> EVENT_CHANGED.equalsIgnoreCase(e));
    }

    public boolean latestOnFirstRun() {
        return FIRST_RUN_LATEST.equalsIgnoreCase(firstRun);
    }

    public boolean perItem() {
        return delivery != null && MODE_PER_ITEM.equalsIgnoreCase(delivery.mode());
    }

    public int maxItems() {
        return delivery == null || delivery.maxItems() == null ? DEFAULT_MAX_ITEMS : delivery.maxItems();
    }

    public int maxItemsPerPoll() {
        return limits == null || limits.maxItemsPerPoll() == null ? DEFAULT_MAX_ITEMS_PER_POLL : limits.maxItemsPerPoll();
    }

    public int maxDeliveriesPerDay() {
        return limits == null || limits.maxDeliveriesPerDay() == null ? DEFAULT_MAX_DELIVERIES_PER_DAY : limits.maxDeliveriesPerDay();
    }

    /** Attempts before a delivery is given up. */
    public int maxAttempts() {
        return limits == null || limits.maxAttempts() == null ? DEFAULT_MAX_ATTEMPTS : limits.maxAttempts();
    }

    /** Most items waiting for delivery; the oldest beyond it are dropped. */
    public int maxWaitingItems() {
        return limits == null || limits.maxWaitingItems() == null ? DEFAULT_MAX_WAITING_ITEMS : limits.maxWaitingItems();
    }

    /** The limits in effect, every default applied. */
    public Limits effectiveLimits() {
        return new Limits(maxItemsPerPoll(), maxDeliveriesPerDay(), dailyCostBudgetUsd(), maxAttempts(), maxWaitingItems());
    }

    /** Null means no cost budget. */
    public Double dailyCostBudgetUsd() {
        return limits == null ? null : limits.dailyCostBudgetUsd();
    }

    /** {@link #validate(String)} with UTC as the deployment's time zone. */
    public List<String> validate() {
        return validate("UTC");
    }

    /**
     * Every reason these settings cannot be saved, as messages fit for a 400.
     *
     * @param defaultZone
     *            the deployment's {@code eddi.schedule.default-timezone}
     */
    public List<String> validate(String defaultZone) {
        List<String> errors = new ArrayList<>();
        if (cron != null && pollSeconds != null) {
            errors.add("Set watch.cron or watch.pollSeconds, not both.");
        }
        errors.addAll(cronErrors(defaultZone));
        range(errors, "watch.pollSeconds", pollSeconds, MIN_POLL_SECONDS, MAX_POLL_SECONDS);
        validateSources(errors);
        validateFilter(errors);
        validateEvents(errors);
        if (firstRun != null && !FIRST_RUN_BASELINE.equalsIgnoreCase(firstRun) && !FIRST_RUN_LATEST.equalsIgnoreCase(firstRun)) {
            errors.add("watch.firstRun must be BASELINE or LATEST.");
        }
        if (delivery != null) {
            if (delivery.mode() != null && !MODE_DIGEST.equalsIgnoreCase(delivery.mode())
                    && !MODE_PER_ITEM.equalsIgnoreCase(delivery.mode())) {
                errors.add("watch.delivery.mode must be DIGEST or PER_ITEM.");
            }
            range(errors, "watch.delivery.maxItems", delivery.maxItems(), 1, MAX_ITEMS);
        }
        if (limits != null) {
            range(errors, "watch.limits.maxItemsPerPoll", limits.maxItemsPerPoll(), 1, MAX_ITEMS_PER_POLL);
            range(errors, "watch.limits.maxDeliveriesPerDay", limits.maxDeliveriesPerDay(), 1, MAX_DELIVERIES_PER_DAY);
            range(errors, "watch.limits.maxAttempts", limits.maxAttempts(), 1, MAX_MAX_ATTEMPTS);
            range(errors, "watch.limits.maxWaitingItems", limits.maxWaitingItems(), MIN_WAITING_ITEMS, MAX_WAITING_ITEMS);
            Double budget = limits.dailyCostBudgetUsd();
            if (budget != null && !(Double.isFinite(budget) && budget > 0)) {
                errors.add("watch.limits.dailyCostBudgetUsd must be a positive number, or left out for no budget.");
            }
        }
        if (inputTemplate != null && inputTemplate.length() > MAX_INPUT_TEMPLATE_LENGTH) {
            errors.add("watch.inputTemplate is longer than " + MAX_INPUT_TEMPLATE_LENGTH + " characters.");
        }
        return errors;
    }

    private void validateSources(List<String> errors) {
        if (sources == null || sources.isEmpty()) {
            errors.add("watch.sources needs at least one source.");
            return;
        }
        if (sources.size() > MAX_SOURCES) {
            errors.add("watch.sources holds at most " + MAX_SOURCES + " sources.");
            return;
        }
        Set<String> ids = new HashSet<>();
        for (Source source : sources) {
            if (source == null || source.id() == null || !SOURCE_ID.matcher(source.id()).matches()) {
                errors.add("Every source needs an id of 1 to 40 characters from a-z, 0-9 and '-'.");
                continue;
            }
            String where = "watch.sources[" + source.id() + "]";
            if (!ids.add(source.id())) {
                errors.add("The source id '" + source.id() + "' is used twice.");
            }
            if (source.type() != null && !TYPE_FEED.equals(source.type())) {
                errors.add(where + ".type must be 'feed'.");
            }
            String urlError = urlError(source.url());
            if (urlError != null) {
                errors.add(where + ".url " + urlError);
            }
            if (source.label() != null && source.label().length() > MAX_LABEL_LENGTH) {
                errors.add(where + ".label is longer than " + MAX_LABEL_LENGTH + " characters.");
            }
            if (source.tags() != null && (source.tags().size() > MAX_TAGS
                    || source.tags().stream().anyMatch(t -> t == null || t.isBlank() || t.length() > MAX_TAG_LENGTH))) {
                errors.add(where + ".tags holds at most " + MAX_TAGS + " non-blank tags of " + MAX_TAG_LENGTH + " characters.");
            }
        }
    }

    /**
     * Why {@code url} cannot be watched, or null. No DNS lookup: the fetch applies
     * the strict SSRF rules to every request and redirect hop.
     */
    static String urlError(String url) {
        if (url == null || url.isBlank()) {
            return "is required.";
        }
        if (url.length() > MAX_URL_LENGTH) {
            return "is longer than " + MAX_URL_LENGTH + " characters.";
        }
        if (url.contains("${")) {
            return "must not contain a ${...} reference: a watch reads public addresses only.";
        }
        String stripped = url.strip();
        URI uri;
        try {
            if (!CrawlUrls.isHttpScheme(stripped)) {
                return "must be an http or https URL.";
            }
            uri = UrlValidationUtils.validateUrlSyntax(CrawlUrls.fetchable(stripped));
        } catch (IllegalArgumentException e) {
            return "is not a valid http or https URL.";
        }
        if (uri.getRawUserInfo() != null) {
            return "must not carry credentials (user:password@host).";
        }
        String query = uri.getRawQuery();
        if (query != null) {
            for (String pair : query.split("&")) {
                int equals = pair.indexOf('=');
                // Decoded, as the server will read it: api%5Fkey is api_key.
                String name = URLDecoder.decode(equals < 0 ? pair : pair.substring(0, equals), StandardCharsets.UTF_8)
                        .toLowerCase(Locale.ROOT);
                if (CREDENTIAL_PARAMETERS.contains(name)) {
                    return "must not carry a credential in the query (parameter '" + name + "').";
                }
            }
        }
        return isBlockedHost(uri.getHost().toLowerCase(Locale.ROOT)) ? "points to a blocked or private address." : null;
    }

    private static boolean isBlockedHost(String host) {
        if (UrlValidationUtils.isBlockedHostname(host) || host.endsWith(".localhost")) {
            return true;
        }
        String literal = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        try {
            return UrlValidationUtils.isPrivateAddress(InetAddress.ofLiteral(literal));
        } catch (IllegalArgumentException notALiteral) {
            return false;
        }
    }

    private void validateFilter(List<String> errors) {
        if (filter == null) {
            return;
        }
        terms(errors, "watch.filter.includeAny", filter.includeAny());
        terms(errors, "watch.filter.excludeAny", filter.excludeAny());
        range(errors, "watch.filter.maxAgeHours", filter.maxAgeHours(), 1, MAX_AGE_HOURS);
    }

    private static void terms(List<String> errors, String field, List<String> values) {
        if (values != null && (values.size() > MAX_TERMS
                || values.stream().anyMatch(v -> v == null || v.isBlank() || v.length() > MAX_TERM_LENGTH))) {
            errors.add(field + " holds at most " + MAX_TERMS + " non-blank terms of " + MAX_TERM_LENGTH + " characters.");
        }
    }

    private void validateEvents(List<String> errors) {
        if (events == null) {
            return;
        }
        boolean unknown = events.stream().anyMatch(e -> !EVENT_NEW.equalsIgnoreCase(e) && !EVENT_CHANGED.equalsIgnoreCase(e));
        if (unknown || events.stream().noneMatch(e -> EVENT_NEW.equalsIgnoreCase(e))) {
            errors.add("watch.events must be [\"NEW\"] or [\"NEW\", \"CHANGED\"].");
        }
    }

    private static void range(List<String> errors, String field, Integer value, int min, int max) {
        if (value != null && (value < min || value > max)) {
            errors.add(field + " must be from " + min + " to " + max + ".");
        }
    }
}
