/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.transport;

import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.engine.mail.MailSendException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MailTransportsTest {

    private final MailTransport imap = mock(MailTransport.class);
    private final MailTransport graph = mock(MailTransport.class);

    private MailTransports transports() {
        when(imap.id()).thenReturn("imap");
        when(graph.id()).thenReturn("graph");
        return new MailTransports(List.of(imap, graph));
    }

    private static EmailChannelSettings settings(String transport) {
        return EmailChannelSettings.from(transport == null ? Map.of("mode", "trigger") : Map.of("mode", "conversation", "transport", transport));
    }

    @Test
    void routesEachCallByTheIntegrationsTransport() throws Exception {
        MailTransport routing = transports().routing();
        routing.open("i1", settings("graph"));
        verify(graph).open("i1", settings("graph"));
        verify(imap, never()).open(anyString(), any());
        when(imap.send(anyString(), any(), any(), anyString())).thenReturn("250 ok");
        assertEquals("250 ok", routing.send("i2", settings("imap"), new byte[0], "a@example.com"));
        verify(graph, never()).send(anyString(), any(), any(), anyString());
    }

    @Test
    void forwardsSendMailAndTheSelfTestKeepingTheSignedFlag() throws Exception {
        MailTransport routing = transports().routing();
        when(graph.sendMail(anyString(), any(), any(), anyString())).thenReturn(new MailTransport.Sent("graph 202", true));
        assertEquals(new MailTransport.Sent("graph 202", true), routing.sendMail("i1", settings("graph"), new byte[0], "a@example.com"));
        when(imap.sendSelfTest(anyString(), any(), any())).thenReturn(new MailTransport.Sent("250 ok", true));
        assertEquals(new MailTransport.Sent("250 ok", true), routing.sendSelfTest("i2", settings("imap"), new byte[0]));
        verify(graph, never()).send(anyString(), any(), any(), anyString());
        verify(imap, never()).sendMail(anyString(), any(), any(), anyString());
    }

    @Test
    void forwardsTheEnvelopeFormsWithEveryRecipient() throws Exception {
        MailTransport routing = transports().routing();
        List<String> envelope = List.of("a@example.com", "cc@example.com");
        when(imap.sendMail(anyString(), any(), any(), eq(envelope))).thenReturn(new MailTransport.Sent("250 ok", true));
        assertEquals(new MailTransport.Sent("250 ok", true), routing.sendMail("i1", settings("imap"), new byte[0], envelope));
        when(graph.send(anyString(), any(), any(), eq(envelope))).thenReturn("graph 202");
        assertEquals("graph 202", routing.send("i2", settings("graph"), new byte[0], envelope));
        verify(imap, never()).sendMail(anyString(), any(), any(), anyString());
        verify(graph, never()).send(anyString(), any(), any(), anyString());
    }

    @Test
    void anIntegrationWithoutATransportIsImap() {
        MailTransports transports = transports();
        assertSame(imap, transports.forSettings(settings(null)));
    }

    @Test
    void anUnknownTransportFailsAsAMailboxAndASendFailure() {
        MailTransport routing = transports().routing();
        assertEquals(MailboxException.Category.CONNECTION,
                assertThrows(MailboxException.class, () -> routing.open("i", settings("pop3"))).getCategory());
        MailSendException e = assertThrows(MailSendException.class, () -> routing.send("i", settings("pop3"), new byte[0], "a@example.com"));
        assertEquals(MailSendException.Category.NOT_CONFIGURED, e.getCategory());
    }
}
