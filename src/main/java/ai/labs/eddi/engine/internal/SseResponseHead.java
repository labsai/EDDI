/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.sse.Sse;
import jakarta.ws.rs.sse.SseEventSink;
import org.jboss.logging.Logger;

/**
 * Writes the head of an SSE response, with no body, on the request thread.
 * <p>
 * RESTEasy Reactive writes the head with the first frame, or when the resource
 * method returns. Both are check-then-act, so a first frame written by another
 * thread while the request thread returns can fail with "Response head already
 * sent" and lose the whole stream. Once the head is written here, neither
 * writes it again.
 * <p>
 * The head is the one RESTEasy Reactive would have written, and nothing else
 * goes on the wire: a client cannot tell the difference. A frame would not do —
 * the Quarkus REST client turns every block that ends in a blank line, a
 * comment included, into an event.
 * <p>
 * Needs no org binding: it hands nothing to another thread and reads no data of
 * an org. The one callback logs a failed write.
 */
@ApplicationScoped
public class SseResponseHead {

    private static final Logger LOGGER = Logger.getLogger(SseResponseHead.class);

    /**
     * Writes nothing: for a resource built by hand in a test, which has no request.
     */
    static final SseResponseHead NONE = new SseResponseHead();

    private final CurrentVertxRequest currentVertxRequest;

    @Inject
    public SseResponseHead(CurrentVertxRequest currentVertxRequest) {
        this.currentVertxRequest = currentVertxRequest;
    }

    SseResponseHead() {
        this.currentVertxRequest = null;
    }

    /**
     * Call on the request thread, after the endpoint's last refusal and before any
     * other thread can write to {@code sink}.
     * <p>
     * Should the head not be writable through the request, a comment frame puts it
     * on the wire instead: a client may then see one empty event, which is better
     * than a lost reply.
     */
    void open(SseEventSink sink, Sse sse) {
        if (currentVertxRequest != null && !writeHead()) {
            SseChannel.writeOpeningFrame(sink, sse);
        }
    }

    private boolean writeHead() {
        try {
            RoutingContext context = currentVertxRequest.getCurrent();
            if (context == null) {
                LOGGER.warn("No current request to write an SSE response head with");
                return false;
            }
            HttpServerResponse response = context.response();
            if (!response.headWritten()) {
                // As SseUtil.setHeaders does for a resource without a stream element
                // type, which none of EDDI's SSE resources declares.
                response.setStatusCode(200);
                response.putHeader(HttpHeaders.CONTENT_TYPE, MediaType.SERVER_SENT_EVENTS);
                response.setChunked(true);
                response.writeHead().onFailure(failure -> LOGGER.debugf("Failed to write an SSE response head: %s", failure.getMessage()));
            }
            return response.headWritten();
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not write an SSE response head: %s", e.getMessage());
            return false;
        }
    }
}
