/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.rest;

import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.Attachment;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentNotFoundException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentQuotaExceededException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.job.DocumentJob;
import ai.labs.eddi.engine.documents.job.DocumentJobService;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService;
import ai.labs.eddi.engine.documents.library.QualifiedName;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.Caller;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.LibraryRefusal;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.Reason;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.Scope;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit.Surface;
import ai.labs.eddi.engine.documents.library.LibraryAccessCheck;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import ai.labs.eddi.engine.documents.library.LibraryIdentity.LibraryUser;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryRecord;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryLimits;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryRequests;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryRequests.TeamCaller;
import ai.labs.eddi.engine.documents.library.team.TeamLibrarySettings;
import ai.labs.eddi.engine.documents.library.team.TeamLibrarySettingsService.InvalidSettings;
import ai.labs.eddi.engine.documents.library.team.TeamSpace;
import ai.labs.eddi.engine.hitl.oversight.AgentOriginatedRequests;
import ai.labs.eddi.engine.hitl.oversight.OversightErrors;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor.WithheldFiles;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.security.ConversationAccessGuard;
import ai.labs.eddi.engine.security.ResolutionPrincipal.Provenance;
import ai.labs.eddi.utils.PageBounds;
import ai.labs.eddi.utils.UnicodeText;
import io.quarkus.security.ForbiddenException;
import io.quarkus.resteasy.reactive.server.Closer;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.http.HttpMethod;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * {@code /documentlibrary} — the caller's personal document library over REST
 * (WP-5a.5). See {@link IRestDocumentLibrary} for the contract.
 * <p>
 * <b>Identity</b> is the request's principal, through
 * {@link LibraryIdentity#of}: verified when authorization is enforced,
 * self-asserted otherwise. The owner key is always computed from it; no request
 * field ever names an owner.
 * <p>
 * <b>What the service does and what this class does.</b> Saving goes through
 * {@link DocumentLibraryService#save}, so the rules of the tools hold here too
 * (withheld roots, quotas, title sanitizing, meters). Listing, reading,
 * removing and restoring act on <em>every</em> document of the caller's
 * library, across agents and including removed ones — something the service's
 * agent-scoped {@link Caller} cannot express — so they use the store's
 * owner-keyed methods directly, which authorize in the lookup itself.
 *
 * @since 6.8.0
 */
@ApplicationScoped
@OrgBound
public class RestDocumentLibrary implements IRestDocumentLibrary {

    private static final Logger LOGGER = Logger.getLogger(RestDocumentLibrary.class);

    /**
     * The Content-Security-Policy of every content response: nothing loads, and a
     * browser that renders it anyway sandboxes it.
     */
    public static final String CONTENT_CSP = "default-src 'none'; sandbox";

    /** Entries read per store call while scanning a library. */
    static final int PAGE = 100;
    /**
     * Most entries one listing scans. A library holds 50 documents by default
     * ({@code eddi.documents.library.max-per-user}).
     */
    static final int MAX_SCANNED = 2_000;
    /** Longest file name put into a {@code Content-Disposition} header. */
    static final int MAX_FILENAME_CHARS = 200;

    private static final String TEAM_SCOPE = "team";
    static final String AGENT_TEAM_WRITE_REFUSAL = "This request was made by an agent's tool call; adding, removing, restoring "
            + "and moving team library documents are the member's own actions";
    private static final Map<String, String> NOT_FOUND_BODY = Map.of("error", "Not found", "code", "NOT_FOUND");
    private static final Pattern RANGE = Pattern.compile("(?i)bytes=(\\d*)-(\\d*)");
    private static final Pattern UNSAFE_ASCII_FILENAME = Pattern.compile("[^\\x20-\\x7E]|[\"\\\\]");
    private static final Pattern CONTROL = Pattern.compile("\\p{Cntrl}");

    private final Instance<IAttachmentStore> attachmentStore;
    private final DocumentLibraryService library;
    private final ConversationAccessGuard guard;
    private final IConversationMemoryStore memoryStore;
    private final DocumentSettings settings;
    private final Instance<DocumentJobService> jobs;
    /**
     * The team-library side of a request; {@code null}: no team library (every team
     * path is the one 404).
     */
    private final TeamLibraryRequests teams;
    /**
     * Reads the agent-call marker of the current request; {@code null} (tests
     * without it): no request counts as an agent's.
     */
    private final AgentOriginatedRequests agentOriginatedRequests;

    /** Closes what it is given when the request ends; {@code null} in tests. */
    @Inject
    Closer closer;

    /** Tells a HEAD from a GET; {@code null} in tests: a GET. */
    @Inject
    Instance<CurrentVertxRequest> currentVertxRequest;

    @Inject
    public RestDocumentLibrary(Instance<IAttachmentStore> attachmentStore, DocumentLibraryService library, ConversationAccessGuard guard,
            IConversationMemoryStore memoryStore, DocumentSettings settings, Instance<DocumentJobService> jobs, TeamLibraryRequests teams,
            AgentOriginatedRequests agentOriginatedRequests) {
        this.attachmentStore = attachmentStore;
        this.library = library;
        this.guard = guard;
        this.memoryStore = memoryStore;
        this.settings = settings;
        this.jobs = jobs;
        this.teams = teams;
        this.agentOriginatedRequests = agentOriginatedRequests;
    }

    /** Without the agent-call marker: every request counts as the caller's own. */
    public RestDocumentLibrary(Instance<IAttachmentStore> attachmentStore, DocumentLibraryService library, ConversationAccessGuard guard,
            IConversationMemoryStore memoryStore, DocumentSettings settings, Instance<DocumentJobService> jobs, TeamLibraryRequests teams) {
        this(attachmentStore, library, guard, memoryStore, settings, jobs, teams, null);
    }

    /** Without team libraries: the personal library only. */
    public RestDocumentLibrary(Instance<IAttachmentStore> attachmentStore, DocumentLibraryService library, ConversationAccessGuard guard,
            IConversationMemoryStore memoryStore, DocumentSettings settings, Instance<DocumentJobService> jobs) {
        this(attachmentStore, library, guard, memoryStore, settings, jobs, null);
    }

    // ------------------------------------------------------------------ list

    @Override
    public LibraryDocumentPage listDocuments(String scope, String query, Boolean includeRemoved, Integer offset, Integer limit, String team) {
        return listDocuments(Surface.REST, scope, query, includeRemoved, offset, limit, team);
    }

    /**
     * {@link #listDocuments(String, String, Boolean, Integer, Integer, String)} for
     * the surface that asks: a search of a team library is audited under it. The
     * MCP library tools call this with {@link Surface#MCP}, so they run the same
     * checks as REST and are recorded as what they are.
     */
    public LibraryDocumentPage listDocuments(Surface surface, String scope, String query, Boolean includeRemoved, Integer offset,
                                             Integer limit, String team) {
        if (!isBlank(team)) {
            return listTeamDocuments(surface, team, scope, query, includeRemoved, offset, limit);
        }
        LibraryUser user = caller();
        Scope scopeFilter = null;
        if (scope != null && !scope.isBlank()) {
            if (TEAM_SCOPE.equalsIgnoreCase(scope.strip())) {
                throw teamRequired();
            }
            scopeFilter = parseScope(scope);
        }
        int from = offset == null || offset < 0 ? 0 : offset;
        // The default is clamped too: a deployment with a lower maximum than 50 never
        // gets a larger page by leaving the limit out.
        int size = Math.min(limit == null || limit <= 0 ? DEFAULT_LIMIT : limit, PageBounds.maxLimit());
        String q = query == null ? "" : UnicodeText.folded(query.strip());
        IAttachmentStore store = requireStore();

        List<LibraryEntry> matched = new ArrayList<>();
        Scan scanned = scan(store, user.ownerKey(), Boolean.TRUE.equals(includeRemoved));
        for (LibraryEntry entry : scanned.entries()) {
            if (scopeFilter != null && DocumentLibraryService.scopeOf(entry) != scopeFilter) {
                continue;
            }
            if (!q.isEmpty() && !contains(entry.title(), q) && !contains(entry.slug(), q) && !contains(entry.filename(), q)
                    && !contains(DocumentLibraryService.nameOf(entry).format(), q)) {
                continue;
            }
            matched.add(entry);
        }
        List<LibraryDocumentView> items = new ArrayList<>();
        for (int i = from; i < matched.size() && items.size() < size; i++) {
            items.add(view(matched.get(i)));
        }
        return new LibraryDocumentPage(items, from, size, matched.size(), scanned.truncated());
    }

    /**
     * Every document of the library, page by page until a page comes back empty
     * (the store may clamp a page below {@link #PAGE}), at most
     * {@link #MAX_SCANNED}, most recently opened first.
     */
    private static Scan scan(IAttachmentStore store, String ownerKey, boolean includeRemoved) {
        Map<String, LibraryEntry> unique = new LinkedHashMap<>();
        int read = 0;
        boolean truncated = false;
        try {
            while (read < MAX_SCANNED) {
                List<LibraryEntry> page = store.listByOwner(ownerKey, null, includeRemoved, read, Math.min(PAGE, MAX_SCANNED - read));
                if (page == null || page.isEmpty()) {
                    break;
                }
                for (LibraryEntry entry : page) {
                    if (entry != null && entry.storageRef() != null && (includeRemoved || !entry.removed())) {
                        unique.putIfAbsent(entry.storageRef(), entry);
                    }
                }
                read += page.size();
            }
            if (read >= MAX_SCANNED) {
                // Whether the library goes on past the bound: a search over what was read
                // is then not a search of the whole library, and the page says so.
                List<LibraryEntry> more = store.listByOwner(ownerKey, null, includeRemoved, read, 1);
                truncated = more != null && !more.isEmpty();
            }
        } catch (RuntimeException e) {
            LOGGER.warnf("Listing a document library failed: %s", e.getClass().getSimpleName());
            throw unavailable("The document library could not be read right now.");
        }
        return new Scan(List.copyOf(unique.values()), truncated);
    }

    /** What a scan read, and whether the library has more than it read. */
    private record Scan(List<LibraryEntry> entries, boolean truncated) {
    }

    // ------------------------------------------------------------------ add

    @Override
    public Response addDocument(AddLibraryDocumentRequest request) {
        return addDocument(Surface.REST, request);
    }

    /**
     * {@link #addDocument(AddLibraryDocumentRequest)} for the surface that asks: a
     * team add is audited under it. Either way the caller acts directly, so the
     * request is their own confirmation.
     */
    public Response addDocument(Surface surface, AddLibraryDocumentRequest request) {
        LibraryUser user = caller();
        if (request == null || isBlank(request.conversationId()) || isBlank(request.storageRef())) {
            throw error(Response.Status.BAD_REQUEST, "MISSING_FIELD", "conversationId and storageRef are required.");
        }
        // A team add: the caller acts directly, so this request is the user's own
        // confirmation (no mandatory approval is needed). Only a verified member of
        // the team adds — an administrator who is not one does not.
        TeamCaller teamCaller = null;
        TeamSpace team = null;
        Scope scope = null;
        if (!isBlank(request.team())) {
            refuseAgentTeamWrite();
            teamCaller = teamCaller();
            team = teamOf(request.team());
            // EDIT as a member, never through the administrator override: the add is the
            // member's own, and an administrator outside the team confirms nothing here.
            if (!LibraryAccessCheck.allows(LibraryAccessCheck.levelForTeam(teamCaller.spaces(), Provenance.VERIFIED, false, team.ownerKey()),
                    AccessLevel.EDIT)) {
                throw notFound();
            }
            if (!settings.libraryAllowedScopes().contains(TEAM_SCOPE)) {
                library.countRefusal(Reason.SCOPE_NOT_OFFERED);
                throw error(Response.Status.BAD_REQUEST, "SCOPE_NOT_OFFERED", "This deployment does not offer the scope 'team'.");
            }
        } else {
            scope = chooseScope(request.scope());
        }
        String conversationId = request.conversationId().strip();
        String storageRef = request.storageRef().strip();

        requireOwnConversation(user, conversationId);
        IAttachmentStore store = requireStore();
        IConversationMemory memory = loadMemory(conversationId);
        String agentId = memory.getAgentId();
        if (isBlank(agentId)) {
            throw notFound();
        }
        // A file an A2A peer sent, or any file of a conversation a peer reached, never
        // reaches a library (a2a-protocol.md, File parts).
        if (memory.isA2aPeer()) {
            throw a2aConversation();
        }
        // A turn that is still running may be deciding whether this file is withheld
        // (its refusal is recorded when it ends): a save now could move the file ahead
        // of that decision. The caller retries once the turn is over.
        if (memory.getConversationState() == ConversationState.IN_PROGRESS) {
            library.countRefusal(Reason.UNAVAILABLE);
            throw unavailable("A turn of this conversation is still running; try saving the file again when it has finished.");
        }

        // Before the listing: a withheld root is not in it, and must answer 409, not
        // 404.
        WithheldFiles withheld = AttachmentContextExtractor.withheldFiles(memory, store);
        if (withheld.refs().contains(storageRef)) {
            library.countRefusal(Reason.WITHHELD);
            throw error(Response.Status.CONFLICT, "WITHHELD",
                    "This file was part of a message that was refused, so it cannot be saved to the library.");
        }
        if (withheld.unresolved()) {
            // Not known to be clear of a refused turn: never moved on a guess.
            library.countRefusal(Reason.UNAVAILABLE);
            throw unavailable("Whether this file may be saved could not be checked right now. Try again.");
        }
        Attachment file = team == null
                ? uploadOf(store, conversationId, storageRef)
                : uploadOrUnfinishedTeamAdd(store, conversationId, storageRef,
                        new OwnerRef(OwnerScope.TEAM, team.ownerKey(), user.userId()));
        // Asked again now that the file is known to exist: a peer's message may have
        // stored it since the memory above was loaded, and marks the conversation
        // first.
        try {
            if (library.reachedByA2aPeer(conversationId)) {
                throw a2aConversation();
            }
        } catch (LibraryRefusal refusal) {
            throw refused(refusal);
        }

        LibraryEntry saved;
        try {
            if (team != null) {
                saved = library.saveToTeam(new Caller(user, agentId, conversationId), team, storageRef, withheld.refs(), request.title(),
                        file.filename(), null, surface);
            } else {
                saved = library.save(new Caller(user, agentId, conversationId), storageRef, withheld.refs(), scope, request.title(),
                        file.filename());
            }
        } catch (LibraryRefusal refusal) {
            throw refused(refusal);
        }
        if (team != null) {
            return Response
                    .created(URI.create("/documentlibrary/documents/" + saved.storageRef() + "?team="
                            + URLEncoder.encode(team.spaceId(), StandardCharsets.UTF_8)))
                    .entity(teamView(teamCaller, team, saved)).type(MediaType.APPLICATION_JSON_TYPE).build();
        }
        return Response.created(URI.create("/documentlibrary/documents/" + saved.storageRef())).entity(view(saved))
                .type(MediaType.APPLICATION_JSON_TYPE).build();
    }

    /**
     * The scope a save asks for: the request's, else {@code self} when the
     * deployment offers it, else {@code global}; always one the deployment offers.
     */
    private Scope chooseScope(String requested) {
        List<String> allowed = settings.libraryAllowedScopes();
        Scope scope;
        if (isBlank(requested)) {
            scope = allowed.contains(Scope.SELF.wire()) ? Scope.SELF : Scope.GLOBAL;
        } else {
            scope = parseScope(requested);
        }
        if (!allowed.contains(scope.wire())) {
            library.countRefusal(Reason.SCOPE_NOT_OFFERED);
            List<String> offered = allowed.stream().filter(s -> Scope.parse(s).isPresent()).toList();
            throw error(Response.Status.BAD_REQUEST, "SCOPE_NOT_OFFERED", "This deployment does not offer the scope '" + scope.wire()
                    + "'." + (offered.isEmpty() ? "" : " Offered: " + String.join(", ", offered) + "."));
        }
        return scope;
    }

    /**
     * The conversation must be the caller's own. The guard also admits an
     * administrator to every conversation, but a save moves the file into the
     * <em>caller's</em> library, so only the owner may.
     */
    private void requireOwnConversation(LibraryUser user, String conversationId) {
        String owner;
        try {
            owner = guard.requireExistingConversationOwner(conversationId);
        } catch (WebApplicationException | ForbiddenException e) {
            throw notFound();
        }
        if (owner == null || !owner.equals(user.userId())) {
            throw notFound();
        }
    }

    private IConversationMemory loadMemory(String conversationId) {
        ConversationMemorySnapshot snapshot;
        try {
            snapshot = memoryStore.loadConversationMemorySnapshot(conversationId);
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw notFound();
        } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
            LOGGER.warnf("Loading conversation '%s' to save a file to a library failed: %s", sanitize(conversationId),
                    e.getClass().getSimpleName());
            throw unavailable("The conversation could not be read right now.");
        }
        if (snapshot == null) {
            throw notFound();
        }
        return ConversationMemoryUtilities.convertConversationMemorySnapshot(snapshot);
    }

    /**
     * The file, among those uploaded to the conversation itself (a derived view, a
     * file shared to it and a library document are not listed there).
     */
    private static Attachment uploadOf(IAttachmentStore store, String conversationId, String storageRef) {
        List<Attachment> uploads;
        try {
            uploads = store.listByConversation(conversationId);
        } catch (RuntimeException e) {
            LOGGER.warnf("Listing the files of conversation '%s' failed: %s", sanitize(conversationId), e.getClass().getSimpleName());
            throw unavailable("The conversation's files could not be read right now.");
        }
        if (uploads != null) {
            for (Attachment upload : uploads) {
                if (upload != null && storageRef.equals(upload.storageRef())) {
                    return upload;
                }
            }
        }
        throw notFound();
    }

    /**
     * {@link #uploadOf}, or the file of a team add by the same user, from this
     * conversation and into this team, that moved the file and then failed: it is
     * no longer listed as an upload, and the same request finishes it.
     */
    private static Attachment uploadOrUnfinishedTeamAdd(IAttachmentStore store, String conversationId, String storageRef, OwnerRef team) {
        Optional<Attachment> unfinished;
        try {
            unfinished = store.unfinishedTeamAdd(storageRef, conversationId, team);
        } catch (RuntimeException e) {
            LOGGER.warnf("Reading a file of conversation '%s' failed: %s", sanitize(conversationId), e.getClass().getSimpleName());
            throw unavailable("The conversation's files could not be read right now.");
        }
        return unfinished.orElseGet(() -> uploadOf(store, conversationId, storageRef));
    }

    private static WebApplicationException a2aConversation() {
        return error(Response.Status.CONFLICT, "A2A_CONVERSATION",
                "This conversation was started or continued by an A2A peer: its files cannot be saved to a library.");
    }

    private static WebApplicationException refused(LibraryRefusal refusal) {
        return switch (refusal.reason()) {
            // Not there, another conversation's, or saved already: one 404.
            case NOT_FOUND, NOT_OWNED, AMBIGUOUS, NOT_ADMITTED -> notFound();
            case WITHHELD -> error(Response.Status.CONFLICT, "WITHHELD", refusal.getMessage());
            case LIBRARY_FULL -> error(Response.Status.CONFLICT, "LIBRARY_FULL", refusal.getMessage());
            case STILL_READING -> error(Response.Status.CONFLICT, "STILL_READING", refusal.getMessage());
            case PROCESSING_RESTRICTED -> error(Response.Status.CONFLICT, "PROCESSING_RESTRICTED", refusal.getMessage());
            case SCOPE_NOT_OFFERED -> error(Response.Status.BAD_REQUEST, "SCOPE_NOT_OFFERED", refusal.getMessage());
            case TURN_LIMIT, UNAVAILABLE, NOT_CONFIRMED -> unavailable(refusal.getMessage());
        };
    }

    // ------------------------------------------------------------------ one

    @Override
    public LibraryDocumentView readDocument(String ref, String team) {
        if (!isBlank(team)) {
            TeamCaller caller = teamCaller();
            TeamSpace space = teamOf(team);
            return teamView(caller, space, teamEntry(requireStore(), caller, space, ref, AccessLevel.VIEW));
        }
        LibraryUser user = caller();
        return view(entryOf(requireStore(), user, ref));
    }

    @Override
    public LibraryDocumentView removeDocument(String ref, String team) {
        return removeDocument(Surface.REST, ref, team);
    }

    /**
     * {@link #removeDocument(String, String)} for the surface that asks: removing a
     * team document is audited under it.
     */
    public LibraryDocumentView removeDocument(Surface surface, String ref, String team) {
        if (!isBlank(team)) {
            return changeTeamDocument(surface, ref, team, true);
        }
        LibraryUser user = caller();
        IAttachmentStore store = requireStore();
        LibraryEntry entry = entryOf(store, user, ref);
        if (!entry.removed()) {
            try {
                store.softRemove(user.ownerKey(), entry.storageRef(), Instant.now());
            } catch (RuntimeException e) {
                LOGGER.warnf("Removing a library document failed: %s", e.getClass().getSimpleName());
                throw unavailable("The document could not be removed right now.");
            }
            entry = entryOf(store, user, ref);
        }
        return view(entry);
    }

    @Override
    public LibraryDocumentView restoreDocument(String ref, String team) {
        if (!isBlank(team)) {
            return changeTeamDocument(Surface.REST, ref, team, false);
        }
        LibraryUser user = caller();
        IAttachmentStore store = requireStore();
        LibraryEntry entry = entryOf(store, user, ref);
        if (entry.removed()) {
            try {
                store.restore(user.ownerKey(), entry.storageRef());
            } catch (RuntimeException e) {
                LOGGER.warnf("Restoring a library document failed: %s", e.getClass().getSimpleName());
                throw unavailable("The document could not be restored right now.");
            }
            entry = entryOf(store, user, ref);
        }
        return view(entry);
    }

    // ------------------------------------------------------------------ content

    @Override
    public Response downloadDocument(String ref, String range, String team) {
        IAttachmentStore store = requireStore();
        LibraryEntry entry;
        TeamSpace downloadTeam = null;
        if (!isBlank(team)) {
            TeamCaller caller = teamCaller();
            downloadTeam = teamOf(team);
            entry = teamEntry(store, caller, downloadTeam, ref, AccessLevel.VIEW);
        } else {
            entry = entryOf(store, caller(), ref);
        }
        if (entry.removed()) {
            throw notFound();
        }
        long size = Math.max(0, entry.sizeBytes());
        String disposition = contentDisposition(entry.filename());
        // The entry's own owner key: it was found under the caller's key or a team
        // library the caller may read, and the read checks it again.
        String ownerKey = entry.ownerKey();
        String storageRef = entry.storageRef();

        ByteRange requested = ByteRange.parse(range, size);
        if (requested == ByteRange.UNSATISFIABLE) {
            return safe(Response.status(416), disposition).header("Content-Range", "bytes */" + size).build();
        }
        long offset = requested == null ? 0 : requested.first();
        long length = requested == null ? size : requested.last() - requested.first() + 1;
        // Opened before the status is chosen, so a document purged since the lookup
        // is the uniform 404 and not a failure after a 200 was promised. The owner key
        // is checked again by that read; the body closes the stream, and the end of the
        // request does when the body is never written: a HEAD request.
        InputStream opened;
        try {
            opened = startedStream(store.openLibraryRange(ownerKey, storageRef, offset, length));
        } catch (IAttachmentStore.AttachmentNotFoundException e) {
            throw notFound();
        } catch (IAttachmentStore.AttachmentStoreException | IOException | RuntimeException e) {
            LOGGER.warnf("Opening a library document failed: %s", e.getClass().getSimpleName());
            throw unavailable("The document could not be read right now.");
        }
        if (closer != null) {
            closer.add(opened);
        }
        // Recorded once there is something to send: an unsatisfiable range, a failed
        // read and a HEAD request deliver nothing.
        if (downloadTeam != null && !isHead()) {
            library.audit().downloaded(actor(), Surface.REST, downloadTeam.spaceId(), entry.storageRef());
        }
        StreamingOutput body = out -> {
            try (InputStream in = opened) {
                in.transferTo(out);
            }
        };
        Response.ResponseBuilder builder = requested == null
                ? Response.ok(body)
                : Response.status(206).entity(body).header("Content-Range",
                        "bytes " + requested.first() + "-" + requested.last() + "/" + size);
        return safe(builder, disposition).type(mediaTypeOf(entry.mimeType())).header("Content-Length", String.valueOf(length))
                .header("Accept-Ranges", "bytes").build();
    }

    /** Whether the request is a HEAD, which the GET method answers too. */
    private boolean isHead() {
        if (currentVertxRequest == null || !currentVertxRequest.isResolvable()) {
            return false;
        }
        RoutingContext current = currentVertxRequest.get().getCurrent();
        return current != null && HttpMethod.HEAD.equals(current.request().method());
    }

    /**
     * {@code in} with its first byte read ahead: a store may notice only then that
     * the bytes are gone, and once the response has started, no error can be
     * answered any more. Closes {@code in} when that read fails.
     */
    private static InputStream startedStream(InputStream in) throws IOException {
        PushbackInputStream started = new PushbackInputStream(in);
        try {
            int first = started.read();
            if (first >= 0) {
                started.unread(first);
            }
            return started;
        } catch (IOException | RuntimeException e) {
            try {
                started.close();
            } catch (IOException | RuntimeException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
    }

    /** The headers every content response carries, whatever its status. */
    private static Response.ResponseBuilder safe(Response.ResponseBuilder builder, String disposition) {
        return builder.header("Content-Disposition", disposition).header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", CONTENT_CSP).header("Cache-Control", "private, no-store");
    }

    private static MediaType mediaTypeOf(String mimeType) {
        if (mimeType != null && !mimeType.isBlank()) {
            try {
                return MediaType.valueOf(mimeType.strip());
            } catch (IllegalArgumentException e) {
                // A stored type that does not parse is served as plain bytes.
            }
        }
        return MediaType.APPLICATION_OCTET_STREAM_TYPE;
    }

    /**
     * A {@code Content-Disposition} that is always {@code attachment}: an ASCII
     * {@code filename} with quotes, backslashes, control and non-ASCII characters
     * replaced by {@code _}, and the name in full as an RFC 5987 {@code filename*}.
     * Nothing in it can end the header.
     */
    static String contentDisposition(String filename) {
        String name = filename == null ? "" : CONTROL.matcher(filename).replaceAll("_").strip();
        if (name.length() > MAX_FILENAME_CHARS) {
            int end = MAX_FILENAME_CHARS;
            if (Character.isHighSurrogate(name.charAt(end - 1))) {
                end--;
            }
            name = name.substring(0, end);
        }
        if (name.isEmpty()) {
            name = "document";
        }
        String ascii = UNSAFE_ASCII_FILENAME.matcher(name).replaceAll("_");
        return "attachment; filename=\"" + ascii + "\"; filename*=UTF-8''" + rfc5987(name);
    }

    private static String rfc5987(String value) {
        StringBuilder encoded = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xFF;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || "!#$&+-.^_`|~".indexOf(c) >= 0) {
                encoded.append((char) c);
            } else {
                encoded.append('%').append(String.format(Locale.ROOT, "%02X", c));
            }
        }
        return encoded.toString();
    }

    /**
     * One satisfiable byte range, inclusive, already clipped to the document.
     */
    record ByteRange(long first, long last) {

        /** A range that starts at or past the end: answered with 416. */
        static final ByteRange UNSATISFIABLE = new ByteRange(-1, -1);

        /**
         * The range a {@code Range} header asks for: {@code null} for the whole
         * document (no header, several ranges, another unit, or anything malformed),
         * {@link #UNSATISFIABLE} for one that starts past the end.
         */
        static ByteRange parse(String header, long size) {
            if (header == null) {
                return null;
            }
            Matcher m = RANGE.matcher(header.strip());
            if (!m.matches()) {
                return null;
            }
            String start = m.group(1);
            String end = m.group(2);
            if (start.isEmpty() && end.isEmpty()) {
                return null;
            }
            if (start.isEmpty()) {
                // A suffix: the last n bytes.
                long n = parseOrMax(end);
                if (n == 0 || size == 0) {
                    return UNSATISFIABLE;
                }
                return new ByteRange(Math.max(0, size - n), size - 1);
            }
            long first = parseOrMax(start);
            long last = end.isEmpty() ? Long.MAX_VALUE : parseOrMax(end);
            // Compared as written: two numbers past Long.MAX_VALUE both read as it, and
            // would hide that the end comes before the start.
            if (!end.isEmpty() && compareDecimal(end, start) < 0) {
                // Not a valid range at all (RFC 9110 §14.1.1): the whole document.
                return null;
            }
            if (first >= size) {
                return UNSATISFIABLE;
            }
            return new ByteRange(first, Math.min(last, size - 1));
        }

        /** Two digit strings as numbers, whatever their length. */
        private static int compareDecimal(String a, String b) {
            String x = a.replaceFirst("^0+(?=.)", "");
            String y = b.replaceFirst("^0+(?=.)", "");
            return x.length() != y.length() ? Integer.compare(x.length(), y.length()) : x.compareTo(y);
        }

        /** Digits as a number; too many of them read as "past any end". */
        private static long parseOrMax(String digits) {
            try {
                return Long.parseLong(digits);
            } catch (NumberFormatException e) {
                return Long.MAX_VALUE;
            }
        }
    }

    // ------------------------------------------------------------------ teams

    /**
     * One team library, for a member or an administrator: the same paging and
     * filtering as the personal listing, one owner per request.
     */
    private LibraryDocumentPage listTeamDocuments(Surface surface, String team, String scope, String query, Boolean includeRemoved, Integer offset,
                                                  Integer limit) {
        TeamCaller caller = teamCaller();
        TeamSpace space = teamOf(team);
        requireTeamLevel(caller, space, AccessLevel.VIEW);
        if (scope != null && !scope.isBlank() && !TEAM_SCOPE.equalsIgnoreCase(scope.strip())) {
            throw error(Response.Status.BAD_REQUEST, "UNKNOWN_SCOPE", "A team library's documents have the scope 'team'.");
        }
        int from = offset == null || offset < 0 ? 0 : offset;
        int size = Math.min(limit == null || limit <= 0 ? DEFAULT_LIMIT : limit, PageBounds.maxLimit());
        String q = query == null ? "" : UnicodeText.folded(query.strip());
        IAttachmentStore store = requireStore();

        Scan scanned = scan(store, space.ownerKey(), Boolean.TRUE.equals(includeRemoved));
        List<LibraryEntry> matched = new ArrayList<>();
        for (LibraryEntry entry : scanned.entries()) {
            if (entry.scope() != OwnerScope.TEAM) {
                continue;
            }
            if (entry.removed() && !LibraryAccessCheck.allows(caller.levelFor(entry), AccessLevel.OWN)) {
                // A removed document is its contributor's and the administrators'
                // business: hidden from the other members.
                continue;
            }
            if (!q.isEmpty() && !contains(entry.title(), q) && !contains(entry.slug(), q) && !contains(entry.filename(), q)
                    && !contains(new QualifiedName(QualifiedName.Kind.TEAM, space.path(), entry.slug()).format(), q)) {
                continue;
            }
            matched.add(entry);
        }
        if (!q.isEmpty()) {
            // The count only: a query never reaches the audit ledger.
            library.audit().searched(actor(), surface, space.spaceId(), matched.size());
        }
        List<LibraryDocumentView> items = new ArrayList<>();
        Integer retentionDays = teamRetentionDays(space);
        for (int i = from; i < matched.size() && items.size() < size; i++) {
            items.add(teamView(caller, space, matched.get(i), retentionDays));
        }
        return new LibraryDocumentPage(items, from, size, matched.size(), scanned.truncated());
    }

    /**
     * Soft-removes or restores a team document: its contributor or an
     * administrator.
     */
    private LibraryDocumentView changeTeamDocument(Surface surface, String ref, String team, boolean remove) {
        refuseAgentTeamWrite();
        TeamCaller caller = teamCaller();
        TeamSpace space = teamOf(team);
        IAttachmentStore store = requireStore();
        LibraryEntry entry = teamEntry(store, caller, space, ref, AccessLevel.OWN);
        if (entry.removed() != remove) {
            boolean changed;
            try {
                changed = remove
                        ? store.softRemove(space.ownerKey(), entry.storageRef(), Instant.now())
                        : store.restore(space.ownerKey(), entry.storageRef());
            } catch (RuntimeException e) {
                LOGGER.warnf("Changing a team library document failed: %s", e.getClass().getSimpleName());
                throw unavailable("The document could not be changed right now.");
            }
            // Recorded before the read-back: a change that happened is in the ledger even
            // when reading the document again fails. A retry would find it done already.
            if (changed && remove) {
                library.audit().removed(actor(), surface, space.spaceId(), entry.storageRef());
            } else if (changed) {
                library.audit().restored(actor(), surface, space.spaceId(), entry.storageRef());
            }
            entry = teamEntry(store, caller, space, ref, AccessLevel.OWN);
        }
        return teamView(caller, space, entry);
    }

    @Override
    public LibraryDocumentView moveDocument(String ref, String team, MoveLibraryDocumentRequest request) {
        refuseAgentTeamWrite();
        TeamCaller caller = teamCaller();
        if (isBlank(team)) {
            throw error(Response.Status.BAD_REQUEST, "TEAM_REQUIRED", "Only a team document moves between teams: name its team, team=<space>.");
        }
        if (request == null || isBlank(request.team())) {
            throw error(Response.Status.BAD_REQUEST, "MISSING_FIELD", "team is required: the team the document moves to.");
        }
        IAttachmentStore store = requireStore();
        TeamSpace from = teamOf(team);
        LibraryEntry entry = teamEntry(store, caller, from, ref, AccessLevel.OWN);
        TeamSpace to = teamOf(request.team());
        if (to.ownerKey().equals(from.ownerKey())) {
            throw error(Response.Status.BAD_REQUEST, "SAME_TEAM", "The document is in that team already.");
        }
        // Moving in is adding: only into a team the caller belongs to (an
        // administrator: any). The caller acts directly, so this request is their
        // confirmation.
        requireTeamLevel(caller, to, AccessLevel.EDIT);
        if (entry.removed()) {
            throw error(Response.Status.CONFLICT, "REMOVED", "Restore the document before moving it.");
        }
        LibraryEntry moved;
        try {
            // Like an add: the team is noted before a document goes into its library.
            teams.settings().noteTeam(to);
            moved = store.moveOwner(entry.storageRef(), from.ownerKey(), new OwnerRef(OwnerScope.TEAM, to.ownerKey(), null));
        } catch (AttachmentQuotaExceededException e) {
            library.countRefusal(Reason.LIBRARY_FULL);
            throw error(Response.Status.CONFLICT, "LIBRARY_FULL", e.getMessage());
        } catch (AttachmentNotFoundException e) {
            throw notFound();
        } catch (IAttachmentStore.AttachmentStoreException | RuntimeException e) {
            LOGGER.warnf("Moving a team library document failed: %s", e.getClass().getSimpleName());
            throw unavailable("The document could not be moved right now.");
        }
        teams.settings().restartGrace(to);
        library.audit().moved(actor(), Surface.REST, from.spaceId(), to.spaceId(), moved.storageRef());
        return teamView(caller, to, moved);
    }

    @Override
    public TeamLibrarySettingsView readTeamSettings(String spaceId) {
        TeamSpace space = settingsTeam(spaceId);
        TeamLibraryLimits operator = teams.settings().operatorLimits();
        TeamLibrarySettings stored;
        try {
            stored = teams.settings().stored(space).orElse(TeamLibrarySettings.none(space.spaceId()));
        } catch (RuntimeException e) {
            LOGGER.warnf("Reading a team library's settings failed: %s", e.getClass().getSimpleName());
            throw unavailable("The team's settings could not be read right now.");
        }
        return new TeamLibrarySettingsView(stored, operator.tightenedBy(stored), operator);
    }

    @Override
    public TeamLibrarySettingsView writeTeamSettings(String spaceId, TeamLibrarySettings settings) {
        TeamSpace space = settingsTeam(spaceId);
        if (settings == null) {
            throw error(Response.Status.BAD_REQUEST, "MISSING_FIELD", "The settings are required.");
        }
        if (!isBlank(settings.spaceId())) {
            Optional<TeamSpace> named = TeamSpace.parse(settings.spaceId());
            if (named.isEmpty() || !named.get().ownerKey().equals(space.ownerKey())) {
                throw error(Response.Status.BAD_REQUEST, "OTHER_TEAM", "The body names another team than the path.");
            }
        }
        TeamLibraryLimits operator = teams.settings().operatorLimits();
        TeamLibrarySettings saved;
        try {
            saved = teams.settings().write(space, settings);
        } catch (InvalidSettings e) {
            throw error(Response.Status.BAD_REQUEST, "INVALID_SETTINGS", e.getMessage());
        } catch (RuntimeException e) {
            LOGGER.warnf("Writing a team library's settings failed: %s", e.getClass().getSimpleName());
            throw unavailable("The team's settings could not be changed right now.");
        }
        library.audit().settingsChanged(actor(), Surface.REST, space.spaceId());
        return new TeamLibrarySettingsView(saved, operator.tightenedBy(saved), operator);
    }

    /**
     * The team of a settings path: administrators only; anyone else the one 404.
     */
    private TeamSpace settingsTeam(String spaceId) {
        TeamCaller caller = teamCaller();
        if (!caller.admin()) {
            throw notFound();
        }
        return teamOf(spaceId);
    }

    /**
     * The caller of a team path, verified by construction; with no team library, or
     * no named principal, the one 404.
     */
    private TeamCaller teamCaller() {
        if (teams == null) {
            throw notFound();
        }
        return teams.current().orElseThrow(RestDocumentLibrary::notFound);
    }

    private static TeamSpace teamOf(String team) {
        return TeamSpace.parse(team).orElseThrow(RestDocumentLibrary::notFound);
    }

    private static void requireTeamLevel(TeamCaller caller, TeamSpace space, AccessLevel required) {
        if (!LibraryAccessCheck.allows(caller.levelForTeam(space), required)) {
            throw notFound();
        }
    }

    /**
     * A document of the team library {@code space} that the caller holds
     * {@code required} on, removed or not; else the one 404. A caller who may not
     * read the library at all never causes a lookup.
     */
    private static LibraryEntry teamEntry(IAttachmentStore store, TeamCaller caller, TeamSpace space, String ref, AccessLevel required) {
        requireTeamLevel(caller, space, AccessLevel.VIEW);
        if (isBlank(ref)) {
            throw notFound();
        }
        Optional<LibraryEntry> found;
        try {
            found = store.getLibraryEntry(space.ownerKey(), ref.strip());
        } catch (RuntimeException e) {
            LOGGER.warnf("Reading a team library document failed: %s", e.getClass().getSimpleName());
            throw unavailable("The document library could not be read right now.");
        }
        LibraryEntry entry = found.filter(e -> e.scope() == OwnerScope.TEAM).orElseThrow(RestDocumentLibrary::notFound);
        try {
            AccessLevel held = caller.levelFor(entry);
            // A removed document: only those who may restore it see it at all.
            LibraryAccessCheck.require(held, entry.removed() ? AccessLevel.OWN : required);
        } catch (LibraryAccessCheck.NotVisible refused) {
            throw notFound();
        }
        return entry;
    }

    /**
     * The view of a team document; the contributor's name only for a member of the
     * team — an administrator who is not one sees none. {@code expiresAt} is the
     * purge date of a removed document, and of an active one its last opening plus
     * the shorter of its own and the team's retention.
     */
    private LibraryDocumentView teamView(TeamCaller caller, TeamSpace space, LibraryEntry entry) {
        return teamView(caller, space, entry, teamRetentionDays(space));
    }

    /**
     * The team's effective retention; {@code null} when it cannot be read, and no
     * date is then shown.
     */
    private Integer teamRetentionDays(TeamSpace space) {
        try {
            // The team's retention rests while the team counts as gone.
            if (teams.settings().register().record(space.ownerKey()).map(TeamLibraryRecord::orphanedSince).isPresent()) {
                return null;
            }
            return teams.settings().effective(space).retentionDays();
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not read a team library's retention: %s", e.getClass().getSimpleName());
            return null;
        }
    }

    private LibraryDocumentView teamView(TeamCaller caller, TeamSpace space, LibraryEntry entry, Integer teamRetentionDays) {
        String contributedBy = caller.isMember(space) ? teams.contributorLabel(entry.contributedBy()) : null;
        Instant expiresAt = entry.removedAt() != null ? purgeAt(entry) : teamExpiresAt(entry, teamRetentionDays);
        return LibraryDocumentView.team(entry, space, processingState(entry.storageRef()), expiresAt, contributedBy);
    }

    // ------------------------------------------------------------------ helpers

    /**
     * The caller's library: the request's principal — verified when authorization
     * is enforced, self-asserted otherwise (and then only with the operator's
     * opt-in). Everything else is the one 404.
     */
    /** Who acts, for an audit record: the authenticated principal. */
    private String actor() {
        return guard.callerActor(null);
    }

    private LibraryUser caller() {
        String principal = guard.callerActor(null);
        Provenance provenance = guard.authorizationEnabled() ? Provenance.VERIFIED : Provenance.SELF_ASSERTED;
        Optional<LibraryUser> user = LibraryIdentity.of(principal, provenance, settings.libraryAllowSelfAsserted());
        return user.orElseThrow(RestDocumentLibrary::notFound);
    }

    private IAttachmentStore requireStore() {
        IAttachmentStore store = attachmentStore.isResolvable() ? attachmentStore.get() : null;
        if (store == null) {
            // No store, no library: indistinguishable from any other caller without one.
            throw notFound();
        }
        return store;
    }

    /** The caller's document {@code ref}, removed or not; else the one 404. */
    private static LibraryEntry entryOf(IAttachmentStore store, LibraryUser user, String ref) {
        if (isBlank(ref)) {
            throw notFound();
        }
        Optional<LibraryEntry> entry;
        try {
            entry = store.getLibraryEntry(user.ownerKey(), ref.strip());
        } catch (RuntimeException e) {
            LOGGER.warnf("Reading a library document failed: %s", e.getClass().getSimpleName());
            throw unavailable("The document library could not be read right now.");
        }
        return entry.orElseThrow(RestDocumentLibrary::notFound);
    }

    /** As {@code IAttachmentStore.expiredOfTeam} decides it. */
    private static Instant teamExpiresAt(LibraryEntry entry, Integer teamRetentionDays) {
        if (teamRetentionDays == null || entry.lastAccessedAt() == null) {
            return null;
        }
        int own = entry.retentionDays() != null ? Math.max(0, entry.retentionDays()) : 0;
        int team = Math.max(0, teamRetentionDays);
        int days = own == 0 || team == 0 ? Math.max(own, team) : Math.min(own, team);
        return days == 0 ? null : entry.lastAccessedAt().plus(Duration.ofDays(days));
    }

    private LibraryDocumentView view(LibraryEntry entry) {
        return LibraryDocumentView.personal(entry, processingState(entry.storageRef()), expiresAt(entry));
    }

    /**
     * The newest background job's state, lower-cased; {@code none} without a job;
     * {@code null} (left out) when the job store could not be read. Index and
     * summary jobs do not count: their failure is never the document's.
     */
    private String processingState(String rootRef) {
        if (jobs == null || !jobs.isResolvable()) {
            return "none";
        }
        try {
            List<DocumentJob> found = jobs.get().statusOfRootWithout(rootRef, DocumentProcessing.NOT_READING);
            DocumentJob newest = found == null ? null : found.stream().filter(Objects::nonNull).findFirst().orElse(null);
            if (newest == null || newest.state() == null) {
                return "none";
            }
            return newest.state().name().toLowerCase(Locale.ROOT);
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not read the jobs of a library document: %s", e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * The last opening plus the document's own retention, else the deployment's;
     * {@code null} for none. A removed document is not deleted by its retention but
     * purged after the grace period (WP-5a.4): its removal plus the grace days.
     */
    private Instant expiresAt(LibraryEntry entry) {
        if (entry.removedAt() != null) {
            return purgeAt(entry);
        }
        int days = entry.retentionDays() != null ? entry.retentionDays() : settings.libraryLimits().defaultRetentionDays();
        Instant from = entry.lastAccessedAt() != null ? entry.lastAccessedAt() : entry.savedAt();
        if (days <= 0 || from == null) {
            return null;
        }
        return from.plus(Duration.ofDays(days));
    }

    /**
     * When the purge deletes a removed document: its removal plus the grace days.
     */
    private Instant purgeAt(LibraryEntry entry) {
        return entry.removedAt().plus(Duration.ofDays(settings.libraryRemovalGraceDays()));
    }

    private Scope parseScope(String text) {
        String t = text.strip().toLowerCase(Locale.ROOT);
        if ("team".equals(t)) {
            throw teamRequired();
        }
        return Scope.parse(t)
                .orElseThrow(() -> error(Response.Status.BAD_REQUEST, "UNKNOWN_SCOPE", "The scope must be 'self' or 'global'."));
    }

    private static WebApplicationException teamRequired() {
        return error(Response.Status.BAD_REQUEST, "TEAM_REQUIRED", "Name the team: team=<space>, as GET /workspaces lists it.");
    }

    /** The one 404: the same body whatever the reason. */
    static WebApplicationException notFound() {
        return new WebApplicationException(
                Response.status(Response.Status.NOT_FOUND).entity(NOT_FOUND_BODY).type(MediaType.APPLICATION_JSON_TYPE).build());
    }

    /**
     * A team library write — add, remove, restore, move — is the member's own act:
     * over REST it stands in for the confirmation the in-conversation add asks of
     * the user, and the conversation tools never remove or move a team document at
     * all. A request an agent's tool call made (an httpcall to this deployment, or
     * one carrying a released caller token) is not that member acting, so it is
     * refused with 403 {@code AGENT_ORIGINATED} before anything is read.
     */
    private void refuseAgentTeamWrite() {
        if (AgentOriginatedRequests.currentRequestIsMarked(agentOriginatedRequests)) {
            library.countRefusal(Reason.NOT_CONFIRMED);
            throw error(Response.Status.FORBIDDEN, OversightErrors.AGENT_ORIGINATED, AGENT_TEAM_WRITE_REFUSAL);
        }
    }

    private static WebApplicationException unavailable(String message) {
        return error(Response.Status.SERVICE_UNAVAILABLE, "UNAVAILABLE", message);
    }

    private static WebApplicationException error(Response.Status status, String code, String message) {
        return new WebApplicationException(
                Response.status(status).entity(Map.of("error", message, "code", code)).type(MediaType.APPLICATION_JSON_TYPE).build());
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static boolean contains(String haystack, String foldedNeedle) {
        return haystack != null && UnicodeText.folded(haystack).contains(foldedNeedle);
    }
}
