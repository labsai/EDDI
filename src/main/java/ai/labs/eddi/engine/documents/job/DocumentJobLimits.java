/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import java.time.Duration;

/**
 * The operator limits on background document jobs
 * ({@code eddi.documents.processing.*}). A limit below its minimum reads as the
 * minimum: these are capacities, so there is no "off" value — a deployment that
 * wants no jobs simply has no agent that requests them.
 *
 * @param maxConcurrent
 *            jobs running at once on one instance
 * @param maxConcurrentPerUser
 *            jobs running at once for one user, cluster-wide
 * @param maxConcurrentPerTeam
 *            jobs running at once on one team library's documents
 * @param maxQueuedPerUser
 *            jobs one user may have waiting; a further request is refused
 * @param maxQueued
 *            jobs the deployment may have waiting; a further request is refused
 * @param maxAttempts
 *            claims a job gets before going stale fails it
 * @param heartbeatStale
 *            how old a running job's heartbeat may get before it is put back in
 *            the queue
 * @since 6.8.0
 */
public record DocumentJobLimits(int maxConcurrent, int maxConcurrentPerUser, int maxConcurrentPerTeam, int maxQueuedPerUser, int maxQueued,
        int maxAttempts, Duration heartbeatStale) {

    public static final String MAX_CONCURRENT = "eddi.documents.processing.max-concurrent";
    public static final String MAX_CONCURRENT_PER_USER = "eddi.documents.processing.max-concurrent-per-user";
    public static final String MAX_CONCURRENT_PER_TEAM = "eddi.documents.processing.max-concurrent-per-team";
    public static final String MAX_QUEUED_PER_USER = "eddi.documents.processing.max-queued-per-user";
    public static final String MAX_QUEUED = "eddi.documents.processing.max-queued";
    public static final String MAX_ATTEMPTS = "eddi.documents.processing.max-attempts";
    public static final String HEARTBEAT_STALE_SECONDS = "eddi.documents.processing.heartbeat-stale-seconds";

    public static final int DEFAULT_MAX_CONCURRENT = 2;
    public static final int DEFAULT_MAX_CONCURRENT_PER_USER = 1;
    public static final int DEFAULT_MAX_CONCURRENT_PER_TEAM = 2;
    public static final int DEFAULT_MAX_QUEUED_PER_USER = 3;
    public static final int DEFAULT_MAX_QUEUED = 50;
    public static final int DEFAULT_MAX_ATTEMPTS = 3;
    public static final long DEFAULT_HEARTBEAT_STALE_SECONDS = 300;

    /** The shortest staleness accepted: shorter would re-queue healthy jobs. */
    public static final Duration MIN_HEARTBEAT_STALE = Duration.ofSeconds(30);

    public DocumentJobLimits {
        maxConcurrent = Math.max(1, maxConcurrent);
        maxConcurrentPerUser = Math.max(1, maxConcurrentPerUser);
        maxConcurrentPerTeam = Math.max(1, maxConcurrentPerTeam);
        maxQueuedPerUser = Math.max(1, maxQueuedPerUser);
        // The sweeper reads only QUEUE_SCAN queued jobs, so a larger queue could hide
        // eligible jobs behind ineligible ones.
        maxQueued = Math.min(IDocumentJobStore.QUEUE_SCAN, Math.max(1, maxQueued));
        maxAttempts = Math.max(1, maxAttempts);
        heartbeatStale = heartbeatStale == null || heartbeatStale.compareTo(MIN_HEARTBEAT_STALE) < 0
                ? (heartbeatStale == null ? Duration.ofSeconds(DEFAULT_HEARTBEAT_STALE_SECONDS) : MIN_HEARTBEAT_STALE)
                : heartbeatStale;
    }

    /** The built-in defaults. */
    public static DocumentJobLimits defaults() {
        return new DocumentJobLimits(DEFAULT_MAX_CONCURRENT, DEFAULT_MAX_CONCURRENT_PER_USER, DEFAULT_MAX_CONCURRENT_PER_TEAM,
                DEFAULT_MAX_QUEUED_PER_USER, DEFAULT_MAX_QUEUED, DEFAULT_MAX_ATTEMPTS, Duration.ofSeconds(DEFAULT_HEARTBEAT_STALE_SECONDS));
    }
}
