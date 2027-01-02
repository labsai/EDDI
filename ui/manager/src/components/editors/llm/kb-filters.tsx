import { useId, useState } from "react";
import { useTranslation } from "react-i18next";
import { Plus, X } from "lucide-react";
import { Button } from "@eddi/ui";
import type { KnowledgeBaseReference, RetrievalFilterCondition } from "@eddi/app-kit/components/editors/llm/types";
import {
  DATE_FILTER_KEY,
  MAX_FILTERS,
  TEXT_FILTER_KEYS,
  filterProblem,
  operatorOf,
  operatorsFor,
  withOperator,
  type FilterOperator,
} from "@/lib/kb-filters";

const inputCls =
  "h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring";

const KEYS = [...TEXT_FILTER_KEYS, DATE_FILTER_KEY];

const lines = (text: string) => text.split("\n").map((v) => v.trim()).filter(Boolean);

/** One value per line: a title or a URL may contain commas. */
function ValuesField({ values, readOnly, label, onChange }: {
  values: string[];
  readOnly?: boolean;
  label: string;
  onChange: (values: string[]) => void;
}) {
  const [text, setText] = useState(values.join("\n"));
  // The field can be reused for another reference's condition (the list above is
  // keyed by position): take over values this text does not stand for, and keep
  // the text otherwise, so a line being typed survives.
  const joined = values.join("\n");
  const [seen, setSeen] = useState(joined);
  if (joined !== seen) {
    setSeen(joined);
    if (lines(text).join("\n") !== joined) setText(joined);
  }
  return (
    <textarea
      rows={3}
      value={text}
      readOnly={readOnly}
      aria-label={label}
      onChange={(e) => {
        setText(e.target.value);
        onChange(lines(e.target.value));
      }}
      className={`${inputCls} h-auto py-1`}
      data-testid="kb-filter-values"
    />
  );
}

/** `filters` and `onEmptyFilterValue` of one knowledge base reference. */
export function KbFilters({ reference, readOnly, onChange }: {
  reference: KnowledgeBaseReference;
  readOnly?: boolean;
  onChange: (next: KnowledgeBaseReference) => void;
}) {
  const { t } = useTranslation();
  const uid = useId();
  const filters = reference.filters ?? [];
  // Rows keep their local text when one above them is removed.
  const [keys, setKeys] = useState<number[]>(() => filters.map((_, i) => i));
  if (keys.length !== filters.length) setKeys(filters.map((_, i) => keys[i] ?? Math.max(-1, ...keys) + 1 + i));

  const setFilters = (next: RetrievalFilterCondition[]) => {
    const updated = { ...reference, filters: next.length > 0 ? next : undefined };
    if (next.length === 0) delete updated.filters;
    onChange(updated);
  };
  const replace = (index: number, next: RetrievalFilterCondition) =>
    setFilters(filters.map((f, i) => (i === index ? next : f)));

  const operatorLabel = (operator: FilterOperator) => {
    switch (operator) {
      case "equals": return t("llmEditor.kbFilter.equals", "equals");
      case "oneOf": return t("llmEditor.kbFilter.oneOf", "is one of");
      case "since": return t("llmEditor.kbFilter.since", "on or after");
      case "after": return t("llmEditor.kbFilter.after", "after");
      case "before": return t("llmEditor.kbFilter.before", "before");
      case "maxAgeDays": return t("llmEditor.kbFilter.maxAgeDays", "at most this many days old");
    }
  };

  const problemText = (problem: NonNullable<ReturnType<typeof filterProblem>>) => {
    switch (problem) {
      case "key": return t("llmEditor.kbFilter.problemKey", "Choose a field.");
      case "operator": return t("llmEditor.kbFilter.problemOperator", "A condition needs exactly one operator.");
      case "keyOperator": return t("llmEditor.kbFilter.problemKeyOperator", "This operator does not fit the field.");
      case "oneOf": return t("llmEditor.kbFilter.problemOneOf", "Enter 1 to 100 values, one per line.");
      case "maxAgeDays": return t("llmEditor.kbFilter.problemMaxAgeDays", "Enter a whole number of days from 1 to 36500.");
      case "blank": return t("llmEditor.kbFilter.problemBlank", "Enter a value.");
      case "date": return t("llmEditor.kbFilter.problemDate", "A date is YYYY-MM-DD or an instant with an offset, such as 2026-01-31T12:00:00Z.");
    }
  };

  const valueLabel = t("llmEditor.kbFilter.value", "Value");

  return (
    <div className="space-y-1.5 border-t border-border/60 pt-2" data-testid="kb-filters">
      <span className="text-[10px] font-semibold text-foreground">{t("llmEditor.kbFilter.title", "Metadata filters")}</span>
      <p className="text-[10px] text-muted-foreground">
        {t("llmEditor.kbFilter.hint", "All conditions must hold. A chunk that lacks the filtered field is never returned. ingestedAt is when the chunk was last embedded, not the publication date.")}
      </p>
      {filters.map((filter, index) => {
        const operator = operatorOf(filter);
        const problem = filterProblem(filter);
        const knownKey = !filter.key || (KEYS as readonly string[]).includes(filter.key);
        return (
          <div key={keys[index] ?? index} className="space-y-1" data-testid={`kb-filter-${index}`}>
            <div className="flex flex-wrap items-start gap-1.5">
              <select
                value={filter.key ?? ""}
                disabled={readOnly}
                aria-label={t("llmEditor.kbFilter.field", "Field")}
                data-testid="kb-filter-field"
                onChange={(e) => {
                  const key = e.target.value;
                  const next = { ...filter, key };
                  replace(index, operator && operatorsFor(key).includes(operator) ? next : withOperator(next, operatorsFor(key)[0]!));
                }}
                className={`${inputCls} w-auto`}
              >
                <option value="" disabled>{t("llmEditor.kbFilter.field", "Field")}</option>
                {!knownKey && <option value={filter.key}>{filter.key}</option>}
                {KEYS.map((key) => <option key={key} value={key}>{key}</option>)}
              </select>
              <select
                value={operator ?? ""}
                disabled={readOnly}
                aria-label={t("llmEditor.kbFilter.operator", "Operator")}
                data-testid="kb-filter-operator"
                onChange={(e) => replace(index, withOperator(filter, e.target.value as FilterOperator))}
                className={`${inputCls} w-auto`}
              >
                {operator && !operatorsFor(filter.key).includes(operator) && <option value={operator}>{operatorLabel(operator)}</option>}
                {operatorsFor(filter.key).map((o) => <option key={o} value={o}>{operatorLabel(o)}</option>)}
              </select>
              <div className="min-w-32 flex-1">
                {operator === "oneOf" ? (
                  <ValuesField values={filter.oneOf ?? []} readOnly={readOnly} label={valueLabel} onChange={(oneOf) => replace(index, { ...filter, oneOf })} />
                ) : operator === "maxAgeDays" ? (
                  <input
                    type="number"
                    min={1}
                    value={filter.maxAgeDays || ""}
                    readOnly={readOnly}
                    aria-label={valueLabel}
                    onChange={(e) => replace(index, { ...filter, maxAgeDays: e.target.value ? Number(e.target.value) : 0 })}
                    className={inputCls}
                    data-testid="kb-filter-value"
                  />
                ) : operator ? (
                  <input
                    type="text"
                    value={String(filter[operator] ?? "")}
                    readOnly={readOnly}
                    aria-label={valueLabel}
                    dir="ltr"
                    placeholder={filter.key === DATE_FILTER_KEY ? "2026-01-31" : undefined}
                    onChange={(e) => replace(index, { ...filter, [operator]: e.target.value })}
                    className={inputCls}
                    data-testid="kb-filter-value"
                  />
                ) : null}
              </div>
              {!readOnly && (
                <Button
                  type="button"
                  variant="ghost"
                  size="sm"
                  aria-label={t("llmEditor.kbFilter.remove", "Remove condition {{number}}", { number: index + 1 })}
                  data-testid={`kb-filter-remove-${index}`}
                  onClick={() => {
                    setKeys(keys.filter((_, i) => i !== index));
                    setFilters(filters.filter((_, i) => i !== index));
                  }}
                  className="h-7 px-1.5 text-muted-foreground hover:text-destructive"
                >
                  <X className="h-3 w-3" aria-hidden="true" />
                </Button>
              )}
            </div>
            {problem && <p className="text-[10px] text-destructive" data-testid={`kb-filter-problem-${index}`}>{problemText(problem)}</p>}
          </div>
        );
      })}
      {!readOnly && (
        <Button
          type="button"
          variant="ghost"
          size="sm"
          disabled={filters.length >= MAX_FILTERS}
          onClick={() => setFilters([...filters, { key: "sourceName", equals: "" }])}
          className="h-6 gap-1 px-1 text-[10px] font-medium text-primary"
          data-testid="kb-filter-add"
        >
          <Plus className="h-3 w-3" aria-hidden="true" />
          {t("llmEditor.kbFilter.add", "Add condition")}
        </Button>
      )}
      {(filters.length > 0 || reference.onEmptyFilterValue) && (
        <div>
          <label htmlFor={`${uid}-empty`} className="mb-0.5 block text-[10px] text-muted-foreground">
            {t("llmEditor.kbFilter.onEmpty", "When a templated value renders empty")}
          </label>
          <select
            id={`${uid}-empty`}
            value={reference.onEmptyFilterValue ?? "noResults"}
            disabled={readOnly}
            onChange={(e) => {
              const updated = { ...reference, onEmptyFilterValue: e.target.value };
              // `noResults` is the default: do not add the key to a reference that never had it.
              if (e.target.value === "noResults" && reference.onEmptyFilterValue == null) return;
              onChange(updated);
            }}
            className={inputCls}
            data-testid="kb-filter-on-empty"
          >
            <option value="noResults">{t("llmEditor.kbFilter.noResults", "Search nothing in this knowledge base (default)")}</option>
            <option value="skipCondition">{t("llmEditor.kbFilter.skipCondition", "Skip that condition (widens the search)")}</option>
          </select>
        </div>
      )}
    </div>
  );
}
