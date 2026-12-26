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

import java.nio.charset.StandardCharsets;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class XmlStructureTest {

    private static XmlStructure count(byte[] bytes) {
        return XmlStructure.count(bytes, Integer.MAX_VALUE, Integer.MAX_VALUE);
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
            ">", ">", "/>", "?>", "\"", "'", "=", "=\"", " ", " ", "\n", "/", "\u00e9", "<\u00e9", "-", "!", "[", "]", "name", "name", "name"};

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
            for (byte[] body : new byte[][]{xml.toString().getBytes(StandardCharsets.UTF_8), xml.toString().getBytes(StandardCharsets.UTF_16)}) {
                XmlStructure counted = count(body);
                assertTrue(counted.tags() >= built[0], () -> "tags: " + counted + " but built " + built[0] + ": " + xml);
                assertTrue(counted.attributes() >= built[1], () -> "attributes: " + counted + " but built " + built[1] + ": " + xml);
            }
        }
    }
}
