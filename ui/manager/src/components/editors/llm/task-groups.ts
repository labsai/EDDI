/**
 * How the settings of one LLM task are grouped in the form, and what the groups
 * say about themselves while collapsed. Everything here is computed from the
 * task document, never from UI state, so a task that was just added, or one that
 * holds only defaults, shows a short form.
 */
import type { LlmTask } from "@eddi/app-kit/components/editors/llm/types";
import { AGENT_OPS_SLUGS, HIDDEN_PARAM_KEYS } from "@eddi/app-kit/components/editors/llm/types";
import { containsConnectionReference, wrapsConnectionReference } from "@eddi/app-kit/lib/secret-reference";
import { SELF_HOSTED_PROVIDER_ID } from "@eddi/app-kit/lib/llm-provider-catalog";
import { PARAMETER_CATALOG, catalogKeys } from "@/lib/llm-parameter-catalog";
import { validateToolApprovals } from "@/lib/hitl-tool-approvals";
import { DOCUMENTS_DECIMAL_PATHS, documentsValue, type DocumentsNumberPath } from "@/lib/documents/documents-config";
import { dedicatedParamKeys } from "./model-params";
import { buildGroupViews, numberProblem, asStringParams } from "./model-settings/model-settings-utils";
import { blockingRegexProblem } from "./guardrails";
import { MAX_FIELDS, MAX_TOOL_PATTERNS, pointerProblem, toolPatternProblem } from "./tool-call-guardrails";
import { validateCascade } from "./cascade/cascade-validation";
import { LARGE_NUMBERS, SUMMARY_NUMBERS } from "../llm-large-documents-fields";

export const GROUP_IDS = ["tools", "model", "context", "safety", "cost", "reliability", "advanced"] as const;
export type GroupId = (typeof GROUP_IDS)[number];

export const GROUP_SECTIONS = {
  tools: ["builtInTools", "workflowTools", "toolUris", "a2a", "agentOps", "toolResponses"],
  model: ["modelSettings"],
  context: ["historyLimit", "tokenWindow", "summary", "toolContext", "rag", "documents"],
  safety: ["promptSafety", "guardrails", "toolCallGuardrails", "toolApprovals"],
  cost: ["budget", "pricing", "toolLimits"],
  reliability: ["cascade", "retry", "validation"],
  advanced: ["otherParams", "prePost"],
} as const satisfies Record<GroupId, readonly string[]>;

export type SectionId = (typeof GROUP_SECTIONS)[GroupId][number];

/**
 * Where every field of a task is edited. `essentials` are always visible,
 * `json` has no form control. Exhaustive over {@link LlmTask}, so a field added
 * to the type does not compile until it is given a place.
 */
export const FIELD_PLACEMENT: Record<keyof LlmTask, SectionId | "essentials" | "json"> = {
  actions: "essentials",
  id: "essentials",
  type: "essentials",
  description: "essentials",
  // model, credential, temperature, systemMessage are essentials; the rest of
  // the map is split between Model settings and Other parameters.
  parameters: "essentials",
  enableBuiltInTools: "builtInTools",
  builtInToolsWhitelist: "builtInTools",
  enableHttpCallTools: "workflowTools",
  enableMcpCallTools: "workflowTools",
  tools: "toolUris",
  a2aAgents: "a2a",
  agentOps: "agentOps",
  toolResponseLimits: "toolResponses",
  conversationHistoryLimit: "historyLimit",
  maxContextTokens: "tokenWindow",
  anchorFirstSteps: "tokenWindow",
  conversationSummary: "summary",
  toolContext: "toolContext",
  knowledgeBases: "rag",
  enableWorkflowRag: "rag",
  ragDefaults: "rag",
  httpCallRag: "rag",
  retrievalAugmentor: "json",
  documents: "documents",
  counterweight: "promptSafety",
  identityMasking: "promptSafety",
  inputGuardrails: "guardrails",
  outputGuardrails: "guardrails",
  toolCallGuardrails: "toolCallGuardrails",
  toolApprovals: "toolApprovals",
  maxBudgetPerConversation: "budget",
  enableCostTracking: "budget",
  enableToolCaching: "budget",
  inputPricePer1M: "pricing",
  outputPricePer1M: "pricing",
  pricing: "pricing",
  maxToolIterations: "toolLimits",
  maxToolCallsPerIteration: "toolLimits",
  maxToolCallsPerTurn: "toolLimits",
  toolRepeatGuard: "toolLimits",
  toolQuotas: "toolLimits",
  enableRateLimiting: "toolLimits",
  defaultRateLimit: "toolLimits",
  toolRateLimits: "toolLimits",
  modelCascade: "cascade",
  retry: "retry",
  responseValidation: "validation",
  streamingTimeoutSeconds: "validation",
  preRequest: "prePost",
  postResponse: "prePost",
  responseObjectName: "json",
  responseMetadataObjectName: "json",
  nonBlankFields: "json",
  streamTextField: "json",
  fieldAliases: "json",
  answerMode: "json",
  answerToolName: "json",
  answerToolChoice: "json",
  onError: "json",
  circuitBreaker: "json",
};

/** Keys of `parameters` that the free-form "Other parameters" grid edits. */
export function otherParamKeys(task: LlmTask): string[] {
  const dedicated = dedicatedParamKeys(task.type);
  const catalogued = catalogKeys(PARAMETER_CATALOG, task.type);
  return Object.keys(task.parameters ?? {}).filter(
    (k) => !HIDDEN_PARAM_KEYS.has(k) && !dedicated.has(k) && !catalogued.has(k),
  );
}

/** The catalog-driven views of the task's model settings (temperature is edited above). */
function modelViews(task: LlmTask) {
  const own = asStringParams(task.parameters);
  return buildGroupViews(PARAMETER_CATALOG, task.type, own, own, new Set(["temperature"]));
}

export function configuredModelSettings(task: LlmTask): number {
  return modelViews(task).reduce((n, g) => n + g.configured, 0);
}

/** True when any leaf differs from nothing: `{}`, `[]`, `""` and absent are not set. */
function present(value: unknown): boolean {
  if (value === undefined || value === null || value === "") return false;
  if (Array.isArray(value)) return value.length > 0;
  if (typeof value === "object") return Object.values(value).some(present);
  return true;
}

const differs = (value: unknown, fallback: unknown) => value !== undefined && value !== null && value !== fallback;

export function sectionSet(task: LlmTask, section: SectionId): boolean {
  switch (section) {
    case "builtInTools":
      return !!task.enableBuiltInTools || present(task.builtInToolsWhitelist);
    case "workflowTools":
      return task.enableHttpCallTools === false || task.enableMcpCallTools === false;
    case "toolUris":
      return present(task.tools);
    case "a2a":
      return (task.a2aAgents?.length ?? 0) > 0;
    case "agentOps":
      return present(task.agentOps) || AGENT_OPS_SLUGS.some((s) => task.builtInToolsWhitelist?.includes(s));
    case "toolResponses": {
      const l = task.toolResponseLimits;
      return (
        differs(l?.defaultMaxChars, 50000) ||
        differs(l?.truncationStrategy, "truncate") ||
        present(l?.perToolLimits) ||
        present(l?.summarizerModel)
      );
    }
    case "modelSettings":
      return configuredModelSettings(task) > 0;
    case "historyLimit":
      return differs(task.conversationHistoryLimit, 10);
    case "tokenWindow":
      return differs(task.maxContextTokens, -1) || differs(task.anchorFirstSteps, 2);
    case "summary":
      return !!task.conversationSummary?.enabled;
    case "toolContext":
      // A present block is on unless it says otherwise.
      return !!task.toolContext && task.toolContext.enabled !== false;
    case "rag":
      return (
        present(task.knowledgeBases) ||
        !!task.enableWorkflowRag ||
        present(task.ragDefaults) ||
        present(task.httpCallRag) ||
        present(task.retrievalAugmentor)
      );
    case "documents":
      return present(task.documents);
    case "promptSafety":
      return (
        !!task.counterweight?.enabled ||
        present(task.counterweight?.customInstructions) ||
        !!task.identityMasking?.enabled ||
        present(task.identityMasking?.rules)
      );
    case "guardrails":
      return present(task.inputGuardrails) || present(task.outputGuardrails);
    case "toolCallGuardrails":
      return (task.toolCallGuardrails?.length ?? 0) > 0;
    case "toolApprovals":
      // An empty block still replaces the agent's approvals, so it counts.
      return !!task.toolApprovals;
    case "budget":
      return (
        present(task.maxBudgetPerConversation) ||
        task.enableCostTracking === false ||
        task.enableToolCaching === false
      );
    case "pricing":
      return present(task.inputPricePer1M) || present(task.outputPricePer1M) || present(task.pricing);
    case "toolLimits":
      return (
        differs(task.maxToolIterations, 10) ||
        differs(task.maxToolCallsPerIteration, 20) ||
        differs(task.maxToolCallsPerTurn, 100) ||
        present(task.toolRepeatGuard) ||
        present(task.toolQuotas) ||
        task.enableRateLimiting === false ||
        differs(task.defaultRateLimit, 100) ||
        present(task.toolRateLimits)
      );
    case "cascade":
      return !!task.modelCascade?.enabled || present(task.modelCascade?.steps);
    case "retry": {
      const r = task.retry;
      return (
        differs(r?.maxAttempts, 3) ||
        differs(r?.backoffDelayMs, 1000) ||
        differs(r?.backoffMultiplier, 2) ||
        differs(r?.maxBackoffDelayMs, 10000) ||
        present(r?.honorRetryAfter) ||
        present(r?.maxRetryAfterMs) ||
        present(r?.jitterRatio)
      );
    }
    case "validation":
      return present(task.responseValidation) || present(task.streamingTimeoutSeconds);
    case "otherParams":
      return otherParamKeys(task).length > 0;
    case "prePost":
      return present(task.preRequest) || present(task.postResponse);
  }
}

/** Paths of the number fields under `documents`. */
export const DOCUMENT_NUMBERS: readonly string[] = [
  "split.pagesPerUnit",
  "split.maxUnitTokens",
  "split.minUnitTokens",
  "split.maxUnits",
  "images.maxPerUnit",
  "images.maxEdgePx",
  "images.minEdgePx",
  "images.renderDpi",
  "sharing.maxFilesPerShare",
  "sharing.maxSharesPerTurn",
  "sharing.maxDepth",
  "library.maxCardsRecalled",
  "library.retentionDays",
  ...LARGE_NUMBERS,
  ...SUMMARY_NUMBERS,
  ...DOCUMENTS_DECIMAL_PATHS,
];

const connectionRefused = (values: unknown[]) => values.some((v) => containsConnectionReference(String(v ?? "")));

/**
 * A value in this section that the editor or the server will not accept, or
 * that silently does nothing. Such a section opens by itself.
 */
export function sectionProblem(task: LlmTask, section: SectionId): boolean {
  switch (section) {
    case "a2a":
      return (task.a2aAgents ?? []).some((a) => wrapsConnectionReference(a.apiKey ?? ""));
    case "modelSettings": {
      const catalogued = catalogKeys(PARAMETER_CATALOG, task.type);
      const dedicated = dedicatedParamKeys(task.type);
      return (
        modelViews(task).some(
          (g) =>
            g.rejectedConfigured > 0 ||
            g.params.some(
              (p) => p.configured && !/\$\{|\{/.test(p.value ?? "") && (p.param.type === "int" || p.param.type === "double") && !!numberProblem(p.value ?? "", p.param),
            ),
        ) ||
        connectionRefused(
          Object.entries(task.parameters ?? {})
            .filter(([k]) => catalogued.has(k) && !dedicated.has(k))
            .map(([, v]) => v),
        )
      );
    }
    case "documents":
      return DOCUMENT_NUMBERS.some((p) => {
        const v = documentsValue(task.documents, p as DocumentsNumberPath);
        return typeof v === "number" && v < 0;
      });
    case "guardrails":
      return [...(task.inputGuardrails ?? []), ...(task.outputGuardrails ?? [])].some((g) => !!blockingRegexProblem(g));
    case "toolCallGuardrails":
      return (task.toolCallGuardrails ?? []).some(
        (g) =>
          (g.tools ?? []).length === 0 ||
          (g.tools ?? []).length > MAX_TOOL_PATTERNS ||
          (g.tools ?? []).some(toolPatternProblem) ||
          (g.fields ?? []).length > MAX_FIELDS ||
          (g.fields ?? []).some(pointerProblem),
      );
    case "toolApprovals":
      return !!task.toolApprovals && Object.values(validateToolApprovals(task.toolApprovals)).some(Boolean);
    case "toolLimits":
      return Object.values(task.toolQuotas?.tools ?? {}).some((r) => r.limit === undefined || r.limit < 1);
    case "cascade":
      return validateCascade(task).some((i) => i.level === "error");
    case "otherParams": {
      const keys = otherParamKeys(task);
      if (task.type === SELF_HOSTED_PROVIDER_ID && !task.parameters?.baseUrl?.trim()) return true;
      return connectionRefused(keys.map((k) => task.parameters?.[k]));
    }
    default:
      return false;
  }
}
