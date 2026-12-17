/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library;

import ai.labs.eddi.engine.attachments.LibraryMeta;

import java.text.Normalizer;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The owner-qualified name of a library document, as every listing shows it and
 * every tool accepts it: {@code mine/<slug>} in the caller's personal library,
 * {@code team:<path>/<slug>} in a team's (WP-5b).
 * <p>
 * A qualified name says whose library is meant, so a document in one library
 * can never be taken for one in another of the same title ("no squatting"). The
 * name is resolved only against the caller's own libraries: {@code mine/} is
 * always the caller's, never another user's.
 *
 * @param kind
 *            whose library
 * @param team
 *            the team path for {@link Kind#TEAM}, else {@code null}
 * @param slug
 *            the document's slug in that library
 * @since 6.8.0
 */
public record QualifiedName(Kind kind, String team, String slug) {

    /** Whose library a name points into. */
    public enum Kind {
        /** The caller's personal library. */
        MINE,
        /** A team library. */
        TEAM
    }

    /** Prefix of a personal document's name. */
    public static final String MINE_PREFIX = "mine/";
    /** Prefix of a team document's name. */
    public static final String TEAM_PREFIX = "team:";
    /** The slug of a title that has no letter or digit a slug can keep. */
    public static final String FALLBACK_SLUG = "document";

    private static final Pattern SLUG = Pattern.compile("[a-z0-9](?:[a-z0-9-]*[a-z0-9])?");
    private static final Pattern NOT_SLUG = Pattern.compile("[^a-z0-9]+");
    private static final Pattern MARKS = Pattern.compile("\\p{M}+");

    public QualifiedName {
        if (kind == null) {
            throw new IllegalArgumentException("A qualified name needs a kind");
        }
        if (slug == null || !SLUG.matcher(slug).matches()) {
            throw new IllegalArgumentException("Not a slug: lower-case letters, digits and inner hyphens");
        }
        if (kind == Kind.TEAM && (team == null || team.isBlank())) {
            throw new IllegalArgumentException("A team name needs a team");
        }
        if (kind == Kind.MINE) {
            team = null;
        }
    }

    /** {@code mine/<slug>}. */
    public static QualifiedName mine(String slug) {
        return new QualifiedName(Kind.MINE, null, slug);
    }

    /** Whether {@code text} is written as a qualified name — well-formed or not. */
    public static boolean isQualified(String text) {
        if (text == null) {
            return false;
        }
        String t = text.strip().toLowerCase(Locale.ROOT);
        return t.startsWith(MINE_PREFIX) || t.startsWith(TEAM_PREFIX);
    }

    /**
     * Parses {@code mine/<slug>} or {@code team:<path>/<slug>}; letter case of the
     * slug is ignored. Empty for an unqualified name, and for a qualified one that
     * is malformed (no slug, a slug with other characters).
     */
    public static Optional<QualifiedName> parse(String text) {
        if (!isQualified(text)) {
            return Optional.empty();
        }
        String t = text.strip();
        String lower = t.toLowerCase(Locale.ROOT);
        try {
            if (lower.startsWith(MINE_PREFIX)) {
                return Optional.of(mine(lower.substring(MINE_PREFIX.length()).strip()));
            }
            String rest = t.substring(TEAM_PREFIX.length());
            int slash = rest.lastIndexOf('/');
            if (slash <= 0) {
                return Optional.empty();
            }
            return Optional.of(new QualifiedName(Kind.TEAM, rest.substring(0, slash).strip(),
                    rest.substring(slash + 1).strip().toLowerCase(Locale.ROOT)));
        } catch (IllegalArgumentException malformed) {
            return Optional.empty();
        }
    }

    /** The name as listings show it. */
    public String format() {
        return kind == Kind.MINE ? MINE_PREFIX + slug : TEAM_PREFIX + team + "/" + slug;
    }

    @Override
    public String toString() {
        return format();
    }

    /**
     * The slug a title asks for: accents dropped, lower-case, every run of other
     * characters one hyphen, at most {@link LibraryMeta#MAX_SLUG_CHARS} characters;
     * {@value #FALLBACK_SLUG} when nothing is left (a title in a script without
     * Latin letters, or only punctuation). The store appends {@code -2},
     * {@code -3}, … when the library has it already.
     */
    public static String slugOf(String title) {
        if (title == null) {
            return FALLBACK_SLUG;
        }
        String folded = MARKS.matcher(Normalizer.normalize(title, Normalizer.Form.NFKD)).replaceAll("").toLowerCase(Locale.ROOT);
        String slug = NOT_SLUG.matcher(folded).replaceAll("-");
        slug = trimHyphens(slug);
        if (slug.length() > LibraryMeta.MAX_SLUG_CHARS) {
            slug = trimHyphens(slug.substring(0, LibraryMeta.MAX_SLUG_CHARS));
        }
        return slug.isEmpty() ? FALLBACK_SLUG : slug;
    }

    private static String trimHyphens(String s) {
        int from = 0;
        int to = s.length();
        while (from < to && s.charAt(from) == '-') {
            from++;
        }
        while (to > from && s.charAt(to - 1) == '-') {
            to--;
        }
        return s.substring(from, to);
    }
}
