/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.sendout;

import ai.labs.eddi.configs.channels.model.EmailControl;
import ai.labs.eddi.engine.mail.MailSendException;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerQuery;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.State;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static ai.labs.eddi.integrations.email.sendout.SendOutTestSupport.AGENT;
import static ai.labs.eddi.integrations.email.sendout.SendOutTestSupport.CONVERSATION;
import static ai.labs.eddi.integrations.email.sendout.SendOutTestSupport.INTEGRATION;
import static ai.labs.eddi.integrations.email.sendout.SendOutTestSupport.REQUESTER;
import static ai.labs.eddi.integrations.email.sendout.SendOutTestSupport.args;
import static ai.labs.eddi.integrations.email.sendout.SendOutTestSupport.grant;
import static ai.labs.eddi.integrations.email.sendout.SendOutTestSupport.mailTurn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The node dies after a send that needed no approval, before the turn is
 * stored: the inbound mail runs again and the provider issues new tool-call
 * ids. Run against every store.
 */
public interface EmailSendOutRerunContract {

    Instant RERUN_AT = Instant.parse("2026-11-23T10:00:00Z");
    String BOB = "bob@company.com";
    String CAROL = "carol@company.com";

    IEmailMessageLedger ledger();

    void clear() throws Exception;

    @BeforeEach
    default void clearRerunRows() throws Exception {
        clear();
    }

    private SendOutTestSupport internalSends(String approveInternal) {
        SendOutTestSupport support = new SendOutTestSupport(Clock.fixed(RERUN_AT, ZoneOffset.UTC), ledger());
        support.sendOut(new EmailControl.SendOut(true, List.of("*@company.com"), null, approveInternal, 20, false, null, null),
                List.of("company.com"));
        return support;
    }

    private static ToolExecutionRequest call(String id, String recipient, String subject) {
        return ToolExecutionRequest.builder().id(id).name("sendMail").arguments(args(recipient, subject, "Hello")).build();
    }

    private static SendMailTool toolOf(SendOutTestSupport support, String run) {
        IConversationMemory turn = mailTurn("email:" + INTEGRATION + ":" + REQUESTER, run);
        return new SendMailTool(support.service, turn);
    }

    /** The mail server takes the mail, then the node dies. */
    private static void sendAndDie(SendOutTestSupport support, ToolExecutionRequest request) throws Exception {
        when(support.transport.send(anyString(), any(), any(), anyString())).thenAnswer(sent -> {
            throw new Error("the node died");
        });
        SendMailTool firstRun = toolOf(support, "run-1");
        assertEquals(Boolean.FALSE, firstRun.requiresApproval(request), "sent without asking");
        assertThrows(Error.class, () -> firstRun.execute(request, null));
        doReturn("250 OK").when(support.transport).send(anyString(), any(), any(), anyString());
    }

    private static void submissions(SendOutTestSupport support, String recipient, int expected) throws Exception {
        verify(support.transport, times(expected)).send(anyString(), any(), any(), eq(recipient));
    }

    @Test
    @DisplayName("a second run with new tool-call ids does not send the mail again: it waits for a person, who is told why")
    default void secondRunDoesNotResend() throws Exception {
        SendOutTestSupport support = internalSends("never");
        sendAndDie(support, call("call-a", BOB, "Report"));

        SendMailTool secondRun = toolOf(support, "run-2");
        // The model words it differently this time.
        ToolExecutionRequest again = call("call-b", BOB, "The report");
        assertEquals(Boolean.TRUE, secondRun.requiresApproval(again));
        assertTrue(secondRun.resolver().resolve(again).headers().containsKey("Possible repeat"));
        String result = secondRun.execute(again, null);

        assertTrue(result.contains("\"NOT_APPROVED\""), result);
        submissions(support, BOB, 1);
    }

    @Test
    @DisplayName("approveInternal new: the address the first run made known still waits for a person on the second run")
    default void secondRunOfAKnownRecipient() throws Exception {
        SendOutTestSupport support = internalSends("never");
        toolOf(support, "run-1").execute(call("call-a", BOB, "Report"), null);
        support.sendOut(new EmailControl.SendOut(true, List.of("*@company.com"), null, "new", 20, false, null, null), List.of("company.com"));
        assertTrue(ledger().hasSentOut(INTEGRATION, BOB));

        assertEquals(Boolean.TRUE, toolOf(support, "run-2").requiresApproval(call("call-b", BOB, "Report")));
        submissions(support, BOB, 1);
    }

    @Test
    @DisplayName("a second, different mail stays possible: in the same run, to another recipient, and for another inbound mail")
    default void differentMailsStillGoOut() throws Exception {
        SendOutTestSupport support = internalSends("never");
        SendMailTool firstRun = toolOf(support, "run-1");
        assertTrue(firstRun.execute(call("call-a", BOB, "Report"), null).contains("\"SENT\""));
        assertTrue(firstRun.execute(call("call-b", BOB, "Invoice"), null).contains("\"SENT\""), "same run, same recipient");

        SendMailTool secondRun = toolOf(support, "run-2");
        assertTrue(secondRun.execute(call("call-c", CAROL, "Report"), null).contains("\"SENT\""), "the first run never mailed carol");

        submissions(support, BOB, 2);
        submissions(support, CAROL, 1);
        assertFalse(ledger().hasSendOutOfOtherRun(INTEGRATION, "row-2", "run-9", BOB), "another inbound mail");
        assertFalse(ledger().hasSendOutOfOtherRun("another", "row-1", "run-2", BOB), "another integration");
        assertFalse(ledger().hasSendOutOfOtherRun(INTEGRATION, "row_1", "run-2", BOB), "the row id is no pattern");
    }

    @ParameterizedTest
    @ValueSource(strings = {REQUESTER, BOB})
    @DisplayName("the first run's row was erased meanwhile: the second run still does not resend")
    default void erasedBetweenTheRuns(String erased) throws Exception {
        SendOutTestSupport support = internalSends("never");
        sendAndDie(support, call("call-a", BOB, "Report"));
        assertEquals(1, ledger().deleteByRecipient(erased));

        assertTrue(toolOf(support, "run-2").execute(call("call-b", BOB, "Report"), null).contains("\"NOT_APPROVED\""));
        submissions(support, BOB, 1);
    }

    @Test
    @DisplayName("a failed first attempt counts, because the server may have taken the mail; one that was never submitted does not")
    default void failedAndSuppressedAttempts() throws Exception {
        SendOutTestSupport support = internalSends("never");
        when(support.transport.send(anyString(), any(), any(), anyString()))
                .thenThrow(new MailSendException(MailSendException.Category.CONNECT, false, "connection reset", null));
        assertTrue(toolOf(support, "run-1").execute(call("call-a", BOB, "Report"), null).contains("\"FAILED\""));
        assertTrue(ledger().hasSendOutOfOtherRun(INTEGRATION, "row-1", "run-2", BOB));

        clear();
        support.sendOut(new EmailControl.SendOut(true, List.of("*@company.com"), null, "never", 1, false, null, null), List.of("company.com"));
        var decision = support.service.check(grant("run-1"), AGENT, args(BOB, "Report", "Hello"));
        toolOf(support, "run-1").execute(call("call-a", CAROL, "Report"), null);
        assertTrue(support.service.send(grant("run-1"), AGENT, CONVERSATION, "call-b", decision).contains("limit for today"));
        assertFalse(ledger().hasSendOutOfOtherRun(INTEGRATION, "row-1", "run-2", BOB));
    }

    @Test
    @DisplayName("two runs that both passed the check: the later one is dropped before it is submitted")
    default void runsRacing() throws Exception {
        SendOutTestSupport support = internalSends("never");
        var second = support.service.check(grant("run-2"), AGENT, args(BOB, "Report", "Hello"));
        assertEquals(EmailSendOutService.Need.DIRECT, second.need());
        assertTrue(toolOf(support, "run-1").execute(call("call-a", BOB, "Report"), null).contains("\"SENT\""));

        String result = support.service.send(grant("run-2"), AGENT, CONVERSATION, "call-b", second);

        assertTrue(result.contains("\"NOT_SENT\""), result);
        submissions(support, BOB, 1);
        assertEquals(1, ledger().findByIntegration(INTEGRATION, LedgerQuery.all(10)).rows().stream()
                .filter(row -> row.state() == State.SUPPRESSED).count());
    }
}
