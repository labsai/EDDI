import { useState } from "react";
import { useTranslation } from "react-i18next";
import { useReportInvalid } from "./editor-validity";
import type { HttpCall } from "./apicalls-types";

/** A JSON object, `undefined` for empty text, or the reason it is neither. */
function parseSchema(text: string): { ok: true; value: Record<string, unknown> | undefined } | { ok: false } {
  if (text.trim() === "") return { ok: true, value: undefined };
  try {
    const parsed: unknown = JSON.parse(text);
    if (typeof parsed === "object" && parsed !== null && !Array.isArray(parsed)) {
      return { ok: true, value: parsed as Record<string, unknown> };
    }
  } catch {
    // Reported below like any other text that is not an object.
  }
  return { ok: false };
}

function formatSchema(schema: HttpCall["argumentSchema"]): string {
  return schema ? JSON.stringify(schema, null, 2) : "";
}

/**
 * The text of a call's argument schema. Held by the call's editor, not by the
 * collapsible section that shows it: closing the section must neither drop what
 * was typed nor the report that it cannot be saved.
 */
export function useArgumentSchemaDraft(call: HttpCall, onChange: (call: HttpCall) => void) {
  const { t } = useTranslation();
  const stored = formatSchema(call.argumentSchema);
  const [draft, setDraft] = useState(stored);
  // The stored schema this draft belongs to: when it changes by any other way
  // than typing here (a reset, a version switch) the text follows it.
  const [seen, setSeen] = useState(stored);
  if (seen !== stored) {
    setSeen(stored);
    setDraft(stored);
  }
  const error = parseSchema(draft).ok
    ? null
    : t("apiCallsEditor.argumentSchemaInvalid", "This is not a JSON object. Fix it or empty the field before saving.");
  useReportInvalid(error, "argument-schema");

  const edit = (text: string) => {
    setDraft(text);
    const parsed = parseSchema(text);
    if (!parsed.ok) return;
    setSeen(formatSchema(parsed.value));
    onChange({ ...call, argumentSchema: parsed.value });
  };

  return { draft, error, edit };
}
