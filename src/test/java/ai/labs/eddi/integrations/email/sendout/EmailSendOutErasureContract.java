/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.sendout;

import ai.labs.eddi.configs.channels.model.EmailControl;
import ai.labs.eddi.engine.mail.MailSendException;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerEntry;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerQuery;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.State;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static ai.labs.eddi.integrations.email.sendout.SendOutTestSupport.AGENT;
import static ai.labs.eddi.integrations.email.sendout.SendOutTestSupport.CONVERSATION;
import static ai.labs.eddi.integrations.email.sendout.SendOutTestSupport.INTEGRATION;
import static ai.labs.eddi.integrations.email.sendout.SendOutTestSupport.JANE;
import static ai.labs.eddi.integrations.email.sendout.SendOutTestSupport.REQUESTER;
import static ai.labs.eddi.integrations.email.sendout.SendOutTestSupport.args;
import static ai.labs.eddi.integrations.email.sendout.SendOutTestSupport.grant;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A GDPR erasure interleaved with a send, on a ledger store: the daily cap
 * holds and no address comes back. Run against every store.
 */
public interface EmailSendOutErasureContract {

    Instant AT = Instant.parse("2026-11-23T10:00:00Z");

    IEmailMessageLedger ledger();

    void clear() throws Exception;

    @BeforeEach
    default void clearSendOutRows() throws Exception {
        clear();
    }

    /** A send-out integration with a cap of one a day and no requester copy. */
    private SendOutTestSupport cappedAtOne(IEmailMessageLedger store) {
        SendOutTestSupport support = new SendOutTestSupport(Clock.fixed(AT, ZoneOffset.UTC), store);
        support.sendOut(new EmailControl.SendOut(true, List.of("*@customer.com"), null, null, 1, false, null, null), List.of("company.com"));
        return support;
    }

    private static String send(SendOutTestSupport support, String callId) {
        var decision = support.service.check(grant(), AGENT, args(JANE, "Offer", "Hello"));
        if (decision.need() == EmailSendOutService.Need.REFUSED) {
            return support.service.result("REFUSED", decision.refusal());
        }
        return support.service.send(grant(), AGENT, CONVERSATION, callId, decision);
    }

    private LedgerEntry onlyRow() {
        List<LedgerEntry> rows = ledger().findByIntegration(INTEGRATION, LedgerQuery.all(10)).rows();
        assertEquals(1, rows.size(), rows.toString());
        return rows.getFirst();
    }

    private void assertNoAddress(LedgerEntry row) {
        assertNull(row.recipient());
        assertNull(row.requester());
        assertNull(row.providerId(), "a server reply can quote the address");
        assertTrue(row.lastError() == null || !row.lastError().contains("@"), "no error text");
        assertTrue(ledger().findByRecipient(JANE).isEmpty());
        assertTrue(ledger().findByRecipient(REQUESTER).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {REQUESTER, JANE})
    @DisplayName("erasure during SMTP: the reservation keeps counting, the outcome is recorded with no address, nothing is resent")
    default void erasureDuringSubmission(String erased) throws Exception {
        SendOutTestSupport support = cappedAtOne(ledger());
        List<String> during = new ArrayList<>();
        // Decided before the cap is spent, as a repeated run of the same call holds it.
        var decision = support.service.check(grant(), AGENT, args(JANE, "Offer", "Hello"));
        when(support.transport.send(anyString(), any(), any(), anyString())).thenAnswer(call -> {
            assertEquals(1, ledger().deleteByRecipient(erased), "the erasure reports the row and does not wait");
            assertNoAddress(onlyRow());
            during.add(send(support, "call-2"));
            during.add(support.service.send(grant(), AGENT, CONVERSATION, "call-1", decision));
            return "250 2.1.5 " + JANE + " accepted";
        });

        assertTrue(send(support, "call-1").contains("\"SENT\""));

        assertTrue(during.get(0).contains("limit for today"), during.get(0));
        assertTrue(during.get(1).contains("\"ALREADY_HANDLED\""), during.get(1));
        verify(support.transport, times(1)).send(anyString(), any(), any(), anyString());
        LedgerEntry row = onlyRow();
        assertEquals(State.SENT, row.state());
        assertNoAddress(row);
    }

    @Test
    @DisplayName("erasure between the reservation and the final cap check: the row still counts")
    default void erasureBeforeTheFinalCheck() throws Exception {
        IEmailMessageLedger store = mock(IEmailMessageLedger.class, delegatesTo(ledger()));
        doAnswer(call -> {
            boolean inserted = ledger().insertIfAbsent(call.getArgument(0));
            ledger().deleteByRecipient(REQUESTER);
            return inserted;
        }).when(store).insertIfAbsent(any());
        SendOutTestSupport support = cappedAtOne(store);

        assertTrue(send(support, "call-1").contains("\"SENT\""));
        assertEquals(State.SENT, onlyRow().state());
        assertNoAddress(onlyRow());
        assertTrue(send(support, "call-2").contains("limit for today"));
        verify(support.transport, times(1)).send(anyString(), any(), any(), anyString());
    }

    @Test
    @DisplayName("erasure during a failing SMTP send: only the error's category is recorded")
    default void erasureDuringFailedSubmission() throws Exception {
        SendOutTestSupport support = cappedAtOne(ledger());
        when(support.transport.send(anyString(), any(), any(), anyString())).thenAnswer(call -> {
            ledger().deleteByRecipient(JANE);
            throw new MailSendException(MailSendException.Category.values()[0], true, "550 no such user " + JANE, null);
        });

        assertTrue(send(support, "call-1").contains("\"FAILED\""));

        LedgerEntry row = onlyRow();
        assertEquals(State.FAILED, row.state());
        assertEquals(MailSendException.Category.values()[0].name(), row.lastError());
        assertNoAddress(row);
    }

    @Test
    @DisplayName("a stripped row whose worker died is never resent, counts for its day only and leaves by retention")
    default void strippedRowOfADeadWorker() throws Exception {
        SendOutTestSupport support = cappedAtOne(ledger());
        when(support.transport.send(anyString(), any(), any(), anyString())).thenAnswer(call -> {
            ledger().deleteByRecipient(REQUESTER);
            throw new Error("the node died");
        });
        try {
            send(support, "call-1");
        } catch (Error expected) {
            assertEquals("the node died", expected.getMessage());
        }
        LedgerEntry row = onlyRow();
        assertEquals(State.PENDING, row.state());
        assertEquals(0, ledger().countByThreadSince(INTEGRATION, EmailSendOutService.THREAD_KEY, IEmailMessageLedger.Kind.SENDOUT,
                Instant.parse("2026-11-24T00:00:00Z")), "the next day");
        assertEquals(1, ledger().deleteExpired(AT.plus(Duration.ofDays(31))));
    }

    @Test
    @DisplayName("a reservation that is gone at completion: still SENT, nothing written back, one submission")
    default void lostReservation() throws Exception {
        SendOutTestSupport support = cappedAtOne(ledger());
        when(support.transport.send(anyString(), any(), any(), anyString())).thenAnswer(call -> {
            clear();
            return "250 OK";
        });

        assertTrue(send(support, "call-1").contains("\"SENT\""));

        assertTrue(ledger().findByIntegration(INTEGRATION, LedgerQuery.all(10)).rows().isEmpty());
        verify(support.transport, times(1)).send(anyString(), any(), any(), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {REQUESTER, JANE})
    @DisplayName("erasure after submission strips the row: it keeps counting, and the same call is not sent again")
    default void erasureAfterSubmission(String erased) throws Exception {
        SendOutTestSupport support = cappedAtOne(ledger());
        var decision = support.service.check(grant(), AGENT, args(JANE, "Offer", "Hello"));
        assertTrue(send(support, "call-1").contains("\"SENT\""));

        assertEquals(1, ledger().deleteByRecipient(erased));

        assertNoAddress(onlyRow());
        assertTrue(send(support, "call-2").contains("limit for today"));
        String again = support.service.send(grant(), AGENT, CONVERSATION, "call-1", decision);
        assertTrue(again.contains("\"ALREADY_HANDLED\""), again);
        assertEquals(0, ledger().deleteByRecipient(erased), "nothing names the address any more");
        verify(support.transport, times(1)).send(anyString(), any(), any(), anyString());
    }

    @Test
    @DisplayName("a stripped row's key names the call only: nothing of the address or the content")
    default void strippedKeyNamesTheCallOnly() {
        SendOutTestSupport support = cappedAtOne(ledger());
        send(support, "call-1");

        ledger().deleteByRecipient(JANE);

        LedgerEntry row = onlyRow();
        String call = EmailSendOutService.digest(CONVERSATION + "\ncall-1");
        assertEquals(IEmailMessageLedger.ERASED_SENDOUT_KEY + call + ":" + row.id(), row.idempotencyKey());
        assertTrue(ledger().hasErasedSendOut(INTEGRATION, call));
        assertFalse(ledger().hasErasedSendOut("another", call));
    }

    @ParameterizedTest
    @ValueSource(strings = {REQUESTER, JANE})
    @DisplayName("erasure strips the rows that name the address and leaves another send-out row as it is")
    default void erasureLeavesOtherRows(String erased) {
        SendOutTestSupport support = cappedAtOne(ledger());
        send(support, "call-1");
        LedgerEntry other = new LedgerEntry("other-row", INTEGRATION, IEmailMessageLedger.Kind.SENDOUT, IEmailMessageLedger.Direction.OUT,
                "<other@company.com>", null, "sendout:" + AGENT, IEmailMessageLedger.sendOutKey("other-call", "other-mail"),
                "john@customer.com", State.SENT, 1, AT, "other-claim", "250 OK", null, AT, AT, AT.plus(Duration.ofDays(30)),
                EmailSendOutService.THREAD_KEY).withRequester("colleague@company.com");
        assertTrue(ledger().insertIfAbsent(other));

        assertEquals(1, ledger().deleteByRecipient(erased));

        LedgerEntry kept = ledger().findById(other.id()).orElseThrow();
        assertEquals(other.recipient(), kept.recipient());
        assertEquals(other.requester(), kept.requester());
        assertEquals(other.providerId(), kept.providerId());
        assertEquals(other.state(), kept.state());
        assertEquals(other.claimToken(), kept.claimToken());
        assertEquals(other.idempotencyKey(), kept.idempotencyKey());
    }

    @Test
    @DisplayName("a repeated call while its mail is being submitted: UNKNOWN, one submission")
    default void repeatedWhilePending() throws Exception {
        SendOutTestSupport support = cappedAtOne(ledger());
        List<String> during = new ArrayList<>();
        var decision = support.service.check(grant(), AGENT, args(JANE, "Offer", "Hello"));
        when(support.transport.send(anyString(), any(), any(), anyString())).thenAnswer(call -> {
            during.add(support.service.send(grant(), AGENT, CONVERSATION, "call-1", decision));
            return "250 OK";
        });

        send(support, "call-1");

        assertTrue(during.get(0).contains("\"UNKNOWN\""), during.get(0));
        verify(support.transport, times(1)).send(anyString(), any(), any(), anyString());
    }
}
