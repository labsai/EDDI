/**
 * What a person saves in this browser: discussion templates and pinned teams,
 * under their own keys (personal-storage.ts), and what an older version saved
 * before entries named a person. The older items are only counted until the
 * person says they are theirs.
 */
import {
  personalKey,
  PINNED_TEAMS_KEY,
  readPersonal,
  readUnowned,
  removeUnowned,
  SAVED_TEMPLATES_KEY,
  writePersonal,
} from "@eddi/app-kit/lib/personal-storage";
import type { DiscussionStyle } from "@eddi/app-kit/lib/api/groups";

export interface DiscussionTemplate {
  id: string;
  name: string;
  description: string;
  style: DiscussionStyle;
  members: Array<{ displayName: string; role: string; agentId?: string }>;
  maxRounds: number;
  createdAt: string;
}

/** The list a stored text holds; anything that is not a JSON list is an empty one. */
function parseList(raw: string | null): unknown[] {
  try {
    const parsed: unknown = JSON.parse(raw ?? "[]");
    return Array.isArray(parsed) ? parsed : [];
  } catch {
    return [];
  }
}

const isObject = (value: unknown): value is Record<string, unknown> => typeof value === "object" && value !== null;

/** What the panel and the wizard read without checking; an entry without it is left out. */
function isTemplate(value: unknown): value is DiscussionTemplate {
  return (
    isObject(value) &&
    typeof value.id === "string" &&
    typeof value.name === "string" &&
    typeof value.style === "string" &&
    Array.isArray(value.members) &&
    value.members.every(isObject)
  );
}

const isPin = (value: unknown): value is string => typeof value === "string" && value !== "";

const parseTemplates = (raw: string | null) => parseList(raw).filter(isTemplate);
const parsePinned = (raw: string | null) => new Set(parseList(raw).filter(isPin));

/** One of the person's lists. */
function savedList<T>(base: string, parse: (raw: string | null) => T, items: (list: T) => unknown[]) {
  /** Changes the browser could not store, by the key they belong to; made again on top of what is stored. */
  const unsaved = new Map<string, Array<(list: T) => T>>();

  const stored = (): T => {
    try {
      return parse(readPersonal(base));
    } catch {
      return parse(null);
    }
  };
  /** Throws when the browser does not store it (full, or storage is off). */
  const write = (list: T) => writePersonal(base, JSON.stringify(items(list)));
  const read = (): T => (unsaved.get(personalKey(base) ?? "") ?? []).reduce((list, apply) => apply(list), stored());
  /**
   * Apply one change to the list as it is stored now, not as this tab last saw
   * it: another tab may have added to it since. Returns the list to show, which
   * is `shown` with the change while nobody is known to store it for.
   */
  const change = (shown: T, apply: (list: T) => T): T => {
    const key = personalKey(base);
    if (key === null) return apply(shown);
    const next = apply(read());
    try {
      write(next);
      unsaved.delete(key);
    } catch {
      unsaved.set(key, [...(unsaved.get(key) ?? []), apply]);
    }
    return next;
  };
  return { stored, write, read, change };
}

const templateList = savedList<DiscussionTemplate[]>(SAVED_TEMPLATES_KEY, parseTemplates, (list) => list);
const pinnedList = savedList<Set<string>>(PINNED_TEAMS_KEY, parsePinned, (pinned) => [...pinned]);

export const { read: readTemplates, change: changeTemplates } = templateList;
export const { read: readPinned, change: changePinned } = pinnedList;

const listeners = new Set<() => void>();

/** Call `listener` when older items were added to the person's own, or another tab changed them. Returns the unsubscribe function. */
export function onSavedWorkChanged(listener: () => void): () => void {
  const onStorage = (event: StorageEvent) => {
    if (event.key === null || event.key === personalKey(SAVED_TEMPLATES_KEY) || event.key === personalKey(PINNED_TEAMS_KEY)) listener();
  };
  listeners.add(listener);
  window.addEventListener("storage", onStorage);
  return () => {
    listeners.delete(listener);
    window.removeEventListener("storage", onStorage);
  };
}

/** What an older version saved without an owner, as it stood when it was counted. */
export interface OlderWork {
  templates: number;
  teams: number;
  /** The stored texts behind the counts: an answer applies to these and nothing newer. */
  source: readonly [templates: string | null, teams: string | null];
}

export function readOlderWork(): OlderWork {
  try {
    const source = [readUnowned(SAVED_TEMPLATES_KEY), readUnowned(PINNED_TEAMS_KEY)] as const;
    return { templates: parseTemplates(source[0]).length, teams: parsePinned(source[1]).size, source };
  } catch {
    return { templates: 0, teams: 0, source: [null, null] };
  }
}

/** `done`, or why nothing was touched: the items are `gone` already, or they `changed` since they were counted. */
export type OlderWorkOutcome = "done" | "gone" | "changed";

function compare(counted: OlderWork): OlderWorkOutcome {
  const now = readOlderWork();
  if (now.templates + now.teams === 0) return "gone";
  return now.source[0] === counted.source[0] && now.source[1] === counted.source[1] ? "done" : "changed";
}

/**
 * Remove the items that were counted from the entry as it is now. What could
 * not be read, and so was not counted, stays, and so does what was saved since.
 */
function removeCounted(base: string, raw: string | null, isCounted: (item: unknown) => boolean): void {
  const counted = new Set(parseList(raw).filter(isCounted).map((item) => JSON.stringify(item)));
  const items = parseList(readUnowned(base));
  const rest = items.filter((item) => !counted.has(JSON.stringify(item)));
  if (rest.length < items.length) removeUnowned(base, rest.length > 0 ? JSON.stringify(rest) : null);
}

/**
 * Add the counted items after the person's own; an item they already have is
 * left as it is. Each older entry is removed only once its items are stored, so
 * a throw (storage full) loses nothing and the rest can be added again later.
 */
export function addOlderWork(counted: OlderWork): OlderWorkOutcome {
  const outcome = compare(counted);
  if (outcome !== "done") return outcome;
  const [templatesRaw, teamsRaw] = counted.source;
  try {
    if (counted.templates > 0) {
      const own = templateList.stored();
      const known = new Set(own.map((template) => template.id));
      const older = new Map(parseTemplates(templatesRaw).map((template) => [template.id, template]));
      templateList.write([...own, ...[...older.values()].filter((template) => !known.has(template.id))]);
      removeCounted(SAVED_TEMPLATES_KEY, templatesRaw, isTemplate);
    }
    if (counted.teams > 0) {
      pinnedList.write(new Set([...pinnedList.stored(), ...parsePinned(teamsRaw)]));
      removeCounted(PINNED_TEAMS_KEY, teamsRaw, isPin);
    }
  } finally {
    listeners.forEach((listener) => listener());
  }
  return outcome;
}

/** Delete the counted items for good. */
export function removeOlderWork(counted: OlderWork): OlderWorkOutcome {
  const outcome = compare(counted);
  if (outcome === "done") {
    removeCounted(SAVED_TEMPLATES_KEY, counted.source[0], isTemplate);
    removeCounted(PINNED_TEAMS_KEY, counted.source[1], isPin);
  }
  return outcome;
}
