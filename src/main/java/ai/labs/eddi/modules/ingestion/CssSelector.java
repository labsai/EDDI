/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import org.jsoup.nodes.Comment;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One selector of a mail's style block, matched as a browser matches it: tags,
 * ids, classes, attributes, combinators, positions, {@code :is()},
 * {@code :where()}, {@code :not()} and the few other pseudo-classes that the
 * markup alone decides. Class names and ids are compared without case only in a
 * document in quirks mode, as one without a doctype is.
 * <p>
 * A mail is looked at rather than used, so no element is hovered, focused or
 * visited. A selector with a part this class cannot judge ({@code :has()}, a
 * name it does not know, something a browser would not parse) is
 * {@linkplain #isUsable() not usable}: its rule applies to nothing here, and
 * never to more than it names.
 *
 * @param parts
 *            the compound selectors from right to left
 * @param specificity
 *            ids, then classes, then tags, ten bits each
 */
record CssSelector(List<Part> parts, int specificity, Verdict verdict) {

    /** Whether a selector can match, as far as its text says. */
    enum Verdict {
        /** It depends on the element. */
        OPEN,
        /** The same, but for alternatives that were left out. */
        PARTLY_KNOWN,
        /** It matches no element at rest. */
        NEVER,
        /** This class cannot tell. */
        UNKNOWN
    }

    /**
     * How deep selectors inside selectors are read, and how many compounds of one.
     */
    static final int MAX_NESTING = 32;
    static final int MAX_COMPOUNDS = 256;

    private static final CssSelector UNKNOWN = new CssSelector(List.of(), 0, Verdict.UNKNOWN);
    private static final CssSelector NEVER = new CssSelector(List.of(), 0, Verdict.NEVER);

    private static final Set<String> STATES = Set.of("hover", "focus", "active", "visited", "focus-within", "focus-visible", "target",
            "target-within", "autofill", "-webkit-autofill", "user-valid", "user-invalid", "fullscreen", "modal", "popover-open", "playing");

    /**
     * A compound selector and the combinator between it and the one to its left; 0
     * for the leftmost.
     */
    record Part(Compound compound, char combinator) {
    }

    /**
     * What one compound selector asks of an element; class names and id lower-case
     * in quirks mode.
     */
    record Compound(String tag, String id, Set<String> classes, List<Condition> conditions) {

        boolean matches(Element element, Matching matching) {
            matching.tick(1 + (tag == null ? 0 : tag.length() / 16));
            if (tag != null && !tag.equals(element.normalName()) || id != null && !id.equals(matching.id(element))) {
                return false;
            }
            for (String name : classes) {
                matching.tick(name.length() / 16);
                if (!matching.classes(element).contains(name)) {
                    return false;
                }
                matching.tick(3);
            }
            for (Condition condition : conditions) {
                matching.tick();
                if (!condition.matches(element, matching)) {
                    return false;
                }
            }
            return true;
        }
    }

    /** A condition of a compound besides its tag, id and classes. */
    sealed interface Condition {
        boolean matches(Element element, Matching matching);
    }

    /**
     * {@code [name]} or {@code [name=value]}; {@code operator} is 0 for the first.
     * {@code value} is in lower case when {@code ignoreCase}.
     */
    record Attribute(String name, char operator, String value, boolean ignoreCase) implements Condition {
        @Override
        public boolean matches(Element element, Matching matching) {
            String written = matching.attribute(element, name);
            if (operator == 0 || written == null) {
                return written != null;
            }
            matching.tick((written.length() + (long) Math.min(value.length(), written.length())) / (operator == '*' ? 3 : 8));
            String actual = inCase(written, ignoreCase);
            return switch (operator) {
                case '=' -> actual.equals(value);
                case '|' -> isOrBeginsWith(actual, value);
                case '~' -> !value.isEmpty() && holdsWord(actual, value);
                case '^' -> !value.isEmpty() && actual.startsWith(value);
                case '$' -> !value.isEmpty() && actual.endsWith(value);
                default -> !value.isEmpty() && holds(actual, value);
            };
        }
    }

    /**
     * A place among the siblings, {@code an+b}: {@code :first-child} is 0 and 1.
     */
    record Nth(boolean ofType, boolean fromEnd, int a, int b) implements Condition {
        @Override
        public boolean matches(Element element, Matching matching) {
            Place place = matching.place(element);
            int index = ofType ? place.typeIndex() : place.index();
            int total = ofType ? place.typeTotal()[0] : place.siblings().size();
            int offset = (fromEnd ? total - index + 1 : index) - b;
            return a == 0 ? offset == 0 : offset % a == 0 && offset / a >= 0;
        }
    }

    /** {@code :is()}, {@code :where()} and, negated, {@code :not()}. */
    record AnyOf(List<CssSelector> selectors, boolean negated) implements Condition {
        @Override
        public boolean matches(Element element, Matching matching) {
            return selectors.stream().anyMatch(selector -> selector.matches(element, matching)) != negated;
        }
    }

    /** {@code :lang()} and {@code :dir()}: the nearest attribute decides. */
    record Inherited(String attribute, String value) implements Condition {
        @Override
        public boolean matches(Element element, Matching matching) {
            for (Element at = element; at != null; at = parent(at)) {
                matching.tick();
                String written = matching.attribute(at, attribute);
                if (written != null) {
                    matching.tick(written.length() / 8);
                    String actual = written.toLowerCase(Locale.ROOT);
                    return attribute.equals("lang") ? isOrBeginsWith(actual, value) : actual.equals(value);
                }
            }
            return attribute.equals("dir") && value.equals("ltr");
        }
    }

    /** What the element itself decides. */
    enum Own implements Condition {
        EMPTY {
            @Override
            public boolean matches(Element element, Matching matching) {
                for (Node child : element.childNodes()) {
                    matching.tick();
                    if (!(child instanceof Comment)) {
                        return false;
                    }
                }
                return true;
            }
        },
        ROOT {
            @Override
            public boolean matches(Element element, Matching matching) {
                return parent(element) == null;
            }
        },
        LINK {
            @Override
            public boolean matches(Element element, Matching matching) {
                return (element.nameIs("a") || element.nameIs("area")) && matching.attribute(element, "href") != null;
            }
        },
        CHECKED {
            @Override
            public boolean matches(Element element, Matching matching) {
                return element.nameIs("input") && matching.attribute(element, "checked") != null
                        || element.nameIs("option") && matching.attribute(element, "selected") != null;
            }
        },
        DEFINED {
            @Override
            public boolean matches(Element element, Matching matching) {
                matching.tick(element.normalName().length() / 16);
                return element.normalName().indexOf('-') < 0;
            }
        },
        READ_ONLY {
            @Override
            public boolean matches(Element element, Matching matching) {
                return !element.nameIs("input") && !element.nameIs("textarea") && matching.attribute(element, "contenteditable") == null;
            }
        }
    }

    /** An element's place among its siblings, counted from 1. */
    record Place(List<Element> siblings, int index, int typeIndex, int[] typeTotal) {
    }

    /** What matching one document has found out so far, and what it may cost. */
    static final class Matching {

        private final HtmlWork work;
        private final boolean quirks;
        private final Map<Element, Set<String>> classes = new IdentityHashMap<>();
        private final Map<Element, Place> places = new IdentityHashMap<>();

        Matching(HtmlWork work, boolean quirks) {
            this.work = work;
            this.quirks = quirks;
        }

        void tick() {
            work.spend(1);
        }

        void tick(long steps) {
            work.spend(steps);
        }

        Set<String> classes(Element element) {
            return classes.computeIfAbsent(element, e -> {
                Set<String> names = new HashSet<>();
                e.classNames().forEach(name -> names.add(inCase(name, quirks)));
                return names;
            });
        }

        String id(Element element) {
            String id = attribute(element, "id");
            tick(id == null ? 0 : id.length() / 16);
            return id == null ? "" : inCase(id, quirks);
        }

        /**
         * The value of an attribute, or null. All attributes of the element are looked
         * through for it, so that is what it costs.
         */
        String attribute(Element element, String name) {
            int count = element.attributesSize();
            tick((long) count * (name.length() + 2) / 8);
            String value = count == 0 ? "" : element.attributes().getIgnoreCase(name);
            return count > 0 && (!value.isEmpty() || element.attributes().hasKeyIgnoreCase(name)) ? value : null;
        }

        Place place(Element element) {
            Place known = places.get(element);
            if (known != null) {
                return known;
            }
            // All siblings at once: each parent's children are counted one time.
            List<Element> siblings = element.parent() == null ? List.of(element) : List.copyOf(element.parent().children());
            Map<String, int[]> types = new HashMap<>();
            for (int i = 0; i < siblings.size(); i++) {
                Element sibling = siblings.get(i);
                int[] seen = types.computeIfAbsent(sibling.normalName(), name -> new int[1]);
                places.put(sibling, new Place(siblings, i + 1, ++seen[0], seen));
            }
            return places.get(element);
        }

        Element previous(Element element) {
            Place place = place(element);
            return place.index() == 1 ? null : place.siblings().get(place.index() - 2);
        }
    }

    boolean isUsable() {
        return verdict == Verdict.OPEN || verdict == Verdict.PARTLY_KNOWN;
    }

    /** The compound that names the element itself. */
    Compound subject() {
        return parts.getFirst().compound();
    }

    boolean matches(Element element, Matching matching) {
        return matches(0, element, matching);
    }

    private boolean matches(int part, Element element, Matching matching) {
        if (!parts.get(part).compound().matches(element, matching)) {
            return false;
        }
        char combinator = parts.get(part).combinator();
        if (combinator == 0) {
            return true;
        }
        boolean sideways = combinator == '+' || combinator == '~';
        boolean once = combinator == '+' || combinator == '>';
        Element next = element;
        do {
            next = sideways ? matching.previous(next) : parent(next);
            if (next != null && matches(part + 1, next, matching)) {
                return true;
            }
        } while (next != null && !once);
        return false;
    }

    private static Element parent(Element element) {
        return element.parent() instanceof Document ? null : element.parent();
    }

    /**
     * A class name, an id or an attribute value as it is compared. A browser
     * ignores the case of ASCII letters only.
     */
    private static String inCase(String text, boolean ignoreCase) {
        if (!ignoreCase) {
            return text;
        }
        StringBuilder lower = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            lower.append(c >= 'A' && c <= 'Z' ? (char) (c + ('a' - 'A')) : c);
        }
        return lower.toString();
    }

    /** Whether {@code text} is {@code start}, alone or before a hyphen. */
    private static boolean isOrBeginsWith(String text, String start) {
        return text.startsWith(start) && (text.length() == start.length() || text.charAt(start.length()) == '-');
    }

    /** Whether one of the words of {@code text} is {@code word}. */
    private static boolean holdsWord(String text, String word) {
        int start = 0;
        for (int i = 0; i <= text.length(); i++) {
            if (i == text.length() || isSpace(text.charAt(i))) {
                if (i - start == word.length() && text.startsWith(word, start)) {
                    return true;
                }
                start = i + 1;
            }
        }
        return false;
    }

    private static boolean isSpace(char c) {
        return c == ' ' || c >= '\t' && c <= '\r';
    }

    /**
     * {@link String#contains} in one pass over both, however much they repeat
     * themselves (Knuth, Morris and Pratt).
     */
    private static boolean holds(String text, String part) {
        if (part.length() > text.length()) {
            return false;
        }
        // For each place in part: how much of its beginning ends there.
        int[] borders = new int[part.length()];
        for (int i = 1, same = 0; i < part.length(); i++) {
            same = extended(part, borders, same, part.charAt(i));
            borders[i] = same;
        }
        int same = 0;
        for (int i = 0; i < text.length(); i++) {
            same = extended(part, borders, same, text.charAt(i));
            if (same == part.length()) {
                return true;
            }
        }
        return false;
    }

    private static int extended(String part, int[] borders, int same, char next) {
        int length = same;
        while (length > 0 && part.charAt(length) != next) {
            length = borders[length - 1];
        }
        return part.charAt(length) == next ? length + 1 : length;
    }

    /**
     * The attributes whose values selectors compare without case in HTML, unless
     * they say {@code s} (HTML, "Case-sensitivity of selectors").
     */
    private static final Set<String> CASELESS_ATTRIBUTES = Set.of(("accept accept-charset align alink axis bgcolor charset checked clear codetype "
            + "color compact declare defer dir direction disabled enctype face frame hreflang http-equiv lang language link media method multiple "
            + "nohref noresize noshade nowrap readonly rel rev rules scope scrolling selected shape target text type valign valuetype vlink")
            .split(" "));

    /** The selectors of a list, each read by itself. */
    static List<CssSelector> readList(String selectors, boolean quirks) {
        return readList(selectors, quirks, 0);
    }

    private static List<CssSelector> readList(String selectors, boolean quirks, int nesting) {
        return HiddenStylesheetRules.splitTopLevel(selectors).stream().map(selector -> read(selector, quirks, nesting)).toList();
    }

    private static CssSelector read(String selector, boolean quirks, int nesting) {
        if (nesting > MAX_NESTING) {
            return UNKNOWN;
        }
        Reader reader = new Reader(selector.strip(), quirks, nesting);
        List<Part> parts = new ArrayList<>();
        char combinator = 0;
        do {
            Compound compound = reader.compound();
            if (compound == null) {
                return reader.failure;
            }
            parts.add(new Part(compound, combinator));
            combinator = reader.combinator();
        } while (combinator != 0);
        Collections.reverse(parts);
        if (parts.size() > MAX_COMPOUNDS) {
            // Read by its last compounds: nobody writes one that long to show something.
            Part last = parts.get(MAX_COMPOUNDS - 1);
            parts = new ArrayList<>(parts.subList(0, MAX_COMPOUNDS - 1));
            parts.add(new Part(last.compound(), (char) 0));
        }
        return new CssSelector(List.copyOf(parts), reader.specificity(), reader.partlyKnown ? Verdict.PARTLY_KNOWN : Verdict.OPEN);
    }

    private static final Pattern SPACES = Pattern.compile("\\s+");
    private static final Pattern AN_PLUS_B = Pattern.compile("(?:([+-]?)(\\d*)n)?(?:([+-]?)(\\d+))?");

    private static final class Reader {
        private final String text;
        private final boolean quirks;
        private final int nesting;
        private final int[] end = new int[1];
        private int at;
        private int ids;
        private int names;
        private int tags;
        private boolean partlyKnown;
        /** Why {@link #compound()} returned nothing. */
        private CssSelector failure = UNKNOWN;

        Reader(String text, boolean quirks, int nesting) {
            this.text = text;
            this.quirks = quirks;
            this.nesting = nesting;
        }

        int specificity() {
            return Math.min(ids, 1023) << 20 | Math.min(names, 1023) << 10 | Math.min(tags, 1023);
        }

        private boolean isAt(char c) {
            return at < text.length() && text.charAt(at) == c;
        }

        private void skipSpaces() {
            while (at < text.length() && Character.isWhitespace(text.charAt(at))) {
                at++;
            }
        }

        /** The combinator before the next compound, 0 at the end. */
        char combinator() {
            skipSpaces();
            if (at >= text.length()) {
                return 0;
            }
            char c = text.charAt(at);
            if (c != '>' && c != '+' && c != '~') {
                return ' ';
            }
            at++;
            skipSpaces();
            return c;
        }

        /** An identifier, {@code null} when there is none here. */
        private String name() {
            String name = identifier();
            return name == null ? null : name.toLowerCase(Locale.ROOT);
        }

        private String identifier() {
            char first = at < text.length() ? text.charAt(at) : 0;
            char second = at + 1 < text.length() ? text.charAt(at + 1) : 0;
            if (Character.isDigit(first) || first == '-' && Character.isDigit(second)) {
                return null;
            }
            String name = HiddenStylesheetRules.readIdentifier(text, at, end);
            at = end[0];
            return name.isEmpty() ? null : name;
        }

        Compound compound() {
            int start = at;
            String tag = null;
            if (text.startsWith("*|", at)) {
                // In any namespace.
                at += 2;
                if (at == text.length() || ".#[:".indexOf(text.charAt(at)) >= 0) {
                    return null;
                }
            }
            if (isAt('*')) {
                at++;
            } else if (at < text.length() && ".#[:".indexOf(text.charAt(at)) < 0) {
                tag = name();
                if (tag == null) {
                    return null;
                }
                tags++;
            }
            String id = null;
            Set<String> classes = new LinkedHashSet<>();
            List<Condition> conditions = new ArrayList<>();
            // A condition written twice is one condition.
            Set<String> written = new HashSet<>();
            while (at < text.length() && !Character.isWhitespace(text.charAt(at)) && ">+~".indexOf(text.charAt(at)) < 0) {
                int from = at;
                List<Condition> read = new ArrayList<>();
                char c = text.charAt(at++);
                if (c == '.' || c == '#') {
                    String name = identifier();
                    if (name == null) {
                        return null;
                    }
                    name = inCase(name, quirks);
                    if (c == '.') {
                        names++;
                        classes.add(name);
                    } else if (id == null || id.equals(name)) {
                        ids++;
                        id = name;
                    } else {
                        failure = NEVER;
                        return null;
                    }
                } else if (c == '[') {
                    names++;
                    Attribute attribute = attribute();
                    if (attribute == null) {
                        return null;
                    }
                    read.add(attribute);
                } else if (c != ':' || !pseudoClass(read)) {
                    return null;
                }
                if (!read.isEmpty() && written.add(text.substring(from, at))) {
                    conditions.addAll(read);
                }
            }
            return at == start ? null : new Compound(tag, id, Collections.unmodifiableSet(classes), List.copyOf(conditions));
        }

        /** The filter whose {@code [} was just read. */
        private Attribute attribute() {
            skipSpaces();
            // An attribute in any namespace, or in none, as those of HTML are.
            at += text.startsWith("*|", at) ? 2 : isAt('|') ? 1 : 0;
            String name = name();
            skipSpaces();
            if (name == null) {
                return null;
            }
            char operator = 0;
            String value = "";
            boolean ignoreCase = CASELESS_ATTRIBUTES.contains(name);
            if (!isAt(']')) {
                operator = at < text.length() ? text.charAt(at++) : 0;
                if (operator != '=' && ("~|^$*".indexOf(operator) < 0 || !isAt('=') || at++ < 0)) {
                    return null;
                }
                skipSpaces();
                if (isAt('"') || isAt('\'')) {
                    int close = HiddenContentFilter.skipString(text, at);
                    value = HiddenStylesheetRules.unescapedString(text.substring(at + 1, Math.max(at + 1, close - 1)));
                    at = close;
                } else {
                    value = identifier();
                }
                skipSpaces();
                if (isAt('i') || isAt('I') || isAt('s') || isAt('S')) {
                    ignoreCase = isAt('i') || isAt('I');
                    at++;
                    skipSpaces();
                }
            }
            // An unclosed bracket at the end is closed there, as in CSS.
            if (value == null || at < text.length() && text.charAt(at++) != ']') {
                return null;
            }
            if (operator == '~' && value.chars().anyMatch(c -> isSpace((char) c))) {
                // No word holds a space, and none is empty.
                value = "";
            }
            return new Attribute(name, operator, inCase(value, ignoreCase), ignoreCase);
        }

        /** Reads what follows a colon; false when the selector is of no use. */
        private boolean pseudoClass(List<Condition> conditions) {
            boolean element = isAt(':');
            String name = element ? null : name();
            String argument = null;
            if (isAt('(')) {
                int close = HiddenStylesheetRules.skipParentheses(text, at);
                argument = text.substring(at + 1, Math.max(at + 1, close - 1)).strip();
                at = close;
            }
            if (element || name == null || Set.of("before", "after", "first-line", "first-letter").contains(name)) {
                // Generated content, or a part of the text: not the element.
                return false;
            }
            names++;
            if (argument != null) {
                return function(name, argument, conditions);
            }
            if (STATES.contains(name)) {
                failure = NEVER;
                return false;
            }
            switch (name) {
                case "first-child" -> conditions.add(new Nth(false, false, 0, 1));
                case "last-child" -> conditions.add(new Nth(false, true, 0, 1));
                case "only-child" -> conditions.addAll(List.of(new Nth(false, false, 0, 1), new Nth(false, true, 0, 1)));
                case "first-of-type" -> conditions.add(new Nth(true, false, 0, 1));
                case "last-of-type" -> conditions.add(new Nth(true, true, 0, 1));
                case "only-of-type" -> conditions.addAll(List.of(new Nth(true, false, 0, 1), new Nth(true, true, 0, 1)));
                case "empty" -> conditions.add(Own.EMPTY);
                case "root", "scope" -> conditions.add(Own.ROOT);
                case "link", "any-link", "-webkit-any-link" -> conditions.add(Own.LINK);
                case "checked" -> conditions.add(Own.CHECKED);
                case "defined" -> conditions.add(Own.DEFINED);
                case "read-only" -> conditions.add(Own.READ_ONLY);
                default -> {
                    return false;
                }
            }
            return true;
        }

        private boolean function(String name, String argument, List<Condition> conditions) {
            Condition condition = switch (name) {
                case "nth-child" -> nth(false, false, argument);
                case "nth-last-child" -> nth(false, true, argument);
                case "nth-of-type" -> nth(true, false, argument);
                case "nth-last-of-type" -> nth(true, true, argument);
                case "lang", "dir" -> argument.isEmpty() || !argument.chars().allMatch(c -> Character.isLetterOrDigit(c) || c == '-')
                        ? null
                        : new Inherited(name, argument.toLowerCase(Locale.ROOT));
                case "is", "where", "-webkit-any" -> anyOf(argument, name.equals("where"));
                case "not" -> not(argument);
                default -> null;
            };
            if (condition == null) {
                return false;
            }
            conditions.add(condition);
            return true;
        }

        private Condition anyOf(String argument, boolean where) {
            List<CssSelector> all = readList(argument, quirks, nesting + 1);
            List<CssSelector> usable = all.stream().filter(CssSelector::isUsable).toList();
            partlyKnown |= all.stream().anyMatch(selector -> selector.verdict() == Verdict.UNKNOWN || selector.verdict() == Verdict.PARTLY_KNOWN);
            if (usable.isEmpty()) {
                failure = partlyKnown ? UNKNOWN : NEVER;
                return null;
            }
            names--;
            if (!where) {
                addSpecificity(usable);
            }
            return new AnyOf(usable, false);
        }

        private Condition not(String argument) {
            List<CssSelector> all = readList(argument, quirks, nesting + 1);
            if (all.stream().anyMatch(selector -> selector.verdict() == Verdict.UNKNOWN || selector.verdict() == Verdict.PARTLY_KNOWN)) {
                return null;
            }
            // One that never matches at rest excludes nothing.
            List<CssSelector> usable = all.stream().filter(CssSelector::isUsable).toList();
            names--;
            addSpecificity(usable);
            return new AnyOf(usable, true);
        }

        /** The most specific one counts. */
        private void addSpecificity(List<CssSelector> selectors) {
            int most = selectors.stream().mapToInt(CssSelector::specificity).max().orElse(1 << 10);
            ids += most >> 20;
            names += most >> 10 & 1023;
            tags += most & 1023;
        }

        /**
         * {@code odd}, {@code even}, {@code b}, {@code an}, {@code an+b}, {@code -n+b};
         * not {@code an+b of S}.
         */
        private static Condition nth(boolean ofType, boolean fromEnd, String argument) {
            String expression = SPACES.matcher(argument).replaceAll("").toLowerCase(Locale.ROOT);
            if (expression.equals("odd") || expression.equals("even")) {
                return new Nth(ofType, fromEnd, 2, expression.equals("odd") ? 1 : 0);
            }
            Matcher matcher = AN_PLUS_B.matcher(expression);
            if (expression.isEmpty() || !matcher.matches() || matcher.group(2) != null && matcher.group(4) != null && matcher.group(3).isEmpty()) {
                return null;
            }
            int a = matcher.group(2) == null ? 0 : matcher.group(2).isEmpty() ? 1 : amount(matcher.group(2));
            int b = matcher.group(4) == null ? 0 : amount(matcher.group(4));
            return new Nth(ofType, fromEnd, "-".equals(matcher.group(1)) ? -a : a, "-".equals(matcher.group(3)) ? -b : b);
        }

        /** As far as it matters: no element has a billion siblings. */
        private static int amount(String digits) {
            int zeros = 0;
            while (zeros < digits.length() - 1 && digits.charAt(zeros) == '0') {
                zeros++;
            }
            return digits.length() - zeros > 9 ? 1_000_000_000 : Integer.parseInt(digits.substring(zeros));
        }
    }
}
