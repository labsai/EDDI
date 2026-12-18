/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams.refs;

import ai.labs.eddi.integrations.teams.refs.ITeamsConversationReferenceStore.TeamsConversationReference;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What {@link ITeamsConversationReferenceStore#deleteConversation} must do on a
 * real database: the conversation's row and its thread rows go; another app's
 * rows, a conversation whose id only shares a prefix, and ids that a wildcard
 * or pattern reading of the base id would match stay.
 */
final class TeamsReferenceDeletionContract {

    private TeamsReferenceDeletionContract() {
    }

    static void check(ITeamsConversationReferenceStore store) {
        String app = UUID.randomUUID().toString();
        String otherApp = UUID.randomUUID().toString();
        String base = "19:a_b.c@thread.tacv2";
        List<String> gone = List.of(base, base + ";messageid=1700000000000", base + ";messageid=1700000000001");
        List<String> kept = List.of(
                // shares the characters, not the conversation
                base + "x", "19:a_b.c@thread.tacv2x;messageid=1",
                // what '_' as a LIKE wildcard or '.' as a regex dot would match
                "19:aXb.c@thread.tacv2;messageid=2", "19:a_bXc@thread.tacv2;messageid=3",
                // the base id inside another id
                "x" + base + ";messageid=4",
                // what a blank base id would reach
                " ;messageid=5");
        for (String id : gone) {
            store.upsert(reference(app, id));
        }
        for (String id : kept) {
            store.upsert(reference(app, id));
        }
        store.upsert(reference(otherApp, base));
        store.upsert(reference(otherApp, base + ";messageid=1700000000000"));

        assertEquals(gone.size(), store.deleteConversation(app, base));

        for (String id : gone) {
            assertFalse(store.find(app, id).isPresent(), "deleted: " + id);
        }
        for (String id : kept) {
            assertTrue(store.find(app, id).isPresent(), "kept: " + id);
        }
        assertTrue(store.find(otherApp, base).isPresent(), "another app's row is kept");
        assertTrue(store.find(otherApp, base + ";messageid=1700000000000").isPresent(), "another app's thread row is kept");
        assertEquals(0, store.deleteConversation(app, ""), "an empty id deletes nothing");
        assertEquals(0, store.deleteConversation(app, " "), "a blank id deletes nothing");
    }

    private static TeamsConversationReference reference(String app, String conversationId) {
        return new TeamsConversationReference(app, conversationId, "channel", "https://smba.trafficmanager.net/emea/", "t", "28:bot", null,
                Instant.parse("2026-12-17T12:00:00Z"));
    }
}
