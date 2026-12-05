/**
 * The `documents` keys of an LLM task that the Manager renders — **the one
 * list**. It mirrors the backend's `DocumentsConfigValidator.LIVE_KEYS`: the
 * server refuses at save any key that is not available in its version ("… is not
 * available in this version"), so a control for a key missing here would only
 * produce a refused save. No control exists for a key that is not listed.
 *
 * Same grammar as the backend: a dotted path below `documents`
 * (`sharing.delegation`), or `path=VALUE`, which makes only that value of an
 * enum-like key available (`structure=ON_DEMAND`).
 *
 * **Append-only**, in a delimited block per package, in the same PR that ships
 * the control. `live-keys.test.ts` fails on a key the backend does not list.
 * Backend keys the Manager does not render yet (they are left to the package
 * that owns their controls, and a stored value round-trips untouched):
 * `images.mode`, `images.maxPerUnit`, `images.maxEdgePx`, `images.minEdgePx`
 * (WP-2b.5).
 */
export const DOCUMENTS_LIVE_KEYS: ReadonlySet<string> = new Set([
  // --- WP-2a.7: structure, split and delegation sharing ---
  "structure=OFF",
  "structure=ON_DEMAND",
  "split.strategy",
  "split.pagesPerUnit",
  "split.maxUnitTokens",
  "split.minUnitTokens",
  "split.maxUnits",
  "sharing.delegation",
  "sharing.maxFilesPerShare",
  "sharing.maxSharesPerTurn",
  "sharing.maxDepth",
  // --- end WP-2a.7 ---
]);

/**
 * Whether the Manager renders `path` — with `value`, whether that value of an
 * enum-like key may be offered. A key listed without a value accepts every
 * value; a key listed only as `path=VALUE` accepts only the listed values.
 */
export function isLiveDocumentsKey(path: string, value?: string): boolean {
  if (DOCUMENTS_LIVE_KEYS.has(path)) return true;
  if (value !== undefined) return DOCUMENTS_LIVE_KEYS.has(`${path}=${value}`);
  for (const key of DOCUMENTS_LIVE_KEYS) {
    if (key.startsWith(`${path}=`)) return true;
  }
  return false;
}
