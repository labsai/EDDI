import { useEffect, useRef, useState, type InputHTMLAttributes } from "react";
import { parseHttpCodeList } from "./editor-value-utils";

export interface CodeListInputProps
  extends Omit<InputHTMLAttributes<HTMLInputElement>, "value" | "onChange" | "type"> {
  /** The stored list. */
  value: readonly number[];
  /** Called with the list the text parses to, on every change (`[]` for none). */
  onChange: (codes: number[]) => void;
}

/** The whole numbers of a comma-separated text, in order; anything else is skipped. */
function parseCodeList(raw: string): number[] {
  return parseHttpCodeList(raw) ?? [];
}

function format(codes: readonly number[]): string {
  return codes.join(", ");
}

function sameList(a: readonly number[], b: readonly number[]): boolean {
  return a.length === b.length && a.every((code, i) => code === b[i]);
}

/**
 * A comma-separated list of numbers (HTTP status codes) that keeps what the
 * user is typing.
 *
 * These fields used to render `value={codes.join(", ")}` and parse every
 * keystroke straight back into the list. "200," parses to the same list as
 * "200", so the re-rendered field dropped the comma (and a space after it the
 * same way), and the next digits joined the first code: typing `200, 404`
 * stored the single code 200404. Here the text is local state, as in
 * `NumberInput`; the parsed list is still reported on every change, so a save
 * while the field has focus stores what it shows. Only a change of `value`
 * that did not come from this field (a reset, a version switch) replaces the
 * text, and leaving the field tidies it to the stored list.
 */
export function CodeListInput({ value, onChange, onBlur, ...rest }: CodeListInputProps) {
  const [draft, setDraft] = useState(() => format(value));
  // The last list this field reported: a `value` equal to it is our own echo
  // and must not overwrite the text being typed.
  const reported = useRef<readonly number[]>(value);

  useEffect(() => {
    if (!sameList(value, reported.current)) {
      reported.current = value;
      setDraft(format(value));
    }
  }, [value]);

  return (
    <input
      {...rest}
      type="text"
      value={draft}
      onChange={(e) => {
        const raw = e.target.value;
        setDraft(raw);
        const parsed = parseCodeList(raw);
        reported.current = parsed;
        onChange(parsed);
      }}
      onBlur={(e) => {
        setDraft(format(parseCodeList(draft)));
        onBlur?.(e);
      }}
    />
  );
}
