import { useId, useMemo, useState } from "react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { Button } from "@eddi/ui";
import { AccessibleDialog } from "../ui/accessible-dialog";
import { Input } from "../ui/input";
import { useDebounce } from "../../hooks/use-debounce";
import { useMoveLibraryDocument, useTeamSearch } from "../../hooks/use-document-library";
import { teamLabel, type LibraryDocument } from "../../lib/api/document-library";
import type { SpaceInfo } from "../../lib/api/workspaces";
import { libraryErrorText } from "../../lib/document-library-text";

interface MoveDocumentDialogProps {
  doc: LibraryDocument;
  teams: readonly Pick<SpaceInfo, "id" | "label">[];
  isAdmin: boolean;
  onClose: () => void;
  onMoved: () => void;
}

/**
 * Moves a team document to another team: one the person is in, or, for an
 * administrator, any team the directory knows. A team is picked from a list and
 * never typed freely, because the API accepts any group path and would file the
 * document under a misspelled team.
 */
export function MoveDocumentDialog({ doc, teams, isAdmin, onClose, onMoved }: MoveDocumentDialogProps) {
  const { t } = useTranslation();
  const searchId = useId();
  const groupName = useId();
  const [search, setSearch] = useState("");
  const [target, setTarget] = useState<{ id: string; label: string } | null>(null);
  const [error, setError] = useState<string | null>(null);
  const found = useTeamSearch(useDebounce(search, 300), isAdmin);
  const move = useMoveLibraryDocument();

  const choices = useMemo(() => {
    const byId = new Map<string, string>();
    if (target) byId.set(target.id, target.label);
    for (const team of teams) byId.set(team.id, team.label);
    for (const match of found.data ?? []) byId.set(match.subject, match.label);
    byId.delete(doc.team ?? "");
    return [...byId].map(([id, label]) => ({ id, label }));
  }, [teams, found.data, target, doc.team]);

  const from = teamLabel(doc.team ?? "");

  // Closing does not stop the request, and would drop its success report.
  const close = () => {
    if (!move.isPending) onClose();
  };

  const submit = () => {
    if (!target) return;
    setError(null);
    move.mutate(
      { doc, toTeam: target.id },
      {
        onSuccess: () => {
          toast.success(t("documentLibrary.moved", { title: doc.title, team: target.label }));
          onMoved();
        },
        onError: (err) => setError(libraryErrorText(t, err, "move", doc.team)),
      },
    );
  };

  return (
    <AccessibleDialog open onClose={close} showClose={!move.isPending} title={t("documentLibrary.moveTitle")} testId="library-move-dialog">
      <form
        className="space-y-4 p-5"
        onSubmit={(e) => {
          e.preventDefault();
          submit();
        }}
      >
        <p className="text-sm text-muted-foreground" dir="auto">
          {t("documentLibrary.moveIntro", { title: doc.title, team: from })}
        </p>
        {isAdmin && (
          <div className="space-y-1">
            <label htmlFor={searchId} className="text-sm font-medium text-foreground">
              {t("documentLibrary.findTeam")}
            </label>
            <Input id={searchId} type="search" value={search} onChange={(e) => setSearch(e.target.value)} />
          </div>
        )}
        {choices.length === 0 ? (
          <p className="text-sm text-muted-foreground" role="status" data-testid="library-move-none">
            {isAdmin ? (search.trim() && !found.isFetching ? t("documentLibrary.noTeamFound") : t("documentLibrary.searchForTeam")) : t("documentLibrary.noOtherTeam")}
          </p>
        ) : (
          <fieldset className="space-y-1">
            <legend className="mb-1 text-sm font-medium text-foreground">{t("documentLibrary.moveTo")}</legend>
            {choices.map((choice) => (
              <label key={choice.id} className="flex cursor-pointer items-center gap-2 rounded-lg border border-border px-3 py-2 text-sm hover:bg-muted/50">
                <input
                  type="radio"
                  name={groupName}
                  checked={target?.id === choice.id}
                  onChange={() => setTarget(choice)}
                  className="accent-primary"
                  data-testid={`library-move-target-${choice.id}`}
                />
                <span className="min-w-0 break-words" dir="auto">
                  {choice.label}
                </span>
              </label>
            ))}
          </fieldset>
        )}
        {target && (
          <p className="rounded-lg bg-muted/50 p-3 text-xs text-foreground" data-testid="library-move-effect">
            {t("documentLibrary.moveEffect", { to: target.label, from })}
          </p>
        )}
        {error && (
          <p className="text-sm text-destructive" role="alert">
            {error}
          </p>
        )}
        <div className="flex justify-end gap-2">
          <Button type="button" variant="outline" onClick={close} disabled={move.isPending} data-testid="library-move-cancel">
            {t("common.cancel", "Cancel")}
          </Button>
          <Button type="submit" disabled={!target || move.isPending} data-testid="library-move-submit">
            {t("documentLibrary.moveSubmit")}
          </Button>
        </div>
      </form>
    </AccessibleDialog>
  );
}
