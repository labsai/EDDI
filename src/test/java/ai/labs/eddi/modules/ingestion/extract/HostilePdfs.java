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
import java.util.Random;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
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
        String arrays = "[" + "[]".repeat(12 * MB) + "]";
        files.put("arrays in one operator", content("BT /F 12 Tf [" + "[]".repeat(12 * MB) + "] TJ ET " + HI));
        files.put("dictionaries in one operator", content("/A <</b[" + "<<>>".repeat(8 * MB) + "]>> BDC EMC " + HI));
        files.put("arrays in a property list", content("/A <</b" + arrays + ">> BDC EMC " + HI));
        files.put("numbers before one operator", content("1.5 ".repeat(12 * MB) + "Td " + HI));
        files.put("strings before one operator", content("()".repeat(20 * MB) + "Td " + HI));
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
        files.put("a width up to the last number there is", cidFont("/W[2147483647 2147483647 500]", MAP));
        files.put("a range read ahead of its operator", cidFont("", MAP + "1 beginbfrange<00000000> <001fffff> <00000000> endbfrange"));
        files.put("a character map of four-byte ranges", cidFont("", MAP + IntStream.range(0, 5_000).mapToObj(block -> "100 beginbfrange\n"
                + IntStream.range(0, 100).mapToObj(i -> "<%08x> <%08x> <0041>\n".formatted((block * 100 + i) << 8, ((block * 100 + i) << 8) + 255))
                        .collect(Collectors.joining())
                + "endbfrange\n").collect(Collectors.joining())));
        files.put("a million changes to one encoding", fonts(1, "<</Type/Font/Subtype/Type1/BaseFont/Helvetica/Encoding<</Differences 6 0 R>>>>",
                "[0" + "/a".repeat(MB) + "]"));
        files.put("forty fonts with the same million widths", fonts(40,
                "<</Type/Font/Subtype/TrueType/BaseFont/Foo/FirstChar 0/LastChar 255/Widths 6 0 R>>", "[" + "1 ".repeat(MB) + "]"));
        files.put("twenty thousand fonts on a page", fonts(20_000, "<</Type/Font/Subtype/Type1/BaseFont/Helvetica/Encoding 6 0 R>>",
                "<</Differences[0" + IntStream.range(0, 256).mapToObj(i -> "/g" + i).collect(Collectors.joining()) + "]>>"));
        files.put("a dash pattern of a million lengths in every saved state", resources("/ExtGState<</G 6 0 R>>", "q /G gs ".repeat(60),
                "<</D[7 0 R 0]>>", "[" + "1 ".repeat(2 * MB) + "]"));
        files.put("a page in a million article threads", file("", false, CATALOG, PAGES, page("").replace("/Contents", "/B 6 0 R/Contents"),
                stream("", HI), FONT, "[" + "7 0 R ".repeat(2 * MB) + "]", "<</R[0 0 9 9]>>"));
        files.put("thirty character maps that name every code", trueType(30, 17, 65_535));
        files.put("arrays in a character map", cidFont("", MAP + "/a [" + "[] ".repeat(12 * MB) + "] def"));
        return files;
    }

    /** Those whose text is read although a part of them is hostile. */
    public static Map<String, byte[]> read() {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("nine million saved states", content("q ".repeat(9 * MB) + HI));
        files.put("a font of two billion subroutines", type1("/Subrs 2000000000 array\n"));
        files.put("a font whose character maps are all the same one", trueType(2_000));
        files.put("a character map that names the same codes again and again", trueType(1, 300_000, 65_000));
        files.put("glyphs whose subroutines call each other twice", subroutines(40));
        return files;
    }

    /**
     * Those whose strings are shared: each field, title or glyph that names one
     * would get a copy of its own.
     */
    public static Map<String, byte[]> sharedStrings() {
        Map<String, byte[]> files = new LinkedHashMap<>();
        String string = "(" + "\u0080".repeat(60 * MB) + ")";
        String page = "<</Type/Page/Parent 2 0 R/MediaBox[0 0 600 800]/Contents 4 0 R/Resources<</Font<</F 5 0 R>>>>>>";
        files.put(INFORMATION, objectStream("6 0 ", 1, string, page, CATALOG,
                "/Info<</Title 6 0 R/Author 6 0 R/Subject 6 0 R/Creator 6 0 R/CreationDate 6 0 R>>"));
        files.put("a string beside the catalog", objectStream("1 0 6 " + (CATALOG.length() + 1) + " ", 2, CATALOG + " " + string, page));
        files.put("a note on the page", objectStream("6 0 ", 1, string, page.replace("/Contents", "/Annots[<</Type/Annot/Subtype/Text"
                + "/Rect[0 0 9 9]/Contents 6 0 R>>]/Contents")));
        files.put("names of embedded files", objectStream("6 0 ", 1, string, page, CATALOG.replace("/Pages", "/Names<</EmbeddedFiles<</Names["
                + "6 0 R<</UF 6 0 R/F 6 0 R/EF<</F 4 0 R>>>>".repeat(20) + "]>>>>/Pages"), ""));
        return files;
    }

    /** The one whose page count an upload asks for. */
    static final String INFORMATION = "the document information";

    /**
     * Those whose glyphs are written as far more characters than there are glyphs.
     */
    public static Map<String, byte[]> growing() {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("a code for 250 ligatures of 18 letters", file("", false, CATALOG, PAGES, page(""),
                stream("", "BT /F 12 Tf (" + "\1".repeat(200_000) + ") Tj ET"),
                "<</Type/Font/Subtype/Type1/BaseFont/Helvetica/ToUnicode 6 0 R>>", stream("", MAP.replace("<00000000> <FFFFFFFF>", "<00> <FF>")
                        + "1 beginbfchar <01> <" + "FDFA".repeat(250) + "> endbfchar endcmap")));
        files.put("one replacement of megabytes for each of many glyphs", resources("/Properties<</P 6 0 R>>",
                "BT /F 12 Tf " + "/Span /P BDC (a) Tj EMC ".repeat(20_000) + "ET ", "<</ActualText(" + "\u0080".repeat(2 * MB) + ")>>"));
        return files;
    }

    /**
     * Those that are harmless until the page is drawn, and the ones a drawing must
     * do without: nothing else is wrong with the page.
     */
    public static Map<String, byte[]> drawnInPart() {
        Map<String, byte[]> files = new LinkedHashMap<>();
        for (int type = 4; type <= 7; type++) {
            files.put("a shading of type " + type, resources("/Shading<</S 6 0 R>>", "/S sh ", mesh(type)));
        }
        files.put("a pattern of a shading of patches", resources("/Pattern<</P 6 0 R>>", "/Pattern cs /P scn 0 0 300 300 re f 0 g ",
                "<</PatternType 2/Shading 7 0 R>>", mesh(7)));
        Random random = new Random(3);
        files.put("a clip of lines that all cross", content("100 100 m " + random.ints(10_000, 0, 200).mapToObj(String::valueOf)
                .collect(Collectors.joining(" ")).replaceAll("(\\d+ \\d+)( |$)", "$1 l ") + "W n " + HI));
        files.put("a clip of text", content("BT /F 90 Tf 7 Tr " + "1 0 0 1 20 20 Tm (@&$) Tj ".repeat(2_000) + "ET " + HI));
        files.put("thirty functions that each name the next one twice", coloured("[/Separation/X/DeviceRGB 6 0 R]", "0.5", Stream.concat(
                IntStream.range(0, 30).mapToObj(i -> "<</FunctionType 3/Domain[0 1]/Functions[%1$d 0 R %1$d 0 R]/Bounds[0.5]/Encode[0 1 0 1]>>"
                        .formatted(7 + i)),
                Stream.of("<</FunctionType 2/Domain[0 1]/N 1/C0[0 0 0]/C1[1 1 1]>>")).toArray(String[]::new)));
        files.put("a cloud of endless small arcs", annotations("<</Type/Annot/Subtype/Square/Rect[0 0 200 200]/C[1 0 0]/BE<</S/C/I 0.0000001>>"
                + "/BS<</W 0.0000001>>>>"));
        return files;
    }

    /** Those that are not drawn at all, as a part of them could not be. */
    public static Map<String, byte[]> notDrawn() {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("a sampled function of half a billion samples", coloured("[/Separation/X/DeviceRGB 6 0 R]", "0.5",
                stream("/FunctionType 0/Domain[0 1]/Range[0 1 0 1 0 1]/Size[500000000]/BitsPerSample 8", "x")));
        files.put("a sampled function of 28 inputs", coloured("[/DeviceN[" + "/a".repeat(28) + "]/DeviceRGB 6 0 R]", "0.5 ".repeat(28),
                stream("/FunctionType 0/Domain[" + "0 1 ".repeat(28) + "]/Range[0 1 0 1 0 1]/Size[" + "2 ".repeat(28) + "]/BitsPerSample 8", "x")));
        files.put("a function that is a program of megabytes", coloured("[/Separation/X/DeviceRGB 6 0 R]", "0.5",
                stream("/FunctionType 4/Domain[0 1]/Range[0 1 0 1 0 1]", "{" + "{}".repeat(8 * MB) + "}")));
        files.put("a colour of a million inks", coloured("[/Indexed[/DeviceN 6 0 R/DeviceRGB 7 0 R]255(abc)]", "0",
                "[" + "/a ".repeat(MB / 8) + "]", "<</FunctionType 2/Domain[0 1]/N 1/C0[0 0 0]/C1[1 1 1]>>"));
        files.put("a profile of a billion components", coloured("[/ICCBased 6 0 R]", "0", stream("/N 1000000000", "x")));
        return files;
    }

    private static String mesh(int type) {
        return stream("/ShadingType " + type + "/ColorSpace/DeviceGray/BitsPerCoordinate 1/BitsPerComponent 1/BitsPerFlag 2/VerticesPerRow 2"
                + "/Decode[0 200 0 200 0 1]", "\25\0*".repeat(8 * MB));
    }

    private static byte[] coloured(String space, String colour, String... objects) {
        return resources("/ColorSpace<</C " + space + ">>", "/C cs " + colour + " scn 0 0 100 100 re f ", objects);
    }

    /**
     * A page with these resources, drawn before its text; the objects are 6, 7, …
     */
    private static byte[] resources(String resources, String content, String... objects) {
        return file("", false, Stream.concat(Stream.of(CATALOG, PAGES, page(resources), stream("", content + HI), FONT), Stream.of(objects))
                .toArray(String[]::new));
    }

    private static byte[] annotations(String annotation) {
        return file("", false, CATALOG, PAGES, page("").replace("/Contents", "/Annots[6 0 R]/Contents"), stream("", HI), FONT, annotation);
    }

    /**
     * A page with this font many times over, each an object of its own; 6 is what
     * they share.
     */
    private static byte[] fonts(int count, String font, String shared) {
        String names = IntStream.range(0, count).mapToObj(i -> "/F" + i + " " + (7 + i) + " 0 R").collect(Collectors.joining());
        String content = IntStream.range(0, count).mapToObj(i -> "q BT /F" + i + " 12 Tf (hi) Tj ET ").collect(Collectors.joining());
        return file("", false, Stream.concat(Stream.of(CATALOG, PAGES, page("").replace("/F 5 0 R", names), stream("", content), FONT, shared),
                Stream.generate(() -> font).limit(count)).toArray(String[]::new));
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
        return trueType(characterMaps, 1, 65_500);
    }

    /**
     * Its character maps are all the same one, of this many ranges: one after the
     * other if they all fit, else the same again.
     */
    static byte[] trueType(int characterMaps, int ranges, int codes) {
        int glyphs = 65_535;
        ByteBuffer map = ByteBuffer.allocate(4 + 8 * characterMaps + 16 + 12 * ranges).putShort((short) 0).putShort((short) characterMaps);
        for (int i = 0; i < characterMaps; i++) {
            map.putShort((short) 3).putShort((short) 10).putInt(4 + 8 * characterMaps);
        }
        map.putShort((short) 12).putShort((short) 0).putInt(16 + 12 * ranges).putInt(0).putInt(ranges);
        for (int i = 0; i < ranges; i++) {
            int first = ranges <= 17 ? i * (codes + 1) : 0;
            map.putInt(first + (ranges == 1 ? 0x10000 : 0)).putInt(Math.min(0x10FFFF, first + codes - 1 + (ranges == 1 ? 0x10000 : 0))).putInt(0);
        }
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

    /**
     * A Type 1 font without widths, so that its glyphs are measured: each of these
     * subroutines calls the next one twice.
     */
    static byte[] subroutines(int count) {
        StringBuilder subroutines = new StringBuilder("/Subrs " + (count + 1) + " array\n");
        for (int i = 0; i <= count; i++) {
            String call = (char) (i + 1 + 139) + "\n";
            String program = encrypted("\0\0\0\0" + (i < count ? call + call : "\u00bd\u00bd\5".repeat(20)) + "\13", 4_330);
            subroutines.append("dup ").append(i).append(' ').append(program.length()).append(" RD ").append(program).append(" NP\n");
        }
        // hsbw, a move, the first subroutine, closepath and endchar
        String glyph = encrypted("\0\0\0\0\u008b\u00ef\15\u008b\u008b\25\u008b\n\11\16", 4_330);
        String glyphs = Stream.of(".notdef", "h", "i").map(name -> "/" + name + " " + glyph.length() + " RD " + glyph + " ND\n")
                .collect(Collectors.joining());
        return type1(subroutines + "ND\n2 index /CharStrings 3 dict dup begin\n" + glyphs + "end\nend\nreadonly put\n", "");
    }

    static byte[] type1(String subroutines) {
        return type1(subroutines + "dup 0 1 RD a NP\nND\n2 index /CharStrings 1 dict dup begin\n/.notdef 5 RD aaaaa ND\nend\nend\nreadonly put\n",
                "/FirstChar 0/LastChar 1/Widths[1 1]");
    }

    private static String encrypted(String plain, int start) {
        byte[] bytes = latin1(plain);
        int key = start;
        for (int i = 0; i < bytes.length; i++) {
            int cipher = (bytes[i] ^ key >> 8) & 0xFF;
            bytes[i] = (byte) cipher;
            key = (cipher + key) * 52_845 + 22_719 & 0xFFFF;
        }
        return new String(bytes, StandardCharsets.ISO_8859_1);
    }

    private static byte[] type1(String programs, String widths) {
        String clear = "%!PS-AdobeFont-1.0: ABC 1.0\n12 dict begin\n/FontInfo 1 dict dup begin\nend readonly def\n/FontName /ABC def\n"
                + "/PaintType 0 def\n/FontType 1 def\n/FontMatrix [0.001 0 0 0.001 0 0] readonly def\n/Encoding StandardEncoding def\n"
                + "/FontBBox {0 0 1 1} readonly def\ncurrentdict end\ncurrentfile eexec\n";
        String secret = encrypted("\0\0\0\0dup /Private 8 dict dup begin\n/RD {string currentfile exch readstring pop} executeonly def\n"
                + "/ND {def} def\n/NP {put} def\n/BlueValues [] def\n/password 5839 def\n" + programs, 55_665);
        return file("", false, CATALOG, PAGES, page(""), stream("", HI),
                "<</Type/Font/Subtype/Type1/BaseFont/ABC" + widths
                        + "/FontDescriptor<</Type/FontDescriptor/FontName/ABC/Flags 32/FontBBox[0 0 1 1]/FontFile 6 0 R>>>>",
                stream("/Length1 " + clear.length() + "/Length2 " + secret.length() + "/Length3 0",
                        clear + secret));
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
        return objectStream(header, count, content, page, CATALOG, "");
    }

    private static byte[] objectStream(String header, int count, String content, String page, String root, String trailer) {
        boolean catalog = count == 2;
        String[] objects = {catalog ? null : root, PAGES, page, stream("", HI), FONT, null,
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
        out.append("8 0 obj\n")
                .append(stream("/Type/XRef/Size 9/W[1 4 1]/Root 1 0 R" + trailer, new String(table.array(), StandardCharsets.ISO_8859_1)))
                .append("\nendobj\nstartxref\n").append(start).append("\n%%EOF");
        return latin1(out.toString());
    }
}
