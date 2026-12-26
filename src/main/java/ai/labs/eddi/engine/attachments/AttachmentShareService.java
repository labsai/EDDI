/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.attachments;

import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.SelectorException;
import ai.labs.eddi.utils.LogSanitizer;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The one rule for handing a file from one conversation to another — used by
 * every agent-to-agent path (delegation, group tasks, nested groups, handoff,
 * A2A, MCP).
 * <p>
 * <strong>Names in, capabilities never.</strong> A model picks entries of its
 * own conversation's {@link ConversationListing}; it never supplies a
 * {@code storageRef}, a source conversation or a target conversation. The
 * source is the conversation the calling tool is bound to and the target one
 * the caller created, both decided by server code. {@link #share} therefore
 * accepts a selector only when it is an entry of the listing it is given, and
 * re-checks with {@link #mayRead} that the source can still read the file, so a
 * stale or hand-built listing cannot widen access.
 * <p>
 * A <strong>part</strong> of a file ({@code report.pdf#u3},
 * {@code report.pdf#p4-9}, or a part recorded on the conversation's steps) is
 * shared as a selector whose {@code pages} are authoritative: a unit label is
 * resolved to pages under the policy's split by
 * {@link DocumentStructureService#resolve} before the grant, so the receiver
 * gets the sender's pages whatever its own split. The grant is on the
 * <em>root</em>, so a receiver of a part may read the whole file through
 * {@code readAttachment}; the selector limits what is sent, not what may be
 * read.
 * <p>
 * Each share grants the target read access to the file's <em>root</em> — access
 * to a stored view is decided on its root — counts
 * {@code eddi.attachment.shared{path}} and writes one audit entry to the
 * <em>source</em> conversation's ledger. A refusal counts
 * {@code eddi.attachment.share.refused{reason}} and uses up no slot of either
 * cap. Without an attachment store every method refuses; none throws.
 *
 * @since 6.7.0
 */
@ApplicationScoped
public class AttachmentShareService {

    private static final Logger LOGGER = Logger.getLogger(AttachmentShareService.class);

    /** Counter of shared files, tagged {@code path} ({@link ShareReason#tag()}). */
    public static final String SHARED_METER = "eddi.attachment.shared";
    /**
     * Counter of refused requests, tagged {@code reason} ({@link Refusal#tag()}).
     */
    public static final String REFUSED_METER = "eddi.attachment.share.refused";

    /** The longest requested name a refusal echoes back. */
    public static final int MAX_ECHO_CHARS = 200;

    /** The requested name of a refusal for a file the source cannot name. */
    public static final String UNKNOWN_FILE = "(unknown file)";

    /** {@code taskId} of a share's audit entry. */
    public static final String AUDIT_TASK_ID = "attachment.share";
    /** {@code taskType} of a share's audit entry. */
    public static final String AUDIT_TASK_TYPE = "attachments";

    /**
     * Why a request was refused: the metric tag and the text the model reads. The
     * text never says whether a file it cannot name exists elsewhere.
     */
    public enum Refusal {
        NOT_FOUND("not found"), AMBIGUOUS("ambiguous"), PART("parts of this file cannot be shared; share the whole file"), PART_INVALID(
                "this part of the file cannot be shared"), MIME_TYPE(
                        "this kind of file may not be shared"), DEPTH("files cannot be passed on any further from here"), FILES_PER_SHARE(
                                "too many files for one share"), SHARES_PER_TURN("too many files shared this turn"), TARGET(
                                        "files can only be shared with a conversation started for it"), UNREACHABLE(
                                                StoredFileProblem.UNREACHABLE.sentence()), GRANT_FAILED(
                                                        "the file could not be shared"), UNAVAILABLE("file sharing is not available");

        private final String text;

        Refusal(String text) {
            this.text = text;
        }

        /** The model-facing text. */
        public String text() {
            return text;
        }

        /** The metric tag value. */
        public String tag() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private final Instance<IAttachmentStore> storeInstance;
    private final IAttachmentStore directStore;
    private final MeterRegistry meterRegistry;
    private final AuditLedgerService auditLedger;
    private final Instance<DocumentStructureService> structureInstance;
    private final DocumentStructureService directStructure;

    @Inject
    public AttachmentShareService(Instance<IAttachmentStore> attachmentStore, MeterRegistry meterRegistry,
            AuditLedgerService auditLedger, Instance<DocumentStructureService> structureService) {
        this.storeInstance = attachmentStore;
        this.directStore = null;
        this.meterRegistry = meterRegistry;
        this.auditLedger = auditLedger;
        this.structureInstance = structureService;
        this.directStructure = null;
    }

    /** Without document structure: every part of a file is refused. */
    public AttachmentShareService(Instance<IAttachmentStore> attachmentStore, MeterRegistry meterRegistry,
            AuditLedgerService auditLedger) {
        this(attachmentStore, meterRegistry, auditLedger, (Instance<DocumentStructureService>) null);
    }

    /**
     * Direct construction, for code that holds a store but no CDI context (the
     * group attachment binder's two-argument constructor) and for tests.
     *
     * @param attachmentStore
     *            the store, or {@code null} — every method then refuses
     * @param meterRegistry
     *            the registry, or {@code null} for no metrics
     * @param auditLedger
     *            the ledger, or {@code null} for no audit entries
     */
    public AttachmentShareService(IAttachmentStore attachmentStore, MeterRegistry meterRegistry, AuditLedgerService auditLedger) {
        this(attachmentStore, meterRegistry, auditLedger, (DocumentStructureService) null);
    }

    /**
     * Direct construction with document structure, so parts of a file can be
     * shared.
     *
     * @param structureService
     *            resolves parts; {@code null} refuses every part
     */
    public AttachmentShareService(IAttachmentStore attachmentStore, MeterRegistry meterRegistry, AuditLedgerService auditLedger,
            DocumentStructureService structureService) {
        this.storeInstance = null;
        this.directStore = attachmentStore;
        this.meterRegistry = meterRegistry;
        this.auditLedger = auditLedger;
        this.structureInstance = null;
        this.directStructure = structureService;
    }

    private DocumentStructureService structure() {
        if (structureInstance != null) {
            return structureInstance.isResolvable() ? structureInstance.get() : null;
        }
        return directStructure;
    }

    private IAttachmentStore store() {
        if (storeInstance != null) {
            return storeInstance.isResolvable() ? storeInstance.get() : null;
        }
        return directStore;
    }

    /**
     * The capability rule: can {@code conversationId} read {@code storageRef}, as
     * its owner or a grantee? Decided by the store's own owner-or-grant check.
     *
     * @return {@code false} for a blank argument, an absent store, an unknown blob,
     *         a denied read or a store failure
     */
    public boolean mayRead(String storageRef, String conversationId) {
        return whyNotReadable(storageRef, conversationId) == null;
    }

    /**
     * {@link #mayRead} with the reason for a {@code false}, for a caller's log
     * line: {@code null} when the conversation may read the blob, else a short
     * reason — {@code "no store"}, {@code "no reference"}, {@code "no source
     * conversation"}, or the simple class name of the store's refusal (e.g.
     * {@code AttachmentAccessDeniedException}). Never the store's message, which
     * may echo the reference.
     */
    public String whyNotReadable(String storageRef, String conversationId) {
        IAttachmentStore store = store();
        if (store == null) {
            return "no store";
        }
        if (storageRef == null || storageRef.isBlank()) {
            return "no reference";
        }
        if (conversationId == null || conversationId.isBlank()) {
            return "no source conversation";
        }
        try {
            return store.getMetadata(storageRef, conversationId) != null ? null : "no metadata";
        } catch (Exception e) {
            LOGGER.debugf("Conversation '%s' may not read an attachment: %s", LogSanitizer.sanitize(conversationId),
                    LogSanitizer.sanitize(e.getMessage()));
            return e.getClass().getSimpleName();
        }
    }

    /**
     * {@link #mayRead} for a share: {@code null} when the conversation may read the
     * blob; a store that does not answer is not a file that is missing.
     */
    private static Refusal refusalToRead(IAttachmentStore store, String storageRef, String conversationId) {
        try {
            return store.getMetadata(storageRef, conversationId) != null ? null : Refusal.NOT_FOUND;
        } catch (Exception e) {
            LOGGER.debugf("Conversation '%s' may not share an attachment: %s", LogSanitizer.sanitize(conversationId),
                    LogSanitizer.sanitize(e.getMessage()));
            return StoredFileProblem.of(e).filter(StoredFileProblem.UNREACHABLE::equals).isPresent() ? Refusal.UNREACHABLE : Refusal.NOT_FOUND;
        }
    }

    /**
     * Resolves what a model wrote to entries of {@code listing}: an exact display
     * name first, then a number of the listing's numbering. A name that matches
     * several entries is refused with their numbers, a number whose entry is gone
     * is refused, and so is a text that names one file and numbers another
     * ({@link ConversationListing#nameNumberClash}). A name with a part suffix
     * ({@code #u3}, {@code #p4-9}) on a listed file resolves to an entry for that
     * part — its unit is turned into pages only when it is shared ({@link #share},
     * under the policy's split) — or is refused when this service has no document
     * structure. Anything else is "not found" — the same text whether the file
     * exists somewhere else or nowhere, so the answer is no oracle; a listing the
     * store did not answer for completely says that instead.
     */
    public Resolution resolveNames(ConversationListing listing, List<String> names) {
        ConversationListing list = listing != null ? listing : ConversationListing.empty();
        List<ConversationListing.Entry> resolved = new ArrayList<>();
        List<ShareResult.Refused> refused = new ArrayList<>();
        if (names == null) {
            return new Resolution(resolved, refused);
        }
        List<String> displayNames = list.displayNames();
        for (String raw : names) {
            SelectorText.Parsed parsed = SelectorText.parse(raw, displayNames);
            String requested = echo(raw);
            if (parsed.hasPart() && structure() == null) {
                refuse(refused, requested, Refusal.PART);
                continue;
            }
            List<Integer> matches = new ArrayList<>();
            for (int i = 0; i < displayNames.size(); i++) {
                // A part is only of a root: a recorded part or view has no parts.
                if (!parsed.name().isEmpty() && displayNames.get(i).equals(parsed.name())
                        && !(parsed.hasPart() && list.entries().get(i).derived())) {
                    matches.add(i);
                }
            }
            Optional<String> clash = list.nameNumberClash(parsed.name(),
                    matches.stream().map(i -> list.entries().get(i).rootRef()).collect(Collectors.toSet()));
            if (clash.isPresent()) {
                countRefusal(Refusal.AMBIGUOUS);
                refused.add(new ShareResult.Refused(requested, "ambiguous: " + clash.get()));
                continue;
            }
            if (matches.size() > 1) {
                // A number is only an alias when no file is itself named that: a bare
                // "2" is then unclear, so it is never offered.
                // Each number with the type and size listAttachments also shows: the
                // model sees no numbered list, so this is how it tells which is which.
                List<ConversationListing.Entry> named = matches.stream().map(list.entries()::get).toList();
                String choice;
                if (list.numbersOf(named).isEmpty()) {
                    choice = "; call listAttachments and name one by its number";
                } else {
                    String candidates = named.stream().filter(e -> !displayNames.contains(String.valueOf(list.numberOf(e))))
                            .map(e -> list.numberOf(e) + ": " + e.mimeType() + ", " + e.sizeBytes() + " bytes").collect(Collectors.joining("; "));
                    choice = candidates.isEmpty() ? "; rename one of them to tell them apart" : "; name one by its number (" + candidates + ")";
                }
                countRefusal(Refusal.AMBIGUOUS);
                refused.add(new ShareResult.Refused(requested, "ambiguous: " + matches.size() + " files have this name" + choice));
                continue;
            }
            ConversationListing.Entry entry;
            if (!matches.isEmpty()) {
                entry = list.entries().get(matches.get(0));
            } else {
                ConversationListing.Numbered numbered = list.byNumber(parsed.name()).orElse(null);
                if (list.incomplete() && (numbered == null || numbered.entry() == null)) {
                    // Not listed is not gone while the store does not answer.
                    refuse(refused, requested, Refusal.UNREACHABLE);
                    continue;
                }
                if (numbered == null) {
                    refuse(refused, requested, Refusal.NOT_FOUND);
                    continue;
                }
                if (numbered.entry() == null) {
                    countRefusal(Refusal.NOT_FOUND);
                    refused.add(new ShareResult.Refused(requested, numbered.gone()));
                    continue;
                }
                entry = numbered.entry();
            }
            if (parsed.hasPart()) {
                if (entry.derived()) {
                    refuse(refused, requested, Refusal.NOT_FOUND);
                    continue;
                }
                AttachmentSelector part = new AttachmentSelector(entry.rootRef(), parsed.pages(), parsed.unit(), null);
                entry = new ConversationListing.Entry(ConversationListing.partName(entry.displayName(), part), part, entry.mimeType(),
                        entry.sizeBytes(), false, entry.rootRef());
            }
            if (!resolved.contains(entry)) {
                resolved.add(entry);
            }
        }
        return new Resolution(resolved, refused);
    }

    /**
     * What the model wrote, as echoed back in a refusal: stripped and cut to
     * {@value #MAX_ECHO_CHARS} characters, so a long or injected name cannot
     * inflate the tool result.
     */
    static String echo(String raw) {
        String s = raw == null ? "" : raw.strip();
        if (s.length() <= MAX_ECHO_CHARS) {
            return s;
        }
        // Never cut between the halves of a surrogate pair (an emoji, say).
        int end = Character.isHighSurrogate(s.charAt(MAX_ECHO_CHARS - 1)) ? MAX_ECHO_CHARS - 1 : MAX_ECHO_CHARS;
        return s.substring(0, end) + "…";
    }

    /**
     * Shares files of the source conversation with the target conversation.
     * <p>
     * Source and target are derived by the <strong>caller</strong> (server code),
     * never by a model. The listing must have been built for the source
     * conversation. Per selector, in order: it must be an entry of {@code listing}
     * or a part of a listed root, not withheld by the source, and its root readable
     * by the source ({@link #mayRead} — so a stale listing widens nothing); a part
     * must resolve ({@link DocumentStructureService#resolve} under
     * {@link SharePolicy#split()}: given pages are checked and kept, a unit becomes
     * pages); of an allowed MIME type; the source must be below {@code maxDepth};
     * the call below {@code maxFilesPerShare}; the turn below
     * {@code maxSharesPerTurn}. Then the root is granted to the target, the share
     * is counted against both caps, metered and audited. A selector repeated in the
     * same call is shared once.
     * <p>
     * There is deliberately no overload without {@code parties}: the user id on the
     * audit entry is what lets the ledger pseudonymise it when the user is erased,
     * so every caller has to say who it is (or pass {@link ShareParties#UNKNOWN} on
     * purpose).
     *
     * @param sourceConversationId
     *            the conversation the calling tool is bound to
     * @param listing
     *            the source conversation's listing
     * @param selectors
     *            what to share — each must be an entry of {@code listing}
     * @param targetConversationId
     *            a conversation the caller created for this purpose
     * @param reason
     *            the path the share takes
     * @param policy
     *            the limits
     * @param parties
     *            who the share is between, for the audit entry; {@code null} is
     *            read as {@link ShareParties#UNKNOWN}
     */
    public ShareResult share(String sourceConversationId, ConversationListing listing, List<AttachmentSelector> selectors,
                             String targetConversationId, ShareReason reason, SharePolicy policy, ShareParties parties) {
        return share(sourceConversationId, listing, selectors, targetConversationId, reason, policy, parties, List.of());
    }

    /**
     * {@link #share(String, ConversationListing, List, String, ShareReason, SharePolicy, ShareParties)}
     * for the second attempt of one call, whose first target was granted files and
     * then did not take them. A grant cannot be withdrawn, so without this the
     * first attempt could use up the allowance the second one needs.
     *
     * @param grantedBefore
     *            storage references of the files the same call has already granted,
     *            one entry per grant. Each entry lets that file be granted once
     *            more although {@code maxSharesPerTurn} is reached. Every other
     *            check applies, and the grant is counted like any other
     */
    public ShareResult share(String sourceConversationId, ConversationListing listing, List<AttachmentSelector> selectors,
                             String targetConversationId, ShareReason reason, SharePolicy policy, ShareParties parties,
                             List<String> grantedBefore) {
        return run(sourceConversationId, listing, selectors, targetConversationId, reason, policy, parties, true, grantedBefore);
    }

    /**
     * Every check of {@link #share}, for a target that does not exist yet: the
     * files that would be shared (each with its part resolved to pages) and the
     * ones refused, with the same texts. Nothing is granted, counted, metered or
     * audited — the caller hands the vetted references to the code that creates the
     * target and grants them, then reports what arrived through
     * {@link #recordDelivered}. The per-turn cap counts this call's vetted files
     * too, so a call never vets more than the turn has left.
     * <p>
     * For {@code delegate_to_group}: the group conversation is created, and its
     * files granted, inside the discussion start
     * ({@code GroupAttachmentBinder#materializeAttachments}, which checks again
     * that the source can read each reference).
     *
     * @param reason
     *            the path the files are about to take
     */
    public ShareResult vet(String sourceConversationId, ConversationListing listing, List<AttachmentSelector> selectors,
                           ShareReason reason, SharePolicy policy) {
        return run(sourceConversationId, listing, selectors, null, reason, policy, ShareParties.UNKNOWN, false, List.of());
    }

    /**
     * Counts, meters and audits files that {@link #vet} admitted and the target's
     * own code has since granted to {@code targetConversationId} — the half of
     * {@link #share} that follows the grant.
     *
     * @param delivered
     *            the vetted files that reached the target
     */
    public void recordDelivered(String sourceConversationId, String targetConversationId, ShareReason reason,
                                List<ShareResult.Shared> delivered, SharePolicy policy, ShareParties parties) {
        if (delivered == null || reason == null) {
            return;
        }
        for (ShareResult.Shared s : delivered) {
            if (s == null || s.selector() == null) {
                continue;
            }
            if (policy != null) {
                policy.sharesThisTurn().increment();
            }
            if (meterRegistry != null) {
                meterRegistry.counter(SHARED_METER, "path", reason.tag()).increment();
            }
            audit(sourceConversationId, targetConversationId, reason,
                    new ConversationListing.Entry(s.fileName(), s.selector(), s.mimeType(), s.sizeBytes(), false, s.selector().storageRef()),
                    parties != null ? parties : ShareParties.UNKNOWN);
        }
    }

    private ShareResult run(String sourceConversationId, ConversationListing listing, List<AttachmentSelector> selectors,
                            String targetConversationId, ShareReason reason, SharePolicy policy, ShareParties parties, boolean grant,
                            List<String> grantedBefore) {
        List<ShareResult.Shared> shared = new ArrayList<>();
        List<ShareResult.Refused> refused = new ArrayList<>();
        if (selectors == null || selectors.isEmpty()) {
            return new ShareResult(shared, refused);
        }
        ConversationListing list = listing != null ? listing : ConversationListing.empty();
        IAttachmentStore store = store();
        Refusal callRefusal = null;
        if (store == null || reason == null || policy == null) {
            callRefusal = Refusal.UNAVAILABLE;
        } else if (isBlank(sourceConversationId)
                || grant && (isBlank(targetConversationId) || sourceConversationId.equals(targetConversationId))) {
            callRefusal = Refusal.TARGET;
        } else if (!sourceConversationId.equals(list.conversationId())) {
            // A listing built for another conversation (or the empty one) holds
            // nothing this source may name, and not its withheld set either.
            callRefusal = Refusal.NOT_FOUND;
        }
        int sharedByThisCall = 0;
        int partsTried = 0;
        List<String> regrantable = new ArrayList<>(grantedBefore);
        Set<AttachmentSelector> seen = new HashSet<>();
        for (AttachmentSelector selector : selectors) {
            if (selector != null && !seen.add(selector)) {
                // The same file asked for twice in one call: answered once.
                continue;
            }
            if (callRefusal != null) {
                // Nothing in this call is shared, so no file is looked up: no store
                // reads, and no name of a file the source might not be able to read.
                refuse(refused, UNKNOWN_FILE, callRefusal);
                continue;
            }
            if (selector == null) {
                refuse(refused, UNKNOWN_FILE, Refusal.NOT_FOUND);
                continue;
            }
            // A recorded part or view is an entry of its own; any other selector must be
            // of a listed root.
            Optional<ConversationListing.Entry> listed = list.entryFor(selector).or(() -> list.entryForRoot(selector.storageRef()));
            // A file the listing does not hold has no name the model may see.
            String name = listed.map(ConversationListing.Entry::displayName).orElse(UNKNOWN_FILE);
            if (listed.isEmpty()) {
                refuse(refused, name, Refusal.NOT_FOUND);
                continue;
            }
            // Withheld roots are never shared (I3b), even from a listing built by hand
            // that lists one.
            if (list.isWithheld(listed.get().rootRef())) {
                refuse(refused, UNKNOWN_FILE, Refusal.NOT_FOUND);
                continue;
            }
            // A stale listing cannot widen access, and a file the source cannot read
            // keeps its name to itself.
            Refusal unread = refusalToRead(store, listed.get().rootRef(), sourceConversationId);
            if (unread != null) {
                refuse(refused, UNKNOWN_FILE, unread);
                continue;
            }
            ConversationListing.Entry e = listed.get();
            AttachmentSelector effective = e.selector();
            // The checks that need no document come first: a part is resolved — which
            // may load and parse the whole file — only when it could still be shared,
            // and no more parts are tried than one call may share
            if (policy.currentDepth() >= policy.maxDepth()) {
                refuse(refused, name, Refusal.DEPTH);
                continue;
            }
            if (sharedByThisCall >= policy.maxFilesPerShare()
                    || (!selector.isWholeFile() && partsTried >= policy.maxFilesPerShare())) {
                refuse(refused, name, Refusal.FILES_PER_SHARE);
                continue;
            }
            // Check now, count after the grant: safe because the tool calls of a turn
            // run one at a time (TurnCounter), so nothing races the slot in between.
            // A vetting call counts nothing yet, so its own admitted files count here.
            if (policy.sharesThisTurn().get() + (grant ? 0 : sharedByThisCall) >= policy.maxSharesPerTurn()
                    && !regrantable.contains(e.selector().storageRef())) {
                refuse(refused, name, Refusal.SHARES_PER_TURN);
                continue;
            }
            if (!selector.isWholeFile()) {
                if (!allowsMimeTypes(policy, list, e)) {
                    refuse(refused, name, Refusal.MIME_TYPE);
                    continue;
                }
                partsTried++;
                DocumentStructureService structure = structure();
                if (structure == null) {
                    refuse(refused, name, Refusal.PART);
                    continue;
                }
                try {
                    // The one place a unit becomes pages; given pages are kept as sent.
                    effective = structure.resolve(e.rootRef(), sourceConversationId, selector.unit(), selector.pages(), selector.split(),
                            policy.split(), policy.time());
                } catch (SelectorException ex) {
                    countRefusal(Refusal.PART_INVALID);
                    refused.add(new ShareResult.Refused(name, ex.getMessage()));
                    continue;
                } catch (RuntimeException ex) {
                    // A store or extractor fault refuses this file only: the files already
                    // shared by this call are still reported and audited.
                    LOGGER.warnf("Could not resolve a part of an attachment of conversation '%s': %s",
                            LogSanitizer.sanitize(sourceConversationId), ex.getClass().getSimpleName());
                    refuse(refused, name, Refusal.PART_INVALID);
                    continue;
                }
                if (effective == null || effective.isWholeFile()) {
                    // A part never widens to the whole file (a selector carrying only a split
                    // hash, say).
                    refuse(refused, name, Refusal.PART_INVALID);
                    continue;
                }
                if (!e.derived() || !effective.equals(e.selector())) {
                    ConversationListing.Entry root = list.entryForRoot(e.rootRef()).orElse(e);
                    e = new ConversationListing.Entry(ConversationListing.partName(root.displayName(), effective), effective,
                            root.mimeType(), root.sizeBytes(), e.derived(), e.rootRef());
                }
            }
            if (!allowsMimeTypes(policy, list, e)) {
                refuse(refused, name, Refusal.MIME_TYPE);
                continue;
            }
            if (!grant) {
                // Vetted only: the target's own code grants it and recordDelivered counts it.
                sharedByThisCall++;
                shared.add(new ShareResult.Shared(effective, e.displayName(), e.mimeType(), e.sizeBytes()));
                continue;
            }
            String root = e.rootRef();
            try {
                store.grantAccess(root, targetConversationId);
            } catch (Exception ex) {
                LOGGER.warnf("Could not grant conversation '%s' an attachment of conversation '%s': %s",
                        LogSanitizer.sanitize(targetConversationId), LogSanitizer.sanitize(sourceConversationId),
                        LogSanitizer.sanitize(ex.getMessage()));
                refuse(refused, name, Refusal.GRANT_FAILED);
                continue;
            }
            sharedByThisCall++;
            policy.sharesThisTurn().increment();
            // Used up by any grant of the file, also one the allowance still covered.
            regrantable.remove(effective.storageRef());
            shared.add(new ShareResult.Shared(effective, e.displayName(), e.mimeType(), e.sizeBytes()));
            if (meterRegistry != null) {
                meterRegistry.counter(SHARED_METER, "path", reason.tag()).increment();
            }
            audit(sourceConversationId, targetConversationId, reason, e, parties != null ? parties : ShareParties.UNKNOWN);
        }
        return new ShareResult(shared, refused);
    }

    /**
     * Whether the policy allows the entry's MIME type and its root's: the grant is
     * on the root, so a view recorded as text cannot carry a PDF the policy
     * refuses.
     */
    private static boolean allowsMimeTypes(SharePolicy policy, ConversationListing list, ConversationListing.Entry e) {
        String rootMime = list.entryForRoot(e.rootRef()).map(ConversationListing.Entry::mimeType).orElse(e.mimeType());
        return policy.allowsMimeType(e.mimeType()) && policy.allowsMimeType(rootMime);
    }

    private void refuse(List<ShareResult.Refused> refused, String name, Refusal refusal) {
        countRefusal(refusal);
        refused.add(new ShareResult.Refused(name, refusal.text()));
    }

    private void countRefusal(Refusal refusal) {
        if (meterRegistry != null) {
            meterRegistry.counter(REFUSED_METER, "reason", refusal.tag()).increment();
        }
    }

    /**
     * One entry in the source conversation's ledger. It records the target
     * conversation (and agent, when known), the reason and the file's MIME type and
     * size — no bytes, no file name and no storage reference. Never throws into the
     * share path.
     */
    private void audit(String sourceConversationId, String targetConversationId, ShareReason reason,
                       ConversationListing.Entry entry, ShareParties parties) {
        if (auditLedger == null || !auditLedger.isEnabled()) {
            return;
        }
        try {
            Map<String, Object> output = new LinkedHashMap<>();
            // No storageRef: it is a capability, and audit entries are returned to
            // their owner (read_audit_trail). The target conversation identifies the
            // share; its grants identify the file.
            output.put("reason", reason.name());
            output.put("targetConversationId", targetConversationId);
            if (parties.targetAgentId() != null) {
                output.put("targetAgentId", parties.targetAgentId());
            }
            if (entry.mimeType() != null) {
                output.put("mimeType", entry.mimeType());
            }
            output.put("sizeBytes", entry.sizeBytes());
            if (!entry.selector().isWholeFile()) {
                output.putAll(entry.selector().toMetadata());
            }
            auditLedger.submit(new AuditEntry(UUID.randomUUID().toString(), sourceConversationId, parties.sourceAgentId(),
                    parties.sourceAgentVersion(), parties.userId(), parties.environment(), -1, AUDIT_TASK_ID, AUDIT_TASK_TYPE, -1,
                    0L, Map.of(), output, null, null, List.of(), 0.0, Instant.now(), null, null));
        } catch (RuntimeException ex) {
            LOGGER.warnf("Failed to audit an attachment share of conversation '%s': %s", LogSanitizer.sanitize(sourceConversationId),
                    LogSanitizer.sanitize(ex.getMessage()));
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
