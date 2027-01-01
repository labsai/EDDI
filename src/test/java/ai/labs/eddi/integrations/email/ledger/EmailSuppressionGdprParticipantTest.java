/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.ledger;

import ai.labs.eddi.engine.security.spaces.directory.IUserDirectoryStore;
import jakarta.enterprise.inject.Instance;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Direction;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Kind;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerEntry;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.State;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class EmailSuppressionGdprParticipantTest {

    @Test
    @DisplayName("an entry stored under the spelling the request uses is exported once and erased, whatever escapes that has")
    @SuppressWarnings("unchecked")
    void storedSpelling() throws Exception {
        String spelled = "\"a\\lice\"@example.com";
        Instance<IUserDirectoryStore> directory = mock(Instance.class);
        for (String userId : List.of(spelled, "email:int-1:" + spelled)) {
            var store = new InMemoryEmailSuppressionStore();
            var participant = new EmailSuppressionGdprParticipant(store, new EmailLedgerGdprParticipant(new InMemoryEmailMessageLedger(), directory));
            store.suppress("int-1", spelled, "manual", Instant.EPOCH);
            store.suppress("int-1", "alice@example.com", "manual", Instant.EPOCH);
            assertEquals(2, ((List<Map<String, Object>>) participant.export(userId)).size());
            assertEquals(2, participant.erase(userId));
            assertNull(participant.export(userId));

            var ledger = new InMemoryEmailMessageLedger();
            for (String recipient : List.of(spelled, "\"alice\"@example.com", "alice@example.com", "bob@example.com")) {
                ledger.insertIfAbsent(
                        new LedgerEntry(recipient, "int-1", Kind.TRIGGER, Direction.IN, "<" + recipient.hashCode() + "@x.com>", null, null,
                                "in:" + recipient, recipient, State.DONE, 1, null, null, null, null, Instant.EPOCH, Instant.EPOCH, Instant.MAX));
            }
            var rows = new EmailLedgerGdprParticipant(ledger, directory);
            assertEquals(3, ((List<Map<String, Object>>) rows.export(userId)).size());
            assertEquals(3, rows.erase(userId));
            assertNull(rows.export(userId));
            assertEquals(1, ledger.findByRecipient("bob@example.com").size());
        }
    }

    @Test
    @DisplayName("an email identity's suppression entries are exported and erased, across integrations")
    @SuppressWarnings("unchecked")
    void eraseAndExport() throws Exception {
        var store = new InMemoryEmailSuppressionStore();
        Instant now = Instant.parse("2026-10-25T10:00:00Z");
        store.suppress("int-1", "alice@example.com", "bounce:5.1.1", now);
        store.suppress("int-2", "alice@example.com", "bounce:5.1.1", now);
        store.suppress("int-2", "bob@example.com", "bounce:5.1.1", now);
        Instance<IUserDirectoryStore> directory = mock(Instance.class);
        var participant = new EmailSuppressionGdprParticipant(store, new EmailLedgerGdprParticipant(new InMemoryEmailMessageLedger(), directory));

        assertEquals("emailSuppressions", participant.name());
        var exported = (List<Map<String, Object>>) participant.export("email:int-1:alice@example.com");
        assertEquals(2, exported.size());
        assertEquals("alice@example.com", exported.get(0).get("address"));
        assertEquals(2, participant.erase("alice@example.com"));
        assertFalse(store.isSuppressed("int-1", "alice@example.com"));
        assertTrue(store.isSuppressed("int-2", "bob@example.com"));
        assertNull(participant.export("alice@example.com"));
    }
}
