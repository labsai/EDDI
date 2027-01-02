/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.rest;

import ai.labs.eddi.engine.documents.library.team.TeamLibrarySettings;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

/**
 * The caller's <b>personal document library</b> (WP-5a.5): the documents the
 * caller — or an agent in one of the caller's conversations — saved so that
 * they outlive their conversation; and, with {@code team=<space>}, the <b>team
 * libraries</b> the caller belongs to (WP-5b.1).
 * <p>
 * <b>Team libraries</b> exist only with authorization and enforced workspaces,
 * and {@code eddi.documents.team-library.enabled=true}. Membership is the
 * request token's team subjects. A member lists, reads and downloads; the
 * contributor or an administrator removes, restores and moves a document to
 * another team; only an administrator reads or changes a team's settings. A
 * self-asserted identity never reaches a team library. Adding a file to a team
 * library needs the user's confirmation and is not available in this version.
 * <p>
 * <b>Whose:</b> always the authenticated caller's own, derived from the
 * principal; no path takes a user id, and an administrator sees only their own
 * personal library here (a team library is reached by naming the team). With
 * authorization disabled there is no verified caller, and every path answers
 * 404 — unless the operator set
 * {@code eddi.documents.library.allow-self-asserted=true} and the request still
 * carries a named principal.
 * <p>
 * <b>Not yours and not there look the same:</b> a document of another user, an
 * unknown reference, a conversation that is not the caller's and a caller
 * without a library all answer 404 with one body; the resource never answers
 * 403. The checks before it still apply: a request without credentials is
 * answered 401 when authorization is on, and a caller with none of the roles
 * below gets 403 from the role check.
 * <p>
 * <b>Downloads</b> are served as attachments: every content response — 200, 206
 * and 416 — carries {@code Content-Disposition: attachment} and
 * {@code X-Content-Type-Options: nosniff}, so an uploaded SVG or HTML file is
 * never rendered on EDDI's origin.
 * <p>
 * Roles are listed explicitly: REST has no role hierarchy, so
 * {@code eddi-admin} and {@code eddi-editor} are named beside
 * {@code eddi-user}.
 *
 * @since 6.8.0
 */
@Path("/documentlibrary")
@Tag(name = "Document library", description = "The caller's personal library of documents that outlive their conversation")
@RolesAllowed({"eddi-admin", "eddi-editor", "eddi-user"})
public interface IRestDocumentLibrary {

    /** The page size when none is asked for. */
    int DEFAULT_LIMIT = 50;

    @GET
    @Path("/documents")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(operationId = "listLibraryDocuments", summary = "List the caller's library documents",
               description = "The caller's personal library, most recently opened first. `query` matches part of a title, name or "
                       + "file name, ignoring case; `scope` is `self` or `global`. Removed (hidden) documents are listed only with "
                       + "`includeRemoved=true`. `limit` is clamped to `eddi.rest.listing.max-limit`, and 0 or a negative one reads as the default of 50; a negative `offset` reads as 0.")
    @APIResponse(responseCode = "200", description = "A page of documents.",
                 content = @Content(schema = @Schema(implementation = LibraryDocumentPage.class)))
    @APIResponse(responseCode = "400", description = "An unknown scope.")
    @APIResponse(responseCode = "404", description = "The caller has no library (no verified identity).")
    LibraryDocumentPage listDocuments(@Parameter(description = "`self` or `global`; absent for both.")
    @QueryParam("scope") String scope,
                                      @Parameter(description = "Part of a title, name or file name.")
                                      @QueryParam("query") String query,
                                      @Parameter(description = "Also list removed documents.")
                                      @QueryParam("includeRemoved") Boolean includeRemoved,
                                      @Parameter(description = "Documents to skip.")
                                      @QueryParam("offset") Integer offset,
                                      @Parameter(description = "Page size; default 50.")
                                      @QueryParam("limit") Integer limit,
                                      @Parameter(description = "A team space (`team:<path>`, as GET /workspaces lists it): act on that team's library "
                                              + "instead of the caller's own. Only for members and administrators; anyone else gets 404.")
                                      @QueryParam("team") String team);

    @POST
    @Path("/documents")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(operationId = "addLibraryDocument", summary = "Save a conversation's file to the caller's library",
               description = "Moves a file uploaded to one of the caller's own conversations into the caller's library; nothing is "
                       + "copied, and the conversation keeps reading it. Only a file uploaded to that conversation, once. A file of a "
                       + "turn an input guardrail refused is refused with 409. The title is the request's or the file name — never "
                       + "the document's own.")
    @APIResponse(responseCode = "201", description = "Saved.",
                 content = @Content(schema = @Schema(implementation = LibraryDocumentView.class)))
    @APIResponse(responseCode = "400", description = "A missing field, an unknown or not offered scope, or a team.")
    @APIResponse(responseCode = "404", description = "No such conversation or file of the caller's, or no library.")
    @APIResponse(responseCode = "409", description = "The file is withheld in that conversation (WITHHELD), the library is full "
            + "(LIBRARY_FULL), a large document is not read completely yet (STILL_READING: try again when that is done), "
            + "or its reading cannot start because processing of the user's data is restricted (PROCESSING_RESTRICTED).")
    @APIResponse(responseCode = "503", description = "The conversation, its files or whether the file is withheld could not be read; "
            + "nothing was moved. Try again.")
    Response addDocument(AddLibraryDocumentRequest request);

    @GET
    @Path("/documents/{ref}")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(operationId = "readLibraryDocument", summary = "Read one library document's details",
               description = "Removed documents are returned too, with `removedAt` set.")
    @APIResponse(responseCode = "200", description = "The document.",
                 content = @Content(schema = @Schema(implementation = LibraryDocumentView.class)))
    @APIResponse(responseCode = "404", description = "Not a document of the caller's library.")
    LibraryDocumentView readDocument(@Parameter(description = "The document's reference.")
    @PathParam("ref") String ref,
                                     @Parameter(description = "A team space (`team:<path>`, as GET /workspaces lists it): act on that team's library "
                                             + "instead of the caller's own. Only for members and administrators; anyone else gets 404.")
                                     @QueryParam("team") String team);

    @DELETE
    @Path("/documents/{ref}")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(operationId = "removeLibraryDocument", summary = "Remove (hide) a library document",
               description = "Soft: the document is hidden from listings and from the conversations that opened it, and can be "
                       + "restored until it is purged. Nothing is deleted. Removing a removed document returns it unchanged.")
    @APIResponse(responseCode = "200", description = "The removed document.",
                 content = @Content(schema = @Schema(implementation = LibraryDocumentView.class)))
    @APIResponse(responseCode = "404", description = "Not a document of the caller's library.")
    LibraryDocumentView removeDocument(@Parameter(description = "The document's reference.")
    @PathParam("ref") String ref,
                                       @Parameter(description = "A team space (`team:<path>`, as GET /workspaces lists it): act on that team's library "
                                               + "instead of the caller's own. Only for members and administrators; anyone else gets 404.")
                                       @QueryParam("team") String team);

    @POST
    @Path("/documents/{ref}/restore")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(operationId = "restoreLibraryDocument", summary = "Restore a removed library document",
               description = "Undoes a removal. Restoring a document that is not removed returns it unchanged.")
    @APIResponse(responseCode = "200", description = "The restored document.",
                 content = @Content(schema = @Schema(implementation = LibraryDocumentView.class)))
    @APIResponse(responseCode = "404", description = "Not a document of the caller's library.")
    LibraryDocumentView restoreDocument(@Parameter(description = "The document's reference.")
    @PathParam("ref") String ref,
                                        @Parameter(description = "A team space (`team:<path>`, as GET /workspaces lists it): act on that team's library "
                                                + "instead of the caller's own. Only for members and administrators; anyone else gets 404.")
                                        @QueryParam("team") String team);

    @GET
    @Path("/documents/{ref}/content")
    @Produces(MediaType.WILDCARD)
    @Operation(operationId = "downloadLibraryDocument", summary = "Download a library document",
               description = "The document's bytes, always as an attachment with `X-Content-Type-Options: nosniff`. One byte range "
                       + "(`Range: bytes=a-b`, `a-` or `-n`) is answered with 206; a range that starts past the end with 416; several "
                       + "ranges, or a malformed header, with the whole document. A removed document cannot be downloaded until it "
                       + "is restored. Downloading does not count as opening it.")
    @APIResponse(responseCode = "200", description = "The whole document.")
    @APIResponse(responseCode = "206", description = "The requested range.")
    @APIResponse(responseCode = "404", description = "Not a document of the caller's library, or removed.")
    @APIResponse(responseCode = "416", description = "The range starts past the end.")
    Response downloadDocument(@Parameter(description = "The document's reference.")
    @PathParam("ref") String ref,
                              @Parameter(description = "One byte range.")
                              @HeaderParam("Range") String range,
                              @Parameter(description = "A team space (`team:<path>`, as GET /workspaces lists it): act on that team's library "
                                      + "instead of the caller's own. Only for members and administrators; anyone else gets 404.")
                              @QueryParam("team") String team);

    @PUT
    @Path("/documents/{ref}/space")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(operationId = "moveLibraryDocument", summary = "Move a team document to another team",
               description = "Moves a document of the team library `team` into the library of the team the body names; nothing is "
                       + "copied, and the conversations that opened it keep reading it. Only a team document, only for its "
                       + "contributor or an administrator, and only into a team the caller belongs to (an administrator: any team). "
                       + "A removed document is restored first.")
    @APIResponse(responseCode = "200", description = "The document, in its new team.",
                 content = @Content(schema = @Schema(implementation = LibraryDocumentView.class)))
    @APIResponse(responseCode = "400", description = "No source team, no target team, or the same team.")
    @APIResponse(responseCode = "404", description = "Not a document the caller may move, or not a team the caller may move to.")
    @APIResponse(responseCode = "409", description = "The document is removed, or the target team's library is full.")
    LibraryDocumentView moveDocument(@Parameter(description = "The document's reference.")
    @PathParam("ref") String ref,
                                     @Parameter(description = "The team whose library holds it now.")
                                     @QueryParam("team") String team, MoveLibraryDocumentRequest request);

    @GET
    @Path("/teams/{spaceId: .+}/settings")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(operationId = "readTeamLibrarySettings", summary = "Read a team library's settings (administrators)",
               description = "What the team stored, what it runs with, and the operator's maximum for each value. "
                       + "Administrators only; anyone else gets 404.")
    @APIResponse(responseCode = "200", description = "The settings.",
                 content = @Content(schema = @Schema(implementation = TeamLibrarySettingsView.class)))
    @APIResponse(responseCode = "404", description = "Not an administrator, no team library, or not a team space.")
    TeamLibrarySettingsView readTeamSettings(@Parameter(description = "The team space, `team:<path>` or the bare group path.")
    @PathParam("spaceId") String spaceId);

    @PUT
    @Path("/teams/{spaceId: .+}/settings")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(operationId = "writeTeamLibrarySettings", summary = "Change a team library's settings (administrators)",
               description = "Replaces the team's settings; an omitted value is the operator's. Each value may only tighten the "
                       + "operator's: a value above the operator's maximum, or below 1, is refused with 400 naming the bound. "
                       + "`allowExternalShare` takes effect only where the operator allows it too.")
    @APIResponse(responseCode = "200", description = "The settings now.",
                 content = @Content(schema = @Schema(implementation = TeamLibrarySettingsView.class)))
    @APIResponse(responseCode = "400", description = "A value out of bounds, or a body naming another team.")
    @APIResponse(responseCode = "404", description = "Not an administrator, no team library, or not a team space.")
    TeamLibrarySettingsView writeTeamSettings(@Parameter(description = "The team space, `team:<path>` or the bare group path.")
    @PathParam("spaceId") String spaceId, TeamLibrarySettings settings);
}
