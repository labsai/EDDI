/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.reply;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.integrations.email.EmailApprovalNotes;
import ai.labs.eddi.integrations.email.EmailIntegrationDirectory;
import ai.labs.eddi.integrations.email.EmailIntegrationDirectory.EmailIntegration;
import ai.labs.eddi.integrations.email.EmailOwnerNotifier;
import ai.labs.eddi.integrations.email.EmailUserIdentity;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerEntry;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.State;
import ai.labs.eddi.integrations.email.ledger.InMemoryEmailMessageLedger;
import ai.labs.eddi.integrations.email.ledger.InMemoryEmailSuppressionStore;
import ai.labs.eddi.modules.templating.impl.TemplatingEngine;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.qute.Engine;
import jakarta.enterprise.inject.Instance;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;

import static ai.labs.eddi.integrations.email.reply.EmailReplyTestSupport.CONVERSATION;
import static ai.labs.eddi.integrations.email.reply.EmailReplyTestSupport.INTEGRATION;
import static ai.labs.eddi.integrations.email.reply.EmailReplyTestSupport.MESSAGE_ID;
import static ai.labs.eddi.integrations.email.reply.EmailReplyTestSupport.NOW;
import static ai.labs.eddi.integrations.email.reply.EmailReplyTestSupport.SENDER;
import static ai.labs.eddi.integrations.email.reply.EmailReplyTestSupport.conversationConfig;
import static ai.labs.eddi.integrations.email.reply.EmailReplyTestSupport.mail;
import static ai.labs.eddi.integrations.email.reply.EmailReplyTestSupport.output;
import static ai.labs.eddi.integrations.email.reply.EmailReplyTestSupport.snapshot;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The reply side of the email approval gate (email plan v3 §8.1): an approved
 * held start puts the mail back for the poll without replying, a rejected held
 * mail is answered with {@code rejectedReply} (or not at all), and an approved
 * paused turn becomes an answered contact.
 */
class EmailReplySenderApprovalGateTest {

    InMemoryEmailMessageLedger ledger;
    IConversationService conversations;
    EmailReplySenderTest.RecordingTransport transport;
    EmailReplySender sender;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ledger = new InMemoryEmailMessageLedger();
        EmailIntegrationDirectory directory = mock(EmailIntegrationDirectory.class);
        var configuration = new ChannelIntegrationConfiguration();
        configuration.setName("Orders");
        configuration.setChannelType("email");
        configuration.setPlatformConfig(new HashMap<>(conversationConfig(Map.of())));
        when(directory.find(INTEGRATION))
                .thenReturn(
                        Optional.of(new EmailIntegration(INTEGRATION, configuration, EmailChannelSettings.from(configuration.getPlatformConfig()))));
        conversations = mock(IConversationService.class);
        transport = new EmailReplySenderTest.RecordingTransport();
        Instance<AuditLedgerService> audits = mock(Instance.class);
        sender = new EmailReplySender(ledger, new InMemoryEmailSuppressionStore(), directory, conversations, transport,
                new EmailReplyComposer(new TemplatingEngine(Engine.builder().addDefaults().strictRendering(false).build())),
                mock(EmailOwnerNotifier.class), audits, mock(GdprPseudonymizer.class), new SimpleMeterRegistry(), Runnable::run,
                Duration.ofDays(30), 3, Duration.ofMinutes(1));
    }

    private void storeInbound(String note) {
        LedgerEntry base = EmailReplyTestSupport.inbound(State.DONE);
        // A held start has its approval state as well as the note.
        String approval = EmailApprovalNotes.AWAITING_START.equals(note) ? note : null;
        ledger.put(new LedgerEntry(base.id(), base.integrationId(), base.kind(), base.direction(), base.messageId(), base.conversationId(),
                base.sourceRef(), base.idempotencyKey(), base.recipient(), base.state(), base.attempts(), null, null, null, note, base.createdAt(),
                base.updatedAt(), base.expiresAt(), approval, approval == null ? null : "ab".repeat(32)));
    }

    private static ConversationOutput decidedStep(String text, HitlVerdict verdict) {
        ConversationOutput step = output(text, mail());
        step.put("hitlDecision", verdict.name());
        return step;
    }

    private LedgerEntry stored() {
        return ledger.findById("in-1").orElseThrow();
    }

    private void conversation(ConversationState state, ConversationOutput... outputs) throws Exception {
        when(conversations.readConversation(CONVERSATION, true, false, List.of()))
                .thenReturn(snapshot(state, EmailUserIdentity.perSender(INTEGRATION, SENDER), outputs));
    }

    private static ConversationOutput rejectedStep(String reply) {
        ConversationOutput step = output(reply, mail());
        step.put(EmailApprovalGate.REJECTED_OUTPUT_KEY, EmailApprovalGate.REJECTED_OUTPUT_VALUE);
        return step;
    }

    @Test
    @DisplayName("an approved held start: the row goes back to RECEIVED for the poll, and nothing is sent now")
    void approvedStartReturnsMailToPoll() throws Exception {
        storeInbound(EmailApprovalNotes.AWAITING_START);
        conversation(ConversationState.READY, output("Hello, I am the order desk.", mail()));

        assertTrue(sender.onResumeCompleted(CONVERSATION, HitlVerdict.APPROVED, NOW).isEmpty());

        assertEquals(State.RECEIVED, stored().state());
        assertEquals(EmailApprovalNotes.START_APPROVED, stored().lastError());
        assertEquals(EmailApprovalNotes.START_APPROVED, stored().approvalState());
        assertEquals("ab".repeat(32), stored().contentHash(), "the hash stays to bind the re-fetch");
        assertTrue(transport.recipients.isEmpty(), "the mail's own turn answers it");
    }

    @Test
    @DisplayName("trigger mode: an approved held start still goes back to the poll (no reply is ever sent)")
    void approvedStartInTriggerMode() throws Exception {
        var configuration = new ChannelIntegrationConfiguration();
        configuration.setName("Orders");
        configuration.setChannelType("email");
        Map<String, String> trigger = new HashMap<>(conversationConfig(Map.of()));
        trigger.put("mode", "trigger");
        configuration.setPlatformConfig(trigger);
        EmailIntegrationDirectory directory = mock(EmailIntegrationDirectory.class);
        when(directory.find(INTEGRATION))
                .thenReturn(Optional.of(new EmailIntegration(INTEGRATION, configuration, EmailChannelSettings.from(trigger))));
        sender = new EmailReplySender(ledger, new InMemoryEmailSuppressionStore(), directory, conversations, transport,
                new EmailReplyComposer(new TemplatingEngine(Engine.builder().addDefaults().strictRendering(false).build())),
                mock(EmailOwnerNotifier.class), mock(Instance.class), mock(GdprPseudonymizer.class), new SimpleMeterRegistry(), Runnable::run,
                Duration.ofDays(30), 3, Duration.ofMinutes(1));
        storeInbound(EmailApprovalNotes.AWAITING_START);
        conversation(ConversationState.READY, decidedStep("Hello.", HitlVerdict.APPROVED));

        sender.onResumeCompleted(CONVERSATION, HitlVerdict.APPROVED, NOW);

        assertEquals(State.RECEIVED, stored().state());
        assertEquals(EmailApprovalNotes.START_APPROVED, stored().approvalState());
    }

    private void storeApproved(State state, String note) {
        LedgerEntry base = EmailReplyTestSupport.inbound(State.DONE);
        ledger.put(new LedgerEntry(base.id(), base.integrationId(), base.kind(), base.direction(), base.messageId(), base.conversationId(),
                base.sourceRef(), base.idempotencyKey(), base.recipient(), state, base.attempts(), null, null, null, note, base.createdAt(),
                base.updatedAt(), base.expiresAt(), EmailApprovalNotes.START_REOPENING, "ab".repeat(32)));
    }

    @Test
    @DisplayName("an approval the settling node did not finish is completed later: the closed row goes back to the poll")
    void unfinishedApprovalIsCompleted() {
        storeApproved(State.DONE, EmailApprovalNotes.AWAITING_START);

        assertTrue(sender.completeApprovedStart("in-1", NOW));

        assertEquals(State.RECEIVED, stored().state());
        assertEquals(EmailApprovalNotes.START_APPROVED, stored().approvalState());
    }

    @Test
    @DisplayName("an approval that lands before its row is closed is kept, and completed once the row is closed")
    void approvalBeforeTheCloseIsKept() {
        storeApproved(State.TURN_SUBMITTED, null);

        assertFalse(sender.completeApprovedStart("in-1", NOW), "still submitted: nothing to reopen yet");
        assertEquals(EmailApprovalNotes.START_REOPENING, stored().approvalState(), "the approval is not lost");

        ledger.transition("in-1", State.TURN_SUBMITTED, State.DONE, null, null, EmailApprovalNotes.AWAITING_START, false, NOW);
        assertTrue(sender.completeApprovedStart("in-1", NOW));
        assertEquals(State.RECEIVED, stored().state());
    }

    @Test
    @DisplayName("an approval already handed back is only recorded, not reopened again")
    void reopenedRowIsNotReopenedAgain() {
        storeApproved(State.RECEIVED, EmailApprovalNotes.START_APPROVED);

        assertTrue(sender.completeApprovedStart("in-1", NOW));

        assertEquals(State.RECEIVED, stored().state());
        assertEquals(EmailApprovalNotes.START_APPROVED, stored().approvalState());
    }

    @Test
    @DisplayName("settled once: a second settle of the same hold (observer and sweep) changes nothing")
    void settledOnce() throws Exception {
        storeInbound(EmailApprovalNotes.AWAITING_START);
        conversation(ConversationState.READY, decidedStep("Hello.", HitlVerdict.APPROVED));
        LedgerEntry held = stored();
        var snapshot = conversations.readConversation(CONVERSATION, true, false, List.of());

        assertEquals(EmailApprovalNotes.START_APPROVED, sender.settleHeldStart(held, snapshot, null, NOW).outcome());
        assertNull(sender.settleHeldStart(held, snapshot, null, NOW).outcome(), "the approval state is no longer AWAITING_START");
    }

    /**
     * The approved start turn paused again on a tool call, which the approver
     * rejected: the step's hitlDecision now reads REJECTED, and so does the resume
     * event. The mail itself was approved and must run.
     */
    @Test
    @DisplayName("a tool call rejected inside the approved start is not a rejection of the held mail")
    void laterToolRejectionIsNotAMailRejection() throws Exception {
        storeInbound(EmailApprovalNotes.AWAITING_START);
        ConversationOutput step = decidedStep("Hello. I could not do that step.", HitlVerdict.REJECTED);
        step.put(EmailApprovalGate.REJECTED_OUTPUT_KEY, EmailApprovalGate.APPROVED_OUTPUT_VALUE);
        conversation(ConversationState.READY, step);

        var outcome = sender.settleHeldStart(stored(), conversations.readConversation(CONVERSATION, true, false, List.of()),
                HitlVerdict.REJECTED, NOW);

        assertEquals(EmailApprovalNotes.START_APPROVED, outcome.outcome());
        assertEquals(State.RECEIVED, stored().state(), "the mail goes back to the poll and runs");
        assertTrue(transport.recipients.isEmpty(), "no 'a reviewer declined' notice");
    }

    @Test
    @DisplayName("still paused: nothing changes")
    void stillPausedUnchanged() throws Exception {
        storeInbound(EmailApprovalNotes.AWAITING_START);
        conversation(ConversationState.AWAITING_HUMAN, output("", mail()));

        assertNull(sender.settleHeldStart(stored(), conversations.readConversation(CONVERSATION, true, false, List.of()), null, NOW).outcome());
        assertEquals(EmailApprovalNotes.AWAITING_START, stored().approvalState());
    }

    @Test
    @DisplayName("approved, but CONVERSATION_START ended in ERROR: start_failed, and the sender is told")
    void approvedButFailed() throws Exception {
        storeInbound(EmailApprovalNotes.AWAITING_START);
        conversation(ConversationState.ERROR, decidedStep("", HitlVerdict.APPROVED));

        var outcome = sender.settleHeldStart(stored(), conversations.readConversation(CONVERSATION, true, false, List.of()), null, NOW);

        assertEquals(EmailApprovalNotes.START_FAILED, outcome.outcome());
        assertEquals(State.DONE, stored().state());
        assertEquals(EmailApprovalNotes.START_FAILED, stored().lastError());
        assertTrue(outcome.reply().isPresent(), "the sender, who got the pause notice, hears it failed");
    }

    @Test
    @DisplayName("no verdict (the pause was cancelled): start_cancelled")
    void cancelled() throws Exception {
        storeInbound(EmailApprovalNotes.AWAITING_START);
        conversation(ConversationState.ENDED, output("", mail()));

        var outcome = sender.settleHeldStart(stored(), conversations.readConversation(CONVERSATION, true, false, List.of()), null, NOW);

        assertEquals(EmailApprovalNotes.START_CANCELLED, outcome.outcome());
        assertEquals(EmailApprovalNotes.START_CANCELLED, stored().lastError());
        assertEquals(State.DONE, stored().state());
    }

    @Test
    @DisplayName("approved, then the start's own tool approval was cancelled: start_cancelled, the mail is not reopened")
    void approvedThenCancelledStartIsTerminal() throws Exception {
        storeInbound(EmailApprovalNotes.AWAITING_START);
        conversation(ConversationState.EXECUTION_INTERRUPTED, decidedStep("", HitlVerdict.APPROVED));

        var outcome = sender.settleHeldStart(stored(), conversations.readConversation(CONVERSATION, true, false, List.of()), null, NOW);

        assertEquals(EmailApprovalNotes.START_CANCELLED, outcome.outcome());
        assertEquals(State.DONE, stored().state());
        assertEquals(EmailApprovalNotes.START_CANCELLED, stored().lastError());
    }

    @Test
    @DisplayName("rejected and its conversation ended: rejected, read from the step before the state")
    void rejectedEnded() throws Exception {
        storeInbound(EmailApprovalNotes.AWAITING_START);
        ConversationOutput step = rejectedStep("No.");
        step.put("hitlDecision", HitlVerdict.REJECTED.name());
        conversation(ConversationState.ENDED, step);

        var outcome = sender.settleHeldStart(stored(), conversations.readConversation(CONVERSATION, true, false, List.of()), null, NOW);

        assertEquals(EmailApprovalNotes.REJECTED, outcome.outcome());
        assertTrue(outcome.reply().isPresent());
    }

    @Test
    @DisplayName("the conversation is gone: conversation_gone, nothing sent")
    void gone() {
        storeInbound(EmailApprovalNotes.AWAITING_START);

        assertTrue(sender.settleHeldStartGone(stored(), NOW));
        assertEquals(EmailApprovalNotes.CONVERSATION_GONE, stored().approvalState());
        assertEquals(State.DONE, stored().state());
        assertFalse(sender.settleHeldStartGone(stored(), NOW), "once");
        assertTrue(transport.recipients.isEmpty());
    }

    @Test
    @DisplayName("a rejected held mail is answered with rejectedReply and its row noted rejected")
    void rejectedSendsRejectedReply() throws Exception {
        storeInbound(EmailApprovalNotes.AWAITING_START);
        conversation(ConversationState.READY, rejectedStep("We cannot do that by mail."));

        assertTrue(sender.onResumeCompleted(CONVERSATION, HitlVerdict.REJECTED, NOW).isPresent());

        String text = new MimeMessage(Session.getInstance(new Properties()), new ByteArrayInputStream(transport.messages.get(0))).getContent()
                .toString();
        assertTrue(text.contains("We cannot do that by mail."), text);
        assertFalse(text.contains("declined"), "not the generic rejection text");
        assertEquals(State.DONE, stored().state());
        assertEquals(EmailApprovalNotes.REJECTED, stored().lastError());
    }

    @Test
    @DisplayName("a rejection without rejectedReply sends nothing")
    void rejectedWithoutReplySendsNothing() throws Exception {
        storeInbound("awaiting_human");
        conversation(ConversationState.READY, rejectedStep(null));

        assertTrue(sender.onResumeCompleted(CONVERSATION, HitlVerdict.REJECTED, NOW).isEmpty());
        assertTrue(transport.recipients.isEmpty());
        assertEquals(EmailApprovalNotes.REJECTED, stored().lastError());
    }

    @Test
    @DisplayName("an approved paused turn becomes an answered contact")
    void approvedPauseClearsAwaitingNote() throws Exception {
        storeInbound("awaiting_human");
        conversation(ConversationState.READY, output("Refund issued.", mail()));

        assertTrue(sender.onResumeCompleted(CONVERSATION, HitlVerdict.APPROVED, NOW).isPresent());
        assertNull(stored().lastError());
    }

    @Test
    @DisplayName("an approved resume also clears the sweeper's recovered pause note")
    void approvedPauseClearsRecoveredAwaitingNote() throws Exception {
        storeInbound("recovered:awaiting_human");
        conversation(ConversationState.READY, output("Refund issued.", mail()));

        assertTrue(sender.onResumeCompleted(CONVERSATION, HitlVerdict.APPROVED, NOW).isPresent());
        assertNull(stored().lastError());
    }

    @Test
    @DisplayName("an approved resume that ends without agent text stays an unanswered contact")
    void neutralNoticeKeepsAwaitingNote() throws Exception {
        storeInbound("awaiting_human");
        conversation(ConversationState.READY, output("", mail()));

        assertTrue(sender.onResumeCompleted(CONVERSATION, HitlVerdict.APPROVED, NOW).isPresent());
        assertEquals("awaiting_human", stored().lastError());
    }

    @Test
    @DisplayName("the rejection marker is read from the mail's own step")
    void rejectedBeforeRunReadsMailStep() {
        assertTrue(EmailReplySender.rejectedBeforeRun(List.of(rejectedStep("x")), MESSAGE_ID));
        assertFalse(EmailReplySender.rejectedBeforeRun(List.of(output("x", mail())), MESSAGE_ID));
        assertFalse(EmailReplySender.rejectedBeforeRun(List.of(rejectedStep("x")), "<other@x>"));
    }
}
