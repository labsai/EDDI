/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.sendout;

import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.configs.channels.model.EmailControl;
import ai.labs.eddi.engine.mail.MailSendException;
import ai.labs.eddi.integrations.email.EmailIntegrationDirectory.EmailIntegration;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerEntry;
import ai.labs.eddi.integrations.email.ledger.InMemoryEmailMessageLedger;
import ai.labs.eddi.integrations.email.transport.MailTransport;
import ai.labs.eddi.integrations.email.transport.MailTransports;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * A send-out leaves through the integration's own transport. Graph delivers to
 * the addresses the headers name, so the mail and the requester's copy are one
 * submission there; SMTP keeps its two envelopes.
 */
class SendOutOverGraphTest {

    private final SendOutTestSupport support = new SendOutTestSupport();
    private final MailTransport imap = mock(MailTransport.class);
    private final MailTransport graph = mock(MailTransport.class);
    private EmailSendOutService service;

    @BeforeEach
    void setUp() throws Exception {
        when(imap.id()).thenReturn("imap");
        when(graph.id()).thenReturn("graph");
        when(graph.send(anyString(), any(), any(), anyString())).thenReturn("graph 202");
        when(graph.send(anyString(), any(), any(), anyList())).thenReturn("graph 202");
        when(imap.send(anyString(), any(), any(), anyString())).thenReturn("250 OK");
        service = new EmailSendOutService(support.directory, support.ledger, support.suppressions, new MailTransports(List.of(imap, graph)),
                Duration.ofDays(30));
        clearInvocations(imap, graph);
    }

    private void overGraph() {
        support.configuration.setPlatformConfig(new HashMap<>(Map.of("mode", "conversation", "transport", "graph", "connection", "graph-mail",
                "address", "eddi@company.com", "processedAction", "move:EDDI Processed")));
        when(support.directory.find(SendOutTestSupport.INTEGRATION)).thenReturn(Optional.of(new EmailIntegration(SendOutTestSupport.INTEGRATION,
                support.configuration, EmailChannelSettings.from(support.configuration.getPlatformConfig()))));
    }

    private String send() {
        return send(true);
    }

    private String send(boolean copyRequester) {
        return service.send(SendOutTestSupport.grant(), SendOutTestSupport.AGENT, SendOutTestSupport.CONVERSATION, "call-1",
                new EmailSendOutService.Decision(EmailSendOutService.Need.APPROVAL, null, SendOutTestSupport.JANE, "Offer", "Hello Jane", "hash",
                        false, copyRequester, false));
    }

    @Test
    void theMailAndTheRequestersCopyAreOneGraphSubmission() throws Exception {
        overGraph();
        String result = send();
        assertTrue(result.contains("the requester got a copy"), result);
        verify(graph).send(eq(SendOutTestSupport.INTEGRATION), any(), any(),
                eq(List.of(SendOutTestSupport.JANE, SendOutTestSupport.REQUESTER)));
        verifyNoMoreInteractions(graph);
        verifyNoInteractions(imap);
    }

    @Test
    void aStoppedRequesterIsNotInTheGraphSubmission() throws Exception {
        overGraph();
        support.suppressions.suppress(SendOutTestSupport.INTEGRATION, SendOutTestSupport.REQUESTER, "manual", Instant.now());
        String result = send();
        assertTrue(result.contains("SENT") && result.contains("without the requester's copy"), result);
        verify(graph).send(eq(SendOutTestSupport.INTEGRATION), any(), any(), eq(SendOutTestSupport.JANE));
        verifyNoMoreInteractions(graph);
        verifyNoInteractions(imap);
    }

    @Test
    void aRequesterStoppedRightBeforeTheSubmissionIsNotInIt() throws Exception {
        overGraph();
        var ledger = new InMemoryEmailMessageLedger() {
            @Override
            public synchronized boolean insertIfAbsent(LedgerEntry entry) {
                support.suppressions.suppress(SendOutTestSupport.INTEGRATION, SendOutTestSupport.REQUESTER, "manual", Instant.now());
                return super.insertIfAbsent(entry);
            }
        };
        service = new EmailSendOutService(support.directory, ledger, support.suppressions, new MailTransports(List.of(imap, graph)),
                Duration.ofDays(30));
        clearInvocations(imap, graph);

        String result = send();

        assertTrue(result.contains("SENT") && result.contains("without the requester's copy"), result);
        var mime = ArgumentCaptor.forClass(byte[].class);
        verify(graph).send(eq(SendOutTestSupport.INTEGRATION), any(), mime.capture(), eq(SendOutTestSupport.JANE));
        String mail = new String(mime.getValue(), StandardCharsets.UTF_8);
        assertFalse(mail.contains(SendOutTestSupport.REQUESTER), mail);
        assertTrue(mail.contains(ledger.all().get(0).messageId()), "the mail the row names");
        verifyNoMoreInteractions(graph);
    }

    @Test
    void withoutACopyGraphGetsTheRecipientAlone() throws Exception {
        support.sendOut(new EmailControl.SendOut(true, List.of("*@customer.com"), null, null, null, false, null, null), List.of("company.com"));
        overGraph();
        String result = send(false);
        assertTrue(result.contains("The mail was sent."), result);
        verify(graph).send(eq(SendOutTestSupport.INTEGRATION), any(), any(), eq(SendOutTestSupport.JANE));
        verifyNoMoreInteractions(graph);
    }

    @Test
    void aRefusedGraphSubmissionIsReportedAsNotSent() throws Exception {
        overGraph();
        when(graph.send(anyString(), any(), any(), anyList()))
                .thenThrow(new MailSendException(MailSendException.Category.REJECTED, true, "no", null));
        String result = send();
        assertTrue(result.contains("FAILED"), result);
        assertFalse(result.contains("got a copy"), result);
        verify(graph, never()).send(anyString(), any(), any(), anyString());
    }

    @Test
    void aBrokenConnectionLeavesTheOutcomeUnknown() throws Exception {
        overGraph();
        when(graph.send(anyString(), any(), any(), anyList()))
                .thenThrow(new MailSendException(MailSendException.Category.CONNECT, false, "timed out", new HttpTimeoutException("timed out")));
        String result = send();
        assertTrue(result.contains("UNKNOWN") && result.contains("may have been sent"), result);
        String again = send();
        assertTrue(again.contains("UNKNOWN") && again.contains("not sent again"), again);
        verify(graph, times(1)).send(anyString(), any(), any(), anyList());
    }

    @Test
    void anUnexpectedErrorLeavesTheOutcomeUnknown() throws Exception {
        overGraph();
        when(graph.send(anyString(), any(), any(), anyList())).thenThrow(new IllegalStateException("bug"));
        assertTrue(send().contains("UNKNOWN"));
        assertTrue(send().contains("not sent again"));
        verify(graph, times(1)).send(anyString(), any(), any(), anyList());
    }

    @Test
    void aConnectionThatWasNeverMadeSentNothing() throws Exception {
        overGraph();
        when(graph.send(anyString(), any(), any(), anyList()))
                .thenThrow(new MailSendException(MailSendException.Category.CONNECT, false, "refused",
                        new IOException(new ConnectException("refused"))));
        assertTrue(send().contains("it was not sent"));
    }

    @Test
    void aThrottledMailWasNotSent() throws Exception {
        overGraph();
        when(graph.send(anyString(), any(), any(), anyList()))
                .thenThrow(new MailSendException(MailSendException.Category.OTHER, false, "throttled", null).withRetryAfter(Duration.ofSeconds(90)));
        assertTrue(send().contains("it was not sent"));
    }

    @Test
    void anImapIntegrationKeepsItsTwoEnvelopes() throws Exception {
        String result = send();
        assertTrue(result.contains("the requester got a copy"), result);
        verify(imap).send(eq(SendOutTestSupport.INTEGRATION), any(), any(), eq(SendOutTestSupport.JANE));
        verify(imap).send(eq(SendOutTestSupport.INTEGRATION), any(), any(), eq(SendOutTestSupport.REQUESTER));
        verify(imap, times(2)).send(anyString(), any(), any(), anyString());
        verifyNoInteractions(graph);
    }
}
