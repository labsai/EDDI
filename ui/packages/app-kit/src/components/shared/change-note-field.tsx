import { useId } from "react";
import { useTranslation } from "react-i18next";
import { cn } from "../../lib/utils";
import { changeNoteProblemText, noteLength, type ChangeNoteState } from "../../lib/change-note-state";

/** The one-line reason for a change. Renders nothing where reasons are switched off. */
export function ChangeNoteField({
  note,
  disabled,
  onEnter,
  className,
  errorId,
}: {
  note: Omit<ChangeNoteState, "check" | "change" | "clear">;
  disabled?: boolean;
  onEnter?: () => void;
  className?: string;
  /** An element saying why the server refused this value, while that still applies. */
  errorId?: string;
}) {
  const { t } = useTranslation();
  const id = useId();
  if (note.mode === "off") return null;
  const problem = note.showProblem ? changeNoteProblemText(t, note) : null;
  const length = noteLength(note.value);

  return (
    <div className={cn("space-y-1", className)} data-testid="change-note">
      <div className="flex items-baseline justify-between gap-2">
        <label htmlFor={id} className="text-xs font-medium text-foreground">
          {note.mode === "required"
            ? t("changeNote.labelRequired", "Reason for this change (required)")
            : t("changeNote.labelOptional", "Reason for this change (optional)")}
        </label>
        {length > note.maxLength * 0.8 && (
          <span className={cn("text-xs", problem ? "text-destructive" : "text-muted-foreground")} dir="ltr">
            {length}/{note.maxLength}
          </span>
        )}
      </div>
      <input
        id={id}
        ref={note.inputRef}
        type="text"
        dir="auto"
        value={note.value}
        onChange={(e) => note.setValue(e.target.value)}
        onKeyDown={(e) => {
          if (e.key === "Enter" && onEnter && !e.nativeEvent.isComposing) {
            e.preventDefault();
            onEnter();
          }
        }}
        disabled={disabled}
        autoComplete="off"
        required={note.mode === "required"}
        aria-invalid={problem || errorId ? true : undefined}
        aria-describedby={errorId ? `${errorId} ${id}-hint` : `${id}-hint`}
        placeholder={t("changeNote.placeholder", "For example: lower the temperature for the support bot")}
        className={cn(
          "w-full rounded-lg border bg-background px-3 py-2 text-sm text-foreground placeholder:text-muted-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:opacity-50",
          problem || errorId ? "border-destructive" : "border-input",
        )}
        data-testid="change-note-input"
      />
      <p
        id={`${id}-hint`}
        className={cn("text-xs", problem ? "text-destructive" : "text-muted-foreground")}
        role={problem ? "alert" : undefined}
        data-testid={problem ? "change-note-problem" : undefined}
      >
        {problem ?? t("changeNote.hint", "Kept in the change history with your name. Do not enter passwords or keys.")}
      </p>
    </div>
  );
}
