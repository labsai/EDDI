/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.integrations.email.EmailInboundProcessor.Disposition;
import ai.labs.eddi.integrations.email.EmailIntegrationDirectory.EmailIntegration;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Direction;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Kind;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerEntry;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.State;
import ai.labs.eddi.integrations.email.ledger.InMemoryEmailMailboxStateStore;
import ai.labs.eddi.integrations.email.transport.ImapMailTransport;
import ai.labs.eddi.integrations.email.transport.MailTransport;
import ai.labs.eddi.integrations.email.transport.MailboxException;
import ai.labs.eddi.integrations.email.transport.UidFolderSession;
import ai.labs.eddi.utils.LogCaptureSupport;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.mail.AuthenticationFailedException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EmailMailboxPollerTest {

    static final String ID = "a1b2c3d4e5f60718293a4b5c";

    EmailIntegrationDirectory directory;
    EmailInboundProcessor processor;
    InMemoryEmailMailboxStateStore state;
    FakeTransport transport;
    EmailPollScheduler scheduler;
    EmailMailboxPoller poller;
    List<String> events;
    Map<Long, Disposition> dispositions;

    @BeforeEach
    void setUp() {
        directory = mock(EmailIntegrationDirectory.class);
        var configuration = EmailInboundProcessorTest.integration(Map.of());
        when(directory.find(ID))
                .thenReturn(Optional.of(new EmailIntegration(ID, configuration, EmailChannelSettings.from(configuration.getPlatformConfig()))));
        when(directory.otherAddresses(ID)).thenReturn(Set.of());
        events = new ArrayList<>();
        dispositions = new HashMap<>();
        processor = mock(EmailInboundProcessor.class);
        when(processor.process(any(), any(), any())).thenAnswer(invocation -> {
            MailTransport.MailboxMessage message = invocation.getArgument(1);
            events.add("ledger:" + message.uid());
            return dispositions.getOrDefault(message.uid(), Disposition.SETTLED);
        });
        state = new InMemoryEmailMailboxStateStore();
        transport = new FakeTransport();
        scheduler = mock(EmailPollScheduler.class);
        poller = new EmailMailboxPoller(directory, processor, state, transport, scheduler, mock(EmailOwnerNotifier.class), new SimpleMeterRegistry(),
                50,
                Duration.ofMinutes(2));
    }

    @Test
    @DisplayName("the first poll starts after the mail already in the folder; later mail is processed, then marked")
    void firstPollThenNewMail() {
        transport.uidNext = 100;
        poller.poll(ID);
        assertEquals(99, state.read(ID).orElseThrow().lastUid());
        assertTrue(events.isEmpty());

        transport.add(100, Instant.now());
        transport.add(101, Instant.now());
        poller.poll(ID);

        assertEquals(List.of("ledger:100", "mark:100", "ledger:101", "mark:101"), events, "marked only after its ledger row was written");
        assertEquals(101, state.read(ID).orElseThrow().lastUid());
    }

    @Test
    @DisplayName("a deferred mail is not marked and holds the cursor; later mail still runs")
    void deferredHoldsCursor() {
        initialise(9);
        transport.add(10, Instant.now());
        transport.add(11, Instant.now());
        dispositions.put(10L, Disposition.DEFERRED);

        poller.poll(ID);

        assertEquals(List.of("ledger:10", "ledger:11", "mark:11"), events);
        assertEquals(9, state.read(ID).orElseThrow().lastUid(), "the cursor stays before the deferred mail");
    }

    @Test
    @DisplayName("a poll that is full does not ask for another listing, so its progress is kept; with room left it lists on")
    void noListingWithoutRoom() {
        poller = new EmailMailboxPoller(directory, processor, state, transport, scheduler, mock(EmailOwnerNotifier.class), new SimpleMeterRegistry(),
                2, Duration.ofMinutes(2));
        initialise(0);
        for (int uid = 1; uid <= 41; uid++) {
            transport.add(uid, Instant.now()).processed = uid <= 38;
        }
        transport.failListingAfter = 40;

        assertFalse(poller.poll(ID).failed());

        assertEquals(List.of("ledger:39", "mark:39", "ledger:40", "mark:40"), events);
        assertEquals(40, state.read(ID).orElseThrow().lastUid());

        transport.failListingAfter = -1;
        assertFalse(poller.poll(ID).failed());
        assertEquals(41, state.read(ID).orElseThrow().lastUid());
    }

    @Test
    @DisplayName("STOP (a budget) ends the batch")
    void stopEndsBatch() {
        initialise(9);
        transport.add(10, Instant.now());
        transport.add(11, Instant.now());
        dispositions.put(10L, Disposition.STOP);

        poller.poll(ID);

        assertEquals(List.of("ledger:10"), events);
    }

    @Test
    @DisplayName("while the daily limit of all senders is reached the mailbox is still read: what starts no turn is processed")
    void dailyLimitWaits() {
        initialise(9);
        transport.add(10, Instant.now());
        transport.add(11, Instant.now());
        dispositions.put(10L, Disposition.DEFERRED);
        when(processor.dailyTurnsUsedUp(any(), any())).thenReturn(true);

        assertFalse(poller.poll(ID).failed());

        assertEquals(List.of("ledger:10", "ledger:11", "mark:11"), events);
        assertEquals(9, state.read(ID).orElseThrow().lastUid());
    }

    @Test
    @DisplayName("flagged mail and mail older than the integration are skipped without the ledger")
    void skips() {
        initialise(9);
        transport.add(10, Instant.now()).processed = true;
        transport.add(11, Instant.now().minus(Duration.ofDays(3)));
        transport.add(12, Instant.now());

        poller.poll(ID);

        assertEquals(List.of("ledger:12", "mark:12"), events);
        assertEquals(12, state.read(ID).orElseThrow().lastUid());
    }

    @Test
    @DisplayName("a changed UIDVALIDITY rescans the folder from the start")
    void uidValidityReset() {
        initialise(9);
        transport.uidValidity = 2;
        transport.add(3, Instant.now());

        poller.poll(ID);

        assertEquals(List.of("ledger:3", "mark:3"), events);
        assertEquals(2, state.read(ID).orElseThrow().uidValidity());
    }

    @Test
    @DisplayName("an unlinked dedicated mailbox tells the owners MAILBOX_NOT_LINKED and still backs off")
    void mailboxNotLinkedNotifiesOwners() {
        EmailOwnerNotifier notifier = mock(EmailOwnerNotifier.class);
        poller = new EmailMailboxPoller(directory, processor, state, transport, scheduler, notifier, new SimpleMeterRegistry(), 50,
                Duration.ofMinutes(2));
        transport.failure = new MailboxException(MailboxException.Category.NOT_CONNECTED, "the mailbox is not linked", null);

        var report = poller.poll(ID);

        assertTrue(report.failed());
        verify(notifier).notifyOnce(eq(ID), any(), any(), eq(EmailOwnerNotifier.Reason.MAILBOX_NOT_LINKED), any());
        assertTrue(state.read(ID).orElseThrow().backoffUntil() != null, "the failure is still recorded and backed off");
    }

    @Test
    @DisplayName("an unlinked mailbox is backed off one poll interval at most, however often it failed, so a link is picked up at once")
    void mailboxNotLinkedDoesNotEscalate() {
        Instant past = Instant.now().minus(Duration.ofHours(2));
        state.recordFailure(ID, 6, past, "NOT_CONNECTED: the mailbox is not linked", past);
        transport.failure = new MailboxException(MailboxException.Category.NOT_CONNECTED, "the mailbox is not linked", null);
        int pollSeconds = EmailChannelSettings.from(EmailInboundProcessorTest.integration(Map.of()).getPlatformConfig()).pollSeconds();

        Instant before = Instant.now();
        assertTrue(poller.poll(ID).failed());

        var recorded = state.read(ID).orElseThrow();
        assertEquals(7, recorded.failures(), "still counted");
        assertFalse(recorded.backoffUntil().isAfter(Instant.now().plusSeconds(pollSeconds)),
                "backed off until " + recorded.backoffUntil() + ", more than one interval after " + before);
    }

    @Test
    @DisplayName("the first other failure after a streak of unlinked polls backs off one interval, not by the streak's length")
    void otherFailureAfterNotConnectedStartsOver() {
        Instant past = Instant.now().minus(Duration.ofHours(2));
        state.recordFailure(ID, 1_400, past, "NOT_CONNECTED: the mailbox is not linked", past);
        transport.failure = new MailboxException(MailboxException.Category.CONNECTION, "connection reset", null);
        int pollSeconds = EmailChannelSettings.from(EmailInboundProcessorTest.integration(Map.of()).getPlatformConfig()).pollSeconds();

        assertTrue(poller.poll(ID).failed());

        var recorded = state.read(ID).orElseThrow();
        assertEquals(1, recorded.failures());
        assertFalse(recorded.backoffUntil().isAfter(Instant.now().plusSeconds(pollSeconds)), "backed off until " + recorded.backoffUntil());
    }

    @Test
    @DisplayName("any other login failure does not claim the mailbox is unlinked")
    void otherFailureIsNotMailboxNotLinked() {
        EmailOwnerNotifier notifier = mock(EmailOwnerNotifier.class);
        poller = new EmailMailboxPoller(directory, processor, state, transport, scheduler, notifier, new SimpleMeterRegistry(), 50,
                Duration.ofMinutes(2));
        transport.failure = new MailboxException(MailboxException.Category.CREDENTIAL, "vault blip", null);

        poller.poll(ID);

        verify(notifier, never()).notifyOnce(any(), any(), any(), eq(EmailOwnerNotifier.Reason.MAILBOX_NOT_LINKED), any());
    }

    @Test
    @DisplayName("a connection failure is recorded and backs off; the next poll does not connect until it has passed")
    void backoff() {
        transport.failure = new MailboxException(MailboxException.Category.AUTHENTICATION, "login refused", null);

        var report = poller.poll(ID);

        assertTrue(report.failed());
        var recorded = state.read(ID).orElseThrow();
        assertEquals(1, recorded.failures());
        assertNotNull(recorded.backoffUntil());
        assertTrue(recorded.lastError().startsWith("AUTHENTICATION"));

        transport.failure = null;
        transport.opened = 0;
        assertFalse(poller.poll(ID).failed());
        assertEquals(0, transport.opened, "still backing off");
        assertEquals(Duration.ofSeconds(120), EmailMailboxPoller.backoff(60, 2));
        assertEquals(Duration.ofHours(1), EmailMailboxPoller.backoff(60, 30));
    }

    @Test
    @DisplayName("a refused IMAP login whose server reply echoes the password reaches neither the mailbox state nor the log")
    void refusedLoginDoesNotLeakServerText() {
        String password = "Hunter2-fake-imap-pw";
        transport.failure = ImapMailTransport.loginRefused("imap.example.com", "support-mailbox", "PLAIN LOGIN",
                new AuthenticationFailedException("[AUTHENTICATIONFAILED] LOGIN support@company.example " + password + " rejected"));

        List<String> logged = LogCaptureSupport.captureLogsOf(EmailMailboxPoller.class, () -> poller.poll(ID));

        String lastError = state.read(ID).orElseThrow().lastError();
        assertTrue(lastError.startsWith("AUTHENTICATION"), lastError);
        assertTrue(lastError.contains("[AUTHENTICATIONFAILED]"), "the response code survives for diagnosis: " + lastError);
        assertFalse(lastError.contains(password), "mailbox state: " + lastError);
        assertTrue(logged.stream().anyMatch(line -> line.contains("refused the login")), "the failure is logged: " + logged);
        assertTrue(logged.stream().noneMatch(line -> line.contains(password)), "log: " + logged);
    }

    @Test
    @DisplayName("a deleted integration removes its own schedule and touches no mailbox")
    void deletedIntegration() {
        when(directory.find(ID)).thenReturn(Optional.empty());
        poller.poll(ID);
        verify(scheduler).remove(ID);
        assertEquals(0, transport.opened);
        verify(processor, never()).process(any(), any(), any());
    }

    @Test
    @DisplayName("a configuration that no longer validates is not polled")
    void invalidConfiguration() {
        ChannelIntegrationConfiguration broken = EmailInboundProcessorTest.integration(Map.of("mode", "conversation"));
        when(directory.find(eq(ID))).thenReturn(Optional.of(new EmailIntegration(ID, broken, EmailChannelSettings.from(broken.getPlatformConfig()))));
        assertTrue(poller.poll(ID).failed());
        assertEquals(0, transport.opened);
    }

    private void initialise(long lastUid) {
        state.saveCursor(ID, "INBOX", 1, lastUid, Instant.now().minus(Duration.ofDays(1)), Instant.now());
    }

    final class FakeTransport implements MailTransport {
        long uidValidity = 1;
        long uidNext = 1;
        int opened;
        MailboxException failure;
        /** Listing what follows this UID fails; -1 for none. */
        long failListingAfter = -1;
        final List<EmailTestMail.Polled> messages = new ArrayList<>();
        /**
         * What findByMessageId answers per Message-ID: a FoundMessage or a
         * MailboxException.
         */
        final Map<String, Object> byMessageId = new HashMap<>();

        EmailTestMail.Polled add(long uid, Instant internalDate) {
            var polled = new EmailTestMail.Polled(uid, EmailTestMail.mail().bytes(), null, internalDate, false);
            messages.add(polled);
            return polled;
        }

        @Override
        public String id() {
            return "imap";
        }

        @Override
        public MailboxSession open(String integrationId, EmailChannelSettings settings) throws MailboxException {
            if (failure != null) {
                throw failure;
            }
            opened++;
            return new UidFolderSession() {
                @Override
                public long uidValidity() {
                    return uidValidity;
                }

                @Override
                public long uidNext() {
                    return uidNext;
                }

                @Override
                public List<MailboxMessage> messagesAfter(long lastUid, int max) throws MailboxException {
                    if (lastUid == failListingAfter) {
                        throw new MailboxException(MailboxException.Category.CONNECTION, "listing failed", null);
                    }
                    return messages.stream().filter(m -> m.uid() > lastUid).limit(max).map(m -> (MailboxMessage) m).toList();
                }

                @Override
                public Optional<FoundMessage> findByMessageId(String messageId, EmailChannelSettings s, long maxBytes) throws MailboxException {
                    Object answer = byMessageId.get(messageId);
                    if (answer instanceof MailboxException e) {
                        throw e;
                    }
                    return Optional.ofNullable((FoundMessage) answer);
                }

                @Override
                public Optional<FoundMessage> findByMessageId(String messageId, EmailChannelSettings s, long maxBytes, String preferredSourceRef,
                                                              String expectedSha256)
                        throws MailboxException {
                    events.add("find:" + messageId + ":" + preferredSourceRef + ":" + expectedSha256);
                    return findByMessageId(messageId, s, maxBytes);
                }

                @Override
                public MarkResult markProcessed(MailboxMessage message, EmailChannelSettings s) {
                    events.add("mark:" + message.uid());
                    return MarkResult.FLAGGED;
                }

                @Override
                public MarkResult markHeld(MailboxMessage message, EmailChannelSettings s) {
                    events.add("hold:" + message.uid());
                    return MarkResult.MOVED;
                }

                @Override
                public void close() {
                    // nothing to close
                }
            };
        }
    }

    @Test
    @DisplayName("a resubmission now over maxMessageBytes is refused as too large; the poll goes on and does not back off")
    void oversizedResubmission() {
        initialise(0);
        Instant now = Instant.now();
        var big = new LedgerEntry("row-big", ID, Kind.TRIGGER, Direction.IN, "<big@x.com>", "conv-1", "imap:INBOX:1:1", "in:big", "a@x.com",
                State.RECEIVED, 1, now, null, null, "resubmit", now, now, now.plus(Duration.ofDays(30)));
        var fits = new LedgerEntry("row-ok", ID, Kind.TRIGGER, Direction.IN, "<ok@x.com>", "conv-2", "imap:INBOX:1:2", "in:ok", "a@x.com",
                State.RECEIVED, 1, now, null, null, "resubmit", now, now, now.plus(Duration.ofDays(30)));
        when(processor.pendingResubmissions(eq(ID), any())).thenReturn(List.of(big, fits));
        transport.byMessageId.put("<big@x.com>", new MailboxException(MailboxException.Category.TOO_LARGE, "too large", null));
        transport.byMessageId.put("<ok@x.com>", new MailTransport.FoundMessage(EmailTestMail.mail().bytes(), now, "imap:INBOX:1:2"));

        var report = poller.poll(ID);

        assertFalse(report.failed(), report.message());
        assertEquals(0, state.read(ID).orElseThrow().failures(), "no back-off");
        verify(processor).resubmissionTooLarge(any(), eq(big), any());
        verify(processor, never()).resubmissionLost(any(), eq(big), any());
        verify(processor).process(any(), argThat(m -> m != null && "<ok@x.com>".equals(m.envelopeMessageId())), any());
    }

    @Test
    @DisplayName("an incomplete search is not proof the mail is gone: the row is not refused, the poll goes on without backing off")
    void incompleteSearchKeepsTheRow() {
        initialise(0);
        Instant now = Instant.now();
        var row = new LedgerEntry("row-inc", ID, Kind.TRIGGER, Direction.IN, "<inc@x.com>", "conv-1", "imap:INBOX:1:1", "in:inc", "a@x.com",
                State.RECEIVED, 1, now, null, null, "resubmit", now, now, now.plus(Duration.ofDays(30)));
        when(processor.pendingResubmissions(eq(ID), any())).thenReturn(List.of(row));
        transport.byMessageId.put("<inc@x.com>", new MailboxException(MailboxException.Category.INCOMPLETE, "budget", null));

        var report = poller.poll(ID);

        assertFalse(report.failed(), report.message());
        assertEquals(0, state.read(ID).orElseThrow().failures(), "no back-off");
        verify(processor).resubmissionPostponed(eq(row), any());
        verify(processor, never()).resubmissionLost(any(), eq(row), any());
        verify(processor, never()).process(any(), argThat(m -> m != null && "<inc@x.com>".equals(m.envelopeMessageId())), any());
    }

    @Test
    @DisplayName("an approved held mail is fetched again by what was approved: its hash, then where it was first seen")
    void resubmissionAsksForTheApprovedMail() {
        initialise(0);
        Instant now = Instant.now();
        String hash = "ab".repeat(32);
        var held = new LedgerEntry("row-held", ID, Kind.TRIGGER, Direction.IN, "<held@x.com>", "conv-1", "imap:INBOX:1:7", "in:held", "a@x.com",
                State.RECEIVED, 1, now, null, null, "email_gate:start_approved", now, now, now.plus(Duration.ofDays(30)),
                "email_gate:start_approved", hash);
        when(processor.pendingResubmissions(eq(ID), any())).thenReturn(List.of(held));
        transport.byMessageId.put("<held@x.com>", new MailTransport.FoundMessage(EmailTestMail.mail().bytes(), now, "imap:INBOX:1:7"));

        poller.poll(ID);

        assertTrue(events.contains("find:<held@x.com>:imap:INBOX:1:7:" + hash), events.toString());
    }

    @Test
    @DisplayName("held mail (v3 §7.2) is marked as held, never pins the cursor, and the batch gets one notice")
    void heldMailAdvancesTheCursor() {
        initialise(9);
        transport.add(10, Instant.now());
        transport.add(11, Instant.now());
        transport.add(12, Instant.now());
        dispositions.put(10L, Disposition.HELD);
        dispositions.put(11L, Disposition.HELD);

        var report = poller.poll(ID);

        assertEquals(List.of("ledger:10", "hold:10", "ledger:11", "hold:11", "ledger:12", "mark:12"), events);
        assertEquals(12, state.read(ID).orElseThrow().lastUid(), "the cursor passes held mail");
        verify(processor).notifyHeld(argThat(ctx -> ID.equals(ctx.integrationId())), any());
        assertTrue(report.message().contains("2 held"), report.message());
    }

    @Test
    @DisplayName("a released held mail is resubmitted only as the mail that was held: another mail with its Message-ID counts as lost")
    void releasedResubmissionChecksTheHash() {
        initialise(0);
        Instant now = Instant.now();
        byte[] held = EmailTestMail.mail().bytes();
        var released = new LedgerEntry("row-rel", ID, Kind.TRIGGER, Direction.IN, "<rel@x.com>", null, "imap:EDDI/Held:1:7", "in:rel", "a@x.com",
                State.RECEIVED, 0, now, null, null, "review_released", now, now, now.plus(Duration.ofDays(30)), null,
                new MailTransport.FoundMessage(held, now, "x").sha256(), null, "fail", "released:runOnce:unauthenticated");
        when(processor.pendingResubmissions(eq(ID), any())).thenReturn(List.of(released));
        transport.byMessageId.put("<rel@x.com>", new MailTransport.FoundMessage(EmailTestMail.mail().body("other").bytes(), now, "imap:INBOX:1:9"));

        poller.poll(ID);

        verify(processor).resubmissionLost(any(), eq(released), any());
        verify(processor, never()).process(any(), argThat(m -> m != null && "<rel@x.com>".equals(m.envelopeMessageId())), any());

        transport.byMessageId.put("<rel@x.com>", new MailTransport.FoundMessage(held, now, "imap:EDDI/Held:1:7"));
        poller.poll(ID);
        verify(processor).process(any(), argThat(m -> m != null && "<rel@x.com>".equals(m.envelopeMessageId())), any());
    }

    @Test
    @DisplayName("a handed-back mail runs only as itself: by its content or its place, never another mail with its Message-ID")
    void resubmissionChecksTheMail() {
        initialise(0);
        Instant now = Instant.now();
        byte[] own = EmailTestMail.mail().bytes();
        byte[] other = EmailTestMail.mail().body("other").bytes();
        var back = new LedgerEntry("row-own", ID, Kind.TRIGGER, Direction.IN, "sha256:key", "conv-1", "imap:INBOX:1:7", "in:own", "a@x.com",
                State.RECEIVED, 1, now, null, null, "resubmit", now, now, now.plus(Duration.ofDays(30))).ofMail("<own@x.com>",
                        new MailTransport.FoundMessage(own, now, "x").sha256());
        when(processor.pendingResubmissions(eq(ID), any())).thenReturn(List.of(back));

        transport.byMessageId.put("<own@x.com>", new MailTransport.FoundMessage(other, now, "imap:INBOX:1:9"));
        poller.poll(ID);
        verify(processor).resubmissionLost(any(), eq(back), any());
        verify(processor, never()).process(any(), argThat(m -> m != null && "<own@x.com>".equals(m.envelopeMessageId())), any());

        transport.byMessageId.put("<own@x.com>", new MailTransport.FoundMessage(own, now, "imap:Done:1:3"));
        poller.poll(ID);
        transport.byMessageId.put("<own@x.com>", new MailTransport.FoundMessage(other, now, "imap:INBOX:1:7"));
        poller.poll(ID);
        verify(processor, times(2)).process(any(), argThat(m -> m != null && "<own@x.com>".equals(m.envelopeMessageId())), any());
        verify(processor).resubmissionLost(any(), any(), any());
    }

    @Test
    @DisplayName("a handed-back mail that is held on resubmission is counted and announced")
    void resubmissionHeld() {
        initialise(0);
        Instant now = Instant.now();
        var back = new LedgerEntry("row-back", ID, Kind.TRIGGER, Direction.IN, "<back@x.com>", "conv-1", "imap:INBOX:1:8", "in:back", "a@x.com",
                State.RECEIVED, 1, now, null, null, "resubmit", now, now, now.plus(Duration.ofDays(30)));
        when(processor.pendingResubmissions(eq(ID), any())).thenReturn(List.of(back));
        transport.byMessageId.put("<back@x.com>", new MailTransport.FoundMessage(EmailTestMail.mail().bytes(), now, "imap:INBOX:1:8"));
        dispositions.put(-1L, Disposition.HELD); // a refetched message has no UID

        var report = poller.poll(ID);

        verify(processor).notifyHeld(argThat(ctx -> ID.equals(ctx.integrationId())), any());
        assertTrue(report.message().contains("1 held"), report.message());
    }

    @Test
    @DisplayName("the processor is never asked about mail without its integration context")
    void contextCarriesIntegration() {
        initialise(0);
        transport.add(1, Instant.now());
        poller.poll(ID);
        verify(processor).process(argThat(ctx -> ID.equals(ctx.integrationId())), any(), any());
        verify(scheduler, never()).remove(anyString());
    }
}
