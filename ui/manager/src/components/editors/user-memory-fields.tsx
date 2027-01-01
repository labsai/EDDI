import { useId } from "react";
import { useTranslation } from "react-i18next";
import { Link } from "react-router-dom";
import type { DreamConfig, MemoryGuardrails } from "@eddi/app-kit/lib/api/agents";
import { useOwningAgentId } from "@/hooks/use-owning-agent";
import { SecretKeyPicker } from "@eddi/app-kit/components/shared/secret-key-picker";
import { dreamMinEntriesInvalid, dreamTargetInvalid } from "@/lib/user-memory-config";
import {
  AddBox,
  AdvancedSettings,
  CheckField,
  CheckList,
  NumberField,
  RemoveButton,
  SettingsHint,
  settingsFieldClass,
} from "./settings-fields";

/** `UserMemoryEntry.DEFAULT_CATEGORIES`: the only ones a write is stored under. */
const MEMORY_CATEGORIES = ["preference", "fact", "context"] as const;
const VISIBILITIES = ["self", "group", "global"] as const;

/** What the model's own memory writes may do: `guardrails` beyond the length and count limits. */
export function MemoryWriteAccessFields({
  guardrails,
  defaultVisibility,
  onChange,
  disabled,
}: {
  guardrails: MemoryGuardrails;
  defaultVisibility: string;
  onChange: (next: Partial<MemoryGuardrails>) => void;
  disabled?: boolean;
}) {
  const { t } = useTranslation();
  // The backend reads the names in any case, and an empty list as "self only".
  const allowed = (guardrails.allowedVisibilities ?? []).map((v) => v.trim().toLowerCase());
  const selected = allowed.length > 0 ? allowed : ["self"];
  const visibilityLabel: Record<string, string> = {
    self: t("agentDetail.memory.scopeSelf", "Only this agent"),
    group: t("agentDetail.memory.scopeGroup", "Agents of the same agent team"),
    global: t("agentDetail.memory.scopeGlobal", "Every agent"),
  };
  const categoryLabel: Record<string, string> = {
    preference: t("agentDetail.memory.categoryPreference", "Preferences"),
    fact: t("agentDetail.memory.categoryFact", "Facts"),
    context: t("agentDetail.memory.categoryContext", "Context"),
  };
  const categories = guardrails.allowedCategories ?? [...MEMORY_CATEGORIES];
  const globalAllowed = selected.includes("global") || defaultVisibility === "global";
  return (
    <div className="space-y-3">
      <CheckList
        legend={t("agentDetail.memory.visibilities", "Who may see what the model remembers")}
        hint={t(
          "agentDetail.memory.visibilitiesHint",
          "The default visibility above is always allowed. Allowing more lets a manipulated model spread a false memory to other agents.",
        )}
        options={VISIBILITIES.map((v) => ({ value: v, label: visibilityLabel[v]! }))}
        selected={selected}
        onChange={(allowedVisibilities) => onChange({ allowedVisibilities })}
        disabled={disabled}
        testId="memory-visibilities"
      />
      {(globalAllowed || guardrails.allowGlobalKeyOverwrite === true) && (
        <CheckField
          label={t("agentDetail.memory.globalOverwrite", "Let it replace memories that other agents share with everyone")}
          hint={t("agentDetail.memory.globalOverwriteHint", "Switched off, the model must use another name or keep the memory to this agent.")}
          checked={guardrails.allowGlobalKeyOverwrite === true}
          onChange={(allowGlobalKeyOverwrite) => onChange({ allowGlobalKeyOverwrite })}
          disabled={disabled}
          testId="memory-global-overwrite"
        />
      )}
      <CheckList
        legend={t("agentDetail.memory.categories", "What it may remember")}
        options={MEMORY_CATEGORIES.map((c) => ({ value: c, label: categoryLabel[c]! }))}
        selected={categories}
        onChange={(allowedCategories) => onChange({ allowedCategories })}
        disabled={disabled}
        error={categories.length === 0 ? t("agentDetail.memory.categoriesNone", "With nothing selected the model cannot remember anything.") : null}
        testId="memory-categories"
      />
    </div>
  );
}

/** The Dream settings beyond its switch, schedule, model and budget. */
export function DreamDetailFields({
  dream,
  onChange,
  disabled,
}: {
  dream: DreamConfig;
  onChange: (next: Partial<DreamConfig>) => void;
  disabled?: boolean;
}) {
  const { t } = useTranslation();
  const id = useId();
  const contradictions = dream.detectContradictions !== false;
  const summarize = dream.summarizeInteractions === true;
  const targetInvalid = dreamTargetInvalid(dream);
  const minInvalid = dreamMinEntriesInvalid(dream);
  const unknown = (value: string) => t("agentDetail.storedValueUnknown", "{{value}} (not a known value)", { value });

  const select = (
    field: "contradictionResolution" | "summarizeGroupBy" | "onValidationFailure",
    label: string,
    fallback: string,
    options: Record<string, string>,
    testId: string,
  ) => {
    const value = dream[field] ?? fallback;
    return (
      <div className="min-w-0">
        <label htmlFor={`${id}-${field}`} className="mb-0.5 block text-[10px] text-muted-foreground">
          {label}
        </label>
        <select
          id={`${id}-${field}`}
          className={settingsFieldClass}
          value={value}
          onChange={(e) => onChange({ [field]: e.target.value })}
          disabled={disabled}
          data-testid={testId}
        >
          {Object.entries(options).map(([v, text]) => (
            <option key={v} value={v}>
              {text}
            </option>
          ))}
          {!Object.keys(options).includes(value) && <option value={value}>{unknown(value)}</option>}
        </select>
      </div>
    );
  };

  return (
    <div className="space-y-3">
      {contradictions &&
        select(
          "contradictionResolution",
          t("agentDetail.memory.contradiction", "When two memories contradict each other"),
          "keep_newest",
          {
            keep_newest: t("agentDetail.memory.contradictionLog", "Only log it"),
            mark_contested: t("agentDetail.memory.contradictionMark", "Mark both as disputed, so the agent can ask"),
            supersede_older: t("agentDetail.memory.contradictionSupersede", "Retire the older one where the newer reaches the same readers"),
          },
          "dream-contradiction",
        )}

      {/* A refused target stays on screen: it still blocks the save. */}
      {(summarize || targetInvalid || minInvalid) && (
        <>
          <SettingsHint>
            {t("agentDetail.memory.summarizeHint", "Replaces several related memories with fewer new ones. The originals are deleted.")}
          </SettingsHint>
          <DreamModelAccess dream={dream} onChange={onChange} disabled={disabled} />
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-3">
            {select(
              "summarizeGroupBy",
              t("agentDetail.memory.groupBy", "Combine memories"),
              "category",
              {
                category: t("agentDetail.memory.groupByCategory", "Within each category"),
                all: t("agentDetail.memory.groupByAll", "All together"),
              },
              "dream-group-by",
            )}
            <NumberField
              label={t("agentDetail.memory.minEntries", "Start from this many entries")}
              value={dream.summarizeMinEntries}
              onChange={(summarizeMinEntries) => onChange({ summarizeMinEntries })}
              error={minInvalid ? t("agentDetail.memory.errWholeNumber", "Enter a whole number.") : null}
              placeholder="5"
              min={1}
              disabled={disabled}
              testId="dream-min-entries"
            />
            <NumberField
              label={t("agentDetail.memory.targetEntries", "Aim for this many")}
              value={dream.summarizeTargetEntries}
              onChange={(summarizeTargetEntries) => onChange({ summarizeTargetEntries })}
              placeholder="2"
              min={1}
              disabled={disabled}
              error={targetInvalid ? t("agentDetail.memory.errTarget", "Enter a whole number, 1 or more.") : null}
              testId="dream-target-entries"
            />
          </div>
          <CheckField
            label={t("agentDetail.memory.cite", "Check every summary against its originals")}
            hint={t(
              "agentDetail.memory.citeHint",
              "Each new memory must name the entries it came from, and its numbers must appear in them. Recommended, because the originals are deleted.",
            )}
            checked={dream.citeSources === true}
            onChange={(citeSources) => onChange({ citeSources })}
            disabled={disabled}
            testId="dream-cite"
          />
          {dream.citeSources === true && (
            <div className="ps-5">
              {select(
                "onValidationFailure",
                t("agentDetail.memory.onFail", "If a summary fails the check"),
                "fallback_to_previous",
                {
                  fallback_to_previous: t("agentDetail.memory.onFailKeepOriginals", "Keep the originals"),
                  retry_once: t("agentDetail.memory.onFailRetry", "Try once more, then keep the originals"),
                  keep: t("agentDetail.memory.onFailUse", "Use the summary anyway"),
                },
                "dream-on-fail",
              )}
            </div>
          )}
        </>
      )}

      <AdvancedSettings label={t("agentDetail.memory.advanced", "Advanced")} testId="dream-advanced">
        <CheckField
          label={t("agentDetail.memory.crossAgent", "Also maintain memories written by other agents")}
          hint={t(
            "agentDetail.memory.crossAgentHint",
            "This agent's rules may then delete other agents' memories of the user, and its model sees their private entries.",
          )}
          checked={dream.crossAgentMaintenance === true}
          onChange={(crossAgentMaintenance) => onChange({ crossAgentMaintenance })}
          disabled={disabled}
          testId="dream-cross-agent"
        />
        {summarize && (
          <>
            {(dream.summarizeGroupBy ?? "category") !== "all" && (
              <CheckField
                label={t("agentDetail.memory.provenance", "Do not mix memories of different agents")}
                hint={t("agentDetail.memory.provenanceHint", "Summaries are made separately for each agent that wrote the entries.")}
                checked={dream.preserveAgentProvenance === true}
                onChange={(preserveAgentProvenance) => onChange({ preserveAgentProvenance })}
                disabled={disabled}
                testId="dream-provenance"
              />
            )}
            <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
              <NumberField
                label={t("agentDetail.memory.inputPrice", "Input price per 1M tokens ($)")}
                value={dream.inputPricePer1M}
                onChange={(n) => onChange({ inputPricePer1M: n })}
                min={0}
                step="any"
                placeholder={t("agentDetail.memory.priceUnset", "Not set")}
                disabled={disabled}
                testId="dream-input-price"
              />
              <NumberField
                label={t("agentDetail.memory.outputPrice", "Output price per 1M tokens ($)")}
                value={dream.outputPricePer1M}
                onChange={(n) => onChange({ outputPricePer1M: n })}
                min={0}
                step="any"
                placeholder={t("agentDetail.memory.priceUnset", "Not set")}
                disabled={disabled}
                testId="dream-output-price"
              />
            </div>
            <SettingsHint>
              {t(
                "agentDetail.memory.priceHint",
                "Used to keep to the cost limit. Without prices a high estimate is assumed ($15 and $75), so a run stops early rather than late.",
              )}
            </SettingsHint>
            <div>
              <label htmlFor={`${id}-prompt`} className="mb-0.5 block text-[10px] text-muted-foreground">
                {t("agentDetail.memory.prompt", "Instructions for the summary")}
              </label>
              <textarea
                id={`${id}-prompt`}
                rows={4}
                className="w-full rounded-md border border-input bg-background px-2 py-1 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60"
                value={dream.summarizationPrompt ?? ""}
                onChange={(e) => onChange({ summarizationPrompt: e.target.value || null })}
                placeholder={t("agentDetail.memory.promptPlaceholder", "Empty: the built-in instructions")}
                disabled={disabled}
                data-testid="dream-prompt"
              />
            </div>
          </>
        )}
        {/* Deprecated, but enforced while it is stored: shown so it can be removed. */}
        {dream.maxSummarizationCalls != null && (
          <div className="flex items-start gap-2 text-xs text-foreground" data-testid="dream-legacy-calls">
            <span className="flex-1">
              {t("agentDetail.memory.legacyCalls", "Older limit still in force: at most {{max}} model calls per run. The cost limit replaces it.", {
                max: dream.maxSummarizationCalls,
              })}
            </span>
            {!disabled && (
              <RemoveButton
                item={t("agentDetail.memory.legacyCallsName", "older call limit")}
                onClick={() => onChange({ maxSummarizationCalls: undefined })}
                testId="dream-legacy-calls-remove"
              />
            )}
          </div>
        )}
      </AdvancedSettings>
    </div>
  );
}

/** The model's credentials: Dream runs in the background and inherits none from the agent's LLM tasks. */
function DreamModelAccess({ dream, onChange, disabled }: { dream: DreamConfig; onChange: (next: Partial<DreamConfig>) => void; disabled?: boolean }) {
  const { t } = useTranslation();
  const id = useId();
  const owningAgentId = useOwningAgentId();
  const parameters = dream.parameters ?? {};
  const others = Object.entries(parameters).filter(([name]) => name !== "apiKey");
  function set(name: string, value: string | undefined) {
    const next = { ...parameters };
    if (value === undefined) delete next[name];
    else next[name] = value;
    onChange({ parameters: next });
  }
  return (
    <div className="space-y-2">
      <div>
        <label htmlFor={`${id}-key`} className="mb-0.5 block text-[10px] text-muted-foreground">
          {t("agentDetail.memory.apiKey", "API key for this model")}
        </label>
        <SecretKeyPicker
          id={`${id}-key`}
          agentId={owningAgentId}
          value={parameters.apiKey ?? ""}
          onChange={(v) => set("apiKey", v === "" ? undefined : v)}
          readOnly={disabled}
          placeholder="${vault:…}"
          testId="dream-api-key"
        />
        <SettingsHint>
          {t("agentDetail.memory.apiKeyHint", "Runs in the background and does not use the key of the agent's LLM task. Without its own key, summarizing fails.")}
        </SettingsHint>
      </div>
      <AdvancedSettings
        label={t("agentDetail.memory.parameters", "Other model settings")}
        defaultOpen={others.length > 0}
        testId="dream-parameters"
      >
        <SettingsHint>
          {t("agentDetail.memory.parametersHint", "The same names as in an LLM task, for example baseUrl or temperature.")}
        </SettingsHint>
        <ul className="space-y-2">
          {others.map(([name, value]) => (
            <li key={name} className="flex flex-wrap items-center gap-2">
              <code dir="ltr" className="basis-28 break-all rounded bg-muted px-1.5 py-1 text-xs">
                {name}
              </code>
              <input
                dir="ltr"
                className={`${settingsFieldClass} !w-auto min-w-32 flex-1`}
                value={value ?? ""}
                onChange={(e) => set(name, e.target.value)}
                disabled={disabled}
                aria-label={t("agentDetail.memory.parameterValue", "Value of {{name}}", { name })}
                data-testid={`dream-parameter-${name}`}
              />
              {!disabled && <RemoveButton item={name} onClick={() => set(name, undefined)} testId={`dream-parameter-remove-${name}`} />}
            </li>
          ))}
        </ul>
        {!disabled && (
          <AddBox
            label={t("agentDetail.memory.parameterAdd", "Add a model setting")}
            placeholder={t("agentDetail.memory.parameterPlaceholder", "e.g. baseUrl")}
            onAdd={(name) => {
              if (!Object.keys(parameters).includes(name)) set(name, "");
            }}
            testId="dream-parameter"
          />
        )}
      </AdvancedSettings>
    </div>
  );
}

/** `dream.schedule` only documents an intention: a cycle runs when a schedule fires. */
export function DreamScheduleNote() {
  const { t } = useTranslation();
  return (
    <SettingsHint>
      <span data-testid="dream-schedule-note">
        {t(
          "agentDetail.memory.scheduleNote",
          "The time above is a note only. Dream runs when a schedule for this agent and a user triggers it, and such schedules are created through the REST API.",
        )}{" "}
        <Link to="/manage/schedules" className="text-primary underline-offset-2 hover:underline">
          {t("agentDetail.memory.openSchedules", "Open Schedules")}
        </Link>
      </span>
    </SettingsHint>
  );
}

/** For an agent without memory tools: its long-term properties follow these settings only once they are declared. */
export function OwnMemoryRules({ checked, onChange, disabled }: { checked: boolean; onChange: (on: boolean) => void; disabled?: boolean }) {
  const { t } = useTranslation();
  return (
    <CheckField
      label={t("agentDetail.memory.ownRules", "Set rules for what this agent remembers without the tools")}
      hint={t(
        "agentDetail.memory.ownRulesHint",
        "Applies to long-term properties. Without rules, a property that names no visibility can be read by every agent the user talks to.",
      )}
      checked={checked}
      onChange={onChange}
      disabled={disabled}
      testId="memory-own-rules"
    />
  );
}
