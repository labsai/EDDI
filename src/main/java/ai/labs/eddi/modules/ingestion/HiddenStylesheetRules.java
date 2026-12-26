/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.select.NodeFilter;
import org.jsoup.select.NodeTraversor;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The {@code <style>}-block half of the mail hidden-content pass: elements a
 * rule hides ({@code display:none}, {@code visibility:hidden},
 * {@code mso-hide:all}, and what {@link HiddenContentFilter#hidesElement} reads
 * in an inline style), and the font size and transparent colour the rules give
 * the others.
 * <p>
 * Two properties matter, because the style block is written by whoever sent the
 * mail:
 * <ul>
 * <li><b>Linear reading.</b> The CSS is read by one forward scan
 * ({@code indexOf}, no backtracking regex), and elements are matched in one
 * pass against an index of the rules, never one document search per rule.</li>
 * <li><b>A rule applies to what it names.</b> {@link CssSelector} matches as a
 * browser does, and a selector it cannot judge applies to nothing. Nothing is
 * capped in a way that would let a rule placed "after the limit" go unread: an
 * element that more than {@link #MAX_CANDIDATES} hiding rules could apply to is
 * treated as hidden, and a document that takes longer than
 * {@link #MAX_MATCHING_TIME} is refused, not passed on unread.</li>
 * </ul>
 * An element is hidden when any rule that matches it hides it, whatever another
 * rule says. The font size and the colour follow the cascade, because wrappers
 * with a zero font size are common and their children set their own.
 * <p>
 * Rules inside an at-block that holds on every screen are read as if written at
 * the top level, however deeply such blocks nest: {@code @layer},
 * {@code @supports} (whatever it tests), and {@code @media} with no query or a
 * query of type {@code all} or {@code screen} ({@code only} allowed) or
 * {@code not} another type. Otherwise a hiding rule wrapped in
 * {@code @media screen} would hide text from every reader and still reach the
 * model. Rules inside every other at-block are skipped: a media query with a
 * feature such as {@code (max-width:600px)} depends on the viewport, and
 * responsive mail hides one copy of its content there and the other copy
 * everywhere else, so applying it would remove both; {@code print} is not what
 * a reader sees; and {@code @font-face} or {@code @keyframes} hold no
 * selectors. A feature query that holds everywhere, such as
 * {@code (min-width:0)}, is skipped with them: telling it apart from a
 * responsive one would mean evaluating media features, so a hiding rule there
 * still goes unread. State pseudo-classes such as {@code :hover} are skipped,
 * since the element is visible until hovered; and
 * {@code ::before}/{@code ::after} rules hide generated content, not the
 * element.
 */
final class HiddenStylesheetRules {

    /**
     * How many rules may name one element before it counts as hidden outright. A
     * real e-mail has a handful of hiding rules; an element hundreds of them could
     * apply to only exists in a stylesheet built to make matching expensive.
     */
    static final int MAX_CANDIDATES = 1000;

    /**
     * How long matching one document against its style blocks may take. Ordinary
     * mail needs a few milliseconds.
     */
    static final Duration MAX_MATCHING_TIME = Duration.ofSeconds(5);

    /** The clock is read once per this many elements. */
    private static final int ELEMENTS_PER_CLOCK_READ = 256;

    /** What the rules can say about an element that they do not hide. */
    private static final Set<String> TEXT_PROPERTIES = Set.of("font-size", "color", "-webkit-text-fill-color", "background-image",
            "background-clip", "background-size", "display", "position");

    private HiddenStylesheetRules() {
    }

    /** A value the rules give a property of one element. */
    record Declared(String value, boolean important) {
    }

    /**
     * The {@code @keyframes} of a document that change something the checks read;
     * {@code complete} is false when there can be others.
     */
    record Keyframes(Set<String> names, boolean complete) {
        boolean reveal(String name) {
            return !complete || names.contains(name);
        }
    }

    /**
     * One selector of a rule that hides, and which
     * {@linkplain HiddenContentFilter#DISPLAY_KINDS kinds} of element it hides: a
     * vertical margin, for one, does not move an inline element.
     */
    private record HidingRule(CssSelector selector, Set<String> displayKinds) implements Rule {
    }

    /**
     * One selector of a rule that sets {@link #TEXT_PROPERTIES}; {@code order} is
     * its place among all rules.
     */
    private record TextRule(CssSelector selector, Map<String, Declared> declarations, boolean layered, int order) implements Rule {

        /** Whether its {@code property} wins over that of {@code other}. */
        boolean beats(TextRule other, String property) {
            boolean important = declarations.get(property).important();
            if (important != other.declarations.get(property).important()) {
                return important;
            }
            if (layered != other.layered) {
                // Outside a layer wins, unless the declarations are important.
                return layered == important;
            }
            return selector.specificity() != other.selector.specificity()
                    ? selector.specificity() > other.selector.specificity()
                    : order >= other.order;
        }
    }

    private interface Rule {
        CssSelector selector();
    }

    /** Rules indexed by the most specific thing they name. */
    private static final class Index<R extends Rule> {
        private final Map<String, List<R>> byId = new HashMap<>();
        private final Map<String, List<R>> byClass = new HashMap<>();
        private final Map<String, List<R>> byTag = new HashMap<>();
        private final List<R> universal = new ArrayList<>();

        void add(R rule) {
            CssSelector.Compound subject = rule.selector().subject();
            List<R> list = universal;
            if (subject.id() != null) {
                list = byId.computeIfAbsent(subject.id(), k -> new ArrayList<>());
            } else if (!subject.classes().isEmpty()) {
                list = byClass.computeIfAbsent(subject.classes().iterator().next(), k -> new ArrayList<>());
            } else if (subject.tag() != null) {
                list = byTag.computeIfAbsent(subject.tag(), k -> new ArrayList<>());
            }
            list.add(rule);
        }

        boolean isEmpty() {
            return byId.isEmpty() && byClass.isEmpty() && byTag.isEmpty() && universal.isEmpty();
        }

        /** The rules that could apply to {@code element}. */
        List<List<R>> candidates(Element element, CssSelector.Matching matching) {
            List<List<R>> candidates = new ArrayList<>();
            candidates.add(universal);
            candidates.add(byTag.getOrDefault(element.normalName(), List.of()));
            if (!element.id().isEmpty()) {
                candidates.add(byId.getOrDefault(element.id().toLowerCase(Locale.ROOT), List.of()));
            }
            for (String name : byClass.isEmpty() ? Set.<String>of() : matching.classes(element)) {
                candidates.add(byClass.getOrDefault(name, List.of()));
            }
            return candidates;
        }
    }

    /** A {@link TextRule} whose selectors are read only when they are needed. */
    private record Unread(String selectors, Map<String, Declared> declarations, boolean layered, int order) {
    }

    /** A rule that waits for all {@code @keyframes} to be read. */
    private record Animated(String selectors, Map<String, String> declarations, Set<String> important, boolean layered, boolean supports,
            int order) {
    }

    /** What the style blocks of one document say. */
    static final class Sheet {
        private final Index<HidingRule> hiding = new Index<>();
        private final Index<TextRule> text = new Index<>();
        private final List<Unread> textRules = new ArrayList<>();
        /** Whether a hiding rule hides some kinds of element only. */
        private boolean dependsOnDisplay;
        /** Whether a rule or an inline style makes text tiny or transparent. */
        private boolean hidesText;
        private final Set<String> keyframes = new HashSet<>();
        private boolean imports;
        private final List<Animated> animated = new ArrayList<>();
        /** The at-blocks that are open, and how many of them are of these kinds. */
        private final Deque<String> blocks = new ArrayDeque<>();
        private int layers;
        private int supports;
        private int order;

        /** {@code remote} says that other style sheets can hold more of them. */
        Keyframes keyframes(boolean remote) {
            return new Keyframes(keyframes, !remote);
        }

        boolean imports() {
            return imports;
        }

        private void enter(String keyword) {
            blocks.push(keyword);
            count(keyword, 1);
        }

        /** At a closing brace, which can also be a stray one. */
        private void leave() {
            if (!blocks.isEmpty()) {
                count(blocks.pop(), -1);
            }
        }

        private void count(String keyword, int by) {
            layers += keyword.equals("layer") ? by : 0;
            supports += keyword.equals("supports") ? by : 0;
        }

        private void add(String selectors, Map<String, String> declarations, Set<String> important) {
            boolean layered = layers > 0;
            boolean supports = this.supports > 0;
            order++;
            if (declarations.containsKey("animation") || declarations.containsKey("animation-name")) {
                animated.add(new Animated(selectors, declarations, important, layered, supports, order));
            } else {
                add(selectors, declarations, important, layered, supports, order);
            }
        }

        private void add(String selectors, Map<String, String> declarations, Set<String> important, boolean layered, boolean supports, int place) {
            Map<String, Declared> text = textDeclarations(declarations, important, supports, keyframes(false));
            Set<String> hidden = hiddenKinds(declarations, keyframes(false));
            if (!text.isEmpty()) {
                textRules.add(new Unread(selectors, text, layered, place));
                hidesText = hidesText || text.entrySet().stream().anyMatch(e -> HiddenContentFilter.hidesText(e.getKey(), e.getValue().value()));
            }
            if (hidden.isEmpty()) {
                return;
            }
            dependsOnDisplay |= hidden.size() < HiddenContentFilter.DISPLAY_KINDS.size();
            for (CssSelector selector : CssSelector.readList(selectors)) {
                if (!selector.isUsable()) {
                    continue;
                }
                hiding.add(new HidingRule(selector, hidden));
            }
        }

        private void finish() {
            animated.forEach(rule -> add(rule.selectors(), rule.declarations(), rule.important(), rule.layered(), rule.supports(), rule.order()));
            if (!hidesText && !dependsOnDisplay) {
                return;
            }
            for (Unread rule : textRules) {
                CssSelector.readList(rule.selectors()).stream().filter(CssSelector::isUsable)
                        .forEach(selector -> text.add(new TextRule(selector, rule.declarations(), rule.layered(), rule.order())));
            }
        }

        private boolean hides(Element element, CssSelector.Matching matching) {
            List<List<HidingRule>> candidates = hiding.candidates(element, matching);
            if (candidates.stream().mapToInt(List::size).sum() > MAX_CANDIDATES) {
                return true;
            }
            // Read once per element, and only when a matching rule asks for it.
            String kind = null;
            for (List<HidingRule> rules : candidates) {
                for (HidingRule rule : rules) {
                    if (kind != null && !rule.displayKinds().contains(kind) || !rule.selector().matches(element, matching)) {
                        continue;
                    }
                    if (rule.displayKinds().containsAll(HiddenContentFilter.DISPLAY_KINDS)) {
                        return true;
                    }
                    kind = kind == null ? HiddenContentFilter.displayKind(element, cascaded(element, matching)) : kind;
                    if (rule.displayKinds().contains(kind)) {
                        return true;
                    }
                }
            }
            return false;
        }

        /** The {@link #TEXT_PROPERTIES} the rules give {@code element}. */
        private Map<String, Declared> cascaded(Element element, CssSelector.Matching matching) {
            Map<String, TextRule> winners = new HashMap<>();
            for (List<TextRule> rules : text.candidates(element, matching)) {
                for (TextRule rule : rules) {
                    if (rule.selector().matches(element, matching)) {
                        rule.declarations().keySet()
                                .forEach(property -> winners.merge(property, rule, (a, b) -> b.beats(a, property) ? b : a));
                    }
                }
            }
            Map<String, Declared> values = new HashMap<>();
            winners.forEach((property, rule) -> values.put(property, rule.declarations().get(property)));
            return values;
        }
    }

    /** Reads the style blocks of {@code doc}. */
    static Sheet read(Document doc) {
        Sheet sheet = new Sheet();
        for (Element style : doc.select("style")) {
            readRules(style.data(), sheet);
            while (!sheet.blocks.isEmpty()) {
                // Closed at the end of the style block, as in CSS.
                sheet.leave();
            }
        }
        // A rule can show what an inline style around it hides, and the reverse.
        sheet.hidesText |= !sheet.textRules.isEmpty() && doc.select("[style]").stream()
                .flatMap(element -> HiddenContentFilter.declarations(element.attr("style")).entrySet().stream())
                .anyMatch(e -> HiddenContentFilter.hidesText(e.getKey(), e.getValue()));
        sheet.finish();
        return sheet;
    }

    /**
     * Removes the elements the rules hide.
     *
     * @param text
     *            receives, per element left, what the rules say about its text;
     *            stays empty when nothing makes text tiny or transparent
     */
    static int removeMatching(Document doc, Sheet sheet, Map<Element, Map<String, Declared>> text) {
        return removeMatching(doc, sheet, text, System::nanoTime);
    }

    /**
     * The same, reading the time from {@code nanoTime}.
     *
     * @throws HiddenContentUndecidedException
     *             when matching takes longer than {@link #MAX_MATCHING_TIME}. The
     *             document is not returned as if nothing in it were hidden.
     */
    static int removeMatching(Document doc, Sheet sheet, Map<Element, Map<String, Declared>> text, LongSupplier nanoTime) {
        if (sheet.hiding.isEmpty() && !sheet.hidesText) {
            return 0;
        }
        var matching = new CssSelector.Matching(nanoTime, MAX_MATCHING_TIME);
        List<Element> hidden = new ArrayList<>();
        int[] visited = new int[1];
        // Removed only at the end, so that every element keeps its place meanwhile.
        NodeTraversor.filter(new NodeFilter() {
            @Override
            public FilterResult head(Node node, int depth) {
                if (node.nameIs("head")) {
                    return FilterResult.SKIP_ENTIRELY;
                }
                if (node instanceof Element element && !(node instanceof Document)) {
                    if (visited[0]++ % ELEMENTS_PER_CLOCK_READ == 0) {
                        matching.checkTime();
                    }
                    if (sheet.hides(element, matching)) {
                        hidden.add(element.nameIs("html") ? doc.body() : element);
                        return FilterResult.SKIP_ENTIRELY;
                    }
                    if (sheet.hidesText) {
                        Map<String, Declared> declared = sheet.cascaded(element, matching);
                        if (!declared.isEmpty()) {
                            text.put(element, declared);
                        }
                    }
                }
                return FilterResult.CONTINUE;
            }

            @Override
            public FilterResult tail(Node node, int depth) {
                return FilterResult.CONTINUE;
            }
        }, doc);
        HtmlNodes.removeAll(hidden);
        return hidden.size();
    }

    /**
     * Reads every rule of a style block that applies on a screen in one forward
     * pass and hands them to {@code sheet}. Comments are skipped, at-statements
     * skipped to their {@code ;}, and at-blocks either entered or skipped whole
     * (nested braces counted) — see {@link #readAtRule}.
     */
    private static void readRules(String css, Sheet sheet) {
        int length = css.length();
        int i = 0;
        while (i < length) {
            char c = css.charAt(i);
            if (c == '/' && i + 1 < length && css.charAt(i + 1) == '*') {
                int end = css.indexOf("*/", i + 2);
                i = end < 0 ? length : end + 2;
            } else if (c == '@') {
                i = readAtRule(css, i, sheet);
            } else if (c == '}') {
                sheet.leave();
                i++;
            } else if (Character.isWhitespace(c) || c == ';') {
                i++;
            } else if (css.startsWith("<!--", i) || css.startsWith("-->", i)) {
                // Around the rules of older mail, and skipped by CSS.
                i += c == '<' ? 4 : 3;
            } else {
                i = readRule(css, i, sheet);
            }
        }
    }

    /**
     * Reads the at-rule starting at {@code start} and returns where the scan
     * continues: after the {@code ;} of an at-statement, after the whole of an
     * at-block that does not apply on a screen, and just inside one that does
     * ({@link #appliesOnScreen}). An entered block's rules are then read like
     * top-level ones, and its closing brace is skipped like a stray one, so nested
     * blocks cost no recursion and no second pass.
     */
    private static int readAtRule(String css, int start, Sheet sheet) {
        int length = css.length();
        int[] keywordEnd = new int[1];
        String keyword = readName(css, start + 1, keywordEnd);
        sheet.imports |= keyword.equals("import");
        int i = keywordEnd[0];
        while (i < length) {
            char c = css.charAt(i);
            if (c == '"' || c == '\'') {
                // @import "{"; - the brace is the string's, not a block's.
                i = HiddenContentFilter.skipString(css, i);
                continue;
            }
            if (c == '(') {
                i = skipParentheses(css, i);
                continue;
            }
            if (c == '\\') {
                i += 2;
                continue;
            }
            if (c == ';') {
                return i + 1;
            }
            if (c == '{') {
                String prelude = stripComments(css.substring(keywordEnd[0], i));
                if (appliesOnScreen(keyword, prelude)) {
                    sheet.enter(keyword);
                    return i + 1;
                }
                int close = skipBlock(css, i);
                if (keyword.equals("keyframes") || keyword.equals("-webkit-keyframes")) {
                    String name = keyframesName(prelude.strip());
                    sheet.keyframes.remove(name);
                    readKeyframes(name, inside(css, i, close), sheet);
                } else {
                    readKeyframesWithin(css, i, close, sheet);
                }
                return close;
            }
            if (c == '/' && i + 1 < length && css.charAt(i + 1) == '*') {
                int end = css.indexOf("*/", i + 2);
                i = end < 0 ? length : end + 2;
                continue;
            }
            i++;
        }
        return length;
    }

    private static String keyframesName(String prelude) {
        boolean quoted = !prelude.isEmpty() && (prelude.charAt(0) == '"' || prelude.charAt(0) == '\'');
        return quoted ? unescapedString(prelude.substring(1, Math.max(1, prelude.length() - 1))) : readName(prelude, 0, new int[1]);
    }

    /**
     * The {@code @keyframes} in a block that is skipped otherwise. It may apply, so
     * they are taken to exist, but do not replace others of the same name.
     */
    private static void readKeyframesWithin(String css, int from, int to, Sheet sheet) {
        Matcher keyframes = KEYFRAMES.matcher(css).region(from, to);
        while (keyframes.find()) {
            int open = css.indexOf('{', keyframes.end());
            if (open < 0 || open >= to) {
                return;
            }
            int close = Math.min(skipBlock(css, open), to);
            readKeyframes(keyframesName(stripComments(css.substring(keyframes.end(), open)).strip()), inside(css, open, close), sheet);
            keyframes.region(close, to);
        }
    }

    private static final Pattern KEYFRAMES = Pattern.compile("@(?:-webkit-)?keyframes(?![\\w-])", Pattern.CASE_INSENSITIVE);

    /** Of several with one name, the last one counts. */
    private static void readKeyframes(String name, String frames, Sheet sheet) {
        for (int open = frames.indexOf('{'); open >= 0; open = frames.indexOf('{', open)) {
            int close = skipBlock(frames, open);
            Map<String, String> declared = HiddenContentFilter.declarations(inside(frames, open, close));
            if (declared.keySet().stream().anyMatch(HiddenContentFilter.REVEALING::contains)) {
                sheet.keyframes.add(name);
                return;
            }
            open = close;
        }
    }

    /**
     * Whether the rules of an at-block apply on every screen, given its lower-cased
     * keyword and its prelude without comments. {@code @layer} only orders the
     * cascade, and {@code @supports} is taken to hold whatever it tests: assuming
     * so can only remove more than a browser would hide.
     */
    private static boolean appliesOnScreen(String keyword, String prelude) {
        return switch (keyword) {
            case "layer", "supports" -> true;
            case "media" -> prelude.isBlank() || splitTopLevel(prelude).stream().anyMatch(HiddenStylesheetRules::isScreenQuery);
            default -> false;
        };
    }

    /**
     * A media query that holds on any screen: {@code all} or {@code screen},
     * optionally after {@code only}, or {@code not} followed by any other type
     * ({@code not print}). A query with a feature in parentheses depends on the
     * viewport or the device and does not count, nor does one this reader cannot
     * parse. Words are read as identifiers, escapes decoded, so {@code scr\65 en}
     * is {@code screen} here as it is to a browser.
     */
    private static boolean isScreenQuery(String query) {
        List<String> words = new ArrayList<>(2);
        int[] end = new int[1];
        int i = 0;
        while (i < query.length()) {
            if (Character.isWhitespace(query.charAt(i))) {
                i++;
                continue;
            }
            String word = readName(query, i, end);
            // Not an identifier — a "(", an "and", a stray token — or one word more
            // than "only screen" has.
            if (end[0] == i || words.size() == 2) {
                return false;
            }
            words.add(word);
            i = end[0];
        }
        if (words.isEmpty()) {
            return false;
        }
        String type = words.getLast();
        boolean screen = type.equals("all") || type.equals("screen");
        return switch (words.size() == 2 ? words.getFirst() : "") {
            case "", "only" -> screen;
            case "not" -> !screen;
            default -> false;
        };
    }

    /**
     * Skips a brace-balanced block whose {@code {} is at {@code open}, comments
     * included.
     */
    private static int skipBlock(String css, int open) {
        int length = css.length();
        int depth = 0;
        int i = open;
        while (i < length) {
            char c = css.charAt(i);
            // A brace or comment opener inside a string, or escaped, is text. Counted,
            // content:"{" left the block open, and every rule after it was read as its
            // body and never indexed.
            if (c == '"' || c == '\'') {
                i = HiddenContentFilter.skipString(css, i);
                continue;
            }
            if (c == '\\') {
                i += 2;
                continue;
            }
            if (c == '(') {
                // A parenthesised part - url({), a function's arguments - is one token
                // to CSS, braces and all.
                i = skipParentheses(css, i);
                continue;
            }
            if (c == '/' && i + 1 < length && css.charAt(i + 1) == '*') {
                int end = css.indexOf("*/", i + 2);
                i = end < 0 ? length : end + 2;
                continue;
            }
            if (c == '{') {
                depth++;
            } else if (c == '}' && --depth == 0) {
                return i + 1;
            }
            i++;
        }
        return length;
    }

    /** What is between a block's braces; the last one can be missing. */
    private static String inside(String css, int open, int close) {
        int end = close == css.length() && css.charAt(close - 1) != '}' ? close : close - 1;
        return css.substring(open + 1, Math.max(open + 1, end));
    }

    /**
     * The index after the parenthesised part that opens at {@code open}, nested
     * parentheses, strings and escapes honoured; the end of {@code css} when it is
     * never closed, as in CSS.
     */
    static int skipParentheses(String css, int open) {
        int depth = 0;
        int i = open;
        while (i < css.length()) {
            char c = css.charAt(i);
            if (c == '"' || c == '\'') {
                i = HiddenContentFilter.skipString(css, i);
                continue;
            }
            if (c == '\\') {
                i += 2;
                continue;
            }
            if (c == '/' && i + 1 < css.length() && css.charAt(i + 1) == '*') {
                // A comment holds no parenthesis: var(--x, /* ) { */ red) is one call.
                int end = css.indexOf("*/", i + 2);
                i = end < 0 ? css.length() : end + 2;
                continue;
            }
            if (c == '(') {
                int url = HiddenContentFilter.unquotedUrlEnd(css, i);
                if (url >= 0) {
                    // An unquoted url( is one token: its "/*" is not a comment.
                    if (depth == 0) {
                        return url;
                    }
                    i = url;
                    continue;
                }
                depth++;
            } else if (c == ')' && --depth == 0) {
                return i + 1;
            }
            i++;
        }
        return css.length();
    }

    /**
     * Reads one {@code selectors { declarations }} rule from {@code start} and
     * returns the index after it. Each character is visited once: the selector runs
     * to the first {@code {}, the declarations to the first {@code }}.
     */
    private static int readRule(String css, int start, Sheet sheet) {
        int length = css.length();
        StringBuilder selectors = new StringBuilder();
        int i = start;
        while (i < length && css.charAt(i) != '{') {
            char c = css.charAt(i);
            if (c == '"' || c == '\'') {
                // An attribute value such as [title="{"]: its brace does not open the block.
                int end = HiddenContentFilter.skipString(css, i);
                selectors.append(css, i, end);
                i = end;
                continue;
            }
            if (c == '/' && i + 1 < length && css.charAt(i + 1) == '*') {
                int end = css.indexOf("*/", i + 2);
                i = end < 0 ? length : end + 2;
                continue;
            }
            if (c == '\\' && i + 1 < length) {
                // An escaped brace or quote is part of a name.
                selectors.append(c).append(css.charAt(i + 1));
                i += 2;
                continue;
            }
            if (c == '}') {
                // A stray close brace: what came before it was not a selector.
                selectors.setLength(0);
            } else {
                selectors.append(c);
            }
            i++;
        }
        if (i >= length) {
            return length;
        }
        int close = skipBlock(css, i);
        String body = inside(css, i, close);
        // declarations() removes the comments itself, outside strings.
        Set<String> important = new HashSet<>();
        sheet.add(selectors.toString(), HiddenContentFilter.declarations(body, important), important);
        return close;
    }

    /**
     * Which kinds of element a rule hides. The ways other than {@code display},
     * {@code visibility} and {@code mso-hide} are often only where an animation
     * starts, so they do not count beside one.
     */
    private static Set<String> hiddenKinds(Map<String, String> declarations, Keyframes keyframes) {
        if ("none".equals(declarations.get("display")) || "hidden".equals(declarations.get("visibility"))
                || "all".equals(declarations.get("mso-hide"))) {
            return HiddenContentFilter.DISPLAY_KINDS;
        }
        if (HiddenContentFilter.animates(declarations, keyframes) || HiddenContentFilter.changesGradually(declarations)) {
            return Set.of();
        }
        if (declarations.containsKey("display")) {
            return HiddenContentFilter.hidesElement(declarations, keyframes) ? HiddenContentFilter.DISPLAY_KINDS : Set.of();
        }
        return HiddenContentFilter.DISPLAY_KINDS.stream().filter(kind -> {
            Map<String, String> asKind = new HashMap<>(declarations);
            asKind.put("display", kind);
            return HiddenContentFilter.hidesElement(asKind, keyframes);
        }).collect(Collectors.toSet());
    }

    /**
     * The {@link #TEXT_PROPERTIES} of a rule. A tiny or transparent value does not
     * count beside an animation, and one that shows text not in {@code @supports},
     * which may not hold.
     */
    private static Map<String, Declared> textDeclarations(Map<String, String> declarations, Set<String> important, boolean supports,
                                                          Keyframes keyframes) {
        Map<String, String> read = new HashMap<>(declarations);
        String background = declarations.get("background");
        if (background != null) {
            read.putIfAbsent("background-image", background);
            read.putIfAbsent("background-clip", HiddenContentFilter.clipOf(background));
        }
        boolean animates = HiddenContentFilter.animates(declarations, keyframes);
        Map<String, Declared> text = new HashMap<>();
        read.forEach((property, value) -> {
            boolean dropped = HiddenContentFilter.hidesText(property, value) ? animates : supports;
            if (TEXT_PROPERTIES.contains(property) && !dropped) {
                boolean first = important.contains(property) || !declarations.containsKey(property) && important.contains("background");
                text.put(property, new Declared(value, first));
            }
        });
        return text;
    }

    private static String stripComments(String css) {
        if (!css.contains("/*")) {
            return css;
        }
        StringBuilder out = new StringBuilder(css.length());
        int i = 0;
        while (i < css.length()) {
            int open = css.indexOf("/*", i);
            if (open < 0) {
                out.append(css, i, css.length());
                break;
            }
            out.append(css, i, open);
            int end = css.indexOf("*/", open + 2);
            i = end < 0 ? css.length() : end + 2;
        }
        return out.toString();
    }

    /**
     * Splits a list on the commas outside parentheses, brackets and strings that
     * are not escaped.
     */
    static List<String> splitTopLevel(String selectors) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        int from = 0;
        for (int i = 0; i < selectors.length(); i++) {
            char c = selectors.charAt(i);
            if (c == '\\') {
                i++;
                continue;
            }
            if (c == '"' || c == '\'') {
                i = HiddenContentFilter.skipString(selectors, i) - 1;
                continue;
            }
            if (c == '(' || c == '[') {
                depth++;
            } else if ((c == ')' || c == ']') && depth > 0) {
                depth--;
            } else if (c == ',' && depth == 0) {
                parts.add(selectors.substring(from, i));
                from = i + 1;
            }
        }
        parts.add(selectors.substring(from));
        return parts;
    }

    /**
     * A CSS identifier from {@code from}, lower-cased, with escapes decoded
     * ({@code \61} is {@code a}) so an escaped class name cannot slip past.
     */
    static String readName(String text, int from, int[] end) {
        StringBuilder name = new StringBuilder();
        int i = from;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '\\' && i + 1 < text.length()) {
                int j = i + 1;
                int hexEnd = j;
                while (hexEnd < text.length() && hexEnd - j < 6 && Character.digit(text.charAt(hexEnd), 16) >= 0) {
                    hexEnd++;
                }
                if (hexEnd > j) {
                    int codePoint = Integer.parseInt(text.substring(j, hexEnd), 16);
                    if (Character.isValidCodePoint(codePoint) && codePoint != 0) {
                        name.appendCodePoint(codePoint);
                    }
                    i = hexEnd < text.length() && Character.isWhitespace(text.charAt(hexEnd)) ? hexEnd + 1 : hexEnd;
                } else {
                    name.append(text.charAt(j));
                    i = j + 1;
                }
            } else if (Character.isLetterOrDigit(c) || c == '-' || c == '_' || c > 0x7F) {
                name.append(c);
                i++;
            } else {
                break;
            }
        }
        end[0] = i;
        return name.toString().toLowerCase(Locale.ROOT);
    }

    /**
     * The text of a CSS string without its quotes, escapes decoded, lower-cased.
     */
    static String unescapedString(String text) {
        StringBuilder out = new StringBuilder();
        int[] end = new int[1];
        int i = 0;
        while (i < text.length()) {
            if (text.charAt(i) == '\\') {
                // One escape and the name characters after it.
                out.append(readName(text, i, end));
                i = Math.max(end[0], i + 1);
            } else {
                out.append(text.charAt(i++));
            }
        }
        return out.toString().toLowerCase(Locale.ROOT);
    }
}
