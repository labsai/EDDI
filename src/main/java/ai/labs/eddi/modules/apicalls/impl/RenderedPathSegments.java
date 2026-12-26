/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the path segments of a rendered request URL that a substituted value
 * turned into a dot segment ({@code .} or {@code ..}).
 * <p>
 * Whether {@code %2E%2E} is a dot segment depends on the receiving server: RFC
 * 3986 §6.2.2.2 lets it decode unreserved characters first and remove dot
 * segments afterwards. So a segment is judged as it reads after decoding once.
 * A value that is itself percent-encoded text ({@code %2E%2E}, sent as
 * {@code %252E%252E}) reads as that text and is no dot segment.
 */
final class RenderedPathSegments {

    /**
     * One or two dots, each literal or encoded. A {@code ;} parameter behind them
     * is ignored, as servlet containers drop it before resolving the path.
     */
    private static final Pattern DOT_SEGMENT = Pattern.compile("((?:\\.|%2[Ee]){1,2})(?:;.*)?");
    /** {@code {#if …}}, {@code {/if}} and comments: they print nothing. */
    private static final Pattern SECTION_TAG = Pattern.compile("\\{[#/!][^{}]*}");
    private static final Pattern EXPRESSION = Pattern.compile("\\{[^{}]*}");
    /** Stands for a value; no character of a rendered URL. */
    private static final String VALUE = "\0";
    /** A plain {@code {name}} or {@code {properties.name}}, not a reference. */
    private static final Pattern PLACEHOLDER = Pattern.compile("(?<!\\$)\\{[A-Za-z_][A-Za-z0-9_.-]*}");

    private RenderedPathSegments() {
    }

    /**
     * The first dot segment of {@code rendered} that the author did not write.
     *
     * @param template
     *            the configured URL, before templating
     * @param rendered
     *            the URL that would be sent
     * @return {@code "."} or {@code ".."}, or {@code null} when there is none
     */
    static String substitutedDotSegment(String template, String rendered) {
        List<String> found = dotSegments(rendered);
        if (found.isEmpty()) {
            return null;
        }
        String literal = EXPRESSION.matcher(SECTION_TAG.matcher(template).replaceAll("")).replaceAll(VALUE);
        for (String authored : dotSegments(literal)) {
            found.remove(authored);
        }
        if (found.isEmpty()) {
            return null;
        }
        Matcher dots = DOT_SEGMENT.matcher(found.getFirst());
        return dots.matches() ? dots.group(1).replaceAll("%2[Ee]", ".") : null;
    }

    /** The plain placeholders in the path of the URL template, as written. */
    static Set<String> placeholders(String template) {
        Set<String> names = new LinkedHashSet<>();
        Matcher matcher = PLACEHOLDER.matcher(pathOf(template));
        while (matcher.find()) {
            names.add(matcher.group());
        }
        return names;
    }

    private static List<String> dotSegments(String url) {
        List<String> segments = new ArrayList<>();
        for (String segment : pathOf(url).split("/")) {
            if (DOT_SEGMENT.matcher(segment).matches()) {
                segments.add(segment);
            }
        }
        return segments;
    }

    private static String pathOf(String url) {
        int start = Math.max(0, ApiCallExecutor.authorityEnd(url));
        int end = start;
        while (end < url.length() && url.charAt(end) != '?' && url.charAt(end) != '#') {
            end++;
        }
        return url.substring(start, end);
    }
}
