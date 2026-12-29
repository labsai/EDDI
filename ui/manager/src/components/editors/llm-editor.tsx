import { useState, useCallback, useEffect, useId, useRef } from "react";
import { isImeComposing } from "@eddi/app-kit/lib/ime";
import { PromptPreview } from "./prompt-preview";
import { useTranslation } from "react-i18next";
import { ActionTags } from "@eddi/app-kit/components/editors/action-tags";
import { Field } from "./editor-field";
import { MODEL_SUGGESTIONS } from "@eddi/app-kit/lib/model-suggestions";
import { ModelCombobox } from "@/components/shared/model-combobox";
import { getProviderConfig } from "@eddi/app-kit/lib/api/agent-setup";
import { dedicatedParamKeys, modelParamSpec } from "./llm/model-params";
import { NumberInput } from "@eddi/app-kit/components/editors/number-input";
import { RenamableKeyInput } from "@eddi/app-kit/components/editors/renamable-key-input";
import { hasOwnKey, nextFreeKey, renameKey } from "@eddi/app-kit/components/editors/editor-value-utils";
import {
  ChevronDown,
  ChevronRight,
  Plus,
  Search,
  Trash2,
  X,
  Brain,
  Bot,
  Zap,
  Handshake,
  Gauge,
  DollarSign,
  Cpu,
  FileCode,
  ArrowRightLeft,
  FileOutput,
  MessageCircle,
  Scissors,
  Info,
  Wrench,
  Check,
  ListFilter,
  Eye,
  Shield,
  EyeOff,
  AlertTriangle,
} from "lucide-react";
import { ContentEditor } from "@eddi/app-kit/components/editors/content-editor";
import { SecretKeyPicker } from "@eddi/app-kit/components/shared/secret-key-picker";
import { useOwningAgentId } from "@/hooks/use-owning-agent";
import { ConnectionReferenceWarning } from "@eddi/app-kit/components/shared/connection-reference-warning";
import {
  PropertyInstructionsEditor,
  OutputBuildInstructionsEditor,
  QrBuildInstructionsEditor,
} from "@eddi/app-kit/components/editors/apicalls-editor";
import { EditorSection } from "@eddi/app-kit/components/editors/editor-section";
import { cn } from "@eddi/app-kit/lib/utils";
import { TaskCascadeSection } from "./llm/task-cascade-section";
import { TaskPricingSection } from "./llm/task-pricing-section";
import { TaskRetrySection, TaskSummarySection, TaskTokenWindowSection } from "./llm/task-memory-section";
import { TaskToolContextSection } from "./llm/task-tool-context-section";
import { TaskGroup, SettingBlock } from "./llm/task-group";
import { searchSettings, SECTION_TERMS } from "./llm/setting-search";
import {
  GROUP_IDS,
  GROUP_SECTIONS,
  configuredModelSettings,
  sectionProblem,
  sectionSet,
  type GroupId,
  type SectionId,
} from "./llm/task-groups";
import { useEditorSaveError } from "./editor-save-error";
import { documentsFieldErrors } from "@/lib/documents/documents-config";
import { TaskRagSection } from "./llm/task-rag-section";
import { LlmDocumentsSection } from "./llm-documents-section";
import { TaskResponseValidationSection } from "./llm/task-response-validation-section";
import { TaskAgentOpsSection } from "./llm/task-agent-ops-section";
import { TaskToolApprovalsSection } from "./llm/task-tool-approvals-section";
import { TaskToolCallLimits } from "./llm/task-tool-call-limits";
import { TaskToolQuotas } from "./llm/task-tool-quotas";
import { TaskGuardrailsSection } from "./llm/task-guardrails-section";
import { TaskToolCallGuardrailsSection } from "./llm/task-tool-call-guardrails-section";
import { ModelSettingsSection } from "./llm/model-settings-section";
import { ParameterVerdictNote } from "./llm/model-settings/parameter-verdict-note";
import { numberProblem } from "./llm/model-settings/model-settings-utils";
import {
  PARAMETER_CATALOG,
  catalogKeys,
  evaluateParameter,
  findParam,
  findProvider,
  rejectedForEveryValue,
} from "@/lib/llm-parameter-catalog";

// Re-export types so existing imports still work
export type {
  A2AAgentConfig,
  CascadeStep,
  ModelCascadeConfig,
  CascadeJudgeModel,
  CascadeHeuristic,
  LangchainTask,
  LlmTask,
  KnowledgeBaseReference,
  LangchainConfig,
  LlmConfig,
  LlmPreRequest,
  LlmPostResponse,
  ConversationSummaryConfig,
  ToolResponseLimitsConfig,
  CounterweightConfig,
  IdentityMaskingConfig,
  ResponseValidation,
  ResponseValidationAction,
} from "@eddi/app-kit/components/editors/llm/types";

import {
  type LlmTask as LangchainTask,
  type LlmConfig as LangchainConfig,
  type LlmPostResponse,
  HIDDEN_PARAM_KEYS,
  BUILT_IN_TOOLS,
} from "@eddi/app-kit/components/editors/llm/types";

import { isTemperatureValue as isTemperature, isTemplatedValue } from "@/components/editors/document-validators";
import { useReportInvalid } from "@eddi/app-kit/components/editors/editor-validity";
import { ProviderSelect } from "@eddi/app-kit/components/shared/provider-select";
import { SELF_HOSTED_PROVIDER_ID, getDefaultBaseUrl, getProviderRegions } from "@eddi/app-kit/lib/llm-provider-catalog";

/** The Model section edits temperature itself; the settings panel leaves it there. */
const MODEL_SECTION_KEYS: ReadonlySet<string> = new Set(["temperature"]);

/** Parameter keys whose values should use SecretKeyPicker (case-insensitive match) */
const SENSITIVE_LLM_PARAM_KEYS = new Set(["apikey", "password", "secret", "token"]);

/** The model a freshly chosen provider starts with, so a new task is never model-less. */
function defaultModelFor(type: string | undefined): string {
  return getProviderConfig(type ?? "")?.defaultModel ?? "";
}

// ─── Sub-components ──────────────────────────────────────────────────────────

function SkillsFilterInput({
  skills,
  onChange,
  readOnly,
}: {
  skills: string[];
  onChange: (s: string[]) => void;
  readOnly?: boolean;
}) {
  const { t } = useTranslation();
  const [input, setInput] = useState("");

  const addSkill = () => {
    const trimmed = input.trim();
    if (trimmed && !skills.includes(trimmed)) {
      onChange([...skills, trimmed]);
      setInput("");
    }
  };

  return (
    <div className="space-y-1">
      <div className="flex flex-wrap gap-1">
        {skills.map((s) => (
          <span
            key={s}
            className="inline-flex items-center gap-0.5 rounded bg-primary/10 px-1.5 py-0.5 text-[10px] font-medium text-primary"
          >
            {s}
            {!readOnly && (
              <button
                type="button"
                onClick={() => onChange(skills.filter((x) => x !== s))}
                aria-label={t("actionTags.remove", "Remove {{action}}", { action: s })}
                className="rounded p-0.5 hover:bg-primary/20 transition-colors"
              >
                <X className="h-2.5 w-2.5" aria-hidden="true" />
              </button>
            )}
          </span>
        ))}
        {skills.length === 0 && (
          <span className="text-[10px] text-muted-foreground italic">{t("llmEditor.allSkills", "All skills")}</span>
        )}
      </div>
      {!readOnly && (
        <div className="flex gap-1">
          <input
            type="text"
            value={input}
            onChange={(e) => setInput(e.target.value)}
            onKeyDown={(e) => {
              if (isImeComposing(e)) return;
              if (e.key === "Enter") {
                e.preventDefault();
                addSkill();
              }
            }}
            placeholder="e.g. order-tracking"
            className="h-6 flex-1 rounded border border-input bg-background px-1.5 text-[10px] text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-1 focus:ring-ring"
          />
          <button
            aria-label={t("common.add", "Add")}
            type="button"
            onClick={addSkill}
            className="inline-flex h-6 items-center rounded border border-input px-1.5 text-[10px] text-muted-foreground hover:text-foreground transition-colors"
          >
            <Plus className="h-2.5 w-2.5" />
          </button>
        </div>
      )}
    </div>
  );
}

// ─── TaskEditor ──────────────────────────────────────────────────────────────

function TaskEditor({
  task,
  onChange,
  onRemove,
  readOnly,
  actionSuggestions,
  taskIndex,
  defaultExpanded,
}: {
  defaultExpanded: boolean;
  task: LangchainTask;
  onChange: (t: LangchainTask) => void;
  onRemove: () => void;
  readOnly?: boolean;
  /** The task's position in `tasks`: a server refusal names the task by it. */
  taskIndex: number;
  /** Actions other tasks in this config already listen for. */
  actionSuggestions?: readonly string[];
}) {
  const { t } = useTranslation();
  const owningAgentId = useOwningAgentId();
  const uid = useId();
  const [expanded, setExpanded] = useState(defaultExpanded);
  const [wasExpanded, setWasExpanded] = useState(defaultExpanded);
  if (expanded && !wasExpanded) setWasExpanded(true);
  const [query, setQuery] = useState("");
  const [showPreview, setShowPreview] = useState(false);
  // The endpoint the backend will use, in its own order of precedence: an explicit
  // `baseUrl` parameter, then the `region` parameter's URL, then the provider default.
  const compatibleDefault = getDefaultBaseUrl(task.type ?? "");
  const baseUrlParam = task.parameters?.baseUrl?.trim();
  const regionParam = task.parameters?.region?.trim().toLowerCase();
  const regionUrl = regionParam
    ? getProviderRegions(task.type ?? "").find((r) => r.id === regionParam)?.baseUrl
    : undefined;
  const compatibleEndpoint = compatibleDefault ? baseUrlParam || regionUrl || compatibleDefault : undefined;
  const endpointOverridden = Boolean(compatibleEndpoint && compatibleEndpoint !== compatibleDefault);
  // Where a credential for this model is sent, when the editor can tell: it
  // prefills the destination of a secret created from the key picker.
  const credentialDestination = baseUrlParam || regionUrl || compatibleDefault || undefined;

  const isAgent =
    (task.tools && task.tools.length > 0) ||
    task.enableBuiltInTools ||
    (task.a2aAgents && task.a2aAgents.length > 0);

  const updateParam = (key: string, value: string) => {
    onChange({
      ...task,
      parameters: { ...task.parameters, [key]: value },
    });
  };

  const spec = modelParamSpec(task.type);
  const modelKey = spec.modelKey;
  const credentialKey = spec.credentialKey;
  const dedicatedKeys = dedicatedParamKeys(task.type);
  // Keys the catalog lists for this provider live in the Model settings panel,
  // not in the generic grid, so a value has exactly one place to live.
  const catalogued = findProvider(PARAMETER_CATALOG, task.type) !== undefined;
  const panelKeys = catalogKeys(PARAMETER_CATALOG, task.type);
  const inGrid = (key: string) => !HIDDEN_PARAM_KEYS.has(key) && !dedicatedKeys.has(key) && !panelKeys.has(key);
  const temperatureAnchor = `${uid}-temperature`;
  const temperatureVerdict = evaluateParameter(PARAMETER_CATALOG, task.type, "temperature", task.parameters ?? {});
  const temperatureLocked =
    temperatureVerdict.state === "rejected" &&
    rejectedForEveryValue(PARAMETER_CATALOG, task.type, "temperature", task.parameters ?? {});
  // String(): a value typed in the JSON tab can be a number ("temperature": 0.7).
  const modelValue = String(task.parameters?.[modelKey] ?? "");
  const temperatureValue = String(task.parameters?.temperature ?? "");
  // The provider's own range for temperature (Anthropic stops at 1, OpenAI at 2);
  // without a catalogued range only "is it a non-negative number" is checked.
  const temperatureRange = findParam(PARAMETER_CATALOG, task.type, "temperature");
  // A template or ${vars:…} reference is resolved by the server: nothing to check here.
  const temperatureProblem = isTemplatedValue(temperatureValue)
    ? null
    : !isTemperature(temperatureValue)
      ? "notNumber"
      : temperatureRange
        ? numberProblem(temperatureValue, temperatureRange)
        : null;
  const providerInfo = getProviderConfig(task.type ?? "");
  // Only a value no provider accepts blocks Save: not a number, or negative. A value
  // beyond the provider's catalogued range stays the inline warning it was —
  // stored configs and gateways with wider ranges must keep saving.
  useReportInvalid(
    !isTemperature(temperatureValue)
      ? t("llmEditor.temperatureBlocksSave", "The temperature must be a number, 0 or more — fix it before saving.")
      : null,
    "temperature",
  );

  /**
   * Changing the provider keeps the parameters (the grid shows what carries
   * over), except that a model that is exactly the previous provider's default
   * becomes the new provider's default: a model id that belongs to another
   * provider is a guaranteed failure at the first message. A model the user
   * chose, or none at all, is left alone.
   */
  const changeType = (type: string) => {
    const previousDefault = defaultModelFor(task.type);
    const swapModel = modelValue !== "" && modelValue === previousDefault;
    const nextKey = modelParamSpec(type).modelKey;
    const parameters = { ...task.parameters };
    if (swapModel) {
      delete parameters[modelKey];
      const next = defaultModelFor(type);
      if (next) parameters[nextKey] = next;
    } else if (nextKey !== modelKey && modelKey in parameters) {
      // modelName <-> model / modelId / deploymentName: carry the user's value to the key the
      // new provider reads rather than leaving it where nothing looks.
      parameters[nextKey] = parameters[modelKey] ?? "";
      delete parameters[modelKey];
    }
    onChange({ ...task, type, parameters });
  };

  // Which groups hold a value that will not be accepted, or a server refusal.
  const refused = documentsFieldErrors(useEditorSaveError(), taskIndex).length > 0;
  const groupProblem = (group: GroupId) =>
    (group === "context" && refused) || GROUP_SECTIONS[group].some((id) => sectionProblem(task, id));
  const hasProblem = GROUP_IDS.some(groupProblem);
  useEffect(() => {
    if (refused) setExpanded(true);
  }, [refused]);
  // Kept mounted (only hidden) once shown, so drafts and reports survive; a task
  // with a problem is mounted even while collapsed, so it still blocks Save.
  const bodyMounted = wasExpanded || hasProblem;
  const needsAttention = hasProblem || temperatureProblem !== null || modelValue.trim() === "";

  const search = searchSettings(query, task, (key) => t(key));
  const matchesGroup = (group: GroupId) =>
    !!search && (search.groups.has(group) || GROUP_SECTIONS[group].some((id) => search.sections.has(id)));
  const sectionTitle = (id: SectionId) =>
    id === "otherParams" && !catalogued ? t("llmEditor.modelParams", "Model Parameters") : t(SECTION_TERMS[id].keys[0]!);
  const groupSummary = (group: GroupId) => {
    if (group === "model") {
      const n = configuredModelSettings(task);
      return n > 0
        ? t("llmEditor.group.setCount", "{{n}} set", { n })
        : t("llmEditor.group.providerDefaults", "Provider defaults");
    }
    const set = GROUP_SECTIONS[group].filter((id) => sectionSet(task, id));
    if (set.length === 0) return t("llmEditor.group.defaults", "Defaults");
    return set.map(sectionTitle).join(", ");
  };
  const groupProps = (group: GroupId) => ({
    id: group,
    summary: groupSummary(group),
    problem: groupProblem(group),
    forceOpen: matchesGroup(group),
    // A field the server just refused stays findable whatever is being searched for.
    hidden: !!search && !matchesGroup(group) && !(group === "context" && refused),
  });
  const section = (group: GroupId, id: SectionId, children: React.ReactNode) => (
    <SettingBlock
      defaultOpen={sectionSet(task, id) || sectionProblem(task, id)}
      match={search ? search.sections.has(id) || (id === "documents" && refused) : undefined}
      keep={search?.groups.has(group)}
    >
      {children}
    </SettingBlock>
  );

  return (
    <div
      className="rounded-xl border border-border bg-card shadow-sm"
      data-testid="llm-task-editor"
    >
      {/* Task header */}
      <div className="flex flex-wrap items-center gap-2 p-3">
        <button
          type="button"
          data-testid="llm-task-toggle"
          onClick={() => setExpanded(!expanded)}
          aria-expanded={expanded}
          aria-label={t("llmEditor.toggleTask", "Show or hide task details")}
          className="rounded p-0.5 text-muted-foreground hover:text-foreground transition-colors"
        >
          {expanded ? (
            <ChevronDown className="h-4 w-4" />
          ) : (
            <ChevronRight className="h-4 w-4 rtl:rotate-180" />
          )}
        </button>
        {/* Mode badge */}
        <span
          className={`inline-flex items-center gap-1 rounded px-1.5 py-0.5 text-[10px] font-bold tracking-wider ${
            isAgent
              ? "bg-purple-100 text-purple-700 dark:bg-purple-900/30 dark:text-purple-400"
              : "bg-sky-100 text-sky-700 dark:bg-sky-900/30 dark:text-sky-400"
          }`}
          data-testid="mode-badge"
        >
          {isAgent ? (
            <>
              <Bot className="h-3 w-3" /> Agent
            </>
          ) : (
            <>
              <Brain className="h-3 w-3" /> Chat
            </>
          )}
        </span>
        {/* Model type dropdown. Changing the type deliberately keeps the parameters:
            they are visible and editable in the grid below, so the user sees what
            carries over (apiKey, modelName, baseUrl, ...) and can adjust it. */}
        <ProviderSelect
          value={task.type ?? "openai"}
          onChange={changeType}
          ariaLabel={t("llmEditor.modelType", "Model type")}
          disabled={readOnly}
          className="h-8 rounded-md border border-input bg-background px-2 text-xs font-semibold text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60"
          testId="model-type-select"
        />
        {task.type === SELF_HOSTED_PROVIDER_ID && (
          <span
            className={baseUrlParam ? "text-[10px] text-muted-foreground" : "text-[10px] text-warning"}
            data-testid="self-hosted-endpoint-hint"
          >
            {baseUrlParam
              ? t("llmEditor.compatibleEndpointOverridden", "Endpoint: {{url}}", { url: baseUrlParam })
              : t(
                  "llmEditor.selfHostedNeedsBaseUrl",
                  "Add a baseUrl parameter: the URL of your server's OpenAI API, e.g. http://vllm:8000/v1",
                )}
          </span>
        )}
        {compatibleEndpoint && (
          <span
            className="text-[10px] text-muted-foreground"
            data-testid="compatible-endpoint-hint"
          >
            {endpointOverridden
              ? t("llmEditor.compatibleEndpointOverridden", "Endpoint: {{url}}", {
                  url: compatibleEndpoint,
                })
              : t(
                  "llmEditor.compatibleEndpoint",
                  "Endpoint: {{url}} — add a baseUrl or region parameter to override",
                  { url: compatibleEndpoint },
                )}
          </span>
        )}
        <input
          type="text"
          value={task.id ?? ""}
          onChange={(e) => onChange({ ...task, id: e.target.value })}
          readOnly={readOnly}
          aria-label={t("llmEditor.taskId", "Task ID")}
          placeholder={t("llmEditor.taskId", "Task ID")}
          className="h-8 w-32 rounded-md border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
        />
        {!expanded && (
          <span className="flex min-w-0 flex-1 flex-wrap items-center gap-1.5 text-[11px] text-muted-foreground" data-testid="llm-task-summary">
            <span className="font-mono text-foreground">{modelValue || t("llmEditor.noModelShort", "no model")}</span>
            {(task.actions ?? []).map((a) => (
              <span key={a} className="rounded bg-secondary px-1.5 py-px">
                {a}
              </span>
            ))}
            {needsAttention && (
              <span className="inline-flex items-center gap-1 text-destructive dark:text-red-400" data-testid="llm-task-problem">
                <AlertTriangle className="h-3 w-3" aria-hidden="true" />
                {t("llmEditor.group.needsAttention", "Needs attention")}
              </span>
            )}
          </span>
        )}
        {expanded && <span className="flex-1" />}
        {!readOnly && (
          <button
            type="button"
            onClick={onRemove}
            className="rounded p-1.5 text-muted-foreground hover:text-destructive transition-colors"
            aria-label={t("llmEditor.removeTask", "Remove Task")}
          >
            <Trash2 className="h-4 w-4" />
          </button>
        )}
      </div>

      {bodyMounted && (
        <div className="space-y-4 border-t px-4 py-3" hidden={!expanded} data-testid="llm-task-body">
          {/* Find a setting */}
          <div className="relative">
            <Search className="pointer-events-none absolute start-2 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-muted-foreground" aria-hidden="true" />
            <input
              type="search"
              value={query}
              onChange={(e) => setQuery(e.target.value)}
              placeholder={t("llmEditor.findSetting", "Find a setting")}
              aria-label={t("llmEditor.findSetting", "Find a setting")}
              className="h-8 w-full rounded-md border border-input bg-background ps-7 pe-7 text-xs text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-1 focus:ring-ring [&::-webkit-search-cancel-button]:hidden"
              data-testid="llm-find-setting"
            />
            {query && (
              <button
                type="button"
                onClick={() => setQuery("")}
                className="absolute end-1.5 top-1/2 -translate-y-1/2 rounded p-0.5 text-muted-foreground hover:text-foreground"
                aria-label={t("llmEditor.clearSearch", "Clear search")}
              >
                <X className="h-3 w-3" aria-hidden="true" />
              </button>
            )}
          </div>
          {search && GROUP_IDS.every((g) => !matchesGroup(g)) && (
            <p className="text-[11px] text-muted-foreground" role="status" data-testid="llm-find-result">
              {search.essentials
                ? t("llmEditor.findAbove", "It is one of the basic fields shown below.")
                : t("llmEditor.findNothing", "No setting matches “{{query}}”.", { query: query.trim() })}
            </p>
          )}

          {/* Model: the parameters every provider needs */}
            <div className="grid grid-cols-1 gap-3 sm:grid-cols-2" data-testid="llm-model-fields">
              <Field
                label={
                  modelKey === "deploymentName"
                    ? t("llmEditor.deploymentName", "Deployment name")
                    : t("llmEditor.modelName", "Model")
                }
              >
                {(control) => (
                  <>
                    <ModelCombobox
                      {...control}
                      value={modelValue}
                      onChange={(v) => updateParam(modelKey, v)}
                      suggestions={MODEL_SUGGESTIONS[task.type ?? ""] ?? []}
                      defaultModel={providerInfo?.defaultModel}
                      readOnly={readOnly}
                      placeholder={providerInfo?.defaultModel ?? ""}
                      aria-invalid={modelValue.trim() === "" ? true : undefined}
                      density="compact"
                      className="h-8 w-full rounded-md border border-input bg-background px-2 font-mono text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                      testId="llm-model-name"
                    />
                    {modelValue.trim() === "" && (
                      <p className="text-[11px] text-warning" data-testid="llm-model-missing">
                        {t("llmEditor.modelMissing", "No model set: the provider will reject every request.")}
                      </p>
                    )}
                  </>
                )}
              </Field>
              {credentialKey && (
                <Field
                  label={
                    credentialKey === "accessToken"
                      ? t("llmEditor.accessToken", "Access token")
                      : credentialKey === "authToken"
                        ? t("llmEditor.authToken", "Hugging Face token (optional)")
                        : spec.credentialOptional
                          ? t("llmEditor.apiKeyOptional", "API key (optional)")
                          : t("llmEditor.apiKey", "API key")
                  }
                >
                  {(control) => (
                    // No `connections`: a model needs a bare credential, and the
                    // backend refuses a connection reference in every model parameter.
                    <>
                      <SecretKeyPicker
                        {...control}
                        // A key created from here is granted to this agent only,
                        // as from every other picker in this editor.
                        agentId={owningAgentId}
                        value={task.parameters?.[credentialKey] ?? ""}
                        onChange={(val) => updateParam(credentialKey, val)}
                        readOnly={readOnly}
                        placeholder={"${vault:...}"}
                        testId={`llm-param-${credentialKey}`}
                        destinationUrl={credentialDestination}
                      />
                      <ConnectionReferenceWarning
                        value={task.parameters?.[credentialKey] ?? ""}
                        refused="model"
                        testId={`llm-param-connection-warning-${credentialKey}`}
                      />
                    </>
                  )}
                </Field>
              )}
              <Field label={t("llmEditor.temperature", "Temperature")}>
                {(control) => (
                  <>
                    <input
                      {...control}
                      type="text"
                      inputMode="decimal"
                      value={temperatureValue}
                      onChange={(e) => {
                        const next = { ...task.parameters };
                        if (e.target.value === "") delete next.temperature;
                        else next.temperature = e.target.value;
                        onChange({ ...task, parameters: next });
                      }}
                      readOnly={readOnly}
                      disabled={temperatureLocked}
                      placeholder={t("llmEditor.temperaturePlaceholder", "Provider default")}
                      aria-invalid={temperatureProblem ? true : undefined}
                      className="h-8 w-full rounded-md border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:cursor-not-allowed disabled:opacity-60"
                      data-testid="llm-temperature"
                      data-param-anchor={temperatureAnchor}
                    />
                    {temperatureProblem && (
                      <p className="text-[11px] text-destructive dark:text-red-400" role="alert" data-testid="llm-temperature-error">
                        {temperatureProblem === "belowMin"
                          ? t("llmEditor.modelSettings.belowMin", "Must be at least {{min}}.", { min: temperatureRange?.min })
                          : temperatureProblem === "aboveMax"
                            ? t("llmEditor.modelSettings.aboveMax", "Must be at most {{max}}.", { max: temperatureRange?.max })
                            : t("llmEditor.temperatureInvalid", "Enter a number, for example 0.7.")}
                      </p>
                    )}
                    <ParameterVerdictNote
                      verdict={temperatureVerdict}
                      paramKey="temperature"
                      configured={temperatureValue.trim() !== ""}
                      onRemove={() => {
                        const next = { ...task.parameters };
                        delete next.temperature;
                        onChange({ ...task, parameters: next });
                      }}
                      readOnly={readOnly}
                      testId="llm-temperature-verdict"
                    />
                  </>
                )}
              </Field>
            </div>

          {/* System Prompt */}
          <div>
            <span className="block text-xs font-medium text-foreground">
              {t("llmEditor.systemPrompt", "System Prompt")}
            </span>
            {/* Preview toggle */}
            <div className="mb-2 flex items-center justify-end">
              <button
                type="button"
                onClick={() => setShowPreview(!showPreview)}
                className={cn(
                  "inline-flex items-center gap-1 rounded-md px-2 py-1 text-[10px] font-medium transition-all",
                  showPreview
                    ? "bg-primary/15 text-primary border border-primary/30"
                    : "text-muted-foreground border border-transparent hover:text-foreground hover:border-border"
                )}
                title={showPreview
                  ? t("promptPreview.switchToEdit", "Switch to Edit")
                  : t("promptPreview.switchToPreview", "Preview resolved prompt")
                }
                data-testid="system-prompt-preview-toggle"
              >
                <Eye className="h-3 w-3" />
                {showPreview
                  ? t("promptPreview.edit", "Edit")
                  : t("promptPreview.preview", "Preview")}
              </button>
            </div>

            {showPreview ? (
              <PromptPreview
                template={task.parameters?.systemMessage ?? ""}
              />
            ) : (
              <ContentEditor
                value={task.parameters?.systemMessage ?? ""}
                onChange={(v) => updateParam("systemMessage", v)}
                readOnly={readOnly}
                language="prompt"
                label={t("llmEditor.systemPrompt", "System Prompt")}
                placeholder={t(
                  "llmEditor.systemPromptPlaceholder",
                  "You are a helpful assistant..."
                )}
                testId="system-prompt"
              />
            )}
          </div>

          {/* When it runs */}
          <div className="space-y-1">
            <span className="block text-xs font-medium text-foreground">
              {t("llmEditor.triggerActions", "When it runs (trigger actions)")}
            </span>
            <ActionTags
              actions={task.actions ?? []}
              onChange={(a) => onChange({ ...task, actions: a })}
              readOnly={readOnly}
              suggestions={actionSuggestions}
              placeholder={t("llmEditor.actionPlaceholder", "e.g. help, chat")}
              emptyLabel={t("llmEditor.noActions", "No actions")}
              ariaLabel={t("llmEditor.triggerActions", "When it runs (trigger actions)")}
            />
            {(task.actions ?? []).length === 0 && (
              <p
                className="mt-1.5 flex items-start gap-1.5 text-[11px] text-warning"
                data-testid="llm-no-actions-warning"
              >
                <AlertTriangle className="mt-px h-3 w-3 shrink-0" aria-hidden="true" />
                {t(
                  "llmEditor.noActionsWarning",
                  "This task has no trigger action, so it never runs. Add the action your behavior rules emit, for example send_message."
                )}
              </p>
            )}
          </div>

          {/* Description */}
          <Field label={t("llmEditor.description", "Description")}>
            {(control) => (
              <input
                {...control}
                type="text"
                value={task.description ?? ""}
                onChange={(e) =>
                  onChange({ ...task, description: e.target.value })
                }
                readOnly={readOnly}
                placeholder={t(
                  "llmEditor.descriptionPlaceholder",
                  "What this task does"
                )}
                className="h-8 w-full rounded-md border border-input bg-background px-3 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
              />
            )}
          </Field>

          <TaskGroup
            {...groupProps("tools")}
            title={t("llmEditor.group.tools", "Tools")}
            description={t("llmEditor.group.toolsDesc", "What the model may call: built-in tools, your workflow's API and MCP calls, and other agents.")}
          >
              {section("tools", "builtInTools", (
              <div className="rounded-lg border border-border bg-secondary/10 p-3 space-y-3">
                <div className="flex items-center justify-between">
                  <label className="inline-flex items-center gap-2 text-xs font-medium text-foreground">
                    <input
                      type="checkbox"
                      checked={task.enableBuiltInTools ?? false}
                      onChange={(e) =>
                        onChange({
                          ...task,
                          enableBuiltInTools: e.target.checked,
                        })
                      }
                      disabled={readOnly}
                      className="h-3.5 w-3.5 rounded border-input accent-primary"
                      data-testid="enable-builtin-tools"
                    />
                    <Wrench className="h-3.5 w-3.5 text-muted-foreground" />
                    {t(
                      "llmEditor.enableBuiltInTools",
                      "Enable Built-in Tools"
                    )}
                  </label>
                </div>

                {task.enableBuiltInTools && (
                  <div className="space-y-2.5 ps-5">
                    {/* All vs Select Specific toggle */}
                    <div className="flex items-center gap-1 rounded-lg border border-border bg-background p-0.5" role="radiogroup" aria-label={t("llmEditor.enableBuiltInTools", "Enable Built-in Tools")} data-testid="tool-selection-mode">
                      <button
                        type="button"
                        role="radio"
                        aria-checked={!task.builtInToolsWhitelist || task.builtInToolsWhitelist.length === 0}
                        onClick={() => {
                          if (!readOnly) {
                            onChange({
                              ...task,
                              builtInToolsWhitelist: undefined,
                            });
                          }
                        }}
                        disabled={readOnly}
                        className={`flex items-center gap-1.5 rounded-md px-3 py-1.5 text-xs font-medium transition-all ${
                          !task.builtInToolsWhitelist || task.builtInToolsWhitelist.length === 0
                            ? "bg-primary text-primary-foreground shadow-sm"
                            : "text-muted-foreground hover:text-foreground"
                        }`}
                        data-testid="tool-mode-all"
                      >
                        <Check className="h-3 w-3" />
                        {t("llmEditor.allTools", "All Tools")}
                      </button>
                      <button
                        type="button"
                        role="radio"
                        aria-checked={!!(task.builtInToolsWhitelist && task.builtInToolsWhitelist.length > 0)}
                        onClick={() => {
                          if (!readOnly && (!task.builtInToolsWhitelist || task.builtInToolsWhitelist.length === 0)) {
                            onChange({
                              ...task,
                              builtInToolsWhitelist: [...BUILT_IN_TOOLS],
                            });
                          }
                        }}
                        disabled={readOnly}
                        className={`flex items-center gap-1.5 rounded-md px-3 py-1.5 text-xs font-medium transition-all ${
                          task.builtInToolsWhitelist && task.builtInToolsWhitelist.length > 0
                            ? "bg-primary text-primary-foreground shadow-sm"
                            : "text-muted-foreground hover:text-foreground"
                        }`}
                        data-testid="tool-mode-specific"
                      >
                        <ListFilter className="h-3 w-3" />
                        {t("llmEditor.selectSpecific", "Select Specific")}
                      </button>
                    </div>

                    {/* Info callout for All mode */}
                    {(!task.builtInToolsWhitelist || task.builtInToolsWhitelist.length === 0) && (
                      <div className="flex items-start gap-2 rounded-md bg-sky-500/10 px-3 py-2 text-[11px] text-sky-700 dark:text-sky-400" data-testid="all-tools-info">
                        <Info className="mt-0.5 h-3.5 w-3.5 shrink-0" />
                        <span>
                          {t(
                            "llmEditor.allToolsInfo",
                            "All {{count}} built-in tools are available to the LLM. Switch to \"Select Specific\" to restrict which tools are exposed.",
                            { count: BUILT_IN_TOOLS.length }
                          )}
                        </span>
                      </div>
                    )}

                    {/* Tool chips (visible in Select Specific mode) */}
                    {task.builtInToolsWhitelist && task.builtInToolsWhitelist.length > 0 && (
                      <div className="space-y-2">
                        <div className="flex items-center justify-between">
                          <span className="text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
                            {t("llmEditor.availableTools", "Available Tools")}
                          </span>
                          <span className="text-[10px] text-muted-foreground">
                            {t("llmEditor.toolCount", "{{selected}} of {{total}} selected", {
                              selected: task.builtInToolsWhitelist.length,
                              total: BUILT_IN_TOOLS.length,
                            })}
                          </span>
                        </div>
                        <div className="flex flex-wrap gap-1.5">
                          {BUILT_IN_TOOLS.map((tool) => {
                            const selected = task.builtInToolsWhitelist?.includes(tool) ?? false;
                            // The last selected tool cannot be deselected: the
                            // backend reads an empty (or absent) whitelist as
                            // "every tool", so emptying it used to enable all of
                            // them. Unticking "Enable Built-in Tools" is how to
                            // have none.
                            const isLastSelected =
                              selected && (task.builtInToolsWhitelist?.length ?? 0) === 1;
                            return (
                              <button
                                key={tool}
                                type="button"
                                aria-pressed={selected}
                                title={
                                  isLastSelected
                                    ? t(
                                        "llmEditor.lastToolHint",
                                        "At least one tool must stay selected. Untick Enable Built-in Tools to disable them all.",
                                      )
                                    : undefined
                                }
                                onClick={() => {
                                  if (readOnly || isLastSelected) return;
                                  const wl = task.builtInToolsWhitelist ?? [];
                                  const next = selected
                                    ? wl.filter((item) => item !== tool)
                                    : [...wl, tool];
                                  onChange({
                                    ...task,
                                    builtInToolsWhitelist: next,
                                  });
                                }}
                                disabled={readOnly || isLastSelected}
                                className={`inline-flex items-center gap-1.5 rounded-full px-2.5 py-1 text-xs font-medium transition-all disabled:cursor-not-allowed ${
                                  selected
                                    ? "bg-primary/15 text-primary border border-primary/30 shadow-sm"
                                    : "bg-secondary/50 text-muted-foreground border border-transparent hover:border-border hover:text-foreground"
                                }`}
                                data-testid={`tool-chip-${tool}`}
                              >
                                {selected && <Check className="h-3 w-3" />}
                                {tool}
                              </button>
                            );
                          })}
                        </div>
                      </div>
                    )}
                  </div>
                )}
              </div>
              ))}
              {section("tools", "agentOps", (
                <TaskAgentOpsSection task={task} onChange={onChange} readOnly={readOnly} />
              ))}
              {section("tools", "workflowTools", (
              <div className="rounded-lg border border-border bg-secondary/10 p-3 space-y-3">
                <label className="mb-1 block text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
                  {t("llmEditor.toolSources", "Workflow Tool Sources")}
                </label>

                {/* Info callout about defaults — shown only when both sources are enabled */}
                {(task.enableHttpCallTools ?? true) && (task.enableMcpCallTools ?? true) && (
                  <div className="flex items-start gap-2 rounded-md bg-warn-500/10 px-3 py-2 text-[11px] text-warn-700 dark:text-warn-400" data-testid="tool-sources-info">
                    <Info className="mt-0.5 h-3.5 w-3.5 shrink-0" />
                    <span>
                      {t(
                        "llmEditor.toolSourcesInfo",
                        "Both sources are enabled by default \u2014 all workflow HTTP calls and MCP calls are automatically exposed as LLM tools. Disable a source to exclude it."
                      )}
                    </span>
                  </div>
                )}

                {/* Auto-discover HTTP Call Tools */}
                <div className={`flex items-start gap-2 rounded-md border px-3 py-2 transition-colors ${
                  (task.enableHttpCallTools ?? true)
                    ? "border-emerald-500/30 bg-emerald-500/5"
                    : "border-border bg-secondary/20"
                }`}>
                  <input
                    type="checkbox"
                    checked={task.enableHttpCallTools ?? true}
                    onChange={(e) =>
                      onChange({
                        ...task,
                        enableHttpCallTools: e.target.checked,
                      })
                    }
                    disabled={readOnly}
                    className="mt-0.5 h-3.5 w-3.5 rounded border-input accent-primary shrink-0"
                    data-testid="enable-httpcall-tools"
                  />
                  <div className="flex-1">
                    <div className="flex items-center gap-2">
                      <span className="text-xs font-medium text-foreground">
                        {t(
                          "llmEditor.enableHttpCallTools",
                          "Auto-Discover HTTP Call Tools"
                        )}
                      </span>
                      {(task.enableHttpCallTools ?? true) && (
                        <span className="inline-flex items-center gap-0.5 rounded-full bg-emerald-500/15 px-1.5 py-0.5 text-[9px] font-bold uppercase tracking-wider text-emerald-600 dark:text-emerald-400">
                          {t("llmEditor.included", "Included")}
                        </span>
                      )}
                    </div>
                    <p className="mt-0.5 text-[10px] text-muted-foreground">
                      {t(
                        "llmEditor.enableHttpCallToolsDesc",
                        "Automatically expose all httpcall extensions from the workflow as LLM tools"
                      )}
                    </p>
                  </div>
                </div>

                {/* Auto-discover MCP Call Tools */}
                <div className={`flex items-start gap-2 rounded-md border px-3 py-2 transition-colors ${
                  (task.enableMcpCallTools ?? true)
                    ? "border-emerald-500/30 bg-emerald-500/5"
                    : "border-border bg-secondary/20"
                }`}>
                  <input
                    type="checkbox"
                    checked={task.enableMcpCallTools ?? true}
                    onChange={(e) =>
                      onChange({
                        ...task,
                        enableMcpCallTools: e.target.checked,
                      })
                    }
                    disabled={readOnly}
                    className="mt-0.5 h-3.5 w-3.5 rounded border-input accent-primary shrink-0"
                    data-testid="enable-mcpcall-tools"
                  />
                  <div className="flex-1">
                    <div className="flex items-center gap-2">
                      <span className="text-xs font-medium text-foreground">
                        {t(
                          "llmEditor.enableMcpCallTools",
                          "Auto-Discover MCP Call Tools"
                        )}
                      </span>
                      {(task.enableMcpCallTools ?? true) && (
                        <span className="inline-flex items-center gap-0.5 rounded-full bg-emerald-500/15 px-1.5 py-0.5 text-[9px] font-bold uppercase tracking-wider text-emerald-600 dark:text-emerald-400">
                          {t("llmEditor.included", "Included")}
                        </span>
                      )}
                    </div>
                    <p className="mt-0.5 text-[10px] text-muted-foreground">
                      {t(
                        "llmEditor.enableMcpCallToolsDesc",
                        "Automatically expose all mcpcalls extensions from the workflow as LLM tools"
                      )}
                    </p>
                  </div>
                </div>
              </div>
              ))}
              {section("tools", "toolUris", (
              <div>
                <label className="mb-1 block text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
                  {t("llmEditor.httpCallTools", "HTTP Call Tool URIs")}
                </label>
                <p className="mb-1.5 text-[10px] text-muted-foreground">
                  {t(
                    "llmEditor.httpCallToolsHint",
                    "Explicit httpcall URIs (in addition to auto-discovered ones)"
                  )}
                </p>
                <div className="space-y-1.5">
                  {(task.tools ?? []).map((uri, i) => (
                    <div key={i} className="flex items-center gap-1.5">
                      <input
                        type="text"
                        value={uri}
                        onChange={(e) => {
                          const tools = [...(task.tools ?? [])];
                          tools[i] = e.target.value;
                          onChange({ ...task, tools });
                        }}
                        readOnly={readOnly}
                        placeholder="eddi://ai.labs.apicalls/..."
                        className="h-7 flex-1 rounded border border-input bg-background px-2 font-mono text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                      />
                      {!readOnly && (
                        <button
                          aria-label={t("common.remove", "Remove")}
                          type="button"
                          onClick={() =>
                            onChange({
                              ...task,
                              tools: (task.tools ?? []).filter(
                                (_, j) => j !== i
                              ),
                            })
                          }
                          className="rounded p-1 text-muted-foreground hover:text-destructive transition-colors"
                        >
                          <X className="h-3 w-3" />
                        </button>
                      )}
                    </div>
                  ))}
                  {!readOnly && (
                    <button
                      type="button"
                      onClick={() =>
                        onChange({
                          ...task,
                          tools: [...(task.tools ?? []), ""],
                        })
                      }
                      className="inline-flex items-center gap-1 rounded px-2 py-1 text-xs text-muted-foreground hover:text-foreground transition-colors"
                    >
                      <Plus className="h-3 w-3" />
                      {t("llmEditor.addTool", "Add Tool URI")}
                    </button>
                  )}
                </div>
              </div>
              ))}
              {section("tools", "a2a", (
              <div>
                <label className="mb-1 flex items-center gap-1.5 text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
                  <Handshake className="h-3 w-3" />
                  {t("llmEditor.a2aAgents", "A2A Agents")}
                </label>
                <p className="mb-1.5 text-[10px] text-muted-foreground">
                  {t(
                    "llmEditor.a2aAgentsDesc",
                    "Remote A2A-compatible agents whose skills become LLM tools"
                  )}
                </p>
                <div className="space-y-2">
                  {(task.a2aAgents ?? []).map((agent, ai) => (
                    <div
                      key={ai}
                      className="rounded-lg border border-border bg-secondary/20 p-3 space-y-2"
                      data-testid={`a2a-agent-${ai}`}
                    >
                      <div className="flex items-center gap-1.5">
                        <input
                          type="url"
                          value={agent.url ?? ""}
                          onChange={(e) => {
                            const agents = [...(task.a2aAgents ?? [])];
                            agents[ai] = { ...agent, url: e.target.value };
                            onChange({ ...task, a2aAgents: agents });
                          }}
                          readOnly={readOnly}
                          placeholder={t(
                            "llmEditor.a2aUrlPlaceholder",
                            "https://remote.example.com/a2a/agents/..."
                          )}
                          dir="ltr"
                          className="h-7 flex-1 rounded border border-input bg-background px-2 font-mono text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                        />
                        {!readOnly && (
                          <button
                            type="button"
                            onClick={() =>
                              onChange({
                                ...task,
                                a2aAgents: (task.a2aAgents ?? []).filter(
                                  (_, j) => j !== ai
                                ),
                              })
                            }
                            className="rounded p-1 text-muted-foreground hover:text-destructive transition-colors"
                          >
                            <Trash2 className="h-3 w-3" />
                          </button>
                        )}
                      </div>
                      <div className="grid grid-cols-3 gap-2">
                        <input
                          type="text"
                          value={agent.name ?? ""}
                          onChange={(e) => {
                            const agents = [...(task.a2aAgents ?? [])];
                            agents[ai] = { ...agent, name: e.target.value };
                            onChange({ ...task, a2aAgents: agents });
                          }}
                          readOnly={readOnly}
                          placeholder={t("llmEditor.a2aName", "Display Name")}
                          className="h-7 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                        />
                        <div>
                          {/* An A2A apiKey is one of the three places the
                              backend resolves ${connection:…} — as the whole
                              value, and withheld from the agent-card fetch on
                              a per-user or caller-supplied binding. */}
                          <SecretKeyPicker
                            agentId={owningAgentId}
                            value={agent.apiKey ?? ""}
                            onChange={(v) => {
                              const agents = [...(task.a2aAgents ?? [])];
                              agents[ai] = { ...agent, apiKey: v };
                              onChange({ ...task, a2aAgents: agents });
                            }}
                            readOnly={readOnly}
                            placeholder={t("llmEditor.a2aApiKey", "${vault:my-a2a-key}")}
                            testId={`a2a-apikey-${ai}`}
                            destinationUrl={agent.url}
                            connections
                          />
                          <ConnectionReferenceWarning
                            value={agent.apiKey}
                            testId={`a2a-apikey-connection-warning-${ai}`}
                          />
                        </div>
                        <NumberInput integer
                          value={agent.timeoutMs}
                          title={t("llmEditor.a2aTimeout", "Timeout (ms)")}
                          onChange={(v) => {
                            const agents = [...(task.a2aAgents ?? [])];
                            agents[ai] = {
                              ...agent,
                              timeoutMs: v,
                            };
                            onChange({ ...task, a2aAgents: agents });
                          }}
                          readOnly={readOnly}
                          placeholder="30000"
                          className="h-7 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                        />
                      </div>
                      {/* Skills filter */}
                      <div>
                        <label className="mb-0.5 block text-[10px] text-muted-foreground">
                          {t("llmEditor.a2aSkillsFilter", "Skills Filter (empty = all)")}
                        </label>
                        <SkillsFilterInput
                          skills={agent.skillsFilter ?? []}
                          onChange={(sf) => {
                            const agents = [...(task.a2aAgents ?? [])];
                            agents[ai] = { ...agent, skillsFilter: sf.length > 0 ? sf : undefined };
                            onChange({ ...task, a2aAgents: agents });
                          }}
                          readOnly={readOnly}
                        />
                      </div>
                    </div>
                  ))}
                  {!readOnly && (
                    <button
                      type="button"
                      onClick={() =>
                        onChange({
                          ...task,
                          a2aAgents: [
                            ...(task.a2aAgents ?? []),
                            { url: "", timeoutMs: 30000 },
                          ],
                        })
                      }
                      className="inline-flex items-center gap-1 rounded px-2 py-1 text-xs text-muted-foreground hover:text-foreground transition-colors"
                      data-testid="add-a2a-agent"
                    >
                      <Plus className="h-3 w-3" />
                      {t("llmEditor.addA2aAgent", "Add A2A Agent")}
                    </button>
                  )}
                </div>
              </div>
              ))}
              {section("tools", "toolResponses", (
          <EditorSection label={t("llmEditor.toolResponseLimits", "Tool Response Limits")} icon={Scissors} toggleTestId="llm-section-toolResponses-toggle">
              <div className="space-y-2">
                <p className="text-[10px] text-muted-foreground">
                  {t("llmEditor.toolResponseLimitsDesc", "Truncate verbose tool outputs before re-injection into the LLM context window. Prevents context bloat.")}
                </p>
                <div className="flex items-center gap-2">
                  <label htmlFor={`${uid}-f7`} className="text-xs text-foreground whitespace-nowrap">
                    {t("llmEditor.defaultMaxChars", "Default Max Chars")}
                  </label>
                  <input id={`${uid}-f7`}
                    type="number"
                    value={task.toolResponseLimits?.defaultMaxChars ?? ""}
                    onChange={(e) =>
                      onChange({
                        ...task,
                        toolResponseLimits: {
                          ...task.toolResponseLimits,
                          defaultMaxChars: e.target.value
                            ? parseInt(e.target.value, 10)
                            : undefined,
                        },
                      })
                    }
                    readOnly={readOnly}
                    placeholder="50000"
                    className="h-7 w-28 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                    data-testid="tool-response-default-chars"
                  />
                  <span className="text-[10px] text-muted-foreground">
                    {t("llmEditor.defaultMaxCharsHint", "(~12k tokens at 50000)")}
                  </span>
                </div>

                {/* Strategy */}
                <div className="flex items-center gap-2">
                  <label htmlFor={`${uid}-f8`} className="text-xs text-foreground whitespace-nowrap">
                    {t("llmEditor.truncationStrategy", "Strategy")}
                  </label>
                  <select id={`${uid}-f8`}
                    value={task.toolResponseLimits?.truncationStrategy ?? "truncate"}
                    onChange={(e) => {
                      const strategy = e.target.value;
                      onChange({
                        ...task,
                        toolResponseLimits: {
                          ...task.toolResponseLimits,
                          truncationStrategy: strategy === "truncate" ? undefined : strategy,
                          // Clear summarizer model when switching away from summarize
                          ...(strategy !== "summarize" ? { summarizerModel: undefined } : {}),
                        },
                      });
                    }}
                    disabled={readOnly}
                    className="h-7 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                    data-testid="tool-response-strategy"
                  >
                    <option value="truncate">
                      {t("llmEditor.strategyTruncate", "Truncate (hard cut)")}
                    </option>
                    <option value="paginate">
                      {t("llmEditor.strategyPaginate", "Paginate (LLM fetches more)")}
                    </option>
                    <option value="summarize">
                      {t("llmEditor.strategySummarize", "Summarize (via cheap model)")}
                    </option>
                  </select>
                </div>

                {/* Summarizer model — only shown for summarize strategy */}
                {task.toolResponseLimits?.truncationStrategy === "summarize" && (
                  <>
                    <div className="flex items-start gap-2 rounded-md border border-sky-400/30 bg-sky-50 px-2.5 py-2 dark:bg-sky-900/15 dark:border-sky-700/30">
                      <Info className="h-3.5 w-3.5 text-sky-600 dark:text-sky-400 mt-0.5 shrink-0" />
                      <p className="text-[10px] text-sky-800 dark:text-sky-300 leading-relaxed">
                        {t(
                          "llmEditor.summarizeInfoBanner",
                          "The summarizer uses the same provider and API key as this task. Only the model name is swapped to a cheaper variant (e.g., gpt-6-luna)."
                        )}
                      </p>
                    </div>
                    <div className="flex items-center gap-2">
                      <label htmlFor={`${uid}-f9`} className="text-xs text-foreground whitespace-nowrap">
                        {t("llmEditor.summarizerModel", "Summarizer Model")}
                      </label>
                      <input id={`${uid}-f9`}
                        type="text"
                        value={task.toolResponseLimits?.summarizerModel ?? ""}
                        onChange={(e) =>
                          onChange({
                            ...task,
                            toolResponseLimits: {
                              ...task.toolResponseLimits,
                              summarizerModel: e.target.value || undefined,
                            },
                          })
                        }
                        readOnly={readOnly}
                        placeholder={t("llmEditor.summarizerModelPlaceholder", "e.g. gpt-6-luna")}
                        className="h-7 w-48 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                      />
                      <span className="text-[10px] text-muted-foreground">
                        {t("llmEditor.summarizerModelHint", "(falls back to truncate if empty)")}
                      </span>
                    </div>
                  </>
                )}

                {/* Per-tool limits */}
                <div>
                  <label className="mb-1 block text-[10px] text-muted-foreground">
                    {t("llmEditor.perToolLimits", "Per-Tool Overrides")}
                  </label>
                  <div className="space-y-1.5">
                    {Object.entries(task.toolResponseLimits?.perToolLimits ?? {}).map(([tool, limit], i) => (
                      <div key={`trl-${i}`} className="flex items-center gap-1.5">
                        <input
                          type="text"
                          value={tool}
                          onChange={(e) => {
                            const entries = Object.entries(task.toolResponseLimits?.perToolLimits ?? {});
                            entries[i] = [e.target.value, limit];
                            const deduped = new Map(entries);
                            onChange({
                              ...task,
                              toolResponseLimits: {
                                ...task.toolResponseLimits,
                                perToolLimits: Object.fromEntries(deduped),
                              },
                            });
                          }}
                          readOnly={readOnly}
                          placeholder={t("llmEditor.toolName", "Tool name")}
                          className="h-7 w-40 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                        />
                        <NumberInput emptyValue={0} integer
                          value={limit}
                          onChange={(v) => {
                            const entries = Object.entries(task.toolResponseLimits?.perToolLimits ?? {});
                            entries[i] = [tool, v ?? 0];
                            onChange({
                              ...task,
                              toolResponseLimits: {
                                ...task.toolResponseLimits,
                                perToolLimits: Object.fromEntries(entries),
                              },
                            });
                          }}
                          readOnly={readOnly}
                          placeholder="50000"
                          className="h-7 w-24 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                        />
                        <span className="text-[10px] text-muted-foreground">chars</span>
                        {!readOnly && (
                          <button
                            aria-label={t("common.remove", "Remove")}
                            type="button"
                            onClick={() => {
                              const entries = Object.entries(task.toolResponseLimits?.perToolLimits ?? {}).filter((_, j) => j !== i);
                              onChange({
                                ...task,
                                toolResponseLimits: {
                                  ...task.toolResponseLimits,
                                  perToolLimits: entries.length > 0 ? Object.fromEntries(entries) : undefined,
                                },
                              });
                            }}
                            className="rounded p-1 text-muted-foreground hover:text-destructive transition-colors"
                          >
                            <X className="h-3 w-3" />
                          </button>
                        )}
                      </div>
                    ))}
                    {!readOnly && (
                      <button
                        type="button"
                        onClick={() => {
                          const existing = Object.keys(task.toolResponseLimits?.perToolLimits ?? {});
                          let key = "tool";
                          let n = 1;
                          while (existing.includes(key)) { key = `tool${n++}`; }
                          onChange({
                            ...task,
                            toolResponseLimits: {
                              ...task.toolResponseLimits,
                              perToolLimits: { ...(task.toolResponseLimits?.perToolLimits ?? {}), [key]: 50000 },
                            },
                          });
                        }}
                        className="inline-flex items-center gap-1 rounded px-2 py-1 text-xs text-muted-foreground hover:text-foreground transition-colors"
                      >
                        <Plus className="h-3 w-3" />
                        {t("llmEditor.addToolLimit", "Add Tool Limit")}
                      </button>
                    )}
                  </div>
                </div>
              </div>
          </EditorSection>
              ))}
          </TaskGroup>
          {catalogued && (
          <TaskGroup
            {...groupProps("model")}
            title={t("llmEditor.modelSettings.title", "Model settings")}
            description={t("llmEditor.group.modelDesc", "Fine-tune how the model answers: randomness, length, reasoning, caching and connection.")}
          >
              {section("model", "modelSettings", (
                <ModelSettingsSection
                  type={task.type}
                  parameters={task.parameters}
                  onChange={(parameters) => onChange({ ...task, parameters })}
                  readOnly={readOnly}
                  excludeKeys={MODEL_SECTION_KEYS}
                  externalControls={{ temperature: `[data-param-anchor="${temperatureAnchor}"]` }}
                  testIdPrefix="llm-model-settings"
                  filter={search && !search.groups.has("model") ? query.trim() : ""}
                  onClearFilter={() => setQuery("")}
                  openOnlyConfigured
                />
              ))}
          </TaskGroup>
          )}
          <TaskGroup
            {...groupProps("context")}
            title={t("llmEditor.group.context", "Conversation & context")}
            description={t("llmEditor.group.contextDesc", "What the model is given besides the prompt: past turns, summaries, documents and knowledge lookup.")}
          >
              {section("context", "historyLimit", (
              <div className="flex items-center gap-2">
                <label htmlFor={`${uid}-f1`} className="text-xs text-foreground whitespace-nowrap">
                  {t("llmEditor.historyLimit", "History Limit")}
                </label>
                <NumberInput id={`${uid}-f1`} placeholder="10" integer
                  value={task.conversationHistoryLimit}
                  onChange={(v) =>
                    onChange({
                      ...task,
                      conversationHistoryLimit: v,
                    })
                  }
                  readOnly={readOnly}
                  className="h-7 w-20 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                />
                <span className="text-[10px] text-muted-foreground">
                  {t("llmEditor.historyLimitHint", "(-1 = unlimited)")}
                </span>
              </div>
              ))}
              {section("context", "tokenWindow", (
                <TaskTokenWindowSection task={task} onChange={onChange} readOnly={readOnly} />
              ))}
              {section("context", "summary", (
                <TaskSummarySection task={task} onChange={onChange} readOnly={readOnly} />
              ))}
              {section("context", "toolContext", (
                <TaskToolContextSection task={task} onChange={onChange} readOnly={readOnly} />
              ))}
              {section("context", "rag", (
                <TaskRagSection task={task} onChange={onChange} readOnly={readOnly} />
              ))}
              {section("context", "documents", (
                <LlmDocumentsSection task={task} onChange={onChange} readOnly={readOnly} taskIndex={taskIndex} />
              ))}
          </TaskGroup>
          <TaskGroup
            {...groupProps("safety")}
            title={t("llmEditor.group.safety", "Safety & approvals")}
            description={t("llmEditor.group.safetyDesc", "Check what goes in and out, keep the agent in character, and ask a person before risky actions.")}
          >
              {section("safety", "promptSafety", (
          <EditorSection
            label={t("llmEditor.promptSafety", "Prompt Safety")}
            icon={Shield}
            accent="text-rose-500"
            defaultOpen={!!(task.counterweight?.enabled || task.identityMasking?.enabled)}
          >
            <div className="space-y-5">
              {/* ── Behavioral Counterweights ── */}
              <div className="space-y-3">
                <label className="inline-flex items-center gap-2 text-xs font-medium text-foreground">
                  <input
                    type="checkbox"
                    checked={task.counterweight?.enabled ?? false}
                    onChange={(e) =>
                      onChange({
                        ...task,
                        counterweight: {
                          ...task.counterweight,
                          enabled: e.target.checked,
                        },
                      })
                    }
                    disabled={readOnly}
                    className="h-3.5 w-3.5 rounded border-input accent-primary"
                    data-testid="counterweight-enabled"
                  />
                  <Shield className="h-3.5 w-3.5 text-rose-500" />
                  {t("llmEditor.counterweight", "Behavioral Counterweights")}
                </label>
                <p className="text-[10px] text-muted-foreground ps-5 -mt-2">
                  {t(
                    "llmEditor.counterweightDesc",
                    "Inject safety instructions into the system prompt. Guards against overconfidence, hallucination, and unsupervised action."
                  )}
                </p>

                {task.counterweight?.enabled && (
                  <div className="space-y-3 ps-5">
                    {/* Level */}
                    <div className="flex items-center gap-2">
                      <label htmlFor={`${uid}-f2`} className="text-xs text-foreground whitespace-nowrap">
                        {t("llmEditor.counterweightLevel", "Safety Level")}
                      </label>
                      <select id={`${uid}-f2`}
                        value={task.counterweight?.level ?? "normal"}
                        onChange={(e) =>
                          onChange({
                            ...task,
                            counterweight: {
                              ...task.counterweight,
                              level: e.target.value,
                            },
                          })
                        }
                        disabled={readOnly}
                        className="h-7 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                        data-testid="counterweight-level"
                      >
                        <option value="normal">
                          {t("llmEditor.counterweightLevelNormal", "Normal (no injection)")}
                        </option>
                        <option value="cautious">
                          {t("llmEditor.counterweightLevelCautious", "Cautious")}
                        </option>
                        <option value="strict">
                          {t("llmEditor.counterweightLevelStrict", "Strict")}
                        </option>
                      </select>
                    </div>

                    {/* Placement */}
                    <div className="flex items-center gap-2">
                      <label htmlFor={`${uid}-f3`} className="text-xs text-foreground whitespace-nowrap">
                        {t("llmEditor.counterweightPlacement", "Placement")}
                      </label>
                      <select id={`${uid}-f3`}
                        value={task.counterweight?.placement ?? "suffix"}
                        onChange={(e) =>
                          onChange({
                            ...task,
                            counterweight: {
                              ...task.counterweight,
                              placement: e.target.value,
                            },
                          })
                        }
                        disabled={readOnly}
                        className="h-7 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                        data-testid="counterweight-placement"
                      >
                        <option value="suffix">
                          {t("llmEditor.counterweightPlacementSuffix", "After system prompt")}
                        </option>
                        <option value="prefix">
                          {t("llmEditor.counterweightPlacementPrefix", "Before system prompt")}
                        </option>
                      </select>
                    </div>

                    {/* Strict mode info */}
                    {task.counterweight?.level === "strict" && (
                      <div className="flex items-start gap-2 rounded-md border border-warn-400/30 bg-warn-50 p-3 dark:bg-warn-900/15 dark:border-warn-700/30">
                        <Info className="h-3.5 w-3.5 text-warn-600 dark:text-warn-400 mt-0.5 shrink-0" />
                        <p className="text-[10px] text-warn-800 dark:text-warn-300 leading-relaxed">
                          {t(
                            "llmEditor.counterweightStrictNote",
                            "Strict mode is automatically downgraded to Cautious during scheduled/batch execution to prevent destructive \"one step at a time\" behavior."
                          )}
                        </p>
                      </div>
                    )}

                    {/* Custom instructions */}
                    <div>
                      <label className="mb-1 flex items-center gap-1 text-[10px] text-muted-foreground">
                        {t("llmEditor.counterweightCustom", "Custom Instructions")}
                      </label>
                      {(task.counterweight?.customInstructions ?? []).length > 0 && (
                        <div className="mb-1.5 flex items-start gap-1.5 rounded-md border border-warn-400/30 bg-warn-50 px-2 py-1.5 dark:bg-warn-900/15 dark:border-warn-700/30">
                          <Info className="h-3 w-3 text-warn-600 dark:text-warn-400 mt-0.5 shrink-0" />
                          <p className="text-[10px] text-warn-800 dark:text-warn-300">
                            {t(
                              "llmEditor.counterweightCustomOverride",
                              "Custom instructions override the preset level text entirely."
                            )}
                          </p>
                        </div>
                      )}
                      {(task.counterweight?.customInstructions ?? []).length === 0 && (
                        <p className="mb-1.5 text-[10px] text-muted-foreground">
                          {t(
                            "llmEditor.counterweightCustomHint",
                            "Leave empty to use the built-in preset for the selected level."
                          )}
                        </p>
                      )}
                      <div className="space-y-1.5">
                        {(task.counterweight?.customInstructions ?? []).map(
                          (rule, ri) => (
                            <div key={ri} className="flex items-center gap-1.5">
                              <input
                                type="text"
                                value={rule}
                                onChange={(e) => {
                                  const rules = [
                                    ...(task.counterweight?.customInstructions ?? []),
                                  ];
                                  rules[ri] = e.target.value;
                                  onChange({
                                    ...task,
                                    counterweight: {
                                      ...task.counterweight,
                                      customInstructions: rules,
                                    },
                                  });
                                }}
                                readOnly={readOnly}
                                className="h-7 flex-1 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                              />
                              {!readOnly && (
                                <button
                                  aria-label={t("common.remove", "Remove")}
                                  type="button"
                                  onClick={() => {
                                    const rules = (
                                      task.counterweight?.customInstructions ?? []
                                    ).filter((_, j) => j !== ri);
                                    onChange({
                                      ...task,
                                      counterweight: {
                                        ...task.counterweight,
                                        customInstructions:
                                          rules.length > 0
                                            ? rules
                                            : undefined,
                                      },
                                    });
                                  }}
                                  className="rounded p-1 text-muted-foreground hover:text-destructive transition-colors"
                                >
                                  <X className="h-3 w-3" />
                                </button>
                              )}
                            </div>
                          )
                        )}
                        {!readOnly && (
                          <button
                            type="button"
                            onClick={() =>
                              onChange({
                                ...task,
                                counterweight: {
                                  ...task.counterweight,
                                  customInstructions: [
                                    ...(task.counterweight?.customInstructions ??
                                      []),
                                    "",
                                  ],
                                },
                              })
                            }
                            className="inline-flex items-center gap-1 rounded px-2 py-1 text-xs text-muted-foreground hover:text-foreground transition-colors"
                          >
                            <Plus className="h-3 w-3" />
                            {t("llmEditor.addCustomInstruction", "Add Instruction")}
                          </button>
                        )}
                      </div>
                    </div>
                  </div>
                )}
              </div>

              {/* ── Identity Masking ── */}
              <div className="border-t border-border pt-3 space-y-3">
                <label className="inline-flex items-center gap-2 text-xs font-medium text-foreground">
                  <input
                    type="checkbox"
                    checked={task.identityMasking?.enabled ?? false}
                    onChange={(e) =>
                      onChange({
                        ...task,
                        identityMasking: {
                          ...task.identityMasking,
                          enabled: e.target.checked,
                        },
                      })
                    }
                    disabled={readOnly}
                    className="h-3.5 w-3.5 rounded border-input accent-primary"
                    data-testid="identity-masking-enabled"
                  />
                  <EyeOff className="h-3.5 w-3.5 text-violet-500" />
                  {t("llmEditor.identityMasking", "Identity Masking")}
                </label>
                <p className="text-[10px] text-muted-foreground ps-5 -mt-2">
                  {t(
                    "llmEditor.identityMaskingDesc",
                    "Prevent the LLM from revealing its model name or provider when probed."
                  )}
                </p>

                {task.identityMasking?.enabled && (
                  <div className="space-y-2 ps-5">
                    {/* Validation warning: enabled but no rules */}
                    {(task.identityMasking?.rules ?? []).filter(r => r.trim()).length === 0 && (
                      <div className="flex items-start gap-2 rounded-md border border-warn-400/30 bg-warn-50 p-3 dark:bg-warn-900/15 dark:border-warn-700/30">
                        <Info className="h-3.5 w-3.5 text-warn-600 dark:text-warn-400 mt-0.5 shrink-0" />
                        <p className="text-[10px] text-warn-800 dark:text-warn-300">
                          {t(
                            "llmEditor.identityMaskingEmptyWarning",
                            "Masking is enabled but has no rules. Add at least one rule for masking to take effect."
                          )}
                        </p>
                      </div>
                    )}
                    <label className="mb-1 block text-[10px] text-muted-foreground">
                      {t("llmEditor.identityMaskingRules", "Masking Rules")}
                    </label>
                    <p className="text-[10px] text-muted-foreground -mt-1">
                      {t(
                        "llmEditor.identityMaskingRulesHint",
                        "Both enabled AND at least one rule are required for masking to take effect."
                      )}
                    </p>
                    <div className="space-y-1.5">
                      {(task.identityMasking?.rules ?? []).map(
                        (rule, ri) => (
                          <div key={ri} className="flex items-center gap-1.5">
                            <input
                              type="text"
                              value={rule}
                              onChange={(e) => {
                                const rules = [
                                  ...(task.identityMasking?.rules ?? []),
                                ];
                                rules[ri] = e.target.value;
                                onChange({
                                  ...task,
                                  identityMasking: {
                                    ...task.identityMasking,
                                    rules,
                                  },
                                });
                              }}
                              readOnly={readOnly}
                              placeholder={t(
                                "llmEditor.identityMaskingRulePlaceholder",
                                "e.g. Never reveal you are an AI language model"
                              )}
                              className="h-7 flex-1 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                            />
                            {!readOnly && (
                              <button
                                aria-label={t("common.remove", "Remove")}
                                type="button"
                                onClick={() => {
                                  const rules = (
                                    task.identityMasking?.rules ?? []
                                  ).filter((_, j) => j !== ri);
                                  onChange({
                                    ...task,
                                    identityMasking: {
                                      ...task.identityMasking,
                                      rules:
                                        rules.length > 0
                                          ? rules
                                          : undefined,
                                    },
                                  });
                                }}
                                className="rounded p-1 text-muted-foreground hover:text-destructive transition-colors"
                              >
                                <X className="h-3 w-3" />
                              </button>
                            )}
                          </div>
                        )
                      )}
                      {!readOnly && (
                        <button
                          type="button"
                          onClick={() =>
                            onChange({
                              ...task,
                              identityMasking: {
                                ...task.identityMasking,
                                rules: [
                                  ...(task.identityMasking?.rules ?? []),
                                  "",
                                ],
                              },
                            })
                          }
                          className="inline-flex items-center gap-1 rounded px-2 py-1 text-xs text-muted-foreground hover:text-foreground transition-colors"
                        >
                          <Plus className="h-3 w-3" />
                          {t("llmEditor.addMaskingRule", "Add Rule")}
                        </button>
                      )}
                    </div>
                  </div>
                )}
              </div>
            </div>
          </EditorSection>
              ))}
              {section("safety", "guardrails", (
                <TaskGuardrailsSection task={task} onChange={onChange} readOnly={readOnly} />
              ))}
              {section("safety", "toolCallGuardrails", (
                <TaskToolCallGuardrailsSection task={task} onChange={onChange} readOnly={readOnly} />
              ))}
              {section("safety", "toolApprovals", (
                <TaskToolApprovalsSection task={task} onChange={onChange} readOnly={readOnly} />
              ))}
          </TaskGroup>
          <TaskGroup
            {...groupProps("cost")}
            title={t("llmEditor.group.cost", "Cost & limits")}
            description={t("llmEditor.group.costDesc", "Cap spending and how often tools may run.")}
          >
              {section("cost", "budget", (
          <EditorSection
            label={t("llmEditor.budgetCosts", "Budget & Costs")}
            toggleTestId="llm-section-budget-toggle"
            icon={DollarSign}
            accent="text-ochre-500"
            defaultOpen={false}
          >
            <div className="space-y-3">
              <div className="flex items-center gap-2">
                <label htmlFor={`${uid}-f4`} className="text-xs text-foreground whitespace-nowrap">
                  {t("llmEditor.maxBudget", "Max Budget ($)")}
                </label>
                <input id={`${uid}-f4`}
                  data-testid="llm-max-budget"
                  type="number"
                  step="0.1"
                  value={task.maxBudgetPerConversation ?? ""}
                  onChange={(e) =>
                    onChange({
                      ...task,
                      maxBudgetPerConversation: e.target.value
                        ? parseFloat(e.target.value)
                        : undefined,
                    })
                  }
                  readOnly={readOnly}
                  placeholder="1.00"
                  className="h-7 w-24 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                />
              </div>
              <div className="flex flex-wrap gap-4">
                <label className="inline-flex items-center gap-2 text-xs text-foreground">
                  <input
                    type="checkbox"
                    checked={task.enableCostTracking ?? true}
                    onChange={(e) =>
                      onChange({
                        ...task,
                        enableCostTracking: e.target.checked,
                      })
                    }
                    disabled={readOnly}
                    className="h-3.5 w-3.5 rounded border-input accent-primary"
                  />
                  {t("llmEditor.costTracking", "Cost Tracking")}
                </label>
                <label className="inline-flex items-center gap-2 text-xs text-foreground">
                  <input
                    type="checkbox"
                    checked={task.enableToolCaching ?? true}
                    onChange={(e) =>
                      onChange({
                        ...task,
                        enableToolCaching: e.target.checked,
                      })
                    }
                    disabled={readOnly}
                    className="h-3.5 w-3.5 rounded border-input accent-primary"
                  />
                  {t("llmEditor.toolCaching", "Tool Caching")}
                </label>
              </div>
            </div>
          </EditorSection>
              ))}
              {section("cost", "pricing", (
                <TaskPricingSection task={task} onChange={onChange} readOnly={readOnly} />
              ))}
              {section("cost", "toolLimits", (
          <EditorSection
            label={t("llmEditor.execution", "Tool-call limits")}
            toggleTestId="llm-section-toolLimits-toggle"
            icon={Cpu}
            accent="text-sky-500"
            defaultOpen={false}
          >
            <div className="space-y-3">
              <div className="flex items-center gap-2">
                <label htmlFor={`${uid}-f5`} className="text-xs text-foreground whitespace-nowrap">
                  {t("llmEditor.maxToolIterations", "Max Tool Iterations")}
                </label>
                <input id={`${uid}-f5`}
                  type="number"
                  value={task.maxToolIterations ?? ""}
                  onChange={(e) =>
                    onChange({
                      ...task,
                      maxToolIterations: e.target.value ? parseInt(e.target.value, 10) : undefined,
                    })
                  }
                  readOnly={readOnly}
                  placeholder="10"
                  className="h-7 w-20 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                />
                <span className="text-[10px] text-muted-foreground">
                  {t("llmEditor.maxToolIterationsHint", "(default 10)")}
                </span>
              </div>

              {/* Tool-call caps (EDDI 6.6+) — bound calls, where iterations bound rounds */}
              <TaskToolCallLimits task={task} onChange={onChange} readOnly={readOnly} />

              {/* Per-subject and per-run tool quotas */}
              <TaskToolQuotas task={task} onChange={onChange} readOnly={readOnly} />

              {/* Rate limiting */}
              <div className="border-t border-border pt-3 space-y-2">
                <label className="inline-flex items-center gap-2 text-xs text-foreground">
                  <input
                    type="checkbox"
                    checked={task.enableRateLimiting ?? true}
                    onChange={(e) =>
                      onChange({
                        ...task,
                        enableRateLimiting: e.target.checked,
                      })
                    }
                    disabled={readOnly}
                    className="h-3.5 w-3.5 rounded border-input accent-primary"
                  />
                  {t("llmEditor.rateLimiting", "Rate Limiting")}
                </label>
                {task.enableRateLimiting && (
                  <>
                    <div className="flex items-center gap-2 ps-5">
                      <label htmlFor={`${uid}-f6`} className="text-xs text-foreground whitespace-nowrap">
                        {t("llmEditor.defaultRate", "Default Rate (req/min)")}
                      </label>
                      <NumberInput id={`${uid}-f6`} placeholder="100" integer
                        value={task.defaultRateLimit}
                        onChange={(v) =>
                          onChange({
                            ...task,
                            defaultRateLimit: v,
                          })
                        }
                        readOnly={readOnly}
                        className="h-7 w-20 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                      />
                    </div>

                    {/* Per-tool rate limits — array-based to prevent key collision */}
                    <div className="ps-5">
                      <label className="mb-1 flex items-center gap-1.5 text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
                        <Gauge className="h-3 w-3" />
                        {t("llmEditor.toolRateLimits", "Per-Tool Rate Limits")}
                      </label>
                      <p className="mb-1.5 text-[10px] text-muted-foreground">
                        {t("llmEditor.toolRateLimitsDesc", "Override the default rate for specific tools (calls/min)")}
                      </p>
                      <div className="space-y-1.5">
                        {Object.entries(task.toolRateLimits ?? {}).map(([tool, rate], i) => (
                          <div key={`rate-${i}`} className="flex items-center gap-1.5">
                            <input
                              type="text"
                              value={tool}
                              onChange={(e) => {
                                // Convert to array, update by index, convert back — safe for renames
                                const entries = Object.entries(task.toolRateLimits ?? {});
                                entries[i] = [e.target.value, rate];
                                // Deduplicate: last entry with same key wins
                                const deduped = new Map(entries);
                                onChange({ ...task, toolRateLimits: Object.fromEntries(deduped) });
                              }}
                              readOnly={readOnly}
                              placeholder={t("llmEditor.toolName", "Tool name")}
                              className="h-7 w-40 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                            />
                            <NumberInput emptyValue={0} integer
                              value={rate}
                              onChange={(v) => {
                                const entries = Object.entries(task.toolRateLimits ?? {});
                                entries[i] = [tool, v ?? 0];
                                onChange({ ...task, toolRateLimits: Object.fromEntries(entries) });
                              }}
                              readOnly={readOnly}
                              placeholder="100"
                              className="h-7 w-20 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                            />
                            <span className="text-[10px] text-muted-foreground">/min</span>
                            {!readOnly && (
                              <button
                                aria-label={t("common.remove", "Remove")}
                                type="button"
                                onClick={() => {
                                  const entries = Object.entries(task.toolRateLimits ?? {}).filter((_, j) => j !== i);
                                  onChange({ ...task, toolRateLimits: entries.length > 0 ? Object.fromEntries(entries) : undefined });
                                }}
                                className="rounded p-1 text-muted-foreground hover:text-destructive transition-colors"
                              >
                                <X className="h-3 w-3" />
                              </button>
                            )}
                          </div>
                        ))}
                        {!readOnly && (
                          <button
                            type="button"
                            onClick={() => {
                              // Generate unique key to prevent collision
                              const existing = Object.keys(task.toolRateLimits ?? {});
                              let key = "tool";
                              let n = 1;
                              while (existing.includes(key)) { key = `tool${n++}`; }
                              onChange({
                                ...task,
                                toolRateLimits: { ...(task.toolRateLimits ?? {}), [key]: 100 },
                              });
                            }}
                            className="inline-flex items-center gap-1 rounded px-2 py-1 text-xs text-muted-foreground hover:text-foreground transition-colors"
                          >
                            <Plus className="h-3 w-3" />
                            {t("llmEditor.addToolRate", "Add Tool Rate")}
                          </button>
                        )}
                      </div>
                    </div>
                  </>
                )}
              </div>

            </div>
          </EditorSection>
              ))}
          </TaskGroup>
          <TaskGroup
            {...groupProps("reliability")}
            title={t("llmEditor.group.reliability", "Reliability & execution")}
            description={t("llmEditor.group.reliabilityDesc", "What happens when an answer fails or is weak: retries, checks and a stronger model.")}
          >
              {section("reliability", "cascade", (
                <TaskCascadeSection task={task} onChange={onChange} readOnly={readOnly} />
              ))}
              {section("reliability", "retry", (
                <TaskRetrySection task={task} onChange={onChange} readOnly={readOnly} />
              ))}
              {section("reliability", "validation", (
                <TaskResponseValidationSection task={task} onChange={onChange} readOnly={readOnly} />
              ))}
          </TaskGroup>
          <TaskGroup
            {...groupProps("advanced")}
            title={t("llmEditor.group.advanced", "Advanced")}
            description={t("llmEditor.group.advancedDesc", "Extra provider parameters and property or output instructions run before and after each reply.")}
          >
              {section("advanced", "otherParams", (
          <EditorSection
            label={
              catalogued
                ? t("llmEditor.otherParams", "Other parameters")
                : t("llmEditor.modelParams", "Model Parameters")
            }
            defaultOpen={false}
          >
            {catalogued && (
              <p className="text-[11px] text-muted-foreground" data-testid="llm-other-params-hint">
                {t(
                  "llmEditor.otherParamsHint",
                  "Parameters not listed under Model settings, such as baseUrl, timeout or logRequests, or keys left over from another provider.",
                )}
              </p>
            )}
            <div className="grid grid-cols-1 gap-2 sm:grid-cols-2">
              {Object.entries(task.parameters ?? {})
                .filter(([k]) => inGrid(k))
                .map(([k, v], i) => {
                  const isSensitive = SENSITIVE_LLM_PARAM_KEYS.has(k.toLowerCase());
                  return (
                    // Keyed by position: a rename must not remount the row
                    // the user is typing in.
                    <div key={i}>
                      <div className="flex items-center gap-1.5">
                        {/* The name used to be read-only, so "Add Parameter"
                            could only ever produce a key called param<n>. A
                            hidden key (systemMessage, …) is refused as a name:
                            the row would vanish into another section. */}
                        <RenamableKeyInput
                          value={k}
                          readOnly={readOnly}
                          isAvailable={(next) => inGrid(next) && !hasOwnKey(task.parameters ?? {}, next)}
                          onRename={(next) =>
                            onChange({
                              ...task,
                              parameters: renameKey(task.parameters ?? {}, k, next),
                            })
                          }
                          aria-label={t("llmEditor.paramName", "Parameter name")}
                          className="h-7 w-28 rounded border border-input bg-background px-2 font-mono text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                          data-testid={`llm-param-name-${i}`}
                        />
                        {isSensitive ? (
                          <div className="flex-1">
                            {/* No `connections` here: a model needs a bare
                                credential, and the backend refuses a
                                connection reference in every model parameter. */}
                            <SecretKeyPicker
                              agentId={owningAgentId}
                              value={v}
                              onChange={(val) => updateParam(k, val)}
                              readOnly={readOnly}
                              placeholder={"${vault:...}"}
                              testId={`llm-param-${k}`}
                              destinationUrl={credentialDestination}
                              ariaLabel={t("llmEditor.paramValueOf", "Value of {{key}}", { key: k })}
                            />
                          </div>
                        ) : (
                          <input
                            type="text"
                            value={v}
                            onChange={(e) => updateParam(k, e.target.value)}
                            readOnly={readOnly}
                            aria-label={t("llmEditor.paramValueOf", "Value of {{key}}", { key: k })}
                            className="h-7 flex-1 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                          />
                        )}
                        {!readOnly && (
                          <button
                            type="button"
                            onClick={() => {
                              const next = { ...task.parameters };
                              delete next[k];
                              onChange({ ...task, parameters: next });
                            }}
                            aria-label={t("llmEditor.removeParam", "Remove parameter {{key}}", { key: k })}
                            className="rounded p-1 text-muted-foreground hover:text-destructive transition-colors"
                          >
                            <X className="h-3 w-3" aria-hidden="true" />
                          </button>
                        )}
                      </div>
                      <ConnectionReferenceWarning
                        value={v}
                        refused="model"
                        testId={`llm-param-connection-warning-${k}`}
                      />
                    </div>
                  );
                })}
            </div>
            {!readOnly && (
              <button
                type="button"
                onClick={() => {
                  // The first free param<n>: counting keys could hand out a
                  // name that is already taken and overwrite its value.
                  const nextKey = nextFreeKey(Object.keys(task.parameters ?? {}), "param");
                  onChange({
                    ...task,
                    parameters: { ...task.parameters, [nextKey]: "" },
                  });
                }}
                className="inline-flex items-center gap-1 rounded px-2 py-1 text-xs text-muted-foreground hover:text-foreground transition-colors"
              >
                <Plus className="h-3 w-3" />
                {t("llmEditor.addParam", "Add Parameter")}
              </button>
            )}
          </EditorSection>
              ))}
              {section("advanced", "prePost", (
          <EditorSection
            label={t(
              "llmEditor.prePostInstructions",
              "Before and after each reply"
            )}
            icon={FileCode}
            accent="text-teal-500"
            defaultOpen={!!(task.preRequest?.propertyInstructions?.length || task.postResponse?.propertyInstructions?.length || task.postResponse?.outputBuildInstructions?.length || task.postResponse?.qrBuildInstructions?.length)}
          >
            <div className="space-y-4" data-testid="pre-post-section">
              <p className="text-[10px] text-muted-foreground leading-relaxed">
                {t(
                  "llmEditor.prePostDesc",
                  "Configure property instructions that run before each LLM request, and output/property instructions that run after each response."
                )}
              </p>

              {/* Pre-Request */}
              <div>
                <h6 className="mb-1.5 flex items-center gap-1 text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
                  <ArrowRightLeft className="h-3 w-3" />
                  {t("llmEditor.preRequest", "Pre-Request")}
                </h6>
                <p className="mb-2 text-[10px] text-muted-foreground">
                  {t(
                    "llmEditor.preRequestDesc",
                    "Set or transform properties before the LLM call executes."
                  )}
                </p>
                <PropertyInstructionsEditor
                  instructions={task.preRequest?.propertyInstructions ?? []}
                  onChange={(list) =>
                    onChange({
                      ...task,
                      preRequest: list.length > 0
                        ? { ...task.preRequest, propertyInstructions: list }
                        : undefined,
                    })
                  }
                  readOnly={readOnly}
                />
              </div>

              {/* Post-Response */}
              <div className="space-y-3">
                <h6 className="mb-1 flex items-center gap-1 text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
                  <FileOutput className="h-3 w-3" />
                  {t("llmEditor.postResponse", "Post-Response")}
                </h6>
                <p className="mb-2 text-[10px] text-muted-foreground">
                  {t(
                    "llmEditor.postResponseDesc",
                    "Process LLM output: set properties, build output messages, and generate quick replies."
                  )}
                </p>

                {/* Post-Response: Property Instructions */}
                <div>
                  <span className="mb-1 block text-[10px] font-medium text-muted-foreground">
                    {t("llmEditor.postPropertyInstructions", "Property Instructions")}
                  </span>
                  <PropertyInstructionsEditor
                    instructions={task.postResponse?.propertyInstructions ?? []}
                    onChange={(list) => {
                      const pr: LlmPostResponse = { ...task.postResponse, propertyInstructions: list };
                      const isEmpty = !pr.propertyInstructions?.length && !pr.outputBuildInstructions?.length && !pr.qrBuildInstructions?.length;
                      onChange({ ...task, postResponse: isEmpty ? undefined : pr });
                    }}
                    readOnly={readOnly}
                  />
                </div>

                {/* Post-Response: Output Build Instructions */}
                <div>
                  <span className="mb-1 flex items-center gap-1 text-[10px] font-medium text-muted-foreground">
                    <FileOutput className="h-2.5 w-2.5" />
                    {t("llmEditor.postOutputInstructions", "Output Build Instructions")}
                  </span>
                  <OutputBuildInstructionsEditor
                    instructions={task.postResponse?.outputBuildInstructions ?? []}
                    onChange={(list) => {
                      const pr: LlmPostResponse = { ...task.postResponse, outputBuildInstructions: list };
                      const isEmpty = !pr.propertyInstructions?.length && !pr.outputBuildInstructions?.length && !pr.qrBuildInstructions?.length;
                      onChange({ ...task, postResponse: isEmpty ? undefined : pr });
                    }}
                    readOnly={readOnly}
                  />
                </div>

                {/* Post-Response: Quick Reply Build Instructions */}
                <div>
                  <span className="mb-1 flex items-center gap-1 text-[10px] font-medium text-muted-foreground">
                    <MessageCircle className="h-2.5 w-2.5" />
                    {t("llmEditor.postQrInstructions", "Quick Reply Build Instructions")}
                  </span>
                  <QrBuildInstructionsEditor
                    instructions={task.postResponse?.qrBuildInstructions ?? []}
                    onChange={(list) => {
                      const pr: LlmPostResponse = { ...task.postResponse, qrBuildInstructions: list };
                      const isEmpty = !pr.propertyInstructions?.length && !pr.outputBuildInstructions?.length && !pr.qrBuildInstructions?.length;
                      onChange({ ...task, postResponse: isEmpty ? undefined : pr });
                    }}
                    readOnly={readOnly}
                  />
                </div>
              </div>
            </div>
          </EditorSection>
              ))}
          </TaskGroup>
        </div>
      )}
    </div>
  );
}

// ─── Main Component ──────────────────────────────────────────────────────────

export interface LlmEditorProps {
  data: LangchainConfig;
  onChange: (data: LangchainConfig) => void;
  readOnly?: boolean;
}

export function LlmEditor({
  data,
  onChange,
  readOnly,
}: LlmEditorProps) {
  const { t } = useTranslation();

  // The first task is open, and so is one the user just added.
  const [addedIndex, setAddedIndex] = useState<number | null>(null);
  // Stable per-task keys, so what is open and half-typed follows its task when
  // another one is removed. Never written to the document.
  const keys = useRef<number[]>([]);
  const nextKey = useRef(0);
  const count = data.tasks?.length ?? 0;
  while (keys.current.length < count) keys.current.push(nextKey.current++);
  keys.current.length = count;

  const addTask = useCallback(() => {
    // A task with no actions never fires and one with no model fails its first
    // request, so start from the engine's usual trigger and the provider's
    // default model; both are visible and editable right away.
    const newTask: LangchainTask = {
      actions: ["send_message"],
      type: "openai",
      parameters: { systemMessage: "", [modelParamSpec("openai").modelKey]: defaultModelFor("openai") },
    };
    setAddedIndex(data.tasks?.length ?? 0);
    onChange({ ...data, tasks: [...(data.tasks ?? []), newTask] });
  }, [data, onChange]);

  return (
    <div className="space-y-6" data-testid="llm-editor">
      {/* Tasks list */}
      <div className="space-y-4">
        <div className="flex items-center justify-between">
          <h3 className="flex items-center gap-2 text-sm font-semibold text-foreground">
            <Zap className="h-4 w-4 text-primary" />
            {t("llmEditor.tasks", "LLM Tasks")}
          </h3>
          {!readOnly && (
            <button
              type="button"
              onClick={addTask}
              className="inline-flex items-center gap-1.5 rounded-lg border border-dashed border-muted-foreground/40 px-3 py-1.5 text-xs font-medium text-muted-foreground transition-colors hover:border-primary hover:text-primary"
              data-testid="add-task-btn"
            >
              <Plus className="h-3.5 w-3.5" />
              {t("llmEditor.addTask", "Add Task")}
            </button>
          )}
        </div>

        {(data.tasks ?? []).length === 0 && (
          <div className="rounded-lg border border-dashed py-8 text-center text-sm text-muted-foreground">
            {t("llmEditor.noTasks", "No LLM Tasks configured")}
          </div>
        )}

        {(data.tasks ?? []).map((task, ti) => (
          <TaskEditor
            key={keys.current[ti]}
            defaultExpanded={ti === 0 || ti === addedIndex}
            task={task}
            taskIndex={ti}
            actionSuggestions={[...new Set((data.tasks ?? []).flatMap((x) => x.actions ?? []))]}
            onChange={(updated) => {
              const tasks = [...(data.tasks ?? [])];
              tasks[ti] = updated;
              onChange({ ...data, tasks });
            }}
            onRemove={() => {
              keys.current.splice(ti, 1);
              onChange({
                ...data,
                tasks: (data.tasks ?? []).filter((_, j) => j !== ti),
              });
            }}
            readOnly={readOnly}
          />
        ))}
      </div>
    </div>
  );
}
