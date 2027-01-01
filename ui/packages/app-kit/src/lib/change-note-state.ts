import type { RefObject } from "react";
import type { TFunction } from "i18next";
import type { ChangeInfo } from "./api/change-note";

/** The state behind a "Reason for this change" field. */
export interface ChangeNoteState {
  /** `off` also while the deployment's rules are unknown: nothing is offered then. */
  mode: "off" | "optional" | "required";
  maxLength: number;
  value: string;
  setValue: (value: string) => void;
  /** Why a save would be refused right now. */
  problem: "missing" | "tooLong" | null;
  /** Whether to show `problem`: at once for a length, after a refused save for a missing reason. */
  showProblem: boolean;
  /** Called by a save: false, with the field marked and focused, when the reason will not do. */
  check: () => boolean;
  /** The change to send with one save: the reason, and a new changeset id. */
  change: () => ChangeInfo;
  /** After the save landed: the next one needs its own reason. */
  clear: () => void;
  inputRef: RefObject<HTMLInputElement | null>;
}

/** Why a save is refused for its reason, for the field and for a toast. */
export function changeNoteProblemText(t: TFunction, note: Pick<ChangeNoteState, "problem" | "maxLength">): string | null {
  if (note.problem === "missing") return t("changeNote.missing", "Say why you are making this change before saving.");
  if (note.problem === "tooLong") {
    return t("changeNote.tooLong", "The reason can be at most {{max}} characters long.", { max: note.maxLength });
  }
  return null;
}

/** The server counts code points, not UTF-16 units. */
export function noteLength(note: string): number {
  return [...note.trim()].length;
}
