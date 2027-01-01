/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.rest;

import ai.labs.eddi.engine.org.OrgNeutral;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.ext.Provider;

/**
 * Marks every {@code /documentlibrary} response — metadata, the uniform 404 and
 * every error included — as {@code Cache-Control: private, no-store}, so a
 * browser keeps no copy of one user's library to show after another signs in on
 * the same device. A response that already carries its own directive (a content
 * download sets the same one) is left alone.
 *
 * @since 6.8.0
 */
@Provider
@OrgNeutral("sets a cache header from the request path; reads no org data")
public class LibraryCacheControlFilter implements ContainerResponseFilter {

    static final String PATH = "documentlibrary";
    static final String DIRECTIVE = "private, no-store";

    @Override
    public void filter(ContainerRequestContext request, ContainerResponseContext response) {
        String path = request.getUriInfo() != null ? request.getUriInfo().getPath() : null;
        if (path == null) {
            return;
        }
        String trimmed = path.startsWith("/") ? path.substring(1) : path;
        if ((trimmed.equals(PATH) || trimmed.startsWith(PATH + "/")) && !response.getHeaders().containsKey(HttpHeaders.CACHE_CONTROL)) {
            response.getHeaders().putSingle(HttpHeaders.CACHE_CONTROL, DIRECTIVE);
        }
    }
}