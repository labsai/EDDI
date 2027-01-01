/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import java.util.ArrayList;
import java.util.List;

/**
 * Splits a reply into Discord messages of at most {@link #MAX_LENGTH}
 * characters (UTF-16 code units, which is what Discord counts).
 * <p>
 * Splits at the last line break that fits, else at the last space, else hard —
 * never inside a surrogate pair. A chunk that ends inside a fenced code block
 * ({@code ```}) is closed with a fence and the next chunk reopens it with the
 * same info string, so every message renders on its own.
 *
 * @since 6.7.0
 */
public final class DiscordMessageChunker {

    /** Discord's limit on a message's {@code content}. */
    public static final int MAX_LENGTH = 2000;

    /** Room kept free for a closing fence ({@code "\n```"}). */
    private static final String FENCE = "```";
    private static final int CLOSE_RESERVE = FENCE.length() + 1;

    /** The longest info string (language tag) a reopened fence repeats. */
    private static final int MAX_INFO_LENGTH = 20;

    private DiscordMessageChunker() {
    }

    /** The chunks of {@code text}; empty for null or blank text. */
    public static List<String> chunk(String text) {
        return chunk(text, MAX_LENGTH);
    }

    static List<String> chunk(String text, int maxLength) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        if (maxLength < 64) {
            throw new IllegalArgumentException("maxLength too small: " + maxLength);
        }
        List<String> chunks = new ArrayList<>();
        String rest = text;
        String reopen = null;
        // False when the rest begins in the middle of a source line (a cut at a space
        // or a
        // hard cut): backticks there continue that line, they do not open a fence.
        boolean atLineStart = true;
        while (!rest.isEmpty()) {
            String prefix = reopen == null ? "" : FENCE + reopen + "\n";
            int budget = maxLength - prefix.length();
            if (rest.length() <= budget) {
                addUnlessBlank(chunks, prefix + rest);
                break;
            }
            int cut = cutPoint(rest, budget - CLOSE_RESERVE);
            String body = rest.substring(0, cut);
            String piece = prefix + body;
            // The cut line is "complete" for fence purposes when nothing but whitespace
            // follows the cut on that source line, however many chunks the whitespace
            // spans.
            int lineEnd = rest.indexOf('\n', cut);
            boolean lastLineComplete = lineEnd < 0 ? rest.substring(cut).isBlank() : rest.substring(cut, lineEnd).isBlank();
            String openInfo = openFenceAtEnd(piece, atLineStart ? -1 : prefix.isEmpty() ? 0 : 1, lastLineComplete);
            if (openInfo != null) {
                piece = stripTrailingNewline(piece) + "\n" + FENCE;
                reopen = openInfo;
            } else {
                reopen = null;
            }
            addUnlessBlank(chunks, piece);
            rest = rest.substring(cut);
            atLineStart = rest.startsWith("\n");
            if (atLineStart) {
                rest = rest.substring(1);
            } else if (reopen == null) {
                // What is left of the cut source line is only whitespace: it is not worth a
                // message of its own, so it is dropped with the line break after it. Inside
                // an open code fence it is the code's own whitespace (a multiline string,
                // say) and is kept for the reopened fence.
                int tailEnd = rest.indexOf('\n');
                if (tailEnd >= 0 && rest.substring(0, tailEnd).isBlank()) {
                    rest = rest.substring(tailEnd + 1);
                    atLineStart = true;
                }
            }
        }
        return chunks;
    }

    /**
     * A message that is only whitespace is refused by Discord as empty, which would
     * stop the delivery of every chunk after it: a run of line breaks is dropped
     * instead. The fence state of the chunks that follow is tracked by the caller
     * and is unaffected (a chunk with a fence in it is never blank).
     */
    private static void addUnlessBlank(List<String> chunks, String piece) {
        if (!piece.isBlank()) {
            chunks.add(piece);
        }
    }

    /**
     * Where to cut {@code text} so the first part is at most {@code limit} long.
     */
    static int cutPoint(String text, int limit) {
        int newline = text.lastIndexOf('\n', limit);
        if (newline > 0) {
            return newline;
        }
        int space = text.lastIndexOf(' ', limit);
        if (space > 0) {
            return space;
        }
        int cut = limit;
        if (Character.isLowSurrogate(text.charAt(cut)) && Character.isHighSurrogate(text.charAt(cut - 1))) {
            cut--;
        }
        return cut;
    }

    /**
     * The info string of a code fence that is still open at the end of {@code text}
     * ({@code ""} for a bare fence), or {@code null} when every fence is closed.
     */
    static String openFenceAtEnd(String text) {
        return openFenceAtEnd(text, -1);
    }

    /**
     * {@link #openFenceAtEnd(String)}, ignoring the line at index {@code skipLine}
     * ({@code -1}: none): the continuation of a source line that an earlier chunk
     * cut is not a fence line, whatever it starts with.
     */
    static String openFenceAtEnd(String text, int skipLine) {
        return openFenceAtEnd(text, skipLine, true);
    }

    /**
     * As above; when {@code lastLineComplete} is false the final line of
     * {@code text} is only the front of a longer source line, so it cannot close a
     * fence (what follows the marker is not known to be whitespace).
     */
    static String openFenceAtEnd(String text, int skipLine, boolean lastLineComplete) {
        String open = null;
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (i == skipLine) {
                continue;
            }
            String trimmed = lines[i].trim();
            if (!trimmed.startsWith(FENCE)) {
                continue;
            }
            if (open == null) {
                String info = trimmed.substring(FENCE.length()).trim();
                // A language tag; anything longer is not one and is not repeated.
                open = info.length() <= MAX_INFO_LENGTH && !info.contains("`") ? info : "";
            } else if (trimmed.equals(FENCE) && (lastLineComplete || i < lines.length - 1)) {
                open = null;
            }
        }
        return open;
    }

    private static String stripTrailingNewline(String text) {
        return text.endsWith("\n") ? text.substring(0, text.length() - 1) : text;
    }
}
