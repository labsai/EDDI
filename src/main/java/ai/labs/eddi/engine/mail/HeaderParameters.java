/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mail;

/**
 * Repairs the parameters of a {@code Content-Type} or
 * {@code Content-Disposition} the mail library refuses: those whose value
 * should be quoted and is not, as in {@code attachment; filename=My File.pdf}.
 * <p>
 * The library can read such values itself, but only by a system property that
 * would change every user of it in this JVM. So the header is written as it
 * should have been and given to the library once more, which keeps everything
 * else about parameters (continuations, charsets, a repeated name) the
 * library's business.
 */
final class HeaderParameters {

    /** RFC 2045 {@code tspecials}: what a value without quotes cannot hold. */
    private static final String SPECIALS = "()<>@,;:\\\"/[]?=";

    private HeaderParameters() {
    }

    /**
     * The header with every parameter value quoted that needs it. A value that
     * starts with a quote ends at its closing quote, and what follows that up to
     * the next semicolon is dropped, as mail programs do it. Any other value ends
     * at the next semicolon. A piece without a name belongs to the unquoted value
     * before it ({@code filename=a;b.exe}), so the end of a file name is not lost;
     * after a quoted value it is dropped.
     *
     * @param header
     *            the header value on one line
     */
    static String quoteValues(String header) {
        int index = header.indexOf(';');
        if (index < 0) {
            return header;
        }
        StringBuilder out = new StringBuilder(header.length() + 16).append(header, 0, index);
        // The unquoted value being read, or null after a quoted one.
        StringBuilder value = null;
        while (index < header.length()) {
            // At a semicolon.
            int start = index + 1;
            int equals = nameEnd(header, start);
            if (equals < 0) {
                index = pieceEnd(header, start);
                if (value != null && !header.substring(start, index).isBlank()) {
                    value.append(header, start - 1, index);
                }
                continue;
            }
            appendValue(out, value);
            value = null;
            out.append("; ").append(header.substring(start, equals).strip()).append('=');
            int from = equals + 1;
            while (from < header.length() && isBlank(header.charAt(from))) {
                from++;
            }
            int quoted = quotedEnd(header, from);
            if (quoted >= 0) {
                out.append(header, from, quoted);
                index = pieceEnd(header, quoted);
            } else {
                index = pieceEnd(header, from);
                value = new StringBuilder().append(header, from, index);
            }
        }
        appendValue(out, value);
        return out.toString();
    }

    /**
     * Where the {@code =} of the parameter that starts at {@code from} stands, or
     * -1 when no name stands there.
     */
    private static int nameEnd(String header, int from) {
        int i = from;
        while (i < header.length() && isBlank(header.charAt(i))) {
            i++;
        }
        int name = i;
        while (i < header.length() && isTokenCharacter(header.charAt(i))) {
            i++;
        }
        if (i == name) {
            return -1;
        }
        while (i < header.length() && isBlank(header.charAt(i))) {
            i++;
        }
        return i < header.length() && header.charAt(i) == '=' ? i : -1;
    }

    private static int pieceEnd(String header, int from) {
        int end = header.indexOf(';', from);
        return end < 0 ? header.length() : end;
    }

    /**
     * Where the quoted string that starts at {@code from} ends, or -1 when none
     * starts there or it has no closing quote.
     */
    private static int quotedEnd(String header, int from) {
        if (from >= header.length() || header.charAt(from) != '"') {
            return -1;
        }
        int i = from + 1;
        while (i < header.length() && header.charAt(i) != '"') {
            i += header.charAt(i) == '\\' ? 2 : 1;
        }
        return i >= header.length() ? -1 : i + 1;
    }

    private static void appendValue(StringBuilder out, StringBuilder value) {
        if (value == null) {
            return;
        }
        String text = value.toString().strip();
        if (!text.isEmpty() && text.chars().allMatch(c -> isTokenCharacter((char) c))) {
            out.append(text);
            return;
        }
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\\') {
                out.append('\\');
            }
            out.append(c);
        }
        out.append('"');
    }

    private static boolean isTokenCharacter(char c) {
        return c > ' ' && c < 0x7f && SPECIALS.indexOf(c) < 0;
    }

    private static boolean isBlank(char c) {
        return c == ' ' || c == '\t' || c == '\r' || c == '\n';
    }
}
