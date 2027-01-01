/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.utils;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class StringUtilitiesTest {

    // --- searchText ---

    @Test
    void searchText_plainText_isTakenLiterally() {
        assertEquals("a+b*c", StringUtilities.searchText("a+b*c"));
    }

    @Test
    void searchText_quotedText_dropsTheQuotes() {
        assertEquals("hello world", StringUtilities.searchText("\"hello world\""));
    }

    @Test
    void searchText_emptyOrLoneQuote_isAnEmptySearch() {
        assertEquals("", StringUtilities.searchText("\"\""));
        assertEquals("", StringUtilities.searchText("\""));
    }

    @Test
    void searchText_quoteOnOneSideOnly_isKept() {
        assertEquals("\"hello", StringUtilities.searchText("\"hello"));
    }

    // --- escapeRegexChars ---

    @Test
    void escapeRegexChars_noSpecialChars_returnsUnchanged() {
        assertEquals("hello", StringUtilities.escapeRegexChars("hello"));
    }

    @Test
    void escapeRegexChars_allSpecialChars_allEscaped() {
        String input = ".*+?()[]{}|^$\\";
        String result = StringUtilities.escapeRegexChars(input);
        // Each special char should be preceded by backslash
        for (char c : input.toCharArray()) {
            assertTrue(result.contains("\\" + c));
        }
    }

    // --- joinStrings ---

    @Test
    void joinStrings_withDelimiter_joinsCorrectly() {
        assertEquals("a,b,c", StringUtilities.joinStrings(",", "a", "b", "c"));
    }

    @Test
    void joinStrings_withNullValues_skipsNulls() {
        assertEquals("a,c", StringUtilities.joinStrings(",", "a", null, "c"));
    }

    @Test
    void joinStrings_withCollection_joinsCorrectly() {
        assertEquals("a-b-c", StringUtilities.joinStrings("-", List.of("a", "b", "c")));
    }

    @Test
    void joinStrings_withEmptyArray_returnsEmpty() {
        assertEquals("", StringUtilities.joinStrings(","));
    }

    // --- parseCommaSeparatedString ---

    @Test
    void parseCommaSeparatedString_standard_parsesCorrectly() {
        List<String> result = StringUtilities.parseCommaSeparatedString("a, b, c");
        assertEquals(List.of("a", "b", "c"), result);
    }

    @Test
    void parseCommaSeparatedString_noSpaces_parsesCorrectly() {
        List<String> result = StringUtilities.parseCommaSeparatedString("x,y,z");
        assertEquals(List.of("x", "y", "z"), result);
    }

    @Test
    void parseCommaSeparatedString_singleItem_returnsSingleElement() {
        List<String> result = StringUtilities.parseCommaSeparatedString("only");
        assertEquals(List.of("only"), result);
    }

    @Test
    void endSentence_addsAPeriodOnlyWhereNoneEndsTheText() {
        assertEquals("This file could not be read as a PDF.", StringUtilities.endSentence("This file could not be read as a PDF."));
        assertEquals("the file is too large.", StringUtilities.endSentence("the file is too large"));
        assertEquals("Really?", StringUtilities.endSentence("Really?  "));
        assertEquals("wait…", StringUtilities.endSentence("wait…"));
    }

    @Test
    void endSentence_closingMarks() {
        assertEquals("refused (HTTP 400).", StringUtilities.endSentence("refused (HTTP 400)"));
        assertEquals("see the log (it says why.)", StringUtilities.endSentence("see the log (it says why.)"));
        assertEquals("it said \"done.\"", StringUtilities.endSentence("it said \"done.\""));
        assertEquals("it said \"done\".", StringUtilities.endSentence("it said \"done\""));
    }

    @Test
    void endSentence_trailingColonBecomesThePeriod() {
        assertEquals("the reasons were.", StringUtilities.endSentence("the reasons were:"));
        assertEquals("a list.", StringUtilities.endSentence("a list, "));
    }

    @Test
    void endSentence_nothingToSay() {
        assertEquals(StringUtilities.UNKNOWN_REASON, StringUtilities.endSentence(null));
        assertEquals(StringUtilities.UNKNOWN_REASON, StringUtilities.endSentence(" "));
        assertEquals(StringUtilities.UNKNOWN_REASON, StringUtilities.endSentence(":"));
        assertEquals(StringUtilities.UNKNOWN_REASON, StringUtilities.endSentence("."));
    }
}
