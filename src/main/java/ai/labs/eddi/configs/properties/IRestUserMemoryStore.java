/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.properties;

import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import jakarta.annotation.security.RolesAllowed;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.List;

/**
 * REST API for managing persistent user memories. Provides CRUD operations for
 * structured memory entries and GDPR-compliant user data deletion.
 *
 * @author ginccc
 * @since 6.0.0
 */
@Path("/usermemorystore/memories")
@Tag(name = "Knowledge / User Memory", description = "Persistent user memory management")
@RolesAllowed({"eddi-admin", "eddi-editor", "eddi-user"})
public interface IRestUserMemoryStore {

    @GET
    @Path("/{userId}")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(summary = "Get all memories for a user", description = "Returns all structured memory entries for the given user.")
    @APIResponse(responseCode = "200", description = "List of user memory entries")
    List<UserMemoryEntry> getAllMemories(@PathParam("userId") String userId);

    @GET
    @Path("/{userId}/visible")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(summary = "Get visible memories for an agent", description = "Returns memories visible to a specific agent, "
            + "considering self/group/global visibility.")
    @APIResponse(responseCode = "200", description = "List of visible user memory entries")
    @APIResponse(responseCode = "400", description = "Invalid limit parameter")
    List<UserMemoryEntry> getVisibleMemories(@PathParam("userId") String userId, @QueryParam("agentId") String agentId,
                                             @QueryParam("groupId") List<String> groupIds, @QueryParam("order")
                                             @DefaultValue("most_recent") String recallOrder,
                                             @QueryParam("limit")
                                             @DefaultValue("50") int maxEntries);

    @GET
    @Path("/{userId}/search")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(summary = "Search user memories", description = "Filter memories by key or value content.")
    @APIResponse(responseCode = "200", description = "Matching user memory entries")
    List<UserMemoryEntry> searchMemories(@PathParam("userId") String userId, @QueryParam("q") String query);

    @GET
    @Path("/{userId}/category/{category}")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(summary = "Get memories by category", description = "Returns memories filtered by category (preference, fact, context).")
    @APIResponse(responseCode = "200", description = "User memory entries in the requested category")
    List<UserMemoryEntry> getMemoriesByCategory(@PathParam("userId") String userId, @PathParam("category") String category);

    @GET
    @Path("/{userId}/key/{key}")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(summary = "Get a specific memory by key", description = "Returns a single memory entry by its key name.")
    @APIResponse(responseCode = "200", description = "Memory entry found")
    @APIResponse(responseCode = "404", description = "Memory entry not found")
    Response getMemoryByKey(@PathParam("userId") String userId, @PathParam("key") String key);

    @PUT
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(summary = "Upsert a memory entry", description = "Insert or update a memory entry. Upsert key depends on visibility.")
    @APIResponse(responseCode = "200", description = "Memory entry upserted")
    @APIResponse(responseCode = "400", description = "Invalid memory entry")
    Response upsertMemory(UserMemoryEntry entry);

    @POST
    @Path("/slack/teamless-copy")
    @RolesAllowed("eddi-admin")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(summary = "Copy a Slack user's memories from the team-less id to the workspace id", description = "For an administrator, "
            + "after the upgrade that names every Slack user with their workspace: copies the memories stored under the old "
            + "team-less id slack:<slackUserId> (written by an integration that declared no platformConfig.teamId) to "
            + "slack:<teamId>:<slackUserId>, so new conversations of that person find them. An entry the workspace id already has is "
            + "kept as it is; a superseded entry is linked to the copy of its replacement, or left out and counted in "
            + "supersededNotCopied when that is not there; the old entries stay until they are deleted (DELETE /usermemorystore/memories/slack:<slackUserId>). "
            + "The administrator names the workspace: nothing a Slack event carries ever triggers this.")
    Response copyTeamlessSlackMemories(@QueryParam("slackUserId") String slackUserId, @QueryParam("teamId") String teamId);

    @DELETE
    @Path("/entry/{entryId}")
    @Operation(summary = "Delete a specific memory entry")
    @APIResponse(responseCode = "204", description = "Memory entry deleted")
    @APIResponse(responseCode = "400", description = "Reserved key cannot be deleted")
    @APIResponse(responseCode = "404", description = "Memory entry not found")
    Response deleteMemory(@PathParam("entryId") String entryId);

    @DELETE
    @Path("/{userId}")
    @Operation(summary = "Delete all memories for a user", description = "Permanently removes the user's memory entries, except the "
            + "GDPR bookkeeping entries (keys starting with '_gdpr_', such as an Art. 18 processing restriction), which are kept. "
            + "This is memory housekeeping, not an Art. 17 erasure: use DELETE /admin/gdpr/{userId} for that.")
    @APIResponse(responseCode = "204", description = "User memories deleted")
    Response deleteAllForUser(@PathParam("userId") String userId);

    @GET
    @Path("/{userId}/count")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(summary = "Count memory entries for a user")
    @APIResponse(responseCode = "200", description = "Memory entry count returned")
    Response countMemories(@PathParam("userId") String userId);
}
