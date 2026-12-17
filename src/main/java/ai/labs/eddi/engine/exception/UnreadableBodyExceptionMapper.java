/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.exception;

import ai.labs.eddi.engine.org.OrgNeutral;
import com.fasterxml.jackson.core.JsonProcessingException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;
import tools.jackson.core.JacksonException;

/**
 * Gives an unreadable JSON request body a message.
 * <p>
 * The framework's JSON reader wraps syntax errors and parser-limit violations
 * (a document nested thousands of levels deep, say) in a bare
 * {@code WebApplicationException(cause, 400)} — no entity, so the client got
 * {@code 400} with {@code content-length: 0}. Exactly those are answered with
 * the shared JSON error body ({@link JsonBodyErrors}).
 * <p>
 * Every other {@code WebApplicationException} that reaches this mapper (the
 * more specific {@link ClientErrorExceptionMapper} and
 * {@link ParameterConversionExceptionMapper} take theirs first) is answered
 * with its own response, unchanged — which is what the framework does without a
 * mapper.
 */
@Provider
@OrgNeutral("maps an exception to an HTTP response; reads no org data")
public class UnreadableBodyExceptionMapper implements ExceptionMapper<WebApplicationException> {
    @Context
    UriInfo uriInfo;

    @Override
    public Response toResponse(WebApplicationException exception) {
        Response original = exception.getResponse();
        if (original != null && original.getStatus() == Response.Status.BAD_REQUEST.getStatusCode() && !original.hasEntity()) {
            // Since Quarkus 4 the REST reader is Jackson 3, so the cause is a
            // tools.jackson exception; the Jackson 2 branch stays for EDDI's own
            // readers, which are still Jackson 2.
            if (exception.getCause() instanceof JacksonException cause) {
                return ErrorResponses.badRequest(Jackson3BodyErrors.describe(cause), uriInfo);
            }
            if (exception.getCause() instanceof JsonProcessingException cause) {
                return ErrorResponses.badRequest(JsonBodyErrors.describe(cause), uriInfo);
            }
        }
        return original;
    }
}
