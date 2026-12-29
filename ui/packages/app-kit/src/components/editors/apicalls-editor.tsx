import { isNonIdempotentMethod } from "../../lib/http-methods";
import { isolateReferences } from "../shared/isolate-references";
import { useState, useCallback, useId, useMemo } from "react";
import { useTranslation } from "react-i18next";
import { ActionTags } from "./action-tags";
import { NumberInput } from "./number-input";
import { CodeListInput } from "./code-list-input";
import {
  ChevronDown,
  ChevronRight,
  Plus,
  Trash2,
  X,
  Globe,
  Search,
  Loader2,
  AlertCircle,
  RefreshCw,
  Check,
  FileDown,
  ShieldAlert,
  ArrowRightLeft,
  FileOutput,
  MessageCircle,
  Timer,
  Shield,
  RotateCcw,
} from "lucide-react";
import { ContentEditor } from "./content-editor";
import {
  discoverEndpoints,
  LiteralCredentialError,
  type DiscoverEndpointsResult,
} from "../../lib/api/openapi-discover";
import { containsConnectionReference, isAuthReference } from "../../lib/secret-reference";
import { expectedHeaderFor } from "../../lib/connection-placement";
import { useConnectionDescriptors } from "../../hooks/use-connections";
import { ConnectionReferenceButton } from "../shared/connection-reference-picker";
import { ConnectionReferenceWarning } from "../shared/connection-reference-warning";
import { isValidUrl } from "../../lib/utils";
import { EditorSection } from "./editor-section";
import { PropertyValueField } from "./property-value-field";
import { hasOwnKey, nextFreeKey, renameKey } from "./editor-value-utils";
import { RenamableKeyInput } from "./renamable-key-input";
import { useReportInvalid } from "./editor-validity";
import { followQueryParams, httpCallProblem, httpCallProblemText } from "./apicalls-validation";
import {
  BatchRequestsEditor,
  CallLimitFields,
  ForEachEditor,
  OptionalQueryParams,
  ToolArgumentFields,
} from "./apicalls-advanced";
import { useArgumentSchemaDraft } from "./use-argument-schema-draft";
import type {
  HttpCodeValidator,
  PropertyInstruction,
  OutputBuildingInstruction,
  QuickRepliesBuildingInstruction,
  HttpPreRequest,
  RetryApiCallInstruction,
  HttpPostResponse,
  HttpRequest,
  HttpCall,
  HttpCallsConfig,
} from "./apicalls-types";
// The config types live in apicalls-types.ts, so a module that needs only them
// (openapi-discover.ts) does not import this component.
export type { HttpCodeValidator, PropertyInstruction, OutputBuildingInstruction, QuickRepliesBuildingInstruction, HttpPreRequest, RetryMatchingInfo, RetryApiCallInstruction, HttpPostResponse, HttpRequest, HttpCall, HttpCallsConfig } from "./apicalls-types";

// ─── Constants ───────────────────────────────────────────────────────────────

const HTTP_METHODS = ["GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS"] as const;

// ─── Sub-components ──────────────────────────────────────────────────────────

function KvEditor({
  entries,
  onChange,
  keyPlaceholder = "Key",
  valuePlaceholder = "Value",
  addLabel = "Add",
  readOnly,
  connections,
  refusesConnections,
  headerNameFor,
  testIdPrefix = "kv",
}: {
  entries: Record<string, string>;
  onChange: (e: Record<string, string>) => void;
  keyPlaceholder?: string;
  valuePlaceholder?: string;
  addLabel?: string;
  readOnly?: boolean;
  /** Offer a `${connection:name}` insert on each value — headers only. */
  connections?: boolean;
  /** Warn when a value carries `${connection:` — query parameters, where it is refused. */
  refusesConnections?: boolean;
  /** The header name a value's connection requires when it differs, or null. */
  headerNameFor?: (key: string, value: string) => string | null;
  testIdPrefix?: string;
}) {
  const { t } = useTranslation();
  const pairs = Object.entries(entries ?? {});

  /** Sets one value in place; renames go through RenamableKeyInput instead. */
  const update = (key: string, val: string) => onChange({ ...entries, [key]: val });

  const remove = (key: string) => {
    const next = { ...entries };
    delete next[key];
    onChange(next);
  };

  const add = () => {
    // `key${pairs.length}` collided with a surviving key after a delete and
    // silently overwrote its value.
    const nextKey = nextFreeKey(Object.keys(entries ?? {}), "key");
    onChange({ ...entries, [nextKey]: "" });
  };

  return (
    <div className="space-y-1.5">
      {pairs.map(([k, v], i) => (
        <div key={i}>
          <div className="flex items-center gap-1.5">
            {/* Committed on blur/Enter: renaming per keystroke merged a
                half-typed name into a matching row and lost its value. */}
            <RenamableKeyInput
              value={k}
              onRename={(next) => onChange(renameKey(entries ?? {}, k, next))}
              isAvailable={(next) => !hasOwnKey(entries ?? {}, next)}
              readOnly={readOnly}
              placeholder={keyPlaceholder}
              aria-label={keyPlaceholder}
              className="h-7 w-36 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
            />
            <span className="text-xs text-muted-foreground">:</span>
            <div className="flex flex-1 items-stretch">
              <input
                type="text"
                value={v}
                onChange={(e) => update(k, e.target.value)}
                readOnly={readOnly}
                placeholder={valuePlaceholder}
                aria-label={k ? `${k}: ${valuePlaceholder}` : valuePlaceholder}
                className={`h-7 w-full border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring ${
                  connections && !readOnly ? "rounded-s rounded-e-none" : "rounded"
                }`}
                data-testid={`${testIdPrefix}-value-${i}`}
              />
              {connections && !readOnly && (
                <ConnectionReferenceButton
                  onInsert={(reference) => update(k, reference)}
                  testId={`${testIdPrefix}-connection-${i}`}
                />
              )}
            </div>
            {!readOnly && (
              <button
                type="button"
                onClick={() => remove(k)}
                aria-label={t("common.removeItem", { item: k || keyPlaceholder, defaultValue: "Remove {{item}}" })}
                className="rounded p-1 text-muted-foreground hover:text-destructive transition-colors"
              >
                <X className="h-3 w-3" />
              </button>
            )}
          </div>
          <ConnectionReferenceWarning
            value={v}
            refused={refusesConnections ? "request" : undefined}
            expectedHeaderName={headerNameFor?.(k, v)}
            testId={`${testIdPrefix}-connection-warning-${i}`}
          />
        </div>
      ))}
      {!readOnly && (
        <button
          type="button"
          onClick={add}
          className="inline-flex items-center gap-1 rounded px-2 py-1 text-xs text-muted-foreground hover:text-foreground transition-colors"
        >
          <Plus className="h-3 w-3" />
          {addLabel}
        </button>
      )}
    </div>
  );
}


// ─── HttpCodeValidator editor ────────────────────────────────────────────────

/**
 * What the engine applies to a list that is left out (`HttpCodeValidator.DEFAULT`
 * in the backend). The two lists are not symmetric:
 * - `runOnHttpCode` absent means these defaults; `[]` matches no code at all,
 *   so the editor never writes `[]` for it.
 * - `skipOnHttpCode` absent means the default skip list; `[]` means "skip
 *   nothing", a real choice. An emptied skip field therefore writes `[]`, and
 *   only "Use default skip list" makes it absent again.
 */
const DEFAULT_RUN_ON_HTTP_CODES = [200, 201];
/** A stable empty list for a field whose stored list is absent. */
const NO_CODES: readonly number[] = [];
const DEFAULT_SKIP_ON_HTTP_CODES = [0, 400, 401, 402, 403, 404, 409, 410, 500, 501, 502];

function HttpCodeValidatorEditor({
  validator,
  onChange,
  readOnly,
}: {
  validator?: HttpCodeValidator;
  onChange: (v: HttpCodeValidator | undefined) => void;
  readOnly?: boolean;
}) {
  const { t } = useTranslation();
  const [showValidator, setShowValidator] = useState(!!validator);

  const runCodes = validator?.runOnHttpCode ?? [];
  const skipCodes = validator?.skipOnHttpCode ?? [];
  const skipIsDefault = validator?.skipOnHttpCode == null;
  // Stored by earlier versions of this editor. Matches no status code.
  const runsOnNothing = Array.isArray(validator?.runOnHttpCode) && validator.runOnHttpCode.length === 0;

  // What PrePostUtils.verifyHttpCode will actually compare against. A code in
  // both lists never runs — e.g. "run on 404" with the default skip list,
  // which contains 404.
  const effectiveRun = validator?.runOnHttpCode ?? DEFAULT_RUN_ON_HTTP_CODES;
  const effectiveSkip = validator?.skipOnHttpCode ?? DEFAULT_SKIP_ON_HTTP_CODES;
  const blocked = effectiveRun.filter((code) => effectiveSkip.includes(code));

  if (!showValidator && !readOnly) {
    return (
      <button
        type="button"
        onClick={() => {
          setShowValidator(true);
          // Run list absent (the engine's 200, 201); skip nothing, so a code
          // typed into "Run on codes" is not silently cancelled by the
          // default skip list.
          onChange({ skipOnHttpCode: [] });
        }}
        className="inline-flex items-center gap-1 text-[10px] text-muted-foreground hover:text-foreground transition-colors"
        data-testid="add-http-code-filter"
      >
        <Shield className="h-2.5 w-2.5" />
        {t("apiCallsEditor.addHttpCodeValidator", "Add HTTP Code Filter")}
      </button>
    );
  }
  if (!showValidator && readOnly) return null;

  return (
    <div className="rounded-md border border-border/50 bg-muted/30 p-2 space-y-1.5" data-testid="http-code-filter">
      <div className="flex items-center justify-between">
        <span className="text-[10px] font-semibold uppercase tracking-wider text-muted-foreground flex items-center gap-1">
          <Shield className="h-2.5 w-2.5" />
          {t("apiCallsEditor.httpCodeFilter", "HTTP Code Filter")}
        </span>
        {!readOnly && (
          <button
            aria-label={t("common.remove", "Remove")}
            type="button"
            onClick={() => { setShowValidator(false); onChange(undefined); }}
            className="rounded p-0.5 text-muted-foreground hover:text-destructive transition-colors"
          >
            <X className="h-3 w-3" />
          </button>
        )}
      </div>
      <div className="grid grid-cols-2 gap-2">
        <div>
          <label className="mb-0.5 block text-[10px] text-muted-foreground">
            {t("apiCallsEditor.runOnCodes", "Run on codes")}
          </label>
          <CodeListInput aria-label={t("apiCallsEditor.runOnCodes", "Run on codes")}
            value={runCodes}
            // Emptied means absent (the engine's defaults): `[]` matches no code at all.
            onChange={(codes) => onChange({ ...validator, runOnHttpCode: codes.length > 0 ? codes : undefined })}
            readOnly={readOnly}
            placeholder={DEFAULT_RUN_ON_HTTP_CODES.join(", ")}
            className="h-6 w-full rounded border border-input bg-background px-1.5 font-mono text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
            data-testid="http-code-filter-run"
          />
        </div>
        <div>
          <label className="mb-0.5 block text-[10px] text-muted-foreground">
            {t("apiCallsEditor.skipOnCodes", "Skip on codes")}
          </label>
          <CodeListInput aria-label={t("apiCallsEditor.skipOnCodes", "Skip on codes")}
            value={skipCodes}
            // Emptied means "skip nothing" ([]), not "back to the defaults".
            onChange={(codes) => onChange({ ...validator, skipOnHttpCode: codes })}
            readOnly={readOnly}
            placeholder={
              skipIsDefault
                ? DEFAULT_SKIP_ON_HTTP_CODES.join(", ")
                : t("apiCallsEditor.skipNone", "none — no code is skipped")
            }
            className="h-6 w-full rounded border border-input bg-background px-1.5 font-mono text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
            data-testid="http-code-filter-skip"
          />
        </div>
      </div>
      {runsOnNothing && (
        <div className="flex flex-wrap items-center gap-2 text-[10px] text-warn-700 dark:text-warn-400" role="alert" data-testid="http-code-filter-runs-on-nothing">
          <span className="flex-1">
            {t(
              "apiCallsEditor.runOnNoCodes",
              "An empty \"Run on codes\" list matches no status code, so this instruction never runs.",
            )}
          </span>
          {!readOnly && (
            <button
              type="button"
              onClick={() => onChange({ ...validator, runOnHttpCode: undefined })}
              className="rounded border border-current px-1.5 py-0.5 font-medium hover:bg-warn-100 dark:hover:bg-warn-900/30"
              data-testid="http-code-filter-use-defaults"
            >
              {t("apiCallsEditor.useDefaultCodes", "Use defaults")}
            </button>
          )}
        </div>
      )}
      {blocked.length > 0 && (
        <p className="text-[10px] text-warn-700 dark:text-warn-400" role="alert" data-testid="http-code-filter-conflict">
          {t(
            "apiCallsEditor.runSkipConflict",
            "{{codes}} is also in the skip list, so this instruction never runs on it.",
            { codes: blocked.join(", ") },
          )}
        </p>
      )}
      <div className="flex flex-wrap items-center gap-2 text-[10px] text-muted-foreground">
        <span className="flex-1" data-testid="http-code-filter-skip-hint">
          {skipIsDefault
            ? t("apiCallsEditor.httpCodeFilterDefaults", "Empty fields use the default codes shown in them.")
            : t("apiCallsEditor.httpCodeFilterSkipSet", "An empty \"Run on codes\" uses 200, 201; an empty \"Skip on codes\" skips nothing.")}
        </span>
        {!skipIsDefault && !readOnly && (
          <button
            type="button"
            onClick={() => onChange({ ...validator, skipOnHttpCode: undefined })}
            className="rounded border border-border px-1.5 py-0.5 font-medium hover:text-foreground"
            data-testid="http-code-filter-default-skip"
          >
            {t("apiCallsEditor.useDefaultSkipCodes", "Use default skip list")}
          </button>
        )}
      </div>
    </div>
  );
}

// ─── PropertyInstruction row editor ──────────────────────────────────────────

/**
 * Every scope a pre-request or post-response instruction can be stored under.
 * `secret` is vaulted on these instructions too: PrePostUtils runs each one
 * through PropertyInstructionExecutor, which stores a `${vault:…}` reference
 * instead of the value and fails the turn rather than keep it in clear. It
 * takes a text value only (no typed value, no `toObjectPath`).
 */
const SCOPE_OPTIONS = ["step", "conversation", "longTerm", "secret"] as const;

function PropertyInstructionRow({
  instruction,
  onChange,
  onRemove,
  readOnly,
}: {
  instruction: PropertyInstruction;
  onChange: (i: PropertyInstruction) => void;
  onRemove: () => void;
  readOnly?: boolean;
}) {
  const { t } = useTranslation();
  const [showAdvanced, setShowAdvanced] = useState(
    !!instruction.fromObjectPath || !!instruction.toObjectPath ||
    !!instruction.convertToObject || !!instruction.runOnValidationError
  );

  return (
    <div className="rounded-lg border border-border/60 bg-card/50 p-3 space-y-2" data-testid="property-instruction-row">
      <div className="flex flex-wrap items-start gap-1.5">
        <input
          type="text"
          value={instruction.name ?? ""}
          onChange={(e) => onChange({ ...instruction, name: e.target.value })}
          readOnly={readOnly}
          placeholder={t("apiCallsEditor.propName", "Property name")}
          className="h-7 w-32 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
        />
        <span className="text-xs text-muted-foreground">=</span>
        <PropertyValueField
          value={instruction}
          onChange={onChange}
          readOnly={readOnly}
          testIdPrefix="instruction-value"
          renderText={() => (
            <input
              type="text"
              value={instruction.valueString ?? ""}
              onChange={(e) => onChange({ ...instruction, valueString: e.target.value })}
              readOnly={readOnly}
              placeholder={t("apiCallsEditor.propValue", "Value or template")}
              aria-label={t("apiCallsEditor.propValue", "Value or template")}
              className="h-7 min-w-[90px] flex-1 rounded border border-input bg-background px-2 font-mono text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
            />
          )}
        />
        <select
          value={instruction.scope ?? "conversation"}
          onChange={(e) => onChange({ ...instruction, scope: e.target.value as PropertyInstruction["scope"] })}
          disabled={readOnly}
          aria-label={t("apiCallsEditor.scope", "Scope")}
          className="h-7 rounded border border-input bg-background px-1.5 text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60"
          data-testid="instruction-scope"
        >
          {SCOPE_OPTIONS.map((s) => (
            <option key={s} value={s}>{s}</option>
          ))}
        </select>
        <label className="inline-flex items-center gap-1 text-[10px] text-foreground whitespace-nowrap" title={t("apiCallsEditor.overrideTitle", "Override existing value")}>
          <input
            type="checkbox"
            checked={instruction.override ?? true}
            onChange={(e) => onChange({ ...instruction, override: e.target.checked })}
            disabled={readOnly}
            className="h-3 w-3 accent-primary"
          />
          {t("apiCallsEditor.override", "Override")}
        </label>
        {!readOnly && (
          <button
            aria-label={t("common.remove", "Remove")}
            type="button"
            onClick={onRemove}
            className="rounded p-0.5 text-muted-foreground hover:text-destructive transition-colors"
          >
            <X className="h-3 w-3" />
          </button>
        )}
      </div>

      {instruction.scope === "secret" && (
        <p className="text-[10px] text-muted-foreground" data-testid="property-instruction-secret-hint">
          {isolateReferences(t(
            "apiCallsEditor.scopeSecretHint",
            "Vaulted: the property holds a ${vault:…} reference, never the value itself. Only a text value can be vaulted, and the turn fails if the vault is not configured.",
          ))}
        </p>
      )}
      {instruction.scope === "secret" && !!instruction.toObjectPath && (
        <p className="text-[10px] text-warn-700 dark:text-warn-400" role="alert" data-testid="property-instruction-secret-to-path">
          {t(
            "apiCallsEditor.scopeSecretToObjectPath",
            "A vaulted value cannot also be written to a path: clear To Object Path, or the turn fails.",
          )}
        </p>
      )}

      {/* Advanced toggle */}
      <div>
        <button
          type="button"
          onClick={() => setShowAdvanced(!showAdvanced)}
          className="text-[10px] text-muted-foreground hover:text-foreground transition-colors flex items-center gap-0.5"
        >
          {showAdvanced ? <ChevronDown className="h-2.5 w-2.5" /> : <ChevronRight className="h-2.5 w-2.5 rtl:rotate-180" />}
          {t("apiCallsEditor.advancedMapping", "Object Path Mapping")}
        </button>
        {showAdvanced && (
          <div className="mt-1.5 space-y-1.5 ps-3">
            <div className="grid grid-cols-2 gap-1.5">
              <div>
                <label className="mb-0.5 block text-[10px] text-muted-foreground">
                  {t("apiCallsEditor.fromPath", "From Object Path")}
                </label>
                <input aria-label={t("apiCallsEditor.fromPath", "From Object Path")}
                  type="text"
                  value={instruction.fromObjectPath ?? ""}
                  onChange={(e) => onChange({ ...instruction, fromObjectPath: e.target.value })}
                  readOnly={readOnly}
                  placeholder="response.data.items"
                  className="h-6 w-full rounded border border-input bg-background px-1.5 font-mono text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                />
              </div>
              <div>
                <label className="mb-0.5 block text-[10px] text-muted-foreground">
                  {t("apiCallsEditor.toPath", "To Object Path")}
                </label>
                <input aria-label={t("apiCallsEditor.toPath", "To Object Path")}
                  type="text"
                  value={instruction.toObjectPath ?? ""}
                  onChange={(e) => onChange({ ...instruction, toObjectPath: e.target.value })}
                  readOnly={readOnly}
                  placeholder="properties.result"
                  className="h-6 w-full rounded border border-input bg-background px-1.5 font-mono text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                />
              </div>
            </div>
            <div className="flex items-center gap-3">
              <label className="inline-flex items-center gap-1 text-[10px] text-foreground">
                <input
                  type="checkbox"
                  checked={instruction.convertToObject ?? false}
                  onChange={(e) => onChange({ ...instruction, convertToObject: e.target.checked })}
                  disabled={readOnly}
                  className="h-3 w-3 accent-primary"
                />
                {t("apiCallsEditor.convertToObject", "Convert to Object")}
              </label>
              <label className="inline-flex items-center gap-1 text-[10px] text-foreground">
                <input
                  type="checkbox"
                  checked={instruction.runOnValidationError ?? false}
                  onChange={(e) => onChange({ ...instruction, runOnValidationError: e.target.checked })}
                  disabled={readOnly}
                  className="h-3 w-3 accent-primary"
                />
                {t("apiCallsEditor.runOnValidationError", "Run on Validation Error")}
              </label>
            </div>
            <HttpCodeValidatorEditor
              validator={instruction.httpCodeValidator}
              onChange={(v) => onChange({ ...instruction, httpCodeValidator: v })}
              readOnly={readOnly}
            />
          </div>
        )}
      </div>
    </div>
  );
}

// ─── PropertyInstructions list editor ────────────────────────────────────────

export function PropertyInstructionsEditor({
  instructions,
  onChange,
  readOnly,
}: {
  instructions: PropertyInstruction[];
  onChange: (list: PropertyInstruction[]) => void;
  readOnly?: boolean;
}) {
  const { t } = useTranslation();

  return (
    <div className="space-y-1.5">
      {instructions.length === 0 && (
        <p className="text-[10px] italic text-muted-foreground">
          {t("apiCallsEditor.noPropertyInstructions", "No property instructions")}
        </p>
      )}
      {instructions.map((inst, i) => (
        <PropertyInstructionRow
          key={i}
          instruction={inst}
          onChange={(updated) => {
            const list = [...instructions];
            list[i] = updated;
            onChange(list);
          }}
          onRemove={() => onChange(instructions.filter((_, j) => j !== i))}
          readOnly={readOnly}
        />
      ))}
      {!readOnly && (
        <button
          type="button"
          onClick={() => onChange([...instructions, { name: "", valueString: "", scope: "conversation", override: true }])}
          className="inline-flex items-center gap-1 rounded px-2 py-1 text-xs text-muted-foreground hover:text-foreground transition-colors"
        >
          <Plus className="h-3 w-3" />
          {t("apiCallsEditor.addPropertyInstruction", "Add Property Instruction")}
        </button>
      )}
    </div>
  );
}

// ─── OutputBuildingInstruction row editor ────────────────────────────────────

const OUTPUT_TYPES = ["text", "image", "other"] as const;

function OutputBuildInstructionRow({
  instruction,
  onChange,
  onRemove,
  readOnly,
}: {
  instruction: OutputBuildingInstruction;
  onChange: (i: OutputBuildingInstruction) => void;
  onRemove: () => void;
  readOnly?: boolean;
}) {
  const { t } = useTranslation();

  return (
    <div className="rounded-lg border border-border/60 bg-card/50 p-3 space-y-2" data-testid="output-build-instruction-row">
      <div className="flex items-center gap-1.5">
        <div className="flex-1 grid grid-cols-1 gap-1.5 sm:grid-cols-3 *:min-w-0">
          <div>
            <label className="mb-0.5 block text-[10px] text-muted-foreground">
              {t("apiCallsEditor.pathToTargetArray", "Path to Target Array")}
            </label>
            <input aria-label={t("apiCallsEditor.pathToTargetArray", "Path to Target Array")}
              type="text"
              value={instruction.pathToTargetArray ?? ""}
              onChange={(e) => onChange({ ...instruction, pathToTargetArray: e.target.value })}
              readOnly={readOnly}
              placeholder="aiOutput.outputs"
              className="h-6 w-full rounded border border-input bg-background px-1.5 font-mono text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
            />
          </div>
          <div>
            <label className="mb-0.5 block text-[10px] text-muted-foreground">
              {t("apiCallsEditor.iterationObjName", "Iteration Object")}
            </label>
            <input aria-label={t("apiCallsEditor.iterationObjName", "Iteration Object")}
              type="text"
              value={instruction.iterationObjectName ?? "obj"}
              onChange={(e) => onChange({ ...instruction, iterationObjectName: e.target.value })}
              readOnly={readOnly}
              placeholder="obj"
              className="h-6 w-full rounded border border-input bg-background px-1.5 font-mono text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
            />
          </div>
          <div>
            <label className="mb-0.5 block text-[10px] text-muted-foreground">
              {t("apiCallsEditor.templateFilter", "Filter Expression")}
            </label>
            <input aria-label={t("apiCallsEditor.templateFilter", "Filter Expression")}
              type="text"
              value={instruction.templateFilterExpression ?? ""}
              onChange={(e) => onChange({ ...instruction, templateFilterExpression: e.target.value })}
              readOnly={readOnly}
              placeholder={t("apiCallsEditor.filterPlaceholder", "Optional filter...")}
              className="h-6 w-full rounded border border-input bg-background px-1.5 font-mono text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
            />
          </div>
        </div>
        {!readOnly && (
          <button
            aria-label={t("common.remove", "Remove")}
            type="button"
            onClick={onRemove}
            className="mt-3 rounded p-0.5 text-muted-foreground hover:text-destructive transition-colors"
          >
            <X className="h-3 w-3" />
          </button>
        )}
      </div>
      <div className="grid grid-cols-1 gap-1.5 sm:grid-cols-3 *:min-w-0">
        <div>
          <label className="mb-0.5 block text-[10px] text-muted-foreground">
            {t("apiCallsEditor.outputType", "Output Type")}
          </label>
          <select aria-label={t("apiCallsEditor.outputType", "Output Type")}
            value={instruction.outputType ?? "text"}
            onChange={(e) => onChange({ ...instruction, outputType: e.target.value })}
            disabled={readOnly}
            className="h-6 w-full rounded border border-input bg-background px-1 text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60"
          >
            {OUTPUT_TYPES.map((ot) => (
              <option key={ot} value={ot}>{ot}</option>
            ))}
          </select>
        </div>
        <div className="col-span-2">
          <label className="mb-0.5 block text-[10px] text-muted-foreground">
            {t("apiCallsEditor.outputValue", "Output Value")}
          </label>
          <input aria-label={t("apiCallsEditor.outputValue", "Output Value")}
            type="text"
            value={instruction.outputValue ?? ""}
            onChange={(e) => onChange({ ...instruction, outputValue: e.target.value })}
            readOnly={readOnly}
            placeholder="{aiOutput.htmlResponseText}"
            className="h-6 w-full rounded border border-input bg-background px-1.5 font-mono text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
          />
        </div>
      </div>
      <HttpCodeValidatorEditor
        validator={instruction.httpCodeValidator}
        onChange={(v) => onChange({ ...instruction, httpCodeValidator: v })}
        readOnly={readOnly}
      />
    </div>
  );
}

// ─── OutputBuildInstructions list editor ─────────────────────────────────────

export function OutputBuildInstructionsEditor({
  instructions,
  onChange,
  readOnly,
}: {
  instructions: OutputBuildingInstruction[];
  onChange: (list: OutputBuildingInstruction[]) => void;
  readOnly?: boolean;
}) {
  const { t } = useTranslation();

  return (
    <div className="space-y-1.5">
      {instructions.length === 0 && (
        <p className="text-[10px] italic text-muted-foreground">
          {t("apiCallsEditor.noOutputInstructions", "No output build instructions")}
        </p>
      )}
      {instructions.map((inst, i) => (
        <OutputBuildInstructionRow
          key={i}
          instruction={inst}
          onChange={(updated) => {
            const list = [...instructions];
            list[i] = updated;
            onChange(list);
          }}
          onRemove={() => onChange(instructions.filter((_, j) => j !== i))}
          readOnly={readOnly}
        />
      ))}
      {!readOnly && (
        <button
          type="button"
          onClick={() => onChange([...instructions, { iterationObjectName: "obj", outputType: "text", outputValue: "", httpCodeValidator: {} }])}
          className="inline-flex items-center gap-1 rounded px-2 py-1 text-xs text-muted-foreground hover:text-foreground transition-colors"
        >
          <Plus className="h-3 w-3" />
          {t("apiCallsEditor.addOutputInstruction", "Add Output Instruction")}
        </button>
      )}
    </div>
  );
}

// ─── QuickRepliesBuildingInstruction row editor ──────────────────────────────

function QrBuildInstructionRow({
  instruction,
  onChange,
  onRemove,
  readOnly,
}: {
  instruction: QuickRepliesBuildingInstruction;
  onChange: (i: QuickRepliesBuildingInstruction) => void;
  onRemove: () => void;
  readOnly?: boolean;
}) {
  const { t } = useTranslation();

  return (
    <div className="rounded-lg border border-border/60 bg-card/50 p-3 space-y-2" data-testid="qr-build-instruction-row">
      <div className="flex items-center gap-1.5">
        <div className="flex-1 grid grid-cols-1 gap-1.5 sm:grid-cols-3 *:min-w-0">
          <div>
            <label className="mb-0.5 block text-[10px] text-muted-foreground">
              {t("apiCallsEditor.pathToTargetArray", "Path to Target Array")}
            </label>
            <input aria-label={t("apiCallsEditor.pathToTargetArray", "Path to Target Array")}
              type="text"
              value={instruction.pathToTargetArray ?? ""}
              onChange={(e) => onChange({ ...instruction, pathToTargetArray: e.target.value })}
              readOnly={readOnly}
              placeholder="aiOutput.quickReplies"
              className="h-6 w-full rounded border border-input bg-background px-1.5 font-mono text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
            />
          </div>
          <div>
            <label className="mb-0.5 block text-[10px] text-muted-foreground">
              {t("apiCallsEditor.iterationObjName", "Iteration Object")}
            </label>
            <input aria-label={t("apiCallsEditor.iterationObjName", "Iteration Object")}
              type="text"
              value={instruction.iterationObjectName ?? "obj"}
              onChange={(e) => onChange({ ...instruction, iterationObjectName: e.target.value })}
              readOnly={readOnly}
              placeholder="obj"
              className="h-6 w-full rounded border border-input bg-background px-1.5 font-mono text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
            />
          </div>
          <div>
            <label className="mb-0.5 block text-[10px] text-muted-foreground">
              {t("apiCallsEditor.templateFilter", "Filter Expression")}
            </label>
            <input aria-label={t("apiCallsEditor.templateFilter", "Filter Expression")}
              type="text"
              value={instruction.templateFilterExpression ?? ""}
              onChange={(e) => onChange({ ...instruction, templateFilterExpression: e.target.value })}
              readOnly={readOnly}
              placeholder={t("apiCallsEditor.filterPlaceholder", "Optional filter...")}
              className="h-6 w-full rounded border border-input bg-background px-1.5 font-mono text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
            />
          </div>
        </div>
        {!readOnly && (
          <button
            aria-label={t("common.remove", "Remove")}
            type="button"
            onClick={onRemove}
            className="mt-3 rounded p-0.5 text-muted-foreground hover:text-destructive transition-colors"
          >
            <X className="h-3 w-3" />
          </button>
        )}
      </div>
      <div className="grid grid-cols-2 gap-1.5">
        <div>
          <label className="mb-0.5 block text-[10px] text-muted-foreground">
            {t("apiCallsEditor.qrValue", "Quick Reply Value")}
          </label>
          <input aria-label={t("apiCallsEditor.qrValue", "Quick Reply Value")}
            type="text"
            value={instruction.quickReplyValue ?? ""}
            onChange={(e) => onChange({ ...instruction, quickReplyValue: e.target.value })}
            readOnly={readOnly}
            placeholder="{obj.value}"
            className="h-6 w-full rounded border border-input bg-background px-1.5 font-mono text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
          />
        </div>
        <div>
          <label className="mb-0.5 block text-[10px] text-muted-foreground">
            {t("apiCallsEditor.qrExpressions", "Quick Reply Expressions")}
          </label>
          <input aria-label={t("apiCallsEditor.qrExpressions", "Quick Reply Expressions")}
            type="text"
            value={instruction.quickReplyExpressions ?? ""}
            onChange={(e) => onChange({ ...instruction, quickReplyExpressions: e.target.value })}
            readOnly={readOnly}
            placeholder="{obj.expressions}"
            className="h-6 w-full rounded border border-input bg-background px-1.5 font-mono text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
          />
        </div>
      </div>
      <HttpCodeValidatorEditor
        validator={instruction.httpCodeValidator}
        onChange={(v) => onChange({ ...instruction, httpCodeValidator: v })}
        readOnly={readOnly}
      />
    </div>
  );
}

// ─── QuickRepliesBuildInstructions list editor ───────────────────────────────

export function QrBuildInstructionsEditor({
  instructions,
  onChange,
  readOnly,
}: {
  instructions: QuickRepliesBuildingInstruction[];
  onChange: (list: QuickRepliesBuildingInstruction[]) => void;
  readOnly?: boolean;
}) {
  const { t } = useTranslation();

  return (
    <div className="space-y-1.5">
      {instructions.length === 0 && (
        <p className="text-[10px] italic text-muted-foreground">
          {t("apiCallsEditor.noQrInstructions", "No quick reply build instructions")}
        </p>
      )}
      {instructions.map((inst, i) => (
        <QrBuildInstructionRow
          key={i}
          instruction={inst}
          onChange={(updated) => {
            const list = [...instructions];
            list[i] = updated;
            onChange(list);
          }}
          onRemove={() => onChange(instructions.filter((_, j) => j !== i))}
          readOnly={readOnly}
        />
      ))}
      {!readOnly && (
        <button
          type="button"
          onClick={() => onChange([...instructions, { pathToTargetArray: "", iterationObjectName: "obj", quickReplyValue: "", quickReplyExpressions: "", httpCodeValidator: {} }])}
          className="inline-flex items-center gap-1 rounded px-2 py-1 text-xs text-muted-foreground hover:text-foreground transition-colors"
        >
          <Plus className="h-3 w-3" />
          {t("apiCallsEditor.addQrInstruction", "Add Quick Reply Instruction")}
        </button>
      )}
    </div>
  );
}

// ─── Retry & Backoff (RetryApiCallInstruction) editor ────────────────────────

/**
 * Whether a stored retry policy will actually retry, read with the backend's
 * defaults (`RetryApiCallInstruction`): an omitted `maxRetries` is 3 and omitted
 * `retryOnHttpCodes` are 502 and 503 — so `"retry": {}` retries. An explicit
 * `0`, `[]` or `null` is what it says.
 */
function retryInstructionCanFire(retry: RetryApiCallInstruction): boolean {
  // Stored JSON can hold null where the type says number: read it as stored.
  const maxRetries: number | null = retry.maxRetries === undefined ? 3 : retry.maxRetries;
  if (typeof maxRetries !== "number" || maxRetries < 1) return false;
  const codes: number[] | null = retry.retryOnHttpCodes === undefined ? [502, 503] : retry.retryOnHttpCodes;
  const matchers: RetryApiCallInstruction["responseValuePathMatchers"] | null = retry.responseValuePathMatchers;
  return (codes?.length ?? 0) > 0 || (matchers?.length ?? 0) > 0;
}

export function RetryApiCallEditor({
  retry,
  onChange,
  readOnly,
  method,
}: {
  retry?: RetryApiCallInstruction;
  onChange: (r: RetryApiCallInstruction | undefined) => void;
  readOnly?: boolean;
  /** The HTTP method of the call this policy belongs to; decides the default and the warning. */
  method?: string;
}) {
  const { t } = useTranslation();
  const nonIdempotent = isNonIdempotentMethod(method);
  const maxBackoffHintId = useId();

  if (!retry) {
    if (readOnly) {
      return (
        <p className="text-[10px] italic text-muted-foreground">
          {t("apiCallsEditor.noRetryPolicy", "No retry policy")}
        </p>
      );
    }
    return (
      <button
        type="button"
        onClick={() =>
          onChange(
            // A POST or PATCH retried after a 502/503 may already have been
            // processed: start with no retry, and let the author turn it on
            // knowing that (the warning below).
            nonIdempotent
              ? {
                  maxRetries: 0,
                  exponentialBackoffDelayInMillis: 1000,
                  retryOnHttpCodes: [],
                  responseValuePathMatchers: [],
                }
              : {
                  maxRetries: 3,
                  exponentialBackoffDelayInMillis: 1000,
                  retryOnHttpCodes: [502, 503],
                  responseValuePathMatchers: [],
                },
          )
        }
        className="inline-flex items-center gap-1 rounded px-2 py-1 text-xs text-muted-foreground hover:text-foreground transition-colors"
        data-testid="add-retry-instruction"
      >
        <RotateCcw className="h-3 w-3" />
        {t("apiCallsEditor.addRetryPolicy", "Add Retry Policy")}
      </button>
    );
  }

  const matchers = retry.responseValuePathMatchers ?? [];
  const retriesEnabled = retryInstructionCanFire(retry);

  return (
    <div
      className="rounded-lg border border-border/60 bg-card/50 p-3 space-y-2.5"
      data-testid="retry-apicall-editor"
    >
      {nonIdempotent && (
        <p
          className={`text-[10px] ${retriesEnabled ? "text-warn-700 dark:text-warn-300" : "text-muted-foreground"}`}
          role={retriesEnabled ? "alert" : undefined}
          data-testid="retry-idempotency-warning"
        >
          {t(
            "apiCallsEditor.retryIdempotency",
            "{{method}} is not idempotent: a retried request may already have been processed (a duplicate order, charge or message). Enable retries only if the endpoint ignores repeats, for example through an idempotency key.",
            { method: (method ?? "").toUpperCase() },
          )}
        </p>
      )}
      <div className="grid grid-cols-2 gap-2">
        <div>
          <label className="mb-0.5 block text-[10px] text-muted-foreground">
            {t("apiCallsEditor.maxRetries", "Max Retries")}
          </label>
          <NumberInput aria-label={t("apiCallsEditor.maxRetries", "Max Retries")} placeholder="3" integer
            min={0}
            value={retry.maxRetries}
            onChange={(v) =>
              onChange({ ...retry, maxRetries: v })
            }
            readOnly={readOnly}
            data-testid="retry-max-retries"
            className="h-6 w-full rounded border border-input bg-background px-1.5 text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
          />
        </div>
        <div>
          <label className="mb-0.5 block text-[10px] text-muted-foreground">
            {t("apiCallsEditor.backoffDelayMs", "Backoff Delay (ms)")}
          </label>
          <NumberInput aria-label={t("apiCallsEditor.backoffDelayMs", "Backoff Delay (ms)")} placeholder="1000" integer
            min={0}
            value={retry.exponentialBackoffDelayInMillis}
            onChange={(v) =>
              onChange({
                ...retry,
                exponentialBackoffDelayInMillis: v,
              })
            }
            readOnly={readOnly}
            data-testid="retry-backoff-delay"
            className="h-6 w-full rounded border border-input bg-background px-1.5 text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
          />
        </div>
        <div className="col-span-2">
          <label className="mb-0.5 block text-[10px] text-muted-foreground">
            {t("apiCallsEditor.maxBackoffDelayMs", "Longest wait between tries (ms)")}
          </label>
          <NumberInput aria-label={t("apiCallsEditor.maxBackoffDelayMs", "Longest wait between tries (ms)")} placeholder="30000" integer
            min={1}
            max={30000}
            value={retry.maxBackoffDelayInMillis}
            onChange={(v) => onChange({ ...retry, maxBackoffDelayInMillis: v })}
            readOnly={readOnly}
            aria-describedby={maxBackoffHintId}
            data-testid="retry-max-backoff-delay"
            className="h-6 w-full rounded border border-input bg-background px-1.5 text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
          />
          <p id={maxBackoffHintId} className="mt-0.5 text-[10px] text-muted-foreground">
            {t("apiCallsEditor.maxBackoffDelayHint", "The wait grows with every try up to this. Empty, or more than 30000, means 30000.")}
          </p>
        </div>
      </div>
      <div>
        <label className="mb-0.5 block text-[10px] text-muted-foreground">
          {t("apiCallsEditor.retryOnHttpCodes", "Retry on HTTP Codes")}
        </label>
        <CodeListInput aria-label={t("apiCallsEditor.retryOnHttpCodes", "Retry on HTTP Codes")}
          value={retry.retryOnHttpCodes ?? NO_CODES}
          onChange={(codes) => onChange({ ...retry, retryOnHttpCodes: codes })}
          readOnly={readOnly}
          placeholder="502, 503"
          data-testid="retry-on-codes"
          className="h-6 w-full rounded border border-input bg-background px-1.5 font-mono text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
        />
      </div>

      {/* Value-path matchers */}
      <div className="space-y-1.5">
        <h6 className="text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
          {t("apiCallsEditor.valuePathMatchers", "Value Path Matchers")}
        </h6>
        {matchers.length === 0 && (
          <p className="text-[10px] italic text-muted-foreground">
            {t("apiCallsEditor.noValuePathMatchers", "No value path matchers")}
          </p>
        )}
        {matchers.map((m, i) => (
          <div
            key={i}
            className="rounded-md border border-border/50 bg-background p-3 space-y-1.5"
            data-testid="retry-matcher-row"
          >
            <div className="flex items-center gap-1.5">
              <input
                type="text"
                value={m.valuePath ?? ""}
                onChange={(e) => {
                  const list = [...matchers];
                  list[i] = { ...m, valuePath: e.target.value };
                  onChange({ ...retry, responseValuePathMatchers: list });
                }}
                readOnly={readOnly}
                placeholder={t("apiCallsEditor.valuePath", "Value path")}
                data-testid="retry-matcher-valuepath"
                className="h-6 flex-1 rounded border border-input bg-background px-1.5 font-mono text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
              />
              {!readOnly && (
                <button
                  aria-label={t("common.remove", "Remove")}
                  type="button"
                  onClick={() =>
                    onChange({
                      ...retry,
                      responseValuePathMatchers: matchers.filter((_, j) => j !== i),
                    })
                  }
                  className="rounded p-0.5 text-muted-foreground hover:text-destructive transition-colors"
                >
                  <X className="h-3 w-3" />
                </button>
              )}
            </div>
            <div className="grid grid-cols-2 gap-1.5">
              <input
                type="text"
                value={m.contains ?? ""}
                onChange={(e) => {
                  const list = [...matchers];
                  list[i] = { ...m, contains: e.target.value };
                  onChange({ ...retry, responseValuePathMatchers: list });
                }}
                readOnly={readOnly}
                placeholder={t("apiCallsEditor.contains", "contains")}
                data-testid="retry-matcher-contains"
                className="h-6 w-full rounded border border-input bg-background px-1.5 font-mono text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
              />
              <input
                type="text"
                value={m.equals ?? ""}
                onChange={(e) => {
                  const list = [...matchers];
                  list[i] = { ...m, equals: e.target.value };
                  onChange({ ...retry, responseValuePathMatchers: list });
                }}
                readOnly={readOnly}
                placeholder={t("apiCallsEditor.equals", "equals")}
                data-testid="retry-matcher-equals"
                className="h-6 w-full rounded border border-input bg-background px-1.5 font-mono text-[10px] text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
              />
            </div>
            <label className="inline-flex items-center gap-1 text-[10px] text-foreground">
              <input
                type="checkbox"
                checked={m.trueIfNoMatch ?? false}
                onChange={(e) => {
                  const list = [...matchers];
                  list[i] = { ...m, trueIfNoMatch: e.target.checked };
                  onChange({ ...retry, responseValuePathMatchers: list });
                }}
                disabled={readOnly}
                data-testid="retry-matcher-trueifnomatch"
                className="h-3 w-3 accent-primary"
              />
              {t("apiCallsEditor.trueIfNoMatch", "Retry if no match")}
            </label>
          </div>
        ))}
        {!readOnly && (
          <button
            type="button"
            onClick={() =>
              onChange({
                ...retry,
                responseValuePathMatchers: [
                  ...matchers,
                  { valuePath: "", contains: "", equals: "", trueIfNoMatch: false },
                ],
              })
            }
            className="inline-flex items-center gap-1 rounded px-2 py-1 text-[10px] text-muted-foreground hover:text-foreground transition-colors"
            data-testid="add-retry-matcher"
          >
            <Plus className="h-3 w-3" />
            {t("apiCallsEditor.addValuePathMatcher", "Add Value Path Matcher")}
          </button>
        )}
      </div>

      {!readOnly && (
        <button
          type="button"
          onClick={() => onChange(undefined)}
          className="inline-flex items-center gap-1 rounded px-2 py-1 text-[10px] text-muted-foreground hover:text-destructive transition-colors"
          data-testid="remove-retry-instruction"
        >
          <Trash2 className="h-3 w-3" />
          {t("apiCallsEditor.removeRetryPolicy", "Remove Retry Policy")}
        </button>
      )}
    </div>
  );
}

// ─── PreRequest editor ───────────────────────────────────────────────────────

function PreRequestEditor({
  preRequest,
  onChange,
  readOnly,
  fireAndForget,
}: {
  preRequest?: HttpPreRequest;
  onChange: (pr: HttpPreRequest | undefined) => void;
  readOnly?: boolean;
  /** Whether the call waits for no answer: the only kind that reads `batchRequests`. */
  fireAndForget: boolean;
}) {
  const { t } = useTranslation();
  const data = preRequest ?? { propertyInstructions: [] };

  return (
    <div className="space-y-3">
      {/* Delay */}
      <div className="flex items-center gap-2">
        <Timer className="h-3.5 w-3.5 text-muted-foreground" />
        <label className="text-xs text-muted-foreground whitespace-nowrap">
          {t("apiCallsEditor.delayMs", "Delay (ms)")}
        </label>
        <NumberInput aria-label={t("apiCallsEditor.delayMs", "Delay (ms)")} placeholder="0" integer
          value={data.delayBeforeExecutingInMillis}
          onChange={(v) => onChange({ ...data, delayBeforeExecutingInMillis: v })}
          readOnly={readOnly}
          min={0}
          className="h-7 w-24 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
        />
      </div>

      {/* Property Instructions */}
      <div>
        <h6 className="mb-1 flex items-center gap-1 text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
          <ArrowRightLeft className="h-3 w-3" />
          {t("apiCallsEditor.propertyInstructions", "Property Instructions")}
        </h6>
        <PropertyInstructionsEditor
          instructions={data.propertyInstructions ?? []}
          onChange={(list) => onChange({ ...data, propertyInstructions: list })}
          readOnly={readOnly}
        />
      </div>

      <BatchRequestsEditor
        batch={data.batchRequests}
        onChange={(batchRequests) => onChange({ ...data, batchRequests })}
        fireAndForget={fireAndForget}
        readOnly={readOnly}
      />
    </div>
  );
}

// ─── PostResponse editor ─────────────────────────────────────────────────────

function PostResponseEditor({
  postResponse,
  onChange,
  readOnly,
  method,
}: {
  postResponse?: HttpPostResponse;
  onChange: (pr: HttpPostResponse | undefined) => void;
  readOnly?: boolean;
  method?: string;
}) {
  const { t } = useTranslation();
  const data = postResponse ?? { propertyInstructions: [], outputBuildInstructions: [], qrBuildInstructions: [] };

  return (
    <div className="space-y-4">
      {/* Property Instructions */}
      <div>
        <h6 className="mb-1 flex items-center gap-1 text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
          <ArrowRightLeft className="h-3 w-3" />
          {t("apiCallsEditor.propertyInstructions", "Property Instructions")}
        </h6>
        <PropertyInstructionsEditor
          instructions={data.propertyInstructions ?? []}
          onChange={(list) => onChange({ ...data, propertyInstructions: list })}
          readOnly={readOnly}
        />
      </div>

      {/* Output Build Instructions */}
      <div>
        <h6 className="mb-1 flex items-center gap-1 text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
          <FileOutput className="h-3 w-3" />
          {t("apiCallsEditor.outputBuildInstructions", "Output Build Instructions")}
        </h6>
        <OutputBuildInstructionsEditor
          instructions={data.outputBuildInstructions ?? []}
          onChange={(list) => onChange({ ...data, outputBuildInstructions: list })}
          readOnly={readOnly}
        />
      </div>

      {/* Quick Reply Build Instructions */}
      <div>
        <h6 className="mb-1 flex items-center gap-1 text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
          <MessageCircle className="h-3 w-3" />
          {t("apiCallsEditor.qrBuildInstructions", "Quick Reply Build Instructions")}
        </h6>
        <QrBuildInstructionsEditor
          instructions={data.qrBuildInstructions ?? []}
          onChange={(list) => onChange({ ...data, qrBuildInstructions: list })}
          readOnly={readOnly}
        />
      </div>

      {/* Retry & Backoff */}
      <div>
        <h6 className="mb-1 flex items-center gap-1 text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
          <RotateCcw className="h-3 w-3" />
          {t("apiCallsEditor.retryBackoff", "Retry & Backoff")}
        </h6>
        <RetryApiCallEditor
          retry={data.retryApiCallInstruction}
          onChange={(r) => onChange({ ...data, retryApiCallInstruction: r })}
          readOnly={readOnly}
          method={method}
        />
      </div>
    </div>
  );
}

// ─── HttpCallEditor ──────────────────────────────────────────────────────────

function HttpCallEditor({
  call,
  onChange,
  onRemove,
  readOnly,
  actionSuggestions,
}: {
  call: HttpCall;
  onChange: (c: HttpCall) => void;
  onRemove: () => void;
  readOnly?: boolean;
  /** Actions other calls in this config already listen for. */
  actionSuggestions?: readonly string[];
}) {
  const { t } = useTranslation();
  const [expanded, setExpanded] = useState(true);
  // A config written by hand, imported or produced by another tool can carry
  // `"request": null`. Dereferencing it threw during render and took the whole
  // page — and every unsaved edit on it — down through the root error boundary.
  const request: Partial<HttpRequest> = call.request ?? {};
  const schema = useArgumentSchemaDraft(call, onChange);
  const responseNameErrorId = useId();

  // Reported from here, not from the section that shows it: a collapsed call or
  // section is not rendered, and the server would refuse the save all the same.
  const problem = httpCallProblem(call);
  useReportInvalid(
    problem
      ? t("apiCallsEditor.callProblem", "HTTP call \"{{name}}\": {{problem}}", {
          name: call.name ?? "",
          problem: httpCallProblemText(t, problem),
        })
      : null,
    "http-call",
  );

  const updateRequest = useCallback(
    (patch: Partial<HttpRequest>) => {
      onChange({
        ...call,
        request: { ...call.request, ...patch } as HttpRequest,
      });
    },
    [call, onChange]
  );

  /**
   * The header-name rule needs the referenced connection's document, which
   * only the descriptor list carries. Fetched only once a header actually
   * references a connection, so an editor with none costs nothing; a viewer
   * whose role cannot list connections gets no mismatch warnings rather than
   * a wrong one — the lookup returns nothing and `expectedHeaderFor` stays
   * silent on an unknown name.
   */
  const anyHeaderReferencesConnection = Object.values(request.headers ?? {}).some(
    (value) => containsConnectionReference(value)
  );
  const { data: connectionRows } = useConnectionDescriptors(
    100,
    0,
    "",
    anyHeaderReferencesConnection
  );
  const connectionByName = useMemo(
    () =>
      new Map(
        (connectionRows ?? [])
          .filter((row) => row.config)
          .map((row) => [row.connectionName, row.config!] as const)
      ),
    [connectionRows]
  );
  const headerNameFor = useCallback(
    (headerName: string, value: string) =>
      expectedHeaderFor(headerName, value, (name) => connectionByName.get(name)),
    [connectionByName]
  );

  return (
    <div
      className="rounded-xl border border-border bg-card shadow-sm"
      data-testid="httpcall-editor"
    >
      {/* Call header */}
      <div className="flex items-center gap-2 p-3">
        <button
          type="button"
          onClick={() => setExpanded(!expanded)}
          className="rounded p-0.5 text-muted-foreground hover:text-foreground transition-colors"
        >
          {expanded ? (
            <ChevronDown className="h-4 w-4" />
          ) : (
            <ChevronRight className="h-4 w-4 rtl:rotate-180" />
          )}
        </button>
        {/* Method badge */}
        <span
          className={`inline-flex rounded px-1.5 py-0.5 text-[10px] font-bold tracking-wider ${
            request.method === "GET"
              ? "bg-emerald-100 text-emerald-700 dark:bg-emerald-900/30 dark:text-emerald-400"
              : request.method === "POST"
                ? "bg-blue-100 text-blue-700 dark:bg-blue-900/30 dark:text-blue-400"
                : request.method === "PUT"
                  ? "bg-ochre-100 text-ochre-700 dark:bg-ochre-900/30 dark:text-ochre-400"
                  : request.method === "DELETE"
                    ? "bg-red-100 text-red-700 dark:bg-red-900/30 dark:text-red-400"
                    : "bg-muted text-muted-foreground"
          }`}
        >
          {request.method}
        </span>
        <input
          type="text"
          value={call.name ?? ""}
          onChange={(e) => onChange({ ...call, name: e.target.value })}
          readOnly={readOnly}
          placeholder={t("apiCallsEditor.callName", "Call Name")}
          className="h-8 flex-1 rounded-md border border-input bg-background px-3 text-sm font-medium text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
          data-testid="call-name-input"
        />
        {!readOnly && (
          <button
            type="button"
            onClick={onRemove}
            className="rounded p-1.5 text-muted-foreground hover:text-destructive transition-colors"
            aria-label={t("apiCallsEditor.removeCall", "Remove Call")}
            data-testid="remove-call-btn"
          >
            <Trash2 className="h-4 w-4" />
          </button>
        )}
      </div>

      {expanded && (
        <div className="space-y-4 border-t px-4 py-3">
          {/* Description */}
          <div>
            <label className="mb-1 block text-xs font-medium text-muted-foreground">
              {t("apiCallsEditor.callDescription", "Description")}
            </label>
            <input aria-label={t("apiCallsEditor.callDescription", "Description")}
              type="text"
              value={call.description ?? ""}
              onChange={(e) =>
                onChange({ ...call, description: e.target.value })
              }
              readOnly={readOnly}
              placeholder={t(
                "apiCallsEditor.descriptionPlaceholder",
                "Natural language description for LLM agents"
              )}
              className="h-8 w-full rounded-md border border-input bg-background px-3 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
            />
          </div>

          {/* Actions */}
          <EditorSection label={t("apiCallsEditor.actions", "Trigger Actions")}>
            <ActionTags
              actions={call.actions ?? []}
              onChange={(a) => onChange({ ...call, actions: a })}
              readOnly={readOnly}
              suggestions={actionSuggestions}
              placeholder={t("apiCallsEditor.actionPlaceholder", "e.g. get_weather")}
              emptyLabel={t("apiCallsEditor.noActions", "No actions")}
              ariaLabel={t("apiCallsEditor.actions", "Trigger Actions")}
            />
          </EditorSection>

          {/* Request */}
          <EditorSection label={t("apiCallsEditor.request", "Request")}>
            <div className="flex gap-2">
              <select
                value={request.method ?? ""}
                onChange={(e) => updateRequest({ method: e.target.value })}
                disabled={readOnly}
                className="h-8 rounded-md border border-input bg-background px-2 text-xs font-semibold text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60"
                data-testid="method-select"
              >
                {HTTP_METHODS.map((m) => (
                  <option key={m} value={m}>
                    {m}
                  </option>
                ))}
              </select>
              <input
                type="text"
                value={request.path ?? ""}
                onChange={(e) => updateRequest({ path: e.target.value })}
                readOnly={readOnly}
                placeholder={t(
                  "apiCallsEditor.pathPlaceholder",
                  "/api/endpoint"
                )}
                className="h-8 flex-1 rounded-md border border-input bg-background px-3 text-xs font-mono text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                data-testid="httpcall-path-input"
              />
            </div>
            <ConnectionReferenceWarning
              value={request.path}
              refused="request"
              testId="httpcall-path-connection-warning"
            />
            <div>
              <label className="mb-1 block text-xs font-medium text-muted-foreground">
                {t("apiCallsEditor.contentType", "Content Type")}
              </label>
              <input aria-label={t("apiCallsEditor.contentType", "Content Type")}
                type="text"
                value={request.contentType ?? ""}
                onChange={(e) => updateRequest({ contentType: e.target.value })}
                readOnly={readOnly}
                placeholder="application/json"
                className="h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
              />
            </div>
          </EditorSection>

          {/* Headers */}
          <EditorSection
            label={t("apiCallsEditor.headers", "Headers")}
            defaultOpen={
              Object.keys(request.headers ?? {}).length > 0
            }
          >
            {/* The one httpcall placement that resolves ${connection:…}: as
                the whole value, under the header the connection names. */}
            <KvEditor
              entries={request.headers ?? {}}
              onChange={(h) => updateRequest({ headers: h })}
              keyPlaceholder="Header name"
              valuePlaceholder="Header value"
              addLabel={t("apiCallsEditor.addHeader", "Add Header")}
              readOnly={readOnly}
              connections
              headerNameFor={headerNameFor}
              testIdPrefix="header"
            />
          </EditorSection>

          {/* Query params */}
          <EditorSection
            label={t("apiCallsEditor.queryParams", "Query Parameters")}
            defaultOpen={
              Object.keys(request.queryParams ?? {}).length > 0
            }
          >
            <KvEditor
              entries={request.queryParams ?? {}}
              onChange={(q) => {
                const optional = followQueryParams(request.optionalQueryParams, request.queryParams ?? {}, q);
                updateRequest({
                  queryParams: q,
                  ...("optionalQueryParams" in request ? { optionalQueryParams: optional } : {}),
                });
              }}
              keyPlaceholder="Param name"
              valuePlaceholder="Param value"
              addLabel={t("apiCallsEditor.addQueryParam", "Add Query Param")}
              readOnly={readOnly}
              refusesConnections
              testIdPrefix="query"
            />
            <OptionalQueryParams
              names={Object.keys(request.queryParams ?? {})}
              optional={request.optionalQueryParams ?? []}
              onChange={(optionalQueryParams) => updateRequest({ optionalQueryParams })}
              readOnly={readOnly}
            />
          </EditorSection>

          {/* Body */}
          <EditorSection
            label={t("apiCallsEditor.body", "Request Body")}
            defaultOpen={!!request.body}
          >
            <ContentEditor
              value={request.body ?? ""}
              onChange={(v) => updateRequest({ body: v })}
              readOnly={readOnly}
              language="json"
              label={t("apiCallsEditor.body", "Request Body")}
              placeholder={t(
                "apiCallsEditor.bodyPlaceholder",
                "JSON body template..."
              )}
              testId="request-body-editor"
            />
            <p className="mt-1 text-[10px] leading-relaxed text-muted-foreground" data-testid="request-body-escape-help">
              {t(
                "apiCallsEditor.bodyEscapeHelp",
                "Values are inserted as written unless the server is set to escape them, so a value containing a quote can break out of a JSON string. To escape one yourself, wrap it in json:serialize and leave out the quotes around it, for example {json:serialize(memory.current.input)}.",
              )}
            </p>
            <ConnectionReferenceWarning
              value={request.body}
              refused="request"
              testId="request-body-connection-warning"
            />
          </EditorSection>

          {/* Parameters (for LLM agents) */}
          <EditorSection
            label={t(
              "apiCallsEditor.parameters",
              "Parameters (for LLM agents)"
            )}
            defaultOpen={
              Object.keys(call.parameters ?? {}).length > 0
            }
          >
            <KvEditor
              entries={call.parameters ?? {}}
              onChange={(p) => onChange({ ...call, parameters: p })}
              keyPlaceholder={t("apiCallsEditor.paramName", "Param name")}
              valuePlaceholder={t(
                "apiCallsEditor.paramDescription",
                "Description"
              )}
              addLabel={t("apiCallsEditor.addParam", "Add Parameter")}
              readOnly={readOnly}
            />
          </EditorSection>

          {/* What a model may pass to this call */}
          <EditorSection
            label={t("apiCallsEditor.toolArguments", "Checks on a model's arguments")}
            defaultOpen={!!call.argumentSchema || !!schema.error || call.escapeToolArguments === false || problem === "unknownFieldsValue"}
            toggleTestId="tool-arguments-toggle"
          >
            <ToolArgumentFields call={call} onChange={onChange} schema={schema} problem={problem} readOnly={readOnly} />
          </EditorSection>

          {/* Options */}
          <EditorSection
            label={t("apiCallsEditor.options", "Options")}
            defaultOpen={problem === "responseNameMissing"}
            toggleTestId="call-options-toggle"
          >
            <div className="space-y-2">
              <label className="inline-flex items-center gap-2 text-xs text-foreground">
                <input
                  type="checkbox"
                  checked={call.saveResponse ?? false}
                  onChange={(e) =>
                    onChange({ ...call, saveResponse: e.target.checked })
                  }
                  disabled={readOnly}
                  className="h-3.5 w-3.5 rounded border-input accent-primary"
                />
                {t("apiCallsEditor.saveResponse", "Save Response")}
              </label>
              {call.saveResponse && (
                <input
                  type="text"
                  value={call.responseObjectName ?? ""}
                  onChange={(e) =>
                    onChange({ ...call, responseObjectName: e.target.value })
                  }
                  readOnly={readOnly}
                  placeholder={t(
                    "apiCallsEditor.responseObjectName",
                    "Response Object Name"
                  )}
                  aria-label={t("apiCallsEditor.responseObjectName", "Response Object Name")}
                  aria-invalid={problem === "responseNameMissing" || undefined}
                  aria-describedby={problem === "responseNameMissing" ? responseNameErrorId : undefined}
                  className="h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring aria-[invalid=true]:border-destructive"
                />
              )}
              {problem === "responseNameMissing" && (
                <p id={responseNameErrorId} role="alert" className="text-[11px] text-destructive" data-testid="response-name-missing">
                  {httpCallProblemText(t, problem)}
                </p>
              )}
              {call.saveResponse && (
                <input
                  type="text"
                  value={call.responseHeaderObjectName ?? ""}
                  onChange={(e) =>
                    onChange({
                      ...call,
                      responseHeaderObjectName: e.target.value,
                    })
                  }
                  readOnly={readOnly}
                  placeholder={t(
                    "apiCallsEditor.responseHeaderObjectName",
                    "Response Header Object Name"
                  )}
                  className="h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                />
              )}
              <label className="inline-flex items-center gap-2 text-xs text-foreground">
                <input
                  type="checkbox"
                  checked={call.fireAndForget ?? false}
                  onChange={(e) =>
                    onChange({ ...call, fireAndForget: e.target.checked })
                  }
                  disabled={readOnly}
                  className="h-3.5 w-3.5 rounded border-input accent-primary"
                />
                {t("apiCallsEditor.fireAndForget", "Fire and Forget")}
              </label>
              <CallLimitFields call={call} onChange={onChange} readOnly={readOnly} />
            </div>
          </EditorSection>

          {/* One request per item */}
          <EditorSection
            label={t("apiCallsEditor.forEach", "Repeat for each item")}
            defaultOpen={!!call.forEach}
            toggleTestId="for-each-toggle"
          >
            <ForEachEditor call={call} onChange={onChange} problem={problem} readOnly={readOnly} />
          </EditorSection>

          {/* Pre-Request */}
          <EditorSection
            label={t("apiCallsEditor.preRequest", "Pre-Request")}
            defaultOpen={
              !!(call.preRequest?.propertyInstructions?.length || call.preRequest?.delayBeforeExecutingInMillis || call.preRequest?.batchRequests)
            }
          >
            <PreRequestEditor
              preRequest={call.preRequest}
              fireAndForget={call.fireAndForget === true}
              onChange={(pr) => onChange({ ...call, preRequest: pr })}
              readOnly={readOnly}
            />
          </EditorSection>

          {/* Post-Response */}
          <EditorSection
            label={t("apiCallsEditor.postResponse", "Post-Response")}
            defaultOpen={
              !!(call.postResponse?.propertyInstructions?.length ||
                call.postResponse?.outputBuildInstructions?.length ||
                call.postResponse?.qrBuildInstructions?.length ||
                call.postResponse?.retryApiCallInstruction)
            }
          >
            <PostResponseEditor
              postResponse={call.postResponse}
              onChange={(pr) => onChange({ ...call, postResponse: pr })}
              readOnly={readOnly}
              method={call.request?.method}
            />
          </EditorSection>
        </div>
      )}
    </div>
  );
}

// ─── Discovered Endpoints Panel ──────────────────────────────────────────────

function DiscoveredEndpointsPanel({
  result,
  selected,
  onToggle,
  onToggleGroup,
  readOnly,
}: {
  result: DiscoverEndpointsResult;
  selected: Set<string>;
  onToggle: (key: string) => void;
  onToggleGroup: (group: string, allKeys: string[]) => void;
  readOnly?: boolean;
}) {
  const { t } = useTranslation();

  return (
    <div
      className="space-y-3 rounded-lg border border-border bg-card/50 p-3"
      data-testid="discovered-endpoints-panel"
    >
      <div className="flex items-center justify-between">
        <p className="text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
          {t("apiCallsEditor.discoveredEndpoints", "Discovered Endpoints")} ({result.endpointCount})
        </p>
        <span className="text-[10px] text-muted-foreground">
          {result.title} — {result.baseUrl}
        </span>
      </div>
      {Object.entries(result.groups).map(([groupName, group]) => {
        const groupKeys = group.httpCalls.map(
          (c, i) => `${groupName}::${i}::${c.name}`
        );
        const allSelected = groupKeys.every((k) => selected.has(k));
        const someSelected = groupKeys.some((k) => selected.has(k));

        return (
          <div key={groupName} className="space-y-1">
            <div className="flex items-center gap-2">
              {!readOnly && (
                <button
                  type="button"
                  onClick={() => onToggleGroup(groupName, groupKeys)}
                  className={`h-3.5 w-3.5 rounded border flex items-center justify-center transition-colors ${
                    allSelected
                      ? "bg-primary border-primary text-primary-foreground"
                      : someSelected
                        ? "bg-primary/30 border-primary"
                        : "border-input hover:border-primary"
                  }`}
                  data-testid={`group-toggle-${groupName}`}
                >
                  {allSelected && <Check className="h-2.5 w-2.5" />}
                </button>
              )}
              <span className="text-xs font-semibold text-foreground uppercase tracking-wider">
                {groupName}
              </span>
              <span className="rounded-full bg-primary/10 px-1.5 py-0.5 text-[10px] font-medium text-primary">
                {group.httpCalls.length}
              </span>
            </div>
            <div className="grid gap-1 ps-5">
              {group.httpCalls.map((call, idx) => {
                const key = `${groupName}::${idx}::${call.name}`;
                const isSelected = selected.has(key);
                const method = call.request?.method?.toUpperCase() ?? "GET";
                const methodColor =
                  method === "GET"
                    ? "bg-emerald-100 text-emerald-700 dark:bg-emerald-900/30 dark:text-emerald-400"
                    : method === "POST"
                      ? "bg-blue-100 text-blue-700 dark:bg-blue-900/30 dark:text-blue-400"
                      : method === "PUT"
                        ? "bg-ochre-100 text-ochre-700 dark:bg-ochre-900/30 dark:text-ochre-400"
                        : method === "DELETE"
                          ? "bg-red-100 text-red-700 dark:bg-red-900/30 dark:text-red-400"
                          : "bg-muted text-muted-foreground";

                return (
                  <label
                    key={key}
                    className={`group flex items-center gap-2 rounded-md border px-2.5 py-1.5 transition-colors cursor-pointer ${
                      isSelected
                        ? "border-primary/30 bg-primary/5"
                        : "border-border/50 bg-background hover:border-border"
                    }`}
                    data-testid="discovered-endpoint-item"
                  >
                    {!readOnly && (
                      <input
                        type="checkbox"
                        checked={isSelected}
                        onChange={() => onToggle(key)}
                        className="h-3.5 w-3.5 rounded border-input accent-primary"
                      />
                    )}
                    <span
                      className={`inline-flex rounded px-1.5 py-0.5 text-[10px] font-bold tracking-wider ${methodColor}`}
                    >
                      {method}
                    </span>
                    <span className="font-mono text-xs text-foreground">
                      {call.request?.path ?? ""}
                    </span>
                    {call.description && (
                      <span className="text-[10px] text-muted-foreground truncate">
                        — {call.description}
                      </span>
                    )}
                  </label>
                );
              })}
            </div>
          </div>
        );
      })}
    </div>
  );
}

// ─── Main Component ──────────────────────────────────────────────────────────

export interface ApiCallsEditorProps {
  data: HttpCallsConfig;
  onChange: (data: HttpCallsConfig) => void;
  readOnly?: boolean;
}

export function ApiCallsEditor({
  data,
  onChange,
  readOnly,
}: ApiCallsEditorProps) {
  const { t } = useTranslation();
  const descriptionId = useId();

  // Discovery state
  const [specUrl, setSpecUrl] = useState("");
  const [authHeaderRef, setAuthHeaderRef] = useState("");
  const [discoveryResult, setDiscoveryResult] =
    useState<DiscoverEndpointsResult | null>(null);
  const [isDiscovering, setIsDiscovering] = useState(false);
  const [discoveryError, setDiscoveryError] = useState<string | null>(null);
  const [hasDiscovered, setHasDiscovered] = useState(false);
  const [selected, setSelected] = useState<Set<string>>(new Set());
  const [showReplaceConfirm, setShowReplaceConfirm] = useState(false);

  const specUrlValid = specUrl.trim().length > 0 && isValidUrl(specUrl.trim());
  // Blank is valid — most specs are public and discovery never needs a live
  // credential anyway. It is a non-blank literal that must be refused.
  const authRefValid = !authHeaderRef.trim() || isAuthReference(authHeaderRef);

  const handleDiscover = useCallback(async () => {
    if (!specUrlValid || !authRefValid) return;
    setIsDiscovering(true);
    setDiscoveryError(null);
    setDiscoveryResult(null);
    setSelected(new Set());
    try {
      const result = await discoverEndpoints(specUrl, "", authHeaderRef);
      setDiscoveryResult(result);
      // Select all by default, using collision-safe keys
      const allKeys = new Set<string>();
      for (const [groupName, group] of Object.entries(result.groups)) {
        group.httpCalls.forEach((call, i) => {
          allKeys.add(`${groupName}::${i}::${call.name}`);
        });
      }
      setSelected(allKeys);
      setHasDiscovered(true);
    } catch (err: unknown) {
      const msg =
        err instanceof LiteralCredentialError
          ? t(
              "apiCallsEditor.authRefLiteral",
              "Enter a reference such as ${vault:my-key}, not the key itself. The key never leaves the vault.",
            )
          : err && typeof err === "object" && "message" in err
            ? String((err as { message: string }).message)
            : t("apiCallsEditor.discoveryError", "Could not parse OpenAPI spec");
      setDiscoveryError(msg);
      setHasDiscovered(true);
    } finally {
      setIsDiscovering(false);
    }
  }, [specUrl, specUrlValid, authHeaderRef, authRefValid, t]);

  const toggleEndpoint = useCallback((key: string) => {
    setSelected((prev) => {
      const next = new Set(prev);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      return next;
    });
  }, []);

  const toggleGroup = useCallback(
    (_group: string, allKeys: string[]) => {
      setSelected((prev) => {
        const next = new Set(prev);
        const allSelected = allKeys.every((k) => next.has(k));
        if (allSelected) {
          allKeys.forEach((k) => next.delete(k));
        } else {
          allKeys.forEach((k) => next.add(k));
        }
        return next;
      });
    },
    []
  );

  const getSelectedCalls = useCallback((): HttpCall[] => {
    if (!discoveryResult) return [];
    const calls: HttpCall[] = [];
    for (const [groupName, group] of Object.entries(discoveryResult.groups)) {
      group.httpCalls.forEach((call, i) => {
        if (selected.has(`${groupName}::${i}::${call.name}`)) {
          calls.push(call);
        }
      });
    }
    return calls;
  }, [discoveryResult, selected]);

  // One identity per call, so that what a call's editor holds (a draft not yet
  // valid) stays with that call when another one is removed.
  const [callKeys, setCallKeys] = useState<number[]>([]);
  const callCount = (data.httpCalls ?? []).length;
  if (callKeys.length !== callCount) {
    const next = callKeys.slice(0, callCount);
    for (let key = Math.max(-1, ...callKeys) + 1; next.length < callCount; key++) next.push(key);
    setCallKeys(next);
  }

  const handleImportAppend = useCallback(() => {
    const calls = getSelectedCalls();
    if (calls.length === 0) return;
    const updated: HttpCallsConfig = {
      ...data,
      httpCalls: [...(data.httpCalls ?? []), ...calls],
    };
    // Auto-fill targetServerUrl from discovered baseUrl if empty
    if (!data.targetServerUrl && discoveryResult?.baseUrl) {
      updated.targetServerUrl = discoveryResult.baseUrl;
    }
    onChange(updated);
    setDiscoveryResult(null);
    setHasDiscovered(false);
    setSpecUrl("");
  }, [getSelectedCalls, data, onChange, discoveryResult]);

  const handleImportReplace = useCallback(() => {
    const calls = getSelectedCalls();
    if (calls.length === 0) return;
    // Ask for confirmation if there are existing calls
    if ((data.httpCalls ?? []).length > 0 && !showReplaceConfirm) {
      setShowReplaceConfirm(true);
      return;
    }
    const updated: HttpCallsConfig = {
      ...data,
      httpCalls: calls,
    };
    // Other calls altogether: none of the editors on screen belongs to one of them.
    setCallKeys((keys) => calls.map((_, i) => Math.max(-1, ...keys) + 1 + i));
    if (!data.targetServerUrl && discoveryResult?.baseUrl) {
      updated.targetServerUrl = discoveryResult.baseUrl;
    }
    onChange(updated);
    setDiscoveryResult(null);
    setHasDiscovered(false);
    setSpecUrl("");
    setShowReplaceConfirm(false);
  }, [getSelectedCalls, data, onChange, discoveryResult, showReplaceConfirm]);

  const addCall = useCallback(() => {
    const newCall: HttpCall = {
      name: "",
      actions: [],
      request: {
        path: "",
        method: "GET",
        headers: {},
        queryParams: {},
        contentType: "application/json",
        body: "",
      },
    };
    onChange({ ...data, httpCalls: [...(data.httpCalls ?? []), newCall] });
  }, [data, onChange]);

  return (
    <div className="space-y-6" data-testid="apicalls-editor">
      {/* Target Server URL */}
      <div>
        <label className="mb-1.5 block text-sm font-medium text-foreground">
          <Globe className="me-1.5 inline h-4 w-4 text-primary" />
          {t("apiCallsEditor.targetServerUrl", "Target Server URL")}
        </label>
        <input aria-label={t("apiCallsEditor.targetServerUrl", "Target Server URL")}
          type="text"
          value={data.targetServerUrl ?? ""}
          onChange={(e) =>
            onChange({ ...data, targetServerUrl: e.target.value })
          }
          readOnly={readOnly}
          placeholder={t(
            "apiCallsEditor.targetServerUrlPlaceholder",
            "https://api.example.com"
          )}
          className="h-9 w-full rounded-lg border border-input bg-background px-3 text-sm font-mono text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
          data-testid="server-url-input"
        />
      </div>

      {/* What this group of calls is for */}
      <div>
        <label htmlFor={descriptionId} className="mb-1.5 block text-sm font-medium text-foreground">
          {t("apiCallsEditor.groupDescription", "What these calls are for")}
        </label>
        <input
          id={descriptionId}
          type="text"
          value={data.description ?? ""}
          onChange={(e) => onChange({ ...data, description: e.target.value || undefined })}
          readOnly={readOnly}
          aria-describedby={`${descriptionId}-hint`}
          className="h-9 w-full rounded-lg border border-input bg-background px-3 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
          data-testid="group-description-input"
        />
        <p id={`${descriptionId}-hint`} className="mt-1 text-[11px] text-muted-foreground">
          {t(
            "apiCallsEditor.groupDescriptionHint",
            "Optional, one line. Helps a model that loads its tools on demand find this group; without it the model sees the call names.",
          )}
        </p>
      </div>

      {/* OpenAPI Discovery */}
      {!readOnly && (
        <div className="space-y-3 rounded-xl border border-dashed border-primary/30 bg-primary/5 p-4">
          <label className="mb-1 block text-sm font-medium text-foreground">
            <FileDown className="me-1.5 inline h-4 w-4 text-primary" />
            {t("apiCallsEditor.openApiSpecUrl", "Import from OpenAPI Spec")}
          </label>
          <div className="flex gap-2">
            <input
              type="url"
              value={specUrl}
              onChange={(e) => setSpecUrl(e.target.value)}
              placeholder={t(
                "apiCallsEditor.specUrlPlaceholder",
                "https://api.example.com/openapi.json"
              )}
              className="h-8 flex-1 rounded-md border border-input bg-background px-3 font-mono text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
              data-testid="spec-url-input"
              onKeyDown={(e) => {
                if (e.key === "Enter" && specUrlValid && !isDiscovering) {
                  e.preventDefault();
                  handleDiscover();
                }
              }}
            />
            <button
              type="button"
              onClick={handleDiscover}
              disabled={isDiscovering || !specUrlValid || !authRefValid}
              title={specUrl.trim() && !specUrlValid ? t("apiCallsEditor.invalidUrl", "Enter a valid http:// or https:// URL") : undefined}
              className="inline-flex h-8 items-center gap-1.5 rounded-md bg-primary px-3 text-xs font-medium text-primary-foreground transition-colors hover:bg-primary/90 disabled:opacity-50 disabled:cursor-not-allowed"
              data-testid="discover-endpoints-btn"
            >
              {isDiscovering ? (
                <Loader2 className="h-3.5 w-3.5 animate-spin" />
              ) : (
                <Search className="h-3.5 w-3.5" />
              )}
              {isDiscovering
                ? t("apiCallsEditor.discovering", "Parsing…")
                : t("apiCallsEditor.discoverEndpoints", "Discover Endpoints")}
            </button>
          </div>

          {/*
            A reference, never the key. EDDI matches this by prefix, so the
            reference has to come first and the referenced secret must hold the
            complete header value — "Bearer " included. Saying so here is
            cheaper than a 400 that reads like the spec was unparseable.
          */}
          <div>
            <input
              type="text"
              value={authHeaderRef}
              onChange={(e) => setAuthHeaderRef(e.target.value)}
              placeholder={t(
                "apiCallsEditor.authHeaderRefPlaceholder",
                "Optional — ${vault:my-api-key} for a spec behind auth",
              )}
              // A reference, and so is the example in the placeholder.
              dir="ltr"
              aria-invalid={!authRefValid}
              aria-label={t(
                "apiCallsEditor.authHeaderRefLabel",
                "Authorization header reference",
              )}
              className={`h-8 w-full rounded-md border bg-background px-3 font-mono text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring ${
                authRefValid ? "border-input" : "border-destructive"
              }`}
              data-testid="auth-header-ref-input"
            />
            <p
              className={`mt-1 text-xs ${authRefValid ? "text-muted-foreground" : "text-destructive"}`}
              data-testid="auth-header-ref-hint"
            >
              {authRefValid
                ? t(
                    "apiCallsEditor.authHeaderRefHint",
                    "A vault reference, resolved when the call runs. The stored secret must be the whole header value, including any Bearer prefix.",
                  )
                : isolateReferences(t(
                    "apiCallsEditor.authHeaderRefInvalid",
                    "Must start with ${vault:…}, ${vars:…} or ${caller:…}. Pasting the key itself would put it in the request URL and every log along the way.",
                  ))}
            </p>
          </div>

          {/* Discovery loading */}
          {isDiscovering && (
            <div
              className="flex items-center gap-2 rounded-lg border border-border bg-card/50 px-3 py-4 text-xs text-muted-foreground"
              data-testid="discovery-loading"
            >
              <Loader2 className="h-4 w-4 animate-spin text-primary" />
              {t("apiCallsEditor.discovering", "Parsing…")}
            </div>
          )}

          {/* Discovery error */}
          {discoveryError && (
            <div
              className="flex items-center gap-2 rounded-lg border border-destructive/30 bg-destructive/5 px-3 py-3"
              data-testid="discovery-error"
            >
              <AlertCircle className="h-4 w-4 shrink-0 text-destructive" />
              <p className="flex-1 text-xs text-destructive">
                {isolateReferences(discoveryError)}
              </p>
              <button
                type="button"
                onClick={handleDiscover}
                className="inline-flex items-center gap-1 rounded px-2 py-1 text-xs font-medium text-destructive hover:bg-destructive/10 transition-colors"
              >
                <RefreshCw className="h-3 w-3" />
                {t("apiCallsEditor.retry", "Retry")}
              </button>
            </div>
          )}

          {/* No endpoints found */}
          {!isDiscovering &&
            hasDiscovered &&
            !discoveryError &&
            !discoveryResult && (
              <div
                className="rounded-lg border border-border bg-card/50 px-3 py-4 text-center text-xs text-muted-foreground"
                data-testid="discovery-empty"
              >
                {t(
                  "apiCallsEditor.noEndpointsFound",
                  "No endpoints found in the spec"
                )}
              </div>
            )}

          {/* Discovered endpoints */}
          {discoveryResult && (
            <>
              <DiscoveredEndpointsPanel
                result={discoveryResult}
                selected={selected}
                onToggle={toggleEndpoint}
                onToggleGroup={toggleGroup}
                readOnly={readOnly}
              />
              {/* Import buttons */}
              <div className="flex items-center gap-2">
                <span className="text-[10px] text-muted-foreground">
                  {selected.size}{" "}
                  {t("apiCallsEditor.selectedCount", "selected")}
                </span>
                <div className="flex-1" />
                <button
                  type="button"
                  onClick={handleImportAppend}
                  disabled={selected.size === 0}
                  className="inline-flex items-center gap-1.5 rounded-md border border-primary/50 px-3 py-1.5 text-xs font-medium text-primary transition-colors hover:bg-primary/10 disabled:opacity-50"
                  data-testid="import-append-btn"
                >
                  <Plus className="h-3 w-3" />
                  {t("apiCallsEditor.importAppend", "Append to Calls")}
                </button>
                <button
                  type="button"
                  onClick={handleImportReplace}
                  disabled={selected.size === 0}
                  className="inline-flex items-center gap-1.5 rounded-md bg-primary px-3 py-1.5 text-xs font-medium text-primary-foreground transition-colors hover:bg-primary/90 disabled:opacity-50"
                  data-testid="import-replace-btn"
                >
                  <FileDown className="h-3 w-3" />
                  {t("apiCallsEditor.importReplace", "Replace All Calls")}
                </button>
              </div>

              {/* Replace confirmation inline */}
              {showReplaceConfirm && (
                <div
                  className="flex items-center gap-2 rounded-lg border border-warn-500/40 bg-warn-500/10 px-3 py-2.5"
                  data-testid="replace-confirm"
                >
                  <ShieldAlert className="h-4 w-4 shrink-0 text-warn-600 dark:text-warn-400" />
                  <p className="flex-1 text-xs text-warn-700 dark:text-warn-300">
                    {/* i18next interpolation, not a template literal: baking the
                        count into the FALLBACK means any locale that translates
                        this key loses the number entirely. */}
                    {t(
                      "apiCallsEditor.replaceConfirmMessage",
                      "This will replace {{count}} existing call(s). Are you sure?",
                      { count: (data.httpCalls ?? []).length }
                    )}
                  </p>
                  <button
                    type="button"
                    onClick={() => setShowReplaceConfirm(false)}
                    className="rounded px-2 py-1 text-xs font-medium text-warn-700 dark:text-warn-300 hover:bg-warn-500/20 transition-colors"
                  >
                    {t("common.cancel", "Cancel")}
                  </button>
                  <button
                    type="button"
                    onClick={handleImportReplace}
                    className="rounded bg-warn-600 px-2.5 py-1 text-xs font-medium text-white hover:bg-warn-700 transition-colors"
                    data-testid="replace-confirm-yes"
                  >
                    {t("apiCallsEditor.confirmReplace", "Yes, Replace All")}
                  </button>
                </div>
              )}
            </>
          )}
        </div>
      )}

      {/* Calls list */}
      <div className="space-y-4">
        <div className="flex items-center justify-between">
          <h3 className="flex items-center gap-2 text-sm font-semibold text-foreground">
            <Globe className="h-4 w-4 text-primary" />
            {t("apiCallsEditor.calls", "HTTP Calls")}
          </h3>
          {!readOnly && (
            <button
              type="button"
              onClick={addCall}
              className="inline-flex items-center gap-1.5 rounded-lg border border-dashed border-muted-foreground/40 px-3 py-1.5 text-xs font-medium text-muted-foreground transition-colors hover:border-primary hover:text-primary"
              data-testid="add-call-btn"
            >
              <Plus className="h-3.5 w-3.5" />
              {t("apiCallsEditor.addCall", "Add HTTP Call")}
            </button>
          )}
        </div>

        {(data.httpCalls ?? []).length === 0 && (
          <div className="rounded-lg border border-dashed py-8 text-center text-sm text-muted-foreground">
            {t("apiCallsEditor.noCalls", "No HTTP calls configured")}
          </div>
        )}

        {(data.httpCalls ?? []).map((call, ci) => (
          <HttpCallEditor
            key={callKeys[ci] ?? `new-${ci}`}
            call={call}
            actionSuggestions={[...new Set((data.httpCalls ?? []).flatMap((c) => c.actions ?? []))]}
            onChange={(updated) => {
              const calls = [...(data.httpCalls ?? [])];
              calls[ci] = updated;
              onChange({ ...data, httpCalls: calls });
            }}
            onRemove={() => {
              setCallKeys(callKeys.filter((_, j) => j !== ci));
              onChange({
                ...data,
                httpCalls: (data.httpCalls ?? []).filter((_, j) => j !== ci),
              });
            }}
            readOnly={readOnly}
          />
        ))}
      </div>
    </div>
  );
}
