/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import java.time.Duration;

/**
 * The operator limits on what one document job may do once it runs
 * ({@code eddi.documents.processing.*}), as opposed to how many run
 * ({@link DocumentJobLimits}). Every refusal names its property.
 *
 * @param maxPages
 *            pages one document may have; a larger one is refused (the job ends
 *            FAILED, with the limit named)
 * @param maxPagesPerUserPerDay
 *            pages the jobs of one user may read in one day (UTC); a job that
 *            reaches it goes back to the queue and continues the next day where
 *            it stopped
 * @param maxJobDuration
 *            how long one run of a job may take; a longer one ends FAILED, and
 *            a new request resumes after the windows it finished
 * @since 6.8.0
 */
public record DocumentJobRunLimits(int maxPages, long maxPagesPerUserPerDay, Duration maxJobDuration) {

    public static final String MAX_PAGES = "eddi.documents.processing.max-pages";
    public static final String MAX_PAGES_PER_USER_PER_DAY = "eddi.documents.processing.max-pages-per-user-per-day";
    public static final String MAX_JOB_MINUTES = "eddi.documents.processing.max-job-minutes";

    public static final int DEFAULT_MAX_PAGES = 5_000;
    public static final long DEFAULT_MAX_PAGES_PER_USER_PER_DAY = 20_000;
    public static final long DEFAULT_MAX_JOB_MINUTES = 120;

    public DocumentJobRunLimits {
        maxPages = Math.max(1, maxPages);
        maxPagesPerUserPerDay = Math.max(1, maxPagesPerUserPerDay);
        maxJobDuration = maxJobDuration == null || maxJobDuration.compareTo(Duration.ofMinutes(1)) < 0
                ? (maxJobDuration == null ? Duration.ofMinutes(DEFAULT_MAX_JOB_MINUTES) : Duration.ofMinutes(1))
                : maxJobDuration;
    }

    /** The built-in defaults. */
    public static DocumentJobRunLimits defaults() {
        return new DocumentJobRunLimits(DEFAULT_MAX_PAGES, DEFAULT_MAX_PAGES_PER_USER_PER_DAY, Duration.ofMinutes(DEFAULT_MAX_JOB_MINUTES));
    }
}
