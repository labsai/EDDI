/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.attachments;

import ai.labs.eddi.utils.UnicodeText;

import java.util.Collection;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The model-facing grammar for naming a file, or a part of one, of the
 * conversation's {@link ConversationListing}.
 * <p>
 * A model writes {@code report.pdf}, {@code report.pdf#u3} (unit 3),
 * {@code report.pdf#u3.1} (a sub-unit) or {@code report.pdf#p4-9} (pages 4 to
 * 9). It may also write the 1-based number of a listing entry instead of its
 * name; {@link #parse} leaves that number in {@link Parsed#name()} for the
 * resolver to try after the names.
 * <p>
 * Rules, in order:
 * <ol>
 * <li>Text equal to a known name is that name, with no part — so a file called
 * {@code a#u3.pdf}, or even {@code report#u3}, is found by its name.</li>
 * <li>Otherwise the text is split at its <em>last</em> {@code #}. The suffix
 * must be {@code u<n>(.<n>)*} or {@code p<from>-<to>}; anything else, and text
 * without a {@code #}, is a name as a whole.</li>
 * </ol>
 * Parsing is purely syntactic: whether a unit exists, or a page range is inside
 * the document, is decided by whoever resolves the part.
 *
 * @since 6.7.0
 */
public final class SelectorText {

    // Possessive, so a long run of parts is matched in a loop, not by recursion.
    private static final Pattern UNIT = Pattern.compile("u[0-9]++(?:\\.[0-9]++)*+");
    private static final Pattern PAGES = Pattern.compile("p([0-9]+-[0-9]+)");

    private SelectorText() {
    }

    /**
     * A part name in today's spelling: a single page named {@code p.7–7}, as names
     * were written before 6.8.0 settled on {@code p.7}, becomes
     * {@code report.pdf — p.7} (or {@code report.pdf — u2, p.7}). A model still
     * holding the old name from an earlier turn's history then names the same part.
     * Any other text is returned unchanged.
     */
    public static String currentSpelling(String name) {
        if (name == null) {
            return null;
        }
        int dash = name.lastIndexOf('–');
        int p = name.lastIndexOf("p.");
        if (dash < 0 || p < 0 || p > dash || !name.contains(" — ")) {
            return name;
        }
        String from = name.substring(p + 2, dash);
        String to = name.substring(dash + 1);
        boolean marked = name.startsWith(" — ", p - 3) || name.startsWith(", ", p - 2);
        if (!marked || from.isEmpty() || from.length() > 9 || !from.equals(to) || !from.chars().allMatch(Character::isDigit)) {
            return name;
        }
        return name.substring(0, p + 2) + from;
    }

    /**
     * A parsed name.
     *
     * @param name
     *            the file name (or a listing number), never {@code null}
     * @param unit
     *            the unit label, e.g. {@code u3.1}, or {@code null}
     * @param pages
     *            the page range, e.g. {@code 4-9}, or {@code null}
     */
    public record Parsed(String name, String unit, String pages) {

        /** Whether the text named a part of a file rather than the whole file. */
        public boolean hasPart() {
            return unit != null || pages != null;
        }
    }

    /**
     * Parses what a model wrote.
     *
     * @param text
     *            the model's text; surrounding whitespace is ignored, {@code null}
     *            is read as empty
     * @param knownNames
     *            the display names of the listing, which win over the grammar (may
     *            be {@code null})
     */
    public static Parsed parse(String text, Collection<String> knownNames) {
        // A name written the other way Unicode allows is the same name.
        String trimmed = UnicodeText.asKnown(knownNames, text == null ? "" : text.strip());
        if (knownNames != null && knownNames.contains(trimmed)) {
            return new Parsed(trimmed, null, null);
        }
        String current = UnicodeText.asKnown(knownNames, currentSpelling(trimmed));
        if (knownNames != null && !current.equals(trimmed) && knownNames.contains(current)) {
            return new Parsed(current, null, null);
        }
        int hash = trimmed.lastIndexOf('#');
        if (hash <= 0 || hash == trimmed.length() - 1) {
            return new Parsed(trimmed, null, null);
        }
        String name = UnicodeText.asKnown(knownNames, trimmed.substring(0, hash));
        String suffix = trimmed.substring(hash + 1);
        if (UNIT.matcher(suffix).matches()) {
            return new Parsed(name, suffix, null);
        }
        Matcher pages = PAGES.matcher(suffix);
        if (pages.matches()) {
            return new Parsed(name, null, pages.group(1));
        }
        return new Parsed(trimmed, null, null);
    }
}
