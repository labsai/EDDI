import { useTranslation } from "react-i18next";
import { NumberInput } from "@eddi/app-kit/components/editors/number-input";
import { ScrollText, RotateCcw } from "lucide-react";
import { EditorSection } from "@eddi/app-kit/components/editors/editor-section";
import { ContentEditor } from "@eddi/app-kit/components/editors/content-editor";
import { ProviderSelect } from "@eddi/app-kit/components/shared/provider-select";
import { offeredWithoutBaseUrl } from "@eddi/app-kit/lib/model-suggestions";
import type { TaskSectionProps } from "./task-section-props";

/** Token-aware context window: how much history is packed into a request. */
export function TaskTokenWindowSection({ task, onChange, readOnly }: TaskSectionProps) {
  const { t } = useTranslation();

  return (
      <EditorSection
        label={t("llmEditor.tokenWindow", "History size (token window)")}
        toggleTestId="llm-section-tokenWindow-toggle"
        icon={ScrollText}
        accent="text-cyan-500"
        defaultOpen={task.maxContextTokens != null && task.maxContextTokens > 0}
      >
        <div className="space-y-3" data-testid="token-window-section">
          <p className="text-[10px] text-muted-foreground leading-relaxed">
            {t("llmEditor.tokenWindowDesc", "Replace step-count-based history with token-aware packing. When maxContextTokens is set (> 0), the engine fits as many recent turns as possible within the budget, optionally anchoring the opening turns.")}
          </p>
          <div className="grid grid-cols-2 gap-3">
            <div>
              <label className="mb-0.5 block text-[10px] text-muted-foreground">
                {t("llmEditor.maxContextTokens", "Max Context Tokens")}
              </label>
              <NumberInput placeholder="-1" integer
                value={task.maxContextTokens}
                onChange={(v) =>
                  onChange({
                    ...task,
                    maxContextTokens: v,
                  })
                }
                readOnly={readOnly}
                className="h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                data-testid="max-context-tokens"
              />
              <p className="mt-0.5 text-[10px] text-muted-foreground">
                {t("llmEditor.maxContextTokensHint", "-1 = use step count instead")}
              </p>
            </div>
            <div>
              <label className="mb-0.5 block text-[10px] text-muted-foreground">
                {t("llmEditor.anchorFirstSteps", "Anchor First Steps")}
              </label>
              <NumberInput placeholder="2" integer
                value={task.anchorFirstSteps}
                onChange={(v) =>
                  onChange({
                    ...task,
                    anchorFirstSteps: v,
                  })
                }
                readOnly={readOnly}
                className="h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                data-testid="anchor-first-steps"
              />
              <p className="mt-0.5 text-[10px] text-muted-foreground">
                {t("llmEditor.anchorFirstStepsHint", "Opening turns always retained (0 = none)")}
              </p>
            </div>
          </div>
        </div>
      </EditorSection>
  );
}

/** Rolling summary of older turns. */
export function TaskSummarySection({ task, onChange, readOnly }: TaskSectionProps) {
  const { t } = useTranslation();

  return (
      <EditorSection
        label={t("llmEditor.conversationMemory", "Summarize older turns")}
        toggleTestId="llm-section-summary-toggle"
        icon={ScrollText}
        accent="text-teal-500"
        defaultOpen={!!(task.conversationSummary?.enabled)}
      >
        <div className="space-y-3" data-testid="conversation-memory-section">
          <p className="text-[10px] text-muted-foreground leading-relaxed">
            {t("llmEditor.conversationMemoryDesc", "Older turns are incrementally compressed into a rolling summary. The LLM sees: [system prompt + summary] + [recent N turns verbatim]. A built-in conversationRecall tool allows the agent to drill back into summarized turns on demand.")}
          </p>

          <label className="inline-flex items-center gap-2 text-xs font-medium text-foreground">
            <input
              type="checkbox"
              checked={task.conversationSummary?.enabled ?? false}
              onChange={(e) =>
                onChange({
                  ...task,
                  conversationSummary: {
                    ...task.conversationSummary,
                    enabled: e.target.checked,
                    llmProvider: task.conversationSummary?.llmProvider ?? "anthropic",
                    llmModel: task.conversationSummary?.llmModel ?? "claude-sonnet-5-5",
                    maxSummaryTokens: task.conversationSummary?.maxSummaryTokens ?? 800,
                    recentWindowSteps: task.conversationSummary?.recentWindowSteps ?? 5,
                    maxRecallTurns: task.conversationSummary?.maxRecallTurns ?? 20,
                  },
                })
              }
              disabled={readOnly}
              className="h-3.5 w-3.5 rounded border-input accent-primary"
              data-testid="summary-enable"
            />
            <ScrollText className="h-3.5 w-3.5 text-teal-500" />
            {t("llmEditor.enableSummary", "Enable Rolling Summary")}
          </label>

          {task.conversationSummary?.enabled && (
            <div className="space-y-3 rounded-lg border border-teal-500/20 bg-teal-500/5 p-3">
              {/* Provider + Model */}
              <div className="grid grid-cols-2 gap-3">
                <div>
                  <label className="mb-1 block text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
                    {t("llmEditor.summaryProvider", "Summary Provider")}
                  </label>
                  <ProviderSelect
                    value={task.conversationSummary.llmProvider ?? "anthropic"}
                    onChange={(llmProvider) =>
                      onChange({
                        ...task,
                        conversationSummary: { ...task.conversationSummary!, llmProvider },
                      })
                    }
                    disabled={readOnly}
                    className="h-8 w-full rounded-md border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60"
                    testId="summary-provider-select"
                    // A self-hosted endpoint works here only by inheriting the task's own
                    // baseUrl and key, i.e. when the task is openai-compatible too.
                    include={(id) => offeredWithoutBaseUrl(id, task.type, task.conversationSummary?.llmProvider)}
                  />
                  <p className="mt-0.5 text-[10px] text-muted-foreground">
                    {t("llmEditor.summaryProviderHint", "Use a cheap/fast model for summarization")}
                  </p>
                </div>
                <div>
                  <label className="mb-1 block text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
                    {t("llmEditor.summaryModel", "Summary Model")}
                  </label>
                  <input
                    type="text"
                    value={task.conversationSummary.llmModel ?? ""}
                    onChange={(e) =>
                      onChange({
                        ...task,
                        conversationSummary: { ...task.conversationSummary!, llmModel: e.target.value },
                      })
                    }
                    readOnly={readOnly}
                    placeholder="claude-sonnet-5-5"
                    className="h-8 w-full rounded-md border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                  />
                </div>
              </div>

              {/* Window + Recall + Tokens */}
              <div className="grid grid-cols-1 gap-3 sm:grid-cols-3 *:min-w-0">
                <div>
                  <label className="mb-0.5 block text-[10px] text-muted-foreground">
                    {t("llmEditor.recentWindow", "Recent Window (steps)")}
                  </label>
                  <NumberInput placeholder="5" integer
                    value={task.conversationSummary.recentWindowSteps}
                    onChange={(v) =>
                      onChange({
                        ...task,
                        conversationSummary: {
                          ...task.conversationSummary!,
                          recentWindowSteps: v,
                        },
                      })
                    }
                    readOnly={readOnly}
                    className="h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                  />
                  <p className="mt-0.5 text-[10px] text-muted-foreground">
                    {t("llmEditor.recentWindowHint", "Turns kept verbatim")}
                  </p>
                </div>
                <div>
                  <label className="mb-0.5 block text-[10px] text-muted-foreground">
                    {t("llmEditor.maxRecallTurns", "Max Recall Turns")}
                  </label>
                  <NumberInput placeholder="20" integer
                    value={task.conversationSummary.maxRecallTurns}
                    onChange={(v) =>
                      onChange({
                        ...task,
                        conversationSummary: {
                          ...task.conversationSummary!,
                          maxRecallTurns: v,
                        },
                      })
                    }
                    readOnly={readOnly}
                    className="h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                  />
                  <p className="mt-0.5 text-[10px] text-muted-foreground">
                    {t("llmEditor.maxRecallHint", "Per recall invocation")}
                  </p>
                </div>
                <div>
                  <label className="mb-0.5 block text-[10px] text-muted-foreground">
                    {t("llmEditor.maxSummaryTokens", "Max Summary Tokens")}
                  </label>
                  <NumberInput placeholder="800" integer
                    value={task.conversationSummary.maxSummaryTokens}
                    onChange={(v) =>
                      onChange({
                        ...task,
                        conversationSummary: {
                          ...task.conversationSummary!,
                          maxSummaryTokens: v,
                        },
                      })
                    }
                    readOnly={readOnly}
                    className="h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                  />
                </div>
              </div>

              {/* Options */}
              <label className="inline-flex items-center gap-2 text-xs text-foreground">
                <input
                  type="checkbox"
                  checked={task.conversationSummary.excludePropertiesFromSummary ?? true}
                  onChange={(e) =>
                    onChange({
                      ...task,
                      conversationSummary: {
                        ...task.conversationSummary!,
                        excludePropertiesFromSummary: e.target.checked,
                      },
                    })
                  }
                  disabled={readOnly}
                  className="h-3.5 w-3.5 rounded border-input accent-primary"
                />
                {t("llmEditor.excludeProps", "Exclude properties from summary")}
              </label>
              <p className="text-[10px] text-muted-foreground ps-5 -mt-2">
                {t("llmEditor.excludePropsDesc", "Skip facts already captured as persistent properties — focus on reasoning and implicit context")}
              </p>

              {/* Custom summarization prompt */}
              <div>
                <label className="mb-1 block text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
                  {t("llmEditor.summarizationPrompt", "Custom Summarization Prompt (optional)")}
                </label>
                <ContentEditor
                  value={task.conversationSummary.summarizationPrompt ?? ""}
                  onChange={(v) =>
                    onChange({
                      ...task,
                      conversationSummary: {
                        ...task.conversationSummary!,
                        summarizationPrompt: v || undefined,
                      },
                    })
                  }
                  readOnly={readOnly}
                  language="prompt"
                  label={t("llmEditor.summarizationPrompt", "Custom Summarization Prompt")}
                  placeholder={t("llmEditor.summarizationPromptPlaceholder", "Leave empty to use the default structured prompt that preserves goals, decisions, reasoning, and tone.")}
                  testId="summarization-prompt"
                />
              </div>
            </div>
          )}
        </div>
      </EditorSection>
  );
}

/** Retries of failed model calls. */
export function TaskRetrySection({ task, onChange, readOnly }: TaskSectionProps) {
  const { t } = useTranslation();

  return (
      <EditorSection
        label={t("llmEditor.retryConfig", "Retries")}
        toggleTestId="llm-section-retry-toggle"
        icon={RotateCcw}
        accent="text-orange-500"
        defaultOpen={false}
      >
        <div className="space-y-2" data-testid="retry-section">
          <p className="text-[10px] text-muted-foreground">
            {t("llmEditor.retryDesc", "Configure automatic retries for failed LLM API calls with exponential backoff.")}
          </p>
          <div className="grid grid-cols-2 gap-3">
            <div>
              <label className="mb-0.5 block text-[10px] text-muted-foreground">
                <RotateCcw className="inline h-3 w-3 me-1" />
                {t("llmEditor.retryMaxAttempts", "Max Attempts")}
              </label>
              <NumberInput placeholder="3" integer
                value={task.retry?.maxAttempts}
                onChange={(v) =>
                  onChange({ ...task, retry: { ...task.retry, maxAttempts: v } })
                }
                readOnly={readOnly}
                className="h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
              />
            </div>
            <div>
              <label className="mb-0.5 block text-[10px] text-muted-foreground">
                {t("llmEditor.retryDelay", "Initial Delay (ms)")}
              </label>
              <NumberInput placeholder="1000" integer
                value={task.retry?.backoffDelayMs}
                onChange={(v) =>
                  onChange({ ...task, retry: { ...task.retry, backoffDelayMs: v } })
                }
                readOnly={readOnly}
                className="h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
              />
            </div>
            <div>
              <label className="mb-0.5 block text-[10px] text-muted-foreground">
                {t("llmEditor.retryMultiplier", "Backoff Multiplier")}
              </label>
              <NumberInput placeholder="2.0"
                step="0.1"
                value={task.retry?.backoffMultiplier}
                onChange={(v) =>
                  onChange({ ...task, retry: { ...task.retry, backoffMultiplier: v } })
                }
                readOnly={readOnly}
                className="h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
              />
            </div>
            <div>
              <label className="mb-0.5 block text-[10px] text-muted-foreground">
                {t("llmEditor.retryMaxDelay", "Max Delay (ms)")}
              </label>
              <NumberInput placeholder="10000" integer
                value={task.retry?.maxBackoffDelayMs}
                onChange={(v) =>
                  onChange({ ...task, retry: { ...task.retry, maxBackoffDelayMs: v } })
                }
                readOnly={readOnly}
                className="h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
              />
            </div>
          </div>
        </div>
      </EditorSection>
  );
}
