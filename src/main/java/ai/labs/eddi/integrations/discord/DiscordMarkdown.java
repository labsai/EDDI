/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

/**
 * Discord markdown for text EDDI did not write but places inside its own
 * message — a pause reason, a tool name, an id — so it reads as text and cannot
 * add formatting, links or a block of its own. Mentions are additionally
 * disarmed by {@code allowed_mentions} on every message; agent answers are
 * posted as they are and are not escaped.
 *
 * @since 6.7.0
 */
public final class DiscordMarkdown {

    private DiscordMarkdown() {
    }

    /** Backslash-escapes every markdown-significant character. */
    public static String escape(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(text.length() + 8);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ("\\*_~`|>#-[]()<@:".indexOf(c) >= 0) {
                out.append('\\');
            }
            out.append(c);
        }
        return out.toString();
    }

    /**
     * {@link #escape}d, on one line, at most {@code max} characters before
     * escaping.
     */
    public static String oneLine(String text, int max) {
        if (text == null) {
            return "";
        }
        String flat = text.replaceAll("[\\r\\n\\t]+", " ").trim();
        if (flat.length() > max) {
            // the ellipsis counts within max
            int cut = Math.max(0, max - 1);
            if (cut > 0 && Character.isHighSurrogate(flat.charAt(cut - 1))) {
                cut--;
            }
            flat = flat.substring(0, cut) + "…";
        }
        return escape(flat);
    }

    /** Text for inside a single-backtick code span: no backticks, one line. */
    public static String code(String text) {
        return text == null ? "" : text.replace("`", "'").replaceAll("[\\r\\n\\t]+", " ");
    }
}
