/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email;

import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.engine.gdpr.GdprDeletionResult;
import ai.labs.eddi.engine.mail.MailAddress;
import ai.labs.eddi.engine.mail.PlainTextMailRenderer;
import ai.labs.eddi.engine.mail.SystemMailer;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.security.ReservedPrincipals;
import ai.labs.eddi.engine.security.spaces.directory.DirectoryUser;
import ai.labs.eddi.engine.security.spaces.directory.IUserDirectoryStore;
import ai.labs.eddi.integrations.email.EmailIntegrationDirectory.EmailIntegration;
import ai.labs.eddi.integrations.email.ledger.EmailLedgerGdprParticipant;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Direction;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Kind;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerEntry;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.State;
import ai.labs.eddi.integrations.email.ledger.InMemoryEmailMailboxStateStore;
import ai.labs.eddi.integrations.email.ledger.InMemoryEmailMessageLedger;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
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

            verify(mailer, times(2)).send(any(), anyList());
            assertEquals(2, ledger.all().stream().filter(r -> r.kind() == Kind.NOTICE && r.state() == State.SENT).count());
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
            assertEquals(8, participant.erase("alice@x.com"));
            verify(service).deleteUserData(consultedCurrent);
            verify(service).deleteUserData(consultedDeleted);
            assertTrue(participant.emailUserIdsOf(consultedCurrent).isEmpty(), "a consult identity is not expanded");
            verify(service).deleteUserData("email:current:alice@x.com");
            verify(service).deleteUserData("email:deleted-since:alice@x.com");
            assertTrue(participant.emailUserIdsOf("email:current:alice@x.com").isEmpty(), "an email identity is not expanded again");
            assertTrue(participant.emailUserIdsOf("alice").isEmpty());

            when(result.failedSteps()).thenReturn(List.of("conversations"));
            assertThrows(IllegalStateException.class, () -> participant.erase("alice@x.com"), "an incomplete nested erasure is reported");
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
    }
}
