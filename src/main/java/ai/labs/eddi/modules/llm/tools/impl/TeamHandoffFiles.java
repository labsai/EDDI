/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.configs.groups.model.HandoffPolicies.HandoffTarget;
import ai.labs.eddi.configs.groups.model.WorkspaceHandoffs;
import ai.labs.eddi.configs.groups.model.WorkspaceHandoffs.HandoffDocument;
import ai.labs.eddi.engine.attachments.ConversationListing;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.TeamAdd;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.Caller;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.LibraryRefusal;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.Reason;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit.Surface;
import ai.labs.eddi.engine.documents.library.team.TeamSpace;
import ai.labs.eddi.engine.hitl.tools.ApprovedCallScope;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalAttribution;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.AttachmentListings;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor.WithheldFiles;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.runtime.internal.handoff.HandoffRequest;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import jakarta.enterprise.inject.Vetoed;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * What {@code handoff_to_team} needs to carry files, for one turn of one 1:1
 * conversation (WP-7.4, design D§9.2 "Handoff").
 * <p>
 * A handoff is picked up later, usually by a token-less cadence and possibly
 * for other people, so a file cannot stay the conversation's (it would dangle)
 * or go into the user's personal library (the wrong owner). The only way a file
 * goes with a handoff is into the <b>receiving team's document library</b> —
 * the same add as {@code addToTeamLibrary}: the same admission (decided by
 * {@code TeamLibraryTurn} when this binding is built: a verified member, an
 * agent whose {@code library.teams} names the team, the {@code team} scope, a
 * 1:1 conversation), the same consent
 * ({@link LibraryTeamAddTool#confirmedByUser}, behind the provider's mandatory
 * approval), the same two checks when the approved call runs — the user's
 * current membership and the files the approval was pinned to
 * ({@link Authority}) —, the same store operation and audit record
 * ({@link DocumentLibraryService#saveToTeamOrFind}). The handoff then records
 * the document's owner-qualified name, nothing else. There is no handoff-owned
 * storage, and no run "acting as the filer".
 * <p>
 * A target the turn may not add to is listed with the reason, which the tool
 * reports — the handoff is then filed without files.
 *
 * @since 6.8.0
 */
@Vetoed
public final class TeamHandoffFiles {

    private static final Logger LOGGER = Logger.getLogger(TeamHandoffFiles.class);

    /**
     * A failed add is not always one that did nothing: a store without transactions
     * may have moved the file before it failed.
     */
    static final String MAY_HAVE_MOVED = " It may have moved there all the same; the user can check that library.";

    static final String WITHHELD_UNKNOWN = "Which files of this conversation are withheld could not be determined just now, so no file can "
            + "go with a handoff. Try again.";

    private final IConversationMemory memory;
    private final IAttachmentStore store;
    private final DocumentLibraryService library;
    private final Caller caller;
    private final Map<String, TeamSpace> eligible;
    private final Map<String, String> refusals;
    private final String refusedEverywhere;
    private final int maxFiles;
    private final TurnCounter changes;
    private final int maxChanges;
    private final Authority authority;

    /** What the assembling provider knows about the call executing now. */
    public interface Authority {

        /**
         * Whether the approved call executing now was pinned to exactly this group,
         * team and set of files; {@code false} when it was pinned to none.
         */
        boolean isApproved(String targetGroupId, TeamSpace team, List<String> rootRefs);

        /** Whether the conversation's user is a member of {@code team} now. */
        boolean contributorIsMember(TeamSpace team);
    }

    /**
     * @param eligible
     *            the receiving team's space per target group id, for the targets
     *            the turn may add to
     * @param refusals
     *            why not, per target group id, for the others
     * @param maxFiles
     *            files one handoff may carry
     * @param changes
     *            the turn's library change count, shared with the library tools
     * @param maxChanges
     *            the most library changes one turn may make
     * @param authority
     *            what the approval was pinned to, and the user's membership now
     */
    public TeamHandoffFiles(IConversationMemory memory, IAttachmentStore store, DocumentLibraryService library, Caller caller,
            Map<String, TeamSpace> eligible, Map<String, String> refusals, int maxFiles, TurnCounter changes, int maxChanges,
            Authority authority) {
        this.authority = Objects.requireNonNull(authority, "authority");
        this.memory = Objects.requireNonNull(memory, "memory");
        this.store = Objects.requireNonNull(store, "store");
        this.library = Objects.requireNonNull(library, "library");
        this.caller = Objects.requireNonNull(caller, "caller");
        this.eligible = Map.copyOf(eligible);
        this.refusals = Map.copyOf(refusals);
        this.refusedEverywhere = null;
        this.maxFiles = Math.max(0, Math.min(maxFiles, WorkspaceHandoffs.MAX_DOCUMENTS));
        this.changes = changes != null ? changes : TurnCounter.local();
        this.maxChanges = maxChanges;
    }

    private TeamHandoffFiles(String reason) {
        this.authority = null;
        this.memory = null;
        this.store = null;
        this.library = null;
        this.caller = null;
        this.eligible = Map.of();
        this.refusals = Map.of();
        this.refusedEverywhere = reason;
        this.maxFiles = 0;
        this.changes = TurnCounter.local();
        this.maxChanges = 0;
    }

    /** No target can take files this turn, for {@code reason}. */
    public static TeamHandoffFiles refused(String reason) {
        return new TeamHandoffFiles(reason);
    }

    /**
     * Whether any target can take files: only then does the tool offer the
     * {@code attachments} argument.
     */
    public boolean offered() {
        return !eligible.isEmpty() && maxFiles > 0;
    }

    /** The receiving team's space when files may go to {@code target}. */
    public Optional<TeamSpace> spaceFor(HandoffTarget target) {
        return target == null || target.groupId() == null ? Optional.empty() : Optional.ofNullable(eligible.get(target.groupId()));
    }

    /** Why no file may go to {@code target}; never {@code null}. */
    public String refusalFor(HandoffTarget target) {
        if (refusedEverywhere != null) {
            return refusedEverywhere;
        }
        String reason = target == null ? null : refusals.get(target.groupId());
        return reason != null ? reason : "files cannot go to that team from this conversation.";
    }

    /** Files one handoff may carry. */
    public int maxFiles() {
        return maxFiles;
    }

    /** The conversation the files are in. */
    public String conversationId() {
        return caller == null ? null : caller.conversationId();
    }

    /** The conversation's verified user, whose confirmation the add needs. */
    public String userId() {
        return caller == null ? null : caller.user().userId();
    }

    /**
     * Why the call executing now may not move {@code prepared}'s files to
     * {@code target}, or {@code null}: the user's own confirmation, their
     * membership of the team now, and the files being the ones that confirmation
     * named. Nothing is handed off otherwise.
     */
    public String refusalToMove(HandoffTarget target, TeamSpace team, Prepared prepared) {
        if (!LibraryTeamAddTool.confirmedByUser(conversationId(), userId())) {
            return ApprovedCallScope.attribution().isEmpty()
                    ? "files go with a handoff only into the receiving team's document library, and this call was let through without asking "
                            + "the user to confirm that add. Call handoff_to_team again so the user can confirm it. An approval the user may "
                            + "just have given was for the call, not for the add."
                    : "files go with a handoff only into the receiving team's document library, with the user's own confirmation, which this "
                            + "call does not carry. Hand off without the files, or ask the user.";
        }
        if (!authority.contributorIsMember(team)) {
            return "the user's current membership of " + team.path() + " could not be established. It is read from their own sign-in when "
                    + "they confirm, so an approval by somebody else, or one without their sign-in, cannot move a file. Hand off without "
                    + "the files, or tell the user.";
        }
        if (!authority.isApproved(target.groupId(), team, prepared.rootRefs())) {
            return "the files or the team are not, or could not be shown to be, the ones the approval named. Call handoff_to_team again so "
                    + "the user can confirm them.";
        }
        return null;
    }

    /**
     * Whether a file of {@code prepared} cannot go into a library before it is
     * read. Starts no reading and never throws.
     */
    public boolean waitsForReading(Prepared prepared) {
        return prepared.roots().stream().anyMatch(root -> library.waitsForReading(root.rootRef(), caller));
    }

    /**
     * Why the files of {@code prepared} cannot go into a library yet, by name;
     * empty when they can. Asks for the reading of each one nobody has asked for.
     */
    public Map<String, String> unread(Prepared prepared) {
        return unread(prepared.roots());
    }

    private Map<String, String> unread(List<ConversationListing.Entry> roots) {
        Map<String, String> unread = new LinkedHashMap<>();
        for (ConversationListing.Entry root : roots) {
            try {
                library.requireRead(root.rootRef(), caller);
            } catch (LibraryRefusal e) {
                if (isUnread(e)) {
                    unread.put(root.displayName(), e.getMessage());
                }
            }
        }
        return unread;
    }

    /** The two refusals that stop a whole handoff; any other is that file's own. */
    private static boolean isUnread(LibraryRefusal refusal) {
        return refusal.reason() == Reason.STILL_READING || refusal.reason() == Reason.PROCESSING_RESTRICTED;
    }

    /** The files a call names, resolved in this conversation. */
    public record Prepared(List<ConversationListing.Entry> roots, Map<String, String> notFound, String refusal) {

        /** The storage references of {@link #roots()}; never shown to anyone. */
        public List<String> rootRefs() {
            return roots.stream().map(ConversationListing.Entry::rootRef).toList();
        }
    }

    /**
     * Resolves {@code names} in this conversation the way {@code addToTeamLibrary}
     * does ({@link LibrarySaveTool#lookup}); a part or a view names its root file,
     * and a file named twice counts once. {@code refusal} is set when the call must
     * not go ahead at all (too many files).
     */
    public Prepared prepare(List<String> names) {
        return prepare(names, library);
    }

    /**
     * @param counting
     *            the library whose refusal meter counts a name that resolves to
     *            nothing; {@code null} counts nothing (the approver's summary)
     */
    private Prepared prepare(List<String> names, DocumentLibraryService counting) {
        if (caller == null) {
            return new Prepared(List.of(), Map.of(), refusedEverywhere);
        }
        Set<String> distinct = new LinkedHashSet<>(names);
        if (distinct.size() > maxFiles) {
            return new Prepared(List.of(), Map.of(), "At most " + maxFiles + " file(s) can go with one handoff.");
        }
        WithheldFiles withheld = AttachmentContextExtractor.withheldFiles(memory, store);
        if (withheld.unresolved()) {
            // The root of a refused view is unknown, so no file is known to be clear of it.
            return new Prepared(List.of(), Map.of(), WITHHELD_UNKNOWN);
        }
        ConversationListing listing = AttachmentListings.current(memory, store, withheld.refs());
        Map<String, ConversationListing.Entry> roots = new LinkedHashMap<>();
        Map<String, String> notFound = new LinkedHashMap<>();
        for (String name : distinct) {
            LibrarySaveTool.Lookup lookup = LibrarySaveTool.lookup(counting, name, listing, "Not attached");
            if (lookup.refusal() != null) {
                notFound.put(LibraryTools.echo(name), lookup.refusal());
            } else {
                roots.putIfAbsent(lookup.root().rootRef(), lookup.root());
            }
        }
        return new Prepared(List.copyOf(roots.values()), notFound, null);
    }

    /**
     * What {@code names} resolve to here, for the approver and the approval's pin:
     * as {@link #prepare(List)}, but counting no refusal. Never throws; what cannot
     * be looked up resolves to nothing, with a refusal.
     */
    public Prepared preview(List<String> names) {
        try {
            return prepare(names, null);
        } catch (RuntimeException e) {
            return new Prepared(List.of(), Map.of(), "The files could not be looked up right now.");
        }
    }

    /**
     * The files of {@code prepared}, ready to go into {@code team}'s library once
     * the service has passed every refusal it can know in advance.
     *
     * @param approval
     *            the user's confirmation, as the mandatory approval attributed it
     */
    public Attacher attacher(TeamSpace team, Prepared prepared, MandatoryApprovalAttribution approval) {
        return new Attacher(team, prepared.roots(), approval);
    }

    /**
     * One file of the team library that the handoff names.
     *
     * @param before
     *            whether the user had added it earlier, so that this call did not
     */
    public record Attached(String displayName, String name, String storageRef, boolean before) {
    }

    /**
     * The files of one handoff, attached at most once
     * ({@link HandoffRequest.HandoffAttachments}).
     */
    public final class Attacher implements HandoffRequest.HandoffAttachments {
        private final TeamSpace team;
        private final List<ConversationListing.Entry> roots;
        private final MandatoryApprovalAttribution approval;
        private final List<Attached> attached = new ArrayList<>();
        private final Map<String, String> refused = new LinkedHashMap<>();
        private List<HandoffDocument> documents;
        private boolean aborted;

        private Attacher(TeamSpace team, List<ConversationListing.Entry> roots, MandatoryApprovalAttribution approval) {
            this.team = Objects.requireNonNull(team, "team");
            this.roots = List.copyOf(roots);
            this.approval = Objects.requireNonNull(approval, "approval");
        }

        @Override
        public String spaceId() {
            return team.spaceId();
        }

        /**
         * {@inheritDoc}
         *
         * @throws IllegalStateException
         *             when a file cannot be moved because it is not read yet: the
         *             handoff is then not filed, so the same one can be filed later
         */
        @Override
        public synchronized List<HandoffDocument> attach() {
            if (documents != null) {
                return documents;
            }
            if (!aborted) {
                // All of them before the first one moves.
                refused.putAll(unread(roots));
                aborted = !refused.isEmpty();
            }
            if (aborted) {
                throw new IllegalStateException("a file of the handoff is not read yet");
            }
            List<HandoffDocument> out = new ArrayList<>();
            WithheldFiles withheld = AttachmentContextExtractor.withheldFiles(memory, store);
            for (ConversationListing.Entry root : roots) {
                if (withheld.unresolved()) {
                    refused.put(root.displayName(), WITHHELD_UNKNOWN);
                    continue;
                }
                // Added by an earlier call whose handoff was not filed: the file is where the
                // user wanted it, so this handoff names it.
                Optional<LibraryEntry> before = library.addedToTeamBy(caller, team, root.rootRef());
                if (before.isEmpty() && changes.get() >= maxChanges) {
                    // Another call may have added it just now; naming it changes nothing.
                    before = library.addedToTeamBy(caller, team, root.rootRef());
                }
                if (before.isEmpty() && changes.get() >= maxChanges) {
                    refused.put(root.displayName(), "at most " + maxChanges + " library changes (saves, adds and removals) can be made per turn");
                    continue;
                }
                if (before.isEmpty()) {
                    changes.increment();
                }
                TeamAdd add;
                try {
                    // Also for a file added before: an add that failed half way is finished by it,
                    // and one removed since is not named.
                    add = library.saveToTeamOrFind(caller, team, root.rootRef(), withheld.refs(), null, root.displayName(), approval, Surface.TOOL);
                } catch (LibraryRefusal e) {
                    if (isUnread(e)) {
                        refused.put(root.displayName(), e.getMessage());
                        aborted = true;
                        throw new IllegalStateException("a file of the handoff is not read yet");
                    }
                    refused.put(root.displayName(), e.reason() == Reason.UNAVAILABLE ? e.getMessage() + MAY_HAVE_MOVED : e.getMessage());
                    continue;
                } catch (RuntimeException e) {
                    LOGGER.warnf("A handoff file of conversation '%s' could not be added to a team library: %s",
                            sanitize(caller.conversationId()), e.getClass().getSimpleName());
                    refused.put(root.displayName(), "The file could not be added to the team library right now." + MAY_HAVE_MOVED);
                    continue;
                }
                if (before.isEmpty() && add.before()) {
                    // Another call was first, so this one changed nothing.
                    changes.giveBack();
                }
                // Only a document of this team's library is ever recorded on a handoff.
                LibraryEntry entry = add.entry();
                if (entry == null || entry.scope() != OwnerScope.TEAM || !team.ownerKey().equals(entry.ownerKey())) {
                    refused.put(root.displayName(), "it did not end up in the team library");
                    continue;
                }
                String name = DocumentLibraryService.nameOf(entry, team).format();
                attached.add(new Attached(root.displayName(), name, entry.storageRef(), add.before()));
                out.add(new HandoffDocument(name, entry.title()));
            }
            documents = List.copyOf(out);
            return documents;
        }

        /** Whether {@link #attach()} ran — whether any file may have moved. */
        public synchronized boolean called() {
            return documents != null || aborted;
        }

        /** The files the handoff names, all in the team library. */
        public synchronized List<Attached> attached() {
            return List.copyOf(attached);
        }

        /** The files that did not, with why. */
        public synchronized Map<String, String> refused() {
            return Map.copyOf(refused);
        }

        /** The receiving team. */
        public TeamSpace team() {
            return team;
        }

        /**
         * Records that the attached documents went on to the receiving team with
         * handoff {@code handoffId} (D§12.7 "shared onward").
         */
        public void recordSharedOnward(String handoffId, String targetGroupId) {
            for (Attached file : attached()) {
                try {
                    library.audit().sharedOnward(caller.user().userId(), Surface.TOOL, team.spaceId(), file.storageRef(),
                            "handoff " + handoffId + " to group " + targetGroupId);
                } catch (RuntimeException e) {
                    LOGGER.warnf("Could not record a handoff's team document: %s", e.getClass().getSimpleName());
                }
            }
        }
    }
}
