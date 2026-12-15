/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.drive;

import ai.labs.eddi.connections.ResolvedCredential;
import ai.labs.eddi.engine.httpclient.outbound.BodyMode;
import ai.labs.eddi.engine.httpclient.outbound.BodyTooLargeException;
import ai.labs.eddi.engine.httpclient.outbound.OutboundBlockedException;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.OutboundResponse;
import ai.labs.eddi.engine.httpclient.outbound.Profile;
import ai.labs.eddi.modules.ingestion.connector.SourceError;
import ai.labs.eddi.modules.ingestion.connector.SourceException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.Duration;
import java.util.Optional;

/**
 * The Drive API over {@link OutboundHttp}: the {@code DEFAULT} profile, so the
 * SSRF policy checks the target and every redirect hop, and a redirect to
 * another origin loses the {@code Authorization} header.
 */
@ApplicationScoped
public class OutboundDriveTransport implements DriveTransport {

    /**
     * Per hop. A download's body gets the facade's multiple of this as its own read
     * budget, which a 25 MB file needs on a slow link.
     */
    private static final Duration HOP_TIMEOUT = Duration.ofSeconds(30);

    /**
     * The time a whole body may take to arrive, from its headers: the facade's
     * buffered read budget for this hop timeout.
     */
    private static final Duration BODY_READ_BUDGET = HOP_TIMEOUT.multipliedBy(4);

    /**
     * What an error answer may always bring, whatever the file cap: Drive's JSON
     * error with the {@code reason} that tells a rate limit from a refused grant. A
     * source with a small {@code maxFileBytes} would otherwise read a 403
     * {@code rateLimitExceeded} as an access failure and not retry it.
     */
    static final long ERROR_BODY_BYTES = 64L * 1024;

    private final OutboundHttp http;

    @Inject
    public OutboundDriveTransport(OutboundHttp http) {
        this.http = http;
    }

    @Override
    public DriveResponse get(URI uri, ResolvedCredential credential, long maxBytes) throws SourceException {
        OutboundRequest request = OutboundRequest.get(Profile.DEFAULT, uri)
                .header(credential.headerName(), credential.headerValue())
                .timeout(HOP_TIMEOUT)
                .build();
        // Streamed rather than buffered so that the status survives a body over the
        // cap: only a successful answer may become a size skip. An error answer that
        // is too long is still an error, classified by its status and retried when
        // that says so.
        try {
            OutboundResponse<InputStream> response = http.send(request,
                    BodyMode.stream(Math.max(maxBytes, ERROR_BODY_BYTES), BODY_READ_BUDGET));
            int status = response.status();
            boolean success = status >= 200 && status < 300;
            InputStream body = response.body();
            try {
                if (success && declaredLength(response) > maxBytes) {
                    // Known to be over the cap before a byte is read: not downloaded.
                    return DriveResponse.ofTooLarge(status);
                }
                try {
                    // An error body is read to the error allowance only, whatever the file cap.
                    // A success is read to one byte past the cap, which tells an exact fit
                    // from an oversized body without reading the rest of it.
                    byte[] bytes = success
                            ? body.readNBytes(maxBytes >= Integer.MAX_VALUE - 8 ? Integer.MAX_VALUE - 8 : (int) maxBytes + 1)
                            : body.readNBytes((int) ERROR_BODY_BYTES + 1);
                    if (!success && bytes.length > ERROR_BODY_BYTES) {
                        return new DriveResponse(status, response.headers(), new byte[0], false);
                    }
                    if (success && bytes.length > maxBytes) {
                        // Read under the error allowance, which can be larger than the cap.
                        return DriveResponse.ofTooLarge(status);
                    }
                    return new DriveResponse(status, response.headers(), bytes, false);
                } catch (BodyTooLargeException e) {
                    return success
                            ? DriveResponse.ofTooLarge(status)
                            : new DriveResponse(status, response.headers(), new byte[0], false);
                } catch (IOException e) {
                    if (success) {
                        throw e;
                    }
                    // The status line and headers (Retry-After among them) arrived: only the
                    // error body is lost, and the classification does not need it.
                    return new DriveResponse(status, response.headers(), new byte[0], false);
                }
            } finally {
                closeQuietly(body);
            }
        } catch (OutboundBlockedException e) {
            // The API origin is fixed in code, so this is a deployment's SSRF policy
            // or proxy refusing it — a fault in the request, not in any document.
            throw new SourceException(new SourceError.Rejected(
                    "The request to the Google Drive API was blocked: " + e.getMessage()), e);
        } catch (IOException e) {
            throw new SourceException(new SourceError.Transient(
                    "The Google Drive API did not answer: " + describe(e)), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SourceException(new SourceError.Transient("Interrupted while calling the Google Drive API"), e);
        }
    }

    private static void closeQuietly(InputStream body) {
        try {
            body.close();
        } catch (IOException e) {
            // The answer is already read, or already a failure; closing adds nothing.
        }
    }

    /**
     * The declared {@code Content-Length}, or -1 when it is absent or not a number.
     * An unparsable value is treated as absent: the body is then read under the
     * stream cap, which still refuses anything over {@code maxBytes}.
     */
    private static long declaredLength(OutboundResponse<?> response) {
        Optional<String> declared = response.firstHeader("Content-Length");
        if (declared.isEmpty()) {
            return -1;
        }
        try {
            return Long.parseLong(declared.get().trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String describe(Throwable t) {
        String message = t.getMessage();
        return message == null || message.isBlank() ? t.getClass().getSimpleName() : message;
    }
}
