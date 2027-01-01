/**
 * Per-person entries in browser storage, and who they belong to.
 *
 * `localStorage` is shared by everyone who uses the browser profile, and it
 * outlives the session; `sessionStorage` outlives the sign-out redirect in the
 * same tab. The rules for anything personal kept there:
 *
 * - **The key names the signed-in person** ({@link readPersonal},
 *   {@link writePersonal}): a second person reads their own entry, also when the
 *   session ended without a sign-out. Work and preferences (saved templates,
 *   pinned teams, the chosen space) stay under that key and are there again at
 *   the person's next sign-in.
 * - **Sign-out removes what is only a trace of use**: recently opened pages and
 *   agents, and this tab's pointers ({@link clearPersonalActivity}).
 * - **An entry an older version wrote under the bare name** belongs to nobody in
 *   particular. Where authentication is off, so that there is nobody to separate,
 *   it is taken over under the new name; saved work is merged by item, since a tab
 *   still running the older version may write it again. Otherwise saved work ({@link SAVED_TEMPLATES_KEY},
 *   {@link PINNED_TEAMS_KEY}) stays where it is, unread, until the person says
 *   whether it is theirs ({@link readUnowned}, {@link removeUnowned}; Workforce
 *   asks). Everything else is removed the first time it is seen.
 *
 * The auth provider says who is signed in ({@link setSessionPrincipal}) before
 * it renders the app. Until then, and for a session that names nobody, nothing
 * is read or written.
 */
import { getAuthConfig } from "./auth-config";

/** Used where authentication is off: there is no one to separate entries between. */
const ANONYMOUS_PRINCIPAL = "anonymous";

export const RECENT_PAGES_KEY = "eddi-recent-pages";
export const RECENT_AGENTS_KEY = "workforce-recent-agents";
export const SAVED_TEMPLATES_KEY = "workforce-templates";
export const PINNED_TEAMS_KEY = "workforce-pinned-groups";

/** Entries that are somebody's saved work: one without an owner is asked about, not dropped. */
const SAVED_WORK_KEYS: readonly string[] = [SAVED_TEMPLATES_KEY, PINNED_TEAMS_KEY];

/** `localStorage` entries that only record what the person did; sign-out removes them. */
const ACTIVITY_KEYS = [RECENT_PAGES_KEY, RECENT_AGENTS_KEY] as const;

/** `sessionStorage` entries of one person's work in this tab, by key prefix. */
const TAB_PREFIXES = ["eddi.operator.", "eddi.emailSelfTest.", "eddi.mailboxLink."] as const;

/** Whose work this tab's `sessionStorage` holds. */
const TAB_OWNER_KEY = "eddi.session.principal";

let sessionPrincipal: string | null = null;
const listeners = new Set<() => void>();

/**
 * Say who is signed in (the auth provider, before it renders the app). When this
 * tab last belonged to somebody else, what they left in it is removed first.
 */
export function setSessionPrincipal(principal: string | null): void {
  sessionPrincipal = principal;
  if (principal) {
    try {
      const previous = sessionStorage.getItem(TAB_OWNER_KEY);
      if (previous !== null && previous !== principal) clearTabEntries();
      sessionStorage.setItem(TAB_OWNER_KEY, principal);
    } catch {
      /* storage blocked: nothing was kept */
    }
  }
  listeners.forEach((listener) => listener());
}

/** Call `listener` whenever {@link setSessionPrincipal} ran. Returns the unsubscribe function. */
export function onSessionPrincipal(listener: () => void): () => void {
  listeners.add(listener);
  return () => listeners.delete(listener);
}

function authOff(): boolean {
  return getAuthConfig().method === "none";
}

/** The storage key of the current person's entry, or `null` while nobody is known. */
export function personalKey(base: string): string | null {
  const who = sessionPrincipal ?? (authOff() ? ANONYMOUS_PRINCIPAL : null);
  return who === null ? null : `${base}:${encodeURIComponent(who)}`;
}

const itemId = (item: unknown): string => {
  const id = typeof item === "object" && item !== null ? (item as { id?: unknown }).id : item;
  return typeof id === "string" ? id : JSON.stringify(item);
};

function parseItems(raw: string | null): unknown[] | null {
  try {
    const parsed: unknown = JSON.parse(raw ?? "[]");
    return Array.isArray(parsed) ? parsed : null;
  } catch {
    return null;
  }
}

/**
 * Authentication is off: add the saved work under the bare name to the entry
 * under `key` and return it. An item in both is kept as `key` has it, the newer
 * version's copy. The bare entry goes only once its items are stored; one that
 * cannot be read or stored stays.
 */
function takeOverSavedWork(base: string, key: string, unscoped: string): string | null {
  const own = localStorage.getItem(key);
  const older = parseItems(unscoped);
  if (older === null) return own;
  const items = parseItems(own) ?? [];
  const known = new Set(items.map(itemId));
  const merged = JSON.stringify([...items, ...older.filter((item) => !known.has(itemId(item)))]);
  try {
    localStorage.setItem(key, merged);
    localStorage.removeItem(base);
  } catch {
    /* storage full: merged again at the next read */
  }
  return merged;
}

/** The current person's entry, or `null`. Throws only what `localStorage` throws. */
export function readPersonal(base: string): string | null {
  const key = personalKey(base);
  if (key === null) return null;
  const unscoped = localStorage.getItem(base);
  if (unscoped !== null && SAVED_WORK_KEYS.includes(base)) {
    if (sessionPrincipal === null) return takeOverSavedWork(base, key, unscoped);
  } else if (unscoped !== null) {
    if (sessionPrincipal === null && localStorage.getItem(key) === null) localStorage.setItem(key, unscoped);
    localStorage.removeItem(base);
  }
  return localStorage.getItem(key);
}

/** Store the current person's entry; `null` removes it. Throws only what `localStorage` throws. */
export function writePersonal(base: string, value: string | null): void {
  const key = personalKey(base);
  if (key === null) return;
  if (value === null) localStorage.removeItem(key);
  else localStorage.setItem(key, value);
}

/**
 * Saved work an older version stored without an owner, or `null`. Only for a
 * signed-in person; without authentication {@link readPersonal} takes it over.
 * It may be somebody else's: show nothing of it before the person claimed it.
 */
export function readUnowned(base: string): string | null {
  return sessionPrincipal !== null && SAVED_WORK_KEYS.includes(base) ? localStorage.getItem(base) : null;
}

/** Remove what {@link readUnowned} returned, once it was claimed or refused; `rest` is what stays of it. */
export function removeUnowned(base: string, rest: string | null = null): void {
  if (sessionPrincipal === null || !SAVED_WORK_KEYS.includes(base)) return;
  if (rest === null) localStorage.removeItem(base);
  else localStorage.setItem(base, rest);
}

function clearTabEntries(): void {
  const doomed: string[] = [];
  for (let i = 0; i < sessionStorage.length; i++) {
    const key = sessionStorage.key(i);
    if (key && TAB_PREFIXES.some((prefix) => key.startsWith(prefix))) doomed.push(key);
  }
  doomed.forEach((key) => sessionStorage.removeItem(key));
}

/**
 * Remove what only records use: every person's recent pages and agents, and this
 * tab's pointers. Called at sign-out by whichever of the two apps the person
 * signs out of, since both share the storage.
 */
export function clearPersonalActivity(): void {
  try {
    const doomed: string[] = [];
    for (let i = 0; i < localStorage.length; i++) {
      const key = localStorage.key(i);
      if (key && ACTIVITY_KEYS.some((base) => key === base || key.startsWith(`${base}:`))) doomed.push(key);
    }
    doomed.forEach((key) => localStorage.removeItem(key));
  } catch {
    /* storage blocked (private mode, disabled site data): nothing was kept */
  }
  try {
    clearTabEntries();
    sessionStorage.removeItem(TAB_OWNER_KEY);
  } catch {
    /* as above */
  }
}
