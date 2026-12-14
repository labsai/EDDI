/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.properties.model;

import ai.labs.eddi.configs.properties.UserMemoryWriteRules;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry.Assessment;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link UserMemoryEntry#origin()}. */
@DisplayName("UserMemoryEntry — origin")
class UserMemoryEntryOriginTest {

    private static UserMemoryEntry entry(String origin) {
        return new UserMemoryEntry("id-1", "user-1", "payee", "ACME Ltd", "fact", Visibility.global, "agent-1", List.of(), "conv-1", false, 0,
                Instant.EPOCH, Instant.EPOCH).withOrigin(origin);
    }

    @Test
    @DisplayName("any recorded origin is tainted, one this version does not know included; blank is none")
    void anyOriginIsTainted() {
        assertTrue(entry("email").isTainted());
        assertTrue(entry("something-later").isTainted(), "an unreadable origin fails closed");
        assertFalse(entry(null).isTainted());
        assertNull(entry("  ").origin());
    }

    @Test
    @DisplayName("a metadata change keeps the origin")
    void metadataChangesKeepTheOrigin() {
        assertEquals("email", entry("email").withAssessment(Assessment.CONTESTED, null).origin());
        assertEquals("email", entry("email").withSourceEntryIds(List.of("a")).origin());
        assertEquals("email", entry("email").asStatement().origin());
    }

    @Test
    @DisplayName("a value derived from several entries is tainted when any of them is")
    void derivedValuesInheritTheTaint() {
        assertEquals("email", UserMemoryEntry.originOf(Arrays.asList(entry(null), null, entry("email"))));
        assertNull(UserMemoryEntry.originOf(List.of(entry(null), entry(null))));
        assertNull(UserMemoryEntry.originOf(null));
    }

    @Test
    @DisplayName("the REST defaults keep a stated origin")
    void restDefaultsKeepTheOrigin() {
        var noCategory = new UserMemoryEntry("id-1", "user-1", "payee", "ACME Ltd", null, Visibility.global, "agent-1", List.of(), null, false,
                0, null, null).withOrigin("email");
        assertEquals("email", UserMemoryWriteRules.withDefaults(noCategory).origin());
    }

    @Test
    @DisplayName("on the wire: origin is a field, isTainted is not")
    void wireForm() throws Exception {
        var mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        String json = mapper.writeValueAsString(entry("email"));
        assertTrue(json.contains("\"origin\":\"email\""), json);
        assertFalse(json.contains("tainted"), json);
        assertEquals("email", mapper.readValue(json, UserMemoryEntry.class).origin());
    }
}
