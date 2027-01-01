/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mail;

import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AddressListReader} against the mail library it stands in for: the same
 * entries for the same text, whatever the text is.
 */
@DisplayName("Address lists: the reader for long ones and the mail library")
class AddressListReaderTest {

    /**
     * Every character that means something in an address list, and two that do not.
     */
    private static final char[] SIGNIFICANT = "a@,;:<>()\"\\[] .".toCharArray();

    /** What real and broken lists are made of. */
    private static final String[] PIECES = {"a@example.com", "<b@example.org>", "Bob <b@example.org>", "\"Doe, Jane\" <jane@example.net>",
            "c@example.com (Carl, (C) of Example)", "Team: d@example.com, \"E, F\" <e@example.org>;", "=?UTF-8?Q?J=C3=B6rg?= <g@example.de>",
            "\"a \\\" b, c\" <h@example.com>", "undisclosed-recipients:;", "Empty Name <>", "\"q,r\"@example.com", "I <i@[192.0.2.1]>",
            "\"x@example.com\" ", "\"x@example.com\" (y)", "Sales: ", "mailto:", "To: ", ";@example.com", "Re:@", " ", "\t", ", ", ",", "; ", ";",
            ":", "(",
            ")", "<", ">", "\"", "\\", "[", "]", "@", ".", "!", "x"};

    @Test
    @DisplayName("every short combination of the significant characters")
    void everyShortText() throws AddressException {
        for (int length = 0; length <= 4; length++) {
            everyText(new char[length], 0);
        }
    }

    private static void everyText(char[] text, int at) throws AddressException {
        if (at == text.length) {
            assertSameEntries(new String(text));
            return;
        }
        for (char c : SIGNIFICANT) {
            text[at] = c;
            everyText(text, at + 1);
        }
    }

    @Test
    @DisplayName("generated lists of ordinary, unusual and broken entries, with every separator")
    void generatedLists() throws AddressException {
        Random random = new Random(20261222);
        for (int i = 0; i < 8_000; i++) {
            assertSameEntries(generated(random, 1 + random.nextInt(20)));
        }
    }

    @Test
    @DisplayName("the same lists beyond the length the library is given")
    void generatedLongLists() throws AddressException {
        Random random = new Random(4_096);
        int longer = 0;
        for (int i = 0; i < 150; i++) {
            String value = generated(random, 400 + random.nextInt(400));
            longer += value.length() > AddressNormalizer.MAX_LIBRARY_LENGTH ? 1 : 0;
            assertSameEntries(value);
        }
        assertTrue(longer > 75, () -> "too few long lists");
    }

    /**
     * A list of some of the pieces only: all of them together are hardly ever a
     * list.
     */
    private static String generated(Random random, int count) {
        int first = random.nextInt(PIECES.length);
        int kinds = 1 + random.nextInt(8);
        int step = 1 + random.nextInt(PIECES.length - 1);
        StringBuilder list = new StringBuilder();
        for (int i = 0; i < count; i++) {
            list.append(PIECES[(first + step * random.nextInt(kinds)) % PIECES.length]);
        }
        return list.toString();
    }

    @Test
    @DisplayName("with the library's bogus-group-name setting off, a header name before a colon is kept as a group")
    void bogusGroupNameSetting() throws AddressException {
        String property = "mail.mime.address.ignorebogusgroupname";
        // The library reads the property once, when its class is loaded: before it is
        // set here, so that no other test is affected.
        InternetAddress.parseHeader("a@example.com", false);
        String before = System.getProperty(property);
        System.setProperty(property, "false");
        try {
            List<InternetAddress> entries = AddressListReader.read("To: alice@example.com");

            assertEquals(1, entries.size());
            assertTrue(entries.get(0).getAddress().startsWith("To:"), entries.get(0).getAddress());
        } finally {
            if (before == null) {
                System.clearProperty(property);
            } else {
                System.setProperty(property, before);
            }
        }
    }

    private static void assertSameEntries(String value) throws AddressException {
        assertEquals(entries(List.of(InternetAddress.parseHeader(value, false))), entries(AddressListReader.read(value)),
                () -> "differs for: " + value);
    }

    private static List<String> entries(List<InternetAddress> read) {
        return read.stream().map(entry -> {
            String name = entry.getPersonal();
            // The library leaves an empty name where there is none, in one case.
            return (name == null || name.isBlank() ? "" : name) + " <" + entry.getAddress() + ">";
        }).toList();
    }
}
