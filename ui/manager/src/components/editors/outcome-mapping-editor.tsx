import { useId, type ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { Plus, X } from "lucide-react";
import { Button } from "@eddi/ui";
import { isImeComposing } from "@eddi/app-kit/lib/ime";
import { SettingsError, settingsFieldClass } from "./settings-fields";

/**
 * A map of names to outcomes (`healthConfig.outcomes`, `healthConfig.outcomeEvents`).
 *
 * A name is added first and its outcome chosen in the row that appears. The text
 * in the add box belongs to the caller, for the reason `ChipInput` gives: a name
 * typed but not added must not be lost silently by a save. It is also added when
 * the box loses focus; a name that cannot be saved stays in the box, with why.
 */
export function OutcomeMappingEditor({
  entries,
  onChange,
  options,
  newValue,
  pending,
  onPendingChange,
  pendingError,
  rowError,
  nameLabel,
  placeholder,
  disabled,
  empty,
  testId,
}: {
  entries: Record<string, string>;
  onChange: (next: Record<string, string>) => void;
  options: { value: string; label: string }[];
  /** The outcome a new row starts with; `""` makes the person choose one. */
  newValue: string;
  pending: string;
  onPendingChange: (pending: string) => void;
  /** Why the pending name cannot be added, or null. */
  pendingError: string | null;
  rowError: (name: string) => string | null;
  nameLabel: string;
  placeholder: string;
  disabled?: boolean;
  empty: ReactNode;
  testId: string;
}) {
  const { t } = useTranslation();
  const id = useId();
  const rows = Object.entries(entries);

  function add() {
    const name = pending.trim();
    if (!name || pendingError) return;
    onChange({ ...entries, [name]: newValue });
    onPendingChange("");
  }

  function remove(name: string) {
    const next = { ...entries };
    delete next[name];
    onChange(next);
  }

  return (
    <div className="space-y-2" data-testid={testId}>
      {rows.length === 0 ? (
        <p className="text-[10px] text-muted-foreground">{empty}</p>
      ) : (
        <ul className="space-y-2">
          {rows.map(([name, outcome], i) => {
            const problem = rowError(name);
            const errorId = `${id}-row-${i}`;
            const known = options.some((o) => o.value === outcome);
            return (
              <li key={name}>
                <div className="flex flex-wrap items-center gap-2">
                  <code dir="ltr" className="min-w-0 flex-1 basis-40 break-all rounded bg-muted px-1.5 py-1 text-xs">
                    {name}
                  </code>
                  <select
                    className={`${settingsFieldClass} !w-auto min-w-36 flex-1 sm:flex-none`}
                    value={outcome}
                    onChange={(e) => onChange({ ...entries, [name]: e.target.value })}
                    disabled={disabled}
                    aria-label={t("agentDetail.outcomes.outcomeFor", "Outcome of {{name}}", { name })}
                    aria-invalid={!!problem}
                    aria-describedby={problem ? errorId : undefined}
                    data-testid={`${testId}-outcome-${name}`}
                  >
                    {!known && (
                      <option value={outcome}>
                        {outcome
                          ? t("agentDetail.storedValueUnknown", "{{value}} (not a known value)", { value: outcome })
                          : t("agentDetail.outcomes.choose", "Choose an outcome")}
                      </option>
                    )}
                    {options.map((o) => (
                      <option key={o.value} value={o.value}>
                        {o.label}
                      </option>
                    ))}
                  </select>
                  {!disabled && (
                    <button
                      type="button"
                      onClick={() => remove(name)}
                      className="rounded p-1 text-muted-foreground hover:text-destructive focus:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                      aria-label={t("common.removeItem", { item: name, defaultValue: "Remove {{item}}" })}
                      data-testid={`${testId}-remove-${name}`}
                    >
                      <X className="h-3.5 w-3.5" aria-hidden="true" />
                    </button>
                  )}
                </div>
                {problem && (
                  <SettingsError id={errorId} testId={`${testId}-error-${name}`}>
                    {problem}
                  </SettingsError>
                )}
              </li>
            );
          })}
        </ul>
      )}
      {!disabled && (
        <div>
          <div className="flex gap-2">
            <input
              className={`${settingsFieldClass} font-mono`}
              dir="ltr"
              value={pending}
              onChange={(e) => onPendingChange(e.target.value)}
              onKeyDown={(e) => {
                if (e.key !== "Enter" || isImeComposing(e)) return;
                e.preventDefault();
                add();
              }}
              onBlur={add}
              placeholder={placeholder}
              aria-label={nameLabel}
              aria-invalid={!!pendingError}
              aria-describedby={pendingError ? `${id}-pending` : undefined}
              data-testid={`${testId}-input`}
            />
            <Button type="button" size="sm" variant="outline" onClick={add} data-testid={`${testId}-add`}>
              <Plus className="h-3.5 w-3.5" aria-hidden="true" />
              {t("common.add", "Add")}
            </Button>
          </div>
          {pendingError && (
            <SettingsError id={`${id}-pending`} testId={`${testId}-pending-error`}>
              {pendingError}
            </SettingsError>
          )}
        </div>
      )}
    </div>
  );
}
