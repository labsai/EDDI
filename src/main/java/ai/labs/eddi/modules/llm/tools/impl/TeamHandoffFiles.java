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
import ai.labs.eddi.engine.documents.library.DocumentLibraryService;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.Caller;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.LibraryRefusal;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit.Surface;
import ai.labs.eddi.engine.documents.library.team.TeamSpace;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalAttribution;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.runtime.internal.handoff.HandoffRequest;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import jakarta.enterprise.inject.Vetoed;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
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
 * approval), the same store operation and audit record
 * ({@link DocumentLibraryService#saveToTeam}). The handoff then records the
 * document's owner-qualified name, nothing else. There is no handoff-owned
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
     */
    public TeamHandoffFiles(IConversationMemory memory, IAttachmentStore store, DocumentLibraryService library, Caller caller,
            Map<String, TeamSpace> eligible, Map<String, String> refusals, int maxFiles, TurnCounter changes, int maxChanges) {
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

    /** The files a call names, resolved in this conversation. */
    public record Prepared(List<ConversationListing.Entry> roots, Map<String, String> notFound, String refusal) {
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
        if (names.size() > maxFiles) {
            return new Prepared(List.of(), Map.of(), "At most " + maxFiles + " file(s) can go with one handoff.");
        }
        Set<String> withheld = AttachmentContextExtractor.withheldStorageRefsIncludingCurrentStep(memory);
        ConversationListing listing = ConversationListing.of(memory.getConversationId(), store, withheld,
                AttachmentContextExtractor.recordedDerived(memory));
        Map<String, ConversationListing.Entry> roots = new LinkedHashMap<>();
        Map<String, String> notFound = new LinkedHashMap<>();
        for (String name : names) {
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
     * The display names {@code names} resolve to here, for the approver's summary:
     * server-resolved text only. A name that resolves to nothing is left out.
     */
    public List<String> resolvedNames(List<String> names) {
        if (caller == null || names == null) {
            return List.of();
        }
        try {
            return prepare(names.size() > maxFiles ? names.subList(0, maxFiles) : names, null).roots().stream()
                    .map(ConversationListing.Entry::displayName).toList();
        } catch (RuntimeException e) {
            return List.of();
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

    /** One file that went into the team library. */
    public record Attached(String displayName, String name, String storageRef) {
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

        private Attacher(TeamSpace team, List<ConversationListing.Entry> roots, MandatoryApprovalAttribution approval) {
            this.team = Objects.requireNonNull(team, "team");
            this.roots = List.copyOf(roots);
            this.approval = Objects.requireNonNull(approval, "approval");
        }

        @Override
        public String spaceId() {
            return team.spaceId();
        }

        @Override
        public synchronized List<HandoffDocument> attach() {
            if (documents != null) {
                return documents;
            }
            List<HandoffDocument> out = new ArrayList<>();
            Set<String> withheld = AttachmentContextExtractor.withheldStorageRefsIncludingCurrentStep(memory);
            for (ConversationListing.Entry root : roots) {
                if (changes.get() >= maxChanges) {
                    refused.put(root.displayName(), "at most " + maxChanges + " library changes (saves, adds and removals) can be made per turn");
                    continue;
                }
                changes.increment();
                LibraryEntry entry;
                try {
                    entry = library.saveToTeam(caller, team, root.rootRef(), withheld, null, root.displayName(), approval, Surface.TOOL);
                } catch (LibraryRefusal e) {
                    refused.put(root.displayName(), e.getMessage());
                    continue;
                } catch (RuntimeException e) {
                    LOGGER.warnf("A handoff file of conversation '%s' could not be added to a team library: %s",
                            sanitize(caller.conversationId()), e.getClass().getSimpleName());
                    refused.put(root.displayName(), "it could not be added to the team library right now");
                    continue;
                }
                // Only a document of this team's library is ever recorded on a handoff.
                if (entry == null || entry.scope() != OwnerScope.TEAM || !team.ownerKey().equals(entry.ownerKey())) {
                    refused.put(root.displayName(), "it did not end up in the team library");
                    continue;
                }
                String name = DocumentLibraryService.nameOf(entry, team).format();
                attached.add(new Attached(root.displayName(), name, entry.storageRef()));
                out.add(new HandoffDocument(name, entry.title()));
            }
            documents = List.copyOf(out);
            return documents;
        }

        /** Whether {@link #attach()} ran — whether any file may have moved. */
        public synchronized boolean called() {
            return documents != null;
        }

        /** The files that went into the team library. */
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
