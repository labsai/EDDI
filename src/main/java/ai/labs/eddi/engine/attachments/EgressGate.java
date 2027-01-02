/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.attachments;

import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.hitl.tools.ApprovedCallScope;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalAttribution;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovals;
import ai.labs.eddi.engine.hitl.tools.TaskToolApprovalsResolver;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor.WithheldFiles;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.security.ResolutionPrincipal;
import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.utils.UnicodeText;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * <em>The</em> one place that decides whether files of a conversation may leave
 * the deployment, and the only place that hands out their bytes for it.
 * <p>
 * Every outbound file of an egress path (today: A2A skill tools; later
 * {@code httpcalls} {@code attachmentBody}) is a {@link ClearedFile}, and a
 * {@link ClearedFile} can only be made here — its constructor is not public. A
 * path that wants to send a file therefore cannot do it without passing
 * {@link #clear}.
 * <p>
 * {@link #clear} lets a call through only when <strong>all</strong> of these
 * hold, and otherwise sends nothing at all (one refused file refuses the call:
 * an approver approved the call with every file it names):
 * <ol>
 * <li><b>Designer opt-in</b> — the path's own switch (an A2A peer's
 * {@code files.allow}).</li>
 * <li><b>Approval configured</b> — tool HITL is on and the agent's
 * <em>effective</em> tool-approval config
 * ({@link TaskToolApprovalsResolver#resolve}) has an active gate
 * ({@link MandatoryApprovals#hasActiveGate}): somebody is named who can
 * approve.</li>
 * <li><b>Approved</b> — the call is executing as the approved execution of a
 * mandatorily gated call ({@link ApprovedCallScope#attribution()}). The path's
 * {@code MandatoryApprovalRule} is what pauses the call; this is the
 * execution-side line, so a call that reached the executor any other way still
 * sends nothing.</li>
 * <li>Per file: named by its <b>exact display name</b> in the conversation's
 * {@link ConversationListing} (not by listing number: the listing can change
 * between the pause and the approval, and an approver who saw {@code "2"}
 * approved nothing definite); <b>a whole file</b> — a root or a stored view of
 * one — never a page range (no slice builder in this release, and a part is
 * never widened to its whole file); its root <b>not withheld</b> (when the
 * store cannot say which files are, every file is refused); readable by the
 * conversation; and its root's <b>owner</b> one whose files this conversation
 * may send — the conversation itself, the conversation's own verified user (a
 * file another conversation of the same user owns, or the user's library), or a
 * team whose {@link TeamExternalShare#allowsExternalShare} says so. A file
 * another user owns — a grant from a group with a HUMAN member, say — never
 * leaves.</li>
 * <li>The path's <b>MIME allow-list</b>, <b>file count</b> and <b>byte cap</b>
 * (all files of the call together).</li>
 * </ol>
 * Owner and withholding are evaluated on the <b>root</b>: a stored image or
 * slice of a team document is a team document.
 * <p>
 * {@link #recordSent} writes the egress into the conversation's audit ledger,
 * with who approved it — never a file name, a storage reference or a byte.
 * <p>
 * <b>Residual risk (I12):</b> this gate and the approval cover <em>file
 * arguments</em>. An agent that can read a document can still send its
 * <em>text</em> through any outbound tool it holds; that is governed by which
 * tools the designer gives it and by the ordinary tool approvals.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class EgressGate {

    private static final Logger LOGGER = Logger.getLogger(EgressGate.class);

    /** The audit ledger's task id of an egress entry. */
    public static final String AUDIT_TASK_ID = "attachment.egress";
    /** The audit ledger's task type of an egress entry. */
    public static final String AUDIT_TASK_TYPE = "attachments";

    /**
     * Why a call or a file was refused: the text the model reads. It never says
     * whether a file the conversation cannot name exists elsewhere.
     */
    public enum Refusal {
        NOT_ALLOWED("this tool may not send files"), NO_APPROVAL_GATE(
                "sending files needs a human approval, and this agent has no tool-approval gate to ask one"), NOT_APPROVED(
                        "sending files needs a human approval, and this call was not approved"), NOT_FOUND(
                                "not found; name a file exactly as it is listed"), AMBIGUOUS(
                                        "ambiguous: several files have this name; rename one of them to tell them apart"), PART(
                                                "a part of a file cannot be sent; send the whole file"), DAMAGED(
                                                        StoredFileProblem.DAMAGED.sentence()), UNREACHABLE(
                                                                StoredFileProblem.UNREACHABLE.sentence()), OTHER_OWNER(
                                                                        "this file belongs to someone else and may not leave this deployment"), TEAM(
                                                                                "this file belongs to a team that does not allow sending its files out of this deployment"), MIME_TYPE(
                                                                                        "this kind of file may not be sent to this agent"), TOO_MANY(
                                                                                                "too many files for one call"), TOO_LARGE(
                                                                                                        "the files of this call are larger than this agent accepts"), TOO_LARGE_TO_LOAD(
                                                                                                                "this file is too large to be sent from here"), UNAVAILABLE(
                                                                                                                        "sending files is not available"), WITHHELD_UNKNOWN(
                                                                                                                                "whether this file may be sent could not be checked just now; try again");

        private final String text;

        Refusal(String text) {
            this.text = text;
        }

        /** The model-facing text. */
        public String text() {
            return text;
        }
    }

    /**
     * What one egress path allows, as its designer and operator configured it.
     *
     * @param designerOptIn
     *            the path's own switch, e.g. an A2A peer's {@code files.allow}
     * @param allowedMimeTypes
     *            lower-case media types; empty allows every type the store accepted
     * @param maxFiles
     *            most files one call may carry
     * @param maxBytes
     *            most bytes one call may carry, all files together
     */
    public record Policy(boolean designerOptIn, Set<String> allowedMimeTypes, int maxFiles, long maxBytes) {

        public Policy {
            allowedMimeTypes = allowedMimeTypes == null ? Set.of() : normalized(allowedMimeTypes);
        }

        boolean allowsMimeType(String mimeType) {
            return allowedMimeTypes.isEmpty()
                    || mimeType != null && allowedMimeTypes.contains(mimeType.strip().toLowerCase(Locale.ROOT));
        }

        private static Set<String> normalized(Set<String> types) {
            Set<String> out = new HashSet<>();
            for (String t : types) {
                if (t != null && !t.isBlank()) {
                    out.add(t.strip().toLowerCase(Locale.ROOT));
                }
            }
            return Set.copyOf(out);
        }
    }

    /**
     * One file cleared to leave the deployment. Only {@link EgressGate} makes
     * these. The bytes are the stored blob's own, handed over without a copy: the
     * holder must not change them.
     */
    public static final class ClearedFile {
        private final String displayName;
        private final String mimeType;
        private final byte[] bytes;
        private final AttachmentSelector selector;

        ClearedFile(String displayName, String mimeType, byte[] bytes, AttachmentSelector selector) {
            this.displayName = displayName;
            this.mimeType = mimeType;
            this.bytes = bytes;
            this.selector = selector;
        }

        /**
         * The file's name as the conversation lists it — never a storage reference.
         */
        public String displayName() {
            return displayName;
        }

        /** The store-validated media type. */
        public String mimeType() {
            return mimeType;
        }

        /** The file's bytes. */
        public byte[] bytes() {
            return bytes;
        }

        /** The size in bytes. */
        public long sizeBytes() {
            return bytes.length;
        }

        AttachmentSelector selector() {
            return selector;
        }
    }

    /**
     * The answer to one call: either every named file cleared, or none and the
     * reasons.
     *
     * @param files
     *            the cleared files, in the order named; empty when anything was
     *            refused
     * @param refused
     *            what was refused and why, in text the model may read
     */
    public record Outcome(List<ClearedFile> files, List<ShareResult.Refused> refused) {

        public Outcome {
            files = files == null ? List.of() : List.copyOf(files);
            refused = refused == null ? List.of() : List.copyOf(refused);
        }

        /** Whether the call may send its files. */
        public boolean cleared() {
            return refused.isEmpty() && !files.isEmpty();
        }

        /**
         * The refusals as one line the model can read, e.g.
         * {@code "report.pdf: not found; a.png: too many files for one call"}.
         */
        public String refusalText() {
            StringBuilder text = new StringBuilder();
            for (ShareResult.Refused r : refused) {
                if (!text.isEmpty()) {
                    text.append("; ");
                }
                text.append(r.requestedName()).append(": ").append(r.reason());
            }
            return text.toString();
        }
    }

    private final Instance<IAttachmentStore> storeInstance;
    private final IAttachmentStore directStore;
    private final Instance<TeamExternalShare> teamInstance;
    private final TeamExternalShare directTeam;
    private final AuditLedgerService auditLedger;
    private final boolean toolHitlEnabled;

    @Inject
    public EgressGate(Instance<IAttachmentStore> attachmentStore, Instance<TeamExternalShare> teamExternalShare,
            AuditLedgerService auditLedger,
            @ConfigProperty(name = "eddi.hitl.tool.enabled", defaultValue = "true") boolean toolHitlEnabled) {
        this.storeInstance = attachmentStore;
        this.directStore = null;
        this.teamInstance = teamExternalShare;
        this.directTeam = null;
        this.auditLedger = auditLedger;
        this.toolHitlEnabled = toolHitlEnabled;
    }

    /**
     * Direct construction, for tests and code without a CDI context.
     *
     * @param attachmentStore
     *            the store, or {@code null} — every call is then refused
     * @param teamExternalShare
     *            the team setting, or {@code null} — every team file is then
     *            refused
     * @param auditLedger
     *            the ledger, or {@code null} for no audit entries
     */
    public EgressGate(IAttachmentStore attachmentStore, TeamExternalShare teamExternalShare, AuditLedgerService auditLedger,
            boolean toolHitlEnabled) {
        this.storeInstance = null;
        this.directStore = attachmentStore;
        this.teamInstance = null;
        this.directTeam = teamExternalShare;
        this.auditLedger = auditLedger;
        this.toolHitlEnabled = toolHitlEnabled;
    }

    private IAttachmentStore store() {
        if (storeInstance != null) {
            return storeInstance.isResolvable() ? storeInstance.get() : null;
        }
        return directStore;
    }

    private TeamExternalShare team() {
        if (teamInstance != null) {
            return teamInstance.isResolvable() ? teamInstance.get() : null;
        }
        return directTeam;
    }

    /**
     * Whether files may be offered to a model at all on this turn: tool HITL is on
     * and the effective tool-approval config — the agent-level block combined with
     * {@code taskLevel} exactly as the tool loop combines them — has an active
     * gate. Memory only; no store read. A path offers its file argument only when
     * this holds (design Q5: otherwise the argument does not exist).
     */
    public boolean approvalConfigured(IConversationMemory memory, ToolApprovalsConfig taskLevel) {
        if (!toolHitlEnabled || memory == null) {
            return false;
        }
        return MandatoryApprovals.hasActiveGate(TaskToolApprovalsResolver.resolve(memory.getAgentToolApprovalsConfig(), taskLevel));
    }

    /**
     * Decides one call. Reads the store only when the call-level checks pass, and
     * loads bytes only when every named file is cleared.
     *
     * @param memory
     *            the calling conversation's memory — its listing, withheld files
     *            and user; never a model-supplied conversation
     * @param taskLevel
     *            the task's own {@code toolApprovals}, for
     *            {@link #approvalConfigured}
     * @param names
     *            what the model wrote; blank entries are ignored
     * @param policy
     *            the path's limits
     */
    public Outcome clear(IConversationMemory memory, ToolApprovalsConfig taskLevel, List<String> names, Policy policy) {
        List<String> requested = names == null ? List.of() : names.stream().filter(n -> n != null && !n.isBlank()).toList();
        if (requested.isEmpty()) {
            return new Outcome(List.of(), List.of());
        }
        Refusal callRefusal = null;
        IAttachmentStore store = store();
        if (memory == null || store == null || policy == null || memory.getConversationId() == null) {
            callRefusal = Refusal.UNAVAILABLE;
        } else if (!policy.designerOptIn()) {
            callRefusal = Refusal.NOT_ALLOWED;
        } else if (!approvalConfigured(memory, taskLevel)) {
            callRefusal = Refusal.NO_APPROVAL_GATE;
        } else if (ApprovedCallScope.attribution().isEmpty()) {
            callRefusal = Refusal.NOT_APPROVED;
        }
        if (callRefusal != null) {
            return refuseAll(requested, callRefusal);
        }

        WithheldFiles withheld = AttachmentContextExtractor.withheldFiles(memory, store);
        if (withheld.unresolved()) {
            // The root of a refused view is unknown, so no file is known to be clear of
            // it: nothing leaves.
            return refuseAll(requested, Refusal.WITHHELD_UNKNOWN);
        }
        String conversationId = memory.getConversationId();
        ConversationListing listing = listing(memory, store, withheld);
        List<String> displayNames = listing.displayNames();

        List<ShareResult.Refused> refused = new ArrayList<>();
        List<ConversationListing.Entry> entries = new ArrayList<>();
        long totalBytes = 0;
        for (String raw : requested) {
            String name = echo(raw);
            List<ConversationListing.Entry> matches = named(listing, displayNames, raw);
            if (matches.isEmpty()) {
                boolean part = SelectorText.parse(raw, displayNames).hasPart();
                refused.add(
                        new ShareResult.Refused(name, (listing.incomplete() ? Refusal.UNREACHABLE : part ? Refusal.PART : Refusal.NOT_FOUND).text()));
                continue;
            }
            if (matches.size() > 1) {
                refused.add(new ShareResult.Refused(name, Refusal.AMBIGUOUS.text()));
                continue;
            }
            ConversationListing.Entry entry = matches.get(0);
            if (entries.contains(entry)) {
                continue; // the same file named twice is sent once
            }
            Refusal refusal = check(store, memory, listing, entry, policy);
            if (refusal == null && entries.size() >= policy.maxFiles()) {
                refusal = Refusal.TOO_MANY;
            }
            if (refusal == null) {
                totalBytes += Math.max(0, entry.sizeBytes());
                if (totalBytes > policy.maxBytes()) {
                    refusal = Refusal.TOO_LARGE;
                }
            }
            if (refusal != null) {
                refused.add(new ShareResult.Refused(entry.displayName(), refusal.text()));
                continue;
            }
            entries.add(entry);
        }
        if (!refused.isEmpty()) {
            return new Outcome(List.of(), refused);
        }

        List<ClearedFile> files = new ArrayList<>(entries.size());
        long loadedBytes = 0;
        for (ConversationListing.Entry entry : entries) {
            byte[] bytes;
            try {
                bytes = store.load(entry.selector().storageRef(), conversationId);
            } catch (Exception e) {
                LOGGER.warnf("Could not load an attachment of conversation '%s' for egress: %s", LogSanitizer.sanitize(conversationId),
                        e.getClass().getSimpleName());
                return new Outcome(List.of(), List.of(new ShareResult.Refused(entry.displayName(), notHandedOut(e).text())));
            }
            if (bytes == null) {
                return new Outcome(List.of(), List.of(new ShareResult.Refused(entry.displayName(), Refusal.NOT_FOUND.text())));
            }
            loadedBytes += bytes.length;
            // Re-checked on the bytes themselves: the listed size is metadata.
            if (loadedBytes > policy.maxBytes()) {
                return new Outcome(List.of(), List.of(new ShareResult.Refused(entry.displayName(), Refusal.TOO_LARGE.text())));
            }
            files.add(new ClearedFile(entry.displayName(), entry.mimeType(), bytes, entry.selector()));
        }
        return new Outcome(files, List.of());
    }

    private static ConversationListing listing(IConversationMemory memory, IAttachmentStore store, WithheldFiles withheld) {
        return ConversationListing.of(memory.getConversationId(), store, withheld.refs(), AttachmentContextExtractor.recordedDerived(memory));
    }

    /** The files of the conversation that go by the name the model wrote. */
    private static List<ConversationListing.Entry> named(ConversationListing listing, List<String> displayNames, String raw) {
        String wanted = UnicodeText.asKnown(displayNames, raw.strip());
        List<ConversationListing.Entry> matches = listing.entries().stream().filter(e -> e.displayName().equals(wanted)).toList();
        if (matches.isEmpty()) {
            // A part named as it was spelled before 6.8.0 (p.7–7 for p.7).
            String current = UnicodeText.asKnown(displayNames, SelectorText.currentSpelling(wanted));
            matches = listing.entries().stream().filter(e -> e.displayName().equals(current)).toList();
        }
        return matches;
    }

    /**
     * Which stored file each of {@code names} stands for now, found as
     * {@link #clear} finds it: its storage reference, or an empty string when the
     * name is not exactly one file, or nobody can tell. An upload gets a reference
     * no other file has had, so this is what an approval can be held to; a name is
     * not. For a fingerprint only: never shown, logged or sent. Never throws.
     */
    public List<String> filesNamed(IConversationMemory memory, List<String> names) {
        List<String> requested = names == null ? List.of() : names.stream().filter(n -> n != null && !n.isBlank()).toList();
        List<String> unknown = requested.stream().map(n -> "").toList();
        if (requested.isEmpty() || memory == null || memory.getConversationId() == null) {
            return unknown;
        }
        try {
            IAttachmentStore store = store();
            WithheldFiles withheld = store == null ? null : AttachmentContextExtractor.withheldFiles(memory, store);
            if (withheld == null || withheld.unresolved()) {
                return unknown;
            }
            ConversationListing listing = listing(memory, store, withheld);
            List<String> displayNames = listing.displayNames();
            return requested.stream().map(raw -> named(listing, displayNames, raw))
                    .map(matches -> matches.size() == 1 ? matches.getFirst().selector().storageRef() : "").toList();
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not look up the files of a call in conversation '%s': %s", LogSanitizer.sanitize(memory.getConversationId()),
                    e.getClass().getSimpleName());
            return unknown;
        }
    }

    /**
     * Whether the files of {@code outcome}, whose bytes are already loaded, are
     * exactly the files in {@code references} ({@link #filesNamed}). A name that
     * stood for no single file matches nothing.
     */
    public static boolean holdsExactly(Outcome outcome, List<String> references) {
        Set<String> loaded = outcome.files().stream().map(f -> f.selector().storageRef()).collect(Collectors.toSet());
        return !loaded.isEmpty() && loaded.equals(Set.copyOf(references));
    }

    /**
     * Why the store did not hand out a listed file: lost bytes and a store that
     * does not answer are named, and so is a file above the memory guard (the store
     * says that only to who may read it); anything else is "not found" (absent and
     * not readable alike).
     */
    private static Refusal notHandedOut(Exception e) {
        if (e instanceof IAttachmentStore.AttachmentTooLargeForMemoryException) {
            return Refusal.TOO_LARGE_TO_LOAD;
        }
        return StoredFileProblem.of(e).map(problem -> problem == StoredFileProblem.DAMAGED ? Refusal.DAMAGED : Refusal.UNREACHABLE)
                .orElse(Refusal.NOT_FOUND);
    }

    /**
     * The per-file rule; {@code null} when the file may leave.
     */
    private Refusal check(IAttachmentStore store, IConversationMemory memory, ConversationListing listing, ConversationListing.Entry entry,
                          Policy policy) {
        String conversationId = memory.getConversationId();
        AttachmentSelector selector = entry.selector();
        // A root or a stored view of one; never a page range of a root.
        if (!selector.isWholeFile()) {
            return Refusal.PART;
        }
        String root = entry.rootRef();
        if (listing.isWithheld(root) || listing.isWithheld(selector.storageRef())) {
            return Refusal.NOT_FOUND;
        }
        OwnerRef owner;
        try {
            // Re-asked of the store: a stale listing cannot widen access. Both calls
            // fail the same way for "absent" and "not readable", so neither is an
            // oracle.
            if (store.getMetadata(selector.storageRef(), conversationId) == null) {
                return Refusal.NOT_FOUND;
            }
            String storedRoot = store.rootOf(selector.storageRef(), conversationId);
            if (storedRoot == null || listing.isWithheld(storedRoot)) {
                return Refusal.NOT_FOUND;
            }
            owner = store.ownerOf(storedRoot, conversationId);
        } catch (Exception e) {
            return notHandedOut(e);
        }
        // A user id counts as "the same user" only when somebody authenticated it (I2):
        // a self-asserted id must not reach files another conversation owns.
        String verifiedUserId = memory.getResolutionProvenance() == ResolutionPrincipal.Provenance.VERIFIED ? memory.getUserId() : null;
        Refusal ownerRefusal = ownerRule(owner, conversationId, verifiedUserId);
        if (ownerRefusal != null) {
            return ownerRefusal;
        }
        if (!policy.allowsMimeType(entry.mimeType())) {
            return Refusal.MIME_TYPE;
        }
        return null;
    }

    /**
     * Whose files may leave from this conversation. Evaluated on the root owner.
     */
    Refusal ownerRule(OwnerRef owner, String conversationId, String userId) {
        if (owner == null || owner.scope() == null) {
            return Refusal.OTHER_OWNER;
        }
        boolean sameUser = userId != null && !userId.isBlank() && userId.equals(owner.ownerUserId());
        return switch (owner.scope()) {
            case CONVERSATION -> conversationId.equals(owner.ownerKey()) || sameUser ? null : Refusal.OTHER_OWNER;
            case USER -> sameUser ? null : Refusal.OTHER_OWNER;
            case TEAM -> {
                TeamExternalShare team = team();
                boolean allowed;
                try {
                    allowed = team != null && owner.ownerKey() != null && team.allowsExternalShare(owner.ownerKey());
                } catch (RuntimeException e) {
                    LOGGER.warnf("The external-share setting of a team could not be read (%s); its file is refused",
                            e.getClass().getSimpleName());
                    allowed = false;
                }
                yield allowed ? null : Refusal.TEAM;
            }
        };
    }

    /**
     * Writes one egress into the calling conversation's ledger: the destination,
     * each file's media type and size (and page range, never present today), and
     * who approved the call. No file name, storage reference or byte. Never throws.
     *
     * @param path
     *            the egress path, e.g. {@code "a2a"}
     * @param destination
     *            where the files went, as configured by the designer (an A2A peer's
     *            URL without query or fragment)
     */
    public void recordSent(IConversationMemory memory, Outcome outcome, String path, String destination) {
        if (auditLedger == null || !auditLedger.isEnabled() || memory == null || outcome == null || outcome.files().isEmpty()) {
            return;
        }
        try {
            Map<String, Object> output = new LinkedHashMap<>();
            output.put("path", path);
            output.put("destination", destination);
            List<Map<String, Object>> files = new ArrayList<>();
            for (ClearedFile file : outcome.files()) {
                Map<String, Object> row = new LinkedHashMap<>();
                if (file.mimeType() != null) {
                    row.put("mimeType", file.mimeType());
                }
                row.put("sizeBytes", file.sizeBytes());
                if (file.selector() != null && !file.selector().isWholeFile()) {
                    row.putAll(file.selector().toMetadata());
                }
                files.add(row);
            }
            output.put("files", files);
            ApprovedCallScope.attribution().ifPresent(a -> putAttribution(output, a));
            auditLedger.submit(new AuditEntry(UUID.randomUUID().toString(), memory.getConversationId(), memory.getAgentId(),
                    memory.getAgentVersion(), memory.getUserId(), null, -1, AUDIT_TASK_ID, AUDIT_TASK_TYPE, -1, 0L, Map.of(), output,
                    null, null, List.of(), 0.0, Instant.now(), null, null));
        } catch (RuntimeException e) {
            LOGGER.warnf("Failed to audit a file egress of conversation '%s': %s", LogSanitizer.sanitize(memory.getConversationId()),
                    e.getClass().getSimpleName());
        }
    }

    private static void putAttribution(Map<String, Object> output, MandatoryApprovalAttribution attribution) {
        if (attribution.approvedBy() != null) {
            output.put("approvedBy", attribution.approvedBy());
        }
        if (attribution.onBehalfOf() != null) {
            output.put("onBehalfOf", attribution.onBehalfOf());
        }
        output.put("actingAs", attribution.actingAs().name());
    }

    private static Outcome refuseAll(List<String> names, Refusal refusal) {
        return new Outcome(List.of(), names.stream().map(n -> new ShareResult.Refused(echo(n), refusal.text())).toList());
    }

    /** What the model wrote, as a refusal echoes it: stripped and bounded. */
    private static String echo(String raw) {
        return AttachmentShareService.echo(Objects.requireNonNullElse(raw, ""));
    }
}
