/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.rest;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("LibraryCacheControlFilter")
class LibraryCacheControlFilterTest {

    private final LibraryCacheControlFilter filter = new LibraryCacheControlFilter();

    private static MultivaluedHashMap<String, Object> run(LibraryCacheControlFilter filter, String path, String existing) {
        var request = mock(ContainerRequestContext.class);
        var uri = mock(UriInfo.class);
        when(uri.getPath()).thenReturn(path);
        when(request.getUriInfo()).thenReturn(uri);
        var headers = new MultivaluedHashMap<String, Object>();
        if (existing != null) {
            headers.putSingle("Cache-Control", existing);
        }
        var response = mock(ContainerResponseContext.class);
        when(response.getHeaders()).thenReturn(headers);
        filter.filter(request, response);
        return headers;
    }

    @Test
    @DisplayName("library responses, with or without a leading slash, are private and not stored")
    void libraryPaths_noStore() {
        assertEquals("private, no-store", run(filter, "/documentlibrary/documents", null).getFirst("Cache-Control"));
        assertEquals("private, no-store", run(filter, "documentlibrary/documents/abc", null).getFirst("Cache-Control"));
    }

    @Test
    @DisplayName("another path is left alone, and so is a directive already set")
    void otherPaths_untouched() {
        assertFalse(run(filter, "/agents", null).containsKey("Cache-Control"));
        assertFalse(run(filter, "/documentlibrary-other", null).containsKey("Cache-Control"));
        assertEquals("private, no-store", run(filter, "/documentlibrary/documents/a/content", "private, no-store").getFirst("Cache-Control"));
        assertEquals("max-age=5", run(filter, "/documentlibrary/documents", "max-age=5").getFirst("Cache-Control"));
    }
}