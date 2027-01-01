import type { DocumentsConfig, LlmTask } from "@eddi/app-kit/components/editors/llm/types";

/**
 * The built-in defaults of the `documents` keys the Manager renders, shown as
 * placeholders only — never written. Static copies of `docs/document-handover.md`
 * and `docs/langchain.md` (there is no endpoint for them); a deployment may set
 * its own through `eddi.documents.defaults.<path>`.
 */
export const DOCUMENTS_BUILT_IN_DEFAULTS = {
  "split.pagesPerUnit": 10,
  "split.maxUnitTokens": 12000,
  "split.minUnitTokens": 500,
  "split.maxUnits": 60,
  "sharing.maxFilesPerShare": 5,
  "sharing.maxSharesPerTurn": 10,
  "sharing.maxDepth": 3,
  "images.maxPerUnit": 20,
  "images.maxEdgePx": 1568,
  "images.minEdgePx": 48,
  "library.maxCardsRecalled": 5,
  "library.retentionDays": 365,
  "large.thresholdPages": 80,
  "large.thresholdBytes": 10485760,
  "large.summary.leafOutputTokens": 300,
  "large.summary.reduceFanIn": 12,
  "large.summary.maxLevels": 4,
  "large.summary.maxParallelUnits": 4,
  "large.summary.maxCostPerDocument": 5,
} as const;

/** The number keys that take a fraction; every other one is a whole number. */
export const DOCUMENTS_DECIMAL_PATHS: ReadonlySet<string> = new Set(["large.summary.maxCostPerDocument"]);

/**
 * Built-in defaults of number keys whose control was built before the key was
 * live. The placeholder reads both maps, so an entry stays here once its key is
 * live: `images.renderDpi` has been since WP-2b.4.
 */
export const DOCUMENTS_PENDING_DEFAULTS = {
  "images.renderDpi": 110,
} as const;

export type DocumentsNumberPath = keyof typeof DOCUMENTS_BUILT_IN_DEFAULTS | keyof typeof DOCUMENTS_PENDING_DEFAULTS;

/** The built-in default shown as a number field's placeholder. */
export function documentsBuiltInDefault(path: DocumentsNumberPath): number {
  return path in DOCUMENTS_BUILT_IN_DEFAULTS
    ? DOCUMENTS_BUILT_IN_DEFAULTS[path as keyof typeof DOCUMENTS_BUILT_IN_DEFAULTS]
    : DOCUMENTS_PENDING_DEFAULTS[path as keyof typeof DOCUMENTS_PENDING_DEFAULTS];
}

/** The value stored at a dotted path of the block, or undefined. */
export function documentsValue(documents: DocumentsConfig | undefined, path: string): unknown {
  let node: unknown = documents;
  for (const segment of path.split(".")) {
    if (node === null || typeof node !== "object") return undefined;
    node = (node as Record<string, unknown>)[segment];
  }
  return node;
}

/**
 * The task with one `documents` key set — or, for `undefined`, removed. A
 * removal also drops each enclosing object it leaves empty, up to the block
 * itself, so clearing every field gives a task without `documents`. Nothing
 * else in the block is touched: keys the form does not render, and empty
 * objects the server sent elsewhere in the block, survive as they were.
 */
export function withDocumentsValue(task: LlmTask, path: string, value: unknown): LlmTask {
  const segments = path.split(".");
  const next = setIn(task.documents as Record<string, unknown> | undefined, segments, value);
  const result: LlmTask = { ...task };
  if (next === undefined) delete result.documents;
  else result.documents = next as DocumentsConfig;
  return result;
}

function setIn(node: Record<string, unknown> | undefined, segments: string[], value: unknown): Record<string, unknown> | undefined {
  const [head, ...rest] = segments;
  if (head === undefined) return node;
  const copy: Record<string, unknown> = { ...(node ?? {}) };
  if (rest.length === 0) {
    if (value === undefined) delete copy[head];
    else copy[head] = value;
  } else {
    const child = copy[head];
    const childObject = child !== null && typeof child === "object" && !Array.isArray(child)
      ? (child as Record<string, unknown>)
      : undefined;
    if (value === undefined && childObject === undefined) return node;
    const updated = setIn(childObject, rest, value);
    if (updated === undefined) delete copy[head];
    else copy[head] = updated;
  }
  if (value === undefined && Object.keys(copy).length === 0) return undefined;
  return copy;
}

/** One refusal of a `documents` key, as the server worded it. */
export interface DocumentsFieldError {
  /** The dotted path below `documents`, e.g. `split.maxUnits`. */
  path: string;
  /** The server's sentence for it. */
  message: string;
}

const FIELD = /langchain\.task\[(\d+)\]\.documents\.([A-Za-z0-9_.[\]]+)/g;

/**
 * The `documents` refusals of one task in a save error. The backend names the
 * field as `langchain.task[<i>].documents.<path>` followed by the reason ("is
 * not available in this version", "has unknown value …", "must not be
 * negative …", "is 9, above the operator bound of 5 …"); several problems of one
 * save are joined with "; ".
 */
export function documentsFieldErrors(saveError: string | undefined, taskIndex: number): DocumentsFieldError[] {
  if (!saveError) return [];
  const errors: DocumentsFieldError[] = [];
  for (const match of saveError.matchAll(FIELD)) {
    if (Number(match[1]) !== taskIndex) continue;
    const path = (match[2] ?? "").replace(/\.+$/, "");
    const start = match.index ?? 0;
    let message = saveError.slice(start);
    for (const end of ["; ", " (HTTP "]) {
      const at = message.indexOf(end);
      if (at >= 0) message = message.slice(0, at);
    }
    errors.push({ path, message: message.trim() });
  }
  return errors;
}
