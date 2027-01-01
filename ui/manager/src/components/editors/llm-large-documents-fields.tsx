import { useId, useState, type ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { useDebounce } from "@eddi/app-kit/hooks/use-debounce";
import { parseResourceUri } from "@eddi/app-kit/lib/api/resources";
import type { DocumentsConfig } from "@eddi/app-kit/components/editors/llm/types";
import { useResourceDescriptors } from "@/hooks/use-resources";
import { documentsValue, type DocumentsNumberPath } from "@/lib/documents/documents-config";
import { isLiveDocumentsKey } from "@/lib/documents/live-keys";
import { buildLlmReference, parseLlmReference } from "@/lib/documents/llm-reference";
import type { EnumField } from "./llm-documents-section";

/* eslint-disable react-refresh/only-export-components -- the section's lists of rendered paths, kept beside their controls */
export const LARGE_NUMBERS: readonly DocumentsNumberPath[] = ["large.thresholdPages", "large.thresholdBytes"];
export const SUMMARY_NUMBERS: readonly DocumentsNumberPath[] = [
  "large.summary.leafOutputTokens",
  "large.summary.reduceFanIn",
  "large.summary.maxLevels",
  "large.summary.maxParallelUnits",
  "large.summary.maxCostPerDocument",
];
/** The `documents.large` keys this group renders. */
export const LLM_LARGE_PATHS: readonly string[] = [
  ...LARGE_NUMBERS,
  "large.processOnUpload",
  "large.onReady",
  "large.summary.llm",
  ...SUMMARY_NUMBERS,
  "large.summary.images",
];
/* eslint-enable react-refresh/only-export-components */

const controlCls =
  "h-7 max-w-full rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-70";

/** Configurations asked for at once; a store with more gets a filter field. */
const PAGE = 100;

interface FieldProps {
  documents: DocumentsConfig | undefined;
  set: (path: string, value: unknown) => void;
  readOnly?: boolean;
  errorFor: (path: string) => string | undefined;
  fieldError: (path: string) => ReactNode;
}

/**
 * Which LLM configuration writes the summaries. A stored reference that is not
 * one of the listed ones — pinned to a version, a bare id, or a configuration
 * this user cannot see — is shown as it is and kept.
 */
function SummaryModelSelect({ documents, set, readOnly, errorFor, fieldError }: FieldProps) {
  const { t } = useTranslation();
  const id = useId();
  const [search, setSearch] = useState("");
  const filter = useDebounce(search, 300);
  const { data, isError } = useResourceDescriptors("llm", PAGE, 0, filter);
  // The unfiltered list (the same request while there is no filter) says whether
  // the filter field is needed, so the field does not vanish while it is cleared.
  const { data: firstPage } = useResourceDescriptors("llm", PAGE);
  const [picked, setPicked] = useState<{ configId: string; name: string }>();
  const path = "large.summary.llm";
  const stored = documentsValue(documents, path);
  const value = typeof stored === "string" ? stored : "";

  const toChoices = (rows: typeof data) =>
    (rows ?? []).map((d) => {
      const configId = parseResourceUri(d.resource).id;
      return { configId, reference: buildLlmReference(configId), name: d.name || configId };
    });
  const choices = toChoices(data);
  const unfiltered = toChoices(firstPage);
  const storedLabel = () => {
    const { id: configId, version } = parseLlmReference(value);
    // A filter may hide the stored configuration; it keeps its name.
    const name = [...choices, ...unfiltered, ...(picked ? [picked] : [])].find((c) => c.configId === configId)?.name;
    if (!name) return value;
    return version === null
      ? name
      : t("llmEditor.documents.summaryLlmPinned", "{{name}} (version {{version}} only)", { name, version });
  };

  return (
    <div className="space-y-0.5">
      <div className="flex flex-wrap items-center gap-2">
        <label htmlFor={id} className="w-44 text-xs text-foreground">
          {t("llmEditor.documents.summaryLlm", "Summary model")}
        </label>
        <select
          id={id}
          value={value}
          onChange={(e) => {
            setPicked(choices.find((c) => c.reference === e.target.value));
            set(path, e.target.value || undefined);
          }}
          disabled={readOnly}
          aria-invalid={errorFor(path) ? true : undefined}
          className={controlCls}
          data-testid="documents-summary-llm"
        >
          <option value="">{t("llmEditor.documents.summaryLlmDefault", "Deployment default (no summaries unless set)")}</option>
          {choices.map((c) => (
            <option key={c.reference} value={c.reference}>
              {c.name}
            </option>
          ))}
          {value !== "" && !choices.some((c) => c.reference === value) && <option value={value}>{storedLabel()}</option>}
        </select>
        {!readOnly && (search !== "" || unfiltered.length >= PAGE) && (
          <input
            type="search"
            value={search}
            onChange={(e) => setSearch(e.target.value)}
            placeholder={t("llmEditor.documents.summaryLlmFilter", "Filter configurations")}
            aria-label={t("llmEditor.documents.summaryLlmFilter", "Filter configurations")}
            className={controlCls}
            data-testid="documents-summary-llm-filter"
          />
        )}
      </div>
      <p className="text-[10px] text-muted-foreground">
        {t(
          "llmEditor.documents.summaryLlmHint",
          "An LLM configuration; its first task's model writes the summaries. Only with one does the agent get summarizeDocument.",
        )}
      </p>
      {isError && (
        <p role="alert" className="text-[10px] text-destructive" data-testid="documents-summary-llm-load-error">
          {t("llmEditor.documents.summaryLlmLoadError", "The LLM configurations could not be loaded.")}
        </p>
      )}
      {fieldError(path)}
    </div>
  );
}

interface LlmLargeDocumentsFieldsProps extends FieldProps {
  numberField: (path: DocumentsNumberPath) => ReactNode;
  rowSelect: (field: EnumField, label: string) => ReactNode;
}

/**
 * The LLM task's `documents.large` block: from which size a PDF reaches the
 * model as a card, when its background reading starts, and the background
 * summary. As in the rest of the section, a field left at its default writes
 * nothing.
 */
export function LlmLargeDocumentsFields(props: LlmLargeDocumentsFieldsProps) {
  const { documents, set, readOnly, errorFor, fieldError, numberField, rowSelect } = props;
  const { t } = useTranslation();
  const uid = useId();
  const processOnUpload = documentsValue(documents, "large.processOnUpload");
  const live = (path: string) => isLiveDocumentsKey(path);
  const hint = (text: string, testId?: string) => (
    <p className="text-[10px] text-muted-foreground" data-testid={testId}>
      {text}
    </p>
  );
  const heading = (text: string) => (
    <span className="text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">{text}</span>
  );
  const hasSummary = [...SUMMARY_NUMBERS, "large.summary.llm", "large.summary.images"].some(live);

  return (
    <>
      <div className="space-y-2" data-testid="documents-large-group">
        {heading(t("llmEditor.documents.largeGroup", "Large documents"))}
        {hint(
          t(
            "llmEditor.documents.largeHint",
            "A PDF above either size is not sent whole. The model gets a card with its name, size and chapters, and reads it part by part once it has been read in the background. Applies only when Handling is on.",
          ),
        )}
        {LARGE_NUMBERS.filter(live).map(numberField)}
        {live("large.processOnUpload") && (
          <div className="space-y-0.5">
            <div className="flex flex-wrap items-center gap-2">
              <label htmlFor={`${uid}-process`} className="w-44 text-xs text-foreground">
                {t("llmEditor.documents.largeProcess", "Start reading")}
              </label>
              <select
                id={`${uid}-process`}
                value={typeof processOnUpload === "boolean" ? String(processOnUpload) : ""}
                onChange={(e) =>
                  set("large.processOnUpload", e.target.value === "" ? undefined : e.target.value === "true")
                }
                disabled={readOnly}
                aria-invalid={errorFor("large.processOnUpload") ? true : undefined}
                className={controlCls}
                data-testid="documents-large-process"
              >
                <option value="">
                  {t("llmEditor.documents.largeProcessDefault", "Deployment default (on first use unless set)")}
                </option>
                <option value="true">{t("llmEditor.documents.largeProcessNow", "As soon as the document arrives")}</option>
                <option value="false">{t("llmEditor.documents.largeProcessLater", "When the agent first uses it")}</option>
              </select>
            </div>
            {fieldError("large.processOnUpload")}
          </div>
        )}
        {live("large.onReady") &&
          rowSelect(
            {
              path: "large.onReady",
              values: ["NOTE", "NONE"],
              labels: {
                NOTE: t("llmEditor.documents.largeOnReadyNote", "Tell the agent on the next turn"),
                NONE: t("llmEditor.documents.largeOnReadyNone", "Say nothing"),
              },
              defaultLabel: t("llmEditor.documents.largeOnReadyDefault", "Deployment default (tell the agent unless set)"),
              testId: "documents-large-on-ready",
            },
            t("llmEditor.documents.largeOnReady", "When it has been read"),
          )}
      </div>

      {hasSummary && (
        <div className="space-y-2" data-testid="documents-summary-group">
          {heading(t("llmEditor.documents.summaryGroup", "Summaries of large documents"))}
          {live("large.summary.llm") && <SummaryModelSelect {...{ documents, set, readOnly, errorFor, fieldError }} />}
          {SUMMARY_NUMBERS.filter(live).map(numberField)}
          {live("large.summary.maxCostPerDocument") &&
            hint(
              t(
                "llmEditor.documents.summaryCostHint",
                "A summary estimated above the cost limit is not started, and a running one stops at it. A model without a known price counts as $0, so this limit does not stop it.",
              ),
            )}
          {live("large.summary.images") &&
            rowSelect(
              {
                path: "large.summary.images",
                values: ["CAPTIONS", "KEY", "ALL"],
                labels: {
                  CAPTIONS: t("llmEditor.documents.summaryImagesCaptions", "Captions only"),
                },
                defaultLabel: t("llmEditor.documents.summaryImagesDefault", "Deployment default (captions only unless set)"),
                testId: "documents-summary-images",
              },
              t("llmEditor.documents.summaryImages", "Figures in the summary"),
            )}
        </div>
      )}
      {[...LARGE_NUMBERS, ...SUMMARY_NUMBERS].some(live) &&
        hint(
          t(
            "llmEditor.documents.largeBoundHint",
            "For these numbers the deployment's value is also the maximum: you can only set a lower one. A higher one is refused when you save.",
          ),
          "documents-large-bound-hint",
        )}
    </>
  );
}
