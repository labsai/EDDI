/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.feed;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TdmRepTest {

    private static List<TdmRep.Rule> rules(String json) {
        return TdmRep.parse(json.getBytes(StandardCharsets.UTF_8));
    }

    private static TdmReservation at(String location, String path) {
        return TdmRep.lookup(rules("[{\"location\":\"" + location + "\",\"tdm-reservation\":1}]"), path);
    }

    @Test
    @DisplayName("prefix, wildcard, end anchor and percent-encoding")
    void matching() {
        assertEquals(TdmReservation.RESERVED, at("/", "/a/b"));
        assertEquals(TdmReservation.RESERVED, at("/", ""));
        assertEquals(TdmReservation.RESERVED, at("/news/", "/news/feed.xml"));
        assertEquals(TdmReservation.UNKNOWN, at("/News/", "/news/feed.xml"));
        assertEquals(TdmReservation.RESERVED, at("/a/*/c", "/a/x/y/c/d"));
        assertEquals(TdmReservation.RESERVED, at("/a/*.jpg$", "/a/p.jpg"));
        assertEquals(TdmReservation.UNKNOWN, at("/a/*.jpg$", "/a/p.jpg.txt"));
        assertEquals(TdmReservation.RESERVED, at("/exact$", "/exact"));
        assertEquals(TdmReservation.UNKNOWN, at("/exact$", "/exact/more"));
        assertEquals(TdmReservation.UNKNOWN, at("/ab*ab$", "/ab"));
        assertEquals(TdmReservation.RESERVED, at("/x/%7euser", "/x/~user"));
        assertEquals(TdmReservation.RESERVED, at("/foo-%24", "/foo-$"));
        assertEquals(TdmReservation.UNKNOWN, at("/a%2Fb", "/a/b"));
    }

    @Test
    @DisplayName("the first matching rule in file order wins, not the longest")
    void firstWins() {
        List<TdmRep.Rule> rules = rules("[{\"location\":\"/\",\"tdm-reservation\":0},{\"location\":\"/news/\",\"tdm-reservation\":1}]");

        assertEquals(TdmReservation.NOT_RESERVED, TdmRep.lookup(rules, "/news/a"));
    }

    @Test
    @DisplayName("anything but 0 or 1 is unset, and so is a file that is not an array of rules")
    void unset() {
        for (String json : List.of("[{\"location\":\"/\",\"tdm-reservation\":2}]", "[{\"location\":\"/\"}]",
                "[{\"location\":\"/\",\"tdm-reservation\":true}]", "[{\"tdm-reservation\":1}]", "{\"location\":\"/\"}", "[1,2]",
                "not json", "")) {
            assertEquals(TdmReservation.UNKNOWN, TdmRep.lookup(rules(json), "/a"), json);
        }
        assertEquals(TdmReservation.RESERVED, TdmRep.value(" 1 "));
        assertEquals(TdmReservation.UNKNOWN, TdmRep.value("yes"));
        assertEquals(TdmReservation.UNKNOWN, TdmRep.value(null));
    }
}
