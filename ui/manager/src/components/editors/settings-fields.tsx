import { useEffect, useId, useState, type ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { Plus, X } from "lucide-react";
import { Button } from "@eddi/ui";
import { isImeComposing } from "@eddi/app-kit/lib/ime";
import { parseIsoDurationMs } from "@eddi/app-kit/lib/hitl-config";

/** The control style shared by the agent-settings sections. */
export const settingsFieldClass =
  "w-full rounded-md border border-input bg-background px-2 py-1.5 text-xs text-foreground focus:outline-none focus-visible:ring-2 focus-visible:ring-ring aria-[invalid=true]:border-destructive disabled:opacity-60";

/** A muted explanation under a heading or a field. */
export function SettingsHint({ id, children }: { id?: string; children: ReactNode }) {
  return (
    <p id={id} className="text-[10px] leading-relaxed text-muted-foreground">
      {children}
    </p>
  );
}

/** The message of a value that cannot be saved. */
export function SettingsError({ id, testId, children }: { id?: string; testId?: string; children: ReactNode }) {
  return (
    <p id={id} role="alert" className="mt-1 text-[10px] text-destructive" data-testid={testId}>
      {children}
    </p>
  );
}

/** A switch with its explanation underneath, announced together. */
export function CheckField({
  label,
  hint,
  checked,
  onChange,
  disabled,
  testId,
}: {
  label: string;
  hint?: ReactNode;
  checked: boolean;
  onChange: (checked: boolean) => void;
  disabled?: boolean;
  testId: string;
}) {
  const id = useId();
  return (
    <div className="flex items-start gap-2">
      <input
        id={id}
        type="checkbox"
        checked={checked}
        onChange={(e) => onChange(e.target.checked)}
        disabled={disabled}
        aria-describedby={hint ? `${id}-hint` : undefined}
        className="mt-0.5 h-3.5 w-3.5 shrink-0 rounded border-input accent-primary"
        data-testid={testId}
      />
      <div className="min-w-0 space-y-0.5">
        <label htmlFor={id} className="block text-xs font-medium text-foreground">
          {label}
        </label>
        {hint && <SettingsHint id={`${id}-hint`}>{hint}</SettingsHint>}
      </div>
    </div>
  );
}

/** `0.9` ↔ `90` without the tail binary fractions leave (`0.07 * 100`). */
const scaled = (value: number, factor: number) => Number((value * factor).toPrecision(12));

/**
 * A number that may be left out: an empty box is `undefined`, the default the
 * placeholder names. What is typed stays on screen and goes to the caller as it
 * is, so a value out of range can be flagged instead of being changed.
 */
export function NumberField({
  label,
  hint,
  value,
  onChange,
  percent = false,
  factor = percent ? 100 : 1,
  describedBy,
  placeholder,
  min,
  max,
  step = 1,
  disabled,
  error,
  testId,
}: {
  label: string;
  hint?: ReactNode;
  value: number | null | undefined;
  onChange: (value: number | undefined) => void;
  /** Shows a 0..1 share as a percentage. */
  percent?: boolean;
  /** Shown value = stored value × this (0.001 shows milliseconds as seconds). */
  factor?: number;
  /** Ids of further text that describes the field. */
  describedBy?: string;
  /** The default, in the unit shown. */
  placeholder?: string;
  min?: number;
  max?: number;
  step?: number | "any";
  disabled?: boolean;
  error?: string | null;
  testId: string;
}) {
  const id = useId();
  const shown = value == null || Number.isNaN(value) ? "" : String(scaled(value, factor));
  const [text, setText] = useState(shown);
  // Follow the draft when it changes underneath, but not for the number just typed ("2.50").
  useEffect(() => setText((prev) => (prev !== "" && String(Number(prev)) === shown ? prev : shown)), [shown]);
  return (
    <div className="min-w-0">
      <label htmlFor={id} className="mb-0.5 block text-[10px] text-muted-foreground">
        {label}
      </label>
      <input
        id={id}
        type="number"
        min={min}
        max={max}
        step={step}
        className={settingsFieldClass}
        value={text}
        placeholder={placeholder}
        onChange={(e) => {
          setText(e.target.value);
          onChange(e.target.value.trim() === "" ? undefined : scaled(Number(e.target.value), 1 / factor));
        }}
        disabled={disabled}
        aria-invalid={!!error}
        aria-describedby={[error && `${id}-error`, hint && `${id}-hint`, describedBy].filter(Boolean).join(" ") || undefined}
        data-testid={testId}
      />
      {error && (
        <SettingsError id={`${id}-error`} testId={`${testId}-error`}>
          {error}
        </SettingsError>
      )}
      {hint && <SettingsHint id={`${id}-hint`}>{hint}</SettingsHint>}
    </div>
  );
}

type DurationUnit = "D" | "H" | "M";

/** The amount and unit an ISO-8601 duration is shown as; an unreadable one keeps its text out of the box. */
function splitDuration(value: string | null | undefined): { amount: string; unit: DurationUnit } {
  if (!value) return { amount: "", unit: "D" };
  const single = /^P(?:([\d.-]*)D|T([\d.-]*)H|T([\d.-]*)M)$/i.exec(value.trim());
  if (single) {
    if (single[1] !== undefined) return { amount: single[1], unit: "D" };
    return single[2] !== undefined ? { amount: single[2], unit: "H" } : { amount: single[3]!, unit: "M" };
  }
  const minutes = (parseIsoDurationMs(value) ?? NaN) / 60_000;
  if (Number.isNaN(minutes)) return { amount: "", unit: "D" };
  if (minutes % 1440 === 0) return { amount: String(minutes / 1440), unit: "D" };
  return minutes % 60 === 0 ? { amount: String(minutes / 60), unit: "H" } : { amount: String(minutes), unit: "M" };
}

/** An ISO-8601 duration (`P3D`, `PT12H`) as an amount and a unit. */
export function DurationField({
  label,
  value,
  onChange,
  placeholder,
  disabled,
  error,
  testId,
}: {
  label: string;
  value: string | null | undefined;
  onChange: (value: string | undefined) => void;
  /** The default, as an ISO-8601 duration. */
  placeholder: string;
  disabled?: boolean;
  error?: string | null;
  testId: string;
}) {
  const { t } = useTranslation();
  const id = useId();
  const fallback = splitDuration(placeholder);
  const current = splitDuration(value);
  // The unit of an empty field is kept here: there is no value to carry it.
  const [emptyUnit, setEmptyUnit] = useState<DurationUnit>(fallback.unit);
  const unit = value ? current.unit : emptyUnit;
  const write = (amount: string, u: DurationUnit) => onChange(amount.trim() === "" ? undefined : u === "D" ? `P${amount}D` : `PT${amount}${u}`);
  return (
    <div className="min-w-0">
      <label htmlFor={id} className="mb-0.5 block text-[10px] text-muted-foreground">
        {label}
      </label>
      <div className="flex gap-1.5">
        <input
          id={id}
          type="number"
          min={0}
          step={1}
          className={settingsFieldClass}
          value={current.amount}
          placeholder={unit === fallback.unit ? fallback.amount : undefined}
          onChange={(e) => {
            setEmptyUnit(unit);
            write(e.target.value, unit);
          }}
          disabled={disabled}
          aria-invalid={!!error}
          aria-describedby={error ? `${id}-error` : undefined}
          data-testid={testId}
        />
        <select
          className={`${settingsFieldClass} !w-auto`}
          value={unit}
          onChange={(e) => {
            const next = e.target.value as DurationUnit;
            setEmptyUnit(next);
            if (current.amount) write(current.amount, next);
          }}
          disabled={disabled}
          aria-label={t("agentDetail.fields.unitOf", "Unit of {{field}}", { field: label })}
          data-testid={`${testId}-unit`}
        >
          <option value="D">{t("agentDetail.fields.days", "days")}</option>
          <option value="H">{t("agentDetail.fields.hours", "hours")}</option>
          {unit === "M" && <option value="M">{t("agentDetail.fields.minutes", "minutes")}</option>}
        </select>
      </div>
      {error && (
        <SettingsError id={`${id}-error`} testId={`${testId}-error`}>
          {error}
        </SettingsError>
      )}
    </div>
  );
}

/** A set of named choices, each a checkbox. */
export function CheckList({
  legend,
  hint,
  options,
  selected,
  onChange,
  disabled,
  error,
  testId,
}: {
  legend: string;
  hint?: ReactNode;
  options: { value: string; label: string }[];
  selected: string[];
  onChange: (selected: string[]) => void;
  disabled?: boolean;
  error?: string | null;
  testId: string;
}) {
  const id = useId();
  return (
    <fieldset
      className="min-w-0 space-y-1"
      aria-describedby={[error && `${id}-error`, hint && `${id}-hint`].filter(Boolean).join(" ") || undefined}
      data-testid={testId}
    >
      <legend className="text-[10px] text-muted-foreground">{legend}</legend>
      <div className="flex flex-wrap gap-x-4 gap-y-1">
        {options.map((o) => (
          <label key={o.value} className="inline-flex items-center gap-1.5 text-xs text-foreground">
            <input
              type="checkbox"
              checked={selected.includes(o.value)}
              onChange={(e) => onChange(e.target.checked ? [...selected, o.value] : selected.filter((v) => v !== o.value))}
              disabled={disabled}
              className="h-3.5 w-3.5 rounded border-input accent-primary"
              data-testid={`${testId}-${o.value}`}
            />
            {o.label}
          </label>
        ))}
      </div>
      {error && (
        <SettingsError id={`${id}-error`} testId={`${testId}-error`}>
          {error}
        </SettingsError>
      )}
      {hint && <SettingsHint id={`${id}-hint`}>{hint}</SettingsHint>}
    </fieldset>
  );
}

/** Adds a name to a list on Enter, on the button and when the box loses focus. */
export function AddBox({
  label,
  placeholder,
  normalize = (s) => s,
  onAdd,
  testId,
}: {
  label: string;
  placeholder: string;
  normalize?: (text: string) => string;
  onAdd: (name: string) => void;
  testId: string;
}) {
  const { t } = useTranslation();
  const [text, setText] = useState("");
  function add() {
    const name = normalize(text.trim());
    if (name) onAdd(name);
    setText("");
  }
  return (
    <div className="flex gap-2">
      <input
        className={`${settingsFieldClass} font-mono`}
        dir="ltr"
        value={text}
        onChange={(e) => setText(e.target.value)}
        onKeyDown={(e) => {
          if (e.key !== "Enter" || isImeComposing(e)) return;
          e.preventDefault();
          add();
        }}
        onBlur={add}
        aria-label={label}
        placeholder={placeholder}
        data-testid={`${testId}-input`}
      />
      <Button type="button" size="sm" variant="outline" onClick={add} data-testid={`${testId}-add`}>
        <Plus className="h-3.5 w-3.5" aria-hidden="true" />
        {t("common.add", "Add")}
      </Button>
    </div>
  );
}

/** The cross that removes one entry of a list. */
export function RemoveButton({ item, onClick, testId }: { item: string; onClick: () => void; testId: string }) {
  const { t } = useTranslation();
  return (
    <button
      type="button"
      onClick={onClick}
      className="shrink-0 rounded p-1 text-muted-foreground hover:text-destructive focus:outline-none focus-visible:ring-2 focus-visible:ring-ring"
      aria-label={t("common.removeItem", { item, defaultValue: "Remove {{item}}" })}
      data-testid={testId}
    >
      <X className="h-3.5 w-3.5" aria-hidden="true" />
    </button>
  );
}

/** A titled group of related settings. */
export function SettingsGroup({ title, hint, children, testId }: { title: string; hint?: ReactNode; children: ReactNode; testId?: string }) {
  return (
    <fieldset className="min-w-0 space-y-3 rounded-lg border border-border p-3" data-testid={testId}>
      <legend className="px-1 text-xs font-medium text-foreground">{title}</legend>
      {hint && <SettingsHint>{hint}</SettingsHint>}
      {children}
    </fieldset>
  );
}

/**
 * Settings most people never need, folded away. `forceOpen` keeps them on screen
 * while one of them holds a value that blocks the save.
 */
export function AdvancedSettings({
  label,
  labelLtr = false,
  note,
  defaultOpen = false,
  forceOpen = false,
  testId,
  children,
}: {
  label: string;
  /** For a label that is a technical name. */
  labelLtr?: boolean;
  /** Said after the label, in muted text. */
  note?: string;
  defaultOpen?: boolean;
  forceOpen?: boolean;
  testId?: string;
  children: ReactNode;
}) {
  const [open, setOpen] = useState(defaultOpen);
  return (
    <details
      className="rounded-lg border border-border p-3"
      open={open || forceOpen}
      onToggle={(e) => setOpen(e.currentTarget.open)}
      data-testid={testId}
    >
      <summary className="cursor-pointer text-xs font-medium text-foreground">
        {labelLtr ? (
          <code dir="ltr" className="break-all">
            {label}
          </code>
        ) : (
          label
        )}
        {note && <span className="ms-2 text-[10px] font-normal text-muted-foreground">{note}</span>}
      </summary>
      <div className="mt-3 space-y-3">{children}</div>
    </details>
  );
}
