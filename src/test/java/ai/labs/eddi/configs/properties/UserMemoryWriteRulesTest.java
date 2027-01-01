/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.properties;

import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The floor for user-memory writes from REST and MCP — each rule answers a
 * defect observed on a live instance.
 */
class UserMemoryWriteRulesTest {

    private static UserMemoryEntry entry(String key, Object value, String category, Visibility visibility, String agent, List<String> groups) {
        return new UserMemoryEntry(null, "user-1", key, value, category, visibility, agent, groups, null, false, 0, null, null);
    }

    @Test
    @DisplayName("a valid entry passes")
    void validEntry() {
        assertNull(UserMemoryWriteRules.validate(entry("lang", "German", "preference", Visibility.self, "agent-1", List.of())));
        assertNull(UserMemoryWriteRules.validate(entry("lang", "German", null, Visibility.global, null, List.of())));
        assertNull(UserMemoryWriteRules.validate(entry("plan", "ship", "context", Visibility.group, "agent-1", List.of("g1"))));
    }

    @Test
    @DisplayName("a missing visibility is a 400, not the NullPointerException (HTTP 500) it used to be")
    void visibilityRequired() {
        assertTrue(UserMemoryWriteRules.validate(entry("k", "v", "fact", null, "agent-1", List.of())).contains("visibility"));
    }

    @Test
    @DisplayName("self and group entries need an owning agent, group entries a group — otherwise no one can read them")
    void unreachableEntriesRejected() {
        assertTrue(UserMemoryWriteRules.validate(entry("k", "v", "fact", Visibility.self, null, List.of())).contains("sourceAgentId"));
        assertTrue(UserMemoryWriteRules.validate(entry("k", "v", "fact", Visibility.group, "agent-1", List.of())).contains("groupIds"));
    }

    @Test
    @DisplayName("unknown categories are rejected; the legacy ones stay accepted")
    void categories() {
        assertNotNull(UserMemoryWriteRules.validate(entry("k", "v", "weird", Visibility.global, null, List.of())));
        assertNull(UserMemoryWriteRules.validate(entry("k", "v", "legacy", Visibility.global, null, List.of())));
        assertNull(UserMemoryWriteRules.validate(entry("k", "v", "property", Visibility.global, null, List.of())));
    }

    @Test
    @DisplayName("key and value sizes are bounded — a 1 MB value used to be accepted and loaded into every conversation")
    void sizeLimits() {
        assertNotNull(UserMemoryWriteRules.validate(entry("k".repeat(256), "v", "fact", Visibility.global, null, List.of())));
        assertNotNull(UserMemoryWriteRules.validate(entry("k", "v".repeat(1_000_000), "fact", Visibility.global, null, List.of())));
        assertNotNull(UserMemoryWriteRules.validate(entry("k", Map.of("blob", "v".repeat(70_000)), "fact", Visibility.global, null, List.of())),
                "structured values are measured by their JSON size");
        assertNull(UserMemoryWriteRules.validate(entry("k", "v".repeat(5_000), "fact", Visibility.global, null, List.of())));
    }

    @Test
    @DisplayName("an absent category is stored as fact")
    void categoryDefault() {
        assertEquals("fact", UserMemoryWriteRules.withDefaults(entry("k", "v", null, Visibility.global, null, List.of())).category());
    }

    /**
     * The stores record the writer an entry names. A REST body binds through the
     * record's canonical constructor, so one that leaves the field out names no
     * writer at all and would be stored as written by no agent, which a reader that
     * requires peer verification trusts.
     */
    @Test
    @DisplayName("a body that names no writer is recorded as its agent's, one that names a writer keeps it")
    void writerDefault() {
        var unnamed = new UserMemoryEntry(null, "user-1", "k", "v", "fact", Visibility.global, "agent-1", List.of(), null, false, 0, null, null,
                null);
        assertEquals("agent-1", UserMemoryWriteRules.withDefaults(unnamed).lastWriterAgentId());
        var named = new UserMemoryEntry(null, "user-1", "k", "v", "fact", Visibility.global, "agent-1", List.of(), null, false, 0, null, null,
                "agent-2");
        assertEquals("agent-2", UserMemoryWriteRules.withDefaults(named).lastWriterAgentId());
    }

    @Test
    @DisplayName("withDefaults stores an edited contested or superseded entry as ACCEPTED, with or without a category")
    void withDefaultsClearsTheVerdict() {
        var contested = entry("k", "new value", "fact", Visibility.self, "a", List.of()).withAssessment(UserMemoryEntry.Assessment.CONTESTED,
                null);
        var normalized = UserMemoryWriteRules.withDefaults(contested);
        assertEquals(UserMemoryEntry.Assessment.ACCEPTED, normalized.assessment());
        assertFalse(normalized.conflicted());

        var superseded = entry("k", "v", null, Visibility.self, "a", List.of()).withAssessment(UserMemoryEntry.Assessment.SUPERSEDED, "x");
        var defaulted = UserMemoryWriteRules.withDefaults(superseded);
        assertEquals("fact", defaulted.category());
        assertEquals(UserMemoryEntry.Assessment.ACCEPTED, defaulted.assessment());
        assertNull(defaulted.supersededBy());
    }

    @Test
    @DisplayName("WP-5a.3: the categories shown to models and clients are unchanged; document is a server-only category")
    void documentCategoryIsServerOnly() {
        assertEquals(List.of("preference", "fact", "context", "legacy", "property"), UserMemoryWriteRules.CATEGORIES);
        assertFalse(UserMemoryWriteRules.CATEGORIES.contains("document"));
        assertTrue(UserMemoryWriteRules.SERVER_CATEGORIES.contains("document"));

        String refused = UserMemoryWriteRules.validate(entry("report", "v", "document", Visibility.global, null, List.of()));
        assertEquals("category must be one of " + UserMemoryWriteRules.CATEGORIES, refused);
        assertNull(UserMemoryWriteRules.validateServerWrite(entry("doc:0123456789abcdef", Map.of("name", "mine/x"), "document",
                Visibility.global, null, List.of())));
    }

    @Test
    @DisplayName("WP-5a.3: validate refuses every doc: key, whatever its case or padding; the server writer accepts it")
    void documentCardKeysAreRefused() {
        for (String key : List.of("doc:0123456789abcdef", "DOC:x", " doc:x", "Doc:")) {
            assertEquals(UserMemoryWriteRules.documentCardKeyRefusal(),
                    UserMemoryWriteRules.validate(entry(key, "v", "fact", Visibility.global, null, List.of())), key);
        }
        assertNull(UserMemoryWriteRules.validate(entry("document", "v", "fact", Visibility.global, null, List.of())), "only the prefix");
        assertNull(UserMemoryWriteRules.validate(entry("my_doc:x", "v", "fact", Visibility.global, null, List.of())));
        assertNull(UserMemoryWriteRules.validateServerWrite(entry("doc:0123456789abcdef", "v", "document", Visibility.self, "agent-1",
                List.of())));
        // The server path keeps every other rule.
        assertNotNull(UserMemoryWriteRules.validateServerWrite(entry("doc:x", "v", "document", Visibility.self, null, List.of())));
        assertNotNull(UserMemoryWriteRules.validateServerWrite(entry("doc:x", "v", "weird", Visibility.global, null, List.of())));
    }

    @Test
    @DisplayName("withDefaults clears sourceEntryIds, with or without a category: only Dream records provenance")
    void withDefaultsClearsSourceEntryIds() {
        var withCategory = entry("k", "v", "fact", Visibility.self, "a", List.of()).withSourceEntryIds(List.of("e1", "e2"));
        assertEquals(List.of(), UserMemoryWriteRules.withDefaults(withCategory).sourceEntryIds());

        var withoutCategory = entry("k", "v", null, Visibility.self, "a", List.of()).withSourceEntryIds(List.of("e1"));
        assertEquals(List.of(), UserMemoryWriteRules.withDefaults(withoutCategory).sourceEntryIds());
    }
}
