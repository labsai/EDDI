/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups;

import ai.labs.eddi.configs.groups.model.EvidenceSheet;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import java.util.List;

/**
 * A team's evidence sheets for people: list, read, delete and set the status of
 * a claim. Members write claims through their tools. See
 * {@code docs/evidence-sheets.md}.
 */
@Path("/groupstore/groups/{groupId}/evidence")
@Tag(name = "Agents / Groups", description = "Evidence sheets a team keeps across discussions")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@RolesAllowed({"eddi-admin", "eddi-editor"})
public interface IRestGroupEvidence {

    /**
     * A person's verdict on a claim.
     *
     * @param status
     *            {@code UNVERIFIED}, {@code CONFIRMED}, {@code DISPUTED} or
     *            {@code RETRACTED}
     * @param note
     *            replaces the claim's note when given
     * @param expectedVersion
     *            the sheet version the person read; omit to apply to the current
     *            one
     */
    record ClaimStatusRequest(String status, String note, Long expectedVersion) {
    }

    /**
     * The sheet after a status change, plus the owning team's own pieces of work
     * that use a corrected claim (at most 10): it gets no task for them.
     */
    record ClaimStatusResult(@JsonUnwrapped EvidenceSheet sheet, List<String> ownWorkToCheck) {
    }

    @GET
    @Operation(description = "The evidence sheets this group owns. Needs VIEW on the group.")
    Response listSheets(@PathParam("groupId") String groupId);

    @GET
    @Path("/{sheetId}")
    @Operation(description = "One sheet the group owns, with claims, sources and usage records. Needs VIEW on the group.")
    Response readSheet(@PathParam("groupId") String groupId, @PathParam("sheetId") String sheetId);

    @DELETE
    @Path("/{sheetId}")
    @Operation(description = "Permanently delete a sheet the group owns. Needs EDIT on the group.")
    Response deleteSheet(@PathParam("groupId") String groupId, @PathParam("sheetId") String sheetId);

    @PUT
    @Path("/{sheetId}/claims/{claimId}/status")
    @Operation(description = "Set the status of a claim. DISPUTED and RETRACTED notify the teams that used it. Needs EDIT on the group. "
            + "409 when the sheet changed since expectedVersion or is CLOSED.")
    Response setClaimStatus(@PathParam("groupId") String groupId, @PathParam("sheetId") String sheetId,
                            @PathParam("claimId") String claimId, ClaimStatusRequest request);
}
