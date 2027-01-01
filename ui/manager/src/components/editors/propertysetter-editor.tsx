import { useState, useCallback, useEffect } from "react";
import { useTranslation } from "react-i18next";
import { ActionTags } from "@eddi/app-kit/components/editors/action-tags";
import {
  ChevronDown,
  ChevronRight,
  Plus,
  Trash2,
  X,
  Maximize2,
  Tags,
} from "lucide-react";
// Configures the self-hosted Monaco instance before <Editor> can look for one.
// Side-effect import: without it @monaco-editor/react falls back to the jsDelivr CDN.
import "@eddi/app-kit/lib/monaco-setup";
import Editor from "@monaco-editor/react";
import { EditorSection } from "@eddi/app-kit/components/editors/editor-section";
import { PropertyValueField } from "@eddi/app-kit/components/editors/property-value-field";

// ─── Types matching PropertySetterConfiguration backend model ────────────────

export interface PropertyInstruction {
  name?: string;
  valueString?: string;
  valueInt?: number;
  /** A whole number beyond the `int` range (EDDI 6.6+). */
  valueLong?: number;
  valueFloat?: number;
  /** A decimal at full precision (EDDI 6.6+). */
  valueDouble?: number;
  valueBoolean?: boolean;
  /** Edited in the JSON tab only; carried through the form untouched. */
  valueObject?: Record<string, unknown>;
  valueList?: unknown[];
  scope?: "step" | "conversation" | "longTerm" | "secret";
  visibility?: "self" | "group" | "global";
  fromObjectPath?: string;
  toObjectPath?: string;
  override?: boolean;
  convertToObject?: boolean;
}

/**
 * Whether PropertySetterTask would store this `secret` row without vaulting it.
 * Only a non-empty `valueString` goes through `autoVaultSecret`; a
 * `fromObjectPath` read, or a `valueObject` / `valueList` / number / boolean
 * value, is stored under the scope as-is. A typed value is written after the
 * vaulted string and replaces it, so a row carrying both still ends up in
 * plain text — the typed fields are checked before `valueString`.
 */
function storesSecretInPlainText(prop: PropertyInstruction): boolean {
  if (prop.fromObjectPath?.trim()) return true;
  return (
    prop.valueObject != null ||
    prop.valueList != null ||
    prop.valueInt != null ||
    prop.valueLong != null ||
    prop.valueFloat != null ||
    prop.valueDouble != null ||
    prop.valueBoolean != null
  );
}

export interface SetOnActions {
  actions: string[];
  setProperties: PropertyInstruction[];
}

export interface PropertySetterConfig {
  setOnActions: SetOnActions[];
  /** Honour `properties*` context entries a client sends, applied after `setOnActions`. Server default false. */
  acceptClientProperties?: boolean;
}

// ─── Constants ───────────────────────────────────────────────────────────────

const SCOPES = ["step", "conversation", "longTerm", "secret"] as const;
const VISIBILITIES = ["self", "group", "global"] as const;

// ─── Sub-components ──────────────────────────────────────────────────────────

function PropertyRow({
  prop, onChange, onRemove, readOnly,
}: {
  prop: PropertyInstruction; onChange: (p: PropertyInstruction) => void;
  onRemove: () => void; readOnly?: boolean;
}) {
  const { t } = useTranslation();
  const [showEditor, setShowEditor] = useState(false);
  const value = prop.valueString ?? "";

  return (
    <>
      <div className="flex flex-wrap items-start gap-1.5 rounded-lg border border-border bg-card p-2" data-testid="property-row">
        <input type="text" value={prop.name ?? ""} onChange={(e) => onChange({ ...prop, name: e.target.value })}
          readOnly={readOnly} placeholder={t("propertySetterEditor.propName", "Property name")} aria-label={t("propertySetterEditor.propName", "Property name")}
          className="h-7 w-40 rounded border border-input bg-background px-2 text-xs font-medium text-foreground focus:outline-none focus:ring-1 focus:ring-ring" />
        <span className="text-xs text-muted-foreground">=</span>
        <PropertyValueField
          value={prop}
          onChange={onChange}
          readOnly={readOnly}
          testIdPrefix="property-value"
          renderText={() => (
            <>
              <input type="text" value={value} onChange={(e) => onChange({ ...prop, valueString: e.target.value })}
                readOnly={readOnly} placeholder={t("propertySetterEditor.propValue", "Value / expression")}
                title={value}
                aria-label={t("propertySetterEditor.propValue", "Value / expression")}
                className="h-7 min-w-[90px] flex-1 rounded border border-input bg-background px-2 text-xs text-foreground font-mono focus:outline-none focus:ring-1 focus:ring-ring" />
              {!readOnly && (
                <button type="button" onClick={() => setShowEditor(true)}
                  className="shrink-0 rounded p-1 text-muted-foreground hover:text-primary hover:bg-primary/10 transition-colors"
                  title={t("propertySetterEditor.openEditor", "Edit in editor")}
                  aria-label={t("propertySetterEditor.openEditor", "Edit in editor")}>
                  <Maximize2 className="h-3.5 w-3.5" aria-hidden="true" />
                </button>
              )}
            </>
          )}
        />
        <select value={prop.scope ?? "conversation"} onChange={(e) => onChange({ ...prop, scope: e.target.value as PropertyInstruction["scope"] })}
          disabled={readOnly}
          className="h-7 rounded border border-input bg-background px-1.5 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60"
          aria-label={t("propertySetterEditor.scope", "Scope")}
          data-testid="scope-select">
          {SCOPES.map((s) => (<option key={s} value={s}>{s}</option>))}
        </select>
        {prop.scope === "longTerm" && (
          <select value={prop.visibility ?? "self"} onChange={(e) => onChange({ ...prop, visibility: e.target.value as PropertyInstruction["visibility"] })}
            disabled={readOnly}
            className="h-7 rounded border border-input bg-background px-1.5 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring disabled:opacity-60"
            aria-label={t("propertySetterEditor.visibility", "Visibility")}
            data-testid="visibility-select"
            title={t("propertySetterEditor.visibilityTitle", "Which agents can see this longTerm property")}>
            {VISIBILITIES.map((v) => (<option key={v} value={v}>{v}</option>))}
          </select>
        )}
        <input type="text" value={prop.fromObjectPath ?? ""} onChange={(e) => onChange({ ...prop, fromObjectPath: e.target.value })}
          readOnly={readOnly} placeholder={t("propertySetterEditor.fromPath", "From path")} aria-label={t("propertySetterEditor.fromObjectPath", "fromObjectPath")}
          className="h-7 w-28 rounded border border-input bg-background px-2 font-mono text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
          title={t("propertySetterEditor.fromObjectPath", "fromObjectPath")} />
        <label className="inline-flex items-center gap-1 text-xs text-foreground cursor-pointer">
          <input type="checkbox" checked={prop.override ?? true}
            onChange={(e) => onChange({ ...prop, override: e.target.checked })}
            disabled={readOnly} className="h-3 w-3 accent-primary" />
          {t("propertySetterEditor.override", "Override")}
        </label>
        {!readOnly && (
          <button type="button" onClick={onRemove}
            aria-label={t("propertySetterEditor.removeProperty", "Remove property")}
            className="rounded p-1 text-muted-foreground hover:text-destructive transition-colors">
            <Trash2 className="h-3 w-3" aria-hidden="true" />
          </button>
        )}
      </div>
      {/* PropertySetterTask vaults a secret only on the valueString path; a
          value read through fromObjectPath, or given as valueObject /
          valueList / a number or boolean, is stored under the scope as-is. */}
      {prop.scope === "secret" && storesSecretInPlainText(prop) && (
        <p className="ps-2 text-[10px] text-warn-700 dark:text-warn-400" role="alert" data-testid="property-secret-from-path-warning">
          {t(
            "propertySetterEditor.secretFromPathWarning",
            "A secret is vaulted only when it comes from the value field. Read from a \"From path\" or given any other way, it is stored in plain text — enter it in the value field or choose another scope.",
          )}
        </p>
      )}

      {/* Monaco editor modal */}
      {showEditor && (
        <ValueEditorModal
          name={prop.name ?? "property"}
          value={value}
          onChange={(v) => onChange({ ...prop, valueString: v })}
          onClose={() => setShowEditor(false)}
          readOnly={readOnly}
        />
      )}
    </>
  );
}

/** Modal with Monaco editor for editing long property values */
function ValueEditorModal({
  name, value, onChange, onClose, readOnly,
}: {
  name: string; value: string; onChange: (v: string) => void;
  onClose: () => void; readOnly?: boolean;
}) {
  const { t } = useTranslation();
  const [localValue, setLocalValue] = useState(value);

  // Edited and not applied yet. While it is, the incidental ways out (Escape,
  // a backdrop click) do nothing — they used to throw the buffer away without
  // a word. Cancel and the close button still discard, explicitly.
  const dirty = localValue !== value;

  // Esc key closes the modal — unless Monaco (a suggest widget, find) or
  // another layer already handled it.
  useEffect(() => {
    function handleKeyDown(e: KeyboardEvent) {
      if (e.key !== "Escape" || e.defaultPrevented || dirty) return;
      onClose();
    }
    window.addEventListener("keydown", handleKeyDown);
    return () => window.removeEventListener("keydown", handleKeyDown);
  }, [onClose, dirty]);

  return (
    <>
      <div className="fixed inset-0 z-50 bg-black/50 backdrop-blur-sm" onClick={dirty ? undefined : onClose} aria-hidden="true" />
      <div className="fixed inset-0 z-50 flex items-center justify-center p-4 sm:p-8">
        <div
          className="flex w-full max-w-3xl flex-col rounded-xl border bg-card shadow-2xl"
          style={{ height: "min(70dvh, 40rem)" }}
          role="dialog"
          aria-modal="true"
          aria-labelledby="value-editor-title"
        >
          <div className="flex items-center justify-between border-b border-border px-5 py-3">
            <h3 id="value-editor-title" className="text-sm font-semibold text-foreground">
              {t("propertySetterEditor.editValue", "Edit Value")} — <code className="text-primary">{name}</code>
            </h3>
            <button onClick={onClose} className="rounded-md p-1 text-muted-foreground hover:bg-secondary transition-colors" aria-label={t("common.close", "Close")}>
              <X className="h-4 w-4" aria-hidden="true" />
            </button>
          </div>
          <div className="flex-1 min-h-0">
            <MonacoValueEditor value={localValue} onChange={setLocalValue} readOnly={readOnly} />
          </div>
          <div className="flex justify-end gap-2 border-t border-border px-5 py-3">
            <button onClick={onClose}
              className="rounded-lg px-4 py-2 text-sm font-medium text-muted-foreground hover:text-foreground transition-colors">
              {t("common.cancel", "Cancel")}
            </button>
            <button
              onClick={() => { onChange(localValue); onClose(); }}
              disabled={readOnly}
              className="rounded-lg bg-primary px-4 py-2 text-sm font-medium text-primary-foreground hover:bg-primary/90 transition-colors disabled:opacity-50">
              {t("common.apply", "Apply")}
            </button>
          </div>
        </div>
      </div>
    </>
  );
}

/** Monaco editor for the value editor modal */
function MonacoValueEditor({
  value, onChange, readOnly,
}: {
  value: string; onChange: (v: string) => void; readOnly?: boolean;
}) {
  return (
    <Editor
      height="100%"
      language="plaintext"
      theme="vs-dark"
      value={value}
      onChange={(v: string | undefined) => onChange(v ?? "")}
      options={{
        readOnly,
        minimap: { enabled: false },
        lineNumbers: "off",
        wordWrap: "on",
        fontSize: 13,
        padding: { top: 12 },
        scrollBeyondLastLine: false,
        renderWhitespace: "boundary",
      }}
    />
  );
}

function SetterEditor({
  setter, onChange, onRemove, readOnly, actionSuggestions,
}: {
  setter: SetOnActions; onChange: (s: SetOnActions) => void;
  onRemove: () => void; readOnly?: boolean;
  /** Actions other setters in this config already listen for. */
  actionSuggestions?: readonly string[];
}) {
  const { t } = useTranslation();
  const [expanded, setExpanded] = useState(true);

  return (
    <div className="rounded-xl border border-border bg-card shadow-sm" data-testid="setter-editor">
      <div className="flex items-center gap-2 p-3">
        <button type="button" onClick={() => setExpanded(!expanded)}
          className="rounded p-0.5 text-muted-foreground hover:text-foreground transition-colors"
          aria-expanded={expanded}
          aria-label={t("propertySetterEditor.toggleGroup", "Toggle property group")}>
          {expanded ? <ChevronDown className="h-4 w-4" aria-hidden="true" /> : <ChevronRight className="h-4 w-4 rtl:rotate-180" aria-hidden="true" />}
        </button>
        <span className="text-sm font-medium text-foreground">
          {(setter.actions ?? []).length > 0 ? (setter.actions ?? []).join(", ") : t("propertySetterEditor.untitled", "(no actions)")}
        </span>
        <span className="flex-1" />
        <span className="rounded bg-muted px-1.5 py-0.5 text-[10px] font-medium text-muted-foreground">
          {(setter.setProperties ?? []).length} {t("propertySetterEditor.propsCount", "props")}
        </span>
        {!readOnly && (
          <button type="button" onClick={onRemove}
            className="rounded p-1.5 text-muted-foreground hover:text-destructive transition-colors"
            aria-label={t("propertySetterEditor.removeSetter", "Remove")}>
            <Trash2 className="h-4 w-4" />
          </button>
        )}
      </div>

      {expanded && (
        <div className="space-y-3 border-t px-4 py-3">
          <div>
            <h5 className="mb-1.5 text-xs font-semibold uppercase tracking-wider text-muted-foreground">
              {t("propertySetterEditor.triggerActions", "Trigger Actions")}
            </h5>
            <ActionTags actions={setter.actions ?? []} onChange={(a) => onChange({ ...setter, actions: a })} readOnly={readOnly}
              suggestions={actionSuggestions}
              placeholder={t("propertySetterEditor.actionPlaceholder", "e.g. greet, fallback")}
              emptyLabel={t("propertySetterEditor.noActions", "No actions")}
              ariaLabel={t("propertySetterEditor.triggerActions", "Trigger Actions")} />
          </div>
          <div>
            <h5 className="mb-1.5 text-xs font-semibold uppercase tracking-wider text-muted-foreground">
              {t("propertySetterEditor.properties", "Properties")}
            </h5>
            <div className="space-y-1.5">
              {(setter.setProperties ?? []).length === 0 && (
                <p className="text-xs italic text-muted-foreground">{t("propertySetterEditor.noProperties", "No properties")}</p>
              )}
              {(setter.setProperties ?? []).map((prop, pi) => (
                <PropertyRow key={pi} prop={prop}
                  onChange={(updated) => { const props = [...(setter.setProperties ?? [])]; props[pi] = updated; onChange({ ...setter, setProperties: props }); }}
                  onRemove={() => onChange({ ...setter, setProperties: (setter.setProperties ?? []).filter((_, j) => j !== pi) })}
                  readOnly={readOnly} />
              ))}
              {!readOnly && (
                <button type="button"
                  onClick={() => onChange({ ...setter, setProperties: [...(setter.setProperties ?? []), { name: "", valueString: "", scope: "conversation", override: true }] })}
                  className="inline-flex items-center gap-1 rounded px-2 py-1 text-xs text-muted-foreground hover:text-foreground transition-colors">
                  <Plus className="h-3 w-3" />{t("propertySetterEditor.addProperty", "Add Property")}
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

export interface PropertySetterEditorProps {
  data: PropertySetterConfig;
  onChange: (data: PropertySetterConfig) => void;
  readOnly?: boolean;
}

export function PropertySetterEditor({ data, onChange, readOnly }: PropertySetterEditorProps) {
  const { t } = useTranslation();

  const addSetter = useCallback(() => {
    const newSetter: SetOnActions = { actions: [], setProperties: [{ name: "", valueString: "", scope: "conversation", override: true }] };
    onChange({ ...data, setOnActions: [...(data.setOnActions ?? []), newSetter] });
  }, [data, onChange]);

  return (
    <div className="space-y-6" data-testid="propertysetter-editor">
      <div className="space-y-4">
        <div className="flex items-center justify-between">
          <h3 className="flex items-center gap-2 text-sm font-semibold text-foreground">
            <Tags className="h-4 w-4 text-primary" />
            {t("propertySetterEditor.setters", "Property Setters")}
          </h3>
          {!readOnly && (
            <button type="button" onClick={addSetter}
              className="inline-flex items-center gap-1.5 rounded-lg border border-dashed border-muted-foreground/40 px-3 py-1.5 text-xs font-medium text-muted-foreground transition-colors hover:border-primary hover:text-primary"
              data-testid="add-setter-btn">
              <Plus className="h-3.5 w-3.5" />{t("propertySetterEditor.addSetter", "Add Setter")}
            </button>
          )}
        </div>

        {(data.setOnActions ?? []).length === 0 && (
          <div className="rounded-lg border border-dashed py-8 text-center text-sm text-muted-foreground">
            {t("propertySetterEditor.noSetters", "No property setters configured")}
          </div>
        )}

        {(data.setOnActions ?? []).map((setter, si) => (
          <SetterEditor key={si} setter={setter}
            actionSuggestions={[...new Set((data.setOnActions ?? []).flatMap((s) => s.actions ?? []))]}
            onChange={(updated) => { const s = [...(data.setOnActions ?? [])]; s[si] = updated; onChange({ ...data, setOnActions: s }); }}
            onRemove={() => onChange({ ...data, setOnActions: (data.setOnActions ?? []).filter((_, j) => j !== si) })}
            readOnly={readOnly} />
        ))}
      </div>

      <EditorSection
        label={t("propertySetterEditor.advanced", "Advanced")}
        defaultOpen={data.acceptClientProperties === true}
        toggleTestId="propertysetter-advanced"
      >
        <label className="flex items-start gap-2 text-xs">
          <input
            type="checkbox"
            checked={data.acceptClientProperties === true}
            onChange={(e) => onChange({ ...data, acceptClientProperties: e.target.checked })}
            disabled={readOnly}
            className="mt-0.5 h-4 w-4 shrink-0 rounded border-input accent-primary"
            data-testid="accept-client-properties"
          />
          <span>
            <span className="font-medium text-foreground/80">
              {t("propertySetterEditor.acceptClientProperties", "Let callers set properties")}
            </span>
            <span className="block text-[11px] text-muted-foreground">
              {t(
                "propertySetterEditor.acceptClientPropertiesHint",
                "A client may then send properties with its message, and they replace the values set above. Off by default: such properties are ignored.",
              )}
            </span>
          </span>
        </label>
        {data.acceptClientProperties === true && (
          <p className="text-xs text-warn-700 dark:text-warn-400" role="status" data-testid="accept-client-properties-warning">
            {t(
              "propertySetterEditor.acceptClientPropertiesWarning",
              "Only turn this on when you trust every caller of the agent: a caller can overwrite any property, for example a user's role.",
            )}
          </p>
        )}
      </EditorSection>
    </div>
  );
}
