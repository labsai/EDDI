import { useId, useState, type ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { Plus, Trash2 } from "lucide-react";
import { cn } from "../../lib/utils";
import { NumberInput } from "./number-input";
import { useReportInvalid } from "./editor-validity";
import {
  MAX_FOR_EACH_CONCURRENCY,
  httpCallProblemText,
  ON_ITEM_FAILURE_VALUES,
  UNKNOWN_FIELDS_VALUES,
  newBatchInstruction,
  type HttpCallProblem,
} from "./apicalls-validation";
import type { BatchRequestInstruction, ForEachInstruction, HttpCall } from "./apicalls-types";

/**
 * The parts of an HTTP call most authors never need: limits, one request per
 * item, and the checks on what a model may pass to the call. Each field shows
 * what happens when it stays empty, and an untouched field writes nothing.
 */

const inputCls =
  "h-7 w-full rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60 aria-[invalid=true]:border-destructive";

interface ControlProps {
  id: string;
  "aria-describedby": string | undefined;
  "aria-invalid": true | undefined;
}

/** A labelled control with its explanation, or its problem, tied to it. */
function SettingField({
  label,
  hint,
  error,
  className,
  children,
}: {
  label: string;
  hint?: ReactNode;
  error?: string | null;
  className?: string;
  children: (control: ControlProps) => ReactNode;
}) {
  const id = useId();
  const noteId = `${id}-note`;
  return (
    <div className={cn("space-y-1", className)}>
      <label htmlFor={id} className="block text-xs font-medium text-muted-foreground">
        {label}
      </label>
      {children({
        id,
        "aria-describedby": hint || error ? noteId : undefined,
        "aria-invalid": error ? true : undefined,
      })}
      {(hint || error) && (
        <div id={noteId} className="space-y-0.5 text-[11px] leading-relaxed">
          {error && (
            <p role="alert" className="text-destructive">
              {error}
            </p>
          )}
          {hint && <p className="text-muted-foreground">{hint}</p>}
        </div>
      )}
    </div>
  );
}

// ─── Limits ──────────────────────────────────────────────────────────────────

export function CallLimitFields({
  call,
  onChange,
  readOnly,
}: {
  call: HttpCall;
  onChange: (call: HttpCall) => void;
  readOnly?: boolean;
}) {
  const { t } = useTranslation();
  return (
    <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
      <SettingField
        label={t("apiCallsEditor.timeoutMs", "Timeout (ms)")}
        hint={t("apiCallsEditor.timeoutHint", "How long to wait for an answer. Empty uses the deployment default (30000 unless changed).")}
      >
        {(c) => (
          <NumberInput
            {...c}
            integer
            min={1}
            value={call.timeoutInMillis}
            onChange={(v) => onChange({ ...call, timeoutInMillis: v })}
            readOnly={readOnly}
            className={inputCls}
            data-testid="call-timeout"
          />
        )}
      </SettingField>
      <SettingField
        label={t("apiCallsEditor.maxResponseSize", "Response kept in memory (bytes)")}
        hint={t(
          "apiCallsEditor.maxResponseSizeHint",
          "A longer response is cut at this size, the call does not fail. Empty uses the deployment default (2000000 unless changed).",
        )}
      >
        {(c) => (
          <NumberInput
            {...c}
            integer
            min={1}
            value={call.maxResponseSizeInBytes}
            onChange={(v) => onChange({ ...call, maxResponseSizeInBytes: v })}
            readOnly={readOnly}
            className={inputCls}
            data-testid="call-max-response-size"
          />
        )}
      </SettingField>
    </div>
  );
}

// ─── Query parameters that may stay out ──────────────────────────────────────

export function OptionalQueryParams({
  names,
  optional,
  onChange,
  readOnly,
}: {
  names: readonly string[];
  optional: readonly string[];
  onChange: (optional: string[] | undefined) => void;
  readOnly?: boolean;
}) {
  const { t } = useTranslation();
  const hintId = useId();
  if (names.length === 0) return null;
  const toggle = (name: string, on: boolean) => {
    const next = on ? [...optional, name] : optional.filter((n) => n !== name);
    onChange(next.length > 0 ? next : undefined);
  };
  return (
    <fieldset className="mt-2" aria-describedby={hintId} data-testid="optional-query-params">
      <legend className="text-xs font-medium text-muted-foreground">
        {t("apiCallsEditor.optionalQueryParams", "Leave out when empty")}
      </legend>
      <div className="mt-1 flex flex-wrap gap-x-4 gap-y-1">
        {names.map((name) => (
          <label key={name} className="inline-flex items-center gap-1.5 text-xs text-foreground">
            <input
              type="checkbox"
              checked={optional.includes(name)}
              onChange={(e) => toggle(name, e.target.checked)}
              disabled={readOnly}
              className="h-3.5 w-3.5 rounded border-input accent-primary"
            />
            <span className="font-mono break-all">{name}</span>
          </label>
        ))}
      </div>
      <p id={hintId} className="mt-1 text-[11px] text-muted-foreground">
        {t(
          "apiCallsEditor.optionalQueryParamsHint",
          "A ticked parameter is not sent when it has no value, so the API uses its own default. Otherwise it is sent empty.",
        )}
      </p>
    </fieldset>
  );
}

// ─── One request per item ────────────────────────────────────────────────────

/** The list, the item name and the filter: the same three fields in both loops. */
function LoopFields({
  value,
  onChange,
  readOnly,
  defaultItemName,
  pathError,
  testId,
}: {
  value: ForEachInstruction | BatchRequestInstruction;
  onChange: (patch: Pick<ForEachInstruction, "pathToTargetArray" | "iterationObjectName" | "templateFilterExpression">) => void;
  readOnly?: boolean;
  defaultItemName: string;
  pathError?: string | null;
  testId: string;
}) {
  const { t } = useTranslation();
  const item = value.iterationObjectName || defaultItemName;
  return (
    <>
      <SettingField
        label={t("apiCallsEditor.loopPath", "List to go through")}
        hint={t("apiCallsEditor.loopPathHint", "Where the list is, as a path without braces, for example properties.orders.")}
        error={pathError}
      >
        {(c) => (
          <input
            {...c}
            type="text"
            value={value.pathToTargetArray ?? ""}
            onChange={(e) => onChange({ pathToTargetArray: e.target.value })}
            readOnly={readOnly}
            placeholder="properties.orders"
            className={cn(inputCls, "font-mono")}
            data-testid={`${testId}-path`}
          />
        )}
      </SettingField>
      <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
        <SettingField
          label={t("apiCallsEditor.loopItemName", "Name of one item")}
          hint={t("apiCallsEditor.loopItemNameHint", "Use it in the path, headers and body, for example {{example}}.", {
            example: `{${item}.id}`,
          })}
        >
          {(c) => (
            <input
              {...c}
              type="text"
              value={value.iterationObjectName ?? ""}
              onChange={(e) => onChange({ iterationObjectName: e.target.value || undefined })}
              readOnly={readOnly}
              placeholder={defaultItemName}
              className={cn(inputCls, "font-mono")}
              data-testid={`${testId}-item-name`}
            />
          )}
        </SettingField>
        <SettingField
          label={t("apiCallsEditor.loopFilter", "Only items where")}
          hint={t("apiCallsEditor.loopFilterHint", "A condition without braces, for example {{example}}. Empty takes every item.", {
            example: `${item}.active`,
          })}
        >
          {(c) => (
            <input
              {...c}
              type="text"
              value={value.templateFilterExpression ?? ""}
              onChange={(e) => onChange({ templateFilterExpression: e.target.value || undefined })}
              readOnly={readOnly}
              className={cn(inputCls, "font-mono")}
              data-testid={`${testId}-filter`}
            />
          )}
        </SettingField>
      </div>
    </>
  );
}

function RemoveButton({ label, onClick, testId }: { label: string; onClick: () => void; testId: string }) {
  return (
    <button
      type="button"
      onClick={onClick}
      className="inline-flex items-center gap-1 rounded px-2 py-1 text-xs text-muted-foreground transition-colors hover:text-destructive"
      data-testid={testId}
    >
      <Trash2 className="h-3 w-3" aria-hidden="true" />
      {label}
    </button>
  );
}

function AddButton({ label, onClick, testId }: { label: string; onClick: () => void; testId: string }) {
  return (
    <button
      type="button"
      onClick={onClick}
      className="inline-flex items-center gap-1 rounded px-2 py-1 text-xs text-muted-foreground transition-colors hover:text-foreground"
      data-testid={testId}
    >
      <Plus className="h-3 w-3" aria-hidden="true" />
      {label}
    </button>
  );
}

/** `forEach`: run the call once per item and collect every answer. */
export function ForEachEditor({
  call,
  onChange,
  problem,
  readOnly,
}: {
  call: HttpCall;
  onChange: (call: HttpCall) => void;
  problem: HttpCallProblem | null;
  readOnly?: boolean;
}) {
  const { t } = useTranslation();
  const forEach = call.forEach;
  const intro = (
    <p className="text-[11px] leading-relaxed text-muted-foreground">
      {t(
        "apiCallsEditor.forEachIntro",
        "Sends the request once for every item of a list and collects all answers in one list, under the response object name.",
      )}
    </p>
  );

  if (!forEach) {
    return (
      <div className="space-y-1" data-testid="for-each-editor">
        {intro}
        {readOnly ? (
          <p className="text-xs italic text-muted-foreground">
            {t("apiCallsEditor.forEachOff", "Off: the request is sent once.")}
          </p>
        ) : (
          <AddButton
            label={t("apiCallsEditor.addForEach", "Repeat for each item")}
            onClick={() => onChange({ ...call, forEach: { pathToTargetArray: "", iterationObjectName: "item" } })}
            testId="add-for-each"
          />
        )}
      </div>
    );
  }

  const set = (patch: Partial<ForEachInstruction>) => onChange({ ...call, forEach: { ...forEach, ...patch } });
  const errorIf = (p: HttpCallProblem) => (problem === p ? httpCallProblemText(t, p) : null);
  const conflict = errorIf("forEachFireAndForget") ?? errorIf("forEachBatch");
  const onFailure = (forEach.onItemFailure ?? "").trim().toLowerCase();

  return (
    <div className="space-y-3 rounded-lg border border-border/60 bg-card/50 p-3" data-testid="for-each-editor">
      {intro}
      {conflict && (
        <p role="alert" className="text-xs text-destructive" data-testid="for-each-conflict">
          {conflict}
        </p>
      )}
      <LoopFields
        value={forEach}
        onChange={set}
        readOnly={readOnly}
        defaultItemName="item"
        pathError={errorIf("forEachPathMissing")}
        testId="for-each"
      />
      <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
        <SettingField
          label={t("apiCallsEditor.maxItems", "Most items")}
          hint={t(
            "apiCallsEditor.maxItemsHint",
            "With a longer list nothing is sent and the call fails. Empty uses the deployment default (100 unless changed).",
          )}
        >
          {(c) => (
            <NumberInput
              {...c}
              integer
              min={1}
              value={forEach.maxItems}
              onChange={(v) => set({ maxItems: v })}
              readOnly={readOnly}
              className={inputCls}
              data-testid="for-each-max-items"
            />
          )}
        </SettingField>
        <SettingField
          label={t("apiCallsEditor.maxConcurrency", "Requests at once")}
          hint={t("apiCallsEditor.maxConcurrencyHint", "1 to {{max}}. Empty sends one after another.", {
            max: MAX_FOR_EACH_CONCURRENCY,
          })}
          error={errorIf("forEachConcurrency")}
        >
          {(c) => (
            <NumberInput
              {...c}
              integer
              min={1}
              max={MAX_FOR_EACH_CONCURRENCY}
              value={forEach.maxConcurrency}
              onChange={(v) => set({ maxConcurrency: v })}
              readOnly={readOnly}
              className={inputCls}
              data-testid="for-each-max-concurrency"
            />
          )}
        </SettingField>
        <SettingField
          label={t("apiCallsEditor.onItemFailure", "When an item fails")}
          hint={t("apiCallsEditor.onItemFailureHint", "Either way the other items are still sent and their answers kept.")}
          error={errorIf("forEachOnItemFailure")}
        >
          {(c) => (
            <select
              {...c}
              value={onFailure}
              onChange={(e) => set({ onItemFailure: e.target.value || undefined })}
              disabled={readOnly}
              className={inputCls}
              data-testid="for-each-on-item-failure"
            >
              <option value="">{t("apiCallsEditor.onItemFailureDefault", "Default (note it and go on)")}</option>
              <option value="continue">{t("apiCallsEditor.onItemFailureContinue", "Note it and go on")}</option>
              <option value="fail">{t("apiCallsEditor.onItemFailureFail", "Fail the step at the end")}</option>
              {onFailure !== "" && !(ON_ITEM_FAILURE_VALUES as readonly string[]).includes(onFailure) && (
                <option value={onFailure}>{forEach.onItemFailure}</option>
              )}
            </select>
          )}
        </SettingField>
        <SettingField
          label={t("apiCallsEditor.maxTotalSize", "All answers together (bytes)")}
          hint={t(
            "apiCallsEditor.maxTotalSizeHint",
            "Past this size later items keep only their status. Empty allows as much as one response.",
          )}
        >
          {(c) => (
            <NumberInput
              {...c}
              integer
              min={1}
              value={forEach.maxTotalResponseSizeInBytes}
              onChange={(v) => set({ maxTotalResponseSizeInBytes: v })}
              readOnly={readOnly}
              className={inputCls}
              data-testid="for-each-max-total-size"
            />
          )}
        </SettingField>
      </div>
      {!call.saveResponse && (
        <p className="text-[11px] text-warn-700 dark:text-warn-300" data-testid="for-each-not-saved">
          {t("apiCallsEditor.forEachNotSaved", "Save Response is off, so only each item's status is available, not its answer.")}
        </p>
      )}
      {!readOnly && (
        <RemoveButton
          label={t("apiCallsEditor.removeForEach", "Send the request only once")}
          onClick={() => onChange({ ...call, forEach: undefined })}
          testId="remove-for-each"
        />
      )}
    </div>
  );
}

/** `preRequest.batchRequests`: one background request per item, answers discarded. */
export function BatchRequestsEditor({
  batch,
  onChange,
  fireAndForget,
  readOnly,
}: {
  batch: BatchRequestInstruction | null | undefined;
  onChange: (batch: BatchRequestInstruction | undefined) => void;
  /** The engine reads the instruction only on a fire-and-forget call. */
  fireAndForget: boolean;
  readOnly?: boolean;
}) {
  const { t } = useTranslation();
  if (!batch) {
    // Offered only where it does something: any other call ignores it.
    if (!fireAndForget || readOnly) return null;
    return (
      <div>
        <AddButton
          label={t("apiCallsEditor.addBatch", "Send one background request per item")}
          onClick={() => onChange(newBatchInstruction())}
          testId="add-batch"
        />
      </div>
    );
  }
  const set = (patch: Partial<BatchRequestInstruction>) => onChange({ ...batch, ...patch });
  return (
    <div className="space-y-3 rounded-lg border border-border/60 bg-card/50 p-3" data-testid="batch-editor">
      <p className="text-[11px] leading-relaxed text-muted-foreground">
        {t(
          "apiCallsEditor.batchIntro",
          "Sends one request per item of a list in the background. The answers are not kept: use Repeat for each item to collect them.",
        )}
      </p>
      {!fireAndForget && (
        <p role="alert" className="text-xs text-warn-700 dark:text-warn-300" data-testid="batch-ignored">
          {t("apiCallsEditor.batchIgnored", "Ignored while Fire and Forget is off: the call sends one request.")}
        </p>
      )}
      <LoopFields value={batch} onChange={set} readOnly={readOnly} defaultItemName="obj" testId="batch" />
      <SettingField
        label={t("apiCallsEditor.maxItems", "Most items")}
        hint={t(
          "apiCallsEditor.maxItemsHint",
          "With a longer list nothing is sent and the call fails. Empty uses the deployment default (100 unless changed).",
        )}
      >
        {(c) => (
          <NumberInput
            {...c}
            integer
            min={1}
            value={batch.maxBatchSize}
            onChange={(v) => set({ maxBatchSize: v })}
            readOnly={readOnly}
            className={inputCls}
            data-testid="batch-max-size"
          />
        )}
      </SettingField>
      <label className="flex items-start gap-2 text-xs text-foreground">
        <input
          type="checkbox"
          checked={batch.executeCallsSequentially === true}
          onChange={(e) => set({ executeCallsSequentially: e.target.checked || undefined })}
          disabled={readOnly}
          className="mt-0.5 h-3.5 w-3.5 rounded border-input accent-primary"
          data-testid="batch-sequential"
        />
        {t("apiCallsEditor.batchSequential", "Wait for each answer before sending the next (off by default)")}
      </label>
      {!readOnly && (
        <RemoveButton
          label={t("apiCallsEditor.removeBatch", "Remove the batch")}
          onClick={() => onChange(undefined)}
          testId="remove-batch"
        />
      )}
    </div>
  );
}

// ─── What a model may pass ───────────────────────────────────────────────────

/** A JSON object, `undefined` for empty text, or the reason it is neither. */
function parseSchema(text: string): { ok: true; value: Record<string, unknown> | undefined } | { ok: false } {
  if (text.trim() === "") return { ok: true, value: undefined };
  try {
    const parsed: unknown = JSON.parse(text);
    if (typeof parsed === "object" && parsed !== null && !Array.isArray(parsed)) {
      return { ok: true, value: parsed as Record<string, unknown> };
    }
  } catch {
    // Reported below like any other text that is not an object.
  }
  return { ok: false };
}

function formatSchema(schema: HttpCall["argumentSchema"]): string {
  return schema ? JSON.stringify(schema, null, 2) : "";
}

/**
 * The text of a call's argument schema. Held by the call's editor, not by the
 * collapsible section that shows it: closing the section must neither drop what
 * was typed nor the report that it cannot be saved.
 */
export function useArgumentSchemaDraft(call: HttpCall, onChange: (call: HttpCall) => void) {
  const { t } = useTranslation();
  const stored = formatSchema(call.argumentSchema);
  const [draft, setDraft] = useState(stored);
  // The stored schema this draft belongs to: when it changes by any other way
  // than typing here (a reset, a version switch) the text follows it.
  const [seen, setSeen] = useState(stored);
  if (seen !== stored) {
    setSeen(stored);
    setDraft(stored);
  }
  const error = parseSchema(draft).ok
    ? null
    : t("apiCallsEditor.argumentSchemaInvalid", "This is not a JSON object. Fix it or empty the field before saving.");
  useReportInvalid(error, "argument-schema");

  const edit = (text: string) => {
    setDraft(text);
    const parsed = parseSchema(text);
    if (!parsed.ok) return;
    setSeen(formatSchema(parsed.value));
    onChange({ ...call, argumentSchema: parsed.value });
  };

  return { draft, error, edit };
}

/** `argumentSchema`, `unknownFields` and `escapeToolArguments`. */
export function ToolArgumentFields({
  call,
  onChange,
  schema,
  problem,
  readOnly,
}: {
  schema: ReturnType<typeof useArgumentSchemaDraft>;
  call: HttpCall;
  onChange: (call: HttpCall) => void;
  problem: HttpCallProblem | null;
  readOnly?: boolean;
}) {
  const { t } = useTranslation();
  const unknown = (call.unknownFields ?? "").trim().toLowerCase();
  const hasSchema = !!call.argumentSchema;

  return (
    <div className="space-y-3" data-testid="tool-argument-fields">
      <SettingField
        label={t("apiCallsEditor.argumentSchema", "Argument schema (JSON Schema)")}
        hint={t(
          "apiCallsEditor.argumentSchemaHint",
          "Describes the arguments a model may pass. A call that does not fit is refused before anyone is asked to approve it. Empty checks nothing and treats every argument as text.",
        )}
        error={schema.error}
      >
        {(c) => (
          <textarea
            {...c}
            rows={6}
            value={schema.draft}
            onChange={(e) => schema.edit(e.target.value)}
            readOnly={readOnly}
            spellCheck={false}
            placeholder={'{"type": "object", "required": ["city"], "properties": {"city": {"type": "string"}}}'}
            className={cn(inputCls, "h-auto resize-y py-1.5 font-mono")}
            data-testid="argument-schema"
          />
        )}
      </SettingField>
      {(hasSchema || unknown !== "") && (
        <SettingField
          label={t("apiCallsEditor.unknownFields", "Arguments the schema does not list")}
          hint={
            hasSchema
              ? undefined
              : t("apiCallsEditor.unknownFieldsNoSchema", "Has no effect without an argument schema.")
          }
          error={problem === "unknownFieldsValue" ? httpCallProblemText(t, problem) : null}
        >
          {(c) => (
            <select
              {...c}
              value={unknown}
              onChange={(e) => onChange({ ...call, unknownFields: e.target.value || undefined })}
              disabled={readOnly}
              className={inputCls}
              data-testid="unknown-fields"
            >
              <option value="">{t("apiCallsEditor.unknownFieldsDefault", "Default (refuse the call)")}</option>
              <option value="reject">{t("apiCallsEditor.unknownFieldsReject", "Refuse the call")}</option>
              <option value="drop">{t("apiCallsEditor.unknownFieldsDrop", "Remove them and send the rest")}</option>
              <option value="allow">{t("apiCallsEditor.unknownFieldsAllow", "Pass them on")}</option>
              {unknown !== "" && !(UNKNOWN_FIELDS_VALUES as readonly string[]).includes(unknown) && (
                <option value={unknown}>{call.unknownFields}</option>
              )}
            </select>
          )}
        </SettingField>
      )}
      <div className="space-y-1">
        <label className="flex items-start gap-2 text-xs text-foreground">
          <input
            type="checkbox"
            checked={call.escapeToolArguments !== false}
            onChange={(e) => onChange({ ...call, escapeToolArguments: e.target.checked ? undefined : false })}
            disabled={readOnly}
            className="mt-0.5 h-3.5 w-3.5 rounded border-input accent-primary"
            data-testid="escape-tool-arguments"
          />
          {t("apiCallsEditor.escapeToolArguments", "Insert a model's arguments safely (on by default)")}
        </label>
        <p
          className={cn(
            "text-[11px] leading-relaxed",
            call.escapeToolArguments === false ? "text-warn-700 dark:text-warn-300" : "text-muted-foreground",
          )}
          data-testid="escape-tool-arguments-hint"
        >
          {call.escapeToolArguments === false
            ? t(
                "apiCallsEditor.escapeToolArgumentsOff",
                "Off: text from a model can change the structure of the JSON body, and headers are not checked. Escape each value yourself.",
              )
            : t(
                "apiCallsEditor.escapeToolArgumentsHint",
                "Text from a model cannot change the structure of a JSON body, and a header with control characters is refused.",
              )}
        </p>
      </div>
    </div>
  );
}
