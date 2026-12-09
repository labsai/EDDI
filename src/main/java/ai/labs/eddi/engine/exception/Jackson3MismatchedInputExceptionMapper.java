/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.exception;

import jakarta.annotation.Priority;
import ai.labs.eddi.engine.org.OrgNeutral;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;
import tools.jackson.databind.exc.MismatchedInputException;

/**
 * {@link MismatchedJsonInputExceptionMapper} for the REST layer's own reader.
 * Since Quarkus 4 that reader is Jackson 3, and a well-formed body with a
 * wrong-shaped value fails with Jackson 3's {@code MismatchedInputException},
 * which the Jackson 2 mapper cannot match. Without this the framework's
 * built-in mapper answers, in production with an empty 400.
 */
@Provider
@Priority(Priorities.USER - 100)
@OrgNeutral("maps an exception to an HTTP response; reads no org data")
public class Jackson3MismatchedInputExceptionMapper implements ExceptionMapper<MismatchedInputException> {
    @Context
    UriInfo uriInfo;

    @Override
    public Response toResponse(MismatchedInputException exception) {
        return ErrorResponses.badRequest(Jackson3BodyErrors.describe(exception), uriInfo);
    }
}
