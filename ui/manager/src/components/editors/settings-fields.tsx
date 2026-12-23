import { useId, useState, type ReactNode } from "react";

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
  defaultOpen = false,
  forceOpen = false,
  testId,
  children,
}: {
  label: string;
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
      <summary className="cursor-pointer text-xs font-medium text-foreground">{label}</summary>
      <div className="mt-3 space-y-3">{children}</div>
    </details>
  );
}
