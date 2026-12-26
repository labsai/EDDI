import { defaultOperatorConfig, type OperatorConfig } from "@/lib/api/operator";
import { upgradeBlocker } from "./operator-revision";
import { defaultOperatorPromptBody } from "./system-prompt";
import { toVaultRef } from "./vault-ref";

/*
 * What the operator page needs to know about the operator's instructions: how the
 * form is seeded, and what an upgrade does to the stored text.
 *
 * Imports the whole prompt, so only the lazily loaded operator page may import
 * this module. Whether an upgrade is due at all needs no prompt and is in
 * `operator-revision.ts`, which every page loads.
 */

/** The config to seed the activation form with. */
export function seedConfig(existing: OperatorConfig | null | undefined): OperatorConfig {
  if (existing) return existing;
  // The body follows the scope the default config sets, so the seeded text can
  // never describe a capability that config does not grant.
  const fresh = defaultOperatorConfig("");
  return { ...fresh, promptBody: defaultOperatorPromptBody(fresh.scope) };
}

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
