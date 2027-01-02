/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams.feedback;

import ai.labs.eddi.integrations.teams.feedback.ITeamsReplyStore.TeamsReply;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What both reply stores do, checked against a real database. */
final class TeamsReplyStoreContract {

    private static final Instant NOW = Instant.now().truncatedTo(ChronoUnit.MILLIS);

    private TeamsReplyStoreContract() {
    }

    private static TeamsReply reply(String app, String message, int step, String user, Duration life) {
        return new TeamsReply(app, "a:chat-1", message, "conv-1", step, user, NOW.plus(life));
    }

    static void check(ITeamsReplyStore store) {
        TeamsReply live = reply("app-1", "m1", 1, "teams:app-1:t:u1", Duration.ofHours(1));
        store.put(live);
        assertEquals(Optional.of(live), store.find("app-1", "a:chat-1", "m1"));
        assertTrue(store.find("app-2", "a:chat-1", "m1").isEmpty(), "another app's message");
        assertTrue(store.find("app-1", "a:chat-2", "m1").isEmpty(), "another conversation's message");

        TeamsReply replaced = reply("app-1", "m1", 2, "teams:app-1:t:u1", Duration.ofHours(2));
        store.put(replaced);
        assertEquals(Optional.of(replaced), store.find("app-1", "a:chat-1", "m1"));
        assertEquals(List.of(replaced), store.findByUser("teams:app-1:t:u1"), "one row per message");

        store.put(reply("app-1", "old", 1, "teams:app-1:t:u1", Duration.ofHours(-1)));
        assertTrue(store.find("app-1", "a:chat-1", "old").isEmpty(), "an expired row never answers");
        store.deleteExpired();
        assertEquals(List.of(replaced), store.findByUser("teams:app-1:t:u1"));

        TeamsReply other = reply("app-1", "m2", 1, "teams:app-1:t:u2", Duration.ofHours(1));
        store.put(other);
        assertEquals(1, store.deleteByUser("teams:app-1:t:u1"));
        assertTrue(store.find("app-1", "a:chat-1", "m1").isEmpty());
        assertEquals(List.of(other), store.findByUser("teams:app-1:t:u2"), "another user's row stays");

        // What the erasure guarantee asks for.
        assertEquals(0, store.countByUser("teams:app-1:t:u1"));
        assertEquals(1, store.countByUser("teams:app-1:t:u2"));
        store.put(reply("app-1", "m3", 2, "teams:app-1:t:u2", Duration.ofHours(1)));
        store.put(new TeamsReply("app-1", "a:chat-1", "m4", "conv-2", 1, "teams:app-1:t:u2", NOW.plus(Duration.ofHours(1))));
        store.deleteMessage("conv-1", "m3");
        store.deleteMessage("conv-1", "m4");
        assertEquals(1, store.countByConversation("conv-1"));
        assertEquals(1, store.deleteByConversation("conv-1"));
        assertEquals(0, store.countByConversation("conv-1"));
        assertEquals(1, store.countByConversation("conv-2"), "another conversation's row stays");
    }
}
