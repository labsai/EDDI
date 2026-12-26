/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mail;

import ai.labs.eddi.modules.ingestion.HtmlToMarkdownConverter;
import ai.labs.eddi.utils.LogCaptureSupport;
import com.sun.management.ThreadMXBean;
import org.jsoup.nodes.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.logging.LogRecord;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static ai.labs.eddi.engine.mail.MailFixtures.parser;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The parse stays proportional to the message, and a message that breaks the
 * parse leaves as a {@link MailParseException}.
 */
@DisplayName("MimeMessageParser: work bounds")
class MimeMessageParserWorkTest {

    /**
     * Far above what a parse that reads each header once takes, well under a
     * second.
     */
    private static final Duration LIMIT = Duration.ofSeconds(5);

    /** Room for the 700,000-character headers below. */
    private static final MailLimits WIDE_HEADERS = new MailLimits(0, 1024 * 1024, 0, 0, 0, 0, 0);

    /** 175,000 folds. */
    private static final String FOLDS = "\r\n a".repeat(175_000);

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] mail(String headers, String body) {
        return bytes("Message-ID: <x@example.com>\r\n" + headers + "\r\n\r\n" + body);
    }

    private static byte[] mailWithPart(String partHeaders, String partBody) {
        return mail("From: a@example.com\r\nContent-Type: multipart/mixed; boundary=b",
                "--b\r\nContent-Type: text/plain\r\n\r\nhello\r\n--b\r\n" + partHeaders + "\r\n\r\n" + partBody + "\r\n--b--\r\n");
    }

    private static InboundMail parseInTime(byte[] raw, MailLimits limits) {
        return assertTimeoutPreemptively(LIMIT, () -> parser().parse(raw, limits, true));
    }

    /** What this thread allocated, once everything the parse needs is loaded. */
    private static long allocatedMegabytes(Executable work) {
        assertDoesNotThrow(() -> parser().parse(mailWithPart("Content-Type: application/pdf", "abc"), MailLimits.defaults(), true));
        ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        long before = threads.getCurrentThreadAllocatedBytes();
        assertDoesNotThrow(work);
        return (threads.getCurrentThreadAllocatedBytes() - before) >> 20;
    }

    @Nested
    @DisplayName("runs of line breaks in HTML")
    class LineBreakRuns {

        @ParameterizedTest(name = "{1} x {0}")
        @CsvSource({"<br>, 10", "<p>, 10", "<br>, 1500", "<p>, 1500", "<br>, 100000", "<p>, 100000"})
        void htmlOnly(String element, int count) {
            InboundMail mail = parseInTime(mail("From: a@example.com\r\nContent-Type: text/html", "x" + element.repeat(count) + "y"),
                    MailLimits.defaults());

            assertEquals("x\n\ny", mail.text());
            assertEquals(InboundMail.BodySource.HTML, mail.bodySource());
        }

        @ParameterizedTest(name = "{1} x {0}")
        @CsvSource({"<br>, 10", "<br>, 100000", "<p>, 100000"})
        void besideAPlainText(String element, int count) {
            InboundMail mail = parseInTime(mail("From: a@example.com\r\nContent-Type: multipart/alternative; boundary=b",
                    "--b\r\nContent-Type: text/plain\r\n\r\nx y\r\n--b\r\nContent-Type: text/html\r\n\r\nx" + element.repeat(count)
                            + "y\r\n--b--\r\n"),
                    MailLimits.defaults());

            assertEquals("x y", mail.text());
        }
    }

    @Nested
    @DisplayName("folded headers")
    class FoldedHeaders {

        @Test
        @DisplayName("a part's Content-Type: refused as before")
        void partContentType() {
            byte[] raw = mailWithPart("Content-Type: text/plain; x=" + FOLDS, "abc");

            var error = assertTimeoutPreemptively(LIMIT,
                    () -> assertThrows(MailParseException.class, () -> parser().parse(raw, WIDE_HEADERS, true)));

            assertEquals(MailParseException.Reason.MALFORMED, error.getReason());
        }

        @Test
        @DisplayName("a multipart's Content-Transfer-Encoding: the part is skipped as before")
        void partTransferEncoding() {
            InboundMail mail = parseInTime(mailWithPart("Content-Type: multipart/mixed; boundary=c\r\nContent-Transfer-Encoding: 7bit" + FOLDS,
                    "--c\r\n\r\nabc\r\n--c--"), WIDE_HEADERS);

            assertEquals("hello", mail.text());
            assertTrue(mail.anomalies().contains(MailAnomaly.MALFORMED_PART));
        }

        @Test
        @DisplayName("a part's Content-ID")
        void partContentId() {
            InboundMail mail = parseInTime(mailWithPart("Content-Type: application/pdf\r\nContent-ID: <id@example.com>" + FOLDS, "abc"),
                    WIDE_HEADERS);

            assertEquals(1, mail.attachments().size());
            assertTrue(mail.attachments().get(0).contentId().startsWith("<id@example.com> a a"), mail.attachments().get(0).contentId());
        }

        @Test
        @DisplayName("a part's Content-Disposition, read by the mail library itself")
        void partContentDisposition() {
            InboundMail mail = parseInTime(
                    mailWithPart("Content-Type: application/pdf\r\nContent-Disposition: attachment; filename=" + "\r\n ".repeat(160_000) + "x.pdf",
                            "abc"),
                    WIDE_HEADERS);

            assertEquals("x.pdf", mail.attachments().get(0).filename());
        }

        @Test
        @DisplayName("the Message-ID of the message a report encloses")
        void enclosedMessageId() {
            InboundMail mail = parseInTime(mail("From: a@example.com\r\nContent-Type: multipart/report; report-type=delivery-status; boundary=b",
                    "--b\r\nContent-Type: message/delivery-status\r\n\r\nReporting-MTA: dns; mx.example.com\r\n\r\nFinal-Recipient: rfc822; c@example.com\r\n"
                            + "--b\r\nContent-Type: message/rfc822\r\n\r\nMessage-ID: <y@example.com>" + FOLDS + "\r\n\r\nbody\r\n--b--\r\n"),
                    WIDE_HEADERS);

            assertEquals("<y@example.com>", mail.deliveryReport().originalMessageId());
        }

        @ParameterizedTest
        @ValueSource(strings = {"In-Reply-To: <y@example.com>", "References: <y@example.com>", "Subject: hello", "Date: today",
                "Auto-Submitted: no", "Content-Type: text/plain; charset=utf-8; x=y"})
        void topLevel(String header) {
            byte[] raw = mail("From: a@example.com\r\n" + header + FOLDS, "abc");

            assertTimeoutPreemptively(LIMIT, () -> {
                try {
                    assertEquals("abc", parser().parse(raw, WIDE_HEADERS, true).text());
                } catch (MailParseException e) {
                    assertTrue(header.startsWith("Content-Type"), e.getMessage());
                }
            });
        }

        @ParameterizedTest(name = "{0} with {1}")
        @CsvSource(delimiter = '|', value = {"From|plain folds", "To|plain folds", "Cc|plain folds", "Reply-To|plain folds", "From|escaped folds",
                "To|escaped folds"})
        void addressFields(String name, String kind) {
            // An escaped fold ("\" before the line break) keeps its line break in the first
            // unfolding, and the mail library's address parser unfolds once more.
            String fold = kind.startsWith("plain") ? "\r\n " : "\\\r\n ";
            byte[] raw = mail(
                    ("From".equals(name) ? "" : "From: a@example.com\r\n") + name + ": a@example.com" + fold.repeat(700_000 / fold.length()),
                    "abc");

            InboundMail mail = parseInTime(raw, WIDE_HEADERS);

            assertEquals("a@example.com", mail.fromAddress());
            assertEquals("To".equals(name) ? 1 : 0, mail.to().size());
            assertEquals("Cc".equals(name) ? 1 : 0, mail.cc().size());
            assertEquals("Reply-To".equals(name) ? 1 : 0, mail.replyTo().size());
        }

        @Test
        @DisplayName("an ordinary long To and References keep every entry")
        void ordinaryLongHeaders() throws Exception {
            String to = IntStream.range(0, 500).mapToObj(i -> "\"Doe, Person " + i + "\" <person" + i + "@example.com>")
                    .collect(Collectors.joining(",\r\n "));
            String references = IntStream.range(0, 90).mapToObj(i -> "<message-" + i + "@mail.example.com>").collect(Collectors.joining("\r\n "));

            InboundMail mail = parser().parse(mail("From: a@example.com\r\nTo: " + to + "\r\nReferences: " + references, "abc"),
                    MailLimits.defaults(), true);

            assertEquals(500, mail.to().size());
            assertEquals("Doe, Person 499", mail.to().get(499).displayName());
            assertEquals(90, mail.references().size());
            assertEquals("<message-89@mail.example.com>", mail.references().get(89));
        }
    }

    @Nested
    @DisplayName("a part's header block")
    class PartHeaderBlock {

        private static byte[] withPartHeaders(int characters) {
            String line = "X-Filler: " + "y".repeat(88) + "\r\n";
            return mailWithPart(line.repeat(characters / 100) + "Content-Type: application/pdf; name=x.pdf", "abc");
        }

        @Test
        @DisplayName("over the header limit it refuses the message, like the message's own header block")
        void overTheLimit() {
            var error = assertThrows(MailParseException.class, () -> parser().parse(withPartHeaders(300_000), MailLimits.defaults(), true));

            assertEquals(MailParseException.Reason.HEADERS_TOO_LARGE, error.getReason());
        }

        @Test
        @DisplayName("within it the part is read")
        void withinTheLimit() throws Exception {
            InboundMail mail = parser().parse(withPartHeaders(200_000), MailLimits.defaults(), true);

            assertEquals("x.pdf", mail.attachments().get(0).filename());
        }

        /** Parts whose header blocks have about so many characters each. */
        private static byte[] withPartsOfHeaders(int parts, int characters) {
            String part = "--b\r\n" + ("X-Filler: " + "y".repeat(88) + "\r\n").repeat(characters / 100)
                    + "Content-Type: application/pdf; name=x.pdf\r\n\r\nabc\r\n";
            return ("From: a@example.com\r\nContent-Type: multipart/mixed; boundary=b\r\n\r\n" + part.repeat(parts) + "--b--\r\n")
                    .getBytes(StandardCharsets.US_ASCII);
        }

        @Test
        @DisplayName("the blocks of all parts share one limit, which refuses the message as well")
        void allPartsTogether() {
            var error = assertThrows(MailParseException.class,
                    () -> parser().parse(withPartsOfHeaders(6, 200_000), MailLimits.defaults(), true));

            assertEquals(MailParseException.Reason.HEADERS_TOO_LARGE, error.getReason());
            assertTrue(error.getMessage().contains(String.valueOf(MailLimits.DEFAULT_MAX_PART_HEADER_BYTES)), error.getMessage());
        }

        @Test
        @DisplayName("nested parts count towards the same limit")
        void nestedParts() {
            String inner = new String(withPartsOfHeaders(3, 200_000), StandardCharsets.US_ASCII);
            inner = inner.substring(inner.indexOf("--b")).replace("--b", "--c");
            String nested = "--b\r\nContent-Type: multipart/mixed; boundary=c\r\n\r\n" + inner;
            byte[] raw = ("From: a@example.com\r\nContent-Type: multipart/mixed; boundary=b\r\n\r\n" + nested + nested + "--b--\r\n")
                    .getBytes(StandardCharsets.US_ASCII);

            var error = assertThrows(MailParseException.class, () -> parser().parse(raw, MailLimits.defaults(), true));

            assertEquals(MailParseException.Reason.HEADERS_TOO_LARGE, error.getReason());
        }

        @Test
        @DisplayName("within it every part is read, also as many parts as a message may have with long headers each")
        void allPartsWithinTheLimit() throws Exception {
            assertEquals(5, parser().parse(withPartsOfHeaders(5, 200_000), MailLimits.defaults(), true).attachments().size());

            MailLimits manyAttachments = new MailLimits(0, 0, 0, 0, 1_000, 0, 0);
            assertEquals(250, parser().parse(withPartsOfHeaders(250, 3_900), manyAttachments, true).attachments().size());
        }

        @Test
        @DisplayName("a limit that is used up leaves parts without headers readable")
        void usedUp() throws Exception {
            int headers = "Content-Type: application/pdf\r\n\r\n".length();
            MailLimits exact = new MailLimits(0, 0, 0, 0, 0, 0, 0, 0, 0, headers);
            byte[] raw = ("From: a@example.com\r\nContent-Type: multipart/mixed; boundary=b\r\n\r\n--b\r\nContent-Type: application/pdf\r\n\r\nabc\r\n"
                    + "--b\r\n\r\nhello\r\n--b--\r\n").getBytes(StandardCharsets.US_ASCII);

            InboundMail mail = parser().parse(raw, exact, true);

            assertEquals("hello", mail.text());
            assertEquals(1, mail.attachments().size());
        }

        @Test
        @DisplayName("a block over the limit is refused before an object exists for each of its lines")
        void manyLines() {
            byte[] raw = mailWithPart("a:\r\n".repeat(2_000_000) + "Content-Type: application/pdf", "abc");

            long megabytes = allocatedMegabytes(() -> {
                var error = assertThrows(MailParseException.class, () -> parser().parse(raw, MailLimits.defaults(), true));
                assertEquals(MailParseException.Reason.HEADERS_TOO_LARGE, error.getReason());
            });

            assertTrue(megabytes < 100, megabytes + " MB allocated");
        }

        @Test
        @DisplayName("of an enclosed message only as much is read as its own header block could have")
        void enclosedMessage() {
            byte[] raw = ("From: a@example.com\r\nContent-Type: multipart/report; report-type=delivery-status; boundary=b\r\n\r\n--b\r\n"
                    + "Content-Type: message/rfc822\r\n\r\nMessage-ID: <original@example.com>\r\n" + "a:\r\n".repeat(2_000_000) + "\r\n--b--\r\n")
                    .getBytes(StandardCharsets.US_ASCII);

            long megabytes = allocatedMegabytes(() -> {
                InboundMail mail = parser().parse(raw, MailLimits.defaults(), true);
                assertEquals(1, mail.attachments().size());
            });

            assertTrue(megabytes < 100, megabytes + " MB allocated");
        }
    }

    @Nested
    @DisplayName("plain text")
    class PlainText {

        private static final int LIMIT_CHARACTERS = MailLimits.defaults().maxPlainCharacters();
        private static final String TYPE = "From: a@example.com\r\nContent-Type: text/plain";

        private static byte[] alternative(String plain, String html) {
            return mail("From: a@example.com\r\nContent-Type: multipart/alternative; boundary=b", "--b\r\nContent-Type: text/plain\r\n\r\n" + plain
                    + "\r\n--b\r\nContent-Type: text/html\r\n\r\n" + html + "\r\n--b--\r\n");
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "; format=flowed"})
        @DisplayName("text over the limit is cut before an object exists for each of its lines")
        void manyLines(String format) {
            byte[] raw = mail(TYPE + format, "a\r\n".repeat(4_000_000));

            long megabytes = allocatedMegabytes(() -> {
                InboundMail mail = parser().parse(raw, MailLimits.defaults(), true);
                assertEquals(MailLimits.defaults().maxOutputCharacters(), mail.text().length());
                assertTrue(mail.textTruncated());
            });

            assertTrue(megabytes < 400, megabytes + " MB allocated");
        }

        @Test
        @DisplayName("so is that of a multipart/alternative, before it is compared with the HTML")
        void manyLinesInAnAlternative() {
            byte[] raw = alternative("ab\r\n".repeat(4_000_000), "<p>ab</p>");

            long megabytes = allocatedMegabytes(() -> assertTrue(parser().parse(raw, MailLimits.defaults(), true).textTruncated()));

            assertTrue(megabytes < 400, megabytes + " MB allocated");
        }

        @Test
        @DisplayName("the limit can be set, and does not depend on how much text is produced")
        void ownLimit() throws Exception {
            byte[] raw = mail(TYPE, "word ".repeat(1_000));

            InboundMail cut = parser().parse(raw, MailLimits.defaults().withMaxPlainCharacters(100), true);

            assertTrue(cut.text().length() <= 100, cut.text());
            assertTrue(cut.textTruncated());
            assertTrue(cut.anomalies().contains(MailAnomaly.TEXT_TRUNCATED), cut.anomalies().toString());
            assertFalse(parser().parse(raw, MailLimits.defaults().withMaxPlainCharacters(5_000), true).textTruncated());
            assertEquals(MailLimits.DEFAULT_MAX_PLAIN_CHARACTERS, MailLimits.defaults().withMaxOutputCharacters(500_000).maxPlainCharacters());
        }

        @Test
        @DisplayName("the limit holds for all plain-text parts together")
        void severalParts() throws Exception {
            String part = "--b\r\nContent-Type: text/plain\r\n\r\n" + "x".repeat(LIMIT_CHARACTERS / 2 + 1) + "\r\n";

            InboundMail one = parser().parse(mail("From: a@example.com\r\nContent-Type: multipart/mixed; boundary=b", part + "--b--\r\n"),
                    MailLimits.defaults(), true);
            InboundMail two = parser().parse(mail("From: a@example.com\r\nContent-Type: multipart/mixed; boundary=b", part + part + "--b--\r\n"),
                    MailLimits.defaults(), true);

            assertFalse(one.anomalies().contains(MailAnomaly.TEXT_TRUNCATED), one.anomalies().toString());
            assertTrue(two.anomalies().contains(MailAnomaly.TEXT_TRUNCATED), two.anomalies().toString());
        }

        @Test
        @DisplayName("a reply above a very long quote keeps its words, loses the quote, and says that text was left out")
        void replyAboveALongQuote() throws Exception {
            String quote = "On Tue, 24 Oct 2026 at 10:15, Alice Example <alice@example.com> wrote:\r\n" + "> quoted words\r\n".repeat(100_000);

            InboundMail mail = parser().parse(mail(TYPE, "Yes, please.\r\n\r\n" + quote), MailLimits.defaults(), true);

            assertEquals("Yes, please.", mail.text());
            assertTrue(mail.quotedHistoryRemoved());
            assertTrue(mail.textTruncated());
        }

        @Test
        @DisplayName("a text within the limit is read whole")
        void withinTheLimit() throws Exception {
            String quote = "On Tue, 24 Oct 2026 at 10:15, Alice Example <alice@example.com> wrote:\r\n" + "> quoted words\r\n".repeat(50_000);

            InboundMail mail = parser().parse(mail(TYPE, "Yes, please.\r\n\r\n" + quote), MailLimits.defaults(), true);

            assertEquals("Yes, please.", mail.text());
            assertFalse(mail.textTruncated());
            assertTrue(mail.anomalies().isEmpty(), mail.anomalies().toString());
        }

        @Test
        @DisplayName("a cut text is still compared with the HTML, for what it says and the HTML does not")
        void alternativesAfterACut() throws Exception {
            String padding = "same words again\r\n".repeat(LIMIT_CHARACTERS / 16);
            String more = "<p>one two three four five six seven eight nine ten eleven twelve</p>";

            InboundMail different = parser().parse(
                    alternative("transfer money today to another account please\r\n" + padding, "<p>same words again</p>"),
                    MailLimits.defaults(), true);
            InboundMail shorter = parser().parse(alternative(padding, "<p>same words again</p>" + more), MailLimits.defaults(), true);

            assertTrue(different.anomalies().contains(MailAnomaly.ALTERNATIVES_DIVERGE), different.anomalies().toString());
            assertFalse(shorter.anomalies().contains(MailAnomaly.ALTERNATIVES_DIVERGE), "the missing words may be past the cut");
            assertTrue(shorter.anomalies().contains(MailAnomaly.TEXT_TRUNCATED), shorter.anomalies().toString());
        }
    }

    @Nested
    @DisplayName("HTML with a costly style block")
    class CostlyHtml {

        private static String part(String type, String content) {
            return "Content-Type: " + type + "\n\n" + content + "\n";
        }

        private static String costly() {
            String rules = IntStream.range(0, 200).mapToObj(i -> "i:not(.n" + i + "){color:red;font-size:9px}").collect(Collectors.joining());
            return part("text/html", "<style>" + rules + ".a{font-size:0}</style>\n" + "<i>x</i>\n".repeat(8000));
        }

        private static byte[] mail(int alternatives) {
            String one = part("multipart/alternative; boundary=\"i\"", "--i\n" + part("text/plain", "x") + "--i\n" + costly() + "--i--");
            String all = "--o\n" + one.repeat(1);
            return ("From: a@example.com\n" + part("multipart/mixed; boundary=\"o\"", ("--o\n" + one + "\n").repeat(alternatives) + "--o--"))
                    .getBytes(StandardCharsets.UTF_8);
        }

        @Test
        @DisplayName("all HTML parts of a mail share one limit, which refuses it as too complex")
        void sharedByAllParts() throws Exception {
            assertTrue(parser().parse(mail(1), MailLimits.defaults(), false).text().startsWith("x"));
            var refused = assertThrows(MailParseException.class, () -> parser().parse(mail(8), MailLimits.defaults(), false));
            assertEquals(MailParseException.Reason.TOO_COMPLEX, refused.getReason());
        }

        @Test
        @DisplayName("the header alone is read without converting anything, and says the same about the sender")
        void headersOnly() throws Exception {
            var converter = mock(HtmlToMarkdownConverter.class);
            byte[] raw = mail(8);
            InboundMail headers = new MimeMessageParser(converter).parseHeaders(raw, MailLimits.defaults());
            verifyNoInteractions(converter);
            assertEquals("a@example.com", headers.fromAddress());
            assertEquals(raw.length, headers.rawSize());
            assertEquals("", headers.text());
        }
    }

    @Nested
    @DisplayName("delivery reports")
    class DeliveryReports {

        private static byte[] report(String fields, int parts) {
            return mail("From: a@example.com\r\nContent-Type: multipart/report; report-type=delivery-status; boundary=b",
                    ("--b\r\nContent-Type: message/delivery-status\r\n\r\n" + fields + "\r\n").repeat(parts) + "--b--\r\n");
        }

        @Test
        @DisplayName("a folded field is read in one pass")
        void foldedField() {
            byte[] raw = report("Reporting-MTA: dns; mx.example.com\r\n" + " a\r\n".repeat(16_000), 50);

            long megabytes = allocatedMegabytes(() -> {
                InboundMail mail = parser().parse(raw, MailLimits.defaults(), true);
                assertTrue(mail.deliveryReport().reportingMta().startsWith("mx.example.com a a a"));
            });

            assertTrue(megabytes < 500, megabytes + " MB allocated");
        }

        @Test
        @DisplayName("continuation lines belong to the field before them, whatever stands between")
        void continuationLines() throws Exception {
            InboundMail mail = parser().parse(report("""
                    Reporting-MTA: dns;
                     mx.example.com

                    Final-Recipient: rfc822; bob@example.com
                    Action: failed
                    Status: 5.1.1
                    Diagnostic-Code: smtp; 550
                    \tno such
                    not a field
                      user
                    """.replace("\n", "\r\n"), 1), MailLimits.defaults(), true);

            assertEquals("mx.example.com", mail.deliveryReport().reportingMta());
            DeliveryReport.Recipient recipient = mail.deliveryReport().recipients().get(0);
            assertEquals("bob@example.com", recipient.finalRecipient());
            assertEquals("5.1.1", recipient.status());
            assertEquals("smtp; 550 no such user", recipient.diagnosticCode());
        }
    }

    @Nested
    @DisplayName("a failure in the middle of the parse")
    class Failures {

        private static final String HTML = "From: a@example.com\r\nContent-Type: text/html";
        private static final String ALTERNATIVE = "From: a@example.com\r\nContent-Type: multipart/alternative; boundary=b";
        private static final String ALTERNATIVE_BODY = "--b\r\nContent-Type: text/plain\r\n\r\nx\r\n--b\r\nContent-Type: text/html\r\n\r\n<p>x</p>\r\n--b--\r\n";

        private static MimeMessageParser failingWith(Throwable failure) {
            HtmlToMarkdownConverter converter = mock(HtmlToMarkdownConverter.class);
            when(converter.convertMail(any(Document.class), anyInt(), any())).thenThrow(failure);
            return new MimeMessageParser(converter);
        }

        @Test
        @DisplayName("an error in the depth of the parse refuses the message, wherever it happens")
        void stackOverflow() {
            var failure = new StackOverflowError();

            for (byte[] raw : new byte[][]{mail(HTML, "<p>x</p>"), mail(ALTERNATIVE, ALTERNATIVE_BODY)}) {
                var error = assertThrows(MailParseException.class, () -> failingWith(failure).parse(raw, MailLimits.defaults(), true));
                assertEquals(MailParseException.Reason.MALFORMED, error.getReason());
                assertSame(failure, error.getCause());
            }
        }

        @Test
        @DisplayName("so does an unexpected runtime exception")
        void runtimeException() {
            for (byte[] raw : new byte[][]{mail(HTML, "<p>x</p>"), mail(ALTERNATIVE, ALTERNATIVE_BODY)}) {
                var error = assertThrows(MailParseException.class,
                        () -> failingWith(new IllegalStateException("boom")).parse(raw, MailLimits.defaults(), true));
                assertEquals(MailParseException.Reason.MALFORMED, error.getReason());
            }
        }

        @Test
        @DisplayName("its cause is logged once, with the stack trace and without the mail's text")
        void loggedOnce() {
            var overflow = new StackOverflowError();
            overflow.setStackTrace(
                    Collections.nCopies(1_024, new StackTraceElement("Walk", "visit", "Walk.java", 7)).toArray(StackTraceElement[]::new));
            var quoting = new IllegalStateException("cannot read <Dear Bob>", new IllegalArgumentException("Dear Bob"));
            quoting.addSuppressed(new IllegalStateException("Dear Bob"));

            for (Throwable failure : List.of(overflow, quoting)) {
                List<LogRecord> logged = LogCaptureSupport.captureLogRecordsOf(MimeMessageParser.class, () -> assertThrows(MailParseException.class,
                        () -> failingWith(failure).parse(mail(HTML, "<p>Dear Bob</p>"), MailLimits.defaults(), true)));

                assertEquals(1, logged.size());
                StringWriter text = new StringWriter();
                logged.getFirst().getThrown().printStackTrace(new PrintWriter(text));
                assertTrue(text.toString().startsWith(failure.getClass().getName()), text.toString());
                assertTrue(text.toString().contains("\tat "), text.toString());
                assertTrue(logged.getFirst().getThrown().getStackTrace().length <= MimeMessageParser.LOGGED_FRAMES);
                assertFalse((logged.getFirst().getMessage() + text).contains("Bob"), text.toString());
            }
        }

        @Test
        @DisplayName("a refusal the parser decided on is not logged as a failure")
        void refusalNotLogged() {
            assertTrue(LogCaptureSupport.captureLogRecordsOf(MimeMessageParser.class, () -> assertThrows(MailParseException.class,
                    () -> parser().parse(mail(HTML, "<p>x</p>"), MailLimits.defaults().withMaxRawBytes(10), true))).isEmpty());
        }

        @Test
        @DisplayName("running out of memory is not the message's fault alone and is passed on")
        void outOfMemory() {
            assertThrows(OutOfMemoryError.class,
                    () -> failingWith(new OutOfMemoryError("test")).parse(mail(HTML, "<p>x</p>"), MailLimits.defaults(), true));
        }
    }
}
