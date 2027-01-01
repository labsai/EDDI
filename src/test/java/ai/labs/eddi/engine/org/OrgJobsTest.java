/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.org;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrgJobsTest {

    static final OrgId ACME = OrgId.of("acme");

    private final List<String> fallbacks = new ArrayList<>();
    private final List<String> platformScopes = new ArrayList<>();
    private final OrgContextObserver observer = new OrgContextObserver() {
        @Override
        public void fallback(String site) {
            fallbacks.add(site);
        }

        @Override
        public void platformScope(String reason) {
            platformScopes.add(reason);
        }
    };

    @AfterEach
    void reset() {
        OrgContext.configure(OrgMode.SINGLE, OrgContextObserver.NONE);
    }

    @Test
    void singleModeBindsTheDefaultOrgSoNothingFallsBack() {
        OrgContext.configure(OrgMode.SINGLE, observer);
        AtomicReference<Optional<OrgId>> bound = new AtomicReference<>();
        AtomicReference<OrgId> required = new AtomicReference<>();

        OrgJobs.run("job:test", () -> {
            bound.set(OrgContext.current());
            required.set(OrgContext.require());
        });

        assertEquals(Optional.of(OrgId.DEFAULT), bound.get(), "bound, not merely the fallback answer");
        assertEquals(OrgId.DEFAULT, required.get());
        assertTrue(fallbacks.isEmpty(), "the unbound fallback was used: " + fallbacks);
        assertTrue(platformScopes.isEmpty());
        assertEquals(Optional.empty(), OrgContext.current(), "the binding ends with the job");
    }

    @Test
    void multiModeEntersThePlatformScopeWhereOrgDataFailsClosed() throws Exception {
        OrgContext.configure(OrgMode.MULTI, observer);
        AtomicReference<Boolean> platform = new AtomicReference<>();

        OrgJobs.run("job:test", () -> {
            platform.set(OrgContext.isPlatform());
            assertThrows(OrgContextMissingException.class, OrgContext::require, "an unconverted job must not read org data");
        });
        OrgId perItem = OrgJobs.call("job:test", () -> OrgContext.callAs(ACME, OrgContext::require));

        assertTrue(platform.get());
        assertEquals(ACME, perItem, "a job binds each item's org inside the scope");
        assertEquals(List.of("job:test", "job:test"), platformScopes);
        assertFalse(OrgContext.isPlatform());
    }

    @Test
    void callReturnsTheWorksResultAndPassesItsException() {
        OrgContext.configure(OrgMode.SINGLE, observer);
        IllegalStateException boom = new IllegalStateException("boom");

        assertEquals(OrgId.DEFAULT, assertDoesNotThrow(() -> OrgJobs.call("startup:test", OrgContext::require)));
        assertEquals(boom, assertThrows(IllegalStateException.class, () -> OrgJobs.run("job:test", () -> {
            throw boom;
        })));
    }

    @Test
    void aJobNeedsAReason() {
        assertThrows(IllegalArgumentException.class, () -> OrgJobs.run(" ", () -> {
        }));
        assertThrows(IllegalArgumentException.class, () -> OrgJobs.call(null, () -> null));
    }
}
