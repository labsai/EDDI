/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.reply;

import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.engine.mail.DkimVerifier;
import ai.labs.eddi.engine.mail.DmarcAlignment;
import ai.labs.eddi.engine.mail.E2eMailDns;
import ai.labs.eddi.engine.mail.InboundMail;
import ai.labs.eddi.engine.mail.MailAddress;
import ai.labs.eddi.engine.mail.MailAuthentication;
import ai.labs.eddi.engine.mail.MailLimits;
import ai.labs.eddi.engine.mail.MimeMessageParser;
import ai.labs.eddi.engine.mail.SenderAuthenticator;
import ai.labs.eddi.modules.ingestion.HtmlToMarkdownConverter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("DeliveryReportProof")
class DeliveryReportProofTest {

    private static final String FAILED = "alice@supplier.com";

    private static EmailChannelSettings settings(Map<String, String> extra) {
        Map<String, String> pc = new HashMap<>(Map.of("mode", "conversation", "transport", "imap", "connection", "mailbox", "host",
                "imap.contoso.com", "address", "support@contoso.com", "smtpHost", "smtp.office365.com"));
        pc.putAll(extra);
        return EmailChannelSettings.from(pc);
    }

    private static boolean believed(String from, boolean authenticated, Map<String, String> extra) {
        return believed(from, authenticated, extra, FAILED);
    }

    private static boolean believed(String from, boolean authenticated, Map<String, String> extra, String failed) {
        return believed(from, authenticated ? from.substring(from.indexOf('@') + 1) : null, extra, failed);
    }

    private static boolean believed(String from, String signer, Map<String, String> extra, String failed) {
        var authentication = new MailAuthentication(
                signer != null ? MailAuthentication.Verdict.ALIGNED_PASS : MailAuthentication.Verdict.FAIL, signer);
        var report = new InboundMail("<r@x.example>", false, null, null, from == null ? null : new MailAddress(from, null), null, null, null, "s",
                null, "", null, false, false, null, null, null, authentication, null, 0);
        return DeliveryReportProof.of(report, settings(extra)).test(failed);
    }

    @ParameterizedTest(name = "{0} about {1}: {2}")
    @DisplayName("below a provider's domain each name is an organisation of its own")
    @CsvSource({"postmaster@supplier.onmicrosoft.com, a@supplier.onmicrosoft.com, true",
            "postmaster@other.onmicrosoft.com, a@supplier.onmicrosoft.com, false",
            "postmaster@other.onmicrosoft.com, a@supplier.com, false", "postmaster@contoso.onmicrosoft.com, a@supplier.com, true",
            "postmaster@Contoso.OnMicrosoft.com, a@supplier.com, true", "mailer-daemon@other.mailgun.org, a@supplier.mailgun.org, false",
            "mailer-daemon@supplier.mailgun.org, a@supplier.mailgun.org, true", "mailer-daemon@u1.sendgrid.net, a@supplier.com, false",
            "mailer-daemon@sendgrid.net, a@supplier.com, true", "mailer-daemon@smtp.sendgrid.net, a@supplier.com, true"})
    void sharedDomains(String from, String failed, boolean expected) {
        assertEquals(expected,
                believed(from, true, Map.of("trustedBounceDomains", "contoso.onmicrosoft.com", "smtpHost", "smtp.sendgrid.net"), failed));
    }

    @ParameterizedTest(name = "{0} about {1}: {2}")
    @DisplayName("a report is believed from a name above or below the address's domain, not from one beside it")
    @CsvSource({"postmaster@other.provider.example, a@supplier.provider.example, false",
            "postmaster@supplier.provider.example, a@supplier.provider.example, true",
            "mailer-daemon@mx1.supplier.com, a@supplier.com, true", "postmaster@supplier.com, a@sales.supplier.com, true",
            "postmaster@notsupplier.com, a@supplier.com, false", "postmaster@desk.provider.example, a@supplier.com, true",
            "postmaster@out.desk.provider.example, a@supplier.com, true", "postmaster@other.provider.example, a@supplier.com, false",
            "mailer-daemon@out7.relay.example, a@supplier.com, false", "mailer-daemon@relay.example, a@supplier.com, true",
            "mailer-daemon@smtp.relay.example, a@supplier.com, true", "mailer-daemon@p.relay.example, a@supplier.com, false"})
    void besideEachOther(String from, String failed, boolean expected) {
        assertEquals(expected,
                believed(from, true, Map.of("trustedBounceDomains", "desk.provider.example", "smtpHost", "smtp.relay.example"), failed));
    }

    @ParameterizedTest(name = "{0} signed by {1} about {2}: {3}")
    @DisplayName("the domain that signed is held to the same rule as the one in the From")
    @CsvSource({"postmaster@supplier.provider.example, other.provider.example, a@supplier.provider.example, false",
            "postmaster@supplier.provider.example, provider.example, a@supplier.provider.example, true",
            "postmaster@supplier.onmicrosoft.com, other.onmicrosoft.com, a@supplier.onmicrosoft.com, false",
            "mailer-daemon@supplier.com, mail.supplier.com, a@supplier.com, true",
            "mailer-daemon@sendgrid.net, u1.sendgrid.net, a@supplier.com, false", "mailer-daemon@sendgrid.net, sendgrid.net, a@supplier.com, true"})
    void signer(String from, String signer, String failed, boolean expected) {
        assertEquals(expected, believed(from, signer, Map.of("smtpHost", "smtp.sendgrid.net"), failed));
    }

    @ParameterizedTest(name = "{0}: {1}")
    @DisplayName("where anybody can open a mailbox, only the provider's own names are its mail system")
    @CsvSource({"microsoftexchange329e71ec88ae4615bbc36ab6ce41109e@outlook.com, false",
            "microsoftexchange329e71ec88ae4615bbc36ab6ce41109e@hotmail.co.uk, false",
            "microsoftexchange329e71ec88ae4615bbc36ab6ce41109e@t-online.de, false", "microsoftexchange329e71ec88ae4615bbc36ab6ce41109e@qq.com, false",
            "postmaster@outlook.com, true", "mailer-daemon@outlook.com, true", "postmaster@hotmail.co.uk, true"})
    void mailboxServices(String from, boolean expected) {
        assertEquals(expected, believed(from, true, Map.of(), "someone@" + from.substring(from.indexOf('@') + 1)));
    }

    @ParameterizedTest(name = "{0} signed by {1}, sent through {2}: {3}")
    @DisplayName("of a mailbox service the exact domain counts, for the SMTP provider")
    @CsvSource({"mailer-daemon@googlemail.com, googlemail.com, smtp.gmail.com, true",
            "mailer-daemon@evil.gmail.com, evil.gmail.com, smtp.gmail.com, false",
            "mailer-daemon@evil.fastmail.com, evil.fastmail.com, smtp.fastmail.com, false",
            "mailer-daemon@fastmail.com, evil.fastmail.com, smtp.fastmail.com, false",
            "mailer-daemon@fastmail.com, fastmail.com, smtp.fastmail.com, true",
            "mailer-daemon@evil.googlemail.com, evil.googlemail.com, smtp.gmail.com, false",
            "postmaster@outlook.com, outlook.com, smtp-mail.outlook.com, true", "mailer-daemon@yahoo.com, yahoo.com, smtp.mail.yahoo.com, true",
            "mailer-daemon@mail.zoho.com, mail.zoho.com, smtp.zoho.com, true", "mailer-daemon@gmx.net, gmx.net, mail.gmx.net, true"})
    void mailboxServiceDomains(String from, String signer, String smtpHost, boolean expected) {
        assertEquals(expected, believed(from, signer, Map.of("smtpHost", smtpHost), FAILED));
    }

    @ParameterizedTest(name = "{0} signed by {1}: {2}")
    @DisplayName("and for a recipient there")
    @CsvSource({"mailer-daemon@evil.gmail.com, evil.gmail.com, false", "mailer-daemon@gmail.com, evil.gmail.com, false",
            "mailer-daemon@gmail.com, gmail.com, true"})
    void mailboxServiceRecipient(String from, String signer, boolean expected) {
        assertEquals(expected, believed(from, signer, Map.of(), "alice@gmail.com"));
    }

    @ParameterizedTest(name = "{0}: {1}")
    @DisplayName("an authenticated report is believed from the recipient's domain, the mailbox's and its SMTP provider's")
    @CsvSource({"MAILER-DAEMON@mx.supplier.com, true", "postmaster@supplier.com, true", "mailer-daemon@contoso.com, true",
            "postmaster@office365.com, true", "microsoftexchange329e71ec88ae4615bbc36ab6ce41109e@contoso.com, true",
            "mailer-daemon@elsewhere.example, false", "mailer-daemon@supplier.com.elsewhere.example, false", "bob@supplier.com, false",
            "bob@contoso.com, false"})
    void senders(String from, boolean expected) {
        assertEquals(expected, believed(from, true, Map.of()));
    }

    @Test
    @DisplayName("without an aligned pass, or without a sender, nothing is believed")
    void unauthenticated() {
        assertFalse(believed("mailer-daemon@supplier.com", false, Map.of()));
        assertFalse(believed(null, "x.example", Map.of(), FAILED));
    }

    @Test
    @DisplayName("a report signed by the recipient's own mail server is believed; unsigned, or with a signature of unknown age, it is not")
    void realReports() throws Exception {
        E2eMailDns.publishDomain("supplier.com", "proof");
        String date = "Date: " + DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now(ZoneOffset.UTC)) + "\r\n";

        assertTrue(believed(E2eMailDns.sign(report(date), "supplier.com", "proof")));
        assertFalse(believed(report(date)));
        assertFalse(believed(E2eMailDns.sign(report(""), "supplier.com", "proof")));
    }

    private static byte[] report(String date) {
        return ("From: MAILER-DAEMON@mx.supplier.com\r\nTo: support@contoso.com\r\nSubject: Undelivered Mail\r\n" + date
                + "Message-ID: <dsn.1@mx.supplier.com>\r\nMIME-Version: 1.0\r\n"
                + "Content-Type: multipart/report; report-type=delivery-status; boundary=\"DSN\"\r\n\r\n"
                + "--DSN\r\nContent-Type: text/plain\r\n\r\nNot delivered.\r\n--DSN\r\nContent-Type: message/delivery-status\r\n\r\n"
                + "Reporting-MTA: dns; mx.supplier.com\r\n\r\nFinal-Recipient: rfc822; " + FAILED
                + "\r\nAction: failed\r\nStatus: 5.1.1\r\n\r\n--DSN--\r\n").getBytes(StandardCharsets.US_ASCII);
    }

    /** Whether the raw mail is believed, checked with the real authenticator. */
    private static boolean believed(byte[] raw) throws Exception {
        var registry = new SimpleMeterRegistry();
        var dns = new E2eMailDns(registry);
        var authenticator = new SenderAuthenticator(new DkimVerifier(dns), new DmarcAlignment(dns), dns, registry);
        InboundMail mail = new MimeMessageParser(new HtmlToMarkdownConverter()).parse(raw, MailLimits.defaults(), true);
        assertNotNull(mail.deliveryReport());
        return DeliveryReportProof.of(mail.withAuthentication(authenticator.authenticate(raw, mail)), settings(Map.of())).test(FAILED);
    }

    @ParameterizedTest
    @CsvSource({"192.168.1.5, 1.5", "192.168.1.5, 192.168.1.5", "10.0.0.7, 0.7", "2001:db8::1, 2001:db8::1", "relay, relay", "localhost, localhost"})
    @DisplayName("an SMTP host given as an IP address or a bare name has no domain whose reports count")
    void hostWithoutDomain(String smtpHost, String domain) {
        assertFalse(believed("mailer-daemon@" + domain, true, Map.of("smtpHost", smtpHost)));
    }

    @Test
    @DisplayName("a configured relay domain and Gmail's own report domain are believed")
    void configuredAndProvider() {
        assertTrue(believed("mailer-daemon@out.relay.example", true, Map.of("trustedBounceDomains", "relay.example")));
        assertTrue(believed("mailer-daemon@googlemail.com", true, Map.of("smtpHost", "smtp.gmail.com")));
        assertFalse(believed("mailer-daemon@googlemail.com", true, Map.of()));
    }
}
