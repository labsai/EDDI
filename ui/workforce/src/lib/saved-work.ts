/**
 * What a person saves in this browser: discussion templates and pinned teams,
 * under their own keys (personal-storage.ts), and what an older version saved
 * before entries named a person. The older items are only counted until the
 * person says they are theirs.
 */
import {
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

const parseTemplates = (raw: string | null) => parseList(raw).filter(isTemplate);
const parsePinned = (raw: string | null) =>
  new Set(parseList(raw).filter((id): id is string => typeof id === "string" && id !== ""));

export function readTemplates(): DiscussionTemplate[] {
  try {
    return parseTemplates(readPersonal(SAVED_TEMPLATES_KEY));
  } catch {
    return [];
  }
}

export function readPinned(): Set<string> {
  try {
    return parsePinned(readPersonal(PINNED_TEAMS_KEY));
  } catch {
    return new Set();
  }
}

/** Throws when the browser does not store it (full, or storage is off). */
export function writeTemplates(templates: DiscussionTemplate[]): void {
  writePersonal(SAVED_TEMPLATES_KEY, JSON.stringify(templates));
}

/** Throws when the browser does not store it (full, or storage is off). */
export function writePinned(pinned: Set<string>): void {
  writePersonal(PINNED_TEAMS_KEY, JSON.stringify([...pinned]));
}

const listeners = new Set<() => void>();

/** Call `listener` when older items were added to the person's own. Returns the unsubscribe function. */
export function onOlderWorkAdded(listener: () => void): () => void {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

/** How many items an older version saved without an owner. */
export function countOlderWork(): { templates: number; teams: number } {
  try {
    return {
      templates: parseTemplates(readUnowned(SAVED_TEMPLATES_KEY)).length,
      teams: parsePinned(readUnowned(PINNED_TEAMS_KEY)).size,
    };
  } catch {
    return { templates: 0, teams: 0 };
  }
}

/**
 * Add the older items after the person's own; an item they already have is left
 * as it is. Each older entry is removed only once its items are stored, so a
 * throw (storage full) loses nothing and the rest can be added again later.
 */
export function addOlderWork(): void {
  try {
    const templates = new Map(readTemplates().map((template) => [template.id, template]));
    for (const older of parseTemplates(readUnowned(SAVED_TEMPLATES_KEY))) {
      if (!templates.has(older.id)) templates.set(older.id, older);
    }
    writeTemplates([...templates.values()]);
    removeUnowned(SAVED_TEMPLATES_KEY);
    writePinned(new Set([...readPinned(), ...parsePinned(readUnowned(PINNED_TEAMS_KEY))]));
    removeUnowned(PINNED_TEAMS_KEY);
  } finally {
    listeners.forEach((listener) => listener());
  }
}

/** Delete the older items for good. */
export function removeOlderWork(): void {
  removeUnowned(SAVED_TEMPLATES_KEY);
  removeUnowned(PINNED_TEAMS_KEY);
}
