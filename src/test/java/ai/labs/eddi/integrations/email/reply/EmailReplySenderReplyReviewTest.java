/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.reply;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.configs.channels.model.EmailControl;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.mail.MailSendException;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.EmailReplyReview;
import ai.labs.eddi.integrations.email.EmailApprovalNotes;
import ai.labs.eddi.integrations.email.EmailIntegrationDirectory;
import ai.labs.eddi.integrations.email.EmailIntegrationDirectory.EmailIntegration;
import ai.labs.eddi.integrations.email.EmailOwnerNotifier;
import ai.labs.eddi.integrations.email.EmailUserIdentity;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Direction;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Kind;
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
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;

import static ai.labs.eddi.integrations.email.reply.EmailReplyTestSupport.CONVERSATION;
import static ai.labs.eddi.integrations.email.reply.EmailReplyTestSupport.INTEGRATION;
import static ai.labs.eddi.integrations.email.reply.EmailReplyTestSupport.NOW;
import static ai.labs.eddi.integrations.email.reply.EmailReplyTestSupport.SENDER;
import static ai.labs.eddi.integrations.email.reply.EmailReplyTestSupport.conversationConfig;
import static ai.labs.eddi.integrations.email.reply.EmailReplyTestSupport.mail;
import static ai.labs.eddi.integrations.email.reply.EmailReplyTestSupport.output;
import static ai.labs.eddi.integrations.email.reply.EmailReplyTestSupport.snapshot;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

/**
 * The reply side of reply review (email plan v3 §8.2): a reviewed turn's reply
 * goes only after an approval — the approver's text when they edited it, on
 * every attempt — never while it waits, after a rejection or an expiry; and no
 * notice of a reviewed turn carries what the agent wrote.
 */
class EmailReplySenderReplyReviewTest {

    InMemoryEmailMessageLedger ledger;
    IConversationService conversations;
    EmailReplySenderTest.RecordingTransport transport;
    EmailReplySender sender;
    InMemoryEmailSuppressionStore suppressions;
    EmailIntegrationDirectory directory;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        ledger = new InMemoryEmailMessageLedger();
        directory = mock(EmailIntegrationDirectory.class);
        var configuration = new ChannelIntegrationConfiguration();
        configuration.setName("Orders");
        configuration.setChannelType("email");
        configuration.setPlatformConfig(new HashMap<>(conversationConfig(Map.of())));
        when(directory.find(INTEGRATION))
                .thenReturn(
                        Optional.of(new EmailIntegration(INTEGRATION, configuration, EmailChannelSettings.from(configuration.getPlatformConfig()))));
        conversations = mock(IConversationService.class);
        transport = new EmailReplySenderTest.RecordingTransport();
        suppressions = new InMemoryEmailSuppressionStore();
        sender = new EmailReplySender(ledger, suppressions, directory, conversations, transport,
                new EmailReplyComposer(new TemplatingEngine(Engine.builder().addDefaults().strictRendering(false).build())),
                mock(EmailOwnerNotifier.class), mock(Instance.class), mock(GdprPseudonymizer.class), new SimpleMeterRegistry(), Runnable::run,
                Duration.ofDays(30), 3, Duration.ofMinutes(1));
        LedgerEntry base = EmailReplyTestSupport.inbound(State.DONE);
        ledger.put(new LedgerEntry(base.id(), base.integrationId(), base.kind(), base.direction(), base.messageId(), base.conversationId(),
                base.sourceRef(), base.idempotencyKey(), base.recipient(), base.state(), base.attempts(), null, null, null, "awaiting_human",
                base.createdAt(), base.updatedAt(), base.expiresAt(), null, (String) null));
    }

    private static final String DRAFT = "Your refund is on its way.";

    /** The mail's step of a turn armed for reply review, in the given state. */
    @SuppressWarnings("unchecked")
    private static ConversationOutput reviewed(String decision, String editedText) {
        ConversationOutput step = output(DRAFT, mail());
        ((Map<String, Object>) step.get("context")).put(EmailReplyReview.CONTEXT_KEY, Map.of("mode", "always"));
        if (decision != null) {
            step.put(EmailReplyReview.OUTPUT_KEY, decision);
        }
        if (editedText != null) {
            step.put(EmailReplyReview.TEXT_OUTPUT_KEY, editedText);
        } else if (EmailReplyReview.APPROVED.equals(decision)) {
            // What Conversation#decideReplyReview records for an approval as drafted.
            step.put(EmailReplyReview.TEXT_OUTPUT_KEY, DRAFT);
        }
        return step;
    }

    private void conversation(ConversationState state, ConversationOutput... outputs) throws Exception {
        when(conversations.readConversation(CONVERSATION, true, false, List.of()))
                .thenReturn(snapshot(state, EmailUserIdentity.perSender(INTEGRATION, SENDER), outputs));
        ConversationMemorySnapshot stored = new ConversationMemorySnapshot();
        stored.setHitlPausedAt(Instant.ofEpochMilli(1_762_077_600_000L));
        stored.setHitlPauseReason("The reply waits for review.");
        when(conversations.getConversationMemorySnapshot(CONVERSATION)).thenReturn(stored);
    }

    private String sentText(int index) throws Exception {
        return new MimeMessage(Session.getInstance(new Properties()), new ByteArrayInputStream(transport.messages.get(index))).getContent()
                .toString();
    }

    private LedgerEntry inbound() {
        return ledger.findById("in-1").orElseThrow();
    }

    @Test
    @DisplayName("an approved review sends the turn's reply once, as the mail's REPLY")
    void approvedSendsReply() throws Exception {
        conversation(ConversationState.READY, reviewed(EmailReplyReview.APPROVED, null));

        Optional<LedgerEntry> row = sender.onResumeCompleted(CONVERSATION, HitlVerdict.APPROVED, NOW);

        assertTrue(row.isPresent());
        assertTrue(row.get().sourceRef().contains("|reply|"), "a REPLY keyed by the step: " + row.get().sourceRef());
        assertTrue(sentText(0).contains(DRAFT));
        assertNull(inbound().lastError(), "an answered contact");
        assertTrue(sender.onResumeCompleted(CONVERSATION, HitlVerdict.APPROVED, NOW).isEmpty(), "once");
        assertTrue(sender.onTurnCompleted(INTEGRATION, settings(), inbound(), CONVERSATION,
                conversations.readConversation(CONVERSATION, true, false, List.of()), NOW).isEmpty(), "the turn callback adds no second mail");
        assertEquals(1, transport.messages.size());
    }

    @Test
    @DisplayName("an edited review sends the approver's text, not the draft")
    void editedSendsApproversText() throws Exception {
        conversation(ConversationState.READY, reviewed(EmailReplyReview.EDITED, "Your refund of 20 EUR left today."));

        assertTrue(sender.onResumeCompleted(CONVERSATION, HitlVerdict.APPROVED, NOW).isPresent());

        String text = sentText(0);
        assertTrue(text.contains("Your refund of 20 EUR left today."), text);
        assertFalse(text.contains(DRAFT), text);
    }

    @Test
    @DisplayName("a retry of an edited reply re-reads the approver's text")
    void retryReadsEditedText() throws Exception {
        conversation(ConversationState.READY, reviewed(EmailReplyReview.EDITED, "Edited text."));
        transport.failures.add(new MailSendException(MailSendException.Category.CONNECT, false, "down", null));

        LedgerEntry row = sender.onResumeCompleted(CONVERSATION, HitlVerdict.APPROVED, NOW).orElseThrow();
        assertTrue(transport.messages.isEmpty(), "the first attempt failed");

        sender.sweep(NOW.plus(Duration.ofHours(2)));

        assertEquals(1, transport.messages.size());
        assertTrue(sentText(0).contains("Edited text."));
        assertEquals(State.SENT, ledger.findById(row.id()).orElseThrow().state());
    }

    @Test
    @DisplayName("a rejected or expired review sends nothing and notes the mail's row")
    void rejectedSendsNothing() throws Exception {
        conversation(ConversationState.READY, reviewed(EmailReplyReview.REJECTED, null));

        assertTrue(sender.onResumeCompleted(CONVERSATION, HitlVerdict.REJECTED, NOW).isEmpty());

        assertTrue(transport.messages.isEmpty());
        assertEquals(EmailApprovalNotes.REPLY_REJECTED, inbound().lastError());
        assertTrue(EmailApprovalNotes.NOT_A_CONTACT.contains(inbound().lastError()), "no answer reached the sender");
        assertTrue(ledger.countByConversationSince(CONVERSATION, Kind.REPLY, NOW.minus(Duration.ofDays(1))) == 0);
    }

    @Test
    @DisplayName("a rejection that beats the turn's completion callback is not settled, so it can still be noted")
    void rejectionBeforeTheRowClosesStaysRecoverable() throws Exception {
        LedgerEntry base = inbound();
        ledger.put(new LedgerEntry(base.id(), base.integrationId(), base.kind(), base.direction(), base.messageId(), base.conversationId(),
                base.sourceRef(), base.idempotencyKey(), base.recipient(), State.TURN_SUBMITTED, base.attempts(), null, null, null, null,
                base.createdAt(), base.updatedAt(), base.expiresAt(), EmailApprovalNotes.AWAITING_REVIEW, (String) null));
        conversation(ConversationState.READY, reviewed(EmailReplyReview.REJECTED, null));

        sender.onResumeCompleted(CONVERSATION, HitlVerdict.REJECTED, NOW);

        assertEquals(EmailApprovalNotes.AWAITING_REVIEW, inbound().approvalState(), "still due for the sweep");
        assertTrue(transport.messages.isEmpty());
    }

    @Test
    @DisplayName("a continuation is read only from the mail's own step when it is the last output, never from a later mail's step")
    void continuationIsBoundToTheMailsStep() {
        var mailA = output("A continues.", mail());
        var mailB = output("B's unapproved draft.", mail());

        assertEquals("A continues.", EmailReplySender.continuationOf(settings(), inbound(), List.of(mailA), 0));
        assertNull(EmailReplySender.continuationOf(settings(), inbound(), List.of(mailA, mailB), 0),
                "B's step is another pause's output: the notice stays neutral");
    }

    @Test
    @DisplayName("while the review waits nothing is sent: no reply, and no pause notice carrying the draft")
    void pendingSendsNothing() throws Exception {
        conversation(ConversationState.AWAITING_HUMAN, reviewed(EmailReplyReview.PENDING, null));

        assertTrue(sender.onPauseCommitted(CONVERSATION, "1762077600000", NOW).isEmpty());
        assertTrue(sender.ensureFor(settings(), inbound(), conversations.readConversation(CONVERSATION, true, false, List.of()), NOW) == false);
        assertTrue(sender.onResumeCompleted(CONVERSATION, HitlVerdict.APPROVED, NOW).isEmpty(),
                "an earlier pause's approval that reached the review sends nothing");
        assertTrue(transport.messages.isEmpty());
    }

    @Test
    @DisplayName("another pause of a reviewed turn (a tool call) notifies the sender without any agent text")
    void otherPauseNoticeCarriesNoAgentText() throws Exception {
        conversation(ConversationState.AWAITING_HUMAN, reviewed(null, null));

        assertTrue(sender.onPauseCommitted(CONVERSATION, "1762077600000", NOW).isPresent());

        String text = sentText(0);
        assertFalse(text.contains(DRAFT), text);
        assertTrue(text.contains("waiting for a person to approve"), text);
    }

    @Test
    @DisplayName("a reviewed turn that ended without its review never sends its output")
    void endedUndecidedSendsNoAgentText() throws Exception {
        conversation(ConversationState.READY, reviewed(null, null));

        assertTrue(sender.onTurnCompleted(INTEGRATION, settings(), inbound(), CONVERSATION,
                conversations.readConversation(CONVERSATION, true, false, List.of()), NOW).isEmpty());
        sender.onResumeCompleted(CONVERSATION, HitlVerdict.APPROVED, NOW);

        for (int i = 0; i < transport.messages.size(); i++) {
            assertFalse(sentText(i).contains(DRAFT), "no agent text: " + sentText(i));
        }
    }

    @Test
    @DisplayName("the neutral notice of an undecided reviewed turn stays neutral on a retry: the sweep never rebuilds it from the draft")
    void retriedNeutralNoticeStaysNeutral() throws Exception {
        // A tool pause was approved, a cancel landed during the resume: ENDED, never
        // reviewed.
        conversation(ConversationState.ENDED, reviewed(null, null));
        transport.failures.add(new MailSendException(MailSendException.Category.CONNECT, false, "down", null));

        LedgerEntry row = sender.onResumeCompleted(CONVERSATION, HitlVerdict.APPROVED, NOW).orElseThrow();
        assertTrue(transport.messages.isEmpty(), "the first attempt failed");

        sender.sweep(NOW.plus(Duration.ofHours(2)));

        assertEquals(1, transport.messages.size(), "the retry sent the notice");
        assertFalse(sentText(0).contains(DRAFT), "no agent text on the retry: " + sentText(0));
        assertEquals(State.SENT, ledger.findById(row.id()).orElseThrow().state());
    }

    @Test
    @DisplayName("a GROUP target under reply review sends no synthesis and notes the mail's row")
    void groupUnderReviewSendsNothing() throws Exception {
        var settings = reviewSettings(EmailControl.ReplyReview.ALWAYS);

        assertTrue(sender.onGroupCompleted(INTEGRATION, settings, inbound(), "group-conv-1", EmailUserIdentity.perSender(INTEGRATION, SENDER),
                mail(), "The group's answer.", NOW).isEmpty());

        assertTrue(transport.messages.isEmpty());
        assertEquals(EmailApprovalNotes.REPLY_REVIEW_UNSUPPORTED, inbound().lastError());
        assertTrue(sender.onGroupCompleted(INTEGRATION, settings(), inbound(), "group-conv-1", EmailUserIdentity.perSender(INTEGRATION, SENDER),
                mail(), "The group's answer.", NOW).isPresent(), "without a review the synthesis goes");
    }

    @Test
    @DisplayName("a reply whose turn was not armed is held when the current settings ask for a review (always, or external)")
    void unarmedReplyHeldWhenReviewNowRequired() throws Exception {
        conversation(ConversationState.READY, output(DRAFT, mail()));
        var snapshot = conversations.readConversation(CONVERSATION, true, false, List.of());

        assertTrue(sender.onTurnCompleted(INTEGRATION, currentReview(EmailControl.ReplyReview.EXTERNAL, "contoso.com"), inbound(), CONVERSATION,
                snapshot, NOW).isEmpty());
        assertTrue(transport.messages.isEmpty(), "the recipient is external now");
        var rows = ledger.findByRecipient(SENDER).stream().filter(r -> r.kind() == Kind.REPLY).toList();
        assertEquals(1, rows.size());
        assertEquals(State.SUPPRESSED, rows.get(0).state());
        assertTrue(rows.get(0).lastError().startsWith(EmailReplySender.REVIEW_REQUIRED), rows.get(0).lastError());

        String senderDomain = SENDER.substring(SENDER.indexOf('@') + 1);
        assertNull(EmailReplySender.reviewNowRequired(request(reviewSettings(EmailControl.ReplyReview.EXTERNAL, senderDomain))),
                "an internal recipient needs no review");
        assertNotNull(EmailReplySender.reviewNowRequired(request(reviewSettings(EmailControl.ReplyReview.ALWAYS))));
        assertNull(EmailReplySender.reviewNowRequired(request(settings())));
    }

    @Test
    @DisplayName("an approved review whose reply is refused does not make the sender an answered contact")
    void refusedApprovedReplyIsNoContact() throws Exception {
        conversation(ConversationState.READY, reviewed(EmailReplyReview.APPROVED, null));
        suppressions.suppress(INTEGRATION, SENDER, "bounce:5.1.1", NOW);

        assertTrue(sender.onResumeCompleted(CONVERSATION, HitlVerdict.APPROVED, NOW).isEmpty());

        assertEquals("awaiting_human", inbound().lastError(), "no reply row: still not a contact");
    }

    /** A later turn of the conversation (not a mail's) whose pause was decided. */
    private static ConversationOutput laterDecided(String verdict, String text) {
        ConversationOutput later = output(text, null);
        later.put(EmailReplySender.HITL_DECISION_OUTPUT, verdict);
        return later;
    }

    @Test
    @DisplayName("the decision of a later pause after an approved review is mailed, without agent text")
    void laterPauseAfterApprovedReviewIsMailed() throws Exception {
        conversation(ConversationState.READY, reviewed(EmailReplyReview.APPROVED, null));
        assertTrue(sender.onResumeCompleted(CONVERSATION, HitlVerdict.APPROVED, NOW).isPresent(), "the review's own reply");

        conversation(ConversationState.READY, reviewed(EmailReplyReview.APPROVED, null),
                laterDecided(HitlVerdict.APPROVED.name(), "Unreviewed later answer."));
        Optional<LedgerEntry> notice = sender.onResumeCompleted(CONVERSATION, HitlVerdict.APPROVED, NOW);

        assertTrue(notice.isPresent(), "the later pause's decision is mailed");
        assertTrue(notice.get().sourceRef().contains("|resume|"), notice.get().sourceRef());
        assertEquals(2, transport.messages.size());
        String text = sentText(1);
        assertTrue(text.contains("A reviewer approved the pending step."), text);
        assertFalse(text.contains("Unreviewed later answer."), "no unreviewed agent text: " + text);
        assertFalse(text.contains(DRAFT), text);
    }

    @Test
    @DisplayName("a later pause's notice is mailed even when the same call recovers the earlier approved reply")
    void laterNoticeSentWhileRecoveringEarlierReply() throws Exception {
        conversation(ConversationState.READY, reviewed(EmailReplyReview.APPROVED, null),
                laterDecided(HitlVerdict.APPROVED.name(), "Unreviewed later answer."));

        Optional<LedgerEntry> notice = sender.onResumeCompleted(CONVERSATION, HitlVerdict.APPROVED, "pause-1", NOW);

        assertTrue(notice.isPresent());
        assertTrue(notice.get().sourceRef().contains("|resume|"), notice.get().sourceRef());
        assertEquals(2, transport.messages.size(), "the recovered reply and the later notice");
    }

    @Test
    @DisplayName("two independent later pauses decided alike are two notices; one decision delivered twice is one")
    void laterPausesDecidedAlikeAreTwoNotices() throws Exception {
        conversation(ConversationState.READY, reviewed(EmailReplyReview.APPROVED, null));
        assertTrue(sender.onResumeCompleted(CONVERSATION, HitlVerdict.APPROVED, "pause-0", NOW).isPresent(), "the review's own reply");
        conversation(ConversationState.READY, reviewed(EmailReplyReview.APPROVED, null),
                laterDecided(HitlVerdict.APPROVED.name(), "Unreviewed later answer."));

        assertTrue(sender.onResumeCompleted(CONVERSATION, HitlVerdict.APPROVED, "pause-1", NOW).isPresent(), "the first later pause");
        assertTrue(sender.onResumeCompleted(CONVERSATION, HitlVerdict.APPROVED, "pause-2", NOW).isPresent(),
                "the second later pause reads alike but is its own decision");
        assertTrue(sender.onResumeCompleted(CONVERSATION, HitlVerdict.APPROVED, "pause-2", NOW).isEmpty(),
                "a second delivery of the same decision is no new notice");

        assertEquals(3, transport.messages.size());
    }

    @Test
    @DisplayName("the decision of a later pause after a rejected review is mailed, and the mail stays rejected")
    void laterPauseAfterRejectedReviewIsMailed() throws Exception {
        conversation(ConversationState.READY, reviewed(EmailReplyReview.REJECTED, null),
                laterDecided(HitlVerdict.REJECTED.name(), "Unreviewed later answer."));

        Optional<LedgerEntry> notice = sender.onResumeCompleted(CONVERSATION, HitlVerdict.REJECTED, NOW);

        assertTrue(notice.isPresent(), "the later pause's decision is mailed");
        String text = sentText(0);
        assertTrue(text.contains("A reviewer declined the pending step"), text);
        assertFalse(text.contains(DRAFT), text);
        assertEquals(EmailApprovalNotes.REPLY_REJECTED, inbound().lastError());
    }

    @Test
    @DisplayName("a later pause's notice does not make a reviewed mail, whose reply never went, an answered contact")
    void laterNoticeIsNoContact() throws Exception {
        // The approved reply was throttled: its row exists, SUPPRESSED; the mail is no
        // contact. A later pause is approved after the budget recovered.
        LedgerEntry base = inbound();
        ledger.put(new LedgerEntry("reply-throttled", INTEGRATION, Kind.REPLY, Direction.OUT, "<r@contoso.com>",
                CONVERSATION, EmailReplySender.sourceRef(base.id(), EmailReplySender.ReplyKind.REPLY, "0"),
                EmailReplySender.idempotencyKey(CONVERSATION, base.id(), EmailReplySender.ReplyKind.REPLY, "0"), SENDER, State.SUPPRESSED, 0, null,
                null, null, "THREAD_BUDGET", NOW, NOW, NOW.plus(Duration.ofDays(30))));
        conversation(ConversationState.READY, reviewed(EmailReplyReview.APPROVED, null),
                laterDecided(HitlVerdict.APPROVED.name(), "Unreviewed later answer."));

        assertTrue(sender.onResumeCompleted(CONVERSATION, HitlVerdict.APPROVED, NOW).isPresent(), "the later decision is mailed");

        assertEquals("awaiting_human", inbound().lastError(), "a notice is no answer to the reviewed mail");
    }

    @Test
    @DisplayName("an unarmed turn's pause and resume notices carry no agent text when the current settings ask for a review")
    void unarmedNoticesCarryNoAgentTextWhenReviewNowRequired() throws Exception {
        var configuration = new ChannelIntegrationConfiguration();
        configuration.setChannelType("email");
        configuration.setPlatformConfig(new HashMap<>(conversationConfig(Map.of())));
        when(directory.find(INTEGRATION)).thenReturn(Optional.of(new EmailIntegration(INTEGRATION, configuration,
                reviewSettings(EmailControl.ReplyReview.ALWAYS))));

        conversation(ConversationState.AWAITING_HUMAN, output(DRAFT, mail()));
        assertTrue(sender.onPauseCommitted(CONVERSATION, "1762077600000", NOW).isPresent());
        conversation(ConversationState.READY, output(DRAFT, mail()));
        assertTrue(sender.onResumeCompleted(CONVERSATION, HitlVerdict.APPROVED, NOW).isPresent());

        assertEquals(2, transport.messages.size());
        for (int i = 0; i < 2; i++) {
            assertFalse(sentText(i).contains(DRAFT), "no unreviewed agent text: " + sentText(i));
        }
        assertTrue(EmailReplySender.mayCarryAgentText(settings(), inbound(), output(DRAFT, mail())), "without a review it does");
    }

    /**
     * The approval gate held a new conversation before CONVERSATION_START. The
     * approved start turn wrote some text and paused on a tool call. The start step
     * carries the held mail but is never armed for reply review, and under
     * firstContact the current settings do not ask for a review by themselves:
     * whether the mail is a first contact is decided when its own turn runs. The
     * notices used to mail the start turn's text unreviewed.
     */
    @Test
    @DisplayName("under firstContact, the pause and resume notices of a held conversation start carry no agent text")
    void heldStartNoticesCarryNoAgentTextUnderFirstContact() throws Exception {
        var configuration = new ChannelIntegrationConfiguration();
        configuration.setChannelType("email");
        configuration.setPlatformConfig(new HashMap<>(conversationConfig(Map.of())));
        EmailChannelSettings firstContact = reviewSettings(EmailControl.ReplyReview.FIRST_CONTACT);
        when(directory.find(INTEGRATION)).thenReturn(Optional.of(new EmailIntegration(INTEGRATION, configuration, firstContact)));
        String startText = "Hello, I am checking your refund.";

        // The start step: no input, and the held mail in its context.
        conversation(ConversationState.AWAITING_HUMAN, output(startText, mail()));
        assertTrue(sender.onPauseCommitted(CONVERSATION, "1762077600000", NOW).isPresent());
        conversation(ConversationState.READY, output(startText, mail()));
        assertTrue(sender.onResumeCompleted(CONVERSATION, HitlVerdict.APPROVED, NOW).isPresent());

        assertEquals(2, transport.messages.size());
        assertTrue(sentText(0).contains("waiting for a person to approve"), sentText(0));
        for (int i = 0; i < 2; i++) {
            assertFalse(sentText(i).contains(startText), "no unreviewed agent text: " + sentText(i));
        }
        // The mail's own turn is not a start step: under firstContact it is armed when
        // it is a first contact, and carries its text when it is not.
        ConversationOutput ownTurn = output(DRAFT, mail());
        ownTurn.put("input", "Where is my refund?");
        assertTrue(EmailReplySender.mayCarryAgentText(firstContact, inbound(), List.of(output("Hello.", null), ownTurn), 1));
        // Without a reply review the notice of a held start carries the output so far.
        assertTrue(EmailReplySender.mayCarryAgentText(settings(), inbound(), List.of(output(startText, mail())), 0));
    }

    @Test
    @DisplayName("an approved reply whose resume event was missed is recovered from the conversation, once")
    void approvedReplyRecovered() throws Exception {
        conversation(ConversationState.AWAITING_HUMAN, reviewed(EmailReplyReview.PENDING, null));
        assertTrue(sender.onTurnCompleted(INTEGRATION, settings(), inbound(), CONVERSATION,
                conversations.readConversation(CONVERSATION, true, false, List.of()), NOW).isEmpty());
        assertEquals(EmailApprovalNotes.AWAITING_REVIEW, inbound().approvalState(), "the row says its reply waits for review");
        assertFalse(sender.settleReview(inbound(), conversations.readConversation(CONVERSATION, true, false, List.of()), NOW),
                "still waiting: nothing changes");

        // Approved; the resume observer never ran.
        conversation(ConversationState.READY, reviewed(EmailReplyReview.APPROVED, null));
        assertTrue(sender.settleReview(inbound(), conversations.readConversation(CONVERSATION, true, false, List.of()), NOW));

        assertEquals(1, transport.messages.size());
        assertTrue(sentText(0).contains(DRAFT));
        assertEquals(EmailApprovalNotes.REVIEW_SETTLED, inbound().approvalState());
        assertNull(inbound().lastError(), "an answered contact");
        assertTrue(sender.onResumeCompleted(CONVERSATION, HitlVerdict.APPROVED, NOW).isEmpty(), "a late observer sends nothing more");
        assertEquals(1, transport.messages.size());
    }

    @Test
    @DisplayName("a missed rejection is settled as rejected: nothing sent, no contact")
    void rejectedReviewRecovered() throws Exception {
        conversation(ConversationState.AWAITING_HUMAN, reviewed(EmailReplyReview.PENDING, null));
        sender.ensureFor(settings(), inbound(), conversations.readConversation(CONVERSATION, true, false, List.of()), NOW);
        assertEquals(EmailApprovalNotes.AWAITING_REVIEW, inbound().approvalState(), "the stranded sweep's rebuild records it too");

        conversation(ConversationState.READY, reviewed(EmailReplyReview.REJECTED, null));
        assertTrue(sender.settleReview(inbound(), conversations.readConversation(CONVERSATION, true, false, List.of()), NOW));

        assertTrue(transport.messages.isEmpty());
        assertEquals(EmailApprovalNotes.REPLY_REJECTED, inbound().lastError());
    }

    @Test
    @DisplayName("a turn with nothing to send, or a held reply, is not answered; a queued reply is")
    void answeredOnlyWithReplyRow() throws Exception {
        conversation(ConversationState.READY, output("", mail()));
        var silent = conversations.readConversation(CONVERSATION, true, false, List.of());
        sender.onTurnCompleted(INTEGRATION, settings(), inbound(), CONVERSATION, silent, NOW);
        assertFalse(sender.answered(inbound(), CONVERSATION, silent));

        conversation(ConversationState.READY, output(DRAFT, mail()));
        var held = conversations.readConversation(CONVERSATION, true, false, List.of());
        sender.onTurnCompleted(INTEGRATION, currentReview(EmailControl.ReplyReview.ALWAYS), inbound(), CONVERSATION, held, NOW);
        assertFalse(sender.answered(inbound(), CONVERSATION, held), "a reply held for review answered nothing");
    }

    @Test
    @DisplayName("a queued reply answers the mail")
    void answeredWithQueuedReply() throws Exception {
        conversation(ConversationState.READY, output(DRAFT, mail()));
        var snapshot = conversations.readConversation(CONVERSATION, true, false, List.of());
        assertTrue(sender.onTurnCompleted(INTEGRATION, settings(), inbound(), CONVERSATION, snapshot, NOW).isPresent());
        assertTrue(sender.answered(inbound(), CONVERSATION, snapshot));
    }

    /** The integration's current settings, as the directory reads them now. */
    private EmailChannelSettings currentReview(EmailControl.ReplyReview mode, String... internalDomains) {
        var configuration = new ChannelIntegrationConfiguration();
        configuration.setName("Orders");
        configuration.setChannelType("email");
        configuration.setPlatformConfig(new HashMap<>(conversationConfig(Map.of())));
        configuration.setEmailControl(new EmailControl(null, mode, internalDomains.length == 0 ? null : List.of(internalDomains)));
        var current = EmailChannelSettings.from(configuration);
        when(directory.find(INTEGRATION)).thenReturn(Optional.of(new EmailIntegration(INTEGRATION, configuration, current)));
        return current;
    }

    private EmailChannelSettings reviewSettings(EmailControl.ReplyReview mode, String... internalDomains) {
        var configuration = new ChannelIntegrationConfiguration();
        configuration.setChannelType("email");
        configuration.setPlatformConfig(new HashMap<>(conversationConfig(Map.of())));
        configuration.setEmailControl(new EmailControl(null, mode, internalDomains.length == 0 ? null : List.of(internalDomains)));
        return EmailChannelSettings.from(configuration);
    }

    private EmailReplySender.Request request(EmailChannelSettings settings) {
        return new EmailReplySender.Request(INTEGRATION, settings, inbound(), CONVERSATION, EmailUserIdentity.perSender(INTEGRATION, SENDER),
                mail(), EmailReplySender.ReplyKind.REPLY, "0", DRAFT);
    }

    @Test
    @DisplayName("an armed mail the email gate rejected before the agent ran still gets the target's rejectedReply")
    void preRunRejectionKeepsRejectedReply() throws Exception {
        ConversationOutput step = reviewed(null, null);
        step.put("output", List.of("We cannot do that by mail."));
        step.put(EmailApprovalGate.REJECTED_OUTPUT_KEY,
                EmailApprovalGate.REJECTED_OUTPUT_VALUE);
        conversation(ConversationState.READY, step);

        assertTrue(sender.onResumeCompleted(CONVERSATION, HitlVerdict.REJECTED, NOW).isPresent());

        assertTrue(sentText(0).contains("We cannot do that by mail."), sentText(0));
    }

    @Test
    @DisplayName("an unknown review value is a rejection, never a send")
    void unknownValueIsRejection() {
        assertEquals(EmailReplyReview.State.REJECTED, EmailReplyReview.stateOf(reviewed("maybe", null)));
        assertNull(EmailReplySender.reviewedReplyText(List.of(reviewed("maybe", "x")), 0));
        assertEquals(DRAFT, EmailReplySender.reviewedReplyText(List.of(output(DRAFT, mail())), 0), "an unarmed turn sends what it wrote");
    }

    private static EmailChannelSettings settings() {
        return EmailChannelSettings.from(new HashMap<>(conversationConfig(Map.of())));
    }

    @Test
    @DisplayName("the review policy is read again when the reply is queued: a mail polled under 'never' is held once 'always' was saved")
    void currentPolicyDecidesUnarmedReply() throws Exception {
        conversation(ConversationState.READY, output(DRAFT, mail()));
        var snapshot = conversations.readConversation(CONVERSATION, true, false, List.of());
        currentReview(EmailControl.ReplyReview.ALWAYS);

        assertTrue(sender.onTurnCompleted(INTEGRATION, settings(), inbound(), CONVERSATION, snapshot, NOW).isEmpty(),
                "the settings the mail was polled under said never");

        assertTrue(transport.messages.isEmpty());
        var rows = ledger.findByRecipient(SENDER).stream().filter(r -> r.kind() == Kind.REPLY).toList();
        assertEquals(1, rows.size());
        assertEquals(State.SUPPRESSED, rows.get(0).state());
        assertTrue(rows.get(0).lastError().startsWith(EmailReplySender.REVIEW_REQUIRED), rows.get(0).lastError());
    }

    @Test
    @DisplayName("settings that cannot be read leave the reply to the stranded sweep; an integration that no longer replies sends none")
    void unreadableOrGoneSettingsSendNothing() throws Exception {
        conversation(ConversationState.READY, output(DRAFT, mail()));
        var snapshot = conversations.readConversation(CONVERSATION, true, false, List.of());

        when(directory.find(INTEGRATION)).thenThrow(new EmailIntegrationDirectory.StoreUnavailableException("db down", null));
        assertThrows(IllegalStateException.class, () -> sender.onTurnCompleted(INTEGRATION, settings(), inbound(), CONVERSATION, snapshot, NOW),
                "the callback leaves the row TURN_SUBMITTED");
        reset(directory);
        when(directory.find(INTEGRATION)).thenReturn(Optional.empty());
        assertTrue(sender.onTurnCompleted(INTEGRATION, settings(), inbound(), CONVERSATION, snapshot, NOW).isEmpty());

        assertTrue(transport.messages.isEmpty());
        assertTrue(ledger.findByRecipient(SENDER).stream().noneMatch(r -> r.kind() == Kind.REPLY), "no row either");
    }

    @Test
    @DisplayName("an approval is bound to the text approved: a rerun's new output is never sent, and an approval without its text sends nothing")
    void approvalBoundToApprovedText() throws Exception {
        ConversationOutput rerun = reviewed(EmailReplyReview.APPROVED, null);
        rerun.put("output", List.of("A rerun's answer nobody approved."));
        conversation(ConversationState.READY, rerun);

        assertTrue(sender.onResumeCompleted(CONVERSATION, HitlVerdict.APPROVED, NOW).isPresent());

        String text = sentText(0);
        assertTrue(text.contains(DRAFT), text);
        assertFalse(text.contains("nobody approved"), text);

        ConversationOutput noText = reviewed(EmailReplyReview.APPROVED, null);
        noText.remove(EmailReplyReview.TEXT_OUTPUT_KEY);
        assertNull(EmailReplySender.reviewedReplyText(List.of(noText), 0));
    }

    @Test
    @DisplayName("a reply review reached after an earlier pause was approved is recorded on the mail's row, also after an earlier settlement")
    void laterReviewPauseIsRecorded() throws Exception {
        LedgerEntry base = inbound();
        ledger.put(new LedgerEntry(base.id(), base.integrationId(), base.kind(), base.direction(), base.messageId(), base.conversationId(),
                base.sourceRef(), base.idempotencyKey(), base.recipient(), base.state(), base.attempts(), null, null, null, base.lastError(),
                base.createdAt(), base.updatedAt(), base.expiresAt(), EmailApprovalNotes.REVIEW_SETTLED, (String) null));
        conversation(ConversationState.AWAITING_HUMAN, reviewed(EmailReplyReview.PENDING, null));

        assertTrue(sender.onPauseCommitted(CONVERSATION, "1762077600000", NOW).isEmpty(), "no notice while the review waits");

        assertEquals(EmailApprovalNotes.AWAITING_REVIEW, inbound().approvalState());
        assertTrue(ledger.findByApprovalState(EmailApprovalNotes.AWAITING_REVIEW, NOW.plusSeconds(1), 10).stream()
                .anyMatch(r -> r.id().equals(base.id())), "what the stranded sweep's settleReviews reads");
        assertTrue(transport.messages.isEmpty());
    }

    @Test
    @DisplayName("an approved reply whose row exists already still makes the mail an answered contact (a retry after a failed note update)")
    void existingApprovedReplyClearsNote() throws Exception {
        conversation(ConversationState.READY, reviewed(EmailReplyReview.APPROVED, null));
        assertTrue(sender.onResumeCompleted(CONVERSATION, HitlVerdict.APPROVED, NOW).isPresent());
        // The note update of that call was lost.
        LedgerEntry base = inbound();
        ledger.put(new LedgerEntry(base.id(), base.integrationId(), base.kind(), base.direction(), base.messageId(), base.conversationId(),
                base.sourceRef(), base.idempotencyKey(), base.recipient(), base.state(), base.attempts(), null, null, null, "awaiting_human",
                base.createdAt(), base.updatedAt(), base.expiresAt(), EmailApprovalNotes.AWAITING_REVIEW, (String) null));

        assertTrue(sender.settleReview(inbound(), conversations.readConversation(CONVERSATION, true, false, List.of()), NOW));

        assertNull(inbound().lastError(), "the existing reply row answers the mail");
        assertEquals(1, transport.messages.size(), "no second reply");
    }

    @Test
    @DisplayName("a group synthesis is decided under the current settings: review switched on since the mail arrived, or unreadable settings, send nothing")
    void groupSynthesisUsesCurrentSettings() throws Exception {
        currentReview(EmailControl.ReplyReview.ALWAYS);
        assertTrue(sender.onGroupCompleted(INTEGRATION, settings(), inbound(), "group-conv-1", EmailUserIdentity.perSender(INTEGRATION, SENDER),
                mail(), "The group's answer.", NOW).isEmpty(), "polled under never, always now");
        assertEquals(EmailApprovalNotes.REPLY_REVIEW_UNSUPPORTED, inbound().lastError());

        reset(directory);
        when(directory.find(INTEGRATION)).thenThrow(new EmailIntegrationDirectory.StoreUnavailableException("db down", null));
        assertTrue(sender.onGroupCompleted(INTEGRATION, settings(), inbound(), "group-conv-2", EmailUserIdentity.perSender(INTEGRATION, SENDER),
                mail(), "The group's answer.", NOW).isEmpty(), "unreadable settings");

        assertTrue(transport.messages.isEmpty());
        assertTrue(ledger.findByRecipient(SENDER).stream().noneMatch(r -> r.kind() == Kind.REPLY));
    }
}
