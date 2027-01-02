/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.apache.fontbox.cff.CFFCIDFont;
import org.apache.fontbox.cff.CFFFont;
import org.apache.fontbox.cff.CFFParser;
import org.apache.fontbox.cff.CFFType1Font;
import org.apache.fontbox.type1.Type1Font;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * How long the outlines of a font are once its subroutines are put in.
 *
 * <p>
 * PDFBox writes a glyph's program out with every subroutine in the place it is
 * called from, into one list. Forty subroutines that each call the next one
 * twice are a few hundred bytes, and as a list they are 2 to the power of 40.
 * Text extraction does this too, for a glyph whose width the file leaves out.
 * Here every glyph is followed the same way, without keeping anything, and a
 * font whose glyphs grow out of proportion is refused.
 */
final class PdfGlyphPrograms {

    /** Steps of one glyph; the most detailed ones have a few thousand. */
    static final int MAX_STEPS = 50_000;

    /** Steps of all glyphs of a font, and as many again for each of its bytes. */
    static final long MAX_ALL_STEPS = 4_000_000;
    private static final int STEPS_PER_BYTE = 8;

    /** The formats allow 10 levels of subroutines. */
    private static final int MAX_DEPTH = 32;

    private static final int CALL = 10;
    private static final int RETURN = 11;
    private static final int ESCAPE = 12;
    private static final int CALL_GLOBAL = 29;

    private final boolean compact;
    private final List<byte[]> global;
    private long left;
    private int steps;
    private int stems;
    /** The numbers since the last instruction: a call takes the last one. */
    private long[] numbers = new long[64];
    private int count;

    private PdfGlyphPrograms(boolean compact, List<byte[]> global, long bytes) {
        this.compact = compact;
        this.global = global;
        this.left = MAX_ALL_STEPS + STEPS_PER_BYTE * bytes;
    }

    /**
     * @throws IOException
     *             when a glyph is too long, or the font cannot be parsed
     */
    static void requireSaneCompact(byte[] font) throws IOException {
        List<CFFFont> fonts;
        try {
            fonts = new CFFParser().parse(font, () -> font);
        } catch (RuntimeException e) {
            throw new IOException("The font program cannot be parsed", e);
        }
        for (CFFFont parsed : fonts) {
            var programs = new PdfGlyphPrograms(true, parsed.getGlobalSubrIndex(), font.length);
            List<byte[]> glyphs = parsed.getCharStringBytes();
            if (parsed instanceof CFFCIDFont grouped) {
                List<Map<String, Object>> groups = grouped.getPrivDicts();
                for (int i = 0; i < glyphs.size(); i++) {
                    int group = grouped.getFdSelect() == null ? 0 : grouped.getFdSelect().getFDIndex(i);
                    programs.follow(List.of(glyphs.get(i)), group < 0 || group >= groups.size() ? List.of() : local(groups.get(group)));
                }
            } else if (parsed instanceof CFFType1Font simple) {
                programs.follow(glyphs, local(simple.getPrivateDict()));
            }
        }
    }

    /** A view, not a copy: it is asked for once for every glyph. */
    private static List<byte[]> local(Map<String, Object> dictionary) {
        return dictionary != null && dictionary.get("Subrs") instanceof byte[][] subroutines ? Arrays.asList(subroutines) : List.of();
    }

    /**
     * @throws IOException
     *             when a glyph is too long
     */
    static void requireSane(Type1Font font, int bytes) throws IOException {
        new PdfGlyphPrograms(false, List.of(), bytes).follow(font.getCharStringsDict().values(), new ArrayList<>(font.getSubrsArray()));
    }

    private void follow(Collection<byte[]> glyphs, List<byte[]> local) throws IOException {
        for (byte[] glyph : glyphs) {
            steps = 0;
            stems = 0;
            count = 0;
            if (glyph != null) {
                follow(glyph, local, 0);
            }
            left -= steps;
            if (left < 0) {
                throw new IOException("The glyphs of the font are too long with their subroutines");
            }
        }
    }

    private void follow(byte[] program, List<byte[]> local, int depth) throws IOException {
        if (depth > MAX_DEPTH) {
            throw new IOException("The subroutines of the font are nested too deeply");
        }
        for (int i = 0; i < program.length;) {
            if (++steps > MAX_STEPS) {
                throw new IOException("A glyph of the font is too long with its subroutines");
            }
            int b = program[i++] & 0xFF;
            if (b >= 32 || compact && b == 28) {
                i = number(program, i, b);
            } else if (b == CALL) {
                call(local, local, depth);
            } else if (compact && b == CALL_GLOBAL) {
                call(global, local, depth);
            } else if (b == RETURN && i == program.length && depth > 0) {
                return; // left out of the list, so the numbers before it stay the last
            } else if (b == ESCAPE) {
                int second = i < program.length ? program[i++] & 0xFF : 0;
                // Type 1: what a callout was given comes back with "pop"
                boolean handsBack = !compact && (second == 16 || second == 17);
                if (!handsBack) {
                    count = 0;
                } else if (second == 16) {
                    count = Math.max(0, count - 2);
                }
            } else {
                if (compact && (b == 1 || b == 3 || b == 18 || b == 19 || b == 20 || b == 23)) {
                    stems += count / 2;
                    if (b == 19 || b == 20) {
                        i += (stems + 7) / 8;
                    }
                }
                count = 0;
            }
        }
    }

    private int number(byte[] program, int start, int b) {
        int length = b == 28 ? 2 : b == 255 ? 4 : b >= 247 ? 1 : 0;
        if (start + length > program.length) {
            return program.length;
        }
        long value = 0;
        for (int i = start; i < start + length; i++) {
            value = value << 8 | program[i] & 0xFF;
        }
        if (b == 28) {
            value = (short) value;
        } else if (b == 255) {
            value = compact ? Long.MIN_VALUE : (int) value; // a fraction there
        } else if (b >= 251) {
            value = -(b - 251) * 256L - value - 108;
        } else if (b >= 247) {
            value += (b - 247) * 256L + 108;
        } else {
            value = b - 139L;
        }
        if (count == numbers.length) {
            numbers = Arrays.copyOf(numbers, 2 * count);
        }
        numbers[count++] = value;
        return start + length;
    }

    private void call(List<byte[]> subroutines, List<byte[]> local, int depth) throws IOException {
        if (count == 0) {
            return;
        }
        long number = numbers[--count];
        if (compact) {
            number += subroutines.size() < 1_240 ? 107 : subroutines.size() < 33_900 ? 1_131 : 32_768;
        }
        if (number >= 0 && number < subroutines.size() && subroutines.get((int) number) != null) {
            follow(subroutines.get((int) number), local, depth + 1);
        }
    }
}
