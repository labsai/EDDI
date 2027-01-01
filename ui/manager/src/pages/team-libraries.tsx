import { useId, useMemo, useState } from "react";
import { useSearchParams } from "react-router-dom";
import { useTranslation } from "react-i18next";
import { LibraryBig, Users } from "lucide-react";
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from "@/components/ui/card";
import { EmptyState } from "@/components/shared/empty-state";
import { ErrorState } from "@/components/shared/error-state";
import { TeamLibrarySettingsCard } from "@/components/library/team-library-settings-card";
import { Input } from "@eddi/app-kit/components/ui/input";
import { Skeleton } from "@eddi/app-kit/components/ui/skeleton";
import { LibraryBrowser } from "@eddi/app-kit/components/library/library-browser";
import { useCan } from "@eddi/app-kit/hooks/use-auth";
import { useDebounce } from "@eddi/app-kit/hooks/use-debounce";
import { useMyTeams, useTeamSearch } from "@eddi/app-kit/hooks/use-document-library";
import { teamLabel } from "@eddi/app-kit/lib/api/document-library";
import { cn } from "@eddi/app-kit/lib/utils";

/**
 * Team document libraries. An editor sees the libraries of their own teams; an
 * administrator opens any team's, and sets its limits. Documents are added in
 * Workforce, from a chat: the API has no upload.
 */
export function TeamLibrariesPage() {
  const { t } = useTranslation();
  const [searchParams, setSearchParams] = useSearchParams();
  const canManage = useCan("teamLibraries.manage");
  const { teams, enforced, isLoading, error } = useMyTeams();
  const wanted = searchParams.get("team");
  const selected = wanted
    ? (teams.find((s) => s.id === wanted) ?? { id: wanted, label: teamLabel(wanted) })
    : (teams[0] ?? null);

  return (
    <div className="space-y-6" data-testid="team-libraries">
      <div>
        <h1 className="flex items-center gap-2 text-3xl font-bold text-foreground">
          <LibraryBig className="h-8 w-8 text-primary" aria-hidden="true" />
          {t("teamLibraries.title")}
        </h1>
        <p className="mt-1 text-muted-foreground">{t("teamLibraries.subtitle")}</p>
      </div>

      {isLoading ? (
        <Skeleton className="h-24 w-full" />
      ) : error ? (
        <ErrorState error={error} />
      ) : !enforced ? (
        <div className="rounded-xl border border-primary/20 bg-primary/5 p-4 text-sm" data-testid="team-libraries-off">
          {t("teamLibraries.notEnforced")}
        </div>
      ) : (
        <>
          <TeamPicker
            teams={teams}
            selected={selected}
            canSearch={canManage}
            onSelect={(id) => setSearchParams({ team: id })}
          />
          {selected ? (
            <>
              {canManage && <TeamLibrarySettingsCard key={`settings-${selected.id}`} team={selected} />}
              <Card>
                <CardHeader>
                  <CardTitle dir="auto">{t("teamLibraries.documentsOf", { team: selected.label })}</CardTitle>
                  <CardDescription>
                    {t("documentLibrary.teamAudience", { team: selected.label })} {t("teamLibraries.addHint")}
                  </CardDescription>
                </CardHeader>
                <CardContent>
                  <LibraryBrowser key={selected.id} team={selected} teams={teams} isAdmin={canManage} />
                </CardContent>
              </Card>
            </>
          ) : (
            <EmptyState
              icon={Users}
              title={t("teamLibraries.noTeams")}
              description={canManage ? t("teamLibraries.noTeamsAdmin") : t("teamLibraries.noTeamsHint")}
            />
          )}
        </>
      )}
    </div>
  );
}

interface TeamRef {
  id: string;
  label: string;
}

function TeamPicker({
  teams,
  selected,
  canSearch,
  onSelect,
}: {
  teams: readonly TeamRef[];
  selected: TeamRef | null;
  canSearch: boolean;
  onSelect: (id: string) => void;
}) {
  const { t } = useTranslation();
  const searchId = useId();
  const [search, setSearch] = useState("");
  const debounced = useDebounce(search, 300);
  const found = useTeamSearch(debounced, canSearch);

  const shown = useMemo(() => {
    const byId = new Map(teams.map((team) => [team.id, team.label]));
    if (selected && !byId.has(selected.id)) byId.set(selected.id, selected.label);
    return [...byId].map(([id, label]) => ({ id, label }));
  }, [teams, selected]);
  const others = (found.data ?? []).filter((m) => !shown.some((s) => s.id === m.subject)).map((m) => ({ id: m.subject, label: m.label }));

  const chip = (team: TeamRef) => (
    <button
      key={team.id}
      type="button"
      aria-pressed={team.id === selected?.id}
      onClick={() => {
        setSearch("");
        onSelect(team.id);
      }}
      className={cn(
        "flex max-w-full items-center gap-2 rounded-lg border px-3 py-1.5 text-sm transition-colors",
        "focus:outline-none focus-visible:ring-2 focus-visible:ring-ring",
        team.id === selected?.id ? "border-primary bg-primary/10 text-foreground" : "border-border hover:bg-accent",
      )}
      data-testid={`team-library-${team.id}`}
    >
      <Users className="h-4 w-4 shrink-0 text-muted-foreground" aria-hidden="true" />
      <span className="truncate" dir="auto">
        {team.label}
      </span>
    </button>
  );

  return (
    <div className="space-y-3">
      {shown.length > 0 && (
        <div className="flex flex-wrap gap-2" role="group" aria-label={t("teamLibraries.teams")}>
          {shown.map(chip)}
        </div>
      )}
      {canSearch && (
        <div className="max-w-md space-y-2">
          <label htmlFor={searchId} className="text-sm font-medium text-foreground">
            {t("teamLibraries.findOther")}
          </label>
          <Input
            id={searchId}
            type="search"
            value={search}
            onChange={(e) => setSearch(e.target.value)}
            data-testid="team-library-search"
          />
          {others.length > 0 && <div className="flex flex-wrap gap-2">{others.map(chip)}</div>}
          {debounced.trim() !== "" && found.isSuccess && others.length === 0 && (
            <p className="text-sm text-muted-foreground" role="status">
              {t("documentLibrary.noTeamFound")}
            </p>
          )}
          {found.isError && (
            <p className="text-sm text-destructive" role="alert">
              {t("teamLibraries.searchFailed")}
            </p>
          )}
        </div>
      )}
    </div>
  );
}
