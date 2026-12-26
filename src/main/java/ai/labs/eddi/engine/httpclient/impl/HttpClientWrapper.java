/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.httpclient.impl;

import ai.labs.eddi.engine.httpclient.ICompleteListener;
import ai.labs.eddi.engine.httpclient.IHttpClient;
import ai.labs.eddi.engine.httpclient.IRequest;
import ai.labs.eddi.engine.httpclient.IResponse;
import ai.labs.eddi.engine.tracing.TracePropagation;
import io.vertx.core.AsyncResult;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.MultiMap;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.streams.WriteStream;
import io.vertx.ext.web.client.HttpRequest;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.codec.BodyCodec;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@ApplicationScoped
public class HttpClientWrapper implements IHttpClient {
    // The toMap() key names live on IRequest: they are part of that method's
    // contract, and readers of the map (RequestRedactor, ApiCallExecutor#resolve)
    // must key off the same constants rather than re-spelling the strings.
    private static final String KEY_URI = IRequest.KEY_URI;
    private static final String KEY_METHOD = IRequest.KEY_METHOD;
    private static final String KEY_HEADERS = IRequest.KEY_HEADERS;
    private static final String KEY_QUERY_PARAMS = IRequest.KEY_QUERY_PARAMS;
    private static final String KEY_BODY = IRequest.KEY_BODY;
    private static final String KEY_USER_AGENT = IRequest.KEY_USER_AGENT;
    private static final String HEADER_USER_AGENT = "User-Agent";
    private static final String KEY_LOGICAL_AND = "&";
    private static final String KEY_EQUALS = "=";
    private static final String KEY_MAX_LENGTH = "maxLength";
    private static final int TEXT_LIMIT = 150;
    private final WebClient webClient;
    private final String userAgent;
    private static final Logger log = Logger.getLogger(HttpClientWrapper.class);

    /**
     * Adds the W3C trace headers at send time. Field-injected and null-tolerant:
     * unit tests build this wrapper by hand, and null means no propagation.
     */
    @Inject
    TracePropagation tracePropagation;

    @Inject
    public HttpClientWrapper(VertxHttpClient httpClient, @ConfigProperty(name = "systemRuntime.projectDomain") String projectDomain,
            @ConfigProperty(name = "systemRuntime.projectVersion") String projectVersion) {
        this.webClient = httpClient.getWebClient();
        this.userAgent = projectDomain.toUpperCase() + "/" + projectVersion;
    }

    @Override
    public IRequest newRequest(URI uri) {
        return newRequest(uri, Method.GET);
    }

    @Override
    public IRequest newRequest(URI uri, Method method) {
        HttpMethod vertxMethod = HttpMethod.valueOf(method.name());
        // WebClient's requestAbs handles absolute URIs
        HttpRequest<Buffer> request = webClient.requestAbs(vertxMethod, uri.toString());
        request.putHeader(HEADER_USER_AGENT, userAgent);

        return new RequestWrapper(uri, request, vertxMethod);
    }

    /**
     * Performs the actual piped send: streams the response body into {@code sink}
     * (size-capped) and hands the response — sans body, which lives in the sink —
     * to {@code responseHandler}. Package-private and on the outer class so a unit
     * test can stub the transport (the one part that needs a real Vert.x exchange)
     * while still exercising the real {@code doSend}/{@code handleResponse} logic
     * through {@code responseHandler} and {@code sink}.
     */
    void executePipedSend(HttpRequest<Buffer> vertxRequest, Buffer body, CappedBufferSink sink,
                          Handler<AsyncResult<HttpResponse<Void>>> responseHandler) {
        HttpRequest<Void> piped = vertxRequest.as(BodyCodec.pipe(sink, false));
        if (body != null) {
            piped.sendBuffer(body).onComplete(responseHandler);
        } else {
            piped.send().onComplete(responseHandler);
        }
    }

    /**
     * {@code request} with the current W3C trace context added, or {@code request}
     * itself when there is nothing to add — propagation off, no valid span, or the
     * agent author configured a trace header (never overwritten).
     *
     * <p>
     * Added to a {@link HttpRequest#copy() copy}, never to the request the
     * {@code RequestWrapper} holds: {@code toMap()} is the record of the call that
     * goes into conversation memory and into a gated call's approval fingerprint,
     * and a trace id that differs on every send would make a human-approved call
     * fail its own fingerprint on resume.
     * </p>
     *
     * <p>
     * Quarkus' Vert.x HTTP client tracer is switched off for this client
     * ({@code TracingPolicy.IGNORE} in {@code HttpClientModule}), so this explicit
     * header is the only trace context the request carries: nothing re-injects one
     * onto a cross-origin redirect hop after the redirect handler stripped it.
     * Called on the sending thread, where the tool's span is current.
     * </p>
     */
    static HttpRequest<Buffer> withTraceContext(HttpRequest<Buffer> request, TracePropagation propagation) {
        if (propagation == null) {
            return request;
        }
        Map<String, String> traceHeaders = propagation.headersMissingFrom(name -> request.headers().contains(name));
        if (traceHeaders.isEmpty()) {
            return request;
        }
        HttpRequest<Buffer> traced = request.copy();
        traceHeaders.forEach(traced::putHeader);
        return traced;
    }

    /**
     * Wrapper for Vert.x HttpRequest.
     * <p>
     * <b>Note:</b> This class is stateful and wraps a mutable {@link HttpRequest}.
     * It is designed to be used for a single request configuration and execution.
     * Reusing an instance of this class for multiple {@code send()} calls may
     * result in accumulated headers or query parameters.
     */
    private class RequestWrapper implements IRequest {
        private final URI uri;
        private final HttpRequest<Buffer> request;
        private final HttpMethod method;
        private int maxLength = 8 * 1024 * 1024;
        private String requestBody;
        private String requestEncoding;
        private long currentTimeout = 60000; // Default timeout fallback
        /** Set once a caller put a User-Agent of its own on the request. */
        private boolean userAgentConfigured;
        private final Map<String, List<String>> queryParamsMap = new HashMap<>();

        RequestWrapper(URI uri, HttpRequest<Buffer> request, HttpMethod method) {
            this.uri = uri;
            this.request = request;
            this.method = method;

            // Parse initial query params from the RAW query, decoding exactly once.
            //
            // uri.getQuery() hands back an ALREADY-decoded string, so splitting and
            // decoding that decoded it a second time. For "?q=100%25&r=a%2Bb&s=a%26b"
            // getQuery() yields "q=100%&r=a+b&s=a&b", and then: "100%" made URLDecoder
            // throw ("Incomplete trailing escape (%) pattern"), which escaped this
            // constructor and failed the whole ApiCallsTask turn for a perfectly valid
            // URI; "a+b" silently became "a b"; and "a&b" split into two parameters.
            // The raw query keeps every escape intact so one decode is correct, and
            // splitting on the raw '&' only splits real separators.
            String query = uri.getRawQuery();
            if (query != null && !query.isEmpty()) {
                String[] pairs = query.split(KEY_LOGICAL_AND);
                for (String pair : pairs) {
                    int idx = pair.indexOf(KEY_EQUALS);
                    String key = idx > 0 ? pair.substring(0, idx) : pair;
                    String value = idx > 0 && pair.length() > idx + 1 ? pair.substring(idx + 1) : null;

                    key = decodeQueryComponent(key);
                    value = decodeQueryComponent(value);

                    queryParamsMap.computeIfAbsent(key, k -> new ArrayList<>()).add(value);
                }
            }
        }

        /**
         * Percent-decode one raw query component. A component the JDK refuses to decode
         * (a stray '%' that is not a valid escape) is kept verbatim rather than thrown:
         * this map is a RECORD of the request for conversation memory and the
         * approval-preview fingerprint, and the request itself is sent from the
         * untouched URI. Failing to describe a request must never fail the request.
         */
        private String decodeQueryComponent(String raw) {
            if (raw == null) {
                return null;
            }
            try {
                return URLDecoder.decode(raw, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                log.debug("Could not percent-decode a query component; recording it verbatim", e);
                return raw;
            }
        }

        @Override
        public IRequest setBasicAuthentication(String username, String password, String realm, boolean preemptive) {
            if (!preemptive) {
                log.warn("Non-preemptive authentication is not supported with Vert.x WebClient; falling back to preemptive.");
            }
            request.basicAuthentication(username, password);
            return this;
        }

        public IRequest setHttpHeader(String headerName, String value) {
            request.putHeader(headerName, value);
            if (HEADER_USER_AGENT.equalsIgnoreCase(headerName)) {
                userAgentConfigured = true;
            }
            return this;
        }

        @Override
        public IRequest setQueryParam(String key, String value) {
            request.addQueryParam(key, value);
            queryParamsMap.computeIfAbsent(key, k -> new ArrayList<>()).add(value);
            return this;
        }

        @Override
        public IRequest setUserAgent(String userAgent) {
            request.putHeader(HEADER_USER_AGENT, userAgent);
            userAgentConfigured = true;
            return this;
        }

        @Override
        public String getDefaultUserAgent() {
            return userAgentConfigured ? null : userAgent;
        }

        @Override
        public IRequest setBodyEntity(String content, String encoding, String contentType) {
            this.requestBody = content;
            this.requestEncoding = encoding;

            if (contentType != null && encoding != null) {
                request.putHeader("Content-Type", contentType + "; charset=" + encoding);
            } else if (contentType != null) {
                request.putHeader("Content-Type", contentType);
            }
            return this;
        }

        @Override
        public IRequest setMaxResponseSize(int maxLength) {
            this.maxLength = maxLength;
            // Enforced while the body streams: doSend pipes the response into a
            // CappedBufferSink that fails the transfer once it would exceed maxLength,
            // rather than buffering the whole body and measuring it afterwards.
            return this;
        }

        @Override
        public IRequest setTimeout(long timeout, TimeUnit timeUnit) {
            long timeoutMillis = timeUnit.toMillis(timeout);
            this.currentTimeout = timeoutMillis;
            request.timeout(timeoutMillis);
            return this;
        }

        @Override
        public IRequest setFollowRedirects(boolean follow) {
            request.followRedirects(follow);
            return this;
        }

        @Override
        public IResponse send() throws HttpRequestException {
            CompletableFuture<IResponse> future = new CompletableFuture<>();

            doSend(ar -> {
                if (ar.succeeded()) {
                    future.complete(ar.result());
                } else {
                    future.completeExceptionally(ar.cause());
                }
            });

            try {
                // Use a timeout slightly larger than the request timeout to ensure we don't
                // block indefinitely
                // if the callback never fires (though Vert.x should handle the timeout).
                return future.get(currentTimeout + 1000, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                throw new HttpRequestException("Request timed out while waiting for response", e);
            } catch (InterruptedException | ExecutionException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                Throwable cause = (e instanceof ExecutionException && e.getCause() != null) ? e.getCause() : e;
                throw new HttpRequestException(cause.getLocalizedMessage(), cause);
            }
        }

        private void doSend(Handler<AsyncResult<IResponse>> handler) {
            HttpRequest<Buffer> outgoing = withTraceContext(request, tracePropagation);
            // Stream the response into a size-capped sink instead of buffering the
            // whole body and checking the length afterwards. A body that exceeds
            // maxLength fails the sink mid-stream, so the transfer is aborted rather
            // than pulled fully into memory first.
            CappedBufferSink sink = new CappedBufferSink(maxLength);
            Handler<AsyncResult<HttpResponse<Void>>> responseHandler = ar -> handleResponse(ar, sink, handler);
            if (requestBody != null) {
                Buffer buffer;
                try {
                    buffer = requestEncoding != null ? Buffer.buffer(requestBody, requestEncoding) : Buffer.buffer(requestBody);
                } catch (IllegalArgumentException e) {
                    handler.handle(Future.failedFuture(new HttpRequestException("Invalid encoding: " + requestEncoding, e)));
                    return;
                }
                executePipedSend(outgoing, buffer, sink, responseHandler);
            } else {
                executePipedSend(outgoing, null, sink, responseHandler);
            }
        }

        private void handleResponse(AsyncResult<HttpResponse<Void>> ar, CappedBufferSink sink,
                                    Handler<AsyncResult<IResponse>> handler) {
            if (ar.succeeded()) {
                HttpResponse<Void> response = ar.result();
                // A declared Content-Length over the cap is rejected up front for a
                // clear message; the sink enforces the same bound for chunked or
                // mis-declared bodies while they stream.
                String contentLengthHeader = response.getHeader("Content-Length");
                if (contentLengthHeader != null) {
                    try {
                        long contentLength = Long.parseLong(contentLengthHeader);
                        if (contentLength > maxLength) {
                            String message = String.format("Response Content-Length %d exceeds maximum allowed length %d", contentLength, maxLength);
                            log.warn(message);
                            handler.handle(Future.failedFuture(new IResponse.HttpResponseException(message)));
                            return;
                        }
                    } catch (NumberFormatException e) {
                        // Ignore invalid content-length
                    }
                }

                Buffer body = sink.captured();
                ResponseWrapper responseWrapper = new ResponseWrapper();
                if (body != null && body.length() > 0) {
                    responseWrapper.setContentAsString(body.toString());
                } else {
                    responseWrapper.setContentAsString("");
                }

                responseWrapper.setHttpCode(response.statusCode());
                responseWrapper.setHttpCodeMessage(response.statusMessage());
                responseWrapper.setHttpHeader(convertHeaderToMap(response.headers()));
                handler.handle(Future.succeededFuture(responseWrapper));
            } else {
                Throwable cause = ar.cause();
                if (cause instanceof ResponseSizeExceededException) {
                    log.warn(cause.getMessage());
                    handler.handle(Future.failedFuture(new IResponse.HttpResponseException(cause.getMessage())));
                } else {
                    handler.handle(Future.failedFuture(cause));
                }
            }
        }

        @Override
        public Map<String, Object> toMap() {
            Map<String, Object> map = new HashMap<>();

            // Add URI and HTTP method
            map.put(KEY_URI, uri.toString());
            map.put(KEY_METHOD, method.name());

            // Add headers
            Map<String, String> headers = new HashMap<>();
            request.headers().forEach(entry -> headers.put(entry.getKey(), entry.getValue()));
            map.put(KEY_HEADERS, headers);

            // Add query parameters
            map.put(KEY_QUERY_PARAMS, queryParamsMap);

            // Add body if present
            if (requestBody != null) {
                map.put(KEY_BODY, requestBody);
            }

            // Add user agent
            String userAgent = request.headers().get(HEADER_USER_AGENT);
            if (userAgent != null) {
                map.put(KEY_USER_AGENT, userAgent);
            }

            // Add other relevant details
            map.put(KEY_MAX_LENGTH, maxLength);

            return map;
        }

        @Override
        public void send(final ICompleteListener completeListener) {
            doSend(ar -> {
                if (ar.succeeded()) {
                    try {
                        completeListener.onComplete(ar.result());
                    } catch (IResponse.HttpResponseException e) {
                        log.error(e.getLocalizedMessage(), e);
                    }
                } else {
                    // By type and address only: the client's own message quotes the request
                    // line, query string included, and a query parameter can hold a resolved
                    // secret.
                    String failure = ar.cause().getClass().getSimpleName();
                    log.errorf("Asynchronous request failed: %s for %s %s", failure, method, originOf(uri));
                    // Notify listener of failure via a synthetic 503 response.
                    ResponseWrapper errorResponse = new ResponseWrapper();
                    errorResponse.setHttpCode(503);
                    errorResponse.setHttpCodeMessage("Service Unavailable: " + failure);
                    errorResponse.setContentAsString("");
                    errorResponse.setHttpHeader(Collections.emptyMap());
                    try {
                        completeListener.onComplete(errorResponse);
                    } catch (IResponse.HttpResponseException e) {
                        log.error("Error while calling onComplete with error response", e);
                    }
                }
            });
        }

        /** Scheme, host and port of {@code uri}; a path can hold a secret as well. */
        private static String originOf(URI uri) {
            return uri == null ? "" : uri.getScheme() + "://" + uri.getHost() + (uri.getPort() < 0 ? "" : ":" + uri.getPort());
        }

        @Override
        public String toString() {
            String requestBodyTruncated = truncateAndClean(this.requestBody);

            return String.format("RequestWrapper{uri=%s, method=%s, requestBody=\"%s\", maxLength=%d, queryParams=%s}", uri, method,
                    requestBodyTruncated, maxLength, queryParamsMap);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o)
                return true;
            if (o == null || getClass() != o.getClass())
                return false;
            RequestWrapper that = (RequestWrapper) o;
            return maxLength == that.maxLength && currentTimeout == that.currentTimeout && Objects.equals(uri, that.uri)
                    && Objects.equals(request, that.request) && Objects.equals(method, that.method)
                    && Objects.equals(requestBody, that.requestBody) && Objects.equals(requestEncoding, that.requestEncoding)
                    && Objects.equals(queryParamsMap, that.queryParamsMap);
        }

        @Override
        public int hashCode() {
            return Objects.hash(uri, request, method, maxLength, requestBody, requestEncoding, currentTimeout, queryParamsMap);
        }
    }

    /** Raised by {@link CappedBufferSink} when a streamed body exceeds the cap. */
    static final class ResponseSizeExceededException extends RuntimeException {
        ResponseSizeExceededException(String message) {
            super(message);
        }
    }

    /**
     * A {@link WriteStream} that accumulates the response body into a buffer and
     * fails the stream as soon as it would exceed {@code maxLength}, so an
     * over-sized or endlessly-streaming response is aborted while it arrives rather
     * than buffered whole and rejected afterwards.
     */
    static final class CappedBufferSink implements WriteStream<Buffer> {
        private final long maxLength;
        private final Buffer captured = Buffer.buffer();
        private boolean exceeded;
        private Handler<Throwable> exceptionHandler;

        CappedBufferSink(long maxLength) {
            this.maxLength = maxLength;
        }

        Buffer captured() {
            return captured;
        }

        @Override
        public WriteStream<Buffer> exceptionHandler(Handler<Throwable> handler) {
            this.exceptionHandler = handler;
            return this;
        }

        @Override
        public Future<Void> write(Buffer data) {
            if (exceeded) {
                return Future.failedFuture(sizeError());
            }
            if (captured.length() + (long) data.length() > maxLength) {
                exceeded = true;
                ResponseSizeExceededException error = sizeError();
                if (exceptionHandler != null) {
                    exceptionHandler.handle(error);
                }
                return Future.failedFuture(error);
            }
            captured.appendBuffer(data);
            return Future.succeededFuture();
        }

        @Override
        public Future<Void> end() {
            return Future.succeededFuture();
        }

        @Override
        public WriteStream<Buffer> setWriteQueueMaxSize(int maxSize) {
            return this;
        }

        @Override
        public boolean writeQueueFull() {
            return false;
        }

        @Override
        public WriteStream<Buffer> drainHandler(Handler<Void> handler) {
            return this;
        }

        private ResponseSizeExceededException sizeError() {
            return new ResponseSizeExceededException(
                    String.format("Response body exceeds maximum allowed length %d", maxLength));
        }
    }

    private static class ResponseWrapper implements IResponse {
        private String contentAsString;
        private int httpCode;
        private String httpCodeMessage;
        private Map<String, String> httpHeader;

        @Override
        public String toString() {
            String contentAsStringTruncated = truncateAndClean(this.contentAsString);

            String httpHeaderString = httpHeader != null ? httpHeader.toString() : null;

            return String.format("ResponseWrapper{httpCode=%d, httpCodeMessage=\"%s\", responseBody=\"%s\", httpHeader=%s}", httpCode,
                    httpCodeMessage, contentAsStringTruncated, httpHeaderString);
        }

        public String getContentAsString() {
            return contentAsString;
        }

        public void setContentAsString(String contentAsString) {
            this.contentAsString = contentAsString;
        }

        public int getHttpCode() {
            return httpCode;
        }

        public void setHttpCode(int httpCode) {
            this.httpCode = httpCode;
        }

        public String getHttpCodeMessage() {
            return httpCodeMessage;
        }

        public void setHttpCodeMessage(String httpCodeMessage) {
            this.httpCodeMessage = httpCodeMessage;
        }

        public Map<String, String> getHttpHeader() {
            return httpHeader;
        }

        public void setHttpHeader(Map<String, String> httpHeader) {
            this.httpHeader = httpHeader;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o)
                return true;
            if (o == null || getClass() != o.getClass())
                return false;
            ResponseWrapper that = (ResponseWrapper) o;
            return httpCode == that.httpCode && Objects.equals(contentAsString, that.contentAsString)
                    && Objects.equals(httpCodeMessage, that.httpCodeMessage) && Objects.equals(httpHeader, that.httpHeader);
        }

        @Override
        public int hashCode() {
            return Objects.hash(contentAsString, httpCode, httpCodeMessage, httpHeader);
        }
    }

    // Package-private for testability (HttpClientWrapperTest)
    static String truncateAndClean(String text) {
        if (text == null) {
            return null;
        }

        text = text.replaceAll("\\r?\\n", " ");
        if (text.length() > TEXT_LIMIT) {
            text = text.substring(0, TEXT_LIMIT) + "...";
        }

        return text;
    }

    /**
     * Response headers as a map, looked up case-INSENSITIVELY.
     * <p>
     * HTTP field names are case-insensitive by specification, and HTTP/2 mandates
     * lowercase on the wire — so the same endpoint answers {@code Location} over h1
     * and {@code location} over h2. A plain {@link HashMap} made that difference
     * load-bearing, and this codebase was already losing on it:
     * {@code ApiCallExecutor} looks the content type up as the literal
     * {@code "Content-Type"}, so against a lowercase-header response it found
     * nothing, took the {@code <not-present>} branch, and stored every JSON body as
     * a raw String instead of parsed JSON.
     * <p>
     * A {@link TreeMap} with {@link String#CASE_INSENSITIVE_ORDER} keeps the casing
     * the server actually sent — anything serializing this map still shows the real
     * header names — while making {@code get} agree with the specification. Callers
     * templating a header by name ({@code {tool_responseHeaders.Location}}) gain
     * the same tolerance.
     * <p>
     * Repeated headers still collapse to the last value, unchanged: this returns
     * one value per name, and a multi-value accessor would be a different method
     * with different callers.
     * <p>
     * Package-private for testability (HttpClientWrapperTest).
     */
    static Map<String, String> convertHeaderToMap(MultiMap headers) {
        Map<String, String> httpHeader = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (Map.Entry<String, String> header : headers) {
            httpHeader.put(header.getKey(), header.getValue());
        }
        return httpHeader;
    }
}
