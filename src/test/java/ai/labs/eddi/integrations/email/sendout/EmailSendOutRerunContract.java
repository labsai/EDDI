/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.sendout;

import ai.labs.eddi.modules.apicalls.impl.ResolvedRequest;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerEntry;
import org.junit.jupiter.params.provider.EnumSource;
import ai.labs.eddi.engine.hitl.tools.ApprovedCallScope;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Callable;
import java.util.Set;
import java.util.ArrayList;
import java.lang.reflect.Proxy;
import java.lang.reflect.InvocationTargetException;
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

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.doAnswer;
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
        assertEquals(Set.of(), ledger().sendOutRunsOtherThan(INTEGRATION, "row-2", "run-9", BOB), "another inbound mail");
        assertEquals(Set.of(), ledger().sendOutRunsOtherThan("another", "row-1", "run-2", BOB), "another integration");
        assertEquals(Set.of(), ledger().sendOutRunsOtherThan(INTEGRATION, "row_1", "run-2", BOB), "the row id is no pattern");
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
        assertTrue(toolOf(support, "run-1").execute(call("call-a", BOB, "Report"), null).contains("\"UNKNOWN\""));
        assertEquals(Set.of("run-1"), ledger().sendOutRunsOtherThan(INTEGRATION, "row-1", "run-2", BOB));

        clear();
        support.sendOut(new EmailControl.SendOut(true, List.of("*@company.com"), null, "never", 1, false, null, null), List.of("company.com"));
        var decision = support.service.check(grant("run-1"), AGENT, args(BOB, "Report", "Hello"));
        toolOf(support, "run-1").execute(call("call-a", CAROL, "Report"), null);
        assertTrue(support.service.send(grant("run-1"), AGENT, CONVERSATION, "call-b", decision).contains("limit for today"));
        assertEquals(Set.of(), ledger().sendOutRunsOtherThan(INTEGRATION, "row-1", "run-2", BOB));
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

    /** Runs {@code request} as the approved call, with the preview it paused on. */
    private static String approved(SendMailTool tool, ToolExecutionRequest request, ResolvedRequest shown) {
        var binding = new ApprovedCallScope.ApprovedCall("sendMail", request.id(), request.arguments(), shown.fingerprint(), false, shown.headers());
        return ApprovedCallScope.run(null, CONVERSATION, null, binding, true,
                () -> ApprovedCallScope.inConversation(CONVERSATION, () -> tool.execute(request, null)));
    }

    @ParameterizedTest
    @EnumSource(value = State.class, names = {"SENT", "PENDING", "FAILED"})
    @DisplayName("an approved repeat with the same call id and text is sent exactly once, whatever the first run left behind")
    default void approvedRepeatIsSentOnce(State firstRun) throws Exception {
        SendOutTestSupport support = internalSends("never");
        ToolExecutionRequest request = call("call-a", BOB, "Report");
        switch (firstRun) {
            case SENT -> assertTrue(toolOf(support, "run-1").execute(request, null).contains("\"SENT\""));
            case PENDING -> sendAndDie(support, request);
            default -> {
                doThrow(new MailSendException(MailSendException.Category.CONNECT, false, "connection reset", null)).when(support.transport)
                        .send(anyString(), any(), any(), anyString());
                assertTrue(toolOf(support, "run-1").execute(request, null).contains("\"UNKNOWN\""));
                doReturn("250 OK").when(support.transport).send(anyString(), any(), any(), anyString());
            }
        }
        assertEquals(List.of(firstRun),
                ledger().findByIntegration(INTEGRATION, LedgerQuery.all(10)).rows().stream().map(LedgerEntry::state).toList());
        submissions(support, BOB, 1);

        SendMailTool secondRun = toolOf(support, "run-2");
        assertEquals(Boolean.TRUE, secondRun.requiresApproval(request));
        ResolvedRequest shown = secondRun.resolver().resolve(request);
        String result = approved(secondRun, request, shown);
        assertTrue(result.contains("\"SENT\""), result);
        submissions(support, BOB, 2);

        approved(secondRun, request, shown);
        submissions(support, BOB, 2);

        ledger().deleteByRecipient(BOB);
        approved(secondRun, request, shown);
        submissions(support, BOB, 2);
    }

    @Test
    @DisplayName("another run mailed the recipient while the approval waited: the approver was not told, so nothing is sent until a new approval")
    default void repeatArisesWhileTheApprovalWaits() throws Exception {
        SendOutTestSupport support = internalSends("every");
        ToolExecutionRequest first = call("call-a", BOB, "Report");
        ToolExecutionRequest second = call("call-b", BOB, "The report");
        SendMailTool firstRun = toolOf(support, "run-1");
        SendMailTool secondRun = toolOf(support, "run-2");
        ResolvedRequest shownFirst = firstRun.resolver().resolve(first);
        ResolvedRequest shownSecond = secondRun.resolver().resolve(second);
        assertFalse(shownSecond.headers().containsKey("Possible repeat"));
        assertTrue(approved(firstRun, first, shownFirst).contains("\"SENT\""));

        String result = approved(secondRun, second, shownSecond);

        assertTrue(result.contains("\"NOT_APPROVED\""), result);
        submissions(support, BOB, 1);

        ToolExecutionRequest askedAgain = call("call-c", BOB, "The report");
        ResolvedRequest shownAgain = secondRun.resolver().resolve(askedAgain);
        assertTrue(shownAgain.headers().containsKey("Possible repeat"));
        assertTrue(approved(secondRun, askedAgain, shownAgain).contains("\"SENT\""));
        submissions(support, BOB, 2);
    }

    @Test
    @DisplayName("two approved runs that both passed the check: the later one is dropped before it is submitted")
    default void approvedRunsRacing() throws Exception {
        SendOutTestSupport support = internalSends("every");
        var second = support.service.check(grant("run-2"), AGENT, args(BOB, "Report", "Hello"));
        assertEquals(EmailSendOutService.Need.APPROVAL, second.need());
        ToolExecutionRequest first = call("call-a", BOB, "Report");
        SendMailTool firstRun = toolOf(support, "run-1");
        assertTrue(approved(firstRun, first, firstRun.resolver().resolve(first)).contains("\"SENT\""));

        assertTrue(support.service.send(grant("run-2"), AGENT, CONVERSATION, "call-b", second).contains("\"NOT_SENT\""));
        submissions(support, BOB, 1);
    }

    @Test
    @DisplayName("the node dies while an approved repeat is sent: a second resume of that call does not send it again")
    default void approvedRepeatInterrupted() throws Exception {
        SendOutTestSupport support = internalSends("never");
        ToolExecutionRequest request = call("call-a", BOB, "Report");
        sendAndDie(support, request);
        SendMailTool secondRun = toolOf(support, "run-2");
        ResolvedRequest shown = secondRun.resolver().resolve(request);
        doAnswer(sent -> {
            throw new Error("the node died");
        }).when(support.transport).send(anyString(), any(), any(), anyString());
        assertThrows(Error.class, () -> approved(secondRun, request, shown));

        assertFalse(approved(secondRun, request, shown).contains("\"SENT\""));
        submissions(support, BOB, 2);
    }

    /**
     * The ledger of one node, which runs {@code afterReserving} after each insert.
     */
    private static IEmailMessageLedger reserving(IEmailMessageLedger ledger, Callable<?> afterReserving) {
        return (IEmailMessageLedger) Proxy.newProxyInstance(IEmailMessageLedger.class.getClassLoader(), new Class<?>[]{IEmailMessageLedger.class},
                (proxy, method, arguments) -> {
                    Object result;
                    try {
                        result = method.invoke(ledger, arguments);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                    if ("insertIfAbsent".equals(method.getName())) {
                        afterReserving.call();
                    }
                    return result;
                });
    }

    private SendOutTestSupport node(IEmailMessageLedger ledger) {
        SendOutTestSupport support = new SendOutTestSupport(Clock.fixed(RERUN_AT, ZoneOffset.UTC), ledger);
        support.sendOut(new EmailControl.SendOut(true, List.of("*@company.com"), null, "never", 20, false, null, null), List.of("company.com"));
        return support;
    }

    @Test
    @DisplayName("two runs reserve before either looks again: exactly one of them sends")
    default void runsReservingTogether() throws Exception {
        CyclicBarrier bothReserved = new CyclicBarrier(2);
        SendOutTestSupport one = node(reserving(ledger(), () -> bothReserved.await(30, TimeUnit.SECONDS)));
        SendOutTestSupport two = node(reserving(ledger(), () -> bothReserved.await(30, TimeUnit.SECONDS)));
        // The loser's row must be given up within the wait, also on a busy machine.
        one.service.racePause = () -> Thread.sleep(500);
        var first = one.service.check(grant("run-1"), AGENT, args(BOB, "Report", "Hello"));
        var second = two.service.check(grant("run-2"), AGENT, args(BOB, "The report", "Hello"));
        assertEquals(EmailSendOutService.Need.DIRECT, first.need());
        assertEquals(EmailSendOutService.Need.DIRECT, second.need());

        try (var nodes = Executors.newFixedThreadPool(2)) {
            var a = nodes.submit(() -> one.service.send(grant("run-1"), AGENT, CONVERSATION, "call-a", first));
            var b = nodes.submit(() -> two.service.send(grant("run-2"), AGENT, CONVERSATION, "call-b", second));
            assertTrue(a.get(60, TimeUnit.SECONDS).contains("\"SENT\""), "the lower run waits for the other to give up");
            assertTrue(b.get(60, TimeUnit.SECONDS).contains("\"NOT_SENT\""));
        }
        submissions(one, BOB, 1);
        submissions(two, BOB, 0);
    }

    @Test
    @DisplayName("the higher run looked again before the lower one reserved and is sending: the lower one does not send")
    default void lowerRunArrivesLate() throws Exception {
        SendOutTestSupport late = node(ledger());
        late.service.racePause = () -> {
        };
        SendOutTestSupport early = node(ledger());
        var lateMail = late.service.check(grant("run-1"), AGENT, args(BOB, "Report", "Hello"));
        var earlyMail = early.service.check(grant("run-2"), AGENT, args(BOB, "Report", "Hello"));
        assertEquals(EmailSendOutService.Need.DIRECT, lateMail.need());
        List<String> lateResult = new ArrayList<>();
        doAnswer(sending -> {
            lateResult.add(late.service.send(grant("run-1"), AGENT, CONVERSATION, "call-a", lateMail));
            return "250 OK";
        }).when(early.transport).send(anyString(), any(), any(), anyString());

        assertTrue(early.service.send(grant("run-2"), AGENT, CONVERSATION, "call-b", earlyMail).contains("\"SENT\""));

        assertTrue(lateResult.get(0).contains("\"NOT_SENT\""), lateResult.toString());
        submissions(early, BOB, 1);
        submissions(late, BOB, 0);
    }

    @Test
    @DisplayName("a send-out without a recorded outcome is noted once, and its sender can still record it")
    default void unconfirmedIsNotedOnce() throws Exception {
        SendOutTestSupport support = internalSends("never");
        sendAndDie(support, call("call-a", BOB, "Report"));
        LedgerEntry row = ledger().findByRecipient(BOB).get(0);

        assertTrue(ledger().noteSendOutUnconfirmed(row.id(), "outcome_unknown", RERUN_AT));
        assertFalse(ledger().noteSendOutUnconfirmed(row.id(), "outcome_unknown", RERUN_AT.plusSeconds(1)), "another node");

        LedgerEntry noted = ledger().findById(row.id()).orElseThrow();
        assertEquals(State.PENDING, noted.state());
        assertEquals("outcome_unknown", noted.lastError());
        assertTrue(ledger().complete(row.id(), noted.claimToken(), State.SENT, null, null, RERUN_AT));
        assertFalse(ledger().noteSendOutUnconfirmed(row.id(), "outcome_unknown", RERUN_AT), "settled");
    }
}
