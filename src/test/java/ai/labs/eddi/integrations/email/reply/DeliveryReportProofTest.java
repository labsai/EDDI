/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.reply;

import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.engine.mail.InboundMail;
import ai.labs.eddi.engine.mail.MailAddress;
import ai.labs.eddi.engine.mail.MailAuthentication;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("DeliveryReportProof")
class DeliveryReportProofTest {

    private static final String FAILED = "alice@supplier.com";

    private static boolean believed(String from, boolean authenticated, Map<String, String> extra) {
        Map<String, String> pc = new HashMap<>(Map.of("mode", "conversation", "transport", "imap", "connection", "mailbox", "host",
                "imap.contoso.com", "address", "support@contoso.com", "smtpHost", "smtp.office365.com"));
        pc.putAll(extra);
        var authentication = new MailAuthentication(
                authenticated ? MailAuthentication.Verdict.ALIGNED_PASS : MailAuthentication.Verdict.FAIL, "x.example");
        var report = new InboundMail("<r@x.example>", false, null, null, from == null ? null : new MailAddress(from, null), null, null, null, "s",
                null, "", null, false, false, null, null, null, authentication, null, 0);
        return DeliveryReportProof.of(report, EmailChannelSettings.from(pc)).test(FAILED);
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
        assertFalse(believed(null, true, Map.of()));
    }

    @Test
    @DisplayName("a configured relay domain and Gmail's own report domain are believed")
    void configuredAndProvider() {
        assertTrue(believed("mailer-daemon@out.relay.example", true, Map.of("trustedBounceDomains", "relay.example")));
        assertTrue(believed("mailer-daemon@googlemail.com", true, Map.of("smtpHost", "smtp.gmail.com")));
        assertFalse(believed("mailer-daemon@googlemail.com", true, Map.of()));
    }
}
