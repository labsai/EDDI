/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mail;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.Random;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Outlook's header block flattened into one paragraph: the scan decides what
 * the regular expression it replaced decided.
 */
@DisplayName("QuoteStripper: Outlook header block")
class QuoteStripperHeaderBlockTest {

    private static final String NO_BREAK_SPACE = Character.toString(0x00A0);
    private static final String ACUTE_ACCENT = Character.toString(0x0301);
    /** Reads as an "s" when case is ignored. */
    private static final String LONG_S = Character.toString(0x017F);
    private static final String EMOJI = Character.toString(0x1F600);

    /** The expression the scan replaced. The reference for what it must decide. */
    private static final Pattern REFERENCE = Pattern.compile(
            "^\\s*(from|von|de)\\s*:.{1,400}?\\b(sent|date|gesendet|datum|envoy[ée])\\s*:.{1,400}?\\b(to|an|[àa])\\s*:.{1,400}?\\b(subject|betreff|objet)\\s*:.*",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.DOTALL);

    @ParameterizedTest
    @ValueSource(strings = {
            "From: Alice Example <alice@example.com> Sent: Monday, 12 December 2026 09:15 To: Bob <bob@example.com> Subject: Invoice 42 Hello Bob,",
            "From: Alice <a@example.com> Date: Monday, 12 December 2026 at 09:15 To: Bob <b@example.com> Cc: Carol <c@example.com> Subject: RE: Plan",
            "Von: Alice <a@example.com> Gesendet: Montag, 12. Dezember 2026 09:15 An: Bob <b@example.com> Betreff: AW: Rechnung",
            "Von: Alice <a@example.com> Datum: Montag, 12. Dezember 2026 um 09:15 An: Bob <b@example.com> Betreff: Rechnung",
            "  FROM : a@example.com SENT : today TO : b@example.com SUBJECT : x",
            "De : Alice <a@example.com> Envoyé : lundi 12 décembre 2026 09:15 A : Bob <b@example.com> Objet : Facture",
            "De: Alice Envoye: lundi A: Bob Objet: Facture"})
    @DisplayName("a real header block is recognised")
    void recognised(String text) {
        assertTrue(REFERENCE.matcher(text).matches());
        assertTrue(QuoteStripper.isHeaderBlock(text));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "From: Vienna Date: 12 December To: Berlin",
            "From: Vienna To: Berlin Date: 12 December Subject: a trip",
            "Hello. From: a Sent: b To: c Subject: d",
            "From: a Resent: b To: c Subject: d",
            "From:Sent: b To: c Subject: d",
            "From a Sent: b To: c Subject: d",
            // A French "À" after a blank has no word boundary before it for this JVM's
            // regular expressions, so this block was never recognised in HTML.
            "De : Alice Envoyé : lundi À : Bob Objet : Facture"})
    @DisplayName("anything else is not")
    void notRecognised(String text) {
        assertFalse(REFERENCE.matcher(text).matches());
        assertFalse(QuoteStripper.isHeaderBlock(text));
    }

    @Test
    @DisplayName("a label may be 400 characters after the one before it, not 401, and not right behind it")
    void gaps() {
        for (int gap : new int[]{0, 1, 2, 399, 400, 401}) {
            // An emoji is one character here and two in a Java string.
            for (String filler : new String[]{".", EMOJI}) {
                String far = filler.repeat(gap);
                for (String text : new String[]{"From:" + far + "Sent: b To: c Subject: d", "From: a Sent:" + far + "To: c Subject: d",
                        "From: a Sent: b To:" + far + "Subject: d"}) {
                    assertEquals(gap >= 1 && gap <= 400, REFERENCE.matcher(text).matches(), "reference, gap " + gap);
                    assertEquals(gap >= 1 && gap <= 400, QuoteStripper.isHeaderBlock(text), "scan, gap " + gap);
                }
            }
        }
    }

    @Test
    @DisplayName("agrees with the expression on 60,000 generated texts")
    void agrees() {
        String[] pieces = {"From:", "from :", "Von:", "De :", "Sent:", "sent  :", "Date:", "Gesendet:", "Datum:", "Envoyé:", "Envoye :", "ENVOYÉ:",
                "To:", "to :", "An:", "À:", "à :", "A:", "a", "Subject:", "subject :", "Betreff:", "Objet :", ":", " ", " ", " ", "x", "é", "_", "1",
                ".",
                "\n", "sent", "to", "Resent:", NO_BREAK_SPACE, "e" + ACUTE_ACCENT, EMOJI, LONG_S + "ent:", LONG_S + "ubject:"};
        int[] fillers = {1, 5, 100, 197, 198, 199, 200, 396, 397, 398, 399, 400, 401, 402};
        Random random = new Random(20261222);
        int matches = 0;
        for (int i = 0; i < 60_000; i++) {
            StringBuilder text = new StringBuilder(random.nextInt(8) == 0 ? "" : pieces[random.nextInt(4)]);
            int length = 3 + random.nextInt(14);
            for (int j = 0; j < length; j++) {
                if (random.nextInt(9) == 0) {
                    text.append((random.nextBoolean() ? "." : " ").repeat(fillers[random.nextInt(fillers.length)]));
                } else {
                    text.append(pieces[random.nextInt(pieces.length)]);
                }
            }
            String value = text.toString();
            boolean expected = REFERENCE.matcher(value).matches();
            matches += expected ? 1 : 0;
            assertEquals(expected, QuoteStripper.isHeaderBlock(value), () -> "differs for: " + value);
        }
        assertTrue(matches > 1_000 && matches < 59_000, "both outcomes are covered, matched " + matches);
    }

    @Test
    @DisplayName("agrees on texts built like a header block, with labels repeated around the 400-character limit")
    void agreesOnNearMisses() {
        String[][] stages = {{"From:", "Von:", "De :"}, {"Sent:", "Datum:", "Envoyé :"}, {"To:", "An:", "xÀ:"}, {"Subject:", "Betreff:", "Objet :"}};
        Random random = new Random(4711);
        int matches = 0;
        for (int i = 0; i < 40_000; i++) {
            StringBuilder text = new StringBuilder();
            for (int stage = 0; stage < 4; stage++) {
                int copies = 1 + random.nextInt(3);
                for (int copy = 0; copy < copies; copy++) {
                    text.append(stages[stage][random.nextInt(3)]);
                    text.append(".".repeat(random.nextInt(3) == 0 ? 390 + random.nextInt(20) : random.nextInt(210)));
                    if (random.nextInt(6) == 0) {
                        text.append(stages[random.nextInt(4)][random.nextInt(3)]);
                    }
                }
            }
            String value = text.toString();
            boolean expected = REFERENCE.matcher(value).matches();
            matches += expected ? 1 : 0;
            assertEquals(expected, QuoteStripper.isHeaderBlock(value), () -> "differs for: " + value);
        }
        assertTrue(matches > 4_000 && matches < 36_000, "both outcomes are covered, matched " + matches);
    }

    @Test
    @DisplayName("nested blocks around many nodes without text are not walked once for each block")
    void nestedBlocksWithoutText() {
        String html = "<p>Hello</p>" + "<div>".repeat(500) + "From: x" + "<!---->".repeat(800_000);

        QuoteStripper.Result result = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> QuoteStripper.stripHtml(html));

        assertFalse(result.removed());
    }

    @Test
    @DisplayName("paragraphs of repeated labels without a Subject are read in one pass")
    void repeatedLabels() {
        // Within the size the search looks at (4,000 characters), and well within its
        // budget for one document.
        String paragraph = "From: " + "Sent: ".repeat(66) + "To: ".repeat(133) + "x";
        String html = "<html><body><p>Hello</p>" + ("<p>" + paragraph + "</p>").repeat(800) + "</body></html>";

        QuoteStripper.Result result = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> QuoteStripper.stripHtml(html));

        assertFalse(result.removed());
    }
}
