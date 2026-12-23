/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.org;

import io.quarkus.runtime.StartupEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OrgLayoutTest {

    // Before as well: an earlier class in the same fork may have published one.
    @BeforeEach
    @AfterEach
    void reset() {
        OrgContext.configure(OrgMode.SINGLE, OrgContextObserver.NONE);
        OrgLayout.reset();
    }

    @Test
    void singleModeAddsNoPredicateUntilTheMarkerMoves() {
        assertFalse(OrgLayout.predicatesActive(), "unread");
        OrgLayout.publish(OrgMarkerState.ABSENT);
        assertFalse(OrgLayout.predicatesActive(), "ABSENT");
        OrgLayout.publish(OrgMarkerState.SWITCHING);
        assertTrue(OrgLayout.predicatesActive(), "SWITCHING");
        OrgLayout.publish(OrgMarkerState.ENABLED);
        assertTrue(OrgLayout.predicatesActive(), "ENABLED");
    }

    @Test
    void multiModeIsStrictWhateverTheMarker() {
        OrgContext.configure(OrgMode.MULTI, OrgContextObserver.NONE);

        assertTrue(OrgLayout.predicatesActive(), "an unread marker fails closed");
        OrgLayout.publish(OrgMarkerState.ABSENT);
        assertTrue(OrgLayout.predicatesActive());
    }

    @Test
    void theStartupCheckPublishesTheMarkerItRead() {
        IOrgMarkerStore store = mock(IOrgMarkerStore.class);
        when(store.read()).thenReturn(new OrgMarker(OrgMarkerState.SWITCHING, 0, Instant.EPOCH));

        new DataLayoutGuard(store, Duration.ZERO).onStart(mock(StartupEvent.class));

        assertEquals(Optional.of(OrgMarkerState.SWITCHING), OrgLayout.published());
        assertTrue(OrgLayout.predicatesActive());
    }

    @Test
    void aRefusedLayoutPublishesNothing() {
        IOrgMarkerStore store = mock(IOrgMarkerStore.class);
        when(store.read()).thenReturn(new OrgMarker(OrgMarkerState.ENABLED, DataLayoutGuard.SUPPORTED_LAYOUT + 1, Instant.EPOCH));
        DataLayoutGuard guard = new DataLayoutGuard(store, Duration.ZERO);

        try {
            guard.onStart(mock(StartupEvent.class));
        } catch (IllegalStateException expected) {
            // startup stops here
        }

        assertEquals(Optional.empty(), OrgLayout.published());
    }
}
