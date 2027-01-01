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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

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
 * treated as hidden, and a document that takes more work than {@link HtmlWork}
 * allows is refused, not passed on unread.</li>
 * </ul>
 * An element is hidden when any rule that matches it hides it, whatever another
 * rule says. {@code display}, the font size and the colour follow the cascade:
 * two versions of one content are often switched by {@code display}, and
 * wrappers with a zero font size are common and their children set their own.
 * <p>
 * Rules inside an at-block that holds on every screen are read as if written at
 * the top level, however deeply such blocks nest: {@code @layer},
 * {@code @supports} with a condition that holds ({@link CssSupports}), and
 * {@code @media} with no query or a query of type {@code all} or {@code screen}
 * ({@code only} allowed) or {@code not} another type. Otherwise a hiding rule
 * wrapped in {@code @media screen} would hide text from every reader and still
 * reach the model. Rules inside every other at-block are skipped: a media query
 * with a feature such as {@code (max-width:600px)} depends on the viewport, and
 * responsive mail hides one copy of its content there and the other copy
 * everywhere else, so applying it would remove both; {@code print} is not what
 * a reader sees; and {@code @font-face} or {@code @keyframes} hold no
 * selectors. When it is not known whether an {@code @supports} condition holds,
 * what its rules hide is hidden, and nothing they say shows anything
 * ({@link #hidingOnly}). A feature query that holds everywhere, such as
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

    /** What the rules can say about an element that they do not hide. */
    private static final Set<String> TEXT_PROPERTIES = Set.of("font-size", "color", "-webkit-text-fill-color", "background-image",
            "background-color", "background-clip", "background-size", "background-repeat", "background-position-x",
            "background-position-y", "display", "position", "float", "min-height", "min-width");

    /** Selectors of what every text of a document is in. */
    private static final Set<String> ROOTS = Set.of(":root", "html", "body", "*");

    /** Before the name of a property: declared in a block that may not apply. */
    static final String DOUBTFUL = "?";

    private HiddenStylesheetRules() {
    }

    /**
     * A value the rules give a property of one element; {@code others} are more
     * that may be set instead, for a {@link #DOUBTFUL} one.
     */
    record Declared(String value, boolean important, boolean hides, long cost, List<Declared> others) {
        Declared(String property, String value, boolean important) {
            this(value, important, property.equals("display") ? value.equals("none") : HiddenContentFilter.hidesText(property, value),
                    value.length() / 4 + 10 * value.chars().filter(c -> c == ' ' || c == ',').count(), List.of());
        }

        private Declared with(List<Declared> more) {
            return new Declared(value, important, hides, cost, more);
        }

        private Declared hiding(String other) {
            return new Declared(other, important, true, cost, List.of());
        }
    }

    /**
     * What the last frame of each {@code @keyframes} of a document sets;
     * {@code complete} is false when there can be others.
     */
    record Keyframes(Map<String, Map<String, String>> lastFrames, boolean complete) {
    }

    /**
     * One selector of a rule that hides, and which
     * {@linkplain HiddenContentFilter#DISPLAY_KINDS kinds} of element it hides: a
     * vertical margin, for one, does not move an inline element. {@code byDisplay}
     * says that {@code display:none} is all that hides it, {@code minimums} are
     * those that show it again as long as nothing else sets them.
     */
    private record HidingRule(CssSelector selector, Set<String> displayKinds, boolean byDisplay, Set<String> minimums) implements Rule {
    }

    /**
     * One selector of a rule that sets {@link #TEXT_PROPERTIES}; {@code layer} is
     * the {@code @layer} it is in, 0 for none, and {@code order} its place among
     * all rules.
     */
    private record TextRule(CssSelector selector, Map<String, Declared> declarations, int layer, int order) implements Rule {

        /** Whether its {@code property} wins over that of {@code other}. */
        boolean beats(TextRule other, String property) {
            return beats(property, other, property);
        }

        boolean beats(String property, TextRule other, String otherProperty) {
            boolean important = declarations.get(property).important();
            if (important != other.declarations.get(otherProperty).important()) {
                return important;
            }
            if (layer != other.layer || layer == Sheet.MANY_LAYERS) {
                if (layer == 0 || other.layer == 0) {
                    // Outside a layer wins, unless the declarations are important.
                    return (layer != 0) == important;
                }
                // Which layer is the stronger one is not worked out: what hides stands.
                boolean hides = declarations.get(property).hides();
                if (hides != other.declarations.get(otherProperty).hides()) {
                    return hides;
                }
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
                candidates.add(byId.getOrDefault(matching.id(element), List.of()));
            }
            for (String name : byClass.isEmpty() ? Set.<String>of() : matching.classes(element)) {
                candidates.add(byClass.getOrDefault(name, List.of()));
            }
            return candidates;
        }
    }

    /** The layer around an at-block, and whether what is there applies. */
    private record Block(int layer, boolean certain) {
    }

    /** A {@link TextRule} whose selectors are read only when they are needed. */
    private record Unread(String selectors, Map<String, Declared> declarations, int layer, int order) {
    }

    /** What the style blocks of one document say. */
    static final class Sheet {
        /**
         * The layer of whatever is in none of the first layers. It can be several, so
         * its rules are compared like those of different layers.
         */
        private static final int MANY_LAYERS = 64;

        private final Index<HidingRule> hiding = new Index<>();
        private final Index<TextRule> text = new Index<>();
        private final List<Unread> textRules = new ArrayList<>();
        /** Whether what a hiding rule does depends on the element's display. */
        private boolean dependsOnDisplay;
        /** Whether a rule or an inline style makes text tiny or transparent. */
        private boolean hidesText;
        private final Map<String, Map<String, String>> keyframes = new HashMap<>();
        private final CssColours colours = new CssColours();
        private boolean imports;
        /** Per at-block that is open, what holds around it. */
        private final Deque<Block> blocks = new ArrayDeque<>();
        /** Each layer by the one around it and its name. */
        private final Map<String, Integer> layers = new HashMap<>();
        private int layer;
        /** Whether the rules read now apply, as opposed to may apply. */
        private boolean certain = true;
        private int order;
        /** Whether class names and ids are compared without case. */
        private final boolean quirks;

        private Sheet(boolean quirks) {
            this.quirks = quirks;
        }

        CssColours colours() {
            return colours;
        }

        /** {@code remote} says that other style sheets can hold more of them. */
        Keyframes keyframes(boolean remote) {
            return new Keyframes(keyframes, !remote);
        }

        boolean imports() {
            return imports;
        }

        private void enter(String keyword, String prelude, boolean applies) {
            blocks.push(new Block(layer, certain));
            certain &= applies;
            if (keyword.equals("layer")) {
                String name = prelude.strip();
                // One without a name is a layer of its own.
                for (String part : name.isEmpty() ? new String[]{"#" + layers.size()} : name.split("\\.")) {
                    String key = layer + " " + part;
                    if (layers.size() < MANY_LAYERS - 1) {
                        layers.putIfAbsent(key, layers.size() + 1);
                    }
                    layer = layers.getOrDefault(key, MANY_LAYERS);
                }
            }
        }

        /** At a closing brace, which can also be a stray one. */
        private void leave() {
            if (!blocks.isEmpty()) {
                Block around = blocks.pop();
                layer = around.layer();
                certain = around.certain();
            }
        }

        private void addKeyframes(String name, Map<String, String> lastFrame) {
            Map<String, String> known = keyframes.get(name);
            if (!certain) {
                // Whichever counts, it does not show anything for certain.
                keyframes.put(name, new HashMap<>());
            } else if (layer != 0 && known != null) {
                // Which of the two counts is not worked out.
                known.entrySet().retainAll(lastFrame.entrySet());
            } else {
                keyframes.put(name, lastFrame);
            }
        }

        private void add(String selectors, Map<String, String> declarations, Set<String> important) {
            order++;
            CssColours.within(declarations);
            colours.define(declarations,
                    certain && Arrays.stream(selectors.split(",")).map(HiddenContentFilter::normalised).anyMatch(ROOTS::contains));
            Map<String, Declared> all = textDeclarations(declarations, important);
            Map<String, Declared> text = new HashMap<>(certain ? all : hidingOnly(all));
            unsure(declarations).forEach((property, declared) -> text.merge(property, declared, (known, more) -> more.with(List.of(known))));
            Set<String> always = hiddenKinds(declarations);
            Set<String> hidden = always;
            Map<String, String> without = declarations;
            Set<String> minimums = HiddenContentFilter.MINIMUMS.stream()
                    .filter(property -> HiddenContentFilter.holdsText(declarations.get(property))
                            || HiddenContentFilter.isPartOfWindow(declarations.get(property)))
                    .collect(Collectors.toSet());
            if (!minimums.isEmpty()) {
                without = new HashMap<>(declarations);
                without.keySet().removeAll(minimums);
                hidden = hiddenKinds(without);
            }
            if (!text.isEmpty()) {
                textRules.add(new Unread(selectors, text, layer, order));
                hidesText = hidesText || text.keySet().stream().anyMatch(property -> property.contains("color") || property.contains("background"))
                        || text.entrySet().stream().anyMatch(e -> !e.getKey().equals("display") && e.getValue().hides());
            }
            if (hidden.isEmpty()) {
                return;
            }
            boolean byDisplay = hidesByDisplayOnly(without);
            dependsOnDisplay |= byDisplay || hidden.size() < HiddenContentFilter.DISPLAY_KINDS.size();
            for (CssSelector selector : CssSelector.readList(selectors, quirks)) {
                if (!selector.isUsable()) {
                    continue;
                }
                if (!always.isEmpty()) {
                    hiding.add(new HidingRule(selector, always, byDisplay, Set.of()));
                }
                if (!always.equals(hidden)) {
                    hiding.add(new HidingRule(selector, hidden, false, minimums));
                }
            }
        }

        private void finish() {
            if (!hidesText && !dependsOnDisplay) {
                return;
            }
            for (Unread rule : textRules) {
                CssSelector.readList(rule.selectors(), quirks).stream().filter(CssSelector::isUsable)
                        .forEach(selector -> text.add(new TextRule(selector, rule.declarations(), rule.layer(), rule.order())));
            }
        }

        private boolean hides(Element element, CssSelector.Matching matching) {
            List<List<HidingRule>> candidates = hiding.candidates(element, matching);
            if (candidates.stream().mapToInt(List::size).sum() > MAX_CANDIDATES) {
                return true;
            }
            // Read once per element, and only when a matching rule asks for it.
            String kind = null;
            Boolean displayed = null;
            Map<String, Declared> declared = null;
            Set<String> kept = null;
            for (List<HidingRule> rules : candidates) {
                for (HidingRule rule : rules) {
                    matching.tick();
                    if (kind != null && !rule.displayKinds().contains(kind) || !rule.selector().matches(element, matching)) {
                        continue;
                    }
                    boolean plain = !rule.byDisplay() && rule.minimums().isEmpty()
                            && rule.displayKinds().containsAll(HiddenContentFilter.DISPLAY_KINDS);
                    declared = declared == null && !plain ? cascaded(element, matching) : declared;
                    if (rule.byDisplay()) {
                        displayed = displayed == null ? HiddenContentFilter.isDisplayed(element, declared) : displayed;
                        if (displayed) {
                            continue;
                        }
                    }
                    if (!rule.minimums().isEmpty()) {
                        kept = kept == null ? HiddenContentFilter.keptMinimums(element, declared) : kept;
                        if (kept.containsAll(rule.minimums())) {
                            continue;
                        }
                    }
                    if (rule.displayKinds().containsAll(HiddenContentFilter.DISPLAY_KINDS)) {
                        return true;
                    }
                    if (kind == null) {
                        if (HiddenContentFilter.isKindDoubtful(element, declared)) {
                            return true;
                        }
                        kind = HiddenContentFilter.displayKind(element, declared);
                    }
                    if (rule.displayKinds().contains(kind)) {
                        return true;
                    }
                }
            }
            return false;
        }

        /** The {@link #TEXT_PROPERTIES} the rules give {@code element}. */
        private Map<String, Declared> cascaded(Element element, CssSelector.Matching matching) {
            // Per layer first: across layers what hides counts more than the selector.
            Map<String, Map<Integer, TextRule>> perLayer = new HashMap<>();
            Map<String, List<TextRule>> doubtful = new HashMap<>();
            for (List<TextRule> rules : text.candidates(element, matching)) {
                for (TextRule rule : rules) {
                    if (rule.selector().matches(element, matching)) {
                        matching.tick(4L * rule.declarations().size());
                        rule.declarations().keySet().forEach(property -> {
                            if (property.startsWith(DOUBTFUL)) {
                                doubtful.computeIfAbsent(property.substring(DOUBTFUL.length()), p -> new ArrayList<>()).add(rule);
                                return;
                            }
                            // What is in MANY_LAYERS can be in different ones.
                            perLayer.computeIfAbsent(property, p -> new HashMap<>())
                                    .merge(rule.layer() == MANY_LAYERS ? -rule.order() : rule.layer(), rule, (a, b) -> b.beats(a, property) ? b : a);
                        });
                    }
                }
            }
            Map<String, Declared> values = new HashMap<>();
            Map<String, TextRule> strongest = new HashMap<>();
            perLayer.forEach((property, winners) -> {
                TextRule winner = winners.values().stream().reduce((a, b) -> b.beats(a, property) ? b : a).orElseThrow();
                strongest.put(property, winner);
                values.put(property, winner.declarations().get(property));
                // Every element it is given reads it again.
                matching.tick(winners.size() + winner.declarations().get(property).cost());
                if (winner.layer() != 0 && !HiddenContentFilter.PLACING.contains(property)) {
                    // Which layer wins is not worked out, so each may.
                    winners.values().stream().filter(rule -> rule != winner && rule.layer() != 0
                            && rule.declarations().get(property).important() == winner.declarations().get(property).important())
                            .forEach(rule -> addMaybe(values, property, rule.declarations().get(property), matching));
                }
            });
            doubtful.forEach((property, rules) -> {
                TextRule certain = strongest.get(property);
                for (TextRule rule : rules) {
                    matching.tick(1);
                    if (certain == null || !certain.beats(property, rule, DOUBTFUL + property)) {
                        addMaybe(values, property, rule.declarations().get(DOUBTFUL + property), matching);
                    }
                }
            });
            return values;
        }

        /** One more value a property may have, each kept once per priority. */
        private static void addMaybe(Map<String, Declared> values, String property, Declared declared, CssSelector.Matching matching) {
            declared.others().forEach(other -> addMaybe(values, property, other, matching));
            addOne(values, property, declared.with(List.of()), matching);
        }

        private static void addOne(Map<String, Declared> values, String property, Declared declared, CssSelector.Matching matching) {
            Declared known = values.get(DOUBTFUL + property);
            // Compared with each value that is there.
            matching.tick(known == null ? 0 : (1L + known.others().size()) * (1 + declared.value().length() / 32));
            if (known == null) {
                values.put(DOUBTFUL + property, declared);
            } else if (Stream.concat(Stream.of(known), known.others().stream())
                    .noneMatch(other -> other.important() == declared.important() && other.value().equals(declared.value()))) {
                List<Declared> others = new ArrayList<>(known.others());
                others.add(declared);
                values.put(DOUBTFUL + property, known.with(others));
            } else {
                return;
            }
            matching.tick(declared.cost());
        }
    }

    /** Reads the style blocks of {@code doc}. */
    static Sheet read(Document doc) {
        Sheet sheet = new Sheet(doc.quirksMode() == Document.QuirksMode.quirks);
        for (Element style : doc.select("style")) {
            sheet.colours.read(style.data());
            readRules(style.data(), sheet);
            while (!sheet.blocks.isEmpty()) {
                // Closed at the end of the style block, as in CSS.
                sheet.leave();
            }
        }
        for (Element styled : doc.select("[style]")) {
            String style = styled.attr("style");
            sheet.colours.read(style);
            if (style.contains("--") || style.indexOf('\\') >= 0 || HiddenContentFilter.normalised(style).contains("scheme")) {
                sheet.colours.define(HiddenContentFilter.declarations(style), ROOTS.contains(styled.normalName()));
            }
        }
        if (doc.select("meta[name=color-scheme]").stream()
                .anyMatch(meta -> CssColours.isDark(HiddenContentFilter.normalised(meta.attr("content"))))) {
            sheet.colours.useDark();
        }
        // A rule can show what an inline style around it, or an attribute, hides, and
        // the
        // reverse.
        sheet.hidesText |= !sheet.textRules.isEmpty() && (!doc.select("[hidden]").isEmpty() || doc.select("[style]").stream().anyMatch(element -> {
            Map<String, String> style = HiddenContentFilter.declarations(element.attr("style"));
            return style.entrySet().stream().anyMatch(e -> HiddenContentFilter.hidesText(e.getKey(), e.getValue()))
                    || HiddenContentFilter.dependsOnDisplay(element, style);
        }));
        sheet.finish();
        return sheet;
    }

    /**
     * Removes the elements the rules hide.
     *
     * @param text
     *            receives, per element left, what the rules say about its text;
     *            stays empty when nothing makes text tiny or transparent
     * @throws HiddenContentUndecidedException
     *             when matching takes more than is left of {@code work}. The
     *             document is not returned as if nothing in it were hidden.
     */
    static int removeMatching(Document doc, Sheet sheet, Map<Element, Map<String, Declared>> text, HtmlWork work) {
        if (sheet.hiding.isEmpty() && !sheet.hidesText) {
            return 0;
        }
        var matching = new CssSelector.Matching(work, sheet.quirks);
        List<Element> hidden = new ArrayList<>();
        // Removed only at the end, so that every element keeps its place meanwhile.
        NodeTraversor.filter(new NodeFilter() {
            @Override
            public FilterResult head(Node node, int depth) {
                if (node.nameIs("head")) {
                    return FilterResult.SKIP_ENTIRELY;
                }
                if (node instanceof Element element && !(node instanceof Document)) {
                    matching.tick();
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
                String written = css.substring(keywordEnd[0], i);
                String prelude = stripComments(written);
                Boolean applies = keyword.equals("supports") ? CssSupports.holds(written) : Boolean.valueOf(appliesOnScreen(keyword, prelude));
                if (!Boolean.FALSE.equals(applies)) {
                    sheet.enter(keyword, prelude, applies != null);
                    return i + 1;
                }
                int close = skipBlock(css, i);
                if (keyword.equals("keyframes") || keyword.equals("-webkit-keyframes")) {
                    // Those inside a block that does not apply are not read.
                    String name = HiddenContentFilter.unescaped(prelude.strip());
                    sheet.addKeyframes(name.replace("\"", "").replace("'", ""), lastFrame(inside(css, i, close)));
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

    /** What an animation has set at its end; in a frame no priority counts. */
    private static Map<String, String> lastFrame(String frames) {
        Map<String, String> last = new HashMap<>();
        int from = 0;
        for (int open = frames.indexOf('{'); open >= 0; open = frames.indexOf('{', from)) {
            int close = skipBlock(frames, open);
            for (String at : stripComments(frames.substring(from, open)).split(",")) {
                String place = HiddenContentFilter.normalised(at);
                if (place.equals("to") || place.equals("100%")) {
                    Set<String> important = new HashSet<>();
                    Map<String, String> declared = HiddenContentFilter.declarations(inside(frames, open, close), important);
                    declared.keySet().removeIf(property -> important.contains(property) || !CssProperties.isKnown(property));
                    last.putAll(declared);
                    break;
                }
            }
            from = close;
        }
        return last;
    }

    /**
     * Whether the rules of an at-block apply on every screen, given its lower-cased
     * keyword and its prelude without comments. {@code @layer} only orders the
     * cascade.
     */
    private static boolean appliesOnScreen(String keyword, String prelude) {
        return switch (keyword) {
            case "layer" -> true;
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

    /** Which kinds of element a rule hides. */
    private static Set<String> hiddenKinds(Map<String, String> declarations) {
        if ("none".equals(declarations.get("display")) || "hidden".equals(declarations.get("visibility"))
                || "all".equals(declarations.get("mso-hide"))) {
            return HiddenContentFilter.DISPLAY_KINDS;
        }
        if (declarations.containsKey("display")) {
            return HiddenContentFilter.hidesElement(declarations) ? HiddenContentFilter.DISPLAY_KINDS : Set.of();
        }
        return HiddenContentFilter.DISPLAY_KINDS.stream().filter(kind -> {
            Map<String, String> asKind = new HashMap<>(declarations);
            asKind.put("display", kind);
            return HiddenContentFilter.hidesElement(asKind);
        }).collect(Collectors.toSet());
    }

    /** Whether {@code display:none} is the only thing in a rule that hides. */
    private static boolean hidesByDisplayOnly(Map<String, String> declarations) {
        Map<String, String> others = new HashMap<>(declarations);
        return "none".equals(others.remove("display")) && hiddenKinds(others).isEmpty();
    }

    /** The {@link #TEXT_PROPERTIES} of a rule. */
    private static Map<String, Declared> textDeclarations(Map<String, String> declarations, Set<String> important) {
        Map<String, String> read = new HashMap<>(declarations);
        String background = declarations.get("background");
        if (background != null) {
            read.putIfAbsent("background-image", background);
            read.putIfAbsent("background-clip", HiddenContentFilter.clipOf(background));
            read.putIfAbsent("background-size", HiddenContentFilter.backgroundPart(background, "background-size"));
            read.putIfAbsent("background-repeat", HiddenContentFilter.backgroundPart(background, "background-repeat"));
            read.putIfAbsent("background-position", HiddenContentFilter.backgroundPart(background, "background-position"));
            read.putIfAbsent("background-color", HiddenContentFilter.namesColour(background) ? background : "transparent");
        }
        String position = read.get("background-position");
        if (position != null) {
            read.putIfAbsent("background-position-x", HiddenContentFilter.positionPart(position, 0));
            read.putIfAbsent("background-position-y", HiddenContentFilter.positionPart(position, 1));
        }
        if (declarations.containsKey("all")) {
            HiddenContentFilter.MINIMUMS.forEach(property -> read.putIfAbsent(property, declarations.get("all")));
        }
        Map<String, Declared> text = new HashMap<>();
        read.forEach((property, value) -> {
            if (TEXT_PROPERTIES.contains(property)) {
                boolean first = important.contains(property) || !declarations.containsKey(property) && important
                        .contains(property.startsWith("background-position-") && declarations.containsKey("background-position")
                                ? "background-position"
                                : "background");
                text.put(property, new Declared(property, value, first));
            }
        });
        return text;
    }

    /**
     * What may count although another declaration was taken: an important
     * background of which it is not clear that a browser accepts it.
     */
    static Map<String, Declared> unsure(Map<String, String> declarations) {
        Map<String, String> unsure = new HashMap<>();
        declarations.forEach((property, value) -> {
            if (property.startsWith(DOUBTFUL)) {
                unsure.put(property.substring(DOUBTFUL.length()), value);
            }
        });
        if (HiddenContentFilter.namesColour(unsure.getOrDefault("background", "none"))) {
            unsure.remove("background-color", "transparent");
        }
        return unsure.isEmpty() ? Map.of() : hidingOnly(textDeclarations(unsure, unsure.keySet()));
    }

    /**
     * What is left of the declarations of a block that may not apply. One that
     * hides stays, one that can only show is dropped. One that depends on the
     * parents, or on the element's other declarations, is kept under a name of its
     * own ({@link #DOUBTFUL}): the text shows when it does with it and without it.
     */
    private static Map<String, Declared> hidingOnly(Map<String, Declared> text) {
        Map<String, Declared> hiding = new HashMap<>();
        text.forEach((property, declared) -> {
            String value = declared.value();
            switch (property) {
                case "display", "position", "float" -> {
                    hiding.put(DOUBTFUL + property, declared.hiding(value));
                    if (property.equals("display") && (value.equals("none") || value.startsWith("revert"))) {
                        hiding.put(property, declared.hiding("none"));
                    }
                }
                case "font-size", "color", "-webkit-text-fill-color" -> {
                    if (HiddenContentFilter.hidesAnywhere(property, value)) {
                        hiding.put(property, declared.hiding(property.equals("font-size") ? "0" : "transparent"));
                    } else if (!property.equals("font-size") || !HiddenContentFilter.showsAnywhere(property, value)) {
                        hiding.put(DOUBTFUL + property, declared.hiding(value));
                    }
                }
                case "background-color" -> hiding.put(DOUBTFUL + property, declared.hiding(value));
                case "min-height", "min-width" -> {
                    if (declared.hides()) {
                        hiding.put(DOUBTFUL + property, declared);
                    }
                }
                default -> {
                    String worst = HiddenContentFilter.takesPictureAway(property, value);
                    if (worst != null) {
                        hiding.put(DOUBTFUL + property, declared.hiding(worst));
                    }
                }
            }
        });
        return hiding;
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
        return readIdentifier(text, from, end).toLowerCase(Locale.ROOT);
    }

    /** The same as written. */
    static String readIdentifier(String text, int from, int[] end) {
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
        return name.toString();
    }

    /** The text of a CSS string without its quotes, escapes decoded. */
    static String unescapedString(String text) {
        StringBuilder out = new StringBuilder();
        int[] end = new int[1];
        int i = 0;
        while (i < text.length()) {
            if (text.charAt(i) == '\\') {
                // One escape and the name characters after it.
                out.append(readIdentifier(text, i, end));
                i = Math.max(end[0], i + 1);
            } else {
                out.append(text.charAt(i++));
            }
        }
        return out.toString();
    }
}
