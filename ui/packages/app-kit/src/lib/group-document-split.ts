import type { AgentGroupConfiguration, DocumentSplitConfig, GroupAttachmentConfig } from "./api/groups";
import { ROLE_PREFIX } from "./group-live-keys";

/**
 * Pure helpers of the group's `documentSplit` and `attachmentConfig` panels.
 * The numbers are static copies of `DocumentSplitConfigValidator` and
 * `docs/group-conversations.md` (there is no endpoint for them); defaults are
 * shown as placeholders only, never written.
 */
export const DOCUMENT_SPLIT_DEFAULTS = {
  maxUnitsPerMember: 6,
  maxParallelUnits: 4,
  maxCostPerUnit: 0.4,
} as const;

/** Save-time ceilings (`MAX_UNITS_PER_MEMBER`, `MAX_PARALLEL_UNITS`). */
export const DOCUMENT_SPLIT_CEILINGS = {
  maxUnitsPerMember: 50,
  maxParallelUnits: 100,
} as const;

/** `DocumentSplitConfigValidator.MAX_INSTRUCTION_CHARS`. */
export const MAX_INSTRUCTION_CHARS = 4000;

/** The only placeholders `perUnitInstruction` may use — rendered as chips, never translated. */
export const DOCUMENT_SPLIT_PLACEHOLDERS = ["{unit.title}", "{unit.pages}", "{document.name}"] as const;

/** `AttachmentConfig.DEFAULT_MAX_SHARED_PER_DISCUSSION`. */
export const MEMBER_SHARING_DEFAULT_MAX = 20;

/** A Qute expression the backend reads: an unescaped `{`, then up to `}`. */
const EXPRESSION = /(?<!\\)\{([^}]*)}/g;

/** One problem of a field, as a translation key with its English fallback. */
export interface SplitProblem {
  /** Dotted path below the block (`maxUnitsPerMember`), or `members` for the team. */
  path: string;
  key: string;
  fallback: string;
  values?: Record<string, string | number>;
}

/**
 * The block with one key set — or, for `undefined`, removed, pruning a nested
 * object (`merge`) it leaves empty. Everything else in the block, the keys the
 * panel does not render included, is kept as it was.
 */
export function withSplitValue(block: DocumentSplitConfig | null | undefined, path: string, value: unknown): DocumentSplitConfig {
  const copy: Record<string, unknown> = { ...(block ?? {}) };
  const [head, child] = path.split(".");
  if (head === undefined) return copy as DocumentSplitConfig;
  if (child === undefined) {
    if (value === undefined) delete copy[head];
    else copy[head] = value;
    return copy as DocumentSplitConfig;
  }
  const existing = copy[head];
  const nested: Record<string, unknown> =
    existing !== null && typeof existing === "object" ? { ...(existing as Record<string, unknown>) } : {};
  if (value === undefined) delete nested[child];
  else nested[child] = value;
  if (Object.keys(nested).length === 0) delete copy[head];
  else copy[head] = nested;
  return copy as DocumentSplitConfig;
}

/** One code point's simple case mapping, as Java's `Character` methods give it. */
function simpleCase(char: string, map: (c: string) => string): string {
  const mapped = map(char);
  const first = String.fromCodePoint(mapped.codePointAt(0)!);
  // A multi-character result has no simple upper case (ß); the one multi-character
  // lower case (İ) starts with its simple one.
  return first === mapped ? mapped : map === toLower ? first : char;
}
const toUpper = (c: string) => c.toUpperCase();
const toLower = (c: string) => c.toLowerCase();

/** Java's `String.equalsIgnoreCase`, which is how the backend matches a role. */
export function sameRole(a: string, b: string): boolean {
  const left = Array.from(a);
  const right = Array.from(b);
  return (
    left.length === right.length &&
    left.every((c, i) => {
      const u = simpleCase(c, toUpper);
      const v = simpleCase(right[i]!, toUpper);
      return u === v || simpleCase(u, toLower) === simpleCase(v, toLower);
    })
  );
}

/**
 * How many members take chapters — the backend's `DocumentSplitSource.takers`:
 * for `ROLE:<name>` the non-HUMAN members of that role (case-insensitive; the
 * member's role is read trimmed, as `createGroup`/`updateGroup` send it); else
 * every non-HUMAN member without the moderator, unless no one else is left.
 */
export function chapterTakers(config: Pick<AgentGroupConfiguration, "members" | "moderatorAgentId">, assign: string | null | undefined): number {
  const agents = (config.members ?? []).filter((m) => m && m.memberType !== "HUMAN" && m.agentId);
  const ids = new Set<string>();
  if (assign?.startsWith(ROLE_PREFIX)) {
    const role = assign.slice(ROLE_PREFIX.length).trim();
    for (const m of agents) if (role && sameRole((m.role ?? "").trim(), role)) ids.add(m.agentId);
    return ids.size;
  }
  for (const m of agents) if (m.agentId !== config.moderatorAgentId) ids.add(m.agentId);
  if (ids.size === 0) for (const m of agents) ids.add(m.agentId);
  return ids.size;
}

/** The distinct roles of the non-HUMAN members, in member order. */
export function memberRoles(config: Pick<AgentGroupConfiguration, "members">): string[] {
  const roles: string[] = [];
  for (const m of config.members ?? []) {
    const role = m?.memberType !== "HUMAN" ? m?.role?.trim() : undefined;
    if (role && !roles.some((r) => sameRole(r, role))) roles.push(role);
  }
  return roles;
}

/**
 * What the server would refuse in the keys the designer set, so the save is
 * blocked here instead of round-tripping into a 400. Mirrors the rules of
 * `DocumentSplitConfigValidator` for the keys the panel renders; absent keys
 * are never a problem.
 */
export function documentSplitProblems(
  block: DocumentSplitConfig | null | undefined,
  config: Pick<AgentGroupConfiguration, "members" | "moderatorAgentId">,
): SplitProblem[] {
  const problems: SplitProblem[] = [];
  if (!block) return problems;
  const count = (path: "maxUnitsPerMember" | "maxParallelUnits") => {
    const v = block[path];
    if (v == null) return;
    if (!Number.isInteger(v) || v < 1) {
      problems.push({ path, key: "groups.documentSplit.atLeastOne", fallback: "At least 1, or leave it empty for the default." });
    } else if (v > DOCUMENT_SPLIT_CEILINGS[path]) {
      problems.push({
        path,
        key: "groups.documentSplit.atMost",
        fallback: "At most {{max}}.",
        values: { max: DOCUMENT_SPLIT_CEILINGS[path] },
      });
    }
  };
  count("maxUnitsPerMember");
  count("maxParallelUnits");
  if (block.maxCostPerUnit != null && !(block.maxCostPerUnit > 0)) {
    problems.push({
      path: "maxCostPerUnit",
      key: "groups.documentSplit.aboveZero",
      fallback: "Above 0, or leave it empty for the default.",
    });
  }
  const instruction = block.perUnitInstruction;
  if (instruction != null) {
    if (instruction.trim() === "") {
      problems.push({
        path: "perUnitInstruction",
        key: "groups.documentSplit.instructionBlank",
        fallback: "Write an instruction, or clear the field for the default.",
      });
    } else if (instruction.length > MAX_INSTRUCTION_CHARS) {
      problems.push({
        path: "perUnitInstruction",
        key: "groups.documentSplit.instructionTooLong",
        fallback: "At most {{max}} characters.",
        values: { max: MAX_INSTRUCTION_CHARS },
      });
    } else {
      for (const match of instruction.matchAll(EXPRESSION)) {
        const expression = (match[1] ?? "").trim();
        if (!DOCUMENT_SPLIT_PLACEHOLDERS.includes(`{${expression}}` as (typeof DOCUMENT_SPLIT_PLACEHOLDERS)[number])) {
          problems.push({
            path: "perUnitInstruction",
            key: "groups.documentSplit.instructionPlaceholder",
            fallback: "Only the three placeholders above may be used, not {{expression}}.",
            values: { expression: match[0] },
          });
          break;
        }
      }
    }
  }
  const assign = block.assign;
  if (assign?.startsWith(ROLE_PREFIX) && assign.slice(ROLE_PREFIX.length).trim() === "") {
    problems.push({ path: "assign", key: "groups.documentSplit.roleRequired", fallback: "Pick the role whose members take the chapters." });
  } else if (block.enabled === true && chapterTakers(config, assign) === 0) {
    problems.push({
      path: "members",
      key: "groups.documentSplit.noTaker",
      fallback: "No member can take a chapter: HUMAN members never do, and By role needs a non-HUMAN member with that role.",
    });
  }
  return problems;
}

/** What the server would refuse in a stored or edited `attachmentConfig`. */
export function memberSharingProblems(block: GroupAttachmentConfig | null | undefined): SplitProblem[] {
  const v = block?.maxSharedPerDiscussion;
  if (v == null || (Number.isInteger(v) && v >= 1)) return [];
  return [
    {
      path: "maxSharedPerDiscussion",
      key: "groups.documentSplit.atLeastOne",
      fallback: "At least 1, or leave it empty for the default.",
    },
  ];
}
