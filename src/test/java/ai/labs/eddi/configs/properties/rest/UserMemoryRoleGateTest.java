/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.properties.rest;

import ai.labs.eddi.configs.properties.IRestOwnUserMemory;
import ai.labs.eddi.configs.properties.IRestUserMemoryStore;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.engine.api.IRestAgentEngine;
import ai.labs.eddi.engine.security.GroupMemoryAccessGuard;
import ai.labs.eddi.engine.security.OwnershipValidator;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.annotation.security.RolesAllowed;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Workforce offers "My memory" to everyone who can hold a conversation, so the
 * memory routes admit those roles. What keeps one person's memories from
 * another is the ownership check, not the role list.
 */
class UserMemoryRoleGateTest {

    private static Set<String> rolesOf(Class<?> type) {
        return Set.of(type.getAnnotation(RolesAllowed.class).value());
    }

    @Test
    @DisplayName("every role that can hold a conversation may reach its own memory, by id and by principal")
    void conversationRolesAreAdmitted() {
        Set<String> conversing = rolesOf(IRestAgentEngine.class);

        assertEquals(conversing, rolesOf(IRestUserMemoryStore.class));
        assertEquals(conversing, rolesOf(IRestOwnUserMemory.class));
    }

    @Test
    @DisplayName("an editor who is admitted still cannot read or delete another user's memories")
    void editorIsOwnerChecked() {
        IUserMemoryStore store = mock(IUserMemoryStore.class);
        SecurityIdentity identity = mock(SecurityIdentity.class);
        when(identity.isAnonymous()).thenReturn(false);
        when(identity.getPrincipal()).thenReturn(() -> "editor");
        when(identity.hasRole("eddi-editor")).thenReturn(true);
        var rest = new RestUserMemoryStore(store, identity, new OwnershipValidator(true), mock(GroupMemoryAccessGuard.class));

        assertThrows(ForbiddenException.class, () -> rest.getAllMemories("someone-else"));
        assertThrows(ForbiddenException.class, () -> rest.searchMemories("someone-else", "x"));
        assertThrows(ForbiddenException.class, () -> rest.deleteAllForUser("someone-else"));
        verifyNoInteractions(store);
    }
}
