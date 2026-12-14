/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import ai.labs.eddi.engine.model.Context;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.introspect.BeanPropertyDefinition;
import org.jboss.logging.Logger;

import java.math.BigDecimal;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Removes a known plaintext from the plain values conversation memory is made
 * of — strings, numbers, lists, maps (keys and values) and {@link Context}
 * entries — without mutating them.
 * <p>
 * Shared by the places that must keep a secret out of the stored conversation,
 * among them {@code PropertySetterTask} (through {@code SecretPropertyVault})
 * after it vaults a {@code scope: "secret"} property, and {@code Conversation}
 * at the end of a turn that carried a context value the client marked secret.
 * Checkpoints ({@link MemorySnapshotService}) and the read-time masking of
 * stored secret turns ({@link ConversationMemoryUtilities}) apply the same
 * rules.
 * <p>
 * A string is scrubbed by replacing every occurrence of the plaintext. A number
 * is replaced by the placeholder only when its string form equals a plaintext:
 * a number cannot hold part of a secret without being the secret.
 */
public final class SecretValueScrubber {

    private static final Logger LOGGER = Logger.getLogger(SecretValueScrubber.class);

    /**
     * The shortest form of a message the client flagged {@code secretInput} that is
     * searched for in the rest of the turn — its other step data, its output, a
     * pending tool-call batch, its audit entries. Every nonempty form is still
     * replaced wholesale where it IS the input ({@code input:initial},
     * {@code input:normalized}, the displayed {@code input}).
     * <p>
     * Four, not the eight used for secret context values: the client explicitly
     * marked this text a secret, and a 4-digit PIN or a short password is exactly
     * what a password field carries. Not lower, because the search replaces every
     * occurrence in every value and map key of the turn — a one- to three-character
     * "secret" would shred the turn's reply and rename the fields of its stored API
     * responses and output items, while being trivially guessable anyway. The audit
     * ledger uses the same floor, so the stored turn and its ledger entries agree.
     */
    public static final int MIN_SEARCHED_SECRET_INPUT_LENGTH = 4;

    /**
     * Configured like the persistence mapper, so an object is scrubbed in exactly
     * the JSON form it would be stored and returned in.
     */
    private static final ObjectMapper TREE_MAPPER = SerializationCustomizer.configureObjectMapper(new ObjectMapper(), false);

    /**
     * Reads serialized JSON found inside a string. Decimals stay {@link BigDecimal}
     * so they keep their text when the JSON is written back (1.00 stays 1.00, not
     * 1.0, and 17+ significant digits survive), and so a secret number written with
     * a decimal point can still be matched by value.
     */
    private static final ObjectReader EMBEDDED_JSON_READER = TREE_MAPPER.readerFor(Object.class)
            .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    private SecretValueScrubber() {
    }

    /**
     * A copy of {@code value} with every occurrence of {@code plaintext} replaced
     * by {@code placeholder}, or {@code null} when it does not carry the plaintext
     * at all (so the caller can tell "nothing to do" from "replaced"). Values of
     * any other type are not inspected and yield {@code null}.
     */
    public static Object scrubValue(Object value, String plaintext, String placeholder) {
        return plaintext == null || plaintext.isEmpty() ? null : scrubSorted(value, List.of(plaintext), placeholder, false, Match.SUBSTRING);
    }

    /**
     * {@link #scrubValue} for several plaintexts at once, or {@code null} when none
     * of them occurs. Longer plaintexts are replaced first, whatever the order of
     * {@code plaintexts}, so a shorter one contained in a longer one cannot leave a
     * fragment behind.
     */
    public static Object scrubAll(Object value, Collection<String> plaintexts, String placeholder) {
        List<String> sorted = longestFirst(plaintexts);
        return sorted.isEmpty() ? null : scrubSorted(value, sorted, placeholder, false, Match.SUBSTRING);
    }

    /**
     * Like {@link #scrubAll}, but also reaches into objects the plain walk cannot
     * enter — output items, records, other POJOs — through their JSON form: such an
     * object that carries a plaintext is returned as the scrubbed JSON tree (maps,
     * lists, scalars), which stores and serializes exactly as the object did. An
     * object that cannot be converted, but whose {@code toString()} shows a
     * plaintext, is replaced by {@code placeholder} whole (logged at WARN).
     *
     * @return the scrubbed copy, or {@code null} when {@code value} carries none of
     *         the plaintexts
     */
    public static Object scrubDeep(Object value, Collection<String> plaintexts, String placeholder) {
        List<String> sorted = longestFirst(plaintexts);
        return value == null || sorted.isEmpty() ? null : scrubSorted(value, sorted, placeholder, true, Match.SUBSTRING);
    }

    /**
     * Like {@link #scrubDeep}, but a plaintext is replaced only where it stands as
     * a whole token - not directly preceded or followed by a letter or digit. For
     * values too short to replace verbatim: a three-digit PIN copied into a reply
     * is removed, while the same digits inside a longer number are left alone. Map
     * keys are never changed in this mode — only values — because a short secret is
     * often also a field name ({@code id}, {@code to}).
     *
     * @return the scrubbed copy, or {@code null} when {@code value} carries none of
     *         the plaintexts as a whole token
     */
    public static Object scrubDeepTokens(Object value, Collection<String> plaintexts, String placeholder) {
        List<String> sorted = longestFirst(plaintexts);
        return value == null || sorted.isEmpty() ? null : scrubSorted(value, sorted, placeholder, true, Match.WHOLE_TOKEN);
    }

    /**
     * Like {@link #scrubDeep}, but a {@code ${vault:…}} / {@code ${eddivault:…}}
     * reference is left exactly as it is, and map keys are never renamed. For data
     * that holds the reference a plaintext was just vaulted under next to copies of
     * that plaintext — the template data after a post-response instruction: the
     * slot name ends in the property name, so a plaintext that occurs inside the
     * name would otherwise break the reference, and the property's key with it.
     *
     * @return the scrubbed copy, or {@code null} when {@code value} carries none of
     *         the plaintexts outside a reference
     */
    public static Object scrubDeepKeepingReferences(Object value, Collection<String> plaintexts, String placeholder) {
        List<String> sorted = longestFirst(plaintexts);
        return value == null || sorted.isEmpty() ? null : scrubSorted(value, sorted, placeholder, true, Match.OUTSIDE_REFERENCES);
    }

    /**
     * Like {@link #scrubDeep}, but a string or number is replaced only where it IS
     * one of {@code exactValues} — never where it merely contains one. For short
     * secret context values: a four-digit PIN copied whole into a property, a datum
     * or an API response is the secret, while "order 14711" or "code 4711" is left
     * as it is. Map keys are never changed in this mode, only values.
     * <p>
     * A string holding serialized JSON (a paused tool call's raw arguments, a
     * transcript) is parsed and its values are matched the same way, so
     * {@code {"pin":"4711"}} does not keep the secret just because the whole string
     * is not equal to it. It is rewritten only when something was replaced; nested
     * serialized JSON is reached by the same walk.
     *
     * @return the scrubbed copy, or {@code null} when no value equals one of
     *         {@code exactValues}
     */
    public static Object scrubDeepExact(Object value, Collection<String> exactValues, String placeholder) {
        List<String> sorted = longestFirst(exactValues);
        return value == null || sorted.isEmpty() ? null : scrubSorted(value, sorted, placeholder, true, Match.EXACT);
    }

    /**
     * {@link #scrubDeep} for a value that has to stay of its own type — scrubbed
     * through its JSON form and read back as {@code type}. Values are scrubbed,
     * keys never: they are the type's field names.
     *
     * @return the scrubbed copy, or {@code null} when {@code value} carries none of
     *         the plaintexts
     * @throws IllegalArgumentException
     *             if the scrubbed form cannot be read back as {@code type}
     */
    public static <T> T scrubTyped(T value, Class<T> type, Collection<String> plaintexts, String placeholder) {
        // Values only: in a typed object's JSON form the keys are the type's own field
        // names, and a renamed key would be an unknown property that the read-back
        // drops, taking the field's value with it.
        return scrubTyped(value, type, plaintexts, placeholder, Match.SUBSTRING_VALUES);
    }

    /**
     * {@link #scrubDeepTokens} for a value that has to stay of its own type — the
     * whole-token counterpart of {@link #scrubTyped}. Map keys (the type's field
     * names in JSON form) are never changed.
     *
     * @return the scrubbed copy, or {@code null} when {@code value} carries none of
     *         the plaintexts as a whole token
     * @throws IllegalArgumentException
     *             if the scrubbed form cannot be read back as {@code type}
     */
    public static <T> T scrubTypedTokens(T value, Class<T> type, Collection<String> plaintexts, String placeholder) {
        return scrubTyped(value, type, plaintexts, placeholder, Match.WHOLE_TOKEN);
    }

    /**
     * {@link #scrubDeepExact} for a value that has to stay of its own type.
     *
     * @return the scrubbed copy, or {@code null} when no value equals one of
     *         {@code exactValues}
     * @throws IllegalArgumentException
     *             if the scrubbed form cannot be read back as {@code type}
     */
    public static <T> T scrubTypedExact(T value, Class<T> type, Collection<String> exactValues, String placeholder) {
        return scrubTyped(value, type, exactValues, placeholder, Match.EXACT);
    }

    private static <T> T scrubTyped(T value, Class<T> type, Collection<String> plaintexts, String placeholder, Match match) {
        List<String> sorted = longestFirst(plaintexts);
        if (value == null || sorted.isEmpty()) {
            return null;
        }
        Object tree = TREE_MAPPER.convertValue(value, Object.class);
        Object cleaned = scrubSorted(tree, sorted, placeholder, true, match);
        if (match == Match.SUBSTRING_VALUES) {
            // The type's own field names stay; the keys of a map held as data (a property
            // map, an API response) are data and are scrubbed like any other value.
            Object renamed = renameDataKeys(cleaned != null ? cleaned : tree, TREE_MAPPER.constructType(type), sorted, placeholder);
            if (renamed != null) {
                cleaned = renamed;
            }
        }
        return cleaned == null ? null : TREE_MAPPER.convertValue(cleaned, type);
    }

    /**
     * Replaces the plaintexts in the keys of every map that is data rather than a
     * field set of the typed value: the keys of a {@link Map}-typed or untyped
     * ({@code Object}) value. A bean's own property names are never touched.
     *
     * @return the copy, or {@code null} when no key changed
     */
    private static Object renameDataKeys(Object node, JavaType type, List<String> plaintexts, String placeholder) {
        if (node instanceof List<?> list) {
            JavaType content = type != null && type.getContentType() != null ? type.getContentType() : null;
            List<Object> copy = new ArrayList<>(list);
            boolean changed = false;
            for (int i = 0; i < copy.size(); i++) {
                Object renamed = renameDataKeys(copy.get(i), content, plaintexts, placeholder);
                if (renamed != null) {
                    copy.set(i, renamed);
                    changed = true;
                }
            }
            return changed ? copy : null;
        }
        if (!(node instanceof Map<?, ?> map)) {
            return null;
        }
        boolean data = type == null || type.isJavaLangObject() || type.isMapLikeType();
        Map<String, BeanPropertyDefinition> fields = new LinkedHashMap<>();
        if (!data && !type.isContainerType() && !type.isEnumType() && !type.isPrimitive()) {
            for (BeanPropertyDefinition property : TREE_MAPPER.getSerializationConfig().introspect(type).findProperties()) {
                fields.put(property.getName(), property);
            }
        }
        JavaType valueType = type != null && type.isMapLikeType() ? type.getContentType() : null;
        Map<String, Object> copy = new LinkedHashMap<>();
        boolean changed = false;
        for (var entry : map.entrySet()) {
            String key = String.valueOf(entry.getKey());
            String newKey = data ? replaceAll(key, plaintexts, placeholder, false) : key;
            BeanPropertyDefinition field = fields.get(key);
            JavaType childType = data ? valueType : field != null ? field.getPrimaryType() : null;
            Object renamed = renameDataKeys(entry.getValue(), childType, plaintexts, placeholder);
            copy.put(newKey, renamed != null ? renamed : entry.getValue());
            changed |= renamed != null || !newKey.equals(key);
        }
        return changed ? copy : null;
    }

    /**
     * The usable plaintexts, longest first. Null and empty ones are dropped:
     * replacing "" would insert the placeholder between every character.
     */
    private static List<String> longestFirst(Collection<String> plaintexts) {
        return plaintexts.stream()
                .filter(plaintext -> plaintext != null && !plaintext.isEmpty())
                .sorted(Comparator.comparingInt(String::length).reversed())
                .toList();
    }

    /**
     * The walk shared by every entry point.
     *
     * @param plaintexts
     *            longest first
     * @param deep
     *            whether objects outside strings, numbers, lists, maps and contexts
     *            are scrubbed through their JSON form
     */
    private static Object scrubSorted(Object value, List<String> plaintexts, String placeholder, boolean deep, Match match) {
        if (value instanceof String text) {
            if (match == Match.EXACT && plaintexts.contains(text)) {
                return placeholder;
            }
            // Serialized JSON (a paused tool call's arguments, a transcript) is decoded
            // and its values matched in every mode: a secret holding a character JSON
            // escapes — a quote, a backslash, a newline — does not occur verbatim in the
            // encoded string, so matching only the raw text left it in place.
            String embedded = scrubEmbeddedJson(text, plaintexts, placeholder, match);
            if (embedded != null || match == Match.EXACT) {
                return embedded;
            }
            String cleaned = match == Match.OUTSIDE_REFERENCES
                    ? replaceOutsideReferences(text, plaintexts, placeholder)
                    : replaceAll(text, plaintexts, placeholder, match == Match.WHOLE_TOKEN);
            return cleaned.equals(text) ? null : cleaned;
        }
        if (value instanceof Number number) {
            return plaintexts.contains(String.valueOf(number)) || equalsDecimal(number, plaintexts) ? placeholder : null;
        }
        if (value instanceof Context context) {
            Object cleaned = scrubSorted(context.getValue(), plaintexts, placeholder, deep, match);
            if (cleaned == null) {
                return null;
            }
            var copy = new Context(context.getType(), cleaned);
            copy.setSecret(context.getSecret());
            return copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list);
            boolean changed = false;
            for (int i = 0; i < copy.size(); i++) {
                Object cleaned = scrubSorted(copy.get(i), plaintexts, placeholder, deep, match);
                if (cleaned != null) {
                    copy.set(i, cleaned);
                    changed = true;
                }
            }
            return changed ? copy : null;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            boolean changed = false;
            for (var entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                // Only substring mode renames a key. A short secret ("id", "to") is also a
                // common field name, and renaming it would corrupt every stored API response
                // and output item of the turn; a property name must keep addressing its value.
                String cleanedKey = match != Match.SUBSTRING ? key : replaceAll(key, plaintexts, placeholder, false);
                Object cleaned = scrubSorted(entry.getValue(), plaintexts, placeholder, deep, match);
                copy.put(cleanedKey, cleaned != null ? cleaned : entry.getValue());
                changed |= cleaned != null || !cleanedKey.equals(key);
            }
            return changed ? copy : null;
        }
        if (!deep || value == null || value instanceof Boolean || value instanceof Character || value instanceof Enum<?>
                || value instanceof Date || value instanceof TemporalAccessor) {
            return null;
        }
        Object tree;
        try {
            tree = TREE_MAPPER.convertValue(value, Object.class);
        } catch (IllegalArgumentException e) {
            String rendered = String.valueOf(value);
            if (match == Match.EXACT ? plaintexts.contains(rendered) : plaintexts.stream().anyMatch(rendered::contains)) {
                LOGGER.warnf("A %s carrying a secret could not be converted for scrubbing; replaced it whole", value.getClass().getSimpleName());
                return placeholder;
            }
            return null;
        }
        return tree == null ? null : scrubSorted(tree, plaintexts, placeholder, true, match);
    }

    /**
     * Whether a decimal read from embedded JSON equals one of the plaintexts by
     * value, so {@code 12345678.00} is found whether the JSON wrote it as
     * {@code 12345678.0} or {@code 1.2345678E7}. Only decimals: an integer keeps
     * the exact text comparison.
     */
    private static boolean equalsDecimal(Number number, List<String> plaintexts) {
        if (!(number instanceof BigDecimal decimal)) {
            return false;
        }
        for (String plaintext : plaintexts) {
            if (plaintext.isEmpty() || !(Character.isDigit(plaintext.charAt(0)) || plaintext.charAt(0) == '-' || plaintext.charAt(0) == '.')) {
                continue;
            }
            try {
                if (decimal.compareTo(new BigDecimal(plaintext.strip())) == 0) {
                    return true;
                }
            } catch (NumberFormatException e) {
                // not a number: only the exact-text comparison applies
            }
        }
        return false;
    }

    /**
     * A string that holds serialized JSON, rewritten with its decoded values (and,
     * in substring mode, keys) scrubbed in the given {@code match} mode, or
     * {@code null} when it is not JSON or carries none of the plaintexts — see
     * {@link #scrubDeepExact}.
     */
    private static String scrubEmbeddedJson(String text, List<String> plaintexts, String placeholder, Match match) {
        String trimmed = text.strip();
        if (trimmed.length() < 2 || !(trimmed.startsWith("{") && trimmed.endsWith("}") || trimmed.startsWith("[") && trimmed.endsWith("]"))) {
            return null;
        }
        Object tree;
        try {
            tree = EMBEDDED_JSON_READER.readValue(trimmed);
        } catch (JsonProcessingException e) {
            return null;
        }
        // Inside a string the JSON is data, not the type's field set: its keys are
        // scrubbed along with its values when the typed walk would otherwise keep keys.
        Match inner = match == Match.SUBSTRING_VALUES ? Match.SUBSTRING : match;
        Object cleaned = scrubSorted(tree, plaintexts, placeholder, false, inner);
        if (cleaned == null) {
            return null;
        }
        try {
            return TREE_MAPPER.writeValueAsString(cleaned);
        } catch (JsonProcessingException e) {
            LOGGER.warn("Serialized JSON carrying a secret could not be rewritten after scrubbing; replaced it whole");
            return placeholder;
        }
    }

    /** How a plaintext is matched against a string. */
    private enum Match {
        /** Every occurrence, in values and map keys. */
        SUBSTRING,
        /**
         * Every occurrence, in values only — for typed objects, whose keys are field
         * names.
         */
        SUBSTRING_VALUES,
        /** Where it stands as a whole token, in values only. */
        WHOLE_TOKEN,
        /** Where a value is exactly the plaintext, in values only. */
        EXACT,
        /** Every occurrence outside a vault reference, in values only. */
        OUTSIDE_REFERENCES
    }

    /**
     * The openings of a vault reference, in either spelling — left intact by that
     * mode.
     */
    private static final List<String> VAULT_REFERENCE_OPENINGS = List.of("${vault:", "${eddivault:");

    /**
     * Replaces the plaintexts everywhere except inside {@code ${vault:…}} and
     * {@code ${eddivault:…}} spans, each running to its first closing brace. A
     * linear scan rather than a regex: {@code find()} over an unterminated opening
     * would rescan the rest of the text from every one of them.
     */
    private static String replaceOutsideReferences(String text, List<String> plaintexts, String placeholder) {
        var cleaned = new StringBuilder(text.length());
        int from = 0;
        int start;
        while ((start = nextReferenceOpening(text, from)) >= 0) {
            int end = text.indexOf('}', start);
            if (end < 0) {
                // No closing brace anywhere after this opening, so no later one closes either.
                break;
            }
            cleaned.append(replaceAll(text.substring(from, start), plaintexts, placeholder, false)).append(text, start, end + 1);
            from = end + 1;
        }
        return cleaned.append(replaceAll(text.substring(from), plaintexts, placeholder, false)).toString();
    }

    private static int nextReferenceOpening(String text, int from) {
        for (int at = text.indexOf("${", from); at >= 0; at = text.indexOf("${", at + 2)) {
            for (String opening : VAULT_REFERENCE_OPENINGS) {
                if (text.startsWith(opening, at)) {
                    return at;
                }
            }
        }
        return -1;
    }

    private static String replaceAll(String text, List<String> plaintexts, String placeholder, boolean wholeToken) {
        String cleaned = text;
        for (String plaintext : plaintexts) {
            if (wholeToken) {
                cleaned = Pattern.compile(TOKEN_START + Pattern.quote(plaintext) + TOKEN_END)
                        .matcher(cleaned).replaceAll(Matcher.quoteReplacement(placeholder));
            } else {
                cleaned = cleaned.replace(plaintext, placeholder);
            }
        }
        return cleaned;
    }

    /** No letter or digit directly before the match. */
    private static final String TOKEN_START = "(?<![\\p{L}\\p{N}])";
    /** No letter or digit directly after the match. */
    private static final String TOKEN_END = "(?![\\p{L}\\p{N}])";

    /**
     * Adds every string, number and boolean found in {@code value} (walking lists
     * and map values) to {@code target} in its string form — the forms in which a
     * context value can be copied into other memory data by a template.
     * <p>
     * Map keys are not collected: in a secret object they are field names
     * ({@code accessToken}, {@code refreshToken}), and searching for those would
     * rename the same fields in every saved API response and reply of the turn. A
     * key that contains a collected value is still scrubbed by the walkers above.
     */
    public static void collectPlaintexts(Object value, Set<String> target) {
        if (value instanceof String text) {
            target.add(text);
        } else if (value instanceof Number || value instanceof Boolean) {
            target.add(String.valueOf(value));
        } else if (value instanceof List<?> list) {
            list.forEach(item -> collectPlaintexts(item, target));
        } else if (value instanceof Map<?, ?> map) {
            map.values().forEach(item -> collectPlaintexts(item, target));
        }
    }
}
