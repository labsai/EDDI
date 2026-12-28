/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.guardrails.impl;

import ai.labs.eddi.modules.llm.guardrails.ContentGuardrail;
import ai.labs.eddi.modules.llm.guardrails.GuardrailAction;
import ai.labs.eddi.modules.llm.guardrails.GuardrailContext;
import ai.labs.eddi.modules.llm.guardrails.GuardrailPhase;
import ai.labs.eddi.modules.llm.guardrails.GuardrailUndecidedException;
import ai.labs.eddi.modules.llm.guardrails.GuardrailVerdict;
import ai.labs.eddi.modules.llm.guardrails.SourceText;
import ai.labs.eddi.modules.llm.guardrails.TurnSources;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * {@code near-copy} — output and tool-call arguments. Deterministic: flags text
 * that repeats one of the turn's {@link TurnSources source texts} too closely.
 * No model call. It finds copied wording, not paraphrase or translation.
 * <h3>Parameters (plain strings)</h3>
 * <ul>
 * <li>{@code maxSharedWords} (default 12): a run of at least this many words
 * that also appears in a source, in the same order, is a finding;</li>
 * <li>{@code maxOverlapPercent} (optional): a finding when more than this share
 * of the text's word 5-grams occurs in one source. Only for texts of at least
 * {@value #MIN_OVERLAP_WORDS} counted words;</li>
 * <li>{@code ignoreQuoted} (default true) and {@code maxQuotedWords} (default
 * 40): a quoted passage up to that length is not counted and ends a run;</li>
 * <li>{@code allow}: one phrase per line (long official names). Its words do
 * not count towards a run, but do not end it either;</li>
 * <li>{@code sources}: which kinds to compare with, comma-separated:
 * {@code retrieved}, {@code tools}, {@code contributed} (default all);</li>
 * <li>{@code excludeTools}: tool names whose results are not sources, separated
 * by commas or lines;</li>
 * <li>{@code failMode}, as for every guardrail.</li>
 * </ul>
 * <h3>Verdicts</h3> A finding's reason is {@code near_copy:run:<words>} or
 * {@code near_copy:overlap:<percent>}; neither it nor the corrective message
 * carries any of the text. With no source text the check cannot run: the text
 * passes and {@value #REASON_NO_SOURCES} is recorded, unless {@code failMode}
 * is explicitly {@code closed}, which makes it could-not-decide. A text or
 * source beyond the size caps with nothing found in what was read is
 * could-not-decide, never a clean pass.
 */
@ApplicationScoped
public class NearCopyGuardrail implements ContentGuardrail {

    public static final String TYPE = "near-copy";

    public static final String REASON_RUN = "near_copy:run:";
    public static final String REASON_OVERLAP = "near_copy:overlap:";
    public static final String REASON_NO_SOURCES = "near_copy_no_sources";
    public static final String REASON_TEXT_TOO_LARGE = "near_copy_text_too_large";
    public static final String REASON_SOURCES_TOO_LARGE = "near_copy_sources_too_large";
    public static final String REASON_INVALID = "near_copy_invalid";

    static final String PARAM_MAX_SHARED_WORDS = "maxSharedWords";
    static final String PARAM_MAX_OVERLAP_PERCENT = "maxOverlapPercent";
    static final String PARAM_IGNORE_QUOTED = "ignoreQuoted";
    static final String PARAM_MAX_QUOTED_WORDS = "maxQuotedWords";
    static final String PARAM_ALLOW = "allow";
    static final String PARAM_SOURCES = "sources";
    static final String PARAM_EXCLUDE_TOOLS = "excludeTools";
    private static final String PARAM_FAIL_MODE = "failMode";

    static final int DEFAULT_MAX_SHARED_WORDS = 12;
    static final int DEFAULT_MAX_QUOTED_WORDS = 40;
    static final int MIN_SHARED_WORDS = 3;
    static final int MAX_SHARED_WORDS = 1000;
    static final int MIN_OVERLAP_WORDS = 40;
    static final int OVERLAP_GRAM = 5;
    static final int MAX_TEXT_CHARS = 200_000;
    static final int MAX_ALLOW_CHARS = 20_000;

    private static final Set<String> KINDS = Set.of(SourceText.KIND_RETRIEVED, SourceText.KIND_TOOLS, SourceText.KIND_CONTRIBUTED);
    private static final long HASH_BASE = 1_000_003L;

    static final String HINT = "The text repeats passages of a source too closely. Rewrite those passages in your own words, "
            + "or put them in quotation marks as a short quotation and say who it is from. Reply with the corrected text only.";

    /** The parameters, read. */
    private record Settings(int maxSharedWords, int maxOverlapPercent, boolean ignoreQuoted, int maxQuotedWords, List<String> allow,
            Set<String> kinds, Set<String> excludedTools) {
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public Set<GuardrailPhase> phases() {
        return Set.of(GuardrailPhase.OUTPUT, GuardrailPhase.TOOL_CALL);
    }

    @Override
    public boolean screensHistory() {
        return false;
    }

    @Override
    public String validateAction(GuardrailAction action) {
        return action == GuardrailAction.REDACT
                ? "the near-copy guardrail cannot redact; use block, reprompt, warn or (tool calls) require_approval"
                : null;
    }

    @Override
    public String validate(Map<String, String> parameters) {
        try {
            settings(parameters != null ? parameters : Map.of());
            return null;
        } catch (IllegalArgumentException e) {
            return "near-copy guardrail: " + e.getMessage();
        }
    }

    @Override
    public GuardrailVerdict evaluate(String text, GuardrailContext context) {
        Settings settings;
        try {
            settings = settings(context.parameters());
        } catch (IllegalArgumentException e) {
            throw new GuardrailUndecidedException(REASON_INVALID, 0.0);
        }
        boolean textCut = text.length() > MAX_TEXT_CHARS;
        NearCopyText.Words words = NearCopyText.read(textCut ? text.substring(0, MAX_TEXT_CHARS) : text);
        boolean overlapOn = settings.maxOverlapPercent() > 0;
        int shortest = overlapOn ? Math.min(settings.maxSharedWords(), MIN_OVERLAP_WORDS) : settings.maxSharedWords();
        if (!textCut && words.size() < shortest) {
            // Too short ever to be a finding: nothing to compare, nothing to record.
            return GuardrailVerdict.allow();
        }
        TurnSources turn = context.sources();
        List<String[]> sources = sourceWords(turn, settings);
        boolean sourcesCut = turn.cutKinds().stream().anyMatch(settings.kinds()::contains);
        if (sources.isEmpty() && !sourcesCut) {
            if ("closed".equalsIgnoreCase(context.parameter(PARAM_FAIL_MODE, "").trim())) {
                throw new GuardrailUndecidedException(REASON_NO_SOURCES, 0.0);
            }
            return GuardrailVerdict.noted(REASON_NO_SOURCES);
        }

        boolean[] quoted = settings.ignoreQuoted() ? NearCopyText.quoted(words, settings.maxQuotedWords()) : new boolean[words.size()];
        boolean[] allowed = allowed(words, settings.allow());
        Map<String, Integer> vocabulary = new HashMap<>();
        int[] ids = new int[words.size()];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = quoted[i] ? 0 : vocabulary.computeIfAbsent(words.words()[i], w -> vocabulary.size() + 1);
        }
        List<int[]> sourceIds = new ArrayList<>(sources.size());
        for (String[] source : sources) {
            int[] mapped = new int[source.length];
            for (int i = 0; i < source.length; i++) {
                mapped[i] = vocabulary.getOrDefault(source[i], 0);
            }
            sourceIds.add(mapped);
        }

        int longest = longestRun(ids, allowed, sourceIds, settings.maxSharedWords());
        int percent = overlapOn ? overlapPercent(ids, allowed, sourceIds) : 0;
        if (longest >= settings.maxSharedWords()) {
            return finding(REASON_RUN + longest, longest, percent);
        }
        if (overlapOn && percent > settings.maxOverlapPercent()) {
            return finding(REASON_OVERLAP + percent, longest, percent);
        }
        if (textCut) {
            throw new GuardrailUndecidedException(REASON_TEXT_TOO_LARGE, 0.0);
        }
        if (sourcesCut) {
            throw new GuardrailUndecidedException(REASON_SOURCES_TOO_LARGE, 0.0);
        }
        return GuardrailVerdict.allow();
    }

    /** Rated by the longest run, then by the overlap: lower is a better attempt. */
    private static GuardrailVerdict finding(String reason, int longest, int percent) {
        return GuardrailVerdict.rated(reason, HINT, longest * 101 + percent);
    }

    /** The words of the selected sources, computed once per turn's sources. */
    private static List<String[]> sourceWords(TurnSources turn, Settings settings) {
        return turn.derived(List.of(settings.kinds(), settings.excludedTools()), () -> turn.texts().stream()
                .filter(s -> settings.kinds().contains(s.kind()))
                .filter(s -> !SourceText.KIND_TOOLS.equals(s.kind()) || !settings.excludedTools().contains(s.name()))
                .map(s -> NearCopyText.read(s.text()).words())
                .filter(w -> w.length > 0)
                .toList());
    }

    /** The words of the text that are part of an allow-listed phrase. */
    private static boolean[] allowed(NearCopyText.Words words, List<String> phrases) {
        boolean[] result = new boolean[words.size()];
        Map<String, List<String[]>> byFirst = new HashMap<>();
        for (String phrase : phrases) {
            String[] parts = NearCopyText.read(phrase).words();
            if (parts.length > 0) {
                byFirst.computeIfAbsent(parts[0], k -> new ArrayList<>()).add(parts);
            }
        }
        for (int i = 0; i < result.length; i++) {
            for (String[] parts : byFirst.getOrDefault(words.words()[i], List.of())) {
                if (i + parts.length <= result.length
                        && Arrays.equals(words.words(), i, i + parts.length, parts, 0, parts.length)) {
                    Arrays.fill(result, i, i + parts.length, true);
                }
            }
        }
        return result;
    }

    /**
     * The longest stretch of the text made of word {@code k}-grams that occur in a
     * source, counted without allow-listed words; 0 when no {@code k}-gram does.
     * Linear in text plus sources (rolling hash). The length of a stretch longer
     * than {@code k} may join overlapping pieces from different places.
     */
    private static int longestRun(int[] ids, boolean[] allowed, List<int[]> sources, int k) {
        long[] grams = grams(ids, k);
        Map<Long, Boolean> found = new HashMap<>();
        for (long gram : grams) {
            if (gram != 0) {
                found.put(gram, Boolean.FALSE);
            }
        }
        if (found.isEmpty()) {
            return 0;
        }
        for (int[] source : sources) {
            for (long gram : grams(source, k)) {
                if (gram != 0) {
                    found.replace(gram, Boolean.TRUE);
                }
            }
        }
        int[] exempt = new int[ids.length + 1];
        for (int i = 0; i < ids.length; i++) {
            exempt[i + 1] = exempt[i] + (allowed[i] ? 1 : 0);
        }
        int longest = 0;
        int from = -1;
        for (int i = 0; i < grams.length; i++) {
            if (grams[i] != 0 && found.get(grams[i])) {
                if (from < 0) {
                    from = i;
                }
                int to = i + k;
                longest = Math.max(longest, to - from - (exempt[to] - exempt[from]));
            } else {
                from = -1;
            }
        }
        return longest;
    }

    /**
     * The largest share, over the sources, of the text's word 5-grams that occur in
     * one source, in percent (rounded down); 0 for a text too short to measure.
     */
    private static int overlapPercent(int[] ids, boolean[] allowed, List<int[]> sources) {
        int[] counted = ids.clone();
        int words = 0;
        for (int i = 0; i < counted.length; i++) {
            if (allowed[i]) {
                counted[i] = 0;
            }
            if (counted[i] != 0) {
                words++;
            }
        }
        if (words < MIN_OVERLAP_WORDS) {
            return 0;
        }
        Map<Long, Integer> occurrences = new HashMap<>();
        int total = 0;
        for (long gram : grams(counted, OVERLAP_GRAM)) {
            if (gram != 0) {
                occurrences.merge(gram, 1, Integer::sum);
                total++;
            }
        }
        if (total == 0) {
            return 0;
        }
        Map<Long, Integer> lastSource = new HashMap<>();
        int best = 0;
        for (int s = 0; s < sources.size(); s++) {
            int shared = 0;
            for (long gram : grams(sources.get(s), OVERLAP_GRAM)) {
                Integer times = gram != 0 ? occurrences.get(gram) : null;
                if (times != null && !Integer.valueOf(s).equals(lastSource.put(gram, s))) {
                    shared += times;
                }
            }
            best = Math.max(best, shared);
        }
        return (int) (100L * best / total);
    }

    /**
     * A hash per start position of {@code n} consecutive word ids; 0 where the
     * stretch holds a word that cannot match (id 0).
     */
    private static long[] grams(int[] ids, int n) {
        if (ids.length < n) {
            return new long[0];
        }
        long top = 1;
        for (int i = 1; i < n; i++) {
            top *= HASH_BASE;
        }
        long[] result = new long[ids.length - n + 1];
        long hash = 0;
        int usable = 0;
        for (int i = 0; i < ids.length; i++) {
            if (ids[i] == 0) {
                hash = 0;
                usable = 0;
                continue;
            }
            if (usable == n) {
                hash -= ids[i - n] * top;
                usable--;
            }
            hash = hash * HASH_BASE + ids[i];
            usable++;
            if (usable == n) {
                result[i - n + 1] = hash != 0 ? hash : 1;
            }
        }
        return result;
    }

    private static Settings settings(Map<String, String> p) {
        int shared = integer(p, PARAM_MAX_SHARED_WORDS, DEFAULT_MAX_SHARED_WORDS, MIN_SHARED_WORDS, MAX_SHARED_WORDS);
        int overlap = integer(p, PARAM_MAX_OVERLAP_PERCENT, 0, 1, 99);
        int quotedWords = integer(p, PARAM_MAX_QUOTED_WORDS, DEFAULT_MAX_QUOTED_WORDS, 1, MAX_SHARED_WORDS);
        String ignore = value(p, PARAM_IGNORE_QUOTED);
        if (ignore != null && !"true".equalsIgnoreCase(ignore) && !"false".equalsIgnoreCase(ignore)) {
            throw new IllegalArgumentException("parameter 'ignoreQuoted' must be true or false");
        }
        String allow = p.getOrDefault(PARAM_ALLOW, "");
        if (allow.length() > MAX_ALLOW_CHARS) {
            throw new IllegalArgumentException("parameter 'allow' is longer than " + MAX_ALLOW_CHARS + " characters");
        }
        String sources = value(p, PARAM_SOURCES);
        Set<String> kinds = sources == null ? KINDS : list(sources.toLowerCase(Locale.ROOT));
        if (kinds.isEmpty() || !KINDS.containsAll(kinds)) {
            throw new IllegalArgumentException("parameter 'sources' may name retrieved, tools and contributed");
        }
        String excluded = value(p, PARAM_EXCLUDE_TOOLS);
        return new Settings(shared, overlap, ignore == null || Boolean.parseBoolean(ignore), quotedWords,
                allow.lines().filter(l -> !l.isBlank()).toList(), kinds, excluded == null ? Set.of() : list(excluded));
    }

    private static Set<String> list(String value) {
        return Arrays.stream(value.split("[,\\n]")).map(String::strip).filter(s -> !s.isEmpty()).collect(Collectors.toUnmodifiableSet());
    }

    private static String value(Map<String, String> p, String name) {
        String value = p.get(name);
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static int integer(Map<String, String> p, String name, int fallback, int min, int max) {
        String value = value(p, name);
        if (value == null) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(value);
            if (parsed >= min && parsed <= max) {
                return parsed;
            }
        } catch (NumberFormatException e) {
            // reported below
        }
        throw new IllegalArgumentException("parameter '" + name + "' must be a whole number from " + min + " to " + max);
    }
}
