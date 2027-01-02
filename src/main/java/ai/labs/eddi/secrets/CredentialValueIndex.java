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
import com.github.benmanes.caffeine.cache.Scheduler;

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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A bounded set of credential values that a text can be scrubbed of in one pass
 * over the text, however many values there are.
 * <p>
 * {@link ResolvedCredentials} scrubs every log record, so the cost per record
 * must not grow with the number of secrets a deployment holds. Each text to
 * look for is therefore indexed once, when its value is added, under the hash
 * of {@value #WINDOW} of its characters. Scrubbing rolls that hash over the
 * text and compares only where it occurs; no regular expression is built and no
 * value is searched for on its own. Of a few positions the one fewest other
 * texts use is taken, so values that share a beginning ({@code https://}) or an
 * ending do not pile up, and {@link #MAX_BUCKET} bounds what one position of
 * the text can cost in any case.
 * <p>
 * Indexed with each value: the {@link SecretEncodings encoded forms} the
 * response redaction knows, the value without surrounding whitespace, the token
 * after an authentication scheme ({@code Bearer …}), and the form
 * {@link LogSanitizer#sanitize} gives each, since many call sites sanitize an
 * exception message before they log it.
 * <p>
 * Bounded by the memory all of that takes, not by the number of values: encoded
 * forms can be fifty times the size of a value somebody chose for that.
 * <p>
 * All occurrences are found before anything is replaced, so a value contained
 * in another, or overlapping it, leaves no fragment. Nothing here logs: it runs
 * inside the logging pipeline.
 */
final class CredentialValueIndex {

    /** Characters hashed, and so the shortest value that can be indexed. */
    static final int WINDOW = ResolvedCredentials.MIN_LENGTH;

    /**
     * A value that takes more than this with its encoded forms is indexed without
     * them.
     */
    static final int MAX_VALUE_BYTES = 64 * 1024;

    /**
     * Nor is a longer value encoded: no credential in use is, and encoding one a
     * user chose for it takes tens of milliseconds.
     */
    static final int MAX_ENCODED_CHARS = 4 * 1024;

    /** A longer value is not indexed at all. */
    static final int MAX_VALUE_CHARS = 32 * 1024;

    /** Most texts indexed under one hash; one more than that is left out. */
    static final int MAX_BUCKET = 64;

    /** Estimated memory of an entry, and of each of its texts, beside the text. */
    private static final int ENTRY_OVERHEAD = 512;
    private static final int FORM_OVERHEAD = 128;

    /** 31 to the power of {@link #WINDOW}: the weight of the character leaving. */
    private static final int LEAVING_WEIGHT = leavingWeight();

    /** An authentication scheme and its token, as in a header value. */
    private static final Pattern SCHEME_AND_TOKEN = Pattern.compile("(?i)(?:bearer|basic|token|apikey|bot)\\s+(\\S+)");

    /**
     * A text to look for, and where in it the indexed window starts. Compared by
     * identity when dropped, so two values sharing a text each keep their own.
     */
    private static final class Form {
        private final String text;
        private final int offset;
        private final int hash;

        private Form(String text, int offset) {
            this.text = text;
            this.offset = offset;
            this.hash = text.substring(offset, offset + WINDOW).hashCode();
        }
    }

    /**
     * A value's texts, and on whose account it is kept (see {@link #forget}).
     */
    private record Entry(List<Form> forms, int bytes, Set<String> owners) {
    }

    private final Map<Integer, Form[]> byWindow = new ConcurrentHashMap<>();

    /** Null for a fixed set ({@link #of}). */
    private final Cache<String, Entry> byValue;

    private final boolean skipNames;

    private int fixedBytes;

    /**
     * @param maxBytes
     *            memory the values and their forms may take, estimated
     * @param idle
     *            how long after it was last added a value is kept; null for no
     *            limit
     * @param skipNames
     *            whether a text that only {@linkplain #readsLikeAName reads like a
     *            name} is left out
     */
    CredentialValueIndex(long maxBytes, Duration idle, boolean skipNames) {
        Caffeine<String, Entry> builder = Caffeine.newBuilder().maximumWeight(maxBytes).weigher((String value, Entry entry) -> entry.bytes())
                .executor(Runnable::run).removalListener((String value, Entry entry, RemovalCause cause) -> drop(entry));
        // The scheduler, because nothing else would expire an entry on a quiet node:
        // the scan reads byWindow and never touches the cache.
        this.byValue = (idle == null ? builder : builder.expireAfterAccess(idle).scheduler(Scheduler.systemScheduler())).build();
        this.skipNames = skipNames;
    }

    private CredentialValueIndex() {
        this.byValue = null;
        this.skipNames = false;
    }

    /** An index of exactly {@code values}; those too short are left out. */
    static CredentialValueIndex of(Collection<String> values) {
        var index = new CredentialValueIndex();
        for (String value : values) {
            if (isIndexable(value)) {
                index.fixedBytes += index.index(value).bytes();
            }
        }
        return index;
    }

    /**
     * Adds {@code value}, or renews it; one too short or too long is ignored.
     *
     * @param owner
     *            what {@link #forget} removes it by; null for never
     */
    void add(String value, String owner) {
        if (!isIndexable(value) || skipNames && readsLikeAName(value.strip())) {
            return;
        }
        Entry entry = byValue.get(value, this::index);
        if (owner != null && entry != null) {
            entry.owners().add(owner);
        }
    }

    /** Whether {@code value} itself is kept. */
    boolean contains(String value) {
        return byValue.getIfPresent(value) != null;
    }

    /** Removes the values kept on {@code owner}'s account and nobody else's. */
    void forget(String owner) {
        byValue.asMap().forEach((value, entry) -> {
            if (entry.owners().remove(owner) && entry.owners().isEmpty()) {
                byValue.invalidate(value);
            }
        });
    }

    /** The estimated memory of an index made by {@link #of}. */
    int fixedBytes() {
        return fixedBytes;
    }

    private static boolean isIndexable(String value) {
        return value != null && value.length() >= WINDOW && value.length() <= MAX_VALUE_CHARS;
    }

    /**
     * Whether {@code value} could be a user name, a host or a number rather than a
     * credential: only letters, {@code _}, {@code -} and {@code .}, or only digits,
     * and shorter than {@link ResolvedCredentials#MIN_NAME_LIKE_LENGTH}.
     */
    static boolean readsLikeAName(String value) {
        return value.length() < ResolvedCredentials.MIN_NAME_LIKE_LENGTH
                && (value.chars().allMatch(c -> Character.isLetter(c) || c == '_' || c == '-' || c == '.')
                        || value.chars().allMatch(Character::isDigit));
    }

    private Entry index(String value) {
        Set<String> spellings = new LinkedHashSet<>(List.of(value, value.strip()));
        Matcher header = SCHEME_AND_TOKEN.matcher(value.strip());
        if (header.matches()) {
            spellings.add(header.group(1));
        }
        Set<String> texts = textsOf(value.length() > MAX_ENCODED_CHARS ? spellings : SecretEncodings.withEncodedForms(spellings, WINDOW));
        if (bytesOf(texts) > MAX_VALUE_BYTES) {
            texts = textsOf(spellings);
        }
        List<Form> forms = new ArrayList<>();
        for (String text : texts) {
            Form form = place(text);
            byWindow.merge(form.hash, new Form[]{form}, CredentialValueIndex::joined);
            forms.add(form);
        }
        return new Entry(forms, bytesOf(texts), ConcurrentHashMap.newKeySet());
    }

    private Set<String> textsOf(Set<String> forms) {
        Set<String> texts = new LinkedHashSet<>();
        for (String form : forms) {
            for (String text : List.of(form, LogSanitizer.sanitize(form))) {
                if (text.length() >= WINDOW && !(skipNames && readsLikeAName(text))) {
                    texts.add(text);
                }
            }
        }
        return texts;
    }

    private static int bytesOf(Set<String> texts) {
        return ENTRY_OVERHEAD + texts.stream().mapToInt(text -> FORM_OVERHEAD + 2 * text.length()).sum();
    }

    /** {@code text} at the window fewest indexed texts use so far. */
    private Form place(String text) {
        int last = text.length() - WINDOW;
        Form best = null;
        int fewest = Integer.MAX_VALUE;
        for (int offset : new int[]{last, 0, last / 2, last / 4, last * 3 / 4}) {
            Form candidate = new Form(text, offset);
            Form[] bucket = byWindow.get(candidate.hash);
            int size = bucket == null ? 0 : bucket.length;
            if (size < fewest) {
                best = candidate;
                fewest = size;
            }
        }
        return best;
    }

    private static Form[] joined(Form[] bucket, Form[] added) {
        if (bucket.length >= MAX_BUCKET) {
            return bucket;
        }
        Form[] all = Arrays.copyOf(bucket, bucket.length + 1);
        all[bucket.length] = added[0];
        return all;
    }

    private void drop(Entry entry) {
        if (entry == null) {
            return;
        }
        for (Form form : entry.forms()) {
            byWindow.computeIfPresent(form.hash, (hash, bucket) -> {
                Form[] kept = Arrays.stream(bucket).filter(other -> other != form).toArray(Form[]::new);
                return kept.length == 0 ? null : kept;
            });
        }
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
        if (byWindow.isEmpty()) {
            return;
        }
        int hash = 0;
        for (int i = 0; i < text.length(); i++) {
            // String.hashCode of the last WINDOW characters
            hash = hash * 31 + text.charAt(i);
            if (i >= WINDOW) {
                hash -= text.charAt(i - WINDOW) * LEAVING_WEIGHT;
            }
            if (i < WINDOW - 1) {
                continue;
            }
            Form[] bucket = byWindow.get(hash);
            if (bucket == null) {
                continue;
            }
            for (Form form : bucket) {
                int start = i + 1 - WINDOW - form.offset;
                if (start >= 0 && text.startsWith(form.text, start)) {
                    found.add(new int[]{start, start + form.text.length()});
                }
            }
        }
    }

    /** The most comparisons one position of a text can cost; for tests. */
    int largestBucket() {
        return byWindow.values().stream().mapToInt(bucket -> bucket.length).max().orElse(0);
    }

    /** Estimated memory in use; for tests. */
    long bytes() {
        return byValue.asMap().values().stream().mapToLong(Entry::bytes).sum();
    }

    private static int leavingWeight() {
        int weight = 1;
        for (int i = 0; i < WINDOW; i++) {
            weight *= 31;
        }
        return weight;
    }
}
