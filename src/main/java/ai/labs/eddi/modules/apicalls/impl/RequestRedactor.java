/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import ai.labs.eddi.engine.httpclient.IRequest;
import ai.labs.eddi.engine.httpclient.IResponse;
import ai.labs.eddi.engine.memory.SecretEncodings;
import ai.labs.eddi.engine.security.CallerIdentityResolver;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import ai.labs.eddi.secrets.sanitize.JsonArgumentRedactor;
import ai.labs.eddi.secrets.sanitize.SecretRedactionFilter;
import ai.labs.eddi.secrets.sanitize.UriRedactor;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.HashMap;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Removes credential material from a resolved request — URI, headers, query
 * parameters and body alike.
 * <p>
 * One definition, two consumers: the debug record written to conversation
 * memory and the approval preview shown to a human. They must not drift — a
 * part redacted in one and not the other is a credential leak through whichever
 * path was forgotten. Each of the three has been that leak at some point, which
 * is why they are all defined here rather than at the call sites.
 */
@ApplicationScoped
public class RequestRedactor {

    /**
     * What a redacted value is replaced with. Re-exported from {@link UriRedactor}
     * so the two never disagree about the marker text —
     * {@code SecretRedactionFilter} keys its "already redacted" guard on it.
     */
    public static final String REDACTED = UriRedactor.REDACTED;

    private final CallerIdentityResolver callerIdentityResolver;

    @Inject
    public RequestRedactor(CallerIdentityResolver callerIdentityResolver) {
        this.callerIdentityResolver = callerIdentityResolver;
    }

    /**
     * Whether a header carries credential material, judged by its name.
     * <p>
     * Delegates to {@link UriRedactor}, which owns the rule now that the export
     * scrubber needs it too. Kept here because this is the name every call site
     * already uses, and because a request redactor without it reads as if headers
     * were no longer checked.
     */
    public static boolean isSensitiveHeaderName(String headerName) {
        return UriRedactor.isSensitiveHeaderName(headerName);
    }

    /**
     * Redact a query parameter's value.
     * <p>
     * Judged by name like a header, and for the same reason: {@code ?api_key=…} or
     * {@code ?access_token=…} is a conventional way to pass a credential, and this
     * value is shown to an approver who is routinely not the person whose turn
     * raised the pause. Value-shape matching backs the name check up so a
     * credential under an unconventional name is still caught.
     */
    public static String redactQueryParamValue(String name, String value) {
        return UriRedactor.redactQueryParamValue(name, value);
    }

    /**
     * Redact a request URI — both its query string and everything before it.
     * <p>
     * The URI was the one field of a resolved request that carried no redaction of
     * any kind, which made it the leak the rest of this class exists to prevent: a
     * credential templated into the path —
     * {@code "/v1/invoices?api_key=${vault:k}"} — is resolved to its live value by
     * {@code ApiCallExecutor#buildRequest} before the URI is ever built, and the
     * same value then appeared REDACTED in {@code queryParams} and PLAINTEXT in
     * {@code uri}, adjacent fields of one JSON object shown to an approver who is
     * routinely not the person whose turn raised the pause.
     * <p>
     * Static and null-tolerant for the same reason as {@link #redactBody}:
     * {@link ResolvedRequest#of} applies it without an executor, keeping
     * "fingerprint the raw, store the redacted" resolved in exactly one place.
     */
    public static String redactUri(String uri) {
        return UriRedactor.redactUri(uri);
    }

    /**
     * Redact one header value.
     * <p>
     * Name matching only catches conventional names, so an unresolved vault
     * reference and a resolved caller token are additionally matched by value —
     * otherwise placing either in an arbitrarily named header would defeat the
     * redaction entirely.
     * <p>
     * The value-shape scan is the last step, and it is the one that closes the
     * asymmetry this class kept for a while: a query parameter and a body both ran
     * through {@link SecretRedactionFilter}, and a header did not. So
     * {@code X-Client-Auth: Bearer eyJhbGciOi…} — a name matching none of the
     * conventional patterns, a value that is not a vault reference and not the
     * current caller's token — was stored and shown to an approver in full, while
     * the identical string one field away in the body was caught. The shape is
     * recognisable and the filter already existed; only the wiring was missing.
     * <p>
     * Note this makes header redaction slightly more aggressive, and headers are
     * deliberately fingerprinted in their REDACTED form (see
     * {@link ResolvedRequest}). Two different secret-shaped values under the same
     * header therefore hash alike — but that is the pre-existing, documented
     * trade-off for headers, not a new one: a caller token legitimately differs
     * between requester and approver, so header values were already excluded from
     * change detection. Gate time and resume time run this same code, so they
     * continue to agree.
     */
    public String redactHeaderValue(String headerName, Object headerValue) {
        // The config-read and export rule as well ("…Key", Cookie): a literal
        // Ocp-Apim-Subscription-Key used to be stored in conversation memory in full.
        if (isSensitiveHeaderName(headerName) || ConfigSecretRedactor.isRuntimeCredentialHeaderName(headerName)) {
            return REDACTED;
        }
        if (headerValue instanceof String value) {
            if (value.contains("${vault:") || value.contains("${eddivault:")) {
                return REDACTED;
            }
            return redactBody(callerIdentityResolver.redactCallerToken(value, REDACTED));
        }
        return headerValue == null ? null : headerValue.toString();
    }

    /** Redact every header in a name-to-value map. */
    public Map<String, String> redactHeaders(Map<String, ?> headers) {
        return redactHeaders(headers, Set.of());
    }

    /**
     * Redact every header in a name-to-value map, treating the named headers as
     * credentials whatever their name or value look like.
     * <p>
     * A header whose value came from a {@code ${connection:name}} is a credential
     * by construction — that is the only thing a connection resolves to — but
     * nothing about it need <em>look</em> like one. The connection owns the header
     * name, and {@code X-Amp-Id} or {@code X-Acme-Key} matches no conventional
     * credential pattern; the value is whatever the provider issued, and an opaque
     * key matches no value shape either. Relying on the heuristics here wrote such
     * a credential to MongoDB and showed it to a HITL approver in full. So the
     * executor, which knows which headers it filled from a connection, says so, and
     * every one of them is redacted unconditionally. Names are compared
     * case-insensitively, as HTTP does.
     *
     * @param connectionOwnedHeaders
     *            the names of headers whose value a connection supplied; may be
     *            {@code null} or empty
     */
    public Map<String, String> redactHeaders(Map<String, ?> headers, Set<String> connectionOwnedHeaders) {
        var redacted = new HashMap<String, String>();
        if (headers == null) {
            return redacted;
        }
        Set<String> owned = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        if (connectionOwnedHeaders != null) {
            owned.addAll(connectionOwnedHeaders);
        }
        for (var entry : headers.entrySet()) {
            String name = entry.getKey();
            if (name != null && owned.contains(name)) {
                redacted.put(name, REDACTED);
                continue;
            }
            redacted.put(name, redactHeaderValue(name, entry.getValue()));
        }
        return redacted;
    }

    /**
     * Redact secret-shaped values out of a request body.
     * <p>
     * A body has no fixed key vocabulary to check by name the way headers do — it
     * is caller-defined JSON, or another format entirely — so this scans by VALUE
     * SHAPE via {@link SecretRedactionFilter} instead: an OpenAI/Anthropic style
     * key, a bearer token, or a vault reference is redacted wherever it appears,
     * independent of which field it sits under. A hand-rolled secret in a
     * generically named field with none of those shapes is not caught — the same
     * limitation this filter already accepts for LLM tool-call arguments
     * ({@code PendingToolCallBatch.PendingToolCall#argumentsRedacted}); reusing it
     * here keeps the two consistent rather than inventing a second, differently
     * effective scheme for the same class of data.
     * <p>
     * Static, unlike the header methods, because it needs no injected state — and
     * so that code without an executor can reach it. This is the copy that is
     * written to conversation memory; the preview an approver decides on
     * ({@link ResolvedRequest#of}) also shows a value whose name is clearly about
     * something else, see {@link JsonArgumentRedactor}.
     */
    public static String redactBody(String body) {
        return JsonArgumentRedactor.redactBodyForRecord(body);
    }

    /**
     * Redact the {@link IRequest#KEY_URI}, {@link IRequest#KEY_HEADERS},
     * {@link IRequest#KEY_QUERY_PARAMS} and {@link IRequest#KEY_BODY} entries of a
     * request map, as produced by {@link IRequest#toMap()}.
     * <p>
     * Each entry is REPLACED with a redacted copy rather than rewritten in place.
     * That distinction is load-bearing for the query parameters:
     * {@code HttpClientWrapper.RequestWrapper#toMap} hands back its live
     * {@code queryParamsMap} rather than a copy, so mutating the nested map would
     * corrupt the request that is about to be sent — while swapping the entry in
     * this (freshly built) outer map cannot.
     */
    public void redactRequestMap(Map<String, Object> requestMap) {
        redactRequestMap(requestMap, Set.of());
    }

    /**
     * {@link #redactRequestMap(Map)}, additionally redacting the headers a
     * connection supplied — see {@link #redactHeaders(Map, Set)}.
     */
    @SuppressWarnings("unchecked")
    public void redactRequestMap(Map<String, Object> requestMap, Set<String> connectionOwnedHeaders) {
        if (requestMap == null) {
            return;
        }
        // The KEY_* constants, not string literals: this map's shape is
        // IRequest#toMap's contract, and a redactor that spells the keys itself is
        // one rename away from silently redacting nothing.
        if (requestMap.get(IRequest.KEY_HEADERS) instanceof Map<?, ?> headers) {
            requestMap.put(IRequest.KEY_HEADERS, redactHeaders((Map<String, ?>) headers, connectionOwnedHeaders));
        }
        // URI, query parameters and body by the configuration read's own rules too, so
        // the record never shows a literal the configuration hides (?key=, "pwd", a
        // password shorter than eight characters).
        requestMap.putAll(ConfigSecretRedactor.redactRecordedRequest(requestMap));
    }

    /**
     * Replace every occurrence of a resolved secret plaintext in {@code text},
     * longest first so one secret contained in another leaves no fragment.
     * <p>
     * This is the by-VALUE complement to the name and shape heuristics above: the
     * executor knows which vault plaintexts it substituted into a request, and an
     * opaque key — a Segment write key, a webhook path — matches no heuristic.
     */
    public static String redactResolvedSecrets(String text, Set<String> resolvedSecrets) {
        if (text == null || resolvedSecrets == null || resolvedSecrets.isEmpty()) {
            return text;
        }
        String redacted = text;
        for (String secret : resolvedSecrets.stream().filter(s -> s != null && !s.isEmpty())
                .sorted(Comparator.comparingInt(String::length).reversed()).toList()) {
            redacted = redacted.replace(secret, REDACTED);
        }
        return redacted;
    }

    /**
     * {@link #redactResolvedSecrets(String, Set)} over the URI, header values,
     * query-parameter values and body of a request map, each entry REPLACED like
     * {@link #redactRequestMap(Map, Set)} does.
     */
    @SuppressWarnings("unchecked")
    public static void redactResolvedSecrets(Map<String, Object> requestMap, Set<String> resolvedSecrets) {
        if (requestMap == null || resolvedSecrets == null || resolvedSecrets.isEmpty()) {
            return;
        }
        if (requestMap.get(IRequest.KEY_URI) instanceof String uri) {
            requestMap.put(IRequest.KEY_URI, redactResolvedSecrets(uri, resolvedSecrets));
        }
        if (requestMap.get(IRequest.KEY_HEADERS) instanceof Map<?, ?> headers) {
            var redacted = new HashMap<String, Object>();
            ((Map<String, ?>) headers).forEach((name, value) -> redacted.put(name,
                    value == null ? null : redactResolvedSecrets(value.toString(), resolvedSecrets)));
            requestMap.put(IRequest.KEY_HEADERS, redacted);
        }
        if (requestMap.get(IRequest.KEY_QUERY_PARAMS) instanceof Map<?, ?> queryParams) {
            var redacted = new HashMap<String, Object>();
            ((Map<String, ?>) queryParams).forEach((name, value) -> redacted.put(name, value instanceof List<?> values
                    ? values.stream().map(v -> v == null ? null : redactResolvedSecrets(v.toString(), resolvedSecrets)).toList()
                    : value == null ? null : redactResolvedSecrets(value.toString(), resolvedSecrets)));
            requestMap.put(IRequest.KEY_QUERY_PARAMS, redacted);
        }
        if (requestMap.get(IRequest.KEY_BODY) instanceof String body) {
            requestMap.put(IRequest.KEY_BODY, redactResolvedSecretsInBody(body, resolvedSecrets));
        }
    }

    /**
     * {@link #redactResolvedSecrets(String, Set)} for a request body. Where the
     * value was a JSON number, the marker is put in quotes, so that a valid body
     * stays one and can still be read, and redacted, field by field.
     */
    static String redactResolvedSecretsInBody(String body, Set<String> resolvedSecrets) {
        String redacted = redactResolvedSecrets(body, resolvedSecrets);
        return body == null || redacted.equals(body) || !ConfigSecretRedactor.isJsonBody(body) ? redacted : quoteBareMarkers(redacted);
    }

    /** One pass: every value outside a string that holds the marker is quoted. */
    private static String quoteBareMarkers(String json) {
        var out = new StringBuilder(json.length() + 16);
        int at = 0;
        while (at < json.length()) {
            int start = at;
            char c = json.charAt(at);
            if (c == '"') {
                at++;
                while (at < json.length() && json.charAt(at) != '"') {
                    at += json.charAt(at) == '\\' ? 2 : 1;
                }
                at = Math.min(at + 1, json.length());
                out.append(json, start, at);
            } else if (isJsonPunctuation(c)) {
                out.append(c);
                at++;
            } else {
                while (at < json.length() && json.charAt(at) != '"' && !isJsonPunctuation(json.charAt(at))) {
                    at++;
                }
                String bare = json.substring(start, at);
                out.append(bare.contains(REDACTED) ? '"' + bare + '"' : bare);
            }
        }
        return out.toString();
    }

    private static boolean isJsonPunctuation(char c) {
        return c == '{' || c == '}' || c == '[' || c == ']' || c == ',' || c == ':' || Character.isWhitespace(c);
    }

    /**
     * How long a body may be in a log line before it is cut, matching
     * {@code HttpClientWrapper.truncateAndClean}.
     */
    private static final int LOG_BODY_LIMIT = 150;

    /**
     * A request formatted for a log line, with every resolved secret plaintext
     * removed BEFORE the line is built.
     * <p>
     * Order is the whole point. {@code RequestWrapper.toString()} normalises
     * newlines to spaces and truncates the body to {@value #LOG_BODY_LIMIT}
     * characters, so redacting its output by exact value misses a secret that
     * contains a newline (a PEM key) or that straddles the cut — part or all of the
     * plaintext then survives into the log. This reads the request's RAW components
     * ({@link IRequest#toMap()}), redacts those, and normalises afterwards.
     * <p>
     * Headers are deliberately absent, exactly as they are from
     * {@code RequestWrapper.toString()}: the credential a request carries is
     * usually a header, and a log line is the one place that never needed them.
     *
     * @param request
     *            the request to describe; {@code null} yields {@code "null"}
     * @param resolvedSecrets
     *            the plaintexts the build substituted, from
     *            {@code ApiCallExecutor.BuiltRequest#resolvedSecrets}
     * @return a single-line, redacted description of the request
     */
    public static String safeRequestLog(IRequest request, Set<String> resolvedSecrets) {
        return safeRequestLog(request, resolvedSecrets, null);
    }

    /**
     * As {@link #safeRequestLog(IRequest, Set)}, with the body the executor shows
     * for the request; {@code null} when there is none, and the one sent is judged.
     */
    static String safeRequestLog(IRequest request, Set<String> resolvedSecrets, ApiCallExecutor.ShownBody shownBody) {
        if (request == null) {
            return "null";
        }
        Map<String, Object> raw;
        try {
            raw = request.toMap();
        } catch (RuntimeException notDescribable) {
            raw = null;
        }
        if (raw == null) {
            // No raw view to work from. Redacting the formatted string is what this
            // method exists to improve on, but it is still strictly better than not
            // redacting at all.
            return redactResolvedSecrets(request.toString(), resolvedSecrets);
        }
        // As the request record: by name, which also covers a configured literal too
        // short to be searched for, then by value.
        Map<String, Object> described = ConfigSecretRedactor.redactRecordedRequest(shownBody == null ? raw : shownBody.in(raw));
        redactResolvedSecrets(described, resolvedSecrets);
        String uri = asString(described.get(IRequest.KEY_URI));
        String method = asString(described.get(IRequest.KEY_METHOD));
        String queryParams = asString(described.get(IRequest.KEY_QUERY_PARAMS));
        String body = truncateAndClean(asString(described.get(IRequest.KEY_BODY)));
        return "Request{uri=" + uri + ", method=" + method + ", requestBody=\"" + body + "\", queryParams=" + queryParams + "}";
    }

    /**
     * The response counterpart of {@link #safeRequestLog}: status, status message,
     * body and headers, with every plaintext the request substituted removed and
     * credential-named headers masked, redacted BEFORE the body is cut to log
     * length so a truncation cannot leave a fragment that no longer matches.
     * <p>
     * {@code IResponse.toString()} used to be logged at INFO for every call, and a
     * server that rejects a credential routinely echoes it in the body.
     *
     * @param resolvedSecrets
     *            the plaintexts the request carried, from
     *            {@code ApiCallExecutor.BuiltRequest#resolvedSecrets}
     */
    public static String safeResponseLog(IResponse response, Set<String> resolvedSecrets) {
        if (response == null) {
            return "null";
        }
        Set<String> needles = SecretEncodings.withEncodedForms(resolvedSecrets, ApiCallExecutor.MIN_SUCCESS_BODY_REDACTION_LENGTH);
        String message = redactResolvedSecrets(response.getHttpCodeMessage(), needles);
        String body = truncateAndClean(redactResolvedSecrets(response.getContentAsString(), needles));
        Map<String, String> headers = null;
        if (response.getHttpHeader() != null) {
            headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            for (var header : response.getHttpHeader().entrySet()) {
                String value = isSensitiveHeaderName(header.getKey()) || "set-cookie".equalsIgnoreCase(header.getKey())
                        ? REDACTED
                        : redactResolvedSecrets(header.getValue(), needles);
                headers.put(header.getKey(), value);
            }
        }
        return "Response{httpCode=" + response.getHttpCode() + ", httpCodeMessage=\"" + message + "\", responseBody=\"" + body
                + "\", httpHeader=" + headers + "}";
    }

    private static String asString(Object value) {
        return value == null ? null : value.toString();
    }

    /**
     * One line, bounded in length — the same shape
     * {@code HttpClientWrapper.truncateAndClean} produces, applied only AFTER
     * redaction.
     */
    private static String truncateAndClean(String text) {
        if (text == null) {
            return null;
        }
        String cleaned = text.replaceAll("\\r?\\n", " ");
        return cleaned.length() > LOG_BODY_LIMIT ? cleaned.substring(0, LOG_BODY_LIMIT) + "..." : cleaned;
    }
}
