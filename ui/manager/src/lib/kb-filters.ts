/** The rules of the backend's `KnowledgeBaseFilters`, for the editor. */
import type { RetrievalFilterCondition } from "@eddi/app-kit/components/editors/llm/types";

export const TEXT_FILTER_KEYS = ["sourceName", "source", "title", "url", "documentId"] as const;
export const DATE_FILTER_KEY = "ingestedAt";
export const TEXT_OPERATORS = ["equals", "oneOf"] as const;
export const DATE_OPERATORS = ["since", "after", "before", "maxAgeDays"] as const;
export type FilterOperator = (typeof TEXT_OPERATORS)[number] | (typeof DATE_OPERATORS)[number];
export const MAX_FILTERS = 20;
export const MAX_ONE_OF = 100;
export const MAX_AGE_DAYS = 36_500;

const ALL_OPERATORS: readonly FilterOperator[] = [...TEXT_OPERATORS, ...DATE_OPERATORS];
/** A day, or an instant with an offset. A value with `{` is a template and is rendered per turn. */
const DATE_VALUE = /^\d{4}-\d{2}-\d{2}(T\d{2}:\d{2}(:\d{2}(\.\d+)?)?(Z|[+-]\d{2}:\d{2}))?$/;

export type FilterProblem = "key" | "operator" | "keyOperator" | "oneOf" | "maxAgeDays" | "blank" | "date";

export function operatorOf(condition: RetrievalFilterCondition): FilterOperator | undefined {
  return ALL_OPERATORS.find((operator) => condition[operator] !== undefined && condition[operator] !== null);
}

export const operatorsFor = (key: string | undefined): readonly FilterOperator[] =>
  key === DATE_FILTER_KEY ? DATE_OPERATORS : TEXT_OPERATORS;

/** The condition with `operator` as its only operator; other fields are kept. */
export function withOperator(condition: RetrievalFilterCondition, operator: FilterOperator): RetrievalFilterCondition {
  const next: RetrievalFilterCondition = { ...condition };
  for (const other of ALL_OPERATORS) delete next[other];
  if (operator === "oneOf") next.oneOf = [];
  else if (operator === "maxAgeDays") next.maxAgeDays = 30;
  else next[operator] = "";
  return next;
}

export function filterProblem(condition: RetrievalFilterCondition): FilterProblem | null {
  const key = condition.key ?? "";
  const date = key === DATE_FILTER_KEY;
  if (!date && !(TEXT_FILTER_KEYS as readonly string[]).includes(key)) return "key";
  const set = ALL_OPERATORS.filter((o) => condition[o] !== undefined && condition[o] !== null);
  if (set.length !== 1) return "operator";
  const operator = set[0]!;
  if (date === (TEXT_OPERATORS as readonly string[]).includes(operator)) return "keyOperator";
  if (operator === "oneOf") {
    const values = condition.oneOf!;
    return values.length === 0 || values.length > MAX_ONE_OF || values.some((v) => !v?.trim()) ? "oneOf" : null;
  }
  if (operator === "maxAgeDays") {
    const days = condition.maxAgeDays!;
    return Number.isInteger(days) && days >= 1 && days <= MAX_AGE_DAYS ? null : "maxAgeDays";
  }
  const value = String(condition[operator]);
  if (!value.trim()) return "blank";
  if (date && !value.includes("{") && !DATE_VALUE.test(value.trim())) return "date";
  return null;
}
