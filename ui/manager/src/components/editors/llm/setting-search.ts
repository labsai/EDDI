/**
 * What "Find a setting" looks through: for each group and section, the JSON
 * field names it edits and the translation keys of its labels and descriptions,
 * so a search works in the reader's language and by the name in the JSON.
 */
import { PARAMETER_CATALOG, findProvider } from "@/lib/llm-parameter-catalog";
import { matchesFilter } from "./model-settings/model-settings-utils";
import { DOCUMENT_NUMBERS, GROUP_SECTIONS, otherParamKeys, type GroupId, type SectionId } from "./task-groups";
import { LLM_LARGE_PATHS } from "../llm-large-documents-fields";
import { LLM_LIBRARY_PATHS } from "../llm-library-fields";
import type { LlmTask } from "@eddi/app-kit/components/editors/llm/types";

type Translate = (key: string) => string;

interface Terms {
  keys: readonly string[];
  json: readonly string[];
}

// These two namespaces are not under `llmEditor`.
const k = (names: string) =>
  names.split(" ").map((n) => (/^(toolCallGuardrails|modelPrices)\./.test(n) ? n : `llmEditor.${n}`));
const d = (names: string) => names.split(" ").map((n) => `llmEditor.documents.${n}`);
const j = (names: string) => names.split(" ");

export const SECTION_TERMS: Record<SectionId, Terms> = {
  builtInTools: {
    keys: k("group.builtInTools enableBuiltInTools allTools selectSpecific availableTools"),
    json: j("enableBuiltInTools builtInToolsWhitelist"),
  },
  workflowTools: {
    keys: k("toolSources enableHttpCallTools enableHttpCallToolsDesc enableMcpCallTools enableMcpCallToolsDesc"),
    json: j("enableHttpCallTools enableMcpCallTools"),
  },
  toolUris: { keys: k("httpCallTools httpCallToolsHint addTool"), json: j("tools") },
  a2a: {
    keys: k("a2aAgents a2aAgentsDesc a2aName a2aSkillsFilter a2aTimeout addA2aAgent"),
    json: j("a2aAgents url name apiKey timeoutMs skillsFilter"),
  },
  agentOps: {
    keys: k("agentOps agentOpsDesc agentOpsScorecard agentOpsBudget agentOpsFollowUp agentOpsGroups agentOpsMaxAmount"),
    json: j("agentOps scorecard budgetProposal followUp team_scorecard propose_team_budget schedule_followup"),
  },
  toolResponses: {
    keys: k("toolResponseLimits toolResponseLimitsDesc defaultMaxChars truncationStrategy summarizerModel perToolLimits"),
    json: j("toolResponseLimits defaultMaxChars truncationStrategy summarizerModel perToolLimits"),
  },
  modelSettings: { keys: k("modelSettings.title"), json: j("modelSettings") },
  historyLimit: { keys: k("historyLimit"), json: j("conversationHistoryLimit") },
  tokenWindow: {
    keys: k("tokenWindow tokenWindowDesc maxContextTokens anchorFirstSteps"),
    json: j("maxContextTokens anchorFirstSteps"),
  },
  summary: {
    keys: k(
      "conversationMemory conversationMemoryDesc enableSummary summaryProvider summaryModel recentWindow maxRecallTurns maxSummaryTokens excludeProps summarizationPrompt",
    ),
    json: j(
      "conversationSummary llmProvider llmModel maxSummaryTokens recentWindowSteps maxRecallTurns excludePropertiesFromSummary summarizationPrompt",
    ),
  },
  toolContext: {
    keys: k("toolContext toolContextDesc enableToolContext toolContextPin toolContextExclude toolContextArgumentsOnly toolContextResult"),
    json: j("toolContext maxTurns maxTokens maxPinned includeFailed pin exclude argumentsOnly itemFields dropFields"),
  },
  rag: {
    keys: k("ragConfig ragDesc knowledgeBases knowledgeBasesHint enableWorkflowRag ragDefaults httpCallRag ragMaxResults ragMinScore"),
    json: j("knowledgeBases enableWorkflowRag ragDefaults httpCallRag retrievalAugmentor maxResults minScore contextTemplate"),
  },
  documents: {
    keys: d(
      "title desc handling unitForm delegation advanced splitStrategy pagesPerUnit maxUnits imagesGroup imagesMode pageRender tablesImage sharingGroup maxDepth libraryGroup libraryEnabled libraryPromote libraryScopes libraryTeams libraryMemoryCard largeGroup summaryGroup summaryLlm",
    ),
    json: [
      ...j("documents structure unitForm split images tables sharing delegation split.strategy images.mode images.pageRender tables.image"),
      ...DOCUMENT_NUMBERS,
      ...LLM_LIBRARY_PATHS,
      ...LLM_LARGE_PATHS,
    ],
  },
  promptSafety: {
    keys: k(
      "promptSafety counterweight counterweightDesc counterweightLevel counterweightPlacement counterweightCustom identityMasking identityMaskingDesc identityMaskingRules",
    ),
    json: j("counterweight identityMasking level placement customInstructions rules"),
  },
  guardrails: { keys: k("grSectionTitle grIntro grInput grOutput"), json: j("inputGuardrails outputGuardrails") },
  toolCallGuardrails: {
    keys: k("toolCallGuardrails.sectionTitle toolCallGuardrails.intro"),
    json: j("toolCallGuardrails"),
  },
  toolApprovals: {
    keys: k("toolApprovals toolApprovalsDesc toolApprovalsEnable"),
    json: j("toolApprovals requireApproval exempt pauseReason approvalTimeout"),
  },
  budget: {
    keys: k("budgetCosts maxBudget costTracking toolCaching"),
    json: j("maxBudgetPerConversation enableCostTracking enableToolCaching"),
  },
  pricing: {
    keys: k("taskPricing taskPricingDesc cascadeInputPrice cascadeOutputPrice modelPrices.advancedPricing"),
    json: j("inputPricePer1M outputPricePer1M pricing cacheReadPricePer1M cacheWritePricePer1M longContext"),
  },
  toolLimits: {
    keys: k(
      "execution maxToolIterations maxToolCallsPerIteration maxToolCallsPerTurn repeatGuardTitle toolQuotasTitle toolQuotasHint rateLimiting defaultRate toolRateLimits",
    ),
    json: j(
      "maxToolIterations maxToolCallsPerIteration maxToolCallsPerTurn toolRepeatGuard toolQuotas enableRateLimiting defaultRateLimit toolRateLimits",
    ),
  },
  cascade: {
    keys: k("cascade cascadeDesc cascadeEnable cascadeStrategy cascadeEvalStrategy cascadeSteps cascadeInAgent cascadeReturnBest"),
    json: j("modelCascade steps confidenceThreshold evaluationStrategy judgeModel heuristic maxCostPerRun maxTotalDurationMs"),
  },
  retry: {
    keys: k("retryConfig retryDesc retryMaxAttempts retryDelay retryMultiplier retryMaxDelay"),
    json: j("retry maxAttempts backoffDelayMs backoffMultiplier maxBackoffDelayMs"),
  },
  validation: {
    keys: k(
      "responseValidation responseValidationDesc rvEnable rvOnEmpty rvOnTruncation rvOnContentFilter rvOnRefusal rvOnStreamingTimeout streamingTimeoutSeconds",
    ),
    json: j("responseValidation onEmpty onTruncation onContentFilter onRefusal onStreamingTimeout streamingTimeoutSeconds"),
  },
  otherParams: { keys: k("otherParams otherParamsHint modelParams addParam"), json: j("parameters baseUrl timeout logRequests") },
  prePost: {
    keys: k("prePostInstructions prePostDesc preRequest preRequestDesc postResponse postResponseDesc postPropertyInstructions postOutputInstructions postQrInstructions"),
    json: j("preRequest postResponse propertyInstructions outputBuildInstructions qrBuildInstructions"),
  },
};

/** The fields that are always visible above the groups, by their search terms. */
export const ESSENTIAL_TERMS: Terms = {
  keys: k("modelType model modelName deploymentName apiKey accessToken temperature systemPrompt triggerActions description taskId"),
  json: j("type model modelName apiKey temperature systemMessage actions description id"),
};

export const GROUP_TERMS: Record<GroupId, { title: string; description: string }> = {
  tools: { title: "llmEditor.group.tools", description: "llmEditor.group.toolsDesc" },
  model: { title: "llmEditor.modelSettings.title", description: "llmEditor.group.modelDesc" },
  context: { title: "llmEditor.group.context", description: "llmEditor.group.contextDesc" },
  safety: { title: "llmEditor.group.safety", description: "llmEditor.group.safetyDesc" },
  cost: { title: "llmEditor.group.cost", description: "llmEditor.group.costDesc" },
  reliability: { title: "llmEditor.group.reliability", description: "llmEditor.group.reliabilityDesc" },
  advanced: { title: "llmEditor.group.advanced", description: "llmEditor.group.advancedDesc" },
};

export interface SearchResult {
  essentials: boolean;
  /** Groups whose own name or description matches: all their sections stay. */
  groups: ReadonlySet<GroupId>;
  sections: ReadonlySet<SectionId>;
}

/** Null while the search box is empty: nothing is filtered then. */
export function searchSettings(query: string, task: LlmTask, t: Translate): SearchResult | null {
  const q = query.trim().toLowerCase();
  if (!q) return null;
  const has = (text: string) => text.toLowerCase().includes(q);
  const match = (terms: Terms) => terms.json.some(has) || terms.keys.some((key) => has(t(key)));
  const groups = new Set<GroupId>();
  const sections = new Set<SectionId>();
  for (const [group, ids] of Object.entries(GROUP_SECTIONS) as [GroupId, readonly SectionId[]][]) {
    const { title, description } = GROUP_TERMS[group];
    if (has(t(title)) || has(t(description))) groups.add(group);
    for (const id of ids) if (match(SECTION_TERMS[id])) sections.add(id);
  }
  // The catalog knows each model setting by name and description.
  if (findProvider(PARAMETER_CATALOG, task.type)?.params.some((p) => p.key !== "temperature" && matchesFilter(p, q))) {
    sections.add("modelSettings");
  }
  // Free-form parameters are found by the name the author gave them.
  if (otherParamKeys(task).some(has)) sections.add("otherParams");
  return { essentials: match(ESSENTIAL_TERMS), groups, sections };
}
