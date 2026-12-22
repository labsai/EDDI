/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentAccessDeniedException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentNotFoundException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentQuotaExceededException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.LibraryMeta;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.documents.library.LibraryIdentity.LibraryUser;
import ai.labs.eddi.engine.security.TurnOrigin;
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
 * Meters: {@value #METER_DOCUMENTS}{@code {scope}} counts documents put into
 * libraries, {@value #METER_REFUSED}{@code {reason}} the refusals. Tags are the
 * enum names only.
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

    /** Tests: the memory card writer, or {@code null} for none. */
    private DocumentCardWriter directCardWriter;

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

    // ------------------------------------------------------------------ list

    /**
     * The caller's documents this agent sees, most recently opened first, filtered
     * by {@code query} (a case-insensitive part of the title, name or file name)
     * and {@code scope}; at most {@code maxShown} of them.
     */
    public Listing list(Caller caller, String query, Scope scopeOrNull, int maxShown) throws LibraryRefusal {
        requireNoA2aPeer(caller.conversationId(), NO_LIBRARY_FOR_PEERS);
        String q = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);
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
        List<LibraryEntry> visible = scan(caller).entries();
        if (QualifiedName.isQualified(text)) {
            Optional<QualifiedName> parsed = QualifiedName.parse(text);
            if (parsed.isPresent() && parsed.get().kind() == QualifiedName.Kind.TEAM) {
                throw refuse(Reason.NOT_FOUND, "Team libraries are not available in this version.");
            }
            String slug = parsed.map(QualifiedName::slug).orElse(null);
            for (LibraryEntry entry : visible) {
                if (entry.slug().equals(slug)) {
                    return entry;
                }
            }
            throw notFound();
        }
        for (EntryMatch matcher : List.<EntryMatch>of(e -> e.slug().equalsIgnoreCase(text), e -> text.equalsIgnoreCase(e.title()),
                e -> text.equalsIgnoreCase(e.filename()))) {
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
        throw notFound();
    }

    @FunctionalInterface
    private interface EntryMatch {
        boolean matches(LibraryEntry entry);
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
            // Only a reference just resolved under the caller's own owner key is granted.
            store.grantAccess(entry.storageRef(), caller.conversationId());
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

    /**
     * Every document of the caller's library this agent sees, not removed — read
     * page by page until a page comes back empty (the store may clamp a page below
     * {@link #PAGE}), at most {@link #MAX_SCANNED}.
     */
    private Scan scan(Caller caller) throws LibraryRefusal {
        IAttachmentStore store = requireStore();
        Map<String, LibraryEntry> unique = new LinkedHashMap<>();
        int offset = 0;
        try {
            while (offset < MAX_SCANNED) {
                List<LibraryEntry> page = store.listByOwner(caller.user().ownerKey(), caller.agentId(), false, offset,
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
            LOGGER.warnf("Listing a library failed in conversation '%s': %s", sanitize(caller.conversationId()),
                    e.getClass().getSimpleName());
            throw refuse(Reason.UNAVAILABLE, "The document library could not be read right now.");
        }
        return new Scan(List.copyOf(unique.values()), true);
    }

    private static boolean contains(String haystack, String lowerNeedle) {
        return haystack != null && haystack.toLowerCase(Locale.ROOT).contains(lowerNeedle);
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
