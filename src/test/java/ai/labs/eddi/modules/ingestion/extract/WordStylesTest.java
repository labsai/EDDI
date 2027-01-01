/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("WordStyles: what a style inherits")
class WordStylesTest {

    /** A character style: the index of the one it is based on, -1 for none. */
    private record Declared(int basedOn, Boolean vanish, Integer size) {
    }

    private static WordStyles read(List<Declared> styles) {
        var xml = new StringBuilder("<w:styles xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">");
        for (int i = 0; i < styles.size(); i++) {
            Declared style = styles.get(i);
            xml.append("<w:style w:type=\"character\" w:styleId=\"s").append(i).append("\">");
            if (style.basedOn() >= 0) {
                xml.append("<w:basedOn w:val=\"s").append(style.basedOn()).append("\"/>");
            }
            xml.append("<w:rPr>");
            if (style.vanish() != null) {
                xml.append("<w:vanish w:val=\"").append(style.vanish() ? 1 : 0).append("\"/>");
            }
            if (style.size() != null) {
                xml.append("<w:sz w:val=\"").append(style.size()).append("\"/>");
            }
            xml.append("</w:rPr></w:style>");
        }
        return WordStyles.read(xml.append("</w:styles>").toString().getBytes(StandardCharsets.UTF_8),
                ExtractionDeadline.after(Duration.ofMinutes(1), "file"));
    }

    @Test
    @DisplayName("a long chain is resolved once, not once for each of its styles")
    void longChain() {
        List<Declared> chain = new ArrayList<>();
        chain.add(new Declared(-1, true, 20));
        for (int i = 1; i < 60_000; i++) {
            chain.add(new Declared(i - 1, null, null));
        }
        WordStyles styles = read(chain);

        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            for (int i = 0; i < chain.size(); i++) {
                assertTrue(styles.hides(null, "s" + i, null));
                assertEquals(20, styles.size(null, "s" + i, null));
            }
        });
    }

    @Test
    @DisplayName("chains, forks and loops say the same as following each style's own chain, in whatever order they are asked")
    void sameAsWalkingEachChain() {
        Random random = new Random(42);
        for (int round = 0; round < 2_000; round++) {
            int count = 1 + random.nextInt(7);
            List<Declared> declared = new ArrayList<>();
            List<Integer> order = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                declared.add(new Declared(random.nextInt(count + 2) - 1, random.nextInt(3) == 0 ? random.nextBoolean() : null,
                        random.nextInt(3) == 0 ? 10 + random.nextInt(9) : null));
                order.add(i);
            }
            Collections.shuffle(order, random);
            WordStyles styles = read(declared);
            for (int i : order) {
                Declared expected = walked(declared, i);
                assertEquals(Boolean.TRUE.equals(expected.vanish()), styles.hides(null, "s" + i, null), i + " of " + declared);
                assertEquals(expected.size(), styles.size(null, "s" + i, null), i + " of " + declared);
            }
        }
    }

    private static Declared walked(List<Declared> styles, int from) {
        Boolean vanish = null;
        Integer size = null;
        Set<Integer> seen = new HashSet<>();
        for (int at = from; at >= 0 && at < styles.size() && seen.add(at); at = styles.get(at).basedOn()) {
            vanish = vanish == null ? styles.get(at).vanish() : vanish;
            size = size == null ? styles.get(at).size() : size;
        }
        return new Declared(-1, vanish, size);
    }
}
