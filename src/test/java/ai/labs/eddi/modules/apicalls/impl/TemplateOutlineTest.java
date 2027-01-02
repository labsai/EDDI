/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TemplateOutlineTest {

    private static String text(String template) {
        return TemplateOutline.of(template).text().replace(TemplateOutline.VALUE, '#');
    }

    @Test
    @DisplayName("text and references stay, expressions become one value, comments and tags go")
    void text() {
        assertEquals("{\"a\":1,\"k\":\"${vault:a.b}\"}", text("{\"a\":1,\"k\":\"${vault:a.b}\"}"));
        assertEquals("/v1/#/${vars:x}", text("/v1/{properties.x ?: 'a}'}/${vars:x}"));
        assertEquals("ab", text("a{! ${vault:k} !}b"));
        assertEquals("a{x}b", text("a{|{x}|}b"));
        assertEquals("{x}", text("\\{x}"));
        assertEquals("$#", text("${properties.x}"));
        assertEquals("a {open", text("a {open"));
    }

    @Test
    @DisplayName("sections are marked, all their branches kept")
    void sections() {
        var outline = TemplateOutline.of("{#if a}${vault:x}{#else}y{/if}");
        assertEquals("${vault:x}y", outline.text());
        assertTrue(outline.sections());
        assertFalse(TemplateOutline.of("{a}").sections());
    }

    @Test
    @DisplayName("only a '?' an expression may write counts as a possible query")
    void query() {
        assertFalse(TemplateOutline.of("{a ?: 'b'}").mayAddQuery());
        assertTrue(TemplateOutline.of("{a ?: '?b=c'}").mayAddQuery());
    }
}
