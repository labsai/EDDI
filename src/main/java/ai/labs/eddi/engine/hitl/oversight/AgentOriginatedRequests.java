/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.hitl.oversight;

import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The one answer to "did an agent's own tool call make this request?", shared
 * by the REST filter ({@code AgentOriginatedRequestFilter}) and the MCP tools
 * that decide a HITL pause.
 * <p>
 * A request carries {@link AgentCallMarker#HEADER} when the engine sent it on
 * an agent's behalf — an httpcall or an MCP client call aimed at this
 * deployment, or any request carrying a released {@code ${caller:token}}. The
 * REST filter reads the header from the JAX-RS request. An MCP tool runs inside
 * the MCP server, which the filter never sees, and calls the services
 * in-process; it reads the header here instead: quarkus-mcp-server's
 * {@code StreamableHttpMcpMessageHandler} sets {@link CurrentVertxRequest} to
 * the inbound {@code /mcp} request whenever it activates the request context
 * for a message, so the header of the very HTTP request that carried the tool
 * call is available to the tool.
 *
 * @since 6.7.0
 */
@ApplicationScoped
public class AgentOriginatedRequests {

    private static final Logger LOGGER = Logger.getLogger(AgentOriginatedRequests.class);

    /** The refusal text for a HITL decision, REST and MCP alike. */
    public static final String DECISION_REFUSAL = "This request was made by an agent's tool call; deciding a paused conversation is a "
            + "human action";

    private final CurrentVertxRequest currentVertxRequest;

    @Inject
    public AgentOriginatedRequests(CurrentVertxRequest currentVertxRequest) {
        this.currentVertxRequest = currentVertxRequest;
    }

    /**
     * Whether {@code canonicalPath} (lower case, no matrix parameters, no repeated
     * slashes) is exactly an endpoint that records a human's decision on a HITL
     * pause: {@code agents/{id}/resume} (and {@code /stream}), or
     * {@code groups/{id}/conversations/{id}/approve} (and {@code /stream}) and
     * {@code /human-input}. An identifier may span several segments (an id whose
     * {@code %2F} was decoded).
     * <p>
     * Walks the segments once. A regular expression with two open-ended identifier
     * groups backtracks polynomially on a path made of repeated
     * {@code a/conversations/}, and the path is the caller's to choose.
     */
    public static boolean isDecisionPath(String canonicalPath) {
        if (canonicalPath == null) {
            return false;
        }
        String[] segments = segmentsOf(canonicalPath);
        int n = segments.length;
        if (n >= 3 && "agents".equals(segments[0])) {
            return "resume".equals(segments[n - 1]) || n >= 4 && "stream".equals(segments[n - 1]) && "resume".equals(segments[n - 2]);
        }
        if (n >= 5 && "groups".equals(segments[0])) {
            int decision = decisionIndex(segments);
            for (int i = 2; i <= decision - 2; i++) {
                if ("conversations".equals(segments[i])) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Whether {@code decodedUri} (decoded, lower case; a whole URI or a path) names
     * such an endpoint: {@link #isDecisionPath}'s shape behind any prefix, for a
     * tool call's target whose context path is not known. Only the path counts —
     * never the scheme or the host — and it must END like the endpoint
     * ({@link #pathNamesDecision}).
     */
    public static boolean containsDecisionPath(String decodedUri) {
        if (decodedUri == null) {
            return false;
        }
        int end = decodedUri.length();
        for (int i = 0; i < end; i++) {
            char c = decodedUri.charAt(i);
            if (c == '?' || c == '#') {
                // The path ends at the FIRST of them: a query may itself hold a "#"
                // or "?", and kept in the last segment it hid a trailing "resume".
                end = i;
                break;
            }
        }
        return pathNamesDecision(decodedUri.substring(pathStart(decodedUri, end), end));
    }

    /**
     * {@link #containsDecisionPath} for a URI as it goes on the wire, still
     * percent-encoded: its path ends at the first literal {@code ?} or {@code #},
     * and only then is it decoded. Decoded first, an encoded {@code %3F} or
     * {@code %23} inside the path ended it early: {@code /agents/x%3F/../c1/resume}
     * read as {@code /agents/x}, while the server, which resolves the dot segment,
     * served {@code /agents/c1/resume}.
     */
    public static boolean rawUriContainsDecisionPath(String rawUri) {
        if (rawUri == null) {
            return false;
        }
        int end = rawUri.length();
        for (int i = 0; i < end; i++) {
            char c = rawUri.charAt(i);
            if (c == '?' || c == '#') {
                end = i;
                break;
            }
        }
        // The authority is cut off the URI as sent, before decoding: an encoded slash
        // in a host is not where the path begins.
        String path = rawUri.substring(pathStart(rawUri, end), end);
        String decoded;
        try {
            decoded = URLDecoder.decode(path, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            decoded = path;
        }
        return pathNamesDecision(decoded.toLowerCase(Locale.ROOT));
    }

    /**
     * Where the path of {@code uri} begins (before {@code end}): after
     * {@code scheme://authority}; 0 when it has no scheme, so anything else — a
     * bare path, a path that merely contains {@code ://}, a target starting with
     * {@code //} — is judged whole. {@code end} when there is an authority and no
     * path.
     */
    private static int pathStart(String uri, int end) {
        int scheme = uri.indexOf("://");
        if (scheme <= 0 || scheme >= end || uri.indexOf('/') < scheme) {
            return 0;
        }
        int path = uri.indexOf('/', scheme + 3);
        return path < 0 || path > end ? end : path;
    }

    /**
     * Whether a path (decoded, lower case; no query, no fragment) ends like a
     * decision endpoint behind any prefix. One pass over the segments.
     * <p>
     * The pre-send guards run this on every approved outgoing request, whatever its
     * host. Matched anywhere in the URI, it refused third-party calls a human had
     * approved: {@code http://agents/api/jobs/7/resume} (a service whose host is
     * {@code agents}), or {@code .../agents/42/resume/now}. A path that continues
     * past the decision segment is not an EDDI decision endpoint, which JAX-RS
     * matches whole — so the decision segment must be the last one, or precede a
     * final {@code stream} where the endpoint has a streaming form.
     * <p>
     * Two shapes keep the wider "anywhere" reading, because where the path ends on
     * the server is not what is written here: a path with a dot segment ({@code .}
     * or {@code ..}, which the client or the server resolves, so
     * {@code /agents/c1/resume/x/..} is served as the endpoint), and a decision
     * segment carrying matrix parameters (an encoded slash in their value is
     * decoded here into further segments that JAX-RS routes as part of that one).
     */
    private static boolean pathNamesDecision(String path) {
        List<String> segments = new ArrayList<>();
        List<Boolean> withParameters = new ArrayList<>();
        boolean dotSegment = false;
        int start = 0;
        for (int i = 0; i <= path.length(); i++) {
            if (i == path.length() || path.charAt(i) == '/') {
                String segment = path.substring(start, i);
                int parameters = segment.indexOf(';');
                if (parameters >= 0) {
                    segment = segment.substring(0, parameters);
                }
                if (!segment.isEmpty()) {
                    segments.add(segment);
                    withParameters.add(parameters >= 0);
                    dotSegment |= ".".equals(segment) || "..".equals(segment);
                }
                start = i + 1;
            }
        }
        int last = segments.size() - 1;
        boolean streamed = last >= 1 && "stream".equals(segments.get(last));
        int agents = -1;
        int groups = -1;
        int conversations = -1;
        for (int i = 0; i <= last; i++) {
            String segment = segments.get(i);
            boolean ends = dotSegment || i == last || withParameters.get(i);
            boolean endsOrStreams = ends || streamed && i == last - 1;
            if (endsOrStreams && agents >= 0 && i >= agents + 2 && "resume".equals(segment)) {
                return true;
            }
            if (conversations >= 0 && i >= conversations + 2
                    && (endsOrStreams && "approve".equals(segment) || ends && "human-input".equals(segment))) {
                return true;
            }
            if (agents < 0 && "agents".equals(segment)) {
                agents = i;
            }
            if (groups < 0 && "groups".equals(segment)) {
                groups = i;
            } else if (groups >= 0 && conversations < 0 && i >= groups + 2 && "conversations".equals(segment)) {
                conversations = i;
            }
        }
        return false;
    }

    /**
     * The index of the trailing decision segment ({@code approve},
     * {@code human-input}, or {@code approve} before a final {@code stream}), or
     * -1.
     */
    private static int decisionIndex(String[] segments) {
        int last = segments.length - 1;
        if ("approve".equals(segments[last]) || "human-input".equals(segments[last])) {
            return last;
        }
        return "stream".equals(segments[last]) && "approve".equals(segments[last - 1]) ? last - 1 : -1;
    }

    /**
     * The non-empty path segments, each without its matrix parameters
     * ({@code ;x=1}).
     */
    private static String[] segmentsOf(String path) {
        List<String> segments = new ArrayList<>();
        int start = 0;
        for (int i = 0; i <= path.length(); i++) {
            if (i == path.length() || path.charAt(i) == '/') {
                String segment = path.substring(start, i);
                int parameters = segment.indexOf(';');
                if (parameters >= 0) {
                    segment = segment.substring(0, parameters);
                }
                if (!segment.isEmpty()) {
                    segments.add(segment);
                }
                start = i + 1;
            }
        }
        return segments.toArray(new String[0]);
    }

    /** Whether a request whose marker header has this value is an agent's. */
    public static boolean isMarked(String markerHeaderValue) {
        return markerHeaderValue != null;
    }

    /**
     * Whether the HTTP request being served carries the marker. False when there is
     * no HTTP request (a scheduled job, an in-process call) — such a call was not
     * sent by an agent's tool over HTTP.
     */
    public boolean currentRequestIsMarked() {
        try {
            var current = currentVertxRequest.getCurrent();
            return current != null && isMarked(current.request().getHeader(AgentCallMarker.HEADER));
        } catch (RuntimeException e) {
            LOGGER.debugf("No active request to read %s from: %s", AgentCallMarker.HEADER, e.getMessage());
            return false;
        }
    }

    /** {@link #currentRequestIsMarked()} through a reader that may be absent. */
    public static boolean currentRequestIsMarked(AgentOriginatedRequests reader) {
        return reader != null && reader.currentRequestIsMarked();
    }
}
