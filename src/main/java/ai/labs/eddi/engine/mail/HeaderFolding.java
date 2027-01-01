/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mail;

/**
 * Unfolds header values (RFC 5322 §2.2.3) in one pass.
 * <p>
 * The mail library's {@code MimeUtility.unfold} gives the same result, but
 * copies the rest of the value at every fold.
 */
final class HeaderFolding {

    private HeaderFolding() {
    }

    /**
     * {@code value} with its folds removed, exactly as {@code MimeUtility.unfold}
     * does it: a line break before a space, a tab or the end of the value goes, any
     * other line break stays, and a backslash before a line break is dropped and
     * keeps the break.
     */
    static String unfold(String value) {
        int lineBreak = nextLineBreak(value, 0);
        if (lineBreak < 0) {
            return value;
        }
        StringBuilder out = new StringBuilder(value.length());
        int copied = 0;
        while (lineBreak >= 0) {
            int after = lineBreak + 1;
            if (value.charAt(lineBreak) == '\r' && after < value.length() && value.charAt(after) == '\n') {
                after++;
            }
            if (lineBreak > copied && value.charAt(lineBreak - 1) == '\\') {
                out.append(value, copied, lineBreak - 1).append(value, lineBreak, after);
            } else if (after == value.length() || value.charAt(after) == ' ' || value.charAt(after) == '\t') {
                out.append(value, copied, lineBreak);
            } else {
                out.append(value, copied, after);
            }
            copied = after;
            lineBreak = nextLineBreak(value, after);
        }
        return out.append(value, copied, value.length()).toString();
    }

    /**
     * {@code value} unfolded, with a space for every line break that is left. For a
     * value handed to a parser of the mail library that unfolds it once more: there
     * is nothing left for it to do.
     */
    static String toSingleLine(String value) {
        return unfold(value).replace('\r', ' ').replace('\n', ' ');
    }

    private static int nextLineBreak(String value, int from) {
        for (int i = from; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\r' || c == '\n') {
                return i;
            }
        }
        return -1;
    }
}
