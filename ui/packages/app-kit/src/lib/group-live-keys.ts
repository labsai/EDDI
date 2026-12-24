/**
 * The `documentSplit` keys of a group that the Manager renders — **the one
 * list**. It mirrors the backend's `DocumentSplitConfigValidator.LIVE_KEYS`: the
 * server refuses at save any key that is not available in its version ("… is
 * not available in this version"), so a control for a key missing here would
 * only produce a refused save. No control exists for a key that is not listed.
 *
 * Same grammar as the backend: a dotted path below `documentSplit`
 * (`maxUnitsPerMember`), or `path=VALUE`, which makes only that value of an
 * enum-like key available (`merge.strategy=CONCATENATE`); `assign=ROLE:` makes
 * every `ROLE:<name>` available.
 *
 * **Append-only**, in a delimited block per package, in the same PR that ships
 * the control. `group-live-keys.test.ts` (in the Manager) fails on a key the
 * backend does not list. The backend lists keys the panel does not render
 * (`split.*`, `waitForStructure`): a stored value of one of those round-trips
 * untouched.
 */
export const GROUP_DOCUMENT_SPLIT_LIVE_KEYS: ReadonlySet<string> = new Set([
  // --- WP-3.5: the document-split panel ---
  "enabled",
  "perUnitInstruction",
  "assign=ROUND_ROBIN",
  "assign=ROLE:",
  "maxUnitsPerMember",
  "maxParallelUnits",
  "merge.strategy=MODERATOR_SYNTHESIS",
  "merge.strategy=CONCATENATE",
  "maxCostPerUnit",
  "onUnitFailure",
  // --- end WP-3.5 ---
  // --- group settings without a form ---
  "retryOnOtherMember",
  // --- end group settings without a form ---
]);

/** The prefix of an assignment to the members of one role. */
export const ROLE_PREFIX = "ROLE:";

/**
 * Whether the Manager renders `path` — with `value`, whether that value of an
 * enum-like key may be offered. A key listed without a value accepts every
 * value; a key listed only as `path=VALUE` accepts only the listed values.
 */
export function isLiveGroupSplitKey(path: string, value?: string): boolean {
  const keys = GROUP_DOCUMENT_SPLIT_LIVE_KEYS;
  if (keys.has(path)) return true;
  if (value !== undefined) {
    if (path === "assign" && value.startsWith(ROLE_PREFIX)) return keys.has(`assign=${ROLE_PREFIX}`);
    return keys.has(`${path}=${value}`);
  }
  for (const key of keys) {
    if (key.startsWith(`${path}=`)) return true;
  }
  return false;
}
