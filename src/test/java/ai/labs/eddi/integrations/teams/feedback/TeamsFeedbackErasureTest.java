/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams.feedback;

import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard;
import ai.labs.eddi.engine.gdpr.erasure.ErasureMetrics;
import ai.labs.eddi.engine.gdpr.erasure.InMemoryErasureTombstoneStore;
import ai.labs.eddi.engine.ratings.IConversationRatingStore;
import jakarta.ws.rs.ClientErrorException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Teams feedback's part in the erasure guarantee. */
class TeamsFeedbackErasureTest {

    private static final String USER = "teams:app-1:t:u1";

    private final ITeamsReplyStore replies = mock(ITeamsReplyStore.class);
    private final IConversationRatingStore ratings = mock(IConversationRatingStore.class);
    private final TeamsFeedbackErasureWriter writer = new TeamsFeedbackErasureWriter(replies, ratings);
    private final InMemoryErasureTombstoneStore tombstones = new InMemoryErasureTombstoneStore();
    private final ErasureGuard guard = new ErasureGuard(tombstones, List.of(writer), new ErasureMetrics(new SimpleMeterRegistry()),
            Duration.ofDays(400), Duration.ofSeconds(5), Duration.ZERO, Clock.systemUTC());

    @Test
    @DisplayName("a row id names its row, and a message id may hold the separator")
    void removeRow() {
        writer.removeRow(TeamsFeedbackErasureWriter.replyRowId("conv-1", "m|1"));
        verify(replies).deleteMessage("conv-1", "m|1");
        writer.removeRow(TeamsFeedbackErasureWriter.ratingRowId("conv-1", 2));
        verify(ratings).delete("conv-1", 2);
        assertThrows(IllegalArgumentException.class, () -> writer.removeRow("other:conv-1|2"));
        assertThrows(IllegalArgumentException.class, () -> writer.removeRow(null));
    }

    @Test
    @DisplayName("a write in progress holds the erasure's barrier until it has finished")
    void barrierWaitsForAWrite() throws Exception {
        var writing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        Thread write = Thread.ofVirtual().start(() -> writer.guarded(guard, USER, "conv-1", Instant.now(), "reply:conv-1|m1", () -> {
            writing.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        assertTrue(writing.await(10, TimeUnit.SECONDS));
        assertFalse(writer.awaitDrained(Duration.ofMillis(50)));
        release.countDown();
        assertTrue(writer.awaitDrained(Duration.ofSeconds(10)));
        write.join();
    }

    @Test
    @DisplayName("the user's erasure fails while a row is left or a removal is pending, and passes once both are gone")
    void eraseVerifies() {
        var maintenance = new TeamsReplyMaintenance(replies, guard);
        assertEquals(writer.name(), maintenance.name());
        when(replies.deleteByUser(USER)).thenReturn(2L);
        when(replies.countByUser(USER)).thenReturn(1L);
        assertThrows(IllegalStateException.class, () -> maintenance.erase(USER));

        // A rating written just as the erasure began, whose removal fails at first.
        when(replies.countByUser(USER)).thenReturn(0L);
        doThrow(new IllegalStateException("down")).when(ratings).delete("conv-1", 2);
        assertFalse(writer.guarded(guard, USER, "conv-1", Instant.now(), "rating:conv-1|2", () -> guard.tombstoneUser(USER, List.of())));
        assertThrows(IllegalStateException.class, () -> maintenance.erase(USER));

        reset(ratings);
        assertEquals(2, maintenance.erase(USER));
        verify(ratings, times(1)).delete("conv-1", 2);
    }

    @Test
    @DisplayName("a refused rating leaves an older one alone, even when the tombstones cannot be read afterwards")
    void refusalTakesNothingBack() {
        assertThrows(ClientErrorException.class, () -> writer.guarded(guard, USER, "conv-1", Instant.now(), "rating:conv-1|2", () -> {
            tombstones.failReads = true;
            throw new ClientErrorException(409);
        }));
        verifyNoInteractions(ratings);
    }

    @Test
    @DisplayName("tombstones that cannot be read after the write are an error; a later write clears the removal that left")
    void unreadableAfterTheWrite() {
        doThrow(new IllegalStateException("down")).when(ratings).delete("conv-1", 2);
        assertThrows(IllegalStateException.class,
                () -> writer.guarded(guard, USER, "conv-1", Instant.now(), "rating:conv-1|2", () -> tombstones.failReads = true));
        assertEquals(1, tombstones.pendingCount());

        tombstones.failReads = false;
        // Cleared before the write: a retry in between would delete the new row.
        assertTrue(writer.guarded(guard, USER, "conv-1", Instant.now(), "rating:conv-1|2", () -> assertEquals(0, tombstones.pendingCount())));
        assertEquals(0, tombstones.pendingCount());
    }

    @Test
    @DisplayName("a user of another channel has no rows to erase")
    void otherUsers() {
        assertEquals(0, new TeamsReplyMaintenance(replies, guard).erase("discord:app:u1"));
        verifyNoInteractions(replies);
    }

    @Test
    @DisplayName("a conversation delete removes its reply rows and leaves its ratings")
    void conversationDelete() {
        when(replies.deleteByConversation("conv-1")).thenReturn(3L);
        when(replies.countByConversation("conv-1")).thenReturn(1L);
        assertEquals(3, writer.eraseConversation("conv-1"));
        assertEquals(1, writer.countForConversation("conv-1"));
        verifyNoInteractions(ratings);
    }
}
