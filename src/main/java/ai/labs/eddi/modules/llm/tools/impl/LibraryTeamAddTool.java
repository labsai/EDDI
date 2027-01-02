/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.engine.attachments.ConversationListing;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.Caller;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.LibraryRefusal;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.Reason;
import ai.labs.eddi.engine.documents.library.audit.DocumentLibraryAudit.Surface;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryTurn;
import ai.labs.eddi.engine.documents.library.team.TeamSpace;
import ai.labs.eddi.engine.hitl.tools.ApprovedCallScope;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalAttribution;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.AttachmentListings;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor.WithheldFiles;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import jakarta.enterprise.inject.Vetoed;

import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * {@code addToTeamLibrary}: puts a file of this conversation into a team's
 * document library — only with the user's own confirmation (D§12.2, Q2).
 * <p>
 * Assembled by {@code LibraryToolsProvider} only when the turn has a team it
 * may add to ({@link TeamLibraryTurn#addable()}): a 1:1 conversation of a
 * verified member, through an agent whose {@code library.teams} names the team
 * and whose {@code library.scopes} offers {@code team}. Every call is gated by
 * the provider's mandatory approval rule (reason
 * {@value #REASON_TEAM_LIBRARY_ADD}, {@code CONVERSATION_USER}), which the
 * agent's {@code exempt} patterns, an empty {@code requireApproval} and
 * auto-approval cannot switch off (WP-0.2).
 * <p>
 * <b>The tool holds the consent rule itself, too.</b> It adds only while an
 * approved call executes ({@link ApprovedCallScope#isActiveFor}, a person's
 * decision for this conversation) whose attribution says the conversation's
 * user confirmed it, or an administrator on their behalf (which the membership
 * rule below then stops). Any other way of reaching the executor — a missing
 * rule, a timeout's automatic approval, an {@code ANY_PERMITTED_APPROVER}
 * decision — is refused here, so the gate and the tool cannot disagree into an
 * unconfirmed add.
 * <p>
 * <b>Two more things must hold when the call runs.</b> The contributor's
 * <em>current</em> membership: the snapshot of
 * {@link TeamLibraryTurn#KEY_MEMBERSHIP} only keeps the tool offered across the
 * pause, and an approver's teams never count, so an approval by an
 * administrator, or one that arrives without the user's own token, cannot add.
 * And the file: the one added must be the root the approval was bound to
 * ({@link AddAuthority#isApprovedFile}), by the fingerprint pinned at the
 * pause, so neither a changed listing nor an amended argument adds another
 * file.
 *
 * @since 6.8.0
 */
@Vetoed
public class LibraryTeamAddTool {

    /** The tool's name, as the mandatory approval rule matches it. */
    public static final String TOOL_NAME = "addToTeamLibrary";
    /** Reason code of the mandatory approval of a team add. */
    public static final String REASON_TEAM_LIBRARY_ADD = "team-library-add";

    private final IConversationMemory memory;
    private final IAttachmentStore store;
    private final DocumentLibraryService library;
    private final Caller caller;
    private final TeamLibraryTurn teams;
    private final TurnCounter changes;
    private final int maxChangesPerTurn;
    private final AddAuthority authority;

    /** What the assembling provider knows about the call executing now. */
    public interface AddAuthority {

        /**
         * Whether the approved call executing now was pinned to this team and root;
         * {@code false} when it was pinned to none.
         */
        boolean isApprovedFile(TeamSpace team, String rootRef);

        /** Whether the conversation's user is a member of {@code team} now. */
        boolean contributorIsMember(TeamSpace team);
    }

    /**
     * @param teams
     *            the turn's teams; only {@link TeamLibraryTurn#addable()} ones are
     *            added to
     * @param changes
     *            the turn's library change count, shared with {@code saveToLibrary}
     *            and {@code removeFromLibrary}
     * @param authority
     *            what the approval was bound to, and the user's membership now
     */
    public LibraryTeamAddTool(IConversationMemory memory, IAttachmentStore store, DocumentLibraryService library, Caller caller,
            TeamLibraryTurn teams, TurnCounter changes, int maxChangesPerTurn, AddAuthority authority) {
        this.authority = Objects.requireNonNull(authority, "authority");
        this.memory = Objects.requireNonNull(memory, "memory");
        this.store = Objects.requireNonNull(store, "store");
        this.library = Objects.requireNonNull(library, "library");
        this.caller = Objects.requireNonNull(caller, "caller");
        this.teams = teams != null ? teams : TeamLibraryTurn.none();
        this.changes = changes != null ? changes : TurnCounter.local();
        this.maxChangesPerTurn = maxChangesPerTurn;
    }

    @Tool("Adds a file of this conversation to a team's document library, where every member of the team can find it. The "
            + "call waits for the user's own confirmation before anything is added; the file is moved into the team library, not "
            + "copied. Tell the user what you asked to add and to which team.")
    public String addToTeamLibrary(@P("File name from listAttachments") String file,
                                   @P("The team, as team:<name> or the team's name") String team,
                                   @P(value = "Title to add it under; empty to use the file name", required = false) String title) {
        Optional<TeamLibraryTurn.Team> target = teams.find(team).filter(TeamLibraryTurn.Team::addable);
        if (target.isEmpty()) {
            return library.refuse(Reason.NOT_ADMITTED, "Not added: this agent cannot add to the library of '" + LibraryTools.echo(team)
                    + "' here. Teams it can add to: " + addableText() + ".").getMessage();
        }
        // Before the confirmation: without a file that can be added there is nothing to
        // confirm, and the mandatory rule asks for nothing then.
        WithheldFiles withheldFiles = AttachmentContextExtractor.withheldFiles(memory, store);
        if (withheldFiles.unresolved()) {
            // The root of a refused view is unknown, so no file is known to be clear of
            // it: none is moved.
            return library.refuse(Reason.UNAVAILABLE, "Not added: whether this file may be added could not be checked just now. Try again.")
                    .getMessage();
        }
        Set<String> withheld = withheldFiles.refs();
        ConversationListing listing = AttachmentListings.current(memory, store, withheld);
        LibrarySaveTool.Lookup lookup = LibrarySaveTool.lookup(library, file, listing, "Not added");
        if (lookup.refusal() != null) {
            return lookup.refusal();
        }
        ConversationListing.Entry root = lookup.root();
        try {
            library.requireRead(root.rootRef(), caller);
        } catch (LibraryRefusal e) {
            return "Not added: " + e.getMessage();
        }
        if (!confirmedByUser(caller.conversationId(), caller.user().userId())) {
            return library.refuse(Reason.NOT_CONFIRMED, ApprovedCallScope.attribution().isEmpty()
                    ? "Not added: adding to a team library needs the user's own confirmation, and this call was let through without "
                            + "asking for it. Call addToTeamLibrary again so the user can confirm it. An approval the user may just have given was for the call, "
                            + "not for the add."
                    : "Not added: adding to a team library needs the user's own confirmation, which this call does not carry. The user can "
                            + "add the file in the Manager.")
                    .getMessage();
        }
        if (!authority.contributorIsMember(target.get().space())) {
            return library.refuse(Reason.NOT_ADMITTED, "Not added: the user's current membership of " + target.get().space().path()
                    + " could not be established. It is read from their own sign-in when they confirm, so an approval by somebody else, "
                    + "or one without their sign-in, cannot add. The user can add the file in the Manager.").getMessage();
        }
        if (changes.get() >= maxChangesPerTurn) {
            return library.refuse(Reason.TURN_LIMIT, "Not added: at most " + maxChangesPerTurn
                    + " library changes (saves, adds and removals) can be made per turn.").getMessage();
        }
        changes.increment();

        if (!authority.isApprovedFile(target.get().space(), root.rootRef())) {
            return library.refuse(Reason.NOT_CONFIRMED, "Not added: '" + LibraryTools.echo(file) + "' is not, or could not be shown to "
                    + "be, the file the approval named. Call addToTeamLibrary again so the user can confirm the file.").getMessage();
        }
        LibraryEntry added;
        try {
            added = library.saveToTeam(caller, target.get().space(), root.rootRef(), withheld, title, root.displayName(),
                    ApprovedCallScope.attribution().orElseThrow(), Surface.TOOL);
        } catch (LibraryRefusal e) {
            return "Not added: " + e.getMessage();
        }
        String name = DocumentLibraryService.nameOf(added, target.get().space()).format();
        return "Added '" + root.displayName() + "' to the team library of " + target.get().space().path() + " as " + name + " (\""
                + added.title() + "\"). The members of the team can now find and open it; it stays readable in this conversation. "
                + "Tell the user that it was added.";
    }

    /**
     * Whether the call executing now carries the user's confirmation: a person
     * approved it for {@code conversationId}, and that person was the
     * conversation's user {@code userId} or an administrator acting for them. The
     * one consent rule of every path into a team library ({@code addToTeamLibrary},
     * and the files of {@code handoff_to_team}).
     */
    public static boolean confirmedByUser(String conversationId, String userId) {
        if (conversationId == null || userId == null || !ApprovedCallScope.isActiveFor(conversationId)) {
            return false;
        }
        Optional<MandatoryApprovalAttribution> attribution = ApprovedCallScope.attribution();
        if (attribution.isEmpty()) {
            return false;
        }
        MandatoryApprovalAttribution a = attribution.get();
        return switch (a.actingAs()) {
            case USER -> userId.equals(a.approvedBy());
            case ADMIN_ON_BEHALF -> userId.equals(a.onBehalfOf()) && a.approvedBy() != null && !a.approvedBy().isBlank();
            case APPROVER -> false;
        };
    }

    private String addableText() {
        var names = teams.addable().stream().map(t -> t.space().spaceId()).toList();
        return names.isEmpty() ? "none" : String.join(", ", names);
    }
}
