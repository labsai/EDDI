/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email;

import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.engine.gdpr.GdprDeletionResult;
import ai.labs.eddi.engine.mail.MailAddress;
import ai.labs.eddi.engine.memory.ConversationPurgeService;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.gdpr.IGdprParticipant;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.mail.PlainTextMailRenderer;
import ai.labs.eddi.engine.mail.SystemMailer;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.security.ReservedPrincipals;
import ai.labs.eddi.engine.security.spaces.directory.DirectoryUser;
import ai.labs.eddi.engine.security.spaces.directory.IUserDirectoryStore;
import ai.labs.eddi.integrations.email.EmailIntegrationDirectory.EmailIntegration;
import ai.labs.eddi.integrations.email.ledger.EmailLedgerGdprParticipant;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Direction;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Kind;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerEntry;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.RecipientRole;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.ReplyRecipient;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.State;
import ai.labs.eddi.integrations.email.ledger.InMemoryEmailMailboxStateStore;
import ai.labs.eddi.integrations.email.ledger.InMemoryEmailMessageLedger;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EmailChannelPiecesTest {

    @Nested
    @DisplayName("sender patterns")
    class Patterns {
        @Test
        @DisplayName("exact address, a domain, its subdomains — and nothing more")
        void matching() {
            assertTrue(SenderPatterns.matchesAny("bob@supplier.com", List.of("Bob@Supplier.com")));
            assertTrue(SenderPatterns.matchesAny("bob@supplier.com", List.of("*@supplier.com")));
            assertFalse(SenderPatterns.matchesAny("bob@evil-supplier.com", List.of("*@supplier.com")));
            assertFalse(SenderPatterns.matchesAny("bob@sub.supplier.com", List.of("*@supplier.com")), "*@domain is that domain only");
            assertTrue(SenderPatterns.matchesAny("bob@sub.supplier.com", List.of("*@*.supplier.com")));
            assertFalse(SenderPatterns.matchesAny("bob@supplier.com", List.of("*@*.supplier.com")), "*@*.domain is subdomains only");
            assertFalse(SenderPatterns.matchesAny("bob@supplier.com", List.of("garbage")));
            assertFalse(SenderPatterns.matchesAny(null, List.of("*@supplier.com")));
        }
    }

    @Nested
    @DisplayName("identity")
    class Identity {
        @Test
        @DisplayName("namespaced, reserved, and only anonymous ids are memory-less")
        void identities() {
            String perSender = EmailUserIdentity.perSender("int1", "alice@x.com");
            assertEquals("email:int1:alice@x.com", perSender);
            assertEquals(Optional.of("alice@x.com"), EmailUserIdentity.addressOf(perSender));
            assertEquals(Optional.empty(), EmailUserIdentity.addressOf(EmailUserIdentity.integration("int1")));
            String anonymous = EmailUserIdentity.anonymous();
            assertTrue(anonymous.startsWith("email-anon:"));
            assertTrue(ReservedPrincipals.isReserved(perSender), "no signed-in user may carry it");
            assertTrue(ReservedPrincipals.isReserved(anonymous));
            assertTrue(ReservedPrincipals.hasNoPersistentMemory(anonymous));
            assertFalse(ReservedPrincipals.hasNoPersistentMemory(perSender));
            assertFalse(ReservedPrincipals.hasNoPersistentMemory("alice"));
        }

        @Test
        @DisplayName("a consulted agent's id is one-off, reserved, memory-less, and names its integration but no sender")
        void consultIdentity() {
            String first = EmailUserIdentity.consult("int1");
            String second = EmailUserIdentity.consult("int1");
            assertTrue(first.startsWith("email-consult:int1:"), first);
            assertNotEquals(first, second, "one-off");
            assertTrue(ReservedPrincipals.isReserved(first), "no signed-in user may carry it");
            assertTrue(ReservedPrincipals.hasNoPersistentMemory(first));
            assertTrue(EmailUserIdentity.isConsultIdentity(first));
            assertFalse(EmailUserIdentity.isEmailIdentity(first), "not a sender: no reply, no pause notice is ever addressed to it");
            assertTrue(EmailUserIdentity.originatesFromEmail(first));
            assertEquals(Optional.of("int1"), EmailUserIdentity.integrationIdOf(first));
            assertEquals(Optional.of("int1"), EmailUserIdentity.integrationIdOf("email:int1:alice@x.com"));
            assertEquals(Optional.of("int1"), EmailUserIdentity.integrationIdOf("email:int1"));
            assertEquals(Optional.empty(), EmailUserIdentity.integrationIdOf(EmailUserIdentity.anonymous()));
            assertEquals(Optional.empty(), EmailUserIdentity.addressOf(first));
            String keyed = EmailUserIdentity.consult("int1", "alice@x.com");
            assertEquals(keyed, EmailUserIdentity.consult("int1", "alice@x.com"), "an address keeps one consult identity per integration");
            assertNotEquals(keyed, EmailUserIdentity.consult("int2", "alice@x.com"));
            assertFalse(keyed.contains("alice"), "the address is hashed");
            assertTrue(ReservedPrincipals.hasNoPersistentMemory(keyed));
            assertTrue(EmailUserIdentity.originatesFromEmail("email-thread:int1:abc"));
            assertTrue(ReservedPrincipals.isReserved("email-thread:int1:abc"));
        }

        @Test
        @DisplayName("thread identities (email v2 plan §9.2): reserved, memory-less, bound to one integration and one thread")
        void threadIdentities() {
            String thread = EmailUserIdentity.thread("int1", "<root@x.com>");
            assertTrue(thread.startsWith("email-thread:int1:"));
            assertEquals(thread, EmailUserIdentity.thread("int1", "<root@x.com>"), "one per thread");
            assertNotEquals(thread, EmailUserIdentity.thread("int1", "<other@x.com>"));
            String own = EmailUserIdentity.threadForSender("int1", "<root@x.com>", "bob@x.com");
            assertNotEquals(thread, own, "a non-participant gets a conversation of their own");
            assertNotEquals(own, EmailUserIdentity.threadForSender("int1", "<root@x.com>", "carol@x.com"));
            assertTrue(ReservedPrincipals.isReserved(thread), "no signed-in user may carry it");
            assertTrue(ReservedPrincipals.hasNoPersistentMemory(thread), "colleagues read the answer: no long-term memory");
            assertTrue(ReservedPrincipals.hasNoPersistentMemory(own));
            assertTrue(EmailUserIdentity.isEmailIdentity(thread), "the GDPR cascade must not expand it again");
            assertTrue(EmailUserIdentity.isThreadIdentityOf(thread, "int1"));
            assertTrue(EmailUserIdentity.isThreadIdentityOf(own, "int1"));
            assertFalse(EmailUserIdentity.isThreadIdentityOf(thread, "int"), "another integration's id that starts the same way");
            assertFalse(EmailUserIdentity.isThreadIdentityOf(EmailUserIdentity.thread("int12", "<root@x.com>"), "int1"));
            assertFalse(EmailUserIdentity.isThreadIdentityOf("email-thread:int1:not-a-digest", "int1"));
            String answer = EmailUserIdentity.sendOut("int1", "<sent@x.com>");
            assertTrue(EmailUserIdentity.isSendOutIdentityOf(answer, "int1"));
            assertFalse(EmailUserIdentity.isSendOutIdentityOf(answer, "int"), "another integration's id that starts the same way");
            assertFalse(EmailUserIdentity.isSendOutIdentityOf(EmailUserIdentity.sendOut("int12", "<sent@x.com>"), "int1"));
            assertFalse(EmailUserIdentity.isSendOutIdentityOf(thread, "int1"));
            assertFalse(EmailUserIdentity.isThreadIdentityOf(answer, "int1"), "reply audience logic keeps treating it as no thread");
            assertFalse(EmailUserIdentity.isThreadIdentityOf(EmailUserIdentity.perSender("int1", "alice@x.com"), "int1"));
            assertEquals(Optional.empty(), EmailUserIdentity.addressOf(thread), "names no address");
        }
    }

    @Nested
    @DisplayName("routing helpers")
    class Routing {
        @Test
        @DisplayName("subject words are letters and digits, lower-cased")
        void words() {
            assertEquals(List.of("re", "urgent", "invoice", "4711"), EmailTargetRouting.subjectWords("Re: URGENT – invoice #4711!"));
        }
    }

    @Nested
    @DisplayName("poll schedule")
    class Schedule {
        @Test
        @DisplayName("a heartbeat every pollSeconds, armed, named and tagged for the fire fast-path")
        void build() {
            var settings = EmailChannelSettings.from(Map.of("mode", "trigger", "transport", "imap", "connection", "c", "host", "imap.x.com",
                    "address", "a@x.com", "pollSeconds", "120"));
            ScheduleConfiguration schedule = EmailPollScheduler.build("int1", settings);
            assertEquals("email-poll:int1", schedule.getName());
            assertEquals(ScheduleConfiguration.TriggerType.HEARTBEAT, schedule.getTriggerType());
            assertEquals(120L, schedule.getHeartbeatIntervalSeconds());
            assertTrue(schedule.getNextFire() != null && schedule.isEnabled());
            assertTrue(EmailPollSchedules.isEmailPollSchedule(schedule.getMetadata()));
            assertEquals("int1", EmailPollSchedules.integrationId(schedule.getMetadata()));
        }
    }

    @Nested
    @DisplayName("owner notices")
    class Notices {
        @Test
        @DisplayName("once per day and reason, cluster-wide; mailed only to the configured owners inside the domain policy")
        void notifyOnce() throws Exception {
            SystemMailer mailer = mock(SystemMailer.class);
            when(mailer.isEnabled()).thenReturn(true);
            when(mailer.from()).thenReturn(Optional.of(new MailAddress("eddi@contoso.com", "EDDI")));
            when(mailer.send(any(), anyList())).thenReturn(new SystemMailer.SendResult("250 OK"));
            var ledger = new InMemoryEmailMessageLedger();
            var notifier = new EmailOwnerNotifier(mailer, new InMemoryEmailMailboxStateStore(), ledger, new SimpleMeterRegistry(), Optional.empty(),
                    Duration.ofDays(30));
            var settings = EmailChannelSettings.from(Map.of("mode", "trigger", "transport", "imap", "connection", "c", "host", "imap.x.com",
                    "address", "invoices@contoso.com", "ownerNotifyAddresses", "ops@contoso.com,outsider@elsewhere.com"));
            // midday UTC, so now and now + 60s fall on the same UTC day whenever the test
            // runs
            Instant now = Instant.now().truncatedTo(ChronoUnit.DAYS).plus(Duration.ofHours(12));

            assertTrue(notifier.notifyOnce("int1", "Invoices", settings, EmailOwnerNotifier.Reason.BUDGET, now));
            assertFalse(notifier.notifyOnce("int1", "Invoices", settings, EmailOwnerNotifier.Reason.BUDGET, now.plusSeconds(60)));
            assertTrue(notifier.notifyOnce("int1", "Invoices", settings, EmailOwnerNotifier.Reason.THROTTLED, now));

            assertTrue(notifier.notifyOnce("int1", "Invoices", settings, EmailOwnerNotifier.Reason.FAILED, now));

            ArgumentCaptor<PlainTextMailRenderer.RenderedMail> sent = ArgumentCaptor.forClass(PlainTextMailRenderer.RenderedMail.class);
            verify(mailer, times(3)).send(sent.capture(), anyList());
            String text = new String(sent.getAllValues().get(2).mime(), StandardCharsets.UTF_8);
            assertTrue(text.contains("could not process a mail"), text);
            assertFalse(text.contains("stopped taking mail"), text);
            assertEquals(3, ledger.all().stream().filter(r -> r.kind() == Kind.NOTICE && r.state() == State.SENT).count());
            assertTrue(ledger.all().stream().allMatch(r -> "ops@contoso.com".equals(r.recipient())), "outside the sender's domain: not mailed");
        }

        @Test
        @DisplayName("the held-mail notice reports the stored deadline of the waiting rows, not the expiry setting now in force")
        void notifyHeldReportsStoredDeadline() throws Exception {
            SystemMailer mailer = mock(SystemMailer.class);
            when(mailer.isEnabled()).thenReturn(true);
            when(mailer.from()).thenReturn(Optional.of(new MailAddress("eddi@contoso.com", "EDDI")));
            when(mailer.send(any(), anyList())).thenReturn(new SystemMailer.SendResult("250 OK"));
            var notifier = new EmailOwnerNotifier(mailer, new InMemoryEmailMailboxStateStore(), new InMemoryEmailMessageLedger(),
                    new SimpleMeterRegistry(), Optional.empty(), Duration.ofDays(30));
            // Held under a 1-day setting; the setting in force now is the 7-day default.
            var settings = EmailChannelSettings.from(Map.of("mode", "trigger", "transport", "imap", "connection", "c", "host", "imap.x.com",
                    "address", "invoices@contoso.com", "ownerNotifyAddresses", "ops@contoso.com"));
            Instant now = Instant.parse("2026-11-22T14:10:00Z");
            Instant deadline = Instant.parse("2026-11-23T14:00:00Z");

            assertTrue(notifier.notifyHeld("int1", "Invoices", settings, 1, now.minusSeconds(5), deadline, now));

            ArgumentCaptor<PlainTextMailRenderer.RenderedMail> sent = ArgumentCaptor.forClass(PlainTextMailRenderer.RenderedMail.class);
            verify(mailer).send(sent.capture(), anyList());
            String text = new String(sent.getValue().mime(), StandardCharsets.UTF_8);
            assertTrue(text.contains("2026-11-23T14:00"), text);
            assertTrue(text.contains("1 is waiting for a decision"), "one held mail: singular - " + text);
            assertFalse(text.contains("7 day(s)"), text);
        }

        @Test
        @DisplayName("held mail (v3 §7.2): one notice per batch and hour, counts only - never a sender or a subject")
        void notifyHeld() throws Exception {
            SystemMailer mailer = mock(SystemMailer.class);
            when(mailer.isEnabled()).thenReturn(true);
            when(mailer.from()).thenReturn(Optional.of(new MailAddress("eddi@contoso.com", "EDDI")));
            when(mailer.send(any(), anyList())).thenReturn(new SystemMailer.SendResult("250 OK"));
            var ledger = new InMemoryEmailMessageLedger();
            var notifier = new EmailOwnerNotifier(mailer, new InMemoryEmailMailboxStateStore(), ledger, new SimpleMeterRegistry(), Optional.empty(),
                    Duration.ofDays(30));
            var settings = EmailChannelSettings.from(Map.of("mode", "trigger", "transport", "imap", "connection", "c", "host", "imap.x.com",
                    "address", "invoices@contoso.com", "ownerNotifyAddresses", "ops@contoso.com"));
            Instant now = Instant.parse("2026-11-22T14:10:00Z");
            // 14:10 notice; a mail held at 14:20 waits for a poll in the 15:00 hour.

            assertTrue(notifier.notifyHeld("int1", "Invoices", settings, 3, now.minusSeconds(5), now));
            assertFalse(notifier.notifyHeld("int1", "Invoices", settings, 3, now.minusSeconds(5), now.plusSeconds(60)), "nothing new: nothing");
            assertFalse(notifier.notifyHeld("int1", "Invoices", settings, 4, now.plusSeconds(600), now.plusSeconds(600)),
                    "held after this hour's notice: not in the same hour");
            assertTrue(notifier.notifyHeld("int1", "Invoices", settings, 4, now.plusSeconds(600), now.plusSeconds(3000)),
                    "but on the next hour's poll, although that poll held nothing");
            assertFalse(notifier.notifyHeld("int1", "Invoices", settings, 4, now.plusSeconds(600), now.plusSeconds(7000)), "announced once");
            assertTrue(notifier.notifyOnce("int1", "Invoices", settings, EmailOwnerNotifier.Reason.BUDGET, now), "daily notices are unaffected");

            ArgumentCaptor<PlainTextMailRenderer.RenderedMail> sent = ArgumentCaptor.forClass(PlainTextMailRenderer.RenderedMail.class);
            verify(mailer, times(3)).send(sent.capture(), anyList());
            String text = new String(sent.getAllValues().get(0).mime(), StandardCharsets.UTF_8);
            assertTrue(text.contains("3 are waiting"), text);
            assertTrue(text.contains("7 day(s)"), text);
            assertEquals(3, ledger.all().stream().filter(r -> r.kind() == Kind.NOTICE).count());
            assertEquals("12 hour(s)", EmailOwnerNotifier.describe(Duration.ofHours(12)));
        }
        @Test
        @DisplayName("held mail: skipped hours keep the last notice's time, and one owner written in two cases is mailed once")
        void notifyHeldWatermarkAndOwnerDedup() throws Exception {
            SystemMailer mailer = mock(SystemMailer.class);
            when(mailer.isEnabled()).thenReturn(true);
            when(mailer.from()).thenReturn(Optional.of(new MailAddress("eddi@contoso.com", "EDDI")));
            when(mailer.send(any(), anyList())).thenReturn(new SystemMailer.SendResult("250 OK"));
            var notifier = new EmailOwnerNotifier(mailer, new InMemoryEmailMailboxStateStore(), new InMemoryEmailMessageLedger(),
                    new SimpleMeterRegistry(), Optional.empty(), Duration.ofDays(30));
            var settings = EmailChannelSettings.from(Map.of("mode", "trigger", "transport", "imap", "connection", "c", "host", "imap.x.com",
                    "address", "invoices@contoso.com", "ownerNotifyAddresses", "Ops@contoso.com,ops@contoso.com"));
            Instant now = Instant.parse("2026-11-22T10:10:00Z");
            Instant held = now.minusSeconds(5);

            assertTrue(notifier.notifyHeld("int1", "Invoices", settings, 1, held, now));
            assertFalse(notifier.notifyHeld("int1", "Invoices", settings, 1, held, now.plus(Duration.ofHours(1))));
            assertFalse(notifier.notifyHeld("int1", "Invoices", settings, 1, held, now.plus(Duration.ofHours(2))),
                    "unchanged held mail is not announced again");

            verify(mailer, times(1)).send(any(), anyList());
        }

        @Test
        @DisplayName("an unconfirmed send-out: the notice says the mail may have gone out and that mail keeps being processed")
        void unconfirmedSendOut() throws Exception {
            SystemMailer mailer = mock(SystemMailer.class);
            when(mailer.isEnabled()).thenReturn(true);
            when(mailer.from()).thenReturn(Optional.of(new MailAddress("eddi@contoso.com", "EDDI")));
            when(mailer.send(any(), anyList())).thenReturn(new SystemMailer.SendResult("250 OK"));
            var notifier = new EmailOwnerNotifier(mailer, new InMemoryEmailMailboxStateStore(), new InMemoryEmailMessageLedger(),
                    new SimpleMeterRegistry(), Optional.empty(), Duration.ofDays(30));
            var settings = EmailChannelSettings.from(Map.of("mode", "trigger", "transport", "imap", "connection", "c", "host", "imap.x.com",
                    "address", "invoices@contoso.com", "ownerNotifyAddresses", "ops@contoso.com"));

            assertTrue(notifier.notifyOnce("int1", "Invoices", settings, EmailOwnerNotifier.Reason.SENDOUT_UNCONFIRMED, Instant.now()));

            ArgumentCaptor<PlainTextMailRenderer.RenderedMail> sent = ArgumentCaptor.forClass(PlainTextMailRenderer.RenderedMail.class);
            verify(mailer, times(1)).send(sent.capture(), anyList());
            String text = new String(sent.getValue().mime(), StandardCharsets.UTF_8).replaceAll("=?\\R", " ");
            assertTrue(text.contains("send-out unconfirmed"), text);
            assertTrue(text.contains("Mail keeps being processed"), text);
        }

        @Test
        @DisplayName("without a system mailer the notice is a log line only")
        void noMailer() throws Exception {
            SystemMailer mailer = mock(SystemMailer.class);
            when(mailer.from()).thenReturn(Optional.empty());
            var notifier = new EmailOwnerNotifier(mailer, new InMemoryEmailMailboxStateStore(), new InMemoryEmailMessageLedger(),
                    new SimpleMeterRegistry(), Optional.empty(), Duration.ofDays(30));
            var settings = EmailChannelSettings.from(Map.of("ownerNotifyAddresses", "ops@contoso.com"));

            assertTrue(notifier.notifyOnce("int1", "Invoices", settings, EmailOwnerNotifier.Reason.QUOTA, Instant.now()));
            verify(mailer, never()).send(any(), anyList());
        }
    }

    @Nested
    @DisplayName("GDPR")
    class Gdpr {
        @Test
        @DisplayName("an address is erased under every email identity it has — current integrations and those its inbound rows name")
        @SuppressWarnings("unchecked")
        void eraseByAddress() throws Exception {
            GdprComplianceService service = mock(GdprComplianceService.class);
            GdprDeletionResult result = mock(GdprDeletionResult.class);
            when(result.failedSteps()).thenReturn(List.of());
            when(result.conversationsDeleted()).thenReturn(2L);
            when(service.deleteUserData(anyString())).thenReturn(result);
            Instance<GdprComplianceService> instance = mock(Instance.class);
            when(instance.isResolvable()).thenReturn(true);
            when(instance.get()).thenReturn(service);
            EmailIntegrationDirectory directory = mock(EmailIntegrationDirectory.class);
            var configuration = EmailInboundProcessorTest.integration(Map.of());
            when(directory.scan()).thenReturn(
                    List.of(new EmailIntegration("current", configuration, EmailChannelSettings.from(configuration.getPlatformConfig()))));
            var ledger = new InMemoryEmailMessageLedger();
            Instant now = Instant.now();
            ledger.insertIfAbsent(new LedgerEntry("r1", "deleted-since", Kind.TRIGGER, Direction.IN, "<m@x.com>", null, null, "in:1", "alice@x.com",
                    State.DONE, 1, null, null, null, null, now, now, now.plus(Duration.ofDays(30))));
            IUserDirectoryStore users = mock(IUserDirectoryStore.class);
            when(users.find(anyString())).thenReturn(Optional.empty());
            Instance<IUserDirectoryStore> usersInstance = mock(Instance.class);
            when(usersInstance.isResolvable()).thenReturn(true);
            when(usersInstance.get()).thenReturn(users);
            var participant = new EmailIdentityGdprParticipant(instance, directory, ledger, new EmailLedgerGdprParticipant(ledger, usersInstance));

            String consultedCurrent = EmailUserIdentity.consult("current", "alice@x.com");
            String consultedDeleted = EmailUserIdentity.consult("deleted-since", "alice@x.com");
            assertEquals(Set.of("email:current:alice@x.com", consultedCurrent, "email:deleted-since:alice@x.com", consultedDeleted),
                    participant.emailUserIdsOf("Alice@X.com"), "the conversations of the agents her mail consulted too");
            String spelled = "\"a\\lice\"@x.com";
            assertTrue(
                    participant.emailUserIdsOf(spelled).containsAll(Set.of("email:current:" + spelled, EmailUserIdentity.consult("current", spelled),
                            "email:current:\"alice\"@x.com", "email:current:alice@x.com")),
                    "and the spelling the request uses");
            var quotedRows = new InMemoryEmailMessageLedger();
            quotedRows.insertIfAbsent(new LedgerEntry("r2", "earlier", Kind.TRIGGER, Direction.IN, "<q@x.com>", null, null, "in:2",
                    "\"alice\"@x.com", State.DONE, 1, null, null, null, null, now, now, now.plus(Duration.ofDays(30))));
            assertTrue(new EmailIdentityGdprParticipant(instance, directory, quotedRows, new EmailLedgerGdprParticipant(quotedRows, usersInstance))
                    .emailUserIdsOf("alice@x.com").contains("email:earlier:\"alice\"@x.com"), "and one mail came in under");
            assertEquals(8, participant.erase("alice@x.com"));
            verify(service).deleteUserData(consultedCurrent);
            verify(service).deleteUserData(consultedDeleted);
            assertTrue(participant.emailUserIdsOf(consultedCurrent).isEmpty(), "a consult identity is not expanded");
            verify(service).deleteUserData("email:current:alice@x.com");
            verify(service).deleteUserData("email:deleted-since:alice@x.com");
            assertTrue(participant.emailUserIdsOf("email:current:alice@x.com").isEmpty(), "an email identity is not expanded again");
            assertTrue(participant.emailUserIdsOf("alice").isEmpty());

            when(result.outstanding()).thenReturn(List.of("vectors of a knowledge base"));
            assertEquals(List.of("vectors of a knowledge base"), participant.eraseReporting("alice@x.com").outstanding(),
                    "what a nested erasure still owes, once");

            when(result.failedSteps()).thenReturn(List.of("conversations"));
            var partly = assertThrows(IGdprParticipant.PartlyErasedException.class, () -> participant.eraseReporting("alice@x.com"),
                    "an incomplete nested erasure is reported");
            assertEquals(List.of("vectors of a knowledge base"), partly.outstanding(), "and what is owed with it");

            // One identity's erasure throws: the others are erased all the same.
            when(result.failedSteps()).thenReturn(List.of());
            doThrow(new IllegalStateException("down")).when(service).deleteUserData("email:current:alice@x.com");
            clearInvocations(service);
            partly = assertThrows(IGdprParticipant.PartlyErasedException.class, () -> participant.eraseReporting("alice@x.com"));
            assertEquals(List.of("vectors of a knowledge base"), partly.outstanding());
            verify(service, times(4)).deleteUserData(anyString());
        }

        @Test
        @DisplayName("an account named after an address it is not verified for reaches none of that address's email identities")
        @SuppressWarnings("unchecked")
        void accountNamedAfterAnAddressIsNotExpanded() throws Exception {
            GdprComplianceService service = mock(GdprComplianceService.class);
            Instance<GdprComplianceService> instance = mock(Instance.class);
            when(instance.isResolvable()).thenReturn(true);
            when(instance.get()).thenReturn(service);
            EmailIntegrationDirectory directory = mock(EmailIntegrationDirectory.class);
            var configuration = EmailInboundProcessorTest.integration(Map.of());
            when(directory.scan()).thenReturn(
                    List.of(new EmailIntegration("current", configuration, EmailChannelSettings.from(configuration.getPlatformConfig()))));
            var ledger = new InMemoryEmailMessageLedger();
            IUserDirectoryStore users = mock(IUserDirectoryStore.class);
            Instant now = Instant.now();
            // mallory signed in under the username alice@x.com; the IdP verified nothing
            when(users.find("alice@x.com"))
                    .thenReturn(Optional.of(new DirectoryUser("alice@x.com", "sub-m", "alice@x.com", null, false, "Mallory", List.of(), now, now)));
            // bob's account id is his address, and the IdP verified it
            when(users.find("bob@x.com"))
                    .thenReturn(Optional.of(new DirectoryUser("bob@x.com", "sub-b", "bob@x.com", "Bob@X.com", true, "Bob", List.of(), now, now)));
            Instance<IUserDirectoryStore> usersInstance = mock(Instance.class);
            when(usersInstance.isResolvable()).thenReturn(true);
            when(usersInstance.get()).thenReturn(users);
            var participant = new EmailIdentityGdprParticipant(instance, directory, ledger, new EmailLedgerGdprParticipant(ledger, usersInstance));

            assertTrue(participant.emailUserIdsOf("alice@x.com").isEmpty());
            assertEquals(0, participant.erase("alice@x.com"));
            assertEquals(null, participant.export("alice@x.com"));
            verify(service, never()).deleteUserData(anyString());
            verify(service, never()).exportUserData(anyString());
            assertEquals(Set.of("email:current:bob@x.com", EmailUserIdentity.consult("current", "bob@x.com")),
                    participant.emailUserIdsOf("bob@x.com"));
        }

        @Test
        @DisplayName("thread conversations (email v2 plan §9.5) are reached through the ledger, only when they run as that integration's thread")
        @SuppressWarnings("unchecked")
        void threadConversations() throws Exception {
            GdprComplianceService service = mock(GdprComplianceService.class);
            Instance<GdprComplianceService> instance = mock(Instance.class);
            when(instance.isResolvable()).thenReturn(true);
            when(instance.get()).thenReturn(service);
            EmailIntegrationDirectory directory = mock(EmailIntegrationDirectory.class);
            when(directory.scan()).thenReturn(List.of());
            var ledger = new InMemoryEmailMessageLedger();
            Instant now = Instant.now();
            String started = EmailUserIdentity.thread("int1", "<root@x.com>");
            String copied = EmailUserIdentity.thread("int1", "<other@x.com>");
            // Alice started one thread conversation...
            ledger.insertIfAbsent(new LedgerEntry("in-1", "int1", Kind.TRIGGER, Direction.IN, "<m1@x.com>", "conv-started", null, "in:1",
                    "alice@x.com", State.DONE, 1, null, null, null, null, now, now, now.plus(Duration.ofDays(30))));
            // ...was copied on a reply in another...
            LedgerEntry reply = new LedgerEntry("out-1", "int1", Kind.REPLY, Direction.OUT, "<eddi.1@x.com>", "conv-copied", "in-9|reply|1",
                    "reply:1",
                    "bob@x.com", State.SENT, 1, null, null, null, null, now, now, now.plus(Duration.ofDays(30)));
            ledger.insertIfAbsent(reply);
            ledger.addReplyRecipients(List.of(
                    new ReplyRecipient("out-1", "int1", "conv-copied", "bob@x.com", RecipientRole.TO, now, now.plus(Duration.ofDays(30))),
                    new ReplyRecipient("out-1", "int1", "conv-copied", "alice@x.com", RecipientRole.CC, now, now.plus(Duration.ofDays(30)))));
            // ...and her rows also point at a per-sender conversation and at another
            // integration's thread, which must not be reached this way.
            ledger.insertIfAbsent(new LedgerEntry("in-2", "int1", Kind.TRIGGER, Direction.IN, "<m2@x.com>", "conv-personal", null, "in:2",
                    "alice@x.com", State.DONE, 1, null, null, null, null, now, now, now.plus(Duration.ofDays(30))));
            ledger.insertIfAbsent(new LedgerEntry("in-3", "int1", Kind.TRIGGER, Direction.IN, "<m3@x.com>", "conv-foreign", null, "in:3",
                    "alice@x.com", State.DONE, 1, null, null, null, null, now, now, now.plus(Duration.ofDays(30))));
            IConversationMemoryStore store = mock(IConversationMemoryStore.class);
            Map<String, String> owners = Map.of("conv-started", started, "conv-copied", copied, "conv-personal",
                    EmailUserIdentity.perSender("int1", "carol@x.com"), "conv-foreign", EmailUserIdentity.thread("int2", "<root@x.com>"));
            when(store.loadConversationMemorySnapshot(anyString())).thenAnswer(invocation -> {
                var snapshot = new ConversationMemorySnapshot();
                snapshot.setUserId(owners.get((String) invocation.getArgument(0)));
                return snapshot;
            });
            Instance<IConversationMemoryStore> stores = instanceOf(store);
            ConversationPurgeService purge = mock(ConversationPurgeService.class);
            IConversationService conversationService = mock(IConversationService.class);
            // The shared conversation Alice started: her mail, EDDI's reply, then Bob's
            // mail and its reply, which she was not sent.
            var shared = new SimpleConversationMemorySnapshot();
            shared.getConversationOutputs().add(step("Alice asks about 4711", "<m1@x.com>", "Ships Monday."));
            shared.getConversationOutputs().add(step("Bob asks about his salary", "<bob@x.com>", "Bob, your raise is approved."));
            when(conversationService.readConversation(eq("conv-started"), any(), any(), anyList())).thenReturn(shared);
            when(conversationService.readConversation(eq("conv-copied"), any(), any(), anyList())).thenReturn(new SimpleConversationMemorySnapshot());
            ledger.insertIfAbsent(new LedgerEntry("out-a", "int1", Kind.REPLY, Direction.OUT, "<eddi.a@x.com>", "conv-started", "in-1|reply|0",
                    "reply:a", "alice@x.com", State.SENT, 1, null, null, null, null, now, now, now.plus(Duration.ofDays(30))));
            ledger.insertIfAbsent(new LedgerEntry("out-b", "int1", Kind.REPLY, Direction.OUT, "<eddi.b@x.com>", "conv-started", "in-b|reply|1",
                    "reply:b", "bob@x.com", State.SENT, 1, null, null, null, null, now, now, now.plus(Duration.ofDays(30))));
            AuditLedgerService audit = mock(AuditLedgerService.class);
            when(audit.isEnabled()).thenReturn(true);
            var participant = new EmailIdentityGdprParticipant(instance, directory, ledger, new EmailLedgerGdprParticipant(ledger, null, stores),
                    stores, instanceOf(purge),
                    instanceOf(conversationService),
                    instanceOf(audit));

            assertEquals(Set.of("email:int1:alice@x.com", EmailUserIdentity.consult("int1", "alice@x.com")),
                    participant.emailUserIdsOf("alice@x.com"),
                    "the sender's own and consulted-agent identities, never the shared thread identity");
            assertEquals(Map.of("conv-started", "int1", "conv-copied", "int1"), participant.threadConversationsOf("alice@x.com"));

            @SuppressWarnings("unchecked")
            var export = (Map<String, Object>) participant.export("alice@x.com");
            String exported = export.get("threadConversations").toString();
            assertTrue(exported.contains("Alice asks about 4711") && exported.contains("Ships Monday."), exported);
            assertFalse(exported.contains("salary") || exported.contains("raise"), "nothing anyone else wrote or was told (Art. 15(4))");
            verify(service, never()).exportUserData(started);

            participant.erase("alice@x.com");
            verify(purge).purge("conv-started");
            verify(purge).purge("conv-copied");
            verify(purge, never()).purge("conv-personal");
            verify(purge, never()).purge("conv-foreign");
            verify(service, never()).deleteUserData(started);
            verify(service, never()).deleteUserData(copied);
            verify(audit, times(2)).submit(any());
        }

        @Test
        @DisplayName("a failed thread-conversation erasure keeps the ledger rows, so the retry still reaches the conversation")
        @SuppressWarnings("unchecked")
        void failedErasureKeepsItsPointers() throws Exception {
            GdprComplianceService service = mock(GdprComplianceService.class);
            Instance<GdprComplianceService> instance = instanceOf(service);
            EmailIntegrationDirectory directory = mock(EmailIntegrationDirectory.class);
            when(directory.scan()).thenReturn(List.of());
            var ledger = new InMemoryEmailMessageLedger();
            Instant now = Instant.now();
            ledger.insertIfAbsent(new LedgerEntry("in-1", "int1", Kind.TRIGGER, Direction.IN, "<m1@x.com>", "conv-t", null, "in:1", "alice@x.com",
                    State.DONE, 1, null, null, null, null, now, now, now.plus(Duration.ofDays(30))));
            IConversationMemoryStore store = mock(IConversationMemoryStore.class);
            var snapshot = new ConversationMemorySnapshot();
            snapshot.setUserId(EmailUserIdentity.thread("int1", "<m1@x.com>"));
            when(store.loadConversationMemorySnapshot("conv-t")).thenReturn(snapshot);
            ConversationPurgeService purge = mock(ConversationPurgeService.class);
            doThrow(new IResourceStore.ResourceStoreException("db down")).when(purge).purge("conv-t");
            var rows = new EmailLedgerGdprParticipant(ledger, null, instanceOf(store));
            var identities = new EmailIdentityGdprParticipant(instance, directory, ledger, rows, instanceOf(store), instanceOf(purge), null, null);

            assertThrows(IllegalStateException.class, () -> identities.erase("alice@x.com"));
            assertThrows(IllegalStateException.class, () -> rows.erase("alice@x.com"), "the ledger step holds while the conversation is there");
            assertEquals(1, ledger.findByRecipient("alice@x.com").size());

            // The retry: the conversation store is back.
            doNothing().when(purge).purge("conv-t");
            identities.erase("alice@x.com");
            verify(purge, times(2)).purge("conv-t");
            doThrow(new IResourceStore.ResourceNotFoundException("gone")).when(store).loadConversationMemorySnapshot("conv-t");
            assertEquals(1, rows.erase("alice@x.com"), "once it is gone the rows go too");
        }

        @Test
        @DisplayName("an erasure purges the shared thread conversations before the nested erasures, whose ledger step refuses while one exists")
        void purgesThreadConversationsFirst() throws Exception {
            GdprComplianceService service = mock(GdprComplianceService.class);
            EmailIntegrationDirectory directory = mock(EmailIntegrationDirectory.class);
            when(directory.scan()).thenReturn(List.of());
            var ledger = new InMemoryEmailMessageLedger();
            Instant now = Instant.now();
            ledger.insertIfAbsent(new LedgerEntry("in-1", "int1", Kind.TRIGGER, Direction.IN, "<m1@x.com>", "conv-t", null, "in:1", "alice@x.com",
                    State.DONE, 1, null, null, null, null, now, now, now.plus(Duration.ofDays(30))));
            IConversationMemoryStore store = mock(IConversationMemoryStore.class);
            var snapshot = new ConversationMemorySnapshot();
            snapshot.setUserId(EmailUserIdentity.thread("int1", "<m1@x.com>"));
            when(store.loadConversationMemorySnapshot("conv-t")).thenReturn(snapshot);
            ConversationPurgeService purge = mock(ConversationPurgeService.class);
            var rows = new EmailLedgerGdprParticipant(ledger, null, instanceOf(store));
            var identities = new EmailIdentityGdprParticipant(instanceOf(service), directory, ledger, rows, instanceOf(store), instanceOf(purge),
                    null,
                    null);

            identities.erase("alice@x.com");

            var order = inOrder(purge, service);
            order.verify(purge).purge("conv-t");
            order.verify(service).deleteUserData("email:int1:alice@x.com");
        }

        @Test
        @DisplayName("a send-out answer's conversation is reached through the ledger, only as that integration's own send-out identity")
        void sendOutAnswerConversations() throws Exception {
            EmailIntegrationDirectory directory = mock(EmailIntegrationDirectory.class);
            var ledger = new InMemoryEmailMessageLedger();
            Instant now = Instant.now();
            ledger.insertIfAbsent(new LedgerEntry("in-1", "int1", Kind.TRIGGER, Direction.IN, "<a1@x.com>", "conv-answer", null, "in:1",
                    "jane@x.com", State.DONE, 1, null, null, null, null, now, now, now.plus(Duration.ofDays(30))));
            ledger.insertIfAbsent(new LedgerEntry("in-2", "int1", Kind.TRIGGER, Direction.IN, "<a2@x.com>", "conv-other", null, "in:2",
                    "jane@x.com", State.DONE, 1, null, null, null, null, now, now, now.plus(Duration.ofDays(30))));
            IConversationMemoryStore store = mock(IConversationMemoryStore.class);
            var answer = new ConversationMemorySnapshot();
            answer.setUserId(EmailUserIdentity.sendOut("int1", "<sent@x.com>"));
            when(store.loadConversationMemorySnapshot("conv-answer")).thenReturn(answer);
            var other = new ConversationMemorySnapshot();
            other.setUserId(EmailUserIdentity.sendOut("int2", "<sent@x.com>"));
            when(store.loadConversationMemorySnapshot("conv-other")).thenReturn(other);
            GdprComplianceService service = mock(GdprComplianceService.class);
            var participant = new EmailIdentityGdprParticipant(instanceOf(service), directory, ledger,
                    new EmailLedgerGdprParticipant(ledger, null, instanceOf(store)), instanceOf(store), null, null, null);

            assertEquals(Map.of("conv-answer", "int1"), participant.threadConversationsOf("jane@x.com"),
                    "another integration's send-out identity is not this address's conversation");
        }

        @Test
        @DisplayName("a directory principal reaches the thread conversations of its verified address, as the ledger step does")
        void directoryPrincipalReachesItsAddressThreads() throws Exception {
            EmailIntegrationDirectory directory = mock(EmailIntegrationDirectory.class);
            var ledger = new InMemoryEmailMessageLedger();
            Instant now = Instant.now();
            ledger.insertIfAbsent(new LedgerEntry("in-1", "int1", Kind.TRIGGER, Direction.IN, "<m1@x.com>", "conv-t", null, "in:1", "alice@x.com",
                    State.DONE, 1, null, null, null, null, now, now, now.plus(Duration.ofDays(30))));
            IConversationMemoryStore store = mock(IConversationMemoryStore.class);
            var snapshot = new ConversationMemorySnapshot();
            snapshot.setUserId(EmailUserIdentity.thread("int1", "<m1@x.com>"));
            when(store.loadConversationMemorySnapshot("conv-t")).thenReturn(snapshot);
            IUserDirectoryStore users = mock(IUserDirectoryStore.class);
            when(users.find("carol"))
                    .thenReturn(Optional.of(new DirectoryUser("carol", "sub-c", "carol", "Alice@X.com", true, "Carol", List.of(), now, now)));
            when(users.find("mallory"))
                    .thenReturn(Optional.of(new DirectoryUser("mallory", "sub-m", "mallory", "alice@x.com", false, "M", List.of(), now, now)));
            Instance<IUserDirectoryStore> usersInstance = instanceOf(users);
            var participant = new EmailIdentityGdprParticipant(instanceOf(mock(GdprComplianceService.class)), directory, ledger,
                    new EmailLedgerGdprParticipant(ledger, usersInstance, instanceOf(store)), instanceOf(store), null, null, null);

            assertEquals(Map.of("conv-t", "int1"), participant.threadConversationsOf("carol"));
            assertTrue(participant.threadConversationsOf("mallory").isEmpty(), "an unverified directory address reaches nothing");
        }

        @Test
        @DisplayName("export: a Cc keeps the reply after a bounce of its To, the bounced To does not, and a rewritten step is not mistaken for the reply")
        void exportsDeliveredCopiesOnly() throws Exception {
            EmailIntegrationDirectory directory = mock(EmailIntegrationDirectory.class);
            var ledger = new InMemoryEmailMessageLedger();
            Instant now = Instant.now();
            Instant later = now.plus(Duration.ofDays(30));
            ledger.insertIfAbsent(new LedgerEntry("in-1", "int1", Kind.TRIGGER, Direction.IN, "<m1@x.com>", "conv-t", null, "in:1", "alice@x.com",
                    State.DONE, 1, null, null, null, null, now, now, later));
            ledger.insertIfAbsent(new LedgerEntry("in-2", "int1", Kind.TRIGGER, Direction.IN, "<m2@x.com>", "conv-t", null, "in:2", "alice@x.com",
                    State.DONE, 1, null, null, null, null, now, now, later));
            // Alice's To bounced, so the whole row is FAILED; the relay had accepted it for
            // Bob.
            ledger.insertIfAbsent(new LedgerEntry("out-1", "int1", Kind.REPLY, Direction.OUT, "<eddi.1@x.com>", "conv-t", "in-1|reply|0", "reply:1",
                    "alice@x.com", State.FAILED, 1, null, null, null, "BOUNCED: 5.1.1", now, now, later));
            // Sent, but the history was rewritten since: step 1 no longer holds mail m2.
            ledger.insertIfAbsent(new LedgerEntry("out-2", "int1", Kind.REPLY, Direction.OUT, "<eddi.2@x.com>", "conv-t", "in-2|reply|1", "reply:2",
                    "alice@x.com", State.SENT, 1, null, null, null, null, now, now, later));
            // A reply that never went out.
            ledger.insertIfAbsent(new LedgerEntry("out-3", "int1", Kind.REPLY, Direction.OUT, "<eddi.3@x.com>", "conv-t", "in-1|reply|0", "reply:3",
                    "alice@x.com", State.FAILED, 1, null, null, null, "RENDER: nope", now, now, later));
            ledger.addReplyRecipients(List.of(new ReplyRecipient("out-1", "int1", "conv-t", "alice@x.com", RecipientRole.TO, now, later),
                    new ReplyRecipient("out-1", "int1", "conv-t", "bob@x.com", RecipientRole.CC, now, later),
                    new ReplyRecipient("out-2", "int1", "conv-t", "bob@x.com", RecipientRole.CC, now, later),
                    new ReplyRecipient("out-3", "int1", "conv-t", "bob@x.com", RecipientRole.CC, now, later)));
            IConversationMemoryStore store = mock(IConversationMemoryStore.class);
            var memory = new ConversationMemorySnapshot();
            memory.setUserId(EmailUserIdentity.thread("int1", "<m1@x.com>"));
            when(store.loadConversationMemorySnapshot("conv-t")).thenReturn(memory);
            IConversationService conversationService = mock(IConversationService.class);
            var shared = new SimpleConversationMemorySnapshot();
            shared.getConversationOutputs().add(step("Alice asks", "<m1@x.com>", "Ships Monday."));
            // The history was rewritten: the output at index 1 now belongs to another mail.
            shared.getConversationOutputs().add(step("Dave asks", "<dave@x.com>", "Dave, your secret."));
            when(conversationService.readConversation(eq("conv-t"), any(), any(), anyList())).thenReturn(shared);
            var participant = new EmailIdentityGdprParticipant(instanceOf(mock(GdprComplianceService.class)), directory, ledger,
                    new EmailLedgerGdprParticipant(ledger, null, instanceOf(store)), instanceOf(store), null, instanceOf(conversationService), null);

            @SuppressWarnings("unchecked")
            var bob = (Map<String, Object>) participant.export("bob@x.com");
            String bobExport = String.valueOf(bob.get("threadConversations"));
            assertTrue(bobExport.contains("Ships Monday."), bobExport);
            assertFalse(bobExport.contains("secret"), "a step that no longer holds the answered mail is not exported");
            assertEquals(1, bobExport.split("Ships Monday\\.", -1).length - 1, "only the delivered reply, once: " + bobExport);

            @SuppressWarnings("unchecked")
            var alice = (Map<String, Object>) participant.export("alice@x.com");
            assertFalse(String.valueOf(alice.get("threadConversations")).contains("Ships Monday."), "the bounced To was never delivered it");
        }

        @Test
        @DisplayName("export: a copy bounced between the entry read and the parent read is not exported the reply")
        void exportSkipsCopyBouncedMidExport() throws Exception {
            String bobExport = exportOfBobWithBounceAtParentRead(true);

            assertFalse(bobExport.contains("Ships Monday."), "the copy was bounced before the reply was read for it: " + bobExport);
            assertFalse(bobExport.contains("<eddi.1@x.com>"), "nor is the bounced reply named by its Message-ID: " + bobExport);
        }

        @Test
        @DisplayName("export control: without the bounce the same copy is exported the reply, so the test above can fail")
        void exportKeepsCopyWithoutBounce() throws Exception {
            String bobExport = exportOfBobWithBounceAtParentRead(false);

            assertTrue(bobExport.contains("Ships Monday."), bobExport);
        }

        /**
         * Bob is copied on out-1, a reply to in-1. The bounce, when asked for, lands at
         * the parent-row lookup, after the entries were read, so no earlier discovery
         * lookup can consume it.
         */
        private String exportOfBobWithBounceAtParentRead(boolean bounce) throws Exception {
            EmailIntegrationDirectory directory = mock(EmailIntegrationDirectory.class);
            var ledger = new InMemoryEmailMessageLedger() {
                @Override
                public synchronized Optional<LedgerEntry> findById(String id) {
                    if (bounce && "out-1".equals(id)) {
                        markReplyRecipientBounced("out-1", "bob@x.com");
                    }
                    return super.findById(id);
                }
            };
            Instant now = Instant.now();
            Instant later = now.plus(Duration.ofDays(30));
            // The mail out-1 answers: without it the reply text is never found.
            ledger.insertIfAbsent(new LedgerEntry("in-1", "int1", Kind.TRIGGER, Direction.IN, "<m1@x.com>", "conv-t", null, "in:1", "alice@x.com",
                    State.DONE, 1, null, null, null, null, now, now, later));
            ledger.insertIfAbsent(new LedgerEntry("out-1", "int1", Kind.REPLY, Direction.OUT, "<eddi.1@x.com>", "conv-t", "in-1|reply|0", "reply:1",
                    "alice@x.com", State.SENT, 1, null, null, null, null, now, now, later));
            ledger.addReplyRecipients(List.of(new ReplyRecipient("out-1", "int1", "conv-t", "alice@x.com", RecipientRole.TO, now, later),
                    new ReplyRecipient("out-1", "int1", "conv-t", "bob@x.com", RecipientRole.CC, now, later)));
            IConversationMemoryStore store = mock(IConversationMemoryStore.class);
            var memory = new ConversationMemorySnapshot();
            memory.setUserId(EmailUserIdentity.thread("int1", "<m1@x.com>"));
            when(store.loadConversationMemorySnapshot("conv-t")).thenReturn(memory);
            IConversationService conversationService = mock(IConversationService.class);
            var shared = new SimpleConversationMemorySnapshot();
            shared.getConversationOutputs().add(step("Alice asks", "<m1@x.com>", "Ships Monday."));
            when(conversationService.readConversation(eq("conv-t"), any(), any(), anyList())).thenReturn(shared);
            var participant = new EmailIdentityGdprParticipant(instanceOf(mock(GdprComplianceService.class)), directory, ledger,
                    new EmailLedgerGdprParticipant(ledger, null, instanceOf(store)), instanceOf(store), null, instanceOf(conversationService), null);

            @SuppressWarnings("unchecked")
            var bob = (Map<String, Object>) participant.export("bob@x.com");
            return String.valueOf(bob == null ? null : bob.get("threadConversations"));
        }

        @ParameterizedTest
        @EnumSource(value = State.class, names = {"SENT", "FAILED"})
        @DisplayName("export: a recipient stored with a quoted local part is the reply's To, and is not exported one that bounced")
        void exportsQuotedRecipient(State state) throws Exception {
            var ledger = new InMemoryEmailMessageLedger();
            Instant now = Instant.now();
            Instant later = now.plus(Duration.ofDays(30));
            String quoted = "\"alice\"@x.com";
            ledger.insertIfAbsent(new LedgerEntry("in-1", "int1", Kind.TRIGGER, Direction.IN, "<m1@x.com>", "conv-t", null, "in:1", quoted,
                    State.DONE, 1, null, null, null, null, now, now, later));
            ledger.insertIfAbsent(new LedgerEntry("out-1", "int1", Kind.REPLY, Direction.OUT, "<eddi.1@x.com>", "conv-t", "in-1|reply|0", "reply:1",
                    quoted, state, 1, null, null, null, state == State.FAILED ? "BOUNCED: 5.1.1" : null, now, now, later));
            ledger.addReplyRecipients(List.of(new ReplyRecipient("out-1", "int1", "conv-t", quoted, RecipientRole.TO, now, later)));
            IConversationMemoryStore store = mock(IConversationMemoryStore.class);
            var memory = new ConversationMemorySnapshot();
            memory.setUserId(EmailUserIdentity.thread("int1", "<m1@x.com>"));
            when(store.loadConversationMemorySnapshot("conv-t")).thenReturn(memory);
            IConversationService conversationService = mock(IConversationService.class);
            var shared = new SimpleConversationMemorySnapshot();
            shared.getConversationOutputs().add(step("Alice asks", "<m1@x.com>", "Ships Monday."));
            when(conversationService.readConversation(eq("conv-t"), any(), any(), anyList())).thenReturn(shared);
            var participant = new EmailIdentityGdprParticipant(instanceOf(mock(GdprComplianceService.class)), mock(EmailIntegrationDirectory.class),
                    ledger, new EmailLedgerGdprParticipant(ledger, null, instanceOf(store)), instanceOf(store), null,
                    instanceOf(conversationService), null);

            @SuppressWarnings("unchecked")
            var alice = (Map<String, Object>) participant.export("alice@x.com");
            String exported = String.valueOf(alice.get("threadConversations"));
            assertTrue(exported.contains("Alice asks"), exported);
            assertEquals(state == State.SENT, exported.contains("Ships Monday."), exported);
            assertEquals(state == State.SENT, exported.contains("role=TO"), exported);
        }

        @SuppressWarnings("unchecked")
        private <T> Instance<T> instanceOf(T value) {
            Instance<T> instance = mock(Instance.class);
            when(instance.isResolvable()).thenReturn(true);
            when(instance.get()).thenReturn(value);
            return instance;
        }

        private ConversationOutput step(String input, String messageId, String answer) {
            ConversationOutput output = new ConversationOutput();
            output.put("input", input);
            output.put("output", List.of(answer));
            output.put("context", new HashMap<>(Map.of("mail", Map.of("messageId", messageId))));
            return output;
        }
    }
}
