/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag;

import ai.labs.eddi.configs.IRestVersionInfo;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.rag.approvals.ApprovalOverview;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import jakarta.annotation.security.RolesAllowed;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.List;

/**
 * JAX-RS interface for RAG (Knowledge Base) configuration store.
 */
@Path("/ragstore/rags")
@Tag(name = "Knowledge / RAG Stores", description = "RAG knowledge base configuration")
@RolesAllowed({"eddi-admin", "eddi-editor"})
public interface IRestRagStore extends IRestVersionInfo {
    String resourceBaseType = "eddi://ai.labs.rag";
    String resourceURI = resourceBaseType + "/ragstore/rags/";
    String versionQueryParam = "?version=";

    @GET
    @Path("/jsonSchema")
    @Produces(MediaType.APPLICATION_JSON)
    @APIResponse(responseCode = "200", description = "JSON Schema for RAG validation.")
    @Operation(operationId = "readRagJsonSchema", summary = "Get JSON Schema", description = "Read JSON Schema for RAG configuration.")
    Response readJsonSchema();

    @GET
    @Path("descriptors")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(summary = "List RAG descriptors", description = "Read list of RAG configuration descriptors.")
    List<DocumentDescriptor> readRagDescriptors(@QueryParam("filter")
    @DefaultValue("") String filter,
                                                @QueryParam("index")
                                                @DefaultValue("0") Integer index,
                                                @QueryParam("limit")
                                                @DefaultValue("20") Integer limit);

    @GET
    @Path("/{id}")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(summary = "Read RAG config", description = "Read a specific RAG configuration.")
    RagConfiguration readRag(@PathParam("id") String id,
                             @Parameter(name = "version", required = true, example = "1")
                             @QueryParam("version") Integer version);

    @PUT
    @Path("/{id}")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Update RAG config", description = "Update an existing RAG configuration.")
    Response updateRag(@PathParam("id") String id,
                       @Parameter(name = "version", required = true, example = "1")
                       @QueryParam("version") Integer version, RagConfiguration ragConfiguration);

    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Create RAG config", description = "Create a new RAG configuration.")
    Response createRag(RagConfiguration ragConfiguration);

    @POST
    @Path("/{id}")
    @Operation(summary = "Duplicate RAG config", description = "Duplicate an existing RAG configuration.")
    Response duplicateRag(@PathParam("id") String id, @QueryParam("version") Integer version);

    @DELETE
    @Path("/{id}")
    @Operation(summary = "Delete RAG config", description = "Delete a RAG configuration.")
    Response deleteRag(@PathParam("id") String id,
                       @Parameter(name = "version", required = true, example = "1")
                       @QueryParam("version") Integer version,
                       @QueryParam("permanent")
                       @DefaultValue("false") Boolean permanent,
                       @Parameter(name = "force", description = FORCE_DESCRIPTION)
                       @QueryParam("force")
                       @DefaultValue("false") Boolean force);

    @GET
    @Path("/{id}/approvals")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(operationId = "readKnowledgeBaseApprovals", summary = "List the agents of a personal knowledge base",
               description = "The current and deployed agent versions that use a knowledge base with audience OWNER, and whether its owner has "
                       + "approved each: only an approved one is searched. CHANGED means an earlier version was approved and this one does "
                       + "something else; changes says what. At most 50 are listed. With agentId and agentVersion that version is among them, "
                       + "also when it is neither current nor deployed, if the caller may open the agent and it uses the knowledge base. For the "
                       + "owner, and for an administrator, who may take an approval back.")
    @APIResponse(responseCode = "200", description = "The agents and the state of each.")
    @APIResponse(responseCode = "400", description = "The knowledge base answers every user of its agents and needs no approvals.")
    @APIResponse(responseCode = "403", description = "The caller is neither the owner nor an administrator.")
    @APIResponse(responseCode = "503", description = "The agent version asked for could not be read just now.")
    ApprovalOverview readApprovals(@PathParam("id") String id,
                                   @Parameter(name = "agentId", description = "An agent whose version is listed in any case.")
                                   @QueryParam("agentId") String agentId,
                                   @Parameter(name = "agentVersion", description = "The version of that agent.", example = "1")
                                   @QueryParam("agentVersion") Integer agentVersion);

    /** {@link #readApprovals} without an agent version to look for. */
    default ApprovalOverview readApprovals(String id) {
        return readApprovals(id, null, null);
    }

    @PUT
    @Path("/{id}/approvals/{agentId}")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(operationId = "approveAgentForKnowledgeBase", summary = "Let an agent answer from a personal knowledge base",
               description = "Approves one version of an agent for a knowledge base with audience OWNER. Only its owner can. It holds for every "
                       + "version of the agent that does the same; once the agent does something else, or a prompt snippet or global variable it names "
                       + "changes, the owner is asked again.")
    @APIResponse(responseCode = "200", description = "Approved. It counts from the next question on.")
    @APIResponse(responseCode = "400", description = "This version cannot be approved as it is; the message says why and what to change.")
    @APIResponse(responseCode = "403", description = "The caller is not the owner of the knowledge base.")
    @APIResponse(responseCode = "404", description = "No such knowledge base, agent or agent version.")
    @APIResponse(responseCode = "409", description = "The agent does something else than what 'seen' stands for; nothing was approved.")
    ApprovalOverview.AgentApproval approveAgent(@PathParam("id") String id, @PathParam("agentId") String agentId,
                                                @Parameter(name = "agentVersion", required = true, example = "1")
                                                @QueryParam("agentVersion") Integer agentVersion,
                                                @Parameter(name = "seen", description = "What the caller looked at: 'seen' of that agent in the "
                                                        + "list. Refused with 409 when the agent does something else by then.")
                                                @QueryParam("seen") String seen);

    @DELETE
    @Path("/{id}/approvals/{agentId}")
    @Operation(operationId = "revokeAgentForKnowledgeBase", summary = "Take back an agent's approval for a personal knowledge base",
               description = "The agent version is no longer searched from the next question on. Without agentVersion every approval of the agent "
                       + "is taken back. For the owner and for an administrator.")
    @APIResponse(responseCode = "204", description = "Taken back, or there was none.")
    @APIResponse(responseCode = "403", description = "The caller is neither the owner nor an administrator.")
    Response revokeAgentApproval(@PathParam("id") String id, @PathParam("agentId") String agentId,
                                 @QueryParam("agentVersion") Integer agentVersion);

    /**
     * {@link #deleteRag} without {@code force}: refused while the resource is in
     * use.
     */
    default Response deleteRag(String id, Integer version, Boolean permanent) {
        return deleteRag(id, version, permanent, false);
    }
}
