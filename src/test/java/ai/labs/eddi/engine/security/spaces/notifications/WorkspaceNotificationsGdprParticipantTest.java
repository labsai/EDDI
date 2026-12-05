/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security.spaces.notifications;

import ai.labs.eddi.engine.security.spaces.notifications.WorkspaceNotification.Type;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static ai.labs.eddi.engine.gdpr.ThirdPartyIdentifiers.OTHER_PERSON;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The export of a person's workspace notifications names nobody else. */
class WorkspaceNotificationsGdprParticipantTest {

    private static WorkspaceNotification notification(String recipient, Type type, String actor, String actorLabel, String message) {
        return new WorkspaceNotification("n-" + recipient + "-" + actor, recipient, type, "r1", null, "Agent", actor, actorLabel, "VIEW", message,
                Instant.EPOCH, null);
    }

    @Test
    @DisplayName("the other party of a notification is masked, name included; the person's own id, the admin inbox and the note stay")
    void othersAreMasked() {
        WorkspaceNotifications notifications = mock(WorkspaceNotifications.class);
        when(notifications.export("alice")).thenReturn(List.of(
                // bob shared with alice
                notification("alice", Type.SHARED_WITH_YOU, "bob", "Bob Builder", null),
                // alice asked carol for access, with a note
                notification("carol", Type.ACCESS_REQUESTED, "alice", "Alice", "please"),
                // a notice for the admin inbox alice reads
                notification(WorkspaceNotifications.SYSTEM_ADMINS, Type.UPDATE_AVAILABLE, null, null, null)));
        var participant = new WorkspaceNotificationsGdprParticipant(notifications);

        @SuppressWarnings("unchecked")
        List<WorkspaceNotification> exported = (List<WorkspaceNotification>) participant.export("alice");

        assertEquals("alice", exported.get(0).recipient());
        assertEquals(OTHER_PERSON, exported.get(0).actor());
        assertEquals(OTHER_PERSON, exported.get(0).actorLabel());
        assertEquals(OTHER_PERSON, exported.get(1).recipient());
        assertEquals("alice", exported.get(1).actor());
        assertEquals("Alice", exported.get(1).actorLabel());
        assertEquals("please", exported.get(1).message());
        assertEquals(WorkspaceNotifications.SYSTEM_ADMINS, exported.get(2).recipient());
        assertNull(exported.get(2).actor());
        assertEquals("r1", exported.get(0).resourceId());
    }

    @Test
    @DisplayName("nothing held exports as nothing")
    void empty() {
        WorkspaceNotifications notifications = mock(WorkspaceNotifications.class);
        when(notifications.export("alice")).thenReturn(List.of());

        assertNull(new WorkspaceNotificationsGdprParticipant(notifications).export("alice"));
    }
}
