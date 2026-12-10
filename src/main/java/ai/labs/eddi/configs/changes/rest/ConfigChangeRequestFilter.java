/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes.rest;

import java.util.stream.Collectors;
import ai.labs.eddi.engine.org.OrgNeutral;
import jakarta.ws.rs.core.PathSegment;
import ai.labs.eddi.configs.changes.ChangeContext;
import ai.labs.eddi.configs.changes.ChangeContextCodec;
import ai.labs.eddi.configs.changes.ChangeNotePolicy;
import ai.labs.eddi.configs.changes.ChangeOrigin;
import ai.labs.eddi.configs.changes.ConfigChangeContext;
import ai.labs.eddi.secrets.sanitize.SecretRedactionFilter;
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
import java.time.Instant;
import java.util.List;
import java.util.Locale;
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
@OrgNeutral("reads change headers into the request-scoped change context; reads no org data")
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

    /**
     * Endpoints outside the configuration collections that write configuration,
     * in-process or through the loopback: agent setup, the API-agent setup and its
     * re-sync, and group template instantiation. A note is asked for here, before
     * anything (a vaulted credential, a first resource) is written, and carried to
     * the loopback writes in the forwarded context. In {@code required} mode a dry
     * run is asked too: the body is not read at this point.
     */
    private static final List<Pattern> CONFIG_ENTRYPOINTS = List.of(Pattern.compile("administration/agents/setup(-api)?"),
            Pattern.compile("administration/agents/[^/]+/setup-api/sync"), Pattern.compile("groupstore/templates/[^/]+/instantiate"));

    /**
     * Where a note is recorded but never required: sharing changes who can use a
     * resource, not its content (see {@code ResourceSharingService}).
     */
    private static final Pattern NOTE_OPTIONAL = Pattern.compile("descriptorstore/descriptors/[^/]+/shares(/.*)?");

    private static final Set<String> WRITES = Set.of("POST", "PUT", "PATCH", "DELETE");

    /**
     * {@code POST}s under a configuration collection that only read. They write no
     * configuration version, no descriptor and no change-log row, so a note is
     * never asked for them; their own access checks still apply. Each is a
     * {@code POST} only because it takes a body:
     * <ul>
     * <li>the reverse-reference lookups, whose body is the referenced URI;</li>
     * <li>OpenAPI endpoint discovery and MCP tool discovery, which fetch a spec or
     * probe a server and return what they found, for the caller to save afterwards
     * (a save that is asked);</li>
     * <li>a knowledge base's test search and retrieval benchmark, which embed
     * queries and search the vector store as an agent's retrieval does — the
     * vector-space bookkeeping a first search can record is runtime state, not a
     * configuration version;</li>
     * <li>a source preview, which crawls and reports, embedding and recording
     * nothing ({@code IngestionPipeline.Mode.PREVIEW}).</li>
     * </ul>
     * Matched as whole paths: a deeper path, another method on the same path, or a
     * write to the resource itself is still a configuration write. A source
     * {@code run} or an {@code ingest} is not here: it writes the knowledge base's
     * content.
     */
    private static final List<Pattern> READ_ONLY_POSTS = List.of(Pattern.compile("agentstore/agents/descriptors"),
            Pattern.compile("workflowstore/workflows/descriptors"), Pattern.compile("apicallstore/apicalls/discover-endpoints"),
            Pattern.compile("mcpcallsstore/mcpcalls/discover-tools"), Pattern.compile("ragstore/rags/[^/]+/(search|evaluate)"),
            Pattern.compile("ragstore/rags/[^/]+/sources/[^/]+/preview"));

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
        // The admission time, taken before anything else runs: the erasure check of
        // the rows this request writes is measured from here (ConfigChangeRecorder).
        Instant admittedAt = ChangeContext.admittedNow();
        String path = pathOf(request);
        // Only an agent save carries the flag; a delete or a duplicate has none.
        boolean agentSave = isAgentWrite(path) && ("PUT".equalsIgnoreCase(method) || "PATCH".equalsIgnoreCase(method));
        Boolean compatible = agentSave ? Boolean.valueOf(request.getUriInfo().getQueryParameters().getFirst("compatible")) : null;

        boolean configWrite = isConfigWrite(method, path);
        var forwarded = codec.decode(request.getHeaderString(ChangeContextCodec.HEADER));
        if (forwarded.isPresent()) {
            ChangeContext inner = forwarded.get();
            // A server-established origin (MCP, cascade, import, agent…) answers for its
            // own note where it was bound. A forwarded API context does not: the outer
            // request may have been an endpoint outside the configuration collections
            // (agent setup, a group template), whose loopback writes would otherwise
            // land without the note required here.
            if (inner.origin() == ChangeOrigin.API && configWrite && notePolicy.mode() == ChangeNotePolicy.Mode.REQUIRED
                    && inner.note() == null) {
                reject(request, "This deployment requires a change note: send the X-EDDI-Change-Note header with the request that "
                        + "made this change (percent-encoded UTF-8, at most " + notePolicy.maxLength() + " characters)");
                return;
            }
            context.attachToRequest(inner.withCompatible(compatible));
            return;
        }

        String p = normalize(path);
        boolean noteRequired = configWrite || isConfigEntrypoint(p);
        String note = null;
        // A note is read only where one is recorded; elsewhere the header is ignored,
        // so a stray or malformed header cannot fail a conversation or other write.
        // With notes off it is ignored everywhere, malformed or not.
        if (recordsChange(method, path) && notePolicy.mode() != ChangeNotePolicy.Mode.OFF) {
            try {
                note = notePolicy.accept(decodeNote(request.getHeaderString(NOTE_HEADER)), noteRequired);
            } catch (ChangeNotePolicy.NoteRejectedException e) {
                reject(request, e.getMessage());
                return;
            }
        }
        ChangeOrigin origin = ChangeOrigin.API;
        String via = null;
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
                compatible, admittedAt));
    }

    private static void reject(ContainerRequestContext request, String message) {
        request.abortWith(Response.status(Response.Status.BAD_REQUEST).type(MediaType.TEXT_PLAIN).entity(message).build());
    }

    /**
     * The request path from its segments, so a matrix parameter
     * ({@code /agentstore/agents;x=1/…}) cannot hide a configuration path from the
     * checks below. Falls back to {@link jakarta.ws.rs.core.UriInfo#getPath()}.
     */
    public static String pathOf(ContainerRequestContext request) {
        List<PathSegment> segments = request.getUriInfo().getPathSegments();
        if (segments == null || segments.isEmpty()) {
            return request.getUriInfo().getPath();
        }
        return segments.stream().map(PathSegment::getPath).filter(s -> s != null && !s.isEmpty()).collect(Collectors.joining("/", "/", ""));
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
     * <p>
     * An id shaped like a credential ({@code sk-…}) is replaced too: the audit
     * ledger redacts it in its record, which would then name a different changeset
     * than the change-log rows and no longer match the note digest computed over
     * it. Deciding once, here, keeps the id the same in every record.
     */
    static String changeset(String header) {
        if (header != null) {
            String id = header.trim();
            if (CHANGESET.matcher(id).matches() && id.equals(SecretRedactionFilter.redact(id))) {
                return id;
            }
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

    /**
     * Whether a write request ({@code POST}, {@code PUT}, {@code PATCH},
     * {@code DELETE}) to {@code path} writes configuration: one under a
     * configuration collection, other than the read-only {@code POST}s in
     * {@code READ_ONLY_POSTS}.
     */
    public static boolean isConfigWrite(String method, String path) {
        String p = normalize(path);
        if ("POST".equalsIgnoreCase(method) && isReadOnlyPost(p)) {
            return false;
        }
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

    /**
     * Whether a write request to {@code path} is one whose change-history rows the
     * request's change context stamps, so a note is read for it and the audit
     * ledger's record of it carries the changeset and the note's keyed digest
     * ({@code AdminActionAuditFilter}): a {@linkplain #isConfigWrite configuration
     * write}, a configuration entry point (agent setup, a group template), an
     * import or a sync, and a sharing change. The one classification for both, so
     * wherever a note is accepted the ledger's record of the request carries its
     * changeset and, when the ledger has a signing key, the note's digest (no
     * record at all when administrative-action records or the ledger are off). The
     * read-only {@code POST}s are not among them.
     */
    public static boolean recordsChange(String method, String path) {
        if (method == null || !WRITES.contains(method.toUpperCase(Locale.ROOT))) {
            return false;
        }
        String p = normalize(path);
        return isConfigWrite(method, path) || isConfigEntrypoint(p) || p.startsWith(IMPORT_PATH) || NOTE_OPTIONAL.matcher(p).matches();
    }

    private static boolean isReadOnlyPost(String normalizedPath) {
        for (Pattern readOnly : READ_ONLY_POSTS) {
            if (readOnly.matcher(normalizedPath).matches()) {
                return true;
            }
        }
        return false;
    }

    static boolean isConfigEntrypoint(String normalizedPath) {
        for (Pattern entrypoint : CONFIG_ENTRYPOINTS) {
            if (entrypoint.matcher(normalizedPath).matches()) {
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
