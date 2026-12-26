/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email;

import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.integrations.email.EmailIntegrationDirectory.EmailIntegration;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Direction;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Kind;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerEntry;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.State;
import ai.labs.eddi.integrations.email.ledger.InMemoryEmailMessageLedger;
import ai.labs.eddi.integrations.email.reply.EmailReplySender;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EmailInboundSweeperTest {

    InMemoryEmailMessageLedger ledger;
    IConversationService conversations;
    EmailIntegrationDirectory directory;
    EmailPollScheduler scheduler;
    EmailOwnerNotifier ownerNotifier;
    EmailInboundSweeper sweeper;
    Instant now = Instant.now();

    @BeforeEach
    void setUp() {
        ledger = new InMemoryEmailMessageLedger();
        conversations = mock(IConversationService.class);
        directory = mock(EmailIntegrationDirectory.class);
        scheduler = mock(EmailPollScheduler.class);
        ownerNotifier = mock(EmailOwnerNotifier.class);
        sweeper = new EmailInboundSweeper(ledger, conversations, directory, scheduler, ownerNotifier, new SimpleMeterRegistry(),
                Duration.ofMinutes(30));
    }

    private LedgerEntry submitted(String id, String conversationId, Instant deadline) {
        return row(id, State.TURN_SUBMITTED, conversationId, deadline);
    }

    private LedgerEntry row(String id, State state, String conversationId, Instant deadline) {
        var row = new LedgerEntry(id, "int-1", Kind.TRIGGER, Direction.IN, "<" + id + "@x.com>", conversationId, "imap:INBOX:1:1", "in:" + id,
                "a@x.com", state, 1, deadline, null, null, null, now, now, now.plus(Duration.ofDays(30)));
        ledger.put(row);
        return row;
    }

    @Test
    @DisplayName("stranded turns are resolved from the conversation; nothing is run again")
    void resolvesStranded() {
        submitted("done", "c-ready", now.minusSeconds(1));
        submitted("failed", "c-error", now.minusSeconds(1));
        submitted("paused", "c-paused", now.minusSeconds(1));
        submitted("running", "c-running", now.minusSeconds(1));
        submitted("lost", null, now.minusSeconds(1));
        submitted("gone", "c-gone", now.minusSeconds(1));
        submitted("nostate", "c-nostate", now.minusSeconds(1));
        submitted("fresh", "c-ready", now.plusSeconds(600));
        when(conversations.getConversationState("c-ready")).thenReturn(ConversationState.READY);
        when(conversations.getConversationState("c-error")).thenReturn(ConversationState.ERROR);
        when(conversations.getConversationState("c-paused")).thenReturn(ConversationState.AWAITING_HUMAN);
        when(conversations.getConversationState("c-running")).thenReturn(ConversationState.IN_PROGRESS);
        when(conversations.getConversationState("c-gone")).thenThrow(new IConversationService.ConversationNotFoundException("gone"));

        assertEquals(6, sweeper.resolveStranded(now));

        assertEquals(State.DONE, ledger.findById("done").orElseThrow().state());
        assertEquals("recovered:failed", ledger.findById("failed").orElseThrow().lastError());
        assertEquals("recovered:awaiting_human", ledger.findById("paused").orElseThrow().lastError());
        assertEquals(State.TURN_SUBMITTED, ledger.findById("running").orElseThrow().state());
        assertTrue(ledger.findById("running").orElseThrow().nextAttemptAt().isAfter(now), "the deadline moved on");
        assertEquals(State.REFUSED, ledger.findById("lost").orElseThrow().state());
        assertEquals("stranded", ledger.findById("gone").orElseThrow().lastError());
        assertEquals(State.REFUSED, ledger.findById("nostate").orElseThrow().state(), "a conversation with no state is a lost one");
        assertEquals(State.TURN_SUBMITTED, ledger.findById("fresh").orElseThrow().state(), "not past its deadline");
        verify(ownerNotifier, times(3)).notifyOnce(eq("int-1"), any(), any(), eq(EmailOwnerNotifier.Reason.LOST), any());
    }

    private void sendOut(String id, State state, Instant nextAttempt) {
        ledger.put(new LedgerEntry(id, "int-1", Kind.SENDOUT, Direction.OUT, "<" + id + "@x.com>", null, "sendout:agent", "sendout:" + id + ":m",
                "jane@customer.com", state, 1, nextAttempt, "claim-" + id, null, null, now, now, now.plus(Duration.ofDays(30)), "sendout"));
    }

    @Test
    @DisplayName("a send-out PENDING past its lease is reported to the owners once, never marked SENT; a slow worker can still record it")
    void surfacesUnconfirmedSendOuts() {
        sendOut("lost", State.PENDING, now.minusSeconds(1));
        sendOut("running", State.PENDING, now.plusSeconds(60));
        sendOut("sent", State.SENT, null);

        assertEquals(1, sweeper.surfaceUnconfirmedSendOuts(now));
        assertEquals(0, sweeper.surfaceUnconfirmedSendOuts(now.plusSeconds(30)), "once per row");

        var row = ledger.findById("lost").orElseThrow();
        assertEquals(State.PENDING, row.state());
        assertEquals(EmailInboundSweeper.OUTCOME_UNKNOWN, row.lastError());
        verify(ownerNotifier, times(1)).notifyOnce(eq("int-1"), any(), any(), eq(EmailOwnerNotifier.Reason.SENDOUT_UNCONFIRMED), any());
        assertTrue(ledger.complete("lost", "claim-lost", State.SENT, "250 OK", null, now));
        assertEquals(null, ledger.findById("lost").orElseThrow().lastError());
    }

    @Test
    @DisplayName("an unconfirmed send-out whose integration cannot be read stays due and is reported by a later sweep")
    void unconfirmedSendOutWaitsForTheSettings() {
        sendOut("lost", State.PENDING, now.minusSeconds(1));
        var readable = directory.find("int-1");
        doThrow(new IllegalStateException("the store is down")).when(directory).find("int-1");

        assertEquals(0, sweeper.surfaceUnconfirmedSendOuts(now));
        assertNull(ledger.findById("lost").orElseThrow().lastError());
        verify(ownerNotifier, never()).notifyOnce(any(), any(), any(), any(), any());

        doReturn(readable).when(directory).find("int-1");
        assertEquals(1, sweeper.surfaceUnconfirmedSendOuts(now.plusSeconds(60)));
        verify(ownerNotifier, times(1)).notifyOnce(eq("int-1"), any(), any(), eq(EmailOwnerNotifier.Reason.SENDOUT_UNCONFIRMED), any());
    }

    @Test
    @DisplayName("an integration that stays unreadable for a day does not keep its row due for ever")
    void unconfirmedSendOutStopsWaiting() {
        sendOut("lost", State.PENDING, now.minus(EmailInboundSweeper.NOTICE_WAIT).minusSeconds(1));
        doThrow(new IllegalStateException("the document is broken")).when(directory).find("int-1");

        assertEquals(1, sweeper.surfaceUnconfirmedSendOuts(now));
        assertEquals(EmailInboundSweeper.OUTCOME_UNKNOWN, ledger.findById("lost").orElseThrow().lastError());
        assertEquals(0, sweeper.surfaceUnconfirmedSendOuts(now.plusSeconds(60)));
    }

    @Test
    @DisplayName("a stale claim (nothing done outside EDDI) is given back to RECEIVED for the next poll; a live one is left alone")
    void requeuesStaleClaims() {
        row("stale", State.CLAIMED, null, now.minusSeconds(1));
        row("live", State.CLAIMED, null, now.plusSeconds(600));

        assertEquals(1, sweeper.resolveStranded(now));

        var requeued = ledger.findById("stale").orElseThrow();
        assertEquals(State.RECEIVED, requeued.state());
        assertEquals(null, requeued.nextAttemptAt(), "due at once");
        assertEquals(State.CLAIMED, ledger.findById("live").orElseThrow().state());
        verify(ownerNotifier, never()).notifyOnce(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("a missing poll schedule is re-created for a valid trigger integration, not for an invalid one")
    void ensuresSchedules() throws Exception {
        var good = EmailInboundProcessorTest.integration(Map.of());
        var bad = EmailInboundProcessorTest.integration(Map.of("mode", "conversation"));
        when(directory.scan()).thenReturn(List.of(new EmailIntegration("good", good, EmailChannelSettings.from(good.getPlatformConfig())),
                new EmailIntegration("bad", bad, EmailChannelSettings.from(bad.getPlatformConfig()))));
        when(scheduler.ensure(eq("good"), any())).thenReturn(true);

        assertEquals(1, sweeper.ensureSchedules(directory.scan()));
        verify(scheduler, never()).ensure(eq("bad"), any());
    }

    @Test
    @DisplayName("a sweep reads the directory once for schedules and digests; with no integration opted in the digest phase reads nothing")
    void sweepScansTheDirectoryOnce() throws Exception {
        var plain = EmailInboundProcessorTest.integration(Map.of());
        var daily = EmailInboundProcessorTest.integration(Map.of("ownerDigest", "daily", "ownerNotifyAddresses", "ops@contoso.com"));
        when(directory.scan()).thenReturn(List.of(new EmailIntegration("plain", plain, EmailChannelSettings.from(plain.getPlatformConfig()))));

        sweeper.sweep();

        verify(directory, times(1)).scan();
        verify(scheduler).ensure(eq("plain"), any());
        verify(directory, never()).find(any());
        verify(ownerNotifier, never()).sendDigestIfDue(any(), any(), any(), any(), any());

        // One opted in: still one scan, and only its fresh re-read before the send.
        var dailyIntegration = new EmailIntegration("daily", daily, EmailChannelSettings.from(daily.getPlatformConfig()));
        when(directory.scan()).thenReturn(List.of(new EmailIntegration("plain", plain, EmailChannelSettings.from(plain.getPlatformConfig())),
                dailyIntegration));
        when(directory.find("daily")).thenReturn(Optional.of(dailyIntegration));

        sweeper.sweep();

        verify(directory, times(2)).scan();
        verify(directory, times(1)).find("daily");
        verify(directory, never()).find("plain");
        verify(ownerNotifier).sendDigestIfDue(eq("daily"), any(), any(), any(), any());
    }

    @Test
    @DisplayName("a failed directory read skips schedules and digests this tick; stranded turns are still resolved")
    void sweepSurvivesAFailedScan() throws Exception {
        submitted("lost", null, now.minusSeconds(1));
        when(directory.scan()).thenThrow(new EmailIntegrationDirectory.StoreUnavailableException("down", null));

        sweeper.sweep();

        assertEquals(State.REFUSED, ledger.findById("lost").orElseThrow().state());
        verify(scheduler, never()).ensure(any(), any());
        verify(ownerNotifier, never()).sendDigestIfDue(any(), any(), any(), any(), any());
    }

    private static SimpleConversationMemorySnapshot conversation(String... mailIds) {
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY);
        var start = new ConversationOutput();
        start.put("output", List.of("Hello."));
        snapshot.getConversationOutputs().add(start);
        for (String mailId : mailIds) {
            var step = new ConversationOutput();
            step.put("output", List.of("An answer."));
            step.put("context", new HashMap<>(Map.of("mail", Map.of("messageId", mailId))));
            snapshot.getConversationOutputs().add(step);
        }
        return snapshot;
    }

    @Test
    @DisplayName("a conversation that was started but never ran the mail's turn: the mail is handed back once, keeping its conversation")
    void resubmitsMissingTurnOnce() throws Exception {
        submitted("lost-turn", "c-started", now.minusSeconds(1));
        submitted("ran", "c-ran", now.minusSeconds(1));
        submitted("ended", "c-ended", now.minusSeconds(1));
        when(conversations.getConversationState("c-started")).thenReturn(ConversationState.READY);
        when(conversations.getConversationState("c-ran")).thenReturn(ConversationState.READY);
        when(conversations.getConversationState("c-ended")).thenReturn(ConversationState.ENDED);
        when(conversations.readConversation("c-started", true, false, List.of())).thenReturn(conversation());
        when(conversations.readConversation("c-ran", true, false, List.of())).thenReturn(conversation("<ran@x.com>"));
        when(conversations.readConversation("c-ended", true, false, List.of())).thenReturn(conversation());
        ledger.setNotice("lost-turn", "role_withheld:owner", now);
        ledger.setNotice("ran", "role_withheld:owner", now);

        assertEquals(3, sweeper.resolveStranded(now));

        var handedBack = ledger.findById("lost-turn").orElseThrow();
        assertEquals(State.RECEIVED, handedBack.state());
        assertEquals("c-started", handedBack.conversationId(), "it runs in the conversation that was started for it");
        assertEquals(EmailInboundSweeper.RESUBMIT, handedBack.lastError());
        assertNull(handedBack.notice(), "it has not run");
        assertEquals("role_withheld:owner", ledger.findById("ran").orElseThrow().notice());
        assertEquals(State.DONE, ledger.findById("ran").orElseThrow().state(), "its step is there: it ran");
        assertEquals(State.DONE, ledger.findById("ended").orElseThrow().state(), "an ended conversation is not resubmitted into");
        assertEquals(0, sweeper.resolveStranded(now.plusSeconds(1)), "a second sweep finds nothing to do");
        verify(ownerNotifier, never()).notifyOnce(any(), any(), any(), any(), any());
    }

    /**
     * A conversation the email gate held before its start: the mail is on the start
     * step only.
     */
    private static SimpleConversationMemorySnapshot heldStart(String mailId, ConversationState state) {
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(state);
        var start = new ConversationOutput();
        start.put("context", new HashMap<>(Map.of("mail", Map.of("messageId", mailId))));
        snapshot.getConversationOutputs().add(start);
        return snapshot;
    }

    @Test
    @DisplayName("a held start whose hold was never recorded (the node stopped in between) is handed back, not closed as answered")
    void unrecordedHeldStartIsHandedBack() throws Exception {
        submitted("unrecorded", "c-held", now.minusSeconds(1));
        var recorded = submitted("recorded", "c-held-2", now.minusSeconds(1));
        assertTrue(ledger.transitionApproval(recorded.id(), null, EmailApprovalNotes.AWAITING_START, "ab".repeat(32), now));
        when(conversations.getConversationState("c-held")).thenReturn(ConversationState.AWAITING_HUMAN);
        when(conversations.getConversationState("c-held-2")).thenReturn(ConversationState.AWAITING_HUMAN);
        when(conversations.readConversation("c-held", true, false, List.of()))
                .thenReturn(heldStart("<unrecorded@x.com>", ConversationState.AWAITING_HUMAN));
        when(conversations.readConversation("c-held-2", true, false, List.of()))
                .thenReturn(heldStart("<recorded@x.com>", ConversationState.AWAITING_HUMAN));

        sweeper.resolveStranded(now);

        var handedBack = ledger.findById("unrecorded").orElseThrow();
        assertEquals(State.RECEIVED, handedBack.state(), "its own turn never ran, and nothing says it is held");
        assertEquals("c-held", handedBack.conversationId());
        assertEquals(EmailInboundSweeper.RESUBMIT, handedBack.lastError());
        var held = ledger.findById("recorded").orElseThrow();
        assertEquals(State.DONE, held.state(), "a recorded hold is closed, still held, for the held-mail sweep");
        assertEquals(EmailApprovalNotes.AWAITING_START, held.approvalState());
        verify(ownerNotifier, never()).notifyOnce(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("conversation mode: a stranded mail whose step is there gets its reply rebuilt before the row is closed")
    void rebuildsReply() throws Exception {
        submitted("answered", "c-answered", now.minusSeconds(1));
        when(conversations.getConversationState("c-answered")).thenReturn(ConversationState.READY);
        var snapshot = conversation("<answered@x.com>");
        when(conversations.readConversation("c-answered", true, false, List.of())).thenReturn(snapshot);
        var configuration = EmailInboundProcessorTest.integration(Map.of("mode", "conversation", "smtpHost", "smtp.contoso.com"));
        var settings = EmailChannelSettings.from(configuration.getPlatformConfig());
        when(directory.find("int-1")).thenReturn(Optional.of(new EmailIntegration("int-1", configuration, settings)));
        EmailReplySender replies = mock(EmailReplySender.class);
        when(replies.ensureFor(any(), any(), any(), any())).thenReturn(true);
        sweeper.replies = replies;

        sweeper.resolveStranded(now);

        verify(replies).ensureFor(eq(settings), any(), eq(snapshot), eq(now));
        assertEquals(State.DONE, ledger.findById("answered").orElseThrow().state());
    }

    @Test
    @DisplayName("conversation mode: a reply that cannot be rebuilt keeps the row submitted for a later sweep, a bounded number of times")
    void rebuildFailureKeepsRow() throws Exception {
        submitted("answered", "c-answered", now.minusSeconds(1));
        when(conversations.getConversationState("c-answered")).thenReturn(ConversationState.READY);
        var snapshot = conversation("<answered@x.com>");
        when(conversations.readConversation("c-answered", true, false, List.of())).thenReturn(snapshot);
        var configuration = EmailInboundProcessorTest.integration(Map.of("mode", "conversation", "smtpHost", "smtp.contoso.com"));
        var settings = EmailChannelSettings.from(configuration.getPlatformConfig());
        when(directory.find("int-1")).thenReturn(Optional.of(new EmailIntegration("int-1", configuration, settings)));
        EmailReplySender replies = mock(EmailReplySender.class);
        when(replies.ensureFor(any(), any(), any(), any())).thenThrow(new IllegalStateException("ledger unavailable"))
                .thenReturn(true);
        sweeper.replies = replies;

        sweeper.resolveStranded(now);

        var kept = ledger.findById("answered").orElseThrow();
        assertEquals(State.TURN_SUBMITTED, kept.state(), "not closed without its reply");
        assertEquals(EmailInboundSweeper.REBUILD_FAILED + 1, kept.lastError());
        assertTrue(kept.nextAttemptAt().isAfter(now), "tried again after stranded-after, not on every sweep");

        sweeper.resolveStranded(now.plus(Duration.ofMinutes(31)));
        assertEquals(State.DONE, ledger.findById("answered").orElseThrow().state(), "rebuilt on the next sweep, then closed");

        submitted("hopeless", "c-hopeless", now.minusSeconds(1));
        when(conversations.getConversationState("c-hopeless")).thenReturn(ConversationState.READY);
        when(conversations.readConversation("c-hopeless", true, false, List.of())).thenReturn(conversation("<hopeless@x.com>"));
        when(replies.ensureFor(any(), any(), any(), any())).thenThrow(new IllegalStateException("never"));
        Instant at = now;
        for (int i = 1; i < EmailInboundSweeper.MAX_REBUILD_ATTEMPTS; i++) {
            sweeper.resolveStranded(at);
            assertEquals(State.TURN_SUBMITTED, ledger.findById("hopeless").orElseThrow().state());
            at = at.plus(Duration.ofMinutes(31));
        }
        sweeper.resolveStranded(at);
        assertEquals(State.DONE, ledger.findById("hopeless").orElseThrow().state(), "given up after the last attempt");
    }

    @Test
    @DisplayName("conversation mode: a conversation that cannot be read keeps the row submitted, a bounded number of times; a gone one closes it")
    void snapshotReadFailureKeepsRow() throws Exception {
        submitted("answered", "c-answered", now.minusSeconds(1));
        when(conversations.getConversationState("c-answered")).thenReturn(ConversationState.READY);
        var configuration = EmailInboundProcessorTest.integration(Map.of("mode", "conversation", "smtpHost", "smtp.contoso.com"));
        var settings = EmailChannelSettings.from(configuration.getPlatformConfig());
        when(directory.find("int-1")).thenReturn(Optional.of(new EmailIntegration("int-1", configuration, settings)));
        EmailReplySender replies = mock(EmailReplySender.class);
        when(replies.ensureFor(any(), any(), any(), any())).thenReturn(true);
        sweeper.replies = replies;
        when(conversations.readConversation("c-answered", true, false, List.of())).thenThrow(new IResourceStore.ResourceStoreException("db down"))
                .thenReturn(conversation("<answered@x.com>"));

        sweeper.resolveStranded(now);

        var kept = ledger.findById("answered").orElseThrow();
        assertEquals(State.TURN_SUBMITTED, kept.state(), "an unreadable store is not a gone conversation");
        assertEquals(EmailInboundSweeper.REBUILD_FAILED + 1, kept.lastError());
        verify(replies, never()).ensureFor(any(), any(), any(), any());

        sweeper.resolveStranded(now.plus(Duration.ofMinutes(31)));
        assertEquals(State.DONE, ledger.findById("answered").orElseThrow().state(), "read on the next sweep, reply ensured, closed");
        verify(replies).ensureFor(any(), any(), any(), any());

        submitted("hopeless", "c-hopeless", now.minusSeconds(1));
        when(conversations.getConversationState("c-hopeless")).thenReturn(ConversationState.READY);
        when(conversations.readConversation("c-hopeless", true, false, List.of())).thenThrow(new IResourceStore.ResourceStoreException("never"));
        Instant at = now;
        for (int i = 1; i < EmailInboundSweeper.MAX_REBUILD_ATTEMPTS; i++) {
            sweeper.resolveStranded(at);
            assertEquals(State.TURN_SUBMITTED, ledger.findById("hopeless").orElseThrow().state());
            at = at.plus(Duration.ofMinutes(31));
        }
        sweeper.resolveStranded(at);
        assertEquals(State.DONE, ledger.findById("hopeless").orElseThrow().state(), "given up after the last attempt");

        submitted("gone", "c-gone", now.minusSeconds(1));
        when(conversations.getConversationState("c-gone")).thenReturn(ConversationState.READY);
        when(conversations.readConversation("c-gone", true, false, List.of())).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        sweeper.resolveStranded(at);
        assertEquals(State.DONE, ledger.findById("gone").orElseThrow().state(), "a conversation that is gone is closed at once");
    }

    @Test
    @DisplayName("conversation mode: a recovered turn is noted as its own callback would have, so firstContact reads it the same")
    void recoveredNotesInConversationMode() throws Exception {
        var configuration = EmailInboundProcessorTest.integration(Map.of("mode", "conversation", "smtpHost", "smtp.contoso.com"));
        when(directory.find("int-1"))
                .thenReturn(Optional.of(new EmailIntegration("int-1", configuration, EmailChannelSettings.from(configuration.getPlatformConfig()))));
        EmailReplySender replies = mock(EmailReplySender.class);
        when(replies.ensureFor(any(), any(), any(), any())).thenReturn(true);
        sweeper.replies = replies;
        Map<String, ConversationState> states = Map.of("silent", ConversationState.READY, "answered", ConversationState.READY, "failed",
                ConversationState.ERROR, "paused", ConversationState.AWAITING_HUMAN);
        for (var entry : states.entrySet()) {
            String id = entry.getKey();
            submitted(id, "c-" + id, now.minusSeconds(1));
            when(conversations.getConversationState("c-" + id)).thenReturn(entry.getValue());
            when(conversations.readConversation("c-" + id, true, false, List.of())).thenReturn(conversation("<" + id + "@x.com>"));
        }
        when(replies.answered(any(), any(), any())).thenAnswer(invocation -> "answered".equals(((LedgerEntry) invocation.getArgument(0)).id()));

        sweeper.resolveStranded(now);

        assertEquals(EmailApprovalNotes.NO_REPLY, ledger.findById("silent").orElseThrow().lastError(), "ran without a reply: no contact");
        assertEquals("recovered:done", ledger.findById("answered").orElseThrow().lastError(), "its reply is on its way: a contact");
        assertEquals("turn_failed", ledger.findById("failed").orElseThrow().lastError());
        assertEquals("awaiting_human", ledger.findById("paused").orElseThrow().lastError(), "the note an approved reply clears");
        for (String id : List.of("silent", "failed", "paused")) {
            assertTrue(EmailApprovalNotes.NOT_A_CONTACT.contains(ledger.findById(id).orElseThrow().lastError()), id);
        }
    }

    @Test
    @DisplayName("trigger mode: no reply is ever rebuilt")
    void triggerModeRebuildsNothing() throws Exception {
        submitted("answered", "c-answered", now.minusSeconds(1));
        when(conversations.getConversationState("c-answered")).thenReturn(ConversationState.READY);
        when(conversations.readConversation("c-answered", true, false, List.of())).thenReturn(conversation("<answered@x.com>"));
        var configuration = EmailInboundProcessorTest.integration(Map.of());
        when(directory.find("int-1"))
                .thenReturn(Optional.of(new EmailIntegration("int-1", configuration, EmailChannelSettings.from(configuration.getPlatformConfig()))));
        EmailReplySender replies = mock(EmailReplySender.class);
        sweeper.replies = replies;

        sweeper.resolveStranded(now);

        verify(replies, never()).ensureFor(any(), any(), any(), any());
        assertEquals(State.DONE, ledger.findById("answered").orElseThrow().state());
    }

    /** A mail whose reply waits for review (its row closed awaiting_human). */
    private LedgerEntry inReview(String id, String conversationId, Instant due) {
        var row = new LedgerEntry(id, "int-1", Kind.TRIGGER, Direction.IN, "<" + id + "@x.com>", conversationId, "imap:INBOX:1:1", "in:" + id,
                "a@x.com", State.DONE, 1, due, null, null, "awaiting_human", now, now, now.plus(Duration.ofDays(30)),
                EmailApprovalNotes.AWAITING_REVIEW, (String) null);
        ledger.put(row);
        return row;
    }

    @Test
    @DisplayName("reply review: a decided review the observer missed is settled from its conversation by the sweep")
    void settlesDecidedReview() throws Exception {
        inReview("decided", "c-decided", null);
        when(conversations.getConversationState("c-decided")).thenReturn(ConversationState.READY);
        var snapshot = conversation("<decided@x.com>");
        when(conversations.readConversation("c-decided", true, false, List.of())).thenReturn(snapshot);
        EmailReplySender replies = mock(EmailReplySender.class);
        when(replies.settleReview(any(), any(), any())).thenReturn(true);
        sweeper.replies = replies;

        assertEquals(1, sweeper.resolveStranded(now), "the sweep runs the review settlement");

        verify(replies).settleReview(any(), eq(snapshot), eq(now));
    }

    @Test
    @DisplayName("reply review: one still waiting is looked at again after stranded-after; a gone conversation ends it")
    void waitingOrGoneReview() throws Exception {
        inReview("waiting", "c-waiting", null);
        inReview("running", "c-running", null);
        inReview("gone", "c-gone", null);
        when(conversations.getConversationState("c-waiting")).thenReturn(ConversationState.AWAITING_HUMAN);
        when(conversations.readConversation("c-waiting", true, false, List.of())).thenReturn(conversation("<waiting@x.com>"));
        when(conversations.getConversationState("c-running")).thenReturn(ConversationState.IN_PROGRESS);
        when(conversations.getConversationState("c-gone")).thenThrow(new IConversationService.ConversationNotFoundException("gone"));
        EmailReplySender replies = mock(EmailReplySender.class);
        sweeper.replies = replies;

        assertEquals(1, sweeper.settleReviews(now));

        assertEquals(now.plus(Duration.ofMinutes(30)), ledger.findById("waiting").orElseThrow().nextAttemptAt());
        assertEquals(EmailApprovalNotes.AWAITING_REVIEW, ledger.findById("waiting").orElseThrow().approvalState());
        assertEquals(now.plus(Duration.ofMinutes(30)), ledger.findById("running").orElseThrow().nextAttemptAt());
        verify(replies, never()).settleReview(argThat(row -> row != null && "running".equals(row.id())), any(), any());
        assertEquals(EmailApprovalNotes.REVIEW_SETTLED, ledger.findById("gone").orElseThrow().approvalState());
        assertEquals("awaiting_human", ledger.findById("gone").orElseThrow().lastError(), "no contact");
    }

    @Test
    @DisplayName("reply review: postponing a waiting review keeps a note cleared meanwhile by an approval")
    void postponeDoesNotRestoreAClearedNote() throws Exception {
        var row = inReview("answered", "c-answered", null);
        when(conversations.getConversationState("c-answered")).thenReturn(ConversationState.READY);
        when(conversations.readConversation("c-answered", true, false, List.of())).thenReturn(conversation("<answered@x.com>"));
        EmailReplySender replies = mock(EmailReplySender.class);
        when(replies.settleReview(any(), any(), any())).thenAnswer(invocation -> {
            // An approval queued the reply and cleared the note while the sweep held its
            // snapshot.
            ledger.transition(row.id(), State.DONE, State.DONE, null, null, null, false, now);
            return false;
        });
        sweeper.replies = replies;

        sweeper.settleReviews(now);

        assertNull(ledger.findById("answered").orElseThrow().lastError(), "the contact note stays cleared");
    }

    @Test
    @DisplayName("reply review: a refused row is retired from the review sweep, so it cannot fill the batch")
    void refusedRowIsRetiredFromReviewSweep() {
        var row = inReview("refused", "c-refused", null);
        ledger.put(new LedgerEntry(row.id(), row.integrationId(), row.kind(), row.direction(), row.messageId(), row.conversationId(),
                row.sourceRef(), row.idempotencyKey(), row.recipient(), State.REFUSED, 1, null, null, null, "stranded", now, now,
                row.expiresAt(), EmailApprovalNotes.AWAITING_REVIEW, (String) null));

        sweeper.replies = mock(EmailReplySender.class);
        assertEquals(0, sweeper.settleReviews(now));

        assertEquals(EmailApprovalNotes.REVIEW_SETTLED, ledger.findById("refused").orElseThrow().approvalState());
    }

    @Test
    @DisplayName("reply review: a review that fails on every attempt is postponed, so it does not fill the batch ahead of the others")
    void failingReviewIsPostponed() throws Exception {
        inReview("broken", "c-broken", null);
        when(conversations.getConversationState("c-broken")).thenThrow(new IllegalStateException("store down"));
        EmailReplySender replies = mock(EmailReplySender.class);
        sweeper.replies = replies;

        assertEquals(0, sweeper.settleReviews(now));

        var after = ledger.findById("broken").orElseThrow();
        assertEquals(now.plus(Duration.ofMinutes(30)), after.nextAttemptAt(), "retried after stranded-after, not on the next sweep");
        assertEquals(EmailApprovalNotes.AWAITING_REVIEW, after.approvalState(), "still awaiting its review");
        assertEquals("awaiting_human", after.lastError());
    }

    @Test
    @DisplayName("a paused mail closed awaiting_human whose reply was queued by an approval meanwhile is made a contact")
    void lateApprovalClearsTheAwaitingHumanNote() throws Exception {
        var configuration = EmailInboundProcessorTest.integration(Map.of("mode", "conversation", "smtpHost", "smtp.contoso.com"));
        when(directory.find("int-1"))
                .thenReturn(Optional.of(new EmailIntegration("int-1", configuration, EmailChannelSettings.from(configuration.getPlatformConfig()))));
        EmailReplySender replies = mock(EmailReplySender.class);
        when(replies.ensureFor(any(), any(), any(), any())).thenReturn(true);
        sweeper.replies = replies;
        submitted("paused", "c-paused", now.minusSeconds(1));
        when(conversations.getConversationState("c-paused")).thenReturn(ConversationState.AWAITING_HUMAN);
        when(conversations.readConversation("c-paused", true, false, List.of())).thenReturn(conversation("<paused@x.com>"));
        // Not answered when the sweep chooses the note, answered once the row is
        // closed:
        // the approval queued its reply in between and found no closed row to clear.
        when(replies.answered(any(), any(), any())).thenReturn(false, true);

        sweeper.resolveStranded(now);

        var closed = ledger.findById("paused").orElseThrow();
        assertEquals(State.DONE, closed.state());
        assertEquals(null, closed.lastError(), "an answered mail is a contact: nothing marks it as unanswered");
    }

    @Test
    @DisplayName("a paused mail whose reply never appears keeps its awaiting_human note")
    void unansweredPausedMailKeepsItsNote() throws Exception {
        var configuration = EmailInboundProcessorTest.integration(Map.of("mode", "conversation", "smtpHost", "smtp.contoso.com"));
        when(directory.find("int-1"))
                .thenReturn(Optional.of(new EmailIntegration("int-1", configuration, EmailChannelSettings.from(configuration.getPlatformConfig()))));
        EmailReplySender replies = mock(EmailReplySender.class);
        when(replies.ensureFor(any(), any(), any(), any())).thenReturn(true);
        when(replies.answered(any(), any(), any())).thenReturn(false);
        sweeper.replies = replies;
        submitted("paused", "c-paused", now.minusSeconds(1));
        when(conversations.getConversationState("c-paused")).thenReturn(ConversationState.AWAITING_HUMAN);
        when(conversations.readConversation("c-paused", true, false, List.of())).thenReturn(conversation("<paused@x.com>"));

        sweeper.resolveStranded(now);

        assertEquals("awaiting_human", ledger.findById("paused").orElseThrow().lastError());
    }

    /** A mail the email approval gate held before its conversation started. */
    private LedgerEntry held(String id, String conversationId, Instant due) {
        var row = new LedgerEntry(id, "int-1", Kind.TRIGGER, Direction.IN, "<" + id + "@x.com>", conversationId, "imap:INBOX:1:1", "in:" + id,
                "a@x.com", State.DONE, 1, due, null, null, EmailApprovalNotes.AWAITING_START, now, now, now.plus(Duration.ofDays(30)),
                EmailApprovalNotes.AWAITING_START, "ab".repeat(32));
        ledger.put(row);
        return row;
    }

    @Test
    @DisplayName("held starts: a decided pause the observer missed is settled from its conversation")
    void settlesDecidedHeldStart() throws Exception {
        held("decided", "c-decided", now.minusSeconds(1));
        when(conversations.getConversationState("c-decided")).thenReturn(ConversationState.READY);
        var snapshot = conversation("<decided@x.com>");
        when(conversations.readConversation("c-decided", true, false, List.of())).thenReturn(snapshot);
        EmailReplySender replies = mock(EmailReplySender.class);
        when(replies.settleHeldStart(any(), any(), any(), any()))
                .thenReturn(new EmailReplySender.HeldStartOutcome(EmailApprovalNotes.START_APPROVED, Optional.empty()));
        sweeper.replies = replies;

        assertEquals(1, sweeper.resolveStranded(now), "the sweep runs the held-start settlement");

        verify(replies).settleHeldStart(any(), eq(snapshot), eq(null), eq(now));
    }

    @Test
    @DisplayName("held starts: one still waiting for its approver is looked at again after stranded-after")
    void waitingHeldStartIsDeferred() {
        held("waiting", "c-waiting", now.minusSeconds(1));
        when(conversations.getConversationState("c-waiting")).thenReturn(ConversationState.AWAITING_HUMAN);
        EmailReplySender replies = mock(EmailReplySender.class);
        sweeper.replies = replies;

        assertEquals(0, sweeper.settleHeldStarts(now));

        verify(replies, never()).settleHeldStart(any(), any(), any(), any());
        LedgerEntry after = ledger.findById("waiting").orElseThrow();
        assertEquals(now.plus(Duration.ofMinutes(30)), after.nextAttemptAt());
        assertEquals(EmailApprovalNotes.AWAITING_START, after.approvalState());
        assertTrue(sweeper.settleHeldStarts(now) == 0 && ledger.findByApprovalState(EmailApprovalNotes.AWAITING_START, now, 10).isEmpty(),
                "not due again until then");
    }

    @Test
    @DisplayName("held starts: a conversation that is gone ends the hold")
    void goneHeldStart() throws Exception {
        held("gone", "c-gone", now.minusSeconds(1));
        when(conversations.getConversationState("c-gone")).thenThrow(new IConversationService.ConversationNotFoundException("gone"));
        EmailReplySender replies = mock(EmailReplySender.class);
        when(replies.settleHeldStartGone(any(), any())).thenReturn(true);
        sweeper.replies = replies;

        assertEquals(1, sweeper.settleHeldStarts(now));

        verify(replies).settleHeldStartGone(any(), eq(now));
    }

    @Test
    @DisplayName("held starts: a refused row is settled, so it cannot fill the bounded batch and starve the live holds")
    void refusedHeldRowsDoNotStarveTheBatch() {
        for (int i = 0; i < 60; i++) {
            ledger.put(new LedgerEntry("refused-" + i, "int-1", Kind.TRIGGER, Direction.IN, "<r" + i + "@x.com>", "c-r" + i, "imap:INBOX:1:" + i,
                    "in:r" + i, "a@x.com", State.REFUSED, 1, null, null, null, "stranded", now, now, now.plus(Duration.ofDays(30)),
                    EmailApprovalNotes.AWAITING_START, "ab".repeat(32)));
        }
        sweeper.replies = mock(EmailReplySender.class);

        sweeper.settleHeldStarts(now);
        sweeper.settleHeldStarts(now);

        assertTrue(ledger.findByApprovalState(EmailApprovalNotes.AWAITING_START, now, 100).isEmpty(), "none of them is left holding a place");
        assertEquals(EmailApprovalNotes.CONVERSATION_GONE, ledger.findById("refused-0").orElseThrow().approvalState());
    }

    @Test
    @DisplayName("an approval recorded but not handed back to the poll is finished by the sweep")
    void unfinishedApprovalIsCompleted() {
        ledger.put(new LedgerEntry("approved", "int-1", Kind.TRIGGER, Direction.IN, "<approved@x.com>", "c-a", "imap:INBOX:1:1", "in:approved",
                "a@x.com", State.DONE, 1, now.minusSeconds(1), null, null, EmailApprovalNotes.AWAITING_START, now, now,
                now.plus(Duration.ofDays(30)), EmailApprovalNotes.START_REOPENING, "ab".repeat(32)));
        EmailReplySender replies = mock(EmailReplySender.class);
        when(replies.completeApprovedStart("approved", now)).thenReturn(true);
        sweeper.replies = replies;

        assertEquals(1, sweeper.settleHeldStarts(now));

        verify(replies).completeApprovedStart("approved", now);
    }

    @Test
    @DisplayName("held starts: a row the stranded sweep closed without a due time is found too")
    void heldWithoutDueTime() throws Exception {
        held("closed", "c-closed", null);
        when(conversations.getConversationState("c-closed")).thenReturn(ConversationState.ERROR);
        when(conversations.readConversation("c-closed", true, false, List.of())).thenReturn(conversation("<closed@x.com>"));
        EmailReplySender replies = mock(EmailReplySender.class);
        when(replies.settleHeldStart(any(), any(), any(), any()))
                .thenReturn(new EmailReplySender.HeldStartOutcome(EmailApprovalNotes.START_FAILED, Optional.empty()));
        sweeper.replies = replies;

        assertEquals(1, sweeper.settleHeldStarts(now));
    }

    @Test
    @DisplayName("held mail nobody decided is dropped as review_expired once its review expires, and not before (v3 §7.1)")
    void expiresHeldMail() {
        Instant now = Instant.now();
        LedgerEntry fresh = new LedgerEntry("held-fresh", "int-1", Kind.TRIGGER, Direction.IN, "<f@x.com>", null, "imap:INBOX:1:1", "in:f",
                "a@x.com", State.HELD, 0, now.plusSeconds(3600), null, null, "held:not_allowlisted", now, now, now.plus(Duration.ofDays(30)), null,
                "h", null, "aligned-pass", "held:not_allowlisted");
        LedgerEntry old = new LedgerEntry("held-old", "int-1", Kind.TRIGGER, Direction.IN, "<o@x.com>", null, "imap:INBOX:1:2", "in:o", "b@x.com",
                State.HELD, 0, now.minusSeconds(1), null, null, "held:not_allowlisted+unauthenticated", now, now, now.plus(Duration.ofDays(30)), null,
                "h", null, "fail", "held:not_allowlisted+unauthenticated");
        ledger.put(fresh);
        ledger.put(old);

        assertEquals(1, sweeper.expireHeld(now));

        LedgerEntry expired = ledger.findById("held-old").orElseThrow();
        assertEquals(State.REFUSED, expired.state());
        assertEquals("review_expired", expired.lastError());
        assertEquals("expired:not_allowlisted+unauthenticated", expired.review());
        assertEquals(State.HELD, ledger.findById("held-fresh").orElseThrow().state());
        assertEquals(0, sweeper.expireHeld(now), "settled once");
    }
}