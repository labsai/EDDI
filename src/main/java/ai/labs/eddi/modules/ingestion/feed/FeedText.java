/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.feed;

import ai.labs.eddi.modules.ingestion.HiddenContentFilter;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;

/**
 * Reduces stranger-written feed text to plain, single-line, visible text.
 */
final class FeedText {

    /** Markup read per field; far more than any limit keeps. */
    private static final int MAX_MARKUP_CHARS = 100_000;

    private FeedText() {
    }

    /**
     * Text that may carry HTML: its visible text, cleaned, at most
     * {@code maxCodePoints}.
     */
    static String fromHtml(String raw, int maxCodePoints) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String markup = raw.length() > MAX_MARKUP_CHARS ? raw.substring(0, MAX_MARKUP_CHARS) : raw;
        Document fragment = Jsoup.parseBodyFragment(markup);
        HiddenContentFilter.removeHidden(fragment, HiddenContentFilter.Mode.VISIBLE);
        return clean(fragment.body().text(), maxCodePoints);
    }

    /**
     * Removes control, format (bidi overrides and isolates, zero-width) and
     * unpaired surrogate characters, collapses whitespace, and cuts at a code point
     * boundary.
     */
    static String clean(String raw, int maxCodePoints) {
        if (raw == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(Math.min(raw.length(), 2 * maxCodePoints));
        int count = 0;
        boolean pendingSpace = false;
        for (int i = 0; i < raw.length() && count < maxCodePoints;) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp) || cp == 0x85) {
                pendingSpace = out.length() > 0;
                continue;
            }
            int type = Character.getType(cp);
            if (type == Character.CONTROL || type == Character.FORMAT || type == Character.SURROGATE) {
                continue;
            }
            if (pendingSpace) {
                if (count + 1 >= maxCodePoints) {
                    break;
                }
                out.append(' ');
                count++;
                pendingSpace = false;
            }
            out.appendCodePoint(cp);
            count++;
        }
        return out.toString();
    }
}
