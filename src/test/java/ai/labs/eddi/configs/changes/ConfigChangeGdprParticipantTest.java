/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes;

import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import ai.labs.eddi.engine.gdpr.UserDataExport;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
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
        when(store.byActor("alice", ConfigChangeGdprParticipant.MAX_EXPORTED_CHANGES + 1)).thenReturn(List.of(row));

        Map<?, ?> section = (Map<?, ?>) participant.export("alice");
        assertEquals(List.of(row), section.get("changes"));
        assertFalse(UserDataExport.isSectionTruncated(section));
        assertNull(participant.export("bob"));
    }

    @Test
    void anExportAtTheCapSaysItIsTruncated() {
        int cap = ConfigChangeGdprParticipant.MAX_EXPORTED_CHANGES;
        List<ConfigChange> held = IntStream.rangeClosed(0, cap)
                .mapToObj(i -> new ConfigChange(String.valueOf(i), "ai.labs.agent", "a1", i + 1, ChangeKind.UPDATE, Instant.EPOCH, "alice",
                        ChangeOrigin.API, null, null, null, null, null, null, null))
                .toList();
        when(store.byActor("alice", cap + 1)).thenReturn(held);

        Map<?, ?> section = (Map<?, ?>) participant.export("alice");

        assertTrue(UserDataExport.isSectionTruncated(section));
        assertEquals(held.subList(0, cap), section.get("changes"), "the newest rows, up to the cap");
    }

    @Test
    void anExportOfExactlyTheCapIsComplete() {
        int cap = ConfigChangeGdprParticipant.MAX_EXPORTED_CHANGES;
        List<ConfigChange> held = IntStream.range(0, cap)
                .mapToObj(i -> new ConfigChange(String.valueOf(i), "ai.labs.agent", "a1", i + 1, ChangeKind.UPDATE, Instant.EPOCH, "alice",
                        ChangeOrigin.API, null, null, null, null, null, null, null))
                .toList();
        when(store.byActor("alice", cap + 1)).thenReturn(held);

        Map<?, ?> section = (Map<?, ?>) participant.export("alice");

        assertFalse(UserDataExport.isSectionTruncated(section));
        assertEquals(cap, ((List<?>) section.get("changes")).size());
    }
}
