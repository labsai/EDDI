/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The document job meters. The gauges report what the last sweep counted (the
 * two of jobs deployment-wide), so a scrape never queries the database. No tag
 * carries a file name, a reference or a user id.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class DocumentJobMetrics {

    private final MeterRegistry registry;
    private final AtomicLong queued = new AtomicLong();
    private final AtomicLong running = new AtomicLong();
    private final AtomicLong cleanupOwed = new AtomicLong();

    @Inject
    public DocumentJobMetrics(MeterRegistry registry) {
        this.registry = registry;
        registry.gauge("eddi.document.jobs.queued", queued);
        registry.gauge("eddi.document.jobs.running", running);
        registry.gauge("eddi.document.jobs.cleanup.owed", cleanupOwed);
    }

    /** What a sweep counted. */
    void observed(long queuedJobs, long runningJobs) {
        queued.set(queuedJobs);
        running.set(runningJobs);
    }

    /** Deleted documents whose index chunks a sweep could not all remove yet. */
    void cleanupOwed(int documents) {
        cleanupOwed.set(documents);
    }

    /** Jobs a sweep put back in the queue after their heartbeat went stale. */
    void requeued(int jobs) {
        if (jobs > 0) {
            registry.counter("eddi.document.job.requeued").increment(jobs);
        }
    }

    /** A request refused, by reason. */
    void refused(DocumentJobService.Refusal reason) {
        registry.counter("eddi.document.job.refused", "reason", reason.name().toLowerCase(Locale.ROOT)).increment();
    }

    // --- WP-4.3b ---

    /** Meter: how long one stage of one run of a job took, by {@code stage}. */
    public static final String JOB_DURATION = "eddi.document.job.duration";

    /** Starts timing a stage. */
    Timer.Sample startTimer() {
        return Timer.start(registry);
    }

    /** Ends timing a stage, however it ended. */
    void stageDone(Timer.Sample sample, DocumentJob.Stage stage) {
        sample.stop(registry.timer(JOB_DURATION, "stage", stage.name().toLowerCase(Locale.ROOT)));
    }
}
