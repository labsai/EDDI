import { useEffect, useRef, useState, type ClipboardEvent, type CSSProperties } from "react";
import { useTranslation } from "react-i18next";
import { Eye, EyeOff } from "lucide-react";
import { cn } from "../../lib/utils";

/**
 * A secret's value: a password box, or — for a value whose line breaks matter —
 * a text area.
 *
 * A PEM signing certificate (the private key followed by the certificate
 * chain) is the case that made this necessary: an `<input>` drops every line
 * break of what is pasted into it, so the PEM was stored as one line and could
 * never be used, while the S/MIME form asked for exactly that text. Pasting
 * text that holds a line break switches to the text area by itself and keeps
 * the text as pasted; "Multi-line value" switches by hand. Hidden, the text
 * area masks its characters where the browser can (`-webkit-text-security`).
 *
 * The value is never trimmed here: a secret is compared byte for byte by
 * whatever consumes it.
 */
export interface SecretValueFieldProps {
  value: string;
  onChange: (value: string) => void;
  /** The `id` the field's `<label htmlFor>` points at. */
  id?: string;
  placeholder?: string;
  /** `data-testid` of the field; the line-break toggle gets `-multiline` after it. */
  testId: string;
  /** `data-testid` of the show/hide button (default: `testId` + `-eye`). */
  eyeTestId?: string;
  autoFocus?: boolean;
  /** Accessible name when no `<label htmlFor>` names the field. */
  ariaLabel?: string;
}

const MASKED: CSSProperties = { WebkitTextSecurity: "disc" } as CSSProperties;

export function SecretValueField({
  value,
  onChange,
  id,
  placeholder,
  testId,
  eyeTestId,
  autoFocus,
  ariaLabel,
}: SecretValueFieldProps) {
  const { t } = useTranslation();
  const [visible, setVisible] = useState(false);
  // A value that already holds a line break can only be shown as one.
  const [multiline, setMultiline] = useState(() => value.includes("\n"));
  const fieldRef = useRef<HTMLTextAreaElement & HTMLInputElement>(null);
  // Where the caret goes once the paste has turned the input into a text area:
  // React replaces the DOM node, so the focused input is gone and typing would
  // otherwise stop going into the field.
  const caretAfterPaste = useRef<number | null>(null);
  useEffect(() => {
    const caret = caretAfterPaste.current;
    if (!multiline || caret === null) return;
    caretAfterPaste.current = null;
    fieldRef.current?.focus();
    fieldRef.current?.setSelectionRange(caret, caret);
  }, [multiline]);
  // Cleared by the host (a form reset): start over as a hidden single line. Not
  // while the person is editing: emptying the text area by hand keeps it.
  useEffect(() => {
    if (value === "" && document.activeElement !== fieldRef.current) {
      setMultiline(false);
      setVisible(false);
    }
  }, [value]);

  const onPaste = (e: ClipboardEvent<HTMLInputElement>) => {
    const pasted = e.clipboardData.getData("text/plain") || e.clipboardData.getData("text");
    if (!/[\r\n]/.test(pasted)) return;
    e.preventDefault();
    const input = e.currentTarget;
    const start = input.selectionStart ?? value.length;
    const end = input.selectionEnd ?? value.length;
    // A key copied with a line break around it (a triple-click, a terminal, a
    // password manager's copy button) is still one line: it is inserted without
    // the breaks, as the input always did, or it would be stored as "sk-…\n" and
    // fail every call. Only a break INSIDE the text (a PEM) makes it multi-line,
    // and then it is kept exactly as pasted.
    const core = pasted.replace(/^[\r\n]+|[\r\n]+$/g, "");
    if (!/[\r\n]/.test(core)) {
      onChange(value.slice(0, start) + core + value.slice(end));
      return;
    }
    onChange(value.slice(0, start) + pasted + value.slice(end));
    caretAfterPaste.current = start + pasted.length;
    setMultiline(true);
  };

  const eyeLabel = visible ? t("secrets.hideValue", "Hide value") : t("secrets.showValue", "Show value");
  const common = {
    ref: fieldRef,
    id,
    value,
    placeholder,
    autoFocus,
    "aria-label": ariaLabel,
    "data-testid": testId,
    autoComplete: "off",
    spellCheck: false,
  } as const;

  return (
    <div>
      <div className="relative">
        {multiline ? (
          <textarea
            {...common}
            rows={6}
            onChange={(e) => onChange(e.target.value)}
            style={visible ? undefined : MASKED}
            className="w-full rounded-lg border border-input bg-background py-2 pe-10 ps-3 font-mono text-xs text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-primary/50"
          />
        ) : (
          <input
            {...common}
            type={visible ? "text" : "password"}
            onChange={(e) => onChange(e.target.value)}
            onPaste={onPaste}
            autoComplete="new-password"
            className="h-9 w-full rounded-lg border border-input bg-background pe-10 ps-3 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-primary/50"
          />
        )}
        <button
          type="button"
          onClick={() => setVisible(!visible)}
          className={cn(
            "absolute inset-e-3 text-muted-foreground hover:text-foreground",
            multiline ? "top-2" : "top-1/2 -translate-y-1/2",
          )}
          aria-label={eyeLabel}
          title={eyeLabel}
          data-testid={eyeTestId ?? `${testId}-eye`}
        >
          {visible ? <Eye className="h-4 w-4" aria-hidden="true" /> : <EyeOff className="h-4 w-4" aria-hidden="true" />}
        </button>
      </div>
      <label className="mt-1.5 flex items-center gap-2 text-xs text-muted-foreground">
        <input
          type="checkbox"
          checked={multiline}
          // Back to one line would drop the breaks the value holds.
          disabled={multiline && value.includes("\n")}
          onChange={(e) => setMultiline(e.target.checked)}
          data-testid={`${testId}-multiline`}
        />
        <span>
          {t("secrets.multiLineValue", "Multi-line value")}
          <span className="ms-1 text-muted-foreground/70">
            {t("secrets.multiLineValueHint", "(keeps line breaks, e.g. a PEM key and certificate)")}
          </span>
        </span>
      </label>
    </div>
  );
}
