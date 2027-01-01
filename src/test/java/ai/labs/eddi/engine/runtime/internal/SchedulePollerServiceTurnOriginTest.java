/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.TurnOrigin;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The origin taint (email plan v3 §5.3) a claimed row carries reaches the fire,
 * even when the caller's copy of the schedule was read before the row gained
 * it.
 */
@DisplayName("SchedulePollerService — the claimed row's origin taint")
class SchedulePollerServiceTurnOriginTest {

    @Test
    @DisplayName("a taint the stored row gained after the caller read it is adopted, next to the caller's metadata")
    void adoptsTheClaimedRowsTaint() {
        ScheduleConfiguration read = new ScheduleConfiguration();
        read.setMetadata(new HashMap<>(Map.of("note", "kept")));
        ScheduleConfiguration claimed = new ScheduleConfiguration();
        claimed.setMetadata(new HashMap<>(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL)));

        SchedulePollerService.adoptClaimedState(read, claimed);

        assertEquals(TurnOrigin.EMAIL, TurnOrigin.fromMetadata(read.getMetadata()));
        assertEquals("kept", read.getMetadata().get("note"));
    }

    @Test
    @DisplayName("a claimed row without a taint never removes the one the caller's copy carries")
    void neverRemovesATaint() {
        ScheduleConfiguration read = new ScheduleConfiguration();
        read.setMetadata(new HashMap<>(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL)));
        ScheduleConfiguration claimed = new ScheduleConfiguration();

        SchedulePollerService.adoptClaimedState(read, claimed);

        assertEquals(TurnOrigin.EMAIL, TurnOrigin.fromMetadata(read.getMetadata()));
    }

    @Test
    @DisplayName("an approval gate the stored row gained after the caller read it holds for this fire")
    void adoptsTheClaimedRowsGate() {
        ScheduleConfiguration read = new ScheduleConfiguration();
        read.setMetadata(new HashMap<>(Map.of("note", "kept")));
        ScheduleConfiguration claimed = new ScheduleConfiguration();
        claimed.setMetadata(new HashMap<>(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL,
                EmailApprovalGate.SCHEDULE_METADATA_KEY, EmailApprovalGate.failClosedCarried())));

        SchedulePollerService.adoptClaimedState(read, claimed);

        assertEquals(EmailApprovalGate.failClosedCarried(), EmailApprovalGate.carriedIn(read.getMetadata()));
        assertEquals("kept", read.getMetadata().get("note"));
    }

    @Test
    @DisplayName("a claimed row without a gate never removes the one the caller's copy carries")
    void neverRemovesAGate() {
        ScheduleConfiguration read = new ScheduleConfiguration();
        read.setMetadata(new HashMap<>(Map.of(EmailApprovalGate.SCHEDULE_METADATA_KEY, EmailApprovalGate.failClosedCarried())));

        SchedulePollerService.adoptClaimedState(read, new ScheduleConfiguration());

        assertEquals(EmailApprovalGate.failClosedCarried(), EmailApprovalGate.carriedIn(read.getMetadata()));
    }

    @Test
    @DisplayName("an untainted claim of an untainted schedule leaves it untainted")
    void untaintedStaysUntainted() {
        ScheduleConfiguration read = new ScheduleConfiguration();
        ScheduleConfiguration claimed = new ScheduleConfiguration();

        SchedulePollerService.adoptClaimedState(read, claimed);

        assertNull(TurnOrigin.fromMetadata(read.getMetadata()));
    }
}
