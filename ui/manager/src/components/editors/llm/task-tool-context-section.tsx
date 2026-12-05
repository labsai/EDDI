import { useId, useState } from "react";
import { useTranslation } from "react-i18next";
import { History } from "lucide-react";
import { NumberInput } from "@eddi/app-kit/components/editors/number-input";
import { EditorSection } from "@eddi/app-kit/components/editors/editor-section";
import { ChipInput } from "@eddi/app-kit/components/shared/chip-input";
import { commitPending } from "@eddi/app-kit/lib/chip-values";
import type { ToolContextConfig, ToolContextResultDigest } from "@eddi/app-kit/components/editors/llm/types";
import type { TaskSectionProps } from "./task-section-props";

const numberClass =
  "h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring";
const labelClass = "mb-0.5 block text-[10px] text-muted-foreground";

/** Ctrl/Cmd+S, the editor's save shortcut (ConfigEditorLayout). */
const isSaveShortcut = (e: React.KeyboardEvent) => (e.ctrlKey || e.metaKey) && !e.altKey && e.key.toLowerCase() === "s";

/**
 * One list of patterns, with its own half-typed entry.
 *
 * The half-typed text is not in the task until Enter, Add or blur commits it,
 * and the save shortcut neither blurs the input nor waits: the editor would save
 * the draft without it. So the shortcut commits it first and is then sent again,
 * once the editor has rendered the draft that holds it.
 */
function PatternList({
  label,
  values,
  onChange,
  placeholder,
  readOnly,
  testId,
}: {
  label: string;
  values: string[];
  onChange: (values: string[]) => void;
  placeholder: string;
  readOnly?: boolean;
  testId: string;
}) {
  const [pending, setPending] = useState("");
  const commitBeforeSave = (e: React.KeyboardEvent<HTMLDivElement>) => {
    if (readOnly || !isSaveShortcut(e) || pending.trim() === "") return;
    e.preventDefault();
    e.stopPropagation();
    const committed = commitPending(values, pending);
    if (committed !== values) onChange(committed);
    setPending("");
    const target = e.target;
    const { key, ctrlKey, metaKey, shiftKey } = e;
    setTimeout(() => target.dispatchEvent(new KeyboardEvent("keydown", { key, ctrlKey, metaKey, shiftKey, bubbles: true, cancelable: true })));
  };
  return (
    <div onKeyDownCapture={commitBeforeSave}>
      <span className={labelClass}>{label}</span>
      <ChipInput
        values={values}
        onChange={onChange}
        pending={pending}
        onPendingChange={setPending}
        inputLabel={label}
        placeholder={placeholder}
        readOnly={readOnly}
        testId={testId}
        ltr
      />
    </div>
  );
}

/**
 * Cross-turn tool context (`toolContext`): a digest of the task's tool calls in
 * earlier turns, added to the system message. Absent is off; the checkbox adds
 * an empty object (every default), and unchecking sets `enabled: false` so the
 * settings survive being switched off and on again. The number limits mirror
 * the backend's save-time validation (minimums) and run-time caps (maximums).
 */
export function TaskToolContextSection({ task, onChange, readOnly }: TaskSectionProps) {
  const { t } = useTranslation();
  const uid = useId();
  const config = task.toolContext;
  const on = config != null && config.enabled !== false;

  const set = (patch: Partial<ToolContextConfig>) => onChange({ ...task, toolContext: { ...config, ...patch } });
  const setResult = (patch: Partial<ToolContextResultDigest>) => set({ result: { ...config?.result, ...patch } });
  const list = (values: string[]) => (values.length > 0 ? values : undefined);

  return (
    <EditorSection
      label={t("llmEditor.toolContext", "Tool Context (earlier turns)")}
      icon={History}
      accent="text-sky-500"
      defaultOpen={on}
      toggleTestId="tool-context-toggle"
    >
      <div className="space-y-3" data-testid="tool-context-section">
        <p className="text-[10px] text-muted-foreground leading-relaxed">
          {t(
            "llmEditor.toolContextDesc",
            "The model's history keeps only the messages, so ids and results from earlier tool calls are lost one turn later. When enabled, a short digest of this task's earlier tool calls (arguments, outcome and a reduced result) is added to the system message. Mutations are pinned and kept longest.",
          )}
        </p>

        <label className="inline-flex items-center gap-2 text-xs font-medium text-foreground">
          <input
            type="checkbox"
            checked={on}
            onChange={(e) =>
              onChange({
                ...task,
                toolContext: e.target.checked ? { ...config, enabled: true } : config ? { ...config, enabled: false } : undefined,
              })
            }
            disabled={readOnly}
            className="h-3.5 w-3.5 rounded border-input accent-primary"
            data-testid="tool-context-enable"
          />
          {t("llmEditor.enableToolContext", "Show earlier tool calls to the model")}
        </label>

        {on && (
          <div className="space-y-3 rounded-lg border border-sky-500/20 bg-sky-500/5 p-3">
            <div className="grid grid-cols-1 gap-3 sm:grid-cols-3 *:min-w-0">
              <div>
                <label htmlFor={`${uid}-MaxTurns`} className={labelClass}>{t("llmEditor.toolContextMaxTurns", "Earlier turns shown")}</label>
                <NumberInput id={`${uid}-MaxTurns`} placeholder="6" integer min={1} max={50} value={config?.maxTurns} onChange={(v) => set({ maxTurns: v })}
                  readOnly={readOnly} className={numberClass} data-testid="tool-context-max-turns" />
              </div>
              <div>
                <label htmlFor={`${uid}-MaxTokens`} className={labelClass}>{t("llmEditor.toolContextMaxTokens", "Token budget")}</label>
                <NumberInput id={`${uid}-MaxTokens`} placeholder="1500" integer min={100} max={20000} value={config?.maxTokens} onChange={(v) => set({ maxTokens: v })}
                  readOnly={readOnly} className={numberClass} data-testid="tool-context-max-tokens" />
              </div>
              <div>
                <label htmlFor={`${uid}-MaxPinned`} className={labelClass}>{t("llmEditor.toolContextMaxPinned", "Most pinned calls")}</label>
                <NumberInput id={`${uid}-MaxPinned`} placeholder="20" integer min={0} max={200} value={config?.maxPinned} onChange={(v) => set({ maxPinned: v })}
                  readOnly={readOnly} className={numberClass} data-testid="tool-context-max-pinned" />
              </div>
            </div>

            <label className="inline-flex items-center gap-2 text-xs text-foreground">
              <input
                type="checkbox"
                checked={config?.includeFailed ?? true}
                onChange={(e) => set({ includeFailed: e.target.checked })}
                disabled={readOnly}
                className="h-3.5 w-3.5 rounded border-input accent-primary"
                data-testid="tool-context-include-failed"
              />
              {t("llmEditor.toolContextIncludeFailed", "Include failed, refused and declined calls")}
            </label>

            <PatternList
              label={t("llmEditor.toolContextPin", "Pinned tools (kept beyond the turn window)")}
              values={config?.pin ?? ["http.post:*", "http.put:*", "http.patch:*", "http.delete:*"]}
              onChange={(pin) => set({ pin })}
              placeholder={t("llmEditor.toolContextPatternPlaceholder", "e.g. http.post:* or mcp:create_*")}
              readOnly={readOnly}
              testId="tool-context-pin"
            />
            <PatternList
              label={t("llmEditor.toolContextExclude", "Excluded tools")}
              values={config?.exclude ?? ["discover_tools"]}
              onChange={(exclude) => set({ exclude })}
              placeholder={t("llmEditor.toolContextPatternPlaceholder", "e.g. http.post:* or mcp:create_*")}
              readOnly={readOnly}
              testId="tool-context-exclude"
            />
            <PatternList
              label={t("llmEditor.toolContextArgumentsOnly", "Arguments only (no result shown)")}
              values={config?.argumentsOnly ?? []}
              onChange={(argumentsOnly) => set({ argumentsOnly: list(argumentsOnly) })}
              placeholder={t("llmEditor.toolContextPatternPlaceholder", "e.g. http.post:* or mcp:create_*")}
              readOnly={readOnly}
              testId="tool-context-arguments-only"
            />

            <div className="space-y-2 border-t border-sky-500/20 pt-3">
              <p className="text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
                {t("llmEditor.toolContextResult", "Result digest")}
              </p>
              <div className="grid grid-cols-2 gap-3 sm:grid-cols-4 *:min-w-0">
                <div>
                  <label htmlFor={`${uid}-MaxChars`} className={labelClass}>{t("llmEditor.toolContextMaxChars", "Characters per result")}</label>
                  <NumberInput id={`${uid}-MaxChars`} placeholder="600" integer min={50} max={10000} value={config?.result?.maxChars} onChange={(v) => setResult({ maxChars: v })}
                    readOnly={readOnly} className={numberClass} data-testid="tool-context-max-chars" />
                </div>
                <div>
                  <label htmlFor={`${uid}-MaxArrayItems`} className={labelClass}>{t("llmEditor.toolContextMaxArrayItems", "Items per array")}</label>
                  <NumberInput id={`${uid}-MaxArrayItems`} placeholder="20" integer min={1} max={200} value={config?.result?.maxArrayItems}
                    onChange={(v) => setResult({ maxArrayItems: v })} readOnly={readOnly} className={numberClass}
                    data-testid="tool-context-max-array-items" />
                </div>
                <div>
                  <label htmlFor={`${uid}-MaxStringChars`} className={labelClass}>{t("llmEditor.toolContextMaxStringChars", "Characters per value")}</label>
                  <NumberInput id={`${uid}-MaxStringChars`} placeholder="80" integer min={8} max={2000} value={config?.result?.maxStringChars}
                    onChange={(v) => setResult({ maxStringChars: v })} readOnly={readOnly} className={numberClass}
                    data-testid="tool-context-max-string-chars" />
                </div>
                <div>
                  <label htmlFor={`${uid}-MaxDepth`} className={labelClass}>{t("llmEditor.toolContextMaxDepth", "Nesting depth")}</label>
                  <NumberInput id={`${uid}-MaxDepth`} placeholder="4" integer min={1} max={10} value={config?.result?.maxDepth} onChange={(v) => setResult({ maxDepth: v })}
                    readOnly={readOnly} className={numberClass} data-testid="tool-context-max-depth" />
                </div>
              </div>
              <PatternList
                label={t("llmEditor.toolContextItemFields", "Fields kept on array items")}
                values={config?.result?.itemFields ?? ["id", "_id", "*Id", "name", "title", "*Count", "total*"]}
                onChange={(itemFields) => setResult({ itemFields })}
                placeholder={t("llmEditor.toolContextFieldPlaceholder", "e.g. *Id")}
                readOnly={readOnly}
                testId="tool-context-item-fields"
              />
              <PatternList
                label={t("llmEditor.toolContextDropFields", "Fields dropped everywhere")}
                values={config?.result?.dropFields ?? ["*Url*", "image*", "description", "headers"]}
                onChange={(dropFields) => setResult({ dropFields })}
                placeholder={t("llmEditor.toolContextFieldPlaceholder", "e.g. *Id")}
                readOnly={readOnly}
                testId="tool-context-drop-fields"
              />
            </div>
          </div>
        )}
      </div>
    </EditorSection>
  );
}
