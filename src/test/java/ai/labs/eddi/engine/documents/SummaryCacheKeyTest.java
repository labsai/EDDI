/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code SUMMARY} cache key, exactly as the plan fixes it (P15, WP 3.3).
 */
@DisplayName("SummaryCacheKey")
class SummaryCacheKeyTest {

    private static final String SPLIT = "0123456789abcdef";
    private static final String INSTRUCTION = "Summarize 'Risks' (pages 12-19) of report.pdf in at most 200 words.";

    @Test
    @DisplayName("sum:<splitHash>:<pages>:<instrHash>:member:<agentId>@<version>:<model>")
    void memberKey_format() {
        var key = SummaryCacheKey.forMember(SPLIT, "12-19", INSTRUCTION, "agent1", 3, "openai/gpt-4o");

        assertEquals("sum:" + SPLIT + ":12-19:" + SummaryCacheKey.instructionHash(INSTRUCTION) + ":member:agent1@3:openai/gpt-4o", key.unitId());
        assertTrue(SummaryCacheKey.instructionHash(INSTRUCTION).matches("[0-9a-f]{16}"));
    }

    @Test
    @DisplayName("the instruction hash is the first 16 hex characters of its SHA-256")
    void instructionHash_isSha256Prefix() {
        // SHA-256("abc") =
        // ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad
        assertEquals("ba7816bf8f01cfea", SummaryCacheKey.instructionHash("abc"));
    }

    @Test
    @DisplayName("a member's and the service's entries never share a key")
    void memberAndService_neverShare() {
        var member = SummaryCacheKey.forMember(SPLIT, "1-4", INSTRUCTION, "x", 1, "m/n");
        var service = SummaryCacheKey.forService(SPLIT, "1-4", INSTRUCTION, "x@1", "m/n");
        assertNotEquals(member.unitId(), service.unitId());
        assertTrue(service.unitId().contains(":service:x@1:"), service.unitId());
    }

    @Test
    @DisplayName("every component changes the key: agent, version, instruction, model, split, pages")
    void everyComponent_matters() {
        var keys = Set.of(SummaryCacheKey.forMember(SPLIT, "1-4", INSTRUCTION, "a", 1, "m/n").unitId(),
                SummaryCacheKey.forMember(SPLIT, "1-4", INSTRUCTION, "b", 1, "m/n").unitId(),
                SummaryCacheKey.forMember(SPLIT, "1-4", INSTRUCTION, "a", 2, "m/n").unitId(),
                SummaryCacheKey.forMember(SPLIT, "1-4", INSTRUCTION + " ", "a", 1, "m/n").unitId(),
                SummaryCacheKey.forMember(SPLIT, "1-4", INSTRUCTION, "a", 1, "m/o").unitId(),
                SummaryCacheKey.forMember("fedcba9876543210", "1-4", INSTRUCTION, "a", 1, "m/n").unitId(),
                SummaryCacheKey.forMember(SPLIT, "1-5", INSTRUCTION, "a", 1, "m/n").unitId());
        assertEquals(7, keys.size());
    }

    @Test
    @DisplayName("a colon in a component is encoded, so two inputs never give one key")
    void colons_areEncoded() {
        var a = SummaryCacheKey.forMember(SPLIT, "1-4", INSTRUCTION, "x", 1, "ollama/llama3:8b");
        var b = SummaryCacheKey.forMember(SPLIT, "1-4", INSTRUCTION, "x:1", 1, "ollama/llama3");

        assertTrue(a.unitId().endsWith(":ollama/llama3%3A8b"), a.unitId());
        assertTrue(b.unitId().contains(":member:x%3A1@1:"), b.unitId());
        assertEquals(7, a.unitId().split(":", -1).length, "sum, split, pages, instr, member, id@version, model: " + a.unitId());
        assertNotEquals(a.unitId(), b.unitId());
        assertEquals("100%25", SummaryCacheKey.encode("100%"));
    }

    @Test
    @DisplayName("no component may be missing")
    void nullComponents_refused() {
        assertThrows(NullPointerException.class, () -> SummaryCacheKey.forMember(null, "1-4", INSTRUCTION, "a", 1, "m"));
        assertThrows(NullPointerException.class, () -> SummaryCacheKey.forMember(SPLIT, "1-4", null, "a", 1, "m"));
        assertThrows(NullPointerException.class, () -> SummaryCacheKey.forMember(SPLIT, "1-4", INSTRUCTION, "a", 1, null));
    }
}
