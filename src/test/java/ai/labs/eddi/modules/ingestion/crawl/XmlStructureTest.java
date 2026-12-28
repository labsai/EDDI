/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.crawl;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.XmlDeclaration;
import org.jsoup.parser.Parser;
import org.jsoup.select.NodeTraversor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class XmlStructureTest {

    private static final XmlCharset UTF_8 = new XmlCharset(0, StandardCharsets.UTF_8, true);

    private static XmlStructure count(byte[] bytes) {
        return count(bytes, UTF_8);
    }

    private static XmlStructure count(byte[] bytes, XmlCharset charset) {
        return XmlStructure.count(bytes, charset, Integer.MAX_VALUE, Integer.MAX_VALUE);
    }

    @ParameterizedTest
    @CsvSource(quoteCharacter = '`', textBlock = """
            <a>one two</a>                             , 2, 0
            <a b="1" c='2'/>                           , 1, 2
            <a b="1"c="2"/d>                           , 1, 3
            <a b = "x y > z <q r>" c>                  , 1, 2
            <a b=x/y c>                                , 1, 2
            <a><![CDATA[<b c d> e f]]></a>             , 3, 0
            <a><!-- <b c d> e f --></a>                , 3, 0
            <a><!--><b c d></b></a>                    , 5, 2
            x < y <a b>                                , 2, 1
            """)
    @DisplayName("tags and attributes are counted; the text of comments, CDATA sections and quoted values is not")
    void counts(String xml, int tags, int attributes) {
        XmlStructure structure = count(xml.getBytes(StandardCharsets.UTF_8));

        assertEquals(tags, structure.tags());
        assertEquals(attributes, structure.attributes());
        assertEquals(xml.length(), structure.length());
    }

    private static final String[] PIECES = {"<", "</", "<!", "<?", "<x", "</x", "<!DOCTYPE", "<?xml", "<!--", "-->", "--!>", "->", "<![CDATA[", "]]>",
            ">", ">", "/>", "?>", "\"", "'", "=", "=\"", " ", " ", "\n", "\f", "\t", "\r", "\u000b", "\u0085", "\u00a0", "/", "\u00e9", "<\u00e9",
            "-", "!", "[", "]", "name", "name", "name"};

    @Test
    @DisplayName("every byte the parser separates attributes at is counted as a separator, in every charset that is read")
    void everySeparator() throws IOException {
        List<String> read = new ArrayList<>();
        for (String name : Charset.availableCharsets().keySet()) {
            byte[] declaration = ("<?xml version='1.0' encoding='" + name + "'?>").getBytes(StandardCharsets.US_ASCII);
            try {
                if (XmlCharset.of(declaration, null).charset().name().equals(name)) {
                    read.add(name);
                }
            } catch (IOException e) {
                assertTrue(e.getMessage().contains(name), e.getMessage());
            }
        }
        assertTrue(read.containsAll(List.of("UTF-8", "ISO-8859-1", "windows-1252", "Shift_JIS", "GB18030", "Big5", "EUC-KR")), read.toString());
        assertTrue(read.stream().noneMatch(name -> List.of("IBM037", "IBM1047", "IBM500", "x-IBM1364").contains(name)), read.toString());
        for (String charset : read) {
            XmlCharset decided = XmlCharset.of(new byte[0], charset);
            for (int value = 0; value < 256; value++) {
                if (value == '<' || value == '>') {
                    continue;
                }
                for (String xml : List.of("<r a?b?c/>", "<r?a?b/>", "<r a=1?b/>", "<r a ?b/>", "<r a=?1?b/>")) {
                    byte[] body = xml.getBytes(StandardCharsets.ISO_8859_1);
                    for (int i = 0; i < body.length; i++) {
                        body[i] = body[i] == '?' ? (byte) value : body[i];
                    }
                    int built = 0;
                    for (Element element : Jsoup.parse(new ByteArrayInputStream(body), charset, "", Parser.xmlParser()).getAllElements()) {
                        built += element instanceof Document ? 0 : element.attributes().size();
                    }
                    int counted = count(body, decided).attributes();
                    assertTrue(counted >= built, xml + " with byte " + value + " in " + charset + ": " + counted + " of " + built);
                }
            }
        }
        assertEquals(3, count("<r\fa\fb\fc/>".getBytes(StandardCharsets.UTF_8)).attributes());
    }

    @Test
    @DisplayName("where a byte may be half a character, a section is not taken to end at such a byte")
    void halfCharacters() throws IOException {
        // 0x83 0x5D is one character in Shift_JIS; its second byte is that of ']'.
        byte[] xml = "<r><![CDATA[ \u0083]]> <!-- ]]><a/><a/><a/></r>".getBytes(StandardCharsets.ISO_8859_1);
        XmlCharset charset = XmlCharset.of(xml, "Shift_JIS");
        Document parsed = Parser.xmlParser().parseInput(new InputStreamReader(new ByteArrayInputStream(xml), charset.charset()), "");

        assertEquals(3, parsed.getElementsByTag("a").size());
        assertTrue(count(xml, charset).tags() >= 4, count(xml, charset).toString());
    }

    @Test
    @DisplayName("whatever the body, the parser never builds more than was counted")
    void neverLessThanTheParser() {
        Random random = new Random(20261226);
        for (int run = 0; run < 60_000; run++) {
            StringBuilder xml = new StringBuilder("<r>");
            int pieces = 1 + random.nextInt(24);
            for (int i = 0; i < pieces; i++) {
                String piece = PIECES[random.nextInt(PIECES.length)];
                // Distinct names: the parser drops a repeated attribute.
                xml.append(piece.equals("name") ? "n" + i : piece);
            }
            Document parsed = Jsoup.parse(xml.toString(), "", Parser.xmlParser());
            int[] built = new int[2];
            NodeTraversor.traverse((Node node, int depth) -> {
                if (node instanceof Element && !(node instanceof Document) || node instanceof XmlDeclaration) {
                    built[0]++;
                    built[1] += node.attributes().size();
                }
            }, parsed);
            for (Charset charset : List.of(StandardCharsets.UTF_8, StandardCharsets.UTF_16)) {
                XmlStructure counted = count(xml.toString().getBytes(charset), new XmlCharset(0, charset, charset == StandardCharsets.UTF_8));
                assertTrue(counted.tags() >= built[0], () -> "tags: " + counted + " but built " + built[0] + ": " + xml);
                assertTrue(counted.attributes() >= built[1], () -> "attributes: " + counted + " but built " + built[1] + ": " + xml);
            }
        }
    }
}
