/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

/**
 * Teams-flavoured markdown for text EDDI posts around content it did not write
 * (a pause reason, a display name). Teams renders {@code extendedmarkdown} in
 * messages and a markdown subset in Adaptive Card {@code TextBlock}s, so a
 * {@code **}, a {@code [link](…)} or an {@code <at>} mention in such text must
 * stay literal.
 *
 * @since 6.7.0
 */
public final class TeamsMarkdown {

    private TeamsMarkdown() {
    }

    /**
     * {@code text} that renders as written: the inline markers
     * ({@code \ ` * _ [ ] ~}) are backslash-escaped, a block marker at the start of
     * a line ({@code #}, {@code -}, {@code +}) too, and angle brackets become
     * look-alikes, so the text cannot open a mention, an HTML tag, a link or
     * emphasis. Characters that are only significant in such positions ({@code .},
     * {@code (}, {@code !}) are left alone, so a client that ignores an escape
     * shows at most a stray backslash on a marker, not on every full stop. Line
     * breaks are kept.
     */
    public static String escape(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(text.length() + 16);
        boolean lineStart = true;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '\\', '`', '*', '_', '[', ']', '~' -> out.append('\\').append(c);
                case '#', '-', '+' -> {
                    if (lineStart) {
                        out.append('\\');
                    }
                    out.append(c);
                }
                case '<' -> out.append('‹');
                case '>' -> out.append('›');
                default -> out.append(c);
            }
            lineStart = c == '\n' || (lineStart && c == ' ');
        }
        return out.toString();
    }

    /** A quoted block after a notice: {@code \n\n> escaped}, one quote per line. */
    public static String quote(String text) {
        return "\n\n> " + escape(text).replace("\n", "\n> ");
    }
}
