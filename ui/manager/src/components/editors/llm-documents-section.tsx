import { useId, useState } from "react";
import { useTranslation } from "react-i18next";
import { ChevronRight, FileText } from "lucide-react";
import { EditorSection } from "@eddi/app-kit/components/editors/editor-section";
import { NumberInput } from "@eddi/app-kit/components/editors/number-input";
import { useReportInvalid } from "@eddi/app-kit/components/editors/editor-validity";
import { cn } from "@eddi/app-kit/lib/utils";
import { isLiveDocumentsKey } from "@/lib/documents/live-keys";
import {
  DOCUMENTS_BUILT_IN_DEFAULTS,
  documentsFieldErrors,
  documentsValue,
  withDocumentsValue,
  type DocumentsNumberPath,
} from "@/lib/documents/documents-config";
import { useEditorSaveError } from "./editor-save-error";
import type { TaskSectionProps } from "./llm/task-section-props";

export interface LlmDocumentsSectionProps extends TaskSectionProps {
  /** The task's position in the configuration: the server names it in a refusal. */
  taskIndex: number;
}

const STRUCTURE_VALUES = ["OFF", "ON_DEMAND"] as const;
const STRATEGY_VALUES = ["AUTO", "OUTLINE", "HEADINGS", "PAGES"] as const;
const SPLIT_NUMBERS: readonly DocumentsNumberPath[] = [
  "split.pagesPerUnit",
  "split.maxUnitTokens",
  "split.minUnitTokens",
  "split.maxUnits",
];
const SHARING_NUMBERS: readonly DocumentsNumberPath[] = [
  "sharing.maxFilesPerShare",
  "sharing.maxSharesPerTurn",
  "sharing.maxDepth",
];

const selectCls =
  "h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-70";
const numberCls =
  "h-7 w-24 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring aria-[invalid=true]:border-destructive";

/**
 * The LLM task's `documents` block (EDDI 6.7+): whether the agent gets the
 * document tools, how a PDF is cut into units, and whether files may be handed
 * to delegates.
 *
 * Two rules hold the section together:
 * - **Only keys in `live-keys.ts` get a control.** The server refuses any other
 *   key at save, so a control for it could only produce a refused save.
 * - **A field the author did not touch stays absent.** Nothing is written for a
 *   default: an absent key takes the deployment's default, which may differ from
 *   the built-in one, and an untouched task must save byte-identical. Keys the
 *   form does not render (a stored `images` block) are carried through as they are.
 *
 * A refusal from the server that names one of these fields is shown next to it.
 */
export function LlmDocumentsSection({ task, onChange, readOnly, taskIndex }: LlmDocumentsSectionProps) {
  const { t } = useTranslation();
  const uid = useId();
  const documents = task.documents;
  const errors = documentsFieldErrors(useEditorSaveError(), taskIndex);
  const errorFor = (path: string) => errors.find((e) => e.path === path)?.message;

  const set = (path: string, value: unknown) => onChange(withDocumentsValue(task, path, value));

  const showStructure = isLiveDocumentsKey("structure");
  const showDelegation = isLiveDocumentsKey("sharing.delegation");
  const showStrategy = isLiveDocumentsKey("split.strategy");
  const splitNumbers = SPLIT_NUMBERS.filter((p) => isLiveDocumentsKey(p));
  const sharingNumbers = SHARING_NUMBERS.filter((p) => isLiveDocumentsKey(p));
  const advancedPaths: string[] = [...(showStrategy ? ["split.strategy"] : []), ...splitNumbers, ...sharingNumbers];
  const renderedPaths = new Set<string>([
    ...(showStructure ? ["structure"] : []),
    ...(showDelegation ? ["sharing.delegation"] : []),
    ...advancedPaths,
  ]);
  const otherErrors = errors.filter((e) => !renderedPaths.has(e.path));

  // Open from the start when the task already sets one of its keys; always open
  // while the server refuses one of them, so the refusal is never hidden.
  const [advancedOpen, setAdvancedOpen] = useState(() =>
    advancedPaths.some((p) => documentsValue(documents, p) !== undefined),
  );
  const showAdvanced = advancedOpen || advancedPaths.some((p) => errorFor(p) !== undefined);

  const negative = [...splitNumbers, ...sharingNumbers].some((p) => {
    const v = documentsValue(documents, p);
    return typeof v === "number" && v < 0;
  });
  useReportInvalid(
    negative
      ? t("llmEditor.documents.negativeBlocksSave", "A Documents number must not be negative — fix it before saving.")
      : null,
    "documents",
  );

  if (renderedPaths.size === 0) return null;

  const numberLabels: Record<DocumentsNumberPath, string> = {
    "split.pagesPerUnit": t("llmEditor.documents.pagesPerUnit", "Pages per unit"),
    "split.maxUnitTokens": t("llmEditor.documents.maxUnitTokens", "Max tokens per unit"),
    "split.minUnitTokens": t("llmEditor.documents.minUnitTokens", "Min tokens per unit"),
    "split.maxUnits": t("llmEditor.documents.maxUnits", "Max units per file"),
    "sharing.maxFilesPerShare": t("llmEditor.documents.maxFilesPerShare", "Max files per share"),
    "sharing.maxSharesPerTurn": t("llmEditor.documents.maxSharesPerTurn", "Max shared files per turn"),
    "sharing.maxDepth": t("llmEditor.documents.maxDepth", "Max hops a file may travel"),
  };

  const fieldError = (path: string) => {
    const message = errorFor(path);
    return message ? (
      <p role="alert" className="text-[10px] text-destructive" data-testid={`documents-error-${path}`}>
        {message}
      </p>
    ) : null;
  };

  /** A stored value the select does not offer: shown and kept, never coerced. */
  const storedOption = (value: unknown, offered: readonly string[]) =>
    typeof value === "string" && !offered.includes(value) ? (
      <option value={value}>
        {t("llmEditor.documents.storedValue", "{{value}} (stored; not offered in this version)", { value })}
      </option>
    ) : null;

  const numberField = (path: DocumentsNumberPath) => {
    const id = `${uid}-${path}`;
    const value = documentsValue(documents, path);
    return (
      <div key={path} className="space-y-0.5">
        <div className="flex flex-wrap items-center gap-2">
          <label htmlFor={id} className="w-44 text-xs text-foreground">
            {numberLabels[path]}
          </label>
          <NumberInput
            id={id}
            integer
            min={0}
            value={typeof value === "number" ? value : undefined}
            onChange={(v) => set(path, v)}
            readOnly={readOnly}
            placeholder={String(DOCUMENTS_BUILT_IN_DEFAULTS[path])}
            className={numberCls}
            data-testid={`documents-field-${path}`}
          />
          <span className="text-[10px] text-muted-foreground">
            {t("llmEditor.documents.defaultN", "(default {{n}})", { n: DOCUMENTS_BUILT_IN_DEFAULTS[path] })}
          </span>
        </div>
        {fieldError(path)}
      </div>
    );
  };

  const structure = documentsValue(documents, "structure");
  const structureOptions = STRUCTURE_VALUES.filter((v) => isLiveDocumentsKey("structure", v));
  const delegation = documentsValue(documents, "sharing.delegation");
  const strategy = documentsValue(documents, "split.strategy");
  const strategyOptions = STRATEGY_VALUES.filter((v) => isLiveDocumentsKey("split.strategy", v));

  const structureLabels: Record<(typeof STRUCTURE_VALUES)[number], string> = {
    OFF: t("llmEditor.documents.handlingOff", "Off"),
    ON_DEMAND: t("llmEditor.documents.handlingOnDemand", "On demand"),
  };
  const strategyLabels: Record<(typeof STRATEGY_VALUES)[number], string> = {
    AUTO: t("llmEditor.documents.strategyAuto", "Auto"),
    OUTLINE: t("llmEditor.documents.strategyOutline", "Outline"),
    HEADINGS: t("llmEditor.documents.strategyHeadings", "Headings"),
    PAGES: t("llmEditor.documents.strategyPages", "Pages"),
  };

  return (
    <EditorSection
      label={t("llmEditor.documents.title", "Documents (PDF)")}
      icon={FileText}
      accent="text-sky-500"
      defaultOpen={documents !== undefined || errors.length > 0}
      modified={documents !== undefined}
    >
      <div className="space-y-3" data-testid="documents-section">
        <p className="text-[10px] text-muted-foreground">
          {t(
            "llmEditor.documents.desc",
            "How this agent works with PDF files: cut them into chapters (units) it reads one at a time, and hand files or units to the agents it delegates to. Every field is optional — an empty one takes the deployment's default.",
          )}
        </p>

        {otherErrors.map((e) => (
          <p key={e.path} role="alert" className="text-[10px] text-destructive" data-testid={`documents-error-${e.path}`}>
            {e.message}
          </p>
        ))}

        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2 *:min-w-0">
          {showStructure && (
            <div className="space-y-0.5">
              <label htmlFor={`${uid}-structure`} className="mb-0.5 block text-xs font-medium text-foreground">
                {t("llmEditor.documents.handling", "Handling")}
              </label>
              <select
                id={`${uid}-structure`}
                value={typeof structure === "string" ? structure : ""}
                onChange={(e) => set("structure", e.target.value || undefined)}
                disabled={readOnly}
                aria-invalid={errorFor("structure") ? true : undefined}
                className={selectCls}
                data-testid="documents-structure"
              >
                <option value="">{t("llmEditor.documents.handlingDefault", "Deployment default (Off unless set)")}</option>
                {structureOptions.map((v) => (
                  <option key={v} value={v}>
                    {structureLabels[v]}
                  </option>
                ))}
                {storedOption(structure, structureOptions)}
              </select>
              <p className="text-[10px] text-muted-foreground">
                {t(
                  "llmEditor.documents.handlingHint",
                  "On demand gives the agent describeDocument and readDocumentUnit while the conversation holds a PDF.",
                )}
              </p>
              {fieldError("structure")}
            </div>
          )}

          {showDelegation && (
            <div className="space-y-0.5">
              <label htmlFor={`${uid}-delegation`} className="mb-0.5 block text-xs font-medium text-foreground">
                {t("llmEditor.documents.delegation", "May hand files to delegates")}
              </label>
              <select
                id={`${uid}-delegation`}
                value={typeof delegation === "boolean" ? String(delegation) : ""}
                onChange={(e) => set("sharing.delegation", e.target.value === "" ? undefined : e.target.value === "true")}
                disabled={readOnly}
                aria-invalid={errorFor("sharing.delegation") ? true : undefined}
                className={selectCls}
                data-testid="documents-delegation"
              >
                <option value="">{t("llmEditor.documents.delegationDefault", "Deployment default (No unless set)")}</option>
                <option value="true">{t("llmEditor.documents.allowed", "Allowed")}</option>
                <option value="false">{t("llmEditor.documents.notAllowed", "Not allowed")}</option>
              </select>
              <p className="text-[10px] text-muted-foreground">
                {t(
                  "llmEditor.documents.delegationHint",
                  "Lets converse_with_agent pass files, and units of them, to the agent it talks to.",
                )}
              </p>
              {fieldError("sharing.delegation")}
            </div>
          )}
        </div>

        {advancedPaths.length > 0 && (
          <div className="rounded-md border border-border bg-card/30 p-3 space-y-3">
            <button
              type="button"
              onClick={() => setAdvancedOpen(!showAdvanced)}
              aria-expanded={showAdvanced}
              aria-controls={`${uid}-advanced`}
              className="inline-flex items-center gap-1 text-xs font-semibold text-foreground"
              data-testid="documents-advanced-toggle"
            >
              <ChevronRight className={cn("h-3 w-3 transition-transform rtl:-scale-x-100", showAdvanced && "rotate-90")} />
              {t("llmEditor.documents.advanced", "Advanced")}
            </button>
            {showAdvanced && (
              <div id={`${uid}-advanced`} className="space-y-3" data-testid="documents-advanced">
                {(showStrategy || splitNumbers.length > 0) && (
                  <div className="space-y-2">
                    <span className="text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
                      {t("llmEditor.documents.unitsGroup", "Units")}
                    </span>
                    {showStrategy && (
                      <div className="space-y-0.5">
                        <div className="flex flex-wrap items-center gap-2">
                          <label htmlFor={`${uid}-strategy`} className="w-44 text-xs text-foreground">
                            {t("llmEditor.documents.splitStrategy", "Split strategy")}
                          </label>
                          <select
                            id={`${uid}-strategy`}
                            value={typeof strategy === "string" ? strategy : ""}
                            onChange={(e) => set("split.strategy", e.target.value || undefined)}
                            disabled={readOnly}
                            aria-invalid={errorFor("split.strategy") ? true : undefined}
                            className={cn(selectCls, "w-auto")}
                            data-testid="documents-split-strategy"
                          >
                            <option value="">
                              {t("llmEditor.documents.strategyDefault", "Deployment default (Auto unless set)")}
                            </option>
                            {strategyOptions.map((v) => (
                              <option key={v} value={v}>
                                {strategyLabels[v]}
                              </option>
                            ))}
                            {storedOption(strategy, strategyOptions)}
                          </select>
                        </div>
                        <p className="text-[10px] text-muted-foreground">
                          {t(
                            "llmEditor.documents.strategyHint",
                            "Auto follows the PDF's outline if it has a usable one, else headings found by font size, else windows of pages.",
                          )}
                        </p>
                        {fieldError("split.strategy")}
                      </div>
                    )}
                    {splitNumbers.map(numberField)}
                  </div>
                )}
                {sharingNumbers.length > 0 && (
                  <div className="space-y-2">
                    <span className="text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
                      {t("llmEditor.documents.sharingGroup", "Sharing")}
                    </span>
                    {sharingNumbers.map(numberField)}
                    <p className="text-[10px] text-muted-foreground">
                      {t(
                        "llmEditor.documents.boundHint",
                        "A sharing number above the deployment's bound is refused when you save; the refusal names the bound.",
                      )}
                    </p>
                  </div>
                )}
              </div>
            )}
          </div>
        )}
      </div>
    </EditorSection>
  );
}
