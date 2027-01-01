/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.utils.StringUtilities;
import ai.labs.eddi.engine.attachments.ConversationListing;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.SelectorText;
import ai.labs.eddi.engine.attachments.StoredFileProblem;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.Caller;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.LibraryRefusal;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.Reason;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.Scope;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.AttachmentListings;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor.WithheldFiles;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import ai.labs.eddi.utils.UnicodeText;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import jakarta.enterprise.inject.Vetoed;

import java.util.function.BooleanSupplier;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * {@code saveToLibrary}: puts a file of this conversation into the user's
 * personal document library, where it outlives the conversation.
 * <p>
 * Assembled by {@code LibraryToolsProvider} next to {@link LibraryTools} only
 * when the task's {@code library.promote} is {@code TOOL} and at least one
 * scope is offered. The agent saves on the user's behalf without asking (Q2),
 * so the result tells it to <b>say so</b> to the user.
 * <p>
 * The model names a file of the conversation's own {@link ConversationListing}
 * — never a reference. A file of a turn an input guardrail refused is not in
 * the listing and is refused again by {@link DocumentLibraryService#save}
 * (I3b). The title is the model's {@code title} argument or the file name, and
 * never the document's own title (I11).
 *
 * @since 6.8.0
 */
@Vetoed
public class LibrarySaveTool {

    private final IConversationMemory memory;
    private final IAttachmentStore store;
    private final DocumentLibraryService library;
    private final Caller caller;
    private final Set<Scope> offeredScopes;
    private final TurnCounter changes;
    private final int maxChangesPerTurn;
    private final boolean memoryCard;
    private final String origin;
    private final Integer retentionDays;
    private BooleanSupplier sharedDiscussion = () -> false;

    /**
     * Asked on every call: whether somebody other than the conversation's user
     * reads what this turn produces; see {@link LibraryTools#refuseWhen}.
     */
    public LibrarySaveTool refuseWhen(BooleanSupplier sharedDiscussion) {
        this.sharedDiscussion = sharedDiscussion != null ? sharedDiscussion : () -> false;
        return this;
    }

    /**
     * @param offeredScopes
     *            the scopes the agent may save under, never empty
     *            ({@link DocumentLibraryService#offeredScopes})
     * @param changes
     *            the turn's save + remove count, shared with
     *            {@code removeFromLibrary} ({@link LibraryTools#KEY_CHANGES})
     */
    public LibrarySaveTool(IConversationMemory memory, IAttachmentStore store, DocumentLibraryService library, Caller caller,
            Set<Scope> offeredScopes, TurnCounter changes, int maxChangesPerTurn) {
        this(memory, store, library, caller, offeredScopes, changes, maxChangesPerTurn, true,
                memory != null ? TurnOrigin.ofConversation(memory.getOrigin(), memory.getUserId()) : null);
    }

    /**
     * @param memoryCard
     *            the agent's {@code library.memoryCard}: whether a saved document
     *            gets a memory card
     * @param origin
     *            the origin taint of the conversation
     *            ({@code TurnOrigin#ofConversation}, computed on the turn's thread
     *            when the tools are assembled), which the memory card carries;
     *            {@code null} when no mail started it
     */
    public LibrarySaveTool(IConversationMemory memory, IAttachmentStore store, DocumentLibraryService library, Caller caller,
            Set<Scope> offeredScopes, TurnCounter changes, int maxChangesPerTurn, boolean memoryCard, String origin) {
        this(memory, store, library, caller, offeredScopes, changes, maxChangesPerTurn, memoryCard, origin, null);
    }

    /**
     * @param retentionDays
     *            the retention a saved document gets
     *            ({@code DocumentSettings#libraryRetentionFor} of the agent's
     *            {@code library.retentionDays}); {@code null} for the deployment's
     */
    public LibrarySaveTool(IConversationMemory memory, IAttachmentStore store, DocumentLibraryService library, Caller caller,
            Set<Scope> offeredScopes, TurnCounter changes, int maxChangesPerTurn, boolean memoryCard, String origin, Integer retentionDays) {
        this.retentionDays = retentionDays;
        this.memoryCard = memoryCard;
        this.origin = origin == null || origin.isBlank() ? null : origin;
        this.memory = Objects.requireNonNull(memory, "memory");
        this.store = Objects.requireNonNull(store, "store");
        this.library = Objects.requireNonNull(library, "library");
        this.caller = Objects.requireNonNull(caller, "caller");
        if (offeredScopes == null || offeredScopes.isEmpty()) {
            throw new IllegalArgumentException("saveToLibrary needs a scope to save under");
        }
        this.offeredScopes = Set.copyOf(offeredScopes);
        this.changes = changes != null ? changes : TurnCounter.local();
        this.maxChangesPerTurn = maxChangesPerTurn;
    }

    @Tool("Saves a file of this conversation to the user's personal document library, so that it is available in later "
            + "conversations. The file is moved into the library, not copied. Tell the user that you saved it and under which name.")
    public String saveToLibrary(@P("File name from listAttachments") String file,
                                @P(value = "'self' (only this agent sees it) or 'global' (all of the user's agents); empty for the "
                                        + "default",
                                   required = false) String scope,
                                @P(value = "Title to save it under; empty to use the file name", required = false) String title) {
        if (sharedDiscussion.getAsBoolean()) {
            return LibraryTools.SHARED_DISCUSSION_REFUSAL;
        }
        Scope chosen = defaultScope();
        if (scope != null && !scope.isBlank()) {
            Optional<Scope> parsed = Scope.parse(scope);
            if (parsed.isEmpty() || !offeredScopes.contains(parsed.get())) {
                return library.refuse(Reason.SCOPE_NOT_OFFERED, "'" + LibraryTools.echo(scope) + "' is not a scope this agent can save "
                        + "under. Use " + offeredText() + ", or leave it empty.").getMessage();
            }
            chosen = parsed.get();
        }
        if (changes.get() >= maxChangesPerTurn) {
            return library.refuse(Reason.TURN_LIMIT, "Not saved: at most " + maxChangesPerTurn
                    + " library changes (saves and removals) can be made per turn.").getMessage();
        }
        changes.increment();

        WithheldFiles withheldFiles = AttachmentContextExtractor.withheldFiles(memory, store);
        if (withheldFiles.unresolved()) {
            // The root of a refused view is unknown, so no file is known to be clear of
            // it: none is moved.
            return library.refuse(Reason.UNAVAILABLE, "Not saved: whether this file may be saved could not be checked just now. Try again.")
                    .getMessage();
        }
        Set<String> withheld = withheldFiles.refs();
        ConversationListing listing = AttachmentListings.current(memory, store, withheld);
        Lookup lookup = lookup(library, file, listing, "Not saved");
        if (lookup.refusal() != null) {
            return lookup.refusal();
        }
        ConversationListing.Entry root = lookup.root();
        LibraryEntry saved;
        try {
            saved = library.save(caller, root.rootRef(), withheld, chosen, title, root.displayName(), memoryCard, origin, retentionDays);
        } catch (LibraryRefusal e) {
            return "Not saved: " + e.getMessage();
        }
        return "Saved '" + root.displayName() + "' to the user's library as " + DocumentLibraryService.nameOf(saved).format() + " (\""
                + saved.title() + "\"), "
                + (DocumentLibraryService.scopeOf(saved) == Scope.SELF ? "for this agent only" : "for all of the user's agents")
                + ". It stays a file of this conversation and is now kept beyond it: in a later conversation, open it with "
                + "openLibraryDocument(\"" + DocumentLibraryService.nameOf(saved).format()
                + "\"). Tell the user that you saved it to their library.";
    }

    private Scope defaultScope() {
        return offeredScopes.contains(Scope.SELF) ? Scope.SELF : Scope.GLOBAL;
    }

    private String offeredText() {
        return offeredScopes.stream().sorted().map(s -> "'" + s.wire() + "'").collect(Collectors.joining(" or "));
    }

    /** A file the model named: its root entry, or a refusal for the model. */
    public record Lookup(ConversationListing.Entry root, String refusal) {
    }

    /**
     * The file {@code file} names in the listing: an exact display name, then a
     * unique case-insensitive one, then a number of the listing's numbering (a text
     * that names one file and numbers another picks neither). A part or a recorded
     * view names its root file. Anything else is "not found" — the same answer
     * whether the file exists elsewhere or nowhere.
     */
    public static Lookup lookup(DocumentLibraryService library, String file, ConversationListing listing, String refusedPrefix) {
        String name = SelectorText.parse(file, listing.displayNames()).name();
        Optional<ConversationListing.Entry> entry = Optional.empty();
        if (!name.isEmpty()) {
            List<ConversationListing.Entry> exact = listing.entries().stream().filter(e -> e.displayName().equals(name)).toList();
            if (exact.isEmpty()) {
                exact = listing.entries().stream().filter(e -> UnicodeText.equalsIgnoreCase(e.displayName(), name)).toList();
            }
            Optional<String> clash = listing.nameNumberClash(name,
                    exact.stream().map(ConversationListing.Entry::rootRef).collect(Collectors.toSet()));
            if (clash.isPresent()) {
                return new Lookup(null, refusedPrefix + ": " + clash.get());
            }
            if (exact.stream().map(ConversationListing.Entry::rootRef).distinct().count() > 1) {
                List<Integer> numbers = listing.numbersOf(exact);
                return new Lookup(null, refusedPrefix + ": '" + LibraryTools.echo(file) + "' is ambiguous; " + exact.size()
                        + " files have this name. "
                        + (numbers.isEmpty()
                                ? "Call listAttachments and name one by its number."
                                : "Name one by its number (" + numbers.stream().map(String::valueOf).collect(Collectors.joining(", ")) + ")."));
            }
            if (!exact.isEmpty()) {
                entry = Optional.of(exact.get(0));
            } else {
                ConversationListing.Numbered numbered = listing.byNumber(name).orElse(null);
                if (numbered != null && numbered.entry() == null && !listing.incomplete()) {
                    if (library != null) {
                        library.countRefusal(Reason.NOT_FOUND);
                    }
                    return new Lookup(null, refusedPrefix + ": " + numbered.gone());
                }
                entry = Optional.ofNullable(numbered).map(ConversationListing.Numbered::entry);
            }
        }
        Optional<ConversationListing.Entry> root = entry
                .flatMap(found -> found.derived() ? listing.entryForRoot(found.rootRef()) : Optional.of(found));
        if (root.isEmpty() && listing.incomplete()) {
            if (library != null) {
                library.countRefusal(Reason.UNAVAILABLE);
            }
            return new Lookup(null, refusedPrefix + ": " + StringUtilities.endSentence(StoredFileProblem.UNREACHABLE.sentence()));
        }
        if (root.isEmpty()) {
            if (library != null) {
                library.countRefusal(Reason.NOT_FOUND);
            }
            return new Lookup(null, refusedPrefix + ": no file named '" + LibraryTools.echo(file) + "' was found in this conversation. "
                    + "Call listAttachments to see what is available.");
        }
        return new Lookup(root.get(), null);
    }
}
