import type { TFunction } from "i18next";
import { LLM_PROVIDERS, getProviderConfig } from "../../../lib/api/agent-setup";
import { getDefaultBaseUrl } from "../../../lib/llm-provider-catalog";
import {
  acceptsOptionalApiKey,
  llmSetupProblem,
  requestBaseUrl,
  type LlmSetupProblem,
} from "../../../lib/model-suggestions";

export interface MemberSlot {
  id: string; // unique client-side ID (crypto.randomUUID())
  displayName: string;
  role: string;
  mode: "existing" | "new";
  /** For `existing` mode: the agent the user picked. Never written by creation. */
  agentId: string;
  /**
   * For `new` mode: the id a previous, partially failed creation attempt
   * minted for this advisor, so a retry reuses it instead of deploying a
   * duplicate. Kept separate from `agentId` — when the two shared one field,
   * picking an existing agent and then switching back to "Create new advisor"
   * left the id behind, and the wizard silently reused that agent instead of
   * creating anything, with no prompt or key ever required.
   */
  createdAgentId: string;
  // For new — each may be blank to inherit the workforce-wide LlmDefaults.
  systemPrompt: string;
  provider: string;
  model: string;
  apiKey: string;
  baseUrl: string;
}

/**
 * Client-side mirror of what `POST /administration/agents/setup` will refuse,
 * so the wizard can say so on the Team step instead of discovering it
 * mid-creation — after it has already provisioned the advisors ahead of the
 * failing one in the list.
 *
 * `AgentSetupService.setupAgent` rejects, in this order: a blank name, a blank
 * system prompt, and a missing API key for any provider that is not local
 * (`isLocalLlmProvider`: ollama, jlama, bedrock, oracle-genai). A blank
 * provider falls back to `DEFAULT_PROVIDER` — anthropic — which needs a key,
 * so "no provider, no key" is the common failure, not the safe default.
 *
 * Lives outside `team-builder.tsx` so that file keeps exporting components
 * only (react-refresh/only-export-components).
 */

/** Provider/model/key/endpoint shared by every new advisor that does not set its own. */
export interface LlmDefaults {
  provider: string;
  model: string;
  apiKey: string;
  baseUrl: string;
}

/** Mirrors `AgentSetupService.DEFAULT_PROVIDER`. */
export const BACKEND_DEFAULT_PROVIDER = "anthropic";

export const INITIAL_LLM_DEFAULTS: LlmDefaults = {
  provider: BACKEND_DEFAULT_PROVIDER,
  model: getProviderConfig(BACKEND_DEFAULT_PROVIDER)?.defaultModel ?? "",
  apiKey: "",
  baseUrl: "",
};

/**
 * Whether a member's key may be the team's: same provider AND same endpoint as
 * the defaults (its base URL blank, or naming the host the defaults' does). A
 * key is never sent to a host it was not entered for.
 */
export function sharesDefaultEndpoint(
  member: Pick<LlmDefaults, "provider" | "baseUrl">,
  defaults: LlmDefaults,
): boolean {
  if (member.provider && member.provider !== defaults.provider) return false;
  const own = member.baseUrl.trim();
  if (!own) return true;
  return own === (defaults.baseUrl.trim() || getDefaultBaseUrl(defaults.provider));
}

/**
 * The provider/model/key/endpoint that will actually be sent for a `new` advisor.
 *
 * Model and base URL are inherited only from defaults on the same provider, and
 * the key only when the endpoint is the same too (see
 * {@link sharesDefaultEndpoint}).
 *
 * A key is dropped when the effective provider takes none. The shared defaults
 * are inherited by every advisor, so an advisor switched to Ollama would
 * otherwise still carry the team's Anthropic key into its setup request —
 * where the backend vaults it and writes a reference into an LLM config that
 * has no use for it. The UI already hides the field in that case; this makes
 * the request match what the UI shows.
 */
export function effectiveLlm(member: MemberSlot, defaults: LlmDefaults): LlmDefaults {
  const provider = member.provider || defaults.provider;
  const sameProvider = provider === defaults.provider;
  const takesKey = providerNeedsKey(provider) || acceptsOptionalApiKey(provider);
  const sharedKey = sharesDefaultEndpoint(member, defaults) ? defaults.apiKey : "";
  return {
    provider,
    model: member.model || (sameProvider ? defaults.model : (getProviderConfig(provider)?.defaultModel ?? "")),
    apiKey: takesKey ? member.apiKey || sharedKey : "",
    baseUrl: requestBaseUrl(provider, member.baseUrl.trim() || (sameProvider ? defaults.baseUrl : "")) ?? "",
  };
}

/** The message for an {@link LlmSetupProblem}, shared by both team wizards. */
export function llmProblemMessage(problem: LlmSetupProblem, provider: string, t: TFunction): string {
  if (problem === "model") {
    return t("llmProviders.modelRequired", "{{provider}} has no default model. Enter the model id your server serves.", {
      provider: providerLabel(provider),
    });
  }
  if (problem === "baseUrl") {
    if (provider === "azure-openai") {
      return t("llmProviders.baseUrl.requiredAzure", "{{provider}}: enter your resource endpoint.", {
        provider: providerLabel(provider),
      });
    }
    return t("llmProviders.baseUrl.required", "{{provider}}: enter your server's base URL.", {
      provider: providerLabel(provider),
    });
  }
  return t("llmProviders.baseUrl.invalid", "Enter a valid http:// or https:// URL.");
}

/**
 * Providers `AgentSetupService.isLocalLlmProvider` accepts without an API key:
 * ollama/jlama run locally, bedrock uses the AWS credential chain, oracle-genai
 * reads `~/.oci/config`.
 *
 * Deliberately NOT `LLM_PROVIDERS[].needsKey`. That flag decides whether the UI
 * *offers* a key field and disagrees with the backend on `gemini-vertex`, which
 * it marks keyless while `isLocalLlmProvider` does not — so trusting it would
 * let the wizard wave through the one request the server is certain to reject,
 * which is exactly the late failure this whole screen exists to prevent.
 */
const BACKEND_KEYLESS_PROVIDERS = new Set([
  "ollama",
  "jlama",
  "bedrock",
  "oracle-genai",
  // A self-hosted OpenAI-compatible server: the key is optional.
  "openai-compatible",
]);

/**
 * Whether the backend will demand an API key for this provider. Unknown and
 * blank providers count as needing one — blank resolves to anthropic on the
 * server, and the backend's own check is an allow-list, so anything it does not
 * recognise needs a key there too.
 */
/**
 * What the backend will read this provider as: trimmed, lower-cased, and blank
 * resolved to `DEFAULT_PROVIDER` — the same normalisation `resolveParams`
 * applies server-side. Shared so `providerNeedsKey` and `providerLabel` can
 * never disagree about what a given value means.
 */
function normalizeProvider(provider: string): string {
  return provider.trim().toLowerCase() || BACKEND_DEFAULT_PROVIDER;
}

export function providerNeedsKey(provider: string): boolean {
  return !BACKEND_KEYLESS_PROVIDERS.has(normalizeProvider(provider));
}

/**
 * Display name for a provider id. A blank id is what the backend resolves to
 * anthropic, so it is labelled as such rather than as an empty string.
 */
export function providerLabel(provider: string): string {
  const id = normalizeProvider(provider);
  return LLM_PROVIDERS.find((p) => p.id === id)?.name ?? id;
}

export type MemberIssue =
  | "name"
  | "agent"
  | "prompt"
  | LlmSetupProblem
  | "apiKey"
  /** A key is needed and the team's may not be used: another provider or endpoint. */
  | "ownApiKey"
  | "admin";

/**
 * The first required field a member slot is still missing, or null when it is
 * complete. Ordered the way the backend validates, so fixing issues top-down
 * never surfaces one the server would have raised earlier.
 */
export function memberIssue(
  member: MemberSlot,
  defaults: LlmDefaults,
  /**
   * False for a role that cannot call `POST /administration/agents/setup`
   * (eddi-admin only): a new advisor would fail with a 403 after the earlier
   * ones were already created, so it is reported here instead.
   */
  mayCreateAgents = true,
): MemberIssue | null {
  if (!member.displayName.trim()) return "name";
  if (member.mode === "existing") return member.agentId.trim() ? null : "agent";
  // Already provisioned by an earlier, partially failed attempt — nothing to
  // validate; it will be reused as is.
  if (member.createdAgentId) return null;
  if (!mayCreateAgents) return "admin";
  if (!member.systemPrompt.trim()) return "prompt";
  const llm = effectiveLlm(member, defaults);
  const problem = llmSetupProblem(llm.provider, llm.model, llm.baseUrl);
  if (problem) return problem;
  if (providerNeedsKey(llm.provider) && !llm.apiKey.trim()) {
    return sharesDefaultEndpoint(member, defaults) ? "apiKey" : "ownApiKey";
  }
  return null;
}

/**
 * A usable first draft of a system prompt from what the wizard already knows
 * about the advisor. Templates apply it to every role they seed, so picking
 * "Advisory Board" no longer means writing five prompts before anything can be
 * created; a custom advisor can insert it with one click and edit from there.
 */
export function starterPrompt(displayName: string, role: string, t: TFunction): string {
  const name = displayName.trim();
  const roleText = role.trim();
  // Four shapes so a blank name or role never leaves a dangling comma
  // ("You are , the Finance voice…").
  if (name && roleText) {
    return t(
      "Workforce.wizard.starterPrompt",
      "You are {{name}}, the {{role}} voice on this team. Speak from that perspective: give clear, well-reasoned, actionable input, name the risks and trade-offs you see, and keep your contribution focused on what you know best.",
      { name, role: roleText },
    );
  }
  if (name) {
    return t(
      "Workforce.wizard.starterPromptNoRole",
      "You are {{name}}, a member of this team. Give clear, well-reasoned, actionable input, name the risks and trade-offs you see, and keep your contribution focused.",
      { name },
    );
  }
  if (roleText) {
    return t(
      "Workforce.wizard.starterPromptRoleOnly",
      "You are the {{role}} voice on this team. Speak from that perspective: give clear, well-reasoned, actionable input, name the risks and trade-offs you see, and keep your contribution focused on what you know best.",
      { role: roleText },
    );
  }
  return t(
    "Workforce.wizard.starterPromptBare",
    "You are a member of this team. Give clear, well-reasoned, actionable input, name the risks and trade-offs you see, and keep your contribution focused.",
  );
}
