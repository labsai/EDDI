/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.httpclient;

import java.util.Map;
import java.util.concurrent.TimeUnit;

public interface IRequest {
    IRequest setBasicAuthentication(String username, String password, String realm, boolean preemptive);

    IRequest setQueryParam(String key, String value);

    IRequest setUserAgent(String userAgent);

    IRequest setHttpHeader(String headerName, String value);

    IRequest setBodyEntity(String content, String encoding, String contentType);

    IRequest setMaxResponseSize(int byteSize);

    IRequest setTimeout(long timeout, TimeUnit timeUnit);

    /**
     * Enable or disable automatic HTTP redirect following for this request.
     * <p>
     * SSRF-protected callers disable redirects to prevent a
     * {@code 3xx → internal host} bypass of URL validation. This is intentionally
     * <b>not</b> a default no-op: any {@link IRequest} implementation must honour
     * it (or explicitly throw) so a new client cannot silently re-enable the
     * redirect bypass — it fails closed at compile time instead.
     */
    IRequest setFollowRedirects(boolean follow);

    IResponse send() throws HttpRequestException;

    /** Key of the fully-resolved target URI in {@link #toMap()}. */
    String KEY_URI = "uri";
    /** Key of the HTTP method name in {@link #toMap()}. */
    String KEY_METHOD = "method";
    /**
     * Key of the headers map in {@link #toMap()}.
     * <p>
     * Read the values as {@code Object}, not {@code String}: the default
     * implementation happens to store strings, but this interface has other
     * implementations and nothing enforces it — which is why
     * {@code RequestRedactor#redactHeaders} takes {@code Map<String, ?>} and
     * coerces. The neighbouring {@link #KEY_QUERY_PARAMS} documented a narrower
     * type than it delivered and that produced a real defect; this one is
     * deliberately stated loosely rather than optimistically.
     */
    String KEY_HEADERS = "headers";
    /**
     * Key of the query parameters in {@link #toMap()}.
     * <p>
     * The value is a {@code Map<String, List<String>>}, not a
     * {@code Map<String, String>}: a parameter may legitimately repeat
     * ({@code ?tag=a&tag=b}) and the default implementation accumulates repeats
     * into a list. Reading it back through a single-valued cast compiles and erases
     * cleanly, then throws a {@link ClassCastException} at first use — see
     * {@code ApiCallExecutor#normalizeQueryParams}, which tolerates both shapes
     * rather than trusting either.
     */
    String KEY_QUERY_PARAMS = "queryParams";
    /** Key of the request body in {@link #toMap()}; absent when there is none. */
    String KEY_BODY = "body";
    /** Key of the User-Agent header in {@link #toMap()}; absent when unset. */
    String KEY_USER_AGENT = "userAgent";

    /**
     * The request as a plain map, keyed by the {@code KEY_*} constants above.
     * <p>
     * <b>Header values are live</b> — resolved secrets and bearer tokens included.
     * Anything that persists or displays this must redact it first
     * ({@code RequestRedactor}).
     */
    Map<String, Object> toMap();

    /**
     * The User-Agent the client put on this request by itself, or {@code null} once
     * a caller set one (whatever its value) or when the client has no default.
     * <p>
     * The default names the running EDDI release, so it changes with every upgrade
     * while the request it is on stays the same; {@code ApiCallExecutor#resolve}
     * uses this to keep it out of the approval fingerprint. {@code null} is the
     * strict answer: the header is then treated as configured, and pinned.
     */
    default String getDefaultUserAgent() {
        return null;
    }

    void send(ICompleteListener completeListener) throws HttpRequestException;

    class HttpRequestException extends Exception {
        public HttpRequestException(String message) {
            super(message);
        }

        public HttpRequestException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
