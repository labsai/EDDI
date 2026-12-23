/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mail;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Set;

import static ai.labs.eddi.engine.mail.MailFixtures.message;
import static ai.labs.eddi.engine.mail.MailFixtures.parser;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Small mistakes real senders make: a file name without quotes, a damaged
 * base64 body, an unknown transfer encoding.
 */
@DisplayName("MimeMessageParser: senders' mistakes")
class MimeMessageParserLenientTest {

    private static final byte[] PDF = "%PDF-1.7 a contract".getBytes(StandardCharsets.US_ASCII);
    private static final String PDF_BASE64 = Base64.getEncoder().encodeToString(PDF);

    private static InboundMail parse(String text) throws MailParseException {
        return parser().parse(message(text), MailLimits.defaults(), true);
    }

    private static InboundMail parseWithPart(String partHeaders, String partBody) throws MailParseException {
        return parse("""
                From: a@example.com
                Message-ID: <1@example.com>
                Content-Type: multipart/mixed; boundary=b

                --b
                Content-Type: text/plain

                hello
                --b
                %s

                %s
                --b--
                """.formatted(partHeaders, partBody));
    }

    @Nested
    @DisplayName("a parameter value without quotes")
    class UnquotedValues {

        @Test
        @DisplayName("a document stays an attachment with its whole name, and out of the text")
        void document() throws Exception {
            InboundMail mail = parseWithPart("""
                    Content-Type: application/pdf; name=My File.pdf
                    Content-Disposition: attachment; filename=My File.pdf
                    Content-Transfer-Encoding: base64""", PDF_BASE64);

            assertEquals("hello", mail.text());
            assertEquals(1, mail.attachments().size());
            MailAttachment attachment = mail.attachments().get(0);
            assertEquals("My File.pdf", attachment.filename());
            assertEquals("application/pdf", attachment.contentType());
            assertArrayEquals(PDF, attachment.content().toByteArray());
            assertTrue(mail.anomalies().isEmpty(), mail.anomalies().toString());
        }

        @Test
        @DisplayName("an executable is recognised by its name")
        void executable() throws Exception {
            InboundMail mail = parseWithPart("""
                    Content-Type: application/octet-stream; name=Open me.exe
                    Content-Disposition: attachment; filename=Open me.exe""", "not really a program");

            assertEquals("hello", mail.text());
            assertEquals(MailAttachment.SkipReason.EXECUTABLE, mail.attachments().get(0).skipReason());
            assertEquals("Open me.exe", mail.attachments().get(0).filename());
        }

        @Test
        @DisplayName("of a quoted name followed by other text the quoted part decides whether it is an executable")
        void quotedNameAndMore() throws Exception {
            InboundMail mail = parseWithPart("""
                    Content-Type: application/x-thing; name="run.js" x.pdf
                    Content-Disposition: attachment; filename="run.js" x.pdf""", "abc");

            assertEquals("run.js", mail.attachments().get(0).filename());
            assertEquals(MailAttachment.SkipReason.EXECUTABLE, mail.attachments().get(0).skipReason());
        }

        @ParameterizedTest
        @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
                "attachment; filename=My File.pdf                       | My File.pdf",
                "attachment; filename=My File (1).pdf; size=19          | My File (1).pdf",
                "attachment; size=19; filename = My  File.pdf ;         | My  File.pdf",
                "attachment; filename=Offer [final], v2.pdf             | Offer [final], v2.pdf",
                "attachment; filename=\"run.js\" x.pdf                  | run.js",
                "attachment; filename=\"a.pdf\" and more.exe            | a.pdf",
                "attachment; filename=\"a.pdf\" x; size=19; note=a b   | a.pdf",
                "attachment; filename=\"a \\\"b\\\".pdf\" x             | a \"b\".pdf",
                "attachment; filename=\"a.pdf                          | \"a.pdf",
                "attachment; x=\"a;b\"; filename=My File.pdf            | My File.pdf",
                "attachment; filename=Offer;final version.exe            | Offer;final version.exe",
                "attachment; filename==?utf-8?Q?My_File.pdf?=            | My File.pdf",
                "attachment; filename*=utf-8''My%20File.pdf; note=a b    | My File.pdf",
                "attachment; filename=C:\\Users\\me\\My File.pdf         | My File.pdf",
                "attachment; filename=\"Quoted; name.pdf\"; note=a b    | Quoted; name.pdf"})
        @DisplayName("in Content-Disposition alone the name is read too")
        void dispositionOnly(String disposition, String expected) throws Exception {
            InboundMail mail = parseWithPart("Content-Type: application/x-thing\nContent-Disposition: " + disposition, "abc");

            assertEquals(expected, mail.attachments().get(0).filename());
            assertFalse(mail.attachments().get(0).inline());
        }

        @Test
        @DisplayName("the name of Content-Type serves when Content-Disposition has none")
        void typeOnly() throws Exception {
            InboundMail mail = parseWithPart("Content-Type: application/pdf; name=My File.pdf", "abc");

            assertEquals("My File.pdf", mail.attachments().get(0).filename());
        }

        @Test
        @DisplayName("a text file named so is an attachment, as with quotes")
        void textFile() throws Exception {
            InboundMail unquoted = parseWithPart("Content-Type: text/plain; charset=utf-8; name=My notes.txt", "abc");
            InboundMail quoted = parseWithPart("Content-Type: text/plain; charset=utf-8; name=\"My notes.txt\"", "abc");

            assertEquals("hello", unquoted.text());
            assertEquals(quoted.text(), unquoted.text());
            assertEquals("My notes.txt", unquoted.attachments().get(0).filename());
            assertEquals("My notes.txt", quoted.attachments().get(0).filename());
        }

        @ParameterizedTest
        @ValueSource(strings = {"multipart/mixed; boundary=b; note=a b", "message/rfc822; name=My mail.eml"})
        @DisplayName("the message's own type does not become a multipart or an enclosed message by it: the signature check reads it as text")
        void ownType(String type) throws Exception {
            InboundMail mail = parse("""
                    From: a@example.com
                    Message-ID: <1@example.com>
                    Content-Type: %s

                    --b
                    Content-Type: text/plain

                    inner
                    --b--
                    """.formatted(type));

            assertTrue(mail.text().startsWith("--b"), mail.text());
            assertTrue(mail.attachments().isEmpty());
            assertTrue(mail.anomalies().contains(MailAnomaly.MALFORMED_CONTENT_TYPE), mail.anomalies().toString());
        }

        @Test
        @DisplayName("a mail that is one unquoted document is an attachment")
        void wholeMessage() throws Exception {
            InboundMail mail = parse("""
                    From: a@example.com
                    Message-ID: <1@example.com>
                    Content-Type: application/pdf; name=My File.pdf
                    Content-Transfer-Encoding: base64

                    %s
                    """.formatted(PDF_BASE64));

            assertEquals("", mail.text());
            assertEquals("My File.pdf", mail.attachments().get(0).filename());
            assertArrayEquals(PDF, mail.attachments().get(0).content().toByteArray());
        }

        @Test
        @DisplayName("an enclosed mail is an attachment under its name")
        void enclosedMail() throws Exception {
            InboundMail mail = parseWithPart("Content-Type: message/rfc822; name=My mail.eml", "Subject: x\n\ny");

            assertEquals("hello", mail.text());
            assertEquals("My mail.eml", mail.attachments().get(0).filename());
        }

        @Test
        @DisplayName("a name longer than is read in full stays an executable")
        void overlongName() throws Exception {
            InboundMail mail = parseWithPart(
                    "Content-Type: application/x-thing\nContent-Disposition: attachment; filename=a b"
                            + "x".repeat(MimeMessageParser.MAX_RAW_FILENAME_LENGTH),
                    "abc");

            assertEquals(MailAttachment.SkipReason.EXECUTABLE, mail.attachments().get(0).skipReason());
        }

        @ParameterizedTest
        @ValueSource(strings = {"; a b", "; a=b c", "; a=\"", "; a=\"b\" c", " ", "\\"})
        @DisplayName("a long header is read in one pass")
        void longHeader(String piece) {
            String disposition = "attachment; filename=x y" + piece.repeat(250_000 / piece.length());
            byte[] raw = message("""
                    From: a@example.com
                    Content-Type: application/x-thing
                    Content-Disposition: %s

                    abc
                    """.formatted(disposition));

            InboundMail mail = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> parser().parse(raw, MailLimits.defaults(), true));

            assertEquals(1, mail.attachments().size());
        }

        @Test
        @DisplayName("a type that is none is text, as before")
        void noType() throws Exception {
            InboundMail mail = parseWithPart("Content-Type: nonsense; name=My File.pdf", "abc");

            assertEquals("hello\n\nabc", mail.text());
            assertTrue(mail.anomalies().contains(MailAnomaly.MALFORMED_CONTENT_TYPE), mail.anomalies().toString());
        }
    }

    @Nested
    @DisplayName("a transfer encoding")
    class TransferEncoding {

        @Test
        @DisplayName("damaged, a base64 attachment is read up to there, and the mail says so")
        void damagedAttachment() throws Exception {
            InboundMail mail = parseWithPart("""
                    Content-Type: application/pdf; name=x.pdf
                    Content-Transfer-Encoding: base64""", Base64.getEncoder().encodeToString("%PDF-1.7 a contra".getBytes(StandardCharsets.US_ASCII))
                    + "\nQ");

            MailAttachment attachment = mail.attachments().get(0);
            assertNull(attachment.skipReason());
            assertEquals("%PDF-1.7 a contra", new String(attachment.content().toByteArray(), StandardCharsets.US_ASCII));
            assertEquals(Set.of(MailAnomaly.DAMAGED_BASE64), Set.copyOf(mail.anomalies()));
            assertEquals("hello", mail.text());
            assertFalse(mail.textTruncated());
        }

        @ParameterizedTest
        @ValueSource(strings = {"plain", "html"})
        @DisplayName("damaged, a base64 text is read up to there and counts as cut")
        void damagedBody(String subtype) throws Exception {
            String footer = "\n-- \nTo leave the list write to leave@example.com";
            InboundMail mail = parse("""
                    From: a@example.com
                    Message-ID: <1@example.com>
                    Content-Type: text/%s; charset=utf-8
                    Content-Transfer-Encoding: base64

                    %s
                    """.formatted(subtype, Base64.getEncoder().encodeToString("Bis morgen, @finance!".getBytes(StandardCharsets.UTF_8)) + footer));

            assertEquals("Bis morgen, @finance!", mail.text());
            assertTrue(mail.textTruncated());
            assertEquals(Set.of(MailAnomaly.DAMAGED_BASE64, "plain".equals(subtype) ? MailAnomaly.TEXT_TRUNCATED : MailAnomaly.HTML_TRUNCATED),
                    Set.copyOf(mail.anomalies()));
            assertTrue(MentionExtractor.extract(mail.text(), mail.anomalies(), Map.of("finance", "x")).isEmpty());
        }

        @Test
        @DisplayName("damaged before its first byte, a base64 text is empty and still counts as cut")
        void damagedAtTheStart() throws Exception {
            InboundMail mail = parse("""
                    From: a@example.com
                    Message-ID: <1@example.com>
                    Content-Type: text/plain
                    Content-Transfer-Encoding: base64

                    Q
                    """);

            assertEquals("", mail.text());
            assertTrue(mail.anomalies().contains(MailAnomaly.TEXT_TRUNCATED), mail.anomalies().toString());
            assertTrue(mail.textTruncated());
        }

        @Test
        @DisplayName("a text that is not base64 at all gives next to nothing, and the mail says so")
        void notBase64() throws Exception {
            InboundMail mail = parse("""
                    From: a@example.com
                    Message-ID: <1@example.com>
                    Content-Type: text/plain
                    Content-Transfer-Encoding: base64

                    Good morning, please find the offer below.
                    """);

            assertTrue(mail.text().length() < 10, mail.text());
            assertTrue(mail.anomalies().contains(MailAnomaly.DAMAGED_BASE64), mail.anomalies().toString());
        }

        @Test
        @DisplayName("a damaged alternative is not taken for one that says something else")
        void damagedAlternative() throws Exception {
            String text = "The offer is accepted, please send the contract to our office in Vienna by the end of the week.";
            String encoded = Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
            InboundMail mail = parse("""
                    From: a@example.com
                    Message-ID: <1@example.com>
                    Content-Type: multipart/alternative; boundary=b

                    --b
                    Content-Type: text/plain
                    Content-Transfer-Encoding: base64

                    %s
                    --b
                    Content-Type: text/html

                    <p>%s</p>
                    --b--
                    """.formatted(encoded.substring(0, 60) + "*" + encoded.substring(61), text));

            assertEquals(text.substring(0, 45), mail.text());
            assertEquals(Set.of(MailAnomaly.DAMAGED_BASE64, MailAnomaly.TEXT_TRUNCATED), Set.copyOf(mail.anomalies()));
        }

        @Test
        @DisplayName("without its padding a base64 text is complete")
        void noPadding() throws Exception {
            InboundMail mail = parse("""
                    From: a@example.com
                    Message-ID: <1@example.com>
                    Content-Type: text/plain
                    Content-Transfer-Encoding: base64

                    %s
                    """.formatted(Base64.getEncoder().encodeToString("Please call me".getBytes(StandardCharsets.US_ASCII)).replace("=", "")));

            assertEquals("Please call me", mail.text());
            assertTrue(mail.anomalies().isEmpty(), mail.anomalies().toString());
        }

        @ParameterizedTest
        @ValueSource(strings = {"x-unknown", "utf-8", "8-bit", "none"})
        @DisplayName("nobody knows leaves the content as it is")
        void unknown(String encoding) throws Exception {
            InboundMail text = parse("""
                    From: a@example.com
                    Message-ID: <1@example.com>
                    Content-Type: text/plain
                    Content-Transfer-Encoding: %s

                    hello there
                    """.formatted(encoding));
            InboundMail attachment = parseWithPart("Content-Type: application/x-thing; name=x\nContent-Transfer-Encoding: " + encoding, "abc");

            assertEquals("hello there", text.text());
            assertTrue(text.anomalies().contains(MailAnomaly.UNKNOWN_TRANSFER_ENCODING), text.anomalies().toString());
            assertEquals("abc", new String(attachment.attachments().get(0).content().toByteArray(), StandardCharsets.US_ASCII).strip());
        }

        @ParameterizedTest
        @CsvSource({"BASE64, aGVsbG8gdGhlcmU=", "Quoted-Printable, hello=20there", "base64 (a comment), aGVsbG8gdGhlcmU=", "7BIT, hello there",
                "binary, hello there"})
        @DisplayName("the known ones are decoded as before")
        void known(String encoding, String body) throws Exception {
            InboundMail mail = parse("""
                    From: a@example.com
                    Message-ID: <1@example.com>
                    Content-Type: text/plain
                    Content-Transfer-Encoding: %s

                    %s
                    """.formatted(encoding, body));

            assertEquals("hello there", mail.text());
        }

        @Test
        @DisplayName("of an enclosed message is ignored, as before: the library does not decode one")
        void enclosedMessage() throws Exception {
            InboundMail mail = parseWithPart("Content-Type: message/rfc822\nContent-Transfer-Encoding: base64", "Subject: x\n\ny");

            assertTrue(new String(mail.attachments().get(0).content().toByteArray(), StandardCharsets.US_ASCII).startsWith("Subject: x"));
        }
    }

    @Test
    @DisplayName("a multipart without any part is reported, not read as an empty mail")
    void emptyMultipart() throws Exception {
        InboundMail mail = parse("""
                From: a@example.com
                Message-ID: <1@example.com>
                Content-Type: multipart/mixed; boundary=b

                hello
                """);

        assertEquals("", mail.text());
        assertTrue(mail.anomalies().contains(MailAnomaly.MALFORMED_PART), mail.anomalies().toString());
    }
}
