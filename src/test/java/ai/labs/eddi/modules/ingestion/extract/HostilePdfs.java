/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

/**
 * Small PDFs that become something large, written by hand: PDFBox would not
 * write most of them. Each has one page that says "hi".
 */
public final class HostilePdfs {

    private static final int MB = 1 << 20;
    private static final String CATALOG = "<</Type/Catalog/Pages 2 0 R>>";
    private static final String PAGES = "<</Type/Pages/Kids[3 0 R]/Count 1>>";
    private static final String FONT = "<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>";
    private static final String HI = "BT /F 12 Tf (hi) Tj ET ";
    private static final String MAP = "/CIDInit /ProcSet findresource begin 12 dict begin begincmap 1 begincodespacerange "
            + "<00000000> <FFFFFFFF> endcodespacerange\n";

    private HostilePdfs() {
    }

    /** Every one that must be refused when its text is read, by name. */
    public static Map<String, byte[]> refused() {
        Map<String, byte[]> files = new LinkedHashMap<>();
        String arrays = "[" + "[]".repeat(31 * MB) + "]";
        files.put("arrays in one operator", content("BT /F 12 Tf [" + "[]".repeat(20 * MB) + "] TJ ET " + HI));
        files.put("dictionaries in one operator", content("/A <</b[" + "<<>>".repeat(14 * MB) + "]>> BDC EMC " + HI));
        files.put("arrays in a property list", content("/A <</b" + arrays + ">> BDC EMC " + HI));
        files.put("numbers before one operator", content("1.5 ".repeat(15 * MB) + "Td " + HI));
        files.put("strings before one operator", content("()".repeat(31 * MB) + "Td " + HI));
        files.put("behind an inline image", content("BI /W 1 /H 1 /BPC 8 /CS /G ID ( EI /A <</b" + arrays + ">> BDC EMC " + HI));
        files.put("in a form", form("/A <</b" + arrays + ">> BDC EMC"));
        files.put("beside the catalog in an object stream", objectStream("1 0 6 " + (CATALOG.length() + 1) + " ", 2, CATALOG + " " + arrays,
                "<</Type/Page/Parent 2 0 R/MediaBox[0 0 600 800]/Contents 4 0 R/Resources<</Font<</F 5 0 R>>>>>>"));
        files.put("resources in an object stream", objectStream("6 0 ", 1, "<</Font<</F 5 0 R>>/Z" + arrays + ">>",
                "<</Type/Page/Parent 2 0 R/MediaBox[0 0 600 800]/Contents 4 0 R/Resources 6 0 R>>"));
        files.put("in the trailer", file("/Z[" + "[]".repeat(8 * MB) + "]", false, CATALOG, PAGES, page(""), stream("", HI), FONT));
        files.put("in the trailer of a broken file", file("/Z[" + "[]".repeat(8 * MB) + "]", true, CATALOG, PAGES, page(""), stream("", HI), FONT));
        files.put("a width for two billion glyphs", cidFont("/W[0 2000000000 500]", MAP));
        files.put("the same by a reference", cidFont("/W[0 8 0 R 500]", MAP, "2000000000"));
        files.put("a character map of four-byte ranges", cidFont("", MAP + IntStream.range(0, 5_000).mapToObj(block -> "100 beginbfrange\n"
                + IntStream.range(0, 100).mapToObj(i -> "<%08x> <%08x> <0041>\n".formatted((block * 100 + i) << 8, ((block * 100 + i) << 8) + 255))
                        .collect(Collectors.joining())
                + "endbfrange\n").collect(Collectors.joining())));
        files.put("arrays in a character map", cidFont("", MAP + "/a [" + "[] ".repeat(20 * MB) + "] def"));
        return files;
    }

    /** Those whose text is read although a part of them is hostile. */
    public static Map<String, byte[]> read() {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("nine million saved states", content("q ".repeat(9 * MB) + HI));
        files.put("a font of two billion subroutines", type1("/Subrs 2000000000 array\n"));
        files.put("a font whose character maps are all the same one", trueType(2_000));
        return files;
    }

    /** A PDF whose page has this content, compressed. */
    public static byte[] content(String content) {
        return file("", false, CATALOG, PAGES, page(""), stream("", content), FONT);
    }

    /** One million parts PDFBox has something to say about each of. */
    public static byte[] noisy() {
        return content(("BT /F 12 Tf [" + "[]".repeat(100_000) + "] TJ ET ").repeat(10) + HI);
    }

    static byte[] trueType(int characterMaps) {
        int glyphs = 65_535;
        ByteBuffer map = ByteBuffer.allocate(4 + 8 * characterMaps + 28).putShort((short) 0).putShort((short) characterMaps);
        for (int i = 0; i < characterMaps; i++) {
            map.putShort((short) 3).putShort((short) 10).putInt(4 + 8 * characterMaps);
        }
        map.putShort((short) 12).putShort((short) 0).putInt(28).putInt(0).putInt(1).putInt(0x10000).putInt(0x10000 + 65_500).putInt(0);
        ByteBuffer head = ByteBuffer.allocate(54).putInt(0x10000).putInt(0).putInt(0).putInt(0x5F0F3CF5).putShort((short) 0).putShort((short) 1000);
        ByteBuffer metrics = ByteBuffer.allocate(36).putInt(0x10000).putShort(34, (short) 1);
        ByteBuffer most = ByteBuffer.allocate(32).putInt(0x10000).putShort((short) glyphs);
        byte[][] tables = {map.array(), new byte[16], head.array(), metrics.array(), new byte[4 + 2 * (glyphs - 1)], new byte[2 * (glyphs + 1)],
                most.array()};
        String[] tags = {"cmap", "glyf", "head", "hhea", "hmtx", "loca", "maxp"};
        int size = 12 + 16 * tags.length;
        for (byte[] table : tables) {
            size += table.length + 3 & ~3;
        }
        ByteBuffer font = ByteBuffer.allocate(size).putInt(0x10000).putShort((short) tags.length);
        int at = 12 + 16 * tags.length;
        for (int i = 0; i < tags.length; i++) {
            font.position(12 + 16 * i).put(latin1(tags[i])).putInt(0).putInt(at).putInt(tables[i].length);
            font.put(at, tables[i]);
            at += tables[i].length + 3 & ~3;
        }
        String program = new String(font.array(), StandardCharsets.ISO_8859_1);
        return file("", false, CATALOG, PAGES, page(""), stream("", HI),
                "<</Type/Font/Subtype/TrueType/BaseFont/ABC/FirstChar 0/LastChar 1/Widths[1 1]/Encoding/WinAnsiEncoding"
                        + "/FontDescriptor<</Type/FontDescriptor/FontName/ABC/Flags 32/FontBBox[0 0 1 1]/FontFile2 6 0 R>>>>",
                stream("/Length1 " + program.length(), program));
    }

    static byte[] type1(String subroutines) {
        String clear = "%!PS-AdobeFont-1.0: ABC 1.0\n12 dict begin\n/FontInfo 1 dict dup begin\nend readonly def\n/FontName /ABC def\n"
                + "/PaintType 0 def\n/FontType 1 def\n/FontMatrix [0.001 0 0 0.001 0 0] readonly def\n/Encoding StandardEncoding def\n"
                + "/FontBBox {0 0 1 1} readonly def\ncurrentdict end\ncurrentfile eexec\n";
        byte[] secret = latin1("\0\0\0\0dup /Private 8 dict dup begin\n/RD {string currentfile exch readstring pop} executeonly def\n/ND {def} def\n"
                + "/NP {put} def\n/BlueValues [] def\n/password 5839 def\n" + subroutines + "dup 0 1 RD a NP\nND\n"
                + "2 index /CharStrings 1 dict dup begin\n/.notdef 5 RD aaaaa ND\nend\nend\nreadonly put\n");
        int key = 55_665;
        for (int i = 0; i < secret.length; i++) {
            int cipher = (secret[i] ^ key >> 8) & 0xFF;
            secret[i] = (byte) cipher;
            key = (cipher + key) * 52_845 + 22_719 & 0xFFFF;
        }
        return file("", false, CATALOG, PAGES, page(""), stream("", HI),
                "<</Type/Font/Subtype/Type1/BaseFont/ABC/FirstChar 0/LastChar 1/Widths[1 1]"
                        + "/FontDescriptor<</Type/FontDescriptor/FontName/ABC/Flags 4/FontBBox[0 0 1 1]/FontFile 6 0 R>>>>",
                stream("/Length1 " + clear.length() + "/Length2 " + secret.length + "/Length3 0",
                        clear + new String(secret, StandardCharsets.ISO_8859_1)));
    }

    static byte[] cidFont(String widths, String characterMap, String... more) {
        String[] objects = {CATALOG, PAGES, page(""), stream("", HI),
                "<</Type/Font/Subtype/Type0/BaseFont/ABC/Encoding/Identity-H/DescendantFonts[6 0 R]/ToUnicode 7 0 R>>",
                "<</Type/Font/Subtype/CIDFontType2/BaseFont/ABC/CIDSystemInfo<</Registry(Adobe)/Ordering(Identity)/Supplement 0>>"
                        + "/FontDescriptor<</Type/FontDescriptor/FontName/ABC/Flags 4/FontBBox[0 0 1 1]>>" + widths + ">>",
                stream("", characterMap + " endcmap")};
        return file("", false, IntStream.range(0, objects.length + more.length)
                .mapToObj(i -> i < objects.length ? objects[i] : more[i - objects.length]).toArray(String[]::new));
    }

    /**
     * An ordinary document: {@code pages} pages of this content, each with
     * {@code annotations} links, and {@code fields} form fields.
     */
    static byte[] ordinary(int pages, IntFunction<String> content, int annotations, int fields) {
        String[] objects = new String[3 + pages * (2 + annotations) + fields];
        StringBuilder kids = new StringBuilder();
        StringBuilder form = new StringBuilder();
        int next = 3;
        for (int page = 0; page < pages; page++) {
            StringBuilder links = new StringBuilder();
            int number = next + 1;
            kids.append(number).append(" 0 R ");
            next += 2;
            for (int i = 0; i < annotations; i++) {
                objects[next++] = "<</Type/Annot/Subtype/Link/Rect[" + i + ".5 20.25 90.75 30.5]/Border[0 0 0]/A<</S/URI/URI(https://example.org/"
                        + page + "/" + i + ")>>>>";
                links.append(next).append(" 0 R ");
            }
            objects[number - 1] = "<</Type/Page/Parent 2 0 R/MediaBox[0 0 612 792]/Contents " + (number + 1)
                    + " 0 R/Resources<</Font<</F 3 0 R>>>>/Annots[" + links + "]>>";
            objects[number] = stream("", content.apply(page));
        }
        for (int i = 0; i < fields; i++) {
            objects[next++] = "<</Type/Annot/Subtype/Widget/FT/Tx/T(field " + i + ")/V(value)/DA(/Helv 9 Tf 0 g)/F 4/Rect[1.5 2.5 50.5 9.5]>>";
            form.append(next).append(" 0 R ");
        }
        objects[0] = "<</Type/Catalog/Pages 2 0 R/AcroForm<</DA(/Helv 9 Tf 0 g)/Fields[" + form + "]>>>>";
        objects[1] = "<</Type/Pages/Kids[" + kids + "]/Count " + pages + ">>";
        objects[2] = FONT;
        return file("", false, objects);
    }

    private static byte[] form(String content) {
        return file("", false, CATALOG, PAGES, page("/XObject<</Z 6 0 R>>"), stream("", "/Z Do " + HI), FONT,
                stream("/Type/XObject/Subtype/Form/BBox[0 0 9 9]", content));
    }

    private static String page(String resources) {
        return "<</Type/Page/Parent 2 0 R/MediaBox[0 0 600 800]/Contents 4 0 R/Resources<</Font<</F 5 0 R>>" + resources + ">>>>";
    }

    /** A stream object, its data in Latin-1 as everything here is. */
    private static String stream(String dictionary, String data) {
        String packed = deflated(data);
        return "<<" + dictionary + "/Length " + packed.length() + "/Filter/FlateDecode>>\nstream\n" + packed + "\nendstream";
    }

    private static String deflated(String data) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (DeflaterOutputStream deflater = new DeflaterOutputStream(out, new Deflater(Deflater.BEST_COMPRESSION))) {
            deflater.write(latin1(data));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toString(StandardCharsets.ISO_8859_1);
    }

    private static byte[] latin1(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static byte[] file(String trailer, boolean broken, String... objects) {
        StringBuilder out = new StringBuilder("%PDF-1.5\n");
        StringBuilder table = new StringBuilder("xref\n0 " + (objects.length + 1) + "\n0000000000 65535 f \n");
        for (int i = 0; i < objects.length; i++) {
            table.append("%010d 00000 n \n".formatted(out.length()));
            out.append(i + 1).append(" 0 obj\n").append(objects[i]).append("\nendobj\n");
        }
        int start = broken ? 5 : out.length();
        out.append(table).append("trailer\n<</Size ").append(objects.length + 1).append("/Root 1 0 R").append(trailer)
                .append(">>\nstartxref\n").append(start).append("\n%%EOF");
        return latin1(out.toString());
    }

    /**
     * With objects 1 and 6, or 6 alone, in an object stream: the header names them.
     */
    private static byte[] objectStream(String header, int count, String content, String page) {
        boolean catalog = count == 2;
        String[] objects = {catalog ? null : CATALOG, PAGES, page, stream("", HI), FONT, null,
                stream("/Type/ObjStm/N " + count + "/First " + header.length(), header + content)};
        StringBuilder out = new StringBuilder("%PDF-1.5\n");
        ByteBuffer table = ByteBuffer.allocate(6 * 9).position(6);
        for (int i = 0; i < objects.length; i++) {
            if (objects[i] == null) {
                table.put((byte) 2).putInt(7).put((byte) (i == 0 ? 0 : count - 1));
            } else {
                table.put((byte) 1).putInt(out.length()).put((byte) 0);
                out.append(i + 1).append(" 0 obj\n").append(objects[i]).append("\nendobj\n");
            }
        }
        int start = out.length();
        table.put((byte) 1).putInt(start).put((byte) 0);
        out.append("8 0 obj\n").append(stream("/Type/XRef/Size 9/W[1 4 1]/Root 1 0 R", new String(table.array(), StandardCharsets.ISO_8859_1)))
                .append("\nendobj\nstartxref\n").append(start).append("\n%%EOF");
        return latin1(out.toString());
    }
}
