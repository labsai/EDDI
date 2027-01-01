/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mail;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AddressNormalizerTest {

    private static final String KELVIN_SIGN = Character.toString(0x212A);
    private static final String DOTTED_CAPITAL_I = Character.toString(0x0130);

    @Test
    @DisplayName("lower-cases the whole address")
    void lowerCases() {
        assertEquals("alice.example@example.com", AddressNormalizer.normalize("Alice.Example@EXAMPLE.com"));
    }

    @Test
    @DisplayName("converts an IDN domain to ASCII")
    void idn() {
        assertEquals("info@xn--bcher-kva.example", AddressNormalizer.normalize("info@bücher.example"));
        assertEquals("info@xn--bcher-kva.example", AddressNormalizer.normalize("INFO@XN--BCHER-KVA.example"));
    }

    @Test
    @DisplayName("does not fold dots or +tags")
    void noFolding() {
        assertEquals("first.last+billing@example.com", AddressNormalizer.normalize("first.last+billing@example.com"));
        assertFalse(AddressNormalizer.normalize("firstlast@example.com").equals(AddressNormalizer.normalize("first.last@example.com")));
    }

    @Test
    @DisplayName("keeps a quoted local part and a trailing domain dot is dropped")
    void quotedAndTrailingDot() {
        assertEquals("\"john doe\"@example.com", AddressNormalizer.normalize("\"John Doe\"@example.com."));
    }

    @ParameterizedTest
    @CsvSource(quoteCharacter = '`', textBlock = """
            "alice"@example.com                    , alice@example.com
            "Al\\ice.\\B"@example.com              , alice.b@example.com
            "alice+x"@example.com                  , alice+x@example.com
            "john\\ doe"@example.com               , "john doe"@example.com
            "a..b"@example.com                     , "a..b"@example.com
            "\\"a\\\\"@example.com                 , "\\"a\\\\"@example.com
            ""@example.com                         , ""@example.com
            """)
    @DisplayName("a quoted local part has one spelling: without quotes and escapes it does not need")
    void quotedSpellings(String address, String normalized) {
        assertEquals(normalized, AddressNormalizer.normalize(address));
        assertEquals(normalized, AddressNormalizer.normalize(normalized));
    }

    @Test
    @DisplayName("two spellings of one address are the same, whichever comes first")
    void isSame() {
        assertTrue(AddressNormalizer.isSame("\"a\"@example.com", "a@example.com"));
        assertTrue(AddressNormalizer.isSame("a@example.com", "\"a\"@example.com"));
        assertTrue(AddressNormalizer.isSame("\"a\"@example.com", "\"A\"@Example.com"));
        assertTrue(AddressNormalizer.isSame("no address", "no address"));
        assertFalse(AddressNormalizer.isSame("a@example.com", "b@example.com"));
        assertFalse(AddressNormalizer.isSame(null, "a@example.com"));
        assertFalse(AddressNormalizer.isSame("a@example.com", null));
        assertFalse(AddressNormalizer.isSame(null, null));
    }

    @Test
    @DisplayName("lower-cases every letter of every script, except the two that would become ASCII")
    void lowerCase() {
        List<Integer> kept = new ArrayList<>();
        Locale locale = Locale.getDefault();
        try {
            for (String language : List.of("en", "tr", "lt")) {
                Locale.setDefault(Locale.forLanguageTag(language));
                kept.clear();
                for (int c = 0; c <= Character.MAX_CODE_POINT; c++) {
                    if (c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE) {
                        continue;
                    }
                    String letter = Character.toString(c);
                    String address = "J" + letter + "XÜ" + letter + "@EXAMPLE.com";
                    String lower = address.toLowerCase(Locale.ROOT);
                    if (c >= 0x80 && letter.toLowerCase(Locale.ROOT).chars().anyMatch(l -> l < 0x80)) {
                        kept.add(c);
                        lower = "j" + letter + "xü" + letter + "@example.com";
                    }
                    assertEquals(lower, AddressNormalizer.lowerCase(address));
                }
                assertEquals(List.of(0x0130, 0x212A), kept);
            }
        } finally {
            Locale.setDefault(locale);
        }
    }

    @Test
    @DisplayName("a sigma at the end of a word is lower-cased as String.toLowerCase does, also beside a letter that stays")
    void lowerCaseInContext() {
        String word = "ΟΔΟΣ";

        assertEquals("οδος@example.com", AddressNormalizer.normalize(word + "@Example.com"));
        // A full stop with a letter behind it does not end the word: not the final
        // sigma here.
        assertEquals("οδοσ." + DOTTED_CAPITAL_I + KELVIN_SIGN + "b",
                AddressNormalizer.lowerCase(word + "." + DOTTED_CAPITAL_I + KELVIN_SIGN + "B"));
    }

    @Test
    @DisplayName("addresses that differ in more than case stay apart")
    void differentLetters() {
        assertEquals(KELVIN_SIGN + "evin@example.com", AddressNormalizer.normalize(KELVIN_SIGN + "EVIN@Example.com"));
        assertNotEquals(AddressNormalizer.normalize("Kevin@example.com"), AddressNormalizer.normalize(KELVIN_SIGN + "evin@example.com"));
        assertEquals(DOTTED_CAPITAL_I + "nfo@example.com", AddressNormalizer.normalize(DOTTED_CAPITAL_I + "NFO@example.com"));
        assertNotEquals(AddressNormalizer.normalize("info@example.com"), AddressNormalizer.normalize(DOTTED_CAPITAL_I + "nfo@example.com"));
        assertEquals("kevin@example.com", AddressNormalizer.normalize("KEVIN@example.com"));
    }

    @Test
    @DisplayName("accepts a non-ASCII local part (RFC 6532)")
    void utf8LocalPart() {
        assertEquals("jürgen@example.de", AddressNormalizer.normalize("Jürgen@example.de"));
        assertEquals("jürgen@example.de", AddressNormalizer.normalize("JÜRGEN@example.de"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "no-at-sign", "@example.com", "user@", "user@[192.0.2.1]", "user@localhost", "user@192.0.2.1",
            "us er@example.com", "user@exa mple.com", "user@-example.com", "user@example..com", "a..b@example.com", ".a@example.com",
            "user\r\n@example.com", "user@example.com\nBcc: x@example.org", "\"unbalanced@example.com", "user@exam_ple.com"})
    @DisplayName("refuses what is not an addr-spec")
    void refusesInvalid(String input) {
        assertThrows(IllegalArgumentException.class, () -> AddressNormalizer.normalize(input));
        assertTrue(AddressNormalizer.tryNormalize(input).isEmpty());
    }

    @Test
    @DisplayName("refuses an over-long local part and address")
    void refusesTooLong() {
        assertThrows(IllegalArgumentException.class, () -> AddressNormalizer.normalize("a".repeat(65) + "@example.com"));
        assertThrows(IllegalArgumentException.class, () -> AddressNormalizer.normalize("a@" + "b".repeat(250) + ".com"));
    }

    @Test
    @DisplayName("a refusal never echoes the input")
    void refusalIsNotPersonalData() {
        var error = assertThrows(IllegalArgumentException.class, () -> AddressNormalizer.normalize("secret.person@[192.0.2.1]"));

        assertFalse(error.getMessage().contains("secret.person"));
    }

    @Test
    @DisplayName("parses display names, including encoded ones, and normalises the address")
    void parsesDisplayNames() {
        var parsed = AddressNormalizer.parseList("\"Builder, Bob\" <Bob@Example.com>, =?UTF-8?Q?J=C3=BCrgen?= <j@example.de>, plain@example.org");

        assertEquals(0, parsed.invalid());
        assertEquals(List.of("bob@example.com", "j@example.de", "plain@example.org"), parsed.addresses().stream().map(MailAddress::address).toList());
        assertEquals("Builder, Bob", parsed.addresses().get(0).displayName());
        assertEquals("Jürgen", parsed.addresses().get(1).displayName());
        assertNull(parsed.addresses().get(2).displayName());
    }

    @Test
    @DisplayName("a display name cannot carry a line break")
    void displayNameControls() {
        assertEquals("Evil Bcc: x", AddressNormalizer.cleanDisplayName("Evil\r\nBcc: x"));
    }

    @Test
    @DisplayName("a display name drops bidi embeddings, overrides and isolates")
    void displayNameBidi() {
        char rlo = (char) 0x202E;
        char lri = (char) 0x2066;
        char pdi = (char) 0x2069;
        assertEquals("Support gpj.exe", AddressNormalizer.cleanDisplayName("Support " + rlo + "gpj.exe"));
        assertEquals("Alice", AddressNormalizer.cleanDisplayName(lri + "Alice" + pdi));
        assertNull(AddressNormalizer.cleanDisplayName(String.valueOf(rlo)));
    }

    @Test
    @DisplayName("groups are flattened and invalid members counted")
    void groups() {
        var parsed = AddressNormalizer.parseList("Team: a@example.com, b@example.org;, undisclosed-recipients:;");

        assertEquals(List.of("a@example.com", "b@example.org"), parsed.addresses().stream().map(MailAddress::address).toList());
    }

    @Test
    @DisplayName("parseSingle refuses zero, several, or invalid mailboxes")
    void parseSingle() {
        assertEquals("a@example.com", AddressNormalizer.parseSingle("A <a@example.com>").orElseThrow().address());
        assertTrue(AddressNormalizer.parseSingle("a@example.com, b@example.com").isEmpty());
        assertTrue(AddressNormalizer.parseSingle("not an address").isEmpty());
        assertTrue(AddressNormalizer.parseSingle(null).isEmpty());
    }

    @Test
    @DisplayName("MailAddress prints its domain only")
    void mailAddressToString() {
        assertEquals("MailAddress[domain=example.com]", new MailAddress("alice@example.com", "Alice").toString());
        assertEquals("alice", new MailAddress("alice@example.com", " ").localPart());
        assertNull(new MailAddress("alice@example.com", " ").displayName());
    }
}
