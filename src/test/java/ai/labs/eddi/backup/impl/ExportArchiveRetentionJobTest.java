/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.backup.impl;

import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * The archive retention job binds the default org before it calls the
 * {@code @OrgBound} export resource.
 */
@SharedWorkingDirTmp
class ExportArchiveRetentionJobTest {

    @Test
    void theSweepRunsBound() {
        RestExportService exportService = mock(RestExportService.class);
        AtomicReference<Optional<OrgId>> bound = new AtomicReference<>();
        doAnswer(i -> {
            bound.set(OrgContext.current());
            return null;
        }).when(exportService).sweepExpiredArchivesOnSchedule();

        new ExportArchiveRetentionJob(exportService).sweepExpiredArchivesOnSchedule();

        assertEquals(Optional.of(OrgId.DEFAULT), bound.get());
        assertEquals(Optional.empty(), OrgContext.current());
    }
}
