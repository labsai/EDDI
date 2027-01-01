/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.agents;

import ai.labs.eddi.connections.PersonalAccountAgents;
import ai.labs.eddi.configs.IRestVersionInfo;
import ai.labs.eddi.configs.agents.model.AgentCascadeRequest;
import ai.labs.eddi.configs.agents.model.AgentCascadeResult;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import jakarta.annotation.security.RolesAllowed;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.enums.SchemaType;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.parameters.RequestBody;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.net.URI;
import java.util.List;

/**
 * @author ginccc
 */
@Path("/agentstore/agents")
@Tag(name = "Agents", description = "Agent configuration CRUD")
@RolesAllowed({"eddi-admin", "eddi-editor"})
public interface IRestAgentStore extends IRestVersionInfo {
    String resourceURI = "eddi://ai.labs.agent/agentstore/agents/";

    @GET
    @Path("/jsonSchema")
    @Produces(MediaType.APPLICATION_JSON)
    @APIResponse(responseCode = "200", description = "JSON Schema (for validation).")
    @Operation(operationId = "readAgentJsonSchema", description = "Read JSON Schema for Agent definition.")
    Response readJsonSchema();

    /**
     * @param space
     *            narrows the listing to one space id ({@code user:<principal>} or
     *            {@code team:<group>}) — the server side of the Manager's space
     *            switcher, and the reason it is a query parameter rather than a
     *            client-side filter: page 2 of "everything" is not page 2 of "this
     *            space". A narrowing only: asking for a space you cannot reach
     *            returns nothing rather than granting it. Blank means every space
     *            you can reach.
     * @param ownership
     *            {@code mine} for what the caller owns, {@code shared} for what
     *            others own and the caller can reach; blank for both. Applied in
     *            the query for the same paging reason as {@code space}.
     */
    @GET
    @Path("descriptors")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(operationId = "readAgentDescriptors", description = "Read list of Agent descriptors.")
    List<DocumentDescriptor> readAgentDescriptors(@QueryParam("filter")
    @DefaultValue("") String filter,
                                                  @QueryParam("index")
                                                  @DefaultValue("0") Integer index,
                                                  @QueryParam("limit")
                                                  @DefaultValue("20") Integer limit,
                                                  @QueryParam("space")
                                                  @DefaultValue("") String space,
                                                  @QueryParam("ownership")
                                                  @DefaultValue("") String ownership);

    /**
     * As the listing above with no ownership narrowing — the shape every in-process
     * caller used before "Mine" and "Shared with me" existed.
     */
    default List<DocumentDescriptor> readAgentDescriptors(String filter, Integer index, Integer limit, String space) {
        return readAgentDescriptors(filter, index, limit, space, "");
    }

    @POST
    @Path("descriptors")
    @Consumes(MediaType.TEXT_PLAIN)
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(operationId = "readAgentDescriptorsWithWorkflow", description = "Read list of Agent descriptors including a given workflowUri. "
            + "filter, index and limit are applied to the result AFTER the reverse-reference lookup, which "
            + "takes neither. They used to be accepted and ignored, so a client that never paged received the "
            + "full list; with limit defaulting to 20 such a client now receives at most 20 rows per page.")
    // @formatter:off
    List<DocumentDescriptor> readAgentDescriptors(@QueryParam("filter") @DefaultValue("") String filter,
            @QueryParam("index") @DefaultValue("0") Integer index,
            @QueryParam("limit") @DefaultValue("20") Integer limit,
            @Parameter(name = "body",
                    example = "eddi://ai.labs.workflow/workflowstore/workflows/ID?version=VERSION")
            @DefaultValue("") String containingWorkflowUri,
            @QueryParam("includePreviousVersions") @DefaultValue("false") Boolean includePreviousVersions);
    // @formatter:on

    @GET
    @Path("/{id}")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(description = "Read agent.")
    AgentConfiguration readAgent(@PathParam("id") String id,
                                 @Parameter(name = "version", required = true, example = "1")
                                 @QueryParam("version") Integer version);

    @GET
    @Path("/{id}/personal-accounts")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(operationId = "readAgentPersonalAccountUse", description = "Whether this agent version acts with people's own "
            + "accounts and may: the PER_USER and CALLER_SUPPLIED connections its configuration names, and the agent and workflow "
            + "versions that were not saved by an author role (eddi.caller-identity.author-roles). With needsApproval true, calls "
            + "with those connections are refused until the version is approved, except a PER_USER one for the person who saved "
            + "the agent version and its workflows. alsoForwardsSignInToken says that the agent also forwards the caller's "
            + "sign-in token, which the same approval releases. mayApprove says whether the caller holds a role that approves. "
            + "Needs edit access to the agent.")
    PersonalAccountAgents.Assessment readPersonalAccountUse(@PathParam("id") String id,
                                                            @Parameter(name = "version", required = true, example = "1")
                                                            @QueryParam("version") Integer version);

    @POST
    @Path("/{id}/personal-accounts/approval")
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(operationId = "approveAgentPersonalAccountUse", description = "Approves one agent version to act with people's own "
            + "accounts (PER_USER and CALLER_SUPPLIED connections). The caller vouches for everything the agent runs — every call, "
            + "and where each one sends its data — so it takes an author role (eddi.caller-identity.author-roles, default "
            + "eddi-admin). Nothing is changed in place: each of the agent's workflows that no author saved is saved again "
            + "unchanged as a new version, and the agent is saved as a new version that uses them. The answer names the approved "
            + "version, which is not deployed by this call. Everything is read and checked before anything is written: the "
            + "version must be the agent's current one, and each workflow it uses must be at that workflow's current version or "
            + "that current version must be the same workflow already saved again by an author (409 otherwise; 503 when a "
            + "workflow cannot be read; nothing is changed in either case). If a write fails afterwards, the answer carries "
            + "approved=false and workflowsSavedAgain, and repeating the call is safe. An error answer with approved=true means that "
            + "approvedVersion is stored and names what is left to do. Never called automatically.")
    Response approvePersonalAccountUse(@PathParam("id") String id,
                                       @Parameter(name = "version", required = true, example = "1")
                                       @QueryParam("version") Integer version);

    String COMPATIBLE_DESCRIPTION = "Whether the new version is compatible with the one it replaces. When true, conversations "
            + "running on the previous version switch to the new one on their next turn once it is deployed; when false "
            + "(the default) the new version is a breaking change and they stay on the version they started on. The "
            + "server records the answer as the version's compatibilityGeneration; a value for that field in the body "
            + "is ignored.";

    @PUT
    @Path("/{id}")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(description = "Update agent. identity (the agent's signing keys) and dynamicOrigin are engine-owned: the stored "
            + "values are kept whatever the body says. Keys change only through POST /{id}/signing-keys and "
            + "/{id}/signing-keys/{keyVersion}/revoke (eddi-admin). With security.signInterAgentMessages on, the save is "
            + "refused (400) unless the agent can sign with its newest key, and answers 503 if the secrets vault cannot be "
            + "asked.")
    Response updateAgent(@PathParam("id") String id,
                         @Parameter(name = "version", required = true, example = "1")
                         @QueryParam("version") Integer version,
                         AgentConfiguration agentConfiguration,
                         @Parameter(name = "compatible", description = COMPATIBLE_DESCRIPTION)
                         @QueryParam("compatible")
                         @DefaultValue("false") Boolean compatible);

    @PUT
    @Path("/{id}/updateResourceUri")
    @Consumes(MediaType.TEXT_PLAIN)
    @Operation(description = "Update references to other resources within this Agent resource.")
    @APIResponse(responseCode = "200", description = "Updated; Location is the new agent version.")
    @APIResponse(responseCode = "400", description = "resourceURI carries no version, the agent references no such resource, or the "
            + "save is refused — for example signInterAgentMessages is on and the agent's signing key is not usable.")
    @APIResponse(responseCode = "503", description = "The secrets vault could not be asked about a signing agent's key. Nothing was "
            + "written.")
    Response updateResourceInAgent(@PathParam("id") String id,
                                   @Parameter(name = "version", required = true, example = "1")
                                   @QueryParam("version") Integer version,
                                   @RequestBody(required = true,
                                                description = "Plain-text URI of the new version of a resource this agent already references; "
                                                        + "the existing reference to that resource is repointed to it. The URI MUST carry ?version=N.",
                                                content = @Content(mediaType = MediaType.TEXT_PLAIN,
                                                                   schema = @Schema(type = SchemaType.STRING, format = "uri",
                                                                                    example = "eddi://ai.labs.workflow/workflowstore/workflows/ID?version=3"))) URI resourceURI,
                                   @Parameter(name = "compatible", description = COMPATIBLE_DESCRIPTION)
                                   @QueryParam("compatible")
                                   @DefaultValue("false") Boolean compatible);

    @POST
    @Path("/{id}/cascade")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @Operation(operationId = "cascadeAgentChanges", summary = "Wire new resource versions into an agent in one pass",
               description = "After editing resources (each edit writes a NEW version and the agent still references the old one), "
                       + "this swaps old resource URIs for new ones through the agent's workflows and into the agent, saving "
                       + "every changed workflow and the agent exactly ONCE — no intermediate versions — and optionally "
                       + "redeploys. A mapping can also name a workflow itself (oldUri = the workflow version the agent "
                       + "references, newUri = a newer version of it), in which case step mappings then apply to the newer "
                       + "version's steps. It only rewrites resource references: it cannot change any other agent setting, "
                       + "the approval gate (hitlConfig) included, which is carried forward unchanged. Each oldUri must be a "
                       + "reference the agent really holds and each newUri the same kind of resource with a version; if any "
                       + "pair is unknown, NOTHING is written (400). A redeploy goes through the normal deploy checks.")
    @APIResponse(responseCode = "200", description = "Cascaded. Carries the new agent version, the workflow versions written, and the "
            + "deployment outcome when redeploy was requested.")
    @APIResponse(responseCode = "400", description = "A mapping is malformed, names different kinds of resource, or its oldUri is not "
            + "referenced by the agent. Nothing was written. Also when the agent save itself is refused after the new workflow "
            + "versions were written — for example signInterAgentMessages is on and the agent's signing key is not usable. The "
            + "agent was then NOT changed, and the message names the workflow versions written, which nothing references.")
    @APIResponse(responseCode = "404", description = "Agent version not found.")
    @APIResponse(responseCode = "409", description = "version is not the agent's current version. Nothing was written.")
    @APIResponse(responseCode = "503", description = "A store could not answer while saving — for a signing agent, the secrets vault "
            + "its key is checked against. The agent was NOT changed; the message names any workflow versions already written.")
    AgentCascadeResult cascadeAgentChanges(@PathParam("id") String id,
                                           @Parameter(name = "version", required = true, example = "1")
                                           @QueryParam("version") Integer version,
                                           AgentCascadeRequest request);

    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(description = "Create agent. identity and dynamicOrigin are engine-owned and dropped from the body: a new agent "
            + "starts with no signing keys and no sub-agent provenance (only create_sub_agent records one, server-side).")
    Response createAgent(AgentConfiguration agentConfiguration);

    @POST
    @Path("/{id}/signing-keys")
    @Produces(MediaType.APPLICATION_JSON)
    @RolesAllowed("eddi-admin")
    @Operation(operationId = "createAgentSigningKey", summary = "Generate a signing key for this agent",
               description = "Creates a key pair for the agent: ML-DSA-65 unless algorithm says ML-DSA-87 (both FIPS 204, "
                       + "post-quantum; signatures of 3,309 and 4,627 bytes) or Ed25519 (classical, 64 bytes). A key weaker than the agent's minimum "
                       + "signature algorithm (security.minimumSignatureAlgorithm, or the deployment's "
                       + "eddi.agents.signing.minimum-algorithm) or than the agent's newest key is refused, so one Ed25519 key "
                       + "cannot quietly downgrade an agent. Generating a key also gives the key it replaces an expiry "
                       + "(validUntilMs, after eddi.agents.signing.retired-key-grace): it signs nothing from then on, and what it "
                       + "signed before still verifies. In a cluster, upgrade every node to 6.8 before changing any key: "
                       + "an older node cannot sign with an ML-DSA key and drops the revoked flag when it rewrites the agent. "
                       + "The private key is stored in the secrets vault under "
                       + "agent-signing-key:{id}:v{n} and never leaves it; the public key is appended to identity.keys as "
                       + "version n, one above the highest version the agent declares, and saved as a new, compatible agent "
                       + "version. From then on the agent signs its group-conversation messages with key n — no redeploy needed — "
                       + "once security.signInterAgentMessages is on, which a save accepts only while the newest key's private "
                       + "half is in the vault. Its audit entries are signed by the agent version a conversation runs, so they "
                       + "need a deployed version that declares key n and has the flag on. Older keys stay in identity.keys so "
                       + "the entries they signed still verify. Admin only: whoever can mint a key can sign as this agent. "
                       + "identity is engine-owned: a PUT of the agent keeps the "
                       + "stored identity whatever its body says, so keys change only here and through the revoke operation.")
    @APIResponse(responseCode = "200", description = "Key generated. The body is the new identity.keys entry (version, publicKeyB64, "
            + "validFromMs, validUntilMs, revoked, algorithm); Location is the new agent version. 200, not 201: the agent already existed.")
    @APIResponse(responseCode = "400", description = "algorithm names no supported algorithm, or is weaker than the agent's minimum "
            + "signature algorithm or than its newest key. Nothing was written.")
    @APIResponse(responseCode = "404", description = "Agent not found.")
    @APIResponse(responseCode = "409", description = "version is not the agent's current version, or the agent has used every key "
            + "version up to 1000000. Nothing was written.")
    @APIResponse(responseCode = "503", description = "The secrets vault is not configured or could not store the key. Nothing was "
            + "written.")
    Response createSigningKey(@PathParam("id") String id,
                              @Parameter(name = "version", required = true, example = "1",
                                         description = "The agent's current version; 0 means current.")
                              @QueryParam("version") Integer version,
                              @Parameter(name = "algorithm", example = "ML-DSA-65",
                                         description = "ML-DSA-65 (the default when absent), ML-DSA-87 or Ed25519.")
                              @QueryParam("algorithm") String algorithm);

    @POST
    @Path("/{id}/signing-keys/{keyVersion}/supersede")
    @Produces(MediaType.APPLICATION_JSON)
    @RolesAllowed("eddi-admin")
    @Operation(operationId = "supersedeAgentSigningKey", summary = "Supersede one of this agent's signing keys",
               description = "Retires a key that was NOT compromised, for instance after the agent moved to a stronger algorithm, "
                       + "without distrusting what it signed. Sets supersededAtMs on every identity.keys entry of that version (for "
                       + "keyVersion 0, the legacy identity.publicKey, identity.publicKeySupersededAtMs) and saves that as a new, "
                       + "compatible agent version. Refused unless a newer key is current: declared, not revoked, not superseded "
                       + "and inside its validity window. From then on: (1) audit verification reports the entries the key signed "
                       + "as AGENT_KEY_LEGACY, not as valid and not as revoked; (2) in group conversations its signatures are "
                       + "refused, whatever time they claim, once eddi.agents.signing.retired-key-grace has passed, so entries it "
                       + "signed in a running discussion are then withheld from members that verify; (3) its private half is "
                       + "deleted from the vault as soon as no deployed version of the agent signs with it. Until then a deployed "
                       + "older version keeps signing its audit entries with it, and they verify as AGENT_KEY_LEGACY; the delete is "
                       + "tried again whenever a version of the agent is deployed or undeployed, and by calling this again. A "
                       + "GDPR erasure of an entry signed with a superseded key drops the signature and records in the redaction "
                       + "marker that it verified. This cannot be undone, and it does not prove that an old signature predates an "
                       + "attack on the algorithm; only an audit checkpoint can. To retire a key that may have leaked, revoke it "
                       + "instead. Admin only, like generating one.")
    @APIResponse(responseCode = "200", description = "Key superseded. The body is the superseded entry; Location is the agent version "
            + "that records it. Superseding a key that is already superseded writes nothing and answers the same.")
    @APIResponse(responseCode = "404", description = "Agent not found, or it declares no key of that version.")
    @APIResponse(responseCode = "409", description = "version is not the agent's current version, the key is revoked, or no newer key "
            + "is current. Nothing was written.")
    Response supersedeSigningKey(@PathParam("id") String id,
                                 @PathParam("keyVersion") Integer keyVersion,
                                 @Parameter(name = "version", required = true, example = "1",
                                            description = "The agent's current version; 0 means current.")
                                 @QueryParam("version") Integer version);

    @POST
    @Path("/{id}/minimum-signature-algorithm/{algorithm}")
    @Produces(MediaType.APPLICATION_JSON)
    @RolesAllowed("eddi-admin")
    @Operation(operationId = "setAgentMinimumSignatureAlgorithm", summary = "Set this agent's minimum signature algorithm",
               description = "Sets security.minimumSignatureAlgorithm (Ed25519, ML-DSA-65 or ML-DSA-87; none removes it) and saves "
                       + "that as a new, compatible agent version. This is the only way to LOWER the minimum or remove it: a PUT "
                       + "of the agent can raise it, and keeps the stored value when its body says less. The value is part of the "
                       + "path so that the audit ledger's record of the call (method, path, status) shows what was set. The "
                       + "minimum in force is the stricter of this and the deployment's eddi.agents.signing.minimum-algorithm, "
                       + "which this call cannot go below. It is always read from the agent's newest version: signatures of the "
                       + "agent made with a weaker key are refused in group conversations and reported as AGENT_KEY_LEGACY by "
                       + "audit verification, and no weaker key can be generated for it. Refused while the agent signs "
                       + "(signInterAgentMessages) with a key weaker than the new minimum: generate the stronger key first.")
    @APIResponse(responseCode = "200", description = "Saved. The body holds minimumSignatureAlgorithm as now stored (absent when "
            + "removed); Location is the agent version that records it. Setting the value already stored writes nothing.")
    @APIResponse(responseCode = "400", description = "algorithm names no supported algorithm, or the agent signs with a weaker key. "
            + "Nothing was written.")
    @APIResponse(responseCode = "404", description = "Agent not found.")
    @APIResponse(responseCode = "409", description = "version is not the agent's current version. Nothing was written.")
    Response setMinimumSignatureAlgorithm(@PathParam("id") String id,
                                          @Parameter(name = "algorithm", required = true, example = "ML-DSA-65",
                                                     description = "Ed25519, ML-DSA-65, ML-DSA-87, or none to remove the minimum.")
                                          @PathParam("algorithm") String algorithm,
                                          @Parameter(name = "version", required = true, example = "1",
                                                     description = "The agent's current version; 0 means current.")
                                          @QueryParam("version") Integer version);

    @POST
    @Path("/{id}/signing-keys/{keyVersion}/revoke")
    @Produces(MediaType.APPLICATION_JSON)
    @RolesAllowed("eddi-admin")
    @Operation(operationId = "revokeAgentSigningKey", summary = "Revoke one of this agent's signing keys",
               description = "Marks identity.keys entry keyVersion revoked (every entry of that version, if it is declared twice) and "
                       + "saves the agent as a new, compatible version; the private key is then deleted from the secrets vault. "
                       + "Revocation stops this agent signing with the key, and a revoked key vouches for nothing: peers that "
                       + "verify withhold entries signed with it, and audit verification reports them AGENT_KEY_REVOKED, "
                       + "whenever they claim to have been signed. Deleting the private key from the vault is best effort: when "
                       + "it succeeds, a node that already loaded the key can keep signing audit entries with it for up to 60 "
                       + "seconds; when it fails (logged as a warning), the key stays in the vault and nodes keep loading it, "
                       + "so entries signed with it go on being written, though they never verify. "
                       + "keyVersion 0 is the legacy unversioned key (identity.publicKey), which has no revoked flag and is removed "
                       + "instead; an identity.keys entry declared as version 0 is revoked with it. Revoking the newest key stops the agent signing — it does not fall back to an older key — so "
                       + "generate its replacement first; until then a save with signInterAgentMessages on is refused. Revoking a key "
                       + "that is already revoked writes nothing. To retire a key that was not compromised, supersede it "
                       + "instead: revoking distrusts everything the key ever signed. Admin only, like generating one.")
    @APIResponse(responseCode = "200", description = "Key revoked. The body is the revoked entry; Location is the agent version "
            + "that records it.")
    @APIResponse(responseCode = "404", description = "Agent not found, or it declares no key of that version.")
    @APIResponse(responseCode = "409", description = "version is not the agent's current version. Nothing was written.")
    Response revokeSigningKey(@PathParam("id") String id,
                              @PathParam("keyVersion") Integer keyVersion,
                              @Parameter(name = "version", required = true, example = "1",
                                         description = "The agent's current version; 0 means current.")
                              @QueryParam("version") Integer version);

    /**
     * Not an endpoint (no HTTP method). Why the agent, as stored at its current
     * version, could not sign right now — the reason a save with
     * {@code signInterAgentMessages} on would be refused — or {@code null} when it
     * can. Import and sync ask before they write that flag onto an agent whose
     * identity, which they never replace, cannot sign. An agent that does not exist
     * is a 404, and a secrets vault that cannot answer a 503.
     */
    String signingKeyProblem(String id);

    /**
     * Not an endpoint (no HTTP method). Moves the agent's descriptor from
     * {@code fromVersion} to {@code toVersion} after a caller inside the process
     * saved the agent through {@link #updateAgent}.
     * <p>
     * A {@code PUT} over HTTP needs no such call: {@code DocumentDescriptorFilter}
     * moves the descriptor when it sees the response. A call made in process never
     * passes that filter, and an agent whose descriptor stays a version behind
     * cannot be saved again, cannot start a conversation on the new version and
     * breaks the deployment status listing once that version is deployed. Throws a
     * 500 naming both versions when the descriptor cannot be moved.
     */
    void advanceDescriptor(String id, int fromVersion, int toVersion);

    @POST
    @Path("/{id}")
    @Operation(description = "Duplicate this agent. The copy gets no identity and signInterAgentMessages off: its signing keys "
            + "would be the original's, which only the original can use.")
    Response duplicateAgent(@PathParam("id") String id, @QueryParam("version") Integer version,
                            @QueryParam("deepCopy")
                            @DefaultValue("false") Boolean deepCopy);

    @DELETE
    @Path("/{id}")
    @Operation(summary = "Delete agent", description = "Delete a Agent configuration. When cascade=true, also deletes the Agent's "
            + "schedules and its referenced workflows with every extension resource they reference (behavior sets, "
            + "HTTP calls, MCP calls, output sets, LLM configs, property setters, dictionaries, ...). Shared resources "
            + "(workflows used by other agents, "
            + "extensions used by other packages) are skipped. "
            + "An agent's workflow reference is version-pinned and routinely names an older version than the one that "
            + "exists; the cascade resolves each reference to the workflow's CURRENT version before deciding, and asks "
            + "'is anyone else using this?' against that same version. "
            + "Partial failures are logged but do not prevent the Agent from being deleted. "
            + "The version must be the Agent's current one whenever cascade=true or permanent=true, otherwise the "
            + "request is refused with 409 before anything is deleted. An Agent that is already soft-deleted has no "
            + "current version to be stale against: permanent=true still purges its history and its vault keys, and "
            + "the cascade is skipped rather than refused. An Agent that is deployed and has active conversations is not "
            + "deleted: 409 with code AGENT_HAS_OPEN_CONVERSATIONS, as for undeploy, unless the request carries "
            + "endAllActiveConversations=true.")
    @APIResponse(responseCode = "200", description = "Agent deleted successfully.")
    @APIResponse(responseCode = "404", description = "Agent not found.")
    @APIResponse(responseCode = "409",
                 description = "cascade=true or permanent=true against a version that is not the current one, or the deployed agent "
                         + "has active conversations (JSON body: error, code AGENT_HAS_OPEN_CONVERSATIONS, openConversations, "
                         + "openConversationsCount, override); nothing was deleted and no conversation was ended.")
    @APIResponse(responseCode = "503",
                 description = "The open conversations could not be counted (JSON body: error, code IN_USE_CHECK_FAILED, retryable; "
                         + "Retry-After header); nothing was deleted.")
    // @formatter:off
    Response deleteAgent(@PathParam("id") String id,
            @Parameter(name = "version", required = true, example = "1",
                    description = "Version of the Agent to delete.")
            @QueryParam("version") Integer version,
            @Parameter(description = "If true, permanently remove from database — every version and every history row, "
                    + "so the version given must be the current one or the request is refused with 409 — and "
                    + "additionally destroy this "
                    + "Agent's signing keys in the secrets vault — irreversibly, so an Agent restored from a "
                    + "backup afterwards cannot sign until an admin generates it a new key (POST /{id}/signing-keys). "
                    + "This also purges an Agent that was already soft-deleted, keys included. "
                    + "If false (default), soft-delete only: the vault keys are kept so the Agent stays "
                    + "restorable.")
            @QueryParam("permanent") @DefaultValue("false") Boolean permanent,
            @Parameter(description = "If true, also delete all packages "
                    + "and extension resources referenced by this agent, each at its own current version. "
                    + "Workflows still referenced by another agent — at any version — are skipped, as are workflows "
                    + "that have no live version left. "
                    + "Cascaded resources are always soft-deleted, even when permanent=true, "
                    + "so a resource shared at a different pinned version can be recovered. "
                    + "The workflow delete this cascades into reports its own skipped extensions in "
                    + "X-Cascade-Skipped; that header is not propagated onto this response.")
            @QueryParam("cascade") @DefaultValue("false") Boolean cascade,
            @Parameter(name = "endAllActiveConversations", description = "If true, end the active conversations of the agent's "
                    + "deployed versions (end reason agent-deleted) and delete it. They are ended once the agent is "
                    + "deleted, so a refused delete ends none; if some could not be ended the delete still succeeds and the "
                    + "response carries X-Conversations-Left-Open: true. Conversations paused for a human approval are neither "
                    + "counted nor ended. If false (default), a deployed agent with active conversations is refused with 409 and "
                    + "code AGENT_HAS_OPEN_CONVERSATIONS.")
            @QueryParam("endAllActiveConversations") @DefaultValue("false") Boolean endAllActiveConversations);
    // @formatter:on

    /**
     * {@link #deleteAgent} without ending open conversations: refused while there
     * are any.
     */
    default Response deleteAgent(String id, Integer version, Boolean permanent, Boolean cascade) {
        return deleteAgent(id, version, permanent, cascade, false);
    }
}
