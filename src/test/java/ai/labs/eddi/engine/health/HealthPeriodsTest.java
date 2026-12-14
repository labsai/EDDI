/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import ai.labs.eddi.engine.health.HealthPeriods.Window;
import jakarta.ws.rs.BadRequestException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("HealthPeriods — the from/to range is checked before any window exists")
class HealthPeriodsTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 3);

    @Test
    @DisplayName("a range of 2^32 + 1 days is refused, not wrapped to one day")
    void wrappingRangeRefused() {
        BadRequestException e = assertThrows(BadRequestException.class,
                () -> HealthPeriods.window(null, "-11757195-11-13", "2026-12-03", "30d", TODAY));
        assertEquals(400, e.getResponse().getStatus());
    }

    @Test
    @DisplayName("90 inclusive days pass, 91 do not")
    void ninetyDays() {
        Window ninety = HealthPeriods.window(null, TODAY.minusDays(89).toString(), TODAY.toString(), "30d", TODAY);
        assertEquals(90, ninety.days());
        assertThrows(BadRequestException.class, () -> HealthPeriods.window(null, TODAY.minusDays(90).toString(), TODAY.toString(), "30d", TODAY));
    }

    @Test
    @DisplayName("a short range at the edge of the date range is refused, not a 500 from its baseline")
    void earliestDay() {
        assertThrows(BadRequestException.class, () -> HealthPeriods.window(null, "-999999999-01-01", "-999999999-01-05", "30d", TODAY));
        assertThrows(BadRequestException.class, () -> HealthPeriods.window(null, "1999-12-31", "2000-01-02", "30d", TODAY));
        Window earliest = HealthPeriods.window(null, "2000-01-01", "2000-01-02", "30d", TODAY);
        assertEquals(LocalDate.of(1999, 12, 30), earliest.baseline().from());
    }

    @Test
    @DisplayName("a window too long for an int throws instead of answering a wrapped length")
    void daysNeverWrap() {
        Window huge = new Window(LocalDate.of(-11757195, 11, 13), LocalDate.of(2026, 12, 3));
        assertThrows(ArithmeticException.class, huge::days);
    }
}
