/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mail;

import ai.labs.eddi.engine.mail.MailSendException.Category;
import jakarta.mail.MessagingException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("whether a failed send may have been delivered")
class MailSendExceptionTest {

    private static MailSendException smtp(Exception cause, boolean submitting) {
        return SmtpSubmitter.classify(new MessagingException("failed", cause)).whileSubmitting(submitting);
    }

    @Test
    @DisplayName("SMTP: only a failure after the message was handed over is uncertain, a TLS one included")
    void smtpPhases() {
        var timeout = smtp(new SocketTimeoutException("timed out"), false);
        assertEquals(Category.CONNECT, timeout.getCategory());
        assertFalse(timeout.mayHaveBeenDelivered(), "a firewalled relay got nothing");
        assertTrue(smtp(new SocketTimeoutException("timed out"), true).mayHaveBeenDelivered());
        assertFalse(smtp(new SSLException("handshake"), false).mayHaveBeenDelivered());
        assertTrue(smtp(new SSLException("closed"), true).mayHaveBeenDelivered());
    }

    @Test
    @DisplayName("a refusal is certain in either phase")
    void refusals() {
        assertFalse(new MailSendException(Category.REJECTED, false, "deferred", null).whileSubmitting(true).mayHaveBeenDelivered());
        assertFalse(new MailSendException(Category.REJECTED, true, "refused", null).whileSubmitting(true).mayHaveBeenDelivered());
    }

    @Test
    @DisplayName("without a phase the cause decides")
    void withoutAPhase() {
        assertFalse(new MailSendException(Category.CONNECT, false, "x", new ConnectException("refused")).mayHaveBeenDelivered());
        assertTrue(new MailSendException(Category.CONNECT, false, "x", new SocketTimeoutException("read")).mayHaveBeenDelivered());
    }
}
