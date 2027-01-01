/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email;

import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.engine.mail.MimeMessageParser;
import ai.labs.eddi.engine.mail.MailLimits;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Direction;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Kind;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerEntry;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.State;
import ai.labs.eddi.integrations.email.ledger.InMemoryEmailMessageLedger;
import ai.labs.eddi.integrations.email.transport.MailTransport;
import ai.labs.eddi.integrations.email.transport.MailTransports;
import ai.labs.eddi.integrations.email.transport.MailboxException;
import ai.labs.eddi.integrations.email.transport.UidFolderSession;
import ai.labs.eddi.modules.ingestion.HtmlToMarkdownConverter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;

/**
 * The live preview of held mail (v3 plan §7.2): re-read by Message-ID, shown
 * only when it hashes as the held mail, the text cut at 4,000 characters, never
 * stored.
 */
class EmailHeldMailReviewTest {

    private final InMemoryEmailMessageLedger ledger = new InMemoryEmailMessageLedger();
    private final List<String> asked = new ArrayList<>();
    private MailTransport.FoundMessage answer;

    private final MailTransport transport = new MailTransport() {
        @Override
        public String id() {
            return "imap";
        }

        @Override
        public MailboxSession open(String integrationId, EmailChannelSettings settings) {
            return new UidFolderSession() {
                @Override
                public long uidValidity() {
                    return 1;
                }

                @Override
                public long uidNext() {
                    return 1;
                }

                @Override
                public List<MailboxMessage> messagesAfter(long lastUid, int max) {
                    return List.of();
                }

                @Override
                public Optional<FoundMessage> findByMessageId(String messageId, EmailChannelSettings s, long maxBytes, String preferredSourceRef,
                                                              String expectedSha256)
                        throws MailboxException {
                    asked.add(messageId + "|" + expectedSha256);
                    return Optional.ofNullable(answer);
                }

                @Override
                public MarkResult markProcessed(MailboxMessage message, EmailChannelSettings s) {
                    return MarkResult.NOTHING;
                }

                @Override
                public void close() {
                    // nothing
                }
            };
        }
    };

    private final EmailHeldMailReview review = new EmailHeldMailReview(ledger, transport, new MimeMessageParser(new HtmlToMarkdownConverter()),
            mock(EmailSenderListAudit.class));

    private LedgerEntry held(byte[] raw, String messageId) {
        Instant now = Instant.now();
        String hash = new MailTransport.FoundMessage(raw, now, "x").sha256();
        LedgerEntry row = new LedgerEntry("row-1", EmailInboundProcessorTest.INTEGRATION, Kind.TRIGGER, Direction.IN, messageId, null,
                "imap:INBOX:1:1", "in:1", "stranger@partner.com", State.HELD, 0, now.plus(Duration.ofDays(7)), null, null, "held:not_allowlisted",
                now,
                now, now.plus(Duration.ofDays(30)), null, hash, null, "aligned-pass", "held:not_allowlisted");
        ledger.put(row);
        return row;
    }

    @Test
    @DisplayName("the preview is the held mail re-read by its Message-ID and hash: subject, attachments, the text cut at 4,000 characters")
    void preview() throws Exception {
        EmailTestMail mail = EmailTestMail.mail().from("stranger@partner.com").subject("Quote").body("x".repeat(5000))
                .attachment("offer.pdf", "application/pdf", "%PDF-1.4");
        byte[] raw = mail.bytes();
        LedgerEntry row = held(raw, mail.messageId());
        answer = new MailTransport.FoundMessage(raw, Instant.now(), "imap:EDDI/Held:1:1");

        var preview = review.preview(EmailInboundProcessorTest.INTEGRATION, EmailInboundProcessorTest.integration(Map.of()), row);

        assertEquals("Quote", preview.subject());
        assertEquals(List.of("offer.pdf"), preview.attachments());
        assertEquals(EmailHeldMailReview.PREVIEW_CHARS, preview.text().length());
        assertTrue(preview.textTruncated());
        assertEquals(List.of(mail.messageId() + "|" + row.contentHash()), asked, "asked for exactly the held mail");
        assertTrue(preview.item().runAndAllowOffered());
    }

    @Test
    @DisplayName("the preview reads through the integration's own transport: a Graph integration never opens IMAP")
    void previewOverGraph() throws Exception {
        EmailTestMail mail = EmailTestMail.mail().from("stranger@partner.com").subject("Quote");
        byte[] raw = mail.bytes();
        LedgerEntry row = held(raw, mail.messageId());
        MailTransport imap = mock(MailTransport.class);
        when(imap.id()).thenReturn("imap");
        MailTransport graph = mock(MailTransport.class);
        when(graph.id()).thenReturn("graph");
        MailTransport.MailboxSession session = mock(MailTransport.MailboxSession.class);
        when(graph.open(any(), any())).thenReturn(session);
        when(session.findByMessageId(any(), any(), anyLong(), any(), any()))
                .thenReturn(Optional.of(new MailTransport.FoundMessage(raw, Instant.now(), "graph:m1")));
        var routed = new EmailHeldMailReview(ledger, new MailTransports(List.of(imap, graph)),
                new MimeMessageParser(new HtmlToMarkdownConverter()), mock(EmailSenderListAudit.class));
        var config = EmailInboundProcessorTest.integration(Map.of());
        config.setPlatformConfig(Map.of("mode", "trigger", "transport", "graph", "connection", "graph-mail", "address", "support@example.com",
                "processedAction", "move:EDDI Processed"));

        assertEquals("Quote", routed.preview(EmailInboundProcessorTest.INTEGRATION, config, row).subject());
        verify(imap, never()).open(any(), any());
    }

    @Test
    @DisplayName("the preview reads as much of the mail as a turn does: up to the configured limits")
    void previewWithinTheConfiguredLimits() throws Exception {
        for (boolean html : new boolean[]{false, true}) {
            EmailTestMail mail = EmailTestMail.mail().from("stranger@partner.com").body((html ? "<p>" : "") + "first " + "x".repeat(500) + " last");
            byte[] raw = new String(mail.bytes(), StandardCharsets.UTF_8).replace("text/plain", html ? "text/html" : "text/plain")
                    .getBytes(StandardCharsets.UTF_8);
            LedgerEntry row = held(raw, mail.messageId());
            answer = new MailTransport.FoundMessage(raw, Instant.now(), "imap:EDDI/Held:1:1");
            var configuration = EmailInboundProcessorTest.integration(Map.of());

            assertTrue(review.preview(EmailInboundProcessorTest.INTEGRATION, configuration, row).text().endsWith(" last"));

            review.maxHtmlCharacters = html ? 100 : MailLimits.DEFAULT_MAX_HTML_CHARACTERS;
            review.maxPlainCharacters = html ? MailLimits.DEFAULT_MAX_PLAIN_CHARACTERS : 100;
            var preview = review.preview(EmailInboundProcessorTest.INTEGRATION, configuration, row);

            assertTrue(preview.text().startsWith("first x") && preview.text().length() <= 100, preview.text());
            assertTrue(preview.textTruncated(), "cut at the configured limit, html=" + html);
        }
    }

    @Test
    @DisplayName("another mail carrying the Message-ID, or none at all, is never shown")
    void mismatchIsRefused() {
        EmailTestMail mail = EmailTestMail.mail().from("stranger@partner.com");
        LedgerEntry row = held(mail.bytes(), mail.messageId());
        answer = new MailTransport.FoundMessage(EmailTestMail.mail().body("Something else").bytes(), Instant.now(), "imap:INBOX:1:2");
        var config = EmailInboundProcessorTest.integration(Map.of());

        assertThrows(EmailHeldMailReview.PreviewUnavailable.class, () -> review.preview(EmailInboundProcessorTest.INTEGRATION, config, row));
        answer = null;
        assertThrows(EmailHeldMailReview.PreviewUnavailable.class, () -> review.preview(EmailInboundProcessorTest.INTEGRATION, config, row));
    }

    @Test
    @DisplayName("heldRow: only a HELD trigger row of the integration named")
    void heldRow() {
        LedgerEntry row = held(EmailTestMail.mail().bytes(), "<m@x>");
        assertTrue(review.heldRow(EmailInboundProcessorTest.INTEGRATION, row.id()).isPresent());
        assertTrue(review.heldRow("ffffffffffffffffffffffff", row.id()).isEmpty());
        ledger.transitionReview(row.id(), State.HELD, State.REFUSED, "discarded:not_allowlisted", null, null, null, "review_discarded",
                Instant.now());
        assertTrue(review.heldRow(EmailInboundProcessorTest.INTEGRATION, row.id()).isEmpty());
    }
}
