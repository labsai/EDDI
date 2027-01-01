/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.LibraryRefusal;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.Reason;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.TeamRun;
import ai.labs.eddi.engine.documents.library.QualifiedName;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryTurn;
import ai.labs.eddi.engine.documents.library.team.TeamSpace;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor.WithheldFiles;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import jakarta.enterprise.inject.Vetoed;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The library tools of a standing team's scheduled run:
 * {@code listLibraryDocuments} and {@code openLibraryDocument} over the team
 * libraries the run is admitted to, and nothing else. Such a run has no
 * signed-in user, so there is no personal library, no save, no removal and no
 * memory card here: this class holds no way to any of them, rather than
 * refusing them.
 * <p>
 * Built by {@code LibraryToolsProvider} in place of {@link LibraryTools}, under
 * the same tool names, only while {@code TeamAdmission} admits the run. The
 * teams are asked for again on every call, so a member who joins the discussion
 * while it runs is taken into account.
 * <p>
 * {@code @Vetoed}: constructed per turn, never served from the tool result
 * cache.
 *
 * @since 6.8.0
 */
@Vetoed
public class TeamRunLibraryTools {

    private final IConversationMemory memory;
    private final IAttachmentStore store;
    private final DocumentLibraryService library;
    private final TeamRun run;
    private final TurnCounter opens;
    private final int maxOpensPerTurn;
    private final Supplier<TeamLibraryTurn> teams;

    /**
     * @param memory
     *            the member conversation's memory: the opened document is recorded
     *            on its current step, the withheld files are read from it
     * @param store
     *            the attachment store the withheld files are resolved through
     * @param library
     *            the library service
     * @param run
     *            the discussion and the member conversation
     * @param opens
     *            the turn's open count ({@link LibraryTools#KEY_OPENS})
     * @param maxOpensPerTurn
     *            {@code eddi.documents.library.tools.max-opens-per-turn}
     * @param teams
     *            the team libraries the run is admitted to, asked on every call
     */
    public TeamRunLibraryTools(IConversationMemory memory, IAttachmentStore store, DocumentLibraryService library, TeamRun run,
            TurnCounter opens, int maxOpensPerTurn, Supplier<TeamLibraryTurn> teams) {
        this.memory = Objects.requireNonNull(memory, "memory");
        this.store = store;
        this.library = Objects.requireNonNull(library, "library");
        this.run = Objects.requireNonNull(run, "run");
        this.opens = opens != null ? opens : TurnCounter.local();
        this.maxOpensPerTurn = maxOpensPerTurn;
        this.teams = Objects.requireNonNull(teams, "teams");
    }

    @Tool("Lists the documents of the team libraries open to this team's run, most recently opened first, with their names "
            + "(team:<team>/<name>).")
    public String listLibraryDocuments(@P(value = "Words from a title or name to filter by; empty for all", required = false) String query) {
        List<String> lines = new ArrayList<>();
        int matched = 0;
        boolean scanLimited = false;
        String first = null;
        try {
            for (TeamLibraryTurn.Team team : teams.get().readable()) {
                TeamSpace space = team.space();
                DocumentLibraryService.Listing listed = library.listTeam(run, space, query, LibraryTools.MAX_LISTED - lines.size());
                matched += listed.matched();
                scanLimited |= listed.scanLimited();
                for (LibraryEntry entry : listed.entries()) {
                    lines.add(LibraryTools.describe(entry, space));
                    first = first != null ? first : DocumentLibraryService.nameOf(entry, space).format();
                }
            }
        } catch (LibraryRefusal e) {
            return e.getMessage();
        }
        return LibraryTools.render(lines, matched, scanLimited, first, query != null && !query.isBlank());
    }

    @Tool("Opens a document of a team library open to this team's run, so that it becomes one of the conversation's files. Name it "
            + "as listLibraryDocuments shows it, e.g. team:engineering/handbook.")
    public String openLibraryDocument(@P("The document's name from listLibraryDocuments") String name) {
        if (opens.get() >= maxOpensPerTurn) {
            return library.refuse(Reason.TURN_LIMIT, "Not opened: at most " + maxOpensPerTurn
                    + " library documents can be opened per turn. Work with what is open.").getMessage();
        }
        opens.increment();
        WithheldFiles withheld = AttachmentContextExtractor.withheldFiles(memory, store);
        if (withheld.unresolved()) {
            // Not known to be clear of a refused turn: never opened on a guess.
            return library.refuse(Reason.UNAVAILABLE, "Not opened: whether this document may be opened here could not be checked just "
                    + "now. Try again.").getMessage();
        }
        Optional<TeamSpace> team = QualifiedName.parse(name).filter(qualified -> qualified.kind() == QualifiedName.Kind.TEAM)
                .flatMap(qualified -> teams.get().find(qualified.team())).filter(TeamLibraryTurn.Team::readable).map(TeamLibraryTurn.Team::space);
        if (team.isEmpty()) {
            library.countRefusal(Reason.NOT_FOUND);
            return "No document of that name is in a library open to this run. Only documents named team:<team>/<name> can be opened "
                    + "here; call listLibraryDocuments to see what is there.";
        }
        LibraryEntry entry;
        try {
            entry = library.openTeam(run, team.get(), name, withheld.refs());
        } catch (LibraryRefusal e) {
            return e.getMessage();
        }
        String fileName = LibraryTools.fileName(entry);
        LibraryTools.record(memory, entry, fileName);
        return LibraryTools.opened(DocumentLibraryService.nameOf(entry, team.get()).format(), fileName,
                LibraryTools.describe(entry, team.get()));
    }
}
