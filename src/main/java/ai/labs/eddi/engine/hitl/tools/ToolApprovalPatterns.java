/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.hitl.tools;

import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Glob compilation + save-time validation for tool approval patterns.
 * <p>
 * The pattern language is deliberately minimal: {@code *} is the only wildcard
 * (matches any run of characters, including empty); every other character is a
 * quoted literal, and {@link #compile} builds a regex whose matching work is
 * bounded by pattern length times input length. Patterns may be qualified by a
 * known source prefix (e.g. {@code mcp:read_*}) or match the bare tool name.
 */
public final class ToolApprovalPatterns {
    public static final List<String> KNOWN_SOURCES = List.of("builtin", "http", "mcp", "a2a", "dynamic", "memory", "recall", "team");
    /**
     * Also permits {@code / { }} so a pattern can name an endpoint path template
     * such as {@code http.post:/agentstore/agents/{id}}. Braces are safe in the
     * compiled regex because {@link #compile} quotes every non-wildcard segment.
     */
    private static final Pattern LEGAL_CHARS = Pattern.compile("[A-Za-z0-9_\\-.:*/{}]+");

    /** The source whose tools carry an endpoint path, qualifiable by method. */
    private static final String HTTP_SOURCE = "http";

    /**
     * The tools an MCP server marks read-only, where the agent's MCP configuration
     * trusts that server's hints ({@code McpCallsConfiguration.trustToolHints});
     * the target is the tool name. Any other mcp qualifier is refused.
     */
    private static final String MCP_READ_ONLY = "mcp.readonly";

    /** HTTP methods that may qualify the http source, as {@code http.post:…}. */
    private static final List<String> KNOWN_METHODS = List.of("get", "post", "put", "patch", "delete", "head", "options");
    private static final int MAX_LENGTH = 256;

    private ToolApprovalPatterns() {
    }

    /**
     * Whether {@code text} matches {@code glob} as a whole — {@code *} matches any
     * run of characters, everything else is literal.
     * <p>
     * The approval gate matches with this, not with {@link #compile}: one regex
     * {@code .*} per wildcard backtracks super-linearly when a match fails
     * ({@code a*a*a*…b} against a long tool name), and the tool name comes from the
     * model. This is the classic two-pointer glob match — on a mismatch it resumes
     * only from the most recent {@code *} — so the work is bounded by
     * {@code glob.length() * text.length()} with no backtracking blow-up.
     */
    public static boolean matches(String glob, String text) {
        if (glob == null || text == null) {
            return false;
        }
        int g = 0;
        int t = 0;
        int star = -1;
        int resume = 0;
        while (t < text.length()) {
            if (g < glob.length() && glob.charAt(g) == '*') {
                star = g++;
                resume = t;
            } else if (g < glob.length() && glob.charAt(g) == text.charAt(t)) {
                g++;
                t++;
            } else if (star >= 0) {
                g = star + 1;
                t = ++resume;
            } else {
                return false;
            }
        }
        while (g < glob.length() && glob.charAt(g) == '*') {
            g++;
        }
        return g == glob.length();
    }

    /**
     * '*' is the only wildcard; every other char is a quoted literal.
     * <p>
     * The naive translation, one greedy {@code .*} per star, is not ReDoS-safe even
     * with every literal quoted: {@code a*a*a*…*b} against a run of {@code a}s
     * backtracks through every way of splitting the run between the stars, which
     * grows as input length to the power of the star count, and a 256-character
     * pattern can hold over a hundred stars. The regex built here means the same
     * and its matching work is bounded by pattern length times input length:
     * <ul>
     * <li>the segment before the first star is anchored at the start, the one after
     * the last star at the end ({@code .*Z$} backs off at most once across the
     * input);</li>
     * <li>every segment between two stars is matched at its <em>earliest</em>
     * occurrence inside an atomic group, {@code (?>.*?B)}, so it is never
     * revisited. Committing to the earliest occurrence loses no match: a star
     * absorbs anything, so the earliest placement leaves the longest remainder for
     * the segments after it, and any match that places the segment later also
     * exists with it placed earlier.</li>
     * </ul>
     * Adjacent stars collapse, since the empty segment between them adds nothing.
     */
    public static Pattern compile(String glob) {
        String[] parts = glob.split("\\*", -1);
        StringBuilder sb = new StringBuilder("^");
        appendLiteral(sb, parts[0]);
        if (parts.length > 1) {
            for (int i = 1; i < parts.length - 1; i++) {
                if (!parts[i].isEmpty()) {
                    sb.append("(?>.*?").append(Pattern.quote(parts[i])).append(')');
                }
            }
            sb.append(".*");
            appendLiteral(sb, parts[parts.length - 1]);
        }
        return Pattern.compile(sb.append("$").toString());
    }

    private static void appendLiteral(StringBuilder sb, String literal) {
        if (!literal.isEmpty()) {
            sb.append(Pattern.quote(literal));
        }
    }

    /** Returns an actionable error message, or empty if the pattern is valid. */
    public static Optional<String> validate(String pattern) {
        if (pattern == null || pattern.isBlank()) {
            return Optional.of("pattern must not be blank");
        }
        if (pattern.length() > MAX_LENGTH) {
            return Optional.of("pattern exceeds " + MAX_LENGTH + " characters");
        }
        if (!LEGAL_CHARS.matcher(pattern).matches()) {
            return Optional.of("pattern '" + pattern + "' contains illegal characters — allowed: A-Za-z0-9_-.:* plus / { } for endpoint paths "
                    + "(tool names never contain spaces)");
        }
        if (pattern.startsWith(":") || pattern.endsWith(":")) {
            return Optional.of("pattern '" + pattern
                    + "' must not start or end with a colon — the colon separates a source prefix (e.g. 'mcp:read_*') from the tool name");
        }
        int colon = pattern.indexOf(':');
        if (colon > 0) {
            String prefix = pattern.substring(0, colon);
            String target = pattern.substring(colon + 1);
            boolean wildcardPrefix = prefix.contains("*");
            boolean methodQualified = isMethodQualifiedSource(prefix);

            if (!wildcardPrefix && !KNOWN_SOURCES.contains(prefix) && !methodQualified && !MCP_READ_ONLY.equals(prefix)) {
                return Optional.of("unknown tool source prefix '" + prefix + ":' in pattern '" + pattern + "'"
                        + suggestionFor(prefix) + " — known sources: " + String.join(", ", KNOWN_SOURCES)
                        + "; only http may be qualified by method, e.g. 'http.post:', and only mcp by 'mcp.readonly:'");
            }
            // The remaining shapes save cleanly and match nothing at runtime, which for
            // a require-pattern is an ungated call. Only a method-qualified http prefix
            // is paired with an endpoint path, and an endpoint path always begins with
            // a slash (AgentOrchestrator#normalizeEndpointPath), so anything else here
            // is a pattern its author believes is protecting them.
            if (target.startsWith("/") && !methodQualified && !prefixCanMatchAnHttpEndpoint(prefix)) {
                return Optional.of("pattern '" + pattern + "' targets an endpoint path but its prefix can never match one, so the pattern"
                        + " matches nothing — endpoint patterns look like 'http.post:" + target + "'");
            }
            if (methodQualified && !target.startsWith("/") && !target.startsWith("*")) {
                return Optional.of("pattern '" + pattern + "' is method-qualified, so its target is an endpoint path and must begin with '/'"
                        + " (or '*') — did you mean '" + prefix + ":/" + target + "'?");
            }
        }
        return Optional.empty();
    }

    /**
     * Whether a prefix could match a real endpoint key, i.e. some
     * {@code http.<method>}.
     * <p>
     * A wildcard prefix is not automatically fine: {@code mcp*} contains a
     * {@code *} yet can never match {@code http.post}, so {@code mcp*:/x} would
     * save and gate nothing. Rather than reason about glob shapes, compile the
     * prefix and try it against every method EDDI actually emits — the same
     * question the gate asks at runtime.
     */
    private static boolean prefixCanMatchAnHttpEndpoint(String prefix) {
        for (String method : KNOWN_METHODS) {
            if (matches(prefix, HTTP_SOURCE + "." + method)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a prefix is {@code http.<httpMethod>}, e.g. {@code http.post}.
     * <p>
     * Deliberately restricted to {@code http}: it is the only source whose tools
     * carry an endpoint path ({@link #MCP_READ_ONLY} is the one other qualifier).
     * Accepting {@code mcp.post:} would let a pattern save cleanly and then match
     * nothing at runtime, and since the gate allows an unmatched call, that is an
     * ungated write — the very failure this validation exists to prevent. Widen
     * this only together with whatever populates endpoints for the other source.
     * <p>
     * A typo like {@code http.pots:} is reported for the same reason.
     */
    private static boolean isMethodQualifiedSource(String prefix) {
        int dot = prefix.indexOf('.');
        if (dot <= 0) {
            return false;
        }
        return HTTP_SOURCE.equals(prefix.substring(0, dot)) && KNOWN_METHODS.contains(prefix.substring(dot + 1));
    }

    private static String suggestionFor(String prefix) {
        for (String known : KNOWN_SOURCES) {
            if (levenshtein(prefix, known) <= 2) {
                return " — did you mean '" + known + ":'?";
            }
        }
        return "";
    }

    /**
     * Iterative Levenshtein distance (two-row). Public for reuse by
     * ReservedActionLint (Task 15).
     */
    public static int levenshtein(String a, String b) {
        int[] prev = new int[b.length() + 1];
        int[] curr = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            prev[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            curr[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                curr[j] = Math.min(Math.min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] tmp = prev;
            prev = curr;
            curr = tmp;
        }
        return prev[b.length()];
    }
}
