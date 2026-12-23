/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.attachments;

import ai.labs.eddi.engine.documents.DocumentWorkDir;
import ai.labs.eddi.engine.httpclient.outbound.BodyMode;
import ai.labs.eddi.engine.httpclient.outbound.BodyTooLargeException;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.OutboundResponse;
import ai.labs.eddi.engine.httpclient.outbound.Profile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Downloads a file for {@code POST /conversations/{id}/attachments/from-url}
 * (WP-4.5) into the document work directory, bounded in every dimension:
 * <ul>
 * <li><b>Where:</b> through {@link OutboundHttp} with {@link Profile#DEFAULT},
 * whose {@code SsrfPolicy.STRICT} checks the URL and every redirect hop (no
 * private, loopback, link-local or metadata address). Only {@code http} and
 * {@code https}.</li>
 * <li><b>How much:</b> {@link BodyMode#file} capped at
 * {@code eddi.attachments.large.max-size-bytes}; a larger body — declared or
 * actual — fails and its partial file is deleted.</li>
 * <li><b>Disk:</b> the cap is reserved from the work directory's byte budget
 * ({@code eddi.attachments.large.work-dir-max-bytes}) before the request is
 * sent, and given back when the download is closed.</li>
 * <li><b>Per user:</b> at most
 * {@code eddi.attachments.large.max-concurrent-url-fetches-per-user} fetches at
 * once on this node, so one user cannot fill the work directory with slow
 * downloads. The quota reservation the store takes afterwards is the bound
 * across nodes.</li>
 * <li><b>Time:</b> {@code eddi.attachments.large.url-fetch-timeout-seconds} per
 * hop, four times that for the body.</li>
 * </ul>
 * The response's {@code Content-Type} is never trusted: the caller judges the
 * file by its first bytes. A URL is logged only without its query
 * ({@link OutboundHttp#withoutQuery}), which also drops any user info.
 */
@ApplicationScoped
public class AttachmentUrlFetcher {

    private static final Logger LOGGER = Logger.getLogger(AttachmentUrlFetcher.class);

    /** How long a fetch waits for the work directory's budget. */
    static final Duration WORK_DIR_WAIT = Duration.ofSeconds(2);

    /** The longest URL accepted. */
    public static final int MAX_URL_LENGTH = 4096;

    private final OutboundHttp http;
    private final DocumentWorkDir workDir;
    private final LargeUploadSettings settings;
    private final Map<String, Integer> inFlight = new ConcurrentHashMap<>();

    @Inject
    public AttachmentUrlFetcher(OutboundHttp http, DocumentWorkDir workDir, LargeUploadSettings settings) {
        this.http = http;
        this.workDir = workDir;
        this.settings = settings;
    }

    /**
     * Parses a caller's URL: absolute, {@code http} or {@code https}, with a host.
     * Says nothing about where the host resolves — the SSRF policy decides that
     * when the request is sent, for every hop.
     *
     * @throws FetchRefused
     *             with a message safe to return to the caller
     */
    public static URI parse(String url) {
        if (url == null || url.isBlank()) {
            throw new FetchRefused("A URL is required.");
        }
        if (url.length() > MAX_URL_LENGTH) {
            throw new FetchRefused("The URL is longer than " + MAX_URL_LENGTH + " characters.");
        }
        URI uri;
        try {
            uri = new URI(url.strip());
        } catch (URISyntaxException e) {
            throw new FetchRefused("The URL is not valid.");
        }
        String scheme = uri.getScheme() == null ? null : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new FetchRefused("Only http and https URLs can be fetched.");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new FetchRefused("The URL has no host.");
        }
        return uri;
    }

    /**
     * Takes one of the user's concurrent-fetch slots on this node.
     *
     * @throws FetchRefused
     *             when the user already has as many fetches running as allowed
     */
    public Slot acquireSlot(String userId) {
        Objects.requireNonNull(userId, "userId");
        int limit = settings.maxConcurrentUrlFetchesPerUser();
        boolean[] taken = {false};
        inFlight.compute(userId, (key, current) -> {
            int count = current == null ? 0 : current;
            if (count >= limit) {
                return current;
            }
            taken[0] = true;
            return count + 1;
        });
        if (!taken[0]) {
            throw new FetchRefused("Another download from a URL is still running for this user (at most " + limit
                    + " at a time, eddi.attachments.large.max-concurrent-url-fetches-per-user). Try again when it has finished.",
                    Reason.USER_LIMIT);
        }
        return new Slot(userId);
    }

    /** Fetches running for {@code userId} on this node. */
    int inFlight(String userId) {
        return inFlight.getOrDefault(userId, 0);
    }

    private void releaseSlot(String userId) {
        inFlight.computeIfPresent(userId, (key, current) -> current <= 1 ? null : current - 1);
    }

    /**
     * Downloads {@code uri} into the work directory. The caller closes the result,
     * which deletes the file and gives the disk budget back.
     *
     * @throws FetchRefused
     *             when the URL is refused, the server does not answer 200, the body
     *             is too large, the download times out or the disk budget is in
     *             use; the message is safe to return
     * @throws InterruptedException
     *             when the thread is interrupted
     */
    public Download fetch(URI uri) throws InterruptedException {
        long cap = settings.maxSizeBytes();
        if (cap <= 0) {
            throw new FetchRefused("Uploads by URL are not enabled on this server.");
        }
        String safeUri = sanitize(OutboundHttp.withoutQuery(uri));
        DocumentWorkDir.Reservation reservation;
        try {
            reservation = workDir.reserve(cap, WORK_DIR_WAIT);
        } catch (DocumentWorkDir.BudgetExceeded e) {
            throw new FetchRefused(e.getMessage(), Reason.DISK_BUDGET);
        }
        Path target = null;
        Path written = null;
        boolean handedOver = false;
        try {
            target = workDir.directory().resolve("url-" + UUID.randomUUID() + ".part");
            OutboundRequest request = OutboundRequest.get(Profile.DEFAULT, uri).timeout(settings.urlFetchTimeout()).build();
            OutboundResponse<Path> response = http.send(request, BodyMode.file(target, cap));
            // The facade hands back the target it wrote; whatever it names is deleted
            // with the download.
            written = response.body() != null ? response.body() : target;
            if (response.status() != 200) {
                LOGGER.infof("A URL upload from %s was refused: the server answered %d", safeUri, response.status());
                throw new FetchRefused("The server answered " + response.status() + " instead of 200.");
            }
            long size = Files.size(written);
            if (size > cap) {
                throw new FetchRefused("The file is larger than the " + cap + " bytes this server accepts (eddi.attachments.large.max-size-bytes).");
            }
            Download download = new Download(written, size, reservation);
            handedOver = true;
            return download;
        } catch (FetchRefused e) {
            throw e;
        } catch (IllegalArgumentException e) {
            // OutboundBlockedException (the SSRF policy) is one.
            LOGGER.infof("A URL upload from %s was blocked: %s", safeUri, sanitize(e.getMessage()));
            throw new FetchRefused("The URL is not allowed: it, or a redirect, points to an address this server does not fetch from.");
        } catch (IOException e) {
            LOGGER.infof("A URL upload from %s failed: %s (%s)", safeUri, e.getClass().getSimpleName(), sanitize(e.getMessage()));
            throw new FetchRefused(failureMessage(e, cap));
        } finally {
            if (!handedOver) {
                deleteQuietly(target);
                deleteQuietly(written);
                reservation.close();
            }
        }
    }

    private static void deleteQuietly(Path file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            LOGGER.warnf("Could not delete a partial URL download: %s", sanitize(e.getMessage()));
        }
    }

    private static String failureMessage(IOException e, long cap) {
        if (e instanceof BodyTooLargeException) {
            return "The file is larger than the " + cap + " bytes this server accepts (eddi.attachments.large.max-size-bytes).";
        }
        if (e instanceof HttpTimeoutException) {
            return "The download took too long (eddi.attachments.large.url-fetch-timeout-seconds).";
        }
        return "The file could not be downloaded.";
    }

    /** One of a user's concurrent-fetch slots; closing gives it back once. */
    public final class Slot implements AutoCloseable {
        private final String userId;
        private boolean closed;

        private Slot(String userId) {
            this.userId = userId;
        }

        @Override
        public synchronized void close() {
            if (!closed) {
                closed = true;
                releaseSlot(userId);
            }
        }
    }

    /**
     * A downloaded file in the work directory; closing deletes it and gives its
     * disk budget back.
     */
    public static final class Download implements AutoCloseable {
        private final Path path;
        private final long size;
        private final DocumentWorkDir.Reservation reservation;

        Download(Path path, long size, DocumentWorkDir.Reservation reservation) {
            this.path = path;
            this.size = size;
            this.reservation = reservation;
        }

        public Path path() {
            return path;
        }

        public long size() {
            return size;
        }

        @Override
        public void close() {
            try {
                Files.deleteIfExists(path);
            } catch (IOException e) {
                LOGGER.warnf("Could not delete a URL download: %s", sanitize(e.getMessage()));
            } finally {
                if (reservation != null) {
                    reservation.close();
                }
            }
        }
    }

    /**
     * A fetch that is not made, or failed; the message is safe to return to the
     * caller, and {@link #reason()} decides the status it is answered with.
     */
    public static final class FetchRefused extends RuntimeException {
        private final Reason reason;

        public FetchRefused(String message) {
            this(message, Reason.REFUSED);
        }

        public FetchRefused(String message, Reason reason) {
            super(message);
            this.reason = reason;
        }

        public Reason reason() {
            return reason;
        }
    }

    /** Why a fetch was refused. */
    public enum Reason {
        /** The URL, the server's answer or the file: asking again changes nothing. */
        REFUSED,
        /** The user's concurrent fetches on this node are all taken. */
        USER_LIMIT,
        /** The work directory's disk budget does not hold the download. */
        DISK_BUDGET
    }
}
