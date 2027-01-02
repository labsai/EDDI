/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit.Surface;
import ai.labs.eddi.engine.documents.library.rest.AddLibraryDocumentRequest;
import ai.labs.eddi.engine.documents.library.rest.LibraryDocumentPage;
import ai.labs.eddi.engine.documents.library.rest.RestDocumentLibrary;
import ai.labs.eddi.engine.hitl.oversight.OversightErrors;
import ai.labs.eddi.engine.org.OrgBound;
import io.quarkiverse.mcp.server.Tool;
import io.quarkiverse.mcp.server.ToolArg;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static ai.labs.eddi.engine.mcp.McpToolUtils.errorJson;
import static ai.labs.eddi.engine.mcp.McpToolUtils.requireAnyRole;
import static ai.labs.eddi.engine.mcp.McpToolUtils.responseJson;
import static ai.labs.eddi.engine.mcp.McpToolUtils.toolFailure;

/**
 * MCP tools for the document library (WP-5b.4, design D§12.8): the caller's
 * personal library, and the team libraries they belong to.
 * <p>
 * <b>One path, not two.</b> Every tool calls the in-process
 * {@link RestDocumentLibrary} — the same code {@code /documentlibrary} runs —
 * so whose library it is, which team the caller may reach, which files are
 * withheld, the quotas and the uniform "not found" are decided exactly as over
 * REST, and the team-library audit records are written by the same calls, with
 * {@link Surface#MCP} as the surface.
 * <p>
 * <b>Whose library:</b> always the MCP caller's own, from the identity of the
 * request (its token) — MCP runs outside a conversation, so there is no
 * conversation user to ask. No tool takes a user id or an owner: a caller names
 * a document by its {@code ref} and, for a team library, the team, and a
 * document of another user's library — or of a team the caller is not a
 * verified member of — answers {@code NOT_FOUND}, exactly like an unknown one.
 * <p>
 * <b>Adding to a team</b> through {@code add_library_document} is the user
 * acting directly, so it needs no further approval (the call is the
 * confirmation the in-conversation {@code addToTeamLibrary} asks for). Only a
 * verified member adds. Neither a team add nor a team removal may come from an
 * agent's own tool call: {@link RestDocumentLibrary} refuses a request carrying
 * the agent-call marker, and the refusal keeps its code,
 * {@link OversightErrors#AGENT_ORIGINATED}.
 * <p>
 * <b>Search is lexical</b> and over titles, names and file names — not the
 * documents' text — until the semantic document index; the result says so.
 * Downloading a document's bytes stays on REST ({@code GET
 * /documentlibrary/documents/{ref}/content}).
 * <p>
 * Tier {@link McpRoles#LIBRARY}, equal to the REST {@code @RolesAllowed}.
 *
 * @since 6.8.0
 */
@ApplicationScoped
@McpErrorResults
@McpAuditBinding
@OrgBound
public class McpDocumentLibraryTools {

    private static final Logger LOGGER = Logger.getLogger(McpDocumentLibraryTools.class);

    /**
     * The five library tools, which {@link McpToolFilter} hides where no library
     * can exist.
     */
    static final Set<String> TOOLS = Set.of("list_library_documents", "read_library_document", "search_library_document",
            "add_library_document", "delete_library_document");

    /** What {@code search_library_document} searches, stated in its result. */
    static final String SEARCH_MODE = "lexical";
    static final String SEARCHED = "Titles, names and file names, ignoring case — not the documents' text. Searching inside documents "
            + "comes with the semantic document index.";

    private final RestDocumentLibrary library;
    private final IJsonSerialization jsonSerialization;
    private final SecurityIdentity identity;
    private final boolean authEnabled;

    @Inject
    public McpDocumentLibraryTools(RestDocumentLibrary library, IJsonSerialization jsonSerialization, SecurityIdentity identity,
            @ConfigProperty(name = "authorization.enabled", defaultValue = "false") boolean authEnabled) {
        this.library = library;
        this.jsonSerialization = jsonSerialization;
        this.identity = identity;
        this.authEnabled = authEnabled;
    }

    @Tool(name = "list_library_documents", description = "List your document library: the documents you (or an agent in one of your "
            + "conversations) saved so that they outlive their conversation, most recently opened first. With team (team:<path>, as "
            + "the workspaces list names it) it lists that team's library instead, only for a verified member of the team or an "
            + "administrator; anyone else gets NOT_FOUND. Each document has a ref, used by read_library_document and "
            + "delete_library_document. To find documents by words, use search_library_document.")
    public String listLibraryDocuments(@ToolArg(description = "A team space (team:<path>): list that team's library instead of yours",
                                                required = false) String team,
                                       @ToolArg(description = "self or global, personal library only; omit for both",
                                                required = false) String scope,
                                       @ToolArg(description = "Also list removed (hidden) documents; of a team only those you contributed, or all for an administrator. Default: false",
                                                required = false) Boolean includeRemoved,
                                       @ToolArg(description = "Documents to skip. Default: 0", required = false) Integer offset,
                                       @ToolArg(description = "Page size. Default: 50, also for 0 or a negative number; at most the deployment's listing limit",
                                                required = false) Integer limit) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("list_library_documents"));
        try {
            return json(library.listDocuments(Surface.MCP, blankToNull(scope), null, includeRemoved, offset, limit, blankToNull(team)));
        } catch (WebApplicationException e) {
            return refusal(e);
        } catch (Exception e) {
            return toolFailure(LOGGER, "list_library_documents", e);
        }
    }

    @Tool(name = "read_library_document", description = "Read one library document's details: name, title, scope, team, type, size, "
            + "pages, processing state, when it was saved, last opened, removed and when it expires, and for a team document who "
            + "contributed it. A removed document is returned too, with removedAt set; one of a team only to its contributor or an "
            + "administrator. A document that is not yours, or of a team you are not a member of, answers NOT_FOUND like an unknown "
            + "one. The bytes are downloaded over REST, not here.")
    public String readLibraryDocument(@ToolArg(description = "The document's ref, from list_library_documents (required)") String ref,
                                      @ToolArg(description = "The team space (team:<path>) whose library holds it; omit for your own",
                                               required = false) String team) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("read_library_document"));
        if (isBlank(ref)) {
            return errorJson("ref is required", "BAD_REQUEST", null);
        }
        try {
            return json(library.readDocument(ref.strip(), blankToNull(team)));
        } catch (WebApplicationException e) {
            return refusal(e);
        } catch (Exception e) {
            return toolFailure(LOGGER, "read_library_document", e);
        }
    }

    @Tool(name = "search_library_document", description = "Find library documents by words. The search is lexical: it matches part of a "
            + "document's title, name or file name, ignoring case, and not the documents' text (searching inside documents comes with "
            + "the semantic document index); the result says so. With team (team:<path>) it searches that team's library, for a "
            + "verified member or an administrator; the search is recorded in the team's audit trail without its words.")
    @McpAudited(target = {1})
    public String searchLibraryDocument(@ToolArg(description = "Words from a title, name or file name (required)") String query,
                                        @ToolArg(description = "A team space (team:<path>): search that team's library instead of yours",
                                                 required = false) String team,
                                        @ToolArg(description = "Documents to skip. Default: 0", required = false) Integer offset,
                                        @ToolArg(description = "Page size. Default: 50, also for 0 or a negative number; at most the deployment's listing limit",
                                                 required = false) Integer limit) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("search_library_document"));
        if (isBlank(query)) {
            return errorJson("query is required", "BAD_REQUEST", null);
        }
        try {
            LibraryDocumentPage page = library.listDocuments(Surface.MCP, null, query, false, offset, limit, blankToNull(team));
            if (page == null) {
                return errorJson("The document library returned nothing", "INTERNAL", null);
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("search", SEARCH_MODE);
            result.put("searched", SEARCHED);
            result.put("items", page.items());
            result.put("offset", page.offset());
            result.put("limit", page.limit());
            result.put("total", page.total());
            result.put("truncated", page.truncated());
            return jsonSerialization.serialize(result);
        } catch (WebApplicationException e) {
            return refusal(e);
        } catch (Exception e) {
            return toolFailure(LOGGER, "search_library_document", e);
        }
    }

    @Tool(name = "add_library_document", description = "Save a file of one of your own conversations to your document library, or with "
            + "team (team:<path>) to that team's library. Nothing is copied: the file moves into the library and the conversation "
            + "keeps reading it. Only a file uploaded to that conversation, once. CONFLICT: the file belongs to a turn an input "
            + "guardrail refused, an A2A peer reached the conversation, the library is full, a large PDF is still being read (the message says so; "
            + "try again later), or its reading is not allowed (GDPR restriction; do not retry). UNAVAILABLE: a turn of the conversation "
            + "is still running, so try again when it has finished. A team add is your own confirmation, so add only what the person you act "
            + "for wants the team to have; it needs verified membership of the team, and an agent's own tool call cannot make it. "
            + "The title is the one given or the file name, never the document's own.")
    @McpAudited(target = {0, 4})
    public String addLibraryDocument(@ToolArg(description = "Your conversation the file was uploaded to (required)") String conversationId,
                                     @ToolArg(description = "The file's storageRef, as that conversation's attachments list it (required)") String storageRef,
                                     @ToolArg(description = "Title to save it under; omit for the file name", required = false) String title,
                                     @ToolArg(description = "self (only that conversation's agent sees it) or global (all your agents), "
                                             + "personal library only. Default: self when the deployment offers it", required = false) String scope,
                                     @ToolArg(description = "A team space (team:<path>): add to that team's library instead of yours",
                                              required = false) String team) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("add_library_document"));
        if (isBlank(conversationId) || isBlank(storageRef)) {
            return errorJson("conversationId and storageRef are required", "BAD_REQUEST", null);
        }
        try {
            return responseJson(jsonSerialization, library.addDocument(Surface.MCP,
                    new AddLibraryDocumentRequest(conversationId.strip(), storageRef.strip(), blankToNull(scope), title, blankToNull(team))));
        } catch (WebApplicationException e) {
            return refusal(e);
        } catch (Exception e) {
            return toolFailure(LOGGER, "add_library_document", e);
        }
    }

    @Tool(name = "delete_library_document", description = "Remove a document from your library, or with team (team:<path>) from that "
            + "team's library. Soft: the document is hidden from listings and from the conversations that opened it, and can be "
            + "restored over REST until it is purged for good (30 days after the removal, unless the deployment changed it). A team "
            + "document only by its contributor, still a member of the team, or an administrator, and never by an agent's own tool "
            + "call. Removing a removed document returns it unchanged.")
    @McpAudited(target = {1})
    public String deleteLibraryDocument(@ToolArg(description = "The document's ref, from list_library_documents (required)") String ref,
                                        @ToolArg(description = "The team space (team:<path>) whose library holds it; omit for your own",
                                                 required = false) String team) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("delete_library_document"));
        if (isBlank(ref)) {
            return errorJson("ref is required", "BAD_REQUEST", null);
        }
        try {
            return json(library.removeDocument(Surface.MCP, ref.strip(), blankToNull(team)));
        } catch (WebApplicationException e) {
            return refusal(e);
        } catch (Exception e) {
            return toolFailure(LOGGER, "delete_library_document", e);
        }
    }

    // ------------------------------------------------------------------ helpers

    private String json(Object value) throws Exception {
        if (value == null) {
            return errorJson("The document library returned nothing", "INTERNAL", null);
        }
        return jsonSerialization.serialize(value);
    }

    /**
     * A refusal of the library, with the status and message REST answers: the one
     * {@code NOT_FOUND} for anything not the caller's, {@code CONFLICT} for a
     * withheld file, a full library, a file still being read or one whose reading a
     * restriction does not allow, {@code UNAVAILABLE} for a store that could not be
     * read. Its body is written for the caller and holds no internals. A team write
     * refused because an agent's tool call made it keeps its own code:
     * {@code FORBIDDEN} would read as a missing role.
     */
    private String refusal(WebApplicationException e) {
        try {
            if (e.getResponse() != null && e.getResponse().getEntity() instanceof Map<?, ?> body
                    && OversightErrors.AGENT_ORIGINATED.equals(body.get("code")) && body.get("error") instanceof String message) {
                return errorJson(message, OversightErrors.AGENT_ORIGINATED, null);
            }
            return responseJson(jsonSerialization, e.getResponse());
        } catch (Exception serialization) {
            return toolFailure(LOGGER, "document library", serialization);
        }
    }

    private static String blankToNull(String value) {
        return isBlank(value) ? null : value.strip();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
