/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.modules.ingestion.IngestionPipeline;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.KnowledgeBaseReference;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.RetrievalFilterCondition;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import dev.langchain4j.store.embedding.filter.Filter;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;

/**
 * Turns the {@code filters} of a knowledge base reference into the metadata
 * filter the vector store applies while it searches.
 *
 * <p>
 * The rule throughout is that a filter never silently widens a search: whatever
 * cannot be built completely refuses the knowledge base for the turn. The one
 * exception is {@code onEmptyFilterValue: skipCondition}, which the author asks
 * for.
 *
 * <p>
 * Only keys that EDDI's ingestion writes onto chunks can be filtered on. A
 * chunk without the filtered key never matches. Dates are compared as epoch
 * milliseconds, never as text.
 */
final class KnowledgeBaseFilters {

    /** Skip the whole knowledge base when a value renders empty (default). */
    static final String NO_RESULTS = "noResults";
    /** Leave the condition out, with a warning, when its value renders empty. */
    static final String SKIP_CONDITION = "skipCondition";

    static final String REFUSED_EMPTY_VALUE = "emptyValue";
    static final String REFUSED_INVALID_VALUE = "invalidValue";
    static final String REFUSED_INVALID_CONFIGURATION = "invalidConfiguration";
    static final String REFUSED_RENDER_FAILED = "renderFailed";

    /** Keys holding text: {@code equals} and {@code oneOf}. */
    static final Set<String> TEXT_KEYS = Set.of(IngestionPipeline.METADATA_SOURCE, "source", IngestionPipeline.METADATA_TITLE,
            IngestionPipeline.METADATA_URL, IngestionPipeline.METADATA_DOCUMENT_ID);

    /** Keys holding a date, mapped to the numeric key that is compared. */
    static final Map<String, String> DATE_KEYS = Map.of(IngestionPipeline.METADATA_INGESTED_AT,
            IngestionPipeline.METADATA_INGESTED_AT_MILLIS);

    static final int MAX_CONDITIONS = 20;
    static final int MAX_VALUES = 100;
    static final int MAX_AGE_DAYS = 36_500;

    private KnowledgeBaseFilters() {
    }

    /**
     * @param filter
     *            what to search with; null when no condition applies
     * @param appliedKeys
     *            keys the filter holds
     * @param skippedKeys
     *            keys left out under {@code skipCondition}
     * @param refusal
     *            why the knowledge base must not be searched; null when it may
     * @param refusedKeys
     *            the keys that caused the refusal
     */
    record Compiled(Filter filter, List<String> appliedKeys, List<String> skippedKeys, String refusal, List<String> refusedKeys) {

        static final Compiled NONE = new Compiled(null, List.of(), List.of(), null, List.of());

        static Compiled refused(String reason, String key) {
            return new Compiled(null, List.of(), List.of(), reason, List.of(key == null ? "?" : key));
        }
    }

    /** Both, either or neither. */
    static Filter and(Filter first, Filter second) {
        if (first == null) {
            return second;
        }
        return second == null ? first : Filter.and(first, second);
    }

    /** Appends what is wrong with the filters of a task's references. */
    static void addProblems(List<KnowledgeBaseReference> references, String taskPath, List<String> problems) {
        if (references == null) {
            return;
        }
        for (int i = 0; i < references.size(); i++) {
            KnowledgeBaseReference reference = references.get(i);
            if (reference != null) {
                problems.addAll(problems(reference, taskPath + ".knowledgeBases[" + i + "]"));
            }
        }
    }

    static List<String> problems(KnowledgeBaseReference reference, String path) {
        List<String> problems = new ArrayList<>();
        String onEmpty = reference.getOnEmptyFilterValue();
        if (onEmpty != null && !NO_RESULTS.equals(onEmpty) && !SKIP_CONDITION.equals(onEmpty)) {
            problems.add(path + ".onEmptyFilterValue must be '" + NO_RESULTS + "' or '" + SKIP_CONDITION + "'");
        }
        List<RetrievalFilterCondition> conditions = reference.getFilters();
        if (conditions == null) {
            return problems;
        }
        if (conditions.size() > MAX_CONDITIONS) {
            problems.add(path + ".filters has more than " + MAX_CONDITIONS + " conditions");
        }
        for (int i = 0; i < conditions.size(); i++) {
            String problem = problem(conditions.get(i));
            if (problem != null) {
                problems.add(path + ".filters[" + i + "]" + problem);
            }
        }
        return problems;
    }

    /** What is wrong with a condition's shape, or null. */
    private static String problem(RetrievalFilterCondition condition) {
        if (condition == null) {
            return " is null";
        }
        String key = condition.getKey();
        boolean text = key != null && TEXT_KEYS.contains(key);
        boolean date = key != null && DATE_KEYS.containsKey(key);
        if (!text && !date) {
            return ".key must be one of " + knownKeys();
        }
        long operators = Stream.of(condition.getEquals(), condition.getOneOf(), condition.getSince(), condition.getAfter(),
                condition.getBefore(), condition.getMaxAgeDays()).filter(Objects::nonNull).count();
        if (operators != 1) {
            return " needs exactly one of equals, oneOf, since, after, before, maxAgeDays";
        }
        boolean textOperator = condition.getEquals() != null || condition.getOneOf() != null;
        if (text != textOperator) {
            return text
                    ? ": '" + key + "' holds text and takes equals or oneOf"
                    : ": '" + key + "' holds a date and takes since, after, before or maxAgeDays";
        }
        if (condition.getOneOf() != null) {
            List<String> values = condition.getOneOf();
            if (values.isEmpty() || values.size() > MAX_VALUES || values.stream().anyMatch(v -> v == null || v.isBlank())) {
                return ".oneOf needs 1 to " + MAX_VALUES + " non-blank values";
            }
            return null;
        }
        if (condition.getMaxAgeDays() != null) {
            return condition.getMaxAgeDays() < 1 || condition.getMaxAgeDays() > MAX_AGE_DAYS
                    ? ".maxAgeDays must be between 1 and " + MAX_AGE_DAYS
                    : null;
        }
        String value = firstNonNull(condition.getEquals(), condition.getSince(), condition.getAfter(), condition.getBefore());
        if (value.isBlank()) {
            return " has a blank value";
        }
        if (date && !value.contains("{") && parse(value.strip()) == null) {
            return ": a date is 'yyyy-MM-dd' or an instant with an offset, such as 2026-01-31T12:00:00Z";
        }
        return null;
    }

    private static List<String> knownKeys() {
        var keys = new ArrayList<>(TEXT_KEYS);
        keys.addAll(DATE_KEYS.keySet());
        keys.sort(null);
        return keys;
    }

    /**
     * Builds the filter of a reference for this turn.
     *
     * @param templating
     *            renders values that contain a template; may be null
     * @param templateData
     *            the turn's data, asked for only when a value needs rendering
     */
    static Compiled compile(KnowledgeBaseReference reference, ITemplatingEngine templating,
                            Supplier<Map<String, Object>> templateData, Clock clock) {
        if (reference == null || (reference.getFilters() == null || reference.getFilters().isEmpty())) {
            return Compiled.NONE;
        }
        // Saving refuses these; an import or a stored document can still carry them.
        if (!problems(reference, "").isEmpty()) {
            String key = reference.getFilters().stream().filter(c -> c != null && problem(c) != null).map(RetrievalFilterCondition::getKey)
                    .filter(Objects::nonNull).findFirst().orElse(null);
            return Compiled.refused(REFUSED_INVALID_CONFIGURATION, key);
        }
        boolean skipEmpty = SKIP_CONDITION.equals(reference.getOnEmptyFilterValue());
        Filter filter = null;
        var applied = new LinkedHashSet<String>();
        var skipped = new LinkedHashSet<String>();
        for (RetrievalFilterCondition condition : reference.getFilters()) {
            String key = condition.getKey();
            Filter next;
            try {
                if (condition.getMaxAgeDays() != null) {
                    long cutoff = ceilMillis(clock.instant().minus(Duration.ofDays(condition.getMaxAgeDays())));
                    next = metadataKey(DATE_KEYS.get(key)).isGreaterThanOrEqualTo(cutoff);
                } else if (condition.getOneOf() != null) {
                    var values = new LinkedHashSet<String>();
                    for (String template : condition.getOneOf()) {
                        String value = render(template, templating, templateData);
                        if (!value.isEmpty()) {
                            values.add(value);
                        }
                    }
                    // A dropped element narrows the list, so it is safe either way.
                    next = values.isEmpty() ? null : metadataKey(key).isIn(values);
                } else {
                    String value = render(
                            firstNonNull(condition.getEquals(), condition.getSince(), condition.getAfter(), condition.getBefore()),
                            templating, templateData);
                    if (value.isEmpty()) {
                        next = null;
                    } else if (condition.getEquals() != null) {
                        next = metadataKey(key).isEqualTo(value);
                    } else {
                        next = dateFilter(DATE_KEYS.get(key), condition, value);
                        if (next == null) {
                            return Compiled.refused(REFUSED_INVALID_VALUE, key);
                        }
                    }
                }
            } catch (ITemplatingEngine.TemplateEngineException | RuntimeException e) {
                return Compiled.refused(REFUSED_RENDER_FAILED, key);
            }
            if (next == null) {
                if (!skipEmpty) {
                    return Compiled.refused(REFUSED_EMPTY_VALUE, key);
                }
                skipped.add(key);
                continue;
            }
            applied.add(key);
            filter = and(filter, next);
        }
        return new Compiled(filter, List.copyOf(applied), List.copyOf(skipped), null, List.of());
    }

    /**
     * The template is the configured text; what it renders is a value and is never
     * rendered again.
     */
    private static String render(String template, ITemplatingEngine templating, Supplier<Map<String, Object>> templateData)
            throws ITemplatingEngine.TemplateEngineException {
        if (!template.contains("{")) {
            return template.strip();
        }
        if (templating == null) {
            throw new IllegalStateException("no templating engine");
        }
        String rendered = templating.processTemplate(template, templateData.get());
        return rendered == null ? "" : rendered.strip();
    }

    /** A date, or an instant when the text names a time; null when neither. */
    private record Moment(Instant instant, boolean wholeDay) {
    }

    private static Moment parse(String text) {
        try {
            if (text.indexOf('T') < 0) {
                return new Moment(LocalDate.parse(text).atStartOfDay(ZoneOffset.UTC).toInstant(), true);
            }
            return new Moment(OffsetDateTime.parse(text).toInstant(), false);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /**
     * A date-only value means the whole UTC day: {@code since} includes it,
     * {@code after} starts with the next one, {@code before} ends before it. Stored
     * times are whole milliseconds; a finer bound is rounded so that nothing
     * outside it is admitted.
     */
    private static Filter dateFilter(String storedKey, RetrievalFilterCondition condition, String value) {
        Moment moment = parse(value);
        if (moment == null) {
            return null;
        }
        Instant instant = moment.instant();
        long floor = instant.toEpochMilli();
        long ceil = ceilMillis(instant);
        if (condition.getSince() != null) {
            return metadataKey(storedKey).isGreaterThanOrEqualTo(ceil);
        }
        if (condition.getAfter() != null) {
            return moment.wholeDay()
                    ? metadataKey(storedKey).isGreaterThanOrEqualTo(instant.plus(Duration.ofDays(1)).toEpochMilli())
                    : metadataKey(storedKey).isGreaterThan(floor);
        }
        // Below the ceiling: a bound with a fraction still admits the millisecond it
        // starts in.
        return metadataKey(storedKey).isLessThan(ceil);
    }

    /** The first whole millisecond at or after {@code instant}. */
    private static long ceilMillis(Instant instant) {
        long floor = instant.toEpochMilli();
        return instant.getNano() % 1_000_000 != 0 ? Math.addExact(floor, 1) : floor;
    }

    private static String firstNonNull(String... values) {
        for (String value : values) {
            if (value != null) {
                return value;
            }
        }
        return "";
    }
}
