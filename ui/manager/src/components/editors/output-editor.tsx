import { useState, useCallback, useEffect, useId, useRef } from "react";
import { useTranslation } from "react-i18next";
import { NumberInput } from "@eddi/app-kit/components/editors/number-input";
import {
  ChevronDown,
  ChevronRight,
  Plus,
  Trash2,
  X,
  MessageSquareText,
} from "lucide-react";
import { withItemType } from "@/lib/output-item-type";

// ─── Types matching OutputConfigurationSet backend model ─────────────────────

export interface InputFieldValidation {
  minLength?: number;
  maxLength?: number;
  validationErrorMessage?: string;
}

export interface OutputItem {
  type: string;
  // text (TextOutputItem: text, delay)
  text?: string;
  delay?: number;
  // image (ImageOutputItem: uri, alt)
  uri?: string;
  alt?: string;
  // applicationLink (ApplicationLinkOutputItem: path, label, delay)
  path?: string;
  label?: string;
  // button (ButtonOutputItem: buttonType, label, onPress)
  buttonType?: string;
  onPress?: Record<string, unknown>;
  // inputField (InputFieldOutputItem: subType, placeholder, label, defaultValue, validation)
  subType?: string;
  placeholder?: string;
  defaultValue?: string;
  validation?: InputFieldValidation;
  [key: string]: unknown;
}

export interface OutputEntry {
  valueAlternatives: OutputItem[];
}

export interface QuickReply {
  value: string;
  expressions: string;
  isDefault?: boolean;
}

export interface OutputConfiguration {
  action: string;
  timesOccurred: number;
  outputs: OutputEntry[];
  quickReplies: QuickReply[];
}

export interface OutputConfig {
  lang?: string;
  outputSet: OutputConfiguration[];
}

// ─── Constants ───────────────────────────────────────────────────────────────

const OUTPUT_TYPES = [
  "text", "image", "quickReply", "agentFace", "inputField",
  "applicationLink", "button", "other",
] as const;

// ─── Sub-components ──────────────────────────────────────────────────────────

/**
 * Editable single-line JSON input for object-valued output fields (e.g. the
 * button `onPress` map, or the whole item for output types without a dedicated
 * form). Parses on change and emits the object via onChange; marks itself
 * invalid without emitting when the JSON cannot be parsed.
 */
function JsonFieldInput({
  value, onChange, readOnly, placeholder, testId,
}: {
  value: Record<string, unknown> | undefined;
  onChange: (v: Record<string, unknown> | undefined) => void;
  readOnly?: boolean;
  placeholder?: string;
  testId?: string;
}) {
  const { t } = useTranslation();
  const serialized = value && Object.keys(value).length > 0 ? JSON.stringify(value) : "";
  const [text, setText] = useState(serialized);
  const [focused, setFocused] = useState(false);
  const [invalid, setInvalid] = useState(false);
  const errorId = useId();
  const lastSerialized = useRef(serialized);

  // Re-sync from the external value only while the field is not being edited,
  // so parent-driven updates are reflected without clobbering in-progress typing.
  // Invalid text is kept on blur — it used to snap back to the last valid value,
  // silently throwing away what the user had typed — and is replaced only when
  // the value changes from outside.
  useEffect(() => {
    const changedExternally = lastSerialized.current !== serialized;
    lastSerialized.current = serialized;
    if (focused) return;
    if (invalid && !changedExternally) return;
    setText(serialized);
    setInvalid(false);
  }, [serialized, focused, invalid]);

  const handleChange = (raw: string) => {
    setText(raw);
    const trimmed = raw.trim();
    if (trimmed === "") {
      setInvalid(false);
      onChange(undefined);
      return;
    }
    try {
      const parsed = JSON.parse(trimmed);
      if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
        setInvalid(false);
        onChange(parsed as Record<string, unknown>);
      } else {
        setInvalid(true);
      }
    } catch {
      setInvalid(true);
    }
  };

  return (
    <div className="flex flex-1 min-w-[140px] flex-col gap-0.5">
      <input
        type="text"
        value={text}
        onChange={(e) => handleChange(e.target.value)}
        onFocus={() => setFocused(true)}
        onBlur={() => setFocused(false)}
        readOnly={readOnly}
        placeholder={placeholder}
        aria-label={placeholder}
        data-testid={testId}
        aria-invalid={invalid}
        aria-describedby={invalid ? errorId : undefined}
        className={`h-7 w-full rounded border bg-background px-2 font-mono text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring ${invalid ? "border-destructive" : "border-input"}`}
      />
      {invalid && (
        <span id={errorId} role="alert" className="text-[10px] text-destructive">
          {t("outputEditor.invalidJson", "Invalid JSON")}
          {" — "}
          {t("outputEditor.invalidJsonKept", "not saved; fix it or clear the field")}
        </span>
      )}
    </div>
  );
}

function OutputItemEditor({
  item, onChange, onRemove, readOnly,
}: {
  item: OutputItem; onChange: (i: OutputItem) => void;
  onRemove: () => void; readOnly?: boolean;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex flex-wrap items-start gap-1.5" data-testid="output-item-row">
      {/* A new type keeps only the fields it declares: a leftover one (the "text" every
          new alternative starts with) is refused by the strict config parser on save. */}
      <select value={item.type} onChange={(e) => onChange(withItemType(item, e.target.value))}
        data-testid="output-item-type"
        disabled={readOnly}
        aria-label={t("outputEditor.itemType", "Output type")}
        className="h-7 rounded border border-input bg-background px-1.5 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60">
        {OUTPUT_TYPES.map((ot) => (<option key={ot} value={ot}>{ot}</option>))}
      </select>
      {item.type === "text" ? (
        <>
          <input type="text" value={item.text ?? ""} onChange={(e) => onChange({ ...item, text: e.target.value })}
            readOnly={readOnly} placeholder={t("outputEditor.textPlaceholder", "Output text...")} aria-label={t("outputEditor.textPlaceholder", "Output text...")}
            className="h-7 min-w-32 flex-1 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring" />
          <NumberInput placeholder="0" integer value={item.delay} onChange={(v) => onChange({ ...item, delay: v })}
            readOnly={readOnly} title={t("outputEditor.delayMs", "Delay (ms)")} aria-label={t("outputEditor.delayMs", "Delay (ms)")} data-testid="output-text-delay"
            className="h-7 w-16 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring" />
        </>
      ) : item.type === "image" ? (
        <>
          <input type="text" value={item.uri ?? ""} onChange={(e) => onChange({ ...item, uri: e.target.value })}
            readOnly={readOnly} placeholder={t("outputEditor.uriPlaceholder", "Image URL...")} aria-label={t("outputEditor.uriPlaceholder", "Image URL...")} data-testid="output-image-uri"
            className="h-7 min-w-32 flex-1 rounded border border-input bg-background px-2 font-mono text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring" />
          <input type="text" value={item.alt ?? ""} onChange={(e) => onChange({ ...item, alt: e.target.value })}
            readOnly={readOnly} placeholder={t("outputEditor.altPlaceholder", "Alt text...")} aria-label={t("outputEditor.altPlaceholder", "Alt text...")} data-testid="output-image-alt"
            className="h-7 w-28 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring" />
        </>
      ) : item.type === "applicationLink" ? (
        <>
          <input type="text" value={item.path ?? ""} onChange={(e) => onChange({ ...item, path: e.target.value })}
            readOnly={readOnly} placeholder={t("outputEditor.pathPlaceholder", "Link path...")} aria-label={t("outputEditor.pathPlaceholder", "Link path...")} data-testid="output-link-path"
            className="h-7 min-w-32 flex-1 rounded border border-input bg-background px-2 font-mono text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring" />
          <input type="text" value={item.label ?? ""} onChange={(e) => onChange({ ...item, label: e.target.value })}
            readOnly={readOnly} placeholder={t("outputEditor.labelPlaceholder", "Link label...")} aria-label={t("outputEditor.labelPlaceholder", "Link label...")} data-testid="output-link-label"
            className="h-7 w-24 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring" />
          <NumberInput placeholder="0" integer value={item.delay} onChange={(v) => onChange({ ...item, delay: v })}
            readOnly={readOnly} title={t("outputEditor.delayMs", "Delay (ms)")} aria-label={t("outputEditor.delayMs", "Delay (ms)")} data-testid="output-link-delay"
            className="h-7 w-16 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring" />
        </>
      ) : item.type === "button" ? (
        <div className="flex min-w-48 flex-1 flex-wrap items-center gap-1.5" data-testid="output-button-fields">
          <input type="text" value={item.buttonType ?? ""} onChange={(e) => onChange({ ...item, buttonType: e.target.value })}
            readOnly={readOnly} placeholder={t("outputEditor.buttonTypePlaceholder", "Button type (e.g. postback)")} aria-label={t("outputEditor.buttonTypePlaceholder", "Button type (e.g. postback)")} data-testid="output-button-type"
            className="h-7 w-40 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring" />
          <input type="text" value={item.label ?? ""} onChange={(e) => onChange({ ...item, label: e.target.value })}
            readOnly={readOnly} placeholder={t("outputEditor.buttonLabelPlaceholder", "Label...")} aria-label={t("outputEditor.buttonLabelPlaceholder", "Label...")} data-testid="output-button-label"
            className="h-7 flex-1 min-w-[100px] rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring" />
          <JsonFieldInput value={item.onPress} onChange={(v) => onChange({ ...item, onPress: v })}
            readOnly={readOnly} placeholder={t("outputEditor.onPressPlaceholder", '{"action":"..."}')} testId="output-button-onpress" />
        </div>
      ) : item.type === "inputField" ? (
        <div className="flex min-w-48 flex-1 flex-wrap items-center gap-1.5" data-testid="output-inputfield-fields">
          <input type="text" value={item.subType ?? ""} onChange={(e) => onChange({ ...item, subType: e.target.value })}
            readOnly={readOnly} placeholder={t("outputEditor.subTypePlaceholder", "Sub type (e.g. text, email)")} aria-label={t("outputEditor.subTypePlaceholder", "Sub type (e.g. text, email)")} data-testid="output-input-subtype"
            className="h-7 w-32 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring" />
          <input type="text" value={item.placeholder ?? ""} onChange={(e) => onChange({ ...item, placeholder: e.target.value })}
            readOnly={readOnly} placeholder={t("outputEditor.inputPlaceholderPlaceholder", "Placeholder...")} aria-label={t("outputEditor.inputPlaceholderPlaceholder", "Placeholder...")} data-testid="output-input-placeholder"
            className="h-7 w-32 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring" />
          <input type="text" value={item.label ?? ""} onChange={(e) => onChange({ ...item, label: e.target.value })}
            readOnly={readOnly} placeholder={t("outputEditor.inputLabelPlaceholder", "Label...")} aria-label={t("outputEditor.inputLabelPlaceholder", "Label...")} data-testid="output-input-label"
            className="h-7 w-28 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring" />
          <input type="text" value={item.defaultValue ?? ""} onChange={(e) => onChange({ ...item, defaultValue: e.target.value })}
            readOnly={readOnly} placeholder={t("outputEditor.defaultValuePlaceholder", "Default value...")} aria-label={t("outputEditor.defaultValuePlaceholder", "Default value...")} data-testid="output-input-default"
            className="h-7 w-28 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring" />
          <input type="number" value={item.validation?.minLength ?? ""} onChange={(e) => onChange({ ...item, validation: { ...item.validation, minLength: e.target.value === "" ? undefined : parseInt(e.target.value, 10) } })}
            readOnly={readOnly} title={t("outputEditor.minLength", "Min length")} aria-label={t("outputEditor.minLength", "Min length")} placeholder={t("outputEditor.minLengthShort", "min")} data-testid="output-input-minlength"
            className="h-7 w-16 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring" />
          <input type="number" value={item.validation?.maxLength ?? ""} onChange={(e) => onChange({ ...item, validation: { ...item.validation, maxLength: e.target.value === "" ? undefined : parseInt(e.target.value, 10) } })}
            readOnly={readOnly} title={t("outputEditor.maxLength", "Max length")} aria-label={t("outputEditor.maxLength", "Max length")} placeholder={t("outputEditor.maxLengthShort", "max")} data-testid="output-input-maxlength"
            className="h-7 w-16 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring" />
          <input type="text" value={item.validation?.validationErrorMessage ?? ""} onChange={(e) => onChange({ ...item, validation: { ...item.validation, validationErrorMessage: e.target.value } })}
            readOnly={readOnly} placeholder={t("outputEditor.validationMsgPlaceholder", "Validation error message...")} aria-label={t("outputEditor.validationMsgPlaceholder", "Validation error message...")} data-testid="output-input-validationmsg"
            className="h-7 flex-1 min-w-[120px] rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring" />
        </div>
      ) : (
        <JsonFieldInput
          value={Object.fromEntries(Object.entries(item).filter(([k]) => k !== "type"))}
          onChange={(v) => onChange({ type: item.type, ...(v ?? {}) })}
          readOnly={readOnly}
          placeholder={t("outputEditor.jsonPlaceholder", '{"key":"value"}')}
          testId="output-json-fallback"
        />
      )}
      {!readOnly && (
        <button type="button" onClick={onRemove} aria-label={t("outputEditor.removeItem", "Remove output item")} className="rounded p-1 text-muted-foreground hover:text-destructive transition-colors">
          <X className="h-3 w-3" aria-hidden="true" />
        </button>
      )}
    </div>
  );
}

function QuickReplyRow({
  qr, onChange, onRemove, readOnly,
}: {
  qr: QuickReply; onChange: (q: QuickReply) => void;
  onRemove: () => void; readOnly?: boolean;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex flex-wrap items-center gap-1.5" data-testid="quickreply-row">
      <input type="text" value={qr.value} onChange={(e) => onChange({ ...qr, value: e.target.value })}
        readOnly={readOnly} placeholder={t("outputEditor.qrValue", "Button text")} aria-label={t("outputEditor.qrValue", "Button text")}
        className="h-7 w-36 rounded border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring" />
      <input type="text" value={qr.expressions} onChange={(e) => onChange({ ...qr, expressions: e.target.value })}
        readOnly={readOnly} placeholder={t("outputEditor.qrExpressions", "Expressions")} aria-label={t("outputEditor.qrExpressions", "Expressions")}
        className="h-7 min-w-32 flex-1 rounded border border-input bg-background px-2 font-mono text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring" />
      <label className="inline-flex items-center gap-1 text-xs text-foreground">
        <input type="checkbox" checked={qr.isDefault ?? false} onChange={(e) => onChange({ ...qr, isDefault: e.target.checked })}
          disabled={readOnly} className="h-3 w-3 accent-primary" />
        {t("outputEditor.default", "Default")}
      </label>
      {!readOnly && (
        <button type="button" onClick={onRemove} aria-label={t("outputEditor.removeQuickReply", "Remove quick reply")} className="rounded p-1 text-muted-foreground hover:text-destructive transition-colors">
          <X className="h-3 w-3" aria-hidden="true" />
        </button>
      )}
    </div>
  );
}

function OutputConfigEditor({
  config, onChange, onRemove, readOnly,
}: {
  config: OutputConfiguration; onChange: (c: OutputConfiguration) => void;
  onRemove: () => void; readOnly?: boolean;
}) {
  const { t } = useTranslation();
  const [expanded, setExpanded] = useState(true);

  return (
    <div className="rounded-xl border border-border bg-card shadow-sm" data-testid="output-config-editor">
      <div className="flex flex-wrap items-center gap-2 p-3">
        <button type="button" onClick={() => setExpanded(!expanded)}
          aria-expanded={expanded}
          aria-label={t("outputEditor.toggleOutput", "Show or hide output details")}
          className="rounded p-0.5 text-muted-foreground hover:text-foreground transition-colors">
          {expanded ? <ChevronDown className="h-4 w-4" /> : <ChevronRight className="h-4 w-4 rtl:rotate-180" />}
        </button>
        <span className="inline-flex rounded bg-primary/10 px-1.5 py-0.5 text-[10px] font-bold tracking-wider text-primary">
          {config.action || "—"}
        </span>
        <input type="text" value={config.action} onChange={(e) => onChange({ ...config, action: e.target.value })}
          readOnly={readOnly} placeholder={t("outputEditor.actionName", "Action name")} aria-label={t("outputEditor.actionName", "Action name")}
          className="h-8 min-w-32 flex-1 rounded-md border border-input bg-background px-3 text-sm font-medium text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
          data-testid="output-action-input" />
        <div className="ms-auto flex items-center gap-2">
          <div className="flex items-center gap-1">
            <label className="text-xs text-muted-foreground whitespace-nowrap">{t("outputEditor.timesOccurred", "×")}</label>
            <NumberInput emptyValue={0} integer value={config.timesOccurred}
              aria-label={t("outputEditor.timesOccurredLabel", "Times occurred")}
              onChange={(v) => onChange({ ...config, timesOccurred: v ?? 0 })}
              readOnly={readOnly} className="h-8 w-14 rounded-md border border-input bg-background px-2 text-xs text-center text-foreground focus:outline-none focus:ring-1 focus:ring-ring" />
          </div>
          {!readOnly && (
            <button type="button" onClick={onRemove}
              className="rounded p-1.5 text-muted-foreground hover:text-destructive transition-colors"
              aria-label={t("outputEditor.removeOutput", "Remove")}>
              <Trash2 className="h-4 w-4" />
            </button>
          )}
        </div>
      </div>

      {expanded && (
        <div className="space-y-4 border-t px-4 py-3">
          {/* Outputs */}
          <div>
            <h5 className="mb-1.5 text-xs font-semibold uppercase tracking-wider text-muted-foreground">
              {t("outputEditor.outputs", "Outputs")}
            </h5>
            <div className="space-y-3">
              {(config.outputs ?? []).map((output, oi) => (
                <div key={oi} className="rounded-lg border border-dashed border-muted-foreground/30 p-3 space-y-1.5">
                  <div className="flex items-center justify-between">
                    <span className="text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
                      {t("outputEditor.alternativeGroup", "Alternative Group")} {oi + 1}
                    </span>
                    {!readOnly && (
                      <button type="button" onClick={() => onChange({ ...config, outputs: (config.outputs ?? []).filter((_, j) => j !== oi) })}
                        aria-label={t("outputEditor.removeAlternativeGroup", "Remove alternative group {{n}}", { n: oi + 1 })}
                        className="rounded p-0.5 text-muted-foreground hover:text-destructive transition-colors">
                        <Trash2 className="h-3 w-3" aria-hidden="true" />
                      </button>
                    )}
                  </div>
                  {(output.valueAlternatives ?? []).map((item, ii) => (
                    <OutputItemEditor key={ii} item={item}
                      onChange={(updated) => { const outputs = [...(config.outputs ?? [])]; const alts = [...(output.valueAlternatives ?? [])]; alts[ii] = updated; outputs[oi] = { ...output, valueAlternatives: alts }; onChange({ ...config, outputs }); }}
                      onRemove={() => { const outputs = [...(config.outputs ?? [])]; outputs[oi] = { ...output, valueAlternatives: (output.valueAlternatives ?? []).filter((_, j) => j !== ii) }; onChange({ ...config, outputs }); }}
                      readOnly={readOnly} />
                  ))}
                  {!readOnly && (
                    <button type="button" onClick={() => { const outputs = [...(config.outputs ?? [])]; outputs[oi] = { ...output, valueAlternatives: [...(output.valueAlternatives ?? []), { type: "text", text: "" }] }; onChange({ ...config, outputs }); }}
                      className="inline-flex items-center gap-1 rounded px-2 py-1 text-xs text-muted-foreground hover:text-foreground transition-colors">
                      <Plus className="h-3 w-3" />{t("outputEditor.addAlternative", "Add Alternative")}
                    </button>
                  )}
                </div>
              ))}
              {!readOnly && (
                <button type="button" onClick={() => onChange({ ...config, outputs: [...(config.outputs ?? []), { valueAlternatives: [{ type: "text", text: "" }] }] })}
                  className="inline-flex items-center gap-1.5 rounded-md border border-dashed border-muted-foreground/40 px-3 py-1.5 text-xs font-medium text-muted-foreground transition-colors hover:border-primary hover:text-primary">
                  <Plus className="h-3.5 w-3.5" />{t("outputEditor.addOutputGroup", "Add Output Group")}
                </button>
              )}
            </div>
          </div>

          {/* Quick Replies */}
          <div data-testid="quickreplies-section">
            <h5 className="mb-1.5 text-xs font-semibold uppercase tracking-wider text-muted-foreground">
              {t("outputEditor.quickReplies", "Quick Replies")}
            </h5>
            <div className="space-y-1.5">
              {(config.quickReplies ?? []).length === 0 && (
                <p className="text-xs italic text-muted-foreground">{t("outputEditor.noQuickReplies", "No quick replies")}</p>
              )}
              {(config.quickReplies ?? []).map((qr, qi) => (
                <QuickReplyRow key={qi} qr={qr}
                  onChange={(updated) => { const qrs = [...(config.quickReplies ?? [])]; qrs[qi] = updated; onChange({ ...config, quickReplies: qrs }); }}
                  onRemove={() => onChange({ ...config, quickReplies: (config.quickReplies ?? []).filter((_, j) => j !== qi) })}
                  readOnly={readOnly} />
              ))}
              {!readOnly && (
                <button type="button" onClick={() => onChange({ ...config, quickReplies: [...(config.quickReplies ?? []), { value: "", expressions: "" }] })}
                  className="inline-flex items-center gap-1 rounded px-2 py-1 text-xs text-muted-foreground hover:text-foreground transition-colors">
                  <Plus className="h-3 w-3" />{t("outputEditor.addQuickReply", "Add Quick Reply")}
                </button>
              )}
            </div>
          </div>
        </div>
      )}
    </div>
  );
}

// ─── Main Component ──────────────────────────────────────────────────────────

export interface OutputEditorProps {
  data: OutputConfig;
  onChange: (data: OutputConfig) => void;
  readOnly?: boolean;
}

export function OutputEditor({ data, onChange, readOnly }: OutputEditorProps) {
  const { t } = useTranslation();
  const langId = useId();

  const addOutput = useCallback(() => {
    const newEntry: OutputConfiguration = {
      action: "", timesOccurred: 0,
      outputs: [{ valueAlternatives: [{ type: "text", text: "" }] }],
      quickReplies: [],
    };
    onChange({ ...data, outputSet: [...(data.outputSet ?? []), newEntry] });
  }, [data, onChange]);

  return (
    <div className="space-y-6" data-testid="output-editor">
      <div className="flex items-center gap-2">
        <label htmlFor={langId} className="text-sm font-medium text-foreground">{t("outputEditor.language", "Language")}</label>
        <input id={langId} type="text" value={data.lang ?? ""} onChange={(e) => onChange({ ...data, lang: e.target.value })}
          readOnly={readOnly} placeholder={t("outputEditor.langPlaceholder", "e.g. en, de")}
          className="h-8 w-24 rounded-md border border-input bg-background px-3 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring" />
      </div>

      <div className="space-y-4">
        <div className="flex items-center justify-between">
          <h3 className="flex items-center gap-2 text-sm font-semibold text-foreground">
            <MessageSquareText className="h-4 w-4 text-primary" />
            {t("outputEditor.outputSets", "Output Sets")}
          </h3>
          {!readOnly && (
            <button type="button" onClick={addOutput}
              className="inline-flex items-center gap-1.5 rounded-lg border border-dashed border-muted-foreground/40 px-3 py-1.5 text-xs font-medium text-muted-foreground transition-colors hover:border-primary hover:text-primary"
              data-testid="add-output-btn">
              <Plus className="h-3.5 w-3.5" />{t("outputEditor.addOutputSet", "Add Output Set")}
            </button>
          )}
        </div>

        {(data.outputSet ?? []).length === 0 && (
          <div className="rounded-lg border border-dashed py-8 text-center text-sm text-muted-foreground">
            {t("outputEditor.noOutputSets", "No output sets configured")}
          </div>
        )}

        {(data.outputSet ?? []).map((entry, ei) => (
          <OutputConfigEditor key={ei} config={entry}
            onChange={(updated) => { const set = [...(data.outputSet ?? [])]; set[ei] = updated; onChange({ ...data, outputSet: set }); }}
            onRemove={() => onChange({ ...data, outputSet: (data.outputSet ?? []).filter((_, j) => j !== ei) })}
            readOnly={readOnly} />
        ))}
      </div>
    </div>
  );
}
