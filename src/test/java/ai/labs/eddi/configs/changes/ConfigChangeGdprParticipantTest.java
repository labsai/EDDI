/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes;

import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConfigChangeGdprParticipantTest {

    private final IConfigChangeStore store = mock(IConfigChangeStore.class);
    private final GdprPseudonymizer pseudonymizer = mock(GdprPseudonymizer.class);
    private final ConfigChangeGdprParticipant participant = new ConfigChangeGdprParticipant(store, pseudonymizer);

    @Test
    void erasureRewritesTheActorToTheKeyedPseudonym() {
        when(pseudonymizer.pseudonymFor("alice")).thenReturn("gdpr-erased:k1");
        when(store.pseudonymizeActor("alice", "gdpr-erased:k1")).thenReturn(3L);

        assertEquals(3L, participant.erase("alice"));
        verify(store).pseudonymizeActor("alice", "gdpr-erased:k1");
        assertEquals("configChanges", participant.name());
    }

    @Test
    void theReservedActorsNameNoPersonAndAreNeverRewritten() {
        assertEquals(0L, participant.erase(ChangeContext.SYSTEM_ACTOR));
        assertEquals(0L, participant.erase(ChangeContext.ANONYMOUS_ACTOR));
        assertEquals(0L, participant.erase(" "));
        assertNull(participant.export(ChangeContext.ANONYMOUS_ACTOR));

        verify(store, never()).pseudonymizeActor(anyString(), anyString());
    }

    @Test
    void exportCarriesThePersonsRowsOrNothing() {
        ConfigChange row = new ConfigChange("1", "ai.labs.agent", "a1", 2, ChangeKind.UPDATE, Instant.EPOCH, "alice", ChangeOrigin.API, null,
                null, "why", "cs", 1, null, null);
        when(store.byActor("alice", ConfigChangeGdprParticipant.MAX_EXPORTED_CHANGES)).thenReturn(List.of(row));

        assertEquals(List.of(row), participant.export("alice"));
        assertNull(participant.export("bob"));
    }
}
