/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.gdpr;

import ai.labs.eddi.engine.audit.rest.AdminActionSubject;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * The body-addressed GDPR routes reach the same service calls as the path
 * routes, with the id exactly as stored — the point of them is an id (here an
 * AD-style with a backslash) that cannot be a URL path segment.
 */
class RestGdprSubjectAdminTest {

    private static final String BACKSLASH_ID = "DOMAIN\\user";

    private GdprComplianceService service;
    private RestGdprSubjectAdmin rest;

    @BeforeEach
    void setUp() {
        service = mock(GdprComplianceService.class);
        rest = new RestGdprSubjectAdmin(new RestGdprAdmin(service));
        rest.auditSubject = new AdminActionSubject();
    }

    @Test
    void statesTheSubjectToTheAuditFilter() {
        rest.isProcessingRestricted(new GdprSubjectRequest(BACKSLASH_ID));

        assertEquals(BACKSLASH_ID, rest.auditSubject.get());
    }

    @Test
    @DisplayName("erase hands the exact id to the cascade and answers 200 when it was complete")
    void erase() {
        var result = mock(GdprDeletionResult.class);
        when(result.complete()).thenReturn(true);
        when(service.deleteUserData(BACKSLASH_ID)).thenReturn(result);

        Response response = rest.eraseUserData(new GdprSubjectRequest(BACKSLASH_ID));

        assertEquals(200, response.getStatus());
        assertSame(result, response.getEntity());
    }

    @Test
    @DisplayName("restrict, unrestrict and the status check address the exact id")
    void restriction() {
        when(service.isProcessingRestricted(BACKSLASH_ID)).thenReturn(true);

        rest.restrictProcessing(new GdprSubjectRequest(BACKSLASH_ID));
        rest.unrestrictProcessing(new GdprSubjectRequest(BACKSLASH_ID));

        assertTrue(rest.isProcessingRestricted(new GdprSubjectRequest(BACKSLASH_ID)));
        verify(service).restrictProcessing(BACKSLASH_ID);
        verify(service).unrestrictProcessing(BACKSLASH_ID);
    }

    @Test
    @DisplayName("a missing body, a blank id and a reserved principal are refused before the service is touched")
    void refusals() {
        assertThrows(BadRequestException.class, () -> rest.eraseUserData(null));
        assertThrows(BadRequestException.class, () -> rest.exportUserData(new GdprSubjectRequest("  ")));
        assertThrows(BadRequestException.class, () -> rest.restrictProcessing(new GdprSubjectRequest(null)));
        assertThrows(BadRequestException.class, () -> rest.eraseUserData(new GdprSubjectRequest("__service__")));
        verifyNoInteractions(service);
    }

    @Test
    @DisplayName("every route is admin-only, a POST, and lives under a root no user id can collide with")
    void routesAreAdminOnlyAndDistinct() {
        assertEquals("/admin/gdpr-subject", IRestGdprSubjectAdmin.class.getAnnotation(Path.class).value());
        assertArrayEquals(new String[]{"eddi-admin"}, IRestGdprSubjectAdmin.class.getAnnotation(RolesAllowed.class).value());
        Set<String> paths = new HashSet<>();
        for (Method m : IRestGdprSubjectAdmin.class.getDeclaredMethods()) {
            assertNotNull(m.getAnnotation(POST.class), m.getName());
            assertTrue(paths.add(m.getAnnotation(Path.class).value()), "duplicate route on " + m.getName());
        }
        assertEquals(5, paths.size());
    }
}
