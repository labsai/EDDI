/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mail;

import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;

import java.net.IDN;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Turns the addresses a message carries into the one form EDDI compares.
 * <p>
 * The rules (email plan §9) are deliberately few:
 * <ul>
 * <li><b>Lower-case the whole address.</b> RFC 5321 lets a local part be case
 * sensitive, but no mainstream provider makes {@code Alice@} and {@code alice@}
 * different people, and treating them as two would split one correspondent's
 * memory in half. This holds for every script; {@link #lowerCase} says what
 * stays as it is.</li>
 * <li><b>IDN → ASCII</b> for the domain, so {@code bücher.example} and
 * {@code xn--bcher-kva.example} are one domain.</li>
 * <li><b>No dot or {@code +tag} folding.</b> That is Gmail's rule, not the
 * internet's; applied everywhere it merges people who are distinct.</li>
 * <li><b>One spelling of a quoted local part.</b> The quotes are not part of
 * the name (RFC 5322 §3.2.4): {@code "alice"@} is {@code alice@}, and a name
 * that needs them has only the escapes it needs.</li>
 * <li><b>Refuse what is not an addr-spec</b> instead of repairing it: no domain
 * literals ({@code [192.0.2.1]}), no single-label or numeric-TLD domains, no
 * control characters, no unbalanced quotes. An address that is only "probably"
 * an address is not something to key an identity on.</li>
 * </ul>
 * A non-ASCII local part (RFC 6532) is accepted here; whether one can be
 * <em>sent</em> to is the renderer's decision (it cannot without SMTPUTF8).
 */
public final class AddressNormalizer {

    private static final int MAX_ADDRESS_LENGTH = 254;
    private static final int MAX_LOCAL_LENGTH = 64;
    private static final int MAX_DOMAIN_LENGTH = 253;
    private static final int MAX_DISPLAY_NAME_LENGTH = 256;

    /** Characters of a raw display name read at all, before decoding. */
    static final int MAX_RAW_DISPLAY_NAME_LENGTH = MAX_DISPLAY_NAME_LENGTH * 8;

    /**
     * RFC 5322 atext, plus any non-ASCII code point (RFC 6532 UTF8-non-ascii).
     * Controls are excluded separately.
     */
    private static final Pattern DOT_ATOM = Pattern
            .compile("[A-Za-z0-9!#$%&'*+/=?^_`{|}~\\-\\u0080-\\x{10FFFF}]+(?:\\.[A-Za-z0-9!#$%&'*+/=?^_`{|}~\\-\\u0080-\\x{10FFFF}]+)*");

    /** A quoted local part: printable ASCII and escapes, no bare quote. */
    private static final Pattern QUOTED_LOCAL = Pattern.compile("\"(?:[\\x20\\x21\\x23-\\x5B\\x5D-\\x7E]|\\\\[\\x20-\\x7E])*\"");

    /** The two letters {@link #lowerCase} leaves as they are. */
    private static final char KELVIN_SIGN = 0x212A;
    private static final char DOTTED_CAPITAL_I = 0x0130;

    private static final Pattern LABEL = Pattern.compile("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?");

    private AddressNormalizer() {
    }

    /**
     * Normalises one bare addr-spec ({@code local@domain}, no display name, no
     * angle brackets).
     *
     * @throws IllegalArgumentException
     *             naming the rule the input broke — never echoing the input, which
     *             is personal data
     */
    public static String normalize(String addrSpec) {
        if (addrSpec == null) {
            throw new IllegalArgumentException("address is missing");
        }
        String candidate = addrSpec.strip();
        if (candidate.isEmpty() || candidate.length() > MAX_ADDRESS_LENGTH) {
            throw new IllegalArgumentException("address is empty or longer than " + MAX_ADDRESS_LENGTH + " characters");
        }
        if (containsControl(candidate)) {
            throw new IllegalArgumentException("address contains a control character");
        }
        int at = candidate.lastIndexOf('@');
        if (at <= 0 || at == candidate.length() - 1) {
            throw new IllegalArgumentException("address has no local part or no domain");
        }
        String local = candidate.substring(0, at);
        String domain = candidate.substring(at + 1);
        if (local.length() > MAX_LOCAL_LENGTH) {
            throw new IllegalArgumentException("local part is longer than " + MAX_LOCAL_LENGTH + " characters");
        }
        if (!DOT_ATOM.matcher(local).matches() && !QUOTED_LOCAL.matcher(local).matches()) {
            throw new IllegalArgumentException("local part is not a dot-atom or a quoted string");
        }
        return lowerCase(unquoted(local)) + "@" + normalizeDomain(domain);
    }

    /**
     * The spellings a record of this address can be stored under: the normalised
     * one first, the same with a quoted local part, and the one given. Earlier
     * versions kept quotes and escapes as a mail had them. Not among them: a
     * spelling with other needless escapes, of which there are too many to try.
     */
    public static List<String> storedSpellings(String addrSpec) {
        Optional<String> normalized = tryNormalize(addrSpec);
        if (normalized.isEmpty()) {
            return List.of(addrSpec);
        }
        String address = normalized.get();
        int at = address.lastIndexOf('@');
        String local = address.substring(0, at);
        String domain = address.substring(at);
        String given = addrSpec.strip();
        return Stream.of(address, local.startsWith("\"") ? address : '"' + local + '"' + domain,
                lowerCase(given.substring(0, given.lastIndexOf('@'))) + domain).distinct().toList();
    }

    /** Whether both name one address, in whatever spelling. */
    public static boolean isSame(String address, String other) {
        return address != null && other != null && tryNormalize(address).orElse(address).equals(tryNormalize(other).orElse(other));
    }

    /** A quoted local part without quotes and escapes it does not need. */
    private static String unquoted(String local) {
        if (local.charAt(0) != '"') {
            return local;
        }
        StringBuilder name = new StringBuilder();
        for (int i = 1; i < local.length() - 1; i++) {
            name.append(local.charAt(local.charAt(i) == '\\' ? ++i : i));
        }
        return DOT_ATOM.matcher(name).matches() ? name.toString() : '"' + name.toString().replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }

    /**
     * Lower-cases an address, as {@link #normalize} does with a local part. For
     * every place that compares or records a whole address.
     * <p>
     * The letters of every script are lower-cased, whatever the locale of the JVM.
     * A letter outside ASCII never becomes an ASCII one: the two that have an ASCII
     * letter in their lower case stay as they are.
     */
    public static String lowerCase(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        if (text.indexOf(KELVIN_SIGN) < 0 && text.indexOf(DOTTED_CAPITAL_I) < 0) {
            return lower;
        }
        StringBuilder kept = new StringBuilder(text.length());
        int at = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == KELVIN_SIGN || c == DOTTED_CAPITAL_I) {
                kept.append(c);
                // The lower case of U+0130 is two characters long, of every other one as long
                // as the letter.
                at += c == DOTTED_CAPITAL_I ? 2 : 1;
            } else {
                kept.append(lower.charAt(at++));
            }
        }
        return kept.toString();
    }

    /** {@link #normalize(String)} without the exception. */
    public static Optional<String> tryNormalize(String addrSpec) {
        try {
            return Optional.of(normalize(addrSpec));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /**
     * The ASCII, lower-case form of a mail domain.
     *
     * @throws IllegalArgumentException
     *             for a domain literal, an invalid label, a single label or a
     *             numeric top-level label
     */
    public static String normalizeDomain(String domain) {
        if (domain == null || domain.isBlank()) {
            throw new IllegalArgumentException("domain is missing");
        }
        String candidate = domain.strip();
        if (candidate.startsWith("[")) {
            throw new IllegalArgumentException("domain literals are not accepted");
        }
        if (candidate.endsWith(".")) {
            candidate = candidate.substring(0, candidate.length() - 1);
        }
        String ascii;
        try {
            ascii = IDN.toASCII(candidate, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("domain is not a valid internationalised domain name");
        }
        if (ascii.isEmpty() || ascii.length() > MAX_DOMAIN_LENGTH) {
            throw new IllegalArgumentException("domain is empty or longer than " + MAX_DOMAIN_LENGTH + " characters");
        }
        String[] labels = ascii.split("\\.", -1);
        if (labels.length < 2) {
            throw new IllegalArgumentException("domain has a single label");
        }
        for (String label : labels) {
            if (!LABEL.matcher(label).matches()) {
                throw new IllegalArgumentException("domain has an invalid label");
            }
        }
        if (labels[labels.length - 1].chars().allMatch(Character::isDigit)) {
            // No top-level domain is numeric; a numeric one is an IP address in
            // disguise (192.0.2.1 parses as four labels).
            throw new IllegalArgumentException("domain has a numeric top-level label");
        }
        return ascii;
    }

    /**
     * Parses one header value that should hold exactly one mailbox ({@code From},
     * {@code Sender}).
     *
     * @return the mailbox, or empty when there is none, it is invalid, or there is
     *         more than one — the caller cannot tell which of several was meant
     */
    public static Optional<MailAddress> parseSingle(String headerValue) {
        Parsed parsed = parseList(headerValue);
        if (parsed.addresses().size() != 1 || parsed.invalid() > 0) {
            return Optional.empty();
        }
        return Optional.of(parsed.addresses().get(0));
    }

    /**
     * Characters handed to the mail library's address parser at once. A longer list
     * is read by {@link AddressListReader}, in one pass and with the same entries.
     */
    static final int MAX_LIBRARY_LENGTH = 4_096;

    /**
     * Entries read from all {@code To} headers of one message, valid or not, and as
     * many from all {@code Cc} headers.
     */
    static final int MAX_RECIPIENTS = 2_000;

    /**
     * Entries read from {@code Reply-To}. An answer goes to one of them, so a mail
     * has one or two.
     */
    static final int MAX_REPLY_TO = 50;

    /** Encoded words decoded in all headers of one name in one message. */
    static final int MAX_ENCODED_WORDS = 400;

    /**
     * What may still be read from the address headers of one name in one message. A
     * message can repeat {@code To} and {@code Cc}, so a limit for each field alone
     * would limit nothing; one limit for all names would let one header use up what
     * another needs. Used by one thread.
     */
    static final class Budget {
        private int addresses;
        private int encodedWords = MAX_ENCODED_WORDS;
        private boolean exceeded;

        Budget(int addresses) {
            this.addresses = addresses;
        }

        /** Whether the headers name more addresses than were read. */
        boolean exceeded() {
            return exceeded;
        }

        private boolean takeAddress() {
            if (addresses == 0) {
                exceeded = true;
                return false;
            }
            addresses--;
            return true;
        }
    }

    /**
     * Parses an address-list header ({@code To}, {@code Cc}, {@code Reply-To}),
     * leniently: an entry that is not a valid mailbox is counted and skipped, the
     * rest are kept. Groups are flattened into their members.
     */
    public static Parsed parseList(String headerValue) {
        return parseList(headerValue, new Budget(MAX_RECIPIENTS));
    }

    /**
     * {@link #parseList(String)} for one of several headers of the same name, which
     * share {@code budget}. When it runs out the rest is left out and
     * {@link Budget#exceeded()} says so.
     */
    static Parsed parseList(String headerValue, Budget budget) {
        List<MailAddress> addresses = new ArrayList<>();
        if (headerValue == null || headerValue.isBlank()) {
            return new Parsed(addresses, 0);
        }
        // On one line: parseHeader would unfold its input itself.
        String value = boundEncodedWords(HeaderFolding.toSingleLine(headerValue), budget);
        int invalid = 0;
        try {
            for (InternetAddress entry : entries(value)) {
                invalid += collect(entry, addresses, budget);
            }
        } catch (AddressException e) {
            invalid++;
        }
        return new Parsed(addresses, invalid);
    }

    /** The entries of an address list on one line. */
    private static List<InternetAddress> entries(String value) throws AddressException {
        return value.length() <= MAX_LIBRARY_LENGTH ? List.of(InternetAddress.parseHeader(value, false)) : AddressListReader.read(value);
    }

    /**
     * Encoded words decoded per address header at most. {@code getPersonal()}
     * decodes a display name with the mail library's own decoder, which looks the
     * charset up for every word; an unknown name costs about a millisecond, and a
     * header can carry tens of thousands of words.
     */
    static final int MAX_ENCODED_WORDS_PER_HEADER = 100;

    /**
     * The header with every encoded word past
     * {@link #MAX_ENCODED_WORDS_PER_HEADER}, or past what the budget has left,
     * broken (its {@code =?} becomes {@code = ?}), so no decoder ever treats it as
     * one. Real headers stay far below the bound: a display name is capped at 256
     * characters, a handful of words.
     */
    static String boundEncodedWords(String headerValue, Budget budget) {
        int limit = Math.min(MAX_ENCODED_WORDS_PER_HEADER, budget.encodedWords);
        int index = headerValue.indexOf("=?");
        int kept = 0;
        while (index >= 0 && kept < limit) {
            kept++;
            index = headerValue.indexOf("=?", index + 2);
        }
        budget.encodedWords -= kept;
        if (index < 0) {
            return headerValue;
        }
        StringBuilder out = new StringBuilder(headerValue.length() + 64);
        out.append(headerValue, 0, index);
        out.append(headerValue.substring(index).replace("=?", "= ?"));
        return out.toString();
    }

    private static int collect(InternetAddress entry, List<MailAddress> into, Budget budget) {
        if (entry.isGroup()) {
            int invalid = 0;
            try {
                // As the library's getGroup does it, but a long group is as cheap to read as
                // any long list.
                String group = entry.getAddress();
                int colon = group.indexOf(':');
                if (group.lastIndexOf('@', colon) >= 0) {
                    // An address in front of the colon is read as part of the group's name.
                    invalid++;
                }
                for (InternetAddress member : entries(group.substring(colon + 1, group.length() - 1))) {
                    // A group inside a group is not read, and counts as skipped.
                    invalid += member.isGroup() ? 1 : collect(member, into, budget);
                }
            } catch (AddressException e) {
                invalid++;
            }
            return invalid;
        }
        if (!budget.takeAddress()) {
            return 0;
        }
        Optional<String> normalized = tryNormalize(entry.getAddress());
        if (normalized.isEmpty()) {
            return 1;
        }
        into.add(new MailAddress(normalized.get(), cleanDisplayName(entry.getPersonal())));
        return 0;
    }

    /**
     * A display name, decoded when the library could not, with controls replaced
     * and its length capped. It is shown to the agent, so a name that smuggles line
     * breaks must not be able to forge a header-like line.
     */
    static String cleanDisplayName(String personal) {
        if (personal == null) {
            return null;
        }
        // Capped before decoding, so the decoder's work is bounded: decoding never
        // lengthens text, so nothing past this could survive the cap below.
        String bounded = personal.length() > MAX_RAW_DISPLAY_NAME_LENGTH ? personal.substring(0, MAX_RAW_DISPLAY_NAME_LENGTH) : personal;
        String decoded = bounded.contains("=?") ? EncodedWords.decode(bounded) : bounded;
        StringBuilder cleaned = new StringBuilder(Math.min(decoded.length(), MAX_DISPLAY_NAME_LENGTH));
        for (int i = 0; i < decoded.length() && cleaned.length() < MAX_DISPLAY_NAME_LENGTH; i++) {
            char c = decoded.charAt(i);
            if (c >= (char) 0x202A && c <= (char) 0x202E || c >= (char) 0x2066 && c <= (char) 0x2069) {
                // Bidi embeddings, overrides and isolates make a name read differently
                // from what it says ("Support <evil...>" shown as someone else) —
                // dropped, as the parser drops them from subjects and bodies.
                continue;
            }
            cleaned.append(Character.isISOControl(c) || c == (char) 0x2028 || c == (char) 0x2029 ? ' ' : c);
        }
        String result = cleaned.toString().strip().replaceAll("\\s{2,}", " ");
        return result.isEmpty() ? null : result;
    }

    private static boolean containsControl(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isISOControl(c) || Character.isWhitespace(c) && c != ' ' || c == (char) 0x2028 || c == (char) 0x2029) {
                return true;
            }
        }
        return false;
    }

    /**
     * The result of parsing an address list.
     *
     * @param addresses
     *            the valid mailboxes, in header order
     * @param invalid
     *            how many entries were skipped as invalid
     */
    public record Parsed(List<MailAddress> addresses, int invalid) {
        public Parsed {
            addresses = List.copyOf(addresses);
        }
    }
}
