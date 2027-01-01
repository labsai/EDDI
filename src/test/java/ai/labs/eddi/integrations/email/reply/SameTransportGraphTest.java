/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.reply;

import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A held group reply composed for one Graph mailbox never leaves through
 * another.
 */
class SameTransportGraphTest {

    private static EmailChannelSettings graph(String mailbox) {
        Map<String, String> pc = new HashMap<>(Map.of("mode", "conversation", "transport", "graph", "connection", "graph-mail", "address",
                "support@example.com", "processedAction", "move:EDDI Processed"));
        if (mailbox != null) {
            pc.put("mailbox", mailbox);
        }
        return EmailChannelSettings.from(pc);
    }

    @Test
    void theSameMailboxIsTheSameTransport() {
        assertTrue(EmailReplySender.sameTransport(graph("shared@example.com"), graph("Shared@Example.com")));
        // Naming the address as the mailbox changes nothing.
        assertTrue(EmailReplySender.sameTransport(graph(null), graph("support@example.com")));
    }

    @Test
    void anotherMailboxUnderTheSameAddressIsNot() {
        assertFalse(EmailReplySender.sameTransport(graph("shared@example.com"), graph("other@example.com")));
        assertFalse(EmailReplySender.sameTransport(graph(null), graph("other@example.com")));
    }

    @Test
    void imapWithoutARelayIsNotGraph() {
        // Neither has an SMTP origin, so only the transport tells them apart.
        EmailChannelSettings imap = EmailChannelSettings.from(Map.of("mode", "trigger", "transport", "imap", "connection", "graph-mail", "host",
                "imap.example.com", "address", "support@example.com"));
        assertFalse(EmailReplySender.sameTransport(imap, graph(null)));
        assertFalse(EmailReplySender.sameTransport(graph(null), imap));
    }
}
