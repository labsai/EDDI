/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.apache.fontbox.type1.Type1Font;
import org.apache.pdfbox.io.RandomAccessRead;
import org.apache.pdfbox.io.RandomAccessReadBuffer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Set;
import java.util.TreeSet;

/**
 * Looks at an embedded font program before PDFBox's font parsers do.
 *
 * <p>
 * They take the counts a program declares at their word: a Type 1 font of a few
 * hundred bytes that announces two billion subroutines gets a list of that
 * length, and a TrueType font may point thousands of entries at one and the
 * same table, which is then built that many times. A program that declares what
 * no font has is refused with an {@link IOException}, which PDFBox answers as
 * it does any broken font: it takes a font of its own instead, and the text is
 * still read.
 */
final class PdfFontGuard {

    /** Glyphs, subroutines and encoding entries end at 65,535. */
    static final int MAX_DECLARED = 65_536;

    /** Character maps in one TrueType font; real ones have up to about eight. */
    static final int MAX_CHARACTER_MAPS = 32;

    /** Private dictionaries of one CID font; the format allows 256. */
    static final int MAX_PRIVATE_DICTIONARIES = 256;

    /** Subroutines of all of them, which real fonts share out between them. */
    static final int MAX_SUBROUTINES = 1_000_000;

    /** Places in a Type 1 program where its encrypted part may begin. */
    private static final int MAX_STARTS = 64;

    private static final int DIRECTORY = 12;
    private static final int RECORD = 16;
    private static final int OPEN_TYPE = 0x4F54_544F;

    private PdfFontGuard() {
    }

    /**
     * @param compact
     *            whether the bytes go to PDFBox's parser of compact fonts, which
     *            takes anything that is not an OpenType file for one; its TrueType
     *            parser takes anything at all
     * @return the program to parse, at its start
     * @throws IOException
     *             when the program declares what no font has
     */
    static RandomAccessRead checked(RandomAccessRead view, boolean compact, PdfStructure structure) throws IOException {
        // The TrueType parser copies the program once more.
        structure.page(view.length());
        RandomAccessRead program = view;
        boolean bare = compact && int32(view, 0) != OPEN_TYPE;
        if (bare) {
            requireSaneCompact(view, 0, view.length(), structure);
        }
        if (bare || int32(view, 0) == OPEN_TYPE) {
            // PDFBox's own parser finds the glyphs in either; nothing is kept
            byte[] bytes = new byte[Math.toIntExact(view.length())];
            view.seek(0);
            view.readFully(bytes);
            if (!bare) {
                program = requireSaneTables(view, structure);
            }
            PdfGlyphPrograms.requireSaneCompact(bytes);
        } else {
            program = requireSaneTables(view, structure);
        }
        program.seek(0);
        return program;
    }

    private static RandomAccessRead requireSaneTables(RandomAccessRead view, PdfStructure structure) throws IOException {
        int tables = int16(view, 4);
        long glyphs = MAX_DECLARED;
        long maps = 0;
        long total = 0;
        long codes = 0;
        long head = -1;
        long places = -1;
        long outlines = -1;
        int depth = 0;
        boolean unneeded = false;
        for (int i = 0; i < tables; i++) {
            long record = DIRECTORY + (long) i * RECORD;
            if (record + RECORD > view.length()) {
                break;
            }
            long offset = int32(view, record + 8) & 0xFFFF_FFFFL;
            long length = int32(view, record + 12) & 0xFFFF_FFFFL;
            total += length;
            String tag = tag(view, record);
            unneeded |= !NEEDED_TABLES.contains(tag);
            if (offset >= view.length()) {
                continue;
            }
            switch (tag) {
                case "maxp" -> {
                    glyphs = Math.min(glyphs, int16(view, offset + 4));
                    depth = Math.max(depth, offset + 32 <= view.length() ? int16(view, offset + 30) : 0);
                }
                case "cmap" -> {
                    maps = Math.max(maps, int16(view, offset + 2));
                    codes = Math.max(codes, codes(view, offset));
                }
                case "name" -> requireDisjointNames(view, offset);
                case "CFF " -> requireSaneCompact(view, offset, Math.min(length, view.length() - offset), structure);
                case "head" -> head = offset;
                case "loca" -> places = offset;
                case "glyf" -> outlines = offset;
                default -> {
                    // one entry for each glyph at most, or not read
                }
            }
        }
        if (total > 4 * view.length()) {
            throw new IOException("The tables of the font overlap");
        }
        if (structure.isDrawn() && depth > 0 && head >= 0 && places >= 0 && outlines >= 0) {
            new Outlines(view, int16(view, head + 50) != 0, places, outlines, (int) glyphs).requireSane();
        }
        structure.page(glyphs * (16 + 16 * maps) + codes * 64);
        return unneeded ? withoutUnneeded(tables, view, structure) : view;
    }

    /** What PDFBox reads of a font it finds in a PDF. */
    private static final Set<String> NEEDED_TABLES = Set.of("cmap", "glyf", "head", "hhea", "hmtx", "loca", "maxp", "post", "name", "OS/2",
            "CFF ");

    private static String tag(RandomAccessRead view, long record) throws IOException {
        int tag = int32(view, record);
        return new String(new byte[]{(byte) (tag >>> 24), (byte) (tag >>> 16), (byte) (tag >>> 8), (byte) tag}, StandardCharsets.ISO_8859_1);
    }

    /**
     * The codes all character maps of the font name, each range written out as
     * PDFBox does.
     */
    private static long codes(RandomAccessRead view, long table) throws IOException {
        int maps = int16(view, table + 2);
        if (maps > MAX_CHARACTER_MAPS) {
            throw new IOException("The font has " + maps + " character maps");
        }
        long codes = 0;
        for (int i = 0; i < maps; i++) {
            long map = table + (int32(view, table + 4 + 8L * i + 4) & 0xFFFF_FFFFL);
            if (map + 16 > view.length()) {
                continue;
            }
            int format = int16(view, map);
            long named = 0;
            if (format == 12 || format == 13) {
                long groups = int32(view, map + 12) & 0xFFFF_FFFFL;
                for (long group = map + 16; groups > 0 && group + 12 <= view.length() && named <= MAX_CODES; group += 12, groups--) {
                    named += span(int32(view, group) & 0xFFFF_FFFFL, int32(view, group + 4) & 0xFFFF_FFFFL);
                }
            } else if (format == 4) {
                int segments = int16(view, map + 6) / 2;
                for (int j = 0; j < segments && map + 16 + 4L * segments <= view.length() && named <= MAX_CODES; j++) {
                    named += span(int16(view, map + 16 + 2L * segments + 2L * j), int16(view, map + 14 + 2L * j));
                }
            }
            if (named > MAX_CODES) {
                throw new IOException("The ranges of a character map of the font overlap");
            }
            codes += Math.min(named, UNICODE);
        }
        return codes;
    }

    private static long span(long first, long last) {
        return last < first ? 1 : last - first + 1;
    }

    /**
     * The program without the tables PDFBox would parse for writing text, such as
     * the substitutions of glyphs. Many of them are lists of offsets to lists of
     * offsets, in which a few bytes can stand for any number of entries.
     */
    private static RandomAccessRead withoutUnneeded(int tables, RandomAccessRead view, PdfStructure structure) throws IOException {
        structure.page(view.length());
        byte[] bytes = new byte[Math.toIntExact(view.length())];
        view.seek(0);
        view.readFully(bytes);
        for (int i = 0; i < tables && DIRECTORY + (i + 1) * RECORD <= bytes.length; i++) {
            int record = DIRECTORY + i * RECORD;
            if (!NEEDED_TABLES.contains(new String(bytes, record, 4, StandardCharsets.ISO_8859_1))) {
                bytes[record] = '~';
            }
        }
        view.close();
        return new RandomAccessReadBuffer(bytes);
    }

    /**
     * The points of a font's outlines. A glyph can be put together from others, and
     * those again, as deep as the font says.
     */
    private static final class Outlines {
        private final RandomAccessRead view;
        private final boolean wide;
        private final long places;
        private final long outlines;
        private final long[] points;

        Outlines(RandomAccessRead view, boolean wide, long places, long outlines, int glyphs) {
            this.view = view;
            this.wide = wide;
            this.places = places;
            this.outlines = outlines;
            this.points = new long[glyphs];
        }

        void requireSane() throws IOException {
            for (int i = 0; i < points.length; i++) {
                points(i, 0);
            }
        }

        private long points(int glyph, int depth) throws IOException {
            if (glyph >= points.length) {
                return 0;
            }
            if (points[glyph] > 0) {
                return points[glyph] - 1;
            }
            if (depth > MAX_COMPONENT_DEPTH) {
                throw new IOException("The glyphs of the font are put together from too many levels");
            }
            long place = places + (long) glyph * (wide ? 4 : 2);
            if (place + (wide ? 4 : 2) > view.length()) {
                return 0;
            }
            long at = outlines + (wide ? int32(view, place) & 0xFFFF_FFFFL : 2L * int16(view, place));
            long total = 0;
            if (at + 12 <= view.length()) {
                int contours = (short) int16(view, at);
                if (contours > 0) {
                    long end = at + 10 + 2L * (contours - 1);
                    total = end + 2 > view.length() ? 0 : int16(view, end) + 1L;
                } else if (contours < 0) {
                    total = components(at + 10, depth);
                }
            }
            if (total > MAX_POINTS) {
                throw new IOException("A glyph of the font has more than " + MAX_POINTS + " points");
            }
            points[glyph] = total + 1;
            return total;
        }

        private long components(long start, int depth) throws IOException {
            long total = 0;
            long at = start;
            int flags = MORE;
            for (int i = 0; (flags & MORE) != 0 && at + 6 <= view.length() && total <= MAX_POINTS; i++) {
                if (i > MAX_COMPONENTS) {
                    throw new IOException("A glyph of the font is put together from too many others");
                }
                flags = int16(view, at);
                total += points(int16(view, at + 2), depth + 1);
                at += 4 + ((flags & 1) != 0 ? 4 : 2) + ((flags & 8) != 0 ? 2 : (flags & 0x40) != 0 ? 4 : (flags & 0x80) != 0 ? 8 : 0);
            }
            return total;
        }
    }

    private static final int MORE = 0x20;

    /** Levels of glyphs made of glyphs; fonts use one or two. */
    private static final int MAX_COMPONENT_DEPTH = 8;
    private static final int MAX_COMPONENTS = 1_000;
    private static final long MAX_POINTS = 200_000;

    private static final long UNICODE = 0x11_0000;

    /** Codes the ranges of one character map may name, one code twice included. */
    private static final long MAX_CODES = 2 * UNICODE;

    /** Every name is kept as a string, and each may be the same 64 KB. */
    private static void requireDisjointNames(RandomAccessRead view, long table) throws IOException {
        int names = int16(view, table + 2);
        long characters = 0;
        for (int i = 0; i < names; i++) {
            long length = table + 6 + 12L * i + 8;
            if (length + 2 > view.length()) {
                return;
            }
            characters += int16(view, length);
        }
        if (characters > 4 * 1024 * 1024) {
            throw new IOException("The names of the font overlap");
        }
    }

    // --- CFF ---

    /** An index of a compact font: how many entries, and where what. */
    private record Index(int count, long offsets, int offsetSize, long data, long end) {

        long start(RandomAccessRead view, int entry) throws IOException {
            return data + number(view, offsets + (long) entry * offsetSize, offsetSize);
        }

        static Index at(RandomAccessRead view, long position) throws IOException {
            int count = int16(view, position);
            if (count == 0) {
                return new Index(0, 0, 0, 0, position + 2);
            }
            int size = int8(view, position + 2);
            if (size < 1 || size > 4) {
                throw new IOException("An index of the font has offsets of " + size + " bytes");
            }
            long offsets = position + 3;
            long data = offsets + (count + 1L) * size - 1;
            // PDFBox makes room for an entry by these before it reads it
            long before = 1;
            for (int i = 0; i <= count; i++) {
                long place = number(view, offsets + (long) i * size, size);
                if (place < before || data + place > view.length()) {
                    throw new IOException("An index of the font names bytes it does not have");
                }
                before = place;
            }
            return new Index(count, offsets, size, data, data + before);
        }
    }

    /**
     * A compact font holds one font in a PDF, and a CID font one private dictionary
     * with its subroutines for each group of glyphs. Each is read where its offset
     * says, so many of them can be the same bytes.
     */
    private static void requireSaneCompact(RandomAccessRead view, long start, long length, PdfStructure structure) throws IOException {
        Index names = Index.at(view, start + int8(view, start + 2));
        Index fonts = Index.at(view, names.end());
        if (names.count() > 1 || fonts.count() > 1) {
            throw new IOException("The font program holds " + fonts.count() + " fonts");
        }
        if (fonts.count() == 0) {
            return;
        }
        long from = fonts.start(view, 0);
        long to = fonts.start(view, 1);
        Index shared = Index.at(view, Index.at(view, fonts.end()).end());
        Index.at(view, start + operand(view, from, to, 17, 0));
        subroutines(view, start, from, to);
        structure.page(shared.count() * 24L + 2L * length);
        long groups = operand(view, from, to, 12 << 8 | 36, 0);
        if (groups <= 0 || groups >= length) {
            return;
        }
        Index dictionaries = Index.at(view, start + groups);
        if (dictionaries.count() > MAX_PRIVATE_DICTIONARIES) {
            throw new IOException("The font has " + dictionaries.count() + " private dictionaries");
        }
        long subroutines = 0;
        for (int i = 0; i < dictionaries.count() && subroutines <= MAX_SUBROUTINES; i++) {
            subroutines += subroutines(view, start, dictionaries.start(view, i), dictionaries.start(view, i + 1));
        }
        if (subroutines > MAX_SUBROUTINES) {
            throw new IOException("The font has more than " + MAX_SUBROUTINES + " subroutines");
        }
    }

    /** How many subroutines the private part of a dictionary names. */
    private static int subroutines(RandomAccessRead view, long start, long from, long to) throws IOException {
        long at = start + operand(view, from, to, 18, 0);
        long local = operand(view, at, at + operand(view, from, to, 18, 1), 19, 0);
        return local > 0 && at + local + 2 <= view.length() ? Index.at(view, at + local).count() : 0;
    }

    /**
     * One number a dictionary gives an operator, the last one being 0; 0 when the
     * dictionary has no such operator.
     */
    private static long operand(RandomAccessRead view, long from, long to, int operator, int fromLast) throws IOException {
        long last = 0;
        long before = 0;
        long found = 0;
        long end = Math.min(to, Math.min(view.length(), from + MAX_DECLARED));
        for (long i = from; i < end;) {
            int b = int8(view, i++);
            if (b <= 21) {
                int read = b == 12 && i < end ? 12 << 8 | int8(view, i++) : b;
                if (read == operator) {
                    found = fromLast == 0 ? last : before;
                }
                last = 0;
                before = 0;
                continue;
            }
            before = last;
            if (b == 28) {
                last = (short) int16(view, i);
                i += 2;
            } else if (b == 29) {
                last = int32(view, i);
                i += 4;
            } else if (b == 30) {
                last = 0;
                while (i < end) {
                    int pair = int8(view, i++);
                    if ((pair & 0xF) == 0xF || pair >> 4 == 0xF) {
                        break;
                    }
                }
            } else if (b >= 32 && b <= 246) {
                last = b - 139;
            } else if (b >= 247 && b <= 250) {
                last = (b - 247) * 256L + int8(view, i++) + 108;
            } else if (b >= 251 && b <= 254) {
                last = -(b - 251) * 256L - int8(view, i++) - 108;
            }
        }
        return found;
    }

    // --- Type 1 ---

    /**
     * Refuses a Type 1 program that declares more subroutines or encoding entries
     * than a font can have, or a string longer than the program.
     *
     * <p>
     * The second part of the program is encrypted from a place the file names,
     * which PDFBox corrects if it looks wrong. Every place it can settle on is
     * tried, since the text comes out right from one of them only.
     *
     * @throws IOException
     *             when it does
     */
    static void requireSaneType1(byte[] program, int length1) throws IOException {
        requireSaneCounts(program);
        var starts = new TreeSet<Integer>();
        starts.add(length1);
        String text = new String(program, StandardCharsets.ISO_8859_1);
        for (int at = text.indexOf("exec"); at >= 0; at = text.indexOf("exec", at + 4)) {
            for (int start = at + 4; start <= program.length; start++) {
                starts.add(start);
                if (starts.size() > MAX_STARTS) {
                    throw new IOException("The font program has more than one encrypted part");
                }
                if (start == program.length || " \t\r\n".indexOf(program[start]) < 0) {
                    break;
                }
            }
        }
        if (program.length > 6 && (program[0] & 0xFF) == 0x80) {
            // the binary file format: a marker, a kind and a length before each part
            long next = 0;
            for (int parts = 0; parts < MAX_STARTS && next >= 0 && next + 6 <= program.length
                    && (program[(int) next] & 0xFF) == 0x80 && program[(int) next + 1] != 3; parts++) {
                int at = (int) next;
                long length = program[at + 2] & 0xFF | (program[at + 3] & 0xFF) << 8 | (program[at + 4] & 0xFF) << 16
                        | (program[at + 5] & 0xFFL) << 24;
                if (at + 6 + length > program.length) {
                    throw new IOException("A part of the font program is longer than the program");
                }
                starts.add(at + 6);
                next = at + 6 + length;
            }
        }
        for (int start : starts) {
            if (start >= 0 && start < program.length) {
                byte[] plain = decrypted(program, start);
                requireSaneCounts(plain);
                byte[] packed = unhex(program, start);
                byte[] plainPacked = packed.length > 4 ? decrypted(packed, 0) : packed;
                requireSaneCounts(plainPacked);
                if (start > 0 && (holdsGlyphs(plain) || holdsGlyphs(plainPacked))) {
                    requireSaneGlyphs(program, start);
                }
            }
        }
    }

    private static boolean holdsGlyphs(byte[] plain) {
        return new String(plain, StandardCharsets.ISO_8859_1).contains("CharStrings");
    }

    private static void requireSaneGlyphs(byte[] program, int start) throws IOException {
        Type1Font font;
        try {
            font = (program[0] & 0xFF) == 0x80
                    ? Type1Font.createWithPFB(program)
                    : Type1Font.createWithSegments(Arrays.copyOf(program, start), Arrays.copyOfRange(program, start, program.length));
        } catch (IOException | RuntimeException e) {
            return; // PDFBox cannot read it from here either
        }
        PdfGlyphPrograms.requireSane(font, program.length);
    }

    private static byte[] unhex(byte[] program, int start) {
        byte[] packed = new byte[(program.length - start) / 2 + 1];
        int digits = 0;
        for (int i = start; i < program.length; i++) {
            if (HexFormat.isHexDigit(program[i])) {
                packed[digits / 2] |= (byte) (HexFormat.fromHexDigit(program[i]) << (digits % 2 == 0 ? 4 : 0));
                digits++;
            } else if (program[i] > ' ') {
                break;
            }
        }
        return digits < 8 ? new byte[0] : packed;
    }

    /** Adobe's eexec encryption, whose first four bytes are padding. */
    private static byte[] decrypted(byte[] program, int start) {
        byte[] plain = new byte[program.length - start];
        int key = 55_665;
        for (int i = 0; i < plain.length; i++) {
            int cipher = program[start + i] & 0xFF;
            plain[i] = (byte) (cipher ^ key >> 8);
            key = (cipher + key) * 52_845 + 22_719 & 0xFFFF;
        }
        return plain;
    }

    private static void requireSaneCounts(byte[] bytes) throws IOException {
        String text = new String(bytes, StandardCharsets.ISO_8859_1);
        for (String name : new String[]{"Subrs", "Encoding", "CharStrings", "OtherSubrs"}) {
            for (int at = text.indexOf(name); at >= 0; at = text.indexOf(name, at + 1)) {
                if (numberAt(text, at + name.length()) > MAX_DECLARED) {
                    throw new IOException("The font program declares more " + name + " than a font can have");
                }
            }
        }
        for (String read : new String[]{"RD", "-|"}) {
            for (int at = text.indexOf(read); at >= 0; at = text.indexOf(read, at + 1)) {
                if (numberBefore(text, at) > bytes.length) {
                    throw new IOException("The font program has a string longer than itself");
                }
            }
        }
    }

    /** The number after any space and comments; a huge one for what is odd. */
    private static long numberAt(String text, int at) {
        int i = at;
        while (i < text.length() && (text.charAt(i) <= ' ' || text.charAt(i) == '%')) {
            if (text.charAt(i) == '%') {
                while (i < text.length() && text.charAt(i) != '\n' && text.charAt(i) != '\r') {
                    i++;
                }
            } else {
                i++;
            }
        }
        long number = 0;
        int digits = 0;
        for (; i < text.length() && text.charAt(i) >= '0' && text.charAt(i) <= '9'; i++) {
            number = Math.min(Integer.MAX_VALUE, number * 10 + text.charAt(i) - '0');
            digits++;
        }
        boolean otherwiseWritten = digits > 0 && i < text.length() && "#.eE".indexOf(text.charAt(i)) >= 0
                || digits == 0 && i < text.length() && "+-".indexOf(text.charAt(i)) >= 0;
        return otherwiseWritten ? Integer.MAX_VALUE : number;
    }

    private static long numberBefore(String text, int at) {
        int end = at;
        while (end > 0 && text.charAt(end - 1) <= ' ') {
            end--;
        }
        if (end == at) {
            return 0;
        }
        int start = end;
        while (start > 0 && end - start < 10 && text.charAt(start - 1) >= '0' && text.charAt(start - 1) <= '9') {
            start--;
        }
        return start == end ? 0 : Long.parseLong(text.substring(start, end));
    }

    // --- bytes ---

    private static int int8(RandomAccessRead view, long position) throws IOException {
        return (int) number(view, position, 1);
    }

    private static int int16(RandomAccessRead view, long position) throws IOException {
        return (int) number(view, position, 2);
    }

    private static int int32(RandomAccessRead view, long position) throws IOException {
        return (int) number(view, position, 4);
    }

    private static long number(RandomAccessRead view, long position, int size) throws IOException {
        if (position < 0 || position + size > view.length()) {
            throw new IOException("The font program ends too early");
        }
        view.seek(position);
        long value = 0;
        for (int i = 0; i < size; i++) {
            value = value << 8 | view.read();
        }
        return value;
    }
}
