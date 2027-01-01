/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.backup.impl;

import ai.labs.eddi.engine.org.OrgJobs;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Fires the export-archive retention sweep on a timer.
 * <p>
 * The job lives outside {@link RestExportService} because that resource is
 * {@code @OrgBound}: its interceptor resolves the org from the request, and a
 * scheduler thread has none (plan §7.4). This job binds through
 * {@link OrgJobs}, and the resource then keeps that binding.
 * <p>
 * Calling the resource bean from background code is one of the plan's §7.3
 * conversions: Phase 3 moves the sweep to a service the job calls directly.
 */
@ApplicationScoped
public class ExportArchiveRetentionJob {

    private final RestExportService exportService;

    @Inject
    public ExportArchiveRetentionJob(RestExportService exportService) {
        this.exportService = exportService;
    }

    @Scheduled(every = "${eddi.backup.export.sweep-interval:15m}", delayed = "1m", identity = "backup-export-archive-retention")
    void sweepExpiredArchivesOnSchedule() {
        OrgJobs.run("job:ExportArchiveRetentionJob.sweepExpiredArchivesOnSchedule", exportService::sweepExpiredArchivesOnSchedule);
    }
}
