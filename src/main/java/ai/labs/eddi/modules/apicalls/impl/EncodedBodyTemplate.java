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
import java.util.function.IntPredicate;
import java.util.function.IntUnaryOperator;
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
        /**
         * The {@link LineStates} each alternative starts in, before a loop's first
         * pass.
         */
        final int before;
        /** The same with those a loop's pass can end in: where its next pass starts. */
        int entry;
        /** Where the alternatives closed so far can end. */
        int ends;
        /** Whether one of the alternatives, or a loop's else, is always taken. */
        boolean hasDefault;
        /** Whether what is read now is a loop's body rather than its else. */
        boolean inLoopBody;
        /** Where the section's content starts, in the body and in the rewritten one. */
        int bodyStart;
        int rewrittenStart;

        Scope(String section, int before) {
            this.section = section;
            this.before = before;
            this.entry = before;
            this.inLoopBody = "for".equals(section) || "each".equals(section);
        }

        /** Whether what the section holds may be left out. */
        boolean optional() {
            return !"let".equals(section) && !"set".equals(section) && !"with".equals(section);
        }

        boolean choosesOneCase() {
            return "when".equals(section) || "switch".equals(section);
        }
    }

    /**
     * Where in a line, and whether among a part's header lines, the text read next
     * can stand. Alternatives of a section can end differently, so this is a set,
     * one bit for each state; a value counts as printed in a header line when one
     * of them is.
     */
    private static final class LineStates {
        private static final int HEADER = 1;
        private static final int AFTER_CARRIAGE_RETURN = 2;
        /** Only whitespace so far in this line. */
        private static final int BLANK = 4;
        /**
         * Times the number of dashes the line starts with; {@link #NO_DELIMITER}: other
         * text.
         */
        private static final int DASH = 8;
        private static final int NO_DELIMITER = 2;
        private static final int COUNT = 24;
        static final int ALL = (1 << COUNT) - 1;
        static final int START = 1 << BLANK;

        private static int each(int states, IntUnaryOperator change) {
            int changed = 0;
            for (int left = states; left != 0; left &= left - 1) {
                changed |= 1 << change.applyAsInt(Integer.numberOfTrailingZeros(left));
            }
            return changed;
        }

        static boolean anyInHeader(int states) {
            for (int left = states; left != 0; left &= left - 1) {
                if ((Integer.numberOfTrailingZeros(left) & HEADER) != 0) {
                    return true;
                }
            }
            return false;
        }

        /**
         * After {@code c}. A part's header lines run from its delimiter line to the
         * first empty line.
         */
        static int after(int states, char c) {
            return each(states, state -> after1(state, c));
        }

        private static int after1(int state, char c) {
            int header = state & HEADER;
            boolean blank = (state & BLANK) != 0;
            if (c == '\r' || c == '\n') {
                boolean second = c == '\n' && (state & AFTER_CARRIAGE_RETURN) != 0;
                int kept = second ? state & ~AFTER_CARRIAGE_RETURN : (blank ? 0 : header) | BLANK;
                return kept | (c == '\r' ? AFTER_CARRIAGE_RETURN : 0);
            }
            int dashes = state / DASH;
            if (dashes != NO_DELIMITER) {
                dashes = c == '-' ? dashes + 1 : NO_DELIMITER;
                if (c == '-' && dashes == NO_DELIMITER) {
                    header = HEADER;
                }
            }
            return header | (blank && Character.isWhitespace(c) ? BLANK : 0) | dashes * DASH;
        }

        /**
         * After a tag: a line that holds only sections is not an empty line, Qute
         * removes it.
         */
        static int afterTag(int states) {
            return each(states, state -> state & ~(BLANK | AFTER_CARRIAGE_RETURN));
        }

        /**
         * After a printed value. When the text that follows continues a delimiter, the
         * value may also be empty, and that text start the line.
         */
        static int afterOutput(int states, IntPredicate delimiterFollows) {
            return each(states, state -> state % DASH | NO_DELIMITER * DASH)
                    | each(states, state -> delimiterFollows.test(state / DASH) ? state : state % DASH | NO_DELIMITER * DASH);
        }
    }

    /** Loop bodies read again before every loop is taken to start anywhere. */
    private static final int MAX_REREADS = 1000;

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

    /**
     * The delimiter line of a part, or just its dashes when the boundary is
     * unknown.
     */
    private final String delimiter;
    private final String body;
    private int states = LineStates.START;
    private int rereads;

    /**
     * @param boundary
     *            the boundary the content type names, or null
     */
    EncodedBodyTemplate(String body, Set<String> names, String boundary) {
        this.body = body;
        this.names = names;
        this.delimiter = boundary == null ? "--" : "--" + boundary;
        this.rewritten = new StringBuilder(body.length() + 32);
        read();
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

    private boolean header() {
        return LineStates.anyInHeader(states);
    }

    private void literal(char c) {
        states = LineStates.after(states, c);
    }

    /**
     * Whether the literal text at {@code from} goes on with a delimiter
     * {@code dashes} of which were read.
     */
    private boolean delimiterFollows(int from, int dashes) {
        if (dashes >= LineStates.NO_DELIMITER) {
            return false;
        }
        int tag = body.indexOf('{', from);
        int length = Math.min(delimiter.length() - dashes, (tag < 0 ? body.length() : tag) - from);
        return body.startsWith(delimiter.substring(dashes, dashes + length), from)
                && (tag == from + length || length == delimiter.length() - dashes);
    }

    private void read() {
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
                states = LineStates.afterTag(states);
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
            states = LineStates.afterTag(states);
            rewritten.append(next == '#' || next == '/' ? body.substring(i, end + 1) : output(text, body.substring(i, end + 1)));
            i = end + 1;
            if (next == '#') {
                i = open(text.substring(1).trim(), i);
            } else if (next == '/') {
                i = close(text.substring(1).trim(), i);
            } else {
                if (header()) {
                    printInHeader(reads(text));
                    noteUnfollowed(text, "{" + text + "}");
                }
                int from = i;
                states = LineStates.afterOutput(states, dashes -> delimiterFollows(from, dashes));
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

    /** Opens a section, or its next alternative; returns where to read on. */
    private int open(String content, int next) {
        String section = ToolArgumentBodyEscaper.leadingIdentifier(content);
        String params = content.substring(section.length()).trim();
        if (ToolArgumentBodyEscaper.BLOCK_LABELS.contains(section)) {
            Scope owner = scopes.peek();
            if (owner != null && owner.optional()) {
                if (loopStartsElsewhere(owner)) {
                    return rereadLoop(owner);
                }
                if (owner.bodyStart >= 0 && owner.choosesOneCase()) {
                    owner.bodyStart = -1; // what stands before the first case is never printed
                } else {
                    owner.ends |= states;
                }
                owner.inLoopBody = false;
                owner.hasDefault |= "else".equals(section) && params.isEmpty();
                states = owner.before;
            }
            return next;
        }
        Scope scope = new Scope(section, states);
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
                if (header()) {
                    printInHeader(reads(source));
                }
            }
        }
        if (!params.endsWith("/")) {
            scopes.push(scope);
            scope.bodyStart = next;
            scope.rewrittenStart = rewritten.length();
            if (scope.inLoopBody && rereads >= MAX_REREADS) {
                scope.entry = LineStates.ALL;
                states = scope.entry;
            }
        }
        return next;
    }

    /** Whether the loop pass read last ends where no pass was taken to start. */
    private boolean loopStartsElsewhere(Scope scope) {
        return scope.inLoopBody && (LineStates.afterTag(states) & ~scope.entry) != 0;
    }

    /** Reads the body again as the pass after the one read last. */
    private int rereadLoop(Scope scope) {
        rereads++;
        scope.entry = rereads >= MAX_REREADS ? LineStates.ALL : scope.entry | LineStates.afterTag(states);
        states = scope.entry;
        rewritten.setLength(scope.rewrittenStart);
        return scope.bodyStart;
    }

    /** Closes a section; returns where to read on. */
    private int close(String section, int next) {
        if (!section.isEmpty() && scopes.stream().noneMatch(scope -> scope.section.equals(section))) {
            return next;
        }
        while (!scopes.isEmpty()) {
            Scope scope = scopes.peek();
            if (loopStartsElsewhere(scope)) {
                return rereadLoop(scope);
            }
            scopes.pop();
            if (scope.optional()) {
                states |= scope.ends | (scope.hasDefault ? 0 : scope.before);
            }
            if (section.isEmpty() || scope.section.equals(section)) {
                return next;
            }
        }
        return next;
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
            serialized.merge(name, header(), Boolean::logicalOr);
            return "{" + (scopes.stream().anyMatch(scope -> scope.with != null) ? "data:" : "") + serializedKey(name) + "}";
        }
        return "{" + (header() ? SerializedValues.HEADER_KEY : SerializedValues.KEY) + ".get(" + path + ")}";
    }
}
