/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets;

import ai.labs.eddi.engine.memory.SecretEncodings;
import ai.labs.eddi.secrets.sanitize.UriRedactor;
import ai.labs.eddi.utils.LogSanitizer;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalCause;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A bounded set of credential values that a text can be scrubbed of in one pass
 * over the text, however many values there are.
 * <p>
 * {@link ResolvedCredentials} scrubs every log record, so the cost per record
 * must not grow with the number of secrets a deployment holds. Each value is
 * therefore indexed once, when it is added, under the hash of its last
 * {@value #WINDOW} characters. Scrubbing rolls that hash over the text and
 * compares a value only where its ending occurs; no regular expression is built
 * and no value is searched for on its own. Endings rather than beginnings,
 * because credentials share beginnings ({@code https://}, {@code sk-proj-}).
 * <p>
 * Indexed with each value: the {@link SecretEncodings encoded forms} the
 * response redaction knows, the value without surrounding whitespace, and the
 * form {@link LogSanitizer#sanitize} gives it, since many call sites sanitize
 * an exception message before they log it.
 * <p>
 * All occurrences are found before anything is replaced, so a value contained
 * in another, or overlapping it, leaves no fragment. Nothing here logs: it runs
 * inside the logging pipeline.
 */
final class CredentialValueIndex {

    /** Characters hashed, and so the shortest value that can be indexed. */
    static final int WINDOW = ResolvedCredentials.MIN_LENGTH;

    /** 31 to the power of {@link #WINDOW}: the weight of the character leaving. */
    private static final int LEAVING_WEIGHT = leavingWeight();

    /**
     * Searched texts by the hash of their last {@link #WINDOW} characters, longest
     * first. A text two values share is listed twice, so dropping one value keeps
     * the other's.
     */
    private final Map<Integer, String[]> byEnding = new ConcurrentHashMap<>();

    /** Each value's searched texts; null for a fixed set ({@link #of}). */
    private final Cache<String, Set<String>> byValue;

    /**
     * @param maxValues
     *            values kept
     * @param idle
     *            how long after it was last added a value is kept; null for no
     *            limit
     */
    CredentialValueIndex(int maxValues, Duration idle) {
        Caffeine<String, Set<String>> builder = Caffeine.newBuilder().maximumSize(maxValues).executor(Runnable::run)
                .evictionListener((String value, Set<String> forms, RemovalCause cause) -> drop(forms));
        this.byValue = (idle == null ? builder : builder.expireAfterAccess(idle)).build();
    }

    private CredentialValueIndex() {
        this.byValue = null;
    }

    /** An index of exactly {@code values}; those too short are left out. */
    static CredentialValueIndex of(Collection<String> values) {
        var index = new CredentialValueIndex();
        for (String value : values) {
            if (value != null && value.length() >= WINDOW) {
                index.index(value);
            }
        }
        return index;
    }

    /** Adds {@code value}, or renews it; one too short is ignored. */
    void add(String value) {
        if (value != null && value.length() >= WINDOW) {
            byValue.get(value, this::index);
        }
    }

    private Set<String> index(String value) {
        Set<String> spellings = new LinkedHashSet<>(List.of(value, value.strip()));
        Set<String> forms = new LinkedHashSet<>();
        for (String form : SecretEncodings.withEncodedForms(spellings, WINDOW)) {
            addForm(forms, form);
            addForm(forms, LogSanitizer.sanitize(form));
        }
        for (String form : forms) {
            byEnding.merge(endingHash(form), new String[]{form}, CredentialValueIndex::longestFirst);
        }
        return forms;
    }

    private static void addForm(Set<String> forms, String form) {
        if (form.length() >= WINDOW) {
            forms.add(form);
        }
    }

    private void drop(Set<String> forms) {
        if (forms == null) {
            return;
        }
        for (String form : forms) {
            byEnding.computeIfPresent(endingHash(form), (hash, bucket) -> {
                List<String> kept = new ArrayList<>(Arrays.asList(bucket));
                kept.remove(form);
                return kept.isEmpty() ? null : kept.toArray(String[]::new);
            });
        }
    }

    private static String[] longestFirst(String[] bucket, String[] added) {
        String[] all = Arrays.copyOf(bucket, bucket.length + added.length);
        System.arraycopy(added, 0, all, bucket.length, added.length);
        Arrays.sort(all, Comparator.comparingInt(String::length).reversed());
        return all;
    }

    /**
     * {@code text} with every value of {@code indexes} replaced; the same instance
     * when it carries none.
     */
    static String scrub(String text, CredentialValueIndex... indexes) {
        if (text == null || text.length() < WINDOW) {
            return text;
        }
        List<int[]> found = new ArrayList<>();
        for (CredentialValueIndex index : indexes) {
            index.find(text, found);
        }
        if (found.isEmpty()) {
            return text;
        }
        found.sort(Comparator.comparingInt(span -> span[0]));
        StringBuilder scrubbed = new StringBuilder(text.length());
        int copied = 0;
        int start = found.get(0)[0];
        int end = found.get(0)[1];
        for (int[] span : found) {
            if (span[0] >= end) {
                scrubbed.append(text, copied, start).append(UriRedactor.REDACTED);
                copied = end;
                start = span[0];
                end = span[1];
            } else {
                end = Math.max(end, span[1]);
            }
        }
        return scrubbed.append(text, copied, start).append(UriRedactor.REDACTED).append(text, end, text.length()).toString();
    }

    private void find(String text, List<int[]> found) {
        if (byEnding.isEmpty()) {
            return;
        }
        int hash = 0;
        for (int i = 0; i < text.length(); i++) {
            hash = hash * 31 + text.charAt(i);
            if (i >= WINDOW) {
                hash -= text.charAt(i - WINDOW) * LEAVING_WEIGHT;
            }
            if (i < WINDOW - 1) {
                continue;
            }
            String[] bucket = byEnding.get(hash);
            if (bucket == null) {
                continue;
            }
            for (String form : bucket) {
                int start = i + 1 - form.length();
                if (start >= 0 && text.startsWith(form, start)) {
                    // Longest first: any other match ending here lies within this one.
                    found.add(new int[]{start, i + 1});
                    break;
                }
            }
        }
    }

    /** The most comparisons one position of a text can cost; for tests. */
    int largestBucket() {
        return byEnding.values().stream().mapToInt(bucket -> bucket.length).max().orElse(0);
    }

    /** The same function {@link #find} rolls: {@link String#hashCode}. */
    private static int endingHash(String form) {
        return form.substring(form.length() - WINDOW).hashCode();
    }

    private static int leavingWeight() {
        int weight = 1;
        for (int i = 0; i < WINDOW; i++) {
            weight *= 31;
        }
        return weight;
    }
}
