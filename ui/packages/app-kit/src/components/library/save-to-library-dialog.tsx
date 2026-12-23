import { useId, useState } from "react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { Button } from "@eddi/ui";
import { AccessibleDialog } from "../ui/accessible-dialog";
import { Input } from "../ui/input";
import { useAddLibraryDocument, useLibraryTeams } from "../../hooks/use-document-library";
import { MAX_DOCUMENT_TITLE_CHARS, type LibraryDocument } from "../../lib/api/document-library";
import { libraryErrorText } from "../../lib/document-library-text";

interface SaveToLibraryDialogProps {
  conversationId: string;
  file: { storageRef: string; fileName: string };
  /** The chat's agent, for "only you, through this agent". */
  agentName?: string | null;
  /** The team to offer first (the library the person came from). */
  initialTeam?: string | null;
  onClose: () => void;
  onSaved?: (doc: LibraryDocument) => void;
}

/**
 * Saves a chat's file as a library document: its title and who can see it. The
 * backend takes files of the caller's own conversations only, each once.
 */
export function SaveToLibraryDialog({ conversationId, file, agentName, initialTeam = null, onClose, onSaved }: SaveToLibraryDialogProps) {
  const { t } = useTranslation();
  const titleId = useId();
  const groupName = useId();
  const { teams } = useLibraryTeams();
  const [title, setTitle] = useState(file.fileName);
  const [destination, setDestination] = useState<string>(initialTeam ?? "self");
  const [error, setError] = useState<string | null>(null);
  const add = useAddLibraryDocument();

  const choices = [
    { id: "self", label: agentName ? t("documentLibrary.visibility.self", { agent: agentName }) : t("documentLibrary.visibility.selfUnknown") },
    { id: "global", label: t("documentLibrary.visibility.global") },
    ...teams.map((team) => ({ id: team.id, label: t("documentLibrary.visibility.team", { team: team.label }) })),
  ];
  const isTeam = destination !== "self" && destination !== "global";

  // Closing does not stop the request, and would drop its success report.
  const close = () => {
    if (!add.isPending) onClose();
  };

  const submit = () => {
    setError(null);
    add.mutate(
      {
        conversationId,
        storageRef: file.storageRef,
        ...(title.trim() ? { title: title.trim() } : {}),
        ...(isTeam ? { team: destination } : { scope: destination as "self" | "global" }),
      },
      {
        onSuccess: (doc) => {
          toast.success(t("documentLibrary.saved", { title: doc.title }));
          onSaved?.(doc);
          onClose();
        },
        onError: (err) => setError(libraryErrorText(t, err, "save", isTeam ? destination : null)),
      },
    );
  };

  return (
    <AccessibleDialog open onClose={close} showClose={!add.isPending} title={t("documentLibrary.saveTitle")} testId="save-to-library-dialog">
      <form
        className="space-y-4 p-5"
        onSubmit={(e) => {
          e.preventDefault();
          submit();
        }}
      >
        <div className="space-y-1">
          <label htmlFor={titleId} className="text-sm font-medium text-foreground">
            {t("documentLibrary.saveName")}
          </label>
          <Input
            id={titleId}
            value={title}
            maxLength={MAX_DOCUMENT_TITLE_CHARS}
            placeholder={file.fileName}
            onChange={(e) => setTitle(e.target.value)}
            dir="auto"
            data-testid="save-to-library-title"
          />
        </div>
        <fieldset className="space-y-1">
          <legend className="mb-1 text-sm font-medium text-foreground">{t("documentLibrary.fields.visibleTo")}</legend>
          {choices.map((choice) => (
            <label key={choice.id} className="flex cursor-pointer items-center gap-2 rounded-lg border border-border px-3 py-2 text-sm hover:bg-muted/50">
              <input
                type="radio"
                name={groupName}
                checked={destination === choice.id}
                onChange={() => setDestination(choice.id)}
                className="accent-primary"
                data-testid={`save-to-library-choice-${choice.id}`}
              />
              <span className="min-w-0 break-words" dir="auto">
                {choice.label}
              </span>
            </label>
          ))}
        </fieldset>
        <p className="text-xs text-muted-foreground">{isTeam ? t("documentLibrary.saveTeamNote") : t("documentLibrary.saveNote")}</p>
        {error && (
          <p className="text-sm text-destructive" role="alert" data-testid="save-to-library-error">
            {error}
          </p>
        )}
        <div className="flex justify-end gap-2">
          <Button type="button" variant="outline" onClick={close} disabled={add.isPending} data-testid="save-to-library-cancel">
            {t("common.cancel", "Cancel")}
          </Button>
          <Button type="submit" disabled={add.isPending} data-testid="save-to-library-submit">
            {t("documentLibrary.saveSubmit")}
          </Button>
        </div>
      </form>
    </AccessibleDialog>
  );
}
