/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.attachments;

import ai.labs.eddi.engine.memory.model.Attachment;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * <em>The</em> set of files a conversation's model may name — defined once and
 * used by every tool that shares, reads or opens a file.
 * <p>
 * The listing is the roots {@link IAttachmentStore#listAccessible} returns for
 * the conversation (owned or granted), plus the derived selectors recorded on
 * the conversation's steps (parts a tool read, views it extracted) whose root
 * is one of those roots, minus everything whose root the conversation withholds
 * — files of a turn an input guardrail refused. "Withheld" is state of the
 * conversation's memory, not of the blob, so the caller, who holds the memory,
 * computes it (usually
 * {@code AttachmentContextExtractor.withheldFiles(memory, store)}) and passes
 * it in; when that answer is unresolved, the caller builds no listing and
 * refuses. A file that is not in the listing cannot be named, so it cannot be
 * shared: {@link AttachmentShareService#share} accepts only selectors of a
 * listing entry.
 * <p>
 * An entry's {@link Entry#displayName()} is what the model sees and writes
 * back: the file name, or {@value #UNNAMED} — never the {@code storageRef},
 * which is a capability a model must not hold. Entries are numbered from 1, so
 * a model can also name an entry by its number. The order is deterministic
 * (display name, case-insensitive, then reference), but a file granted or a
 * part recorded later shifts the positions. The numbers are therefore those of
 * the conversation's {@code numbering}, which {@code AttachmentListings} keeps
 * and only ever extends: every tool prints {@link #numberOf} and takes
 * {@link #byNumber}, never a position in {@link #entries}.
 * <p>
 * A listing records the conversation it was built for and the roots that
 * conversation withholds, so {@link AttachmentShareService#share} can refuse a
 * listing built for another conversation and a withheld root even in a listing
 * built by hand.
 *
 * @param conversationId
 *            the conversation the listing was built for; {@code null} for the
 *            empty listing, which nothing can be shared from
 * @param entries
 *            the entries, in listing order
 * @param withheldRootRefs
 *            the roots the conversation withholds; never listed, never shared
 * @param numbering
 *            the {@link Entry#key() keys} of the entries the numbers 1, 2, …
 *            stand for; {@code null} numbers {@code entries} as they are
 * @param incomplete
 *            the store did not answer for all of it: a file the conversation
 *            has may be missing here, so a name or a number that is not listed
 *            must not be called "not found" or gone
 *            ({@link StoredFileProblem#UNREACHABLE} is the answer). A number
 *            that is listed is still the same file's
 * @since 6.7.0
 */
public record ConversationListing(String conversationId, List<Entry> entries, Set<String> withheldRootRefs, List<String> numbering,
        boolean incomplete) {

    private static final Logger LOGGER = Logger.getLogger(ConversationListing.class);

    /** The display name of a file stored without a name. */
    public static final String UNNAMED = "(unnamed)";

    private static final ConversationListing EMPTY = new ConversationListing(null, List.of(), Set.of());
    private static final ConversationListing NOT_ANSWERED = new ConversationListing(null, List.of(), Set.of(), null, true);

    /** Listing order: display name (case-insensitive), then the references. */
    private static final Comparator<Entry> ORDER = Comparator
            .comparing((Entry e) -> e.displayName().toLowerCase(Locale.ROOT))
            .thenComparing(Entry::displayName)
            .thenComparing(Entry::rootRef)
            .thenComparing(e -> e.selector().storageRef())
            .thenComparing(e -> String.valueOf(e.selector().pages()));

    public ConversationListing {
        entries = entries == null ? List.of() : List.copyOf(entries);
        withheldRootRefs = withheldRootRefs == null ? Set.of() : Set.copyOf(withheldRootRefs);
        numbering = numbering == null ? entries.stream().map(Entry::key).toList() : List.copyOf(numbering);
    }

    /**
     * A listing the store answered for completely, its entries numbered as they
     * are.
     */
    public ConversationListing(String conversationId, List<Entry> entries, Set<String> withheldRootRefs) {
        this(conversationId, entries, withheldRootRefs, null, false);
    }

    /**
     * One file the conversation may name.
     *
     * @param displayName
     *            what the model sees — the file name without surrounding
     *            whitespace, or {@value #UNNAMED}
     * @param selector
     *            the file (or recorded part) this entry stands for
     * @param mimeType
     *            the store-validated MIME type
     * @param sizeBytes
     *            the size of the stored blob
     * @param derived
     *            whether this is a recorded part or view of a root rather than a
     *            root
     * @param rootRef
     *            the root blob the entry belongs to — the one access, withholding
     *            and grants are decided on; {@code null} means the selector's own
     *            reference (a root, or a part of one)
     */
    public record Entry(String displayName, AttachmentSelector selector, String mimeType, long sizeBytes, boolean derived,
            String rootRef) {

        public Entry {
            Objects.requireNonNull(displayName, "displayName");
            // A null selector fails here too, on the dereference.
            Objects.requireNonNull(selector.storageRef(), "selector.storageRef");
            if (rootRef == null || rootRef.isBlank()) {
                rootRef = selector.storageRef();
            }
        }

        /**
         * What identifies the entry in a numbering: a digest of its selector, so that a
         * kept numbering holds no storage reference, also not of a file erased since.
         */
        public String key() {
            String identity = String.join("|", derived ? "part" : "file", selector.storageRef(), String.valueOf(selector.pages()),
                    String.valueOf(selector.unit()), String.valueOf(selector.split()));
            return DerivedBlobs.sha256Hex(identity.getBytes(StandardCharsets.UTF_8));
        }

        /** An entry whose root is its selector's own reference. */
        public Entry(String displayName, AttachmentSelector selector, String mimeType, long sizeBytes, boolean derived) {
            this(displayName, selector, mimeType, sizeBytes, derived, null);
        }
    }

    /**
     * The display name of a part of a file:
     * {@code "<file> — <unit>, p.<from>–<to>"} ({@code p.<page>} for one page),
     * leaving out what the selector does not carry; the file's own name for a whole
     * file.
     */
    public static String partName(String fileName, AttachmentSelector selector) {
        String base = fileName != null && !fileName.isBlank() ? fileName.strip() : UNNAMED;
        if (selector == null || selector.isWholeFile()) {
            return base;
        }
        StringBuilder part = new StringBuilder();
        if (selector.unit() != null) {
            part.append(selector.unit());
        }
        if (selector.pages() != null) {
            if (!part.isEmpty()) {
                part.append(", ");
            }
            part.append("p.").append(pagesLabel(selector.pages()));
        }
        return part.isEmpty() ? base : base + " — " + part;
    }

    /**
     * {@code 4-9} as {@code 4–9}, and a single page ({@code 7-7}) as {@code 7}: the
     * selector always carries a range, the name says what a reader would.
     */
    private static String pagesLabel(String pages) {
        int dash = pages.indexOf('-');
        if (dash > 0 && pages.substring(0, dash).equals(pages.substring(dash + 1))) {
            return pages.substring(0, dash);
        }
        return pages.replace("-", "–");
    }

    /** A listing with no entries. */
    public static ConversationListing empty() {
        return EMPTY;
    }

    /**
     * Builds the listing of {@code conversationId}.
     * <p>
     * Never throws: no conversation id, no store or a failing store all give an
     * empty listing. One that a failing store caused is marked {@link #incomplete},
     * and so is one that lacks a recorded part because the store did not answer for
     * it.
     *
     * @param conversationId
     *            the conversation whose model names files — the tool's bound
     *            conversation, never a model-supplied id
     * @param store
     *            the attachment store, or {@code null} when none is configured
     * @param withheldRootRefs
     *            roots this conversation withholds (may be {@code null})
     * @param recordedDerived
     *            derived selectors recorded on this conversation's steps
     *            ({@code AttachmentContextExtractor.recordedDerived(memory)}); each
     *            is listed only when it is marked
     *            {@link AttachmentSelector#META_DERIVED}, the store confirms its
     *            root ({@link IAttachmentStore#rootOf}, never the recorded
     *            {@link AttachmentSelector#META_ROOT} alone), and that root is
     *            listed and not withheld. May be {@code null}
     */
    public static ConversationListing of(String conversationId, IAttachmentStore store, Set<String> withheldRootRefs,
                                         List<Attachment> recordedDerived) {
        if (conversationId == null || conversationId.isBlank() || store == null) {
            return EMPTY;
        }
        List<IAttachmentStore.Attachment> accessible;
        try {
            accessible = store.listAccessible(conversationId);
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not list the attachments of conversation '%s': %s", sanitize(conversationId),
                    sanitize(e.getMessage()));
            return NOT_ANSWERED;
        }
        if (accessible == null) {
            accessible = List.of();
        }
        Set<String> withheld = withheldRootRefs != null ? withheldRootRefs : Set.of();
        Set<String> withheldCopy = new HashSet<>();
        for (String ref : withheld) {
            if (ref != null) {
                withheldCopy.add(ref);
            }
        }
        // Keyed by storageRef: a blob both owned and granted is listed once.
        Map<String, Entry> unique = new LinkedHashMap<>();
        for (IAttachmentStore.Attachment a : accessible) {
            if (a == null || a.storageRef() == null || a.storageRef().isBlank() || withheld.contains(a.storageRef())) {
                continue;
            }
            // Stripped, because SelectorText strips what the model writes: a stored
            // "notes.txt " must be nameable as "notes.txt".
            String name = a.filename() != null && !a.filename().isBlank() ? a.filename().strip() : UNNAMED;
            unique.putIfAbsent(a.storageRef(),
                    new Entry(name, AttachmentSelector.wholeFile(a.storageRef()), a.mimeType(), a.sizeBytes(), false));
        }
        Map<String, Entry> roots = new LinkedHashMap<>(unique);
        boolean[] incomplete = {false};
        if (recordedDerived != null) {
            Set<AttachmentSelector> seen = new HashSet<>();
            for (Attachment recorded : recordedDerived) {
                Entry entry = derivedEntry(conversationId, store, recorded, roots, withheldCopy, incomplete);
                if (entry != null && seen.add(entry.selector())) {
                    unique.put("derived:" + seen.size(), entry);
                }
            }
        }
        List<Entry> ordered = new ArrayList<>(unique.values());
        ordered.sort(ORDER);
        return new ConversationListing(conversationId, ordered, withheldCopy, null, incomplete[0]);
    }

    /**
     * The entry for a recorded derived selector, or {@code null} when it is not
     * one, its root cannot be confirmed, or the root is not listed or is withheld.
     * {@code incomplete[0]} is set when that is only because the store did not
     * answer.
     */
    private static Entry derivedEntry(String conversationId, IAttachmentStore store, Attachment recorded, Map<String, Entry> roots,
                                      Set<String> withheld, boolean[] incomplete) {
        if (recorded == null || recorded.getStorageRef() == null || recorded.getStorageRef().isBlank()
                || recorded.getMetadata() == null || !"true".equals(recorded.getMetadata().get(AttachmentSelector.META_DERIVED))) {
            return null;
        }
        String ref = recorded.getStorageRef();
        String root;
        try {
            // The store decides the root; the recorded doc.root is only a hint.
            root = store.rootOf(ref, conversationId);
        } catch (Exception e) {
            incomplete[0] |= StoredFileProblem.of(e).filter(StoredFileProblem.UNREACHABLE::equals).isPresent();
            return null;
        }
        Entry rootEntry = root != null ? roots.get(root) : null;
        if (rootEntry == null || withheld.contains(root) || withheld.contains(ref)) {
            return null;
        }
        boolean view;
        try {
            // Asked of the store: a root may be recorded under another spelling of its
            // reference than the one listAccessible returns.
            view = store.getDerivation(ref, conversationId).isPresent();
        } catch (Exception e) {
            incomplete[0] |= StoredFileProblem.of(e).filter(StoredFileProblem.UNREACHABLE::equals).isPresent();
            return null;
        }
        AttachmentSelector selector = AttachmentSelector.fromAttachment(recorded);
        if (!view && selector.isWholeFile()) {
            // The root itself, already listed.
            return null;
        }
        String name;
        if (!view) {
            name = partName(rootEntry.displayName(), selector);
        } else {
            String own = recorded.getFileName() != null && !recorded.getFileName().isBlank() ? recorded.getFileName().strip() : null;
            name = own != null ? own : partName(rootEntry.displayName(), selector);
        }
        String mime = !view ? rootEntry.mimeType() : recorded.getMimeType();
        long size = !view ? rootEntry.sizeBytes() : recorded.getSizeBytes();
        return new Entry(name, selector, mime, size, true, root);
    }

    /**
     * Whether a root is withheld by the conversation this listing was built for.
     */
    public boolean isWithheld(String rootRef) {
        return rootRef != null && withheldRootRefs.contains(rootRef);
    }

    /** This listing with the numbers of {@code keys}. */
    public ConversationListing numberedAs(List<String> keys) {
        return new ConversationListing(conversationId, entries, withheldRootRefs, keys, incomplete);
    }

    /**
     * The 1-based number of an entry, or {@code null} when the numbering has none
     * for it.
     */
    public Integer numberOf(Entry entry) {
        int index = numbering.indexOf(entry.key());
        return index < 0 ? null : index + 1;
    }

    /**
     * The entries by their number, in number order; one without a number is left
     * out.
     */
    public SortedMap<Integer, Entry> numbered() {
        SortedMap<Integer, Entry> numbered = new TreeMap<>();
        for (Entry entry : entries) {
            Integer number = numberOf(entry);
            if (number != null) {
                numbered.put(number, entry);
            }
        }
        return numbered;
    }

    /**
     * What a number the model wrote stands for.
     *
     * @param number
     *            the number
     * @param entry
     *            its entry; {@code null} when that is not listed any more
     */
    public record Numbered(int number, Entry entry) {

        /** The refusal for a number whose entry is gone. */
        public String gone() {
            return "number " + number + " of the list is no longer available. Call listAttachments again and use its numbers.";
        }
    }

    /**
     * The entry a 1-based number stands for.
     *
     * @return empty when {@code text} is not a number of the numbering
     */
    public Optional<Numbered> byNumber(String text) {
        if (text == null || text.isEmpty() || text.length() > 9 || !text.chars().allMatch(Character::isDigit)) {
            return Optional.empty();
        }
        int number = Integer.parseInt(text);
        if (number < 1 || number > numbering.size()) {
            return Optional.empty();
        }
        String key = numbering.get(number - 1);
        return Optional.of(new Numbered(number, entries.stream().filter(e -> e.key().equals(key)).findFirst().orElse(null)));
    }

    /**
     * Why {@code text} picks nothing when it is both the name of a listed file and
     * the number of another one. A number is promised to keep standing for its
     * file, so a file that is later given that number as its name must not take it
     * over; the name is not overruled either, because the writer may mean that
     * file. Refused also when the number's file is gone.
     *
     * @param text
     *            what the model wrote, already matched against the file names
     * @param namedRoots
     *            the roots of the files that have that name; empty when none has
     * @return empty when only one reading exists, or both are the same file
     */
    public Optional<String> nameNumberClash(String text, Set<String> namedRoots) {
        Numbered numbered = namedRoots.isEmpty()
                ? null
                : byNumber(text).filter(n -> String.valueOf(n.number()).equals(text)).orElse(null);
        if (numbered == null || (numbered.entry() != null && namedRoots.contains(numbered.entry().rootRef()))) {
            return Optional.empty();
        }
        Entry published = numbered.entry();
        List<String> displayNames = displayNames();
        String ownNumbers = entries.stream().filter(e -> !e.derived() && namedRoots.contains(e.rootRef())).map(this::numberOf)
                .filter(n -> n != null && !displayNames.contains(String.valueOf(n))).map(String::valueOf).collect(Collectors.joining(", "));
        return Optional.of("'" + text + "' is both a file name and number " + text + " of the list, which is "
                + (published == null ? (incomplete ? "not available at the moment" : "no longer available") : "'" + published.displayName() + "'")
                + ". "
                + (ownNumbers.isEmpty()
                        ? "Ask the user to rename the file called '" + text + "'."
                        : "For the file called '" + text + "', use its number (" + ownNumbers + ").")
                + (published == null ? "" : " For the other one, use its file name."));
    }

    /**
     * The numbers of {@code candidates}, for a refusal that asks the model to pick
     * one; empty when one of them has no number, so that the model has to list
     * again rather than choose among some of them.
     */
    public List<Integer> numbersOf(List<Entry> candidates) {
        List<Integer> numbers = candidates.stream().map(this::numberOf).toList();
        return numbers.contains(null) ? List.of() : numbers;
    }

    /** The display names, in listing order (duplicates kept). */
    public List<String> displayNames() {
        return entries.stream().map(Entry::displayName).toList();
    }

    /**
     * The entry a selector stands for: one with an equal selector.
     *
     * @return the entry, or empty when the selector is not in this listing
     */
    public Optional<Entry> entryFor(AttachmentSelector selector) {
        if (selector == null) {
            return Optional.empty();
        }
        return entries.stream().filter(e -> e.selector().equals(selector)).findFirst();
    }

    /**
     * The entry of a root itself (not of a part or view of it), by its storage
     * reference.
     *
     * @return the entry, or empty when the root is not in this listing
     */
    public Optional<Entry> entryForRoot(String storageRef) {
        if (storageRef == null) {
            return Optional.empty();
        }
        return entries.stream().filter(e -> !e.derived() && storageRef.equals(e.rootRef())).findFirst();
    }

    /** Whether the listing has no entries. */
    public boolean isEmpty() {
        return entries.isEmpty();
    }
}
