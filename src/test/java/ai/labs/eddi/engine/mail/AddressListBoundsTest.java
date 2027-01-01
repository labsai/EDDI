/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mail;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Address headers: how much of one is read, at what cost, and that a mail never
 * silently looks as if it had fewer recipients than it names.
 */
@DisplayName("Address headers: bounds")
class AddressListBoundsTest {

    private static final Duration LIMIT = Duration.ofSeconds(5);

    /** Close to the largest header block a mail may have (256 KB). */
    private static final int LONG = 250_000;

    private static InboundMail parse(String... headers) throws MailParseException {
        String raw = String.join("\r\n", headers) + "\r\nMessage-ID: <1@example.com>\r\nSubject: hello\r\n\r\nbody\r\n";
        return MailFixtures.parser().parse(raw.getBytes(StandardCharsets.UTF_8), MailLimits.defaults(), true);
    }

    private static List<String> addresses(List<MailAddress> mailboxes) {
        return mailboxes.stream().map(MailAddress::address).toList();
    }

    @ParameterizedTest
    @ValueSource(strings = {"<", "(", "[", "\"", "<a@b", "(\"", "<\"", "[<\"("})
    @DisplayName("openers without a partner are read in one pass, and mean what a few of them mean")
    void unpairedOpeners(String opener) throws MailParseException {
        String longCc = "Cc: c@example.com, " + opener.repeat(LONG / opener.length());

        InboundMail mail = assertTimeoutPreemptively(LIMIT, () -> parse("From: a@example.com", "To: b@example.com", longCc));
        InboundMail shorter = parse("From: a@example.com", "To: b@example.com", "Cc: c@example.com, " + opener.repeat(100));

        assertEquals("a@example.com", mail.from().address());
        assertEquals(List.of("b@example.com"), addresses(mail.to()));
        assertEquals(List.of("c@example.com"), addresses(mail.cc()));
        assertEquals(shorter.anomalies(), mail.anomalies());
    }

    @Test
    @DisplayName("an over-long From is no sender")
    void overLongFrom() throws MailParseException {
        InboundMail mail = assertTimeoutPreemptively(LIMIT,
                () -> parse("From: a@example.com" + ", ".repeat(5) + "<".repeat(LONG), "To: b@example.com"));

        assertNull(mail.from());
        assertTrue(mail.anomalies().contains(MailAnomaly.MISSING_FROM), mail.anomalies().toString());
        assertEquals(List.of("b@example.com"), addresses(mail.to()));
    }

    @Test
    @DisplayName("several hundred recipients in one header are all read, names included")
    void manyRecipients() throws MailParseException {
        List<String> expected = IntStream.range(0, 900).mapToObj(i -> "person.number" + i + "@example.com").toList();
        String to = String.join(",\r\n ", expected.stream().map(address -> "\"Person, " + address.substring(0, 6) + "\" <" + address + ">").toList());

        InboundMail mail = parse("From: a@example.com", "To: " + to);

        assertEquals(expected, addresses(mail.to()));
        assertTrue(mail.to().stream().allMatch(mailbox -> "Person, person".equals(mailbox.displayName())));
        assertTrue(mail.anomalies().isEmpty(), mail.anomalies().toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {", ", ",", " ,", "; ", ";", " ; ", ";,", ",\r\n ", ";\r\n\t"})
    @DisplayName("a long list gives every recipient, whichever separator it uses")
    void separators(String separator) throws MailParseException {
        String[] shapes = {"\"Person, %1$d\" <p%1$d@example.com>", "Person %1$d <p%1$d@example.com>", "p%1$d@example.com",
                "p%1$d@example.com (Person %1$d)", "<p%1$d@example.com>"};
        for (String shape : shapes) {
            List<String> entries = IntStream.range(0, 300).mapToObj(shape::formatted).toList();

            assertSameAsShortLists(entries, separator);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {" ", "", "\r\n ", "\t"})
    @DisplayName("addresses in angle brackets need no separator but a blank, in a long list as in a short one")
    void blanksOnly(String separator) throws MailParseException {
        assertSameAsShortLists(IntStream.range(0, 300).mapToObj("<p%d@example.com>"::formatted).toList(), separator);
        assertSameAsShortLists(IntStream.range(0, 300).mapToObj(i -> "Person " + i + " <p" + i + "@example.com>").toList(), separator);
    }

    /**
     * All 300 recipients p0 to p299 are read, whether the list is long or cut into
     * short ones.
     */
    private static void assertSameAsShortLists(List<String> entries, String separator) throws MailParseException {
        String list = String.join(separator, entries);
        assertTrue(list.length() > AddressNormalizer.MAX_LIBRARY_LENGTH);
        List<String> expected = IntStream.range(0, 300).mapToObj(i -> "p" + i + "@example.com").toList();

        InboundMail mail = parse("From: a@example.com", "To: " + list);

        assertEquals(expected, addresses(mail.to()), entries.getFirst());
        assertTrue(mail.anomalies().isEmpty(), mail.anomalies().toString());
        List<String> read = new ArrayList<>();
        for (int i = 0; i < entries.size(); i += 50) {
            read.addAll(addresses(AddressNormalizer.parseList(String.join(separator, entries.subList(i, i + 50))).addresses()));
        }
        assertEquals(expected, read, entries.getFirst());
    }

    @Test
    @DisplayName("a long group gives its members, alone and between other recipients")
    void longGroup() throws MailParseException {
        String members = String.join(", ", IntStream.range(0, 300).mapToObj(i -> "Person " + i + " <p" + i + "@example.com>").toList());

        InboundMail mail = parse("From: a@example.com", "To: first@example.com; Team: " + members + "; last@example.com");

        assertEquals(302, mail.to().size());
        assertEquals("first@example.com", mail.to().getFirst().address());
        assertEquals("Person 299", mail.to().get(300).displayName());
        assertEquals("last@example.com", mail.to().getLast().address());
        assertTrue(mail.anomalies().isEmpty(), mail.anomalies().toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"( (Carl, (C) of Example) c@example.com", "( \"Doe, J\" <c@example.com>",
            "[ \"Doe, J\" <c@example.com> (x, y)"})
    @DisplayName("a stray opener does not hide a later one of its kind that is closed")
    void strayOpener(String entry) {
        String rest = String.join(", ", IntStream.range(0, 300).mapToObj(i -> "p" + i + "@example.com").toList());

        AddressNormalizer.Parsed shorter = AddressNormalizer.parseList("a@example.com, " + entry + ", z@example.com");
        AddressNormalizer.Parsed longer = AddressNormalizer.parseList("a@example.com, " + entry + ", z@example.com, " + rest);

        assertEquals(List.of("a@example.com", "c@example.com", "z@example.com"), addresses(shorter.addresses()));
        assertEquals(shorter.addresses(), longer.addresses().subList(0, 3));
        assertEquals(303, longer.addresses().size());
        assertEquals(shorter.invalid(), longer.invalid());
    }

    @Test
    @DisplayName("an address that is read as part of a name or a group is not lost unseen")
    void addressInsideAName() {
        String many = String.join(" ", IntStream.range(0, 300).mapToObj(i -> "p" + i + "@example.com").toList());

        // No separator at all: not one of them is a mailbox.
        assertEquals(new AddressNormalizer.Parsed(List.of(), 1), AddressNormalizer.parseList(many));
        // A group that nothing ends.
        assertEquals(new AddressNormalizer.Parsed(List.of(), 1), AddressNormalizer.parseList("Team: " + many.replace(" ", ", ")));
        // In front of a group, and a group inside a group.
        for (String filler : List.of("", ", " + many.replace(" ", ", "))) {
            assertEquals(1, AddressNormalizer.parseList("a@example.com Team: b@example.com;" + filler).invalid());
            assertEquals(1, AddressNormalizer.parseList("Team: <b: c@example.com;>;" + filler).invalid());
            // The first bracket takes the whole of the entry as an address.
            assertEquals(1, AddressNormalizer.parseList("< \"Doe, J\" <b@example.com>" + filler).invalid());
        }
    }

    @Test
    @DisplayName("recipients that are read as the display name of the last one are not lost unseen")
    void addressesAsAName() throws MailParseException {
        String entries = String.join(" ", IntStream.range(0, 300).mapToObj(i -> "p" + i + "@example.com").toList());

        for (String list : List.of("p0@example.com p1@example.com", entries)) {
            InboundMail mail = parse("From: a@example.com", "To: " + list + " <last@example.com>");

            assertEquals(List.of("last@example.com"), addresses(mail.to()));
            assertEquals(Set.of(MailAnomaly.INVALID_ADDRESS_SKIPPED), Set.copyOf(mail.anomalies()));
        }
        assertTrue(parse("From: a@example.com", "To: \"b@example.com\" <b@example.com>").anomalies().isEmpty());
    }

    @Test
    @DisplayName("past its limit the rest of a list is left out, and the mail says so")
    void moreThanTheLimit() throws MailParseException {
        String line = String.join(", ", IntStream.range(0, 1_500).mapToObj(i -> "p" + i + "@example.com").toList());

        InboundMail mail = parse("From: a@example.com", "To: " + line, "To: " + line, "Cc: c@example.com", "Reply-To: r@example.com");

        assertEquals(AddressNormalizer.MAX_RECIPIENTS, mail.to().size());
        assertEquals("a@example.com", mail.from().address());
        assertEquals(List.of("c@example.com"), addresses(mail.cc()));
        assertEquals(List.of("r@example.com"), addresses(mail.replyTo()));
        assertTrue(mail.anomalies().contains(MailAnomaly.ADDRESS_LIST_TRUNCATED), mail.anomalies().toString());
        assertFalse(mail.anomalies().contains(MailAnomaly.INVALID_ADDRESS_SKIPPED), mail.anomalies().toString());
    }

    @Test
    @DisplayName("exactly at the limit nothing is left out")
    void atTheLimit() throws MailParseException {
        List<String> entries = IntStream.range(0, AddressNormalizer.MAX_RECIPIENTS).mapToObj(i -> "p" + i + "@example.com").toList();
        String all = String.join(", ", entries);

        InboundMail mail = parse("From: a@example.com", "To: " + all, "Cc: " + all, "Reply-To: " + String.join(", ", entries.subList(0, 50)));

        assertEquals(entries, addresses(mail.to()));
        assertEquals(entries, addresses(mail.cc()));
        assertEquals(entries.subList(0, 50), addresses(mail.replyTo()));
        assertTrue(mail.anomalies().isEmpty(), mail.anomalies().toString());

        InboundMail more = parse("From: a@example.com", "To: " + all, "Reply-To: " + String.join(", ", entries.subList(0, 51)));

        assertEquals(entries.subList(0, 50), addresses(more.replyTo()));
        assertEquals(Set.of(MailAnomaly.ADDRESS_LIST_TRUNCATED), Set.copyOf(more.anomalies()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Reply-To", "To", "Cc"})
    @DisplayName("a long header leaves the other address headers as they are, names included")
    void oneHeaderDoesNotUseUpAnother(String longHeader) throws MailParseException {
        String entries = String.join(", ", IntStream.range(0, 2_500).mapToObj(i -> "=?UTF-8?Q?J=C3=B6rg?= <p" + i + "@example.com>").toList());
        List<String> lines = new ArrayList<>(List.of("From: =?UTF-8?Q?J=C3=B6rg?= <a@example.com>"));
        for (String header : List.of("Reply-To", "To", "Cc")) {
            lines.add(header + ": " + (header.equals(longHeader) ? entries : "=?UTF-8?Q?J=C3=B6rg?= <b@example.com>"));
        }

        InboundMail mail = parse(lines.toArray(String[]::new));

        assertEquals("J\u00F6rg", mail.from().displayName());
        for (var read : Map.of("Reply-To", mail.replyTo(), "To", mail.to(), "Cc", mail.cc()).entrySet()) {
            if (read.getKey().equals(longHeader)) {
                assertEquals("p0@example.com", read.getValue().getFirst().address());
            } else {
                assertEquals(List.of(new MailAddress("b@example.com", "J\u00F6rg")), read.getValue(), read.getKey());
            }
        }
        assertTrue(mail.anomalies().contains(MailAnomaly.ADDRESS_LIST_TRUNCATED), mail.anomalies().toString());
    }

    @Test
    @DisplayName("encoded words are decoded up to one limit for all Cc fields, not for each of them")
    void encodedWordsPerMessage() throws MailParseException {
        String field = "Cc: " + String.join(", ", IntStream.range(0, 100).mapToObj(i -> "=?UTF-8?Q?J=C3=B6rg?= <j" + i + "@example.com>").toList());

        InboundMail mail = parse("From: a@example.com", field, field, field, field, field, field);

        assertEquals(600, mail.cc().size());
        long decoded = mail.cc().stream().filter(mailbox -> mailbox.displayName().startsWith("J") && !mailbox.displayName().contains("?")).count();
        assertEquals(AddressNormalizer.MAX_ENCODED_WORDS, decoded);
    }

    @Test
    @DisplayName("a mailbox with a very long name keeps its address, the name is cut")
    void overLongName() {
        String value = "a@example.com, \"" + "x".repeat(AddressNormalizer.MAX_LIBRARY_LENGTH) + "\" <b@example.com>, c@example.com";

        AddressNormalizer.Parsed parsed = AddressNormalizer.parseList(value);

        assertEquals(List.of("a@example.com", "b@example.com", "c@example.com"), addresses(parsed.addresses()));
        assertEquals("x".repeat(256), parsed.addresses().get(1).displayName());
        assertEquals(0, parsed.invalid());
    }

    @Test
    @DisplayName("any other very long entry is skipped and counted, its neighbours are read")
    void overLongEntry() {
        String tooLong = "x".repeat(AddressNormalizer.MAX_LIBRARY_LENGTH) + "@example.com";

        AddressNormalizer.Parsed parsed = AddressNormalizer.parseList("a@example.com, " + tooLong + ", <" + tooLong + ">, c@example.com");

        assertEquals(List.of("a@example.com", "c@example.com"), addresses(parsed.addresses()));
        assertEquals(2, parsed.invalid());
    }
}
