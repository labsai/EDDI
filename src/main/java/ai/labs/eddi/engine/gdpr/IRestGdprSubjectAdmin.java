/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.gdpr;

import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

/**
 * The GDPR operations of {@link IRestGdprAdmin} with the data subject in the
 * request <em>body</em> instead of the path.
 * <p>
 * A user id that contains a backslash (an AD-style domain-qualified name with a
 * backslash), a NUL or a character sequence Quarkus reads as ambiguous cannot
 * travel in a URL path: since Quarkus 4.0.2.1 the framework answers {@code 400}
 * to such a path before any EDDI code runs, and the check has no configuration
 * switch. These routes carry the id in a JSON body, which the path policy never
 * inspects, and do exactly what the path routes do: same role, same validation,
 * same status codes and result bodies, same audit record (the audit filter
 * never reads the body, so the route states its subject through
 * {@code AdminActionSubject} and the ledger records it pseudonymised, as it
 * does a path route's {@code {userId}}). They live under their own root,
 * {@code /admin/gdpr-subject}, so no user id can collide with a route name.
 *
 * @since 6.5.0
 */
@Path("/admin/gdpr-subject")
@Tag(name = "Security / GDPR / Privacy", description = "User data erasure and export for GDPR/CCPA compliance")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@RolesAllowed("eddi-admin")
public interface IRestGdprSubjectAdmin {

    @POST
    @Path("/erase")
    @Operation(
               operationId = "eraseSubjectDataGdpr",
               summary = "Cascade-delete all user data, user id in the body (GDPR Art. 17)",
               description = "Same as DELETE /admin/gdpr/{userId}, for a user id that cannot be put in a URL path. "
                       + "200 when the cascade succeeded in full, 207 with 'failedSteps' when a step failed.")
    Response eraseUserData(GdprSubjectRequest request);

    @POST
    @Path("/export")
    @Operation(
               operationId = "exportSubjectDataGdpr",
               summary = "Export all user data, user id in the body (GDPR Art. 15/20)",
               description = "Same as GET /admin/gdpr/{userId}/export, for a user id that cannot be put in a URL path. "
                       + "A read: it changes nothing. 200 when complete, 207 with the omitted categories otherwise.")
    Response exportUserData(GdprSubjectRequest request);

    @POST
    @Path("/restrict")
    @Operation(
               operationId = "restrictSubjectProcessingGdpr",
               summary = "Restrict processing, user id in the body (GDPR Art. 18)",
               description = "Same as POST /admin/gdpr/{userId}/restrict.")
    void restrictProcessing(GdprSubjectRequest request);

    @POST
    @Path("/unrestrict")
    @Operation(
               operationId = "unrestrictSubjectProcessingGdpr",
               summary = "Lift the processing restriction, user id in the body (GDPR Art. 18)",
               description = "Same as DELETE /admin/gdpr/{userId}/restrict.")
    void unrestrictProcessing(GdprSubjectRequest request);

    @POST
    @Path("/restriction")
    @Operation(
               operationId = "checkSubjectProcessingRestrictionGdpr",
               summary = "Check the processing restriction, user id in the body (GDPR Art. 18)",
               description = "Same as GET /admin/gdpr/{userId}/restrict: true while processing is restricted. A read.")
    boolean isProcessingRestricted(GdprSubjectRequest request);
}
