/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mail;

import jakarta.mail.MessagingException;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/**
 * Decodes the base64 content of a message part, and says when that is not all
 * of it.
 * <p>
 * Base64 comes in groups of four characters. Whatever is not one of them is
 * passed over, as RFC 2045 §6.8 asks and as the mail library does: line breaks,
 * blanks, control characters, stray characters. When something stands where an
 * encoder puts nothing, the rest of the content is first read ahead, up to its
 * padding, and is decoded only if
 * <ul>
 * <li>it comes out even: with a character lost, everything behind the gap would
 * be decoded out of step;</li>
 * <li>and it does not read like sentences, which have both blanks and other
 * characters within what would be the groups of a line.</li>
 * </ul>
 * Otherwise the content ends at that place. It also ends at a line of nothing
 * but signs, such as the {@code ____} above the footer of a mailing list.
 * <p>
 * Content encoded piece by piece has padding in the middle. Behind padding the
 * next piece is read when it is intact: even, without stray characters and
 * without blanks within a group.
 * <p>
 * Each character is read at most twice, and nothing but two buffers is held.
 */
final class Base64PartStream extends InputStream {

    /** Opens the encoded content, each time from its start. */
    @FunctionalInterface
    interface Source {
        InputStream open() throws IOException, MessagingException;
    }

    private static final int END = -1;
    private static final int LINE_BREAK = -2;
    /** A blank, a control character or a non-breaking space. */
    private static final int BLANK = -3;
    private static final int PADDING = -4;
    private static final int STRAY = -5;

    /** What a byte stands for: its six bits, or one of the constants above. */
    private static final byte[] KINDS = new byte[256];

    static {
        Arrays.fill(KINDS, (byte) STRAY);
        Arrays.fill(KINDS, 0, ' ' + 1, (byte) BLANK);
        KINDS[0x7F] = BLANK;
        KINDS[0xA0] = BLANK;
        KINDS['\r'] = LINE_BREAK;
        KINDS['\n'] = LINE_BREAK;
        KINDS['='] = PADDING;
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        for (int i = 0; i < alphabet.length(); i++) {
            KINDS[alphabet.charAt(i)] = (byte) i;
        }
    }

    private final Source source;
    private final Runnable onDamage;
    private final Characters content;
    /** Reads ahead of {@link #content}; opened when it is first needed. */
    private Characters ahead;

    /** The bytes of one group of four characters. */
    private final byte[] group = new byte[3];
    private int groupPosition;
    private int groupLimit;

    /** Whether a base64 character stands before this place on its line. */
    private boolean withinLine;
    /** Whether the rest of this piece was read ahead, and what that showed. */
    private boolean pieceRead;
    private boolean pieceReadable;
    /** Where the content ends before the end of the part, if known. */
    private long contentEnd = Long.MAX_VALUE;
    private boolean anyCharacter;
    private boolean anyStray;
    private boolean ended;
    private boolean damaged;

    /**
     * @param onDamage
     *            run once, when some of the content was left out or cannot be
     *            decoded
     */
    Base64PartStream(Source source, Runnable onDamage) throws IOException, MessagingException {
        this.source = source;
        this.onDamage = onDamage;
        this.content = new Characters(source.open());
    }

    @Override
    public int read() throws IOException {
        return groupPosition < groupLimit || readGroup() ? group[groupPosition++] & 0xFF : -1;
    }

    @Override
    public int read(byte[] target, int offset, int length) throws IOException {
        int count = 0;
        while (count < length && (groupPosition < groupLimit || readGroup())) {
            target[offset + count++] = group[groupPosition++];
        }
        return count == 0 && length > 0 ? -1 : count;
    }

    /** Whether there was another group with at least one byte. */
    private boolean readGroup() throws IOException {
        if (ended) {
            return false;
        }
        int bits = 0;
        int count = 0;
        boolean gap = false;
        while (count < 4) {
            int kind = content.peek();
            switch (kind) {
                case END -> {
                    return end(bits, count, 0);
                }
                case PADDING -> {
                    return endPiece(bits, count);
                }
                case LINE_BREAK -> {
                    withinLine = false;
                    gap = false;
                }
                case BLANK -> gap |= count > 0 && withinLine;
                case STRAY -> {
                    anyStray = true;
                    if (!readsOn(count, gap) || content.position == contentEnd) {
                        if (count > 0 && withinLine) {
                            // It stands in the place of the next character.
                            reportDamage();
                        }
                        return end(bits, count, 0);
                    }
                }
                default -> {
                    if (gap && !readsOn(count, true)) {
                        return end(bits, count, 0);
                    }
                    bits = bits << 6 | kind;
                    count++;
                    gap = false;
                    withinLine = true;
                    anyCharacter = true;
                }
            }
            content.next();
        }
        deliver(bits, 3);
        return true;
    }

    /**
     * The group before the padding. Behind it the next piece begins, or the content
     * ends.
     */
    private boolean endPiece(int bits, int count) throws IOException {
        int padding = content.skipPadding(count);
        if (count == 1 || content.peek() == END) {
            return end(bits, count, padding);
        }
        openAhead();
        if (!new Piece(this, 0, false, false).isIntact()) {
            return end(bits, count, padding);
        }
        pieceRead = true;
        pieceReadable = true;
        withinLine = false;
        if (!isComplete(bits, count, padding)) {
            reportDamage();
        }
        if (count == 0) {
            return readGroup();
        }
        deliver(bits << 6 * (4 - count), count - 1);
        return true;
    }

    /**
     * The last group: {@code count} characters of it are there, which make one byte
     * less.
     */
    private boolean end(int bits, int count, int padding) throws IOException {
        ended = true;
        if (!isComplete(bits, count, padding) || textFollows() || anyStray && !anyCharacter) {
            reportDamage();
        }
        if (count < 2) {
            return false;
        }
        deliver(bits << 6 * (4 - count), count - 1);
        return true;
    }

    private void deliver(int bits, int length) {
        group[0] = (byte) (bits >> 16);
        group[1] = (byte) (bits >> 8);
        group[2] = (byte) bits;
        groupPosition = 0;
        groupLimit = length;
    }

    private void reportDamage() {
        if (!damaged) {
            damaged = true;
            onDamage.run();
        }
    }

    /**
     * Whether a last group of {@code count} characters is all there. Many programs
     * leave the padding out. The bits that no byte uses are then zero; after a loss
     * they seldom are.
     */
    private static boolean isComplete(int bits, int count, int padding) {
        return switch (count) {
            case 0 -> true;
            case 2 -> padding >= 2 || padding == 0 && (bits & 0xF) == 0;
            case 3 -> padding >= 1 || (bits & 0x3) == 0;
            default -> false;
        };
    }

    /** Whether more is left than blanks, padding and ASCII signs. */
    private boolean textFollows() throws IOException {
        for (int kind = content.peek(); kind != END; kind = content.peek()) {
            if (kind >= 0 || kind == STRAY && content.isBeyondAscii()) {
                return true;
            }
            content.next();
        }
        return false;
    }

    /**
     * Whether the rest of this piece can be decoded although something stands
     * between its characters here.
     */
    private boolean readsOn(int count, boolean gap) throws IOException {
        if (!pieceRead) {
            pieceRead = true;
            openAhead();
            pieceReadable = new Piece(this, count, withinLine, gap).isReadable();
        }
        return pieceReadable;
    }

    /** Brings {@link #ahead} to where {@link #content} is. */
    private void openAhead() throws IOException {
        if (ahead == null) {
            try {
                ahead = new Characters(source.open());
            } catch (MessagingException e) {
                throw new IOException(e);
            }
        }
        while (ahead.peek() != END && ahead.position < content.position) {
            ahead.next();
        }
    }

    /**
     * What {@link #ahead} finds up to the next padding, or to where the content
     * ends.
     */
    private static final class Piece {
        /** Base64 characters, those of the group begun before included. */
        private long characters;
        private int padding;
        private long strays;
        /** Whether any stands between two characters of one group, on one line. */
        private boolean straysInGroups;
        private boolean blanksInGroups;

        Piece(Base64PartStream stream, int count, boolean withinLine, boolean gap) throws IOException {
            Characters ahead = stream.ahead;
            characters = count;
            boolean inLine = withinLine;
            boolean blank = gap;
            long run = 0;
            long runStart = 0;
            for (int kind = ahead.peek();; kind = ahead.peek()) {
                if (kind == BLANK) {
                    blank = true;
                } else if (kind == STRAY) {
                    if (run++ == 0) {
                        runStart = ahead.position;
                    }
                } else {
                    if (!inLine && run > 1 && (kind == LINE_BREAK || kind == END)) {
                        stream.contentEnd = runStart;
                        return;
                    }
                    strays += run;
                    if (kind >= 0) {
                        if (inLine && characters % 4 != 0) {
                            straysInGroups |= run > 0;
                            blanksInGroups |= blank;
                        }
                        characters++;
                    } else if (kind == PADDING) {
                        padding = ahead.skipPadding((int) (characters % 4));
                        return;
                    } else if (kind == END) {
                        return;
                    }
                    inLine = kind != LINE_BREAK;
                    blank = false;
                    run = 0;
                }
                ahead.next();
            }
        }

        private boolean isEven() {
            int last = (int) (characters % 4);
            return last == 0 ? padding == 0 : last > 1 && last + padding >= 4;
        }

        boolean isReadable() {
            return isEven() && !(straysInGroups && blanksInGroups);
        }

        boolean isIntact() {
            return isEven() && characters > 0 && strays == 0 && !blanksInGroups;
        }
    }

    /** The encoded content, character by character. */
    private static final class Characters {
        /** Begins U+0080 to U+00BF in UTF-8; the byte behind it says which one. */
        private static final byte LEAD = (byte) 0xC2;

        private final InputStream in;
        private final byte[] buffer = new byte[8_192];
        private int next;
        private int limit;
        /** How many characters were taken. */
        private long position;

        Characters(InputStream in) {
            this.in = in;
        }

        /** The kind of the next character, which stays the next one. */
        int peek() throws IOException {
            while (true) {
                if (next == limit) {
                    next = 0;
                    limit = Math.max(0, in.read(buffer, 0, buffer.length));
                    if (limit == 0) {
                        return END;
                    }
                }
                if (buffer[next] != LEAD) {
                    return KINDS[buffer[next] & 0xFF];
                }
                next();
            }
        }

        /** Takes the character {@link #peek} showed. */
        void next() {
            next++;
            position++;
        }

        boolean isBeyondAscii() {
            return buffer[next] < 0;
        }

        /**
         * Takes the padding, and the blanks and line breaks around it; strays only
         * before the last one the group needs.
         *
         * @param count
         *            the characters of the group
         * @return how many padding characters there were
         */
        int skipPadding(int count) throws IOException {
            int padding = 0;
            for (int kind = peek(); kind == PADDING || kind == BLANK || kind == LINE_BREAK
                    || kind == STRAY && count + padding < 4; kind = peek()) {
                if (kind == PADDING) {
                    padding++;
                }
                next();
            }
            return padding;
        }
    }

    @Override
    public void close() throws IOException {
        try (InputStream second = ahead == null ? InputStream.nullInputStream() : ahead.in) {
            content.in.close();
        }
    }
}
