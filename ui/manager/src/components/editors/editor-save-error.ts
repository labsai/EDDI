import { createContext, useContext } from "react";

/**
 * The text of the last failed save, as the shared editor layout shows it at
 * the top. A form editor reads it to put a server refusal that names one of its
 * fields next to that field as well (the LLM task's `documents` section does).
 * Undefined while there is none, and outside a layout.
 */
export const EditorSaveErrorContext = createContext<string | undefined>(undefined);

export function useEditorSaveError(): string | undefined {
  return useContext(EditorSaveErrorContext);
}
