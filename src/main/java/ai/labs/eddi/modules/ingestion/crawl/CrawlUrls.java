/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.crawl;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * URL canonicalization for crawling.
 *
 * <p>
 * The identity of a page decides two things: whether the crawler has already
 * visited it, and which knowledge-base document its content updates. Both go
 * wrong quietly when normalization is careless, and in opposite directions —
 * normalize too little and one page is ingested three times under
 * {@code ?utm_source} variants; too much and two genuinely different pages
 * collapse into one and the second is never crawled.
 *
 * <p>
 * The specific trap here: <b>paths are case-sensitive, hosts are not.</b> The
 * draft this replaces lowercased the entire URL, so {@code /Docs/Guide} and
 * {@code /docs/guide} became one entry and whichever came second was silently
 * skipped.
 */
public final class CrawlUrls {

    /**
     * Tracking parameters that never change what a page says. Stripped so a page
     * linked from a campaign is not ingested a second time under a different query
     * string.
     *
     * <p>
     * Deliberately conservative. {@code ref} and {@code referrer} look like
     * tracking but are real, content-selecting parameters on plenty of sites (a git
     * forge's {@code ?ref=branch}, for one), and collapsing those loses pages
     * silently — the more expensive mistake of the two.
     */
    private static final Set<String> TRACKING_PARAMETERS = Set.of(
            "utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content", "utm_id",
            "gclid", "fbclid", "msclkid", "mc_cid", "mc_eid", "_ga");

    /** Index documents that address the same resource as their directory. */
    private static final Set<String> INDEX_FILENAMES = Set.of("index.html", "index.htm", "index.php", "default.html");

    private CrawlUrls() {
    }

    /** Characters a URI may never carry raw, whatever a page's author wrote. */
    private static final String ILLEGAL_IN_URI = " \"<>|{}\\^`";

    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    /**
     * Parses a URL that a page may have written loosely.
     *
     * <p>
     * jsoup resolves {@code href="my doc.html"} to an absolute URL without
     * percent-encoding it, and {@code new URI} then refuses the space. Such links
     * were dropped silently — no error, no counter — which quietly excluded whole
     * sections of SharePoint and Confluence exports.
     *
     * <p>
     * Only characters that cannot legally appear raw are encoded, so an already
     * encoded URL is left exactly as it is rather than being encoded twice.
     */
    private static URI parseTolerantly(String url) throws URISyntaxException {
        try {
            return new URI(url);
        } catch (URISyntaxException direct) {
            String encoded = encodeIllegal(url);
            if (encoded.equals(url)) {
                throw direct;
            }
            return new URI(encoded);
        }
    }

    private static String encodeIllegal(String url) {
        StringBuilder encoded = new StringBuilder(url.length() + 8);
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            boolean mustEncode = c <= 0x20 || c >= 0x7F || ILLEGAL_IN_URI.indexOf(c) >= 0;
            if (!mustEncode) {
                encoded.append(c);
                continue;
            }
            for (byte b : String.valueOf(c).getBytes(StandardCharsets.UTF_8)) {
                encoded.append('%').append(HEX[(b >> 4) & 0xF]).append(HEX[b & 0xF]);
            }
        }
        return encoded.toString();
    }

    /**
     * Canonical form used for visited-set membership and as a document id.
     *
     * <p>
     * Lowercases only scheme and host, drops the fragment (never sent to a server)
     * and any default port, strips tracking parameters and sorts the remaining
     * ones, folds an index filename into its directory, and removes a trailing
     * slash. Returns the input trimmed if it cannot be parsed, so an odd URL is
     * still comparable with itself.
     */
    public static String canonicalize(String url) {
        if (url == null || url.isBlank()) {
            return "";
        }
        String trimmed = stripFragment(url.trim());
        try {
            URI parsed = parseTolerantly(trimmed);
            URI uri = parsed.normalize();
            String scheme = uri.getScheme() == null ? null : uri.getScheme().toLowerCase(Locale.ROOT);
            String host = uri.getHost() == null ? null : uri.getHost().toLowerCase(Locale.ROOT);
            if (scheme == null || host == null) {
                return trimmed;
            }

            int port = uri.getPort();
            if (isDefaultPort(scheme, port)) {
                port = -1;
            }

            // The path the server serves, not URI.normalize()'s: normalize() resolves a
            // literal ".." against "%2e", so /docs/%2e/../private read as /docs/private
            // while a server decoding %2e serves /private.
            String served = parsed.getRawPath() == null || parsed.getRawPath().isEmpty() ? null : canonicalRawPath(parsed.getRawPath());
            // An ambiguous path (an encoded / or \) keeps its raw form: normalize() would
            // resolve a literal ".." against the encoded segment and hand the scope check
            // a path the server never serves, while the raw form stays out of scope.
            String rawPath = served != null ? served : parsed.getRawPath() == null ? "" : parsed.getRawPath();
            String path = foldIndexFile(rawPath);
            // The root is stripped too, so "https://host/" and "https://host" are one
            // document rather than two copies of a site's front page.
            if (path.endsWith("/")) {
                path = path.substring(0, path.length() - 1);
            }

            String query = stripTrackingParameters(uri.getRawQuery());

            StringBuilder canonical = new StringBuilder(scheme).append("://").append(host);
            if (port != -1) {
                canonical.append(':').append(port);
            }
            canonical.append(path);
            if (query != null && !query.isEmpty()) {
                canonical.append('?').append(query);
            }
            return canonical.toString();
        } catch (URISyntaxException e) {
            return trimmed;
        }
    }

    /**
     * The URL to request: without its fragment, and with the characters a URI may
     * not carry raw percent-encoded, exactly as {@link #canonicalize(String)}
     * encodes them. An already valid URL comes back unchanged. Empty when the URL
     * cannot be parsed even so.
     *
     * <p>
     * Only the document id used to be encoded. The fetch went out with the raw
     * {@code abs:href}, so {@code href="my doc.html"} was queued under a valid id
     * and then failed in the fetcher's {@code URI.create} on every run — recorded
     * as an inconclusive error, which also kept deletion reconciliation from ever
     * running for that source.
     */
    public static String fetchable(String url) {
        if (url == null || url.isBlank()) {
            return "";
        }
        try {
            return parseTolerantly(stripFragment(url.trim())).toString();
        } catch (URISyntaxException e) {
            return "";
        }
    }

    /** Everything before the {@code #}; fragments are client-side only. */
    public static String stripFragment(String url) {
        if (url == null) {
            return null;
        }
        int hash = url.indexOf('#');
        return hash >= 0 ? url.substring(0, hash) : url;
    }

    /** Lowercase host of a URL, or empty when it has none. */
    public static Optional<String> host(String url) {
        try {
            String host = new URI(url).getHost();
            return host == null ? Optional.empty() : Optional.of(host.toLowerCase(Locale.ROOT));
        } catch (URISyntaxException | NullPointerException e) {
            return Optional.empty();
        }
    }

    /**
     * Path of a URL, decoded, defaulting to {@code /} — the path the server will
     * serve: {@link #canonicalRawPath canonical}, then percent-decoded. Null when
     * the path is ambiguous (an encoded {@code /} or {@code \}), which a scope
     * check must treat as out of scope.
     */
    public static String path(String url) {
        return decodedPath(url, false);
    }

    /**
     * {@link #path(String)} with every segment's {@code ;} parameters dropped, as
     * Tomcat drops them before mapping a request: {@code /private;x=1/secret} is
     * served as {@code /private/secret}. Scope, exclude and robots decisions read
     * both forms, so neither spelling slips past a rule.
     */
    public static String pathWithoutParameters(String url) {
        return decodedPath(url, true);
    }

    private static String decodedPath(String url, boolean stripParameters) {
        try {
            URI uri = new URI(url);
            // Without a host there is no site-relative path to reason about; a bare
            // string would otherwise be read as a relative path and pass scope checks.
            if (uri.getHost() == null) {
                return "/";
            }
            String raw = canonicalRawPath(uri.getRawPath(), stripParameters);
            if (raw == null) {
                return null;
            }
            String path = new URI("http://h" + raw).getPath();
            return path == null || path.isEmpty() ? "/" : path;
        } catch (URISyntaxException | NullPointerException e) {
            return "/";
        }
    }

    /**
     * An encoded separator: whether a server splits on it differs from one to the
     * next.
     */
    private static final Pattern ENCODED_SEPARATOR = Pattern.compile("%(?:2[fF]|5[cC])");

    /** An encoded dot, which servers decode before resolving dot segments. */
    private static final Pattern ENCODED_DOT = Pattern.compile("%2[eE]");

    /**
     * The one path every scope, exclude and robots decision reads, still
     * percent-encoded: encoded dots decoded and dot segments removed, as nginx,
     * Apache and Tomcat do before serving. {@code URI.normalize()} collapses only a
     * literal {@code ..}, while {@code URI.getPath()} decodes {@code %2e%2e} into
     * one — so {@code /docs/%2e%2e/users/evil} passed a {@code /docs/} prefix,
     * missed an exclude of {@code /users/**} and a {@code Disallow: /users/}, and
     * was served as {@code /users/evil}. In the parameter-free reading a segment
     * that is a dot segment before a {@code ;} parameter ({@code ..;}) counts too,
     * as Tomcat reads it; the parameter-preserving reading resolves complete dot
     * segments only, as nginx does.
     *
     * @return the canonical raw path, {@code /} for an empty one, or null when it
     *         holds an encoded {@code /} or {@code \}
     */
    static String canonicalRawPath(String rawPath) {
        return canonicalRawPath(rawPath, false);
    }

    /**
     * {@link #canonicalRawPath(String)}, with each segment's {@code ;} parameters
     * dropped when {@code stripParameters}.
     */
    static String canonicalRawPath(String rawPath, boolean stripParameters) {
        if (rawPath == null || rawPath.isEmpty()) {
            return "/";
        }
        if (ENCODED_SEPARATOR.matcher(rawPath).find()) {
            return null;
        }
        String decoded = ENCODED_DOT.matcher(rawPath).replaceAll(".");
        String[] segments = decoded.split("/", -1);
        Deque<String> kept = new ArrayDeque<>();
        boolean absolute = decoded.startsWith("/");
        for (int i = absolute ? 1 : 0; i < segments.length; i++) {
            String segment = segments[i];
            int parameters = segment.indexOf(';');
            String name = parameters >= 0 ? segment.substring(0, parameters) : segment;
            boolean last = i == segments.length - 1;
            // The parameter-free reading drops parameters first, so a segment that is only
            // a parameter (";x=1") is empty and merged too, before ".." is resolved.
            String compared = stripParameters ? name : segment;
            if (compared.isEmpty() && !last) {
                // Adjacent slashes are one, as nginx and Apache merge them by default:
                // kept, an empty segment absorbed the next "..", so /docs//%2e%2e/private
                // read as /docs/private while the server served /private.
                continue;
            }
            // The parameter-preserving reading resolves only complete dot segments: a
            // server keeping parameters (nginx) serves "..;" as an ordinary segment.
            if (".".equals(compared)) {
                if (last) {
                    kept.addLast("");
                }
            } else if ("..".equals(compared)) {
                kept.pollLast();
                if (last) {
                    kept.addLast("");
                }
            } else {
                kept.addLast(stripParameters ? name : segment);
            }
        }
        return "/" + String.join("/", kept);
    }

    /**
     * Whether {@code candidate} is on the seed's scheme and port. An https seed
     * does not accept {@code http://} or {@code :8443} links on its host, which are
     * other servers. The one exception is the upgrade of an http seed to https on
     * the default port, which is where nearly every http site redirects.
     */
    public static boolean isSameSchemeAndPort(String candidate, String seed) {
        try {
            URI c = new URI(candidate);
            URI s = new URI(seed);
            String cScheme = c.getScheme() == null ? "" : c.getScheme().toLowerCase(Locale.ROOT);
            String sScheme = s.getScheme() == null ? "" : s.getScheme().toLowerCase(Locale.ROOT);
            int cPort = effectivePort(cScheme, c.getPort());
            int sPort = effectivePort(sScheme, s.getPort());
            if (cScheme.equals(sScheme) && cPort == sPort) {
                return true;
            }
            return "http".equals(sScheme) && sPort == 80 && "https".equals(cScheme) && cPort == 443;
        } catch (URISyntaxException | NullPointerException e) {
            return false;
        }
    }

    /**
     * {@code url} with {@code http} on the default port read as {@code https} on
     * the default port when the seed is https there: the same site's plain-http
     * link, which {@link #isSameSchemeAndPort} refuses as another server, fetched
     * from the seed's own server instead of being dropped. Any other URL, or an
     * unparseable one, is returned unchanged; the host is left to the scope check.
     */
    public static String upgradeToSeedScheme(String url, String seed) {
        if (url == null || seed == null) {
            return url;
        }
        try {
            URI c = new URI(url);
            URI s = new URI(seed);
            String sScheme = s.getScheme() == null ? "" : s.getScheme().toLowerCase(Locale.ROOT);
            String cScheme = c.getScheme() == null ? "" : c.getScheme().toLowerCase(Locale.ROOT);
            if (!"https".equals(sScheme) || effectivePort(sScheme, s.getPort()) != 443 || !"http".equals(cScheme)
                    || effectivePort(cScheme, c.getPort()) != 80 || c.getRawAuthority() == null) {
                return url;
            }
            String authority = c.getRawAuthority();
            if (c.getPort() != -1) {
                // From the last colon, not a fixed ":80": "host:0080" is port 80 too, and
                // cutting three characters left "host:0". The port is the authority's
                // tail, so its last colon precedes it even after user info or an IPv6 host.
                authority = authority.substring(0, authority.lastIndexOf(':'));
            }
            // The rest exactly as written, after the authority: path, query and fragment.
            int afterAuthority = url.indexOf(c.getRawAuthority(), url.indexOf("//") + 2) + c.getRawAuthority().length();
            return "https://" + authority + url.substring(afterAuthority);
        } catch (URISyntaxException | NullPointerException | IndexOutOfBoundsException e) {
            return url;
        }
    }

    private static int effectivePort(String scheme, int port) {
        if (port >= 0) {
            return port;
        }
        return "https".equals(scheme) ? 443 : "http".equals(scheme) ? 80 : -1;
    }

    /**
     * What a robots.txt rule is matched against: the path exactly as it goes on the
     * wire, with the query attached.
     *
     * <p>
     * Not {@link #path(String)}, which decodes: a rule reading
     * {@code Disallow: /caf%C3%A9/} never matched the decoded form, and a rule
     * reading {@code Disallow: /*?sort=} never matched anything at all, because the
     * query was dropped before the comparison. Both are ordinary ways to keep a
     * crawler out of a section or off a facet explosion, and silently ignoring them
     * is what gets an installation's traffic blocked.
     */
    public static String pathAndQuery(String url) {
        return rawPathAndQuery(url, false);
    }

    /**
     * {@link #pathAndQuery(String)} with each segment's {@code ;} parameters
     * dropped — the second reading a robots rule is matched against.
     */
    public static String pathAndQueryWithoutParameters(String url) {
        return rawPathAndQuery(url, true);
    }

    private static String rawPathAndQuery(String url, boolean stripParameters) {
        try {
            URI uri = parseTolerantly(url);
            if (uri.getHost() == null) {
                return "/";
            }
            String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
            // The same canonical path the scope checks read, still encoded; an
            // ambiguous one is kept as written (such a URL is never in scope).
            String canonical = canonicalRawPath(path, stripParameters);
            path = canonical == null ? path : canonical;
            String query = uri.getRawQuery();
            return query == null || query.isEmpty() ? path : path + "?" + query;
        } catch (URISyntaxException | NullPointerException e) {
            return "/";
        }
    }

    /** Whether the scheme is one the crawler will fetch. */
    public static boolean isHttpScheme(String url) {
        try {
            String scheme = new URI(url).getScheme();
            return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
        } catch (URISyntaxException | NullPointerException e) {
            return false;
        }
    }

    /**
     * Whether {@code candidateHost} belongs to {@code seedHost}'s site. A leading
     * {@code www.} is ignored either way.
     *
     * @param includeSubdomains
     *            when true, {@code docs.example.com} counts as part of
     *            {@code example.com}. Off by default: a crawl seeded at a docs site
     *            should not wander into every subdomain a company owns.
     */
    public static boolean isSameSite(String candidateHost, String seedHost, boolean includeSubdomains) {
        if (candidateHost == null || seedHost == null) {
            return false;
        }
        String candidate = candidateHost.toLowerCase(Locale.ROOT);
        String seed = seedHost.toLowerCase(Locale.ROOT);
        if (candidate.equals(seed)) {
            return true;
        }
        if (!includeSubdomains) {
            // A very common real-world case that exact matching gets wrong, so it is
            // handled explicitly rather than left to surprise the operator.
            return candidate.equals(stripWww(seed)) || stripWww(candidate).equals(seed);
        }
        return candidate.endsWith("." + stripWww(seed)) || stripWww(candidate).equals(stripWww(seed));
    }

    private static String stripWww(String host) {
        return host.startsWith("www.") ? host.substring(4) : host;
    }

    /** Normalizes a path prefix to a leading and trailing slash. */
    public static String normalizePathPrefix(String prefix) {
        if (prefix == null || prefix.isBlank()) {
            return "/";
        }
        String normalized = prefix.trim();
        if (!normalized.startsWith("/")) {
            normalized = "/" + normalized;
        }
        if (!normalized.endsWith("/")) {
            normalized = normalized + "/";
        }
        return normalized;
    }

    /**
     * Whether a path lies under a prefix. The prefix {@code /docs/} matches
     * {@code /docs} itself as well as everything beneath it — an operator who
     * scopes a crawl to a section means the section's own landing page too.
     */
    public static boolean isUnderPathPrefix(String path, String normalizedPrefix) {
        if ("/".equals(normalizedPrefix)) {
            return true;
        }
        String candidate = path == null || path.isEmpty() ? "/" : path;
        if (candidate.startsWith(normalizedPrefix)) {
            return true;
        }
        return (candidate + "/").equals(normalizedPrefix);
    }

    private static boolean isDefaultPort(String scheme, int port) {
        return ("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443);
    }

    private static String foldIndexFile(String path) {
        int lastSlash = path.lastIndexOf('/');
        if (lastSlash < 0) {
            return path;
        }
        String filename = path.substring(lastSlash + 1).toLowerCase(Locale.ROOT);
        return INDEX_FILENAMES.contains(filename) ? path.substring(0, lastSlash + 1) : path;
    }

    /**
     * Drops tracking parameters and sorts the rest, so two links to the same page
     * that differ only in parameter order are one document rather than two.
     */
    private static String stripTrackingParameters(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return null;
        }
        List<String> kept = new ArrayList<>();
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int equals = pair.indexOf('=');
            String name = equals >= 0 ? pair.substring(0, equals) : pair;
            if (!TRACKING_PARAMETERS.contains(name.toLowerCase(Locale.ROOT))) {
                kept.add(pair);
            }
        }
        if (kept.isEmpty()) {
            return null;
        }
        kept.sort(String::compareTo);
        return String.join("&", kept);
    }
}
