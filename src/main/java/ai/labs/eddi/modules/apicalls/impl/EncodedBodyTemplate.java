/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;

/**
 * The template of a form, XML or multipart tool body, read once: which
 * arguments it prints in the header lines of a multipart part, and the template
 * with every {@code {json:serialize(path)}} of an argument pointed at the
 * argument's own value.
 * <p>
 * Names are resolved as Qute does: a {@code let}, a loop variable or a
 * {@code with} hides an argument of the same name, {@code data:} reads past all
 * of them. Where a read cannot be followed (a method, a function, a view of a
 * map), it counts as a read of the whole argument.
 */
final class EncodedBodyTemplate {

    /** A path segment that stands for every entry of what is before it. */
    private static final String EVERY = "\0";
    /** Reads of a map that give its entries rather than one of its values. */
    private static final Set<String> MAP_VIEWS = Set.of("this", "keys", "keySet", "values", "entrySet", "get", "getOrDefault");
    private static final Set<String> CONDITIONS = Set.of("if", "when", "switch");

    /** Where an expression reads: an argument and the path below it. */
    private record Read(String argument, List<String> path) {
        Read below(String segment) {
            List<String> longer = new ArrayList<>(path);
            longer.add(MAP_VIEWS.contains(segment) ? EVERY : segment);
            return new Read(argument, longer);
        }

        Read whole() {
            return new Read(argument, List.of());
        }
    }

    /** An open section: what its names stand for, and the header state in it. */
    private static final class Scope {
        final String section;
        final Map<String, Set<Read>> locals = new HashMap<>();
        /** What a {@code with} makes the current object, else null. */
        Set<Read> with;
        final boolean startsInHeader;
        /** Whether an alternative closed so far ended in a header. */
        boolean endedInHeader;
        boolean hasDefault;

        Scope(String section, boolean startsInHeader) {
            this.section = section;
            this.startsInHeader = startsInHeader;
        }

        boolean loop() {
            return "for".equals(section) || "each".equals(section);
        }

        boolean branching() {
            return loop() || CONDITIONS.contains(section);
        }
    }

    private final Set<String> names;
    private final StringBuilder rewritten;
    private final Map<String, Set<List<String>>> headerReads = new LinkedHashMap<>();
    /**
     * Header reads that count for a whole argument because they cannot be followed.
     */
    private final Set<String> unfollowed = new LinkedHashSet<>();
    /** Arguments serialised as a whole, by name; value: also in a header line. */
    private final Map<String, Boolean> serialized = new LinkedHashMap<>();
    private final Deque<Scope> scopes = new ArrayDeque<>();

    // The state of the line being read.
    private boolean header;
    private int dashes;
    private boolean blank = true;
    private boolean afterCarriageReturn;

    EncodedBodyTemplate(String body, Set<String> names) {
        this.names = names;
        this.rewritten = new StringBuilder(body.length() + 32);
        read(body);
    }

    /**
     * The template to render. {@code {json:serialize(name)}} of an argument reads
     * {@link #serializedKey}; one that may read a value taken from an argument asks
     * {@link SerializedValues} for it.
     */
    String template() {
        return rewritten.toString();
    }

    /**
     * The constructs in a part's header lines that read more of an argument than
     * can be told from the template, so the header rule holds for all of it.
     */
    Set<String> unfollowedHeaderReads() {
        return unfollowed;
    }

    /** The arguments {@link #template} reads as {@link #serializedKey}. */
    Map<String, Boolean> serializedArguments() {
        return serialized;
    }

    static String serializedKey(String name) {
        return ToolArgumentBodyEscaper.VALUE_PREFIX + name;
    }

    /**
     * Whether a header line of a part prints the text at {@code path} of an
     * argument.
     *
     * @param path
     *            keys from the argument down; null for a position in a list
     * @param value
     *            what is there, or null for a map key
     */
    boolean printedInHeader(String argument, List<String> path, Object value) {
        for (List<String> read : headerReads.getOrDefault(argument, Set.of())) {
            if (prints(read, path, value)) {
                return true;
            }
        }
        return false;
    }

    private static boolean prints(List<String> read, List<String> path, Object value) {
        int common = Math.min(read.size(), path.size());
        for (int i = 0; i < common; i++) {
            if (path.get(i) == null) {
                continue; // any read below a list may reach any of its items
            }
            if (EVERY.equals(read.get(i))) {
                return true; // the entries of a map: keys, values, both
            }
            if (!path.get(i).equals(read.get(i))) {
                return false;
            }
        }
        if (read.size() <= path.size()) {
            return true;
        }
        // The read goes on below this text: into a container, or a property of a text.
        String next = read.get(common);
        if (value instanceof Map<?, ?> map) {
            return !EVERY.equals(next) && !map.containsKey(next);
        }
        if (value instanceof Iterable<?>) {
            return !EVERY.equals(next) && !next.chars().allMatch(Character::isDigit);
        }
        return value != null;
    }

    private void read(String body) {
        int n = body.length();
        int i = 0;
        while (i < n) {
            char c = body.charAt(i);
            char next = i + 1 < n ? body.charAt(i + 1) : 0;
            if (c == '\\' && next == '{') {
                rewritten.append("\\{");
                literal('{');
                i += 2;
                continue;
            }
            if (c != '{' || next == 0) {
                rewritten.append(c);
                literal(c);
                i++;
                continue;
            }
            if (next == '!' || next == '|') {
                int close = body.indexOf(next + "}", i + 2);
                int stop = close < 0 ? n : close + 2;
                for (int k = i + 2; next == '|' && k < (close < 0 ? n : close); k++) {
                    literal(body.charAt(k));
                }
                blank = false;
                rewritten.append(body, i, stop);
                i = stop;
                continue;
            }
            boolean tag = next == '#' || next == '/' || ToolArgumentBodyEscaper.isIdentifierStart(next);
            int end = !tag ? -1 : next == '/' ? body.indexOf('}', i) : ToolArgumentBodyEscaper.tagEnd(body, i + 1);
            if (end < 0) {
                rewritten.append(c);
                literal(c);
                i++;
                if (tag) {
                    rewritten.append(body, i, n);
                    return;
                }
                continue;
            }
            String text = body.substring(i + 1, end).trim();
            // A line that holds only sections is not an empty line: Qute removes it.
            blank = false;
            if (next == '#') {
                open(text.substring(1).trim());
                rewritten.append(body, i, end + 1);
            } else if (next == '/') {
                close(text.substring(1).trim());
                rewritten.append(body, i, end + 1);
            } else {
                dashes = -1;
                if (header) {
                    printInHeader(reads(text));
                    noteUnfollowed(text, "{" + text + "}");
                }
                rewritten.append(output(text, body.substring(i, end + 1)));
            }
            i = end + 1;
        }
    }

    /**
     * A part's header lines run from its delimiter line to the first empty line.
     */
    private void literal(char c) {
        if (c == '\r' || c == '\n') {
            if (!(c == '\n' && afterCarriageReturn)) {
                header &= !blank;
                blank = true;
                dashes = 0;
            }
            afterCarriageReturn = c == '\r';
            return;
        }
        afterCarriageReturn = false;
        blank &= Character.isWhitespace(c);
        if (dashes >= 0) {
            dashes = c == '-' ? dashes + 1 : -1;
            if (dashes == 2) {
                header = true;
                dashes = -1;
            }
        }
    }

    private void printInHeader(Set<Read> reads) {
        for (Read read : reads) {
            headerReads.computeIfAbsent(read.argument(), k -> new LinkedHashSet<>()).add(read.path());
        }
    }

    /** A read of a part of an argument that counts as a read of all of it. */
    private void noteUnfollowed(String expression, String construct) {
        if (ToolArgumentBodyEscaper.PLAIN_OUTPUT.matcher(expression).matches()) {
            return;
        }
        Matcher path = ToolArgumentBodyEscaper.PLAIN_PATH.matcher(ToolArgumentBodyEscaper.withoutLiterals(expression));
        while (path.find()) {
            if (resolve(path.group()).stream().anyMatch(read -> !read.path().isEmpty())) {
                unfollowed.add(construct);
            }
        }
    }

    private void open(String content) {
        String section = ToolArgumentBodyEscaper.leadingIdentifier(content);
        String params = content.substring(section.length()).trim();
        if (ToolArgumentBodyEscaper.BLOCK_LABELS.contains(section)) {
            Scope owner = scopes.peek();
            if (owner != null && owner.branching()) {
                owner.endedInHeader |= header;
                owner.hasDefault |= "else".equals(section) && params.isEmpty();
                header = owner.startsInHeader;
            }
            return;
        }
        Scope scope = new Scope(section, header);
        String source = ToolArgumentBodyEscaper.readPart(section, params);
        switch (section) {
            case "for", "each" -> {
                Set<Read> items = new LinkedHashSet<>();
                reads(source).forEach(read -> items.add(read.below(EVERY)));
                scope.locals.put("each".equals(section) ? "it" : ToolArgumentBodyEscaper.splitParams(params + " ?").getFirst(), items);
            }
            case "let", "set" -> {
                for (String assignment : ToolArgumentBodyEscaper.splitParams(params)) {
                    int eq = assignment.indexOf('=');
                    if (eq > 0) {
                        boolean conditional = assignment.charAt(eq - 1) == '?';
                        String name = assignment.substring(0, conditional ? eq - 1 : eq);
                        Set<Read> value = new LinkedHashSet<>(reads(assignment.substring(eq + 1)));
                        if (conditional) {
                            value.addAll(resolve(name)); // name?=default: the name itself, unless it is null
                        }
                        scope.locals.put(name, value);
                    }
                }
            }
            case "with" -> scope.with = reads(source);
            case "if", "when", "switch" -> {
                // decides what is printed, prints nothing itself
            }
            default -> {
                if (header) {
                    printInHeader(reads(source));
                }
            }
        }
        if (!params.endsWith("/")) {
            scopes.push(scope);
        }
    }

    private void close(String section) {
        if (!section.isEmpty() && scopes.stream().noneMatch(scope -> scope.section.equals(section))) {
            return;
        }
        while (!scopes.isEmpty()) {
            Scope scope = scopes.pop();
            if (scope.loop() && header && !scope.startsInHeader) {
                // The next pass starts in a header the first one did not start in.
                unfollowed.add("{#" + scope.section + "}");
                names.forEach(name -> printInHeader(Set.of(new Read(name, List.of()))));
            }
            if (scope.branching()) {
                header |= scope.endedInHeader || !scope.hasDefault && scope.startsInHeader;
            }
            if (section.isEmpty() || scope.section.equals(section)) {
                return;
            }
        }
    }

    /** What an expression reads of the arguments, directly or by another name. */
    private Set<Read> reads(String expression) {
        Set<Read> reads = new LinkedHashSet<>();
        boolean plain = ToolArgumentBodyEscaper.PLAIN_OUTPUT.matcher(expression.trim()).matches();
        Matcher path = ToolArgumentBodyEscaper.PLAIN_PATH.matcher(ToolArgumentBodyEscaper.withoutLiterals(expression));
        while (path.find()) {
            for (Read read : resolve(path.group())) {
                reads.add(plain ? read : read.whole());
            }
        }
        return reads;
    }

    private Set<Read> resolve(String path) {
        boolean data = path.startsWith("data:");
        String[] segments = (data ? path.substring("data:".length()) : path).split("[.\\[\\]]+");
        Set<Read> found = new LinkedHashSet<>();
        if ("this".equals(segments[0]) || data && MAP_VIEWS.contains(segments[0])) {
            names.forEach(name -> found.add(new Read(name, List.of())));
            return found;
        }
        boolean hidden = false;
        if (!data) {
            for (Scope scope : scopes) {
                Set<Read> local = scope.locals.get(segments[0]);
                if (local != null) {
                    local.forEach(read -> found.add(below(read, segments, 1)));
                    hidden = true;
                    break;
                }
                if (scope.with != null) {
                    // A property of the object, or else what the name means outside.
                    scope.with.forEach(read -> found.add(below(read, segments, 0)));
                }
            }
        }
        if (!hidden && names.contains(segments[0])) {
            found.add(below(new Read(segments[0], List.of()), segments, 1));
        }
        return found;
    }

    private static Read below(Read read, String[] segments, int from) {
        Read result = read;
        for (int i = from; i < segments.length; i++) {
            result = result.below(segments[i]);
        }
        return result;
    }

    /** The tag to render for {@code {text}}. */
    private String output(String text, String tag) {
        Matcher serialize = ToolArgumentBodyEscaper.PLAIN_SERIALIZE.matcher("{" + text + "}");
        if (!serialize.matches()) {
            return tag;
        }
        String path = serialize.group(1);
        Set<Read> reads = resolve(path);
        if (reads.isEmpty()) {
            return tag;
        }
        boolean data = path.startsWith("data:");
        String name = data ? path.substring("data:".length()) : path;
        boolean sections = scopes.stream().anyMatch(scope -> scope.with != null || scope.locals.containsKey(name));
        if (names.contains(name) && ToolArgumentBodyEscaper.isPlainIdentifier(name) && (data || !sections)) {
            serialized.merge(name, header, Boolean::logicalOr);
            return "{" + (scopes.stream().anyMatch(scope -> scope.with != null) ? "data:" : "") + serializedKey(name) + "}";
        }
        return "{" + (header ? SerializedValues.HEADER_KEY : SerializedValues.KEY) + ".get(" + path + ")}";
    }
}
