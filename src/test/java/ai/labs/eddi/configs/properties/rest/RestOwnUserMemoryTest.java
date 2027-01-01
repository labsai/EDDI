/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.properties.rest;

import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import jakarta.ws.rs.NotAuthorizedException;
import jakarta.ws.rs.core.Response;
import io.quarkus.security.identity.SecurityIdentity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.security.Principal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * The principal-addressed memory routes act on the caller's own id and nothing
 * else, including an id that cannot be a URL path segment.
 */
class RestOwnUserMemoryTest {

    private static final String BACKSLASH_PRINCIPAL = "DOMAIN\\user";

    private RestUserMemoryStore delegate;
    private SecurityIdentity identity;
    private RestOwnUserMemory rest;

    @BeforeEach
    void setUp() {
        delegate = mock(RestUserMemoryStore.class);
        identity = mock(SecurityIdentity.class);
        rest = new RestOwnUserMemory(delegate, identity);
    }

    private void signedInAs(String name) {
        Principal principal = () -> name;
        when(identity.isAnonymous()).thenReturn(false);
        when(identity.getPrincipal()).thenReturn(principal);
    }

    @Test
    @DisplayName("list and forget-all use the caller's principal, backslash included")
    void usesThePrincipal() {
        signedInAs(BACKSLASH_PRINCIPAL);
        List<UserMemoryEntry> entries = List.of();
        when(delegate.getAllMemories(BACKSLASH_PRINCIPAL)).thenReturn(entries);
        Response noContent = Response.noContent().build();
        when(delegate.deleteAllForUser(BACKSLASH_PRINCIPAL)).thenReturn(noContent);

        assertSame(entries, rest.getOwnMemories());
        assertSame(noContent, rest.deleteAllOwnMemories());
    }

    @Test
    @DisplayName("an anonymous caller has no memories of their own: 401, the store is not touched")
    void anonymousIsRefused() {
        when(identity.isAnonymous()).thenReturn(true);

        assertThrows(NotAuthorizedException.class, () -> rest.getOwnMemories());
        assertThrows(NotAuthorizedException.class, () -> rest.deleteAllOwnMemories());
        verifyNoInteractions(delegate);
    }
}
