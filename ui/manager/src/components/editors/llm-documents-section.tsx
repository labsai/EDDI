import { useId, useState, type ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { ChevronRight, FileText } from "lucide-react";
import { EditorSection } from "@eddi/app-kit/components/editors/editor-section";
import { NumberInput } from "@eddi/app-kit/components/editors/number-input";
import { useReportInvalid } from "@eddi/app-kit/components/editors/editor-validity";
import { cn } from "@eddi/app-kit/lib/utils";
import { isLiveDocumentsKey } from "@/lib/documents/live-keys";
import {
  DOCUMENTS_DECIMAL_PATHS,
  documentsBuiltInDefault,
  documentsFieldErrors,
  documentsValue,
  withDocumentsValue,
  type DocumentsNumberPath,
} from "@/lib/documents/documents-config";
import { useEditorSaveError } from "./editor-save-error";
import { LARGE_NUMBERS, LLM_LARGE_PATHS, LlmLargeDocumentsFields, SUMMARY_NUMBERS } from "./llm-large-documents-fields";
import { LLM_LIBRARY_PATHS, LlmLibraryFields } from "./llm-library-fields";
import type { TaskSectionProps } from "./llm/task-section-props";

export interface LlmDocumentsSectionProps extends TaskSectionProps {
  /** The task's position in the configuration: the server names it in a refusal. */
  taskIndex: number;
}

const STRUCTURE_VALUES = ["OFF", "ON_DEMAND", "AUTO_EXPAND"] as const;
// The backend knows AUTO and BLOCKS only; there is no "native" value to offer.
const UNIT_FORM_VALUES = ["AUTO", "BLOCKS"] as const;
const STRATEGY_VALUES = ["AUTO", "OUTLINE", "HEADINGS", "PAGES"] as const;
// EMBEDDED is the only value: absent means no image is taken (there is no OFF).
const IMAGES_MODE_VALUES = ["EMBEDDED"] as const;
const PAGE_RENDER_VALUES = ["NEVER", "SCANNED", "VECTOR", "ALWAYS"] as const;
const TABLES_IMAGE_VALUES = ["NEVER", "LOW_CONFIDENCE", "ALWAYS"] as const;
const SPLIT_NUMBERS: readonly DocumentsNumberPath[] = [
  "split.pagesPerUnit",
  "split.maxUnitTokens",
  "split.minUnitTokens",
  "split.maxUnits",
];
const IMAGE_NUMBERS: readonly DocumentsNumberPath[] = [
  "images.maxPerUnit",
  "images.maxEdgePx",
  "images.minEdgePx",
  "images.renderDpi",
];
const SHARING_NUMBERS: readonly DocumentsNumberPath[] = [
  "sharing.maxFilesPerShare",
  "sharing.maxSharesPerTurn",
  "sharing.maxDepth",
];

const LIBRARY_NUMBERS: readonly DocumentsNumberPath[] = ["library.maxCardsRecalled", "library.retentionDays"];

const selectCls =
  "h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-70";
const numberCls =
  "h-7 w-24 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring aria-[invalid=true]:border-destructive";

/** One enum-like key: its values, their labels and the default option's text. */
export interface EnumField {
  path: string;
  values: readonly string[];
  labels: Record<string, string>;
  defaultLabel: string;
  testId: string;
  hint?: ReactNode;
}

/**
 * The LLM task's `documents` block (EDDI 6.7+): whether the agent gets the
 * document tools (and whether a whole PDF is expanded into units), the form a
 * part of a PDF reaches the model in, how a PDF is cut into units, which images
 * are taken from it, and whether files may be handed to delegates.
 *
 * Two rules hold the section together:
 * - **Only keys in `live-keys.ts` get a control.** The server refuses any other
 *   key at save, so a control for it could only produce a refused save. A
 *   control built ahead of its key stays hidden until the key is listed there.
 * - **A field the author did not touch stays absent.** Nothing is written for a
 *   default: an absent key takes the deployment's default, which may differ from
 *   the built-in one, and an untouched task must save byte-identical. Keys the
 *   form does not render (a stored `index` block) are carried through as they are.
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
  const showUnitForm = isLiveDocumentsKey("unitForm");
  const showDelegation = isLiveDocumentsKey("sharing.delegation");
  const showStrategy = isLiveDocumentsKey("split.strategy");
  const showImagesMode = isLiveDocumentsKey("images.mode");
  const showPageRender = isLiveDocumentsKey("images.pageRender");
  const showTablesImage = isLiveDocumentsKey("tables.image");
  const splitNumbers = SPLIT_NUMBERS.filter((p) => isLiveDocumentsKey(p));
  const imageNumbers = IMAGE_NUMBERS.filter((p) => isLiveDocumentsKey(p));
  const sharingNumbers = SHARING_NUMBERS.filter((p) => isLiveDocumentsKey(p));
  const imageSelects: string[] = [
    ...(showImagesMode ? ["images.mode"] : []),
    ...(showPageRender ? ["images.pageRender"] : []),
    ...(showTablesImage ? ["tables.image"] : []),
  ];
  const libraryPaths = LLM_LIBRARY_PATHS.filter((p) => isLiveDocumentsKey(p));
  const largePaths = LLM_LARGE_PATHS.filter((p) => isLiveDocumentsKey(p));
  const advancedPaths: string[] = [
    ...(showStrategy ? ["split.strategy"] : []),
    ...splitNumbers,
    ...imageSelects,
    ...imageNumbers,
    ...sharingNumbers,
    ...largePaths,
  ];
  const renderedPaths = new Set<string>([
    ...(showStructure ? ["structure"] : []),
    ...(showUnitForm ? ["unitForm"] : []),
    ...(showDelegation ? ["sharing.delegation"] : []),
    ...advancedPaths,
    ...libraryPaths,
  ]);
  const otherErrors = errors.filter((e) => !renderedPaths.has(e.path));

  // Open from the start when the task already sets one of its keys; always open
  // while the server refuses one of them, so the refusal is never hidden.
  const [advancedOpen, setAdvancedOpen] = useState(() =>
    advancedPaths.some((p) => documentsValue(documents, p) !== undefined),
  );
  const showAdvanced = advancedOpen || advancedPaths.some((p) => errorFor(p) !== undefined);

  const negative = [
    ...splitNumbers,
    ...imageNumbers,
    ...sharingNumbers,
    ...LIBRARY_NUMBERS,
    ...LARGE_NUMBERS,
    ...SUMMARY_NUMBERS,
  ].some((p) => {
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
    "images.maxPerUnit": t("llmEditor.documents.maxImagesPerUnit", "Max images per unit"),
    "images.maxEdgePx": t("llmEditor.documents.maxEdgePx", "Longest image edge (px)"),
    "images.minEdgePx": t("llmEditor.documents.minEdgePx", "Skip images smaller than (px)"),
    "images.renderDpi": t("llmEditor.documents.renderDpi", "Render resolution (DPI)"),
    "sharing.maxFilesPerShare": t("llmEditor.documents.maxFilesPerShare", "Max files per share"),
    "sharing.maxSharesPerTurn": t("llmEditor.documents.maxSharesPerTurn", "Max shared files per turn"),
    "sharing.maxDepth": t("llmEditor.documents.maxDepth", "Max hops a file may travel"),
    "library.maxCardsRecalled": t("llmEditor.documents.libraryMaxCards", "Max documents it is reminded of"),
    "library.retentionDays": t("llmEditor.documents.libraryRetention", "Keep a document for (days)"),
    "large.thresholdPages": t("llmEditor.documents.largeThresholdPages", "Large above (pages)"),
    "large.thresholdBytes": t("llmEditor.documents.largeThresholdBytes", "Large above (bytes)"),
    "large.summary.leafOutputTokens": t("llmEditor.documents.summaryLeafTokens", "Max tokens per unit summary"),
    "large.summary.reduceFanIn": t("llmEditor.documents.summaryFanIn", "Max summaries combined at once"),
    "large.summary.maxLevels": t("llmEditor.documents.summaryMaxLevels", "Max levels of combining"),
    "large.summary.maxParallelUnits": t("llmEditor.documents.summaryParallel", "Max model calls at the same time"),
    "large.summary.maxCostPerDocument": t("llmEditor.documents.summaryMaxCost", "Cost limit per document (USD)"),
  };

  const fieldError = (path: string) => {
    const message = errorFor(path);
    return message ? (
      <p role="alert" className="text-[10px] text-destructive" data-testid={`documents-error-${path}`}>
        {message}
      </p>
    ) : null;
  };

  const hintLine = (text: ReactNode) => <p className="text-[10px] text-muted-foreground">{text}</p>;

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
    const builtIn = documentsBuiltInDefault(path);
    const integer = !DOCUMENTS_DECIMAL_PATHS.has(path);
    return (
      <div key={path} className="space-y-0.5">
        <div className="flex flex-wrap items-center gap-2">
          <label htmlFor={id} className="w-44 text-xs text-foreground">
            {numberLabels[path]}
          </label>
          <NumberInput
            id={id}
            integer={integer}
            step={integer ? 1 : "any"}
            min={0}
            value={typeof value === "number" ? value : undefined}
            onChange={(v) => set(path, v)}
            readOnly={readOnly}
            placeholder={String(builtIn)}
            className={numberCls}
            data-testid={`documents-field-${path}`}
          />
          <span className="text-[10px] text-muted-foreground">
            {t("llmEditor.documents.defaultN", "(default {{n}})", { n: builtIn })}
          </span>
        </div>
        {fieldError(path)}
      </div>
    );
  };

  const selectControl = (field: EnumField, id: string, className: string) => {
    const value = documentsValue(documents, field.path);
    const offered = field.values.filter((v) => isLiveDocumentsKey(field.path, v));
    return (
      <select
        id={id}
        value={typeof value === "string" ? value : ""}
        onChange={(e) => set(field.path, e.target.value || undefined)}
        disabled={readOnly}
        aria-invalid={errorFor(field.path) ? true : undefined}
        className={className}
        data-testid={field.testId}
      >
        <option value="">{field.defaultLabel}</option>
        {offered.map((v) => (
          <option key={v} value={v}>
            {field.labels[v]}
          </option>
        ))}
        {storedOption(value, offered)}
      </select>
    );
  };

  /** A select with its label above it — the main grid. */
  const blockSelect = (field: EnumField, label: string) => {
    const id = `${uid}-${field.path}`;
    return (
      <div className="space-y-0.5">
        <label htmlFor={id} className="mb-0.5 block text-xs font-medium text-foreground">
          {label}
        </label>
        {selectControl(field, id, selectCls)}
        {field.hint}
        {fieldError(field.path)}
      </div>
    );
  };

  /** A select on one row with its label — inside Advanced. */
  const rowSelect = (field: EnumField, label: string) => {
    const id = `${uid}-${field.path}`;
    return (
      <div key={field.path} className="space-y-0.5">
        <div className="flex flex-wrap items-center gap-2">
          <label htmlFor={id} className="w-44 text-xs text-foreground">
            {label}
          </label>
          {selectControl(field, id, cn(selectCls, "w-auto"))}
        </div>
        {field.hint}
        {fieldError(field.path)}
      </div>
    );
  };

  const delegation = documentsValue(documents, "sharing.delegation");

  const structureField: EnumField = {
    path: "structure",
    values: STRUCTURE_VALUES,
    labels: {
      OFF: t("llmEditor.documents.handlingOff", "Off"),
      ON_DEMAND: t("llmEditor.documents.handlingOnDemand", "On demand"),
      AUTO_EXPAND: t("llmEditor.documents.handlingAutoExpand", "Auto expand"),
    },
    defaultLabel: t("llmEditor.documents.handlingDefault", "Deployment default (Off unless set)"),
    testId: "documents-structure",
    hint: (
      <>
        {hintLine(
          t(
            "llmEditor.documents.handlingHint",
            "On demand gives the agent describeDocument and readDocumentUnit while the conversation holds a PDF.",
          ),
        )}
        {isLiveDocumentsKey("structure", "AUTO_EXPAND") &&
          hintLine(
            t(
              "llmEditor.documents.handlingAutoExpandHint",
              "Auto expand adds: a whole PDF the model cannot take as a PDF is sent as its first units, text and figures in reading order, instead of its flat text.",
            ),
          )}
      </>
    ),
  };
  const unitFormField: EnumField = {
    path: "unitForm",
    values: UNIT_FORM_VALUES,
    labels: {
      AUTO: t("llmEditor.documents.unitFormAuto", "Auto"),
      BLOCKS: t("llmEditor.documents.unitFormBlocks", "Blocks"),
    },
    defaultLabel: t("llmEditor.documents.unitFormDefault", "Deployment default (Auto unless set)"),
    testId: "documents-unit-form",
    hint: hintLine(
      t(
        "llmEditor.documents.unitFormHint",
        "Auto sends a part of a PDF as a PDF of its pages to a model that reads PDFs, else as its text (with figures when images are on). Blocks always sends text and figures in reading order, the same on every provider.",
      ),
    ),
  };
  const strategyField: EnumField = {
    path: "split.strategy",
    values: STRATEGY_VALUES,
    labels: {
      AUTO: t("llmEditor.documents.strategyAuto", "Auto"),
      OUTLINE: t("llmEditor.documents.strategyOutline", "Outline"),
      HEADINGS: t("llmEditor.documents.strategyHeadings", "Headings"),
      PAGES: t("llmEditor.documents.strategyPages", "Pages"),
    },
    defaultLabel: t("llmEditor.documents.strategyDefault", "Deployment default (Auto unless set)"),
    testId: "documents-split-strategy",
    hint: hintLine(
      t(
        "llmEditor.documents.strategyHint",
        "Auto follows the PDF's outline if it has a usable one, else headings found by font size, else windows of pages.",
      ),
    ),
  };
  const imagesModeField: EnumField = {
    path: "images.mode",
    values: IMAGES_MODE_VALUES,
    labels: { EMBEDDED: t("llmEditor.documents.imagesModeEmbedded", "Embedded images") },
    defaultLabel: t("llmEditor.documents.imagesModeDefault", "Deployment default (none unless set)"),
    testId: "documents-images-mode",
    hint: hintLine(
      t(
        "llmEditor.documents.imagesModeHint",
        "Embedded images takes the pictures the PDF contains, each at its place in the text; with Handling on, the agent also gets extractDocumentImages. Without it no image is taken.",
      ),
    ),
  };
  const pageRenderField: EnumField = {
    path: "images.pageRender",
    values: PAGE_RENDER_VALUES,
    labels: {
      NEVER: t("llmEditor.documents.renderNever", "Never"),
      SCANNED: t("llmEditor.documents.pageRenderScanned", "Scanned pages"),
      VECTOR: t("llmEditor.documents.pageRenderVector", "Scanned pages and vector figures"),
      ALWAYS: t("llmEditor.documents.renderAlways", "Always"),
    },
    defaultLabel: t("llmEditor.documents.renderDefault", "Deployment default (Never unless set)"),
    testId: "documents-images-page-render",
  };
  const tablesImageField: EnumField = {
    path: "tables.image",
    values: TABLES_IMAGE_VALUES,
    labels: {
      NEVER: t("llmEditor.documents.renderNever", "Never"),
      LOW_CONFIDENCE: t("llmEditor.documents.tablesImageLowConfidence", "When the table text is unreliable"),
      ALWAYS: t("llmEditor.documents.renderAlways", "Always"),
    },
    defaultLabel: t("llmEditor.documents.renderDefault", "Deployment default (Never unless set)"),
    testId: "documents-tables-image",
  };
  const hasImagesGroup = imageSelects.length > 0 || imageNumbers.length > 0;

  return (
    <EditorSection
      label={t("llmEditor.documents.title", "Documents (PDF)")}
      icon={FileText}
      accent="text-sky-500"
      defaultOpen={documents !== undefined || errors.length > 0}
      modified={documents !== undefined}
      toggleTestId="documents-toggle"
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
          {showStructure && blockSelect(structureField, t("llmEditor.documents.handling", "Handling"))}

          {showUnitForm && blockSelect(unitFormField, t("llmEditor.documents.unitForm", "Form"))}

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
              {hintLine(
                t(
                  "llmEditor.documents.delegationHint",
                  "Lets converse_with_agent pass files, and units of them, to the agent it talks to.",
                ),
              )}
              {fieldError("sharing.delegation")}
            </div>
          )}
        </div>

        {libraryPaths.length > 0 && (
          <LlmLibraryFields
            documents={documents}
            set={set}
            readOnly={readOnly}
            errorFor={errorFor}
            fieldError={fieldError}
            numberField={numberField}
          />
        )}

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
                    {showStrategy && rowSelect(strategyField, t("llmEditor.documents.splitStrategy", "Split strategy"))}
                    {splitNumbers.map(numberField)}
                  </div>
                )}
                {hasImagesGroup && (
                  <div className="space-y-2" data-testid="documents-images-group">
                    <span className="text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
                      {t("llmEditor.documents.imagesGroup", "Images")}
                    </span>
                    {showImagesMode && rowSelect(imagesModeField, t("llmEditor.documents.imagesMode", "Images from the PDF"))}
                    {showPageRender &&
                      rowSelect(pageRenderField, t("llmEditor.documents.pageRender", "Render pages as images"))}
                    {showTablesImage && rowSelect(tablesImageField, t("llmEditor.documents.tablesImage", "Tables as images"))}
                    {imageNumbers.map(numberField)}
                    {hintLine(
                      t(
                        "llmEditor.documents.imagesHint",
                        "Images extracted with extractDocumentImages become files of the conversation. The agent does not see them in the same turn — only on a later turn, or a delegate it hands them to.",
                      ),
                    )}
                  </div>
                )}
                {sharingNumbers.length > 0 && (
                  <div className="space-y-2">
                    <span className="text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
                      {t("llmEditor.documents.sharingGroup", "Sharing")}
                    </span>
                    {sharingNumbers.map(numberField)}
                    {hintLine(
                      t(
                        "llmEditor.documents.boundHint",
                        "A sharing number above the deployment's bound is refused when you save; the refusal names the bound.",
                      ),
                    )}
                  </div>
                )}
                {largePaths.length > 0 && (
                  <LlmLargeDocumentsFields
                    documents={documents}
                    set={set}
                    readOnly={readOnly}
                    errorFor={errorFor}
                    fieldError={fieldError}
                    numberField={numberField}
                    rowSelect={rowSelect}
                  />
                )}
              </div>
            )}
          </div>
        )}
      </div>
    </EditorSection>
  );
}
