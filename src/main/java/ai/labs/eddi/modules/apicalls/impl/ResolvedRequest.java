/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import ai.labs.eddi.secrets.sanitize.JsonArgumentRedactor;
import com.fasterxml.jackson.annotation.JsonIgnoreType;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The HTTP request an {@code ApiCall} resolves to, with every credential
 * already redacted, plus a fingerprint re-checked before execution.
 * <p>
 * This is what a human approves. Approving a <em>tool name</em> is close to
 * meaningless for a generated API client: the name comes from an
 * {@code operationId} and says nothing about which resource is being written or
 * with what body. The approver sees this, and {@link #fingerprint()} is
 * re-derived immediately before execution so what runs is what was approved.
 *
 * <h2>Headers: fingerprinted redacted. Body, URI and query: fingerprinted
 * raw.</h2>
 *
 * The asymmetry is deliberate, and it is not a compromise on either side.
 * <p>
 * <b>Headers</b> are fingerprinted in their redacted form because
 * {@code ApiCallExecutor} resolves {@code ${caller:token}} into the
 * {@code Authorization} header, and on a resumed turn the caller is whoever
 * <em>approved</em> the pause, who is routinely not the person whose turn
 * raised it. Fingerprinting the live header would mismatch on every cross-user
 * approval — the normal, desirable case — and the guard would fire constantly
 * on correct behaviour until someone disabled it. <em>Whose</em> credentials
 * carry a request is governed by authentication, not approval, and deliberately
 * does not participate.
 * <p>
 * <b>Bodies</b> have no such legitimate variance: {@code ${caller:token}} is
 * rejected outside headers, and a {@code ${vault:...}} reference resolves to
 * the same value at gate time and at execution. So the body is hashed as
 * resolved and only the stored copy is redacted — {@link #of} does that itself
 * so no call site can get the order wrong. Redacting first would collapse two
 * <em>different</em> credentials to one marker and so to one fingerprint,
 * letting a swapped secret pass the pre-execution check unnoticed. The
 * fingerprint is never exposed to any client, so hashing the raw body reveals
 * nothing. The URI and the query parameters follow the body: hashed as
 * resolved, stored redacted.
 *
 * <h2>EDDI's default User-Agent: shown, not fingerprinted.</h2>
 *
 * It names the running release ({@code EDDI.TECHNOLOGY/6.7.1}), so hashing it
 * made every upgrade refuse the approvals that were waiting across it, although
 * the requests were the same. It is left out only when the HTTP client put it
 * there itself; a User-Agent the agent designer configured is pinned like any
 * other header. {@link #matchesApproved} covers the fingerprints earlier
 * releases stored, which do include it.
 *
 * @param defaultUserAgent
 *            what {@link #matchesApproved} needs to rebuild a fingerprint that
 *            covers a default User-Agent; null when the request carries none or
 *            is not pinned
 */
public record ResolvedRequest(
        String method,
        String uri,
        Map<String, String> queryParams,
        Map<String, String> headers,
        String body,
        String fingerprint,
        DefaultUserAgent defaultUserAgent) {

    private static final String USER_AGENT = "user-agent";

    /** A request without a default User-Agent of EDDI's HTTP client. */
    public ResolvedRequest(String method, String uri, Map<String, String> queryParams, Map<String, String> headers, String body,
            String fingerprint) {
        this(method, uri, queryParams, headers, body, fingerprint, null);
    }

    /**
     * As {@link #of(String, String, Map, Map, String, boolean, String)}, for a
     * request that carries no default User-Agent: every header is pinned.
     */
    public static ResolvedRequest of(String method, String uri, Map<String, List<String>> queryParams, Map<String, String> redactedHeaders,
                                     String rawBody, boolean fingerprintable) {
        return of(method, uri, queryParams, redactedHeaders, rawBody, fingerprintable, null);
    }

    /**
     * Build a resolved request: fingerprint the raw body, store a redacted one.
     *
     * @param redactedHeaders
     *            already redacted by the caller, which owns the injected
     *            {@code CallerIdentityResolver} needed to match a live caller token
     *            by value.
     * @param rawBody
     *            the body <em>as resolved</em>. Redacted here rather than by the
     *            caller so that {@link #body()} is always safe to display and the
     *            fingerprint always covers what will actually be sent — see the
     *            class javadoc for why those must be the two different forms.
     * @param fingerprintable
     *            false when this call cannot be resolved ahead of execution without
     *            side effects — see {@link IApiCallExecutor#resolve}. The preview
     *            is still produced; {@link #fingerprint()} is null, and enforcement
     *            is skipped rather than failing a call it cannot honestly pin.
     * @param defaultUserAgent
     *            the User-Agent EDDI's HTTP client set by itself
     *            ({@code IRequest#getDefaultUserAgent}), which is shown but not
     *            fingerprinted; null when the agent designer configured one, which
     *            then is.
     */
    public static ResolvedRequest of(String method, String uri, Map<String, List<String>> queryParams, Map<String, String> redactedHeaders,
                                     String rawBody, boolean fingerprintable, String defaultUserAgent) {

        var sortedQuery = sorted(queryParams);
        var sortedHeaders = sortedByLowercasedName(redactedHeaders);
        // Fingerprint the RAW uri, store the REDACTED one — the same order, and for
        // the same reason, as the body below: two different credentials in the same
        // query position must not collapse to one marker before hashing, or swapping
        // one for the other would pass the pre-execution re-check as "unchanged".
        String fingerprint = null;
        DefaultUserAgent excluded = null;
        if (fingerprintable && defaultUserAgent != null) {
            var before = new TreeMap<>(sortedHeaders.headMap(USER_AGENT, false));
            var after = new TreeMap<>(sortedHeaders.tailMap(USER_AGENT, false));
            excluded = new DefaultUserAgent(defaultUserAgent, canonicalHead(method, uri, sortedQuery, before), canonicalTail(after, rawBody));
            fingerprint = excluded.fingerprintWithout();
        } else if (fingerprintable) {
            fingerprint = sha256(canonicalHead(method, uri, sortedQuery, sortedHeaders) + canonicalTail(Map.of(), rawBody));
        }
        return new ResolvedRequest(method, RequestRedactor.redactUri(uri), displayQuery(sortedQuery), sortedHeaders,
                JsonArgumentRedactor.redactBody(rawBody), fingerprint, excluded);
    }

    /**
     * Whether this request is the one that was approved.
     * <p>
     * Equal fingerprints, or one difference that is not a change of the request:
     * releases up to 6.7.1 hashed EDDI's default User-Agent, so a pause stored by
     * one of them carries a fingerprint over <em>its</em> version string. For those
     * the fingerprint is rebuilt from this request with the User-Agent the pause
     * recorded, and must then match exactly. That is tried only when this request
     * carries EDDI's default itself and the recorded value is a default of this
     * EDDI too; a User-Agent the agent designer configured, changed or removed
     * meanwhile is a different request and does not match. The one exception is the
     * removal of a configured value that reads exactly like such a default: nothing
     * stored tells it apart from an upgrade.
     *
     * @param approvedFingerprint
     *            the fingerprint stored with the pause
     * @param approvedHeaders
     *            the headers of the preview stored with the pause, or null
     */
    public boolean matchesApproved(String approvedFingerprint, Map<String, String> approvedHeaders) {
        if (fingerprint == null || approvedFingerprint == null) {
            return false;
        }
        if (fingerprint.equals(approvedFingerprint)) {
            return true;
        }
        if (defaultUserAgent == null || approvedHeaders == null) {
            return false;
        }
        String approvedUserAgent = sortedByLowercasedName(approvedHeaders).get(USER_AGENT);
        return defaultUserAgent.isSameProduct(approvedUserAgent)
                && approvedFingerprint.equals(defaultUserAgent.fingerprintWith(approvedUserAgent));
    }

    /**
     * EDDI's default User-Agent on this request, and the canonical encoding on
     * either side of where it would be hashed.
     * <p>
     * Holds the request <b>as resolved</b>, credentials in the URI, query or body
     * included, because a fingerprint cannot be rebuilt from the redacted form.
     * Callers get no way to read it: a class with private fields and no accessors
     * rather than a record, {@link #toString()} prints only the User-Agent, and
     * serializers skip it.
     */
    @JsonIgnoreType
    public static final class DefaultUserAgent {

        /** What follows the product name: a version, and nothing else. */
        private static final Pattern VERSION = Pattern.compile("\\d[0-9A-Za-z.+_-]{0,63}");

        private final String value;
        private final String canonicalBefore;
        private final String canonicalAfter;

        private DefaultUserAgent(String value, String canonicalBefore, String canonicalAfter) {
            this.value = value;
            this.canonicalBefore = canonicalBefore;
            this.canonicalAfter = canonicalAfter;
        }

        /** Whether {@code other} is this default in any release. */
        boolean isSameProduct(String other) {
            int versionAt = value.lastIndexOf('/') + 1;
            return other != null && versionAt > 1 && other.startsWith(value.substring(0, versionAt))
                    && VERSION.matcher(other.substring(versionAt)).matches();
        }

        /** The fingerprint of this request with {@code userAgent} hashed in place. */
        String fingerprintWith(String userAgent) {
            var header = new StringBuilder();
            appendHeader(header, USER_AGENT, userAgent);
            return sha256(canonicalBefore + header + canonicalAfter);
        }

        /** The fingerprint of this request with its own User-Agent left out. */
        private String fingerprintWithout() {
            return sha256(canonicalBefore + canonicalAfter);
        }

        /**
         * By User-Agent only: the rest of the request is in the enclosing record's
         * fingerprint.
         */
        @Override
        public boolean equals(Object other) {
            return this == other || other instanceof DefaultUserAgent that && value.equals(that.value);
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(value);
        }

        @Override
        public String toString() {
            return "DefaultUserAgent[" + value + "]";
        }
    }

    /**
     * This request with every resolved secret plaintext removed from what is
     * displayed — URI, query parameters, headers and body — and the fingerprint
     * kept, so pinning still compares what was actually resolved. See
     * {@link RequestRedactor#redactResolvedSecrets(String, Set)}.
     */
    public ResolvedRequest withoutResolvedSecrets(Set<String> resolvedSecrets) {
        if (resolvedSecrets == null || resolvedSecrets.isEmpty()) {
            return this;
        }
        var shownQuery = new LinkedHashMap<String, String>();
        if (queryParams != null) {
            queryParams.forEach((key, value) -> shownQuery.put(key, RequestRedactor.redactResolvedSecrets(value, resolvedSecrets)));
        }
        var shownHeaders = new LinkedHashMap<String, String>();
        if (headers != null) {
            headers.forEach((key, value) -> shownHeaders.put(key, RequestRedactor.redactResolvedSecrets(value, resolvedSecrets)));
        }
        return new ResolvedRequest(method, RequestRedactor.redactResolvedSecrets(uri, resolvedSecrets), queryParams == null ? null : shownQuery,
                headers == null ? null : shownHeaders, RequestRedactor.redactResolvedSecretsInBody(body, resolvedSecrets), fingerprint,
                defaultUserAgent);
    }

    /**
     * This request with the query parameters whose configured literal the
     * configuration read hides replaced in what is displayed; the fingerprint is
     * kept. Only the configured names: an approver still sees a {@code key} that
     * the call took from its arguments.
     */
    public ResolvedRequest withoutConfiguredLiterals(ConfigSecretRedactor.RequestLiterals literals) {
        var shownQuery = queryParams == null ? null : new LinkedHashMap<>(queryParams);
        if (shownQuery != null) {
            shownQuery.replaceAll((name, value) -> literals.queryNames().contains(name) ? RequestRedactor.REDACTED : value);
        }
        return new ResolvedRequest(method, ConfigSecretRedactor.hideQueryValues(uri, literals.queryNames()), shownQuery, headers, body,
                fingerprint, defaultUserAgent);
    }

    /**
     * This request showing {@code body}, the body without its configured literals
     * ({@code ConfiguredBodyMask}), redacted like any other; the fingerprint stays
     * the one of what is sent. {@code null} when the body holds none.
     */
    ResolvedRequest showingBody(String body) {
        return body == null
                ? this
                : new ResolvedRequest(method, uri, queryParams, headers, JsonArgumentRedactor.redactBody(body), fingerprint, defaultUserAgent);
    }

    /** Whether this request was pinned to a fingerprint at gate time. */
    public boolean isPinned() {
        return fingerprint != null;
    }

    /**
     * The canonical encoding that is fingerprinted, up to and including
     * {@code headers}; {@link #canonicalTail} is the rest. In two parts so that a
     * header between them can be left out or put back ({@link DefaultUserAgent}).
     * Stored fingerprints were computed over this encoding: changing it refuses
     * every approval waiting across the upgrade.
     * <p>
     * Length prefixes rather than plain delimiters because a JSON body can contain
     * any separator we might pick: without them, moving a newline from a body into
     * a header value could produce two different requests with one fingerprint.
     * Header names are lowercased and both maps sorted, so ordering and casing —
     * neither of which changes what the request does — cannot change the hash.
     */
    private static String canonicalHead(String method, String uri, Map<String, List<String>> queryParams, Map<String, String> headers) {

        var canonical = new StringBuilder();
        appendField(canonical, "method", method == null ? "" : method.toUpperCase(Locale.ROOT));
        appendField(canonical, "uri", uri);
        for (var entry : queryParams.entrySet()) {
            // One field per value, indexed: a query parameter may legitimately
            // repeat (?tag=a&tag=b), and joining the values into one string would
            // let a single value containing the separator impersonate two — the
            // same field-boundary forgery the length prefixes exist to stop.
            var values = entry.getValue();
            for (int i = 0; i < values.size(); i++) {
                appendField(canonical, "query." + entry.getKey() + "[" + i + "]", values.get(i));
            }
        }
        headers.forEach((name, value) -> appendHeader(canonical, name, value));
        return canonical.toString();
    }

    /** The headers after {@link #canonicalHead}'s, then the body. */
    private static String canonicalTail(Map<String, String> headers, String body) {
        var canonical = new StringBuilder();
        headers.forEach((name, value) -> appendHeader(canonical, name, value));
        appendField(canonical, "body", body);
        return canonical.toString();
    }

    private static void appendHeader(StringBuilder canonical, String name, String value) {
        appendField(canonical, "header." + name, value);
    }

    private static String sha256(String canonical) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(canonical.getBytes(StandardCharsets.UTF_8));
            var hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is mandated by the JLS for every conforming JVM.
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static void appendField(StringBuilder canonical, String name, String value) {
        String safe = value == null ? "" : value;
        canonical.append(name).append(':').append(safe.length()).append(':').append(safe).append('\n');
    }

    /**
     * Sort by name and normalise each value list.
     * <p>
     * Takes the multi-valued shape {@code IRequest#toMap} actually produces
     * ({@code HttpClientWrapper} accumulates repeats into a list), rather than the
     * single-valued one it is tempting to assume: an unchecked cast to
     * {@code Map<String, String>} erases cleanly and then throws a
     * {@link ClassCastException} in here, which the gate-time caller catches and
     * downgrades to "approved unpinned" — silently disabling pinning for every
     * endpoint carrying a query parameter.
     */
    private static Map<String, List<String>> sorted(Map<String, List<String>> values) {
        var result = new TreeMap<String, List<String>>();
        if (values == null) {
            return result;
        }
        values.forEach((key, value) -> {
            if (value == null || value.isEmpty()) {
                // A present-but-valueless parameter (?flag) is not the same request
                // as one that is absent, so it is kept as a single empty value.
                result.put(key, List.of(""));
            } else {
                result.put(key, value.stream().map(v -> v == null ? "" : v).toList());
            }
        });
        return result;
    }

    /**
     * The display form of the query parameters — one redacted string per name,
     * repeats joined.
     * <p>
     * Redacted here and hashed raw above, for the same reason the body is: a
     * credential does show up in a query string ({@code ?api_key=…}), the approver
     * must not be shown it, and collapsing two different credentials to one marker
     * before hashing would let a swapped one pass the pre-execution re-check. The
     * join is display-only and cannot weaken the fingerprint, which uses the
     * per-value structured form.
     */
    private static Map<String, String> displayQuery(Map<String, List<String>> queryParams) {
        var result = new TreeMap<String, String>();
        queryParams.forEach((key, values) -> result.put(key,
                values.stream().map(value -> RequestRedactor.redactQueryParamValue(key, value)).collect(Collectors.joining(", "))));
        return result;
    }

    private static TreeMap<String, String> sortedByLowercasedName(Map<String, String> values) {
        var result = new TreeMap<String, String>();
        if (values != null) {
            values.forEach((key, value) -> result.put(key == null ? "" : key.toLowerCase(Locale.ROOT), value == null ? "" : value));
        }
        return result;
    }
}
