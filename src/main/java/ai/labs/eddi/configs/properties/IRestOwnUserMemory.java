/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.properties;

import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import java.util.List;

/**
 * The caller's own persistent memories, addressed by who is calling instead of
 * by a user id in the path.
 * <p>
 * A principal that contains a backslash (an AD-style domain-qualified name with
 * a backslash) cannot be put in a URL path since Quarkus 4.0.2.1, which answers
 * {@code 400} to such a path before any EDDI code runs. "What I remember about
 * you" (Workforce) lists and forgets the signed-in user's own memories, so it
 * needs no id at all: these routes bind to the authenticated principal, and
 * behave exactly like {@code GET} and {@code DELETE
 * /usermemorystore/memories/{userId}} for the caller's own id. Any other user's
 * memories are not reachable through them.
 *
 * @since 6.5.0
 */
@Path("/usermemorystore/self")
@Tag(name = "Knowledge / User Memory", description = "Persistent user memory management")
@RolesAllowed({"eddi-admin", "eddi-editor", "eddi-user"})
public interface IRestOwnUserMemory {

    @GET
    @Path("/memories")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(
               operationId = "getOwnMemories",
               summary = "Get all of the caller's own memories",
               description = "Same as GET /usermemorystore/memories/{userId} with the caller's own user id.")
    List<UserMemoryEntry> getOwnMemories();

    @DELETE
    @Path("/memories")
    @Operation(
               operationId = "deleteAllOwnMemories",
               summary = "Delete all of the caller's own memories",
               description = "Same as DELETE /usermemorystore/memories/{userId} with the caller's own user id: "
                       + "housekeeping, the GDPR bookkeeping entries are kept.")
    Response deleteAllOwnMemories();
}
