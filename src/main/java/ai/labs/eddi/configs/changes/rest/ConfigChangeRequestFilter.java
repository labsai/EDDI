/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes.rest;

import ai.labs.eddi.configs.changes.ChangeContext;
import ai.labs.eddi.configs.changes.ChangeContextCodec;
import ai.labs.eddi.configs.changes.ChangeNotePolicy;
import ai.labs.eddi.configs.changes.ChangeOrigin;
import ai.labs.eddi.configs.changes.ConfigChangeContext;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.annotation.Priority;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Establishes the {@link ChangeContext} of a REST request before its resource
 * method runs, and enforces the change-note policy on configuration writes.
 * <p>
 * A request carrying a validly signed {@code X-EDDI-Change-Context} header is
 * an inner loopback call made by this process (an MCP tool, the cascade, an
 * import, a dynamic agent): it keeps that context. Every other request is an
 * {@code API} write by the authenticated principal, with the caller's optional
 * {@code X-EDDI-Client}, {@code X-EDDI-Change-Note}, {@code X-EDDI-Changeset}
 * and {@code X-EDDI-Restored-From} headers. See
 * {@code docs/config-change-history.md}.
 */
@Provider
@Priority(Priorities.USER)
public class ConfigChangeRequestFilter implements ContainerRequestFilter {

    public static final String CLIENT_HEADER = "X-EDDI-Client";
    public static final String NOTE_HEADER = "X-EDDI-Change-Note";
    public static final String CHANGESET_HEADER = "X-EDDI-Changeset";
    public static final String RESTORED_FROM_HEADER = "X-EDDI-Restored-From";

    private static final Pattern CHANGESET = Pattern.compile("[A-Za-z0-9._:-]{1,64}");
    private static final int MAX_CLIENT_LENGTH = 64;

    /**
     * The configuration collections a note can be required for. Paths below them
     * count too ({@code /agentstore/agents/{id}/cascade}), except for groups, whose
     * sub-resources (workspace, outcomes, budget) are not configuration versions.
     */
    private static final List<String> CONFIG_COLLECTIONS = List.of("agentstore/agents", "workflowstore/workflows", "llmstore/llms",
            "rulestore/rulesets", "apicallstore/apicalls", "mcpcallsstore/mcpcalls", "ragstore/rags", "outputstore/outputsets",
            "propertysetterstore/propertysetters", "parserstore/parsers", "dictionarystore/dictionaries", "snippetstore/snippets",
            "channelstore/channels", "connectionstore/connections", "groupstore/groups");

    private static final Set<String> WRITES = Set.of("POST", "PUT", "PATCH", "DELETE");

    private static final String IMPORT_PATH = "backup/import";
    private static final String SYNC_PATH = "backup/import/sync";

    private final ConfigChangeContext context;
    private final ChangeContextCodec codec;
    private final ChangeNotePolicy notePolicy;
    private final Instance<SecurityIdentity> securityIdentity;

    @Inject
    public ConfigChangeRequestFilter(ConfigChangeContext context, ChangeContextCodec codec, ChangeNotePolicy notePolicy,
            Instance<SecurityIdentity> securityIdentity) {
        this.context = context;
        this.codec = codec;
        this.notePolicy = notePolicy;
        this.securityIdentity = securityIdentity;
    }

    @Override
    public void filter(ContainerRequestContext request) {
        String method = request.getMethod();
        if (method == null || !WRITES.contains(method.toUpperCase())) {
            return;
        }
        String path = request.getUriInfo().getPath();
        // Only an agent save carries the flag; a delete or a duplicate has none.
        boolean agentSave = isAgentWrite(path) && ("PUT".equalsIgnoreCase(method) || "PATCH".equalsIgnoreCase(method));
        Boolean compatible = agentSave ? Boolean.valueOf(request.getUriInfo().getQueryParameters().getFirst("compatible")) : null;

        var forwarded = codec.decode(request.getHeaderString(ChangeContextCodec.HEADER));
        if (forwarded.isPresent()) {
            // The note was checked where this context was established.
            context.attachToRequest(forwarded.get().withCompatible(compatible));
            return;
        }

        String note;
        try {
            note = notePolicy.accept(decodeNote(request.getHeaderString(NOTE_HEADER)), isConfigWrite(path));
        } catch (ChangeNotePolicy.NoteRejectedException e) {
            request.abortWith(Response.status(Response.Status.BAD_REQUEST).type(MediaType.TEXT_PLAIN).entity(e.getMessage()).build());
            return;
        }
        ChangeOrigin origin = ChangeOrigin.API;
        String via = null;
        String p = normalize(path);
        // The endpoint invoked, not anything the caller says: imports and syncs write
        // their versions in-process, on this request.
        if (p.startsWith(SYNC_PATH)) {
            origin = ChangeOrigin.SYNC;
            via = syncSource(request.getUriInfo().getQueryParameters().getFirst("sourceUrl"));
        } else if (p.startsWith(IMPORT_PATH)) {
            origin = ChangeOrigin.IMPORT;
            via = "zip import";
        }
        context.attachToRequest(new ChangeContext(actor(), origin, client(request.getHeaderString(CLIENT_HEADER)), via, note,
                changeset(request.getHeaderString(CHANGESET_HEADER)), restoredFrom(request.getHeaderString(RESTORED_FROM_HEADER)),
                compatible));
    }

    /** The source instance of a sync, as {@code sync from host:port}. */
    static String syncSource(String sourceUrl) {
        if (sourceUrl == null || sourceUrl.isBlank()) {
            return "sync";
        }
        try {
            URI uri = URI.create(sourceUrl.trim());
            if (uri.getHost() == null) {
                return "sync";
            }
            return "sync from " + uri.getHost() + (uri.getPort() > 0 ? ":" + uri.getPort() : "");
        } catch (IllegalArgumentException e) {
            return "sync";
        }
    }

    private static String decodeNote(String header) throws ChangeNotePolicy.NoteRejectedException {
        if (header == null) {
            return null;
        }
        try {
            // Percent-encoded UTF-8; '+' stays a plus sign, as encodeURIComponent leaves
            // it.
            return URLDecoder.decode(header.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new ChangeNotePolicy.NoteRejectedException(NOTE_HEADER + " must be percent-encoded UTF-8");
        }
    }

    private String actor() {
        try {
            if (securityIdentity == null || !securityIdentity.isResolvable()) {
                return ChangeContext.ANONYMOUS_ACTOR;
            }
            SecurityIdentity identity = securityIdentity.get();
            if (identity == null || identity.isAnonymous() || identity.getPrincipal() == null) {
                return ChangeContext.ANONYMOUS_ACTOR;
            }
            String name = identity.getPrincipal().getName();
            return name == null || name.isBlank() ? ChangeContext.ANONYMOUS_ACTOR : name;
        } catch (RuntimeException e) {
            return ChangeContext.ANONYMOUS_ACTOR;
        }
    }

    static String client(String header) {
        if (header == null) {
            return null;
        }
        String cleaned = header.replaceAll("\\p{Cntrl}", "").trim();
        if (cleaned.isEmpty()) {
            return null;
        }
        return cleaned.length() > MAX_CLIENT_LENGTH ? cleaned.substring(0, MAX_CLIENT_LENGTH) : cleaned;
    }

    /**
     * The caller's changeset id when well-formed, otherwise a new one for this
     * request.
     */
    static String changeset(String header) {
        if (header != null && CHANGESET.matcher(header.trim()).matches()) {
            return header.trim();
        }
        return UUID.randomUUID().toString();
    }

    static Integer restoredFrom(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        try {
            int version = Integer.parseInt(header.trim());
            return version > 0 ? version : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static boolean isConfigWrite(String path) {
        String p = normalize(path);
        for (String collection : CONFIG_COLLECTIONS) {
            if (p.equals(collection) || p.startsWith(collection + "/")) {
                if (collection.equals("groupstore/groups")) {
                    // The group itself, not its workspace, outcomes, lessons or budget.
                    return p.split("/").length <= 3;
                }
                return true;
            }
        }
        return false;
    }

    private static boolean isAgentWrite(String path) {
        String p = normalize(path);
        return p.startsWith("agentstore/agents/") && p.split("/").length == 3;
    }

    private static String normalize(String path) {
        if (path == null) {
            return "";
        }
        String p = path.startsWith("/") ? path.substring(1) : path;
        return p.endsWith("/") ? p.substring(0, p.length() - 1) : p;
    }
}
