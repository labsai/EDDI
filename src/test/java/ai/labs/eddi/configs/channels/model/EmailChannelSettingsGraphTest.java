/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels.model;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code transport: graph}: what a Graph integration accepts and refuses. */
class EmailChannelSettingsGraphTest {

    private static Map<String, String> graph(Map<String, String> extra) {
        Map<String, String> pc = new HashMap<>(Map.of("mode", "conversation", "transport", "graph", "connection", "graph-mail", "address",
                "support@example.com", "processedAction", "move:EDDI Processed"));
        pc.putAll(extra);
        return pc;
    }

    private static boolean mentions(List<String> errors, String text) {
        return errors.stream().anyMatch(e -> e.contains(text));
    }

    @Test
    void aGraphConversationNeedsNoHostAndNoSmtp() {
        assertEquals(List.of(), EmailChannelSettings.validate(graph(Map.of())));
        EmailChannelSettings settings = EmailChannelSettings.from(graph(Map.of()));
        assertTrue(settings.usesGraph());
        assertEquals("support@example.com", settings.graphMailbox());
    }

    @Test
    void refusesTheImapKeysWithAValue() {
        for (String key : List.of("host", "port", "smtpHost", "smtpPort")) {
            List<String> errors = EmailChannelSettings.validate(graph(Map.of(key, "993")));
            assertTrue(mentions(errors, "platformConfig." + key + " belongs to transport 'imap'"), key + ": " + errors);
        }
        // Blank is no value.
        assertEquals(List.of(), EmailChannelSettings.validate(graph(Map.of("host", " "))));
    }

    @Test
    void requiresMoveAsTheProcessedAction() {
        for (String action : List.of("flag", "label:Done")) {
            assertTrue(mentions(EmailChannelSettings.validate(graph(Map.of("processedAction", action))), "requires platformConfig.processedAction"),
                    action);
        }
        Map<String, String> absent = graph(Map.of());
        absent.remove("processedAction");
        assertTrue(mentions(EmailChannelSettings.validate(absent), "requires platformConfig.processedAction"));
    }

    @Test
    void theMailboxIsAnAddressOrAnObjectId() {
        String objectId = "1B2C3D4E-0000-4000-8000-00000000ABCD";
        EmailChannelSettings settings = EmailChannelSettings.from(graph(Map.of("mailbox", objectId)));
        assertEquals(objectId.toLowerCase(), settings.graphMailbox());
        assertTrue(mentions(EmailChannelSettings.validate(graph(Map.of("mailbox", "not a mailbox"))), "platformConfig.mailbox"));
    }

    @Test
    void theCanaryMustBeAnotherMailbox() {
        assertEquals(List.of(), EmailChannelSettings.validate(graph(Map.of("canaryMailbox", "ceo@example.com"))));
        assertTrue(mentions(EmailChannelSettings.validate(graph(Map.of("canaryMailbox", "Support@Example.com"))), "another mailbox"));
        assertTrue(mentions(EmailChannelSettings.validate(graph(Map.of("canaryMailbox", "nope"))), "canaryMailbox must be"));
    }

    @Test
    void theGraphKeysAreRefusedOnImap() {
        Map<String, String> imap = new HashMap<>(Map.of("mode", "trigger", "transport", "imap", "connection", "c", "host", "imap.example.com",
                "address", "support@example.com", "canaryMailbox", "ceo@example.com"));
        assertTrue(mentions(EmailChannelSettings.validate(imap), "platformConfig.canaryMailbox belongs to transport 'graph'"));
    }

    @Test
    void anUnknownTransportIsNamed() {
        assertTrue(mentions(EmailChannelSettings.validate(graph(Map.of("transport", "pop3"))), "Supported: imap, graph"));
    }

    @Test
    void warnsWithoutACanary() {
        assertTrue(EmailChannelSettings.warnings(EmailChannelSettings.from(graph(Map.of()))).contains(EmailChannelSettings.WARNING_GRAPH_NO_CANARY));
        assertFalse(EmailChannelSettings.warnings(EmailChannelSettings.from(graph(Map.of("canaryMailbox", "ceo@example.com"))))
                .contains(EmailChannelSettings.WARNING_GRAPH_NO_CANARY));
    }

    @Test
    void imapKeepsItsRules() {
        Map<String, String> imap = new HashMap<>(Map.of("mode", "conversation", "transport", "imap", "connection", "c", "host", "imap.example.com",
                "address", "support@example.com"));
        assertTrue(mentions(EmailChannelSettings.validate(imap), "requires platformConfig.smtpHost"));
        imap.remove("host");
        assertTrue(mentions(EmailChannelSettings.validate(imap), "requires platformConfig.host"));
        assertNull(EmailChannelSettings.from(imap).canaryMailbox());
    }
}
