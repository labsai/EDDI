/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import ai.labs.eddi.configs.descriptors.IRestDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.patch.PatchInstruction;
import ai.labs.eddi.configs.snippets.IRestPromptSnippetStore;
import ai.labs.eddi.configs.snippets.model.PromptSnippet;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.runtime.client.factory.IRestInterfaceFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkiverse.mcp.server.Tool;
import io.quarkiverse.mcp.server.ToolArg;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.ClientErrorException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static ai.labs.eddi.engine.mcp.McpToolUtils.errorJson;
import static ai.labs.eddi.engine.mcp.McpToolUtils.extractIdFromLocation;
import static ai.labs.eddi.engine.mcp.McpToolUtils.extractVersionFromLocation;
import static ai.labs.eddi.engine.mcp.McpToolUtils.getRestStore;
import static ai.labs.eddi.engine.mcp.McpToolUtils.requireAnyRole;
import static ai.labs.eddi.engine.mcp.McpToolUtils.toolFailure;

/**
 * MCP tools for prompt snippets — the reusable system prompt building blocks a
 * template pulls in with {@code {snippets.<name>}}. Without them an operator
 * setting agents up entirely over MCP could write a system prompt that names a
 * snippet but could not create the snippet.
 * <p>
 * <b>Every call goes through {@code /snippetstore/snippets} over the
 * loopback</b> ({@link IRestInterfaceFactory}, which forwards the MCP caller's
 * credential), exactly as {@code create_resource} reaches the other
 * configuration stores. So the REST resource's {@code @RolesAllowed}, its
 * organization binding, the per-resource access guard, the name check
 * ({@code [a-z0-9_]+}), the request size limit, the admin-action audit entry,
 * and — after every write — {@code PromptSnippetService.invalidateCache()} and
 * the Agent Health change marker are REST's, not a copy kept here. The tool's
 * own gate is the same tier ({@link McpRoles#AUTHOR}, admin/editor), so a
 * caller REST would refuse is refused before the request is made.
 * <p>
 * Dedicated tools rather than a {@code snippet} case in the generic
 * {@code *_resource} tools: those are built for workflow extensions (URI
 * cascades through workflows, the in-use guard and its {@code force} override)
 * and none of that applies to a snippet, which templates reference by name. And
 * {@link PromptSnippet} ignores unknown properties, so a raw JSON body would
 * drop a misspelt field silently; typed arguments cannot be misspelt.
 *
 * @since 6.8.0
 */
@ApplicationScoped
@McpErrorResults
@McpAuditBinding
@OrgBound
public class McpPromptSnippetTools {

    private static final Logger LOGGER = Logger.getLogger(McpPromptSnippetTools.class);

    /** {@code list_prompt_snippets} page size when the caller gives none. */
    static final int DEFAULT_LIMIT = 20;

    /**
     * {@code list_prompt_snippets} page ceiling. Each row costs one read of the
     * snippet (a descriptor does not carry the snippet's name), so the page is kept
     * small.
     */
    static final int MAX_LIMIT = 100;

    /** Longest store message passed on from a refused loopback request. */
    private static final int MAX_REFUSAL_CHARS = 500;

    private static final ObjectMapper BODY_READER = new ObjectMapper();

    private final IRestInterfaceFactory restInterfaceFactory;
    private final IJsonSerialization jsonSerialization;
    private final SecurityIdentity identity;
    private final boolean authEnabled;

    @Inject
    public McpPromptSnippetTools(IRestInterfaceFactory restInterfaceFactory, IJsonSerialization jsonSerialization, SecurityIdentity identity,
            @ConfigProperty(name = "authorization.enabled", defaultValue = "false") boolean authEnabled) {
        this.restInterfaceFactory = restInterfaceFactory;
        this.jsonSerialization = jsonSerialization;
        this.identity = identity;
        this.authEnabled = authEnabled;
    }

    @Tool(name = "list_prompt_snippets", description = "List prompt snippets — reusable system prompt building blocks a template "
            + "includes with {snippets.<name>}. Returns each snippet's id, version, name, category, description and tags (not its "
            + "content: read it with read_prompt_snippet).")
    public String listPromptSnippets(@ToolArg(description = "Filter on the snippet name or description (optional)",
                                              required = false) String filter,
                                     @ToolArg(description = "Page index (default: 0)", required = false, defaultValue = "0") Integer index,
                                     @ToolArg(description = "Page size (default: 20, max 100)", required = false,
                                              defaultValue = "20") Integer limit) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("list_prompt_snippets"));
        try {
            int page = index != null && index > 0 ? index : 0;
            int size = limit == null || limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
            var store = store();
            List<DocumentDescriptor> descriptors = store.readSnippetDescriptors(filter != null ? filter : "", page, size);
            List<Map<String, Object>> snippets = new ArrayList<>();
            for (DocumentDescriptor descriptor : descriptors) {
                snippets.add(row(store, descriptor));
            }
            var result = new LinkedHashMap<String, Object>();
            result.put("count", snippets.size());
            result.put("index", page);
            result.put("limit", size);
            result.put("snippets", snippets);
            return jsonSerialization.serialize(result);
        } catch (Exception e) {
            return failure("list_prompt_snippets", "Failed to list prompt snippets", e);
        }
    }

    /**
     * One list row: the descriptor's id and version, and the snippet's own fields
     * without its content. A snippet that cannot be read (deleted between the two
     * calls, or not visible to this caller) keeps its row with the reason, so one
     * row cannot fail the page.
     */
    private Map<String, Object> row(IRestPromptSnippetStore store, DocumentDescriptor descriptor) {
        var row = new LinkedHashMap<String, Object>();
        String uri = descriptor.getResource() != null ? descriptor.getResource().toString() : null;
        String id = extractIdFromLocation(uri);
        int version = extractVersionFromLocation(uri);
        row.put("snippetId", id);
        row.put("version", version);
        if (id == null) {
            return row;
        }
        try {
            PromptSnippet snippet = store.readSnippet(id, version);
            row.put("name", snippet.getName());
            row.put("templateVariable", templateVariable(snippet.getName()));
            row.put("category", snippet.getCategory());
            row.put("description", snippet.getDescription());
            row.put("tags", snippet.getTags());
        } catch (Exception e) {
            row.put("error", "Could not read this snippet");
            LOGGER.debugf("list_prompt_snippets: could not read snippet %s: %s", id, e.getClass().getSimpleName());
        }
        return row;
    }

    @Tool(name = "read_prompt_snippet", description = "Read a prompt snippet in full, content included.")
    public String readPromptSnippet(@ToolArg(description = "Snippet id (required)") String snippetId,
                                    @ToolArg(description = "Version (default: latest)", required = false) Integer version) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("read_prompt_snippet"));
        if (snippetId == null || snippetId.isBlank()) {
            return errorJson("snippetId is required", "BAD_REQUEST", null);
        }
        try {
            var store = store();
            int ver = version != null && version > 0 ? version : store.getCurrentVersion(snippetId);
            PromptSnippet snippet = store.readSnippet(snippetId, ver);
            var result = new LinkedHashMap<String, Object>();
            result.put("snippetId", snippetId);
            result.put("version", ver);
            result.put("templateVariable", templateVariable(snippet.getName()));
            result.put("snippet", snippet);
            return jsonSerialization.serialize(result);
        } catch (Exception e) {
            return failure("read_prompt_snippet", "Failed to read the prompt snippet", e);
        }
    }

    @McpAudited(refusalsOnly = true)
    @Tool(name = "create_prompt_snippet", description = "Create a prompt snippet. A system prompt template then includes its content "
            + "with {snippets.<name>}; templates see the new snippet at once. The content is inserted verbatim: a {…} inside it reaches "
            + "the model as literal text. Returns the snippet id and version.")
    public String createPromptSnippet(@ToolArg(description = "Name, also the template variable: lowercase letters, digits and "
            + "underscores only, e.g. cautious_mode (required)") String name,
                                      @ToolArg(description = "The prompt text (required)") String content,
                                      @ToolArg(description = "Category for grouping, e.g. governance, persona, compliance, custom (optional)",
                                               required = false) String category,
                                      @ToolArg(description = "What the snippet is for (optional)", required = false) String description,
                                      @ToolArg(description = "Comma-separated tags (optional)", required = false) String tags,
                                      @ToolArg(description = "Stored with the snippet; currently has no effect (default: true)", required = false,
                                               defaultValue = "true") Boolean templateEnabled) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("create_prompt_snippet"));
        if (name == null || name.isBlank()) {
            return errorJson("name is required", "BAD_REQUEST", null);
        }
        if (content == null || content.isBlank()) {
            return errorJson("content is required", "BAD_REQUEST", null);
        }
        try {
            var snippet = new PromptSnippet(name, category, description, content, commaSeparated(tags), !Boolean.FALSE.equals(templateEnabled));
            Response response = store().createSnippet(snippet);
            if (response.getStatus() >= 300) {
                return McpToolUtils.responseJson(jsonSerialization, response);
            }
            String location = response.getHeaderString("Location");
            var result = new LinkedHashMap<String, Object>();
            result.put("action", "created");
            result.put("snippetId", extractIdFromLocation(location));
            result.put("version", extractVersionFromLocation(location));
            result.put("name", name);
            result.put("templateVariable", templateVariable(name));
            if (location != null) {
                result.put("resourceUri", location);
            }
            nameDescriptor(extractIdFromLocation(location), location, name, description, result);
            return jsonSerialization.serialize(result);
        } catch (Exception e) {
            return failure("create_prompt_snippet", "Failed to create the prompt snippet", e);
        }
    }

    @McpAudited(refusalsOnly = true, target = 0)
    @Tool(name = "update_prompt_snippet", description = "Update a prompt snippet. Only the fields you pass change; the others keep "
            + "the values of the given version. Creates a new version, which templates see at once. Renaming changes the template "
            + "variable: prompts that use the old {snippets.<name>} render it empty.")
    public String updatePromptSnippet(@ToolArg(description = "Snippet id (required)") String snippetId,
                                      @ToolArg(description = "The current version (required): read it with read_prompt_snippet") Integer version,
                                      @ToolArg(description = "New name: lowercase letters, digits and underscores only (optional)",
                                               required = false) String name,
                                      @ToolArg(description = "New prompt text (optional)", required = false) String content,
                                      @ToolArg(description = "New category (optional)", required = false) String category,
                                      @ToolArg(description = "New description (optional)", required = false) String description,
                                      @ToolArg(description = "New comma-separated tags, replacing the old ones; empty clears them (optional)",
                                               required = false) String tags,
                                      @ToolArg(description = "Stored with the snippet; currently has no effect (optional)",
                                               required = false) Boolean templateEnabled) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("update_prompt_snippet"));
        if (snippetId == null || snippetId.isBlank()) {
            return errorJson("snippetId is required", "BAD_REQUEST", null);
        }
        if (version == null || version <= 0) {
            return errorJson("version is required: read the current one with read_prompt_snippet", "BAD_REQUEST", null);
        }
        if (content != null && content.isBlank()) {
            return errorJson("content must not be blank; delete the snippet instead", "BAD_REQUEST", null);
        }
        try {
            var store = store();
            PromptSnippet snippet = store.readSnippet(snippetId, version);
            if (name != null) {
                snippet.setName(name);
            }
            if (content != null) {
                snippet.setContent(content);
            }
            if (category != null) {
                snippet.setCategory(category);
            }
            if (description != null) {
                snippet.setDescription(description);
            }
            if (tags != null) {
                snippet.setTags(commaSeparated(tags));
            }
            if (templateEnabled != null) {
                snippet.setTemplateEnabled(templateEnabled);
            }
            Response response = store.updateSnippet(snippetId, version, snippet);
            if (response.getStatus() >= 300) {
                return McpToolUtils.responseJson(jsonSerialization, response);
            }
            String location = response.getHeaderString("Location");
            var result = new LinkedHashMap<String, Object>();
            result.put("action", "updated");
            result.put("snippetId", snippetId);
            result.put("previousVersion", version);
            result.put("newVersion", extractVersionFromLocation(location));
            result.put("name", snippet.getName());
            result.put("templateVariable", templateVariable(snippet.getName()));
            if (location != null) {
                result.put("resourceUri", location);
            }
            if (name != null || description != null) {
                nameDescriptor(snippetId, location, name, description, result);
            }
            return jsonSerialization.serialize(result);
        } catch (Exception e) {
            return failure("update_prompt_snippet", "Failed to update the prompt snippet", e);
        }
    }

    @McpAudited(refusalsOnly = true, target = 0)
    @Tool(name = "delete_prompt_snippet", description = "Delete a prompt snippet. Soft-deletes by default; permanent=true removes it "
            + "for good. Templates that use it render {snippets.<name>} empty from then on.")
    public String deletePromptSnippet(@ToolArg(description = "Snippet id (required)") String snippetId,
                                      @ToolArg(description = "The current version (required): read it with read_prompt_snippet") Integer version,
                                      @ToolArg(description = "Delete permanently? (default: false)", required = false,
                                               defaultValue = "false") Boolean permanent) {
        requireAnyRole(identity, authEnabled, McpToolTiers.of("delete_prompt_snippet"));
        if (snippetId == null || snippetId.isBlank()) {
            return errorJson("snippetId is required", "BAD_REQUEST", null);
        }
        if (version == null || version <= 0) {
            return errorJson("version is required: read the current one with read_prompt_snippet", "BAD_REQUEST", null);
        }
        try {
            boolean isPermanent = Boolean.TRUE.equals(permanent);
            Response response = store().deleteSnippet(snippetId, version, isPermanent);
            if (response != null && response.getStatus() >= 300) {
                return McpToolUtils.responseJson(jsonSerialization, response);
            }
            var result = new LinkedHashMap<String, Object>();
            result.put("action", "deleted");
            result.put("snippetId", snippetId);
            result.put("version", version);
            result.put("permanent", isPermanent);
            return jsonSerialization.serialize(result);
        } catch (Exception e) {
            return failure("delete_prompt_snippet", "Failed to delete the prompt snippet", e);
        }
    }

    /**
     * Names the snippet's descriptor after it, as the Manager does after it creates
     * a resource: the snippet store does not, so without this a snippet made here
     * would be listed untitled in the Manager and {@code filter} on
     * {@code list_prompt_snippets} would never match it. A failure leaves the
     * snippet in place, and the result says so in {@code warning}.
     */
    private void nameDescriptor(String id, String location, String name, String description, Map<String, Object> result) {
        if (id == null || location == null) {
            // Without the Location header the new version is unknown; patching a guessed
            // one would aim at a stale version, so say the name was not set instead.
            result.put("warning", "The snippet was saved, but the response named no new version, so its descriptor name was not set: "
                    + "list_prompt_snippets filter will not find it by name");
            return;
        }
        int version = extractVersionFromLocation(location);
        try {
            var descriptor = new DocumentDescriptor();
            if (name != null) {
                descriptor.setName(name);
            }
            if (description != null) {
                descriptor.setDescription(description);
            }
            var patch = new PatchInstruction<DocumentDescriptor>();
            patch.setOperation(PatchInstruction.PatchOperation.SET);
            patch.setDocument(descriptor);
            getRestStore(restInterfaceFactory, IRestDocumentDescriptorStore.class).patchDescriptor(id, version, patch);
        } catch (RuntimeException e) {
            LOGGER.warnf("MCP prompt snippet %s: saved, but naming its descriptor failed (%s)", id, e.getClass().getSimpleName());
            result.put("warning", "The snippet was saved, but its descriptor name could not be set: list_prompt_snippets filter will not find "
                    + "it by name");
        }
    }

    private IRestPromptSnippetStore store() {
        return getRestStore(restInterfaceFactory, IRestPromptSnippetStore.class);
    }

    private static String templateVariable(String name) {
        return name == null ? null : "{snippets." + name + "}";
    }

    private static List<String> commaSeparated(String value) {
        List<String> entries = new ArrayList<>();
        if (value == null || value.isBlank()) {
            return entries;
        }
        for (String part : value.split(",")) {
            if (!part.isBlank()) {
                entries.add(part.trim());
            }
        }
        return entries;
    }

    /**
     * The tool error for a failed call. A 400, 404, 409 or 413 that the snippet
     * resource answered over the loopback arrives as a plain
     * {@link WebApplicationException} — not a {@link ClientErrorException} — which
     * {@link McpToolUtils#toolFailure} would report as an internal failure with a
     * reference id, hiding the reason the caller can act on (a name that is not
     * {@code [a-z0-9_]+}, an unknown id, a stale version). That reason is the
     * resource's own message, written for the API caller, so it is passed on;
     * everything else goes to {@code toolFailure}.
     */
    private String failure(String tool, String what, Exception e) {
        String refusal = loopbackClientError(e, what);
        if (refusal != null) {
            LOGGER.debugf("%s refused over the loopback: %s", tool, refusal);
            return refusal;
        }
        return toolFailure(LOGGER, tool, what, e);
    }

    static String loopbackClientError(Throwable e, String what) {
        if (!(e instanceof WebApplicationException web) || e instanceof ClientErrorException || web.getResponse() == null) {
            return null;
        }
        int status = web.getResponse().getStatus();
        String code = switch (status) {
            case 400 -> "BAD_REQUEST";
            case 404 -> "NOT_FOUND";
            case 409 -> "CONFLICT";
            case 413 -> "BAD_REQUEST";
            default -> null;
        };
        if (code == null) {
            return null;
        }
        String reason = bodyMessage(web.getResponse());
        if (reason == null) {
            reason = switch (status) {
                case 404 -> "The prompt snippet or version does not exist";
                case 409 -> "The version is not the current one: read the snippet again and retry";
                case 413 -> "The request is larger than this server accepts: shorten the content";
                default -> "The request was rejected (HTTP 400)";
            };
        }
        return errorJson(what + ": " + reason, code, null);
    }

    /**
     * The message of an EDDI error body: {@code message} of {@code {"error",
     * "message"}}, else {@code error}, else a plain-text body. {@code null} when
     * there is none or it cannot be read.
     */
    private static String bodyMessage(Response response) {
        try {
            Object entity = null;
            try {
                entity = response.getEntity();
            } catch (RuntimeException notBuffered) {
                // an inbound response: read below
            }
            if (entity instanceof Map<?, ?> map) {
                return bounded(firstText(map.get("message"), map.get("error")));
            }
            String body = entity instanceof String text ? text : response.readEntity(String.class);
            if (body == null || body.isBlank()) {
                return null;
            }
            String trimmed = body.trim();
            if (trimmed.startsWith("{")) {
                JsonNode node = BODY_READER.readTree(trimmed);
                JsonNode message = node.get("message");
                JsonNode error = node.get("error");
                return bounded(firstText(message != null && message.isTextual() ? message.asText() : null,
                        error != null && error.isTextual() ? error.asText() : null));
            }
            return bounded(trimmed);
        } catch (RuntimeException | IOException unreadable) {
            return null;
        }
    }

    private static String firstText(Object first, Object second) {
        if (first instanceof String text && !text.isBlank()) {
            return text;
        }
        return second instanceof String text && !text.isBlank() ? text : null;
    }

    private static String bounded(String text) {
        if (text == null) {
            return null;
        }
        return text.length() > MAX_REFUSAL_CHARS ? text.substring(0, MAX_REFUSAL_CHARS) + "…" : text;
    }
}
