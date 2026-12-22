import revisionFile from "./operator-revision.json";
import { endpointsForScope } from "./tool-scopes";
import { defaultOperatorPromptBody } from "./system-prompt";
import { toVaultRef } from "./vault-ref";
import { getProviderConfig } from "@eddi/app-kit/lib/api/agent-setup";
import { isBaseUrlRequired, isProvisionableBySetup } from "@eddi/app-kit/lib/model-suggestions";
import type { OperatorConfig } from "@/lib/api/operator";

export { operatorProvisioningSource } from "./provisioning-source";

/**
 * The operator's provisioning revision — the answer to "is the operator running
 * on this deployment the one this Manager would build today?"
 *
 * Everything the Manager bakes into the operator agent at activation (the
 * safety preamble, the default instructions, the endpoint allow-list, the
 * approval gate) is a SNAPSHOT: it is written onto the agent and never changes
 * again by itself. A Manager release that teaches the operator something new
 * therefore reaches no operator activated before it unless this number goes up.
 *
 * The number is `baseRevision` from `operator-revision.json` plus the number of
 * revision notes (`.txt` files) in `revisions/` — one file per change, under a name no other
 * branch picks. It used to be a single integer every operator PR incremented,
 * next to a fingerprint of the whole provisioning source: two open operator PRs
 * then always conflicted on the same two lines, and every merge re-conflicted
 * the rest. Two new files never conflict, and two merged notes count as two
 * revisions, which is exactly right for the combined change.
 *
 * The backend's `OperatorRevisionCheck` computes the same sum: Maven copies the
 * JSON and writes the list of notes onto the classpath. The `Operator revision note`
 * step of CI's `UI Manager Checks` (`scripts/check-operator-revision.mjs`) keeps the count honest by failing
 * a PR that changes {@link operatorProvisioningSource} without adding a note.
 */
export const OPERATOR_BASE_REVISION: number = revisionFile.baseRevision;

/**
 * Whether a file under `revisions/` is a revision note: every `.txt` file. Not
 * Markdown: CI's backend path filter matches every `.md` under `ui/` (for the
 * documentation link test), so a Markdown note would run the whole Java suite on
 * every operator PR. The README is the directory's only `.md`. The backend's Maven
 * step and the CI check apply the same rule; `operator-revision.test.ts` holds
 * this one to the files on disk.
 */
export function isRevisionNote(fileName: string): boolean {
  const name = fileName.slice(fileName.lastIndexOf("/") + 1);
  return name.endsWith(".txt");
}

/** The revision notes this build carries, by path (the glob is resolved at build time). */
// Eager and raw: a lazy glob would make every note a dynamic import of a text file,
// which vitest never loads but the production build would try to bundle.
export const OPERATOR_REVISION_NOTES: readonly string[] = Object.keys(
  import.meta.glob("./revisions/*.txt", { query: "?raw", import: "default", eager: true }),
)
  .filter(isRevisionNote)
  .sort();

export const OPERATOR_REVISION: number = OPERATOR_BASE_REVISION + OPERATOR_REVISION_NOTES.length;

/**
 * What an upgrade would do to the operator's instructions (the editable body).
 *
 * - `default` — the admin never edited them; the upgrade installs the new
 *   default. Nothing of theirs is lost.
 * - `customized` — they did; the upgrade keeps their text unless they choose the
 *   new default.
 * - `unknown` — a config written before this was tracked, whose text differs
 *   from today's default. It is either an older default or the admin's own
 *   edit, and nothing stored can tell the two apart, so the admin chooses.
 */
export type InstructionsState = "default" | "customized" | "unknown";

/** Why an upgrade cannot run in one click and needs the full form instead. */
export type UpgradeBlocker = "provider" | "credential" | "llmBaseUrl";

export interface OperatorUpgradeAssessment {
  /** True when the deployed operator predates this Manager's revision. */
  needed: boolean;
  /** 0 for a config written before revisions were recorded. */
  provisionedRevision: number;
  currentRevision: number;
  /** Tools the upgrade adds. `null` when the old grant was not recorded. */
  addedEndpoints: string[] | null;
  /** Tools the upgrade removes. `null` when the old grant was not recorded. */
  removedEndpoints: string[] | null;
  instructions: InstructionsState;
  /** Set when the one-click upgrade cannot reproduce the current settings. */
  blocker: UpgradeBlocker | null;
}

/** Whether a stored config is running an operator that could be upgraded at all. */
function isLiveOperator(config: OperatorConfig | null | undefined): config is OperatorConfig {
  return Boolean(config?.enabled && config.agentId);
}

/**
 * Whether the operator's stored instructions are an untouched default, an edit,
 * or — on a config written before `promptBodyIsDefault` existed — unknowable.
 */
export function instructionsState(config: OperatorConfig): InstructionsState {
  if (config.promptBodyIsDefault === true) return "default";
  if (config.promptBodyIsDefault === false) return "customized";
  // Legacy config: equality with today's default is the only evidence there is.
  return config.promptBody === defaultOperatorPromptBody(config.scope) ? "default" : "unknown";
}

/**
 * Why the stored config is not enough to rebuild this operator without asking.
 *
 * The form holds two things an older config may not have: a plaintext model
 * key (never stored, by design — only a vault key NAME is) and a local model
 * server's base URL (`llmBaseUrl`, stored since named providers arrived). An
 * operator activated with either missing needs the form once.
 */
export function upgradeBlocker(config: OperatorConfig): UpgradeBlocker | null {
  if (!isProvisionableBySetup(config.provider)) return "provider";
  const needsKey = getProviderConfig(config.provider)?.needsKey ?? true;
  if (needsKey && !config.credentialKey) return "credential";
  if (isBaseUrlRequired(config.provider) && !config.llmBaseUrl?.trim()) return "llmBaseUrl";
  return null;
}

/**
 * Compare a stored operator config with what this Manager would provision.
 *
 * Returns `null` when there is no live operator to assess — an inactive or
 * paused one is upgraded by activating it again, which always provisions the
 * current revision.
 */
export function assessOperatorUpgrade(
  config: OperatorConfig | null | undefined,
): OperatorUpgradeAssessment | null {
  if (!isLiveOperator(config)) return null;
  const provisionedRevision = config.provisionedRevision ?? 0;
  const current = endpointsForScope(config.scope);
  const previous = config.provisionedEndpoints ?? null;
  return {
    needed: provisionedRevision < OPERATOR_REVISION,
    provisionedRevision,
    currentRevision: OPERATOR_REVISION,
    addedEndpoints: previous ? current.filter((e) => !previous.includes(e)) : null,
    removedEndpoints: previous ? previous.filter((e) => !current.includes(e)) : null,
    instructions: instructionsState(config),
    blocker: upgradeBlocker(config),
  };
}

/** What the admin chose to do with the instructions during an upgrade. */
export type InstructionsChoice = "use-new-default" | "keep-current";

export interface UpgradeRequest {
  config: OperatorConfig;
  apiKey: string;
  baseUrl?: string;
}

/**
 * The activation request that upgrades this operator in one click: every admin
 * choice carried over, only the Manager-derived parts rebuilt.
 *
 * An upgrade is a REPLACEMENT, exactly like Reconfigure — `setup-api` only ever
 * creates, so the new operator gets a new agent id, passes every activation
 * check (spec, gate read-back, gate dry-run, background probes), and only then
 * retires the old one. That is deliberate: it reuses the one path that already
 * proves a new operator safe, rather than a second path that edits a live one.
 *
 * `null` when {@link upgradeBlocker} says the stored config cannot reproduce the
 * settings; the caller then opens the full form.
 */
export function buildUpgradeRequest(
  config: OperatorConfig,
  choice: InstructionsChoice,
): UpgradeRequest | null {
  if (upgradeBlocker(config)) return null;
  const promptBody =
    choice === "use-new-default" ? defaultOperatorPromptBody(config.scope) : config.promptBody;
  return {
    config: { ...config, promptBody },
    apiKey: config.credentialKey ? toVaultRef(config.credentialKey) : "",
    baseUrl: config.llmBaseUrl?.trim() || undefined,
  };
}

let loggedOutdated = false;

/**
 * One console line per page load when the operator is out of date — for the
 * admin who reads the browser console before any banner. Mirrors the backend's
 * startup warning. Exported for tests, which reset it.
 */
export function logOutdatedOnce(assessment: OperatorUpgradeAssessment | null): void {
  if (!assessment?.needed || loggedOutdated) return;
  loggedOutdated = true;
  console.warn(
    `[operator] The Platform Operator was provisioned at revision ${assessment.provisionedRevision}; ` +
      `this Manager ships revision ${assessment.currentRevision}. Its instructions and tools are out of date — ` +
      "open /manage/operator and choose Upgrade.",
  );
}

/** Test hook: re-arm {@link logOutdatedOnce}. */
export function resetOutdatedLogForTests(): void {
  loggedOutdated = false;
}
