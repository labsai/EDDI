/**
 * Which sidebar sections are collapsed, remembered per browser.
 *
 * Stored as `{ v: 2, collapsed: [ids] }`. The `v` marks that the user's own
 * choice is in there: without it (nothing stored, or a list from an earlier
 * layout) System starts collapsed, and only a saved v2 list can say it was
 * opened.
 */
const STORAGE_KEY = "eddi-sidebar-sections";
const DEFAULT_COLLAPSED = ["system"];

/** Sections of the earlier layouts, saved as positions, label keys or ids. */
const LEGACY_BY_POSITION = [["home"], ["build"], ["monitor"], ["access", "system"]];
const LEGACY_BY_NAME: Record<string, string[]> = {
  core: ["home"],
  "nav.sectionCore": ["home"],
  "nav.sectionBuild": ["build"],
  "nav.sectionMonitor": ["monitor"],
  admin: ["access", "system"],
  "nav.sectionAdmin": ["access", "system"],
};

function fromLegacy(entries: unknown[]): string[] {
  return entries.flatMap((entry) => {
    if (typeof entry === "number") return LEGACY_BY_POSITION[entry] ?? [];
    if (typeof entry === "string") return LEGACY_BY_NAME[entry] ?? [entry];
    return [];
  });
}

export function readCollapsedSections(): Set<string> {
  try {
    const stored = localStorage.getItem(STORAGE_KEY);
    if (!stored) return new Set(DEFAULT_COLLAPSED);
    const parsed = JSON.parse(stored) as unknown;
    if (Array.isArray(parsed)) return new Set([...fromLegacy(parsed), ...DEFAULT_COLLAPSED]);
    const saved = parsed as { v?: unknown; collapsed?: unknown } | null;
    if (saved?.v === 2 && Array.isArray(saved.collapsed)) {
      return new Set(saved.collapsed.filter((id): id is string => typeof id === "string"));
    }
    return new Set(DEFAULT_COLLAPSED);
  } catch {
    return new Set(DEFAULT_COLLAPSED);
  }
}

export function writeCollapsedSections(collapsed: ReadonlySet<string>): void {
  try {
    localStorage.setItem(STORAGE_KEY, JSON.stringify({ v: 2, collapsed: [...collapsed] }));
  } catch {
    /* storage unavailable — the choice still applies for this session */
  }
}
