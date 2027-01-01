import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { newChange } from "@eddi/app-kit/lib/api/change-note";
import { noteLength, type ChangeNoteState } from "@eddi/app-kit/lib/change-note-state";
import { useSpaces } from "./use-spaces";

/**
 * The "Reason for this change" of one editor, following the deployment's rules
 * (`eddi.config-changes.note.mode`), which `GET /workspaces` answers. A reason
 * belongs to what it was typed for: another `resourceId` starts empty.
 */
export function useChangeNote(resourceId?: string): ChangeNoteState {
  const rules = useSpaces().changeNotes;
  const mode = rules?.mode ?? "off";
  const maxLength = rules?.maxLength ?? 0;
  const [value, setValue] = useState("");
  const [refused, setRefused] = useState(false);
  const inputRef = useRef<HTMLInputElement>(null);

  const length = noteLength(value);
  const problem =
    mode === "off" ? null : length > maxLength ? "tooLong" : mode === "required" && length === 0 ? "missing" : null;

  const check = useCallback(() => {
    if (problem === null) return true;
    setRefused(true);
    inputRef.current?.focus();
    return false;
  }, [problem]);
  const change = useCallback(() => newChange(mode === "off" ? undefined : value), [mode, value]);
  const clear = useCallback(() => {
    setValue("");
    setRefused(false);
  }, []);

  useEffect(() => clear(), [resourceId, clear]);

  return useMemo(
    () => ({
      mode,
      maxLength,
      value,
      setValue,
      problem,
      showProblem: problem === "tooLong" || (problem === "missing" && refused),
      check,
      change,
      clear,
      inputRef,
    }),
    [mode, maxLength, value, problem, refused, check, change, clear],
  );
}
