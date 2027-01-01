/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mail;

import jakarta.mail.internet.InternetAddress;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Reads a long address-list header as the mail library reads a short one, in
 * time proportional to its length.
 * <p>
 * {@link InternetAddress#parseHeader} in its lenient mode looks for the partner
 * of every opening bracket, quote and parenthesis up to the end of its input.
 * This class gives the same entries for the same text, whatever the text is:
 * what separates two entries, what a group is, and what becomes of a character
 * that has no partner are the library's rules, taken over one by one.
 * {@link AddressNormalizer} uses the library itself for a header of ordinary
 * length, so a long list must not mean anything else; a test compares the two.
 * <p>
 * The one difference is how a partner is found. Where a search that starts at a
 * position ends depends only on the text behind it, so it is worked out for
 * every position in one pass from the end of the header.
 */
final class AddressListReader {

    /** No partner. */
    private static final int NONE = -1;

    /** No partner either, and the search ended inside a quoted string. */
    private static final int NONE_IN_QUOTES = -2;

    /**
     * After a colon, a character that cannot start an address: then the colon does
     * not open a group.
     */
    private static final String NO_ADDRESS_START = ")>[]:@\\,.";

    /**
     * Words before a colon that are a stray header name or a link's scheme rather
     * than the name of a group.
     */
    private static final List<String> NO_GROUP_NAMES = List.of("mailto", "from", "to", "cc", "subject", "re");

    private static final int LONGEST_NO_GROUP_NAME = 7;

    private final String value;
    private final List<InternetAddress> entries = new ArrayList<>();

    // Per position: where the character stands that closes what was opened before
    // it.
    private final int[] quote;
    private final int[] bracket;
    private final int[] comment;
    private final int[] angle;
    /** As {@link #angle}, passing over quoted strings; outside and inside one. */
    private final int[] angleOutsideQuotes;
    private final int[] angleInsideQuotes;

    // The entry being read; -1 is "not seen yet".
    private int start = -1;
    private int end = -1;
    private int nameStart = -1;
    private int nameEnd = -1;
    private boolean inGroup;
    private boolean angleSeen;
    private boolean structured;

    /** The mail library's setting of the same name, on by default. */
    private final boolean dropsBogusGroupNames = !"false".equalsIgnoreCase(System.getProperty("mail.mime.address.ignorebogusgroupname"));

    private AddressListReader(String value) {
        this.value = value;
        // Two more than the text has: an escape can be its last character.
        int size = value.length() + 2;
        this.quote = filled(size, NONE);
        this.bracket = filled(size, NONE);
        this.comment = filled(size, NONE);
        this.angle = filled(size, NONE);
        this.angleOutsideQuotes = filled(size, NONE);
        this.angleInsideQuotes = filled(size, NONE_IN_QUOTES);
    }

    private static int[] filled(int size, int with) {
        int[] array = new int[size];
        Arrays.fill(array, with);
        return array;
    }

    /**
     * The entries of {@code value}, which is on one line
     * ({@link HeaderFolding#toSingleLine}): what
     * {@code InternetAddress.parseHeader(value, false)} returns for it.
     */
    static List<InternetAddress> read(String value) {
        AddressListReader reader = new AddressListReader(value);
        reader.findPartners();
        reader.readEntries();
        return reader.entries;
    }

    private void findPartners() {
        for (int i = value.length() - 1; i >= 0; i--) {
            char c = value.charAt(i);
            if (c == '\\') {
                // The character after it is skipped, whatever it is.
                quote[i] = quote[i + 2];
                bracket[i] = bracket[i + 2];
                comment[i] = comment[i + 2];
                angle[i] = angle[i + 2];
                angleOutsideQuotes[i] = angleOutsideQuotes[i + 2];
                angleInsideQuotes[i] = angleInsideQuotes[i + 2];
                continue;
            }
            quote[i] = c == '"' ? i : quote[i + 1];
            bracket[i] = c == ']' ? i : bracket[i + 1];
            comment[i] = switch (c) {
                case ')' -> i;
                // A nested comment: go on behind its end. One that has none leaves none for
                // the comment around it.
                case '(' -> comment[i + 1] < 0 ? NONE : comment[comment[i + 1] + 1];
                default -> comment[i + 1];
            };
            angle[i] = c == '>' ? i : angle[i + 1];
            angleOutsideQuotes[i] = switch (c) {
                case '>' -> i;
                case '"' -> angleInsideQuotes[i + 1];
                default -> angleOutsideQuotes[i + 1];
            };
            angleInsideQuotes[i] = c == '"' ? angleOutsideQuotes[i + 1] : angleInsideQuotes[i + 1];
        }
    }

    private void readEntries() {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case ' ', '\t', '\r', '\n' -> {
                    // Neither starts nor ends anything.
                }
                case '"' -> {
                    structured = true;
                    begin(i);
                    i = closeOrSkip(quote[i + 1], i);
                }
                case '[' -> {
                    structured = true;
                    begin(i);
                    i = closeOrSkip(bracket[i + 1], i);
                }
                case '(' -> i = readComment(i);
                case '<' -> i = readAngle(i);
                case ':' -> readColon(i);
                case ';' -> {
                    if (inGroup) {
                        endGroup(i);
                    } else {
                        endEntry(i);
                    }
                }
                case ',' -> {
                    if (inGroup) {
                        angleSeen = false;
                    } else {
                        endEntry(i);
                    }
                }
                default -> begin(i);
            }
        }
        if (start >= 0) {
            add(value.length(), true);
        }
    }

    private void begin(int at) {
        if (start < 0) {
            start = at;
        }
    }

    /**
     * Where reading goes on: at the closing character, or, for an opener without
     * one, at the character behind it, which the library passes over as well.
     */
    private static int closeOrSkip(int close, int opener) {
        return close >= 0 ? close : opener + 1;
    }

    private int readComment(int at) {
        structured = true;
        if (start >= 0 && end < 0) {
            end = at;
        }
        int close = comment[at + 1];
        if (close >= 0) {
            if (nameStart < 0) {
                nameStart = at + 1;
            }
            if (nameEnd < 0) {
                nameEnd = close;
            }
        }
        return closeOrSkip(close, at);
    }

    private int readAngle(int at) {
        structured = true;
        if (angleSeen && !inGroup) {
            // A second address without a separator before it.
            add(at, false);
        }
        int close = angleOutsideQuotes[at + 1];
        if (close == NONE_IN_QUOTES) {
            close = angle[at + 1];
        }
        if (close < 0) {
            begin(at);
        } else {
            if (!inGroup) {
                if (start >= 0) {
                    nameStart = start;
                    nameEnd = at;
                }
                start = at + 1;
            }
            angleSeen = true;
            end = close;
        }
        return closeOrSkip(close, at);
    }

    private void readColon(int at) {
        structured = true;
        begin(at);
        if (at + 1 < value.length()) {
            char next = value.charAt(at + 1);
            if (next == '@' ? semicolonFollows(at + 2) : NO_ADDRESS_START.indexOf(next) >= 0) {
                return;
            }
        }
        if (isNoGroupName(start, at)) {
            start = -1;
        } else {
            inGroup = true;
        }
    }

    private boolean isNoGroupName(int from, int to) {
        if (!dropsBogusGroupNames || to - from > LONGEST_NO_GROUP_NAME) {
            return false;
        }
        String name = value.substring(from, to);
        return NO_GROUP_NAMES.stream().anyMatch(name::equalsIgnoreCase);
    }

    /**
     * Whether a semicolon stands before the next character that starts no address.
     */
    private boolean semicolonFollows(int from) {
        for (int i = from; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == ';' || NO_ADDRESS_START.indexOf(c) >= 0) {
                return c == ';';
            }
        }
        return false;
    }

    /** At the semicolon that ends a group: its text is one entry. */
    private void endGroup(int at) {
        inGroup = false;
        if (at + 1 < value.length() && value.charAt(at + 1) == '@') {
            // "undisclosed-recipients:;@example.com": the local part of an address.
            return;
        }
        entries.add(new Entry(value.substring(start, at + 1).trim(), null));
        reset();
    }

    /** At a comma or semicolon outside a group. */
    private void endEntry(int at) {
        if (start >= 0) {
            add(at, true);
        } else {
            // Nothing there. A comment stays with the entry that follows.
            angleSeen = false;
            structured = false;
            end = -1;
        }
    }

    /**
     * Adds the entry read so far, which ends at {@code at} at the latest.
     *
     * @param swap
     *            whether a name that holds an {@code @} changes places with an
     *            address that holds none, as in
     *            {@code "joe doe" (john.doe@example.com)}
     */
    private void add(int at, boolean swap) {
        String address = value.substring(start, end < 0 ? at : end).trim();
        String name = structured && nameStart >= 0 ? unquoted(value.substring(nameStart, nameEnd).trim()) : null;
        if (name != null && name.trim().isEmpty()) {
            name = null;
        }
        if (swap && name != null && name.indexOf('@') >= 0 && address.indexOf('@') < 0 && address.indexOf('!') < 0) {
            entries.add(new Entry(name, address));
        } else {
            entries.add(new Entry(address, name));
        }
        reset();
    }

    private void reset() {
        start = -1;
        end = -1;
        nameStart = -1;
        nameEnd = -1;
        angleSeen = false;
        structured = false;
    }

    private static String unquoted(String text) {
        if (text.length() < 2 || !text.startsWith("\"") || !text.endsWith("\"")) {
            return text;
        }
        StringBuilder out = new StringBuilder(text.length());
        int last = text.length() - 2;
        for (int i = 1; i <= last; i++) {
            char c = text.charAt(i);
            out.append(c == '\\' && i < last ? text.charAt(++i) : c);
        }
        return out.toString();
    }

    /**
     * An address with its name still encoded, as the library's parser leaves it.
     */
    private static final class Entry extends InternetAddress {
        private static final long serialVersionUID = 1L;

        Entry(String address, String encodedName) {
            this.address = address;
            this.encodedPersonal = encodedName;
        }
    }
}
