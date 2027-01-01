/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email;

import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.configs.channels.model.EmailSenderLists;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import ai.labs.eddi.engine.mail.InboundMail;
import ai.labs.eddi.engine.mail.MailLimits;
import ai.labs.eddi.engine.mail.MailParseException;
import ai.labs.eddi.engine.mail.MimeMessageParser;
import ai.labs.eddi.integrations.email.ledger.EmailLedgerGdprParticipant;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Direction;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Kind;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerEntry;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.State;
import ai.labs.eddi.integrations.email.ledger.IEmailSuppressionStore;
import ai.labs.eddi.integrations.email.ledger.InMemoryEmailMessageLedger;
import ai.labs.eddi.modules.ingestion.HtmlToMarkdownConverter;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * An address is the same one in capitals and in small letters, in every script,
 * and addresses that differ in more than that are different ones: wherever an
 * address is compared or recorded.
 */
@DisplayName("the case of an address does not matter, its letters do")
class EmailAddressCaseTest {

    /** U+212A, a letter outside ASCII. */
    private static final String KELVIN = Character.toString(0x212A);

    private static InboundMail mail(String from, String to) throws MailParseException {
        return new MimeMessageParser(new HtmlToMarkdownConverter()).parse(EmailTestMail.mail().from(from).to(to).bytes(), MailLimits.defaults(),
                true);
    }

    @Test
    @DisplayName("a sender list entry stored in quotes names the same address")
    void listedInQuotes() {
        assertTrue(SenderPatterns.matchesAny("alice@example.com", List.of("\"Alice\"@Example.com")));
        assertFalse(SenderPatterns.matchesAny("bob@example.com", List.of("\"alice\"@example.com")));
    }

    @Test
    @DisplayName("an erasure request finds what was recorded for the other spelling")
    void erasure() {
        Instant now = Instant.now();
        var ledger = new InMemoryEmailMessageLedger();
        ledger.insertIfAbsent(
                new LedgerEntry("row-1", "int-1", Kind.TRIGGER, Direction.IN, "<1@firma.example>", null, null, "in:1", "jürgen@firma.example",
                        State.DONE, 1, null, null, null, null, now, now, now.plus(Duration.ofDays(30))));

        assertEquals(1, new EmailLedgerGdprParticipant(ledger, instance(null)).erase("JÜRGEN@firma.example"));
    }

    @Test
    @DisplayName("a sender list entry matches the sender in capitals")
    void senderList() throws Exception {
        String sender = mail("JÜRGEN@firma.example", "x@contoso.com").fromAddress();

        assertEquals("jürgen@firma.example", sender);
        assertTrue(SenderPatterns.matchesAny(sender, List.of("jürgen@firma.example")));
        assertEquals("jürgen@firma.example", EmailSenderLists.normalise("JÜRGEN@firma.example"));
        assertFalse(SenderPatterns.matchesAny(mail(KELVIN + "im@example.com", "x@contoso.com").fromAddress(), List.of("kim@example.com")));
    }

    @Test
    @DisplayName("a suppression holds for one address, in any case")
    void suppression() {
        assertEquals(IEmailSuppressionStore.hash("jürgen@example.com"), IEmailSuppressionStore.hash("JÜRGEN@example.com"));
        assertNotEquals(IEmailSuppressionStore.hash("kim@example.com"), IEmailSuppressionStore.hash(KELVIN + "im@example.com"));
        assertEquals(IEmailSuppressionStore.hash("kim@example.com"), IEmailSuppressionStore.hash("KIM@Example.com"));
    }

    @Test
    @DisplayName("the loop guard knows its own address from another one")
    void loopGuard() throws Exception {
        IEmailMessageLedger ledger = mock(IEmailMessageLedger.class);

        assertEquals(Optional.empty(),
                EmailLoopGuard.check(mail(KELVIN + "asse@contoso.com", "x@contoso.com"), "int-1", "kasse@contoso.com", Set.of(), ledger));
        assertEquals(Optional.of("loop:own_address"),
                EmailLoopGuard.check(mail("KASSE@contoso.com", "x@contoso.com"), "int-1", "kasse@contoso.com", Set.of(), ledger));
    }

    @Test
    @DisplayName("a plus-tag counts for the integration's own address only, and is a label compared in lower case")
    void plusTags() throws Exception {
        assertEquals(Set.of("urgent"), EmailTargetRouting.plusTags("kasse@contoso.com",
                mail("alice@supplier.com", "KASSE+Urgent@contoso.com, " + KELVIN + "asse+other@contoso.com")));
        assertEquals(Set.of("überfällig"),
                EmailTargetRouting.plusTags("kasse@contoso.com", mail("alice@supplier.com", "kasse+ÜBERFÄLLIG@contoso.com")));

        assertTrue(EmailChannelSettings.isPlusAddressOf("KASSE+x@contoso.com", "kasse@contoso.com"));
        assertFalse(EmailChannelSettings.isPlusAddressOf(KELVIN + "asse+x@contoso.com", "kasse@contoso.com"));
    }

    @Test
    @DisplayName("the audit of a sender list change names each by a pseudonym of its own")
    void senderListAudit() {
        var ledger = mock(AuditLedgerService.class);
        when(ledger.isEnabled()).thenReturn(true);
        var pseudonymizer = mock(GdprPseudonymizer.class);
        when(pseudonymizer.pseudonymFor("kim@example.com")).thenReturn("p-kim");
        when(pseudonymizer.pseudonymFor(KELVIN + "im@example.com")).thenReturn("p-other");

        new EmailSenderListAudit(instance(ledger), instance(pseudonymizer), instance(null)).changed("int-1", 3, 4,
                List.of("allow:kim@example.com", "allow:" + KELVIN + "im@example.com"), List.of(), null, false);

        var entry = ArgumentCaptor.forClass(AuditEntry.class);
        verify(ledger).submit(entry.capture());
        assertEquals(List.of("allow:p-kim", "allow:p-other"), entry.getValue().output().get("added"));
    }

    @SuppressWarnings("unchecked")
    private static <T> Instance<T> instance(T bean) {
        Instance<T> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(bean != null);
        when(instance.get()).thenReturn(bean);
        return instance;
    }
}
