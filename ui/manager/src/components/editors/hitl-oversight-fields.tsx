import { useId, useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import type { TFunction } from "i18next";
import { Plus, X } from "lucide-react";
import { Button } from "@eddi/ui";
import { isImeComposing } from "@eddi/app-kit/lib/ime";
import type {
  AgentHitlConfig,
  AutonomyCategoryPolicy,
  AutonomyPolicyConfig,
  HitlReviewConfig,
  OversightConfig,
  SampledAuditConfig,
  SampledAuditRule,
} from "@eddi/app-kit/lib/api/hitl";
import { formatIsoDuration } from "@eddi/app-kit/lib/hitl-config";
import {
  BUILT_IN_REASON_CODES,
  EVIDENCE_CHANNELS,
  OVERSIGHT_CONFIG_LIMITS,
  OVERSIGHT_DEFAULTS,
  REVIEW_LIMITS,
  effectiveReasonCodes,
  gatedToolCategories,
  type HitlFieldProblem,
  type HitlFieldProblems,
} from "@/lib/hitl-oversight-config";
import { AdvancedSettings, CheckField, CheckList, DurationField, NumberField, SettingsError, SettingsGroup, SettingsHint, settingsFieldClass } from "./settings-fields";

/** What to do about a value the save would refuse. */
function problemText(t: TFunction, problem: HitlFieldProblem | undefined): string | null {
  switch (problem?.code) {
    case "range":
      return t("agentDetail.oversight.errRange", "A whole number from {{min}} to {{max}}.", { min: problem.min, max: problem.max });
    case "percent":
      return t("agentDetail.oversight.errPercent", "A percentage from {{min}} to 100.", { min: problem.min });
    case "duration":
      return t("agentDetail.oversight.errDuration", "Whole numbers only, from {{min}} to {{max}}.", {
        min: formatIsoDuration(problem.min).replace("P0D", "0"),
        max: formatIsoDuration(problem.max),
      });
    case "pattern":
      return t("agentDetail.oversight.errPattern", "Not a tool pattern: {{detail}}", { detail: problem.detail });
    case "tooMany":
      return t("agentDetail.oversight.errTooMany", "At most {{max}} entries.", { max: problem.max });
    case "label":
      return t("agentDetail.oversight.errLabel", "Describe the reason in 1 to {{max}} characters.", { max: problem.max });
    case "duplicate":
      return t("agentDetail.oversight.errDuplicate", "Another rule already uses this pattern.");
    case "category":
      return t("agentDetail.oversight.errCategory", "Use letters, digits and _ . : / * { } - without spaces (at most 128 characters).");
    case "approvalCategory":
      return t(
        "agentDetail.oversight.errApprovalCategory",
        "Use lower-case letters, digits and . _ : / - starting with a letter or digit (at most 128 characters).",
      );
    case "reasonCode":
      return t("agentDetail.oversight.errReasonCode", "Use 2 to 40 upper-case letters, digits and _, starting with a letter.");
    case "noReasonCodes":
      return t("agentDetail.oversight.errNoReasonCodes", "Add at least one reason, or go back to the standard reasons.");
    case "unknownReason":
      return t("agentDetail.oversight.errUnknownReason", "A selected reason is no longer in the list of reasons. Clear it.");
    case "noChannel":
      return t("agentDetail.oversight.errNoChannel", "Choose at least one: otherwise no decision could ever count.");
    default:
      return null;
  }
}

const hasProblem = (problems: HitlFieldProblems, prefix: string) => Object.keys(problems).some((path) => path.startsWith(prefix));

/** Adds a name to a list on Enter, on the button and when the box loses focus. */
function AddBox({
  label,
  placeholder,
  normalize = (s) => s,
  onAdd,
  testId,
}: {
  label: string;
  placeholder: string;
  normalize?: (text: string) => string;
  onAdd: (name: string) => void;
  testId: string;
}) {
  const { t } = useTranslation();
  const [text, setText] = useState("");
  function add() {
    const name = normalize(text.trim());
    if (name) onAdd(name);
    setText("");
  }
  return (
    <div className="flex gap-2">
      <input
        className={`${settingsFieldClass} font-mono`}
        dir="ltr"
        value={text}
        onChange={(e) => setText(e.target.value)}
        onKeyDown={(e) => {
          if (e.key !== "Enter" || isImeComposing(e)) return;
          e.preventDefault();
          add();
        }}
        onBlur={add}
        aria-label={label}
        placeholder={placeholder}
        data-testid={`${testId}-input`}
      />
      <Button type="button" size="sm" variant="outline" onClick={add} data-testid={`${testId}-add`}>
        <Plus className="h-3.5 w-3.5" aria-hidden="true" />
        {t("common.add", "Add")}
      </Button>
    </div>
  );
}

function RemoveButton({ item, onClick, testId }: { item: string; onClick: () => void; testId: string }) {
  const { t } = useTranslation();
  return (
    <button
      type="button"
      onClick={onClick}
      className="shrink-0 rounded p-1 text-muted-foreground hover:text-destructive focus:outline-none focus-visible:ring-2 focus-visible:ring-ring"
      aria-label={t("common.removeItem", { item, defaultValue: "Remove {{item}}" })}
      data-testid={testId}
    >
      <X className="h-3.5 w-3.5" aria-hidden="true" />
    </button>
  );
}

/** `hitlConfig.review` — what an approver may change, and the reasons they pick from. */
export function HitlReviewFields({
  value,
  onChange,
  problems,
  disabled,
}: {
  value: HitlReviewConfig | null | undefined;
  onChange: (next: HitlReviewConfig) => void;
  problems: HitlFieldProblems;
  disabled?: boolean;
}) {
  const { t } = useTranslation();
  const id = useId();
  const review = value ?? {};
  const patch = (next: Partial<HitlReviewConfig>) => onChange({ ...review, ...next });
  const edits = review.allowAnswerEdits === true;
  const codes = review.reasonCodes;
  // Switching to the standard list and back must not lose what was written.
  const lastCodes = useRef(codes);
  if (codes) lastCodes.current = codes;
  const categoryError = problemText(t, problems["review.approvalCategory"]);
  const codesError = problemText(t, problems["review.reasonCodes"]);

  return (
    <SettingsGroup title={t("agentDetail.oversight.reviewTitle", "What reviewers can do")} testId="hitl-review-fields">
      <CheckField
        label={t("agentDetail.oversight.allowEdits", "Let reviewers correct an answer before approving it")}
        hint={t(
          "agentDetail.oversight.allowEditsHint",
          "The corrected text goes out in the agent's name. Applies when a rule pauses the conversation; corrections to tool calls are separate.",
        )}
        checked={edits}
        onChange={(on) => patch({ allowAnswerEdits: on })}
        disabled={disabled}
        testId="hitl-review-allow-edits"
      />
      {/* A refused length stays on screen after the switch is turned off: it still blocks the save. */}
      {(edits || problems["review.maxEditChars"]) && (
        <div className="space-y-3 ps-5">
          <CheckField
            label={t("agentDetail.oversight.screenEdits", "Check corrected answers with the agent's output guardrails")}
            hint={t(
              "agentDetail.oversight.screenEditsHint",
              "A blocked correction is refused and the conversation waits again with the original draft. Switched off, the text goes out as written.",
            )}
            checked={review.screenEdits !== "NONE"}
            onChange={(on) => patch({ screenEdits: on ? "OUTPUT_GUARDRAILS" : "NONE" })}
            disabled={disabled}
            testId="hitl-review-screen-edits"
          />
          <div className="max-w-60">
            <NumberField
              label={t("agentDetail.oversight.maxEditChars", "Longest corrected answer (characters)")}
              value={review.maxEditChars}
              onChange={(n) => patch({ maxEditChars: n })}
              placeholder={String(REVIEW_LIMITS.defaultMaxEditChars)}
              min={1}
              max={REVIEW_LIMITS.maxEditChars}
              disabled={disabled}
              error={problemText(t, problems["review.maxEditChars"])}
              testId="hitl-review-max-chars"
            />
          </div>
        </div>
      )}

      <div className="space-y-2">
        <label htmlFor={`${id}-reasons`} className="block text-xs font-medium text-foreground">
          {t("agentDetail.oversight.reasons", "Reasons for rejecting or correcting")}
        </label>
        <select
          id={`${id}-reasons`}
          className={settingsFieldClass}
          value={codes ? "own" : "standard"}
          // The own list starts from the standard one: it replaces it, and an empty one is refused.
          onChange={(e) => patch({ reasonCodes: e.target.value === "own" ? (lastCodes.current ?? { ...BUILT_IN_REASON_CODES }) : null })}
          disabled={disabled}
          data-testid="hitl-review-reasons"
        >
          <option value="standard">{t("agentDetail.oversight.reasonsStandard", "Standard reasons")}</option>
          <option value="own">{t("agentDetail.oversight.reasonsOwn", "This agent's own reasons")}</option>
        </select>
        {codes && (
          <div className="space-y-2">
            <SettingsHint>
              {t(
                "agentDetail.oversight.reasonsHint",
                "Reviewers see the description; reports use the code. Keep FALSE_CLAIM for untrue statements, because analytics rely on it.",
              )}
            </SettingsHint>
            <ul className="space-y-2">
              {Object.entries(codes).map(([code, label]) => {
                const error = problemText(t, problems[`review.reasonCodes.${code}`]);
                return (
                  <li key={code}>
                    <div className="flex flex-wrap items-center gap-2">
                      <code dir="ltr" className="basis-36 break-all rounded bg-muted px-1.5 py-1 text-xs">
                        {code}
                      </code>
                      <input
                        className={`${settingsFieldClass} !w-auto min-w-32 flex-1`}
                        value={label ?? ""}
                        onChange={(e) => patch({ reasonCodes: { ...codes, [code]: e.target.value } })}
                        disabled={disabled}
                        aria-label={t("agentDetail.oversight.reasonLabel", "Description of {{code}}", { code })}
                        aria-invalid={!!error}
                        aria-describedby={error ? `${id}-code-${code}` : undefined}
                        data-testid={`hitl-review-reason-${code}`}
                      />
                      {!disabled && (
                        <RemoveButton
                          item={code}
                          onClick={() => patch({ reasonCodes: Object.fromEntries(Object.entries(codes).filter(([c]) => c !== code)) })}
                          testId={`hitl-review-reason-remove-${code}`}
                        />
                      )}
                    </div>
                    {error && (
                      <SettingsError id={`${id}-code-${code}`} testId={`hitl-review-reason-error-${code}`}>
                        {error}
                      </SettingsError>
                    )}
                  </li>
                );
              })}
            </ul>
            {codesError && <SettingsError testId="hitl-review-reasons-error">{codesError}</SettingsError>}
            {!disabled && (
              <AddBox
                label={t("agentDetail.oversight.reasonAdd", "Add a reason code")}
                placeholder={t("agentDetail.oversight.reasonPlaceholder", "e.g. WRONG_RECIPIENT")}
                normalize={(s) => s.toUpperCase().replace(/[\s-]+/g, "_")}
                onAdd={(code) => {
                  if (!Object.keys(codes).includes(code)) patch({ reasonCodes: { ...codes, [code]: "" } });
                }}
                testId="hitl-review-reason"
              />
            )}
          </div>
        )}
      </div>

      <AdvancedSettings
        label={t("agentDetail.oversight.reviewAdvanced", "Name for reports")}
        defaultOpen={!!review.approvalCategory}
        forceOpen={!!categoryError}
        testId="hitl-review-advanced"
      >
        <label htmlFor={`${id}-category`} className="block text-[10px] text-muted-foreground">
          {t("agentDetail.oversight.approvalCategory", "Category that decisions about this agent's answers are counted under")}
        </label>
        <input
          id={`${id}-category`}
          dir="ltr"
          className={`${settingsFieldClass} font-mono`}
          value={review.approvalCategory ?? ""}
          onChange={(e) => patch({ approvalCategory: e.target.value.trim() || null })}
          placeholder={t("agentDetail.oversight.approvalCategoryPlaceholder", "e.g. github.reply. Empty: one category per agent")}
          disabled={disabled}
          aria-invalid={!!categoryError}
          aria-describedby={categoryError ? `${id}-category-error` : undefined}
          data-testid="hitl-review-category"
        />
        {categoryError && (
          <SettingsError id={`${id}-category-error`} testId="hitl-review-category-error">
            {categoryError}
          </SettingsError>
        )}
      </AdvancedSettings>
    </SettingsGroup>
  );
}

/** `hitlConfig.oversight` — spot checks and earned autonomy, reviewed on the Oversight page. */
export function OversightFields({
  hitl,
  onChange,
  problems,
  disabled,
}: {
  hitl: AgentHitlConfig;
  onChange: (next: OversightConfig) => void;
  problems: HitlFieldProblems;
  disabled?: boolean;
}) {
  const { t } = useTranslation();
  const oversight = hitl.oversight ?? {};
  const audit = oversight.sampledAudit;
  const policy = oversight.autonomyPolicy;
  // Switching off and on again must not lose the rules.
  const last = useRef({ audit, policy });
  if (audit) last.current.audit = audit;
  if (policy) last.current.policy = policy;
  return (
    <>
      <SettingsGroup
        title={t("agentDetail.oversight.auditTitle", "Spot checks")}
        hint={t(
          "agentDetail.oversight.auditDesc",
          "Copies a share of the tool calls that ran without asking to the Oversight page, where a person looks at them afterwards. Secrets are removed first.",
        )}
        testId="hitl-audit-fields"
      >
        <CheckField
          label={t("agentDetail.oversight.auditEnable", "Spot-check this agent's tool calls")}
          checked={!!audit}
          onChange={(on) => onChange({ ...oversight, sampledAudit: on ? (last.current.audit ?? { rules: [{ match: "*", rate: 0.05 }] }) : null })}
          disabled={disabled}
          testId="hitl-audit-enabled"
        />
        {audit && <SampledAuditFields value={audit} onChange={(next) => onChange({ ...oversight, sampledAudit: next })} problems={problems} disabled={disabled} />}
      </SettingsGroup>

      <SettingsGroup
        title={t("agentDetail.oversight.policyTitle", "Earned autonomy")}
        hint={t(
          "agentDetail.oversight.policyDesc",
          "When people keep approving the same kind of tool call unchanged, the Oversight page recommends to stop asking. A person decides. If a spot check then finds a problem, approval is required again automatically.",
        )}
        testId="hitl-autonomy-fields"
      >
        <CheckField
          label={t("agentDetail.oversight.policyEnable", "Recommend which tool calls no longer need approval")}
          checked={!!policy}
          onChange={(on) => onChange({ ...oversight, autonomyPolicy: on ? (last.current.policy ?? { categories: {} }) : null })}
          disabled={disabled}
          testId="hitl-autonomy-enabled"
        />
        {policy && (
          <AutonomyFields
            value={policy}
            hitl={hitl}
            onChange={(next) => onChange({ ...oversight, autonomyPolicy: next })}
            problems={problems}
            disabled={disabled}
          />
        )}
      </SettingsGroup>
    </>
  );
}

function SampledAuditFields({
  value,
  onChange,
  problems,
  disabled,
}: {
  value: SampledAuditConfig;
  onChange: (next: SampledAuditConfig) => void;
  problems: HitlFieldProblems;
  disabled?: boolean;
}) {
  const { t } = useTranslation();
  const id = useId();
  const rules = value.rules ?? [];
  const setRule = (i: number, next: Partial<SampledAuditRule>) => onChange({ ...value, rules: rules.map((r, j) => (j === i ? { ...r, ...next } : r)) });
  const tooMany = problemText(t, problems["audit.rules"]);
  return (
    <div className="space-y-3 ps-5">
      <SettingsHint>
        {t(
          "agentDetail.oversight.rulesHint",
          "Patterns work as in the approval list above: * stands for anything. If several match, the most specific one counts. Calls that needed approval are not sampled.",
        )}
      </SettingsHint>
      {rules.length === 0 && (
        <p className="text-[10px] text-warn-700 dark:text-warn-400" data-testid="hitl-audit-no-rules">
          {t("agentDetail.oversight.rulesEmpty", "Without a rule nothing is checked.")}
        </p>
      )}
      <ul className="space-y-3">
        {rules.map((rule, i) => {
          const path = `audit.rules.${i}`;
          const matchError = problemText(t, problems[`${path}.match`]);
          const categoryError = problemText(t, problems[`${path}.category`]);
          return (
            <li key={i} className="rounded-md border border-border p-2" data-testid={`hitl-audit-rule-${i}`}>
              <div className="flex items-start gap-2">
                <div className="grid min-w-0 flex-1 grid-cols-1 gap-2 sm:grid-cols-[2fr_1fr_2fr]">
                  <div className="min-w-0">
                    <label htmlFor={`${id}-match-${i}`} className="mb-0.5 block text-[10px] text-muted-foreground">
                      {t("agentDetail.oversight.ruleMatch", "Tool calls (pattern)")}
                    </label>
                    <input
                      id={`${id}-match-${i}`}
                      dir="ltr"
                      className={`${settingsFieldClass} font-mono`}
                      value={rule.match ?? ""}
                      onChange={(e) => setRule(i, { match: e.target.value.trim() })}
                      placeholder="http.get:/crm/*"
                      disabled={disabled}
                      aria-invalid={!!matchError}
                      aria-describedby={matchError ? `${id}-match-${i}-error` : undefined}
                      data-testid={`hitl-audit-match-${i}`}
                    />
                    {matchError && (
                      <SettingsError id={`${id}-match-${i}-error`} testId={`hitl-audit-match-error-${i}`}>
                        {matchError}
                      </SettingsError>
                    )}
                  </div>
                  <NumberField
                    label={t("agentDetail.oversight.ruleRate", "Share checked (%)")}
                    value={rule.rate}
                    // A rate is required: an emptied box is flagged, not defaulted.
                    onChange={(rate) => setRule(i, { rate: rate ?? null })}
                    percent
                    min={0}
                    max={100}
                    step="any"
                    disabled={disabled}
                    error={problemText(t, problems[`${path}.rate`])}
                    testId={`hitl-audit-rate-${i}`}
                  />
                  <div className="min-w-0">
                    <label htmlFor={`${id}-cat-${i}`} className="mb-0.5 block text-[10px] text-muted-foreground">
                      {t("agentDetail.oversight.ruleCategory", "Category (optional)")}
                    </label>
                    <input
                      id={`${id}-cat-${i}`}
                      dir="ltr"
                      className={`${settingsFieldClass} font-mono`}
                      value={rule.category ?? ""}
                      onChange={(e) => setRule(i, { category: e.target.value.trim() || null })}
                      placeholder={`tool:${rule.match ?? ""}`}
                      disabled={disabled}
                      aria-invalid={!!categoryError}
                      aria-describedby={categoryError ? `${id}-cat-${i}-error` : undefined}
                      data-testid={`hitl-audit-category-${i}`}
                    />
                    {categoryError && (
                      <SettingsError id={`${id}-cat-${i}-error`} testId={`hitl-audit-category-error-${i}`}>
                        {categoryError}
                      </SettingsError>
                    )}
                  </div>
                </div>
                {!disabled && (
                  <RemoveButton
                    item={rule.match || t("agentDetail.oversight.ruleUnnamed", "rule {{number}}", { number: i + 1 })}
                    onClick={() => onChange({ ...value, rules: rules.filter((_, j) => j !== i) })}
                    testId={`hitl-audit-remove-${i}`}
                  />
                )}
              </div>
            </li>
          );
        })}
      </ul>
      {tooMany && <SettingsError testId="hitl-audit-too-many">{tooMany}</SettingsError>}
      {!disabled && (
        <Button
          type="button"
          size="sm"
          variant="outline"
          onClick={() => onChange({ ...value, rules: [...rules, { match: "", rate: 0.05 }] })}
          data-testid="hitl-audit-add-rule"
        >
          <Plus className="h-3.5 w-3.5" aria-hidden="true" />
          {t("agentDetail.oversight.addRule", "Add a rule")}
        </Button>
      )}
      <CheckField
        label={t("agentDetail.oversight.includeResult", "Also keep what the tool returned")}
        hint={t("agentDetail.oversight.includeResultHint", "Up to 4 KB, with secrets removed. The result can contain personal data.")}
        checked={value.includeResult === true}
        onChange={(includeResult) => onChange({ ...value, includeResult })}
        disabled={disabled}
        testId="hitl-audit-include-result"
      />
      <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
        <DurationField
          label={t("agentDetail.oversight.reviewWithin", "Time to review a sample before it expires")}
          value={value.reviewWithin}
          onChange={(reviewWithin) => onChange({ ...value, reviewWithin })}
          placeholder={OVERSIGHT_DEFAULTS.reviewWithin}
          disabled={disabled}
          error={problemText(t, problems["audit.reviewWithin"])}
          testId="hitl-audit-review-within"
        />
        <NumberField
          label={t("agentDetail.oversight.maxSamples", "Most samples per category and day")}
          value={value.maxSamplesPerCategoryPerDay}
          onChange={(n) => onChange({ ...value, maxSamplesPerCategoryPerDay: n })}
          placeholder={String(OVERSIGHT_DEFAULTS.maxSamplesPerCategoryPerDay)}
          min={1}
          max={OVERSIGHT_CONFIG_LIMITS.maxSamplesPerDay}
          disabled={disabled}
          error={problemText(t, problems["audit.maxSamplesPerCategoryPerDay"])}
          testId="hitl-audit-max-samples"
        />
      </div>
    </div>
  );
}

function AutonomyFields({
  value,
  hitl,
  onChange,
  problems,
  disabled,
}: {
  value: AutonomyPolicyConfig;
  hitl: AgentHitlConfig;
  onChange: (next: AutonomyPolicyConfig) => void;
  problems: HitlFieldProblems;
  disabled?: boolean;
}) {
  const { t } = useTranslation();
  const categories = value.categories ?? {};
  const names = Object.keys(categories);
  const suggestions = gatedToolCategories(hitl).filter((c) => !names.includes(c));
  const reasonCodes = effectiveReasonCodes(hitl.review);
  const tooMany = problemText(t, problems["policy.categories"]);
  const add = (name: string) => {
    if (!names.includes(name)) onChange({ ...value, categories: { ...categories, [name]: {} } });
  };
  return (
    <div className="space-y-3 ps-5">
      <div className="space-y-2">
        <span className="block text-xs font-medium text-foreground">{t("agentDetail.oversight.categories", "Categories to watch")}</span>
        <SettingsHint>
          {t(
            "agentDetail.oversight.categoriesHint",
            "Only the categories listed here can earn autonomy. For a tool call the category is tool: followed by the approval pattern that stopped it.",
          )}
        </SettingsHint>
        {names.length === 0 && (
          <p className="text-[10px] text-warn-700 dark:text-warn-400" data-testid="hitl-autonomy-empty">
            {t("agentDetail.oversight.categoriesEmpty", "Without a category nothing is recommended.")}
          </p>
        )}
        <ul className="space-y-2">
          {names.map((name) => {
            const path = `policy.categories.${name}`;
            const nameError = problemText(t, problems[path]);
            const own = categories[name] ?? {};
            return (
              <li key={name} className="flex items-start gap-2" data-testid={`hitl-autonomy-category-${name}`}>
                <div className="min-w-0 flex-1 space-y-1">
                  <AdvancedSettings
                    label={name}
                    labelLtr
                    note={
                      Object.values(own).some((v) => v != null)
                        ? t("agentDetail.oversight.ownRules", "own conditions")
                        : t("agentDetail.oversight.sharedRules", "shared conditions")
                    }
                    forceOpen={hasProblem(problems, `${path}.`)}
                    testId={`hitl-autonomy-settings-${name}`}
                  >
                    <SettingsHint>{t("agentDetail.oversight.ownRulesHint", "An empty field follows the shared conditions below.")}</SettingsHint>
                    <PolicyFields
                      policy={own}
                      base={value.defaults ?? {}}
                      inherits
                      onChange={(next) => onChange({ ...value, categories: { ...categories, [name]: next } })}
                      path={path}
                      problems={problems}
                      reasonCodes={reasonCodes}
                      disabled={disabled}
                      testId={`hitl-autonomy-${name}`}
                    />
                  </AdvancedSettings>
                  {nameError && <SettingsError testId={`hitl-autonomy-category-error-${name}`}>{nameError}</SettingsError>}
                </div>
                {!disabled && (
                  <RemoveButton
                    item={name}
                    onClick={() => onChange({ ...value, categories: Object.fromEntries(Object.entries(categories).filter(([c]) => c !== name)) })}
                    testId={`hitl-autonomy-remove-${name}`}
                  />
                )}
              </li>
            );
          })}
        </ul>
        {tooMany && <SettingsError testId="hitl-autonomy-too-many">{tooMany}</SettingsError>}
        {!disabled && suggestions.length > 0 && (
          <div className="space-y-1.5 rounded-md bg-muted/50 p-2" data-testid="hitl-autonomy-suggested">
            <p className="text-[10px] font-medium text-foreground">{t("agentDetail.oversight.suggested", "Tool calls of this agent that need approval today")}</p>
            <ul className="flex flex-wrap gap-1.5">
              {suggestions.map((c) => (
                <li key={c} className="min-w-0">
                  <button
                    type="button"
                    onClick={() => add(c)}
                    className="inline-flex max-w-full items-center gap-1 rounded-md border border-input bg-background px-2 py-1 text-[11px] text-foreground hover:bg-secondary focus:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                    data-testid={`hitl-autonomy-suggest-${c}`}
                  >
                    <Plus className="h-3 w-3 shrink-0" aria-hidden="true" />
                    <code dir="ltr" className="break-all">
                      {c}
                    </code>
                  </button>
                </li>
              ))}
            </ul>
          </div>
        )}
        {!disabled && (
          <AddBox
            label={t("agentDetail.oversight.categoryAdd", "Add a category")}
            placeholder={t("agentDetail.oversight.categoryPlaceholder", "e.g. tool:http.post:/crm/notes")}
            onAdd={add}
            testId="hitl-autonomy-category"
          />
        )}
      </div>

      <AdvancedSettings
        label={t("agentDetail.oversight.shared", "Shared conditions")}
        defaultOpen
        forceOpen={hasProblem(problems, "policy.defaults.")}
        testId="hitl-autonomy-defaults"
      >
        <PolicyFields
          policy={value.defaults ?? {}}
          base={{}}
          onChange={(defaults) => onChange({ ...value, defaults })}
          path="policy.defaults"
          problems={problems}
          reasonCodes={reasonCodes}
          disabled={disabled}
          testId="hitl-autonomy-defaults"
        />
      </AdvancedSettings>
    </div>
  );
}

const percentText = (share: number) => String(Number((share * 100).toPrecision(12)));

/** The conditions of one category, or the shared ones; an empty field shows what applies instead. */
function PolicyFields({
  policy,
  base,
  inherits = false,
  onChange,
  path,
  problems,
  reasonCodes,
  disabled,
  testId,
}: {
  policy: AutonomyCategoryPolicy;
  /** Where an empty field looks first (`{}` for the shared conditions). */
  base: AutonomyCategoryPolicy;
  /** Whether the two lists can follow `base`, which is not the same as being empty. */
  inherits?: boolean;
  onChange: (next: AutonomyCategoryPolicy) => void;
  path: string;
  problems: HitlFieldProblems;
  reasonCodes: Record<string, string>;
  disabled?: boolean;
  testId: string;
}) {
  const { t } = useTranslation();
  const D = OVERSIGHT_DEFAULTS;
  const L = OVERSIGHT_CONFIG_LIMITS;
  const patch = (next: Partial<AutonomyCategoryPolicy>) => onChange({ ...policy, ...next });
  const error = (field: keyof AutonomyCategoryPolicy) => problemText(t, problems[`${path}.${field}`]);

  const baseReasons = base.demoteOnReasonCodes ?? [];
  const baseChannels = base.evidenceChannels ?? [...D.evidenceChannels];
  const reasons = policy.demoteOnReasonCodes;
  // The backend accepts the names in any case.
  const channels = policy.evidenceChannels?.map((c) => c.trim().toUpperCase());
  const reasonOptions = [
    ...Object.entries(reasonCodes).map(([value, label]) => ({ value, label: label || value })),
    // A code the vocabulary lost is listed, so it can be cleared.
    ...(reasons ?? []).filter((c) => !Object.keys(reasonCodes).includes(c)).map((value) => ({ value, label: value })),
  ];
  const channelLabel: Record<string, string> = {
    MANAGER: t("agentDetail.oversight.channelManager", "Manager"),
    REST: t("agentDetail.oversight.channelRest", "REST API"),
    SLACK: t("agentDetail.oversight.channelSlack", "Slack"),
    MCP: t("agentDetail.oversight.channelMcp", "MCP clients"),
  };

  return (
    <div className="space-y-3">
      <div className="grid grid-cols-1 gap-3 sm:grid-cols-3">
        <NumberField
          label={t("agentDetail.oversight.promoteAfter", "Decisions needed")}
          value={policy.promoteAfter}
          onChange={(promoteAfter) => patch({ promoteAfter })}
          placeholder={String(base.promoteAfter ?? D.promoteAfter)}
          min={L.minPromoteAfter}
          max={L.maxPromoteAfter}
          disabled={disabled}
          error={error("promoteAfter")}
          testId={`${testId}-promote-after`}
        />
        <NumberField
          label={t("agentDetail.oversight.minUnedited", "Approved unchanged, at least (%)")}
          value={policy.minUneditedRate}
          onChange={(minUneditedRate) => patch({ minUneditedRate })}
          percent
          placeholder={percentText(base.minUneditedRate ?? D.minUneditedRate)}
          min={0}
          max={100}
          step="any"
          disabled={disabled}
          error={error("minUneditedRate")}
          testId={`${testId}-min-unedited`}
        />
        <DurationField
          label={t("agentDetail.oversight.window", "Counting the last")}
          value={policy.window}
          onChange={(window) => patch({ window })}
          placeholder={base.window ?? D.window}
          disabled={disabled}
          error={error("window")}
          testId={`${testId}-window`}
        />
        <NumberField
          label={t("agentDetail.oversight.promotedRate", "Spot-check afterwards (%)")}
          value={policy.promotedSampleRate}
          onChange={(promotedSampleRate) => patch({ promotedSampleRate })}
          percent
          placeholder={percentText(base.promotedSampleRate ?? D.promotedSampleRate)}
          min={L.minPromotedRate * 100}
          max={100}
          step="any"
          disabled={disabled}
          error={error("promotedSampleRate")}
          testId={`${testId}-promoted-rate`}
        />
        <NumberField
          label={t("agentDetail.oversight.demoteFlagged", "Ask again after flagged samples (0 = never)")}
          value={policy.demoteOnFlaggedSamples}
          onChange={(demoteOnFlaggedSamples) => patch({ demoteOnFlaggedSamples })}
          placeholder={String(base.demoteOnFlaggedSamples ?? D.demoteOnFlaggedSamples)}
          min={0}
          max={L.maxFlagged}
          disabled={disabled}
          error={error("demoteOnFlaggedSamples")}
          testId={`${testId}-demote-flagged`}
        />
        <DurationField
          label={t("agentDetail.oversight.cooldown", "Then wait before counting again")}
          value={policy.cooldownAfterDemotion}
          onChange={(cooldownAfterDemotion) => patch({ cooldownAfterDemotion })}
          placeholder={base.cooldownAfterDemotion ?? D.cooldownAfterDemotion}
          disabled={disabled}
          error={error("cooldownAfterDemotion")}
          testId={`${testId}-cooldown`}
        />
      </div>

      {inherits && (
        <CheckField
          label={t("agentDetail.oversight.sameReasons", "Same serious reasons as the shared conditions")}
          checked={reasons == null}
          onChange={(same) => patch({ demoteOnReasonCodes: same ? null : [...baseReasons] })}
          disabled={disabled}
          testId={`${testId}-same-reasons`}
        />
      )}
      {(!inherits || reasons != null) && (
        <CheckList
          legend={t("agentDetail.oversight.seriousReasons", "Serious reasons")}
          hint={t(
            "agentDetail.oversight.seriousReasonsHint",
            "One rejection for such a reason starts the count again; one flagged sample brings the approval back at once.",
          )}
          options={reasonOptions}
          selected={reasons ?? []}
          onChange={(demoteOnReasonCodes) => patch({ demoteOnReasonCodes })}
          disabled={disabled}
          error={error("demoteOnReasonCodes")}
          testId={`${testId}-reasons`}
        />
      )}
      {inherits && (
        <CheckField
          label={t("agentDetail.oversight.sameChannels", "Count decisions from the same places as the shared conditions")}
          checked={channels == null}
          onChange={(same) => patch({ evidenceChannels: same ? null : [...baseChannels] })}
          disabled={disabled}
          testId={`${testId}-same-channels`}
        />
      )}
      {(!inherits || channels != null) && (
        <CheckList
          legend={t("agentDetail.oversight.channels", "Count decisions made in")}
          hint={t("agentDetail.oversight.channelsHint", "MCP clients are often models, so they do not count unless you add them. Timeouts never count.")}
          options={EVIDENCE_CHANNELS.map((c) => ({ value: c, label: channelLabel[c]! }))}
          selected={channels ?? [...D.evidenceChannels]}
          onChange={(evidenceChannels) => patch({ evidenceChannels })}
          disabled={disabled}
          error={error("evidenceChannels")}
          testId={`${testId}-channels`}
        />
      )}
    </div>
  );
}
