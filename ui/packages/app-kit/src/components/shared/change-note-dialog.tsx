import { useRef, useState, type RefObject } from "react";
import * as DialogPrimitive from "@radix-ui/react-dialog";
import { useTranslation } from "react-i18next";
import { Button } from "@eddi/ui";
import { isMissingChangeNote } from "../../lib/api-client";
import { changeNoteProblemText, noteLength } from "../../lib/change-note-state";
import { ChangeNoteField } from "./change-note-field";

/** The server's default, for a refusal that names no limit. */
const DEFAULT_MAX_LENGTH = 280;

export interface ChangeNoteDialogProps {
  /** The server's refusal while a reason is wanted, else null (closed). */
  refusal: string | null;
  /** What was typed last, to start from. */
  typed: RefObject<string>;
  onCancel: () => void;
  onConfirm: (note: string) => void;
}

/**
 * The dialog of {@link ChangeNotePrompt}, a module of its own so that it is
 * loaded at the first refusal and not with the app. A Radix dialog because it can
 * open over another one that is still waiting for its request: only a nested
 * Radix layer gets focus and clicks there.
 */
export function ChangeNoteDialog({ refusal, typed, onCancel, onConfirm }: ChangeNoteDialogProps) {
  const { t } = useTranslation();
  // The deployment's limit, as the last refusal that named one said it: the
  // refusal of a credential names none, and must not shorten the reason.
  const limit = useRef(DEFAULT_MAX_LENGTH);
  const named = Number(/(?:at most|longer than) (\d+) characters/.exec(refusal ?? "")?.[1]);
  if (named) limit.current = named;
  return (
    <DialogPrimitive.Root open={refusal !== null} onOpenChange={(open) => !open && onCancel()}>
      <DialogPrimitive.Portal>
        <DialogPrimitive.Overlay data-continues-action className="fixed inset-0 z-[110] bg-black/50" />
        <DialogPrimitive.Content
          className="fixed inset-x-0 top-[50%] z-[110] mx-auto max-h-[calc(100dvh-2rem)] w-[calc(100%-2rem)] max-w-md translate-y-[-50%] overflow-y-auto rounded-xl border border-border bg-card p-5 shadow-lg"
          // A click that missed the panel must not throw away what was typed, nor the change.
          onInteractOutside={(e) => e.preventDefault()}
          data-testid="change-note-prompt"
          data-continues-action
        >
          <DialogPrimitive.Title className="text-lg font-semibold text-foreground">
            {t("changeNote.promptTitle", "Why are you making this change?")}
          </DialogPrimitive.Title>
          <DialogPrimitive.Description className="mt-1 text-sm text-muted-foreground">
            {t("changeNote.promptText", "This deployment records a reason with every configuration change.")}
          </DialogPrimitive.Description>
          {refusal !== null && (
            <PromptBody refusal={refusal} maxLength={limit.current} typed={typed} onCancel={onCancel} onConfirm={onConfirm} />
          )}
        </DialogPrimitive.Content>
      </DialogPrimitive.Portal>
    </DialogPrimitive.Root>
  );
}

function PromptBody({
  refusal,
  maxLength,
  typed,
  onCancel,
  onConfirm,
}: {
  refusal: string;
  maxLength: number;
  typed: RefObject<string>;
  onCancel: () => void;
  onConfirm: (note: string) => void;
}) {
  const { t } = useTranslation();
  const [value, setValue] = useState(() => typed.current);
  const [refused, setRefused] = useState(false);
  const inputRef = useRef<HTMLInputElement>(null);
  const length = noteLength(value);
  const problem = length === 0 ? "missing" : length > maxLength ? "tooLong" : null;

  function submit() {
    if (problem) {
      setRefused(true);
      inputRef.current?.focus();
      return;
    }
    onConfirm(value);
  }

  return (
    <div className="mt-4 space-y-4">
      {!isMissingChangeNote(refusal) && (
        <p className="text-sm text-destructive" role="alert" data-testid="change-note-refused">
          {refusal.includes("credentials")
            ? t("changeNote.refusedCredential", "That reason looks like it contains a password or key. Describe the change without it.")
            : refusal.includes("longer than")
              ? changeNoteProblemText(t, { problem: "tooLong", maxLength })
              : refusal}
        </p>
      )}
      <ChangeNoteField
        note={{
          mode: "required",
          maxLength,
          value,
          setValue,
          problem,
          showProblem: problem === "tooLong" || (problem === "missing" && refused),
          inputRef,
        }}
        onEnter={submit}
      />
      <div className="flex justify-end gap-2">
        <Button variant="outline" onClick={onCancel} data-testid="change-note-cancel">
          {t("common.cancel", "Cancel")}
        </Button>
        <Button onClick={submit} data-testid="change-note-confirm">
          {t("changeNote.promptConfirm", "Continue")}
        </Button>
      </div>
    </div>
  );
}
