/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library;

import ai.labs.eddi.engine.attachments.IAttachmentStore.Attachment;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.job.DocumentProcessing.Phase;
import ai.labs.eddi.engine.documents.job.DocumentProcessing.Status;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentAccessDeniedException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentNotFoundException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentQuotaExceededException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.LibraryMeta;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.documents.library.LibraryIdentity.LibraryUser;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit.Surface;
import ai.labs.eddi.engine.documents.library.team.TeamLibrarySettingsService;
import ai.labs.eddi.engine.documents.library.team.TeamSpace;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalAttribution;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.utils.UnicodeText;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * The personal document library: save a conversation's file into it, list, open
 * and (softly) remove its documents — the logic every surface shares. The
 * library tools (WP-5a.2) call it; REST (WP-5a.5) and MCP (WP-5b.4) are meant
 * to call the same methods, so each rule below holds on every path.
 * <p>
 * <b>Who:</b> a {@link Caller} carries a {@link LibraryUser} — only
 * {@link LibraryIdentity} makes one, so a self-asserted user never gets here.
 * Everything is looked up under the caller's own owner key and agent: a name is
 * resolved within the documents that agent sees (those saved for it and those
 * saved for all of the user's agents), never by a reference or an owner a model
 * or client supplied. Another user's document therefore is simply "not found",
 * with no candidates.
 * <p>
 * <b>What it never does:</b> hard-delete (removal is soft; the store's
 * {@code deleteLibraryDocument} is for the retention reaper and
 * administrators), take a title from inside a document (the title is the
 * caller's input or the file name, I11), or log a title, name or reference.
 * <p>
 * <b>Withheld (I3b):</b> whether a file is withheld is conversation-memory
 * state the store cannot see, so {@link #save} and {@link #open} take the
 * acting conversation's withheld roots as a required argument and refuse them.
 * <p>
 * <b>Memory cards (WP-5a.3):</b> saving a document writes its card
 * ({@link DocumentCardWriter}), opening it rewrites the card (so recall, most
 * recently written first, follows use), removing it deletes the card and
 * {@link #restore} writes it again. A card is never worth failing the library
 * operation for: the writer logs and goes on.
 * <p>
 * <b>Team libraries (WP-5b.2):</b> {@link #listTeam}, {@link #resolveTeam},
 * {@link #openTeam} and {@link #saveToTeam} act on a team library the <b>caller
 * has already admitted</b>: membership, the agent's {@code library.teams}, the
 * admission table ({@code TeamAdmission}) and, for an add, the user's
 * confirmation are decided by the surface (the library tools, REST) through
 * {@link LibraryAccessCheck} — this service cannot see a token. What it does
 * decide is the same as for a personal library: withheld roots, names resolved
 * only within that team's documents, never a hard delete. Every team operation
 * is written to the audit ledger ({@link DocumentLibraryAudit}), never with a
 * query, a title or a storage reference.
 * <p>
 * Meters: {@value #METER_DOCUMENTS}{@code {scope}} counts documents put into
 * libraries ({@code self}, {@code global}, {@code team}),
 * {@value #METER_REFUSED}{@code {reason}} the refusals. Tags are the enum names
 * only.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class DocumentLibraryService {

    private static final Logger LOGGER = Logger.getLogger(DocumentLibraryService.class);

    /** Documents put into a library, by scope ({@code self}, {@code global}). */
    public static final String METER_DOCUMENTS = "eddi.document.library.documents";
    /** Library operations refused, by reason. */
    public static final String METER_REFUSED = "eddi.document.library.refused";

    /** Entries read per store call while scanning a library. */
    static final int PAGE = 100;
    /**
     * Most entries one scan reads: a library holds 50 documents by default
     * ({@code eddi.documents.library.max-per-user}), so this only bounds a
     * deployment that raised that limit very far.
     */
    static final int MAX_SCANNED = 2_000;
    /** Most candidates an ambiguous name lists. */
    static final int MAX_CANDIDATES = 10;

    private static final String PDF = "application/pdf";
    private static final Pattern CONTROL = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Co}\\p{Cn}]");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern EXTENSION = Pattern.compile("\\.[A-Za-z0-9]{1,5}$");

    /** A library scope a document can be saved under in this version. */
    public enum Scope {
        /** Only the agent that saved it. */
        SELF,
        /** All of the user's agents. */
        GLOBAL;

        /** {@code self} / {@code global}, as configs and tools spell it. */
        public String wire() {
            return name().toLowerCase(Locale.ROOT);
        }

        /** The scope {@code text} names, ignoring case; empty for anything else. */
        public static Optional<Scope> parse(String text) {
            if (text == null) {
                return Optional.empty();
            }
            String t = text.strip().toLowerCase(Locale.ROOT);
            for (Scope scope : values()) {
                if (scope.wire().equals(t)) {
                    return Optional.of(scope);
                }
            }
            return Optional.empty();
        }
    }

    /** Why an operation was refused; the {@value #METER_REFUSED} tag. */
    public enum Reason {
        /** Nothing of that name among the caller's documents, or no such file. */
        NOT_FOUND,
        /** An unqualified name matched more than one document. */
        AMBIGUOUS,
        /** The file is withheld in the acting conversation (I3b). */
        WITHHELD,
        /**
         * Only the conversation a file was uploaded to may save it, and only once.
         */
        NOT_OWNED,
        /** The library's quota. */
        LIBRARY_FULL,
        /** A scope the agent or the deployment does not offer. */
        SCOPE_NOT_OFFERED,
        /** The per-turn cap of the tools. */
        TURN_LIMIT,
        /**
         * A team add without the user's confirmation (a mandatory approval by the
         * conversation's user or an administrator on their behalf).
         */
        NOT_CONFIRMED,
        /**
         * The team's documents may not reach this conversation, or this agent may not
         * use the team (D§12.3).
         */
        NOT_ADMITTED,
        /**
         * The background reading of a large file has not finished. Once the file is in
         * a library no job reads it any more, so what is unread would stay unread.
         */
        STILL_READING,
        /**
         * A large file that nobody has read, of a user whose data may not be processed
         * (GDPR Art. 18): its reading cannot start, so waiting does not help.
         */
        PROCESSING_RESTRICTED,
        /** The store failed or refused the input. */
        UNAVAILABLE;

        /** The meter tag. */
        public String tag() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * A refusal, with a message that may be shown to a model or a user: it names
     * nothing outside the caller's own library.
     */
    public static final class LibraryRefusal extends Exception {
        private final Reason reason;
        private final List<String> candidates;

        public LibraryRefusal(Reason reason, String message) {
            this(reason, message, List.of());
        }

        public LibraryRefusal(Reason reason, String message, List<String> candidates) {
            super(message);
            this.reason = reason;
            this.candidates = List.copyOf(candidates);
        }

        public Reason reason() {
            return reason;
        }

        /** For {@link Reason#AMBIGUOUS}: the qualified names that matched. */
        public List<String> candidates() {
            return candidates;
        }
    }

    /**
     * Who acts: the library's user, the agent (whose {@code self} documents are
     * seen) and the conversation acting (that gets the grant on open, and from
     * which a file is saved).
     */
    public record Caller(LibraryUser user, String agentId, String conversationId) {
        public Caller {
            if (user == null) {
                throw new IllegalArgumentException("A library caller needs a library user");
            }
            // Never null: listByOwner reads a null agent as "every agent's documents".
            if (agentId == null || agentId.isBlank()) {
                throw new IllegalArgumentException("A library caller needs an agent");
            }
            if (conversationId == null || conversationId.isBlank()) {
                throw new IllegalArgumentException("A library caller needs a conversation");
            }
        }
    }

    /**
     * A standing team's scheduled run: the one caller without a library user. It
     * lists and opens the documents of a team that admitted it, and nothing else
     * takes one. It carries no user id, because the one such a run has is a stored
     * id nobody signed in with.
     *
     * @param discussionId
     *            the cadence discussion, for the audit record
     * @param conversationId
     *            the member conversation acting, which gets the grant on open
     */
    public record TeamRun(String discussionId, String conversationId) {
        public TeamRun {
            if (discussionId == null || discussionId.isBlank()) {
                throw new IllegalArgumentException("A team run needs its discussion");
            }
            if (conversationId == null || conversationId.isBlank()) {
                throw new IllegalArgumentException("A team run needs a conversation");
            }
        }
    }

    /**
     * What a listing found.
     *
     * @param entries
     *            the matching documents shown, most recently opened first
     * @param matched
     *            how many matched in all
     * @param scanLimited
     *            whether the scan stopped at {@link #MAX_SCANNED} entries
     */
    public record Listing(List<LibraryEntry> entries, int matched, boolean scanLimited) {
        public Listing {
            entries = List.copyOf(entries);
        }
    }

    private final Instance<IAttachmentStore> storeInstance;
    private final IAttachmentStore directStore;
    private final MeterRegistry meterRegistry;

    /** CDI: the memory card writer (WP-5a.3). */
    @Inject
    Instance<DocumentCardWriter> cardWriterInstance;
    /** CDI: asked whether an A2A peer reached the saving conversation. */
    @Inject
    Instance<IConversationMemoryStore> conversationStoreInstance;
    /** Tests: that store, or {@code null} for none. */
    private IConversationMemoryStore directConversationStore;

    /** Tests: the conversation store {@link #save} asks for the A2A peer mark. */
    public void useConversationStore(IConversationMemoryStore store) {
        this.directConversationStore = store;
    }

    /** CDI: asked whether a large file has been read before it is saved. */
    @Inject
    Instance<DocumentProcessing> processingInstance;
    /** CDI: the size up to which a file is read without a job. */
    @Inject
    Instance<DocumentSettings> settingsInstance;
    /** Tests: the former, or {@code null} for none. */
    private DocumentProcessing directProcessing;
    /** Tests: the latter. */
    private long directReadDirectlyUpTo;

    /** Tests: files above {@code readDirectlyUpTo} bytes wait for their reading. */
    public DocumentLibraryService withProcessing(DocumentProcessing processing, long readDirectlyUpTo) {
        this.directProcessing = processing;
        this.directReadDirectlyUpTo = readDirectlyUpTo;
        return this;
    }

    /**
     * Whether {@link #save} and {@link #saveToTeam} refuse this file because its
     * background reading has not ended. Asks for no reading and never throws, for a
     * caller that has not decided to save yet; {@code false} when the file cannot
     * be checked, which the save itself then reports.
     */
    public boolean waitsForReading(String rootRef, Caller caller) {
        try {
            DocumentProcessing processing = store() == null ? null : readByAJob(store(), rootRef, caller);
            return processing != null && !processing.status(rootRef).phase().terminal();
        } catch (AttachmentStoreException | RuntimeException e) {
            return false;
        }
    }

    /**
     * Refuses a PDF that only a background job can read while that job is not done,
     * and asks for the job when nobody has: in a library no job reads it any more.
     * A reading that ended, well or not, holds nothing up, and neither does a
     * deployment without jobs. A file this conversation does not own is left to the
     * store's own refusal.
     */
    public void requireRead(String rootRef, Caller caller) throws LibraryRefusal {
        DocumentProcessing processing;
        try {
            processing = readByAJob(requireStore(), rootRef, caller);
        } catch (AttachmentStoreException | RuntimeException e) {
            LOGGER.warnf("Could not check a large file before a library save: %s", e.getClass().getSimpleName());
            throw refuse(Reason.UNAVAILABLE, "The file could not be saved to the library right now.");
        }
        if (processing == null) {
            return;
        }
        String userId = caller.user().userId();
        Status status = processing.status(rootRef);
        if (status.phase() == Phase.NOT_STARTED) {
            status = processing.request(rootRef, caller.conversationId(), userId);
        }
        if (status.phase() == Phase.UNAVAILABLE) {
            if (processing.restricted(userId)) {
                throw refuse(Reason.PROCESSING_RESTRICTED, "This large document has not been read, so it cannot be put into a library, and its "
                        + "reading cannot start because processing of the user's data is restricted (GDPR Art. 18). Trying again does not help "
                        + "while that restriction is in place; the file stays in this conversation.");
            }
            throw refuse(Reason.STILL_READING, "This large document has not been read yet, and it can be saved only once it is; saved now, "
                    + "it could not be read any more. Its reading could not be started or checked just now: " + status.sentence()
                    + " Try again later.");
        }
        if (!status.phase().terminal()) {
            throw refuse(Reason.STILL_READING, "This large document is still being read, and it can be saved once that is done; saved now, "
                    + "the unread part could not be read any more. Reading: " + status.sentence() + " Try again later.");
        }
    }

    /**
     * What reads {@code rootRef} in the background, or {@code null} when the file
     * needs no such reading.
     */
    private DocumentProcessing readByAJob(IAttachmentStore store, String rootRef, Caller caller)
            throws AttachmentStoreException {
        boolean direct = directProcessing != null;
        if (!direct && (processingInstance == null || !processingInstance.isResolvable())) {
            return null;
        }
        DocumentProcessing processing = direct ? directProcessing : processingInstance.get();
        long readDirectlyUpTo = direct ? directReadDirectlyUpTo : settingsInstance.get().attachmentMaxSizeBytes();
        try {
            Attachment file = store.getMetadata(rootRef, caller.conversationId());
            if (file == null || file.sizeBytes() <= readDirectlyUpTo || !PDF.equalsIgnoreCase(file.mimeType()) || !processing.available()) {
                return null;
            }
            OwnerRef owner = store.ownerOf(rootRef, caller.conversationId());
            return owner != null && owner.scope() == OwnerScope.CONVERSATION && caller.conversationId().equals(file.conversationId())
                    ? processing
                    : null;
        } catch (AttachmentNotFoundException | AttachmentAccessDeniedException e) {
            return null;
        }
    }

    /** Tests: the memory card writer, or {@code null} for none. */
    private DocumentCardWriter directCardWriter;

    /** CDI: the register of team libraries (WP-5b.3). */
    @Inject
    Instance<TeamLibrarySettingsService> teamSettingsInstance;
    /** Tests: the register, or {@code null} for none. */
    private TeamLibrarySettingsService directTeamSettings;

    /** Tests: notes teams in {@code settings}. */
    public DocumentLibraryService withTeamSettings(TeamLibrarySettingsService settings) {
        this.directTeamSettings = settings;
        return this;
    }

    private TeamLibrarySettingsService teamSettings() {
        return directTeamSettings != null
                ? directTeamSettings
                : teamSettingsInstance != null && teamSettingsInstance.isResolvable() ? teamSettingsInstance.get() : null;
    }

    /**
     * Notes the team before a document goes into its library. Refused as
     * unavailable when that fails: a library nobody noted could never be told from
     * one whose team is gone.
     */
    private void noteTeam(TeamSpace team) throws LibraryRefusal {
        TeamLibrarySettingsService settings = teamSettings();
        if (settings == null) {
            return;
        }
        try {
            settings.noteTeam(team);
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not note a team library before adding to it: %s", e.getClass().getSimpleName());
            throw refuse(Reason.UNAVAILABLE, "The file could not be added to the team library right now.");
        }
    }

    /** CDI: the team library's audit records (WP-5b.2). */
    @Inject
    Instance<DocumentLibraryAudit> auditInstance;
    /** Tests: the audit, or {@code null} for none. */
    private DocumentLibraryAudit directAudit;

    @Inject
    public DocumentLibraryService(Instance<IAttachmentStore> attachmentStore, MeterRegistry meterRegistry) {
        this.storeInstance = attachmentStore;
        this.directStore = null;
        this.meterRegistry = meterRegistry;
    }

    /**
     * Direct construction, for tests.
     *
     * @param attachmentStore
     *            the store, or {@code null}: {@link #available()} is then false
     */
    public DocumentLibraryService(IAttachmentStore attachmentStore, MeterRegistry meterRegistry) {
        this.storeInstance = null;
        this.directStore = attachmentStore;
        this.meterRegistry = meterRegistry != null ? meterRegistry : new SimpleMeterRegistry();
    }

    /**
     * Direct construction with a memory card writer, for tests.
     *
     * @param cardWriter
     *            the writer, or {@code null}: no cards
     */
    public DocumentLibraryService(IAttachmentStore attachmentStore, MeterRegistry meterRegistry, DocumentCardWriter cardWriter) {
        this(attachmentStore, meterRegistry);
        this.directCardWriter = cardWriter;
    }

    private DocumentCardWriter cards() {
        if (directCardWriter != null) {
            return directCardWriter;
        }
        return cardWriterInstance != null && cardWriterInstance.isResolvable() ? cardWriterInstance.get() : null;
    }

    /** Tests: records team operations with {@code audit}. */
    public DocumentLibraryService withAudit(DocumentLibraryAudit audit) {
        this.directAudit = audit;
        return this;
    }

    /** The team library's audit; never {@code null} (a no-op without a ledger). */
    public DocumentLibraryAudit audit() {
        if (directAudit != null) {
            return directAudit;
        }
        if (auditInstance != null && auditInstance.isResolvable()) {
            return auditInstance.get();
        }
        return NO_AUDIT;
    }

    private static final DocumentLibraryAudit NO_AUDIT = new DocumentLibraryAudit((AuditLedgerService) null);

    private IAttachmentStore store() {
        if (storeInstance != null) {
            return storeInstance.isResolvable() ? storeInstance.get() : null;
        }
        return directStore;
    }

    /** Whether there is an attachment store to keep a library in. */
    public boolean available() {
        return store() != null;
    }

    /**
     * The scopes an agent may save under: its {@code library.scopes}, narrowed to
     * the deployment's {@code eddi.documents.library.allowed-scopes}, and to the
     * scopes this version has ({@code team} comes with the team library).
     */
    public static Set<Scope> offeredScopes(EffectiveDocumentsConfig.Library library, List<String> allowedByOperator) {
        Set<Scope> offered = EnumSet.noneOf(Scope.class);
        if (library == null || allowedByOperator == null) {
            return offered;
        }
        for (String configured : library.scopes()) {
            Scope.parse(configured).filter(scope -> allowedByOperator.contains(scope.wire())).ifPresent(offered::add);
        }
        return offered;
    }

    /** The scope a document was saved under. */
    public static Scope scopeOf(LibraryEntry entry) {
        return entry.agentScope() == null ? Scope.GLOBAL : Scope.SELF;
    }

    /** The owner-qualified name of a document of the caller's personal library. */
    public static QualifiedName nameOf(LibraryEntry entry) {
        return QualifiedName.mine(entry.slug());
    }

    /** The owner-qualified name of a document of {@code team}'s library. */
    public static QualifiedName nameOf(LibraryEntry entry, TeamSpace team) {
        return new QualifiedName(QualifiedName.Kind.TEAM, team.path(), entry.slug());
    }

    // ------------------------------------------------------------------ list

    /**
     * The caller's documents this agent sees, most recently opened first, filtered
     * by {@code query} (a case-insensitive part of the title, name or file name)
     * and {@code scope}; at most {@code maxShown} of them.
     */
    public Listing list(Caller caller, String query, Scope scopeOrNull, int maxShown) throws LibraryRefusal {
        requireNoA2aPeer(caller.conversationId(), NO_LIBRARY_FOR_PEERS);
        String q = query == null ? "" : UnicodeText.folded(query.strip());
        Scan scan = scan(caller);
        List<LibraryEntry> shown = new ArrayList<>();
        int matched = 0;
        for (LibraryEntry entry : scan.entries()) {
            if (scopeOrNull != null && scopeOf(entry) != scopeOrNull) {
                continue;
            }
            if (!q.isEmpty() && !contains(entry.title(), q) && !contains(entry.slug(), q) && !contains(entry.filename(), q)
                    && !contains(nameOf(entry).format(), q)) {
                continue;
            }
            matched++;
            if (shown.size() < Math.max(0, maxShown)) {
                shown.add(entry);
            }
        }
        return new Listing(shown, matched, scan.limited());
    }

    // ------------------------------------------------------------------ resolve

    /**
     * The document {@code name} points to among the caller's documents this agent
     * sees. A qualified name ({@code mine/<slug>}) matches its slug; an unqualified
     * one matches a slug, then a title, then a file name, ignoring case — exactly
     * one document, or it is refused with the candidates (all of them the caller's
     * own).
     */
    public LibraryEntry resolve(Caller caller, String name) throws LibraryRefusal {
        if (name == null || name.isBlank()) {
            throw refuse(Reason.NOT_FOUND, "Name a document of the library: a name listLibraryDocuments shows, such as mine/annual-report.");
        }
        String text = name.strip();
        requireNoA2aPeer(caller.conversationId(), NO_LIBRARY_FOR_PEERS);
        boolean qualified = QualifiedName.isQualified(text);
        String slug = text.toLowerCase(Locale.ROOT);
        if (qualified) {
            Optional<QualifiedName> parsed = QualifiedName.parse(text);
            if (parsed.isPresent() && parsed.get().kind() == QualifiedName.Kind.TEAM) {
                throw refuse(Reason.NOT_FOUND, "That names a team document, not one of your personal library.");
            }
            slug = parsed.map(QualifiedName::slug).orElse(null);
        }
        Optional<LibraryEntry> named = bySlug(caller.user().ownerKey(), caller.agentId(), slug, caller.conversationId());
        if (named.isPresent()) {
            return named.get();
        }
        if (qualified) {
            throw notFound();
        }
        Scan scan = scan(caller);
        List<LibraryEntry> visible = scan.entries();
        for (EntryMatch matcher : matchersFor(text)) {
            List<LibraryEntry> matches = visible.stream().filter(matcher::matches).toList();
            if (matches.size() == 1) {
                return matches.get(0);
            }
            if (matches.size() > 1) {
                List<String> candidates = matches.stream().limit(MAX_CANDIDATES).map(e -> nameOf(e).format()).toList();
                throw refuse(Reason.AMBIGUOUS, "More than one document is called that; name one of them: " + String.join(", ", candidates)
                        + (matches.size() > candidates.size() ? " (and " + (matches.size() - candidates.size()) + " more)" : "") + ".",
                        candidates);
            }
        }
        throw scan.limited() ? notFoundAmongTheRecent() : notFound();
    }

    /**
     * The document named {@code slug}, by an index and not by the scan, which stops
     * at {@link #MAX_SCANNED} documents.
     */
    private Optional<LibraryEntry> bySlug(String ownerKey, String agentId, String slug, String conversationId) throws LibraryRefusal {
        if (slug == null || slug.isBlank()) {
            return Optional.empty();
        }
        IAttachmentStore store = requireStore();
        try {
            return store.libraryEntryBySlug(ownerKey, agentId, slug);
        } catch (RuntimeException e) {
            LOGGER.warnf("Looking up a library document failed in conversation '%s': %s", sanitize(conversationId),
                    e.getClass().getSimpleName());
            throw refuse(Reason.UNAVAILABLE, "The document library could not be read right now.");
        }
    }

    /** A title or file name was not found, and not every document was searched. */
    private LibraryRefusal notFoundAmongTheRecent() {
        return refuse(Reason.NOT_FOUND, "No document of that title or file name is among the " + MAX_SCANNED + " most recently opened "
                + "ones, and this library may hold more. Use the document's own name, as listLibraryDocuments shows it.");
    }

    @FunctionalInterface
    private interface EntryMatch {
        boolean matches(LibraryEntry entry);
    }

    /**
     * What an unqualified name can mean, the most exact reading first: titles that
     * differ only in case, or in how an accent is written, stay apart for whoever
     * types one of them as it is.
     */
    private static List<EntryMatch> matchersFor(String text) {
        return List.of(e -> e.slug().equalsIgnoreCase(text),
                e -> text.equals(e.title()), e -> text.equalsIgnoreCase(e.title()), e -> UnicodeText.equalsIgnoreCase(text, e.title()),
                e -> text.equals(e.filename()), e -> text.equalsIgnoreCase(e.filename()), e -> UnicodeText.equalsIgnoreCase(text, e.filename()));
    }

    // ------------------------------------------------------------------ save

    /**
     * Puts a file of the acting conversation into the caller's library: the store
     * moves the root and its lineage, the conversation keeps a grant.
     *
     * @param rootRef
     *            the file, a root the acting conversation owns — resolved by the
     *            caller from that conversation's own listing, never taken from a
     *            model or client as is
     * @param withheldRootRefs
     *            the roots withheld in the acting conversation; a withheld root is
     *            refused (I3b)
     * @param scope
     *            {@code null} for {@link Scope#SELF}
     * @param title
     *            the title to save it under; blank for the file name. Never text
     *            from inside the document
     * @param fileName
     *            the file's name, the fallback title
     */
    public LibraryEntry save(Caller caller, String rootRef, Set<String> withheldRootRefs, Scope scope, String title, String fileName)
            throws LibraryRefusal {
        return save(caller, rootRef, withheldRootRefs, scope, title, fileName, true, null);
    }

    private static final String NO_LIBRARY_FOR_PEERS = "This conversation was started or continued by an A2A peer: "
            + "there is no document library in it.";

    /**
     * Refuses a library read or save from a conversation an A2A peer reached, by
     * the stored mark: a turn's memory, loaded before a peer's message, does not
     * carry it yet. The mark is stored before the peer's files and turn.
     */
    private void requireNoA2aPeer(String conversationId, String refusal) throws LibraryRefusal {
        if (reachedByA2aPeer(conversationId)) {
            throw refuse(Reason.NOT_OWNED, refusal);
        }
    }

    /**
     * Whether the stored conversation carries the A2A peer mark
     * ({@link IConversationMemoryStore#isA2aPeer}). Ask after the file is known to
     * exist: the mark is stored before a peer's file is.
     *
     * @throws LibraryRefusal
     *             {@code UNAVAILABLE} when it cannot be checked
     */
    public boolean reachedByA2aPeer(String conversationId) throws LibraryRefusal {
        // Without CDI (direct construction in tests) there is no store to ask.
        if (conversationId == null || (directConversationStore == null && conversationStoreInstance == null)) {
            return false;
        }
        try {
            IConversationMemoryStore conversations = directConversationStore != null
                    ? directConversationStore
                    : conversationStoreInstance.get();
            return conversations.isA2aPeer(conversationId);
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not check a conversation before a library save: %s", e.getClass().getSimpleName());
            throw refuse(Reason.UNAVAILABLE, "The file could not be saved to the library right now.");
        }
    }

    /**
     * {@link #save(Caller, String, Set, Scope, String, String)}, saying whether the
     * document gets a memory card: the agent's {@code library.memoryCard}.
     *
     * @param origin
     *            the origin taint of the saving conversation
     *            ({@code TurnOrigin#ofConversation}), which the card carries;
     *            {@code null} when no mail started it
     */
    public LibraryEntry save(Caller caller, String rootRef, Set<String> withheldRootRefs, Scope scope, String title, String fileName,
                             boolean memoryCard, String origin)
            throws LibraryRefusal {
        return save(caller, rootRef, withheldRootRefs, scope, title, fileName, memoryCard, origin, null);
    }

    /**
     * {@link #save(Caller, String, Set, Scope, String, String, boolean, String)},
     * with the document's own retention (WP-5a.4).
     *
     * @param retentionDays
     *            what {@code DocumentSettings#libraryRetentionFor} made of the
     *            agent's {@code library.retentionDays}: days after the last
     *            opening, {@code 0} to keep it until removed, {@code null} for the
     *            deployment's retention
     */
    public LibraryEntry save(Caller caller, String rootRef, Set<String> withheldRootRefs, Scope scope, String title, String fileName,
                             boolean memoryCard, String origin, Integer retentionDays)
            throws LibraryRefusal {
        if (withheldRootRefs == null) {
            throw new IllegalArgumentException("The withheld roots of the acting conversation are required");
        }
        if (rootRef == null || rootRef.isBlank()) {
            throw notFound();
        }
        if (withheldRootRefs.contains(rootRef)) {
            throw refuse(Reason.WITHHELD, "This file was part of a message that was refused, so it cannot be saved to the library.");
        }
        IAttachmentStore store = requireStore();
        requireNoA2aPeer(caller.conversationId(),
                "This conversation was started or continued by an A2A peer: its files cannot be saved to a library.");
        requireRead(rootRef, caller);
        Scope effectiveScope = scope != null ? scope : Scope.SELF;
        String cleanTitle = sanitizeTitle(title);
        boolean fromFileName = cleanTitle.isEmpty();
        if (fromFileName) {
            cleanTitle = sanitizeTitle(fileName);
        }
        if (cleanTitle.isEmpty()) {
            cleanTitle = QualifiedName.FALLBACK_SLUG;
        }
        String slugSource = fromFileName ? EXTENSION.matcher(cleanTitle).replaceFirst("") : cleanTitle;
        LibraryEntry saved;
        try {
            LibraryMeta meta = new LibraryMeta(cleanTitle, QualifiedName.slugOf(slugSource),
                    effectiveScope == Scope.SELF ? caller.agentId() : null, retentionDays);
            saved = store.promote(rootRef, caller.conversationId(), caller.user().owner(), meta);
        } catch (AttachmentNotFoundException e) {
            throw notFound();
        } catch (AttachmentAccessDeniedException e) {
            throw refuse(Reason.NOT_OWNED, "Only a file uploaded to this conversation can be saved, and only once: this one belongs to "
                    + "another conversation or is in a library already.");
        } catch (AttachmentQuotaExceededException e) {
            // The store's message names only numbers.
            throw refuse(Reason.LIBRARY_FULL, e.getMessage());
        } catch (AttachmentStoreException | RuntimeException e) {
            LOGGER.warnf("Saving a file of conversation '%s' to a library failed: %s", sanitize(caller.conversationId()),
                    e.getClass().getSimpleName());
            throw refuse(Reason.UNAVAILABLE, "The file could not be saved to the library right now.");
        }
        meterRegistry.counter(METER_DOCUMENTS, "scope", effectiveScope.wire()).increment();
        if (memoryCard) {
            writeCard(caller.user(), saved, origin, caller.agentId());
        }
        return saved;
    }

    // ------------------------------------------------------------------ open

    /**
     * Opens a document of the caller's library in the acting conversation: grants
     * it read access (one grant on the root, which covers every derived view, so
     * nothing is extracted again) and records the access, from which retention
     * counts. The caller makes the file an attachment of the conversation's current
     * step.
     *
     * @param withheldRootRefs
     *            the roots withheld in the acting conversation; a withheld root is
     *            refused (I3b)
     */
    public LibraryEntry open(Caller caller, String name, Set<String> withheldRootRefs) throws LibraryRefusal {
        return open(caller, name, withheldRootRefs, true, null);
    }

    /**
     * {@link #open(Caller, String, Set)}, saying whether the document's memory card
     * is rewritten (which puts it first in the recall order): the agent's
     * {@code library.memoryCard}.
     *
     * @param origin
     *            the origin taint of the opening conversation, added to the card's
     *            own (never clearing it); {@code null} when no mail started it
     */
    public LibraryEntry open(Caller caller, String name, Set<String> withheldRootRefs, boolean memoryCard, String origin)
            throws LibraryRefusal {
        if (withheldRootRefs == null) {
            throw new IllegalArgumentException("The withheld roots of the acting conversation are required");
        }
        LibraryEntry entry = resolve(caller, name);
        if (withheldRootRefs.contains(entry.storageRef())) {
            throw refuse(Reason.WITHHELD, "This document was part of a message that was refused here, so it cannot be opened in this "
                    + "conversation.");
        }
        IAttachmentStore store = requireStore();
        try {
            // Only a reference just resolved under the caller's own owner key is granted,
            // and only while that key still owns it: it may have moved since.
            store.grantAccessIfOwnedBy(entry.storageRef(), caller.conversationId(), caller.user().ownerKey());
        } catch (AttachmentNotFoundException e) {
            throw notFound();
        } catch (AttachmentStoreException | RuntimeException e) {
            LOGGER.warnf("Opening a library document in conversation '%s' failed: %s", sanitize(caller.conversationId()),
                    e.getClass().getSimpleName());
            throw refuse(Reason.UNAVAILABLE, "The document could not be opened right now.");
        }
        try {
            store.touchAccess(entry.storageRef());
        } catch (RuntimeException e) {
            // Retention then counts from the previous opening; the grant stands.
            LOGGER.debugf("Could not record the opening of a library document: %s", e.getClass().getSimpleName());
        }
        if (memoryCard) {
            writeCard(caller.user(), entry, origin, caller.agentId());
        }
        return entry;
    }

    // ------------------------------------------------------------------ remove

    /**
     * Removes a document from the caller's library — <b>softly</b>: it is hidden
     * from listings and from the files of the conversations that opened it, and can
     * be restored until it is purged. Nothing is deleted here.
     */
    public LibraryEntry remove(Caller caller, String name) throws LibraryRefusal {
        LibraryEntry entry = resolve(caller, name);
        IAttachmentStore store = requireStore();
        boolean hidden;
        try {
            hidden = store.softRemove(caller.user().ownerKey(), entry.storageRef(), Instant.now());
        } catch (RuntimeException e) {
            LOGGER.warnf("Removing a library document failed in conversation '%s': %s", sanitize(caller.conversationId()),
                    e.getClass().getSimpleName());
            throw refuse(Reason.UNAVAILABLE, "The document could not be removed right now.");
        }
        if (!hidden) {
            throw notFound();
        }
        // Hidden documents have no card; restore writes it again.
        DocumentCardWriter cards = cards();
        if (cards != null) {
            cards.remove(caller.user().userId(), caller.user().ownerKey(), entry.storageRef());
        }
        return entry;
    }

    // ------------------------------------------------------------------ restore

    /**
     * Brings a soft-removed document of {@code user}'s library back, and writes its
     * memory card again — for the surfaces that restore (REST, the Manager); a
     * model never restores. The reference must be one the caller resolved under
     * this user's own owner key.
     *
     * @return whether a removed document was restored
     */
    public boolean restore(LibraryUser user, String storageRef) {
        if (user == null || storageRef == null || storageRef.isBlank()) {
            return false;
        }
        IAttachmentStore store = store();
        if (store == null || !store.restore(user.ownerKey(), storageRef)) {
            return false;
        }
        try {
            // The library entry records no origin, so a card a mail-started turn wrote
            // comes back untainted unless this request is tainted itself.
            store.getLibraryEntry(user.ownerKey(), storageRef).ifPresent(entry -> writeCard(user, entry, TurnOrigin.current(), null));
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not read a restored library document to write its memory card: %s", e.getClass().getSimpleName());
        }
        return true;
    }

    private void writeCard(LibraryUser user, LibraryEntry entry, String origin, String writerAgentId) {
        DocumentCardWriter cards = cards();
        if (cards != null) {
            cards.write(user.userId(), entry, origin, writerAgentId);
        }
    }

    // ------------------------------------------------------------------ helpers

    /**
     * A refusal, counted — for one decided outside this service (a tool's per-turn
     * cap, a scope it does not offer).
     */
    public LibraryRefusal refuse(Reason reason, String message) {
        return refuse(reason, message, List.of());
    }

    /** Counts a refusal whose message the caller writes itself. */
    public void countRefusal(Reason reason) {
        meterRegistry.counter(METER_REFUSED, "reason", reason.tag()).increment();
    }

    private LibraryRefusal refuse(Reason reason, String message, List<String> candidates) {
        countRefusal(reason);
        return new LibraryRefusal(reason, message, candidates);
    }

    private LibraryRefusal notFound() {
        return refuse(Reason.NOT_FOUND, "No document of that name is in your library. Call listLibraryDocuments to see what is there.");
    }

    private IAttachmentStore requireStore() throws LibraryRefusal {
        IAttachmentStore store = store();
        if (store == null) {
            throw refuse(Reason.UNAVAILABLE, "The document library is not available.");
        }
        return store;
    }

    private record Scan(List<LibraryEntry> entries, boolean limited) {
    }

    // ------------------------------------------------------------------ teams

    /**
     * The documents of {@code team}'s library, most recently opened first, filtered
     * by {@code query} like {@link #list}. A filtered listing is recorded as a
     * search — the count, never the query.
     */
    public Listing listTeam(Caller caller, TeamSpace team, String query, int maxShown, Surface surface) throws LibraryRefusal {
        Listing listing = listTeam(caller.conversationId(), team, query, maxShown);
        if (filtered(query)) {
            audit().searched(caller.user().userId(), surface, team.spaceId(), listing.matched());
        }
        return listing;
    }

    /** {@link #listTeam(Caller, TeamSpace, String, int, Surface)} for a run. */
    public Listing listTeam(TeamRun run, TeamSpace team, String query, int maxShown) throws LibraryRefusal {
        Listing listing = listTeam(run.conversationId(), team, query, maxShown);
        if (filtered(query)) {
            audit().searchedByRun(run.discussionId(), team.spaceId(), listing.matched());
        }
        return listing;
    }

    private static boolean filtered(String query) {
        return query != null && !query.isBlank();
    }

    private Listing listTeam(String conversationId, TeamSpace team, String query, int maxShown) throws LibraryRefusal {
        requireNoA2aPeer(conversationId, NO_LIBRARY_FOR_PEERS);
        requireTeam(team);
        String q = query == null ? "" : UnicodeText.folded(query.strip());
        Scan scan = scan(team.ownerKey(), null, conversationId);
        List<LibraryEntry> shown = new ArrayList<>();
        int matched = 0;
        for (LibraryEntry entry : scan.entries()) {
            if (entry.scope() != OwnerScope.TEAM) {
                continue;
            }
            if (!q.isEmpty() && !contains(entry.title(), q) && !contains(entry.slug(), q) && !contains(entry.filename(), q)
                    && !contains(nameOf(entry, team).format(), q)) {
                continue;
            }
            matched++;
            if (shown.size() < Math.max(0, maxShown)) {
                shown.add(entry);
            }
        }
        return new Listing(shown, matched, scan.limited());
    }

    /**
     * The document of {@code team}'s library that {@code name} points to: a
     * qualified name of that team ({@code team:<path>/<slug>}) or an unqualified
     * slug, title or file name — exactly one, or refused with candidates (all of
     * them that team's).
     */
    public LibraryEntry resolveTeam(Caller caller, TeamSpace team, String name) throws LibraryRefusal {
        return resolveTeam(caller.conversationId(), team, name);
    }

    private LibraryEntry resolveTeam(String conversationId, TeamSpace team, String name) throws LibraryRefusal {
        requireNoA2aPeer(conversationId, NO_LIBRARY_FOR_PEERS);
        requireTeam(team);
        if (name == null || name.isBlank()) {
            throw teamNotFound();
        }
        String text = name.strip();
        boolean qualified = QualifiedName.isQualified(text);
        String slug = text.toLowerCase(Locale.ROOT);
        if (qualified) {
            Optional<QualifiedName> parsed = QualifiedName.parse(text);
            if (parsed.isEmpty() || parsed.get().kind() != QualifiedName.Kind.TEAM) {
                throw teamNotFound();
            }
            Optional<TeamSpace> named = TeamSpace.parse(parsed.get().team());
            if (named.isEmpty() || !named.get().ownerKey().equals(team.ownerKey())) {
                throw teamNotFound();
            }
            slug = parsed.get().slug();
        }
        Optional<LibraryEntry> exact = bySlug(team.ownerKey(), null, slug, conversationId).filter(e -> e.scope() == OwnerScope.TEAM);
        if (exact.isPresent()) {
            return exact.get();
        }
        if (qualified) {
            throw teamNotFound();
        }
        Scan scan = scan(team.ownerKey(), null, conversationId);
        List<LibraryEntry> visible = scan.entries().stream().filter(e -> e.scope() == OwnerScope.TEAM).toList();
        for (EntryMatch matcher : matchersFor(text)) {
            List<LibraryEntry> matches = visible.stream().filter(matcher::matches).toList();
            if (matches.size() == 1) {
                return matches.get(0);
            }
            if (matches.size() > 1) {
                List<String> candidates = matches.stream().limit(MAX_CANDIDATES).map(e -> nameOf(e, team).format()).toList();
                throw refuse(Reason.AMBIGUOUS, "More than one document of the team is called that; name one of them: "
                        + String.join(", ", candidates) + ".", candidates);
            }
        }
        throw scan.limited() ? notFoundAmongTheRecent() : teamNotFound();
    }

    /**
     * Opens a team document in the acting conversation: a grant on the root — only
     * while {@code team} still owns it — the access recorded and an {@code OPENED}
     * audit record. <b>No memory card</b>: a card is recalled into every later
     * conversation of the user without any team check, so a team document's title
     * would follow a member out of the team. The team listing is how it is found.
     */
    public LibraryEntry openTeam(Caller caller, TeamSpace team, String name, Set<String> withheldRootRefs) throws LibraryRefusal {
        LibraryEntry entry = openTeam(caller.conversationId(), team, name, withheldRootRefs);
        audit().opened(caller.user().userId(), Surface.TOOL, team.spaceId(), entry.storageRef());
        return entry;
    }

    /** {@link #openTeam(Caller, TeamSpace, String, Set)} for a run. */
    public LibraryEntry openTeam(TeamRun run, TeamSpace team, String name, Set<String> withheldRootRefs) throws LibraryRefusal {
        LibraryEntry entry = openTeam(run.conversationId(), team, name, withheldRootRefs);
        audit().openedByRun(run.discussionId(), team.spaceId(), entry.storageRef());
        return entry;
    }

    private LibraryEntry openTeam(String conversationId, TeamSpace team, String name, Set<String> withheldRootRefs) throws LibraryRefusal {
        if (withheldRootRefs == null) {
            throw new IllegalArgumentException("The withheld roots of the acting conversation are required");
        }
        LibraryEntry entry = resolveTeam(conversationId, team, name);
        if (withheldRootRefs.contains(entry.storageRef())) {
            throw refuse(Reason.WITHHELD, "This document was part of a message that was refused here, so it cannot be opened in this "
                    + "conversation.");
        }
        IAttachmentStore store = requireStore();
        try {
            // Only a reference just resolved under the team's own owner key is granted,
            // and the store refuses one that has left the team since.
            store.grantAccessIfOwnedBy(entry.storageRef(), conversationId, team.ownerKey());
        } catch (AttachmentNotFoundException e) {
            throw teamNotFound();
        } catch (AttachmentStoreException | RuntimeException e) {
            LOGGER.warnf("Opening a team library document in conversation '%s' failed: %s", sanitize(conversationId),
                    e.getClass().getSimpleName());
            throw refuse(Reason.UNAVAILABLE, "The document could not be opened right now.");
        }
        try {
            store.touchAccess(entry.storageRef());
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not record the opening of a team library document: %s", e.getClass().getSimpleName());
        }
        return entry;
    }

    /**
     * Puts a file of the acting conversation into {@code team}'s library. The store
     * moves the root and its lineage under the team's owner key (the team's quota
     * counts, not the user's), records the caller as the contributor and — when a
     * mandatory approval confirmed the add — who approved it and for whom; the
     * conversation keeps a grant. No memory card is written: discovery is the team
     * listing, and a card follows a user's own first open.
     *
     * @param approval
     *            how the user's confirmation was given: the mandatory approval's
     *            attribution on the tool path ({@code USER} or
     *            {@code ADMIN_ON_BEHALF}, never {@code null} there); {@code null}
     *            on the REST path, where the user's own request is the confirmation
     * @param surface
     *            the surface, for the audit record
     */
    public LibraryEntry saveToTeam(Caller caller, TeamSpace team, String rootRef, Set<String> withheldRootRefs, String title,
                                   String fileName, MandatoryApprovalAttribution approval, Surface surface)
            throws LibraryRefusal {
        return addToTeam(caller, team, rootRef, withheldRootRefs, title, fileName, approval, surface, false).entry();
    }

    /**
     * A document of a team's library.
     *
     * @param before
     *            whether the user had added it earlier, so that this call did not
     */
    public record TeamAdd(LibraryEntry entry, boolean before) {
    }

    /**
     * As {@link #saveToTeam}, but a document this user added to the library already
     * is the result too ({@link #addedToTeamBy}), whoever was first: an add made at
     * the same moment counts, a document removed again does not.
     */
    public TeamAdd saveToTeamOrFind(Caller caller, TeamSpace team, String rootRef, Set<String> withheldRootRefs, String title,
                                    String fileName, MandatoryApprovalAttribution approval, Surface surface)
            throws LibraryRefusal {
        return addToTeam(caller, team, rootRef, withheldRootRefs, title, fileName, approval, surface, true);
    }

    private TeamAdd addToTeam(Caller caller, TeamSpace team, String rootRef, Set<String> withheldRootRefs, String title, String fileName,
                              MandatoryApprovalAttribution approval, Surface surface, boolean orFind)
            throws LibraryRefusal {
        requireTeam(team);
        if (withheldRootRefs == null) {
            throw new IllegalArgumentException("The withheld roots of the acting conversation are required");
        }
        if (rootRef == null || rootRef.isBlank()) {
            throw notFound();
        }
        if (withheldRootRefs.contains(rootRef)) {
            throw refuse(Reason.WITHHELD, "This file was part of a message that was refused, so it cannot be added to a team library.");
        }
        IAttachmentStore store = requireStore();
        requireNoA2aPeer(caller.conversationId(),
                "This conversation was started or continued by an A2A peer: its files cannot be saved to a library.");
        requireRead(rootRef, caller);
        String cleanTitle = sanitizeTitle(title);
        boolean fromFileName = cleanTitle.isEmpty();
        if (fromFileName) {
            cleanTitle = sanitizeTitle(fileName);
        }
        if (cleanTitle.isEmpty()) {
            cleanTitle = QualifiedName.FALLBACK_SLUG;
        }
        String slugSource = fromFileName ? EXTENSION.matcher(cleanTitle).replaceFirst("") : cleanTitle;
        String approvedBy = approval == null ? null : approval.approvedBy();
        String onBehalfOf = approval == null ? null : approval.onBehalfOf();
        noteTeam(team);
        LibraryEntry saved;
        try {
            LibraryMeta meta = new LibraryMeta(cleanTitle, QualifiedName.slugOf(slugSource), null, null, approvedBy, onBehalfOf);
            saved = store.promote(rootRef, caller.conversationId(), new OwnerRef(OwnerScope.TEAM, team.ownerKey(), caller.user().userId()),
                    meta);
        } catch (AttachmentNotFoundException e) {
            throw notFound();
        } catch (AttachmentAccessDeniedException e) {
            Optional<LibraryEntry> before = orFind ? addedToTeamBy(caller, team, rootRef) : Optional.empty();
            if (before.isPresent()) {
                return new TeamAdd(before.get(), true);
            }
            throw refuse(Reason.NOT_OWNED, "Only a file uploaded to this conversation can be added, and only once: this one belongs to "
                    + "another conversation or is in a library already.");
        } catch (AttachmentQuotaExceededException e) {
            throw refuse(Reason.LIBRARY_FULL, e.getMessage());
        } catch (AttachmentStoreException | RuntimeException e) {
            LOGGER.warnf("Adding a file of conversation '%s' to a team library failed: %s", sanitize(caller.conversationId()),
                    e.getClass().getSimpleName());
            throw refuse(Reason.UNAVAILABLE, "The file could not be added to the team library right now.");
        }
        TeamLibrarySettingsService register = teamSettings();
        if (register != null) {
            register.restartGrace(team);
        }
        meterRegistry.counter(METER_DOCUMENTS, "scope", "team").increment();
        audit().added(caller.user().userId(), surface, team.spaceId(), saved.storageRef(), approval);
        return new TeamAdd(saved, false);
    }

    /**
     * The document {@code rootRef} is in {@code team}'s library, when this caller's
     * user added it and it is not removed: an add to repeat is then already done.
     * Empty also when that cannot be read.
     */
    public Optional<LibraryEntry> addedToTeamBy(Caller caller, TeamSpace team, String rootRef) {
        requireTeam(team);
        try {
            return requireStore().getLibraryEntry(team.ownerKey(), rootRef)
                    .filter(e -> e.scope() == OwnerScope.TEAM && !e.removed() && e.contributedBy() != null
                            && e.contributedBy().equals(caller.user().userId()));
        } catch (LibraryRefusal | RuntimeException e) {
            LOGGER.debugf("Could not read a team document: %s", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private static void requireTeam(TeamSpace team) {
        if (team == null) {
            throw new IllegalArgumentException("A team library operation needs its team");
        }
    }

    private LibraryRefusal teamNotFound() {
        return refuse(Reason.NOT_FOUND, "No document of that name is in the team's library. Call listLibraryDocuments to see what is "
                + "there.");
    }

    /**
     * Every document of the caller's library this agent sees, not removed — read
     * page by page until a page comes back empty (the store may clamp a page below
     * {@link #PAGE}), at most {@link #MAX_SCANNED}.
     */
    private Scan scan(Caller caller) throws LibraryRefusal {
        return scan(caller.user().ownerKey(), caller.agentId(), caller.conversationId());
    }

    /**
     * As {@link #scan(Caller)}, for the library under {@code ownerKey}: a team's
     * with {@code agentId} {@code null} (team documents are scoped to no agent).
     */
    private Scan scan(String ownerKey, String agentId, String conversationId) throws LibraryRefusal {
        IAttachmentStore store = requireStore();
        Map<String, LibraryEntry> unique = new LinkedHashMap<>();
        int offset = 0;
        try {
            while (offset < MAX_SCANNED) {
                List<LibraryEntry> page = store.listByOwner(ownerKey, agentId, false, offset,
                        Math.min(PAGE, MAX_SCANNED - offset));
                if (page == null || page.isEmpty()) {
                    return new Scan(List.copyOf(unique.values()), false);
                }
                for (LibraryEntry entry : page) {
                    if (entry != null && entry.storageRef() != null && !entry.removed()) {
                        unique.putIfAbsent(entry.storageRef(), entry);
                    }
                }
                offset += page.size();
            }
        } catch (RuntimeException e) {
            LOGGER.warnf("Listing a library failed in conversation '%s': %s", sanitize(conversationId),
                    e.getClass().getSimpleName());
            throw refuse(Reason.UNAVAILABLE, "The document library could not be read right now.");
        }
        return new Scan(List.copyOf(unique.values()), true);
    }

    private static boolean contains(String haystack, String foldedNeedle) {
        return haystack != null && UnicodeText.folded(haystack).contains(foldedNeedle);
    }

    /**
     * A title as it is kept: control, format and unassigned characters dropped (no
     * line breaks, no bidirectional overrides), whitespace collapsed, at most
     * {@link LibraryMeta#MAX_TITLE_CHARS} characters; empty when nothing is left.
     */
    public static String sanitizeTitle(String raw) {
        if (raw == null) {
            return "";
        }
        String s = CONTROL.matcher(WHITESPACE.matcher(raw).replaceAll(" ")).replaceAll("").strip();
        s = WHITESPACE.matcher(s).replaceAll(" ");
        if (s.length() > LibraryMeta.MAX_TITLE_CHARS) {
            int end = LibraryMeta.MAX_TITLE_CHARS;
            if (Character.isHighSurrogate(s.charAt(end - 1))) {
                end--;
            }
            s = s.substring(0, end).strip();
        }
        return s;
    }
}
