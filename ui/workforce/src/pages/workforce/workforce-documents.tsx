import { useMemo, useState } from "react";
import { useSearchParams } from "react-router-dom";
import { useTranslation } from "react-i18next";
import { LibraryBig, Plus } from "lucide-react";
import { Button } from "@eddi/ui";
import { cn } from "@eddi/app-kit/lib/utils";
import { LibraryBrowser } from "@eddi/app-kit/components/library/library-browser";
import { useLibraryAvailable, useLibraryTeams } from "@eddi/app-kit/hooks/use-document-library";
import { teamLabel } from "@eddi/app-kit/lib/api/document-library";
import { useWorkforceAccess } from "@eddi/app-kit/hooks/use-workforce-access";
import { AddDocumentDialog } from "@/components/workforce/add-document-dialog";
import { useCatalogAgents } from "@/hooks/use-catalog";

/**
 * The signed-in person's documents (`/documentlibrary`): their own, and those of
 * each team they are in. `?team=` names the open team library, so a link and the
 * Back button return to it.
 *
 * There is no upload here: the API only takes a file of one of the person's own
 * chats, so "Add a document" picks the chat and then its file.
 */
export function WorkforceDocuments() {
  const { t } = useTranslation();
  const [searchParams, setSearchParams] = useSearchParams();
  const { isAdmin } = useWorkforceAccess();
  const { teams, isLoading: teamsLoading } = useLibraryTeams();
  const { data: agents } = useCatalogAgents();
  const available = useLibraryAvailable();
  const [adding, setAdding] = useState(false);

  const agentNames = useMemo(
    () => new Map((agents ?? []).flatMap((a) => (a.name?.trim() ? [[a.agentId, a.name.trim()] as const] : []))),
    [agents],
  );
  const wanted = searchParams.get("team");
  // A link to a team the person is no longer in still opens it: the library then
  // says so, instead of quietly showing their own documents.
  const team = wanted ? (teams.find((s) => s.id === wanted) ?? { id: wanted, label: teamLabel(wanted) }) : null;
  // An administrator reaches any team's library, but only its members add to it.
  const canAddHere = available && (team === null || teams.some((s) => s.id === team.id));
  const spaces = [{ id: "", label: t("documentLibrary.mine") }, ...teams];

  const select = (id: string) => setSearchParams(id ? { team: id } : {});

  return (
    <div className="mx-auto w-full max-w-4xl space-y-5 px-4 py-6" data-testid="workforce-documents">
      <header className="flex flex-wrap items-start justify-between gap-3">
        <div className="min-w-0 flex-1 basis-64">
          <h1 className="flex items-center gap-2 text-2xl font-semibold text-foreground">
            <LibraryBig className="h-6 w-6 text-primary" aria-hidden="true" />
            {t("documentLibrary.title")}
          </h1>
          <p className="mt-1 text-sm text-muted-foreground">{t("documentLibrary.subtitle")}</p>
        </div>
        {available && (
          <Button onClick={() => setAdding(true)} data-testid="library-add">
            <Plus aria-hidden="true" />
            {t("documentLibrary.add")}
          </Button>
        )}
      </header>

      {teams.length > 0 && (
        <div className="flex flex-wrap gap-2" role="group" aria-label={t("documentLibrary.whose")} data-testid="library-spaces">
          {spaces.map((space) => {
            const current = (team?.id ?? "") === space.id;
            return (
              <button
                key={space.id || "mine"}
                type="button"
                aria-pressed={current}
                onClick={() => select(space.id)}
                className={cn(
                  "max-w-full truncate rounded-full border px-3 py-1.5 text-sm transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring",
                  current ? "border-primary bg-primary/10 font-medium text-foreground" : "border-border text-muted-foreground hover:text-foreground",
                )}
                dir="auto"
                data-testid={`library-space-${space.id || "mine"}`}
              >
                {space.label}
              </button>
            );
          })}
        </div>
      )}

      <p className="rounded-lg bg-muted/50 px-4 py-3 text-sm text-foreground" data-testid="library-audience">
        {team ? t("documentLibrary.teamAudience", { team: team.label }) : t("documentLibrary.mineAudience")}
      </p>

      {(!wanted || !teamsLoading) && (
        <LibraryBrowser
          key={team?.id ?? "mine"}
          team={team}
          teams={teams}
          isAdmin={isAdmin}
          agentNames={agentNames}
          emptyAction={
            canAddHere ? (
              <Button variant="outline" size="sm" onClick={() => setAdding(true)}>
                {t("documentLibrary.add")}
              </Button>
            ) : undefined
          }
        />
      )}

      {adding && <AddDocumentDialog initialTeam={teams.some((s) => s.id === team?.id) ? team!.id : null} agentNames={agentNames} onClose={() => setAdding(false)} />}
    </div>
  );
}
