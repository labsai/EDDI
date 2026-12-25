/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.configs.channels.model.EmailControl;
import ai.labs.eddi.configs.channels.model.EmailControl.RolePolicy;
import ai.labs.eddi.configs.channels.model.EmailControl.SenderRole;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IConversationService.ConversationResponseHandler;
import ai.labs.eddi.engine.api.IConversationService.ConversationResult;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import ai.labs.eddi.engine.mail.MailAddress;
import ai.labs.eddi.engine.mail.MailAuthentication;
import ai.labs.eddi.engine.mail.MailLimits;
import ai.labs.eddi.engine.mail.MimeMessageParser;
import ai.labs.eddi.engine.mail.SenderAuthenticator;
import ai.labs.eddi.engine.mail.SignedHeaders;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.model.TurnError;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.ReservedPrincipals;
import ai.labs.eddi.engine.security.SendOutGrant;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.security.TurnToolCeiling;
import ai.labs.eddi.engine.tenancy.QuotaExceededException;
import ai.labs.eddi.engine.triggermanagement.IUserConversationStore;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import ai.labs.eddi.integrations.email.EmailInboundProcessor.Disposition;
import ai.labs.eddi.integrations.email.EmailInboundProcessor.IntegrationContext;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Direction;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Kind;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerEntry;
import ai.labs.eddi.integrations.email.transport.MailboxException;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.State;
import ai.labs.eddi.integrations.email.ledger.InMemoryEmailMailboxStateStore;
import ai.labs.eddi.integrations.email.ledger.InMemoryEmailMessageLedger;
import ai.labs.eddi.integrations.email.reply.EmailReplySender;
import ai.labs.eddi.integrations.email.reply.EmailReplyThread;
import ai.labs.eddi.modules.ingestion.HtmlToMarkdownConverter;
import ai.labs.eddi.modules.templating.impl.TemplatingEngine;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.qute.Engine;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EmailInboundProcessorTest {

    static final String INTEGRATION = "a1b2c3d4e5f60718293a4b5c";
    static final String AGENT = "0a1b2c3d4e5f60718293a4b5";

    InMemoryEmailMessageLedger ledger;
    InMemoryEmailMailboxStateStore stateStore;
    MimeMessageParser parser;
    SenderAuthenticator authenticator;
    IConversationService conversations;
    IGroupConversationService groups;
    FakeUserConversations userConversations;
    IAttachmentStore attachmentStore;
    Instance<IAttachmentStore> attachments;
    EmailOwnerNotifier ownerNotifier;
    Instance<AuditLedgerService> audits;
    GdprPseudonymizer pseudonymizer;
    EmailInboundProcessor processor;
    List<ConversationResponseHandler> handlers;
    List<InputData> inputs;
    List<String> sayConversations;
    AtomicInteger conversationCounter;
    MailAuthentication verdict;
    SimpleMeterRegistry meters;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        ledger = new InMemoryEmailMessageLedger();
        stateStore = new InMemoryEmailMailboxStateStore();
        authenticator = mock(SenderAuthenticator.class);
        verdict = new MailAuthentication(MailAuthentication.Verdict.ALIGNED_PASS, "supplier.com");
        when(authenticator.authenticate(any(), any(), any(), any())).thenAnswer(invocation -> verdict);
        conversations = mock(IConversationService.class);
        conversationCounter = new AtomicInteger();
        when(conversations.startConversation(any(), anyString(), anyString(), any()))
                .thenAnswer(invocation -> new ConversationResult("conv-" + conversationCounter.incrementAndGet(), URI.create("eddi://c")));
        when(conversations.getConversationState(anyString())).thenReturn(ConversationState.READY);
        handlers = new ArrayList<>();
        inputs = new ArrayList<>();
        sayConversations = new ArrayList<>();
        doAnswer(invocation -> {
            sayConversations.add(invocation.getArgument(0));
            inputs.add(invocation.getArgument(4));
            handlers.add(invocation.getArgument(6));
            return null;
        }).when(conversations).say(anyString(), any(), any(), anyList(), any(InputData.class), anyBoolean(), any(ConversationResponseHandler.class));
        groups = mock(IGroupConversationService.class);
        userConversations = new FakeUserConversations();
        attachmentStore = mock(IAttachmentStore.class);
        AtomicInteger stored = new AtomicInteger();
        when(attachmentStore.store(any(), anyString(), any(), anyString(), any(), anyString()))
                .thenAnswer(invocation -> new IAttachmentStore.Attachment(
                        "ref-" + stored.incrementAndGet(), invocation.getArgument(2), invocation.getArgument(1), 1, invocation.getArgument(3)));
        attachments = mock(Instance.class);
        when(attachments.isResolvable()).thenReturn(true);
        when(attachments.get()).thenReturn(attachmentStore);
        ownerNotifier = mock(EmailOwnerNotifier.class);
        audits = mock(Instance.class);
        pseudonymizer = mock(GdprPseudonymizer.class);
        meters = new SimpleMeterRegistry();
        parser = spy(new MimeMessageParser(new HtmlToMarkdownConverter()));
        processor = newProcessor();
    }

    private EmailInboundProcessor newProcessor() {
        return new EmailInboundProcessor(ledger, stateStore, parser, authenticator, conversations, groups, userConversations,
                new TemplatingEngine(Engine.builder().addDefaults().strictRendering(false).build()), attachments, ownerNotifier,
                mock(EmailReplySender.class), audits, pseudonymizer, meters, Duration.ofMinutes(30),
                Duration.ofDays(30));
    }

    static ChannelIntegrationConfiguration integration(Map<String, String> extra, ChannelTarget... targets) {
        Map<String, String> pc = new HashMap<>();
        pc.put("mode", "trigger");
        pc.put("transport", "imap");
        pc.put("connection", "mailbox");
        pc.put("host", "imap.contoso.com");
        pc.put("address", "invoices@contoso.com");
        pc.putAll(extra);
        var configuration = new ChannelIntegrationConfiguration();
        configuration.setName("Invoices");
        configuration.setChannelType("email");
        configuration.setPlatformConfig(pc);
        List<ChannelTarget> list = new ArrayList<>(List.of(targets));
        if (list.isEmpty()) {
            list.add(target("intake", AGENT));
        }
        configuration.setTargets(list);
        configuration.setDefaultTargetName(list.get(0).getName());
        return configuration;
    }

    static ChannelTarget target(String name, String agentId, String... triggers) {
        var target = new ChannelTarget();
        target.setName(name);
        target.setType(ChannelTarget.TargetType.AGENT);
        target.setTargetId(agentId);
        target.setTriggers(List.of(triggers));
        return target;
    }

    IntegrationContext context(Map<String, String> extra, ChannelTarget... targets) {
        var configuration = integration(extra, targets);
        return new IntegrationContext(INTEGRATION, configuration, EmailChannelSettings.from(configuration.getPlatformConfig()),
                Set.of("orders@contoso.com"));
    }

    LedgerEntry row(EmailTestMail mail) {
        return ledger.mail(INTEGRATION, mail.messageId()).orElseThrow();
    }

    static SimpleConversationMemorySnapshot snapshot(ConversationState state, double cost) {
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(state);
        snapshot.setConversationCost(cost);
        return snapshot;
    }

    @Nested
    @DisplayName("an unexpected error while a mail is processed")
    class UnexpectedErrors {
        final EmailTestMail bad = EmailTestMail.mail();

        private Disposition process(EmailTestMail mail, int uid, Instant now) {
            return processor.process(context(Map.of()), mail.polled(uid), now);
        }

        @Test
        @DisplayName("concerns that mail only: it is tried again a few times, further apart, and then refused")
        void refusedInTheEnd() {
            when(authenticator.authenticate(any(), any(), any(), any())).thenThrow(new IllegalStateException("x"));
            Instant now = Instant.now();

            for (int attempt = 1; attempt < EmailInboundProcessor.MAX_ATTEMPTS; attempt++) {
                assertEquals(Disposition.DEFERRED, process(bad, 1, now));
                assertEquals(Disposition.DEFERRED, process(bad, 1, now.plusSeconds(1)), "not due yet");
                verify(authenticator, times(attempt)).authenticate(any(), any(), any(), any());
                now = now.plus(Duration.ofHours(1));
            }
            verify(ownerNotifier, never()).notifyOnce(anyString(), any(), any(), any(), any());
            startTurn(now);
            assertEquals(Disposition.SETTLED, process(bad, 1, now));
            verify(ownerNotifier).notifyOnce(eq(INTEGRATION), any(), any(), eq(EmailOwnerNotifier.Reason.FAILED), any());

            LedgerEntry refused = ledger.findByClaimedMessageId(INTEGRATION, bad.messageId(), 10).getFirst();
            assertEquals(State.REFUSED, refused.state());
            assertEquals("failed:IllegalStateException", refused.lastError());
            assertEquals(Disposition.SETTLED, process(bad, 1, now.plusSeconds(60)));
        }

        /** Another mail that is processed all the way. */
        private void startTurn(Instant now) {
            reset(authenticator);
            when(authenticator.authenticate(any(), any(), any(), any())).thenAnswer(invocation -> verdict);
            assertEquals(Disposition.SETTLED, process(EmailTestMail.mail(), 99, now));
            reset(authenticator);
            when(authenticator.authenticate(any(), any(), any(), any())).thenThrow(new IllegalStateException("x"));
        }

        @Test
        @DisplayName("a mail is not refused while no other one gets through: a setting may be broken; the owners are told")
        void notRefusedWhileNothingWorks() {
            Instant now = Instant.now();
            startTurn(now.minusSeconds(60));
            for (int attempt = 1; attempt <= 3 * EmailInboundProcessor.MAX_ATTEMPTS; attempt++) {
                assertEquals(Disposition.DEFERRED, process(bad, 1, now));
                now = now.plus(EmailInboundProcessor.MAX_RETRY);
            }
            verify(ownerNotifier, atLeastOnce()).notifyOnce(eq(INTEGRATION), any(), any(), eq(EmailOwnerNotifier.Reason.FAILED), any());
            startTurn(now);
            assertEquals(Disposition.SETTLED, process(bad, 1, now));
        }

        @Test
        @DisplayName("an outage does not count against the mail, however long it lasts")
        void outageDoesNotCount() {
            Instant now = Instant.now();
            for (int attempt = 1; attempt <= 2 * EmailInboundProcessor.MAX_ATTEMPTS; attempt++) {
                startTurn(now);
                reset(authenticator);
                when(authenticator.authenticate(any(), any(), any(), any()))
                        .thenThrow(new IllegalStateException("store", new SQLTransientConnectionException("away")));
                Instant poll = now;
                assertThrows(IllegalStateException.class, () -> process(bad, 1, poll), "the poll ends and backs off");
                now = now.plusSeconds(1);
            }
            verify(ownerNotifier, never()).notifyOnce(anyString(), any(), any(), any(), any());
            reset(authenticator);
            when(authenticator.authenticate(any(), any(), any(), any())).thenAnswer(invocation -> verdict);
            assertEquals(Disposition.SETTLED, process(bad, 1, now));
            assertEquals(State.TURN_SUBMITTED, row(bad).state());
        }

        @Test
        @DisplayName("a turn that cannot be started for an outage is tried again as well; one that fails otherwise is refused, and the owners told")
        void turnStart() throws Exception {
            Instant now = Instant.now();
            when(conversations.startConversation(any(), anyString(), anyString(), any()))
                    .thenThrow(new IllegalStateException("store", new SQLTransientConnectionException("away")));
            for (int attempt = 1; attempt <= 100; attempt++) {
                assertEquals(Disposition.DEFERRED, process(bad, 1, now), "never refused");
                assertEquals(State.RECEIVED, row(bad).state());
                Duration pause = Duration.ofMinutes(Math.min(60, 5 * attempt));
                assertEquals(now.plus(pause), row(bad).nextAttemptAt());
                now = now.plus(pause);
                verify(ownerNotifier, times(Math.max(0, attempt - EmailInboundProcessor.MAX_ATTEMPTS + 1))).notifyOnce(eq(INTEGRATION), any(), any(),
                        eq(EmailOwnerNotifier.Reason.FAILED), any());
            }
            clearInvocations(ownerNotifier);
            reset(conversations);
            when(conversations.startConversation(any(), anyString(), anyString(), any())).thenThrow(new IllegalStateException("x"));
            for (int attempt = 1; attempt <= 2 * EmailInboundProcessor.MAX_ATTEMPTS; attempt++) {
                assertEquals(Disposition.DEFERRED, process(bad, 1, now), "no other mail got through either");
                now = now.plus(EmailInboundProcessor.MAX_RETRY);
                verify(ownerNotifier, times(Math.max(0, attempt - EmailInboundProcessor.MAX_ATTEMPTS + 1))).notifyOnce(eq(INTEGRATION), any(), any(),
                        eq(EmailOwnerNotifier.Reason.FAILED), any());
            }
            now = now.plus(EmailInboundProcessor.MAX_SETTING_FAILURE);
            assertEquals(Disposition.SETTLED, process(bad, 1, now));
            assertEquals(State.REFUSED, row(bad).state());
        }

        @Test
        @DisplayName("a mail that failed after its claim is given back, and really refused in the end")
        void afterTheClaim() throws Exception {
            ledger = spy(ledger);
            processor = newProcessor();
            var broken = new IllegalStateException("x");
            doThrow(broken).when(ledger).transition(any(), eq(State.CLAIMED), eq(State.TURN_SUBMITTED), any(), any(), any(), anyBoolean(), any());
            Instant now = Instant.now();
            for (int attempt = 1; attempt <= EmailInboundProcessor.MAX_ATTEMPTS; attempt++) {
                assertEquals(Disposition.DEFERRED, process(bad, 1, now));
                assertEquals(State.RECEIVED, row(bad).state());
                now = now.plus(EmailInboundProcessor.MAX_RETRY);
            }
            doCallRealMethod().when(ledger).transition(any(), any(), any(), any(), any(), any(), anyBoolean(), any());
            assertEquals(Disposition.SETTLED, process(EmailTestMail.mail(), 2, now));
            doThrow(broken).when(ledger).transition(any(), eq(State.CLAIMED), eq(State.TURN_SUBMITTED), any(), any(), any(), anyBoolean(), any());
            assertEquals(Disposition.SETTLED, process(bad, 1, now));
            assertEquals(State.REFUSED, row(bad).state());
        }

        @Test
        @DisplayName("does not count against a mail that is processed the next time")
        void processedTheNextTime() {
            when(authenticator.authenticate(any(), any(), any(), any())).thenThrow(new IllegalStateException("x")).thenAnswer(invocation -> verdict);
            Instant now = Instant.now();

            assertEquals(Disposition.DEFERRED, process(bad, 1, now));
            assertEquals(Disposition.SETTLED, process(EmailTestMail.mail(), 2, now), "another mail is not held up");
            assertEquals(Disposition.SETTLED, process(bad, 1, now.plus(Duration.ofHours(1))));
            assertEquals(State.TURN_SUBMITTED, row(bad).state());
        }
    }

    @Nested
    @DisplayName("a Message-ID belongs to the mail that is proven to carry it")
    class MessageIdOwnership {
        final EmailTestMail genuine = EmailTestMail.mail();
        final EmailTestMail copy = EmailTestMail.mail().messageId(genuine.messageId()).body("Something else");
        final MailAuthentication pass = new MailAuthentication(MailAuthentication.Verdict.ALIGNED_PASS, "supplier.com");
        final MailAuthentication fail = new MailAuthentication(MailAuthentication.Verdict.FAIL, null);
        final MailAuthentication temporary = new MailAuthentication(MailAuthentication.Verdict.FAIL, null, null, true, List.of());

        private Disposition process(MailAuthentication as, EmailTestMail.Polled polled, Instant now) {
            verdict = as;
            return processor.process(context(Map.of("requireAuthentication", "true")), polled, now);
        }

        @Test
        @DisplayName("an unproven mail that arrives first is refused on a row of its own; the genuine one with that id runs")
        void unprovenCopyFirst() {
            assertEquals(Disposition.SETTLED, process(fail, copy.polled(1), Instant.now()));
            assertEquals(Disposition.SETTLED, process(pass, genuine.polled(2), Instant.now()));

            assertEquals(1, inputs.size());
            assertTrue(inputs.get(0).getInput().contains("Please find the invoice attached."));
            assertEquals(State.TURN_SUBMITTED, ledger.findByMessage(INTEGRATION, Direction.IN, genuine.messageId()).orElseThrow().state());
            LedgerEntry refused = ledger.findByClaimedMessageId(INTEGRATION, genuine.messageId(), 10).stream()
                    .filter(r -> r.state() == State.REFUSED).findFirst().orElseThrow();
            assertEquals("unauthenticated:fail", refused.lastError());
            assertEquals(genuine.messageId(), refused.wireMessageId(), "the mail log still names the id");
        }

        @Test
        @DisplayName("the other order ends the same: the genuine mail runs, and the unproven copy is refused on a row of its own")
        void genuineFirst() {
            process(pass, genuine.polled(1), Instant.now());
            LedgerEntry ran = ledger.findByMessage(INTEGRATION, Direction.IN, genuine.messageId()).orElseThrow();
            assertEquals(Disposition.SETTLED, process(fail, copy.polled(2), Instant.now()));
            EmailTestMail.Polled again = copy.polled(2);
            assertEquals(Disposition.SETTLED, process(fail, again, Instant.now()));
            assertEquals(0, again.fetches.get(), "settled from its row");

            assertEquals(1, inputs.size());
            List<LedgerEntry> rows = ledger.findByClaimedMessageId(INTEGRATION, genuine.messageId(), 10);
            assertEquals(2, rows.size());
            assertEquals(ran, ledger.findByMessage(INTEGRATION, Direction.IN, genuine.messageId()).orElseThrow(), "the genuine row is left alone");
            LedgerEntry refused = rows.stream().filter(r -> !r.id().equals(ran.id())).findFirst().orElseThrow();
            assertEquals(State.REFUSED, refused.state());
            assertEquals("unauthenticated:fail", refused.lastError());
            assertEquals(genuine.messageId(), refused.wireMessageId());
        }

        @Test
        @DisplayName("an unproven copy of a mail that ran is not held for review either; the same bytes again are a duplicate")
        void copyIsNotHeld() {
            var configuration = integration(Map.of("requireAuthentication", "true"));
            configuration.setEmailControl(new EmailControl(null, new EmailControl.OnRefused("review", "review", null), null));
            var reviewing = new IntegrationContext(INTEGRATION, configuration, EmailChannelSettings.from(configuration), Set.of());
            EmailTestMail.Polled first = genuine.polled(1);
            verdict = pass;
            processor.process(reviewing, first, Instant.now());
            verdict = fail;
            assertEquals(Disposition.HELD, processor.process(reviewing, EmailTestMail.mail().polled(9), Instant.now()), "review is on");
            assertEquals(Disposition.SETTLED, processor.process(reviewing, copy.polled(2), Instant.now()));
            EmailTestMail.Polled moved = new EmailTestMail.Polled(3, first.raw, genuine.messageId(), Instant.now(), false);
            assertEquals(Disposition.SETTLED, processor.process(reviewing, moved, Instant.now()));

            assertEquals(1, inputs.size());
            assertEquals(2, ledger.findByClaimedMessageId(INTEGRATION, genuine.messageId(), 10).size());
        }

        @Test
        @DisplayName("any number of unproven copies leaves a bounded number of rows")
        void copiesAreBounded() {
            process(pass, genuine.polled(1), Instant.now());
            for (int i = 0; i < 40; i++) {
                EmailTestMail one = EmailTestMail.mail().messageId(genuine.messageId()).body("Copy " + i);
                assertEquals(Disposition.SETTLED, process(fail, one.polled(10 + i), Instant.now()));
            }

            assertEquals(1, inputs.size());
            assertEquals(EmailInboundProcessor.MAX_UNPROVEN_COPIES, ledger.findByClaimedMessageId(INTEGRATION, genuine.messageId(), 100).size());
        }

        @Test
        @DisplayName("copies that arrive first are bounded as well, and the genuine mail behind them still runs")
        void earlyCopiesAreBounded() {
            for (int i = 0; i < 40; i++) {
                EmailTestMail one = EmailTestMail.mail().messageId(genuine.messageId()).body("Copy " + i);
                if (i % 4 == 0) {
                    EmailTestMail.Polled huge = one.polled(10 + i);
                    huge.reportedSize = 1L << 40;
                    assertEquals(Disposition.SETTLED, process(fail, huge, Instant.now()));
                } else {
                    assertEquals(Disposition.SETTLED, process(fail, one.polled(10 + i), Instant.now()));
                }
            }
            assertEquals(EmailInboundProcessor.MAX_UNPROVEN_COPIES, ledger.findByClaimedMessageId(INTEGRATION, genuine.messageId(), 100).size());

            Instant arrived = Instant.now();
            assertEquals(Disposition.DEFERRED, process(temporary, genuine.polled(60), arrived), "not judged yet, so not dropped");
            assertEquals(Disposition.SETTLED, process(pass, genuine.polled(60), arrived.plus(Duration.ofMinutes(6))));

            assertEquals(1, inputs.size());
            assertEquals(State.TURN_SUBMITTED, ledger.findByMessage(INTEGRATION, Direction.IN, genuine.messageId()).orElseThrow().state());
        }

        @Test
        @DisplayName("a mail proven to come from somebody else does not stand in for it either; both run, each once")
        void anotherSendersMailFirst() {
            EmailTestMail other = EmailTestMail.mail().from("mallory@elsewhere.com").messageId(genuine.messageId());
            process(new MailAuthentication(MailAuthentication.Verdict.ALIGNED_PASS, "elsewhere.com"), other.polled(1), Instant.now());
            process(pass, genuine.polled(2), Instant.now());
            process(pass, genuine.polled(2), Instant.now());

            assertEquals(2, inputs.size());
        }

        @Test
        @DisplayName("a mail that could not be read does not stand in for the one that can")
        void unreadableFirst() {
            EmailTestMail.Polled huge = copy.polled(1);
            huge.reportedSize = 1L << 40;
            EmailTestMail.Polled gone = copy.polled(2);
            gone.failFetch = MailboxException.Category.GONE;
            process(fail, huge, Instant.now());
            process(fail, gone, Instant.now());
            process(pass, genuine.polled(3), Instant.now());

            assertEquals(1, inputs.size());
            EmailTestMail.Polled again = copy.polled(1);
            assertEquals(Disposition.SETTLED, process(fail, again, Instant.now()));
            assertEquals(0, again.fetches.get(), "settled from its row");
        }

        @Test
        @DisplayName("a temporary failure keeps its arrival time and costs no download while it waits; once proven the mail owns the id")
        void temporaryThenProven() throws Exception {
            Instant arrived = Instant.now();
            EmailTestMail.Polled polled = genuine.polled(1);
            assertEquals(Disposition.DEFERRED, process(temporary, polled, arrived));
            LedgerEntry waiting = ledger.mail(INTEGRATION, genuine.messageId()).orElseThrow();
            assertTrue(ledger.findByMessage(INTEGRATION, Direction.IN, genuine.messageId()).isEmpty());
            assertEquals(Disposition.DEFERRED, process(temporary, polled, arrived.plusSeconds(60)));
            assertEquals(1, polled.fetches.get());

            assertEquals(Disposition.DEFERRED, process(temporary, polled, arrived.plus(Duration.ofMinutes(6))));
            verify(parser, times(1)).parse(any(), any(), anyBoolean());
            assertEquals(Disposition.SETTLED, process(pass, polled, arrived.plus(Duration.ofMinutes(12))));
            verify(parser, times(2)).parse(any(), any(), anyBoolean());
            verify(authenticator, times(3)).authenticate(any(), any(), any(), any());

            LedgerEntry ran = ledger.findByMessage(INTEGRATION, Direction.IN, genuine.messageId()).orElseThrow();
            assertEquals(waiting.id(), ran.id());
            assertEquals(arrived, ran.createdAt());
            assertEquals(1, inputs.size());
        }

        @Test
        @DisplayName("a temporary failure that lasts is refused at the end of the window counted from the arrival")
        void temporaryToTheEnd() {
            Instant arrived = Instant.now();
            process(temporary, genuine.polled(1), arrived);
            assertEquals(Disposition.SETTLED, process(temporary, genuine.polled(1), arrived.plus(Duration.ofDays(3))));
            assertEquals(State.REFUSED, ledger.mail(INTEGRATION, genuine.messageId()).orElseThrow().state());
        }

        @Test
        @DisplayName("a row an earlier version keyed on the Message-ID of an unproven mail does not settle the genuine one")
        void olderRows() {
            Instant now = Instant.now();
            ledger.put(new LedgerEntry("row-1", INTEGRATION, Kind.TRIGGER, Direction.IN, genuine.messageId(), null, "imap:INBOX:1:1",
                    EmailInboundProcessor.inboundKey(INTEGRATION, genuine.messageId()), "alice@supplier.com", State.REFUSED, 0, null, null, null,
                    "unauthenticated:none", now, now, now.plus(Duration.ofDays(30))));
            EmailTestMail.Polled seen = copy.polled(1);
            assertEquals(Disposition.SETTLED, process(fail, seen, now));
            assertEquals(0, seen.fetches.get(), "the mail that row is about is known by its place");

            process(pass, genuine.polled(2), now);
            assertEquals(1, inputs.size());
        }

        @Test
        @DisplayName("a sender an earlier version stored in quotes is the same sender")
        void senderStoredInQuotes() {
            Instant now = Instant.now();
            ledger.put(new LedgerEntry("row-1", INTEGRATION, Kind.TRIGGER, Direction.IN, genuine.messageId(), null, "imap:INBOX:1:1",
                    EmailInboundProcessor.inboundKey(INTEGRATION, genuine.messageId()), "\"alice\"@supplier.com", State.RECEIVED, 0, null, null, null,
                    "auth_temporary", now, now, now.plus(Duration.ofDays(30))));

            assertEquals(Disposition.SETTLED, process(pass, genuine.polled(1), now));
            assertEquals(1, inputs.size(), "the waiting mail runs");

            ledger.put(new LedgerEntry("row-2", INTEGRATION, Kind.TRIGGER, Direction.IN, "<other@supplier.com>", "conv-A", "imap:INBOX:1:2", "k-2",
                    "\"alice\"@supplier.com", State.DONE, 1, null, null, null, null, now, now, now.plus(Duration.ofDays(30))));
            process(pass, EmailTestMail.mail().messageId("<other@supplier.com>").polled(3), now);
            assertEquals(1, inputs.size(), "another copy of a mail that ran");

            var settings = context(Map.of("mode", "conversation", "smtpHost", "smtp.contoso.com")).settings();
            assertTrue(processor.participantOf("conv-A", settings, "alice@supplier.com"));
            assertFalse(processor.participantOf("conv-A", settings, "bob@supplier.com"));
        }

        @Test
        @DisplayName("a mail whose row is keyed otherwise is found again in its conversation by that key, never by another mail's id")
        void stepOfAMailKeyedOtherwise() {
            process(new MailAuthentication(MailAuthentication.Verdict.ALIGNED_PASS, "elsewhere.com"),
                    EmailTestMail.mail().from("mallory@elsewhere.com").messageId(genuine.messageId()).polled(1), Instant.now());
            process(pass, genuine.polled(2), Instant.now());
            LedgerEntry first = ledger.findByMessage(INTEGRATION, Direction.IN, genuine.messageId()).orElseThrow();
            LedgerEntry second = ledger.findByClaimedMessageId(INTEGRATION, genuine.messageId(), 10).stream()
                    .filter(r -> !r.id().equals(first.id())).findFirst().orElseThrow();
            List<Map<String, Object>> outputs = inputs.stream()
                    .map(input -> Map.<String, Object>of("context", Map.of("mail", input.getContext().get("mail").getValue()))).toList();

            assertEquals(0, EmailReplyThread.mailStep(outputs, first.messageId()));
            assertEquals(1, EmailReplyThread.mailStep(outputs, second.messageId()));
        }
    }

    @Nested
    @DisplayName("the happy path")
    class HappyPath {

        @Test
        @DisplayName("an authenticated mail starts one turn as email:<integration>:<address>, recorded RECEIVED -> TURN_SUBMITTED -> DONE")
        void authenticatedTurn() throws Exception {
            EmailTestMail mail = EmailTestMail.mail();
            assertEquals(Disposition.SETTLED, processor.process(context(Map.of()), mail.polled(1), Instant.now()));

            verify(conversations).startConversation(eq(Deployment.Environment.production), eq(AGENT),
                    eq("email:" + INTEGRATION + ":alice@supplier.com"),
                    argThat(start -> TurnOrigin.EMAIL.equals(TurnOrigin.fromContext(start))));
            assertEquals(1, inputs.size());
            assertEquals(TurnOrigin.EMAIL, TurnOrigin.fromContext(inputs.get(0).getContext()),
                    "every mail turn carries the origin taint (email plan v3 §5.3)");
            assertTrue(inputs.get(0).getInput().contains("Invoice 4711"));
            assertTrue(inputs.get(0).getInput().contains("Please find the invoice attached."));
            assertTrue(inputs.get(0).getInput().contains("untrusted third-party content"), "the default template frames the mail");
            Context mailContext = inputs.get(0).getContext().get("mail");
            @SuppressWarnings("unchecked")
            Map<String, Object> mailMap = (Map<String, Object>) mailContext.getValue();
            assertEquals("alice@supplier.com", mailMap.get("from"));
            assertEquals("aligned-pass", mailMap.get("authentication"));
            assertFalse(mailMap.containsKey("text"), "the body reaches the turn through the input, not twice");

            LedgerEntry submitted = row(mail);
            assertEquals(State.TURN_SUBMITTED, submitted.state());
            assertEquals("conv-1", submitted.conversationId());
            assertEquals("alice@supplier.com", submitted.recipient());

            handlers.get(0).onComplete(snapshot(ConversationState.READY, 0.25));
            assertEquals(State.DONE, row(mail).state());
            assertEquals(0.25, stateStore.read(INTEGRATION).orElseThrow().spentUsd(), 1e-9, "the turn's cost counts against the day");
        }

        @Test
        @DisplayName("a turn skipped before it ran (failed tool-ceiling refresh) leaves the mail due for a retry, never a terminal DONE")
        void skippedTurnIsRetried() throws Exception {
            EmailTestMail mail = EmailTestMail.mail();
            assertEquals(Disposition.SETTLED, processor.process(context(Map.of()), mail.polled(1), Instant.now()));

            SimpleConversationMemorySnapshot notRun = snapshot(ConversationState.READY, 0);
            notRun.setError(new TurnError(TurnError.CEILING_REFRESH_FAILED, true, null, "not run"));
            handlers.get(0).onSkipped(notRun);

            LedgerEntry after = row(mail);
            assertEquals(State.RECEIVED, after.state(), "the mail is released, not closed");
            assertEquals("turn_skipped", after.lastError());
            assertNotNull(after.nextAttemptAt(), "backed off, so it is retried later");
        }

        @Test
        @DisplayName("a skip that is not a pre-run refusal (e.g. a lease loss after an allowed POST) is not retried")
        void leaseLossSkipIsNotRetried() throws Exception {
            EmailTestMail mail = EmailTestMail.mail();
            assertEquals(Disposition.SETTLED, processor.process(context(Map.of()), mail.polled(1), Instant.now()));

            handlers.get(0).onSkipped(snapshot(ConversationState.IN_PROGRESS, 0));

            assertEquals(State.DONE, row(mail).state(), "settled as before, so the POST cannot be repeated");
        }

        @Test
        @DisplayName("the same mail polled again is settled without a second turn, and without a second download; so is a copy of it elsewhere")
        void duplicate() throws Exception {
            EmailTestMail mail = EmailTestMail.mail();
            processor.process(context(Map.of()), mail.polled(1), Instant.now());
            EmailTestMail.Polled again = mail.polled(1);

            assertEquals(Disposition.SETTLED, processor.process(context(Map.of()), again, Instant.now()));
            assertEquals(0, again.fetches.get());
            assertEquals(Disposition.SETTLED, processor.process(context(Map.of()), mail.polled(2), Instant.now()));
            verify(conversations, times(1)).startConversation(any(), anyString(), anyString(), any());
        }

        @Test
        @DisplayName("a crash after the claim (row TURN_SUBMITTED, mailbox not marked) never runs the turn again")
        void crashAfterClaim() throws Exception {
            EmailTestMail mail = EmailTestMail.mail();
            Instant now = Instant.now();
            ledger.put(new LedgerEntry("row-1", INTEGRATION, Kind.TRIGGER, Direction.IN, mail.messageId(), null, "imap:INBOX:1:1",
                    EmailInboundProcessor.inboundKey(INTEGRATION, mail.messageId()), "alice@supplier.com", State.TURN_SUBMITTED, 1,
                    now.plusSeconds(600), null, null, null, now, now, now.plus(Duration.ofDays(30))));
            EmailTestMail.Polled polled = new EmailTestMail.Polled(1, mail.bytes(), null, now, false);

            assertEquals(Disposition.SETTLED, processor.process(context(Map.of()), polled, now));
            verify(conversations, never()).startConversation(any(), anyString(), anyString(), any());
        }

        @Test
        @DisplayName("a crash after the claim but before the point of no return (stale CLAIMED): the mail is processed again, once")
        void staleClaimIsRequeued() throws Exception {
            EmailTestMail mail = EmailTestMail.mail();
            Instant now = Instant.now();
            ledger.put(new LedgerEntry("row-1", INTEGRATION, Kind.TRIGGER, Direction.IN, mail.messageId(), null, "imap:INBOX:1:1",
                    EmailInboundProcessor.inboundKey(INTEGRATION, mail.messageId()), "alice@supplier.com", State.CLAIMED, 1,
                    now.minusSeconds(1), null, null, null, now, now, now.plus(Duration.ofDays(30))));

            assertEquals(Disposition.SETTLED, processor.process(context(Map.of()), mail.polled(1), now));

            verify(conversations, times(1)).startConversation(any(), anyString(), anyString(), any());
            assertEquals(1, inputs.size());
            assertEquals(State.TURN_SUBMITTED, row(mail).state());
            assertEquals(2, row(mail).attempts(), "the new claim is counted");
        }

        @Test
        @DisplayName("a live claim of another poll is left alone: not downloaded, not marked, no turn")
        void liveClaimIsLeftAlone() throws Exception {
            EmailTestMail mail = EmailTestMail.mail();
            Instant now = Instant.now();
            ledger.put(new LedgerEntry("row-1", INTEGRATION, Kind.TRIGGER, Direction.IN, mail.messageId(), null, "imap:INBOX:1:1",
                    EmailInboundProcessor.inboundKey(INTEGRATION, mail.messageId()), "alice@supplier.com", State.CLAIMED, 1,
                    now.plusSeconds(600), null, null, null, now, now, now.plus(Duration.ofDays(30))));
            EmailTestMail.Polled polled = mail.polled(1);

            assertEquals(Disposition.DEFERRED, processor.process(context(Map.of()), polled, now));
            assertEquals(0, polled.fetches.get());
            verify(conversations, never()).startConversation(any(), anyString(), anyString(), any());
        }

        @Test
        @DisplayName("routing: the plus-tag wins, then a subject word, then the default")
        void routing() throws Exception {
            String billing = "0b0b0b0b0b0b0b0b0b0b0b0b";
            String urgent = "0c0c0c0c0c0c0c0c0c0c0c0c";
            var ctx = context(Map.of(), target("intake", AGENT), target("billing", billing, "billing"), target("urgent", urgent, "urgent"));

            processor.process(ctx, EmailTestMail.mail().to("invoices+billing@contoso.com").subject("urgent invoice").polled(1), Instant.now());
            processor.process(ctx, EmailTestMail.mail().subject("URGENT: invoice").polled(2), Instant.now());
            processor.process(ctx, EmailTestMail.mail().subject("hello").polled(3), Instant.now());

            ArgumentCaptor<String> agents = ArgumentCaptor.forClass(String.class);
            verify(conversations, times(3)).startConversation(any(), agents.capture(), anyString(), any());
            assertEquals(List.of(billing, urgent, AGENT), agents.getAllValues());
        }
    }

    @Nested
    @DisplayName("authentication")
    class Authentication {

        @Test
        @DisplayName("a temporary verdict leaves the mail for the next poll — not refused, not marked, no turn")
        void temporaryDefers() throws Exception {
            verdict = new MailAuthentication(MailAuthentication.Verdict.FAIL, null, "dns", true, List.of());
            EmailTestMail mail = EmailTestMail.mail();
            Instant now = Instant.now();

            assertEquals(Disposition.DEFERRED, processor.process(context(Map.of()), mail.polled(1), now));
            assertEquals(State.RECEIVED, row(mail).state());
            assertEquals("auth_temporary", row(mail).lastError());
            verify(conversations, never()).startConversation(any(), anyString(), anyString(), any());

            EmailTestMail.Polled again = mail.polled(1);
            assertEquals(Disposition.DEFERRED, processor.process(context(Map.of()), again, now.plusSeconds(60)), "not due yet");
            assertEquals(0, again.fetches.get(), "a mail that is not due is not downloaded again");

            verdict = new MailAuthentication(MailAuthentication.Verdict.ALIGNED_PASS, "supplier.com");
            assertEquals(Disposition.SETTLED, processor.process(context(Map.of()), mail.polled(1), now.plus(Duration.ofMinutes(6))));
            verify(conversations).startConversation(any(), eq(AGENT), eq("email:" + INTEGRATION + ":alice@supplier.com"), any());
        }

        @Test
        @DisplayName("an automated mail is refused as a loop even under a temporary verdict, not deferred (the digest would count it)")
        void temporaryVerdictStillRefusesLoops() throws Exception {
            verdict = new MailAuthentication(MailAuthentication.Verdict.FAIL, null, "dns", true, List.of());
            EmailTestMail mail = EmailTestMail.mail().header("Auto-Submitted: auto-generated");

            assertEquals(Disposition.SETTLED, processor.process(context(Map.of()), mail.polled(1), Instant.now()));
            assertEquals(State.REFUSED, row(mail).state());
            assertEquals("loop:auto_submitted", row(mail).lastError());
            assertEquals("refused:loop", IEmailMessageLedger.outcomeKey(row(mail).state(), row(mail).lastError()),
                    "the digest leaves loop refusals out");
            verify(conversations, never()).startConversation(any(), anyString(), anyString(), any());
        }

        @Test
        @DisplayName("requireAuthentication (the default) refuses an unauthenticated sender, and nothing is answered")
        void unauthenticatedRefused() throws Exception {
            verdict = new MailAuthentication(MailAuthentication.Verdict.NONE, null);
            EmailTestMail mail = EmailTestMail.mail();

            assertEquals(Disposition.SETTLED, processor.process(context(Map.of()), mail.polled(1), Instant.now()));
            assertEquals(State.REFUSED, row(mail).state());
            assertEquals("unauthenticated:none", row(mail).lastError());
            verify(conversations, never()).startConversation(any(), anyString(), anyString(), any());
        }

        @Test
        @DisplayName("a mail unauthenticated only for its MIME preamble is refused under its own reason and outcome")
        void multipartPreambleHasItsOwnReasonAndOutcome() throws Exception {
            verdict = new MailAuthentication(MailAuthentication.Verdict.FAIL, null, SenderAuthenticator.REFUSAL_MULTIPART_PREAMBLE, false,
                    List.of());
            EmailTestMail mail = EmailTestMail.mail();

            assertEquals(Disposition.SETTLED, processor.process(context(Map.of()), mail.polled(1), Instant.now()));

            assertEquals(State.REFUSED, row(mail).state());
            assertEquals("unauthenticated:multipart_preamble", row(mail).lastError());
            assertEquals(1.0, meters.get(EmailMetrics.INBOUND).tag("outcome", EmailMetrics.UNAUTHENTICATED_PREAMBLE).counter().count());
            assertTrue(meters.find(EmailMetrics.INBOUND).tag("outcome", EmailMetrics.UNAUTHENTICATED).counters().isEmpty(),
                    "not counted with the other authentication failures");
            verify(conversations, never()).startConversation(any(), anyString(), anyString(), any());

            // Any other failure keeps the verdict as its reason.
            verdict = new MailAuthentication(MailAuthentication.Verdict.FAIL, null, "bad signature", false, List.of());
            EmailTestMail other = EmailTestMail.mail().messageId("<other-fail@supplier.com>");
            processor.process(context(Map.of()), other.polled(2), Instant.now());
            assertEquals("unauthenticated:fail", row(other).lastError());
        }

        @Test
        @DisplayName("without requireAuthentication an unauthenticated sender runs under a one-off email-anon id, never correlated")
        void unauthenticatedAnonymous() throws Exception {
            verdict = new MailAuthentication(MailAuthentication.Verdict.PASS_UNALIGNED, "bulkmailer.example");
            var ctx = context(Map.of("requireAuthentication", "false", "correlateThreads", "true"));
            String root = "<root@supplier.com>";

            processor.process(ctx, EmailTestMail.mail().messageId(root).polled(1), Instant.now());
            processor.process(ctx, EmailTestMail.mail().header("References: " + root).polled(2), Instant.now());

            ArgumentCaptor<String> users = ArgumentCaptor.forClass(String.class);
            verify(conversations, times(2)).startConversation(any(), anyString(), users.capture(), any());
            assertTrue(users.getAllValues().get(0).startsWith("email-anon:"));
            assertTrue(users.getAllValues().get(1).startsWith("email-anon:"));
            assertNotEquals(users.getAllValues().get(0), users.getAllValues().get(1), "one-off ids");
            assertTrue(userConversations.mappings.isEmpty(), "an unauthenticated mail never maps a thread");
        }

        /** An aligned pass whose signature covers these headers only. */
        private MailAuthentication passCovering(String digest, String... covered) {
            return new MailAuthentication(MailAuthentication.Verdict.ALIGNED_PASS, "supplier.com", "verified", false, List.of(),
                    new SignedHeaders(true, Set.of(covered), List.of(), List.of(), digest));
        }

        @Test
        @DisplayName("a signed mail delivered again under a new, unsigned Message-ID is refused as a replay")
        void replayUnderNewMessageId() throws Exception {
            verdict = passCovering("d1", "from", "subject", "date");
            EmailTestMail original = EmailTestMail.mail();
            EmailTestMail replay = EmailTestMail.mail().messageId("<fresh-id@attacker.example>");

            assertEquals(Disposition.SETTLED, processor.process(context(Map.of()), original.polled(1), Instant.now()));
            assertEquals(Disposition.SETTLED, processor.process(context(Map.of()), replay.polled(2), Instant.now()));

            verify(conversations, times(1)).startConversation(any(), anyString(), anyString(), any());
            assertEquals(State.REFUSED, row(replay).state());
            assertEquals("duplicate:replayed_signature", row(replay).lastError());
        }

        @Test
        @DisplayName("a signed mail without a usable Message-ID is deduplicated on its signature: an added header or Message-ID does not make a new mail")
        void replayWithoutMessageId() throws Exception {
            // The signature "covers" message-id only in the sense that there is none:
            // both counts are zero. The ledger key is a hash of the raw bytes.
            verdict = passCovering("d5", "from", "subject", "date", "message-id");
            EmailTestMail original = EmailTestMail.mail().messageId("not an id");
            EmailTestMail withHeader = EmailTestMail.mail().messageId("not an id").header("X-Added: replay");
            EmailTestMail withId = EmailTestMail.mail().messageId("<added@attacker.example>");

            processor.process(context(Map.of()), original.polled(1), Instant.now());
            processor.process(context(Map.of()), withHeader.polled(2), Instant.now());

            verify(conversations, times(1)).startConversation(any(), anyString(), anyString(), any());
            assertTrue(ledger.findByRecipient("alice@supplier.com").stream()
                    .anyMatch(r -> "duplicate:replayed_signature".equals(r.lastError())), "the copy is refused as a replay");

            // The first delivery recorded its signature even though its id was not a signed
            // one.
            assertTrue(ledger.findByMessage(INTEGRATION, Direction.IN, EmailInboundProcessor.signatureKey("d5")).isPresent());
            // Adding a Message-ID the signature does not list leaves it uncovered.
            verdict = passCovering("d5", "from", "subject", "date");
            processor.process(context(Map.of()), withId.polled(3), Instant.now());
            verify(conversations, times(1)).startConversation(any(), anyString(), anyString(), any());
        }

        @Test
        @DisplayName("every aligned signature is claimed even when the selected one covers the Message-ID")
        void signaturesClaimedWhenTheMessageIdIsSigned() throws Exception {
            verdict = new MailAuthentication(MailAuthentication.Verdict.ALIGNED_PASS, "supplier.com", "verified", false, List.of(),
                    new SignedHeaders(true, Set.of("from", "subject", "date", "message-id"), List.of(), List.of(), List.of("s1", "s2")));
            processor.process(context(Map.of()), EmailTestMail.mail().polled(1), Instant.now());

            // A copy that verifies only under the signature that does not cover the
            // Message-ID, under a new Message-ID: no row, but the marker.
            verdict = passCovering("s2", "from", "subject", "date");
            EmailTestMail replay = EmailTestMail.mail().messageId("<other@attacker.example>");
            processor.process(context(Map.of()), replay.polled(2), Instant.now());

            verify(conversations, times(1)).startConversation(any(), anyString(), anyString(), any());
            assertEquals("duplicate:replayed_signature", row(replay).lastError());
        }

        @Test
        @DisplayName("a mail whose Message-ID looks like a signature marker cannot occupy it")
        void messageIdCannotOccupyASignatureMarker() throws Exception {
            verdict = passCovering("zz", "from", "subject", "date", "message-id");
            processor.process(context(Map.of()), EmailTestMail.mail().messageId("<dkim.m1@eddi.invalid>").polled(1), Instant.now());

            verdict = passCovering("m1", "from", "subject", "date");
            EmailTestMail genuine = EmailTestMail.mail().messageId("<genuine@supplier.com>");
            processor.process(context(Map.of()), genuine.polled(2), Instant.now());

            verify(conversations, times(2)).startConversation(any(), anyString(), anyString(), any());
            assertNotEquals("duplicate:replayed_signature", row(genuine).lastError());
        }

        @Test
        @DisplayName("an unsigned Subject saying Fwd: does not keep quoted history the integration strips")
        void unsignedForwardSubjectDoesNotKeepQuotedHistory() throws Exception {
            String body = "Here is my answer.\r\n\r\nOn Mon, 1 Jan 2024 at 10:00, Bob <bob@example.com> wrote:\r\n"
                    + "> SECRET-HISTORY line one\r\n> SECRET-HISTORY line two\r\n";
            verdict = passCovering("f1", "from", "date", "message-id");
            processor.process(context(Map.of(EmailChannelSettings.KEY_STRIP_QUOTED_HISTORY, "true")),
                    EmailTestMail.mail().subject("Fwd: invoice").body(body).polled(1), Instant.now());

            assertEquals(1, inputs.size());
            assertTrue(inputs.get(0).getInput().contains("Here is my answer."), inputs.get(0).getInput());
            assertFalse(inputs.get(0).getInput().contains("SECRET-HISTORY"), inputs.get(0).getInput());

            // Signed, the Subject still marks a forward, whose history is the content.
            verdict = passCovering("f2", "from", "subject", "date", "message-id");
            processor.process(context(Map.of(EmailChannelSettings.KEY_STRIP_QUOTED_HISTORY, "true")),
                    EmailTestMail.mail().messageId("<second@supplier.com>").subject("Fwd: invoice").body(body).polled(2), Instant.now());
            assertTrue(inputs.get(1).getInput().contains("SECRET-HISTORY"), inputs.get(1).getInput());
        }

        @Test
        @DisplayName("a replay that drops one of two aligned signatures is still refused")
        void replayDroppingASignature() throws Exception {
            verdict = new MailAuthentication(MailAuthentication.Verdict.ALIGNED_PASS, "supplier.com", "verified", false, List.of(),
                    new SignedHeaders(true, Set.of("from", "subject", "date"), List.of(), List.of(), List.of("k2", "k1")));
            processor.process(context(Map.of()), EmailTestMail.mail().polled(1), Instant.now());

            verdict = passCovering("k2", "from", "subject", "date");
            EmailTestMail replay = EmailTestMail.mail().messageId("<other@attacker.example>");
            processor.process(context(Map.of()), replay.polled(2), Instant.now());

            verify(conversations, times(1)).startConversation(any(), anyString(), anyString(), any());
            assertEquals("duplicate:replayed_signature", row(replay).lastError());
            assertTrue(ledger.findByMessage(INTEGRATION, Direction.IN, EmailInboundProcessor.signatureKey("k1")).isPresent());
        }

        @Test
        @DisplayName("a mail whose own Message-ID imitates a signature marker cannot make the signed mail a replay")
        void plantedMarkerIdDoesNotPreemptTheSignedMail() throws Exception {
            for (String planted : List.of("<dkim.d7@eddi.invalid>", "<dkim:d7>")) {
                verdict = passCovering("other-" + planted.length(), "from", "subject", "date", "message-id");
                processor.process(context(Map.of()), EmailTestMail.mail().messageId(planted).polled(planted.length()), Instant.now());
            }
            verdict = passCovering("d7", "from", "subject", "date");
            EmailTestMail genuine = EmailTestMail.mail().messageId("<genuine-7@supplier.com>");

            processor.process(context(Map.of()), genuine.polled(99), Instant.now());

            assertNotEquals("duplicate:replayed_signature", row(genuine).lastError());
            verify(conversations, times(3)).startConversation(any(), anyString(), anyString(), any());
            assertTrue(ledger.findByMessage(INTEGRATION, Direction.IN, EmailInboundProcessor.signatureKey("d7")).isPresent());
        }

        @Test
        @DisplayName("the same mail processed again after a deferral finds its own signature marker and runs")
        void ownMarkerAfterDeferral() throws Exception {
            verdict = passCovering("d2", "from", "subject", "date");
            var ctx = context(Map.of("dailyCostBudgetUsd", "1"));
            Instant now = Instant.parse("2026-11-11T10:00:00Z");
            stateStore.addSpend(INTEGRATION, "2026-11-11", 5.0, now);
            EmailTestMail mail = EmailTestMail.mail();

            assertEquals(Disposition.STOP, processor.process(ctx, mail.polled(1), now));
            assertEquals(Disposition.SETTLED, processor.process(ctx, mail.polled(1), now.plus(Duration.ofDays(1))));

            verify(conversations, times(1)).startConversation(any(), anyString(), anyString(), any());
        }

        @Test
        @DisplayName("the configured limit on plain text holds for the mail")
        @SuppressWarnings("unchecked")
        void configuredPlainTextLimit() throws Exception {
            processor.maxPlainCharacters = 10;
            processor.process(context(Map.of()), EmailTestMail.mail().body("Please find the invoice attached.").polled(1), Instant.now());

            Map<String, Object> mailMap = (Map<String, Object>) inputs.get(0).getContext().get("mail").getValue();
            assertEquals(List.of("text_truncated"), mailMap.get("anomalies"));

            processor.maxPlainCharacters = MailLimits.DEFAULT_MAX_PLAIN_CHARACTERS;
            processor.process(context(Map.of()), EmailTestMail.mail().body("Please find the invoice attached.").polled(2), Instant.now());

            mailMap = (Map<String, Object>) inputs.get(1).getContext().get("mail").getValue();
            assertEquals(List.of(), mailMap.get("anomalies"));
        }

        @Test
        @DisplayName("headers the signature does not cover neither route nor reach the agent")
        void uncoveredHeadersIgnored() throws Exception {
            verdict = passCovering("d3", "from", "date", "message-id");
            String urgent = "0c0c0c0c0c0c0c0c0c0c0c0c";
            var ctx = context(Map.of(), target("intake", AGENT), target("urgent", urgent, "urgent"));

            processor.process(ctx, EmailTestMail.mail().subject("urgent").to("invoices+urgent@contoso.com").polled(1), Instant.now());

            verify(conversations).startConversation(any(), eq(AGENT), anyString(), any());
            @SuppressWarnings("unchecked")
            Map<String, Object> mailMap = (Map<String, Object>) inputs.get(0).getContext().get("mail").getValue();
            assertEquals("", mailMap.get("subject"));
            assertEquals(List.of(), mailMap.get("to"));
        }
    }

    @Nested
    @DisplayName("guards")
    class Guards {

        @Test
        @DisplayName("loop: an auto-reply is refused, counted and never answered")
        void autoReply() throws Exception {
            EmailTestMail mail = EmailTestMail.mail().header("Auto-Submitted: auto-replied");
            assertEquals(Disposition.SETTLED, processor.process(context(Map.of()), mail.polled(1), Instant.now()));
            assertEquals("loop:auto_submitted", row(mail).lastError());
            verify(conversations, never()).startConversation(any(), anyString(), anyString(), any());
        }

        @Test
        @DisplayName("loop: another integration's address, and a reply to mail EDDI sent")
        void otherIntegrationAndReplyToEddi() throws Exception {
            EmailTestMail fromOrders = EmailTestMail.mail().from("orders@contoso.com");
            processor.process(context(Map.of()), fromOrders.polled(1), Instant.now());
            assertEquals("loop:other_integration", row(fromOrders).lastError());

            Instant now = Instant.now();
            ledger.insertIfAbsent(new LedgerEntry("n-1", "system", Kind.NOTIFY, Direction.OUT, "<eddi.123@contoso.com>", "c", "p", "notify:x",
                    "approver@contoso.com", State.SENT, 1, null, null, null, null, now, now, now.plus(Duration.ofDays(1))));
            EmailTestMail reply = EmailTestMail.mail().header("In-Reply-To: <eddi.123@contoso.com>");
            processor.process(context(Map.of()), reply.polled(2), now);
            assertEquals("loop:refers_to_eddi_mail", row(reply).lastError());
            verify(conversations, never()).startConversation(any(), anyString(), anyString(), any());
        }

        @Test
        @DisplayName("a mail that was put on hold meanwhile is not refused: no audit entry says so")
        void heldMeanwhile() {
            AuditLedgerService audit = mock(AuditLedgerService.class);
            when(audit.isEnabled()).thenReturn(true);
            when(audits.isResolvable()).thenReturn(true);
            when(audits.get()).thenReturn(audit);
            EmailTestMail mail = EmailTestMail.mail();
            Instant now = Instant.now();
            when(pseudonymizer.pseudonymFor(any())).thenReturn("p");
            when(authenticator.authenticate(any(), any(), any(), any()))
                    .thenReturn(new MailAuthentication(MailAuthentication.Verdict.FAIL, null, "dns", true, List.of())).thenAnswer(invocation -> {
                        assertTrue(ledger.transitionReview(row(mail).id(), State.RECEIVED, State.HELD, "held:not_allowlisted", null, null,
                                now.plus(Duration.ofDays(1)), "held:not_allowlisted", now));
                        return new MailAuthentication(MailAuthentication.Verdict.FAIL, null);
                    });
            processor.process(context(Map.of()), mail.polled(1), now);

            assertEquals(Disposition.SETTLED, processor.process(context(Map.of()), mail.polled(1), now.plus(Duration.ofHours(2))));

            assertEquals(State.HELD, row(mail).state());
            verify(audit, never()).submit(any());
            assertTrue(meters.find(EmailMetrics.INBOUND).tag("outcome", EmailMetrics.UNAUTHENTICATED).counters().isEmpty());
        }

        @Test
        @DisplayName("a refusal is audited by reason category, with the sender only as domain and keyed pseudonym")
        void refusalAudited() {
            AuditLedgerService audit = mock(AuditLedgerService.class);
            when(audit.isEnabled()).thenReturn(true);
            when(audits.isResolvable()).thenReturn(true);
            when(audits.get()).thenReturn(audit);
            when(pseudonymizer.pseudonymFor("alice@supplier.com")).thenReturn("gdpr-erased:k1:alice");

            processor.process(context(Map.of("senderAllowlist", "*@other.com")), EmailTestMail.mail().polled(1), Instant.now());

            ArgumentCaptor<AuditEntry> entry = ArgumentCaptor.forClass(AuditEntry.class);
            verify(audit).submit(entry.capture());
            assertEquals("email.inbound", entry.getValue().taskId());
            assertEquals("blocked", entry.getValue().output().get("reason"));
            assertEquals("supplier.com", entry.getValue().output().get("senderDomain"));
            assertEquals("gdpr-erased:k1:alice", entry.getValue().output().get("senderPseudonym"), "the keyed pseudonym HITL notifications use");
            assertFalse(entry.getValue().output().containsKey("senderHash"), "no unkeyed hash a list of candidate addresses could confirm");
            assertFalse(entry.getValue().output().toString().contains("alice@"), "no address in the write-once audit ledger");
        }

        @Test
        @DisplayName("the pseudonym in the audit is that of the address as it is compared")
        void refusalPseudonymOfTheSameAddress() {
            String kelvinSign = Character.toString(0x212A);
            AuditLedgerService audit = mock(AuditLedgerService.class);
            when(audit.isEnabled()).thenReturn(true);
            when(audits.isResolvable()).thenReturn(true);
            when(audits.get()).thenReturn(audit);

            processor.process(context(Map.of("senderAllowlist", "*@other.com")), EmailTestMail.mail().from(kelvinSign + "IM@Supplier.com").polled(1),
                    Instant.now());

            verify(pseudonymizer).pseudonymFor(kelvinSign + "im@supplier.com");
        }

        @Test
        @DisplayName("the integration's own address is always refused")
        void ownAddress() throws Exception {
            EmailTestMail mail = EmailTestMail.mail().from("invoices@contoso.com");
            processor.process(context(Map.of()), mail.polled(1), Instant.now());
            assertEquals(State.REFUSED, row(mail).state());
            assertTrue(row(mail).lastError().startsWith("loop:own_address"));
        }

        @Test
        @DisplayName("allowlist and blocklist")
        void lists() throws Exception {
            EmailTestMail stranger = EmailTestMail.mail().from("eve@elsewhere.com");
            processor.process(context(Map.of("senderAllowlist", "*@supplier.com")), stranger.polled(1), Instant.now());
            assertEquals("blocked:not_allowlisted", row(stranger).lastError());

            EmailTestMail blocked = EmailTestMail.mail().from("spam@supplier.com");
            processor.process(context(Map.of("senderAllowlist", "*@supplier.com", "senderBlocklist", "spam@supplier.com")), blocked.polled(2),
                    Instant.now());
            assertEquals("blocked:blocklist", row(blocked).lastError());

            EmailTestMail welcome = EmailTestMail.mail().from("bob@supplier.com");
            assertEquals(Disposition.SETTLED,
                    processor.process(context(Map.of("senderAllowlist", "*@supplier.com")), welcome.polled(3), Instant.now()));
            assertEquals(State.TURN_SUBMITTED, row(welcome).state());
        }

        @Test
        @DisplayName("an oversize mail is refused from RFC822.SIZE, before it is downloaded")
        void oversize() {
            EmailTestMail mail = EmailTestMail.mail();
            EmailTestMail.Polled polled = mail.polled(1);
            polled.reportedSize = 10_000_000;

            assertEquals(Disposition.SETTLED, processor.process(context(Map.of("maxMessageBytes", "5000")), polled, Instant.now()));
            assertEquals(0, polled.fetches.get());
            assertEquals("too_large", row(mail).lastError());
        }

        @Test
        @DisplayName("a mail deleted between listing and fetching is settled as gone; any other fetch failure is deferred")
        void goneIsSettledFetchIsDeferred() {
            EmailTestMail gone = EmailTestMail.mail();
            EmailTestMail.Polled deleted = gone.polled(1);
            deleted.failFetch = MailboxException.Category.GONE;
            assertEquals(Disposition.SETTLED, processor.process(context(Map.of()), deleted, Instant.now()));
            assertEquals("gone", row(gone).lastError());

            EmailTestMail flaky = EmailTestMail.mail();
            EmailTestMail.Polled failing = flaky.polled(2);
            failing.failFetch = MailboxException.Category.FETCH;
            assertEquals(Disposition.DEFERRED, processor.process(context(Map.of()), failing, Instant.now()));
        }
    }

    @Nested
    @DisplayName("budgets")
    class Budgets {

        @Test
        @DisplayName("the per-sender daily limit defers further mail to the next UTC day and notifies the owners")
        void perSender() throws Exception {
            var ctx = context(Map.of("maxTurnsPerSenderPerDay", "1"));
            // midday UTC, so the next UTC day is hours away whenever the test runs
            Instant now = Instant.now().truncatedTo(ChronoUnit.DAYS).plus(Duration.ofHours(12));
            processor.process(ctx, EmailTestMail.mail().polled(1), now);
            EmailTestMail second = EmailTestMail.mail();

            assertEquals(Disposition.DEFERRED, processor.process(ctx, second.polled(2), now));
            assertEquals("throttled", row(second).lastError());
            assertEquals(now.truncatedTo(ChronoUnit.DAYS).plus(Duration.ofDays(1)), row(second).nextAttemptAt());
            verify(ownerNotifier).notifyOnce(eq(INTEGRATION), any(), any(), eq(EmailOwnerNotifier.Reason.THROTTLED), any());
            verify(conversations, times(1)).startConversation(any(), anyString(), anyString(), any());
        }

        @Test
        @DisplayName("maxTurnsPerDay counts all senders together: the next mail waits without ending the batch, and the owners are told")
        void allSenders() throws Exception {
            var ctx = context(Map.of("maxTurnsPerDay", "2"));
            Instant now = Instant.now().truncatedTo(ChronoUnit.DAYS).plus(Duration.ofHours(12));
            processor.process(ctx, EmailTestMail.mail().polled(1), now);
            assertFalse(processor.dailyTurnsUsedUp(ctx, now));
            processor.process(ctx, EmailTestMail.mail().from("bob@supplier.com").polled(2), now);
            assertTrue(processor.dailyTurnsUsedUp(ctx, now));
            EmailTestMail third = EmailTestMail.mail().from("carol@supplier.com");

            assertEquals(Disposition.DEFERRED, processor.process(ctx, third.polled(3), now));

            assertEquals(State.RECEIVED, row(third).state(), "it waits");
            assertEquals("daily_limit", row(third).lastError());
            EmailTestMail.Polled due = third.polled(3);
            assertEquals(Disposition.DEFERRED, processor.process(ctx, due, now.plus(Duration.ofMinutes(16))));
            assertEquals(0, due.fetches.get(), "it is not fetched again while the limit is reached");
            verify(ownerNotifier, times(3)).notifyOnce(eq(INTEGRATION), any(), any(), eq(EmailOwnerNotifier.Reason.DAILY_TURNS), any());
            assertEquals(2, inputs.size());

            assertEquals(Disposition.SETTLED, processor.process(ctx, third.polled(3), now.plus(Duration.ofDays(1))));
            assertEquals(3, inputs.size(), "it runs on the next day");
        }

        @Test
        @DisplayName("a spent daily cost budget stops the batch and leaves the mail for later")
        void dailyBudget() throws Exception {
            Instant now = Instant.now();
            stateStore.addSpend(INTEGRATION, EmailInboundProcessor.startOfUtcDay(now).toString().substring(0, 10), 5.0, now);
            EmailTestMail mail = EmailTestMail.mail();

            assertEquals(Disposition.STOP, processor.process(context(Map.of("dailyCostBudgetUsd", "5")), mail.polled(1), now));
            assertEquals(State.RECEIVED, row(mail).state());
            verify(conversations, never()).startConversation(any(), anyString(), anyString(), any());
            verify(ownerNotifier).notifyOnce(eq(INTEGRATION), any(), any(), eq(EmailOwnerNotifier.Reason.BUDGET), any());
        }

        @Test
        @DisplayName("a tenant quota refusal gives the claim back and stops the batch")
        void quota() throws Exception {
            when(conversations.startConversation(any(), anyString(), anyString(), any())).thenThrow(new QuotaExceededException("tenant over quota"));
            EmailTestMail mail = EmailTestMail.mail();

            assertEquals(Disposition.STOP, processor.process(context(Map.of()), mail.polled(1), Instant.now()));
            assertEquals(State.RECEIVED, row(mail).state());
            assertEquals("quota", row(mail).lastError());
        }

        @Test
        @DisplayName("a turn refused after its conversation started is retried in that conversation: CONVERSATION_START runs once")
        void retryAfterStartReusesTheConversation() throws Exception {
            AtomicInteger says = new AtomicInteger();
            doAnswer(invocation -> {
                if (says.incrementAndGet() == 1) {
                    throw new QuotaExceededException("tenant over its API-call rate");
                }
                sayConversations.add(invocation.getArgument(0));
                handlers.add(invocation.getArgument(6));
                return null;
            }).when(conversations).say(anyString(), any(), any(), anyList(), any(InputData.class), anyBoolean(),
                    any(ConversationResponseHandler.class));
            EmailTestMail mail = EmailTestMail.mail();
            Instant now = Instant.now();

            assertEquals(Disposition.STOP, processor.process(context(Map.of()), mail.polled(1), now));
            assertEquals(State.RECEIVED, row(mail).state());
            assertEquals("conv-1", row(mail).conversationId());

            assertEquals(Disposition.SETTLED, processor.process(context(Map.of()), mail.polled(1), now.plus(Duration.ofMinutes(6))));
            verify(conversations, times(1)).startConversation(any(), anyString(), anyString(), any());
            assertEquals(List.of("conv-1"), sayConversations);
            assertEquals(State.TURN_SUBMITTED, row(mail).state());
        }

        @Test
        @DisplayName("another sender's mail with the Message-ID of a mail waiting for its retry gets a row and a conversation of its own")
        void foreignMailWithAWaitingMessageIdIsNotTheWaitingMail() throws Exception {
            AtomicInteger says = new AtomicInteger();
            doAnswer(invocation -> {
                if (says.incrementAndGet() == 1) {
                    throw new QuotaExceededException("tenant over its API-call rate");
                }
                sayConversations.add(invocation.getArgument(0));
                inputs.add(invocation.getArgument(4));
                return null;
            }).when(conversations).say(anyString(), any(), any(), anyList(), any(InputData.class), anyBoolean(),
                    any(ConversationResponseHandler.class));
            String messageId = "<waiting-" + System.nanoTime() + "@supplier.com>";
            EmailTestMail mail = EmailTestMail.mail().messageId(messageId);
            Instant now = Instant.now();
            assertEquals(Disposition.STOP, processor.process(context(Map.of()), mail.polled(1), now));
            assertEquals("conv-1", row(mail).conversationId());

            EmailTestMail forged = EmailTestMail.mail().messageId(messageId).from("mallory@supplier.com");
            assertEquals(Disposition.SETTLED, processor.process(context(Map.of()), forged.polled(2), now.plus(Duration.ofMinutes(6))));
            assertFalse(sayConversations.contains("conv-1"), "the foreign mail did not reach the waiting mail's conversation");
            assertEquals(1, sayConversations.size());
            assertEquals(State.RECEIVED, row(mail).state());

            assertEquals(Disposition.SETTLED, processor.process(context(Map.of()), mail.polled(1), now.plus(Duration.ofMinutes(7))));
            assertEquals("conv-1", sayConversations.getLast());
        }

        @Test
        @DisplayName("a retry whose earlier conversation has ended since starts a new one")
        void retryAfterStartEndedConversation() throws Exception {
            AtomicInteger says = new AtomicInteger();
            doAnswer(invocation -> {
                if (says.incrementAndGet() == 1) {
                    throw new QuotaExceededException("tenant over its API-call rate");
                }
                sayConversations.add(invocation.getArgument(0));
                return null;
            }).when(conversations).say(anyString(), any(), any(), anyList(), any(InputData.class), anyBoolean(),
                    any(ConversationResponseHandler.class));
            EmailTestMail mail = EmailTestMail.mail();
            Instant now = Instant.now();
            processor.process(context(Map.of()), mail.polled(1), now);
            when(conversations.getConversationState("conv-1")).thenReturn(ConversationState.ENDED);

            assertEquals(Disposition.SETTLED, processor.process(context(Map.of()), mail.polled(1), now.plus(Duration.ofMinutes(6))));
            assertEquals(List.of("conv-2"), sayConversations);
        }
    }

    @Nested
    @DisplayName("threads (correlateThreads)")
    class Threads {

        @Test
        @DisplayName("hijack guard, identityMode integration: a continuation from someone else starts their own conversation")
        void hijackSharedIdentity() throws Exception {
            var ctx = context(Map.of("correlateThreads", "true", "identityMode", "integration"));
            assertHijackGuard(ctx);
        }

        @Test
        @DisplayName("hijack guard, identityMode perSender")
        void hijackPerSender() throws Exception {
            assertHijackGuard(context(Map.of("correlateThreads", "true")));
        }

        private void assertHijackGuard(IntegrationContext ctx) throws Exception {
            String root = "<root-" + System.nanoTime() + "@supplier.com>";
            processor.process(ctx, EmailTestMail.mail().messageId(root).polled(1), Instant.now());
            handlers.get(0).onComplete(snapshot(ConversationState.READY, 0));

            // Mallory knows the Message-ID (it travels in every forward) and sends a
            // "correction".
            processor.process(ctx, EmailTestMail.mail().from("mallory@supplier.com").header("References: " + root).polled(2), Instant.now());
            // Alice really continues her thread.
            processor.process(ctx, EmailTestMail.mail().header("In-Reply-To: " + root).header("References: " + root).polled(3), Instant.now());

            assertEquals(List.of("conv-1", "conv-2", "conv-1"), sayConversations);
        }

        @Test
        @DisplayName("a Gmail-shaped reply (In-Reply-To/References not signed) still continues its sender's conversation")
        void gmailReplyContinues() throws Exception {
            // Gmail's h=: no in-reply-to, no references, no content-type.
            verdict = new MailAuthentication(MailAuthentication.Verdict.ALIGNED_PASS, "supplier.com", "verified", false, List.of(),
                    new SignedHeaders(true, Set.of("mime-version", "date", "message-id", "subject", "from", "to", "cc", "reply-to"), List.of(),
                            List.of(), "g1"));
            var ctx = context(Map.of("correlateThreads", "true"));
            String root = "<root-gmail@supplier.com>";
            processor.process(ctx, EmailTestMail.mail().messageId(root).polled(1), Instant.now());
            handlers.get(0).onComplete(snapshot(ConversationState.READY, 0));

            // The reply is another mail, with a signature of its own: every aligned
            // signature is claimed as a replay key, so one digest for both would read as
            // a replay of the first.
            verdict = new MailAuthentication(MailAuthentication.Verdict.ALIGNED_PASS, "supplier.com", "verified", false, List.of(),
                    new SignedHeaders(true, Set.of("mime-version", "date", "message-id", "subject", "from", "to", "cc", "reply-to"), List.of(),
                            List.of(), "g2"));
            processor.process(ctx, EmailTestMail.mail().header("In-Reply-To: " + root).header("References: " + root).polled(2), Instant.now());

            assertEquals(List.of("conv-1", "conv-1"), sayConversations);
        }

        @Test
        @DisplayName("each mail is its own conversation by default")
        void defaultNewConversation() throws Exception {
            String root = "<r@supplier.com>";
            processor.process(context(Map.of()), EmailTestMail.mail().messageId(root).polled(1), Instant.now());
            processor.process(context(Map.of()), EmailTestMail.mail().header("References: " + root).polled(2), Instant.now());
            assertEquals(List.of("conv-1", "conv-2"), sayConversations);
        }
    }

    @Nested
    @DisplayName("addressing, mentions and per-target rules (email v2 plan §7)")
    class Addressing {

        static final String FINANCE = "0f0f0f0f0f0f0f0f0f0f0f0f";
        static final String LEGAL = "0e0e0e0e0e0e0e0e0e0e0e0e";

        ChannelTarget finance;
        ChannelTarget legal;

        @BeforeEach
        void targets() {
            finance = target("finance", FINANCE, "money");
            finance.setMentions(List.of("finance"));
            finance.setAddresses(List.of("invoices+finance@contoso.com"));
            legal = target("legal", LEGAL);
            legal.setMentions(List.of("legal"));
        }

        IntegrationContext addressedContext(Map<String, String> extra) {
            Map<String, String> all = new HashMap<>(extra);
            all.put("actWhen", "addressed");
            return context(all, target("intake", AGENT), finance, legal);
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> mailContext(int turn) {
            return (Map<String, Object>) inputs.get(turn).getContext().get("mail").getValue();
        }

        /**
         * An aligned pass whose signature covers these headers, with these signed To /
         * Cc instances.
         */
        MailAuthentication signed(List<String> to, List<String> cc, String... covered) {
            return new MailAuthentication(MailAuthentication.Verdict.ALIGNED_PASS, "supplier.com", "verified", false, List.of(),
                    new SignedHeaders(true, Set.of(covered), to.stream().map(a -> new MailAddress(a, null)).toList(),
                            cc.stream().map(a -> new MailAddress(a, null)).toList(), "sig-" + System.nanoTime()));
        }

        @Test
        @DisplayName("actWhen addressed: EDDI only in Cc of a human thread runs nothing and is recorded not_addressed")
        void ccOnlyNotAddressed() throws Exception {
            EmailTestMail mail = EmailTestMail.mail().to("carol@supplier.com").header("Cc: invoices@contoso.com");

            assertEquals(Disposition.SETTLED, processor.process(addressedContext(Map.of()), mail.polled(1), Instant.now()));

            assertEquals(State.REFUSED, row(mail).state());
            assertEquals("not_addressed", row(mail).lastError());
            verify(conversations, never()).startConversation(any(), anyString(), anyString(), any());
        }

        @Test
        @DisplayName("actWhen always (the default): the same mail runs as before")
        void alwaysUnchanged() throws Exception {
            EmailTestMail mail = EmailTestMail.mail().to("carol@supplier.com").header("Cc: invoices@contoso.com");
            processor.process(context(Map.of(), target("intake", AGENT), finance, legal), mail.polled(1), Instant.now());
            verify(conversations).startConversation(any(), eq(AGENT), anyString(), any());
            assertEquals(Map.of("addressed", false, "why", "none"), mailContext(0).get("addressing"));
        }

        @Test
        @DisplayName("not_addressed comes after the allowlist and authentication, so their reasons win")
        void refusalsWinOverNotAddressed() throws Exception {
            EmailTestMail stranger = EmailTestMail.mail().from("eve@elsewhere.com").to("carol@supplier.com");
            processor.process(addressedContext(Map.of("senderAllowlist", "*@supplier.com")), stranger.polled(1), Instant.now());
            assertEquals("blocked:not_allowlisted", row(stranger).lastError());

            verdict = new MailAuthentication(MailAuthentication.Verdict.NONE, null);
            EmailTestMail unauthenticated = EmailTestMail.mail().to("carol@supplier.com");
            processor.process(addressedContext(Map.of()), unauthenticated.polled(2), Instant.now());
            assertEquals("unauthenticated:none", row(unauthenticated).lastError());
        }

        @Test
        @DisplayName("not_addressed comes before the budgets: refused at once, not held for tomorrow, and no turn counted")
        void notAddressedBeforeBudget() throws Exception {
            Instant now = Instant.parse("2026-11-19T10:00:00Z");
            stateStore.addSpend(INTEGRATION, "2026-11-19", 5.0, now);
            EmailTestMail mail = EmailTestMail.mail().to("carol@supplier.com");

            assertEquals(Disposition.SETTLED, processor.process(addressedContext(Map.of("dailyCostBudgetUsd", "1")), mail.polled(1), now));

            assertEquals("not_addressed", row(mail).lastError());
            verify(ownerNotifier, never()).notifyOnce(anyString(), any(), any(), any(), any());
            assertEquals(0, ledger.countInboundTurns(INTEGRATION, "alice@supplier.com", now.minus(Duration.ofDays(1))));
        }

        @Test
        @DisplayName("@finance in the sender's own text routes to finance and addresses EDDI; the context says why and how")
        void mentionRoutes() throws Exception {
            EmailTestMail mail = EmailTestMail.mail().to("carol@supplier.com").header("Cc: invoices@contoso.com")
                    .body("@finance please book this one.\n\nThanks, Alice");

            processor.process(addressedContext(Map.of()), mail.polled(1), Instant.now());

            verify(conversations).startConversation(any(), eq(FINANCE), anyString(), any());
            assertEquals(Map.of("addressed", true, "why", "mention"), mailContext(0).get("addressing"));
            assertEquals(Map.of("target", "finance", "source", "mention", "alsoAddressed", List.of()), mailContext(0).get("route"));
            assertTrue(inputs.get(0).getInput().contains("@finance please book"), "the mention never changes the text");
        }

        @Test
        @DisplayName("the same mention inside quoted history, an inline-quoted line or a signature neither routes nor addresses")
        void quotedMentionIgnored() throws Exception {
            var ctx = addressedContext(Map.of());
            EmailTestMail quoted = EmailTestMail.mail().to("carol@supplier.com").header("Cc: invoices@contoso.com")
                    .body("Agreed.\n\nOn Tue, 17 Nov 2026 at 10:15, Bob <bob@supplier.com> wrote:\n> @finance please book\n");
            EmailTestMail inline = EmailTestMail.mail().to("carol@supplier.com").header("Cc: invoices@contoso.com")
                    .body("> @finance please book\nok");
            EmailTestMail signature = EmailTestMail.mail().to("carol@supplier.com").header("Cc: invoices@contoso.com")
                    .body("Thanks.\n-- \nAlice\nFollow @finance");

            processor.process(ctx, quoted.polled(1), Instant.now());
            processor.process(ctx, inline.polled(2), Instant.now());
            processor.process(ctx, signature.polled(3), Instant.now());

            assertEquals("not_addressed", row(quoted).lastError());
            assertEquals("not_addressed", row(inline).lastError());
            assertEquals("not_addressed", row(signature).lastError());
            verify(conversations, never()).startConversation(any(), anyString(), anyString(), any());
        }

        @Test
        @DisplayName("signed view: an unsigned To prepended to a replayed signed mail does not make it addressed")
        void unsignedToDoesNotAddress() throws Exception {
            verdict = signed(List.of("carol@supplier.com"), List.of(), "from", "date", "message-id", "subject", "to", "cc");
            EmailTestMail replay = EmailTestMail.mail().to("carol@supplier.com").header("To: invoices@contoso.com");

            processor.process(addressedContext(Map.of()), replay.polled(1), Instant.now());

            assertEquals("not_addressed", row(replay).lastError());
            verify(conversations, never()).startConversation(any(), anyString(), anyString(), any());
        }

        /**
         * What a signer covers that leaves To and Cc out of h= (an Outlook-shaped
         * list).
         */
        private static final String[] NO_TO_SIGNED = {"from", "date", "subject", "message-id", "content-type", "mime-version"};

        @Test
        @DisplayName("a signer that does not cover To: a plus-tag or target address in To routes nothing, the default target runs")
        void signerOmittingToRoutesToTheDefault() throws Exception {
            var ctx = context(Map.of(), target("intake", AGENT), finance, legal);
            verdict = signed(List.of(), List.of(), NO_TO_SIGNED);

            processor.process(ctx, EmailTestMail.mail().to("invoices+finance@contoso.com").polled(1), Instant.now());

            verify(conversations).startConversation(any(), eq(AGENT), anyString(), any());
            assertEquals("default", ((Map<?, ?>) mailContext(0).get("route")).get("source"));
            assertEquals(List.of(), mailContext(0).get("to"), "the agent sees no To the signature does not cover");
        }

        @Test
        @DisplayName("a signer that does not cover To: with actWhen addressed its first mail To the mailbox is not addressed")
        void signerOmittingToIsNotAddressedByTo() throws Exception {
            verdict = signed(List.of(), List.of(), NO_TO_SIGNED);
            EmailTestMail first = EmailTestMail.mail().to("invoices@contoso.com");

            processor.process(addressedContext(Map.of()), first.polled(1), Instant.now());

            assertEquals("not_addressed", row(first).lastError());
            verify(conversations, never()).startConversation(any(), anyString(), anyString(), any());
        }

        @Test
        @DisplayName("signed view: the same To, signed, does address it (the test above fails for the right reason)")
        void signedToAddresses() throws Exception {
            verdict = signed(List.of("carol@supplier.com", "invoices@contoso.com"), List.of(), "from", "date", "message-id", "subject", "to");
            EmailTestMail mail = EmailTestMail.mail().to("carol@supplier.com").header("To: invoices@contoso.com");

            processor.process(addressedContext(Map.of()), mail.polled(1), Instant.now());

            verify(conversations).startConversation(any(), eq(AGENT), anyString(), any());
            assertEquals(Map.of("addressed", true, "why", "to_thread_start"), mailContext(0).get("addressing"));
        }

        @Test
        @DisplayName("signed view: an unsigned To or Cc naming a target's address routes nothing")
        void unsignedAddressDoesNotRoute() throws Exception {
            var ctx = context(Map.of(), target("intake", AGENT), finance, legal);
            verdict = signed(List.of("invoices@contoso.com"), List.of(), "from", "date", "message-id", "subject", "to", "cc");
            processor.process(ctx, EmailTestMail.mail().header("To: invoices+finance@contoso.com").polled(1), Instant.now());
            // A signature of its own: the same signature twice is a replay, refused since
            // every
            // verifying signature is claimed.
            verdict = signed(List.of("invoices@contoso.com"), List.of(), "from", "date", "message-id", "subject", "to", "cc");
            processor.process(ctx, EmailTestMail.mail().header("Cc: invoices+finance@contoso.com").polled(2), Instant.now());

            ArgumentCaptor<String> agents = ArgumentCaptor.forClass(String.class);
            verify(conversations, times(2)).startConversation(any(), agents.capture(), anyString(), any());
            assertEquals(List.of(AGENT, AGENT), agents.getAllValues());
            assertEquals(List.of("invoices@contoso.com"), mailContext(0).get("to"), "the agent sees the signed To only");
            assertEquals(List.of(), mailContext(1).get("cc"));
        }

        @Test
        @DisplayName("signed view: the same address, signed in Cc, routes to the target by address")
        void signedCcRoutes() throws Exception {
            var ctx = context(Map.of(), target("intake", AGENT), finance, legal);
            verdict = signed(List.of("invoices@contoso.com"), List.of("invoices+finance@contoso.com"), "from", "date", "message-id", "subject", "to",
                    "cc");
            processor.process(ctx, EmailTestMail.mail().header("Cc: invoices+finance@contoso.com").polled(1), Instant.now());

            verify(conversations).startConversation(any(), eq(FINANCE), anyString(), any());
            assertEquals("address_cc", ((Map<?, ?>) mailContext(0).get("route")).get("source"));
        }

        @Test
        @DisplayName("signed view: an unsigned Subject carrying a trigger word routes nothing")
        void unsignedSubjectDoesNotRoute() throws Exception {
            var ctx = context(Map.of(), target("intake", AGENT), finance, legal);
            verdict = signed(List.of("invoices@contoso.com"), List.of(), "from", "date", "message-id", "to", "cc");
            processor.process(ctx, EmailTestMail.mail().subject("money").polled(1), Instant.now());

            verify(conversations).startConversation(any(), eq(AGENT), anyString(), any());
            assertEquals("default", ((Map<?, ?>) mailContext(0).get("route")).get("source"));
        }

        @Test
        @DisplayName("allowedSenders: a sender not on a target's list is refused, never rerouted to the default")
        void targetNotAllowedWithoutFallback() throws Exception {
            finance.setAllowedSenders(List.of("*@trusted.com"));
            EmailTestMail mail = EmailTestMail.mail().body("@finance please");

            processor.process(context(Map.of(), target("intake", AGENT), finance, legal), mail.polled(1), Instant.now());

            assertEquals(State.REFUSED, row(mail).state());
            assertEquals("blocked:target_not_allowed", row(mail).lastError());
            verify(conversations, never()).startConversation(any(), anyString(), anyString(), any());
        }

        @Test
        @DisplayName("allowedSenders applies to the default target too, and lets a matching sender through")
        void allowedSendersOnDefault() throws Exception {
            var intake = target("intake", AGENT);
            intake.setAllowedSenders(List.of("*@supplier.com"));
            processor.process(context(Map.of(), intake, finance), EmailTestMail.mail().polled(1), Instant.now());
            verify(conversations).startConversation(any(), eq(AGENT), anyString(), any());

            intake.setAllowedSenders(List.of("boss@supplier.com"));
            EmailTestMail other = EmailTestMail.mail();
            processor.process(context(Map.of(), intake, finance), other.polled(2), Instant.now());
            assertEquals("blocked:target_not_allowed", row(other).lastError());
        }

        @Test
        @DisplayName("allowedSenders requires authentication: an unauthenticated From that matches is refused")
        void allowedSendersNeedAuthentication() throws Exception {
            verdict = new MailAuthentication(MailAuthentication.Verdict.NONE, null);
            var intake = target("intake", AGENT);
            intake.setAllowedSenders(List.of("*@supplier.com"));
            EmailTestMail mail = EmailTestMail.mail();

            processor.process(context(Map.of("requireAuthentication", "false"), intake), mail.polled(1), Instant.now());

            assertEquals("blocked:target_not_allowed", row(mail).lastError());
            verify(conversations, never()).startConversation(any(), anyString(), anyString(), any());
        }

        @Test
        @DisplayName("mail from an alias is the integration's own: refused like mail from its address")
        void aliasIsOwn() throws Exception {
            EmailTestMail mail = EmailTestMail.mail().from("ap@contoso.com");
            processor.process(context(Map.of("aliases", "ap@contoso.com")), mail.polled(1), Instant.now());
            assertEquals("loop:own_address", row(mail).lastError());
        }

        @Nested
        @DisplayName("continuations (conversation mode)")
        class Continuations {

            static final String REPLY_ID = "<eddi.reply-1@contoso.com>";

            IntegrationContext conversationContext(ChannelTarget... targets) {
                return context(Map.of("mode", "conversation", "smtpHost", "smtp.contoso.com"), targets);
            }

            /**
             * Agent AGENT's conversation conv-A, started by alice, which EDDI answered with
             * REPLY_ID.
             */
            void existingConversation() throws Exception {
                Instant now = Instant.now();
                ledger.insertIfAbsent(new LedgerEntry("in-1", INTEGRATION, Kind.TRIGGER, Direction.IN, "<first@supplier.com>", "conv-A", null, "k-in",
                        "alice@supplier.com", State.DONE, 1, null, null, null, null, now, now, now.plus(Duration.ofDays(30))));
                ledger.insertIfAbsent(new LedgerEntry("out-1", INTEGRATION, Kind.REPLY, Direction.OUT, REPLY_ID, "conv-A", null, "k-out",
                        "alice@supplier.com", State.SENT, 1, null, null, null, null, now, now, now.plus(Duration.ofDays(30))));
                var owner = new SimpleConversationMemorySnapshot();
                owner.setAgentId(AGENT);
                when(conversations.readConversation(eq("conv-A"), any(), any(), any())).thenReturn(owner);
            }

            @Test
            @DisplayName("a reply to agent A's mail mentioning @legal runs in A's conversation, recording the refused redirect")
            void redirectRefused() throws Exception {
                existingConversation();
                EmailTestMail mail = EmailTestMail.mail().header("In-Reply-To: " + REPLY_ID).body("@legal can you check this?");

                assertEquals(Disposition.SETTLED,
                        processor.process(conversationContext(target("intake", AGENT), finance, legal), mail.polled(1), Instant.now()));

                verify(conversations, never()).startConversation(any(), anyString(), anyString(), any());
                assertEquals(List.of("conv-A"), sayConversations);
                @SuppressWarnings("unchecked")
                Map<String, Object> route = (Map<String, Object>) mailContext(0).get("route");
                assertEquals("legal", route.get("redirectRefused"));
                assertEquals("mention", route.get("source"));
                handlers.get(0).onComplete(snapshot(ConversationState.READY, 0));
                assertEquals(State.DONE, row(mail).state(), "the mail log shows it done");
            }

            @Test
            @DisplayName("a reply without explicit addressing records no redirect")
            void noRedirectBySubject() throws Exception {
                existingConversation();
                EmailTestMail mail = EmailTestMail.mail().header("In-Reply-To: " + REPLY_ID).subject("Re: money");

                processor.process(conversationContext(target("intake", AGENT), finance, legal), mail.polled(1), Instant.now());

                assertEquals(List.of("conv-A"), sayConversations);
                assertFalse(((Map<?, ?>) mailContext(0).get("route")).containsKey("redirectRefused"));
            }

            @Test
            @DisplayName("a mention of a GROUP target in A's thread still continues A's conversation, never starts a discussion")
            void groupMentionContinues() throws Exception {
                existingConversation();
                var panel = target("panel", "0d0d0d0d0d0d0d0d0d0d0d0d");
                panel.setType(ChannelTarget.TargetType.GROUP);
                panel.setMentions(List.of("panel"));
                EmailTestMail mail = EmailTestMail.mail().header("In-Reply-To: " + REPLY_ID).body("@panel thoughts?");

                processor.process(conversationContext(target("intake", AGENT), panel), mail.polled(1), Instant.now());

                assertEquals(List.of("conv-A"), sayConversations);
                verify(groups, never()).startAndDiscussAsync(anyString(), anyString(), anyString(), any());
            }

            @Test
            @DisplayName("the owner's allowedSenders apply to a continuation even when the routed target allows the sender")
            void ownerAllowedSendersApply() throws Exception {
                existingConversation();
                var intake = target("intake", AGENT);
                intake.setAllowedSenders(List.of("boss@supplier.com"));
                EmailTestMail mail = EmailTestMail.mail().header("In-Reply-To: " + REPLY_ID).body("@legal please");

                processor.process(conversationContext(intake, finance, legal), mail.polled(1), Instant.now());

                assertEquals("blocked:target_not_allowed", row(mail).lastError());
                assertEquals(List.of(), sayConversations);
            }

            @Test
            @DisplayName("with two targets for the owner agent, a plain reply runs when either admits the sender, even if the routed one does not")
            void ownerAnyTargetAdmits() throws Exception {
                existingConversation();
                var first = target("first", AGENT);
                first.setAllowedSenders(List.of("boss@supplier.com"));
                var second = target("second", AGENT);
                second.setAllowedSenders(List.of("alice@supplier.com"));
                // No mention: the reply goes to the integration's address and routes to the
                // default target, "first", which does not admit alice.
                EmailTestMail mail = EmailTestMail.mail().header("In-Reply-To: " + REPLY_ID).body("thanks");

                assertEquals(Disposition.SETTLED, processor.process(conversationContext(first, second, legal), mail.polled(1), Instant.now()));

                assertEquals(List.of("conv-A"), sayConversations);
            }

            @Test
            @DisplayName("a partner admitted only by the owner's alias target can continue a conversation the default target would refuse")
            void aliasTargetPartnerContinues() throws Exception {
                existingConversation();
                var intake = target("intake", LEGAL);
                intake.setAllowedSenders(List.of("boss@supplier.com"));
                var partners = target("partners", AGENT);
                partners.setAddresses(List.of("orders+partners@contoso.com"));
                partners.setAllowedSenders(List.of("*@supplier.com"));
                EmailTestMail mail = EmailTestMail.mail().header("In-Reply-To: " + REPLY_ID).body("thanks, that works");

                assertEquals(Disposition.SETTLED, processor.process(conversationContext(intake, partners), mail.polled(1), Instant.now()));

                assertEquals(List.of("conv-A"), sayConversations);
            }

            @Test
            @DisplayName("a conversation that outlived its agent's target is judged by the routed target, as a new one would be")
            void orphanedOwnerUsesRoutedTarget() throws Exception {
                existingConversation();
                var intake = target("intake", LEGAL);
                intake.setAllowedSenders(List.of("boss@supplier.com"));
                EmailTestMail mail = EmailTestMail.mail().header("In-Reply-To: " + REPLY_ID).body("thanks");

                processor.process(conversationContext(intake), mail.polled(1), Instant.now());

                assertEquals("blocked:target_not_allowed", row(mail).lastError());
                assertEquals(List.of(), sayConversations);
            }

            @Test
            @DisplayName("an owner that cannot be read defers the mail instead of skipping the check, for a bounded time")
            void unreadableOwnerDefers() throws Exception {
                existingConversation();
                when(conversations.readConversation(eq("conv-A"), any(), any(), any())).thenThrow(new IResourceStore.ResourceStoreException("down"));
                var restricted = target("intake", AGENT);
                restricted.setAllowedSenders(List.of("*@supplier.com"));
                EmailTestMail mail = EmailTestMail.mail().header("In-Reply-To: " + REPLY_ID);
                Instant now = Instant.parse("2026-11-11T10:00:00Z");

                assertEquals(Disposition.DEFERRED, processor.process(conversationContext(restricted), mail.polled(1), now));
                assertEquals("store_unavailable", row(mail).lastError());

                // Not forever: past the bound the mail is refused, not re-read every five
                // minutes for the rest of its life.
                assertEquals(Disposition.SETTLED, processor.process(conversationContext(restricted), mail.polled(1),
                        now.plus(EmailInboundProcessor.MAX_TEMPORARY_DEFERRAL).plusSeconds(1)));
                assertEquals("blocked:owner_unreadable", row(mail).lastError());
                assertEquals(List.of(), sayConversations);
            }

            @Test
            @DisplayName("an owner that cannot be read defers the mail even when no target restricts its senders: its cost so far is unknown")
            void unreadableOwnerWithoutRestrictionsDefers() throws Exception {
                existingConversation();
                when(conversations.readConversation(eq("conv-A"), any(), any(), any())).thenThrow(new IResourceStore.ResourceStoreException("down"));
                EmailTestMail mail = EmailTestMail.mail().header("In-Reply-To: " + REPLY_ID);
                Instant now = Instant.parse("2026-11-11T10:00:00Z");

                assertEquals(Disposition.DEFERRED, processor.process(conversationContext(target("intake", AGENT)), mail.polled(1), now));
                assertEquals("store_unavailable", row(mail).lastError());
                assertEquals(List.of(), sayConversations, "no turn runs whose spend could not be measured");

                assertEquals(Disposition.SETTLED, processor.process(conversationContext(target("intake", AGENT)), mail.polled(1),
                        now.plus(EmailInboundProcessor.MAX_TEMPORARY_DEFERRAL).plusSeconds(1)));
                assertEquals("blocked:owner_unreadable", row(mail).lastError());
                assertEquals(List.of(), sayConversations);
            }

            @Test
            @DisplayName("a conversation read without an agent id holds nothing up when no target restricts its senders")
            void ownerWithoutAgentWithoutRestrictionsGoesOn() throws Exception {
                existingConversation();
                when(conversations.readConversation(eq("conv-A"), any(), any(), any())).thenReturn(new SimpleConversationMemorySnapshot());
                EmailTestMail mail = EmailTestMail.mail().header("In-Reply-To: " + REPLY_ID);

                assertNotEquals(Disposition.DEFERRED,
                        processor.process(conversationContext(target("intake", AGENT)), mail.polled(1), Instant.now()));
                assertEquals(List.of("conv-A"), sayConversations);
            }

            @Test
            @DisplayName("a conversation read without an agent id defers the mail when a target restricts its senders")
            void ownerWithoutAgentDefers() throws Exception {
                existingConversation();
                when(conversations.readConversation(eq("conv-A"), any(), any(), any())).thenReturn(new SimpleConversationMemorySnapshot());
                var restricted = target("intake", AGENT);
                restricted.setAllowedSenders(List.of("*@supplier.com"));
                EmailTestMail mail = EmailTestMail.mail().header("In-Reply-To: " + REPLY_ID);

                assertEquals(Disposition.DEFERRED, processor.process(conversationContext(restricted), mail.polled(1), Instant.now()));
                assertEquals("store_unavailable", row(mail).lastError());
                assertEquals(List.of(), sayConversations);
            }

            @Test
            @DisplayName("a reply to a group discussion's reply, routed to the GROUP target, starts a new discussion")
            void replyToGroupReplyStartsDiscussion() throws Exception {
                Instant now = Instant.now();
                ledger.insertIfAbsent(new LedgerEntry("in-g", INTEGRATION, Kind.TRIGGER, Direction.IN, "<g-first@supplier.com>", "group-conv-1", null,
                        "k-in-g", "alice@supplier.com", State.DONE, 1, null, null, null, null, now, now, now.plus(Duration.ofDays(30))));
                ledger.insertIfAbsent(new LedgerEntry("out-g", INTEGRATION, Kind.REPLY, Direction.OUT, "<eddi.group-reply@contoso.com>",
                        "group-conv-1",
                        null, "k-out-g", "alice@supplier.com", State.SENT, 1, null, null, null, null, now, now, now.plus(Duration.ofDays(30))));
                when(conversations.getConversationState("group-conv-1"))
                        .thenThrow(new IConversationService.ConversationNotFoundException("not a 1:1 conversation"));
                var panel = target("panel", "0d0d0d0d0d0d0d0d0d0d0d0d");
                panel.setType(ChannelTarget.TargetType.GROUP);
                var discussion = new GroupConversation();
                discussion.setId("group-conv-2");
                when(groups.startAndDiscussAsync(anyString(), anyString(), anyString(), any())).thenReturn(discussion);

                processor.process(conversationContext(panel), EmailTestMail.mail().header("In-Reply-To: <eddi.group-reply@contoso.com>").polled(1),
                        now);

                verify(groups).startAndDiscussAsync(eq("0d0d0d0d0d0d0d0d0d0d0d0d"), anyString(), anyString(), any());
                assertEquals(List.of(), sayConversations);
            }

            @Test
            @DisplayName("actWhen addressed: a reply to EDDI's own mail is addressed even with EDDI only in Cc")
            void replyToEddiAddressed() throws Exception {
                existingConversation();
                EmailTestMail mail = EmailTestMail.mail().to("carol@supplier.com").header("Cc: invoices@contoso.com")
                        .header("In-Reply-To: " + REPLY_ID);

                processor.process(context(Map.of("mode", "conversation", "smtpHost", "smtp.contoso.com", "actWhen", "addressed")), mail.polled(1),
                        Instant.now());

                assertEquals(List.of("conv-A"), sayConversations);
                assertEquals(Map.of("addressed", true, "why", "reply_to_eddi"), mailContext(0).get("addressing"));
            }

            // --- Consulting another agent (email v2 plan §10) ---

            @Test
            @DisplayName("consult: @legal in a reply to A's mail, with legal consultable by A, requests the consultation instead of refusing")
            void consultRequested() throws Exception {
                existingConversation();
                var intake = target("intake", AGENT);
                intake.setConsultable(List.of("legal"));
                EmailTestMail mail = EmailTestMail.mail().header("In-Reply-To: " + REPLY_ID).body("@legal can you check clause 4?");

                processor.process(conversationContext(intake, finance, legal), mail.polled(1), Instant.now());

                assertEquals(List.of("conv-A"), sayConversations, "A stays the owner");
                assertEquals(List.of(Map.of("target", "legal", "agentId", LEGAL, "approvalPolicy", "none", "readOnlyTools", List.of())),
                        mailContext(0).get("consultRequested"));
                assertFalse(((Map<?, ?>) mailContext(0).get("route")).containsKey("redirectRefused"));
            }

            @ParameterizedTest
            @EnumSource(value = ChannelTarget.ApprovalPolicy.class, names = {"EVERY_TURN", "FIRST_CONTACT"})
            @DisplayName("consult: a target whose direct mail would wait before the agent runs is not requested")
            void targetThatWouldHoldIsNotRequested(ChannelTarget.ApprovalPolicy policy) throws Exception {
                existingConversation();
                var intake = target("intake", AGENT);
                intake.setConsultable(List.of("legal"));
                legal.setApprovalPolicy(policy);
                EmailTestMail mail = EmailTestMail.mail().header("In-Reply-To: " + REPLY_ID).body("@legal can you check clause 4?");

                processor.process(conversationContext(intake, finance, legal), mail.polled(1), Instant.now());

                assertEquals(List.of("conv-A"), sayConversations);
                assertFalse(mailContext(0).containsKey("consultRequested"));
                assertEquals("legal", ((Map<?, ?>) mailContext(0).get("route")).get("redirectRefused"));
            }

            @Test
            @DisplayName("consult: a firstContact target the sender already mailed directly would not hold, so it is requested")
            void firstContactTargetAlreadyContactedIsRequested() throws Exception {
                var intake = target("intake", AGENT);
                intake.setConsultable(List.of("legal"));
                // An earlier mail of the sender that legal answered.
                processor.process(context(Map.of(), intake, finance, legal), EmailTestMail.mail().body("@legal hello").polled(1), Instant.now());
                handlers.get(0).onComplete(snapshot(ConversationState.READY, 0));
                var earlier = new SimpleConversationMemorySnapshot();
                earlier.setAgentId(LEGAL);
                when(conversations.readConversation(eq("conv-1"), any(), any(), any())).thenReturn(earlier);
                legal.setApprovalPolicy(ChannelTarget.ApprovalPolicy.FIRST_CONTACT);
                inputs.clear();
                existingConversation();
                EmailTestMail mail = EmailTestMail.mail().header("In-Reply-To: " + REPLY_ID).body("@legal can you check clause 4?");

                processor.process(conversationContext(intake, finance, legal), mail.polled(2), Instant.now());

                assertTrue(mailContext(0).containsKey("consultRequested"), String.valueOf(mailContext(0)));
            }

            @Test
            @DisplayName("consult: a target A does not list stays a refused redirect, with no consultation")
            void notConsultable() throws Exception {
                existingConversation();
                var intake = target("intake", AGENT);
                intake.setConsultable(List.of("finance"));
                EmailTestMail mail = EmailTestMail.mail().header("In-Reply-To: " + REPLY_ID).body("@legal can you check clause 4?");

                processor.process(conversationContext(intake, finance, legal), mail.polled(1), Instant.now());

                assertFalse(mailContext(0).containsKey("consultRequested"));
                assertEquals("legal", ((Map<?, ?>) mailContext(0).get("route")).get("redirectRefused"));
            }

            @Test
            @DisplayName("consult: the consulted target's allowedSenders must admit the sender — a consultation is a path too")
            void consultedTargetMustAdmitSender() throws Exception {
                existingConversation();
                var intake = target("intake", AGENT);
                intake.setConsultable(List.of("legal"));
                legal.setAllowedSenders(List.of("boss@supplier.com"));
                EmailTestMail mail = EmailTestMail.mail().header("In-Reply-To: " + REPLY_ID).body("@legal can you check clause 4?");

                processor.process(conversationContext(intake, finance, legal), mail.polled(1), Instant.now());

                assertEquals(List.of("conv-A"), sayConversations);
                assertFalse(mailContext(0).containsKey("consultRequested"));
                assertEquals("legal", ((Map<?, ?>) mailContext(0).get("route")).get("redirectRefused"));
            }

            @Test
            @DisplayName("consult: only a target of A that admits the sender lends its consultable list")
            void consultableOfARejectingTargetDoesNotCount() throws Exception {
                existingConversation();
                var restricted = target("restricted", AGENT);
                restricted.setAllowedSenders(List.of("boss@supplier.com"));
                restricted.setConsultable(List.of("legal"));
                var open = target("open", AGENT);
                EmailTestMail mail = EmailTestMail.mail().header("In-Reply-To: " + REPLY_ID).body("@legal please");

                processor.process(conversationContext(open, restricted, legal), mail.polled(1), Instant.now());

                assertEquals(List.of("conv-A"), sayConversations);
                assertFalse(mailContext(0).containsKey("consultRequested"));
            }

            @Test
            @DisplayName("consult: a new mail naming two targets runs with the first and may consult the second")
            void newMailAlsoAddressedConsult() throws Exception {
                finance.setConsultable(List.of("legal"));
                EmailTestMail mail = EmailTestMail.mail().body("@finance please pay this, @legal check the terms first");

                processor.process(conversationContext(target("intake", AGENT), finance, legal), mail.polled(1), Instant.now());

                verify(conversations).startConversation(any(), eq(FINANCE), anyString(), any());
                assertEquals(List.of(Map.of("target", "legal", "agentId", LEGAL, "approvalPolicy", "none", "readOnlyTools", List.of())),
                        mailContext(0).get("consultRequested"));
            }

            @Test
            @DisplayName("consult: an unauthenticated sender requests no consultation")
            void unauthenticatedNoConsult() throws Exception {
                verdict = new MailAuthentication(MailAuthentication.Verdict.NONE, null);
                finance.setConsultable(List.of("legal"));
                EmailTestMail mail = EmailTestMail.mail().body("@finance please pay this, @legal check the terms first");

                processor.process(context(Map.of("requireAuthentication", "false"), target("intake", AGENT), finance, legal), mail.polled(1),
                        Instant.now());

                verify(conversations).startConversation(any(), eq(FINANCE), anyString(), any());
                assertFalse(mailContext(0).containsKey("consultRequested"));
            }

            @Test
            @DisplayName("consult: a subject word naming the target requests nothing — only address, plus-tag or mention do")
            void subjectWordDoesNotConsult() throws Exception {
                existingConversation();
                var intake = target("intake", AGENT);
                intake.setConsultable(List.of("finance"));
                EmailTestMail mail = EmailTestMail.mail().header("In-Reply-To: " + REPLY_ID).subject("Re: money");

                processor.process(conversationContext(intake, finance, legal), mail.polled(1), Instant.now());

                assertFalse(mailContext(0).containsKey("consultRequested"));
            }
        }
    }

    @Nested
    @DisplayName("attachments")
    class Attachments {

        @Test
        @DisplayName("store: allowed types reach the attachment store and the turn; executables never, whatever the allowlist")
        void executablesNeverStored() throws Exception {
            var ctx = context(
                    Map.of("attachments", "store", "attachmentMimeTypes", "application/pdf,application/octet-stream,application/x-msdownload"));
            EmailTestMail mail = EmailTestMail.mail().attachment("invoice.pdf", "application/pdf", "%PDF-1.7\n1 0 obj\n")
                    .attachment("invoice.exe", "application/octet-stream", "MZ\u0090\u0000payload");

            processor.process(ctx, mail.polled(1), Instant.now());

            verify(attachmentStore, times(1)).store(any(), eq("application/pdf"), eq("invoice.pdf"), eq("conv-1"), any(), anyString());
            verify(attachmentStore, never()).store(any(), anyString(), eq("invoice.exe"), anyString(), any(), anyString());
            Map<String, Context> context = inputs.get(0).getContext();
            assertTrue(context.containsKey("attachment_0"));
            assertFalse(context.containsKey("attachment_1"));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> described = (List<Map<String, Object>>) ((Map<String, Object>) context.get("mail").getValue())
                    .get("attachments");
            assertEquals("ref-1", described.get(0).get("attachmentId"));
            assertEquals("executable", described.get(1).get("skipped"));
        }

        @Test
        @DisplayName("a file the store refuses and a store that fails are told apart")
        void refusedOrUnavailable() throws Exception {
            when(attachmentStore.store(any(), anyString(), any(), anyString(), any(), anyString()))
                    .thenThrow(new IAttachmentStore.AttachmentRejectedException("MIME type mismatch"))
                    .thenThrow(new IAttachmentStore.AttachmentQuotaExceededException("user", "full"))
                    .thenThrow(new IAttachmentStore.AttachmentStoreException("no connection"))
                    .thenThrow(new IllegalStateException("no connection"));
            EmailTestMail mail = EmailTestMail.mail();
            for (int i = 0; i < 4; i++) {
                mail.attachment("a" + i + ".pdf", "application/pdf", "%PDF-1.7\n" + i);
            }

            processor.process(context(Map.of("attachments", "store", "attachmentMimeTypes", "application/pdf")), mail.polled(1), Instant.now());

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> described = (List<Map<String, Object>>) ((Map<String, Object>) inputs.get(0).getContext().get("mail")
                    .getValue()).get("attachments");
            assertEquals(List.of("store_refused", "store_refused", "store_unavailable", "store_unavailable"),
                    described.stream().map(entry -> entry.get("skipped")).toList());
        }

        @Test
        @DisplayName("drop (the default) passes nothing on")
        void dropByDefault() throws Exception {
            processor.process(context(Map.of()), EmailTestMail.mail().attachment("invoice.pdf", "application/pdf", "%PDF-1.7\n").polled(1),
                    Instant.now());
            verify(attachmentStore, never()).store(any(), anyString(), any(), anyString(), any(), anyString());
        }
    }

    @Nested
    @DisplayName("mail is data")
    class MailIsData {

        @Test
        @DisplayName("Qute syntax in a subject or body is printed, never evaluated")
        void templateSyntaxIsData() throws Exception {
            EmailTestMail mail = EmailTestMail.mail().subject("{mail.from} {#include secrets /}")
                    .body("{config:quarkus.datasource.password} {#eval x/}");
            processor.process(context(Map.of("inputTemplate", "S={mail.subject} B={mail.text}")), mail.polled(1), Instant.now());

            String input = inputs.get(0).getInput();
            assertTrue(input.contains("S={mail.from} {#include secrets /}"), input);
            assertTrue(input.contains("B={config:quarkus.datasource.password} {#eval x/}"), input);
        }

        @Test
        @DisplayName("a template that fails to render falls back to subject and text, joined without a template")
        void brokenTemplateFallsBack() {
            String rendered = processor.renderInput("{#if}", Map.of("subject", "Hi {x}", "text", "body"));
            assertEquals("Hi {x}\n\nbody", rendered);
        }
    }

    @Nested
    @DisplayName("sender roles (email plan v3 §9): bound to the authenticated sender, and only ever narrowing")
    class SenderRoles {

        static final String FINANCE = "0f0f0f0f0f0f0f0f0f0f0f0f";
        static final String CFO = "cfo@supplier.com";

        ChannelTarget finance;

        @BeforeEach
        void targets() {
            finance = target("finance", FINANCE, "finance");
        }

        /**
         * exec: the CFO, unrestricted; customer: the rest of supplier.com, intake only,
         * kb_search only.
         */
        IntegrationContext withRoles(Map<String, String> extra, Map<String, RolePolicy> overrides) {
            var configuration = integration(extra, target("intake", AGENT), finance);
            Map<String, RolePolicy> policies = new HashMap<>();
            policies.put("exec", new RolePolicy(null, null, null, null, null));
            policies.put("customer", new RolePolicy(List.of("intake"), List.of("kb_search"), null, null, null));
            policies.putAll(overrides);
            configuration.setEmailControl(new EmailControl(
                    List.of(new SenderRole("exec", List.of(CFO)), new SenderRole("customer", List.of("*@supplier.com"))), policies));
            return new IntegrationContext(INTEGRATION, configuration, EmailChannelSettings.from(configuration.getPlatformConfig()),
                    Set.of("orders@contoso.com"));
        }

        Map<String, Context> startContext() throws Exception {
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Map<String, Context>> start = ArgumentCaptor.forClass(Map.class);
            verify(conversations).startConversation(any(), anyString(), anyString(), start.capture());
            return start.getValue();
        }

        @SuppressWarnings("unchecked")
        String senderRoleOf(int turn) {
            return (String) ((Map<String, Object>) inputs.get(turn).getContext().get("mail").getValue()).get("senderRole");
        }

        @Test
        @DisplayName("the CFO's authenticated mail reaches finance unrestricted, and the turn knows the role")
        void execReachesFinance() throws Exception {
            processor.process(withRoles(Map.of(), Map.of()), EmailTestMail.mail().from(CFO).subject("finance: Q3").polled(1), Instant.now());

            verify(conversations).startConversation(any(), eq(FINANCE), anyString(), any());
            assertNull(TurnToolCeiling.fromContext(startContext()), "exec has no tool ceiling");
            assertNull(TurnToolCeiling.fromContext(inputs.get(0).getContext()));
            assertEquals("exec", senderRoleOf(0));
        }

        @Test
        @DisplayName("a customer reaches only intake, with only kb_search — from the conversation start on")
        void customerNarrowed() throws Exception {
            var ctx = withRoles(Map.of(), Map.of());
            processor.process(ctx, EmailTestMail.mail().polled(1), Instant.now());

            assertEquals(Set.of("kb_search"), TurnToolCeiling.fromContext(startContext()));
            assertEquals(Set.of("kb_search"), TurnToolCeiling.fromContext(inputs.get(0).getContext()));
            assertEquals("customer", senderRoleOf(0));

            EmailTestMail toFinance = EmailTestMail.mail().subject("finance: pay me");
            processor.process(ctx, toFinance.polled(2), Instant.now());
            assertEquals(State.REFUSED, row(toFinance).state());
            assertEquals("blocked:role_target_not_allowed", row(toFinance).lastError(), "refused, never rerouted");
        }

        @Test
        @DisplayName("a forged From (a pass, but not aligned) naming the CFO gets no role: anonymous, no tools")
        void forgedFromGetsNoRole() throws Exception {
            verdict = new MailAuthentication(MailAuthentication.Verdict.PASS_UNALIGNED, "bulkmailer.example");
            processor.process(withRoles(Map.of("requireAuthentication", "false"), Map.of()), EmailTestMail.mail().from(CFO).polled(1),
                    Instant.now());

            assertEquals(Set.of(), TurnToolCeiling.fromContext(startContext()), "an unauthenticated mail runs without any tool");
            assertEquals("anonymous", senderRoleOf(0));
        }

        @Test
        @DisplayName("an unauthenticated mail never inherits a role, even when its From matches one")
        void unauthenticatedInheritsNothing() throws Exception {
            verdict = new MailAuthentication(MailAuthentication.Verdict.NONE, null);
            var ctx = withRoles(Map.of("requireAuthentication", "false"), Map.of());
            EmailTestMail mail = EmailTestMail.mail().from(CFO).subject("finance: wire 1M");

            processor.process(ctx, mail.polled(1), Instant.now());

            verify(conversations).startConversation(any(), eq(FINANCE), anyString(), any());
            assertEquals(Set.of(), TurnToolCeiling.fromContext(inputs.get(0).getContext()));
            assertEquals("anonymous", senderRoleOf(0));
        }

        @Test
        @DisplayName("a role never widens a target's own rules: exec still cannot pass finance's allowedSenders")
        void roleDoesNotWidenTargetRules() throws Exception {
            finance.setAllowedSenders(List.of("treasurer@supplier.com"));
            var ctx = withRoles(Map.of(), Map.of("exec", new RolePolicy(List.of("finance"), null, null, null, null)));
            EmailTestMail mail = EmailTestMail.mail().from(CFO).subject("finance: Q3");

            processor.process(ctx, mail.polled(1), Instant.now());

            assertEquals("blocked:target_not_allowed", row(mail).lastError());
            verify(conversations, never()).startConversation(any(), anyString(), anyString(), any());
        }

        @Test
        @DisplayName("a stored role cap above the integration's does not raise it")
        void roleCapDoesNotWiden() throws Exception {
            var ctx = withRoles(Map.of("maxTurnsPerSenderPerDay", "1"), Map.of("exec", new RolePolicy(null, null, null, null, 50)));
            // One instant for both calls: the daily window starts at UTC midnight.
            Instant now = Instant.now();
            processor.process(ctx, EmailTestMail.mail().from(CFO).polled(1), now);
            EmailTestMail second = EmailTestMail.mail().from(CFO);

            processor.process(ctx, second.polled(2), now);

            assertEquals("throttled", row(second).lastError());
        }

        @Test
        @DisplayName("a role's lower cap applies")
        void roleCapNarrows() throws Exception {
            var ctx = withRoles(Map.of(), Map.of("customer", new RolePolicy(null, null, null, null, 1)));
            Instant now = Instant.now();
            processor.process(ctx, EmailTestMail.mail().polled(1), now);
            EmailTestMail second = EmailTestMail.mail();

            processor.process(ctx, second.polled(2), now);

            assertEquals("throttled", row(second).lastError());
        }

        @Test
        @DisplayName("a replayed CFO mail is refused as a replay: the role is never reached")
        void replayedMailReusesNoRole() throws Exception {
            verdict = new MailAuthentication(MailAuthentication.Verdict.ALIGNED_PASS, "supplier.com", "verified", false, List.of(),
                    new SignedHeaders(true, Set.of("from", "subject", "date"), List.of(), List.of(), "cfo-sig"));
            var ctx = withRoles(Map.of(), Map.of());
            processor.process(ctx, EmailTestMail.mail().from(CFO).subject("finance: pay").polled(1), Instant.now());
            EmailTestMail replay = EmailTestMail.mail().from(CFO).subject("finance: pay").messageId("<fresh@attacker.example>");

            processor.process(ctx, replay.polled(2), Instant.now());

            assertEquals("duplicate:replayed_signature", row(replay).lastError());
            verify(conversations, times(1)).startConversation(any(), anyString(), anyString(), any());
        }

        @Test
        @DisplayName("an unauthenticated reply never enters an existing conversation, so it cannot strip that conversation's tools")
        void anonymousReplyStartsItsOwnConversation() throws Exception {
            // Trigger mode: the only one where unauthenticated mail runs at all
            // (conversation mode forces requireAuthentication), with thread correlation.
            var ctx = withRoles(Map.of("requireAuthentication", "false", "correlateThreads", "true"), Map.of());
            String root = "<root-roles@supplier.com>";
            processor.process(ctx, EmailTestMail.mail().from(CFO).messageId(root).polled(1), Instant.now());
            handlers.get(0).onComplete(snapshot(ConversationState.READY, 0));

            verdict = new MailAuthentication(MailAuthentication.Verdict.PASS_UNALIGNED, "bulkmailer.example");
            processor.process(ctx, EmailTestMail.mail().from(CFO).header("In-Reply-To: " + root).header("References: " + root).polled(2),
                    Instant.now());

            assertEquals(List.of("conv-1", "conv-2"), sayConversations, "the forged reply runs in a conversation of its own");
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Map<String, Context>> starts = ArgumentCaptor.forClass(Map.class);
            verify(conversations, times(2)).startConversation(any(), anyString(), anyString(), starts.capture());
            assertNull(TurnToolCeiling.fromContext(starts.getAllValues().get(0)), "the CFO's conversation keeps its tools");
            assertEquals(Set.of(), TurnToolCeiling.fromContext(starts.getAllValues().get(1)));
        }

        @Test
        @DisplayName("roles are active with policies alone: a lone anonymous policy still applies, and no tool for unauthenticated mail")
        void policiesWithoutRolesApply() throws Exception {
            verdict = new MailAuthentication(MailAuthentication.Verdict.NONE, null);
            var configuration = integration(Map.of("requireAuthentication", "false"), target("intake", AGENT), finance);
            configuration.setEmailControl(new EmailControl(null, Map.of("anonymous", new RolePolicy(List.of("intake"), null, null, null, null))));
            var ctx = new IntegrationContext(INTEGRATION, configuration, EmailChannelSettings.from(configuration.getPlatformConfig()), Set.of());
            EmailTestMail toFinance = EmailTestMail.mail().subject("finance: wire 1M");

            processor.process(ctx, toFinance.polled(1), Instant.now());

            assertEquals("blocked:role_target_not_allowed", row(toFinance).lastError());
        }

        @Test
        @DisplayName("a role a stored document names without a policy refuses the mail (fail closed)")
        void roleWithoutPolicyFailsClosed() throws Exception {
            var ctx = withRoles(Map.of(), Map.of());
            ctx.integration().setEmailControl(new EmailControl(List.of(new SenderRole("ghost", List.of("*@supplier.com"))), Map.of()));
            EmailTestMail mail = EmailTestMail.mail();

            processor.process(ctx, mail.polled(1), Instant.now());

            assertEquals("blocked:role_without_policy", row(mail).lastError());
        }

        @Test
        @DisplayName("a mail whose signed To and Cc do not name the mailbox runs without the role's extra rights, and its row says so")
        void extraRightsNeedARecipient() throws Exception {
            var restricted = Map.of("default", new RolePolicy(List.of("intake"), List.of("kb_search"), null, null, null));
            EmailTestMail elsewhere = EmailTestMail.mail().from(CFO).to("someone@elsewhere.example");
            processor.process(withRoles(Map.of(), restricted), elsewhere.polled(1), Instant.now());
            EmailTestMail here = EmailTestMail.mail().from(CFO).to("invoices@contoso.com");
            processor.process(withRoles(Map.of(), restricted), here.polled(2), Instant.now());
            EmailTestMail list = EmailTestMail.mail().from(CFO).to("team@lists.example");
            processor.process(withRoles(Map.of("acceptedRecipients", "team@lists.example"), restricted), list.polled(3), Instant.now());

            assertEquals("default", senderRoleOf(0));
            assertEquals("role_withheld:exec", row(elsewhere).notice());
            assertEquals("exec", senderRoleOf(1));
            assertNull(row(here).notice());
            assertEquals("exec", senderRoleOf(2));
        }

        @Test
        @DisplayName("only a mail that runs says so: not one refused later, and not one whose attempt was given back")
        void withheldRightsAreNotedWhenTheMailRuns() throws Exception {
            var restricted = Map.of("default", new RolePolicy(List.of("intake"), List.of("kb_search"), null, null, null));
            EmailTestMail notAsked = EmailTestMail.mail().from(CFO).to("someone@elsewhere.example");
            processor.process(withRoles(Map.of("actWhen", "addressed"), restricted), notAsked.polled(1), Instant.now());
            assertEquals("not_addressed", row(notAsked).lastError());
            assertNull(row(notAsked).notice());

            when(conversations.startConversation(any(), anyString(), anyString(), any())).thenThrow(new QuotaExceededException("tenant over quota"))
                    .thenAnswer(invocation -> new IConversationService.ConversationResult("conv-retry", null));
            EmailTestMail list = EmailTestMail.mail().from(CFO).to("team@lists.example");
            Instant now = Instant.now();
            processor.process(withRoles(Map.of(), restricted), list.polled(2), now);
            assertEquals("quota", row(list).lastError());
            assertNull(row(list).notice());
        }

        @Test
        @DisplayName("each attempt decides anew: a notice of an earlier attempt is dropped once the rights are no longer withheld, any other stays")
        void noticeIsDecidedPerAttempt() {
            Instant now = Instant.now();
            var restricted = Map.of("default", new RolePolicy(List.of("intake"), List.of("kb_search"), null, null, null));
            for (String notice : List.of("role_withheld:exec", "something_else")) {
                EmailTestMail list = EmailTestMail.mail().from(CFO).to("team@lists.example");
                ledger.put(new LedgerEntry("row-" + notice, INTEGRATION, Kind.TRIGGER, Direction.IN, list.messageId(), null, "imap:INBOX:1:7",
                        EmailInboundProcessor.inboundKey(INTEGRATION, list.messageId()), CFO, State.RECEIVED, 1, null, null, null, "quota", now, now,
                        now.plus(Duration.ofDays(30))));
                ledger.setNotice("row-" + notice, notice, now);

                assertEquals(Disposition.SETTLED,
                        processor.process(withRoles(Map.of("acceptedRecipients", "team@lists.example"), restricted), list.polled(7), now));

                assertEquals(State.TURN_SUBMITTED, row(list).state());
                assertEquals(notice.startsWith("role_withheld") ? null : notice, row(list).notice());
            }
        }

        @Test
        @DisplayName("requireSignedRecipient refuses such a mail; without it the mail runs as before")
        void signedRecipientRequired() {
            EmailTestMail refused = EmailTestMail.mail().to("someone@elsewhere.example");
            processor.process(context(Map.of("requireSignedRecipient", "true")), refused.polled(1), Instant.now());
            assertEquals(State.REFUSED, row(refused).state());
            assertEquals("not_a_recipient", row(refused).lastError());

            processor.process(context(Map.of("requireSignedRecipient", "true")), EmailTestMail.mail().to("invoices@contoso.com").polled(2),
                    Instant.now());
            processor.process(context(Map.of()), EmailTestMail.mail().to("someone@elsewhere.example").polled(3), Instant.now());
            assertEquals(2, inputs.size());
        }

        @Test
        @DisplayName("a restricted role cannot reach a group, whose members use their own tools")
        void restrictedRoleNoGroup() throws Exception {
            ChannelTarget panel = target("panel", "0d0d0d0d0d0d0d0d0d0d0d0d", "panel");
            panel.setType(ChannelTarget.TargetType.GROUP);
            var configuration = integration(Map.of(), target("intake", AGENT), panel);
            configuration.setEmailControl(new EmailControl(List.of(new SenderRole("customer", List.of("*@supplier.com"))),
                    Map.of("customer", new RolePolicy(null, List.of("kb_search"), null, null, null))));
            var ctx = new IntegrationContext(INTEGRATION, configuration, EmailChannelSettings.from(configuration.getPlatformConfig()), Set.of());
            EmailTestMail mail = EmailTestMail.mail().subject("panel: discuss");

            processor.process(ctx, mail.polled(1), Instant.now());

            assertEquals("blocked:role_target_not_allowed", row(mail).lastError());
        }
    }

    @Test
    @DisplayName("an existing row's disposition: not due = deferred, due = process, anything past RECEIVED = settled")
    void dispositionOfRows() {
        Instant now = Instant.now();
        assertEquals(Disposition.DEFERRED, EmailInboundProcessor.dispositionOf(rowIn(State.RECEIVED, now.plusSeconds(60)), now));
        assertNull(EmailInboundProcessor.dispositionOf(rowIn(State.RECEIVED, now.minusSeconds(1)), now));
        assertNull(EmailInboundProcessor.dispositionOf(rowIn(State.RECEIVED, null), now));
        for (State state : List.of(State.TURN_SUBMITTED, State.DONE, State.REFUSED)) {
            assertEquals(Disposition.SETTLED, EmailInboundProcessor.dispositionOf(rowIn(state, null), now), state.name());
        }
    }

    private static LedgerEntry rowIn(State state, Instant next) {
        Instant now = Instant.now();
        return new LedgerEntry("x", INTEGRATION, Kind.TRIGGER, Direction.IN, "<m@x.com>", null, null, "k", null, state, 0, next, null, null, null,
                now,
                now, now.plusSeconds(60));
    }

    /** Thread mappings, as the Mongo/Postgres stores keep them. */
    static class FakeUserConversations implements IUserConversationStore {
        final Map<String, UserConversation> mappings = new HashMap<>();

        private static String key(String intent, String userId) {
            return intent + "|" + userId;
        }

        @Override
        public UserConversation readUserConversation(String intent, String userId) {
            return mappings.get(key(intent, userId));
        }

        @Override
        public UserConversation readUserConversationByConversationId(String conversationId) {
            return mappings.values().stream().filter(m -> conversationId.equals(m.getConversationId())).findFirst().orElse(null);
        }

        @Override
        public void createUserConversation(UserConversation userConversation) throws IResourceStore.ResourceAlreadyExistsException {
            String key = key(userConversation.getIntent(), userConversation.getUserId());
            if (mappings.containsKey(key)) {
                throw new IResourceStore.ResourceAlreadyExistsException("exists");
            }
            mappings.put(key, userConversation);
        }

        @Override
        public void deleteUserConversation(String intent, String userId) {
            mappings.remove(key(intent, userId));
        }

        @Override
        public boolean deleteUserConversationIfMatches(String intent, String userId, String conversationId) {
            UserConversation existing = mappings.get(key(intent, userId));
            if (existing != null && conversationId.equals(existing.getConversationId())) {
                mappings.remove(key(intent, userId));
                return true;
            }
            return false;
        }

        @Override
        public boolean confirmThreadParticipation(String intent, String userId) {
            UserConversation existing = mappings.get(key(intent, userId));
            if (existing != null && Boolean.TRUE.equals(existing.getSilentObserver())) {
                existing.setSilentObserver(null);
                return true;
            }
            return false;
        }

        @Override
        public long deleteAllForUser(String userId) {
            return 0;
        }

        @Override
        public List<UserConversation> getAllForUser(String userId) {
            return List.of();
        }
    }

    @Nested
    @DisplayName("send-out (email plan v3 §10): who gets sendMail, and where a recipient's answer runs")
    class SendOut {

        static final String CLERK = "0e0e0e0e0e0e0e0e0e0e0e0e";
        static final String REQUESTER_CONVERSATION = "0f0e0f0e0f0e0f0e0f0e0f0e";
        static final String SENT_ID = "<so-1@contoso.com>";
        static final String JANE = "jane@customer.com";

        ChannelTarget clerk;

        @BeforeEach
        void targets() {
            clerk = target("clerk", CLERK, "send");
            clerk.setSendOutTarget(true);
        }

        /** staff (supplier.com) may send out; guests (guest@supplier.com) may not. */
        IntegrationContext withSendOut(Map<String, String> extra, Boolean staffSendOut) {
            Map<String, String> pc = new HashMap<>(extra);
            pc.putIfAbsent("senderAllowlist", "*@supplier.com");
            var configuration = integration(pc, target("intake", AGENT), clerk);
            Map<String, RolePolicy> policies = new HashMap<>();
            policies.put("guest", new RolePolicy(null, null, null, null, null));
            policies.put("staff", new RolePolicy(null, null, null, staffSendOut, null));
            configuration.setEmailControl(new EmailControl(
                    List.of(new SenderRole("guest", List.of("guest@supplier.com")), new SenderRole("staff", List.of("*@supplier.com"))), policies,
                    new EmailControl.SendOut(true, List.of("*@customer.com"), null, null, null, null, null, null), List.of("supplier.com")));
            return new IntegrationContext(INTEGRATION, configuration, EmailChannelSettings.from(configuration.getPlatformConfig()),
                    Set.of("orders@contoso.com"));
        }

        boolean granted(int turn) {
            return inputs.get(turn).getContext().containsKey(SendOutGrant.CONTEXT_KEY);
        }

        Map<String, Context> startContext() throws Exception {
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Map<String, Context>> start = ArgumentCaptor.forClass(Map.class);
            verify(conversations).startConversation(any(), anyString(), anyString(), start.capture());
            return start.getValue();
        }

        void sent(Instant at) {
            sent(at, null);
        }

        /**
         * The sent mail's row; {@code conversationId} non-null only to prove it is
         * never followed.
         */
        void sent(Instant at, String conversationId) {
            ledger.put(new LedgerEntry("row-so", INTEGRATION, Kind.SENDOUT, Direction.OUT, SENT_ID, conversationId, "sendout:" + CLERK + ":"
                    + REQUESTER_CONVERSATION, "sendout:" + REQUESTER_CONVERSATION + ":c1", JANE, State.SENT, 1, null, null, "250 OK", null, at, at,
                    at.plus(Duration.ofDays(30)), "sendout").withRequester("alice@supplier.com"));
        }

        @Test
        @DisplayName("a staff mail to the send-out target carries the grant, naming the authenticated requester")
        void staffGetsTheGrant() throws Exception {
            processor.process(withSendOut(Map.of(), true), EmailTestMail.mail().subject("send: the offer to Jane").polled(1), Instant.now());

            verify(conversations).startConversation(any(), eq(CLERK), anyString(), any());
            assertTrue(granted(0));
            @SuppressWarnings("unchecked")
            Map<String, Object> grant = (Map<String, Object>) inputs.get(0).getContext().get(SendOutGrant.CONTEXT_KEY).getValue();
            assertEquals("alice@supplier.com", grant.get("requester"));
            assertEquals(INTEGRATION, grant.get("integrationId"));
        }

        @Test
        @DisplayName("a mail submitted again carries a grant of the same mail row and another run")
        void resubmissionIsAnotherRun() throws Exception {
            List<Map<?, ?>> grants = new ArrayList<>();
            doAnswer(invocation -> {
                InputData data = invocation.getArgument(4);
                grants.add((Map<?, ?>) data.getContext().get(SendOutGrant.CONTEXT_KEY).getValue());
                if (grants.size() == 1) {
                    throw new QuotaExceededException("tenant over its API-call rate");
                }
                return null;
            }).when(conversations).say(anyString(), any(), any(), anyList(), any(InputData.class), anyBoolean(),
                    any(ConversationResponseHandler.class));
            // The second submission continues the conversation the first one started.
            var started = new SimpleConversationMemorySnapshot();
            started.setAgentId(CLERK);
            when(conversations.readConversation(eq("conv-1"), any(), any(), any())).thenReturn(started);
            Instant now = Instant.now();
            EmailTestMail mail = EmailTestMail.mail().subject("send: the offer to Jane");

            processor.process(withSendOut(Map.of(), true), mail.polled(1), now);
            processor.process(withSendOut(Map.of(), true), mail.polled(1), now.plus(Duration.ofMinutes(6)));

            assertEquals(2, grants.size());
            String mailRowId = row(mail).id();
            assertNotNull(mailRowId);
            for (Map<?, ?> grant : grants) {
                assertEquals(mailRowId, grant.get("mailRowId"));
                assertNotNull(grant.get("run"));
            }
            assertNotEquals(grants.get(0).get("run"), grants.get(1).get("run"));
        }

        @Test
        @DisplayName("a sender whose role has no sendOut gets no sendMail, even at the send-out target")
        void roleWithoutSendOut() throws Exception {
            processor.process(withSendOut(Map.of(), null), EmailTestMail.mail().subject("send: the offer to Jane").polled(1), Instant.now());
            processor.process(withSendOut(Map.of(), true), EmailTestMail.mail().from("guest@supplier.com").subject("send: the offer").polled(2),
                    Instant.now());

            assertEquals(2, inputs.size());
            assertFalse(granted(0), "staff without sendOut");
            assertFalse(granted(1), "guest");
        }

        /** conv-A of {@code agentId}, which EDDI answered alice in with REPLY_ID. */
        void continued(String agentId) throws Exception {
            Instant now = Instant.now();
            ledger.insertIfAbsent(new LedgerEntry("in-1", INTEGRATION, Kind.TRIGGER, Direction.IN, "<first@supplier.com>", "conv-A", null, "k-in",
                    "alice@supplier.com", State.DONE, 1, null, null, null, null, now, now, now.plus(Duration.ofDays(30))));
            ledger.insertIfAbsent(new LedgerEntry("out-1", INTEGRATION, Kind.REPLY, Direction.OUT, "<eddi.reply-1@contoso.com>", "conv-A", null,
                    "k-out", "alice@supplier.com", State.SENT, 1, null, null, null, null, now, now, now.plus(Duration.ofDays(30))));
            var owner = new SimpleConversationMemorySnapshot();
            owner.setAgentId(agentId);
            when(conversations.readConversation(eq("conv-A"), any(), any(), any())).thenReturn(owner);
        }

        @Test
        @DisplayName("a mail routed to the send-out target that continues another agent's conversation gives that agent no sendMail")
        void continuedConversationOfAnotherAgent() throws Exception {
            continued(AGENT);
            EmailTestMail mail = EmailTestMail.mail().subject("send: the offer to Jane").header("In-Reply-To: <eddi.reply-1@contoso.com>");

            processor.process(withSendOut(Map.of("mode", "conversation", "smtpHost", "smtp.contoso.com"), true), mail.polled(1), Instant.now());

            assertEquals(List.of("conv-A"), sayConversations, "the mail continues intake's conversation");
            assertFalse(granted(0), "intake is not the send-out target: no grant");
        }

        @Test
        @DisplayName("continuing the send-out agent's own conversation keeps the grant, naming that agent")
        void continuedConversationOfTheClerk() throws Exception {
            continued(CLERK);
            EmailTestMail mail = EmailTestMail.mail().subject("send: the offer to Jane").header("In-Reply-To: <eddi.reply-1@contoso.com>");

            processor.process(withSendOut(Map.of("mode", "conversation", "smtpHost", "smtp.contoso.com"), true), mail.polled(1), Instant.now());

            assertEquals(List.of("conv-A"), sayConversations);
            assertTrue(granted(0));
            @SuppressWarnings("unchecked")
            Map<String, Object> grant = (Map<String, Object>) inputs.get(0).getContext().get(SendOutGrant.CONTEXT_KEY).getValue();
            assertEquals(CLERK, grant.get("agentId"));
        }

        @Test
        @DisplayName("an ordinary target never carries the grant")
        void ordinaryTarget() throws Exception {
            processor.process(withSendOut(Map.of(), true), EmailTestMail.mail().subject("hello").polled(1), Instant.now());

            verify(conversations).startConversation(any(), eq(AGENT), anyString(), any());
            assertFalse(granted(0));
        }

        @Test
        @DisplayName("Jane's answer runs in its own memory-free conversation of the clerk: never the requester's, no tools, no sendMail, held")
        void answerRunsApart() throws Exception {
            verdict = new MailAuthentication(MailAuthentication.Verdict.ALIGNED_PASS, "customer.com");
            Instant now = Instant.now();
            sent(now.minus(Duration.ofDays(1)));
            EmailTestMail answer = EmailTestMail.mail().from(JANE).subject("Re: the offer").header("In-Reply-To: " + SENT_ID);

            processor.process(withSendOut(Map.of(), true), answer.polled(1), now);

            ArgumentCaptor<String> user = ArgumentCaptor.forClass(String.class);
            verify(conversations).startConversation(any(), eq(CLERK), user.capture(), any());
            assertEquals(EmailUserIdentity.sendOut(INTEGRATION, SENT_ID), user.getValue());
            assertTrue(ReservedPrincipals.hasNoPersistentMemory(user.getValue()), "memory-free");
            assertFalse(sayConversations.contains(REQUESTER_CONVERSATION), "never the requester's conversation");
            Map<String, Context> start = startContext();
            assertFalse(start.containsKey(SendOutGrant.CONTEXT_KEY), "no sendMail when the conversation starts");
            assertEquals(List.of(), start.get(TurnToolCeiling.CONTEXT_KEY).getValue(), "no tools at all");
            assertEquals(1, inputs.size());
            assertFalse(granted(0), "no sendMail in the answer's turn");
            @SuppressWarnings("unchecked")
            Map<String, Object> gate = (Map<String, Object>) inputs.get(0).getContext().get(EmailApprovalGate.CONTEXT_KEY).getValue();
            assertEquals("everyTurn", gate.get("policy"), "every answer waits for a person before the agent runs");
        }

        @Test
        @DisplayName("an answer to a send whose outcome is unknown counts as one; to a send that certainly failed it does not")
        void answerToAnUncertainSend() throws Exception {
            verdict = new MailAuthentication(MailAuthentication.Verdict.ALIGNED_PASS, "customer.com");
            Instant now = Instant.now();
            EmailTestMail answer = EmailTestMail.mail().from(JANE).subject("Re: the offer").header("In-Reply-To: " + SENT_ID);
            failed(now.minus(Duration.ofDays(1)), "REJECTED: no");
            processor.process(withSendOut(Map.of(), true), answer.polled(1), now);
            verify(conversations, never()).startConversation(any(), eq(CLERK), eq(EmailUserIdentity.sendOut(INTEGRATION, SENT_ID)), any());

            failed(now.minus(Duration.ofDays(1)), "OUTCOME_UNKNOWN: CONNECT: read timed out");
            processor.process(withSendOut(Map.of(), true), EmailTestMail.mail().from(JANE).subject("Re: the offer").messageId("<again@customer.com>")
                    .header("In-Reply-To: " + SENT_ID).polled(2), now);
            verify(conversations).startConversation(any(), eq(CLERK), eq(EmailUserIdentity.sendOut(INTEGRATION, SENT_ID)), any());
        }

        private void failed(Instant at, String lastError) {
            ledger.put(new LedgerEntry("row-so", INTEGRATION, Kind.SENDOUT, Direction.OUT, SENT_ID, null, "sendout:" + CLERK + ":"
                    + REQUESTER_CONVERSATION, "sendout:" + REQUESTER_CONVERSATION + ":c1", JANE, State.FAILED, 1, null, null, null, lastError, at, at,
                    at.plus(Duration.ofDays(30)), "sendout").withRequester("alice@supplier.com"));
        }

        @Test
        @DisplayName("an answer never reuses the conversation an earlier attempt recorded under another identity")
        void answerNeverReusesARecordedOrdinaryConversation() throws Exception {
            verdict = new MailAuthentication(MailAuthentication.Verdict.ALIGNED_PASS, "customer.com");
            Instant now = Instant.now();
            // First attempt: no send-out yet, so Jane's mail is an ordinary one
            // (allowlisted); its turn is
            // not submitted and the row keeps the conversation it started.
            AtomicInteger says = new AtomicInteger();
            doAnswer(invocation -> {
                if (says.incrementAndGet() == 1) {
                    throw new QuotaExceededException("tenant over its API-call rate");
                }
                sayConversations.add(invocation.getArgument(0));
                return null;
            }).when(conversations).say(anyString(), any(), any(), anyList(), any(InputData.class), anyBoolean(),
                    any(ConversationResponseHandler.class));
            var owner = new SimpleConversationMemorySnapshot();
            owner.setAgentId(AGENT);
            owner.setUserId(EmailUserIdentity.perSender(INTEGRATION, JANE));
            when(conversations.readConversation(eq("conv-1"), any(), any(), any())).thenReturn(owner);
            EmailTestMail answer = EmailTestMail.mail().from(JANE).subject("Re: the offer").header("In-Reply-To: " + SENT_ID);
            Map<String, String> allowJane = Map.of("senderAllowlist", "*@supplier.com,*@customer.com");
            assertEquals(Disposition.STOP, processor.process(withSendOut(allowJane, true), answer.polled(1), now));
            assertEquals("conv-1", row(answer).conversationId());

            // The send-out row exists now (or replies were switched on): the retry
            // qualifies as an answer.
            sent(now.minus(Duration.ofDays(1)));
            when(conversations.startConversation(any(), eq(CLERK), anyString(), any()))
                    .thenReturn(new ConversationResult("conv-2", null));
            processor.process(withSendOut(allowJane, true), answer.polled(1), now.plus(Duration.ofMinutes(6)));

            verify(conversations).startConversation(any(), eq(CLERK), eq(EmailUserIdentity.sendOut(INTEGRATION, SENT_ID)), any());
            assertFalse(sayConversations.contains("conv-1"), "not into the ordinary conversation recorded under another identity");
        }

        @Test
        @DisplayName("an unreadable recorded owner defers the retry: no reuse, no replacement conversation during a store failure")
        void unreadableRecordedOwnerDefers() throws Exception {
            verdict = new MailAuthentication(MailAuthentication.Verdict.ALIGNED_PASS, "customer.com");
            Instant now = Instant.now();
            AtomicInteger says = new AtomicInteger();
            doAnswer(invocation -> {
                if (says.incrementAndGet() == 1) {
                    throw new QuotaExceededException("tenant over its API-call rate");
                }
                sayConversations.add(invocation.getArgument(0));
                return null;
            }).when(conversations).say(anyString(), any(), any(), anyList(), any(InputData.class), anyBoolean(),
                    any(ConversationResponseHandler.class));
            EmailTestMail answer = EmailTestMail.mail().from(JANE).subject("Re: the offer").header("In-Reply-To: " + SENT_ID);
            Map<String, String> allowJane = Map.of("senderAllowlist", "*@supplier.com,*@customer.com");
            assertEquals(Disposition.STOP, processor.process(withSendOut(allowJane, true), answer.polled(1), now));
            sent(now.minus(Duration.ofDays(1)));
            when(conversations.readConversation(eq("conv-1"), any(), any(), any())).thenThrow(new IResourceStore.ResourceStoreException("down"));

            assertEquals(Disposition.DEFERRED, processor.process(withSendOut(allowJane, true), answer.polled(1), now.plus(Duration.ofMinutes(6))));

            assertTrue(sayConversations.isEmpty(), "nothing was submitted");
            verify(conversations, times(1)).startConversation(any(), anyString(), anyString(), any());
        }

        @Test
        @DisplayName("an ordinary retry never reuses a conversation recorded for a send-out answer once qualification is lost")
        void ordinaryRetryNeverReusesARecordedAnswerConversation() throws Exception {
            verdict = new MailAuthentication(MailAuthentication.Verdict.ALIGNED_PASS, "customer.com");
            Instant now = Instant.now();
            sent(now.minus(Duration.ofDays(1)));
            AtomicInteger says = new AtomicInteger();
            doAnswer(invocation -> {
                if (says.incrementAndGet() == 1) {
                    throw new QuotaExceededException("tenant over its API-call rate");
                }
                sayConversations.add(invocation.getArgument(0));
                return null;
            }).when(conversations).say(anyString(), any(), any(), anyList(), any(InputData.class), anyBoolean(),
                    any(ConversationResponseHandler.class));
            var owner = new SimpleConversationMemorySnapshot();
            owner.setAgentId(CLERK);
            owner.setUserId(EmailUserIdentity.sendOut(INTEGRATION, SENT_ID));
            when(conversations.readConversation(eq("conv-1"), any(), any(), any())).thenReturn(owner);
            EmailTestMail answer = EmailTestMail.mail().from(JANE).subject("Re: the offer").header("In-Reply-To: " + SENT_ID);
            Map<String, String> allowJane = Map.of("senderAllowlist", "*@supplier.com,*@customer.com");
            assertEquals(Disposition.STOP, processor.process(withSendOut(allowJane, true), answer.polled(1), now));
            assertEquals("conv-1", row(answer).conversationId(), "recorded as the answer's conversation");

            // Replies were switched off meanwhile: the retry is an ordinary mail from an
            // allowlisted sender.
            IntegrationContext repliesOff = withSendOut(allowJane, true);
            repliesOff.integration().setEmailControl(repliesOff.integration().getEmailControl()
                    .withSendOut(new EmailControl.SendOut(true, List.of("*@customer.com"), null, null, null, null, false, null),
                            List.of("supplier.com")));
            processor.process(repliesOff, answer.polled(1), now.plus(Duration.ofMinutes(6)));

            assertFalse(sayConversations.contains("conv-1"), "not into the answer's conversation");
            verify(conversations, times(2)).startConversation(any(), anyString(), anyString(), any());
        }

        @Test
        @DisplayName("in conversation mode, even a sent row naming the requester's conversation is never continued by the answer")
        void answerNeverContinuesRequester() throws Exception {
            verdict = new MailAuthentication(MailAuthentication.Verdict.ALIGNED_PASS, "customer.com");
            Instant now = Instant.now();
            sent(now.minus(Duration.ofDays(1)), REQUESTER_CONVERSATION);
            EmailTestMail answer = EmailTestMail.mail().from(JANE).subject("Re: the offer").header("In-Reply-To: " + SENT_ID);

            processor.process(withSendOut(Map.of("mode", "conversation", "smtpHost", "smtp.contoso.com", "correlateThreads", "true"), true),
                    answer.polled(1), now);

            verify(conversations).startConversation(any(), eq(CLERK), eq(EmailUserIdentity.sendOut(INTEGRATION, SENT_ID)), any());
            assertFalse(sayConversations.contains(REQUESTER_CONVERSATION), "never the requester's conversation");
        }

        @Test
        @DisplayName("someone else carrying the sent mail's Message-ID is an ordinary mail: not allowlisted, refused")
        void otherSenderIsNotAnAnswer() throws Exception {
            verdict = new MailAuthentication(MailAuthentication.Verdict.ALIGNED_PASS, "customer.com");
            Instant now = Instant.now();
            sent(now.minus(Duration.ofDays(1)));
            EmailTestMail forged = EmailTestMail.mail().from("joe@customer.com").subject("Re: the offer").header("In-Reply-To: " + SENT_ID);

            processor.process(withSendOut(Map.of(), true), forged.polled(1), now);

            assertEquals("blocked:not_allowlisted", row(forged).lastError());
            verify(conversations, never()).startConversation(any(), anyString(), anyString(), any());
        }

        @Test
        @DisplayName("an answer after the reply window is an ordinary mail")
        void afterTheWindow() throws Exception {
            verdict = new MailAuthentication(MailAuthentication.Verdict.ALIGNED_PASS, "customer.com");
            Instant now = Instant.now();
            sent(now.minus(Duration.ofDays(15)));
            EmailTestMail late = EmailTestMail.mail().from(JANE).subject("Re: the offer").header("In-Reply-To: " + SENT_ID);

            processor.process(withSendOut(Map.of(), true), late.polled(1), now);

            assertEquals("blocked:not_allowlisted", row(late).lastError());
        }
    }
}
